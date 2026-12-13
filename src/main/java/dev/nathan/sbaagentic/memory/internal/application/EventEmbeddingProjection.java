package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.memory.MemoryEmbeddingProperties;
import dev.nathan.sbaagentic.memory.internal.application.EmbeddingIndexer.IndexOutcome;
import dev.nathan.sbaagentic.memory.internal.application.port.EmbeddingProjectionLog;
import dev.nathan.sbaagentic.memory.internal.application.port.EmbeddingProjectionLog.Retry;
import dev.nathan.sbaagentic.memory.internal.application.port.EmbeddingProjectionLog.Window;
import dev.nathan.sbaagentic.recording.EventRecorded;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/** The capture callback only signals one worker. The durable stream decides what it may send. */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class EventEmbeddingProjection implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(EventEmbeddingProjection.class);
    private static final int PAGE_SIZE = 64;
    private static final int RETRIES_PER_PAGE = 4;
    private static final Duration COOLDOWN = Duration.ofSeconds(30);

    private final EmbeddingProjectionLog progress;
    private final RecordingCatalog catalog;
    private final EmbeddingIndexer indexer;
    private final MemoryEmbeddingProperties properties;
    private final Clock clock;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("event-embedding-projection").factory());
    private final AtomicBoolean queued = new AtomicBoolean();
    private volatile boolean running;
    private volatile long blockedUntilMillis;

    public EventEmbeddingProjection(
            EmbeddingProjectionLog progress,
            RecordingCatalog catalog,
            EmbeddingIndexer indexer,
            MemoryEmbeddingProperties properties,
            Clock clock) {
        this.progress = progress;
        this.catalog = catalog;
        this.indexer = indexer;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public void afterSingletonsInstantiated() {
        // Initialize before the HTTP server accepts traffic and after the durable stream exists.
        blockedUntilMillis = progress.configure(properties.isEnabled());
        if (properties.isEnabled()) {
            running = true;
            worker.scheduleWithFixedDelay(this::wake, 0, 5, TimeUnit.SECONDS);
        }
    }

    @EventListener
    @Order(30)
    public void eventCommitted(EventRecorded recorded) {
        if (running
                && recorded != null
                && recorded.event() != null
                && EmbeddingIndexer.embeddableType(recorded.event().eventType())) {
            wake();
        }
    }

    private void wake() {
        if (!running || clock.millis() < blockedUntilMillis || !queued.compareAndSet(false, true)) {
            return;
        }

        try {
            worker.execute(() -> {
                // Keep at most one additional signal while this page is running. No event payload is queued.
                queued.set(false);
                if (!running || clock.millis() < blockedUntilMillis) {
                    return;
                }

                try {
                    if (drain()) {
                        wake();
                    }
                } catch (RuntimeException ex) {
                    blockedUntilMillis = clock.millis() + COOLDOWN.toMillis();
                    log.warn(
                            "Event embedding progress unavailable; retrying after cooldown ({})",
                            ex.getClass().getSimpleName());
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            queued.set(false);
            if (running) {
                throw ex;
            }
        }
    }

    boolean drain() {
        var retries = progress.due(clock.instant(), RETRIES_PER_PAGE);
        for (Retry retry : retries) {
            IndexOutcome outcome = index(retry.eventId());
            switch (outcome) {
                case EMBEDDED, SKIPPED -> progress.complete(retry);
                case DEFERRED -> {
                    progress.postpone(retry, clock.instant().plus(COOLDOWN), false);
                    pauseProvider();

                    return false;
                }
                case FAILED -> {
                    progress.postpone(retry, clock.instant().plus(COOLDOWN.multipliedBy(1L << retry.attempts())), true);
                    if (retry.attempts() + 1 == EmbeddingProjectionLog.MAX_ATTEMPTS) {
                        log.warn("Event embedding retained for manual repair at commit position {}", retry.position());
                    }
                }
            }
        }

        var page = progress.nextPage(PAGE_SIZE);
        Window window = page.window();
        if (window == null) {
            return retries.size() == RETRIES_PER_PAGE;
        }
        if (page.entries().isEmpty()) {
            throw new IllegalStateException("Missing durable event positions");
        }

        long examined = window.after();
        for (var entry : page.entries()) {
            if (Thread.currentThread().isInterrupted()) {
                return false;
            }

            if (entry.position() != examined + 1) {
                throw new IllegalStateException("Gap in durable event positions");
            }
            if (EmbeddingIndexer.embeddableType(entry.eventType())) {
                IndexOutcome outcome = index(entry.eventId());
                if (outcome == IndexOutcome.DEFERRED) {
                    if (examined > window.after()) {
                        progress.advance(window, examined, null, null);
                    }
                    pauseProvider();

                    return false;
                }
                if (outcome == IndexOutcome.FAILED) {
                    // Persist the unresolved job and advance the scan in one short transaction.
                    progress.advance(
                            window,
                            entry.position(),
                            entry.eventId(),
                            clock.instant().plus(COOLDOWN));
                    window = new Window(window.generation(), window.start(), entry.position());
                }
            }
            examined = entry.position();
        }
        if (examined > window.after()) {
            progress.advance(window, examined, null, null);
        }

        return true;
    }

    private IndexOutcome index(String id) {
        // A deleted canonical payload stays deleted. Durable positions themselves are immutable.
        try {
            return catalog.findEventById(id).map(indexer::indexEvent).orElse(IndexOutcome.SKIPPED);
        } catch (RuntimeException ex) {
            log.warn(
                    "Event embedding could not load canonical source ({})",
                    ex.getClass().getSimpleName());

            return IndexOutcome.FAILED;
        }
    }

    private void pauseProvider() {
        blockedUntilMillis = clock.millis() + COOLDOWN.toMillis();
        progress.delayProviderUntil(blockedUntilMillis);
    }

    @PreDestroy
    public void close() {
        running = false;
        worker.shutdownNow();
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
