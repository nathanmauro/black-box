#!/usr/bin/env python3
"""Inventory historical hook payloads on a closed SQLite snapshot. Output is aggregate only."""

import argparse
import json
import sqlite3
import sys
from collections import Counter
from contextlib import closing
from dataclasses import dataclass
from pathlib import Path

MAX_ROW_BYTES = 16 * 1024 * 1024
FIELDS = ("metadata_json", "tool_input_json", "tool_output_json", "text")
INPUT_KEYS = ("tool_input", "toolInput")
OUTPUT_KEYS = ("tool_response", "toolResponse", "tool_output", "toolOutput")
LIFT_KEYS = ("result", "error", "duration_ms", "prompt_id")
MISSING = object()


@dataclass(frozen=True)
class Number:
    __slots__ = ("token",)

    # Treat numeric spellings conservatively, including precision beyond IEEE doubles.
    token: str


def object_pairs(pairs):
    obj = {}
    for key, value in pairs:
        if key in obj:
            raise ValueError("ambiguous JSON object")
        obj[key] = value
    return obj


def reject_constant(_):
    raise ValueError("non-JSON numeric constant")


def parse(value):
    if value is None:
        return MISSING
    return json.loads(
        value.decode("utf-8"),
        object_pairs_hook=object_pairs,
        parse_int=Number,
        parse_float=Number,
        parse_constant=reject_constant,
    )


def check_row(row, counts):
    source, event_type, size, meta, tool_input, tool_output, text = row
    counts["rows"] += 1
    counts["stored_payload_bytes"] += size
    if size > MAX_ROW_BYTES:
        counts["oversize_preserve_verbatim"] += 1
        return
    if meta is None:
        counts["no_raw_hook"] += 1
        return
    try:
        metadata = parse(meta)
    except (ValueError, RecursionError):
        counts["unreadable_metadata_preserve_verbatim"] += 1
        return
    if not isinstance(metadata, dict) or "rawHook" not in metadata:
        counts["no_raw_hook"] += 1
        return
    counts["raw_hook_present"] += 1
    hook = metadata["rawHook"]
    if not isinstance(hook, dict):
        counts["raw_hook_preserve_verbatim"] += 1
        return
    try:
        inputs, outputs = parse(tool_input), parse(tool_output)
        projected = {}
        residual = dict(hook)
        for aliases, value in ((INPUT_KEYS, inputs), (OUTPUT_KEYS, outputs)):
            for key in aliases:
                if key in residual and residual[key] == value:
                    projected[key] = value
                    del residual[key]
        # Keep historical null/false/empty fields distinct from missing keys and never overwrite
        # a conflicting top-level value. A future writer must preserve the residual object.
        lifts = {key: residual.pop(key) for key in LIFT_KEYS if key in residual}
        conflicts = sum(key in metadata and metadata[key] != value for key, value in lifts.items())
        if {**residual, **projected, **lifts} != hook:
            raise ValueError("incomplete reassembly")
    except (ValueError, RecursionError):
        counts["raw_hook_preserve_verbatim"] += 1
        return
    counts["raw_hook_object_verified"] += 1
    counts["rows_with_residual_fields"] += bool(residual)
    counts["rows_with_exact_column_duplicates"] += bool(projected)
    counts["rows_with_conflicting_top_level_lifts"] += bool(conflicts)
    if any(key in projected for key in INPUT_KEYS):
        counts["exact_input_column_bytes"] += len(tool_input)
    if any(key in projected for key in OUTPUT_KEYS):
        counts["exact_output_column_bytes"] += len(tool_output)
    for key in LIFT_KEYS:
        if key in lifts:
            counts["lift_" + key] += 1
            if source == b"claude" and key in ("duration_ms", "prompt_id") and key not in metadata:
                counts["claude_raw_only_" + key] += 1
    if event_type in (b"posttooluse", b"posttoolusefailure"):
        if ("result" in lifts or "error" in lifts) and text is None and tool_output is None:
            counts["post_output_only_in_raw_hook"] += 1
            if source == b"antigravity":
                counts["antigravity_post_output_only_in_raw_hook"] += 1
        if text:
            duplicate = text == tool_output or (
                isinstance(outputs, str) and text.decode("utf-8", "surrogateescape") == outputs
            )
            counts["post_text_exact_duplicate" if duplicate else "post_text_preserve"] += 1
            if duplicate:
                counts["post_text_exact_duplicate_bytes"] += len(text)


def signature(path):
    if any(Path(str(path) + suffix).exists() for suffix in ("-wal", "-shm", "-journal")):
        raise ValueError("use a closed standalone snapshot")
    state = path.stat()
    return state.st_dev, state.st_ino, state.st_size, state.st_mtime_ns, state.st_ctime_ns


def audit(path):
    path = path.resolve(strict=True)
    before = signature(path)
    size = " + ".join(f"coalesce(length(CAST({name} AS BLOB)), 0)" for name in FIELDS)
    columns = ", ".join(f"CASE WHEN row_bytes <= :limit THEN {name} END" for name in FIELDS)
    sql = f"""
        SELECT lower(source), lower(replace(replace(event_type, '_', ''), '-', '')), row_bytes, {columns}
        FROM (SELECT source, event_type, {", ".join(FIELDS)}, {size} AS row_bytes FROM agent_events)
    """
    counts = Counter()
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        db.text_factory = bytes
        db.execute("PRAGMA query_only=ON")
        for row in db.execute(sql, {"limit": MAX_ROW_BYTES}):
            check_row(row, counts)
    if signature(path) != before:
        raise ValueError("snapshot changed during the audit")
    return dict(sorted(counts.items()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--snapshot", required=True, type=Path)
    args = parser.parse_args()
    try:
        result = audit(args.snapshot)
    except (OSError, ValueError, sqlite3.Error):
        print(
            "Cannot audit this snapshot. Supply a closed standalone Black Box database.",
            file=sys.stderr,
        )
        return 1
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
