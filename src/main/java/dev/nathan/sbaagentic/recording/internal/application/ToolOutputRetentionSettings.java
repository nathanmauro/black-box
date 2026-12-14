package dev.nathan.sbaagentic.recording.internal.application;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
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

        List<String> roots = new ArrayList<>(claudeProjectRoots(Path.of(home)));
        roots.add(Path.of(home, ".codex", "sessions").toString());
        roots.add(Path.of(home, ".codex", "archived_sessions").toString());
        roots.add(Path.of(home, ".gemini").toString());

        return List.copyOf(roots);
    }

    /**
     * {@code ~/.claude/projects}, plus the projects folder of any extra Claude Code configuration
     * directory beside it ({@code ~/.claude-<name>}, the usual {@code CLAUDE_CONFIG_DIR} layout).
     */
    static List<String> claudeProjectRoots(Path home) {
        List<String> roots = new ArrayList<>();
        roots.add(home.resolve(".claude").resolve("projects").toString());
        List<String> extra = new ArrayList<>();
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(home, ".claude-*")) {
            for (Path dir : dirs) {
                Path projects = dir.resolve("projects");
                if (Files.isDirectory(projects)) {
                    extra.add(projects.toString());
                }
            }
        } catch (IOException | RuntimeException unreadableHome) {
            // An unreadable home directory only means no extra roots.
        }
        Collections.sort(extra);
        roots.addAll(extra);

        return roots;
    }
}
