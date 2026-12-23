package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import dev.nathan.sbaagentic.memory.*;
import dev.nathan.sbaagentic.recording.*;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;

class McpTokenBudgetTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Encoding ORACLE = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
    private static final String DENSE = "ꙮ誾🧬\\\"\nվξ".repeat(1500);
    private static final Instant NOW = Instant.parse("2024-04-15T10:00:00Z");

    @Test
    void missingBundledVocabularyFallsBackToTheUtf8ByteBound() throws Exception {
        URL[] urls = {
            McpTokenBudget.class.getProtectionDomain().getCodeSource().getLocation(),
            Encodings.class.getProtectionDomain().getCodeSource().getLocation(),
            LoggerFactory.class.getProtectionDomain().getCodeSource().getLocation()
        };
        try (var isolated = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader()) {
            @Override
            public URL getResource(String name) {
                return name.endsWith("o200k_base.tiktoken") ? null : super.getResource(name);
            }
        }) {
            var type = isolated.loadClass(McpTokenBudget.class.getName());
            var fits = type.getDeclaredMethod("fits", String.class, int.class, int.class);
            fits.setAccessible(true);
            String compact = "a".repeat(601);
            assertThat(ORACLE.countTokensOrdinary(compact)).isLessThan(600);
            assertThat(fits.invoke(null, compact, 2400, 600)).isEqualTo(false);
            assertThat(fits.invoke(null, "é".repeat(300), 2400, 600)).isEqualTo(true);
            assertThat(fits.invoke(null, "é".repeat(301), 2400, 600)).isEqualTo(false);
        }
    }

    @Test
    void indexAndFetchKeepRankedReferencesAndBoundTheCompleteWireWithReceipts() throws Exception {
        var catalog = mock(RecordingCatalog.class);
        var recall = mock(MemoryRecallOperations.class);
        var callback = Arrays.stream(new MemoryMcpTools(catalog, recall, null, null, null, null).get())
                .filter(tool -> tool.getToolDefinition().name().equals("recallContext"))
                .findFirst()
                .orElseThrow();
        var ids = new ArrayList<String>();
        var found = new LinkedHashMap<String, EventTextExcerpt>();
        var hits = new ArrayList<RecalledItem>();
        for (int i = 1; i <= 5; i++) {
            String id = new UUID(42L, i).toString();
            ids.add(id);
            hits.add(new RecalledItem(
                    id,
                    "session-" + i,
                    "decision",
                    "fixture",
                    "client",
                    null,
                    NOW,
                    DENSE,
                    null,
                    List.of(),
                    null,
                    List.of(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    i == 1 ? null : RecalledItem.MATCHED_BY_WORDS));
            found.put(id, new EventTextExcerpt(id, "session-" + i, "fixture", "Decision", NOW.toString(), DENSE));
        }
        when(recall.recall(eq("fixture"), eq(0), isNull(), eq(5)))
                .thenReturn(new RecallResult("fixture", 168, List.of("decision"), 5, hits, "lexical"));
        when(catalog.eventTextExcerpts(eq(ids), anyInt())).thenReturn(found);
        for (boolean fetch : List.of(false, true)) {
            Map<String, Object> request = new LinkedHashMap<>();
            if (fetch) request.put("ids", ids);
            else {
                request.put("repoOrTopic", "fixture");
                request.put("limit", 5);
            }
            String raw = callback.call(JSON.writeValueAsString(request));
            var result = JSON.readTree(raw);
            assertThat(ORACLE.countTokensOrdinary(raw)).isLessThanOrEqualTo(fetch ? 1500 : 600);
            assertThat(raw.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(fetch ? 6000 : 2400);
            assertThat(result.path("items")).hasSize(5);
            assertThat(result.path("truncated").asBoolean()).isTrue();
            for (int i = 0; i < ids.size(); i++) {
                var item = result.path("items").get(i);
                assertThat(item.path("eventId").asText()).isEqualTo(ids.get(i));
                assertThat(item.path("sessionId").asText()).isEqualTo("session-" + (i + 1));
                assertThat(item.has("match")).isEqualTo(!fetch && i > 0);
                String excerpt = item.path(fetch ? "text" : "headline").asText();
                assertThat(excerpt).isNotEmpty().endsWith("…");
                assertThat(DENSE).startsWith(excerpt.substring(0, excerpt.length() - 1));
            }
            request.put("ifUnchanged", result.path("receipt").asText());
            String repeat = callback.call(JSON.writeValueAsString(request));
            assertThat(JSON.readTree(repeat).path("mode").asText()).isEqualTo("unchanged");
            assertThat(ORACLE.countTokensOrdinary(repeat)).isLessThanOrEqualTo(600);
        }
    }

    @Test
    void searchKeepsTheExactSourceReferenceAndHonorsExplicitByteBudgets() throws Exception {
        var service = mock(CompactSearchOperations.class);
        var ref = new CompactSearchResult.SourceReference(
                "available", "/events/fixture", "/browse/fixture", null, null, null);
        String excerpt = "ꙮ".repeat(465);
        var hit = new CompactSearchResult.Hit(
                "event",
                "session",
                "client",
                "fixture",
                "Decision",
                "agent",
                NOW.toString(),
                excerpt,
                false,
                List.of("local"),
                "canonical",
                ref,
                List.of(),
                1,
                false);
        var initial = new CompactSearchResult(
                "ok", "fixture", 1, List.of(hit), Map.of(), Map.of(), false, 0, 2400, List.of());
        when(service.search(eq("fixture"), eq(3), anyInt(), isNull(), isNull())).thenReturn(initial);
        ToolCallback tool = new CompactSearchMcpTools(service).get()[0];
        String compact = tool.call("{\"query\":\"fixture\"}");
        assertThat(ORACLE.countTokensOrdinary(compact)).isLessThanOrEqualTo(600);
        var bounded = JSON.readTree(compact).path("items").get(0);
        assertThat(bounded.path("sourceReference").path("eventPath").asText()).isEqualTo(ref.eventPath());
        assertThat(bounded.path("sourceReference").path("browsePath").asText()).isEqualTo(ref.browsePath());
        assertThat(bounded.path("excerptTruncated").asBoolean()).isTrue();
        String expanded = tool.call("{\"query\":\"fixture\",\"maxBytes\":3200}");
        assertThat(ORACLE.countTokensOrdinary(expanded)).isGreaterThan(600);
        assertThat(JSON.readTree(expanded).path("items").get(0).path("excerpt").asText())
                .isEqualTo(excerpt);
    }

    @Test
    void searchReportsOversizedMandatoryMetadataWithoutEchoingIt() throws Exception {
        var service = mock(CompactSearchOperations.class);
        String query = "ꙮ".repeat(475);
        var envelope =
                new CompactSearchResult("ok", query, 0, List.of(), Map.of(), Map.of(), false, 0, 2400, List.of());
        when(service.search(eq(query), eq(3), eq(2400), isNull(), isNull())).thenReturn(envelope);
        ToolCallback tool = new CompactSearchMcpTools(service).get()[0];
        String reply = tool.call(JSON.writeValueAsString(Map.of("query", query)));
        assertThat(ORACLE.countTokensOrdinary(reply)).isLessThanOrEqualTo(600);
        assertThat(JSON.readTree(reply).path("status").asText()).isEqualTo("invalid_request");
        assertThat(reply).doesNotContain(query);
    }

    @Test
    void recentSessionIndexKeepsIdsAndExactFullSessionRemainsAvailable() throws Exception {
        var catalog = mock(RecordingCatalog.class);
        var sessions = new ArrayList<AgentSession>();
        for (int i = 0; i < 15; i++)
            sessions.add(new AgentSession(
                    "session-" + i, "fixture", "client-" + i, DENSE, null, null, NOW, NOW, 2, null, DENSE));
        when(catalog.recentSessions(15, false, false, false)).thenReturn(sessions);
        when(catalog.findSessionById("session-0")).thenReturn(Optional.of(sessions.getFirst()));
        ToolCallback tool = Arrays.stream(new MemoryMcpTools(catalog, null, null, null, null, null).get())
                .filter(candidate -> candidate.getToolDefinition().name().equals("recentSessions"))
                .findFirst()
                .orElseThrow();
        String compact = tool.call("{\"limit\":15}");
        assertThat(ORACLE.countTokensOrdinary(compact)).isLessThanOrEqualTo(600);
        var items = JSON.readTree(compact);
        assertThat(items).isNotEmpty();
        for (int i = 0; i < items.size(); i++)
            assertThat(items.get(i).path("id").asText()).isEqualTo("session-" + i);
        String exact = tool.call("{\"id\":\"session-0\"}");
        assertThat(JSON.readTree(exact).get(0).path("firstHumanTurn").asText()).isEqualTo(DENSE);
    }
}
