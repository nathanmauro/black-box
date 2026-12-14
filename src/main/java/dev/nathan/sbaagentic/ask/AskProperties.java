package dev.nathan.sbaagentic.ask;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sba.ask")
public class AskProperties {

    /** Ask's own switch for the vector leg; the embedding client itself is {@code sba.memory.embedding}. */
    private boolean embeddingEnabled = true;

    private int defaultAskCitations = 6;
    private int defaultRetrieveResults = 10;
    private int answerMaxTokens = 640;

    public boolean isEmbeddingEnabled() {
        return embeddingEnabled;
    }

    public void setEmbeddingEnabled(boolean embeddingEnabled) {
        this.embeddingEnabled = embeddingEnabled;
    }

    public int getDefaultAskCitations() {
        return defaultAskCitations;
    }

    public void setDefaultAskCitations(int defaultAskCitations) {
        this.defaultAskCitations = defaultAskCitations;
    }

    public int getDefaultRetrieveResults() {
        return defaultRetrieveResults;
    }

    public void setDefaultRetrieveResults(int defaultRetrieveResults) {
        this.defaultRetrieveResults = defaultRetrieveResults;
    }

    public int getAnswerMaxTokens() {
        return answerMaxTokens;
    }

    public void setAnswerMaxTokens(int answerMaxTokens) {
        this.answerMaxTokens = answerMaxTokens;
    }
}
