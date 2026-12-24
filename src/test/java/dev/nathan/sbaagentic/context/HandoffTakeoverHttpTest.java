package dev.nathan.sbaagentic.context;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;

@DisplayName("Take another session's handoff over only when asked to, and say so when loops stay behind")
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "sba.local-ai.enabled=false",
            "sba.memory.embedding.enabled=false",
            "sba.summary.backend=local",
            "sba.handoffs.checkpoint-pattern=^Mechanical checkpoint"
        })
class HandoffTakeoverHttpTest extends HandoffHttpClient {

    @Test
    void namingAHandoffInTheSummaryTakesNothingAndTheReplyOpensWithTheWarning() throws Exception {
        String repo = repo();
        String owner = session();
        JsonNode theirs = postHandoff(handoff(owner, repo, "Theirs", List.of("One", "Two")));

        String raw = tryHandoff(handoff(session(), repo, "Successor of " + shortId(theirs), List.of("Mine")))
                .body();
        JsonNode reply = mapper.readTree(raw);

        assertThat(raw).startsWith("{\"hint\":\"NOT TAKEN OVER");
        assertThat(reply.path("hint").asText())
                .contains("2 open loops stay there")
                .contains("takesOver: [\"" + shortId(theirs) + "\"]");
        assertThat(texts(reply.path("notTakenOver"), "handoff")).containsExactly(eventId(theirs));
        assertThat(reply.path("notTakenOver").get(0).path("openLoops").asInt()).isEqualTo(2);
        assertThat(reply.path("replaces")).isEmpty();
        assertThat(reply.path("setAside")).isEmpty();
        assertThat(openLoops(repo)).containsExactlyInAnyOrder("One", "Two", "Mine");

        // The owner's next handoff still accounts for its own loops.
        JsonNode next = postHandoff(handoff(owner, repo, "Theirs again", List.of("One")));
        assertThat(texts(next.path("replaces"))).containsExactly(eventId(theirs));
        assertThat(texts(next.path("setAside"), "loop")).containsExactly("Two");
    }

    @Test
    void sendingTheHandoffAgainAsTheWarningSaysMovesEveryLoop() throws Exception {
        String repo = repo();
        String successor = session();
        JsonNode theirs = postHandoff(handoff(session(), repo, "Theirs", List.of("One", "Two")));
        String summary = "Successor of " + shortId(theirs);
        postHandoff(handoff(successor, repo, summary, List.of("One", "Mine")));

        JsonNode again =
                postHandoff(takingOver(handoff(successor, repo, summary, List.of("One", "Mine")), shortId(theirs)));

        assertThat(texts(again.path("replaces"))).contains(eventId(theirs)).hasSize(2);
        assertThat(texts(again.path("setAside"), "loop")).containsExactly("Two");
        assertThat(again.has("notTakenOver")).isFalse();
        assertThat(openLoops(repo)).containsExactlyInAnyOrder("One", "Mine");
    }

    @Test
    void aWholeIdWorksAndASecondTakeoverIsRefused() throws Exception {
        String repo = repo();
        JsonNode theirs = postHandoff(handoff(session(), repo, "Theirs", List.of("One")));

        JsonNode first = postHandoff(takingOver(handoff(session(), repo, "Mine", List.of("One")), eventId(theirs)));
        JsonNode second = postHandoff(takingOver(handoff(session(), repo, "Late", List.of()), eventId(theirs)));

        assertThat(texts(first.path("replaces"))).containsExactly(eventId(theirs));
        assertThat(texts(second.path("unresolved"), "where")).containsExactly("takesOver");
        assertThat(texts(second.path("unresolved"), "reason")).containsExactly("taken-over-already");
        assertThat(second.path("hint").asText()).startsWith("NOT TAKEN OVER, as asked");
        assertThat(second.path("replaces")).isEmpty();
        assertThat(openLoops(repo)).containsExactly("One");
    }

