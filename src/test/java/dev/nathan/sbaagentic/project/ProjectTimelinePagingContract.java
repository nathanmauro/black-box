package dev.nathan.sbaagentic.project;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

public final class ProjectTimelinePagingContract {
    private final TestRestTemplate http;
    private final String base;
    private final JdbcTemplate jdbc;
    private final String prefix = UUID.randomUUID().toString();
    private final String scope = "/fixtures/timeline-" + prefix;
    private final String alias = scope + "-alias";
    private static final String SECOND = "2026-01-01T00:00:00Z";
    private static final String TIE = "2026-01-01T00:00:00.000000002Z";

    public ProjectTimelinePagingContract(TestRestTemplate http, String base, JdbcTemplate jdbc) {
        this.http = http;
        this.base = base;
        this.jdbc = jdbc;
    }

    public void mixedPages(ProjectOperations projects) {
        String key = ProjectKey.of(scope).encoded();
        String aliasKey = ProjectKey.of(alias).encoded();
        String url = base + "/api/projects/" + key + "/timeline";
        String aliasUrl = base + "/api/projects/" + aliasKey + "/timeline/page";
        String other = base + "/api/projects/" + ProjectKey.of(scope + "-other").encoded() + "/timeline/page";
        assertThat(get(url + "/page?limit=500").path("limit").asInt()).isEqualTo(250);
        assertThat(get(url + "/page").path("count").asInt()).isZero();
        session("root", scope);
        session("alias", alias);
        session("elsewhere", scope + "-other");
        projects.putAlias(new ProjectAliasRequest(alias, scope));
        event("root", "whole", SECOND);
        event("root", "one-nano", "2026-01-01T00:00:00.000000001Z");
        event("root", "tie-a", TIE);
        event("alias", "tie-z", TIE);
        event("root", "latest", "2026-01-01T00:00:00.001Z");
        jdbc.update("""
                INSERT INTO session_melds (id, project_key, title, body, provider, model, prompt_version,
                                           execution_mode, saved_from_preview, created_at)
                VALUES (?, ?, 'Saved synthesis', 'Body', 'local', 'none', 'v1', 'export_bundle', 0, ?)
                """, prefix + "tie-z", alias, TIE);
        jdbc.update(
                "INSERT INTO session_meld_inputs (meld_id, session_id, input_order, included_summary) VALUES (?, ?, 0, 0)",
                prefix + "tie-z",
                prefix + "alias");
        // The small project's first page lies entirely below the raw-time candidate window.
        for (int i = 0; i < 65; i++) event("elsewhere", "noise-" + i, "2027-01-01T00:00:00Z");

        JsonNode first = get(aliasUrl + "?limit=2");
        assertThat(first.path("projectKey").asText()).isEqualTo(key);
        assertThat(first.path("count").asInt()).isEqualTo(6);
        assertThat(keys(first)).containsExactly("raw_event/latest", "saved_meld/tie-z");
        assertThat(first.path("items")
                        .get(1)
                        .path("sourceSessions")
                        .get(0)
                        .path("id")
                        .asText())
                .isEqualTo(prefix + "alias");

        event("root", "newer", "2028-01-01T00:00:00Z");
        event("alias", "backdated", "2026-01-01T00:00:00.000000001Z");
        String before = first.path("nextBefore").asText();
        assertThat(http.getForEntity(other + "?before=" + before, String.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(400);
        assertThat(http.getForEntity(aliasUrl + "?before=broken", String.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(400);
        List<String> older = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            JsonNode page = get(url + "/page?limit=2&before=" + before);
            assertThat(page.path("count").isNumber()).isFalse();
            older.addAll(keys(page));
            if (i < 2) assertThat(page.path("nextBefore").isTextual()).isTrue();
            else assertThat(page.path("nextBefore").isTextual()).isFalse();
            before = page.path("nextBefore").asText();
        }
        assertThat(older)
                .containsExactly(
                        "raw_event/tie-z",
                        "raw_event/tie-a",
                        "raw_event/one-nano",
                        "raw_event/backdated",
                        "raw_event/whole");
        JsonNode refreshed = get(url + "/page?limit=0");
        assertThat(keys(refreshed)).containsExactly("raw_event/newer");
        assertThat(refreshed.path("count").asInt()).isEqualTo(8);
        JsonNode legacy = get(url + "?limit=1&offset=0");
        assertThat(keys(legacy)).containsExactly("raw_event/whole");
        assertThat(legacy.path("offset").asInt(-1)).isZero();
        assertThat(legacy.path("count").asInt()).isEqualTo(8);
    }

    private JsonNode get(String url) {
        var response = http.getForEntity(url, JsonNode.class);
        assertThat(response.getStatusCode().value())
                .as("%s %s", url, response.getBody())
                .isEqualTo(200);

        return response.getBody();
    }

    private List<String> keys(JsonNode page) {
        List<String> keys = new ArrayList<>();
        for (JsonNode item : page.path("items")) {
            keys.add(item.path("sourceType").asText() + "/"
                    + item.path("id").asText().substring(prefix.length()));
        }

        return keys;
    }

    private void session(String name, String project) {
        jdbc.update("""
                INSERT INTO agent_sessions (id, source, client_session_id, title, cwd, started_at, last_seen_at)
                VALUES (?, 'codex', ?, 'Page fixture', ?, ?, ?)
                """, prefix + name, prefix + name, project, SECOND, SECOND);
    }

    private void event(String session, String name, String time) {
        jdbc.update("""
                INSERT INTO agent_events (id, session_id, source, client_session_id, event_type, role, text, observed_at, project_key)
                VALUES (?, ?, 'codex', ?, 'Observation', 'assistant', 'Page fixture', ?, (SELECT cwd FROM agent_sessions WHERE id = ?))
                """, prefix + name, prefix + session, prefix + session, time, prefix + session);
    }
}
