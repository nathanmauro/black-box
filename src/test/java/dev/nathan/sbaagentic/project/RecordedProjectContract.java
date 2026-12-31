package dev.nathan.sbaagentic.project;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.memory.MemoryRecallOperations;
import dev.nathan.sbaagentic.memory.RecalledItem;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorder;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

public final class RecordedProjectContract {
    private RecordedProjectContract() {}

    public static void verify(ApplicationContext app) {
        String session = UUID.randomUUID().toString();
        String first = "/fixture/" + session;
        String tree = first + "-tree";
        String next = first + "-next";
        var recorder = app.getBean(EventRecorder.class);
        var projects = app.getBean(ProjectOperations.class);
        var graph = app.getBean(ProjectGraphOperations.class);
        Instant time = Instant.now().minusSeconds(3600);
        String raw = append(recorder, session, first + "//", Map.of(), time);
        String decision = append(recorder, session, next, Map.of("repo", tree), time.plusSeconds(1));
        String moved = append(recorder, session, next, Map.of(), time.plusSeconds(2));

        String key = ProjectKey.of(first).encoded();
        String other = ProjectKey.of(next).encoded();
        assertThat(projects.latestTimeline(key, 10, null).count()).isOne();
        projects.putAlias(new ProjectAliasRequest(tree, first));
        var page = projects.latestTimeline(key, 1, null);
        assertThat(page.count()).isEqualTo(2);
        assertThat(page.items()).extracting(ProjectTimelineBlock::id).containsExactly(decision);
        assertThat(page.items().getFirst().cwd()).isEqualTo(tree);
        assertThat(projects.latestTimeline(key, 1, page.nextBefore()).items())
                .extracting(ProjectTimelineBlock::id)
                .containsExactly(raw);
        assertThat(projects.timeline(key, 10, 0).items())
                .extracting(ProjectTimelineBlock::cwd)
                .containsExactly(first + "//", tree);
        assertThat(projects.latestTimeline(other, 10, null).count()).isOne();
        assertThat(projects.timeline(other, 10, 0).items())
                .extracting(ProjectTimelineBlock::id)
                .containsExactly(moved);
        assertThat(graph.graph(key).totalCaptures()).isEqualTo(2);
        assertThat(graph.graph(other).totalCaptures()).isOne();
        var sessionId = page.items().getFirst().sessionId();
        var request = new ProjectMeldPreviewRequest(List.of(sessionId), null, null, "prompt");
        var preview = app.getBean(ProjectMeldOperations.class).preview(other, request);
        assertThat(preview.evidenceCount()).isEqualTo(3);
        assertThat(projects.projects())
                .filteredOn(p -> first.equals(p.canonicalKey()))
                .extracting(ProjectSummary::eventCount)
                .containsExactly(2L);
        assertThat(projects.projects())
                .filteredOn(p -> next.equals(p.canonicalKey()))
                .extracting(ProjectSummary::eventCount)
                .containsExactly(1L);
        verifyBareName(app, projects, recorder, time);
        verifyMissingKey(app, recorder, projects, graph);
    }

    private static void verifyMissingKey(
            ApplicationContext app, EventRecorder recorder, ProjectOperations projects, ProjectGraphOperations graph) {
        String key = ProjectKey.of(null).encoded();
        long previousBlocks = projects.timeline(key, 1, 0).count();
        long previousCaptures = graph.graph(key).totalCaptures();
        Instant time = Instant.now();
        String id = append(recorder, UUID.randomUUID().toString(), "/fixture/older", Map.of(), time);
        var jdbc = app.getBean(JdbcTemplate.class);
        jdbc.update("UPDATE agent_events SET recorded_project = NULL, project_key = NULL WHERE id = ?", id);
        try {
            var summary = projects.projects().stream()
                    .filter(project -> key.equals(project.projectKey()))
                    .findFirst()
                    .orElseThrow();
            assertThat(summary.lastSeenAt()).isAfterOrEqualTo(time);
            var page = projects.latestTimeline(key, 100, null);
            assertThat(page.items()).extracting(ProjectTimelineBlock::id).contains(id);
            assertThat(page.count()).isEqualTo(previousBlocks + 1);
            // The offset API is oldest first. Other contracts may already have filled several pages.
            int offset = Math.toIntExact(page.count()) - page.items().size();
            assertThat(projects.timeline(key, 100, offset).items())
                    .extracting(ProjectTimelineBlock::id)
                    .contains(id);
            var view = graph.graph(key);
            assertThat(view.captures()).extracting(TrajectoryCapture::id).contains(id);
            assertThat(view.totalCaptures()).isEqualTo(previousCaptures + 1);
        } finally {
            jdbc.update(
                    "UPDATE agent_events SET recorded_project = ?, project_key = ? WHERE id = ?",
                    "/fixture/older",
                    "/fixture/older",
                    id);
        }
    }

    private static void verifyBareName(
            ApplicationContext app, ProjectOperations projects, EventRecorder recorder, Instant time) {
        String name = UUID.randomUUID().toString();
        String folder = "/fixture/" + name;
        String id = append(recorder, name, folder + "/", Map.of("repo", name), time);
        String other = append(recorder, name, folder, Map.of("repo", name + "-other"), time.plusSeconds(1));
        assertThat(projects.timeline(ProjectKey.of(folder).encoded(), 10, 0).items())
                .extracting(ProjectTimelineBlock::id)
                .containsExactly(id);
        assertThat(projects.projects()).extracting(ProjectSummary::canonicalKey).doesNotContain(name);
        var recall = app.getBean(MemoryRecallOperations.class);
        for (boolean children : List.of(true, false)) {
            for (String key : List.of(name, folder)) {
                assertThat(recall.recall(null, key, null, 24, List.of("decision"), 10, false, children)
                                .items())
                        .extracting(RecalledItem::eventId)
                        .containsExactly(id);
            }
        }
        assertThat(recall.recall(null, name + "-other", null, 24, List.of("decision"), 10, false)
                        .items())
                .extracting(RecalledItem::eventId)
                .containsExactly(other);
    }

    private static String append(
            EventRecorder recorder, String session, String cwd, Map<String, Object> data, Instant at) {
        return recorder.ingest(new EventIngestRequest(
                        "fixture", session, null, "Decision", null, "Sample", cwd, null, null, null, data, at))
                .eventId();
    }
}
