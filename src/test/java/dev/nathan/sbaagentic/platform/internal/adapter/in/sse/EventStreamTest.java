package dev.nathan.sbaagentic.platform.internal.adapter.in.sse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.platform.internal.adapter.out.sqlite.StreamReplayRepository;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorded;
import dev.nathan.sbaagentic.recording.EventRecorder;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.StreamPositionStore;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * End-to-end check that a newly ingested event is pushed to a live {@code /api/stream} subscriber as
 * an {@code event.appended} Server-Sent Event.
 */
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            // A temp file DB takes the production WAL + busy_timeout path; cache=shared
            // memory throws SQLITE_LOCKED on writer collisions, ignoring busy_timeout.
            "sba.local-ai.enabled=false",
            "sba.summary.backend=local",
            "sba.elasticsearch.enabled=false",
            "sba.memory.embedding.enabled=false",
            "server.shutdown=immediate"
        })
class EventStreamTest {

    @LocalServerPort
    int port;

    @Autowired
    EventRecorder ingestService;

    @Autowired
    EventBroadcaster broadcaster;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    TransactionOperations writes;

    @Autowired
    FailingListener failingListener;

    @Autowired
    ApplicationEventPublisher events;

    @TestConfiguration(proxyBeanMethods = false)
    static class FailingListener {
        private final JdbcTemplate jdbc;
        private final AtomicReference<String> committedId = new AtomicReference<>();

        FailingListener(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @EventListener
        @Order(25)
        public void failAfterReadingCommit(EventRecorded recorded) {
            if (!recorded.event().clientSessionId().equals("stream-session")) {

                return;
            }
            assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                    .isFalse();
            committedId.set(jdbc.queryForObject(
                    "SELECT id FROM agent_events WHERE id = ?",
                    String.class,
                    recorded.event().id()));
            throw new IllegalStateException("fixture listener failure before SSE");
        }

        @EventListener
        public void failUnrelatedEvent(UnrelatedEvent event) {
            throw new IllegalStateException("unrelated listener failure");
        }
    }

    record UnrelatedEvent() {}

    @Test
    void unrelatedListenerFailuresStillPropagate() {
        assertThatThrownBy(() -> events.publishEvent(new UnrelatedEvent()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("unrelated listener failure");
    }

    @Test
    void idleStreamReceivesHeartbeatBeforeProxyTimeoutWithoutNewEvents() throws Exception {
        var client = HttpClient.newHttpClient();
        var response = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/stream"))
                        .header("Accept", "text/event-stream")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        var reader = Executors.newSingleThreadExecutor(runnable -> {
            var thread = new Thread(runnable, "sse-idle-test-reader");
            thread.setDaemon(true);

            return thread;
        });
        var input = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
        try {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(input.readLine()).isEqualTo(":connected");
            assertThat(input.readLine()).isEmpty();
            // No ingestion or manual scheduler invocation: this is an actual idle HTTP socket.
            var nextLine = reader.submit(input::readLine);
            String next = nextLine.get(20, TimeUnit.SECONDS);
            while (!":heartbeat".equals(next)) {
                next = reader.submit(input::readLine).get(20, TimeUnit.SECONDS);
            }
            assertThat(next).isEqualTo(":heartbeat");
            assertThat(input.readLine()).isEmpty();
        } finally {
            // Close the underlying response first: BufferedReader.close waits on a blocked read lock.
            response.body().close();
            reader.shutdownNow();
            client.shutdownNow();
        }
    }

    @Test
    void committedEventIsPushedDespiteAnEarlierListenerFailure() {
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        ExecutorService reader = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sse-test-reader");
            thread.setDaemon(true); // must not keep the surefire fork JVM alive on a blocking read

            return thread;
        });
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/stream"))
                .header("Accept", "text/event-stream")
                .GET()
                .build();

        Future<?> pump = reader.submit(() -> {
            try {
                HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (BufferedReader in =
                        new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        lines.add(line);
                    }
                }
            } catch (Exception ignored) {
                // connection closed by the test teardown
            }
        });

