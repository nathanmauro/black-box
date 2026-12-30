package dev.nathan.sbaagentic.project.internal.adapter.out.sqlite;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.project.ProjectAliasSnapshot;
import dev.nathan.sbaagentic.project.ProjectMeldSessionRef;
import dev.nathan.sbaagentic.project.ProjectSavedMeld;
import dev.nathan.sbaagentic.project.ProjectScope;
import dev.nathan.sbaagentic.project.ProjectScopeOperations;
import dev.nathan.sbaagentic.project.ProjectSummary;
import dev.nathan.sbaagentic.project.ProjectTimelineBlock;
import dev.nathan.sbaagentic.project.internal.application.port.BraidReader;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectCatalogStore;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectGraphStore;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectGraphStore.CaptureRow;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectGraphStore.TaskRow;
import dev.nathan.sbaagentic.project.internal.domain.ProjectKeyCodec;
import dev.nathan.sbaagentic.project.internal.domain.ProjectTimelineCursor;
import dev.nathan.sbaagentic.query.SqlInstant;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.EventProject;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Transactional(readOnly = true)
@DependsOn("meldSchemaMigration")
public class ProjectRepository implements ProjectCatalogStore, ProjectGraphStore, BraidReader {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final int MAX_TRAJECTORY_CAPTURES = 120;

    /** Meld ids bound per input query, far below the SQLite and PostgreSQL bind-variable limits. */
    private static final int MELD_INPUT_BATCH = 500;

    /**
     * The ordered inputs of many melds, with each input's current session. %s is the meld id
     * placeholder list. Saves number a meld's inputs 0..n-1; session_id only orders inputs that
     * share an input_order, which saves never write.
     */
    private static final String MELD_INPUTS_SQL = """
            SELECT i.meld_id, i.session_id, i.metadata_json AS input_metadata, s.id AS existing_id,
                   s.source, s.client_session_id, s.title, s.cwd, s.started_at, s.last_seen_at, s.event_count
              FROM session_meld_inputs i
              LEFT JOIN agent_sessions s ON s.id = i.session_id
             WHERE i.meld_id IN (%s)
             ORDER BY i.meld_id, i.input_order, i.session_id
            """;

    private static final String SESSION_CANONICAL_KEY_SQL = """
            CASE
              WHEN s.cwd IS NULL OR trim(s.cwd) = '' THEN '__no_project__'
              WHEN rtrim(trim(s.cwd), '/') = '' THEN '/'
              ELSE rtrim(trim(s.cwd), '/')
            END
            """;

    static final String PROJECT_FILTER = "e.project_key IN (%s)";

    /**
     * SQLite lazily evaluates CASE branches, so typed and cheap column matches avoid the lowered
     * event-type and metadata probes. The bare LIKE guard is ASCII-case-insensitive under the
     * default pragma and every full kind-marker match implies it; keep that guarded metadata branch
     * last so a guard match without a full marker can fall through only after every other match.
     */
    static final String STORYLINE_PREDICATE = """
            (
              CASE
                WHEN lower(coalesce(e.event_type, '')) IN ('decision', 'handoff') THEN 1
                WHEN lower(coalesce(e.role, '')) = 'assistant'
                     AND trim(coalesce(e.text, '')) <> '' THEN 1
                WHEN e.tool_name IS NOT NULL THEN 1
                WHEN lower(coalesce(e.event_type, '')) LIKE '%tool%'
                  OR lower(coalesce(e.event_type, '')) LIKE '%error%'
                  OR lower(coalesce(e.event_type, '')) LIKE '%fail%' THEN 1
                WHEN e.metadata_json LIKE '%"kind":"%' THEN (
                  lower(coalesce(e.metadata_json, '')) LIKE '%"kind":"decision"%'
                  OR lower(coalesce(e.metadata_json, '')) LIKE '%"kind":"handoff"%'
                )
                ELSE 0
              END
            )
            """;

    /**
     * Events per session that match a predicate. With the trivial predicate SQLite reads only a
     * session index. The first %s is the session id placeholder list, the second the predicate.
     */
    static final String SESSION_EVENTS_SQL = """
            SELECT e.session_id, COUNT(*) AS events
              FROM agent_events e
             WHERE e.session_id IN (%s)
               AND %s
             GROUP BY e.session_id
            """;

    /**
     * One slice of a session's storyline count: the next events in rowid order, keyed from the
     * session index alone. Without INDEXED BY, SQLite may walk the whole table in rowid order.
     */
    static final String STORYLINE_SLICE_SQL = """
            SELECT COUNT(*) AS examined,
                   COALESCE(SUM(CASE WHEN e.project_key IN (%s) THEN %s ELSE 0 END), 0) AS storyline,
                   MAX(c.rid) AS last_rid
              FROM (
                SELECT e.rowid AS rid
                  FROM agent_events e INDEXED BY idx_agent_events_session_observed
                 WHERE e.session_id = ?
                   AND e.rowid > ?
                 ORDER BY e.rowid
                 LIMIT ?
              ) c
              JOIN agent_events e ON e.rowid = c.rid
            """;

    /**
     * SQLite lazily evaluates CASE branches. The bare LIKE guard is ASCII-case-insensitive under
     * the default pragma and every full kind-marker match implies it; instr() is case-sensitive and
     * would incorrectly reject mixed-case metadata keys.
     */
    static final String MILESTONE_PREDICATE = """
            (
              CASE
                WHEN lower(coalesce(e.event_type, '')) IN ('decision', 'handoff', 'observation', 'projection')
                  THEN 1
                WHEN e.metadata_json LIKE '%"kind":"%' THEN (
                  lower(coalesce(e.metadata_json, '')) LIKE '%"kind":"decision"%'
                  OR lower(coalesce(e.metadata_json, '')) LIKE '%"kind":"handoff"%'
                  OR lower(coalesce(e.metadata_json, '')) LIKE '%"kind":"observation"%'
                  OR lower(coalesce(e.metadata_json, '')) LIKE '%"kind":"projection"%'
                )
                ELSE 0
              END
            )
            """;

    private final JdbcTemplate jdbcTemplate;
    private final ProjectSqlDialect dialect;
    private final ObjectMapper objectMapper;
    private final ProjectScopeOperations aliasService;
    private final DeferredTimelinePage deferredPages;

    public ProjectRepository(
            JdbcTemplate jdbcTemplate, ObjectMapper objectMapper, ProjectScopeOperations aliasService) {
        this(jdbcTemplate, objectMapper, aliasService, "sqlite");
    }

