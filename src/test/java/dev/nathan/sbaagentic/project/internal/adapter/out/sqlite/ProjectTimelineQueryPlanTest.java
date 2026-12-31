package dev.nathan.sbaagentic.project.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.project.ProjectTimelineBlock;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore.CountedSession;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore.StorylineSlice;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore.TimelineSlice;
import dev.nathan.sbaagentic.project.internal.domain.ProjectTimelineCursor;
import dev.nathan.sbaagentic.query.SqlInstant;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;

@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        properties = {
            "sba.local-ai.enabled=false",
            "sba.summary.backend=local",
            "sba.ask.embedding-enabled=false",
            "sba.memory.embedding.enabled=false"
        })
class ProjectTimelineQueryPlanTest {

    private static final String OLD_STORYLINE_PREDICATE = """
            (
              lower(coalesce(e.event_type, '')) IN ('decision', 'handoff')
              OR lower(coalesce(e.metadata_json, '')) LIKE '%"kind":"decision"%'
              OR lower(coalesce(e.metadata_json, '')) LIKE '%"kind":"handoff"%'
              OR (lower(coalesce(e.role, '')) = 'assistant' AND trim(coalesce(e.text, '')) <> '')
              OR e.tool_name IS NOT NULL
              OR lower(coalesce(e.event_type, '')) LIKE '%tool%'
              OR lower(coalesce(e.event_type, '')) LIKE '%error%'
              OR lower(coalesce(e.event_type, '')) LIKE '%fail%'
            )
            """;

    /** Opcodes that read a table row; a DeferredSeek alone does not. */
    private static final Set<String> ROW_READS = Set.of("Column", "Rowid", "SeekRowid", "NotExists", "FinishSeek");

    private static final String TIE = "2026-08-06T00:00:00Z";

    private static final String ROOT = "/tmp/black-box-timeline-plan-root";
    private static final String ALIAS_ONE = "/tmp/black-box-timeline-plan-alias-one";
    private static final String ALIAS_TWO = "/tmp/black-box-timeline-plan-alias-two";
    private static final String OTHER = "/tmp/black-box-timeline-plan-other";
    private static final String ROOT_SESSION = "timeline-plan-root";
    private static final String ALIAS_ONE_SESSION = "timeline-plan-alias-one";
    private static final String ALIAS_TWO_SESSION = "timeline-plan-alias-two";
    private static final String OTHER_SESSION = "timeline-plan-other";

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    ProjectRepository repository;

