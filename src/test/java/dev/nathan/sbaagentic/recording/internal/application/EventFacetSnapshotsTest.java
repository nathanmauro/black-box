package dev.nathan.sbaagentic.recording.internal.application;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.recording.EventFacetCounts;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class EventFacetSnapshotsTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-13T21:00:00Z"));
    private final List<Runnable> queued = new ArrayList<>();
    private final EventFacetSnapshots snapshots = new EventFacetSnapshots(clock, queued::add);
    private final AtomicInteger computations = new AtomicInteger();

    @Test
    void freshSnapshotAnswersWithoutCounting() {
        EventFacetCounts first = snapshots.counts(true, false, counter());
        clock.advance(EventFacetSnapshots.FRESH_FOR.minusSeconds(1));

        EventFacetCounts second = snapshots.counts(true, false, counter());

        assertThat(second).isSameAs(first);
        assertThat(computations).hasValue(1);
        assertThat(queued).isEmpty();
    }

    @Test
    void staleSnapshotAnswersAtOnceAndRefreshesOnceInTheBackground() {
        EventFacetCounts first = snapshots.counts(true, false, counter());
        clock.advance(EventFacetSnapshots.FRESH_FOR.plusSeconds(1));

        EventFacetCounts stale = snapshots.counts(true, false, counter());
        snapshots.counts(true, false, counter());

        assertThat(stale).isSameAs(first);
        assertThat(queued).hasSize(1);
        queued.get(0).run();
        assertThat(computations).hasValue(2);
        assertThat(snapshots.counts(true, false, counter()).total()).isEqualTo(2L);
    }

    @Test
    void expiredSnapshotIsRecountedOnTheRequest() {
        snapshots.counts(true, false, counter());
        clock.advance(EventFacetSnapshots.SERVE_STALE_FOR.plusSeconds(1));

        EventFacetCounts recounted = snapshots.counts(true, false, counter());

        assertThat(recounted.total()).isEqualTo(2L);
        assertThat(queued).isEmpty();
    }

    @Test
    void degradedCountsAreNeverStored() {
        snapshots.counts(true, false, () -> EventFacetCounts.skipped("busy"));

        EventFacetCounts next = snapshots.counts(true, false, counter());

        assertThat(next.total()).isEqualTo(1L);
    }

    @Test
    void viewsAreCachedSeparately() {
        snapshots.counts(true, false, counter());

        EventFacetCounts everything = snapshots.counts(false, false, counter());

        assertThat(everything.total()).isEqualTo(2L);
    }

    @Test
    void onlyQueryFreeRequestsAreCacheable() {
        assertThat(EventFacetSnapshots.cacheable((String) null)).isTrue();
        assertThat(EventFacetSnapshots.cacheable("  ")).isTrue();
        assertThat(EventFacetSnapshots.cacheable("is:all")).isTrue();
        assertThat(EventFacetSnapshots.cacheable("source:claude")).isFalse();
        assertThat(EventFacetSnapshots.cacheable("is:all needle")).isFalse();
    }

    private Supplier<EventFacetCounts> counter() {

        return () -> new EventFacetCounts((long) computations.incrementAndGet(), null, null);
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {

            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {

            return this;
        }

        @Override
        public Instant instant() {

            return now;
        }
    }
}
