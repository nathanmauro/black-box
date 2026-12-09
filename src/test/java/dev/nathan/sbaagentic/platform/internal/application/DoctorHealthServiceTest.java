package dev.nathan.sbaagentic.platform.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import dev.nathan.sbaagentic.platform.internal.adapter.out.filesystem.BackupManifestDirectory;
import dev.nathan.sbaagentic.platform.internal.adapter.out.filesystem.BackupManifestFixtures;
import dev.nathan.sbaagentic.platform.internal.application.port.StorageInspector;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DoctorHealthServiceTest {
    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private final Clock clock = mock(Clock.class);
    private final StorageInspector storage = mock(StorageInspector.class);
    private final DoctorTraffic traffic = new DoctorTraffic(clock);

    @TempDir
    Path directory;

    private DoctorHealthService doctor;

    @BeforeEach
    void setup() {
        when(clock.instant()).thenReturn(NOW);
        doctor = service("sqlite");
    }

    private DoctorHealthService service(String backend) {
        return new DoctorHealthService(
                new BackupManifestDirectory(directory.toString(), 36, clock),
                storage,
                traffic,
                clock,
                backend,
                "fixture",
                1,
                2400);
    }

    @Test
    void missingOrUnreadableSourcesNeverPassAndDoNotMaskIndependentChecks() throws IOException {
        BackupManifestFixtures.write(directory, "another-label", NOW);
        assertThat(doctor.snapshot().checks().values()).allMatch(c -> c.status().equals("unknown"));
        when(storage.latestLinkCreatedAt()).thenThrow(new IllegalStateException("example secret"));
        when(storage.databaseBytes()).thenThrow(new IllegalStateException("example secret"));
        BackupManifestFixtures.write(directory, "fixture", NOW.minus(27, ChronoUnit.HOURS));
        var report = doctor.snapshot();
        assertThat(report.status()).isEqualTo("alert");
        assertThat(report.checks().get("backupAge").status()).isEqualTo("alert");
        assertThat(report.toString()).doesNotContain("example secret", directory.toString());
        assertThat(service("postgres").snapshot().checks().get("backupAge").status())
                .isEqualTo("unknown");
    }

    @Test
    void exactAgeLimitsAndLabelFilteringApplyEvenWhenOtherBackupsAreNewer() throws IOException {
        BackupManifestFixtures.write(directory, "fixture", NOW.minus(26, ChronoUnit.HOURS));
        for (int i = 0; i < 14; i++) {
            BackupManifestFixtures.write(directory, "other", NOW.minusSeconds(i));
        }
        when(storage.latestLinkCreatedAt())
                .thenReturn(NOW.minus(7, ChronoUnit.DAYS).toString());
        var atLimit = doctor.snapshot();
        assertThat(atLimit.checks().get("backupAge").status()).isEqualTo("ok");
        assertThat(atLimit.checks().get("linkSilence").status()).isEqualTo("ok");
        when(clock.instant()).thenReturn(NOW.plusSeconds(1));
        var overLimit = doctor.snapshot();
        assertThat(overLimit.checks().get("backupAge").status()).isEqualTo("alert");
        assertThat(overLimit.checks().get("linkSilence").status()).isEqualTo("alert");
    }

    @Test
    void futureDatesAndInvalidLatestBackupAreNotHealthy() throws IOException {
        BackupManifestFixtures.write(directory, "fixture", NOW.plusSeconds(1));
        when(storage.latestLinkCreatedAt()).thenReturn(NOW.plusSeconds(1).toString());
        var future = doctor.snapshot();
        assertThat(future.checks().get("backupAge").status()).isEqualTo("unknown");
        assertThat(future.checks().get("linkSilence").status()).isEqualTo("unknown");
        BackupManifestFixtures.write(
                directory, "fixture", NOW.plusSeconds(2), envelope -> envelope.remove("authentication"));
        assertThat(doctor.snapshot().checks().get("backupAge").status()).isEqualTo("alert");
    }

    @Test
    void growthRequiresTwoFreshReadingsOverAtLeastAnHourAndDoesNotResetOnFrequentPolling() {
        when(storage.databaseBytes()).thenReturn(1000L, 1010L, 1100L, 1200L, 1200L);
        assertThat(doctor.snapshot().checks().get("databaseGrowth").status()).isEqualTo("unknown");
        when(clock.instant()).thenReturn(NOW.plusSeconds(3599));
        assertThat(doctor.snapshot().checks().get("databaseGrowth").status()).isEqualTo("unknown");
        when(clock.instant()).thenReturn(NOW.plusSeconds(3600));
        var boundary = doctor.snapshot().checks().get("databaseGrowth");
        assertThat(boundary.status()).isEqualTo("ok");
        assertThat(boundary.value()).isEqualTo(2400.0);
        var high = doctor.snapshot().checks().get("databaseGrowth");
        assertThat(high.status()).isEqualTo("alert");
        assertThat(high.measuredFrom()).isEqualTo(NOW);
        when(clock.instant()).thenReturn(NOW.plus(50, ChronoUnit.HOURS));
        assertThat(doctor.snapshot().checks().get("databaseGrowth").status()).isEqualTo("unknown");
    }

    @Test
    void overlappingSizeReadsKeepTheBaselineAcrossAnHourBoundary() throws Exception {
        var now = new AtomicReference<>(NOW);
        when(clock.instant()).thenAnswer(call -> now.get());
        var sampled = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reads = new AtomicInteger();
        when(storage.databaseBytes()).thenAnswer(call -> {
            int n = reads.getAndIncrement();
            if (n == 1) {
                sampled.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            }

            return n == 0 ? 1000L : 1200L;
        });
        var growth = "databaseGrowth";
        assertThat(doctor.snapshot().checks().get(growth).status()).isEqualTo("unknown");
        now.set(NOW.plusSeconds(3599));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var delayed = executor.submit(doctor::snapshot);
            try {
                assertThat(sampled.await(10, TimeUnit.SECONDS)).isTrue();
                now.set(NOW.plusSeconds(3600));
                assertThat(doctor.snapshot().checks().get(growth).status()).isEqualTo("alert");
            } finally {
                release.countDown();
            }
            delayed.get(10, TimeUnit.SECONDS);
        }
        now.set(NOW.plusSeconds(3601));
        var following = doctor.snapshot().checks().get(growth);
        assertThat(following.status()).isEqualTo("alert");
        assertThat(following.measuredFrom()).isEqualTo(NOW);
    }

    @Test
    void requestsUseBoundedMinuteBucketsAcrossConcurrentDeliveriesAndExpireWithoutNewTraffic() {
        IntStream.range(0, 19).parallel().forEach(i -> traffic.completed(404));
        assertThat(doctor.snapshot().checks().get("http5xxRate").status()).isEqualTo("unknown");
        traffic.completed(503);
        var above = doctor.snapshot().checks().get("http5xxRate");
        assertThat(above.samples()).isEqualTo(20);
        assertThat(above.value()).isEqualTo(5.0);
        assertThat(above.status()).isEqualTo("alert");
        IntStream.range(0, 80).parallel().forEach(i -> traffic.completed(204));
        assertThat(doctor.snapshot().checks().get("http5xxRate").status()).isEqualTo("ok");
        when(clock.instant()).thenReturn(NOW.plus(5, ChronoUnit.MINUTES));
        assertThat(doctor.snapshot().checks().get("http5xxRate").samples()).isZero();
        traffic.completed(200);
        assertThat(doctor.snapshot().checks().get("http5xxRate").samples()).isOne();
    }
}
