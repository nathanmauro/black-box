package dev.nathan.sbaagentic.event;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite.MemorySqlQueryAdapter;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.EventFacetCounts.ValueCount;
import dev.nathan.sbaagentic.recording.EventFeedItem;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorder;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

public final class RecordedFacetContract {
    private RecordedFacetContract() {}

    public static void verify(ApplicationContext app, boolean isolated) {
        String client = UUID.randomUUID().toString();
        String first = "/fixture/" + client;
        String alias = first + "-wt";
        String next = first + "-next";
        EventRecorder recorder = app.getBean(EventRecorder.class);
        RecordingCatalog store = app.getBean(RecordingCatalog.class);
        var search = app.getBean(MemorySqlQueryAdapter.class);
        String empty = add(recorder, client, null, "Decision");
        String bare = add(recorder, client, "app", "Decision");
        String main = add(recorder, client, first + "//", "Decision");
        String hidden = add(recorder, client, first, "Stop");
        String tree = add(recorder, client, alias, "Handoff");
        String last = add(recorder, client, next, "Decision");
        List<String> scopes = List.of(first, alias);
        String group = "project_group:" + first;
        String session = "session:" + client;
        assertThat(search.distinctFieldValues("cwd", first, 50)).containsExactly(first, next, alias);
        assertThat(search.distinctFieldValues("cwd", "__no_project__", 50)).doesNotContain("__no_project__");
        if (isolated) {
            assertThat(store.facetCounts("", false).fields().project())
                    .containsExactlyInAnyOrder(
                            new ValueCount(first, 2),
                            new ValueCount(alias, 1),
                            new ValueCount(next, 1),
                            new ValueCount("app", 1),
                            new ValueCount("__no_project__", 1));
            assertThat(store.facetCounts("", true)).isEqualTo(store.facetCounts(session, true));
        }

        Map<String, List<String>> expected = Map.of(
                group,
                List.of(main, hidden, tree),
                group + " -project:wt",
                List.of(main, hidden),
                session + " project_exact:__no_project__",
                List.of(empty),
                session + " project_exact:app",
                List.of(bare),
                session + " project_exact:" + first,
                List.of(main, hidden),
                session + " -project_exact:" + next,
                List.of(empty, bare, main, hidden, tree),
                session + " project:next",
                List.of(last),
                group + " source:fixture kind:Decision project:fixture -project_exact:" + alias,
                List.of(main));
        expected.forEach((query, ids) -> {
            var page = store.feed(query, false, null, null, scopes, 20);
            assertThat(page.items()).as(query).extracting(EventFeedItem::id).containsExactlyInAnyOrderElementsOf(ids);
            assertThat(search.searchEvents(query, scopes, 20))
                    .as(query)
                    .extracting(AgentEvent::id)
                    .containsExactlyInAnyOrderElementsOf(ids);
            assertThat(store.facetCounts(query, false, scopes).total())
                    .as(query)
                    .isEqualTo(ids.size());
        });
        assertThat(store.facetCounts(group, true, scopes).fields().project())
                .containsExactlyInAnyOrder(new ValueCount(first, 1), new ValueCount(alias, 1));
        assertThat(store.facetCounts(group + " project:wt -kind:Stop", false, scopes)
                        .fields()
                        .project())
                .containsExactlyInAnyOrder(new ValueCount(first, 1), new ValueCount(alias, 1));
        assertThat(store.facetCounts(group + " kind:Decision -project:wt", false, scopes)
                        .fields()
                        .kind())
                .containsExactlyInAnyOrder(new ValueCount("Decision", 1), new ValueCount("Stop", 1));

        // An older writer can append a row without project columns until the next upgrade.
        var jdbc = app.getBean(JdbcTemplate.class);
        jdbc.update("UPDATE agent_events SET recorded_project = NULL, project_key = NULL WHERE id = ?", hidden);
        try {
            var projects = List.of(
                    new ValueCount(first, 1),
                    new ValueCount(alias, 1),
                    new ValueCount(next, 1),
                    new ValueCount("app", 1),
                    new ValueCount("__no_project__", 2));
            if (isolated) {
                assertThat(store.facetCounts("", false).fields().project())
                        .containsExactlyInAnyOrderElementsOf(projects);
                assertThat(store.facetCounts("", true)).isEqualTo(store.facetCounts(session, true));
            }
            for (String query : List.of(session, session + " source:fixture", session + " project:fixture")) {
                assertThat(store.facetCounts(query, false).fields().project())
                        .as(query)
                        .containsExactlyInAnyOrderElementsOf(projects);
            }
            assertThat(store.facetCounts(session, true).fields().project())
                    .contains(new ValueCount("__no_project__", 1));
            for (String filter : List.of("project_exact:__no_project__", "-project_exact:app")) {
                String query = session + " " + filter;
                assertThat(store.feed(query, false, null, null, 20).items())
                        .extracting(EventFeedItem::id)
                        .contains(hidden);
                assertThat(store.facetCounts(query, false).fields().project())
                        .contains(new ValueCount("__no_project__", 2));
            }
        } finally {
            jdbc.update(
                    "UPDATE agent_events SET recorded_project = ?, project_key = ? WHERE id = ?", first, first, hidden);
        }
    }

    private static String add(EventRecorder recorder, String client, String cwd, String type) {
        return recorder.ingest(new EventIngestRequest(
                        "fixture", client, null, type, null, "Sample", cwd, null, null, null, null, null))
                .eventId();
    }
}
