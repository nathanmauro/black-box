import { describe, expect, it } from "vitest";
import type { AgentEvent } from "./api";
import { commandOutput, outputTail, sessionCommands } from "./sessionCommands";

function shell(id: string, fields: Partial<AgentEvent> = {}): AgentEvent {
  return {
    id,
    sessionId: "fixture",
    clientSessionId: "client",
    source: "manual",
    eventType: "PostToolUse",
    toolName: "Bash",
    toolInputJson: '{"command":"echo  test "}',
    observedAt: "2020-01-01T00:00:00Z",
    ...fields,
  };
}

describe("recorded session commands", () => {
  it("pairs an identified pre/post across interleaved calls and keeps unidentified repeats", () => {
    const first = shell("pre", { eventType: "pre_tool_use", metadata: { tool_use_id: "first" } });
    const unrelated = shell("other", { metadata: { tool_use_id: "other" } });
    const result = shell("post", {
      eventType: "postToolUse",
      toolInputJson: null,
      metadata: '{"tool_use_id":"first"}',
    });
    const repeated = shell("repeat");
    const rows = sessionCommands([first, unrelated, result, repeated]);

    expect(rows.map((row) => [row.id, row.command, row.result?.id])).toEqual([
      ["pre", "echo  test ", "post"],
      ["other", "echo  test ", "other"],
      ["repeat", "echo  test ", "repeat"],
    ]);
  });
  it("keeps mismatched commands and runtimes independent", () => {
    const fields = { metadata: { tool_use_id: "reused" } };
    const rows = sessionCommands([
      shell("pre", { ...fields, eventType: "PreToolUse" }),
      shell("another-session", { ...fields, sessionId: "other" }),
      shell("different", { ...fields, toolInputJson: '{"command":"pwd"}' }),
      shell("not-shell", { toolName: "Read" }),
      shell("codex", { toolName: "functions.exec_command", toolInputJson: '{"cmd":"pwd"}' }),
      shell("antigravity", { toolName: "run_command", toolInputJson: '{"CommandLine":"pwd"}' }),
    ]);

    expect(rows.map((row) => row.id)).toEqual([
      "pre",
      "another-session",
      "different",
      "codex",
      "antigravity",
    ]);
    expect(rows[0].result).toBeNull();
  });
  it("preserves whitespace and large numeric literals in quoted JSON-looking stdout", () => {
    const stdout = ' {"value":9007199254740993}\r\n';

    expect(commandOutput(shell("raw", { toolOutputJson: JSON.stringify(stdout) }))?.copy).toBe(
      stdout,
    );
    const envelope = "Exit code: 0\r\nWall time: 1 second\r\nOutput:\r\n" + stdout;

    expect(commandOutput(shell("wrapped", { toolOutputJson: JSON.stringify(envelope) }))).toEqual({
      output: stdout,
      stderr: null,
      exitCode: "0",
      copy: stdout,
    });
  });
  it("retains separate channels and copies the recorded envelope without guessing their order", () => {
    const raw = ' { "stdout": "first\\n", "stderr": "second\\n", "exit_code": 1 } ';

    expect(commandOutput(shell("channels", { toolOutputJson: raw }))).toEqual({
      output: "first\n",
      stderr: "second\n",
      exitCode: "1",
      copy: raw,
    });
    expect(commandOutput(null)).toBeNull();
    expect(commandOutput(shell("described", { text: "Ran a command" }))).toBeNull();
    expect(
      commandOutput(shell("empty", { toolOutputJson: '{"stdout":"","exit_code":0}' }))?.copy,
    ).toBe("");
  });
  it("limits the displayed tail to twelve final lines and bounds one enormous line", () => {
    const lines = Array.from({ length: 16 }, (_, i) => `line ${i + 1}`);

    expect(outputTail(lines.join("\r\n") + "\r\n")).toBe(lines.slice(-12).join("\n"));
    expect(outputTail("a".repeat(100_000) + "end")).toBe("…" + "a".repeat(4093) + "end");
  });
});
