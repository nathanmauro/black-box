package dev.nathan.sbaagentic.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"sba.local-ai.enabled=false", "sba.memory.embedding.enabled=false"})
@AutoConfigureMockMvc
@ContextConfiguration(initializers = Release060UpgradeTest.ReleaseDatabase.class)
class Release060UpgradeTest {
    record Snapshot(Map<String, List<Map<String, Object>>> rows) {}

    static class ReleaseDatabase implements ApplicationContextInitializer<GenericApplicationContext> {
        @Override
        public void initialize(GenericApplicationContext context) {
            new TemporarySqliteDatabase().initialize(context);
            var source =
                    new DriverManagerDataSource(context.getEnvironment().getRequiredProperty("spring.datasource.url"));
            new ResourceDatabasePopulator(new ClassPathResource("contracts/v0.6.0.sqlite.sql")).execute(source);

            var before = new JdbcTemplate(source);
            var rows = new LinkedHashMap<String, List<Map<String, Object>>>();
            for (String table : before.queryForList(
                    "SELECT name FROM sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%'", String.class)) {
                rows.put(table, before.queryForList("SELECT * FROM " + table + " ORDER BY rowid"));
            }
            context.getBeanFactory().registerSingleton("releaseSnapshot", new Snapshot(rows));
        }
    }

    @Autowired
    Snapshot before;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvc mvc;

    private static Map<String, Object> upgradedEvent(Map<String, Object> event) {
        // Both fixture sessions used this folder. Only these two entries saved a repo.
        boolean recorded = List.of("Decision", "Handoff").contains(event.get("event_type"));
        Map<String, Object> expected = new LinkedHashMap<>(event);
        expected.put("recorded_project", recorded ? "/example/demo" : null);
        expected.put("project_key", "/example/demo");

        return expected;
    }

    @Test
    void readsEveryReleaseRecordAndAccountsForTheOldLoopsOnTheFirstNewWrite() throws Exception {
        assertThat(jdbc.queryForObject("PRAGMA integrity_check", String.class)).isEqualTo("ok");
        assertThat(jdbc.queryForList("PRAGMA foreign_key_check")).isEmpty();
        before.rows().forEach((table, rows) -> {
            var expected = table.equals("agent_events")
                    ? rows.stream().map(Release060UpgradeTest::upgradedEvent).toList()
                    : rows;
            assertThat(jdbc.queryForList("SELECT * FROM " + table + " ORDER BY rowid"))
                    .as(table)
                    .isEqualTo(expected);
        });

        var events = before.rows().get("agent_events");
        assertThat(events).hasSize(5);
        for (var event : events) {
            mvc.perform(get("/api/events/{id}", event.get("id")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(event.get("id")))
                    .andExpect(jsonPath("$.text").value(event.get("text")))
                    .andExpect(jsonPath("$.sessionId").value(event.get("session_id")));
        }
        var sessions = before.rows().get("agent_sessions");
        assertThat(sessions).hasSize(2);
        for (var session : sessions) {
            mvc.perform(get("/api/sessions/{id}", session.get("id")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.eventCount").value(session.get("event_count")));
        }
        mvc.perform(post("/api/events/idempotent")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                            {"captureId":"00000000-0000-4000-8000-000000000123",
                             "event":{"source":"fixture","clientSessionId":"first","eventType":"Observation",
                              "text":"After midnight — 你好","observedAt":"2025-03-30T00:15:00+09:00",
                              "cwd":"/example/demo","metadata":{"kind":"observation"}}}
                            """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.eventId").value(events.getFirst().get("id")));

        // A mixed-case client resuming from a child directory still owns the release handoff.
        mvc.perform(post("/api/handoffs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                            {"source":"Fixture","clientSessionId":" first ","repo":"/example/demo/src",
                             "contextSummary":"After the upgrade","openLoops":["Check 東京 restore"]}
                            """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value(sessions.getFirst().get("id")))
                .andExpect(jsonPath("$.replaces[0]").value(events.get(3).get("id")))
                .andExpect(jsonPath("$.setAside[0].loop").value("Reopen after restart"));
        mvc.perform(post("/api/handoffs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                            {"source":"fixture","clientSessionId":"first","repo":"/example/demo///",
                             "contextSummary":"Verified the restore","openLoops":[],
                             "closedLoops":[{"loop":"Check 東京 restore","outcome":"done"}]}
                            """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.closed[0]").value("Check 東京 restore"))
                .andExpect(jsonPath("$.unmatchedClosedLoops").isEmpty());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_events", Integer.class))
                .isEqualTo(7);
    }
}
