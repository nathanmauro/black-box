package dev.nathan.sbaagentic.project.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.project.ProjectAlias;
import dev.nathan.sbaagentic.project.internal.application.port.ProjectAliasStore;
import jakarta.annotation.PostConstruct;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@DependsOnDatabaseInitialization
public class ProjectAliasRepository implements ProjectAliasStore {

    private static final String NORMALIZED_SCOPE_SQL = """
        CASE
          WHEN cwd IS NULL OR trim(cwd) = '' THEN '__no_project__'
          WHEN rtrim(trim(cwd), '/') = '' THEN '/'
          ELSE rtrim(trim(cwd), '/')
        END
        """;

    private final JdbcTemplate jdbcTemplate;

    public ProjectAliasRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    void initializeRevision() {
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS project_alias_state (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                revision BIGINT NOT NULL
            )
            """);
        jdbcTemplate.update("INSERT INTO project_alias_state (id, revision) VALUES (1, 0) ON CONFLICT (id) DO NOTHING");
    }

    public long revision() {

        return jdbcTemplate.queryForObject("SELECT revision FROM project_alias_state WHERE id = 1", Long.class);
    }

    @Transactional
    public <T> T mutate(Supplier<T> operation) {
        // The singleton row locks before validation. Its new revision becomes visible with the aliases.
        if (jdbcTemplate.update("UPDATE project_alias_state SET revision = revision + 1 WHERE id = 1") != 1) {
            throw new IllegalStateException("Missing project alias state");
        }

        return operation.get();
    }

    public List<ProjectAlias> findAll() {

        return jdbcTemplate.query("""
            SELECT id, alias_key, canonical_key, source, created_at
              FROM project_aliases
             ORDER BY created_at ASC, alias_key ASC
            """, this::mapAlias);
    }

    public Optional<ProjectAlias> findByAliasKey(String aliasKey) {

        return jdbcTemplate.query("""
            SELECT id, alias_key, canonical_key, source, created_at
              FROM project_aliases
             WHERE alias_key = ?
            """, this::mapAlias, aliasKey).stream().findFirst();
    }

    public Optional<ProjectAlias> insert(
            String id, String aliasKey, String canonicalKey, String source, Instant createdAt) {
        int inserted = jdbcTemplate.update("""
            INSERT INTO project_aliases (id, alias_key, canonical_key, source, created_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (alias_key) DO NOTHING
            """, id, aliasKey, canonicalKey, source, createdAt.toString());

        return inserted == 0
                ? Optional.empty()
                : Optional.of(new ProjectAlias(id, aliasKey, canonicalKey, source, createdAt));
    }

    public int delete(String aliasKey) {

        return jdbcTemplate.update("DELETE FROM project_aliases WHERE alias_key = ?", aliasKey);
    }

    public List<String> distinctObservedScopes() {

        return jdbcTemplate.queryForList("""
            SELECT DISTINCT %s AS scope
              FROM agent_sessions
             ORDER BY scope ASC
            """.formatted(NORMALIZED_SCOPE_SQL), String.class);
    }

    private ProjectAlias mapAlias(ResultSet rs, int rowNum) throws SQLException {

        return new ProjectAlias(
                rs.getString("id"),
                rs.getString("alias_key"),
                rs.getString("canonical_key"),
                rs.getString("source"),
                Instant.parse(rs.getString("created_at")));
    }
}
