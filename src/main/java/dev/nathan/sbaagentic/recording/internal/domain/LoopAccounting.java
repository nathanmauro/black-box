package dev.nathan.sbaagentic.recording.internal.domain;

import dev.nathan.sbaagentic.recording.ClosedLoop;
import dev.nathan.sbaagentic.recording.OpenLoopIds;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Account;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Closed;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Entry;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Handoff;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Ledger;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Loop;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Origin;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Outstanding;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Rules;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.SetAside;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.State;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Unresolved;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * One new handoff's accounting, set against the loops the handoffs it replaces left open.
 *
 * <p>The caller's loops are settled first, then plain closes, then closes that name a replacement,
 * and whatever earlier loop is still undecided after that is carried or set aside. No two loops on
 * the new handoff may read the same once case and whitespace are folded, because a handoff's
 * per-loop records are found by that folded text.
 */
final class LoopAccounting {

    private static final String IN_OPEN_LOOPS = "openLoops";
    private static final String IN_CLOSED_LOOPS = "closedLoops";

    private final Ledger ledger;
    private final UnaryOperator<String> redact;
    private final List<String> replaces = new ArrayList<>();

    private final List<Prior> priors = new ArrayList<>();
    private final Map<String, Prior> priorById = new HashMap<>();
    private final Map<String, Prior> priorByWords = new HashMap<>();
    // An id an earlier handoff already replaced, and the id that took its place.
    private final Map<String, String> supersededBy = new HashMap<>();

    private final List<Slot> slots = new ArrayList<>();
    private final Map<String, Slot> slotByWords = new HashMap<>();
    private final Map<String, Slot> restored = new HashMap<>();
    private final Set<String> closedAside = new HashSet<>();
    private final List<Unresolved> unresolved = new ArrayList<>();

    private Map<String, Outstanding> asideByWords;

    LoopAccounting(List<Handoff> predecessors, Ledger ledger, UnaryOperator<String> redact) {
        this.ledger = ledger == null ? Ledger.none() : ledger;
        this.redact = redact;
        for (Handoff predecessor : predecessors) {
            if (!replaces.contains(predecessor.id())) {
                replaces.add(predecessor.id());
            }
            for (Loop loop : predecessor.loops()) {
                addPrior(loop, predecessor.id());
            }
        }
        for (Outstanding aside : this.ledger.outstanding().values()) {
            for (String old : aside.loop().supersedes()) {
                supersededBy.putIfAbsent(old, aside.loop().id());
            }
        }
    }

    Account run(List<String> stated, List<ClosedLoop> closes, Rules rules) {
        for (String loop : stated == null ? List.<String>of() : stated) {
            state(loop);
        }

        List<ClosedLoop> requested = closes == null ? List.of() : closes;
        Closed[] closed = new Closed[requested.size()];
        // Plain closes go first, so a loop named as a replacement is already known to be closed or not.
        for (int i = 0; i < closed.length; i++) {
            if (!ClosedLoop.SUPERSEDED.equals(requested.get(i).outcome())) {
                closed[i] = close(requested.get(i));
            }
        }
        for (int i = 0; i < closed.length; i++) {
            if (closed[i] == null) {
                closed[i] = supersede(requested.get(i));
            }
        }
        for (Closed entry : closed) {
            if (!entry.matched()) {
                unresolved.add(new Unresolved(entry.close().ref(), IN_CLOSED_LOOPS, entry.reason()));
            }
        }

        List<Entry> entries = new ArrayList<>();
        for (Slot slot : slots) {
            entries.add(slot.entry());
        }

        List<Prior> undecided = priors.stream()
                .filter(prior -> prior.slot == null && !prior.closed)
                .toList();
        Set<Prior> carried = rules.carry() ? withinCap(undecided, rules.cap()) : Set.of();
        String reason = rules.carry() ? HandoffLoops.OVER_CAP : HandoffLoops.NOT_RESTATED;
        List<SetAside> setAside = new ArrayList<>();
        for (Prior prior : undecided) {
            if (carried.contains(prior)) {
                entries.add(prior.carried());
            } else {
                setAside.add(prior.setAside(reason));
            }
        }

        return new Account(
                List.copyOf(entries),
                List.of(closed),
                List.copyOf(setAside),
                List.copyOf(replaces),
                List.copyOf(unresolved));
    }

