package dev.nathan.sbaagentic.memory.internal.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.recording.BranchHandoffs;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;

/** Broadcasts over REST and MCP, and their attachment to recall, on an isolated temp database. */
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        properties = {
            "sba.local-ai.enabled=false",
            "sba.elasticsearch.enabled=false",
            "sba.judge.api-key=fixtureBroadcastActorCanary",
            "fixture.audit-secret=growKey7",
            "sba.memory.embedding.enabled=false"
        })
@AutoConfigureMockMvc
class BroadcastApiTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    ToolCallbackProvider callbacks;

    @Test
    void configuredActorValueIsRejectedAndPrivateReviewFieldsStayOffTheWire(@Autowired JdbcTemplate jdbc)
            throws Exception {
        String repo = uniqueRepo();
        String secret = "fixtureBroadcastActorCanary";
        String body = body(repo, "work", "tentacle", "Task");
        mockMvc.perform(put("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("s-1", secret)))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM project_broadcasts WHERE project_scope=?", Integer.class, repo))
                .isZero();
        JsonNode row = json(mockMvc.perform(put("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        Map<String, Object> review = new java.util.HashMap<>(Map.of(
                "expectedUpdatedAt",
                row.path("updatedAt").asText(),
                "action",
                "resolve",
                "source",
                "fixture",
                "clientSessionId",
                secret));
        var path = "/api/broadcasts/" + row.path("id").asText() + "/review";
        mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(review)))
                .andExpect(status().isBadRequest());
        review.put("clientSessionId", "private-review-session");
        var reply = mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(review)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(reply)
                .doesNotContain("private-review-session", "openingSource", "clearingClientSessionId", "closureMethod");
    }

    @Test
    void sessionStartIsScopedAndSubagentsReceiveOnlyActiveHazards() throws Exception {
        String project = uniqueRepo();
        set(project, "lock", "hazard", "Capture in progress.");
        set(project, "shape", "invariant", "Preserve exact IDs.");
        mockMvc.perform(get("/api/broadcasts/session-start")
                        .param("project", project)
                        .param("subagent", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").value(1))
                .andExpect(jsonPath("$.context").value("hazard [lock] Capture in progress."));
        mockMvc.perform(get("/api/broadcasts/session-start").param("project", uniqueRepo()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").value(0))
                .andExpect(jsonPath("$.context").value(""));
        mockMvc.perform(get("/api/broadcasts/session-start")).andExpect(status().isBadRequest());
    }

    @Test
    void mcpSetAndHttpClearStoreOnlyMaskedTextAndCountThePasses(
            @Autowired JdbcTemplate jdbc, @Autowired dev.nathan.sbaagentic.recording.RecordingDiagnostics diagnostics)
            throws Exception {
        String repo = uniqueRepo();
        String secret = "fixtureBroadcastActorCanary";
        long before = diagnostics.redaction().ingest().redacted();
        String ordinary = "Review the café build → v2 [CI].";
        JsonNode row = json(callback("setBroadcast")
                .call(objectMapper.writeValueAsString(
                        Map.of("repo", repo, "key", "gate", "kind", "hazard", "message", ordinary + " " + secret))));
        assertThat(row.path("message").asText()).isEqualTo(ordinary + " [REDACTED]");
        String context = mockMvc.perform(get("/api/broadcasts/session-start").param("project", repo))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(context).contains("[REDACTED]").doesNotContain(secret);
        var cleared = json(mockMvc.perform(delete("/api/broadcasts")
                        .param("repo", repo)
                        .param("key", "gate")
                        .param("reason", "Build passed " + secret))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        assertThat(cleared.path("broadcast").path("clearReason").asText()).isEqualTo("Build passed [REDACTED]");
        assertThat(jdbc.queryForMap(
                        "SELECT message,clear_reason FROM project_broadcasts WHERE id=?",
                        row.path("id").asText()))
                .containsEntry("message", ordinary + " [REDACTED]")
                .containsEntry("clear_reason", "Build passed [REDACTED]");
        assertThat(diagnostics.redaction().ingest().redacted() - before).isEqualTo(2);

        set(repo, "plain", "invariant", ordinary);
        var unchanged = json(callback("clearBroadcast")
                .call(objectMapper.writeValueAsString(Map.of("repo", repo, "key", "plain", "reason", ordinary))));
        assertThat(unchanged.path("broadcast").path("message").asText()).isEqualTo(ordinary);
        assertThat(unchanged.path("broadcast").path("clearReason").asText()).isEqualTo(ordinary);
    }

    @Test
    void maskingNearTheMessageAndReasonLimitsPreservesUnicodeBoundaries() throws Exception {
        String repo = uniqueRepo();
        String shortSecret = "growKey7";
        String boundary = "x".repeat(268) + shortSecret + "a🧭b";
        var row = json(callback("setBroadcast")
                .call(objectMapper.writeValueAsString(
                        Map.of("repo", repo, "key", "size", "kind", "hazard", "message", boundary))));
        assertThat(row.path("message").asText()).isEqualTo("x".repeat(268) + "[REDACTED]a");
        String reason = "x".repeat(488) + shortSecret + "a🧭b";
        var closed = json(callback("clearBroadcast")
                .call(objectMapper.writeValueAsString(Map.of("repo", repo, "key", "size", "reason", reason))));
        assertThat(closed.path("broadcast").path("clearReason").asText()).isEqualTo("x".repeat(488) + "[REDACTED]a");
    }

    @Autowired
    BranchHandoffs branchHandoffs;

    @Test
    void nestedStateUsesOnlyAncestorComponentsAndEquivalentCheckoutRoots() throws Exception {
        String parent = "/projects/" + UUID.randomUUID();
        String root = parent + "/repo";
        String checkout = parent + "/linked checkout";
        String leaf = checkout + "/module/child";
        mockMvc.perform(put("/api/project-aliases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("aliasKey", checkout, "canonicalKey", root))))
                .andExpect(status().isOk());
        set(root, "root", "hazard", "Root lock");
        set(root + "/module", "parent", "invariant", "Module contract");
        set(leaf, "leaf", "invariant", "Local contract");
        for (String other : List.of(parent, checkout + "/module-sibling", root + "/other", root + "-other")) {
            set(other, "outside", "hazard", "Unrelated");
        }
        mockMvc.perform(post("/api/handoffs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "source",
                                "manual",
                                "clientSessionId",
                                "nested-fixture",
                                "repo",
                                root,
                                "branch",
                                "topic",
                                "contextSummary",
                                "Scoped",
                                "nextAction",
                                "Review branch"))))
                .andExpect(status().isOk());
        var response = mockMvc.perform(get("/api/broadcasts/session-start")
                        .param("project", leaf)
                        .param("repoRoot", checkout)
                        .param("branch", "topic"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").value(4))
                .andReturn()
                .getResponse();
        assertThat(objectMapper
                        .readTree(response.getContentAsString())
                        .path("context")
                        .asText())
                .contains("Root lock", "Module contract", "Local contract", "Review branch")
                .doesNotContain("Unrelated");
        mockMvc.perform(get("/api/broadcasts/session-start")
                        .param("project", leaf)
                        .param("repoRoot", checkout)
                        .param("subagent", "true")
                        .param("branch", "topic"))
                .andExpect(jsonPath("$.items").value(1))
                .andExpect(jsonPath("$.context").value("hazard [root] Root lock"));
        mockMvc.perform(get("/api/broadcasts/session-start").param("project", leaf))
                .andExpect(jsonPath("$.items").value(1))
                .andExpect(jsonPath("$.context").value("invariant [leaf] Local contract"));
        for (String invalid : List.of(parent + "/linked", "/", ".", checkout + "/..", checkout + "/./module")) {
            mockMvc.perform(get("/api/broadcasts/session-start")
                            .param("project", leaf)
                            .param("repoRoot", invalid))
                    .andExpect(status().isBadRequest());
        }
        mockMvc.perform(get("/api/broadcasts/session-start")
                        .param("project", checkout + "/module/../other")
                        .param("repoRoot", checkout))
                .andExpect(status().isBadRequest());
    }

    @Test
    void parentStateUsesOnlyTheCurrentBranchAndProjectAliases() throws Exception {
        String repo = uniqueRepo();
        String alias = uniqueRepo();
        String branch = "topic/one&two";
        mockMvc.perform(put("/api/project-aliases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("aliasKey", alias, "canonicalKey", repo))))
                .andExpect(status().isOk());
        set(repo, "lock", "hazard", "Writer busy.");
        set(repo, "stable", "invariant", "Preserve IDs.");
        String capture = objectMapper.writeValueAsString(Map.of(
                "source",
                "manual",
                "clientSessionId",
                "branch-owner",
                "repo",
                alias + "/",
                "branch",
                branch,
                "contextSummary",
                "Fixture",
                "nextAction",
                "Check\nthe result."));
        JsonNode handoff = json(callback("captureHandoff").call(capture));
        assertThat(handoff.path("eventId").asText()).isNotBlank();
        mockMvc.perform(get("/api/broadcasts/session-start")
                        .param("project", repo)
                        .param("branch", branch))
                .andExpect(jsonPath("$.items").value(3))
                .andExpect(jsonPath("$.context")
                        .value("hazard [lock] Writer busy.\nnext Check the result.\ninvariant [stable] Preserve IDs."));
        mockMvc.perform(get("/api/broadcasts/session-start")
                        .param("project", repo)
                        .param("branch", "other"))
                .andExpect(jsonPath("$.items").value(2));
        mockMvc.perform(get("/api/broadcasts/session-start")
                        .param("project", repo)
                        .param("branch", branch)
                        .param("subagent", "true"))
                .andExpect(jsonPath("$.items").value(1));
        mockMvc.perform(get("/api/broadcasts/session-start")
                        .param("project", uniqueRepo())
                        .param("branch", branch))
                .andExpect(jsonPath("$.items").value(0));

        mockMvc.perform(post("/api/handoffs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "source",
                                "manual",
                                "clientSessionId",
                                "branch-finished",
                                "repo",
                                repo,
                                "branch",
                                branch,
                                "contextSummary",
                                "All clear."))))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/broadcasts/session-start")
                        .param("project", repo)
                        .param("branch", branch))
                .andExpect(jsonPath("$.items").value(2));
    }

    @Test
    void exactCutoffsAndStreamOrderSurviveRetriedAndLateCaptures() throws Exception {
        String repo = uniqueRepo();
        Instant end = Instant.parse("2025-08-08T00:00:00.123456789Z");
        Instant start = end.minus(Duration.ofDays(3));
        handoffAt(repo, start.minusNanos(1), "expired");
        handoffAt(repo, end.plusNanos(1), "future");
        assertThat(branchHandoffs.nextAction(List.of(repo), "work", start, end)).isEmpty();
        handoffAt(repo, start, "inclusive start");
        assertThat(branchHandoffs.nextAction(List.of(repo), "work", start, end)).contains("inclusive start");
        handoffAt(repo, end, "first");
        handoffAt(repo, end, "winner");
        handoffAt(repo, end.minusNanos(1), "late arrival");
        assertThat(branchHandoffs.nextAction(List.of(repo), "work", start, end)).contains("winner");
    }

    private void handoffAt(String repo, Instant observed, String next) throws Exception {
        var event = Map.of(
                "source",
                "manual",
                "clientSessionId",
                "branch-fixture",
                "eventType",
                "Handoff",
                "cwd",
                repo,
                "observedAt",
                observed.toString(),
                "metadata",
                Map.of("kind", "handoff", "branch", "work", "nextAction", next));
        String delivery = objectMapper.writeValueAsString(
                Map.of("captureId", UUID.randomUUID().toString(), "event", event));
        for (boolean replay : List.of(false, true)) {
            mockMvc.perform(post("/api/events/idempotent")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(delivery))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.replayed").value(replay));
        }
    }

    @Test
    void capFollowsAliasMergesAndDuplicateHistoricalKeysStayIndividuallyAddressable() throws Exception {
        String root = uniqueRepo();
        String alias = uniqueRepo();
        set(root, "shared", "tentacle", "Root thread");
        set(alias, "shared", "tentacle", "Alias thread");
        for (int i = 0; i < 5; i++) {
            set(i % 2 == 0 ? root : alias, "thread-" + i, "tentacle", "Existing thread");
        }
        mockMvc.perform(put("/api/project-aliases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("aliasKey", alias, "canonicalKey", root))))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(alias, "eighth", "tentacle", "New thread")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.oldest[0].key").value("shared"))
                .andExpect(jsonPath("$.error.oldest[1].key").value("shared"));
        mockMvc.perform(delete("/api/broadcasts").param("repo", alias).param("key", "shared"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleared").value(true))
                .andExpect(jsonPath("$.projectScope").value(alias));
        mockMvc.perform(delete("/api/broadcasts").param("repo", alias).param("key", "shared"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleared").value(false));
        set(root, "eighth", "tentacle", "New thread");
        mockMvc.perform(get("/api/broadcasts").param("project", alias))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(7));
    }

    @Test
    void eighthTentacleReportsThreeOldestAndAllowsRefreshClearAndRetry() throws Exception {
        String repo = uniqueRepo();
        for (int i = 0; i < 7; i++) {
            set(repo, "loop-" + i, "tentacle", "Open thread " + i);
        }
        set(repo, "loop-0", "tentacle", "Refreshed oldest thread");
        set(repo, "outside-limit", "hazard", "Separate notice");
        set(uniqueRepo(), "separate", "tentacle", "Different project");

        mockMvc.perform(put("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(repo, "eighth", "tentacle", "Another thread")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.type").value("open_tentacle_limit"))
                .andExpect(jsonPath("$.error.oldest.length()").value(3))
                .andExpect(jsonPath("$.error.oldest[0].key").value("loop-0"))
                .andExpect(jsonPath("$.error.oldest[1].key").value("loop-1"))
                .andExpect(jsonPath("$.error.oldest[2].key").value("loop-2"));

        mockMvc.perform(delete("/api/broadcasts").param("repo", repo).param("key", "loop-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleared").value(true));
        set(repo, "eighth", "tentacle", "Another thread");
    }

    @Test
    void putAndPostUpsertByKeyAndGetListsTheOpenSet() throws Exception {
        String repo = uniqueRepo();

        mockMvc.perform(put("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(repo, "dirty-main", "hazard", "Main has uncommitted edits.")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.key").value("dirty-main"))
                .andExpect(jsonPath("$.kind").value("hazard"))
                .andExpect(jsonPath("$.severity").value("warn"))
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.projectScope").value(repo));
        mockMvc.perform(post("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(repo, "dirty-main", "hazard", "Main is clean except one file.")))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/broadcasts").param("project", repo))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.broadcasts[0].message").value("Main is clean except one file."));
    }

    @Test
    void deleteAndPostClearAreIdempotent() throws Exception {
        String repo = uniqueRepo();
        set(repo, "lock-a", "hazard", "Lock A.");
        set(repo, "lock-b", "hazard", "Lock B.");

        mockMvc.perform(delete("/api/broadcasts")
                        .param("repo", repo)
                        .param("key", "lock-a")
                        .param("reason", "released"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleared").value(true))
                .andExpect(jsonPath("$.broadcast.clearReason").value("released"));
        mockMvc.perform(delete("/api/broadcasts").param("repo", repo).param("key", "lock-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleared").value(false));

        String clear = """
            {"source":"codex","clientSessionId":"s-9","repo":"%s","key":"lock-b","reason":"done"}
            """.formatted(repo);
        mockMvc.perform(post("/api/broadcasts/clear")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clear))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleared").value(true))
                .andExpect(jsonPath("$.broadcast.clearedBy").value("codex:s-9"));
        mockMvc.perform(post("/api/broadcasts/clear")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(clear))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleared").value(false));

        mockMvc.perform(get("/api/broadcasts").param("project", repo))
                .andExpect(jsonPath("$.count").value(0));
        mockMvc.perform(get("/api/broadcasts").param("project", repo).param("includeCleared", "true"))
                .andExpect(jsonPath("$.count").value(2));
    }

    @Test
    void reviewingAnOpenRowPreservesItsStateAndCannotAffectANewRowWithTheSameKey() throws Exception {
        String repo = uniqueRepo();
        String fixture = objectMapper.writeValueAsString(Map.of(
                "repo",
                repo,
                "key",
                "open-thread",
                "kind",
                "tentacle",
                "message",
                "Investigate indexing.",
                "severity",
                "warn",
                "source",
                "codex",
                "clientSessionId",
                "agent-a",
                "ttlHours",
                12,
                "followUpAt",
                "2000-01-01"));
        JsonNode original = json(mockMvc.perform(post("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        JsonNode renewed = json(mockMvc.perform(reviewRequest(original, "renew"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stale").value(false))
                .andReturn()
                .getResponse()
                .getContentAsString());
        for (String field : new String[] {
            "id", "createdAt", "projectScope", "key", "kind", "message", "severity", "source", "clientSessionId"
        }) {
            assertThat(renewed.get(field)).isEqualTo(original.get(field));
        }
        Instant updated = Instant.parse(renewed.path("updatedAt").asText());
        assertThat(Duration.between(
                        updated, Instant.parse(renewed.path("expiresAt").asText())))
                .isEqualTo(Duration.ofHours(12));
        assertThat(Duration.between(
                        updated, Instant.parse(renewed.path("followUpAt").asText())))
                .isEqualTo(Duration.ofHours(72));

        mockMvc.perform(reviewRequest(original, "abandon")).andExpect(status().isConflict());
        mockMvc.perform(reviewRequest(renewed, "unexpected")).andExpect(status().isBadRequest());
        mockMvc.perform(reviewRequest(renewed, "resolve"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clearReason").value("resolved"));
        JsonNode replacement = json(mockMvc.perform(post("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        assertThat(replacement.get("id")).isNotEqualTo(original.get("id"));
        mockMvc.perform(reviewRequest(renewed, "renew")).andExpect(status().isConflict());
        mockMvc.perform(reviewRequest(renewed, "abandon")).andExpect(status().isConflict());
        mockMvc.perform(reviewRequest(replacement, "abandon"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clearedBy").value("manual"))
                .andExpect(jsonPath("$.clearReason").value("abandoned"));
    }

    private RequestBuilder reviewRequest(JsonNode row, String action) throws Exception {
        return post("/api/broadcasts/{id}/review", row.path("id").asText())
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(
                        Map.of("expectedUpdatedAt", row.path("updatedAt").asText(), "action", action)));
    }

    @Test
    void tentacleListingSpansProjectsAndFiltersByKind() throws Exception {
        String first = uniqueRepo();
        String second = uniqueRepo();
        set(first, "spike", "tentacle", "Vector spike unmerged.");
        set(second, "tangent", "tentacle", "Hook rewrite paused.");
        set(second, "freeze", "invariant", "API frozen.");

        JsonNode tentacles = json(mockMvc.perform(get("/api/broadcasts")
                                .param("kind", "tentacle")
                                .param("allProjects", "true")
                                .param("limit", "200"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString())
                .path("broadcasts");

        assertThat(tentacles.findValuesAsText("key"))
                .contains("spike", "tangent")
                .doesNotContain("freeze");

        // Fresh tentacles are not stale under the default threshold.
        JsonNode stale = json(mockMvc.perform(get("/api/broadcasts")
                                .param("staleOnly", "true")
                                .param("allProjects", "true"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString())
                .path("broadcasts");
        assertThat(stale.findValuesAsText("key")).doesNotContain("spike", "tangent");
    }

    @Test
    void invalidRequestsAreBadRequests() throws Exception {
        mockMvc.perform(get("/api/broadcasts")).andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(uniqueRepo(), "Not A Slug!", "hazard", "Message.")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_argument"));
        mockMvc.perform(put("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(uniqueRepo(), "too-long", "hazard", "x".repeat(281))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void recallAttachesTheProjectsBroadcastsWithinTheCap() throws Exception {
        String repo = uniqueRepo();
        set(repo, "stop", "hazard", "Release in progress; do not rebase.");
        set(repo, "thread", "tentacle", "Half-done migration in a worktree.");
        for (int i = 0; i < 9; i++) {
            set(repo, "fact-" + i, "invariant", "Standing fact number " + i + ".");
        }
        set(uniqueRepo(), "elsewhere", "hazard", "Belongs to another project.");

        JsonNode explicit = json(mockMvc.perform(get("/api/recall").param("project", repo))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        JsonNode legacy = json(mockMvc.perform(get("/api/recall").param("scope", repo))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        JsonNode topic = json(mockMvc.perform(get("/api/recall").param("scope", "release"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());

        for (JsonNode recall : new JsonNode[] {explicit, legacy}) {
            JsonNode broadcasts = recall.path("broadcasts");
            assertThat(broadcasts.size()).isEqualTo(8);
            assertThat(recall.path("broadcastsOmitted").asInt()).isEqualTo(3);
            assertThat(broadcasts.get(0).path("key").asText()).isEqualTo("stop");
            assertThat(broadcasts.get(1).path("key").asText()).isEqualTo("thread");
            assertThat(broadcasts.findValuesAsText("key")).doesNotContain("elsewhere");
            assertThat(totalChars(broadcasts)).isLessThanOrEqualTo(1_500);
        }
        assertThat(topic.path("broadcasts").size()).isZero();
    }

    @Test
    void legacyHazardsCanBeReattestedFromHistoryThroughAnAlias(@Autowired JdbcTemplate jdbc) throws Exception {
        String alias = uniqueRepo();
        String repo = uniqueRepo();
        var written = json(callback("setBroadcast")
                .call(objectMapper.writeValueAsString(Map.of(
                        "source",
                        "manual",
                        "clientSessionId",
                        "hazard-fixture",
                        "repo",
                        alias,
                        "key",
                        "lock",
                        "kind",
                        "hazard",
                        "message",
                        "Release in progress",
                        "ttlHours",
                        0))));
        String id = written.path("id").asText();
        assertThat(written.path("expiresAt")
                        .decimalValue()
                        .subtract(written.path("updatedAt").decimalValue()))
                .isEqualByComparingTo("172800");
        mockMvc.perform(put("/api/project-aliases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("canonicalKey", repo, "aliasKey", alias))))
                .andExpect(status().isOk());
        String historical = "2020-03-01T12:30:00.000Z";
        jdbc.update(
                "UPDATE project_broadcasts SET created_at = ?, updated_at = ?, expires_at = NULL WHERE id = ?",
                historical,
                historical,
                id);

        String params = objectMapper.writeValueAsString(Map.of("project", repo));
        assertThat(json(callback("listBroadcasts").call(params)).path("count").asInt())
                .isZero();
        assertThat(json(callback("recallContext").call(params))
                        .path("broadcasts")
                        .size())
                .isZero();
        mockMvc.perform(get("/api/broadcasts/session-start")
                        .param("project", alias)
                        .param("subagent", "true"))
                .andExpect(jsonPath("$.items").value(0));
        mockMvc.perform(get("/api/broadcasts").param("project", repo).param("includeCleared", "true"))
                .andExpect(jsonPath("$.broadcasts[0].id").value(id))
                .andExpect(jsonPath("$.broadcasts[0].status").value("expired"))
                .andExpect(jsonPath("$.broadcasts[0].expiresAt").value("2020-03-03T12:30:00Z"));
        String body = objectMapper.writeValueAsString(Map.of("action", "renew", "expectedUpdatedAt", historical));
        var renewed = json(mockMvc.perform(post("/api/broadcasts/{id}/review", id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andReturn()
                .getResponse()
                .getContentAsString());
        assertThat(Instant.parse(renewed.path("expiresAt").asText()))
                .isEqualTo(Instant.parse(renewed.path("updatedAt").asText()).plus(Duration.ofHours(48)));
        mockMvc.perform(post("/api/broadcasts/{id}/review", id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict());
        assertThat(json(callback("recallContext").call(params))
                        .path("broadcasts")
                        .get(0)
                        .path("key")
                        .asText())
                .isEqualTo("lock");
        mockMvc.perform(get("/api/broadcasts/session-start").param("project", repo))
                .andExpect(jsonPath("$.items").value(1));
    }

    @Test
    void mcpToolsSetListClearAndRecallContextCarryBroadcasts() throws Exception {
        String repo = uniqueRepo();

        JsonNode set = json(callback("setBroadcast").call("""
            {"source":"claude","clientSessionId":"s-1","repo":"%s","key":"worktree-live",
             "message":"Do not prune the live worktree.","kind":"hazard","severity":"blocker",
             "ttlHours":null,"followUpAt":null}
            """.formatted(repo)));
        assertThat(set.path("severity").asText()).isEqualTo("blocker");

        JsonNode recall = json(callback("recallContext").call("""
            {"project":"%s","maxChars":500}
            """.formatted(repo)));
        assertThat(recall.path("broadcasts").get(0).path("key").asText()).isEqualTo("worktree-live");

        JsonNode listed = json(callback("listBroadcasts").call("""
            {"project":"%s","kind":null,"staleOnly":null,"allProjects":null}
            """.formatted(repo)));
        assertThat(listed.path("count").asInt()).isEqualTo(1);

        JsonNode cleared = json(callback("clearBroadcast").call("""
            {"source":"claude","clientSessionId":"s-1","repo":"%s","key":"worktree-live","reason":null}
            """.formatted(repo)));
        JsonNode clearedAgain = json(callback("clearBroadcast").call("""
            {"source":"claude","clientSessionId":"s-1","repo":"%s","key":"worktree-live"}
            """.formatted(repo)));
        assertThat(cleared.path("cleared").asBoolean()).isTrue();
        assertThat(clearedAgain.path("cleared").asBoolean()).isFalse();

        JsonNode after = json(callback("recallContext").call("""
            {"project":"%s"}
            """.formatted(repo)));
        assertThat(after.path("broadcasts").size()).isZero();
    }

    private void set(String repo, String key, String kind, String message) throws Exception {
        mockMvc.perform(put("/api/broadcasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(repo, key, kind, message)))
                .andExpect(status().isOk());
    }

    private static String body(String repo, String key, String kind, String message) {
        return """
            {"source":"claude","clientSessionId":"s-1","repo":"%s","key":"%s","kind":"%s","message":"%s"}
            """.formatted(repo, key, kind, message);
    }

    private static int totalChars(JsonNode broadcasts) {
        int total = 0;
        for (JsonNode broadcast : broadcasts) {
            total += broadcast.path("key").asText().length()
                    + broadcast.path("message").asText().length();
        }

        return total;
    }

    private static String uniqueRepo() {
        return "/work/broadcast-" + UUID.randomUUID();
    }

    private JsonNode json(String body) throws Exception {
        return objectMapper.readTree(body);
    }

    private ToolCallback callback(String name) {
        for (ToolCallback callback : callbacks.getToolCallbacks()) {
            if (callback.getToolDefinition().name().equals(name)) {
                return callback;
            }
        }

        throw new IllegalArgumentException("Unknown tool: " + name);
    }
}
