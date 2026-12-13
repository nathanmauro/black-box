package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.recording.IngestionRedactor;
import java.util.Locale;

/** Caller-declared provenance. The legacy display source defaults to manual when omitted. */
public record ReportedBroadcastActor(String source, String clientSessionId) {
    public static final ReportedBroadcastActor UNKNOWN = new ReportedBroadcastActor(null, null);

    static ReportedBroadcastActor read(String source, String session, IngestionRedactor redactor) {
        String original = field(source, 40, redactor);
        String normalized = original == null ? null : field(original.toLowerCase(Locale.ROOT), 40, redactor);

        return new ReportedBroadcastActor(normalized, field(session, 200, redactor));
    }

    private static String field(String value, int limit, IngestionRedactor redactor) {
        if (value == null || value.isBlank()) return null;

        String stripped = value.strip();
        if (stripped.length() > limit || !stripped.equals(redactor.redact(stripped))) {
            throw new IllegalArgumentException("Broadcast actor must be bounded and redaction-safe.");
        }

        return stripped;
    }

    String displaySource() {
        return source == null ? "manual" : source;
    }

    public String legacyLabel() {
        return clientSessionId == null ? displaySource() : displaySource() + ":" + clientSessionId;
    }
}
