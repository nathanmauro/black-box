package dev.nathan.sbaagentic.recording.internal.domain;

import dev.nathan.sbaagentic.recording.ClosedLoop;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Open-loop accounting across a chain of handoffs.
 *
 * <p>A session's later handoff replaces its earlier ones, and a handoff from any session that names
 * another handoff by the first eight characters of its id replaces that one too. A checkpoint (a
 * handoff an automated hook files, recognized by a configured pattern) never replaces an authored
 * handoff, and it stands only for a session that wrote none of its own. These are the rules a
 * reader showing each session's current handoff applies; carry-forward applies the same ones so a
 * replacement never silently drops what the replaced handoff left open.
 */
public final class HandoffLoops {

    public static final int SHORT_ID = 8;

    /** Only the opening of a summary is searched for the checkpoint pattern. */
    public static final int CHECKPOINT_OPENING_CHARS = 600;

    public static final String CARRIED_LOOPS = "carriedLoops";
    public static final String REPEATED_LOOPS = "repeatedLoops";
    public static final String CLOSED_LOOPS = "closedLoops";
    public static final String REPLACES = "replaces";

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private HandoffLoops() {}

    /** Where and when a loop was first stated. */
    public record Origin(String eventId, Instant since) {}

    /**
     * A stored handoff as carry-forward reads it.
     *
     * @param origins normalized loop text to its origin, for loops an earlier handoff stated first
     * @param carried normalized text of the loops this handoff carried rather than stated
     */
    public record Handoff(
            String id,
            String clientSessionId,
            String source,
            String repo,
            Instant observedAt,
            String contextSummary,
            List<String> openLoops,
            Map<String, Origin> origins,
            Set<String> carried) {

        public Handoff {
            openLoops = openLoops == null ? List.of() : List.copyOf(openLoops);
            origins = origins == null ? Map.of() : Map.copyOf(origins);
            carried = carried == null ? Set.of() : Set.copyOf(carried);
            contextSummary = contextSummary == null ? "" : contextSummary;
        }

        public String shortId() {
            return id == null || id.length() < SHORT_ID ? "" : id.substring(0, SHORT_ID);
        }

        public Origin originOf(String loop) {
            Origin origin = origins.get(normalize(loop));

            return origin != null ? origin : new Origin(id, observedAt);
        }

        public boolean carried(String loop) {
            return carried.contains(normalize(loop));
        }

        /** Builds a handoff from its stored metadata, reading the origins carry-forward recorded. */
        public static Handoff fromMetadata(
                String id, String clientSessionId, String source, Instant observedAt, Map<String, Object> metadata) {
            Map<String, Object> meta = metadata == null ? Map.of() : metadata;
            Map<String, Origin> carriedOrigins = new HashMap<>();
            readOrigins(meta.get(CARRIED_LOOPS), carriedOrigins);
            Map<String, Origin> origins = new HashMap<>(carriedOrigins);
            readOrigins(meta.get(REPEATED_LOOPS), origins);

            return new Handoff(
                    id,
                    clientSessionId,
                    source,
                    text(meta.get("repo")),
                    observedAt,
                    text(meta.get("contextSummary")),
                    strings(meta.get("openLoops")),
                    origins,
                    carriedOrigins.keySet());
        }
    }

    /** One loop carried forward, byte-identical, from {@code from}. */
    public record Carried(String loop, String from, Origin origin) {}

    /** One loop the new handoff stated again; it keeps its first origin. */
    public record Repeated(String loop, Origin origin) {}

    /** One explicit close, matched against an earlier open loop or not. */
    public record Closed(ClosedLoop close, boolean matched, String from, Origin origin) {}

    /**
     * The accounting for one new handoff.
     *
     * @param openLoops the caller's loops, then the carried ones
     */
    public record Carry(
            List<String> openLoops,
            List<Carried> carried,
            List<Repeated> repeated,
            List<Closed> closed,
            List<String> replaces) {

        public List<String> unmatched() {
            return closed.stream()
                    .filter(entry -> !entry.matched())
                    .map(entry -> entry.close().loop())
                    .toList();
        }
    }

    /** Case and whitespace folded; the only fuzziness two loops are allowed before they differ. */
    public static String normalize(String loop) {
        if (loop == null) {
            return "";
        }

        return WHITESPACE.matcher(loop.strip()).replaceAll(" ").toLowerCase(Locale.ROOT);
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
        StringBuilder laterText = new StringBuilder();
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
            if (!namedLater && !laterSessions.contains(session)) {
                standing.add(handoff);
            }

            laterText.append(' ').append(handoff.contextSummary());
            if (!session.isEmpty()) {
                laterSessions.add(session);
            }
        }

