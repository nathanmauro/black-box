"""Exercise only a copy of the extractor, in a temporary checkout with synthetic SQLite rows."""

import json
import os
import shutil
import sqlite3
import subprocess
import tempfile
import unittest
from pathlib import Path


class PresenterFixturesTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.snapshots = self.root / "snapshots"
        self.snapshots.mkdir()
        source = Path(__file__).resolve().parents[1] / "extract-presenter-fixtures.sh"
        self.script = shutil.copy(source, self.root)
        self.output = self.root / "frontend/src/lib/presenters/__fixtures__"

    def extract(self, *paths):
        return subprocess.run(
            ["/bin/sh", self.script, *paths],
            cwd=self.root,
            env=dict(HOME=str(self.root), TMPDIR=str(self.snapshots), PATH=os.environ["PATH"]),
            text=True,
            capture_output=True,
            timeout=10,
        )

    def make_data(self, path):
        connection = sqlite3.connect(path)
        try:
            connection.execute(
                "CREATE TABLE agent_events(tool_name, event_type, tool_input_json, "
                "tool_output_json, observed_at)"
            )
            connection.execute(
                "INSERT INTO agent_events VALUES('Read','PostToolUse',?,'{}','2026-01-01')",
                (json.dumps({"path": "/synthetic/sample/fictional-document.txt"}),),
            )
            connection.commit()
        finally:
            connection.close()

    def test_never_assumes_a_database(self):
        self.make_data(self.root / "sba-agentic.db")
        result = self.extract()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Usage", result.stderr)
        self.assertFalse(self.output.exists())

    def test_failed_extraction_removes_snapshot_and_preserves_existing_fixtures(self):
        db = self.root / "empty.db"
        db.touch()
        self.output.mkdir(parents=True)
        fixture = self.output / "bash.json"
        fixture.write_text("kept")
        self.assertNotEqual(self.extract(db).returncode, 0)
        self.assertEqual(list(self.snapshots.iterdir()), [])
        self.assertEqual(fixture.read_text(), "kept")

    def test_literal_database_and_temp_paths(self):
        self.snapshots = self.root / "temp path's #1"
        self.snapshots.mkdir()
        db = self.root / "fixture ? # 100%.db"
        self.make_data(db)
        result = self.extract(db)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(list(self.snapshots.iterdir()), [])
        self.assertEqual(json.loads((self.output / "read.json").read_text())[0]["toolName"], "Read")
        self.assertEqual(json.loads((self.output / "edit.json").read_text()), [])
