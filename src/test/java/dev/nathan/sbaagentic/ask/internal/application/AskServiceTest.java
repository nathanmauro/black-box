package dev.nathan.sbaagentic.ask.internal.application;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.ask.AskCitation;
import dev.nathan.sbaagentic.ask.AskPromptRedactor;
import dev.nathan.sbaagentic.ask.AskProperties;
import dev.nathan.sbaagentic.ask.AskRequest;
import dev.nathan.sbaagentic.ask.AskResponse;
import dev.nathan.sbaagentic.ask.AskRetrieveResponse;
import dev.nathan.sbaagentic.ask.AskStatus;
import dev.nathan.sbaagentic.ask.internal.application.port.AnswerSynthesizer;
import dev.nathan.sbaagentic.memory.MemoryHit;
import dev.nathan.sbaagentic.memory.MemoryRetrievalOperations;
import dev.nathan.sbaagentic.memory.MemoryRetrievalStatus;
import dev.nathan.sbaagentic.memory.MemoryRetrievalUnavailable;
import dev.nathan.sbaagentic.recording.IngestionProperties;
import dev.nathan.sbaagentic.recording.internal.application.RedactionService;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AskServiceTest {

    private final AskPromptRedactor redact = new RedactionService(new IngestionProperties())::redactForSummary;

    @Test
    void fallbackMasksTheWholeValueBeforeClampingIt() {
        var memory = new FakeMemoryRetriever();
        String text = "x".repeat(480) + " ghp_" + "A7b".repeat(14);
        memory.lexicalHits.add(new MemoryHit("a", 1, "", "", "", "", "", "", text, ""));
        var service = new AskService(memory, AnswerSynthesizer.unavailable("disabled"), properties(), redact);

        assertThat(service.retrieve("question", 1).results().getFirst().snippet())
                .contains("[REDACTED]").doesNotContain("A7b");
    }

    @Test
    void returnsDeterministicNoHitAnswerInsteadOfGuessing() {
        FakeMemoryRetriever memory = new FakeMemoryRetriever();
        AskService service = new AskService(memory, AnswerSynthesizer.unavailable("disabled"), properties(), redact);

        AskResponse response = service.ask(new AskRequest("Where is the deployment decision?", 6));

        assertThat(response.answer()).contains("not found in memory");
        assertThat(response.citations()).isEmpty();
        assertThat(response.degraded()).isFalse();
    }

    @Test
    void fallsBackToLexicalOnlyWhenEmbeddingIsUnavailable() {
        FakeMemoryRetriever memory = new FakeMemoryRetriever();
        memory.lexicalHits.add(hit("lexical", "Lexical Memory"));
        memory.semanticFailure = new MemoryRetrievalUnavailable("Embedding provider request failed");

        AskService service = new AskService(memory, AnswerSynthesizer.unavailable("disabled"), properties(), redact);

        AskRetrieveResponse response = service.retrieve("agent memory", 10);

        assertThat(response.retrievalMode()).isEqualTo("lexical");
        assertThat(response.degraded()).isTrue();
        assertThat(response.statusMessage()).isEqualTo("Embedding provider request failed");
        assertThat(response.results()).extracting(AskCitation::number).containsExactly(1);
        assertThat(response.results()).extracting(AskCitation::title).containsExactly("Lexical Memory");
    }

    @Test
    void disabledEmbeddingsAreLexicalWithoutDegradingOrCallingTheVectorLeg() {
        FakeMemoryRetriever memory = new FakeMemoryRetriever();
        memory.lexicalHits.add(hit("lexical", "Lexical Memory"));
        memory.vectorHits.add(hit("vector", "Vector Memory"));
        AskProperties properties = properties();
        properties.setEmbeddingEnabled(false);

        AskService service = new AskService(memory, AnswerSynthesizer.unavailable("disabled"), properties, redact);

        AskRetrieveResponse response = service.retrieve("agent memory", 10);
        AskStatus status = service.status();

        assertThat(response.retrievalMode()).isEqualTo("lexical");
        assertThat(response.degraded()).isFalse();
        assertThat(response.results()).extracting(AskCitation::id).containsExactly("lexical");
        assertThat(memory.vectorCalled).isFalse();
        assertThat(status.embeddings().enabled()).isFalse();
        assertThat(status.retrievalMode()).isEqualTo("lexical");
    }

    @Test
    void fusesLexicalAndVectorRankingsWhenBothLegsAnswer() {
        FakeMemoryRetriever memory = new FakeMemoryRetriever();
        memory.lexicalHits.add(hit("shared", "Shared"));
        memory.lexicalHits.add(hit("lexical-only", "Lexical Only"));
        memory.vectorHits.add(hit("vector-only", "Vector Only"));
        memory.vectorHits.add(hit("shared", "Shared"));

        AskService service = new AskService(memory, AnswerSynthesizer.unavailable("disabled"), properties(), redact);

        AskRetrieveResponse response = service.retrieve("agent memory", 3);
        AskStatus status = service.status();

        assertThat(response.retrievalMode()).isEqualTo("hybrid");
        assertThat(response.degraded()).isFalse();
        assertThat(response.results())
                .extracting(AskCitation::id)
                .containsExactly("shared", "vector-only", "lexical-only");
        assertThat(response.results()).extracting(AskCitation::number).containsExactly(1, 2, 3);
        assertThat(status.lexical().available()).isTrue();
        assertThat(status.vectors().detail()).isEqualTo("brute-force over structured intent");
        assertThat(status.embeddingModel()).isEqualTo("fixture-embed");
        assertThat(status.retrievalMode()).isEqualTo("hybrid");
    }

    @Test
    void lexicalDeadlineStillAnswersFromTheVectorLeg() {
        FakeMemoryRetriever memory = new FakeMemoryRetriever();
        memory.lexicalFailure = new MemoryRetrievalUnavailable("lexical retrieval exceeded the SQLite read deadline");
        memory.vectorHits.add(hit("vector", "Vector Memory"));
        AnswerSynthesizer synthesizer = (question, citations) -> "From the vector leg [1]";

        AskService service = new AskService(memory, synthesizer, properties(), redact);

        AskRetrieveResponse retrieved = service.retrieve("agent memory", 10);
        AskResponse answered = service.ask(new AskRequest("agent memory", 6));

        assertThat(retrieved.retrievalMode()).isEqualTo("vector");
        assertThat(retrieved.degraded()).isTrue();
        assertThat(retrieved.statusMessage()).isEqualTo("lexical retrieval exceeded the SQLite read deadline");
        assertThat(retrieved.results()).extracting(AskCitation::id).containsExactly("vector");
        assertThat(answered.answer()).isEqualTo("From the vector leg [1]");
        assertThat(answered.degraded()).isTrue();
        assertThat(answered.citations()).extracting(AskCitation::id).containsExactly("vector");
    }

    @Test
    void lexicalFailureWithoutTheVectorLegIsUnavailableWithAGenericMessage() {
        FakeMemoryRetriever memory = new FakeMemoryRetriever();
        memory.lexicalFailure = new IllegalStateException("SQLITE_ERROR near private/path");
        memory.vectorHits.add(hit("vector", "Vector Memory"));
        AskProperties properties = properties();
        properties.setEmbeddingEnabled(false);

        AskService service = new AskService(memory, AnswerSynthesizer.unavailable("disabled"), properties, redact);

        AskRetrieveResponse response = service.retrieve("agent memory", 10);
        AskResponse answered = service.ask(new AskRequest("agent memory", 6));

        assertThat(response.retrievalMode()).isEqualTo("unavailable");
        assertThat(response.degraded()).isTrue();
        assertThat(response.statusMessage()).isEqualTo("lexical retrieval failed");
        assertThat(response.results()).isEmpty();
        assertThat(memory.vectorCalled).isFalse();
        assertThat(answered.answer()).isEqualTo(AskService.NO_HIT_ANSWER);
        assertThat(answered.degraded()).isTrue();
    }

    @Test
    void bothLegsFailingIsUnavailableAndNamesBothFailures() {
        FakeMemoryRetriever memory = new FakeMemoryRetriever();
        memory.lexicalFailure = new IllegalStateException("SQLITE_ERROR near private/path");
        memory.semanticFailure = new MemoryRetrievalUnavailable("Embedding provider request failed");

        AskService service = new AskService(memory, AnswerSynthesizer.unavailable("disabled"), properties(), redact);

        AskRetrieveResponse response = service.retrieve("agent memory", 10);

        assertThat(response.retrievalMode()).isEqualTo("unavailable");
        assertThat(response.degraded()).isTrue();
        assertThat(response.statusMessage()).isEqualTo("lexical retrieval failed; Embedding provider request failed");
        assertThat(response.results()).isEmpty();
    }

    @Test
    void askReturnsCitationsWhenChatSynthesisIsUnavailable() {
        FakeMemoryRetriever memory = new FakeMemoryRetriever();
        memory.lexicalHits.add(hit("first", "First Memory"));
        AnswerSynthesizer offlineChat = AnswerSynthesizer.unavailable("lm studio offline");

        AskService service = new AskService(memory, offlineChat, properties(), redact);

        AskResponse response = service.ask(new AskRequest("What happened?", 6));

        assertThat(response.answer()).contains("Local answer synthesis is unavailable");
        assertThat(response.degraded()).isTrue();
        assertThat(response.citations()).hasSize(1);
        assertThat(response.citations().getFirst().number()).isEqualTo(1);
        assertThat(response.citations().getFirst().sourcePath()).isEqualTo("/memory/first.md");
    }

    @Test
    void preservesCitationNumbersAndMetadataFromRankedHits() {
        FakeMemoryRetriever memory = new FakeMemoryRetriever();
        memory.lexicalHits.add(hit("one", "One"));
        memory.lexicalHits.add(hit("two", "Two"));
        AnswerSynthesizer synthesizer = (question, citations) -> "Answer [1] [2]";

        AskService service = new AskService(memory, synthesizer, properties(), redact);

        AskResponse response = service.ask(new AskRequest("What should I remember?", 6));

        assertThat(response.answer()).isEqualTo("Answer [1] [2]");
        assertThat(response.citations()).extracting(AskCitation::number).containsExactly(1, 2);
        assertThat(response.citations()).extracting(AskCitation::title).containsExactly("One", "Two");
        assertThat(response.citations())
                .extracting(AskCitation::sessionId)
                .containsExactly("session-one", "session-two");
        assertThat(response.citations()).extracting(AskCitation::snippet).containsExactly("Snippet one", "Snippet two");
    }

    private static AskProperties properties() {
        AskProperties properties = new AskProperties();
        properties.setDefaultAskCitations(6);
        properties.setDefaultRetrieveResults(10);

        return properties;
    }

    private static MemoryHit hit(String id, String title) {
        return new MemoryHit(
                id,
                1.0,
                title,
                "codex",
                "/memory/" + id + ".md",
                "session-" + id,
                "client-" + id,
                "2026-06-01T12:00:00Z",
                "Text " + id,
                "Snippet " + id);
    }

    private static final class FakeMemoryRetriever implements MemoryRetrievalOperations {
        private final List<MemoryHit> lexicalHits = new ArrayList<>();
        private final List<MemoryHit> vectorHits = new ArrayList<>();
        private RuntimeException lexicalFailure;
        private RuntimeException semanticFailure;
        private boolean vectorCalled;

        @Override
        public MemoryRetrievalStatus lexicalStatus() {
            return MemoryRetrievalStatus.available("SQLite FTS5 bm25 over recorded events");
        }

        @Override
        public MemoryRetrievalStatus embeddingStatus() {
            return MemoryRetrievalStatus.available("fixture-embed");
        }

        @Override
        public MemoryRetrievalStatus vectorStatus() {
            return MemoryRetrievalStatus.available("brute-force over structured intent");
        }

        @Override
        public boolean semanticEnabled() {
            return true;
        }

        @Override
        public String embeddingModel() {
            return "fixture-embed";
        }

        @Override
        public int embeddingDimensions() {
            return 3;
        }

        @Override
        public List<MemoryHit> lexical(String query, int limit) {
            if (lexicalFailure != null) {
                throw lexicalFailure;
            }

            return lexicalHits.stream().limit(limit).toList();
        }

        @Override
        public List<MemoryHit> semantic(String query, int limit) {
            vectorCalled = true;
            if (semanticFailure != null) {
                throw semanticFailure;
            }

            return vectorHits.stream().limit(limit).toList();
        }
    }
}
