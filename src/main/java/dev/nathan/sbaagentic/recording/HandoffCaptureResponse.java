package dev.nathan.sbaagentic.recording;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.List;

/**
 * What a handoff capture stored. Beyond the event identity it reports the loop accounting the
 * service did, so the caller can see what happened to every loop the replaced handoffs left open.
 *
 * @param openLoops the full list the handoff now holds: the caller's loops, then any carried forward
 * @param carried where each carried loop came from
 * @param closed each close that took effect: the caller's wording, or the loop's stored text when the
 *     close named only an id
 * @param unmatchedClosedLoops closes that named no earlier open loop, as the caller gave them
 * @param replaces the handoffs this one replaces
 * @param openLoopIds the id of each entry of {@code openLoops}, in the same order
 * @param setAside earlier loops this handoff neither kept nor closed; they are off the handoff but
 *     still on record, and can be closed or brought back by id
 * @param unresolved every id or wording the request used that named nothing, and why
 * @param hint what the caller should do next, when there is something to do
 * @param notTakenOver current handoffs of other sessions that the summary names and {@code takesOver}
 *     does not, whose open loops therefore stay where they are; absent when there are none
 */
// The warning comes first, so a caller reads it before the long lists.
@JsonPropertyOrder({"hint", "notTakenOver"})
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
        List<String> replaces,
        List<String> openLoopIds,
        List<SetAsideLoop> setAside,
        List<UnresolvedRef> unresolved,
        @JsonInclude(JsonInclude.Include.NON_NULL) String hint,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<NamedHandoff> notTakenOver) {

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
     * @param id the loop's id
     */
    public record CarriedLoop(String loop, String from, String origin, String since, String id) {}

    /**
     * A loop that left the chain's current handoff without being closed.
     *
     * @param reason {@code not-restated} when carry-forward does not apply, {@code cap} when the
     *     handoff already carried as many loops as it may
     */
    public record SetAsideLoop(String id, String loop, String reason) {}

    /**
     * A reference that named nothing usable.
     *
     * @param ref the id or wording as the caller gave it
     * @param where {@code openLoops}, {@code closedLoops} or {@code takesOver}
     * @param reason for example {@code unknown-id}, {@code no-such-loop}, {@code already-closed},
     *     {@code still-open}, {@code held-by <handoff>}, {@code superseded-by <id>}; for a handoff
     *     {@code unknown-handoff}, {@code ambiguous}, {@code checkpoint}, {@code own-session},
     *     {@code taken-over-already}, {@code replaced-by <handoff>} or {@code not-accounted}
     */
    public record UnresolvedRef(String ref, String where, String reason) {}

    /**
     * A handoff the summary names without taking it over.
     *
     * @param handoff its event id, as {@code takesOver} accepts it
     * @param openLoops how many open loops stay on it
     */
    public record NamedHandoff(String handoff, int openLoops) {}
}
