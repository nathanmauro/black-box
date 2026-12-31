package dev.nathan.sbaagentic.project;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorder;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.ApplicationContext;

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
    }

    private static String append(
            EventRecorder recorder, String session, String cwd, Map<String, Object> data, Instant at) {
        return recorder.ingest(new EventIngestRequest(
                        "fixture", session, null, "Decision", null, "Sample", cwd, null, null, null, data, at))
                .eventId();
    }
}
