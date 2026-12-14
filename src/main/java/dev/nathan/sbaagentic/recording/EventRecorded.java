package dev.nathan.sbaagentic.recording;

/** Synchronous post-persistence event for optional subscribers (stream, lineage, embeddings). */
public record EventRecorded(AgentSession session, AgentEvent event) {}
