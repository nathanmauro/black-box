package dev.nathan.sbaagentic.recording.internal.application;

import java.util.List;
import java.util.Map;

/** Work allowed for one structured field, independent of every other request and field. */
final class RedactionBudget {
    private static final String REPLACEMENT = "[REDACTED: structured field exceeds scan budget]";
    private int remainingNodes = 50_000;
    private int remainingChars = 1_048_576;

    void visit(Object value) {
        requireNodes(1);
        remainingNodes--;
        if (value instanceof String text) {
            if (text.length() > remainingChars) {
                throw new Exhausted();
            }
            remainingChars -= text.length();
        }
    }

    void requireNodes(int minimum) {
        if (minimum > remainingNodes) {
            throw new Exhausted();
        }
    }

    static Object replacementFor(Object original) {
        if (original instanceof Map<?, ?>) {

            return Map.of("_redaction", REPLACEMENT);
        }
        if (original instanceof List<?>) {

            return List.of(REPLACEMENT);
        }

        return REPLACEMENT;
    }

    static final class Exhausted extends RuntimeException {
        private Exhausted() {
            super(null, null, false, false);
        }
    }
}
