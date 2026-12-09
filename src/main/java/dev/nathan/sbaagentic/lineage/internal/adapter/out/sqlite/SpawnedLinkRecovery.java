package dev.nathan.sbaagentic.lineage.internal.adapter.out.sqlite;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

/** Repair the first parent stamped on a session when synchronous fan-out misses its spawned link. */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class SpawnedLinkRecovery {
    private static final Logger log = LoggerFactory.getLogger(SpawnedLinkRecovery.class);
    private static final int PAGE_SIZE = 128;
    private static final int MAX_REPAIRS_PER_PAGE = 8;
    private static final int MAX_ATTEMPTS = 5;
    private final JdbcTemplate jdbc;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("lineage-recovery").factory());
    private boolean initialized;

    SpawnedLinkRecovery(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        // A dedicated worker keeps the SSE heartbeat scheduler available during blocked writes.
        worker.scheduleWithFixedDelay(this::runSafely, 30, 30, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stop() {
        worker.shutdownNow();
    }

    private void runSafely() {
        try {
            reconcilePage();
        } catch (RuntimeException ex) {
            log.warn("Could not complete the spawned-link recovery page", ex);
        }
    }

    void reconcilePage() {
        if (!initialized) {
            new ResourceDatabasePopulator(new ClassPathResource("lineage-recovery.sql")).execute(jdbc.getDataSource());
            initialized = true;
        }
        String after = jdbc.queryForObject("""
            SELECT COALESCE((SELECT after_child_id FROM lineage_recovery_cursor WHERE id = 1), '')
            """, String.class);
        // Limit the stamped children before the joins, including orphans and already linked rows.
        // An orphan advances the cursor and remains eligible when the sweep wraps.
        var candidates = jdbc.query(
                """
                WITH stamped AS MATERIALIZED (
                    SELECT id, source, spawned_by FROM agent_sessions
                    WHERE spawned_by IS NOT NULL AND id > ? ORDER BY id LIMIT ?
                )
                SELECT c.id, p.id, l.id, COALESCE(f.attempts, 0)
                FROM stamped c
                LEFT JOIN agent_sessions p ON p.source = c.source AND p.client_session_id = c.spawned_by
                LEFT JOIN session_links l ON l.parent_session_id = p.id AND l.child_session_id = c.id
                    AND l.link_type = 'spawned'
                LEFT JOIN lineage_recovery_failures f ON f.child_session_id = c.id
                ORDER BY c.id
                """,
                (rs, row) -> new Candidate(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4)),
                after,
                PAGE_SIZE);
        int repairs = 0;
        int examined = 0;
        for (Candidate candidate : candidates) {
            if (Thread.currentThread().isInterrupted()) {

                return;
            }
            examined++;
            if (candidate.linkId() != null && candidate.attempts() > 0) {
                clearFailure(candidate.childId());
            } else if (candidate.parentId() != null
                    && candidate.linkId() == null
                    && candidate.attempts() < MAX_ATTEMPTS) {
                repair(candidate);
                if (++repairs == MAX_REPAIRS_PER_PAGE) {
                    break;
                }
            }
        }
        String next = examined == candidates.size() && examined < PAGE_SIZE
                ? ""
                : candidates.get(examined - 1).childId();
        if (!next.equals(after)) {
            jdbc.update("""
                INSERT INTO lineage_recovery_cursor(id, after_child_id) VALUES(1, ?)
                ON CONFLICT(id) DO UPDATE SET after_child_id = excluded.after_child_id
                """, next);
        }
    }

    private void repair(Candidate candidate) {
        try {
            jdbc.update(
                    """
                    INSERT INTO session_links(id, parent_session_id, child_session_id, link_type, created_at)
                    SELECT ?, p.id, c.id, 'spawned', ? FROM agent_sessions c
                    JOIN agent_sessions p ON p.source = c.source AND p.client_session_id = c.spawned_by
                    WHERE p.id = ? AND c.id = ?
                    ON CONFLICT(parent_session_id, child_session_id, link_type) DO NOTHING
                    """,
                    UUID.randomUUID().toString(),
                    Instant.now().toString(),
                    candidate.parentId(),
                    candidate.childId());
        } catch (DataAccessException ex) {
            jdbc.update("""
                INSERT INTO lineage_recovery_failures(child_session_id, attempts, last_failed_at)
                VALUES(?, 1, ?)
                ON CONFLICT(child_session_id) DO UPDATE SET
                    attempts = lineage_recovery_failures.attempts + 1, last_failed_at = excluded.last_failed_at
                WHERE lineage_recovery_failures.attempts < 5
                """, candidate.childId(), Instant.now().toString());
            log.warn(
                    "Spawned-link recovery failed for child {} on attempt {}",
                    candidate.childId(),
                    candidate.attempts() + 1,
                    ex);

            return;
        }
        if (candidate.attempts() > 0) {
            clearFailure(candidate.childId());
        }
    }

    private void clearFailure(String childId) {
        jdbc.update("DELETE FROM lineage_recovery_failures WHERE child_session_id = ?", childId);
    }

    private record Candidate(String childId, String parentId, String linkId, int attempts) {}
}
