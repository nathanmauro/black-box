#!/usr/bin/env python3
"""Rehearse a position-based delta on disposable synthetic SQLite databases."""

import argparse
import json
import sqlite3
import tempfile
from contextlib import ExitStack, closing
from pathlib import Path

from verify_ledger_copy import (
    EVENT_COLUMNS,
    compare_rows,
    open_snapshot,
    require_sqlite_limits,
    verify,
)

SCHEMA = """
CREATE TABLE agent_sessions(id TEXT PRIMARY KEY,title TEXT,cwd TEXT,spawned_by TEXT,summary TEXT,event_count INTEGER);
CREATE TABLE agent_events(id TEXT PRIMARY KEY,session_id TEXT REFERENCES agent_sessions(id),source TEXT,
    client_session_id TEXT,turn_id TEXT,event_type TEXT,role TEXT,text TEXT,tool_name TEXT,tool_input_json TEXT,
    tool_output_json TEXT,metadata_json TEXT,observed_at TEXT,human_text TEXT);
CREATE TABLE event_stream_state(id INTEGER PRIMARY KEY,generation TEXT NOT NULL,last_position INTEGER NOT NULL);
CREATE TABLE event_stream_positions(position INTEGER PRIMARY KEY,event_id TEXT UNIQUE NOT NULL);
CREATE TABLE project_broadcasts(id TEXT PRIMARY KEY,message TEXT,cleared_at TEXT);
CREATE VIRTUAL TABLE event_fts USING fts5(text);
CREATE TRIGGER fixture_insert AFTER INSERT ON agent_events BEGIN
    INSERT INTO event_fts(rowid,text) VALUES(new.rowid,new.text);
END;
CREATE TRIGGER fixture_delete AFTER DELETE ON agent_events BEGIN
    DELETE FROM event_fts WHERE rowid=old.rowid;
END;
INSERT INTO event_stream_state VALUES(1,'fixture-generation',0);
INSERT INTO agent_sessions VALUES('active','Original','/fixture',NULL,NULL,0),('quiet','Original','/fixture',NULL,NULL,0);
INSERT INTO project_broadcasts VALUES('open','Original',NULL);
"""

MUTABLE = {
    "sessions": "SELECT * FROM agent_sessions ORDER BY id",
    "broadcasts": "SELECT * FROM project_broadcasts ORDER BY id",
    "human_turns": "SELECT id,human_text FROM agent_events ORDER BY id",
}


def watermark(db):
    return db.execute(
        "SELECT generation,last_position FROM event_stream_state WHERE id=1"
    ).fetchone()


def append(db, key, session, kind, date):
    _, p = watermark(db)
    db.execute("INSERT INTO event_stream_positions VALUES(?,?)", (p + 1, key))
    db.execute("UPDATE event_stream_state SET last_position=? WHERE id=1", (p + 1,))
    db.execute(
        "INSERT INTO agent_events(id,session_id,source,client_session_id,event_type,role,text,observed_at) "
        "VALUES(?,?,'fixture',?,?,'user','Test capture',?)",
        (key, session, session, kind, date),
    )
    db.execute("UPDATE agent_sessions SET event_count=event_count+1 WHERE id=?", (session,))


def initial_copy(source, base):
    with closing(sqlite3.connect(source)) as writer:
        writer.execute("PRAGMA journal_mode=WAL")
        writer.execute("PRAGMA foreign_keys=ON")
        writer.executescript(SCHEMA)
        with writer:
            append(writer, "old", "quiet", "PostToolUse", "2020-01-03T00:00:00Z")
            append(writer, "intent", "active", "Decision", "2020-01-04T00:00:00Z")
            append(writer, "editable", "quiet", "Prompt", "2020-01-05T00:00:00Z")
        with (
            closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as reader,
            closing(sqlite3.connect(base)) as copy,
        ):
            reader.execute("PRAGMA query_only=ON")
            reader.execute("BEGIN")
            _, p0 = watermark(reader)
            written = False

            def after_page(_status, remaining, _total):
                nonlocal written
                if remaining == 0 or written:
                    return
                # The pinned reader has copied at least one page while the writer commits to its WAL.
                append(writer, "rolled-back", "active", "Hook", "2020-01-06T00:00:00Z")
                writer.rollback()
                with writer:
                    append(writer, "late", "active", "Hook", "2020-01-01T00:00:00Z")
                    append(writer, "new", "active", "Handoff", "2020-01-07T00:00:00Z")
                    append(writer, "new-tombstone", "active", "Hook", "2020-01-08T00:00:00Z")
                    writer.execute("DELETE FROM agent_events WHERE id='new-tombstone'")
                written = True

            reader.backup(copy, pages=1, progress=after_page)
            if not written or watermark(copy)[1] != p0 or watermark(writer)[1] != p0 + 3:
                raise RuntimeError("expected overlapping commits and a pinned copy")
    return p0


def disposable_copy(source, target):
    with ExitStack() as stack:
        old = open_snapshot(source, stack)
        new = stack.enter_context(closing(sqlite3.connect(target)))
        old.backup(new)


