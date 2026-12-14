package dev.nathan.sbaagentic.recording.internal.adapter.out.file;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClaudeTranscriptCleanupTest {

    @TempDir
    Path home;

    @Test
    void warnsWhenClaudeKeepsItsDefaultThirtyDayCleanup() throws IOException {
        Path projects = Files.createDirectories(home.resolve(".claude/projects"));

        List<String> warnings = ClaudeTranscriptCleanup.warnings(List.of(projects.toString()));

        assertThat(warnings).singleElement().asString().contains("after 30 days (by default)");
    }

    @Test
    void localSettingsOverrideAndALongPeriodIsQuiet() throws IOException {
        Path projects = Files.createDirectories(home.resolve(".claude/projects"));
        Files.writeString(home.resolve(".claude/settings.json"), "{\"cleanupPeriodDays\": 36500}");

        assertThat(ClaudeTranscriptCleanup.warnings(List.of(projects.toString())))
                .isEmpty();

        Files.writeString(home.resolve(".claude/settings.local.json"), "{\"cleanupPeriodDays\": 60}");

        assertThat(ClaudeTranscriptCleanup.warnings(List.of(projects.toString())))
                .singleElement()
                .asString()
                .contains("after 60 days (per cleanupPeriodDays)");
    }

    @Test
    void ignoresRootsThatAreNotClaudeProjectFolders() throws IOException {
        Path codex = Files.createDirectories(home.resolve(".codex/sessions"));
        Path missing = home.resolve(".claude-other/projects");

        assertThat(ClaudeTranscriptCleanup.warnings(List.of(codex.toString(), missing.toString())))
                .isEmpty();
    }
}
