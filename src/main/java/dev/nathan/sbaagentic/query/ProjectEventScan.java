package dev.nathan.sbaagentic.query;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Chooses how a limited, newest-first SQLite read reaches the events of a few projects.
 *
 * <p>Walking the chronology index finds a page at once for a busy project but visits every newer
 * event first for a quiet one: 35 s cold for a five-event project on a 20 GB ledger. Resolving the
 * project's sessions first reads all of the project's rows instead: 5 s cold for the
 * 120,000-event project that the walk answers in 36 ms. Each plan's cost is estimated from the
 * sessions table plus one bounded count on the chronology index, and the cheaper plan is used.
 */
public final class ProjectEventScan {

    /** How the read should reach the project's events. */
    public enum Plan {
        /** Resolve the project's sessions, then read each session's events from its index. */
        SESSIONS,
        /** Walk the global chronology index newest-first, filtering on the joined session. */
        CHRONOLOGY
    }

    /** Below this many events, reading the whole project is always cheap enough. */
    static final long SMALL_PROJECT_EVENTS = 2_000;

    private static final String CANONICAL_CWD = """
        CASE
          WHEN cwd IS NULL OR trim(cwd) = '' THEN '__no_project__'
          WHEN rtrim(trim(cwd), '/') = '' THEN '/'
          ELSE rtrim(trim(cwd), '/')
        END
        """;

    private ProjectEventScan() {}

    /**
     * Picks the plan for reading {@code limit} rows of {@code canonicalCwds}. PostgreSQL keeps the
     * chronology form, whose plan it chooses for itself; any estimate failure falls back to the
     * session plan, whose cost is bounded by the project's own size.
     */
    public static Plan choose(JdbcTemplate jdbc, List<String> canonicalCwds, int limit, boolean postgres) {
        if (postgres) {

            return Plan.CHRONOLOGY;
        }
        if (canonicalCwds.isEmpty()) {

            return Plan.SESSIONS;
        }
        try {

            return chooseSqlite(jdbc, canonicalCwds, Math.max(1, limit));
        } catch (RuntimeException ex) {

            return Plan.SESSIONS;
        }
    }

    private static Plan chooseSqlite(JdbcTemplate jdbc, List<String> canonicalCwds, int limit) {
        String placeholders = String.join(", ", Collections.nCopies(canonicalCwds.size(), "?"));
        String inProject = CANONICAL_CWD + " IN (" + placeholders + ")";
        List<Object> args = new ArrayList<>(canonicalCwds);
        args.addAll(canonicalCwds);
        Map<String, Object> sizes = jdbc.queryForMap(
                "SELECT coalesce(sum(CASE WHEN " + inProject + " THEN event_count END), 0) AS project_events,"
                        + " max(CASE WHEN " + inProject + " THEN last_seen_at END) AS project_last,"
                        + " coalesce(sum(event_count), 0) AS total_events"
                        + " FROM agent_sessions",
                args.toArray());
        long projectEvents = ((Number) sizes.get("project_events")).longValue();
        long totalEvents = ((Number) sizes.get("total_events")).longValue();
        Object projectLast = sizes.get("project_last");
        if (projectEvents <= SMALL_PROJECT_EVENTS || projectLast == null) {

            return Plan.SESSIONS;
        }

        // Once the walk reaches the project's newest event, project rows arrive at roughly their
        // share of the ledger, so a page costs about limit / share more index entries.
        long walkWithinProject = (long) limit * totalEvents / projectEvents;
        long budget = projectEvents - walkWithinProject;
        if (budget <= 0) {

            return Plan.SESSIONS;
        }
        long newerEvents = countNewerThan(jdbc, projectLast.toString(), budget);

        return newerEvents < budget ? Plan.CHRONOLOGY : Plan.SESSIONS;
    }

    /** Counts chronology entries newer than the project's last activity, stopping at the budget. */
    private static long countNewerThan(JdbcTemplate jdbc, String lastSeen, long budget) {
        Instant since;
        try {
            since = Instant.parse(lastSeen);
        } catch (DateTimeParseException ex) {

            return budget;
        }
        SqlInstant observed = SqlInstant.column("e.observed_at", false);
        List<Object> args = new ArrayList<>();
        SqlInstant.bind(args, since);
        args.add(budget);
        Long newer = jdbc.queryForObject(
                "SELECT count(*) FROM (SELECT 1 FROM agent_events e WHERE " + observed.expression() + " > ? LIMIT ?)",
                Long.class,
                args.toArray());

        return newer == null ? budget : newer;
    }
}