def apply_fixture_delta(source, target, interrupt=False):
    with ExitStack() as stack:
        old = open_snapshot(source, stack)
        new = stack.enter_context(closing(sqlite3.connect(target)))
        new.execute("PRAGMA foreign_keys=ON")
        src_generation, high = watermark(old)
        generation, cursor = watermark(new)
        if generation != src_generation or cursor > high:
            raise ValueError("fixture stream diverged")
        if cursor:
            query = "SELECT event_id FROM event_stream_positions WHERE position=?"
            if old.execute(query, (cursor,)).fetchone() != new.execute(query, (cursor,)).fetchone():
                raise ValueError("fixture anchor diverged")
        anchors = old.execute(
            "SELECT position,event_id FROM event_stream_positions WHERE position>? ORDER BY position",
            (cursor,),
        )
        advanced = 0
        with new:
            for position, event_id in anchors:
                event = old.execute(
                    f"SELECT {','.join(EVENT_COLUMNS)} FROM agent_events WHERE id=?", (event_id,)
                ).fetchone()
                if event is not None:
                    # Surviving new events can refresh their own sessions. Quiet sessions remain invisible.
                    session = old.execute(
                        "SELECT * FROM agent_sessions WHERE id=?", (event[1],)
                    ).fetchone()
                    new.execute(
                        "INSERT INTO agent_sessions VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET "
                        "title=excluded.title,cwd=excluded.cwd,spawned_by=excluded.spawned_by,"
                        "summary=excluded.summary,event_count=excluded.event_count",
                        session,
                    )
                    placeholders = ",".join("?" for _ in EVENT_COLUMNS)
                    new.execute(
                        f"INSERT INTO agent_events({','.join(EVENT_COLUMNS)}) VALUES({placeholders})",
                        event,
                    )
                new.execute("INSERT INTO event_stream_positions VALUES(?,?)", (position, event_id))
                if interrupt:
                    raise InterruptedError("injected after the first anchor")
                advanced += 1
            if advanced:
                new.execute("UPDATE event_stream_state SET last_position=? WHERE id=1", (high,))
        return advanced


def mutable_state(source, candidate):
    with ExitStack() as stack:
        left, right = (open_snapshot(path, stack) for path in (source, candidate))
        return {
            key: compare_rows(left.execute(sql), right.execute(sql)) for key, sql in MUTABLE.items()
        }


def fingerprint(source, candidate):
    return {
        "ledger": verify(source, candidate)["checks"],
        "mutable": mutable_state(source, candidate),
    }


def all_match(report):
    return all(ok for checks in report.values() for ok in checks.values())


def rehearse():
    with tempfile.TemporaryDirectory(prefix="blackbox-copy-delta-") as tmp:
        root = Path(tmp)
        source, base, candidate, reference = (
            root / name for name in ("source.db", "base.db", "candidate.db", "reference.db")
        )
        p0 = initial_copy(source, base)
        disposable_copy(base, candidate)
        try:
            apply_fixture_delta(source, candidate, interrupt=True)
        except InterruptedError:
            pass
        else:
            raise RuntimeError("the injected write interruption was not reached")
        rolled_back = fingerprint(base, candidate)
        applied = apply_fixture_delta(source, candidate)
        retried = apply_fixture_delta(source, candidate)
        append_result = fingerprint(source, candidate)
        with closing(sqlite3.connect(source)) as writer:
            high = watermark(writer)[1]
            tail_tombstones = writer.execute(
                "SELECT count(*) FROM event_stream_positions p LEFT JOIN agent_events e ON e.id=p.event_id "
                "WHERE p.position>? AND e.id IS NULL",
                (p0,),
            ).fetchone()[0]
            missed_by_time = writer.execute(
                """SELECT count(*) FROM agent_events e JOIN event_stream_positions p ON p.event_id=e.id
                   WHERE p.position>? AND e.observed_at <=
                   (SELECT max(before.observed_at) FROM agent_events before JOIN event_stream_positions q
                    ON q.event_id=before.id WHERE q.position<=?)""",
                (p0, p0),
            ).fetchone()[0]
            with writer:
                writer.execute(
                    "UPDATE project_broadcasts SET cleared_at='2020-01-09T00:00:00Z' WHERE id='open'"
                )
                writer.execute("UPDATE agent_events SET human_text='Recovered' WHERE id='editable'")
        after_edits = fingerprint(source, candidate)
        with closing(sqlite3.connect(source)) as writer:
            with writer:
                writer.execute(
                    "UPDATE agent_sessions SET title='Revised',summary='Done' WHERE id='quiet'"
                )
                writer.execute("DELETE FROM agent_events WHERE id='old'")
            same_watermark = watermark(writer)[1] == high
        after_delete = fingerprint(source, candidate)
        skipped = apply_fixture_delta(source, candidate)
        disposable_copy(source, reference)
        reference_result = fingerprint(source, reference)

        passed = (
            all_match(rolled_back)
            and applied == 3
            and retried == 0
            and all_match(append_result)
            and tail_tombstones == 1
            and missed_by_time == 1
            and all(after_edits["ledger"].values())
            and not after_edits["mutable"]["broadcasts"]
            and not after_edits["mutable"]["human_turns"]
            and same_watermark
            and skipped == 0
            and after_delete["ledger"]["generation_high_water"]
            and not after_delete["ledger"]["ordered_replay"]
            and not after_delete["mutable"]["sessions"]
            and all_match(reference_result)
        )
        return {
            "passed": passed,
            "p0": p0,
            "after_appends": high,
            "anchors_applied": applied,
            "retry_applied": retried,
            "tombstones_in_appended_anchors": tail_tombstones,
            "late_visible_omitted_by_timestamp": missed_by_time,
            "interrupted_delta_rolled_back": all_match(rolled_back),
            "append_delta_exact": all_match(append_result),
            "after_unanchored_edits": after_edits,
            "after_older_deletion_and_session_edit": after_delete,
            "anchors_after_mutations": skipped,
            "fresh_closed_copy_exact": all_match(reference_result),
        }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.parse_args()
    require_sqlite_limits(parser)
    try:
        result = rehearse()
    except (OSError, RuntimeError, ValueError, sqlite3.Error):
        print(json.dumps({"passed": False, "incomplete": True}))
        return 2
    print(json.dumps(result, sort_keys=True))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
