package dev.nathan.sbaagentic.memory.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nathan.sbaagentic.memory.MemoryEmbeddingProperties;
import dev.nathan.sbaagentic.memory.MemoryHit;
import dev.nathan.sbaagentic.memory.MemoryRecallProperties;
import dev.nathan.sbaagentic.memory.MemoryRetrievalUnavailable;
import dev.nathan.sbaagentic.memory.internal.application.port.EventRelevanceReader;
import dev.nathan.sbaagentic.memory.internal.application.port.MemoryVectorStore;
import dev.nathan.sbaagentic.memory.internal.application.port.TextEmbedder;
import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import dev.nathan.sbaagentic.recording.internal.application.RedactionService;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

class LocalMemoryRetrievalTest {

    private final FakeEvents events = new FakeEvents();
    private final FakeEmbedder embedder = new FakeEmbedder();
    private final FakeVectors vectors = new FakeVectors();
    private final MemoryEmbeddingProperties embedding = new MemoryEmbeddingProperties();
    private final MemoryRecallProperties recall = new MemoryRecallProperties();
    private final LocalMemoryRetrieval retrieval = new LocalMemoryRetrieval(
            events, embedder, vectors, embedding, recall, new RedactionService(new IngestionProperties()));

    @Test
    void questionsDropQuestionWordsButKeepDomainTerms() {
        assertThat(LocalMemoryRetrieval.terms("What did we decide about the SQLite FTS5 cache, and why?"))
                .containsExactly("decide", "sqlite", "fts5", "cache");
        assertThat(LocalMemoryRetrieval.terms("what is it")).containsExactly("what", "is", "it");
        assertThat(LocalMemoryRetrieval.terms("  ")).isEmpty();
        assertThat(LocalMemoryRetrieval.terms("a b c d e f g h i j k l m n o p q r s t u v w x y z alpha"))
                .hasSize(1)
                .containsExactly("alpha");
    }

    @Test
    void snippetKeepsTheOriginalOffsetWhenLowercaseExpandsOneLetterIntoTwoCharacters() {
        String text = "İ".repeat(500) + " CACHE " + "x".repeat(900);

        assertThat(LocalMemoryRetrieval.snippet(text, List.of("cache"))).contains("CACHE");
    }

    @Test
    void snippetBoundariesNeverSplitASupplementaryCharacter() {
        String end = "x".repeat(479) + "🚲" + "x".repeat(400);
        String start = "x".repeat(99) + "🚲" + "x".repeat(119) + "cache" + "x".repeat(400);

        for (String text : List.of(end, start)) {
            String snippet = LocalMemoryRetrieval.snippet(text, List.of("cache"));
            assertThat(snippet.length()).isLessThanOrEqualTo(482);
            assertThat(java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(snippet))
                    .isTrue();
        }
    }

    @Test
    void lexicalHitsCiteTheEventAndCutASnippetAroundTheFirstTerm() {
        String text = "x".repeat(900) + " the quokka cache decision " + "y".repeat(900);
        events.ranked.add(match("event-1", 3.5, text, "Bash", "Fix the cache"));

        List<MemoryHit> hits = retrieval.lexical("Why the quokka cache?", 5);

        assertThat(events.lastTerms).containsExactly("quokka", "cache");
        MemoryHit hit = hits.getFirst();
        assertThat(hit.id()).isEqualTo("event-1");
        assertThat(hit.score()).isEqualTo(3.5);
        assertThat(hit.title()).isEqualTo("Decision Bash · Fix the cache");
        assertThat(hit.source()).isEqualTo("codex");
        assertThat(hit.sourcePath()).isEqualTo("/work/project");
        assertThat(hit.sessionId()).isEqualTo("session-event-1");
        assertThat(hit.clientSessionId()).isEqualTo("client-event-1");
        assertThat(hit.timestamp()).isEqualTo("2026-12-01T10:00:00Z");
        assertThat(hit.snippet()).startsWith("…").endsWith("…").contains("quokka cache decision");
        assertThat(hit.snippet().length()).isLessThanOrEqualTo(482);
    }

