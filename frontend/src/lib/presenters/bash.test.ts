import { describe, expect, it } from "vitest";
import type { AgentEvent } from "../api";
import { bashPresenter } from "./bash";
import { headlineText, presentationOf } from "./registry";

function bashEvent(overrides: Partial<AgentEvent>): AgentEvent {
  return {
    id: "evt-bash",
    sessionId: "ses",
    source: "claude",
    clientSessionId: "client",
    eventType: "PostToolUse",
    toolName: "Bash",
    observedAt: "2026-07-28T12:00:00Z",
    ...overrides,
  };
}

describe("bashPresenter", () => {
  it.each([
    ["functions.exec_command", "cmd", "workdir"],
    ["run_command", "CommandLine", "Cwd"],
    ["run_terminal_command", "command", "cwd"],
    ["shell_command", "command", "cwd"],
  ])("shows the command and source fields for %s in Turns", (toolName, commandKey, cwdKey) => {
    const result = presentationOf(
      bashEvent({
        toolName,
        toolInputJson: JSON.stringify({
          [commandKey]: "printf 'two  spaces'\n",
          [cwdKey]: "/fixture",
        }),
        toolOutputJson: '{"stdout":"two  spaces","exit_code":0}',
      }),
    );

    expect(result.kindPill).toEqual({ label: "Shell", tone: "run" });
    expect(headlineText(result)).toBe("printf 'two  spaces'");
    expect(result.blocks).toEqual([
      {
        kind: "bash",
        command: "printf 'two  spaces'\n",
        cwd: "/fixture",
        output: "two  spaces",
        exitCode: 0,
        wallTime: null,
      },
    ]);
  });

  it("keeps structured data a shell alias cannot display available in the original spelling", () => {
    const input = '{"CommandLine":"pwd","WaitMsBeforeAsync":250}';
    const output = '{"result":{"reference":9007199254740993},"error":"partial"}';
    const result = presentationOf(
      bashEvent({ toolName: "run_command", toolInputJson: input, toolOutputJson: output }),
    );

    expect(result.blocks[0]).toMatchObject({ kind: "bash", command: "pwd", exitCode: null });
    expect(result.blocks[1]).toEqual({
      kind: "fallback",
      toolName: "run_command",
      inputJson: input,
      outputJson: output,
    });
  });

  it("leaves lookalike, remote and missing-command payloads in their generic presentation", () => {
    for (const name of ["read_command", "mcp__example__run_command", "my.functions.exec_command"]) {
      expect(
        presentationOf(bashEvent({ toolName: name, toolInputJson: '{"cmd":"pwd"}' })).blocks[0]
          .kind,
      ).toBe("fallback");
    }

    expect(
      presentationOf(bashEvent({ toolName: "run_command", toolInputJson: '{"Cwd":"/fixture"}' }))
        .blocks[0].kind,
    ).toBe("fallback");
  });
  it("headlines the first non-comment line with a +N lines suffix", () => {
    const event = bashEvent({
      toolInputJson: JSON.stringify({
        command: "# setup\nnpm test\nnpm run build",
        cwd: "/tmp/proj",
      }),
    });
    const presentation = bashPresenter(event);

    expect(headlineText(presentation)).toBe("npm test +2 lines");
    expect(presentation.kindPill).toEqual({ label: "Bash", tone: "run" });
  });

  it("builds a bash block from the Codex structured result", () => {
    const event = bashEvent({
      toolInputJson: JSON.stringify({ command: "ls", cwd: "/tmp" }),
      toolOutputJson: JSON.stringify("Exit code: 0\nWall time: 0.1 seconds\nOutput:\nfile.txt"),
    });
    const [block] = bashPresenter(event).blocks;

    expect(block).toEqual({
      kind: "bash",
      command: "ls",
      cwd: "/tmp",
      output: "file.txt",
      exitCode: 0,
      wallTime: "0.1 seconds",
    });
  });

  it("turns non-zero exits into the error tone", () => {
    const event = bashEvent({
      toolInputJson: JSON.stringify({ command: "false" }),
      toolOutputJson: JSON.stringify({ exit_code: 1, output: "boom" }),
    });

    expect(bashPresenter(event).kindPill.tone).toBe("error");
  });

  it("falls back to generic when there is no command at all", () => {
    const event = bashEvent({ toolInputJson: JSON.stringify({ description: "no command key" }) });

    expect(bashPresenter(event).blocks[0].kind).toBe("fallback");
  });
});
