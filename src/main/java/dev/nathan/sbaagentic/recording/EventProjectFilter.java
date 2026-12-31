package dev.nathan.sbaagentic.recording;

import dev.nathan.sbaagentic.query.EventQuery;
import dev.nathan.sbaagentic.query.EventQuery.Field;
import dev.nathan.sbaagentic.query.SqlInstant;
import dev.nathan.sbaagentic.query.SqlLike;
import java.util.Collections;
import java.util.List;

/** Project predicates shared by search, the feed and every filtered count. */
public final class EventProjectFilter {
    private static final String PATH = "lower(coalesce(" + EventProject.DIRECTORY + ", ''))";

    private EventProjectFilter() {}

    /** Bare repo lookups also find decisions filed under a matching session folder. */
    public static String withRepoNames(String predicate, List<String> scopes, List<Object> args) {
        var names = scopes.stream().filter(scope -> !scope.contains("/")).toList();
        if (names.isEmpty()) {
            return predicate;
        }
        args.addAll(names);

        return "(" + predicate + " OR trim(e.recorded_project) IN ("
                + String.join(", ", Collections.nCopies(names.size(), "?")) + "))";
    }

    /** Rank keys across aliases before reading large payloads or joining the session title. */
    public static String page(
            String from, CharSequence where, EventQuery query, List<String> scopes, boolean postgres) {
        String order =
                " ORDER BY " + SqlInstant.column("e.observed_at", postgres).descending("e.id");
        boolean multiple = query.values(Field.PROJECT_EXACT).size() > 1
                || (!query.projectGroups().isEmpty() && scopes != null && scopes.size() > 1);
        if (!postgres && multiple && query.sessionRef().isEmpty()) {
            // SQLite can stop after the best keys from each project. Sorting joined rows
            // instead reads every matching event and its session before applying the limit.
            return from + " WHERE e.rowid IN (SELECT e.rowid FROM agent_events e"
                    + " INDEXED BY idx_agent_events_project_chronology_v1 " + where + order + " LIMIT ?)" + order;
        }

        return from + where + order + " LIMIT ?";
    }

    public static void append(
            StringBuilder sql, List<Object> args, EventQuery query, List<String> scopes, boolean dropProjectInclude) {
        // Only the substring facet has a switchable include. Exact pins, groups and exclusions stay.
        if (!dropProjectInclude) {
            List<String> values = query.values(Field.PROJECT);
            if (!values.isEmpty()) {
                String like = PATH + " LIKE lower(?) ESCAPE '\\'";
                sql.append(" AND (")
                        .append(String.join(" OR ", Collections.nCopies(values.size(), like)))
                        .append(")\n");
                for (String value : values) {
                    args.add(SqlLike.containsLiteral(value));
                }
            }
        }
        exact(sql, args, query.values(Field.PROJECT_EXACT), false);
        if (!query.projectGroups().isEmpty()) {
            if (scopes == null || scopes.isEmpty()) {
                sql.append(" AND 1=0\n");
            } else {
                exact(sql, args, scopes, false);
            }
        }
        for (String value : query.excluded(Field.PROJECT)) {
            sql.append(" AND ").append(PATH).append(" NOT LIKE lower(?) ESCAPE '\\'\n");
            args.add(SqlLike.containsLiteral(value));
        }
        exact(sql, args, query.excluded(Field.PROJECT_EXACT), true);
    }

    private static void exact(StringBuilder sql, List<Object> args, List<String> paths, boolean exclude) {
        if (paths.isEmpty()) {
            return;
        }
        List<String> keys = paths.stream().map(EventProject::canonicalize).toList();
        sql.append(" AND ").append(exactKeys(keys, exclude)).append('\n');
        args.addAll(keys);
    }

    /** Keep the index on project_key usable while an older writer's rows await backfill. */
    public static String exactKeys(List<String> keys, boolean exclude) {
        String predicate = "e.project_key " + (exclude ? "NOT IN (" : "IN (")
                + String.join(", ", Collections.nCopies(keys.size(), "?")) + ")";

        return keys.contains(EventProject.NONE) != exclude ? "(" + predicate + " OR e.project_key IS NULL)" : predicate;
    }
}
