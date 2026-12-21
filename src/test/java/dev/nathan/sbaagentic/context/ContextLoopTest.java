package dev.nathan.sbaagentic.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import dev.nathan.sbaagentic.memory.MemoryRecallOperations;
import dev.nathan.sbaagentic.memory.RecallResult;
import dev.nathan.sbaagentic.memory.RecalledItem;
import dev.nathan.sbaagentic.project.ProjectGraphOperations;
import dev.nathan.sbaagentic.project.ProjectKey;
import dev.nathan.sbaagentic.project.ProjectTrajectoryResponse;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.CaptureDecisionRequest;
import dev.nathan.sbaagentic.recording.CaptureHandoffRequest;
import dev.nathan.sbaagentic.recording.CaptureIdeaRequest;
import dev.nathan.sbaagentic.recording.CaptureProjectionRequest;
import dev.nathan.sbaagentic.recording.IngestResponse;
import dev.nathan.sbaagentic.recording.ProjectionPath;
import dev.nathan.sbaagentic.recording.RecordingCaptureOperations;
import dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.RecordingSqlStore;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Exercises the write+query loop end to end: an agent commits structured intent, and a later recall
 * — scoped by repo or topic — reads that intent back as typed fields, not raw text. This is the
 * behavior that distinguishes Black Box from a read-only timeline, so it earns direct coverage.
 */
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        properties = {
            // A temp file DB takes the production WAL + busy_timeout path; cache=shared
            // memory throws SQLITE_LOCKED on writer collisions, ignoring busy_timeout.
            "sba.local-ai.enabled=false",
            "sba.memory.embedding.enabled=false"
        })
@AutoConfigureMockMvc
@DisplayName("Capture intent, find its evidence, and resume work")
class ContextLoopTest {

    @Autowired
    MemoryRecallOperations contextService;

    @Autowired
    RecordingCaptureOperations captureOperations;

    @Autowired
    RecordingSqlStore repository;

    @Autowired
    ProjectGraphOperations projectGraph;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Nested
    @DisplayName("Decisions retain their reasoning and remain findable")
    class Decisions {

        @Test
        @DisplayName("A captured decision preserves its reasoning in recall and its evidence on the timeline")
        void decisionRoundTripsAsStructuredIntentRecallableByRepo() {
            IngestResponse captured = captureOperations.captureDecision(new CaptureDecisionRequest(
                    "codex",
                    "codex-1",
                    "/tmp/acme-roundtrip",
                    "Use JWT refresh-rotation for auth",
                    "Stateless and horizontally scalable",
                    List.of("Server-side sessions in Redis"),
                    0.8,
                    List.of("revoke-on-logout not wired yet")));

            RecallResult byRepo = contextService.recall("/tmp/acme-roundtrip", 168, List.of("decision"));
            assertThat(byRepo.count()).isEqualTo(1);
            RecalledItem item = byRepo.items().getFirst();
            AgentSession session = repository.findSession("codex", "codex-1").orElseThrow();
            assertThat(item.eventId()).isEqualTo(captured.eventId());
            assertThat(item.sessionId()).isEqualTo(session.id());
            assertThat(item.kind()).isEqualTo("decision");
            assertThat(item.source()).isEqualTo("codex");
            assertThat(item.headline()).contains("JWT refresh-rotation");
            assertThat(item.rationale()).contains("Stateless");
            assertThat(item.alternatives()).containsExactly("Server-side sessions in Redis");
            assertThat(item.confidence()).isEqualTo(0.8);
            assertThat(item.openLoops()).containsExactly("revoke-on-logout not wired yet");
            assertThat(item.repo()).isEqualTo("/tmp/acme-roundtrip");

            // The recalled intent is the same evidence visible on the session timeline.
            assertThat(repository.eventsForSession(session.id(), 10))
                    .singleElement()
                    .satisfies(event -> {
                        assertThat(event.id()).isEqualTo(captured.eventId());
                        assertThat(event.eventType()).isEqualTo("Decision");
                        assertThat(event.text()).contains("Use JWT refresh-rotation for auth");
                    });
        }

