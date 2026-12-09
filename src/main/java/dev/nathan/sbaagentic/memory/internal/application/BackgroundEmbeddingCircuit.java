package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Suppress automatic provider calls during an outage; one capture probes after the cooldown. */
final class BackgroundEmbeddingCircuit {
    private record Window(boolean open, long retryAtNanos) {}

    private static final long COOLDOWN_NANOS = Duration.ofSeconds(30).toNanos();
    private static final Window PROBING = new Window(true, 0);
    private final AtomicReference<Window> window = new AtomicReference<>(new Window(false, 0));
    private final LongSupplier nanoTime;

    BackgroundEmbeddingCircuit(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    Optional<EmbeddingVector> attempt(Supplier<Optional<EmbeddingVector>> provider) {
        Window observed = window.get();
        if (observed.open()
                && (observed == PROBING
                        || nanoTime.getAsLong() - observed.retryAtNanos() < 0
                        || !window.compareAndSet(observed, PROBING))) {

            return Optional.empty();
        }

        boolean healthy = false;
        try {
            var vector = provider.get();
            healthy = vector.isPresent();

            return vector;
        } finally {
            // Each recovery starts a new generation. An older call cannot change its state.
            if (!healthy) {
                window.compareAndSet(
                        observed.open() ? PROBING : observed, new Window(true, nanoTime.getAsLong() + COOLDOWN_NANOS));
            } else if (observed.open()) {
                window.set(new Window(false, 0));
            }
        }
    }
}
