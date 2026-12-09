package dev.nathan.sbaagentic.recording;

/** Canonical event text selected without reading tool payloads or metadata. */
public record EventTextExcerpt(
        String eventId, String sessionId, String source, String eventType, String observedAt, String text) {}
