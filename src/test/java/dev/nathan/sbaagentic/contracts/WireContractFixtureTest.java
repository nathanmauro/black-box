package dev.nathan.sbaagentic.contracts;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.ask.AskCitation;
import dev.nathan.sbaagentic.ask.AskComponentStatus;
import dev.nathan.sbaagentic.ask.AskRequest;
import dev.nathan.sbaagentic.ask.AskResponse;
import dev.nathan.sbaagentic.ask.AskRetrieveResponse;
import dev.nathan.sbaagentic.ask.AskStatus;
import dev.nathan.sbaagentic.lineage.CreateSessionLinkRequest;
import dev.nathan.sbaagentic.lineage.DagEdge;
import dev.nathan.sbaagentic.lineage.DagNode;
import dev.nathan.sbaagentic.lineage.DagResponse;
import dev.nathan.sbaagentic.lineage.LinkErrorCode;
import dev.nathan.sbaagentic.lineage.LinkType;
import dev.nathan.sbaagentic.lineage.SessionLink;
import dev.nathan.sbaagentic.lineage.SessionLinkView;
import dev.nathan.sbaagentic.lineage.SessionLinksResponse;
import dev.nathan.sbaagentic.lineage.SessionRef;
import dev.nathan.sbaagentic.memory.CompactSearchPage;
import dev.nathan.sbaagentic.memory.CompactSearchResult;
import dev.nathan.sbaagentic.memory.MemoryEmbeddingBackfillRequest;
import dev.nathan.sbaagentic.memory.MemoryEmbeddingBackfillResult;
import dev.nathan.sbaagentic.memory.RecallResult;
import dev.nathan.sbaagentic.memory.RecalledItem;
import dev.nathan.sbaagentic.memory.SearchResponse;
import dev.nathan.sbaagentic.memory.internal.adapter.in.web.ContinuationResponse;
import dev.nathan.sbaagentic.memory.internal.adapter.in.web.ContinuationSynthesisRequest;
import dev.nathan.sbaagentic.memory.internal.adapter.in.web.ContinuationSynthesisResponse;
import dev.nathan.sbaagentic.memory.internal.application.EvidenceListResponse;
import dev.nathan.sbaagentic.memory.internal.application.EvidenceView;
import dev.nathan.sbaagentic.memory.internal.application.IdeaDetail;
import dev.nathan.sbaagentic.memory.internal.application.IdeaListResponse;
import dev.nathan.sbaagentic.memory.internal.application.IdeaMigrationResult;
import dev.nathan.sbaagentic.memory.internal.application.IdeaView;
import dev.nathan.sbaagentic.platform.internal.adapter.in.sse.StreamEvents;
import dev.nathan.sbaagentic.platform.internal.adapter.in.web.ApiExceptionHandler;
import dev.nathan.sbaagentic.project.BraidDiscoveryResult;
import dev.nathan.sbaagentic.project.CodeNavigationResult;
import dev.nathan.sbaagentic.project.CodeProjectScope;
import dev.nathan.sbaagentic.project.CodeReference;
import dev.nathan.sbaagentic.project.ProjectAlias;
import dev.nathan.sbaagentic.project.ProjectAliasRequest;
import dev.nathan.sbaagentic.project.ProjectMeldListResponse;
import dev.nathan.sbaagentic.project.ProjectMeldPreviewRequest;
import dev.nathan.sbaagentic.project.ProjectMeldPreviewResponse;
import dev.nathan.sbaagentic.project.ProjectMeldSaveRequest;
import dev.nathan.sbaagentic.project.ProjectMeldSessionRef;
import dev.nathan.sbaagentic.project.ProjectSavedMeld;
import dev.nathan.sbaagentic.project.ProjectScope;
import dev.nathan.sbaagentic.project.ProjectSummary;
import dev.nathan.sbaagentic.project.ProjectTimelineBlock;
import dev.nathan.sbaagentic.project.ProjectTimelineResponse;
import dev.nathan.sbaagentic.project.ProjectTrajectoryResponse;
import dev.nathan.sbaagentic.project.TrajectoryCapture;
import dev.nathan.sbaagentic.project.TrajectoryPath;
import dev.nathan.sbaagentic.project.TrajectoryTask;
import dev.nathan.sbaagentic.recording.AgentEvent;
import dev.nathan.sbaagentic.recording.AgentSession;
import dev.nathan.sbaagentic.recording.CaptureDecisionRequest;
import dev.nathan.sbaagentic.recording.CaptureEvidenceRequest;
import dev.nathan.sbaagentic.recording.CaptureHandoffRequest;
import dev.nathan.sbaagentic.recording.CaptureIdeaRequest;
import dev.nathan.sbaagentic.recording.CaptureProjectionRequest;
import dev.nathan.sbaagentic.recording.DashboardStats;
import dev.nathan.sbaagentic.recording.EventFeedItem;
import dev.nathan.sbaagentic.recording.EventFeedResponse;
import dev.nathan.sbaagentic.recording.EventIngestRequest;
import dev.nathan.sbaagentic.recording.IdempotentEventIngestRequest;
import dev.nathan.sbaagentic.recording.IdempotentIngestResponse;
import dev.nathan.sbaagentic.recording.IngestResponse;
import dev.nathan.sbaagentic.recording.LaneListing;
import dev.nathan.sbaagentic.recording.ProjectionPath;
import dev.nathan.sbaagentic.recording.StorageStats;
import dev.nathan.sbaagentic.summary.AiHealth;
import dev.nathan.sbaagentic.summary.ExportTarget;
import dev.nathan.sbaagentic.summary.SummaryBackfillResult;
import dev.nathan.sbaagentic.summary.SummaryExport;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/** REST, MCP, and live streams share one set of serialized wire contracts. */
class WireContractFixtureTest {

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void everyRestRecordFixtureContainsExactlyItsSerializedProperties() throws IOException {
        if (Boolean.getBoolean("contracts.update")) updateFixtures();
        JsonNode records = fixture().path("records");
        assertThat(toSet(records.fieldNames())).isEqualTo(recordClasses().keySet());

        recordClasses()
                .forEach((name, type) -> assertThat(toSet(records.path(name).fieldNames()))
                        .as(name)
                        .isEqualTo(serializedProperties(type)));
    }

