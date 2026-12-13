import contextlib
import io
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import public_privacy as guard


class PublicPrivacyTest(unittest.TestCase):
    def test_public_identifiers_and_fixture_paths_are_allowed(self):
        for text in ("RFC-123", "support@example.com", "/Users/example/repo", "/home/node/bin"):
            self.assertFalse(guard.violations("README.md", text))

    def test_private_tool_exemption_applies_only_to_the_exact_replay_field_and_reader(self):
        with (
            patch.object(guard, "PRIVATE_TOOL", guard.fingerprint("sampleclient")),
            patch.object(guard, "LEGACY_WIRE_FIELD", guard.fingerprint("sampleclient_capture")),
        ):
            reader = next(iter(guard.WIRE_READERS))
            self.assertFalse(guard.violations(reader, ".sampleclient_capture"))
            self.assertTrue(guard.violations(reader, ".sampleclient_other"))
            self.assertTrue(guard.violations("other.py", ".sampleclient_capture"))
            self.assertTrue(guard.violations("README.md", "SampleClient"))

    def test_workspace_is_detected_in_names_and_prose(self):
        with patch.object(guard, "PRIVATE_WORKSPACE", guard.fingerprint("sampleboard")):
            for text in (
                "sampleboard-nightly",
                "open Sample Board",
                "sample-board.db",
                "copy_sampleboard",
            ):
                self.assertTrue(guard.violations("README.md", text))

    def test_private_issue_prefix_is_case_insensitive(self):
        with patch.object(guard, "PRIVATE_TRACKER", guard.fingerprint("DEMO")):
            self.assertTrue(guard.violations("test.json", "demo-123"))

    def test_checks_the_index_and_prints_locations_without_leaking_values(self):
        previous = Path.cwd()
        with tempfile.TemporaryDirectory() as tmp:
            os.chdir(tmp)
            self.addCleanup(os.chdir, previous)
            subprocess.run(["git", "init", "-q"], check=True)
            path = Path("a file:\nname")
            path.write_text("%2F".join(("", "Users", "testperson", "repo")) + "\n")
            ignored = Path("local")
            ignored.write_text("user@" + "gmail.com")
            subprocess.run(["git", "add", "--", str(path)], check=True)
            path.write_text("working copy is clean")
            with contextlib.redirect_stderr(io.StringIO()) as output:
                self.assertEqual(1, guard.scan())
            self.assertIn("workstation home path", output.getvalue())
            self.assertNotIn("testperson", output.getvalue())
            self.assertNotIn("personal email address", output.getvalue())
            subprocess.run(["git", "add", "--", str(path), "local"], check=True)
            with contextlib.redirect_stderr(io.StringIO()) as output:
                self.assertEqual(1, guard.scan())
            self.assertIn("personal email address", output.getvalue())
            self.assertNotIn(ignored.read_text(), output.getvalue())
            os.chdir(previous)


if __name__ == "__main__":
    unittest.main()