    @BeforeEach
    void seedTimelineProjects() {
        jdbcTemplate.update("DELETE FROM session_meld_inputs");
        jdbcTemplate.update("DELETE FROM session_melds");
        jdbcTemplate.update("DELETE FROM agent_events");
        jdbcTemplate.update("DELETE FROM agent_sessions");
        jdbcTemplate.update("DELETE FROM project_aliases");
        jdbcTemplate.update("UPDATE project_alias_state SET revision = revision + 1 WHERE id = 1");

        insertSession(ROOT_SESSION, "Root timeline session", ROOT, 15);
        insertSession(ALIAS_ONE_SESSION, "Alias one timeline session", ALIAS_ONE, 1);
        insertSession(ALIAS_TWO_SESSION, "Alias two timeline session", ALIAS_TWO, 1);
        insertSession(OTHER_SESSION, "Other timeline session", OTHER, 1);
        insertAlias("timeline-plan-alias-one", ALIAS_ONE);
        insertAlias("timeline-plan-alias-two", ALIAS_TWO);

        insertEvent("typed-decision", ROOT_SESSION, "dEcIsIoN", null, null, null, null, "2026-08-05T10:00:00Z");
        insertEvent(
                "metadata-decision",
                ROOT_SESSION,
                "UserPromptSubmit",
                "user",
                null,
                null,
                "{\"KiNd\":\"DeCiSiOn\"}",
                "2026-08-05T10:01:00Z");
        insertEvent(
                "assistant-text",
                ROOT_SESSION,
                "AssistantMessage",
                "AsSiStAnT",
                "Implemented the indexed timeline query",
                null,
                null,
                "2026-08-05T10:02:00Z");
        insertEvent(
                "assistant-whitespace",
                ROOT_SESSION,
                "Unknown",
                "assistant",
                "   ",
                null,
                null,
                "2026-08-05T10:03:00Z");
        insertEvent(
                "assistant-empty",
                ROOT_SESSION,
                "AssistantMessage",
                "assistant",
                "",
                null,
                null,
                "2026-08-05T10:04:00Z");
        insertEvent(
                "assistant-null-text",
                ROOT_SESSION,
                "AssistantMessage",
                "assistant",
                null,
                null,
                null,
                "2026-08-05T10:05:00Z");
        insertEvent(
                "large-tool-metadata",
                ROOT_SESSION,
                "PostUse",
                "user",
                null,
                "sqlite3",
                largeMetadata(),
                "2026-08-05T10:06:00Z");
        insertEvent(
                "large-metadata-noise",
                ROOT_SESSION,
                "UserPromptSubmit",
                "user",
                null,
                null,
                largeMetadata(),
                "2026-08-05T10:06:30Z");
        insertEvent("event-type-tool", ROOT_SESSION, "PreToOlUse", null, null, null, null, "2026-08-05T10:07:00Z");
        insertEvent(
                "event-type-error",
                ROOT_SESSION,
                "RuntimeErRoRReported",
                "user",
                null,
                null,
                null,
                "2026-08-05T10:08:00Z");
        insertEvent("event-type-fail", ROOT_SESSION, "HardFaIlure", "user", null, null, null, "2026-08-05T10:09:00Z");
        insertEvent(
                "metadata-handoff",
                ROOT_SESSION,
                "UserPromptSubmit",
                "user",
                null,
                null,
                "{\"KIND\":\"HaNdOfF\"}",
                "2026-08-05T10:10:00Z");
        insertEvent(
                "metadata-guard-miss-assistant",
                ROOT_SESSION,
                "AssistantMessage",
                "assistant",
                "The metadata guard must stay last",
                null,
                "{\"kind\":\"noise\"}",
                "2026-08-05T10:11:00Z");
        insertEvent(
                "metadata-guard-miss-noise",
                ROOT_SESSION,
                "UserPromptSubmit",
                "user",
                null,
                null,
                "{\"kind\":\"noise\"}",
                "2026-08-05T10:12:00Z");
        insertEvent("null-columns-noise", ROOT_SESSION, "Unknown", null, null, null, null, "2026-08-05T10:13:00Z");

        insertEvent(
                "alias-one-typed-handoff",
                ALIAS_ONE_SESSION,
                "hAnDoFf",
                null,
                null,
                null,
                null,
                "2026-08-05T10:14:00Z");
        insertEvent(
                "alias-two-metadata-handoff",
                ALIAS_TWO_SESSION,
                "UserPromptSubmit",
                "user",
                null,
                null,
                "{\"Kind\":\"HANDOFF\"}",
                "2026-08-05T10:15:00Z");
        insertEvent("other-typed-decision", OTHER_SESSION, "DeCiSiOn", null, null, null, null, "2026-08-05T10:16:00Z");

        insertMeld("root-meld", ROOT, "Root synthesis", "2026-08-05T10:06:45Z");
        insertMeld("alias-two-meld", ALIAS_TWO, "Alias synthesis", "2026-08-05T10:14:30Z");
    }