        return standing;
    }

    /**
     * Carries every loop the predecessors left open that the new handoff neither repeats nor closes.
     *
     * @param predecessors the handoffs the new one replaces, in the order their loops should follow
     * @param newLoops the caller's open loops, already trimmed
     * @param closes the caller's explicit closes
     * @param redact the ingest redaction, so a caller's raw text compares like the stored text
     */
    public static Carry carry(
            List<Handoff> predecessors, List<String> newLoops, List<ClosedLoop> closes, UnaryOperator<String> redact) {
        Map<String, Carried> previous = new LinkedHashMap<>();
        for (Handoff predecessor : predecessors) {
            for (String loop : predecessor.openLoops()) {
                String key = normalize(loop);
                if (key.isEmpty()) {
                    continue;
                }
                Carried candidate = new Carried(loop, predecessor.id(), predecessor.originOf(loop));
                Carried known = previous.get(key);
                if (known == null || earlier(candidate.origin(), known.origin())) {
                    previous.put(key, candidate);
                }
            }
        }

        List<String> openLoops = new ArrayList<>();
        List<Repeated> repeated = new ArrayList<>();
        Set<String> stated = new HashSet<>();
        for (String loop : newLoops) {
            openLoops.add(loop);
            String key = normalize(redact.apply(loop));
            stated.add(key);
            Carried earlier = previous.get(key);
            if (earlier != null) {
                repeated.add(new Repeated(loop, earlier.origin()));
            }
        }

        List<Closed> closed = new ArrayList<>();
        Set<String> closedKeys = new HashSet<>();
        for (ClosedLoop close : closes) {
            String key = normalize(redact.apply(close.loop()));
            Carried earlier = previous.get(key);
            boolean matched = earlier != null && !stated.contains(key);
            if (matched) {
                closedKeys.add(key);
                closed.add(new Closed(close, true, earlier.from(), earlier.origin()));
            } else {
                closed.add(new Closed(close, false, null, null));
            }
        }

        List<Carried> carried = new ArrayList<>();
        for (Map.Entry<String, Carried> entry : previous.entrySet()) {
            if (stated.contains(entry.getKey()) || closedKeys.contains(entry.getKey())) {
                continue;
            }
            carried.add(entry.getValue());
            openLoops.add(entry.getValue().loop());
        }

        List<String> replaces =
                predecessors.stream().map(Handoff::id).distinct().toList();

        return new Carry(
                List.copyOf(openLoops), List.copyOf(carried), List.copyOf(repeated), List.copyOf(closed), replaces);
    }

    /** The metadata a carry records, so later handoffs and readers keep each loop's origin. */
    public static void writeMetadata(Map<String, Object> metadata, Carry carry) {
        if (!carry.carried().isEmpty()) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Carried entry : carry.carried()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("loop", entry.loop());
                row.put("from", entry.from());
                putOrigin(row, entry.origin());
                rows.add(row);
            }
            metadata.put(CARRIED_LOOPS, rows);
        }
        if (!carry.repeated().isEmpty()) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Repeated entry : carry.repeated()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("loop", entry.loop());
                putOrigin(row, entry.origin());
                rows.add(row);
            }
            metadata.put(REPEATED_LOOPS, rows);
        }
        if (!carry.closed().isEmpty()) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Closed entry : carry.closed()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("loop", entry.close().loop());
                row.put("outcome", entry.close().outcome());
                if (entry.close().note() != null) {
                    row.put("note", entry.close().note());
                }
                row.put("matched", entry.matched());
                if (entry.matched()) {
                    row.put("from", entry.from());
                    putOrigin(row, entry.origin());
                }
                rows.add(row);
            }
            metadata.put(CLOSED_LOOPS, rows);
        }
        if (!carry.replaces().isEmpty()) {
            metadata.put(REPLACES, carry.replaces());
        }
    }

    private static void putOrigin(Map<String, Object> row, Origin origin) {
        row.put("origin", origin.eventId());
        if (origin.since() != null) {
            row.put("since", origin.since().toString());
        }
    }

    private static boolean earlier(Origin candidate, Origin known) {
        if (candidate.since() == null) {
            return false;
        }

        return known.since() == null || candidate.since().isBefore(known.since());
    }

    private static String sessionOf(Handoff handoff) {
        return handoff.clientSessionId() == null ? "" : handoff.clientSessionId();
    }

    private static void readOrigins(Object rows, Map<String, Origin> origins) {
        if (!(rows instanceof List<?> list)) {
            return;
        }
        for (Object row : list) {
            if (!(row instanceof Map<?, ?> map)) {
                continue;
            }
            String loop = text(map.get("loop"));
            String origin = text(map.get("origin"));
            if (loop == null || origin == null) {
                continue;
            }
            origins.put(normalize(loop), new Origin(origin, instant(text(map.get("since")))));
        }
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
