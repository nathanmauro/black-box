package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import static dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite.BroadcastSqlStore.format;

import dev.nathan.sbaagentic.memory.BroadcastChanged;
import dev.nathan.sbaagentic.memory.internal.application.ReportedBroadcastActor;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability.Armed;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability.Binding;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability.Unavailable;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalRefProofs;
import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
@DependsOnDatabaseInitialization
@ConditionalOnProperty(name = "sba.broadcasts.local-ref.enabled", havingValue = "true")
public class LocalRefSqlStore implements LocalRefProofs {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;
    private final ApplicationEventPublisher events;
    private final boolean postgres;

    public LocalRefSqlStore(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactions,
            ApplicationEventPublisher events,
            @Value("${sba.storage.backend:sqlite}") String backend) {
        this.jdbc = jdbc;
        this.write = new TransactionTemplate(transactions);
        this.events = events;
        this.postgres = "postgres".equals(backend);
    }

    @PostConstruct
    void install() {
        write.executeWithoutResult(tx -> {
            if (postgres) {
                jdbc.query(
                        "SELECT pg_advisory_xact_lock(hashtext(current_schema()), hashtext('local-ref-proofs'))",
                        rs -> null);
            }
            jdbc.execute("""
                CREATE TABLE IF NOT EXISTS broadcast_local_ref_proofs (
                    broadcast_id TEXT NOT NULL REFERENCES project_broadcasts(id),
                    broadcast_version TEXT NOT NULL,
                    project_scope TEXT NOT NULL,
                    repository_id TEXT NOT NULL,
                    target_ref TEXT NOT NULL,
                    source_oid TEXT NOT NULL,
                    baseline_oid TEXT NOT NULL,
                    observed_tip TEXT,
                    resolved_at TEXT,
                    PRIMARY KEY (broadcast_id, broadcast_version),
                    CHECK ((observed_tip IS NULL) = (resolved_at IS NULL))
                )
                """);
        });
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Entry> find(Binding binding) {
        return jdbc
                .query(
                        """
                        SELECT repository_id, target_ref, source_oid, baseline_oid, observed_tip, resolved_at
                          FROM broadcast_local_ref_proofs WHERE broadcast_id = ? AND broadcast_version = ? AND project_scope = ?
                        """,
                        (rs, i) -> new Entry(
                                new Armed(binding, rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                                rs.getString(5),
                                rs.getString(6) == null ? null : Instant.parse(rs.getString(6))),
                        binding.broadcastId(),
                        format(binding.version()),
                        binding.project())
                .stream()
                .findFirst();
    }

    @Override
    @Transactional
    public Entry armIfOpen(Armed candidate) {
        Binding b = candidate.binding();
        Row row = lock(b);
        requireOpen(row);
        jdbc.update(
                """
                INSERT INTO broadcast_local_ref_proofs (broadcast_id, broadcast_version, project_scope, repository_id,
                    target_ref, source_oid, baseline_oid) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (broadcast_id, broadcast_version) DO NOTHING
                """,
                b.broadcastId(),
                format(b.version()),
                b.project(),
                candidate.repository(),
                candidate.ref(),
                candidate.source(),
                candidate.baseline());
        Entry original = find(b).orElseThrow();
        Armed first = original.armed();
        if (!first.repository().equals(candidate.repository())
                || !first.ref().equals(candidate.ref())
                || !first.source().equals(candidate.source())) {
            throw new Unavailable("This version already has a different armed condition.");
        }

        return original;
    }

    @Override
    @Transactional
    public Entry closeIfOpen(Entry original, Optional<String> observedTip, Instant now, ReportedBroadcastActor actor) {
        Binding b = original.armed().binding();
        Row row = lock(b);
        Entry stored = find(b).orElseThrow(() -> new Unavailable("The armed condition is unavailable."));
        if (!stored.armed().equals(original.armed())) {
            throw new Unavailable("The armed condition changed.");
        }
        if (stored.observedTip() != null) {
            return stored;
        }
        requireOpen(row);
        if (observedTip.isEmpty()) {
            return stored;
        }
        Instant resolvedAt = now.isBefore(b.version()) ? b.version() : now;
        int closed = jdbc.update(
                """
            UPDATE project_broadcasts SET cleared_at = ?, cleared_by = 'local-ref', clear_reason = 'Pinned commit reached local ref',
                   clearing_source = ?, clearing_client_session_id = ?, closure_method = 'local-ref'
             WHERE id = ? AND project_scope = ? AND updated_at = ? AND kind = 'tentacle' AND cleared_at IS NULL
            """,
                format(resolvedAt),
                actor.source(),
                actor.clientSessionId(),
                b.broadcastId(),
                b.project(),
                format(b.version()));
        int proved = jdbc.update("""
            UPDATE broadcast_local_ref_proofs SET observed_tip = ?, resolved_at = ?
             WHERE broadcast_id = ? AND broadcast_version = ? AND observed_tip IS NULL
            """, observedTip.get(), format(resolvedAt), b.broadcastId(), format(b.version()));
        if (closed != 1 || proved != 1) {
            throw new Unavailable("The tentacle could not be resolved at its armed version.");
        }
        events.publishEvent(new BroadcastChanged(b.project(), row.key(), "tentacle", BroadcastChanged.CHANGE_CLEARED));

        return find(b).orElseThrow();
    }

    private record Row(String key, boolean open) {}

    private Row lock(Binding b) {
        // SQLite write transactions are IMMEDIATE. Lock the same broadcast row explicitly on PostgreSQL.
        String sql = """
            SELECT broadcast_key, cleared_at FROM project_broadcasts
             WHERE id = ? AND updated_at = ? AND project_scope = ? AND kind = 'tentacle'
            """ + (postgres ? " FOR UPDATE" : "");

        return jdbc
                .query(
                        sql,
                        (rs, i) -> new Row(rs.getString(1), rs.getString(2) == null),
                        b.broadcastId(),
                        format(b.version()),
                        b.project())
                .stream()
                .findFirst()
                .orElseThrow(() -> new Unavailable("The tentacle generation changed."));
    }

    private static void requireOpen(Row row) {
        if (!row.open()) {
            throw new Unavailable("This tentacle is already closed.");
        }
    }
}
