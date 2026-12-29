package dev.nathan.sbaagentic.context;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.project.ProjectAliasRequest;
import dev.nathan.sbaagentic.project.internal.application.ProjectAliasService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;

/** Open loops copied onto each new handoff, with carry-forward switched on, over HTTP and MCP. */
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "sba.local-ai.enabled=false",
            "sba.memory.embedding.enabled=false",
            "sba.summary.backend=local",
            "sba.handoffs.carry-forward=true",
            "sba.handoffs.checkpoint-pattern=^Mechanical checkpoint"
        })
class HandoffCarryForwardHttpTest extends HandoffHttpClient {

    @Test
    void oneClientCanCarryAndCloseAcrossHookAndMcpSources() throws Exception {
        String session = "client-" + UUID.randomUUID();
        String root = repo();
        JsonNode first = postHandoff(handoff(session, root, "Start", List.of("Check the build", "Ship it")));
        String id = first.path("openLoopIds").get(1).asText();
        var otherSource = handoff(session, root, "Continue", List.of());
        otherSource.put("source", "mcp");

        JsonNode next = postHandoff(withCloses(
                otherSource, List.of(Map.of("loop", "Check the build", "outcome", "done"))));

        assertThat(texts(next.path("replaces"))).containsExactly(eventId(first));
        assertThat(texts(next.path("closed"))).containsExactly("Check the build");
        assertThat(texts(next.path("openLoopIds"))).containsExactly(id);
        assertThat(texts(get("/api/handoffs/unaccounted?repo=" + encode(root)).path("items"), "handoff"))
                .containsExactly(eventId(next));

        JsonNode finished = postHandoff(withCloses(
                handoff(session, root, "Return", List.of()), List.of(Map.of("id", id, "outcome", "done"))));
        assertThat(texts(finished.path("replaces"))).containsExactly(eventId(next));
        assertThat(texts(finished.path("closed"))).containsExactly("Ship it");
        assertThat(get("/api/handoffs/unaccounted?repo=" + encode(root)).path("items")).isEmpty();
    }

    @Test
    void oneClientCanResumeInAChildAliasBareNameOrWithoutARepoAndReturn(
            @Autowired ProjectAliasService aliases) throws Exception {
        String root = repo();
        String alias = repo();
        aliases.put(new ProjectAliasRequest(alias, root));
        for (String folder : List.of(root + "/ui", alias, "app", "")) {
            String session = "resume-" + UUID.randomUUID();
            JsonNode first = postHandoff(handoff(session, root, "Start", List.of("Check the result")));
            String id = first.path("openLoopIds").get(0).asText();
            var request = handoff(session, folder, "Continue", List.of());
            if (folder.isEmpty()) {
                request.remove("repo");
            }

            JsonNode next = postHandoff(request);
            assertThat(texts(next.path("replaces"))).as(folder).containsExactly(eventId(first));
            assertThat(texts(next.path("openLoopIds"))).as(folder).containsExactly(id);
            JsonNode back = postHandoff(withCloses(
                    handoff(session, root, "Return", List.of()), List.of(Map.of("id", id, "outcome", "done"))));
            assertThat(texts(back.path("replaces"))).as(folder).containsExactly(eventId(next));
            assertThat(texts(back.path("closed"))).as(folder).containsExactly("Check the result");
        }
    }

    @Test
    void anOlderAliasCannotDisplaceTheOnlyDirectListingResult(@Autowired ProjectAliasService aliases)
            throws Exception {
        String root = repo();
        String alias = repo();
        aliases.put(new ProjectAliasRequest(alias, root));
        postEvent(Map.of(
                "source", "claude",
                "clientSessionId", "older-" + UUID.randomUUID(),
                "eventType", "Handoff",
                "cwd", alias,
                "observedAt", Instant.now().minusSeconds(60).toString(),
                "metadata", Map.of("kind", "handoff", "repo", alias,
                        "contextSummary", "Earlier", "openLoops", List.of("Older alias task"))));
        postHandoff(handoff("direct-" + UUID.randomUUID(), root, "Now", List.of("Direct task")));

        JsonNode page = get("/api/handoffs/unaccounted?repo=" + encode(root) + "&limit=1");

        assertThat(texts(page.path("items"), "loop")).containsExactly("Direct task");
    }

