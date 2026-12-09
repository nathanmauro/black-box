package dev.nathan.sbaagentic.recording;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.memory.MemoryEventReader;
import dev.nathan.sbaagentic.project.ProjectAliasRequest;
import dev.nathan.sbaagentic.project.internal.application.ProjectAliasService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;

/**
 * Proves the SQLite search path honours {@code field:value} facets without Elasticsearch, while
 * leaving plain free-text search behaviour unchanged.
 */
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        properties = {
            // A temp file DB takes the production WAL + busy_timeout path; cache=shared
            // memory throws SQLITE_LOCKED on writer collisions, ignoring busy_timeout.
            "sba.local-ai.enabled=false",
            "sba.summary.backend=local",
            "sba.elasticsearch.enabled=false",
            "sba.memory.embedding.enabled=false"
        })
class EventSearchFacetTest {

    @Autowired
    EventRecorder ingestService;

    @Autowired
    MemoryEventReader repository;

    @Autowired
    ProjectAliasService projectAliasService;

    private String seedDecisionFromCodex() {

        return ingestService
                .ingest(new EventIngestRequest(
                        "codex",
                        "facet-codex",
                        "turn-1",
                        "Decision",
                        "assistant",
                        "Use SolidJS for the UI rewrite.",
                        "/tmp/sba-agentic",
                        null,
                        null,
                        null,
                        Map.of("title", "Stack decision"),
                        Instant.parse("2026-06-16T12:00:00Z")))
                .eventId();
    }

    private String seedToolFromClaude() {

        return ingestService
                .ingest(new EventIngestRequest(
                        "claude",
                        "facet-claude",
                        "turn-1",
                        "PostToolUse",
                        "assistant",
                        "Edited app.js for the UI rewrite.",
                        "/tmp/sba-agentic",
                        "Edit",
                        null,
                        null,
                        Map.of("title", "Edit app.js"),
                        Instant.parse("2026-06-16T12:01:00Z")))
                .eventId();
    }

    @Test
    void sourceFacetFiltersToOneAgent() {
        String codexId = seedDecisionFromCodex();
        String claudeId = seedToolFromClaude();

        List<String> ids = repository.searchEvents("source:codex", 50).stream()
                .map(AgentEvent::id)
                .toList();
        assertThat(ids).contains(codexId).doesNotContain(claudeId);
    }

    @Test
    void kindFacetFiltersToEventType() {
        String codexId = seedDecisionFromCodex();
        String claudeId = seedToolFromClaude();

        List<String> ids = repository.searchEvents("kind:Decision", 50).stream()
                .map(AgentEvent::id)
                .toList();
        assertThat(ids).contains(codexId).doesNotContain(claudeId);
    }

    @Test
    void facetPlusFreeTextNarrowsFurther() {
        seedDecisionFromCodex();
        String claudeId = seedToolFromClaude();

        // tool:Edit narrows to the PostToolUse event; "rewrite" free text still matches its text.
        List<String> ids = repository.searchEvents("tool:Edit rewrite", 50).stream()
                .map(AgentEvent::id)
                .toList();
        assertThat(ids).containsExactly(claudeId);
    }

    @Test
    void negativeFacetsExcludeMatchingRows() {
        String codexId = seedDecisionFromCodex();
        String claudeId = seedToolFromClaude();

        List<String> noToolNoise = repository.searchEvents("NOT kind:PostToolUse UI rewrite", 50).stream()
                .map(AgentEvent::id)
                .toList();
        assertThat(noToolNoise).contains(codexId).doesNotContain(claudeId);

        List<String> noCodex = repository.searchEvents("-source:codex rewrite", 50).stream()
                .map(AgentEvent::id)
                .toList();
        assertThat(noCodex).contains(claudeId).doesNotContain(codexId);
    }

    @Test
    void exactProjectFacetDoesNotLeakPrefixMatches() {
        String key = "exact-" + UUID.randomUUID().toString().replace("-", "");
        String source = "codex-" + key;
        String appId = seed(source, key + "-app", "Decision", "Exact search app " + key, "/tmp/" + key + "/app");
        String appOtherId = seed(
                source, key + "-app-other", "Decision", "Exact search app other " + key, "/tmp/" + key + "/app-other");

        List<String> ids =
                repository.searchEvents("source:" + source + " project_exact:/tmp/" + key + "/app", 50).stream()
                        .map(AgentEvent::id)
                        .toList();

        assertThat(ids).containsExactly(appId).doesNotContain(appOtherId);

        List<String> negated =
                repository.searchEvents("source:" + source + " -project_exact:/tmp/" + key + "/app", 50).stream()
                        .map(AgentEvent::id)
                        .toList();
        assertThat(negated).containsExactly(appOtherId).doesNotContain(appId);
    }

    @Test
    void sessionFacetScopesSearchToOneSession() {
        String key = "session-" + UUID.randomUUID().toString().replace("-", "");
        String source = "codex-" + key;
        String mineId = seed(source, key + "-mine", "Decision", "Session search mine " + key, "/tmp/" + key);
        String otherId = seed(source, key + "-other", "Decision", "Session search other " + key, "/tmp/" + key);

        List<String> ids = repository.searchEvents("session:" + key + "-mine", 50).stream()
                .map(AgentEvent::id)
                .toList();

        assertThat(ids).containsExactly(mineId).doesNotContain(otherId);
    }

