package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Read the actual schema, including tables installed by optional or delayed jobs. */
record RebuildTables(Set<Definition> schema, List<String> copied, String sequences) {
    record Definition(String type, String name, String sql) {
        boolean trigger() {
            return type.equals("trigger");
        }
    }

    private static final Set<String> REBUILT = Set.of(
            "search_index_state", "event_vector_index_state",
            TrimmedRebuildCutover.DIRTY_TABLE, TrimmedRebuildCutover.STATE_TABLE);
    private static final Set<String> FTS = Set.of(
            "event_fts_data", "event_fts_idx", "event_fts_docsize", "event_fts_config");
    private static final Set<String> VECTOR = Set.of(
            "memory_vec_info", "memory_vec_chunks", "memory_vec_rowids", "memory_vec_vector_chunks00");
    private static final Set<String> EVENT_TRIGGERS = Set.of(
            "agent_events_fts_ai", "agent_events_fts_ad", "agent_events_fts_au", "agent_events_fts_au_v2",
            "rebuild_dirty_ad", "rebuild_dirty_au");

    static RebuildTables read(Connection db, String source) throws SQLException {
        Set<Definition> schema = new LinkedHashSet<>();
        List<String> copied = new ArrayList<>();
        var virtual = virtualTables(db, source);
        boolean fts = virtual.contains("event_fts");
        boolean vector = virtual.contains("memory_vec");
        String sequences = "SELECT name, seq FROM " + source + ".sqlite_sequence";
        if (!SqliteFiles.tableExists(db, source, "sqlite_sequence")) {
            sequences = "SELECT NULL AS name, NULL AS seq WHERE 0";
        } else if (vector) {
            sequences += " WHERE name IS NULL OR name NOT IN ('memory_vec_rowids','memory_vec_chunks')";
        }
        // An unloaded module cannot describe its columns. Inspect declarations before reading data.
        String query = "SELECT type, name, tbl_name, sql FROM " + source
                + ".sqlite_schema WHERE sql IS NOT NULL ORDER BY rowid";
        try (var statement = db.createStatement();
                var rows = statement.executeQuery(query)) {
            while (rows.next()) {
                String type = rows.getString(1);
                String name = rows.getString(2);
                String table = rows.getString(3);
                String sql = rows.getString(4);
                if (type.equals("table") && virtual.contains(name)) {
                    String ddl = sql.replaceAll("\\s+", " ").strip();
                    if (ddl.equalsIgnoreCase("CREATE VIRTUAL TABLE event_fts "
                            + "USING fts5(text, tool_name, extra, content='', contentless_delete=1)")
                            || ddl.matches("(?i)CREATE VIRTUAL TABLE memory_vec USING vec0"
                                    + "\\(key TEXT PRIMARY KEY, embedding float\\[[0-9]+]\\)")) {
                        continue;
                    }
                    throw new IllegalStateException(
                            "Unsupported virtual table " + name + ". Refusing to swap.");
                }
                if (type.equals("table") && (REBUILT.contains(table) || (fts && FTS.contains(table))
                        || (vector && VECTOR.contains(table)) || table.equals("sqlite_sequence")
                        || table.matches("sqlite_stat[1-4]"))) {
                    continue;
                }
                if (type.equals("trigger") && (table.equals("agent_events") && EVENT_TRIGGERS.contains(name)
                        || table.equals("memory_embeddings") && name.matches("event_vector_revision_(insert|delete|update)"))) {
                    continue;
                }
                schema.add(new Definition(type, name, sql));
                if (type.equals("table") && !name.equals("agent_events") && !name.equals("event_payload_trims")) {
                    if (name.equalsIgnoreCase("event_fts")) {
                        throw new IllegalStateException(
                                "Cannot rebuild full text over table " + name + ". Refusing to swap.");
                    }
                    copied.add(name);
                }
            }
        }

        return new RebuildTables(schema, copied, sequences);
    }

    private static List<String> virtualTables(Connection db, String source) throws SQLException {
        return SqliteFiles.strings(db, "SELECT name FROM " + source
                + ".sqlite_schema WHERE type = 'table' AND rootpage = 0");
    }

    static RebuildTables preflight(Connection db, String source) throws SQLException {
        var tables = read(db, source);
        for (String table : tables.copied) {
            // EXCEPT ignores multiplicity. In SQLite even a declared primary key can contain NULL.
            List<String> keys = SqliteFiles.strings(db,
                    "SELECT name FROM pragma_table_info(?, ?) WHERE pk > 0", table, source);
            String from = " FROM " + source + "." + SqliteFiles.quote(table);
            if (!keys.isEmpty()) {
                from += " WHERE " + keys.stream().map(k -> SqliteFiles.quote(k) + " IS NULL")
                        .collect(Collectors.joining(" OR "));
            }
            String distinct = "SELECT DISTINCT " + columns(db, source, table) + from;
            if (SqliteFiles.longValue(db, "SELECT (SELECT count(*)" + from
                    + ") != (SELECT count(*) FROM (" + distinct + "))") != 0) {
                throw new IllegalStateException(
                        "Duplicate rows without a key in " + table + ". Refusing to swap.");
            }
        }

        return tables;
    }

    // EXCEPT normally uses the declared collation and equates integer and floating-point values.
    private static String columns(Connection db, String source, String table) throws SQLException {
        return SqliteFiles.strings(db, "SELECT name FROM pragma_table_xinfo(?, ?)", table, source).stream()
                .map(SqliteFiles::quote)
                .map(c -> c + " COLLATE BINARY, typeof(" + c + ")")
                .collect(Collectors.joining(", "));
    }

    void restoreTriggers(Connection db) throws SQLException {
        for (Definition object : schema) {
            if (object.trigger()) {
                SqliteFiles.execute(db, object.sql);
            }
        }
    }

    void requireSchema(RebuildTables other, boolean allowNewTrims) {
        for (Definition object : schema) {
            if (allowNewTrims && object.type.equals("table") && object.name.equals("event_payload_trims")) {
                // The rebuild adds this table to older snapshots. The forward check still
                // compares its definition whenever the source already had it.
                continue;
            }
            if (!other.schema.contains(object)) {
                throw new IllegalStateException("Schema differs for " + object.name + ". Refusing to swap.");
            }
        }
    }

    static Map<String, Long> compare(Connection db, String source, String target) throws SQLException {
        var before = read(db, source);
        var after = read(db, target);
        before.requireSchema(after, false);
        after.requireSchema(before, true);
        Map<String, Long> differences = new LinkedHashMap<>();
        for (String table : before.copied) {
            String name = SqliteFiles.quote(table);
            differences.put(table,
                    differs(db, columns(db, source, table), source + "." + name, target + "." + name));
        }
        differences.put("sqlite_sequence",
                differs(db, "*", "(" + before.sequences + ")", "(" + after.sequences + ")"));

        return differences;
    }

    private static long differs(Connection db, String columns, String left, String right) throws SQLException {
        return SqliteFiles.longValue(db, """
                SELECT (SELECT count(*) FROM %1$s) != (SELECT count(*) FROM %2$s)
                    OR EXISTS (SELECT %3$s FROM %1$s EXCEPT SELECT %3$s FROM %2$s)
                    OR EXISTS (SELECT %3$s FROM %2$s EXCEPT SELECT %3$s FROM %1$s)
                """.formatted(left, right, columns));
    }

    static void removeVectorIndexFromScratchCopy(Connection working) throws SQLException {
        if (!virtualTables(working, "main").contains("memory_vec")) {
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