    @Test
    void shortCircuitedStorylinePredicateSelectsExactlyTheOldPredicateRows() {
        List<String> oldIds = matchingIds(OLD_STORYLINE_PREDICATE);
        List<String> shortCircuitedIds = matchingIds(ProjectRepository.STORYLINE_PREDICATE);

        assertThat(shortCircuitedIds).containsExactlyElementsOf(oldIds);
        assertThat(shortCircuitedIds)
                .containsExactly(
                        "alias-one-typed-handoff",
                        "alias-two-metadata-handoff",
                        "assistant-text",
                        "event-type-error",
                        "event-type-fail",
                        "event-type-tool",
                        "large-tool-metadata",
                        "metadata-decision",
                        "metadata-guard-miss-assistant",
                        "metadata-handoff",
                        "other-typed-decision",
                        "typed-decision");
        assertThat(shortCircuitedIds)
                .doesNotContain(
                        "assistant-whitespace",
                        "assistant-empty",
                        "assistant-null-text",
                        "large-metadata-noise",
                        "metadata-guard-miss-noise",
                        "null-columns-noise");
        assertPredicateEquivalent(0, null, null, null, null, null);
        assertPredicateEquivalent(1, null, "assistant", "Visible assistant text", null, null);
        assertThat(ProjectRepository.STORYLINE_PREDICATE)
                .containsSubsequence(
                        "WHEN lower(coalesce(e.event_type, '')) IN ('decision', 'handoff') THEN 1",
                        "WHEN lower(coalesce(e.role, '')) = 'assistant'",
                        "WHEN e.tool_name IS NOT NULL THEN 1",
                        "WHEN lower(coalesce(e.event_type, '')) LIKE '%tool%'",
                        "WHEN e.metadata_json LIKE '%\"kind\":\"%' THEN (",
                        "ELSE 0");
        assertThat(ProjectRepository.STORYLINE_PREDICATE).doesNotContain("instr(");
        assertThat(ProjectRepository.STORYLINE_PREDICATE.lastIndexOf("WHEN "))
                .isEqualTo(ProjectRepository.STORYLINE_PREDICATE.indexOf("WHEN e.metadata_json LIKE '%\"kind\":\"%'"));
    }

    @Test
    void timelineQueriesKeepOldResultsCountsOrderingPaginationJoinsAliasScopesAndIndexPlans() {
        List<ProjectTimelineBlock> fullTimeline = repository.timelineBlocks(ROOT, 50, 0);
        List<String> fullIds = ids(fullTimeline);

        assertThat(repository.countTimelineBlocks(ROOT)).isEqualTo(13);
        assertThat(fullIds)
                .containsExactly(
                        "typed-decision",
                        "metadata-decision",
                        "assistant-text",
                        "large-tool-metadata",
                        "root-meld",
                        "event-type-tool",
                        "event-type-error",
                        "event-type-fail",
                        "metadata-handoff",
                        "metadata-guard-miss-assistant",
                        "alias-one-typed-handoff",
                        "alias-two-meld",
                        "alias-two-metadata-handoff");
        assertThat(fullIds)
                .doesNotContain(
                        "assistant-whitespace",
                        "large-metadata-noise",
                        "metadata-guard-miss-noise",
                        "other-typed-decision");
        assertThat(block(fullTimeline, "typed-decision").sessionTitle()).isEqualTo("Root timeline session");
        assertThat(block(fullTimeline, "alias-one-typed-handoff").sessionTitle())
                .isEqualTo("Alias one timeline session");
        assertThat(block(fullTimeline, "root-meld").sourceType()).isEqualTo("saved_meld");

        List<String> pagedIds = Stream.of(
                        repository.timelineBlocks(ROOT, 4, 0),
                        repository.timelineBlocks(ROOT, 4, 4),
                        repository.timelineBlocks(ROOT, 4, 8),
                        repository.timelineBlocks(ROOT, 4, 12))
                .flatMap(List::stream)
                .map(ProjectTimelineBlock::id)
                .toList();
        assertThat(pagedIds).containsExactlyElementsOf(fullIds).doesNotHaveDuplicates();

        List<String> rootSessionIds = ids(repository.timelineBlocksForSession(ROOT, ROOT_SESSION, 50));
        assertThat(rootSessionIds)
                .containsExactly(
                        "typed-decision",
                        "metadata-decision",
                        "assistant-text",
                        "large-tool-metadata",
                        "event-type-tool",
                        "event-type-error",
                        "event-type-fail",
                        "metadata-handoff",
                        "metadata-guard-miss-assistant");
        assertThat(ids(repository.timelineBlocksForSession(ROOT, ALIAS_ONE_SESSION, 50)))
                .containsExactly("alias-one-typed-handoff");
        assertThat(repository.timelineBlocksForSession(ROOT, OTHER_SESSION, 50)).isEmpty();
        assertThat(repository.timelineBlocksForSession(OTHER, ROOT_SESSION, 50)).isEmpty();
        assertThat(repository.countTimelineBlocks(OTHER)).isEqualTo(1);

        List<String> keys = List.of(ROOT, ALIAS_ONE, ALIAS_TWO);
        String oldCountSql = withOldStorylinePredicate(ProjectRepository.countTimelineBlocksSql(keys));
        Long oldCount = jdbcTemplate.queryForObject(
                oldCountSql, Long.class, ROOT, ALIAS_ONE, ALIAS_TWO, ROOT, ALIAS_ONE, ALIAS_TWO);
        assertThat(oldCount).isEqualTo(repository.countTimelineBlocks(ROOT));

        String oldTimelineSql = withOldStorylinePredicate(ProjectRepository.timelineBlocksSql(keys));
        assertThat(queryIds(oldTimelineSql, ROOT, ALIAS_ONE, ALIAS_TWO, ROOT, ALIAS_ONE, ALIAS_TWO, 50, 0))
                .containsExactlyElementsOf(fullIds);

        String oldSessionSql = withOldStorylinePredicate(ProjectRepository.timelineBlocksForSessionSql(3));
        assertThat(queryIds(oldSessionSql, ROOT, ALIAS_ONE, ALIAS_TWO, ROOT_SESSION, 50))
                .containsExactlyElementsOf(rootSessionIds);

        assertUsesProjectEventIndex(explain(
                ProjectRepository.countTimelineBlocksSql(keys),
                ROOT,
                ALIAS_ONE,
                ALIAS_TWO,
                ROOT,
                ALIAS_ONE,
                ALIAS_TWO));
        assertUsesProjectEventIndex(explain(
                ProjectRepository.timelineBlocksSql(keys),
                ROOT,
                ALIAS_ONE,
                ALIAS_TWO,
                ROOT,
                ALIAS_ONE,
                ALIAS_TWO,
                50,
                0));
        assertThat(explain(
                        ProjectRepository.timelineBlocksForSessionSql(3), ROOT, ALIAS_ONE, ALIAS_TWO, ROOT_SESSION, 50))
                .anyMatch(detail ->
                        detail.contains("SEARCH e USING INDEX idx_agent_events_") && detail.contains("session_id=?"))
                .noneMatch(detail -> detail.startsWith("SCAN e"));
    }

