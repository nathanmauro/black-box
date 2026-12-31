package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import java.io.Closeable;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Swaps a verified trimmed rebuild in for the live recorder database. It is never automatic: the
 * command refuses to run without explicit flags, and it must only run with the owner's approval
 * in the moment. Order: stop the service, confirm nothing holds the file, checkpoint both
 * databases to an empty WAL, copy rows captured after the snapshot, replay rows changed since it
 * (logged by triggers installed before the snapshot), re-copy every other table, check integrity,
 * link the old file, atomically replace the live path, start the service and verify it.
 */
public final class TrimmedRebuildCutover {

    static final String DIRTY_TABLE = "rebuild_dirty_rows";
    static final String STATE_TABLE = "trimmed_rebuild_state";

    static final String STATE_DDL = """
        CREATE TABLE IF NOT EXISTS trimmed_rebuild_state (
            id INTEGER PRIMARY KEY CHECK (id = 1),
            build_id TEXT NOT NULL,
            snapshot TEXT NOT NULL,
            snapshot_max_rowid INTEGER NOT NULL,
            snapshot_has_dirty_log INTEGER NOT NULL,
            snapshot_max_seq INTEGER NOT NULL,
            snapshot_log_digest TEXT,
            built_at TEXT NOT NULL,
            verified INTEGER NOT NULL
        )
        """;

    private static final List<String> DIRTY_LOG_DDL = List.of("""
        CREATE TABLE IF NOT EXISTS rebuild_dirty_rows (
            seq INTEGER PRIMARY KEY,
            event_id TEXT NOT NULL,
            change TEXT NOT NULL,
            logged_at TEXT NOT NULL
        )
        """, """
        CREATE TRIGGER IF NOT EXISTS rebuild_dirty_au AFTER UPDATE ON agent_events BEGIN
          INSERT INTO rebuild_dirty_rows (event_id, change, logged_at)
          VALUES (old.id, 'update', strftime('%Y-%m-%dT%H:%M:%fZ', 'now'));
          INSERT INTO rebuild_dirty_rows (event_id, change, logged_at)
          SELECT new.id, 'update', strftime('%Y-%m-%dT%H:%M:%fZ', 'now') WHERE new.id IS NOT old.id;
        END
        """, """
        CREATE TRIGGER IF NOT EXISTS rebuild_dirty_ad AFTER DELETE ON agent_events BEGIN
          INSERT INTO rebuild_dirty_rows (event_id, change, logged_at)
          VALUES (old.id, 'delete', strftime('%Y-%m-%dT%H:%M:%fZ', 'now'));
        END
        """);

    /** How the cutover stops, inspects and restarts the recorder service. */
    public interface ServiceControl {

        void stop() throws IOException;

        boolean holdsFile(Path database) throws IOException;

        void start() throws IOException;

        /** Throws when the restarted service does not answer or cannot capture. */
        void verify() throws IOException;
    }

    public record Options(Path live, Path rebuilt, String confirmBuildId, Clock clock) {}

    private final Options options;
    private final ServiceControl service;
    private final PrintStream progress;
    private final Map<String, Object> report = new LinkedHashMap<>();

    private TrimmedRebuildCutover(Options options, ServiceControl service, PrintStream progress) {
        this.options = options;
        this.service = service;
        this.progress = progress;
    }

    /**
     * Installs the dirty-row log on the live database. Run it before taking the snapshot the
     * rebuild starts from; a snapshot without the log can never be cut over.
     */
    public static Map<String, Object> installDirtyLog(Path live) throws SQLException {
        try (Connection connection = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(connection, "BEGIN IMMEDIATE");
            for (String ddl : DIRTY_LOG_DDL) {
                SqliteFiles.execute(connection, ddl);
            }
            SqliteFiles.execute(connection, "COMMIT");
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("live", live.toString());
            report.put("dirtyLog", "installed");
            report.put(
                    "maxRowid", SqliteFiles.longValue(connection, "SELECT coalesce(max(rowid), 0) FROM agent_events"));

            return report;
        }
    }

    public static Map<String, Object> run(Options options, ServiceControl service, PrintStream progress)
            throws IOException, SQLException {
        return new TrimmedRebuildCutover(options, service, progress).run();
    }

