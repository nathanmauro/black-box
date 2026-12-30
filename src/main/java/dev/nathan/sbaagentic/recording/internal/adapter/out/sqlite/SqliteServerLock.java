package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Reserve both the name SQLite uses for its WAL (even across replacement) and the file
 * itself (even through a hard link in another directory). Never lock the database with
 * FileChannel. On POSIX, closing another descriptor for it can release the process's locks.
 */
public final class SqliteServerLock implements AutoCloseable {
    private static final String PREFIX = "Black Box PID ";
    private final List<Claim> claims = new ArrayList<>();
    private boolean unavailable;

    private SqliteServerLock() {}

    public static SqliteServerLock start(String url, Consumer<String> warning) {
        if (!url.startsWith("jdbc:sqlite:")) {
            return new SqliteServerLock();
        }
        String[] address = url.substring("jdbc:sqlite:".length()).trim().split("[?]", 2);
        String name = address[0];
        List<String> options =
                name.startsWith("file:") && address.length == 2 ? List.of(address[1].split("&")) : List.of();
        if (name.isEmpty()
                || name.equals(":memory:")
                || name.equals("file::memory:")
                || options.contains("mode=memory")) {
            return new SqliteServerLock();
        }
        Path database;
        try {
            database = SqliteFiles.configuredFile(url.trim());
        } catch (IllegalArgumentException unsupported) {
            warning.accept("Cannot identify the SQLite file. Run only one Black Box server.");

            return new SqliteServerLock();
        }
        boolean create =
                !options.contains("mode=ro") && !options.contains("mode=rw") && !options.contains("immutable=1");

        return reserve(database, create, warning);
    }

    static SqliteServerLock reserve(Path database, boolean create, Consumer<String> warning) {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (true) {
            SqliteServerLock lock = new SqliteServerLock();
            try {
                lock.acquire(database, create);
                if (lock.unavailable) {
                    warning.accept("Cannot fully lock " + database + ". Run only one Black Box server.");
                }

                return lock;
            } catch (Busy busy) {
                lock.close();
                if (System.nanoTime() >= deadline) {
                    throw busy;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw busy;
                }
            } catch (IOException | UnsupportedOperationException unavailable) {
                warning.accept("Cannot lock " + database + ". Run only one Black Box server.");

                return lock;
            } catch (RuntimeException failure) {
                lock.close();
                throw failure;
            }
        }
    }

    private void acquire(Path database, boolean create) throws IOException {
        Path file = database.toFile().getCanonicalFile().toPath();
        Path name = file.resolveSibling(file.getFileName() + "-server.lock");
        boolean missing = Files.notExists(file);
        if (missing && !create) {
            return;
        }
        // Check an existing holder before creating even a temporary label for an alias.
        boolean nameFirst = missing || Files.exists(name, LinkOption.NOFOLLOW_LINKS);
        if (nameFirst) {
            take(name, file);
        }
        if (missing) {
            SqlitePoolConfiguration.createPrivately(file);
        }

        // A service and a shell may have different homes and JVM temporary directories.
        var key = Files.readAttributes(file, "unix:dev,ino");
        take(Path.of("/tmp", ".black-box-" + key.get("dev") + "-" + key.get("ino") + ".lock"), file);
        if (!nameFirst) {
            take(name, file);
        }
        if (!key.equals(Files.readAttributes(database, "unix:dev,ino"))) {
            throw new Busy(file, "a database replacement");
        }
    }

    // Publish a complete, already locked label. Never overwrite an existing file.
    private void take(Path path, Path database) {
        try {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                checkOwner(path, database);
            }
            Path label = Files.createTempFile(path.getParent(), ".black-box-", ".tmp");
            try {
                Files.writeString(label, PREFIX + ProcessHandle.current().pid(), LinkOption.NOFOLLOW_LINKS);
                FileChannel channel = FileChannel.open(label, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                try {
                    if (channel.tryLock() == null) {
                        throw new IOException("Cannot reserve a new lock file");
                    }
                    var claim = new Claim(path, channel, fileKey(label));
                    Files.createLink(path, label);
                    claims.add(claim);
                } catch (IOException | RuntimeException failure) {
                    channel.close();
                    throw failure;
                }
            } finally {
                Files.deleteIfExists(label);
            }
        } catch (FileAlreadyExistsException race) {
            throw new Busy(database, "another Black Box process");
        } catch (IOException | UnsupportedOperationException unsupported) {
            // Keep whichever lock the volume supports and warn just once.
            unavailable = true;
        }
    }

    private static void checkOwner(Path path, Path database) throws IOException {
        try {
            Object key = fileKey(path);
            try (var channel = FileChannel.open(
                    path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                var lock = channel.tryLock();
                ByteBuffer data = ByteBuffer.allocate(48);
                channel.read(data);
                String label = StandardCharsets.US_ASCII.decode(data.flip()).toString();
                boolean recognized = label.matches(PREFIX + "[0-9]+");
                if (lock == null) {
                    throw new Busy(database, recognized ? label : "another Black Box process");
                }
                if (!recognized) {
                    throw new IOException("Unrecognized lock file");
                }
                // A crash can leave a label. Reclaim it only under the OS lock on the same inode.
                if (key.equals(fileKey(path))) {
                    Files.delete(path);
                }
            }
        } catch (NoSuchFileException released) {
            // The previous holder finished while we were checking.
        }
    }

    private static Object fileKey(Path path) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.fileKey() == null) {
            throw new IOException("Not a regular lock file");
        }

        return attrs.fileKey();
    }

    public static final class Busy extends IllegalStateException {
        private Busy(Path file, String holder) {
            super("Black Box: " + file + " is in use by " + holder
                    + ". Retry after it closes or set SBA_DATASOURCE_URL to a different file.");
        }
    }

    private record Claim(Path path, FileChannel channel, Object key) {}

    @Override
    public void close() {
        for (Claim claim : claims.reversed()) {
            try (var channel = claim.channel()) {
                if (claim.key().equals(fileKey(claim.path()))) {
                    Files.delete(claim.path());
                }
            } catch (IOException ignored) {
                // Closing the channel releases ownership even if the label remains.
            }
        }
        claims.clear();
    }
}
