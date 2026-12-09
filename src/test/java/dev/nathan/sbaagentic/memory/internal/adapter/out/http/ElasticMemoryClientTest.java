package dev.nathan.sbaagentic.memory.internal.adapter.out.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.nathan.sbaagentic.memory.ElasticsearchProperties;
import dev.nathan.sbaagentic.memory.MemoryRetrievalProperties;
import dev.nathan.sbaagentic.memory.MemoryRetrievalUnavailable;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ElasticMemoryClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void recorderStatusDoesNotWaitForTheFullSearchTimeout() throws Exception {
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        try {
            var config = new ElasticsearchProperties();
            config.setEnabled(true);
            config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            config.setTimeout(Duration.ofSeconds(3));
            var client = new ElasticIndexClient(config);
            long start = System.nanoTime();
            assertThat(client.health().available()).isFalse();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void healthAndRetrievalOnlyExposeTheNumericProviderStatus() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = "private fixture response".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("X-Fixture", "private fixture header");
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(503, -1);
            } else {
                exchange.sendResponseHeaders(503, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            var properties = new ElasticsearchProperties();
            properties.setEnabled(true);
            properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var index = new ElasticIndexClient(properties);
            var memory = new ElasticMemoryClient(properties, new MemoryRetrievalProperties());
            String expected = "Elasticsearch returned HTTP 503";

            assertThat(index.health().detail()).isEqualTo(expected);
            assertThat(memory.status().detail()).isEqualTo(expected);
            assertThatThrownBy(() -> memory.bm25("fixture", 1))
                    .isInstanceOf(MemoryRetrievalUnavailable.class)
                    .hasMessage(expected)
                    .hasNoCause();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void buildsBm25QueryAgainstMemoryTextAndMetadataFields() throws Exception {
        MemoryRetrievalProperties properties = new MemoryRetrievalProperties();

        String json = objectMapper.writeValueAsString(ElasticMemoryClient.bm25Query("agent memory", 7, properties));

        assertThat(json)
                .contains("\"size\":7")
                .contains("\"multi_match\"")
                .contains("\"query\":\"agent memory\"")
                .contains("\"fields\"")
                .contains("text^4")
                .contains("title^3")
                .contains("source_path^2")
                .contains("sourcePath^2")
                .contains("corpus")
                .contains("project")
                .contains("\"highlight\"");
    }

    @Test
    void buildsKnnQueryWithConfiguredVectorFieldAndDimensions() throws Exception {
        MemoryRetrievalProperties properties = new MemoryRetrievalProperties();
        properties.setVectorField("memory_vector");

        String json = objectMapper.writeValueAsString(
                ElasticMemoryClient.knnQuery(new float[] {0.1f, 0.2f, 0.3f}, 5, properties));

        assertThat(json)
                .contains("\"size\":5")
                .contains("\"knn\"")
                .contains("\"field\":\"memory_vector\"")
                .contains("\"query_vector\":[0.1,0.2,0.3]")
                .contains("\"k\":5")
                .contains("\"num_candidates\"");
    }

    @Test
    void defaultsToAgentMemoryVectorField() {
        MemoryRetrievalProperties properties = new MemoryRetrievalProperties();

        assertThat(properties.getVectorField()).isEqualTo("vector");
    }

    @Test
    void mapsChronicleMetadataFromSearchHits() {
        var response = java.util.Map.of(
                "hits",
                java.util.Map.of(
                        "hits",
                        java.util.List.of(java.util.Map.of(
                                "_id",
                                "chronicle-1",
                                "_score",
                                9.5,
                                "_source",
                                java.util.Map.of(
                                        "corpus", "chronicle",
                                        "project", "chronicle",
                                        "sourcePath", "/home/user/agent-memory/notes/summary.md",
                                        "ts", "2026-06-06T04:51:00.000Z",
                                        "title", "Memory summary",
                                        "text", "Chronicle memory text")))));

        var hits = ElasticMemoryClient.mapHits(response);

        assertThat(hits).hasSize(1);
        assertThat(hits.getFirst().source()).isEqualTo("chronicle");
        assertThat(hits.getFirst().sourcePath()).endsWith("summary.md");
        assertThat(hits.getFirst().timestamp()).isEqualTo("2026-06-06T04:51:00.000Z");
        assertThat(hits.getFirst().title()).isEqualTo("Memory summary");
        assertThat(hits.getFirst().text()).isEqualTo("Chronicle memory text");
    }
}
