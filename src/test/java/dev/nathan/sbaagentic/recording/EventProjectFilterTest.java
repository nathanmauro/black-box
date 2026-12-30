package dev.nathan.sbaagentic.recording;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nathan.sbaagentic.query.EventQuery;
import dev.nathan.sbaagentic.query.SqlInstant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class EventProjectFilterTest {
    @Test
    void eachExactPageCanSeekDirectlyToTheProjectInTimeOrder() {
        try (var source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true)) {
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("CREATE TABLE agent_events (id TEXT PRIMARY KEY, project_key TEXT, observed_at TEXT)");
            jdbc.execute("CREATE INDEX by_project ON agent_events(project_key, "
                    + SqlInstant.column("observed_at", false).indexColumns() + ")");
            var query = new StringBuilder("EXPLAIN QUERY PLAN SELECT e.id FROM agent_events e WHERE 1=1");
            var args = new ArrayList<>();
            EventProjectFilter.append(query, args, EventQuery.parse("project_exact:/fixture///"), List.of(), false);
            query.append(" ORDER BY ")
                    .append(SqlInstant.column("e.observed_at", false).descending("e.id"))
                    .append(" LIMIT 50");
            assertThat(args).containsExactly("/fixture");
            assertThat(jdbc.query(query.toString(), (rs, row) -> rs.getString("detail"), args.toArray()))
                    .singleElement()
                    .asString()
                    .contains("SEARCH e USING INDEX by_project (project_key=?)");
        }
    }
}
