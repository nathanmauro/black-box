package dev.nathan.sbaagentic.project.internal.application;

import static dev.nathan.sbaagentic.project.internal.application.ProjectAliasService.GIT_COMMONDIR_SOURCE;
import static dev.nathan.sbaagentic.project.internal.application.ProjectAliasService.NESTED_WORKTREE_SOURCE;
import static dev.nathan.sbaagentic.project.internal.application.ProjectAliasService.protectedScope;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Filesystem evidence for a raw cwd. Persisted aliases retain their historical identity. */
final class WorktreeDiscovery {
    private static final List<String> NESTED_WORKTREE_MARKERS = List.of("/.claude/worktrees/", "/.worktrees/");
    private static final int CAPACITY = 4096;
    private static final long MAX_AGE_NANOS = Duration.ofSeconds(30).toNanos();
    private final Map<String, Observation> byCwd = boundedCache();

    static <V> Map<String, V> boundedCache() {

        return Collections.synchronizedMap(new LinkedHashMap<String, V>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {

                return size() > CAPACITY;
            }
        });
    }

    private record Stamp(Object fileKey, FileTime modified, long size, boolean directory) {}

    record Observation(String owner, String source, Map<Path, Stamp> witnesses, long inspectedAt) {
        boolean current() {

            // A new repository at an intermediate ancestor without a previous marker is
            // rediscovered on expiry. Normal hits re-stat only the recorded evidence paths.
            return System.nanoTime() - inspectedAt < MAX_AGE_NANOS
                    && witnesses.entrySet().stream()
                            .allMatch(entry -> Objects.equals(entry.getValue(), stamp(entry.getKey())));
        }
    }

    private static Stamp stamp(Path path) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);

            // Directory contents change on ordinary commits. Its identity and type are sufficient;
            // .git pointers and commondir files also require modification time and size.
            return new Stamp(
                    attributes.fileKey(),
                    attributes.isDirectory() ? null : attributes.lastModifiedTime(),
                    attributes.isDirectory() ? 0 : attributes.size(),
                    attributes.isDirectory());
        } catch (IOException | SecurityException ignored) {

            return null;
        }
    }

    Observation lookup(String cwd, boolean rescan) {
        Observation previous = byCwd.get(cwd);
        if (!rescan && previous != null && previous.current()) {

            return previous;
        }

        Map<Path, Stamp> witnesses = new LinkedHashMap<>();
        Optional<String> owner = linkedGitOwner(cwd, witnesses);
        String source = GIT_COMMONDIR_SOURCE;
        if (owner.isEmpty()) {
            owner = nestedWorktreeOwner(cwd, witnesses);
            source = NESTED_WORKTREE_SOURCE;
        }
        Observation found =
                new Observation(owner.orElse(null), source, Collections.unmodifiableMap(witnesses), System.nanoTime());
        byCwd.put(cwd, found);

        return found;
    }

    private Optional<String> nestedWorktreeOwner(String scope, Map<Path, Stamp> witnesses) {
        int nearestMarkerAt = -1;
        String nearestMarker = null;
        for (String marker : NESTED_WORKTREE_MARKERS) {
            int markerAt = scope.lastIndexOf(marker);
            if (markerAt > nearestMarkerAt) {
                nearestMarkerAt = markerAt;
                nearestMarker = marker;
            }
        }
        if (nearestMarkerAt <= 0
                || nearestMarker == null
                || nearestMarkerAt + nearestMarker.length() >= scope.length()) {

            return Optional.empty();
        }

        try {
            Path owner =
                    Path.of(scope.substring(0, nearestMarkerAt)).normalize().toAbsolutePath();
            Path home = Path.of(System.getProperty("user.home")).normalize().toAbsolutePath();
            Path dotGit = owner.resolve(".git");
            witnesses.put(dotGit, stamp(dotGit));
            if (owner.equals(home)
                    || protectedScope(owner.toString())
                    || (!Files.isDirectory(dotGit) && !Files.isRegularFile(dotGit))) {

                return Optional.empty();
            }

            return Optional.of(owner.toString());
        } catch (InvalidPathException | SecurityException ignored) {

            return Optional.empty();
        }
    }

    private Optional<String> linkedGitOwner(String scope, Map<Path, Stamp> witnesses) {
        try {
            Path candidate = Path.of(scope);
            if (!candidate.isAbsolute()) {

                return Optional.empty();
            }
            witnesses.put(candidate, stamp(candidate));
            witnesses.put(candidate.resolve(".git"), stamp(candidate.resolve(".git")));
            if (!Files.exists(candidate)) {

                return Optional.empty();
            }
            Path current = Files.isDirectory(candidate) ? candidate : candidate.getParent();
            while (current != null) {
                Path dotGit = current.resolve(".git");
                if (Files.isRegularFile(dotGit)) {
                    witnesses.put(dotGit, stamp(dotGit));

                    return ownerFromGitFile(dotGit, current, witnesses);
                }
                if (Files.isDirectory(dotGit)) {
                    witnesses.put(dotGit, stamp(dotGit));

                    return Optional.empty();
                }
                current = current.getParent();
            }
        } catch (InvalidPathException | SecurityException ignored) {
            // An ingested cwd is untrusted historical data. Invalid or inaccessible paths remain
            // separate scopes and can still be explicitly aliased later.
        }

        return Optional.empty();
    }

    private Optional<String> ownerFromGitFile(Path dotGit, Path worktreeRoot, Map<Path, Stamp> witnesses) {
        try {
            String pointer = Files.readString(dotGit).trim();
            if (!pointer.startsWith("gitdir:")) {

                return Optional.empty();
            }
            Path gitDir = Path.of(pointer.substring("gitdir:".length()).trim());
            if (!gitDir.isAbsolute()) {
                gitDir = worktreeRoot.resolve(gitDir);
            }
            gitDir = gitDir.normalize().toAbsolutePath();
            Path commonDirFile = gitDir.resolve("commondir");
            witnesses.put(commonDirFile, stamp(commonDirFile));
            if (!Files.isRegularFile(commonDirFile)) {

                return Optional.empty();
            }
            Path commonDir = Path.of(Files.readString(commonDirFile).trim());
            if (!commonDir.isAbsolute()) {
                commonDir = gitDir.resolve(commonDir);
            }
            commonDir = commonDir.normalize().toAbsolutePath();
            witnesses.put(commonDir, stamp(commonDir));
            if (!Files.isDirectory(commonDir)
                    || commonDir.getFileName() == null
                    || !".git".equals(commonDir.getFileName().toString())
                    || !gitDir.startsWith(commonDir.resolve("worktrees"))) {

                return Optional.empty();
            }
            Path owner = commonDir.getParent();
            if (owner == null || owner.equals(worktreeRoot) || protectedScope(owner.toString())) {

                return Optional.empty();
            }

            return Optional.of(owner.toString());
        } catch (IOException | InvalidPathException | SecurityException ignored) {

            return Optional.empty();
        }
    }
}