    @Test
    void masksHistoricalCredentialsBeforeEitherEdgeOfTheSnippetCutsThroughThem() {
        String body = "A7b".repeat(14);
        String credential = "ghp_" + body;
        String left = "x".repeat(200) + " " + credential + " " + "y".repeat(95) + " quokka " + "z".repeat(600);
        events.ranked.add(match("a", 1, left, null, ""));

        assertThat(retrieval.lexical("quokka", 1).getFirst().snippet())
                .contains("quokka", "[REDACTED]").doesNotContain("A7b");

        embedding.setEnabled(true);
        vectors.ranked = List.of(new MemoryVectorStore.ScoredKey("event:b", 0.9));
        events.byId.put("b", match("b", 0, "x".repeat(460) + " " + credential + " after", null, ""));
        assertThat(retrieval.semantic("question", 1).getFirst().snippet())
                .contains("[REDACTED]").doesNotContain("A7b");
    }

    @Test
    void queryFindsRedactedInProseInsteadOfTheInsertedMarker() {
        String text = "Authorization: Bearer " + "A7b".repeat(12) + "\n" + "x".repeat(1000) + " redacted by policy";
        events.ranked.add(match("a", 1, text, null, ""));
        assertThat(retrieval.lexical("redacted", 1).getFirst().snippet()).contains("redacted by policy");
    }

    @Test
    void semanticHitsFollowVectorOrderWithCosineScores() {
        embedding.setEnabled(true);
        vectors.ranked = List.of(
                new MemoryVectorStore.ScoredKey("event:b", 0.92), new MemoryVectorStore.ScoredKey("event:a", 0.71));
        events.byId.put("a", match("a", 0, "Alpha decision", null, ""));
        events.byId.put("b", match("b", 0, "Beta handoff", null, ""));

        List<MemoryHit> hits = retrieval.semantic("paraphrased question", 2);

        assertThat(embedder.lastQuery).isEqualTo("paraphrased question");
        assertThat(hits).extracting(MemoryHit::id).containsExactly("b", "a");
        assertThat(hits).extracting(MemoryHit::score).containsExactly(0.92, 0.71);
        assertThat(hits.getFirst().title()).isEqualTo("Decision");
        assertThat(hits.getFirst().snippet()).isEqualTo("Beta handoff");
    }

    @Test
    void supersededNearestNeighbourDoesNotUseTheOnlyCitationSlot() {
        embedding.setEnabled(true);
        vectors.ranked = List.of(
                new MemoryVectorStore.ScoredKey("event:old", 0.99),
                new MemoryVectorStore.ScoredKey("event:current", 0.92),
                new MemoryVectorStore.ScoredKey("event:another", 0.91));
        // The SQL reader omits the superseded id during hydration.
        events.byId.put("current", match("current", 0, "Current decision", null, ""));
        events.byId.put("another", match("another", 0, "Another decision", null, ""));

        assertThat(retrieval.semantic("paraphrased question", 1))
                .extracting(MemoryHit::id)
                .containsExactly("current");
        assertThat(vectors.requested).isBetween(2, 500);
        retrieval.semantic("many", Integer.MAX_VALUE);
        assertThat(vectors.requested).isBetween(1, 500);
    }

    @Test
    void semanticDropsNeighboursBelowTheRecallRelevanceFloor() {
        embedding.setEnabled(true);
        recall.setRelevanceFloor(0.61);
        vectors.ranked = List.of(
                new MemoryVectorStore.ScoredKey("event:close", 0.83),
                new MemoryVectorStore.ScoredKey("event:unrelated", 0.42));
        events.byId.put("close", match("close", 0, "Close decision", null, ""));
        events.byId.put("unrelated", match("unrelated", 0, "Unrelated handoff", null, ""));

        assertThat(retrieval.semantic("paraphrased question", 5))
                .extracting(MemoryHit::id)
                .containsExactly("close");

        vectors.ranked = List.of(new MemoryVectorStore.ScoredKey("event:unrelated", 0.42));
        assertThat(retrieval.semantic("off-topic question", 5)).isEmpty();

        recall.setRelevanceFloor(0.0);
        assertThat(retrieval.semantic("off-topic question", 5))
                .extracting(MemoryHit::id)
                .containsExactly("unrelated");
    }

