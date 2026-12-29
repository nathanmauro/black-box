"""Exercise the actual curl requests with a recorder and a proxy on disposable ports."""

import json
import os
import shutil
import subprocess
import tempfile
import textwrap
import unittest
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from threading import Thread


@contextmanager
def listener():
    requests = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
            # BaseHTTPRequestHandler silently collapses a leading double slash in self.path.
            target = self.requestline.split()[1]
            requests.append((target, body, self.headers.get("X-From-Curlrc")))
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b'{"status":"ok","items":[]}')

        do_POST = do_GET

        def do_CONNECT(self):
            # --connect-to asks HTTP proxies for a tunnel. Record it without forwarding.
            requests.append((self.path, b"", None))
            self.send_error(403)

        def log_message(self, *args):
            pass

    with HTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, args=(0.02,))
        thread.start()
        try:
            yield server.server_port, requests
        finally:
            server.shutdown()
            thread.join()


@contextmanager
def routed_curl():
    # Some machines have only 127.0.0.1 assigned. Keep curl's own proxy decision
    # but deliver direct connections for every test host to the disposable recorder.
    with tempfile.TemporaryDirectory() as home, listener() as recorder, listener() as proxy:
        wrapper = Path(home, "curl")
        wrapper.write_text('#!/bin/sh\nexec "$REAL_CURL" -q --connect-to "::$RECORDER" "$@"\n')
        wrapper.chmod(0o700)
        env = {
            "HOME": home,
            "REAL_CURL": shutil.which("curl"),
            "RECORDER": f"127.0.0.1:{recorder[0]}",
            "PATH": home + os.pathsep + os.environ["PATH"],
            "http_proxy": f"http://127.0.0.1:{proxy[0]}",
            "SBA_RECALL_LOG": "off",
        }
        yield env, recorder, proxy


