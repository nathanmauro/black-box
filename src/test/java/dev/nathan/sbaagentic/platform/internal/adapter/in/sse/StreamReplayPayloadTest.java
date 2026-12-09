package dev.nathan.sbaagentic.platform.internal.adapter.in.sse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.nathan.sbaagentic.lineage.LinkType;
import dev.nathan.sbaagentic.lineage.SessionLineageOperations;
import dev.nathan.sbaagentic.lineage.SessionLink;
import dev.nathan.sbaagentic.platform.internal.application.StreamEventSnapshot;
import dev.nathan.sbaagentic.platform.internal.application.port.StreamReplay;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class StreamReplayPayloadTest {
    private final RecordingCatalog recording = mock(RecordingCatalog.class);
    private final SessionLineageOperations lineage = mock(SessionLineageOperations.class);
    private final StreamPayloadFactory factory = new StreamPayloadFactory(recording, lineage);
    private final Instant observed = Instant.parse("2026-11-10T12:00:00Z");

    @Test
    void oneLineageResolutionPerSessionIncludingMissingParentsAndSkippedCursors() {
        var entries = new ArrayList<StreamReplay.Entry>();
        var parent = new AgentSession(
                "parent-id", "manual", "parent-client", "Parent", null, null, observed, observed, 1, null);
        when(recording.findSession("manual", "parent-client")).thenReturn(Optional.of(parent));
        when(lineage.linksWhereChild("linked")).thenReturn(List.of(link("linked", "linked-parent")));
        for (int i = 0; i < 2000; i++) {
            entries.add(
                    switch (i % 4) {
                        case 0 -> entry(i, "spawned", "parent-client");
                        case 1 -> entry(i, "linked", "unknown-client");
                        case 2 -> entry(i, "root", null);
                        default -> new StreamReplay.Entry("cursor-" + i, null);
                    });
        }

        var frames = factory.replayFrames(entries);

        assertThat(frames).hasSize(entries.size());
        for (int i = 0; i < frames.size(); i++) {
            var frame = frames.get(i);
            assertThat(frame.cursor()).isEqualTo("cursor-" + i);
            if (i % 4 == 3) {
                assertThat(frame.payload()).isNull();
            } else {
                assertThat(frame.payload().id()).isEqualTo("event-" + i);
                assertThat(frame.payload().parentSessionId())
                        .isEqualTo(
                                switch (i % 4) {
                                    case 0 -> "parent-id";
                                    case 1 -> "linked-parent";
                                    default -> null;
                                });
            }
        }
        verify(recording).findSession("manual", "parent-client");
        verify(recording).findSession("manual", "unknown-client");
        verify(lineage).linksWhereChild("linked");
        verify(lineage).linksWhereChild("root");
        verify(lineage, never()).linksWhereChild("spawned");
    }

    @Test
    void unavailableLineageIsRetriedOnTheNextPage() {
        when(lineage.linksWhereChild("child"))
                .thenThrow(new IllegalStateException("unavailable"))
                .thenReturn(List.of(link("child", "new-parent")));
        var first = factory.replayFrames(List.of(entry(1, "child", null))).getFirst();
        var next = factory.replayFrames(List.of(entry(2, "child", null))).getFirst();

        assertThat(first.payload().parentSessionId()).isNull();
        assertThat(next.payload().parentSessionId()).isEqualTo("new-parent");
    }

    private StreamReplay.Entry entry(int index, String session, String spawnedBy) {
        var event = new StreamEventSnapshot(
                "event-" + index,
                session,
                "manual",
                "Observation",
                "assistant",
                "event preview",
                null,
                "Title",
                observed,
                "/fixture",
                spawnedBy);

        return new StreamReplay.Entry("cursor-" + index, event);
    }

    private SessionLink link(String child, String parent) {
        return new SessionLink("link", parent, child, LinkType.SPAWNED, observed);
    }
}
