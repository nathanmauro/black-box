package dev.nathan.sbaagentic.memory.internal.adapter.in.web;

import dev.nathan.sbaagentic.project.BraidPostgresFixture;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "SBA_POSTGRES_TEST_URL", matches = "jdbc:postgresql:.+")
class LocalRefPostgresApiTest extends LocalRefApiTest {
    private final BraidPostgresFixture fixture = new BraidPostgresFixture();

    @Override
    protected List<String> database() throws Exception {
        return fixture.applicationArguments();
    }

    @AfterEach
    void release() throws Exception {
        fixture.close();
    }
}
