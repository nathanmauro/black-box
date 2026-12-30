package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariDataSource;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.project.ProjectKey;
import dev.nathan.sbaagentic.recording.EventFacetCounts;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.profiles.active=offline",
            "spring.datasource.hikari.connection-timeout=1000",
            // The Stream's own read budgets default to 20 s and 5 s; match the reader deadline here.
            "sba.stream.feed-deadline=2s",
            "sba.stream.count-deadline=2s"
        })
class SqliteReadPoolHttpTest {
    @Autowired
    ApplicationContext app;

    @Autowired
    TestRestTemplate http;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PlatformTransactionManager manager;

    @ParameterizedTest
    @ValueSource(strings = {"/api/status", "/api/events/{event}", "/api/sessions/{session}"})
    void recorderStatusAndStableReferencesReadThroughAnOccupiedWriter(String endpoint) throws Exception {
        var capture = http.postForObject(
                "/api/events",
                Map.of(
                        "source",
                        "manual",
                        "clientSessionId",
                        "catalog-reference-read",
                        "eventType",
                        "Observation",
                        "text",
                        "Exact reference while capturing"),
                JsonNode.class);
        String event = capture.path("eventId").asText();
        String session = capture.path("sessionId").asText();
        assertThat(event).isNotBlank();
        assertThat(session).isNotBlank();
        String path = endpoint.replace("{event}", event).replace("{session}", session);
        try (var heldWriter =
                app.getBean("sqliteWriter", HikariDataSource.class).getConnection()) {
            var response = http.getForEntity(path, JsonNode.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            if (endpoint.equals("/api/status")) {
                assertThat(response.getBody().path("storage").path("events").asLong())
                        .isPositive();
            } else {
                assertThat(response.getBody().path("id").asText())
                        .isEqualTo(endpoint.contains("{event}") ? event : session);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/api/sessions/{parent}/links",
                "/api/session-links/child-counts?ids={parent}",
                "/api/dag?sessionId={parent}"
            })
    void sessionLineageCanBeReadWhileTheWriterIsBusy(String endpoint) throws Exception {
        String parent = captureSession("lineage-read-parent-" + endpoint.hashCode());
        String child = captureSession("lineage-read-child-" + endpoint.hashCode());
        var link = Map.of("parentSessionId", parent, "childSessionId", child, "linkType", "spawned");
        assertThat(http.postForEntity("/api/session-links", link, JsonNode.class)
                        .getStatusCode())
                .isEqualTo(HttpStatus.OK);
        String path = endpoint.replace("{parent}", parent);
        JsonNode expected = http.getForObject(path, JsonNode.class);
        if (endpoint.contains("child-counts")) {
            assertThat(expected.path(parent).asInt()).isOne();
        } else {
            assertThat(expected.toString()).contains(child);
        }
        try (var heldWriter =
                app.getBean("sqliteWriter", HikariDataSource.class).getConnection()) {
            var response = http.getForEntity(path, JsonNode.class);
            assertThat(response.getStatusCode()).as(endpoint).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).isEqualTo(expected);
        }
    }

    @Test
    void pickerProjectionPreservesSessionFiltersOrderAndExactDetail() throws Exception {
        String session = captureSession("picker-projection");
        String summary = "A long saved summary. ".repeat(6000);
        jdbc.update("UPDATE agent_sessions SET summary = ? WHERE id = ?", summary, session);
        String url = "/api/sessions?limit=250&includeChildren=true";
        try (var heldWriter =
                app.getBean("sqliteWriter", HikariDataSource.class).getConnection()) {
            JsonNode full = http.getForObject(url, JsonNode.class);
            JsonNode choices = http.getForObject(url + "&includeSummary=false", JsonNode.class);
            assertThat(choices.size()).isEqualTo(full.size());
            boolean found = false;
            for (int i = 0; i < full.size(); i++) {
                var record = full.get(i);
                if (record.path("id").asText().equals(session)) {
                    found = true;
                    assertThat(record.path("summary").asText()).isEqualTo(summary);
                }
                var projected = (com.fasterxml.jackson.databind.node.ObjectNode) record.deepCopy();
                projected.putNull("summary");
                assertThat(choices.get(i)).isEqualTo(projected);
            }
            assertThat(found).isTrue();
            assertThat(http.getForObject("/api/sessions/" + session, JsonNode.class)
                            .path("summary")
                            .asText())
                    .isEqualTo(summary);
        }
    }

    private String captureSession(String clientId) {
        var capture = http.postForObject(
                "/api/events",
                Map.of(
                        "source", "manual",
                        "clientSessionId", clientId,
                        "eventType", "Observation",
                        "text", "Lineage reader fixture"),
                JsonNode.class);
        String session = capture.path("sessionId").asText();
        assertThat(session).isNotBlank();

        return session;
    }

    @Test
    void summaryAndTranscriptLookupsShareTheReadPool() throws Exception {
        String client = "catalog-transcript-owner";
        var capture = http.postForObject(
                "/api/events",
                Map.of(
                        "source",
                        "manual",
                        "clientSessionId",
                        client,
                        "eventType",
                        "UserPromptSubmit",
                        "role",
                        "user",
                        "text",
                        "Find this human turn"),
                JsonNode.class);
        String event = capture.path("eventId").asText();
        String session = capture.path("sessionId").asText();
        var catalog = app.getBean(RecordingCatalog.class);
        try (var heldWriter =
                app.getBean("sqliteWriter", HikariDataSource.class).getConnection()) {
            assertThat(catalog.findSession("manual", client)).isPresent();
            assertThat(catalog.sessionHeaders(List.of(session))).containsKey(session);
            assertThat(catalog.eventsForSession(session, 10, true)).hasSize(1);
            assertThat(catalog.conversationEventsForSession(session)).hasSize(1);
            assertThat(catalog.turnFollowup(event, 10)).isPresent();
            assertThat(catalog.transcriptPathsForSession(session)).isEmpty();
            assertThat(catalog.recentSessionsMissingSummary(100))
                    .anyMatch(row -> row.id().equals(session));
            assertThat(catalog.summarySource(session)).isEmpty();
        }
    }

    @Test
    void durableReplayCanOpenAndDeliverAnEventWhileTheWriterIsCheckedOut() throws Exception {
        var captured = http.postForEntity(
                "/api/events",
                Map.of(
                        "source",
                        "cli",
                        "clientSessionId",
                        "replay-reader-fixture",
                        "eventType",
                        "Observation",
                        "text",
                        "Read while the writer is busy"),
                String.class);
        assertThat(captured.getStatusCode()).isEqualTo(HttpStatus.OK);
        String generation = jdbc.queryForObject("SELECT generation FROM event_stream_state WHERE id=1", String.class);
        int port = app.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        var connection = (HttpURLConnection)
                URI.create("http://127.0.0.1:" + port + "/api/stream").toURL().openConnection();
        connection.setReadTimeout(5_000);
        connection.setRequestProperty("Last-Event-ID", "v2|" + generation + "|0|-");
        connection.setRequestProperty("Accept", "text/event-stream");
        try (var held = app.getBean("sqliteWriter", HikariDataSource.class).getConnection()) {
            assertThat(connection.getResponseCode()).isEqualTo(200);
            try (var lines =
                    new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                assertThat(lines.lines().limit(100).anyMatch("event:event.appended"::equals))
                        .isTrue();
            }
        } finally {
            connection.disconnect();
        }
    }

    @Test
    void nestedReadsUseTheWriterAndOuterReadTransactionsRejectWrites() {
        TransactionTemplate read = new TransactionTemplate(manager);
        read.setReadOnly(true);
        TransactionTemplate write = new TransactionTemplate(manager);
        assertThat(app.getBean("sqliteWriter", HikariDataSource.class).getMaximumPoolSize())
                .isOne();
        assertThat(app.getBean("sqliteReader", HikariDataSource.class).getMaximumPoolSize())
                .isEqualTo(4);
        assertThatThrownBy(() -> read.executeWithoutResult(status -> {
                    assertThat(jdbc.queryForObject("PRAGMA query_only", Integer.class))
                            .isOne();
                    assertThat(jdbc.queryForObject("PRAGMA cache_size", Integer.class))
                            .isEqualTo(-8192);
                    jdbc.update("DELETE FROM event_stream_state WHERE 0");
                }))
                .isInstanceOf(DataAccessException.class);
        write.executeWithoutResult(status -> {
            assertThat(jdbc.queryForObject("PRAGMA query_only", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("PRAGMA cache_size", Integer.class)).isEqualTo(-16384);
            jdbc.execute("CREATE TABLE rollback_marker (id INTEGER PRIMARY KEY)");
            jdbc.update("INSERT INTO rollback_marker VALUES (42)");
            read.executeWithoutResult(
                    inner -> assertThat(jdbc.queryForObject("SELECT id FROM rollback_marker", Integer.class))
                            .isEqualTo(42));
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM sqlite_master WHERE name='rollback_marker'", Integer.class))
                .isZero();
    }

    @Test
    void slowSessionQueryReturnsRetryableErrorAndTheSameReaderIsReusable() throws Exception {
        HikariDataSource pool = app.getBean("sqliteReader", HikariDataSource.class);
        List<Connection> held = new ArrayList<>();
        var event =
                Map.of("source", "cli", "clientSessionId", "deadline", "eventType", "Observation", "text", "fixture");
        assertThat(http.postForEntity("/api/events", event, String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        try {
            while (held.size() < pool.getMaximumPoolSize() - 1) {
                held.add(pool.getConnection());
            }
            // Replace only this disposable DB's session read with a deterministic, CPU-bound scan.
            jdbc.execute("ALTER TABLE agent_sessions RENAME TO deadline_sessions");
            try {
                jdbc.execute("""
                    CREATE VIEW agent_sessions AS
                    SELECT s.* FROM deadline_sessions s WHERE (
                        WITH RECURSIVE counts(n) AS (
                            VALUES(0) UNION ALL SELECT n + 1 FROM counts WHERE n < 50000000
                        ) SELECT max(n) FROM counts
                    ) IS NOT NULL
                    """);
                long started = System.nanoTime();
                var response = http.getForEntity("/api/sessions", String.class);
                Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
                assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("2");
                assertThat(response.getBody()).contains("sqlite_read_timeout");
                assertThat(elapsed).isBetween(Duration.ofMillis(1750), Duration.ofSeconds(6));
            } finally {
                jdbc.execute("DROP VIEW IF EXISTS agent_sessions");
                jdbc.execute("ALTER TABLE deadline_sessions RENAME TO agent_sessions");
            }
            // Bypass transaction setup: an uncleared native handler would interrupt this next
            // borrow after 4,096 VM instructions, even though it has no deadline of its own.
            try (var raw = pool.getConnection();
                    var statement = raw.createStatement();
                    var result = statement.executeQuery("""
                        WITH RECURSIVE counts(n) AS (
                            VALUES(0) UNION ALL SELECT n + 1 FROM counts WHERE n < 10000
                        ) SELECT max(n) FROM counts
                        """)) {
                assertThat(result.next()).isTrue();
                assertThat(result.getInt(1)).isEqualTo(10000);
            }
            assertThat(http.getForEntity("/api/sessions", String.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"/api/events?q=deadlineprobe", "/api/events/facets?q=deadlineprobe", "/api/diagnostics/storage"})
    void aSlowReadNeverDisablesAHealthyFullTextIndex(String endpoint) {
        var fts = app.getBean(EventFtsIndex.class);
        fts.ensureFtsSchema();
        var event = Map.of(
                "source", "cli", "clientSessionId", "fts-budget", "eventType", "Observation", "text", "deadlineprobe");
        assertThat(http.postForEntity("/api/events", event, String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(fts.ready()).isTrue();

        // Facets read events without joining sessions. Preserve their FTS rowid lookup
        // while making the matching event rows slow to read.
        String table = endpoint.endsWith("/storage") ? "search_index_state" : "agent_sessions";
        String columns = "s.*";
        if (endpoint.contains("/facets")) {
            table = "agent_events";
            columns = "s.rowid AS rowid, s.*";
        }
        jdbc.execute("ALTER TABLE " + table + " RENAME TO slow_fixture");
        try {
            jdbc.execute("CREATE VIEW " + table + " AS SELECT " + columns + " FROM slow_fixture s WHERE " + """
                (WITH RECURSIVE counts(n) AS (
                    VALUES(0) UNION ALL SELECT n + 1 FROM counts WHERE n < 50000000
                ) SELECT max(n) FROM counts) IS NOT NULL
                """);
            var response = http.getForEntity(endpoint, String.class);
            if (endpoint.contains("/facets")) {
                // Optional Stream counts degrade inside the envelope instead of failing the request.
                assertThat(response.getStatusCode()).as(endpoint).isEqualTo(HttpStatus.OK);
                assertThat(response.getBody()).contains("\"reason\":\"timeout\"");
            } else {
                assertThat(response.getStatusCode()).as(endpoint).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("2");
                assertThat(response.getBody()).contains("sqlite_read_timeout");
            }
            assertThat(fts.ready()).isTrue();
        } finally {
            jdbc.execute("DROP VIEW IF EXISTS " + table);
            jdbc.execute("ALTER TABLE slow_fixture RENAME TO " + table);
        }
        var recovered = http.getForEntity("/api/events/facets?q=deadlineprobe", EventFacetCounts.class);
        assertThat(recovered.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(recovered.getBody().reason()).isNull();
        assertThat(recovered.getBody().total()).isPositive();
    }

    @Test
    void frequentReadsCompleteWhileTheWriterIsBusy() throws Exception {
        String project = "/fixture/read-pool";
        var message = Map.of("repo", project, "key", "fixture-marker", "kind", "hazard", "message", "Synthetic notice");
        assertThat(http.postForEntity("/api/broadcasts", message, String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        String key = ProjectKey.of(project).encoded();
        try (Connection held =
                app.getBean("sqliteWriter", HikariDataSource.class).getConnection()) {
            for (String endpoint : List.of(
                    "/api/sessions",
                    "/api/projects",
                    "/api/diagnostics/continuity",
                    "/api/projects/" + key + "/graph",
                    "/api/recall?query=",
                    "/api/diagnostics/storage",
                    "/api/events/facets?q=is:all")) {
                assertThat(http.getForEntity(endpoint, String.class).getStatusCode())
                        .as(endpoint)
                        .isEqualTo(HttpStatus.OK);
            }
            var scoped = http.getForEntity("/api/recall?project=" + project, String.class);
            assertThat(scoped.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(scoped.getBody()).contains("fixture-marker");
        }
    }

    @Test
    void captureCanCommitWithEveryReadConnectionHeld() throws Exception {
        HikariDataSource pool = app.getBean("sqliteReader", HikariDataSource.class);
        List<Connection> held = new ArrayList<>();
        try {
            while (held.size() < pool.getMaximumPoolSize()) {
                held.add(pool.getConnection());
            }
            var result = http.postForEntity(
                    "/api/events",
                    Map.of(
                            "source",
                            "cli",
                            "clientSessionId",
                            "busy-readers",
                            "cwd",
                            "/fixture/read-pool",
                            "eventType",
                            "Observation",
                            "text",
                            "sample"),
                    String.class);
            assertThat(result.getStatusCode()).as(result.getBody()).isEqualTo(HttpStatus.OK);
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }
}
