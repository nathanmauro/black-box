package dev.nathan.sbaagentic.summary.internal.application;

import dev.nathan.sbaagentic.project.ProjectMeldSummarizer;
import dev.nathan.sbaagentic.recording.Titles;
import dev.nathan.sbaagentic.summary.SummaryProperties;
import dev.nathan.sbaagentic.summary.internal.application.port.ExternalSummaryModel;
import dev.nathan.sbaagentic.summary.internal.application.port.LocalSummaryModel;
import java.time.Clock;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class SummaryBackend implements ProjectMeldSummarizer {

    private final SummaryProperties properties;
    private final LocalSummaryModel localAiClient;
    private final ExternalSummaryModel externalSummaryClient;

    private final Clock clock;
    private volatile Instant retryAfter = Instant.MIN;

    public SummaryBackend(
            SummaryProperties properties, LocalSummaryModel localAiClient, ExternalSummaryModel externalSummaryClient) {
        this(properties, localAiClient, externalSummaryClient, Clock.systemUTC());
    }

    @Autowired
    SummaryBackend(SummaryProperties properties, LocalSummaryModel localAiClient,
            ExternalSummaryModel externalSummaryClient, Clock clock) {
        this.clock = clock;
        this.properties = properties;
        this.localAiClient = localAiClient;
        this.externalSummaryClient = externalSummaryClient;
    }

    boolean coolingDown() {
        return "local".equals(properties.getBackend()) && clock.instant().isBefore(retryAfter);
    }

    boolean enabled() {
        return !"none".equals(properties.getBackend())
                && (!"local".equals(properties.getBackend()) || localAiClient.enabled());
    }

    @Override
    public String summarize(String transcript) {
        if (!enabled()) {
            throw new IllegalStateException("Model summaries are disabled");
        }
        if ("external".equals(properties.getBackend())) {

            return externalSummaryClient
                    .summarize(transcript)
                    .orElseThrow(
                            () -> new IllegalStateException("External summary command failed or produced no summary"));
        }

        if (coolingDown()) {
            throw new IllegalStateException("Local summaries are paused after a failed request");
        }
        try {
            return localAiClient.summarize(transcript);
        } catch (IllegalStateException failure) {
            // Stop can arrive on every turn in every session. Give the shared model time to recover.
            retryAfter = clock.instant().plusSeconds(30);
            throw failure;
        }
    }

    public String title(String sourceText) {
        if (!"local".equals(properties.getBackend())) {

            return titleFromSummary(sourceText);
        }

        return localAiClient.title(sourceText);
    }

    static String titleFromSummary(String sourceText) {
        if (sourceText == null || sourceText.isBlank()) {

            return Titles.sanitize(null);
        }
        for (String line : sourceText.split("\\R")) {
            String candidate = cleanTitleCandidate(line);
            if (candidate.isBlank() || isGenericHeading(candidate)) {
                continue;
            }

            return Titles.sanitize(candidate);
        }

        return Titles.sanitize(Titles.firstLine(sourceText));
    }

    private static String cleanTitleCandidate(String line) {
        String candidate = line == null ? "" : line.strip();
        candidate = candidate.replaceFirst("^#{1,6}\\s+", "");
        candidate = candidate.replaceFirst("^[-*]\\s+", "");
        candidate = candidate.replaceAll("^\\*\\*(.+)\\*\\*$", "$1");
        candidate = candidate.replaceFirst("(?i)^(title|summary|recap)\\s*[:\\-]\\s*", "");

        return candidate.strip();
    }

    private static boolean isGenericHeading(String candidate) {
        String normalized = candidate.toLowerCase().replaceAll("[^a-z0-9 ]", "").strip();

        return normalized.isBlank()
                || normalized.equals("summary")
                || normalized.equals("session summary")
                || normalized.equals("recap")
                || normalized.equals("session recap");
    }
}