    @Test
    void deferredPagesKeepTheFullTimelineOrderAcrossBatchesTiesPrecisionAndMelds() {
        // Newest first: non-storyline rows fill whole candidate batches before any storyline row.
        for (int i = 0; i < 200; i++) {
            String time = "2026-08-07T00:00:%02d.%dZ".formatted(i % 60, i);
            insertEvent("noise-" + i, ROOT_SESSION, "UserPromptSubmit", "user", null, null, null, time);
        }
        // One timestamp shared by more rows than a batch holds, across sessions, with gaps and a meld.
        for (int i = 0; i < 150; i++) {
            String session = i % 3 == 0 ? ALIAS_ONE_SESSION : ROOT_SESSION;
            String role = i % 4 == 0 ? "user" : "assistant";
            insertEvent("tie-%03d".formatted(i), session, "Message", role, "Tied", null, null, TIE);
        }
        jdbcTemplate.update("""
                INSERT INTO agent_events (id, session_id, source, client_session_id, event_type, observed_at, project_key)
                VALUES (NULL, ?, 'codex', ?, 'Decision', ?, ?)
                """, ROOT_SESSION, ROOT_SESSION, TIE, ROOT);
        // Its id sorts below the tied events, so only its source type ranks it first.
        insertMeld("a-tie-meld", ALIAS_ONE, "Tied synthesis", TIE);
        // Whole, millisecond and nanosecond encodings of one second sort by instant, not text.
        insertEvent("second-whole", ROOT_SESSION, "Decision", null, null, null, null, "2026-08-06T00:00:01Z");
        insertEvent("second-half", ALIAS_TWO_SESSION, "Decision", null, null, null, null, "2026-08-06T00:00:01.5Z");
        insertEvent("second-nano", ROOT_SESSION, "Decision", null, null, null, null, "2026-08-06T00:00:01.000000001Z");
        insertMeld("second-quarter", ROOT, "Quarter synthesis", "2026-08-06T00:00:01.250Z");
        List<String> expected = fullTimelineOrder();

        assertThat(expected).contains("raw_event/null", "saved_meld/a-tie-meld").doesNotContain("raw_event/tie-000");
        for (int limit : List.of(1, 3, 50, 250)) {
            assertThat(pageThrough(limit)).as("limit %d", limit).containsExactlyElementsOf(expected);
        }
    }

