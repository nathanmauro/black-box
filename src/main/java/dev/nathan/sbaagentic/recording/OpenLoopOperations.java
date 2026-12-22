package dev.nathan.sbaagentic.recording;

/** Read side of handoff loop accounting: every loop no handoff has closed yet. */
public interface OpenLoopOperations {

    int DEFAULT_WITHIN_HOURS = 720;
    int MAX_WITHIN_HOURS = 24 * 366;
    int DEFAULT_LIMIT = 50;
    int MAX_LIMIT = 500;

    /**
     * Loops no handoff has closed, oldest first by when each loop was first stated.
     *
     * @param repo optional repo path; when set, only handoffs whose repo equals it or sits under it
     * @param withinHours how far back to read handoffs
     * @param limit maximum loops returned; {@code total} still counts all of them
     * @param state which loops to list: {@code open} (the default) for loops on a current handoff
     *     of a session that is still active, {@code set-aside} for loops that left a handoff without
     *     being closed, {@code expired} for either kind gone quiet, or {@code all}
     */
    UnaccountedLoops unaccounted(String repo, int withinHours, int limit, String state);

    /** Open loops on every active session's current handoff. */
    default UnaccountedLoops unaccounted(String repo, int withinHours, int limit) {
        return unaccounted(repo, withinHours, limit, UnaccountedLoops.OPEN);
    }
}
