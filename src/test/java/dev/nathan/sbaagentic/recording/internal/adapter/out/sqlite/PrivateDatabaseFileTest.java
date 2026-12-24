package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@DisabledOnOs(OS.WINDOWS)
class PrivateDatabaseFileTest {
    @TempDir
    Path directory;

    @Test
    void aNewDatabaseAndItsLogAreReadableByTheOwnerOnly() throws Exception {
        Path file = directory.resolve("new.db");
        String url = "jdbc:sqlite:" + file;

        SqlitePoolConfiguration.createPrivately(url + "?busy_timeout=1000");

        try (var connection = DriverManager.getConnection(url);
                var statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("CREATE TABLE sample(id INTEGER)");

            assertThat(permissions(file)).isEqualTo("rw-------");
            assertThat(permissions(directory.resolve("new.db-wal"))).isEqualTo("rw-------");
        }
    }

    @Test
    void anExistingDatabaseKeepsItsPermissions() throws Exception {
        Path file = Files.createFile(directory.resolve("existing.db"));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));

        SqlitePoolConfiguration.createPrivately("jdbc:sqlite:" + file);

        assertThat(permissions(file)).isEqualTo("rw-r-----");
    }

    @Test
    void anInMemoryDatabaseCreatesNoFile() throws Exception {
        SqlitePoolConfiguration.createPrivately("jdbc:sqlite::memory:");
        SqlitePoolConfiguration.createPrivately("jdbc:sqlite:file:sample?mode=memory&cache=shared");

        assertThat(Path.of(":memory:")).doesNotExist();
        assertThat(Path.of("sample")).doesNotExist();
    }

    private static String permissions(Path file) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(file));
    }
}