    private void addPrior(Loop loop, String from) {
        // The same loop on two replaced handoffs is one loop; the first one read speaks for it.
        if (priorById.containsKey(loop.id())) {
            return;
        }
        for (String old : loop.supersedes()) {
            supersededBy.putIfAbsent(old, loop.id());
        }

        String words = HandoffLoops.normalize(loop.text());
        Prior sameWords = priorByWords.get(words);
        if (sameWords != null) {
            sameWords.merge(loop);
            priorById.put(loop.id(), sameWords);

            return;
        }

        Prior prior = new Prior(loop, words, from);
        priors.add(prior);
        priorById.put(loop.id(), prior);
        priorByWords.put(words, prior);
    }

    /** Settles one entry of the caller's open loops. */
    private void state(String raw) {
        OpenLoopIds.Reference ref = OpenLoopIds.reference(raw);
        if (ref.id() == null) {
            stateWords(ref.text());

            return;
        }

        Prior prior = priorById.get(ref.id());
        if (prior != null && prior.slot == null) {
            claim(prior, ref.text());

            return;
        }
        Outstanding aside = prior == null ? outstanding(ref.id()) : null;
        if (aside != null && !restored.containsKey(ref.id())) {
            restore(aside, ref.text());

            return;
        }

        // The id names nothing usable, so it is reported and only the words, if any, are kept.
        String reason = prior != null || aside != null ? "claimed-twice" : missing(ref.id());
        unresolved.add(new Unresolved(ref.id(), IN_OPEN_LOOPS, reason));
        stateWords(ref.text());
    }

    private void stateWords(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        String words = words(text);
        if (words.isEmpty() || slotByWords.containsKey(words)) {
            return;
        }

        Prior prior = priorByWords.get(words);
        if (prior != null && prior.slot == null && !prior.closed) {
            claim(prior, text);

            return;
        }
        // Wording brings back a set-aside loop only from this handoff's own chain: the same words in
        // an unrelated session are a different loop.
        Outstanding aside = asideByWords().get(words);
        if (aside != null && available(aside)) {
            restore(aside, text);

            return;
        }

        place(new Slot(null, text, words, State.NEW, null, null));
    }

    /** Puts an earlier loop on the new handoff, in the caller's words when they gave any. */
    private Slot claim(Prior prior, String text) {
        boolean bare = text == null || text.isBlank();
        String words = bare ? prior.words : words(text);
        State state = words.equals(prior.words) ? State.KEPT : State.REWORDED;
        Slot slot = new Slot(prior.id, bare ? prior.text : text, words, state, prior.origin, prior.from);
        prior.aliases.forEach(slot::absorbed);
        prior.slot = place(slot);

        return prior.slot;
    }

    private Slot restore(Outstanding aside, String text) {
        SetAside loop = aside.loop();
        boolean bare = text == null || text.isBlank();
        String words = bare ? HandoffLoops.normalize(loop.loop()) : words(text);
        Slot slot = new Slot(loop.id(), bare ? loop.loop() : text, words, State.RESTORED, loop.origin(), loop.from());
        Slot placed = place(slot);
        restored.put(loop.id(), placed);

        return placed;
    }

    /** Adds a loop to the new handoff, folding it into one that already reads the same. */
    private Slot place(Slot slot) {
        Slot sameWords = slotByWords.get(slot.words);
        if (sameWords != null) {
            sameWords.absorb(slot);

            return sameWords;
        }
        slots.add(slot);
        slotByWords.put(slot.words, slot);

        // A loop reworded into another earlier loop's words takes that loop's place too.
        Prior twin = priorByWords.get(slot.words);
        if (twin != null && twin.slot == null && !twin.closed && !twin.id.equals(slot.id)) {
            slot.absorbed(twin.id);
            twin.aliases.forEach(slot::absorbed);
            slot.origin = earliest(slot.origin, twin.origin);
            twin.slot = slot;
        }

        return slot;
    }