        @Test
        @DisplayName("A topic finds a decision even when the repository name does not match")
        void recallMatchesByTopicInTextNotJustRepo() {
            captureOperations.captureDecision(new CaptureDecisionRequest(
                    "codex",
                    "codex-topic",
                    "/tmp/other-repo",
                    "Adopt structured logging with correlation ids",
                    "Traceability across services",
                    List.of(),
                    0.6,
                    List.of()));

            // The repo does not match, but the topic appears in the decision text.
            RecallResult byTopic = contextService.recall("correlation", 168, List.of("decision"));
            assertThat(byTopic.count()).isEqualTo(1);
            assertThat(byTopic.items().getFirst().headline()).contains("structured logging");
        }

        @Test
        @DisplayName("An unknown topic returns no invented context")
        void unmatchedScopeRecallsNothing() {
            captureOperations.captureDecision(new CaptureDecisionRequest(
                    "codex", "codex-empty", "/tmp/zzz-isolated", "Something", null, null, 0.5, null));

            RecallResult none = contextService.recall("a-topic-that-does-not-exist-anywhere", 168, null);
            assertThat(none.count()).isZero();
            assertThat(none.items()).isEmpty();
        }
    }

    @Nested
    @DisplayName("Handoffs carry unfinished work to the next agent")
    class Handoffs {

        @Test
        @DisplayName("A handoff is recalled by default and can be resumed by its event ID")
        void handoffIsRecalledByDefaultAndCarriesOpenLoops() {
            IngestResponse captured = captureOperations
                    .captureHandoff(new CaptureHandoffRequest(
                            "claude",
                            "claude-7",
                            "/tmp/checkout",
                            "next-session",
                            "Wired the payment intent flow",
                            List.of("webhook signature check missing"),
                            "Verify the Stripe webhook secret in staging"))
                    .ingest();

            // Default kinds (decision + handoff) must surface the handoff.
            RecallResult recalled = contextService.recall("/tmp/checkout", 168, null);
            assertThat(recalled.kinds()).containsExactly("decision", "handoff");
            assertThat(recalled.count()).isEqualTo(1);
            RecalledItem item = recalled.items().getFirst();
            assertThat(item.kind()).isEqualTo("handoff");
            assertThat(item.toAgent()).isEqualTo("next-session");
            assertThat(item.openLoops()).containsExactly("webhook signature check missing");
            assertThat(item.nextAction()).contains("Stripe webhook secret");

            // The next agent can also resume directly from the capture acknowledgement.
            RecallResult byId = contextService.recall(captured.eventId(), 168, List.of("handoff"));
            assertThat(byId.scope()).isEqualTo(captured.eventId());
            assertThat(byId.items()).singleElement().satisfies(handoff -> {
                assertThat(handoff.eventId()).isEqualTo(captured.eventId());
                assertThat(handoff.headline()).isEqualTo("Wired the payment intent flow");
            });
        }
    }

    @Nested
    @DisplayName("Possible futures remain connected to the project")
    class Projections {

