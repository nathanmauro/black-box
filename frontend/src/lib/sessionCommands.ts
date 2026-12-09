import type { AgentEvent } from "./api";
import { parseJsonObject } from "./payload";
import { normalizeToolName } from "./presenters/registry";
import { shellCommand, shellToolName } from "./shellInput";

export type SessionCommand = {
  id: string;
  source: AgentEvent;
  command: string | null;
  result: AgentEvent | null;
  durationMs: number | null;
  toolFailure: boolean;
};

type PendingCalls = Map<string, Map<string, SessionCommand | null>>;

export function sessionCommands(events: AgentEvent[]): SessionCommand[] {
  const rows: SessionCommand[] = [];
  const pending: PendingCalls = new Map();

  for (const event of events) {
    const tool = shellToolName(normalizeToolName(event.toolName));

    if (!tool) {
      continue;
    }

    const input = parseJsonObject(event.toolInputJson);
    const command = shellCommand(input);
    const kind = event.eventType.toLowerCase().replace(/[^a-z]/g, "");
    const pre = kind === "pretooluse";
    const toolFailure = kind === "posttoolusefailure";
    const completed = kind === "posttooluse" || toolFailure;
    const meta =
      typeof event.metadata === "string" ? parseJsonObject(event.metadata) : event.metadata;
    const durationMs = completed ? recordedDuration(meta) : null;
    const call =
      meta && typeof meta === "object" && "tool_use_id" in meta ? meta.tool_use_id : null;
    const key =
      typeof call === "string" && call ? JSON.stringify([event.sessionId, tool, call]) : null;
    const before = key && completed ? takePendingCall(pending, key, command) : null;

    if (before) {
      before.result = event;
      before.durationMs = durationMs;
      before.toolFailure = toolFailure;
      continue;
    }

    if (!command && !toolFailure) {
      continue;
    }

    const row = {
      id: event.id,
      source: event,
      command,
      result: pre ? null : event,
      durationMs,
      toolFailure,
    };

    rows.push(row);

    if (pre && key && command) {
      const calls = pending.get(key) ?? new Map<string, SessionCommand | null>();

      // Identical commands sharing an open call ID cannot be distinguished by a later receipt.
      calls.set(command, calls.has(command) ? null : row);
      pending.set(key, calls);
    }
  }

  return rows;
}

function takePendingCall(pending: PendingCalls, key: string, command: string | null) {
  const calls = pending.get(key);

  if (!calls) {
    return null;
  }

  const name = command ?? (calls.size === 1 ? calls.keys().next().value : null);

  if (!name) {
    return null;
  }

  const match = calls.get(name);

  if (!match) {
    return null;
  }

  calls.delete(name);

  if (!calls.size) {
    pending.delete(key);
  }

  return match;
}

// The recorder lifts this completion field before discarding the raw hook envelope.
function recordedDuration(metadata: unknown): number | null {
  if (!metadata || typeof metadata !== "object" || !("duration_ms" in metadata)) {
    return null;
  }

  const value = metadata.duration_ms;

  if (
    typeof value !== "number" &&
    (typeof value !== "string" || !/^\d+(?:\.\d+)?$/u.test(value.trim()))
  ) {
    return null;
  }

  const duration = Number(value);

  if (!Number.isFinite(duration) || duration < 0 || duration > Number.MAX_SAFE_INTEGER) {
    return null;
  }

  // A tiny decimal string may underflow during conversion. Only an explicit zero is a zero time.
  if (duration === 0 && typeof value === "string" && /[1-9]/u.test(value)) {
    return null;
  }

  return duration;
}

export function commandTiming(commands: SessionCommand[]) {
  let totalMs = 0;
  let timed = 0;

  for (const row of commands) {
    if (row.durationMs === null) {
      continue;
    }

    totalMs += row.durationMs;
    timed++;
  }

  return { timed, totalMs };
}

const durationNumber = new Intl.NumberFormat(undefined, { maximumFractionDigits: 2 });

export function formatCommandDuration(ms: number) {
  if (ms > 0 && ms < 1) {
    return "<1 ms";
  }

  if (ms < 1000) {
    return durationNumber.format(ms) + " ms";
  }

  if (ms < 60_000) {
    return durationNumber.format(ms / 1000) + " s";
  }

  if (ms < 3_600_000) {
    return durationNumber.format(ms / 60_000) + " min";
  }

  return durationNumber.format(ms / 3_600_000) + " h";
}

export function commandReceipt(event: AgentEvent | null) {
  const metadata =
    typeof event?.metadata === "string" ? parseJsonObject(event.metadata) : event?.metadata;

  if (!metadata || typeof metadata !== "object" || !("commandReceipt" in metadata)) {
    return null;
  }

  const fields = metadata.commandReceipt;

  if (!fields || typeof fields !== "object" || !("version" in fields) || fields.version !== 1) {
    return null;
  }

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
