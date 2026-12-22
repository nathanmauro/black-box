package dev.nathan.sbaagentic.recording.internal.application;

import dev.nathan.sbaagentic.recording.OpenLoopOperations;
import dev.nathan.sbaagentic.recording.UnaccountedLoops;
import dev.nathan.sbaagentic.recording.internal.application.port.HandoffHistory;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Handoff;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Ledger;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Loop;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Origin;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Outstanding;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Rules;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.SetAside;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.stereotype.Service;

/**
 * Finds what a new handoff accounts against, and lists the loops no handoff has closed.
 *
 * <p>A new handoff gives every loop of the handoffs it replaces one outcome. Whether a loop it says
 * nothing about is copied onto it or set aside is the carry-forward setting, which the patterns can
 * limit to some sessions or repos while an operator tries it out. The read side lists every session
 * either way.
 */
@Service
@EnableConfigurationProperties(HandoffCarryForward.Settings.class)
public class HandoffCarryForward implements OpenLoopOperations {

    static final int SESSION_HISTORY_LIMIT = 500;
    static final int NAMED_LIMIT = 50;
    static final int LATER_LIMIT = 200;
    static final int UNACCOUNTED_SCAN_LIMIT = 20_000;

    /**
     * Handoff loop settings.
     *
     * @param carryForward whether a new handoff copies earlier open loops it does not mention onto
     *     itself; when off they are set aside instead, still on record under their ids
     * @param loopLedger whether handoffs account for earlier loops at all; turning it off as well as
     *     carry-forward stores each handoff exactly as given, with no lookup
     * @param carryCap the most loops one handoff carries forward; zero or less means no limit
     * @param loopExpiryHours how long after a session's last recorded event its open loops stop
     *     being listed as open; zero or less means never
     * @param checkpointPattern a regex found in the opening of a hook-filed checkpoint's summary;
     *     blank means no handoff is treated as a checkpoint
     * @param sessionPattern when set, carry only for client session ids it fully matches
     * @param repoPattern when set, carry only for repos it fully matches
     */
    @ConfigurationProperties("sba.handoffs")
    public record Settings(
            @DefaultValue("false") boolean carryForward,
            @DefaultValue("true") boolean loopLedger,
            @DefaultValue("20") int carryCap,
            @DefaultValue("168") int loopExpiryHours,
            String checkpointPattern,
            String sessionPattern,
            String repoPattern) {

        public static Settings defaults() {
            return new Settings(false, true, 20, 168, null, null, null);
        }

        public Settings withCarryForward(boolean carry) {
            return new Settings(
                    carry, loopLedger, carryCap, loopExpiryHours, checkpointPattern, sessionPattern, repoPattern);
        }

        public Settings withLoopLedger(boolean ledger) {
            return new Settings(
                    carryForward, ledger, carryCap, loopExpiryHours, checkpointPattern, sessionPattern, repoPattern);
        }

        public Settings withCarryCap(int cap) {
            return new Settings(
                    carryForward, loopLedger, cap, loopExpiryHours, checkpointPattern, sessionPattern, repoPattern);
        }

        public Settings withLoopExpiryHours(int hours) {
            return new Settings(
                    carryForward, loopLedger, carryCap, hours, checkpointPattern, sessionPattern, repoPattern);
        }

        public Settings withCheckpointPattern(String pattern) {
            return new Settings(
                    carryForward, loopLedger, carryCap, loopExpiryHours, pattern, sessionPattern, repoPattern);
        }
    }

    /**
     * What a new handoff accounts against.
     *
     * @param predecessors the handoffs it replaces
     * @param ledger set-aside loops it can bring back or close
     * @param rules what happens to earlier loops it says nothing about
     */
    public record Plan(List<Handoff> predecessors, Ledger ledger, Rules rules) {

        /** A handoff that replaces nothing and can name no earlier loop. */
        public static Plan none() {
            return new Plan(List.of(), Ledger.none(), Rules.ledgerOnly());
        }
    }

    private final HandoffHistory history;
    private final Clock clock;
    private final boolean carry;
    private final boolean ledger;
    private final int cap;
    private final int expiryHours;
    private final Pattern checkpoint;
    private final Pattern sessions;
    private final Pattern repos;

    @Autowired
    public HandoffCarryForward(HandoffHistory history, Settings settings, Clock clock) {
        this.history = history;
        this.clock = clock;
        this.carry = settings.carryForward();
        this.ledger = settings.loopLedger();
        this.cap = settings.carryCap();
        this.expiryHours = settings.loopExpiryHours();
        this.checkpoint = compile("sba.handoffs.checkpoint-pattern", settings.checkpointPattern(), Pattern.MULTILINE);
        this.sessions = compile("sba.handoffs.session-pattern", settings.sessionPattern(), 0);
        this.repos = compile("sba.handoffs.repo-pattern", settings.repoPattern(), 0);
    }

    public HandoffCarryForward(HandoffHistory history, Settings settings) {
        this(history, settings, Clock.systemUTC());
    }

