#!/usr/bin/env python3
"""Compare replay, intent and search on two closed Black Box SQLite snapshots."""

import argparse
import json
import sqlite3
import struct
import sys
from contextlib import ExitStack, closing
from itertools import zip_longest
from pathlib import Path

from audit_hook_payloads import signature

EVENT_COLUMNS = (
    "id",
    "session_id",
    "source",
    "client_session_id",
    "turn_id",
    "event_type",
    "role",
    "text",
    "tool_name",
    "tool_input_json",
    "tool_output_json",
    "metadata_json",
    "observed_at",
    "human_text",
)
PROJECT_COLUMNS = ("recorded_project", "project_key")
INTENT = ("decision", "handoff", "observation", "idea", "evidence", "braid", "projection")
PROBES = ("decision", "handoff", "sqlite", "branch", "index", "recall", "capture", "test")
# Keep the selected values in sync with StreamReplayRepository.page, including deleted anchors.
REPLAY = """
    SELECT p.position, p.event_id, e.id, e.session_id, e.source, e.event_type,
           e.role, e.text, e.tool_name, e.observed_at, s.title, s.cwd, s.spawned_by
      FROM event_stream_positions p
      LEFT JOIN agent_events e ON e.id = p.event_id
      LEFT JOIN agent_sessions s ON s.id = e.session_id
     ORDER BY p.position
"""
FTS = """
    SELECT e.id, f.rank FROM event_fts f LEFT JOIN agent_events e ON e.rowid = f.rowid
     WHERE event_fts MATCH ? ORDER BY f.rank, e.id COLLATE BINARY
"""
MISSING = object()


def open_snapshot(path, stack):
    db = stack.enter_context(
        closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True))
    )
    # Preserve every SQLite TEXT byte, including historical malformed UTF-8, distinct from BLOB.
    db.text_factory = lambda raw: raw.decode("utf-8", errors="surrogateescape")
    db.setlimit(sqlite3.SQLITE_LIMIT_LENGTH, 64 * 1024 * 1024)
    db.execute("PRAGMA query_only=ON")
    db.execute("PRAGMA trusted_schema=OFF")
    db.execute("BEGIN")
    return db


def same_row(left, right):
    if left is MISSING or right is MISSING or left != right:
        return False
    # SQLite INTEGER and REAL can compare equal across types. Preserve their representation.
    return all(
        type(a) is type(b)
        and (type(a) is not float or struct.pack(">d", a) == struct.pack(">d", b))
        for a, b in zip(left, right, strict=True)
    )


def compare_rows(left, right):
    return all(same_row(a, b) for a, b in zip_longest(left, right, fillvalue=MISSING))


def inventory(db):
    events = db.execute("SELECT count(*) FROM agent_events").fetchone()[0]
    positions, unique_ids, unique_positions, visible, minimum, maximum = db.execute(
        """
        SELECT count(*), count(DISTINCT p.event_id), count(DISTINCT p.position), count(e.id),
               coalesce(min(p.position), 1), coalesce(max(p.position), 0)
        FROM event_stream_positions p LEFT JOIN agent_events e ON e.id = p.event_id
        """
    ).fetchone()
    states = db.execute(
        "SELECT id, generation, last_position FROM event_stream_state ORDER BY id LIMIT 2"
    ).fetchall()
    fts_docs, linked = db.execute(
        "SELECT count(*), count(e.id) FROM event_fts f LEFT JOIN agent_events e ON e.rowid = f.rowid"
    ).fetchone()
    checks = {
        "integrity": db.execute("PRAGMA integrity_check(1)").fetchone() == ("ok",),
        "foreign_keys": db.execute("PRAGMA foreign_key_check").fetchone() is None,
        "anchored_events": events == visible
        and unique_ids == positions == unique_positions
        and minimum >= 1,
        "checkpoint": (
            len(states) == 1
            and states[0][0] == 1
            and isinstance(states[0][1], str)
            and bool(states[0][1])
            and "|" not in states[0][1]
            and states[0][2] == maximum
        ),
        "fts_doc_coverage": events == linked == fts_docs,
    }
    counts = {"events": events, "anchors": positions, "tombstones": positions - visible}
    return counts, checks, states


def verify(source, candidate):
    paths = [p.resolve(strict=True) for p in (source, candidate)]
    before = [signature(p) for p in paths]
    if before[0][:2] == before[1][:2]:
        raise ValueError("supply distinct databases")
    placeholders = ",".join("?" for _ in INTENT)
    intent_query = (
        f"SELECT {', '.join(EVENT_COLUMNS)} FROM agent_events "
        f"WHERE lower(event_type) IN ({placeholders}) ORDER BY id COLLATE BINARY"
    )
    with ExitStack() as stack:
        source_db, target_db = (open_snapshot(p, stack) for p in paths)
        source_columns = {row[1] for row in source_db.execute("PRAGMA table_info(agent_events)")}
        target_columns = {row[1] for row in target_db.execute("PRAGMA table_info(agent_events)")}
        if source_columns != target_columns or source_columns not in (
            set(EVENT_COLUMNS),
            set(EVENT_COLUMNS + PROJECT_COLUMNS),
        ):
            raise ValueError("unsupported source event shape")
        source_counts, source_checks, source_state = inventory(source_db)
        target_counts, target_checks, target_state = inventory(target_db)
        checks = {key: passed and target_checks[key] for key, passed in source_checks.items()}
        checks["generation_high_water"] = compare_rows(source_state, target_state)
        if "project_key" in source_columns:
            projects = "SELECT id, recorded_project, project_key FROM agent_events ORDER BY id COLLATE BINARY"
            checks["event_projects"] = compare_rows(
                source_db.execute(projects), target_db.execute(projects)
            )
        checks["ordered_replay"] = compare_rows(
            source_db.execute(REPLAY), target_db.execute(REPLAY)
        )
        # The seven historical intent types include case variants and retain every original column.
        for db, counts in ((source_db, source_counts), (target_db, target_counts)):
            counts["intent"] = db.execute(
                f"SELECT count(*) FROM agent_events WHERE lower(event_type) IN ({placeholders})",
                INTENT,
            ).fetchone()[0]
        checks["intent_bytes"] = compare_rows(
            source_db.execute(intent_query, INTENT), target_db.execute(intent_query, INTENT)
        )
        checks["fts_ranked_hits"] = all(
            compare_rows(source_db.execute(FTS, (term,)), target_db.execute(FTS, (term,)))
            for term in PROBES
        )
    if [signature(p) for p in paths] != before:
        raise ValueError("snapshot changed")
    return {
        "scope": "stream_replay_intent_and_fts_probes",
        "passed": all(checks.values()),
        "checks": checks,
        "source": source_counts,
        "candidate": target_counts,
    }


def require_sqlite_limits(parser):
    if not hasattr(sqlite3.Connection, "setlimit"):
        parser.error("Use Python 3.11 or newer for bounded SQLite copy checks.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    args = parser.parse_args()
    require_sqlite_limits(parser)
    try:
        result = verify(args.source, args.candidate)
    except (OSError, ValueError, sqlite3.Error):
        print(
            "Could not qualify the comparison. Check closed snapshots, SQLite/FTS5 and the event schema.",
            file=sys.stderr,
        )
        return 2
    print(json.dumps(result, sort_keys=True))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
