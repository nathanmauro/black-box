package dev.nathan.sbaagentic.project.internal.application;

import dev.nathan.sbaagentic.project.ProjectAlias;
import dev.nathan.sbaagentic.project.ProjectAliasRequest;
import dev.nathan.sbaagentic.project.ProjectOperations;
import dev.nathan.sbaagentic.project.ProjectSavedMeld;
import dev.nathan.sbaagentic.project.ProjectSummary;
import dev.nathan.sbaagentic.project.ProjectTimelinePage;
import dev.nathan.sbaagentic.project.ProjectTimelineResponse;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore;
import dev.nathan.sbaagentic.project.internal.domain.ProjectKeyCodec;
import dev.nathan.sbaagentic.project.internal.domain.ProjectTimelineCursor;
import dev.nathan.sbaagentic.recording.AgentSession;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class ProjectService implements ProjectOperations {

    private final ProjectCatalogStore repository;
    private final ProjectAliasService aliasService;
    private final TimelineCountSnapshots timelineCounts;

    public ProjectService(
            ProjectCatalogStore repository, ProjectAliasService aliasService, TimelineCountSnapshots timelineCounts) {
        this.repository = repository;
        this.aliasService = aliasService;
        this.timelineCounts = timelineCounts;
    }

    public List<ProjectSummary> projects() {
        return repository.summaries();
    }

    public List<AgentSession> sessions(String projectKey, int limit) {
        return sessions(projectKey, limit, false);
    }

    public List<AgentSession> sessions(String projectKey, int limit, boolean humanOnly) {
        return repository.sessionsForProject(
                aliasService.resolve(ProjectKeyCodec.decode(projectKey)), limit, humanOnly);
    }

    public ProjectTimelineResponse timeline(String projectKey, int limit, int offset) {
        String canonicalKey = aliasService.resolve(ProjectKeyCodec.decode(projectKey));

        return new ProjectTimelineResponse(
                ProjectKeyCodec.encode(canonicalKey),
                canonicalKey,
                ProjectKeyCodec.labelFor(canonicalKey),
                limit,
                offset,
                repository.countTimelineBlocks(canonicalKey),
                repository.timelineBlocks(canonicalKey, limit, offset));
    }

    public ProjectTimelinePage latestTimeline(String projectKey, int limit, String before) {
        String canonical = aliasService.resolve(ProjectKeyCodec.decode(projectKey));
        ProjectTimelineCursor cursor = ProjectTimelineCursor.parse(before, canonical);
        int pageSize = Math.clamp(limit, 1, 250);
        // Only the first page carries a count; it runs beside the page's own reads.
        var pendingCount = cursor == null ? timelineCounts.start(canonical) : null;
        var page = repository.newestTimelineBlocks(canonical, pageSize, cursor);
        String next = page.next() == null ? null : page.next().encode(canonical);

        return new ProjectTimelinePage(
                ProjectKeyCodec.encode(canonical),
                canonical,
                ProjectKeyCodec.labelFor(canonical),
                pageSize,
                pendingCount == null ? null : timelineCounts.await(pendingCount),
                page.items(),
                next);
    }

    public List<ProjectSavedMeld> melds(String projectKey) {
        return repository.savedMeldsForProject(aliasService.resolve(ProjectKeyCodec.decode(projectKey)));
    }

    public ProjectAlias putAlias(ProjectAliasRequest request) {
        return aliasService.put(request);
    }

    public void deleteAlias(String aliasKey) {
        aliasService.delete(aliasKey);
    }
}