    private Closed close(ClosedLoop close) {
        Target target = target(close);
        if (target.reason() != null) {
            return unmatched(close, target.reason());
        }
        markClosed(target);

        return matched(close, target, null);
    }

    private Closed supersede(ClosedLoop close) {
        Target target = target(close);
        if (target.reason() != null) {
            // The caller believes the replacement is open; losing it would be worse than keeping it.
            if (!OpenLoopIds.isId(close.replacedBy())) {
                stateWords(close.replacedBy());
            }

            return unmatched(close, target.reason());
        }

        Replacement replacement = replacement(close.replacedBy(), target);
        if (replacement.reason() != null) {
            return unmatched(close, replacement.reason());
        }
        markClosed(target);
        Slot slot = replacement.slot();
        slot.absorbed(target.id());
        slot.origin = earliest(slot.origin, target.origin());
        if (slot.id == null) {
            slot.id = fresh(slot.origin.eventId(), slot.text);
        }

        return matched(close, target, slot.id);
    }

    /** The earlier loop a close points at, or the reason it points at nothing. */
    private Target target(ClosedLoop close) {
        if (close.id() != null) {
            Prior prior = priorById.get(close.id());
            if (prior != null) {
                return targetOf(prior, "id");
            }
            Outstanding aside = outstanding(close.id());

            return aside != null ? targetOf(aside, "id") : Target.failed(missing(close.id()));
        }

        String words = words(close.loop());
        Prior prior = priorByWords.get(words);
        if (prior != null) {
            return targetOf(prior, "text");
        }
        Outstanding aside = asideByWords().get(words);
        if (aside != null) {
            return targetOf(aside, "text");
        }

        return Target.failed(slotByWords.containsKey(words) ? "still-open" : "no-such-loop");
    }

    private static Target targetOf(Prior prior, String matchedBy) {
        if (prior.slot != null) {
            return Target.failed("still-open");
        }

        return prior.closed ? Target.failed("already-closed") : new Target(prior, null, matchedBy, null);
    }

    private Target targetOf(Outstanding aside, String matchedBy) {
        String id = aside.loop().id();
        if (restored.containsKey(id)) {
            return Target.failed("still-open");
        }

        return closedAside.contains(id) ? Target.failed("already-closed") : new Target(null, aside, matchedBy, null);
    }

    /** The loop that takes a superseded loop's place, made open on the new handoff if it is not yet. */
    private Replacement replacement(String replacedBy, Target target) {
        String id = OpenLoopIds.canonical(replacedBy);
        if (id != null) {
            return replacementById(id, target);
        }

        String words = words(replacedBy);
        if (words.isEmpty()) {
            return Replacement.failed("replacement-unknown");
        }
        if (words.equals(target.words())) {
            return Replacement.failed("replaces-itself");
        }
        Slot stated = slotByWords.get(words);
        if (stated != null) {
            return new Replacement(stated, null);
        }
        Prior prior = priorByWords.get(words);
        if (prior != null) {
            return replacementOf(prior, target);
        }
        Outstanding aside = asideByWords().get(words);
        if (aside != null) {
            return replacementOf(aside, target);
        }

        return new Replacement(place(new Slot(null, replacedBy.strip(), words, State.NEW, null, null)), null);
    }

    private Replacement replacementById(String id, Target target) {
        Prior prior = priorById.get(id);
        if (prior != null) {
            return replacementOf(prior, target);
        }
        Outstanding aside = outstanding(id);
        if (aside != null) {
            return replacementOf(aside, target);
        }
        // A loop this handoff opened as an earlier close's replacement already has its id.
        for (Slot slot : slots) {
            if (id.equals(slot.id)) {
                return new Replacement(slot, null);
            }
        }
        boolean gone = supersededBy.containsKey(id) || closedEarlier(id);

        return Replacement.failed(gone ? "replacement-closed" : "replacement-unknown");
    }

