package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;

/** The append-only part of the change log already reflected in the untrimmed clone. */
record DirtyLogSnapshot(long lastSequence, String digest) {
    static DirtyLogSnapshot capture(Connection clone) throws SQLException {
        if (!SqliteFiles.tableExists(clone, "main", TrimmedRebuildCutover.DIRTY_TABLE)) {
            return null;
        }
        long last = SqliteFiles.longValue(clone, "SELECT coalesce(max(seq), 0) FROM rebuild_dirty_rows");

        return new DirtyLogSnapshot(last, digest(clone, "main", last));
    }

    static long replayAfter(Connection target) throws SQLException {
        // An older verified rebuild has no boundary. Preserve its conservative full replay.
        if (SqliteFiles.longValue(target, """
            SELECT count(*) FROM pragma_table_info('trimmed_rebuild_state')
             WHERE name = 'snapshot_max_seq'
            """) == 0) {
            return 0;
        }
        long last = SqliteFiles.longValue(target, "SELECT snapshot_max_seq FROM trimmed_rebuild_state WHERE id=1");
        var expected =
                SqliteFiles.stringValue(target, "SELECT snapshot_log_digest FROM trimmed_rebuild_state WHERE id=1");
        if (!digest(target, "live", last).equals(expected)) {
            throw new IllegalStateException("The dirty log changed before the snapshot boundary. Refusing to swap.");
        }

        return last;
    }

    // A reset log can reuse sequence numbers. Check its prefix without retaining a second copy.
    private static String digest(Connection db, String schema, long last) throws SQLException {
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
        try (var statement = db.prepareStatement("SELECT json_array(seq, event_id, change, logged_at) FROM " + schema
                + ".rebuild_dirty_rows WHERE seq <= ? ORDER BY seq")) {
            statement.setLong(1, last);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    hash.update(rows.getBytes(1));
                }
            }
        }

        return HexFormat.of().formatHex(hash.digest());
    }
}
