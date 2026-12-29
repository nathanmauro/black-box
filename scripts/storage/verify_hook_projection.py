#!/usr/bin/env python3
"""Verify a closed, bounded scratch projection of historical hook metadata."""

from __future__ import annotations

import argparse
import hashlib
import json
import sqlite3
import sys
import tempfile
from collections import Counter
from contextlib import ExitStack, closing
from dataclasses import dataclass
from itertools import zip_longest
from pathlib import Path

from audit_hook_payloads import (
    INPUT_KEYS,
    LIFT_KEYS,
    MAX_ROW_BYTES,
    MISSING,
    OUTPUT_KEYS,
    Number,
    parse,
    signature,
)
from verify_ledger_copy import open_snapshot, require_sqlite_limits

SCHEMA = """
CREATE TABLE hook_origin(id INTEGER PRIMARY KEY CHECK(id=1), generation TEXT NOT NULL);
CREATE TABLE hook_records(position INTEGER PRIMARY KEY, event_id TEXT UNIQUE NOT NULL,
    mode TEXT NOT NULL, metadata_kind TEXT NOT NULL, original BLOB, envelope BLOB,
    residual BLOB, lifts BLOB, reused BLOB);
CREATE TABLE hook_payloads(event_id TEXT PRIMARY KEY, input_kind TEXT NOT NULL, input_bytes BLOB,
    output_kind TEXT NOT NULL, output_bytes BLOB);
"""
SOURCE = """
SELECT p.position, p.event_id, e.id IS NOT NULL, typeof(e.metadata_json), CAST(e.metadata_json AS BLOB),
       typeof(e.tool_input_json), CAST(e.tool_input_json AS BLOB),
       typeof(e.tool_output_json), CAST(e.tool_output_json AS BLOB)
FROM (SELECT position,event_id FROM event_stream_positions WHERE position>? ORDER BY position LIMIT ?) p
LEFT JOIN agent_events e ON e.id=p.event_id ORDER BY p.position
"""
DESTINATION = """
SELECT r.position,r.event_id,r.mode,r.metadata_kind,r.original,r.envelope,r.residual,r.lifts,r.reused,
       p.input_kind,p.input_bytes,p.output_kind,p.output_bytes
FROM hook_records r LEFT JOIN hook_payloads p ON p.event_id=r.event_id
WHERE r.position>? AND r.position<=? ORDER BY r.position LIMIT ?
"""
MAX_SAMPLE = 2048
MAX_SCRATCH_BYTES = 256 * 1024 * 1024


def canonical(value):
    # Preserve original numeric spellings, including precision, negative zero and exponents.
    if isinstance(value, Number):
        return value.token
    if isinstance(value, dict):
        return (
            "{" + ",".join(json.dumps(k) + ":" + canonical(value[k]) for k in sorted(value)) + "}"
        )
    if isinstance(value, list):
        return "[" + ",".join(canonical(item) for item in value) + "]"
    return json.dumps(value, ensure_ascii=True, allow_nan=False)


def encoded(value):
    return canonical(value).encode("ascii")


@dataclass
class Original:
    mode: str
    envelope: dict | None = None
    hook: dict | None = None
    inputs: object = MISSING
    outputs: object = MISSING


def classify(row):
    _, _, visible, kind, metadata, in_kind, inputs, out_kind, outputs = row
    if not visible:
        return Original("tombstone")
    if any(k not in ("text", "null", "blob") for k in (kind, in_kind, out_kind)):
        raise ValueError("unsupported storage class")
    if kind == "null":
        return Original("unchanged")
    if kind != "text" or sum(len(b or b"") for b in (metadata, inputs, outputs)) > MAX_ROW_BYTES:
        return Original("quarantine")
    try:
        obj = parse(metadata)
        if not isinstance(obj, dict) or "rawHook" not in obj:
            return Original("unchanged")
        hook = obj.pop("rawHook")
        if not isinstance(hook, dict):
            return Original("quarantine")
        original = Original("projected", obj, hook, parse(inputs), parse(outputs))
        # Deeply nested JSON which cannot be canonicalized also needs exact original bytes.
        encoded({**obj, "rawHook": hook})
        return original
    except (ValueError, RecursionError):
        return Original("quarantine")


def parts(original):
    residual = dict(original.hook)
    reused = {}
    for aliases, value, label in (
        (INPUT_KEYS, original.inputs, "input"),
        (OUTPUT_KEYS, original.outputs, "output"),
    ):
        for key in aliases:
            if key in residual and residual[key] == value:
                reused[key] = label
                del residual[key]
    lifts = {key: residual.pop(key) for key in LIFT_KEYS if key in residual}
    return tuple(encoded(value) for value in (original.envelope, residual, lifts, reused))


def check_window(after, limit):
    if after < 0 or not 1 <= limit <= MAX_SAMPLE:
        raise ValueError("invalid window")


def source_generation(db):
    state = db.execute("SELECT generation FROM event_stream_state WHERE id=1 LIMIT 2").fetchall()
    if len(state) != 1 or not isinstance(state[0][0], str) or not state[0][0]:
        raise ValueError("missing source generation")
    return state[0][0]