class HookTransportTest(unittest.TestCase):
    def test_linked_hooks_find_the_helper_and_standalone_copies_still_send(self):
        with routed_curl() as (env, recorder, proxy):
            home = Path(env["HOME"])
            log = home / "recall.log"
            env["SBA_RECALL_LOG"] = str(log)
            for mode, host in (("links", "127.0.0.2"), ("copies", "127.0.0.1")):
                directory = home / mode
                directory.mkdir()
                env["SBA_AGENTIC_URL"] = f"http://{host}:{recorder[0]}"
                for name in ("sba-agent-hook.sh", "sba-recall-hook.sh"):
                    original = Path(__file__).resolve().with_name(name)
                    installed = directory / name
                    if mode == "links":
                        middle = directory / ("link-" + name)
                        middle.symlink_to(original)
                        installed.symlink_to(middle.name)
                    else:
                        shutil.copy(original, installed)
                    subprocess.run(
                        ["bash", str(installed)],
                        env=env,
                        input=b'{"session_id":"fixture","cwd":"/sample","prompt":"sample prompt"}',
                        check=True,
                        timeout=10,
                    )
                self.assertEqual(proxy[1], [])
                self.assertEqual(len(recorder[1]), 2)
                self.assertTrue(recorder[1][0][0].startswith("/api/events"))
                self.assertTrue(recorder[1][1][0].startswith("/api/recall"))
                recorder[1].clear()
            outcomes = [row.split("\t")[2] for row in log.read_text().splitlines()]
            self.assertEqual(outcomes, ["empty", "missing-helper:empty"])

    def test_standalone_hooks_keep_the_same_loopback_policy(self):
        directory = Path(__file__).resolve().parent
        helper = (directory / "recorder-curl.sh").read_text().split("\n", 1)[1]
        with routed_curl() as (env, recorder, proxy):
            for name in ("sba-agent-hook.sh", "sba-recall-hook.sh"):
                hook = Path(env["HOME"]) / name
                shutil.copy(directory / name, hook)
                for host, local in (("127.0.0.2", True), ("[0::1]", True), ("127.0.0.2.invalid", False)):
                    with self.subTest(script=name, host=host):
                        recorder[1].clear()
                        proxy[1].clear()
                        env["SBA_AGENTIC_URL"] = f"http://{host}:{recorder[0]}"
                        subprocess.run(
                            ["bash", str(hook)],
                            env=env,
                            input=b'{"session_id":"fixture","cwd":"/sample","prompt":"sample prompt"}',
                            check=True,
                            timeout=10,
                        )
                        self.assertEqual(len(proxy[1]), 0 if local else 1)
                        self.assertEqual(len(recorder[1]), 1 if local else 0)
                with self.subTest(script=name, helper="same rules"):
                    self.assertIn(textwrap.indent(helper, "    "), hook.read_text())

    def test_literal_loopback_only(self):
        with routed_curl() as (env, recorder, proxy):
            for host, local in (
                ("127.0.0.2", True),
                ("127.42.255.0", True),
                ("LOCALHOST", True),
                ("[::1]", True),
                ("[0:0:0:0:0:0:0:1]", True),
                ("[0::0001]", True),
                ("127.0.0.2.invalid", False),
                ("127.0.0.256", False),
                ("localhost.invalid", False),
                ("shop.localhost", False),
                ("[::2]", False),
            ):
                with self.subTest(host=host):
                    recorder[1].clear()
                    proxy[1].clear()
                    env["SBA_AGENTIC_URL"] = f"http://{host}:{recorder[0]}"
                    for script in ("sba-agent-hook.sh", "sba-recall-hook.sh"):
                        subprocess.run(
                            ["bash", str(Path(__file__).with_name(script))],
                            env=env,
                            input=b'{"session_id":"fixture","cwd":"/sample","prompt":"sample prompt"}',
                            check=True,
                            timeout=10,
                        )
                    self.assertEqual(len(proxy[1]), 0 if local else 2)
                    self.assertEqual(len(recorder[1]), 2 if local else 0)

    def test_local_capture_and_recall_stay_direct_and_ignore_curl_defaults(self):
        with tempfile.TemporaryDirectory() as home, listener() as recorder, listener() as proxy:
            Path(home, ".curlrc").write_text('header = "X-From-Curlrc: unexpected"\n')
            env = {
                "HOME": home,
                "PATH": os.environ["PATH"],
                "http_proxy": f"http://127.0.0.1:{proxy[0]}",
                "SBA_RECALL_LOG": "off",
            }
            for host, suffix in (("localhost", ""), ("127.0.0.1", "/")):
                env["SBA_AGENTIC_URL"] = f"http://{host}:{recorder[0]}{suffix}"
                for script in ("sba-agent-hook.sh", "sba-recall-hook.sh"):
                    subprocess.run(
                        ["bash", str(Path(__file__).with_name(script))],
                        env=env,
                        input=b'{"session_id":"fixture","cwd":"/sample","prompt":"sample prompt"}',
                        check=True,
                        timeout=10,
                    )

            self.assertEqual(proxy[1], [])
            self.assertEqual(len(recorder[1]), 4)
            for path, body, header in recorder[1]:
                self.assertIsNone(header)
                self.assertTrue(path.startswith("/api/"), path)
                if body:
                    self.assertEqual(json.loads(body)["text"], "sample prompt")
                else:
                    self.assertIn("project=%2Fsample", path)
                    self.assertIn("includeSubfolders=true", path)

    def test_status_and_doctor_route_the_selected_recorder(self):
        command = str(Path(__file__).parents[1] / "blackbox")
        with routed_curl() as (env, recorder, proxy):
            for host, settings, direct in (
                ("127.0.0.1", {}, True),
                ("127.2.3.4", {}, True),
                ("[0::1]", {}, True),
                ("localhost", {}, True),
                ("shop.localhost", {}, False),
                ("127.0.0.1.invalid", {}, False),
                ("box.invalid", {"NO_PROXY": "*"}, True),
                ("box.invalid", {"no_proxy": "*"}, True),
                ("box.invalid", {"no_proxy": "", "NO_PROXY": "*"}, True),
                ("box.invalid", {"no_proxy": "", "NO_PROXY": "box.invalid"}, True),
                ("box.invalid", {"no_proxy": "other.invalid", "NO_PROXY": "*"}, False),
                ("box.invalid", {}, False),
            ):
                for name in ("status", "doctor"):
                    with self.subTest(name=name, host=host, settings=settings):
                        recorder[1].clear()
                        proxy[1].clear()
                        result = subprocess.run(
                            ["bash", command, name, f"--url=http://{host}:{recorder[0]}"],
                            env={**env, **settings},
                            capture_output=True,
                            timeout=20,
                        )
                        self.assertEqual(len(proxy[1]), 0 if direct else 1)
                        self.assertEqual(len(recorder[1]), 1 if direct else 0)
                        if direct:
                            self.assertEqual(result.returncode, 0, result.stderr)
                            self.assertEqual(json.loads(result.stdout)["status"], "ok")

    def test_a_star_still_switches_every_proxy_off(self):
        # curl knows the star only as the whole value, not as one entry of a list.
        with tempfile.TemporaryDirectory() as home, listener() as proxy:
            env = {
                "HOME": home,
                "PATH": os.environ["PATH"],
                "http_proxy": f"http://127.0.0.1:{proxy[0]}",
                "SBA_AGENTIC_URL": "http://box.invalid",
                "SBA_RECALL_LOG": "off",
            }
            # Like curl, an empty no_proxy counts as not set and leaves the choice to NO_PROXY.
            for direct, arrived in (
                ({"NO_PROXY": "*"}, 0),
                ({"no_proxy": "*"}, 0),
                ({"no_proxy": "", "NO_PROXY": "*"}, 0),
                ({"no_proxy": "", "NO_PROXY": "box.invalid"}, 0),
                ({"NO_PROXY": ""}, 2),
            ):
                with self.subTest(direct=direct):
                    proxy[1].clear()
                    for script in ("sba-agent-hook.sh", "sba-recall-hook.sh"):
                        subprocess.run(
                            ["bash", str(Path(__file__).with_name(script))],
                            env={**env, **direct},
                            input=b'{"session_id":"fixture","cwd":"/sample","prompt":"sample prompt"}',
                            check=True,
                            timeout=10,
                        )
                    self.assertEqual(len(proxy[1]), arrived)


if __name__ == "__main__":
    unittest.main()
