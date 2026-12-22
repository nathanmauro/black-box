package dev.nathan.sbaagentic.recording;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The stable id of an open loop.
 *
 * <p>A loop's id is derived from the handoff that first stated it and the words it used there, so
 * every loop already stored has one and none has to be minted or migrated. Once a later handoff
 * keeps, rewords, restores or carries a loop, it stores that id beside the loop, which is how the id
 * outlives the wording it was derived from.
 */
public final class OpenLoopIds {

    public static final String PREFIX = "L-";

    private static final int HEX_CHARS = 10;
    private static final String CARRIED_LOOPS = "carriedLoops";
    private static final String REPEATED_LOOPS = "repeatedLoops";
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern ID = Pattern.compile("(?i)L-[0-9a-f]{10}");
    // An id that opens the loop: bare or bracketed, then an optional colon or dash before the words.
    private static final Pattern LEADING =
            Pattern.compile("(?is)^[\\[(]?(L-[0-9a-f]{10})(?![0-9a-z])[\\])]?\\s*(?:[:\\u2013\\u2014-]\\s*)?(.*)$");
    // An id that closes the loop, always bracketed so a sentence ending in an id is left alone.
    private static final Pattern TRAILING = Pattern.compile("(?is)^(.*\\S)\\s*[\\[(](L-[0-9a-f]{10})[\\])]$");

    private OpenLoopIds() {}

    /**
     * What a caller wrote in {@code openLoops}: an optional id naming an earlier loop, and the words.
     *
     * @param id the earlier loop's id, or {@code null} when the text names none
     * @param text the loop's words without the id; empty when only an id was given
     */
    public record Reference(String id, String text) {}

    /** Case and whitespace folded; the only fuzziness two wordings are allowed before they differ. */
    public static String fold(String loop) {
        if (loop == null) {
            return "";
        }

        return WHITESPACE.matcher(loop.strip()).replaceAll(" ").toLowerCase(Locale.ROOT);
    }

    public static boolean isId(String value) {
        return value != null && ID.matcher(value.strip()).matches();
    }

    /** The canonical spelling of an id a caller typed, or {@code null} when it is not one. */
    public static String canonical(String value) {
        if (!isId(value)) {
            return null;
        }
        String stripped = value.strip();

        return PREFIX + stripped.substring(PREFIX.length()).toLowerCase(Locale.ROOT);
    }

    /** The id of a loop first stated by {@code originEventId} in these words. */
    public static String derived(String originEventId, String loop) {
        String basis = (originEventId == null ? "" : originEventId) + "\n" + fold(loop);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(basis.getBytes(StandardCharsets.UTF_8));

            return PREFIX + HexFormat.of().formatHex(digest).substring(0, HEX_CHARS);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    /** Splits an id off the front of a loop, or off its end when bracketed there. */
    public static Reference reference(String stated) {
        String text = stated == null ? "" : stated.strip();
        Matcher leading = LEADING.matcher(text);
        if (leading.matches()) {
            return new Reference(canonical(leading.group(1)), leading.group(2).strip());
        }
        Matcher trailing = TRAILING.matcher(text);
        if (trailing.matches()) {
            return new Reference(canonical(trailing.group(2)), trailing.group(1).strip());
        }

        return new Reference(null, text);
    }

    /**
     * The id of one loop on a stored handoff.
     *
     * @param eventId the handoff that holds the loop
     * @param loop the loop's stored text
     * @param row the handoff's record for this loop, when it kept, carried or reworded an earlier one
     */
    public static String idOf(String eventId, String loop, Map<?, ?> row) {
        if (row == null) {
            return derived(eventId, loop);
        }
        String stored = canonical(text(row.get("id")));
        if (stored != null) {
            return stored;
        }
        String origin = text(row.get("origin"));

        return derived(origin == null ? eventId : origin, loop);
    }

    /**
     * The ids of a stored handoff's open loops, one per entry of {@code loops} and in the same order.
     *
     * @param eventId the handoff's event id
     * @param metadata the handoff's stored metadata
     * @param loops the loop texts to identify, as read from {@code metadata.openLoops}
     */
    public static List<String> of(String eventId, Map<String, Object> metadata, List<String> loops) {
        Map<String, Object> meta = metadata == null ? Map.of() : metadata;
        Map<String, Map<?, ?>> rows = rows(meta.get(REPEATED_LOOPS));
        rows.putAll(rows(meta.get(CARRIED_LOOPS)));
        List<String> ids = new ArrayList<>();
        for (String loop : loops == null ? List.<String>of() : loops) {
            ids.add(idOf(eventId, loop, rows.get(fold(loop))));
        }

        return List.copyOf(ids);
    }

    /** A handoff's per-loop records, keyed by folded loop text. */
    public static Map<String, Map<?, ?>> rows(Object value) {
        Map<String, Map<?, ?>> rows = new HashMap<>();
        if (!(value instanceof List<?> list)) {
            return rows;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> row && text(row.get("loop")) != null) {
                rows.putIfAbsent(fold(text(row.get("loop"))), row);
            }
        }

        return rows;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString();

        return text.isBlank() ? null : text;
    }
}
