import { formatCommandDuration, type SessionCommand } from "./sessionCommands";

const bucketCount = 56;

type Bucket = { count: number; minMs: number; maxMs: number };

export function commandDurationDistribution(
  commands: ReadonlyArray<Pick<SessionCommand, "durationMs">>,
) {
  let minMs = Infinity;
  let minPositive = Infinity;
  let maxMs = -Infinity;

  for (const { durationMs } of commands) {
    if (durationMs === null) {
      continue;
    }

    minMs = Math.min(minMs, durationMs);
    maxMs = Math.max(maxMs, durationMs);

    if (durationMs > 0) {
      minPositive = Math.min(minPositive, durationMs);
    }
  }

  if (minMs >= maxMs) {
    return null;
  }

  const buckets = Array<Bucket | null>(bucketCount).fill(null);
  const firstPositive = minMs === 0 ? 1 : 0;
  const low = Math.log(minPositive);
  const span = Math.log(maxMs) - low;
  let maxCount = 0;

  for (const { durationMs } of commands) {
    if (durationMs === null) {
      continue;
    }

    let index = 0;

    if (durationMs > 0) {
      // Adjacent large finite values can round to the same logarithm.
      let fraction = 1;

      if (span > 0) {
        fraction = (Math.log(durationMs) - low) / span;
      } else if (maxMs !== minPositive) {
        fraction = (durationMs - minPositive) / (maxMs - minPositive);
      }

      index = Math.min(
        bucketCount - 1,
        firstPositive + Math.floor(fraction * (bucketCount - firstPositive)),
      );
    }

    const bucket = buckets[index] ?? { count: 0, minMs: durationMs, maxMs: durationMs };

    bucket.count++;
    bucket.minMs = Math.min(bucket.minMs, durationMs);
    bucket.maxMs = Math.max(bucket.maxMs, durationMs);
    buckets[index] = bucket;
    maxCount = Math.max(maxCount, bucket.count);
  }

  return { buckets, minMs, maxMs, maxCount };
}

function rangeEndpoint(ms: number) {
  return ms > 0 && ms < 1 ? `${ms} ms` : formatCommandDuration(ms);
}

export function formatDurationRange(minMs: number, maxMs: number) {
  const min = rangeEndpoint(minMs);

  if (minMs === maxMs) {
    return min;
  }

  const max = rangeEndpoint(maxMs);

  return min === max ? `${minMs}–${maxMs} ms` : `${min} – ${max}`;
}
