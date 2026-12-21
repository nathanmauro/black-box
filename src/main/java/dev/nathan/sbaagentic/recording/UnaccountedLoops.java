package dev.nathan.sbaagentic.recording;

import java.util.List;

/**
 * Open loops that no handoff has closed, across sessions and projects, oldest first.
 *
 * @param withinHours the handoff window that was read
 * @param total every unaccounted loop in the window, before {@code limit}
 * @param truncated whether {@code items} stops short of {@code total}
 * @param items the loops
 */
public record UnaccountedLoops(int withinHours, int total, boolean truncated, List<Item> items) {

    /**
     * One open loop on a session's current handoff.
     *
     * @param loop the loop's exact stored text
     * @param since when it was first stated, ISO-8601
     * @param origin the handoff that first stated it
     * @param handoff the session's current handoff, which holds it now; name its first eight
     *     characters in a new handoff's contextSummary to take the session's loops over
     * @param carried whether the current handoff carried it forward rather than stating it
     */
    public record Item(
            String loop,
            String since,
            String origin,
            String handoff,
            String source,
            String clientSessionId,
            String repo,
            boolean carried) {}
}
