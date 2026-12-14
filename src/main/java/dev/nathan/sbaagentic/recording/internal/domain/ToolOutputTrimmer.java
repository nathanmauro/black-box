package dev.nathan.sbaagentic.recording.internal.domain;

import dev.nathan.sbaagentic.recording.EventTypes;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim.Clip;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim.Columns;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim.Dedup;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Replaces long strings of a stored tool event with a head-and-tail preview, but only strings
 * whose full text appears verbatim in the agent's own transcript, and only when restoring the
 * result from that same transcript reproduces every column byte for byte. The retention job and
 * the offline rebuild both trim through this one class.
 */
public final class ToolOutputTrimmer {

    /** Structured intent is the product; it is never trimmed. */
    public static final Set<String> INTENT_KINDS =
            Set.of("decision", "handoff", "observation", "idea", "evidence", "projection");

    private static final List<String[]> DEDUP_KEYS = List.of(
            new String[] {"tool_input", ToolOutputTrim.TOOL_INPUT},
            new String[] {"tool_response", ToolOutputTrim.TOOL_OUTPUT});

    private static final List<String> JSON_COLUMNS =
            List.of(ToolOutputTrim.TOOL_INPUT, ToolOutputTrim.TOOL_OUTPUT, ToolOutputTrim.METADATA);

    public enum Verdict {
        TRIMMED,
        NOT_A_TOOL_CALL,
        INTENT,
        NOTHING_TO_TRIM,
        UNVERIFIED
    }

    /**
     * The result for one row. {@code record} and {@code trimmed} are set only for
     * {@link Verdict#TRIMMED}; {@code savedChars} counts characters removed from the row.
     */
    public record Outcome(Verdict verdict, Columns trimmed, ToolOutputTrim.Record record, long savedChars) {

        static Outcome of(Verdict verdict) {
            return new Outcome(verdict, null, null, 0);
        }
    }

    private ToolOutputTrimmer() {}

    /** Whether a row may ever be trimmed: a completed tool call that is not structured intent. */
    public static boolean eligible(String eventType, String metadataJson) {
        if (!EventTypes.isToolCompletion(eventType)) {
            return false;
        }

        return !isIntent(eventType, metadataJson);
    }

    /** As {@link #eligible(String, String)} for metadata the caller has already parsed. */
    public static boolean eligible(String eventType, JsonSpans.Node metadata) {
        return EventTypes.isToolCompletion(eventType) && !isIntent(eventType, metadata);
    }

    static boolean isIntent(String eventType, String metadataJson) {
        if (INTENT_KINDS.contains(EventTypes.normalize(eventType))) {
            return true;
        }

        return isIntent(eventType, metadataJson == null ? null : JsonSpans.tryParse(metadataJson));
    }

