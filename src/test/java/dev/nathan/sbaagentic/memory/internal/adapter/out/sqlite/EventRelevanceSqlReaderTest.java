package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.memory.MemoryRetrievalOperations;
import dev.nathan.sbaagentic.memory.MemoryRetrievalUnavailable;
import dev.nathan.sbaagentic.memory.internal.application.port.EventRelevanceReader.EventMatch;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorder;
import dev.nathan.sbaagentic.recording.EventTextIndex;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.context.ContextConfiguration;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

/**
 * Ask's lexical leg against a real SQLite file: FTS5 bm25 ranking with any-term matching, the
 * LIKE fallback search also uses while the index is not ready, and ID lookups for vector hits.
 */
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        properties = {"sba.local-ai.enabled=false", "sba.summary.backend=local", "sba.memory.embedding.enabled=false"})
class EventRelevanceSqlReaderTest {

    @Autowired
    EventRecorder recorder;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    EventRelevanceSqlReader reader;

    @Autowired
    EventTextIndex textIndex;

    @Autowired
    MemoryRetrievalOperations retrieval;

    @Test
    void historicalCredentialAcrossFourThousandIsMaskedBeforeTheSqlWindowEnds() {
        String term = uniqueTerm();
        String id = capture("Observation", term);
        String text = "a".repeat(3900) + " " + term + " " + "x".repeat(64) + " ghp_" + "A7b".repeat(14);
        jdbcTemplate.update("UPDATE agent_events SET text = ? WHERE id = ?", text, id);

        var hit = retrieval.lexical(term, 1).getFirst();
        assertThat(hit.id()).isEqualTo(id);
        assertThat(hit.snippet()).contains(term, "[REDACTED]").doesNotContain("A7b");
        assertThat(hit.text()).doesNotContain("A7b");
    }

    @Test
    void askSkipsReplacedDecisionsInLexicalAndVectorResults() {
        String term = uniqueTerm();
        String old = capture("Decision", term + " " + term + " " + term);
        String current = capture("Decision", "Choose the current " + term);
        jdbcTemplate.update(
                "INSERT INTO decision_replacements "
                        + "(superseded_event_id, superseding_event_id, created_at) VALUES (?, ?, ?)",
                old,
                current,
                Instant.now().toString());

        try {
            var fallback = new EventRelevanceSqlReader(jdbcTemplate, "sqlite", new NotReadyIndex());
            for (var leg : List.of(reader, fallback)) {
                assertThat(leg.rank(List.of(term), 1))
                        .extracting(EventMatch::id)
                        .containsExactly(current);
                assertThat(leg.events(List.of(old, current), 1))
                        .extracting(EventMatch::id)
                        .containsExactly(current);
            }
        } finally {
            // Other tests share this database and delete their events between cases.
            jdbcTemplate.update("DELETE FROM decision_replacements WHERE superseded_event_id = ?", old);
        }
    }

    @Test
    void readyIndexRanksByBm25AndMatchesAnyTerm() {
        String rare = uniqueTerm();
        String common = uniqueTerm();
        String strong = capture("Decision", "Pin " + rare + " and " + common + " together; " + rare + " wins.");
        String weak = capture("Observation", "Only " + common + " here, among many other ordinary words.");
        capture("Observation", "Nothing relevant to the question at all.");

        List<EventMatch> ranked = reader.rank(List.of(rare, common), 10);

        assertThat(reader.lexicalMode()).isEqualTo("fts5_bm25");
        assertThat(ranked).extracting(EventMatch::id).containsExactly(strong, weak);
        assertThat(ranked.getFirst().score()).isGreaterThan(ranked.getLast().score());
        assertThat(ranked.getFirst().eventType()).isEqualTo("Decision");
        assertThat(ranked.getFirst().source()).isEqualTo("codex");
        assertThat(ranked.getFirst().sessionCwd()).isEqualTo("/work/relevance");
        assertThat(ranked.getFirst().observedAt()).isEqualTo("2026-12-01T10:00:00Z");
    }

