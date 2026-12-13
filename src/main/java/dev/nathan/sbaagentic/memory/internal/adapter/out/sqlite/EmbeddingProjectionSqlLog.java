package dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.memory.internal.application.port.EmbeddingProjectionLog;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class EmbeddingProjectionSqlLog implements EmbeddingProjectionLog {
    private final JdbcTemplate jdbc;

    public EmbeddingProjectionSqlLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public long configure(boolean enabled) {
        if (enabled) {
            // An existing open interval survives crashes. First enable begins at the current tip.
            jdbc.update("""
                    INSERT INTO memory_embedding_windows(generation, start_position, after_position)
                    SELECT generation, last_position, last_position FROM event_stream_state s
                    WHERE id=1 AND NOT EXISTS (
                      SELECT 1 FROM memory_embedding_windows w WHERE w.generation=s.generation
                      AND w.end_position IS NULL
                    )
                    ON CONFLICT(generation, start_position) DO UPDATE SET end_position=NULL
                    """);
        } else {
            // Preserve pre-disable pending work without admitting captures made while disabled.
            jdbc.update("""
                    UPDATE memory_embedding_windows SET end_position=(SELECT last_position FROM event_stream_state WHERE id=1)
                    WHERE generation=(SELECT generation FROM event_stream_state WHERE id=1) AND end_position IS NULL
                    """);
        }
        jdbc.update("DELETE FROM memory_embedding_windows WHERE end_position=after_position");
        if (!enabled) {

            return 0;
        }

        return jdbc.queryForObject("""
                SELECT coalesce(max(w.provider_retry_at),0) FROM memory_embedding_windows w
                JOIN event_stream_state s ON s.generation=w.generation AND s.id=1 WHERE w.end_position IS NULL
                """, Long.class);
    }

    @Override
    public void delayProviderUntil(long millis) {
        jdbc.update("""
                UPDATE memory_embedding_windows SET provider_retry_at=?
                WHERE generation=(SELECT generation FROM event_stream_state WHERE id=1) AND end_position IS NULL
                """, millis);
    }

    @Override
    @Transactional(readOnly = true)
    public Page nextPage(int limit) {
        var ranges = jdbc.query(
                """
                SELECT w.generation,w.start_position,w.after_position,coalesce(w.end_position,s.last_position) AS upper_bound,
                       (SELECT count(*) FROM memory_embedding_retries r WHERE r.generation=w.generation) AS retained
                FROM memory_embedding_windows w JOIN event_stream_state s ON s.generation=w.generation AND s.id=1
                WHERE w.after_position < coalesce(w.end_position,s.last_position) ORDER BY w.start_position LIMIT 1
                """,
                (rs, i) -> new Range(
                        new Window(rs.getString(1), rs.getLong(2), rs.getLong(3)), rs.getLong(4), rs.getInt(5)));
        if (ranges.isEmpty()) {

            return new Page(null, List.of());
        }

        Range range = ranges.getFirst();
        // Every row on this page might fail. Keep excess work in the existing commit stream.
        int slots = MAX_RETAINED_FAILURES - range.retained;
        if (slots <= 0) {

            return new Page(null, List.of());
        }
        var entries = jdbc.query(
                """
                SELECT p.position,p.event_id,e.event_type FROM event_stream_positions p
                LEFT JOIN agent_events e ON e.id=p.event_id
                WHERE p.position>? AND p.position<=? ORDER BY p.position LIMIT ?
                """,
                (rs, i) -> new Entry(rs.getLong(1), rs.getString(2), rs.getString(3)),
                range.window.after(),
                range.until,
                Math.min(slots, limit));

        return new Page(range.window, entries);
    }

    @Override
    @Transactional
    public void advance(Window window, long position, String failedEventId, Instant retryAt) {
        if (failedEventId != null) {
            jdbc.update("""
                    INSERT INTO memory_embedding_retries(generation,position,event_id,attempts,retry_at)
                    VALUES (?,?,?,1,?) ON CONFLICT(generation,position) DO NOTHING
                    """, window.generation(), position, failedEventId, retryAt.toEpochMilli());
        }
        int updated = jdbc.update("""
                UPDATE memory_embedding_windows SET after_position=? WHERE generation=? AND start_position=?
                AND after_position=? AND (end_position IS NULL OR end_position>=?)
                """, position, window.generation(), window.start(), window.after(), position);
        if (updated != 1) {
            throw new IllegalStateException("Embedding projection cursor changed during work");
        }
        jdbc.update("""
                DELETE FROM memory_embedding_windows WHERE generation=? AND start_position=? AND end_position=after_position
                """, window.generation(), window.start());
    }

    @Override
    @Transactional(readOnly = true)
    public List<Retry> due(Instant now, int limit) {

        return jdbc.query(
                """
                SELECT r.generation,r.position,r.event_id,r.attempts FROM memory_embedding_retries r
                JOIN event_stream_state s ON s.generation=r.generation AND s.id=1
                WHERE r.attempts<? AND r.retry_at<=? ORDER BY r.retry_at,r.position LIMIT ?
                """,
                (rs, i) -> new Retry(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getInt(4)),
                MAX_ATTEMPTS,
                now.toEpochMilli(),
                limit);
    }

    @Override
    public void complete(Retry retry) {
        jdbc.update(
                "DELETE FROM memory_embedding_retries WHERE generation=? AND position=?",
                retry.generation(),
                retry.position());
    }

    @Override
    public void postpone(Retry retry, Instant retryAt, boolean failed) {
        jdbc.update(
                """
                UPDATE memory_embedding_retries SET attempts=?,retry_at=? WHERE generation=? AND position=? AND attempts=?
                """,
                retry.attempts() + (failed ? 1 : 0),
                retryAt.toEpochMilli(),
                retry.generation(),
                retry.position(),
                retry.attempts());
    }

    private record Range(Window window, long until, int retained) {}
}
