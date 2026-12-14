package dev.nathan.sbaagentic.recording.internal.adapter.in.web;

import dev.nathan.sbaagentic.recording.internal.application.ToolOutputLoader;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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

    private static final Set<String> LOOPBACK_NAMES = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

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
        if (!loopbackAddress(request.getRemoteAddr())) {
            return false;
        }
        String host = request.getHeader(HttpHeaders.HOST);
        if (host == null || !LOOPBACK_NAMES.contains(hostName(host))) {
            return false;
        }
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin == null) {
            return true;
        }
        try {
            String originHost = URI.create(origin).getHost();

            return originHost != null && LOOPBACK_NAMES.contains(originHost.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static boolean loopbackAddress(String address) {
        if (address == null || address.isBlank() || !address.matches("[0-9a-fA-F:.%]+")) {
            return false;
        }
        try {
            // A numeric literal never triggers a name lookup.
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (java.net.UnknownHostException invalid) {
            return false;
        }
    }

    /** The host part of a Host header: {@code [::1]:8766} gives {@code [::1]}. */
    private static String hostName(String host) {
        String value = host.strip().toLowerCase(Locale.ROOT);
        if (value.startsWith("[")) {
            int close = value.indexOf(']');

            return close < 0 ? value : value.substring(0, close + 1);
        }
        int colon = value.indexOf(':');

        return colon < 0 ? value : value.substring(0, colon);
    }
}
