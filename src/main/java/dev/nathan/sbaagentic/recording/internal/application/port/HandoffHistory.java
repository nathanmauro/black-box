package dev.nathan.sbaagentic.recording.internal.application.port;

import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Handoff;
import java.time.Instant;
import java.util.List;

/** Read port over stored handoffs for open-loop carry-forward. Lists are newest first unless one says otherwise. */
public interface HandoffHistory {

    /** Handoffs recorded under this client session id, from any source. */
    List<Handoff> sessionHandoffs(String clientSessionId, int limit);

    /** Handoffs whose id's first eight characters occur somewhere in {@code text}. */
    List<Handoff> namedIn(String text, int limit);

    /**
     * Handoffs observed strictly after {@code after} whose record contains {@code needle}, in the
     * summary or in what they replaced, oldest first: whoever took a handoff over comes before the
     * later handoffs that only pass its loops on.
     */
    List<Handoff> laterMentioning(String needle, Instant after, int limit);

    /** Handoffs observed at or after {@code since}. */
    List<Handoff> since(Instant since, int limit);
}
