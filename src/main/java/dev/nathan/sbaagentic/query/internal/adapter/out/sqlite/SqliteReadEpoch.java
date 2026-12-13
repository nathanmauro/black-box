package dev.nathan.sbaagentic.query.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.query.internal.application.port.CommittedReadEpoch;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.OptionalLong;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "sba.storage.backend", havingValue = "sqlite", matchIfMissing = true)
public class SqliteReadEpoch implements CommittedReadEpoch {

    private final JdbcTemplate reader;
    private Connection observer;
    private boolean privateDatabase;
    private long generation;
    private long lastVersion = -1;

    public SqliteReadEpoch(@Qualifier("sqliteReader") DataSource readerDataSource) {
        this.reader = new JdbcTemplate(readerDataSource);
    }

    @Override
    public synchronized OptionalLong current() {
        try {
            if (privateDatabase) {
                return OptionalLong.empty();
            }
            if (observer == null) {
                // data_version is relative to a single physical handle. Never reserve a pool slot
                // or leave a transaction open on this read-only observer between polls.
                String file =
                        reader.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
                if (file == null || file.isBlank()) {
                    privateDatabase = true;

                    return OptionalLong.empty();
                }
                observer = DriverManager.getConnection(
                        "jdbc:sqlite:" + Path.of(file).toUri() + "?mode=ro&busy_timeout=0");
                lastVersion = -1;
            }
            try (var query = observer.createStatement();
                    var result = query.executeQuery("PRAGMA main.data_version")) {
                if (!result.next()) {
                    close();

                    return OptionalLong.empty();
                }
                long version = result.getLong(1);
                if (version != lastVersion) {
                    generation++;
                    lastVersion = version;
                }

                return OptionalLong.of(generation);
            }
        } catch (SQLException | DataAccessException ex) {
            close();

            return OptionalLong.empty();
        }
    }

    @PreDestroy
    public synchronized void close() {
        if (observer != null) {
            try {
                observer.close();
            } catch (SQLException ignored) {
                // A failed observer is discarded; ordinary database reads still own the response.
            } finally {
                observer = null;
            }
        }
    }
}
