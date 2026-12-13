package dev.nathan.sbaagentic.project.internal.application;

import dev.nathan.sbaagentic.recording.SqliteReadInterrupt;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Storyline counts for the first timeline page. The exact count reads every project row: 0.09 s
 * warm, but 3.3 s cold for a 64,000-event project on a 20 GB ledger, past the 2 s read budget,
 * which used to fail the whole page with a 503. The page still counts inline and stays exact
 * whenever that finishes. When the read budget interrupts it, the page carries the last exact
 * count (at most {@link #SERVE_STALE_FOR} old) or null, and one background count retries; by
 * then the rows the interrupted count read are cached, so the retry usually finishes.
 */
@Component
public class TimelineCountSnapshots {

    static final Duration SERVE_STALE_FOR = Duration.ofMinutes(30);

    private static final Logger log = LoggerFactory.getLogger(TimelineCountSnapshots.class);

    private final Clock clock;
    private final Executor counter;
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final Map<String, Boolean> counting = new ConcurrentHashMap<>();

    @Autowired
    public TimelineCountSnapshots(Clock clock) {
        this(clock, Executors.newSingleThreadExecutor(TimelineCountSnapshots::countThread));
    }

    TimelineCountSnapshots(Clock clock, Executor counter) {
        this.clock = clock;
        this.counter = counter;
    }

    /**
     * The exact count when it finishes inside the read budget; otherwise the last exact count that
     * is recent enough, or null, while a background count retries.
     */
    public Long count(String canonicalKey, LongSupplier compute) {
        Instant startedAt = clock.instant();
        try {
            long count = compute.getAsLong();
            snapshots.put(canonicalKey, new Snapshot(count, startedAt));

            return count;
        } catch (RuntimeException ex) {
            if (!SqliteReadInterrupt.causedBy(ex)) {
                throw ex;
            }
        }
        countInBackground(canonicalKey, compute);
        Snapshot snapshot = snapshots.get(canonicalKey);
        if (snapshot != null && snapshot.age(startedAt).compareTo(SERVE_STALE_FOR) < 0) {
            return snapshot.count();
        }

        return null;
    }

    private void countInBackground(String canonicalKey, LongSupplier compute) {
        if (counting.putIfAbsent(canonicalKey, Boolean.TRUE) != null) {
            return;
        }
        try {
            counter.execute(() -> {
                try {
                    Instant startedAt = clock.instant();
                    long count = compute.getAsLong();
                    snapshots.put(canonicalKey, new Snapshot(count, startedAt));
                } catch (RuntimeException ex) {
                    log.debug("Timeline count for {} did not finish; a later page retries it", canonicalKey, ex);
                } finally {
                    counting.remove(canonicalKey);
                }
            });
        } catch (RuntimeException ex) {
            counting.remove(canonicalKey);
            throw ex;
        }
    }

    private static Thread countThread(Runnable task) {
        Thread thread = new Thread(task, "timeline-count");
        thread.setDaemon(true);

        return thread;
    }

    /** Ages from when its count began, so a slow count never looks fresher than its data. */
    private record Snapshot(long count, Instant countedAt) {

        Duration age(Instant now) {
            return Duration.between(countedAt, now);
        }
    }
}
