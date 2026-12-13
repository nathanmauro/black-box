import { describe, expect, it } from "vitest";
import type { AgentEvent } from "./api";
import {
  commandOutput,
  commandTiming,
  formatCommandDuration,
  outputTail,
  sessionCommands,
} from "./sessionCommands";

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
  it("counts only reported completion durations, including zero and an identified pre/post pair", () => {
    const commands = sessionCommands([
      shell("pre", { eventType: "PreToolUse", metadata: { tool_use_id: "p", duration_ms: 300 } }),
      shell("post", { metadata: '{"tool_use_id":"p","duration_ms":0}', toolInputJson: null }),
      shell("float", { metadata: { duration_ms: "2450.5" } }),
      shell("pending", { eventType: "PreToolUse", metadata: { duration_ms: 90 } }),
      shell("plain", { text: "duration_ms: 1200" }),
      shell("invalid", { metadata: { duration_ms: "-4" } }),
      shell("boolean", { metadata: { duration_ms: false } }),
      shell("outlier", { metadata: { duration_ms: 180_000_000 } }),
    ]);

    expect(commands.map((row) => row.durationMs)).toEqual([
      0,
      2450.5,
      null,
      null,
      null,
      null,
      180_000_000,
    ]);
    expect(commandTiming(commands)).toEqual({ timed: 3, totalMs: 180_002_450.5 });
    expect(formatCommandDuration(0)).toBe("0 ms");
    expect(formatCommandDuration(0.25)).toBe("<1 ms");
    expect(formatCommandDuration(2450.5)).toBe("2.45 s");
    expect(formatCommandDuration(180_000_000)).toBe("50 h");
  });

  it("reads only command metadata when reporting timing coverage", () => {
    const event = shell("receipt", {
      metadata: { duration_ms: 5, commandReceipt: { truncated: true } },
    });

    Object.defineProperty(event, "toolOutputJson", {
      get() {
        throw new Error("Summary opened a command output");
      },
    });
    expect(commandTiming(sessionCommands([event]))).toEqual({ timed: 1, totalMs: 5 });
    const invalid = [
      "",
      null,
      "bad",
      "0x10",
      "0." + "0".repeat(350) + "1",
      Number.MAX_SAFE_INTEGER + 1,
    ];
    const rows = sessionCommands(
      invalid.map((duration_ms, i) => shell("bad-" + i, { metadata: { duration_ms } })),
    );

    expect(commandTiming(rows)).toEqual({ timed: 0, totalMs: 0 });
  });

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
      shell("terminal", { toolName: "run_terminal_command", toolInputJson: '{"command":"pwd"}' }),
    ]);

    expect(rows.map((row) => row.id)).toEqual([
      "pre",
      "another-session",
      "different",
      "codex",
      "antigravity",
      "terminal",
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
