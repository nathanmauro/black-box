package dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.recording.HumanTurns;
import dev.nathan.sbaagentic.recording.TitleRank;
import dev.nathan.sbaagentic.recording.Titles;
import jakarta.annotation.PostConstruct;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteConnection;

/**
 * Re-derives {@code agent_events.human_text}, {@code agent_sessions.first_human_turn}, and human
 * session titles whenever the stored classifier version is below {@link HumanTurns#VERSION}.
 *
 * <p>Runs once at startup (after {@link RecordingSqlStore#ensureSchema()} has added the columns),
 * works on SQLite and PostgreSQL through plain JDBC, and is idempotent: a second run at the same
 * version does nothing. Only prompt-shaped events are read; the stored {@code text} is never
 * modified.
 */
@Component
public class HumanTurnBackfill {

    private static final Logger log = LoggerFactory.getLogger(HumanTurnBackfill.class);

    private static final int PAGE_SIZE = 64;

    /** Result of one {@link #run()}; {@code ran == false} means the stored version was current. */
    public record Result(boolean ran, int eventsChanged, int sessionsWithFirstTurn, int titlesApplied) {}

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transaction;
    private final Clock clock;

    // RecordingSqlStore is injected only to order this after its column migrations.
    public HumanTurnBackfill(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            Clock clock,
            RecordingSqlStore ordering) {
        this.jdbcTemplate = jdbcTemplate;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    @PostConstruct
    public void backfillOnStart() {
        try {
            run();
        } catch (RuntimeException ex) {
            // Never block startup: the columns simply stay as they are until the next start.
            log.warn("Human-turn reclassification failed; will retry on next start", ex);
        }
    }

    public Result run() {
        Integer stored = storedVersion();
        if (stored != null && stored >= HumanTurns.VERSION) {
            return new Result(false, 0, 0, 0);
        }
        Result result = transaction.execute(status -> reclassify());
        log.info(
                "Human-turn reclassification v{}: {} events changed, {} sessions with a first human turn, {} titles applied",
                HumanTurns.VERSION,
                result.eventsChanged(),
                result.sessionsWithFirstTurn(),
                result.titlesApplied());

        return result;
    }

    private Integer storedVersion() {
        List<Integer> rows = jdbcTemplate.query(
                "SELECT version FROM human_turn_state WHERE id = 1", (rs, rowNum) -> rs.getInt("version"));

        return rows.isEmpty() ? null : rows.get(0);
    }

    private Result reclassify() {
        // SQLite stores text primary keys in a separate index. Rowid pages scan the table in place,
        // including sparse prompt types, instead of seeking into it once per unrelated event.
        String pageKey = jdbcTemplate.execute((ConnectionCallback<String>)
                connection -> connection.isWrapperFor(SQLiteConnection.class) ? "rowid" : "id");
        int eventsChanged = reclassifyEvents(pageKey);
        int sessions = recomputeFirstHumanTurns();
        int titles = applyHumanTitles(pageKey);
        String now = clock.instant().toString();
        int updated = jdbcTemplate.update(
                "UPDATE human_turn_state SET version = ?, updated_at = ? WHERE id = 1", HumanTurns.VERSION, now);
        if (updated == 0) {
            jdbcTemplate.update(
                    "INSERT INTO human_turn_state (id, version, updated_at) VALUES (1, ?, ?)", HumanTurns.VERSION, now);
        }

        return new Result(true, eventsChanged, sessions, titles);
    }

    private int reclassifyEvents(String pageKey) {
        List<String> types = new ArrayList<>(HumanTurns.PROMPT_EVENT_TYPES);
        Collections.sort(types);
        String placeholders = String.join(", ", Collections.nCopies(types.size(), "?"));

        return updateInPages(
                pageKey,
                "id, event_type, text, human_text FROM agent_events"
                        + " WHERE lower(replace(replace(event_type, '_', ''), '-', '')) IN ("
                        + placeholders + ")",
                types,
                "UPDATE agent_events SET human_text = ? WHERE id = ?",
                (rs, row) -> {
                    String derived = HumanTurns.extract(rs.getString("event_type"), rs.getString("text"))
                            .orElse(null);

                    return Objects.equals(derived, rs.getString("human_text"))
                            ? null
                            : new Object[] {derived, rs.getString("id")};
                });
    }

    private int recomputeFirstHumanTurns() {
        jdbcTemplate.update("UPDATE agent_sessions SET first_human_turn = NULL WHERE first_human_turn IS NOT NULL");

        // Only the winning ID is needed. PostgreSQL streams this cursor within the existing transaction.
        return jdbcTemplate.query(
                connection -> {
                    PreparedStatement statement =
                            connection.prepareStatement("SELECT session_id, id, observed_at FROM agent_events"
                                    + " WHERE human_text IS NOT NULL ORDER BY session_id");
                    statement.setFetchSize(PAGE_SIZE);

                    return statement;
                },
                this::applyFirstTurns);
    }

    private int applyFirstTurns(ResultSet rs) throws SQLException {
        List<Object[]> updates = new ArrayList<>(PAGE_SIZE);
        int sessions = 0;
        boolean hasRow = rs.next();
        while (hasRow) {
            String sessionId = rs.getString("session_id");
            Instant earliestAt = null;
            String earliestId = null;
            do {
                Instant at = Instant.parse(rs.getString("observed_at"));
                String id = rs.getString("id");
                if (earliestAt == null
                        || at.isBefore(earliestAt)
                        || (at.equals(earliestAt) && id.compareTo(earliestId) < 0)) {
                    earliestAt = at;
                    earliestId = id;
                }
                hasRow = rs.next();
            } while (hasRow && sessionId.equals(rs.getString("session_id")));
            updates.add(new Object[] {earliestId, sessionId});
            sessions++;
            if (updates.size() == PAGE_SIZE) {
                flushFirstTurns(updates);
            }
        }
        flushFirstTurns(updates);

        return sessions;
    }

    private void flushFirstTurns(List<Object[]> updates) {
        if (!updates.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    "UPDATE agent_sessions SET first_human_turn ="
                            + " (SELECT human_text FROM agent_events WHERE id = ?) WHERE id = ?",
                    updates);
            updates.clear();
        }
    }

