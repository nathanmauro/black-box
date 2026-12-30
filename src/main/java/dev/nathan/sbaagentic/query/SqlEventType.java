package dev.nathan.sbaagentic.query;

import java.util.List;

/** PostgreSQL can store custom types wider than a B-tree entry with a timestamp and UUID. */
public final class SqlEventType {
    private static final int MAX_INDEXED_CHARACTERS = 512;
    public static final String INDEX_PREDICATE = "char_length(event_type) <= " + MAX_INDEXED_CHARACTERS;

    private SqlEventType() {}

    /** Only promise the partial index's bound when every exact match must satisfy it. */
    public static void constrainIndex(StringBuilder sql, boolean postgres, List<String> types) {
        if (postgres && types.stream().allMatch(type -> type != null && type.length() <= MAX_INDEXED_CHARACTERS)) {
            sql.append(" AND ").append(INDEX_PREDICATE);
        }
    }
}
