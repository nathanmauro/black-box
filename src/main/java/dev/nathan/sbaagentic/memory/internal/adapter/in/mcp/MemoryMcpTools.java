package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import dev.nathan.sbaagentic.memory.MemoryRecallOperations;
import dev.nathan.sbaagentic.memory.MemorySearchOperations;
import dev.nathan.sbaagentic.memory.ProjectBroadcast;
import dev.nathan.sbaagentic.memory.RecallRequestContext;
import dev.nathan.sbaagentic.memory.RecallResult;
import dev.nathan.sbaagentic.memory.SearchResponse;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastClear;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastClearResult;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastListQuery;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastListResponse;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastService;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastUpsert;
import dev.nathan.sbaagentic.memory.internal.application.EvidenceService;
import dev.nathan.sbaagentic.memory.internal.application.IdeaDetail;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.CaptureDecisionRequest;
import dev.nathan.sbaagentic.recording.CaptureEvidenceRequest;
import dev.nathan.sbaagentic.recording.CaptureHandoffRequest;
import dev.nathan.sbaagentic.recording.CaptureIdeaRequest;
import dev.nathan.sbaagentic.recording.CaptureProjectionRequest;
import dev.nathan.sbaagentic.recording.ClosedLoop;
import dev.nathan.sbaagentic.recording.HandoffCaptureResponse;
import dev.nathan.sbaagentic.recording.IngestResponse;
import dev.nathan.sbaagentic.recording.LaneListing;
import dev.nathan.sbaagentic.recording.ProjectionPath;
import dev.nathan.sbaagentic.recording.RecordingCaptureOperations;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.mcp.McpToolUtils;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.stereotype.Component;

/** MCP adapter for recording capture and memory retrieval operations. */
@Component
public class MemoryMcpTools implements Supplier<ToolCallback[]> {

    private final RecordingCatalog recordingCatalog;
    private final MemoryRecallOperations memoryRecall;
    private final MemorySearchOperations memorySearch;
    private final RecordingCaptureOperations captureOperations;
    private final EvidenceService evidence;
    private final BroadcastService broadcasts;
    private final ReadReceipts readReceipts = new ReadReceipts();

    public MemoryMcpTools(
            RecordingCatalog recordingCatalog,
            MemoryRecallOperations memoryRecall,
            MemorySearchOperations memorySearch,
            RecordingCaptureOperations captureOperations,
            EvidenceService evidence,
            BroadcastService broadcasts) {
        this.recordingCatalog = recordingCatalog;
        this.memoryRecall = memoryRecall;
        this.memorySearch = memorySearch;
        this.captureOperations = captureOperations;
        this.evidence = evidence;
        this.broadcasts = broadcasts;
    }

