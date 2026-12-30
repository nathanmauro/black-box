package dev.nathan.sbaagentic.project.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore.CountedSession;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore.StorylineSlice;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

class TimelineCountSnapshotsTest {

    private static final String PROJECT = "/repo";
    private static final Instant NOW = Instant.parse("2026-12-13T23:00:00Z");
    private static final Instant QUIET = NOW.minus(Duration.ofHours(1));
    private static final Instant ACTIVE = NOW.minus(Duration.ofSeconds(30));

    private final MutableClock clock = new MutableClock(NOW);
    private final ProjectCatalogStore store = mock(ProjectCatalogStore.class);

    /** The project's sessions in listing order, and each session's storyline count. */
    private final Map<String, CountedSession> sessions = new LinkedHashMap<>();

    private final Map<String, Long> storyline = new HashMap<>();

    /** Each session's events as the session index counts them, which a direct write can skew. */
    private final Map<String, Long> indexed = new HashMap<>();

    /** The id lists of the index-only stamp reads. */
    private final List<List<String>> stamps = new ArrayList<>();

    /** Every read the counts issued: batch id lists and "slice:<session>:<after>" entries. */
    private final List<Object> reads = new ArrayList<>();

    private final TimelineCountSnapshots direct = new TimelineCountSnapshots(store, clock, Runnable::run);

    private RuntimeException failNextBatch;

    @BeforeEach
    void fakeStore() {
        when(store.countSavedMelds(PROJECT)).thenReturn(1L);
        when(store.timelineScopes(PROJECT)).thenReturn(List.of(PROJECT));
        when(store.timelineCountSessions(List.of(PROJECT))).thenAnswer(call -> List.copyOf(sessions.values()));
        when(store.countSessionEvents(anyList())).thenAnswer(call -> {
            List<String> ids = call.getArgument(0);
            stamps.add(List.copyOf(ids));
            Map<String, Long> counts = new HashMap<>();
            ids.forEach(id -> counts.put(id, indexed.get(id)));

            return counts;
        });
        when(store.countStorylineEvents(anyList(), anyList())).thenAnswer(call -> {
            if (failNextBatch != null) {
                RuntimeException failure = failNextBatch;
                failNextBatch = null;
                throw failure;
            }
            List<String> ids = call.getArgument(0);
            reads.add(List.copyOf(ids));
            Map<String, Long> counts = new HashMap<>();
            ids.stream().filter(storyline::containsKey).forEach(id -> counts.put(id, storyline.get(id)));

            return counts;
        });
        when(store.countStorylineSlice(anyString(), any(), anyInt(), anyList())).thenAnswer(call -> {
            String id = call.getArgument(0);
            Long after = call.getArgument(1);
            reads.add("slice:" + id + ":" + after);
            long start = after == null ? 0 : after;
            long end = Math.min(indexed.get(id), start + call.<Integer>getArgument(2));

            // Every event of a sliced fixture session is storyline.
            return new StorylineSlice(end - start, end == indexed.get(id) ? null : end);
        });
    }

    @Test
    void sumsSavedMeldsAndEverySessionsStoryline() {
        session("a", QUIET, 3, 2);
        session("b", ACTIVE, 4, 4);
        session("c", QUIET, 2, 0);

        assertThat(countDirectly()).isEqualTo(7L);
        assertThat(reads).containsExactly(List.of("a", "b", "c"));
    }

    @Test
    void laterCountsRereadOnlyActiveOrChangedSessions() {
        session("a", QUIET, 3, 2);
        session("b", ACTIVE, 4, 4);
        session("c", QUIET, 2, 1);
        countDirectly();
        reads.clear();

        assertThat(countDirectly()).isEqualTo(8L);
        assertThat(reads).containsExactly(List.of("b"));

        // A late event for a quiet session changes its event count, so it is counted again.
        reads.clear();
        session("c", QUIET, 3, 2);
        assertThat(countDirectly()).isEqualTo(9L);
        assertThat(reads).containsExactly(List.of("b", "c"));
    }

    @Test
    void anEventWrittenWithoutSessionBookkeepingStillInvalidatesTheCache() {
        session("a", QUIET, 3, 2);
        countDirectly();

        // The session row still records 3 events; the session index holds 4.
        indexed.put("a", 4L);
        storyline.put("a", 3L);
        reads.clear();

        assertThat(countDirectly()).isEqualTo(4L);
        assertThat(reads).containsExactly(List.of("a"));
    }

    @Test
    void stampsSessionsInIndexReadsSizedByTheirRecordedCounts() {
        long half = TimelineCountSnapshots.STAMP_EVENTS / 2;
        session("a", QUIET, half, 0);
        session("b", QUIET, half, 0);
        session("c", QUIET, 1, 0);

        countDirectly();

        assertThat(stamps).containsExactly(List.of("a", "b"), List.of("c"));
    }

    @Test
    void aSessionThatGoesQuietIsCachedOnTheNextCount() {
        session("b", ACTIVE, 4, 4);
        countDirectly();
        clock.advance(TimelineCountSnapshots.QUIET_AFTER);
        countDirectly();
        reads.clear();

        assertThat(countDirectly()).isEqualTo(5L);
        assertThat(reads).isEmpty();
    }

