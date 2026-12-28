package dev.nathan.sbaagentic.context;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;

/** Loop ids and the set-aside ledger as shipped, with carry-forward off, over HTTP and MCP. */
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "sba.local-ai.enabled=false",
            "sba.memory.embedding.enabled=false",
            "sba.summary.backend=local",
            "sba.handoffs.checkpoint-pattern=^Mechanical checkpoint"
        })
class HandoffLoopLedgerHttpTest extends HandoffHttpClient {

    @Test
    void newActivityUnderAnotherSourceReopensTheSameClientSessionsLoops() throws Exception {
        String repo = repo();
        String session = "s-" + UUID.randomUUID();
        postEvent(Map.of(
                "source",
                "handoff",
                "clientSessionId",
                session,
                "eventType",
                "Handoff",
                "cwd",
                repo,
                "observedAt",
                Instant.now().minus(Duration.ofDays(8)).toString(),
                "metadata",
                Map.of(
                        "kind",
                        "handoff",
                        "repo",
                        repo,
                        "contextSummary",
                        "Older work",
                        "openLoops",
                        List.of("Check the snapshot"))));
        assertThat(texts(unaccounted(repo, "expired").path("items"), "loop")).containsExactly("Check the snapshot");

        postEvent(Map.of(
                "source",
                "hook",
                "clientSessionId",
                session,
                "eventType",
                "UserPromptSubmit",
                "cwd",
                repo,
                "text",
                "Continue the same work"));

        assertThat(texts(unaccounted(repo, "open").path("items"), "loop")).containsExactly("Check the snapshot");
        assertThat(unaccounted(repo, "expired").path("items")).isEmpty();
    }

    @Test
    void anUnstatedLoopLeavesTheHandoffButStaysOnRecordUnderItsId() throws Exception {
        String repo = repo();
        String session = "s-" + UUID.randomUUID();
        JsonNode first = postHandoff(handoff(session, repo, "First", List.of("Ship the parser fix", "Pick a port")));
        String fixId = first.path("openLoopIds").get(0).asText();

        JsonNode second = postHandoff(handoff(session, repo, "Second", List.of("pick a PORT")));

        assertThat(texts(second.path("openLoops"))).containsExactly("pick a PORT");
        assertThat(second.path("openLoopIds").get(0))
                .isEqualTo(first.path("openLoopIds").get(1));
        assertThat(second.path("carried")).isEmpty();
        assertThat(texts(second.path("setAside"), "id")).containsExactly(fixId);
        assertThat(texts(second.path("setAside"), "reason")).containsExactly("not-restated");
        assertThat(second.path("hint").asText()).contains("1 earlier open loop is not on this handoff");

        assertThat(texts(unaccounted(repo, "open").path("items"), "loop")).containsExactly("pick a PORT");
        JsonNode aside = unaccounted(repo, "set-aside");
        assertThat(texts(aside.path("items"), "id")).containsExactly(fixId);
        assertThat(texts(aside.path("items"), "handoff")).containsExactly(eventId(second));
        assertThat(aside.path("counts").path("open").asInt()).isEqualTo(1);
        assertThat(aside.path("counts").path("setAside").asInt()).isEqualTo(1);
    }

    @Test
    void theIdsInTheReplyAreTheIdsRecallAndTheListingDeriveFromTheStoredText() throws Exception {
        String repo = repo();
        String secret = "ghp_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8";
        JsonNode reply = postHandoff(handoff(
                "s-" + UUID.randomUUID(), repo, "Secret in a loop", List.of("Rotate " + secret, "Plain  loop")));

        JsonNode recalled = recallHandoff(repo, eventId(reply));

        assertThat(recalled.toString()).doesNotContain(secret);
        assertThat(texts(reply.path("openLoopIds"))).hasSize(2).allMatch(id -> id.matches("L-[0-9a-f]{10}"));
        assertThat(texts(recalled.path("openLoopIds"))).isEqualTo(texts(reply.path("openLoopIds")));
        assertThat(texts(unaccounted(repo, "open").path("items"), "id"))
                .containsExactlyInAnyOrderElementsOf(texts(reply.path("openLoopIds")));
    }

