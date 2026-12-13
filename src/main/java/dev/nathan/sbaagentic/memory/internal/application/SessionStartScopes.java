package dev.nathan.sbaagentic.memory.internal.application;

import dev.nathan.sbaagentic.project.ProjectKey;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Function;

/** Select ancestor project keys from client paths and registered aliases without filesystem access. */
final class SessionStartScopes {
    private static final int MAX_PATH_CHARS = 4096;
    private static final int MAX_ADDITIONAL_SCOPES = 256;

    private SessionStartScopes() {}

    static List<String> forDirectory(String project, String repoRoot, Function<String, List<String>> aliases) {
        if (repoRoot == null) {
            return aliases.apply(project);
        }
        String directory = ProjectKey.of(project).value();
        String root = ProjectKey.of(repoRoot).value();
        if (project == null
                || project.chars().anyMatch(Character::isISOControl)
                || repoRoot.chars().anyMatch(Character::isISOControl)
                || !validPath(root)
                || !validPath(directory)
                || !(directory.equals(root) || directory.startsWith(root + "/"))) {
            throw new IllegalArgumentException("repoRoot must be an absolute directory containing project.");
        }
        var keys = new LinkedHashSet<>(aliases.apply(directory));
        if (directory.equals(root)) {
            return List.copyOf(keys);
        }
        List<String> roots = aliases.apply(root);
        keys.addAll(roots);
        // Always keep the actual ancestor chain. Limit extra parallel paths from large alias graphs.
        for (String path = directory; path.length() > root.length(); path = parent(path)) {
            keys.add(path);
        }
        int limit = keys.size() + MAX_ADDITIONAL_SCOPES;
        List<String> alternateRoots = roots.stream()
                .filter(equivalent -> !equivalent.equals(root) && validPath(equivalent))
                .toList();
        for (String path = directory; path.length() > root.length(); path = parent(path)) {
            String suffix = path.substring(root.length());
            for (String equivalent : alternateRoots) {
                if (equivalent.length() + suffix.length() <= MAX_PATH_CHARS) {
                    keys.add(equivalent + suffix);
                }
                if (keys.size() >= limit) {
                    return List.copyOf(keys);
                }
            }
        }

        return List.copyOf(keys);
    }

    private static String parent(String path) {
        return path.substring(0, path.lastIndexOf('/'));
    }

    private static boolean validPath(String value) {
        return value.startsWith("/")
                && value.length() > 1
                && value.length() <= MAX_PATH_CHARS
                && !value.contains("//")
                && !value.contains("/./")
                && !value.endsWith("/.")
                && !value.contains("/../")
                && !value.endsWith("/..")
                && value.chars().noneMatch(Character::isISOControl);
    }
}
