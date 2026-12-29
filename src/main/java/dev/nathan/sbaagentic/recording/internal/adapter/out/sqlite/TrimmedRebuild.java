package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.recording.internal.adapter.out.file.ClaudeTranscriptCleanup;
import dev.nathan.sbaagentic.recording.internal.adapter.out.file.ToolTranscriptFiles;
import dev.nathan.sbaagentic.recording.internal.application.ToolOutputTrimCodec;
import dev.nathan.sbaagentic.recording.internal.domain.JsonSpans;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputPointer;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrimmer;
import dev.nathan.sbaagentic.recording.internal.domain.TranscriptEvidence;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Offline rebuild of a recorder snapshot with old tool output trimmed. It never opens a live
 * database: it reads a verified snapshot copy, trims a working clone with the same
 * {@link ToolOutputTrimmer} the retention job uses, rebuilds full-text search through
 * {@link EventFtsIndex}, compacts with {@code VACUUM INTO}, and verifies the result against the
 * snapshot. Without {@code apply} it only reports what it would trim.
 */
public final class TrimmedRebuild {

    /** Rows per writer transaction on the scratch working copy. */
    private static final int WRITE_BATCH = 2_000;

    private static final int READ_CHUNK = 400;

    public record Options(
            Path snapshot,
            Path output,
            Path workDir,
            boolean apply,
            Duration minAge,
            int sample,
            int threads,
            long limit,
            List<String> transcriptRoots,
            String zstdCommand,
            Clock clock) {}

    private record Target(long rowid, ToolOutputPointer pointer) {}

    private record Write(long rowid, String id, ToolOutputTrim.Columns columns, ToolOutputTrim.Record record) {}

    private static final Write END = new Write(-1, null, null, null);

    private final Options options;
    private final PrintStream progress;
    private final ToolTranscriptFiles transcripts;
    private final Map<String, Object> report = new LinkedHashMap<>();
    private final Map<String, Object> timings = new LinkedHashMap<>();

    private final Map<String, LongAdder> verdicts = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> evidence = new ConcurrentHashMap<>();
    private final LongAdder examined = new LongAdder();
    private final LongAdder savedChars = new LongAdder();
    private final LongAdder clips = new LongAdder();
    private final LongAdder dedups = new LongAdder();
    private final AtomicLong groupsDone = new AtomicLong();

    private TrimmedRebuild(Options options, PrintStream progress) {
        this.options = options;
        this.progress = progress;
        this.transcripts = new ToolTranscriptFiles(options.transcriptRoots(), options.zstdCommand());
    }

    /** Runs the rebuild (or its dry run) and returns the report; {@code report.ok} gates cutover. */
    public static Map<String, Object> run(Options options, PrintStream progress) throws IOException, SQLException {
        return new TrimmedRebuild(options, progress).run();
    }

