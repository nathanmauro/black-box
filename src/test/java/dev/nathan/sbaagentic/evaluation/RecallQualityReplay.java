package dev.nathan.sbaagentic.evaluation;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import dev.nathan.sbaagentic.memory.MemoryRecallProperties;
import dev.nathan.sbaagentic.memory.internal.adapter.in.mcp.CompactSearchMcpTools;
import dev.nathan.sbaagentic.memory.internal.adapter.in.mcp.MemoryMcpTools;
import dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite.MemorySqlQueryAdapter;
import dev.nathan.sbaagentic.memory.internal.application.CompactSearchService;
import dev.nathan.sbaagentic.memory.internal.application.ContextService;
import dev.nathan.sbaagentic.memory.internal.application.port.TextEmbedder;
import dev.nathan.sbaagentic.project.ProjectScopeOperations;
import dev.nathan.sbaagentic.query.SqlInstant;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.RecordingSqlStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** Offline replay of the on-disk gold and retrieval manifest. Only numeric aggregates leave this class. */
final class RecallQualityReplay {
    private static final int HOURS = 2160;
    private static final List<String> KINDS = List.of("decision", "handoff", "observation", "idea", "evidence");
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final Encoding TOKENS = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
    private static final String EVENT_TIME =
            SqlInstant.column("e.observed_at", false).expression();
    private static final String REPLACEMENT_TIME =
            SqlInstant.column("r.created_at", false).expression();

    static final class Sizes {
        public int calls, maxBytes, maxTokens, overTokens, truncated;
        public long totalBytes, totalTokens;

        void measure(String body, int budget, JsonNode result) {
            int bytes = body.getBytes(StandardCharsets.UTF_8).length;
            int tokens = TOKENS.countTokensOrdinary(body);
            calls++;
            totalBytes += bytes;
            totalTokens += tokens;
            maxBytes = Math.max(maxBytes, bytes);
            maxTokens = Math.max(maxTokens, tokens);
            if (tokens > budget) overTokens++;
            if (result.path("truncated").asBoolean()) truncated++;
        }
    }

    static final class Grade {
        public int prompts, empty, invalid, returned, useful, junk, neutral, unjudged;
        public final Sizes index = new Sizes();
        public final Sizes fetch = new Sizes();
        public int exactIdAndText, completeText, clippedExactPrefix;

        void grade(List<String> ids, Map<String, String> labels) {
            prompts++;
            if (ids.isEmpty()) empty++;
            for (String id : ids) {
                returned++;
                switch (labels.getOrDefault(id, "unjudged")) {
                    case "useful" -> useful++;
                    case "junk" -> junk++;
                    case "neutral" -> neutral++;
                    case "unjudged" -> unjudged++;
                    default -> throw new IllegalArgumentException("unknown grade");
                }
            }
        }
    }

    static final class Report {
        public int prompts,
                judgedPairs,
                originalUseful,
                originalNeutral,
                originalJunk,
                sameSessionFlag,
                postdatesFlag,
                outsideScopeOrWindow,
                eligibleJudged,
                eligibleUseful,
                eligibleNeutral,
                eligibleJunk,
                promptsWithEligibleUseful,
                candidateRowsAcrossPrompts,
                supersededAtPrompt;
        public final Grade frozenHybrid = new Grade();
        public final Grade explicitLexical = new Grade();
        public final Grade explicitSearch = new Grade();
        public final Grade projectRecencyControl = new Grade();
        public final Grade fullPromptFtsReference = new Grade();
    }

    record Key(String prompt, String project, Instant at) {}

    private final JdbcTemplate jdbc;
    private final TextEmbedder offline = mock(TextEmbedder.class);
    private final ToolCallback tool;
    private final ToolCallback search;

    private RecallQualityReplay(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        Clock clock = Clock.systemUTC();
        var reader = new MemorySqlQueryAdapter(jdbc, JSON, clock);
        var recall = new ContextService(reader, offline, null, new MemoryRecallProperties());
        var catalog = new RecordingSqlStore(jdbc, JSON, clock, null);
        var compact = new CompactSearchService(reader, mock(ProjectScopeOperations.class), clock);
        search = new CompactSearchMcpTools(compact).get()[0];
        tool = Arrays.stream(new MemoryMcpTools(catalog, recall, null, null, null, null).get())
                .filter(t -> t.getToolDefinition().name().equals("recallContext"))
                .findFirst()
                .orElseThrow();
    }

