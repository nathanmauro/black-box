package dev.nathan.sbaagentic.ask;

/**
 * Ask's local components: lexical ranking over recorded events, the memory embedding client, the
 * vector store it searches, and the optional chat model that writes the answer.
 */
public record AskStatus(
        AskComponentStatus lexical,
        AskComponentStatus embeddings,
        AskComponentStatus vectors,
        AskComponentStatus chat,
        String embeddingModel,
        int embeddingDimensions,
        int defaultAskCitations,
        int defaultRetrieveResults,
        String retrievalMode) {}
