package dev.nathan.sbaagentic.platform.internal.adapter.in.sse;

import dev.nathan.sbaagentic.memory.BroadcastChanged;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Live notifications wake bounded, commit-ordered database drains. Payloads remain lightweight.
 *
 * <p>Subscriptions never finish on their own, and graceful web shutdown waits for every open
 * request. The broadcaster therefore stops in the phase just before that shutdown: it ends every
 * stream and ends new ones after their opening frames. Clients reconnect with their last ID.
 */
@Component
@EnableScheduling
public class EventBroadcaster implements SmartLifecycle {
    static final int REPLAY_LIMIT = 2_000;
    static final int MAX_SUBSCRIBERS = 32;
    static final int MAX_PENDING = 64;
    static final int SHUTDOWN_PHASE = WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE + 1;

    public record Frame(String cursor, StreamEvents.EventAppended payload) {}

    public record Page(List<Frame> frames, boolean more, String resetCursor) {}

    private enum Signal {
        REPLAY,
        HEARTBEAT
    }

    private record HintKey(String type, String scope, String key) {}

    private static final class Subscriber {
        final SseEmitter emitter = new SseEmitter(0L);
        final BooleanSupplier authorized;
        final Function<String, Page> feed;
        final CountDownLatch opened = new CountDownLatch(1);
        final LinkedHashMap<Object, Runnable> pending = new LinkedHashMap<>();
        Thread worker;
        final StreamOutputFilter.Transport transport;
        boolean complete;
        String cursor;
        volatile boolean closed;

        Subscriber(
                BooleanSupplier authorized,
                String cursor,
                Function<String, Page> feed,
                StreamOutputFilter.Transport transport) {
            this.transport = transport;
            this.authorized = authorized;
            this.cursor = cursor;
            this.feed = feed;
        }
    }

    private final List<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    private final Semaphore slots;
    private volatile boolean running;
    private volatile boolean stopping;

    public EventBroadcaster() {
        this(MAX_SUBSCRIBERS);
    }

    @Autowired
    EventBroadcaster(@Value("${sba.stream.max-subscribers:32}") int maximum) {
        if (maximum < 1 || maximum > 256) {
            throw new IllegalArgumentException("sba.stream.max-subscribers must be between 1 and 256.");
        }
        slots = new Semaphore(maximum);
    }

    public SseEmitter register() {
        return register(() -> true);
    }
    // Isolated non-durable streams used by authorization/heartbeat fixtures.
    public SseEmitter register(BooleanSupplier authorized) {
        return register(authorized, null, false, null);
    }

    public SseEmitter register(BooleanSupplier authorized, String cursor, boolean reset, Function<String, Page> feed) {
        return register(authorized, cursor, reset, feed, null);
    }

    SseEmitter register(
            BooleanSupplier authorized,
            String cursor,
            boolean reset,
            Function<String, Page> feed,
            StreamOutputFilter.Transport transport) {
        Subscriber subscriber = new Subscriber(authorized, cursor, feed, transport);
        subscriber.emitter.onCompletion(() -> forget(subscriber));
        subscriber.emitter.onTimeout(() -> forget(subscriber));
        subscriber.emitter.onError(ex -> forget(subscriber));
        synchronized (subscribers) {
            if (stopping) {
                send(subscriber, SseEmitter.event().comment("connected"));
                if (cursor != null) checkpoint(subscriber);
                subscriber.emitter.complete();

                return subscriber.emitter;
            }
            if (!slots.tryAcquire()) {
                throw new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE, "Stream capacity reached; retry later.");
            }
            subscriber.worker =
                    Thread.ofPlatform().daemon().name("blackbox-sse").unstarted(() -> dispatch(subscriber));
            subscribers.add(subscriber);
            subscriber.worker.start();
        }
        // Keep opening frames small. Once MVC initializes nonblocking output, the worker
        // replays from the committed anchor and processes wakeups received in the gap.
        try {
            send(subscriber, SseEmitter.event().comment("connected"));
            if (reset) {
                reset(subscriber, cursor);
            } else {
                if (cursor != null) checkpoint(subscriber);
                if (transport == null) drain(subscriber);
            }
        } finally {
            subscriber.opened.countDown();
        }

