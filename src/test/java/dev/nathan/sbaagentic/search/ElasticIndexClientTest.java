package dev.nathan.sbaagentic.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.nathan.sbaagentic.memory.ElasticsearchProperties;
import dev.nathan.sbaagentic.memory.internal.adapter.out.http.ElasticIndexClient;
import dev.nathan.sbaagentic.memory.internal.application.SearchService;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.AgentSession;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ElasticIndexClientTest {
    @Test
    void concurrentFirstCapturesShareOneProbeAndEachWriteIsAcknowledged() throws Exception {
        var heads = new AtomicInteger();
        var writes = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if ("HEAD".equals(exchange.getRequestMethod())) {
                heads.incrementAndGet();
            } else {
                writes.incrementAndGet();
                readBody(exchange);
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try (var threads = Executors.newFixedThreadPool(8)) {
            var client = client(server, true);
            var start = new CyclicBarrier(8);
            Callable<Boolean> task = () -> {
                start.await(5, TimeUnit.SECONDS);

                return client.index(session(), event());
            };
            for (var write : threads.invokeAll(java.util.Collections.nCopies(8, task))) {
                assertThat(write.get()).isTrue();
            }
            assertThat(heads.get()).isOne();
            assertThat(writes.get()).isEqualTo(8);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void captureTimeoutLeavesTheExplicitSearchTimeoutAndRecoveryIntact() throws Exception {
        var slowWrites = new java.util.concurrent.atomic.AtomicBoolean(true);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var remote = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(remote);
            server.createContext("/", exchange -> {
                if ("HEAD".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();

                    return;
                }
                readBody(exchange);
                boolean search = exchange.getRequestURI().getPath().endsWith("/_search");
                if (search || slowWrites.get()) {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                respondJson(exchange, search ? "{\"hits\":{\"hits\":[{\"_id\":\"test\",\"_source\":{}}]}}" : "{}");
            });
            server.start();
            var settings = new ElasticsearchProperties();
            settings.setEnabled(true);
            settings.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            settings.setTimeout(Duration.ofSeconds(2));
            settings.setCaptureTimeout(Duration.ofMillis(80));
            var client = new ElasticIndexClient(settings);
            assertThat(client.index(session(), event())).isFalse();
            assertThat(client.search("fixture", 1)).hasSize(1);
            slowWrites.set(false);
            assertThat(client.index(session(), event())).isTrue();
            settings.setTimeout(Duration.ofMillis(40));
            assertThat(settings.getCaptureTimeout()).isEqualTo(Duration.ofMillis(40));
            assertThatThrownBy(() -> settings.setCaptureTimeout(Duration.ZERO))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failingIndexProbeDoesNotAttemptToCreateOrWriteTheIndex() throws Exception {
        var methods = new CopyOnWriteArrayList<String>();
        var status = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            methods.add(exchange.getRequestMethod());
            exchange.sendResponseHeaders(status.get(), -1);
            exchange.close();
        });
        server.start();
        try {
            for (int code : List.of(401, 403, 429, 500, 503)) {
                status.set(code);
                methods.clear();
                assertThat(client(server, true).index(session(), event())).isFalse();
                assertThat(methods).containsExactly("HEAD");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void indexCreationUsesZeroReplicasForLocalSingleNodeDefault() throws Exception {
        AtomicReference<String> createBody = new AtomicReference<>();
        AtomicReference<String> documentBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sba-agentic-events", exchange -> {
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(404, -1);

                return;
            }
            if ("PUT".equals(exchange.getRequestMethod())) {
                createBody.set(readBody(exchange));
                respondJson(exchange, "{\"acknowledged\":true}");

                return;
            }
            exchange.sendResponseHeaders(405, -1);
        });
        server.createContext("/sba-agentic-events/_doc/event-1", exchange -> {
            documentBody.set(readBody(exchange));
            respondJson(exchange, "{\"result\":\"created\"}");
        });
        server.start();
        try {
            ElasticIndexClient client = client(server, true);

            boolean indexed = client.index(session(), event());

            assertThat(indexed).isTrue();
            assertThat(createBody.get()).contains("\"settings\"").contains("\"number_of_replicas\":0");
            assertThat(documentBody.get()).contains("\"text\":\"elastic smoke test note\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void searchUsesFuzzyRelevanceQuery() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sba-agentic-events/_search", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respondJson(exchange, """
                {
                  "hits": {
                    "hits": [
                      {
                        "_id": "event-1",
                        "_score": 7.25,
                        "_source": {
                          "text": "elastic smoke test",
                          "title": "Elastic smoke",
                          "source": "manual"
                        }
                      }
                    ]
                  }
                }
                """);
        });
        server.start();
        try {
            ElasticsearchProperties properties = new ElasticsearchProperties();
            properties.setEnabled(true);
            properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            properties.setTimeout(Duration.ofSeconds(2));
            ElasticIndexClient client = new ElasticIndexClient(properties);

            List<Map<String, Object>> hits = client.search("elstic smook", 7);

            assertThat(requestBody.get())
                    .contains("\"fuzziness\":\"AUTO\"")
                    .contains("\"minimum_should_match\":1")
                    .contains("\"highlight\"")
                    .doesNotContain("\"sort\"");
            assertThat(hits).hasSize(1);
            assertThat(hits.getFirst().get("score")).isEqualTo(7.25);
        } finally {
            server.stop(0);
        }
    }

    /**
     * {@code _field_caps} parsing: a canned {@code _field_caps} response with a keyword field
     * ({@code source}: searchable + aggregatable) and an analyzed text field ({@code text}:
     * searchable, not aggregatable) must parse into the {@code {name,type,searchable,aggregatable}}
     * shape that {@code FieldInfo} consumes, choosing the first capability entry per field and
     * skipping internal {@code _}-prefixed fields.
     */
    @Test
    void fieldCapsParsesNameTypeSearchableAggregatable() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sba-agentic-events/_field_caps", exchange -> respondJson(exchange, """
            {
              "indices": ["sba-agentic-events"],
              "fields": {
                "source": {
                  "keyword": { "type": "keyword", "searchable": true, "aggregatable": true }
                },
                "text": {
                  "text": { "type": "text", "searchable": true, "aggregatable": false }
                },
                "_id": {
                  "_id": { "type": "_id", "searchable": true, "aggregatable": false }
                }
              }
            }
            """));
        server.start();
        try {
            ElasticIndexClient client = client(server, true);

            List<Map<String, Object>> caps = client.fieldCaps();

            // Internal _-prefixed fields are skipped, so only source and text survive.
            assertThat(caps).hasSize(2);
            Map<String, Object> source = capFor(caps, "source");
            assertThat(source.get("type")).isEqualTo("keyword");
            assertThat(source.get("searchable")).isEqualTo(true);
            assertThat(source.get("aggregatable")).isEqualTo(true);
            Map<String, Object> text = capFor(caps, "text");
            assertThat(text.get("type")).isEqualTo("text");
            assertThat(text.get("searchable")).isEqualTo(true);
            assertThat(text.get("aggregatable")).isEqualTo(false);

            // The parsed maps are exactly what FieldInfo.fromMap consumes into FieldCap{...}.
            SearchService.FieldInfo info = SearchService.FieldInfo.fromMap(source);
            assertThat(info.name()).isEqualTo("source");
            assertThat(info.type()).isEqualTo("keyword");
            assertThat(info.searchable()).isTrue();
            assertThat(info.aggregatable()).isTrue();
        } finally {
            server.stop(0);
        }
    }

    /**
     * {@code _terms_enum} body construction + {@code terms[]} extraction against the canonical
     * example from the Elasticsearch docs (n=74): {@code POST /{index}/_terms_enum} with body
     * {@code {field, string, size, case_insensitive}} returning {@code {"terms":["kibana"],
     * "complete":true}}. The client must send those four body fields and read the top-level
     * {@code terms} array, ignoring the {@code complete} flag.
     */
    @Test
    void termsEnumBuildsBodyAndExtractsTerms() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sba-agentic-events/_terms_enum", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respondJson(exchange, """
                {"terms":["kibana"],"complete":true}
                """);
        });
        server.start();
        try {
            ElasticIndexClient client = client(server, true);

            List<String> terms = client.termsEnum("source", "kiba", 10);

            assertThat(requestBody.get())
                    .contains("\"field\":\"source\"")
                    .contains("\"string\":\"kiba\"")
                    .contains("\"size\":10")
                    .contains("\"case_insensitive\":false");
            assertThat(terms).containsExactly("kibana");
        } finally {
            server.stop(0);
        }
    }

    /**
     * {@code _terms_enum} is unsupported on analyzed text fields (it returns {@code []} for them), so
     * the client short-circuits {@code title}/{@code text} to an empty list WITHOUT issuing any HTTP
     * call — the keyword-only whitelist guards the request.
     */
    @Test
    void termsEnumReturnsEmptyForTextFieldsWithoutCallingElasticsearch() throws Exception {
        AtomicReference<Boolean> called = new AtomicReference<>(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sba-agentic-events/_terms_enum", exchange -> {
            called.set(true);
            respondJson(exchange, """
                {"terms":["should-not-be-returned"],"complete":true}
                """);
        });
        server.start();
        try {
            ElasticIndexClient client = client(server, true);

            assertThat(client.termsEnum("title", "El", 10)).isEmpty();
            assertThat(client.termsEnum("text", "sm", 10)).isEmpty();
            assertThat(called.get()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    /**
     * When Elasticsearch is disabled, {@code _terms_enum} is never attempted (even for an otherwise
     * supported keyword field), so the caller falls back to the SQLite {@code DISTINCT} path.
     */
    @Test
    void termsEnumReturnsEmptyWhenElasticsearchDisabled() throws Exception {
        AtomicReference<Boolean> called = new AtomicReference<>(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sba-agentic-events/_terms_enum", exchange -> {
            called.set(true);
            respondJson(exchange, """
                {"terms":["unreachable"],"complete":true}
                """);
        });
        server.start();
        try {
            ElasticIndexClient client = client(server, false);

            assertThat(client.termsEnum("source", "cl", 10)).isEmpty();
            assertThat(called.get()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void compactSearchProjectsFieldsAndDistinguishesUnavailableIndex() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sba-agentic-events/_search", exchange -> {
            body.set(readBody(exchange));
            respondJson(exchange, """
                {"hits":{"hits":[{"_id":"event-1","_source":{"sessionId":"session-1","source":"manual"},
                "highlight":{"text":["bounded excerpt"]}}]}}
                """);
        });
        server.start();
        ElasticIndexClient client = client(server, true);
        try {
            var result = client.searchCompact("fixture", 200);
            assertThat(result.status()).isEqualTo("searched");
            assertThat(result.items().getFirst().text()).isEqualTo("bounded excerpt");
            var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body.get());
            assertThat(json.path("_source").toString()).doesNotContain("text", "metadata", "toolOutput");
            assertThat(json.path("highlight").path("pre_tags").get(0).asText()).isEmpty();
            assertThat(json.path("query").path("bool").path("should")).hasSize(2);
        } finally {
            server.stop(0);
        }
        assertThat(client.searchCompact("fixture", 200).status()).isEqualTo("unavailable");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
            named = "SBA_COMPACT_ELASTIC_TEST_URL",
            matches = "http://127\\.0\\.0\\.1:[0-9]+")
    void compactSearchWorksAgainstDisposableElasticsearch() throws Exception {
        String origin = System.getenv("SBA_COMPACT_ELASTIC_TEST_URL");
        String indexName = "bb-compact-test-" + java.util.UUID.randomUUID();
        ElasticsearchProperties properties = new ElasticsearchProperties();
        properties.setEnabled(true);
        properties.setBaseUrl(origin);
        properties.setIndexName(indexName);
        properties.setTimeout(Duration.ofSeconds(10));
        ElasticIndexClient client = new ElasticIndexClient(properties);
        var http = java.net.http.HttpClient.newHttpClient();
        try {
            assertThat(client.index(session(), event())).isTrue();
            var refresh = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create(origin + "/" + indexName + "/_refresh"))
                    .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                    .build();
            assertThat(http.send(refresh, java.net.http.HttpResponse.BodyHandlers.discarding())
                            .statusCode())
                    .isEqualTo(200);
            var found = client.searchCompact("elastic smoke", 200);
            assertThat(found.status()).isEqualTo("searched");
            assertThat(found.items()).hasSize(1);
            assertThat(found.items().getFirst().text())
                    .contains("elastic smoke")
                    .doesNotContain("<mark>");
            assertThat(found.items().getFirst().eventId()).isEqualTo("event-1");
        } finally {
            var remove = java.net.http.HttpRequest.newBuilder(java.net.URI.create(origin + "/" + indexName))
                    .DELETE()
                    .build();
            http.send(remove, java.net.http.HttpResponse.BodyHandlers.discarding());
        }
    }

    private static ElasticIndexClient client(HttpServer server, boolean enabled) {
        ElasticsearchProperties properties = new ElasticsearchProperties();
        properties.setEnabled(enabled);
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setTimeout(Duration.ofSeconds(2));

        return new ElasticIndexClient(properties);
    }

    private static Map<String, Object> capFor(List<Map<String, Object>> caps, String name) {
        return caps.stream()
                .filter(cap -> name.equals(cap.get("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no field cap named " + name));
    }

    private static AgentSession session() {
        Instant observedAt = Instant.parse("2026-06-07T19:00:00Z");

        return new AgentSession(
                "session-1",
                "manual",
                "client-session-1",
                "Elastic smoke",
                "/tmp/sba-agentic",
                null,
                observedAt,
                observedAt,
                1,
                null);
    }

    private static AgentEvent event() {
        return new AgentEvent(
                "event-1",
                "session-1",
                "manual",
                "client-session-1",
                "turn-1",
                "ManualCapture",
                "user",
                "elastic smoke test note",
                null,
                null,
                null,
                Map.of("title", "Elastic smoke"),
                Instant.parse("2026-06-07T19:00:00Z"));
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void respondJson(HttpExchange exchange, String body) throws IOException {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, response.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(response);
        }
    }
}
