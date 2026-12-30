package dev.nathan.sbaagentic.project.internal.adapter.out.sqlite;

import dev.nathan.sbaagentic.project.ProjectTimelineBlock;
import dev.nathan.sbaagentic.project.internal.adapter.out.sqlite.ProjectRepository.TimelineCandidate;
import dev.nathan.sbaagentic.project.internal.adapter.out.sqlite.ProjectRepository.TimelineWindow;
import dev.nathan.sbaagentic.project.internal.domain.ProjectTimelineCursor;
import dev.nathan.sbaagentic.query.SqlInstant;
import dev.nathan.sbaagentic.recording.EventProject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * Newest-first project timeline pages on SQLite that read event payloads only for the rows shown.
 *
 * <p>agent_events stores observed_at after its large JSON columns, so sorting candidate rows that
 * carry their payloads walks overflow pages for every row of the project: over two seconds cold for
 * a 64,000-row project on a 20 GB ledger. A page instead orders the project's events by keys that
 * idx_agent_events_project_chronology_v1 holds, tests the storyline predicate on a batch of the
 * newest keys, widens the batch until a page plus one survives, merges saved melds, and only then
 * reads the payloads of the rows it returns.
 */
final class DeferredTimelinePage {

    private static final String RAW_EVENT = "raw_event";
    private static final String SAVED_MELD = "saved_meld";

    /** The first batch reads twice the page, since most of a project's events are storyline. */
    private static final int FIRST_BATCH_FACTOR = 2;

    private static final int MIN_BATCH = 64;

    /** Caps one batch's predicate reads; a sparse project keeps paging in batches of this size. */
    private static final int MAX_BATCH = 4_096;

    private static final String EVENT_TIME =
            SqlInstant.column("e.observed_at", false).expression();
    private static final String MELD_TIME =
            SqlInstant.column("m.created_at", false).expression();

    /** Matches the descending (time, source type, seek id) order of the SQL cursor comparisons. */
    private static final Comparator<Entry> NEWEST_FIRST = Comparator.comparing(
                    Entry::timeKey, DeferredTimelinePage::binaryOrder)
            .thenComparing(Entry::sourceType, DeferredTimelinePage::binaryOrder)
            .thenComparing(Entry::seekId, DeferredTimelinePage::binaryOrder)
            .reversed();

    private final JdbcTemplate jdbc;
    private final RowMapper<ProjectTimelineBlock> blocks;

    DeferredTimelinePage(JdbcTemplate jdbc, RowMapper<ProjectTimelineBlock> blocks) {
        this.jdbc = jdbc;
        this.blocks = blocks;
    }

    /** A timeline position: an event payload loads by rowid later, a meld arrives with its block. */
    private record Entry(String timeKey, String sourceType, String seekId, long rowid, ProjectTimelineBlock block) {}

    private record Candidate(Entry entry, boolean storyline) {}

    TimelineWindow newest(List<String> scopes, int limit, ProjectTimelineCursor before) {
        Entry bound = null;
        if (before != null) {
            bound = new Entry(SqlInstant.key(before.observedAt()), before.sourceType(), before.seekId(), 0, null);
        }
        int wanted = limit + 1;
        List<Entry> ranked = Stream.concat(
                        storylineEvents(scopes, wanted, bound).stream(), newestMelds(scopes, wanted, bound).stream())
                .sorted(NEWEST_FIRST)
                .limit(wanted)
                .toList();
        List<Entry> shown = ranked.subList(0, Math.min(limit, ranked.size()));

        return new TimelineWindow(hydrate(shown), ranked.size() > limit);
    }

    /**
     * The newest storyline events below the bound, in exact timeline order: at least {@code wanted}
     * of them unless the project runs out. Each batch continues after the last key it examined.
     */
    private List<Entry> storylineEvents(List<String> scopes, int wanted, Entry bound) {
        List<Entry> storyline = new ArrayList<>();
        Entry after = bound;
        int batch = Math.min(MAX_BATCH, Math.max(MIN_BATCH, wanted * FIRST_BATCH_FACTOR));
        while (true) {
            List<Candidate> candidates = candidates(scopes, after, batch);
            for (Candidate candidate : candidates) {
                if (candidate.storyline()) storyline.add(candidate.entry());
            }
            if (storyline.size() >= wanted || candidates.size() < batch) {
                return storyline;
            }
            after = candidates.getLast().entry();
            batch = Math.min(MAX_BATCH, batch * 2);
        }
    }

    private List<Candidate> candidates(List<String> scopes, Entry after, int batch) {
        List<Object> args = new ArrayList<>(scopes);
        if (after != null) {
            args.add(after.timeKey());
            args.add(after.timeKey());
            args.add(after.sourceType());
            args.add(after.seekId());
        }
        args.add(batch);

        return jdbc.query(
                candidateSql(scopes.size(), after != null),
                (rs, row) -> new Candidate(
                        new Entry(
                                rs.getString("time_key"), RAW_EVENT, rs.getString("seek_id"), rs.getLong("rid"), null),
                        rs.getInt("storyline") != 0),
                args.toArray());
    }

