package dev.nathan.sbaagentic.platform.internal.adapter.in.sse;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Enable Servlet nonblocking writes after MVC has installed its SSE response handler. */
@Component
class StreamOutputFilter extends OncePerRequestFilter {
    private static final String STARTED = StreamOutputFilter.class.getName();

    @FunctionalInterface
    interface Transport {
        void start() throws InterruptedException;
    }

    static Transport transport(HttpServletRequest request) {
        return (Transport) request.getAttribute(STARTED);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().equals(request.getContextPath() + "/api/stream");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        var started = new CountDownLatch(1);
        var wrapper = new StreamResponse(response);
        Transport transport = () -> {
            started.await();
            wrapper.output.start();
        };
        request.setAttribute(STARTED, transport);
        try {
            chain.doFilter(request, wrapper);
        } finally {
            started.countDown();
        }
    }

    private static final class StreamResponse extends HttpServletResponseWrapper {
        private Output output;

        StreamResponse(HttpServletResponse response) {
            super(response);
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            if (output == null) output = new Output(super.getOutputStream());

            return output;
        }

        @Override
        public void flushBuffer() throws IOException {
            // Each SSE frame is flushed individually. A final empty MVC flush can arrive
            // after the last successful frame filled the socket.
            if (output != null) {
                if (output.skipFlush()) return;
                output.awaitReady();
            }
            super.flushBuffer();
            if (output != null) output.dirty = false;
        }
    }

    static final class Output extends ServletOutputStream implements WriteListener {
        private final ServletOutputStream socket;
        // A container callback can hold the socket lock. Wake the worker without making a
        // servlet call under our own monitor, and retain at most one readiness hint.
        private final ArrayBlockingQueue<Boolean> ready = new ArrayBlockingQueue<>(1);
        private volatile boolean asynchronous;
        private volatile boolean failed;
        private boolean dirty;

        Output(ServletOutputStream socket) {
            this.socket = socket;
        }

        void start() {
            asynchronous = true;
            try {
                socket.setWriteListener(this);
            } catch (RuntimeException ex) {
                failed = true;
                throw ex;
            }
        }

        boolean failed() {
            return failed;
        }

        boolean skipFlush() {
            return failed || (asynchronous && !dirty);
        }

        void awaitReady() {
            if (!asynchronous) return;
            long remaining = TimeUnit.SECONDS.toNanos(2);
            long deadline = System.nanoTime() + remaining;
            while (!failed) {
                if (socket.isReady()) return;
                if (remaining <= 0) break;
                try {
                    if (ready.poll(remaining, TimeUnit.NANOSECONDS) == null) break;
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
                remaining = deadline - System.nanoTime();
            }
            failed = true;
            throw new IllegalStateException("The stream is no longer writable.");
        }

        @Override
        public void write(int value) throws IOException {
            awaitReady();
            dirty = true;
            socket.write(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            awaitReady();
            dirty = true;
            socket.write(bytes, offset, length);
        }

        @Override
        public void flush() throws IOException {
            if (skipFlush()) return;
            awaitReady();
            socket.flush();
            dirty = false;
        }

        @Override
        public boolean isReady() {
            return socket.isReady();
        }

        @Override
        public void setWriteListener(WriteListener listener) {
            socket.setWriteListener(listener);
        }

        @Override
        public void onWritePossible() {
            ready.offer(true);
        }

        @Override
        public void onError(Throwable failure) {
            failed = true;
            ready.offer(true);
        }
    }
}
