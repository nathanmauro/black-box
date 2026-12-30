package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.nathan.sbaagentic.query.EventQuery;
import dev.nathan.sbaagentic.query.EventQuery.Field;
import dev.nathan.sbaagentic.query.ProjectEventScan;
import dev.nathan.sbaagentic.query.SqlInstant;
import dev.nathan.sbaagentic.query.SqlLike;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.BranchHandoffs;
import dev.nathan.sbaagentic.recording.CaptureIdConflictException;
import dev.nathan.sbaagentic.recording.DashboardStats;
import dev.nathan.sbaagentic.recording.EventFacetCounts;
import dev.nathan.sbaagentic.recording.EventFeedItem;
import dev.nathan.sbaagentic.recording.EventFeedResponse;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventProject;
import dev.nathan.sbaagentic.recording.EventTextExcerpt;
import dev.nathan.sbaagentic.recording.EventTextIndex;
import dev.nathan.sbaagentic.recording.EventTypes;
import dev.nathan.sbaagentic.recording.HumanTurns;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import dev.nathan.sbaagentic.recording.SessionHeader;
import dev.nathan.sbaagentic.recording.SqliteReadInterrupt;
import dev.nathan.sbaagentic.recording.StorageStats;
import dev.nathan.sbaagentic.recording.TitleRank;
import dev.nathan.sbaagentic.recording.Titles;
import dev.nathan.sbaagentic.recording.TurnFollowup;
import dev.nathan.sbaagentic.recording.internal.application.port.RecordingStore;
import dev.nathan.sbaagentic.recording.internal.domain.CommandOutputReceipt;
import jakarta.annotation.PostConstruct;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
@DependsOnDatabaseInitialization
public class RecordingSqlStore implements RecordingStore, RecordingCatalog, BranchHandoffs {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    // Stay below SQLite's legacy 999-bind limit; PostgreSQL uses the same bounded query shape.
    private static final int SESSION_HEADER_BATCH_SIZE = 500;

    // Arms are ordered cheapest-first on purpose: SQLite short-circuits OR left-to-right, and in
    // an agent_events row the huge tool JSON columns sit between tool_name and metadata_json, so
    // an arm touching metadata_json walks the row's overflow chain. On the live corpus ~91% of
    // rows match `tool_name IS NOT NULL` and never reach the expensive arms — measured 10x faster
    // for full-corpus scans (facet counts) with identical semantics.
    private static final String MEANINGFUL_EVENT_PREDICATE = """
        (
          e.tool_name IS NOT NULL
          OR lower(coalesce(e.event_type, '')) IN ('decision', 'handoff')
          OR lower(coalesce(e.event_type, '')) LIKE '%tool%'
          OR lower(coalesce(e.event_type, '')) LIKE '%error%'
          OR lower(coalesce(e.event_type, '')) LIKE '%fail%'
          OR (lower(coalesce(e.role, '')) = 'assistant' AND trim(coalesce(e.text, '')) <> '')
          OR lower(coalesce(e.metadata_json, '')) LIKE '%"kind":"decision"%'
          OR lower(coalesce(e.metadata_json, '')) LIKE '%"kind":"handoff"%'
        )
        """;

    private static final String SESSION_CANONICAL_CWD_SQL = """
        CASE
          WHEN s.cwd IS NULL OR trim(s.cwd) = '' THEN '__no_project__'
          WHEN rtrim(trim(s.cwd), '/') = '' THEN '/'
          ELSE rtrim(trim(s.cwd), '/')
        END
        """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final ObjectReader exactLegacyHookReader;
    private final Clock clock;
    private final EventFtsIndex ftsIndex;
    private final CommandPayloadStore commandPayloads;
    private final boolean postgres;
    private final SqlInstant observedTime;
    private final TransactionOperations writes;
    private final TransactionOperations streamReads;
    private static final Duration FEED_SLOT_WAIT = Duration.ofSeconds(2);

    private final Semaphore sqliteFacetSlot = new Semaphore(1);
    private final Semaphore sqliteFeedSlots = new Semaphore(2);
    private Duration countDeadline = Duration.ofSeconds(5);
    private Duration feedDeadline = Duration.ofSeconds(20);

    public RecordingSqlStore(
            JdbcTemplate jdbcTemplate, ObjectMapper objectMapper, Clock clock, EventFtsIndex ftsIndex) {
        this(
                jdbcTemplate,
                objectMapper,
                clock,
                ftsIndex,
                "sqlite",
                new TransactionTemplate(new SqliteTransactionManager(jdbcTemplate.getDataSource())));
    }

    public RecordingSqlStore(
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            Clock clock,
            EventFtsIndex fts,
            String backend,
            TransactionOperations writes) {
        this(jdbc, mapper, clock, fts, backend, writes, null);
    }

    @Autowired
    public RecordingSqlStore(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            EventFtsIndex ftsIndex,
            @Value("${sba.storage.backend:sqlite}") String backend,
            TransactionOperations writes,
            CommandPayloadStore commandPayloads) {
        this.writes = writes;
        this.streamReads = readOnlyTwin(writes);
        this.commandPayloads = commandPayloads;
        this.postgres = "postgres".equals(backend);
        this.observedTime = SqlInstant.column("e.observed_at", postgres);
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.exactLegacyHookReader =
                objectMapper.readerFor(MAP_TYPE).at("/rawHook").with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.clock = clock;
        this.ftsIndex = ftsIndex;
    }

    /**
     * Stream feed and count reads take their slot first and only then open the read-only
     * transaction, because beginning it leases a pooled reader: a request queued for a slot must
     * not hold a connection while it waits. The twin shares the writes' transaction manager.
     */
    private static TransactionOperations readOnlyTwin(TransactionOperations writes) {
        if (writes instanceof TransactionTemplate template && template.getTransactionManager() != null) {
            TransactionTemplate reads = new TransactionTemplate(template.getTransactionManager());
            reads.setReadOnly(true);

            return reads;
        }

        // Never borrow an unknown read-write transaction for a read: on SQLite it takes the writer lock.
        return TransactionOperations.withoutTransaction();
    }

    /** Longest a Stream filter-count read may hold a SQLite connection before it reports a timeout. */
    @Value("${sba.stream.count-deadline:5s}")
    void setCountDeadline(Duration countDeadline) {
        this.countDeadline = countDeadline;
    }

    /** Longest a Stream feed page may hold a SQLite connection before it fails with a timeout. */
    @Value("${sba.stream.feed-deadline:20s}")
    void setFeedDeadline(Duration feedDeadline) {
        this.feedDeadline = feedDeadline;
    }

    /**
     * Idempotent migration for databases created before title ranking existed.
     * {@code schema.sql} runs on every startup, and SQLite has no
     * {@code ADD COLUMN IF NOT EXISTS}, so the column add lives here. Fresh
     * databases already get {@code title_rank} from the CREATE statement and
     * skip this entirely.
     */
    @PostConstruct
    public void ensureSchema() {
        StreamPositionStore.initialize(jdbcTemplate, writes);
        ensureSessionTimeIndex();
        if (postgres) {
            new EventProjectMigration(jdbcTemplate, objectMapper, true).initialize(writes);
            ensureTimeIndexes();

            return;
        }
        // WAL lets concurrent agents (a Claude hook and a Codex hook firing at once) read while one
        // writes, instead of serializing behind a global lock. It is a persistent property of the
        // database file, so setting it once per boot is enough. Writers still take turns:
        // busy_timeout (set per connection in application.yml) makes one wait for another, and
        // SqliteTransactionManager begins read-write transactions IMMEDIATE so that the wait applies.
        jdbcTemplate.execute("PRAGMA journal_mode=WAL");
        List<String> broadcastColumns =
                jdbcTemplate.queryForList("SELECT name FROM pragma_table_info('project_broadcasts')", String.class);
        if (!broadcastColumns.isEmpty() && !broadcastColumns.contains("ttl_explicit")) {
            jdbcTemplate.execute("ALTER TABLE project_broadcasts ADD COLUMN ttl_explicit BOOLEAN");
        }
        if (!broadcastColumns.isEmpty()) {
            for (String field : List.of(
                    "opening_source",
                    "opening_client_session_id",
                    "clearing_source",
                    "clearing_client_session_id",
                    "closure_method")) {
                if (!broadcastColumns.contains(field)) {
                    jdbcTemplate.execute("ALTER TABLE project_broadcasts ADD COLUMN " + field + " TEXT");
                }
            }
        }
        List<Map<String, Object>> columns = jdbcTemplate.queryForList("PRAGMA table_info(agent_sessions)");
        if (columns.isEmpty()) {
            return;
        }
        boolean hasTitleRank =
                columns.stream().anyMatch(column -> "title_rank".equalsIgnoreCase(String.valueOf(column.get("name"))));
        if (!hasTitleRank) {
            jdbcTemplate.execute(
                    "ALTER TABLE agent_sessions ADD COLUMN title_rank INTEGER NOT NULL DEFAULT " + TitleRank.FALLBACK);
            // Existing titles predate ranking; protect them so only an AI retitle replaces them.
            jdbcTemplate.update("UPDATE agent_sessions SET title_rank = ?", TitleRank.LEGACY);
        }
        boolean hasSpawnedBy =
                columns.stream().anyMatch(column -> "spawned_by".equalsIgnoreCase(String.valueOf(column.get("name"))));
        if (!hasSpawnedBy) {
            jdbcTemplate.execute("ALTER TABLE agent_sessions ADD COLUMN spawned_by TEXT");
        }
        boolean hasFirstHumanTurn = columns.stream()
                .anyMatch(column -> "first_human_turn".equalsIgnoreCase(String.valueOf(column.get("name"))));
        if (!hasFirstHumanTurn) {
            jdbcTemplate.execute("ALTER TABLE agent_sessions ADD COLUMN first_human_turn TEXT");
        }
        boolean hasSummarySource = columns.stream()
                .anyMatch(column -> "summary_source".equalsIgnoreCase(String.valueOf(column.get("name"))));
        if (!hasSummarySource) {
            jdbcTemplate.execute("ALTER TABLE agent_sessions ADD COLUMN summary_source TEXT");
        }
        List<Map<String, Object>> eventColumns = jdbcTemplate.queryForList("PRAGMA table_info(agent_events)");
        if (eventColumns.isEmpty()) {
            return;
        }
        boolean hasHumanText = eventColumns.stream()
                .anyMatch(column -> "human_text".equalsIgnoreCase(String.valueOf(column.get("name"))));
        if (!hasHumanText) {
            jdbcTemplate.execute("ALTER TABLE agent_events ADD COLUMN human_text TEXT");
        }
        // Created here, not in schema.sql, because schema.sql runs before the column exists on an
        // upgraded database.
        jdbcTemplate.execute("""
            CREATE INDEX IF NOT EXISTS idx_agent_events_human
                ON agent_events (observed_at DESC, id DESC) WHERE human_text IS NOT NULL
            """);
        new EventProjectMigration(jdbcTemplate, objectMapper, false).initialize(writes);
        ensureTimeIndexes();
    }

