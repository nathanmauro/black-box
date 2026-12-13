package dev.nathan.sbaagentic.recording;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Exact branch-qualified handoffs within a project's accepted scopes and time window. */
public interface BranchHandoffs {
    Optional<String> nextAction(List<String> scopes, String branch, Instant since, Instant asOf);

    static boolean valid(String branch) {
        return branch != null
                && !branch.isBlank()
                && branch.length() <= 255
                && branch.getBytes(StandardCharsets.UTF_8).length <= 255
                && branch.codePoints().noneMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c));
    }
}
