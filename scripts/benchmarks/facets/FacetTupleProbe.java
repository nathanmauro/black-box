import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.EventFacetCounts;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.EventFtsIndex;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.RecordingSqlStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** Compares the packaged facet query with one candidate on the same connection and fixture. */
public class FacetTupleProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MARKER = "<matched rows>";

    private static final String TUPLES = """
        WITH tuples AS MATERIALIZED (
            SELECT u.source, u.event_type, u.tool_name, u.project_key, COUNT(*) AS n
            FROM (%s) u GROUP BY u.source, u.event_type, u.tool_name, u.project_key
        )
        SELECT 'total' AS field, '' AS value, COALESCE(SUM(n), 0) AS cnt FROM tuples
        UNION ALL SELECT 'source', source, SUM(n) FROM tuples GROUP BY 2
        UNION ALL SELECT 'kind', event_type, SUM(n) FROM tuples GROUP BY 2
        UNION ALL SELECT 'tool', tool_name, SUM(n) FROM tuples WHERE tool_name IS NOT NULL GROUP BY 2
        UNION ALL SELECT 'project', project_key, SUM(n) FROM tuples GROUP BY 2
        """;

    private record Key(String field, String value) {}

    private record Timed(double ms, EventFacetCounts body, Map<Key, Long> buckets) {}

    private record Scenario(String name, String query, int count) {}

    private static final class CandidateJdbc extends JdbcTemplate {
        private final JdbcTemplate fixture;
        private final String prefix;
        private final String suffix;
        final Map<Key, Long> buckets = new LinkedHashMap<>();
        boolean candidate;
        boolean recognized;

        CandidateJdbc(JdbcTemplate fixture) throws Exception {
            // The server binds a fresh template to a pooled SQLite reader. Keep the
            // fixture connection on the delegate so every query reaches this observer.
            this.fixture = fixture;
            var method = RecordingSqlStore.class.getDeclaredMethod("groupedFacetCounts", CharSequence.class);
            method.setAccessible(true);
            String shipped = (String) method.invoke(null, MARKER);
            int location = shipped.indexOf(MARKER);
            prefix = shipped.substring(0, location);
            suffix = shipped.substring(location + MARKER.length());
        }

        @Override
        public void query(String sql, RowCallbackHandler handler, Object... params) {
            recognized = sql.startsWith(prefix) && sql.endsWith(suffix);
            if (candidate && recognized) {
                String matched = sql.substring(prefix.length(), sql.length() - suffix.length());
                sql = TUPLES.formatted(matched);
            }
            fixture.query(
                    sql,
                    rs -> {
                        var key = new Key(rs.getString("field"), rs.getString("value"));
                        if (buckets.put(key, rs.getLong("cnt")) != null) {
                            throw new IllegalStateException("Duplicate raw facet bucket " + key);
                        }
                        handler.processRow(rs);
                    },
                    params);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3) {
            throw new IllegalArgumentException("Usage: FacetTupleProbe sqlite|postgres new-directory [repetitions]");
        }
        boolean pg = args[0].equals("postgres");
        if (!pg && !args[0].equals("sqlite")) {
            throw new IllegalArgumentException("Select sqlite or postgres");
        }
        int repetitions = args.length == 3 ? Integer.parseInt(args[2]) : 20;
        if (repetitions < 1) {
            throw new IllegalArgumentException("Positive repetitions required");
        }
        Path folder = Files.createDirectory(Path.of(args[1]));
        try (Connection cx = open(folder, pg);
                var fixture = isolate(cx, pg)) {
            seed(cx, pg);
            var connection = new JdbcTemplate(new SingleConnectionDataSource(cx, true));
            var jdbc = new CandidateJdbc(connection);
            var clock = Clock.systemUTC();
            var fts = new EventFtsIndex(connection, clock) {
                @Override
                public boolean ready() {

                    return !pg;
                }
            };
            var store = new RecordingSqlStore(jdbc, JSON, clock, fts, pg ? "postgres" : "sqlite", null);
            var cases = new ArrayList<>(List.of(
                    new Scenario("single-tuple-session", "session:low", 620_000),
                    new Scenario("distinct-tuples", "-source:manual", 160_000),
                    new Scenario("all-with-filter", "-source:absentfixture", 780_000),
                    new Scenario("exclude-two-sources", "-source:manual -source:source-7", 140_000),
                    new Scenario("eight-event-session", "session:s-0", 8),
                    new Scenario("empty-session", "session:absentfixture", 0)));
            if (!pg) {
                cases.addAll(List.of(
                        new Scenario("620k-matches-one-tuple", "lowfixture", 620_000),
                        new Scenario("160k-matches-distinct-tuples", "highfixture", 160_000),
                        new Scenario("both-populations", "bothfixture", 780_000),
                        new Scenario("excluded-source", "-source:source-7 highfixture", 140_000),
                        new Scenario("one-match", "unique159999", 1),
                        new Scenario("empty", "absentfacetword", 0)));
            }
            var report = new LinkedHashMap<String, Object>();
            report.put("engine", cx.getMetaData().getDatabaseProductVersion());
            report.put("pairsPerCase", repetitions);
            if (pg) {
                var skipped = store.facetCounts("lowfixture", false, List.of(), false);
                if (!EventFacetCounts.skipped("backfill").equals(skipped) || jdbc.recognized) {
                    throw new IllegalStateException("Unexpected free-text facet result with FTS unavailable");
                }
                report.put("freeTextReason", skipped.reason());
                report.put("workMem", connection.queryForObject("SHOW work_mem", String.class));
                report.put(
                        "parallelWorkers",
                        connection.queryForObject("SHOW max_parallel_workers_per_gather", String.class));
            }
            for (var item : cases) {
                var a = new ArrayList<Double>();
                var b = new ArrayList<Double>();
                int buckets = 0;
                for (int pair = -1; pair < repetitions; pair++) {
                    boolean reverse = pair % 2 == 0;
                    Timed first = measure(store, jdbc, item, reverse);
                    Timed second = measure(store, jdbc, item, !reverse);
                    if (!first.body().equals(second.body()) || !first.buckets().equals(second.buckets())) {
                        throw new IllegalStateException("Facet mismatch for " + item.name());
                    }
                    buckets = first.buckets().size();
                    if (pair >= 0) {
                        a.add(reverse ? second.ms() : first.ms());
                        b.add(reverse ? first.ms() : second.ms());
                    }
                }
                var summary = Map.of("shipped", stats(a), "tuples", stats(b), "allBuckets", buckets);
                report.put(item.name(), summary);
                JSON.writeValue(folder.resolve("report.json").toFile(), report);
                System.out.println(item.name() + " " + summary);
            }
        }
    }

    private static Timed measure(RecordingSqlStore store, CandidateJdbc jdbc, Scenario item, boolean candidate) {
        jdbc.candidate = candidate;
        jdbc.buckets.clear();
        jdbc.recognized = false;
        long start = System.nanoTime();
        var body = store.facetCounts(item.query(), false, List.of(), false);
        double ms = (System.nanoTime() - start) / 1_000_000.0;
        if (!jdbc.recognized || body.total() == null || body.total() != item.count()) {
            throw new IllegalStateException("Unexpected path or count for " + item.name() + ": " + body.total());
        }

        return new Timed(ms, body, Map.copyOf(jdbc.buckets));
    }

    static Map<String, Double> stats(List<Double> times) {
        Collections.sort(times);

        return Map.of(
                "p50Ms",
                times.get((times.size() - 1) / 2),
                "p95Ms",
                times.get((int) Math.ceil(times.size() * 0.95) - 1));
    }

    static Connection open(Path folder, boolean pg) throws Exception {
        if (!pg) {

            return DriverManager.getConnection(
                    "jdbc:sqlite:" + folder.resolve("fixture.db").toAbsolutePath());
        }
        String url = System.getenv("SBA_POSTGRES_TEST_URL");
        String expected = System.getenv("SBA_POSTGRES_TEST_EXPECTED_DATA_DIRECTORY");
        if (url == null || expected == null) {
            throw new IllegalArgumentException("Disposable PG16 fixture required");
        }
        var cx = DriverManager.getConnection(
                url, System.getenv("SBA_POSTGRES_TEST_USERNAME"), System.getenv("SBA_POSTGRES_TEST_PASSWORD"));
        try (var statement = cx.createStatement();
                var result = statement.executeQuery("SELECT current_database(), current_setting('server_version_num'),"
                        + " current_setting('data_directory')")) {
            result.next();
            if (!"blackbox_test".equals(result.getString(1))
                    || result.getInt(2) / 10000 != 16
                    || !Path.of(expected)
                            .toRealPath()
                            .equals(Path.of(result.getString(3)).toRealPath())) {
                throw new IllegalStateException("Unexpected PostgreSQL fixture identity");
            }
        } catch (Exception ex) {
            cx.close();
            throw ex;
        }

        return cx;
    }

    static AutoCloseable isolate(Connection cx, boolean pg) throws Exception {
        if (!pg) {

            return () -> {};
        }
        String schema = "facet_tuple_" + UUID.randomUUID().toString().replace("-", "");
        cx.setAutoCommit(false);
        try (var statement = cx.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("SET search_path TO " + schema);
            cx.commit();
        }
        cx.setAutoCommit(true);

        return () -> {
            if (!cx.getAutoCommit()) {
                cx.rollback();
            }
            cx.setAutoCommit(true);
            try (var cleanup = cx.createStatement()) {
                cleanup.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        };
    }

    static void seed(Connection cx, boolean pg) throws Exception {
        seed(cx, pg, false);
    }

    static void seed(Connection cx, boolean pg, boolean captureIndexes) throws Exception {
        try (Statement s = cx.createStatement()) {
            if (pg) {
                s.execute("SET statement_timeout TO '15s'");
            } else {
                s.execute("PRAGMA temp_store=MEMORY");
                s.execute("PRAGMA cache_size=-8192");
            }
            cx.setAutoCommit(false);
            s.execute("CREATE TABLE agent_sessions(id TEXT PRIMARY KEY, client_session_id TEXT, cwd TEXT)");
            s.execute("""
                CREATE TABLE agent_events(id TEXT PRIMARY KEY, session_id TEXT, source TEXT, event_type TEXT,
                    text TEXT, tool_name TEXT, tool_input_json TEXT, tool_output_json TEXT,
                    metadata_json TEXT, observed_at TEXT, human_text TEXT, role TEXT, recorded_project TEXT, project_key TEXT)
                """);
            s.execute("INSERT INTO agent_sessions VALUES('low','low','/fixture/low')");
            s.execute(series(20_000) + """
                INSERT INTO agent_sessions SELECT 's-'||n,'s-'||n,
                CASE WHEN n%53=0 THEN NULL WHEN n%71=0 THEN '/' ELSE '/fixture/'||(n%257)||'/' END FROM ns
                """);
            s.execute(series(620_000) + """
                INSERT INTO agent_events(id,session_id,source,event_type,text,tool_name,observed_at,role)
                SELECT 'lo-'||n,'low','manual','PostToolUse','bothfixture lowfixture lowkey'||n,
                       'Bash','2026-01-01T00:00:00Z','tool' FROM ns
                """);
            s.execute(series(160_000) + """
                INSERT INTO agent_events(id,session_id,source,event_type,text,tool_name,observed_at,role)
                SELECT 'hi-'||n,'s-'||(n%20000),'source-'||(n/20000),'evt-'||(n%17),
                       'bothfixture highfixture unique'||n,CASE WHEN n%7=0 THEN NULL ELSE 'tool-'||(n%71) END,
                       '2026-01-01T00:00:00Z','tool' FROM ns
                """);
            s.execute("""
                UPDATE agent_events SET project_key = coalesce(nullif(rtrim(s.cwd, '/'), ''),
                       CASE WHEN s.cwd IS NULL THEN '__no_project__' ELSE '/' END), recorded_project = s.cwd
                FROM agent_sessions s WHERE s.id = agent_events.session_id
                """);
            if (!pg) {
                s.execute("CREATE VIRTUAL TABLE event_fts USING fts5(text)");
                s.execute("INSERT INTO event_fts(rowid,text) SELECT rowid,text FROM agent_events");
            }
            s.execute("CREATE INDEX fixture_session ON agent_events(session_id)");
            if (captureIndexes) {
                s.execute("CREATE INDEX fixture_source ON agent_events(source, event_type, observed_at DESC)");
                s.execute("CREATE INDEX fixture_tool ON agent_events(tool_name, observed_at DESC)");
                s.execute("CREATE INDEX fixture_type ON agent_events(event_type, observed_at DESC)");
                s.execute("CREATE INDEX fixture_client_session ON agent_sessions(client_session_id)");
            }
            s.execute("ANALYZE agent_events");
            s.execute("ANALYZE agent_sessions");
            cx.commit();
            if (pg) {
                s.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
            } else {
                s.execute("PRAGMA query_only=ON");
            }
        }
    }

    private static String series(int count) {

        return "WITH RECURSIVE ns(n) AS (VALUES(0) UNION ALL SELECT n+1 FROM ns WHERE n+1<" + count + ") ";
    }
}
