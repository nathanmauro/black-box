package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.nathan.sbaagentic.recording.EventFacetCounts;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionOperations;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

class SqliteReadDeadlineTest {
    // A scan that runs for minutes unless something interrupts it.
    private static final String ENDLESS_SCAN = """
        WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 5000000000)
        SELECT count(*) FROM n
        """;

    @TempDir
    Path dir;

    @Test
    void deadlineInterruptsALongScanAndTheConnectionComesBackClean() {
        // One pooled connection, so the follow-up statements reuse the interrupted one.
        try (HikariDataSource pool = pool(1)) {
            JdbcTemplate jdbc = new JdbcTemplate(pool);
            jdbc.execute("CREATE TABLE notes (body TEXT)");

            long started = System.nanoTime();
            assertThatThrownBy(() -> SqliteReadDeadline.run(
                            jdbc, Duration.ofMillis(200), reads -> reads.queryForObject(ENDLESS_SCAN, Long.class)))
                    .isInstanceOf(DataAccessException.class)
                    .satisfies(error ->
                            assertThat(SqliteReadDeadline.interrupted(error)).isTrue());
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));

            // A handler left on the pooled connection would interrupt this capture-shaped write.
            jdbc.update("INSERT INTO notes (body) VALUES (?)", "after the deadline");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM notes", Long.class))
                    .isOne();
        }
    }

    @Test
    void writesKeepFlowingWhileADeadlinedScanHoldsTheOtherConnection() throws Exception {
        try (HikariDataSource pool = pool(2)) {
            JdbcTemplate jdbc = new JdbcTemplate(pool);
            jdbc.execute("CREATE TABLE notes (body TEXT)");

            CompletableFuture<Void> scan = CompletableFuture.runAsync(() -> {
                try {
                    SqliteReadDeadline.run(
                            jdbc, Duration.ofSeconds(2), reads -> reads.queryForObject(ENDLESS_SCAN, Long.class));
                } catch (DataAccessException expected) {
                    assertThat(SqliteReadDeadline.interrupted(expected)).isTrue();
                }
            });

            long slowest = 0;
            for (int i = 0; i < 20; i++) {
                long started = System.nanoTime();
                jdbc.update("INSERT INTO notes (body) VALUES (?)", "capture " + i);
                slowest = Math.max(slowest, System.nanoTime() - started);
            }
            scan.get(10, TimeUnit.SECONDS);

            assertThat(Duration.ofNanos(slowest)).isLessThan(Duration.ofSeconds(1));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM notes", Long.class))
                    .isEqualTo(20);
        }
    }

    @Test
    void interruptedCountsReportTimeoutAndInterruptedFeedsFailAsQueryTimeouts() {
        var store = fixtureStore(new InterruptedQueries());

        assertThat(store.facetCounts("is:all", false)).isEqualTo(EventFacetCounts.skipped("timeout"));
        assertThatThrownBy(() -> store.feed("", false, null, null, List.of(), 50, false))
                .isInstanceOf(QueryTimeoutException.class);
        // The slot is released, so the next request also reaches SQLite instead of reporting busy.
        assertThat(store.facetCounts("is:all", false).reason()).isEqualTo("timeout");
    }

    @Test
    void ordinaryFailuresAreNotMistakenForDeadlines() {
        var error = new UncategorizedSQLException(
                "count", "SELECT 1", new SQLiteException("no such table", SQLiteErrorCode.SQLITE_ERROR));

        assertThat(SqliteReadDeadline.interrupted(error)).isFalse();
    }

    private HikariDataSource pool(int size) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite:" + dir.resolve("deadline.db"));
        config.setMaximumPoolSize(size);
        config.addDataSourceProperty("busy_timeout", "5000");
        config.setConnectionInitSql("PRAGMA journal_mode=WAL");

        return new HikariDataSource(config);
    }

    /** Every statement fails the way a progress-handler interrupt does. */
    /** The fixture template has no DataSource, so the store's write transactions run inline. */
    private static RecordingSqlStore fixtureStore(JdbcTemplate reads) {

        return new RecordingSqlStore(
                reads, new ObjectMapper(), Clock.systemUTC(), null, "sqlite", TransactionOperations.withoutTransaction());
    }

    private static final class InterruptedQueries extends JdbcTemplate {
        @Override
        public void query(String sql, RowCallbackHandler handler, Object... args) {
            throw interrupt(sql);
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            throw interrupt(sql);
        }

        private static UncategorizedSQLException interrupt(String sql) {
            SQLException cause = new SQLiteException("interrupted", SQLiteErrorCode.SQLITE_INTERRUPT);

            return new UncategorizedSQLException("stream read", sql, cause);
        }
    }
}
