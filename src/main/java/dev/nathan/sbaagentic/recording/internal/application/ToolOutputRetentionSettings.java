package dev.nathan.sbaagentic.recording.internal.application;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings for trimming old tool output to a preview plus a transcript pointer. Off by default.
 * The transcript roots also confine the load endpoint, which reads files named in metadata.
 */
@ConfigurationProperties("sba.retention.tool-output")
public record ToolOutputRetentionSettings(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("14d") Duration minAge,
        @DefaultValue("10m") Duration interval,
        @DefaultValue("200") int batchRows,
        @DefaultValue("50ms") Duration batchLockHold,
        @DefaultValue("5") int checkpointEveryBatches,
        @DefaultValue("268435456") long maxWalBytes,
        @DefaultValue("120") int quietEventsPerMinute,
        @DefaultValue("20000") int maxRowsPerRun,
        List<String> transcriptRoots,
        @DefaultValue("zstd") String zstdCommand) {

    public ToolOutputRetentionSettings {
        if (minAge == null || minAge.compareTo(Duration.ofDays(1)) < 0) {
            throw new IllegalArgumentException("sba.retention.tool-output.min-age must be at least 1 day");
        }
        if (batchRows < 1 || maxRowsPerRun < 1 || checkpointEveryBatches < 1) {
            throw new IllegalArgumentException("sba.retention.tool-output batch sizes must be positive");
        }
        transcriptRoots = transcriptRoots == null || transcriptRoots.isEmpty()
                ? defaultTranscriptRoots()
                : List.copyOf(transcriptRoots);
    }

    /** Where Claude, Codex and Antigravity write transcripts; symlinked roots resolve on use. */
    public static List<String> defaultTranscriptRoots() {
        String home = System.getProperty("user.home", "");
        if (home.isBlank()) {
            return List.of();
        }

        return List.of(
                Path.of(home, ".claude", "projects").toString(),
                Path.of(home, ".claude-stickdoctor", "projects").toString(),
                Path.of(home, ".codex", "sessions").toString(),
                Path.of(home, ".codex", "archived_sessions").toString(),
                Path.of(home, ".gemini").toString());
    }
}
