package dev.nathan.sbaagentic.recording.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.nathan.sbaagentic.recording.CaptureHandoffRequest;
import dev.nathan.sbaagentic.recording.ClosedLoop;
import dev.nathan.sbaagentic.recording.HandoffCaptureResponse;
import dev.nathan.sbaagentic.recording.HandoffCaptureResponse.SetAsideLoop;
import dev.nathan.sbaagentic.recording.HandoffCaptureResponse.UnresolvedRef;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import dev.nathan.sbaagentic.recording.UnaccountedLoops;
import dev.nathan.sbaagentic.recording.UnaccountedLoops.Counts;
import dev.nathan.sbaagentic.recording.UnaccountedLoops.Item;
import dev.nathan.sbaagentic.recording.internal.application.HandoffCarryForward.Settings;
import dev.nathan.sbaagentic.recording.internal.application.port.HandoffHistory;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

@DisplayName("Account for open loops across a session's handoffs and list the ones nobody closed")
class HandoffCarryForwardTest {

    private static final Instant START = Instant.parse("2026-12-01T12:00:00Z");

    private final InMemoryHandoffStore store = new InMemoryHandoffStore(START);
    private final Logger captureLog = (Logger) LoggerFactory.getLogger(StructuredCaptureService.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Level originalLevel;

    /** A server test that ran earlier in this process may have left the root level at WARN. */
    @BeforeEach
    void captureInfoLogs() {
        originalLevel = captureLog.getLevel();
        captureLog.setLevel(Level.INFO);
        logs.start();
        captureLog.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        captureLog.detachAppender(logs);
        captureLog.setLevel(originalLevel);
    }

    @Test
    void anOpenLoopExpiresAWeekAfterItsSessionGoesQuietAndReturnsWhenTheSessionDoes() {
        HandoffCarryForward loops = loops(Settings.defaults());
        capture(loops, "quiet", List.of("Still wanted"));

        store.at(START.plus(Duration.ofHours(168)));
        assertThat(loops.unaccounted(null, 720, 50).counts()).isEqualTo(new Counts(1, 0, 0));

        store.at(START.plus(Duration.ofHours(169)));
        assertThat(loops.unaccounted(null, 720, 50).items()).isEmpty();
        assertThat(loops.unaccounted(null, 720, 50, "expired").items())
                .singleElement()
                .extracting(Item::loop, Item::state)
                .containsExactly("Still wanted", UnaccountedLoops.EXPIRED);

        store.sessionSeen("quiet", store.instant());
        assertThat(loops.unaccounted(null, 720, 50).counts()).isEqualTo(new Counts(1, 0, 0));
    }

    @Test
    void aSetAsideLoopExpiresByTheHandoffThatSetItAsideAndStillClosesById() {
        HandoffCarryForward loops = loops(Settings.defaults());
        capture(loops, "s", List.of("Dropped", "Kept"));
        store.at(START.plus(Duration.ofHours(1)));
        String dropped =
                capture(loops, "s", List.of("Kept")).setAside().getFirst().id();
        assertThat(loops.unaccounted(null, 720, 50, "all").counts()).isEqualTo(new Counts(1, 1, 0));

        store.at(START.plus(Duration.ofHours(200)));
        store.sessionSeen("s", store.instant());
        assertThat(loops.unaccounted(null, 720, 50, "all").counts()).isEqualTo(new Counts(1, 0, 1));

        HandoffCaptureResponse closing =
                capture(loops, "another", List.of(), ClosedLoop.byId(dropped, ClosedLoop.DROPPED, null));
        assertThat(closing.closed()).containsExactly("Dropped");
        assertThat(loops.unaccounted(null, 720, 50, "all").counts()).isEqualTo(new Counts(1, 0, 0));
    }

    @Test
    void zeroHoursMeansLoopsNeverExpire() {
        HandoffCarryForward loops = loops(Settings.defaults().withLoopExpiryHours(0));
        capture(loops, "quiet", List.of("Old"));

        store.at(START.plus(Duration.ofDays(25)));

        assertThat(loops.unaccounted(null, 720, 50).counts()).isEqualTo(new Counts(1, 0, 0));
    }

    @Test
    void theListingCountsEveryStateWhateverPageWasAskedForAndRefusesAnUnknownState() {
        HandoffCarryForward loops = loops(Settings.defaults());
        capture(loops, "s", List.of("A", "B", "C"));
        store.at(START.plusSeconds(60));
        capture(loops, "s", List.of("A"));

        UnaccountedLoops page = loops.unaccounted(null, 720, 1, "SET_ASIDE");

        assertThat(page.state()).isEqualTo(UnaccountedLoops.SET_ASIDE);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.truncated()).isTrue();
        assertThat(page.items()).hasSize(1);
        assertThat(page.counts()).isEqualTo(new Counts(1, 2, 0));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> loops.unaccounted(null, 720, 1, "stale"))
                .withMessageContaining("state must be one of open, set-aside, expired, all");
    }

    @Test
    void carryingStopsAtTheCapAndTheRestAreSetAside() {
        List<String> many =
                IntStream.rangeClosed(1, 25).mapToObj(i -> "Loop " + i).toList();
        HandoffCarryForward capped = loops(Settings.defaults().withCarryForward(true));
        capture(capped, "s", many);
        store.at(START.plusSeconds(60));

        HandoffCaptureResponse next = capture(capped, "s", List.of("New"));

        assertThat(next.carried()).hasSize(20);
        assertThat(next.openLoops()).hasSize(21);
        assertThat(next.setAside()).hasSize(5).extracting(SetAsideLoop::reason).containsOnly("cap");
    }

    @Test
    void aCapOfZeroCarriesEverything() {
        List<String> many =
                IntStream.rangeClosed(1, 25).mapToObj(i -> "Loop " + i).toList();
        HandoffCarryForward uncapped =
                loops(Settings.defaults().withCarryForward(true).withCarryCap(0));
        capture(uncapped, "s", many);
        store.at(START.plusSeconds(60));

        assertThat(capture(uncapped, "s", List.of()).carried()).hasSize(25);
    }

    @Test
    void withTheLedgerAndCarryingBothOffAHandoffIsStoredExactlyAsGiven() {
        HandoffCarryForward off = loops(Settings.defaults().withLoopLedger(false));
        capture(off, "s", List.of("First"));
        store.at(START.plusSeconds(60));

        HandoffCaptureResponse next = capture(off, "s", List.of("Second"));

        assertThat(next.openLoops()).containsExactly("Second");
        assertThat(next.replaces()).isEmpty();
        assertThat(next.setAside()).isEmpty();
        assertThat(next.hint()).isNull();
    }

    @Test
    void aHandoffIsStoredAsGivenAndSaysSoWhenEarlierHandoffsCannotBeRead() {
        HandoffHistory broken = mock(HandoffHistory.class);
        when(broken.sessionHandoffs(any(), anyInt())).thenThrow(new IllegalStateException("disk trouble"));

        HandoffCaptureResponse stored =
                capture(new HandoffCarryForward(broken, Settings.defaults(), store), "s", List.of("Keep me"));

        assertThat(store.byId(stored.eventId()).openLoops()).containsExactly("Keep me");
        assertThat(stored.openLoopIds()).hasSize(1);
        assertThat(stored.hint()).contains("Earlier handoffs could not be read").doesNotContain("disk trouble");
    }

    @Test
    void aCloseByWordingWorksIsLoggedByIdAndTheReplyPointsAtIds() {
        HandoffCarryForward loops = loops(Settings.defaults());
        String id = capture(loops, "s", List.of("Rerun CI")).openLoopIds().getFirst();
        store.at(START.plusSeconds(60));

        HandoffCaptureResponse next =
                capture(loops, "s", List.of(), new ClosedLoop("rerun  ci", ClosedLoop.DONE, "green"));

        assertThat(next.closed()).containsExactly("rerun  ci");
        assertThat(next.hint()).contains("1 close matched by wording");
        assertThat(logs.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .anySatisfy(line -> assertThat(line).contains("closed loop " + id + " by wording, not by id"))
                .allSatisfy(line -> assertThat(line).doesNotContainIgnoringCase("rerun"));
        assertThat(loops.unaccounted(null, 720, 50, "all").total()).isZero();
    }

    @Test
    void carryingLimitedToOneRepoCopiesEveryLoopThereAndSetsThemAsideElsewhere() {
        Settings coordinatorOnly = new Settings(true, true, 0, 168, null, null, "/example/coordinator");
        HandoffCarryForward loops = loops(coordinatorOnly);
        List<String> many =
                IntStream.rangeClosed(1, 25).mapToObj(i -> "Loop " + i).toList();
        captureIn("/example/coordinator", loops, "coordinator", many);
        captureIn("/example/other", loops, "other", many);

        HandoffCaptureResponse coordinator = captureIn("/example/coordinator", loops, "coordinator", List.of());
        HandoffCaptureResponse other = captureIn("/example/other", loops, "other", List.of());

        assertThat(coordinator.openLoops()).containsExactlyInAnyOrderElementsOf(many);
        assertThat(coordinator.carried()).hasSize(25);
        assertThat(coordinator.setAside()).isEmpty();
        assertThat(other.openLoops()).isEmpty();
        assertThat(other.carried()).isEmpty();
        assertThat(other.setAside()).extracting(SetAsideLoop::loop).containsExactlyInAnyOrderElementsOf(many);
    }

    private HandoffCarryForward loops(Settings settings) {
        return new HandoffCarryForward(store, settings, store);
    }

    @Test
    void aTakeoverIsRefusedAloudWhereLoopsAreNotAccountedFor() {
        HandoffCarryForward off = loops(Settings.defaults().withLoopLedger(false));
        String theirs = capture(off, "theirs", List.of("First")).eventId();
        store.at(START.plusSeconds(60));

        HandoffCaptureResponse reply = captureTakingOver(off, "mine", "Goes on", theirs);

        assertThat(reply.unresolved())
                .extracting(UnresolvedRef::where, UnresolvedRef::reason)
                .containsExactly(tuple("takesOver", "not-accounted"));
        assertThat(reply.hint()).startsWith("NOT TAKEN OVER, as asked");
        assertThat(store.byId(reply.eventId()).replaces()).isEmpty();
    }

    @Test
    void aCheckpointCannotTakeAnotherSessionsHandoffOver() {
        HandoffCarryForward loops = loops(Settings.defaults().withCheckpointPattern("^Mechanical checkpoint"));
        String theirs = capture(loops, "theirs", List.of("First")).eventId();
        store.at(START.plusSeconds(60));

        HandoffCaptureResponse reply = captureTakingOver(loops, "mine", "Mechanical checkpoint", theirs);

        assertThat(reply.unresolved()).extracting(UnresolvedRef::reason).containsExactly("checkpoint");
        assertThat(reply.replaces()).isEmpty();
        assertThat(reply.setAside()).isEmpty();
    }

    @Test
    void aRequestListingTooManyHandoffsIsRejected() {
        List<String> many = IntStream.rangeClosed(0, CaptureHandoffRequest.MAX_TAKES_OVER)
                .mapToObj(number -> "handoff-" + number)
                .toList();

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new CaptureHandoffRequest(
                        "claude", "s", "/example/repo", null, "Summary", List.of(), null, null, null, many))
                .withMessageContaining("takesOver");
    }

    private HandoffCaptureResponse captureTakingOver(
            HandoffCarryForward loops, String session, String summary, String handoff) {
        StructuredCaptureService service = new StructuredCaptureService(
                store, new RedactionService(new IngestionProperties()), scope -> List.of(scope), loops);

        return service.captureHandoff(new CaptureHandoffRequest(
                "claude", session, "/example/repo", null, summary, List.of(), null, null, null, List.of(handoff)));
    }

    private HandoffCaptureResponse capture(
            HandoffCarryForward loops, String session, List<String> open, ClosedLoop... closes) {
        return captureIn("/example/repo", loops, session, open, closes);
    }

    private HandoffCaptureResponse captureIn(
            String repo, HandoffCarryForward loops, String session, List<String> open, ClosedLoop... closes) {
        StructuredCaptureService service = new StructuredCaptureService(
                store, new RedactionService(new IngestionProperties()), scope -> List.of(scope), loops);

        return service.captureHandoff(
                new CaptureHandoffRequest("claude", session, repo, null, "Summary", open, null, null, List.of(closes)));
    }
}
