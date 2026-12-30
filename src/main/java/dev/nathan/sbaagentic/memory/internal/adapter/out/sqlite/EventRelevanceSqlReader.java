package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.memory.MemoryRetrievalUnavailable;
import dev.nathan.sbaagentic.memory.internal.application.port.EventRelevanceReader;
import dev.nathan.sbaagentic.query.SqlInstant;
import dev.nathan.sbaagentic.recording.EventProject;
import dev.nathan.sbaagentic.recording.EventTextIndex;
import dev.nathan.sbaagentic.recording.SqliteReadInterrupt;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lexical relevance over the recording-owned event tables. On SQLite with a ready FTS5 index the
 * terms are OR-ed into one MATCH and ranked by {@code bm25()}; otherwise (index still backfilling,
 * a failed MATCH, or PostgreSQL) the same per-term LIKE predicates that search falls back to select
 * recent candidates, ranked by how many distinct terms each one contains.
 *
 * <p>Each ranking attempt is its own read-only transaction, so on SQLite each gets the 2 s read
 * deadline. A bm25 ranking that outruns it (very common terms on a large ledger) is retried over
 * the newest events only, and the SQLite LIKE scan is always limited to them: a rare term would
 * otherwise read the whole table.
 */
@Repository
public class EventRelevanceSqlReader implements EventRelevanceReader {

    // Give the redactor its full scan budget and one character to signal truncation.
    // A credential can straddle the end of the 4,000-character citation window.
    private static final int SCAN_CHARS = 50_001;

    /** bm25 column weights for {@code event_fts(text, tool_name, extra)}: prose outranks tool JSON. */
    private static final String BM25 = "bm25(event_fts, 4.0, 2.0, 1.0)";

    /** The LIKE path scans by recency, so it ranks a bounded candidate window. */
    private static final int LIKE_CANDIDATES_PER_RESULT = 10;

    private static final int MAX_LIKE_CANDIDATES = 500;

    /** Newest events a bm25 retry ranks after the full-ledger ranking hit the read deadline. */
    static final long RECENT_BM25_ROWS = 100_000;

    /** Newest events the SQLite LIKE scan reads; about 0.4 s at five terms over 3 KB rows. */
    static final long RECENT_LIKE_ROWS = 20_000;

    static final String DEADLINE_MESSAGE = "lexical retrieval exceeded the SQLite read deadline";

    private static final String COLUMNS = """
        e.id, e.session_id, e.client_session_id, e.source, e.event_type, e.observed_at,
        substr(e.text, 1, %d) AS text, e.tool_name, s.title AS session_title, %s AS session_cwd
        """.formatted(SCAN_CHARS, EventProject.DIRECTORY);

    private final JdbcTemplate jdbcTemplate;
    private final boolean postgres;
    private final SqlInstant observedTime;
    private final EventTextIndex textIndex;
    private final TransactionTemplate readTransaction;
    private final long recentBm25Rows;
    private final long recentLikeRows;

    @Autowired
    public EventRelevanceSqlReader(
            JdbcTemplate jdbcTemplate,
            @Value("${sba.storage.backend:sqlite}") String backend,
            ObjectProvider<EventTextIndex> textIndex,
            PlatformTransactionManager transactions) {
        this(jdbcTemplate, backend, textIndex.getIfAvailable(), transactions);
    }

    /** Without a transaction manager each attempt runs in auto-commit, with no read deadline. */
    public EventRelevanceSqlReader(JdbcTemplate jdbcTemplate, String backend, EventTextIndex textIndex) {
        this(jdbcTemplate, backend, textIndex, null);
    }

    public EventRelevanceSqlReader(
            JdbcTemplate jdbcTemplate,
            String backend,
            EventTextIndex textIndex,
            PlatformTransactionManager transactions) {
        this(jdbcTemplate, backend, textIndex, transactions, RECENT_BM25_ROWS, RECENT_LIKE_ROWS);
    }

    EventRelevanceSqlReader(
            JdbcTemplate jdbcTemplate,
            String backend,
            EventTextIndex textIndex,
            PlatformTransactionManager transactions,
            long recentBm25Rows,
            long recentLikeRows) {
        this.jdbcTemplate = jdbcTemplate;
        this.postgres = "postgres".equals(backend);
        this.observedTime = SqlInstant.column("e.observed_at", postgres);
        this.textIndex = textIndex;
        this.readTransaction = readOnly(transactions);
        this.recentBm25Rows = recentBm25Rows;
        this.recentLikeRows = recentLikeRows;
    }

