import { describe, expect, it } from "vitest";
import { commandDurationDistribution, formatDurationRange } from "./commandDurationDistribution";

const samples = (...values: Array<number | null>) => values.map((durationMs) => ({ durationMs }));

describe("recorded command duration distribution", () => {
  it("omits the chart when there is no spread among the measured completions", () => {
    for (const values of [[], [null, null], [null, 5], [0, null, 0], [10, 10]]) {
      expect(commandDurationDistribution(samples(...values))).toBeNull();
    }
  });

  it("plots measured positives on a log axis and keeps reported zeros separate", () => {
    const chart = commandDurationDistribution(samples(null, 0, 0, 1, 10, 100, 1000, 10000))!;

    expect(chart.buckets).toHaveLength(56);
    expect(chart.buckets[0]).toEqual({ count: 2, minMs: 0, maxMs: 0 });
    const occupied = chart.buckets.flatMap((bin, index) => (bin ? [index] : []));

    expect(occupied).toEqual([0, 1, 14, 28, 42, 55]);
    expect(chart.maxCount).toBe(2);
    expect(chart.buckets.reduce((sum, bin) => sum + (bin?.count ?? 0), 0)).toBe(7);
  });

  it("accounts for submillisecond values, repeated durations and long outliers", () => {
    const chart = commandDurationDistribution(samples(0, 0.0001, 0.0001, 20, 20.01, 180000000))!;

    expect(chart.buckets.filter(Boolean)).toEqual([
      { count: 1, minMs: 0, maxMs: 0 },
      { count: 2, minMs: 0.0001, maxMs: 0.0001 },
      { count: 2, minMs: 20, maxMs: 20.01 },
      { count: 1, minMs: 180000000, maxMs: 180000000 },
    ]);
    expect(formatDurationRange(0.0001, 0.0001)).toBe("0.0001 ms");
    expect(formatDurationRange(20, 20.01)).toBe("20 ms – 20.01 ms");
    expect(formatDurationRange(60_000, 60_001)).toBe("60000–60001 ms");
    expect(formatDurationRange(180000000, 180000000)).toBe("50 h");
  });

  it("keeps neighboring large durations and a full representable range countable", () => {
    for (const values of [
      [Number.MAX_SAFE_INTEGER - 1, Number.MAX_SAFE_INTEGER],
      [Number.MIN_VALUE, 1, Number.MAX_SAFE_INTEGER],
      [0, 0.1],
    ]) {
      const buckets = commandDurationDistribution(samples(...values))!.buckets;

      expect(buckets.filter(Boolean)).toHaveLength(values.length);
      expect(buckets.reduce((sum, bin) => sum + (bin?.count ?? 0), 0)).toBe(values.length);
    }
  });
});
