package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.nathan.sbaagentic.query.SqlInstant;
import dev.nathan.sbaagentic.recording.EventProject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionOperations;

/** Fill keys from older writers and correct earlier backfills when the event supplies a path. */
final class EventProjectMigration {
    private static final int BATCH_SIZE = 512;
    private static final int REVISION = 2;
    private static final int MIN_ANALYZE_ROWS = 1024;

    private final JdbcTemplate jdbc;
    private final ObjectReader metadata;
    private final boolean postgres;
    private final String identity;

    EventProjectMigration(JdbcTemplate jdbc, ObjectMapper mapper, boolean postgres) {
        this.jdbc = jdbc;
        this.metadata = mapper.readerFor(Map.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.postgres = postgres;
        this.identity = postgres ? "id" : "rowid";
    }

    void initialize(TransactionOperations writes) {
        if (postgres) {
            ensureColumns();
        } else {
            // BEGIN IMMEDIATE serializes the column check with ALTER across local commands.
            writes.executeWithoutResult(status -> ensureColumns());
        }
        boolean repair = Boolean.FALSE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM event_project_migrations WHERE revision >= ?)", Boolean.class, REVISION));
        Object after = null;
        do {
            Object cursor = after;
            try {
                after = writes.execute(status -> fillBatch(cursor, repair));
            } catch (TransactionSystemException failure) {
                // SQLite may already have rolled back on SQLITE_FULL. Preserve the write error
                // when Spring reports that its own rollback found no active transaction.
                if (failure.getApplicationException() != null) {
                    failure.addSuppressed(failure.getApplicationException());
                }
                throw failure;
            }
        } while (after != null);
        if (repair) {
            jdbc.update("INSERT INTO event_project_migrations (revision) VALUES (?) ON CONFLICT DO NOTHING", REVISION);
        }

        if (postgres) {
            // A full path can exceed the maximum size of a PostgreSQL B-tree entry.
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_agent_events_project ON agent_events USING hash(project_key)");
        } else {
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_agent_events_project_session ON agent_events(project_key,"
                    + " session_id)");
            jdbc.execute(
                    "CREATE INDEX IF NOT EXISTS idx_agent_events_project_chronology_v1 ON agent_events(project_key, "
                            + SqlInstant.column("observed_at", false).indexColumns() + ")");
            analyzeProjectIndexes();
        }
    }

    // Without statistics SQLite estimates that a project has only a few rows. It then
    // scans thousands of events to hydrate ten IDs or find a handful of milestones.
    private void analyzeProjectIndexes() {
        // The append position includes tombstones. Use it as an inexpensive upper bound,
        // then confirm actual growth only when the planner's estimate looks stale.
        long highWater = jdbc.queryForObject("SELECT last_position FROM event_stream_state WHERE id=1", Long.class);
        if (highWater < MIN_ANALYZE_ROWS) {
            return;
        }
        boolean hasStats = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM sqlite_schema WHERE name='sqlite_stat1')", Boolean.class));
        long rows = -1;
        for (String name : List.of("idx_agent_events_project_session", "idx_agent_events_project_chronology_v1")) {
            // The first integer in stat is the number of rows at the last ANALYZE.
            long estimate = hasStats
                    ? jdbc.queryForObject(
                            "SELECT coalesce(max(CAST(stat AS INTEGER)), 0) FROM sqlite_stat1 WHERE tbl='agent_events'"
                                    + " AND idx=?",
                            Long.class,
                            name)
                    : 0;
            if (estimate > highWater / 4) {
                continue;
            }
            if (rows < 0) {
                rows = jdbc.queryForObject("SELECT count(*) FROM agent_events", Long.class);
            }
            if (rows >= MIN_ANALYZE_ROWS && estimate <= rows / 4) {
                jdbc.execute("ANALYZE " + name);
            }
        }
    }

    private void ensureColumns() {
        if (postgres) {
            // Even an ALTER ... IF NOT EXISTS takes ACCESS EXCLUSIVE, queuing reads behind a dump.
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT count(*) = 2 FROM pg_catalog.pg_attribute
                 WHERE attrelid = pg_catalog.to_regclass('agent_events') AND NOT attisdropped
                   AND attname IN ('recorded_project', 'project_key')
                """, Boolean.class))) {
                return;
            }
            jdbc.execute(
                    "ALTER TABLE agent_events ADD COLUMN IF NOT EXISTS recorded_project TEXT, ADD COLUMN IF NOT EXISTS"
                            + " project_key TEXT");

            return;
        }
        List<String> columns = jdbc.queryForList("SELECT name FROM pragma_table_info('agent_events')", String.class);
        for (String name : List.of("recorded_project", "project_key")) {
            if (!columns.contains(name)) {
                jdbc.execute("ALTER TABLE agent_events ADD COLUMN " + name + " TEXT");
            }
        }
    }

    private record Row(Object id, String oldKey, String recorded, EventProject project) {
        boolean needsUpdate() {
            if (oldKey == null || recorded == null) {
                return oldKey == null || project.recorded() != null;
            }

            // A bare name can acquire a matching folder once. Never move an assigned folder.
            return oldKey.equals(recorded.trim())
                    && recorded.equals(project.recorded())
                    && !oldKey.equals(project.key());
        }
    }

    private Object fillBatch(Object after, boolean repair) {
        String key = "e." + identity;
        String candidates = repair
                ? "(e.project_key IS NULL OR (e.metadata_json IS NOT NULL AND (e.recorded_project IS NULL"
                        + " OR e.recorded_project NOT LIKE '%/%')))"
                : "e.project_key IS NULL";
        String query = """
            SELECT %s, e.metadata_json, s.cwd, e.project_key, e.recorded_project FROM agent_events e
              LEFT JOIN agent_sessions s ON s.id = e.session_id
             WHERE %s %s
             ORDER BY %s LIMIT ?
            """.formatted(key, candidates, after == null ? "" : "AND " + key + " > ?", key);
        List<Row> rows = jdbc.query(
                connection -> {
                    var statement = connection.prepareStatement(query);
                    int index = 1;
                    if (after != null) {
                        statement.setObject(index++, after);
                    }
                    statement.setInt(index, BATCH_SIZE);
                    if (postgres) {
                        statement.setFetchSize(8);
                    }

                    return statement;
                },
                (rs, row) -> new Row(
                        rs.getObject(1),
                        rs.getString(4),
                        rs.getString(5),
                        historical(rs.getString(2), rs.getString(3))));
        if (rows.isEmpty()) {
            return null;
        }
        // Never recalculate a frozen fallback from the session's new location.
        var updates = new ArrayList<Object[]>();
        for (Row row : rows) {
            EventProject project = row.project();
            if (row.needsUpdate()) {
                updates.add(new Object[] {project.recorded(), project.key(), row.id(), row.oldKey()});
            }
        }
        if (!updates.isEmpty()) {
            jdbc.batchUpdate(
                    "UPDATE agent_events SET recorded_project = ?, project_key = ? WHERE " + identity
                            + " = ? AND (project_key IS NULL OR project_key = ?)",
                    updates);
        }

        return rows.getLast().id();
    }

    private EventProject historical(String json, String fallback) {
        if (json != null && !json.isBlank()) {
            try {
                return EventProject.from(metadata.readValue(json), null, fallback);
            } catch (JsonProcessingException ignored) {
                // Old metadata is evidence. An unreadable document supplies no path.
            }
        }

        return EventProject.of(null, null, fallback);
    }
}