    @Override
    public String lexicalMode() {
        if (postgres) {
            return "postgres_like";
        }

        return ftsReady() ? "fts5_bm25" : "like";
    }

    @Override
    public List<EventMatch> rank(List<String> terms, int limit) {
        if (terms == null || terms.isEmpty() || limit <= 0) {
            return List.of();
        }
        try {
            return rankWithinDeadline(terms, limit);
        } catch (DataAccessException ex) {
            if (SqliteReadInterrupt.causedBy(ex)) {
                throw new MemoryRetrievalUnavailable(DEADLINE_MESSAGE);
            }
            throw ex;
        }
    }

    private List<EventMatch> rankWithinDeadline(List<String> terms, int limit) {
        if (!ftsReady()) {
            return read(() -> rankByLike(terms, limit));
        }
        try {
            return read(() -> rankByBm25(terms, limit, 0L));
        } catch (DataAccessException ex) {
            if (SqliteReadInterrupt.causedBy(ex)) {
                // Common terms on a large ledger outran the deadline; the newest events still answer.
                return read(() -> rankByBm25(terms, limit, recentRowFloor(recentBm25Rows)));
            }
            // A pool timeout says nothing about the FTS table.
            if (ex instanceof CannotGetJdbcConnectionException) {
                throw ex;
            }
            // A broken FTS table must never take retrieval down: report it and rescan.
            textIndex.markUnavailable();

            return read(() -> rankByLike(terms, limit));
        }
    }

    @Override
    @Transactional(readOnly = true)
    public List<EventMatch> events(List<String> eventIds, int limit) {
        if (eventIds == null || eventIds.isEmpty() || limit <= 0) {
            return List.of();
        }
        // Filter missing and superseded IDs before limiting the ranked candidates. Only
        // the surviving citations need the wider scan window, in their original order.
        String values = IntStream.range(0, eventIds.size())
                .mapToObj(index -> "(?, " + index + ")")
                .collect(Collectors.joining(", "));
        String sql = """
                WITH wanted(id, position) AS (VALUES %s),
                selected AS (
                    SELECT w.id, w.position FROM wanted w
                    JOIN agent_events e ON e.id = w.id
                    WHERE NOT EXISTS (SELECT 1 FROM decision_replacements r WHERE r.superseded_event_id = w.id)
                    ORDER BY w.position LIMIT ?
                )
                SELECT %s
                  FROM selected
                  JOIN agent_events e ON e.id = selected.id
                  LEFT JOIN agent_sessions s ON s.id = e.session_id
                 ORDER BY selected.position
                """.formatted(values, COLUMNS);
        List<Object> args = new ArrayList<>(eventIds);
        args.add(limit);

        return jdbcTemplate.query(sql, mapper(0.0), args.toArray());
    }

    private boolean ftsReady() {
        return !postgres && textIndex != null && textIndex.ready();
    }

    private <T> T read(Supplier<T> attempt) {
        if (readTransaction == null) {
            return attempt.get();
        }

        return readTransaction.execute(status -> attempt.get());
    }

    private static TransactionTemplate readOnly(PlatformTransactionManager transactions) {
        if (transactions == null) {
            return null;
        }
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setReadOnly(true);

        return template;
    }

    /** Rowids grow with ingestion, so the newest {@code rows} events sit above this floor. */
    private long recentRowFloor(long rows) {
        Long newest = jdbcTemplate.queryForObject("SELECT coalesce(max(rowid), 0) FROM agent_events", Long.class);

        return Math.max(0L, (newest == null ? 0L : newest) - rows);
    }

