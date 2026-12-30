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

    /** Whether a whole-project count can run as one read within this backend's read budget. */
    boolean supportsDirectTimelineCount();

    /** A project session with the event count its session row records. */
    record CountedSession(String id, Instant lastSeenAt, long eventCount) {}

    List<String> timelineScopes(String canonicalKey);

    List<CountedSession> timelineCountSessions(List<String> scopes);

    /**
     * Events per session counted from the session index, without reading event rows. Unlike the
     * recorded count it changes with every stored or removed event, however it was written.
     */
    Map<String, Long> countSessionEvents(List<String> sessionIds);

    long countSavedMelds(String canonicalKey);

    /** Storyline events per session, in one read; sessions without any are absent. */
    Map<String, Long> countStorylineEvents(List<String> sessionIds, List<String> scopes);

    /** One slice of a session's storyline count; {@code resumeAfter} is null once it is done. */
    record StorylineSlice(long storyline, Long resumeAfter) {}

    /**
     * Counts the storyline events among the next {@code size} events of one session after the
     * position {@code after} (null to begin), so a long session never needs one long read.
     */
    StorylineSlice countStorylineSlice(String sessionId, Long after, int size, List<String> scopes);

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
