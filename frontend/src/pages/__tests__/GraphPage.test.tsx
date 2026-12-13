import { describe, expect, it } from "vitest";
import type { RecalledItem } from "../../lib/api";
import { buildConstellation, placeBranches } from "../GraphPage";

const items: RecalledItem[] = [
  {
    eventId: "decision-1",
    sessionId: "internal-session-a",
    kind: "decision",
    source: "codex",
    clientSessionId: "session-a",
    repo: "/Users/sample/Developer/proj/sba-agentic",
    observedAt: "2026-06-17T12:00:00.000Z",
    headline: "Use SolidJS + Vite for the UI rewrite",
    rationale: "Matches agent-observatory while keeping the jar self-contained.",
    confidence: 0.9,
  },
  {
    eventId: "handoff-1",
    sessionId: "internal-session-b",
    kind: "handoff",
    source: "claude",
    clientSessionId: "session-b",
    repo: "/Users/sample/Developer/proj/sba-agentic",
    observedAt: "2026-06-17T13:00:00.000Z",
    headline: "Continue the read-only UI pass",
    nextAction: "Add the final graph surface.",
  },
  {
    eventId: "decision-2",
    sessionId: "internal-session-c",
    kind: "decision",
    source: "codex",
    clientSessionId: "session-c",
    repo: "/Users/sample/Developer/proj/example-history",
    observedAt: "2026-06-17T14:00:00.000Z",
    headline: '{"decision":"Never show this raw JSON"}',
    rationale: "Readable fallback should come from kind and source when a headline is JSON.",
  },
];

describe("buildConstellation", () => {
  it("keeps the newest records first under their owning project", () => {
    const branches = buildConstellation(items);

    expect(branches).toHaveLength(2);
    expect(branches[0].project.label).toBe("sba-agentic");
    expect(branches[0].records.map((record) => record.item.eventId)).toEqual([
      "handoff-1",
      "decision-1",
    ]);
    expect(branches[0].records[1].label).toBe(items[0].headline);
    expect(branches[1].project.label).toBe("example-history");
    expect(branches[1].records[0].item).toBe(items[2]);
  });

  it("uses human labels instead of raw JSON labels", () => {
    const [branch] = buildConstellation([items[2]]);

    expect(branch.records[0].label).toBe("Decision from codex");
    expect(branch.records[0].tooltip).not.toContain("Never show this raw JSON");
  });

  it("keeps distinct paths with the same name and unscoped sources separate", () => {
    const branches = buildConstellation([
      { ...items[0], repo: "/one/app" },
      { ...items[1], repo: "/two/app" },
      { ...items[2], repo: undefined },
    ]);

    expect(branches).toHaveLength(3);
    expect(branches.map(({ project }) => project.tooltip)).toEqual(
      expect.arrayContaining(["/one/app", "/two/app", "Codex source"]),
    );
  });

  it("places a dense project alone and leaves room for singleton labels opposite it", () => {
    const dense = Array.from({ length: 7 }, (_, index) => ({
      ...items[0],
      eventId: String(index),
    }));
    const branches = buildConstellation([
      ...dense,
      { ...items[1], repo: "/one" },
      { ...items[2], repo: "/two" },
    ]);
    const [left, right] = placeBranches(branches);

    expect(left.branches.map(({ records }) => records.length)).toEqual([7]);
    expect(right.branches.map(({ records }) => records.length)).toEqual([1, 1]);
    expect(right.branches[0].top).toBe(0);
    expect(right.branches[1].top).toBe(right.height / 2);
    expect(right.branches[1].top).toBeGreaterThan(left.height / 7);
    expect(placeBranches([])).toEqual([]);
    expect(placeBranches([branches[0]])).toHaveLength(1);
  });
});
