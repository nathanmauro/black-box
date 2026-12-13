package dev.nathan.sbaagentic.memory.internal.adapter.in.web;

import dev.nathan.sbaagentic.memory.ProjectBroadcast;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastClear;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastClearResult;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastListQuery;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastListResponse;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastService;
import dev.nathan.sbaagentic.memory.internal.application.OpenTentacleLimit;
import dev.nathan.sbaagentic.memory.internal.domain.SessionStartState;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Per-project broadcasts over HTTP: list, add or refresh by key, and clear. */
@RestController
@RequestMapping("/api/broadcasts")
public class BroadcastController {

    private final BroadcastService broadcasts;

    public BroadcastController(BroadcastService broadcasts) {
        this.broadcasts = broadcasts;
    }

    public record LimitError(int status, String type, String message, List<OpenTentacleLimit.Existing> oldest) {}

    @ExceptionHandler(OpenTentacleLimit.class)
    public ResponseEntity<Map<String, LimitError>> openTentacleLimit(OpenTentacleLimit conflict) {
        var error = new LimitError(409, "open_tentacle_limit", conflict.getMessage(), conflict.oldest());

        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", error));
    }

    @GetMapping
    public BroadcastListResponse list(
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) Boolean staleOnly,
            @RequestParam(required = false) Integer staleAfterHours,
            @RequestParam(required = false) Boolean allProjects,
            @RequestParam(required = false) Boolean includeCleared,
            @RequestParam(required = false) Integer limit) {
        BroadcastListQuery query =
                new BroadcastListQuery(project, kind, staleOnly, staleAfterHours, allProjects, includeCleared, limit);

        return broadcasts.list(query);
    }

    @GetMapping("/session-start")
    public SessionStartState sessionStart(
            @RequestParam String project,
            @RequestParam(defaultValue = "false") boolean subagent,
            @RequestParam(required = false) String branch,
            @RequestParam(required = false) String repoRoot) {
        return broadcasts.sessionStart(project, subagent, branch, repoRoot);
    }

    @PutMapping
    public ProjectBroadcast put(@RequestBody BroadcastRequest request) {
        return broadcasts.set(request.toCommand());
    }

    @PostMapping
    public ProjectBroadcast post(@RequestBody BroadcastRequest request) {
        return broadcasts.set(request.toCommand());
    }

    @PostMapping("/clear")
    public BroadcastClearResult clear(@RequestBody BroadcastClearRequest request) {
        return broadcasts.clear(request.toCommand());
    }

    public record Review(String action, Instant expectedUpdatedAt, String source, String clientSessionId) {}

    @PostMapping("/{id}/review")
    public ProjectBroadcast review(@PathVariable String id, @RequestBody Review request) {
        return broadcasts
                .review(id, request.expectedUpdatedAt(), request.action(), request.source(), request.clientSessionId())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.CONFLICT, "This broadcast changed or was cleared. Refresh before reviewing it."));
    }

    @DeleteMapping
    public BroadcastClearResult delete(
            @RequestParam String repo,
            @RequestParam String key,
            @RequestParam(required = false) String reason,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String clientSessionId) {
        return broadcasts.clear(new BroadcastClear(source, clientSessionId, repo, key, reason));
    }
}
