package dev.nathan.sbaagentic.recording.internal.application.port;

import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim;
import java.util.List;
import java.util.Optional;

/** Trim state lives in its own table, never inside the stored payload. */
public interface ToolOutputTrimStore {

    /** A row as read for trimming; {@code columns} are the exact stored values. */
    record Candidate(
            long rowid,
            String id,
            String source,
            String eventType,
            String observedAt,
            ToolOutputTrim.Columns columns) {}

    /** A trimmed row's current columns and the record that restores them. */
    record Trimmed(String id, ToolOutputTrim.Columns columns, ToolOutputTrim.Record record) {}

    /** Untrimmed tool-completion rows after {@code rowid}, ascending. */
    List<Candidate> candidatesAfter(long rowid, int limit);

    long cursor();

    void saveCursor(long rowid);

    /**
     * Writes the trimmed columns and their record, only if the row still holds exactly
     * {@code original}'s columns and has no trim yet. Returns false when it changed meanwhile.
     */
    boolean apply(Candidate original, ToolOutputTrim.Columns trimmed, ToolOutputTrim.Record record, String trimmedAt);

    Optional<Trimmed> trimmed(String eventId);

    boolean eventExists(String eventId);

    long eventsObservedSince(String instant);

    /** Size of the write-ahead log, or 0 when there is none. */
    long walBytes();

    void checkpointPassive();
}