    private Replacement replacementOf(Prior prior, Target target) {
        if (prior == target.prior()) {
            return Replacement.failed("replaces-itself");
        }
        if (prior.closed) {
            return Replacement.failed("replacement-closed");
        }

        // An earlier loop named as the replacement stays open without being stated again.
        return new Replacement(prior.slot != null ? prior.slot : claim(prior, null), null);
    }

    private Replacement replacementOf(Outstanding aside, Target target) {
        String id = aside.loop().id();
        if (target.aside() != null && id.equals(target.id())) {
            return Replacement.failed("replaces-itself");
        }
        if (closedAside.contains(id)) {
            return Replacement.failed("replacement-closed");
        }
        Slot slot = restored.get(id);

        return new Replacement(slot != null ? slot : restore(aside, null), null);
    }

    private void markClosed(Target target) {
        if (target.prior() != null) {
            target.prior().closed = true;
        } else {
            closedAside.add(target.id());
        }
    }

    private Outstanding outstanding(String id) {
        Outstanding local = ledger.outstanding().get(id);
        if (local != null || ledger.wider() == null) {
            return local;
        }

        return ledger.wider().get().outstanding().get(id);
    }

    private boolean available(Outstanding aside) {
        String id = aside.loop().id();

        return !restored.containsKey(id) && !closedAside.contains(id) && !priorById.containsKey(id);
    }

    private Map<String, Outstanding> asideByWords() {
        if (asideByWords == null) {
            asideByWords = new HashMap<>();
            for (Outstanding aside : ledger.outstanding().values()) {
                asideByWords.putIfAbsent(HandoffLoops.normalize(aside.loop().loop()), aside);
            }
        }

        return asideByWords;
    }

    /** Why an id that is neither open nor set aside cannot be used. */
    private String missing(String id) {
        String current = supersededBy.get(id);
        if (current != null) {
            return "superseded-by " + current;
        }
        if (closedEarlier(id)) {
            return "already-closed";
        }
        // Open on a handoff this one does not replace: only taking that handoff over can change it.
        String holder =
                ledger.wider() == null ? null : ledger.wider().get().held().get(id);

        return holder == null ? "unknown-id" : "held-by " + shortId(holder);
    }

    private static String shortId(String eventId) {
        return eventId.length() <= HandoffLoops.SHORT_ID ? eventId : eventId.substring(0, HandoffLoops.SHORT_ID);
    }

    private boolean closedEarlier(String id) {
        if (ledger.closed().contains(id)) {
            return true;
        }

        return ledger.wider() != null && ledger.wider().get().closed().contains(id);
    }

    /** An id for a loop opened as a replacement, known before the handoff has an event id. */
    private String fresh(String originEventId, String text) {
        String stored = redact.apply(text);
        String id = OpenLoopIds.derived(originEventId, stored);
        while (taken(id)) {
            id = OpenLoopIds.derived(id, stored);
        }

        return id;
    }

    private boolean taken(String id) {
        if (priorById.containsKey(id) || supersededBy.containsKey(id)) {
            return true;
        }
        if (ledger.outstanding().containsKey(id) || ledger.closed().contains(id)) {
            return true;
        }

        return slots.stream().anyMatch(slot -> id.equals(slot.id) || slot.supersedes.contains(id));
    }

    /** A caller's text as it will read once stored, folded for comparison. */
    private String words(String text) {
        return HandoffLoops.normalize(redact.apply(text));
    }

    private static Set<Prior> withinCap(List<Prior> undecided, int cap) {
        if (cap <= 0 || undecided.size() <= cap) {
            return new HashSet<>(undecided);
        }
        List<Prior> newestFirst = new ArrayList<>(undecided);
        // The sort is stable, so loops last stated together keep the handoff's own order.
        newestFirst.sort(Comparator.comparing(Prior::lastStated).reversed());

        return new HashSet<>(newestFirst.subList(0, cap));
    }

