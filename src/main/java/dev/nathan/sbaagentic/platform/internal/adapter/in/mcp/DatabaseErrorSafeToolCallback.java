package dev.nathan.sbaagentic.platform.internal.adapter.in.mcp;

import dev.nathan.sbaagentic.recording.SqliteReadInterrupt;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.dao.DataAccessException;

/**
 * Keeps database failures out of MCP tool errors. The MCP server returns an exception's message to
 * the caller, and Spring's JDBC exceptions embed the full SQL statement, so a read interrupted by
 * the 2 s budget reached agents as raw SQL. HTTP already maps these to clean error bodies.
 */
final class DatabaseErrorSafeToolCallback implements ToolCallback {

    static final String READ_BUDGET_MESSAGE =
            "The database read exceeded its time budget. Retry shortly, or narrow the query with filters.";
    static final String DATABASE_MESSAGE = "The recorder could not read its database for this request.";

    private final ToolCallback delegate;

    DatabaseErrorSafeToolCallback(ToolCallback delegate) {
        this.delegate = delegate;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        try {
            return delegate.call(toolInput);
        } catch (RuntimeException failure) {
            throw safe(failure);
        }
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        try {
            return delegate.call(toolInput, toolContext);
        } catch (RuntimeException failure) {
            throw safe(failure);
        }
    }

    static RuntimeException safe(RuntimeException failure) {
        if (SqliteReadInterrupt.causedBy(failure)) {
            return new IllegalStateException(READ_BUDGET_MESSAGE);
        }
        if (hasDataAccessCause(failure)) {
            return new IllegalStateException(DATABASE_MESSAGE);
        }

        return failure;
    }

    private static boolean hasDataAccessCause(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 16; depth++) {
            if (cause instanceof DataAccessException || cause instanceof java.sql.SQLException) {
                return true;
            }
            cause = cause.getCause();
        }

        return false;
    }
}
