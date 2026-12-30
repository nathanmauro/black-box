package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sba.storage.backend", havingValue = "sqlite", matchIfMissing = true)
class SqlitePoolConfiguration {
    private static final String URL_PREFIX = "jdbc:sqlite:";

    private final String memoryUrl = "jdbc:sqlite:file:" + UUID.randomUUID() + "?mode=memory&cache=shared";

    @Bean
    HikariDataSource sqliteWriter(DataSourceProperties properties, Environment environment) {
        HikariDataSource writer = new HikariDataSource();
        configure(writer, properties, environment, "writer");
        writer.setMaximumPoolSize(1);
        writer.setMinimumIdle(writer.getMinimumIdle() == 0 ? 0 : 1);

        return writer;
    }

    @Bean
    HikariDataSource sqliteReader(DataSourceProperties properties, Environment environment) {
        HikariDataSource reader = new SqliteReaderPool();
        configure(reader, properties, environment, "reader");
        reader.addDataSourceProperty("cache_size", "-8192");
        reader.addDataSourceProperty("transaction_mode", "DEFERRED");

        return reader;
    }

    private void configure(
            HikariDataSource pool, DataSourceProperties properties, Environment environment, String role) {
        pool.setDriverClassName(properties.determineDriverClassName());
        pool.setJdbcUrl(properties.determineUrl());
        pool.setUsername(properties.getUsername());
        pool.setPassword(properties.getPassword());
        Binder.get(environment).bind("spring.datasource.hikari", Bindable.ofInstance(pool));
        pool.setPoolName((pool.getPoolName() == null ? "black-box" : pool.getPoolName()) + "-" + role);
        // An unnamed in-memory database is private to one connection. Use the same database
        // across both pools for this application context only.
        if ("jdbc:sqlite::memory:".equals(pool.getJdbcUrl()) || "jdbc:sqlite:".equals(pool.getJdbcUrl())) {
            pool.setJdbcUrl(memoryUrl);
        }
        createPrivately(pool.getJdbcUrl());
    }

    /**
     * Creates a missing database file readable by its owner only. SQLite would create it with the
     * process's default permissions, and gives its -wal and -shm files the permissions of the database.
     * An existing file, and a file: URL, stay as they are.
     */
    static void createPrivately(String url) {
        String name =
                url.startsWith(URL_PREFIX) ? url.substring(URL_PREFIX.length()).replaceFirst("\\?.*$", "") : "";
        if (name.isEmpty() || name.startsWith(":") || name.startsWith("file:")) {
            return;
        }
        createPrivately(Path.of(name));
    }

    static void createPrivately(Path file) {
        if (Files.exists(file) || !Files.isDirectory(file.toAbsolutePath().getParent())) {
            return;
        }
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (FileAlreadyExistsException createdMeanwhile) {
            // Another process was first; the file is its own.
        } catch (UnsupportedOperationException noPosixPermissions) {
            // SQLite creates the file as before.
        } catch (IOException ex) {
            throw new UncheckedIOException(
                    "Could not create the database file. Check the working directory or the path in "
                            + "SBA_DATASOURCE_URL. Make sure you can write to that directory and have space.",
                    ex);
        }
    }

    @Bean
    @Primary
    DataSource dataSource(
            @Qualifier("sqliteWriter") HikariDataSource writer, @Qualifier("sqliteReader") HikariDataSource reader) {
        LazyConnectionDataSourceProxy routing = new LazyConnectionDataSourceProxy(writer);
        routing.setReadOnlyDataSource(reader);

        return routing;
    }
}
