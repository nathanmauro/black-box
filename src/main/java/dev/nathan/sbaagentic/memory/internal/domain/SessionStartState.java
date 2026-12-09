package dev.nathan.sbaagentic.memory.internal.domain;

import dev.nathan.sbaagentic.memory.ProjectBroadcast;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

/** Active, keyed project state for an explicitly registered session-start hook. */
public record SessionStartState(int items, String context) {
    private static final Pattern LINE_BREAKS = Pattern.compile("[\\p{C}\\s]+");

    public static SessionStartState from(List<ProjectBroadcast> active, boolean subagent) {
        // A byte-level tokenizer can consume at most one token per UTF-8 byte. Include the
        // newline added by the shell and keep the bound without loading a tokenizer on startup.
        int remaining = subagent ? 120 : 300;
        StringBuilder context = new StringBuilder();
        int count = 0;
        for (var row : active) {
            String prefix = row.kind() + " [" + oneLine(row.key()) + "] ";
            int budget = Math.min(132, remaining - 1) - bytes(prefix);
            if (budget < 8) {
                continue;
            }
            String message = oneLine(row.message());
            if (message.isEmpty()) {
                continue;
            }
            String line = prefix + clip(message, budget);
            if (!context.isEmpty()) {
                context.append('\n');
            }
            context.append(line);
            remaining -= bytes(line) + 1;
            count++;
        }

        return new SessionStartState(count, context.toString());
    }

    private static String clip(String value, int budget) {
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        if (data.length <= budget) {
            return value;
        }
        int end = budget - 3;
        while ((data[end] & 0xc0) == 0x80) {
            end--;
        }

        return new String(data, 0, end, StandardCharsets.UTF_8).stripTrailing() + "…";
    }

    private static String oneLine(String text) {
        return LINE_BREAKS.matcher(text).replaceAll(" ").strip();
    }

    private static int bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }
}
