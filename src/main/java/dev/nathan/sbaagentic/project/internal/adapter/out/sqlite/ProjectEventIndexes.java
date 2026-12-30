package dev.nathan.sbaagentic.project.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.query.SqlInstant;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** SQLite access paths for typed recall, continuity diagnostics and project milestones. */
@Component
@DependsOnDatabaseInitialization
@DependsOn("recordingSqlStore")
@ConditionalOnProperty(name = "sba.storage.backend", havingValue = "sqlite", matchIfMissing = true)
class ProjectEventIndexes {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    ProjectEventIndexes(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
    }

    @PostConstruct
    void initialize() {
        transactions.executeWithoutResult(status -> {
            create(
                    "idx_agent_events_type_chronology_v1",
                    "(event_type, " + SqlInstant.column("observed_at", false).indexColumns() + ")");
            // Replace the early LIKE-based index under the driver's default LIKE implementation.
            jdbc.execute("DROP INDEX IF EXISTS idx_agent_events_session_milestone_v1");
            create(
                    "idx_agent_events_session_milestone_v2",
                    "(session_id) WHERE " + ProjectSqlDialect.INDEXED_MILESTONES.replace("e.", ""));
            create(
                    "idx_agent_events_project_milestone",
                    "(project_key) WHERE " + ProjectSqlDialect.INDEXED_MILESTONES.replace("e.", ""));
        });
    }

    private void create(String name, String definition) {
        boolean exists = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE type = 'index' AND name = ?)", Boolean.class, name));
        if (!exists) {
            jdbc.execute("CREATE INDEX " + name + " ON agent_events " + definition);
            jdbc.execute("ANALYZE " + name);
        }
    }
}
