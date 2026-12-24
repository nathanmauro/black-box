package dev.nathan.sbaagentic.recording.internal.application;

import dev.nathan.sbaagentic.recording.CaptureHandoffRequest;
import dev.nathan.sbaagentic.recording.HandoffCaptureResponse;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import dev.nathan.sbaagentic.recording.OpenLoopIds;
import dev.nathan.sbaagentic.recording.UnaccountedLoops;
import dev.nathan.sbaagentic.recording.internal.application.HandoffCarryForward.Settings;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Handoff;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Loop;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.SetAside;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Captures a recorded history again, through the real capture service, under different loop rules.
 *
 * <p>Handoffs before the window keep exactly the loops they were written with; the rules switch on at
 * the window's start. Recorded handoffs name no loop ids, so an arm that links rewordings models an
 * agent that sends the id: which loops it links is decided by wording similarity, the same pairs in
 * every arm.
 */
final class OpenLoopReplay {

    /**
     * @param checkpoint the checkpoint pattern the server would run with; blank for none
     * @param flagged a pattern for loops worth counting apart, such as those waiting on a person
     * @param similarity how alike two wordings must be to count as one loop reworded
     */
    record Options(Instant until, Duration window, String checkpoint, Pattern flagged, double similarity) {
        Instant from() {
            return until.minus(window);
        }
    }

    /** One set of rules, and whether the modelled agent links its rewordings by id. */
    record Arm(String name, Settings settings, boolean links) {}

    /** What the recorded handoffs did with their predecessors' loops, before any rule applies. */
    record Recorded(
            int handoffs,
            int sessions,
            int successors,
            int replaced,
            int entries,
            int restated,
            int absent,
            int flaggedAbsent,
            int lookalikes,
            int reworded) {}

    /**
     * @param openTwice rewordings that left both wordings open on the handoff that reworded them
     * @param openTwiceAtEnd rewordings with both wordings still open on a current handoff at the end
     * @param unrecorded predecessor loops whose fate the new handoff does not record at all
     */
    record Result(
            String arm,
            int heads,
            int open,
            int flagged,
            int largest,
            int medianCarried,
            int mostCarried,
            int openTwice,
            int openTwiceAtEnd,
            int unrecorded,
            int setAside,
            int restored,
            UnaccountedLoops.Counts listed) {}

    record Report(Options options, Recorded recorded, List<Result> results) {}

    /** One loop of a replaced handoff and the wording that took its place on the successor. */
    private record Rewording(String before, String after) {}

    private final Options options;
    private final RecordedHandoff.History history;
    private final RedactionService redaction = new RedactionService(new IngestionProperties());
    private final Map<String, List<Rewording>> rewordings = new HashMap<>();
    private final Recorded recorded;

    OpenLoopReplay(RecordedHandoff.History history, Options options) {
        this.history = history;
        this.options = options;
        this.recorded = measureRecorded();
    }

    Report run(List<Arm> arms) {
        // Every arm has its own store, so they can run side by side.
        return new Report(
                options, recorded, arms.parallelStream().map(this::replay).toList());
    }

    /** The arms the report compares, on a server that recognizes the given checkpoints. */
    static List<Arm> arms(Options options) {
        Settings shipped = Settings.defaults().withCheckpointPattern(options.checkpoint());
        Settings carry = shipped.withCarryForward(true);

        return List.of(
                new Arm("A. as recorded, no accounting", shipped.withLoopLedger(false), false),
                new Arm("B. carry all, no ids (before)", carry.withCarryCap(0), false),
                new Arm("C. ids + set aside (new default)", shipped, false),
                new Arm("D. carry, capped", carry, false),
                new Arm("E. carry, capped, rewords by id", carry, true));
    }

