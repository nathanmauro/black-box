package dev.nathan.sbaagentic.platform.internal.adapter.in.sse;

import dev.nathan.sbaagentic.lineage.SessionLineageOperations;
import dev.nathan.sbaagentic.lineage.SessionLink;
import dev.nathan.sbaagentic.platform.internal.application.StreamEventSnapshot;
import dev.nathan.sbaagentic.platform.internal.application.port.StreamReplay;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.EventProject;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class StreamPayloadFactory {

    private static final int PREVIEW_LENGTH = 240;

    private final RecordingCatalog recording;
    private final SessionLineageOperations lineage;

    public StreamPayloadFactory(RecordingCatalog recording, SessionLineageOperations lineage) {
        this.recording = recording;
        this.lineage = lineage;
    }

    public StreamEvents.EventAppended eventAppended(AgentSession session, AgentEvent event) {
        Object repo = event.metadata() == null ? null : event.metadata().get("repo");
        EventProject project = EventProject.of(repo, session.cwd(), null);

        return new StreamEvents.EventAppended(
                event.sessionId(),
                event.source(),
                event.eventType(),
                event.toolName(),
                session.title(),
                event.observedAt() == null ? null : event.observedAt().toString(),
                event.id(),
                project.recorded(),
                event.role(),
                preview(event.text()),
                parentSessionIdFromSpawnedBy(session.source(), session.spawnedBy()));
    }

    List<EventBroadcaster.Frame> replayFrames(List<StreamReplay.Entry> entries) {
        // A replay page can contain thousands of events from the same session. Resolve its
        // lineage once, including absent parents, and read it afresh on the next page.
        Map<String, Optional<String>> parents = new HashMap<>();
        List<EventBroadcaster.Frame> frames = new ArrayList<>(entries.size());
        for (var entry : entries) {
            var event = entry.event();
            StreamEvents.EventAppended payload = null;
            if (event != null) {
                var parent = parents.computeIfAbsent(
                        event.sessionId(),
                        id -> Optional.ofNullable(parentSessionId(id, event.source(), event.spawnedBy())));
                payload = eventAppended(event, parent.orElse(null));
            }
            frames.add(new EventBroadcaster.Frame(entry.cursor(), payload));
        }

        return frames;
    }

    private StreamEvents.EventAppended eventAppended(StreamEventSnapshot snapshot, String parent) {
        return new StreamEvents.EventAppended(
                snapshot.sessionId(),
                snapshot.source(),
                snapshot.eventType(),
                snapshot.toolName(),
                snapshot.title(),
                snapshot.observedAt() == null ? null : snapshot.observedAt().toString(),
                snapshot.id(),
                snapshot.cwd(),
                snapshot.role(),
                preview(snapshot.text()),
                parent);
    }

    public StreamEvents.SessionUpdated sessionUpdated(AgentSession session) {
        List<SessionLink> links = safeLinksWhereChild(session.id());
        String parent = parentSessionIdFromSpawnedBy(session.source(), session.spawnedBy());
        if (parent == null) {
            parent = firstParent(links);
        }

        return new StreamEvents.SessionUpdated(
                session.id(),
                session.source(),
                session.title(),
                session.cwd(),
                session.eventCount(),
                session.lastSeenAt() == null ? null : session.lastSeenAt().toString(),
                parent,
                linkTypes(links));
    }

    private String parentSessionId(String sessionId, String source, String spawnedBy) {
        String parentFromSpawnedBy = parentSessionIdFromSpawnedBy(source, spawnedBy);
        if (parentFromSpawnedBy != null) {
            return parentFromSpawnedBy;
        }

        return firstParent(safeLinksWhereChild(sessionId));
    }

    private static String firstParent(List<SessionLink> links) {
        return links.stream().findFirst().map(SessionLink::parentSessionId).orElse(null);
    }

    private String parentSessionIdFromSpawnedBy(String source, String spawnedBy) {
        if (spawnedBy != null && !spawnedBy.isBlank()) {
            Optional<AgentSession> parent = recording.findSession(source, spawnedBy);
            if (parent.isPresent()) {
                return parent.get().id();
            }
        }

        return null;
    }

    private static List<String> linkTypes(List<SessionLink> links) {
        Set<String> types = new LinkedHashSet<>();
        for (SessionLink link : links) {
            types.add(link.linkType().value());
        }

        return List.copyOf(types);
    }

    private List<SessionLink> safeLinksWhereChild(String sessionId) {
        try {
            return lineage.linksWhereChild(sessionId);
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    static String preview(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }

        int cursor = 0;
        while (cursor < text.length() && text.charAt(cursor) <= ' ') {
            cursor++;
        }
        var result = new StringBuilder(Math.min(PREVIEW_LENGTH, text.length() - cursor));
        int lastContent = 0;
        boolean space = false;
        while (cursor < text.length() && result.length() < PREVIEW_LENGTH) {
            char c = text.charAt(cursor++);
            // The wire format uses Java regex ASCII whitespace; trim() additionally removes
            // other ASCII controls at the ends. Keep both rules, including UTF-16 truncation.
            boolean whitespace = c == ' ' || (c >= '\t' && c <= '\r');
            if (!whitespace || !space) {
                result.append(whitespace ? ' ' : c);
            }
            space = whitespace;
            if (c > ' ') {
                lastContent = result.length();
            }
        }
        if (lastContent < result.length()) {
            // The prefix ended inside potential trailing whitespace. Keep it only if later
            // content would make it interior in the full normalized string.
            while (cursor < text.length() && text.charAt(cursor) <= ' ') {
                cursor++;
            }
            if (cursor == text.length()) {
                result.setLength(lastContent);
            }
        }

        return result.toString();
    }
}