    @Test
    void commaOrUnionsSourcesWithinOneFacet() {
        String key = "comma-" + UUID.randomUUID().toString().replace("-", "");
        String codexId = seed("codex-" + key, key + "-codex", "Decision", "Comma codex " + key, "/tmp/" + key);
        String claudeId = seed("claude-" + key, key + "-claude", "Decision", "Comma claude " + key, "/tmp/" + key);
        String geminiId = seed("gemini-" + key, key + "-gemini", "Decision", "Comma gemini " + key, "/tmp/" + key);

        List<String> ids = repository.searchEvents("source:codex-" + key + ",claude-" + key, 50).stream()
                .map(AgentEvent::id)
                .toList();

        assertThat(ids).containsExactlyInAnyOrder(codexId, claudeId).doesNotContain(geminiId);
    }

    @Test
    void freeTextTermsAndIndependentlyInSearch() {
        String key = UUID.randomUUID().toString().replace("-", "");
        String alpha = "alphaterm" + key;
        String bravo = "bravoterm" + key;
        String source = "codex-" + key;
        String bothId =
                seed(source, key + "-both", "Decision", "Has " + alpha + " and " + bravo + " together", "/tmp/" + key);
        String alphaOnlyId = seed(source, key + "-alpha", "Decision", "Has only " + alpha + " here", "/tmp/" + key);

        List<String> ids = repository.searchEvents("source:" + source + " " + alpha + " " + bravo, 50).stream()
                .map(AgentEvent::id)
                .toList();

        assertThat(ids).containsExactly(bothId).doesNotContain(alphaOnlyId);
    }

    @Test
    void sinceTokenBoundsSearchResults() {
        String key = "since-" + UUID.randomUUID().toString().replace("-", "");
        String source = "codex-" + key;
        String olderId = ingestService
                .ingest(new EventIngestRequest(
                        source,
                        key + "-older",
                        "turn-1",
                        "Decision",
                        "assistant",
                        "Older event " + key,
                        "/tmp/" + key,
                        null,
                        null,
                        null,
                        Map.of("title", "Older"),
                        Instant.parse("2026-06-16T12:00:00Z")))
                .eventId();
        String newerId = ingestService
                .ingest(new EventIngestRequest(
                        source,
                        key + "-newer",
                        "turn-1",
                        "Decision",
                        "assistant",
                        "Newer event " + key,
                        "/tmp/" + key,
                        null,
                        null,
                        null,
                        Map.of("title", "Newer"),
                        Instant.parse("2026-06-18T12:00:00Z")))
                .eventId();

        List<String> ids = repository.searchEvents("source:" + source + " since:2026-06-17T00:00:00Z", 50).stream()
                .map(AgentEvent::id)
                .toList();

        assertThat(ids).containsExactly(newerId).doesNotContain(olderId);
    }

    @Test
    void logicalProjectGroupFacetIncludesRegisteredAlias() {
        String key = "group-" + UUID.randomUUID().toString().replace("-", "");
        String source = "codex-" + key;
        String primary = "/tmp/" + key + "/primary";
        String alias = "/tmp/" + key + "/alias";
        String primaryId = seed(source, key + "-primary", "Decision", "Primary search event " + key, primary);
        String aliasId = seed(source, key + "-alias", "Decision", "Alias search event " + key, alias);
        projectAliasService.put(new ProjectAliasRequest(alias, primary));

        List<String> exactIds = repository.searchEvents("source:" + source + " project_exact:" + primary, 50).stream()
                .map(AgentEvent::id)
                .toList();
        List<String> groupedIds = repository
                .searchEvents(
                        "source:" + source + " project_group:" + primary, projectAliasService.scopesFor(primary), 50)
                .stream()
                .map(AgentEvent::id)
                .toList();

        assertThat(exactIds).containsExactly(primaryId).doesNotContain(aliasId);
        assertThat(groupedIds).containsExactlyInAnyOrder(aliasId, primaryId);
        projectAliasService.delete(alias);
    }

    @Test
    void plainQueryStillMatchesAcrossColumns() {
        String codexId = seedDecisionFromCodex();
        String claudeId = seedToolFromClaude();

        // No facet token: legacy substring behaviour across columns matches both by shared text.
        List<String> ids = repository.searchEvents("UI rewrite", 50).stream()
                .map(AgentEvent::id)
                .toList();
        assertThat(ids).contains(codexId, claudeId);
    }

    private String seed(String source, String clientSessionId, String eventType, String text, String cwd) {

        return ingestService
                .ingest(new EventIngestRequest(
                        source,
                        clientSessionId,
                        "turn-" + clientSessionId,
                        eventType,
                        "assistant",
                        text,
                        cwd,
                        null,
                        null,
                        null,
                        Map.of("title", "Exact project " + clientSessionId),
                        Instant.parse("2026-06-16T12:02:00Z")))
                .eventId();
    }
}
