package dev.nathan.sbaagentic.recording.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nathan.sbaagentic.recording.ClosedLoop;
import dev.nathan.sbaagentic.recording.OpenLoopIds;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Account;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Entry;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Handoff;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Ledger;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Loop;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Origin;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Rules;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.State;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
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
    private static final Instant TEN = Instant.parse("2026-12-20T10:00:00Z");

    @Test
    void repeatedLoopsStayClosedLoopsLeaveAndTheRestCarryByteIdentical() {
        Handoff a = handoff(
                "aaaaaaaa-1",
                "s1",
                "2026-12-20T10:00:00Z",
                "A",
                List.of("Ship the fix", "Ask  Nathan about X", "Rerun CI"));

        Account carry = HandoffLoops.carry(
                List.of(a),
                List.of("ship the  FIX"),
                List.of(new ClosedLoop("rerun ci", "done", "green on main")),
                NO_REDACTION);

        assertThat(carry.openLoops()).containsExactly("ship the  FIX", "Ask  Nathan about X");
        assertThat(carry.carried()).singleElement().satisfies(carried -> {
            assertThat(carried.loop()).isEqualTo("Ask  Nathan about X");
            assertThat(carried.from()).isEqualTo("aaaaaaaa-1");
            assertThat(carried.origin()).isEqualTo(new Origin("aaaaaaaa-1", TEN));
        });
        assertThat(carry.entries().getFirst().state()).isEqualTo(State.KEPT);
        assertThat(carry.entries().getFirst().origin().eventId()).isEqualTo("aaaaaaaa-1");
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

        Account reworded = HandoffLoops.carry(List.of(a), List.of("Nathan: choose the port"), List.of(), NO_REDACTION);
        Account closed = HandoffLoops.carry(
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

        Account carry = HandoffLoops.carry(
                List.of(a), List.of(), List.of(new ClosedLoop("Not a loop", "done", null)), NO_REDACTION);

        assertThat(carry.openLoops()).containsExactly("Keep me");
        assertThat(carry.unmatched()).containsExactly("Not a loop");
        assertThat(carry.closed().getFirst().reason()).isEqualTo("no-such-loop");
    }

    @Test
    void aCarriedLoopKeepsItsFirstOriginAndItsIdAcrossGenerations() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-18T10:00:00Z", "A", List.of("Old loop"));
        String id = a.loops().getFirst().id();
        Handoff b = stored("bbbbbbbb-2", "s1", "2026-12-19T10:00:00Z", "B", carryAll(a, List.of()));

        Account second = HandoffLoops.carry(List.of(b), List.of(), List.of(), NO_REDACTION);

        assertThat(b.loops()).singleElement().satisfies(loop -> {
            assertThat(loop.carried()).isTrue();
            assertThat(loop.id()).isEqualTo(id);
        });
        assertThat(second.carried()).singleElement().satisfies(carried -> {
            assertThat(carried.from()).isEqualTo("bbbbbbbb-2");
            assertThat(carried.origin()).isEqualTo(new Origin("aaaaaaaa-1", Instant.parse("2026-12-18T10:00:00Z")));
            assertThat(carried.id()).isEqualTo(id);
        });
    }

    @Test
    void theCallersWordingIsComparedAfterRedactionLikeStoredText() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("rotate key [REDACTED]"));

        Account carry = HandoffLoops.carry(
                List.of(a), List.of("rotate key sk-123"), List.of(), loop -> loop.replace("sk-123", "[REDACTED]"));

        assertThat(carry.carried()).isEmpty();
        assertThat(carry.openLoops()).containsExactly("rotate key sk-123");
        assertThat(carry.entries().getFirst().id())
                .isEqualTo(a.loops().getFirst().id());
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
    void aHandoffThatRecordedWhatItReplacedIsBelievedOverItsSummary() {
        Handoff cited = handoff("11111111-a", "s1", "2026-12-20T08:00:00Z", "cited", List.of("x"));
        Handoff taken = handoff("22222222-b", "s2", "2026-12-20T09:00:00Z", "taken", List.of("y"));
        Handoff citing = Handoff.fromMetadata(
                "33333333-c",
                "s3",
                "claude",
                java.time.Instant.parse("2026-12-20T10:00:00Z"),
                java.util.Map.of("contextSummary", "Cites 11111111", "replaces", List.of("22222222-b")));
        Handoff empty = Handoff.fromMetadata(
                "44444444-d",
                "s4",
                "claude",
                java.time.Instant.parse("2026-12-20T11:00:00Z"),
                java.util.Map.of("contextSummary", "Successor of 33333333", "replaces", List.of()));

        List<Handoff> standing = HandoffLoops.standing(List.of(empty, citing, taken, cited), CHECKPOINT);

        assertThat(standing).extracting(Handoff::id).containsExactly("44444444-d", "33333333-c", "11111111-a");
        assertThat(cited.replaces()).isNull();
        assertThat(empty.replaces()).isEmpty();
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
    void closedLoopNeedsATargetAKnownOutcomeAndAReplacementWhenSuperseded() {
        assertThat(new ClosedLoop(" a ", "DONE", " ").outcome()).isEqualTo("done");
        assertThat(new ClosedLoop(" a ", "DONE", " ").note()).isNull();
        assertThat(new ClosedLoop("L-0123456789", "done", null).id()).isEqualTo("L-0123456789");
        assertThat(new ClosedLoop("L-0123456789", "done", null).loop()).isNull();
        assertThat(ClosedLoop.superseded("old wording", "new wording").outcome())
                .isEqualTo("superseded");
        assertThatThrownBy(() -> new ClosedLoop(" ", "done", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClosedLoop("a", "finished", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("done, dropped, superseded");
        assertThatThrownBy(() -> new ClosedLoop(null, "a", "superseded", null, " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("replacedBy");
    }

    @Test
    void everyLoopHasAnIdThatStaysTheSameHoweverItIsRestated() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Ship the fix", "Rerun CI"));
        String ship = a.loops().getFirst().id();

        Account kept = HandoffLoops.carry(List.of(a), List.of("ship  the FIX"), List.of(), NO_REDACTION);
        Handoff b = stored("bbbbbbbb-2", "s1", "2026-12-20T11:00:00Z", "B", kept);

        assertThat(ship).matches("L-[0-9a-f]{10}").isEqualTo(OpenLoopIds.derived("aaaaaaaa-1", "Ship the fix"));
        assertThat(a.loops()).extracting(Loop::id).doesNotHaveDuplicates();
        assertThat(kept.ids("bbbbbbbb-2", NO_REDACTION))
                .containsExactly(ship, a.loops().get(1).id());
        assertThat(b.loops())
                .extracting(Loop::id)
                .containsExactly(ship, a.loops().get(1).id());
        assertThat(b.loops().getFirst().origin().eventId()).isEqualTo("aaaaaaaa-1");
    }

    @Test
    void aNewLoopGetsItsIdFromTheHandoffThatFirstStatesIt() {
        Account first = HandoffLoops.carry(List.of(), List.of("Brand new"), List.of(), NO_REDACTION);
        Handoff stored = stored("cccccccc-3", "s1", "2026-12-20T12:00:00Z", "C", first);

        assertThat(first.entries().getFirst().id()).isNull();
        assertThat(first.ids("cccccccc-3", NO_REDACTION))
                .containsExactly(OpenLoopIds.derived("cccccccc-3", "Brand new"));
        assertThat(stored.loops().getFirst().id()).isEqualTo(OpenLoopIds.derived("cccccccc-3", "Brand new"));
    }

    @Test
    void handoffsWrittenBeforeIdsExistedGetTheSameIdsOnEveryRead() {
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("openLoops", List.of("Stated here", "Carried in"));
        legacy.put(
                HandoffLoops.CARRIED_LOOPS,
                List.of(Map.of(
                        "loop", "Carried in", "from", "aaaaaaaa-1", "origin", "99999999-0", "since", TEN.toString())));

        Handoff read = Handoff.fromMetadata("bbbbbbbb-2", "s1", "claude", TEN.plusSeconds(60), legacy);

        assertThat(read.loops())
                .extracting(Loop::id)
                .containsExactly(
                        OpenLoopIds.derived("bbbbbbbb-2", "Stated here"),
                        OpenLoopIds.derived("99999999-0", "Carried in"));
        assertThat(OpenLoopIds.of("bbbbbbbb-2", legacy, List.of("Stated here", "Carried in")))
                .containsExactlyElementsOf(read.loops().stream().map(Loop::id).toList());
    }

    @Test
    void aHandoffClosesALoopByItsId() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Ship the fix", "Rerun CI"));
        String rerun = a.loops().get(1).id();

        Account account = HandoffLoops.carry(
                List.of(a), List.of(), List.of(ClosedLoop.byId(rerun, "done", "green")), NO_REDACTION);

        assertThat(account.openLoops()).containsExactly("Ship the fix");
        assertThat(account.closed()).singleElement().satisfies(closed -> {
            assertThat(closed.matched()).isTrue();
            assertThat(closed.id()).isEqualTo(rerun);
            assertThat(closed.loop()).isEqualTo("Rerun CI");
            assertThat(closed.matchedBy()).isEqualTo("id");
        });
    }

    @Test
    void aCloseByWordingStillMatchesButIsMarkedAsTheFallback() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Rerun CI"));

        Account account = HandoffLoops.carry(
                List.of(a), List.of(), List.of(new ClosedLoop("rerun  ci", "done", null)), NO_REDACTION);

        assertThat(account.openLoops()).isEmpty();
        assertThat(account.closed()).singleElement().satisfies(closed -> {
            assertThat(closed.matchedBy()).isEqualTo("text");
            assertThat(closed.id()).isEqualTo(a.loops().getFirst().id());
        });
    }

    @Test
    void anUnknownIdClosesNothingAndSaysWhy() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Keep me"));

        Account account = HandoffLoops.carry(
                List.of(a), List.of(), List.of(ClosedLoop.byId("L-0000000000", "done", null)), NO_REDACTION);

        assertThat(account.openLoops()).containsExactly("Keep me");
        assertThat(account.unmatched()).containsExactly("L-0000000000");
        assertThat(account.closed().getFirst().reason()).isEqualTo("unknown-id");
    }

    @Test
    void supersededClosesTheOldWordingAndLeavesOnlyTheReplacementOpen() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-18T10:00:00Z", "A", List.of("Nathan: pick a port"));
        String old = a.loops().getFirst().id();

        Account account = HandoffLoops.carry(
                List.of(a),
                List.of("Nathan: choose the port"),
                List.of(ClosedLoop.superseded(old, "Nathan: choose the port")),
                NO_REDACTION);

        assertThat(account.openLoops()).containsExactly("Nathan: choose the port");
        assertThat(account.entries()).singleElement().satisfies(entry -> {
            assertThat(entry.supersedes()).containsExactly(old);
            assertThat(entry.origin()).isEqualTo(new Origin("aaaaaaaa-1", Instant.parse("2026-12-18T10:00:00Z")));
            assertThat(entry.id()).isNotNull().isNotEqualTo(old);
        });
        assertThat(account.closed()).singleElement().satisfies(closed -> {
            assertThat(closed.matched()).isTrue();
            assertThat(closed.replacedBy())
                    .isEqualTo(account.entries().getFirst().id());
        });

        Handoff b = stored("bbbbbbbb-2", "s1", "2026-12-19T10:00:00Z", "B", account);
        assertThat(b.loops()).singleElement().satisfies(loop -> {
            assertThat(loop.id()).isEqualTo(account.entries().getFirst().id());
            assertThat(loop.supersedes()).containsExactly(old);
            assertThat(loop.origin().eventId()).isEqualTo("aaaaaaaa-1");
        });
        assertThat(b.closedIds()).containsExactly(old);
    }

    @Test
    void supersededOpensAReplacementTheCallerDidNotList() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Pick a port", "Other"));

        Account account = HandoffLoops.account(
                List.of(a),
                Ledger.none(),
                List.of("Mine"),
                List.of(ClosedLoop.superseded("pick a port", "Use port 8766 unless taken")),
                NO_REDACTION,
                Rules.ledgerOnly());

        assertThat(account.openLoops()).containsExactly("Mine", "Use port 8766 unless taken");
        assertThat(account.setAside()).extracting(HandoffLoops.SetAside::loop).containsExactly("Other");
    }

    @Test
    void supersededByAnotherOpenLoopKeepsThatLoopWithoutRestatingIt() {
        Handoff a =
                handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Fix parser", "Fix lexer and parser"));
        String parser = a.loops().get(0).id();
        String both = a.loops().get(1).id();

        Account account = HandoffLoops.account(
                List.of(a),
                Ledger.none(),
                List.of(),
                List.of(ClosedLoop.superseded(parser, both)),
                NO_REDACTION,
                Rules.ledgerOnly());

        assertThat(account.openLoops()).containsExactly("Fix lexer and parser");
        assertThat(account.entries().getFirst().id()).isEqualTo(both);
        assertThat(account.entries().getFirst().supersedes()).containsExactly(parser);
        assertThat(account.setAside()).isEmpty();
    }

    @Test
    void supersededNeedsAReplacementThatStaysOpen() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("One", "Two"));
        String one = a.loops().get(0).id();
        String two = a.loops().get(1).id();

        Account closedReplacement = HandoffLoops.carry(
                List.of(a),
                List.of(),
                List.of(ClosedLoop.superseded(one, two), ClosedLoop.byId(two, "done", null)),
                NO_REDACTION);
        Account itself =
                HandoffLoops.carry(List.of(a), List.of(), List.of(ClosedLoop.superseded(one, one)), NO_REDACTION);

        assertThat(closedReplacement.openLoops()).containsExactly("One");
        assertThat(closedReplacement.closed().getFirst().reason()).isEqualTo("replacement-closed");
        assertThat(itself.openLoops()).containsExactly("One", "Two");
        assertThat(itself.closed().getFirst().reason()).isEqualTo("replaces-itself");
    }

    @Test
    void anIdInFrontOfALoopKeepsItOrRewordsItInPlace() {
        Handoff a =
                handoff("aaaaaaaa-1", "s1", "2026-12-18T10:00:00Z", "A", List.of("Nathan: pick a port", "Rerun CI"));
        String port = a.loops().get(0).id();
        String rerun = a.loops().get(1).id();

        Account account = HandoffLoops.carry(
                List.of(a), List.of(port + ": Nathan: choose the port", "[" + rerun + "]"), List.of(), NO_REDACTION);

        assertThat(account.openLoops()).containsExactly("Nathan: choose the port", "Rerun CI");
        assertThat(account.entries()).extracting(Entry::id).containsExactly(port, rerun);
        assertThat(account.entries()).extracting(Entry::state).containsExactly(State.REWORDED, State.KEPT);
        assertThat(account.entries().getFirst().origin().since()).isEqualTo(Instant.parse("2026-12-18T10:00:00Z"));
        assertThat(account.carried()).isEmpty();
        assertThat(account.unresolved()).isEmpty();

        Handoff b = stored("bbbbbbbb-2", "s1", "2026-12-19T10:00:00Z", "B", account);
        assertThat(b.loops()).extracting(Loop::id).containsExactly(port, rerun);
        assertThat(b.loops()).extracting(Loop::text).containsExactly("Nathan: choose the port", "Rerun CI");
    }

    @Test
    void anIdAfterALoopRewordsItTooAndAnIdInsideTheTextIsLeftAlone() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Pick a port"));
        String port = a.loops().getFirst().id();

        Account trailing =
                HandoffLoops.carry(List.of(a), List.of("Choose the port (" + port + ")"), List.of(), NO_REDACTION);
        Account inside = HandoffLoops.carry(
                List.of(a), List.of("Blocked on " + port + " being answered"), List.of(), NO_REDACTION);

        assertThat(trailing.openLoops()).containsExactly("Choose the port");
        assertThat(trailing.entries().getFirst().id()).isEqualTo(port);
        assertThat(inside.openLoops()).containsExactly("Blocked on " + port + " being answered", "Pick a port");
    }

    @Test
    void anUnknownIdInFrontOfALoopIsReportedAndNeverStored() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Pick a port"));

        Account account = HandoffLoops.carry(
                List.of(a), List.of("L-0000000000: something else", "L-1111111111"), List.of(), NO_REDACTION);

        assertThat(account.openLoops()).containsExactly("something else", "Pick a port");
        assertThat(account.entries().getFirst().state()).isEqualTo(State.NEW);
        assertThat(account.unresolved())
                .extracting(HandoffLoops.Unresolved::ref)
                .containsExactly("L-0000000000", "L-1111111111");
        assertThat(account.unresolved())
                .extracting(HandoffLoops.Unresolved::reason)
                .containsOnly("unknown-id");
    }

    @Test
    void theSameWordsTwiceBecomeOneLoop() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-18T10:00:00Z", "A", List.of("Rerun CI"));
        Handoff other = handoff("cccccccc-3", "s2", "2026-12-19T10:00:00Z", "C", List.of("rerun ci"));

        Account stated = HandoffLoops.carry(List.of(), List.of("Do it", "do  IT"), List.of(), NO_REDACTION);
        Account merged = HandoffLoops.carry(List.of(other, a), List.of(), List.of(), NO_REDACTION);

        assertThat(stated.openLoops()).containsExactly("Do it");
        assertThat(merged.openLoops()).hasSize(1);
        assertThat(merged.entries().getFirst().id())
                .isEqualTo(a.loops().getFirst().id());
        assertThat(merged.entries().getFirst().supersedes())
                .containsExactly(other.loops().getFirst().id());
    }

    @Test
    void withCarryOffUnstatedLoopsAreSetAsideWithTheirIdsAndEveryLoopIsAccountedFor() {
        Handoff a = handoff(
                "aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Keep", "Reword me", "Done", "Forgotten"));
        List<String> ids = a.loops().stream().map(Loop::id).toList();

        Account account = HandoffLoops.account(
                List.of(a),
                Ledger.none(),
                List.of("keep", ids.get(1) + ": Reworded", "Fresh"),
                List.of(ClosedLoop.byId(ids.get(2), "done", null)),
                NO_REDACTION,
                Rules.ledgerOnly());

        assertThat(account.openLoops()).containsExactly("keep", "Reworded", "Fresh");
        assertThat(account.carried()).isEmpty();
        assertThat(account.setAside()).singleElement().satisfies(aside -> {
            assertThat(aside.id()).isEqualTo(ids.get(3));
            assertThat(aside.loop()).isEqualTo("Forgotten");
            assertThat(aside.from()).isEqualTo("aaaaaaaa-1");
            assertThat(aside.reason()).isEqualTo("not-restated");
        });
        assertThat(dispositions(account)).containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    void aSetAsideLoopComesBackByItsIdOrItsExactWordingAndCanBeClosedById() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Forgotten", "Also forgotten"));
        String forgotten = a.loops().get(0).id();
        String also = a.loops().get(1).id();
        Handoff b = stored("bbbbbbbb-2", "s1", "2026-12-20T11:00:00Z", "B", ledgerOnly(a, List.of("Fresh")));
        Ledger ledger = Ledger.of(List.of(a, b));

        Account byWording = HandoffLoops.account(
                List.of(b), ledger, List.of("forgotten"), List.of(), NO_REDACTION, Rules.ledgerOnly());
        Account byId = HandoffLoops.account(
                List.of(b),
                ledger,
                List.of(forgotten),
                List.of(ClosedLoop.byId(also, "dropped", "moot")),
                NO_REDACTION,
                Rules.ledgerOnly());

        assertThat(ledger.outstanding().keySet()).containsExactlyInAnyOrder(forgotten, also);
        assertThat(byWording.entries().getFirst().id()).isEqualTo(forgotten);
        assertThat(byWording.entries().getFirst().state()).isEqualTo(State.RESTORED);
        assertThat(byWording.entries().getFirst().origin().eventId()).isEqualTo("aaaaaaaa-1");
        assertThat(byId.openLoops()).containsExactly("Forgotten");
        assertThat(byId.closed().getFirst().matched()).isTrue();
        assertThat(byId.closed().getFirst().loop()).isEqualTo("Also forgotten");

        Handoff c = stored("cccccccc-3", "s1", "2026-12-20T12:00:00Z", "C", byId);
        assertThat(Ledger.of(List.of(a, b, c)).outstanding().keySet())
                .containsExactly(b.loops().getFirst().id());
        assertThat(Ledger.of(List.of(a, b, c)).closed()).contains(also);
    }

    @Test
    void anIdFromAnotherSessionResolvesThroughTheWiderLedgerOnlyWhenAskedFor() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "A", List.of("Elsewhere"));
        String elsewhere = a.loops().getFirst().id();
        Handoff b = stored("bbbbbbbb-2", "s1", "2026-12-20T11:00:00Z", "B", ledgerOnly(a, List.of()));
        List<String> asked = new ArrayList<>();
        Ledger wide = Ledger.none().withWider(() -> {
            asked.add("wider");

            return Ledger.of(List.of(a, b));
        });

        Account untouched = HandoffLoops.account(
                List.of(), wide, List.of("elsewhere"), List.of(), NO_REDACTION, Rules.ledgerOnly());
        Account closed = HandoffLoops.account(
                List.of(),
                wide,
                List.of(),
                List.of(ClosedLoop.byId(elsewhere, "done", null)),
                NO_REDACTION,
                Rules.ledgerOnly());

        assertThat(untouched.entries().getFirst().state()).isEqualTo(State.NEW);
        assertThat(closed.closed().getFirst().matched()).isTrue();
        assertThat(asked).containsExactly("wider");
    }

    @Test
    void anIdOpenOnAnotherSessionsHandoffSaysWhoHoldsIt() {
        Handoff theirs = handoff("aaaaaaaa-1", "s1", "2026-12-20T10:00:00Z", "Theirs", List.of("Still theirs"));
        String held = theirs.loops().getFirst().id();
        Ledger wide = Ledger.none().withWider(() -> Ledger.of(List.of(theirs)).holding(List.of(theirs)));

        Account account = HandoffLoops.account(
                List.of(),
                wide,
                List.of(held + ": mine now"),
                List.of(ClosedLoop.byId(held, "done", null)),
                NO_REDACTION,
                Rules.ledgerOnly());

        // Only a handoff that replaces theirs can change a loop theirs still holds.
        assertThat(account.closed().getFirst().matched()).isFalse();
        assertThat(account.closed().getFirst().reason()).isEqualTo("held-by aaaaaaaa");
        assertThat(account.unresolved())
                .extracting(HandoffLoops.Unresolved::where, HandoffLoops.Unresolved::reason)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("openLoops", "held-by aaaaaaaa"),
                        org.assertj.core.groups.Tuple.tuple("closedLoops", "held-by aaaaaaaa"));
        assertThat(account.entries())
                .extracting(Entry::loop, Entry::state)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("mine now", State.NEW));
    }

    @Test
    void theCapKeepsTheMostRecentlyTouchedCarriedLoopsAndSetsTheRestAside() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-17T10:00:00Z", "A", List.of("Oldest", "Old"));
        Handoff b = stored("bbbbbbbb-2", "s1", "2026-12-18T10:00:00Z", "B", carryAll(a, List.of("Newer", "Newest")));
        Rules capped = new Rules(true, 2);

        Account account =
                HandoffLoops.account(List.of(b), Ledger.none(), List.of("Mine"), List.of(), NO_REDACTION, capped);

        assertThat(account.openLoops()).containsExactly("Mine", "Newer", "Newest");
        assertThat(account.setAside()).extracting(HandoffLoops.SetAside::loop).containsExactly("Oldest", "Old");
        assertThat(account.setAside()).extracting(HandoffLoops.SetAside::reason).containsOnly("cap");
        assertThat(dispositions(account))
                .containsExactlyInAnyOrderElementsOf(
                        b.loops().stream().map(Loop::id).toList());
    }

    @Test
    void whatWasCarriedKeepsTheTimeItWasLastStated() {
        Handoff a = handoff("aaaaaaaa-1", "s1", "2026-12-17T10:00:00Z", "A", List.of("Stated once"));
        Handoff b = stored("bbbbbbbb-2", "s1", "2026-12-18T10:00:00Z", "B", carryAll(a, List.of()));
        Handoff c = stored("cccccccc-3", "s1", "2026-12-19T10:00:00Z", "C", carryAll(b, List.of()));

        assertThat(c.loops().getFirst().touched()).isEqualTo(Instant.parse("2026-12-17T10:00:00Z"));
        assertThat(c.loops().getFirst().origin().since()).isEqualTo(Instant.parse("2026-12-17T10:00:00Z"));
    }

    /** Every id a predecessor loop can end up under: on the head, absorbed, closed, or set aside. */
    private static Set<String> dispositions(Account account) {
        Set<String> out = new HashSet<>();
        for (Entry entry : account.entries()) {
            if (entry.id() != null) {
                out.add(entry.id());
            }
            out.addAll(entry.supersedes());
        }
        account.closed().stream().filter(HandoffLoops.Closed::matched).forEach(closed -> out.add(closed.id()));
        account.setAside().forEach(aside -> out.add(aside.id()));

        return out;
    }

    private static Account carryAll(Handoff predecessor, List<String> stated) {
        return HandoffLoops.carry(List.of(predecessor), stated, List.of(), NO_REDACTION);
    }

    private static Account ledgerOnly(Handoff predecessor, List<String> stated) {
        return HandoffLoops.account(
                List.of(predecessor), Ledger.none(), stated, List.of(), NO_REDACTION, Rules.ledgerOnly());
    }

    /** Reads an account back the way a stored handoff is read. */
    private static Handoff stored(String id, String session, String at, String summary, Account account) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("contextSummary", summary);
        metadata.put("repo", "/repo");
        metadata.put("openLoops", account.openLoops());
        HandoffLoops.writeMetadata(metadata, account);

        return Handoff.fromMetadata(id, session, "claude", Instant.parse(at), metadata);
    }

    private static Handoff handoff(String id, String session, String at, String summary, List<String> loops) {
        return Handoff.of(id, session, "claude", "/repo", Instant.parse(at), summary, loops);
    }
}
