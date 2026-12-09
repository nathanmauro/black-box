package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.memory.internal.application.port.MemoryVectorStore;
import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.function.Predicate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

@Repository
public class BruteForceVectorStore implements MemoryVectorStore {

    private static final Comparator<ScoredKey> BEST_FIRST =
            Comparator.comparingDouble(ScoredKey::score).reversed().thenComparing(ScoredKey::key);

    private static final Comparator<ScoredKey> WORST_FIRST =
            Comparator.comparingDouble(ScoredKey::score).thenComparing(ScoredKey::key, Comparator.reverseOrder());

    private final JdbcTemplate jdbcTemplate;

    public BruteForceVectorStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public List<ScoredKey> knn(EmbeddingVector query, int k, Predicate<String> keyFilter) {

        return rank(query, k, keyFilter, false);
    }

    @Override
    public List<ScoredKey> knnEvents(EmbeddingVector query, int k, Predicate<String> keyFilter) {

        return rank(query, k, keyFilter, true);
    }

    private List<ScoredKey> rank(EmbeddingVector query, int k, Predicate<String> keyFilter, boolean eventsOnly) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(keyFilter, "keyFilter");
        if (k <= 0) {

            return List.of();
        }
        PriorityQueue<ScoredKey> top = new PriorityQueue<>(Math.max(1, k), WORST_FIRST);
        String sql = """
                SELECT target_kind, target_id, vector
                  FROM memory_embeddings
                 WHERE model = ? AND dimensions = ?
                """ + (eventsOnly ? " AND target_kind = 'event'" : "");
        RowCallbackHandler score = row -> {
            String key = MemoryVectorKeys.key(row.getString("target_kind"), row.getString("target_id"));
            if (!keyFilter.test(key)) {

                return;
            }
            EmbeddingVector vector = EmbeddingVector.fromBlob(query.model(), row.getBytes("vector"));
            ScoredKey candidate = new ScoredKey(key, query.cosineSimilarity(vector));
            if (top.size() < k) {
                top.add(candidate);
            } else if (BEST_FIRST.compare(candidate, top.peek()) < 0) {
                top.poll();
                top.add(candidate);
            }
        };
        jdbcTemplate.query(sql, score, query.model(), query.values().length);

        return top.stream().sorted(BEST_FIRST).toList();
    }

    @Override
    public Map<String, EmbeddingVector> fetchVectors(Collection<String> keys, String model, int dimensions) {
        Objects.requireNonNull(keys, "keys");
        Objects.requireNonNull(model, "model");
        List<String> distinctKeys =
                keys.stream().filter(Objects::nonNull).distinct().toList();
        if (distinctKeys.isEmpty()) {

            return Map.of();
        }

        String placeholders = String.join(", ", java.util.Collections.nCopies(distinctKeys.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(model);
        args.add(dimensions);
        args.addAll(distinctKeys);
        List<Map.Entry<String, EmbeddingVector>> rows = jdbcTemplate.query(
                """
                SELECT target_kind, target_id, model, vector
                  FROM memory_embeddings
                 WHERE model = ?
                   AND dimensions = ?
                   AND (target_kind || ':' || target_id) IN (%s)
                 ORDER BY target_kind, target_id
                """.formatted(placeholders),
                (rs, rowNum) -> Map.entry(
                        MemoryVectorKeys.key(rs.getString("target_kind"), rs.getString("target_id")),
                        EmbeddingVector.fromBlob(rs.getString("model"), rs.getBytes("vector"))),
                args.toArray());
        Map<String, EmbeddingVector> vectors = new LinkedHashMap<>();
        rows.forEach(row -> vectors.put(row.getKey(), row.getValue()));

        return vectors;
    }
}
