package dev.nathan.sbaagentic.recording.internal.application.port;

import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputPointer;
import dev.nathan.sbaagentic.recording.internal.domain.TranscriptEvidence;
import java.util.Collection;
import java.util.Map;

/** Reads the transcript records behind tool pointers; each transcript is scanned once per call. */
public interface ToolTranscriptReader {

    Map<ToolOutputPointer, TranscriptEvidence> read(Collection<ToolOutputPointer> pointers);
}
