package dev.nathan.sbaagentic.memory.internal.application.port;

import dev.nathan.sbaagentic.recording.AgentEvent;
import java.time.Instant;
import java.util.List;

/** Explicit recall can rank IDs across the entire eligible set before loading its bounded page. */
public interface RankedRecallReader {
    List<String> eligibleRecallIds(List<String> kinds, Instant since, List<String> scopes, boolean includeSuperseded);

    List<String> lexicalRecallIds(
            List<String> kinds,
            String topicLike,
            Instant since,
            int limit,
            List<String> scopes,
            boolean includeSuperseded);

    List<AgentEvent> recallPageEvents(
            List<String> rankedIds,
            int limit,
            List<String> kinds,
            Instant since,
            List<String> scopes,
            boolean includeSuperseded);

    /** Every eligible note's text, newest first, for matching a question by its words. */
    List<RecallText> recallTexts(List<String> kinds, Instant since, List<String> scopes, boolean includeSuperseded);

    record RecallText(String id, String text) {}
}
