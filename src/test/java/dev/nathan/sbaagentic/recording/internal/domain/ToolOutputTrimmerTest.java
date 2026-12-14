package dev.nathan.sbaagentic.recording.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.recording.internal.application.ToolOutputTrimCodec;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrim.Columns;
import dev.nathan.sbaagentic.recording.internal.domain.ToolOutputTrimmer.Verdict;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolOutputTrimmerTest {

    private static final ToolOutputPointer POINTER =
            new ToolOutputPointer("claude", "/transcripts/s.jsonl", "toolu_1", null);

    private static final String STDOUT = lines("stdout", 400);
    private static final String STDERR = lines("stderr", 300);

    @Test
    void clipsOnlyVerifiedLongStringsAndRestoresEveryColumnByteForByte() {
        String output = "{\"stdout\": \"" + escaped(STDOUT) + "\",\n  \"stderr\":\"" + escaped(STDERR)
                + "\", \"exit_code\": 1.10e1, \"interrupted\": false}";
        Columns original = new Columns(STDOUT, "{\"command\":\"make test\"}", output, "{\"tool_use_id\":\"toolu_1\"}");
        // The transcript holds stdout (inside a longer string), but not stderr.
        TranscriptEvidence evidence = TranscriptEvidence.found(List.of("prefix " + STDOUT + " suffix"));

        var outcome = ToolOutputTrimmer.trim("PostToolUse", original, POINTER, evidence);

        assertThat(outcome.verdict()).isEqualTo(Verdict.TRIMMED);
        Columns trimmed = outcome.trimmed();
        JsonSpans.Node output2 = JsonSpans.parse(trimmed.toolOutputJson());
        assertThat(output2.text("stdout")).startsWith(STDOUT.substring(0, ToolOutputTrim.HEAD));
        assertThat(output2.text("stdout")).contains("…[trimmed ").endsWith(STDOUT.substring(STDOUT.length() - 512));
        assertThat(output2.text("stderr")).isEqualTo(STDERR);
        assertThat(trimmed.toolOutputJson()).contains("\"exit_code\": 1.10e1, \"interrupted\": false}");
        assertThat(trimmed.text()).hasSize(ToolOutputTrim.HEAD + ToolOutputTrim.TAIL + markerLength(STDOUT));
        assertThat(outcome.record().clips())
                .extracting(ToolOutputTrim.Clip::column, ToolOutputTrim.Clip::path)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(ToolOutputTrim.TOOL_OUTPUT, "/stdout"),
                        org.assertj.core.groups.Tuple.tuple(ToolOutputTrim.TEXT, ""));

        var restored = ToolOutputRestorer.restore(trimmed, outcome.record(), evidence);

        assertThat(restored.ok()).isTrue();
        assertThat(restored.columns()).isEqualTo(original);
    }

    @Test
    void neverTrimsIntentHumanPromptsOrUnprovenValues() {
        Columns columns = new Columns(STDOUT, null, "\"" + escaped(STDOUT) + "\"", "{\"kind\":\"handoff\"}");
        TranscriptEvidence evidence = TranscriptEvidence.found(List.of(STDOUT));

        assertThat(ToolOutputTrimmer.trim("PostToolUse", columns, POINTER, evidence)
                        .verdict())
                .isEqualTo(Verdict.INTENT);
        assertThat(ToolOutputTrimmer.trim("Decision", columns, POINTER, evidence)
                        .verdict())
                .isEqualTo(Verdict.NOT_A_TOOL_CALL);
        assertThat(ToolOutputTrimmer.trim("UserPromptSubmit", columns, POINTER, evidence)
                        .verdict())
                .isEqualTo(Verdict.NOT_A_TOOL_CALL);

        Columns tool = new Columns(null, null, "\"" + escaped(STDOUT) + "\"", "{}");
        assertThat(ToolOutputTrimmer.trim("PostToolUse", tool, POINTER, TranscriptEvidence.found(List.of(STDERR)))
                        .verdict())
                .isEqualTo(Verdict.UNVERIFIED);
        assertThat(ToolOutputTrimmer.trim(
                                "post_tool_use",
                                tool,
                                POINTER,
                                TranscriptEvidence.of(TranscriptEvidence.Status.MISSING_FILE))
                        .verdict())
                .isEqualTo(Verdict.UNVERIFIED);
    }

    @Test
    void removesRawHookCopiesOfStoredColumnsLosslesslyWithoutATranscript() {
        String input = "{\"command\":\"ls\"}";
        String output = "{\"stdout\":\"a\",\"exit_code\":0}";
        for (String metadata : List.of(
                "{\"rawHook\":{\"session_id\":\"s\",\"tool_input\":" + input + ",\"tool_response\":" + output
                        + "},\"x\":1}",
                "{\"rawHook\":{\"tool_input\":" + input + ", \"tool_response\":" + output + ", \"tail\":true}}",
                "{\"rawHook\":{\"tool_input\":" + input + ",\"tool_response\":" + output + "}}",
                "{\"rawHook\":{\"a\":1,\"tool_response\": " + output + "}}")) {
            Columns original = new Columns(null, input, output, metadata);

            var outcome = ToolOutputTrimmer.trim("PostToolUse", original, null, null);

            assertThat(outcome.verdict()).as(metadata).isEqualTo(Verdict.TRIMMED);
            assertThat(outcome.trimmed().metadataJson()).doesNotContain("tool_response");
            assertThat(JsonSpans.tryParse(outcome.trimmed().metadataJson())).isNotNull();
            assertThat(outcome.record().needsTranscript()).isFalse();
            var restored = ToolOutputRestorer.restore(
                    outcome.trimmed(), outcome.record(), TranscriptEvidence.found(List.of()));
            assertThat(restored.columns()).as(metadata).isEqualTo(original);
        }
    }

    @Test
    void keepsARawHookCopyThatOnlyMatchesAfterReformatting() {
        Columns original =
                new Columns(null, "{\"command\":\"ls\"}", null, "{\"rawHook\":{\"tool_input\":{\"command\": \"ls\"}}}");

        assertThat(ToolOutputTrimmer.trim("PostToolUse", original, null, null).verdict())
                .isEqualTo(Verdict.NOTHING_TO_TRIM);
    }

    @Test
    void restoresAsciiEscapedPayloadsAndNeverSplitsASurrogatePair() {
        String value = "x".repeat(ToolOutputTrim.HEAD - 1) + "😀" + "é".repeat(3000) + "😀"
                + "y".repeat(ToolOutputTrim.TAIL - 1);
        String output = "{\"result\":" + JsonStringCodec.ASCII.encode(value) + "}";
        Columns original = new Columns(null, null, output, null);
        TranscriptEvidence evidence = TranscriptEvidence.found(List.of(value));

        var outcome = ToolOutputTrimmer.trim("PostToolUse", original, POINTER, evidence);

        assertThat(outcome.verdict()).isEqualTo(Verdict.TRIMMED);
        ToolOutputTrim.Clip clip = outcome.record().clips().getFirst();
        assertThat(clip.encoding()).isEqualTo("ascii");
        assertThat(clip.head()).isEqualTo(ToolOutputTrim.HEAD - 1);
        assertThat(clip.tail()).isEqualTo(ToolOutputTrim.TAIL - 1);
        assertThat(outcome.trimmed().toolOutputJson()).doesNotContain("é");
        assertThat(ToolOutputRestorer.restore(outcome.trimmed(), outcome.record(), evidence)
                        .columns())
                .isEqualTo(original);
    }

    @Test
    void restoreFailsClosedWhenThePreviewOrTheTranscriptChanged() {
        Columns original = new Columns(null, null, "[\"" + escaped(STDOUT) + "\"]", null);
        TranscriptEvidence evidence = TranscriptEvidence.found(List.of(STDOUT));
        var outcome = ToolOutputTrimmer.trim("PostToolUse", original, POINTER, evidence);

        TranscriptEvidence edited = TranscriptEvidence.found(List.of(STDOUT.replace("line 200", "line 2OO")));
        assertThat(ToolOutputRestorer.restore(outcome.trimmed(), outcome.record(), edited)
                        .failure())
                .isEqualTo(ToolOutputRestorer.Failure.NOT_IN_TRANSCRIPT);

        Columns tampered = outcome.trimmed().with(ToolOutputTrim.TOOL_OUTPUT, "[\"short\"]");
        assertThat(ToolOutputRestorer.restore(tampered, outcome.record(), evidence)
                        .failure())
                .isEqualTo(ToolOutputRestorer.Failure.PAYLOAD_CHANGED);
    }

    @Test
    void clipsAValueTheCaptureBridgeAlreadyClippedAndRestoresItThroughTheStoredRecord() {
        String full = lines("rollout", 900);
        String notice = "\n[... cockpit clipped " + (full.length() - 16_000)
                + " chars; replay via transcript_path=/t.jsonl tool_use_id=toolu_1 ...]\n";
        String stored = full.substring(0, 8_000) + notice + full.substring(full.length() - 8_000);
        String output = "{\"stdout\":\"" + escaped(stored) + "\"}";
        // The text column holds a JSON rendering of the same output, so its leaf clips too.
        Columns original = new Columns(output, null, output, null);
        TranscriptEvidence evidence = TranscriptEvidence.found(List.of(full));

        var outcome = ToolOutputTrimmer.trim("PostToolUse", original, POINTER, evidence);

        assertThat(outcome.verdict()).isEqualTo(Verdict.TRIMMED);
        assertThat(outcome.record().clips())
                .extracting(ToolOutputTrim.Clip::column, ToolOutputTrim.Clip::leaf)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(ToolOutputTrim.TOOL_OUTPUT, 0),
                        org.assertj.core.groups.Tuple.tuple(ToolOutputTrim.TEXT, 0));
        ToolOutputTrim.Split split = outcome.record().clips().getFirst().split();
        assertThat(split).isNotNull();
        assertThat(split.middle()).isEqualTo(notice);
        assertThat(split.headChars()).isEqualTo(8_000);
        assertThat(split.tailChars()).isEqualTo(8_000);
        assertThat(outcome.trimmed().text()).hasSizeLessThan(2_600);

        // The stored record round-trips through its JSON form and still restores exactly.
        ToolOutputTrim.Record stored2 = ToolOutputTrimCodec.record(
                ToolOutputTrimCodec.pointerJson(outcome.record().pointer()),
                ToolOutputTrimCodec.clipsJson(outcome.record()));
        assertThat(ToolOutputRestorer.restore(outcome.trimmed(), stored2, evidence)
                        .columns())
                .isEqualTo(original);

        String changedTail = full.substring(0, full.length() - 10) + "0123456789";
        assertThat(ToolOutputRestorer.restore(
                                outcome.trimmed(), stored2, TranscriptEvidence.found(List.of(changedTail)))
                        .failure())
                .isEqualTo(ToolOutputRestorer.Failure.NOT_IN_TRANSCRIPT);
    }

    @Test
    void neverStoresALongUnprovenMiddle() {
        String full = lines("rollout", 900);
        String invented = "x".repeat(ToolOutputTrim.MAX_SPLIT_MIDDLE + 1);
        String stored = full.substring(0, 8_000) + invented + full.substring(full.length() - 8_000);
        Columns original = new Columns(null, null, "\"" + escaped(stored) + "\"", null);

        var outcome = ToolOutputTrimmer.trim("PostToolUse", original, POINTER, TranscriptEvidence.found(List.of(full)));

        assertThat(outcome.verdict()).isEqualTo(Verdict.UNVERIFIED);
    }

    @Test
    void readsPointersFromEveryEnvelope() {
        assertThat(
                        ToolOutputPointer.from(
                                "claude",
                                "{\"cockpit_capture\":{\"replay\":{\"transcript_path\":\"/a.jsonl\",\"tool_use_id\":\"toolu_9\"}}}"))
                .contains(new ToolOutputPointer("claude", "/a.jsonl", "toolu_9", null));
        assertThat(ToolOutputPointer.from(
                        "codex", "{\"rawHook\":{\"transcript_path\":\"/r.jsonl\",\"tool_use_id\":\"exec-1\"}}"))
                .contains(new ToolOutputPointer("codex", "/r.jsonl", "exec-1", null));
        var antigravity = ToolOutputPointer.from(
                        "antigravity",
                        "{\"hookExtras\":{\"transcriptPath\":\"/t/transcript_full.jsonl\","
                                + "\"toolCall\":{\"id\":\"call_5\"},\"stepIdx\":21}}")
                .orElseThrow();
        assertThat(antigravity)
                .isEqualTo(new ToolOutputPointer("antigravity", "/t/transcript_full.jsonl", "call_5", 21));
        assertThat(antigravity.matchesByStep()).isTrue();
        assertThat(ToolOutputPointer.from("claude", "{\"tool_use_id\":\"toolu_1\"}"))
                .isEmpty();
    }

    private static int markerLength(String value) {
        return ToolOutputTrim.marker(value.length() - ToolOutputTrim.HEAD - ToolOutputTrim.TAIL)
                .length();
    }

    private static String lines(String prefix, int count) {
        StringBuilder out = new StringBuilder();
        for (int index = 0; index < count; index++) {
            out.append(prefix).append(" line ").append(index).append(" \"quoted\" \\ tab\t\n");
        }

        return out.toString();
    }

    private static String escaped(String value) {
        String literal = JsonStringCodec.JSON.encode(value);

        return literal.substring(1, literal.length() - 1);
    }
}
