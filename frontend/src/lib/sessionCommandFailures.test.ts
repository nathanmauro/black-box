import { expect, it } from "vitest";
import type { AgentEvent } from "./api";
import { commandOutput, commandReceipt, sessionCommands } from "./sessionCommands";

function shell(
  id: string,
  eventType: string,
  command: string | null,
  call: string | null,
  extra: Partial<AgentEvent> = {},
): AgentEvent {
  return {
    id,
    sessionId: "session",
    source: "claude",
    observedAt: "2026-08-30T14:00:00Z",
    clientSessionId: "client",
    eventType,
    toolName: "Bash",
    toolInputJson: command === null ? null : JSON.stringify({ command }),
    metadata: call ? { tool_use_id: call } : {},
    ...extra,
  };
}

it("keeps a keyed tool failure, its measured time and its retained output on one command", () => {
  const start = shell("start", "PreToolUse", "fixture", "one");

  for (const command of ["fixture", null]) {
    const result = shell("failure", "post_tool_use_failure", command, "one", {
      toolOutputJson: '{"output":"retained end"}',
      metadata: {
        tool_use_id: "one",
        duration_ms: 25,
        commandReceipt: {
          version: 1,
          truncated: true,
          outputBytes: 6500,
          fullAtCapture: true,
          sha256: "a".repeat(64),
        },
      },
    });
    const rows = sessionCommands([start, result]);

    expect(rows).toHaveLength(1);
    expect(rows[0]).toMatchObject({ id: "start", command: "fixture", result, durationMs: 25 });
    expect(commandOutput(rows[0].result)?.output).toBe("retained end");
    expect(commandReceipt(rows[0].result)).toMatchObject({
      outputBytes: 6500,
      truncated: true,
      fullAtCapture: true,
    });
  }
});

it("preserves a detached failure without inventing a command or borrowing another session's input", () => {
  const pending = shell("pending", "PreToolUse", "fixture", "one");
  const detached = shell("unknown", "PostToolUseFailure", null, null, {
    toolOutputJson: '{"error":"not started"}',
  });
  const other = shell("other", "PostToolUseFailure", null, "one", { sessionId: "other" });
  const mismatch = shell("mismatch", "PostToolUseFailure", "another", "one");
  const rows = sessionCommands([pending, detached, other, mismatch]);

  expect(rows.map((row) => [row.id, row.command, row.result?.id])).toEqual([
    ["pending", "fixture", undefined],
    ["unknown", null, "unknown"],
    ["other", null, "other"],
    ["mismatch", "another", "mismatch"],
  ]);
});

it("requires a unique pending call even if an upstream ID is reused", () => {
  const events = [
    shell("first", "PreToolUse", "one", "reused"),
    shell("second", "PreToolUse", "two", "reused"),
    shell("ambiguous", "PostToolUseFailure", null, "reused"),
    shell("second-result", "PostToolUseFailure", "two", "reused"),
    shell("first-result", "PostToolUseFailure", null, "reused"),
  ];

  expect(sessionCommands(events).map((row) => [row.id, row.result?.id])).toEqual([
    ["first", "first-result"],
    ["second", "second-result"],
    ["ambiguous", "ambiguous"],
  ]);
  events[1] = shell("second", "PreToolUse", "one", "reused");
  expect(sessionCommands(events.slice(0, 3)).map((row) => [row.id, row.result?.id])).toEqual([
    ["first", undefined],
    ["second", undefined],
    ["ambiguous", "ambiguous"],
  ]);
});