    private Map<String, Object> run() throws IOException, SQLException {
        Path live = options.live().toAbsolutePath();
        Path rebuilt = options.rebuilt().toAbsolutePath();
        if (Files.isSymbolicLink(live) || Files.isSymbolicLink(rebuilt)) {
            throw new IllegalArgumentException(
                    "Give the real path for --live and --rebuilt. SQLite keeps its WAL beside the real file.");
        }
        requireEmpty(live, "-journal");
        requireEmpty(rebuilt, "-journal");
        if (Files.isRegularFile(live) && Files.isRegularFile(rebuilt) && Files.isSameFile(live, rebuilt)) {
            throw new IllegalArgumentException("--live and --rebuilt must name different files");
        }
        boolean restart = false;
        Path linked = null;
        try {
            // Hold both names and both inodes through replacement. Drop the reservations
            // before starting the service, including recovery after a failed swap.
            try (var target = SqliteServerLock.reserve(rebuilt, false, progress::println)) {
                long snapshotMaxRowid = preflight(live, rebuilt);

                try (Connection source =
                        java.sql.DriverManager.getConnection("jdbc:sqlite:" + live.toUri() + "?mode=ro")) {
                    RebuildTables.preflight(source, "main");
                }
                checkHardLinks(live.getParent());
                progress.println("cutover: stopping the service");
                service.stop();
                restart = true;
                awaitReleased(live);
                try (var original = SqliteServerLock.reserve(live, false, progress::println)) {
                    checkpointEmpty(live);
                    checkpointEmpty(rebuilt);
                    long lastChange = merge(live, rebuilt, snapshotMaxRowid);
                    checkpointEmpty(rebuilt);
                    deleteSidecars(rebuilt);
                    if (service.holdsFile(live)) {
                        throw new IllegalStateException(
                                "A process holds " + live + " after merging. Refusing to swap.");
                    }

                    String stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
                            .withZone(ZoneOffset.UTC)
                            .format(options.clock().instant());
                    Path kept = live.resolveSibling(live.getFileName() + ".pre-trim-" + stamp);
                    progress.println("cutover: keeping the previous database at " + kept);
                    if (progress.checkError()) {
                        throw new IOException("Cannot report the backup path. Refusing to swap.");
                    }
                    // A kill between two renames would leave no live database. Link first without
                    // overwriting an earlier backup. The only rename replaces the live file atomically.
                    requireEmpty(live, "-journal");
                    // Lock the original inode under its own name. Closing SQLite after the rename
                    // can only clean up sidecars belonging to this link, never a new writer's WAL.
                    Path lock = live.resolveSibling(".cutover-lock-" + UUID.randomUUID());
                    Files.createLink(lock, live);
                    try (Closeable cleanup = () -> removeLock(lock);
                            Connection guard = SqliteFiles.openWritable(lock)) {
                        SqliteFiles.execute(guard, "PRAGMA locking_mode = EXCLUSIVE");
                        SqliteFiles.execute(guard, "BEGIN EXCLUSIVE");
                        if (!Files.isSameFile(lock, live)) {
                            throw new IOException("The live file changed before cutover. Refusing to swap.");
                        }
                        // A private handle cannot see WAL frames committed under the live name.
                        deleteSidecars(live);
                        compareLocked(guard, rebuilt, lastChange);
                        Files.createLink(kept, live);
                        linked = kept;
                        restart = false;
                        try {
                            Files.move(
                                    rebuilt, live, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                        } catch (IOException | RuntimeException failed) {
                            try {
                                if (!Files.isRegularFile(live, LinkOption.NOFOLLOW_LINKS)
                                        || !Files.isSameFile(live, kept)) {
                                    // An exclusive link cannot replace a file that took the vacated name.
                                    Files.createLink(live, kept);
                                }
                                Files.delete(kept);
                            } catch (IOException | RuntimeException restore) {
                                failed.addSuppressed(restore);
                                throw failed;
                            }
                            restart = true;
                            throw failed;
                        }
                        restart = true;
                        report.put("previousDatabase", kept.toString());
                    } catch (IOException | SQLException | RuntimeException failure) {
                        if (!report.containsKey("previousDatabase")) {
                            throw failure;
                        }
                        // Replacement succeeded. A failed close or unlink must not skip recorder verification.
                        String warning = "Could not clean up cutover lock " + lock + ". " + failure;
                        report.put("warning", warning);
                        progress.println("cutover: warning: " + warning);
                    }
                }
            }

            progress.println("cutover: starting the service. Original database kept at " + linked);
            service.start();
            restart = false;
            service.verify();
            report.put("serviceVerified", true);
        } catch (IOException | SQLException | RuntimeException failure) {
            if (restart && Files.isRegularFile(live)) {
                try {
                    service.start();
                } catch (IOException | RuntimeException start) {
                    failure.addSuppressed(start);
                }
            }
            if (linked == null && failure.getSuppressed().length == 0) {
                throw failure;
            }
            String state = "";
            if (linked != null) {
                if (report.containsKey("previousDatabase")) {
                    state = ". Original database kept at " + linked;
                } else if (restart) {
                    state = ". Original in place. Removed backup link " + linked;
                } else {
                    state = ". Recorder left stopped. Original database kept at " + linked;
                }
            }
            for (Throwable secondary : failure.getSuppressed()) {
                state += ". Also failed: " + secondary;
            }
            throw new IOException(failure + state, failure);
        }
        report.put("ok", true);

        return report;
    }

    private static void checkHardLinks(Path directory) throws IOException {
        Path probe = Files.createTempFile(directory, ".cutover-", ".tmp");
        try (Closeable cleanup = () -> removeTemporaryFile(probe)) {
            Path link = probe.resolveSibling(probe.getFileName() + ".link");
            try {
                Files.createLink(link, probe);
            } catch (IOException | UnsupportedOperationException failure) {
                throw new IOException(
                        "Cutover requires hard links. Use a local volume that supports them"
                                + " or plan an offline migration. Recorder was not stopped. " + failure,
                        failure);
            }
            removeTemporaryFile(link);
        } catch (IOException failure) {
            if (failure.getSuppressed().length > 0) {
                throw new IOException(failure + ". Also failed: " + failure.getSuppressed()[0], failure);
            }
            throw failure;
        }
    }

    private static void removeLock(Path lock) throws IOException {
        // SQLite can leave an empty WAL even when BEGIN EXCLUSIVE fails.
        try (Closeable cleanup = () -> removeTemporaryFile(lock)) {
            deleteSidecars(lock);
        }
    }

    private static void removeTemporaryFile(Path path) throws IOException {
        try {
            Files.delete(path);
        } catch (IOException first) {
            // Retry a transient unlink failure, but still report the failure.
            try {
                Files.deleteIfExists(path);
            } catch (IOException retry) {
                first.addSuppressed(retry);
            }
            throw first;
        }
    }

    private long preflight(Path live, Path rebuilt) throws IOException, SQLException {
        if (!Files.isRegularFile(live) || !Files.isRegularFile(rebuilt)) {
            throw new IllegalArgumentException("Both --live and --rebuilt must be existing database files");
        }
        // An older build can leave a verified but world-readable file. A move would
        // keep its permissions, and WAL sidecars then inherit them too.
        if (Files.getFileStore(rebuilt).supportsFileAttributeView("posix")
                && !java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
                        .containsAll(Files.getPosixFilePermissions(rebuilt))) {
            throw new IllegalArgumentException("--rebuilt must have owner-only permissions (chmod 600)");
        }
        if (!Files.getFileStore(live).equals(Files.getFileStore(rebuilt.getParent()))
                || !live.getParent().equals(rebuilt.getParent())) {
            throw new IllegalArgumentException("--rebuilt must sit in the live database's own directory");
        }
        try (Connection connection = SqliteFiles.openWritable(rebuilt)) {
            if (!SqliteFiles.tableExists(connection, "main", STATE_TABLE)) {
                throw new IllegalArgumentException("--rebuilt is not a trimmed rebuild");
            }
            String buildId =
                    SqliteFiles.stringValue(connection, "SELECT build_id FROM " + STATE_TABLE + " WHERE id = 1");
            long verified = SqliteFiles.longValue(connection, "SELECT verified FROM " + STATE_TABLE + " WHERE id = 1");
            long dirtyLog = SqliteFiles.longValue(
                    connection, "SELECT snapshot_has_dirty_log FROM " + STATE_TABLE + " WHERE id = 1");
            if (buildId == null || !buildId.equals(options.confirmBuildId())) {
                throw new IllegalArgumentException("--confirm must equal the rebuild's build id " + buildId);
            }
            if (verified != 1) {
                throw new IllegalArgumentException("The rebuild failed verification; refusing to cut over");
            }
            if (dirtyLog != 1) {
                throw new IllegalArgumentException(
                        "The snapshot predates the dirty-row log; install it, take a new snapshot and rebuild");
            }
            RebuildTables.preflight(connection, "main");
            report.put("buildId", buildId);

            return SqliteFiles.longValue(connection, "SELECT snapshot_max_rowid FROM " + STATE_TABLE + " WHERE id = 1");
        }
    }

    private void awaitReleased(Path live) throws IOException {
        for (int attempt = 0; attempt < 60; attempt++) {
            if (!service.holdsFile(live)) {
                return;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for the service to exit", interrupted);
            }
        }
        throw new IllegalStateException("A process still holds " + live + "; refusing to swap");
    }

    private static void checkpointEmpty(Path database) throws SQLException, IOException {
        requireEmpty(database, "-journal");
        try (Connection connection = SqliteFiles.openWritable(database)) {
            for (int attempt = 0; attempt < 10; attempt++) {
                long busy;
                try (PreparedStatement checkpoint = connection.prepareStatement("PRAGMA wal_checkpoint(TRUNCATE)");
                        ResultSet row = checkpoint.executeQuery()) {
                    busy = row.next() ? row.getLong(1) : 1;
                }
                Path wal = Path.of(database + "-wal");
                if (busy == 0 && (!Files.exists(wal) || Files.size(wal) == 0)) {
                    return;
                }
            }
        }
        throw new IllegalStateException("Could not checkpoint " + database + " to an empty WAL");
    }

    private long merge(Path live, Path rebuilt, long snapshotMaxRowid) throws SQLException {
        try (Connection target = SqliteFiles.openWritable(rebuilt)) {
            SqliteFiles.execute(target, "PRAGMA foreign_keys = OFF");
            SqliteFiles.execute(target, "ATTACH DATABASE '" + live.toString().replace("'", "''") + "' AS live");
            SqliteFiles.execute(target, "BEGIN IMMEDIATE");
            long lastChange;
            long liveVersion = SqliteFiles.longValue(target, "PRAGMA live.data_version");
            try {
                var original = RebuildTables.read(target, "main");
                var source = RebuildTables.read(target, "live");
                original.requireSchema(source, true);
                // Keep the fresh FTS maintenance triggers for the event tail only. Restore
                // application triggers in live creation order once every table is populated.
                for (var object : original.schema()) {
                    if (object.trigger()) {
                        SqliteFiles.execute(target, "DROP TRIGGER main." + SqliteFiles.quote(object.name()));
                    }
                }
                List<String> eventColumns = sameColumns(target, "agent_events");
                String columns = String.join(", ", eventColumns);
                boolean liveTrims = SqliteFiles.tableExists(target, "live", "event_payload_trims");

                // A previous attempt can have committed the merge but failed before replacement.
                // Rebuild the tail from its original boundary, including any rowids reused since.
                update(target, """
                    DELETE FROM main.event_payload_trims WHERE event_id IN
                      (SELECT id FROM main.agent_events WHERE rowid > ?)
                    """, snapshotMaxRowid);
                update(target, "DELETE FROM main.agent_events WHERE rowid > ?", snapshotMaxRowid);
                long added = update(target, """
                    INSERT INTO main.agent_events (rowid, %1$s)
                    SELECT rowid, %1$s FROM live.agent_events WHERE rowid > ? ORDER BY rowid
                    """.formatted(columns), snapshotMaxRowid);
                if (liveTrims) {
                    update(target, """
                        INSERT OR REPLACE INTO main.event_payload_trims
                        SELECT t.* FROM live.event_payload_trims t
                          JOIN live.agent_events e ON e.id = t.event_id WHERE e.rowid > ?
                        """, snapshotMaxRowid);
                }
                report.put("rowsAddedSinceSnapshot", added);
                report.put("dirtyRowsReplayed", replayDirty(target, eventColumns, liveTrims));
                copyOtherTables(target, original, source);
                // Counts alone miss a different event at a reused rowid. The full-text index
                // also depends on each event retaining its rowid.
                if (SqliteFiles.longValue(target, """
                    SELECT EXISTS (
                      SELECT 1 FROM live.agent_events l
                      LEFT JOIN main.agent_events m ON m.rowid = l.rowid
                      WHERE m.id IS NOT l.id)
                    """) != 0
                        || SqliteFiles.longValue(target, "SELECT count(*) FROM live.agent_events")
                                != SqliteFiles.longValue(target, "SELECT count(*) FROM main.agent_events")) {
                    throw new IllegalStateException("Merged database does not match live events. Refusing to swap.");
                }
                lastChange = SqliteFiles.longValue(target, "SELECT coalesce(max(seq), 0) FROM live.rebuild_dirty_rows");
                SqliteFiles.execute(target, "COMMIT");
            } catch (SQLException | RuntimeException failure) {
                try {
                    SqliteFiles.execute(target, "ROLLBACK");
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
            List<String> integrity = SqliteFiles.strings(target, "PRAGMA integrity_check");
            long foreignKeys =
                    SqliteFiles.strings(target, "PRAGMA foreign_key_check").size();
            long events = SqliteFiles.longValue(target, "SELECT count(*) FROM agent_events");
            long indexed = SqliteFiles.longValue(target, "SELECT count(*) FROM event_fts");
            report.put("integrityCheck", integrity);
            report.put("foreignKeyViolations", foreignKeys);
            report.put("events", events);
            if (!integrity.equals(List.of("ok"))
                    || foreignKeys != 0
                    || events != indexed
                    || SqliteFiles.longValue(target, """
                        SELECT EXISTS (SELECT rowid FROM main.agent_events EXCEPT SELECT rowid FROM main.event_fts)
                        """) != 0) {
                throw new IllegalStateException("The merged database failed its checks. Refusing to swap.");
            }
            if (SqliteFiles.longValue(target, "PRAGMA live.data_version") != liveVersion) {
                throw new IllegalStateException("Live database changed during verification. Refusing to swap.");
            }
            SqliteFiles.execute(target, "DETACH DATABASE live");

            return lastChange;
        }
    }

    private static void compareLocked(Connection guard, Path rebuilt, long lastChange) throws SQLException {
        // Only the closed, checkpointed rebuild is immutable. Never write to the old inode.
        try (PreparedStatement attach = guard.prepareStatement("ATTACH DATABASE ? AS merged")) {
            attach.setString(1, rebuilt.toUri().toASCIIString() + "?mode=ro&immutable=1");
            attach.execute();
        }
        if (SqliteFiles.longValue(guard, """
            SELECT count(*) FROM main.sqlite_master WHERE type = 'trigger' AND tbl_name = 'agent_events'
              AND name IN ('rebuild_dirty_au', 'rebuild_dirty_ad')
            """) != 2) {
            throw new IllegalStateException("Missing live dirty-log trigger. Refusing to swap.");
        }
        List<String> columns = SqliteFiles.strings(guard, "SELECT name FROM pragma_table_info('agent_events')");
        String differences =
                columns.stream().map(TrimmedRebuildCutover::columnDiffers).collect(Collectors.joining(" OR "));
        if (lastChange != SqliteFiles.longValue(guard, "SELECT coalesce(max(seq), 0) FROM main.rebuild_dirty_rows")
                || SqliteFiles.longValue(guard, "SELECT count(*) FROM main.agent_events")
                        != SqliteFiles.longValue(guard, "SELECT count(*) FROM merged.agent_events")
                || SqliteFiles.longValue(guard, """
                    SELECT EXISTS (
                      SELECT 1 FROM main.agent_events l
                      LEFT JOIN merged.agent_events m ON m.rowid = l.rowid
                      WHERE m.rowid IS NULL OR %s)
                    """.formatted(differences)) != 0) {
            throw new IllegalStateException("Merged database does not match live events. Refusing to swap.");
        }
        // The rebuild can add trims, but every trim from the live database must survive.
        if (SqliteFiles.tableExists(guard, "main", "event_payload_trims") && SqliteFiles.longValue(guard, """
            SELECT EXISTS (SELECT * FROM main.event_payload_trims
                           EXCEPT SELECT * FROM merged.event_payload_trims)
            """) != 0) {
            throw new IllegalStateException("Missing or changed live trim record. Refusing to swap.");
        }
        for (var table : RebuildTables.compare(guard, "main", "merged").entrySet()) {
            if (table.getValue() != 0) {
                throw new IllegalStateException(
                        "Live table differs from its copy: " + table.getKey() + ". Refusing to swap.");
            }
        }
    }

    private static String columnDiffers(String column) {
        String name = SqliteFiles.quote(column);
        String different = "l." + name + " IS NOT m." + name;
        if (!RebuildVerification.PAYLOAD_COLUMNS.contains(column)) {
            return different;
        }
        // A metadata deduplication cannot excuse a change to the event text, for example.
        String dedup = column.equals("metadata_json") ? "json_array_length(t.clips_json, '$.dedups') > 0 OR " : "";

        return """
            (%s AND NOT EXISTS (
              SELECT 1 FROM merged.event_payload_trims t WHERE t.event_id = l.id
                AND (%s EXISTS (SELECT 1 FROM json_each(t.clips_json, '$.clips') c
                                WHERE json_extract(c.value, '$.column') = '%s'))))
            """.formatted(different, dedup, column);
    }

    private long replayDirty(Connection target, List<String> eventColumns, boolean liveTrims) throws SQLException {
        String columns = String.join(", ", eventColumns);
        long after = DirtyLogSnapshot.replayAfter(target);
        List<String> ids = new ArrayList<>(new LinkedHashSet<>(SqliteFiles.strings(
                target, "SELECT event_id FROM live." + DIRTY_TABLE + " WHERE seq > ? ORDER BY seq", after)));
        String assignments =
                eventColumns.stream().map(column -> column + " = l." + column).collect(Collectors.joining(", "));
        for (String id : ids) {
            update(target, "DELETE FROM main.event_payload_trims WHERE event_id = ?", id);
            boolean inLive =
                    SqliteFiles.longValue(target, "SELECT count(*) FROM live.agent_events WHERE id = ?", id) > 0;
            if (!inLive) {
                update(target, "DELETE FROM main.agent_events WHERE id = ?", id);
                continue;
            }
            long changed = update(target, """
                UPDATE main.agent_events SET %s
                  FROM (SELECT * FROM live.agent_events WHERE id = ?) AS l
                 WHERE main.agent_events.id = l.id
                """.formatted(assignments), id);
            if (changed == 0) {
                update(target, """
                    INSERT INTO main.agent_events (rowid, %1$s)
                    SELECT rowid, %1$s FROM live.agent_events WHERE id = ?
                    """.formatted(columns), id);
            }
            if (liveTrims) {
                update(target, """
                    INSERT OR REPLACE INTO main.event_payload_trims
                    SELECT * FROM live.event_payload_trims WHERE event_id = ?
                    """, id);
            }
        }

        return ids.size();
    }

    private void copyOtherTables(Connection target, RebuildTables original, RebuildTables source) throws SQLException {
        var added = source.schema().stream()
                .filter(d -> !original.schema().contains(d))
                .toList();
        for (var object : added) {
            if (object.type().equals("table")) {
                SqliteFiles.execute(target, object.sql());
            }
        }
        for (String table : source.copied()) {
            String columns = String.join(", ", sameColumns(target, table));
            String quoted = SqliteFiles.quote(table);
            SqliteFiles.execute(target, "DELETE FROM main." + quoted);
            SqliteFiles.execute(
                    target, "INSERT INTO main.%1$s (%2$s) SELECT %2$s FROM live.%1$s".formatted(quoted, columns));
        }
        // Explicit IDs alone do not preserve a high-water mark above the last surviving row.
        if (SqliteFiles.tableExists(target, "main", "sqlite_sequence")) {
            SqliteFiles.execute(target, "DELETE FROM main.sqlite_sequence");
            SqliteFiles.execute(target, "INSERT INTO main.sqlite_sequence " + source.sequences());
        }
        // A new unique index may only be valid on the current rows.
        for (var object : added) {
            if (object.type().equals("index") || object.type().equals("view")) {
                SqliteFiles.execute(target, object.sql());
            }
        }
        source.restoreTriggers(target);
        report.put("tablesCopied", source.copied());
        report.put(
                "schemaObjectsAdded",
                added.stream().map(RebuildTables.Definition::name).toList());
    }

    /** The shared column list, refusing a schema drift between the two databases. */
    private static List<String> sameColumns(Connection target, String table) throws SQLException {
        List<String> main = SqliteFiles.strings(target, "SELECT name FROM pragma_table_info(?, 'main')", table);
        List<String> live = SqliteFiles.strings(target, "SELECT name FROM pragma_table_info(?, 'live')", table);
        if (!main.equals(live)) {
            throw new IllegalStateException("Column mismatch for " + table + ": " + main + " vs " + live);
        }

        return main.stream().map(SqliteFiles::quote).toList();
    }

    private static long update(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }

            return statement.executeUpdate();
        }
    }

    private static void requireEmpty(Path database, String suffix) throws IOException {
        Path sidecar = Path.of(database + suffix);
        if (Files.exists(sidecar) && Files.size(sidecar) > 0) {
            throw new IllegalStateException("Non-empty " + sidecar + ". Refusing to swap.");
        }
    }

    private static void deleteSidecars(Path database) throws IOException {
        requireEmpty(database, "-journal");
        requireEmpty(database, "-wal");
        Files.deleteIfExists(Path.of(database + "-journal"));
        Files.deleteIfExists(Path.of(database + "-wal"));
        Files.deleteIfExists(Path.of(database + "-shm"));
    }
}