    /** Whether a handoff from this session and repo copies earlier loops it does not mention. */
    public boolean appliesTo(String clientSessionId, String repo) {
        if (!carry) {
            return false;
        }
        if (sessions != null
                && (clientSessionId == null
                        || !sessions.matcher(clientSessionId).matches())) {
            return false;
        }

        return repos == null || (repo != null && repos.matcher(repo.strip()).matches());
    }

    public boolean isCheckpoint(String contextSummary) {
        return HandoffLoops.isCheckpoint(contextSummary, checkpoint);
    }

    /**
     * What a new handoff from this session accounts against, or nothing when handoffs here are
     * stored exactly as given.
     *
     * <p>It replaces its session's current handoff, and an authored handoff also replaces any other
     * session's current handoff whose short id its summary names.
     */
    public Optional<Plan> plan(String clientSessionId, String repo, String contextSummary) {
        boolean carries = appliesTo(clientSessionId, repo);
        if (!carries && !ledger) {
            return Optional.empty();
        }
        Rules rules = new Rules(carries, cap);
        List<Handoff> session = history.sessionHandoffs(clientSessionId, SESSION_HISTORY_LIMIT);
        Optional<Handoff> authored = firstAuthored(session);

        if (isCheckpoint(contextSummary)) {
            if (authored.isPresent()) {
                // Nothing ever replaces this checkpoint, so it must not take a loop off the record.
                return Optional.of(new Plan(List.of(), Ledger.none(), rules));
            }
            // A checkpoint replaces only an earlier checkpoint of a session that wrote no handoff itself.
            List<Handoff> replaced = session.isEmpty() ? List.of() : List.of(session.getFirst());

            return Optional.of(new Plan(replaced, ledgerOver(session), rules));
        }

        List<Handoff> predecessors = new ArrayList<>();
        List<Handoff> chain = new ArrayList<>(session);
        if (authored.isPresent()) {
            if (!namedLater(authored.get())) {
                predecessors.add(authored.get());
            }
        } else if (!session.isEmpty()) {
            predecessors.add(session.getFirst());
        }

        for (Handoff named : history.namedIn(contextSummary, NAMED_LIMIT)) {
            List<Handoff> theirs = takenOver(named, clientSessionId, contextSummary, predecessors);
            if (!theirs.isEmpty()) {
                predecessors.add(named);
                chain.addAll(theirs);
            }
        }

        return Optional.of(new Plan(List.copyOf(predecessors), ledgerOver(chain), rules));
    }

    @Override
    public UnaccountedLoops unaccounted(String repo, int withinHours, int limit, String state) {
        String wanted = UnaccountedLoops.stateFilter(state);
        int hours = Math.max(1, Math.min(withinHours <= 0 ? DEFAULT_WITHIN_HOURS : withinHours, MAX_WITHIN_HOURS));
        int pageSize = Math.max(1, Math.min(limit <= 0 ? DEFAULT_LIMIT : limit, MAX_LIMIT));
        Instant now = clock.instant();
        Instant quietBefore = expiryHours <= 0 ? null : now.minus(Duration.ofHours(expiryHours));
        String repoFilter = repo == null || repo.isBlank() ? null : stripTrailingSlash(repo.strip());

        List<Handoff> handoffs = history.since(now.minus(Duration.ofHours(hours)), UNACCOUNTED_SCAN_LIMIT);
        List<Handoff> standing = HandoffLoops.standing(handoffs, checkpoint);
        Set<String> onCurrentHandoff = new HashSet<>();
        List<UnaccountedLoops.Item> items = new ArrayList<>();

        for (Handoff head : standing) {
            boolean listed = repoFilter == null || underRepo(head.repo(), repoFilter);
            // A session that has recorded nothing for this long has ended; nobody is working its loops.
            String loopState = before(lastActive(head), quietBefore) ? UnaccountedLoops.EXPIRED : UnaccountedLoops.OPEN;
            for (Loop loop : head.loops()) {
                onCurrentHandoff.add(loop.id());
                if (listed) {
                    items.add(item(loop.id(), loop.text(), loop.origin(), head, loop.carried(), loopState));
                }
            }
        }

        for (Outstanding aside : Ledger.of(oldestFirst(handoffs)).outstanding().values()) {
            SetAside loop = aside.loop();
            Handoff by = aside.by();
            if (onCurrentHandoff.contains(loop.id()) || (repoFilter != null && !underRepo(by.repo(), repoFilter))) {
                continue;
            }
            String loopState =
                    before(by.observedAt(), quietBefore) ? UnaccountedLoops.EXPIRED : UnaccountedLoops.SET_ASIDE;
            items.add(item(loop.id(), loop.loop(), loop.origin(), by, false, loopState));
        }

        UnaccountedLoops.Counts counts = new UnaccountedLoops.Counts(
                count(items, UnaccountedLoops.OPEN),
                count(items, UnaccountedLoops.SET_ASIDE),
                count(items, UnaccountedLoops.EXPIRED));
        List<UnaccountedLoops.Item> matching = new ArrayList<>(items.stream()
                .filter(item -> UnaccountedLoops.ALL.equals(wanted) || wanted.equals(item.state()))
                .toList());
        // Oldest first; a loop with no recorded time sorts first, since it predates the records.
        matching.sort(Comparator.comparing((UnaccountedLoops.Item item) ->
                        item.since() == null ? Instant.MIN : Instant.parse(item.since()))
                .thenComparing(UnaccountedLoops.Item::handoff)
                .thenComparing(UnaccountedLoops.Item::id));
        int total = matching.size();
        List<UnaccountedLoops.Item> page = total > pageSize ? matching.subList(0, pageSize) : matching;

        return new UnaccountedLoops(hours, total, total > page.size(), List.copyOf(page), wanted, counts, expiryHours);
    }

