package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** SQLite file addresses and offline JDBC operations that run without Spring. */
final class SqliteFiles {

    private SqliteFiles() {}

    static Path configuredFile(String url) {
        try {
            if (!url.startsWith("jdbc:sqlite:")) {
                throw new IllegalArgumentException();
            }
            String file = url.substring("jdbc:sqlite:".length()).split("[?]", 2)[0];
            if (file.startsWith("file:")) {
                URI uri = URI.create(file.replace(" ", "%20"));
                String authority = uri.getRawAuthority();
                if (uri.getFragment() != null
                        || (authority != null && !"localhost".equalsIgnoreCase(authority))) {
                    throw new IllegalArgumentException();
                }
                file = uri.isOpaque() ? uri.getSchemeSpecificPart() : uri.getPath();
            }
            if (file == null || file.isBlank()) {
                throw new IllegalArgumentException();
            }

            return Path.of(file);
        } catch (IllegalArgumentException invalid) {
            // Do not print the address or its query parameters in maintenance logs.
            throw new IllegalArgumentException(
                    "Cannot parse the configured SQLite database address. Check the datasource URL.");
        }
    }

    /** A snapshot opened with no locks at all: valid only for a file nothing writes to. */
    static Connection openImmutable(Path file) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:file:" + file.toAbsolutePath() + "?mode=ro&immutable=1");
    }

    static Connection openWritable(Path file) throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try (Statement setup = connection.createStatement()) {
            setup.execute("PRAGMA busy_timeout = 5000");
        }

        return connection;
    }

    /** An APFS clone when the volume supports it ({@code cp -c}), else a byte copy. */
    static void cloneFile(Path source, Path target) throws IOException {
        // The private directory protects a clone even if cp initially preserves a wider mode.
        copy(source, target);
        if (Files.getFileStore(target).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
    }

    private static void copy(Path source, Path target) throws IOException {
        Process clone = null;
        try {
            clone = new ProcessBuilder("cp", "-c", source.toAbsolutePath().toString(), target.toAbsolutePath().toString())
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (clone.waitFor(10, TimeUnit.MINUTES) && clone.exitValue() == 0 && Files.exists(target)) {
                return;
            }
            clone.destroyForcibly().waitFor();
        } catch (IOException noCp) {
            // Fall through to a plain copy.
        } catch (InterruptedException interrupted) {
            if (clone != null) {
                clone.destroyForcibly().onExit().join();
            }
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while cloning " + source, interrupted);
        }
        Files.deleteIfExists(target);
        Files.copy(source, target);
    }

    static long longValue(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        }
    }

    static String stringValue(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    static List<String> strings(Connection connection, String sql, Object... parameters) throws SQLException {
        List<String> values = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    values.add(rows.getString(1));
                }
            }
        }

        return values;
    }

    static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    static boolean tableExists(Connection connection, String schema, String table) throws SQLException {
        return longValue(
                        connection,
                        "SELECT count(*) FROM " + schema + ".sqlite_master WHERE type = 'table' AND name = ?",
                        table)
                > 0;
    }

    static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static void bind(PreparedStatement statement, Object... parameters) throws SQLException {
        for (int index = 0; index < parameters.length; index++) {
            statement.setObject(index + 1, parameters[index]);
        }
    }
}
