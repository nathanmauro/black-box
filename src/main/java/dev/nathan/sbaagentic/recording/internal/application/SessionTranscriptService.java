package dev.nathan.sbaagentic.recording.internal.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.util.RawValue;
import dev.nathan.sbaagentic.query.EventQuery;
import dev.nathan.sbaagentic.query.EventQuery.Field;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.EventFeedItem;
import dev.nathan.sbaagentic.recording.EventFeedResponse;
import dev.nathan.sbaagentic.recording.EventProject;
import dev.nathan.sbaagentic.recording.EventTypes;
import dev.nathan.sbaagentic.recording.ProjectScopeResolver;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import dev.nathan.sbaagentic.recording.SessionTranscriptOperations;
import dev.nathan.sbaagentic.recording.SessionTranscriptResponse;
import dev.nathan.sbaagentic.recording.internal.application.port.TranscriptMessageSource;
import dev.nathan.sbaagentic.recording.internal.application.port.TranscriptRead;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SessionTranscriptService implements SessionTranscriptOperations {

    private static final Comparator<AgentEvent> NEWEST_FIRST = Comparator.comparing(AgentEvent::observedAt)
            .thenComparing(AgentEvent::id)
            .reversed();

    private final RecordingCatalog repository;
    private final ProjectScopeResolver projects;
    private final TranscriptMessageSource messageSource;
    private final Clock clock;
    private final ObjectReader outputReader;
    private final ObjectMapper objectMapper;

    public SessionTranscriptService(
            RecordingCatalog repository,
            TranscriptMessageSource messageSource,
            Clock clock,
            ObjectMapper objectMapper) {
        this(repository, messageSource, clock, objectMapper, List::of);
    }

    @Autowired
    public SessionTranscriptService(
            RecordingCatalog repository,
            TranscriptMessageSource messageSource,
            Clock clock,
            ObjectMapper objectMapper,
            ProjectScopeResolver projects) {
        this.projects = projects;
        this.repository = repository;
        this.messageSource = messageSource;
        this.clock = clock;
        this.objectMapper = objectMapper;
        this.outputReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Override
    public SessionTranscriptResponse transcript(
            String sessionId, String query, String before, int limit, boolean humanOnly) {
        AgentSession session = repository
                .findSessionById(sessionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Session not found"));
        int safeLimit = Math.max(1, Math.min(limit, 250));
        EventQuery parsedQuery = EventQuery.parse(query);
        TranscriptRead transcript = messageSource.read(session, repository.transcriptPathsForSession(sessionId));
        if (!matchesProject(session, parsedQuery)) {
            return new SessionTranscriptResponse(
                    sessionId,
                    transcript.available(),
                    transcript.complete(),
                    transcript.reason(),
                    safeLimit,
                    0,
                    List.of(),
                    null);
        }
        EventFeedResponse recorded = repository.feedForSession(sessionId, query, before, safeLimit, humanOnly);
        RecordedConversationIndex recordedConversation = new RecordedConversationIndex(
                humanOnly || transcript.messages().isEmpty()
                        ? List.of()
                        : repository.conversationEventsForSession(sessionId));
        Cursor cursor = parseCursor(before);

        List<AgentEvent> combined = new ArrayList<>();
        for (EventFeedItem item : recorded.items()) {
            combined.add(toEvent(item));
        }
        // Transcript-file messages carry no human classification, so a human-only view omits them.
        for (AgentEvent message : humanOnly ? List.<AgentEvent>of() : transcript.messages()) {
            if (isBefore(message, cursor) && matches(message, parsedQuery) && !recordedConversation.contains(message)) {
                combined.add(message);
            }
        }
        combined.sort(NEWEST_FIRST);

        boolean hasMore = combined.size() > safeLimit || recorded.nextBefore() != null;
        List<AgentEvent> page =
                combined.size() > safeLimit ? List.copyOf(combined.subList(0, safeLimit)) : List.copyOf(combined);
        String nextBefore = hasMore && !page.isEmpty() ? cursorFor(page.get(page.size() - 1)) : null;

        return new SessionTranscriptResponse(
                sessionId,
                transcript.available(),
                transcript.complete(),
                transcript.reason(),
                safeLimit,
                page.size(),
                page,
                nextBefore);
    }

    // File messages have no event project. Admit both sources together by the session folder.
    private boolean matchesProject(AgentSession session, EventQuery query) {
        String cwd = lower(session.cwd());
        if (!includedBySubstring(cwd, query.values(Field.PROJECT))
                || excludedBySubstring(cwd, query.excluded(Field.PROJECT))) {
            return false;
        }
        String key = EventProject.canonicalize(session.cwd());
        var exact = query.values(Field.PROJECT_EXACT);
        if (!exact.isEmpty() && exact.stream().map(EventProject::canonicalize).noneMatch(key::equals)) {
            return false;
        }
        if (query.excluded(Field.PROJECT_EXACT).stream()
                .map(EventProject::canonicalize)
                .anyMatch(key::equals)) {
            return false;
        }
        if (query.projectGroups().isEmpty()) {
            return true;
        }
        var snapshot = projects.snapshot();

        return query.projectGroups().stream()
                .anyMatch(group -> snapshot.scopesFor(group).contains(key));
    }

    private boolean matches(AgentEvent event, EventQuery query) {
        String source = lower(event.source());
        String kind = lower(event.eventType());
        if (!included(source, query.values(Field.SOURCE))) return false;

        if (excluded(source, query.excluded(Field.SOURCE))) return false;

        if (!matchesTranscriptKind(event, query.values(Field.KIND))) return false;

        if (excluded(kind, query.excluded(Field.KIND))) return false;

        if (!query.values(Field.TOOL).isEmpty()) return false;

        String haystack = lower(event.text());
        if (query.freeTerms().stream().map(SessionTranscriptService::lower).anyMatch(term -> !haystack.contains(term)))
            return false;
        if (query.sinceSpec().isPresent()
                && event.observedAt().isBefore(query.sinceSpec().orElseThrow().resolve(clock))) return false;
        if (query.untilSpec().isPresent()) {
            Instant until = query.untilSpec().orElseThrow().resolve(clock);
            if (query.untilSpec().orElseThrow().exclusiveEnd()
                    ? !event.observedAt().isBefore(until)
                    : event.observedAt().isAfter(until)) return false;
        }

        return true;
    }

    private static boolean matchesTranscriptKind(AgentEvent event, List<String> includedKinds) {
        if (includedKinds.isEmpty()) return true;

        String roleAlias = "user".equals(event.role()) ? "userpromptsubmit" : "assistantmessage";
        String kind = lower(event.eventType());

        return includedKinds.stream()
                .map(SessionTranscriptService::lower)
                .anyMatch(candidate -> candidate.equals(kind) || candidate.equals(roleAlias));
    }

    private static boolean included(String value, List<String> included) {
        return included.isEmpty()
                || included.stream().map(SessionTranscriptService::lower).anyMatch(value::equals);
    }

    private static boolean excluded(String value, List<String> excluded) {
        return excluded.stream().map(SessionTranscriptService::lower).anyMatch(value::equals);
    }

    private static boolean includedBySubstring(String value, List<String> included) {
        return included.isEmpty()
                || included.stream().map(SessionTranscriptService::lower).anyMatch(value::contains);
    }

    private static boolean excludedBySubstring(String value, List<String> excluded) {
        return excluded.stream().map(SessionTranscriptService::lower).anyMatch(value::contains);
    }

    private AgentEvent toEvent(EventFeedItem item) {
        Map<String, Object> metadata = item.metadata() == null ? Map.of() : item.metadata();
        Object rawHook = metadata.get("rawHook");
        String output = item.toolOutputJson();
        if (metadata.containsKey("rawHook")) {
            metadata = new LinkedHashMap<>(metadata);
            metadata.remove("rawHook");
            if (rawHook instanceof Map<?, ?> raw && EventTypes.isToolCompletion(item.eventType())) {
                for (String key : List.of("duration_ms", "prompt_id", "tool_use_id")) {
                    if (raw.containsKey(key)) {
                        metadata.putIfAbsent(key, raw.get(key));
                    }
                }
                if ("antigravity".equals(item.source())) {
                    output = legacyAntigravityOutput(raw, output);
                }
            }
        }
        String text = duplicatesCanonicalToolOutput(item) ? null : item.text();

        return new AgentEvent(
                item.id(),
                item.sessionId(),
                item.source(),
                item.clientSessionId(),
                item.turnId(),
                item.eventType(),
                item.role(),
                text,
                item.toolName(),
                item.toolInputJson(),
                output,
                metadata,
                item.observedAt(),
                item.humanText());
    }

    private String legacyAntigravityOutput(Map<?, ?> raw, String output) {
        if (!raw.containsKey("result") && !raw.containsKey("error")) {
            return output;
        }
        var fields = objectMapper.createObjectNode();
        for (String key : List.of("result", "error")) {
            if (raw.containsKey(key)) {
                fields.putPOJO(key, raw.get(key));
            }
        }
        // Older wrappers sometimes also supplied a normalized error. Keep both sources when present.
        if (output != null) {
            try {
                JsonNode parsed = outputReader.readTree(output);
                if (parsed != null && !parsed.isMissingNode()) {
                    // Reuse validated JSON so wrapping an older result never rounds its numbers.
                    fields.putRawValue("toolOutput", new RawValue(output));
                } else {
                    fields.put("toolOutput", output);
                }
            } catch (JsonProcessingException ex) {
                fields.put("toolOutput", output);
            }
        }

        return fields.toString();
    }

    private boolean duplicatesCanonicalToolOutput(EventFeedItem item) {
        if (item.text() == null || item.text().isBlank() || item.toolOutputJson() == null) {
            return false;
        }
        try {
            JsonNode output = outputReader.readTree(item.toolOutputJson());

            return output != null
                    && output.isTextual()
                    && output.textValue().trim().equals(item.text().trim());
        } catch (JsonProcessingException ex) {
            // Preserve text when the canonical payload cannot establish an exact string duplicate.
            return false;
        }
    }

    private static boolean isBefore(AgentEvent event, Cursor cursor) {
        if (cursor == null) return true;

        int time = event.observedAt().compareTo(cursor.observedAt());

        return time < 0 || (time == 0 && event.id().compareTo(cursor.id()) < 0);
    }

    private static Cursor parseCursor(String value) {
        if (value == null || value.isBlank()) return null;

        String[] parts = value.split("\\|", 2);
        if (parts.length != 2 || parts[1].isBlank()) {
            throw new IllegalArgumentException("Invalid before cursor. Expected '<observedAt>|<id>'.");
        }
        try {
            return new Cursor(Instant.parse(parts[0]), parts[1]);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Invalid before cursor. Expected '<observedAt>|<id>'.", ex);
        }
    }

    private static String cursorFor(AgentEvent event) {
        return event.observedAt() + "|" + event.id();
    }

    private static String lower(String value) {
        return String.valueOf(value == null ? "" : value).toLowerCase(Locale.ROOT);
    }

    private record Cursor(Instant observedAt, String id) {}
}
