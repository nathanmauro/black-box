package dev.nathan.sbaagentic.recording.internal.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.sqlite.SQLiteConfig;

/** A handoff as an agent once wrote it, and the histories a replay can start from. */
record RecordedHandoff(
        String id, String session, String source, String repo, Instant at, String summary, List<String> loops) {

    private static final Comparator<RecordedHandoff> OLDEST_FIRST =
            Comparator.comparing(RecordedHandoff::at).thenComparing(RecordedHandoff::id);

    /**
     * @param handoffs oldest first
     * @param lastSeen when each session last recorded anything, no later than the replay's end
     */
    record History(List<RecordedHandoff> handoffs, Map<String, Instant> lastSeen) {}

    /** Every handoff a SQLite recorder database holds up to {@code until}. The file is never written. */
    static History read(Path database, Instant until) throws SQLException, IOException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        ObjectMapper mapper = new ObjectMapper();
        List<RecordedHandoff> handoffs = new ArrayList<>();
        Map<String, Instant> lastSeen = new HashMap<>();

        try (Connection connection = config.createConnection("jdbc:sqlite:file:" + database + "?mode=ro");
                PreparedStatement rows = connection.prepareStatement("""
                        SELECT id, session_id, client_session_id, source, observed_at, metadata_json
                          FROM agent_events WHERE event_type = 'Handoff'""");
                PreparedStatement seen = connection.prepareStatement("""
                        SELECT max(observed_at) FROM agent_events WHERE session_id = ? AND observed_at <= ?""")) {
            ResultSet row = rows.executeQuery();
            Map<String, String> sessions = new HashMap<>();
            while (row.next()) {
                Instant at = Instant.parse(row.getString("observed_at"));
                if (at.isAfter(until)) {
                    continue;
                }
                JsonNode metadata = mapper.readTree(row.getString("metadata_json"));
                List<String> loops = new ArrayList<>();
                for (JsonNode loop : metadata.path("openLoops")) {
                    if (loop.isTextual() && !loop.asText().isBlank()) {
                        loops.add(loop.asText().strip());
                    }
                }
                String session = row.getString("client_session_id");
                sessions.put(row.getString("session_id"), session);
                handoffs.add(new RecordedHandoff(
                        row.getString("id"),
                        session,
                        row.getString("source"),
                        metadata.path("repo").asText(null),
                        at,
                        metadata.path("contextSummary").asText(""),
                        loops));
            }
            for (Map.Entry<String, String> session : sessions.entrySet()) {
                seen.setString(1, session.getKey());
                seen.setString(2, until.toString());
                ResultSet latest = seen.executeQuery();
                if (latest.next() && latest.getString(1) != null) {
                    lastSeen.merge(
                            session.getValue(),
                            Instant.parse(latest.getString(1)),
                            (one, other) -> one.isAfter(other) ? one : other);
                }
            }
        }
        handoffs.sort(OLDEST_FIRST);

        return new History(handoffs, lastSeen);
    }

    /**
     * A small invented history with the habits the replay measures: every handoff rewords one loop,
     * silently drops another, repeats a third word for word and opens a fourth.
     */
    static History synthetic(Instant until) {
        List<String> verbs = List.of("Finish", "Complete", "Wrap up", "Close out", "Land", "Conclude");
        // Consecutive entries share almost no text, so a dropped loop never passes for a reworded one.
        List<String> dropped = List.of(
                "Waiting on a decision: budget",
                "Rotate TLS certs before expiry in zone",
                "Awaits legal, GDPR wording",
                "Bump JDK; check mvn plugins",
                "Needs approval from finance for quota hike");
        List<RecordedHandoff> handoffs = new ArrayList<>();
        int sessions = 4;
        int length = 30;
        for (int session = 0; session < sessions; session++) {
            for (int step = 0; step < length; step++) {
                List<String> loops = List.of(
                        verbs.get(step % verbs.size()) + " the storage migration review for service " + session,
                        dropped.get(step % dropped.size()) + " " + step,
                        "Watch the nightly build");
                handoffs.add(new RecordedHandoff(
                        "%04x%04x-synthetic".formatted(session, step),
                        "session-" + session,
                        "synthetic",
                        "/example/repo-" + session,
                        until.minus(Duration.ofMinutes(60L * (length - step) - session)),
                        "Step " + step,
                        loops));
            }
        }
        handoffs.sort(OLDEST_FIRST);

        return new History(handoffs, Map.of());
    }
}
