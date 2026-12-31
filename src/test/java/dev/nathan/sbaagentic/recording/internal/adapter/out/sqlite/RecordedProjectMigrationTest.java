package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class RecordedProjectMigrationTest {
    @Test
    void indexStatisticsTrackGrowthAcrossRestarts(@TempDir Path dir) {
        try (var source = new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("growth.db"), true)) {
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
            var jdbc = new JdbcTemplate(source);
            var store = new RecordingSqlStore(jdbc, new ObjectMapper(), Clock.systemUTC(), null);
            store.ensureSchema();
            jdbc.update("""
                INSERT INTO agent_sessions(id, source, client_session_id, title, cwd, started_at, last_seen_at)
                VALUES ('s','fixture','s','Fixture','/first','2026-01-01T00:00:00Z','2026-01-01T01:00:00Z')
                """);
            jdbc.execute("ANALYZE agent_events");
            String stats = "SELECT stat FROM sqlite_stat1 WHERE idx='idx_agent_events_project_session'";
            grow(jdbc, 1, 40);
            store.ensureSchema();
            assertThat(jdbc.queryForList(stats, String.class)).isEmpty();
            jdbc.execute("ANALYZE idx_agent_events_project_session");
            grow(jdbc, 41, 5000);
            store.ensureSchema();
            assertThat(jdbc.queryForObject(stats, String.class)).startsWith("5000 ");
            grow(jdbc, 5001, 5010);
            store.ensureSchema();
            assertThat(jdbc.queryForObject(stats, String.class)).startsWith("5000 ");
            grow(jdbc, 5011, 25000);
            store.ensureSchema();
            assertThat(jdbc.queryForObject(stats, String.class)).startsWith("25000 ");
        }
    }

    private static void grow(JdbcTemplate jdbc, int first, int last) {
        jdbc.update("""
            WITH RECURSIVE seq(i) AS (SELECT ? UNION ALL SELECT i+1 FROM seq WHERE i < ?)
            INSERT INTO agent_events(id,session_id,source,client_session_id,event_type,observed_at,project_key)
            SELECT 'e'||i,'s','fixture','s','PostToolUse','2026-01-01T00:00:00Z','/p/'||(i%20) FROM seq
            """, first, last);
    }

    @Test
    void fullDiskCanResumeWithoutReassigningEarlierBatches(@TempDir Path dir) {
        try (var source = new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("fixture.db"), true)) {
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
            var jdbc = new JdbcTemplate(source);
            var store = new RecordingSqlStore(jdbc, new ObjectMapper(), Clock.systemUTC(), null);
            store.ensureSchema();
            jdbc.update("""
                INSERT INTO agent_sessions(id, source, client_session_id, title, cwd, started_at, last_seen_at)
                VALUES ('s','fixture','s','Fixture','/initial','2026-01-01T00:00:00Z','2026-01-01T01:00:00Z')
                """);
            jdbc.update("""
                WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < 6000)
                INSERT INTO agent_events(id,session_id,source,client_session_id,event_type,observed_at,metadata_json)
                SELECT 'e'||i,'s','fixture','s','Decision','2026-01-01T00:00:00Z',
                       CASE i % 3 WHEN 0 THEN '{"repo":"solo/"}'
                         WHEN 1 THEN '{"rawHook":{"cwd":"/saved"}}' ELSE '{old' END FROM seq
                """);
            // Complete the older stream migration before limiting space for the project backfill.
            jdbc.update("INSERT INTO event_stream_positions(position, event_id) SELECT rowid, id FROM agent_events");
            jdbc.update("UPDATE event_stream_state SET last_position=6000 WHERE id=1");
            int pages = jdbc.queryForObject("PRAGMA page_count", Integer.class);
            jdbc.execute("PRAGMA max_page_count=" + (pages + 50));
            assertThatThrownBy(store::ensureSchema).hasStackTraceContaining("SQLITE_FULL");
            jdbc.execute("PRAGMA max_page_count=100000");
            assertThat(jdbc.queryForObject("PRAGMA integrity_check", String.class))
                    .isEqualTo("ok");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_events", Long.class))
                    .isEqualTo(6000L);
            assertThat(jdbc.queryForObject("SELECT COUNT(project_key) FROM agent_events", Long.class))
                    .isBetween(1L, 5999L);
            store.ensureSchema();
            assertThat(jdbc.queryForList("SELECT idx FROM sqlite_stat1 WHERE tbl='agent_events'", String.class))
                    .contains("idx_agent_events_project_session", "idx_agent_events_project_chronology_v1");
            jdbc.update("UPDATE agent_sessions SET cwd='/later'");
            store.ensureSchema();
            assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM agent_events WHERE
                   (recorded_project = 'solo/' AND project_key = 'solo') OR
                   (recorded_project = '/saved' AND project_key = '/saved') OR
                   (metadata_json = '{old' AND recorded_project IS NULL AND project_key = '/initial')
                """, Long.class)).isEqualTo(6000L);
        }
    }
}
