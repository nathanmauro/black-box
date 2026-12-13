// Capture clients have used title case, camel case and underscored names for the same event.
// Keep the wire value on the event; use the canonical name only for presentation.
const knownTypes = [
  "Decision",
  "Handoff",
  "Observation",
  "Idea",
  "Evidence",
  "Projection",
  "UserPromptSubmit",
  "PreToolUse",
  "PostToolUse",
  "PostToolUseFailure",
  "SessionStart",
  "SessionEnd",
];
const names = new Map(knownTypes.map((name) => [name.toLowerCase(), name]));

export function displayEventType(raw: string | null | undefined): string {
  if (!raw) return "Event";
  return names.get(raw.toLowerCase().replace(/[_-]/g, "")) ?? raw;
}