    private void ensureTimeIndexes() {
        String columns = SqlInstant.column("observed_at", postgres).indexColumns();
        // Additive derived indexes: canonical timestamps and the existing raw-time indexes stay
        // intact. SQLite requires index expressions to match the querying expressions exactly.
        jdbcTemplate.execute(
                "CREATE INDEX IF NOT EXISTS idx_agent_events_chronology_v1 ON agent_events (" + columns + ")");
        jdbcTemplate.execute(
                "CREATE INDEX IF NOT EXISTS idx_agent_events_session_chronology_v1 ON agent_events (session_id, "
                        + columns + ")");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_agent_events_human_chronology_v1 ON agent_events ("
                + columns + ") WHERE human_text IS NOT NULL");
    }

    /**
     * Persists an event together with its session as one atomic unit. The session upsert, the event
     * insert, and the event-count bump either all land or none do, so a crash mid-ingest can never
     * leave a session whose count disagrees with its events.
     */
    @Transactional
    @Override
    public RecordingStore.Persisted persistEvent(
            EventIngestRequest request, Instant observedAt, String title, int titleRank) {
        CommandOutputReceipt receipt = CommandOutputReceipt.from(request, this::toJson);
        CommandPayloadStore.Prepared archive = null;
        if (receipt != null) {
            archive = commandPayloads == null ? null : commandPayloads.prepare(receipt.archiveCandidate());
            request = receipt.eventForInsert(archive != null);
            if (titleRank == TitleRank.TEXT) {
                title = Titles.sanitize(request.toolName() + " via " + request.eventType());
                titleRank = TitleRank.TOOL;
            }
        }
        String humanText = HumanTurns.extract(request.eventType(), blankToNull(request.text()))
                .orElse(null);
        SessionForAppend session = findOrCreateSession(request, observedAt, title, titleRank, humanText);
        AgentEvent event = saveEvent(request, session, observedAt, humanText);
        AgentSession updated = advanceSession(session, observedAt);
        if (archive != null && !commandPayloads.retainPrepared(event.id(), archive)) {
            throw new IllegalStateException("New event could not retain its prepared command output");
        }

        return new RecordingStore.Persisted(updated, event);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> nextAction(List<String> scopes, String branch, Instant since, Instant asOf) {
        if (scopes.isEmpty() || !BranchHandoffs.valid(branch)) {
            return Optional.empty();
        }
        var args = new ArrayList<Object>(scopes);
        args.add(branch);
        args.add(SqlInstant.key(since));
        args.add(SqlInstant.key(asOf));
        String sql = """
            SELECT e.metadata_json FROM branch_handoffs h JOIN agent_events e ON e.id = h.event_id
            WHERE h.project_scope IN (%s) AND h.branch = ? AND h.observed_key BETWEEN ? AND ?
            ORDER BY h.observed_key DESC, h.stream_position DESC LIMIT 1
            """.formatted(String.join(",", Collections.nCopies(scopes.size(), "?")));
        List<String> metadata = jdbcTemplate.queryForList(sql, String.class, args.toArray());

        return metadata.stream()
                .findFirst()
                .map(this::fromJsonMap)
                .map(row -> row.get("nextAction"))
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .filter(action -> !action.isBlank());
    }

    @Override
    public Optional<String> retainedCommandOutput(String eventId) {
        return commandPayloads == null ? Optional.empty() : commandPayloads.read(eventId);
    }

    @Transactional
    @Override
    public RecordingStore.IdempotentPersisted persistIdempotentEvent(
            String captureId,
            String requestHash,
            EventIngestRequest request,
            Instant observedAt,
            String title,
            int titleRank) {
        // Reserve before any reads/session writes. Concurrent PostgreSQL inserts wait on this
        // key; on SQLite the transaction already holds the writer lock from BEGIN IMMEDIATE.
        int reserved = jdbcTemplate.update("""
            INSERT INTO event_capture_receipts (source, client_session_id, capture_id, request_hash)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (source, client_session_id, capture_id) DO NOTHING
            """, request.source(), request.clientSessionId(), captureId, requestHash);
        if (reserved == 0) {
            // Read the receipt, then its event and session: row mappers never query.
            CaptureReceipt receipt = jdbcTemplate.queryForObject(
                    """
                    SELECT request_hash, event_id FROM event_capture_receipts
                     WHERE source = ? AND client_session_id = ? AND capture_id = ?
                    """,
                    (row, rowNum) -> new CaptureReceipt(row.getString("request_hash"), row.getString("event_id")),
                    request.source(),
                    request.clientSessionId(),
                    captureId);
            if (!requestHash.equals(receipt.requestHash())) {
                throw new CaptureIdConflictException();
            }
            AgentEvent event = findEventById(receipt.eventId())
                    .orElseThrow(() -> new IllegalStateException("Capture receipt has no canonical event."));
            AgentSession session = findSessionById(event.sessionId()).orElseThrow();

            return new RecordingStore.IdempotentPersisted(new RecordingStore.Persisted(session, event), true);
        }
        RecordingStore.Persisted persisted = persistEvent(request, observedAt, title, titleRank);
        int bound = jdbcTemplate.update(
                """
                UPDATE event_capture_receipts SET event_id = ?
                 WHERE source = ? AND client_session_id = ? AND capture_id = ?
                """, persisted.event().id(), request.source(), request.clientSessionId(), captureId);
        if (bound != 1) {
            throw new IllegalStateException("Unable to bind capture receipt to its canonical event.");
        }

        return new RecordingStore.IdempotentPersisted(persisted, false);
    }

    @Transactional
    @Override
    public RecordingStore.Persisted persistDecisionReplacement(
            EventIngestRequest request,
            Instant observedAt,
            String title,
            int titleRank,
            String supersedes,
            List<String> projectScopes) {
        if (projectScopes == null || projectScopes.isEmpty()) {
            throw new IllegalArgumentException("A decision replacement requires a project.");
        }
        // This INSERT is the first database operation. SQLite already holds its writer lock from
        // BEGIN IMMEDIATE; PostgreSQL's unique constraint serializes contenders for the same target.
        // No event/session or relation survives an invalid target or failed event persistence.
        String repoValue = postgres ? "e.metadata_json::jsonb ->> 'repo'" : "json_extract(e.metadata_json, '$.repo')";
        String project = "coalesce(nullif(trim(" + repoValue + "), ''), s.cwd)";
        String canonicalProject =
                "CASE WHEN rtrim(trim(" + project + "), '/') = '' THEN '/' ELSE rtrim(trim(" + project + "), '/') END";
        List<Object> args = new ArrayList<>();
        args.add(observedAt.toString());
        args.add(supersedes);
        args.addAll(projectScopes);
        int reserved = jdbcTemplate.update(
                """
                INSERT INTO decision_replacements (superseded_event_id, created_at)
                SELECT e.id, ? FROM agent_events e JOIN agent_sessions s ON s.id = e.session_id
                 WHERE e.id = ? AND e.event_type = 'Decision' AND %s IN (%s)
                ON CONFLICT (superseded_event_id) DO NOTHING
                """.formatted(canonicalProject, String.join(",", Collections.nCopies(projectScopes.size(), "?"))),
                args.toArray());
        if (reserved != 1) {
            throw new IllegalArgumentException(
                    "Replacement target must be an existing, current Decision in the same logical project.");
        }
        RecordingStore.Persisted persisted = persistEvent(request, observedAt, title, titleRank);
        int bound = jdbcTemplate.update(
                "UPDATE decision_replacements SET superseding_event_id = ? WHERE superseded_event_id = ? AND"
                        + " superseding_event_id IS NULL",
                persisted.event().id(),
                supersedes);
        if (bound != 1) {
            throw new IllegalStateException("Unable to bind decision replacement.");
        }

        return persisted;
    }

    private record SessionForAppend(String id, Instant lastSeenAt, String cwd) {}

    private SessionForAppend findOrCreateSession(
            EventIngestRequest request, Instant observedAt, String title, int titleRank, String humanText) {
        // One atomic upsert: insert a fresh session, or — when (source, client_session_id) already
        // exists — acquire its write lock and upgrade the title only if this event carries a strictly
        // higher-ranked one. ON CONFLICT makes find-or-create race-free: two concurrent first events
        // for the same session can't double-insert or trip the UNIQUE constraint. started_at and
        // event_count are set only on insert, so an existing session keeps its origin and count.
        // spawned_by is stamped on insert and COALESCE-preserved on conflict: once a session knows
        // its parent, later events (which carry no parent ref) can never clear or overwrite it.
        String id = UUID.randomUUID().toString();
        String spawnedBy = spawnedByFrom(request);

        return jdbcTemplate.queryForObject(
                """
                INSERT INTO agent_sessions (
                    id, source, client_session_id, title, title_rank, cwd, spawned_by, started_at, last_seen_at, event_count,
                    first_human_turn
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
                ON CONFLICT (source, client_session_id) DO UPDATE SET
                    cwd = COALESCE(excluded.cwd, agent_sessions.cwd),
                    spawned_by = COALESCE(agent_sessions.spawned_by, excluded.spawned_by),
                    first_human_turn = COALESCE(agent_sessions.first_human_turn, excluded.first_human_turn),
                    title = CASE WHEN excluded.title_rank > agent_sessions.title_rank
                                 THEN excluded.title ELSE agent_sessions.title END,
                    title_rank = CASE WHEN excluded.title_rank > agent_sessions.title_rank
                                      THEN excluded.title_rank ELSE agent_sessions.title_rank END
                RETURNING id, last_seen_at, cwd
                """,
                (row, rowNum) -> new SessionForAppend(
                        row.getString("id"), Instant.parse(row.getString("last_seen_at")), row.getString("cwd")),
                id,
                request.source(),
                request.clientSessionId(),
                title,
                titleRank,
                blankToNull(request.cwd()),
                spawnedBy,
                observedAt.toString(),
                observedAt.toString(),
                humanText);
    }

    /**
     * Lineage stamp: only SubagentStart/SubagentStop events carry a parent reference in metadata.
     * Event-type matching routes through the shared {@link EventTypes#normalize(String)} so this
     * agrees with {@code EventIngestService} and {@code SubagentLinkListener}.
     */
    private static String spawnedByFrom(EventIngestRequest request) {
        String type = EventTypes.normalize(request.eventType());
        if (!"subagentstart".equals(type) && !"subagentstop".equals(type)) {
            return null;
        }
        Object parent = request.metadata() == null ? null : request.metadata().get("parentClientSessionId");
        if (parent instanceof String value && !value.isBlank()) {
            return value.trim();
        }

        return null;
    }

    private AgentEvent saveEvent(
            EventIngestRequest request, SessionForAppend session, Instant observedAt, String humanText) {
        String sessionId = session.id();
        long position = StreamPositionStore.allocate(jdbcTemplate);
        AgentEvent event = new AgentEvent(
                UUID.randomUUID().toString(),
                sessionId,
                request.source(),
                request.clientSessionId(),
                blankToNull(request.turnId()),
                request.eventType(),
                blankToNull(request.role()),
                blankToNull(request.text()),
                blankToNull(request.toolName()),
                toJson(request.toolInput()),
                toJson(request.toolOutput()),
                request.metadata() == null ? Map.of() : request.metadata(),
                observedAt,
                humanText);

        EventProject project = EventProject.of(event.metadata().get("repo"), request.cwd(), session.cwd());
        jdbcTemplate.update(
                """
                INSERT INTO agent_events (
                    id, session_id, source, client_session_id, turn_id, event_type, role, text,
                    tool_name, tool_input_json, tool_output_json, metadata_json, observed_at, human_text,
                    recorded_project, project_key
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                event.id(),
                event.sessionId(),
                event.source(),
                event.clientSessionId(),
                event.turnId(),
                event.eventType(),
                event.role(),
                event.text(),
                event.toolName(),
                event.toolInputJson(),
                event.toolOutputJson(),
                toJson(event.metadata()),
                event.observedAt().toString(),
                event.humanText(),
                project.recorded(),
                project.key());

        jdbcTemplate.update(
                "INSERT INTO event_stream_positions(position, event_id) VALUES (?, ?)", position, event.id());

        if ("Handoff".equals(event.eventType())
                && "handoff".equals(event.metadata().get("kind"))
                && request.cwd() != null
                && !request.cwd().isBlank()
                && event.metadata().get("branch") instanceof String branch
                && BranchHandoffs.valid(branch)
                && !branch.contains("[REDACTED]")) {
            jdbcTemplate.update("""
                INSERT INTO branch_handoffs(event_id, project_scope, branch, observed_key, stream_position)
                VALUES (?, coalesce(nullif(rtrim(trim(?), '/'), ''), '/'), ?, ?, ?)
                """, event.id(), request.cwd().trim(), branch, SqlInstant.key(observedAt), position);
        }

        return event;
    }

    private AgentSession advanceSession(SessionForAppend session, Instant observedAt) {
        // The session upsert above holds the SQLite writer/PostgreSQL row lock until this
        // transaction commits. Compare parsed instants: variable-precision ISO timestamps do
        // not sort chronologically as strings, and database date functions can lose nanos.
        Instant lastSeenAt = session.lastSeenAt().isAfter(observedAt) ? session.lastSeenAt() : observedAt;

        return jdbcTemplate.queryForObject("""
            UPDATE agent_sessions
               SET event_count = event_count + 1,
                   last_seen_at = ?
             WHERE id = ?
            RETURNING id, source, client_session_id, title, cwd, summary, started_at, last_seen_at,
                      event_count, spawned_by, first_human_turn
            """, this::mapSession, lastSeenAt.toString(), session.id());
    }

    @Transactional(readOnly = true)
    public Optional<AgentSession> findSession(String source, String clientSessionId) {
        try {
            return Optional.ofNullable(jdbcTemplate.queryForObject("""
                SELECT id, source, client_session_id, title, cwd, summary, started_at, last_seen_at, event_count, spawned_by,
                       first_human_turn
                  FROM agent_sessions
                 WHERE source = ? AND client_session_id = ?
                """, this::mapSession, source, clientSessionId));
        } catch (EmptyResultDataAccessException ex) {
            return Optional.empty();
        }
    }

    @Transactional(readOnly = true)
    public Optional<AgentSession> findSessionById(String id) {
        try {
            return Optional.ofNullable(jdbcTemplate.queryForObject("""
                SELECT id, source, client_session_id, title, cwd, summary, started_at, last_seen_at, event_count, spawned_by,
                       first_human_turn
                  FROM agent_sessions
                 WHERE id = ?
                """, this::mapSession, id));
        } catch (EmptyResultDataAccessException ex) {
            return Optional.empty();
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, SessionHeader> sessionHeaders(List<String> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) {
            return Map.of();
        }
        List<String> ids =
                sessionIds.stream().filter(Objects::nonNull).distinct().toList();
        Map<String, SessionHeader> headers = new HashMap<>();
        for (int offset = 0; offset < ids.size(); offset += SESSION_HEADER_BATCH_SIZE) {
            List<String> batch = ids.subList(offset, Math.min(offset + SESSION_HEADER_BATCH_SIZE, ids.size()));
            String placeholders = String.join(", ", Collections.nCopies(batch.size(), "?"));
            List<SessionHeader> found = jdbcTemplate.query(
                    "SELECT id, title, source FROM agent_sessions WHERE id IN (" + placeholders + ")",
                    (row, rowNumber) ->
                            new SessionHeader(row.getString("id"), row.getString("title"), row.getString("source")),
                    batch.toArray());
            for (SessionHeader header : found) {
                headers.put(header.id(), header);
            }
        }

        return Map.copyOf(headers);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, EventTextExcerpt> eventTextExcerpts(List<String> ids, int maxCodePoints) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        if (ids.size() > 5 || maxCodePoints < 1 || maxCodePoints > 6001) {
            throw new IllegalArgumentException("Event excerpt request exceeds the read limit.");
        }
        String placeholders = String.join(", ", Collections.nCopies(ids.size(), "?"));
        List<Object> parameters = new ArrayList<>();
        // SQLite text substr stops at an embedded NUL. A bounded blob slice keeps the suffix,
        // and casting back lets SQLite use this database's own text encoding.
        String prefix = postgres ? "substr(text, 1, ?)" : "CAST(substr(CAST(text AS BLOB), 1, ?) AS TEXT)";
        parameters.add(postgres ? maxCodePoints : maxCodePoints * 4);
        parameters.addAll(ids);
        var rows = jdbcTemplate.query(
                """
                SELECT id, session_id, source, event_type, observed_at, %s AS excerpt
                  FROM agent_events WHERE id IN (%s)
                """.formatted(prefix, placeholders),
                (row, n) -> new EventTextExcerpt(
                        row.getString("id"),
                        row.getString("session_id"),
                        row.getString("source"),
                        row.getString("event_type"),
                        row.getString("observed_at"),
                        limitCodePoints(row.getString("excerpt"), maxCodePoints)),
                parameters.toArray());
        Map<String, EventTextExcerpt> byId = new HashMap<>();
        for (EventTextExcerpt row : rows) {
            byId.put(row.eventId(), row);
        }

        return byId;
    }

    private static String limitCodePoints(String value, int max) {
        if (value == null || value.length() <= max || value.codePointCount(0, value.length()) <= max) {
            return value;
        }

        return value.substring(0, value.offsetByCodePoints(0, max));
    }

    @Transactional(readOnly = true)
    public Optional<AgentEvent> findEventById(String id) {
        try {
            return Optional.ofNullable(jdbcTemplate.queryForObject("""
                SELECT id, session_id, source, client_session_id, turn_id, event_type, role, text,
                       tool_name, tool_input_json, tool_output_json, metadata_json, observed_at, human_text
                  FROM agent_events
                 WHERE id = ?
                """, this::mapEvent, id));
        } catch (EmptyResultDataAccessException ex) {
            return Optional.empty();
        }
    }

    private void ensureSessionTimeIndex() {
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_agent_sessions_last_seen_instant ON agent_sessions ("
                + SqlInstant.column("last_seen_at", postgres).indexColumns() + ")");
    }

    @Transactional(readOnly = true)
    public List<AgentSession> recentSessions(int limit) {
        return recentSessions(limit, false);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AgentSession> recentSessions(int limit, boolean includeChildren, boolean humanOnly) {
        return recentSessions(limit, includeChildren, humanOnly, true);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AgentSession> recentSessions(
            int limit, boolean includeChildren, boolean humanOnly, boolean includeSummary) {
        // Parents-only is the default view everywhere (REST list, MCP recentSessions, CLI):
        // spawned_by children surface through their parent's links, not the flat rail.
        List<String> predicates = new ArrayList<>();
        if (!includeChildren) {
            predicates.add("spawned_by IS NULL");
        }
        if (humanOnly) {
            predicates.add("first_human_turn IS NOT NULL");
        }
        String filter = predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates) + "\n";

        return jdbcTemplate.query(
                """
                        SELECT id, source, client_session_id, title, cwd, %s AS summary, started_at, last_seen_at, event_count, spawned_by,
                                   first_human_turn
                          FROM agent_sessions
                        """.formatted(includeSummary ? "summary" : "NULL")
                        + filter
                        + """
                         ORDER BY %s
                         LIMIT ?
                        """.formatted(SqlInstant.column("last_seen_at", postgres)
                                .descending("id")),
                this::mapSession,
                limit);
    }

    @Transactional(readOnly = true)
    public List<AgentSession> recentSessionsMissingSummary(int limit) {
        return jdbcTemplate.query(
                """
                SELECT id, source, client_session_id, title, cwd, summary, started_at, last_seen_at, event_count, spawned_by,
                           first_human_turn
                  FROM agent_sessions
                 WHERE summary IS NULL OR trim(summary) = ''
                 ORDER BY %s
                 LIMIT ?
                """.formatted(SqlInstant.column("last_seen_at", postgres).descending("id")), this::mapSession, limit);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AgentEvent> eventsForSession(String sessionId, int limit, boolean humanOnly) {
        return jdbcTemplate.query(
                """
                        SELECT id, session_id, source, client_session_id, turn_id, event_type, role, text,
                               tool_name, tool_input_json, tool_output_json, metadata_json, observed_at, human_text
                          FROM agent_events
                         WHERE session_id = ?
                        """ + (humanOnly ? "   AND human_text IS NOT NULL\n" : "")
                        + """
                         ORDER BY %s
                         LIMIT ?
                        """.formatted(SqlInstant.column("observed_at", postgres)
                                .descending("id")),
                this::mapEvent,
                sessionId,
                limit);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<TurnFollowup> turnFollowup(String eventId, int limit) {
        Optional<AgentEvent> anchor = findEventById(eventId);
        if (anchor.isEmpty()) {
            return Optional.empty();
        }

        SqlInstant observedTime = SqlInstant.column("observed_at", postgres);
        List<Object> args = new ArrayList<>();
        args.add(anchor.get().sessionId());
        SqlInstant.bind(args, anchor.get().observedAt());
        SqlInstant.bind(args, anchor.get().observedAt());
        args.add(anchor.get().id());
        args.add(limit + 1);
        List<AgentEvent> fetched = jdbcTemplate.query(
                """
                SELECT id, session_id, source, client_session_id, turn_id, event_type, role, text,
                       tool_name, tool_input_json, tool_output_json, metadata_json, observed_at, human_text
                  FROM agent_events
                 WHERE session_id = ?
                   AND %1$s >= ? AND %2$s > (?, ?)
                 ORDER BY %1$s ASC, id ASC
                 LIMIT ?
                """.formatted(observedTime.expression(), observedTime.cursorTuple("id")),
                this::mapEvent,
                args.toArray());

        // The turn ends at the next human turn; reaching it means nothing was cut off.
        List<AgentEvent> events = new ArrayList<>();
        for (AgentEvent event : fetched) {
            if (event.humanText() != null) {
                return Optional.of(new TurnFollowup(eventId, events, true));
            }
            if (events.size() == limit) {
                return Optional.of(new TurnFollowup(eventId, events, false));
            }
            events.add(event);
        }

        return Optional.of(new TurnFollowup(eventId, events, true));
    }

    @Override
    public EventFeedResponse feedForSession(
            String sessionId, String query, String before, int limit, boolean humanOnly) {
        return slottedFeed(query, false, before, null, List.of(), limit, humanOnly, sessionId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> transcriptPathsForSession(String sessionId) {
        List<String> metadataRows = jdbcTemplate.queryForList(
                """
                    SELECT metadata_json
                      FROM agent_events
                     WHERE session_id = ?
                       AND metadata_json IS NOT NULL
                       AND (metadata_json LIKE '%transcript_path%' OR metadata_json LIKE '%transcriptPath%')
                     ORDER BY CASE
                                WHEN lower(replace(replace(event_type, '_', ''), '-', '')) = 'sessionstart' THEN 0
                                ELSE 1
                              END,
                    """ + SqlInstant.column("observed_at", postgres).descending("id") + " LIMIT 100",
                String.class,
                sessionId);
        java.util.LinkedHashSet<String> paths = new java.util.LinkedHashSet<>();
        for (String json : metadataRows) {
            Map<String, Object> metadata = fromJsonMap(json);
            addTranscriptPath(paths, metadata);
            Object rawHook = metadata.get("rawHook");
            if (rawHook instanceof Map<?, ?> raw) {
                addTranscriptPath(paths, raw);
            }
            Object capture = metadata.get("cockpit_capture");
            if (capture instanceof Map<?, ?> captureMap) {
                Object replay = captureMap.get("replay");
                if (replay instanceof Map<?, ?> replayMap) {
                    addTranscriptPath(paths, replayMap);
                }
            }
        }

        return List.copyOf(paths);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AgentEvent> conversationEventsForSession(String sessionId) {
        return jdbcTemplate.query(
                """
                SELECT id, session_id, source, client_session_id, turn_id, event_type, role, text, observed_at
                  FROM agent_events
                 WHERE session_id = ?
                   AND text IS NOT NULL
                   AND trim(text) <> ''
                   AND (
                        lower(coalesce(role, '')) IN ('user', 'assistant')
                        OR lower(replace(replace(event_type, '_', ''), '-', '')) IN (
                            'userpromptsubmit', 'beforesubmitprompt', 'stop', 'assistantmessage',
                            'agentmessage', 'agentresponse', 'finalresponse'
                        )
                   )
                 ORDER BY %s
                """.formatted(SqlInstant.column("observed_at", postgres).descending("id")),
                (rs, rowNum) -> new AgentEvent(
                        rs.getString("id"),
                        rs.getString("session_id"),
                        rs.getString("source"),
                        rs.getString("client_session_id"),
                        rs.getString("turn_id"),
                        rs.getString("event_type"),
                        rs.getString("role"),
                        rs.getString("text"),
                        null,
                        null,
                        null,
                        Map.of(),
                        Instant.parse(rs.getString("observed_at"))),
                sessionId);
    }

    @Override
    public EventFeedResponse feed(
            String query,
            boolean meaningfulOnly,
            String before,
            String since,
            List<String> projectScopes,
            int limit,
            boolean humanOnly) {
        return slottedFeed(query, meaningfulOnly, before, since, projectScopes, limit, humanOnly, null);
    }

    /** Waits for a feed slot holding no connection, then reads inside one read-only transaction. */
    private EventFeedResponse slottedFeed(
            String query,
            boolean meaningfulOnly,
            String before,
            String since,
            List<String> projectScopes,
            int limit,
            boolean humanOnly,
            String hardSessionId) {
        acquireFeedSlot();
        try {
            return streamReads.execute(status ->
                    feed(query, meaningfulOnly, before, since, projectScopes, limit, humanOnly, hardSessionId));
        } finally {
            releaseFeedSlot();
        }
    }

    private EventFeedResponse feed(
            String query,
            boolean meaningfulOnly,
            String before,
            String since,
            List<String> projectScopes,
            int limit,
            boolean humanOnly,
            String hardSessionId) {
        EventQuery facets = EventQuery.parse(query);
        FeedCursor beforeCursor = parseBefore(before);
        Instant sinceInstant = parseSince(since);

        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder()
                .append("SELECT e.id, e.session_id, e.source, e.client_session_id, e.turn_id, e.event_type, ")
                .append("e.role, e.text, e.tool_name, e.tool_input_json, e.tool_output_json, e.metadata_json, ")
                .append("e.observed_at, e.human_text, s.cwd AS cwd, s.title AS session_title\n")
                .append("  FROM agent_events e\n")
                .append("  JOIN agent_sessions s ON s.id = e.session_id\n")
                .append(" WHERE 1=1\n");
        if (hardSessionId != null) {
            sql.append("   AND e.session_id = ?\n");
            args.add(hardSessionId);
        }
        QueryShape shape = hardSessionId == null ? QueryShape.FEED : QueryShape.SESSION_FEED;
        boolean usedFts = appendQueryPredicates(
                sql, args, facets, meaningfulOnly, humanOnly, projectScopes, null, shape, limit + 1);
        if (sinceInstant != null) {
            sql.append("   AND ").append(observedTime.expression()).append(" >= ?\n");
            SqlInstant.bind(args, sinceInstant);
        }
        if (beforeCursor != null) {
            // The scalar bound lets SQLite seek into its expression index; the tuple preserves ID ties.
            sql.append("   AND ")
                    .append(observedTime.expression())
                    .append(" <= ? AND ")
                    .append(observedTime.cursorTuple("e.id"))
                    .append(" < (?, ?)\n");
            SqlInstant.bind(args, beforeCursor.observedAt());
            SqlInstant.bind(args, beforeCursor.observedAt());
            args.add(beforeCursor.id());
        }
        sql.append(" ORDER BY ").append(observedTime.descending("e.id")).append("\n LIMIT ?");
        args.add(limit + 1);

        List<EventFeedItem> fetched;
        try {
            fetched =
                    boundedRead(feedDeadline, reads -> reads.query(sql.toString(), this::mapFeedItem, args.toArray()));
        } catch (org.springframework.dao.DataAccessException ex) {
            if (SqliteReadInterrupt.causedBy(ex)) {
                throw new QueryTimeoutException("Stream feed read exceeded " + feedDeadline, ex);
            }
            if (!usedFts || failedBeforeQuery(ex)) {
                throw ex;
            }
            // Fail soft: a broken FTS table must never take the feed down — drop to LIKE and retry.
            ftsIndex.markUnavailable();
            fetched = null;
        }
        if (fetched == null) {
            return feed(query, meaningfulOnly, before, since, projectScopes, limit, humanOnly, hardSessionId);
        }
        boolean hasMore = fetched.size() > limit;
        List<EventFeedItem> kept = hasMore ? fetched.subList(0, limit) : fetched;
        String nextBefore = hasMore && !kept.isEmpty() ? cursorFor(kept.get(kept.size() - 1)) : null;

        return new EventFeedResponse(limit, kept.size(), List.copyOf(kept), nextBefore);
    }

    /**
     * Query-scoped facet counts (spec §6.5): one total plus a GROUP BY per counted field, each
     * per-field query dropping that field's own include list so counts answer "what if I switched".
     * Free text without a ready FTS index skips counting entirely — four unindexed LIKE scans over
     * the corpus would blow the latency budget — and reports the degradation instead of a number.
     */
    @Override
    public EventFacetCounts facetCounts(
            String query, boolean meaningfulOnly, List<String> projectScopes, boolean humanOnly) {
        EventQuery facets = EventQuery.parse(query);
        if (!facets.freeTerms().isEmpty() && !ftsIndex.ready()) {
            return EventFacetCounts.skipped("backfill");
        }
        // Cancelled browser requests can keep scanning long after the tab has moved on. One count
        // at a time keeps optional counts from crowding sessions, recall and replay off the readers.
        // The slot comes before the read-only transaction, which is what leases the reader.
        if (!postgres && !sqliteFacetSlot.tryAcquire()) {
            return EventFacetCounts.skipped("busy");
        }
        try {
            return streamReads.execute(status -> countFacets(facets, meaningfulOnly, projectScopes, humanOnly));
        } finally {
            if (!postgres) {
                sqliteFacetSlot.release();
            }
        }
    }

    private EventFacetCounts countFacets(
            EventQuery facets, boolean meaningfulOnly, List<String> projectScopes, boolean humanOnly) {
        try {
            return boundedRead(
                    countDeadline, reads -> countWithin(reads, facets, meaningfulOnly, humanOnly, projectScopes));
        } catch (org.springframework.dao.DataAccessException ex) {
            if (SqliteReadInterrupt.causedBy(ex)) {
                return EventFacetCounts.skipped("timeout");
            }
            if (facets.freeTerms().isEmpty() || failedBeforeQuery(ex)) {
                throw ex;
            }
            // A broken FTS table must never 500 the counts: report them unavailable (same envelope
            // as the backfill window) and drop the index so the feed's LIKE fallback takes over.
            ftsIndex.markUnavailable();

            return EventFacetCounts.skipped("backfill");
        }
    }

    private EventFacetCounts countWithin(
            JdbcTemplate reads,
            EventQuery facets,
            boolean meaningfulOnly,
            boolean humanOnly,
            List<String> projectScopes) {
        if (!postgres && !humanOnly && facets.matchesAllRows()) {
            return wholeCorpusCounts(reads, meaningfulOnly && !facets.includeAll());
        }
        Set<Field> includes = countedIncludes(facets);
        // Without counted-field include lists every per-field WHERE is identical, so all four
        // group-bys plus the total share one scan (the meaningful predicate makes each scan
        // ~250ms on the live corpus — paying it once instead of four times matters).
        if (includes.isEmpty()) {
            return onePassCounts(reads, facets, meaningfulOnly, humanOnly, projectScopes, includes);
        }
        // Only an included field needs its own predicate. The others share the total's filter.
        // PostgreSQL benefits from independent plans on broad filters.
        EventFacetCounts shared = !postgres && includes.size() <= 2
                ? onePassCounts(reads, facets, meaningfulOnly, humanOnly, projectScopes, includes)
                : null;
        Long total = shared == null
                ? queryTotal(reads, facets, meaningfulOnly, humanOnly, projectScopes)
                : Long.valueOf(shared.total());
        var source = shared == null || includes.contains(Field.SOURCE)
                ? groupCounts(reads, facets, meaningfulOnly, humanOnly, projectScopes, Field.SOURCE, "e.source", null)
                : shared.fields().source();
        var kind = shared == null || includes.contains(Field.KIND)
                ? groupCounts(reads, facets, meaningfulOnly, humanOnly, projectScopes, Field.KIND, "e.event_type", null)
                : shared.fields().kind();
        // Anchoring on tool_name IS NOT NULL lets the planner drive the whole group-by off
        // idx_agent_events_tool_observed (measured ~11ms) while keeping NULL out of the values.
        var tool = shared == null || includes.contains(Field.TOOL)
                ? groupCounts(
                        reads,
                        facets,
                        meaningfulOnly,
                        humanOnly,
                        projectScopes,
                        Field.TOOL,
                        "e.tool_name",
                        "e.tool_name IS NOT NULL")
                : shared.fields().tool();
        var project = shared == null || includes.contains(Field.PROJECT)
                ? projectCounts(reads, facets, meaningfulOnly, humanOnly, projectScopes)
                : shared.fields().project();

        return new EventFacetCounts(
                total == null ? 0L : total, new EventFacetCounts.Fields(source, kind, tool, project), null);
    }

    private static Set<Field> countedIncludes(EventQuery facets) {
        Set<Field> includes = EnumSet.noneOf(Field.class);
        for (Field field : List.of(Field.SOURCE, Field.KIND, Field.TOOL, Field.PROJECT)) {
            if (!facets.values(field).isEmpty()) {
                includes.add(field);
            }
        }

        return includes;
    }

    /**
     * Two Stream feed reads at most, so with the one count slot the Stream runs at most three
     * scans on the four pooled readers and sessions, recall and replay keep one. Capture has its
     * own writer connection. Callers take the slot before their read-only transaction begins, so
     * a request waiting here holds no reader; one that cannot get a slot soon fails fast.
     */
    private void acquireFeedSlot() {
        if (postgres) {
            return;
        }
        try {
            if (sqliteFeedSlots.tryAcquire(FEED_SLOT_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }

        throw new QueryTimeoutException("Stream feed is busy; retry shortly");
    }

    private void releaseFeedSlot() {
        if (!postgres) {
            sqliteFeedSlots.release();
        }
    }

    /** A pool timeout says nothing about the FTS table, so it must not switch the index off. */
    private static boolean failedBeforeQuery(org.springframework.dao.DataAccessException ex) {
        return ex instanceof CannotGetJdbcConnectionException;
    }

    /**
     * PostgreSQL bounds statements server-side. On SQLite the Stream's own budget replaces the
     * read transaction's two-second deadline for this one read: a cold 20 GB ledger legitimately
     * needs longer for a no-match text walk or the meaningful counts.
     */
    private <T> T boundedRead(Duration budget, java.util.function.Function<JdbcTemplate, T> read) {
        if (postgres) {
            return read.apply(jdbcTemplate);
        }

        return SqliteReadDeadline.run(jdbcTemplate, budget, read);
    }

    /**
     * Counts the whole corpus off the source/kind, tool and session indexes, never reading an
     * event row: the row scan took longer than the 5 s count deadline on a cold 20 GB ledger.
     * The meaningful view subtracts the no-tool rows the predicate drops, since tool events
     * always qualify and the remainder is a small fraction of the ledger.
     */
    private EventFacetCounts wholeCorpusCounts(JdbcTemplate reads, boolean meaningfulOnly) {
        String sql = """
            WITH types AS MATERIALIZED (
                SELECT source, event_type, COUNT(*) AS cnt FROM agent_events GROUP BY source, event_type
            )
            SELECT 'total' AS field, '' AS value, COALESCE(SUM(cnt), 0) AS cnt FROM types
            UNION ALL
            SELECT 'source', source, SUM(cnt) FROM types GROUP BY source
            UNION ALL
            SELECT 'kind', event_type, SUM(cnt) FROM types GROUP BY event_type
            UNION ALL
            SELECT 'tool', tool_name, COUNT(*) FROM agent_events WHERE tool_name IS NOT NULL GROUP BY tool_name
            UNION ALL
            SELECT 'project', %s, SUM(t.cnt)
              FROM (SELECT session_id, COUNT(*) AS cnt FROM agent_events GROUP BY session_id) t
              JOIN agent_sessions s ON s.id = t.session_id
             GROUP BY 2
            """.formatted(SESSION_CANONICAL_CWD_SQL);
        if (meaningfulOnly) {
            // Subtract before ranking so an exclusion can promote a formerly 26th value. IS keeps
            // a NULL source or kind matched to its own excluded bucket.
            String excluded = """
                SELECT e.source AS source, e.event_type AS event_type, e.tool_name AS tool_name,
                       e.session_id AS session_id
                  FROM agent_events e
                 WHERE e.tool_name IS NULL AND NOT
                """ + MEANINGFUL_EVENT_PREDICATE;
            sql = """
                WITH corpus AS (%s), excluded AS (%s)
                SELECT c.field, c.value, c.cnt - COALESCE(x.cnt, 0) AS cnt
                  FROM corpus c LEFT JOIN excluded x ON c.field = x.field AND c.value IS x.value
                 WHERE c.field = 'total' OR c.cnt > COALESCE(x.cnt, 0)
                """.formatted(sql, groupedFacetCounts(excluded));
        }

        return readFacetCounts(reads, sql, List.of(), false);
    }

    /** Materialize the matching grouping columns for the total and unaffected facets. */
    private EventFacetCounts onePassCounts(
            JdbcTemplate reads,
            EventQuery facets,
            boolean meaningfulOnly,
            boolean humanOnly,
            List<String> projectScopes,
            Set<Field> omitted) {
        List<Object> args = new ArrayList<>();
        StringBuilder matched = new StringBuilder()
                .append("SELECT e.source AS source, e.event_type AS event_type, ")
                .append("e.tool_name AS tool_name, e.session_id AS session_id\n")
                .append("  FROM agent_events e\n");
        appendSessionsJoinIfNeeded(matched, facets, null);
        matched.append(" WHERE 1=1\n");
        appendQueryPredicates(
                matched, args, facets, meaningfulOnly, humanOnly, projectScopes, null, QueryShape.FACETS, 0);

        String sql = groupedFacetCounts(matched, omitted);
        if (!omitted.isEmpty()) {
            // Counted includes historically rank ties with the database's collation.
            sql = "SELECT * FROM (" + sql + ") buckets ORDER BY field, cnt DESC, value";
        }

        return readFacetCounts(reads, sql, args, !omitted.isEmpty());
    }

    private static String groupedFacetCounts(CharSequence matched) {
        return groupedFacetCounts(matched, Set.of());
    }

    private static String groupedFacetCounts(CharSequence matched, Set<Field> omitted) {
        var sql = new StringBuilder("WITH matched AS MATERIALIZED (\n")
                .append(matched)
                .append("\n)\n")
                .append("SELECT 'total' AS field, '' AS value, COUNT(*) AS cnt FROM matched\n");
        boolean databaseRanked = !omitted.isEmpty();
        if (!omitted.contains(Field.SOURCE)) {
            appendFacetGroup(sql, "SELECT 'source', source, COUNT(*) FROM matched GROUP BY 2", databaseRanked);
        }
        if (!omitted.contains(Field.KIND)) {
            appendFacetGroup(sql, "SELECT 'kind', event_type, COUNT(*) FROM matched GROUP BY 2", databaseRanked);
        }
        if (!omitted.contains(Field.TOOL)) {
            appendFacetGroup(
                    sql,
                    "SELECT 'tool', tool_name, COUNT(*) FROM matched WHERE tool_name IS NOT NULL GROUP BY 2",
                    databaseRanked);
        }
        if (!omitted.contains(Field.PROJECT)) {
            appendFacetGroup(sql, """
                SELECT 'project', %s, SUM(t.cnt)
                  FROM (SELECT session_id, COUNT(*) AS cnt FROM matched GROUP BY session_id) t
                  JOIN agent_sessions s ON s.id = t.session_id
                 GROUP BY 2
                """.formatted(SESSION_CANONICAL_CWD_SQL), databaseRanked);
        }

        return sql.toString();
    }

    private static void appendFacetGroup(StringBuilder sql, String group, boolean databaseRanked) {
        sql.append("UNION ALL ");
        if (databaseRanked) {
            // Keep high-cardinality tools and directories bounded on the JDBC boundary.
            sql.append("SELECT * FROM (")
                    .append(group)
                    .append(" ORDER BY 3 DESC, 2 ASC LIMIT ")
                    .append(EventFacetCounts.VALUE_LIMIT)
                    .append(")\n");
        } else {
            sql.append(group).append('\n');
        }
    }

    private static EventFacetCounts readFacetCounts(
            JdbcTemplate reads, String sql, List<Object> args, boolean databaseRanked) {
        long[] total = {0};
        Map<String, List<EventFacetCounts.ValueCount>> byField = new java.util.HashMap<>();
        reads.query(
                sql,
                rs -> {
                    String field = rs.getString("field");
                    if ("total".equals(field)) {
                        total[0] = rs.getLong("cnt");

                        return;
                    }
                    byField.computeIfAbsent(field, ignored -> new ArrayList<>())
                            .add(new EventFacetCounts.ValueCount(rs.getString("value"), rs.getLong("cnt")));
                },
                args.toArray());

        return new EventFacetCounts(
                total[0],
                new EventFacetCounts.Fields(
                        topValues(databaseRanked, byField.get("source")),
                        topValues(databaseRanked, byField.get("kind")),
                        topValues(databaseRanked, byField.get("tool")),
                        topValues(databaseRanked, byField.get("project"))),
                null);
    }

    /** Count-desc / value-asc, capped — the same order and cap the SQL path applies. */
    private static List<EventFacetCounts.ValueCount> topValues(
            boolean databaseRanked, List<EventFacetCounts.ValueCount> values) {
        if (values == null) {
            return List.of();
        }
        if (databaseRanked) {
            return List.copyOf(values);
        }

        return values.stream()
                .sorted(java.util.Comparator.comparingLong(EventFacetCounts.ValueCount::count)
                        .reversed()
                        .thenComparing(EventFacetCounts.ValueCount::value))
                .limit(EventFacetCounts.VALUE_LIMIT)
                .toList();
    }

    private Long queryTotal(
            JdbcTemplate reads,
            EventQuery facets,
            boolean meaningfulOnly,
            boolean humanOnly,
            List<String> projectScopes) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder().append("SELECT COUNT(*)\n").append("  FROM agent_events e\n");
        appendSessionsJoinIfNeeded(sql, facets, null);
        sql.append(" WHERE 1=1\n");
        appendQueryPredicates(sql, args, facets, meaningfulOnly, humanOnly, projectScopes, null, QueryShape.FACETS, 0);

        return reads.queryForObject(sql.toString(), Long.class, args.toArray());
    }

    private List<EventFacetCounts.ValueCount> groupCounts(
            JdbcTemplate reads,
            EventQuery facets,
            boolean meaningfulOnly,
            boolean humanOnly,
            List<String> projectScopes,
            Field droppedInclude,
            String valueExpr,
            String extraPredicate) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder()
                .append("SELECT ")
                .append(valueExpr)
                .append(" AS value, COUNT(*) AS cnt\n")
                .append("  FROM agent_events e\n");
        appendSessionsJoinIfNeeded(sql, facets, droppedInclude);
        sql.append(" WHERE 1=1\n");
        if (extraPredicate != null) {
            sql.append("   AND ").append(extraPredicate).append("\n");
        }
        appendQueryPredicates(
                sql, args, facets, meaningfulOnly, humanOnly, projectScopes, droppedInclude, QueryShape.FACETS, 0);
        sql.append(" GROUP BY value\n")
                .append(" ORDER BY cnt DESC, value ASC\n")
                .append(" LIMIT ")
                .append(EventFacetCounts.VALUE_LIMIT);

        return reads.query(sql.toString(), this::mapValueCount, args.toArray());
    }

    /**
     * Project counts group events by session first (riding idx_agent_events_session_observed's
     * key column), then fold the small agent_sessions table over the per-session totals — the
     * spec's §6.5 SQL sketch. Joining sessions per event row measured ~90ms slower on the live
     * corpus for the same result.
     */
    private List<EventFacetCounts.ValueCount> projectCounts(
            JdbcTemplate reads,
            EventQuery facets,
            boolean meaningfulOnly,
            boolean humanOnly,
            List<String> projectScopes) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder()
                .append("SELECT ")
                .append(SESSION_CANONICAL_CWD_SQL)
                .append(" AS value, SUM(t.cnt) AS cnt\n")
                .append("  FROM (SELECT e.session_id AS session_id, COUNT(*) AS cnt\n")
                .append("          FROM agent_events e\n");
        appendSessionsJoinIfNeeded(sql, facets, Field.PROJECT);
        sql.append("         WHERE 1=1\n");
        appendQueryPredicates(
                sql, args, facets, meaningfulOnly, humanOnly, projectScopes, Field.PROJECT, QueryShape.FACETS, 0);
        sql.append("         GROUP BY e.session_id) t\n")
                .append("  JOIN agent_sessions s ON s.id = t.session_id\n")
                .append(" GROUP BY value\n")
                .append(" ORDER BY cnt DESC, value ASC\n")
                .append(" LIMIT ")
                .append(EventFacetCounts.VALUE_LIMIT);

        return reads.query(sql.toString(), this::mapValueCount, args.toArray());
    }

    private EventFacetCounts.ValueCount mapValueCount(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new EventFacetCounts.ValueCount(rs.getString("value"), rs.getLong("cnt"));
    }

    /**
     * The counts queries join agent_sessions only when some surviving predicate actually reads
     * {@code s.*} — project substring/exact tokens. The common unfaceted query then scans
     * agent_events alone, which measured ~30-90ms faster per GROUP BY on the live corpus.
     */
    private void appendSessionsJoinIfNeeded(StringBuilder sql, EventQuery facets, Field droppedInclude) {
        boolean needsSessions = (droppedInclude != Field.PROJECT
                        && !facets.values(Field.PROJECT).isEmpty())
                || !facets.excluded(Field.PROJECT).isEmpty()
                || !facets.values(Field.PROJECT_EXACT).isEmpty()
                || !facets.excluded(Field.PROJECT_EXACT).isEmpty();
        if (needsSessions) {
            sql.append("  JOIN agent_sessions s ON s.id = e.session_id\n");
        }
    }

    private enum QueryShape {
        FEED,
        SESSION_FEED,
        FACETS
    }

    /**
     * The one grammar-driven WHERE builder shared by the feed and the facet counts. Appends every
     * predicate the parsed query implies; {@code droppedInclude} omits that single field's include
     * list (counts' "what if I switched" semantics — its exclusions still apply). Returns whether
     * the free-text predicate rode FTS, so callers can fail soft on a broken index.
     */
    private boolean appendQueryPredicates(
            StringBuilder sql,
            List<Object> args,
            EventQuery facets,
            boolean meaningfulOnly,
            boolean humanOnly,
            List<String> projectScopes,
            Field droppedInclude,
            QueryShape shape,
            int pageLimit) {
        if (droppedInclude != Field.SOURCE) {
            appendInList(sql, args, "lower(e.source)", facets.values(Field.SOURCE), false);
        }
        if (droppedInclude != Field.KIND) {
            appendInList(sql, args, "lower(e.event_type)", facets.values(Field.KIND), false);
        }
        if (droppedInclude != Field.TOOL) {
            appendInList(sql, args, "lower(coalesce(e.tool_name, ''))", facets.values(Field.TOOL), false);
        }
        if (droppedInclude != Field.PROJECT) {
            appendCwdLikes(sql, args, facets.values(Field.PROJECT), false);
        }
        List<String> exactCwds = facets.values(Field.PROJECT_EXACT);
        if (!exactCwds.isEmpty()) {
            sql.append("   AND ")
                    .append(projectPredicate(exactCwds, shape, pageLimit))
                    .append("\n");
            args.addAll(exactCwds);
        }
        appendProjectGroup(sql, args, facets.projectGroups(), projectScopes, shape, pageLimit);
        appendInList(sql, args, "lower(e.source)", facets.excluded(Field.SOURCE), true);
        appendInList(sql, args, "lower(e.event_type)", facets.excluded(Field.KIND), true);
        appendInList(sql, args, "lower(coalesce(e.tool_name, ''))", facets.excluded(Field.TOOL), true);
        appendCwdLikes(sql, args, facets.excluded(Field.PROJECT), true);
        List<String> excludedExactCwds = facets.excluded(Field.PROJECT_EXACT);
        if (!excludedExactCwds.isEmpty()) {
            sql.append("   AND ")
                    .append(SESSION_CANONICAL_CWD_SQL)
                    .append(" NOT IN (")
                    .append(String.join(", ", Collections.nCopies(excludedExactCwds.size(), "?")))
                    .append(")\n");
            args.addAll(excludedExactCwds);
        }
        if (shape != QueryShape.SESSION_FEED) {
            facets.sessionRef().ifPresent(ref -> {
                // Resolve through agent_sessions (small, uniquely keyed) so the event scan rides
                // idx_agent_events_session_observed; a naive OR on agent_events table-scans.
                sql.append("   AND e.session_id IN (SELECT id FROM agent_sessions WHERE id = ? OR client_session_id ="
                        + " ?)\n");
                args.add(ref);
                args.add(ref);
            });
        }
        // Free text prefers the FTS5 index (which also reaches the clipped tool JSON in its
        // `extra` column) and falls back to the per-term LIKE path with identical AND semantics
        // whenever FTS is absent or the backfill has not finished.
        boolean usedFts = !facets.freeTerms().isEmpty() && ftsIndex.ready();
        if (usedFts) {
            // Pages walk the chronology index and probe the match set. Driving from FTS rowids
            // instead sorts every match, and observed_at sits behind the JSON overflow pages, so a
            // common term read ~70k rows from disk (13.7 s cold on a 20 GB ledger, 0.14 s this way).
            // Counts still need every match, so they keep the rowid-driven plan.
            String match = EventFtsIndex.matchExpression(facets.freeTerms());
            String rowid = shape == QueryShape.FACETS || fewTextMatches(match) ? "e.rowid" : "+e.rowid";
            sql.append("   AND ").append(rowid).append(" IN (SELECT rowid FROM event_fts WHERE event_fts MATCH ?)\n");
            args.add(match);
        } else {
            for (String term : facets.freeTerms()) {
                String like = "%" + term.toLowerCase() + "%";
                sql.append("   AND (lower(coalesce(e.text, '')) LIKE ?")
                        .append(" OR lower(coalesce(e.tool_name, '')) LIKE ?")
                        .append(" OR lower(substr(coalesce(e.tool_input_json, ''), 1, 2000)) LIKE ?")
                        .append(" OR lower(substr(coalesce(e.tool_output_json, ''), 1, 6000)) LIKE ?")
                        .append(" OR lower(substr(coalesce(e.metadata_json, ''), 1, 4000)) LIKE ?)\n");
                args.add(like);
                args.add(like);
                args.add(like);
                args.add(like);
                args.add(like);
            }
        }
        // Human turns are meaningful by definition, and the meaningful predicate has no prompt
        // clause, so human-only supersedes it instead of intersecting to nothing.
        if (meaningfulOnly && !humanOnly && !facets.includeAll()) {
            sql.append("   AND ").append(MEANINGFUL_EVENT_PREDICATE).append("\n");
        }
        if (humanOnly) {
            sql.append("   AND e.human_text IS NOT NULL\n");
        }
        facets.sinceSpec().ifPresent(spec -> {
            sql.append("   AND ").append(observedTime.expression()).append(" >= ?\n");
            SqlInstant.bind(args, spec.resolve(clock));
        });
        facets.untilSpec().ifPresent(spec -> {
            sql.append("   AND ").append(observedTime.expression()).append(spec.exclusiveEnd() ? " < ?\n" : " <= ?\n");
            SqlInstant.bind(args, spec.resolve(clock));
        });

        return usedFts;
    }

    /**
     * Writes a session's summary and its AI-derived title atomically, so a half-applied summarize
     * can never leave a session summarized but still wearing its weak ingest-time title.
     */
    @Transactional
    public void saveSummaryAndTitle(String sessionId, String summary, String source, String title, int titleRank) {
        jdbcTemplate.update(
                "UPDATE agent_sessions SET summary = ?, summary_source = ? WHERE id = ?", summary, source, sessionId);
        jdbcTemplate.update(
                "UPDATE agent_sessions SET title = ?, title_rank = ? WHERE id = ?", title, titleRank, sessionId);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> summarySource(String sessionId) {
        List<String> sources = jdbcTemplate.queryForList(
                "SELECT summary_source FROM agent_sessions WHERE id = ?", String.class, sessionId);

        return sources.stream().filter(Objects::nonNull).findFirst();
    }

    @Transactional(readOnly = true)
    public StorageStats stats() {
        return jdbcTemplate.queryForObject(
                """
                SELECT (SELECT COUNT(*) FROM agent_sessions) AS sessions,
                       (SELECT COUNT(*) FROM agent_events) AS events
                """, (rs, rowNum) -> new StorageStats(rs.getLong("sessions"), rs.getLong("events")));
    }

    @Transactional(readOnly = true)
    public DashboardStats dashboardStats() {
        StorageStats totals = stats();

        return new DashboardStats(
                totals.sessions(),
                totals.events(),
                countBy("""
                    SELECT source AS name, COUNT(*) AS count
                      FROM agent_events
                     GROUP BY source
                     ORDER BY count DESC, name ASC
                    """),
                countBy("""
                    SELECT event_type AS name, COUNT(*) AS count
                      FROM agent_events
                     GROUP BY event_type
                     ORDER BY count DESC, name ASC
                    """),
                countBy("""
                    SELECT source AS name, COUNT(*) AS count
                      FROM agent_sessions
                     GROUP BY source
                     ORDER BY count DESC, name ASC
                    """),
                postgres
                        ? dailyCounts(
                                """
                                SELECT substring(observed_at, 1, 10) AS day, COUNT(*) AS count
                                  FROM agent_events
                                 WHERE substring(observed_at, 1, 10) >= ?
                                   AND substring(observed_at, 1, 10) <= ?
                                 GROUP BY substring(observed_at, 1, 10)
                                 ORDER BY day ASC
                                """,
                                java.time.LocalDate.now(clock.withZone(java.time.ZoneOffset.UTC))
                                        .minusDays(13)
                                        .toString(),
                                java.time.LocalDate.now(clock.withZone(java.time.ZoneOffset.UTC))
                                        .toString())
                        : dailyCounts("""
                            SELECT date(observed_at) AS day, COUNT(*) AS count
                              FROM agent_events
                             -- Pad the indexed range to preserve date() handling of offsets at midnight.
                             WHERE observed_at >= date('now', '-14 days')
                               AND observed_at < date('now', '+2 days')
                               AND date(observed_at) >= date('now', ?)
                               AND date(observed_at) <= date('now')
                             GROUP BY date(observed_at)
                             ORDER BY day ASC
                            """, "-13 days"));
    }

    private List<DashboardStats.BreakdownCount> countBy(String sql, Object... args) {
        return jdbcTemplate.query(
                sql,
                (rs, rowNum) -> new DashboardStats.BreakdownCount(rs.getString("name"), rs.getLong("count")),
                args);
    }

    private List<DashboardStats.DailyCount> dailyCounts(String sql, Object... args) {
        return jdbcTemplate.query(
                sql, (rs, rowNum) -> new DashboardStats.DailyCount(rs.getString("day"), rs.getLong("count")), args);
    }

    private void appendProjectGroup(
            StringBuilder sql,
            List<Object> args,
            List<String> projectGroups,
            List<String> projectScopes,
            QueryShape shape,
            int pageLimit) {
        if (projectGroups.isEmpty()) {
            return;
        }
        List<String> scopes = projectScopes == null ? List.of() : projectScopes;
        if (scopes.isEmpty()) {
            sql.append("   AND 1=0\n");

            return;
        }
        sql.append("   AND ").append(projectPredicate(scopes, shape, pageLimit)).append("\n");
        args.addAll(scopes);
    }

    /**
     * Counts visit every project row, so they always resolve sessions first. A feed page picks
     * whichever of the two plans {@link ProjectEventScan} estimates is cheaper for these projects.
     */
    private String projectPredicate(List<String> canonicalCwds, QueryShape shape, int pageLimit) {
        boolean walk = shape == QueryShape.FEED
                && ProjectEventScan.choose(jdbcTemplate, canonicalCwds, pageLimit, postgres)
                        == ProjectEventScan.Plan.CHRONOLOGY;
        if (!walk) {
            return sessionsInProjects(canonicalCwds.size());
        }
        String placeholders = String.join(", ", Collections.nCopies(canonicalCwds.size(), "?"));

        return SESSION_CANONICAL_CWD_SQL + " IN (" + placeholders + ")";
    }

    /** Scopes events to projects through their sessions; see {@link ProjectEventScan}. */
    private static String sessionsInProjects(int projectCount) {
        String placeholders = String.join(", ", Collections.nCopies(projectCount, "?"));

        return "e.session_id IN (SELECT s.id FROM agent_sessions s WHERE "
                + SESSION_CANONICAL_CWD_SQL
                + " IN ("
                + placeholders
                + "))";
    }

    /** A few matches are read directly; walking a cold time index for them took 2.8 s. */
    private boolean fewTextMatches(String match) {
        try {
            Integer matches = jdbcTemplate.queryForObject(EventTextIndex.FEW_MATCHES_SQL, Integer.class, match);

            return matches != null && matches <= EventTextIndex.FEW_MATCHES;
        } catch (org.springframework.dao.DataAccessException countFailed) {
            return false;
        }
    }

    private static void appendInList(
            StringBuilder sql, List<Object> args, String columnExpr, List<String> values, boolean negated) {
        if (values.isEmpty()) {
            return;
        }
        sql.append("   AND ")
                .append(columnExpr)
                .append(negated ? " NOT IN (" : " IN (")
                .append(String.join(", ", Collections.nCopies(values.size(), "lower(?)")))
                .append(")\n");
        args.addAll(values);
    }

    private static void appendCwdLikes(StringBuilder sql, List<Object> args, List<String> values, boolean negated) {
        if (values.isEmpty()) {
            return;
        }
        if (negated) {
            for (String value : values) {
                sql.append("   AND lower(coalesce(s.cwd, '')) NOT LIKE lower(?) ESCAPE '\\'\n");
                args.add(SqlLike.containsLiteral(value));
            }

            return;
        }
        sql.append("   AND (")
                .append(String.join(
                        " OR ",
                        Collections.nCopies(values.size(), "lower(coalesce(s.cwd, '')) LIKE lower(?) ESCAPE '\\'")))
                .append(")\n");
        for (String value : values) {
            args.add(SqlLike.containsLiteral(value));
        }
    }

    private AgentSession mapSession(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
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

    private AgentEvent mapEvent(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        String source = rs.getString("source");
        String eventType = rs.getString("event_type");

        return new AgentEvent(
                rs.getString("id"),
                rs.getString("session_id"),
                source,
                rs.getString("client_session_id"),
                rs.getString("turn_id"),
                eventType,
                rs.getString("role"),
                rs.getString("text"),
                rs.getString("tool_name"),
                rs.getString("tool_input_json"),
                rs.getString("tool_output_json"),
                eventMetadata(rs.getString("metadata_json"), source, eventType),
                Instant.parse(rs.getString("observed_at")),
                rs.getString("human_text"));
    }

    private EventFeedItem mapFeedItem(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        AgentEvent event = mapEvent(rs, rowNum);

        return new EventFeedItem(
                event.id(),
                event.sessionId(),
                event.source(),
                event.clientSessionId(),
                event.turnId(),
                event.eventType(),
                event.role(),
                event.text(),
                event.toolName(),
                event.toolInputJson(),
                event.toolOutputJson(),
                event.metadata(),
                event.observedAt(),
                rs.getString("cwd"),
                rs.getString("session_title"),
                event.humanText());
    }

    private static FeedCursor parseBefore(String before) {
        if (before == null || before.isBlank()) {
            return null;
        }
        String[] parts = before.split("\\|", 2);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            throw new IllegalArgumentException("Invalid before cursor. Expected '<observedAt>|<id>'.");
        }
        try {
            return new FeedCursor(Instant.parse(parts[0]), parts[1]);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Invalid before cursor. Expected '<observedAt>|<id>'.", ex);
        }
    }

    private static Instant parseSince(String since) {
        if (since == null || since.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(since);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Invalid since timestamp.", ex);
        }
    }

    private static String cursorFor(EventFeedItem item) {
        return item.observedAt() + "|" + item.id();
    }

    private record FeedCursor(Instant observedAt, String id) {}

    private record CaptureReceipt(String requestHash, String eventId) {}

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Unable to serialize event payload", ex);
        }
    }

    private Map<String, Object> fromJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (JsonProcessingException ex) {
            return Map.of("unparsed", json);
        }
    }

    private Map<String, Object> eventMetadata(String json, String source, String eventType) {
        Map<String, Object> metadata = fromJsonMap(json);
        if ("antigravity".equals(source)
                && metadata.get("rawHook") instanceof Map<?, ?> raw
                && (raw.containsKey("result") || raw.containsKey("error"))
                && EventTypes.isToolCompletion(eventType)) {
            try {
                // Only the historical hook is re-read: lifted output must retain its stored precision.
                metadata.put("rawHook", exactLegacyHookReader.readValue(json));
            } catch (JsonProcessingException ex) {
                // Preserve the original parsed envelope if a legacy value exceeds the decimal reader's limits.
                return metadata;
            }
        }

        return metadata;
    }

    private static void addTranscriptPath(java.util.Set<String> paths, Map<?, ?> values) {
        Object snake = values.get("transcript_path");
        Object camel = values.get("transcriptPath");
        Object candidate = snake instanceof String ? snake : camel;
        if (candidate instanceof String path && !path.isBlank()) {
            paths.add(path);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
