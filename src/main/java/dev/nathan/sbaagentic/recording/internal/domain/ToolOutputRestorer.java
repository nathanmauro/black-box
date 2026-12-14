package dev.nathan.sbaagentic.recording.internal.domain;

import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim.Clip;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim.Columns;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim.Dedup;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Rebuilds the columns a trimmed row had before trimming: each clipped string is found again in
 * the transcript by head, tail, length and SHA-256, and each removed {@code rawHook} member is put
 * back from its column. Nothing is restored unless every clip is found.
 */
public final class ToolOutputRestorer {

    public enum Failure {
        /** The stored preview no longer has the shape this trim recorded. */
        PAYLOAD_CHANGED,
        /** No transcript string matches a clip's length, head, tail and hash. */
        NOT_IN_TRANSCRIPT
    }

    public record Result(Columns columns, Failure failure) {

        public boolean ok() {
            return failure == null;
        }

        static Result failed(Failure failure) {
            return new Result(null, failure);
        }
    }

    private ToolOutputRestorer() {}

    public static Result restore(Columns stored, ToolOutputTrim.Record record, TranscriptEvidence evidence) {
        Columns restored = stored;
        for (String column : List.of(
                ToolOutputTrim.TEXT, ToolOutputTrim.TOOL_INPUT, ToolOutputTrim.TOOL_OUTPUT, ToolOutputTrim.METADATA)) {
            List<Clip> clips = record.clips().stream()
                    .filter(clip -> clip.column().equals(column))
                    .toList();
            if (clips.isEmpty()) {
                continue;
            }
            String value = stored.get(column);
            if (value == null) {
                return Result.failed(Failure.PAYLOAD_CHANGED);
            }
            ColumnText columnText =
                    isPlain(clips) ? restorePlain(value, clips, evidence) : restoreJson(value, clips, evidence);
            if (columnText.failure() != null) {
                return Result.failed(columnText.failure());
            }
            restored = restored.with(column, columnText.value());
        }
        if (!record.dedups().isEmpty()) {
            String metadata = restored.metadataJson();
            if (metadata == null) {
                return Result.failed(Failure.PAYLOAD_CHANGED);
            }
            StringBuilder out = new StringBuilder(metadata);
            int shift = 0;
            List<Dedup> ordered = new ArrayList<>(record.dedups());
            ordered.sort(Comparator.comparingInt(Dedup::at));
            for (Dedup dedup : ordered) {
                String value = restored.get(dedup.from());
                int at = dedup.at() + shift;
                if (value == null || at > out.length()) {
                    return Result.failed(Failure.PAYLOAD_CHANGED);
                }
                String member = dedup.prefix() + value + dedup.suffix();
                out.insert(at, member);
                shift += member.length();
            }
            restored = restored.with(ToolOutputTrim.METADATA, out.toString());
        }

        return new Result(restored, null);
    }

    private record ColumnText(String value, Failure failure) {

        static ColumnText failed(Failure failure) {
            return new ColumnText(null, failure);
        }
    }

    private static ColumnText restorePlain(String value, List<Clip> clips, TranscriptEvidence evidence) {
        if (clips.size() != 1) {
            return ColumnText.failed(Failure.PAYLOAD_CHANGED);
        }
        String original = original(value, clips.getFirst(), evidence);
        if (original == null) {
            return ColumnText.failed(
                    preview(value, clips.getFirst()) == null ? Failure.PAYLOAD_CHANGED : Failure.NOT_IN_TRANSCRIPT);
        }

        return new ColumnText(original, null);
    }

    private static ColumnText restoreJson(String json, List<Clip> clips, TranscriptEvidence evidence) {
        JsonSpans.Node root = JsonSpans.tryParse(json);
        if (root == null) {
            return ColumnText.failed(Failure.PAYLOAD_CHANGED);
        }
        List<JsonSpans.Leaf> leaves = JsonSpans.stringLeaves(root);
        List<Clip> ordered = new ArrayList<>(clips);
        ordered.sort(Comparator.comparingInt(Clip::leaf));
        StringBuilder out = new StringBuilder(json.length() + 64 * 1024);
        int cursor = 0;
        for (Clip clip : ordered) {
            if (clip.leaf() < 0 || clip.leaf() >= leaves.size()) {
                return ColumnText.failed(Failure.PAYLOAD_CHANGED);
            }
            JsonSpans.Node node = leaves.get(clip.leaf()).node();
            var codec = JsonStringCodec.byId(clip.encoding());
            if (codec.isEmpty() || preview(node.value(), clip) == null) {
                return ColumnText.failed(Failure.PAYLOAD_CHANGED);
            }
            String original = original(node.value(), clip, evidence);
            if (original == null) {
                return ColumnText.failed(Failure.NOT_IN_TRANSCRIPT);
            }
            out.append(json, cursor, node.start());
            out.append(codec.get().encode(original));
            cursor = node.end();
        }
        out.append(json, cursor, json.length());

        return new ColumnText(out.toString(), null);
    }

    /** The plain text column holds one whole-value clip; a JSON text column clips its leaves. */
    private static boolean isPlain(List<Clip> clips) {
        return clips.stream().anyMatch(clip -> clip.leaf() < 0);
    }

    private static String original(String stored, Clip clip, TranscriptEvidence evidence) {
        String[] parts = preview(stored, clip);
        if (parts == null) {
            return null;
        }
        ToolOutputTrim.Split split = clip.split();
        if (split == null) {
            return evidence.locate(parts[0], parts[1], clip.chars(), clip.sha256());
        }
        String head = split.headChars() <= parts[0].length()
                ? parts[0].substring(0, split.headChars())
                : evidence.locate(parts[0], "", split.headChars(), split.headSha256());
        String tail = split.tailChars() <= parts[1].length()
                ? parts[1].substring(parts[1].length() - split.tailChars())
                : evidence.locateSuffix(parts[1], split.tailChars(), split.tailSha256());
        if (head == null || tail == null) {
            return null;
        }
        String original = head + split.middle() + tail;
        boolean exact =
                original.length() == clip.chars() && Sha256.hex(original).equals(clip.sha256());

        return exact ? original : null;
    }

    /** The kept head and tail, or null when {@code stored} is not this clip's preview. */
    static String[] preview(String stored, Clip clip) {
        int omitted = clip.chars() - clip.head() - clip.tail();
        String marker = ToolOutputTrim.marker(omitted);
        boolean shaped = omitted > 0
                && stored.length() == clip.head() + marker.length() + clip.tail()
                && stored.startsWith(marker, clip.head());
        if (!shaped) {
            return null;
        }

        return new String[] {stored.substring(0, clip.head()), stored.substring(stored.length() - clip.tail())};
    }
}
