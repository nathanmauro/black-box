package dev.nathan.sbaagentic.evaluation;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.DriverManager;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class FullPromptFtsReferenceTest {
    @Test
    void usesAllDistinctUnicodeTokensAsAlternativesWithBm25AndStableTies() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            jdbc.execute("CREATE TEMP TABLE material(id TEXT, text TEXT, observed_at TEXT, eligible INTEGER)");
            jdbc.execute("CREATE TEMP VIEW agent_events AS SELECT * FROM material WHERE eligible=1");
            String now = "2024-04-01T00:00:00Z";
            for (String id : List.of("short-a", "short-b")) {
                insert(jdbc, id, "café", now, true);
            }
            insert(jdbc, "old", "café", "2024-03-30T00:00:00Z", true);
            insert(jdbc, "verbose", "café " + "filler ".repeat(100), now, true);
            insert(jdbc, "alternative", "hazelnut", now, true);
            insert(jdbc, "operator", "near", now, true);

            var ranked = List.of("short-b", "short-a", "old", "verbose");
            assertEquals(ranked, FullPromptFtsReference.firstFive(jdbc, "CaFÉ"));
            assertEquals(ranked, FullPromptFtsReference.firstFive(jdbc, "cafe CAFE café"));
            assertEquals(List.of(), FullPromptFtsReference.firstFive(jdbc, "  : //* -👉"));
            assertEquals(List.of("operator"), FullPromptFtsReference.firstFive(jdbc, "\"NEAR\""));
            assertEquals(
                    List.of("alternative", "short-b", "short-a", "old", "verbose"),
                    FullPromptFtsReference.firstFive(jdbc, "\"café\" *:hazelnut ("));

            for (int i = 0; i < 50; i++) {
                insert(jdbc, "excluded-" + i, "café hazelnut", now, false);
            }
            assertEquals(
                    List.of("alternative", "short-b", "short-a", "old", "verbose"),
                    FullPromptFtsReference.firstFive(jdbc, "café hazelnut"));
            assertEquals(6, jdbc.queryForObject("SELECT count(*) FROM reference_events", Integer.class));
            jdbc.update("UPDATE material SET eligible=0 WHERE id='alternative'");
            assertEquals(List.of(), FullPromptFtsReference.firstFive(jdbc, "hazelnut"));
            assertEquals(5, jdbc.queryForObject("SELECT count(*) FROM reference_events", Integer.class));
        }
    }

    private static void insert(JdbcTemplate jdbc, String id, String text, String at, boolean eligible) {
        jdbc.update("INSERT INTO material VALUES (?,?,?,?)", id, text, at, eligible);
    }
}
