package dev.nathan.sbaagentic.recording.internal.application;

import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorded;
import dev.nathan.sbaagentic.recording.EventRecorder;
import dev.nathan.sbaagentic.recording.EventTypes;
import dev.nathan.sbaagentic.recording.HumanTurns;
import dev.nathan.sbaagentic.recording.IdempotentEventIngestRequest;
import dev.nathan.sbaagentic.recording.IdempotentIngestResponse;
import dev.nathan.sbaagentic.recording.IngestResponse;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import dev.nathan.sbaagentic.recording.SessionStopped;
import dev.nathan.sbaagentic.recording.TitleRank;
import dev.nathan.sbaagentic.recording.Titles;
import dev.nathan.sbaagentic.recording.internal.application.port.RecordingStore;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

@Service
public class EventIngestService implements EventRecorder {

    private static final Logger log = LoggerFactory.getLogger(EventIngestService.class);

    private static final Set<String> FINAL_EVENT_TYPES = Set.of("sessionend", "stop", "subagentstop");

    private final RecordingStore repository;
    private final IngestionProperties properties;
    private final RedactionService redactionService;
    private final ApplicationEventPublisher eventPublisher;

    public EventIngestService(
            RecordingStore repository,
            IngestionProperties properties,
            RedactionService redactionService,
            ApplicationEventPublisher eventPublisher) {
        this.repository = repository;
        this.properties = properties;
        this.redactionService = redactionService;
        this.eventPublisher = eventPublisher;
    }

    @Override
    public IngestResponse ingest(EventIngestRequest request) {
        EventIngestRequest normalized = normalize(request);
        Instant observedAt = normalized.observedAt() == null ? Instant.now() : normalized.observedAt();
        TitleCandidate title = titleFor(normalized);

        // The selected relational store is canonical: persist first, then fan out to optional indexes.
        // Indexing runs outside the transaction so an external search backend can never hold the
        // database connection open or fail the canonical write.
        RecordingStore.Persisted persisted =
                repository.persistEvent(normalized, observedAt, title.value(), title.rank());
        EventRecorded recorded = new EventRecorded(persisted.session(), persisted.event());
        publishOptional(recorded, recorded.event().id());
        if (isFinalEvent(recorded.event().eventType())) {
            publishOptional(
                    new SessionStopped(recorded.session(), recorded.event()),
                    recorded.event().id());
        }

        return new IngestResponse(
                recorded.event().id(),
                recorded.event().sessionId(),
                recorded.event().source(),
                recorded.event().clientSessionId(),
                recorded.event().eventType(),
                recorded.indexed());
    }

    @Override
    public IngestResponse ingestDecisionReplacement(
            EventIngestRequest request, String supersedes, java.util.List<String> projectScopes) {
        EventIngestRequest normalized = normalize(request);
        if (!"Decision".equals(normalized.eventType())
                || supersedes == null
                || supersedes.isBlank()
                || projectScopes == null
                || projectScopes.isEmpty()
                || !(normalized.metadata().get("rationale") instanceof String rationale)
                || rationale.isBlank()) {
            throw new IllegalArgumentException("Decision replacement requires a target, project and rationale.");
        }
        Instant observedAt = normalized.observedAt() == null ? Instant.now() : normalized.observedAt();
        TitleCandidate title = titleFor(normalized);
        RecordingStore.Persisted persisted = repository.persistDecisionReplacement(
                normalized, observedAt, title.value(), title.rank(), supersedes, projectScopes);
        EventRecorded recorded = new EventRecorded(persisted.session(), persisted.event());
        publishOptional(recorded, recorded.event().id());

        return new IngestResponse(
                recorded.event().id(),
                recorded.event().sessionId(),
                recorded.event().source(),
                recorded.event().clientSessionId(),
                recorded.event().eventType(),
                recorded.indexed());
    }

    @Override
    public IdempotentIngestResponse ingestIdempotent(IdempotentEventIngestRequest request) {
        CaptureIdentity identity = CaptureIdentity.from(request);
        redactionService.requireSafeCaptureIdentifiers(request.captureId(), identity.captureId());
        EventIngestRequest normalized = normalize(request.event());
        Instant observedAt = normalized.observedAt() == null ? Instant.now() : normalized.observedAt();
        TitleCandidate title = titleFor(normalized);
        RecordingStore.IdempotentPersisted result = repository.persistIdempotentEvent(
                identity.captureId(), identity.requestHash(), normalized, observedAt, title.value(), title.rank());
        var persisted = result.persisted();
        if (!result.replayed()) {
            // The receipt commits with the event. A replay must never restart optional work, even
            // if an earlier delivery failed between canonical persistence and publication.
            publishOptional(
                    new EventRecorded(persisted.session(), persisted.event()),
                    persisted.event().id());
            if (isFinalEvent(persisted.event().eventType())) {
                publishOptional(
                        new SessionStopped(persisted.session(), persisted.event()),
                        persisted.event().id());
            }
        }

        return new IdempotentIngestResponse(
                identity.captureId(), persisted.event().id(), persisted.event().sessionId(), result.replayed());
    }

