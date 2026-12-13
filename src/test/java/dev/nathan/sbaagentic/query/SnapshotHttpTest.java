package dev.nathan.sbaagentic.query;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.project.ProjectKey;
import dev.nathan.sbaagentic.query.internal.adapter.out.sqlite.SqliteReadEpoch;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.util.Base64;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;

@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.datasource.hikari.connection-timeout=1000",
            "sba.memory.embedding.enabled=false",
            "sba.elasticsearch.enabled=false",
            "sba.local-ai.enabled=false"
        })
class SnapshotHttpTest {

    @LocalServerPort
    int port;

    @Autowired
    DataSource dataSource;

    @Autowired
    ObjectMapper json;

    @Autowired
    @Qualifier("sqliteWriter")
    HikariDataSource writer;

    @Autowired
    SqliteReadEpoch epoch;

    @ParameterizedTest
    @ValueSource(strings = {"graph", "ideas"})
    void coldSnapshotAndConditionalReadSucceedWithTheOnlyWriterHeld(String route) throws Exception {
        String project = "/fixture/saturated-snapshots";
        String path = route.equals("graph")
                ? "/api/projects/" + ProjectKey.of(project).encoded() + "/graph"
                : "/api/ideas?repo=" + project;
        epoch.close();
        try (var held = writer.getConnection()) {
            var first = get(path, null);
            assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
            String tag = first.headers().firstValue("ETag").orElseThrow();
            var second = get(path, tag);
            assertThat(second.statusCode()).as(second.body()).isEqualTo(304);
            assertThat(second.body()).isEmpty();
            assertThat(epoch.current()).as("usable epoch under saturation").isPresent();
        }
    }

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void weakValidatorsAndFreshGraphFollowCommitAndRollbackAcrossConnections() throws Exception {
        String path = "/repos/snapshots";
        String key = Base64.getUrlEncoder().withoutPadding().encodeToString(path.getBytes(StandardCharsets.UTF_8));
        String uri = "/api/projects/" + key + "/graph";
        var initial = get(uri, null);
        String tag = initial.headers().firstValue("ETag").orElseThrow();
        assertThat(initial.statusCode()).isEqualTo(200);
        assertThat(tag).startsWith("W/\"");
        var hit = get(uri, tag);
        assertThat(hit.statusCode()).isEqualTo(304);
        assertThat(hit.body()).isEmpty();
        assertThat(get(uri, null).body()).isEqualTo(initial.body());

        var payload = Map.of(
                "source", "manual", "clientSessionId", "graph-epoch", "repo", path, "decision", "Visible graph update");
        var created = http.send(
                HttpRequest.newBuilder(url("/api/decisions"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(created.statusCode()).isEqualTo(200);
        String eventId = json.readTree(created.body()).path("eventId").asText();
        var fresh = get(uri, tag);
        assertThat(fresh.statusCode()).isEqualTo(200);
        assertThat(fresh.body()).contains(eventId, "Visible graph update");
        String freshTag = fresh.headers().firstValue("ETag").orElseThrow();
        assertThat(freshTag).isNotEqualTo(tag);

        String file = new JdbcTemplate(dataSource)
                .queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        try (var other = DriverManager.getConnection("jdbc:sqlite:" + file)) {
            other.setAutoCommit(false);
            try (var edit =
                    other.prepareStatement("UPDATE agent_sessions SET title=? WHERE client_session_id='graph-epoch'")) {
                edit.setString(1, "Uncommitted");
                edit.executeUpdate();
                assertThat(get(uri, freshTag).statusCode()).isEqualTo(304);
                other.rollback();
                assertThat(get(uri, freshTag).statusCode()).isEqualTo(304);
                edit.setString(1, "New visible title");
                edit.executeUpdate();
                other.commit();
            }
        }
        var external = get(uri, freshTag);
        assertThat(external.statusCode()).isEqualTo(200);
        assertThat(external.body()).contains("New visible title").doesNotContain("Uncommitted");
    }

    @Test
    void wholeCorpusFacetValidatorsFollowTheEffectiveViewAndCommittedEvents() throws Exception {
        String base = "/api/events/facets";
        var before = get(base, null);
        String tag = before.headers().firstValue("ETag").orElseThrow();
        assertThat(get(base + "?meaningful=true&q=is%3Aall", tag).statusCode()).isEqualTo(304);
        var meaningful = get(base + "?meaningful=true", null);
        String meaningfulTag = meaningful.headers().firstValue("ETag").orElseThrow();

        var event = Map.of(
                "source",
                "manual",
                "clientSessionId",
                "snapshot-facet-session",
                "eventType",
                "SessionStart",
                "cwd",
                "/fixture/facet-state");
        var added = http.send(
                HttpRequest.newBuilder(url("/api/events"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(event)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(added.statusCode()).as(added.body()).isEqualTo(200);
        // Query-free counts are a time-boxed snapshot (EventFacetSnapshotsTest covers its expiry),
        // so the capture leaves the validator alone. Any filter counts the committed rows exactly.
        assertThat(get(base, tag).statusCode()).isEqualTo(304);
        var exact = get(base + "?q=since%3A1970-01-01", null);
        assertThat(exact.statusCode()).isEqualTo(200);
        assertThat(json.readTree(exact.body()).path("total").asLong())
                .isEqualTo(json.readTree(before.body()).path("total").asLong() + 1);
        assertThat(get(base + "?meaningful=true", meaningfulTag).statusCode()).isEqualTo(304);
        String human =
                get(base + "?humanOnly=true", null).headers().firstValue("ETag").orElseThrow();
        assertThat(get(base + "?humanOnly=true&meaningful=true", human).statusCode())
                .isEqualTo(304);
        var moving = get(base + "?q=last%3A1h", tag);
        assertThat(moving.statusCode()).isEqualTo(200);
        assertThat(moving.headers().firstValue("ETag")).isEmpty();
    }

    @Test
    void cachedIdeasHonorFiltersAndConditionalReads() throws Exception {
        var initial = get("/api/ideas?q=empty", null);
        assertThat(initial.statusCode()).isEqualTo(200);
        String tag = initial.headers().firstValue("ETag").orElseThrow();
        assertThat(get("/api/ideas?q=empty", tag).statusCode()).isEqualTo(304);
        assertThat(get("/api/ideas?q=other", null).statusCode()).isEqualTo(200);
    }

    @Test
    void gzipAndIdentityShareAWeakValidatorAndConditionalResponsesStayEmpty() throws Exception {
        String project = "/fixture/large-graph";
        var capture = Map.of(
                "source",
                "manual",
                "clientSessionId",
                "gzip-fixture",
                "repo",
                project,
                "decision",
                "Synthetic evidence for graph compression. ".repeat(180));
        var created = http.send(
                HttpRequest.newBuilder(url("/api/decisions"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(capture)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(created.statusCode()).isEqualTo(200);
        String path = "/api/projects/" + ProjectKey.of(project).encoded() + "/graph";
        var identity = encoded(path, "identity", null);
        var packed = encoded(path, "gzip, deflate, br", null);
        assertThat(packed.headers().firstValue("Content-Encoding")).contains("gzip");
        assertThat(packed.headers().firstValueAsLong("Content-Length").orElseThrow())
                .isEqualTo(packed.body().length);
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(packed.body()))) {
            assertThat(gzip.readAllBytes()).isEqualTo(identity.body());
        }
        String tag = identity.headers().firstValue("ETag").orElseThrow();
        assertThat(packed.headers().firstValue("ETag")).contains(tag);
        var forbidden = encoded(path, "gzip;q=0, *;q=1", null);
        assertThat(forbidden.headers().firstValue("Content-Encoding")).isEmpty();
        assertThat(forbidden.body()).isEqualTo(identity.body());
        for (String coding : new String[] {"identity", "gzip", "gzip;q=0"}) {
            var unchanged = encoded(path, coding, tag);
            assertThat(unchanged.statusCode()).isEqualTo(304);
            assertThat(unchanged.body()).isEmpty();
            assertThat(String.join(",", unchanged.headers().allValues("Vary"))).containsIgnoringCase("Accept-Encoding");
        }
    }

    private HttpResponse<byte[]> encoded(String path, String encoding, String tag) throws Exception {
        var request = HttpRequest.newBuilder(url(path))
                .header("Accept", "application/json")
                .header("Accept-Encoding", encoding);
        if (tag != null) {
            request.header("If-None-Match", tag);
        }

        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void preservesMvcNegotiationForVendorJsonAndUnsupportedMedia() throws Exception {
        for (String media :
                new String[] {"application/vnd.demo+json", "text/plain", "application/json;charset=UTF-16"}) {
            var request = HttpRequest.newBuilder(url("/api/ideas"))
                    .header("Accept", media)
                    .GET()
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (media.equals("application/vnd.demo+json")) {
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.headers().firstValue("Content-Type")).contains(media);
                assertThat(json.readTree(response.body()).has("items")).isTrue();
            } else {
                assertThat(response.statusCode()).isEqualTo(406);
            }
        }
    }

    private URI url(String path) {

        return URI.create("http://127.0.0.1:" + port + path);
    }

    private HttpResponse<String> get(String path, String tag) throws Exception {
        var request = HttpRequest.newBuilder(url(path)).header("Accept", "application/json");
        if (tag != null) {
            request.header("If-None-Match", tag);
        }

        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
