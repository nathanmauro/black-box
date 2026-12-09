package dev.nathan.sbaagentic.platform.internal.adapter.in.sse;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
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
            // MVC completes the async request by doing one final flush. A discarded response
            // has no further useful bytes; let completion release the request promptly.
            if (output != null) {
                if (output.failed()) return;
                output.awaitReady();
            }
            super.flushBuffer();
        }
    }

    static final class Output extends ServletOutputStream implements WriteListener {
        private final ServletOutputStream socket;
        private boolean asynchronous;
        private boolean failed;

        Output(ServletOutputStream socket) {
            this.socket = socket;
        }

        synchronized void start() {
            asynchronous = true;
            try {
                socket.setWriteListener(this);
            } catch (RuntimeException ex) {
                failed = true;
                throw ex;
            }
        }

        synchronized boolean failed() {
            return failed;
        }

        synchronized void awaitReady() {
            if (!asynchronous) return;
            long remaining = TimeUnit.SECONDS.toNanos(2);
            long deadline = System.nanoTime() + remaining;
            while (!failed) {
                if (socket.isReady()) return;
                if (remaining <= 0) break;
                try {
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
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
            socket.write(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            awaitReady();
            socket.write(bytes, offset, length);
        }

        @Override
        public void flush() throws IOException {
            awaitReady();
            socket.flush();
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
        public synchronized void onWritePossible() {
            notifyAll();
        }

        @Override
        public synchronized void onError(Throwable failure) {
            failed = true;
            notifyAll();
        }
    }
}
