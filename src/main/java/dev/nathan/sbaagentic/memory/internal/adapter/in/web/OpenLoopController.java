package dev.nathan.sbaagentic.memory.internal.adapter.in.web;

import dev.nathan.sbaagentic.recording.OpenLoopOperations;
import dev.nathan.sbaagentic.recording.UnaccountedLoops;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Open loops no handoff has closed, on a handoff or set aside, across sessions and projects, oldest first. */
@RestController
@RequestMapping("/api/handoffs")
public class OpenLoopController {

    private final OpenLoopOperations openLoops;

    public OpenLoopController(OpenLoopOperations openLoops) {
        this.openLoops = openLoops;
    }

    @GetMapping("/unaccounted")
    public UnaccountedLoops unaccounted(
            @RequestParam(required = false) String repo,
            @RequestParam(defaultValue = "" + OpenLoopOperations.DEFAULT_WITHIN_HOURS) int withinHours,
            @RequestParam(defaultValue = "" + OpenLoopOperations.DEFAULT_LIMIT) int limit,
            @RequestParam(required = false) String state) {
        return openLoops.unaccounted(repo, withinHours, limit, state);
    }
}
