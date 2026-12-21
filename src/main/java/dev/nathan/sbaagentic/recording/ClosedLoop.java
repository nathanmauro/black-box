package dev.nathan.sbaagentic.recording;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Locale;

/**
 * An open loop a handoff explicitly closes. Carry-forward keeps every earlier open loop that a new
 * handoff neither repeats nor closes, so closing is the only way a loop leaves a session's chain.
 *
 * @param loop the loop's text as an earlier handoff stated it; it matches after case and whitespace
 *     are normalized
 * @param outcome {@code done} or {@code dropped}
 * @param note optional reason or result
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ClosedLoop(
        String loop,
        String outcome,
        @JsonProperty(required = false) String note) {

    public static final String DONE = "done";
    public static final String DROPPED = "dropped";
    public static final List<String> OUTCOMES = List.of(DONE, DROPPED);

    public ClosedLoop {
        if (loop == null || loop.isBlank()) {
            throw new IllegalArgumentException("closedLoops[].loop must not be blank");
        }
        String normalized = outcome == null ? "" : outcome.strip().toLowerCase(Locale.ROOT);
        if (!OUTCOMES.contains(normalized)) {
            throw new IllegalArgumentException(
                    "closedLoops[].outcome must be one of " + String.join(", ", OUTCOMES) + " (got '" + outcome + "')");
        }
        loop = loop.strip();
        outcome = normalized;
        note = note == null || note.isBlank() ? null : note.strip();
    }
}