    static boolean isIntent(String eventType, JsonSpans.Node metadata) {
        if (INTENT_KINDS.contains(EventTypes.normalize(eventType))) {
            return true;
        }
        if (metadata == null || metadata.kind() != JsonSpans.Kind.OBJECT) {
            return false;
        }
        String kind = metadata.text("kind");

        return kind != null && INTENT_KINDS.contains(kind.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Trims one row. {@code pointer} may be null and {@code evidence} unresolved: lossless
     * {@code rawHook} de-duplication still applies, clipping does not.
     */
    public static Outcome trim(
            String eventType, Columns original, ToolOutputPointer pointer, TranscriptEvidence evidence) {
        if (!EventTypes.isToolCompletion(eventType)) {
            return Outcome.of(Verdict.NOT_A_TOOL_CALL);
        }
        if (isIntent(eventType, original.metadataJson())) {
            return Outcome.of(Verdict.INTENT);
        }
        TranscriptEvidence proof = pointer != null && evidence != null && evidence.found()
                ? evidence
                : TranscriptEvidence.of(TranscriptEvidence.Status.NO_POINTER);

        Columns working = original;
        List<Dedup> dedups = new ArrayList<>();
        String deduplicated = deduplicate(original, dedups);
        if (deduplicated != null) {
            working = working.with(ToolOutputTrim.METADATA, deduplicated);
        }

        List<Clip> clips = new ArrayList<>();
        boolean unverifiedLongValue = false;
        for (String column : JSON_COLUMNS) {
            ClipResult result = clipJson(column, working.get(column), proof);
            clips.addAll(result.clips());
            unverifiedLongValue |= result.unverified();
            working = working.with(column, result.text());
        }
        // Tool events often store a JSON rendering of the output in text; clip its leaves like the
        // other columns. Anything else is clipped as one plain string.
        String text = working.text();
        ClipResult textResult = JsonSpans.tryParse(text == null ? "" : text) != null
                ? clipJson(ToolOutputTrim.TEXT, text, proof)
                : clipPlain(text, proof);
        clips.addAll(textResult.clips());
        unverifiedLongValue |= textResult.unverified();
        working = working.with(ToolOutputTrim.TEXT, textResult.text());

        if (clips.isEmpty() && dedups.isEmpty()) {
            return Outcome.of(unverifiedLongValue ? Verdict.UNVERIFIED : Verdict.NOTHING_TO_TRIM);
        }
        ToolOutputTrim.Record record = new ToolOutputTrim.Record(pointer, clips, dedups);
        // The exact proof: the stored preview must restore to the original, through the same code
        // the load endpoint runs, before anything is written.
        ToolOutputRestorer.Result restored = ToolOutputRestorer.restore(working, record, proof);
        if (!restored.ok() || !restored.columns().equals(original)) {
            return Outcome.of(Verdict.UNVERIFIED);
        }

        return new Outcome(Verdict.TRIMMED, working, record, length(original) - length(working));
    }

    private static long length(Columns columns) {
        long total = 0;
        for (String column : List.of(
                ToolOutputTrim.TEXT, ToolOutputTrim.TOOL_INPUT, ToolOutputTrim.TOOL_OUTPUT, ToolOutputTrim.METADATA)) {
            String value = columns.get(column);
            total += value == null ? 0 : value.length();
        }

        return total;
    }

    /**
     * Removes {@code rawHook.tool_input} and {@code rawHook.tool_response} members whose raw
     * value is exactly the text of their own column. Returns the new metadata, or null if none.
     */
    private static String deduplicate(Columns columns, List<Dedup> dedups) {
        String metadata = columns.metadataJson();
        JsonSpans.Node root = metadata == null ? null : JsonSpans.tryParse(metadata);
        if (root == null || root.kind() != JsonSpans.Kind.OBJECT) {
            return null;
        }
        JsonSpans.Node raw = root.get("rawHook");
        if (raw == null || raw.kind() != JsonSpans.Kind.OBJECT) {
            return null;
        }
        List<JsonSpans.Member> members = raw.members();
        TreeMap<Integer, String> removed = new TreeMap<>();
        for (String[] pair : DEDUP_KEYS) {
            int index = soleIndexOf(members, pair[0]);
            String column = columns.get(pair[1]);
            if (index < 0 || column == null) {
                continue;
            }
            JsonSpans.Node value = members.get(index).value();
            boolean exact = value.end() - value.start() == column.length()
                    && metadata.regionMatches(value.start(), column, 0, column.length());
            if (exact) {
                removed.put(index, pair[1]);
            }
        }
        if (removed.isEmpty()) {
            return null;
        }

        StringBuilder out = new StringBuilder(metadata.length());
        int cursor = 0;
        int shift = 0;
        for (var entry : removed.entrySet()) {
            int index = entry.getKey();
            int[] span = removalSpan(members, index, removed.keySet());
            JsonSpans.Node value = members.get(index).value();
            out.append(metadata, cursor, span[0]);
            dedups.add(new Dedup(
                    entry.getValue(),
                    span[0] - shift,
                    metadata.substring(span[0], value.start()),
                    metadata.substring(value.end(), span[1])));
            shift += span[1] - span[0];
            cursor = span[1];
        }
        out.append(metadata, cursor, metadata.length());

        return out.toString();
    }

    /** The member's index when the key occurs exactly once, else -1. */
    private static int soleIndexOf(List<JsonSpans.Member> members, String key) {
        int found = -1;
        for (int index = 0; index < members.size(); index++) {
            if (members.get(index).key().equals(key)) {
                if (found >= 0) {
                    return -1;
                }
                found = index;
            }
        }

        return found;
    }

    /**
     * The member plus one separating comma, chosen so spans of several removed members never
     * overlap: take the following comma while a kept member follows, else the preceding one.
     */
    private static int[] removalSpan(List<JsonSpans.Member> members, int index, Set<Integer> removed) {
        JsonSpans.Member member = members.get(index);
        boolean keptAfter = false;
        for (int later = index + 1; later < members.size(); later++) {
            keptAfter |= !removed.contains(later);
        }
        boolean keptBefore = false;
        for (int earlier = 0; earlier < index; earlier++) {
            keptBefore |= !removed.contains(earlier);
        }
        boolean hasNext = index + 1 < members.size();
        if (keptAfter || (!keptBefore && hasNext)) {
            return new int[] {member.keyStart(), members.get(index + 1).keyStart()};
        }
        if (keptBefore) {
            return new int[] {
                members.get(index - 1).value().end(), member.value().end()
            };
        }

        return new int[] {member.keyStart(), member.value().end()};
    }

    private record ClipResult(String text, List<Clip> clips, boolean unverified) {}

    private static ClipResult clipJson(String column, String json, TranscriptEvidence proof) {
        if (json == null || json.length() <= ToolOutputTrim.CLIP_OVER) {
            return new ClipResult(json, List.of(), false);
        }
        JsonSpans.Node root = JsonSpans.tryParse(json);
        if (root == null) {
            return new ClipResult(json, List.of(), false);
        }
        List<Clip> clips = new ArrayList<>();
        boolean unverified = false;
        StringBuilder out = new StringBuilder(json.length());
        int cursor = 0;
        for (JsonSpans.Leaf leaf : JsonSpans.stringLeaves(root)) {
            JsonSpans.Node node = leaf.node();
            String value = node.value();
            if (value.length() <= ToolOutputTrim.CLIP_OVER) {
                continue;
            }
            Proof found = prove(value, proof);
            String raw = json.substring(node.start(), node.end());
            var codec = found == null ? Optional.<JsonStringCodec>empty() : JsonStringCodec.detect(raw, value);
            if (codec.isEmpty()) {
                unverified = true;
                continue;
            }
            Preview preview = Preview.of(value);
            out.append(json, cursor, node.start());
            out.append(codec.get().encode(preview.text()));
            cursor = node.end();
            clips.add(new Clip(
                    column,
                    leaf.ordinal(),
                    leaf.path(),
                    value.length(),
                    preview.head(),
                    preview.tail(),
                    Sha256.hex(value),
                    codec.get().id(),
                    found.split()));
        }
        if (clips.isEmpty()) {
            return new ClipResult(json, List.of(), unverified);
        }
        out.append(json, cursor, json.length());

        return new ClipResult(out.toString(), clips, unverified);
    }

    private static ClipResult clipPlain(String text, TranscriptEvidence proof) {
        if (text == null || text.length() <= ToolOutputTrim.CLIP_OVER) {
            return new ClipResult(text, List.of(), false);
        }
        Proof found = prove(text, proof);
        if (found == null) {
            return new ClipResult(text, List.of(), true);
        }
        Preview preview = Preview.of(text);
        Clip clip = new Clip(
                ToolOutputTrim.TEXT,
                -1,
                "",
                text.length(),
                preview.head(),
                preview.tail(),
                Sha256.hex(text),
                ToolOutputTrim.PLAIN,
                found.split());

        return new ClipResult(preview.text(), List.of(clip), false);
    }

    /** How a long value is backed by the transcript; {@code split} is null when it is verbatim. */
    private record Proof(ToolOutputTrim.Split split) {}

    /**
     * Whether the transcript proves {@code value}: verbatim, or as a capture-time clip whose kept
     * prefix and suffix are both verbatim around a short notice. Null when it does not.
     */
    private static Proof prove(String value, TranscriptEvidence proof) {
        if (proof.contains(value)) {
            return new Proof(null);
        }
        if (!proof.found()) {
            return null;
        }
        int head = proof.longestPrefix(value);
        int tail = Math.min(proof.longestSuffix(value), value.length() - head);
        // Never cut a surrogate pair: the hashes cover UTF-8 bytes, which need whole characters.
        if (head > 0 && Character.isHighSurrogate(value.charAt(head - 1))) {
            head--;
        }
        if (tail > 0 && Character.isLowSurrogate(value.charAt(value.length() - tail))) {
            tail--;
        }
        String middle = value.substring(head, value.length() - tail);
        // The notice is stored in the trim record, so it must be short and the clip must still pay.
        long saved = (long) value.length() - ToolOutputTrim.HEAD - ToolOutputTrim.TAIL - middle.length();
        if (middle.length() > ToolOutputTrim.MAX_SPLIT_MIDDLE || saved < ToolOutputTrim.CLIP_OVER) {
            return null;
        }
        String headText = value.substring(0, head);
        String tailText = value.substring(value.length() - tail);

        return new Proof(new ToolOutputTrim.Split(head, Sha256.hex(headText), middle, tail, Sha256.hex(tailText)));
    }

    /** Head and tail lengths that never split a surrogate pair. */
    record Preview(String text, int head, int tail) {

        static Preview of(String value) {
            int head = ToolOutputTrim.HEAD;
            if (Character.isHighSurrogate(value.charAt(head - 1))) {
                head--;
            }
            int tail = ToolOutputTrim.TAIL;
            if (Character.isLowSurrogate(value.charAt(value.length() - tail))) {
                tail--;
            }
            String text = value.substring(0, head)
                    + ToolOutputTrim.marker(value.length() - head - tail)
                    + value.substring(value.length() - tail);

            return new Preview(text, head, tail);
        }
    }
}
