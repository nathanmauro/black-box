package dev.nathan.sbaagentic.project.internal.application.port;

import dev.nathan.sbaagentic.project.ProjectSavedMeld;
import dev.nathan.sbaagentic.project.ProjectSummary;
import dev.nathan.sbaagentic.project.ProjectTimelineBlock;
import dev.nathan.sbaagentic.project.internal.domain.ProjectTimelineCursor;
import dev.nathan.sbaagentic.recording.AgentSession;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public interface ProjectCatalogStore {

    List<ProjectSummary> summaries();

    List<AgentSession> sessionsForProject(String canonicalKey, int limit);

    List<AgentSession> sessionsForProject(String canonicalKey, int limit, boolean humanOnly);

    List<AgentSession> sessionsForProjectByIds(String canonicalKey, List<String> sessionIds);

    List<AgentSession> sessionsByIds(List<String> sessionIds);

    ProjectSavedMeld savedMeld(String id);

    List<ProjectSavedMeld> unassignedBraids(int limit, Instant beforeTime, String beforeId);

    long countTimelineBlocks(String canonicalKey);

    List<ProjectTimelineBlock> timelineBlocks(String canonicalKey, int limit, int offset);

    record TimelineSlice(List<ProjectTimelineBlock> items, ProjectTimelineCursor next) {}

    TimelineSlice newestTimelineBlocks(String canonicalKey, int limit, ProjectTimelineCursor before);

    List<ProjectTimelineBlock> timelineBlocksForSession(String canonicalKey, String sessionId, int limit);

    void insertSavedMeld(
            String id,
            String canonicalKey,
            String artifactKind,
            String title,
            String body,
            String provider,
            String model,
            String promptVersion,
            String executionMode,
            boolean savedFromPreview,
            Map<String, Object> metadata,
            Instant createdAt,
            List<AgentSession> sessions);

    List<ProjectSavedMeld> savedMeldsForProject(String canonicalKey);
}
