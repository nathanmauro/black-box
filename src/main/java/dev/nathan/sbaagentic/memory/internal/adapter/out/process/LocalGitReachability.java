package dev.nathan.sbaagentic.memory.internal.adapter.out.process;

import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** Runs only fixed, local Git plumbing against operator-registered checkouts. */
public final class LocalGitReachability implements LocalCommitReachability {
    private static final int MAX_OUTPUT = 16 * 1024;
    private static final Duration DEADLINE = Duration.ofSeconds(2);
    private final Map<String, Path> registered;

    public LocalGitReachability(Map<String, Path> registered) {
        this.registered = Map.copyOf(registered);
    }

    @Override
    public Armed arm(Binding binding, String ref, String source) {
        Repository repo = inspect(binding.project(), ref, source);
        if (repo.ancestor(source, repo.tip())) {
            throw new Unavailable("Source was already reachable when arming.");
        }
        repo.confirm(ref);

        return new Armed(binding, repo.identity(), ref, source, repo.tip());
    }

    @Override
    public Optional<String> observedTip(Binding current, Armed armed) {
        if (!current.equals(armed.binding())) {
            throw new Unavailable("The tentacle generation changed.");
        }
        Repository repo = inspect(current.project(), armed.ref(), armed.source());
        if (!repo.identity().equals(armed.repository())) {
            throw new Unavailable("The registered repository changed.");
        }
        if (!repo.ancestor(armed.baseline(), repo.tip())) {
            throw new Unavailable("The target no longer descends from its armed tip.");
        }
        boolean reached = repo.ancestor(armed.source(), repo.tip());
        repo.confirm(armed.ref());

        return reached ? Optional.of(repo.tip()) : Optional.empty();
    }

    private Repository inspect(String scope, String ref, String source) {
        Path registeredRoot = registered.get(scope);
        if (registeredRoot == null || !registeredRoot.isAbsolute()) {
            throw new Unavailable("This project has no registered local repository.");
        }
        if (ref == null
                || !ref.startsWith("refs/heads/")
                || ref.length() > 255
                || ref.codePoints().anyMatch(Character::isISOControl)) {
            throw new Unavailable("An exact local refs/heads/ ref is required.");
        }
        try {
            Path root = registeredRoot.toRealPath();
            Reader git = new Reader(root, System.nanoTime() + DEADLINE.toNanos());
            git.run("check-ref-format", ref).require();
            List<String> state = git.run(
                            "rev-parse",
                            "--path-format=absolute",
                            "--show-toplevel",
                            "--git-common-dir",
                            "--is-shallow-repository",
                            "--show-object-format")
                    .require()
                    .lines()
                    .toList();
            if (state.size() != 4
                    || !Path.of(state.get(0)).toRealPath().equals(root)
                    || !"false".equals(state.get(2))) {
                throw new Unavailable("A complete registered worktree root is required.");
            }
            int length =
                    switch (state.get(3)) {
                        case "sha1" -> 40;
                        case "sha256" -> 64;
                        default -> 0;
                    };
            if (source == null || length == 0 || source.length() != length || !source.matches("[0-9a-f]+")) {
                throw new Unavailable("A full commit object ID is required.");
            }
            Path common = Path.of(state.get(1)).toRealPath();
            if (!Files.notExists(common.resolve("info/grafts"))
                    || !Files.notExists(common.resolve("objects/info/alternates"))
                    || !Files.notExists(common.resolve("objects/info/http-alternates"))
                    || git.run(
                                            "config",
                                            "--name-only",
                                            "--get-regexp",
                                            "^(extensions\\.partialclone|remote\\..*\\.promisor)$")
                                    .status()
                            != 1) {
                throw new Unavailable("The repository has an incomplete or redirected object graph.");
            }
            String id = identity(root, common);
            String tip = git.tip(ref);
            if (!"commit".equals(git.run("cat-file", "-t", source).require())
                    || !"commit".equals(git.run("cat-file", "-t", tip).require())) {
                throw new Unavailable("Source and target must be available local commits.");
            }

            return new Repository(git, id, tip, root);
        } catch (IOException | SecurityException ex) {
            throw new Unavailable("The registered repository is unavailable.");
        }
    }

    private static String identity(Path root, Path common) throws IOException {
        Object key = Files.readAttributes(common, BasicFileAttributes.class).fileKey();
        if (key == null) {
            throw new Unavailable("A stable local repository identity is unavailable.");
        }
        try {
            String value = root + "\0" + common + "\0" + key;

            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record Repository(Reader git, String identity, String tip, Path root) {
        boolean ancestor(String ancestor, String descendant) {
            int result =
                    git.run("merge-base", "--is-ancestor", ancestor, descendant).status();
            if (result != 0 && result != 1) {
                throw new Unavailable("The local commit graph could not be verified.");
            }

            return result == 0;
        }

        void confirm(String ref) {
            try {
                String directory = git.run("rev-parse", "--path-format=absolute", "--git-common-dir")
                        .require();
                Path currentCommon = Path.of(directory).toRealPath();
                if (!tip.equals(git.tip(ref)) || !identity.equals(LocalGitReachability.identity(root, currentCommon))) {
                    throw new Unavailable("The target or repository changed during verification.");
                }
            } catch (IOException ex) {
                throw new Unavailable("The registered repository is unavailable.");
            }
        }
    }

    private record Reader(Path root, long deadline) {
        String tip(String ref) {
            if (run("symbolic-ref", "--quiet", ref).status() != 1) {
                throw new Unavailable("A direct local branch ref is required.");
            }

            return run("show-ref", "--verify", "--hash", ref).require();
        }

        Result run(String... args) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new Unavailable("Local Git verification timed out.");
            }
            List<String> argv = new ArrayList<>(List.of(
                    "git",
                    "--no-lazy-fetch",
                    "--no-replace-objects",
                    "--no-optional-locks",
                    "-c",
                    "protocol.allow=never",
                    "-C",
                    root.toString()));
            argv.addAll(List.of(args));
            ProcessBuilder builder = new ProcessBuilder(argv).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();
            builder.environment()
                    .putAll(Map.of(
                            "LC_ALL",
                            "C",
                            "GIT_CONFIG_NOSYSTEM",
                            "1",
                            "GIT_CONFIG_GLOBAL",
                            "/dev/null",
                            "GIT_ALLOW_PROTOCOL",
                            "",
                            "GIT_TERMINAL_PROMPT",
                            "0"));
            try {
                Process child = builder.start();
                try {
                    child.getOutputStream().close();
                    if (!child.waitFor(remaining, TimeUnit.NANOSECONDS)) {
                        throw new Unavailable("Local Git verification timed out.");
                    }
                    try (var output = child.getInputStream()) {
                        byte[] bytes = output.readNBytes(MAX_OUTPUT + 1);
                        if (bytes.length > MAX_OUTPUT) {
                            throw new Unavailable("Local Git output exceeded the verification budget.");
                        }

                        return new Result(child.exitValue(), new String(bytes, StandardCharsets.UTF_8));
                    }
                } finally {
                    if (child.isAlive()) {
                        child.destroyForcibly();
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new Unavailable("Local Git verification was interrupted.");
            } catch (IOException ex) {
                throw new Unavailable("Local Git plumbing is unavailable.");
            }
        }
    }

    private record Result(int status, String output) {
        String require() {
            if (status != 0) {
                throw new Unavailable("Local Git evidence is unavailable.");
            }

            return output.endsWith("\n") ? output.substring(0, output.length() - 1) : output;
        }
    }
}
