package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import java.nio.file.Path;
import javax.sql.DataSource;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class SqliteCommandPayloadStoreTest extends CommandPayloadStoreContract {
    @TempDir
    Path directory;

    @Override
    DataSource createDataSource() {
        var data = new SQLiteDataSource();
        data.setUrl("jdbc:sqlite:" + directory.resolve("retention.db") + "?busy_timeout=5000&foreign_keys=on");

        return data;
    }

    @Override
    String backend() {

        return "sqlite";
    }
}
