package dev.nathan.sbaagentic.recording;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.EventFtsIndex;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class EventFtsUpdateProjectionTest {
    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private EventFtsIndex index;

    @BeforeEach
    void open() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("projection.db")));
        jdbc.execute("""
            CREATE TABLE agent_events (id TEXT PRIMARY KEY, text TEXT, tool_name TEXT, tool_input_json TEXT,
                                      tool_output_json TEXT, metadata_json TEXT, human_text TEXT)
            """);
        index = new EventFtsIndex(jdbc, Clock.systemUTC());
        index.ensureFtsSchema();
        jdbc.update("INSERT INTO agent_events(id,text) VALUES('event','oldtoken')");
    }

    @Test
    void derivedHumanTextUpdatesNeverWriteSearchPostings() {
        int writes = jdbc.execute((ConnectionCallback<Integer>) connection -> {
            int before = changes(connection);
            try (var stmt = connection.createStatement()) {
                stmt.executeUpdate("UPDATE agent_events SET human_text = 'classification' WHERE id = 'event'");
            }

            return changes(connection) - before;
        });
        assertThat(writes).as("only the canonical event row changes").isEqualTo(1);
        assertThat(matches("oldtoken")).containsExactly(1L);
        assertThat(matches("classification")).isEmpty();
    }

    @Test
    void everyIndexedColumnAndEachSqliteRowidAliasUpdatesSearchBindings() {
        int i = 0;
        for (String column : List.of("text", "tool_name", "tool_input_json", "tool_output_json", "metadata_json")) {
            String token = "indexedtoken" + (++i);
            jdbc.update("UPDATE agent_events SET " + column + "=? WHERE id='event'", token);
            assertThat(matches(token)).containsExactly(1L);
            jdbc.update("UPDATE agent_events SET " + column + "=NULL WHERE id='event'");
            assertThat(matches(token)).isEmpty();
        }
        jdbc.update("UPDATE agent_events SET text='movabletoken' WHERE id='event'");
        long target = 10L;
        for (String alias : List.of("rowid", "_rowid_", "oid")) {
            jdbc.update("UPDATE agent_events SET " + alias + "=? WHERE id='event'", ++target);
            assertThat(matches("movabletoken")).containsExactly(target);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM event_fts", Integer.class))
                    .isEqualTo(1);
        }
    }

    @Test
    void upgradingTheUnqualifiedTriggerPreservesDocumentsAcrossRepeatedStarts() {
        jdbc.execute("DROP TRIGGER IF EXISTS agent_events_fts_au_v2");
        jdbc.execute("""
            CREATE TRIGGER IF NOT EXISTS agent_events_fts_au AFTER UPDATE ON agent_events BEGIN
              SELECT RAISE(ABORT, 'old trigger is still installed');
            END
            """);
        index.ensureFtsSchema();
        index.ensureFtsSchema();
        assertThat(index.available()).isTrue();
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM sqlite_master WHERE type='trigger' AND name='agent_events_fts_au'",
                        Integer.class))
                .isZero();
        jdbc.update("UPDATE agent_events SET human_text='derived' WHERE id='event'");
        assertThat(matches("oldtoken")).containsExactly(1L);
        jdbc.update("UPDATE agent_events SET text='newtoken' WHERE id='event'");
        assertThat(matches("newtoken")).containsExactly(1L);
        assertThat(matches("oldtoken")).isEmpty();
    }

    @Test
    void aFailedRebuildResetLeavesThePreviouslyCommittedIndexAndCheckpointTogether() {
        jdbc.execute("""
            CREATE TRIGGER fail_reset BEFORE UPDATE OF target_rowid ON search_index_state BEGIN
              SELECT RAISE(ABORT, 'fixture interrupted reset');
            END
            """);
        assertThatThrownBy(index::rebuild).hasMessageContaining("fixture interrupted reset");
        assertThat(matches("oldtoken")).containsExactly(1L);
        assertThat(jdbc.queryForObject("SELECT complete FROM search_index_state", Integer.class))
                .isOne();

        jdbc.execute("DROP TRIGGER fail_reset");
        index.runBackfill();
        assertThat(index.ready()).isTrue();
        assertThat(matches("oldtoken")).containsExactly(1L);
    }

    @Test
    void historicalBackfillBoundsEachTransactionEvenAcrossRowidGaps() {
        jdbc.execute("""
                WITH RECURSIVE fixture(n) AS (VALUES(1) UNION ALL SELECT n + 1 FROM fixture WHERE n < 1030)
                INSERT INTO agent_events(rowid,id,text)
                SELECT n * 8 + 100, 'history-' || n, 'searchablefixture' FROM fixture
                """);
        jdbc.execute("CREATE TABLE fixture_batch_sizes(rows_in_batch INTEGER NOT NULL)");
        jdbc.execute("""
                CREATE TRIGGER fixture_checkpoint AFTER UPDATE OF last_rowid ON search_index_state
                WHEN new.last_rowid > old.last_rowid BEGIN
                  INSERT INTO fixture_batch_sizes
                  SELECT count(*) FROM agent_events WHERE rowid > old.last_rowid AND rowid <= new.last_rowid;
                END
                """);

        index.rebuild();

        List<Integer> batches = jdbc.queryForList("SELECT rows_in_batch FROM fixture_batch_sizes", Integer.class);
        assertThat(batches)
                .hasSizeGreaterThan(1)
                .allSatisfy(rows -> assertThat(rows).isBetween(1, 512));
        assertThat(batches.stream().mapToInt(Integer::intValue).sum()).isEqualTo(1031);
        assertThat(matches("searchablefixture")).hasSize(1030);
        assertThat(index.ready()).isTrue();
    }

    @Test
    void closingTheOwningContextBetweenBatchesLeavesTheCommittedCheckpointForRestart() {
        jdbc.execute("""
                WITH RECURSIVE fixture(n) AS (VALUES(1) UNION ALL SELECT n + 1 FROM fixture WHERE n < 1100)
                INSERT INTO agent_events(id,text) SELECT 'old-' || n, 'resumablefixture' FROM fixture
                """);
        try (var context = new AnnotationConfigApplicationContext()) {
            AtomicBoolean watch = new AtomicBoolean();
            var writes = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource())) {
                @Override
                public <T> T execute(TransactionCallback<T> action) {
                    T result = super.execute(action);
                    if (watch.get()
                            && jdbc.queryForObject("SELECT last_rowid FROM search_index_state", Integer.class) > 0) {
                        context.close();
                    }

                    return result;
                }
            };
            context.registerBean(
                    EventFtsIndex.class, () -> new EventFtsIndex(jdbc, Clock.systemUTC(), "sqlite", writes));
            context.refresh();
            EventFtsIndex running = context.getBean(EventFtsIndex.class);
            try (var child = new AnnotationConfigApplicationContext()) {
                child.setParent(context);
                child.refresh();
            }
            watch.set(true);
            running.rebuild();
            assertThat(context.isActive()).isFalse();
            assertThat(running.ready()).isFalse();
            running.runBackfill();
            running.rebuild();
            assertThat(jdbc.queryForObject("SELECT last_rowid FROM search_index_state", Integer.class))
                    .isEqualTo(512);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM event_fts", Integer.class))
                    .isEqualTo(512);
        }
        var restarted = new EventFtsIndex(jdbc, Clock.systemUTC());
        restarted.ensureFtsSchema();
        restarted.runBackfill();
        assertThat(restarted.ready()).isTrue();
        assertThat(matches("resumablefixture")).hasSize(1100);
    }

    @Test
    void shutdownWhileAcquiringTheWriterSkipsThePendingBatch() {
        try (var context = new AnnotationConfigApplicationContext()) {
            AtomicBoolean closeOnAcquire = new AtomicBoolean();
            var writes = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource())) {
                @Override
                public <T> T execute(TransactionCallback<T> action) {
                    return super.execute(status -> {
                        if (closeOnAcquire.compareAndSet(true, false)) {
                            context.close();
                        }

                        return action.doInTransaction(status);
                    });
                }
            };
            context.registerBean(
                    EventFtsIndex.class, () -> new EventFtsIndex(jdbc, Clock.systemUTC(), "sqlite", writes));
            context.refresh();
            var running = context.getBean(EventFtsIndex.class);
            jdbc.execute("INSERT INTO event_fts(event_fts) VALUES('delete-all')");
            jdbc.update("UPDATE search_index_state SET last_rowid=0, target_rowid=1, complete=0");
            closeOnAcquire.set(true);

            running.runBackfill();

            assertThat(context.isActive()).isFalse();
            assertThat(jdbc.queryForObject("SELECT last_rowid FROM search_index_state", Integer.class))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM event_fts", Integer.class))
                    .isZero();
        }
    }

    @Test
    void aFailedBatchCheckpointRollsBackItsPostingsAndCanResume() {
        jdbc.update("INSERT INTO agent_events(id,text) VALUES('two','secondtoken')");
        jdbc.execute("INSERT INTO event_fts(event_fts) VALUES('delete-all')");
        jdbc.update("UPDATE search_index_state SET last_rowid=0, target_rowid=2, complete=0");
        jdbc.execute("""
            CREATE TRIGGER fail_progress BEFORE UPDATE OF last_rowid ON search_index_state BEGIN
              SELECT RAISE(ABORT, 'fixture interrupted checkpoint');
            END
            """);

        assertThatThrownBy(index::runBackfill).hasMessageContaining("fixture interrupted checkpoint");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_fts", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT last_rowid FROM search_index_state", Long.class))
                .isZero();

        jdbc.execute("DROP TRIGGER fail_progress");
        index.runBackfill();
        assertThat(matches("oldtoken")).containsExactly(1L);
        assertThat(matches("secondtoken")).containsExactly(2L);
        assertThat(index.ready()).isTrue();
    }

    @Test
    void resumingReplacesStalePostingsForAnAlreadyIndexedRowid() {
        jdbc.execute("INSERT INTO event_fts(event_fts) VALUES('delete-all')");
        jdbc.update("INSERT INTO event_fts(rowid,text) VALUES (1,'staletoken')");
        jdbc.update("UPDATE search_index_state SET last_rowid=0, target_rowid=1, complete=0");
        index.runBackfill();
        assertThat(matches("oldtoken")).containsExactly(1L);
        assertThat(matches("staletoken")).isEmpty();
    }

    @Test
    void readinessWaitsForAnEnclosingTransactionToCommit() {
        jdbc.execute("INSERT INTO event_fts(event_fts) VALUES('delete-all')");
        jdbc.update("UPDATE search_index_state SET last_rowid=0, target_rowid=1, complete=0");
        var outer = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        outer.executeWithoutResult(status -> {
            index.runBackfill();
            assertThat(matches("oldtoken")).containsExactly(1L);
            assertThat(index.ready()).isFalse();
            status.setRollbackOnly();
        });
        assertThat(index.ready()).isFalse();
        assertThat(matches("oldtoken")).isEmpty();
        index.runBackfill();
        assertThat(index.ready()).isTrue();
        assertThat(matches("oldtoken")).containsExactly(1L);
    }

    private List<Long> matches(String term) {
        return jdbc.queryForList("SELECT rowid FROM event_fts WHERE event_fts MATCH ?", Long.class, term);
    }

    private static int changes(Connection connection) throws SQLException {
        try (var stmt = connection.createStatement();
                var result = stmt.executeQuery("SELECT total_changes()")) {
            result.next();

            return result.getInt(1);
        }
    }
}
