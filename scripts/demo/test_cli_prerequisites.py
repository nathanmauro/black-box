"""A minimal user PATH must produce an actionable error before a build or HTTP request."""

import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


class WrapperPrerequisitesTest(unittest.TestCase):
    def test_missing_python_never_starts_maven_or_fetches_diagnostics(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            scripts = root / "scripts"
            (scripts / "hooks").mkdir(parents=True)
            source = Path(__file__).resolve().parents[1]
            for name in ("blackbox", "hooks/recorder-curl.sh"):
                shutil.copy(source / name, scripts / name)
            (root / "pom.xml").write_text(
                "<project><artifactId>black-box</artifactId><version>1</version></project>"
            )
            (root / "target").mkdir()
            (root / "target/black-box-1.jar").touch()
            for tool in ("bash", "dirname"):
                (root / tool).symlink_to(shutil.which(tool))
            for tool in ("curl", "mvnw", "java"):
                program = root / tool
                program.write_text('#!/bin/sh\necho "$0" >> "$HOME/calls"\nexit 1\n')
                program.chmod(0o700)
            for args in (["init"], ["doctor", "--url=http://127.0.0.1:9955"]):
                with self.subTest(args=args):
                    result = subprocess.run(
                        [str(scripts / "blackbox"), *args],
                        env=dict(PATH=directory, HOME=directory),
                        cwd=root,
                        capture_output=True,
                        timeout=5,
                        text=True,
                    )
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn("python3", result.stderr)
                    self.assertFalse((root / "calls").exists())
