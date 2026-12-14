import type { AgentEvent, ToolOutputResponse } from "./api";

// Matches the preview marker whether the stored JSON kept "…" raw or escaped it.
const TRIM_MARKER = /\[trimmed \d+ chars; full output in transcript\]/;

/** Whether old tool output in this event was trimmed to a preview that can be reloaded. */
export function hasTrimmedOutput(event: AgentEvent): boolean {
  return [event.text, event.toolInputJson, event.toolOutputJson].some(
    (value) => typeof value === "string" && TRIM_MARKER.test(value),
  );
}

/** The event with its verified original columns swapped in. */
export function withFullOutput(event: AgentEvent, loaded: ToolOutputResponse): AgentEvent {
  return {
    ...event,
    text: loaded.text ?? null,
    toolInputJson: loaded.toolInputJson ?? null,
    toolOutputJson: loaded.toolOutputJson ?? null,
    metadata: parsedMetadata(loaded.metadataJson, event.metadata),
  };
}

function parsedMetadata(json: string | null | undefined, fallback: unknown): unknown {
  if (!json) return fallback;
  try {
    return JSON.parse(json);
  } catch {
    return fallback;
  }
}
