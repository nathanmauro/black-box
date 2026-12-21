package dev.nathan.sbaagentic.recording;

import java.util.List;

/**
 * What a handoff capture stored. Beyond the event identity it reports the loop accounting the
 * service did: {@code openLoops} is the full list the handoff now carries (the caller's loops, then
 * the ones carried forward), {@code carried} names where each carried loop came from, and
 * {@code unmatchedClosedLoops} lists closes that matched no earlier open loop, so the caller can
 * retry with the exact wording.
 */
public record HandoffCaptureResponse(
        String eventId,
        String sessionId,
        String source,
        String clientSessionId,
        String eventType,
        List<String> openLoops,
        List<CarriedLoop> carried,
        List<String> closed,
        List<String> unmatchedClosedLoops,
        List<String> replaces) {

    /** The event identity alone, as every other capture reports it. */
    public IngestResponse ingest() {
        return new IngestResponse(eventId, sessionId, source, clientSessionId, eventType);
    }

    /**
     * A loop carried forward unchanged.
     *
     * @param loop byte-identical text from the earlier handoff
     * @param from the handoff it was carried from
     * @param origin the handoff that first stated it
     * @param since when it was first stated, ISO-8601
     */
    public record CarriedLoop(String loop, String from, String origin, String since) {}
}
