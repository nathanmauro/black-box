package dev.nathan.sbaagentic.recording;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.EventFtsIndex;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.RecordingSqlStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/**
 * Exercises the {@code title_rank} migration against a database that predates
 * the column. The Spring integration tests always run {@code schema.sql} first,
 * so they only cover fresh databases; this covers the upgrade path that real
 * on-disk databases take.
 */
class EventRepositoryMigrationTest {

    @Test
    void addsBroadcastTtlProvenanceWithoutChangingLegacyRows(@TempDir Path tempDir) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + tempDir.resolve("legacy-broadcasts.db"));
        var schema = new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        schema.execute(source);
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("ALTER TABLE project_broadcasts DROP COLUMN ttl_explicit");
        jdbc.update("""
                INSERT INTO project_broadcasts
                  (id, project_scope, broadcast_key, kind, message, severity, source, created_at, updated_at)
                VALUES ('old', '/fixture', 'topic', 'tentacle', 'Review', 'info', 'manual', ?, ?)
                """, "2020-01-01T00:00:00.000Z", "2020-01-01T02:00:00.000Z");
        var before = jdbc.queryForMap("SELECT * FROM project_broadcasts WHERE id = 'old'");
        var clock = java.time.Clock.systemUTC();
        var repository = new RecordingSqlStore(jdbc, new ObjectMapper(), clock, new EventFtsIndex(jdbc, clock));
        schema.execute(source);
        repository.ensureSchema();
        repository.ensureSchema();
        var after = jdbc.queryForMap("SELECT * FROM project_broadcasts WHERE id = 'old'");
        assertThat(after).containsEntry("ttl_explicit", null);
        after.remove("ttl_explicit");
        assertThat(after).isEqualTo(before);
    }

    @Test
    void receiptSchemaUpgradeKeepsExistingSessionsAndEvents(@TempDir Path tempDir) {
        DriverManagerDataSource dataSource =
                new DriverManagerDataSource("jdbc:sqlite:" + tempDir.resolve("pre-receipts.db"));
        dataSource.setDriverClassName("org.sqlite.JDBC");
        var schema = new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        schema.execute(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        // The rest of the schema is unchanged; removing the new table recreates the prior schema.
        jdbc.execute("DROP TABLE event_capture_receipts");
        RecordingSqlStore repository = new RecordingSqlStore(
                jdbc,
                new ObjectMapper(),
                java.time.Clock.systemUTC(),
                new EventFtsIndex(jdbc, java.time.Clock.systemUTC()));
        repository.ensureSchema();
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        var saved = tx.execute(status -> repository.persistEvent(
                new EventIngestRequest(
                        "codex",
                        "legacy-capture",
                        null,
                        "Observation",
                        "assistant",
                        "Keep historical evidence",
                        "/fixture",
                        null,
                        null,
                        null,
                        Map.of(),
                        Instant.parse("2026-09-18T12:00:00Z")),
                Instant.parse("2026-09-18T12:00:00Z"),
                "Original title",
                TitleRank.TEXT));
        var sessionBefore = jdbc.queryForMap(
                "SELECT * FROM agent_sessions WHERE id = ?", saved.session().id());
        var eventBefore = jdbc.queryForMap(
                "SELECT * FROM agent_events WHERE id = ?", saved.event().id());

        schema.execute(dataSource);
        repository.ensureSchema();
        schema.execute(dataSource);

        assertThat(jdbc.queryForMap(
                        "SELECT * FROM agent_sessions WHERE id = ?",
                        saved.session().id()))
                .isEqualTo(sessionBefore);
        assertThat(jdbc.queryForMap(
                        "SELECT * FROM agent_events WHERE id = ?", saved.event().id()))
                .isEqualTo(eventBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_capture_receipts", Integer.class))
                .isZero();
    }

    @Test
    void addsAndBackfillsTitleRankOnPreRankingDatabase(@TempDir Path tempDir) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:sqlite:" + tempDir.resolve("legacy.db"));
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        // Recreate the pre-ranking schema (no title_rank) with one existing session.
        jdbc.execute("""
                CREATE TABLE agent_sessions (
                    id TEXT PRIMARY KEY,
                    source TEXT NOT NULL,
                    client_session_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    cwd TEXT,
                    summary TEXT,
                    started_at TEXT NOT NULL,
                    last_seen_at TEXT NOT NULL,
                    event_count INTEGER NOT NULL DEFAULT 0,
                    UNIQUE (source, client_session_id)
                )
                """);
        jdbc.update("""
                INSERT INTO agent_sessions (id, source, client_session_id, title, started_at, last_seen_at, event_count)
                VALUES ('s1', 'claude', 'legacy-session', 'Old title', '2026-05-21T12:00:00Z', '2026-05-21T12:00:00Z', 3)
                """);

        RecordingSqlStore repository = new RecordingSqlStore(
                jdbc,
                new ObjectMapper(),
                java.time.Clock.systemDefaultZone(),
                new EventFtsIndex(jdbc, java.time.Clock.systemDefaultZone()));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        repository.ensureSchema();

        // The legacy session keeps its title but is protected (LEGACY) so only an AI retitle replaces it.
        assertThat(jdbc.queryForObject("SELECT title_rank FROM agent_sessions WHERE id = 's1'", Integer.class))
                .isEqualTo(TitleRank.LEGACY);

        // Running again is an idempotent no-op: no error, rank unchanged.
        repository.ensureSchema();
        assertThat(jdbc.queryForObject("SELECT title_rank FROM agent_sessions WHERE id = 's1'", Integer.class))
                .isEqualTo(TitleRank.LEGACY);
    }

    @Test
    void addsSpawnedByColumnOnPreLineageDatabase(@TempDir Path tempDir) {
        DriverManagerDataSource dataSource =
                new DriverManagerDataSource("jdbc:sqlite:" + tempDir.resolve("pre-lineage.db"));
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        // Recreate the pre-lineage schema (title_rank present, no spawned_by) with one session.
        jdbc.execute("""
                CREATE TABLE agent_sessions (
                    id TEXT PRIMARY KEY,
                    source TEXT NOT NULL,
                    client_session_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    title_rank INTEGER NOT NULL DEFAULT 1,
                    cwd TEXT,
                    summary TEXT,
                    started_at TEXT NOT NULL,
                    last_seen_at TEXT NOT NULL,
                    event_count INTEGER NOT NULL DEFAULT 0,
                    UNIQUE (source, client_session_id)
                )
                """);
        jdbc.update("""
                INSERT INTO agent_sessions (id, source, client_session_id, title, title_rank, started_at, last_seen_at, event_count)
                VALUES ('s1', 'claude', 'pre-lineage-session', 'Parent work', 3, '2026-07-20T12:00:00Z', '2026-07-20T12:00:00Z', 1)
                """);

        RecordingSqlStore repository = new RecordingSqlStore(
                jdbc,
                new ObjectMapper(),
                java.time.Clock.systemDefaultZone(),
                new EventFtsIndex(jdbc, java.time.Clock.systemDefaultZone()));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        repository.ensureSchema();

        // Existing sessions backfill as parents: spawned_by is NULL and maps through the record.
        assertThat(jdbc.queryForObject("SELECT spawned_by FROM agent_sessions WHERE id = 's1'", String.class))
                .isNull();
        assertThat(repository.findSessionById("s1").orElseThrow().spawnedBy()).isNull();

        // Running again is an idempotent no-op.
        repository.ensureSchema();
        assertThat(repository.findSessionById("s1").orElseThrow().spawnedBy()).isNull();
    }
}
