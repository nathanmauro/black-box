package dev.nathan.sbaagentic.memory;

import java.util.List;

/**
 * Local retrieval over Black Box itself: lexical ranking over every recorded event, and vector
 * kNN over the structured-intent embeddings that recall already maintains.
 */
public interface MemoryRetrievalOperations {

    /** Which lexical path answers right now (FTS5 bm25, or the LIKE scan search also falls back to). */
    MemoryRetrievalStatus lexicalStatus();

    /** Whether the memory embedding client is configured on and reachable; probes the provider. */
    MemoryRetrievalStatus embeddingStatus();

    /** The local vector store that ranks embedded structured intent. */
    MemoryRetrievalStatus vectorStatus();

    /** Configuration only, never a network probe: true when the memory embedding client is on. */
    boolean semanticEnabled();

    String embeddingModel();

    int embeddingDimensions();

    /** Events ranked by lexical relevance to a natural-language query, best first. */
    List<MemoryHit> lexical(String query, int limit);

    /**
     * Structured intent ranked by cosine similarity to the embedded query, best first.
     *
     * @throws MemoryRetrievalUnavailable when embeddings are disabled or the provider fails
     */
    List<MemoryHit> semantic(String query, int limit);
}
