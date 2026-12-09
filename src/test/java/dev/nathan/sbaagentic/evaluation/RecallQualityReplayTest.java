package dev.nathan.sbaagentic.evaluation;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class RecallQualityReplayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant AT = Instant.parse("2024-02-10T10:00:00Z");
    private static final String QUERY = "synthetic topic";

    @Test
    void replaysFrozenPairsAgainstIndependentTimeScopedRankingAndExactSources(@TempDir Path temp) throws Exception {
        Path database = temp.resolve("source.sqlite");
        Path gold = temp.resolve("gold.json");
        Path ranked = temp.resolve("ranked.json");
        var items = JSON.createArrayNode();
        var raw = JSON.createArrayNode();
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database)) {
            var dataSource = new SingleConnectionDataSource(connection, true);
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
            var jdbc = new JdbcTemplate(dataSource);
            for (String session : List.of("past", "current", "other")) {
                String project = session.equals("other") ? "/fixture/other" : "/fixture/project";
                jdbc.update(
                        "INSERT INTO agent_sessions (id,source,client_session_id,title,cwd,started_at,last_seen_at)"
                                + " VALUES (?,?,?,?,?,?,?)",
                        session,
                        "fixture",
                        session,
                        session,
                        project,
                        AT.toString(),
                        AT.toString());
            }
            event(jdbc, raw, items, "late", "past", 1, QUERY, "junk");
            event(jdbc, raw, items, "same", "current", -1, QUERY, "junk");
            event(jdbc, raw, items, "wrong-project", "other", -2, QUERY, "junk");
            event(jdbc, raw, items, "old", "past", -100, QUERY, "neutral");
            event(jdbc, raw, items, "unrelated", "past", -2, "different material", "junk");
            event(jdbc, raw, items, "found", "past", -2, QUERY + " 🚀".repeat(4000), "useful");
            event(jdbc, raw, items, "unjudged", "past", -3, QUERY, null);
            event(jdbc, raw, items, "replaced", "past", -4, QUERY, "neutral");
            jdbc.update(
                    "INSERT INTO decision_replacements VALUES (?,?,?)",
                    "replaced",
                    "found",
                    AT.minus(2, ChronoUnit.DAYS).toString());
            jdbc.update(
                    "INSERT INTO decision_replacements VALUES (?,?,?)",
                    "unjudged",
                    "late",
                    AT.plus(1, ChronoUnit.DAYS).toString());
        }
        JSON.writeValue(
                gold.toFile(),
                List.of(Map.of(
                        "prompt", QUERY, "project", "/fixture/project", "promptAt", AT.toString(), "items", items)));
        JSON.writeValue(
                ranked.toFile(),
                List.of(Map.of(
                        "prompt",
                        QUERY,
                        "project",
                        "/fixture/project",
                        "promptTimestampMs",
                        AT.toEpochMilli(),
                        "promptSessionId",
                        "current",
                        "mode",
                        "hybrid",
                        "raw",
                        raw)));
        byte[] original = Files.readAllBytes(database);

        var report = RecallQualityReplay.run(gold, ranked, database);

        assertArrayEquals(original, Files.readAllBytes(database));
        assertEquals(7, report.judgedPairs);
        assertEquals(1, report.sameSessionFlag);
        assertEquals(1, report.postdatesFlag);
        assertEquals(2, report.outsideScopeOrWindow);
        assertEquals(1, report.supersededAtPrompt);
        assertEquals(2, report.eligibleJudged);
        assertEquals(1, report.promptsWithEligibleUseful);
        assertEquals(1, report.frozenHybrid.junk);
        assertEquals(1, report.frozenHybrid.useful);
        assertEquals(2, report.explicitLexical.returned);
        assertEquals(1, report.explicitLexical.useful);
        assertEquals(1, report.explicitLexical.unjudged);
        assertEquals(0, report.explicitLexical.junk);
        assertEquals(2, report.explicitLexical.exactIdAndText);
        assertTrue(report.explicitSearch.returned >= 1);
        assertEquals(report.explicitSearch.returned, report.explicitSearch.exactIdAndText);
        assertEquals(1, report.explicitLexical.clippedExactPrefix);
        assertEquals(3, report.projectRecencyControl.returned);
        assertEquals(3, report.projectRecencyControl.exactIdAndText);
        assertEquals(2, report.fullPromptFtsReference.returned);
        assertEquals(1, report.fullPromptFtsReference.useful);
        assertEquals(1, report.fullPromptFtsReference.unjudged);
        assertEquals(2, report.fullPromptFtsReference.exactIdAndText);
        assertEquals(0, report.fullPromptFtsReference.index.calls);
        assertTrue(report.explicitLexical.index.maxBytes <= 2400);
        assertTrue(report.explicitLexical.fetch.maxBytes <= 6000);
        assertTrue(report.explicitLexical.index.maxTokens > 0);
    }

    private static void event(
            JdbcTemplate jdbc,
            ArrayNode raw,
            ArrayNode items,
            String id,
            String session,
            int day,
            String text,
            String label) {
        String observed = AT.plus(day, ChronoUnit.DAYS).toString();
        jdbc.update(
                "INSERT INTO agent_events"
                        + " (id,session_id,client_session_id,source,event_type,observed_at,text,metadata_json) VALUES"
                        + " (?,?,?,'fixture','Decision',?,?,?)",
                id,
                session,
                session,
                observed,
                text,
                "{}");
        if (label == null)

            return;

        raw.addObject().put("eventId", id).put("clientSessionId", session).put("observedAt", observed);
        items.addObject()
                .put("eventId", id)
                .put("label", label)
                .put("postdatesPrompt", day > 0)
                .put("sameSessionAsPrompt", session.equals("current"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SBA_EVAL_GOLD", matches = ".+")
    void replayPrivate() throws Exception {
        try {
            var report = RecallQualityReplay.run(env("GOLD"), env("RANKED"), env("SOURCE"));
            Files.writeString(
                    env("OUTPUT"),
                    JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report),
                    StandardOpenOption.CREATE_NEW);
        } catch (Exception | AssertionError failure) {
            // Provider-free diagnostics must never include source arguments, parsed data, or SQL binds.
            StringBuilder diagnostic = new StringBuilder();
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                diagnostic.append(cause.getClass().getSimpleName()).append(' ');
                for (StackTraceElement frame : cause.getStackTrace()) {
                    if (frame.getClassName().startsWith("dev.nathan.sbaagentic.")) {
                        diagnostic
                                .append(frame.getClassName()
                                        .substring(frame.getClassName().lastIndexOf('.') + 1))
                                .append('.')
                                .append(frame.getMethodName())
                                .append('#')
                                .append(frame.getLineNumber())
                                .append(' ');
                    }
                }
            }
            throw new AssertionError(diagnostic.toString());
        }
    }

    private static Path env(String key) {

        return Path.of(System.getenv("SBA_EVAL_" + key));
    }
}
