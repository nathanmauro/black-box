import { fireEvent, render, screen, within } from "@solidjs/testing-library";
import { describe, expect, it, vi } from "vitest";
import { presentationOf } from "../../lib/presenters/registry";
import type { AgentEvent } from "../../lib/api";
import EventRow from "./EventRow";

const base: AgentEvent = {
  id: "reader",
  sessionId: "session",
  source: "manual",
  clientSessionId: "session",
  eventType: "PostToolUse",
  observedAt: "2026-01-01T00:00:00Z",
};

function open(label: string) {
  const details = screen.getByText(label, { selector: "summary" })
    .parentElement as HTMLDetailsElement;
  details.open = true;
  fireEvent(details, new Event("toggle"));
  return within(details);
}

describe("recorded reader blocks", () => {
  it("keeps a file search collapsed and copies the complete recorded result after opening", async () => {
    const filenames = Array.from({ length: 750 }, (_, index) => `src/file-${index}.ts`);
    const output = JSON.stringify({ filenames, truncated: true, countIsComplete: false });
    const copy = vi.fn().mockResolvedValue(undefined);
    vi.stubGlobal("navigator", { ...navigator, clipboard: { writeText: copy } });
    try {
      const { container } = render(() => (
        <EventRow
          event={{
            ...base,
            toolName: "Glob",
            toolInputJson: '{"pattern":"**/*.ts","path":"src"}',
            toolOutputJson: output,
          }}
        />
      ));
      expect(container.querySelector("pre")).toBeNull();
      const detail = open("Files returned (750)");
      expect(container.querySelector("pre")?.textContent).toContain("src/file-23.ts");
      expect(container.querySelector("pre")?.textContent).not.toContain("src/file-24.ts");
      expect(detail.getByText("Total count is incomplete")).toBeVisible();
      await fireEvent.click(detail.getByRole("button", { name: "Copy search result" }));
      expect(copy).toHaveBeenCalledWith(output);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("shows plan steps and honest states only after expanding, with the exact plan available", async () => {
    const input = JSON.stringify({
      explanation: "Review before shipping",
      plan: [
        { step: "Collect evidence", status: "completed" },
        { step: "Verify locally", status: "in_progress" },
        { step: "Wait for review", status: "parked" },
      ],
    });
    const copy = vi.fn().mockResolvedValue(undefined);
    vi.stubGlobal("navigator", { ...navigator, clipboard: { writeText: copy } });
    try {
      render(() => (
        <EventRow
          event={{
            ...base,
            toolName: "update_plan",
            toolInputJson: input,
            toolOutputJson: '{"error":"write failed"}',
          }}
        />
      ));
      expect(screen.queryByRole("list")).toBeNull();
      const plan = open("Plan (3 steps)");
      expect(plan.getAllByRole("listitem").map((item) => item.textContent)).toEqual([
        "Completed Collect evidence",
        "In progress Verify locally",
        "parked Wait for review",
      ]);
      expect(screen.getByText("write failed")).toBeInTheDocument();
      fireEvent.click(plan.getByRole("button", { name: "Copy plan input" }));
      expect(copy).toHaveBeenCalledWith(input);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("renders Markdown file headings, list items and fenced code without activating markup or remote media", () => {
    const text =
      "## Recorded heading\n\n- First item\n- ![image](https://example.invalid/image)\n\n```html\n<img src=x>\n```";
    const { container } = render(() => (
      <EventRow
        event={{
          ...base,
          toolName: "Read",
          toolInputJson: '{"file_path":"notes.md"}',
          toolOutputJson: JSON.stringify({ output: text }),
        }}
      />
    ));
    const detail = open(`Content (${text.length} chars)`);
    expect(detail.getByRole("heading", { name: "Recorded heading" })).toBeInTheDocument();
    expect(detail.getAllByRole("listitem")).toHaveLength(2);
    expect(container.querySelector("pre code")?.textContent).toBe("<img src=x>");
    expect(container.querySelector("img, iframe, script")).toBeNull();
  });
});

describe("plan payload compatibility", () => {
  it("leaves malformed, foreign, and oversized inputs on the existing payload inspector", () => {
    for (const [tool, input] of [
      ["update_plan", { plan: [{ step: "Observed step", status: 7 }] }],
      ["TodoWrite", { plan: [{ step: "Wrong sender shape", status: "pending" }] }],
      ["update_plan", { plan: [{ step: "x".repeat(131_073), status: "pending" }] }],
      ["unrelated", { todos: [{ content: "same shape", status: "pending" }] }],
    ] as const) {
      const raw = JSON.stringify(input);
      const result = presentationOf({ ...base, toolName: tool, toolInputJson: raw });
      expect(result.blocks).toEqual([
        { kind: "fallback", toolName: tool, inputJson: raw, outputJson: null },
      ]);
    }
  });
  it("preserves empty plans, vendor fields and captured statuses without inferring success", () => {
    const input = '{"plan":[],"explanation":"Reset plan","evidenceNumber":9007199254740993}';
    const result = presentationOf({
      ...base,
      toolName: "functions.update_plan",
      toolInputJson: input,
      toolOutputJson: '{"error":"not saved"}',
    });
    expect(result.kindPill.tone).toBe("error");
    expect(result.blocks[0]).toMatchObject({ kind: "plan", total: 0, steps: [], input });
    const todo = presentationOf({
      ...base,
      toolName: "TodoWrite",
      toolInputJson: '{"todos":[{"content":"Wait","activeForm":"Waiting","status":"paused"}]}',
    });
    expect(todo.blocks[0]).toMatchObject({
      kind: "plan",
      steps: [{ step: "Wait", status: "paused" }],
    });
  });
});
