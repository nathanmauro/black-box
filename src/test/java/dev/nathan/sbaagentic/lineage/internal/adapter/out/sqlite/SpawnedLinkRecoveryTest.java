package dev.nathan.sbaagentic.lineage.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.project.BraidPostgresFixture;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class SpawnedLinkRecoveryTest {
    @TempDir
    Path directory;

    JdbcTemplate jdbc;

    @BeforeEach
    void createDatabase() {
        var dataSource = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("lineage.db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
    }

    @Test
    void resumesBoundedPagesAfterRestartAndFindsALateParentOnlyInTheSameSource() {
        verifyResumablePages();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SBA_POSTGRES_TEST_URL", matches = "jdbc:postgresql:.+")
    void postgresResumesPagedRepairsAndRetainsItsFailureBudget() throws Exception {
        try (var fixture = new BraidPostgresFixture();
                var connection = fixture.schemaConnection()) {
            var source = new SingleConnectionDataSource(connection, true);
            new ResourceDatabasePopulator(new ClassPathResource("schema-postgres.sql")).execute(source);
            jdbc = new JdbcTemplate(source);
            verifyResumablePages();
            jdbc.update("DELETE FROM session_links");
            jdbc.update("DELETE FROM agent_sessions");
            verifyFailureBudget(
                    "ALTER TABLE session_links ADD CONSTRAINT reject_child CHECK (child_session_id <> 'child-a')",
                    "ALTER TABLE session_links DROP CONSTRAINT reject_child");
        }
    }

    private void verifyResumablePages() {
        session("parent", "fixture", "parent-key", null);
        session("wrong-parent", "other", "late-parent", null);
        for (int index = 0; index < 20; index++) {
            String child = "child-%02d".formatted(index);
            session(child, "fixture", child, "parent-key");
        }
        session("orphan", "fixture", "orphan", "late-parent");
        sweep();
        assertThat(linkCount()).isEqualTo(8);
        assertThat(cursor()).isEqualTo("child-07");
        sweep();
        assertThat(linkCount()).isEqualTo(16);
        assertThat(cursor()).isEqualTo("child-15");
        sweep();
        assertThat(linkCount()).isEqualTo(20);
        assertThat(cursor()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lineage_recovery_failures", Integer.class))
                .isZero();

        session("late", "fixture", "late-parent", null);
        sweep();
        sweep();
        assertThat(linkCount()).isEqualTo(21);
        assertThat(jdbc.queryForObject(
                        "SELECT parent_session_id FROM session_links WHERE child_session_id='orphan'", String.class))
                .isEqualTo("late");
    }

    @Test
    void exhaustedChildDoesNotBlockOthersAndARecoveredSynchronousLinkClearsItsFailure() {
        verifyFailureBudget("""
            CREATE TRIGGER reject_child BEFORE INSERT ON session_links WHEN NEW.child_session_id='child-a'
            BEGIN SELECT RAISE(ABORT, 'fixture failure'); END
            """, "DROP TRIGGER reject_child");
    }

    @Test
    void aFullPageOfOrphansCannotStarveAResolvableLaterChild() {
        for (int index = 0; index < 130; index++) {
            String child = "orphan-%03d".formatted(index);
            session(child, "fixture", child, "absent");
        }
        session("parent", "fixture", "parent", null);
        session("tail-child", "fixture", "tail-child", "parent");

        sweep();
        assertThat(linkCount()).isZero();
        assertThat(cursor()).isEqualTo("orphan-127");
        sweep();
        assertThat(linkCount()).isEqualTo(1);
        assertThat(cursor()).isEmpty();
    }

    private void verifyFailureBudget(String reject, String allow) {
        session("parent", "fixture", "parent", null);
        session("child-a", "fixture", "child-a", "parent");
        session("child-b", "fixture", "child-b", "parent");
        jdbc.execute(reject);
        for (int index = 0; index < 7; index++) {
            sweep();
        }
        assertThat(jdbc.queryForObject("SELECT attempts FROM lineage_recovery_failures", Integer.class))
                .isEqualTo(5);
        assertThat(linkCount()).isEqualTo(1);
        jdbc.execute(allow);
        sweep();
        assertThat(linkCount()).isEqualTo(1);
        jdbc.update("""
            INSERT INTO session_links(id, parent_session_id, child_session_id, link_type, created_at)
            VALUES(?, 'parent', 'child-a', 'spawned', '2026-01-01T00:00:00Z')
            """, UUID.randomUUID().toString());
        sweep();
        assertThat(linkCount()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lineage_recovery_failures", Integer.class))
                .isZero();
    }

    private void session(String id, String source, String client, String parent) {
        jdbc.update("""
            INSERT INTO agent_sessions(id, source, client_session_id, title, started_at, last_seen_at, spawned_by)
            VALUES (?, ?, ?, 'fixture', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z', ?)
            """, id, source, client, parent);
    }

    private void sweep() {
        var worker = new SpawnedLinkRecovery(jdbc);
        try {
            worker.reconcilePage();
        } finally {
            worker.stop();
        }
    }

    private int linkCount() {

        return jdbc.queryForObject("SELECT COUNT(*) FROM session_links", Integer.class);
    }

    private String cursor() {

        return jdbc.queryForObject("SELECT after_child_id FROM lineage_recovery_cursor WHERE id=1", String.class);
    }
}