    static Report run(Path goldFile, Path rawFile, Path sourceFile) throws Exception {
        require(Files.isRegularFile(sourceFile));
        var raw = JSON.readTree(rawFile.toFile());
        var gold = JSON.readTree(goldFile.toFile());
        require(raw.isArray() && gold.isArray() && raw.size() == gold.size() && !raw.isEmpty());
        Map<Key, JsonNode> original = new HashMap<>();
        for (JsonNode row : raw) {
            Key key = new Key(
                    text(row, "prompt"),
                    text(row, "project"),
                    Instant.ofEpochMilli(row.required("promptTimestampMs").longValue()));
            require(original.put(key, row) == null);
        }

        try (var connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            jdbc.execute("PRAGMA temp_store=MEMORY");
            jdbc.update("ATTACH DATABASE ? AS source", sourceFile.toRealPath().toUri() + "?mode=ro");
            var replay = new RecallQualityReplay(jdbc);
            // Release the source read transaction before running or tokenizing any rankings.
            connection.setAutoCommit(false);
            replay.copySource(original, gold);
            connection.commit();
            connection.setAutoCommit(true);
            jdbc.execute("DETACH DATABASE source");
            replay.createViews();
            Report report = new Report();
            for (JsonNode row : gold) {
                Key key = new Key(text(row, "prompt"), text(row, "project"), Instant.parse(text(row, "promptAt")));
                JsonNode frozen = original.remove(key);
                require(frozen != null && "hybrid".equals(text(frozen, "mode")));
                replay.evaluate(key, row, frozen, report);
            }
            require(original.isEmpty());
            verify(replay.offline, never()).embedQuery(anyString());

            return report;
        }
    }

    private static final String SCOPE =
            "rtrim(coalesce(CASE WHEN json_valid(e.metadata_json) THEN nullif(trim(json_extract(e.metadata_json,'$.repo')),'') END,trim(s.cwd)),'/')";

    private void copySource(Map<Key, JsonNode> original, JsonNode gold) {
        jdbc.execute("CREATE TEMP TABLE projects(project TEXT PRIMARY KEY)");
        jdbc.execute("CREATE TEMP TABLE judged(id TEXT PRIMARY KEY)");
        for (Key key : original.keySet()) {
            jdbc.update("INSERT OR IGNORE INTO projects VALUES (?)", key.project.replaceFirst("/+$", ""));
        }
        for (JsonNode prompt : gold) {
            for (JsonNode item : prompt.required("items")) {
                jdbc.update("INSERT OR IGNORE INTO judged VALUES (?)", text(item, "eventId"));
            }
        }
        Instant earliest = original.keySet().stream()
                .map(Key::at)
                .min(Instant::compareTo)
                .orElseThrow()
                .minus(HOURS, ChronoUnit.HOURS);
        Instant latest =
                original.keySet().stream().map(Key::at).max(Instant::compareTo).orElseThrow();
        boolean hasKey = jdbc.queryForList("PRAGMA source.table_info(agent_events)").stream()
                .anyMatch(column -> "project_key".equals(column.get("name")));
        String scope = hasKey ? "coalesce(e.project_key," + SCOPE + ")" : SCOPE;
        jdbc.update("""
            CREATE TEMP TABLE recorded_events AS SELECT e.* FROM source.agent_events e
            JOIN source.agent_sessions s ON e.session_id=s.id
            WHERE e.event_type IN ('Decision','Handoff','Observation','Idea','Evidence')
            AND %s IN (SELECT project FROM projects) AND %s BETWEEN ? AND ?
            """.formatted(scope, EVENT_TIME), SqlInstant.key(earliest), SqlInstant.key(latest));
        // Only the temporary replay copy can be upgraded. Archived snapshots stay read-only.
        if (!hasKey) {
            jdbc.execute("ALTER TABLE recorded_events ADD COLUMN project_key TEXT");
        }
        jdbc.execute("UPDATE recorded_events AS e SET project_key=" + SCOPE
                + " FROM source.agent_sessions s WHERE s.id=e.session_id AND e.project_key IS NULL");
        jdbc.execute("CREATE UNIQUE INDEX temp.recorded_event_id ON recorded_events(id)");
        jdbc.execute("""
            CREATE TEMP TABLE recorded_sessions AS SELECT id,cwd,client_session_id FROM source.agent_sessions
            WHERE id IN (SELECT session_id FROM recorded_events)
            """);
        jdbc.execute("CREATE UNIQUE INDEX temp.recorded_session_id ON recorded_sessions(id)");
        jdbc.execute("""
            CREATE TEMP TABLE recorded_replacements AS SELECT r.*,
            e.session_id, e.client_session_id, %s AS replacing_time FROM source.decision_replacements r
            JOIN source.agent_events e ON e.id=r.superseding_event_id
            WHERE r.superseded_event_id IN (SELECT id FROM recorded_events)
            OR r.superseding_event_id IN (SELECT id FROM recorded_events)
            """.formatted(EVENT_TIME));
        // Verify all archived IDs exist without copying text from out-of-scope source rows.
        require(jdbc.queryForObject("""
            SELECT count(*) FROM judged k LEFT JOIN source.agent_events e ON e.id=k.id WHERE e.id IS NULL
            """, Integer.class) == 0);
    }

