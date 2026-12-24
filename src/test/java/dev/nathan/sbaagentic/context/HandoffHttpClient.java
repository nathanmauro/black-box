package dev.nathan.sbaagentic.context;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Captures, recalls and lists handoffs over real HTTP and MCP calls to the test's own server. */
abstract class HandoffHttpClient {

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

    static String repo() {
        return "/example/repo-" + UUID.randomUUID();
    }

    static Map<String, Object> handoff(String session, String repo, String summary, List<String> loops) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", "claude");
        body.put("clientSessionId", session);
        body.put("repo", repo);
        body.put("contextSummary", summary);
        body.put("openLoops", loops);
        body.put("nextAction", "continue");

        return body;
    }

    static Map<String, Object> withCloses(Map<String, Object> body, List<? extends Map<String, ?>> closes) {
        body.put("closedLoops", closes);

        return body;
    }

    static Map<String, Object> mcpHandoff(
            String session, String repo, List<String> loops, List<? extends Map<String, ?>> closes) {
        Map<String, Object> args = handoff(session, repo, "MCP handoff", loops);
        args.put("toAgent", "next-session");
        if (closes != null) {
            args.put("closedLoops", closes);
        }

        return args;
    }

    JsonNode postHandoff(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = tryHandoff(body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);

        return mapper.readTree(response.body());
    }

    JsonNode postEvent(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/events"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))));
        assertThat(response.statusCode()).as(response.body()).isBetween(200, 299);

        return mapper.readTree(response.body());
    }

    HttpResponse<String> tryHandoff(Map<String, Object> body) throws Exception {
        return send(HttpRequest.newBuilder(uri("/api/handoffs"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))));
    }

    HttpResponse<String> tryGet(String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).GET());
    }

    JsonNode recallHandoff(String repo, String eventId) throws Exception {
        JsonNode recall = get("/api/recall?scope=" + encode(repo) + "&kinds=handoff&withinHours=24");
        for (JsonNode item : recall.path("items")) {
            if (item.path("eventId").asText().equals(eventId)) {
                return item;
            }
        }
        throw new AssertionError("handoff " + eventId + " not recalled: " + recall);
    }

    JsonNode get(String path) throws Exception {
        HttpResponse<String> response = tryGet(path);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);

        return mapper.readTree(response.body());
    }

    void initialize() throws Exception {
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

    JsonNode call(String name, Map<String, Object> args) throws Exception {
        return rpc("tools/call", Map.of("name", name, "arguments", args));
    }

    JsonNode rpc(String method, Map<String, Object> params) throws Exception {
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
        HttpRequest.Builder request = HttpRequest.newBuilder(uri("/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream");
        if (mcpSession != null) {
            request.header("Mcp-Session-Id", mcpSession);
        }
        HttpResponse<String> response =
                send(request.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))));
        response.headers().firstValue("Mcp-Session-Id").ifPresent(value -> mcpSession = value);

        return response;
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString());
    }

    JsonNode textJson(JsonNode result) throws Exception {
        assertThat(result.path("isError").asBoolean()).as(result.toString()).isFalse();

        return mapper.readTree(result.path("content").get(0).path("text").asText());
    }

    static String eventId(JsonNode response) {
        return response.path("eventId").asText();
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static List<JsonNode> list(JsonNode array) {
        List<JsonNode> out = new ArrayList<>();
        array.forEach(out::add);

        return out;
    }

    static List<String> texts(JsonNode array) {
        return list(array).stream().map(JsonNode::asText).toList();
    }

    static List<String> texts(JsonNode array, String field) {
        return list(array).stream().map(node -> node.path(field).asText()).toList();
    }
}
