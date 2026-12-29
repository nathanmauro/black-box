package dev.nathan.sbaagentic.memory.internal.application.port;

import java.util.List;

/** Ranks recorded events by lexical relevance and loads events by ID for retrieval citations. */
public interface EventRelevanceReader {

    /** {@code fts5_bm25}, {@code like} (FTS5 not ready on SQLite), or {@code postgres_like}. */
    String lexicalMode();

    /**
     * Events matching any of the terms, best first. Terms are lowercase letter-or-digit tokens, so
     * they carry no FTS5 or LIKE syntax.
     */
    List<EventMatch> rank(List<String> terms, int limit);

    /** Events by ID in the order given; unknown IDs are skipped. */
    List<EventMatch> events(List<String> eventIds);

    /** Keep the original citation and LIKE scoring window. Only clip the citation after masking. */
    static String window(String text) {
        if (text == null || text.length() <= 4_000) {
            return text;
        }

        int keep = Math.min(4_000, text.codePointCount(0, text.length()));

        return text.substring(0, text.offsetByCodePoints(0, keep));
    }

    /**
     * One event as retrieval cites it. {@code text} is clipped; {@code score} is larger-is-better
     * and only comparable within one ranking.
     */
    record EventMatch(
            String id,
            double score,
            String sessionId,
            String clientSessionId,
            String source,
            String eventType,
            String observedAt,
            String text,
            String toolName,
            String sessionTitle,
            String sessionCwd) {}
}