    private List<EventMatch> rankByBm25(List<String> terms, int limit, long rowFloor) {
        // bm25() is negative and smaller is better; the subquery bounds the join to the top rows.
        String sql = "SELECT " + COLUMNS + ", m.score\n" + """
              FROM (SELECT rowid, %s AS score
                      FROM event_fts
                     WHERE event_fts MATCH ?
                       AND rowid > ?
                       AND rowid NOT IN (SELECT old.rowid FROM decision_replacements r
                                        JOIN agent_events old ON old.id = r.superseded_event_id)
                     ORDER BY score
                     LIMIT ?) m
              JOIN agent_events e ON e.rowid = m.rowid
              LEFT JOIN agent_sessions s ON s.id = e.session_id
             ORDER BY m.score, e.id
            """.formatted(BM25);

        return jdbcTemplate.query(
                sql, (rs, row) -> mapper(-rs.getDouble("score")).mapRow(rs, row), anyTerm(terms), rowFloor, limit);
    }

    private List<EventMatch> rankByLike(List<String> terms, int limit) {
        List<Object> args = new ArrayList<>();
        List<String> predicates = new ArrayList<>();
        for (String term : terms) {
            String like = "%" + term.toLowerCase(Locale.ROOT) + "%";
            predicates.add("(lower(coalesce(e.text, '')) LIKE ?"
                    + " OR lower(coalesce(e.tool_name, '')) LIKE ?"
                    + " OR lower(coalesce(e.metadata_json, '')) LIKE ?)");
            args.add(like);
            args.add(like);
            args.add(like);
        }
        String recent = "";
        if (!postgres) {
            // A rare term would otherwise read every row before the deadline cuts it off.
            recent = "AND e.rowid > ?";
            args.add(recentRowFloor(recentLikeRows));
        }
        args.add(Math.min(MAX_LIKE_CANDIDATES, limit * LIKE_CANDIDATES_PER_RESULT));
        String sql = """
                SELECT e.id, substr(e.text, 1, 4000) AS text, e.tool_name
                  FROM agent_events e
                 WHERE (%s)
                   AND NOT EXISTS (SELECT 1 FROM decision_replacements r WHERE r.superseded_event_id = e.id)
                   %s
                 ORDER BY %s
                 LIMIT ?
                """.formatted(String.join("\n    OR ", predicates), recent, observedTime.descending("e.id"));
        record Candidate(String id, double score) {}
        List<Candidate> candidates = jdbcTemplate.query(
                sql,
                (rs, row) -> new Candidate(
                        rs.getString("id"), termsPresent(rs.getString("text"), rs.getString("tool_name"), terms)),
                args.toArray());

        // Candidates arrive newest first. A stable sort keeps recency as the tiebreak.
        Map<String, Double> scores = new LinkedHashMap<>();
        candidates.stream()
                .sorted(Comparator.comparingDouble(Candidate::score).reversed())
                .forEach(match -> scores.put(match.id(), match.score()));

        return events(new ArrayList<>(scores.keySet()), limit).stream()
                .map(match -> withScore(match, scores.get(match.id())))
                .toList();
    }

    /** Distinct terms in the cited text or tool name; a metadata-only match still counts a little. */
    private static double termsPresent(String text, String tool, List<String> terms) {
        String haystack = ((text == null ? "" : text) + " " + (tool == null ? "" : tool)).toLowerCase(Locale.ROOT);
        long present = terms.stream().filter(haystack::contains).count();

        return present == 0 ? 0.5 : present;
    }

    /** Any term may match; each is a quoted token prefix, as in search, once it is long enough. */
    static String anyTerm(List<String> terms) {
        List<String> phrases = new ArrayList<>();
        for (String term : terms) {
            String quoted = "\"" + term.replace("\"", "\"\"") + "\"";
            phrases.add(term.length() >= 4 ? quoted + "*" : quoted);
        }

        return String.join(" OR ", phrases);
    }

    private static EventMatch withScore(EventMatch match, double score) {
        return new EventMatch(
                match.id(),
                score,
                match.sessionId(),
                match.clientSessionId(),
                match.source(),
                match.eventType(),
                match.observedAt(),
                match.text(),
                match.toolName(),
                match.sessionTitle(),
                match.sessionCwd());
    }

    private static RowMapper<EventMatch> mapper(double score) {
        return (rs, row) -> new EventMatch(
                rs.getString("id"),
                score,
                rs.getString("session_id"),
                rs.getString("client_session_id"),
                rs.getString("source"),
                rs.getString("event_type"),
                rs.getString("observed_at"),
                rs.getString("text"),
                rs.getString("tool_name"),
                rs.getString("session_title"),
                rs.getString("session_cwd"));
    }
}