    @Test
    void semanticRefusesWhenEmbeddingsAreOffOrTheProviderFails() {
        embedding.setEnabled(false);
        assertThatThrownBy(() -> retrieval.semantic("anything", 3))
                .isInstanceOf(MemoryRetrievalUnavailable.class)
                .hasMessage("memory embeddings disabled");
        assertThat(retrieval.embeddingStatus().enabled()).isFalse();

        embedding.setEnabled(true);
        embedder.failure = new TextEmbeddingUnavailable("Embedding provider returned HTTP 503");
        assertThatThrownBy(() -> retrieval.semantic("anything", 3))
                .isInstanceOf(MemoryRetrievalUnavailable.class)
                .hasMessage("Embedding provider returned HTTP 503");
    }

    @Test
    void statusNamesTheLocalComponents() {
        events.mode = "like";

        assertThat(retrieval.lexicalStatus().detail()).isEqualTo("SQLite LIKE scan; the full-text index is not ready");
        assertThat(retrieval.vectorStatus().detail()).isEqualTo("brute-force over structured intent");
        assertThat(retrieval.embeddingModel()).isEqualTo("fixture-embed");
        assertThat(retrieval.embeddingDimensions()).isEqualTo(3);
    }

    private static EventRelevanceReader.EventMatch match(
            String id, double score, String text, String toolName, String sessionTitle) {
        return new EventRelevanceReader.EventMatch(
                id,
                score,
                "session-" + id,
                "client-" + id,
                "codex",
                "Decision",
                "2026-12-01T10:00:00Z",
                text,
                toolName,
                sessionTitle,
                "/work/project");
    }

    private static final class FakeEvents implements EventRelevanceReader {
        private final List<EventMatch> ranked = new ArrayList<>();
        private final Map<String, EventMatch> byId = new java.util.HashMap<>();
        private List<String> lastTerms = List.of();
        private String mode = "fts5_bm25";

        @Override
        public String lexicalMode() {
            return mode;
        }

        @Override
        public List<EventMatch> rank(List<String> terms, int limit) {
            lastTerms = terms;

            return ranked.stream().limit(limit).toList();
        }

        @Override
        public List<EventMatch> events(List<String> eventIds, int limit) {
            return eventIds.stream()
                    .map(byId::get)
                    .filter(match -> match != null)
                    .limit(limit)
                    .toList();
        }
    }

    private static final class FakeEmbedder implements TextEmbedder {
        private String lastQuery;
        private RuntimeException failure;

        @Override
        public EmbeddingVector embedDocument(String text) {
            throw new UnsupportedOperationException();
        }

        @Override
        public EmbeddingVector embedQuery(String text) {
            if (failure != null) {
                throw failure;
            }
            lastQuery = text;

            return new EmbeddingVector("fixture-embed", new float[] {1f, 0f, 0f});
        }

        @Override
        public String documentContentHash(String text) {
            return text;
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public String model() {
            return "fixture-embed";
        }

        @Override
        public int dimensions() {
            return 3;
        }
    }

    private static final class FakeVectors implements MemoryVectorStore {
        private List<ScoredKey> ranked = List.of();
        private int requested;

        @Override
        public List<ScoredKey> knn(EmbeddingVector query, int k, Predicate<String> keyFilter) {
            requested = k;
            return ranked.stream()
                    .filter(key -> keyFilter.test(key.key()))
                    .limit(k)
                    .toList();
        }

        @Override
        public Map<String, EmbeddingVector> fetchVectors(Collection<String> keys, String model, int dimensions) {
            return Map.of();
        }
    }
}