    @Override
    public ToolCallback[] get() {
        return Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(this)
                        .build()
                        .getToolCallbacks())
                .map(callback -> callback.getToolDefinition().name().equals("recallContext")
                        ? withOptionalToolContext(callback)
                        : callback)
                .toArray(ToolCallback[]::new);
    }

    private static ToolCallback withOptionalToolContext(ToolCallback delegate) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return delegate.getToolDefinition();
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return delegate.getToolMetadata();
            }

            @Override
            public String call(String input) {
                return call(input, null);
            }

            @Override
            public String call(String input, ToolContext context) {
                // Spring requires a nonempty context for ToolContext parameters, even without an exchange.
                return delegate.call(
                        input,
                        context == null || context.getContext().isEmpty()
                                ? new ToolContext(Map.of("blackboxRecall", true))
                                : context);
            }
        };
    }

    private static int clampLimit(Integer limit) {
        return limit == null ? 10 : Math.max(1, Math.min(limit, 50));
    }

    private static int clampMaxChars(Integer maxChars) {
        return RecallResultClamp.normalizeMaxChars(maxChars);
    }

    @Tool(
            description =
                    "List recent session IDs with title and first human turn excerpts within 600 o200k_base tokens. "
                            + "Pass a returned id to read that session, or detail=full for the full session list.")
    public List<?> recentSessions(
            @ToolParam(required = false, description = "Maximum sessions to return, default 3, maximum 50.")
                    Integer limit,
            @ToolParam(
                            required = false,
                            description =
                                    "true = only sessions that contain a human turn (firstHumanTurn is set). Omit or"
                                            + " false for all sessions.")
                    Boolean humanOnly,
            @ToolParam(required = false, description = "index (default) or full session records.") String detail,
            @ToolParam(required = false, description = "Exact internal session id for a single full record.")
                    String id) {
        boolean full = fullDetail(detail);
        if (id != null) {
            if (limit != null || humanOnly != null) {
                throw new IllegalArgumentException("Use id by itself to fetch a session.");
            }

            return recordingCatalog.findSessionById(id).stream().toList();
        }
        List<AgentSession> sessions = recordingCatalog.recentSessions(
                limit == null ? 3 : clampLimit(limit), false, Boolean.TRUE.equals(humanOnly), full);

        if (full) {
            return sessions;
        }
        var entries = sessions.stream().map(SessionIndexEntry::of).toList();

        return McpTokenBudget.fitRanked(
                        entries,
                        220,
                        SessionIndexEntry::withAllowance,
                        rows -> McpTokenBudget.fits(
                                org.springframework.ai.util.json.JsonParser.toJson(rows),
                                Integer.MAX_VALUE,
                                McpTokenBudget.INDEX))
                .orElseThrow();
    }

    private static boolean fullDetail(String detail) {
        if (detail == null || "index".equals(detail)) {
            return false;
        }
        if ("full".equals(detail)) {
            return true;
        }

        throw new IllegalArgumentException("detail must be index or full.");
    }

    private record SessionIndexEntry(
            String id,
            String source,
            String title,
            String firstHumanTurn,
            java.time.Instant lastSeenAt,
            long eventCount) {
        SessionIndexEntry withAllowance(int allowance) {
            return new SessionIndexEntry(
                    id,
                    source,
                    McpTokenBudget.excerpt(title, allowance),
                    McpTokenBudget.excerpt(firstHumanTurn, allowance),
                    lastSeenAt,
                    eventCount);
        }

        static SessionIndexEntry of(AgentSession session) {
            return new SessionIndexEntry(
                    session.id(),
                    ContextIndexText.clip(session.source(), 32),
                    ContextIndexText.clip(session.title(), 120),
                    ContextIndexText.clip(session.firstHumanTurn(), 220),
                    session.lastSeenAt(),
                    session.eventCount());
        }
    }

    @Tool(
            description = "Raw diagnostic search of captured events. Results include full tool/metadata payloads; limit"
                    + " bounds rows only. Prefer searchContext for bounded discovery, recallContext for structured"
                    + " intent. Events carry humanText: the human's words for classified human turns, else null.")
    public SearchResponse searchSessions(
            @ToolParam(description = "Search query text.") String query,
            @ToolParam(required = false, description = "Maximum number of results to return. Omit for 10.")
                    Integer limit,
            @ToolParam(
                            required = false,
                            description = "true = match only the human's own turns, with harness boilerplate removed."
                                    + " Omit or false to search everything.")
                    Boolean humanOnly) {
        return memorySearch.search(query, clampLimit(limit), Boolean.TRUE.equals(humanOnly));
    }

    @Tool(
            description =
                    "Recall ranked intent within 600 o200k_base tokens, including event IDs and live broadcasts. Matches"
                            + " the exact phrase, plus meaning when an embedding model is running or shared words when"
                            + " none is, so name the subject. An item with match=words only shares words: check it is"
                            + " about your question before relying on it. Pass ids from recall or search to fetch"
                            + " exact canonical text. Use detail=full for ranked structured fields.")
    public Object recallContext(
            @ToolParam(
                            required = false,
                            description = "Legacy repo path, repo name, event id, or topic. Do not combine with"
                                    + " project/query. Matching ids, working directories, repo metadata, or"
                                    + " captured text anchor both lexical and semantic candidates; otherwise this"
                                    + " is a topic query, matched by meaning, or by phrase and words when no"
                                    + " model is running. Leave blank for the most recent intent across"
                                    + " all repos.")
                    String repoOrTopic,
            @ToolParam(
                            required = false,
                            description =
                                    "Only recall intent observed within this many hours. Omit for 168 " + "(one week).")
                    Integer withinHours,
            @ToolParam(
                            required = false,
                            description =
                                    "Which kinds of intent to recall: any of 'decision', 'handoff', 'observation',"
                                            + " 'projection', 'idea', or 'evidence'. Omit to recall decisions and"
                                            + " handoffs.")
                    List<String> kinds,
            @ToolParam(
                            required = false,
                            description = "Result limit. Defaults to 3 in the index or 10 for full detail. Maximum 50.")
                    Integer limit,
            @ToolParam(
                            required = false,
                            description =
                                    "Explicit full-detail text budget, minimum 500 characters. Full detail defaults to"
                                            + " 24000 characters. The index fits 2400 serialized UTF-8 bytes.")
                    Integer maxChars,
            @ToolParam(
                            required = false,
                            description = "Optional telemetry declaration: codex, claude, manual, sidebar, or other. "
                                    + "Not an authenticated identity; omit for unknown.")
                    String telemetryClient,
            @ToolParam(
                            required = false,
                            description = "Optional telemetry purpose: normal, audit, or test. "
                                    + "Use audit for research probes; omit for unknown.")
                    String telemetryPurpose,
            @ToolParam(
                            required = false,
                            description = "Optional operator-configured safe project alias. "
                                    + "Never supply a private path; unconfigured aliases are discarded.")
                    String telemetryProject,
            @ToolParam(
                            required = false,
                            description =
                                    "Exact canonical project path (registered aliases included). Use with query; omit"
                                            + " repoOrTopic.")
                    String project,
            @ToolParam(
                            required = false,
                            description =
                                    "Question or topic to recall. Only this text is embedded. With no model running it"
                                            + " matches as a phrase, then by its words; an id, path or symbol"
                                            + " matches only literally. Blank returns recent intent within project.")
                    String query,
            @ToolParam(
                            required = false,
                            description = "Include explicitly replaced Decisions for historical inspection. Defaults to"
                                    + " false.")
                    Boolean includeSuperseded,
            @ToolParam(required = false, description = "index (default) or full structured items.") String detail,
            @ToolParam(
                            required = false,
                            description =
                                    "Fetch one to five exact event IDs in request order. Use without ranking filters."
                                            + " Returns canonical text within 6000 serialized bytes and 1500 o200k_base tokens.")
                    List<String> ids,
            @ToolParam(
                            required = false,
                            description = "Receipt from your previous index or exact fetch. "
                                    + "Within 60 seconds, an identical query and reply return mode=unchanged.")
                    String ifUnchanged,
            ToolContext toolContext) {
        if (ids != null) {
            if (java.util.stream.Stream.of(
                            repoOrTopic, withinHours, kinds, limit, maxChars, project, query, includeSuperseded, detail)
                    .anyMatch(java.util.Objects::nonNull)) {
                throw new IllegalArgumentException("Use ids without ranking filters, detail or maxChars.");
            }

            return readReceipts.boundedReply(
                    List.of("fetch", ids),
                    RecallFetch.load(recordingCatalog, ids),
                    ifUnchanged,
                    RecallFetch.MAX_BYTES,
                    McpTokenBudget.FETCH);
        }
        boolean full = fullDetail(detail) || detail == null && (maxChars != null || isEventId(repoOrTopic));
        if (full && ifUnchanged != null) {
            throw new IllegalArgumentException("ifUnchanged applies to indexes and exact fetches.");
        }
        if (!full && maxChars != null) {
            throw new IllegalArgumentException("maxChars applies to full detail.");
        }
        Integer requested = limit == null && !full ? Integer.valueOf(3) : limit;
        RecallResult result = rankedRecall(
                repoOrTopic,
                withinHours,
                kinds,
                requested,
                telemetryClient,
                telemetryPurpose,
                telemetryProject,
                project,
                query,
                includeSuperseded,
                toolContext);

        if (full) {
            return RecallResultClamp.clamp(result, clampMaxChars(maxChars));
        }
        // Include ranking inputs even when two different prompts happen to produce identical hits.
        var selector =
                Arrays.asList("index", repoOrTopic, withinHours, kinds, requested, project, query, includeSuperseded);

        return readReceipts.boundedReply(
                selector, RecallIndex.of(result), ifUnchanged, RecallIndex.MAX_BYTES, McpTokenBudget.INDEX);
    }

    private static boolean isEventId(String scope) {
        if (scope == null || scope.length() != 36) {
            return false;
        }
        try {
            return java.util.UUID.fromString(scope).toString().equalsIgnoreCase(scope);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private RecallResult rankedRecall(
            String repoOrTopic,
            Integer withinHours,
            List<String> kinds,
            Integer limit,
            String telemetryClient,
            String telemetryPurpose,
            String telemetryProject,
            String project,
            String query,
            Boolean includeSuperseded,
            ToolContext toolContext) {
        try (var ignored = RecallRequestContext.open(
                "mcp", recallClient(toolContext, telemetryClient), telemetryPurpose, telemetryProject)) {
            return project == null && query == null && !Boolean.TRUE.equals(includeSuperseded)
                    ? memoryRecall.recall(repoOrTopic, withinHours == null ? 0 : withinHours, kinds, limit)
                    : memoryRecall.recall(
                            repoOrTopic,
                            project,
                            query,
                            withinHours == null ? 0 : withinHours,
                            kinds,
                            limit,
                            Boolean.TRUE.equals(includeSuperseded));
        }
    }

    public RecallResult recallContext(
            String repoOrTopic,
            Integer withinHours,
            List<String> kinds,
            Integer limit,
            Integer maxChars,
            String telemetryClient,
            String telemetryPurpose,
            String telemetryProject,
            ToolContext toolContext) {

        RecallResult result = rankedRecall(
                repoOrTopic,
                withinHours,
                kinds,
                limit,
                telemetryClient,
                telemetryPurpose,
                telemetryProject,
                null,
                null,
                null,
                toolContext);

        return RecallResultClamp.clamp(result, clampMaxChars(maxChars));
    }

    public RecallResult recallContext(
            String repoOrTopic, Integer withinHours, List<String> kinds, Integer limit, Integer maxChars) {
        return recallContext(repoOrTopic, withinHours, kinds, limit, maxChars, null, null, null, null);
    }

    private static String recallClient(ToolContext context, String declaredClient) {
        try {
            String name = McpToolUtils.getMcpExchange(context)
                    .map(exchange -> exchange.getClientInfo())
                    .map(info -> info.name())
                    .orElse("");
            if (name.length() <= 128) {
                String normalized = name.strip().toLowerCase(Locale.ROOT);
                if (normalized.matches("codex(?:[-_ /].*)?")) return "codex";

                if (normalized.matches("claude(?:[-_ /].*)?")) return "claude";
            }
        } catch (RuntimeException ignored) {
            // Missing/malformed attribution must never fail the tool.
        }

        return declaredClient;
    }

    @Tool(
            description = "Commit a decision you made into the recorder so later agents can recall WHY, "
                    + "not just what. Capture the choice, the reasoning, the alternatives you rejected, how "
                    + "confident you are, and anything you knowingly left unfinished.")
    public IngestResponse captureDecision(
            @ToolParam(description = "Source client: claude, codex, or manual.") String source,
            @ToolParam(description = "Client session id or stable grouping key for your run.") String clientSessionId,
            @ToolParam(
                            description = "Repo path this decision is about (your working directory). "
                                    + "Lets later agents recall it by location.")
                    String repo,
            @ToolParam(description = "The decision you made, in one line.") String decision,
            @ToolParam(description = "Why you chose it.") String rationale,
            @ToolParam(description = "Alternatives you considered and rejected.") List<String> alternatives,
            @ToolParam(required = false, description = "How confident you are, 0.0 to 1.0. Omit if unsure.")
                    Double confidence,
            @ToolParam(description = "Open loops: things this decision leaves unfinished or unverified.")
                    List<String> openLoops,
            @ToolParam(
                            required = false,
                            description = "Event ID of one current Decision this replaces in the same logical project."
                                    + " Requires a nonblank rationale; preserves original evidence.")
                    String supersedes) {
        return captureOperations.captureDecision(new CaptureDecisionRequest(
                source, clientSessionId, repo, decision, rationale, alternatives, confidence, openLoops, supersedes));
    }

    public IngestResponse captureDecision(
            String source,
            String clientSessionId,
            String repo,
            String decision,
            String rationale,
            List<String> alternatives,
            Double confidence,
            List<String> openLoops) {
        return captureDecision(
                source, clientSessionId, repo, decision, rationale, alternatives, confidence, openLoops, null);
    }

    @Tool(
            description = "Leave a handoff for whoever picks this work up next — another agent, another "
                    + "tool, or a future you. The open loops and next action are what a fresh agent recalls to "
                    + "continue without losing the thread. A new handoff replaces your session's previous one, "
                    + "and every open loop the previous one held gets one outcome here. State it again and it "
                    + "stays open. Close it and it is settled. Leave it out and it is set aside: off your current "
                    + "handoff, but on record under its id. Only where the server carries loops for your session "
                    + "and repo is a loop you leave out copied onto the new handoff word for word, up to the "
                    + "server's limit; past it, loops are set aside. Carrying is off by default and nothing tells "
                    + "you beforehand, so state every loop that still matters; carried and setAside in the reply "
                    + "show what happened. (A server with loop accounting off stores the handoff exactly as "
                    + "given.) Every loop has a stable id, L- and ten hex digits, returned in "
                    + "openLoopIds and shown by recall. Use the id to say what became of an earlier loop: start "
                    + "an openLoops entry with it to keep the loop or reword it in place, or list it in "
                    + "closedLoops with outcome done, dropped, or superseded. If you continue another session's "
                    + "work, list its handoff in takesOver: only that moves its open loops to you. Writing its id "
                    + "in contextSummary, as in 'Successor of ...', moves nothing. Read the reply's hint first: it "
                    + "says when loops stayed behind. The reply also gives each open loop's id, what was carried "
                    + "or set aside, and any reference that matched nothing.")
    public HandoffCaptureResponse captureHandoff(
            @ToolParam(description = "Source client: claude, codex, or manual.") String source,
            @ToolParam(description = "Client session id or stable grouping key for your run.") String clientSessionId,
            @ToolParam(description = "Repo path this handoff is about (your working directory).") String repo,
            @ToolParam(description = "Who this is for, e.g. 'codex', 'next-session', or a teammate.") String toAgent,
            @ToolParam(description = "What was done and where things stand.") String contextSummary,
            @ToolParam(
                            description = "Open loops still outstanding, one per item. To keep or reword a loop "
                                    + "from an earlier handoff, start the item with that loop's id: 'L-0123456789' "
                                    + "alone keeps it as worded, 'L-0123456789: new wording' rewords it under the "
                                    + "same id. An item with no id that reads the same as an earlier loop, case "
                                    + "and spacing aside, keeps that loop; any other item is a new loop.")
                    List<String> openLoops,
            @ToolParam(description = "The single most useful next action.") String nextAction,
            @ToolParam(required = false, description = "Exact current Git branch for bounded session-start state.")
                    String branch,
            @ToolParam(
                            required = false,
                            description = "Earlier open loops this handoff closes. Each item: id (the loop's id; "
                                    + "preferred) or loop (its earlier wording, a fallback that must match apart "
                                    + "from case and spacing), outcome (done, dropped, or superseded), optional "
                                    + "note, and for superseded replacedBy: the id or the wording of the loop "
                                    + "that replaces it, which stays open.")
                    List<ClosedLoop> closedLoops,
            @ToolParam(
                            required = false,
                            description = "Handoffs of other sessions whose work you continue, by id (whole, or at "
                                    + "least the first eight characters). Each must be that session's current "
                                    + "handoff. This one replaces it, and its open loops get their outcome here, "
                                    + "exactly like those of your own previous handoff. Leave it out when you only "
                                    + "mention a handoff.")
                    List<String> takesOver) {
        return captureOperations.captureHandoff(new CaptureHandoffRequest(
                source,
                clientSessionId,
                repo,
                toAgent,
                contextSummary,
                openLoops,
                nextAction,
                branch,
                closedLoops,
                takesOver));
    }

    public HandoffCaptureResponse captureHandoff(
            String source,
            String clientSessionId,
            String repo,
            String toAgent,
            String contextSummary,
            List<String> openLoops,
            String nextAction,
            String branch) {
        return captureHandoff(
                source, clientSessionId, repo, toAgent, contextSummary, openLoops, nextAction, branch, null, null);
    }

    @Tool(
            description = "Before closing a session, project one to five plausible futures for this repo — "
                    + "where the work could go next. Each path: short title, one-line description, "
                    + "confidence 0..1. Each new capture replaces the last set on the project's trajectory graph.")
    public IngestResponse captureProjection(
            @ToolParam(description = "Source client: claude, codex, or manual.") String source,
            @ToolParam(description = "Client session id or stable grouping key for your run.") String clientSessionId,
            @ToolParam(description = "Repo path this projection is about (your working directory).") String repo,
            @ToolParam(
                            required = false,
                            description = "Why these futures are plausible, or what current work they are based on.")
                    String basis,
            @ToolParam(
                            description = "One to five projected futures. Each item requires a title; "
                                    + "description and confidence 0..1 are optional.")
                    List<ProjectionPath> paths) {
        return captureOperations.captureProjection(
                new CaptureProjectionRequest(source, clientSessionId, repo, basis, paths));
    }

    @Tool(
            description = "Capture an idea someone proposed that is not being acted on right now — a human's "
                    + "aside or an agent's suggestion — so it can be listed, recalled, and resumed later. "
                    + "Ideas are append-only: to change an idea's status, capture it again with the same ideaKey.")
    public IngestResponse captureIdea(
            @ToolParam(description = "Source client: claude, codex, or manual.") String source,
            @ToolParam(description = "Client session id or stable grouping key for your run.") String clientSessionId,
            @ToolParam(
                            required = false,
                            description = "Repo path this idea is about (your working directory), if any. "
                                    + "Used for project scoping and the default ideaKey.")
                    String repo,
            @ToolParam(description = "Short name of the idea.") String title,
            @ToolParam(description = "One sentence: what the idea is.") String oneLiner,
            @ToolParam(
                            description = "Who had the idea: 'human-aside' (the human said it in passing), "
                                    + "'agent-proposed' (an agent suggested it), or 'joint'.")
                    String origin,
            @ToolParam(required = false, description = "Verbatim words from the person or agent who had the idea.")
                    String quote,
            @ToolParam(required = false, description = "Where the idea came from: a session id, a path:line, or a URL.")
                    String sourceRef,
            @ToolParam(required = false, description = "How much the idea has going for it, 0 to 10.") Integer legs,
            @ToolParam(
                            required = false,
                            description = "One of 'untouched' (default), 'partially-built', 'built-unused', "
                                    + "'superseded', or 'tracked'.")
                    String status,
            @ToolParam(required = false, description = "Related threads, ideas, or issue ids.") List<String> connects,
            @ToolParam(required = false, description = "The smallest useful next step if someone picks it up.")
                    String resumeStep,
            @ToolParam(required = false, description = "Optional Linear, Obsidian (obsidian://…), or web link.")
                    String link,
            @ToolParam(required = false, description = "Optional free-form markdown body: prior art, motivating case.")
                    String notes,
            @ToolParam(required = false, description = "Home project lane, a repo path or project name.")
                    String project,
            @ToolParam(required = false, description = "Other relevant lanes, each with project and score 0..1.")
                    List<LaneListing> alsoIn,
            @ToolParam(
                            required = false,
                            description = "Stable identity across status changes. Omit to default to a slug of "
                                    + "the repo name plus the title; reuse it to record a new status.")
                    String ideaKey) {
        return captureOperations.captureIdea(new CaptureIdeaRequest(
                source,
                clientSessionId,
                repo,
                title,
                oneLiner,
                origin,
                quote,
                sourceRef,
                legs,
                status,
                connects,
                resumeStep,
                link,
                notes,
                ideaKey,
                project,
                alsoIn));
    }

    @Tool(
            description = "Capture a verifiable fact with provenance, especially one that supports or refutes an idea,"
                    + " decision, or handoff.")
    public IngestResponse captureEvidence(
            @ToolParam(description = "Source client: claude, codex, or manual.") String source,
            @ToolParam(description = "Client session id or stable grouping key.") String clientSessionId,
            @ToolParam(required = false, description = "Repo path this evidence is about.") String repo,
            @ToolParam(description = "One sentence stating the fact.") String claim,
            @ToolParam(required = false, description = "Verbatim transcript, command output, or file excerpt.")
                    String excerpt,
            @ToolParam(description = "Provenance: session id, path:line, URL, or command.") String sourceRef,
            @ToolParam(required = false, description = "Output digest, at most 200 characters.") String outputDigest,
            @ToolParam(required = false, description = "ISO-8601 observation time, with offset.") String observedAt,
            @ToolParam(required = false, description = "Person or agent that captured the fact.") String capturedBy,
            @ToolParam(required = false, description = "Typed idea:<key> or event:<id> refs supported by this fact.")
                    List<String> supports,
            @ToolParam(required = false, description = "Typed idea:<key> or event:<id> refs refuted by this fact.")
                    List<String> refutes,
            @ToolParam(required = false, description = "Optional markdown notes.") String notes,
            @ToolParam(required = false, description = "Home project lane.") String project,
            @ToolParam(required = false, description = "Other project lanes, each with project and score 0..1.")
                    List<LaneListing> alsoIn) {
        return captureOperations.captureEvidence(new CaptureEvidenceRequest(
                source,
                clientSessionId,
                repo,
                claim,
                excerpt,
                sourceRef,
                outputDigest,
                observedAt,
                capturedBy,
                supports,
                refutes,
                notes,
                project,
                alsoIn));
    }

    @Tool(
            description = "Add or refresh a live broadcast for this project: something every concurrent or newly "
                    + "started session here must know right now. kind 'hazard' = active lock, dirty tree, or "
                    + "warning (expires within 48h of the last set or renewal); 'invariant' = standing project "
                    + "fact (sticky); 'tentacle' = a thread, tangent, worktree, or branch you started and have not "
                    + "finished (72h recall lease unless explicitly scheduled). Same repo + key refreshes the open row. "
                    + "Clear it the moment the condition ends.")
    public ProjectBroadcast setBroadcast(
            @ToolParam(description = "Source client: claude, codex, or manual.") String source,
            @ToolParam(description = "Client session id or stable grouping key for your run.") String clientSessionId,
            @ToolParam(description = "Repo path this broadcast is about (your working directory).") String repo,
            @ToolParam(
                            description = "Stable slug, unique per project, e.g. 'worktree-live-sift-v02'. "
                                    + "Reuse it to refresh; letters, digits, '.', '_', ':', '-'; max 80.")
                    String key,
            @ToolParam(description = "One-line operational notice, at most 280 characters.") String message,
            @ToolParam(required = false, description = "hazard (default), invariant, or tentacle.") String kind,
            @ToolParam(
                            required = false,
                            description = "info, warn, or blocker. Omit for the kind default "
                                    + "(warn for hazards, info otherwise).")
                    String severity,
            @ToolParam(
                            required = false,
                            description =
                                    "Hours until expiry. Hazards accept a shorter TTL and cap 0 or longer requests at 48h. For other kinds 0 is sticky.")
                    Integer ttlHours,
            @ToolParam(
                            required = false,
                            description = "Tentacle review deadline, ISO-8601 date-time with offset or a date. "
                                    + "Due tentacles leave automatic recall and stay in stale review.")
                    String followUpAt) {
        return broadcasts.set(
                new BroadcastUpsert(source, clientSessionId, repo, key, kind, message, severity, ttlHours, followUpAt));
    }

    @Tool(
            description = "Subtract a broadcast from this project's live set once its condition has ended "
                    + "(lock released, tree committed, tentacle finished or abandoned). Idempotent: clearing "
                    + "an already-cleared or unknown key succeeds with cleared=false. History is kept.")
    public BroadcastClearResult clearBroadcast(
            @ToolParam(description = "Source client: claude, codex, or manual.") String source,
            @ToolParam(description = "Client session id or stable grouping key for your run.") String clientSessionId,
            @ToolParam(description = "Repo path the broadcast was set for (your working directory).") String repo,
            @ToolParam(description = "The broadcast key to clear.") String key,
            @ToolParam(required = false, description = "Why it ended, e.g. 'merged', 'abandoned', 'lock released'.")
                    String reason) {
        return broadcasts.clear(new BroadcastClear(source, clientSessionId, repo, key, reason));
    }

    @Tool(
            description = "List live broadcasts for a project, or across every project with allProjects=true. "
                    + "staleOnly=true returns open tentacles that need attention: past followUpAt, lapsed while "
                    + "still open, or untouched for staleAfterHours (default 72), longest-neglected first.")
    public BroadcastListResponse listBroadcasts(
            @ToolParam(
                            required = false,
                            description = "Project path or registered alias. Required unless allProjects=true.")
                    String project,
            @ToolParam(required = false, description = "Filter to hazard, invariant, or tentacle.") String kind,
            @ToolParam(required = false, description = "true = only stale tentacles.") Boolean staleOnly,
            @ToolParam(required = false, description = "Age threshold for staleOnly. Omit for 72.")
                    Integer staleAfterHours,
            @ToolParam(required = false, description = "true = every project.") Boolean allProjects,
            @ToolParam(required = false, description = "true = include cleared history and expired hazards/invariants.")
                    Boolean includeCleared,
            @ToolParam(required = false, description = "Maximum broadcasts to return. Omit for 50, max 200.")
                    Integer limit) {
        return broadcasts.list(
                new BroadcastListQuery(project, kind, staleOnly, staleAfterHours, allProjects, includeCleared, limit));
    }

    @Tool(description = "Recall an idea and the evidence that supports or refutes it across every revision.")
    public IdeaDetail recallIdea(
            @ToolParam(description = "Stable idea key from captureIdea or GET /api/ideas.") String ideaKey) {
        return evidence.detail(ideaKey);
    }

    @Tool(description = "Capture a free-form observation or note into the local recorder.")
    public IngestResponse captureObservation(
            @ToolParam(description = "Source client: claude, codex, or manual.") String source,
            @ToolParam(description = "Client session id or stable grouping key.") String clientSessionId,
            @ToolParam(description = "Repo path this note is about, if any.") String repo,
            @ToolParam(description = "Text to capture.") String text) {
        return captureOperations.captureObservation(source, clientSessionId, repo, text);
    }
}
