package dev.nathan.sbaagentic.memory.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class BackgroundEmbeddingCircuitTest {
    private static final Optional<EmbeddingVector> VECTOR = Optional.of(new EmbeddingVector("test", new float[] {1}));
    private final AtomicLong now = new AtomicLong();
    private final BackgroundEmbeddingCircuit circuit = new BackgroundEmbeddingCircuit(now::get);

    @Test
    void failedRecoveryProbeStartsAnotherCooldown() {
        assertThat(circuit.attempt(Optional::empty)).isEmpty();
        now.set(Duration.ofSeconds(30).toNanos() - 1);
        assertSuppressed();
        now.incrementAndGet();
        assertThatThrownBy(() -> circuit.attempt(() -> {
                    throw new TextEmbeddingUnavailable("fixture");
                }))
                .isInstanceOf(TextEmbeddingUnavailable.class);
        assertSuppressed();
        now.addAndGet(Duration.ofSeconds(30).toNanos());
        assertThat(circuit.attempt(() -> VECTOR)).isEqualTo(VECTOR);
        assertThat(circuit.attempt(() -> VECTOR)).isEqualTo(VECTOR);
    }

    @Test
    void oneRecoveryProbeRunsAndOlderSuccessCannotClearAnOutage() throws Exception {
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var older = workers.submit(() -> circuit.attempt(() -> waitForRelease(entered, release)));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(circuit.attempt(Optional::empty)).isEmpty();
            } finally {
                release.countDown();
            }
            assertThat(older.get(5, TimeUnit.SECONDS)).isEqualTo(VECTOR);
            assertSuppressed();
            now.addAndGet(Duration.ofSeconds(30).toNanos());
            var probing = new CountDownLatch(1);
            var recovered = new CountDownLatch(1);
            var first = workers.submit(() -> circuit.attempt(() -> waitForRelease(probing, recovered)));
            try {
                assertThat(probing.await(5, TimeUnit.SECONDS)).isTrue();
                assertSuppressed();
            } finally {
                recovered.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(VECTOR);
            assertThat(circuit.attempt(() -> VECTOR)).isEqualTo(VECTOR);
        }
    }

    private void assertSuppressed() {
        assertThat(circuit.attempt(() -> {
                    throw new AssertionError("suppressed provider call");
                }))
                .isEmpty();
    }

    @Test
    void lateFailureFromBeforeRecoveryCannotReopenTheCircuit() throws Exception {
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var older = workers.submit(() -> circuit.attempt(() -> {
                waitForRelease(entered, release);

                return Optional.empty();
            }));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(circuit.attempt(Optional::empty)).isEmpty();
                now.addAndGet(Duration.ofSeconds(30).toNanos());
                assertThat(circuit.attempt(() -> VECTOR)).isEqualTo(VECTOR);
            } finally {
                release.countDown();
            }
            assertThat(older.get(5, TimeUnit.SECONDS)).isEmpty();
            assertThat(circuit.attempt(() -> VECTOR)).isEqualTo(VECTOR);
        }
    }

    private static Optional<EmbeddingVector> waitForRelease(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }

        return VECTOR;
    }
}
