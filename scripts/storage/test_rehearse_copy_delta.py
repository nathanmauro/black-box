import json
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from contextlib import closing
from pathlib import Path

import rehearse_copy_delta as delta


class CopyDeltaTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.source, self.base, self.candidate = (
            root / name for name in ("source", "base", "candidate")
        )
        self.position = delta.initial_copy(self.source, self.base)
        delta.disposable_copy(self.base, self.candidate)

    def test_backup_is_pinned_before_reentrant_writes_and_rollback_left_no_anchor(self):
        with (
            closing(sqlite3.connect(self.base)) as before,
            closing(sqlite3.connect(self.source)) as after,
        ):
            self.assertEqual(delta.watermark(before)[1], 3)
            self.assertEqual(delta.watermark(after)[1], 6)
            self.assertEqual(before.execute("SELECT count(*) FROM agent_events").fetchone()[0], 3)
            anchors = after.execute(
                "SELECT position,event_id FROM event_stream_positions WHERE position>3 ORDER BY position"
            ).fetchall()
            self.assertEqual(anchors, [(4, "late"), (5, "new"), (6, "new-tombstone")])
            self.assertIsNone(
                after.execute(
                    "SELECT id FROM agent_events WHERE id IN ('rolled-back','new-tombstone')"
                ).fetchone()
            )
            self.assertIsNone(
                after.execute(
                    "SELECT event_id FROM event_stream_positions WHERE event_id='rolled-back'"
                ).fetchone()
            )

    def test_partial_failure_rolls_back_fts_event_and_session_updates_before_retry(self):
        with self.assertRaises(InterruptedError):
            delta.apply_fixture_delta(self.source, self.candidate, interrupt=True)
        self.assertTrue(delta.all_match(delta.fingerprint(self.base, self.candidate)))
        self.assertEqual(delta.apply_fixture_delta(self.source, self.candidate), 3)
        self.assertEqual(delta.apply_fixture_delta(self.source, self.candidate), 0)
        self.assertTrue(delta.all_match(delta.fingerprint(self.source, self.candidate)))

    def test_refuses_wrong_generation_rollback_or_another_resume_anchor(self):
        for sql in (
            "UPDATE event_stream_state SET generation='other'",
            "UPDATE event_stream_state SET last_position=7",
            "UPDATE event_stream_positions SET event_id='other' WHERE position=3",
        ):
            with self.subTest(sql=sql):
                self.candidate.unlink()
                delta.disposable_copy(self.base, self.candidate)
                with closing(sqlite3.connect(self.candidate)) as db:
                    db.execute(sql)
                    db.commit()
                with self.assertRaises(ValueError):
                    delta.apply_fixture_delta(self.source, self.candidate)
                with closing(sqlite3.connect(self.candidate)) as db:
                    self.assertIsNone(
                        db.execute(
                            "SELECT position FROM event_stream_positions WHERE position>3"
                        ).fetchone()
                    )

    def test_expected_failures_and_closed_reference_through_the_normal_cli(self):
        cmd = [sys.executable, "-B", str(Path(delta.__file__))]
        result = subprocess.run(cmd, check=True, capture_output=True, text=True)
        report = json.loads(result.stdout)
        self.assertTrue(report["passed"])
        self.assertTrue(report["interrupted_delta_rolled_back"])
        self.assertEqual(report["late_visible_omitted_by_timestamp"], 1)
        self.assertEqual(report["tombstones_in_appended_anchors"], 1)
        self.assertEqual(report["anchors_after_mutations"], 0)
        early = report["after_unanchored_edits"]
        self.assertTrue(all(early["ledger"].values()))
        self.assertEqual(
            early["mutable"], {"broadcasts": False, "human_turns": False, "sessions": True}
        )
        late = report["after_older_deletion_and_session_edit"]
        self.assertTrue(late["ledger"]["generation_high_water"])
        self.assertTrue(late["ledger"]["intent_bytes"])
        self.assertFalse(late["ledger"]["ordered_replay"])
        self.assertFalse(late["mutable"]["sessions"])
        self.assertTrue(report["fresh_closed_copy_exact"])
        original = self.source.read_bytes()
        denied = subprocess.run(
            [*cmd, "--source", str(self.source)], capture_output=True, check=False
        )
        self.assertEqual(denied.returncode, 2)
        self.assertEqual(self.source.read_bytes(), original)


if __name__ == "__main__":
    unittest.main()
