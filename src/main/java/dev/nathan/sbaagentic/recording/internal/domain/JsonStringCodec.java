package dev.nathan.sbaagentic.recording.internal.domain;

import java.util.Optional;

/**
 * The escape styles stored payloads use. A clipped string is only restorable byte for byte when
 * re-encoding its decoded value reproduces the stored literal exactly, so trimming records which
 * style that was and skips strings written in any other style.
 */
public enum JsonStringCodec {
    /** Short escapes, other control characters as lowercase u00xx escapes, non-ASCII raw. */
    JSON("json", false, false),
    /** As {@link #JSON} with uppercase hex (Jackson). */
    JSON_UPPER("json-upper", false, true),
    /** Everything outside printable ASCII escaped, lowercase hex (Python's default). */
    ASCII("ascii", true, false),
    /** As {@link #ASCII} with uppercase hex. */
    ASCII_UPPER("ascii-upper", true, true);

    private final String id;
    private final boolean asciiOnly;
    private final boolean upperHex;

    JsonStringCodec(String id, boolean asciiOnly, boolean upperHex) {
        this.id = id;
        this.asciiOnly = asciiOnly;
        this.upperHex = upperHex;
    }

    public String id() {
        return id;
    }

    public static Optional<JsonStringCodec> byId(String id) {
        for (JsonStringCodec codec : values()) {
            if (codec.id.equals(id)) {
                return Optional.of(codec);
            }
        }

        return Optional.empty();
    }

    /** The first style whose encoding of {@code decoded} is exactly {@code raw} (quotes included). */
    public static Optional<JsonStringCodec> detect(String raw, String decoded) {
        for (JsonStringCodec codec : values()) {
            if (codec.matches(raw, decoded)) {
                return Optional.of(codec);
            }
        }

        return Optional.empty();
    }

    private boolean matches(String raw, String decoded) {
        // Encoding only grows text, so a shorter literal cannot match; skip the allocation.
        if (raw.length() < decoded.length() + 2) {
            return false;
        }

        return encode(decoded).equals(raw);
    }

    /** The quoted JSON literal for {@code value}. */
    public String encode(String value) {
        StringBuilder out = new StringBuilder(value.length() + 16);
        out.append('"');
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            switch (current) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    boolean escape = current < 0x20 || (asciiOnly && current > 0x7e);
                    if (escape) {
                        appendUnicode(out, current);
                    } else {
                        out.append(current);
                    }
                }
            }
        }
        out.append('"');

        return out.toString();
    }

    private void appendUnicode(StringBuilder out, char value) {
        String digits = upperHex ? UPPER_DIGITS : LOWER_DIGITS;
        out.append("\\u");
        for (int shift = 12; shift >= 0; shift -= 4) {
            out.append(digits.charAt((value >> shift) & 0xf));
        }
    }

    private static final String LOWER_DIGITS = "0123456789abcdef";
    private static final String UPPER_DIGITS = "0123456789ABCDEF";
}
