package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import dev.nathan.sbaagentic.recording.OpenLoopOperations;
import dev.nathan.sbaagentic.recording.UnaccountedLoops;
import java.util.function.Supplier;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.stereotype.Component;

/** The one-step read of every open loop no handoff has closed. */
@Component
public class OpenLoopMcpTools implements Supplier<ToolCallback[]> {

    private final OpenLoopOperations openLoops;

    public OpenLoopMcpTools(OpenLoopOperations openLoops) {
        this.openLoops = openLoops;
    }

    @Override
    public ToolCallback[] get() {
        return MethodToolCallbackProvider.builder().toolObjects(this).build().getToolCallbacks();
    }

    @Tool(
            description = "List every open loop that no handoff has closed yet, across all sessions and projects,"
                    + " oldest first. Each item gives the loop's exact text, when it was first stated, and the"
                    + " session's current handoff that holds it. To account for one, write a handoff that names"
                    + " that handoff's first eight characters in contextSummary and lists the loop in closedLoops"
                    + " (done or dropped), or keep it open by carrying it.")
    public UnaccountedLoops unaccountedLoops(
            @ToolParam(required = false, description = "Only handoffs for this repo path or a path under it.")
                    String repo,
            @ToolParam(required = false, description = "Hours of handoffs to read; default 720, maximum 8784.")
                    Integer withinHours,
            @ToolParam(required = false, description = "Most loops to return; default 50, maximum 500.")
                    Integer limit) {
        return openLoops.unaccounted(
                repo,
                withinHours == null ? OpenLoopOperations.DEFAULT_WITHIN_HOURS : withinHours,
                limit == null ? OpenLoopOperations.DEFAULT_LIMIT : limit);
    }
}
