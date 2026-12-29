package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.recording.internal.adapter.out.file.ToolTranscriptFiles;
import dev.nathan.sbaagentic.recording.internal.application.ToolOutputTrimCodec;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputPointer;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputRestorer;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrimmer;
import dev.nathan.sbaagentic.recording.internal.domain.TranscriptEvidence;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

/**
 * Proves a rebuilt database against the snapshot it came from: same events at the same rowids,
 * untrimmed rows and every other table byte-identical, intent never trimmed, a healthy full-text
 * index, a clean integrity check, and a random sample of trimmed rows restored exactly.
 */
final class RebuildVerification {

    /** Tables the rebuild owns or regenerates; everything else must match the snapshot exactly. */
    private static final Set<String> REBUILT_TABLES = Set.of(
            "agent_events",
            "event_payload_trims",
            "search_index_state",
            "event_vector_index_state",
            TrimmedRebuildCutover.DIRTY_TABLE,
            TrimmedRebuildCutover.STATE_TABLE);

    static final Set<String> PAYLOAD_COLUMNS =
            Set.of("text", "tool_input_json", "tool_output_json", "metadata_json");

    private final TrimmedRebuild.Options options;
    private final ToolTranscriptFiles transcripts;
    private final PrintStream progress;
    private final Map<String, Object> checks = new LinkedHashMap<>();
    private final Map<String, Double> seconds = new LinkedHashMap<>();
    private boolean ok = true;

    RebuildVerification(TrimmedRebuild.Options options, ToolTranscriptFiles transcripts, PrintStream progress) {
        this.options = options;
        this.transcripts = transcripts;
        this.progress = progress;
    }

    Map<String, Object> verify(Connection output) throws SQLException {
        String attach = options.snapshot().toAbsolutePath().toString().replace("'", "''");
        SqliteFiles.execute(output, "ATTACH DATABASE 'file:" + attach + "?mode=ro&immutable=1' AS s");
        try {
            timed("event identity and payloads", () -> eventChecks(output));
            timed("other tables", () -> otherTables(output));
            timed("full-text index", () -> fullText(output));
            timed("sampled restores", () -> sampleRestores(output));
        } finally {
            SqliteFiles.execute(output, "DETACH DATABASE s");
        }
        timed("integrity_check", () -> {
            List<String> integrity = SqliteFiles.strings(output, "PRAGMA integrity_check");
            check(
                    "integrityCheck",
                    integrity.equals(List.of("ok")),
                    integrity.size() > 10 ? integrity.subList(0, 10) : integrity);
            long foreignKeys =
                    SqliteFiles.strings(output, "PRAGMA foreign_key_check").size();
            check("foreignKeyViolations", foreignKeys == 0, foreignKeys);
        });
        checks.put("seconds", seconds);
        checks.put("ok", ok);

        return checks;
    }

    private void eventChecks(Connection output) throws SQLException {
        long before = SqliteFiles.longValue(output, "SELECT count(*) FROM s.agent_events");
        long after = SqliteFiles.longValue(output, "SELECT count(*) FROM main.agent_events");
        check("eventCount", before == after, Map.of("snapshot", before, "rebuilt", after));

        long typeDiff = SqliteFiles.longValue(output, """
            SELECT count(*) FROM (
              SELECT * FROM (SELECT source, event_type, count(*) FROM s.agent_events GROUP BY 1, 2
                             EXCEPT SELECT source, event_type, count(*) FROM main.agent_events GROUP BY 1, 2)
              UNION ALL
              SELECT * FROM (SELECT source, event_type, count(*) FROM main.agent_events GROUP BY 1, 2
                             EXCEPT SELECT source, event_type, count(*) FROM s.agent_events GROUP BY 1, 2))
            """);
        check("perTypeCountsEqual", typeDiff == 0, typeDiff);

        // Full-text postings are keyed by rowid, so the compaction must not renumber events.
        long moved = SqliteFiles.longValue(output, """
            SELECT count(*) FROM main.agent_events n LEFT JOIN s.agent_events o ON o.rowid = n.rowid
             WHERE o.id IS NOT n.id
            """);
        check("rowidsPreserved", moved == 0, moved);

        List<String> columns = SqliteFiles.strings(output, "SELECT name FROM pragma_table_info('agent_events', 's')");
        String allDiffer = columns.stream()
                .map(column -> "o." + SqliteFiles.quote(column) + " IS NOT n." + SqliteFiles.quote(column))
                .collect(Collectors.joining(" OR "));
        String identityDiffer = columns.stream()
                .filter(column -> !PAYLOAD_COLUMNS.contains(column))
                .map(column -> "o." + SqliteFiles.quote(column) + " IS NOT n." + SqliteFiles.quote(column))
                .collect(Collectors.joining(" OR "));
        String trimmed = "EXISTS (SELECT 1 FROM main.event_payload_trims t WHERE t.event_id = n.id)";
        long untrimmedChanged = SqliteFiles.longValue(output, """
            SELECT count(*) FROM main.agent_events n JOIN s.agent_events o ON o.rowid = n.rowid
             WHERE NOT %s AND (%s)
            """.formatted(trimmed, allDiffer));
        check("untrimmedRowsIdentical", untrimmedChanged == 0, untrimmedChanged);

        long identityChanged = SqliteFiles.longValue(output, """
            SELECT count(*) FROM main.agent_events n JOIN s.agent_events o ON o.rowid = n.rowid
             WHERE %s AND (%s)
            """.formatted(trimmed, identityDiffer));
        check("trimmedRowsKeepIdentityColumns", identityChanged == 0, identityChanged);

        long trims = SqliteFiles.longValue(output, "SELECT count(*) FROM main.event_payload_trims");
        long orphanTrims = SqliteFiles.longValue(output, """
            SELECT count(*) FROM main.event_payload_trims t
             WHERE NOT EXISTS (SELECT 1 FROM main.agent_events e WHERE e.id = t.event_id)
            """);
        check("trimRecordsReferenceEvents", orphanTrims == 0, Map.of("trims", trims, "orphans", orphanTrims));

        String intentTypes = ToolOutputTrimmer.INTENT_KINDS.stream()
                .map(kind -> "'" + kind + "'")
                .collect(Collectors.joining(", "));
        long intentTrimmed = SqliteFiles.longValue(output, """
            SELECT count(*) FROM main.event_payload_trims t JOIN main.agent_events e ON e.id = t.event_id
             WHERE lower(replace(replace(e.event_type, '_', ''), '-', '')) IN (%s)
                OR (json_valid(e.metadata_json)
                    AND lower(trim(coalesce(json_extract(e.metadata_json, '$.kind'), ''))) IN (%s))
            """.formatted(intentTypes, intentTypes));
        long intentRows = SqliteFiles.longValue(output, """
            SELECT count(*) FROM main.agent_events
             WHERE lower(replace(replace(event_type, '_', ''), '-', '')) IN (%s)
            """.formatted(intentTypes));
        check("intentNeverTrimmed", intentTrimmed == 0, Map.of("intentRows", intentRows, "trimmed", intentTrimmed));
    }

