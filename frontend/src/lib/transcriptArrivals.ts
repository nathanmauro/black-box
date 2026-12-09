import type { AgentEvent, SessionTranscriptResponse } from "./api";
import { compareCanonicalInstants } from "./instant";

export type EventPosition = Pick<AgentEvent, "id" | "observedAt">;

// The transcript's exclusive before cursor has the same timestamp and id tie-break as its rows.
function compare(left: EventPosition, right: EventPosition): number {
  return (
    compareCanonicalInstants(left.observedAt, right.observedAt) ||
    (left.id < right.id ? -1 : left.id > right.id ? 1 : 0)
  );
}

export function insideLoadedHistory(
  arrival: EventPosition,
  events: AgentEvent[],
  nextBefore: string | null | undefined,
  headSize: number,
): boolean {
  const headEnd = events[headSize - 1];
  if (!headEnd || compare(arrival, headEnd) > 0) return false;
  if (!nextBefore) return true;
  const split = nextBefore.indexOf("|");
  if (split < 1) return false;
  return (
    compare(arrival, { observedAt: nextBefore.slice(0, split), id: nextBefore.slice(split + 1) }) >=
    0
  );
}

// Seek into the existing loaded history. Nearby arrivals share a request; large gaps between
// arrivals do not require walking all the intervening pages. The server applies its normal
// transcript projection, search, and human classification before we admit a newly announced ID.
export async function readTranscriptArrivals(
  arrivals: EventPosition[],
  loaded: AgentEvent[],
  head: AgentEvent[],
  read: (before: string | undefined, limit: number) => Promise<SessionTranscriptResponse>,
): Promise<AgentEvent[]> {
  if (!arrivals.length) return [];
  const seen = new Set([...head, ...loaded].map((row) => row.id));
  const missing = arrivals.filter((row) => !seen.has(row.id));
  if (!missing.length) return [];
  const requested = new Set(missing.map((row) => row.id));
  const windows = new Map<
    number,
    { first: number; last: number; oldest: EventPosition; count: number }
  >();
  for (const arrival of missing) {
    let lower = 0;
    let upper = loaded.length;
    while (lower < upper) {
      const middle = Math.floor((lower + upper) / 2);
      if (compare(loaded[middle], arrival) > 0) lower = middle + 1;
      else upper = middle;
    }
    // One request covers nearby gaps. A lone late frame typically needs just one row.
    const group = Math.floor(lower / 100);
    const window = windows.get(group);
    if (window) {
      window.first = Math.min(window.first, lower);
      window.last = Math.max(window.last, lower);
      window.count++;
      if (compare(arrival, window.oldest) < 0) window.oldest = arrival;
    } else windows.set(group, { first: lower, last: lower, count: 1, oldest: arrival });
  }

  const result: AgentEvent[] = [];
  for (const { first, last: end, count, oldest } of windows.values()) {
    const anchor = loaded[first - 1];
    const start = anchor ? anchor.observedAt + "|" + anchor.id : undefined;
    const limit = Math.min(250, end - first + count);
    let before = start;
    do {
      const page = await read(before, limit);
      for (const row of page.events) {
        if (requested.delete(row.id)) result.push(row);
      }
      const last = page.events.at(-1);
      if (!requested.size || !last || compare(last, oldest) <= 0 || before === page.nextBefore)
        break;
      before = page.nextBefore ?? undefined;
    } while (before);
  }
  return result;
}
