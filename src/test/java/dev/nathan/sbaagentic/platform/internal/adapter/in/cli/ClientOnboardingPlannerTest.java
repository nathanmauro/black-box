package dev.nathan.sbaagentic.platform.internal.adapter.in.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientOnboardingPlannerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final ClientOnboardingPlanner planner = new ClientOnboardingPlanner(mapper);

    @TempDir
    Path tempDir;

    @Test
    void hookPreviewRecognizesLiteralLoopbackWithoutLookingUpNames() throws Exception {
        Path repo = tempDir.resolve("repo");
        fixtureHooks(repo);
        for (String host : List.of("127.0.0.2", "LOCALHOST", "[0::0001]")) {
            var report = planner.plan(tempDir, repo, "http://" + host + ":9910", false);
            assertThat(report.targets())
                    .as(host)
                    .extracting(ClientOnboardingPlanner.TargetResult::status)
                    .containsExactly("would_create", "would_create", "would_create");
        }
        for (String host : List.of("shop.localhost", "127.0.0.1.invalid", "127.0.0.01", "[::2]")) {
            var report = planner.plan(tempDir, repo, "http://" + host + ":9910", false);
            assertThat(report.targets().getFirst().status()).as(host).startsWith("skipped");
        }
    }

    @Test
    void dryRunPreviewsTargetsWithoutCreatingFiles() throws Exception {
        Path home = tempDir.resolve("home");
        Path repo = tempDir.resolve("repo");
        Files.createDirectories(home);
        fixtureHooks(repo);

        var report = planner.plan(home, repo, "http://127.0.0.1:8766/", false);

        assertThat(report.mode()).isEqualTo("dry-run");
        assertThat(report.applied()).isFalse();
        assertThat(report.mcpEndpoint()).isEqualTo("http://127.0.0.1:8766/mcp");
        assertThat(report.mcpCommands())
                .containsEntry(
                        "claude", "claude mcp add --transport http --scope user black-box http://127.0.0.1:8766/mcp")
                .containsEntry("codex", "codex mcp add black-box --url http://127.0.0.1:8766/mcp");
        assertThat(report.targets())
                .extracting(ClientOnboardingPlanner.TargetResult::status)
                .containsExactly("would_create", "would_create", "would_create");
        assertThat(Files.exists(home.resolve(".claude/settings.json"))).isFalse();
        assertThat(Files.exists(home.resolve(".codex/hooks.json"))).isFalse();
        assertThat(Files.exists(repo.resolve(".claude/skills/black-box/SKILL.md")))
                .isFalse();
    }

    @Test
    void applyCreatesAndIdempotentlyUpdatesConfigFilesWhilePreservingExistingSettings() throws Exception {
        Path home = tempDir.resolve("home");
        Path repo = tempDir.resolve("repo");
        Path claudeSettings = home.resolve(".claude/settings.json");
        Files.createDirectories(claudeSettings.getParent());
        fixtureHooks(repo);
        Files.writeString(claudeSettings, """
                {
                  "theme": "dark",
                  "hooks": {
                    "SessionStart": [
                      {
                        "matcher": "startup",
                        "hooks": [
                          { "type": "command", "command": "echo existing" }
                        ]
                      }
                    ]
                  }
                }
                """, StandardCharsets.UTF_8);

        var first = planner.plan(home, repo, "http://127.0.0.1:8766", true);

        assertThat(first.mode()).isEqualTo("applied");
        assertThat(first.applied()).isTrue();
        assertThat(first.targets())
                .extracting(ClientOnboardingPlanner.TargetResult::status)
                .containsExactly("updated", "created", "created");

        JsonNode parsedClaude = mapper.readTree(claudeSettings.toFile());
        assertThat(parsedClaude.path("theme").asText()).isEqualTo("dark");
        assertThat(parsedClaude.path("hooks").path("SessionStart")).hasSize(2);
        assertThat(parsedClaude.path("hooks").path("SubagentStart")).hasSize(1);
        assertThat(parsedClaude.path("hooks").path("SubagentStop")).hasSize(1);
        assertThat(Files.readString(repo.resolve(".claude/skills/black-box/SKILL.md")))
                .contains("recallContext", "captureDecision", "captureHandoff");

        var second = planner.plan(home, repo, "http://127.0.0.1:8766", true);
        assertThat(second.targets())
                .extracting(ClientOnboardingPlanner.TargetResult::status)
                .containsExactly("unchanged", "unchanged", "unchanged");
    }

    @Test
    void standaloneJarSkipsMissingHookScriptsAndPreservesExistingConfigs() throws Exception {
        Path home = tempDir.resolve("home");
        Path repo = Files.createDirectory(tempDir.resolve("release"));
        Path settings = home.resolve(".claude/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, "{\"theme\":\"night\"}");
        var report = planner.plan(home, repo, "http://127.0.0.1:8766", true);
        assertThat(report.targets())
                .extracting(ClientOnboardingPlanner.TargetResult::status)
                .containsExactly("skipped_missing_hooks", "skipped_missing_hooks", "created");
        assertThat(report.targets().getFirst().message()).contains("--repo-root", "sba-recall-hook.sh");
        assertThat(Files.readString(settings)).isEqualTo("{\"theme\":\"night\"}");
        assertThat(home.resolve(".codex/hooks.json")).doesNotExist();
    }

    @Test
    void captureRequiresAnExecutableScriptAndCodexNeedsOnlyReadableRecall() throws Exception {
        Path repo = tempDir.resolve("source tree's copy");
        Path home = tempDir.resolve("home");
        fixtureHooks(repo);
        Path capture = repo.resolve("scripts/hooks/sba-agent-hook.sh");
        assertThat(capture.toFile().setExecutable(false, false)).isTrue();
        var report = planner.plan(home, repo, "http://127.0.0.1:8766", true);
        assertThat(report.targets())
                .extracting(ClientOnboardingPlanner.TargetResult::status)
                .containsExactly("skipped_missing_hooks", "created", "created");
        JsonNode codex = mapper.readTree(home.resolve(".codex/hooks.json").toFile());
        String command = codex.at("/hooks/SessionStart/0/hooks/0/command").asText();
        var process = new ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start();
        assertThat(process.waitFor()).isZero();
        assertThat(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .isEqualTo("fixture recall --client codex");
    }

    @Test
    void generatedCommandsFollowTheSelectedPortWithoutDuplicateHooks() throws Exception {
        Path repo = tempDir.resolve("source tree's copy");
        Path home = tempDir.resolve("home");
        fixtureHooks(repo);
        for (String script : List.of("sba-recall-hook.sh", "sba-agent-hook.sh")) {
            Files.writeString(
                    repo.resolve("scripts/hooks").resolve(script), "#!/bin/sh\nprintf '%s' \"$SBA_AGENTIC_URL\"\n");
        }
        Path claude = Files.createDirectories(home.resolve(".claude")).resolve("settings.json");
        Path codex = home.resolve(".codex/hooks.json");
        String legacy = "bash '" + repo.toString().replace("'", "'\"'\"'")
                + "/scripts/hooks/sba-recall-hook.sh' --client claude";
        Files.writeString(claude, """
                {"hooks":{"SessionStart":[{"matcher":"startup|resume","hooks":[
                {"type":"command","command":%s,"timeout":12},
                {"type":"command","command":"other-script"}]}]}}
                """.formatted(mapper.writeValueAsString(legacy)));

        for (String url : List.of("http://127.0.0.1:19191", "http://localhost:19192", "http://[::1]:19193")) {
            planner.plan(home, repo, url + "/", true);
            for (Path file : List.of(claude, codex)) {
                var hooks = mapper.readTree(file.toFile()).path("hooks");
                assertThat(hooks).hasSize(file.equals(claude) ? 3 : 1);
                for (JsonNode groups : hooks) {
                    assertThat(groups).hasSize(1);
                    String command = groups.at("/0/hooks/0/command").asText();
                    var builder = new ProcessBuilder("sh", "-c", command);
                    builder.environment().put("SBA_AGENTIC_URL", "ambient");
                    var process = builder.start();
                    assertThat(process.waitFor()).isZero();
                    assertThat(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                            .isEqualTo(url);
                }
            }
            var start = mapper.readTree(claude.toFile()).at("/hooks/SessionStart/0/hooks");
            assertThat(start).hasSize(2);
            assertThat(start.at("/0/timeout").asInt()).isEqualTo(12);
            assertThat(start.at("/1/command").asText()).isEqualTo("other-script");
        }
    }

    @Test
    void doesNotInstallUnauthenticatedHooksForARemoteMcpEndpoint() throws Exception {
        Path repo = tempDir.resolve("repo");
        Path home = tempDir.resolve("home");
        fixtureHooks(repo);

        var report = planner.plan(home, repo, "https://example.invalid", true);

        assertThat(report.targets())
                .extracting(ClientOnboardingPlanner.TargetResult::status)
                .containsExactly("skipped_hook_url", "skipped_hook_url", "created");
        assertThat(report.mcpEndpoint()).isEqualTo("https://example.invalid/mcp");
        assertThat(home).doesNotExist();

        var nested = planner.plan(home, repo, "https://example.invalid/one&two", false);
        assertThat(nested.mcpCommands().get("codex")).endsWith(" 'https://example.invalid/one&two/mcp'");
    }

    @Test
    void neverCopiesCredentialsOrQueryValuesIntoTheSkillOrRegistrationCommands() throws Exception {
        Path home = tempDir.resolve("home");
        Path repo = tempDir.resolve("repo");
        fixtureHooks(repo);
        for (String url : List.of(
                "https://sample:private-marker@example.invalid",
                "https://example.invalid/service?key=private-marker",
                "https://example.invalid/#private-marker",
                "https://example.invalid/invalid path/private-marker")) {
            assertThatThrownBy(() -> planner.plan(home, repo, url, true))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("private-marker")
                    .hasNoCause();
            assertThat(repo.resolve(".claude/skills/black-box/SKILL.md")).doesNotExist();
            assertThat(home).doesNotExist();
        }
    }

    @Test
    void skipsAmbiguousSettingsInsteadOfDiscardingClientData() throws Exception {
        Path repo = tempDir.resolve("repo");
        fixtureHooks(repo);
        Path home = tempDir.resolve("home");
        Path claude = Files.createDirectories(home.resolve(".claude")).resolve("settings.json");
        Path codex = Files.createDirectories(home.resolve(".codex")).resolve("hooks.json");
        for (String original : List.of("""
                {"hooks":["keep me"]}
                """, """
                {"hooks":{"SessionStart":{"custom":true}}}
                """, """
                {"hooks":{"SessionStart":[{"hooks":[]}, "keep me"]}}
                """, """
                {"hooks":{},"hooks":{"custom":[]}}
                """, """
                {"hooks":{}} {"extra":"unparsed"}
                """)) {
            Files.writeString(claude, original);
            Files.writeString(codex, original);

            var report = planner.plan(home, repo, "http://localhost:9001", true);

            assertThat(Files.readString(claude)).isEqualTo(original);
            assertThat(Files.readString(codex)).isEqualTo(original);
            assertThat(report.targets().subList(0, 2))
                    .extracting(ClientOnboardingPlanner.TargetResult::status)
                    .containsOnly("skipped_invalid_json");
        }
    }

    @Test
    void publishesCompletePrivateFilesWithoutTruncatingAnExistingCopy() throws Exception {
        Path repo = tempDir.resolve("repo");
        fixtureHooks(repo);
        Path home = tempDir.resolve("home");
        Path claude = Files.createDirectories(home.resolve(".claude")).resolve("settings.json");
        String original = "{\"theme\":\"dark\"}";
        Files.writeString(claude, original);
        Path backup = Files.createLink(tempDir.resolve("saved-settings"), claude);

        planner.plan(home, repo, "http://localhost:9001", true);

        assertThat(Files.readString(backup)).isEqualTo(original);
        assertThat(mapper.readTree(claude.toFile()).path("theme").asText()).isEqualTo("dark");
        for (Path file : List.of(claude, home.resolve(".codex/hooks.json"))) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
                    .isEqualTo("rw-------");
        }
    }

    private void fixtureHooks(Path repo) throws Exception {
        Path hooks = Files.createDirectories(repo.resolve("scripts/hooks"));
        Files.writeString(hooks.resolve("sba-recall-hook.sh"), "printf 'fixture recall %s %s' \"$1\" \"$2\"");
        Path capture = Files.writeString(hooks.resolve("sba-agent-hook.sh"), "#!/bin/sh\nexit 0\n");
        assertThat(capture.toFile().setExecutable(true)).isTrue();
    }

    @Test
    void refusesToOverwriteMalformedJsonDotfiles() throws Exception {
        Path home = tempDir.resolve("home");
        Path repo = tempDir.resolve("repo");
        Path claudeSettings = home.resolve(".claude/settings.json");
        Files.createDirectories(claudeSettings.getParent());
        fixtureHooks(repo);
        Files.writeString(claudeSettings, "{not valid json", StandardCharsets.UTF_8);

        var report = planner.plan(home, repo, "http://127.0.0.1:8766", true);

        assertThat(report.targets().getFirst().status()).isEqualTo("skipped_invalid_json");
        assertThat(Files.readString(claudeSettings, StandardCharsets.UTF_8)).isEqualTo("{not valid json");
    }
}
