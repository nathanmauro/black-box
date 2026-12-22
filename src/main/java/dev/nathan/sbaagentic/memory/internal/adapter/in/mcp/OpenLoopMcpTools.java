package dev.nathan.sbaagentic.memory.internal.adapter.in.mcp;

import dev.nathan.sbaagentic.recording.OpenLoopOperations;
import dev.nathan.sbaagentic.recording.UnaccountedLoops;
import java.util.function.Supplier;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.stereotype.Component;

/** The one-step read of every open loop no handoff has closed, on a handoff or set aside. */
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
            description = "List every open loop that no handoff has closed, across all sessions and projects,"
                    + " oldest first. Each item gives the loop's id and exact text, when it was first stated,"
                    + " the handoff that holds it or set it aside, and its state: open (on a session's current"
                    + " handoff), set-aside (left off a later handoff without being closed), or expired (its"
                    + " session has recorded nothing for the server's expiry window; still on record). Only open"
                    + " loops are listed unless you ask otherwise; counts gives the size of all three piles. To"
                    + " settle one, write a handoff that closes it by id in closedLoops (done, dropped, or"
                    + " superseded) or keeps it by starting an openLoops entry with its id. A loop still open on"
                    + " another session's current handoff changes only when your handoff names that handoff's"
                    + " first eight characters in contextSummary.")
    public UnaccountedLoops unaccountedLoops(
            @ToolParam(required = false, description = "Only handoffs for this repo path or a path under it.")
                    String repo,
            @ToolParam(required = false, description = "Hours of handoffs to read; default 720, maximum 8784.")
                    Integer withinHours,
            @ToolParam(required = false, description = "Most loops to return; default 50, maximum 500.") Integer limit,
            @ToolParam(
                            required = false,
                            description = "Which loops to list: open (the default), set-aside, expired, or all.")
                    String state) {
        return openLoops.unaccounted(
                repo,
                withinHours == null ? OpenLoopOperations.DEFAULT_WITHIN_HOURS : withinHours,
                limit == null ? OpenLoopOperations.DEFAULT_LIMIT : limit,
                state);
    }
}
