package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.recording.internal.application.ToolOutputTrimCodec;
import dev.nathan.sbaagentic.recording.internal.application.port.ToolOutputTrimStore;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Trim records and the retention cursor. Trimming itself (cursor walk, row-unchanged guard) is
 * SQLite-only; the table exists on every backend so the load endpoint can answer everywhere.
 */
@Repository
@DependsOnDatabaseInitialization
public class ToolOutputTrimSqlStore implements ToolOutputTrimStore {

    /** Shared with the offline rebuild so both create the identical table. */
    public static final String TRIMS_DDL = """
        CREATE TABLE IF NOT EXISTS event_payload_trims (
            event_id TEXT PRIMARY KEY REFERENCES agent_events(id) ON DELETE CASCADE,
            trimmed_at TEXT NOT NULL,
            pointer_json TEXT,
            clips_json TEXT NOT NULL
        )
        """;

    static final String STATE_DDL = """
        CREATE TABLE IF NOT EXISTS tool_output_retention_state (
            id TEXT PRIMARY KEY,
            last_rowid BIGINT NOT NULL,
            updated_at TEXT NOT NULL
        )
        """;

    /** Event types are compared after the same normalization as {@code EventTypes}. */
    public static final String TOOL_COMPLETION_SQL =
            "lower(replace(replace(event_type, '_', ''), '-', ''))" + " IN ('posttooluse', 'posttoolusefailure')";

    public static final String INSERT_TRIM_SQL = """
        INSERT INTO event_payload_trims (event_id, trimmed_at, pointer_json, clips_json)
        VALUES (?, ?, ?, ?)
        """;

    private static final String STATE_ID = "tool_output";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate writes;
    private final boolean sqlite;

    public ToolOutputTrimSqlStore(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactions,
            @Value("${sba.storage.backend:sqlite}") String backend) {
        this.jdbc = jdbc;
        this.writes = new TransactionTemplate(transactions);
        this.sqlite = "sqlite".equals(backend);
    }

    @PostConstruct
    void install() {
        writes.executeWithoutResult(status -> {
            jdbc.execute(TRIMS_DDL);
            jdbc.execute(STATE_DDL);
        });
    }

    @Override
    public List<Candidate> candidatesAfter(long rowid, int limit) {
        requireSqlite();

        return jdbc.query(
                """
                SELECT e.rowid, e.id, e.source, e.event_type, e.observed_at,
                       e.text, e.tool_input_json, e.tool_output_json, e.metadata_json
                  FROM agent_events e
                 WHERE e.rowid > ?
                   AND %s
                   AND NOT EXISTS (SELECT 1 FROM event_payload_trims t WHERE t.event_id = e.id)
                 ORDER BY e.rowid
                 LIMIT ?
                """.formatted(TOOL_COMPLETION_SQL.replace("event_type", "e.event_type")),
                (rs, row) -> new Candidate(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5),
                        new ToolOutputTrim.Columns(rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9))),
                rowid,
                limit);
    }

    @Override
    public long cursor() {
        List<Long> rows = jdbc.queryForList(
                "SELECT last_rowid FROM tool_output_retention_state WHERE id = ?", Long.class, STATE_ID);

        return rows.isEmpty() ? 0 : rows.getFirst();
    }

    @Override
    public void saveCursor(long rowid) {
        jdbc.update("""
            INSERT INTO tool_output_retention_state (id, last_rowid, updated_at)
            VALUES (?, ?, strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
            ON CONFLICT (id) DO UPDATE SET last_rowid = excluded.last_rowid, updated_at = excluded.updated_at
            """, STATE_ID, rowid);
    }

    @Override
    public boolean apply(
            Candidate original, ToolOutputTrim.Columns trimmed, ToolOutputTrim.Record record, String trimmedAt) {
        requireSqlite();
        ToolOutputTrim.Columns before = original.columns();
        int updated = jdbc.update(
                """
                UPDATE agent_events
                   SET text = ?, tool_input_json = ?, tool_output_json = ?, metadata_json = ?
                 WHERE id = ?
                   AND text IS ? AND tool_input_json IS ? AND tool_output_json IS ? AND metadata_json IS ?
                   AND NOT EXISTS (SELECT 1 FROM event_payload_trims WHERE event_id = ?)
                """,
                trimmed.text(),
                trimmed.toolInputJson(),
                trimmed.toolOutputJson(),
                trimmed.metadataJson(),
                original.id(),
                before.text(),
                before.toolInputJson(),
                before.toolOutputJson(),
                before.metadataJson(),
                original.id());
        if (updated != 1) {
            return false;
        }
        jdbc.update(
                INSERT_TRIM_SQL,
                original.id(),
                trimmedAt,
                ToolOutputTrimCodec.pointerJson(record.pointer()),
                ToolOutputTrimCodec.clipsJson(record));

        return true;
    }

    @Override
    public Optional<Trimmed> trimmed(String eventId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
            SELECT e.text, e.tool_input_json, e.tool_output_json, e.metadata_json, t.pointer_json, t.clips_json
              FROM event_payload_trims t
              JOIN agent_events e ON e.id = t.event_id
             WHERE t.event_id = ?
            """, eventId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.getFirst();
        var columns = new ToolOutputTrim.Columns(
                (String) row.get("text"),
                (String) row.get("tool_input_json"),
                (String) row.get("tool_output_json"),
                (String) row.get("metadata_json"));
        var record = ToolOutputTrimCodec.record((String) row.get("pointer_json"), (String) row.get("clips_json"));

        return Optional.of(new Trimmed(eventId, columns, record));
    }

    @Override
    public boolean eventExists(String eventId) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM agent_events WHERE id = ?)", Boolean.class, eventId));
    }

    @Override
    public long eventsObservedSince(String instant) {
        Long count =
                jdbc.queryForObject("SELECT count(*) FROM agent_events WHERE observed_at >= ?", Long.class, instant);

        return count == null ? 0 : count;
    }

    @Override
    public long walBytes() {
        if (!sqlite) {
            return 0;
        }
        List<String> files = jdbc.query(
                "PRAGMA database_list", (rs, row) -> "main".equals(rs.getString(2)) ? rs.getString(3) : null);
        String main = files.stream()
                .filter(file -> file != null && !file.isBlank())
                .findFirst()
                .orElse(null);
        if (main == null) {
            return 0;
        }
        try {
            Path wal = Path.of(main + "-wal");

            return Files.exists(wal) ? Files.size(wal) : 0;
        } catch (IOException | RuntimeException unknown) {
            return 0;
        }
    }

    @Override
    public void checkpointPassive() {
        if (sqlite) {
            jdbc.query("PRAGMA wal_checkpoint(PASSIVE)", (rs, row) -> rs.getInt(1));
        }
    }

    private void requireSqlite() {
        if (!sqlite) {
            throw new IllegalStateException("Tool output trimming runs on SQLite only");
        }
    }
}
