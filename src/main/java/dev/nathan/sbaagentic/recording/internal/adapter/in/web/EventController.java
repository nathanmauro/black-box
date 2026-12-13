package dev.nathan.sbaagentic.recording.internal.adapter.in.web;

import dev.nathan.sbaagentic.query.EventQuery;
import dev.nathan.sbaagentic.query.SnapshotCache;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.EventFeedResponse;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorder;
import dev.nathan.sbaagentic.recording.IdempotentEventIngestRequest;
import dev.nathan.sbaagentic.recording.IdempotentIngestResponse;
import dev.nathan.sbaagentic.recording.IngestResponse;
import dev.nathan.sbaagentic.recording.ProjectScopeResolver;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import dev.nathan.sbaagentic.recording.TurnFollowup;
import dev.nathan.sbaagentic.recording.internal.application.EventFacetSnapshots;
import jakarta.validation.Valid;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.WebRequest;

@RestController
@RequestMapping("/api")
public class EventController {

    private final EventRecorder ingestService;
    private final RecordingCatalog repository;
    private final ProjectScopeResolver projectScopes;
    private final EventFacetSnapshots facetSnapshots;
    private final SnapshotCache snapshots;

    public EventController(
            EventRecorder ingestService,
            RecordingCatalog repository,
            ProjectScopeResolver projectScopes,
            EventFacetSnapshots facetSnapshots,
            SnapshotCache snapshots) {
        this.snapshots = snapshots;
        this.ingestService = ingestService;
        this.repository = repository;
        this.projectScopes = projectScopes;
        this.facetSnapshots = facetSnapshots;
    }

    @PostMapping("/events")
    public IngestResponse ingest(@Valid @RequestBody EventIngestRequest request) {
        return ingestService.ingest(request);
    }

    @PostMapping("/events/idempotent")
    public IdempotentIngestResponse ingestIdempotent(@Valid @RequestBody IdempotentEventIngestRequest request) {
        return ingestService.ingestIdempotent(request);
    }

    @GetMapping("/events")
    public EventFeedResponse eventFeed(
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String before,
            @RequestParam(required = false) String since,
            @RequestParam(defaultValue = "false") boolean meaningful,
            @RequestParam(defaultValue = "false") boolean humanOnly) {
        List<String> scopes = EventQuery.parse(q).projectGroups().stream()
                .flatMap(group -> projectScopes.scopesFor(group).stream())
                .distinct()
                .toList();

        return repository.feed(q, meaningful, before, since, scopes, safeEventLimit(limit), humanOnly);
    }

    /**
     * Query-scoped facet counts for the counted instrument (spec §6.5): same grammar, same
     * {@code is:all}-beats-{@code meaningful} precedence, and the same hidden project-group
     * resolution as the feed — the two endpoints must never disagree about what matches.
     */
    @GetMapping("/events/facets")
    public ResponseEntity<?> eventFacets(
            WebRequest request,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "false") boolean meaningful,
            @RequestParam(defaultValue = "false") boolean humanOnly) {
        EventQuery query = EventQuery.parse(q);
        if (EventFacetSnapshots.cacheable(query)) {
            // Query-free views are the default every Stream load asks for. Their snapshot ages by
            // time, not by commit: captures land every few seconds, so a commit-keyed cache would
            // recount the whole ledger on nearly every load. The weak validator still lets an
            // unchanged snapshot answer 304.
            var view = new FacetView(meaningful && !humanOnly && !query.includeAll(), humanOnly);

            return snapshots.validated(
                    request,
                    () -> facetSnapshots.counts(
                            view.meaningful(),
                            view.humanOnly(),
                            () -> repository.facetCounts(q, meaningful, List.of(), humanOnly)));
        }
        List<String> scopes = query.projectGroups().stream()
                .flatMap(group -> projectScopes.scopesFor(group).stream())
                .distinct()
                .toList();

        return ResponseEntity.ok(repository.facetCounts(q, meaningful, scopes, humanOnly));
    }

    private record FacetView(boolean meaningful, boolean humanOnly) {}

    @GetMapping("/events/{id}")
    public ResponseEntity<AgentEvent> event(@PathVariable String id) {
        return ResponseEntity.of(repository.findEventById(id));
    }

    @GetMapping("/events/{id}/command-output")
    public ResponseEntity<byte[]> retainedCommandOutput(@PathVariable String id) {
        var payload = repository.retainedCommandOutput(id);
        if (payload.isEmpty()) {
            return ResponseEntity.notFound()
                    .cacheControl(CacheControl.noStore())
                    .build();
        }

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload.get().getBytes(StandardCharsets.UTF_8));
    }

    /** Human-turns mode expands a turn into what the agent did after it, up to the next turn. */
    @GetMapping("/events/{id}/followup")
    public ResponseEntity<TurnFollowup> followup(
            @PathVariable String id, @RequestParam(defaultValue = "200") int limit) {
        return ResponseEntity.of(repository.turnFollowup(id, Math.max(1, Math.min(limit, 500))));
    }

    @GetMapping("/sessions")
    public List<AgentSession> sessions(
            @RequestParam(defaultValue = "25") int limit,
            @RequestParam(defaultValue = "false") boolean includeChildren,
            @RequestParam(defaultValue = "false") boolean humanOnly,
            @RequestParam(defaultValue = "true") boolean includeSummary) {
        return repository.recentSessions(safeLimit(limit), includeChildren, humanOnly, includeSummary);
    }

    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<AgentSession> session(@PathVariable String sessionId) {
        return ResponseEntity.of(repository.findSessionById(sessionId));
    }

    @GetMapping("/sessions/{sessionId}/events")
    public List<AgentEvent> events(
            @PathVariable String sessionId,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "false") boolean humanOnly) {
        return repository.eventsForSession(sessionId, safeEventLimit(limit), humanOnly);
    }

    private static int safeLimit(int limit) {
        return Math.max(1, Math.min(limit, 250));
    }

    private static int safeEventLimit(int limit) {
        return Math.max(1, Math.min(limit, 2_000));
    }
}