    @Autowired
    public ProjectRepository(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            ProjectScopeOperations aliasService,
            @Value("${sba.storage.backend:sqlite}") String backend) {
        this.dialect = ProjectSqlDialect.from(backend);
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.aliasService = aliasService;
        this.deferredPages = new DeferredTimelinePage(jdbcTemplate, this::mapTimelineBlock);
    }

    public List<ProjectSummary> summaries() {
        ProjectAliasSnapshot aliases = aliasService.snapshot();
        Map<String, MutableSummary> grouped = new LinkedHashMap<>();
        // Rank by comparison keys, then select the original timestamp from each winning row.
        // Aggregating variable-precision timestamp text directly reverses whole/fractional seconds.
        List<RawSessionSummary> sessions = jdbcTemplate.query(
                """
                WITH ranked_sessions AS (
                    SELECT %1$s AS scope_key, started_at, last_seen_at,
                           ROW_NUMBER() OVER (PARTITION BY %1$s ORDER BY %2$s ASC, id ASC) AS first_rank,
                           ROW_NUMBER() OVER (PARTITION BY %1$s ORDER BY %3$s DESC, id DESC) AS last_rank
                      FROM agent_sessions s
                )
                SELECT scope_key,
                       COUNT(*) AS session_count,
                       MIN(CASE WHEN first_rank = 1 THEN started_at END) AS first_seen_at,
                       MAX(CASE WHEN last_rank = 1 THEN last_seen_at END) AS last_seen_at
                  FROM ranked_sessions
                 GROUP BY scope_key
                """.formatted(
                                SESSION_CANONICAL_KEY_SQL,
                                SqlInstant.column("started_at", dialect == ProjectSqlDialect.POSTGRES)
                                        .expression(),
                                SqlInstant.column("last_seen_at", dialect == ProjectSqlDialect.POSTGRES)
                                        .expression()),
                (rs, rowNum) -> new RawSessionSummary(
                        rs.getString("scope_key"),
                        rs.getLong("session_count"),
                        parseInstant(rs.getString("first_seen_at")),
                        parseInstant(rs.getString("last_seen_at"))));
        for (RawSessionSummary raw : sessions) {
            String canonical = aliases.resolve(raw.scopeKey());
            grouped.computeIfAbsent(canonical, MutableSummary::new).include(raw);
        }

        // Sessions have one current home. An event can be the only remaining trace of an old one.
        String order = SqlInstant.column("e.observed_at", dialect == ProjectSqlDialect.POSTGRES)
                .expression();
        String activity = """
                SELECT totals.project_key, totals.events,
                       (SELECT e.observed_at FROM agent_events e WHERE e.project_key = totals.project_key
                         ORDER BY %1$s, e.id LIMIT 1) AS first_event,
                       (SELECT e.observed_at FROM agent_events e WHERE e.project_key = totals.project_key
                         ORDER BY %1$s DESC, e.id DESC LIMIT 1) AS last_event
                  FROM (SELECT project_key, COUNT(*) AS events FROM agent_events GROUP BY project_key) totals
                """.formatted(order);
        jdbcTemplate.query(activity, rs -> {
            String canonical = aliases.resolve(rs.getString("project_key"));
            MutableSummary summary = grouped.computeIfAbsent(canonical, MutableSummary::new);
            summary.eventCount += rs.getLong("events");
            if (summary.sessionCount == 0) {
                summary.includeTime(
                        parseInstant(rs.getString("first_event")), parseInstant(rs.getString("last_event")));
            }
        });

        List<RawMeldSummary> melds = jdbcTemplate.query(
                """
                WITH ranked_melds AS (
                    SELECT project_key, created_at,
                           ROW_NUMBER() OVER (PARTITION BY project_key ORDER BY %1$s ASC, id ASC) AS first_rank,
                           ROW_NUMBER() OVER (PARTITION BY project_key ORDER BY %1$s DESC, id DESC) AS last_rank
                      FROM session_melds
                     WHERE project_key IS NOT NULL
                )
                SELECT project_key AS scope_key,
                       COUNT(*) AS saved_meld_count,
                       MIN(CASE WHEN first_rank = 1 THEN created_at END) AS first_seen_at,
                       MAX(CASE WHEN last_rank = 1 THEN created_at END) AS last_seen_at
                  FROM ranked_melds
                 GROUP BY project_key
                """.formatted(SqlInstant.column("created_at", dialect == ProjectSqlDialect.POSTGRES)
                        .expression()),
                (rs, rowNum) -> new RawMeldSummary(
                        ProjectKeyCodec.canonicalize(rs.getString("scope_key")),
                        rs.getLong("saved_meld_count"),
                        parseInstant(rs.getString("first_seen_at")),
                        parseInstant(rs.getString("last_seen_at"))));
        for (RawMeldSummary raw : melds) {
            String canonical = aliases.resolve(raw.scopeKey());
            grouped.computeIfAbsent(canonical, MutableSummary::new).include(raw);
        }

        return grouped.values().stream()
                .map(summary -> summary.toSummary(aliases.projectScopesFor(summary.canonicalKey)))
                .sorted(Comparator.comparing(
                        ProjectSummary::lastSeenAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    public List<AgentSession> sessionsForProject(String canonicalKey, int limit) {
        return sessionsForProject(canonicalKey, limit, false);
    }

    public List<AgentSession> sessionsForProject(String canonicalKey, int limit, boolean humanOnly) {
        List<String> scopes = aliasService.scopesFor(canonicalKey);
        List<Object> args = new ArrayList<>(scopes);
        args.add(limit);

        return jdbcTemplate.query(
                """
                SELECT s.id, s.source, s.client_session_id, s.title, s.cwd, s.summary,
                       s.started_at, s.last_seen_at, s.event_count, s.spawned_by, s.first_human_turn
                  FROM agent_sessions s
                 WHERE %s IN (%s)%s
                 ORDER BY %s
                 LIMIT ?
                """.formatted(
                                SESSION_CANONICAL_KEY_SQL,
                                placeholders(scopes.size()),
                                humanOnly ? " AND s.first_human_turn IS NOT NULL" : "",
                                SqlInstant.column("s.last_seen_at", dialect == ProjectSqlDialect.POSTGRES)
                                        .descending("s.id")),
                this::mapSession,
                args.toArray());
    }

    public List<AgentSession> sessionsForProjectByIds(String canonicalKey, List<String> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) {
            return List.of();
        }
        List<String> scopes = aliasService.scopesFor(canonicalKey);
        String sessionPlaceholders = placeholders(sessionIds.size());
        List<Object> args = new ArrayList<>(scopes);
        args.addAll(sessionIds);

        return jdbcTemplate.query(
                """
                SELECT s.id, s.source, s.client_session_id, s.title, s.cwd, s.summary,
                       s.started_at, s.last_seen_at, s.event_count, s.spawned_by, s.first_human_turn
                  FROM agent_sessions s
                 WHERE %s IN (%s)
                   AND s.id IN (%s)
                 ORDER BY %s
                """.formatted(
                                SESSION_CANONICAL_KEY_SQL,
                                placeholders(scopes.size()),
                                sessionPlaceholders,
                                SqlInstant.column("s.last_seen_at", dialect == ProjectSqlDialect.POSTGRES)
                                        .descending("s.id")),
                this::mapSession,
                args.toArray());
    }

    public List<AgentSession> sessionsByIds(List<String> sessionIds) {
        if (sessionIds.isEmpty()) return List.of();

        return jdbcTemplate.query(
                "SELECT id,source,client_session_id,title,cwd,summary,started_at,last_seen_at,"
                        + "event_count,spawned_by,first_human_turn FROM agent_sessions WHERE id IN ("
                        + placeholders(sessionIds.size()) + ")",
                this::mapSession,
                sessionIds.toArray());
    }

    public long countTimelineBlocks(String canonicalKey) {
        List<String> scopes = aliasService.scopesFor(canonicalKey);
        List<Object> args = new ArrayList<>(scopes);
        args.addAll(scopes);
        Long count =
                jdbcTemplate.queryForObject(countTimelineBlocksSql(scopes.size(), dialect), Long.class, args.toArray());

        return count == null ? 0 : count;
    }

    static String countTimelineBlocksSql(int scopeCount) {
        return countTimelineBlocksSql(scopeCount, ProjectSqlDialect.SQLITE);
    }

    private static String countTimelineBlocksSql(int scopeCount, ProjectSqlDialect dialect) {
        return """
                SELECT (
                    SELECT COUNT(*)
                      FROM agent_events e
                     WHERE %s
                       AND %s
                ) + (
                    SELECT COUNT(*)
                      FROM session_melds m
                     WHERE m.project_key IN (%s)
                )
                """.formatted(
                        PROJECT_FILTER.formatted(placeholders(scopeCount)),
                        dialect.predicate(STORYLINE_PREDICATE),
                        placeholders(scopeCount));
    }

    public List<String> timelineScopes(String canonicalKey) {
        return aliasService.scopesFor(canonicalKey);
    }

    public List<CountedSession> timelineCountSessions(List<String> scopes) {
        return jdbcTemplate.query(
                """
                SELECT s.id, s.last_seen_at, s.event_count
                  FROM agent_sessions s
                 WHERE s.id IN (SELECT session_id FROM agent_events WHERE project_key IN (%s))
                """.formatted(placeholders(scopes.size())),
                (rs, row) -> new CountedSession(
                        rs.getString("id"), Instant.parse(rs.getString("last_seen_at")), rs.getLong("event_count")),
                scopes.toArray());
    }

    public Map<String, Long> countSessionEvents(List<String> sessionIds) {
        return countPerSession(SESSION_EVENTS_SQL.formatted(placeholders(sessionIds.size()), "1 = 1"), sessionIds);
    }

    public long countSavedMelds(String canonicalKey) {
        List<String> scopes = aliasService.scopesFor(canonicalKey);
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM session_melds m WHERE m.project_key IN (" + placeholders(scopes.size()) + ")",
                Long.class,
                scopes.toArray());

        return count == null ? 0 : count;
    }

    public Map<String, Long> countStorylineEvents(List<String> sessionIds, List<String> scopes) {
        if (sessionIds.isEmpty()) {
            return Map.of();
        }
        List<String> args = new ArrayList<>(sessionIds);
        args.addAll(scopes);
        String predicate = PROJECT_FILTER.formatted(placeholders(scopes.size())) + " AND "
                + dialect.predicate(STORYLINE_PREDICATE);

        return countPerSession(SESSION_EVENTS_SQL.formatted(placeholders(sessionIds.size()), predicate), args);
    }

    private Map<String, Long> countPerSession(String sql, List<String> sessionIds) {
        if (sessionIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> counts = new HashMap<>();
        jdbcTemplate.query(
                sql,
                rs -> {
                    counts.put(rs.getString("session_id"), rs.getLong("events"));
                },
                sessionIds.toArray());

        return counts;
    }

    /**
     * On SQLite a slice is the session's next events in rowid order, read from the session index
     * alone, so only the slice's rows are tested. PostgreSQL has no per-read budget and counts the
     * whole session in one read.
     */
    public StorylineSlice countStorylineSlice(String sessionId, Long after, int size, List<String> scopes) {
        List<Object> args = new ArrayList<>(scopes);
        args.add(sessionId);
        if (dialect == ProjectSqlDialect.POSTGRES) {
            Long count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM agent_events e WHERE " + PROJECT_FILTER.formatted(placeholders(scopes.size()))
                            + " AND e.session_id = ? AND " + dialect.predicate(STORYLINE_PREDICATE),
                    Long.class,
                    args.toArray());

            return new StorylineSlice(count == null ? 0 : count, null);
        }

        args.add(after == null ? Long.MIN_VALUE : after);
        args.add(size);

        return jdbcTemplate.queryForObject(
                STORYLINE_SLICE_SQL.formatted(placeholders(scopes.size()), STORYLINE_PREDICATE),
                (rs, row) -> {
                    long examined = rs.getLong("examined");
                    Long resumeAfter = examined < size ? null : rs.getLong("last_rid");

                    return new StorylineSlice(rs.getLong("storyline"), resumeAfter);
                },
                args.toArray());
    }

    public List<ProjectTimelineBlock> timelineBlocks(String canonicalKey, int limit, int offset) {
        List<String> scopes = aliasService.scopesFor(canonicalKey);
        List<Object> args = new ArrayList<>(scopes);
        args.addAll(scopes);
        args.add(limit);
        args.add(offset);

        return withMeldSources(
                jdbcTemplate.query(timelineBlocksSql(scopes.size(), dialect), this::mapTimelineBlock, args.toArray()));
    }

    static String timelineBlocksSql(int scopeCount) {
        return timelineBlocksSql(scopeCount, ProjectSqlDialect.SQLITE);
    }

    private static String timelineBlocksSql(int scopeCount, ProjectSqlDialect dialect) {
        return timelineBlocksSelect(scopeCount, dialect, "", "", false) + " ORDER BY "
                + dialect.sortableInstant("observed_at") + " ASC LIMIT ? OFFSET ?";
    }

    record TimelineCandidate(ProjectTimelineBlock block, String seekId) {}

    /** The rows of one page, newest first, and whether older rows follow them. */
    record TimelineWindow(List<TimelineCandidate> rows, boolean more) {}

    public TimelineSlice newestTimelineBlocks(String canonicalKey, int limit, ProjectTimelineCursor before) {
        List<String> scopes = aliasService.scopesFor(canonicalKey);
        TimelineWindow window = dialect == ProjectSqlDialect.SQLITE
                ? deferredPages.newest(scopes, limit, before)
                : newestPostgresWindow(scopes, limit, before);
        ProjectTimelineCursor next = null;
        if (window.more()) {
            TimelineCandidate last = window.rows().getLast();
            next = new ProjectTimelineCursor(
                    last.block().observedAt(), last.block().sourceType(), last.seekId());
        }

        return new TimelineSlice(
                withMeldSources(
                        window.rows().stream().map(TimelineCandidate::block).toList()),
                next);
    }

    /** PostgreSQL plans the payload sort itself; the raw-time window only bounds its input. */
    private TimelineWindow newestPostgresWindow(List<String> scopes, int limit, ProjectTimelineCursor before) {
        String upper = before == null ? null : wholeSecond(before.observedAt());
        String floor = candidateWindowFloor(upper, limit * 16);
        List<TimelineCandidate> page = newestBlocks(scopes, limit + 1, before, upper, floor);
        // A sparse project or a dense timestamp tie can cross the candidate window.
        if (floor != null && page.size() <= limit) {
            page = newestBlocks(scopes, limit + 1, before, upper, null);
        }
        if (page.size() > limit) {
            return new TimelineWindow(page.subList(0, limit), true);
        }

        return new TimelineWindow(page, false);
    }

    /** Use the existing raw-time index to bound payload sorting for dense projects. */
    private String candidateWindowFloor(String upper, int budget) {
        List<Object> args = new ArrayList<>();
        String filter = "";
        if (upper != null) {
            filter = " WHERE observed_at <= ?";
            args.add(upper);
        }
        args.add(budget);
        String sql = "SELECT MIN(observed_at), COUNT(*) FROM (SELECT observed_at FROM agent_events" + filter
                + " ORDER BY observed_at DESC LIMIT ?) raw_window";

        return jdbcTemplate.queryForObject(
                sql,
                (rs, row) -> {
                    if (rs.getInt(2) < budget) return null;
                    try {
                        return wholeSecond(Instant.parse(rs.getString(1)));
                    } catch (java.time.format.DateTimeParseException invalidLegacyTime) {
                        return null;
                    }
                },
                args.toArray());
    }

    // The whole-second Z sorts above every fractional encoding in that same UTC second.
    private static String wholeSecond(Instant time) {
        return time.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private List<TimelineCandidate> newestBlocks(
            List<String> scopes, int limit, ProjectTimelineCursor before, String upper, String floor) {
        List<Object> args = new ArrayList<>();
        String eventBounds = timelineBounds("e.observed_at", scopes, floor, upper, args);
        String meldBounds = timelineBounds("m.created_at", scopes, floor, upper, args);
        String time = dialect.sortableInstant("observed_at");
        String id = dialect == ProjectSqlDialect.POSTGRES ? "seek_id COLLATE \"C\"" : "seek_id COLLATE BINARY";
        String sql = timelineBlocksSelect(scopes.size(), dialect, eventBounds, meldBounds, true);
        if (before != null) {
            sql += " WHERE (" + time + ", source_type, " + id + ") < (?, ?, ?)";
            args.add(before.timeKey());
            args.add(before.sourceType());
            args.add(before.seekId());
        }
        sql += " ORDER BY " + time + " DESC, source_type DESC, " + id + " DESC LIMIT ?";
        args.add(limit);

        return jdbcTemplate.query(
                sql,
                (rs, row) -> new TimelineCandidate(mapTimelineBlock(rs, row), rs.getString("seek_id")),
                args.toArray());
    }

    private static String timelineBounds(
            String column, List<String> scopes, String floor, String upper, List<Object> args) {
        args.addAll(scopes);
        String bounds = "";
        if (floor != null) {
            bounds += " AND " + column + " > ?";
            args.add(floor);
        }
        if (upper != null) {
            bounds += " AND " + column + " <= ?";
            args.add(upper);
        }

        return bounds;
    }

    private static String timelineBlocksSelect(
            int scopeCount, ProjectSqlDialect dialect, String eventBounds, String meldBounds, boolean includeSeekId) {
        return """
                SELECT *
                  FROM (
                        SELECT e.id, %s
                               'raw_event' AS source_type,
                               e.session_id,
                               e.source,
                               e.client_session_id,
                               e.turn_id,
                               e.event_type,
                               e.role,
                               e.text,
                               e.tool_name,
                               e.tool_input_json,
                               e.tool_output_json,
                               e.metadata_json,
                               e.observed_at,
                               s.title AS session_title,
                               %s AS cwd,
                               NULL AS meld_title,
                               NULL AS meld_provider,
                               NULL AS meld_model,
                               NULL AS meld_prompt_version,
                               NULL AS meld_execution_mode,
                               NULL AS meld_saved_from_preview
                          FROM agent_events e
                          JOIN agent_sessions s ON e.session_id = s.id
                         WHERE %s
                           AND %s %s
                        UNION ALL
                        SELECT m.id, %s
                               'saved_meld' AS source_type,
                               NULL AS session_id,
                               'meld' AS source,
                               NULL AS client_session_id,
                               NULL AS turn_id,
                               'SavedMeld' AS event_type,
                               'synthesis' AS role,
                               m.body AS text,
                               NULL AS tool_name,
                               NULL AS tool_input_json,
                               NULL AS tool_output_json,
                               m.metadata_json,
                               m.created_at AS observed_at,
                               NULL AS session_title,
                               NULL AS cwd,
                               m.title AS meld_title,
                               m.provider AS meld_provider,
                               m.model AS meld_model,
                               m.prompt_version AS meld_prompt_version,
                               m.execution_mode AS meld_execution_mode,
                               m.saved_from_preview AS meld_saved_from_preview
                          FROM session_melds m
                         WHERE m.project_key IN (%s) %s
                       ) blocks
                """.formatted(
                        includeSeekId ? seekIdColumn(dialect, "e") : "",
                        EventProject.DIRECTORY,
                        PROJECT_FILTER.formatted(placeholders(scopeCount)),
                        dialect.predicate(STORYLINE_PREDICATE),
                        eventBounds,
                        includeSeekId ? seekIdColumn(dialect, "m") : "",
                        placeholders(scopeCount),
                        meldBounds);
    }

    // Old SQLite rows can have NULL text primary keys. Keep them visible and individually seekable.
    private static String seekIdColumn(ProjectSqlDialect dialect, String alias) {
        if (dialect == ProjectSqlDialect.SQLITE) {
            return seekId(alias) + " AS seek_id,";
        }

        return "'1' || " + alias + ".id AS seek_id,";
    }

    /** The SQLite seek id of an event or meld row, ordered with COLLATE BINARY. */
    static String seekId(String alias) {
        return "COALESCE('1' || " + alias + ".id, '0' || printf('%016x', " + alias + ".rowid))";
    }

    public List<ProjectTimelineBlock> timelineBlocksForSession(String canonicalKey, String sessionId, int limit) {
        List<String> scopes = aliasService.scopesFor(canonicalKey);
        List<Object> args = new ArrayList<>(scopes);
        args.add(sessionId);
        args.add(limit);

        return withMeldSources(jdbcTemplate.query(
                timelineBlocksForSessionSql(scopes.size(), dialect), this::mapTimelineBlock, args.toArray()));
    }

    static String timelineBlocksForSessionSql(int scopeCount) {
        return timelineBlocksForSessionSql(scopeCount, ProjectSqlDialect.SQLITE);
    }

    private static String timelineBlocksForSessionSql(int scopeCount, ProjectSqlDialect dialect) {
        return """
                SELECT e.id, 'raw_event' AS source_type,
                       e.session_id, e.source, e.client_session_id, e.turn_id, e.event_type,
                       e.role, e.text, e.tool_name, e.tool_input_json, e.tool_output_json,
                       e.metadata_json, e.observed_at, s.title AS session_title, %s AS cwd,
                       NULL AS meld_title,
                       NULL AS meld_provider,
                       NULL AS meld_model,
                       NULL AS meld_prompt_version,
                       NULL AS meld_execution_mode,
                       NULL AS meld_saved_from_preview
                  FROM agent_events e
                  JOIN agent_sessions s ON e.session_id = s.id
                 WHERE %s
                   AND e.session_id = ?
                   AND %s
                 ORDER BY %s ASC
                 LIMIT ?
                """.formatted(
                        EventProject.DIRECTORY,
                        PROJECT_FILTER.formatted(placeholders(scopeCount)),
                        dialect.predicate(STORYLINE_PREDICATE),
                        dialect.sortableInstant("e.observed_at"));
    }

    public List<CaptureRow> recentCaptures(List<String> scopes, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, MAX_TRAJECTORY_CAPTURES));
        List<CaptureRow> captures = new ArrayList<>(recentEventCaptures(scopes, safeLimit));
        captures.addAll(
                jdbcTemplate.query("""
                SELECT id, title, body, metadata_json, created_at
                  FROM session_melds
                 WHERE project_key IN (%s)
                """.formatted(placeholders(scopes.size())), this::mapMeldCapture, scopes.toArray()));

        return captures.stream()
                .sorted(Comparator.comparing(CaptureRow::observedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(CaptureRow::id, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(safeLimit)
                .toList();
    }

    public List<TaskRow> openTasks(String canonicalKey, int limit) {
        // Preserve the trajectory response contract after retiring the dormant task board.
        return List.of();
    }

    public long totalCaptures(List<String> scopes) {
        List<Object> args = new ArrayList<>(scopes);
        args.addAll(scopes);
        Long count = jdbcTemplate.queryForObject(totalCapturesSql(scopes.size(), dialect), Long.class, args.toArray());

        return count == null ? 0 : count;
    }

    static String totalCapturesSql(int scopeCount) {
        return totalCapturesSql(scopeCount, ProjectSqlDialect.SQLITE);
    }

    private static String totalCapturesSql(int scopeCount, ProjectSqlDialect dialect) {
        return """
                SELECT (
                    SELECT COUNT(*)
                      FROM agent_events e
                     WHERE %s
                       AND %s
                ) + (
                    SELECT COUNT(*)
                      FROM session_melds m
                     WHERE m.project_key IN (%s)
                )
                """.formatted(
                        PROJECT_FILTER.formatted(placeholders(scopeCount)),
                        dialect.predicate(MILESTONE_PREDICATE),
                        placeholders(scopeCount));
    }

    private List<CaptureRow> recentEventCaptures(List<String> scopes, int limit) {
        List<Object> args = new ArrayList<>(scopes);
        args.add(limit);

        return jdbcTemplate.query(
                recentEventCapturesSql(scopes.size(), dialect), this::mapTrajectoryEventCapture, args.toArray());
    }

    static String recentEventCapturesSql(int scopeCount) {
        return recentEventCapturesSql(scopeCount, ProjectSqlDialect.SQLITE);
    }

    private static String recentEventCapturesSql(int scopeCount, ProjectSqlDialect dialect) {
        return """
                SELECT e.id,
                       e.event_type,
                       e.session_id,
                       s.title AS session_title,
                       e.client_session_id,
                       e.source,
                       e.text,
                       e.metadata_json,
                       e.observed_at
                  FROM agent_events e
                  JOIN agent_sessions s ON e.session_id = s.id
                 WHERE %s
                   AND %s
                 ORDER BY %s DESC, e.id DESC
                 LIMIT ?
                """.formatted(
                        PROJECT_FILTER.formatted(placeholders(scopeCount)),
                        dialect.predicate(MILESTONE_PREDICATE),
                        dialect.sortableInstant("e.observed_at"));
    }

    @Transactional
    public void insertSavedMeld(
            String id,
            String canonicalKey,
            String artifactKind,
            String title,
            String body,
            String provider,
            String model,
            String promptVersion,
            String executionMode,
            boolean savedFromPreview,
            Map<String, Object> metadata,
            Instant createdAt,
            List<AgentSession> sessions) {
        jdbcTemplate.update(
                """
                INSERT INTO session_melds
                       (id, project_key, artifact_kind, title, body, provider, model, prompt_version,
                        execution_mode, saved_from_preview, metadata_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id,
                canonicalKey,
                artifactKind,
                title,
                body,
                provider,
                model,
                promptVersion,
                executionMode,
                savedFromPreview ? 1 : 0,
                toJson(metadata),
                createdAt.toString());
        for (int i = 0; i < sessions.size(); i++) {
            AgentSession session = sessions.get(i);
            jdbcTemplate.update(
                    """
                    INSERT INTO session_meld_inputs
                           (meld_id, session_id, input_order, included_summary, metadata_json)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    id,
                    session.id(),
                    i,
                    session.summary() == null || session.summary().isBlank() ? 0 : 1,
                    "braid".equals(artifactKind) ? toJson(sessionProvenance(session)) : null);
        }
    }

    private Map<String, Object> sessionProvenance(AgentSession session) {
        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("provenanceVersion", 1);
        provenance.put("source", session.source());
        provenance.put("clientSessionId", session.clientSessionId());
        provenance.put("cwd", session.cwd());

        return provenance;
    }

    public ProjectSavedMeld savedMeld(String id) {
        List<ProjectSavedMeld> found = savedMelds("SELECT * FROM session_melds WHERE id=?", id);

        return found.isEmpty() ? null : found.get(0);
    }

    public List<ProjectSavedMeld> unassignedBraids(int limit, Instant beforeTime, String beforeId) {
        SqlInstant time = SqlInstant.column("created_at", dialect == ProjectSqlDialect.POSTGRES);
        List<Object> args = new ArrayList<>();
        String seek = "";
        if (beforeTime != null) {
            seek = " AND " + time.expression() + " <= ? AND " + time.cursorTuple("id") + " < (?,?)";
            SqlInstant.bind(args, beforeTime);
            SqlInstant.bind(args, beforeTime);
            args.add(beforeId);
        }
        args.add(limit);

        return savedMelds(
                "SELECT * FROM session_melds WHERE artifact_kind='braid' AND project_key IS NULL" + seek + " ORDER BY "
                        + time.descending("id") + " LIMIT ?",
                args.toArray());
    }

    @Override
    public List<BraidReader.Candidate> findBraids(
            String id, String query, String sessionId, int limit, Instant beforeTime, String beforeId) {
        SqlInstant time = SqlInstant.column("m.created_at", dialect == ProjectSqlDialect.POSTGRES);
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder("m.artifact_kind='braid'");
        if (id != null) {
            where.append(" AND m.id=?");
            args.add(id);
        }
        if (query != null) {
            String function = dialect == ProjectSqlDialect.POSTGRES ? "strpos" : "instr";
            where.append(" AND (" + function + "(m.title,?)>0 OR " + function + "(m.body,?)>0)");
            args.add(query);
            args.add(query);
        }
        if (sessionId != null) {
            where.append(" AND EXISTS (SELECT 1 FROM session_meld_inputs i WHERE i.meld_id=m.id AND i.session_id=?)");
            args.add(sessionId);
        }
        if (beforeTime != null) {
            where.append(" AND " + time.expression() + " <= ? AND " + time.cursorTuple("m.id") + " < (?,?)");
            SqlInstant.bind(args, beforeTime);
            SqlInstant.bind(args, beforeTime);
            args.add(beforeId);
        }
        args.add(limit);

        List<BraidRow> rows = jdbcTemplate.query(
                "SELECT m.id,m.project_key,m.title,m.body,m.provider,m.model,m.created_at FROM session_melds m WHERE "
                        + where + " ORDER BY " + time.descending("m.id") + " LIMIT ?",
                (rs, n) -> new BraidRow(
                        rs.getString("id"),
                        rs.getString("project_key"),
                        rs.getString("title"),
                        rs.getString("body"),
                        rs.getString("provider"),
                        rs.getString("model"),
                        Instant.parse(rs.getString("created_at"))),
                args.toArray());
        if (rows.isEmpty()) {
            return List.of();
        }
        ProjectAliasSnapshot aliases =
                aliasesFor(rows.stream().map(BraidRow::storedKey).toList());
        Map<String, List<BraidReader.Source>> sources =
                meldInputs(rows.stream().map(BraidRow::id).toList(), this::mapBraidSource);

        return rows.stream()
                .map(row -> new BraidReader.Candidate(
                        row.id(),
                        row.storedKey() == null ? null : aliases.resolve(row.storedKey()),
                        row.title(),
                        row.body(),
                        row.provider(),
                        row.model(),
                        row.createdAt(),
                        sources.getOrDefault(row.id(), List.of())))
                .toList();
    }

    public List<ProjectSavedMeld> savedMeldsForProject(String canonicalKey) {
        List<String> scopes = aliasService.scopesFor(canonicalKey);

        return savedMelds("""
                SELECT id, project_key, title, body, provider, model, prompt_version,
                       execution_mode, saved_from_preview, metadata_json, created_at
                  FROM session_melds
                 WHERE project_key IN (%s)
                 ORDER BY created_at DESC
                """.formatted(placeholders(scopes.size())), scopes.toArray());
    }

    /**
     * Maps the meld rows first, then resolves their projects and loads their sources in batches.
     * Row mapping must not query: outside a transaction each query borrows its own pooled
     * connection, so a lookup per row held one connection while waiting for another, and readers
     * holding every connection that way waited on each other until the pool timed out.
     */
    private List<ProjectSavedMeld> savedMelds(String sql, Object... args) {
        List<SavedMeldRow> rows = jdbcTemplate.query(sql, this::mapSavedMeldRow, args);
        if (rows.isEmpty()) {
            return List.of();
        }
        ProjectAliasSnapshot aliases =
                aliasesFor(rows.stream().map(SavedMeldRow::storedKey).toList());
        Map<String, List<ProjectMeldSessionRef>> sources =
                meldInputs(rows.stream().map(SavedMeldRow::id).toList(), this::mapMeldSessionRef);

        return rows.stream()
                .map(row -> row.toSavedMeld(aliases, sources.getOrDefault(row.id(), List.of())))
                .toList();
    }

    /** One alias snapshot for every row, read only when some row has a project to resolve. */
    private ProjectAliasSnapshot aliasesFor(List<String> storedKeys) {
        return storedKeys.stream().anyMatch(Objects::nonNull) ? aliasService.snapshot() : null;
    }

    /**
     * Loads the ordered inputs of the given melds, keyed by meld id, in batched queries. A NULL id,
     * which only hand-edited SQLite data can hold, has no inputs and keeps its row readable.
     */
    private <T> Map<String, List<T>> meldInputs(Collection<String> meldIds, RowMapper<T> mapper) {
        List<String> ids = meldIds.stream().filter(Objects::nonNull).distinct().toList();
        Map<String, List<T>> inputs = new HashMap<>();
        for (int from = 0; from < ids.size(); from += MELD_INPUT_BATCH) {
            List<String> batch = ids.subList(from, Math.min(ids.size(), from + MELD_INPUT_BATCH));
            List<Map.Entry<String, T>> rows = jdbcTemplate.query(
                    MELD_INPUTS_SQL.formatted(placeholders(batch.size())),
                    (rs, rowNum) -> Map.entry(rs.getString("meld_id"), mapper.mapRow(rs, rowNum)),
                    batch.toArray());
            for (Map.Entry<String, T> row : rows) {
                inputs.computeIfAbsent(row.getKey(), id -> new ArrayList<>()).add(row.getValue());
            }
        }

        return inputs;
    }

    /** Fills the source sessions of saved-meld blocks once the timeline query has finished. */
    private List<ProjectTimelineBlock> withMeldSources(List<ProjectTimelineBlock> blocks) {
        List<String> meldIds = blocks.stream()
                .filter(block -> "saved_meld".equals(block.sourceType()))
                .map(ProjectTimelineBlock::id)
                .toList();
        if (meldIds.isEmpty()) {
            return blocks;
        }
        Map<String, List<ProjectMeldSessionRef>> sources = meldInputs(meldIds, this::mapMeldSessionRef);

        return blocks.stream()
                .map(block -> "saved_meld".equals(block.sourceType())
                        ? withSourceSessions(block, sources.getOrDefault(block.id(), List.of()))
                        : block)
                .toList();
    }

    private static ProjectTimelineBlock withSourceSessions(
            ProjectTimelineBlock block, List<ProjectMeldSessionRef> sourceSessions) {
        return new ProjectTimelineBlock(
                block.id(),
                block.sourceType(),
                block.blockType(),
                block.headline(),
                block.text(),
                block.eventType(),
                block.role(),
                block.source(),
                block.clientSessionId(),
                block.sessionId(),
                block.sessionTitle(),
                block.cwd(),
                block.toolName(),
                block.toolInputJson(),
                block.toolOutputJson(),
                block.metadata(),
                block.observedAt(),
                sourceSessions);
    }

    /** A session_melds row as stored, before its project resolves and its inputs load. */
    private record SavedMeldRow(
            String id,
            String storedKey,
            String title,
            String body,
            String provider,
            String model,
            String promptVersion,
            String executionMode,
            boolean savedFromPreview,
            Map<String, Object> metadata,
            Instant createdAt) {

        private ProjectSavedMeld toSavedMeld(ProjectAliasSnapshot aliases, List<ProjectMeldSessionRef> sessions) {
            String canonicalKey = storedKey == null ? null : aliases.resolve(storedKey);

            return new ProjectSavedMeld(
                    id,
                    canonicalKey == null ? null : ProjectKeyCodec.encode(canonicalKey),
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
                    sessions);
        }
    }

    /** A saved braid row as stored, before its project resolves and its inputs load. */
    private record BraidRow(
            String id, String storedKey, String title, String body, String provider, String model, Instant createdAt) {}

    private record RawSessionSummary(String scopeKey, long sessionCount, Instant firstSeenAt, Instant lastSeenAt) {}

    private record RawMeldSummary(String scopeKey, long savedMeldCount, Instant firstSeenAt, Instant lastSeenAt) {}

    private static final class MutableSummary {
        private final String canonicalKey;
        private long sessionCount;
        private long eventCount;
        private long savedMeldCount;
        private Instant firstSeenAt;
        private Instant lastSeenAt;

        private MutableSummary(String canonicalKey) {
            this.canonicalKey = canonicalKey;
        }

        private void include(RawSessionSummary raw) {
            sessionCount += raw.sessionCount();
            includeTime(raw.firstSeenAt(), raw.lastSeenAt());
        }

        private void include(RawMeldSummary raw) {
            savedMeldCount += raw.savedMeldCount();
            includeTime(raw.firstSeenAt(), raw.lastSeenAt());
        }

        private void includeTime(Instant first, Instant last) {
            if (first != null && (firstSeenAt == null || first.isBefore(firstSeenAt))) {
                firstSeenAt = first;
            }
            if (last != null && (lastSeenAt == null || last.isAfter(lastSeenAt))) {
                lastSeenAt = last;
            }
        }

        private ProjectSummary toSummary(List<ProjectScope> scopes) {
            return new ProjectSummary(
                    ProjectKeyCodec.encode(canonicalKey),
                    canonicalKey,
                    ProjectKeyCodec.labelFor(canonicalKey),
                    sessionCount,
                    eventCount,
                    savedMeldCount,
                    firstSeenAt,
                    lastSeenAt,
                    scopes);
        }
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static Instant parseInstant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }

    private AgentSession mapSession(ResultSet rs, int rowNum) throws SQLException {
        return new AgentSession(
                rs.getString("id"),
                rs.getString("source"),
                rs.getString("client_session_id"),
                rs.getString("title"),
                rs.getString("cwd"),
                rs.getString("summary"),
                Instant.parse(rs.getString("started_at")),
                Instant.parse(rs.getString("last_seen_at")),
                rs.getLong("event_count"),
                rs.getString("spawned_by"),
                rs.getString("first_human_turn"));
    }

    private ProjectTimelineBlock mapTimelineBlock(ResultSet rs, int rowNum) throws SQLException {
        String sourceType = rs.getString("source_type");
        if ("saved_meld".equals(sourceType)) {
            return mapSavedMeldTimelineBlock(rs);
        }
        Map<String, Object> metadata = fromJsonMap(rs.getString("metadata_json"));
        String eventType = rs.getString("event_type");
        String role = rs.getString("role");
        String text = rs.getString("text");
        String toolName = rs.getString("tool_name");
        String blockType = blockType(eventType, role, toolName, metadata);

        return new ProjectTimelineBlock(
                rs.getString("id"),
                sourceType == null || sourceType.isBlank() ? "raw_event" : sourceType,
                blockType,
                headline(blockType, eventType, text, toolName, metadata),
                text,
                eventType,
                role,
                rs.getString("source"),
                rs.getString("client_session_id"),
                rs.getString("session_id"),
                rs.getString("session_title"),
                rs.getString("cwd"),
                toolName,
                rs.getString("tool_input_json"),
                rs.getString("tool_output_json"),
                metadata,
                Instant.parse(rs.getString("observed_at")),
                List.of());
    }

    /** Its source sessions stay empty here; withMeldSources fills them after the timeline query. */
    private ProjectTimelineBlock mapSavedMeldTimelineBlock(ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        Map<String, Object> metadata = new LinkedHashMap<>(fromJsonMap(rs.getString("metadata_json")));
        metadata.put("provider", rs.getString("meld_provider"));
        metadata.put("model", rs.getString("meld_model"));
        metadata.put("promptVersion", rs.getString("meld_prompt_version"));
        metadata.put("executionMode", rs.getString("meld_execution_mode"));
        metadata.put("savedFromPreview", rs.getInt("meld_saved_from_preview") != 0);
        metadata.put("createdAt", rs.getString("observed_at"));

        return new ProjectTimelineBlock(
                id,
                "saved_meld",
                "synthesis",
                rs.getString("meld_title"),
                rs.getString("text"),
                rs.getString("event_type"),
                rs.getString("role"),
                rs.getString("source"),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                metadata,
                Instant.parse(rs.getString("observed_at")),
                List.of());
    }

    private CaptureRow mapTrajectoryEventCapture(ResultSet rs, int rowNum) throws SQLException {
        return new CaptureRow(
                rs.getString("id"),
                "raw_event",
                rs.getString("event_type"),
                rs.getString("session_id"),
                rs.getString("session_title"),
                rs.getString("client_session_id"),
                rs.getString("source"),
                null,
                rs.getString("text"),
                fromJsonMap(rs.getString("metadata_json")),
                Instant.parse(rs.getString("observed_at")));
    }

    private CaptureRow mapMeldCapture(ResultSet rs, int rowNum) throws SQLException {
        return new CaptureRow(
                rs.getString("id"),
                "saved_meld",
                "SavedMeld",
                null,
                null,
                null,
                "meld",
                rs.getString("title"),
                rs.getString("body"),
                fromJsonMap(rs.getString("metadata_json")),
                Instant.parse(rs.getString("created_at")));
    }

    private TaskRow mapTrajectoryTask(ResultSet rs, int rowNum) throws SQLException {
        return new TaskRow(
                rs.getString("id"),
                rs.getString("title"),
                rs.getString("status"),
                rs.getInt("priority"),
                Instant.parse(rs.getString("updated_at")));
    }

    private SavedMeldRow mapSavedMeldRow(ResultSet rs, int rowNum) throws SQLException {
        return new SavedMeldRow(
                rs.getString("id"),
                rs.getString("project_key"),
                rs.getString("title"),
                rs.getString("body"),
                rs.getString("provider"),
                rs.getString("model"),
                rs.getString("prompt_version"),
                rs.getString("execution_mode"),
                rs.getInt("saved_from_preview") != 0,
                fromJsonMap(rs.getString("metadata_json")),
                Instant.parse(rs.getString("created_at")));
    }

    /** A meld input row from MELD_INPUTS_SQL, preferring the session provenance captured at save. */
    private ProjectMeldSessionRef mapMeldSessionRef(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> snapshot = inputSnapshot(rs.getString("input_metadata"));
        boolean captured = capturedProvenance(snapshot);

        return new ProjectMeldSessionRef(
                rs.getString("session_id"),
                captured ? (String) snapshot.get("source") : rs.getString("source"),
                captured ? (String) snapshot.get("clientSessionId") : rs.getString("client_session_id"),
                rs.getString("title"),
                captured ? (String) snapshot.get("cwd") : rs.getString("cwd"),
                rs.getLong("event_count"),
                parseInstant(rs.getString("started_at")),
                parseInstant(rs.getString("last_seen_at")));
    }

    /** A meld input row from MELD_INPUTS_SQL, naming where its provenance came from. */
    private BraidReader.Source mapBraidSource(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> snapshot = inputSnapshot(rs.getString("input_metadata"));
        boolean captured = capturedProvenance(snapshot);
        String basis =
                captured ? "save_snapshot" : rs.getString("existing_id") == null ? "unavailable" : "current_session";

        return new BraidReader.Source(
                rs.getString("session_id"),
                captured ? (String) snapshot.get("source") : rs.getString("source"),
                captured ? (String) snapshot.get("clientSessionId") : rs.getString("client_session_id"),
                captured ? (String) snapshot.get("cwd") : rs.getString("cwd"),
                basis);
    }

    /** Input metadata stored as a JSON null reads as no snapshot. */
    private Map<String, Object> inputSnapshot(String json) {
        Map<String, Object> snapshot = fromJsonMap(json);

        return snapshot == null ? Map.of() : snapshot;
    }

    private static boolean capturedProvenance(Map<String, Object> snapshot) {
        return Integer.valueOf(1).equals(snapshot.get("provenanceVersion"))
                && snapshot.get("source") instanceof String
                && snapshot.get("clientSessionId") instanceof String
                && snapshot.containsKey("cwd")
                && (snapshot.get("cwd") == null || snapshot.get("cwd") instanceof String);
    }

    private ProjectMeldSessionRef mapSessionRef(ResultSet rs, int rowNum) throws SQLException {
        return new ProjectMeldSessionRef(
                rs.getString("id"),
                rs.getString("source"),
                rs.getString("client_session_id"),
                rs.getString("title"),
                rs.getString("cwd"),
                rs.getLong("event_count"),
                Instant.parse(rs.getString("started_at")),
                Instant.parse(rs.getString("last_seen_at")));
    }

    private String blockType(String eventType, String role, String toolName, Map<String, Object> metadata) {
        String type = lower(eventType);
        String kind = lower(metadata.get("kind"));
        if ("decision".equals(kind) || "decision".equals(type)) {
            return "decision";
        }
        if ("handoff".equals(kind) || "handoff".equals(type)) {
            return "handoff";
        }
        if (type.contains("error") || type.contains("fail")) {
            return "error";
        }
        if (toolName != null && !toolName.isBlank() || type.contains("tool")) {
            return "tool";
        }
        if ("assistant".equals(lower(role))) {
            return "assistant";
        }

        return "event";
    }

    private String headline(
            String blockType, String eventType, String text, String toolName, Map<String, Object> metadata) {
        Object structured =
                switch (blockType) {
                    case "decision" -> metadata.get("decision");
                    case "handoff" -> metadata.get("contextSummary");
                    default -> null;
                };
        if (structured instanceof String value && !value.isBlank()) {
            return firstLine(value);
        }
        if (text != null && !text.isBlank()) {
            return firstLine(text);
        }
        if (toolName != null && !toolName.isBlank()) {
            return toolName;
        }

        return eventType == null || eventType.isBlank() ? "Event" : eventType;
    }

    private Map<String, Object> fromJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(json, MAP_TYPE);

            return parsed == null ? Map.of() : parsed;
        } catch (JsonProcessingException ex) {
            return Map.of("unparsed", json);
        }
    }

    private String toJson(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Meld metadata must be JSON-serializable.", ex);
        }
    }

    private static String firstLine(String value) {
        int newline = value.indexOf('\n');

        return newline >= 0 ? value.substring(0, newline) : value;
    }

    private static String lower(Object value) {
        return value == null ? "" : String.valueOf(value).toLowerCase();
    }
}
