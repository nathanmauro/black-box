#!/usr/bin/env python3
"""Aggregate the open-loop measures from a SQLite recorder without reading captured content."""

import argparse
import json
import sqlite3
import time
from collections import Counter
from contextlib import closing
from datetime import datetime, timedelta, timezone
from pathlib import Path

MAX_ROWS = 10_000
WINDOW = timedelta(days=30)
AGE = timedelta(hours=72)
REQUIRED = {"kind", "created_at", "updated_at", "expires_at", "follow_up_at", "cleared_at"}
ACTORS = {
    "opening_source",
    "opening_client_session_id",
    "clearing_source",
    "clearing_client_session_id",
}
PROOF_COLUMNS = {
    "broadcast_id",
    "broadcast_version",
    "project_scope",
    "observed_tip",
    "resolved_at",
}
ALLOWED = {
    "project_broadcasts": REQUIRED
    | ACTORS
    | {
        "id",
        "project_scope",
        "ttl_explicit",
        "source",
        "client_session_id",
        "cleared_by",
        "closure_method",
    },
    "broadcast_local_ref_proofs": PROOF_COLUMNS,
}


def authorize_read(action, table, column, database, trigger):
    if action == sqlite3.SQLITE_READ and column not in ALLOWED.get(table, set()):
        return sqlite3.SQLITE_DENY
    return sqlite3.SQLITE_OK


def instant(value):
    result = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if result.tzinfo is None:
        raise ValueError("A UTC offset is required")
    return result.astimezone(timezone.utc)


def utc(value):
    return value.isoformat().replace("+00:00", "Z")


def declared_actor(source, session, clearer):
    """Compare the stored latest setter only when the clear necessarily includes a session."""
    if not source or not session or not clearer or ":" not in clearer:
        return "unknown"
    # An arbitrary lower-case source, up to 40 UTF-16 code units, is itself a valid clear.
    # In particular, a colon in that source does not prove that a session was supplied.
    if len(clearer.encode("utf-16-le")) <= 80 and clearer == clearer.lower():
        return "unknown"
    if clearer != source + ":" + session:
        return "different"
    return "same" if clearer.count(":") == 1 else "unknown"


def stale(kind, updated, expires, follow, explicit, as_of):
    if kind != "tentacle":
        return False
    if expires is not None and expires <= as_of:
        return True
    if follow is not None:
        return follow <= as_of
    if explicit is None:
        explicit = expires is not None
    return not explicit and updated + AGE <= as_of


def proportion(yes, unknown, total):
    """The bounds retain unknowns in the full denominator."""
    return {
        "confirmed": yes,
        "unknown": unknown,
        "denominator": total,
        "percent_bounds": (
            [round(100 * yes / total, 3), round(100 * (yes + unknown) / total, 3)]
            if total
            else None
        ),
    }


def report(rows, as_of):
    start = as_of - WINDOW
    counts = Counter()
    for (
        kind,
        created,
        updated,
        expires,
        follow,
        explicit,
        cleared,
        actor,
        opening_actor,
        predicate,
    ) in rows:
        created, updated = instant(created), instant(updated)
        cleared = instant(cleared) if cleared else None
        if updated < created or (cleared is not None and cleared < created):
            raise ValueError("Broadcast timestamps are inconsistent")
        if created > as_of:
            continue
        if cleared is not None and cleared <= as_of:
            if cleared > start:
                counts["closures"] += 1
                counts["tentacle_closures"] += kind == "tentacle"
                counts[actor] += 1
                counts["opener_" + opening_actor] += 1
                counts["predicate_" + predicate] += 1
                counts["revised_closures"] += updated > created
            continue
        counts["open"] += 1
        if updated > as_of:
            # A later upsert may have changed the kind, deadline, identity, and follow-up.
            counts["open_revision_unknown"] += 1
            continue
        counts["tentacles"] += kind == "tentacle"
        counts["stale"] += stale(
            kind,
            updated,
            instant(expires) if expires else None,
            instant(follow) if follow else None,
            explicit,
            as_of,
        )
    closed, unknown = counts["closures"], counts["open_revision_unknown"]
    return {
        "open_uncleared": counts["open"],
        "known_open_tentacles": counts["tentacles"],
        "open_rows_with_later_revision": unknown,
        "stale_tentacle_share_of_all_uncleared": proportion(
            counts["stale"], unknown, counts["open"]
        ),
        "closed_in_window": closed,
        "tentacles_at_closure": counts["tentacle_closures"],
        "closed_with_recorded_revision": counts["revised_closures"],
        "predicate_closed_share": proportion(
            counts["predicate_yes"], counts["predicate_unknown"], closed
        ),
        "closed_by_different_opening_session_share": proportion(
            counts["opener_different"], counts["opener_unknown"], closed
        ),
        "latest_setter_vs_reported_clearer": {
            key: counts[key] for key in ("same", "different", "unknown")
        },
    }