    private static Origin earliest(Origin known, Origin candidate) {
        if (known == null) {
            return candidate;
        }

        return HandoffLoops.earlier(candidate, known) ? candidate : known;
    }

    private static Closed matched(ClosedLoop close, Target target, String replacedBy) {
        return new Closed(
                close,
                true,
                target.id(),
                target.text(),
                target.matchedBy(),
                target.from(),
                target.origin(),
                replacedBy,
                null);
    }

    private static Closed unmatched(ClosedLoop close, String reason) {
        return new Closed(close, false, null, null, null, null, null, null, reason);
    }

    /** A loop one of the replaced handoffs left open. */
    private static final class Prior {
        private String id;
        private final String text;
        private final String words;
        private Origin origin;
        private Instant touched;
        private final String from;
        // Ids of loops on other replaced handoffs that read the same and are counted as this one.
        private final List<String> aliases = new ArrayList<>();
        private Slot slot;
        private boolean closed;

        Prior(Loop loop, String words, String from) {
            this.id = loop.id();
            this.text = loop.text();
            this.words = words;
            this.origin = loop.origin();
            this.touched = loop.touched();
            this.from = from;
        }

        /** Counts a loop with the same words as this one; whichever was stated first keeps its id. */
        void merge(Loop other) {
            if (HandoffLoops.earlier(other.origin(), origin)) {
                aliases.add(id);
                id = other.id();
                origin = other.origin();
            } else {
                aliases.add(other.id());
            }
            if (other.touched() != null && (touched == null || other.touched().isAfter(touched))) {
                touched = other.touched();
            }
        }

        Instant lastStated() {
            return touched == null ? Instant.MIN : touched;
        }

        Entry carried() {
            return new Entry(id, text, State.CARRIED, origin, touched, from, List.copyOf(aliases));
        }

        SetAside setAside(String reason) {
            return new SetAside(id, text, origin, touched, from, reason, List.copyOf(aliases));
        }
    }

    /** A loop on the new handoff. */
    private static final class Slot {
        private String id;
        private final String text;
        private final String words;
        private State state;
        private Origin origin;
        private String from;
        private final List<String> supersedes = new ArrayList<>();

        Slot(String id, String text, String words, State state, Origin origin, String from) {
            this.id = id;
            this.text = text;
            this.words = words;
            this.state = state;
            this.origin = origin;
            this.from = from;
        }

        /** Takes in a second statement of the same words, which keeps the first one's wording. */
        void absorb(Slot other) {
            if (id == null && other.id != null) {
                id = other.id;
                state = other.state;
                from = other.from;
            } else {
                absorbed(other.id);
            }
            other.supersedes.forEach(this::absorbed);
            origin = earliest(origin, other.origin);
        }

        void absorbed(String other) {
            if (other != null && !other.equals(id) && !supersedes.contains(other)) {
                supersedes.add(other);
            }
        }

        Entry entry() {
            return new Entry(id, text, state, origin, null, from, List.copyOf(supersedes));
        }
    }

    /** What a close resolved to: a loop on a replaced handoff, a set-aside loop, or a reason. */
    private record Target(Prior prior, Outstanding aside, String matchedBy, String reason) {

        static Target failed(String reason) {
            return new Target(null, null, null, reason);
        }

        String id() {
            return prior != null ? prior.id : aside.loop().id();
        }

        String text() {
            return prior != null ? prior.text : aside.loop().loop();
        }

        String words() {
            return prior != null
                    ? prior.words
                    : HandoffLoops.normalize(aside.loop().loop());
        }

        String from() {
            return prior != null ? prior.from : aside.loop().from();
        }

        Origin origin() {
            return prior != null ? prior.origin : aside.loop().origin();
        }
    }

    private record Replacement(Slot slot, String reason) {

        static Replacement failed(String reason) {
            return new Replacement(null, reason);
        }
    }
}
