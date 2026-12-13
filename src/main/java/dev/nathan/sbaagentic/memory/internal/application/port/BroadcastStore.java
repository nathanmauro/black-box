package dev.nathan.sbaagentic.memory.internal.application.port;

import dev.nathan.sbaagentic.memory.internal.application.ReportedBroadcastActor;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Persistence for the per-project broadcast set. Rows are soft-deleted, never removed. */
public interface BroadcastStore {

    /** Which rows a read may return, relative to the caller's {@code now}. */
    enum Visibility {
        /** Uncleared and unexpired: what recall shows. */
        ACTIVE,
        /** Uncleared, plus expired tentacles, which only an explicit clear closes. */
        OPEN,
        /** Unexpired tentacles needing follow-up between now and the caller's upper bound. */
        UPCOMING,
        /** Open tentacles whose review deadline or lease has passed. */
        STALE,
        /** Every row, cleared history included. */
        ALL
    }

    /**
     * Inserts the broadcast, or replaces the mutable fields of the uncleared row with the same
     * project scope and key. The existing row keeps its id and {@code createdAt}.
     */
    StoredBroadcast upsert(StoredBroadcast candidate, List<String> projectScopes, ReportedBroadcastActor opener);

    /** A key established before an alias merge keeps its stored scope and history. */
    String scopeForKey(List<String> projectScopes, String requested, String key);

    /** Clears the uncleared row for the scope and key; empty when nothing was open. */
    Optional<StoredBroadcast> clear(
            String projectScope, String key, Instant clearedAt, ReportedBroadcastActor actor, String reason);

    Optional<StoredBroadcast> byId(String id);

    /** Changes only the exact open revision that the reviewer saw. */
    Optional<StoredBroadcast> renew(
            String id, Instant expected, Instant updatedAt, Instant expiresAt, Instant followUpAt);

    Optional<StoredBroadcast> clearReviewed(
            String id, Instant expected, Instant now, String reason, ReportedBroadcastActor actor);

    /** The most recently cleared row for the scope and key, for idempotent clear responses. */
    Optional<StoredBroadcast> latestCleared(String projectScope, String key);

    /**
     * Recall priority order, or longest neglected first for stale review. A null {@code projectScopes} means every project; a null
     * {@code kind} means every kind.
     */
    BroadcastPage find(
            Collection<String> projectScopes,
            String kind,
            Visibility visibility,
            Instant now,
            Instant threshold,
            int limit);

    record BroadcastPage(List<StoredBroadcast> rows, int omittedFromRecallPage) {}

    record StoredBroadcast(
            String id,
            String projectScope,
            String key,
            String kind,
            String message,
            String severity,
            String source,
            String clientSessionId,
            Instant createdAt,
            Instant updatedAt,
            Instant expiresAt,
            Boolean ttlExplicit,
            Instant followUpAt,
            Instant clearedAt,
            String clearedBy,
            String clearReason) {}
}
