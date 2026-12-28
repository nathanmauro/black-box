package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.memory.MemoryEventReader;
import dev.nathan.sbaagentic.memory.MemoryEventReader.RecallCandidate;
import dev.nathan.sbaagentic.memory.MemoryHit;
import dev.nathan.sbaagentic.memory.MemoryRecallOperations;
import dev.nathan.sbaagentic.memory.MemoryRecallProperties;
import dev.nathan.sbaagentic.memory.RecallRequestContext;
import dev.nathan.sbaagentic.memory.RecallResult;
import dev.nathan.sbaagentic.memory.RecalledBroadcast;
import dev.nathan.sbaagentic.memory.RecalledItem;
import dev.nathan.sbaagentic.memory.ReciprocalRankFusion;
import dev.nathan.sbaagentic.memory.internal.application.RecallTelemetry.Sample;
import dev.nathan.sbaagentic.memory.internal.application.port.MemoryVectorStore;
import dev.nathan.sbaagentic.memory.internal.application.port.MemoryVectorStore.ScoredKey;
import dev.nathan.sbaagentic.memory.internal.application.port.RankedRecallReader;
import dev.nathan.sbaagentic.memory.internal.application.port.RankedRecallReader.RecallFilter;
import dev.nathan.sbaagentic.memory.internal.application.port.TextEmbedder;
import dev.nathan.sbaagentic.memory.internal.domain.BroadcastDigest;
import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.EvidenceKind;
import dev.nathan.sbaagentic.recording.Ideas;
import dev.nathan.sbaagentic.recording.OpenLoopIds;
import dev.nathan.sbaagentic.recording.Titles;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * The write+query loop that is Black Box's reason to exist. Agents write structured <em>intent</em>
 * — decisions, handoffs, observations, projections, and ideas — into the recorder, and any later agent
 * (or a future self) reads that intent back, scoped by repo or topic and bounded in time, at runtime
 * and entirely on localhost.
 *
 * <p>Decisions and handoffs are persisted as first-class {@link AgentEvent}s so they live on the
 * same timeline as prompts and tool calls; their structure rides in the event metadata, and
 * {@link #recall} projects that metadata back into the typed {@link RecalledItem} an agent needs.
 * The event log is the source of truth; recall is a projection over it.
 */
@Service
public class ContextService implements MemoryRecallOperations {

    public static final String KIND_DECISION = "decision";
    public static final String KIND_HANDOFF = "handoff";
    public static final String KIND_OBSERVATION = "observation";
    public static final String KIND_PROJECTION = "projection";
    public static final String KIND_IDEA = Ideas.KIND;
    public static final String KIND_EVIDENCE = EvidenceKind.KIND;

    private static final Map<String, String> EVENT_TYPE_BY_KIND = Map.of(
            KIND_DECISION, "Decision",
            KIND_HANDOFF, "Handoff",
            KIND_OBSERVATION, "Observation",
            KIND_PROJECTION, "Projection",
            KIND_IDEA, Ideas.EVENT_TYPE,
            KIND_EVIDENCE, EvidenceKind.EVENT_TYPE);

    private static final List<String> DEFAULT_RECALL_KINDS = List.of(KIND_DECISION, KIND_HANDOFF);
    private static final int DEFAULT_WITHIN_HOURS = 168;
    private static final int MAX_WITHIN_HOURS = 24 * 365;
    private static final int RECALL_LIMIT = 50;
    private static final int DEFAULT_RECALL_ITEMS = 10;
    private static final String VECTOR_EVENT_PREFIX = "event:";

    private static final Logger log = LoggerFactory.getLogger(ContextService.class);

    private final MemoryEventReader repository;
    private final TextEmbedder embedder;
    private final MemoryVectorStore vectorStore;
    private final MemoryRecallProperties recallProperties;
    private final RecallTelemetry telemetry;
    private final dev.nathan.sbaagentic.recording.ProjectScopeResolver projects;
    private final RecallBroadcastSource broadcasts;

    public ContextService(
            MemoryEventReader repository,
            TextEmbedder embedder,
            MemoryVectorStore vectorStore,
            MemoryRecallProperties recallProperties) {
        this(repository, embedder, vectorStore, recallProperties, RecallTelemetry.noop());
    }

    public ContextService(
            MemoryEventReader repository,
            TextEmbedder embedder,
            MemoryVectorStore vectorStore,
            MemoryRecallProperties recallProperties,
            RecallTelemetry telemetry) {
        this(repository, embedder, vectorStore, recallProperties, telemetry, scope -> List.of(scope));
    }

    public ContextService(
            MemoryEventReader repository,
            TextEmbedder embedder,
            MemoryVectorStore vectorStore,
            MemoryRecallProperties recallProperties,
            RecallTelemetry telemetry,
            dev.nathan.sbaagentic.recording.ProjectScopeResolver projects) {
        this(repository, embedder, vectorStore, recallProperties, telemetry, projects, RecallBroadcastSource.none());
    }

    @Autowired
    public ContextService(
            MemoryEventReader repository,
            TextEmbedder embedder,
            MemoryVectorStore vectorStore,
            MemoryRecallProperties recallProperties,
            RecallTelemetry telemetry,
            dev.nathan.sbaagentic.recording.ProjectScopeResolver projects,
            RecallBroadcastSource broadcasts) {
        this.projects = projects;
        this.broadcasts = broadcasts;
        this.repository = repository;
        this.embedder = embedder;
        this.vectorStore = vectorStore;
        this.recallProperties = recallProperties;
        this.telemetry = telemetry;
    }

    /**
     * Reads prior intent back out. {@code scope} is matched against both the session's working
     * directory (repo) and the captured text, so an agent can recall by where it is working or by
     * what it is working on. A blank scope returns the most recent intent across all repos.
     */
    @Override
    public RecallResult recall(String scope, int withinHours, List<String> kinds, Integer limit) {
        return recall(scope, null, null, withinHours, kinds, limit, false);
    }

    @Override
    public RecallResult recall(
            String scope,
            String project,
            String query,
            int withinHours,
            List<String> kinds,
            Integer limit,
            boolean includeSuperseded,
            boolean includeSubfolders) {
        if (includeSubfolders && (project == null || project.isBlank() || (query != null && !query.isBlank()))) {
            throw new IllegalArgumentException("includeSubfolders requires a project and an empty query.");
        }
        boolean explicit = project != null || query != null;
        if (explicit && scope != null && !scope.isBlank()) {
            throw new IllegalArgumentException("Use project/query or legacy scope, not both.");
        }
        List<String> projectScopes = project == null || project.isBlank() ? null : projects.scopesFor(project.strip());
        var filter = new RecallFilter(projectScopes, includeSuperseded, includeSubfolders);
        String effectiveQuery = explicit ? query : scope;
        RecallResult result;
        if (RecallRequestContext.current() == null) {
            try (var ignored = RecallRequestContext.open("internal", null, null, null)) {
                result = measuredRecall(effectiveQuery, withinHours, kinds, limit, filter, explicit);
            }
        } else {
            result = measuredRecall(effectiveQuery, withinHours, kinds, limit, filter, explicit);
        }

        return withBroadcasts(result, broadcastScopes(projectScopes, explicit ? null : scope));
    }

    /**
     * Broadcasts attach only when recall resolved to a project: an explicit {@code project}, or a
     * legacy scope that is an absolute path. A topic query has no project, so it gets none.
     */
    private List<String> broadcastScopes(List<String> projectScopes, String legacyScope) {
        if (projectScopes != null) {
            return projectScopes;
        }
        if (legacyScope == null || !legacyScope.strip().startsWith("/")) {
            return List.of();
        }

        return projects.scopesFor(legacyScope.strip());
    }

    /** A broken broadcast read must never cost the caller its recall. */
    private RecallResult withBroadcasts(RecallResult result, List<String> scopes) {
        if (result == null || scopes == null || scopes.isEmpty()) {
            return result;
        }
        try {
            BroadcastDigest digest = broadcasts.digestFor(scopes);
            List<RecalledBroadcast> attached =
                    digest.items().stream().map(RecalledBroadcast::of).toList();

            return result.withBroadcasts(attached, digest.omitted());
        } catch (RuntimeException ex) {
            log.warn("Recall returned without broadcasts: {}", ex.toString());

            return result;
        }
    }

    private RecallResult measuredRecall(
            String scope, int withinHours, List<String> kinds, Integer limit, RecallFilter filter, boolean explicit) {
        String category =
                scope == null || scope.isBlank() ? "blank" : !explicit && pathOrIdScope(scope) ? "path_or_id" : "topic";
        Sample sample = new Sample(RecallRequestContext.current(), category);
        sample.relevanceFloor = recallProperties.getRelevanceFloor();
        try {
            RecallResult result = recall(scope, withinHours, kinds, limit, sample, filter, explicit);
            sample.outcome = "success";
            sample.resultCount = result.count();

            return result;
        } catch (RuntimeException ex) {
            sample.errorCategory = "recall_error";
            throw ex;
        } finally {
            sample.durationNanos = System.nanoTime() - sample.started;
            try {
                telemetry.complete(sample);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private RecallResult recall(
            String scope,
            int withinHours,
            List<String> kinds,
            Integer limit,
            Sample sample,
            RecallFilter filter,
            boolean explicit) {
        List<String> projectScopes = filter.projectScopes();
        boolean includeSuperseded = filter.includeSuperseded();
        int resolvedLimit = limit == null || limit <= 0 ? DEFAULT_RECALL_ITEMS : Math.min(limit, RECALL_LIMIT);
        List<String> resolvedKinds = resolveKinds(kinds);
        List<String> eventTypes =
                resolvedKinds.stream().map(EVENT_TYPE_BY_KIND::get).toList();
        int hours = withinHours <= 0 ? DEFAULT_WITHIN_HOURS : Math.min(withinHours, MAX_WITHIN_HOURS);
        Instant since = Instant.now().minus(hours, ChronoUnit.HOURS);
        String trimmedScope = scope == null ? null : scope.strip();
        String scopeLike = (trimmedScope == null || trimmedScope.isEmpty())
                ? null
                : "%"
                        + (explicit
                                ? escapeLike(trimmedScope.toLowerCase(Locale.ROOT))
                                : trimmedScope.toLowerCase(Locale.ROOT))
                        + "%";

        RankedRecallReader ranked = explicit && repository instanceof RankedRecallReader reader ? reader : null;
        if (filter.includeSubfolders() && ranked == null) {
            throw new UnsupportedOperationException("This reader does not support subfolder history.");
        }
        long lexicalStarted = System.nanoTime();
        Map<String, AgentEvent> eventsById = new LinkedHashMap<>();
        List<MemoryHit> lexicalHits;
        try {
            if (ranked != null) {
                lexicalHits = ranked.lexicalRecallIds(eventTypes, scopeLike, since, RECALL_LIMIT, filter).stream()
                        .map(id -> rankHit(id, 0.0))
                        .toList();
            } else {
                List<AgentEvent> lexicalEvents = explicit || includeSuperseded
                        ? repository.recallFiltered(
                                eventTypes, scopeLike, since, RECALL_LIMIT, projectScopes, explicit, includeSuperseded)
                        : repository.recall(eventTypes, scopeLike, since, RECALL_LIMIT);
                lexicalHits = lexicalEvents.stream()
                        .peek(event -> eventsById.putIfAbsent(event.id(), event))
                        .map(event -> toMemoryHit(event, 0.0))
                        .toList();
            }
            sample.lexicalCandidates = lexicalHits.size();
        } finally {
            sample.lexicalNanos = System.nanoTime() - lexicalStarted;
        }

        SemanticRecall semantic = semanticRecall(
                trimmedScope,
                eventTypes,
                since,
                eventsById,
                sample,
                projectScopes,
                explicit,
                includeSuperseded,
                ranked);
        Set<String> literalIds = lexicalHits.stream().map(MemoryHit::id).collect(Collectors.toSet());
        if (!semantic.available()) {
            lexicalHits = withWordMatches(
                    lexicalHits,
                    trimmedScope,
                    eventTypes,
                    since,
                    eventsById,
                    sample,
                    projectScopes,
                    explicit,
                    includeSuperseded);
        }
        List<MemoryHit> rankedHits = semantic.available()
                ? ReciprocalRankFusion.fuse(lexicalHits, semantic.hits(), RECALL_LIMIT)
                : ReciprocalRankFusion.fuse(lexicalHits, List.of(), RECALL_LIMIT);
        String mode = semantic.available() ? "hybrid" : "lexical";
        sample.mode = mode;

        // Fusion still ranks the full RECALL_LIMIT candidate pool; only the returned page is
        // bounded. Narrowing the pool instead would change which items win, not just how many.
        if (ranked != null && !rankedHits.isEmpty()) {
            List<String> ids = rankedHits.stream().map(MemoryHit::id).toList();
            for (AgentEvent event : ranked.recallPageEvents(ids, resolvedLimit, eventTypes, since, filter)) {
                eventsById.put(event.id(), event);
            }
        }
        List<MemoryHit> returnedHits = rankedHits.stream()
                .filter(hit -> eventsById.containsKey(hit.id()))
                .limit(resolvedLimit)
                .toList();
        var semanticIds = semantic.hits().stream().map(MemoryHit::id).collect(java.util.stream.Collectors.toSet());
        sample.semanticReturned = (int) returnedHits.stream()
                .filter(hit -> semanticIds.contains(hit.id()))
                .count();
        Map<String, Double> cosineByEventId =
                semantic.available() ? cosineScores(returnedHits, semantic, sample) : Map.of();
        Map<String, MemoryEventReader.DecisionRelation> relations = repository.decisionRelations(
                returnedHits.stream().map(MemoryHit::id).toList());
        List<RecalledItem> items = returnedHits.stream()
                .map(hit -> toRecalledItem(
                        eventsById.get(hit.id()),
                        cosineByEventId.get(hit.id()),
                        relations.get(hit.id()),
                        semantic.available() || literalIds.contains(hit.id()) ? null : RecalledItem.MATCHED_BY_WORDS))
                .filter(Objects::nonNull)
                .toList();

        return new RecallResult(trimmedScope, hours, resolvedKinds, items.size(), items, mode);
    }

    /**
     * Without a model a question almost never appears in a note verbatim, so notes that share its
     * words follow the literal hits. Hybrid recall skips this: there the relevance floor decides
     * what counts as an answer, and a word match has no cosine to be judged by.
     */
    private List<MemoryHit> withWordMatches(
            List<MemoryHit> literalHits,
            String query,
            List<String> eventTypes,
            Instant since,
            Map<String, AgentEvent> eventsById,
            Sample sample,
            List<String> projectScopes,
            boolean explicit,
            boolean includeSuperseded) {
        // A legacy scope of one word is usually a repo name, which is a location rather than a topic.
        boolean location = !explicit && (query == null || pathOrIdScope(query) || !query.contains(" "));
        if (location || !(repository instanceof RankedRecallReader reader)) {
            return literalHits;
        }
        WordRecall words = WordRecall.of(query);
        if (words.isEmpty() || literalHits.size() >= RECALL_LIMIT) {
            return literalHits;
        }

        long started = System.nanoTime();
        try {
            Set<String> eligible =
                    new HashSet<>(reader.eligibleRecallIds(eventTypes, since, projectScopes, includeSuperseded));
            if (eligible.isEmpty()) {
                return literalHits;
            }
            // How rare a word is comes from the project's whole history, not the requested window.
            List<String> allTypes = List.copyOf(EVENT_TYPE_BY_KIND.values());
            WordRecall.Ranking ranking = words.new Ranking(eligible);
            reader.scanRecallTexts(allTypes, Instant.EPOCH, projectScopes, true, ranking::add);
            if (projectScopes != null && ranking.size() < WordRecall.MIN_BACKGROUND) {
                ranking = words.new Ranking(eligible);
                reader.scanRecallTexts(allTypes, Instant.EPOCH, null, true, ranking::add);
            }

            List<String> wordIds = ranking.results(RECALL_LIMIT);
            if (!explicit) {
                reader.recallPageEvents(
                                wordIds,
                                RECALL_LIMIT,
                                eventTypes,
                                since,
                                new RecallFilter(projectScopes, includeSuperseded, false))
                        .forEach(event -> eventsById.putIfAbsent(event.id(), event));
            }
            Set<String> ids = new LinkedHashSet<>();
            literalHits.forEach(hit -> ids.add(hit.id()));
            ids.addAll(wordIds);
            sample.lexicalCandidates = Math.min(RECALL_LIMIT, ids.size());

            return ids.stream().limit(RECALL_LIMIT).map(id -> rankHit(id, 0.0)).toList();
        } finally {
            sample.lexicalNanos += System.nanoTime() - started;
        }
    }

    private SemanticRecall semanticRecall(
            String trimmedScope,
            List<String> eventTypes,
            Instant since,
            Map<String, AgentEvent> eventsById,
            Sample sample,
            List<String> projectScopes,
            boolean explicit,
            boolean includeSuperseded,
            RankedRecallReader ranked) {
        if (trimmedScope == null || trimmedScope.isBlank()) {
            sample.fallbackReason = "blank_scope";

            return SemanticRecall.unavailable();
        }
        // Location/id requests preserve lexical recency ordering rather than embedding a location.
        if (!explicit && pathOrIdScope(trimmedScope)) {
            sample.fallbackReason = "path_or_id_scope";

            return SemanticRecall.unavailable();
        }
        sample.semanticAttempted = true;
        long started = System.nanoTime();
        try {
            if (!embedder.available()) {
                sample.embeddingProbeOutcome = "unavailable";
                sample.fallbackReason = "embedding_unavailable";

                return SemanticRecall.unavailable();
            }
            sample.embeddingProbeOutcome = "success";
        } catch (RuntimeException ex) {
            sample.embeddingProbeOutcome = "error";
            sample.fallbackReason = "embedding_error";

            return SemanticRecall.unavailable();
        } finally {
            sample.embeddingProbeNanos = System.nanoTime() - started;
        }

        Map<String, RecallCandidate> candidatesByKey = Map.of();
        Predicate<String> keyFilter;
        try {
            if (ranked != null) {
                // The vector store ranks every eligible ID, including older nonlexical matches.
                var keys = new HashSet<String>();
                for (String id : ranked.eligibleRecallIds(eventTypes, since, projectScopes, includeSuperseded)) {
                    if (id != null) keys.add(eventVectorKey(id));
                }
                sample.semanticCandidates = keys.size();
                keyFilter = keys::contains;
            } else {
                candidatesByKey = semanticCandidates(
                        eventTypes, since, projectScopes, explicit || includeSuperseded, includeSuperseded);
                sample.semanticCandidates = candidatesByKey.size();
                keyFilter = explicit ? candidatesByKey::containsKey : semanticKeyFilter(candidatesByKey, trimmedScope);
            }
        } catch (RuntimeException ex) {
            sample.fallbackReason = "candidates_error";

            return SemanticRecall.unavailable();
        }

        EmbeddingVector query;
        started = System.nanoTime();
        try {
            query = embedder.embedQuery(trimmedScope);
            sample.embeddingOutcome = "success";
        } catch (RuntimeException ex) {
            sample.embeddingOutcome = "error";
            sample.fallbackReason = "embedding_error";

            return SemanticRecall.unavailable();
        } finally {
            sample.embeddingNanos = System.nanoTime() - started;
        }

        started = System.nanoTime();
        try {
            List<ScoredKey> scoredKeys = vectorStore.knnEvents(query, RECALL_LIMIT, keyFilter);
            List<MemoryHit> hits = new ArrayList<>();
            for (ScoredKey scored : scoredKeys) {
                if (!admitsSemanticScore(scored.score())) {
                    sample.gateRejected++;
                    continue;
                }
                sample.gateAdmitted++;
                MemoryHit hit = ranked != null
                        ? explicitSemanticHit(scored, keyFilter)
                        : semanticHit(scored, candidatesByKey, eventsById);
                if (hit != null) hits.add(hit);
            }
            sample.vectorOutcome = "success";
            sample.semanticCompleted = true;
            sample.semanticContributed = !hits.isEmpty();
            sample.semanticHits = hits.size();

            return SemanticRecall.available(query, hits);
        } catch (RuntimeException ex) {
            sample.vectorOutcome = "error";
            sample.fallbackReason = "vector_error";

            return SemanticRecall.unavailable();
        } finally {
            sample.vectorNanos = System.nanoTime() - started;
        }
    }

    private boolean admitsSemanticScore(double score) {
        double floor = recallProperties.getRelevanceFloor();

        return floor <= 0.0 || score >= floor;
    }

    private Map<String, Double> cosineScores(List<MemoryHit> returnedHits, SemanticRecall semantic, Sample sample) {
        Map<String, Double> scores = new LinkedHashMap<>();
        for (MemoryHit hit : semantic.hits()) {
            if (hit != null && hit.id() != null) {
                scores.put(hit.id(), hit.score());
            }
        }

        List<String> unscoredKeys = returnedHits.stream()
                .map(MemoryHit::id)
                .filter(Objects::nonNull)
                .filter(id -> !scores.containsKey(id))
                .map(ContextService::eventVectorKey)
                .toList();
        if (unscoredKeys.isEmpty()) {
            return scores;
        }

        long started = System.nanoTime();
        try {
            Map<String, EmbeddingVector> vectors = vectorStore.fetchVectors(
                    unscoredKeys, semantic.query().model(), semantic.query().values().length);
            for (MemoryHit hit : returnedHits) {
                if (hit == null || hit.id() == null || scores.containsKey(hit.id())) {
                    continue;
                }
                EmbeddingVector vector = vectors.get(eventVectorKey(hit.id()));
                if (vector != null) {
                    scores.put(hit.id(), semantic.query().cosineSimilarity(vector));
                }
            }
            sample.vectorFetchOutcome = "success";
        } catch (RuntimeException ex) {
            // Optional score enrichment must not discard an already ranked, valid recall page.
            sample.vectorFetchOutcome = "error";
        } finally {
            sample.vectorFetchNanos = System.nanoTime() - started;
        }

        return scores;
    }

    private Map<String, RecallCandidate> semanticCandidates(
            List<String> eventTypes,
            Instant since,
            List<String> projectScopes,
            boolean filtered,
            boolean includeSuperseded) {
        Map<String, RecallCandidate> candidates = new LinkedHashMap<>();
        List<RecallCandidate> source = filtered
                ? repository.recallCandidatesFiltered(eventTypes, since, projectScopes, includeSuperseded)
                : repository.recallCandidates(eventTypes, since);
        for (RecallCandidate candidate : source) {
            if (candidate.event() != null && candidate.event().id() != null) {
                candidates.put(eventVectorKey(candidate.event().id()), candidate);
            }
        }

        return candidates;
    }

    private static Predicate<String> semanticKeyFilter(
            Map<String, RecallCandidate> candidatesByKey, String trimmedScope) {
        String scopeNeedle = trimmedScope == null ? "" : trimmedScope.toLowerCase(Locale.ROOT);
        boolean anchoredScope = anchoredScope(candidatesByKey, trimmedScope, scopeNeedle);

        return key -> {
            RecallCandidate candidate = candidatesByKey.get(key);
            if (candidate == null) {
                return false;
            }

            return !anchoredScope || literalScopeMatches(candidate, scopeNeedle);
        };
    }

    private static boolean anchoredScope(
            Map<String, RecallCandidate> candidatesByKey, String trimmedScope, String scopeNeedle) {
        if (trimmedScope == null || trimmedScope.isBlank()) {
            return false;
        }
        if (pathOrIdScope(trimmedScope)) {
            return true;
        }

        return candidatesByKey.values().stream().anyMatch(candidate -> literalScopeMatches(candidate, scopeNeedle));
    }

    private static boolean pathOrIdScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return false;
        }
        String stripped = scope.strip();

        return stripped.contains("/") || stripped.matches("[0-9a-fA-F-]{32,}");
    }

    private static boolean literalScopeMatches(RecallCandidate candidate, String scopeNeedle) {
        AgentEvent event = candidate.event();
        if (event == null) {
            return false;
        }

        return containsIgnoreCase(event.id(), scopeNeedle)
                || containsIgnoreCase(candidate.cwd(), scopeNeedle)
                || containsIgnoreCase(
                        str(event.metadata() == null ? null : event.metadata().get("repo")), scopeNeedle)
                || containsIgnoreCase(event.text(), scopeNeedle);
    }

    private static boolean containsIgnoreCase(String value, String lowerNeedle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    private static MemoryHit explicitSemanticHit(ScoredKey scored, Predicate<String> eligible) {
        if (!eligible.test(scored.key())) return null;

        return rankHit(scored.key().substring(VECTOR_EVENT_PREFIX.length()), scored.score());
    }

    /** Fusion consumes only the identity and rank. Explicit recall hydrates the returned page once. */
    private static MemoryHit rankHit(String id, double score) {
        return new MemoryHit(id, score, null, null, null, null, null, null, null, null);
    }

    private static MemoryHit semanticHit(
            ScoredKey scored, Map<String, RecallCandidate> candidatesByKey, Map<String, AgentEvent> eventsById) {
        RecallCandidate candidate = candidatesByKey.get(scored.key());
        if (candidate == null || candidate.event() == null) {
            return null;
        }
        eventsById.putIfAbsent(candidate.event().id(), candidate.event());

        return toMemoryHit(candidate.event(), scored.score());
    }

    private static List<String> resolveKinds(List<String> kinds) {
        if (kinds == null || kinds.isEmpty()) {
            return DEFAULT_RECALL_KINDS;
        }
        List<String> resolved = new ArrayList<>();
        for (String kind : kinds) {
            if (kind == null) {
                continue;
            }
            String normalized = kind.strip().toLowerCase(Locale.ROOT);
            if (EVENT_TYPE_BY_KIND.containsKey(normalized) && !resolved.contains(normalized)) {
                resolved.add(normalized);
            }
        }

        return resolved.isEmpty() ? DEFAULT_RECALL_KINDS : resolved;
    }

    private static RecalledItem toRecalledItem(
            AgentEvent event, Double score, MemoryEventReader.DecisionRelation relation, String match) {
        if (event == null) {
            return null;
        }
        Map<String, Object> meta = event.metadata() == null ? Map.of() : event.metadata();
        String kind = str(meta.get("kind"));
        if (kind == null) {
            kind = event.eventType() == null
                    ? KIND_OBSERVATION
                    : event.eventType().toLowerCase(Locale.ROOT);
        }
        String headline =
                switch (kind) {
                    case KIND_DECISION -> firstNonBlank(str(meta.get("decision")), Titles.firstLine(event.text()));
                    case KIND_HANDOFF -> firstNonBlank(str(meta.get("contextSummary")), Titles.firstLine(event.text()));
                    case KIND_PROJECTION ->
                        firstNonBlank(
                                firstPathTitle(meta.get("paths")),
                                firstNonBlank(str(meta.get("basis")), Titles.firstLine(event.text())));
                    case KIND_IDEA -> firstNonBlank(str(meta.get("title")), Titles.firstLine(event.text()));
                    case KIND_EVIDENCE -> firstNonBlank(str(meta.get("claim")), Titles.firstLine(event.text()));
                    default -> firstNonBlank(Titles.firstLine(event.text()), event.eventType());
                };
        String rationale =
                switch (kind) {
                    case KIND_PROJECTION -> str(meta.get("basis"));
                    case KIND_IDEA -> str(meta.get("oneLiner"));
                    case KIND_EVIDENCE -> str(meta.get("excerpt"));
                    default -> str(meta.get("rationale"));
                };
        String nextAction = KIND_IDEA.equals(kind) ? str(meta.get("resumeStep")) : str(meta.get("nextAction"));
        Double confidence = KIND_PROJECTION.equals(kind)
                ? firstPathConfidence(meta.get("paths"))
                : asDouble(meta.get("confidence"));

        return new RecalledItem(
                event.id(),
                event.sessionId(),
                kind,
                event.source(),
                event.clientSessionId(),
                str(meta.get("repo")),
                event.observedAt(),
                headline,
                rationale,
                asStringList(meta.get("alternatives")),
                confidence,
                asStringList(meta.get("openLoops")),
                nextAction,
                str(meta.get("toAgent")),
                score,
                relation == null ? null : relation.supersedesEventId(),
                relation == null ? null : relation.supersededByEventId(),
                KIND_OBSERVATION.equals(kind) || KIND_PROJECTION.equals(kind) || KIND_EVIDENCE.equals(kind)
                        ? event.text()
                        : null,
                match,
                KIND_HANDOFF.equals(kind) ? openLoopIds(event, meta) : null,
                KIND_HANDOFF.equals(kind) ? replaces(meta) : null);
    }

    /** What a handoff replaced, as recorded; {@code null}, never empty, when it recorded nothing. */
    private static List<String> replaces(Map<String, Object> meta) {
        if (!(meta.get("replaces") instanceof List<?> recorded)) {
            return null;
        }

        return recorded.stream().filter(Objects::nonNull).map(String::valueOf).toList();
    }

    /** One id per open loop of a handoff, or nothing when it has no open loops. */
    private static List<String> openLoopIds(AgentEvent event, Map<String, Object> meta) {
        List<String> loops = asStringList(meta.get("openLoops"));

        return loops == null ? null : OpenLoopIds.of(event.id(), meta, loops);
    }

    private static MemoryHit toMemoryHit(AgentEvent event, double score) {
        Map<String, Object> meta = event.metadata() == null ? Map.of() : event.metadata();
        String kind = str(meta.get("kind"));
        if (kind == null) {
            kind = event.eventType() == null
                    ? KIND_OBSERVATION
                    : event.eventType().toLowerCase(Locale.ROOT);
        }
        String headline =
                switch (kind) {
                    case KIND_DECISION -> firstNonBlank(str(meta.get("decision")), Titles.firstLine(event.text()));
                    case KIND_HANDOFF -> firstNonBlank(str(meta.get("contextSummary")), Titles.firstLine(event.text()));
                    case KIND_PROJECTION ->
                        firstNonBlank(
                                firstPathTitle(meta.get("paths")),
                                firstNonBlank(str(meta.get("basis")), Titles.firstLine(event.text())));
                    case KIND_IDEA -> firstNonBlank(str(meta.get("title")), Titles.firstLine(event.text()));
                    case KIND_EVIDENCE -> firstNonBlank(str(meta.get("claim")), Titles.firstLine(event.text()));
                    default -> firstNonBlank(Titles.firstLine(event.text()), event.eventType());
                };

        return new MemoryHit(
                event.id(),
                score,
                headline,
                event.source(),
                str(meta.get("repo")),
                event.sessionId(),
                event.clientSessionId(),
                event.observedAt() == null ? null : event.observedAt().toString(),
                event.text(),
                Titles.firstLine(event.text()));
    }

    private static String eventVectorKey(String eventId) {
        return VECTOR_EVENT_PREFIX + eventId;
    }

    private static String firstNonBlank(String first, String second) {
        return notBlank(first) ? first : second;
    }

    private static String firstPathTitle(Object value) {
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    String title = str(map.get("title"));
                    if (notBlank(title)) {
                        return title;
                    }
                }
            }
        }

        return null;
    }

    private static Double firstPathConfidence(Object value) {
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map && notBlank(str(map.get("title")))) {
                    return asDouble(map.get("confidence"));
                }
            }
        }

        return null;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Double asDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Double.parseDouble(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        return null;
    }

    private static List<String> asStringList(Object value) {
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object element : list) {
                if (element != null) {
                    out.add(String.valueOf(element));
                }
            }

            return out.isEmpty() ? null : out;
        }

        return null;
    }

    private record SemanticRecall(boolean available, EmbeddingVector query, List<MemoryHit> hits) {

        private static SemanticRecall available(EmbeddingVector query, List<MemoryHit> hits) {
            return new SemanticRecall(true, query, hits);
        }

        private static SemanticRecall unavailable() {
            return new SemanticRecall(false, null, List.of());
        }
    }
}
