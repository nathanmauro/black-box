package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** One inventory for snapshot verification, cutover preflight, copy and final comparison. */
final class RebuildTables {
    private static final Set<String> COPIED = Set.of(
            "agent_sessions", "branch_handoffs", "broadcast_local_ref_proofs", "decision_replacements",
            "event_capture_receipts", "event_judgments", "event_stream_positions", "event_stream_state",
            "human_turn_state", "memory_embedding_retries", "memory_embedding_windows", "memory_embeddings",
            "project_alias_state", "project_aliases", "project_broadcasts", "session_links", "session_meld_inputs",
            "session_melds", "tool_output_retention_state");

    private static final Set<String> REBUILT = Set.of(
            "agent_events", "event_payload_trims", "search_index_state", "event_vector_index_state",
            TrimmedRebuildCutover.DIRTY_TABLE, TrimmedRebuildCutover.STATE_TABLE);
    private static final Set<String> FTS = Set.of(
            "event_fts_data", "event_fts_idx", "event_fts_docsize", "event_fts_config");
    private static final Set<String> VECTOR = Set.of(
            "memory_vec_info", "memory_vec_chunks", "memory_vec_rowids", "memory_vec_vector_chunks00");

    private RebuildTables() {}

    static List<String> copied(Connection db, String schema) throws SQLException {
        String master = schema + ".sqlite_schema";
        boolean fts = SqliteFiles.tableExists(db, schema, "event_fts");
        boolean vector = SqliteFiles.tableExists(db, schema, "memory_vec");
        List<String> copied = new ArrayList<>();
        // The offline process cannot ask an unloaded virtual table for its columns.
        try (var statement = db.createStatement();
                var rows = statement.executeQuery(
                        "SELECT name, sql, rootpage FROM " + master + " WHERE type = 'table' ORDER BY name")) {
            while (rows.next()) {
                String name = rows.getString(1);
                if (rows.getInt(3) == 0) {
                    String sql = rows.getString(2).replaceAll("\\s+", " ").strip();
                    if (name.equals("event_fts") && sql.matches("(?i)CREATE VIRTUAL TABLE event_fts USING fts5\\(.*\\)")) {
                        continue;
                    }
                    if (name.equals("memory_vec") && sql.matches(
                            "(?i)CREATE VIRTUAL TABLE memory_vec USING vec0\\(key TEXT PRIMARY KEY, embedding float\\[[0-9]+]\\)")) {
                        continue;
                    }
                } else if (COPIED.contains(name)) {
                    copied.add(name);
                    continue;
                } else if (REBUILT.contains(name) || (fts && FTS.contains(name)) || (vector && VECTOR.contains(name))
                        || name.equals("sqlite_sequence") || name.matches("sqlite_stat[1-4]")) {
                    continue;
                }
                throw new IllegalStateException("Unknown rebuild table " + name + ". Refusing to swap.");
            }
        }
        // Only vec0 uses AUTOINCREMENT in the recorder schema. Never discard other counters.
        if (SqliteFiles.tableExists(db, schema, "sqlite_sequence")
                && SqliteFiles.longValue(db, "SELECT count(*) FROM " + schema
                        + ".sqlite_sequence WHERE name NOT IN ('memory_vec_rowids','memory_vec_chunks') OR name IS NULL")
                        != 0) {
            throw new IllegalStateException("Unknown counter in sqlite_sequence. Refusing to swap.");
        }

        return copied;
    }

    static void removeVectorIndexFromScratchCopy(Connection working) throws SQLException {
        if (!SqliteFiles.tableExists(working, "main", "memory_vec")) {
            return;
        }
        // DROP on a virtual table requires its module. Only on the disposable clone,
        // remove its checked, page-less declaration and let SQLite free each backing
        // table normally. VACUUM INTO and verification then produce the actual rebuild.
        SqliteFiles.execute(working, "PRAGMA writable_schema = ON");
        try {
            SqliteFiles.execute(working, """
                    DELETE FROM sqlite_schema WHERE type = 'table' AND name = 'memory_vec' AND rootpage = 0
                    """);
        } finally {
            SqliteFiles.execute(working, "PRAGMA writable_schema = RESET");
        }
        for (String table : VECTOR) {
            SqliteFiles.execute(working, "DROP TABLE IF EXISTS " + table);
        }
    }
}
