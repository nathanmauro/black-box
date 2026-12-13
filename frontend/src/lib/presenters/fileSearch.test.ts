import { describe, expect, it } from "vitest";
import type { AgentEvent } from "../api";
import { presentationOf } from "./registry";

function receipt(
  toolName: string,
  result: unknown,
  input: unknown = { pattern: "needle", path: "/fixtures" },
) {
  const event: AgentEvent = {
    id: "search-event",
    sessionId: "search-session",
    source: "claude",
    clientSessionId: "client",
    observedAt: "2026-02-11T10:00:00Z",
    eventType: "PostToolUse",
    toolName,
    toolInputJson: JSON.stringify(input),
    toolOutputJson: JSON.stringify(result),
  };
  return presentationOf(event);
}

describe("recorded file search", () => {
  it("shows Grep content even when the content-mode file count is zero", () => {
    const line = "fixtures/example.ts:1:needle";
    const result = receipt("Grep", {
      mode: "content",
      content: line,
      filenames: [],
      numFiles: 0,
      numLines: 1,
      totalLines: 32,
      appliedLimit: 1,
      appliedOffset: 2,
    });
    expect(result.headline.map((span) => ("text" in span ? span.text : ""))).toContain("needle");
    expect(result.blocks[0]).toMatchObject({
      kind: "fileSearch",
      summary: "Matching lines",
      preview: line,
    });
    expect(result.blocks[0]).toHaveProperty("notes", ["Recorded limit 1", "Recorded offset 2"]);
  });

  it("preserves count-mode text without interpreting line counts as matches", () => {
    expect(
      receipt("grep", { mode: "count", content: "a.ts:2\nb.ts:7", numFiles: 2 }).blocks[0],
    ).toMatchObject({ kind: "fileSearch", summary: "Counts by file", preview: "a.ts:2\nb.ts:7" });
  });

  it("distinguishes returned filenames, explicit zero and an incomplete total", () => {
    expect(
      receipt("Glob", { filenames: [], numFiles: 0, totalMatches: 0, countIsComplete: true })
        .blocks[0],
    ).toMatchObject({
      kind: "fileSearch",
      summary: "Files returned (0)",
      notes: ["Total matches 0"],
    });
    expect(
      receipt("Grep", { mode: "files_with_matches", filenames: ["a.ts"] }).blocks[0],
    ).toMatchObject({ kind: "fileSearch", summary: "Files returned (1)", preview: "a.ts" });
    const files = Array.from({ length: 200 }, (_, i) => "source-" + i);
    const output = { filenames: files, countIsComplete: false, totalMatches: 300, truncated: true };
    const block = receipt("Glob", output).blocks[0];
    expect(block).toMatchObject({
      kind: "fileSearch",
      summary: "Files returned (200)",
      clipped: true,
      notes: ["Tool truncated results", "Total count is incomplete"],
      output: JSON.stringify(output),
    });
    if (block.kind === "fileSearch") expect(block.preview).not.toContain("source-24");
  });

  it("retains the generic payload for errors, incompatible, or oversized captures", () => {
    for (const output of [
      null,
      { filenames: "missing" },
      { filenames: [], error: "unavailable" },
      { filenames: [5] },
      { filenames: ["x".repeat(150000)] },
    ]) {
      expect(receipt("Glob", output).blocks[0].kind).toBe("fallback");
    }
    expect(receipt("Grep", { mode: "count", content: "test:1" }, {}).blocks[0].kind).toBe(
      "fallback",
    );
    expect(receipt("read_file", { filenames: [] }).blocks[0].kind).toBe("fallback");
  });
});
