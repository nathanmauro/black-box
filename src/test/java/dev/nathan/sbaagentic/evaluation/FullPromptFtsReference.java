package dev.nathan.sbaagentic.evaluation;

import dev.nathan.sbaagentic.query.SqlInstant;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

/** Offline BM25 reference over the replay's already time-scoped, session-excluded event view. */
final class FullPromptFtsReference {
    private FullPromptFtsReference() {}

    static List<String> firstFive(JdbcTemplate jdbc, String prompt) {
        // Fresh corpus statistics per prompt. Ineligible text must never affect BM25 weights.
        jdbc.execute("DROP TABLE IF EXISTS temp.reference_events");
        jdbc.execute("CREATE VIRTUAL TABLE temp.reference_events USING fts5(text, event_id UNINDEXED, event_time"
                + " UNINDEXED)");
        String eventTime = SqlInstant.column("e.observed_at", false).expression();
        jdbc.update("INSERT INTO reference_events(text,event_id,event_time) SELECT e.text,e.id," + eventTime
                + " FROM temp.agent_events e");

        jdbc.execute("CREATE VIRTUAL TABLE IF NOT EXISTS temp.reference_query USING fts5(prompt)");
        jdbc.execute(
                "CREATE VIRTUAL TABLE IF NOT EXISTS temp.reference_terms USING fts5vocab(reference_query, 'instance')");
        jdbc.update("DELETE FROM reference_query");
        jdbc.update("INSERT INTO reference_query(prompt) VALUES (?)", prompt);
        List<String> terms =
                jdbc.queryForList("SELECT term FROM reference_terms GROUP BY term ORDER BY min(offset)", String.class);
        if (terms.isEmpty()) {

            return List.of();
        }
        String expression = terms.stream()
                .map(term -> "\"" + term.replace("\"", "\"\"") + "\"")
                .collect(Collectors.joining(" OR "));

        return jdbc.queryForList("""
            SELECT event_id FROM reference_events WHERE reference_events MATCH ?
            ORDER BY bm25(reference_events), event_time DESC, event_id DESC LIMIT 5
            """, String.class, expression);
    }
}