    private void createViews() {
        jdbc.execute("CREATE TEMP TABLE eligible(id TEXT PRIMARY KEY)");
        jdbc.execute("CREATE TEMP TABLE replay(cut TEXT, excluded TEXT)");
        jdbc.execute("CREATE TEMP VIEW agent_events AS SELECT e.* FROM eligible k CROSS JOIN recorded_events e ON"
                + " e.id=k.id");
        jdbc.execute("CREATE TEMP VIEW agent_sessions AS SELECT * FROM recorded_sessions");
        jdbc.execute("""
            CREATE TEMP VIEW decision_replacements AS SELECT r.* FROM recorded_replacements r CROSS JOIN replay p
            WHERE %s <= p.cut AND r.replacing_time <= p.cut AND r.session_id<>p.excluded AND r.client_session_id<>p.excluded
            """.formatted(REPLACEMENT_TIME));
    }

    private void evaluate(Key key, JsonNode row, JsonNode frozen, Report report) throws Exception {
        String session = text(frozen, "promptSessionId");
        String cut = SqlInstant.key(key.at);
        String earliest = SqlInstant.key(key.at.minus(HOURS, ChronoUnit.HOURS));
        jdbc.update("DELETE FROM replay");
        jdbc.update("INSERT INTO replay VALUES (?, ?)", cut, session);
        jdbc.update("DELETE FROM eligible");
        // Use the event-specific recorded repo first, matching the explicit recall scope contract.
        // Restrict to the exact historical project; current aliases cannot establish past membership.
        String sql = """
            INSERT INTO eligible SELECT e.id FROM recorded_events e JOIN recorded_sessions s ON s.id=e.session_id
            WHERE e.event_type IN ('Decision','Handoff','Observation','Idea','Evidence')
            AND e.session_id<>? AND e.client_session_id<>? AND %s=? AND %s BETWEEN ? AND ?
            """.formatted("e.project_key", EVENT_TIME);
        report.candidateRowsAcrossPrompts +=
                jdbc.update(sql, session, session, key.project.replaceFirst("/+$", ""), earliest, cut);
        report.prompts++;
        Map<String, String> labels = new HashMap<>();
        List<String> first = new ArrayList<>();
        JsonNode items = row.required("items");
        JsonNode ranking = frozen.required("raw");
        require(items.isArray() && ranking.isArray() && items.size() == ranking.size());
        for (int i = 0; i < items.size(); i++) {
            JsonNode judged = items.get(i);
            JsonNode ranked = ranking.get(i);
            String id = text(judged, "eventId");
            require(id.equals(text(ranked, "eventId")));
            Instant at = Instant.parse(text(ranked, "observedAt"));
            boolean late = at.isAfter(key.at);
            boolean same = session.equals(ranked.path("clientSessionId").asText());
            require(late == judged.required("postdatesPrompt").booleanValue());
            require(same == judged.required("sameSessionAsPrompt").booleanValue());
            report.judgedPairs++;
            String label = text(judged, "label");
            switch (label) {
                case "useful" -> report.originalUseful++;
                case "neutral" -> report.originalNeutral++;
                case "junk" -> report.originalJunk++;
                default -> throw new IllegalArgumentException("unknown grade");
            }
            if (same) report.sameSessionFlag++;
            if (late) report.postdatesFlag++;
            if (late || same) continue;
            if (jdbc.queryForObject("SELECT count(*) FROM eligible WHERE id=?", Integer.class, id) != 1) {
                report.outsideScopeOrWindow++;
                continue;
            }
            if (jdbc.queryForObject(
                            "SELECT count(*) FROM decision_replacements WHERE superseded_event_id=?", Integer.class, id)
                    > 0) {
                report.supersededAtPrompt++;
                continue;
            }
            require(labels.put(id, label) == null);
            report.eligibleJudged++;
            switch (label) {
                case "useful" -> report.eligibleUseful++;
                case "neutral" -> report.eligibleNeutral++;
                case "junk" -> report.eligibleJunk++;
                default -> throw new IllegalArgumentException("unknown grade");
            }
            if (first.size() < 5) first.add(id);
        }
        if (labels.containsValue("useful")) report.promptsWithEligibleUseful++;
        report.frozenHybrid.grade(first, labels);
        fetch(first, report.frozenHybrid);
        jdbc.update("DELETE FROM eligible WHERE id IN (SELECT superseded_event_id FROM decision_replacements)");
        // ContextService uses Instant.now for its lower bound. Keep canonical timestamps intact.
        try (var time = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            time.when(Instant::now).thenReturn(key.at);
            String query = key.prompt.replaceAll("(?U)\\s+", " ").strip();
            int end = query.offsetByCodePoints(0, Math.min(query.codePointCount(0, query.length()), 600));
            String normalized = query.substring(0, end);
            index(key.project, normalized, labels, report.explicitLexical);
            String body = search.call(
                    JSON.writeValueAsString(Map.of("query", normalized, "limit", 5, "excludeSession", session)));
            JsonNode result = JSON.readTree(body);
            if (!"ok".equals(text(result, "status"))) {
                require("invalid_request".equals(text(result, "status"))
                        || "invalid_query".equals(text(result, "status")));
                report.explicitSearch.invalid++;
            }
            gradeIndex(body, result, labels, report.explicitSearch);
            index(key.project, "", labels, report.projectRecencyControl);
            List<String> reference = FullPromptFtsReference.firstFive(jdbc, normalized);
            report.fullPromptFtsReference.grade(reference, labels);
            fetch(reference, report.fullPromptFtsReference);
        }
    }

