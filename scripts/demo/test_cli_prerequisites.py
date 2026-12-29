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

    def test_init_resolves_the_hook_checkout_from_another_working_directory(self):
        source = Path(__file__).resolve().parents[1]
        with tempfile.TemporaryDirectory(prefix="new user ") as tmp:
            root = Path(tmp) / "black box"
            (root / "scripts").mkdir(parents=True)
            (root / "target").mkdir()
            (root / "target/black-box-1.jar").touch()
            (root / "pom.xml").write_text(
                "<project><artifactId>black-box</artifactId><version>1</version></project>"
            )
            wrapper = shutil.copy(source / "blackbox", root / "scripts")
            for name in ("bash", "dirname", "python3", "cat"):
                (Path(tmp) / name).symlink_to(shutil.which(name))
            java = Path(tmp) / "java"
            java.write_text('#!/bin/sh\nprintf "%s\\n" "$@"\n')
            java.chmod(0o700)

            def output(*args):
                return subprocess.check_output(
                    [wrapper, *args], env=dict(HOME=tmp, PATH=tmp), cwd=tmp, text=True, timeout=5
                ).splitlines()

            with self.subTest("default"):
                self.assertIn("--repo-root=" + str(root), output("init", "--dry-run"))
            with self.subTest("override"):
                found = output("init", "--repo-root=/explicit")
                self.assertEqual(
                    [a for a in found if a.startswith("--repo-root=")], ["--repo-root=/explicit"]
                )
            for command in ("handoff", "unaccounted", "rebuild-trimmed"):
                with self.subTest(command):
                    self.assertTrue(
                        any(line.strip().startswith(command + " ") for line in output("--help"))
                    )

    def test_status_bounds_the_connection_and_total_wait(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name in ("dirname", "tr", "bash"):
                (root / name).symlink_to(shutil.which(name))
            stub = root / "curl"
            stub.write_text('#!/bin/sh\nprintf "%s\\n" "$@"\n')
            stub.chmod(0o700)
            wrapper = Path(__file__).resolve().parents[1] / "blackbox"
            args = subprocess.check_output(
                [wrapper, "status", "--url=http://127.0.0.2:19837"],
                env=dict(HOME=directory, PATH=directory),
                text=True,
                timeout=5,
            ).splitlines()
            self.assertIn("--connect-timeout", args)
            self.assertIn("--max-time", args)