    private void publishOptional(Object event, String eventId) {
        try {
            eventPublisher.publishEvent(event);
        } catch (RuntimeException ex) {
            log.warn(
                    "Canonical capture {} persisted, but optional {} publication failed",
                    eventId,
                    event.getClass().getSimpleName(),
                    ex);
        }
    }

    private static boolean isFinalEvent(String eventType) {

        return FINAL_EVENT_TYPES.contains(EventTypes.normalize(eventType));
    }

    private EventIngestRequest normalize(EventIngestRequest request) {
        String source = request.source().trim().toLowerCase(Locale.ROOT);
        redactionService.requireSafeCaptureIdentifiers(
                request.source(),
                source,
                request.clientSessionId(),
                request.turnId(),
                request.eventType(),
                request.role(),
                request.cwd(),
                request.toolName());
        String text = truncate(blankToNull(redactionService.redact(request.text())));
        String eventType = request.eventType().trim();
        String role = normalizeRole(request.role(), eventType, text);
        Map<String, Object> metadata = redactMetadata(request.metadata());

        return new EventIngestRequest(
                source,
                request.clientSessionId().trim(),
                blankToNull(request.turnId()),
                eventType,
                role,
                text,
                blankToNull(request.cwd()),
                blankToNull(request.toolName()),
                redactionService.redactDeep(request.toolInput()),
                redactionService.redactDeep(request.toolOutput()),
                metadata,
                request.observedAt());
    }

    private String normalizeRole(String role, String eventType, String text) {
        String normalizedRole = blankToNull(role);
        if (normalizedRole == null || !normalizedRole.equalsIgnoreCase("agent")) {

            return normalizedRole;
        }

        return switch (normalizeEventType(eventType)) {
            case "userpromptsubmit", "beforesubmitprompt" -> "user";
            case "stop", "assistantmessage" -> text == null ? normalizedRole : "assistant";
            case "pretooluse", "posttooluse", "posttoolusefailure" -> "tool";
            default -> normalizedRole;
        };
    }

    private String normalizeEventType(String eventType) {

        return EventTypes.normalize(eventType);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> redactMetadata(Map<String, Object> metadata) {
        if (metadata == null) {

            return Map.of();
        }

        return (Map<String, Object>) redactionService.redactDeep(metadata);
    }

    private TitleCandidate titleFor(EventIngestRequest request) {
        // A human turn leads the session: it outranks fallback, tool, text, and explicit titles.
        var humanText = HumanTurns.extract(request.eventType(), request.text());
        if (humanText.isPresent()) {

            return new TitleCandidate(Titles.sanitize(Titles.firstLine(humanText.get())), TitleRank.HUMAN);
        }
        Object title = request.metadata().get("title");
        if (title instanceof String value && !value.isBlank()) {

            return new TitleCandidate(Titles.sanitize(value), TitleRank.EXPLICIT);
        }
        // Harness boilerplate (<system-reminder>, task notifications, ...) must not become a title;
        // a blank remainder falls through to the tool/fallback rules.
        String cleaned = request.text() == null ? null : HumanTurns.stripBoilerplate(request.text());
        if (cleaned != null && !cleaned.isBlank()) {

            return new TitleCandidate(Titles.sanitize(Titles.firstLine(cleaned)), TitleRank.TEXT);
        }
        if (request.toolName() != null && !request.toolName().isBlank()) {

            return new TitleCandidate(
                    Titles.sanitize(request.toolName() + " via " + request.eventType()), TitleRank.TOOL);
        }
        Object agentType = request.metadata().get("agentType");
        if (agentType instanceof String type && !type.isBlank()) {

            return new TitleCandidate(Titles.sanitize(type), TitleRank.FALLBACK);
        }

        return new TitleCandidate(Titles.sanitize(request.source() + " " + request.eventType()), TitleRank.FALLBACK);
    }

    private String truncate(String value) {
        if (value == null) {

            return null;
        }
        int max = properties.getMaxTextLength();
        if (value.length() <= max) {

            return value;
        }

        int keep = max;
        if (keep > 0
                && Character.isHighSurrogate(value.charAt(keep - 1))
                && Character.isLowSurrogate(value.charAt(keep))) {
            keep--;
        }

        return value.substring(0, keep) + "\n[truncated]";
    }

    private record TitleCandidate(String value, int rank) {}

    private static String blankToNull(String value) {

        return value == null || value.isBlank() ? null : value;
    }
}
