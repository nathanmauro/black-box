import json
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

import verify_hook_projection as proof


class DestinationHookProofTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.source = Path(temp.name) / "private-source.db"
        self.target = Path(temp.name) / "private-candidate.db"
        self.records = [
            # No top-level output exists. Preserve the original source fields and numeric lexemes.
            ('{"rawHook":{"result":null,"error":false,"other":1.00e+12}}', None, None),
            (
                '{"duration_ms":9,"rawHook":{"duration_ms":-0,"prompt_id":"","result":1234567890123456789012345}}',
                None,
                None,
            ),
            (
                '{"rawHook":{"tool_input":null,"toolInput":false,"tool_response":{"n":1e0},"toolOutput":"different"}}',
                "null",
                '{"n":1e0}',
            ),
            ('{"rawHook":null}', None, None),
            ('{"rawHook":{"result":1,"result":2}}', None, None),
            ("{bad metadata", None, None),
            ('{"rawHook":{}}', "{bad input", None),
            ('{"ordinary":"value"}', None, None),
            (None, None, None),
            (b"\xfe\xff", None, None),
        ]
        with closing(sqlite3.connect(self.source)) as db:
            db.executescript("""
                CREATE TABLE event_stream_state(id INTEGER PRIMARY KEY,generation TEXT);
                INSERT INTO event_stream_state VALUES(1,'private-generation');
                CREATE TABLE agent_events(id TEXT PRIMARY KEY,metadata_json,tool_input_json,
                    tool_output_json,source TEXT,event_type TEXT,text TEXT);
                CREATE TABLE event_stream_positions(position INTEGER PRIMARY KEY,event_id TEXT UNIQUE);
            """)
            for i, values in enumerate(self.records, 1):
                key = f"private-event-{i}"
                harness = "Antigravity" if i == 1 else "Claude"
                db.execute(
                    "INSERT INTO agent_events VALUES(?,?,?,?,?,'PostToolUse',NULL)",
                    (key, *values, harness),
                )
                db.execute("INSERT INTO event_stream_positions VALUES(?,?)", (i, key))
            db.execute("INSERT INTO event_stream_positions VALUES(11,'private-deleted')")
            db.commit()
        self.build()

    def build(self):
        proof.write_sample(self.source, self.target, 0, 128)

    def verify(self):
        return proof.verify(self.source, self.target, 0, 128)

    def change(self, sql, params=()):
        with closing(sqlite3.connect(self.target)) as dest:
            dest.execute(sql, params)
            dest.commit()

    def test_reopened_projection_preserves_independent_expected_json_and_original_bytes(self):
        before = [proof.signature(p) for p in (self.source, self.target)]
        result = self.verify()
        self.assertEqual(
            result,
            {
                "passed": True,
                "generation_matches": True,
                "counts": {
                    "compared": 11,
                    "projected": 3,
                    "quarantine": 5,
                    "unchanged": 2,
                    "tombstone": 1,
                },
            },
        )
        self.assertEqual(before, [proof.signature(p) for p in (self.source, self.target)])
        with closing(sqlite3.connect(self.target)) as dest:
            first, second, third = dest.execute(
                "SELECT envelope,residual,lifts,reused,original FROM hook_records ORDER BY position LIMIT 3"
            ).fetchall()
        self.assertEqual(
            first, (b"{}", b'{"other":1.00e+12}', b'{"error":false,"result":null}', b"{}", None)
        )
        self.assertEqual(second[0], b'{"duration_ms":9}')
        self.assertEqual(
            second[2], b'{"duration_ms":-0,"prompt_id":"","result":1234567890123456789012345}'
        )
        self.assertEqual(third[1], b'{"toolInput":false,"toolOutput":"different"}')
        self.assertEqual(third[3], b'{"tool_input":"input","tool_response":"output"}')
        self.assertNotIn("private", json.dumps(result))

    def test_rejects_false_null_numeric_spelling_missing_lifts_and_shadowed_fields(self):
        for column, position, value in (
            ("lifts", 1, b'{"result":false,"error":null}'),
            ("lifts", 1, b'{"error":false}'),
            ("residual", 1, b'{"other":1000000000000}'),
            ("lifts", 2, b'{"duration_ms":0,"prompt_id":"","result":1234567890123456789012345}'),
            ("envelope", 2, b'{"duration_ms":-0}'),
            ("reused", 3, b'{"tool_input":"output","tool_response":"output"}'),
            ("residual", 3, b'{"tool_input":null,"toolInput":false,"toolOutput":"different"}'),
            ("lifts", 1, b'{"result":null,"result":null,"error":false}'),
            ("residual", 1, b'{"result":null,"other":1.00e+12}'),
        ):
            with self.subTest(column=column, position=position):
                self.target.unlink()
                self.build()
                self.change(
                    f"UPDATE hook_records SET {column}=? WHERE position=?", (value, position)
                )
                self.assertEqual(self.verify()["counts"]["mismatches"], 1)

    def test_quarantine_requires_exact_bytes_type_identity_and_preserved_columns(self):
        for sql, params in (
            ("UPDATE hook_records SET original=? WHERE position=5", (b"digest-only",)),
            ("UPDATE hook_records SET metadata_kind='text' WHERE position=10", ()),
            ("UPDATE hook_records SET original=? WHERE position=4", (b'{ "rawHook":null}',)),
            ("UPDATE hook_records SET envelope=? WHERE position=6", (b"{}",)),
            ("UPDATE hook_payloads SET input_bytes=? WHERE event_id='private-event-7'", (b"{}",)),
            ("DELETE FROM hook_payloads WHERE event_id='private-event-7'", ()),
            ("UPDATE hook_records SET event_id='other' WHERE position=6", ()),
            ("UPDATE hook_records SET mode='quarantine' WHERE position=1", ()),
            ("UPDATE hook_records SET mode='unchanged' WHERE position=5", ()),
            ("DELETE FROM hook_records WHERE position=8", ()),
        ):
            with self.subTest(sql=sql):
                self.target.unlink()
                self.build()
                self.change(sql, params)
                self.assertFalse(self.verify()["passed"])

    def test_oversize_preserves_verbatim_and_wrong_destination_column_cannot_pass(self):
        with patch.object(proof, "MAX_ROW_BYTES", 16):
            self.target.unlink()
            self.build()
            self.assertTrue(self.verify()["passed"])
            self.change("UPDATE hook_records SET original=? WHERE position=1", (b"{}",))
            self.assertFalse(self.verify()["passed"])

    def test_quarantine_from_another_generation_and_oversize_scratch_fail_closed(self):
        self.change("UPDATE hook_origin SET generation='foreign'")
        result = self.verify()
        self.assertFalse(result["passed"])
        self.assertFalse(result["generation_matches"])
        with patch.object(proof, "MAX_SCRATCH_BYTES", 4096):
            with self.assertRaises(sqlite3.DatabaseError):
                proof.rehearse(self.source, 0, 32)

    def test_bounded_windows_empty_range_and_standalone_files(self):
        self.assertEqual(
            proof.verify(self.source, self.target, 3, 2)["counts"], {"compared": 2, "quarantine": 2}
        )
        with self.assertRaises(ValueError):
            proof.verify(self.source, self.source, 0, 8)
        for after, limit in ((3, 0), (3, 2049), (-1, 8), (999, 8)):
            with self.assertRaises(ValueError):
                proof.rehearse(self.source, after, limit)
        sidecar = Path(str(self.target) + "-wal")
        sidecar.touch()
        with self.assertRaises(ValueError):
            self.verify()
        with self.assertRaises(FileExistsError):
            self.build()

    def test_cli_uses_disposable_private_candidate_and_only_reports_counts(self):
        def run(*flags):
            return subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(Path(proof.__file__)),
                    "--source",
                    str(self.source),
                    "--limit",
                    "32",
                    *flags,
                ],
                capture_output=True,
                text=True,
                check=False,
            )

        before = proof.signature(self.source)
        result = run("--rehearse")
        self.assertEqual(result.returncode, 0)
        self.assertEqual(json.loads(result.stdout)["counts"]["projected"], 3)
        self.assertEqual(proof.signature(self.source), before)
        self.change("UPDATE hook_records SET original=NULL WHERE position=6")
        result = run("--candidate", str(self.target))
        self.assertEqual(result.returncode, 1)
        self.assertEqual(json.loads(result.stdout)["counts"]["mismatches"], 1)
        result = run("--candidate", str(self.target) + ".missing")
        self.assertEqual(result.returncode, 2)
        self.assertNotIn("private", result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
