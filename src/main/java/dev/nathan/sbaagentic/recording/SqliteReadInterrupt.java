package dev.nathan.sbaagentic.recording;

import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

/** A SQLite progress deadline cancels one query without changing the index's health. */
public final class SqliteReadInterrupt {
    private static final int MAX_CAUSE_DEPTH = 16;

    private SqliteReadInterrupt() {}

    public static boolean causedBy(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (cause instanceof SQLiteException sqlite && sqlite.getResultCode() == SQLiteErrorCode.SQLITE_INTERRUPT) {

                return true;
            }
            cause = cause.getCause();
        }

        return false;
    }
}
