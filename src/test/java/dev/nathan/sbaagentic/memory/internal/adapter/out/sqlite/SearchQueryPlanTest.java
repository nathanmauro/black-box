package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorder;
import dev.nathan.sbaagentic.recording.EventTextIndex;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * Pins the SQLite plans behind search on a large ledger. Free text must walk the chronology index
 * and probe the FTS match set, and an exact project must resolve its sessions first. The
 * alternatives sort every FTS match or walk every newer event, which took 13.7 s and 35 s cold on
 * a 20 GB copy of the live recorder.
 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=jdbc:sqlite:${java.io.tmpdir}/bb-search-plan-test-${random.uuid}.db",
            "sba.local-ai.enabled=false",
            "sba.elasticsearch.enabled=false",
            "sba.memory.embedding.enabled=false"
        })
class SearchQueryPlanTest {

    @Autowired
    EventRecorder recorder;

    @Autowired
    DataSource dataSource;

    @Autowired
    ObjectMapper objectMapper;

    @Test
    void commonFreeTextWalksTheChronologyIndexAndProbesTheMatchSet() {
        String marker = "planprobe" + UUID.randomUUID().toString().substring(0, 8);
        for (int i = 0; i <= EventTextIndex.FEW_MATCHES; i++) {
            seed("/tmp/plan-probe", marker + " " + i);
        }
        CapturingJdbcTemplate jdbc = new CapturingJdbcTemplate(dataSource);

        List<?> hits = adapter(jdbc).searchEvents("source:codex " + marker, List.of(), 20);

        assertThat(hits).hasSize(20);
        String plan = jdbc.lastPlan();
        assertThat(plan).contains("idx_agent_events_chronology_v1").contains("event_fts");
        assertThat(plan).doesNotContain("TEMP B-TREE");
    }

    @Test
    void rareFreeTextReadsItsFewMatchesDirectly() {
        String marker = "rareprobe" + UUID.randomUUID().toString().substring(0, 8);
        seed("/tmp/plan-probe", marker);
        CapturingJdbcTemplate jdbc = new CapturingJdbcTemplate(dataSource);

        List<?> hits = adapter(jdbc).searchEvents("source:codex " + marker, List.of(), 20);

        assertThat(hits).hasSize(1);
        assertThat(jdbc.lastPlan()).contains("INTEGER PRIMARY KEY").contains("event_fts");
    }

    @Test
    void facetlessRareFreeTextProbesNameIndexesInsteadOfReadingEveryRow() {
        String marker = "nameprobe" + UUID.randomUUID().toString().substring(0, 8);
        seed("/tmp/plan-probe", marker);
        CapturingJdbcTemplate jdbc = new CapturingJdbcTemplate(dataSource);

        List<?> hits = adapter(jdbc).searchEvents(marker, List.of(), 20);

        assertThat(hits).hasSize(1);
        assertThat(jdbc.lastSql()).doesNotContain("LIKE");
        assertThat(jdbc.lastPlan()).contains("INTEGER PRIMARY KEY");
    }

    @Test
    void facetlessFreeTextStillMatchesSourceAndEventTypeNames() {
        String marker = "Kindprobe" + UUID.randomUUID().toString().substring(0, 8);
        recorder.ingest(new EventIngestRequest(
                "codex",
                "plan-" + UUID.randomUUID(),
                null,
                marker,
                "assistant",
                "no marker in the text",
                "/tmp/plan-probe",
                null,
                null,
                null,
                Map.of(),
                Instant.parse("2026-12-13T12:00:00Z")));
        CapturingJdbcTemplate jdbc = new CapturingJdbcTemplate(dataSource);

        List<?> hits = adapter(jdbc).searchEvents(marker.substring(1).toLowerCase(), List.of(), 20);

        assertThat(hits).hasSize(1);
    }

    @Test
    void exactProjectResolvesSessionsBeforeEvents() {
        String project = "/tmp/plan-project-" + UUID.randomUUID().toString().substring(0, 8);
        seed(project, "project scoped event");
        CapturingJdbcTemplate jdbc = new CapturingJdbcTemplate(dataSource);

        List<?> hits = adapter(jdbc).searchEvents("project_exact:" + project, List.of(), 20);

        assertThat(hits).hasSize(1);
        String plan = jdbc.lastPlan();
        assertThat(plan).contains("SCAN s").contains("(session_id=?)");
        assertThat(plan).doesNotContain("SCAN e USING INDEX idx_agent_events_chronology_v1");
    }

    /**
     * Gives the planner the live ledger's statistics (copied from its sqlite_stat1). On a
     * fixture-sized table SQLite picks the cheap plan on its own, so without them the test
     * would pass whichever plan the query steers toward.
     */
    private static void useLedgerStatistics(JdbcTemplate jdbc) {
        jdbc.execute("ANALYZE sqlite_schema");
        jdbc.update("DELETE FROM sqlite_stat1 WHERE tbl IN ('agent_events', 'agent_sessions')");
        jdbc.update("INSERT INTO sqlite_stat1 (tbl, idx, stat) VALUES ('agent_events',"
                + " 'idx_agent_events_type_chronology_v1', '1036189 25273 2 1')");
        jdbc.update("INSERT INTO sqlite_stat1 (tbl, idx, stat) VALUES ('agent_events',"
                + " 'idx_agent_events_session_milestone_v2', '4755 2')");
        jdbc.execute("ANALYZE sqlite_schema");
    }

    private MemorySqlQueryAdapter adapter(JdbcTemplate jdbc) {
        useLedgerStatistics(jdbc);

        return new MemorySqlQueryAdapter(jdbc, objectMapper, Clock.systemUTC(), "sqlite", new ReadyIndex());
    }

    private void seed(String cwd, String text) {
        recorder.ingest(new EventIngestRequest(
                "codex",
                "plan-" + UUID.randomUUID(),
                null,
                "assistant_message",
                "assistant",
                text,
                cwd,
                null,
                null,
                null,
                Map.of(),
                Instant.parse("2026-12-13T12:00:00Z")));
    }

    /** The test context's index finishes its backfill asynchronously; the plan must not wait. */
    private static final class ReadyIndex implements EventTextIndex {

        @Override
        public boolean ready() {
            return true;
        }

        @Override
        public void markUnavailable() {
            throw new AssertionError("FTS query failed during a plan test");
        }
    }

    /** Records each read so the test can ask SQLite how it planned that exact statement. */
    private static final class CapturingJdbcTemplate extends JdbcTemplate {

        private final List<String> sql = new ArrayList<>();
        private final List<Object[]> args = new ArrayList<>();

        CapturingJdbcTemplate(DataSource dataSource) {
            super(dataSource);
        }

        @Override
        public <T> List<T> query(String statement, RowMapper<T> mapper, Object... values) {
            sql.add(statement);
            args.add(values);

            return super.query(statement, mapper, values);
        }

        String lastSql() {
            return sql.get(sql.size() - 1);
        }

        String lastPlan() {
            String statement = sql.get(sql.size() - 1);
            Object[] values = args.get(args.size() - 1);

            return super.query("EXPLAIN QUERY PLAN " + statement, (rs, row) -> rs.getString("detail"), values)
                    .toString();
        }
    }
}
