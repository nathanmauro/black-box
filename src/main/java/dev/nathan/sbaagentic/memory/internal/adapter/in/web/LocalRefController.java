package dev.nathan.sbaagentic.memory.internal.adapter.in.web;

import dev.nathan.sbaagentic.memory.internal.application.LocalRefChecks;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability.Unavailable;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalRefProofs.Entry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/broadcasts/{id}/local-ref")
@ConditionalOnProperty(name = "sba.broadcasts.local-ref.enabled", havingValue = "true")
public class LocalRefController {
    private final LocalRefChecks checks;

    public LocalRefController(LocalRefChecks checks) {
        this.checks = checks;
    }

    record Arm(
            @NotNull Instant expectedUpdatedAt,
            @NotBlank @Size(max = 255) String ref,

            @NotNull @Pattern(regexp = "(?:[a-f0-9]{40}|[a-f0-9]{64})")
            String sourceCommit) {}

    record Check(@NotNull Instant expectedUpdatedAt, String source, String clientSessionId) {}

    record Receipt(
            String broadcastId,
            Instant version,
            String projectScope,
            String repositoryId,
            String ref,
            String sourceCommit,
            String baselineCommit,
            String observedTip,
            Instant resolvedAt) {
        static Receipt of(Entry entry) {
            var armed = entry.armed();

            return new Receipt(
                    armed.binding().broadcastId(),
                    armed.binding().version(),
                    armed.binding().project(),
                    armed.repository(),
                    armed.ref(),
                    armed.source(),
                    armed.baseline(),
                    entry.observedTip(),
                    entry.resolvedAt());
        }
    }

    @PostMapping("/arm")
    public ResponseEntity<Receipt> arm(@PathVariable String id, @Valid @RequestBody Arm request) {
        return response(checks.arm(id, request.expectedUpdatedAt(), request.ref(), request.sourceCommit()));
    }

    @PostMapping("/check")
    public ResponseEntity<Receipt> check(@PathVariable String id, @Valid @RequestBody Check request) {
        return response(checks.check(id, request.expectedUpdatedAt(), request.source(), request.clientSessionId()));
    }

    @ExceptionHandler(Unavailable.class)
    public ResponseEntity<Map<String, String>> unavailable(Unavailable reason) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .cacheControl(CacheControl.noStore())
                .body(Map.of("error", reason.getMessage()));
    }

    private static ResponseEntity<Receipt> response(Entry entry) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Receipt.of(entry));
    }
}
