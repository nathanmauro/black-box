package dev.nathan.sbaagentic.project;

import java.util.List;

/** Newest-first window. The first page includes the exact storyline count. */
public record ProjectTimelinePage(
        String projectKey,
        String canonicalKey,
        String label,
        int limit,
        Long count,
        List<ProjectTimelineBlock> items,
        String nextBefore) {}