    private Map<String, Object> run() throws IOException, SQLException {
        preflight();
        Instant started = options.clock().instant();
        Instant cutoff = started.minus(options.minAge());
        report.put("mode", options.apply() ? "apply" : "dry-run");
        report.put("snapshot", options.snapshot().toString());
        report.put("snapshotBytes", Files.size(options.snapshot()));
        report.put("cutoff", cutoff.toString());
        report.put("timings", timings);
        List<String> cleanupWarnings = ClaudeTranscriptCleanup.warnings(options.transcriptRoots());
        if (!cleanupWarnings.isEmpty()) {
            report.put("transcriptCleanupWarnings", cleanupWarnings);
            cleanupWarnings.forEach(warning -> progress.println("WARNING: " + warning));
        }

        long phase = System.nanoTime();
        List<Target> targets;
        try (Connection snapshot = SqliteFiles.openImmutable(options.snapshot())) {
            targets = targets(snapshot, cutoff);
        }
        Map<String, List<Target>> groups = groups(targets);
        report.put("candidates", targets.size());
        report.put("transcripts", groups.size());
        timings.put("scanSeconds", seconds(phase));

        if (!options.apply()) {
            phase = System.nanoTime();
            trimAll(groups, null);
            timings.put("trimSeconds", seconds(phase));
            putTally();
            report.put("ok", true);
            timings.put("totalSeconds", seconds(started));

            return report;
        }

        Path directory = workingDirectory(options.workDir());
        Path work = directory.resolve("work.db");
        try {
            phase = System.nanoTime();
            SqliteFiles.cloneFile(options.snapshot(), work);
            timings.put("cloneSeconds", seconds(phase));
            try (Connection working = SqliteFiles.openWritable(work)) {
                prepareWorkingCopy(working);
                phase = System.nanoTime();
                trimAll(groups, working);
                timings.put("trimSeconds", seconds(phase));
                putTally();

                phase = System.nanoTime();
                rebuildFullText(working);
                timings.put("ftsSeconds", seconds(phase));

                phase = System.nanoTime();
                // VACUUM INTO accepts an empty file. Reserve it before it can contain any data.
                createPrivateFile(options.output());
                SqliteFiles.execute(
                        working, "VACUUM INTO '" + options.output().toString().replace("'", "''") + "'");
                timings.put("vacuumSeconds", seconds(phase));
            }
        } finally {
            for (String suffix : List.of("-journal", "-shm", "-wal", "")) {
                Files.deleteIfExists(directory.resolve("work.db" + suffix));
            }
            Files.deleteIfExists(directory);
        }

        String buildId = UUID.randomUUID().toString();
        try (Connection output = SqliteFiles.openWritable(options.output())) {
            phase = System.nanoTime();
            SqliteFiles.execute(output, "PRAGMA journal_mode = WAL");
            SqliteFiles.execute(output, "ANALYZE");
            timings.put("analyzeSeconds", seconds(phase));

            phase = System.nanoTime();
            Map<String, Object> checks = new RebuildVerification(options, transcripts, progress).verify(output);
            timings.put("verifySeconds", seconds(phase));
            report.put("verification", checks);
            boolean ok = Boolean.TRUE.equals(checks.get("ok"));
            report.put("ok", ok);
            recordBuild(output, buildId, ok);
            SqliteFiles.execute(output, "PRAGMA wal_checkpoint(TRUNCATE)");
        }
        report.put("buildId", buildId);
        report.put("output", options.output().toString());
        report.put("outputBytes", Files.size(options.output()));
        timings.put("totalSeconds", seconds(started));

        return report;
    }

