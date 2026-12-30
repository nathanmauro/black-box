package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqliteServerLockTest {
    @TempDir
    Path directory;

    @Test
    void memoryAndNonCreatingUrlsDoNotLeaveFiles() throws Exception {
        var warnings = new ArrayList<String>();
        for (String address : List.of(
                "",
                ":memory:",
                "file::memory:?cache=shared",
                "file:" + directory.resolve("mem") + "?mode=memory&cache=shared",
                directory.resolve("ro").toUri() + "?mode=ro",
                directory.resolve("rw").toUri() + "?mode=rw")) {
            try (var ignored = SqliteServerLock.start("jdbc:sqlite:" + address, warnings::add)) {
                assertThat(directory).isEmptyDirectory();
            }
        }
        assertThat(warnings).isEmpty();
    }

    @Test
    void unsupportedLockingWarnsOnceAndLeavesTheDatabaseAlone() throws Exception {
        Path database = Files.writeString(directory.resolve("example.db"), "fixture");
        var warnings = new ArrayList<String>();
        try (var channels = mockStatic(FileChannel.class, call -> {
                    if (call.getMethod().getName().equals("open")) {
                        throw new IOException("Operation not supported");
                    }

                    return call.callRealMethod();
                });
                var ignored =
                        SqliteServerLock.start("jdbc:sqlite:" + database.toUri() + "?cache=private", warnings::add)) {
            assertThat(warnings)
                    .singleElement()
                    .asString()
                    .contains("Run only one")
                    .doesNotContain("?cache");
        }

        assertThat(Files.readString(database)).isEqualTo("fixture");
        try (var files = Files.list(directory)) {
            assertThat(files).containsExactly(database);
        }
    }

    @Test
    void aNameTakenByAnotherFileNeverGetsOverwritten() throws Exception {
        Path database = Files.createFile(directory.resolve("example.db"));
        var marker = Files.writeString(Path.of(database + "-server.lock"), "unrelated");
        var warnings = new ArrayList<String>();
        try (var ignored = SqliteServerLock.start("jdbc:sqlite:" + database, warnings::add)) {
            assertThat(warnings).hasSize(1);
        }
        assertThat(Files.readString(marker)).isEqualTo("unrelated");
    }
}