    private Recorded measureRecorded() {
        InMemoryHandoffStore store = new InMemoryHandoffStore(options.from());
        // Only plan() is used, to find what each handoff replaces; they go in exactly as recorded.
        HandoffCarryForward rules = rules(store, Settings.defaults().withCheckpointPattern(options.checkpoint()));
        Set<String> sessions = new HashSet<>();
        int handoffs = 0;
        int successors = 0;
        int replaced = 0;
        int entries = 0;
        int restated = 0;
        int flaggedAbsent = 0;
        int lookalikes = 0;
        int reworded = 0;

        for (RecordedHandoff handoff : history.handoffs()) {
            store.at(handoff.at());
            if (!handoff.at().isBefore(options.from())) {
                handoffs++;
                sessions.add(handoff.session());
                List<Handoff> predecessors = rules.plan(
                                handoff.session(), handoff.repo(), handoff.summary(), named(store, handoff))
                        .orElseThrow()
                        .predecessors();
                Set<String> stated = folded(handoff.loops());
                List<String> absent = new ArrayList<>();
                for (Handoff predecessor : predecessors) {
                    replaced++;
                    for (String loop : predecessor.openLoops()) {
                        entries++;
                        if (stated.contains(OpenLoopIds.fold(loop))) {
                            restated++;
                        } else {
                            absent.add(loop);
                        }
                    }
                }
                successors += predecessors.isEmpty() ? 0 : 1;
                flaggedAbsent += (int) absent.stream().filter(this::flagged).count();
                lookalikes += (int) absent.stream()
                        .filter(loop -> handoff.loops().stream().anyMatch(other -> alike(loop, other)))
                        .count();
                List<Rewording> pairs = pair(absent, newlyStated(handoff.loops(), predecessors));
                rewordings.put(handoff.id(), pairs);
                reworded += pairs.size();
            }
            store.add(asWritten(handoff));
        }

        return new Recorded(
                handoffs,
                sessions.size(),
                successors,
                replaced,
                entries,
                restated,
                entries - restated,
                flaggedAbsent,
                lookalikes,
                reworded);
    }

    private Result replay(Arm arm) {
        InMemoryHandoffStore store = new InMemoryHandoffStore(options.from());
        HandoffCarryForward rules = rules(store, arm.settings());
        StructuredCaptureService service =
                new StructuredCaptureService(store, redaction, scope -> List.of(scope), rules);
        HandoffCarryForward replacing = rules(store, arm.settings().withLoopLedger(true));
        List<Integer> carried = new ArrayList<>();
        int openTwice = 0;
        int unrecorded = 0;
        int setAside = 0;
        int restored = 0;
        Set<String> outstanding = new HashSet<>();

        for (RecordedHandoff handoff : history.handoffs()) {
            store.at(handoff.at());
            if (handoff.at().isBefore(options.from())) {
                store.add(asWritten(handoff));
                continue;
            }
            List<Handoff> predecessors = replacing
                    .plan(handoff.session(), handoff.repo(), handoff.summary(), named(store, handoff))
                    .orElseThrow()
                    .predecessors();
            List<Rewording> reworded = rewordings.get(handoff.id());
            List<String> stated = arm.links() ? linked(handoff.loops(), reworded, predecessors) : handoff.loops();

            store.nextId(handoff.id());
            HandoffCaptureResponse reply = service.captureHandoff(new CaptureHandoffRequest(
                    handoff.source(),
                    handoff.session(),
                    handoff.repo(),
                    null,
                    handoff.summary().isBlank() ? "-" : handoff.summary(),
                    stated,
                    null,
                    null,
                    null,
                    named(store, handoff)));

            Handoff stored = store.byId(reply.eventId());
            if (!predecessors.isEmpty()) {
                carried.add(reply.carried().size());
            }
            openTwice += bothOpen(stored, reworded);
            unrecorded += unrecorded(stored, predecessors);
            setAside += stored.setAside().size();
            for (Loop loop : stored.loops()) {
                restored += outstanding.remove(loop.id()) ? 1 : 0;
            }
            stored.setAside().stream().map(SetAside::id).forEach(outstanding::add);
        }

        store.at(options.until());
        history.lastSeen().forEach(store::sessionSeen);
        List<Handoff> heads =
                HandoffLoops.standing(store.since(options.from(), Integer.MAX_VALUE), checkpoint(options.checkpoint()));
        List<Rewording> everyRewording =
                rewordings.values().stream().flatMap(List::stream).toList();
        carried.sort(Comparator.naturalOrder());

        return new Result(
                arm.name(),
                heads.size(),
                heads.stream().mapToInt(head -> head.loops().size()).sum(),
                (int) heads.stream()
                        .flatMap(head -> head.openLoops().stream())
                        .filter(this::flagged)
                        .count(),
                heads.stream().mapToInt(head -> head.loops().size()).max().orElse(0),
                carried.isEmpty() ? 0 : carried.get(carried.size() / 2),
                carried.isEmpty() ? 0 : carried.getLast(),
                openTwice,
                heads.stream().mapToInt(head -> bothOpen(head, everyRewording)).sum(),
                unrecorded,
                setAside,
                restored,
                rules.unaccounted(null, 720, 1, UnaccountedLoops.ALL).counts());
    }

    /** Recorded agents took a handoff over by naming it, so the replay asks for exactly those. */
    private static List<String> named(InMemoryHandoffStore store, RecordedHandoff handoff) {
        return store.namedIn(handoff.summary(), CaptureHandoffRequest.MAX_TAKES_OVER).stream()
                .map(Handoff::id)
                .toList();
    }

