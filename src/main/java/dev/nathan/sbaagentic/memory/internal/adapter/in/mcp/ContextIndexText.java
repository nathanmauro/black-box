package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import com.fasterxml.jackson.core.io.JsonStringEncoder;

/** Bound excerpts by escaped JSON bytes without cutting a Unicode code point. */
final class ContextIndexText {
    private ContextIndexText() {}

    static String clip(String text, int maxBytes) {
        if (text == null) {

            return null;
        }
        int end = Math.min(text.length(), maxBytes);
        if (end == text.length() && bytes(text) <= maxBytes) {

            return text;
        }
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        int low = 0;
        int high = text.codePointCount(0, end);
        while (low < high) {
            int middle = (low + high + 1) / 2;
            String prefix = text.substring(0, text.offsetByCodePoints(0, middle));
            if (bytes(prefix) + 3 <= maxBytes) {
                low = middle;
            } else {
                high = middle - 1;
            }
        }

        return text.substring(0, text.offsetByCodePoints(0, low)) + "…";
    }

    private static int bytes(String value) {

        return JsonStringEncoder.getInstance().quoteAsUTF8(value).length;
    }
}
