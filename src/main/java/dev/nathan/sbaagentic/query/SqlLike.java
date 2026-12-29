package dev.nathan.sbaagentic.query;

/** Bind a literal substring to a LIKE predicate with a backslash ESCAPE clause. */
public final class SqlLike {
    private SqlLike() {}

    public static String containsLiteral(String value) {
        String literal = value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");

        return "%" + literal + "%";
    }
}
