package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.project.BraidPostgresFixture;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** Runs the identical clock-boundary and review contracts against an owned PostgreSQL schema. */
@EnabledIfEnvironmentVariable(named = "SBA_POSTGRES_TEST_URL", matches = "jdbc:postgresql:.+")
class BroadcastPostgresStoreTest extends BroadcastSqlStoreTest {
    private final BraidPostgresFixture fixture = new BraidPostgresFixture();
    private SingleConnectionDataSource source;

    @Override
    protected String backend() {

        return "postgres";
    }

    @Override
    protected DataSource initializedDatabase() throws Exception {
        source = new SingleConnectionDataSource(fixture.schemaConnection(), true);
        new ResourceDatabasePopulator(new ClassPathResource("schema-postgres.sql")).execute(source);

        return source;
    }

    @Override
    protected DataSource independentWriter() throws Exception {
        var independent = new PGSimpleDataSource();
        independent.setUrl(System.getenv("SBA_POSTGRES_TEST_URL"));
        independent.setUser(System.getenv().getOrDefault("SBA_POSTGRES_TEST_USERNAME", "blackbox_test"));
        independent.setPassword(System.getenv().getOrDefault("SBA_POSTGRES_TEST_PASSWORD", "blackbox_disposable_test"));
        independent.setCurrentSchema(source.getConnection().getSchema());

        return independent;
    }

    @Test
    void upgradingAnExistingPostgresSchemaLeavesLegacyEvidenceIntact() {
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("ALTER TABLE project_broadcasts DROP COLUMN ttl_explicit");
        jdbc.update("""
            INSERT INTO project_broadcasts
              (id, project_scope, broadcast_key, kind, message, severity, source, created_at, updated_at)
            VALUES ('old', '/fixture', 'topic', 'tentacle', 'Review', 'info', 'manual', ?, ?)
            """, "2020-01-01T00:00:00.000Z", "2020-01-01T02:00:00.000Z");
        var before = jdbc.queryForMap("SELECT * FROM project_broadcasts WHERE id = 'old'");
        var schema = new ResourceDatabasePopulator(new ClassPathResource("schema-postgres.sql"));
        schema.execute(source);
        schema.execute(source);
        var after = jdbc.queryForMap("SELECT * FROM project_broadcasts WHERE id = 'old'");
        assertThat(after).containsEntry("ttl_explicit", null);
        after.remove("ttl_explicit");
        assertThat(after).isEqualTo(before);
    }

    @AfterEach
    void closeSchema() throws Exception {
        try {
            if (source != null) source.destroy();
        } finally {
            fixture.close();
        }
    }
}
