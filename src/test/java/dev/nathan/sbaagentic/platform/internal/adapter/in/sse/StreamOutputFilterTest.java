package dev.nathan.sbaagentic.platform.internal.adapter.in.sse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class StreamOutputFilterTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void finishingAnUnwritableResponseCanCompleteWithoutFlushingTheSocketAgain(boolean networkError) throws Exception {
        var socket = new Socket();
        var request = new MockHttpServletRequest("GET", "/api/stream");
        var flushes = new AtomicInteger();
        var response = new MockHttpServletResponse() {
            @Override
            public ServletOutputStream getOutputStream() {
                return socket;
            }

            @Override
            public void flushBuffer() {
                flushes.incrementAndGet();
            }
        };
        var wrapped = new AtomicReference<HttpServletResponse>();
        var transport = new AtomicReference<StreamOutputFilter.Transport>();
        new StreamOutputFilter().doFilter(request, response, (req, res) -> {
            wrapped.set((HttpServletResponse) res);
            transport.set(StreamOutputFilter.transport((HttpServletRequest) req));
            res.getOutputStream().write(1);
            res.flushBuffer();
        });
        assertThat(socket.listener).isNull();
        transport.get().start();
        socket.ready = true;
        wrapped.get().getOutputStream().write(2);
        wrapped.get().flushBuffer();
        socket.ready = false;
        if (networkError) socket.listener.onError(new java.io.IOException("fixture"));
        wrapped.get().flushBuffer();
        assertThat(flushes.get()).isEqualTo(2);
    }

    @Test
    void containerCanFinishAReadinessCallbackWhileRegisteringOrCheckingTheStream() throws Exception {
        var socket = new Socket() {
            private void callbackOnAnotherThread() {
                Thread callback = Thread.ofPlatform().daemon().start(() -> {
                    try {
                        listener.onWritePossible();
                    } catch (java.io.IOException ex) {
                        throw new AssertionError(ex);
                    }
                });
                try {
                    assertThat(callback.join(Duration.ofMillis(500)))
                            .as("container readiness callback completed while the delivery worker called the servlet")
                            .isTrue();
                } catch (InterruptedException ex) {
                    throw new AssertionError(ex);
                }
            }

            @Override
            public void setWriteListener(WriteListener listener) {
                super.setWriteListener(listener);
                callbackOnAnotherThread();
            }

            @Override
            public boolean isReady() {
                callbackOnAnotherThread();

                return true;
            }
        };
        var output = new StreamOutputFilter.Output(socket);
        output.start();
        output.write(1);
        assertThat(socket.bytes.toByteArray()).containsExactly(1);
    }

    @Test
    void onlyOpeningFramesCanBeWrittenBeforeNonblockingOutputIsReady() throws Exception {
        var socket = new Socket();
        var output = new StreamOutputFilter.Output(socket);
        output.write(1);
        output.start();
        try (var workers = Executors.newSingleThreadExecutor()) {
            var delivered = workers.submit(() -> {
                output.write(2);

                return true;
            });
            assertThat(socket.checked.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(delivered).isNotDone();
            assertThat(socket.bytes.toByteArray()).containsExactly(1);
            socket.ready = true;
            socket.listener.onWritePossible();
            assertThat(delivered.get(1, TimeUnit.SECONDS)).isTrue();
            assertThat(socket.bytes.toByteArray()).containsExactly(1, 2);
        }
    }

    @Test
    void closingAWorkerInterruptsBackpressureAndDiscardsTheUnsentBytes() throws Exception {
        var socket = new Socket();
        var output = new StreamOutputFilter.Output(socket);
        output.start();
        var worker = Thread.ofPlatform().daemon().start(() -> {
            try {
                output.awaitReady();
            } catch (IllegalStateException expected) {
                // Shutdown interrupted the worker before the socket became ready.
            }
        });
        assertThat(socket.checked.await(1, TimeUnit.SECONDS)).isTrue();
        worker.interrupt();
        worker.join(1_000);
        assertThat(worker.isAlive()).isFalse();
        assertThat(output.failed()).isTrue();
        socket.ready = true;
        socket.listener.onWritePossible();
        assertThatThrownBy(() -> output.write(1)).isInstanceOf(IllegalStateException.class);
        assertThat(socket.bytes.size()).isZero();
    }

    @Test
    void socketErrorsAndProlongedBackpressureFailClosed() {
        var socket = new Socket();
        var output = new StreamOutputFilter.Output(socket);
        output.start();
        assertThatThrownBy(output::awaitReady).isInstanceOf(IllegalStateException.class);
        assertThat(output.failed()).isTrue();

        var second = new StreamOutputFilter.Output(new Socket());
        second.start();
        second.onError(new java.io.IOException("fixture"));
        assertThatThrownBy(second::awaitReady).isInstanceOf(IllegalStateException.class);
    }

    private static class Socket extends ServletOutputStream {
        final CountDownLatch checked = new CountDownLatch(1);
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        volatile boolean ready;
        WriteListener listener;

        @Override
        public boolean isReady() {
            checked.countDown();

            return ready;
        }

        @Override
        public void setWriteListener(WriteListener listener) {
            this.listener = listener;
        }

        @Override
        public void write(int value) {
            bytes.write(value);
        }
    }
}
