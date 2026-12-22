package dev.nathan.sbaagentic.recording;

import java.util.List;
import java.util.Locale;

/**
 * Loops that no handoff has closed, across sessions and projects, oldest first.
 *
 * @param withinHours the handoff window that was read
 * @param total every loop in the window that is in the requested state, before {@code limit}
 * @param truncated whether {@code items} stops short of {@code total}
 * @param items the loops
 * @param state the state that was asked for
 * @param counts how many loops the window holds in each state, whatever state was asked for
 * @param expiryHours how long after its session went quiet a loop counts as expired; zero or less
 *     means loops never expire
 */
public record UnaccountedLoops(
        int withinHours, int total, boolean truncated, List<Item> items, String state, Counts counts, int expiryHours) {

    /** On a session's current handoff, and that session recorded something recently. */
    public static final String OPEN = "open";

    /** Off every current handoff without having been closed, recently. */
    public static final String SET_ASIDE = "set-aside";

    /** Neither closed nor touched since the expiry time passed. */
    public static final String EXPIRED = "expired";

    public static final String ALL = "all";

    public static final List<String> STATES = List.of(OPEN, SET_ASIDE, EXPIRED, ALL);

    /** The state filter a caller asked for; blank means {@link #OPEN}. */
    public static String stateFilter(String state) {
        if (state == null || state.isBlank()) {
            return OPEN;
        }
        String wanted = state.strip().toLowerCase(Locale.ROOT).replace('_', '-');
        if ("setaside".equals(wanted)) {
            wanted = SET_ASIDE;
        }
        if (!STATES.contains(wanted)) {
            throw new IllegalArgumentException(
                    "state must be one of " + String.join(", ", STATES) + " (got '" + state.strip() + "')");
        }

        return wanted;
    }

    /** Loops in the window by state. */
    public record Counts(int open, int setAside, int expired) {}

    /**
     * One loop no handoff has closed.
     *
     * @param loop the loop's exact stored text
     * @param since when it was first stated, ISO-8601
     * @param origin the handoff that first stated it
     * @param handoff the handoff that holds it now, or for a set-aside loop the one that set it
     *     aside; name the first eight characters of a current handoff in a new handoff's
     *     contextSummary to take that session's loops over
     * @param carried whether the current handoff carried it forward rather than stating it
     * @param id the loop's id, which closes it or brings it back from any session
     * @param state {@link #OPEN}, {@link #SET_ASIDE} or {@link #EXPIRED}
     */
    public record Item(
            String loop,
            String since,
            String origin,
            String handoff,
            String source,
            String clientSessionId,
            String repo,
            boolean carried,
            String id,
            String state) {}
}
