package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Keep reader leases query-only, including after borrowers change connection-local pragmas. */
final class SqliteReaderPool extends HikariDataSource {

    @Override
    public Connection getConnection() throws SQLException {
        Connection connection = super.getConnection();
        try (Statement setup = connection.createStatement()) {
            setup.execute("PRAGMA query_only=ON");

            return connection;
        } catch (SQLException failure) {
            evictConnection(connection);
            connection.close();
            throw failure;
        }
    }
}
