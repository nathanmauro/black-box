package dev.nathan.sbaagentic.recording.internal.application;

import java.util.List;
import java.util.Map;

/** Work allowed for one structured field, independent of every other request and field. */
final class RedactionBudget {
    private static final String REPLACEMENT = "[REDACTED: structured field exceeds scan budget]";
    private long remainingNodes;
    private long remainingChars;

    private RedactionBudget(long nodes, long chars) {
        remainingNodes = nodes;
        remainingChars = chars;
    }

    static RedactionBudget forCapture() {

        return new RedactionBudget(50_000, 4_194_304);
    }

    static RedactionBudget forParsedJson() {

        // The streaming parser has already enforced its caller's budget and inserted its cut marker.
        // A second, smaller limit would discard the evidence that the caller requested.
        return new RedactionBudget(Long.MAX_VALUE, Long.MAX_VALUE);
    }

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
