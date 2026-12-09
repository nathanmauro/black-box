package dev.nathan.sbaagentic.memory.internal.application.port;

import dev.nathan.sbaagentic.memory.internal.application.ReportedBroadcastActor;
import java.time.Instant;
import java.util.Optional;

public interface LocalRefProofs {
    record Entry(LocalCommitReachability.Armed armed, String observedTip, Instant resolvedAt) {}

    Optional<Entry> find(LocalCommitReachability.Binding binding);

    Entry armIfOpen(LocalCommitReachability.Armed armed);

    Entry closeIfOpen(Entry original, Optional<String> observedTip, Instant now, ReportedBroadcastActor actor);
}
