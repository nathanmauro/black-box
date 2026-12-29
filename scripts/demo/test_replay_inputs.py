"""A replay and its log must never overwrite the database being replayed."""

import os
import shutil
import sqlite3
import subprocess
import tempfile
import unittest
from contextlib import closing
from pathlib import Path


class ReplayInputsTest(unittest.TestCase):
    def test_rejects_report_and_log_aliases_before_running_maven(self):
        with tempfile.TemporaryDirectory(prefix="replay files ") as tmp:
            root = Path(tmp)
            scripts = root / "scripts"
            scripts.mkdir()
            replay = shutil.copy(Path(__file__).parents[1] / "replay-open-loops.sh", scripts)
            wrapper = root / "mvnw"
            wrapper.write_text('#!/bin/sh\ntouch "$HOME/invoked"\n')
            wrapper.chmod(0o700)
            for variant in ("same", "log", "hardlink", "symlink", "sidecar", "linked-db"):
                with self.subTest(variant):
                    fixture = root / variant
                    fixture.mkdir()
                    db = fixture / "input.log"
                    with closing(sqlite3.connect(db)) as conn:
                        conn.execute("CREATE TABLE fixture(value)")
                    before = db.read_bytes()
                    report = fixture / "report"
                    if variant == "same":
                        report = db
                    elif variant == "log":
                        report = db.with_suffix("")
                    elif variant == "hardlink":
                        os.link(db, report)
                    elif variant == "symlink":
                        report.with_suffix(".log").symlink_to(db)
                    elif variant == "linked-db":
                        link = fixture / "link.db"
                        link.symlink_to(db.name)
                        db = link
                        report = fixture / "input.log-wal"
                        self.assertFalse(report.exists())
                    else:
                        report = fixture / "input.log-wal"
                    result = subprocess.run(
                        ["bash", replay, "--db", db, "--report", report],
                        cwd=root,
                        env=dict(HOME=tmp, PATH="/usr/bin:/bin"),
                        capture_output=True,
                        text=True,
                        timeout=5,
                    )
                    self.assertEqual(db.read_bytes(), before)
                    self.assertEqual(result.returncode, 2)
                    self.assertIn("database", result.stderr)
                    self.assertFalse((root / "invoked").exists())