    @Test
    void deferredCandidateKeysReadOnlyTheProjectChronologyIndex() {
        String key = SqlInstant.key(Instant.parse("2026-08-05T10:06:00Z"));
        Object[] scopes = {ROOT, ALIAS_ONE, ALIAS_TWO, 50};
        Object[] bounded = {ROOT, ALIAS_ONE, ALIAS_TWO, key, key, "raw_event", "1large-tool-metadata", 50};

        for (Object[] args : List.of(scopes, bounded)) {
            String sql = DeferredTimelinePage.candidateKeysSql(
                    List.of(ROOT, ALIAS_ONE, ALIAS_TWO), args.length > scopes.length);
            assertThat(explain(sql, args))
                    .anyMatch(detail -> detail.contains("SEARCH e USING INDEX idx_agent_events_project_chronology_v1")
                            && detail.contains("project_key=?"))
                    .noneMatch(detail -> detail.startsWith("SCAN e"));
            assertReadsNoEventRows(sql, args);
        }
        List<String> batch = jdbcTemplate.query(
                DeferredTimelinePage.candidateSql(List.of(ROOT, ALIAS_ONE, ALIAS_TWO), true),
                (rs, row) -> rs.getString("seek_id") + ":" + rs.getInt("storyline"),
                bounded);
        assertThat(batch)
                .containsExactly(
                        "1assistant-null-text:0",
                        "1assistant-empty:0",
                        "1assistant-whitespace:0",
                        "1assistant-text:1",
                        "1metadata-decision:1",
                        "1typed-decision:1");
    }

    @Test
    void perSessionCountsAddUpToTheProjectCountInBatchesAndSlices() {
        List<String> scopes = repository.timelineScopes(ROOT);
        List<String> sessions = repository.timelineCountSessions(scopes).stream()
                .map(CountedSession::id)
                .toList();
        Map<String, Long> batched = repository.countStorylineEvents(sessions, scopes);
        long events = batched.values().stream().mapToLong(Long::longValue).sum();

        assertThat(sessions).containsExactlyInAnyOrder(ROOT_SESSION, ALIAS_ONE_SESSION, ALIAS_TWO_SESSION);
        assertThat(events + repository.countSavedMelds(ROOT)).isEqualTo(repository.countTimelineBlocks(ROOT));
        assertThat(repository.countStorylineEvents(List.of(), scopes)).isEmpty();
        for (String session : sessions) {
            assertThat(repository.countSessionEvents(sessions))
                    .containsEntry(
                            session,
                            jdbcTemplate.queryForObject(
                                    "SELECT COUNT(*) FROM agent_events WHERE session_id = ?", Long.class, session));
        }
        for (String session : sessions) {
            for (int size : List.of(1, 2, 7, 50)) {
                assertThat(sliced(session, size))
                        .as("%s in slices of %d", session, size)
                        .isEqualTo(batched.getOrDefault(session, 0L));
            }
        }
    }

    @Test
    void sessionEventCountsReadOnlyTheSessionIndex() {
        String sql = ProjectRepository.SESSION_EVENTS_SQL.formatted("?, ?", "1 = 1");

        assertThat(explain(sql, ROOT_SESSION, ALIAS_ONE_SESSION))
                .anyMatch(detail -> detail.contains("SEARCH e USING COVERING INDEX idx_agent_events_session_")
                        && detail.contains("session_id=?"))
                .noneMatch(detail -> detail.startsWith("SCAN e"));
    }

    @Test
    void storylineSlicesKeyTheirEventsFromTheSessionIndexAlone() {
        List<String> plan = explain(
                ProjectRepository.STORYLINE_SLICE_SQL.formatted(
                        ProjectRepository.eventFilter(List.of(ROOT)), ProjectRepository.STORYLINE_PREDICATE),
                ROOT,
                ROOT_SESSION,
                Long.MIN_VALUE,
                50);

        assertThat(plan)
                .anyMatch(detail -> detail.contains("SEARCH e USING COVERING INDEX idx_agent_events_session_observed")
                        && detail.contains("session_id=?"))
                .noneMatch(detail -> detail.startsWith("SCAN e"));
    }