    private static HandoffCarryForward rules(InMemoryHandoffStore store, Settings settings) {
        return new HandoffCarryForward(store, settings, store);
    }

    /** Predecessor loops the stored handoff neither holds, nor closed, nor set aside. */
    private static int unrecorded(Handoff stored, List<Handoff> predecessors) {
        Set<String> settled = new HashSet<>(stored.closedIds());
        for (Loop loop : stored.loops()) {
            settled.add(loop.id());
            settled.addAll(loop.supersedes());
        }
        for (SetAside aside : stored.setAside()) {
            settled.add(aside.id());
            settled.addAll(aside.supersedes());
        }
        Set<String> texts = folded(stored.openLoops());

        return (int) predecessors.stream()
                .flatMap(predecessor -> predecessor.loops().stream())
                .filter(loop -> !settled.contains(loop.id()) && !texts.contains(OpenLoopIds.fold(loop.text())))
                .count();
    }

    /** How many of these rewordings have both wordings open on one handoff. */
    private static int bothOpen(Handoff handoff, List<Rewording> pairs) {
        Set<String> open = folded(handoff.openLoops());

        return (int) pairs.stream()
                .distinct()
                .filter(pair -> open.contains(pair.before()) && open.contains(pair.after()))
                .count();
    }

    /** The recorded loops, with an earlier loop's id in front of each wording that replaced it. */
    private static List<String> linked(List<String> loops, List<Rewording> pairs, List<Handoff> predecessors) {
        Map<String, String> idByWords = new HashMap<>();
        for (Handoff predecessor : predecessors) {
            for (Loop loop : predecessor.loops()) {
                idByWords.putIfAbsent(OpenLoopIds.fold(loop.text()), loop.id());
            }
        }
        Map<String, String> beforeByAfter = new HashMap<>();
        pairs.forEach(pair -> beforeByAfter.put(pair.after(), pair.before()));

        return loops.stream()
                .map(loop -> {
                    String id = idByWords.get(beforeByAfter.get(OpenLoopIds.fold(loop)));

                    return id == null ? loop : id + ": " + loop;
                })
                .toList();
    }

    /** Pairs each absent loop with at most one new wording, most alike first. */
    private List<Rewording> pair(List<String> absent, List<String> added) {
        record Candidate(int before, int after, double ratio) {}

        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < absent.size(); i++) {
            for (int j = 0; j < added.size(); j++) {
                if (alike(absent.get(i), added.get(j))) {
                    candidates.add(new Candidate(i, j, WordingSimilarity.ratio(absent.get(i), added.get(j))));
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(Candidate::ratio)
                .reversed()
                .thenComparingInt(Candidate::before)
                .thenComparingInt(Candidate::after));

        Set<Integer> usedBefore = new HashSet<>();
        Set<Integer> usedAfter = new HashSet<>();
        List<Rewording> pairs = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (usedBefore.contains(candidate.before()) || usedAfter.contains(candidate.after())) {
                continue;
            }
            usedBefore.add(candidate.before());
            usedAfter.add(candidate.after());
            pairs.add(new Rewording(
                    OpenLoopIds.fold(absent.get(candidate.before())), OpenLoopIds.fold(added.get(candidate.after()))));
        }

        return pairs;
    }

    private static List<String> newlyStated(List<String> loops, List<Handoff> predecessors) {
        Set<String> earlier = new HashSet<>();
        predecessors.forEach(predecessor -> earlier.addAll(folded(predecessor.openLoops())));

        return loops.stream()
                .filter(loop -> !earlier.contains(OpenLoopIds.fold(loop)))
                .toList();
    }

    private boolean alike(String one, String other) {
        return WordingSimilarity.atLeast(one, other, options.similarity());
    }

    private boolean flagged(String loop) {
        return options.flagged().matcher(loop).find();
    }

    private static Set<String> folded(List<String> loops) {
        Set<String> folded = new HashSet<>();
        loops.forEach(loop -> folded.add(OpenLoopIds.fold(loop)));

        return folded;
    }

    private static Handoff asWritten(RecordedHandoff handoff) {
        return Handoff.of(
                handoff.id(),
                handoff.session(),
                handoff.source(),
                handoff.repo(),
                handoff.at(),
                handoff.summary(),
                handoff.loops());
    }

    private static Pattern checkpoint(String regex) {
        return regex == null || regex.isBlank() ? null : Pattern.compile(regex, Pattern.MULTILINE);
    }
}
