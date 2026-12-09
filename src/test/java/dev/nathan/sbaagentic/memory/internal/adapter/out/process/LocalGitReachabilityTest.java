package dev.nathan.sbaagentic.memory.internal.adapter.out.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability.Binding;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability.Unavailable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalGitReachabilityTest {
    private static final String REF = "refs/heads/main";
    private static final Binding BINDING = new Binding("synthetic-tentacle", Instant.EPOCH, "/fixture/project");

    @TempDir
    Path temp;

    private Path repo;
    private LocalGitReachability verifier;
    private String baseline;
    private String source;

    @BeforeAll
    static void requireOfflineGit() throws InterruptedException {
        try {
            Process probe = new ProcessBuilder("git", "--no-lazy-fetch", "version")
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            Assumptions.assumeTrue(probe.waitFor() == 0, "Optional local-ref verifier needs offline Git plumbing");
        } catch (IOException ex) {
            Assumptions.abort("Optional local-ref verifier needs a Git executable");
        }
    }

    @BeforeEach
    void prepare() throws Exception {
        fixture("sha1");
    }

    private void fixture(String format) throws Exception {
        repo = Files.createDirectory(temp.resolve(format));
        git("init", "--initial-branch=main", "--object-format=" + format);
        git("commit", "--allow-empty", "-m", "Baseline");
        baseline = git("rev-parse", "HEAD");
        git("switch", "-c", "feature");
        git("commit", "--allow-empty", "-m", "Source");
        source = git("rev-parse", "HEAD");
        verifier = new LocalGitReachability(Map.of(BINDING.project(), repo));
    }

    @Test
    void observesASecondWorktreesFastForwardAndReplaysTheSameProof() throws Exception {
        var armed = verifier.arm(BINDING, REF, source);
        assertThat(armed.baseline()).isEqualTo(baseline);
        assertThat(verifier.observedTip(BINDING, armed)).isEmpty();
        Path second = temp.resolve("second");
        git("worktree", "add", second.toString(), "main");
        git("-C", second.toString(), "merge", "--ff-only", source);

        assertThat(verifier.observedTip(BINDING, armed)).contains(source);
        assertThat(verifier.observedTip(BINDING, armed)).contains(source);
        assertThatThrownBy(() -> verifier.arm(BINDING, REF, source)).isInstanceOf(Unavailable.class);
    }

    @Test
    void verifiesMergedSha256AncestryButIgnoresAnUnrelatedBranchWithMatchingContents() throws Exception {
        fixture("sha256");
        var armed = verifier.arm(BINDING, REF, source);
        git("switch", "main");
        git("commit", "--allow-empty", "-m", "Independent change with the same tree");
        assertThat(verifier.observedTip(BINDING, armed)).isEmpty();
        git("merge", "--no-ff", "feature", "-m", "Merge fixture");

        String tip = git("rev-parse", "HEAD");
        assertThat(tip).hasSize(64).isNotEqualTo(source);
        assertThat(verifier.observedTip(BINDING, armed)).contains(tip);
    }

    @Test
    void rejectsAReopenedOrEditedTentacleAndARepositoryRebinding() throws Exception {
        var armed = verifier.arm(BINDING, REF, source);
        for (Binding other : List.of(
                new Binding("reopened-id", BINDING.version(), BINDING.project()),
                new Binding(BINDING.broadcastId(), BINDING.version().plusMillis(1), BINDING.project()),
                new Binding(BINDING.broadcastId(), BINDING.version(), "/other"))) {
            assertThatThrownBy(() -> verifier.observedTip(other, armed)).isInstanceOf(Unavailable.class);
        }
        Path replacement = temp.resolve("replacement");
        git("clone", "--local", "--no-hardlinks", repo.toString(), replacement.toString());
        git("-C", replacement.toString(), "update-ref", REF, source);
        var rebound = new LocalGitReachability(Map.of(BINDING.project(), replacement));
        assertThatThrownBy(() -> rebound.observedTip(BINDING, armed)).isInstanceOf(Unavailable.class);
        var unregistered = new LocalGitReachability(Map.of());
        assertThatThrownBy(() -> unregistered.arm(BINDING, REF, source)).isInstanceOf(Unavailable.class);
    }

    @Test
    void requiresACompleteLocalGraphAndAFullCommitOnAnExactDirectRef() throws Exception {
        for (String ref : List.of("main", "refs/tags/main", REF + "~1", "refs/heads/missing")) {
            assertThatThrownBy(() -> verifier.arm(BINDING, ref, source)).isInstanceOf(Unavailable.class);
        }
        for (String value :
                List.of("feature", source.substring(0, 8), "a".repeat(40), git("rev-parse", "HEAD^{tree}"))) {
            assertThatThrownBy(() -> verifier.arm(BINDING, REF, value)).isInstanceOf(Unavailable.class);
        }
        git("symbolic-ref", "refs/heads/indirect", REF);
        assertThatThrownBy(() -> verifier.arm(BINDING, "refs/heads/indirect", source))
                .isInstanceOf(Unavailable.class);
        var armed = verifier.arm(BINDING, REF, source);
        Files.writeString(repo.resolve(".git/shallow"), baseline + "\n");
        assertThatThrownBy(() -> verifier.observedTip(BINDING, armed)).isInstanceOf(Unavailable.class);
        Files.delete(repo.resolve(".git/shallow"));
        Files.writeString(repo.resolve(".git/info/grafts"), baseline + "\n");
        assertThatThrownBy(() -> verifier.observedTip(BINDING, armed)).isInstanceOf(Unavailable.class);
        Files.delete(repo.resolve(".git/info/grafts"));
        git("config", "remote.fixture.promisor", "true");
        assertThatThrownBy(() -> verifier.observedTip(BINDING, armed)).isInstanceOf(Unavailable.class);
    }

    @Test
    void refusesDeletedOrRewoundTargetEvenWhenTheSourceIsPresent() throws Exception {
        git("switch", "main");
        git("commit", "--allow-empty", "-m", "Target side");
        var armed = verifier.arm(BINDING, REF, source);
        git("switch", "feature");
        git("update-ref", "-d", REF);
        assertThatThrownBy(() -> verifier.observedTip(BINDING, armed)).isInstanceOf(Unavailable.class);
        git("update-ref", REF, source);
        assertThatThrownBy(() -> verifier.observedTip(BINDING, armed)).isInstanceOf(Unavailable.class);
    }

    private String git(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(
                "git",
                "-C",
                repo.toString(),
                "-c",
                "user.name=Fixture",
                "-c",
                "user.email=fixture@example.invalid",
                "-c",
                "commit.gpgsign=false",
                "-c",
                "core.hooksPath=/dev/null"));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().putAll(Map.of("GIT_CONFIG_NOSYSTEM", "1", "GIT_CONFIG_GLOBAL", "/dev/null"));
        Process child = builder.start();
        String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(child.waitFor()).as(output).isZero();

        return output.strip();
    }
}
