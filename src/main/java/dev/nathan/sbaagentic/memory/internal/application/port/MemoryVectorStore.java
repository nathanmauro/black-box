package dev.nathan.sbaagentic.memory.internal.application.port;

import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

public interface MemoryVectorStore {

    List<ScoredKey> knn(EmbeddingVector query, int k, Predicate<String> keyFilter);

    /** Recall ranks structured events. Other target kinds remain available through the generic search. */
    default List<ScoredKey> knnEvents(EmbeddingVector query, int k, Predicate<String> keyFilter) {
        return knn(query, k, key -> key.startsWith("event:") && keyFilter.test(key));
    }

    Map<String, EmbeddingVector> fetchVectors(Collection<String> keys, String model, int dimensions);

    /** {@code sqlite-vec} when the native index answers kNN, otherwise {@code brute-force}. */
    default String backend() {
        return "brute-force";
    }

    record ScoredKey(String key, double score) {}
}