    @Test
    void enumValuesAndSseFramesStayStable() throws IOException {
        JsonNode fixture = fixture();
        Map<String, Object[]> enums =
                Map.ofEntries(entry("LinkType", LinkType.values()), entry("LinkErrorCode", LinkErrorCode.values()));
        enums.forEach((name, values) -> assertThat(fixture.path("enums").path(name))
                .as(name)
                .isEqualTo(objectMapper.valueToTree(Arrays.asList(values))));

        Map<String, Class<?>> frames = Map.ofEntries(
                entry("event.appended", StreamEvents.EventAppended.class),
                entry("session.updated", StreamEvents.SessionUpdated.class));
        JsonNode sseFrames = fixture.path("sseFrames");
        assertThat(toSet(sseFrames.fieldNames())).isEqualTo(frames.keySet());
        frames.forEach((name, type) ->
                assertThat(toSet(sseFrames.path(name).fieldNames())).as(name).isEqualTo(serializedProperties(type)));
    }

    @Test
    void recallFixturesPreserveStructuredEvidenceAndNullableRelevanceScores() throws IOException {
        JsonNode records = fixture().path("records");
        assertRecallResultShape(records.path("RecallResult"));
        assertRecalledItemShape(records.path("RecalledItem"));
    }

    private static void assertRecallResultShape(JsonNode result) {
        assertThat(toSet(result.fieldNames()))
                .contains("scope", "withinHours", "kinds", "count", "items", "mode", "truncated");
        assertThat(result.path("scope").isTextual()).isTrue();
        assertThat(result.path("withinHours").isInt()).isTrue();
        assertThat(result.path("kinds").isArray()).isTrue();
        assertThat(result.path("count").isInt()).isTrue();
        assertThat(result.path("items").isArray()).isTrue();
        assertThat(result.path("mode").isTextual()).isTrue();
        assertThat(result.path("truncated").isBoolean()).isTrue();
    }