    private void otherTables(Connection output) throws SQLException {
        Map<String, Object> tables = new TreeMap<>();
        boolean allEqual = true;
        for (String table : SqliteFiles.strings(output, """
            SELECT name FROM s.sqlite_master
             WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'event_fts%'
            """)) {
            if (REBUILT_TABLES.contains(table)) {
                continue;
            }
            if (!SqliteFiles.tableExists(output, "main", table)) {
                tables.put(table, "missing");
                allEqual = false;
                continue;
            }
            String quoted = SqliteFiles.quote(table);
            long differing = SqliteFiles.longValue(output, """
                SELECT (SELECT count(*) FROM (SELECT * FROM s.%1$s EXCEPT SELECT * FROM main.%1$s))
                     + (SELECT count(*) FROM (SELECT * FROM main.%1$s EXCEPT SELECT * FROM s.%1$s))
                     + abs((SELECT count(*) FROM s.%1$s) - (SELECT count(*) FROM main.%1$s))
                """.formatted(quoted));
            tables.put(table, differing);
            allEqual &= differing == 0;
        }
        check("otherTablesIdentical", allEqual, tables);
    }

    private void fullText(Connection output) throws SQLException {
        long events = SqliteFiles.longValue(output, "SELECT count(*) FROM main.agent_events");
        long indexed = SqliteFiles.longValue(output, "SELECT count(*) FROM main.event_fts");
        long missing = SqliteFiles.longValue(output, """
            SELECT count(*) FROM main.agent_events e
             WHERE NOT EXISTS (SELECT 1 FROM main.event_fts f WHERE f.rowid = e.rowid)
            """);
        String state = SqliteFiles.stringValue(
                output,
                "SELECT complete || ':' || target_rowid FROM main.search_index_state WHERE id = 'event_fts_backfill'");
        String internal;
        try {
            SqliteFiles.execute(output, "INSERT INTO main.event_fts(event_fts, rank) VALUES('integrity-check', 0)");
            internal = "ok";
        } catch (SQLException corrupt) {
            internal = corrupt.getMessage();
        }
        boolean good =
                events == indexed && missing == 0 && "ok".equals(internal) && state != null && state.startsWith("1:");
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("events", events);
        detail.put("indexed", indexed);
        detail.put("missing", missing);
        detail.put("backfillState", state);
        detail.put("fts5IntegrityCheck", internal);
        check("fullTextIndex", good, detail);
    }

    private record Sample(
            String id, ToolOutputTrim.Columns stored, ToolOutputTrim.Columns original, ToolOutputTrim.Record record) {}

