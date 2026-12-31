package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.SbaAgenticApplication;
import dev.nathan.sbaagentic.recording.ToolOutputMaintenance;
import dev.nathan.sbaagentic.recording.internal.application.ToolOutputRetentionJob;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.test.util.ReflectionTestUtils;

/** The offline rebuild and its guarded cutover, end to end on small fixture databases. */
class TrimmedRebuildTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");
    private static final String OLD = "2026-11-01T10:00:00Z";
    private static final String OUTPUT = ("build log line with \"quotes\" é 😀\n").repeat(300);

    @TempDir
    static Path schemaDir;

    @BeforeAll
    static void initializeRecorder() {
        startRecorder(schemaDir.resolve("server.db"), "");
    }

    static void startRecorder(Path database, String extension) {
        startRecorder(database, extension, false);
    }

    private static void startRecorder(Path database, String extension, boolean optional) {
        // Only enable providers on a fresh, empty ledger. There is nothing to embed.
        try (var app = new SpringApplicationBuilder(SbaAgenticApplication.class)
                .run(
                        "--server.port=0",
                        "--server.address=127.0.0.1",
                        "--spring.datasource.url=jdbc:sqlite:" + database,
                        "--sba.local-ai.enabled=false",
                        "--sba.memory.embedding.enabled=" + optional,
                        "--sba.memory.embedding.base-url=http://127.0.0.1:1",
                        "--sba.ingestion.command-retention.full.enabled=" + optional,
                        "--sba.broadcasts.local-ref.enabled=" + optional,
                        "--sba.retention.tool-output.enabled=" + optional,
                        "--sba.retention.tool-output.transcript-roots[0]=" + database.resolveSibling("empty"),
                        "--sba.memory.vector.sqlite-vec-path=" + extension,
                        "--sba.editor.enabled=false",
                        "--logging.level.root=ERROR")) {
            // Run the scheduled work now, including jobs whose first tick follows ApplicationReady.
            ReflectionTestUtils.invokeMethod(app.getBean("spawnedLinkRecovery"), "reconcilePage");
            ReflectionTestUtils.invokeMethod(app.getBean("eventBroadcaster"), "heartbeat");
            app.getBean(EventFtsIndex.class).runBackfill();
            app.getBean(CommandPayloadStore.class).sweep();
            app.getBean(ToolOutputRetentionJob.class).runOnce();
            if (optional) {
                ReflectionTestUtils.invokeMethod(app.getBean("eventEmbeddingProjection"), "drain");
            }
        }
    }

    @TempDir
    Path dir;

    private Path live;
    private Path transcriptRoot;

    @BeforeEach
    void liveDatabase() throws Exception {
        transcriptRoot = Files.createDirectories(dir.resolve("claude-projects/-repo"));
        Path transcript = transcriptRoot.resolve("s1.jsonl");
        Files.writeString(
                transcript,
                JSON.writeValueAsString(Map.of(
                                "type",
                                "user",
                                "message",
                                Map.of("content", List.of(Map.of("tool_use_id", "toolu_01A", "content", OUTPUT)))))
                        + "\n");
        live = Files.createDirectories(dir.resolve("data")).resolve("recorder.db");
        Files.copy(schemaDir.resolve("server.db"), live);
        populate(transcript);
    }

    private void populate(Path transcript) throws Exception {
        try (Connection connection = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(connection, "PRAGMA journal_mode = WAL");
            SqliteFiles.execute(connection, """
                INSERT INTO agent_sessions (id, source, client_session_id, title, started_at, last_seen_at)
                VALUES ('s1', 'claude', 's1', 'Fixture', '2026-11-01T10:00:00Z', '2026-12-13T10:00:00Z')
                """);
            String output = JSON.writeValueAsString(Map.of("stdout", OUTPUT, "exit_code", 0));
            String input = "{\"command\":\"make\"}";
            insert(
                    connection,
                    "e1",
                    "PostToolUse",
                    OUTPUT,
                    input,
                    output,
                    "{\"transcript_path\":\"" + transcript + "\",\"tool_use_id\":\"toolu_01A\","
                            + "\"rawHook\":{\"tool_input\":" + input + ",\"tool_response\":" + output + "}}",
                    OLD);
            insert(connection, "e2", "Decision", OUTPUT, null, null, "{\"kind\":\"decision\"}", OLD);
            insert(
                    connection,
                    "e3",
                    "PostToolUse",
                    "short",
                    input,
                    "\"ok\"",
                    "{\"rawHook\":{\"tool_input\":" + input + "}}",
                    OLD);
            insert(
                    connection,
                    "e4",
                    "PostToolUse",
                    OUTPUT,
                    input,
                    output,
                    "{\"transcript_path\":\"" + transcript + "\",\"tool_use_id\":\"toolu_01A\"}",
                    "2026-12-12T10:00:00Z");
            SqliteFiles.execute(connection, "UPDATE agent_sessions SET summary = 'Session summary' WHERE id = 's1'");
            SqliteFiles.execute(connection, """
                INSERT INTO memory_embeddings
                VALUES ('event', 'e2', 'nomic-embed-text', 768, zeroblob(3072), 'one', '2026-12-01T10:00:00Z'),
                       ('session_summary', 's1', 'nomic-embed-text', 768, zeroblob(3072), 'two', '2026-12-01T10:00:00Z')
                """);
            SqliteFiles.execute(connection, """
                INSERT INTO project_broadcasts
                    (id, project_scope, broadcast_key, kind, message, severity, source, created_at, updated_at)
                VALUES ('b1', '/fixture', 'test', 'hazard', 'Do not restart', 'info', 'claude',
                        '2026-12-01T10:00:00Z', '2026-12-01T10:00:00Z')
                """);
            SqliteFiles.execute(connection, "PRAGMA wal_checkpoint(TRUNCATE)");
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void refusesDefaultRecorderFilesEvenThroughLinks() throws Exception {
        Path home = Files.createDirectories(dir.resolve("home"));
        String oldHome = System.setProperty("user.home", home.toString());
        try {
            for (String name :
                    List.of(".local/share/black-box/black-box.db", ".local/share/sba-agentic/sba-agentic.db")) {
                Path recorder = home.resolve(name);
                Files.createDirectories(recorder.getParent());
                Files.copy(live, recorder);
                Path snapshot = Files.createSymbolicLink(dir.resolve(recorder.getFileName()), recorder);
                assertThatThrownBy(() -> TrimmedRebuild.run(options(snapshot, null, false), quiet()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("Refusing the live recorder");
            }
        } finally {
            System.setProperty("user.home", oldHome);
        }
    }

    @Test
    void cutoverRefusesReadableRebuildsBeforeItStopsTheService() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
        TrimmedRebuildCutover.installDirtyLog(live);
        Path snapshot = Files.copy(live, dir.resolve("input.db"));
        Path rebuilt = live.resolveSibling("recorder.rebuilt.db");
        Map<String, Object> report = TrimmedRebuild.run(options(snapshot, rebuilt, true), quiet());
        Files.setPosixFilePermissions(rebuilt, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        var service = new FakeService();
        var cutover = new TrimmedRebuildCutover.Options(
                live, rebuilt, (String) report.get("buildId"), Clock.fixed(NOW, ZoneOffset.UTC));

        assertThatThrownBy(() -> TrimmedRebuildCutover.run(cutover, service, quiet()))
                .hasMessageContaining("owner-only");
        assertThat(service.calls).isEmpty();
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void refusesTheConfiguredRecorderThroughAnAlias() throws Exception {
        Path database = Files.copy(live, dir.resolve("live database.db"));
        Path alias = Files.createSymbolicLink(dir.resolve("alias.db"), database);
        String key = "spring.datasource.url";
        String before = System.getProperty(key);
        try {
            for (String url : List.of(
                    "jdbc:sqlite:" + database,
                    "jdbc:sqlite:" + database.toUri() + "?mode=ro",
                    "jdbc:sqlite:file:" + database,
                    "jdbc:sqlite:file://localhost" + database.toUri().getRawPath(),
                    "jdbc:sqlite:file://localhost" + database + "?mode=ro")) {
                System.setProperty(key, url);
                assertThatThrownBy(() -> TrimmedRebuild.run(options(alias, null, false), quiet()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("Refusing the live recorder");
            }
            assertThat(TrimmedRebuild.run(options(live, null, false), quiet())).containsEntry("ok", true);

            for (String url : List.of(
                    "jdbc:sqlite:file:/bad%zz",
                    "jdbc:sqlite:file://localhost",
                    "jdbc:sqlite:file://elsewhere.invalid/db",
                    "jdbc:sqlite:file:/bad#fragment",
                    "invalid-address")) {
                System.setProperty(key, url);
                assertThatThrownBy(() -> TrimmedRebuild.run(options(alias, null, false), quiet()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("Cannot parse the configured SQLite database address")
                        .hasMessageNotContaining(url);
            }
        } finally {
            if (before == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, before);
            }
        }
    }

    @Test
    void refusesDanglingOutputBeforeReadingTheSnapshot() throws Exception {
        Path unreadable = Files.writeString(dir.resolve("invalid.db"), "invalid database");
        Path output = Files.createSymbolicLink(dir.resolve("output.db"), dir.resolve("missing.db"));
        assertThatThrownBy(() -> TrimmedRebuild.run(options(unreadable, output, true), quiet()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--output");
        assertThat(Files.isSymbolicLink(output)).isTrue();
        assertThat(dir.resolve("work")).doesNotExist();
    }

    @Test
    void blankOverridesDoNotHideTheConfiguredRecorder() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
        Path log = dir.resolve("refusal.log");
        for (List<String> flags : List.of(List.<String>of(), List.of("-Dspring.datasource.url= "))) {
            var args = new ArrayList<>(flags);
            args.addAll(List.of(
                    "dev.nathan.sbaagentic.SbaAgenticApplication",
                    "rebuild-trimmed",
                    "--snapshot=" + live,
                    "--threads=2",
                    "--transcript-root=" + dir.resolve("claude-projects")));

            int exit = runChild(log, args.toArray(String[]::new));
            assertThat(exit).as(Files.readString(log)).isEqualTo(64);
            assertThat(Files.readString(log)).contains("Refusing the live recorder");
        }
    }

    @Test
    void workingCopyIsPrivateDuringTrimmingAndRemovedWhenOutputCreationFails() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
        Path snapshot = Files.copy(live, dir.resolve("snapshot.db"));
        Files.setPosixFilePermissions(snapshot, PosixFilePermissions.fromString("rw-r--r--"));
        Path output = dir.resolve("missing/output.db");
        Path work = dir.resolve("work");
        var modes = new AtomicReference<String>();
        var progress = new PrintStream(java.io.OutputStream.nullOutputStream()) {
            @Override
            public PrintStream printf(String format, Object... args) {
                if (format.startsWith("trim:")) {
                    try {
                        modes.set(PosixFilePermissions.toString(Files.getPosixFilePermissions(work)) + " "
                                + PosixFilePermissions.toString(
                                        Files.getPosixFilePermissions(work.resolve("work.db"))));
                    } catch (IOException ex) {
                        throw new java.io.UncheckedIOException(ex);
                    }
                }

                return this;
            }
        };

        assertThatThrownBy(() -> TrimmedRebuild.run(options(snapshot, output, true), progress))
                .isInstanceOf(java.nio.file.NoSuchFileException.class);
        assertThat(modes.get()).isEqualTo("rwx------ rw-------");
        assertThat(work).doesNotExist();
        assertThat(snapshot).exists();
    }

    @Test
    void cloneIsPrivateEvenWithAPermissiveUmask() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
        Path snapshot = Files.copy(live, dir.resolve("snapshot.db"));
        Files.setPosixFilePermissions(snapshot, PosixFilePermissions.fromString("rw-r--r--"));
        Path target = dir.resolve("work.db");
        Path log = dir.resolve("clone.log");

        int exit = runChild(log, CloneFixture.class.getName(), snapshot.toString(), target.toString());
        assertThat(exit).as(Files.readString(log)).isZero();
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(target)))
                .isEqualTo("rw-------");
    }

    public static class CloneFixture {
        public static void main(String[] args) throws IOException {
            SqliteFiles.cloneFile(Path.of(args[0]), Path.of(args[1]));
        }
    }

    private int runChild(Path log, String... args) throws Exception {
        return runChild(log, true, args);
    }

    private int runChild(Path log, boolean configured, String... args) throws Exception {
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(path -> Path.of(path).toAbsolutePath().toString())
                .collect(Collectors.joining(File.pathSeparator));
        // Set the child's umask explicitly. A restrictive developer umask can hide a missing mode.
        var builder = new ProcessBuilder(
                "/bin/sh",
                "-c",
                "umask 022; : > probe; exec \"$@\"",
                "fixture",
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:ActiveProcessorCount=2",
                "-Duser.home=" + dir,
                "-Djava.io.tmpdir=" + dir,
                "-cp",
                classpath);
        builder.command().addAll(List.of(args));
        builder.environment().clear();
        builder.environment().put("HOME", dir.toString());
        builder.environment().put("PATH", "/usr/bin:/bin");
        builder.environment().put("SPRING_DATASOURCE_URL", "");
        if (configured) {
            builder.environment().put("SBA_DATASOURCE_URL", "jdbc:sqlite:" + live);
        }
        Process child = builder.directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            assertThat(child.waitFor(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly().waitFor();
            }
        }
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("probe"))))
                .isEqualTo("rw-r--r--");

        return child.exitValue();
    }

    @Test
    void rebuiltDatabaseAndReportStayPrivate() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
        Path snapshot = Files.copy(live, dir.resolve("sba-agentic.db"));
        Path rebuilt = dir.resolve("output.db");
        Path log = dir.resolve("maintenance.log");
        int exit = runChild(
                log,
                "dev.nathan.sbaagentic.SbaAgenticApplication",
                "rebuild-trimmed",
                "--snapshot=" + snapshot.getFileName(),
                "--output=" + rebuilt,
                "--apply",
                "--threads=2",
                "--transcript-root=" + dir.resolve("claude-projects"));
        assertThat(exit).as(Files.readString(log)).isZero();
        assertThat(dir.resolve("output.db.work")).doesNotExist();

        try (Connection connection = SqliteFiles.openWritable(rebuilt)) {
            SqliteFiles.execute(connection, "BEGIN IMMEDIATE");
            for (String suffix : List.of("", ".report.json", "-wal", "-shm")) {
                Path file = Path.of(rebuilt + suffix);
                assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
                        .as(file.getFileName().toString())
                        .isEqualTo("rw-------");
            }
        }
    }

    @Test
    void rebuildTrimsVerifiesAndCutsOverWithChangesSinceTheSnapshot() throws Exception {
        TrimmedRebuildCutover.installDirtyLog(live);
        try (Connection db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, "UPDATE agent_events SET recorded_project = '/first/', project_key = '/first'");
        }
        Path snapshot = dir.resolve("snapshot.db");
        Files.copy(live, snapshot);
        try (Connection connection = SqliteFiles.openWritable(live)) {
            insert(connection, "e5", "PostToolUse", "after the snapshot", null, null, "{}", "2026-12-13T11:00:00Z");
            SqliteFiles.execute(connection, "UPDATE agent_events SET text = 'edited later' WHERE id = 'e3'");
            SqliteFiles.execute(connection, "UPDATE agent_events SET project_key = '/second' WHERE id = 'e5'");
            SqliteFiles.execute(connection, "DELETE FROM agent_events WHERE id = 'e4'");
            SqliteFiles.execute(connection, """
                INSERT INTO project_aliases (id, alias_key, canonical_key, source, created_at)
                VALUES ('a1', '/x', '/y', 'test', '2026-12-13T11:00:00Z')
                """);
        }
        Path rebuilt = live.resolveSibling("recorder.rebuilt.db");

        Map<String, Object> report = TrimmedRebuild.run(options(snapshot, rebuilt, true), quiet());

        assertThat(report.get("ok")).as(JSON.writeValueAsString(report)).isEqualTo(true);
        assertThat(report.get("verdicts")).isEqualTo(Map.of("TRIMMED", 2L));
        @SuppressWarnings("unchecked")
        var verification = (Map<String, Object>) report.get("verification");
        assertThat(verification).containsKeys("rowidsPreserved", "untrimmedRowsIdentical", "sampledRestores");

        var service = new FakeService();
        var cutover = new TrimmedRebuildCutover.Options(
                live, rebuilt, (String) report.get("buildId"), Clock.fixed(NOW, ZoneOffset.UTC));
        Map<String, Object> swapped = TrimmedRebuildCutover.run(cutover, service, quiet());

        assertThat(swapped.get("ok")).isEqualTo(true);
        assertThat(service.calls).containsExactly("stop", "holds", "holds", "start", "verify");
        assertThat(Path.of((String) swapped.get("previousDatabase"))).exists();
        assertThat(rebuilt).doesNotExist();
        try (Connection connection = SqliteFiles.openWritable(live)) {
            assertThat(SqliteFiles.strings(connection, "SELECT id FROM agent_events ORDER BY rowid"))
                    .containsExactly("e1", "e2", "e3", "e5");
            assertThat(SqliteFiles.strings(connection, "SELECT project_key FROM agent_events ORDER BY rowid"))
                    .containsExactly("/first", "/first", "/first", "/second");
            assertThat(SqliteFiles.stringValue(connection, "SELECT recorded_project FROM agent_events WHERE id = 'e1'"))
                    .isEqualTo("/first/");
            assertThat(SqliteFiles.strings(connection, "SELECT event_id FROM event_payload_trims"))
                    .containsExactly("e1");
            assertThat(SqliteFiles.stringValue(connection, "SELECT text FROM agent_events WHERE id = 'e2'"))
                    .isEqualTo(OUTPUT);
            assertThat(SqliteFiles.stringValue(connection, "SELECT text FROM agent_events WHERE id = 'e3'"))
                    .isEqualTo("edited later");
            assertThat(SqliteFiles.stringValue(connection, "SELECT text FROM agent_events WHERE id = 'e1'"))
                    .contains("…[trimmed ");
            assertThat(SqliteFiles.longValue(connection, "SELECT count(*) FROM project_aliases"))
                    .isEqualTo(1);
            assertThat(SqliteFiles.longValue(connection, "SELECT count(*) FROM event_fts"))
                    .isEqualTo(4);
            assertThat(SqliteFiles.strings(connection, "PRAGMA integrity_check"))
                    .containsExactly("ok");
            assertThat(SqliteFiles.tableExists(connection, "main", TrimmedRebuildCutover.DIRTY_TABLE))
                    .isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void writerDuringRebuildIsNotSkippedAtCutover(boolean separateSnapshot) throws Exception {
        TrimmedRebuildCutover.installDirtyLog(live);
        try (Connection db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, "UPDATE agent_events SET project_key = '/first'");
        }
        // Also simulate an undeclared writer using the input itself after the comparison has closed.
        Path input = separateSnapshot ? Files.copy(live, dir.resolve("snapshot.db")) : live;
        Path rebuilt = live.resolveSibling("rebuilt.db");
        var progress = new PrintStream(java.io.OutputStream.nullOutputStream()) {
            @Override
            public void println(String line) {
                if ("verify: integrity_check".equals(line)) {
                    try (Connection writer = SqliteFiles.openWritable(live)) {
                        insert(writer, "late", "Decision", "written during rebuild", null, null, "{}", NOW.toString());
                        SqliteFiles.execute(
                                writer, "UPDATE agent_events SET text='changed after snapshot' WHERE id='e1'");
                    } catch (SQLException ex) {
                        throw new AssertionError(ex);
                    }
                }
            }
        };
        var report = TrimmedRebuild.run(options(input, rebuilt, true), progress);
        assertThat(report).containsEntry("snapshotMaxRowid", 4L);
        var opts = new TrimmedRebuildCutover.Options(
                live, rebuilt, (String) report.get("buildId"), Clock.fixed(NOW, ZoneOffset.UTC));
        var swapped = TrimmedRebuildCutover.run(opts, new FakeService(), quiet());
        assertThat(swapped).containsEntry("rowsAddedSinceSnapshot", 1L);
        assertThat(swapped).containsEntry("dirtyRowsReplayed", 1L);
        try (Connection db = SqliteFiles.openImmutable(live)) {
            assertThat(SqliteFiles.stringValue(db, "SELECT text FROM agent_events WHERE id='e1'"))
                    .isEqualTo("changed after snapshot");
            assertThat(SqliteFiles.stringValue(db, "SELECT text FROM agent_events WHERE id = 'late'"))
                    .isEqualTo("written during rebuild");
        }
    }

    @Test
    void defaultDatabaseIsRefusedByIdentityAndCopiesWithItsNameStillWork() throws Exception {
        Path db = Files.copy(live, dir.resolve("sba-agentic.db"));
        Path alias = Files.createLink(dir.resolve("alias.db"), db);
        Path copy = Files.copy(db, Files.createDirectory(dir.resolve("backup")).resolve(db.getFileName()));
        Path log = dir.resolve("default.log");
        for (Path input : List.of(db, alias, copy)) {
            int exit = runChild(
                    log,
                    false,
                    "dev.nathan.sbaagentic.SbaAgenticApplication",
                    "rebuild-trimmed",
                    "--snapshot=" + dir.relativize(input),
                    "--threads=2",
                    "--transcript-root=" + dir.resolve("claude-projects"));
            assertThat(exit).as(Files.readString(log)).isEqualTo(input.equals(copy) ? 0 : 64);
            if (!input.equals(copy)) assertThat(Files.readString(log)).contains("Refusing the live recorder");
        }
    }

    @Test
    void equalEventCountsCannotHideAMissingLiveEvent() throws Exception {
        var cutover = preparedCutover();
        try (Connection db = SqliteFiles.openWritable(cutover.rebuilt())) {
            SqliteFiles.execute(db, "UPDATE agent_events SET id = 'different' WHERE id = 'e3'");
        }
        var service = new FakeService();
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(cutover, service, quiet()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("live events");
        assertThat(service.calls).endsWith("start");
        try (Connection db = SqliteFiles.openImmutable(live)) {
            assertThat(SqliteFiles.strings(db, "SELECT id FROM agent_events ORDER BY rowid"))
                    .containsExactly("e1", "e2", "e3", "e4");
        }
    }

    @Test
    void aNewFileHolderAfterTheMergeStopsTheSwap() throws Exception {
        var cutover = preparedCutover();
        var service = new FakeService() {
            @Override
            public boolean holdsFile(Path database) {
                boolean late = calls.contains("holds");
                super.holdsFile(database);

                return late;
            }
        };
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(cutover, service, quiet()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("holds");
        assertThat(service.calls).endsWith("start");
        assertThat(cutover.rebuilt()).isRegularFile();
    }

    @Test
    void shortLivedWriterAfterTheMergeCannotLoseAnEvent() throws Exception {
        var opts = preparedCutover();
        var service = new FakeService() {
            @Override
            public boolean holdsFile(Path path) {
                if (calls.contains("holds")) {
                    try (Connection db = SqliteFiles.openWritable(live)) {
                        insert(db, "late", "Decision", "after merge", null, null, "{}", NOW.toString());
                    } catch (SQLException ex) {
                        throw new AssertionError(ex);
                    }
                }

                return super.holdsFile(path);
            }
        };
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, service, quiet()))
                .hasMessageContaining("live");
        try (Connection db = SqliteFiles.openWritable(live)) {
            assertThat(SqliteFiles.longValue(db, "SELECT count(*) FROM agent_events WHERE id = 'late'"))
                    .isEqualTo(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"createLink", "move"})
    void sqliteExcludesWritersThroughReplacement(String operation) throws Exception {
        var opts = preparedCutover();
        var blocked = new ArrayList<String>();
        try (var files = mockStatic(Files.class, call -> {
            if (call.getMethod().getName().equals(operation)
                    && live.equals(call.getArgument(1))
                    && !call.getArgument(0).toString().contains(".cutover-lock-")) {
                try (Connection writer = SqliteFiles.openWritable(live)) {
                    SqliteFiles.execute(writer, "PRAGMA busy_timeout = 0");
                    insert(writer, "late", "Decision", "in the gap", null, null, "{}", NOW.toString());
                } catch (SQLException busy) {
                    assertThat(busy.getMessage()).contains("SQLITE_BUSY");
                    blocked.add(operation);
                }
            }

            return call.callRealMethod();
        })) {
            var result = TrimmedRebuildCutover.run(opts, new FakeService(), quiet());
            assertThat(result).containsEntry("ok", true);
        }
        assertThat(blocked).containsExactly(operation);
        for (String suffix : List.of("-wal", "-shm", "-journal")) {
            assertThat(Path.of(live + suffix)).doesNotExist();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nonemptyJournalIsNeverDiscarded(boolean atLive) throws Exception {
        var opts = preparedCutover();
        Path journal = Files.writeString(Path.of((atLive ? live : opts.rebuilt()) + "-journal"), "pending");
        var service = new FakeService();
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, service, quiet()))
                .hasMessageContaining("journal");
        assertThat(Files.readString(journal)).isEqualTo("pending");
        assertThat(service.calls).doesNotContain("verify");
    }

    @Test
    void serverCannotStartOnEitherFileDuringCutover() throws Exception {
        var options = preparedCutover();
        var alias = Files.createLink(dir.resolve("other-name.db"), options.rebuilt());
        var service = new FakeService() {
            @Override
            public boolean holdsFile(Path path) {
                if (calls.contains("holds")) {
                    deniedStart(live);
                    deniedStart(alias);
                }

                return super.holdsFile(path);
            }

            @Override
            public void start() {
                try (var ignored = SqliteServerLock.start("jdbc:sqlite:" + live, message -> {
                    throw new AssertionError(message);
                })) {
                    super.start();
                }
            }
        };

        assertThat(TrimmedRebuildCutover.run(options, service, quiet())).containsEntry("serviceVerified", true);
        assertThat(Files.isSameFile(live, alias)).isTrue();
    }

    private void deniedStart(Path database) {
        try {
            var output = dir.resolve("denied.log");
            var command = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-XX:ActiveProcessorCount=1",
                    "-Duser.home=" + dir,
                    "-Djava.io.tmpdir=" + dir,
                    "-cp",
                    System.getProperty("java.class.path"),
                    SbaAgenticApplication.class.getName(),
                    "--spring.profiles.active=offline",
                    "--server.port=0",
                    "--server.address=127.0.0.1",
                    "--spring.datasource.url=jdbc:sqlite:" + database);
            command.environment().clear();
            var contender = command.redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            try {
                assertThat(contender.waitFor(12, TimeUnit.SECONDS))
                        .as(Files.readString(output))
                        .isTrue();
                assertThat(contender.exitValue()).isNotZero();
                assertThat(Files.readString(output))
                        .contains("PID " + ProcessHandle.current().pid())
                        .contains("Retry after it closes", "SBA_DATASOURCE_URL");
            } finally {
                contender.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        } catch (IOException | InterruptedException failure) {
            throw new AssertionError(failure);
        }
    }

    @Test
    void rejectedSwapCanRetryWithTheSameRebuildAndMoreEvents() throws Exception {
        var opts = preparedCutover();
        var kept = Files.writeString(live.resolveSibling("recorder.db.pre-trim-20261213T120000Z"), "older");
        try (Connection db = SqliteFiles.openWritable(live)) {
            insert(db, "late", "Decision", "first", null, null, "{}", NOW.toString());
        }
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, new FakeService(), quiet()))
                .isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
        Files.delete(kept);
        try (Connection db = SqliteFiles.openWritable(live)) {
            insert(db, "later", "Decision", "second", null, null, "{}", NOW.toString());
        }
        assertThat(TrimmedRebuildCutover.run(opts, new FakeService(), quiet())).containsEntry("ok", true);
        try (Connection db = SqliteFiles.openImmutable(live)) {
            assertThat(SqliteFiles.strings(db, "SELECT id FROM agent_events ORDER BY rowid"))
                    .containsExactly("e1", "e2", "e3", "e4", "late", "later");
        }
    }

    @Test
    void unsupportedLinksAreExplainedBeforeStop() throws Exception {
        var opts = preparedCutover();
        var service = new FakeService();
        try (var files = mockStatic(Files.class, call -> {
            if (call.getMethod().getName().equals("createLink")) {
                throw new UnsupportedOperationException("volume");
            }

            return call.callRealMethod();
        })) {
            assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, service, quiet()))
                    .hasMessageContaining("hard links")
                    .hasMessageContaining("volume");
        }
        assertThat(service.calls).isEmpty();
    }

    @Test
    void startFailureCannotHideTheFirstErrorOrBackupPath() throws Exception {
        var opts = preparedCutover();
        var service = new FakeService() {
            private int attempts;

            @Override
            public void start() {
                throw new IllegalStateException("start attempt " + ++attempts);
            }
        };
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, service, quiet()))
                .hasMessageContaining("start attempt 1")
                .hasMessageContaining("start attempt 2")
                .hasMessageContaining("recorder.db.pre-trim-20261213T120000Z");
    }

    @ParameterizedTest
    @ValueSource(strings = {"unlogged", "trigger", "dropped", "other", "index", "trims", "project", "path"})
    void refusesToLoseEditsOrKeepStaleTablesDespiteMatchingEventCounts(String fault) throws Exception {
        var opts = preparedCutover();
        try (Connection db = SqliteFiles.openWritable(live);
                Connection output = SqliteFiles.openWritable(opts.rebuilt())) {
            switch (fault) {
                case "project" ->
                    SqliteFiles.execute(output, "UPDATE agent_events SET project_key='/wrong' WHERE id='e1'");
                case "path" ->
                    SqliteFiles.execute(output, "UPDATE agent_events SET recorded_project='/else' WHERE id='e2'");
                case "unlogged" -> {
                    SqliteFiles.execute(db, "UPDATE agent_events SET text = 'updated' WHERE id = 'e3'");
                    SqliteFiles.execute(db, "DELETE FROM rebuild_dirty_rows");
                }
                case "trigger" -> {
                    SqliteFiles.execute(db, "DROP TRIGGER rebuild_dirty_au");
                    SqliteFiles.execute(db, "UPDATE agent_events SET text = 'changed' WHERE id = 'e1'");
                }
                case "dropped" -> SqliteFiles.execute(db, "DROP TABLE project_aliases");
                case "other" -> SqliteFiles.execute(output, """
                    CREATE TRIGGER drift AFTER INSERT ON agent_sessions BEGIN
                        UPDATE agent_sessions SET title = 'different' WHERE id = new.id;
                    END
                    """);
                case "trims" -> {
                    SqliteFiles.execute(db, ToolOutputTrimSqlStore.TRIMS_DDL);
                    SqliteFiles.execute(db, """
                        INSERT INTO event_payload_trims(event_id, trimmed_at, clips_json)
                        VALUES ('e3', '2026-12-13T11:00:00Z', '[]')
                        """);
                }
                case "index" -> {
                    SqliteFiles.execute(output, "DELETE FROM event_fts WHERE rowid = 2");
                    SqliteFiles.execute(output, "INSERT INTO event_fts(rowid, text) VALUES(9, 'wrong')");
                }
            }
        }
        var service = new FakeService();
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, service, quiet()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Refusing to swap");
        assertThat(service.calls).endsWith("start").doesNotContain("verify");
        assertThat(opts.rebuilt()).isRegularFile();
    }

    @Test
    void closingTheOldLockPreservesTheNewWritersWalForAnotherProcess() throws Exception {
        var opts = preparedCutover();
        var writer = new AtomicReference<Process>();
        var lock = new AtomicReference<Path>();
        try (var sql = mockStatic(SqliteFiles.class, call -> {
                    if (call.getMethod().getName().equals("execute") && "BEGIN EXCLUSIVE".equals(call.getArgument(1))) {
                        Connection db = call.getArgument(0);
                        Path path = Path.of(db.getMetaData().getURL().substring("jdbc:sqlite:".length()));
                        assertThat(path).isNotEqualTo(live);
                        assertThat(Files.isSameFile(path, live)).isTrue();
                        lock.set(path);
                    }

                    return call.callRealMethod();
                });
                var files = mockStatic(Files.class, call -> {
                    Object result = call.callRealMethod();
                    if (call.getMethod().getName().equals("move")
                            && opts.rebuilt().equals(call.getArgument(0))) {
                        Process client = walClient("write");
                        writer.set(client);
                        assertThat(client.inputReader().readLine()).isEqualTo("committed");
                        assertThat(Files.size(Path.of(live + "-wal"))).isPositive();
                    }

                    return result;
                })) {
            TrimmedRebuildCutover.run(opts, new FakeService(), quiet());
            assertThat(lock.get()).doesNotExist();
            assertThat(Path.of(lock.get() + "-wal")).doesNotExist();
            Process reader = walClient("read");
            assertThat(reader.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(reader.exitValue()).isZero();
            assertThat(writer.get().isAlive()).isTrue();
            assertThat(Path.of(live + "-wal")).isNotEmptyFile();
            assertThat(Path.of(live + "-shm")).isRegularFile();
        } finally {
            if (writer.get() != null) {
                writer.get().getOutputStream().close();
                assertThat(writer.get().waitFor(20, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    private Process walClient(String action) throws IOException {
        return new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:ActiveProcessorCount=1",
                        "-cp",
                        System.getProperty("java.class.path"),
                        WalClient.class.getName(),
                        live.toString(),
                        action)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
    }

    public static class WalClient {
        public static void main(String[] args) throws Exception {
            try (Connection db = SqliteFiles.openWritable(Path.of(args[0]))) {
                if (args[1].equals("write")) {
                    assertThat(SqliteFiles.stringValue(db, "PRAGMA journal_mode"))
                            .isEqualTo("wal");
                    SqliteFiles.execute(db, "PRAGMA wal_autocheckpoint = 0");
                    insert(db, "post", "Decision", "after swap", null, null, "{}", NOW.toString());
                    System.out.println("committed");
                    System.in.read();
                } else {
                    assertThat(SqliteFiles.stringValue(db, "SELECT text FROM agent_events WHERE id = 'post'"))
                            .isEqualTo("after swap");
                }
            }
        }
    }

    @Test
    void aFailedProbeUnlinkNamesAndCleansTheFileBeforeStopping() throws Exception {
        var opts = preparedCutover();
        var service = new FakeService();
        var denied = new AtomicReference<Path>();
        try (var files = mockStatic(Files.class, call -> {
            if (call.getMethod().getName().startsWith("delete")
                    && call.getArgument(0).toString().endsWith(".tmp.link")
                    && denied.compareAndSet(null, call.getArgument(0))) {
                throw new java.nio.file.AccessDeniedException(denied.get().toString());
            }

            return call.callRealMethod();
        })) {
            assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, service, quiet()))
                    .hasMessageContaining(".tmp.link")
                    .hasMessageNotContaining("requires hard links");
        }
        assertThat(denied.get()).doesNotExist();
        assertThat(service.calls).isEmpty();
    }

    @Test
    void aFreshRecorderRebuildsTheIndexFromTheMergedEmbeddings() throws Exception {
        var opts = preparedCutover();
        try (Connection db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, "UPDATE memory_embeddings SET content_hash = 'updated' WHERE target_id = 'e2'");
        }
        var report = TrimmedRebuildCutover.run(opts, new FakeService(), quiet());
        assertThat(report.get("ok")).isEqualTo(true);
        try (Connection db = SqliteFiles.openImmutable(live)) {
            assertThat(SqliteFiles.tableExists(db, "main", "event_vector_index_state"))
                    .isFalse();
            assertThat(SqliteFiles.longValue(db, "SELECT count(*) FROM event_payload_trims"))
                    .isEqualTo(2);
            assertThat(SqliteFiles.longValue(db, "SELECT count(*) FROM project_broadcasts"))
                    .isOne();
            assertThat(SqliteFiles.stringValue(db, "SELECT summary FROM agent_sessions WHERE id = 's1'"))
                    .isEqualTo("Session summary");
        }
        startRecorder(live, "");
        try (Connection db = SqliteFiles.openWritable(live)) {
            assertThat(SqliteFiles.strings(db, "SELECT content_hash FROM memory_embeddings ORDER BY target_id"))
                    .containsExactly("updated", "two");
            SqliteFiles.execute(db, "DELETE FROM memory_embeddings WHERE target_id = 'e2'");
            assertThat(SqliteFiles.longValue(db, "SELECT revision FROM event_vector_index_state"))
                    .isOne();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "CREATE VIRTUAL TABLE unknown_data USING fts5(body)",
                "CREATE VIRTUAL TABLE memory_vec USING fts5(body)",
                "CREATE TABLE duplicates (item TEXT)"
            })
    void refusesUnsupportedTablesBeforeStopping(String sql) throws Exception {
        var opts = preparedCutover();
        try (Connection db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, sql);
            if (sql.contains("duplicates")) {
                SqliteFiles.execute(db, "INSERT INTO duplicates VALUES ('same'), ('same')");
            }
        }
        var service = new FakeService();
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, service, quiet()))
                .hasMessageContaining(sql.split("TABLE ")[1].split(" ")[0]);
        assertThat(service.calls).isEmpty();
    }

    @Test
    void lockFailureCleansThePrivateWal() throws Exception {
        var opts = preparedCutover();
        var wal = new AtomicReference<Path>();
        try (var files = mockStatic(SqliteFiles.class, call -> {
            if (call.getMethod().getName().equals("openWritable")
                    && call.getArgument(0).toString().contains(".cutover-lock-")) {
                wal.set(Files.createFile(Path.of(call.getArgument(0) + "-wal")));
                throw new SQLException("lock busy");
            }

            return call.callRealMethod();
        })) {
            assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, new FakeService(), quiet()))
                    .hasMessageContaining("lock busy");
        }
        assertThat(wal.get()).doesNotExist();
    }

    @Test
    void leftoverLockAfterReplacementStillStartsAndVerifies() throws Exception {
        var opts = preparedCutover();
        var service = new FakeService();
        var denied = new AtomicReference<Path>();
        try (var files = mockStatic(Files.class, call -> {
            if (call.getMethod().getName().startsWith("delete")
                    && call.getArgument(0).toString().matches(".*\\.cutover-lock-[0-9a-f-]+")) {
                denied.set(call.getArgument(0));
                throw new java.nio.file.AccessDeniedException(denied.get().toString());
            }

            return call.callRealMethod();
        })) {
            var report = TrimmedRebuildCutover.run(opts, service, quiet());
            assertThat(report).containsEntry("ok", true).containsEntry("serviceVerified", true);
            assertThat(report.get("warning").toString()).contains(denied.get().toString());
            assertThat(Files.isSameFile(denied.get(), Path.of((String) report.get("previousDatabase"))))
                    .isTrue();
        }
        assertThat(service.calls).endsWith("start", "verify");
    }

    @Test
    void copiesOrdinaryTablesWithoutFiringTheirTriggersAndKeepsSequenceHighWater() throws Exception {
        try (Connection db = SqliteFiles.openWritable(live)) {
            // Only a real vec0 index owns shadow tables. Similar ordinary names must survive.
            SqliteFiles.execute(db, "CREATE TABLE memory_vec_rowids (id INTEGER PRIMARY KEY AUTOINCREMENT)");
            SqliteFiles.execute(db, "INSERT INTO memory_vec_rowids VALUES (7)");
            SqliteFiles.execute(db, "CREATE TABLE extra (id INTEGER PRIMARY KEY AUTOINCREMENT, value TEXT)");
            SqliteFiles.execute(db, "INSERT INTO extra(value) VALUES ('before'), ('before')");
            SqliteFiles.execute(db, """
                CREATE TRIGGER audit_event AFTER UPDATE ON agent_events BEGIN
                    INSERT INTO extra(value) VALUES ('side effect');
                END
                """);
            SqliteFiles.execute(db, """
                CREATE TRIGGER extra_written AFTER INSERT ON extra BEGIN
                    UPDATE agent_sessions SET title = 'trigger fired';
                END
                """);
        }
        var opts = preparedCutover();
        try (Connection db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, "DELETE FROM extra WHERE id = 2");
            SqliteFiles.execute(db, "CREATE UNIQUE INDEX by_value ON extra(value)");
            SqliteFiles.execute(db, "INSERT INTO extra VALUES (99, 'after'), (100, 'discard')");
            SqliteFiles.execute(db, "DELETE FROM extra WHERE id = 100");
            SqliteFiles.execute(db, "UPDATE agent_sessions SET title = 'authoritative'");
            SqliteFiles.execute(db, "CREATE TABLE memory_vec_notes (id INTEGER PRIMARY KEY)");
            SqliteFiles.execute(db, "CREATE TABLE event_fts_notes (id INTEGER PRIMARY KEY)");
            SqliteFiles.execute(db, "CREATE TABLE spellings (value TEXT COLLATE NOCASE)");
            SqliteFiles.execute(db, "INSERT INTO spellings VALUES ('Same'), ('same')");
            SqliteFiles.execute(db, "CREATE TABLE later (note TEXT)");
            SqliteFiles.execute(db, "CREATE VIEW latest AS SELECT note FROM later");
            SqliteFiles.execute(db, """
                CREATE TRIGGER agent_events_fts_notes INSTEAD OF DELETE ON latest BEGIN
                    DELETE FROM later;
                END
                """);
            SqliteFiles.execute(db, "INSERT INTO later VALUES ('late')");
        }
        var report = TrimmedRebuildCutover.run(opts, new FakeService(), quiet());
        try (Connection db = SqliteFiles.openWritable(live)) {
            assertThat(SqliteFiles.stringValue(db, "SELECT title FROM agent_sessions WHERE id = 's1'"))
                    .isEqualTo("authoritative");
            assertThat(SqliteFiles.longValue(db, "SELECT id FROM memory_vec_rowids"))
                    .isEqualTo(7);
            assertThat(SqliteFiles.tableExists(db, "main", "memory_vec_notes")).isTrue();
            assertThat(SqliteFiles.tableExists(db, "main", "event_fts_notes")).isTrue();
            assertThat(SqliteFiles.strings(db, "SELECT value FROM spellings"))
                    .containsExactlyInAnyOrder("Same", "same");
            assertThat(SqliteFiles.stringValue(db, "SELECT note FROM latest")).isEqualTo("late");
            SqliteFiles.execute(db, "DELETE FROM latest");
            assertThat(SqliteFiles.longValue(db, "SELECT count(*) FROM later")).isZero();
            assertThat(SqliteFiles.strings(db, "SELECT value FROM extra ORDER BY id"))
                    .containsExactly("before", "after");
            try (Connection original = SqliteFiles.openImmutable(Path.of((String) report.get("previousDatabase")))) {
                String ddl = "SELECT sql FROM sqlite_schema WHERE name = 'extra_written'";
                assertThat(SqliteFiles.stringValue(db, ddl)).isEqualTo(SqliteFiles.stringValue(original, ddl));
            }
            SqliteFiles.execute(db, "INSERT INTO extra(value) VALUES ('new')");
            assertThat(SqliteFiles.longValue(db, "SELECT max(id) FROM extra")).isEqualTo(101);
            assertThat(SqliteFiles.stringValue(db, "SELECT title FROM agent_sessions WHERE id = 's1'"))
                    .isEqualTo("trigger fired");
        }
    }

    @Test
    void rejectsChangedSchemaEvenWhenTheRowsAreEqual() throws Exception {
        var opts = preparedCutover();
        try (Connection db = SqliteFiles.openWritable(live);
                Connection output = SqliteFiles.openWritable(opts.rebuilt())) {
            SqliteFiles.execute(db, "CREATE INDEX extra_idx ON agent_sessions(title)");
            SqliteFiles.execute(output, "CREATE INDEX extra_idx ON agent_sessions(source)");
        }
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, new FakeService(), quiet()))
                .hasMessageContaining("extra_idx");
    }

    @Test
    void scheduledRecoveryStateSurvivesTheSwap() throws Exception {
        try (Connection db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, "INSERT OR REPLACE INTO lineage_recovery_cursor VALUES (1, 'before')");
        }
        var opts = preparedCutover();
        try (Connection db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, "UPDATE lineage_recovery_cursor SET after_child_id = 'after'");
            SqliteFiles.execute(db, "INSERT INTO lineage_recovery_failures VALUES ('child', 2, '2026-11-01')");
        }
        TrimmedRebuildCutover.run(opts, new FakeService(), quiet());
        try (Connection db = SqliteFiles.openImmutable(live)) {
            assertThat(SqliteFiles.stringValue(db, "SELECT after_child_id FROM lineage_recovery_cursor"))
                    .isEqualTo("after");
            assertThat(SqliteFiles.longValue(db, "SELECT attempts FROM lineage_recovery_failures"))
                    .isEqualTo(2);
        }
    }

    @Test
    void optionalStorageSurvivesARetriedSwapWithItsBudgetTriggers() throws Exception {
        live = live.resolveSibling("optional.db");
        String extension = System.getenv().getOrDefault("SBA_SQLITE_VEC_PATH", "");
        startRecorder(live, extension, true);
        populate(transcriptRoot.resolve("s1.jsonl"));
        try (Connection db = SqliteFiles.openWritable(live)) {
            if (!extension.isBlank()) {
                assertThat(SqliteFiles.tableExists(db, "main", "memory_vec")).isTrue();
            }
            SqliteFiles.execute(db, "INSERT INTO command_full_payloads VALUES ('e2', 1, 9999999999999, 2, '{}')");
            // A stale budget would go negative if the copy fired the deletion trigger.
            SqliteFiles.execute(db, "UPDATE command_payload_budget SET used_bytes = 0");
        }
        var opts = preparedCutover();
        try (Connection db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, "UPDATE command_payload_budget SET used_bytes = 2, next_position = 1");
        }
        Path occupied = Files.createFile(live.resolveSibling("optional.db.pre-trim-20261213T120000Z"));
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, new FakeService(), quiet()))
                .isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
        Files.delete(occupied);
        TrimmedRebuildCutover.run(opts, new FakeService(), quiet());
        try (Connection db = SqliteFiles.openWritable(live)) {
            String budget = "SELECT used_bytes FROM command_payload_budget";
            assertThat(SqliteFiles.longValue(db, budget)).isEqualTo(2);
            SqliteFiles.execute(db, "DELETE FROM command_full_payloads");
            assertThat(SqliteFiles.longValue(db, budget)).isZero();
            SqliteFiles.execute(db, "INSERT INTO command_full_payloads VALUES ('e2', 2, 9999999999999, 3, '[1]')");
            assertThat(SqliteFiles.longValue(db, budget)).isEqualTo(3);
        }
    }

    @Test
    void everyDeclaredTableGoesThroughTheSwap() throws Exception {
        Pattern ddl = Pattern.compile("(?i)\\bCREATE\\s+(?:VIRTUAL\\s+)?TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?"
                + "[\"\\x60\\[]?(\\w+)[\"\\x60\\]]?\\s*(?:\\(|USING\\b)");
        var names = new java.util.TreeSet<String>();
        try (var files = Files.walk(Path.of("src/main"))) {
            for (Path path :
                    files.filter(p -> p.toString().matches(".*\\.(java|sql)")).toList()) {
                ddl.matcher(Files.readString(path)).results().forEach(match -> names.add(match.group(1)));
            }
        }
        assertThat(names).contains("lineage_recovery_cursor", "command_full_payloads", "agent_events", "memory_vec");
        TrimmedRebuildCutover.installDirtyLog(live);
        try (Connection db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, TrimmedRebuildCutover.STATE_DDL);
            // Exercise names from optional or transient migrations even when this startup lacks them.
            for (String table : names) {
                if (!table.equals("memory_vec") && !SqliteFiles.tableExists(db, "main", table)) {
                    SqliteFiles.execute(db, "CREATE TABLE " + SqliteFiles.quote(table) + " (id INTEGER PRIMARY KEY)");
                    SqliteFiles.execute(db, "INSERT INTO " + SqliteFiles.quote(table) + " VALUES (1)");
                }
            }
        }
        var opts = preparedCutover();
        TrimmedRebuildCutover.run(opts, new FakeService(), quiet());
        names.removeAll(List.of("rebuild_dirty_rows", "event_vector_index_state", "memory_vec"));
        try (Connection db = SqliteFiles.openImmutable(live)) {
            assertThat(SqliteFiles.strings(db, "SELECT name FROM sqlite_schema WHERE type = 'table'"))
                    .containsAll(names);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"word = 'First'", "number = 1.0", "id = 2"})
    void comparesLateWritesByValueAndStorageType(String change) throws Exception {
        var opts = preparedCutover();
        try (Connection db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, "CREATE TABLE custom(id INTEGER PRIMARY KEY, word TEXT COLLATE NOCASE, number)");
            SqliteFiles.execute(db, "INSERT INTO custom VALUES (1, 'first', 1)");
        }
        var service = new FakeService() {
            @Override
            public boolean holdsFile(Path path) {
                if (calls.contains("holds")) {
                    try (Connection db = SqliteFiles.openWritable(path)) {
                        SqliteFiles.execute(db, "UPDATE custom SET " + change);
                    } catch (SQLException ex) {
                        throw new AssertionError(ex);
                    }
                }

                return super.holdsFile(path);
            }
        };
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, service, quiet()))
                .hasMessageContaining("custom");
        assertThat(service.calls).endsWith("start").doesNotContain("verify");
    }

    @ParameterizedTest
    @ValueSource(strings = {"--live", "--rebuilt"})
    void refusesSymbolicLinksBeforeStopping(String option) throws Exception {
        var opts = preparedCutover();
        Path file = option.equals("--live") ? live : opts.rebuilt();
        Path link = Files.createSymbolicLink(file.resolveSibling("alias.db"), file);
        var linked = new TrimmedRebuildCutover.Options(
                option.equals("--live") ? link : live,
                option.equals("--rebuilt") ? link : opts.rebuilt(),
                opts.confirmBuildId(),
                opts.clock());
        var service = new FakeService();
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(linked, service, quiet()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(option)
                .hasMessageContaining("real path");
        assertThat(service.calls).isEmpty();
        assertThat(link).isSymbolicLink();
        assertThat(opts.rebuilt()).isRegularFile();
    }

    @Test
    void reusedDirtySequenceCannotHideAnEditToAClippedColumn() throws Exception {
        TrimmedRebuildCutover.installDirtyLog(live);
        try (var db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, "UPDATE agent_events SET project_key='/fixture' WHERE id='e2'");
        }
        var opts = preparedCutover();
        try (var db = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(db, "DELETE FROM rebuild_dirty_rows");
            SqliteFiles.execute(db, "UPDATE agent_events SET text='later edit' WHERE id='e1'");
        }
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(opts, new FakeService(), quiet()))
                .hasMessageContaining("snapshot boundary");
        try (var db = SqliteFiles.openImmutable(live)) {
            assertThat(SqliteFiles.stringValue(db, "SELECT text FROM agent_events WHERE id='e1'"))
                    .isEqualTo("later edit");
        }
    }

    private TrimmedRebuildCutover.Options preparedCutover() throws Exception {
        TrimmedRebuildCutover.installDirtyLog(live);
        Path snapshot = Files.copy(live, dir.resolve("snapshot.db"));
        Path rebuilt = live.resolveSibling("rebuilt.db");
        var report = TrimmedRebuild.run(options(snapshot, rebuilt, true), quiet());

        return new TrimmedRebuildCutover.Options(
                live, rebuilt, (String) report.get("buildId"), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @ParameterizedTest
    @ValueSource(strings = {"full", "missing", "denied"})
    void failedReplacementRestoresBeforeStartingOrLeavesTheRecorderOff(String fault) throws Exception {
        var cutover = preparedCutover();
        var service = new FakeService();
        var log = new ByteArrayOutputStream();
        Path kept = live.resolveSibling("recorder.db.pre-trim-20261213T120000Z");
        try (var files = mockStatic(Files.class, call -> {
            if (call.getMethod().getName().equals("move") && cutover.rebuilt().equals(call.getArgument(0))) {
                if (!fault.equals("full")) {
                    Files.deleteIfExists(live);
                }
                throw new IOException("No space left on device");
            }
            if (fault.equals("denied")
                    && call.getMethod().getName().equals("createLink")
                    && live.equals(call.getArgument(0))
                    && kept.equals(call.getArgument(1))) {
                throw new java.nio.file.AccessDeniedException(live.toString());
            }

            return call.callRealMethod();
        })) {
            assertThatThrownBy(() -> TrimmedRebuildCutover.run(cutover, service, new PrintStream(log)))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining(fault.equals("denied") ? kept.toString() : "No space left");
        }
        assertThat(log.toString(StandardCharsets.UTF_8)).contains(kept.toString());
        boolean denied = fault.equals("denied");
        assertThat(service.calls).doesNotContain("empty");
        assertThat(service.calls.contains("start")).isEqualTo(!denied);
        assertThat(Files.exists(live)).isEqualTo(!denied);
        try (Connection db = SqliteFiles.openImmutable(denied ? kept : live)) {
            assertThat(SqliteFiles.stringValue(db, "SELECT text FROM agent_events WHERE id = 'e1'"))
                    .isEqualTo(OUTPUT);
        }
    }

    @Test
    void cutoverDoesNotReplaceAnEarlierBackupWithTheSameName() throws Exception {
        var cutover = preparedCutover();
        Path kept = Files.writeString(live.resolveSibling("recorder.db.pre-trim-20261213T120000Z"), "older");
        var service = new FakeService();
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(cutover, service, quiet()))
                .isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
        assertThat(Files.readString(kept)).isEqualTo("older");
        assertThat(live).isRegularFile();
        assertThat(service.calls).endsWith("start");
    }

    @Test
    void dryRunWritesNothingAndCutoverRefusesWithoutItsGuards() throws Exception {
        Path snapshot = dir.resolve("snapshot.db");
        Files.copy(live, snapshot);
        Path rebuilt = live.resolveSibling("recorder.rebuilt.db");

        Map<String, Object> dry = TrimmedRebuild.run(options(snapshot, null, false), quiet());

        assertThat(dry.get("mode")).isEqualTo("dry-run");
        assertThat(dry.get("verdicts")).isEqualTo(Map.of("TRIMMED", 2L));
        assertThat(rebuilt).doesNotExist();

        // No dirty-row log before the snapshot: the rebuild works, the cutover must refuse it.
        Map<String, Object> report = TrimmedRebuild.run(options(snapshot, rebuilt, true), quiet());
        assertThat(report.get("ok")).isEqualTo(true);
        var service = new FakeService();
        String buildId = (String) report.get("buildId");
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(
                        new TrimmedRebuildCutover.Options(live, rebuilt, "wrong", Clock.systemUTC()), service, quiet()))
                .hasMessageContaining("--confirm");
        assertThatThrownBy(() -> TrimmedRebuildCutover.run(
                        new TrimmedRebuildCutover.Options(live, rebuilt, buildId, Clock.systemUTC()), service, quiet()))
                .hasMessageContaining("dirty-row log");
        assertThat(service.calls).isEmpty();

        var err = new ByteArrayOutputStream();
        int exit = ToolOutputMaintenance.run(
                new String[] {"rebuild-trimmed", "--cutover", "--live=" + live, "--rebuilt=" + rebuilt},
                new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertThat(exit).isEqualTo(64);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("--confirm", "--swap-live-database");
        exit = ToolOutputMaintenance.run(
                new String[] {"rebuild-trimmed", "--install-dirty-log", "--live=" + live},
                new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(new ByteArrayOutputStream()));
        assertThat(exit).isEqualTo(64);
    }

    private TrimmedRebuild.Options options(Path snapshot, Path output, boolean apply) {
        return new TrimmedRebuild.Options(
                snapshot,
                output,
                output == null ? null : dir.resolve("work"),
                apply,
                Duration.ofDays(14),
                1_000,
                2,
                Long.MAX_VALUE,
                List.of(dir.resolve("claude-projects").toString()),
                "zstd",
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static void insert(
            Connection connection,
            String id,
            String type,
            String text,
            String input,
            String output,
            String metadata,
            String observedAt)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO agent_events (id, session_id, source, client_session_id, event_type, text,
                                      tool_name, tool_input_json, tool_output_json, metadata_json, observed_at)
            VALUES (?, 's1', 'claude', 's1', ?, ?, 'Bash', ?, ?, ?, ?)
            """)) {
            statement.setString(1, id);
            statement.setString(2, type);
            statement.setString(3, text);
            statement.setString(4, input);
            statement.setString(5, output);
            statement.setString(6, metadata);
            statement.setString(7, observedAt);
            statement.executeUpdate();
        }
    }

    private static PrintStream quiet() {
        return new PrintStream(new ByteArrayOutputStream());
    }

    private static class FakeService implements TrimmedRebuildCutover.ServiceControl {
        final List<String> calls = new ArrayList<>();
        Path database;

        @Override
        public void stop() {
            calls.add("stop");
        }

        @Override
        public boolean holdsFile(Path database) {
            this.database = database;
            calls.add("holds");

            return false;
        }

        @Override
        public void start() {
            calls.add(Files.isRegularFile(database) ? "start" : "empty");
        }

        @Override
        public void verify() throws IOException {
            calls.add("verify");
        }
    }
}
