package dev.nathan.sbaagentic.platform.internal.adapter.in.sse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import jakarta.servlet.AsyncEvent;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Exercise actual emitter serialization and servlet lifecycle callbacks without a timer or database. */
class EventHeartbeatTest {
    private final EventBroadcaster broadcaster = new EventBroadcaster();

    @AfterEach
    void shutdown() {
        broadcaster.closeAll();
    }

    @Test
    void heartbeatsAreCommentsAndRecheckAuthorizationBeforeSending() throws Exception {
        var allowed = new AtomicBoolean(true);
        var stream = open(allowed::get);
        broadcaster.heartbeat();
        await().untilAsserted(() ->
                assertThat(stream.getResponse().getContentAsString()).isEqualTo(":connected\n\n:heartbeat\n\n"));
        allowed.set(false);
        broadcaster.heartbeat();
        await().untilAsserted(() -> assertThat(broadcaster.subscriberCount()).isZero());
        assertThat(stream.getAsyncResult(1000)).isNull();
        assertThat(stream.getResponse().getContentAsString()).isEqualTo(":connected\n\n:heartbeat\n\n");
    }

    @Test
    void completionTimeoutAndErrorEachRemoveTheirEmitterBeforeTheNextHeartbeat() throws Exception {
        for (String signal : new String[] {"complete", "timeout", "error"}) {
            var checks = new AtomicInteger();
            var stream = open(() -> {
                checks.incrementAndGet();

                return true;
            });
            var context = (MockAsyncContext) stream.getRequest().getAsyncContext();
            var event = new AsyncEvent(context, new IOException("fixture disconnect"));
            for (var listener : context.getListeners()) {
                switch (signal) {
                    case "complete" -> listener.onComplete(event);
                    case "timeout" -> listener.onTimeout(event);
                    case "error" -> listener.onError(event);
                }
            }
            int before = checks.get();
            assertThat(broadcaster.subscriberCount()).as(signal).isZero();
            broadcaster.heartbeat();
            assertThat(checks.get())
                    .as(signal + " leaves no stale heartbeat subscriber")
                    .isEqualTo(before);
        }
    }

    @Test
    void brokenSessionDoesNotStopOtherSubscribers() throws Exception {
        var broken = new AtomicBoolean(false);
        var failed = open(() -> {
            if (broken.get()) throw new IllegalStateException("fixture invalid session");

            return true;
        });
        var healthy = open(() -> true);
        broken.set(true);
        broadcaster.heartbeat();
        assertThat(failed.getAsyncResult(1000)).isNull();
        assertThat(broadcaster.subscriberCount()).isEqualTo(1);
        await().untilAsserted(() ->
                assertThat(healthy.getResponse().getContentAsString()).contains(":heartbeat\n\n"));
    }

    @Test
    void shutdownCompletesStreamsAndLeavesNoHeartbeatRecipients() throws Exception {
        var checks = new AtomicInteger();
        var stream = open(() -> {
            checks.incrementAndGet();

            return true;
        });
        broadcaster.closeAll();
        assertThat(stream.getAsyncResult(1000)).isNull();
        assertThat(broadcaster.subscriberCount()).isZero();
        int before = checks.get();
        broadcaster.heartbeat();
        assertThat(checks.get()).isEqualTo(before);
    }

    @Test
    void shutdownLetsAnInFlightFrameFinishBeforeCompletingTheStream() throws Exception {
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var converter = new StringHttpMessageConverter() {
            @Override
            protected void writeInternal(String text, HttpOutputMessage output) throws IOException {
                if (text.contains(":heartbeat")) {
                    writing.countDown();
                    try {
                        if (!release.await(2, TimeUnit.SECONDS)) {
                            throw new IOException("Frame was never released");
                        }
                    } catch (InterruptedException ex) {
                        interrupted.set(true);
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted while writing a frame", ex);
                    }
                }
                super.writeInternal(text, output);
            }
        };
        var mvc = MockMvcBuilders.standaloneSetup(new FixtureController(broadcaster, () -> true))
                .setMessageConverters(converter)
                .build();
        var stream = mvc.perform(get("/fixture-stream")).andReturn();
        broadcaster.heartbeat();
        assertThat(writing.await(2, TimeUnit.SECONDS)).isTrue();

        var shutdown = Thread.ofPlatform().start(broadcaster::stop);
        try {
            // Release the write only once shutdown has closed the queue to new frames.
            await().pollInterval(Duration.ofMillis(5))
                    .atMost(Duration.ofSeconds(1))
                    .until(() -> broadcaster.subscriberCount() == 0);
        } finally {
            release.countDown();
        }
        assertThat(shutdown.join(Duration.ofSeconds(1))).isTrue();
        assertThat(interrupted.get()).as("shutdown interrupted the frame write").isFalse();
        assertThat(stream.getAsyncResult(1000)).isNull();
        assertThat(stream.getResponse().getContentAsString()).isEqualTo(":connected\n\n:heartbeat\n\n");
    }

    @Test
    void streamsOpenedAfterShutdownBeganEndAfterTheirOpeningFrames() throws Exception {
        var attached = open(() -> true);
        broadcaster.start();

        broadcaster.stop();
        // A client that reconnects before Tomcat stops accepting must not hold shutdown open again.
        var reconnected = open(() -> true);

        assertThat(attached.getAsyncResult(1000)).isNull();
        assertThat(reconnected.getAsyncResult(1000)).isNull();
        assertThat(reconnected.getResponse().getContentAsString()).isEqualTo(":connected\n\n");
        assertThat(broadcaster.subscriberCount()).isZero();
        assertThat(broadcaster.isRunning()).isFalse();
        assertThat(broadcaster.getPhase()).isGreaterThan(WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE);
    }

    private MvcResult open(BooleanSupplier allowed) throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FixtureController(broadcaster, allowed))
                .build();

        return mvc.perform(get("/fixture-stream"))
                .andExpect(request().asyncStarted())
                .andReturn();
    }

    @RestController
    static class FixtureController {
        private final EventBroadcaster broadcaster;
        private final BooleanSupplier allowed;

        FixtureController(EventBroadcaster broadcaster, BooleanSupplier allowed) {
            this.broadcaster = broadcaster;
            this.allowed = allowed;
        }

        @GetMapping("/fixture-stream")
        SseEmitter stream() {
            return broadcaster.register(allowed);
        }
    }
}
