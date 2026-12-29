package dev.nathan.sbaagentic.ask.internal.application;

import dev.nathan.sbaagentic.ask.AskCitation;
import dev.nathan.sbaagentic.ask.AskComponentStatus;
import dev.nathan.sbaagentic.ask.AskOperations;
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
import dev.nathan.sbaagentic.memory.ReciprocalRankFusion;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class AskService implements AskOperations {

    public static final String NO_HIT_ANSWER = "Answer not found in memory.";

    private final MemoryRetrievalOperations memoryRetriever;
    private final AnswerSynthesizer answerSynthesizer;
    private final AskProperties properties;
    private final AskPromptRedactor redactor;

    public AskService(
            MemoryRetrievalOperations memoryRetriever,
            AnswerSynthesizer answerSynthesizer,
            AskProperties properties,
            AskPromptRedactor redactor) {
        this.memoryRetriever = memoryRetriever;
        this.answerSynthesizer = answerSynthesizer;
        this.properties = properties;
        this.redactor = redactor;
    }

    @Override
    public AskStatus status() {
        AskComponentStatus lexical = componentStatus(memoryRetriever.lexicalStatus());
        AskComponentStatus embeddings = properties.isEmbeddingEnabled()
                ? componentStatus(memoryRetriever.embeddingStatus())
                : AskComponentStatus.disabled("ask embeddings disabled");
        AskComponentStatus vectors = componentStatus(memoryRetriever.vectorStatus());
        AskComponentStatus chat = answerSynthesizer.status();

        return new AskStatus(
                lexical,
                embeddings,
                vectors,
                chat,
                memoryRetriever.embeddingModel(),
                memoryRetriever.embeddingDimensions(),
                properties.getDefaultAskCitations(),
                properties.getDefaultRetrieveResults(),
                retrievalMode(lexical, embeddings));
    }

    @Override
    public AskRetrieveResponse retrieve(String query, int limit) {
        Retrieval retrieval = retrieveHits(query, safeLimit(limit, properties.getDefaultRetrieveResults()));

        return new AskRetrieveResponse(
                query == null ? "" : query,
                retrieval.mode(),
                retrieval.degraded(),
                retrieval.statusMessage(),
                citations(retrieval.hits()));
    }

    @Override
    public AskResponse ask(AskRequest request) {
        String question = request == null || request.question() == null
                ? ""
                : request.question().trim();
        int limit = request == null
                ? properties.getDefaultAskCitations()
                : safeLimit(request.limit(), properties.getDefaultAskCitations());
        Retrieval retrieval = retrieveHits(question, limit);
        List<AskCitation> citations = citations(retrieval.hits());
        if (citations.isEmpty()) {
            return new AskResponse(question, NO_HIT_ANSWER, retrieval.mode(), retrieval.degraded(), citations);
        }
        try {
            String answer = answerSynthesizer.synthesize(question, citations);
            if (answer == null || answer.isBlank()) {
                throw new AskDependencyUnavailable("empty answer from local chat model");
            }

            return new AskResponse(question, answer.strip(), retrieval.mode(), retrieval.degraded(), citations);
        } catch (RuntimeException ex) {
            String answer = "Local answer synthesis is unavailable, but retrieval found " + citations.size()
                    + " memory source(s). Review the citations below.";

            return new AskResponse(question, answer, retrieval.mode(), true, citations);
        }
    }

    private Retrieval retrieveHits(String query, int limit) {
        if (query == null || query.isBlank()) {
            return new Retrieval("empty", false, "empty query", List.of());
        }

        List<MemoryHit> lexical = List.of();
        String lexicalFailure = null;
        try {
            lexical = memoryRetriever.lexical(query, limit);
        } catch (RuntimeException ex) {
            lexicalFailure = failure(ex, "lexical retrieval failed");
        }

        // Switched off on purpose is a choice, not a degradation.
        boolean vectorEnabled = properties.isEmbeddingEnabled() && memoryRetriever.semanticEnabled();
        if (!vectorEnabled) {
            return lexicalFailure == null
                    ? new Retrieval("lexical", false, "embeddings disabled", limited(lexical, limit))
                    : new Retrieval("unavailable", true, lexicalFailure, List.of());
        }

        // A lexical failure (often the SQLite read deadline) still leaves the vector leg to answer.
        List<MemoryHit> vector;
        try {
            vector = memoryRetriever.semantic(query, limit);
        } catch (RuntimeException ex) {
            String vectorFailure = failure(ex, "vector retrieval failed");

            return lexicalFailure == null
                    ? new Retrieval("lexical", true, vectorFailure, limited(lexical, limit))
                    : new Retrieval("unavailable", true, lexicalFailure + "; " + vectorFailure, List.of());
        }
        if (lexicalFailure != null) {
            return new Retrieval("vector", true, lexicalFailure, limited(vector, limit));
        }

        return new Retrieval(
                "hybrid", false, "hybrid lexical + vector", ReciprocalRankFusion.fuse(lexical, vector, limit));
    }

    private static List<MemoryHit> limited(List<MemoryHit> hits, int limit) {
        return hits.stream().limit(limit).toList();
    }

    /** Retrieval messages are already scrubbed; anything else (a SQL error) stays generic. */
    private static String failure(RuntimeException ex, String generic) {
        return ex instanceof MemoryRetrievalUnavailable && ex.getMessage() != null ? ex.getMessage() : generic;
    }

    private List<AskCitation> citations(List<MemoryHit> hits) {
        java.util.concurrent.atomic.AtomicInteger number = new java.util.concurrent.atomic.AtomicInteger(1);

        return hits.stream().map(hit -> citation(hit, number.getAndIncrement())).toList();
    }

    private AskCitation citation(MemoryHit hit, int number) {
        String snippet = hit.snippet();
        if (snippet == null || snippet.isBlank()) {
            snippet = clamp(redactor.redact(nullToEmpty(hit.text())), 500);
        }

        return new AskCitation(
                number,
                nullToEmpty(hit.id()),
                fallback(hit.title(), "(untitled memory)"),
                nullToEmpty(hit.source()),
                nullToEmpty(hit.sourcePath()),
                nullToEmpty(hit.sessionId()),
                nullToEmpty(hit.clientSessionId()),
                nullToEmpty(hit.timestamp()),
                snippet,
                hit.score());
    }

    private static int safeLimit(Integer limit, int defaultLimit) {
        int value = limit == null ? defaultLimit : limit;

        return safeLimit(value, defaultLimit);
    }

    private static int safeLimit(int limit, int defaultLimit) {
        int value = limit <= 0 ? defaultLimit : limit;

        return Math.max(1, Math.min(value, 50));
    }

    private static String retrievalMode(AskComponentStatus lexical, AskComponentStatus embeddings) {
        if (!lexical.available()) {
            return "unavailable";
        }

        return embeddings.available() ? "hybrid" : "lexical";
    }

    private static AskComponentStatus componentStatus(MemoryRetrievalStatus status) {
        return new AskComponentStatus(status.enabled(), status.available(), status.detail());
    }

    private static String fallback(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String clamp(String value, int max) {
        if (value == null) {
            return "";
        }

        return value.length() <= max ? value : value.substring(0, max - 1) + "…";
    }

    private record Retrieval(String mode, boolean degraded, String statusMessage, List<MemoryHit> hits) {}
}
