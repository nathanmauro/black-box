package dev.nathan.sbaagentic.memory.internal.application;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.memory.MemoryRecallOperations;
import dev.nathan.sbaagentic.memory.RecallResult;
import dev.nathan.sbaagentic.memory.RecalledItem;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.EventRecorder;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
@DisplayName("Recall a decision by its words when no model is running")
class ContextServiceWordRecallTest {

    private static final String REPO = "/tmp/word-recall";

    private static final String TOKENS =
            "Use JWT access tokens with refresh-token rotation. Avoids a shared session store.";

    @Autowired
    EventRecorder recorder;

    @Autowired
    MemoryRecallOperations recallOperations;

    @Autowired
    JdbcTemplate jdbcTemplate;

    private final Map<String, String> labels = new HashMap<>();

    private int minutesAgo;

    @BeforeEach
    void seed() {
        jdbcTemplate.update("DELETE FROM agent_events");
        jdbcTemplate.update("DELETE FROM agent_sessions");
        minutesAgo = 60;
        decision("tokens", REPO, TOKENS);
        decision("paging", REPO, "Switch the event feed to cursor pagination because offset paging skipped rows.");
        decision("exit", REPO, "Treat exit code 1 from the linter as a warning in the release job.");
        decision("service", REPO, "Keep ranking inside ContextService and leave src/search/index.ts alone.");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "why did we choose token rotation",
                "What did we decide about sessions?",
                "rotation token",
                "how are refresh tokens rotated"
            })
    void aQuestionFindsTheDecisionThatSharesItsWords(String question) {
        RecallResult result = recall(question);

        assertThat(ids(result)).containsExactly("tokens");
        assertThat(result.mode()).isEqualTo("lexical");
        assertThat(result.items().getFirst().score()).isNull();
        assertThat(result.items().getFirst().match()).isEqualTo("words");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "how to tune a mandolin",
                "why did we choose MongoDB",
                "why did we choose MongoDB for the session store",
                "which refund policy covers annual plans",
                "what did we decide",
                "why did we do this",
                "exit code 137"
            })
    void aQuestionAboutSomethingNeverRecordedReturnsNothing(String question) {
        assertThat(ids(recall(question))).isEmpty();
    }

    @Test
    void theExactPhraseRanksAheadOfNewerAndDenserWordMatches() {
        decision("phrase", REPO, "In passing: the token rotation job is slow.");
        decision("dense", REPO, "Rotation of every token: token, rotation, token, rotation.");

        RecallResult result = recall("token rotation");

        assertThat(ids(result)).startsWith("phrase").contains("dense", "tokens");
        // "refresh-token rotation" holds the phrase too, so only the dense note matched by its words.
        assertThat(result.items().stream().filter(item -> "words".equals(item.match())))
                .extracting(item -> labels.get(item.eventId()))
                .containsExactly("dense");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "refresh-tokens",
                "src/search/indexes.ts",
                "/tmp/word-recall/token rotation",
                "ContextServices",
                "token_rotation",
                "3f2b1c4d-0000-4000-8000-123456789abc"
            })
    void anIdPathOrSymbolIsNeverSplitIntoWords(String query) {
        assertThat(ids(recall(query))).isEmpty();
    }

    @Test
    void anIdentifierStillMatchesLiterally() {
        assertThat(ids(recall("ContextService"))).containsExactly("service");
        assertThat(ids(recall("src/search/index.ts"))).containsExactly("service");
        assertThat(ids(recall("tokens"))).containsExactly("tokens");
    }

    @Test
    void wordMatchesStayInsideTheProjectTheWindowAndTheRequestedKinds() {
        decision("elsewhere", "/tmp/other-repo", TOKENS);
        event("old", REPO, "Decision", TOKENS, Instant.now().minus(30, ChronoUnit.DAYS));
        event("note", REPO, "Observation", TOKENS, Instant.now());

        assertThat(ids(recall("why did we choose token rotation"))).containsExactly("tokens");
    }

    @Test
    void aTopicInTheLegacyScopeIsMatchedByWordsAndAPathIsNot() {
        RecallResult topic = recallOperations.recall("why did we choose token rotation", 168, List.of("decision"));
        RecallResult path = recallOperations.recall("/tmp/word/token rotation", 168, List.of("decision"));

        assertThat(ids(topic)).containsExactly("tokens");
        assertThat(topic.items().getFirst().match()).isEqualTo("words");
        assertThat(ids(path)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ÉTÉ", "ЗИМА", "Über", "東京"})
    void nonAsciiPhraseMatchesInOriginalAndLowerCase(String term) {
        decision("unicode", REPO, "Fixture " + term);
        for (String query : List.of(term, term.toLowerCase(Locale.ROOT))) {
            RecallResult result = recall(query);
            assertThat(ids(result)).containsExactly("unicode");
            assertThat(result.items().getFirst().match()).isNull();
            assertThat(ids(recallOperations.recall(query, 168, List.of("decision"))))
                    .containsExactly("unicode");
        }
    }

    @Test
    void longHistoryStillFindsAnOlderDecisionWithoutKeepingEveryBodyInMemory() {
        // For a heap regression run, use -DwordRecallRows=8000 -DargLine=-Xmx128m.
        // Generate the newer, unrelated bodies inside SQLite so the fixture needs no Java list.
        int rows = Integer.getInteger("wordRecallRows", 100);
        jdbcTemplate.update("""
                WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i < ?)
                INSERT INTO agent_events
                    (id, session_id, source, client_session_id, event_type, text, metadata_json, observed_at, project_key)
                SELECT 'history-' || i, s.id, s.source, s.client_session_id, 'Observation',
                       printf('%019000d', i), '{}', ?, s.cwd
                FROM n CROSS JOIN agent_sessions s WHERE s.client_session_id = 'word-recall-tokens'
                """, rows, Instant.now().toString());
        assertThat(jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM agent_events WHERE id LIKE 'history-%' AND length(text)=19000",
                        Integer.class))
                .isEqualTo(rows);

        assertThat(ids(recall("why did we choose token rotation"))).containsExactly("tokens");
    }

    private RecallResult recall(String query) {
        return recallOperations.recall(null, REPO, query, 168, List.of("decision"), 10, false);
    }

    private List<String> ids(RecallResult result) {
        return result.items().stream()
                .map(RecalledItem::eventId)
                .map(labels::get)
                .toList();
    }

    private void decision(String id, String repo, String text) {
        event(id, repo, "Decision", text, Instant.now().minus(minutesAgo--, ChronoUnit.MINUTES));
    }

    private void event(String id, String repo, String type, String text, Instant at) {
        var metadata = Map.<String, Object>of("kind", type.toLowerCase(Locale.ROOT), "repo", repo, "decision", text);
        var response = recorder.ingest(new EventIngestRequest(
                "codex", "word-recall-" + id, null, type, "assistant", text, repo, null, null, null, metadata, at));
        labels.put(response.eventId(), id);
    }
}
