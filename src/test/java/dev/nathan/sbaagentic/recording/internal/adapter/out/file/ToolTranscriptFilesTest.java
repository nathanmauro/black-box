package dev.nathan.sbaagentic.recording.internal.adapter.out.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputPointer;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputRestorer;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrimmer;
import dev.nathan.sbaagentic.recording.internal.domain.TranscriptEvidence;
import dev.nathan.sbaagentic.recording.internal.domain.TranscriptEvidence.Status;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Fixture transcripts shaped like the ones Claude, Codex and Antigravity write on disk. */
class ToolTranscriptFilesTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path home;

    private Path claude;
    private Path codex;
    private Path gemini;
    private ToolTranscriptFiles files;

    @BeforeEach
    void roots() throws IOException {
        claude = Files.createDirectories(home.resolve(".claude/projects/-repo"));
        codex = Files.createDirectories(home.resolve(".codex/sessions/2026/11/01"));
        gemini = Files.createDirectories(home.resolve(".gemini/antigravity-cli/brain/conv/.system_generated/logs"));
        files = new ToolTranscriptFiles(
                List.of(
                        home.resolve(".claude/projects").toString(),
                        home.resolve(".codex/sessions").toString(),
                        home.resolve(".gemini").toString()),
                "zstd");
    }

    @Test
    void claudeEvidenceIncludesSubagentTranscriptsAndSpilledToolResults() throws IOException {
        String main = big("main output");
        String subagent = big("subagent output");
        String spilled = big("spilled output");
        Path transcript = claude.resolve("sess.jsonl");
        Path folder = Files.createDirectories(claude.resolve("sess/subagents/workflows/run-1"));
        Path toolResults = Files.createDirectories(claude.resolve("sess/tool-results"));
        Files.writeString(toolResults.resolve("b1x.txt"), spilled);
        Files.writeString(
                transcript,
                toolResult("toolu_01Main", main) + "\n"
                        + toolResult(
                                "toolu_01Spill",
                                "<persisted-output>\nOutput too large (30KB). Full output saved to: "
                                        + toolResults.resolve("b1x.txt").toRealPath() + "\n\nPreview (first 2KB):\n"
                                        + spilled.substring(0, 2100))
                        + "\n{\"type\":\"summary\"}\n");
        Files.writeString(folder.resolve("agent-a1.jsonl"), toolResult("toolu_01Sub", subagent) + "\n");

        var pointers = List.of(
                pointer("claude", transcript, "toolu_01Main"),
                pointer("claude", transcript, "toolu_01Sub"),
                pointer("claude", transcript, "toolu_01Spill"),
                pointer("claude", transcript, "toolu_01Gone"));
        Map<ToolOutputPointer, TranscriptEvidence> evidence = files.read(pointers);

        assertThat(evidence.get(pointers.get(0)).contains(main)).isTrue();
        assertThat(evidence.get(pointers.get(1)).contains(subagent)).isTrue();
        assertThat(evidence.get(pointers.get(2)).contains(spilled)).isTrue();
        assertThat(evidence.get(pointers.get(3)).status()).isEqualTo(Status.ID_NOT_FOUND);
        assertRoundTrip(pointers.get(1), "{\"stdout\":" + JSON.writeValueAsString(subagent) + "}");
        assertRoundTrip(pointers.get(2), JSON.writeValueAsString(spilled));
    }

    @Test
    void codexRolloutsCompressedToZstdAreReadThroughTheZstdCommand() throws Exception {
        assumeTrue(zstdInstalled(), "zstd is not installed");
        String output = big("codex aggregated output");
        String command = big("printf");
        String id = "exec-0368427b-b513-4691-8742-17a02a9195a4";
        Path plain = codex.resolve("rollout-2026-11-01T10-00-00-abc.jsonl");
        String arguments = JSON.writeValueAsString(Map.of("cmd", command));
        Files.writeString(
                plain,
                JSON.writeValueAsString(Map.of(
                                "type",
                                "response_item",
                                "payload",
                                Map.of("type", "function_call", "call_id", "call_Ab1", "arguments", arguments)))
                        + "\n"
                        + JSON.writeValueAsString(Map.of(
                                "type",
                                "event_msg",
                                "payload",
                                Map.of(
                                        "type",
                                        "item_completed",
                                        "item",
                                        Map.of("type", "CommandExecution", "id", id, "aggregated_output", output))))
                        + "\n");
        Process compress = new ProcessBuilder("zstd", "-q", "--rm", plain.toString()).start();
        assertThat(compress.waitFor()).isZero();
        assertThat(plain).doesNotExist();

        ToolOutputPointer exec = pointer("codex", plain, id);
        ToolOutputPointer call = pointer("codex", plain, "call_Ab1");
        var evidence = files.read(List.of(exec, call));

        assertThat(evidence.get(exec).contains(output)).isTrue();
        // Call arguments are JSON inside a string; their values count once decoded.
        assertThat(evidence.get(call).contains(command)).isTrue();
        assertRoundTrip(exec, JSON.writeValueAsString(output));

        var missingZstd =
                new ToolTranscriptFiles(List.of(home.resolve(".codex/sessions").toString()), "zstd-not-here");
        assertThat(missingZstd.read(List.of(exec)).get(exec).status()).isEqualTo(Status.ZSTD_UNAVAILABLE);
    }

    @Test
    void aDecompressorThatLingersAfterItsOutputIsWaitedForNotKilled() throws Exception {
        // Stands in for zstd: prints the file, closes its output, and only then exits.
        Path lingering = home.resolve("lingering-zstd");
        Files.writeString(lingering, "#!/bin/sh\ncat \"$2\"\nexec 1>&-\nsleep 0.3\nexit 0\n");
        assertThat(lingering.toFile().setExecutable(true)).isTrue();
        String output = big("lingering output");
        String id = "exec-2b3c4d5e-b513-4691-8742-17a02a9195a4";
        Path recorded = codex.resolve("rollout-2026-11-01T12-00-00-ghi.jsonl");
        Files.writeString(Path.of(recorded + ".zst"), commandCompleted(id, output) + "\n");
        var files =
                new ToolTranscriptFiles(List.of(home.resolve(".codex/sessions").toString()), lingering.toString());
        ToolOutputPointer exec = pointer("codex", recorded, id);

        TranscriptEvidence evidence = files.read(List.of(exec)).get(exec);

        assertThat(evidence.status()).isNotEqualTo(Status.UNREADABLE);
        assertThat(evidence.contains(output)).isTrue();
    }

    @Test
    void codexRolloutsMovedToArchivedSessionsStillResolve() throws Exception {
        Path archive = Files.createDirectories(home.resolve(".codex/archived_sessions"));
        var archiving = new ToolTranscriptFiles(
                List.of(home.resolve(".codex/sessions").toString(), archive.toString()), "zstd");
        String output = big("archived output");
        String id = "exec-1b2c3d4e-b513-4691-8742-17a02a9195a4";
        Path recorded = codex.resolve("rollout-2026-11-01T11-00-00-def.jsonl");
        Files.writeString(recorded, commandCompleted(id, output) + "\n");
        ToolOutputPointer exec = pointer("codex", recorded, id);
        assertThat(archiving.read(List.of(exec)).get(exec).contains(output)).isTrue();

        Path moved = Files.move(recorded, archive.resolve(recorded.getFileName()));

        assertThat(archiving.read(List.of(exec)).get(exec).contains(output)).isTrue();
        // Without archived_sessions among the roots the moved file stays out of reach.
        assertThat(files.read(List.of(exec)).get(exec).status()).isEqualTo(Status.MISSING_FILE);

        if (zstdInstalled()) {
            Process compress = new ProcessBuilder("zstd", "-q", "--rm", moved.toString()).start();
            assertThat(compress.waitFor()).isZero();
            assertThat(archiving.read(List.of(exec)).get(exec).contains(output)).isTrue();
        }
    }

    @Test
    void antigravityMatchesTheHookStepIndexBecauseItsTranscriptHasNoToolIds() throws IOException {
        String output = big("read_file content");
        Path transcript = gemini.resolve("transcript_full.jsonl");
        Files.writeString(
                transcript,
                JSON.writeValueAsString(Map.of("step_index", "20", "type", "PLANNER_RESPONSE", "content", big("plan")))
                        + "\n"
                        + JSON.writeValueAsString(Map.of("step_index", "21", "type", "GENERIC", "content", output))
                        + "\n");

        ToolOutputPointer step = new ToolOutputPointer("antigravity", transcript.toString(), "call_3951882658", 21);
        TranscriptEvidence evidence = files.read(List.of(step)).get(step);

        assertThat(evidence.contains(output)).isTrue();
        assertThat(evidence.contains(big("plan"))).isFalse();
        assertRoundTrip(step, "{\"content\":" + JSON.writeValueAsString(output) + "}");
    }

    @Test
    void readsNothingOutsideTheTranscriptRoots() throws IOException {
        Path outside = Files.createDirectories(home.resolve("elsewhere")).resolve("x.jsonl");
        Files.writeString(outside, toolResult("toolu_01Secret", big("secret")) + "\n");
        Path link = claude.resolve("link.jsonl");
        Files.createSymbolicLink(link, outside);

        var direct = pointer("claude", outside, "toolu_01Secret");
        var linked = pointer("claude", link, "toolu_01Secret");
        var relative = new ToolOutputPointer("claude", "relative.jsonl", "toolu_01Secret", null);
        var missing = pointer("claude", claude.resolve("missing.jsonl"), "toolu_01Secret");
        var evidence = files.read(List.of(direct, linked, relative, missing));

        assertThat(evidence.get(direct).status()).isEqualTo(Status.OUTSIDE_ROOTS);
        assertThat(evidence.get(linked).status()).isEqualTo(Status.OUTSIDE_ROOTS);
        assertThat(evidence.get(relative).status()).isEqualTo(Status.OUTSIDE_ROOTS);
        assertThat(evidence.get(missing).status()).isEqualTo(Status.MISSING_FILE);
    }

    private void assertRoundTrip(ToolOutputPointer pointer, String outputJson) {
        var original = new ToolOutputTrim.Columns(null, null, outputJson, null);
        TranscriptEvidence evidence = files.read(List.of(pointer)).get(pointer);

        var outcome = ToolOutputTrimmer.trim("PostToolUse", original, pointer, evidence);

        assertThat(outcome.verdict()).isEqualTo(ToolOutputTrimmer.Verdict.TRIMMED);
        assertThat(outcome.trimmed().toolOutputJson().length()).isLessThan(outputJson.length());
        TranscriptEvidence reread = files.read(List.of(pointer)).get(pointer);
        assertThat(ToolOutputRestorer.restore(outcome.trimmed(), outcome.record(), reread)
                        .columns())
                .isEqualTo(original);
    }

    private static ToolOutputPointer pointer(String source, Path transcript, String id) {
        return new ToolOutputPointer(source, transcript.toString(), id, null);
    }

    private static String commandCompleted(String id, String output) throws IOException {
        return JSON.writeValueAsString(Map.of(
                "type",
                "event_msg",
                "payload",
                Map.of(
                        "type",
                        "item_completed",
                        "item",
                        Map.of("type", "CommandExecution", "id", id, "aggregated_output", output))));
    }

    private static String toolResult(String id, String content) throws IOException {
        return JSON.writeValueAsString(Map.of(
                "type",
                "user",
                "message",
                Map.of(
                        "role",
                        "user",
                        "content",
                        List.of(Map.of("type", "tool_result", "tool_use_id", id, "content", content)))));
    }

    private static String big(String label) {
        return (label + " é 😀 \"q\" \\ \n").repeat(400);
    }

    private static boolean zstdInstalled() {
        try {
            return new ProcessBuilder("zstd", "--version").start().waitFor() == 0;
        } catch (IOException | InterruptedException missing) {
            return false;
        }
    }
}
