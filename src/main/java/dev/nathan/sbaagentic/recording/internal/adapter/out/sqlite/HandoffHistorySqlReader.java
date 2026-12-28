package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.query.SqlInstant;
import dev.nathan.sbaagentic.recording.internal.application.port.HandoffHistory;
import dev.nathan.sbaagentic.recording.internal.domain.HandoffLoops.Handoff;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Reads stored handoffs for loop accounting. Handoffs are few, so filters stay simple and portable. */
@Repository
public class HandoffHistorySqlReader implements HandoffHistory {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final String SELECT_HANDOFFS = """
            SELECT e.id, e.source, e.client_session_id, e.observed_at, e.metadata_json,
                   (SELECT s.last_seen_at FROM agent_sessions s
                     WHERE s.client_session_id = e.client_session_id
                     ORDER BY %s LIMIT 1) AS session_last_seen
              FROM agent_events e
             WHERE e.event_type = 'Handoff'
            """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final boolean postgres;
    private final SqlInstant observedTime;
    private final String columns;

    public HandoffHistorySqlReader(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            @Value("${sba.storage.backend:sqlite}") String backend) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.postgres = "postgres".equals(backend);
        this.observedTime = SqlInstant.column("e.observed_at", postgres);
        // A client can report handoffs and activity through different sources in the same chain.
        this.columns = SELECT_HANDOFFS.formatted(
                SqlInstant.column("s.last_seen_at", postgres).descending("s.id"));
    }

    @Override
    @Transactional(readOnly = true)
    public List<Handoff> sessionHandoffs(String clientSessionId, int limit) {
        if (clientSessionId == null || clientSessionId.isBlank()) {
            return List.of();
        }
        String sql = columns
                + "   AND e.session_id IN (SELECT s.id FROM agent_sessions s WHERE s.client_session_id = ?)\n"
                + newestFirst();

        return jdbcTemplate.query(sql, this::map, clientSessionId, limit);
    }

    @Override
    @Transactional(readOnly = true)
    public List<Handoff> namedIn(String text, int limit) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String sql = columns + "   AND length(e.id) >= 8 AND " + position(parameter(), "substr(e.id, 1, 8)") + " > 0\n"
                + newestFirst();

        return jdbcTemplate.query(sql, this::map, text, limit);
    }

    @Override
    @Transactional(readOnly = true)
    public List<Handoff> laterMentioning(String needle, Instant after, int limit) {
        if (needle == null || needle.isBlank() || after == null) {
            return List.of();
        }
        String sql = columns + "   AND " + observedTime.expression() + " > ? AND "
                + position("e.metadata_json", parameter()) + " > 0\n" + oldestFirst();

        return jdbcTemplate.query(sql, this::map, SqlInstant.key(after), needle, limit);
    }

    @Override
    @Transactional(readOnly = true)
    public List<Handoff> since(Instant since, int limit) {
        List<Object> args = new ArrayList<>();
        String sql = columns;
        if (since != null) {
            sql += "   AND " + observedTime.expression() + " >= ?\n";
            SqlInstant.bind(args, since);
        }
        sql += newestFirst();
        args.add(limit);

        return jdbcTemplate.query(sql, this::map, args.toArray());
    }

    private String newestFirst() {
        return " ORDER BY " + observedTime.descending("e.id") + "\n LIMIT ?";
    }

    private String oldestFirst() {
        return " ORDER BY " + observedTime.ascending("e.id") + "\n LIMIT ?";
    }

    /** PostgreSQL cannot infer a bare parameter's type inside strpos. */
    private String parameter() {
        return postgres ? "CAST(? AS TEXT)" : "?";
    }

    /** Where {@code needle} first occurs in {@code haystack}, 1-based; 0 when absent. */
    private String position(String haystack, String needle) {
        return postgres ? "strpos(" + haystack + ", " + needle + ")" : "instr(" + haystack + ", " + needle + ")";
    }

    private Handoff map(ResultSet rs, int rowNum) throws SQLException {
        return Handoff.fromMetadata(
                        rs.getString("id"),
                        rs.getString("client_session_id"),
                        rs.getString("source"),
                        Instant.parse(rs.getString("observed_at")),
                        metadata(rs.getString("metadata_json")))
                .seen(instant(rs.getString("session_last_seen")));
    }

    /** A session's last-seen time is a hint for expiry, so one that cannot be read is simply unknown. */
    private static Instant instant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private Map<String, Object> metadata(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (JsonProcessingException ex) {
            return Map.of();
        }
    }
}
