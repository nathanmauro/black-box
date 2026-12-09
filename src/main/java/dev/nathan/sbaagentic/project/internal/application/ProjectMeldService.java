package dev.nathan.sbaagentic.project.internal.application;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

import dev.nathan.sbaagentic.project.ProjectMeldListResponse;
import dev.nathan.sbaagentic.project.ProjectMeldOperations;
import dev.nathan.sbaagentic.project.ProjectMeldPreviewRequest;
import dev.nathan.sbaagentic.project.ProjectMeldPreviewResponse;
import dev.nathan.sbaagentic.project.ProjectMeldSaveRequest;
import dev.nathan.sbaagentic.project.ProjectMeldSessionRef;
import dev.nathan.sbaagentic.project.ProjectMeldSummarizer;
import dev.nathan.sbaagentic.project.ProjectSavedMeld;
import dev.nathan.sbaagentic.project.ProjectTimelineBlock;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore;
import dev.nathan.sbaagentic.project.internal.domain.MeldCursor;
import dev.nathan.sbaagentic.project.internal.domain.ProjectKeyCodec;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.ExportRedactor;
import dev.nathan.sbaagentic.recording.IngestionRedactor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ProjectMeldService implements ProjectMeldOperations {

    private static final int MAX_SELECTED_SESSIONS = 8;
    private static final int MAX_EVIDENCE_PER_SESSION = 12;
    private static final int MAX_BUNDLE_CHARS = 48_000;
    private static final int MAX_TEXT_CHARS = 1_200;
    private static final int MAX_JSON_CHARS = 900;
    private static final String EXPORT_BUNDLE = "export_bundle";
    private static final String DIRECT = "direct";
    private static final String PROMPT_VERSION = "project-meld-v1";

    private final ProjectCatalogStore repository;
    private final ProjectMeldSummarizer summaryBackend;
    private final ProjectAliasService aliasService;
    private final IngestionRedactor redactor;
    private final ExportRedactor exportRedactor;

    public ProjectMeldService(
            ProjectCatalogStore repository,
            ProjectMeldSummarizer summaryBackend,
            ProjectAliasService aliasService,
            IngestionRedactor redactor,
            ExportRedactor exportRedactor) {
        this.repository = repository;
        this.summaryBackend = summaryBackend;
        this.aliasService = aliasService;
        this.redactor = redactor;
        this.exportRedactor = exportRedactor;
    }

    public ProjectMeldPreviewResponse preview(String projectKey, ProjectMeldPreviewRequest request) {
        String canonicalKey = aliasService.resolve(ProjectKeyCodec.decode(projectKey));
        List<String> sessionIds = normalizedSessionIds(request == null ? null : request.sessionIds());
        if (sessionIds.isEmpty()) {
            throw new ResponseStatusException(BAD_REQUEST, "Select at least one project session");
        }
        if (sessionIds.size() > MAX_SELECTED_SESSIONS) {
            throw new ResponseStatusException(BAD_REQUEST, "Select " + MAX_SELECTED_SESSIONS + " sessions or fewer");
        }

        List<AgentSession> sessions = orderedSessions(canonicalKey, sessionIds);
        Map<String, List<ProjectTimelineBlock>> evidence = evidenceBySession(canonicalKey, sessions);
        Bundle bundle =
                buildBundle(canonicalKey, sessions, evidence, UnaryOperator.identity(), UnaryOperator.identity());
        String executionMode = executionMode(request.executionMode());
        String provider =
                firstNonBlank(request.provider(), executionMode.equals(DIRECT) ? "configured-summary" : "local");
        String model =
                firstNonBlank(request.model(), executionMode.equals(DIRECT) ? "summary-backend" : "context-bundle");
        String preview = bundle.text();
        String status = "bundle";

        if (DIRECT.equals(executionMode)) {
            try {
                // The configured summary backend may run outside this machine, and stored text can
                // predate a redaction rule: its bundle is built from separately redacted pieces, so a
                // value cut by a clip or a quoted credential key never costs the rest of the bundle. A
                // stored tool input or output is read only as far as the bundle shows it.
                Bundle outbound = buildBundle(
                        canonicalKey,
                        sessions,
                        evidence,
                        exportRedactor::redactForSummary,
                        json -> exportRedactor.redactJsonForSummary(json, MAX_JSON_CHARS));
                // The answer is shown before any save redacts it, and a model can repeat a credential
                // in a form of its own.
                preview = exportRedactor.redactForSummary(summaryBackend.summarize(directPrompt(outbound.text())));
                status = "preview";
            } catch (RuntimeException failure) {
                // Provider and configuration errors can contain request text and private routes.
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Meld preview failed");
            }
        }

        return new ProjectMeldPreviewResponse(
                status,
                executionMode,
                provider,
                model,
                ProjectKeyCodec.encode(canonicalKey),
                canonicalKey,
                "Project meld: " + ProjectKeyCodec.labelFor(canonicalKey),
                preview,
                bundle.text(),
                sessions.stream().map(ProjectMeldService::sessionRef).toList(),
                sessions.size(),
                evidence.values().stream().mapToInt(List::size).sum(),
                bundle.text().length(),
                bundle.degradationNotes());
    }

    @Transactional
    public ProjectSavedMeld save(ProjectMeldSaveRequest request) {
        if (request == null) {
            throw new ResponseStatusException(BAD_REQUEST, "Meld save request is required");
        }
        boolean braid =
                request.metadata() != null && "braid".equals(request.metadata().get("kind"));
        boolean unassigned = request.projectKey() == null;
        if (unassigned && !braid) {
            throw new ResponseStatusException(BAD_REQUEST, "Missing projectKey requires metadata.kind exactly 'braid'");
        }
        String canonicalKey = unassigned ? null : aliasService.resolve(ProjectKeyCodec.decode(request.projectKey()));
        List<String> sessionIds = normalizedSessionIds(request.sessionIds());
        if (unassigned && sessionIds.size() < 2) {
            throw new ResponseStatusException(
                    BAD_REQUEST, "Select at least two distinct existing sessions for an unassigned braid");
        }
        if (sessionIds.isEmpty()) {
            throw new ResponseStatusException(BAD_REQUEST, "Select at least one project session");
        }
        if (sessionIds.size() > MAX_SELECTED_SESSIONS) {
            throw new ResponseStatusException(BAD_REQUEST, "Select " + MAX_SELECTED_SESSIONS + " sessions or fewer");
        }
        List<AgentSession> sessions = orderedSessions(canonicalKey, sessionIds);
        String id = UUID.randomUUID().toString();
        String title = redactor.redact(firstNonBlank(
                request.title(),
                unassigned ? "Unassigned braid" : "Project meld: " + ProjectKeyCodec.labelFor(canonicalKey)));
        String body = redactor.redact(requiredText(request.body(), "Meld body is required"));
        String provider = redactor.redact(firstNonBlank(request.provider(), "local"));
        String model = redactor.redact(firstNonBlank(request.model(), "context-bundle"));
        String promptVersion = redactor.redact(firstNonBlank(request.promptVersion(), PROMPT_VERSION));
        String executionMode = executionMode(request.executionMode());
        boolean savedFromPreview = request.savedFromPreview() == null || request.savedFromPreview();
        // Classification above uses validated caller input, independently of sanitized metadata.
        @SuppressWarnings("unchecked")
        Map<String, Object> metadata = request.metadata() == null
                ? Map.of()
                : Collections.unmodifiableMap(
                        new LinkedHashMap<>((Map<String, Object>) redactor.redactDeep(request.metadata())));
        Instant createdAt = Instant.now();

        repository.insertSavedMeld(
                id,
                canonicalKey,
                braid ? "braid" : "meld",
                title,
                body,
                provider,
                model,
                promptVersion,
                executionMode,
                savedFromPreview,
                metadata,
                createdAt,
                sessions);

        return new ProjectSavedMeld(
                id,
                unassigned ? null : ProjectKeyCodec.encode(canonicalKey),
                canonicalKey,
                title,
                body,
                provider,
                model,
                promptVersion,
                executionMode,
                savedFromPreview,
                metadata,
                createdAt,
                sessions.stream().map(ProjectMeldService::sessionRef).toList());
    }

    public ProjectSavedMeld get(String id) {
        ProjectSavedMeld saved = repository.savedMeld(id);
        if (saved == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Saved meld not found");

        return saved;
    }

    public ProjectMeldListResponse list(String kind, String scope, int limit, String before) {
        if (!"braid".equals(kind) || !"unassigned".equals(scope))
            throw new ResponseStatusException(BAD_REQUEST, "Listing requires kind=braid and scope=unassigned");
        if (limit < 1 || limit > 100) throw new ResponseStatusException(BAD_REQUEST, "limit must be between 1 and 100");
        MeldCursor cursor = MeldCursor.parse(before);
        List<ProjectSavedMeld> found = repository.unassignedBraids(
                limit + 1, cursor == null ? null : cursor.createdAt(), cursor == null ? null : cursor.id());
        boolean more = found.size() > limit;
        List<ProjectSavedMeld> items = List.copyOf(found.subList(0, Math.min(limit, found.size())));
        ProjectSavedMeld last = items.isEmpty() ? null : items.get(items.size() - 1);

        return new ProjectMeldListResponse(
                items, items.size(), more ? new MeldCursor(last.createdAt(), last.id()).encoded() : null);
    }

    private List<AgentSession> orderedSessions(String canonicalKey, List<String> sessionIds) {
        List<AgentSession> found = canonicalKey == null
                ? repository.sessionsByIds(sessionIds)
                : repository.sessionsForProjectByIds(canonicalKey, sessionIds);
        Map<String, AgentSession> byId = found.stream().collect(Collectors.toMap(AgentSession::id, session -> session));
        List<String> missing =
                sessionIds.stream().filter(id -> !byId.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            throw new ResponseStatusException(
                    BAD_REQUEST,
                    (canonicalKey == null
                                    ? "Selected sessions must exist: "
                                    : "Selected sessions must belong to this project: ")
                            + String.join(", ", missing));
        }

        return sessionIds.stream().map(byId::get).toList();
    }

    private Map<String, List<ProjectTimelineBlock>> evidenceBySession(
            String canonicalKey, List<AgentSession> sessions) {
        Map<String, List<ProjectTimelineBlock>> evidence = new LinkedHashMap<>();
        for (AgentSession session : sessions) {
            evidence.put(
                    session.id(),
                    repository.timelineBlocksForSession(canonicalKey, session.id(), MAX_EVIDENCE_PER_SESSION));
        }

        return evidence;
    }

    // Each stored piece passes through stored, or storedJson for a tool input or output, before it is
    // clipped and appended.
    private Bundle buildBundle(
            String canonicalKey,
            List<AgentSession> sessions,
            Map<String, List<ProjectTimelineBlock>> evidence,
            UnaryOperator<String> stored,
            UnaryOperator<String> storedJson) {
        List<String> degradationNotes = new ArrayList<>();
        StringBuilder builder = new StringBuilder();
        builder.append("# Project Meld Bundle\n\n");
        builder.append("- Project: ")
                .append(stored.apply(ProjectKeyCodec.labelFor(canonicalKey)))
                .append('\n');
        builder.append("- Canonical key: ").append(stored.apply(canonicalKey)).append('\n');
        builder.append("- Selected sessions: ").append(sessions.size()).append('\n');
        builder.append("- Bundle policy: summaries first, then bounded high-signal evidence.\n\n");

        List<AgentSession> chronological = sessions.stream()
                .sorted(Comparator.comparing(AgentSession::startedAt))
                .toList();
        int index = 1;
        for (AgentSession session : chronological) {
            builder.append("## Session ")
                    .append(index++)
                    .append(": ")
                    .append(stored.apply(firstNonBlank(session.title(), session.clientSessionId())))
                    .append("\n\n");
            builder.append("- Session id: ").append(session.id()).append('\n');
            builder.append("- Client session id: ")
                    .append(stored.apply(session.clientSessionId()))
                    .append('\n');
            builder.append("- Source: ").append(stored.apply(session.source())).append('\n');
            builder.append("- CWD: ")
                    .append(stored.apply(firstNonBlank(session.cwd(), "(none)")))
                    .append('\n');
            builder.append("- Started: ").append(session.startedAt()).append('\n');
            builder.append("- Last seen: ").append(session.lastSeenAt()).append('\n');
            builder.append("- Events: ").append(session.eventCount()).append("\n\n");

            if (session.summary() == null || session.summary().isBlank()) {
                builder.append("### Summary\n\n");
                builder.append("(No saved summary for this session.)\n\n");
                degradationNotes.add("Missing summary for " + session.clientSessionId());
            } else {
                builder.append("### Summary\n\n");
                appendClipped(builder, stored.apply(session.summary().strip()), MAX_TEXT_CHARS);
                builder.append("\n\n");
            }

            builder.append("### Evidence\n\n");
            List<ProjectTimelineBlock> blocks = evidence.getOrDefault(session.id(), List.of());
            if (blocks.isEmpty()) {
                builder.append("- No high-signal evidence found in the bounded storyline query.\n\n");
                continue;
            }
            for (ProjectTimelineBlock block : blocks) {
                appendEvidence(builder, block, stored, storedJson);
            }
            builder.append('\n');
        }

        String text = builder.toString().stripTrailing();
        if (text.length() > MAX_BUNDLE_CHARS) {
            String marker = "\n\n[Bundle clipped to " + MAX_BUNDLE_CHARS + " characters.]";
            text = text.substring(0, MAX_BUNDLE_CHARS - marker.length()) + marker;
            degradationNotes.add("Bundle clipped to " + MAX_BUNDLE_CHARS + " characters");
        }

        return new Bundle(text, List.copyOf(degradationNotes));
    }

    private static void appendEvidence(
            StringBuilder builder,
            ProjectTimelineBlock block,
            UnaryOperator<String> stored,
            UnaryOperator<String> storedJson) {
        builder.append("- [")
                .append(block.observedAt())
                .append("] ")
                .append(block.blockType())
                .append(" / ")
                .append(stored.apply(firstNonBlank(block.eventType(), "event")))
                .append(" / ")
                .append(stored.apply(firstNonBlank(block.source(), "unknown")))
                .append(": ")
                .append(stored.apply(firstNonBlank(block.headline(), "(untitled evidence)")))
                .append('\n');
        if (block.text() != null && !block.text().isBlank()) {
            builder.append("  Text: ");
            appendClipped(builder, stored.apply(block.text().strip()), MAX_TEXT_CHARS);
            builder.append('\n');
        }
        if (block.toolName() != null && !block.toolName().isBlank()) {
            builder.append("  Tool: ").append(stored.apply(block.toolName())).append('\n');
        }
        if (block.toolInputJson() != null && !block.toolInputJson().isBlank()) {
            builder.append("  Input: ");
            appendClipped(builder, storedJson.apply(block.toolInputJson().strip()), MAX_JSON_CHARS);
            builder.append('\n');
        }
        if (block.toolOutputJson() != null && !block.toolOutputJson().isBlank()) {
            builder.append("  Output: ");
            appendClipped(builder, storedJson.apply(block.toolOutputJson().strip()), MAX_JSON_CHARS);
            builder.append('\n');
        }
    }

    private static void appendClipped(StringBuilder builder, String value, int maxChars) {
        if (value.length() <= maxChars) {
            builder.append(value);

            return;
        }
        int keep = Math.max(0, maxChars - 28);
        builder.append(value, 0, keep).append(" [clipped]");
    }

    private static String directPrompt(String bundle) {
        return """
                Create a Black Box project meld from this bounded context bundle.

                Requirements:
                - Summarize the project state across sessions.
                - Preserve concrete decisions, files, commands, and open loops when present.
                - Separate observed facts from synthesis.
                - End with the next useful action.

                """ + bundle;
    }

    private static List<String> normalizedSessionIds(List<String> sessionIds) {
        if (sessionIds == null) {
            return List.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String id : sessionIds) {
            if (id != null && !id.isBlank()) {
                ids.add(id.strip());
            }
        }

        return List.copyOf(ids);
    }

    private static String executionMode(String value) {
        if (DIRECT.equalsIgnoreCase(value)) {
            return DIRECT;
        }

        return EXPORT_BUNDLE;
    }

    private static ProjectMeldSessionRef sessionRef(AgentSession session) {
        return new ProjectMeldSessionRef(
                session.id(),
                session.source(),
                session.clientSessionId(),
                session.title(),
                session.cwd(),
                session.eventCount(),
                session.startedAt(),
                session.lastSeenAt());
    }

    private static String firstNonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String requiredText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new ResponseStatusException(BAD_REQUEST, message);
        }

        return value.strip();
    }

    private record Bundle(String text, List<String> degradationNotes) {}
}
