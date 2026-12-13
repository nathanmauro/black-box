package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class InMemoryVectorIndexTest {

    @TempDir
    Path directory;

    private JdbcTemplate jdbc;
    private InMemoryVectorIndex index;
    private TransactionTemplate transaction;

    @BeforeEach
    void openFileDatabase() {
        var dataSource = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("vectors.db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("PRAGMA journal_mode=WAL");
        var manager = new DataSourceTransactionManager(dataSource);
        transaction = new TransactionTemplate(manager);
        index = new InMemoryVectorIndex(jdbc, manager);
        index.initialize();
    }

    @Test
    void keepsWarmEntriesAcrossSummaryWritesAndRefreshesForCommittedEventChanges() {
        insert("event", "a", "test", 1, 0);
        var warm = events();
        insert("session_summary", "a", "test", 0, 1);
        assertThat(events()).isSameAs(warm);
        changeVector(0, 1);
        assertThat(events())
                .extracting(InMemoryVectorIndex.Entry::vector)
                .containsExactly(new EmbeddingVector("test", new float[] {0, 1}));
        jdbc.update("DELETE FROM memory_embeddings WHERE target_kind='event'");
        assertThat(events()).isEmpty();
        // Changing the kind into, then back out of, the indexed set must invalidate both times.
        jdbc.update("UPDATE memory_embeddings SET target_kind='event'");
        assertThat(events()).hasSize(1);
        jdbc.update("UPDATE memory_embeddings SET target_kind='session_summary'");
        assertThat(events()).isEmpty();
    }

    @Test
    void readYourWritesAndRollbackDoNotPublishTransientVectors() {
        var empty = events();
        transaction.executeWithoutResult(status -> {
            insert("event", "temporary", "test", 0, 1);
            assertThat(events()).extracting(InMemoryVectorIndex.Entry::key).containsExactly("event:temporary");
            status.setRollbackOnly();
        });
        assertThat(events()).isSameAs(empty).isEmpty();
        insert("event", "permanent", "test", 0, 1);
        assertThat(events()).extracting(InMemoryVectorIndex.Entry::key).containsExactly("event:permanent");
    }

    @Test
    void olderWalReaderCannotOverwriteOrReadTheNewerCorpus() {
        insert("event", "a", "test", 1, 0);
        transaction.setReadOnly(true);
        transaction.executeWithoutResult(status -> {
            var older = events();
            var newer = CompletableFuture.supplyAsync(() -> {
                        insert("event", "b", "test", 0, 1);

                        return events();
                    })
                    .orTimeout(5, TimeUnit.SECONDS)
                    .join();
            assertThat(newer).hasSize(2);
            assertThat(events()).isEqualTo(older).hasSize(1);
            assertThat(CompletableFuture.supplyAsync(this::events)
                            .orTimeout(5, TimeUnit.SECONDS)
                            .join())
                    .isSameAs(newer);
        });
    }

    @Test
    void filtersByModelDimensionAndCallerKeysWithTheSameRankingAsTheDatabase() {
        insert("event", "a", "test", 2, 1);
        insert("event", "b", "test", 1, 0);
        insert("event", "c", "test", 0, 0);
        insert("event", "d", "other", 1, 1);
        insert("event", "e", "test", 1);
        insert("session_summary", "ineligible", "test", 1, 0);
        var query = new EmbeddingVector("test", new float[] {1, 0});
        var cached = new BruteForceVectorStore(jdbc, Optional.of(index));
        var uncached = new BruteForceVectorStore(jdbc);
        assertThat(cached.knnEvents(query, 5, key -> !key.equals("event:b")))
                .containsExactlyElementsOf(uncached.knnEvents(query, 5, key -> !key.equals("event:b")));
        assertThat(index.entries("other", 2))
                .extracting(InMemoryVectorIndex.Entry::key)
                .containsExactly("event:d");
        assertThat(index.entries("test", 1))
                .extracting(InMemoryVectorIndex.Entry::key)
                .containsExactly("event:e");
    }

    private List<InMemoryVectorIndex.Entry> events() {

        return index.entries("test", 2);
    }

    private void insert(String kind, String id, String model, float... values) {
        var vector = new EmbeddingVector(model, values);
        jdbc.update("""
                INSERT INTO memory_embeddings (target_kind,target_id,model,dimensions,vector,content_hash,embedded_at)
                VALUES (?,?,?,?,?,'hash','2026-01-01T00:00:00Z')
                """, kind, id, model, values.length, vector.toBlob());
    }

    private void changeVector(float... values) {
        jdbc.update(
                "UPDATE memory_embeddings SET vector=? WHERE target_kind='event'",
                new EmbeddingVector("test", values).toBlob());
    }
}
