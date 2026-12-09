package dev.nathan.sbaagentic.memory.internal.application;

/**
 * A request to add or refresh one broadcast. {@code repo} is the working directory or a registered
 * project alias. Hazards and unscheduled tentacles default to 72 hours. Invariants default to
 * sticky. An explicit zero TTL is sticky. {@code followUpAt} sets a tentacle's review deadline
 * from an ISO-8601 instant, offset date-time, or date.
 */
public record BroadcastUpsert(
        String source,
        String clientSessionId,
        String repo,
        String key,
        String kind,
        String message,
        String severity,
        Integer ttlHours,
        String followUpAt) {}
