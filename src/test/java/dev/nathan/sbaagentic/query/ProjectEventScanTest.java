package dev.nathan.sbaagentic.query;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.query.ProjectEventScan.Plan;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class ProjectEventScanTest {

    private static final Instant BASE = Instant.parse("2026-12-01T00:00:00Z");

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;

    @BeforeEach
    void schema() throws Exception {
        Path db = Files.createFile(dir.resolve("scan.db"));
        jdbc = new JdbcTemplate(new SingleConnectionDataSource("jdbc:sqlite:" + db, true));
        jdbc.execute("CREATE TABLE agent_sessions (id TEXT PRIMARY KEY, cwd TEXT, last_seen_at TEXT, "
                + "event_count INTEGER NOT NULL DEFAULT 0)");
        jdbc.execute("CREATE TABLE agent_events (id TEXT PRIMARY KEY, session_id TEXT, observed_at TEXT)");
        jdbc.execute("CREATE INDEX idx_agent_events_chronology_v1 ON agent_events ("
                + SqlInstant.column("observed_at", false).indexColumns() + ")");
    }

    @Test
    void smallProjectsResolveTheirSessions() {
        session("/repo/small", 40, 0, 40);
        session("/repo/busy", 50_000, 40, 3_000);

        assertThat(ProjectEventScan.choose(jdbc, List.of("/repo/small"), 101, false))
                .isEqualTo(Plan.SESSIONS);
    }

    @Test
    void busyProjectsWalkTheChronologyIndex() {
        session("/repo/other", 4_000, 0, 4_000);
        session("/repo/busy/", 6_000, 4_000, 6_000);

        assertThat(ProjectEventScan.choose(jdbc, List.of("/repo/busy"), 101, false))
                .isEqualTo(Plan.CHRONOLOGY);
    }

    @Test
    void largeQuietProjectsResolveTheirSessions() {
        session("/repo/quiet", 3_000, 0, 3_000);
        session("/repo/busy", 9_000, 3_000, 9_000);

        assertThat(ProjectEventScan.choose(jdbc, List.of("/repo/quiet"), 101, false))
                .isEqualTo(Plan.SESSIONS);
    }

    @Test
    void postgresKeepsTheChronologyForm() {

        assertThat(ProjectEventScan.choose(jdbc, List.of("/repo/any"), 101, true))
                .isEqualTo(Plan.CHRONOLOGY);
    }

    @Test
    void estimateFailuresFallBackToSessions() {
        jdbc.execute("DROP TABLE agent_sessions");

        assertThat(ProjectEventScan.choose(jdbc, List.of("/repo/any"), 101, false))
                .isEqualTo(Plan.SESSIONS);
    }

    /** One session whose events occupy seconds [start, start + count) after BASE. */
    private void session(String cwd, int eventCount, int start, int count) {
        String id = cwd + "#session";
        Instant last = BASE.plusSeconds(start + count - 1L);
        jdbc.update(
                "INSERT INTO agent_sessions (id, cwd, last_seen_at, event_count) VALUES (?, ?, ?, ?)",
                id,
                cwd,
                last.toString(),
                eventCount);
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(new Object[] {id + "#" + i, id, BASE.plusSeconds(start + i).toString()});
        }
        jdbc.execute("BEGIN");
        jdbc.batchUpdate("INSERT INTO agent_events (id, session_id, observed_at) VALUES (?, ?, ?)", rows);
        jdbc.execute("COMMIT");
    }
}
