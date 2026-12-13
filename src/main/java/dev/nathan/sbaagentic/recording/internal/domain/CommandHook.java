package dev.nathan.sbaagentic.recording.internal.domain;

import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventTypes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Reads both current hook events and older adapters that put their only result in rawHook. */
record CommandHook(String tool, Object input, Object output, boolean textOnly, Map<String, Object> metadata) {
    private static final Set<String> SHELL_TOOLS =
            Set.of("bash", "shell", "exec_command", "run_command", "shell_command", "run_terminal_command");

    static CommandHook from(EventIngestRequest event) {
        String type = EventTypes.normalize(event.eventType());
        if (!"posttooluse".equals(type) && !"posttoolusefailure".equals(type)) {

            return null;
        }
        Map<String, Object> metadata = event.metadata() == null ? Map.of() : event.metadata();
        Map<?, ?> raw = map(metadata.get("rawHook"));
        Map<?, ?> call = map(raw.get("toolCall"));
        boolean antigravity = "antigravity".equals(event.source());
        Object spelling = event.toolName();
        if (spelling == null || spelling instanceof String text && text.isBlank()) {
            spelling = first(raw, "tool_name", "toolName");
            if (spelling == null && antigravity) {
                spelling = call.get("name");
            }
        }
        if (!(spelling instanceof String tool) || !isShell(tool)) {

            return null;
        }
        Object primary = event.toolOutput() == null
                ? first(raw, "tool_response", "toolResponse", "tool_output", "toolOutput")
                : event.toolOutput();
        Object output = antigravity ? legacyResult(raw, primary) : primary;
        if (!antigravity && output == null && "posttoolusefailure".equals(type) && raw.get("error") != null) {
            output = Map.of("error", raw.get("error"));
        }
        boolean textOnly = output == null;
        if (textOnly) {
            output = event.text();
        }
        if (output == null) {

            return null;
        }
        Object input = event.toolInput() == null ? first(raw, "tool_input", "toolInput") : event.toolInput();
        if (input == null && antigravity) {
            input = call.get("args");
        }
        Map<String, Object> kept = new LinkedHashMap<>(metadata);
        for (Map<?, ?> envelope : List.of(raw, map(kept.get("hookExtras")))) {
            for (String key : List.of("duration_ms", "prompt_id", "tool_use_id")) {
                if (envelope.get(key) != null) {
                    kept.putIfAbsent(key, envelope.get(key));
                }
            }
        }
        kept.remove("rawHook");
        // Current bridges already projected independent diagnostic fields into hookExtras.
        // Keep them while removing known input/output aliases from older senders.
        if (kept.get("hookExtras") instanceof Map<?, ?> extras) {
            Map<Object, Object> remainder = new LinkedHashMap<>(extras);
            for (String key : List.of(
                    "tool_response",
                    "toolResponse",
                    "tool_output",
                    "toolOutput",
                    "result",
                    "error",
                    "stdout",
                    "stderr",
                    "rawHook")) {
                remainder.remove(key);
            }
            remainder
                    .entrySet()
                    .removeIf(entry -> outputAlias(entry.getKey())
                            && (Objects.equals(entry.getValue(), event.text())
                                    || Objects.equals(entry.getValue(), event.toolOutput())));
            kept.put("hookExtras", remainder);
        }

        return new CommandHook(tool, input, output, textOnly, kept);
    }

    private static boolean outputAlias(Object key) {

        return key instanceof String name
                && Set.of("prompt", "message", "last_assistant_message", "lastAssistantMessage")
                        .contains(name);
    }

    private static boolean isShell(String tool) {
        String name = tool.strip().toLowerCase(Locale.ROOT);

        return SHELL_TOOLS.contains(name.startsWith("functions.") ? name.substring("functions.".length()) : name);
    }

    private static Object legacyResult(Map<?, ?> raw, Object primary) {
        if (!raw.containsKey("result") && !raw.containsKey("error")) {

            return primary;
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        for (String key : List.of("result", "error")) {
            if (raw.containsKey(key)) {
                envelope.put(key, raw.get(key));
            }
        }
        if (primary != null
                && !envelope.equals(primary)
                && !Objects.equals(envelope.get("result"), primary)
                && !duplicateError(primary, envelope.get("error"))) {
            envelope.put("toolOutput", primary);
        }

        return envelope;
    }

    private static boolean duplicateError(Object primary, Object error) {
        if (primary instanceof Map<?, ?> wrapper && wrapper.size() == 1 && wrapper.containsKey("error")) {
            Object normalized = wrapper.get("error");

            return Objects.equals(normalized, error)
                    || error instanceof String message && message.strip().equals(normalized);
        }

        return false;
    }

    private static Object first(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            if (map.get(key) != null) {

                return map.get(key);
            }
        }

        return null;
    }

    private static Map<?, ?> map(Object value) {

        return value instanceof Map<?, ?> m ? m : Map.of();
    }
}
