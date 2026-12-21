package dev.nathan.sbaagentic.recording;

/** Read side of handoff carry-forward: every open loop no handoff has closed yet. */
public interface OpenLoopOperations {

    int DEFAULT_WITHIN_HOURS = 720;
    int MAX_WITHIN_HOURS = 24 * 366;
    int DEFAULT_LIMIT = 50;
    int MAX_LIMIT = 500;

    /**
     * Open loops on every session's current handoff, oldest first by when each loop was first
     * stated.
     *
     * @param repo optional repo path; when set, only handoffs whose repo equals it or sits under it
     * @param withinHours how far back to read handoffs
     * @param limit maximum loops returned; {@code total} still counts all of them
     */
    UnaccountedLoops unaccounted(String repo, int withinHours, int limit);
}
