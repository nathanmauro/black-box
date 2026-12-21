package dev.nathan.sbaagentic.context;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ContextConfiguration;

/** Open-loop carry-forward through the real HTTP and MCP surfaces against an isolated database. */
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "sba.local-ai.enabled=false",
            "sba.memory.embedding.enabled=false",
            "sba.summary.backend=local",
            "sba.handoffs.checkpoint-pattern=^Mechanical checkpoint"
        })
class HandoffCarryForwardHttpTest {

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper mapper;

    private final HttpClient client = HttpClient.newHttpClient();
    private String mcpSession;
    private int requestId;

    @AfterEach
    void closeHttpClient() {
        client.close();
    }

    @Test
    void aSecondHandoffKeepsWhatItNeitherRepeatsNorCloses() throws Exception {
        String repo = repo();
        String session = "s-" + UUID.randomUUID();
        JsonNode first = postHandoff(handoff(
                session, repo, "Started the fix", List.of("Ship the parser fix", "Nathan: pick a port", "Rerun CI")));

        JsonNode second = postHandoff(withCloses(
                handoff(session, repo, "Parser fix shipped", List.of("Nathan: pick a port")),
                List.of(Map.of("loop", "rerun ci", "outcome", "done", "note", "green"))));

        assertThat(texts(second.path("openLoops"))).containsExactly("Nathan: pick a port", "Ship the parser fix");
        assertThat(second.path("carried")).hasSize(1);
        assertThat(second.path("carried").get(0).path("loop").asText()).isEqualTo("Ship the parser fix");
        assertThat(second.path("carried").get(0).path("from").asText()).isEqualTo(eventId(first));
        assertThat(texts(second.path("closed"))).containsExactly("rerun ci");
        assertThat(second.path("unmatchedClosedLoops")).isEmpty();
        assertThat(texts(second.path("replaces"))).containsExactly(eventId(first));

        JsonNode recalled = recallHandoff(repo, eventId(second));
        assertThat(texts(recalled.path("openLoops"))).containsExactly("Nathan: pick a port", "Ship the parser fix");

        JsonNode unaccounted = get("/api/handoffs/unaccounted?repo=" + encode(repo));
        assertThat(unaccounted.path("total").asInt()).isEqualTo(2);
        List<JsonNode> items = list(unaccounted.path("items"));
        assertThat(items).extracting(item -> item.path("handoff").asText()).containsOnly(eventId(second));
        assertThat(items).extracting(item -> item.path("origin").asText()).containsOnly(eventId(first));
        assertThat(items)
                .filteredOn(item -> item.path("loop").asText().equals("Ship the parser fix"))
                .singleElement()
                .satisfies(item -> assertThat(item.path("carried").asBoolean()).isTrue());
        assertThat(items)
                .filteredOn(item -> item.path("loop").asText().equals("Nathan: pick a port"))
                .singleElement()
                .satisfies(item -> assertThat(item.path("carried").asBoolean()).isFalse());
    }

    @Test
    void aCheckpointNeitherReplacesTheAuthoredHandoffNorBreaksTheChain() throws Exception {
        String repo = repo();
        String session = "s-" + UUID.randomUUID();
        JsonNode authored = postHandoff(handoff(session, repo, "Authored", List.of("Question for Nathan")));
        JsonNode checkpoint = postHandoff(
                handoff(session, repo, "Mechanical checkpoint, written by a hook", List.of("teammate a: review")));

        assertThat(checkpoint.path("carried")).isEmpty();
        assertThat(texts(get("/api/handoffs/unaccounted?repo=" + encode(repo)).path("items"), "loop"))
                .containsExactly("Question for Nathan");

        JsonNode next = postHandoff(handoff(session, repo, "Authored again", List.of()));

        assertThat(texts(next.path("replaces"))).containsExactly(eventId(authored));
        assertThat(texts(next.path("openLoops"))).containsExactly("Question for Nathan");
    }

    @Test
    void namingAnotherSessionsHandoffTakesItsLoopsOver() throws Exception {
        String repo = repo();
        JsonNode dead = postHandoff(handoff("s-" + UUID.randomUUID(), repo, "Left early", List.of("Orphan A", "B")));
        String shortId = eventId(dead).substring(0, 8);

        JsonNode successor = postHandoff(withCloses(
                handoff("s-" + UUID.randomUUID(), repo, "Successor of handoff " + shortId, List.of()),
                List.of(Map.of("loop", "B", "outcome", "dropped"))));

        assertThat(texts(successor.path("openLoops"))).containsExactly("Orphan A");
        assertThat(texts(get("/api/handoffs/unaccounted?repo=" + encode(repo)).path("items"), "handoff"))
                .containsExactly(eventId(successor));
    }

