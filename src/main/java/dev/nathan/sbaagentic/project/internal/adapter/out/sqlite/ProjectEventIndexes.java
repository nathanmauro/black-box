package dev.nathan.sbaagentic.project.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.query.SqlInstant;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Access paths for typed recall, continuity diagnostics and project activity. */
@Component
@DependsOnDatabaseInitialization
@DependsOn("recordingSqlStore")
class ProjectEventIndexes {
    // Leave room in a PostgreSQL B-tree entry even with four-byte characters.
    // Longer paths use the unrestricted project hash index.
    static final int MAX_INDEXED_CHARACTERS = 512;
    static final String SHORT_PATH = "char_length(project_key) <= " + MAX_INDEXED_CHARACTERS;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ProjectSqlDialect dialect;

    ProjectEventIndexes(
            JdbcTemplate jdbc,
            PlatformTransactionManager manager,
            @Value("${sba.storage.backend:sqlite}") String backend) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.dialect = ProjectSqlDialect.from(backend);
    }

    @PostConstruct
    void initialize() {
        if (dialect == ProjectSqlDialect.POSTGRES) {
            String storyline =
                    dialect.predicate(ProjectRepository.STORYLINE_PREDICATE).replace("e.", "");
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_agent_events_project_storyline_v1"
                    + " ON agent_events(project_key) WHERE " + SHORT_PATH + " AND " + storyline);

            return;
        }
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
