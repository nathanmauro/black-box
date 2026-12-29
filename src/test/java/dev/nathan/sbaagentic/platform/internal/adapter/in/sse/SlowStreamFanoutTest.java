package dev.nathan.sbaagentic.platform.internal.adapter.in.sse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.nathan.sbaagentic.memory.BroadcastChanged;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class SlowStreamFanoutTest {
    private static final EventBroadcaster.Page EMPTY = new EventBroadcaster.Page(List.of(), false, null);

    @Test
    void wakeupsCoalesceAndACaptureDuringTheReadGetsAnotherPass() throws Exception {
        var hub = new EventBroadcaster();
        var committed = new AtomicInteger();
        var reads = new AtomicInteger();
        var lastRead = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var hints = new AtomicInteger();
        try {
            hub.register(() -> true, "0", false, cursor -> {
                int snapshot = committed.get();
                if (reads.incrementAndGet() == 2) {
                    entered.countDown();
                    awaitGate(release);
                }
                lastRead.set(snapshot);

                return new EventBroadcaster.Page(
                        List.of(new EventBroadcaster.Frame(Integer.toString(snapshot), null)), false, null);
            });
            committed.incrementAndGet();
            hub.publishEventAppended(() -> null);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            for (int i = 2; i <= 1_000; i++) {
                committed.incrementAndGet();
                hub.publishEventAppended(() -> null);
                hub.publishSessionUpdated("fixture", () -> {
                    hints.incrementAndGet();

                    return new StreamEvents.SessionUpdated(
                            "fixture", "manual", "fixture", null, 1_000, null, null, List.of());
                });
            }
            release.countDown();
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                assertThat(lastRead.get()).isEqualTo(1_000);
                assertThat(hints.get()).isOne();
            });
            assertThat(reads.get()).isEqualTo(3);
        } finally {
            release.countDown();
            hub.closeAll();
        }
    }

    @Test
    void tooManyDistinctHintsCloseOnlyTheSlowRecipientAndShutdownInterruptsAHeldRead() throws Exception {
        var hub = new EventBroadcaster();
        var slow = new AtomicBoolean();
        var entered = new CountDownLatch(1);
        var blocked = new CountDownLatch(1);
        try {
            hub.register(() -> true, "0", false, cursor -> {
                if (slow.get()) {
                    entered.countDown();
                    awaitGate(blocked);
                }

                return EMPTY;
            });
            slow.set(true);
            hub.publishEventAppended(() -> null);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var healthyWrites = new LinkedBlockingQueue<Boolean>();
            hub.register(() -> {
                healthyWrites.add(true);

                return true;
            });
            healthyWrites.clear();
            for (int i = 0; i <= EventBroadcaster.MAX_PENDING; i++) {
                hub.publishBroadcastChanged(new BroadcastChanged("/fixture", "key-" + i, "tentacle", "set"));
                assertThat(healthyWrites.poll(1, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(hub.subscriberCount()).isOne();
            hub.closeAll();

            var secondRead = new CountDownLatch(1);
            var interrupted = new CountDownLatch(1);
            var holdSecond = new AtomicBoolean();
            hub.register(() -> true, "0", false, cursor -> {
                if (holdSecond.get()) {
                    secondRead.countDown();
                    awaitGate(blocked);
                    if (Thread.currentThread().isInterrupted()) interrupted.countDown();
                }

                return EMPTY;
            });
            holdSecond.set(true);
            hub.publishEventAppended(() -> null);
            assertThat(secondRead.await(2, TimeUnit.SECONDS)).isTrue();
            long before = System.nanoTime();
            hub.stop();
            assertThat(Duration.ofNanos(System.nanoTime() - before)).isLessThan(Duration.ofSeconds(1));
            assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(hub.subscriberCount()).isZero();
        } finally {
            blocked.countDown();
            hub.closeAll();
        }
    }

    @Test
    void streamCapacityReservesWorkerSlotsUntilTheConnectionFinishes() {
        var hub = new EventBroadcaster();
        try {
            for (int i = 0; i < EventBroadcaster.MAX_SUBSCRIBERS; i++) hub.register();
            assertThatThrownBy(hub::register).isInstanceOf(ResponseStatusException.class);
            hub.closeAll();
            hub.register();
            assertThat(hub.subscriberCount()).isOne();
        } finally {
            hub.closeAll();
        }
    }

    private static void awaitGate(CountDownLatch gate) {
        try {
            gate.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 8})
    void oneHeldReplayCannotHoldPublishersOrAnotherSubscriber(int subscribers) throws Exception {
        var hub = new EventBroadcaster();
        var measuring = new AtomicBoolean();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var healthy = new CountDownLatch(subscribers - 1);
        var slowReads = new AtomicInteger();
        hub.register(() -> true, "0", false, cursor -> {
            if (measuring.get()) {
                slowReads.incrementAndGet();
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }

            return EMPTY;
        });
        for (int i = 1; i < subscribers; i++) {
            var delivered = new AtomicBoolean();
            hub.register(() -> true, "0", false, cursor -> {
                if (measuring.get() && delivered.compareAndSet(false, true)) {
                    healthy.countDown();
                }

                return EMPTY;
            });
        }
        measuring.set(true);
        try (var workers = Executors.newFixedThreadPool(8)) {
            try {
                var done = new CountDownLatch(32);
                for (int i = 0; i < 32; i++) {
                    workers.submit(() -> {
                        hub.publishEventAppended(() -> null);
                        done.countDown();
                    });
                }
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(done.await(1, TimeUnit.SECONDS))
                        .as("capture callbacks returned while one stream was held; completed=%s", 32 - done.getCount())
                        .isTrue();
                assertThat(healthy.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(slowReads.get()).isOne();
            } finally {
                release.countDown();
                hub.closeAll();
            }
        }
    }
}
