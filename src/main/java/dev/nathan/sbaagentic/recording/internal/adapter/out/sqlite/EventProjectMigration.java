package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.nathan.sbaagentic.query.SqlInstant;
import dev.nathan.sbaagentic.recording.EventProject;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionOperations;

/** Before serving reads, fill only rows written by versions without project keys. */
final class EventProjectMigration {
    private static final int BATCH_SIZE = 512;

    private final JdbcTemplate jdbc;
    private final ObjectReader metadata;
    private final boolean postgres;
    private final String identity;

    EventProjectMigration(JdbcTemplate jdbc, ObjectMapper mapper, boolean postgres) {
        this.jdbc = jdbc;
        this.metadata = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.postgres = postgres;
        this.identity = postgres ? "id" : "rowid";
    }

    void initialize(TransactionOperations writes) {
        ensureColumns();
        Object after = null;
        do {
            Object cursor = after;
            try {
                after = writes.execute(status -> fillBatch(cursor));
            } catch (TransactionSystemException failure) {
                // SQLite may already have rolled back on SQLITE_FULL. Preserve the write error
                // when Spring reports that its own rollback found no active transaction.
                if (failure.getApplicationException() != null) {
                    failure.addSuppressed(failure.getApplicationException());
                }
                throw failure;
            }
        } while (after != null);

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
        boolean hasStats = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM sqlite_schema WHERE name='sqlite_stat1')", Boolean.class));
        List<String> analyzed = hasStats
                ? jdbc.queryForList("SELECT idx FROM sqlite_stat1 WHERE tbl='agent_events'", String.class)
                : List.of();
        for (String name : List.of("idx_agent_events_project_session", "idx_agent_events_project_chronology_v1")) {
            if (!analyzed.contains(name)) {
                jdbc.execute("ANALYZE " + name);
            }
        }
    }

    private void ensureColumns() {
        if (postgres) {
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

    private Object fillBatch(Object after) {
        String key = "e." + identity;
        String query = """
            SELECT %s, e.metadata_json, s.cwd FROM agent_events e
              LEFT JOIN agent_sessions s ON s.id = e.session_id
             WHERE e.project_key IS NULL %s
             ORDER BY %s LIMIT ?
            """.formatted(key, after == null ? "" : "AND " + key + " > ?", key);
        List<Object[]> rows = jdbc.query(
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
                (rs, row) -> {
                    EventProject project = historical(rs.getString(2), rs.getString(3));

                    return new Object[] {project.recorded(), project.key(), rs.getObject(1)};
                });
        if (rows.isEmpty()) {
            return null;
        }
        jdbc.batchUpdate(
                "UPDATE agent_events SET recorded_project = ?, project_key = ? WHERE " + identity
                        + " = ? AND project_key IS NULL",
                rows);

        return rows.getLast()[2];
    }

    private EventProject historical(String json, String fallback) {
        if (json != null && !json.isBlank()) {
            try {
                JsonNode root = metadata.readTree(json);
                JsonNode hook = root.path("rawHook");
                String cwd = hook.path("cwd").textValue();
                if (cwd == null || cwd.isBlank()) {
                    cwd = hook.path("workspace").textValue();
                }

                return EventProject.of(root.path("repo").textValue(), cwd, fallback);
            } catch (JsonProcessingException ignored) {
                // Old metadata is evidence. An unreadable document supplies no path.
            }
        }

        return EventProject.of(null, null, fallback);
    }
}
