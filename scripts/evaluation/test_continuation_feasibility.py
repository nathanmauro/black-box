import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from continuation_feasibility import audit


class PilotFeasibilityTest(unittest.TestCase):
    def test_counts_historical_and_later_exposure_without_content_disclosure(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            subprocess.run(["git", "init", "-q", str(repo)], check=True)

            def commit(at, body):
                (repo / "notes.txt").write_text(body, encoding="utf-8")
                stamp = f"{at} +0000"
                env = dict(
                    os.environ,
                    GIT_AUTHOR_NAME="Fixture",
                    GIT_COMMITTER_NAME="Fixture",
                    GIT_AUTHOR_EMAIL="fixture@example.invalid",
                    GIT_COMMITTER_EMAIL="fixture@example.invalid",
                    GIT_AUTHOR_DATE=stamp,
                    GIT_COMMITTER_DATE=stamp,
                )
                args = [
                    "git",
                    "-C",
                    str(repo),
                    "-c",
                    "core.hooksPath=/dev/null",
                    "-c",
                    "commit.gpgsign=false",
                ]
                subprocess.run(args + ["add", "notes.txt"], check=True)
                subprocess.run(args + ["commit", "-qm", "Fixture"], env=env, check=True)
                return subprocess.check_output(args + ["rev-parse", "HEAD"], text=True).strip()

            first = commit(1600000000, "early fact\n")
            second = commit(1700000000, "early fact\nlater fact\n")
            case = {
                "as_of": f"Historical cutoff and later evaluation commit {second}",
                "cutoff_epoch": 1650000000,
                "event_id": "synthetic-id",
                "shared_context": "EARLY FACT",
                "facts": [
                    {"expected": value, "evidence": f"{first}, {second}"}
                    for value in ["early fact", "later fact", "never tracked"]
                ],
            }
            result = audit({"manifest": {"tasks": [case]}}, [repo])
            self.assertEqual(result["worker_revisions_after_cutoff"], 1)
            self.assertEqual(result["facts_literal_in_shared_context"], 1)
            self.assertEqual(result["facts_literal_in_worker_tree"], 2)
            self.assertEqual(result["facts_literal_in_pre_cutoff_evidence_tree"], 1)
            self.assertEqual(result["facts_pre_cutoff_evidence_tree_checked"], 3)
            self.assertTrue(all(type(value) is int for value in result.values()))
            case["as_of"] = "unregistered"
            result = audit({"manifest": {"tasks": [case]}}, [repo])
            self.assertNotIn("resolved_worker_revisions", result)
            self.assertEqual(result["facts_literal_in_pre_cutoff_evidence_tree"], 1)