    @Test
    void longTermsMatchAsTokenPrefixes() {
        String stem = uniqueTerm();
        String event = capture("Observation", "The " + stem + "ing step finished.");

        assertThat(reader.rank(List.of(stem), 5)).extracting(EventMatch::id).containsExactly(event);
        assertThat(EventRelevanceSqlReader.anyTerm(List.of("cache", "go", "a\"b")))
                .isEqualTo("\"cache\"* OR \"go\" OR \"a\"\"b\"");
    }

    @Test
    void indexNotReadyFallsBackToLikeRankedByDistinctTerms() {
        String first = uniqueTerm();
        String second = uniqueTerm();
        String both = capture("Decision", "Covers " + first + " and " + second + ".");
        String one = capture("Observation", "Covers " + second + " alone.");
        var fallback = new EventRelevanceSqlReader(jdbcTemplate, "sqlite", new NotReadyIndex());

        List<EventMatch> ranked = fallback.rank(List.of(first, second), 10);

        assertThat(fallback.lexicalMode()).isEqualTo("like");
        assertThat(ranked).extracting(EventMatch::id).containsExactly(both, one);
        assertThat(ranked).extracting(EventMatch::score).containsExactly(2.0, 1.0);
    }

    @Test
    void likeReplacesAResultSupersededBetweenScoringAndFetching() {
        String term = uniqueTerm();
        String extra = uniqueTerm();
        String winner = capture("Decision", term + " " + extra);
        String next = capture("Decision", term);
        var concurrent = new JdbcTemplate(jdbcTemplate.getDataSource()) {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
                List<T> rows = super.query(sql, mapper, args);
                // Only scoring binds search terms. The folder lookup uses a literal LIKE.
                if (sql.contains("LIKE ?")) {
                    jdbcTemplate.update(
                            "INSERT INTO decision_replacements VALUES (?, ?, ?)",
                            winner,
                            next,
                            Instant.now().toString());
                }

                return rows;
            }
        };
        var fallback = new EventRelevanceSqlReader(concurrent, "sqlite", new NotReadyIndex());
        try {
            assertThat(fallback.rank(List.of(term, extra), 1))
                    .extracting(EventMatch::id)
                    .containsExactly(next);
        } finally {
            jdbcTemplate.update("DELETE FROM decision_replacements WHERE superseded_event_id = ?", winner);
        }
    }

    @Test
    void likeOnlyLoadsWideTextForTheFinalRows() {
        String term = uniqueTerm();
        String late = uniqueTerm();
        for (int i = 0; i < 10; i++) {
            capture("Observation", term + "x".repeat(4_000) + late);
        }
        String best = capture("Decision", term + " " + late + "y".repeat(5_000));
        var measured = new JdbcTemplate(jdbcTemplate.getDataSource()) {
            int wideRows;

            @Override
            public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {

                return super.query(
                        sql,
                        (rs, n) -> {
                            if (rs.getString("text").length() > 4_000) {
                                wideRows++;
                            }

                            return mapper.mapRow(rs, n);
                        },
                        args);
            }
        };
        var fallback = new EventRelevanceSqlReader(measured, "sqlite", new NotReadyIndex());
        var hits = fallback.rank(List.of(term, late), 2);
        assertThat(hits).extracting(EventMatch::score).containsExactly(2.0, 1.0);
        assertThat(hits.getFirst().id()).isEqualTo(best);
        assertThat(hits.getFirst().text()).hasSizeGreaterThan(4_000);
        assertThat(measured.wideRows).isEqualTo(2);
    }

    @Test
    void sqliteLikeFallbackReadsOnlyTheNewestEvents() {
        String term = uniqueTerm();
        capture("Observation", "Older mention of " + term + ".");
        String newest = capture("Observation", "Newest mention of " + term + ".");
        var windowed = new EventRelevanceSqlReader(jdbcTemplate, "sqlite", new NotReadyIndex(), null, 1, 1);

        assertThat(windowed.rank(List.of(term), 10)).extracting(EventMatch::id).containsExactly(newest);
    }

    @Test
    void bm25PastTheReadDeadlineRetriesOverTheNewestEvents() {
        String term = uniqueTerm();
        capture("Observation", "Older mention of " + term + ".");
        String newest = capture("Observation", "Newest mention of " + term + ".");
        var deadline = new InterruptingJdbcTemplate(jdbcTemplate, 1);
        var retrying = new EventRelevanceSqlReader(deadline, "sqlite", textIndex, null, 1, 1);

        assertThat(retrying.rank(List.of(term), 10)).extracting(EventMatch::id).containsExactly(newest);
        assertThat(deadline.interrupted).isEqualTo(1);
        assertThat(retrying.lexicalMode()).isEqualTo("fts5_bm25");
    }

    @Test
    void bm25PastTheDeadlineTwiceIsUnavailableWithoutDisablingTheIndex() {
        String term = uniqueTerm();
        capture("Observation", "Mention of " + term + ".");
        var deadline = new InterruptingJdbcTemplate(jdbcTemplate, 2);
        var retrying = new EventRelevanceSqlReader(deadline, "sqlite", textIndex, null, 1, 1);

        assertThatThrownBy(() -> retrying.rank(List.of(term), 10))
                .isInstanceOf(MemoryRetrievalUnavailable.class)
                .hasMessage(EventRelevanceSqlReader.DEADLINE_MESSAGE);
        assertThat(deadline.interrupted).isEqualTo(2);
        assertThat(retrying.lexicalMode()).isEqualTo("fts5_bm25");
    }

    @Test
    void postgresReportsItsLikePath() {
        var postgres = new EventRelevanceSqlReader(jdbcTemplate, "postgres", new NotReadyIndex());

        assertThat(postgres.lexicalMode()).isEqualTo("postgres_like");
    }

    @Test
    void anAskCitationKeepsTheEntryDirectoryAfterAMove() {
        String term = uniqueTerm();
        String id = capture("Decision", term);
        jdbcTemplate.update(
                "UPDATE agent_sessions SET cwd='/other' WHERE id = (SELECT session_id FROM agent_events WHERE id=?)",
                id);

        assertThat(reader.events(List.of(id), 1).getFirst().sessionCwd()).isEqualTo("/work/relevance");
        assertThat(retrieval.lexical(term, 1).getFirst().sourcePath()).isEqualTo("/work/relevance");
    }

    @Test
    void eventsKeepTheRequestedOrderAndSkipUnknownIds() {
        String a = capture("Decision", "First " + uniqueTerm());
        String b = capture("Handoff", "Second " + uniqueTerm());

        assertThat(reader.events(List.of(b, "missing-id", a), 3))
                .extracting(EventMatch::id)
                .containsExactly(b, a);
        assertThat(reader.events(List.of("missing-id", b, a), 1))
                .extracting(EventMatch::id)
                .containsExactly(b);
        assertThat(reader.events(List.of(), 3)).isEmpty();
        assertThat(reader.rank(List.of(), 5)).isEmpty();
    }

    private String capture(String type, String text) {

        return recorder.ingest(new EventIngestRequest(
                        "codex",
                        "relevance-" + UUID.randomUUID(),
                        null,
                        type,
                        "assistant",
                        text,
                        "/work/relevance",
                        null,
                        null,
                        null,
                        Map.of(),
                        Instant.parse("2026-12-01T10:00:00Z")))
                .eventId();
    }

    private static String uniqueTerm() {

        return "zq" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    /** Fails the first {@code failures} FTS MATCH queries the way the SQLite read deadline does. */
    private static final class InterruptingJdbcTemplate extends JdbcTemplate {
        private final int failures;
        private int interrupted;

        InterruptingJdbcTemplate(JdbcTemplate delegate, int failures) {
            super(delegate.getDataSource());
            this.failures = failures;
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            if (sql.contains("event_fts MATCH") && interrupted < failures) {
                interrupted++;
                SQLiteException cause = new SQLiteException("interrupted", SQLiteErrorCode.SQLITE_INTERRUPT);
                throw new UncategorizedSQLException("rank", sql, cause);
            }

            return super.query(sql, rowMapper, args);
        }
    }

    private static final class NotReadyIndex implements EventTextIndex {

        @Override
        public boolean ready() {

            return false;
        }

        @Override
        public void markUnavailable() {}
    }
}
