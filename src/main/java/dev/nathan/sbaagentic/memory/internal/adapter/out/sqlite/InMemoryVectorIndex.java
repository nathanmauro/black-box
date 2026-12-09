package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import jakarta.annotation.PostConstruct;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** One immutable event corpus for the active model. SQLite owns the revision across processes. */
@Repository
@DependsOnDatabaseInitialization
@ConditionalOnProperty(name = "sba.storage.backend", havingValue = "sqlite", matchIfMissing = true)
public class InMemoryVectorIndex {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;
    private volatile Snapshot current;

    public InMemoryVectorIndex(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.writes = new TransactionTemplate(transactionManager);
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
    }

    @PostConstruct
    void initialize() {
        writes.executeWithoutResult(status -> {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS event_vector_index_state (
                        id INTEGER PRIMARY KEY CHECK (id = 1), revision INTEGER NOT NULL
                    )
                    """);
            jdbc.update("INSERT OR IGNORE INTO event_vector_index_state (id, revision) VALUES (1, 0)");
            createTrigger("insert", "AFTER INSERT", "NEW.target_kind = 'event'");
            createTrigger("delete", "AFTER DELETE", "OLD.target_kind = 'event'");
            createTrigger("update", "AFTER UPDATE", "OLD.target_kind = 'event' OR NEW.target_kind = 'event'");
        });
    }

    private void createTrigger(String suffix, String event, String predicate) {
        jdbc.execute("""
                CREATE TRIGGER IF NOT EXISTS event_vector_revision_%s
                %s ON memory_embeddings WHEN %s BEGIN
                    UPDATE event_vector_index_state SET revision = revision + 1 WHERE id = 1;
                END
                """.formatted(suffix, event, predicate));
    }

    List<Entry> entries(String model, int dimensions) {
        // A caller can read its own uncommitted vector. Never share those rows with another caller.
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {

            return load(model, dimensions);
        }

        Snapshot cached = current;
        if (cached != null && cached.matches(model, dimensions, revision())) {

            return cached.entries();
        }

        // Acquire the connection before the monitor. Revision and rows must see the same WAL snapshot.
        return reads.execute(status -> {
            long visible = revision();
            synchronized (this) {
                Snapshot latest = current;
                if (latest != null && latest.matches(model, dimensions, visible)) {

                    return latest.entries();
                }
                Snapshot loaded = new Snapshot(model, dimensions, visible, load(model, dimensions));
                if (latest == null || visible >= latest.revision()) {
                    current = loaded;
                }

                return loaded.entries();
            }
        });
    }

    private long revision() {

        return jdbc.queryForObject("SELECT revision FROM event_vector_index_state WHERE id = 1", Long.class);
    }

    private List<Entry> load(String model, int dimensions) {

        return List.copyOf(jdbc.query(
                """
                SELECT target_id, vector
                  FROM memory_embeddings
                 WHERE target_kind = 'event' AND model = ? AND dimensions = ?
                """,
                (rs, index) -> new Entry(
                        MemoryVectorKeys.key("event", rs.getString("target_id")),
                        EmbeddingVector.fromBlob(model, rs.getBytes("vector"))),
                model,
                dimensions));
    }

    record Entry(String key, EmbeddingVector vector) {}

    private record Snapshot(String model, int dimensions, long revision, List<Entry> entries) {
        boolean matches(String queryModel, int queryDimensions, long visible) {

            return revision == visible && dimensions == queryDimensions && model.equals(queryModel);
        }
    }
}
