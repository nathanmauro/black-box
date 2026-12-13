package dev.nathan.sbaagentic.memory.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.memory.MemoryEmbeddingProperties;
import dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite.EmbeddingProjectionSqlLog;
import dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite.EmbeddingSqlStore;
import dev.nathan.sbaagentic.memory.internal.application.port.EmbeddingProjectionLog;
import dev.nathan.sbaagentic.memory.internal.application.port.TextEmbedder;
import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import dev.nathan.sbaagentic.project.BraidPostgresFixture;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.RecordingSqlStore;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

class EventEmbeddingProjectionContractTest {
    private final Provider provider = new Provider();
    private EmbeddingProjectionLog progress;
    private JdbcTemplate jdbc;
    private RecordingSqlStore catalog;
    private EmbeddingSqlStore store;

    @Test
    void sqliteResumesAcrossEnablementWindowsAndRetainsUnresolvedWork(@TempDir Path directory) {
        verify(new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("projection.sqlite")), false);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SBA_POSTGRES_TEST_URL", matches = "jdbc:postgresql:.+")
    void postgresResumesAcrossEnablementWindowsAndRetainsUnresolvedWork() throws Exception {
        try (var pg = new BraidPostgresFixture();
                var connection = pg.schemaConnection()) {
            verify(new SingleConnectionDataSource(connection, true), true);
        }
    }

    @Test
    void malformedProviderResponsesCannotBecomeCanonicalEmbeddings() {
        var persistence = mock(dev.nathan.sbaagentic.memory.internal.application.port.EmbeddingStore.class);
        var fake = mock(TextEmbedder.class);
        when(fake.available()).thenReturn(true);
        when(fake.model()).thenReturn("expected");
        when(fake.dimensions()).thenReturn(2);
        when(fake.embedDocument("fixture"))
                .thenReturn(
                        new EmbeddingVector("wrong", new float[] {1, 0}),
                        new EmbeddingVector("expected", new float[] {1}),
                        new EmbeddingVector("expected", new float[] {Float.NaN, 0}));
        var service = new EmbeddingIndexer(fake, persistence);
        for (int i = 0; i < 3; i++) {
            assertThat(service.index("event", "id", "fixture")).isEqualTo(EmbeddingIndexer.IndexOutcome.FAILED);
        }
        org.mockito.Mockito.verify(persistence, never()).upsert(any());
    }

    private void verify(DataSource source, boolean postgres) {
        new ResourceDatabasePopulator(
                        new ClassPathResource(postgres ? "schema-postgres.sql" : "schema.sql"),
                        new ClassPathResource("schema-embedding-projection.sql"))
                .execute(source);
        jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        var transaction = new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource());
        var factory = new ProxyFactory(new EmbeddingProjectionSqlLog(jdbc));
        factory.addAdvice(transaction);
        progress = (EmbeddingProjectionLog) factory.getProxy();
        catalog = new RecordingSqlStore(
                jdbc, new ObjectMapper(), Clock.systemUTC(), null, postgres ? "postgres" : "sqlite",
                new org.springframework.transaction.support.TransactionTemplate(manager));
        store = new EmbeddingSqlStore(jdbc, null);
        jdbc.update("INSERT INTO event_stream_state VALUES(1,'archive',0)");
        jdbc.update("""
                INSERT INTO agent_sessions(id,source,client_session_id,title,started_at,last_seen_at)
                VALUES('s','fixture','client','fixture','2024-01-01T00:00:00Z','2024-01-01T00:00:00Z')
                """);
        append(1, "Decision", "history");
        progress.configure(false);
        append(2, "Observation", "disabled history");
        progress.configure(true);
        append(3, "Decision", "already persisted");
        append(4, "PostToolUse", "raw");
        append(5, "Decision", "pending");
        assertThat(indexer().indexEvent(catalog.findEventById("id3").orElseThrow()))
                .isEqualTo(EmbeddingIndexer.IndexOutcome.EMBEDDED);
        // A process crash after the vector was saved but before advancing its scan must not re-embed it.
        progress.configure(true);
        provider.available = false;
        drain(0);
        assertThat(progress.nextPage(64).window().after()).isEqualTo(4);
        assertThat(progress.configure(true)).isEqualTo(30_000L);
        assertThat(provider.texts).containsExactly("already persisted");

        progress.configure(false);
        append(6, "Decision", "disabled interval");
        progress.configure(true);
        append(7, "Ob-ser_vation", "new epoch");
        provider.available = true;
        drain(60);
        drain(60);
        assertThat(provider.texts).containsExactly("already persisted", "pending", "new epoch");
        assertThat(progress.nextPage(64).entries()).isEmpty();

        // An intact hash with a partial canonical BLOB cannot acknowledge a vector.
        jdbc.update("UPDATE memory_embeddings SET vector=? WHERE target_id='id3'", new byte[1]);
        assertThat(indexer().indexEvent(catalog.findEventById("id3").orElseThrow()))
                .isEqualTo(EmbeddingIndexer.IndexOutcome.EMBEDDED);
        assertThat(store.count()).isEqualTo(3);

