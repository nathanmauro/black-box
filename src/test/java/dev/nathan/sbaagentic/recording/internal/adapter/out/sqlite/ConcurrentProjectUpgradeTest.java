package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class ConcurrentProjectUpgradeTest {
    @Test
    void twoLocalCommandsCanUpgradeTheSameFile(@TempDir Path dir) throws Exception {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("upgrade.db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
        var bothChecked = new CountDownLatch(2);
        var jdbc = new JdbcTemplate(source) {
            @Override
            public <T> List<T> queryForList(String sql, Class<T> type) {
                var result = super.queryForList(sql, type);
                if (sql.contains("pragma_table_info('agent_events')") && !result.contains("project_key")) {
                    // Widen the gap between the column check and the first ALTER.
                    bothChecked.countDown();
                    try {
                        bothChecked.await(500, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                }

                return result;
            }
        };
        jdbc.execute("ALTER TABLE agent_events DROP COLUMN recorded_project");
        jdbc.execute("ALTER TABLE agent_events DROP COLUMN project_key");
        jdbc.update("INSERT INTO event_stream_state(id, generation, last_position) VALUES(1,'fixture',0)");
        Runnable migrate = () -> new EventProjectMigration(jdbc, new ObjectMapper(), false)
                .initialize(new TransactionTemplate(new SqliteTransactionManager(source)));
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(migrate);
            var second = workers.submit(migrate);
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }
        assertThat(jdbc.queryForList("SELECT name FROM pragma_table_info('agent_events')", String.class))
                .containsOnlyOnce("recorded_project", "project_key");
    }
}
