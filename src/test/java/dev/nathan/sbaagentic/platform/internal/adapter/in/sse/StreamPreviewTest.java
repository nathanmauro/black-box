package dev.nathan.sbaagentic.platform.internal.adapter.in.sse;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class StreamPreviewTest {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    @Test
    void matchesTheCompleteWireNormalizerAtPrefixAndWhitespaceBoundaries() {
        assertThat(StreamPayloadFactory.preview(null)).isNull();
        for (var suffix : List.of("", " ", "\n \t", "\u0000", "\u001F", "   \u0000", " \n \u2003", "😀")) {
            for (int n : List.of(0, 1, 238, 239, 240, 241)) {
                String prefix = "a".repeat(n);
                matches(prefix + suffix);
                matches(prefix + suffix + " ".repeat(2000));
                matches(prefix + suffix + " ".repeat(2000) + "z");
            }
        }
        matches("\u2003".repeat(1000));
        matches("\u0000".repeat(1000));
        matches("a\u0000  ".repeat(12000));
        for (int c = 0; c < 128; c++) {
            matches((char) c + "az" + (char) c);
            matches("a" + Character.toString(c).repeat(250) + "z");
        }
    }

    @Test
    void matchesTheFrozenWireRuleAcrossMixedUtf16AndControlCharacters() {
        String alphabet = " abc\t\n\f\r\013\u0000\u001C\u0085\u00a0\u2003😀";
        var random = new Random(52);
        for (int i = 0; i < 3000; i++) {
            int length = random.nextInt(1200);
            var text = new StringBuilder(length);
            for (int j = 0; j < length; j++) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            matches(text.toString());
        }
    }

    private void matches(String text) {
        String normalized = WHITESPACE.matcher(text.trim()).replaceAll(" ");
        String expected = text.isBlank() ? null : normalized.substring(0, Math.min(240, normalized.length()));
        assertThat(StreamPayloadFactory.preview(text)).isEqualTo(expected);
    }
}
