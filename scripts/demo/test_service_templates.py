"""Use only private directories and stand-ins for the service managers."""

import os
import plistlib
import shlex
import subprocess
import tempfile
import unittest
from pathlib import Path
from xml.sax.saxutils import escape

SCRIPTS = Path(__file__).resolve().parents[1]


class ServiceTemplatesTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="test services ")
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.arguments = self.home / "arguments"

    def record(self, name, command, expected):
        stub = self.home / name
        stub.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$HOME/arguments"\n')
        stub.chmod(0o700)
        argv = shlex.split(command.replace("$(id -u)", "501"))
        self.assertEqual(argv[0], name)
        args = [part.replace("$HOME", str(self.home)) for part in argv[1:]]
        subprocess.run([str(stub), *args], env={"HOME": str(self.home)}, check=True)
        self.assertEqual(self.arguments.read_text().splitlines(), expected)

    def test_mac_stops_and_removes_only_the_rendered_job(self):
        template = (SCRIPTS / "black-box.plist.template").read_text()
        data = str(self.home / "storage & history")
        jar = str(self.home / "program files/service.jar")
        for label in ("local.black-box", "fixture.previous"):
            settings = dict(
                LABEL=label,
                JAVA_BIN="/jdk/bin/java",
                JAR_PATH=jar,
                DB_PATH=data,
                WORKING_DIRECTORY=str(self.home),
                LOG_DIR=str(self.home),
                PORT="19837",
            )
            rendered = template
            for key, value in settings.items():
                rendered = rendered.replace("@" + key + "@", escape(value))
            plist = plistlib.loads(rendered.encode())
            self.assertEqual(plist["Label"], label)
            self.assertEqual(plist["Umask"], 0o077)
            self.assertEqual(plist["ProgramArguments"], ["/jdk/bin/java", "-jar", jar])
            env = plist["EnvironmentVariables"]
            self.assertEqual(env["SBA_DATASOURCE_URL"], "jdbc:sqlite:" + data)
            path = f"$HOME/Library/LaunchAgents/{label}.plist"
            for action in ("bootstrap", "bootout"):
                command = next(
                    line.strip()
                    for line in rendered.splitlines()
                    if line.strip().startswith("launchctl " + action)
                )
                self.record(
                    "launchctl", command, [action, "gui/501", path.replace("$HOME", str(self.home))]
                )
            self.assertIn(f'rm "{path}"', rendered)

    def test_linux_prepares_the_default_data_directory_and_removes_only_the_unit(self):
        template = (SCRIPTS / "black-box.service").read_text()
        lines = [line.strip("# ") for line in template.splitlines() if line.startswith("#")]
        self.assertIn("UMask=0077", template)
        start = next(
            line.split("=", 1)[1] for line in template.splitlines() if line.startswith("ExecStart=")
        )
        self.assertEqual(
            shlex.split(start.replace("/path/to/", "/two words/"))[-1].split("/")[1], "two words"
        )
        for path in (".config/systemd/user", ".local/share/black-box"):
            self.assertTrue(
                any(line.startswith("mkdir -p ") and f'"$HOME/{path}"' in line for line in lines),
                path,
            )
        for command in (
            "daemon-reload",
            "enable --now black-box.service",
            "disable --now black-box.service",
        ):
            example = "systemctl --user " + command
            self.assertIn(example, lines)
            self.record("systemctl", example, ["--user", *command.split()])
        self.assertIn('rm "$HOME/.config/systemd/user/black-box.service"', lines)
