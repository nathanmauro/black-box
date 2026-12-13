package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.project.BraidPostgresFixture;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

@EnabledIfEnvironmentVariable(named = "SBA_POSTGRES_TEST_URL", matches = "jdbc:postgresql:.+")
class PostgresCommandPayloadStoreTest extends CommandPayloadStoreContract {
    private final BraidPostgresFixture fixture = new BraidPostgresFixture();

    @Override
    DataSource createDataSource() throws Exception {
        var data = new PGSimpleDataSource();
        data.setUrl(System.getenv("SBA_POSTGRES_TEST_URL"));
        data.setUser(System.getenv().getOrDefault("SBA_POSTGRES_TEST_USERNAME", "blackbox_test"));
        data.setPassword(System.getenv().getOrDefault("SBA_POSTGRES_TEST_PASSWORD", "blackbox_disposable_test"));
        try (var connection = fixture.schemaConnection()) {
            data.setCurrentSchema(connection.getSchema());
        }

        return data;
    }

    @Override
    String backend() {

        return "postgres";
    }

    @AfterEach
    void dropFixtureSchema() throws Exception {
        fixture.close();
    }
}
