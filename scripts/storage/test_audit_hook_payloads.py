import json
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

from audit_hook_payloads import audit


class HookPayloadAuditTest(unittest.TestCase):
    def setUp(self):
        self.workspace = tempfile.TemporaryDirectory()
        self.addCleanup(self.workspace.cleanup)
        self.db = Path(self.workspace.name) / "snapshot with spaces #1.db"
        with closing(sqlite3.connect(self.db)) as conn:
            conn.execute(
                "CREATE TABLE agent_events(source, event_type, metadata_json, "
                "tool_input_json, tool_output_json, text)"
            )

    def add(self, *rows):
        with closing(sqlite3.connect(self.db)) as conn:
            conn.executemany("INSERT INTO agent_events VALUES(?,?,?,?,?,?)", rows)
            conn.commit()

    def test_nullable_antigravity_and_claude_fields_survive_reassembly(self):
        self.add(
            (
                "Antigravity",
                "POST_TOOL_USE",
                '{"rawHook":{"result":null,"error":false}}',
                None,
                None,
                None,
            ),
            (
                "claude",
                "PostToolUse",
                '{"rawHook":{"prompt_id":"","duration_ms":0}}',
                None,
                None,
                None,
            ),
            (
                "claude",
                "Stop",
                '{"duration_ms":1,"rawHook":{"duration_ms":0,"unknown":"private"}}',
                None,
                None,
                None,
            ),
        )
        before = self.db.stat()
        data = self.db.read_bytes()
        report = audit(self.db)
        self.assertEqual(3, report["raw_hook_object_verified"])
        self.assertEqual(1, report["antigravity_post_output_only_in_raw_hook"])
        self.assertEqual(1, report["claude_raw_only_duration_ms"])
        self.assertEqual(1, report["claude_raw_only_prompt_id"])
        self.assertEqual(1, report["rows_with_residual_fields"])
        self.assertEqual(1, report["rows_with_conflicting_top_level_lifts"])
        self.assertNotIn("private", json.dumps(report))
        self.assertEqual([self.db], list(self.db.parent.iterdir()))
        self.assertEqual(data, self.db.read_bytes())
        self.assertEqual(before.st_mtime_ns, self.db.stat().st_mtime_ns)

    def test_exact_json_fields_and_literal_text(self):
        output = '{"precise":12345678901234567890.000000000001,"ok":false}'
        self.add(
            (
                "codex",
                "PostToolUse",
                '{"rawHook":{"toolResponse":' + output + "}}",
                None,
                output,
                output,
            ),
            (
                "codex",
                "post-tool-use",
                '{"rawHook":{"tool_output":"hello"}}',
                None,
                '"hello"',
                "hello",
            ),
            (
                "codex",
                "PostToolUse",
                '{"rawHook":{"tool_input":true,"tool_output":1.00}}',
                "1",
                "1.0",
                "keep me",
            ),
            ("claude", "PostToolUse", '{"rawHook":{"toolInput":null}}', "null", None, None),
            ("claude", "PostToolUse", '{"rawHook":{"toolInput":null}}', None, None, None),
        )
        report = audit(self.db)
        self.assertEqual(3, report["rows_with_exact_column_duplicates"])
        self.assertEqual(2, report["rows_with_residual_fields"])
        self.assertEqual(2, report["post_text_exact_duplicate"])
        self.assertEqual(len(output) + len("hello"), report["post_text_exact_duplicate_bytes"])
        self.assertEqual(1, report["post_text_preserve"])

    def test_unreadable_or_ambiguous_data_never_qualifies(self):
        self.add(
            ("codex", "Stop", '{"rawHook":[]}', None, None, None),
            ("codex", "Stop", '{"rawHook":{},"rawHook":{}}', None, None, None),
            ("codex", "Stop", '{"rawHook":{}}', None, "{bad", None),
            ("codex", "Stop", '{"rawHook":{"result":NaN}}', None, None, None),
            ("codex", "Stop", None, None, None, None),
        )
        report = audit(self.db)
        self.assertEqual(5, report["rows"])
        self.assertEqual(2, report["unreadable_metadata_preserve_verbatim"])
        self.assertEqual(2, report["raw_hook_preserve_verbatim"])
        self.assertEqual(1, report["no_raw_hook"])
        self.assertEqual(0, report.get("raw_hook_object_verified", 0))

    def test_oversize_rows_require_preservation(self):
        self.add(
            ("claude", "PostToolUse", '{"rawHook":{"tool_response":"long"}}', None, None, "text")
        )
        with patch("audit_hook_payloads.MAX_ROW_BYTES", 20):
            report = audit(self.db)
        self.assertEqual(1, report["oversize_preserve_verbatim"])
        self.assertEqual(0, report.get("raw_hook_object_verified", 0))

    def test_rejects_wal_and_journal_sidecars(self):
        for suffix in ("-wal", "-shm", "-journal"):
            with self.subTest(suffix=suffix):
                sidecar = Path(str(self.db) + suffix)
                sidecar.touch()
                with self.assertRaisesRegex(ValueError, "closed standalone"):
                    audit(self.db)
                sidecar.unlink()
