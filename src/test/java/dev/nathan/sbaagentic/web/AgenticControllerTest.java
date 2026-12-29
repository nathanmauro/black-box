package dev.nathan.sbaagentic.web;

import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.TemporarySqliteDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

/** Product journeys over the real application, grouped by the work a person or agent can do. */
@ContextConfiguration(initializers = TemporarySqliteDatabase.class)
@SpringBootTest(
        properties = {
            // A temp file DB takes the production WAL + busy_timeout path; cache=shared
            // memory throws SQLITE_LOCKED on writer collisions, ignoring busy_timeout.
            "sba.local-ai.enabled=false",
            "sba.summary.backend=external",
            "sba.summary.external-command=/bin/cat",
            "sba.ask.embedding-enabled=false",
            "sba.memory.embedding.enabled=false",
            "sba.transcript.codex-roots[0]=${java.io.tmpdir}",
            "sba.transcript.claude-roots[0]=${java.io.tmpdir}",
            "sba.exports.targets[0].id=obsidian",
            "sba.exports.targets[0].label=Obsidian",
            "sba.exports.targets[0].type=markdown-file",
            "sba.exports.targets[0].directory=target/test-obsidian-export",
            "sba.exports.targets[1].id=team-wiki",
            "sba.exports.targets[1].label=Team Wiki",
            "sba.exports.targets[1].type=markdown-file",
            "sba.exports.targets[1].directory=target/test-team-wiki-export",
            "sba.exports.targets[1].filename-template={{source}}-{{slug}}-{{shortId}}.md",
            "sba.exports.targets[2].id=unconfigured",
            "sba.exports.targets[2].label=Unconfigured",
            "sba.exports.targets[2].type=markdown-file"
        })