    private static void assertRecalledItemShape(JsonNode item) {
        assertThat(toSet(item.fieldNames()))
                .contains(
                        "eventId",
                        "sessionId",
                        "kind",
                        "source",
                        "clientSessionId",
                        "repo",
                        "observedAt",
                        "headline",
                        "rationale",
                        "alternatives",
                        "confidence",
                        "openLoops",
                        "nextAction",
                        "toAgent",
                        "score");
        assertThat(item.path("eventId").isTextual()).isTrue();
        assertThat(item.path("sessionId").isTextual()).isTrue();
        assertThat(item.path("kind").isTextual()).isTrue();
        assertThat(item.path("source").isTextual()).isTrue();
        assertThat(item.path("clientSessionId").isTextual()).isTrue();
        assertThat(item.path("repo").isTextual()).isTrue();
        assertThat(item.path("observedAt").isTextual()).isTrue();
        assertThat(item.path("headline").isTextual()).isTrue();
        assertThat(item.path("alternatives").isArray()).isTrue();
        assertThat(item.path("openLoops").isArray()).isTrue();
        assertThat(item.path("nextAction").isTextual()).isTrue();
        assertThat(item.path("toAgent").isTextual()).isTrue();
        assertThat(item.path("score").isNumber() || item.path("score").isNull()).isTrue();
    }

    private JsonNode fixture() throws IOException {
        return Boolean.getBoolean("contracts.update")
                ? objectMapper.readTree(java.nio.file.Path.of("src/test/resources/contracts/wire-fixtures.json")
                        .toFile())
                : objectMapper.readTree(new ClassPathResource("contracts/wire-fixtures.json").getInputStream());
    }