    /** Restores a random sample of trimmed rows from their transcripts and compares exactly. */
    private void sampleRestores(Connection output) throws SQLException {
        List<Sample> samples = new ArrayList<>();
        for (String id : sampledIds(output)) {
            samples.add(sample(output, id));
        }
        // Each transcript is read once for all of its sampled rows, in parallel across transcripts.
        Map<String, List<Sample>> byTranscript = new LinkedHashMap<>();
        for (Sample sample : samples) {
            ToolOutputPointer pointer = sample.record().pointer();
            String key = sample.record().needsTranscript() && pointer != null ? pointer.transcriptPath() : "";
            byTranscript.computeIfAbsent(key, ignored -> new ArrayList<>()).add(sample);
        }
        Map<String, Integer> failures = new ConcurrentSkipListMap<>();
        List<String> examples = Collections.synchronizedList(new ArrayList<>());
        LongAdder restored = new LongAdder();
        LongAdder mismatched = new LongAdder();
        ExecutorService workers = Executors.newFixedThreadPool(Math.max(1, options.threads()));
        try {
            List<Future<?>> tasks = new ArrayList<>();
            for (List<Sample> group : byTranscript.values()) {
                tasks.add(workers.submit(() -> {
                    Set<ToolOutputPointer> pointers = new LinkedHashSet<>();
                    for (Sample sample : group) {
                        if (sample.record().needsTranscript() && sample.record().pointer() != null) {
                            pointers.add(sample.record().pointer());
                        }
                    }
                    Map<ToolOutputPointer, TranscriptEvidence> found =
                            pointers.isEmpty() ? Map.of() : transcripts.read(pointers);
                    for (Sample sample : group) {
                        String failure = restore(sample, found);
                        if (failure == null) {
                            restored.increment();
                        } else if (failure.equals("mismatch")) {
                            mismatched.increment();
                            if (examples.size() < 5) {
                                examples.add(sample.id());
                            }
                        } else {
                            failures.merge(failure, 1, Integer::sum);
                        }
                    }
                }));
            }
            for (Future<?> task : tasks) {
                task.get();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Verification interrupted", interrupted);
        } catch (ExecutionException failed) {
            throw new IllegalStateException("Sampled restore failed: " + failed.getCause(), failed.getCause());
        } finally {
            workers.shutdownNow();
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("sampled", samples.size());
        detail.put("restoredExactly", restored.sum());
        detail.put("mismatched", mismatched.sum());
        detail.put("unrestorable", new TreeMap<>(failures));
        detail.put("mismatchExamples", List.copyOf(examples));
        check("sampledRestores", samples.size() == restored.sum(), detail);
    }

    /** Random trimmed event ids, picked from the small trims table before any payload is read. */
    private List<String> sampledIds(Connection output) throws SQLException {
        boolean preexisting = SqliteFiles.tableExists(output, "s", "event_payload_trims");
        String sql = """
            SELECT t.event_id FROM main.event_payload_trims t
             %s
             ORDER BY random()
             LIMIT ?
            """.formatted(
                        preexisting
                                ? "WHERE NOT EXISTS (SELECT 1 FROM s.event_payload_trims p WHERE p.event_id = t.event_id)"
                                : "");

        return SqliteFiles.strings(output, sql, Math.max(0, options.sample()));
    }

    private static Sample sample(Connection output, String id) throws SQLException {
        try (PreparedStatement statement = output.prepareStatement("""
            SELECT n.text, n.tool_input_json, n.tool_output_json, n.metadata_json, t.pointer_json, t.clips_json,
                   o.text, o.tool_input_json, o.tool_output_json, o.metadata_json
              FROM main.agent_events n
              JOIN main.event_payload_trims t ON t.event_id = n.id
              JOIN s.agent_events o ON o.rowid = n.rowid
             WHERE n.id = ?
            """)) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("Sampled event " + id + " disappeared");
                }

                return new Sample(
                        id,
                        new ToolOutputTrim.Columns(
                                rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)),
                        new ToolOutputTrim.Columns(
                                rows.getString(7), rows.getString(8), rows.getString(9), rows.getString(10)),
                        ToolOutputTrimCodec.record(rows.getString(5), rows.getString(6)));
            }
        }
    }

    /** Null when the sample restores to the snapshot's exact columns, else why it did not. */
    private static String restore(Sample sample, Map<ToolOutputPointer, TranscriptEvidence> found) {
        TranscriptEvidence evidence = TranscriptEvidence.found(List.of());
        if (sample.record().needsTranscript()) {
            evidence = sample.record().pointer() == null
                    ? null
                    : found.get(sample.record().pointer());
        }
        if (evidence == null || !evidence.found()) {
            return (evidence == null ? "UNREADABLE" : evidence.status().name()).toLowerCase(Locale.ROOT);
        }
        ToolOutputRestorer.Result result = ToolOutputRestorer.restore(sample.stored(), sample.record(), evidence);
        if (!result.ok()) {
            return result.failure().name().toLowerCase(Locale.ROOT);
        }

        return result.columns().equals(sample.original()) ? null : "mismatch";
    }

    private interface Step {
        void run() throws SQLException;
    }

    private void timed(String name, Step step) throws SQLException {
        progress.println("verify: " + name);
        long started = System.nanoTime();
        step.run();
        seconds.put(name, Math.round((System.nanoTime() - started) / 1e8) / 10.0);
    }

    private void check(String name, boolean passed, Object detail) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ok", passed);
        entry.put("detail", detail);
        checks.put(name, entry);
        ok &= passed;
    }
}
