package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.memory.internal.application.OpenTentacleLimit;
import dev.nathan.sbaagentic.memory.internal.application.ReportedBroadcastActor;
import dev.nathan.sbaagentic.memory.internal.application.port.BroadcastStore;
import dev.nathan.sbaagentic.memory.internal.domain.BroadcastKind;
import jakarta.annotation.PostConstruct;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * JDBC adapter for {@code project_broadcasts}. The SQL is shared by SQLite and PostgreSQL: both
 * accept an upsert whose conflict target names the partial unique index over uncleared rows.
 */
@Repository
@DependsOnDatabaseInitialization
public class BroadcastSqlStore implements BroadcastStore {

    /** Fixed width keeps text order equal to time order, which the expiry predicates rely on. */
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private static final String COLUMNS = """
        id, project_scope, broadcast_key, kind, message, severity, source, client_session_id,
        created_at, updated_at, expires_at, ttl_explicit, follow_up_at, cleared_at, cleared_by, clear_reason
        """;

    private static final String TENTACLE = "tentacle";

    private final JdbcTemplate jdbc;
    private final boolean postgres;

    public BroadcastSqlStore(JdbcTemplate jdbc, @Value("${sba.storage.backend:sqlite}") String backend) {
        this.jdbc = jdbc;
        this.postgres = "postgres".equals(backend);
    }

