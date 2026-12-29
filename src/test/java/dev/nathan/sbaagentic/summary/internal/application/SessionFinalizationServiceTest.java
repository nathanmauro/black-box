package dev.nathan.sbaagentic.summary.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.ExportRedactor;
import dev.nathan.sbaagentic.recording.IngestionRedactor;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import dev.nathan.sbaagentic.recording.SessionStopped;
import dev.nathan.sbaagentic.summary.SummaryBackfillResult;
import dev.nathan.sbaagentic.summary.SummaryOperations;
import dev.nathan.sbaagentic.summary.SummaryProperties;
import dev.nathan.sbaagentic.summary.internal.application.port.ExternalSummaryModel;
import dev.nathan.sbaagentic.summary.internal.application.port.LocalSummaryModel;
import dev.nathan.sbaagentic.summary.internal.domain.HandoffSummary;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Background summaries at shutdown: work that finishes inside a short grace is kept, and work that
 * does not is stopped in bounded time and named so `summarize-missing` can backfill it.
 */
class SessionFinalizationServiceTest {

    private final Logger log = (Logger) LoggerFactory.getLogger(SessionFinalizationService.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final List<String> summarized = new CopyOnWriteArrayList<>();
    private Level originalLevel;

    @BeforeEach
    void captureLogs() {
        originalLevel = log.getLevel();
        log.setLevel(Level.INFO);
        logs.start();
        log.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        log.detachAppender(logs);
        log.setLevel(originalLevel);
    }

    @Test
    void aFailedLocalStopPausesOtherStopsAndCountsDeferredBackfill() {
        var settings = new SummaryProperties();
        settings.setBackend("local");
        var local = mock(LocalSummaryModel.class);
        when(local.enabled()).thenReturn(true);
        when(local.summarize(anyString())).thenThrow(new IllegalStateException("unavailable"));
        var backend = new SummaryBackend(
                settings, local, mock(ExternalSummaryModel.class), Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        var store = catalog();
        when(store.recentSessionsMissingSummary(2)).thenReturn(List.of(session("first"), session("other")));
        var summaries = new SessionSummaryService(
                store, backend, mock(ApplicationEventPublisher.class), mock(ExportRedactor.class),
                mock(IngestionRedactor.class));
        var finalizer = new SessionFinalizationService(store, summaries);

        finalizer.summarizeAfterFinalEvent(stopped("first"));
        finalizer.summarizeAfterFinalEvent(stopped("other"));
        finalizer.shutdown();

        // The second event reached handoff selection instead of being dropped from a pending queue.
        verify(store).eventsForSession("other", HandoffSummary.EVENT_WINDOW);
        assertThat(warnings()).singleElement().asString().contains("sessionId=first");
        var result = summaries.summarizeMissing(2);
        assertThat(result.failed()).isEqualTo(2);
        assertThat(result.summarized()).isZero();
        verify(local).summarize(anyString());
    }

    @Test
    void shutdownLetsQueuedSummariesThatFinishInsideTheGraceComplete() {
        var service = new SessionFinalizationService(catalog(), summaries(sessionId -> {
            Thread.sleep(100);
            summarized.add(sessionId);
        }));
        service.summarizeAfterFinalEvent(stopped("quick-1"));
        service.summarizeAfterFinalEvent(stopped("quick-2"));

        service.shutdown();

        assertThat(summarized).containsExactly("quick-1", "quick-2");
        assertThat(warnings()).isEmpty();
    }

    @Test
    void shutdownStopsUnfinishedSummariesInBoundedTimeAndNamesThemForBackfill() throws Exception {
        var started = new CountDownLatch(1);
        var service = new SessionFinalizationService(catalog(), summaries(sessionId -> {
            started.countDown();
            new CountDownLatch(1).await(); // an external summarizer that outlives shutdown
            summarized.add(sessionId);
        }));
        service.summarizeAfterFinalEvent(stopped("running"));
        service.summarizeAfterFinalEvent(stopped("queued"));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        long begin = System.nanoTime();
        service.shutdown();
        Duration shutdown = Duration.ofNanos(System.nanoTime() - begin);

        assertThat(shutdown).isLessThan(SessionFinalizationService.SHUTDOWN_GRACE.plusSeconds(1));
        assertThat(summarized).isEmpty();
        assertThat(warnings()).singleElement().asString().contains("running", "queued", "summarize-missing");
    }

    @Test
    void shutdownNamesOnlyTheSummariesThatStayedUnfinished() throws Exception {
        var started = new CountDownLatch(1);
        var service = new SessionFinalizationService(catalog(), summaries(sessionId -> {
            if (!sessionId.equals("finishing")) {
                new CountDownLatch(1).await(); // never finishes, if it starts at all

                return;
            }
            started.countDown();
            // Like a local model request, it ignores the interrupt and finishes just after the
            // grace, while shutdown waits for interrupted summaries to stop.
            long finish = System.nanoTime()
                    + SessionFinalizationService.SHUTDOWN_GRACE.plusMillis(200).toNanos();
            while (System.nanoTime() < finish) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ignored) {
                    // keep going, as an uninterruptible request would
                }
            }
            summarized.add(sessionId);
        }));
        service.summarizeAfterFinalEvent(stopped("finishing"));
        service.summarizeAfterFinalEvent(stopped("queued"));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        service.shutdown();

        assertThat(summarized).containsExactly("finishing");
        assertThat(warnings())
                .singleElement()
                .asString()
                .contains("sessionIds=[queued]", "summarize-missing")
                .doesNotContain("finishing");
    }

    @Test
    void terminalEventsAfterShutdownAreReportedForBackfillInsteadOfFailingPublication() {
        var service = new SessionFinalizationService(catalog(), summaries(summarized::add));
        service.shutdown();

        service.summarizeAfterFinalEvent(stopped("late"));

        assertThat(summarized).isEmpty();
        assertThat(warnings()).singleElement().asString().contains("late", "summarize-missing");
    }

    private List<String> warnings() {

        return logs.list.stream()
                .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private static RecordingCatalog catalog() {
        RecordingCatalog catalog = mock(RecordingCatalog.class);
        when(catalog.findSessionById(anyString())).thenAnswer(call -> Optional.of(session(call.getArgument(0))));

        return catalog;
    }

    private static SessionStopped stopped(String sessionId) {
        var event = new AgentEvent(
                sessionId + "-stop",
                sessionId,
                "codex",
                sessionId,
                null,
                "Stop",
                "assistant",
                "done",
                null,
                null,
                null,
                Map.of(),
                Instant.parse("2026-10-15T12:00:00Z"),
                null);

        return new SessionStopped(session(sessionId), event);
    }

    private static AgentSession session(String sessionId) {

        return new AgentSession(
                sessionId,
                "codex",
                sessionId,
                "Fixture",
                "/fixture",
                null,
                Instant.parse("2026-10-15T12:00:00Z"),
                Instant.parse("2026-10-15T12:00:00Z"),
                1,
                null);
    }

    private interface Summarizer {
        void summarize(String sessionId) throws Exception;
    }

    private static SummaryOperations summaries(Summarizer summarizer) {

        return new SummaryOperations() {
            @Override
            public AgentSession summarize(String sessionId) {
                try {
                    summarizer.summarize(sessionId);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Fixture summary interrupted", ex);
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }

                return session(sessionId);
            }

            @Override
            public AgentSession summarizeFinished(String sessionId) {

                return summarize(sessionId);
            }

            @Override
            public AgentSession summarize(String source, String clientSessionId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public SummaryBackfillResult summarizeMissing(int limit) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
