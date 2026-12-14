package dev.nathan.sbaagentic.recording;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.recording.internal.application.ToolOutputRetentionJob;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A tool event older than the minimum age is trimmed to a preview by the retention job, and the
 * load endpoint restores its original columns byte for byte from the agent's transcript.
 */
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.profiles.active=offline", "sba.retention.tool-output.enabled=true"})
class ToolOutputRetentionHttpTest {

    private static final Path ROOT = temporaryRoot();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LINE = "compiling module 😀 \"quoted\" \\ é\n";
    private static final String STDOUT = LINE.repeat(400);

    /** A capture bridge that clipped the middle of a long result stores this instead of the result. */
    private static final String CLIPPED = LINE.repeat(150) + "\n[... cockpit clipped " + LINE.length() * 130
            + " chars; replay via transcript ...]\n" + LINE.repeat(120);

    @DynamicPropertySource
    static void transcriptRoots(DynamicPropertyRegistry registry) {
        registry.add("sba.retention.tool-output.transcript-roots", ROOT::toString);
    }

    @Autowired
    TestRestTemplate http;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ToolOutputRetentionJob retention;

    @Test
    void trimmedRowsReconstructByteForByteThroughTheLoadEndpoint() throws Exception {
        String toolUseId = "toolu_01" + UUID.randomUUID().toString().replace("-", "");
        Path transcript = Files.createDirectories(ROOT.resolve("-repo")).resolve(UUID.randomUUID() + ".jsonl");
        Files.writeString(
                transcript,
                JSON.writeValueAsString(Map.of(
                                "type",
                                "user",
                                "message",
                                Map.of("content", List.of(Map.of("tool_use_id", toolUseId, "content", STDOUT)))))
                        + "\n");
        String oldId = capture(toolUseId, transcript, Instant.now().minus(30, ChronoUnit.DAYS), STDOUT);
        String clippedId = capture(toolUseId, transcript, Instant.now().minus(29, ChronoUnit.DAYS), CLIPPED);
        String recentId = capture(toolUseId, transcript, Instant.now().minus(1, ChronoUnit.DAYS), STDOUT);
        Map<String, Object> before = columns(oldId);
        Map<String, Object> clippedBefore = columns(clippedId);

        ToolOutputRetentionJob.RunReport run = retention.runOnce();

        assertThat(run.trimmed()).as(() -> run + " " + before).isEqualTo(2);
        assertThat(run.stop()).isEqualTo(ToolOutputRetentionJob.Stop.REACHED_MIN_AGE);
        Map<String, Object> after = columns(oldId);
        assertThat((String) after.get("tool_output_json"))
                .contains("…[trimmed ")
                .hasSizeLessThan(4_000);
        assertThat(columns(recentId).get("tool_output_json")).isEqualTo(before.get("tool_output_json"));

        ResponseEntity<String> loaded = http.getForEntity("/api/events/" + oldId + "/tool-output", String.class);

        assertThat(loaded.getStatusCode().value()).isEqualTo(200);
        assertThat(loaded.getHeaders().getCacheControl()).contains("no-store");
        JsonNode body = JSON.readTree(loaded.getBody());
        assertThat(body.path("verified").asBoolean()).isTrue();
        assertThat(body.path("source").asText()).isEqualTo("transcript");
        assertThat(nullable(body, "text")).isEqualTo(before.get("text"));
        assertThat(nullable(body, "toolInputJson")).isEqualTo(before.get("tool_input_json"));
        assertThat(nullable(body, "toolOutputJson")).isEqualTo(before.get("tool_output_json"));
        assertThat(nullable(body, "metadataJson")).isEqualTo(before.get("metadata_json"));

        assertThat((String) columns(clippedId).get("tool_output_json")).hasSizeLessThan(4_000);
        JsonNode clipped = JSON.readTree(http.getForEntity("/api/events/" + clippedId + "/tool-output", String.class)
                .getBody());
        assertThat(clipped.path("verified").asBoolean()).isTrue();
        assertThat(nullable(clipped, "text")).isEqualTo(clippedBefore.get("text"));
        assertThat(nullable(clipped, "toolOutputJson")).isEqualTo(clippedBefore.get("tool_output_json"));
        assertThat(nullable(clipped, "metadataJson")).isEqualTo(clippedBefore.get("metadata_json"));

        assertThat(http.getForEntity("/api/events/" + recentId + "/tool-output", String.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(404);
        assertThat(http.getForEntity("/api/events/no-such-event/tool-output", String.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(404);

        Files.delete(transcript);
        ResponseEntity<String> gone = http.getForEntity("/api/events/" + oldId + "/tool-output", String.class);
        assertThat(gone.getStatusCode().value()).isEqualTo(410);
        assertThat(JSON.readTree(gone.getBody()).path("reason").asText()).isEqualTo("missing_file");
        assertThat(gone.getHeaders().getCacheControl()).contains("no-store");
    }

    private String capture(String toolUseId, Path transcript, Instant observedAt, String content) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("source", "claude");
        event.put("clientSessionId", "retention-" + UUID.randomUUID());
        event.put("eventType", "PostToolUse");
        // A non-shell tool: shell output goes through the command receipt, which keeps only a tail.
        event.put("toolName", "Read");
        event.put("toolInput", Map.of("file_path", "/repo/build.log"));
        event.put(
                "toolOutput",
                Map.of("type", "text", "file", Map.of("filePath", "/repo/build.log", "content", content)));
        event.put("metadata", Map.of("transcript_path", transcript.toString(), "tool_use_id", toolUseId));
        event.put("observedAt", observedAt.toString());
        JsonNode reply = http.postForObject("/api/events", event, JsonNode.class);

        return reply.path("eventId").asText();
    }

    private Map<String, Object> columns(String id) {
        return jdbc.queryForMap(
                "SELECT text, tool_input_json, tool_output_json, metadata_json FROM agent_events WHERE id = ?", id);
    }

    private static String nullable(JsonNode body, String field) {
        return body.path(field).isNull() ? null : body.path(field).asText();
    }

    private static Path temporaryRoot() {
        try {
            return Files.createTempDirectory("tool-output-transcripts").toRealPath();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
