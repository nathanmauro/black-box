package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Reserve both the name SQLite uses for its WAL (even across replacement) and the file
 * itself (even through a hard link in another directory). Never lock the database with
 * FileChannel. On POSIX, closing another descriptor for it can release the process's locks.
 */
public final class SqliteServerLock implements AutoCloseable {
    private static final String PREFIX = "Black Box PID ";
    private static final long WAIT_NANOS = Duration.ofSeconds(2).toNanos();
    private final List<Claim> claims = new ArrayList<>();
    private final Consumer<String> warning;
    private ScheduledExecutorService renewal;
    private Claim inode;
    private boolean unavailable;
    private boolean accessDenied;
    private boolean warned;

    private SqliteServerLock(Consumer<String> warning) {
        this.warning = warning;
    }

    private record Location(Path file, boolean create) {}

    private static Location location(String url) {
        if (!url.startsWith("jdbc:sqlite:")) {
            return null;
        }
        String[] address = url.substring("jdbc:sqlite:".length()).trim().split("[?]", 2);
        String name = address[0];
        List<String> options =
                name.startsWith("file:") && address.length == 2 ? List.of(address[1].split("&")) : List.of();
        if (name.isEmpty()
                || name.equals(":memory:")
                || name.equals("file::memory:")
                || options.contains("mode=memory")) {
            return null;
        }
        boolean create =
                !options.contains("mode=ro") && !options.contains("mode=rw") && !options.contains("immutable=1");

        return new Location(SqliteFiles.configuredFile(url.trim()), create);
    }

    public static SqliteServerLock start(String url, Consumer<String> warning) {
        Location database;
        try {
            database = location(url);
        } catch (IllegalArgumentException unsupported) {
            warning.accept("Cannot identify the SQLite file. Run only one Black Box server.");

            return new SqliteServerLock(warning);
        }

        return database == null ? new SqliteServerLock(warning) : reserve(database.file(), database.create(), warning);
    }

    // Local commands run the same schema setup as the server. Probe both reservations
    // before opening SQLite, without creating or reclaiming a label.
    public static void checkCommand(String url) {
        long deadline = System.nanoTime() + WAIT_NANOS;
        while (true) {
            try {
                probeCommand(url);

                return;
            } catch (Busy busy) {
                waitForRelease(deadline, busy);
            }
        }
    }

    private static void probeCommand(String url) {
        try {
            Location database = location(url);
            if (database == null) {
                return;
            }
            Path file = databasePath(database.file());
            checkCommandLabel(nameLock(file), file);
            if (Files.exists(file)) {
                checkCommandLabel(inodeLock(Files.readAttributes(file, "unix:dev,ino")), file);
            }
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException unavailable) {
            // The server warns when the filesystem cannot support the guard.
        }
    }

    private static void checkCommandLabel(Path path, Path file) {
        try {
            checkOwner(path, file, true);
        } catch (IOException | UnsupportedOperationException unavailable) {
            // A missing or unusable path label does not rule out a working inode lock.
        }
    }

    public synchronized void ready() {
        for (Claim claim : claims) {
            try {
                claim.startup().release();
            } catch (IOException failure) {
                System.err.println(
                        "Cannot release the SQLite startup lock. Stop the server before running local commands.");
            }
        }
    }

    static SqliteServerLock reserve(Path database, boolean create, Consumer<String> warning) {
        long deadline = System.nanoTime() + WAIT_NANOS;
        while (true) {
            SqliteServerLock lock = new SqliteServerLock(warning);
            try {
                lock.acquire(database, create);
                lock.keepFresh();
                if (lock.unavailable) {
                    lock.warnUnavailable(database);
                }

                return lock;
            } catch (Busy busy) {
                lock.close();
                waitForRelease(deadline, busy);
            } catch (IOException | UnsupportedOperationException unavailable) {
                lock.accessDenied |= unavailable instanceof AccessDeniedException;
                lock.warnUnavailable(database);

                return lock;
            } catch (RuntimeException failure) {
                lock.close();
                throw failure;
            }
        }
    }