        @Test
        @DisplayName("Projected paths are recalled and appear in the project graph")
        void projectionRoundTripsThroughRecallAndProjectGraphFeed() {
            String repo = "/tmp/projection-roundtrip";
            IngestResponse captured = captureOperations.captureProjection(new CaptureProjectionRequest(
                    "codex",
                    "codex-projection",
                    repo,
                    "Current graph feed can already render projection ghost nodes",
                    List.of(
                            new ProjectionPath(
                                    "Ship projection capture",
                                    "Add MCP and REST capture surfaces for future paths.",
                                    0.78),
                            new ProjectionPath(
                                    "Tune trajectory ranking",
                                    "Let the frontend pick the latest set and rank ghost futures.",
                                    0.51))));

            RecallResult recalled = contextService.recall(repo, 168, List.of("projection"));
            assertThat(recalled.kinds()).containsExactly("projection");
            assertThat(recalled.count()).isEqualTo(1);
            RecalledItem recalledProjection = recalled.items().getFirst();
            assertThat(recalledProjection).satisfies(item -> {
                assertThat(item.eventId()).isEqualTo(captured.eventId());
                assertThat(item.kind()).isEqualTo("projection");
                assertThat(item.headline()).isEqualTo("Ship projection capture");
                assertThat(item.rationale()).isEqualTo("Current graph feed can already render projection ghost nodes");
                assertThat(item.confidence()).isEqualTo(0.78);
                assertThat(item.body())
                        .isEqualTo(repository
                                .findEventById(captured.eventId())
                                .orElseThrow()
                                .text())
                        .contains(
                                "1. Ship projection capture — Add MCP and REST capture surfaces for future paths. (confidence: 0.78)",
                                "2. Tune trajectory ranking — Let the frontend pick the latest set and rank ghost futures. (confidence: 0.51)");
                assertThat(item.repo()).isEqualTo(repo);
            });

            ProjectTrajectoryResponse graph =
                    projectGraph.graph(ProjectKey.of(repo).encoded());
            assertThat(graph.canonicalKey()).isEqualTo(repo);
            assertThat(graph.captures())
                    .filteredOn(capture -> captured.eventId().equals(capture.id()))
                    .singleElement()
                    .satisfies(capture -> {
                        assertThat(capture.kind()).isEqualTo("projection");
                        assertThat(capture.headline()).isEqualTo(recalledProjection.headline());
                        assertThat(capture.paths()).hasSize(2);
                        assertThat(capture.paths().getFirst().title()).isEqualTo("Ship projection capture");
                        assertThat(capture.paths().getFirst().description())
                                .isEqualTo("Add MCP and REST capture surfaces for future paths.");
                        assertThat(capture.paths().getFirst().confidence()).isEqualTo(0.78);
                    });
        }

        @Test
        @DisplayName("A projection without a basis still has its first path as a headline")
        void projectionWithoutBasisUsesFirstPathHeadlineInRecall() {
            String repo = "/tmp/projection-no-basis";
            captureOperations.captureProjection(new CaptureProjectionRequest(
                    "codex",
                    "codex-projection-no-basis",
                    repo,
                    null,
                    List.of(new ProjectionPath("Basis-free path", null, null))));

            RecallResult recalled = contextService.recall(repo, 168, List.of("projection"));

            assertThat(recalled.items()).singleElement().satisfies(item -> {
                assertThat(item.headline()).isEqualTo("Basis-free path");
                assertThat(item.body()).isEqualTo("Projected futures:\n1. Basis-free path");
                assertThat(item.rationale()).isNull();
                assertThat(item.confidence()).isNull();
            });
        }
    }

    @Nested
    @DisplayName("Evidence and parked ideas surface when their kinds are requested")
    class EvidenceAndIdeas {

        @Test
        @DisplayName("Evidence is recalled with its claim and supporting detail")
        void evidenceRecallsWhenRequested() {
            var captured = captureOperations.captureEvidence(new dev.nathan.sbaagentic.recording.CaptureEvidenceRequest(
                    "codex",
                    "evidence-recall",
                    "/tmp/evidence-recall",
                    "Zero matching runs",
                    "rg returned no lines",
                    "rg --files",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null));
            RecallResult result = contextService.recall("/tmp/evidence-recall", 168, List.of("evidence"));
            assertThat(result.items()).singleElement().satisfies(item -> {
                assertThat(item.eventId()).isEqualTo(captured.eventId());
                assertThat(item.kind()).isEqualTo("evidence");
                assertThat(item.headline()).isEqualTo("Zero matching runs");
                assertThat(item.rationale()).isEqualTo("rg returned no lines");
            });
        }