@AutoConfigureMockMvc
@DisplayName("Explore captured work through the HTTP API")
class AgenticControllerTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Nested
    @DisplayName("Capture work and revisit its sessions and source events")
    class RecordedSessions {

        @Test
        void ingestAndListSessions() throws Exception {
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "turn-group-1",
                                      "eventType": "PostToolUse",
                                      "role": "agent",
                                      "text": "Compiled the app and found one Java request body issue.",
                                      "metadata": { "title": "Compile fix" },
                                      "observedAt": "2026-05-21T12:05:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.source").value("codex"))
                    .andExpect(jsonPath("$.eventType").value("PostToolUse"));

            mockMvc.perform(get("/api/sessions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.clientSessionId == 'turn-group-1')].title")
                            .value(hasItem("Compile fix")));

            mockMvc.perform(get("/api/search").param("q", "Compiled"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.local[0].eventType").value("PostToolUse"));
        }

        @Test
        void getsOneSessionByItsStableId() throws Exception {
            String body = mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "direct-session-lookup",
                                      "eventType": "UserPromptSubmit",
                                      "role": "user",
                                      "text": "Open this exact session.",
                                      "observedAt": "2026-05-01T12:05:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            String sessionId = objectMapper.readTree(body).path("sessionId").asText();

            mockMvc.perform(get("/api/sessions/{sessionId}", sessionId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(sessionId))
                    .andExpect(jsonPath("$.clientSessionId").value("direct-session-lookup"));

            mockMvc.perform(get("/api/sessions/{sessionId}", "missing-session")).andExpect(status().isNotFound());
        }

        @Test
        void getsOneEventByItsStableId() throws Exception {
            String body = mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "direct-event-lookup",
                                      "eventType": "Observation",
                                      "role": "assistant",
                                      "text": "Open this exact event.",
                                      "observedAt": "2026-04-01T16:00:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            JsonNode captured = objectMapper.readTree(body);
            String eventId = captured.path("eventId").asText();
            String sessionId = captured.path("sessionId").asText();

            mockMvc.perform(get("/api/events/{eventId}", eventId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(eventId))
                    .andExpect(jsonPath("$.sessionId").value(sessionId))
                    .andExpect(jsonPath("$.text").value("Open this exact event."));

            mockMvc.perform(get("/api/events/{eventId}", "missing-event")).andExpect(status().isNotFound());
        }

        @Test
        void sessionTranscriptPagesRecordedToolsAndKnownTranscriptMessagesWithHardScopedSearch() throws Exception {
            String clientSessionId = "transcript-" + UUID.randomUUID();
            Path transcript = Files.createTempFile(clientSessionId, ".jsonl");
            try {
                Files.writeString(transcript, """
                        {"timestamp":"2026-08-30T12:00:00Z","type":"session_meta","payload":{"id":"%s","session_id":"%s"}}
                        {"timestamp":"2026-08-30T12:02:00Z","type":"response_item","payload":{"type":"message","id":"answer-1","role":"assistant","content":[{"type":"output_text","text":"Transcript only answer"}]}}
                        """.formatted(clientSessionId, clientSessionId));
                String startBody = mockMvc.perform(post("/api/events")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "source", "codex",
                                        "clientSessionId", clientSessionId,
                                        "eventType", "SessionStart",
                                        "role", "agent",
                                        "cwd", "/tmp/transcript-test",
                                        "metadata", Map.of("rawHook", Map.of("transcript_path", transcript.toString())),
                                        "observedAt", "2026-08-30T12:00:00Z"))))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                String sessionId =
                        objectMapper.readTree(startBody).path("sessionId").asText();
                jdbcTemplate.update(
                        "UPDATE agent_sessions SET summary = ? WHERE id = ?", "Transcript endpoint fixture", sessionId);
                mockMvc.perform(post("/api/events")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "source", "codex",
                                        "clientSessionId", clientSessionId,
                                        "eventType", "PostToolUse",
                                        "role", "tool",
                                        "toolName", "Read",
                                        "toolInput", Map.of("path", "README.md"),
                                        "toolOutput", Map.of("ok", true),
                                        "observedAt", "2026-08-30T12:01:00Z"))))
                        .andExpect(status().isOk());

                mockMvc.perform(get("/api/sessions/{sessionId}/transcript", sessionId)
                                .param("limit", "100"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.available").value(true))
                        .andExpect(jsonPath("$.complete").value(true))
                        .andExpect(jsonPath("$.events[?(@.text == 'Transcript only answer')].role")
                                .value(hasItem("assistant")))
                        .andExpect(jsonPath("$.events[?(@.toolName == 'Read')].eventType")
                                .value(hasItem("PostToolUse")));

                mockMvc.perform(get("/api/sessions/{sessionId}/transcript", sessionId)
                                .param("q", "session:some-other-session \"Transcript only answer\""))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.count").value(1))
                        .andExpect(jsonPath("$.events[0].text").value("Transcript only answer"));
            } finally {
                Files.deleteIfExists(transcript);
            }
        }

        @Test
        void childTranscriptProjectionRejectsLegacyParentCandidateWithoutLosingRecordedCapture() throws Exception {
            String parent = "hook-parent-" + UUID.randomUUID();
            String agent = "hook-child";
            Path root = Files.createTempDirectory("hook-transcript-provenance-");
            Path parentTranscript = root.resolve(parent + ".jsonl");
            Path children = Files.createDirectories(root.resolve(parent).resolve("subagents"));
            Path childTranscript = children.resolve("agent-" + agent + ".jsonl");
            try {
                Files.writeString(parentTranscript, """
                        {"type":"assistant","sessionId":"%s","uuid":"parent-answer","timestamp":"2026-10-03T12:00:00Z","message":{"role":"assistant","content":[{"type":"text","text":"Parent transcript answer"}]}}
                        """.formatted(parent));
                Files.writeString(childTranscript, """
                        {"type":"assistant","sessionId":"%s","agentId":"%s","uuid":"child-answer","timestamp":"2026-10-03T12:00:01Z","message":{"role":"assistant","content":[{"type":"text","text":"Child transcript answer"}]}}
                        """.formatted(parent, agent));
                Map<String, Object> lineage = Map.of(
                        "agentId",
                        agent,
                        "agentType",
                        "Explore",
                        "parentClientSessionId",
                        parent,
                        "rawHook",
                        Map.of("transcript_path", parentTranscript.toString()));
                String first = mockMvc.perform(post("/api/events")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "source", "claude",
                                        "clientSessionId", parent + ":" + agent,
                                        "eventType", "SubagentStart",
                                        "text", "Recorded child capture remains useful",
                                        "metadata", lineage,
                                        "observedAt", "2026-10-03T12:00:00Z"))))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                String sessionId =
                        objectMapper.readTree(first).path("sessionId").asText();
                mockMvc.perform(get("/api/sessions/{sessionId}/transcript", sessionId))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.available").value(false))
                        .andExpect(jsonPath("$.reason").value("identity-mismatch"))
                        .andExpect(jsonPath("$.events[?(@.text == 'Recorded child capture remains useful')]")
                                .isNotEmpty())
                        .andExpect(jsonPath("$.events[?(@.text == 'Parent transcript answer')]")
                                .isEmpty());
                Map<String, Object> withLocator = new java.util.LinkedHashMap<>(lineage);
                withLocator.put("transcript_path", childTranscript.toString());
                mockMvc.perform(post("/api/events")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "source", "claude",
                                        "clientSessionId", parent + ":" + agent,
                                        "eventType", "SubagentStop",
                                        "text", "Recorded child finished",
                                        "metadata", withLocator,
                                        "observedAt", "2026-10-03T12:00:02Z"))))
                        .andExpect(status().isOk());
                mockMvc.perform(get("/api/sessions/{sessionId}/transcript", sessionId))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.available").value(true))
                        .andExpect(jsonPath("$.events[?(@.text == 'Child transcript answer')].role")
                                .value(hasItem("assistant")))
                        .andExpect(jsonPath("$.events[?(@.text == 'Parent transcript answer')]")
                                .isEmpty())
                        .andExpect(jsonPath("$.events[?(@.text == 'Recorded child capture remains useful')]")
                                .isNotEmpty());
            } finally {
                Files.deleteIfExists(childTranscript);
                Files.deleteIfExists(parentTranscript);
                Files.deleteIfExists(children);
                Files.deleteIfExists(root.resolve(parent));
                Files.deleteIfExists(root);
            }
        }

        @Test
        void sessionListHidesSubagentChildrenUnlessIncludeChildrenIsSet() throws Exception {
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "claude",
                                      "clientSessionId": "lineage-parent",
                                      "eventType": "UserPromptSubmit",
                                      "role": "user",
                                      "text": "Spawn a reviewer subagent.",
                                      "observedAt": "2026-07-02T12:10:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "claude",
                                      "clientSessionId": "lineage-parent:agent-1",
                                      "eventType": "SubagentStart",
                                      "role": "agent",
                                      "metadata": {
                                        "agentId": "agent-1",
                                        "agentType": "code-reviewer",
                                        "parentClientSessionId": "lineage-parent"
                                      },
                                      "observedAt": "2026-07-02T12:10:01Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(get("/api/sessions").param("limit", "200"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.clientSessionId == 'lineage-parent')].title")
                            .value(hasItem("Spawn a reviewer subagent.")))
                    .andExpect(jsonPath("$[?(@.clientSessionId == 'lineage-parent:agent-1')]")
                            .isEmpty());

            mockMvc.perform(get("/api/sessions").param("limit", "200").param("includeChildren", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.clientSessionId == 'lineage-parent:agent-1')].spawnedBy")
                            .value(hasItem("lineage-parent")));
        }
    }

    @Nested
    @DisplayName("Browse recorded activity with feeds, facets, human-only filters, and dashboard totals")
    class EventHistory {

        @Test
        void eventFeedEndpointReturnsEnvelopeFiltersAndClientErrors() throws Exception {
            String key = "feed-http-" + UUID.randomUUID().toString().replace("-", "");
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "%s-decision",
                                      "eventType": "Decision",
                                      "role": "agent",
                                      "text": "HTTP feed decision %s",
                                      "cwd": "/tmp/%s",
                                      "metadata": { "title": "Feed decision" },
                                      "observedAt": "2026-07-01T12:00:00Z"
                                    }
                                    """.formatted(key, key, key)))
                    .andExpect(status().isOk());
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "%s-noise",
                                      "eventType": "UserPromptSubmit",
                                      "role": "user",
                                      "text": "HTTP feed noise %s",
                                      "cwd": "/tmp/%s",
                                      "metadata": { "title": "Feed noise" },
                                      "observedAt": "2026-07-01T12:01:00Z"
                                    }
                                    """.formatted(key, key, key)))
                    .andExpect(status().isOk());

            mockMvc.perform(get("/api/events")
                            .param("q", key)
                            .param("meaningful", "false")
                            .param("limit", "5"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.limit").value(5))
                    .andExpect(jsonPath("$.count").value(2))
                    .andExpect(jsonPath("$.items.length()").value(2))
                    .andExpect(jsonPath("$.items[0].cwd").value("/tmp/" + key))
                    // A human prompt titles its session with what the human said, over a client-supplied title.
                    .andExpect(jsonPath("$.items[0].sessionTitle").value("HTTP feed noise " + key))
                    .andExpect(jsonPath("$.items[0].id").isNotEmpty());

            mockMvc.perform(get("/api/events").param("q", key).param("meaningful", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].eventType").value("Decision"));

            mockMvc.perform(get("/api/events")
                            .param("q", "NOT kind:UserPromptSubmit " + key)
                            .param("meaningful", "false"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].eventType").value("Decision"));

            mockMvc.perform(get("/api/events").param("before", "not-a-cursor"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.status").value(400))
                    .andExpect(jsonPath("$.error.type").value("invalid_argument"));
        }

        @Test
        void eventFacetsEndpointReturnsScopedCountsWithHouseErrors() throws Exception {
            String key = "facets-http-" + UUID.randomUUID().toString().replace("-", "");
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex-%s",
                                      "clientSessionId": "%s-decision",
                                      "eventType": "Decision",
                                      "role": "agent",
                                      "text": "HTTP facet decision %s",
                                      "cwd": "/tmp/%s",
                                      "metadata": { "title": "Facet decision" },
                                      "observedAt": "2026-07-01T12:00:00Z"
                                    }
                                    """.formatted(key, key, key, key)))
                    .andExpect(status().isOk());
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "claude-%s",
                                      "clientSessionId": "%s-noise",
                                      "eventType": "UserPromptSubmit",
                                      "role": "user",
                                      "text": "HTTP facet noise %s",
                                      "cwd": "/tmp/%s",
                                      "metadata": { "title": "Facet noise" },
                                      "observedAt": "2026-07-01T12:01:00Z"
                                    }
                                    """.formatted(key, key, key, key)))
                    .andExpect(status().isOk());

            mockMvc.perform(get("/api/events/facets")
                            .param("q", "source:codex-" + key + " " + key)
                            .param("meaningful", "false"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(1))
                    .andExpect(jsonPath("$.reason").isEmpty())
                    // Drop-own-field: the other source still shows its would-be count.
                    .andExpect(jsonPath("$.fields.source.length()").value(2))
                    .andExpect(jsonPath("$.fields.source[0].value").isNotEmpty())
                    .andExpect(jsonPath("$.fields.source[0].count").isNumber())
                    .andExpect(jsonPath("$.fields.kind[0].value").value("Decision"))
                    .andExpect(jsonPath("$.fields.project[0].value").value("/tmp/" + key));

            // is:all in q beats meaningful=true on the wire — same precedence as the feed (D16).
            mockMvc.perform(get("/api/events/facets").param("q", key).param("meaningful", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(1));
            mockMvc.perform(get("/api/events/facets")
                            .param("q", key + " is:all")
                            .param("meaningful", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(2));

            mockMvc.perform(get("/api/events/facets").param("meaningful", "not-a-boolean"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.status").value(400))
                    .andExpect(jsonPath("$.error.type").value("invalid_argument"));
        }

        @Test
        void statsDashboardReturnsTotalsBreakdownsAndRecentActivity() throws Exception {
            String suffix = Long.toString(System.nanoTime());
            String codexSource = "stats-codex-" + suffix;
            String claudeSource = "stats-claude-" + suffix;
            String codexSession = "stats-dashboard-one-" + suffix;
            String claudeSession = "stats-dashboard-two-" + suffix;
            String decisionKind = "StatsDecision" + suffix;
            String handoffKind = "StatsHandoff" + suffix;

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "%s",
                                      "clientSessionId": "%s",
                                      "eventType": "%s",
                                      "role": "agent",
                                      "text": "Stats dashboard decision",
                                      "observedAt": "%sT10:00:00Z"
                                    }
                                    """.formatted(
                                            codexSource, codexSession, decisionKind, LocalDate.now(ZoneOffset.UTC))))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "%s",
                                      "clientSessionId": "%s",
                                      "eventType": "%s",
                                      "role": "agent",
                                      "text": "Stats dashboard handoff",
                                      "observedAt": "%sT10:05:00Z"
                                    }
                                    """.formatted(
                                            claudeSource, claudeSession, handoffKind, LocalDate.now(ZoneOffset.UTC))))
                    .andExpect(status().isOk());

            mockMvc.perform(get("/api/stats"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalSessions").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)))
                    .andExpect(jsonPath("$.totalEvents").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)))
                    .andExpect(jsonPath("$.eventsBySource[?(@.name == '%s')].count".formatted(codexSource))
                            .value(hasItem(1)))
                    .andExpect(jsonPath("$.eventsBySource[?(@.name == '%s')].count".formatted(claudeSource))
                            .value(hasItem(1)))
                    .andExpect(jsonPath("$.eventsByKind[?(@.name == '%s')].count".formatted(decisionKind))
                            .value(hasItem(1)))
                    .andExpect(jsonPath("$.eventsByKind[?(@.name == '%s')].count".formatted(handoffKind))
                            .value(hasItem(1)))
                    .andExpect(jsonPath("$.sessionsBySource[?(@.name == '%s')].count".formatted(codexSource))
                            .value(hasItem(1)))
                    .andExpect(jsonPath("$.sessionsBySource[?(@.name == '%s')].count".formatted(claudeSource))
                            .value(hasItem(1)))
                    .andExpect(jsonPath(
                                    "$.recentActivity[?(@.day == '%s')].count".formatted(LocalDate.now(ZoneOffset.UTC)))
                            .value(hasItem(org.hamcrest.Matchers.greaterThanOrEqualTo(2))));

            mockMvc.perform(post("/api/sessions/summarize")
                            .param("source", codexSource)
                            .param("clientSessionId", codexSession))
                    .andExpect(status().isOk());
            mockMvc.perform(post("/api/sessions/summarize")
                            .param("source", claudeSource)
                            .param("clientSessionId", claudeSession))
                    .andExpect(status().isOk());
        }

        @Test
        void humanOnlyParameterFiltersEveryReadSurface() throws Exception {
            String key = "human" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            String humanSession =
                    postEvent(key + "-h", "UserPromptSubmit", "user", "aside about " + key, "2019-01-03T12:00:00Z");
            postEvent(key + "-h", "PostToolUse", "tool", "tool mentions " + key, "2019-01-03T12:00:01Z");
            postEvent(
                    key + "-m",
                    "UserPromptSubmit",
                    "user",
                    "<task-notification>" + key + "</task-notification>",
                    "2019-01-03T12:00:02Z");

            mockMvc.perform(get("/api/events").param("q", key))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.count").value(3));
            mockMvc.perform(get("/api/events").param("q", key).param("humanOnly", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.count").value(1))
                    .andExpect(jsonPath("$.items[0].humanText").value("aside about " + key))
                    .andExpect(jsonPath("$.items[0].text").value("aside about " + key));
            // The UI always asks for meaningful events; human-only must supersede that filter, whose
            // predicate has no clause for prompts.
            mockMvc.perform(get("/api/events")
                            .param("q", key)
                            .param("meaningful", "true")
                            .param("humanOnly", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.count").value(1))
                    .andExpect(jsonPath("$.items[0].humanText").value("aside about " + key));
            mockMvc.perform(get("/api/events/facets")
                            .param("q", key)
                            .param("meaningful", "true")
                            .param("humanOnly", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(1));
            mockMvc.perform(get("/api/events/facets").param("q", key).param("humanOnly", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(1));
            mockMvc.perform(get("/api/events/facets").param("q", key))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(3));
            mockMvc.perform(get("/api/sessions/" + humanSession + "/events").param("humanOnly", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].humanText").value("aside about " + key));
            mockMvc.perform(get("/api/sessions/" + humanSession + "/events"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(2));
            mockMvc.perform(get("/api/sessions/" + humanSession + "/transcript").param("humanOnly", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.count").value(1))
                    .andExpect(jsonPath("$.events[0].humanText").value("aside about " + key));
            mockMvc.perform(get("/api/sessions").param("limit", "250").param("humanOnly", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.clientSessionId == '" + key + "-h')].firstHumanTurn")
                            .value(hasItem("aside about " + key)))
                    .andExpect(jsonPath("$[?(@.clientSessionId == '" + key + "-m')]")
                            .isEmpty());
            mockMvc.perform(get("/api/sessions").param("limit", "250"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.clientSessionId == '" + key + "-m')].firstHumanTurn")
                            .value(hasItem(org.hamcrest.Matchers.nullValue())));
            mockMvc.perform(get("/api/search").param("q", key).param("humanOnly", "true"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.local.length()").value(1))
                    .andExpect(jsonPath("$.local[0].humanText").value("aside about " + key));
            mockMvc.perform(get("/api/search").param("q", key))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.local.length()").value(3));
        }
    }

    @Nested
    @DisplayName("Summarize sessions and export their durable notes")
    class SessionSummaries {

        @Test
        void summarizeByClientSessionUsesSameSummaryPath() throws Exception {
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "summarize-client-session",
                                      "eventType": "UserPromptSubmit",
                                      "role": "user",
                                      "text": "Summarize this client session at finalization.",
                                      "observedAt": "2026-05-21T12:05:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/sessions/summarize")
                            .param("source", "codex")
                            .param("clientSessionId", "summarize-client-session"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.clientSessionId").value("summarize-client-session"))
                    .andExpect(jsonPath("$.summary").isNotEmpty());
        }

        @Test
        void summarizeMissingBackfillsRecentUnsummarizedSessions() throws Exception {
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "summarize-missing-session",
                                      "eventType": "UserPromptSubmit",
                                      "role": "user",
                                      "text": "This session should be summarized by the missing-summary backfill.",
                                      "observedAt": "2026-07-02T12:20:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/sessions/summarize-missing").param("limit", "1"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.requested").value(1))
                    .andExpect(jsonPath("$.summarized").value(1))
                    .andExpect(jsonPath("$.failed").value(0))
                    .andExpect(jsonPath("$.sessions[0].clientSessionId").value("summarize-missing-session"))
                    .andExpect(jsonPath("$.sessions[0].summary").isNotEmpty());
        }

        @Test
        void exportTargetsExposeConfiguredDestinations() throws Exception {
            mockMvc.perform(get("/api/exports/targets"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.id == 'obsidian')].label").value(hasItem("Obsidian")))
                    .andExpect(jsonPath("$[?(@.id == 'team-wiki')].label").value(hasItem("Team Wiki")));
        }

        @Test
        void exportSummaryToConfiguredMarkdownFileTargetWritesTemplatedNote() throws Exception {
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "configured-export-session",
                                      "eventType": "UserPromptSubmit",
                                      "role": "user",
                                      "text": "Export this summary to the configured markdown file target when I choose.",
                                      "metadata": { "title": "Configured export smoke" },
                                      "observedAt": "2026-05-21T12:30:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/sessions/summarize")
                            .param("source", "codex")
                            .param("clientSessionId", "configured-export-session"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.summary").isNotEmpty());

            String body = mockMvc.perform(post("/api/sessions/summarize")
                            .param("source", "codex")
                            .param("clientSessionId", "configured-export-session"))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            String sessionId = objectMapper.readTree(body).get("id").asText();

            String exportBody = mockMvc.perform(post("/api/sessions/{sessionId}/exports/team-wiki", sessionId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sessionId").value(sessionId))
                    .andExpect(jsonPath("$.targetId").value("team-wiki"))
                    .andExpect(jsonPath("$.targetLabel").value("Team Wiki"))
                    .andExpect(jsonPath("$.relativePath").isNotEmpty())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();

            JsonNode export = objectMapper.readTree(exportBody);
            Path note = Path.of(export.get("path").asText());
            String markdown = Files.readString(note);
            org.assertj.core.api.Assertions.assertThat(markdown)
                    .contains("black_box_session_id: \"" + sessionId + "\"")
                    .contains("client_session_id: \"configured-export-session\"")
                    .contains("## Summary");
        }

        @Test
        void exportSummaryToUnconfiguredTargetReturnsCleanClientError() throws Exception {
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "unconfigured-export-session",
                                      "eventType": "UserPromptSubmit",
                                      "role": "user",
                                      "text": "Export should fail cleanly when the target has no directory.",
                                      "metadata": { "title": "Unconfigured export smoke" },
                                      "observedAt": "2026-05-21T12:35:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            String body = mockMvc.perform(post("/api/sessions/summarize")
                            .param("source", "codex")
                            .param("clientSessionId", "unconfigured-export-session"))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            String sessionId = objectMapper.readTree(body).get("id").asText();

            mockMvc.perform(post("/api/sessions/{sessionId}/exports/unconfigured", sessionId))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.status").value(400))
                    .andExpect(jsonPath("$.error.type").value("request_failed"))
                    .andExpect(jsonPath("$.error.message")
                            .value("Export directory is not configured for target: unconfigured"));
        }
    }

    @Nested
    @DisplayName("Ask about remembered work and search local evidence")
    class RecallAndSearch {

        @Test
        void askStatusReportsLocalAskComponents() throws Exception {
            mockMvc.perform(get("/api/ask/status"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.lexical.available").value(true))
                    .andExpect(jsonPath("$.lexical.detail").value("SQLite FTS5 bm25 over recorded events"))
                    .andExpect(jsonPath("$.embeddings.enabled").value(false))
                    .andExpect(jsonPath("$.vectors.available").value(true))
                    .andExpect(jsonPath("$.embeddingModel").value("nomic-embed-text"))
                    .andExpect(jsonPath("$.retrievalMode").value("lexical"))
                    .andExpect(jsonPath("$.memoryIndex").doesNotExist())
                    .andExpect(jsonPath("$.elasticsearch").doesNotExist());
        }

        @Test
        void askRetrieveReturnsEmptyResultsWhenNothingMatches() throws Exception {
            mockMvc.perform(get("/api/ask/retrieve").param("q", "zqxunmatchedhistory"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.query").value("zqxunmatchedhistory"))
                    .andExpect(jsonPath("$.retrievalMode").value("lexical"))
                    .andExpect(jsonPath("$.degraded").value(false))
                    .andExpect(jsonPath("$.results").isArray())
                    .andExpect(jsonPath("$.results.length()").value(0));
        }

        @Test
        void askRetrieveRanksRecordedEventsAndCitesThem() throws Exception {
            String sessionId = postEvent(
                    "ask-ranking",
                    "Decision",
                    "assistant",
                    "Keep the quokkaledger cache warm; quokkaledger reads dominate startup.",
                    "2020-01-01T10:00:00Z");
            postEvent(
                    "ask-ranking",
                    "Observation",
                    "assistant",
                    "The quokkaledger was mentioned once alongside unrelated deploy notes.",
                    "2020-01-01T10:01:00Z");

            mockMvc.perform(get("/api/ask/retrieve").param("q", "What did we decide about the quokkaledger cache?"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.retrievalMode").value("lexical"))
                    .andExpect(jsonPath("$.results.length()").value(2))
                    .andExpect(jsonPath("$.results[0].number").value(1))
                    .andExpect(jsonPath("$.results[0].title").value(startsWith("Decision")))
                    .andExpect(jsonPath("$.results[0].sessionId").value(sessionId))
                    .andExpect(jsonPath("$.results[0].source").value("claude"))
                    .andExpect(jsonPath("$.results[0].timestamp").value("2020-01-01T10:00:00Z"))
                    .andExpect(jsonPath("$.results[0].snippet")
                            .value("Keep the quokkaledger cache warm; quokkaledger reads dominate startup."))
                    .andExpect(jsonPath("$.results[1].title").value(startsWith("Observation")));
        }

        @Test
        void askReturnsGroundedNoHitAnswerWhenNoMemoryHitsExist() throws Exception {
            mockMvc.perform(post("/api/ask")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "question": "What did we decide about agent memory?",
                                      "limit": 6
                                    }
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.answer").value("Answer not found in memory."))
                    .andExpect(jsonPath("$.citations").isArray())
                    .andExpect(jsonPath("$.citations.length()").value(0));
        }

        /**
         * {@code /api/search/fields} serves the curated field list so the query bar always has fields
         * to autocomplete. Each entry carries
         * {@code {name,type,searchable,aggregatable}}: the keyword-family fields are aggregatable, the
         * analyzed {@code text}/{@code title} fields are searchable but not aggregatable.
         */
        @Test
        void searchFieldsReturnsCuratedFieldList() throws Exception {
            mockMvc.perform(get("/api/search/fields"))
                    .andExpect(status().isOk())
                    // Keyword-family fields: searchable + aggregatable (value-enumerable).
                    .andExpect(jsonPath("$[?(@.name == 'source')].type").value(hasItem("keyword")))
                    .andExpect(jsonPath("$[?(@.name == 'source')].searchable").value(hasItem(true)))
                    .andExpect(jsonPath("$[?(@.name == 'source')].aggregatable").value(hasItem(true)))
                    .andExpect(jsonPath("$[?(@.name == 'eventType')].type").value(hasItem("keyword")))
                    .andExpect(jsonPath("$[?(@.name == 'toolName')].type").value(hasItem("keyword")))
                    .andExpect(jsonPath("$[?(@.name == 'cwd')].type").value(hasItem("keyword")))
                    .andExpect(
                            jsonPath("$[?(@.name == 'clientSessionId')].type").value(hasItem("keyword")))
                    .andExpect(jsonPath("$[?(@.name == 'sessionId')].type").value(hasItem("keyword")))
                    .andExpect(jsonPath("$[?(@.name == 'turnId')].type").value(hasItem("keyword")))
                    // Analyzed text fields: searchable but NOT aggregatable (value autocomplete yields none).
                    .andExpect(jsonPath("$[?(@.name == 'title')].type").value(hasItem("text")))
                    .andExpect(jsonPath("$[?(@.name == 'title')].aggregatable").value(hasItem(false)))
                    .andExpect(jsonPath("$[?(@.name == 'text')].type").value(hasItem("text")))
                    .andExpect(jsonPath("$[?(@.name == 'text')].searchable").value(hasItem(true)))
                    .andExpect(jsonPath("$[?(@.name == 'text')].aggregatable").value(hasItem(false)));
        }

        /**
         * {@code /api/search/values} answers from the SQL
         * {@code DISTINCT ... LIKE 'prefix%'} path. Seeding a {@code claude}-sourced event and querying
         * {@code field=source&prefix=cl} must return the distinct, prefix-matching {@code source} value,
         * proving the case-insensitive prefix path returns real stored data (not the curated field list).
         */
        @Test
        void searchValuesReturnsDistinctStoredValues() throws Exception {
            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "claude",
                                      "clientSessionId": "search-values-session",
                                      "eventType": "UserPromptSubmit",
                                      "role": "user",
                                      "text": "Seed a claude-sourced event so value autocomplete has a prefix match.",
                                      "observedAt": "2026-05-21T12:10:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(get("/api/search/values").param("field", "source").param("prefix", "cl"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$").value(hasItem("claude")));
        }

        /**
         * An unknown / unwhitelisted field must NOT 500 and must NOT leak SQL: the repository maps the
         * logical field name through a fixed switch (never interpolating user input as a column), so a
         * crafted, injection-shaped field resolves to no column and yields an empty list at HTTP 200.
         */
        @Test
        void searchValuesUnknownFieldReturnsEmptyWithoutSqlLeak() throws Exception {
            mockMvc.perform(get("/api/search/values")
                            .param("field", "bogus_field")
                            .param("prefix", "x"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$").value(empty()));

            // SQL-injection-shaped field name: still no 500, still an empty array, no leaked column data.
            mockMvc.perform(get("/api/search/values")
                            .param("field", "source); DROP TABLE agent_events;--")
                            .param("prefix", ""))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$").value(empty()))
                    .andExpect(jsonPath("$.length()").value(is(0)));
        }
    }

    @Nested
    @DisplayName("Follow project timelines and save synthesis with source links")
    class ProjectHistory {

        @Test
        void projectsReadModelGroupsSessionsAndBuildsTimeline() throws Exception {
            String cwd = "/tmp/black-box-projects-alpha";

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "projects-alpha-one",
                                      "eventType": "Decision",
                                      "role": "agent",
                                      "text": "Use SQLite source of truth",
                                      "cwd": "/tmp/black-box-projects-alpha",
                                      "metadata": {
                                        "kind": "decision",
                                        "decision": "Use SQLite source of truth",
                                        "rationale": "Raw events must remain authoritative."
                                      },
                                      "observedAt": "2026-05-21T11:00:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "projects-alpha-one",
                                      "eventType": "AssistantMessage",
                                      "role": "assistant",
                                      "text": "Implemented the reader",
                                      "cwd": "/tmp/black-box-projects-alpha",
                                      "observedAt": "2026-05-21T11:01:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "claude",
                                      "clientSessionId": "projects-alpha-two",
                                      "eventType": "PostToolUse",
                                      "role": "agent",
                                      "text": "Compiled project read model",
                                      "cwd": "/tmp/black-box-projects-alpha/",
                                      "toolName": "bash",
                                      "toolOutput": { "stdout": "build ok" },
                                      "observedAt": "2026-05-21T11:02:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "claude",
                                      "clientSessionId": "projects-alpha-two",
                                      "eventType": "UserPromptSubmit",
                                      "role": "user",
                                      "text": "User prompt should not become storyline",
                                      "cwd": "/tmp/black-box-projects-alpha/",
                                      "observedAt": "2026-05-21T11:03:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            String projectsBody = mockMvc.perform(get("/api/projects"))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            JsonNode project = projectByCanonicalKey(objectMapper.readTree(projectsBody), cwd);
            org.assertj.core.api.Assertions.assertThat(project).isNotNull();
            String projectKey = project.get("projectKey").asText();
            org.assertj.core.api.Assertions.assertThat(project.get("label").asText())
                    .isEqualTo(cwd);
            org.assertj.core.api.Assertions.assertThat(
                            project.get("sessionCount").asInt())
                    .isEqualTo(2);
            org.assertj.core.api.Assertions.assertThat(project.get("eventCount").asInt())
                    .isEqualTo(4);
            org.assertj.core.api.Assertions.assertThat(
                            project.get("savedMeldCount").asInt())
                    .isZero();

            mockMvc.perform(get("/api/projects/{projectKey}/sessions", projectKey))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(2))
                    .andExpect(jsonPath("$[?(@.clientSessionId == 'projects-alpha-one')].eventCount")
                            .value(hasItem(2)))
                    .andExpect(jsonPath("$[?(@.clientSessionId == 'projects-alpha-two')].eventCount")
                            .value(hasItem(2)));

            String timelineBody = mockMvc.perform(get("/api/projects/{projectKey}/timeline", projectKey)
                            .param("limit", "10"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.projectKey").value(projectKey))
                    .andExpect(jsonPath("$.items.length()").value(3))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            JsonNode items = objectMapper.readTree(timelineBody).get("items");
            org.assertj.core.api.Assertions.assertThat(textValues(items, "blockType"))
                    .contains("decision", "assistant", "tool");
            org.assertj.core.api.Assertions.assertThat(textValues(items, "headline"))
                    .contains("Use SQLite source of truth", "Implemented the reader", "Compiled project read model")
                    .doesNotContain("User prompt should not become storyline");

            mockMvc.perform(get("/api/projects/{projectKey}/melds", projectKey))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$").value(empty()));
        }

        @Test
        void projectMeldPreviewBuildsBoundedExportBundle() throws Exception {
            String cwd = "/tmp/black-box-meld-preview-alpha";

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "meld-preview-alpha-one",
                                      "eventType": "Decision",
                                      "role": "agent",
                                      "text": "Keep export bundle mode local by default",
                                      "cwd": "/tmp/black-box-meld-preview-alpha",
                                      "metadata": {
                                        "kind": "decision",
                                        "decision": "Keep export bundle mode local by default"
                                      },
                                      "observedAt": "2026-05-20T10:00:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "meld-preview-alpha-one",
                                      "eventType": "AssistantMessage",
                                      "role": "assistant",
                                      "text": "Added a deterministic bundle builder.",
                                      "cwd": "/tmp/black-box-meld-preview-alpha",
                                      "observedAt": "2026-05-20T10:01:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "claude",
                                      "clientSessionId": "meld-preview-alpha-two",
                                      "eventType": "PostToolUse",
                                      "role": "agent",
                                      "text": "Read the project service",
                                      "cwd": "/tmp/black-box-meld-preview-alpha/",
                                      "toolName": "Read",
                                      "toolInput": { "file_path": "src/main/java/dev/nathan/sbaagentic/project/ProjectService.java" },
                                      "toolOutput": { "result": "ok" },
                                      "observedAt": "2026-05-20T10:02:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            JsonNode project = projectByCanonicalKey(
                    objectMapper.readTree(mockMvc.perform(get("/api/projects"))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString()),
                    cwd);
            String projectKey = project.get("projectKey").asText();
            JsonNode sessions =
                    objectMapper.readTree(mockMvc.perform(get("/api/projects/{projectKey}/sessions", projectKey))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString());
            List<String> sessionIds = textValues(sessions, "id");

            mockMvc.perform(post("/api/projects/{projectKey}/melds/preview", projectKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("sessionIds", sessionIds, "executionMode", "export_bundle"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("bundle"))
                    .andExpect(jsonPath("$.executionMode").value("export_bundle"))
                    .andExpect(jsonPath("$.provider").value("local"))
                    .andExpect(jsonPath("$.model").value("context-bundle"))
                    .andExpect(jsonPath("$.projectKey").value(projectKey))
                    .andExpect(jsonPath("$.sessionCount").value(2))
                    .andExpect(jsonPath("$.evidenceCount").value(3))
                    .andExpect(
                            jsonPath("$.bundle").value(org.hamcrest.Matchers.containsString("# Project Meld Bundle")))
                    .andExpect(jsonPath("$.bundle")
                            .value(org.hamcrest.Matchers.containsString("Keep export bundle mode local by default")))
                    .andExpect(jsonPath("$.bundle").value(org.hamcrest.Matchers.containsString("ProjectService.java")))
                    .andExpect(jsonPath("$.degradationNotes").isArray());
        }

        @Test
        void projectMeldSavePersistsAndRoundTripsThroughProjectMeldList() throws Exception {
            String cwd = "/tmp/black-box-meld-save-alpha";

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "meld-save-alpha-one",
                                      "eventType": "Decision",
                                      "role": "agent",
                                      "text": "Save durable melds separately from raw events",
                                      "cwd": "/tmp/black-box-meld-save-alpha",
                                      "metadata": {
                                        "kind": "decision",
                                        "decision": "Save durable melds separately from raw events"
                                      },
                                      "observedAt": "2026-05-20T12:00:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "claude",
                                      "clientSessionId": "meld-save-alpha-two",
                                      "eventType": "Handoff",
                                      "role": "assistant",
                                      "text": "Next action is to wire source links.",
                                      "cwd": "/tmp/black-box-meld-save-alpha/",
                                      "metadata": {
                                        "kind": "handoff",
                                        "contextSummary": "Next action is to wire source links."
                                      },
                                      "observedAt": "2026-05-20T12:01:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            JsonNode project = projectByCanonicalKey(
                    objectMapper.readTree(mockMvc.perform(get("/api/projects"))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString()),
                    cwd);
            org.assertj.core.api.Assertions.assertThat(project).isNotNull();
            String projectKey = project.get("projectKey").asText();
            List<String> sessionIds = textValues(
                    objectMapper.readTree(mockMvc.perform(get("/api/projects/{projectKey}/sessions", projectKey))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString()),
                    "id");

            String saveBody = mockMvc.perform(post("/api/melds")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "projectKey", projectKey,
                                    "title", "Durable source-link meld",
                                    "body", "This saved meld preserves provenance for both source sessions.",
                                    "provider", "local",
                                    "model", "context-bundle",
                                    "executionMode", "export_bundle",
                                    "savedFromPreview", true,
                                    "sessionIds", sessionIds,
                                    "metadata", Map.of("bundleChars", 120)))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").isNotEmpty())
                    .andExpect(jsonPath("$.projectKey").value(projectKey))
                    .andExpect(jsonPath("$.canonicalKey").value(cwd))
                    .andExpect(jsonPath("$.title").value("Durable source-link meld"))
                    .andExpect(
                            jsonPath("$.body").value("This saved meld preserves provenance for both source sessions."))
                    .andExpect(jsonPath("$.provider").value("local"))
                    .andExpect(jsonPath("$.model").value("context-bundle"))
                    .andExpect(jsonPath("$.promptVersion").value("project-meld-v1"))
                    .andExpect(jsonPath("$.executionMode").value("export_bundle"))
                    .andExpect(jsonPath("$.savedFromPreview").value(true))
                    .andExpect(jsonPath("$.sessions.length()").value(2))
                    .andExpect(jsonPath("$.sessions[0].id").value(sessionIds.get(0)))
                    .andExpect(jsonPath("$.sessions[1].id").value(sessionIds.get(1)))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            String meldId = objectMapper.readTree(saveBody).get("id").asText();

            mockMvc.perform(get("/api/projects/{projectKey}/melds", projectKey))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].id").value(meldId))
                    .andExpect(jsonPath("$[0].sessions[0].id").value(sessionIds.get(0)))
                    .andExpect(jsonPath("$[0].sessions[1].id").value(sessionIds.get(1)));

            mockMvc.perform(get("/api/projects/{projectKey}/timeline", projectKey)
                            .param("limit", "10"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.count").value(3))
                    .andExpect(jsonPath("$.items[2].sourceType").value("saved_meld"))
                    .andExpect(jsonPath("$.items[2].blockType").value("synthesis"))
                    .andExpect(jsonPath("$.items[2].headline").value("Durable source-link meld"))
                    .andExpect(jsonPath("$.items[2].text")
                            .value("This saved meld preserves provenance for both source sessions."))
                    .andExpect(jsonPath("$.items[2].source").value("meld"))
                    .andExpect(jsonPath("$.items[2].sourceSessions.length()").value(2))
                    .andExpect(jsonPath("$.items[2].sourceSessions[0].id").value(sessionIds.get(0)))
                    .andExpect(jsonPath("$.items[2].sourceSessions[1].id").value(sessionIds.get(1)));
        }

        @Test
        void projectMeldSaveRejectsCrossProjectSelectionWithoutWritingMeld() throws Exception {
            String cwd = "/tmp/black-box-meld-save-cross-alpha";
            String otherCwd = "/tmp/black-box-meld-save-cross-beta";

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "meld-save-cross-alpha-one",
                                      "eventType": "Decision",
                                      "role": "agent",
                                      "text": "Alpha save input",
                                      "cwd": "/tmp/black-box-meld-save-cross-alpha",
                                      "observedAt": "2026-05-20T13:00:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "meld-save-cross-beta-one",
                                      "eventType": "Decision",
                                      "role": "agent",
                                      "text": "Beta save input",
                                      "cwd": "/tmp/black-box-meld-save-cross-beta",
                                      "observedAt": "2026-05-20T13:01:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            JsonNode projects = objectMapper.readTree(mockMvc.perform(get("/api/projects"))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString());
            String projectKey =
                    projectByCanonicalKey(projects, cwd).get("projectKey").asText();
            String otherProjectKey =
                    projectByCanonicalKey(projects, otherCwd).get("projectKey").asText();
            String localSessionId = objectMapper
                    .readTree(mockMvc.perform(get("/api/projects/{projectKey}/sessions", projectKey))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString())
                    .get(0)
                    .get("id")
                    .asText();
            String foreignSessionId = objectMapper
                    .readTree(mockMvc.perform(get("/api/projects/{projectKey}/sessions", otherProjectKey))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString())
                    .get(0)
                    .get("id")
                    .asText();
            Long before = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM session_melds", Long.class);

            mockMvc.perform(post("/api/melds")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "projectKey", projectKey,
                                    "title", "Rejected cross-project meld",
                                    "body", "This should not be saved.",
                                    "provider", "local",
                                    "model", "context-bundle",
                                    "executionMode", "export_bundle",
                                    "savedFromPreview", true,
                                    "sessionIds", List.of(localSessionId, foreignSessionId)))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.message")
                            .value(org.hamcrest.Matchers.containsString(
                                    "Selected sessions must belong to this project")));

            Long after = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM session_melds", Long.class);
            org.assertj.core.api.Assertions.assertThat(after).isEqualTo(before);
            mockMvc.perform(get("/api/projects/{projectKey}/melds", projectKey))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$").value(empty()));
        }

        @Test
        void projectMeldPreviewRejectsCrossProjectSessionSelection() throws Exception {
            String cwd = "/tmp/black-box-meld-cross-alpha";
            String otherCwd = "/tmp/black-box-meld-cross-beta";

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "meld-cross-alpha-one",
                                      "eventType": "Decision",
                                      "role": "agent",
                                      "text": "Alpha decision",
                                      "cwd": "/tmp/black-box-meld-cross-alpha",
                                      "observedAt": "2026-05-20T11:00:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source": "codex",
                                      "clientSessionId": "meld-cross-beta-one",
                                      "eventType": "Decision",
                                      "role": "agent",
                                      "text": "Beta decision",
                                      "cwd": "/tmp/black-box-meld-cross-beta",
                                      "observedAt": "2026-05-20T11:01:00Z"
                                    }
                                    """))
                    .andExpect(status().isOk());

            JsonNode projects = objectMapper.readTree(mockMvc.perform(get("/api/projects"))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString());
            String projectKey =
                    projectByCanonicalKey(projects, cwd).get("projectKey").asText();
            String otherProjectKey =
                    projectByCanonicalKey(projects, otherCwd).get("projectKey").asText();
            String foreignSessionId = objectMapper
                    .readTree(mockMvc.perform(get("/api/projects/{projectKey}/sessions", otherProjectKey))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString())
                    .get(0)
                    .get("id")
                    .asText();

            mockMvc.perform(post("/api/projects/{projectKey}/melds/preview", projectKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("sessionIds", List.of(foreignSessionId), "executionMode", "export_bundle"))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.message")
                            .value(org.hamcrest.Matchers.containsString(
                                    "Selected sessions must belong to this project")));
        }
    }

    @Nested
    @DisplayName("Explain missing resources and invalid requests with client errors")
    class RequestFailures {

        @Test
        void missingStaticAndDiscoveryResourcesReturnNotFound() throws Exception {
            mockMvc.perform(get("/app.js")).andExpect(status().isNotFound());

            mockMvc.perform(get("/.well-known/openid-configuration/mcp")).andExpect(status().isNotFound());
        }

        @Test
        void clientRequestMistakesReturnTypedClientErrorsNotInternalFailures() throws Exception {
            mockMvc.perform(get("/api/ask"))
                    .andExpect(status().isMethodNotAllowed())
                    .andExpect(jsonPath("$.error.status").value(405))
                    .andExpect(jsonPath("$.error.type").value("method_not_allowed"))
                    .andExpect(jsonPath("$.error.message").value("Method GET is not supported for this endpoint."));

            mockMvc.perform(get("/api/search"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.status").value(400))
                    .andExpect(jsonPath("$.error.type").value("missing_parameter"))
                    .andExpect(jsonPath("$.error.message").value("Missing required query parameter: q"));

            mockMvc.perform(post("/api/ask")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.status").value(400))
                    .andExpect(jsonPath("$.error.type").value("malformed_json"))
                    .andExpect(jsonPath("$.error.message").value("Malformed JSON request body."));
        }
    }

    private JsonNode projectByCanonicalKey(JsonNode projects, String canonicalKey) {
        for (JsonNode project : projects) {
            if (canonicalKey.equals(project.path("canonicalKey").asText())) {
                return project;
            }
        }

        return null;
    }

    private List<String> textValues(JsonNode items, String fieldName) {
        java.util.ArrayList<String> values = new java.util.ArrayList<>();
        for (JsonNode item : items) {
            values.add(item.path(fieldName).asText());
        }

        return values;
    }

    private String postEvent(String client, String type, String role, String text, String at) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "source", "claude",
                "clientSessionId", client,
                "eventType", type,
                "role", role,
                "text", text,
                "observedAt", at));
        String response = mockMvc.perform(post("/api/events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();

        return objectMapper.readTree(response).path("sessionId").asText();
    }
}
