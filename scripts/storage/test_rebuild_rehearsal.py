"""Rehearsal output names never confer permission to erase an existing file."""

import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


class RehearsalTest(unittest.TestCase):
    def test_preflight_preserves_all_existing_outputs_including_the_input(self):
        script = Path(__file__).resolve().parents[1] / "maintenance/rehearse_trimmed_rebuild.py"
        for name in ("full.db", "trim.db", "dedup.db"):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as directory:
                source = Path(directory, name)
                connection = sqlite3.connect(source)
                connection.execute("CREATE TABLE marker(value TEXT)")
                connection.close()
                previous = source.read_bytes()
                result = subprocess.run(
                    [sys.executable, "-I", str(script), str(source), directory, "1", "2"],
                    text=True,
                    capture_output=True,
                    timeout=5,
                )
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(list(Path(directory).iterdir()), [source])
                self.assertEqual(source.read_bytes(), previous)
                self.assertIn("already exists", result.stderr)

    def test_missing_zstd_explains_the_compressed_transcript_requirement(self):
        script = Path(__file__).resolve().parents[1] / "maintenance/rehearse_trimmed_rebuild.py"
        with tempfile.TemporaryDirectory() as directory:
            Path(directory, "sample.jsonl.zst").touch()
            result = subprocess.run(
                [
                    sys.executable, "-I", "-c",
                    "import runpy, sys; runpy.run_path(sys.argv[1])['TranscriptIndex']()._load('sample.jsonl')",
                    str(script),
                ],
                cwd=directory, env={"PATH": directory}, text=True, capture_output=True, timeout=5,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("zstd", result.stderr)
            self.assertNotIn("Traceback", result.stderr)

    def test_empty_range_creates_no_outputs(self):
        script = Path(__file__).resolve().parents[1] / "maintenance/rehearse_trimmed_rebuild.py"
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory, "copy.db")
            connection = sqlite3.connect(source)
            connection.execute("CREATE TABLE agent_sessions(id)")
            connection.execute(
                "CREATE TABLE agent_events(session_id, event_type, tool_name, text, metadata_json, "
                "tool_input_json, tool_output_json)"
            )
            connection.close()
            result = subprocess.run(
                [sys.executable, "-I", str(script), str(source), directory, "2", "3"],
                text=True, capture_output=True, timeout=5,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("No events", result.stderr)
            self.assertNotIn("Traceback", result.stderr)
            self.assertEqual(list(Path(directory).iterdir()), [source])

    def test_a_fresh_rehearsal_copies_only_the_slice_to_private_files(self):
        if sqlite3.sqlite_version_info < (3, 43, 0):
            self.skipTest("contentless-delete FTS5 tables require SQLite 3.43 or newer")
        script = Path(__file__).resolve().parents[1] / "maintenance/rehearse_trimmed_rebuild.py"
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory, "snapshot ?#%.db")
            connection = sqlite3.connect(source)
            connection.executescript("""
                CREATE TABLE agent_sessions(id);
                CREATE TABLE agent_events(session_id, event_type, tool_name, text, metadata_json,
                    tool_input_json, tool_output_json);
                INSERT INTO agent_sessions VALUES ('fixture');
                INSERT INTO agent_events VALUES ('fixture', 'Decision', NULL, 'Keep', '{}', NULL, NULL);
                INSERT INTO agent_events VALUES ('fixture', 'Decision', NULL, 'Later', '{}', NULL, NULL);
            """)
            connection.close()
            results = Path(directory, "results")
            result = subprocess.run(
                [sys.executable, "-I", str(script), str(source), str(results), "1", "1"],
                text=True, capture_output=True, timeout=5,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            for name in ("full.db", "trim.db", "dedup.db"):
                output = results / name
                self.assertEqual(output.stat().st_mode & 0o077, 0)
                copy = sqlite3.connect(output.as_uri() + "?mode=ro", uri=True)
                try:
                    self.assertEqual(copy.execute("SELECT text FROM agent_events").fetchall(), [("Keep",)])
                finally:
                    copy.close()