    @Test
    void aHandoffThatCannotBeTakenOverIsReportedAndNothingChanges() throws Exception {
        String repo = repo();
        String owner = session();
        String me = session();
        JsonNode old = postHandoff(handoff(owner, repo, "Old", List.of("One")));
        JsonNode current = postHandoff(handoff(owner, repo, "Current", List.of("One")));
        JsonNode checkpoint = postHandoff(handoff(session(), repo, "Mechanical checkpoint", List.of("Quoted")));
        JsonNode mine = postHandoff(handoff(me, repo, "Mine", List.of()));

        JsonNode reply = postHandoff(takingOver(
                handoff(me, repo, "Mine again", List.of()),
                "0a1b2c3d",
                "0a1b",
                eventId(old),
                eventId(checkpoint),
                eventId(mine)));

        assertThat(texts(reply.path("unresolved"), "reason"))
                .containsExactly(
                        "unknown-handoff",
                        "unknown-handoff",
                        "replaced-by " + shortId(current),
                        "checkpoint",
                        "own-session");
        assertThat(texts(reply.path("replaces"))).containsExactly(eventId(mine));
        assertThat(openLoops(repo)).containsExactlyInAnyOrder("One", "Quoted");
    }

    @Test
    void recallSendsAnEmptyListForAHandoffThatReplacedNothingAndWholeIdsOtherwise() throws Exception {
        String repo = repo();
        String owner = session();
        JsonNode first = postHandoff(handoff(owner, repo, "First", List.of("One")));
        JsonNode second = postHandoff(handoff(owner, repo, "Second", List.of("One")));

        JsonNode firstRecalled = recallHandoff(repo, eventId(first));
        JsonNode secondRecalled = recallHandoff(repo, eventId(second));

        assertThat(firstRecalled.has("replaces")).isTrue();
        assertThat(firstRecalled.path("replaces").toString()).isEqualTo("[]");
        assertThat(texts(secondRecalled.path("replaces"))).containsExactly(eventId(first));
    }

    @Test
    void aHandoffStoredWithoutTheRecordIsRecalledWithoutItAndItsSummaryStillReplaces() throws Exception {
        String repo = repo();
        JsonNode taken = postHandoff(handoff(session(), repo, "Taken long ago", List.of("One")));

        String old = storeWithoutRecord(repo, "Successor of " + shortId(taken), List.of("Went on"));

        JsonNode recalled = recallHandoff(repo, old);
        assertThat(recalled.has("replaces")).isFalse();
        assertThat(openLoops(repo)).containsExactly("Went on");

        JsonNode late = postHandoff(takingOver(handoff(session(), repo, "Late", List.of()), eventId(taken)));
        assertThat(texts(late.path("unresolved"), "reason")).containsExactly("taken-over-already");
    }

    @Test
    void mcpTakesAHandoffOverByTheArgumentAndWarnsWithoutIt() throws Exception {
        String repo = repo();
        initialize();
        JsonNode theirs = textJson(call("captureHandoff", mcpHandoff(session(), repo, List.of("One"), null)));
        Map<String, Object> naming = mcpHandoff(session(), repo, List.of(), null);
        naming.put("contextSummary", "Goes on from " + shortId(theirs));

        JsonNode warned = textJson(call("captureHandoff", naming));
        naming.put("takesOver", List.of(shortId(theirs)));
        JsonNode taken = textJson(call("captureHandoff", naming));

        assertThat(warned.fieldNames().next()).isEqualTo("hint");
        assertThat(warned.path("hint").asText()).startsWith("NOT TAKEN OVER");
        assertThat(texts(taken.path("replaces"))).contains(eventId(theirs));
        assertThat(texts(taken.path("setAside"), "loop")).containsExactly("One");
    }

    private static String session() {
        return "s-" + UUID.randomUUID();
    }

    private static String shortId(JsonNode handoff) {
        return eventId(handoff).substring(0, 8);
    }

    private static Map<String, Object> takingOver(Map<String, Object> body, String... handoffs) {
        body.put("takesOver", List.of(handoffs));

        return body;
    }

    private List<String> openLoops(String repo) throws Exception {
        return texts(get("/api/handoffs/unaccounted?repo=" + encode(repo)).path("items"), "loop");
    }

    /** A handoff as servers stored it before they recorded what a handoff replaces. */
    private String storeWithoutRecord(String repo, String summary, List<String> loops) throws Exception {
        return eventId(postEvent(Map.of(
                "source",
                "claude",
                "clientSessionId",
                session(),
                "eventType",
                "Handoff",
                "text",
                summary,
                "cwd",
                repo,
                "metadata",
                Map.of("kind", "handoff", "contextSummary", summary, "openLoops", loops, "repo", repo))));
    }
}
