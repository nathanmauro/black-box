package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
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
    void renewsAndRepublishesTheInodeLabelUntilClose() throws Exception {
        Path database = Files.createFile(directory.resolve("owner.db"));
        Path label = inodeLabel(database);
        assertThat(label).doesNotExist();
        var warnings = new ArrayList<String>();
        var lock = SqliteServerLock.start("jdbc:sqlite:" + database, warnings::add);
        try (lock) {
            assertThat(warnings).isEmpty();
            FileTime old = FileTime.fromMillis(1000);
            Files.setLastModifiedTime(label, old);
            lock.refresh();
            assertThat(Files.getLastModifiedTime(label)).isGreaterThan(old);
            Files.delete(label);
            lock.refresh();
            assertThat(label).isRegularFile();
            lock.ready();
            Files.delete(label);
            lock.refresh();
            assertThat(label).isRegularFile();
            assertThat(warnings).isEmpty();
        }
        lock.refresh();
        assertThat(label).doesNotExist();
    }

    @Test
    void lostLabelRaceWarnsOnceAndLeavesTheNewOwnerAlone() throws Exception {
        Path database = Files.createFile(directory.resolve("owner.db"));
        Path alias = Files.createLink(directory.resolve("alias.db"), database);
        Path label = inodeLabel(database);
        assertThat(label).doesNotExist();
        var warnings = new ArrayList<String>();
        try (var first = SqliteServerLock.start("jdbc:sqlite:" + database, warnings::add)) {
            assertThat(warnings).isEmpty();
            Files.delete(label);
            try (var other = SqliteServerLock.start("jdbc:sqlite:" + alias, warnings::add)) {
                first.refresh();
                first.refresh();
                assertThat(warnings).singleElement().asString().contains("another server");
                assertThat(label).isRegularFile();
            }
            first.refresh();
            assertThat(label).isRegularFile();
        }
        assertThat(label).doesNotExist();
    }

    private static Path inodeLabel(Path database) throws IOException {
        var key = Files.readAttributes(database, "unix:dev,ino");

        return Path.of("/tmp", ".black-box-" + key.get("dev") + "-" + key.get("ino") + ".lock");
    }

    @Test
    void firstStartReservesTheMissingTargetOfASymlinkChain() throws Exception {
        Path folder = Files.createDirectory(directory.resolve("folder"));
        Path database = directory.resolve("new.db");
        Path second = Files.createSymbolicLink(folder.resolve("second"), Path.of("..", "new.db"));
        Path first = Files.createSymbolicLink(directory.resolve("first"), second);
        var warnings = new ArrayList<String>();
        try (var lock = SqliteServerLock.start("jdbc:sqlite:" + first, warnings::add)) {
            assertThat(warnings).isEmpty();
            assertThat(database).isRegularFile();
            assertThat(first).isSymbolicLink();
            assertThat(second).isSymbolicLink();
            assertThat(inodeLabel(database)).isRegularFile();
            assertThat(Path.of(database + "-server.lock")).isRegularFile();
            assertThat(Path.of(first + "-server.lock")).doesNotExist();
            lock.ready();
        }
        assertThat(inodeLabel(database)).doesNotExist();
        assertThat(Path.of(database + "-server.lock")).doesNotExist();
    }

    @Test
    void aLoopDoesNotCreateADatabaseOrALabel() throws Exception {
        Path first = Files.createSymbolicLink(directory.resolve("first"), Path.of("second"));
        Path second = Files.createSymbolicLink(directory.resolve("second"), Path.of("first"));
        var warnings = new ArrayList<String>();
        String url = "jdbc:sqlite:" + first;
        SqliteServerLock.checkCommand(url);
        try (var ignored = SqliteServerLock.start(url, warnings::add)) {
            assertThat(warnings).hasSize(1);
            assertThat(first).isSymbolicLink();
            assertThat(second).isSymbolicLink();
            assertThat(Path.of(first + "-server.lock")).doesNotExist();
        }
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
    void anUnlockedEmptyLabelCanBeReclaimedAfterACrash() throws Exception {
        Path database = Files.createFile(directory.resolve("empty.db"));
        Path label = Files.createFile(Path.of(database + "-server.lock"));
        var warnings = new ArrayList<String>();
        try (var ignored = SqliteServerLock.start("jdbc:sqlite:" + database, warnings::add)) {
            assertThat(warnings).isEmpty();
            assertThat(Files.size(label)).isPositive();
        }
        assertThat(label).doesNotExist();
    }

    @Test
    void anUnreadableLabelWarnsAboutAnotherUserAndKeepsStarting() throws Exception {
        Path database = Files.createFile(directory.resolve("example.db"));
        Path label = Files.writeString(Path.of(database + "-server.lock"), "fixture");
        var warnings = new ArrayList<String>();
        try (var channels = mockStatic(FileChannel.class, call -> {
                    if (call.getMethod().getName().equals("open") && label.equals(call.getArgument(0))) {
                        throw new AccessDeniedException(label.toString());
                    }

                    return call.callRealMethod();
                });
                var ignored = SqliteServerLock.start("jdbc:sqlite:" + database, warnings::add)) {
            assertThat(warnings).singleElement().asString().contains("another operating system user", "Run only one");
            assertThat(inodeLabel(database)).isRegularFile();
        }
        assertThat(Files.readString(label)).isEqualTo("fixture");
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
