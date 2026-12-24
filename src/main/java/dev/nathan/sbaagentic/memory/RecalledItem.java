package dev.nathan.sbaagentic.memory;

import java.time.Instant;
import java.util.List;

/**
 * A single piece of prior agent intent surfaced by {@link MemoryRecallOperations#recall}.
 *
 * <p>This is the structured projection that makes Black Box more than a search box: instead of
 * returning raw text hits, recall returns the decision, its rationale, the alternatives that were
 * weighed, the open loops left behind, and the confidence — exactly the shape an agent needs to
 * pick up where another agent (or an earlier self) left off. Fields not relevant to a given
 * {@code kind} are {@code null}.
 */
public record RecalledItem(
        String eventId,
        String sessionId,
        String kind,
        String source,
        String clientSessionId,
        String repo,
        Instant observedAt,
        /** For Projection items, the first listed path title, not a selected future. */
        String headline,
        String rationale,
        List<String> alternatives,
        /** For Projection items, the first listed path confidence, not an aggregate across futures. */
        Double confidence,
        List<String> openLoops,
        String nextAction,
        String toAgent,
        /**
         * True cosine similarity between the recall query embedding and this item's stored
         * embedding. {@code null} means recall had no usable query vector (lexical mode, including
         * blank/path/id scopes, embedder unavailable, or semantic recall failure) or this item has no
         * stored embedding. This field never carries lexical, rank-fusion, or placeholder scores.
         */
        Double score,

        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String supersedesEventId,

        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String supersededByEventId,

        /**
         * Canonical stored Observation, rendered Projection, or Evidence text, after ingest limits/redaction.
         * MCP may clip this presentation with an explicit truncation marker; the source event
         * retains its canonical text and metadata. Absent for other kinds and legacy DTO callers.
         */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String body,

        /**
         * {@link #MATCHED_BY_WORDS} when only shared words brought this item back, so it may be about
         * something else. Absent for exact-phrase, semantic and recent items.
         */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String match,

        /**
         * For a Handoff, the stable id of each open loop, in the order of {@code openLoops}. A later
         * handoff closes or keeps a loop by this id however the loop is worded. Absent for other
         * kinds.
         */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        List<String> openLoopIds,

        /**
         * For a Handoff, the ids of the handoffs it replaced, its session's earlier one included. Empty
         * when it replaced none. Absent for other kinds, and for a handoff stored before this was
         * recorded: there an id in the summary still counts as a replacement, so absent and empty differ.
         */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        List<String> replaces) {

    public static final String MATCHED_BY_WORDS = "words";

    public RecalledItem(
            String eventId,
            String sessionId,
            String kind,
            String source,
            String clientSessionId,
            String repo,
            Instant observedAt,
            String headline,
            String rationale,
            List<String> alternatives,
            Double confidence,
            List<String> openLoops,
            String nextAction,
            String toAgent,
            Double score,
            String supersedesEventId,
            String supersededByEventId,
            String body,
            String match) {
        this(
                eventId,
                sessionId,
                kind,
                source,
                clientSessionId,
                repo,
                observedAt,
                headline,
                rationale,
                alternatives,
                confidence,
                openLoops,
                nextAction,
                toAgent,
                score,
                supersedesEventId,
                supersededByEventId,
                body,
                match,
                null,
                null);
    }

    public RecalledItem(
            String eventId,
            String sessionId,
            String kind,
            String source,
            String clientSessionId,
            String repo,
            Instant observedAt,
            String headline,
            String rationale,
            List<String> alternatives,
            Double confidence,
            List<String> openLoops,
            String nextAction,
            String toAgent,
            Double score,
            String supersedesEventId,
            String supersededByEventId,
            String body) {
        this(
                eventId,
                sessionId,
                kind,
                source,
                clientSessionId,
                repo,
                observedAt,
                headline,
                rationale,
                alternatives,
                confidence,
                openLoops,
                nextAction,
                toAgent,
                score,
                supersedesEventId,
                supersededByEventId,
                body,
                null);
    }

    public RecalledItem(
            String eventId,
            String sessionId,
            String kind,
            String source,
            String clientSessionId,
            String repo,
            Instant observedAt,
            String headline,
            String rationale,
            List<String> alternatives,
            Double confidence,
            List<String> openLoops,
            String nextAction,
            String toAgent,
            Double score,
            String supersedesEventId,
            String supersededByEventId) {
        this(
                eventId,
                sessionId,
                kind,
                source,
                clientSessionId,
                repo,
                observedAt,
                headline,
                rationale,
                alternatives,
                confidence,
                openLoops,
                nextAction,
                toAgent,
                score,
                supersedesEventId,
                supersededByEventId,
                null);
    }

    public RecalledItem(
            String eventId,
            String sessionId,
            String kind,
            String source,
            String clientSessionId,
            String repo,
            Instant observedAt,
            String headline,
            String rationale,
            List<String> alternatives,
            Double confidence,
            List<String> openLoops,
            String nextAction,
            String toAgent,
            Double score) {
        this(
                eventId,
                sessionId,
                kind,
                source,
                clientSessionId,
                repo,
                observedAt,
                headline,
                rationale,
                alternatives,
                confidence,
                openLoops,
                nextAction,
                toAgent,
                score,
                null,
                null);
    }
}