def inventory(path, *, as_of=None, snapshot_at=None, live=False, tracking_since=None):
    if live == (snapshot_at is not None):
        raise ValueError("Choose a closed snapshot time or a live read transaction")
    path = path.resolve(strict=True)
    if not live and any(
        Path(str(path) + suffix).exists() for suffix in ("-wal", "-shm", "-journal")
    ):
        raise ValueError("Closed snapshot has database sidecars")
    uri = path.as_uri() + ("?mode=ro" if live else "?mode=ro&immutable=1")
    with closing(sqlite3.connect(uri, uri=True, timeout=0.3)) as db:
        db.execute("PRAGMA query_only=ON")
        db.set_authorizer(authorize_read)
        deadline = time.monotonic() + 2
        db.set_progress_handler(lambda: int(time.monotonic() > deadline), 1000)
        db.execute("BEGIN")
        columns = {row[1] for row in db.execute("PRAGMA table_info(project_broadcasts)")}
        snapshot_at = snapshot_at or datetime.now(timezone.utc)
        as_of = as_of or snapshot_at
        if as_of > snapshot_at or (tracking_since and tracking_since > as_of):
            raise ValueError("As-of and tracking times must be covered by the snapshot")
        base = {
            "as_of": utc(as_of),
            "snapshot_at": utc(snapshot_at),
            "window_start_exclusive": utc(as_of - WINDOW),
            "tracking_since": utc(tracking_since) if tracking_since else None,
            "thirty_day_coverage": "unverified",
            "measures": None,
        }
        if not columns:
            return {**base, "schema": "broadcast_table_absent"}
        if not REQUIRED <= columns:
            return {**base, "schema": "unsupported_broadcast_schema"}
        explicit = "ttl_explicit" if "ttl_explicit" in columns else "NULL"
        actor = "'unknown'"
        if {"source", "client_session_id", "cleared_by"} <= columns:
            db.create_function("actor_class", 3, declared_actor, deterministic=True)
            actor = "actor_class(source, client_session_id, cleared_by)"
        opening_actor = "'unknown'"
        if ACTORS <= columns:
            opening_actor = """
                CASE WHEN b.opening_source IS NULL OR b.opening_client_session_id IS NULL
                     OR b.clearing_source IS NULL OR b.clearing_client_session_id IS NULL THEN 'unknown'
                     WHEN b.opening_source = b.clearing_source AND
                          b.opening_client_session_id = b.clearing_client_session_id THEN 'same'
                     ELSE 'different' END"""
        method = "b.closure_method" if "closure_method" in columns else "NULL"
        proof_schema = {
            row[1] for row in db.execute("PRAGMA table_info(broadcast_local_ref_proofs)")
        }
        proof = "0"
        if PROOF_COLUMNS <= proof_schema and {"id", "project_scope", "cleared_by"} <= columns:
            proof = """(b.cleared_by = 'local-ref' AND b.kind = 'tentacle' AND EXISTS (
                SELECT 1 FROM broadcast_local_ref_proofs p WHERE p.broadcast_id = b.id
                  AND p.project_scope = b.project_scope AND p.broadcast_version = b.updated_at
                  AND p.resolved_at = b.cleared_at AND length(p.observed_tip) IN (40,64)
                  AND p.observed_tip NOT GLOB '*[^0-9a-f]*'))"""
        predicate = f"""CASE WHEN {proof} THEN
                            CASE WHEN {method} IS NULL OR {method} = 'local-ref' THEN 'yes' ELSE 'unknown' END
                         WHEN {method} IN ('requested', 'review') THEN 'no' ELSE 'unknown' END"""
        rows = db.execute(
            f"SELECT b.kind, b.created_at, b.updated_at, b.expires_at, b.follow_up_at, {explicit}, "
            f"b.cleared_at, {actor}, {opening_actor}, {predicate} FROM project_broadcasts b LIMIT ?",
            (MAX_ROWS + 1,),
        ).fetchall()
        db.rollback()
        if len(rows) > MAX_ROWS:
            raise ValueError("Broadcast inventory exceeded its bounded row limit")
        base["schema"] = "explicit_ttl" if "ttl_explicit" in columns else "legacy_ttl"
        base["declared_actor_fields"] = ACTORS <= columns
        base["local_ref_proof_fields"] = PROOF_COLUMNS <= proof_schema
        if tracking_since is not None:
            base["thirty_day_coverage"] = (
                "operator_attested" if tracking_since <= as_of - WINDOW else "shorter_than_30_days"
            )
        base["measures"] = report(rows, as_of)
        return base


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("database", type=Path)
    choice = parser.add_mutually_exclusive_group(required=True)
    choice.add_argument("--snapshot-at", type=instant, help="Timestamp of a closed SQLite backup")
    choice.add_argument("--live", action="store_true", help="Take one bounded WAL-aware read")
    parser.add_argument("--as-of", type=instant, help="Defaults to the snapshot time")
    parser.add_argument(
        "--tracking-since", type=instant, help="Operator-attested continuous coverage"
    )
    args = parser.parse_args()
    try:
        result = inventory(
            args.database,
            as_of=args.as_of,
            snapshot_at=args.snapshot_at,
            live=args.live,
            tracking_since=args.tracking_since,
        )
    except (ValueError, OSError, sqlite3.Error) as error:
        parser.exit(2, f"Inventory unavailable ({type(error).__name__})\n")
    print(json.dumps(result, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
