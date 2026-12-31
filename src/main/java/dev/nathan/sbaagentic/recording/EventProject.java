package dev.nathan.sbaagentic.recording;

import java.util.Map;

/** Original spelling when available and the stable lookup key before alias resolution. */
public record EventProject(String recorded, String key) {
    public static final String NONE = "__no_project__";

    /** The event directory exposed by a feed row, timeline block or replay frame. */
    public static final String DIRECTORY = "coalesce(e.recorded_project, nullif(e.project_key, '__no_project__'))";

    public static EventProject from(Map<?, ?> metadata, String cwd, String sessionDirectory) {
        if (metadata == null) {
            return of(null, cwd, sessionDirectory);
        }
        // The direct hook compacts completed tools and moves the remaining fields to hookExtras.
        for (String name : new String[] {"rawHook", "hookExtras"}) {
            if (metadata.get(name) instanceof Map<?, ?> hook) {
                for (String field : new String[] {"cwd", "workspace"}) {
                    if (hook.get(field) instanceof String path && usable(path)) {
                        return of(metadata.get("repo"), path, sessionDirectory);
                    }
                }
            }
        }

        return of(metadata.get("repo"), cwd, sessionDirectory);
    }

    public static EventProject of(Object repo, String cwd, String sessionDirectory) {
        String path = repo instanceof String value && usable(value) ? value : cwd;
        if (!usable(path)) {
            return new EventProject(null, canonicalize(sessionDirectory));
        }

        return new EventProject(path, canonicalize(path));
    }

    // JSON escapes can decode to a NUL or a lone surrogate, neither a portable SQL text value.
    private static boolean usable(String value) {
        return value != null
                && !value.isBlank()
                && value.indexOf(0) < 0
                && value.codePoints().noneMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE);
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
