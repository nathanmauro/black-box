package dev.nathan.sbaagentic.memory;

import dev.nathan.sbaagentic.recording.AgentEvent;
import java.util.List;

public record SearchResponse(String query, List<AgentEvent> local) {}
