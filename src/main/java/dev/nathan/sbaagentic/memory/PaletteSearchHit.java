package dev.nathan.sbaagentic.memory;

import java.time.Instant;

/** A local search result with exactly the display label and identity used by the command palette. */
public record PaletteSearchHit(
        String id, String sessionId, String source, String eventType, Instant observedAt, String label) {

    public static String label(String text, String toolName, String eventType, boolean humanOnly) {
        String value = text == null ? "" : text;
        int first = 0;
        while (first < value.length() && whitespace(value.charAt(first))) {
            first++;
        }
        if (first == value.length()) {
            return humanOnly ? null : (toolName == null || toolName.isEmpty() ? eventType : toolName);
        }

        if (humanOnly) {
            // My turns uses the first nonblank line and preserves its interior whitespace.
            int end = value.indexOf('\n', first);
            if (end < 0) {
                end = value.length();
            }
            while (end > first && whitespace(value.charAt(end - 1))) {
                end--;
            }

            return end - first <= 160 ? value.substring(first, end) : clipped(value, first, first + 160);
        }

        StringBuilder line = new StringBuilder(122);
        boolean gap = false;
        for (int i = first; i < value.length(); i++) {
            char next = value.charAt(i);
            if (whitespace(next)) {
                gap = true;
                continue;
            }
            if (gap) {
                line.append(' ');
            }
            line.append(next);
            if (line.length() > 120) {
                return clipped(line, 0, 119);
            }
            gap = false;
        }

        return line.toString();
    }

    private static String clipped(CharSequence value, int start, int end) {
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        while (end > start && whitespace(value.charAt(end - 1))) {
            end--;
        }

        return value.subSequence(start, end) + "…";
    }

    // ECMAScript whitespace and line terminators used by the palette's trim and whitespace collapse.
    private static boolean whitespace(char value) {
        return (value >= '\t' && value <= '\r')
                || Character.getType(value) == Character.SPACE_SEPARATOR
                || value == '\u2028'
                || value == '\u2029'
                || value == '\ufeff';
    }
}