        return subscriber.emitter;
    }

    public void publishEventAppended(StreamEvents.EventAppended payload) {
        publishEventAppended(() -> payload);
    }

    public void publishEventAppended(Supplier<StreamEvents.EventAppended> payloadSupplier) {
        if (subscribers.isEmpty()) return;

        var payload = new SharedPayload<>(payloadSupplier);
        for (Subscriber subscriber : subscribers) {
            if (subscriber.feed != null) {
                offer(subscriber, Signal.REPLAY, () -> drain(subscriber));
            } else {
                offer(subscriber, new Object(), () -> sendHint(subscriber, "event.appended", payload));
            }
        }
    }

    public void publishSessionUpdated(StreamEvents.SessionUpdated payload) {
        publishSessionUpdated(payload.sessionId(), () -> payload);
    }

    public void publishSessionUpdated(Supplier<StreamEvents.SessionUpdated> payloadSupplier) {
        publish("session.updated", new Object(), payloadSupplier);
    }

    void publishSessionUpdated(String sessionId, Supplier<StreamEvents.SessionUpdated> payloadSupplier) {
        publish("session.updated", new HintKey("session", null, sessionId), payloadSupplier);
    }

    /** Transient refresh hint: the payload names what changed; clients reload the broadcast list. */
    public void publishBroadcastChanged(BroadcastChanged payload) {
        publish("broadcast.changed", new HintKey("broadcast", payload.projectScope(), payload.key()), () -> payload);
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 15_000)
    void heartbeat() {
        for (Subscriber subscriber : subscribers) {
            offer(subscriber, Signal.HEARTBEAT, () -> {
                drain(subscriber);
                send(subscriber, SseEmitter.event().comment("heartbeat"));
            });
        }
    }

    private void drain(Subscriber subscriber) {
        if (subscriber.closed || subscriber.feed == null) return;

        try {
            Page page = subscriber.feed.apply(subscriber.cursor);
            if (page.resetCursor() != null) {
                reset(subscriber, page.resetCursor());

                return;
            }
            for (Frame frame : page.frames()) {
                if (frame.payload() != null
                        && !send(
                                subscriber,
                                SseEmitter.event()
                                        .id(frame.cursor())
                                        .name("event.appended")
                                        .data(frame.payload(), MediaType.APPLICATION_JSON))) return;
                if (subscriber.closed) return;

                subscriber.cursor = frame.cursor();
            }
            // Carries progress through deleted payloads/time-filtered positions as well.
            if (!page.frames().isEmpty()) checkpoint(subscriber);
            if (page.more()) {
                send(
                        subscriber,
                        SseEmitter.event()
                                .name("replay.more")
                                .data(Map.of("cursor", subscriber.cursor), MediaType.APPLICATION_JSON));
                close(subscriber);
            }
        } catch (RuntimeException failure) {
            // Native EventSource retries from its last successfully delivered ID.
            close(subscriber);
        }
    }

    private void checkpoint(Subscriber subscriber) {
        send(
                subscriber,
                SseEmitter.event()
                        .id(subscriber.cursor)
                        .name("stream.checkpoint")
                        .data(Map.of("cursor", subscriber.cursor), MediaType.APPLICATION_JSON));
    }

    private void reset(Subscriber subscriber, String cursor) {
        subscriber.cursor = cursor;
        send(
                subscriber,
                SseEmitter.event()
                        .id(cursor)
                        .name("replay.reset")
                        .data(Map.of("reason", "cursor-unavailable", "cursor", cursor), MediaType.APPLICATION_JSON));
        close(subscriber);
    }

    private void publish(String name, Object key, Supplier<?> payloadSupplier) {
        if (subscribers.isEmpty()) return;

        SharedPayload<?> payload = new SharedPayload<>(payloadSupplier);
        for (Subscriber subscriber : subscribers) {
            offer(subscriber, key, () -> sendHint(subscriber, name, payload));
        }
    }

    private void sendHint(Subscriber subscriber, String name, SharedPayload<?> payload) {
        send(subscriber, SseEmitter.event().name(name).data(payload.get(), MediaType.APPLICATION_JSON));
    }

    private static final class SharedPayload<T> {
        private final FutureTask<T> value;

        SharedPayload(Supplier<T> supplier) {
            value = new FutureTask<>(supplier::get);
        }

        T get() {
            value.run();
            try {
                return value.get();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while awaiting a stream hint.", ex);
            } catch (ExecutionException ex) {
                throw new IllegalStateException("Could not create a stream hint.", ex.getCause());
            }
        }
    }

    private void offer(Subscriber subscriber, Object key, Runnable action) {
        synchronized (subscriber.pending) {
            if (subscriber.closed) return;

            if (subscriber.pending.size() < MAX_PENDING || subscriber.pending.containsKey(key)) {
                subscriber.pending.put(key, action);
                subscriber.pending.notifyAll();

                return;
            }
        }
        // A lagging subscriber reconnects with its last durable cursor. Capture never waits for I/O.
        close(subscriber);
    }

    private void dispatch(Subscriber subscriber) {
        try {
            subscriber.opened.await();
            if (subscriber.transport != null && !subscriber.closed) {
                subscriber.transport.start();
                drain(subscriber);
            }
            while (true) {
                Runnable action;
                synchronized (subscriber.pending) {
                    while (!subscriber.closed && subscriber.pending.isEmpty()) subscriber.pending.wait();
                    if (subscriber.closed) return;

                    action = subscriber.pending.pollFirstEntry().getValue();
                }
                action.run();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ex) {
            close(subscriber);
        } finally {
            if (subscriber.complete) {
                try {
                    subscriber.emitter.complete();
                } catch (RuntimeException ignored) {
                    // Servlet completion can arrive concurrently.
                }
            }
            subscribers.remove(subscriber);
            slots.release();
        }
    }

    private void forget(Subscriber subscriber) {
        terminate(subscriber, false);
    }

    private void close(Subscriber subscriber) {
        terminate(subscriber, true);
    }

    private void terminate(Subscriber subscriber, boolean complete) {
        if (markClosed(subscriber, complete)) interruptWorker(subscriber);
    }

    private static boolean markClosed(Subscriber subscriber, boolean complete) {
        synchronized (subscriber.pending) {
            if (subscriber.closed) return false;

            subscriber.complete = complete;
            subscriber.closed = true;
            subscriber.pending.clear();
            subscriber.pending.notifyAll();

            return true;
        }
    }

    private static void interruptWorker(Subscriber subscriber) {
        Thread worker = subscriber.worker;
        if (worker != null && worker != Thread.currentThread() && worker.isAlive()) worker.interrupt();
    }

    private boolean send(Subscriber subscriber, SseEmitter.SseEventBuilder event) {
        if (subscriber.closed) return false;

        try {
            if (!subscriber.authorized.getAsBoolean()) {
                close(subscriber);

                return false;
            }
            subscriber.emitter.send(event);

            return true;
        } catch (IOException ex) {
            forget(subscriber); // servlet container owns completion after failed network write
        } catch (RuntimeException ex) {
            close(subscriber);
        }

        return false;
    }

    @Override
    public void start() {
        stopping = false;
        running = true;
    }

    /** Ends every stream before graceful shutdown starts waiting for open requests. */
    @Override
    public void stop() {
        synchronized (subscribers) {
            stopping = true;
            running = false;
        }
        closeAll();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return SHUTDOWN_PHASE;
    }

    @PreDestroy
    void closeAll() {
        List<Subscriber> closing = List.copyOf(subscribers);
        // Interrupting a socket flush truncates the HTTP response. Stop accepting frames and
        // give in-flight writes the existing shared shutdown budget before cancelling stragglers.
        closing.forEach(subscriber -> markClosed(subscriber, true));
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        for (Subscriber subscriber : closing) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try {
                if (Thread.currentThread() != subscriber.worker) {
                    TimeUnit.NANOSECONDS.timedJoin(subscriber.worker, remaining);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        closing.forEach(EventBroadcaster::interruptWorker);
    }

    int subscriberCount() {
        return (int)
                subscribers.stream().filter(subscriber -> !subscriber.closed).count();
    }
}