    /** One batch of candidate keys with each candidate's storyline verdict, newest first. */
    static String candidateSql(int scopeCount, boolean bounded) {
        return """
                SELECT c.rid, c.time_key, c.seek_id, %s AS storyline
                  FROM (%s) c
                  JOIN agent_events e ON e.rowid = c.rid
                 ORDER BY c.time_key DESC, c.seek_id DESC
                """.formatted(ProjectRepository.STORYLINE_PREDICATE, candidateKeysSql(scopeCount, bounded));
    }

    /**
     * Reads only idx_agent_events_project_chronology_v1, which holds each event's project, time key
     * and id, so ordering every event of a large project never touches the table.
     */
    static String candidateKeysSql(int scopeCount, boolean bounded) {
        String bound = "";
        if (bounded) {
            // The plain time bound narrows each project's index range; the tuple orders ties.
            bound = """
                    AND %1$s <= ?
                    AND (%1$s, '%2$s', %3$s) < (?, ?, ?)
                    """.formatted(EVENT_TIME, RAW_EVENT, ProjectRepository.seekId("e"));
        }

        return """
                SELECT e.rowid AS rid,
                       %s AS time_key,
                       %s AS seek_id
                  FROM agent_events e INDEXED BY idx_agent_events_project_chronology_v1
                 WHERE %s
                 %s
                 ORDER BY time_key DESC, seek_id DESC
                 LIMIT ?
                """.formatted(
                        EVENT_TIME,
                        ProjectRepository.seekId("e"),
                        ProjectRepository.PROJECT_FILTER.formatted(placeholders(scopeCount)),
                        bound);
    }

    private List<Entry> newestMelds(List<String> scopes, int wanted, Entry bound) {
        List<Object> args = new ArrayList<>(scopes);
        String below = "";
        if (bound != null) {
            below = " AND (%s, '%s', %s) < (?, ?, ?)".formatted(MELD_TIME, SAVED_MELD, ProjectRepository.seekId("m"));
            args.add(bound.timeKey());
            args.add(bound.sourceType());
            args.add(bound.seekId());
        }
        args.add(wanted);
        String sql =
                """
                SELECT m.id,
                       %s AS time_key,
                       %s AS seek_id,
                       '%s' AS source_type,
                       NULL AS session_id,
                       'meld' AS source,
                       NULL AS client_session_id,
                       NULL AS turn_id,
                       'SavedMeld' AS event_type,
                       'synthesis' AS role,
                       m.body AS text,
                       NULL AS tool_name,
                       NULL AS tool_input_json,
                       NULL AS tool_output_json,
                       m.metadata_json,
                       m.created_at AS observed_at,
                       NULL AS session_title,
                       NULL AS cwd,
                       m.title AS meld_title,
                       m.provider AS meld_provider,
                       m.model AS meld_model,
                       m.prompt_version AS meld_prompt_version,
                       m.execution_mode AS meld_execution_mode,
                       m.saved_from_preview AS meld_saved_from_preview
                  FROM session_melds m
                 WHERE m.project_key IN (%s)%s
                 ORDER BY time_key DESC, seek_id DESC
                 LIMIT ?
                """.formatted(MELD_TIME, ProjectRepository.seekId("m"), SAVED_MELD, placeholders(scopes.size()), below);

        return jdbc.query(
                sql,
                (rs, row) -> new Entry(
                        rs.getString("time_key"), SAVED_MELD, rs.getString("seek_id"), 0, blocks.mapRow(rs, row)),
                args.toArray());
    }

    /** Reads the payloads of the shown events in one query and keeps the ranked order. */
    private List<TimelineCandidate> hydrate(List<Entry> shown) {
        List<Object> rowids = shown.stream()
                .filter(entry -> entry.block() == null)
                .map(entry -> (Object) entry.rowid())
                .toList();
        Map<Long, ProjectTimelineBlock> events = new HashMap<>();
        if (!rowids.isEmpty()) {
            jdbc.query(
                            hydrateSql(rowids.size()),
                            (rs, row) -> Map.entry(rs.getLong("rid"), blocks.mapRow(rs, row)),
                            rowids.toArray())
                    .forEach(event -> events.put(event.getKey(), event.getValue()));
        }

        return shown.stream()
                .map(entry -> new TimelineCandidate(
                        entry.block() == null ? events.get(entry.rowid()) : entry.block(), entry.seekId()))
                .toList();
    }

    private static String hydrateSql(int count) {
        return """
            SELECT e.rowid AS rid,
                   e.id,
                   '%s' AS source_type,
                   e.session_id,
                   e.source,
                   e.client_session_id,
                   e.turn_id,
                   e.event_type,
                   e.role,
                   e.text,
                   e.tool_name,
                   e.tool_input_json,
                   e.tool_output_json,
                   e.metadata_json,
                   e.observed_at,
                   s.title AS session_title,
                   %s AS cwd
              FROM agent_events e
              JOIN agent_sessions s ON e.session_id = s.id
             WHERE e.rowid IN (%s)
            """.formatted(RAW_EVENT, EventProject.DIRECTORY, placeholders(count));
    }

    /** SQLite's BINARY collation compares UTF-8 bytes, which order like Unicode code points. */
    static int binaryOrder(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(j);
            if (a != b) {
                return Integer.compare(a, b);
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }

        return Integer.compare(left.length() - i, right.length() - j);
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }
}
