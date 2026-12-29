package dev.nathan.sbaagentic.summary;

import dev.nathan.sbaagentic.recording.AgentSession;
import java.util.List;

public record SummaryBackfillResult(int requested, int summarized, List<AgentSession> sessions, int failed) {
    public SummaryBackfillResult(int requested, int summarized, List<AgentSession> sessions) {
        this(requested, summarized, sessions, 0);
    }
}