def write_sample(source, destination, after, limit):
    # Local rehearsal only. A supplied candidate is always opened by the read-only verifier.
    check_window(after, limit)
    before = signature(source)
    destination.touch(mode=0o600, exist_ok=False)
    with ExitStack() as stack:
        old = open_snapshot(source, stack)
        new = stack.enter_context(closing(sqlite3.connect(destination)))
        page_size = new.execute("PRAGMA page_size").fetchone()[0]
        new.execute(f"PRAGMA max_page_count={MAX_SCRATCH_BYTES // page_size}")
        new.executescript(SCHEMA)
        new.execute("INSERT INTO hook_origin VALUES(1,?)", (source_generation(old),))
        for row in old.execute(SOURCE, (after, limit)):
            original = classify(row)
            position, event_id, _, kind, metadata, *payload = row
            values = (None, None, None, None)
            retained = metadata
            if original.mode == "projected":
                values = parts(original)
                retained = None
            new.execute(
                "INSERT INTO hook_records VALUES(?,?,?,?,?,?,?,?,?)",
                (position, event_id, original.mode, kind, retained, *values),
            )
            new.execute("INSERT INTO hook_payloads VALUES(?,?,?,?,?)", (event_id, *payload))
        new.commit()
    if signature(source) != before:
        raise ValueError("source changed")


def reassemble(columns, inputs, outputs):
    envelope, residual, lifts, reused = (parse(blob) for blob in columns)
    if (
        not all(isinstance(v, dict) for v in (envelope, residual, lifts, reused))
        or "rawHook" in envelope
    ):
        raise ValueError("invalid projection objects")
    if set(lifts) - set(LIFT_KEYS) or set(residual) & set(LIFT_KEYS):
        raise ValueError("invalid lift placement")
    hook = dict(residual)
    for key, value in lifts.items():
        hook[key] = value
    for key, label in reused.items():
        if key in hook:
            raise ValueError("multiple values for hook key")
        if key in INPUT_KEYS and label == "input":
            value = parse(inputs)
        elif key in OUTPUT_KEYS and label == "output":
            value = parse(outputs)
        else:
            raise ValueError("invalid column reference")
        if value is MISSING:
            raise ValueError("column reference is absent")
        hook[key] = value
    return {**envelope, "rawHook": hook}


def agrees(source, original, candidate):
    position, event_id, _, kind, metadata, *payload = source
    if candidate is None or candidate[:4] != (position, event_id, original.mode, kind):
        return False
    retained, *components = candidate[4:9]
    if tuple(payload) != candidate[9:]:
        return False
    if original.mode != "projected":
        return retained == metadata and all(part is None for part in components)
    if retained is not None or not all(isinstance(part, bytes) for part in components):
        return False
    try:
        rebuilt = reassemble(components, candidate[10], candidate[12])
        # Read the original metadata independently of the producer's split or reference choices.
        return (
            hashlib.sha256(encoded(parse(metadata))).digest()
            == hashlib.sha256(encoded(rebuilt)).digest()
        )
    except (ValueError, RecursionError):
        return False


def verify(source, candidate, after, limit):
    check_window(after, limit)
    paths = [p.resolve(strict=True) for p in (source, candidate)]
    before = [signature(p) for p in paths]
    if before[0][:2] == before[1][:2]:
        raise ValueError("supply distinct databases")
    counts = Counter()
    with ExitStack() as stack:
        old, new = (open_snapshot(p, stack) for p in paths)
        same_generation = new.execute(
            "SELECT id,generation FROM hook_origin LIMIT 2"
        ).fetchall() == [(1, source_generation(old))]
        window_end = old.execute(
            "SELECT max(position) FROM (SELECT position FROM event_stream_positions "
            "WHERE position>? ORDER BY position LIMIT ?)",
            (after, limit),
        ).fetchone()[0]
        if window_end is None:
            raise ValueError("empty sample")
        sources = old.execute(SOURCE, (after, limit))
        candidates = new.execute(DESTINATION, (after, window_end, limit + 1))
        for row, copied in zip_longest(sources, candidates):
            counts["compared"] += 1
            if row is None:
                counts["mismatches"] += 1
                continue
            original = classify(row)
            counts[original.mode] += 1
            if not agrees(row, original, copied):
                counts["mismatches"] += 1
    if [signature(p) for p in paths] != before:
        raise ValueError("snapshot changed")
    return {
        "passed": same_generation and counts["mismatches"] == 0,
        "generation_matches": same_generation,
        "counts": dict(sorted(counts.items())),
    }


def rehearse(source, after, limit):
    source = source.resolve(strict=True)
    before = signature(source)
    with tempfile.TemporaryDirectory(prefix="blackbox-hook-proof-") as tmp:
        candidate = Path(tmp) / "candidate.db"
        write_sample(source, candidate, after, limit)
        result = verify(source, candidate, after, limit)
    if before != signature(source):
        raise ValueError("source changed")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--candidate", type=Path)
    target.add_argument("--rehearse", action="store_true")
    parser.add_argument("--after-position", type=int, default=0)
    parser.add_argument("--limit", type=int, required=True)
    args = parser.parse_args()
    require_sqlite_limits(parser)
    try:
        if args.rehearse:
            result = rehearse(args.source, args.after_position, args.limit)
        else:
            result = verify(args.source, args.candidate, args.after_position, args.limit)
    except (OSError, ValueError, sqlite3.Error, OverflowError, RecursionError):
        print(
            "Incomplete hook comparison. Check the closed snapshots, scratch schema and sample window.",
            file=sys.stderr,
        )
        return 2
    print(json.dumps(result, sort_keys=True))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