    @Test
    void aRewordedLoopIsNeverOpenTwiceWhetherLinkedByIdOrSuperseded() throws Exception {
        String repo = repo();
        String session = "s-" + UUID.randomUUID();
        JsonNode first = postHandoff(handoff(session, repo, "First", List.of("Fix the flaky test", "Write docs")));
        String flaky = first.path("openLoopIds").get(0).asText();
        String docs = first.path("openLoopIds").get(1).asText();

        JsonNode second = postHandoff(withCloses(
                handoff(session, repo, "Second", List.of(flaky + ": Pin the clock in the retry test")),
                List.of(Map.of("id", docs, "outcome", "superseded", "replacedBy", "Write the loop id guide"))));

        assertThat(texts(second.path("openLoops")))
                .containsExactly("Pin the clock in the retry test", "Write the loop id guide");
        assertThat(second.path("openLoopIds").get(0).asText()).isEqualTo(flaky);
        assertThat(texts(second.path("closed"))).containsExactly("Write docs");
        assertThat(second.path("setAside")).isEmpty();
        assertThat(second.path("unresolved")).isEmpty();

        JsonNode all = unaccounted(repo, "all");
        assertThat(all.path("total").asInt()).isEqualTo(2);
        assertThat(texts(all.path("items"), "id"))
                .containsExactlyInAnyOrderElementsOf(texts(second.path("openLoopIds")));
        assertThat(texts(recallHandoff(repo, eventId(second)).path("openLoopIds")))
                .isEqualTo(texts(second.path("openLoopIds")));
    }

    @Test
    void anySessionSettlesASetAsideLoopByIdButNotOneAnotherSessionStillHolds() throws Exception {
        String repo = repo();
        String owner = "s-" + UUID.randomUUID();
        JsonNode first = postHandoff(handoff(owner, repo, "First", List.of("Left behind", "Still held")));
        String left = first.path("openLoopIds").get(0).asText();
        String held = first.path("openLoopIds").get(1).asText();
        JsonNode current = postHandoff(handoff(owner, repo, "Second", List.of("Still held")));

        JsonNode other = postHandoff(withCloses(
                handoff("s-" + UUID.randomUUID(), repo, "Another session", List.of()),
                List.of(Map.of("id", left, "outcome", "done"), Map.of("id", held, "outcome", "done"))));

        assertThat(texts(other.path("closed"))).containsExactly("Left behind");
        assertThat(texts(other.path("unresolved"), "ref")).containsExactly(held);
        assertThat(texts(other.path("unresolved"), "reason"))
                .containsExactly("held-by " + eventId(current).substring(0, 8));
        assertThat(texts(unaccounted(repo, "all").path("items"), "id")).containsExactly(held);
    }

    @Test
    void aBadStateOrCloseIsRefusedWithTheReason() throws Exception {
        HttpResponse<String> badState = tryGet("/api/handoffs/unaccounted?state=stale");
        assertThat(badState.statusCode()).isEqualTo(400);
        assertThat(badState.body()).contains("state must be one of open, set-aside, expired, all");

        HttpResponse<String> noReplacement = tryHandoff(withCloses(
                handoff("s-" + UUID.randomUUID(), repo(), "Bad close", List.of()),
                List.of(Map.of("id", "L-0123456789", "outcome", "superseded"))));
        assertThat(noReplacement.statusCode()).isEqualTo(400);
        assertThat(noReplacement.body()).contains("replacedBy is required when outcome is superseded");
    }

    @Test
    void mcpClosesByIdAndListsByState() throws Exception {
        String repo = repo();
        String session = "s-" + UUID.randomUUID();
        initialize();
        JsonNode first =
                textJson(call("captureHandoff", mcpHandoff(session, repo, List.of("One", "Two", "Three"), null)));
        List<String> ids = texts(first.path("openLoopIds"));

        JsonNode second = textJson(call(
                "captureHandoff",
                mcpHandoff(
                        session,
                        repo,
                        List.of(ids.get(0)),
                        List.of(Map.of("id", ids.get(1), "outcome", "done", "note", "merged")))));
        JsonNode aside = textJson(call("unaccountedLoops", Map.of("repo", repo, "state", "set-aside")));

        assertThat(texts(second.path("openLoops"))).containsExactly("One");
        assertThat(texts(second.path("closed"))).containsExactly("Two");
        assertThat(texts(aside.path("items"), "id")).containsExactly(ids.get(2));
    }

    private JsonNode unaccounted(String repo, String state) throws Exception {
        return get("/api/handoffs/unaccounted?repo=" + encode(repo) + "&state=" + state);
    }
}
