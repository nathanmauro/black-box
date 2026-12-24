package dev.nathan.sbaagentic.recording.internal.domain;

import dev.nathan.sbaagentic.recording.ClosedLoop;
import dev.nathan.sbaagentic.recording.OpenLoopIds;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Open-loop accounting across a chain of handoffs.
 *
 * <p>A session's later handoff replaces its earlier ones, and a handoff from any session replaces
 * another session's current handoff when it takes that one over explicitly. Every handoff records what
 * it replaced under {@link #REPLACES}, even when that is nothing. A handoff stored before that record
 * existed replaced any handoff whose id's first eight characters its summary names, and is still read
 * that way. A checkpoint (a
 * handoff an automated hook files, recognized by a configured pattern) never replaces an authored
 * handoff, and it stands only for a session that wrote none of its own. These are the rules a
 * reader showing each session's current handoff applies.
 *
 * <p>Every loop has a stable id ({@link OpenLoopIds}). When a handoff replaces another, each loop the
 * replaced one left open gets exactly one outcome on the new one: kept, reworded under the same id,
 * closed, carried forward, or set aside. A loop that is set aside is off the handoff but still on
 * record, so it can be closed or brought back by id later; nothing is dropped without a trace.
 */
public final class HandoffLoops {

    public static final int SHORT_ID = 8;

    /** Only the opening of a summary is searched for the checkpoint pattern. */
    public static final int CHECKPOINT_OPENING_CHARS = 600;

    public static final String CARRIED_LOOPS = "carriedLoops";
    public static final String REPEATED_LOOPS = "repeatedLoops";
    public static final String CLOSED_LOOPS = "closedLoops";
    public static final String SET_ASIDE_LOOPS = "setAsideLoops";
    public static final String REPLACES = "replaces";

    /** Set aside because carry-forward is off and the new handoff did not state the loop again. */
    public static final String NOT_RESTATED = "not-restated";

    /** Set aside because the new handoff already carried as many loops as the cap allows. */
    public static final String OVER_CAP = "cap";

    private HandoffLoops() {}

    /** Where and when a loop was first stated. */
    public record Origin(String eventId, Instant since) {}

    /**
     * One open loop on a stored handoff.
     *
     * @param touched when a handoff last stated it, as opposed to carrying it
     * @param carried whether this handoff carried it rather than stating it
     * @param supersedes ids of earlier loops this one took the place of on this handoff
     */
    public record Loop(
            String id, String text, Origin origin, Instant touched, boolean carried, List<String> supersedes) {

        public Loop {
            supersedes = supersedes == null ? List.of() : List.copyOf(supersedes);
        }
    }

    /**
     * A loop that left a handoff without being closed.
     *
     * @param from the handoff that last held it
     * @param reason {@link #NOT_RESTATED} or {@link #OVER_CAP}
     * @param supersedes ids of loops with the same words that were counted as this one
     */
    public record SetAside(
            String id,
            String loop,
            Origin origin,
            Instant touched,
            String from,
            String reason,
            List<String> supersedes) {

        public SetAside {
            supersedes = supersedes == null ? List.of() : List.copyOf(supersedes);
        }
    }

    /** A set-aside loop nothing has closed or brought back, and the handoff that set it aside. */
    public record Outstanding(SetAside loop, Handoff by) {}

    /**
     * What a handoff can name beyond the loops on the handoffs it replaces.
     *
     * @param outstanding set-aside loops by id
     * @param closed ids already closed
     * @param held ids open on some session's current handoff, and that handoff's id
     * @param wider a larger ledger, read only when an id is not found here
     */
    public record Ledger(
            Map<String, Outstanding> outstanding,
            Set<String> closed,
            Map<String, String> held,
            Supplier<Ledger> wider) {

        private static final Ledger NONE = new Ledger(Map.of(), Set.of(), Map.of(), null);

        public static Ledger none() {
            return NONE;
        }

        /** Folds handoffs, oldest first, into what is still set aside after the last of them. */
        public static Ledger of(List<Handoff> oldestFirst) {
            Map<String, Outstanding> outstanding = new LinkedHashMap<>();
            Set<String> closed = new HashSet<>();
            for (Handoff handoff : oldestFirst) {
                for (Loop loop : handoff.loops()) {
                    outstanding.remove(loop.id());
                    loop.supersedes().forEach(outstanding::remove);
                }
                for (String id : handoff.closedIds()) {
                    outstanding.remove(id);
                    closed.add(id);
                }
                for (SetAside aside : handoff.setAside()) {
                    outstanding.put(aside.id(), new Outstanding(aside, handoff));
                }
            }

            return new Ledger(
                    Collections.unmodifiableMap(outstanding), Collections.unmodifiableSet(closed), Map.of(), null);
        }

        /** This ledger, also knowing which current handoff holds each of these open loops. */
        public Ledger holding(List<Handoff> standing) {
            Map<String, String> holders = new HashMap<>();
            for (Handoff head : standing) {
                for (Loop loop : head.loops()) {
                    holders.putIfAbsent(loop.id(), head.id());
                }
            }

            return new Ledger(outstanding, closed, Collections.unmodifiableMap(holders), wider);
        }

        /** This ledger, falling back to another that is loaded at most once. */
        public Ledger withWider(Supplier<Ledger> load) {
            Ledger[] loaded = new Ledger[1];

            return new Ledger(outstanding, closed, held, () -> {
                if (loaded[0] == null) {
                    loaded[0] = load.get();
                }

                return loaded[0];
            });
        }
    }

    /**
     * A stored handoff as loop accounting reads it.
     *
     * @param setAside loops this handoff took off the chain without closing
     * @param closedIds ids this handoff closed
     * @param sessionLastSeen when the handoff's session last recorded anything, when known
     * @param replaces ids of the handoffs this one replaced; {@code null} when it was stored before
     *     handoffs recorded that, and its summary has to answer instead
     */
    public record Handoff(
            String id,
            String clientSessionId,
            String source,
            String repo,
            Instant observedAt,
            String contextSummary,
            List<Loop> loops,
            List<SetAside> setAside,
            Set<String> closedIds,
            Instant sessionLastSeen,
            Set<String> replaces) {

        public Handoff {
            loops = loops == null ? List.of() : List.copyOf(loops);
            setAside = setAside == null ? List.of() : List.copyOf(setAside);
            closedIds = closedIds == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(closedIds));
            contextSummary = contextSummary == null ? "" : contextSummary;
            replaces = replaces == null ? null : Set.copyOf(replaces);
        }

        /** Whether this handoff, stored later, replaced another session's handoff. */
        public boolean replaced(Handoff earlier) {
            if (replaces != null) {
                return replaces.contains(earlier.id());
            }

            return !earlier.shortId().isEmpty() && contextSummary.contains(earlier.shortId());
        }

        public String shortId() {
            return id == null || id.length() < SHORT_ID ? "" : id.substring(0, SHORT_ID);
        }

        public List<String> openLoops() {
            return loops.stream().map(Loop::text).toList();
        }

        public Handoff seen(Instant lastSeen) {
            return new Handoff(
                    id,
                    clientSessionId,
                    source,
                    repo,
                    observedAt,
                    contextSummary,
                    loops,
                    setAside,
                    closedIds,
                    lastSeen,
                    replaces);
        }

        /** A handoff that stated every one of its loops itself. */
        public static Handoff of(
                String id,
                String clientSessionId,
                String source,
                String repo,
                Instant observedAt,
                String contextSummary,
                List<String> openLoops) {
            Origin own = new Origin(id, observedAt);
            List<Loop> loops = new ArrayList<>();
            for (String text : openLoops) {
                loops.add(new Loop(OpenLoopIds.derived(id, text), text, own, observedAt, false, List.of()));
            }

            return new Handoff(
                    id,
                    clientSessionId,
                    source,
                    repo,
                    observedAt,
                    contextSummary,
                    loops,
                    List.of(),
                    Set.of(),
                    null,
                    null);
        }

        /** Builds a handoff from its stored metadata, reading the records loop accounting wrote. */
        public static Handoff fromMetadata(
                String id, String clientSessionId, String source, Instant observedAt, Map<String, Object> metadata) {
            Map<String, Object> meta = metadata == null ? Map.of() : metadata;
            Map<String, Map<?, ?>> carriedRows = OpenLoopIds.rows(meta.get(CARRIED_LOOPS));
            Map<String, Map<?, ?>> repeatedRows = OpenLoopIds.rows(meta.get(REPEATED_LOOPS));
            Origin own = new Origin(id, observedAt);

            List<Loop> loops = new ArrayList<>();
            for (String text : strings(meta.get("openLoops"))) {
                String key = normalize(text);
                Map<?, ?> row = carriedRows.get(key);
                boolean carried = row != null;
                if (row == null) {
                    row = repeatedRows.get(key);
                }
                Origin origin = originOf(row, own);
                // A loop this handoff stated was touched now; a carried one keeps its earlier time.
                Instant touched =
                        carried ? firstNonNull(instant(text(row.get("touched"))), origin.since()) : observedAt;
                loops.add(new Loop(
                        OpenLoopIds.idOf(id, text, row),
                        text,
                        origin,
                        touched,
                        carried,
                        ids(row == null ? null : row.get("supersedes"))));
            }

            List<SetAside> setAside = new ArrayList<>();
            for (Map<?, ?> row : maps(meta.get(SET_ASIDE_LOOPS))) {
                String loopId = OpenLoopIds.canonical(text(row.get("id")));
                String loop = text(row.get("loop"));
                if (loopId == null || loop == null) {
                    continue;
                }
                Origin origin = originOf(row, own);
                setAside.add(new SetAside(
                        loopId,
                        loop,
                        origin,
                        firstNonNull(instant(text(row.get("touched"))), origin.since()),
                        text(row.get("from")),
                        text(row.get("reason")),
                        ids(row.get("supersedes"))));
            }

            Set<String> closedIds = new LinkedHashSet<>();
            for (Map<?, ?> row : maps(meta.get(CLOSED_LOOPS))) {
                if (!"true".equals(String.valueOf(row.get("matched")))) {
                    continue;
                }
                String closedId = OpenLoopIds.canonical(text(row.get("id")));
                // A close written before loops had ids names its loop by origin and wording.
                if (closedId == null && text(row.get("origin")) != null && text(row.get("loop")) != null) {
                    closedId = OpenLoopIds.derived(text(row.get("origin")), text(row.get("loop")));
                }
                if (closedId != null) {
                    closedIds.add(closedId);
                }
            }

            return new Handoff(
                    id,
                    clientSessionId,
                    source,
                    text(meta.get("repo")),
                    observedAt,
                    text(meta.get("contextSummary")),
                    loops,
                    setAside,
                    closedIds,
                    null,
                    meta.get(REPLACES) instanceof List<?> ? new LinkedHashSet<>(strings(meta.get(REPLACES))) : null);
        }
    }

    /** How a loop came to be on a new handoff. */
    public enum State {
        NEW,
        KEPT,
        REWORDED,
        RESTORED,
        CARRIED;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * One loop on the new handoff.
     *
     * @param id the loop's id; {@code null} for a loop first stated here, whose id follows from the
     *     event id once the handoff is stored
     * @param origin where it was first stated; {@code null} for a loop first stated here
     * @param touched when it was last stated, for a carried loop; {@code null} means now
     * @param from the handoff it was taken from, when it existed before
     * @param supersedes ids of earlier loops this one takes the place of
     */
    public record Entry(
            String id,
            String loop,
            State state,
            Origin origin,
            Instant touched,
            String from,
            List<String> supersedes) {}

    /**
     * One explicit close.
     *
     * @param id the closed loop's id, when the close matched
     * @param loop the closed loop's stored text, when the close matched
     * @param matchedBy {@code id}, or {@code text} for the wording fallback
     * @param replacedBy for a superseded loop, the id of the loop that replaced it
     * @param reason why the close matched nothing
     */
    public record Closed(
            ClosedLoop close,
            boolean matched,
            String id,
            String loop,
            String matchedBy,
            String from,
            Origin origin,
            String replacedBy,
            String reason) {}

    /**
     * A reference the handoff made that named nothing usable.
     *
     * @param ref the id or wording as given
     * @param where {@code openLoops}, {@code closedLoops} or {@code takesOver}
     */
    public record Unresolved(String ref, String where, String reason) {}

    /**
     * The accounting for one new handoff.
     *
     * @param entries the handoff's open loops: the caller's, then any kept implicitly, then carried
     * @param closed the caller's closes, in the order given
     * @param setAside loops of the replaced handoffs that are neither on this one nor closed
     */
    public record Account(
            List<Entry> entries,
            List<Closed> closed,
            List<SetAside> setAside,
            List<String> replaces,
            List<Unresolved> unresolved) {

        public List<String> openLoops() {
            return entries.stream().map(Entry::loop).toList();
        }

        public List<Entry> carried() {
            return entries.stream()
                    .filter(entry -> entry.state() == State.CARRIED)
                    .toList();
        }

        public List<String> unmatched() {
            return closed.stream()
                    .filter(entry -> !entry.matched())
                    .map(entry -> entry.close().ref())
                    .toList();
        }

        /**
         * The id of each open loop, in order, once the handoff has an event id.
         *
         * @param redact the ingest redaction, since a new loop's id follows from its stored text
         */
        public List<String> ids(String eventId, UnaryOperator<String> redact) {
            return entries.stream()
                    .map(entry ->
                            entry.id() != null ? entry.id() : OpenLoopIds.derived(eventId, redact.apply(entry.loop())))
                    .toList();
        }
    }

    /**
     * What happens to earlier loops a new handoff says nothing about.
     *
     * @param carry copy them onto the new handoff; otherwise set them aside
     * @param cap the most loops one handoff carries; zero or less means no limit
     */
    public record Rules(boolean carry, int cap) {

        public static Rules carryAll() {
            return new Rules(true, 0);
        }

        public static Rules ledgerOnly() {
            return new Rules(false, 0);
        }
    }

    /** Case and whitespace folded; the only fuzziness two loops are allowed before they differ. */
    public static String normalize(String loop) {
        return OpenLoopIds.fold(loop);
    }

    public static boolean isCheckpoint(String contextSummary, Pattern checkpoint) {
        if (checkpoint == null || contextSummary == null) {
            return false;
        }
        String opening = contextSummary.length() > CHECKPOINT_OPENING_CHARS
                ? contextSummary.substring(0, CHECKPOINT_OPENING_CHARS)
                : contextSummary;

        return checkpoint.matcher(opening).find();
    }

    /**
     * Newest-first handoffs without the ones a later handoff replaced.
     *
     * @param newestFirst handoffs ordered newest first
     */
    public static List<Handoff> standing(List<Handoff> newestFirst, Pattern checkpoint) {
        Set<String> authored = new HashSet<>();
        for (Handoff handoff : newestFirst) {
            if (!isCheckpoint(handoff.contextSummary(), checkpoint)) {
                authored.add(sessionOf(handoff));
            }
        }

        List<Handoff> standing = new ArrayList<>();
        // Handoffs stored before replacements were recorded replaced whatever their summary names.
        StringBuilder laterText = new StringBuilder();
        Set<String> laterReplaced = new HashSet<>();
        Set<String> laterSessions = new HashSet<>();
        Set<String> laterCheckpoints = new HashSet<>();

        for (Handoff handoff : newestFirst) {
            String session = sessionOf(handoff);

            if (isCheckpoint(handoff.contextSummary(), checkpoint)) {
                boolean covered =
                        !session.isEmpty() && (authored.contains(session) || laterCheckpoints.contains(session));
                if (!covered) {
                    standing.add(handoff);
                }
                if (!session.isEmpty()) {
                    laterCheckpoints.add(session);
                }
                continue;
            }

            String shortId = handoff.shortId();
            boolean namedLater = !shortId.isEmpty() && laterText.indexOf(shortId) >= 0;
            boolean replaced = namedLater || laterReplaced.contains(handoff.id());
            if (!replaced && !laterSessions.contains(session)) {
                standing.add(handoff);
            }

            if (handoff.replaces() == null) {
                laterText.append(' ').append(handoff.contextSummary());
            } else {
                laterReplaced.addAll(handoff.replaces());
            }
            if (!session.isEmpty()) {
                laterSessions.add(session);
            }
        }

        return standing;
    }

    /**
     * Accounts for every loop the predecessors left open.
     *
     * @param predecessors the handoffs the new one replaces, in the order their loops should follow
     * @param ledger set-aside loops the new handoff may bring back or close
     * @param stated the caller's open loops, already trimmed; one may open with an earlier loop's id
     * @param closes the caller's explicit closes
     * @param redact the ingest redaction, so a caller's raw text compares like the stored text
     */
    public static Account account(
            List<Handoff> predecessors,
            Ledger ledger,
            List<String> stated,
            List<ClosedLoop> closes,
            UnaryOperator<String> redact,
            Rules rules) {
        return new LoopAccounting(predecessors, ledger, redact).run(stated, closes, rules);
    }

    /** Accounting that carries every loop the new handoff neither states nor closes, without a cap. */
    public static Account carry(
            List<Handoff> predecessors, List<String> newLoops, List<ClosedLoop> closes, UnaryOperator<String> redact) {
        return account(predecessors, Ledger.none(), newLoops, closes, redact, Rules.carryAll());
    }

    /** The metadata an account records, so later handoffs and readers keep each loop's id and origin. */
    public static void writeMetadata(Map<String, Object> metadata, Account account) {
        List<Map<String, Object>> carried = new ArrayList<>();
        List<Map<String, Object>> repeated = new ArrayList<>();
        for (Entry entry : account.entries()) {
            // A loop first stated here needs no record: its id and origin follow from this handoff.
            if (entry.origin() == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("loop", entry.loop());
            if (entry.id() != null) {
                row.put("id", entry.id());
            }
            if (entry.state() == State.CARRIED) {
                row.put("from", entry.from());
            }
            putOrigin(row, entry.origin());
            if (entry.state() == State.CARRIED && entry.touched() != null) {
                row.put("touched", entry.touched().toString());
            }
            if (entry.state() == State.REWORDED || entry.state() == State.RESTORED) {
                row.put("state", entry.state().label());
            }
            if (!entry.supersedes().isEmpty()) {
                row.put("supersedes", entry.supersedes());
            }
            (entry.state() == State.CARRIED ? carried : repeated).add(row);
        }
        putRows(metadata, CARRIED_LOOPS, carried);
        putRows(metadata, REPEATED_LOOPS, repeated);

        List<Map<String, Object>> closed = new ArrayList<>();
        for (Closed entry : account.closed()) {
            Map<String, Object> row = new LinkedHashMap<>();
            String id = entry.matched() ? entry.id() : entry.close().id();
            String loop = entry.matched() ? entry.loop() : entry.close().loop();
            if (id != null) {
                row.put("id", id);
            }
            if (loop != null) {
                row.put("loop", loop);
            }
            row.put("outcome", entry.close().outcome());
            if (entry.close().note() != null) {
                row.put("note", entry.close().note());
            }
            row.put("matched", entry.matched());
            if (entry.matched()) {
                row.put("matchedBy", entry.matchedBy());
                if (entry.replacedBy() != null) {
                    row.put("replacedBy", entry.replacedBy());
                }
                row.put("from", entry.from());
                putOrigin(row, entry.origin());
            } else {
                row.put("reason", entry.reason());
            }
            closed.add(row);
        }
        putRows(metadata, CLOSED_LOOPS, closed);

        List<Map<String, Object>> setAside = new ArrayList<>();
        for (SetAside entry : account.setAside()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", entry.id());
            row.put("loop", entry.loop());
            putOrigin(row, entry.origin());
            if (entry.touched() != null) {
                row.put("touched", entry.touched().toString());
            }
            row.put("from", entry.from());
            row.put("reason", entry.reason());
            if (!entry.supersedes().isEmpty()) {
                row.put("supersedes", entry.supersedes());
            }
            setAside.add(row);
        }
        putRows(metadata, SET_ASIDE_LOOPS, setAside);

        // Written even when empty: that is what tells a reader not to look for ids in the summary.
        metadata.put(REPLACES, account.replaces());
    }

    static boolean earlier(Origin candidate, Origin known) {
        if (candidate == null || candidate.since() == null) {
            return false;
        }

        return known == null || known.since() == null || candidate.since().isBefore(known.since());
    }

    private static void putRows(Map<String, Object> metadata, String key, List<Map<String, Object>> rows) {
        if (!rows.isEmpty()) {
            metadata.put(key, rows);
        }
    }

    private static void putOrigin(Map<String, Object> row, Origin origin) {
        if (origin == null) {
            return;
        }
        row.put("origin", origin.eventId());
        if (origin.since() != null) {
            row.put("since", origin.since().toString());
        }
    }

    private static Origin originOf(Map<?, ?> row, Origin own) {
        String origin = row == null ? null : text(row.get("origin"));

        return origin == null ? own : new Origin(origin, instant(text(row.get("since"))));
    }

    private static String sessionOf(Handoff handoff) {
        return handoff.clientSessionId() == null ? "" : handoff.clientSessionId();
    }

    private static Instant firstNonNull(Instant first, Instant second) {
        return first != null ? first : second;
    }

    private static List<Map<?, ?>> maps(Object rows) {
        List<Map<?, ?>> out = new ArrayList<>();
        if (rows instanceof List<?> list) {
            for (Object row : list) {
                if (row instanceof Map<?, ?> map) {
                    out.add(map);
                }
            }
        }

        return out;
    }

    private static List<String> ids(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                String id = item == null ? null : OpenLoopIds.canonical(item.toString());
                if (id != null) {
                    out.add(id);
                }
            }
        }

        return out;
    }

    private static Instant instant(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString();

        return text.isBlank() ? null : text;
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null && !item.toString().isBlank()) {
                out.add(item.toString());
            }
        }

        return out;
    }
}
