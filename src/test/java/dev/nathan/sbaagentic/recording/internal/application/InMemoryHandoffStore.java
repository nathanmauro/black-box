package dev.nathan.sbaagentic.recording.internal.application;

import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorder;
import dev.nathan.sbaagentic.recording.IngestResponse;
import dev.nathan.sbaagentic.recording.internal.application.port.HandoffHistory;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Handoff;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Handoffs in memory, written by the real capture service and read back by the real accounting.
 *
 * <p>It is its own clock: a test sets the time and id of the next capture, so a recorded history can
 * be replayed at the times it happened.
 */
final class InMemoryHandoffStore extends Clock implements HandoffHistory, EventRecorder {

    private static final Comparator<Handoff> OLDEST_FIRST =
            Comparator.comparing(Handoff::observedAt).thenComparing(Handoff::id);

    private final List<Handoff> handoffs = new ArrayList<>();
    private final Map<String, Instant> lastSeen = new HashMap<>();
    private Instant now;
    private String nextId;

    InMemoryHandoffStore(Instant now) {
        this.now = now;
    }

    InMemoryHandoffStore at(Instant time) {
        now = time;

        return this;
    }

    InMemoryHandoffStore nextId(String id) {
        nextId = id;

        return this;
    }

    /** Records that a session was still active at this time, without a handoff. */
    void sessionSeen(String clientSessionId, Instant when) {
        lastSeen.merge(clientSessionId, when, (known, seen) -> seen.isAfter(known) ? seen : known);
    }

    void add(Handoff handoff) {
        handoffs.add(handoff);
        handoffs.sort(OLDEST_FIRST);
        sessionSeen(handoff.clientSessionId(), handoff.observedAt());
    }

    Handoff byId(String id) {
        return handoffs.stream()
                .filter(handoff -> handoff.id().equals(id))
                .findFirst()
                .orElseThrow();
    }

    @Override
    public IngestResponse ingest(EventIngestRequest request) {
        String id = nextId == null ? "%08d-handoff".formatted(handoffs.size() + 1) : nextId;
        nextId = null;
        add(Handoff.fromMetadata(id, request.clientSessionId(), request.source(), now, request.metadata()));

        return new IngestResponse(
                id,
                "session-" + request.clientSessionId(),
                request.source(),
                request.clientSessionId(),
                request.eventType());
    }

    @Override
    public List<Handoff> sessionHandoffs(String clientSessionId, int limit) {
        return newestFirst(handoff -> handoff.clientSessionId().equals(clientSessionId), limit);
    }

    @Override
    public List<Handoff> namedIn(String text, int limit) {
        return newestFirst(handoff -> !handoff.shortId().isEmpty() && text.contains(handoff.shortId()), limit);
    }

    @Override
    public List<Handoff> laterMentioning(String needle, Instant after, int limit) {
        return handoffs.stream()
                .filter(handoff -> handoff.observedAt().isAfter(after))
                .filter(handoff -> handoff.contextSummary().contains(needle) || replacedAny(handoff, needle))
                .limit(limit)
                .toList();
    }

    private static boolean replacedAny(Handoff handoff, String shortId) {
        return handoff.replaces() != null
                && handoff.replaces().stream().anyMatch(replaced -> replaced.startsWith(shortId));
    }

    @Override
    public List<Handoff> since(Instant since, int limit) {
        return newestFirst(handoff -> !handoff.observedAt().isBefore(since), limit);
    }

    private List<Handoff> newestFirst(Predicate<Handoff> wanted, int limit) {
        List<Handoff> found = new ArrayList<>();
        for (int i = handoffs.size() - 1; i >= 0 && found.size() < limit; i--) {
            Handoff handoff = handoffs.get(i);
            if (wanted.test(handoff)) {
                found.add(handoff.seen(lastSeen.get(handoff.clientSessionId())));
            }
        }

        return found;
    }

    @Override
    public Instant instant() {
        return now;
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }
}
