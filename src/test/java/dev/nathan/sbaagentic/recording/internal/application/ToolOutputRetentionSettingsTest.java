package dev.nathan.sbaagentic.recording.internal.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ToolOutputRetentionSettingsTest {

    @TempDir
    Path home;

    @Test
    void extraClaudeConfigFoldersBesideTheDefaultAreTranscriptRoots() throws Exception {
        Files.createDirectories(home.resolve(".claude-work").resolve("projects"));
        Files.createDirectories(home.resolve(".claude-alt").resolve("projects"));
        Files.createDirectories(home.resolve(".claude-empty"));
        Files.createDirectories(home.resolve(".clauderc"));

        assertThat(ToolOutputRetentionSettings.claudeProjectRoots(home))
                .containsExactly(
                        home.resolve(".claude").resolve("projects").toString(),
                        home.resolve(".claude-alt").resolve("projects").toString(),
                        home.resolve(".claude-work").resolve("projects").toString());
    }

    @Test
    void anUnreadableHomeStillYieldsTheDefaultRoot() {
        Path missing = home.resolve("missing");

        assertThat(ToolOutputRetentionSettings.claudeProjectRoots(missing))
                .containsExactly(missing.resolve(".claude").resolve("projects").toString());
    }
}
