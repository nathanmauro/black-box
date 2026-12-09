package dev.nathan.sbaagentic.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.util.unit.DataSize;
import org.springframework.web.context.request.ServletWebRequest;

class SnapshotCacheTest {

    private final AtomicLong epoch = new AtomicLong();
    private final SnapshotCache cache =
            new SnapshotCache(new ObjectMapper(), Optional.of(() -> OptionalLong.of(epoch.get())), Optional.empty());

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
    void compressedBytesShareTheCacheBudgetAndAreReusedByReference() {
        var server = new ServerProperties();
        server.getCompression().setEnabled(true);
        var cache = new SnapshotCache(new ObjectMapper(), Optional.of(() -> OptionalLong.of(1)), Optional.of(server));
        var raw = new MockHttpServletRequest();
        raw.addHeader(HttpHeaders.ACCEPT_ENCODING, "gzip");
        var request = new ServletWebRequest(raw);
        byte[] noise = new byte[256 * 1024];
        new Random(19).nextBytes(noise);
        String body = Base64.getEncoder().encodeToString(noise);
        var first = cache.json(0, request, () -> body);
        var repeat = cache.json(0, request, () -> {
            throw new AssertionError("unexpected reload");
        });
        assertThat(first.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip");
        assertThat(repeat.getBody()).isSameAs(first.getBody());
        var reads = new AtomicInteger();
        for (int i = 1; i <= 32; i++) {
            cache.json(i, request, () -> body);
        }
        // Identity bytes alone fit; including compressed variants must evict the oldest key.
        cache.json(0, request, () -> {
            reads.incrementAndGet();

            return body;
        });
        assertThat(reads).hasValue(1);
    }

    @Test
    void customConnectorPoliciesSmallResponsesAndLargeSnapshotsKeepStreamingCompression() {
        var server = new ServerProperties();
        var raw = new MockHttpServletRequest();
        raw.addHeader(HttpHeaders.ACCEPT_ENCODING, "gzip");
        var request = new ServletWebRequest(raw);
        var enabled = server.getCompression();
        String text = "data".repeat(1000);
        java.util.function.Consumer<String> delegated = value -> {
            var cache =
                    new SnapshotCache(new ObjectMapper(), Optional.of(() -> OptionalLong.of(1)), Optional.of(server));
            assertThat(cache.json(value.length(), request, () -> value)
                            .getHeaders()
                            .getFirst(HttpHeaders.CONTENT_ENCODING))
                    .isNull();
        };
        delegated.accept(text);
        enabled.setEnabled(true);
        enabled.setMinResponseSize(DataSize.ofKilobytes(5));
        delegated.accept(text);
        enabled.setMinResponseSize(DataSize.ofBytes(1));
        delegated.accept("x".repeat(8 * 1024 * 1024));
        enabled.setExcludedUserAgents(new String[] {"fixture"});
        delegated.accept(text);
        enabled.setExcludedUserAgents(null);
        enabled.setMimeTypes(new String[] {"text/plain"});
        delegated.accept(text);
    }

    @Test
    void neverReusesUnverifiableEpochsAndBoundsDistinctKeys() {
        var absent = new SnapshotCache(new ObjectMapper(), Optional.of(OptionalLong::empty), Optional.empty());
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
