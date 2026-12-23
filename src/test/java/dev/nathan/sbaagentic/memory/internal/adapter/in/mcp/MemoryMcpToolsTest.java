package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.memory.MemoryRecallOperations;
import dev.nathan.sbaagentic.memory.MemorySearchOperations;
import dev.nathan.sbaagentic.memory.RecallResult;
import dev.nathan.sbaagentic.memory.RecalledBroadcast;
import dev.nathan.sbaagentic.memory.RecalledItem;
import dev.nathan.sbaagentic.memory.SearchResponse;
import dev.nathan.sbaagentic.memory.internal.application.BroadcastService;
import dev.nathan.sbaagentic.memory.internal.application.EvidenceService;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.CaptureDecisionRequest;
import dev.nathan.sbaagentic.recording.CaptureEvidenceRequest;
import dev.nathan.sbaagentic.recording.CaptureIdeaRequest;
import dev.nathan.sbaagentic.recording.CaptureProjectionRequest;
import dev.nathan.sbaagentic.recording.IngestResponse;
import dev.nathan.sbaagentic.recording.RecordingCaptureOperations;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.tool.ToolCallback;

/**
 * MCP clients routinely omit parameters they consider optional, so every tool argument must
 * survive arriving as JSON {@code null}. These tests exercise the real callback JSON path the
 * MCP server uses, not the Java methods directly.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MCP tools bind agent arguments faithfully and bound recalled context")
class MemoryMcpToolsTest {

    @Mock
    RecordingCatalog recordingCatalog;

    @Mock
    MemoryRecallOperations memoryRecall;

    @Mock
    MemorySearchOperations memorySearch;

    @Mock
    RecordingCaptureOperations captureOperations;

    @Mock
    EvidenceService evidence;

    @Mock
    BroadcastService broadcasts;

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    private MemoryMcpTools tools;

    @BeforeEach
    void setUp() {
        tools = new MemoryMcpTools(
                recordingCatalog, memoryRecall, memorySearch, captureOperations, evidence, broadcasts);
    }

    @Test
    void recallContextWithoutWithinHoursOrKindsFallsBackToServiceDefaults() {
        when(memoryRecall.recall(eq("sba-agentic"), eq(0), isNull(), eq(3)))
                .thenReturn(new RecallResult("sba-agentic", 168, List.of(), 0, List.of(), "lexical"));

        String result = callback("recallContext").call("{\"repoOrTopic\":\"sba-agentic\"}");

        assertThat(result).contains("sba-agentic");
        verify(memoryRecall).recall(eq("sba-agentic"), eq(0), isNull(), eq(3));
    }

    @Test
    void recallContextDefaultMaxCharsBoundsLargeResults() throws Exception {
        List<RecalledItem> items = java.util.stream.IntStream.range(0, 40)
                .mapToObj(index -> item("event-" + index, "headline-" + index, "r".repeat(3_000)))
                .toList();
        when(memoryRecall.recall(eq("sba-agentic"), eq(0), isNull(), eq(3)))
                .thenReturn(new RecallResult("sba-agentic", 168, List.of("handoff"), items.size(), items, "hybrid"));

        String reply = callback("recallContext").call("{\"repoOrTopic\":\"sba-agentic\"}");
        var result = objectMapper.readTree(reply);
        assertThat(result.path("truncated").asBoolean()).isTrue();
        assertThat(result.path("count").asInt()).isLessThan(40);
        assertThat(reply.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSizeLessThanOrEqualTo(2400);
        String conditional = objectMapper.writeValueAsString(Map.of(
                "repoOrTopic",
                "sba-agentic",
                "ifUnchanged",
                result.path("receipt").asText()));
        assertThat(objectMapper
                        .readTree(callback("recallContext").call(conditional))
                        .path("mode")
                        .asText())
                .isEqualTo("unchanged");
    }

    @Test
    void recallIndexRanksHitsAlongsidePriorityBroadcastsInsideItsWireBudget() throws Exception {
        String text = "🧪\u0001\n".repeat(2000);
        List<RecalledItem> items = java.util.stream.IntStream.range(0, 40)
                .mapToObj(i -> item("event-" + i, text, "full reason"))
                .toList();
        List<RecalledBroadcast> notices = java.util.stream.IntStream.range(0, 8)
                .mapToObj(i -> new RecalledBroadcast("notice-" + i, "hazard", "warn", text, Instant.EPOCH, null, null))
                .toList();
        when(memoryRecall.recall(eq("/repo"), eq(0), isNull(), eq(40)))
                .thenReturn(
                        new RecallResult("/repo", 168, List.of("handoff"), 40, items, "lexical", false, notices, 2));
        String reply = callback("recallContext").call("{\"repoOrTopic\":\"/repo\",\"limit\":40}");
        assertThat(reply.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .hasSizeLessThanOrEqualTo(RecallIndex.MAX_BYTES);
        var index = objectMapper.readTree(reply);
        assertThat(index.path("items").get(0).path("eventId").asText()).isEqualTo("event-0");
        assertThat(index.path("items").get(0).has("rationale")).isFalse();
        assertThat(index.path("broadcasts").get(0).path("key").asText()).isEqualTo("notice-0");
        assertThat(index.path("broadcasts").size()
                        + index.path("broadcastsOmitted").asInt())
                .isEqualTo(10);
        assertThat(index.path("truncated").asBoolean()).isTrue();
    }

    @Test
    void recallContextExplicitMaxCharsTrimsFirstOverflowingItem() throws Exception {
        List<RecalledItem> items = List.of(
                item("event-1", null, "a".repeat(600)),
                item("event-2", null, "b".repeat(600)),
                item("event-3", null, "c".repeat(600)));
        when(memoryRecall.recall(eq("sba-agentic"), eq(0), isNull(), isNull()))
                .thenReturn(new RecallResult("sba-agentic", 168, List.of("handoff"), items.size(), items, "hybrid"));

        RecallResult result = recallResult(callback("recallContext").call("""
            {"repoOrTopic":"sba-agentic","maxChars":1300}
            """));

        assertThat(result.truncated()).isTrue();
        assertThat(result.count()).isEqualTo(2);
        assertThat(result.items().getFirst()).isEqualTo(items.getFirst());
        assertThat(result.items().get(1).rationale()).contains("… (+");
        assertThat(result.items().get(1).rationale().length()).isLessThan(600);
        assertThat(result.items()).extracting(RecalledItem::eventId).containsExactly("event-1", "event-2");
        assertThat(RecallResultClamp.cost(result)).isLessThanOrEqualTo(1_300);
    }

    @Test
    void recallContextLeavesFittingItemsByteIdenticalAndUntruncated() throws Exception {
        List<RecalledItem> items = List.of(
                new RecalledItem(
                        "event-1",
                        "session-1",
                        "decision",
                        "codex",
                        "client-1",
                        "/repo",
                        Instant.parse("2026-08-28T12:00:00Z"),
                        "Keep MCP result bounded",
                        "Claude Code rejects oversized tool results.",
                        List.of("Raise every client cap", "Return opaque handles"),
                        0.8,
                        List.of("Run contract tests"),
                        "Ship the adapter clamp.",
                        "next-agent",
                        0.91),
                item("event-2", "Second item", "Still comfortably under the cap."));
        when(memoryRecall.recall(eq("sba-agentic"), eq(0), isNull(), isNull()))
                .thenReturn(new RecallResult("sba-agentic", 168, List.of("decision"), items.size(), items, "hybrid"));

        RecallResult result = recallResult(callback("recallContext").call("""
            {"repoOrTopic":"sba-agentic","maxChars":5000}
            """));

        assertThat(result.truncated()).isFalse();
        assertThat(result.count()).isEqualTo(items.size());
        assertThat(result.items()).containsExactlyElementsOf(items);
        assertThat(RecallResultClamp.cost(result))
                .isEqualTo(RecallResultClamp.cost(
                        new RecallResult("sba-agentic", 168, List.of("decision"), items.size(), items, "hybrid")));
    }

    @Test
    void aWordMatchIsMarkedInTheIndexAndInClippedFullDetailAndAnExactHitIsNot() throws Exception {
        RecalledItem exact = item("event-1", "Exact", "short");
        RecalledItem loose = new RecalledItem(
                "event-2",
                "session-2",
                "decision",
                "codex",
                "client-2",
                "/repo",
                Instant.parse("2026-08-28T12:00:00Z"),
                "Loose",
                "long rationale ".repeat(200),
                List.of(),
                null,
                List.of(),
                null,
                null,
                null,
                null,
                null,
                null,
                RecalledItem.MATCHED_BY_WORDS);
        when(memoryRecall.recall(eq("topic"), eq(0), isNull(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RecallResult("topic", 168, List.of("decision"), 2, List.of(exact, loose), "lexical"));

        for (String request : List.of("{\"repoOrTopic\":\"topic\"}", "{\"repoOrTopic\":\"topic\",\"maxChars\":900}")) {
            var items = objectMapper
                    .readTree(callback("recallContext").call(request))
                    .path("items");

            assertThat(items).hasSize(2);
            assertThat(items.get(0).has("match")).isFalse();
            assertThat(items.get(1).path("match").asText()).isEqualTo("words");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"observation", "projection", "evidence"})
    void capturedBodyUsesTheBudgetAndReportsExactlyWhatWasRemoved(String kind) throws Exception {
        String body = "Observation evidence\n" + "🧪".repeat(3000);
        RecalledItem observation = new RecalledItem(
                "observation-1",
                "session-1",
                kind,
                "codex",
                "client-1",
                "/repo",
                Instant.parse("2026-08-28T12:00:00Z"),
                "Observation evidence",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                body);
        when(memoryRecall.recall(eq("sba-agentic"), eq(0), isNull(), isNull()))
                .thenReturn(new RecallResult("sba-agentic", 168, List.of(kind), 1, List.of(observation), "lexical"));
        RecallResult result =
                recallResult(callback("recallContext").call("{\"repoOrTopic\":\"sba-agentic\",\"maxChars\":700}"));
        assertThat(result.truncated()).isTrue();
        assertThat(result.count()).isEqualTo(1);
        RecalledItem item = result.items().getFirst();
        assertThat(item.headline()).isEqualTo(observation.headline());
        assertThat(item.eventId()).isEqualTo(observation.eventId());
        assertThat(item.sessionId()).isEqualTo(observation.sessionId());
        assertThat(item.observedAt()).isEqualTo(observation.observedAt());
        int suffixStart = item.body().lastIndexOf("… (+");
        String prefix = item.body().substring(0, suffixStart);
        assertThat(body).startsWith(prefix);
        assertThat(Character.isHighSurrogate(prefix.charAt(prefix.length() - 1)))
                .isFalse();
        assertThat(item.body().substring(suffixStart))
                .isEqualTo("… (+" + (body.length() - prefix.length()) + " chars)");
        assertThat(RecallResultClamp.cost(result)).isLessThanOrEqualTo(700);
        assertThat(observation.body()).isEqualTo(body);
    }

    @Test
    void recallContextRaisesExplicitMaxCharsToFiveHundredFloor() throws Exception {
        List<RecalledItem> items = List.of(item("event-1", null, "r".repeat(290)));
        when(memoryRecall.recall(eq("sba-agentic"), eq(0), isNull(), isNull()))
                .thenReturn(new RecallResult("sba-agentic", 168, List.of("handoff"), items.size(), items, "hybrid"));

        RecallResult result = recallResult(callback("recallContext").call("""
            {"repoOrTopic":"sba-agentic","maxChars":100}
            """));

        assertThat(result.truncated()).isFalse();
        assertThat(result.count()).isEqualTo(1);
        assertThat(result.items()).containsExactlyElementsOf(items);
        assertThat(RecallResultClamp.cost(result)).isLessThanOrEqualTo(RecallResultClamp.MIN_MAX_CHARS);
    }

    @Test
    void recallResultSixArgumentConstructionDefaultsToUntruncated() {
        RecallResult result = new RecallResult("sba-agentic", 168, List.of("handoff"), 0, List.of(), "lexical");

        assertThat(result.truncated()).isFalse();
    }

    @Test
    void recentSessionsIndexesThreeSmallExcerptsAndCanFetchTheExactSession() throws Exception {
        String longText = "🧪\u0001\n".repeat(3000);
        AgentSession session = new AgentSession(
                "session-id",
                "codex",
                "client",
                longText,
                "/repo",
                longText,
                Instant.EPOCH,
                Instant.EPOCH,
                42,
                null,
                longText);
        when(recordingCatalog.recentSessions(3, false, false, false)).thenReturn(List.of(session, session, session));
        when(recordingCatalog.recentSessions(3, false, false, true)).thenReturn(List.of(session, session, session));
        when(recordingCatalog.findSessionById("session-id")).thenReturn(java.util.Optional.of(session));
        var index = callback("recentSessions").call("{}");
        assertThat(index.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSizeLessThan(2400);
        var first = objectMapper.readTree(index).get(0);
        assertThat(first.path("id").asText()).isEqualTo("session-id");
        assertThat(first.path("firstHumanTurn").asText()).endsWith("…").doesNotContain("�");
        assertThat(first.has("summary")).isFalse();
        var fetched = objectMapper.readTree(callback("recentSessions").call("{\"id\":\"session-id\"}"));
        assertThat(fetched.get(0).path("summary").asText()).isEqualTo(longText);
        var expanded = objectMapper.readTree(callback("recentSessions").call("{\"detail\":\"full\"}"));
        assertThat(expanded.get(0).path("firstHumanTurn").asText()).isEqualTo(longText);
    }

    @Test
    void recentSessionsPassesHumanOnly() {
        when(recordingCatalog.recentSessions(5, false, true, false)).thenReturn(List.of());

        callback("recentSessions").call("{\"limit\":5,\"humanOnly\":true}");

        verify(recordingCatalog).recentSessions(5, false, true, false);
    }

    @Test
    void searchSessionsWithoutLimitDefaultsToTen() {
        when(memorySearch.search("jar swap", 10, false)).thenReturn(new SearchResponse("jar swap", List.of()));

        callback("searchSessions").call("{\"query\":\"jar swap\"}");

        verify(memorySearch).search("jar swap", 10, false);
    }

    @Test
    void searchSessionsPassesHumanOnly() {
        when(memorySearch.search("jar swap", 3, true)).thenReturn(new SearchResponse("jar swap", List.of()));

        callback("searchSessions").call("{\"query\":\"jar swap\",\"limit\":3,\"humanOnly\":true}");

        verify(memorySearch).search("jar swap", 3, true);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("decisionConfidence")
    @DisplayName("Capture decisions with the confidence the caller actually supplied")
    void captureDecisionPreservesOptionalConfidence(
            String scenario, String arguments, String decision, Double confidence) {
        when(captureOperations.captureDecision(any(CaptureDecisionRequest.class)))
                .thenReturn(new IngestResponse("e1", "s1", "claude", "c1", "Decision"));

        String result = callback("captureDecision").call(arguments);

        assertThat(result).contains("e1");
        ArgumentCaptor<CaptureDecisionRequest> captor = ArgumentCaptor.forClass(CaptureDecisionRequest.class);
        verify(captureOperations).captureDecision(captor.capture());
        assertThat(captor.getValue().confidence()).isEqualTo(confidence);
        assertThat(captor.getValue().decision()).isEqualTo(decision);
    }

    static Stream<Arguments> decisionConfidence() {
        return Stream.of(
                Arguments.of("Omitted confidence remains unknown", """
                    {"source":"claude","clientSessionId":"c1","repo":"/tmp/repo",
                     "decision":"use boxed params","rationale":"omitted MCP args arrive as null"}
                    """, "use boxed params", null),
                Arguments.of("Explicit confidence survives JSON binding", """
                    {"source":"claude","clientSessionId":"c1","repo":"/tmp/repo",
                     "decision":"ship it","rationale":"verified","confidence":0.85}
                    """, "ship it", 0.85));
    }

    @Test
    void captureProjectionDelegatesStructuredPaths() {
        when(captureOperations.captureProjection(any(CaptureProjectionRequest.class)))
                .thenReturn(new IngestResponse("e3", "s1", "codex", "c1", "Projection"));

        String result = callback("captureProjection").call("""
            {"source":"codex","clientSessionId":"c1","repo":"/tmp/repo",
             "basis":"head handoff left graph capture open",
             "paths":[
               {"title":"Ship projection capture","description":"Add MCP and REST capture surfaces.","confidence":0.72},
               {"title":"Tune graph ranking","description":"Use captured paths as ghost futures.","confidence":0.54}
             ]}
            """);

        assertThat(result).contains("e3");
        ArgumentCaptor<CaptureProjectionRequest> captor = ArgumentCaptor.forClass(CaptureProjectionRequest.class);
        verify(captureOperations).captureProjection(captor.capture());
        CaptureProjectionRequest request = captor.getValue();
        assertThat(request.source()).isEqualTo("codex");
        assertThat(request.clientSessionId()).isEqualTo("c1");
        assertThat(request.repo()).isEqualTo("/tmp/repo");
        assertThat(request.basis()).isEqualTo("head handoff left graph capture open");
        assertThat(request.paths()).hasSize(2);
        assertThat(request.paths().getFirst().title()).isEqualTo("Ship projection capture");
        assertThat(request.paths().getFirst().description()).isEqualTo("Add MCP and REST capture surfaces.");
        assertThat(request.paths().getFirst().confidence()).isEqualTo(0.72);
    }

    @Test
    void captureEvidenceAndRecallIdeaAreRegistered() {
        when(captureOperations.captureEvidence(any(CaptureEvidenceRequest.class)))
                .thenReturn(new IngestResponse("evidence-1", "session-1", "codex", "c1", "Evidence"));
        String result = callback("captureEvidence").call("""
            {"source":"codex","clientSessionId":"c1","claim":"Command found zero matches",
             "sourceRef":"rg run","supports":["idea:sample"],
             "alsoIn":[{"project":"Other","score":0.7}]}
            """);
        assertThat(result).contains("evidence-1");
        ArgumentCaptor<CaptureEvidenceRequest> capture = ArgumentCaptor.forClass(CaptureEvidenceRequest.class);
        verify(captureOperations).captureEvidence(capture.capture());
        assertThat(capture.getValue().alsoIn().getFirst().project()).isEqualTo("Other");
        callback("recallIdea").call("{\"ideaKey\":\"sample\"}");
        verify(evidence).detail("sample");
    }

    @Test
    void captureIdeaDelegatesEveryField() {
        when(captureOperations.captureIdea(any(CaptureIdeaRequest.class)))
                .thenReturn(new IngestResponse("e4", "s1", "claude", "c1", "Idea"));

        String result = callback("captureIdea").call("""
            {"source":"claude","clientSessionId":"c1","repo":"/tmp/repo",
             "title":"Lanes board","oneLiner":"One swimlane per project.","origin":"human-aside",
             "quote":"a live board with lanes","sourceRef":"session-9","legs":8,"status":"untouched",
             "connects":["Tracker (TST-101)","project identity"],"resumeStep":"sketch lanes",
             "link":"https://example.com/idea","notes":"Prior art","ideaKey":"repo-lanes-board"}
            """);

        assertThat(result).contains("e4");
        ArgumentCaptor<CaptureIdeaRequest> captor = ArgumentCaptor.forClass(CaptureIdeaRequest.class);
        verify(captureOperations).captureIdea(captor.capture());
        assertThat(captor.getValue())
                .isEqualTo(new CaptureIdeaRequest(
                        "claude",
                        "c1",
                        "/tmp/repo",
                        "Lanes board",
                        "One swimlane per project.",
                        "human-aside",
                        "a live board with lanes",
                        "session-9",
                        8,
                        "untouched",
                        List.of("Tracker (TST-101)", "project identity"),
                        "sketch lanes",
                        "https://example.com/idea",
                        "Prior art",
                        "repo-lanes-board"));
    }

    @Test
    void captureIdeaToleratesOmittedOptionalFields() {
        when(captureOperations.captureIdea(any(CaptureIdeaRequest.class)))
                .thenReturn(new IngestResponse("e5", "s1", "codex", "c1", "Idea"));

        callback("captureIdea").call("""
            {"source":"codex","clientSessionId":"c1","title":"Evidence kind",
             "oneLiner":"Make Evidence first-class.","origin":"agent-proposed"}
            """);

        ArgumentCaptor<CaptureIdeaRequest> captor = ArgumentCaptor.forClass(CaptureIdeaRequest.class);
        verify(captureOperations).captureIdea(captor.capture());
        CaptureIdeaRequest request = captor.getValue();
        assertThat(request.title()).isEqualTo("Evidence kind");
        assertThat(request.origin()).isEqualTo("agent-proposed");
        assertThat(request.repo()).isNull();
        assertThat(request.legs()).isNull();
        assertThat(request.status()).isNull();
        assertThat(request.connects()).isNull();
        assertThat(request.ideaKey()).isNull();
    }

    @Test
    void captureIdeaToolSaysWhenToUseIt() {
        assertThat(callback("captureIdea").getToolDefinition().description())
                .contains("not being acted on right now")
                .contains("human's aside or an agent's suggestion");
        assertThat(callback("captureIdea").getToolDefinition().inputSchema())
                .contains("human-aside")
                .contains("agent-proposed")
                .contains("untouched");
    }

    @Test
    void recallContextPassesTheIdeaKind() {
        when(memoryRecall.recall(eq("/tmp/repo"), eq(0), eq(List.of("idea")), eq(3)))
                .thenReturn(new RecallResult("/tmp/repo", 168, List.of("idea"), 0, List.of(), "lexical"));

        callback("recallContext").call("{\"repoOrTopic\":\"/tmp/repo\",\"kinds\":[\"idea\"]}");

        verify(memoryRecall).recall(eq("/tmp/repo"), eq(0), eq(List.of("idea")), eq(3));
    }

    private ToolCallback callback(String name) {
        for (ToolCallback callback : tools.get()) {
            if (callback.getToolDefinition().name().equals(name)) {
                return callback;
            }
        }
        throw new IllegalStateException("no tool named " + name);
    }

    private RecallResult recallResult(String result) throws Exception {
        return objectMapper.readValue(result, RecallResult.class);
    }

    private static RecalledItem item(String id, String headline, String rationale) {
        return new RecalledItem(
                id,
                "session-" + id,
                "handoff",
                "codex",
                "client-" + id,
                "/repo",
                Instant.parse("2026-08-28T12:00:00Z"),
                headline,
                rationale,
                List.of(),
                null,
                List.of(),
                null,
                null,
                null);
    }
}
