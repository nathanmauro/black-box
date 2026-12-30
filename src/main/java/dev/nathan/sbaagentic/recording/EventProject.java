package dev.nathan.sbaagentic.recording;

/** Original spelling when available and the stable lookup key before alias resolution. */
public record EventProject(String recorded, String key) {
    public static final String NONE = "__no_project__";

    /** The event directory exposed by a feed row, timeline block or replay frame. */
    public static final String DIRECTORY = "coalesce(e.recorded_project, nullif(e.project_key, '__no_project__'))";

    public static EventProject of(Object repo, String cwd, String sessionDirectory) {
        String path = repo instanceof String value && !value.isBlank() ? value : cwd;
        if (path == null || path.isBlank()) {
            return new EventProject(null, canonicalize(sessionDirectory));
        }

        return new EventProject(path, canonicalize(path));
    }

    public static String canonicalize(String path) {
        if (path == null || path.isBlank()) {
            return NONE;
        }
        String trimmed = path.trim();
        int end = trimmed.length();
        while (end > 1 && trimmed.charAt(end - 1) == '/') {
            end--;
        }

        return trimmed.substring(0, end);
    }
}
