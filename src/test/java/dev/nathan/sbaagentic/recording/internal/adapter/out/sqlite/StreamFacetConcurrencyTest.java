package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.EventFacetCounts;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;

class StreamFacetConcurrencyTest {
    @Test
    void overlappingCountsDoNotCompeteWithCaptureAndErrorsReleaseTheSlot() throws Exception {
        var query = new BlockedFirstQuery();
        var store = new RecordingSqlStore(query, new ObjectMapper(), Clock.systemUTC(), null);

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> store.facetCounts("is:all", false));
            try {
                assertThat(query.started.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(store.facetCounts("", true)).isEqualTo(EventFacetCounts.skipped("busy"));
            } finally {
                query.resume.countDown();
            }
            assertThatThrownBy(() -> first.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
        }

        assertThat(store.facetCounts("is:all", false).total()).isZero();
    }

    @Test
    void aThirdConcurrentFeedFailsFastSoCaptureKeepsAConnection() throws Exception {
        var query = new BlockedFeeds();
        var store = new RecordingSqlStore(query, new ObjectMapper(), Clock.systemUTC(), null);

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> store.feed("", false, null, null, List.of(), 10, false));
            var second = pool.submit(() -> store.feed("", false, null, null, List.of(), 10, false));
            try {
                assertThat(query.started.await(10, TimeUnit.SECONDS)).isTrue();

                long started = System.nanoTime();
                assertThatThrownBy(() -> store.feed("", false, null, null, List.of(), 10, false))
                        .isInstanceOf(QueryTimeoutException.class);
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
            } finally {
                query.resume.countDown();
            }
            assertThat(first.get(10, TimeUnit.SECONDS).count()).isZero();
            assertThat(second.get(10, TimeUnit.SECONDS).count()).isZero();
        }

        // Both slots came back.
        assertThat(store.feed("", false, null, null, List.of(), 10, false).count()).isZero();
    }

    private static final class BlockedFeeds extends JdbcTemplate {
        final CountDownLatch started = new CountDownLatch(2);
        final CountDownLatch resume = new CountDownLatch(1);

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            if (resume.getCount() == 0) {

                return List.of();
            }

            started.countDown();
            try {
                assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }

            return List.of();
        }
    }

    private static final class BlockedFirstQuery extends JdbcTemplate {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);

        @Override
        public void query(String sql, RowCallbackHandler consumer, Object... args) {
            if (started.getCount() == 0) {

                return;
            }

            started.countDown();
            try {
                assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }

            throw new IllegalStateException("fixture query failure");
        }
    }
}
