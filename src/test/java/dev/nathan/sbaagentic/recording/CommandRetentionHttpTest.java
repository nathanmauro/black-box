package dev.nathan.sbaagentic.recording;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;

@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.profiles.active=offline",
        })
class CommandRetentionHttpTest {
    @Autowired
    TestRestTemplate http;

    @Autowired
    ObjectMapper mapper;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void storesOnlyOneBoundedTailWhileDigestingTheRedactedCanonicalResult() throws Exception {
        String output = "unique-prefix-marker\n" + "🧪".repeat(2000) + "\r\nfinished\r\n";
        Map<String, Object> args = new LinkedHashMap<>(Map.of(
                "source",
                "codex",
                "clientSessionId",
                "cmd-one",
                "eventType",
                "PostToolUse",
                "toolName",
                "functions.exec_command",
                "toolInput",
                Map.of("cmd", "fixture command"),
                "toolOutput",
                output,
                "text",
                output));
        var event = capture(args);
        String body = event.path("toolOutputJson").asText();
        String tail = mapper.readTree(body).path("output").asText();
        assertThat(tail).endsWith("\r\nfinished\r\n").doesNotContain("�");
        assertThat(tail.getBytes(StandardCharsets.UTF_8).length).isBetween(2045, 2048);
        assertThat(event.path("text").isNull()).isTrue();
        assertThat(event.toString()).doesNotContain("unique-prefix-marker");
        var receipt = event.path("metadata").path("commandReceipt");
        byte[] canonical = mapper.writeValueAsString(output).getBytes(StandardCharsets.UTF_8);
        assertThat(receipt.path("outputBytes").asInt()).isEqualTo(canonical.length);
        assertThat(receipt.path("sha256").asText())
                .isEqualTo(HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(canonical)));
        assertThat(receipt.path("truncated").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject(
                        "SELECT title FROM agent_sessions WHERE id=?",
                        String.class,
                        event.path("sessionId").asText()))
                .doesNotContain("unique-prefix-marker");
    }

    @Test
    void legacyAntigravityOnlyResultAndErrorAreLiftedBeforeAnEnvelopeIsRemoved() throws Exception {
        var raw = Map.of(
                "toolCall",
                Map.of("name", "run_command", "args", Map.of("CommandLine", "fixture")),
                "result",
                false,
                "error",
                "synthetic error",
                "duration_ms",
                5,
                "prompt_id",
                "p1",
                "tool_use_id",
                "u1");
        var event = capture(Map.of(
                "source",
                "antigravity",
                "clientSessionId",
                "legacy-input",
                "eventType",
                "post_tool_use",
                "metadata",
                Map.of("rawHook", raw)));
        assertThat(event.path("toolName").asText()).isEqualTo("run_command");
        assertThat(mapper.readTree(event.path("toolInputJson").asText())
                        .path("CommandLine")
                        .asText())
                .isEqualTo("fixture");
        var result = mapper.readTree(event.path("toolOutputJson").asText());
        assertThat(result.path("result").isBoolean()).isTrue();
        assertThat(result.path("error").asText()).isEqualTo("synthetic error");
        var meta = event.path("metadata");
        assertThat(meta.has("rawHook")).isFalse();
        assertThat(meta.path("duration_ms").asInt()).isEqualTo(5);
        assertThat(meta.path("prompt_id").asText()).isEqualTo("p1");
        assertThat(meta.path("tool_use_id").asText()).isEqualTo("u1");
        assertThat(meta.path("commandReceipt").path("truncated").asBoolean(true))
                .isFalse();
    }

    @Test
    void aDurableDeliveryReplaysItsOriginalReceiptAndOtherToolsKeepTheirStoredShape() throws Exception {
        String output = "x".repeat(6000);
        var event = new LinkedHashMap<>(Map.of(
                "source",
                "claude",
                "clientSessionId",
                "idem-cmd",
                "eventType",
                "PostToolUse",
                "toolName",
                "Bash",
                "toolOutput",
                Map.of("stdout", output, "exitCode", 9)));
        var delivery = Map.of("captureId", UUID.randomUUID().toString(), "event", event);
        var first = http.postForObject("/api/events/idempotent", delivery, JsonNode.class);
        var replay = http.postForObject("/api/events/idempotent", delivery, JsonNode.class);
        assertThat(replay.path("replayed").asBoolean()).isTrue();
        assertThat(replay.path("eventId")).isEqualTo(first.path("eventId"));
        var saved = http.getForObject("/api/events/" + first.path("eventId").asText(), JsonNode.class);
        assertThat(mapper.readTree(saved.path("toolOutputJson").asText())
                        .path("exit_code")
                        .asInt())
                .isEqualTo(9);
        for (String tool : List.of("Read", "mcp__vendor__bash")) {
            event.put("toolName", tool);
            var other = capture(event);
            assertThat(other.path("metadata").has("commandReceipt")).isFalse();
            assertThat(mapper.readTree(other.path("toolOutputJson").asText())
                            .path("stdout")
                            .asText())
                    .isEqualTo(output);
        }
    }

    @Test
    void clippedSourceNeverExposesAnUnscannedSuffixOrClaimsToHaveCapturedIt() throws Exception {
        String output = "Exit code: 7\nWall time: 1.2 seconds\nOutput:\n" + "build log ".repeat(8000)
                + "unscanned-fixture-marker";
        var event = capture(Map.of(
                "source",
                "codex",
                "clientSessionId",
                "scan-limit",
                "eventType",
                "PostToolUseFailure",
                "toolName",
                "functions.exec_command",
                "toolOutput",
                output,
                "metadata",
                Map.of("hookExtras", Map.of("diagnostics", Map.of("attempt", 1), "toolOutput", output))));
        JsonNode receipt = event.path("metadata").path("commandReceipt");
        assertThat(receipt.path("captureLimited").asBoolean()).isTrue();
        assertThat(receipt.path("outputBytes").asInt()).isLessThan(output.length());
        JsonNode stored = mapper.readTree(event.path("toolOutputJson").asText());
        assertThat(stored.path("output").asText()).endsWith("…[truncated]");
        assertThat(stored.path("exit_code").asInt()).isEqualTo(7);
        assertThat(event.toString()).doesNotContain("unscanned-fixture-marker", "Exit code: 7");
        assertThat(event.path("metadata")
                        .path("hookExtras")
                        .path("diagnostics")
                        .path("attempt")
                        .asInt())
                .isOne();
    }

    @Test
    void independentStatusAndCommandTailShareOneByteBudget() throws Exception {
        String status = "diagnostic details " + "🧪".repeat(80) + " end-status";
        String output = "line ".repeat(3000) + "\r\nfinished";
        var event = capture(Map.of(
                "source",
                "antigravity",
                "clientSessionId",
                "distinct-status",
                "eventType",
                "PostToolUse",
                "toolName",
                "run_terminal_command",
                "toolOutput",
                Map.of("result", Map.of("stdout", output, "exitCode", 3)),
                "text",
                status));
        JsonNode body = mapper.readTree(event.path("toolOutputJson").asText());
        String tail = body.path("output").asText();
        String keptStatus = event.path("text").asText();
        assertThat(body.path("exit_code").asInt()).isEqualTo(3);
        assertThat(keptStatus).endsWith(" end-status").doesNotContain("�");
        assertThat(tail).endsWith("\r\nfinished");
        assertThat((tail + keptStatus).getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(2048);
    }

    @Test
    void anExistingRawOnlyCommandSurvivesNewCapturesAndReadsByteForByte() throws Exception {
        var fixture = capture(Map.of(
                "source",
                "antigravity",
                "clientSessionId",
                "historical-command",
                "eventType",
                "PostToolUse",
                "toolName",
                "run_command"));
        String id = fixture.path("id").asText();
        String precise = "0.100000000000000000000000000000000000100";
        String raw = "{\"rawHook\":{\"result\":" + precise
                + ",\"error\":false,\"duration_ms\":0,\"tool_use_id\":\"history\"}}";
        jdbc.update("UPDATE agent_events SET metadata_json=? WHERE id=?", raw, id);
        Map<String, Object> before = jdbc.queryForMap("SELECT * FROM agent_events WHERE id=?", id);
        capture(Map.of(
                "source",
                "antigravity",
                "clientSessionId",
                "historical-command",
                "eventType",
                "PostToolUse",
                "toolName",
                "run_command",
                "toolOutput",
                "new command output"));
        var history = http.getForObject(
                "/api/sessions/" + fixture.path("sessionId").asText() + "/transcript", JsonNode.class);
        JsonNode item = java.util.stream.StreamSupport.stream(
                        history.path("events").spliterator(), false)
                .filter(row -> row.path("id").asText().equals(id))
                .findFirst()
                .orElseThrow();
        assertThat(item.path("toolOutputJson").asText()).contains(precise, "\"error\":false");
        assertThat(item.path("metadata").path("tool_use_id").asText()).isEqualTo("history");
        assertThat(item.path("metadata").has("commandReceipt")).isFalse();
        assertThat(jdbc.queryForMap("SELECT * FROM agent_events WHERE id=?", id))
                .isEqualTo(before);
    }

    @Test
    void failureOnlyAndAntigravityNullErrorKeepTheReadableTail() throws Exception {
        String message = "initial context " + "details ".repeat(600) + "\r\nlast failure";
        var agy = capture(Map.of(
                "source",
                "antigravity",
                "clientSessionId",
                "nullable-error",
                "eventType",
                "PostToolUse",
                "toolName",
                "run_command",
                "toolOutput",
                mapper.readValue("{\"result\":" + mapper.writeValueAsString(message) + ",\"error\":null}", Map.class)));
        assertThat(mapper.readTree(agy.path("toolOutputJson").asText())
                        .path("output")
                        .asText())
                .endsWith("\r\nlast failure");
        var failed = capture(Map.of(
                "source",
                "claude",
                "clientSessionId",
                "failure-only",
                "eventType",
                "PostToolUseFailure",
                "toolName",
                "Bash",
                "role",
                "agent",
                "metadata",
                Map.of("rawHook", Map.of("error", message))));
        assertThat(mapper.readTree(failed.path("toolOutputJson").asText())
                        .path("output")
                        .asText())
                .endsWith("\r\nlast failure");
        assertThat(failed.path("role").asText()).isEqualTo("tool");
        assertThat(failed.toString()).doesNotContain("initial context");
    }

    private JsonNode capture(Map<String, ?> args) {
        var response = http.postForEntity("/api/events", args, JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();

        return http.getForObject(
                "/api/events/" + response.getBody().path("eventId").asText(), JsonNode.class);
    }
}
