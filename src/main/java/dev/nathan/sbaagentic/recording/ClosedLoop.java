package dev.nathan.sbaagentic.recording;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Locale;

/**
 * An earlier open loop a handoff explicitly closes.
 *
 * @param id the loop's id, as recall and earlier capture replies report it; the reliable way to name
 *     a loop
 * @param loop the loop's wording, used only when no id is given; it matches after case and whitespace
 *     are folded, and that match is logged as a fallback
 * @param outcome {@code done}, {@code dropped} or {@code superseded}
 * @param note optional reason or result
 * @param replacedBy for {@code superseded}, the loop that takes this one's place: an id, or the
 *     replacement's wording
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ClosedLoop(
        @JsonProperty(required = false) String id,
        @JsonProperty(required = false) String loop,
        String outcome,
        @JsonProperty(required = false) String note,
        @JsonProperty(required = false) String replacedBy) {
    public static final String DONE = "done";
    public static final String DROPPED = "dropped";
    public static final String SUPERSEDED = "superseded";
    public static final List<String> OUTCOMES = List.of(DONE, DROPPED, SUPERSEDED);

    public ClosedLoop {
        id = blankToNull(id);
        loop = blankToNull(loop);
        // An id written where the wording goes is still an id.
        if (id == null && OpenLoopIds.isId(loop)) {
            id = loop;
            loop = null;
        }
        if (id != null) {
            String canonical = OpenLoopIds.canonical(id);
            if (canonical == null) {
                throw new IllegalArgumentException("closedLoops[].id must look like L-0123456789 (got '" + id + "')");
            }
            id = canonical;
        }
        if (id == null && loop == null) {
            throw new IllegalArgumentException("closedLoops[] needs an id or a loop; both were blank");
        }
        String normalized = outcome == null ? "" : outcome.strip().toLowerCase(Locale.ROOT);
        if (!OUTCOMES.contains(normalized)) {
            throw new IllegalArgumentException(
                    "closedLoops[].outcome must be one of " + String.join(", ", OUTCOMES) + " (got '" + outcome + "')");
        }
        outcome = normalized;
        note = blankToNull(note);
        replacedBy = blankToNull(replacedBy);
        if (SUPERSEDED.equals(outcome) && replacedBy == null) {
            throw new IllegalArgumentException(
                    "closedLoops[].replacedBy is required when outcome is superseded: the id or the wording of"
                            + " the loop that replaces this one");
        }
    }

    /** A close by wording, as handoffs wrote them before loops had ids. */
    public ClosedLoop(String loop, String outcome, String note) {
        this(null, loop, outcome, note, null);
    }

    public static ClosedLoop byId(String id, String outcome, String note) {
        return new ClosedLoop(id, null, outcome, note, null);
    }

    /**
     * Closes a loop because another one replaces it.
     *
     * @param target the old loop's id or wording
     * @param replacedBy the replacement's id or wording
     */
    public static ClosedLoop superseded(String target, String replacedBy) {
        return OpenLoopIds.isId(target)
                ? new ClosedLoop(target, null, SUPERSEDED, null, replacedBy)
                : new ClosedLoop(null, target, SUPERSEDED, null, replacedBy);
    }

    /** What the caller pointed at: the id when one was given, else the wording. */
    public String ref() {
        return id != null ? id : loop;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