        try {
            // The subscriber must be registered before we ingest — SSE does not replay missed frames.
            await().atMost(Duration.ofSeconds(5)).until(() -> broadcaster.subscriberCount() >= 1);

            var result = ingestService.ingest(new EventIngestRequest(
                    "codex",
                    "stream-session",
                    "turn-1",
                    "Decision",
                    "assistant",
                    "This decision is pushed over SSE.",
                    "/tmp/project",
                    null,
                    null,
                    null,
                    Map.of("title", "sse push"),
                    Instant.parse("2026-06-16T12:00:00Z")));
            assertThat(failingListener.committedId.get()).isEqualTo(result.eventId());

            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(String.join("\n", lines))
                            .contains("event.appended")
                            .contains("\"id\":")
                            .contains("\"source\":\"codex\"")
                            .contains("\"cwd\":\"/tmp/project\"")
                            .contains("\"role\":\"assistant\"")
                            .contains("\"textPreview\":\"This decision is pushed over SSE.\""));
        } finally {
            pump.cancel(true);
            reader.shutdownNow();
            client.shutdownNow(); // release the kept-alive SSE connection and HttpClient threads
        }
    }

    @Test
    void broadcastSetIsPushedToSubscriberAfterCommit() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        var response = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/stream"))
                        .header("Accept", "text/event-stream")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (BufferedReader in = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            await().atMost(Duration.ofSeconds(5)).until(() -> broadcaster.subscriberCount() >= 1);

            String body = """
                {"source":"claude","repo":"/tmp/project","key":"stream-lock",\
                "kind":"hazard","message":"Release build running."}\
                """;
            var put = client.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/broadcasts"))
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString(body))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(put.statusCode()).isEqualTo(200);

            assertThat(readUntil(in, "\"key\":\"stream-lock\""))
                    .contains("event:broadcast.changed")
                    .contains("\"change\":\"set\"")
                    .contains("\"kind\":\"hazard\"");
        } finally {
            response.body().close();
            client.shutdownNow();
        }
    }

    @Test
    void streamReplaysSinceOldestFirstWithSseCursorIds() throws Exception {
        insertReplayFixture("replay-session", "replay-event-1", "2026-09-21T12:00:00Z", "first");
        insertReplayFixture("replay-session", "replay-event-2", "2026-09-21T12:00:01Z", "second");

        HttpClient client = HttpClient.newHttpClient();
        var response = client.send(
                HttpRequest.newBuilder(
                                URI.create("http://localhost:" + port + "/api/stream?since=2026-09-21T11:59:59Z"))
                        .header("Accept", "text/event-stream")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (BufferedReader in = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String replay = readUntil(in, "\"id\":\"replay-event-2\"");
            assertThat(replay)
                    .contains("id:v2|")
                    .contains("replay-event-1")
                    .contains("replay-event-2")
                    .contains("\"textPreview\":\"first\"")
                    .contains("\"textPreview\":\"second\"");
            assertThat(replay.indexOf("replay-event-1")).isLessThan(replay.indexOf("replay-event-2"));
        } finally {
            response.body().close();
            client.shutdownNow();
        }
    }

    @Test
    void lastEventIdReplaysAfterCursorExclusively() throws Exception {
        insertReplayFixture("cursor-session", "cursor-event-1", "2026-09-21T12:10:00Z", "first");
        insertReplayFixture("cursor-session", "cursor-event-2", "2026-09-21T12:10:01Z", "second");

        HttpClient client = HttpClient.newHttpClient();
        var response = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/stream"))
                        .header("Accept", "text/event-stream")
                        .header("Last-Event-ID", cursorFor("cursor-event-1"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (BufferedReader in = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String replay = readUntil(in, "\"id\":\"cursor-event-2\"");
            assertThat(replay).doesNotContain("cursor-event-1");
            assertThat(replay).contains("cursor-event-2");
        } finally {
            response.body().close();
            client.shutdownNow();
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(20)
    void disconnectBeforeFirstEventResumesLateAndTiedCapturesFromCheckpoint() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var first = client.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/stream"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            String checkpoint;
            try (var input = new BufferedReader(new InputStreamReader(first.body(), StandardCharsets.UTF_8))) {
                String opening = readUntil(input, "event:stream.checkpoint");
                checkpoint = opening.lines()
                        .filter(line -> line.startsWith("id:"))
                        .findFirst()
                        .orElseThrow()
                        .substring(3);
            }
            String session = "disconnect-" + java.util.UUID.randomUUID();
            var request = new EventIngestRequest(
                    "codex",
                    session,
                    null,
                    "Observation",
                    "assistant",
                    "late replay fixture",
                    "/fixture",
                    null,
                    null,
                    null,
                    Map.of(),
                    Instant.parse("2000-01-01T00:00:00Z"));
            var a = ingestService.ingest(request);
            var b = ingestService.ingest(request);
            var second = client.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/stream"))
                            .header("Last-Event-ID", checkpoint)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (var input = new BufferedReader(new InputStreamReader(second.body(), StandardCharsets.UTF_8))) {
                String replay = readUntil(input, "\"id\":\"" + b.eventId() + "\"");
                assertThat(replay).contains(a.eventId(), b.eventId());
                assertThat(replay.indexOf(a.eventId())).isLessThan(replay.indexOf(b.eventId()));
            }
            var invalid = client.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/stream"))
                            .header("Last-Event-ID", "2000-01-01T00:00:00Z|legacy")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(invalid.statusCode()).isEqualTo(200);
            assertThat(invalid.body()).contains("event:replay.reset", "id:v2|");
        }
    }

    private void insertReplayFixture(String sessionId, String eventId, String observedAt, String text) {
        jdbcTemplate.update("""
            INSERT INTO agent_sessions (
                id, source, client_session_id, title, title_rank, cwd, started_at, last_seen_at, event_count
            )
            VALUES (?, 'codex', ?, 'Replay', 5, '/tmp/replay',
                    '2026-09-21T12:00:00Z', ?, 1)
            ON CONFLICT (source, client_session_id) DO UPDATE SET last_seen_at = excluded.last_seen_at
            """, sessionId, sessionId + "-client", observedAt);
        jdbcTemplate.update("""
            INSERT INTO agent_events (
                id, session_id, source, client_session_id, event_type, role, text, observed_at
            )
            VALUES (?, ?, 'codex', ?, 'Decision', 'assistant', ?, ?)
            """, eventId, sessionId, sessionId + "-client", text, observedAt);
        StreamPositionStore.initialize(jdbcTemplate, writes);
    }

    private String cursorFor(String id) {
        var repository = new StreamReplayRepository(jdbcTemplate, "sqlite");

        return repository.page(repository.start(null, Instant.EPOCH).cursor(), null, 2000).entries().stream()
                .filter(entry -> entry.event() != null && entry.event().id().equals(id))
                .findFirst()
                .orElseThrow()
                .cursor();
    }

    private static String readUntil(BufferedReader in, String marker) throws Exception {
        StringBuilder out = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null) {
            out.append(line).append('\n');
            if (line.contains(marker))

                return out.toString();
        }
        throw new AssertionError("Missing SSE marker: " + marker);
    }
}