    @Test
    void mcpCapturesClosesAndListsUnaccountedLoops() throws Exception {
        String repo = repo();
        String session = "s-" + UUID.randomUUID();
        initialize();
        textJson(call("captureHandoff", mcpHandoff(session, repo, List.of("One", "Two"), null)));

        JsonNode second = textJson(call(
                "captureHandoff",
                mcpHandoff(
                        session,
                        repo,
                        List.of(),
                        List.of(
                                Map.of("loop", "Two", "outcome", "done"),
                                Map.of("loop", "Three", "outcome", "done")))));
        JsonNode listed = textJson(call("unaccountedLoops", Map.of("repo", repo)));

        assertThat(texts(second.path("openLoops"))).containsExactly("One");
        assertThat(texts(second.path("unmatchedClosedLoops"))).containsExactly("Three");
        assertThat(texts(listed.path("items"), "loop")).containsExactly("One");
    }

    private static String repo() {
        return "/example/repo-" + UUID.randomUUID();
    }

    private static Map<String, Object> handoff(String session, String repo, String summary, List<String> loops) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", "claude");
        body.put("clientSessionId", session);
        body.put("repo", repo);
        body.put("contextSummary", summary);
        body.put("openLoops", loops);
        body.put("nextAction", "continue");

        return body;
    }

    private static Map<String, Object> withCloses(Map<String, Object> body, List<Map<String, String>> closes) {
        body.put("closedLoops", closes);

        return body;
    }

    private static Map<String, Object> mcpHandoff(
            String session, String repo, List<String> loops, List<Map<String, String>> closes) {
        Map<String, Object> args = handoff(session, repo, "MCP handoff", loops);
        args.put("toAgent", "next-session");
        if (closes != null) {
            args.put("closedLoops", closes);
        }

        return args;
    }

    private JsonNode postHandoff(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/handoffs"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);

        return mapper.readTree(response.body());
    }

    private JsonNode recallHandoff(String repo, String eventId) throws Exception {
        JsonNode recall = get("/api/recall?scope=" + encode(repo) + "&kinds=handoff&withinHours=24");
        for (JsonNode item : recall.path("items")) {
            if (item.path("eventId").asText().equals(eventId)) {
                return item;
            }
        }
        throw new AssertionError("handoff " + eventId + " not recalled: " + recall);
    }

    private JsonNode get(String path) throws Exception {
        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(15))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);

        return mapper.readTree(response.body());
    }

    private void initialize() throws Exception {
        rpc(
                "initialize",
                Map.of(
                        "protocolVersion",
                        "2024-11-05",
                        "capabilities",
                        Map.of(),
                        "clientInfo",
                        Map.of("name", "carry-forward", "version", "1")));
        postMcp(Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));
    }

    private JsonNode call(String name, Map<String, Object> args) throws Exception {
        return rpc("tools/call", Map.of("name", name, "arguments", args));
    }

    private JsonNode rpc(String method, Map<String, Object> params) throws Exception {
        HttpResponse<String> response =
                postMcp(Map.of("jsonrpc", "2.0", "id", ++requestId, "method", method, "params", params));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        String body = response.body();
        if (response.headers().firstValue("Content-Type").orElse("").contains("text/event-stream")) {
            body = body.lines()
                    .filter(line -> line.startsWith("data:"))
                    .map(line -> line.substring(5).strip())
                    .findFirst()
                    .orElseThrow();
        }
        JsonNode envelope = mapper.readTree(body);
        assertThat(envelope.has("error")).as(envelope.toString()).isFalse();

        return envelope.path("result");
    }

    private HttpResponse<String> postMcp(Map<String, Object> body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream");
        if (mcpSession != null) {
            request.header("Mcp-Session-Id", mcpSession);
        }
        HttpResponse<String> response = client.send(
                request.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        response.headers().firstValue("Mcp-Session-Id").ifPresent(value -> mcpSession = value);

        return response;
    }

    private JsonNode textJson(JsonNode result) throws Exception {
        assertThat(result.path("isError").asBoolean()).as(result.toString()).isFalse();

        return mapper.readTree(result.path("content").get(0).path("text").asText());
    }

    private static String eventId(JsonNode response) {
        return response.path("eventId").asText();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static List<JsonNode> list(JsonNode array) {
        List<JsonNode> out = new ArrayList<>();
        array.forEach(out::add);

        return out;
    }

    private static List<String> texts(JsonNode array) {
        return list(array).stream().map(JsonNode::asText).toList();
    }

    private static List<String> texts(JsonNode array, String field) {
        return list(array).stream().map(node -> node.path(field).asText()).toList();
    }
}
