package dev.nathan.sbaagentic.project;

import java.util.List;

/**
 * Newest-first window. If counting runs over budget, the first page may return an
 * unmarked count less than 30 minutes old, or null. Later pages omit the count.
 */
public record ProjectTimelinePage(
        String projectKey,
        String canonicalKey,
        String label,
        int limit,
        Long count,
        List<ProjectTimelineBlock> items,
        String nextBefore) {}
