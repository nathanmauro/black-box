package dev.nathan.sbaagentic.project.internal.domain;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Base64;
import java.util.Locale;

/** Stable descending boundary across event and meld IDs, scoped to a logical project. */
public record ProjectTimelineCursor(Instant observedAt, String sourceType, String seekId) {
    private static final DateTimeFormatter TIME_KEY =
            new DateTimeFormatterBuilder().appendInstant(9).toFormatter(Locale.ROOT);

    public String timeKey() {
        return TIME_KEY.format(observedAt);
    }

    public String encode(String project) {
        return String.join(".", "timeline1", part(project), part(observedAt.toString()), sourceType, part(seekId));
    }

    public static ProjectTimelineCursor parse(String value, String project) {
        if (value == null) return null;

        try {
            if (value.length() > 16_384) throw new IllegalArgumentException();
            String[] fields = value.split("\\.", -1);
            if (fields.length != 5
                    || !fields[0].equals("timeline1")
                    || !fields[1].equals(part(project))
                    || !(fields[3].equals("raw_event") || fields[3].equals("saved_meld")))
                throw new IllegalArgumentException();
            String id = decode(fields[4]);
            if (id.indexOf(0) >= 0 || !(id.startsWith("1") || id.matches("0[0-9a-f]{16}"))) {
                throw new IllegalArgumentException();
            }

            return new ProjectTimelineCursor(Instant.parse(decode(fields[2])), fields[3], id);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid project timeline cursor", invalid);
        }
    }

    private static String part(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String raw) {
        String decoded = new String(Base64.getUrlDecoder().decode(raw), StandardCharsets.UTF_8);
        if (!part(decoded).equals(raw)) throw new IllegalArgumentException();

        return decoded;
    }
}
