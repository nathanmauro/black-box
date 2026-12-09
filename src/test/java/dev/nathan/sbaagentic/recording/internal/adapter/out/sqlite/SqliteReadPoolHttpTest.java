package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.profiles.active=offline",
            "spring.datasource.url=jdbc:sqlite:${java.io.tmpdir}/bb-pools-${random.uuid}.db",
            "spring.datasource.hikari.connection-timeout=1000"
        })
class SqliteReadPoolHttpTest {
    @Autowired
    ApplicationContext app;

    @Autowired
    TestRestTemplate http;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PlatformTransactionManager manager;

    @Test
    void nestedReadsUseTheWriterAndOuterReadTransactionsRejectWrites() {
        TransactionTemplate read = new TransactionTemplate(manager);
        read.setReadOnly(true);
        TransactionTemplate write = new TransactionTemplate(manager);
        assertThat(app.getBean("sqliteWriter", HikariDataSource.class).getMaximumPoolSize())
                .isOne();
        assertThat(app.getBean("sqliteReader", HikariDataSource.class).getMaximumPoolSize())
                .isEqualTo(4);
        assertThatThrownBy(() -> read.executeWithoutResult(status -> {
                    assertThat(jdbc.queryForObject("PRAGMA query_only", Integer.class))
                            .isOne();
                    assertThat(jdbc.queryForObject("PRAGMA cache_size", Integer.class))
                            .isEqualTo(-8192);
                    jdbc.update("DELETE FROM event_stream_state WHERE 0");
                }))
                .isInstanceOf(DataAccessException.class);
        write.executeWithoutResult(status -> {
            assertThat(jdbc.queryForObject("PRAGMA query_only", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("PRAGMA cache_size", Integer.class)).isEqualTo(-16384);
            jdbc.execute("CREATE TABLE rollback_marker (id INTEGER PRIMARY KEY)");
            jdbc.update("INSERT INTO rollback_marker VALUES (42)");
            read.executeWithoutResult(
                    inner -> assertThat(jdbc.queryForObject("SELECT id FROM rollback_marker", Integer.class))
                            .isEqualTo(42));
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM sqlite_master WHERE name='rollback_marker'", Integer.class))
                .isZero();
    }

    @Test
    void aSessionsReadCompletesWhileTheWriterIsBusy() throws Exception {
        try (Connection held =
                app.getBean("sqliteWriter", HikariDataSource.class).getConnection()) {
            assertThat(http.getForEntity("/api/sessions", String.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
    }

    @Test
    void captureCanCommitWithEveryReadConnectionHeld() throws Exception {
        HikariDataSource pool = app.getBean("sqliteReader", HikariDataSource.class);
        List<Connection> held = new ArrayList<>();
        try {
            while (held.size() < pool.getMaximumPoolSize()) {
                held.add(pool.getConnection());
            }
            var result = http.postForEntity(
                    "/api/events",
                    Map.of(
                            "source",
                            "cli",
                            "clientSessionId",
                            "busy-readers",
                            "eventType",
                            "Observation",
                            "text",
                            "sample"),
                    String.class);
            assertThat(result.getStatusCode()).as(result.getBody()).isEqualTo(HttpStatus.OK);
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }
}
