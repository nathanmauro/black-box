import type { AgentEvent } from "../api";
import { parseJsonObject, parseToolResult } from "../payload";
import {
  hasExtraShellInput,
  shellCommand,
  shellToolName,
  shellWorkingDirectory,
} from "../shellInput";
import { outputLooksFailed } from "./failure";
import { genericPresenter } from "./generic";
import type { DetailBlock, Presentation } from "./types";

export function bashPresenter(event: AgentEvent): Presentation {
  const input = parseJsonObject(event.toolInputJson) ?? {};
  const command = shellCommand(input);

  if (!command) {
    return genericPresenter(event);
  }

  const cwd = shellWorkingDirectory(input);
  const value = parseToolResult(event.toolOutputJson);
  const result = normalizeResult(value);
  const nativeName = shellToolName(event.toolName);
  const alias = nativeName && !/^(bash|shell)$/i.test(event.toolName?.trim() ?? "");

  const lines = command
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean);
  const first = lines.find((line) => !line.startsWith("#")) ?? lines[0] ?? command.trim();
  const suffix = lines.length > 1 ? ` +${lines.length - 1} lines` : "";
  const failed =
    (result.exitCode !== null && result.exitCode !== 0) || outputLooksFailed(event.toolOutputJson);

  const blocks: DetailBlock[] = [
    {
      kind: "bash",
      command,
      cwd,
      output: result.output,
      exitCode: result.exitCode,
      wallTime: result.wallTime,
    },
  ];

  if (alias) {
    // Aliases previously exposed the entire generic payload. Keep independent diagnostics and
    // input options readable, including original numeric spellings in opaque responses.
    const inputJson = hasExtraShellInput(input, command, cwd)
      ? (event.toolInputJson ?? null)
      : null;
    const outputJson = hasExtraShellOutput(value, result) ? (event.toolOutputJson ?? null) : null;

    if (inputJson || outputJson) {
      blocks.push({ kind: "fallback", toolName: event.toolName ?? null, inputJson, outputJson });
    }
  }

  return {
    kindPill: {
      label: alias && nativeName !== "bash" ? "Shell" : "Bash",
      tone: failed ? "error" : "run",
    },
    headline: [{ kind: "code", text: `${first.slice(0, 180)}${suffix}` }],
    blocks,
    sizes: {
      inputChars: event.toolInputJson?.length ?? 0,
      outputChars: event.toolOutputJson?.length ?? 0,
    },
    refs: [],
  };
}

function hasExtraShellOutput(value: unknown, result: ReturnType<typeof normalizeResult>) {
  if (value == null || typeof value === "string") {
    return false;
  }

  if (typeof value !== "object" || Array.isArray(value)) {
    return true;
  }

  return Object.entries(value).some(([key, field]) => {
    if (["output", "stdout", "result", "content"].includes(key)) {
      return field !== result.output;
    }

    if (["exit_code", "exitCode", "code"].includes(key)) {
      return (
        result.exitCode === null ||
        !Number.isSafeInteger(result.exitCode) ||
        String(field) !== String(result.exitCode)
      );
    }

    if (["wall_time", "wall_time_seconds", "wallTime"].includes(key)) {
      return String(field) !== result.wallTime;
    }

    return true;
  });
}

function normalizeResult(value: unknown): {
  output: string | null;
  exitCode: number | null;
  wallTime: string | null;
} {
  if (typeof value === "string") {
    return { output: value, exitCode: null, wallTime: null };
  }

  if (value && typeof value === "object" && !Array.isArray(value)) {
    const record = value as Record<string, unknown>;
    const output =
      ["output", "stdout", "result", "content"]
        .map((key) => record[key])
        .find((candidate): candidate is string => typeof candidate === "string") ?? null;
    const exitRaw = record.exit_code ?? record.exitCode ?? record.code;
    const exitCode =
      typeof exitRaw === "number"
        ? exitRaw
        : typeof exitRaw === "string" && exitRaw.trim() !== "" && Number.isFinite(Number(exitRaw))
          ? Number(exitRaw)
          : null;
    const wallRaw = record.wall_time ?? record.wall_time_seconds ?? record.wallTime;
    const wallTime =
      typeof wallRaw === "string" ? wallRaw : typeof wallRaw === "number" ? String(wallRaw) : null;

    return { output, exitCode, wallTime };
  }

  return { output: null, exitCode: null, wallTime: null };
}
