package dev.nathan.sbaagentic.recording.internal.application;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.recording.internal.application.OpenLoopReplay.Options;
import dev.nathan.sbaagentic.recording.internal.application.OpenLoopReplay.Recorded;
import dev.nathan.sbaagentic.recording.internal.application.OpenLoopReplay.Report;
import dev.nathan.sbaagentic.recording.internal.application.OpenLoopReplay.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Replays handoffs through the real capture service and compares what each set of loop rules leaves
 * open. Without a database it uses an invented history; {@code scripts/replay-open-loops.sh} points it
 * at a recorder database, which it only reads. The table holds counts, never a loop's words.
 */
@DisplayName("Replay handoffs under each set of loop rules")
class OpenLoopReplayTest {

    private static final String FLAGGED = "\\b(needs? (?:a |your )?(?:approval|decision|answer)|waiting on|awaits?)\\b";

    @Test
    void noLoopIsLostAndARewordedLoopIsNotOpenTwice() throws Exception {
        Options options = options();
        String database = System.getProperty("sba.replay.db", "");
        RecordedHandoff.History history = database.isBlank()
                ? RecordedHandoff.synthetic(options.until())
                : RecordedHandoff.read(Path.of(database), options.until());

        Report report = new OpenLoopReplay(history, options).run(OpenLoopReplay.arms(options));
        String table = table(report);
        System.out.println(table);
        String target = System.getProperty("sba.replay.report", "");
        if (!target.isBlank()) {
            Files.writeString(Path.of(target), table);
        }

        List<Result> arms = report.results();
        Result asRecorded = arms.get(0);
        Result before = arms.get(1);
        Result shipped = arms.get(2);
        Result linked = arms.get(4);
        assertThat(asRecorded.unrecorded()).isEqualTo(report.recorded().absent());
        assertThat(before.openTwice()).isEqualTo(report.recorded().reworded()).isPositive();
        assertThat(shipped.openTwice()).isZero();
        assertThat(shipped.openTwiceAtEnd()).isZero();
        assertThat(linked.openTwice()).isZero();
        assertThat(arms.subList(1, arms.size()))
                .allSatisfy(arm -> assertThat(arm.unrecorded()).as(arm.arm()).isZero());
        assertThat(shipped.open()).as("the default adds nothing to a handoff").isEqualTo(asRecorded.open());
        assertThat(arms.subList(3, 5))
                .allSatisfy(arm -> assertThat(arm.mostCarried()).as(arm.arm()).isLessThanOrEqualTo(20));
    }

    @Test
    void similarityAgreesWithTheReferenceImplementation() {
        // Expected values are Python 3 difflib.SequenceMatcher(None, a, b).ratio() on the same text.
        assertThat(WordingSimilarity.ratio("abcd", "bcde")).isEqualTo(0.75);
        assertThat(WordingSimilarity.ratio("Rerun the CI job", "rerun CI once more"))
                .isEqualTo(0.5882352941176471);
        String longText = "the quick brown fox jumps over the lazy dog and then ".repeat(5);
        assertThat(WordingSimilarity.ratio(longText, longText.replace("fox", "cat") + "again"))
                .isEqualTo(0.059813084112149535);
    }

    private static Options options() {
        return new Options(
                Instant.parse(property("until", "2026-01-31T00:00:00Z")),
                Duration.ofHours(Long.parseLong(property("hours", "72"))),
                property("checkpoint-pattern", ""),
                Pattern.compile(property("flag-pattern", FLAGGED), Pattern.CASE_INSENSITIVE),
                Double.parseDouble(property("similarity", "0.6")));
    }

    private static String property(String name, String otherwise) {
        String value = System.getProperty("sba.replay." + name, "");

        return value.isBlank() ? otherwise : value;
    }

    private static String table(Report report) {
        Recorded recorded = report.recorded();
        StringBuilder out = new StringBuilder();
        out.append("Window: %s to %s%n%n"
                .formatted(report.options().from(), report.options().until()));
        out.append("%,d handoffs in %,d sessions; %,d replaced %,d earlier ones.%n"
                .formatted(recorded.handoffs(), recorded.sessions(), recorded.successors(), recorded.replaced()));
        out.append("%,d replaced loop entries: %,d restated, %,d absent (%,d flagged).%n"
                .formatted(recorded.entries(), recorded.restated(), recorded.absent(), recorded.flaggedAbsent()));
        out.append("%,d absent entries resemble a loop on the new handoff (%.2f or more); %,d pair off one to one.%n%n"
                .formatted(recorded.lookalikes(), report.options().similarity(), recorded.reworded()));

        out.append("| Measure |");
        report.results().forEach(arm -> out.append(' ').append(arm.arm()).append(" |"));
        out.append("\n| --- |")
                .append(" ---: |".repeat(report.results().size()))
                .append('\n');
        row(out, report, "Rewordings open twice when captured", Result::openTwice);
        row(out, report, "Rewordings open twice at the end", Result::openTwiceAtEnd);
        row(out, report, "Earlier loops with no recorded outcome", Result::unrecorded);
        row(out, report, "Open loops on current handoffs", Result::open);
        row(out, report, "Flagged open loops", Result::flagged);
        row(out, report, "Most loops on one handoff", Result::largest);
        row(out, report, "Loops carried per successor, median", Result::medianCarried);
        row(out, report, "Loops carried per successor, most", Result::mostCarried);
        row(out, report, "Loops set aside with an id", Result::setAside);
        row(out, report, "Set-aside loops stated again later", Result::restored);
        row(out, report, "Listing, last 30 days: open", arm -> arm.listed().open());
        row(out, report, "Listing, last 30 days: set aside", arm -> arm.listed().setAside());
        row(out, report, "Listing, last 30 days: expired", arm -> arm.listed().expired());

        return out.toString();
    }

    private static void row(StringBuilder out, Report report, String name, Function<Result, Integer> value) {
        out.append("| ").append(name).append(" |");
        report.results().forEach(arm -> out.append(" %,d |".formatted(value.apply(arm))));
        out.append('\n');
    }
}