    private void index(String project, String query, Map<String, String> labels, Grade grade) throws Exception {
        String body = tool.call(JSON.writeValueAsString(
                Map.of("project", project, "query", query, "withinHours", HOURS, "kinds", KINDS, "limit", 5)));
        JsonNode result = JSON.readTree(body);
        require(result.isObject() && "lexical".equals(text(result, "mode")));
        gradeIndex(body, result, labels, grade);
    }

    private void gradeIndex(String body, JsonNode result, Map<String, String> labels, Grade grade) throws Exception {
        List<String> ids = new ArrayList<>();
        result.required("items").forEach(item -> ids.add(text(item, "eventId")));
        require(ids.size() <= 5 && new LinkedHashSet<>(ids).size() == ids.size());
        grade.index.measure(body, 600, result);
        grade.grade(ids, labels);
        fetch(ids, grade);
    }

    private void fetch(List<String> ids, Grade grade) throws Exception {
        if (ids.isEmpty()) return;

        String body = tool.call(JSON.writeValueAsString(Map.of("ids", ids)));
        JsonNode fetched = JSON.readTree(body);
        require(fetched.required("missingIds").isEmpty()
                && fetched.required("items").size() == ids.size());
        grade.fetch.measure(body, 1500, fetched);
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            JsonNode item = fetched.path("items").get(i);
            require(id.equals(text(item, "eventId")));
            var source = jdbc.queryForMap("""
                SELECT e.session_id,e.source,e.event_type,e.observed_at,e.text FROM recorded_events e
                JOIN eligible k ON e.id=k.id WHERE e.id=?
                """, id);
            require(source.get("session_id").equals(text(item, "sessionId"))
                    && source.get("observed_at").equals(text(item, "observedAt"))
                    && source.get("event_type").equals(text(item, "eventType"))
                    && source.get("source").equals(text(item, "source")));
            String canonical = (String) source.get("text");
            String returned =
                    item.path("text").isNull() ? null : item.required("text").asText();
            if (item.path("truncated").asBoolean()) {
                require(canonical != null
                        && returned != null
                        && (returned.isEmpty()
                                || returned.endsWith("…")
                                        && canonical.startsWith(returned.substring(0, returned.length() - 1))));
                grade.clippedExactPrefix++;
            } else {
                require(java.util.Objects.equals(canonical, returned));
                grade.completeText++;
            }
            grade.exactIdAndText++;
        }
    }

    private static String text(JsonNode node, String key) {
        JsonNode field = node.required(key);
        require(field.isTextual() && !field.textValue().isBlank());

        return field.textValue();
    }

    static void require(boolean condition) {
        if (!condition) throw new IllegalStateException("Replay input or source-fidelity check failed");
    }
}
