"""Disposable LaunchAgent files and a fake launchd domain. No runtime or credentials."""

import plistlib
import tempfile
import unittest
from pathlib import Path
from subprocess import CompletedProcess
from unittest.mock import patch

import manage


class LaunchLabelsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name) / "home directory"
        self.agents = self.home / "Library/LaunchAgents"
        self.agents.mkdir(parents=True)
        self.loaded = set()
        self.changes = []
        for mock in (
            patch.object(Path, "home", return_value=self.home),
            patch.object(manage, "ROOT", self.home / "runtime"),
            patch.object(manage, "launchctl", side_effect=self.fake_launchctl),
            patch.object(manage, "probe", return_value=True),
            patch.object(manage, "load_config", return_value={"port": 9001}),
        ):
            mock.start()
            self.addCleanup(mock.stop)

    def fake_launchctl(self, action, target, *args):
        label = target.split("/")[-1]
        if action == "print":
            return CompletedProcess([], 0 if label in self.loaded else 113, "", "")
        if action == "bootstrap":
            label = plistlib.loads(Path(args[0]).read_bytes())["Label"]
            self.loaded.add(label)
        elif action == "bootout":
            self.loaded.discard(label)
        elif action != "kickstart":
            self.fail(action)
        self.changes.append((action, label))
        return CompletedProcess([], 0, "", "")

    def test_fresh_plists_and_targets_use_neutral_names(self):
        for component in ("gateway", "tunnel"):
            label = "local.blackbox-chatgpt." + component
            manage.install_plist(component)
            self.assertEqual(manage.plist_path(component), self.agents / (label + ".plist"))
            self.assertTrue(manage.target(component).endswith("/" + label))
            manage.start(component)
            self.assertIn(label, self.loaded)

    def test_update_keeps_each_legacy_label_even_across_bootout(self):
        for component in ("gateway", "tunnel"):
            label = "com.nathan.blackbox-chatgpt." + component
            self.loaded.add(label)
            path = self.agents / (label + ".plist")
            if component == "gateway":
                path.write_bytes(plistlib.dumps({"Label": label}))
            manage.stop(component)
            manage.install_plist(component)
            manage.start(component)
            self.assertEqual(plistlib.loads(path.read_bytes())["Label"], label)
            self.assertEqual(self.changes[-2:], [("bootout", label), ("bootstrap", label)])
            self.assertEqual(list(self.agents.glob("*." + component + ".plist")), [path])

    def test_stopped_legacy_install_starts_only_under_its_existing_label(self):
        label = "com.nathan.blackbox-chatgpt.gateway"
        (self.agents / (label + ".plist")).write_bytes(plistlib.dumps({"Label": label}))
        manage.install_plist("gateway")
        manage.start("gateway")
        manage.start("gateway")
        self.assertEqual(self.changes, [("bootstrap", label), ("kickstart", label)])

    def test_ambiguous_install_never_starts_another_service(self):
        self.loaded.update(
            ["com.nathan.blackbox-chatgpt.gateway", "local.blackbox-chatgpt.gateway"]
        )
        with self.assertRaises(RuntimeError):
            manage.install_plist("gateway")
        self.assertEqual(self.changes, [])
        self.assertEqual(list(self.agents.iterdir()), [])

    def test_other_name_loading_between_update_and_start_prevents_bootstrap(self):
        manage.install_plist("gateway")
        self.loaded.add("com.nathan.blackbox-chatgpt.gateway")
        with self.assertRaises(RuntimeError):
            manage.start("gateway")
        self.assertEqual(self.changes, [])

    def test_removal_finds_legacy_files_and_keeps_runtime_data(self):
        manage.ROOT.mkdir()
        marker = manage.ROOT / "fixture"
        marker.write_text("retain")
        for component in ("gateway", "tunnel"):
            label = "com.nathan.blackbox-chatgpt." + component
            self.loaded.add(label)
            (self.agents / (label + ".plist")).write_bytes(plistlib.dumps({"Label": label}))
        with patch.object(manage.sys, "argv", ["manage", "uninstall"]):
            self.assertEqual(manage.main(), 0)
        self.assertFalse(self.loaded)
        self.assertEqual(list(self.agents.iterdir()), [])
        self.assertEqual(marker.read_text(), "retain")

    def test_unknown_launchd_state_does_not_mean_missing(self):
        with patch.object(manage, "launchctl", return_value=CompletedProcess([], 1, "", "denied")):
            with self.assertRaises(RuntimeError):
                manage.install_plist("gateway")
        self.assertEqual(list(self.agents.iterdir()), [])


if __name__ == "__main__":
    unittest.main()
