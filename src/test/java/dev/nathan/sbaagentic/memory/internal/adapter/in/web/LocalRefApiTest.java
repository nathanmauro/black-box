package dev.nathan.sbaagentic.memory.internal.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.SbaAgenticApplication;
import dev.nathan.sbaagentic.memory.internal.application.ReportedBroadcastActor;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalCommitReachability.Binding;
import dev.nathan.sbaagentic.memory.internal.application.port.LocalRefProofs;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class LocalRefApiTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROJECT = "/fixture/local-ref";
    private static final String REF = "refs/heads/main";
    private static final String ROOT = "/api/broadcasts";

    @TempDir
    Path temp;

    private final String token = UUID.randomUUID().toString();
    private final HttpClient client = HttpClient.newHttpClient();

    protected List<String> database() throws Exception {
        return List.of("--spring.profiles.active=offline", "--spring.datasource.url=jdbc:sqlite:" + temp.resolve("db"));
    }

    @Test
    void sameDatabaseServersBindCloseAndReplayOneImmutableGeneration() throws Exception {
        Path repo = Files.createDirectory(temp.resolve("repo"));
        try {
            Process probe = new ProcessBuilder("git", "--no-lazy-fetch", "version").start();
            Assumptions.assumeTrue(probe.waitFor() == 0, "Optional offline Git plumbing unavailable");
        } catch (IOException ex) {
            Assumptions.abort("Optional Git executable unavailable");
        }
        git(repo, "init", "--initial-branch=main");
        git(repo, "commit", "--allow-empty", "-m", "Baseline");
        String baseline = git(repo, "rev-parse", "HEAD");
        git(repo, "switch", "-c", "feature");
        git(repo, "commit", "--allow-empty", "-m", "Source");
        String source = git(repo, "rev-parse", "HEAD");
        git(repo, "commit", "--allow-empty", "-m", "Other");
        String other = git(repo, "rev-parse", "HEAD");

        assertDefaultInert(repo);
        try (var first = server(repo, true);
                var second = server(repo, true)) {
            int a = first.getWebServer().getPort();
            int b = second.getWebServer().getPort();
            var created = set(a, PROJECT, "work", "tentacle");
            String id = created.get("id").asText();
            String version = created.get("updatedAt").asText();
            String base = ROOT + "/" + id + "/local-ref/";
            Map<String, String> check =
                    Map.of("expectedUpdatedAt", version, "source", "fixture", "clientSessionId", "private-checker");
            assertThat(post(a, base + "check", check, false).statusCode()).isEqualTo(401);
            assertThat(post(a, base + "check", check, true).statusCode()).isEqualTo(409);
            var armReply = arm(a, created, REF, source);
            assertThat(armReply.statusCode()).isEqualTo(200);
            assertThat(armReply.headers().firstValue("Cache-Control")).contains("no-store");
            JsonNode original = json(arm(b, created, REF, source), 200);
            assertThat(original.get("projectScope").asText()).isEqualTo(PROJECT);
            assertThat(original.get("repositoryId").asText()).matches("[a-f0-9]{64}");
            assertThat(original.get("baselineCommit").asText()).isEqualTo(baseline);
            assertThat(arm(b, created, REF, other).statusCode()).isEqualTo(409);
            assertThat(json(post(a, base + "check", check, true), 200)
                            .get("observedTip")
                            .isNull())
                    .isTrue();

            // A later event may describe a command that ran before arming. Receipts never resolve this condition.
            json(
                    post(
                            b,
                            "/api/events",
                            Map.of(
                                    "source",
                                    "manual",
                                    "clientSessionId",
                                    "different-session",
                                    "cwd",
                                    PROJECT,
                                    "eventType",
                                    "PostToolUse",
                                    "toolName",
                                    "Bash",
                                    "toolInput",
                                    Map.of("command", "git merge feature"),
                                    "toolOutput",
                                    Map.of("exit_code", 0),
                                    "observedAt",
                                    "2000-01-01T00:00:00Z"),
                            true),
                    200);
            assertThat(json(post(a, base + "check", check, true), 200)
                            .get("observedTip")
                            .isNull())
                    .isTrue();
            var wrong = set(a, "/fixture/unregistered", "work", "tentacle");
            assertThat(arm(b, wrong, REF, source).statusCode()).isEqualTo(409);
            String redactedRef = "refs/heads/ghp_" + "X".repeat(36);
            git(repo, "update-ref", redactedRef, baseline);
            var privateRef = set(a, PROJECT, "redaction", "tentacle");
            var denied = arm(b, privateRef, redactedRef, source);
            assertThat(denied.statusCode()).isEqualTo(409);
            assertThat(denied.body()).doesNotContain(redactedRef);
            assertThat(first.getBean(JdbcTemplate.class)
                            .queryForObject(
                                    "SELECT count(*) FROM broadcast_local_ref_proofs WHERE target_ref = ?",
                                    Integer.class,
                                    redactedRef))
                    .isZero();
            var hazard = set(a, PROJECT, "different-kind", "hazard");
            assertThat(arm(b, hazard, REF, source).statusCode()).isEqualTo(409);

            var raced = set(a, PROJECT, "competing", "tentacle");
            try (var pool = Executors.newFixedThreadPool(4)) {
                List<Callable<HttpResponse<String>>> arms = IntStream.range(0, 8)
                        .mapToObj(i -> (Callable<HttpResponse<String>>)
                                () -> arm(i % 2 == 0 ? a : b, raced, REF, i % 2 == 0 ? source : other))
                        .toList();
                var replies = pool.invokeAll(arms);
                List<Integer> statuses = new ArrayList<>();
                for (var reply : replies) {
                    statuses.add(reply.get().statusCode());
                }
                assertThat(statuses).containsExactlyInAnyOrder(200, 200, 200, 200, 409, 409, 409, 409);
            }
            var stale = set(a, PROJECT, "version-race", "tentacle");
            json(arm(a, stale, REF, source), 200);
            Binding old = new Binding(
                    stale.get("id").asText(),
                    Instant.parse(stale.get("updatedAt").asText()),
                    PROJECT);
            LocalRefProofs store = first.getBean(LocalRefProofs.class);
            var staleProof = store.find(old).orElseThrow();
            // A transaction failure after recording both facts must expose neither of them.
            new TransactionTemplate(first.getBean(PlatformTransactionManager.class)).executeWithoutResult(tx -> {
                assertThat(store.closeIfOpen(
                                        staleProof, Optional.of(source), Instant.now(), ReportedBroadcastActor.UNKNOWN)
                                .observedTip())
                        .isEqualTo(source);
                tx.setRollbackOnly();
            });
            assertThat(store.find(old).orElseThrow().observedTip()).isNull();
            var refresh = set(b, PROJECT, "version-race", "tentacle");
            assertThat(refresh.get("id")).isEqualTo(stale.get("id"));
            assertThat(refresh.get("updatedAt")).isNotEqualTo(stale.get("updatedAt"));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.closeIfOpen(
                            staleProof, Optional.of(source), Instant.now(), ReportedBroadcastActor.UNKNOWN))
                    .hasMessageContaining("generation");

            git(repo, "update-ref", REF, other, baseline);
            try (var pool = Executors.newFixedThreadPool(4)) {
                var replies = pool.invokeAll(IntStream.range(0, 8)
                        .mapToObj(i -> (Callable<JsonNode>) () ->
                                json(post(i % 2 == 0 ? a : b, base + "check", check, true), 200))
                        .toList());
                JsonNode proved = replies.getFirst().get();
                assertThat(proved.get("sourceCommit").asText()).isEqualTo(source);
                assertThat(proved.get("observedTip").asText()).isEqualTo(other);
                assertThat(proved.get("resolvedAt").isTextual()).isTrue();
                for (var reply : replies) {
                    assertThat(reply.get()).isEqualTo(proved);
                }
            }
            assertThat(first.getBean(JdbcTemplate.class)
                            .queryForObject("SELECT cleared_by FROM project_broadcasts WHERE id = ?", String.class, id))
                    .isEqualTo("local-ref");
            var retry = json(
                    post(
                            a,
                            base + "check",
                            Map.of("expectedUpdatedAt", version, "source", "other", "clientSessionId", "ignored"),
                            true),
                    200);
            assertThat(retry.toString()).doesNotContain("private-checker", "ignored", "clearingSource");
            assertThat(first.getBean(JdbcTemplate.class)
                            .queryForMap(
                                    "SELECT closure_method,clearing_source,clearing_client_session_id FROM"
                                            + " project_broadcasts WHERE id=?",
                                    id))
                    .containsEntry("closure_method", "local-ref")
                    .containsEntry("clearing_source", "fixture")
                    .containsEntry("clearing_client_session_id", "private-checker");
            var reopened = set(b, PROJECT, "work", "tentacle");
            assertThat(reopened.get("id").asText()).isNotEqualTo(id);
            assertThat(arm(b, reopened, REF, source).statusCode()).isEqualTo(409);
            json(post(a, base + "check", check, true), 200);
            assertThat(first.getBean(JdbcTemplate.class)
                            .queryForObject(
                                    "SELECT count(*) FROM project_broadcasts WHERE id = ? AND cleared_at IS NULL",
                                    Integer.class,
                                    reopened.get("id").asText()))
                    .isOne();
        }
    }

    private void assertDefaultInert(Path repo) throws Exception {
        try (var disabled = server(repo, false);
                var cx = disabled.getBean(javax.sql.DataSource.class).getConnection();
                var tables = cx.getMetaData().getTables(null, cx.getSchema(), "broadcast_local_ref_proofs", null)) {
            assertThat(tables.next()).isFalse();
            assertThat(post(
                                    disabled.getWebServer().getPort(),
                                    ROOT + "/id/local-ref/check",
                                    Map.of("expectedUpdatedAt", Instant.EPOCH.toString()),
                                    true)
                            .statusCode())
                    .isEqualTo(404);
        }
    }

    private ServletWebServerApplicationContext server(Path repo, boolean enabled) throws Exception {
        List<String> args = new ArrayList<>(database());
        args.addAll(List.of(
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--logging.level.root=WARN",
                "--sba.elasticsearch.enabled=false",
                "--sba.summary.backend=none",
                "--SBA_AUTH_ENABLED=true",
                "--SBA_AUTH_PASSWORD=" + UUID.randomUUID(),
                "--SBA_AUTH_API_TOKEN=" + token,
                "--sba.broadcasts.local-ref.enabled=" + enabled,
                "--sba.broadcasts.local-ref.repositories[" + PROJECT + "]=" + repo));

        return (ServletWebServerApplicationContext)
                new SpringApplicationBuilder(SbaAgenticApplication.class).run(args.toArray(String[]::new));
    }

    private JsonNode set(int port, String project, String key, String kind) throws Exception {
        return json(
                post(
                        port,
                        ROOT,
                        Map.of(
                                "repo",
                                project,
                                "key",
                                key,
                                "kind",
                                kind,
                                "message",
                                "Fixture",
                                "source",
                                "manual",
                                "clientSessionId",
                                "fixture"),
                        true),
                200);
    }

    private HttpResponse<String> arm(int port, JsonNode row, String ref, String source) throws Exception {
        return post(
                port,
                ROOT + "/" + row.get("id").asText() + "/local-ref/arm",
                Map.of("expectedUpdatedAt", row.get("updatedAt").asText(), "ref", ref, "sourceCommit", source),
                true);
    }

    private HttpResponse<String> post(int port, String path, Object body, boolean auth) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (auth) {
            request.header("Authorization", "Bearer " + token);
        }

        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> reply, int status) throws Exception {
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(status);

        return JSON.readTree(reply.body());
    }

    private static String git(Path repo, String... args) throws Exception {
        List<String> argv = new ArrayList<>(List.of(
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
        argv.addAll(List.of(args));
        ProcessBuilder manager = new ProcessBuilder(argv).redirectErrorStream(true);
        manager.environment().putAll(Map.of("GIT_CONFIG_NOSYSTEM", "1", "GIT_CONFIG_GLOBAL", "/dev/null"));
        Process child = manager.start();
        String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(child.waitFor()).as(output).isZero();

        return output.strip();
    }
}
