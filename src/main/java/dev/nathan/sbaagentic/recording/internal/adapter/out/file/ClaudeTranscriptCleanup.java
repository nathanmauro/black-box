package dev.nathan.sbaagentic.recording.internal.adapter.out.file;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.internal.application.ToolOutputRetentionSettings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Warns when Claude Code will delete the transcripts that trimmed tool output reloads from. Claude
 * Code removes transcripts after {@code cleanupPeriodDays} (30 by default), and once a trimmed
 * row's transcript is gone its clipped middle cannot be restored.
 */
@Component
public class ClaudeTranscriptCleanup {

    /** Claude Code's {@code cleanupPeriodDays} when no settings file sets it. */
    static final int CLAUDE_DEFAULT_CLEANUP_DAYS = 30;

    /** Shorter periods than this get a warning; 36500 keeps transcripts for good. */
    static final int SAFE_CLEANUP_DAYS = 365;

    private static final Logger log = LoggerFactory.getLogger(ClaudeTranscriptCleanup.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ToolOutputRetentionSettings settings;

    public ClaudeTranscriptCleanup(ToolOutputRetentionSettings settings) {
        this.settings = settings;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warnWhenEnabled() {
        if (!settings.enabled()) {
            return;
        }
        warnings(settings.transcriptRoots()).forEach(log::warn);
    }

    /**
     * One warning per Claude config folder whose transcripts (a {@code projects} root) Claude Code
     * deletes within {@link #SAFE_CLEANUP_DAYS}. {@code settings.local.json} wins over
     * {@code settings.json}, as in Claude Code.
     */
    public static List<String> warnings(List<String> transcriptRoots) {
        List<String> warnings = new ArrayList<>();
        for (String root : transcriptRoots == null ? List.<String>of() : transcriptRoots) {
            Path projects = root == null || root.isBlank() ? null : Path.of(root);
            if (projects == null || projects.getFileName() == null) {
                continue;
            }
            if (!projects.getFileName().toString().equals("projects") || !Files.isDirectory(projects)) {
                continue;
            }
            Path config = projects.getParent();
            Integer configured = cleanupDays(config.resolve("settings.local.json"));
            if (configured == null) {
                configured = cleanupDays(config.resolve("settings.json"));
            }
            int days = configured == null ? CLAUDE_DEFAULT_CLEANUP_DAYS : configured;
            if (days < SAFE_CLEANUP_DAYS) {
                warnings.add(warning(config, days, configured == null));
            }
        }

        return warnings;
    }

    private static String warning(Path config, int days, boolean byDefault) {
        String source = byDefault ? "by default" : "per cleanupPeriodDays";

        return "Claude Code deletes transcripts under " + config + " after " + days + " days (" + source
                + "); tool output trimmed from those sessions cannot be reloaded once its transcript is "
                + "gone. Raise cleanupPeriodDays in " + config.resolve("settings.json")
                + " or back the transcripts up.";
    }

    private static Integer cleanupDays(Path settingsFile) {
        if (!Files.isRegularFile(settingsFile)) {
            return null;
        }
        try {
            JsonNode days = JSON.readTree(settingsFile.toFile()).path("cleanupPeriodDays");

            return days.isNumber() ? days.intValue() : null;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }
}
