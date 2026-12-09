package dev.nathan.sbaagentic.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class SnapshotCacheTest {

    private final AtomicLong epoch = new AtomicLong();
    private final SnapshotCache cache =
            new SnapshotCache(new ObjectMapper(), Optional.of(() -> OptionalLong.of(epoch.get())));

    @Test
    void commitsDuringLoadAndFailuresNeverCacheThePreviousResult() {
        var first = cache.json("key", () -> {
            epoch.incrementAndGet();

            return "earlier";
        });
        var second = cache.json("key", () -> "fresh");
        assertThat(first.getHeaders().getETag())
                .startsWith("W/\"")
                .isNotEqualTo(second.getHeaders().getETag());
        assertThat(cache.json("key", () -> {
                            throw new AssertionError("already cached");
                        })
                        .getBody())
                .isEqualTo(second.getBody());
        epoch.incrementAndGet();
        assertThatThrownBy(() -> cache.json("key", () -> {
                    throw new IllegalStateException("failure");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(cache.json("key", () -> "recovered").getBody()).asString().contains("recovered");
    }

    @Test
    void sameKeyPollBurstPerformsOneLoadAndTheNextGenerationRefreshesOnce() throws Exception {
        var calls = new AtomicInteger();
        var start = new CountDownLatch(1);
        Supplier<?> load = () -> List.of(calls.incrementAndGet());
        try (var workers = Executors.newFixedThreadPool(8)) {
            var futures = new ArrayList<Future<String>>();
            for (int i = 0; i < 8; i++) {
                futures.add(workers.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);

                    return cache.json("same", load).getHeaders().getETag();
                }));
            }
            start.countDown();
            String tag = futures.getFirst().get(5, TimeUnit.SECONDS);
            for (var future : futures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isEqualTo(tag);
            }
            assertThat(calls).hasValue(1);
            epoch.incrementAndGet();
            assertThat(cache.json("same", load).getHeaders().getETag()).isNotEqualTo(tag);
            assertThat(calls).hasValue(2);
        }
    }

    @Test
    void neverReusesUnverifiableEpochsAndBoundsDistinctKeys() {
        var absent = new SnapshotCache(new ObjectMapper(), Optional.of(OptionalLong::empty));
        var calls = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            absent.json("same", calls::incrementAndGet);
        }
        assertThat(calls).hasValue(3);
        for (int i = 0; i < 130; i++) {
            cache.json(i, calls::incrementAndGet);
        }
        cache.json(0, calls::incrementAndGet);
        assertThat(calls).hasValue(134);
    }
}
