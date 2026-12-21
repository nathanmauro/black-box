package dev.nathan.sbaagentic.recording.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nathan.sbaagentic.recording.ClosedLoop;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Carry;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Handoff;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Origin;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class HandoffLoopsTest {

    private static final Pattern CHECKPOINT = Pattern.compile("^Mechanical checkpoint", Pattern.MULTILINE);
    private static final UnaryOperator<String> NO_REDACTION = UnaryOperator.identity();

    @Test
    void repeatedLoopsStayClosedLoopsLeaveAndTheRestCarryByteIdentical() {
        Handoff a = handoff(
                "aaaaaaaa-1",
                "s1",
                "2026-12-20T10:00:00Z",
                "A",
                List.of("Ship the fix", "Ask  Nathan about X", "Rerun CI"));

        Carry carry = HandoffLoops.carry(
                List.of(a),
                List.of("ship the  FIX"),
                List.of(new ClosedLoop("rerun ci", "done", "green on main")),
                NO_REDACTION);

        assertThat(carry.openLoops()).containsExactly("ship the  FIX", "Ask  Nathan about X");
        assertThat(carry.carried()).singleElement().satisfies(carried -> {
            assertThat(carried.loop()).isEqualTo("Ask  Nathan about X");
            assertThat(carried.from()).isEqualTo("aaaaaaaa-1");
            assertThat(carried.origin()).isEqualTo(new Origin("aaaaaaaa-1", Instant.parse("2026-12-20T10:00:00Z")));
        });
        assertThat(carry.repeated())
                .singleElement()
                .satisfies(repeated -> assertThat(repeated.origin().eventId()).isEqualTo("aaaaaaaa-1"));
        assertThat(carry.closed()).singleElement().satisfies(closed -> {
            assertThat(closed.matched()).isTrue();
            assertThat(closed.from()).isEqualTo("aaaaaaaa-1");
        });
        assertThat(carry.unmatched()).isEmpty();
        assertThat(carry.replaces()).containsExactly("aaaaaaaa-1");
    }

    @Test
    void aRewordedLoopIsCarriedAlongsideTheNewWordingUntilTheOldOneIsClosed() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Nathan: pick a port"));

        Carry reworded = HandoffLoops.carry(List.of(a), List.of("Nathan: choose the port"), List.of(), NO_REDACTION);
        Carry closed = HandoffLoops.carry(
                List.of(a),
                List.of("Nathan: choose the port"),
                List.of(new ClosedLoop("Nathan: pick a port", "dropped", "reworded")),
                NO_REDACTION);

        assertThat(reworded.openLoops()).containsExactly("Nathan: choose the port", "Nathan: pick a port");
        assertThat(closed.openLoops()).containsExactly("Nathan: choose the port");
    }

    @Test
    void aCloseThatMatchesNothingIsReportedAndRemovesNothing() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Keep me"));

        Carry carry = HandoffLoops.carry(
                List.of(a), List.of(), List.of(new ClosedLoop("Not a loop", "done", null)), NO_REDACTION);

        assertThat(carry.openLoops()).containsExactly("Keep me");
        assertThat(carry.unmatched()).containsExactly("Not a loop");
    }

    @Test
    void aCarriedLoopKeepsItsFirstOriginAcrossGenerations() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-18T10:00:00Z", "A", List.of("Old loop"));
        Carry first = HandoffLoops.carry(List.of(a), List.of(), List.of(), NO_REDACTION);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("contextSummary", "B");
        metadata.put("openLoops", first.openLoops());
        HandoffLoops.writeMetadata(metadata, first);
        Handoff b = Handoff.fromMetadata("bbbbbbbb-2", "s1", "claude", Instant.parse("2026-12-19T10:00:00Z"), metadata);

        Carry second = HandoffLoops.carry(List.of(b), List.of(), List.of(), NO_REDACTION);

        assertThat(b.carried("old  LOOP")).isTrue();
        assertThat(second.carried()).singleElement().satisfies(carried -> {
            assertThat(carried.from()).isEqualTo("bbbbbbbb-2");
            assertThat(carried.origin()).isEqualTo(new Origin("aaaaaaaa-1", Instant.parse("2026-12-18T10:00:00Z")));
        });
    }

    @Test
    void theCallersWordingIsComparedAfterRedactionLikeStoredText() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("rotate key [REDACTED]"));

        Carry carry = HandoffLoops.carry(
                List.of(a), List.of("rotate key sk-123"), List.of(), loop -> loop.replace("sk-123", "[REDACTED]"));

        assertThat(carry.carried()).isEmpty();
        assertThat(carry.openLoops()).containsExactly("rotate key sk-123");
    }

    @Test
    void standingMirrorsTheBriefsReplacementRules() {
        Handoff old = handoff("11111111-a", "s1", "2026-12-20T09:00:00Z", "first", List.of("x"));
        Handoff newer = handoff("22222222-b", "s1", "2026-12-20T10:00:00Z", "second", List.of("y"));
        Handoff other = handoff("33333333-c", "s2", "2026-12-20T08:00:00Z", "other", List.of("z"));
        Handoff successor =
                handoff("44444444-d", "s3", "2026-12-20T11:00:00Z", "Successor of handoff 33333333", List.of());
        Handoff checkpointAfterAuthored = handoff(
                "55555555-e", "s1", "2026-12-20T10:00:25Z", "Mechanical checkpoint, written by a hook", List.of("t"));
        Handoff loneCheckpoint =
                handoff("66666666-f", "s4", "2026-12-20T07:00:00Z", "Mechanical checkpoint, lone", List.of("w"));

        List<Handoff> standing = HandoffLoops.standing(
                List.of(successor, checkpointAfterAuthored, newer, old, other, loneCheckpoint), CHECKPOINT);

        assertThat(standing).extracting(Handoff::id).containsExactly("44444444-d", "22222222-b", "66666666-f");
    }

    @Test
    void checkpointDetectionLooksOnlyAtTheOpening() {
        String late = "x".repeat(HandoffLoops.CHECKPOINT_OPENING_CHARS) + "\nMechanical checkpoint";

        assertThat(HandoffLoops.isCheckpoint("Mechanical checkpoint, by hook", CHECKPOINT))
                .isTrue();
        assertThat(HandoffLoops.isCheckpoint("Intro\nMechanical checkpoint", CHECKPOINT))
                .isTrue();
        assertThat(HandoffLoops.isCheckpoint(late, CHECKPOINT)).isFalse();
        assertThat(HandoffLoops.isCheckpoint("Mechanical checkpoint", null)).isFalse();
    }

    @Test
    void closedLoopRequiresALoopAndAKnownOutcome() {
        assertThat(new ClosedLoop(" a ", "DONE", " ").outcome()).isEqualTo("done");
        assertThat(new ClosedLoop(" a ", "DONE", " ").note()).isNull();
        assertThatThrownBy(() -> new ClosedLoop(" ", "done", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClosedLoop("a", "finished", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("done, dropped");
    }

    private static Handoff handoff(String id, String session, String at, String summary, List<String> loops) {
        return new Handoff(id, session, "claude", "/repo", Instant.parse(at), summary, loops, Map.of(), Set.of());
    }
}
