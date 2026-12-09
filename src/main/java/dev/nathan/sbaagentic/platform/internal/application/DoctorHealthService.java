package dev.nathan.sbaagentic.platform.internal.application;

import dev.nathan.sbaagentic.platform.internal.application.DoctorHealth.Check;
import dev.nathan.sbaagentic.platform.internal.application.port.BackupManifestInspector;
import dev.nathan.sbaagentic.platform.internal.application.port.StorageInspector;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class DoctorHealthService {
    private static final long BACKUP_HOURS = 26;
    private static final long LINK_DAYS = 7;
    private final BackupManifestInspector backups;
    private final StorageInspector storage;
    private final DoctorTraffic traffic;
    private final Clock clock;
    private final String backend;
    private final String label;
    private final double errorLimit;
    private final long growthLimit;
    private final ArrayDeque<SizeSample> sizes = new ArrayDeque<>();

    public DoctorHealthService(
            BackupManifestInspector backups,
            StorageInspector storage,
            DoctorTraffic traffic,
            Clock clock,
            @Value("${sba.storage.backend:sqlite}") String backend,
            @Value("${sba.diagnostics.doctor.backup-label:blackbox-nightly}") String label,
            @Value("${sba.diagnostics.doctor.max-error-percent:1}") double errorLimit,
            @Value("${sba.diagnostics.doctor.max-growth-bytes-per-day:1073741824}") long growthLimit) {
        if (!Double.isFinite(errorLimit) || errorLimit < 0 || errorLimit > 100 || growthLimit < 0) {
            throw new IllegalArgumentException("Doctor thresholds must be nonnegative and error percent at most 100");
        }
        this.backups = backups;
        this.storage = storage;
        this.traffic = traffic;
        this.clock = clock;
        this.backend = backend;
        this.label = label;
        this.errorLimit = errorLimit;
        this.growthLimit = growthLimit;
    }

    public DoctorHealth snapshot() {
        Instant now = clock.instant();
        var checks = new LinkedHashMap<String, Check>();
        checks.put("backupAge", backupAge(now));
        checks.put("linkSilence", linkSilence(now));
        checks.put("http5xxRate", traffic.snapshot(now, errorLimit));
        checks.put("databaseGrowth", growth());
        var states = checks.values().stream().map(Check::status).toList();
        String status = states.contains("alert") ? "alert" : states.contains("unknown") ? "unknown" : "ok";

        return new DoctorHealth(clock.instant(), status, checks);
    }

    private Check backupAge(Instant now) {
        if (!"sqlite".equals(backend)) {
            return Check.unknown(
                    BACKUP_HOURS, "hours", 0, "Check the PostgreSQL backup system for its latest verified backup.");
        }
        try {
            var result = backups.inspectLabel(label);
            if (result.manifests().isEmpty()) {
                return Check.unknown(
                        BACKUP_HOURS,
                        "hours",
                        0,
                        "Check the backup directory, label, and read permissions (" + result.status() + ").");
            }
            var newest = result.manifests().getFirst();
            if (!"ok".equals(newest.status())) {
                return new Check(
                        "alert",
                        null,
                        BACKUP_HOURS,
                        "hours",
                        1,
                        null,
                        "Latest backup failed structural checks. Inspect storage diagnostics and run the offline restore test.");
            }

            return age(
                    now,
                    newest.createdUtc(),
                    BACKUP_HOURS,
                    ChronoUnit.HOURS,
                    "Inspect the nightly backup job and run an offline restore test.",
                    "Latest local backup passed structural checks.");
        } catch (RuntimeException e) {
            return Check.unknown(BACKUP_HOURS, "hours", 0, "Check backup manifest access and timestamps.");
        }
    }

    private Check linkSilence(Instant now) {
        try {
            String latest = storage.latestLinkCreatedAt();
            if (latest != null) {
                return age(
                        now,
                        latest,
                        LINK_DAYS,
                        ChronoUnit.DAYS,
                        "Check recent subagent activity, lineage hooks, and link ingestion.",
                        "A session link was created within the limit.");
            }

            return Check.unknown(
                    LINK_DAYS, "days", 0, "No session links recorded. Check whether this workload produces links.");
        } catch (RuntimeException e) {
            return Check.unknown(LINK_DAYS, "days", 0, "Check access to session links and their timestamps.");
        }
    }

    private static Check age(Instant now, String latest, long limit, ChronoUnit unit, String alert, String ok) {
        Instant at = Instant.parse(latest);
        String name = unit == ChronoUnit.HOURS ? "hours" : "days";
        if (at.isAfter(now)) {
            return Check.unknown(
                    limit, name, 1, "Latest timestamp is in the future. Check the recorder and producer clocks.");
        }
        Duration duration = Duration.between(at, now);
        double seconds = duration.getSeconds() + duration.getNano() / 1e9;

        return Check.measured(seconds / unit.getDuration().toSeconds(), limit, name, 1, at, alert, ok);
    }

    private Check growth() {
        try {
            return compareSize(storage.databaseBytes());
        } catch (RuntimeException e) {
            return Check.unknown(growthLimit, "bytes/day", 0, "Check database size and read permissions.");
        }
    }

    private synchronized Check compareSize(long bytes) {
        // Timestamp completed measurements in order, even when overlapping probes finish out of order.
        Instant now = clock.instant();
        if (bytes < 0) {
            return Check.unknown(growthLimit, "bytes/day", 0, "Database size is unavailable.");
        }
        if (!sizes.isEmpty() && sizes.getLast().at().isAfter(now)) {
            sizes.clear();
        }
        Instant cutoff = now.minus(48, ChronoUnit.HOURS);
        while (!sizes.isEmpty() && sizes.getFirst().at().isBefore(cutoff)) {
            sizes.removeFirst();
        }
        // Keep the first reading per UTC hour. At most 49 samples survive the 48-hour window.
        if (sizes.isEmpty()
                || !sizes.getLast().at().truncatedTo(ChronoUnit.HOURS).equals(now.truncatedTo(ChronoUnit.HOURS))) {
            sizes.addLast(new SizeSample(now, bytes));
        }
        var oldest = sizes.getFirst();
        Duration interval = Duration.between(oldest.at(), now);
        if (interval.compareTo(Duration.ofHours(1)) < 0) {
            return Check.unknown(
                    growthLimit,
                    "bytes/day",
                    1,
                    "Run doctor on the same server again in 1 to 48 hours to measure database growth.");
        }
        double daily = (bytes - oldest.bytes()) * 86400.0 / interval.toSeconds();

        return Check.measured(
                daily,
                growthLimit,
                "bytes/day",
                2,
                oldest.at(),
                "Inspect database footprint, capture volume, and retention.",
                "Database growth is within the limit.");
    }

    private record SizeSample(Instant at, long bytes) {}
}