        @Test
        @DisplayName("An idea stays out of default recall and is returned when its kind is requested")
        void ideaRecallsOnlyWhenTheIdeaKindIsRequested() throws Exception {
            String repo = "/tmp/idea-recall-roundtrip";
            IngestResponse captured = captureOperations.captureIdea(new CaptureIdeaRequest(
                    "claude",
                    "claude-idea-recall",
                    repo,
                    "Lanes board",
                    "One swimlane per project.",
                    "human-aside",
                    "a live board with lanes",
                    null,
                    8,
                    null,
                    List.of("Tracker"),
                    "Sketch the lanes",
                    null,
                    null,
                    null));

            RecallResult recalled = contextService.recall(repo, 168, List.of("idea"));
            assertThat(recalled.kinds()).containsExactly("idea");
            assertThat(recalled.items()).singleElement().satisfies(item -> {
                assertThat(item.eventId()).isEqualTo(captured.eventId());
                assertThat(item.kind()).isEqualTo("idea");
                assertThat(item.headline()).isEqualTo("Lanes board");
                assertThat(item.rationale()).isEqualTo("One swimlane per project.");
                assertThat(item.nextAction()).isEqualTo("Sketch the lanes");
                assertThat(item.repo()).isEqualTo(repo);
            });

            assertThat(contextService.recall(repo, 168, null).items()).isEmpty();

            mockMvc.perform(get("/api/recall").param("scope", repo).param("kinds", "idea"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.kinds[0]").value("idea"))
                    .andExpect(jsonPath("$.items[0].headline").value("Lanes board"))
                    .andExpect(jsonPath("$.items[0].rationale").value("One swimlane per project."));
        }
    }

    @Nested
    @DisplayName("HTTP capture accepts structured paths and rejects invalid requests")
    class CaptureOverHttp {

        @Test
        @DisplayName("Projection JSON preserves optional fields and validates missing, empty, and untitled paths")
        void projectionPostEndpointValidatesAndStoresPaths() throws Exception {
            String repo = "/tmp/projection-http";
            String response = mockMvc.perform(post("/api/projections")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "codex-projection-http",
                                      "repo": "%s",
                                      "basis": "HTTP endpoint captures structured future paths",
                                      "paths": [
                                        {
                                          "title": "Capture through REST",
                                          "description": "Bind JSON into ProjectionPath records.",
                                          "confidence": 0.72
                                        },
                                        {
                                          "title": "Recall the captured projection"
                                        }
                                      ]
                                    }
                                    """.formatted(repo)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.eventType").value("Projection"))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            JsonNode body = objectMapper.readTree(response);
            AgentEvent stored =
                    repository.findEventById(body.path("eventId").asText()).orElseThrow();

            assertThat(stored.eventType()).isEqualTo("Projection");
            assertThat(stored.text())
                    .contains("1. Capture through REST — Bind JSON into ProjectionPath records.")
                    .contains("2. Recall the captured projection");
            assertThat(stored.metadata()).containsEntry("kind", "projection");
            assertThat(stored.metadata().get("paths")).isInstanceOf(List.class);
            List<?> paths = (List<?>) stored.metadata().get("paths");
            assertThat(paths).hasSize(2);
            assertThat(paths.getFirst()).isInstanceOf(Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> first = (Map<String, Object>) paths.getFirst();
            assertThat(first).containsEntry("title", "Capture through REST");
            assertThat(first).containsEntry("description", "Bind JSON into ProjectionPath records.");
            assertThat(first).containsEntry("confidence", 0.72);
            assertThat(paths.getLast()).isInstanceOf(Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> last = (Map<String, Object>) paths.getLast();
            assertThat(last).containsEntry("title", "Recall the captured projection");
            assertThat(last).doesNotContainKeys("description", "confidence");

            mockMvc.perform(post("/api/projections")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"source":"codex","clientSessionId":"missing-paths","repo":"%s"}
                                    """.formatted(repo)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.type").value("validation_failed"));

            mockMvc.perform(post("/api/projections")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"source":"codex","clientSessionId":"empty-paths","repo":"%s","paths":[]}
                                    """.formatted(repo)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.type").value("validation_failed"));

            mockMvc.perform(post("/api/projections")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "blank-paths",
                                      "repo": "%s",
                                      "paths": [
                                        {"title": " ", "description": " "},
                                        {"description": "missing title", "confidence": 0.4}
                                      ]
                                    }
                                    """.formatted(repo)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.type").value("invalid_argument"));
        }
    }
}
