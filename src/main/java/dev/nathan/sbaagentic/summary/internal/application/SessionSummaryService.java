package dev.nathan.sbaagentic.summary.internal.application;

import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.ExportRedactor;
import dev.nathan.sbaagentic.recording.IngestionRedactor;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import dev.nathan.sbaagentic.recording.SessionSummaryRecorded;
import dev.nathan.sbaagentic.recording.SummarySource;
import dev.nathan.sbaagentic.recording.TitleRank;
import dev.nathan.sbaagentic.summary.SummaryBackfillResult;
import dev.nathan.sbaagentic.summary.SummaryOperations;
import dev.nathan.sbaagentic.summary.internal.domain.HandoffSummary;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SessionSummaryService implements SummaryOperations {

    private static final Logger log = LoggerFactory.getLogger(SessionSummaryService.class);
    private static final int MAX_BACKFILL_LIMIT = 25;

    private final RecordingCatalog repository;
    private final SummaryBackend summaryBackend;
    private final ApplicationEventPublisher eventPublisher;
    private final ExportRedactor exportRedactor;
    private final IngestionRedactor ingestionRedactor;

    public SessionSummaryService(
            RecordingCatalog repository,
            SummaryBackend summaryBackend,
            ApplicationEventPublisher eventPublisher,
            ExportRedactor exportRedactor,
            IngestionRedactor ingestionRedactor) {
        this.repository = repository;
        this.summaryBackend = summaryBackend;
        this.eventPublisher = eventPublisher;
        this.exportRedactor = exportRedactor;
        this.ingestionRedactor = ingestionRedactor;
    }

    public AgentSession summarize(String sessionId) {
        AgentSession session = repository
                .findSessionById(sessionId)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Session not found"));
        if (!summaryBackend.enabled()) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Model summaries are disabled");
        }
        List<AgentEvent> events = new ArrayList<>(repository.eventsForSession(sessionId, summaryEventLimit(session)));
        Collections.reverse(events);

        // The backend may be an external command or a remote model, and stored text can predate a
        // redaction rule. The built-in credential rules run on each piece, so a long transcript is not
        // clipped to one scan budget, and text without a recognized credential is sent as stored.
        StringBuilder transcript = new StringBuilder();
        transcript.append("Session: ").append(outbound(session.title())).append('\n');
        transcript.append("Source: ").append(outbound(session.source())).append('\n');
        if (session.cwd() != null) {
            transcript.append("CWD: ").append(outbound(session.cwd())).append('\n');
        }
        transcript.append('\n');
        for (AgentEvent event : events) {
            transcript.append('[').append(outbound(event.eventType())).append("] ");
            if (event.toolName() != null) {
                transcript.append(outbound(event.toolName())).append(": ");
            }
            if (event.text() != null) {
                transcript.append(outbound(event.text()));
            } else if (event.toolInputJson() != null) {
                // Stored JSON whose strings ingestion redacted one by one: redacted the same way, and
                // read up to the scan budget, as any stored text is.
                transcript.append(exportRedactor.redactJsonForSummary(event.toolInputJson()));
            }
            transcript.append("\n\n");
        }

        // Call the configured summary backend outside any transaction, then commit the summary and
        // derived title — which outranks every ingest-time title — in one atomic write. A model can
        // echo a credential, so its answer is redacted like any other accepted text before storage.
        String summary;
        try {
            summary = ingestionRedactor.redact(summaryBackend.summarize(transcript.toString()));
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Summary backend failed or produced no summary", ex);
        }
        String title = ingestionRedactor.redact(summaryBackend.title(outbound(summary)));
        repository.saveSummaryAndTitle(sessionId, summary, SummarySource.MODEL, title, TitleRank.AI);
        AgentSession updated = repository.findSessionById(sessionId).orElse(session);
        eventPublisher.publishEvent(new SessionSummaryRecorded(updated));

        return updated;
    }

    @Override
    public AgentSession summarizeFinished(String sessionId) {
        return summarizeFinished(sessionId, false);
    }

    private AgentSession summarizeFinished(String sessionId, boolean backfill) {
        AgentSession session = repository
                .findSessionById(sessionId)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Session not found"));
        List<AgentEvent> recent = repository.eventsForSession(sessionId, HandoffSummary.EVENT_WINDOW);

        var handoff = HandoffSummary.from(recent, session.firstHumanTurn());
        if (handoff.isPresent()) {
            return recordHandoffSummary(session, handoff.get());
        }
        if (!summaryBackend.enabled()) {
            return session;
        }
        if (summaryBackend.coolingDown()) {
            if (backfill) {
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Local summaries temporarily paused");
            }
            return session;
        }

        return summarize(sessionId);
    }

    private AgentSession recordHandoffSummary(AgentSession session, HandoffSummary handoff) {
        String summary = ingestionRedactor.redact(handoff.text());
        // Codex fires Stop every turn: nothing new to record, or to embed, until a new handoff lands.
        if (summary.equals(session.summary())) {

            return session;
        }
        String title = ingestionRedactor.redact(SummaryBackend.titleFromSummary(handoff.context()));
        repository.saveSummaryAndTitle(session.id(), summary, SummarySource.HANDOFF, title, TitleRank.AI);
        log.info("Summarized sessionId={} from its handoff, with no model call", session.id());
        AgentSession updated = repository.findSessionById(session.id()).orElse(session);
        eventPublisher.publishEvent(new SessionSummaryRecorded(updated));

        return updated;
    }

    public AgentSession summarize(String source, String clientSessionId) {
        AgentSession session = repository
                .findSession(source, clientSessionId)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Session not found"));

        return summarize(session.id());
    }

    public SummaryBackfillResult summarizeMissing(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, MAX_BACKFILL_LIMIT));
        List<AgentSession> missing = repository.recentSessionsMissingSummary(safeLimit);
        List<AgentSession> summarized = new ArrayList<>();
        int failed = 0;
        for (AgentSession session : missing) {
            try {
                AgentSession updated = summarizeFinished(session.id(), true);
                if (updated.summary() != null && !updated.summary().isBlank()) {
                    summarized.add(updated);
                }
            } catch (ResponseStatusException failure) {
                failed++;
            }
        }

        return new SummaryBackfillResult(safeLimit, summarized.size(), summarized, failed);
    }

    private String outbound(String text) {

        return exportRedactor.redactForSummary(text);
    }

    private static int summaryEventLimit(AgentSession session) {
        long count = session.eventCount();
        if (count <= 0) {

            return 200;
        }

        return (int) Math.max(200, Math.min(count, 2_000));
    }
}
