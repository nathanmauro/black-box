package dev.nathan.sbaagentic.memory.internal.application.port;

import java.time.Instant;
import java.util.List;

/** Progress for the optional event embedding projection, independent of search or SSE acknowledgments. */
public interface EmbeddingProjectionLog {
    int MAX_ATTEMPTS = 5;
    int MAX_RETAINED_FAILURES = 256;

    record Window(String generation, long start, long after) {}

    record Entry(long position, String eventId, String eventType) {}

    record Page(Window window, List<Entry> entries) {}

    record Retry(String generation, long position, String eventId, int attempts) {}

    long configure(boolean enabled);

    void delayProviderUntil(long millis);

    Page nextPage(int limit);

    void advance(Window window, long position, String failedEventId, Instant retryAt);

    List<Retry> due(Instant now, int limit);

    void complete(Retry retry);

    void postpone(Retry retry, Instant retryAt, boolean failed);
}
