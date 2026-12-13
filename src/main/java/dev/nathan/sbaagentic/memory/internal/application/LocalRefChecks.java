package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.memory.internal.application.port.BroadcastStore;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability.Binding;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability.Unavailable;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalRefProofs;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalRefProofs.Entry;
import dev.nathan.sbaagentic.recording.IngestionRedactor;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "sba.broadcasts.local-ref.enabled", havingValue = "true")
public class LocalRefChecks {
    private final BroadcastStore broadcasts;
    private final LocalCommitReachability git;
    private final LocalRefProofs proofs;
    private final IngestionRedactor redactor;
    private final Clock clock;

    public LocalRefChecks(
            BroadcastStore broadcasts,
            LocalCommitReachability git,
            LocalRefProofs proofs,
            IngestionRedactor redactor,
            Clock clock) {
        this.broadcasts = broadcasts;
        this.git = git;
        this.proofs = proofs;
        this.redactor = redactor;
        this.clock = clock;
    }

    public Entry arm(String id, Instant version, String ref, String source) {
        var row = generation(id, version);
        if (row.clearedAt() != null || ref == null || source == null || !ref.equals(redactor.redact(ref))) {
            throw new Unavailable("The open tentacle and an unchanged redaction-safe ref are required.");
        }
        Binding binding = new Binding(id, version, row.projectScope());
        var existing = proofs.find(binding);
        if (existing.isPresent()) {
            Entry prior = existing.get();
            if (!ref.equals(prior.armed().ref()) || !source.equals(prior.armed().source())) {
                throw new Unavailable("This version already has a different armed condition.");
            }

            return proofs.armIfOpen(prior.armed());
        }

        return proofs.armIfOpen(git.arm(binding, ref, source));
    }

    public Entry check(String id, Instant version, String source, String session) {
        var actor = ReportedBroadcastActor.read(source, session, redactor);
        var row = generation(id, version);
        Binding binding = new Binding(id, version, row.projectScope());
        Entry entry = proofs.find(binding).orElseThrow(() -> new Unavailable("This version has no armed condition."));
        if (entry.observedTip() != null) {
            return entry;
        }
        if (row.clearedAt() != null) {
            throw new Unavailable("This tentacle is already closed.");
        }

        // Git runs outside both database write transactions. The final CAS rechecks the generation.
        return proofs.closeIfOpen(entry, git.observedTip(binding, entry.armed()), clock.instant(), actor);
    }

    private BroadcastStore.StoredBroadcast generation(String id, Instant version) {
        return broadcasts
                .byId(id)
                .filter(row -> "tentacle".equals(row.kind()) && Objects.equals(row.updatedAt(), version))
                .orElseThrow(() -> new Unavailable("The requested tentacle generation is unavailable."));
    }
}
