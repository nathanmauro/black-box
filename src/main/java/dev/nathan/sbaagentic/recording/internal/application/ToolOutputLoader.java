package dev.nathan.sbaagentic.recording.internal.application;

import dev.nathan.sbaagentic.recording.internal.application.port.ToolOutputTrimStore;
import dev.nathan.sbaagentic.recording.internal.application.port.ToolTranscriptReader;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputRestorer;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim;
import dev.nathan.sbaagentic.recording.internal.domain.TranscriptEvidence;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Restores a trimmed tool event's original columns by re-reading its transcript. No redaction runs
 * on the restored text: Black Box is a local tool and transcript redaction is deferred.
 */
@Service
public class ToolOutputLoader {

    /** What a load produced. */
    public sealed interface Loaded permits Restored, NotTrimmed, Gone {}

    /** The verified original columns; {@code source} is "transcript" or, for lossless trims, "stored". */
    public record Restored(String eventId, ToolOutputTrim.Columns columns, String source) implements Loaded {}

    public record NotTrimmed(boolean eventExists) implements Loaded {}

    /** The original cannot be verified any more, for example because the transcript is gone. */
    public record Gone(String eventId, String reason) implements Loaded {}

    private final ToolOutputTrimStore store;
    private final ToolTranscriptReader transcripts;
    private final TransactionTemplate reads;

    public ToolOutputLoader(
            ToolOutputTrimStore store, ToolTranscriptReader transcripts, PlatformTransactionManager transactions) {
        this.store = store;
        this.transcripts = transcripts;
        this.reads = new TransactionTemplate(transactions);
        this.reads.setReadOnly(true);
    }

    public Loaded load(String eventId) {
        Optional<ToolOutputTrimStore.Trimmed> trimmed = reads.execute(status -> store.trimmed(eventId));
        if (trimmed == null || trimmed.isEmpty()) {
            boolean exists = Boolean.TRUE.equals(reads.execute(status -> store.eventExists(eventId)));

            return new NotTrimmed(exists);
        }
        ToolOutputTrim.Record record = trimmed.get().record();
        TranscriptEvidence evidence = TranscriptEvidence.found(List.of());
        if (record.needsTranscript()) {
            if (record.pointer() == null) {
                return new Gone(eventId, "no_pointer");
            }
            // Transcript reads happen outside any database transaction.
            evidence = transcripts.read(List.of(record.pointer())).get(record.pointer());
            if (evidence == null || !evidence.found()) {
                String reason =
                        evidence == null ? "unreadable" : evidence.status().name();

                return new Gone(eventId, reason.toLowerCase(Locale.ROOT));
            }
        }
        ToolOutputRestorer.Result result =
                ToolOutputRestorer.restore(trimmed.get().columns(), record, evidence);
        if (!result.ok()) {
            return new Gone(eventId, result.failure().name().toLowerCase(Locale.ROOT));
        }

        return new Restored(eventId, result.columns(), record.needsTranscript() ? "transcript" : "stored");
    }
}
