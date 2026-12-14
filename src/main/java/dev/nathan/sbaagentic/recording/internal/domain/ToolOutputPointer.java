package dev.nathan.sbaagentic.recording.internal.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Where a recorded tool call lives in its agent's own transcript: the file and the tool id, or for
 * Antigravity (whose transcript has no tool ids) the step index the hook reported.
 */
public record ToolOutputPointer(String source, String transcriptPath, String toolUseId, Integer stepIdx) {

    /**
     * Reads the pointer from any envelope a capture bridge has used: the compact capture's replay
     * block, top-level fields, the legacy {@code rawHook}, or Antigravity's {@code hookExtras}.
     */
    public static Optional<ToolOutputPointer> from(String source, String metadataJson) {
        return from(source, metadataJson == null ? null : JsonSpans.tryParse(metadataJson));
    }

    /** As {@link #from(String, String)} for metadata the caller has already parsed. */
    public static Optional<ToolOutputPointer> from(String source, JsonSpans.Node metadata) {
        if (metadata == null || metadata.kind() != JsonSpans.Kind.OBJECT) {
            return Optional.empty();
        }
        JsonSpans.Node replay = nestedReplay(metadata);
        JsonSpans.Node raw = object(metadata.get("rawHook"));
        JsonSpans.Node extras = object(metadata.get("hookExtras"));
        List<JsonSpans.Node> envelopes = new ArrayList<>();
        for (JsonSpans.Node envelope : new JsonSpans.Node[] {replay, metadata, raw, extras}) {
            if (envelope != null) {
                envelopes.add(envelope);
            }
        }

        String path = null;
        String toolId = null;
        Integer step = null;
        for (JsonSpans.Node envelope : envelopes) {
            path = path != null ? path : firstText(envelope, "transcript_path", "transcriptPath");
            toolId = toolId != null ? toolId : firstText(envelope, "tool_use_id", "toolUseId", "call_id");
            if (toolId == null) {
                JsonSpans.Node call = object(envelope.get("toolCall"));
                toolId = call == null ? null : blankToNull(call.text("id"));
            }
            step = step != null ? step : integer(envelope.get("stepIdx"));
        }
        if (path == null) {
            return Optional.empty();
        }

        return Optional.of(new ToolOutputPointer(source, path, toolId, step));
    }

    /**
     * A capture bridge may record its replay pointer one level down, as {@code <envelope>.replay}
     * holding {@code transcript_path} and {@code tool_use_id}; the first such block wins.
     */
    private static JsonSpans.Node nestedReplay(JsonSpans.Node metadata) {
        for (JsonSpans.Member member : metadata.members()) {
            JsonSpans.Node envelope = object(member.value());
            JsonSpans.Node replay = envelope == null ? null : object(envelope.get("replay"));
            if (replay != null && firstText(replay, "transcript_path", "transcriptPath") != null) {
                return replay;
            }
        }

        return null;
    }

    /** Antigravity transcripts identify a call by its step, every other source by its tool id. */
    public boolean matchesByStep() {
        return stepIdx != null && (toolUseId == null || "antigravity".equals(source) || isAntigravityPath());
    }

    private boolean isAntigravityPath() {
        return transcriptPath.endsWith("transcript_full.jsonl");
    }

    private static JsonSpans.Node object(JsonSpans.Node node) {
        return node != null && node.kind() == JsonSpans.Kind.OBJECT ? node : null;
    }

    private static String firstText(JsonSpans.Node envelope, String... keys) {
        for (String key : keys) {
            String value = blankToNull(envelope.text(key));
            if (value != null) {
                return value;
            }
        }

        return null;
    }

    private static Integer integer(JsonSpans.Node node) {
        if (node == null || (node.kind() != JsonSpans.Kind.NUMBER && node.kind() != JsonSpans.Kind.STRING)) {
            return null;
        }
        try {
            return Integer.valueOf(node.value().strip());
        } catch (NumberFormatException notAStep) {
            return null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
