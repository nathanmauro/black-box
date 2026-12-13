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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

class StreamFacetConcurrencyTest {
    @Test
    void overlappingCountsDoNotCompeteWithCaptureAndErrorsReleaseTheSlot() throws Exception {
        var query = new BlockedFirstQuery();
        var store = fixtureStore(query);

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
        var store = fixtureStore(query);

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
        assertThat(store.feed("", false, null, null, List.of(), 10, false).count())
                .isZero();
    }

    @Test
    void requestsWaitingForASlotHoldNoReadTransaction() throws Exception {
        var query = new BlockedFeeds();
        var transactions = new CountingTransactions();
        var store = new RecordingSqlStore(
                query, new ObjectMapper(), Clock.systemUTC(), null, "sqlite", new TransactionTemplate(transactions));

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> store.feed("", false, null, null, List.of(), 10, false));
            var second = pool.submit(() -> store.feed("", false, null, null, List.of(), 10, false));
            var count = pool.submit(() -> store.facetCounts("", false));
            try {
                assertThat(query.started.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(count.get(10, TimeUnit.SECONDS).total()).isZero();
                int readersAfterCount = transactions.begun.get();

                // Beginning a read-only transaction leases a pooled reader, so a request turned
                // away by a full slot must never have begun one.
                assertThatThrownBy(() -> store.feed("", false, null, null, List.of(), 10, false))
                        .isInstanceOf(QueryTimeoutException.class);
                assertThat(transactions.begun).hasValue(readersAfterCount);
                assertThat(transactions.readOnly).hasValue(readersAfterCount);
            } finally {
                query.resume.countDown();
            }
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }

        assertThat(transactions.begun).hasValue(3);
    }

    /** The fixture template has no DataSource, so the store's write transactions run inline. */
    private static RecordingSqlStore fixtureStore(JdbcTemplate reads) {
        return new RecordingSqlStore(
                reads,
                new ObjectMapper(),
                Clock.systemUTC(),
                null,
                "sqlite",
                TransactionOperations.withoutTransaction());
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

        /** Facet counts read rows through a callback; an empty corpus answers them at once. */
        @Override
        public void query(String sql, RowCallbackHandler consumer, Object... args) {}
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

    /** Stands in for the pool-backed manager: counts the transactions that would lease a reader. */
    private static final class CountingTransactions extends AbstractPlatformTransactionManager {
        final AtomicInteger begun = new AtomicInteger();
        final AtomicInteger readOnly = new AtomicInteger();

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            begun.incrementAndGet();
            if (definition.isReadOnly()) {
                readOnly.incrementAndGet();
            }
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {}

        @Override
        protected void doRollback(DefaultTransactionStatus status) {}
    }
}
