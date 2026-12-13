import { describe, expect, it, vi } from "vitest";
import type { AgentEvent, SessionTranscriptResponse } from "./api";
import { insideLoadedHistory, readTranscriptArrivals } from "./transcriptArrivals";

function row(n: number, nanos = 0, id = String(n)): AgentEvent {
  return {
    id,
    sessionId: "session",
    clientSessionId: "client",
    source: "manual",
    eventType: "PostToolUse",
    observedAt: new Date(Date.UTC(2026, 0, 1) + n * 1000)
      .toISOString()
      .replace(".000Z", "." + String(nanos).padStart(9, "0") + "Z"),
  };
}
function page(...events: AgentEvent[]): SessionTranscriptResponse {
  return {
    sessionId: "session",
    available: true,
    complete: true,
    limit: 250,
    count: events.length,
    events,
  };
}
describe("backdated transcript arrivals", () => {
  it("uses the loaded cursor and exact instant/id ties to exclude unseen history", () => {
    const all = Array.from({ length: 5 }, (_, i) => row(5 - i));
    const edge = all[4];
    const cursor = edge.observedAt + "|" + edge.id;
    expect(insideLoadedHistory(row(0), all, cursor, 2)).toBe(false);
    expect(insideLoadedHistory(row(1, 0, "0"), all, cursor, 2)).toBe(false);
    expect(insideLoadedHistory(row(1, 0, "2"), all, cursor, 2)).toBe(true);
    expect(insideLoadedHistory(row(1, 1, "0"), all, cursor, 2)).toBe(true);
    expect(insideLoadedHistory(row(0), all, null, 2)).toBe(true);
    expect(insideLoadedHistory(row(5, 1), all, cursor, 2)).toBe(false);
  });
  it("coalesces nearby IDs and accepts only matching rows from the filtered transcript", async () => {
    const loaded = Array.from({ length: 1000 }, (_, i) => row(2000 - i));
    const older = row(1201, 2, "new1"),
      other = row(1207, 1, "new2"),
      excluded = row(1205, 1, "excluded");
    const read = vi.fn().mockResolvedValue(page(other, row(1206), older, row(1200)));
    const result = await readTranscriptArrivals(
      [older, other, excluded, loaded[250]],
      loaded,
      loaded.slice(0, 50),
      read,
    );
    expect(read).toHaveBeenCalledTimes(1);
    expect(result.map((r) => r.id)).toEqual(["new2", "new1"]);
    const head = row(2001);
    expect(await readTranscriptArrivals([head], loaded, [head], read)).toEqual([]);
    expect(read).toHaveBeenCalledTimes(1);
  });
});
