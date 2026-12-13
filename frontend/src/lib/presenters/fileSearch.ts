import type { AgentEvent } from "../api";
import { parseJsonObject } from "../payload";
import { readerTextPreview } from "../payloadPreview";
import { parsedOutputLooksFailed } from "./failure";
import { genericPresenter } from "./generic";
import type { DetailBlock, InlineSpan, Presentation } from "./types";

type SearchBlock = Extract<DetailBlock, { kind: "fileSearch" }>;
type SearchPreview = Pick<SearchBlock, "summary" | "preview" | "clipped">;

const MAX_PAYLOAD_CHARS = 131_072;
const PREVIEW_LIMITS = { chars: 2400, nonemptyLines: 24 };

function displayCount(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
}

function searchPreview(output: Record<string, unknown>, glob: boolean): SearchPreview | null {
  if (glob || output.mode === "files_with_matches") {
    const files = output.filenames;
    if (!Array.isArray(files) || !files.every((item) => typeof item === "string")) return null;
    const visible = files.slice(0, PREVIEW_LIMITS.nonemptyLines);
    const preview = readerTextPreview(visible.join("\n"), PREVIEW_LIMITS);
    return {
      summary: `Files returned (${files.length})`,
      preview: preview.text,
      clipped: preview.truncated || files.length > visible.length,
    };
  }
  if (output.mode !== "content" && output.mode !== "count") return null;
  if (typeof output.content !== "string") return null;
  const preview = readerTextPreview(output.content, PREVIEW_LIMITS);
  return {
    summary: output.mode === "content" ? "Matching lines" : "Counts by file",
    preview: preview.text,
    clipped: preview.truncated,
  };
}

export function fileSearchPresenter(event: AgentEvent): Presentation {
  const inputRaw = event.toolInputJson;
  const outputRaw = event.toolOutputJson;
  if (!inputRaw || !outputRaw || Math.max(inputRaw.length, outputRaw.length) > MAX_PAYLOAD_CHARS) {
    return genericPresenter(event);
  }
  const input = parseJsonObject(inputRaw);
  const output = parseJsonObject(outputRaw);
  if (
    typeof input?.pattern !== "string" ||
    !input.pattern ||
    !output ||
    parsedOutputLooksFailed(output)
  ) {
    return genericPresenter(event);
  }
  const glob = event.toolName?.toLowerCase().split("__").at(-1) === "glob";
  const preview = searchPreview(output, glob);
  if (!preview) return genericPresenter(event);

  const notes: string[] = [];
  if (output.truncated === true) notes.push("Tool truncated results");
  if (output.countIsComplete === false) notes.push("Total count is incomplete");
  if (output.countIsComplete === true && displayCount(output.totalMatches)) {
    notes.push(`Total matches ${output.totalMatches}`);
  }
  if (displayCount(output.appliedLimit)) notes.push(`Recorded limit ${output.appliedLimit}`);
  if (displayCount(output.appliedOffset)) notes.push(`Recorded offset ${output.appliedOffset}`);

  const label = (text: string) => readerTextPreview(text, { chars: 120, nonemptyLines: 1 }).text;
  const headline: InlineSpan[] = [{ kind: "code", text: label(input.pattern) }];
  if (typeof input.path === "string" && input.path) {
    headline.push({ kind: "text", text: " in " }, { kind: "code", text: label(input.path) });
  }
  return {
    kindPill: { label: glob ? "Glob" : "Grep", tone: "read" },
    headline,
    blocks: [{ kind: "fileSearch", ...preview, notes, input: inputRaw, output: outputRaw }],
    refs: [],
    sizes: { inputChars: inputRaw.length, outputChars: outputRaw.length },
  };
}
