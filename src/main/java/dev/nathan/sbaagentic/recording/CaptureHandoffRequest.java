package dev.nathan.sbaagentic.recording;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotBlank;
import java.util.List;

/**
 * A handoff an agent leaves for whoever picks the work up next — another agent, another tool, or a
 * future self. The open loops and next action are the load-bearing fields: they are what a fresh,
 * amnesiac agent recalls to avoid re-deciding what was already decided.
 *
 * <p>A new handoff replaces its session's previous one, and the service carries forward every
 * earlier open loop the new one neither repeats nor lists in {@code closedLoops}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CaptureHandoffRequest(
        @NotBlank String source,
        @NotBlank String clientSessionId,
        String repo,
        String toAgent,
        @NotBlank String contextSummary,
        List<String> openLoops,
        String nextAction,
        String branch,
        List<ClosedLoop> closedLoops) {
    public CaptureHandoffRequest {
        if (branch != null && !BranchHandoffs.valid(branch)) {
            throw new IllegalArgumentException("branch must be a nonblank branch name of at most 255 UTF-8 bytes");
        }
        closedLoops = closedLoops == null
                ? List.of()
                : closedLoops.stream().filter(java.util.Objects::nonNull).toList();
    }

    public CaptureHandoffRequest(
            String source,
            String clientSessionId,
            String repo,
            String toAgent,
            String contextSummary,
            List<String> openLoops,
            String nextAction,
            String branch) {
        this(source, clientSessionId, repo, toAgent, contextSummary, openLoops, nextAction, branch, null);
    }

    public CaptureHandoffRequest(
            String source,
            String clientSessionId,
            String repo,
            String toAgent,
            String contextSummary,
            List<String> openLoops,
            String nextAction) {
        this(source, clientSessionId, repo, toAgent, contextSummary, openLoops, nextAction, null, null);
    }
}
