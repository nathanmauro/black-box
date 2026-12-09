package dev.nathan.sbaagentic.memory.internal.application.port;

import java.time.Instant;
import java.util.Optional;

/** An on-demand observation of a direct, local Git ref for one exact tentacle generation. */
public interface LocalCommitReachability {
    record Binding(String broadcastId, Instant version, String project) {}

    record Armed(Binding binding, String repository, String ref, String source, String baseline) {}

    Armed arm(Binding binding, String ref, String source);

    /** Empty means the examined tip descends from the baseline and still lacks the source. */
    Optional<String> observedTip(Binding current, Armed armed);

    /** Unavailable evidence leaves the tentacle open. This message contains no local path or output. */
    final class Unavailable extends RuntimeException {
        public Unavailable(String reason) {
            super(reason);
        }
    }
}
