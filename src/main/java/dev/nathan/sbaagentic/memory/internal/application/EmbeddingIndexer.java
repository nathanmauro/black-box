package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.memory.internal.application.port.EmbeddingStore;
import dev.nathan.sbaagentic.memory.internal.application.port.EmbeddingStore.StoredEmbedding;
import dev.nathan.sbaagentic.memory.internal.application.port.TextEmbedder;
import dev.nathan.sbaagentic.memory.internal.domain.EmbeddableText;
import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.EventTypes;
import dev.nathan.sbaagentic.recording.SessionSummaryRecorded;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

@Service
public class EmbeddingIndexer {

    static final String TARGET_EVENT = "event";
    static final String TARGET_SESSION_SUMMARY = "session_summary";

    private static final Logger log = LoggerFactory.getLogger(EmbeddingIndexer.class);

    private final TextEmbedder embedder;
    private final EmbeddingStore store;
    private final BackgroundEmbeddingCircuit background = new BackgroundEmbeddingCircuit(System::nanoTime);

    public EmbeddingIndexer(TextEmbedder embedder, EmbeddingStore store) {
        this.embedder = embedder;
        this.store = store;
    }

    @EventListener
    @Order(30)
    public void indexSessionSummary(SessionSummaryRecorded recorded) {
        if (recorded == null || recorded.session() == null) {
            return;
        }
        indexSessionSummary(recorded.session().id(), recorded.session().summary());
    }

    IndexOutcome indexEvent(AgentEvent event) {
        if (event == null || !embeddableType(event.eventType())) {
            return IndexOutcome.SKIPPED;
        }
        String text = EmbeddableText.forEvent(event);

        return index(TARGET_EVENT, event.id(), text, true);
    }

    IndexOutcome indexSessionSummary(String sessionId, String summary) {
        return index(TARGET_SESSION_SUMMARY, sessionId, EmbeddableText.forSessionSummary(summary), true);
    }

    IndexOutcome index(String targetKind, String targetId, String text) {
        return index(targetKind, targetId, text, false);
    }

    private IndexOutcome index(String targetKind, String targetId, String text, boolean automatic) {
        try {
            Objects.requireNonNull(targetKind, "targetKind");
            Objects.requireNonNull(targetId, "targetId");
            if (text == null || text.isBlank()) {
                return IndexOutcome.SKIPPED;
            }
            String contentHash = documentContentHash(text);
            if (store.hasCurrentEmbedding(targetKind, targetId, contentHash, embedder.model(), embedder.dimensions())) {
                return IndexOutcome.SKIPPED;
            }
            var vector = automatic ? background.attempt(() -> embedIfAvailable(text)) : embedIfAvailable(text);
            if (vector.isEmpty()) {
                return automatic ? IndexOutcome.DEFERRED : IndexOutcome.SKIPPED;
            }
            EmbeddingVector received = vector.orElseThrow();
            float[] values = received.values();
            if (!embedder.model().equals(received.model()) || values.length != embedder.dimensions()) {
                throw new IllegalStateException("Embedding provider returned an unexpected model or dimension");
            }
            for (float value : values) {
                if (!Float.isFinite(value)) {
                    throw new IllegalStateException("Embedding provider returned a nonfinite vector");
                }
            }
            store.upsert(new StoredEmbedding(targetKind, targetId, received, contentHash, Instant.now()));

            if (automatic
                    && !store.hasCurrentEmbedding(
                            targetKind, targetId, contentHash, embedder.model(), embedder.dimensions())) {
                throw new IllegalStateException("Canonical embedding was not persisted");
            }

            return IndexOutcome.EMBEDDED;
        } catch (Exception ex) {
            log.warn(
                    "Memory embedding index failed for {} ({})",
                    targetKind,
                    ex.getClass().getSimpleName());

            return IndexOutcome.FAILED;
        }
    }

    private Optional<EmbeddingVector> embedIfAvailable(String text) {
        return embedder.available() ? Optional.of(embedder.embedDocument(text)) : Optional.empty();
    }

    String model() {
        return embedder.model();
    }

    int dimensions() {
        return embedder.dimensions();
    }

    String documentContentHash(String text) {
        return embedder.documentContentHash(text);
    }

    void shutdown() {}

    static boolean embeddableType(String eventType) {
        return switch (EventTypes.normalize(eventType)) {
            case "decision", "handoff", "observation", "idea", "evidence" -> true;
            default -> false;
        };
    }

    enum IndexOutcome {
        EMBEDDED,
        SKIPPED,
        DEFERRED,
        FAILED
    }
}