    @PostConstruct
    void indexEstablishedKeys() {
        // The open-key uniqueness index excludes cleared versions that identify a historical alias.
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_project_broadcasts_key_history "
                + "ON project_broadcasts (broadcast_key, project_scope)");
    }

    @Override
    public String scopeForKey(List<String> scopes, String requested, String key) {
        String canonical = scopes.getFirst();
        if (scopes.size() == 1) {
            return canonical;
        }
        // Including cleared history makes repeated clears address the same key after a project merge.
        List<String> args = new ArrayList<>(scopes);
        Collections.addAll(args, key, requested, canonical);
        String sql = "SELECT project_scope FROM project_broadcasts WHERE project_scope IN ("
                + placeholders(scopes.size()) + ") AND broadcast_key = ? "
                + "ORDER BY CASE project_scope WHEN ? THEN 0 WHEN ? THEN 1 ELSE 2 END, project_scope LIMIT 1";

        return jdbc.queryForList(sql, String.class, args.toArray()).stream()
                .findFirst()
                .orElse(canonical);
    }

    @Override
    public StoredBroadcast upsert(StoredBroadcast candidate, List<String> scopeGroup, ReportedBroadcastActor opener) {
        // SQLite's capture transaction already owns its writer. PostgreSQL otherwise permits
        // concurrent inserts for different keys, even when both see only six existing threads.
        if (postgres) {
            jdbc.query(
                    "SELECT pg_advisory_xact_lock(hashtext('blackbox/broadcasts'), hashtext(?))",
                    rs -> null,
                    scopeGroup.getFirst());
        }
        if (TENTACLE.equals(candidate.kind())) {
            checkOpenSlots(candidate, scopeGroup);
        }
        Instant version = candidate.updatedAt();
        // More than one agent may refresh the same key in a single millisecond. A review
        // timestamp must never identify two different versions of that row.
        while (writeIfNewer(candidate, version, opener) == 0) {
            version = openRow(candidate.projectScope(), candidate.key())
                    .map(row -> row.updatedAt().plusMillis(1))
                    .orElse(candidate.updatedAt());
        }

        return openRow(candidate.projectScope(), candidate.key())
                .orElseThrow(() -> new IllegalStateException("Broadcast upsert left no open row."));
    }

    private void checkOpenSlots(StoredBroadcast candidate, List<String> scopes) {
        String kindSql = "SELECT kind FROM project_broadcasts WHERE project_scope = ? "
                + "AND broadcast_key = ? AND cleared_at IS NULL" + (postgres ? " FOR UPDATE" : "");
        var existing = jdbc.queryForList(kindSql, String.class, candidate.projectScope(), candidate.key());
        if (existing.contains(TENTACLE)) {
            return;
        }
        String sql = "SELECT broadcast_key, id, project_scope FROM project_broadcasts WHERE project_scope IN ("
                + placeholders(scopes.size()) + ") AND kind = 'tentacle' AND cleared_at IS NULL "
                + "ORDER BY created_at, broadcast_key, project_scope, id LIMIT ?";
        List<Object> args = new ArrayList<>(scopes);
        args.add(OpenTentacleLimit.MAX_OPEN);
        var open = jdbc.query(
                sql,
                (rs, i) -> new OpenTentacleLimit.Existing(rs.getString(1), rs.getString(2), rs.getString(3)),
                args.toArray());
        if (open.size() == OpenTentacleLimit.MAX_OPEN) {
            throw new OpenTentacleLimit(open.subList(0, 3));
        }
    }

    private int writeIfNewer(StoredBroadcast candidate, Instant version, ReportedBroadcastActor opener) {
        Instant expiry = candidate.expiresAt() == null
                ? null
                : version.plus(Duration.between(candidate.updatedAt(), candidate.expiresAt()));

        return jdbc.update(
                """
                INSERT INTO project_broadcasts (
                    id, project_scope, broadcast_key, kind, message, severity, source,
                    client_session_id, created_at, updated_at, expires_at, ttl_explicit, follow_up_at,
                    opening_source, opening_client_session_id
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (project_scope, broadcast_key) WHERE cleared_at IS NULL DO UPDATE SET
                    kind = excluded.kind,
                    message = excluded.message,
                    severity = excluded.severity,
                    source = excluded.source,
                    client_session_id = excluded.client_session_id,
                    updated_at = excluded.updated_at,
                    expires_at = excluded.expires_at,
                    ttl_explicit = excluded.ttl_explicit,
                    follow_up_at = excluded.follow_up_at
                WHERE project_broadcasts.updated_at < excluded.updated_at
                """,
                candidate.id(),
                candidate.projectScope(),
                candidate.key(),
                candidate.kind(),
                candidate.message(),
                candidate.severity(),
                candidate.source(),
                candidate.clientSessionId(),
                format(candidate.createdAt()),
                format(version),
                format(expiry),
                candidate.ttlExplicit(),
                format(candidate.followUpAt()),
                opener.source(),
                opener.clientSessionId());
    }

    @Override
    public Optional<StoredBroadcast> clear(
            String projectScope, String key, Instant clearedAt, ReportedBroadcastActor actor, String reason) {
        Optional<StoredBroadcast> open = openRow(projectScope, key);
        if (open.isEmpty()) {
            return Optional.empty();
        }

        // Matching on id as well as cleared_at makes a concurrent clear a no-op, not a double write.
        int updated = jdbc.update(
                """
                UPDATE project_broadcasts
                   SET cleared_at = CASE WHEN updated_at > ? THEN updated_at ELSE ? END,
                       cleared_by = ?, clear_reason = ?, clearing_source = ?,
                       clearing_client_session_id = ?, closure_method = 'requested'
                 WHERE id = ? AND cleared_at IS NULL
                """,
                format(clearedAt),
                format(clearedAt),
                actor.legacyLabel(),
                reason,
                actor.source(),
                actor.clientSessionId(),
                open.get().id());
        if (updated == 0) {
            return Optional.empty();
        }

        return byId(open.get().id());
    }

    @Override
    public Optional<StoredBroadcast> latestCleared(String projectScope, String key) {
        List<StoredBroadcast> rows = jdbc.query("SELECT " + COLUMNS + """
              FROM project_broadcasts
             WHERE project_scope = ? AND broadcast_key = ? AND cleared_at IS NOT NULL
             ORDER BY cleared_at DESC, id DESC
             LIMIT 1
            """, ROW, projectScope, key);

        return rows.stream().findFirst();
    }

    @Override
    @Transactional(readOnly = true)
    public BroadcastPage find(
            Collection<String> projectScopes,
            String kind,
            Visibility visibility,
            Instant now,
            Instant threshold,
            int limit) {
        if (projectScopes != null && projectScopes.isEmpty()) {
            return new BroadcastPage(List.of(), 0);
        }
        List<String> predicates = new ArrayList<>();
        List<Object> args = new ArrayList<>();

        if (projectScopes != null) {
            predicates.add("project_scope IN (" + placeholders(projectScopes.size()) + ")");
            args.addAll(projectScopes);
        }
        if (kind != null) {
            predicates.add("kind = ?");
            args.add(kind);
        }
        if (visibility == Visibility.OPEN || visibility == Visibility.ACTIVE) {
            // Apply the cap to legacy sticky/long rows before ordering, counting or limiting.
            predicates.add("(kind <> 'hazard' OR updated_at > ?)");
            args.add(format(now.minus(BroadcastKind.HAZARD_ATTESTATION_WINDOW)));
        }
        switch (visibility) {
            case ACTIVE -> {
                predicates.add("""
                    cleared_at IS NULL AND (expires_at IS NULL OR expires_at > ?)
                    AND (kind <> 'tentacle' OR ((follow_up_at IS NULL OR follow_up_at > ?)
                         AND (follow_up_at IS NOT NULL OR expires_at IS NOT NULL
                              OR COALESCE(ttl_explicit, FALSE) OR updated_at > ?)))
                    """);
                args.add(format(now));
                args.add(format(now));
                args.add(format(threshold));
            }
            case OPEN -> {
                predicates.add("cleared_at IS NULL AND (expires_at IS NULL OR expires_at > ? OR kind = ?)");
                args.add(format(now));
                args.add(TENTACLE);
            }
            case UPCOMING -> {
                predicates.add("""
                        kind = 'tentacle' AND cleared_at IS NULL AND (expires_at IS NULL OR expires_at > ?)
                        AND follow_up_at > ? AND follow_up_at <= ?
                        """);
                args.add(format(now));
                args.add(format(now));
                args.add(format(threshold));
            }
            case STALE -> {
                predicates.add("""
                    kind = 'tentacle' AND cleared_at IS NULL AND (
                        expires_at <= ? OR follow_up_at <= ? OR
                        (follow_up_at IS NULL AND NOT COALESCE(ttl_explicit, expires_at IS NOT NULL)
                         AND updated_at <= ?))
                    """);
                args.add(format(now));
                args.add(format(now));
                args.add(format(threshold));
            }
            case ALL -> {
                // History view: no visibility predicate.
            }
        }
        args.add(Math.max(1, limit));

        String where = predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates);
        // Match the digest order before LIMIT: a recent flood of low-priority or stale rows
        // cannot hide an older hazard, or keep a due tentacle out of the review queue.
        String order =
                switch (visibility) {
                    case STALE -> "updated_at ASC, broadcast_key ASC, id DESC";
                    case UPCOMING -> "follow_up_at ASC, broadcast_key ASC, id DESC";
                    default -> """
                CASE kind WHEN 'hazard' THEN 0 WHEN 'tentacle' THEN 1 ELSE 2 END,
                CASE severity WHEN 'blocker' THEN 0 WHEN 'warn' THEN 1 ELSE 2 END,
                updated_at DESC, broadcast_key ASC, id DESC
                """;
                };
        // List callers only need their bounded page. Recall also reports how many eligible
        // rows were omitted, from the same read snapshot as the displayed items.
        String count = visibility == Visibility.ACTIVE ? "COUNT(*) OVER ()" : "0";
        String sql = "SELECT " + COLUMNS + ", " + count + " AS matching_count FROM project_broadcasts" + where
                + " ORDER BY " + order + " LIMIT ?";

        return jdbc.query(
                sql,
                rs -> {
                    List<StoredBroadcast> rows = new ArrayList<>();
                    int total = 0;
                    while (rs.next()) {
                        total = rs.getInt("matching_count");
                        rows.add(mapRow(rs, rows.size()));
                    }

                    return new BroadcastPage(rows, Math.max(0, total - rows.size()));
                },
                args.toArray());
    }

    private Optional<StoredBroadcast> openRow(String projectScope, String key) {
        List<StoredBroadcast> rows = jdbc.query(
                "SELECT " + COLUMNS
                        + " FROM project_broadcasts WHERE project_scope = ? AND broadcast_key = ? AND cleared_at IS"
                        + " NULL",
                ROW,
                projectScope,
                key);

        return rows.stream().findFirst();
    }

    @Override
    public Optional<StoredBroadcast> renew(
            String id, Instant expected, Instant updatedAt, Instant expiresAt, Instant followUpAt) {
        int changed = jdbc.update("""
            UPDATE project_broadcasts SET updated_at = ?, expires_at = ?, follow_up_at = ?
             WHERE id = ? AND updated_at = ? AND cleared_at IS NULL
            """, format(updatedAt), format(expiresAt), format(followUpAt), id, format(expected));

        return changed == 1 ? byId(id) : Optional.empty();
    }

    @Override
    public Optional<StoredBroadcast> clearReviewed(
            String id, Instant expected, Instant now, String reason, ReportedBroadcastActor actor) {
        int changed = jdbc.update(
                """
            UPDATE project_broadcasts SET cleared_at = ?, cleared_by = 'manual', clear_reason = ?,
                   clearing_source = ?, clearing_client_session_id = ?, closure_method = 'review'
             WHERE id = ? AND updated_at = ? AND cleared_at IS NULL
            """,
                format(now.isBefore(expected) ? expected : now),
                reason,
                actor.source(),
                actor.clientSessionId(),
                id,
                format(expected));

        return changed == 1 ? byId(id) : Optional.empty();
    }

    @Override
    public Optional<StoredBroadcast> byId(String id) {
        List<StoredBroadcast> rows = jdbc.query("SELECT " + COLUMNS + " FROM project_broadcasts WHERE id = ?", ROW, id);

        return rows.stream().findFirst();
    }

    private static final RowMapper<StoredBroadcast> ROW = BroadcastSqlStore::mapRow;

    private static StoredBroadcast mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new StoredBroadcast(
                rs.getString("id"),
                rs.getString("project_scope"),
                rs.getString("broadcast_key"),
                rs.getString("kind"),
                rs.getString("message"),
                rs.getString("severity"),
                rs.getString("source"),
                rs.getString("client_session_id"),
                parse(rs.getString("created_at")),
                parse(rs.getString("updated_at")),
                parse(rs.getString("expires_at")),
                rs.getObject("ttl_explicit") == null ? null : rs.getBoolean("ttl_explicit"),
                parse(rs.getString("follow_up_at")),
                parse(rs.getString("cleared_at")),
                rs.getString("cleared_by"),
                rs.getString("clear_reason"));
    }

    static String format(Instant value) {
        return value == null ? null : TIMESTAMP.format(value);
    }

    private static Instant parse(String value) {
        return value == null ? null : Instant.parse(value);
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }
}
