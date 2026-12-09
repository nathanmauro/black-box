package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.memory.MemoryEmbeddingProperties;
import dev.nathan.sbaagentic.recording.EventRecorded;
import org.springframework.boot.autoconfigure.condition.ConditionalOnNotWebApplication;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** Short-lived CLI ingestion can finish its own event without taking ownership of server progress. */
@Component
@ConditionalOnNotWebApplication
public class CommandEventEmbedding {
    private final EmbeddingIndexer indexer;
    private final MemoryEmbeddingProperties properties;

    public CommandEventEmbedding(EmbeddingIndexer indexer, MemoryEmbeddingProperties properties) {
        this.indexer = indexer;
        this.properties = properties;
    }

    @EventListener
    @Order(30)
    public void eventCommitted(EventRecorded recorded) {
        if (properties.isEnabled() && recorded != null) {
            indexer.indexEvent(recorded.event());
        }
    }
}
