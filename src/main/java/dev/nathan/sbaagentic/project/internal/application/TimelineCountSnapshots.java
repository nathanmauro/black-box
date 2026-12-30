package dev.nathan.sbaagentic.project.internal.application;

import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore.CountedSession;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore.StorylineSlice;
import dev.nathan.sbaagentic.recording.SqliteReadInterrupt;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Storyline counts for the first timeline page. PostgreSQL can count the indexed storyline
 * directly. SQLite uses per-session counts to stay within its read budget.
 *
 * <p>One whole-project count reads every project row: 3.3 s cold for a 64,000-event project on a
 * 20 GB ledger, past the 2 s read budget. A count here is instead a sum of small reads: a batch
 * of small sessions per read, and a long session in slices of {@link #SLICE_EVENTS} events, so no
 * read approaches the budget. Each session's count is kept once it has been quiet for
 * {@link #QUIET_AFTER} and reused while its last-seen time and its event count in the session
 * index are unchanged, so a later count reads the session index and rereads only the active or
 * changed sessions and the project's saved melds.
 *
 * <p>The first page starts the count (or joins the one already running) before it reads its rows,
 * and waits for it until {@link #FIRST_PAGE_WAIT} after the request began, or only
 * {@link #KNOWN_COUNT_WAIT} once a recent count exists. A count still running
 * then finishes in the background; the page carries the last exact count, at most
 * {@link #SERVE_STALE_FOR} old, or null. Sessions counted before a failure stay cached, so the
 * next count resumes rather than restarts.
 */
@Component
public class TimelineCountSnapshots {

    static final Duration FIRST_PAGE_WAIT = Duration.ofSeconds(1);

    /**
     * The wait once a count is known. A project that agents are writing to recounts its active
     * sessions on every first page; without this the page waited the full second each load
     * (1.05 s every load for a busy 120,000-event project) only to fall back to the known count.
     */
    static final Duration KNOWN_COUNT_WAIT = Duration.ofMillis(150);

    static final Duration SERVE_STALE_FOR = Duration.ofMinutes(30);

    /** A session whose last event is older than this is treated as finished and cached. */
    static final Duration QUIET_AFTER = Duration.ofMinutes(5);

    /** Sessions are batched up to this many events per read; a longer session is sliced. */
    static final int BATCH_EVENTS = 5_000;

    static final int SLICE_EVENTS = 5_000;

    /** Sessions stamped per index-only read, sized by the event counts their rows record. */
    static final int STAMP_EVENTS = 50_000;

    private static final int MAX_BATCH_SESSIONS = 500;

    private static final Logger log = LoggerFactory.getLogger(TimelineCountSnapshots.class);

    private final ProjectCatalogStore store;
    private final Clock clock;
    private final Executor counter;
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Long>> running = new ConcurrentHashMap<>();
    private final Map<SessionScope, SessionCount> quietSessions = new ConcurrentHashMap<>();

    @Autowired
    public TimelineCountSnapshots(ProjectCatalogStore store, Clock clock) {
        // One thread keeps counts to one pooled reader at a time.
        this(store, clock, Executors.newSingleThreadExecutor(TimelineCountSnapshots::countThread));
    }

    TimelineCountSnapshots(ProjectCatalogStore store, Clock clock, Executor counter) {
        this.store = store;
        this.clock = clock;
        this.counter = counter;
    }

    /** A first page's count, started when the request began. */
    public record PendingCount(String canonicalKey, CompletableFuture<Long> count, Instant deadline) {}

    /** Starts the project's count, or joins the one running, so it overlaps the page's own reads. */
    public PendingCount start(String canonicalKey) {
        Duration wait = lastCount(canonicalKey) == null ? FIRST_PAGE_WAIT : KNOWN_COUNT_WAIT;
        Instant deadline = clock.instant().plus(wait);

        return new PendingCount(canonicalKey, countInBackground(canonicalKey), deadline);
    }

    /**
     * The exact count if it finished by the deadline; otherwise the last exact count that is recent
     * enough, or null. A failure other than the read budget still fails the page.
     */
    public Long await(PendingCount pending) {
        long waitNanos = Math.max(
                0, Duration.between(clock.instant(), pending.deadline()).toNanos());
        try {
            return pending.count().get(waitNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException stillCounting) {
            return lastCount(pending.canonicalKey());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();

            return lastCount(pending.canonicalKey());
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (SqliteReadInterrupt.causedBy(cause)) {
                return lastCount(pending.canonicalKey());
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Timeline count failed", cause);
        }
    }

    private Long lastCount(String canonicalKey) {
        Snapshot snapshot = snapshots.get(canonicalKey);
        if (snapshot != null && snapshot.age(clock.instant()).compareTo(SERVE_STALE_FOR) < 0) {
            return snapshot.count();
        }

        return null;
    }

    private CompletableFuture<Long> countInBackground(String canonicalKey) {
        CompletableFuture<Long> fresh = new CompletableFuture<>();
        CompletableFuture<Long> current = running.putIfAbsent(canonicalKey, fresh);
        if (current != null) {
            return current;
        }
        Runnable count = () -> {
            try {
                fresh.complete(countNow(canonicalKey));
            } catch (RuntimeException | Error failure) {
                logFailure(canonicalKey, failure);
                fresh.completeExceptionally(failure);
            } finally {
                running.remove(canonicalKey, fresh);
            }
        };
        try {
            counter.execute(count);
        } catch (RejectedExecutionException rejected) {
            running.remove(canonicalKey, fresh);
            fresh.completeExceptionally(rejected);
        }

        return fresh;
    }

    private long countNow(String canonicalKey) {
        Instant startedAt = clock.instant();
        long total = store.supportsDirectTimelineCount()
                ? store.countTimelineBlocks(canonicalKey)
                : countBySession(canonicalKey, startedAt.minus(QUIET_AFTER));
        snapshots.put(canonicalKey, new Snapshot(total, startedAt));

        return total;
    }

    private long countBySession(String canonicalKey, Instant quietBefore) {
        List<String> scopes = List.copyOf(store.timelineScopes(canonicalKey));
        long total = store.countSavedMelds(canonicalKey);
        List<CountedSession> chunk = new ArrayList<>();
        long chunkEvents = 0;
        for (CountedSession session : store.timelineCountSessions(scopes)) {
            if (!chunk.isEmpty()
                    && (chunkEvents + session.eventCount() > STAMP_EVENTS || chunk.size() == MAX_BATCH_SESSIONS)) {
                total += countChunk(chunk, quietBefore, scopes);
                chunk.clear();
                chunkEvents = 0;
            }
            chunk.add(session);
            chunkEvents += session.eventCount();
        }
        total += countChunk(chunk, quietBefore, scopes);

        return total;
    }

    /**
     * Stamps a chunk of sessions with their indexed event counts, answers what the cache can, and
     * counts the rest: small sessions in batches, long ones in slices.
     */
    private long countChunk(List<CountedSession> recorded, Instant quietBefore, List<String> scopes) {
        if (recorded.isEmpty()) {
            return 0;
        }
        Map<String, Long> indexed = store.countSessionEvents(ids(recorded));
        long total = 0;
        List<CountedSession> batch = new ArrayList<>();
        long batchEvents = 0;
        for (CountedSession row : recorded) {
            long events = indexed.getOrDefault(row.id(), 0L);
            CountedSession session = new CountedSession(row.id(), row.lastSeenAt(), events);
            SessionCount known = quietSessions.get(new SessionScope(session.id(), scopes));
            if (known != null && known.matches(session)) {
                total += known.storyline();
            } else if (events > BATCH_EVENTS) {
                total += remember(session, countSliced(session.id(), scopes), quietBefore, scopes);
            } else {
                if (batchEvents + events > BATCH_EVENTS || batch.size() == MAX_BATCH_SESSIONS) {
                    total += countBatch(batch, quietBefore, scopes);
                    batch.clear();
                    batchEvents = 0;
                }
                batch.add(session);
                batchEvents += events;
            }
        }
        total += countBatch(batch, quietBefore, scopes);

        return total;
    }

    private long countBatch(List<CountedSession> batch, Instant quietBefore, List<String> scopes) {
        if (batch.isEmpty()) {
            return 0;
        }
        Map<String, Long> counts = store.countStorylineEvents(ids(batch), scopes);
        long total = 0;
        for (CountedSession session : batch) {
            total += remember(session, counts.getOrDefault(session.id(), 0L), quietBefore, scopes);
        }

        return total;
    }

    private long countSliced(String sessionId, List<String> scopes) {
        long storyline = 0;
        Long after = null;
        do {
            StorylineSlice slice = store.countStorylineSlice(sessionId, after, SLICE_EVENTS, scopes);
            storyline += slice.storyline();
            after = slice.resumeAfter();
        } while (after != null);

        return storyline;
    }

    /**
     * Caches a quiet session's count against its last-seen time and indexed event count, read before
     * counting. An event stored or removed after that read changes the indexed count, so the next
     * count rereads the session; the recorded count on the session row is only a size hint.
     */
    private long remember(CountedSession session, long storyline, Instant quietBefore, List<String> scopes) {
        SessionScope key = new SessionScope(session.id(), scopes);
        if (session.lastSeenAt().isBefore(quietBefore)) {
            quietSessions.put(key, new SessionCount(session.lastSeenAt(), session.eventCount(), storyline));
        } else {
            quietSessions.remove(key);
        }

        return storyline;
    }

    private static List<String> ids(List<CountedSession> sessions) {
        return sessions.stream().map(CountedSession::id).toList();
    }

    private static void logFailure(String canonicalKey, Throwable failure) {
        if (SqliteReadInterrupt.causedBy(failure)) {
            log.debug("Timeline count for {} did not finish; a later page resumes it", canonicalKey, failure);
        } else {
            log.warn("Timeline count for {} failed", canonicalKey, failure);
        }
    }

    private static Thread countThread(Runnable task) {
        Thread thread = new Thread(task, "timeline-count");
        thread.setDaemon(true);

        return thread;
    }

    /** Ages from when its count began, so a slow count never looks fresher than its data. */
    private record Snapshot(long count, Instant countedAt) {

        Duration age(Instant now) {
            return Duration.between(countedAt, now);
        }
    }

    // A single session can contribute different totals under different aliases.
    private record SessionScope(String id, List<String> scopes) {}

    private record SessionCount(Instant lastSeenAt, long eventCount, long storyline) {

        boolean matches(CountedSession session) {
            return lastSeenAt.equals(session.lastSeenAt()) && eventCount == session.eventCount();
        }
    }
}
