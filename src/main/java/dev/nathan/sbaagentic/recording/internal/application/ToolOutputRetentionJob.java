package dev.nathan.sbaagentic.recording.internal.application;

import dev.nathan.sbaagentic.recording.internal.application.port.ToolOutputTrimStore;
import dev.nathan.sbaagentic.recording.internal.application.port.ToolOutputTrimStore.Candidate;
import dev.nathan.sbaagentic.recording.internal.application.port.ToolTranscriptReader;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputPointer;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrimmer;
import dev.nathan.sbaagentic.recording.internal.domain.TranscriptEvidence;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Trims tool events older than the minimum age, going forward, while the recorder runs. Reads
 * happen on the reader pool and transcripts are read outside any transaction; writes go in short
 * IMMEDIATE transactions bounded by time and row count, each followed by an equal pause so
 * captures keep the writer.
 */
@Component
@EnableConfigurationProperties(ToolOutputRetentionSettings.class)
public class ToolOutputRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(ToolOutputRetentionJob.class);

    /** Why a run stopped. */
    public enum Stop {
        DISABLED,
        BUSY,
        CAUGHT_UP,
        REACHED_MIN_AGE,
        ROW_LIMIT,
        WAL_PRESSURE
    }

    public record RunReport(
            int examined, int trimmed, int changedMeanwhile, int unverified, long savedChars, Stop stop) {}

    private final ToolOutputTrimStore store;
    private final ToolTranscriptReader transcripts;
    private final ToolOutputRetentionSettings settings;
    private final Clock clock;
    private final boolean sqlite;
    private final TransactionTemplate reads;
    private final TransactionTemplate writes;
    private volatile Instant lastRun = Instant.EPOCH;
    private final AtomicBoolean running = new AtomicBoolean();
    // A run can last minutes of transcript reads; on Spring's single shared scheduler thread it
    // would stall the 15 s stream heartbeats, so runs execute on their own daemon thread.
    private final ExecutorService runner = Executors.newSingleThreadExecutor(ToolOutputRetentionJob::runnerThread);

    public ToolOutputRetentionJob(
            ToolOutputTrimStore store,
            ToolTranscriptReader transcripts,
            ToolOutputRetentionSettings settings,
            PlatformTransactionManager transactions,
            Clock clock,
            @Value("${sba.storage.backend:sqlite}") String backend) {
        this.store = store;
        this.transcripts = transcripts;
        this.settings = settings;
        this.clock = clock;
        this.sqlite = "sqlite".equals(backend);
        this.reads = new TransactionTemplate(transactions);
        this.reads.setReadOnly(true);
        this.writes = new TransactionTemplate(transactions);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 120_000)
    public void tick() {
        if (!settings.enabled() || !sqlite) {
            return;
        }
        Instant now = clock.instant();
        if (Duration.between(lastRun, now).compareTo(settings.interval()) < 0) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        lastRun = now;
        try {
            runner.execute(this::runInBackground);
        } catch (RuntimeException rejected) {
            running.set(false);
            throw rejected;
        }
    }

    private void runInBackground() {
        try {
            RunReport report = runOnce();
            if (report.trimmed() > 0) {
                log.info(
                        "Tool output retention trimmed {} rows ({} chars), stopped: {}",
                        report.trimmed(),
                        report.savedChars(),
                        report.stop());
            }
        } catch (RuntimeException failure) {
            log.warn("Tool output retention run failed; it retries next interval: {}", failure.getMessage());
        } finally {
            running.set(false);
        }
    }

    @PreDestroy
    void stop() {
        runner.shutdownNow();
    }

    private static Thread runnerThread(Runnable task) {
        Thread thread = new Thread(task, "tool-output-retention");
        thread.setDaemon(true);

        return thread;
    }

    /** One bounded pass from the stored cursor. */
    public synchronized RunReport runOnce() {
        if (!settings.enabled() || !sqlite) {
            return new RunReport(0, 0, 0, 0, 0, Stop.DISABLED);
        }
        Instant now = clock.instant();
        Long recent = reads.execute(
                status -> store.eventsObservedSince(now.minusSeconds(60).toString()));
        if (recent != null && recent > settings.quietEventsPerMinute()) {
            return new RunReport(0, 0, 0, 0, 0, Stop.BUSY);
        }
        if (store.walBytes() > settings.maxWalBytes()) {
            return new RunReport(0, 0, 0, 0, 0, Stop.WAL_PRESSURE);
        }
        Instant cutoff = now.minus(settings.minAge());
        Tally tally = new Tally();
        long cursor = reads.execute(status -> store.cursor());
        while (tally.examined < settings.maxRowsPerRun()) {
            long after = cursor;
            List<Candidate> candidates = reads.execute(status -> store.candidatesAfter(after, settings.batchRows()));
            if (candidates == null || candidates.isEmpty()) {
                return tally.report(Stop.CAUGHT_UP);
            }
            List<Candidate> ready = new ArrayList<>();
            for (Candidate candidate : candidates) {
                if (!olderThan(candidate.observedAt(), cutoff)) {
                    break;
                }
                ready.add(candidate);
            }
            Stop stop = process(ready, tally);
            if (!ready.isEmpty()) {
                cursor = ready.getLast().rowid();
            }
            if (stop != null) {
                return tally.report(stop);
            }
            if (ready.size() < candidates.size()) {
                return tally.report(Stop.REACHED_MIN_AGE);
            }
        }

        return tally.report(Stop.ROW_LIMIT);
    }

    private Stop process(List<Candidate> ready, Tally tally) {
        if (ready.isEmpty()) {
            return null;
        }
        List<ToolOutputPointer> pointers = new ArrayList<>();
        Set<ToolOutputPointer> wanted = new LinkedHashSet<>();
        for (Candidate candidate : ready) {
            ToolOutputPointer pointer = ToolOutputPointer.from(
                            candidate.source(), candidate.columns().metadataJson())
                    .orElse(null);
            pointers.add(pointer);
            if (pointer != null) {
                wanted.add(pointer);
            }
        }
        Map<ToolOutputPointer, TranscriptEvidence> evidence = transcripts.read(wanted);

        List<Planned> planned = new ArrayList<>();
        for (int index = 0; index < ready.size(); index++) {
            Candidate candidate = ready.get(index);
            ToolOutputPointer pointer = pointers.get(index);
            var outcome = ToolOutputTrimmer.trim(
                    candidate.eventType(),
                    candidate.columns(),
                    pointer,
                    pointer == null ? null : evidence.get(pointer));
            planned.add(new Planned(candidate, outcome));
        }

        int next = 0;
        int batches = 0;
        while (next < planned.size()) {
            long started = System.nanoTime();
            int from = next;
            next = writes.execute(status -> writeBatch(planned, from, started, tally));
            long held = System.nanoTime() - started;
            sleep(held);
            batches++;
            if (batches % settings.checkpointEveryBatches() == 0) {
                store.checkpointPassive();
            }
            if (store.walBytes() > settings.maxWalBytes()) {
                return Stop.WAL_PRESSURE;
            }
        }

        return null;
    }

    private int writeBatch(List<Planned> planned, int from, long started, Tally tally) {
        long budget = settings.batchLockHold().toNanos();
        int index = from;
        String trimmedAt = clock.instant().toString();
        while (index < planned.size()
                && index - from < settings.batchRows()
                && (index == from || System.nanoTime() - started < budget)) {
            Planned row = planned.get(index);
            tally.examined++;
            switch (row.outcome().verdict()) {
                case TRIMMED -> {
                    boolean applied = store.apply(
                            row.candidate(),
                            row.outcome().trimmed(),
                            row.outcome().record(),
                            trimmedAt);
                    if (applied) {
                        tally.trimmed++;
                        tally.savedChars += row.outcome().savedChars();
                    } else {
                        tally.changedMeanwhile++;
                    }
                }
                case UNVERIFIED -> tally.unverified++;
                default -> {}
            }
            index++;
        }
        store.saveCursor(planned.get(index - 1).candidate().rowid());

        return index;
    }

    private static boolean olderThan(String observedAt, Instant cutoff) {
        try {
            return Instant.parse(observedAt).isBefore(cutoff);
        } catch (DateTimeParseException | NullPointerException unreadable) {
            return false;
        }
    }

    private static void sleep(long nanos) {
        try {
            TimeUnit.NANOSECONDS.sleep(nanos);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private record Planned(Candidate candidate, ToolOutputTrimmer.Outcome outcome) {}

    private static final class Tally {
        int examined;
        int trimmed;
        int changedMeanwhile;
        int unverified;
        long savedChars;

        RunReport report(Stop stop) {
            return new RunReport(examined, trimmed, changedMeanwhile, unverified, savedChars, stop);
        }
    }
}
