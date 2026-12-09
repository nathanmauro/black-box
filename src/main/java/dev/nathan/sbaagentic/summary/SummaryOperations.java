package dev.nathan.sbaagentic.summary;

import dev.nathan.sbaagentic.recording.AgentSession;

public interface SummaryOperations {

    /** Reads the session with the configured model, replacing any summary it has. */
    AgentSession summarize(String sessionId);

    /**
     * Summarizes a session that reached a final event or was left without a summary: from its
     * latest standing handoff, or with a configured model. With neither, returns the session as is.
     */
    AgentSession summarizeFinished(String sessionId);

    AgentSession summarize(String source, String clientSessionId);

    SummaryBackfillResult summarizeMissing(int limit);
}
