package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.EventFacetCounts;
import java.time.Clock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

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
