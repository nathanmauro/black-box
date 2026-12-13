package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import dev.nathan.sbaagentic.memory.CompactSearchOperations;
import dev.nathan.sbaagentic.memory.CompactSearchResult;
import dev.nathan.sbaagentic.memory.internal.application.CompactSearchJson;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.execution.ToolCallResultConverter;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.stereotype.Component;

@Component
public class CompactSearchMcpTools implements Supplier<ToolCallback[]> {
    private final CompactSearchOperations search;

    public CompactSearchMcpTools(CompactSearchOperations search) {
        this.search = search;
    }

    @Tool(
            description = "Discover captured evidence with bounded excerpts and source references. Prefer this over raw"
                    + " searchSessions. Use recallContext first for prior structured intent. Supports source:,"
                    + " kind:, session:, since:, until:, last:. until: dates include the entire day in server"
                    + " timezone; before: is unsupported. Filtered queries search canonical local storage only."
                    + " Check status, coverage and truncation before inferring absence. Source candidates and"
                    + " matching text do not prove origin or causation.",
            resultConverter = JsonConverter.class)
    public CompactSearchResult searchContext(
            @ToolParam(
                            description =
                                    "Nonblank query, at most 1024 UTF-16 units. Quote a whole operator token to search"
                                            + " it literally.")
                    String query,
            @ToolParam(required = false, description = "Global result limit; default 3, maximum 50.") Integer limit,
            @ToolParam(
                            required = false,
                            description =
                                    "Serialized application JSON UTF-8 byte budget; default 2400, range 2048–64000."
                                            + " The default also caps the response at 600 o200k_base tokens. MCP framing is additional.")
                    Integer maxBytes,
            @ToolParam(
                            required = false,
                            description =
                                    "Exclude one exact internal or client session ID before selecting candidates.")
                    String excludeSession,
            @ToolParam(
                            required = false,
                            description = "Default true: group identical complete observer text as origin-unknown"
                                    + " similarity, never decisions. False lists individual events.")
                    Boolean groupSimilar) {

        CompactSearchResult result = search.search(
                query, limit == null ? 3 : limit, maxBytes == null ? 2400 : maxBytes, excludeSession, groupSimilar);
        if ((maxBytes != null && maxBytes > 2400) || fitsDefault(result)) {

            return result;
        }

        var rows = McpTokenBudget.fitRanked(
                result.items(),
                result.maxBytes(),
                CompactSearchMcpTools::clipExcerpt,
                hits -> fitsDefault(withHits(result, hits)));
        if (rows.isPresent()) {

            return withHits(result, rows.orElseThrow());
        }

        return new CompactSearchResult(
                "invalid_request",
                null,
                0,
                List.of(),
                Map.of(),
                Map.of(),
                false,
                0,
                result.maxBytes(),
                List.of(
                        "Query/filter metadata exceeds the compact token budget. Shorten the query or request a larger maxBytes."));
    }

    private static boolean fitsDefault(CompactSearchResult result) {

        return McpTokenBudget.fits(CompactSearchJson.write(result), result.maxBytes(), McpTokenBudget.INDEX);
    }

    private static CompactSearchResult withHits(CompactSearchResult result, List<CompactSearchResult.Hit> hits) {

        return new CompactSearchResult(
                result.status(),
                result.query(),
                hits.size(),
                hits,
                result.appliedFilters(),
                result.coverage(),
                true,
                result.omittedItems() + result.items().size() - hits.size(),
                result.maxBytes(),
                result.diagnostics());
    }

    private static CompactSearchResult.Hit clipExcerpt(CompactSearchResult.Hit hit, int allowance) {
        String text = McpTokenBudget.excerpt(hit.excerpt(), allowance);

        return new CompactSearchResult.Hit(
                hit.eventId(),
                hit.sessionId(),
                hit.clientSessionId(),
                hit.source(),
                hit.eventType(),
                hit.role(),
                hit.observedAt(),
                text,
                hit.excerptTruncated() || !Objects.equals(text, hit.excerpt()),
                hit.backends(),
                hit.provenance(),
                hit.sourceReference(),
                hit.similarEventIds(),
                hit.similarCount(),
                hit.similarMembersTruncated());
    }

    @Override
    public ToolCallback[] get() {

        return MethodToolCallbackProvider.builder().toolObjects(this).build().getToolCallbacks();
    }

    public static final class JsonConverter implements ToolCallResultConverter {
        @Override
        public String convert(Object result, Type returnType) {

            return CompactSearchJson.write(result);
        }
    }
}
