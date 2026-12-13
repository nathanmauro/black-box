package dev.nathan.sbaagentic.recording;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.profiles.active=offline",
            "sba.ingestion.command-retention.full.enabled=true",
            "sba.ingestion.command-retention.full.max-bytes=32768"
        })
class CommandArchiveHttpTest {
    private static final String BEARER = UUID.randomUUID().toString() + UUID.randomUUID();
    private static final String CANARY = UUID.randomUUID().toString();

    @DynamicPropertySource
    static void fixtureSettings(DynamicPropertyRegistry registry) {
        String password = UUID.randomUUID().toString() + UUID.randomUUID();
        registry.add("SBA_AUTH_ENABLED", () -> true);
        registry.add("SBA_AUTH_PASSWORD", () -> password);
        registry.add("SBA_AUTH_API_TOKEN", () -> BEARER);
        registry.add("sba.judge.api-key", () -> CANARY);
    }

    @Autowired
    TestRestTemplate http;

    @Autowired
    ObjectMapper mapper;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void onlyTheExplicitArchiveReadReturnsTheFullRedactedBytesAndReplayNeverRevivesExpiry() throws Exception {
        String session = UUID.randomUUID().toString();
        String output = "prefix-only-marker " + CANARY + "\n" + "🧪".repeat(1200) + "\r\nlast row";
        var delivery = Map.of("captureId", UUID.randomUUID().toString(), "event", event(session, output));
        List<CompletableFuture<JsonNode>> calls = IntStream.range(0, 6)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> post("/api/events/idempotent", delivery)))
                .toList();
        List<JsonNode> replies = calls.stream().map(CompletableFuture::join).toList();
        assertThat(replies.stream().filter(reply -> !reply.path("replayed").asBoolean()))
                .hasSize(1);
        String id = replies.getFirst().path("eventId").asText();
        assertThat(replies)
                .allSatisfy(reply -> assertThat(reply.path("eventId").asText()).isEqualTo(id));
        String detail = "/api/events/" + id;
        String path = detail + "/command-output";
        assertThat(http.getForEntity(path, byte[].class).getStatusCode().value())
                .isEqualTo(401);
        var exact = get(path, byte[].class);
        byte[] expected =
                mapper.writeValueAsString(output.replace(CANARY, "[REDACTED]")).getBytes(StandardCharsets.UTF_8);
        assertThat(exact.getStatusCode().value()).isEqualTo(200);
        assertThat(exact.getBody()).isEqualTo(expected);
        assertThat(exact.getHeaders().getCacheControl()).contains("no-store");
        var stored = get(detail, JsonNode.class).getBody();
        assertThat(stored.toString()).doesNotContain("prefix-only-marker", CANARY);
        var receipt = stored.path("metadata").path("commandReceipt");
        assertThat(receipt.path("fullAtCapture").asBoolean()).isTrue();
        assertThat(receipt.path("sha256").asText())
                .isEqualTo(HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(expected)));
        assertThat(receipt.path("outputBytes").asLong()).isEqualTo(expected.length);
        assertThat(get("/api/sessions/" + stored.path("sessionId").asText() + "/transcript", String.class)
                        .getBody())
                .doesNotContain("prefix-only-marker", CANARY);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM command_full_payloads WHERE event_id=?", Long.class, id))
                .isOne();

        jdbc.update("UPDATE command_full_payloads SET expires_at_ms=0 WHERE event_id=?", id);
        assertThat(post("/api/events/idempotent", delivery).path("replayed").asBoolean())
                .isTrue();
        var expired = get(path, byte[].class);
        assertThat(expired.getStatusCode().value()).isEqualTo(404);
        assertThat(expired.getHeaders().getCacheControl()).contains("no-store");
        assertThat(get(detail, JsonNode.class).getBody()).isEqualTo(stored);
    }

    @Test
    void exactSmallResultsAndAnOversizeCandidateDoNotConsumeAnArchiveSlot() {
        for (String output : List.of("short result", "x".repeat(34000))) {
            String id = post("/api/events", event(UUID.randomUUID().toString(), output))
                    .path("eventId")
                    .asText();
            String path = "/api/events/" + id;
            var event = get(path, JsonNode.class).getBody();
            assertThat(event.path("metadata").path("commandReceipt").has("fullAtCapture"))
                    .isFalse();
            assertThat(get(path + "/command-output", byte[].class)
                            .getStatusCode()
                            .value())
                    .isEqualTo(404);
            assertThat(event.path("toolOutputJson").asText())
                    .contains(output.length() < 2048 ? output : "x".repeat(2048));
        }
    }

    private Map<String, Object> event(String session, String output) {

        return Map.of(
                "source",
                "fixture",
                "clientSessionId",
                session,
                "eventType",
                "PostToolUse",
                "toolName",
                "Bash",
                "toolOutput",
                output);
    }

    private JsonNode post(String path, Object payload) {
        var response = http.exchange(path, HttpMethod.POST, new HttpEntity<>(payload, headers()), JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);

        return response.getBody();
    }

    private <T> ResponseEntity<T> get(String path, Class<T> type) {

        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers()), type);
    }

    private static HttpHeaders headers() {
        var headers = new HttpHeaders();
        headers.setBearerAuth(BEARER);

        return headers;
    }
}