    private long sliced(String session, int size) {
        long storyline = 0;
        Long after = null;
        do {
            StorylineSlice slice =
                    repository.countStorylineSlice(session, after, size, repository.timelineScopes(ROOT));
            storyline += slice.storyline();
            after = slice.resumeAfter();
        } while (after != null);

        return storyline;
    }

    private void insertSession(String sessionId, String title, String cwd, int eventCount) {
        jdbcTemplate.update(
                """
                INSERT INTO agent_sessions
                       (id, source, client_session_id, title, cwd, started_at, last_seen_at, event_count)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                sessionId,
                "codex",
                sessionId,
                title,
                cwd,
                "2026-08-05T10:00:00Z",
                "2026-08-05T10:20:00Z",
                eventCount);
    }

    private void insertAlias(String id, String alias) {
        jdbcTemplate.update("""
                INSERT INTO project_aliases (id, alias_key, canonical_key, source, created_at)
                VALUES (?, ?, ?, ?, ?)
                """, id, alias, ROOT, "manual", "2026-08-05T09:00:00Z");
    }

    private void insertEvent(
            String eventId,
            String sessionId,
            String eventType,
            String role,
            String text,
            String toolName,
            String metadataJson,
            String observedAt) {
        jdbcTemplate.update(
                """
                INSERT INTO agent_events
                       (id, session_id, source, client_session_id, event_type, role, text,
                        tool_name, metadata_json, observed_at, project_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, (SELECT cwd FROM agent_sessions WHERE id = ?))
                """,
                eventId,
                sessionId,
                "codex",
                sessionId,
                eventType,
                role,
                text,
                toolName,
                metadataJson,
                observedAt,
                sessionId);
    }

    private void insertMeld(String id, String projectKey, String title, String createdAt) {
        jdbcTemplate.update(
                """
                INSERT INTO session_melds
                       (id, project_key, title, body, provider, model, prompt_version,
                        execution_mode, saved_from_preview, metadata_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id,
                projectKey,
                title,
                "Saved timeline synthesis",
                "local",
                "context-bundle",
                "project-meld-v1",
                "export_bundle",
                1,
                null,
                createdAt);
    }

    private List<String> matchingIds(String predicate) {
        return jdbcTemplate.query(
                "SELECT e.id FROM agent_events e WHERE " + predicate + " ORDER BY e.id",
                (rs, rowNum) -> rs.getString("id"));
    }

    private void assertPredicateEquivalent(
            int expected, String eventType, String role, String eventText, String toolName, String metadataJson) {
        Integer oldResult =
                predicateResult(OLD_STORYLINE_PREDICATE, eventType, role, eventText, toolName, metadataJson);
        Integer shortCircuitedResult = predicateResult(
                ProjectRepository.STORYLINE_PREDICATE, eventType, role, eventText, toolName, metadataJson);
        assertThat(shortCircuitedResult).isEqualTo(oldResult).isEqualTo(expected);
    }

    private Integer predicateResult(
            String predicate, String eventType, String role, String eventText, String toolName, String metadataJson) {
        return jdbcTemplate.queryForObject(
                """
                SELECT %s AS matched
                  FROM (SELECT ? AS event_type,
                               ? AS role,
                               ? AS text,
                               ? AS tool_name,
                               ? AS metadata_json) e
                """.formatted(predicate), Integer.class, eventType, role, eventText, toolName, metadataJson);
    }

    private List<String> queryIds(String sql, Object... args) {
        return jdbcTemplate.query(sql, (rs, rowNum) -> rs.getString("id"), args);
    }

    private List<String> explain(String sql, Object... args) {
        return jdbcTemplate.query("EXPLAIN QUERY PLAN " + sql, (rs, rowNum) -> rs.getString("detail"), args);
    }

    /** Every storyline event and meld of ROOT in the legacy timeline order, as source/id keys. */
    private List<String> fullTimelineOrder() {
        String time = ProjectSqlDialect.SQLITE.sortableInstant("observed_at");
        String sql = """
                SELECT source_type || '/' || coalesce(id, 'null') AS id
                  FROM (
                        SELECT 'raw_event' AS source_type, e.id, e.observed_at,
                               coalesce('1' || e.id, '0' || printf('%%016x', e.rowid)) AS seek_id
                          FROM agent_events e
                          JOIN agent_sessions s ON s.id = e.session_id
                         WHERE s.cwd IN (?, ?, ?)
                           AND %s
                        UNION ALL
                        SELECT 'saved_meld', m.id, m.created_at,
                               coalesce('1' || m.id, '0' || printf('%%016x', m.rowid))
                          FROM session_melds m
                         WHERE m.project_key IN (?, ?, ?)
                       )
                 ORDER BY %s DESC, source_type DESC, seek_id COLLATE BINARY DESC
                """.formatted(ProjectRepository.STORYLINE_PREDICATE, time);

        return queryIds(sql, ROOT, ALIAS_ONE, ALIAS_TWO, ROOT, ALIAS_ONE, ALIAS_TWO);
    }

    private List<String> pageThrough(int limit) {
        List<String> keys = new ArrayList<>();
        ProjectTimelineCursor before = null;
        do {
            TimelineSlice page = repository.newestTimelineBlocks(ROOT, limit, before);
            if (page.next() != null) {
                assertThat(page.items()).hasSize(limit);
            }
            page.items().forEach(block -> keys.add(block.sourceType() + "/" + block.id()));
            before = page.next() == null
                    ? null
                    : ProjectTimelineCursor.parse(page.next().encode(ROOT), ROOT);
        } while (before != null);

        return keys;
    }

    /** Fails if the program reads any agent_events row; deferred seeks that never resolve are free. */
    private void assertReadsNoEventRows(String sql, Object... args) {
        Integer table = jdbcTemplate.queryForObject(
                "SELECT rootpage FROM sqlite_schema WHERE type = 'table' AND name = 'agent_events'", Integer.class);
        Integer index = jdbcTemplate.queryForObject(
                "SELECT rootpage FROM sqlite_schema WHERE name = 'idx_agent_events_project_chronology_v1'",
                Integer.class);
        List<Map<String, Object>> program = jdbcTemplate.queryForList("EXPLAIN " + sql, args);
        Set<Integer> tableCursors = new HashSet<>();
        Set<Integer> indexCursors = new HashSet<>();
        for (Map<String, Object> op : program) {
            if ("OpenRead".equals(op.get("opcode"))) {
                int root = ((Number) op.get("p2")).intValue();
                if (root == table) tableCursors.add(((Number) op.get("p1")).intValue());
                if (root == index) indexCursors.add(((Number) op.get("p1")).intValue());
            }
        }

        assertThat(indexCursors).isNotEmpty();
        assertThat(program)
                .noneMatch(op -> ROW_READS.contains(String.valueOf(op.get("opcode")))
                        && tableCursors.contains(((Number) op.get("p1")).intValue()));
    }

    private static String withOldStorylinePredicate(String sql) {
        assertThat(sql).contains(ProjectRepository.STORYLINE_PREDICATE);

        return sql.replace(ProjectRepository.STORYLINE_PREDICATE, OLD_STORYLINE_PREDICATE);
    }

    private static String largeMetadata() {
        return "{\"payload\":\"" + "x".repeat(256 * 1024) + "\"}";
    }

    private static void assertUsesProjectEventIndex(List<String> plan) {
        assertThat(plan)
                .anyMatch(detail -> detail.contains("SEARCH e USING INDEX idx_agent_events_project_")
                        && detail.contains("project_key=?"))
                .noneMatch(detail -> detail.startsWith("SCAN e"));
    }

    private static ProjectTimelineBlock block(List<ProjectTimelineBlock> blocks, String id) {
        return blocks.stream()
                .filter(block -> id.equals(block.id()))
                .findFirst()
                .orElseThrow();
    }

    private static List<String> ids(List<ProjectTimelineBlock> blocks) {
        return blocks.stream().map(ProjectTimelineBlock::id).toList();
    }
}