    @Test
    void aSecondHandoffKeepsWhatItNeitherRepeatsNorCloses() throws Exception {
        String repo = repo();
        String session = "s-" + UUID.randomUUID();
        JsonNode first = postHandoff(handoff(
                session, repo, "Started the fix", List.of("Ship the parser fix", "Nathan: pick a port", "Rerun CI")));

        JsonNode second = postHandoff(withCloses(
                handoff(session, repo, "Parser fix shipped", List.of("Nathan: pick a port")),
                List.of(Map.of("loop", "rerun ci", "outcome", "done", "note", "green"))));

        assertThat(texts(second.path("openLoops"))).containsExactly("Nathan: pick a port", "Ship the parser fix");
        assertThat(second.path("carried")).hasSize(1);
        assertThat(second.path("carried").get(0).path("loop").asText()).isEqualTo("Ship the parser fix");
        assertThat(second.path("carried").get(0).path("from").asText()).isEqualTo(eventId(first));
        assertThat(texts(second.path("closed"))).containsExactly("rerun ci");
        assertThat(second.path("unmatchedClosedLoops")).isEmpty();
        assertThat(texts(second.path("replaces"))).containsExactly(eventId(first));

        JsonNode recalled = recallHandoff(repo, eventId(second));
        assertThat(texts(recalled.path("openLoops"))).containsExactly("Nathan: pick a port", "Ship the parser fix");

        JsonNode unaccounted = get("/api/handoffs/unaccounted?repo=" + encode(repo));
        assertThat(unaccounted.path("total").asInt()).isEqualTo(2);
        List<JsonNode> items = list(unaccounted.path("items"));
        assertThat(items).extracting(item -> item.path("handoff").asText()).containsOnly(eventId(second));
        assertThat(items).extracting(item -> item.path("origin").asText()).containsOnly(eventId(first));
        assertThat(items)
                .filteredOn(item -> item.path("loop").asText().equals("Ship the parser fix"))
                .singleElement()
                .satisfies(item -> assertThat(item.path("carried").asBoolean()).isTrue());
        assertThat(items)
                .filteredOn(item -> item.path("loop").asText().equals("Nathan: pick a port"))
                .singleElement()
                .satisfies(item -> assertThat(item.path("carried").asBoolean()).isFalse());
    }

    @Test
    void aCheckpointNeitherReplacesTheAuthoredHandoffNorBreaksTheChain() throws Exception {
        String repo = repo();
        String session = "s-" + UUID.randomUUID();
        JsonNode authored = postHandoff(handoff(session, repo, "Authored", List.of("Question for Nathan")));
        JsonNode checkpoint = postHandoff(
                handoff(session, repo, "Mechanical checkpoint, written by a hook", List.of("teammate a: review")));

        assertThat(checkpoint.path("carried")).isEmpty();
        assertThat(texts(get("/api/handoffs/unaccounted?repo=" + encode(repo)).path("items"), "loop"))
                .containsExactly("Question for Nathan");

        JsonNode next = postHandoff(handoff(session, repo, "Authored again", List.of()));

        assertThat(texts(next.path("replaces"))).containsExactly(eventId(authored));
        assertThat(texts(next.path("openLoops"))).containsExactly("Question for Nathan");
    }

    @Test
    void listingAnotherSessionsHandoffInTakesOverTakesItsLoopsOver() throws Exception {
        String repo = repo();
        JsonNode dead = postHandoff(handoff("s-" + UUID.randomUUID(), repo, "Left early", List.of("Orphan A", "B")));
        String shortId = eventId(dead).substring(0, 8);

        Map<String, Object> body = withCloses(
                handoff("s-" + UUID.randomUUID(), repo, "Goes on from there", List.of()),
                List.of(Map.of("loop", "B", "outcome", "dropped")));
        body.put("takesOver", List.of(shortId));
        JsonNode successor = postHandoff(body);

        assertThat(texts(successor.path("openLoops"))).containsExactly("Orphan A");
        assertThat(texts(get("/api/handoffs/unaccounted?repo=" + encode(repo)).path("items"), "handoff"))
                .containsExactly(eventId(successor));
    }

    @Test
    void mcpCapturesClosesAndListsUnaccountedLoops() throws Exception {
        String repo = repo();
        String session = "s-" + UUID.randomUUID();
        initialize();
        textJson(call("captureHandoff", mcpHandoff(session, repo, List.of("One", "Two"), null)));

        JsonNode second = textJson(call(
                "captureHandoff",
                mcpHandoff(
                        session,
                        repo,
                        List.of(),
                        List.of(
                                Map.of("loop", "Two", "outcome", "done"),
                                Map.of("loop", "Three", "outcome", "done")))));
        JsonNode listed = textJson(call("unaccountedLoops", Map.of("repo", repo)));

        assertThat(texts(second.path("openLoops"))).containsExactly("One");
        assertThat(texts(second.path("unmatchedClosedLoops"))).containsExactly("Three");
        assertThat(texts(listed.path("items"), "loop")).containsExactly("One");
    }
}
