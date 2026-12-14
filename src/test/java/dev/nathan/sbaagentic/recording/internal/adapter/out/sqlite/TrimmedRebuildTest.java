package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.ToolOutputMaintenance;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** The offline rebuild and its guarded cutover, end to end on small fixture databases. */
class TrimmedRebuildTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");
    private static final String OLD = "2026-11-01T10:00:00Z";
    private static final String OUTPUT = ("build log line with \"quotes\" é 😀\n").repeat(300);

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
        try (Connection connection = SqliteFiles.openWritable(live)) {
            SqliteFiles.execute(connection, "PRAGMA journal_mode = WAL");
            var data = new SingleConnectionDataSource(connection, true);
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
            new EventFtsIndex(new JdbcTemplate(data), Clock.systemUTC()).ensureFtsSchema();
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
            SqliteFiles.execute(connection, "PRAGMA wal_checkpoint(TRUNCATE)");
        }
    }

    @Test
    void rebuildTrimsVerifiesAndCutsOverWithChangesSinceTheSnapshot() throws Exception {
        TrimmedRebuildCutover.installDirtyLog(live);
        Path snapshot = dir.resolve("snapshot.db");
        Files.copy(live, snapshot);
        try (Connection connection = SqliteFiles.openWritable(live)) {
            insert(connection, "e5", "PostToolUse", "after the snapshot", null, null, "{}", "2026-12-13T11:00:00Z");
            SqliteFiles.execute(connection, "UPDATE agent_events SET text = 'edited later' WHERE id = 'e3'");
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
        assertThat(service.calls).containsExactly("stop", "holds", "start", "verify");
        assertThat(Path.of((String) swapped.get("previousDatabase"))).exists();
        assertThat(rebuilt).doesNotExist();
        try (Connection connection = SqliteFiles.openWritable(live)) {
            assertThat(SqliteFiles.strings(connection, "SELECT id FROM agent_events ORDER BY rowid"))
                    .containsExactly("e1", "e2", "e3", "e5");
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

    private static final class FakeService implements TrimmedRebuildCutover.ServiceControl {
        final List<String> calls = new ArrayList<>();

        @Override
        public void stop() {
            calls.add("stop");
        }

        @Override
        public boolean holdsFile(Path database) {
            calls.add("holds");

            return false;
        }

        @Override
        public void start() {
            calls.add("start");
        }

        @Override
        public void verify() throws IOException {
            calls.add("verify");
        }
    }
}