    /** Sessions through HUMAN (never AI or LEGACY) adopt their first human turn as the title. */
    private int applyHumanTitles(String pageKey) {
        int changed = updateInPages(
                pageKey,
                "id, title, first_human_turn FROM agent_sessions"
                        + " WHERE first_human_turn IS NOT NULL AND title_rank <= ?",
                List.of(TitleRank.HUMAN),
                "UPDATE agent_sessions SET title = ?, title_rank = ? WHERE id = ?",
                (rs, row) -> {
                    String title = Titles.sanitize(Titles.firstLine(rs.getString("first_human_turn")));

                    return title.equals(rs.getString("title"))
                            ? null
                            : new Object[] {title, TitleRank.HUMAN, rs.getString("id")};
                });
        // A lower-ranked row with a coincidentally identical title still needs its rank raised.
        jdbcTemplate.update(
                "UPDATE agent_sessions SET title_rank = ? WHERE first_human_turn IS NOT NULL AND title_rank < ?",
                TitleRank.HUMAN,
                TitleRank.HUMAN);

        return changed;
    }

    /** Close each page before writing and advance over unchanged rows as well as changed ones. */
    private int updateInPages(
            String pageKey, String projection, List<?> arguments, String update, RowMapper<Object[]> change) {
        record Change(Object cursor, Object[] values) {}
        int changed = 0;
        Object after = null;
        while (true) {
            List<Object> parameters = new ArrayList<>(arguments);
            String query = "SELECT " + pageKey + " AS page_key, " + projection;
            if (after != null) {
                query += " AND " + pageKey + " > ?";
                parameters.add(after);
            }
            query += " ORDER BY " + pageKey + " LIMIT ?";
            parameters.add(PAGE_SIZE);
            List<Change> page = jdbcTemplate.query(
                    query,
                    (rs, row) -> new Change(rs.getObject("page_key"), change.mapRow(rs, row)),
                    parameters.toArray());
            if (page.isEmpty()) {
                return changed;
            }
            List<Object[]> updates =
                    page.stream().map(Change::values).filter(Objects::nonNull).toList();
            if (!updates.isEmpty()) {
                jdbcTemplate.batchUpdate(update, updates);
                changed += updates.size();
            }
            after = Objects.requireNonNull(page.getLast().cursor(), "Missing classifier row cursor");
        }
    }
}
