package dev.nathan.sbaagentic.recording.internal.domain;

import dev.nathan.sbaagentic.recording.EventIngestRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Reduces a newly captured, already-redacted shell result before any durable projection sees it. */
public final class CommandOutputReceipt {
    private final EventIngestRequest event;
    private final Map<String, Object> fields;
    private final String archiveCandidate;

    private CommandOutputReceipt(EventIngestRequest event, Map<String, Object> fields, String archiveCandidate) {
        this.event = event;
        this.fields = fields;
        this.archiveCandidate = archiveCandidate;
    }

    /** Exact small outputs already live in the canonical event. */
    public String archiveCandidate() {

        return archiveCandidate;
    }

    /** Set the capture-time fact before the single canonical INSERT. */
    public EventIngestRequest eventForInsert(boolean archived) {
        if (archived) {
            fields.put("fullAtCapture", true);
        }

        return event;
    }

    public static final int MAX_TAIL_BYTES = 2048;
    private static final Pattern SHELL_HEADER =
            Pattern.compile("\\AExit code: *(-?[0-9]{1,10})\\r?\\nWall time: [^\\r\\n]{1,80}\\r?\\nOutput:");

    public static CommandOutputReceipt from(EventIngestRequest request, Function<Object, String> encode) {
        CommandHook hook = CommandHook.from(request);
        if (hook == null) {

            return null;
        }
        Object output = hook.output();
        String json = encode.apply(output);
        String display = display(output, json);
        String status = request.text();
        boolean distinctStatus = status != null
                && !status.isBlank()
                && !status.equals(output)
                && !duplicate(status, display)
                && !duplicate(status, json);
        if (distinctStatus) {
            // Some wrappers emit an independent diagnostic alongside their result.
            Map<String, Object> combined = new LinkedHashMap<>();
            combined.put("toolOutput", output);
            combined.put("message", status);
            json = encode.apply(combined);
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        boolean truncated = bytes.length > MAX_TAIL_BYTES;
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("version", 1);
        fields.put("outputBytes", bytes.length);
        fields.put("sha256", digest(bytes));
        fields.put("truncated", truncated);
        if (captureLimited(output) || distinctStatus && captureLimited(status)) {
            fields.put("captureLimited", true);
        }
        Map<String, Object> kept = hook.metadata();
        kept.put("commandReceipt", fields);
        String retainedStatus = distinctStatus ? status : null;
        Object stored = output;
        if (truncated) {
            Map<String, Object> compact = new LinkedHashMap<>();
            int available = MAX_TAIL_BYTES;
            if (distinctStatus) {
                retainedStatus = tail(status, 256);
                available -= retainedStatus.getBytes(StandardCharsets.UTF_8).length;
            }
            compact.put("output", tail(display, available));
            Object exit = exitCode(hook.output());
            if (exit != null) {
                compact.put("exit_code", exit);
            }
            stored = compact;
        }
        EventIngestRequest next = new EventIngestRequest(
                request.source(),
                request.clientSessionId(),
                request.turnId(),
                request.eventType(),
                request.role(),
                hook.textOnly() ? tail(display, MAX_TAIL_BYTES) : retainedStatus,
                request.cwd(),
                hook.tool(),
                hook.input(),
                hook.textOnly() ? null : stored,
                kept,
                request.observedAt());

        return new CommandOutputReceipt(next, fields, truncated ? json : null);
    }

    private static boolean duplicate(String status, String output) {
        if (output.equals(status)) {

            return true;
        }
        String clipped = "\n[truncated]";

        return status.endsWith(clipped) && output.startsWith(status.substring(0, status.length() - clipped.length()));
    }

    private static String display(Object output, String fallback) {
        if (output instanceof String text) {

            return text;
        }
        Map<?, ?> fields = map(output);
        Object stdout = fields.get("stdout") instanceof String ? fields.get("stdout") : fields.get("output");
        String stderr = fields.get("stderr") instanceof String s ? s : "";
        if (stdout instanceof String text) {

            return stderr.isEmpty() ? text : text + "\n" + stderr;
        }
        if (!stderr.isEmpty()) {

            return stderr;
        }
        if (fields.get("result") != null && fields.get("error") == null && fields.get("toolOutput") == null) {

            return display(fields.get("result"), fallback);
        }
        if (fields.get("result") == null
                && fields.get("toolOutput") == null
                && fields.get("error") instanceof String error) {

            return error;
        }

        return fallback;
    }

    private static Object exitCode(Object output) {
        if (output instanceof String text) {
            var header = SHELL_HEADER.matcher(text);

            return header.lookingAt() ? Long.parseLong(header.group(1)) : null;
        }
        Map<?, ?> fields = map(output);
        Object exit = fields.get("exit_code") == null ? fields.get("exitCode") : fields.get("exit_code");
        if (exit instanceof Integer || exit instanceof Long || exit instanceof String s && s.matches("-?[0-9]{1,10}")) {

            return exit;
        }

        return fields.get("result") == null ? null : exitCode(fields.get("result"));
    }

    private static Map<?, ?> map(Object value) {

        return value instanceof Map<?, ?> m ? m : Map.of();
    }

    // The redactor can omit an unscanned suffix or an entire over-budget subtree. The
    // receipt then describes the bytes available to capture, including that omission marker.
    private static boolean captureLimited(Object output) {
        if (output instanceof String value) {

            return value.endsWith("…[truncated]")
                    || value.endsWith("\n[truncated]")
                    || value.equals("[REDACTED: structured field exceeds scan budget]")
                    || value.startsWith("[REDACTED: nested deeper than ");
        }
        if (output instanceof Map<?, ?> fields) {

            return fields.values().stream().anyMatch(CommandOutputReceipt::captureLimited);
        }
        if (output instanceof List<?> entries) {

            return entries.stream().anyMatch(CommandOutputReceipt::captureLimited);
        }

        return false;
    }

    private static String tail(String value, int limit) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= limit) {

            return value;
        }
        int start = bytes.length - limit;
        while ((bytes[start] & 0xc0) == 0x80) {
            start++;
        }

        if (bytes[start] == '\n' && bytes[start - 1] == '\r') {
            start++;
        }

        return new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
    }

    private static String digest(byte[] bytes) {
        try {

            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