    /** Explicit opt-in generator uses the real record serializer while retaining unrelated fixture bytes. */
    private void updateFixtures() throws IOException {
        java.nio.file.Path path = java.nio.file.Path.of("src/test/resources/contracts/wire-fixtures.json");
        JsonNode records = objectMapper.readTree(path.toFile()).path("records");
        String source = java.nio.file.Files.readString(path);
        Map<String, Object> updates = new LinkedHashMap<>();
        var lanes = java.util.List.of(new LaneListing("Other", 0.8));
        for (String type :
                java.util.List.of("CaptureDecisionRequest", "RecalledItem", "CaptureIdeaRequest", "IdeaView")) {
            var fixture = (com.fasterxml.jackson.databind.node.ObjectNode)
                    records.path(type).deepCopy();
            if (type.equals("CaptureDecisionRequest")) fixture.put("supersedes", "event-prior");
            else if (type.equals("RecalledItem")) {
                fixture.put("supersedesEventId", "event-prior");
                fixture.put("supersededByEventId", "event-next");
                fixture.put("body", "Captured observation\nIts full supporting evidence.");
            } else {
                fixture.put("project", "Home");
                fixture.set("alsoIn", objectMapper.valueToTree(lanes));
            }
            updates.put(type, objectMapper.treeToValue(fixture, recordClasses().get(type)));
        }
        var handoff = (com.fasterxml.jackson.databind.node.ObjectNode)
                records.path("CaptureHandoffRequest").deepCopy();
        handoff.put("branch", "topic/fixture");
        updates.put("CaptureHandoffRequest", objectMapper.treeToValue(handoff, CaptureHandoffRequest.class));
        updates.put("SummaryBackfillResult", new SummaryBackfillResult(1, 0, java.util.List.of(), 1));
        var evidence = new EvidenceView(
                "event-2",
                "session-1",
                "codex",
                "client-1",
                "/repo",
                "Fact",
                "Output line",
                "run:1",
                "sha256:abc",
                java.time.Instant.parse("2026-09-28T12:00:00Z"),
                "codex",
                java.util.List.of("idea:repo-lanes-board"),
                java.util.List.of(),
                "Verified",
                "Home",
                lanes,
                java.time.Instant.parse("2026-09-28T12:01:00Z"));
        updates.put(
                "CaptureEvidenceRequest",
                new CaptureEvidenceRequest(
                        "codex",
                        "client-1",
                        "/repo",
                        "Fact",
                        "Output line",
                        "run:1",
                        "sha256:abc",
                        "2026-09-28T12:00:00Z",
                        "codex",
                        java.util.List.of("idea:repo-lanes-board"),
                        java.util.List.of(),
                        "Verified",
                        "Home",
                        lanes));
        updates.put("EvidenceView", evidence);
        updates.put("EvidenceListResponse", new EvidenceListResponse(java.util.List.of(evidence), 1));
        updates.put(
                "IdeaDetail",
                new IdeaDetail((IdeaView) updates.get("IdeaView"), java.util.List.of(evidence), java.util.List.of()));
        updates.put("LaneListing", lanes.getFirst());
        var continuationEvidence = new ContinuationResponse.Evidence(
                "event-3",
                "session-1",
                "handoff",
                "nextAction",
                java.time.Instant.parse("2026-10-14T12:00:00Z"),
                "/?view=browse&session=session-1&event=event-3&project=");
        var continuationCaveat = new ContinuationResponse.Caveat(
                "evidence_refutes",
                "Evidence recorded on 2026-10-14 refutes a source of this prompt. It is an explicit recorded link,"
                        + " not a verification.",
                "event-4",
                "/?view=browse&session=session-2&event=event-4&project=");
        var continuationCandidate = new ContinuationResponse.Candidate(
                "bbc1-104d185173789cbe307fcab8",
                1,
                "handoff.nextAction",
                "Reproduce the recovery path",
                "Recorded as the next action in the newest handoff of session session-1 on 2026-10-14.",
                1,
                false,
                "Black Box continuation prompt — built from records captured 2026-10-14 (1 day ago); recorded, not"
                        + " verified as current.",
                java.util.List.of(continuationEvidence),
                java.util.List.of(continuationCaveat));
        var continuationProject = new ContinuationResponse.Project(
                "/repo",
                "L3JlcG8",
                "/repo",
                java.util.List.of(new ProjectScope("L3JlcG8", "/repo", "/repo", true, null)));
        var continuationRetrieval = new ContinuationResponse.Retrieval(1, 0, 50, true);
        var continuationWarning = new ContinuationResponse.Warning(
                "historical_evidence", "Historical evidence does not prove an action is still relevant or unfinished.");
        updates.put("ContinuationResponse.Evidence", continuationEvidence);
        updates.put("ContinuationResponse.Caveat", continuationCaveat);
        updates.put("ContinuationResponse.Candidate", continuationCandidate);
        updates.put("ContinuationResponse.Project", continuationProject);
        updates.put("ContinuationResponse.Retrieval", continuationRetrieval);
        updates.put("ContinuationResponse.Warning", continuationWarning);
        updates.put(
                "ContinuationResponse",
                new ContinuationResponse(
                        continuationProject,
                        java.time.Instant.parse("2026-10-15T12:00:00Z"),
                        java.time.Instant.parse("2026-10-14T12:00:00Z"),
                        java.time.Instant.parse("2026-10-14T12:00:00Z"),
                        false,
                        8760,
                        "deterministic",
                        continuationRetrieval,
                        java.util.List.of(continuationCandidate),
                        java.util.List.of(continuationWarning),
                        false));
        var continuationCitation = new ContinuationSynthesisResponse.Citation(
                "E1",
                "event-3",
                "session-1",
                "handoff",
                java.time.Instant.parse("2026-10-14T12:00:00Z"),
                "/?view=browse&session=session-1&event=event-3&project=");
        var continuationSynthesized = new ContinuationSynthesisResponse.Synthesized(
                "Reproduce the recovery path [E1].",
                "local-model",
                "continuation-synthesis-v1",
                java.util.List.of(continuationCitation));
        var continuationSynthesis = new ContinuationSynthesisResponse.Synthesis("ok", null);
        updates.put(
                "ContinuationSynthesisRequest",
                new ContinuationSynthesisRequest("/repo", 8760, "bbc1-104d185173789cbe307fcab8"));
        updates.put("ContinuationSynthesisResponse.Citation", continuationCitation);
        updates.put("ContinuationSynthesisResponse.Synthesized", continuationSynthesized);
        updates.put("ContinuationSynthesisResponse.Synthesis", continuationSynthesis);
        updates.put(
                "ContinuationSynthesisResponse",
                new ContinuationSynthesisResponse(
                        continuationCandidate, continuationSynthesized, continuationSynthesis));
        var braid = new ProjectSavedMeld(
                "braid-1",
                null,
                null,
                "Unassigned braid",
                "Saved synthesis",
                "local",
                "context-bundle",
                "project-meld-v1",
                "export_bundle",
                true,
                Map.of("kind", "braid"),
                java.time.Instant.parse("2026-10-03T12:00:00.000000001Z"),
                java.util.List.of());
        updates.put("ProjectMeldListResponse", new ProjectMeldListResponse(java.util.List.of(braid), 1, null));
        var braidSource = new BraidDiscoveryResult.Source(
                "session-1", "manual", "client-1", "/repo", "save_snapshot", false, false);
        var braidHit = new BraidDiscoveryResult.Hit(
                "braid-1",
                "braid",
                "saved_meld",
                "2026-10-03T12:00:00.000000001Z",
                "unassigned",
                null,
                null,
                "Saved braid",
                "Supporting text",
                "local",
                "context-bundle",
                "caller_declared",
                java.util.List.of(braidSource),
                "/api/melds/braid-1",
                false,
                false,
                false,
                false,
                false,
                true);
        updates.put("BraidDiscoverySource", braidSource);
        updates.put("BraidDiscoveryHit", braidHit);
        updates.put(
                "BraidDiscoveryResult",
                new BraidDiscoveryResult(
                        "ok",
                        "saved_braids_all_ownership",
                        1,
                        java.util.List.of(braidHit),
                        null,
                        false,
                        24000,
                        java.util.List.of()));
        for (var update : updates.entrySet()) {
            String serialized = objectMapper
                    .copy()
                    .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .writeValueAsString(update.getValue());
            String prefix = "    \"" + update.getKey() + "\": ";
            if (source.lines().anyMatch(line -> line.startsWith(prefix))) {
                source = source.lines()
                        .map(line ->
                                line.startsWith(prefix) ? prefix + serialized + (line.endsWith(",") ? "," : "") : line)
                        .collect(java.util.stream.Collectors.joining("\n", "", "\n"));
            } else {
                source = source.replace("  \"records\": {\n", "  \"records\": {\n" + prefix + serialized + ",\n");
            }
        }
        java.nio.file.Files.writeString(path, source);
    }