    // Always own the directory we clean up. Never chmod or remove a caller's existing directory.
    private static Path workingDirectory(Path requested) throws IOException {
        if (Files.isDirectory(requested)) {
            return Files.createTempDirectory(requested, "trim-");
        }
        Files.createDirectories(requested.toAbsolutePath().getParent());
        try {
            return Files.createDirectory(requested,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (UnsupportedOperationException noPosixPermissions) {
            return Files.createDirectory(requested);
        }
    }

    /** Atomically reserve new database and report paths without following existing links. */
    public static void createPrivateFile(Path file) throws IOException {
        try {
            Files.createFile(
                    file,
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException noPosixPermissions) {
            Files.createFile(file);
        }
    }

    // This command runs without Spring. Only explicit SQLite locations and known service files
    // identify a live recorder. A verified backup may keep its original basename.
    private static List<Path> recorderFiles() {
        Path home = Path.of(System.getProperty("user.home", ""));
        List<Path> paths = new ArrayList<>();
        paths.add(home.resolve(".local/share/sba-agentic/sba-agentic.db"));
        paths.add(home.resolve(".local/share/black-box/black-box.db"));
        String url = Stream.of(
                        System.getProperty("spring.datasource.url"),
                        System.getenv("SPRING_DATASOURCE_URL"),
                        System.getenv("SBA_DATASOURCE_URL"))
                .filter(value -> value != null && !value.isBlank())
                .findFirst()
                .orElse(null);
        if (url == null) {
            paths.add(Path.of("sba-agentic.db"));
        } else if (!url.startsWith("jdbc:postgresql:")
                && !url.equals("jdbc:sqlite:") && !url.equals("jdbc:sqlite::memory:")) {
            paths.add(configuredFile(url));
        }

        return paths;
    }

    private static Path configuredFile(String url) {
        try {
            if (!url.startsWith("jdbc:sqlite:")) {
                throw new IllegalArgumentException();
            }
            String file = url.substring("jdbc:sqlite:".length()).split("[?]", 2)[0];
            if (file.startsWith("file:")) {
                URI uri = URI.create(file.replace(" ", "%20"));
                String authority = uri.getRawAuthority();
                if (uri.getFragment() != null
                        || (authority != null && !"localhost".equalsIgnoreCase(authority))) {
                    throw new IllegalArgumentException();
                }
                file = uri.isOpaque() ? uri.getSchemeSpecificPart() : uri.getPath();
            }
            if (file == null || file.isBlank()) {
                throw new IllegalArgumentException();
            }

            return Path.of(file);
        } catch (IllegalArgumentException invalid) {
            // Do not print the address or its query parameters in maintenance logs.
            throw new IllegalArgumentException(
                    "Cannot parse the configured SQLite database address. Check the datasource URL.");
        }
    }

    private void preflight() throws IOException {
        Path snapshot = options.snapshot();
        if (!Files.isRegularFile(snapshot)) {
            throw new IllegalArgumentException("Snapshot not found: " + snapshot);
        }
        for (Path live : recorderFiles()) {
            if (Files.exists(live) && Files.isSameFile(snapshot, live)) {
                throw new IllegalArgumentException(
                        "Refusing the live recorder database; pass a verified snapshot copy");
            }
        }
        Path wal = Path.of(snapshot + "-wal");
        if (Files.exists(wal) && Files.size(wal) > 0) {
            throw new IllegalArgumentException(
                    "Snapshot has a non-empty -wal (in use?); pass a checkpointed, verified snapshot copy");
        }
        if (!options.apply()) {
            return;
        }
        if (options.output() == null || Files.exists(options.output(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("--output must name a database file that does not exist yet");
        }
        if (Files.exists(Path.of(options.output() + ".report.json"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("The rebuild report path already exists");
        }
        if (Files.exists(options.workDir().resolve("work.db"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(
                    "Working copy already exists: " + options.workDir().resolve("work.db"));
        }
    }

    private List<Target> targets(Connection snapshot, Instant cutoff) throws SQLException {
        boolean trimsExist = SqliteFiles.tableExists(snapshot, "main", "event_payload_trims");
        String sql = """
            SELECT rowid, source, event_type, observed_at, metadata_json
              FROM agent_events e
             WHERE %s %s
             ORDER BY rowid
            """.formatted(
                ToolOutputTrimSqlStore.TOOL_COMPLETION_SQL,
                trimsExist ? "AND NOT EXISTS (SELECT 1 FROM event_payload_trims t WHERE t.event_id = e.id)" : "");
        List<Target> targets = new ArrayList<>();
        long eligible = 0;
        long young = 0;
        try (PreparedStatement statement = snapshot.prepareStatement(sql);
                ResultSet rows = statement.executeQuery()) {
            while (rows.next() && targets.size() < options.limit()) {
                String observedAt = rows.getString(4);
                if (!olderThan(observedAt, cutoff)) {
                    young++;
                    continue;
                }
                String eventType = rows.getString(3);
                JsonSpans.Node metadata = parsedOrNull(rows.getString(5));
                if (!ToolOutputTrimmer.eligible(eventType, metadata)) {
                    continue;
                }
                eligible++;
                ToolOutputPointer pointer =
                        ToolOutputPointer.from(rows.getString(2), metadata).orElse(null);
                targets.add(new Target(rows.getLong(1), pointer));
            }
        }
        report.put("eligibleRows", eligible);
        report.put("youngerThanMinAge", young);

        return targets;
    }

    private static Map<String, List<Target>> groups(List<Target> targets) {
        Map<String, List<Target>> groups = new LinkedHashMap<>();
        for (Target target : targets) {
            String key = target.pointer() == null ? "" : target.pointer().transcriptPath();
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(target);
        }

        return groups;
    }

    private void prepareWorkingCopy(Connection working) throws SQLException {
        // A scratch clone of the snapshot: crash safety buys nothing here, speed does.
        SqliteFiles.execute(working, "PRAGMA journal_mode = OFF");
        SqliteFiles.execute(working, "PRAGMA synchronous = OFF");
        SqliteFiles.execute(working, "PRAGMA cache_size = -262144");
        SqliteFiles.execute(working, "PRAGMA foreign_keys = OFF");
        for (String trigger : SqliteFiles.strings(
                working,
                "SELECT name FROM sqlite_master WHERE type = 'trigger' AND tbl_name = 'agent_events'"
                        + " AND (name LIKE 'agent_events_fts%' OR name LIKE 'rebuild_dirty%')")) {
            SqliteFiles.execute(working, "DROP TRIGGER " + SqliteFiles.quote(trigger));
        }
        RebuildTables.copied(working, "main");
        RebuildTables.removeVectorIndexFromScratchCopy(working);
        // The recorder installs a fresh revision counter and triggers on startup. Copying
        // memory_embeddings would advance a restored counter for every delete and insert.
        for (String operation : List.of("insert", "delete", "update")) {
            SqliteFiles.execute(working, "DROP TRIGGER IF EXISTS event_vector_revision_" + operation);
        }
        SqliteFiles.execute(working, "DROP TABLE IF EXISTS event_vector_index_state");
        // Full-text search is rebuilt from scratch after trimming, so trims never touch it.
        SqliteFiles.execute(working, "DROP TABLE IF EXISTS event_fts");
        SqliteFiles.execute(working, "DROP TABLE IF EXISTS " + TrimmedRebuildCutover.DIRTY_TABLE);
        SqliteFiles.execute(working, "DROP TABLE IF EXISTS " + TrimmedRebuildCutover.STATE_TABLE);
        SqliteFiles.execute(working, ToolOutputTrimSqlStore.TRIMS_DDL);
    }

    private void trimAll(Map<String, List<Target>> groups, Connection working) throws SQLException {
        BlockingQueue<Write> queue = new ArrayBlockingQueue<>(4 * WRITE_BATCH);
        ExecutorService writer = Executors.newSingleThreadExecutor();
        Future<Long> written = working == null ? null : writer.submit(() -> drain(queue, working));
        int threads = Math.max(1, options.threads());
        ExecutorService workers = Executors.newFixedThreadPool(threads);
        List<Connection> readers = Collections.synchronizedList(new ArrayList<>());
        ThreadLocal<Connection> reader = ThreadLocal.withInitial(() -> openReader(readers));
        List<Future<?>> tasks = new ArrayList<>();
        int total = groups.size();
        for (List<Target> group : groups.values()) {
            tasks.add(workers.submit(() -> {
                trimGroup(group, reader.get(), working == null ? null : queue);
                long done = groupsDone.incrementAndGet();
                if (done % 2_000 == 0 || done == total) {
                    progress.printf("trim: %d/%d transcripts, %d rows examined%n", done, total, examined.sum());
                }

                return null;
            }));
        }
        try {
            for (Future<?> task : tasks) {
                task.get();
            }
            if (written != null) {
                queue.put(END);
                report.put("rowsWritten", written.get());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Rebuild interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException failed) {
            throw new IllegalStateException("Rebuild failed: " + failed.getCause(), failed.getCause());
        } finally {
            workers.shutdownNow();
            writer.shutdownNow();
            for (Connection connection : readers) {
                connection.close();
            }
        }
    }

    private Connection openReader(List<Connection> readers) {
        try {
            Connection connection = SqliteFiles.openImmutable(options.snapshot());
            readers.add(connection);

            return connection;
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not open the snapshot", failure);
        }
    }

    private void trimGroup(List<Target> group, Connection snapshot, BlockingQueue<Write> queue)
            throws SQLException, InterruptedException {
        Set<ToolOutputPointer> pointers = new LinkedHashSet<>();
        for (Target target : group) {
            if (target.pointer() != null) {
                pointers.add(target.pointer());
            }
        }
        Map<ToolOutputPointer, TranscriptEvidence> found = transcripts.read(pointers);
        for (int from = 0; from < group.size(); from += READ_CHUNK) {
            List<Target> chunk = group.subList(from, Math.min(group.size(), from + READ_CHUNK));
            for (Write write : trimChunk(chunk, snapshot, found)) {
                if (queue != null) {
                    queue.put(write);
                }
            }
        }
    }

    private List<Write> trimChunk(
            List<Target> chunk, Connection snapshot, Map<ToolOutputPointer, TranscriptEvidence> found)
            throws SQLException {
        Map<Long, Target> byRowid = new LinkedHashMap<>();
        chunk.forEach(target -> byRowid.put(target.rowid(), target));
        String marks = String.join(",", Collections.nCopies(chunk.size(), "?"));
        List<Write> writes = new ArrayList<>();
        try (PreparedStatement statement = snapshot.prepareStatement("""
            SELECT rowid, id, event_type, text, tool_input_json, tool_output_json, metadata_json
              FROM agent_events WHERE rowid IN (%s)
            """.formatted(marks))) {
            int index = 1;
            for (Target target : chunk) {
                statement.setLong(index++, target.rowid());
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Target target = byRowid.get(rows.getLong(1));
                    var columns = new ToolOutputTrim.Columns(
                            rows.getString(4), rows.getString(5), rows.getString(6), rows.getString(7));
                    TranscriptEvidence proof = target.pointer() == null ? null : found.get(target.pointer());
                    count(
                            evidence,
                            proof == null ? "NO_POINTER" : proof.status().name());
                    var outcome = ToolOutputTrimmer.trim(rows.getString(3), columns, target.pointer(), proof);
                    examined.increment();
                    count(verdicts, outcome.verdict().name());
                    if (outcome.verdict() == ToolOutputTrimmer.Verdict.TRIMMED) {
                        savedChars.add(outcome.savedChars());
                        clips.add(outcome.record().clips().size());
                        dedups.add(outcome.record().dedups().size());
                        writes.add(new Write(target.rowid(), rows.getString(2), outcome.trimmed(), outcome.record()));
                    }
                }
            }
        }

        return writes;
    }

    private long drain(BlockingQueue<Write> queue, Connection working) throws SQLException, InterruptedException {
        String trimmedAt = options.clock().instant().toString();
        long written = 0;
        working.setAutoCommit(false);
        try (PreparedStatement update = working.prepareStatement("""
            UPDATE agent_events
               SET text = ?, tool_input_json = ?, tool_output_json = ?, metadata_json = ?
             WHERE rowid = ? AND id = ?
            """);
                PreparedStatement insert = working.prepareStatement(ToolOutputTrimSqlStore.INSERT_TRIM_SQL)) {
            int pending = 0;
            RuntimeException failure = null;
            while (true) {
                Write write = queue.take();
                if (write == END) {
                    break;
                }
                if (failure != null) {
                    // Keep draining so trimming workers never block on a full queue.
                    continue;
                }
                try {
                    pending = apply(write, update, insert, trimmedAt, working, pending);
                    written++;
                } catch (SQLException | RuntimeException failed) {
                    failure = new IllegalStateException("Writing row " + write.rowid() + " failed", failed);
                }
            }
            if (failure != null) {
                throw failure;
            }
            working.commit();
        } finally {
            working.setAutoCommit(true);
        }

        return written;
    }

    private static int apply(
            Write write,
            PreparedStatement update,
            PreparedStatement insert,
            String trimmedAt,
            Connection working,
            int pending)
            throws SQLException {
        update.setString(1, write.columns().text());
        update.setString(2, write.columns().toolInputJson());
        update.setString(3, write.columns().toolOutputJson());
        update.setString(4, write.columns().metadataJson());
        update.setLong(5, write.rowid());
        update.setString(6, write.id());
        if (update.executeUpdate() != 1) {
            throw new IllegalStateException("Working copy row " + write.rowid() + " changed");
        }
        insert.setString(1, write.id());
        insert.setString(2, trimmedAt);
        insert.setString(3, ToolOutputTrimCodec.pointerJson(write.record().pointer()));
        insert.setString(4, ToolOutputTrimCodec.clipsJson(write.record()));
        insert.executeUpdate();
        if (pending + 1 == WRITE_BATCH) {
            working.commit();

            return 0;
        }

        return pending + 1;
    }

    /** The application's own path: install the index, then the resumable chunked backfill. */
    private void rebuildFullText(Connection working) throws SQLException {
        var dataSource = new SingleConnectionDataSource(working, true);
        var index = new EventFtsIndex(new JdbcTemplate(dataSource), options.clock());
        index.ensureFtsSchema();
        if (!index.available()) {
            throw new IllegalStateException("FTS5 is unavailable in this SQLite build");
        }
        index.runBackfill();
        if (!index.ready()) {
            throw new IllegalStateException("Full-text backfill did not complete");
        }
        // One merged segment set: smaller and faster to query than the backfill's many segments.
        SqliteFiles.execute(working, "INSERT INTO event_fts(event_fts) VALUES('optimize')");
    }

    private void recordBuild(Connection output, String buildId, boolean ok) throws SQLException {
        try (Connection snapshot = SqliteFiles.openImmutable(options.snapshot())) {
            // Never advance past an event that arrived after verification read the input.
            long maxRowid = SqliteFiles.longValue(output, "SELECT coalesce(max(rowid), 0) FROM agent_events");
            boolean dirtyLog = SqliteFiles.tableExists(snapshot, "main", TrimmedRebuildCutover.DIRTY_TABLE);
            SqliteFiles.execute(output, TrimmedRebuildCutover.STATE_DDL);
            try (PreparedStatement insert = output.prepareStatement("""
                INSERT INTO %s (id, build_id, snapshot, snapshot_max_rowid, snapshot_has_dirty_log, built_at, verified)
                VALUES (1, ?, ?, ?, ?, ?, ?)
                """.formatted(TrimmedRebuildCutover.STATE_TABLE))) {
                insert.setString(1, buildId);
                insert.setString(2, options.snapshot().toString());
                insert.setLong(3, maxRowid);
                insert.setInt(4, dirtyLog ? 1 : 0);
                insert.setString(5, options.clock().instant().toString());
                insert.setInt(6, ok ? 1 : 0);
                insert.executeUpdate();
            }
            report.put("snapshotMaxRowid", maxRowid);
            report.put("snapshotHasDirtyLog", dirtyLog);
        }
    }

    private void putTally() {
        report.put("rowsExamined", examined.sum());
        report.put("verdicts", sums(verdicts));
        report.put("evidence", sums(evidence));
        report.put("clips", clips.sum());
        report.put("dedups", dedups.sum());
        report.put("savedChars", savedChars.sum());
    }

    private static Map<String, Long> sums(Map<String, LongAdder> counters) {
        Map<String, Long> sums = new java.util.TreeMap<>();
        counters.forEach((key, value) -> sums.put(key, value.sum()));

        return sums;
    }

    private static void count(Map<String, LongAdder> counters, String key) {
        counters.computeIfAbsent(key, ignored -> new LongAdder()).increment();
    }

    private static boolean olderThan(String observedAt, Instant cutoff) {
        try {
            return Instant.parse(observedAt).isBefore(cutoff);
        } catch (DateTimeParseException | NullPointerException unreadable) {
            return false;
        }
    }

    private static double seconds(long startedNanos) {
        return Math.round((System.nanoTime() - startedNanos) / 1e8) / 10.0;
    }

    private double seconds(Instant started) {
        return Math.round(Duration.between(started, options.clock().instant()).toMillis() / 100.0) / 10.0;
    }

    private static JsonSpans.Node parsedOrNull(String json) {
        return json == null ? null : JsonSpans.tryParse(json);
    }
}
