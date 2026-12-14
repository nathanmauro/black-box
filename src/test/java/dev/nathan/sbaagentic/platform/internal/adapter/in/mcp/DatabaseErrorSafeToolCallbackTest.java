package dev.nathan.sbaagentic.platform.internal.adapter.in.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

class DatabaseErrorSafeToolCallbackTest {

    private static final String SQL = "SELECT e.id FROM agent_events e WHERE secret_column = ?";

    @Test
    void anInterruptedReadReturnsTheBudgetMessageWithoutSql() {
        ToolCallback tool = new DatabaseErrorSafeToolCallback(failing(sqlFailure(SQLiteErrorCode.SQLITE_INTERRUPT)));

        assertThatThrownBy(() -> tool.call("{}"))
                .hasMessage(DatabaseErrorSafeToolCallback.READ_BUDGET_MESSAGE)
                .hasNoCause();
    }

    @Test
    void anyOtherDatabaseFailureHidesItsSql() {
        ToolCallback tool = new DatabaseErrorSafeToolCallback(failing(sqlFailure(SQLiteErrorCode.SQLITE_ERROR)));

        assertThatThrownBy(() -> tool.call("{}"))
                .hasMessage(DatabaseErrorSafeToolCallback.DATABASE_MESSAGE)
                .message()
                .doesNotContain("SELECT");
    }

    @Test
    void otherFailuresAndResultsPassThrough() {
        ToolCallback ok = new DatabaseErrorSafeToolCallback(answering("{\"ok\":true}"));
        ToolCallback invalid =
                new DatabaseErrorSafeToolCallback(failing(new IllegalArgumentException("limit must be 1-50")));

        assertThat(ok.call("{}")).isEqualTo("{\"ok\":true}");
        assertThat(ok.getToolDefinition().name()).isEqualTo("probe");
        assertThatThrownBy(() -> invalid.call("{}")).hasMessage("limit must be 1-50");
    }

    private static RuntimeException sqlFailure(SQLiteErrorCode code) {
        UncategorizedSQLException jdbc =
                new UncategorizedSQLException("StatementCallback", SQL, new SQLiteException("boom", code));

        return new ToolExecutionException(definition(), jdbc);
    }

    private static ToolDefinition definition() {
        return ToolDefinition.builder()
                .name("probe")
                .description("probe")
                .inputSchema("{}")
                .build();
    }

    private static ToolCallback failing(RuntimeException failure) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition();
            }

            @Override
            public String call(String toolInput) {
                throw failure;
            }
        };
    }

    private static ToolCallback answering(String result) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition();
            }

            @Override
            public String call(String toolInput) {
                return result;
            }
        };
    }
}
