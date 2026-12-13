package dev.nathan.sbaagentic.project.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

class TimelineCountSnapshotsTest {

    private final List<Runnable> queued = new ArrayList<>();
    private final TimelineCountSnapshots counts =
            new TimelineCountSnapshots(Clock.fixed(Instant.parse("2026-12-13T23:00:00Z"), ZoneOffset.UTC), queued::add);

    @Test
    void countsInlineWhileTheReadFinishes() {

        assertThat(counts.count("/repo", () -> 6L)).isEqualTo(6L);
        assertThat(queued).isEmpty();
    }

    @Test
    void anInterruptedCountServesTheLastExactCountAndRetriesOnce() {
        counts.count("/repo", () -> 6L);

        Long served = counts.count("/repo", interrupted());
        counts.count("/repo", interrupted());

        assertThat(served).isEqualTo(6L);
        assertThat(queued).hasSize(1);
    }

    @Test
    void anInterruptedFirstCountIsUnknownUntilTheRetryFinishes() {

        assertThat(counts.count("/repo", interrupted())).isNull();
        queued.get(0).run();
        assertThat(counts.count("/repo", interrupted())).isNull();
        assertThat(queued).hasSize(2);
    }

    @Test
    void otherFailuresStillFailThePage() {

        assertThatThrownBy(() -> counts.count("/repo", () -> {
                    throw new IllegalStateException("broken");
                }))
                .isInstanceOf(IllegalStateException.class);
    }

    private static LongSupplier interrupted() {
        return () -> {
            throw new DataAccessResourceFailureException(
                    "read budget", new SQLiteException("interrupted", SQLiteErrorCode.SQLITE_INTERRUPT));
        };
    }
}
