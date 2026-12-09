import type { AgentEvent } from "./api";
import { parseJsonObject } from "./payload";
import { normalizeToolName } from "./presenters/registry";

export type SessionCommand = {
  id: string;
  source: AgentEvent;
  command: string;
  result: AgentEvent | null;
};
const shellTools = new Set(["bash", "shell", "exec_command", "run_command", "shell_command"]);

export function sessionCommands(events: AgentEvent[]): SessionCommand[] {
  const rows: SessionCommand[] = [];
  const pending = new Map<string, SessionCommand>();

  for (const event of events) {
    const tool = normalizeToolName(event.toolName).replace(/^functions\./, "");

    if (!shellTools.has(tool)) {
      continue;
    }

    const input = parseJsonObject(event.toolInputJson);
    const command = [input?.command, input?.cmd, input?.script, input?.CommandLine].find(
      (value): value is string => typeof value === "string" && Boolean(value.trim()),
    );
    const kind = event.eventType.toLowerCase().replace(/[^a-z]/g, "");
    const pre = kind === "pretooluse";
    const meta =
      typeof event.metadata === "string" ? parseJsonObject(event.metadata) : event.metadata;
    const call =
      meta && typeof meta === "object" && "tool_use_id" in meta ? meta.tool_use_id : null;
    const key =
      typeof call === "string" && call ? JSON.stringify([event.sessionId, tool, call]) : null;
    const before = key && pending.get(key);

    if (before && kind === "posttooluse" && (!command || before.command === command)) {
      before.result = event;
      pending.delete(key);
      continue;
    }

    if (!command) {
      continue;
    }

    const row = { id: event.id, source: event, command, result: pre ? null : event };

    rows.push(row);

    if (pre && key) {
      pending.set(key, row);
    }
  }

  return rows;
}

export function commandReceipt(event: AgentEvent | null) {
  const metadata =
    typeof event?.metadata === "string" ? parseJsonObject(event.metadata) : event?.metadata;
  if (!metadata || typeof metadata !== "object" || !("commandReceipt" in metadata)) return null;
  const fields = metadata.commandReceipt;
  if (!fields || typeof fields !== "object" || !("version" in fields) || fields.version !== 1)
    return null;
  const raw = fields as Record<string, unknown>;
  return {
    truncated: raw.truncated === true,
    fullAtCapture: raw.fullAtCapture === true,
    captureLimited:
      raw.captureLimited === true ||
      ("captureLimited" in metadata && metadata.captureLimited === true),
    outputBytes:
      typeof raw.outputBytes === "number" &&
      Number.isSafeInteger(raw.outputBytes) &&
      raw.outputBytes >= 0
        ? raw.outputBytes
        : null,
    sha256:
      typeof raw.sha256 === "string" && /^[0-9a-f]{64}$/i.test(raw.sha256) ? raw.sha256 : null,
  };
}

export function commandOutput(event: AgentEvent | null) {
  const raw = event?.toolOutputJson;

  if (raw == null) {
    if (typeof event?.text === "string" && commandReceipt(event)) {
      return { output: event.text, stderr: null, exitCode: null, copy: event.text };
    }
    return null;
  }

  let value: unknown = raw;

  try {
    value = JSON.parse(raw);
  } catch {
    /* Some clients record plain stdout. */
  }

  if (typeof value === "string") {
    const envelope =
      /^Exit code:\s*(-?\d+)[^\S\r\n]*\r?\nWall time:[^\r\n]*\r?\nOutput:[^\S\r\n]*\r?\n/u.exec(
        value,
      );
    const output = envelope ? value.slice(envelope[0].length) : value;

    return { output, stderr: null, exitCode: envelope?.[1] ?? null, copy: output };
  }

  if (value && typeof value === "object" && !Array.isArray(value)) {
    const fields = value as Record<string, unknown>;
    const output = [fields.output, fields.stdout, fields.result, fields.content].find(
      (field): field is string => typeof field === "string",
    );
    const stderr = typeof fields.stderr === "string" && fields.stderr.length ? fields.stderr : null;
    const exit = fields.exit_code ?? fields.exitCode;
    const exitCode =
      typeof exit === "number" && Number.isSafeInteger(exit)
        ? String(exit)
        : typeof exit === "string" && /^-?\d+$/.test(exit)
          ? exit
          : null;

    if (output !== undefined || stderr !== null) {
      return {
        output: output ?? "",
        stderr,
        exitCode,
        copy: stderr && output ? raw : (stderr ?? output ?? ""),
      };
    }
  }

  // An unrecognized structured response stays byte-for-byte available, including large integers.
  return { output: raw, stderr: null, exitCode: null, copy: raw };
}

export function outputTail(text: string): string {
  // A single long line also needs a display bound. Copy always uses the complete recorded text.
  const suffix = text.slice(-4096);
  const lines = suffix.replace(/\r?\n$/, "").split(/\r?\n/);
  const tail = lines.slice(-12).join("\n");

  return lines.length <= 12 && suffix.length < text.length ? "…" + tail : tail;
}