    @Test
    void batchesSmallSessionsAndSlicesLongOnes() {
        int half = TimelineCountSnapshots.BATCH_EVENTS / 2;
        int slice = TimelineCountSnapshots.SLICE_EVENTS;
        session("a", QUIET, half, 1);
        session("b", QUIET, half, 1);
        session("c", QUIET, 1, 1);
        session("long", QUIET, 2L * slice + 7, 0);

        assertThat(countDirectly()).isEqualTo(1 + 3 + 2L * slice + 7);
        assertThat(reads)
                .containsExactly(
                        List.of("a", "b"),
                        "slice:long:null",
                        "slice:long:" + slice,
                        "slice:long:" + 2 * slice,
                        List.of("c"));
    }

    @Test
    void theFirstPageWaitsForTheCountOnlyUntilItsDeadline() {
        List<Runnable> queued = new ArrayList<>();
        TimelineCountSnapshots counts = new TimelineCountSnapshots(store, clock, queued::add);
        session("a", QUIET, 3, 2);

        TimelineCountSnapshots.PendingCount first = counts.start(PROJECT);
        TimelineCountSnapshots.PendingCount joined = counts.start(PROJECT);
        clock.advance(TimelineCountSnapshots.FIRST_PAGE_WAIT);
        assertThat(counts.await(first)).isNull();
        assertThat(queued).hasSize(1);
        assertThat(joined.count()).isSameAs(first.count());

        // The count finishes in the background, and a later page serves it.
        queued.removeFirst().run();
        assertThat(first.count()).isCompletedWithValue(3L);
        TimelineCountSnapshots.PendingCount later = counts.start(PROJECT);
        clock.advance(TimelineCountSnapshots.FIRST_PAGE_WAIT);
        assertThat(counts.await(later)).isEqualTo(3L);
    }

    @Test
    void aKnownCountShortensTheFirstPageWait() {
        List<Runnable> queued = new ArrayList<>();
        TimelineCountSnapshots counts = new TimelineCountSnapshots(store, clock, queued::add);
        session("a", QUIET, 3, 2);

        TimelineCountSnapshots.PendingCount unknown = counts.start(PROJECT);
        queued.removeFirst().run();
        TimelineCountSnapshots.PendingCount known = counts.start(PROJECT);

        assertThat(unknown.deadline()).isEqualTo(clock.instant().plus(TimelineCountSnapshots.FIRST_PAGE_WAIT));
        assertThat(known.deadline()).isEqualTo(clock.instant().plus(TimelineCountSnapshots.KNOWN_COUNT_WAIT));
        clock.advance(TimelineCountSnapshots.KNOWN_COUNT_WAIT);
        assertThat(counts.await(known)).isEqualTo(3L);
    }

    @Test
    void aStillRunningCountServesTheLastExactCountWhileItIsRecent() {
        List<Runnable> queued = new ArrayList<>();
        TimelineCountSnapshots counts = new TimelineCountSnapshots(store, clock, queued::add);
        session("a", QUIET, 3, 2);
        counts.start(PROJECT);
        queued.removeFirst().run();

        clock.advance(TimelineCountSnapshots.SERVE_STALE_FOR.minusSeconds(2));
        TimelineCountSnapshots.PendingCount recent = counts.start(PROJECT);
        clock.advance(TimelineCountSnapshots.FIRST_PAGE_WAIT);
        assertThat(counts.await(recent)).isEqualTo(3L);

        clock.advance(TimelineCountSnapshots.FIRST_PAGE_WAIT);
        assertThat(counts.await(recent)).isNull();
    }

    @Test
    void anInterruptedCountServesTheLastCountAndKeepsTheSessionsItFinished() {
        session("a", QUIET, 3, 2);
        session("b", QUIET, TimelineCountSnapshots.BATCH_EVENTS, 1);
        assertThat(countDirectly()).isEqualTo(4L);

        session("c", ACTIVE, 1, 1);
        failNextBatch = interrupt();
        assertThat(countDirectly()).isEqualTo(4L);

        reads.clear();
        assertThat(countDirectly()).isEqualTo(5L);
        assertThat(reads).containsExactly(List.of("c"));
    }

    @Test
    void anInterruptedFirstCountIsUnknown() {
        session("a", QUIET, 3, 2);
        failNextBatch = interrupt();

        assertThat(countDirectly()).isNull();
    }

    @Test
    void otherFailuresStillFailThePage() {
        session("a", QUIET, 3, 2);
        failNextBatch = new IllegalStateException("broken");

        assertThatThrownBy(() -> countDirectly())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("broken");
    }

    private Long countDirectly() {
        return direct.await(direct.start(PROJECT));
    }

    private void session(String id, Instant lastSeenAt, long eventCount, long storylineCount) {
        sessions.put(id, new CountedSession(id, lastSeenAt, eventCount));
        indexed.put(id, eventCount);
        storyline.put(id, storylineCount);
    }

    private static DataAccessResourceFailureException interrupt() {
        return new DataAccessResourceFailureException(
                "read budget", new SQLiteException("interrupted", SQLiteErrorCode.SQLITE_INTERRUPT));
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