    private Set<String> serializedProperties(Class<?> type) {
        Set<String> properties = new TreeSet<>();
        objectMapper
                .getSerializationConfig()
                .introspect(objectMapper.constructType(type))
                .findProperties()
                .forEach(property -> properties.add(property.getName()));

        return properties;
    }

    private static Set<String> toSet(java.util.Iterator<String> names) {
        Set<String> values = new TreeSet<>();
        names.forEachRemaining(values::add);

        return values;
    }

    private static Map<String, Class<?>> recordClasses() {
        return new LinkedHashMap<>(Map.ofEntries(
                entry("CompactSearchResult", CompactSearchResult.class),
                entry("CompactSearchResult.Hit", CompactSearchResult.Hit.class),
                entry("CompactSearchResult.SourceReference", CompactSearchResult.SourceReference.class),
                entry("CompactSearchResult.Coverage", CompactSearchResult.Coverage.class),
                entry("CompactSearchPage", CompactSearchPage.class),
                entry("AgentEvent", AgentEvent.class),
                entry("AgentSession", AgentSession.class),
                entry("AiHealth", AiHealth.class),
                entry("ApiError", ApiExceptionHandler.ApiError.class),
                entry("ApiError.ErrorBody", ApiExceptionHandler.ApiError.ErrorBody.class),
                entry("AskCitation", AskCitation.class),
                entry("AskComponentStatus", AskComponentStatus.class),
                entry("AskRequest", AskRequest.class),
                entry("AskResponse", AskResponse.class),
                entry("AskRetrieveResponse", AskRetrieveResponse.class),
                entry("AskStatus", AskStatus.class),
                entry("CaptureDecisionRequest", CaptureDecisionRequest.class),
                entry("CaptureHandoffRequest", CaptureHandoffRequest.class),
                entry("ClosedLoop", dev.nathan.sbaagentic.recording.ClosedLoop.class),
                entry("HandoffCaptureResponse", dev.nathan.sbaagentic.recording.HandoffCaptureResponse.class),
                entry(
                        "HandoffCaptureResponse.CarriedLoop",
                        dev.nathan.sbaagentic.recording.HandoffCaptureResponse.CarriedLoop.class),
                entry(
                        "HandoffCaptureResponse.SetAsideLoop",
                        dev.nathan.sbaagentic.recording.HandoffCaptureResponse.SetAsideLoop.class),
                entry(
                        "HandoffCaptureResponse.NamedHandoff",
                        dev.nathan.sbaagentic.recording.HandoffCaptureResponse.NamedHandoff.class),
                entry(
                        "HandoffCaptureResponse.UnresolvedRef",
                        dev.nathan.sbaagentic.recording.HandoffCaptureResponse.UnresolvedRef.class),
                entry("UnaccountedLoops", dev.nathan.sbaagentic.recording.UnaccountedLoops.class),
                entry("UnaccountedLoops.Counts", dev.nathan.sbaagentic.recording.UnaccountedLoops.Counts.class),
                entry("UnaccountedLoops.Item", dev.nathan.sbaagentic.recording.UnaccountedLoops.Item.class),
                entry("CaptureProjectionRequest", CaptureProjectionRequest.class),
                entry("CaptureIdeaRequest", CaptureIdeaRequest.class),
                entry("CaptureEvidenceRequest", CaptureEvidenceRequest.class),
                entry("LaneListing", LaneListing.class),
                entry("CodeNavigationResult", CodeNavigationResult.class),
                entry("ContinuationResponse", ContinuationResponse.class),
                entry("ContinuationResponse.Project", ContinuationResponse.Project.class),
                entry("ContinuationResponse.Retrieval", ContinuationResponse.Retrieval.class),
                entry("ContinuationResponse.Candidate", ContinuationResponse.Candidate.class),
                entry("ContinuationResponse.Evidence", ContinuationResponse.Evidence.class),
                entry("ContinuationResponse.Caveat", ContinuationResponse.Caveat.class),
                entry("ContinuationResponse.Warning", ContinuationResponse.Warning.class),
                entry("ContinuationSynthesisRequest", ContinuationSynthesisRequest.class),
                entry("ContinuationSynthesisResponse", ContinuationSynthesisResponse.class),
                entry("ContinuationSynthesisResponse.Synthesized", ContinuationSynthesisResponse.Synthesized.class),
                entry("ContinuationSynthesisResponse.Citation", ContinuationSynthesisResponse.Citation.class),
                entry("ContinuationSynthesisResponse.Synthesis", ContinuationSynthesisResponse.Synthesis.class),
                entry("CodeProjectScope", CodeProjectScope.class),
                entry("CodeReference", CodeReference.class),
                entry("CreateSessionLinkRequest", CreateSessionLinkRequest.class),
                entry("DagEdge", DagEdge.class),
                entry("DagNode", DagNode.class),
                entry("DagResponse", DagResponse.class),
                entry("DashboardStats", DashboardStats.class),
                entry("DashboardStats.BreakdownCount", DashboardStats.BreakdownCount.class),
                entry("DashboardStats.DailyCount", DashboardStats.DailyCount.class),
                entry("EventFeedItem", EventFeedItem.class),
                entry("EventFeedResponse", EventFeedResponse.class),
                entry("EventIngestRequest", EventIngestRequest.class),
                entry("IngestResponse", IngestResponse.class),
                entry("IdeaListResponse", IdeaListResponse.class),
                entry("IdeaMigrationCandidate", IdeaMigrationResult.Candidate.class),
                entry("IdeaMigrationResult", IdeaMigrationResult.class),
                entry("IdeaView", IdeaView.class),
                entry("IdeaDetail", IdeaDetail.class),
                entry("EvidenceView", EvidenceView.class),
                entry("EvidenceListResponse", EvidenceListResponse.class),
                entry("IdempotentEventIngestRequest", IdempotentEventIngestRequest.class),
                entry("IdempotentIngestResponse", IdempotentIngestResponse.class),
                entry("MemoryEmbeddingBackfillRequest", MemoryEmbeddingBackfillRequest.class),
                entry("MemoryEmbeddingBackfillResult", MemoryEmbeddingBackfillResult.class),
                entry("ProjectAlias", ProjectAlias.class),
                entry("ProjectAliasRequest", ProjectAliasRequest.class),
                entry("ProjectMeldPreviewRequest", ProjectMeldPreviewRequest.class),
                entry("ProjectMeldPreviewResponse", ProjectMeldPreviewResponse.class),
                entry("ProjectMeldSaveRequest", ProjectMeldSaveRequest.class),
                entry("ProjectMeldSessionRef", ProjectMeldSessionRef.class),
                entry("ProjectSavedMeld", ProjectSavedMeld.class),
                entry("ProjectMeldListResponse", ProjectMeldListResponse.class),
                entry("BraidDiscoveryResult", BraidDiscoveryResult.class),
                entry("BraidDiscoveryHit", BraidDiscoveryResult.Hit.class),
                entry("BraidDiscoverySource", BraidDiscoveryResult.Source.class),
                entry("ProjectScope", ProjectScope.class),
                entry("ProjectSummary", ProjectSummary.class),
                entry("ProjectTimelineBlock", ProjectTimelineBlock.class),
                entry("ProjectTimelineResponse", ProjectTimelineResponse.class),
                entry("ProjectTrajectoryResponse", ProjectTrajectoryResponse.class),
                entry("ProjectionPath", ProjectionPath.class),
                entry("RecallResult", RecallResult.class),
                entry("RecalledItem", RecalledItem.class),
                entry("SearchResponse", SearchResponse.class),
                entry("SessionLink", SessionLink.class),
                entry("SessionLinksResponse", SessionLinksResponse.class),
                entry("SessionLinkView", SessionLinkView.class),
                entry("SessionRef", SessionRef.class),
                entry("StorageStats", StorageStats.class),
                entry("SummaryBackfillResult", SummaryBackfillResult.class),
                entry("SummaryExport", SummaryExport.class),
                entry("TrajectoryCapture", TrajectoryCapture.class),
                entry("TrajectoryPath", TrajectoryPath.class),
                entry("TrajectoryTask", TrajectoryTask.class),
                entry("ExportTarget", ExportTarget.class)));
    }
}
