package dev.nathan.sbaagentic.recording.internal.adapter.in.web;

import dev.nathan.sbaagentic.recording.LoopbackAddress;
import dev.nathan.sbaagentic.recording.internal.application.ToolOutputLoader;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Full tool output for a trimmed event, re-read from the agent's transcript and verified by
 * SHA-256. Loopback only: it reads local files, so neither a remote client nor a page from
 * another origin may call it. Responses are never cached.
 */
@RestController
@RequestMapping("/api")
public class ToolOutputController {

    private final ToolOutputLoader loader;

    public ToolOutputController(ToolOutputLoader loader) {
        this.loader = loader;
    }

    @GetMapping("/events/{id}/tool-output")
    public ResponseEntity<Map<String, Object>> toolOutput(@PathVariable String id, HttpServletRequest request) {
        if (!fromLoopback(request)) {
            return reply(HttpStatus.FORBIDDEN, Map.of("eventId", id, "verified", false, "reason", "loopback_only"));
        }

        return switch (loader.load(id)) {
            case ToolOutputLoader.Restored restored -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("eventId", id);
                body.put("verified", true);
                body.put("source", restored.source());
                body.put("text", restored.columns().text());
                body.put("toolInputJson", restored.columns().toolInputJson());
                body.put("toolOutputJson", restored.columns().toolOutputJson());
                body.put("metadataJson", restored.columns().metadataJson());
                yield reply(HttpStatus.OK, body);
            }
            case ToolOutputLoader.NotTrimmed notTrimmed ->
                reply(
                        HttpStatus.NOT_FOUND,
                        Map.of("eventId", id, "reason", notTrimmed.eventExists() ? "not_trimmed" : "no_such_event"));
            case ToolOutputLoader.Gone gone ->
                reply(HttpStatus.GONE, Map.of("eventId", id, "verified", false, "reason", gone.reason()));
        };
    }

    private static ResponseEntity<Map<String, Object>> reply(HttpStatus status, Map<String, Object> body) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    static boolean fromLoopback(HttpServletRequest request) {
        String address = request.getRemoteAddr();
        // A dual-stack socket can report IPv4 this way. Keep Host and Origin policy unchanged.
        if (address != null && address.contains(".")) {
            address = address.replaceFirst("(?i)^(::|(?:0{1,4}:){5})ffff:(?=127[.])", "");
        }
        if ("localhost".equalsIgnoreCase(address) || !LoopbackAddress.isLoopbackHost(address)) {
            return false;
        }
        if (!LoopbackAddress.isLoopbackAuthority(request.getHeader(HttpHeaders.HOST))) {
            return false;
        }
        String origin = request.getHeader(HttpHeaders.ORIGIN);

        return origin == null || LoopbackAddress.isLoopbackUrl(origin);
    }
}
