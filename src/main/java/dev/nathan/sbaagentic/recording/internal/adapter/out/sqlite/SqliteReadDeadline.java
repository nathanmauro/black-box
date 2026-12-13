package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.recording.SqliteReadInterrupt;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.function.Function;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.sqlite.ProgressHandler;
import org.sqlite.SQLiteConnection;

/**
 * Bounds one read with its own budget so a slow SQLite scan gives its pooled reader back.
 *
 * <p>SQLite keeps stepping a statement after the HTTP client has gone away, and sqlite-jdbc's
 * {@code setQueryTimeout} only sets {@code busy_timeout}, so neither stops a long scan. A progress
 * handler installed for the duration of the read interrupts it once the budget is spent; the
 * statement then fails with {@code SQLITE_INTERRUPT}, which {@link #interrupted} recognizes.
 *
 * <p>Inside a read-only transaction this replaces the two-second deadline that
 * {@link SqliteTransactionManager} armed (a connection holds one progress handler), so callers
 * issue every remaining statement of that transaction inside {@code read}.
 */
final class SqliteReadDeadline {
    // Roughly a millisecond of VM work between clock checks on this corpus.
    private static final int VM_STEPS_PER_CHECK = 10_000;

    private SqliteReadDeadline() {}

    /**
     * Runs {@code read} on one pooled connection with the deadline armed. The function receives a
     * template bound to that connection; any query it issues through another template escapes the
     * deadline.
     */
    static <T> T run(JdbcTemplate template, Duration budget, Function<JdbcTemplate, T> read) {
        if (template.getDataSource() == null) {

            return read.apply(template);
        }

        return template.execute((ConnectionCallback<T>) connection -> runOn(connection, budget, read));
    }

    /** True when {@code error} was caused by a deadline interrupt rather than a broken query. */
    static boolean interrupted(Throwable error) {

        return SqliteReadInterrupt.causedBy(error);
    }

    private static <T> T runOn(Connection connection, Duration budget, Function<JdbcTemplate, T> read)
            throws SQLException {
        JdbcTemplate bound = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        if (!connection.isWrapperFor(SQLiteConnection.class)) {

            return read.apply(bound);
        }

        SQLiteConnection sqlite = connection.unwrap(SQLiteConnection.class);
        Deadline deadline = new Deadline(System.nanoTime() + budget.toNanos());
        ProgressHandler.setHandler(sqlite, VM_STEPS_PER_CHECK, deadline);
        try {

            return read.apply(bound);
        } finally {
            // The connection goes back to the pool; a live handler would interrupt the next
            // borrower, and an interrupted write rolls back its whole transaction. Disarm first
            // so even a failed clear cannot fire again.
            deadline.armed = false;
            ProgressHandler.clearHandler(sqlite);
        }
    }

    private static final class Deadline extends ProgressHandler {
        private final long expiresAt;
        private volatile boolean armed = true;

        private Deadline(long expiresAt) {
            this.expiresAt = expiresAt;
        }

        @Override
        protected int progress() {

            return armed && System.nanoTime() - expiresAt > 0 ? 1 : 0;
        }
    }
}
