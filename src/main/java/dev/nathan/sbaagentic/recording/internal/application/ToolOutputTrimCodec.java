package dev.nathan.sbaagentic.recording.internal.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputPointer;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim;
import java.util.ArrayList;
import java.util.List;

/** The stored form of a trim: {@code pointer_json} and {@code clips_json} of event_payload_trims. */
public final class ToolOutputTrimCodec {

    private static final int VERSION = 1;
    private static final ObjectMapper JSON = new ObjectMapper();

    private ToolOutputTrimCodec() {}

    public static String pointerJson(ToolOutputPointer pointer) {
        if (pointer == null) {
            return null;
        }
        ObjectNode node = JSON.createObjectNode();
        node.put("source", pointer.source());
        node.put("transcriptPath", pointer.transcriptPath());
        node.put("toolUseId", pointer.toolUseId());
        if (pointer.stepIdx() != null) {
            node.put("stepIdx", pointer.stepIdx());
        }

        return node.toString();
    }

    public static String clipsJson(ToolOutputTrim.Record record) {
        ObjectNode root = JSON.createObjectNode();
        root.put("v", VERSION);
        ArrayNode clips = root.putArray("clips");
        for (ToolOutputTrim.Clip clip : record.clips()) {
            ObjectNode node = clips.addObject();
            node.put("column", clip.column())
                    .put("leaf", clip.leaf())
                    .put("path", clip.path())
                    .put("chars", clip.chars())
                    .put("head", clip.head())
                    .put("tail", clip.tail())
                    .put("sha256", clip.sha256())
                    .put("encoding", clip.encoding());
            ToolOutputTrim.Split split = clip.split();
            if (split != null) {
                node.putObject("split")
                        .put("headChars", split.headChars())
                        .put("headSha256", split.headSha256())
                        .put("middle", split.middle())
                        .put("tailChars", split.tailChars())
                        .put("tailSha256", split.tailSha256());
            }
        }
        ArrayNode dedups = root.putArray("dedups");
        for (ToolOutputTrim.Dedup dedup : record.dedups()) {
            dedups.addObject()
                    .put("from", dedup.from())
                    .put("at", dedup.at())
                    .put("prefix", dedup.prefix())
                    .put("suffix", dedup.suffix());
        }

        return root.toString();
    }

    public static ToolOutputTrim.Record record(String pointerJson, String clipsJson) {
        try {
            ToolOutputPointer pointer = null;
            if (pointerJson != null) {
                JsonNode node = JSON.readTree(pointerJson);
                pointer = new ToolOutputPointer(
                        textOrNull(node, "source"),
                        textOrNull(node, "transcriptPath"),
                        textOrNull(node, "toolUseId"),
                        node.hasNonNull("stepIdx") ? node.get("stepIdx").asInt() : null);
            }
            JsonNode root = JSON.readTree(clipsJson);
            if (root.path("v").asInt() != VERSION) {
                throw new IllegalArgumentException("Unsupported trim record version");
            }
            List<ToolOutputTrim.Clip> clips = new ArrayList<>();
            for (JsonNode clip : root.path("clips")) {
                clips.add(new ToolOutputTrim.Clip(
                        clip.path("column").asText(),
                        clip.path("leaf").asInt(),
                        clip.path("path").asText(),
                        clip.path("chars").asInt(),
                        clip.path("head").asInt(),
                        clip.path("tail").asInt(),
                        clip.path("sha256").asText(),
                        clip.path("encoding").asText(),
                        split(clip.get("split"))));
            }
            List<ToolOutputTrim.Dedup> dedups = new ArrayList<>();
            for (JsonNode dedup : root.path("dedups")) {
                dedups.add(new ToolOutputTrim.Dedup(
                        dedup.path("from").asText(),
                        dedup.path("at").asInt(),
                        dedup.path("prefix").asText(),
                        dedup.path("suffix").asText()));
            }

            return new ToolOutputTrim.Record(pointer, clips, dedups);
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("Unreadable trim record", invalid);
        }
    }

    private static ToolOutputTrim.Split split(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }

        return new ToolOutputTrim.Split(
                node.path("headChars").asInt(),
                node.path("headSha256").asText(),
                node.path("middle").asText(),
                node.path("tailChars").asInt(),
                node.path("tailSha256").asText());
    }

    private static String textOrNull(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }
}