    private static void waitForRelease(long deadline, Busy busy) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw busy;
        }
        try {
            TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw busy;
        }
    }

    private void warnUnavailable(Path database) {
        String reason = accessDenied ? " A server running as another operating system user may hold the file." : "";
        warning.accept("Cannot fully lock " + database + "." + reason + " Run only one Black Box server.");
    }

    private static Path nameLock(Path file) {
        return file.resolveSibling(file.getFileName() + "-server.lock");
    }

    private static Path inodeLock(Map<String, Object> key) {
        return Path.of("/tmp", ".black-box-" + key.get("dev") + "-" + key.get("ino") + ".lock");
    }

    // Canonicalizing a dangling link can leave its own name in place. Follow the final
    // component explicitly so first creation and all later opens reserve the same file.
    private static Path databasePath(Path database) throws IOException {
        Path path = database.toAbsolutePath();
        for (int depth = 0; depth <= 40; depth++) {
            Path parent = path.getParent();
            if (parent == null) {
                throw new IOException("Expected a database file");
            }
            path = parent.toRealPath().resolve(path.getFileName());
            if (!Files.isSymbolicLink(path)) {
                return Files.notExists(path) ? path : path.toRealPath();
            }
            path = path.resolveSibling(Files.readSymbolicLink(path));
        }

        throw new FileSystemLoopException(database.toString());
    }

    private void acquire(Path database, boolean create) throws IOException {
        Path file = databasePath(database);
        Path name = nameLock(file);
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
        inode = take(inodeLock(key), file);
        if (!nameFirst) {
            take(name, file);
        }
        if (!key.equals(Files.readAttributes(database, "unix:dev,ino"))) {
            throw new Busy(file, "a database replacement");
        }
    }

    private Claim take(Path path, Path database) {
        try {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                checkOwner(path, database, false);
            }
            Claim claim = publish(path, true);
            claims.add(claim);

            return claim;
        } catch (FileAlreadyExistsException race) {
            throw new Busy(database, "another Black Box process");
        } catch (IOException | UnsupportedOperationException unsupported) {
            // Keep whichever lock the volume supports and warn just once.
            unavailable = true;
            accessDenied |= unsupported instanceof AccessDeniedException;

            return null;
        }
    }

    // Publish a complete, already locked label. Never overwrite an existing file.
    private static Claim publish(Path path, boolean starting) throws IOException {
        Path label = Files.createTempFile(path.getParent(), ".black-box-", ".tmp");
        try {
            Files.writeString(label, PREFIX + ProcessHandle.current().pid(), LinkOption.NOFOLLOW_LINKS);
            FileChannel channel = FileChannel.open(label, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                // Byte zero excludes servers for the whole run. Byte one also
                // excludes local commands until startup or cutover completes.
                var startup = channel.tryLock(1, 1, false);
                if (startup == null || channel.tryLock(0, 1, false) == null) {
                    throw new IOException("Cannot reserve a new lock file");
                }
                if (!starting) {
                    startup.release();
                }
                var claim = new Claim(path, channel, fileKey(label), startup);
                Files.createLink(path, label);

                return claim;
            } catch (IOException | RuntimeException failure) {
                channel.close();
                throw failure;
            }
        } finally {
            Files.deleteIfExists(label);
        }
    }

    private void keepFresh() {
        if (inode == null) {
            return;
        }
        renewal = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("sqlite-lock-renewal").factory());
        renewal.scheduleWithFixedDelay(this::refresh, 30, 30, TimeUnit.MINUTES);
    }

    // Serialize with ready and close so replacement never reinstates the startup lock
    // or publishes a new reservation after the server has stopped.
    synchronized void refresh() {
        if (inode == null) {
            return;
        }
        try {
            renewInode();
        } catch (IOException | UnsupportedOperationException failure) {
            if (!warned) {
                warned = true;
                warning.accept("Cannot renew SQLite lock " + inode.path()
                        + ". Check whether another server has claimed the file.");
            }
        }
    }

    private void renewInode() throws IOException {
        Claim current = inode;
        try {
            if (!current.key().equals(fileKey(current.path()))) {
                throw new FileAlreadyExistsException(current.path().toString());
            }
            // Touch through the held descriptor. Closing a second one can drop our POSIX locks.
            current.channel().write(ByteBuffer.wrap(new byte[] {'B'}), 0);
        } catch (NoSuchFileException removed) {
            Claim replacement = publish(current.path(), current.startup().isValid());
            claims.set(claims.indexOf(current), replacement);
            inode = replacement;
            current.channel().close();
        }
    }

    private static void checkOwner(Path path, Path database, boolean command) throws IOException {
        try {
            Object key = fileKey(path);
            try (var channel = FileChannel.open(
                    path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                var lock = command ? channel.tryLock(1, 1, true) : channel.tryLock();
                if (command && lock != null) {
                    return;
                }
                ByteBuffer data = ByteBuffer.allocate(48);
                channel.read(data);
                String label = StandardCharsets.US_ASCII.decode(data.flip()).toString();
                boolean recognized = label.matches(PREFIX + "[0-9]+");
                if (lock == null) {
                    throw new Busy(database, recognized ? label : "another Black Box process", command);
                }
                // A crash can leave an empty label. We already own its exclusive OS lock.
                if (!recognized && channel.size() != 0) {
                    throw new IOException("Unrecognized lock file");
                }
                // Reclaim only the same inode we locked.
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
            this(file, holder, false);
        }

        private Busy(Path file, String holder, boolean command) {
            super("Black Box: " + file + " is in use by " + holder
                    + (command
                            ? ". Retry after startup or cutover finishes. Stop older servers before upgrading."
                            : ". Retry after it closes or set SBA_DATASOURCE_URL to a different file."));
        }
    }

    private record Claim(Path path, FileChannel channel, Object key, FileLock startup) {}

    @Override
    public synchronized void close() {
        if (renewal != null) {
            renewal.shutdownNow();
            renewal = null;
        }
        inode = null;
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
