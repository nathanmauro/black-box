package dev.nathan.sbaagentic.platform.internal.adapter.in.mcp;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class McpToolConfiguration {
    private static final Set<String> COMPACT_TOOLS = Set.of(
            "captureDecision",
            "captureHandoff",
            "captureObservation",
            "setBroadcast",
            "clearBroadcast",
            "listBroadcasts",
            "recallContext",
            "recentSessions",
            "searchContext");

    @Bean
    ToolCallbackProvider agenticToolCallbacks(
            List<Supplier<ToolCallback[]>> toolGroups, @Value("${sba.mcp.compact-catalog:false}") boolean compact) {
        ToolCallback[] callbacks = toolGroups.stream()
                .flatMap(group -> Arrays.stream(group.get()))
                .filter(callback -> !compact
                        || COMPACT_TOOLS.contains(callback.getToolDefinition().name()))
                .map(DatabaseErrorSafeToolCallback::new)
                .toArray(ToolCallback[]::new);

        return ToolCallbackProvider.from(callbacks);
    }
}
