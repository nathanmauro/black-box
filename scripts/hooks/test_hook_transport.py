"""Exercise the actual curl requests with a recorder and a proxy on disposable ports."""

import json
import os
import shutil
import subprocess
import tempfile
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
            requests.append((self.path, body, self.headers.get("X-From-Curlrc")))
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b'{"items":[]}')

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
        wrapper.write_text(
            '#!/bin/sh\nexec "$REAL_CURL" -q --connect-to "::$RECORDER" "$@"\n'
        )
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
    def test_literal_loopback_only(self):
        with routed_curl() as (env, recorder, proxy):
            for host, local in (
                ("127.0.0.2", True), ("127.42.255.0", True), ("LOCALHOST", True),
                ("[::1]", True), ("[0:0:0:0:0:0:0:1]", True), ("[0::0001]", True),
                ("127.0.0.2.invalid", False), ("127.0.0.256", False),
                ("localhost.invalid", False), ("shop.localhost", False), ("[::2]", False),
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
                            check=True, timeout=10,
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
            for host in ("localhost", "127.0.0.1"):
                env["SBA_AGENTIC_URL"] = f"http://{host}:{recorder[0]}"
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
                if body:
                    self.assertEqual(json.loads(body)["text"], "sample prompt")
                else:
                    self.assertIn("project=%2Fsample", path)
                    self.assertIn("includeSubfolders=true", path)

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
