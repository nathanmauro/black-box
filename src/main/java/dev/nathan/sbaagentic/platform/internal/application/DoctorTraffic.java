package dev.nathan.sbaagentic.platform.internal.application;

import dev.nathan.sbaagentic.platform.internal.application.DoctorHealth.Check;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import org.springframework.stereotype.Component;

/** Fixed-size counters for the current UTC minute and four preceding minutes. */
@Component
public class DoctorTraffic {
    private static final int MINUTES = 5;
    private final long[] minutes = new long[MINUTES];
    private final long[] requests = new long[MINUTES];
    private final long[] errors = new long[MINUTES];
    private final Clock clock;

    public DoctorTraffic(Clock clock) {
        this.clock = clock;
        Arrays.fill(minutes, Long.MIN_VALUE);
    }

    public synchronized void completed(int status) {
        long minute = Math.floorDiv(clock.instant().getEpochSecond(), 60);
        int slot = Math.floorMod(minute, MINUTES);
        if (minutes[slot] != minute) {
            minutes[slot] = minute;
            requests[slot] = 0;
            errors[slot] = 0;
        }
        requests[slot]++;
        if (status >= 500 && status < 600) {
            errors[slot]++;
        }
    }

    synchronized Check snapshot(Instant now, double limit) {
        long minute = Math.floorDiv(now.getEpochSecond(), 60);
        long firstMinute = minute - MINUTES + 1;
        long total = 0;
        long failures = 0;
        for (int i = 0; i < MINUTES; i++) {
            if (minutes[i] >= firstMinute && minutes[i] <= minute) {
                total += requests[i];
                failures += errors[i];
            }
        }
        if (total < 20) {

            return Check.unknown(
                    limit, "percent", total, "Requires 20 completed API or MCP requests in the five-minute window.");
        }

        return Check.measured(
                100.0 * failures / total,
                limit,
                "percent",
                total,
                Instant.ofEpochSecond(firstMinute * 60),
                "Inspect the server error logs for failing API routes.",
                "API server error rate is within the limit.");
    }
}
