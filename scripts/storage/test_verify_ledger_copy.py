import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

import verify_ledger_copy as oracle

SCHEMA = """
CREATE TABLE agent_sessions(
    id TEXT PRIMARY KEY, title TEXT, cwd TEXT, spawned_by TEXT, healthy INTEGER CHECK(healthy = 1)
);
CREATE TABLE agent_events(
    id TEXT PRIMARY KEY, session_id TEXT REFERENCES agent_sessions(id), source TEXT,
    client_session_id TEXT, turn_id TEXT, event_type TEXT, role TEXT, text TEXT, tool_name TEXT,
    tool_input_json TEXT, tool_output_json TEXT, metadata_json TEXT, observed_at TEXT, human_text TEXT
);
CREATE TABLE event_stream_positions(position INTEGER PRIMARY KEY, event_id TEXT UNIQUE);
CREATE TABLE event_stream_state(id INTEGER PRIMARY KEY, generation TEXT, last_position INTEGER);
CREATE VIRTUAL TABLE event_fts USING fts5(text, tool_name, extra);
INSERT INTO agent_sessions VALUES('s', 'private-title', 'private-directory', NULL, 1);
INSERT INTO event_stream_state VALUES(1, 'private-generation', 4);
INSERT INTO event_stream_positions VALUES(1,'later'),(2,'removed'),(3,'earlier'),(4,'final');
"""


def build(path, rowids):
    with closing(sqlite3.connect(path)) as db:
        db.executescript(SCHEMA)
        for rid, event, kind, text in zip(
            rowids,
            ("earlier", "later", "final"),
            ("dEcIsiOn", "PostToolUse", "Projection"),
            ("decision test", "index capture", "branch"),
            strict=True,
        ):
            db.execute(
                """INSERT INTO agent_events(rowid,id,session_id,event_type,text,metadata_json,observed_at)
                   VALUES (?,?,'s',?,?,?,?)""",
                (
                    rid,
                    event,
                    kind,
                    text,
                    '{"raw":"private-value"}',
                    "1900" if event == "earlier" else "2000",
                ),
            )
            db.execute("INSERT INTO event_fts(rowid,text) VALUES(?,?)", (rid, text))
        db.commit()


class CopyOracleTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.source = Path(temp.name) / "private-source.db"
        self.candidate = Path(temp.name) / "private-candidate.db"
        build(self.source, (1, 2, 3))
        build(self.candidate, (8, 6, 7))

    def mutate(self, sql, path=None):
        with closing(sqlite3.connect(path or self.candidate)) as db:
            db.executescript(sql)
            db.commit()

    def verify(self):
        return oracle.verify(self.source, self.candidate)

    def test_different_physical_layout_same_ids_casing_ranked_results_and_tombstones(self):
        before = [oracle.signature(p) for p in (self.source, self.candidate)]
        result = self.verify()
        self.assertTrue(result["passed"], result)
        self.assertEqual(
            result["source"], {"events": 3, "anchors": 4, "tombstones": 1, "intent": 2}
        )
        self.assertEqual(result["source"], result["candidate"])
        self.assertEqual(before, [oracle.signature(p) for p in (self.source, self.candidate)])
        self.assertNotIn("private", json.dumps(result))

    def test_project_columns_are_compared_even_for_ordinary_events(self):
        for db in (self.source, self.candidate):
            self.mutate(
                "ALTER TABLE agent_events ADD COLUMN recorded_project TEXT;"
                "ALTER TABLE agent_events ADD COLUMN project_key TEXT;",
                db,
            )
        self.assertTrue(self.verify()["passed"])
        for column in ("recorded_project", "project_key"):
            self.mutate(f"UPDATE agent_events SET {column}='/elsewhere' WHERE id='later'")
            self.assertFalse(self.verify()["passed"])
            self.mutate(f"UPDATE agent_events SET {column}=NULL")

    def test_same_event_counts_and_positions_do_not_prove_payload_or_generation(self):
        for sql, check in (
            ("UPDATE event_stream_state SET generation='new'", "generation_high_water"),
            ("UPDATE event_stream_state SET last_position=3", "checkpoint"),
            (
                "UPDATE event_stream_positions SET event_id='another-deleted-id' WHERE position=2",
                "ordered_replay",
            ),
            ("UPDATE agent_events SET event_type='Decision' WHERE id='earlier'", "ordered_replay"),
            ("UPDATE agent_sessions SET spawned_by='different-parent'", "ordered_replay"),
            ("UPDATE agent_sessions SET title=NULL", "ordered_replay"),
            (
                "UPDATE agent_events SET metadata_json=replace(metadata_json,':',': ') WHERE id='earlier'",
                "intent_bytes",
            ),
            (
                "UPDATE agent_events SET metadata_json=CAST(metadata_json AS BLOB) WHERE id='earlier'",
                "intent_bytes",
            ),
            ("UPDATE agent_events SET session_id='unknown' WHERE id='earlier'", "foreign_keys"),
            (
                """CREATE INDEX ix ON agent_sessions(title);
                   PRAGMA writable_schema=ON;
                   UPDATE sqlite_schema SET sql='CREATE INDEX ix ON agent_sessions(cwd)'
                   WHERE name='ix'""",
                "integrity",
            ),
            ("UPDATE event_fts SET text='new contents' WHERE rowid=8", "fts_ranked_hits"),
            ("DELETE FROM event_fts WHERE rowid=7", "fts_doc_coverage"),
        ):
            with self.subTest(check=check, sql=sql):
                self.candidate.unlink()
                build(self.candidate, (8, 6, 7))
                self.mutate(sql)
                result = self.verify()
                self.assertFalse(result["passed"])
                self.assertFalse(result["checks"][check])

    def test_visible_event_swapped_for_tombstone_with_same_total_is_rejected(self):
        self.mutate("UPDATE event_stream_positions SET event_id='different' WHERE position=3")
        result = self.verify()
        self.assertFalse(result["checks"]["ordered_replay"])
        self.assertFalse(result["checks"]["anchored_events"])

    def test_missing_anchor_and_missing_fts_document_even_on_both_sides(self):
        for path in (self.source, self.candidate):
            self.mutate(
                """DELETE FROM event_stream_positions WHERE position=3;
                   DELETE FROM event_fts WHERE text='branch'""",
                path,
            )
        result = self.verify()
        self.assertFalse(result["checks"]["anchored_events"])
        self.assertFalse(result["checks"]["fts_doc_coverage"])
        self.assertTrue(result["checks"]["ordered_replay"])

    def test_fts_probes_compare_beyond_the_first_ten_logical_events(self):
        for path in (self.source, self.candidate):
            with closing(sqlite3.connect(path)) as db:
                for i in range(20):
                    db.execute(
                        "INSERT INTO agent_events(rowid,id,session_id,event_type,text) "
                        "VALUES (?,?,'s','Hook','test')",
                        (20 + i, f"hit-{i:02d}"),
                    )
                    db.execute("INSERT INTO event_fts(rowid,text) VALUES(?,'test')", (20 + i,))
                    db.execute(
                        "INSERT INTO event_stream_positions VALUES(?,?)", (5 + i, f"hit-{i:02d}")
                    )
                db.execute("UPDATE event_stream_state SET last_position=24")
                db.commit()
        self.mutate("UPDATE event_fts SET text='else' WHERE rowid=39")

        def top_ten(path):
            with closing(sqlite3.connect(path)) as db:
                return [row[0] for row in db.execute(oracle.FTS + " LIMIT 10", ("test",))]

        self.assertEqual(top_ten(self.source), top_ten(self.candidate))
        self.assertFalse(self.verify()["checks"]["fts_ranked_hits"])

    def test_state_and_cursor_without_events(self):
        for path in (self.source, self.candidate):
            self.mutate(
                """DELETE FROM agent_events; DELETE FROM event_stream_positions;
                   DELETE FROM event_fts; UPDATE event_stream_state SET last_position=0""",
                path,
            )
        self.assertTrue(self.verify()["passed"])
        self.mutate("DELETE FROM event_stream_state")
        self.assertFalse(self.verify()["checks"]["checkpoint"])

    def test_refuses_alias_missing_source_sidecars_and_changes_during_comparison(self):
        alias = self.source.with_suffix(".link")
        os.link(self.source, alias)
        with self.assertRaises(ValueError):
            oracle.verify(self.source, alias)
        for suffix in ("-wal", "-shm", "-journal"):
            sidecar = Path(str(self.candidate) + suffix)
            sidecar.touch()
            with self.assertRaises(ValueError):
                self.verify()
            sidecar.unlink()
        with patch.object(oracle, "signature", side_effect=[(1, 1), (2, 2), (1, 1), (2, 3)]):
            with self.assertRaises(ValueError):
                self.verify()
        with self.assertRaises(FileNotFoundError):
            oracle.verify(self.source, self.source.with_suffix(".missing"))

    def test_cli_reports_only_aggregate_results_and_fails_closed_on_unsupported_schema(self):
        def run():
            return subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(Path(oracle.__file__)),
                    "--source",
                    str(self.source),
                    "--candidate",
                    str(self.candidate),
                ],
                capture_output=True,
                text=True,
                check=False,
            )

        self.assertEqual(run().returncode, 0)
        self.mutate("UPDATE agent_sessions SET title='different'")
        result = run()
        self.assertEqual(result.returncode, 1)
        self.assertFalse(json.loads(result.stdout)["checks"]["ordered_replay"])
        self.assertNotIn("private", result.stdout + result.stderr)
        self.mutate("ALTER TABLE agent_events ADD COLUMN private_new_payload TEXT", self.source)
        result = run()
        self.assertEqual(result.returncode, 2)
        self.assertNotIn("private", result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