    private static UnaccountedLoops.Item item(
            String id, String loop, Origin origin, Handoff handoff, boolean carried, String state) {
        return new UnaccountedLoops.Item(
                loop,
                origin.since() == null ? null : origin.since().toString(),
                origin.eventId(),
                handoff.id(),
                handoff.source(),
                handoff.clientSessionId(),
                handoff.repo(),
                carried,
                id,
                state);
    }

    private static int count(List<UnaccountedLoops.Item> items, String state) {
        return (int) items.stream().filter(item -> state.equals(item.state())).count();
    }

    /** When the handoff's session last recorded anything; the handoff itself counts. */
    private static Instant lastActive(Handoff handoff) {
        Instant seen = handoff.sessionLastSeen();

        return seen == null || seen.isBefore(handoff.observedAt()) ? handoff.observedAt() : seen;
    }

    private static boolean before(Instant when, Instant cutoff) {
        return cutoff != null && when != null && when.isBefore(cutoff);
    }

    /** The named handoff's session history when a new handoff naming it takes its loops over. */
    private List<Handoff> takenOver(Handoff named, String clientSessionId, String summary, List<Handoff> chosen) {
        String shortId = named.shortId();
        if (shortId.isEmpty() || !summary.contains(shortId)) {
            return List.of();
        }
        if (named.clientSessionId() != null && named.clientSessionId().equals(clientSessionId)) {
            return List.of();
        }
        if (isCheckpoint(named.contextSummary()) || chosen.stream().anyMatch(h -> h.id().equals(named.id()))) {
            return List.of();
        }
        // Only a session's current handoff can be replaced; an older one was replaced already.
        List<Handoff> theirs = history.sessionHandoffs(named.clientSessionId(), SESSION_HISTORY_LIMIT);
        Optional<Handoff> head = firstAuthored(theirs);
        if (head.isEmpty() || !head.get().id().equals(named.id()) || namedLater(named)) {
            return List.of();
        }

        return theirs;
    }

    /** Whether a later authored handoff already named this one, which took its loops over. */
    private boolean namedLater(Handoff handoff) {
        String shortId = handoff.shortId();
        if (shortId.isEmpty()) {
            return false;
        }

        return history.laterMentioning(shortId, handoff.observedAt(), LATER_LIMIT).stream()
                .anyMatch(later -> !later.id().equals(handoff.id())
                        && !isCheckpoint(later.contextSummary())
                        && later.contextSummary().contains(shortId));
    }

    private Optional<Handoff> firstAuthored(List<Handoff> newestFirst) {
        return newestFirst.stream()
                .filter(handoff -> !isCheckpoint(handoff.contextSummary()))
                .findFirst();
    }

    /**
     * What these handoffs set aside and never settled. An id that is not among them is looked up
     * across every session, which is read only when that happens.
     */
    private Ledger ledgerOver(List<Handoff> chain) {
        return Ledger.of(oldestFirst(chain)).withWider(this::everySession);
    }

    private Ledger everySession() {
        Instant since = clock.instant().minus(Duration.ofHours(MAX_WITHIN_HOURS));
        List<Handoff> all = history.since(since, UNACCOUNTED_SCAN_LIMIT);

        return Ledger.of(oldestFirst(all)).holding(HandoffLoops.standing(all, checkpoint));
    }

    private static List<Handoff> oldestFirst(List<Handoff> handoffs) {
        Map<String, Handoff> byId = new LinkedHashMap<>();
        for (Handoff handoff : handoffs) {
            byId.putIfAbsent(handoff.id(), handoff);
        }
        List<Handoff> ordered = new ArrayList<>(byId.values());
        ordered.sort(Comparator.comparing(Handoff::observedAt).thenComparing(Handoff::id));

        return ordered;
    }

    private static boolean underRepo(String repo, String filter) {
        if (repo == null) {
            return false;
        }
        String normalized = stripTrailingSlash(repo.strip());

        return normalized.equals(filter) || normalized.startsWith(filter + "/");
    }

    private static String stripTrailingSlash(String path) {
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static Pattern compile(String property, String regex, int flags) {
        if (regex == null || regex.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(regex, flags);
        } catch (PatternSyntaxException ex) {
            throw new IllegalArgumentException(property + " is not a valid regular expression: " + ex.getMessage(), ex);
        }
    }
}
