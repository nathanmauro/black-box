package dev.nathan.sbaagentic.recording.internal.domain;

import java.util.List;

/** Types shared by trimming a stored tool event and restoring it from its transcript. */
public final class ToolOutputTrim {

    public static final String TEXT = "text";
    public static final String TOOL_INPUT = "tool_input_json";
    public static final String TOOL_OUTPUT = "tool_output_json";
    public static final String METADATA = "metadata_json";

    /** Encoding id of the plain {@code text} column, which is not JSON. */
    public static final String PLAIN = "plain";

    /** Only strings longer than this are clipped; the preview keeps {@link #HEAD} + {@link #TAIL}. */
    public static final int CLIP_OVER = 2048;

    public static final int HEAD = 1536;
    public static final int TAIL = 512;

    static final String MARKER_PREFIX = "\n…[trimmed ";
    static final String MARKER_SUFFIX = " chars; full output in transcript]…\n";

    private ToolOutputTrim() {}

    /** The four mutable payload columns of one {@code agent_events} row. */
    public record Columns(String text, String toolInputJson, String toolOutputJson, String metadataJson) {

        public String get(String column) {
            return switch (column) {
                case TEXT -> text;
                case TOOL_INPUT -> toolInputJson;
                case TOOL_OUTPUT -> toolOutputJson;
                case METADATA -> metadataJson;
                default -> throw new IllegalArgumentException("Unknown payload column " + column);
            };
        }

        public Columns with(String column, String value) {
            return switch (column) {
                case TEXT -> new Columns(value, toolInputJson, toolOutputJson, metadataJson);
                case TOOL_INPUT -> new Columns(text, value, toolOutputJson, metadataJson);
                case TOOL_OUTPUT -> new Columns(text, toolInputJson, value, metadataJson);
                case METADATA -> new Columns(text, toolInputJson, toolOutputJson, value);
                default -> throw new IllegalArgumentException("Unknown payload column " + column);
            };
        }
    }

    /** Ingest clips longer than this in the middle of a value are never stored in a trim record. */
    public static final int MAX_SPLIT_MIDDLE = 1024;

    /**
     * One clipped string: its column, its ordinal among the column's string values ({@code -1} for
     * a plain text column), the kept head and tail lengths, and the full value's length (UTF-16
     * units) and SHA-256. Head and tail text stay in the stored preview, not here. {@code split} is
     * set when the stored value was itself clipped at capture (see {@link Split}).
     */
    public record Clip(
            String column,
            int leaf,
            String path,
            int chars,
            int head,
            int tail,
            String sha256,
            String encoding,
            Split split) {

        public Clip(
                String column, int leaf, String path, int chars, int head, int tail, String sha256, String encoding) {
            this(column, leaf, path, chars, head, tail, sha256, encoding, null);
        }
    }

    /**
     * A stored value that a capture bridge had already clipped: a prefix of the transcript value, a
     * short clip notice the bridge wrote, and a suffix of the transcript value. The prefix and
     * suffix are found again in the transcript by length and SHA-256; the notice is kept here.
     */
    public record Split(int headChars, String headSha256, String middle, int tailChars, String tailSha256) {}

    /**
     * One {@code rawHook} member removed from {@code metadata_json} because its raw value was the
     * exact text of column {@code from}. Restoring inserts {@code prefix + column + suffix} at
     * {@code at}, an offset into the metadata text as it was right after removal.
     */
    public record Dedup(String from, int at, String prefix, String suffix) {}

    /** Everything needed to restore a trimmed row, stored outside the payload. */
    public record Record(ToolOutputPointer pointer, List<Clip> clips, List<Dedup> dedups) {

        public Record {
            clips = List.copyOf(clips);
            dedups = List.copyOf(dedups);
        }

        public boolean needsTranscript() {
            return !clips.isEmpty();
        }
    }

    static String marker(int omittedChars) {
        return MARKER_PREFIX + omittedChars + MARKER_SUFFIX;
    }
}
