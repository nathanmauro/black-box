package dev.nathan.sbaagentic.recording.internal.application;

import dev.nathan.sbaagentic.query.EventQuery;
import dev.nathan.sbaagentic.recording.EventFacetCounts;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Short-lived snapshots of the Stream's whole-corpus facet counts. Counting every event takes about
 * three seconds on a 20 GB ledger, and captures land every few seconds, so a cache keyed on "no
 * new events" would never hit. A snapshot is served as-is while fresh, then served once more
 * while one background refresh recomputes it, and dropped once it is too old to show.
 *
 * <p>Only requests that match every row are cached: they are the default views every page load
 * asks for, and filtered counts are already index-backed. Degraded envelopes (busy, timeout,
 * backfill) are never stored, so a refresh failure falls back to the last good snapshot until it
 * expires.
 */
@Component
public class EventFacetSnapshots {

    static final Duration FRESH_FOR = Duration.ofSeconds(15);
    static final Duration SERVE_STALE_FOR = Duration.ofMinutes(2);

    private static final Logger log = LoggerFactory.getLogger(EventFacetSnapshots.class);

    private final Clock clock;
    private final Executor refresher;
    private final Map<Key, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final Map<Key, Boolean> refreshing = new ConcurrentHashMap<>();

    @Autowired
    public EventFacetSnapshots(Clock clock) {
        this(clock, Executors.newSingleThreadExecutor(EventFacetSnapshots::refreshThread));
    }

    EventFacetSnapshots(Clock clock, Executor refresher) {
        this.clock = clock;
        this.refresher = refresher;
    }

    /** True when a request with this query text may be answered from a snapshot. */
    public static boolean cacheable(String query) {

        return cacheable(EventQuery.parse(query));
    }

    /** Free text and filters narrow the rows; {@code is:all} only changes the meaningful default. */
    public static boolean cacheable(EventQuery query) {

        return query.matchesAllRows();
    }

    public EventFacetCounts counts(boolean meaningful, boolean humanOnly, Supplier<EventFacetCounts> compute) {
        Key key = new Key(meaningful, humanOnly);
        Snapshot snapshot = snapshots.get(key);
        Instant now = clock.instant();
        if (snapshot != null && snapshot.age(now).compareTo(FRESH_FOR) < 0) {

            return snapshot.counts();
        }
        if (snapshot != null && snapshot.age(now).compareTo(SERVE_STALE_FOR) < 0) {
            refreshInBackground(key, compute);

            return snapshot.counts();
        }

        return computeAndStore(key, compute);
    }

    private void refreshInBackground(Key key, Supplier<EventFacetCounts> compute) {
        if (refreshing.putIfAbsent(key, Boolean.TRUE) != null) {

            return;
        }
        try {
            refresher.execute(() -> {
                try {
                    computeAndStore(key, compute);
                } catch (RuntimeException ex) {
                    log.debug("Facet snapshot refresh failed; keeping the last good snapshot", ex);
                } finally {
                    refreshing.remove(key);
                }
            });
        } catch (RuntimeException ex) {
            refreshing.remove(key);
            throw ex;
        }
    }

    private EventFacetCounts computeAndStore(Key key, Supplier<EventFacetCounts> compute) {
        Instant startedAt = clock.instant();
        EventFacetCounts counts = Objects.requireNonNull(compute.get(), "facet counts");
        if (counts.reason() == null) {
            snapshots.put(key, new Snapshot(counts, startedAt));
        }

        return counts;
    }

    private static Thread refreshThread(Runnable task) {
        Thread thread = new Thread(task, "facet-snapshot-refresh");
        thread.setDaemon(true);

        return thread;
    }

    private record Key(boolean meaningful, boolean humanOnly) {}

    /** Ages from when its computation began, so a slow count never looks fresher than its data. */
    private record Snapshot(EventFacetCounts counts, Instant computedAt) {

        Duration age(Instant now) {

            return Duration.between(computedAt, now);
        }
    }
}