        append(8, "Idea", "storage failure");
        append(9, "Evidence", "independent");
        String reject = postgres
                ? "ALTER TABLE memory_embeddings ADD CONSTRAINT reject_fixture CHECK (target_id<>'id8')"
                : "CREATE TRIGGER reject_fixture BEFORE INSERT ON memory_embeddings WHEN NEW.target_id='id8' BEGIN SELECT RAISE(ABORT,'fixture'); END";
        jdbc.execute(reject);
        var open = progress.nextPage(64).window();
        var stale = new EmbeddingProjectionLog.Window(open.generation(), open.start(), open.after() - 1);
        assertThatThrownBy(() -> progress.advance(stale, 8, "id8", Instant.EPOCH))
                .isInstanceOf(IllegalStateException.class);
        assertThat(retryCount()).isZero();

        for (int hour = 1; hour <= 6; hour++) {
            progress.configure(true);
            drain(3600L * hour);
        }
        assertThat(retryCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT attempts FROM memory_embedding_retries", Integer.class))
                .isEqualTo(5);
        assertThat(store.findHash("event", "id8")).isEmpty();
        assertThat(store.findHash("event", "id9")).isPresent();
        assertThat(provider.texts.stream().filter("storage failure"::equals)).hasSize(5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_events", Integer.class))
                .isEqualTo(9);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_stream_positions", Integer.class))
                .isEqualTo(9);
        jdbc.execute(
                postgres
                        ? "ALTER TABLE memory_embeddings DROP CONSTRAINT reject_fixture"
                        : "DROP TRIGGER reject_fixture");
        assertThat(indexer().index("event", "id8", "storage failure"))
                .isEqualTo(EmbeddingIndexer.IndexOutcome.EMBEDDED);
        int beforeRecheck = provider.texts.size();
        jdbc.update("""
                UPDATE memory_embedding_retries SET attempts=1,retry_at=0
                WHERE generation=? AND position=? AND attempts=5
                """, "archive", 8);
        drain(7 * 3600L);
        assertThat(retryCount()).isZero();
        assertThat(provider.texts).hasSize(beforeRecheck);

        // Exhausted rows also use capacity. Overflow remains in the immutable commit stream.
        var exhausted = new ArrayList<Object[]>();
        for (int n = 0; n < EmbeddingProjectionLog.MAX_RETAINED_FAILURES; n++) {
            exhausted.add(new Object[] {"archive", 1000 + n, "retained-" + n});
        }
        jdbc.batchUpdate("INSERT INTO memory_embedding_retries VALUES(?,?,?,5,0)", exhausted);
        append(10, "Decision", "after overflow");
        append(11, "Decision", "second after overflow");
        assertThat(progress.nextPage(64).entries()).isEmpty();
        jdbc.update("DELETE FROM memory_embedding_retries WHERE generation='archive' AND position=1000");
        assertThat(progress.nextPage(64).entries()).hasSize(1);
        drain(8 * 3600L);
        assertThat(store.findHash("event", "id10")).isPresent();
    }

    private void append(long position, String kind, String text) {
        // Caller time deliberately goes backwards. Recovery uses commit positions.
        jdbc.update(
                """
                INSERT INTO agent_events(id,session_id,source,client_session_id,event_type,text,metadata_json,observed_at)
                VALUES (?,'s','fixture','client',?,?,'{}',?)
                """,
                "id" + position,
                kind,
                text,
                Instant.ofEpochSecond(1000 - position).toString());
        jdbc.update("INSERT INTO event_stream_positions VALUES (?,?)", position, "id" + position);
        jdbc.update("UPDATE event_stream_state SET last_position=? WHERE id=1", position);
    }

    private long retryCount() {

        return jdbc.queryForObject("SELECT count(*) FROM memory_embedding_retries", Long.class);
    }

    private EmbeddingIndexer indexer() {

        return new EmbeddingIndexer(provider, store);
    }

    private void drain(long seconds) {
        var worker = new EventEmbeddingProjection(
                progress,
                catalog,
                indexer(),
                new MemoryEmbeddingProperties(),
                Clock.fixed(Instant.ofEpochSecond(seconds), ZoneOffset.UTC));
        try {
            worker.drain();
        } finally {
            worker.close();
        }
    }

    static final class Provider implements TextEmbedder {
        final List<String> texts = new ArrayList<>();
        boolean available = true;

        public EmbeddingVector embedDocument(String text) {
            texts.add(text);

            return new EmbeddingVector(model(), new float[] {1, 0});
        }

        public EmbeddingVector embedQuery(String text) {
            throw new AssertionError("unexpected query");
        }

        public String documentContentHash(String text) {

            return EmbeddingVector.contentHash(text);
        }

        public boolean available() {

            return available;
        }

        public String model() {

            return "fixture";
        }

        public int dimensions() {

            return 2;
        }
    }
}
