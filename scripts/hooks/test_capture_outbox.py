#!/usr/bin/env python3
"""Disposable filesystem/process/HTTP verification; never uses the real queue or service."""

import contextlib
import fcntl
import importlib.util
import io
import json
import os
import shutil
import signal
import socket
import sqlite3
import ssl
import stat
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
PROGRAM = HERE / "capture_outbox.py"
HOOK = HERE / "sba-agent-hook.sh"
spec = importlib.util.spec_from_file_location("capture_outbox", PROGRAM)
outbox = importlib.util.module_from_spec(spec)
spec.loader.exec_module(outbox)


# Python 3.12 added Connection.setconfig, which a file that is not a database needs to be reset.
RESETS_NON_DATABASE = hasattr(sqlite3.Connection, "setconfig") and hasattr(
    sqlite3, "SQLITE_DBCONFIG_RESET_DATABASE"
)
WRITE_PROBE = (
    "import sqlite3, sys\n"
    "other = sqlite3.connect(sys.argv[1], timeout=0, isolation_level=None)\n"
    "try:\n"
    "    other.execute('BEGIN IMMEDIATE')\n"
    "except sqlite3.OperationalError:\n"
    "    sys.exit(3)\n"
)


def other_process_can_write(database):
    return subprocess.run([sys.executable, "-c", WRITE_PROBE, str(database)], timeout=10).returncode == 0


def break_freelist(database):
    """The live incident's damage: a freelist SQLite rejects while every row still reads."""
    with open(database, "r+b") as handle:
        handle.seek(32)
        handle.write((0x7FFFFF00).to_bytes(4, "big") + (1).to_bytes(4, "big"))


def event(client="fixture", text="Recover this result"):
    return {"source": "codex", "clientSessionId": client, "eventType": "Observation", "text": text}


class Recorder(ThreadingHTTPServer):
    daemon_threads = True
    block_on_close = False

    def __init__(self, port=0, tls_context=None):
        super().__init__(("127.0.0.1", port), Handler)
        self.origin = "http://127.0.0.1:" + str(self.server_port)
        if tls_context:
            self.socket = tls_context.wrap_socket(self.socket, server_side=True)
            self.origin = "https://localhost:" + str(self.server_port)
        self.lock = threading.Lock()
        self.received = []
        self.auth_headers = []
        self.committed = {}
        self.mode = "ok"
        self.code = 200
        self.ack_mutator = None
        self.entered = threading.Event()
        self.partial = threading.Event()
        self.ack_sent = threading.Event()
        self.release = threading.Event()
        self.thread = threading.Thread(
            target=self.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True
        )
        self.thread.start()

    def close(self):
        self.release.set()
        self.shutdown()
        self.server_close()
        self.thread.join(2)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, unused_format, *unused_args):
        pass

    def do_POST(self):
        try:
            raw = self.rfile.read(int(self.headers["Content-Length"]))
            body = json.loads(raw)
            with self.server.lock:
                self.server.received.append((self.path, raw))
                self.server.auth_headers.append(self.headers.get("Authorization"))
                capture = body["captureId"]
                replayed = capture in self.server.committed
                if not replayed:
                    self.server.committed[capture] = (raw, str(uuid.uuid4()), str(uuid.uuid4()))
                original, event_id, session_id = self.server.committed[capture]
            self.server.entered.set()
            if original != raw:
                self.send_response(409)
                self.end_headers()
                return
            mode = self.server.mode
            if mode == "drop":
                self.close_connection = True
                self.connection.shutdown(socket.SHUT_RDWR)
                return
            if mode == "hold":
                self.server.release.wait(8)
            ack = {
                "captureId": capture,
                "eventId": event_id,
                "sessionId": session_id,
                "replayed": replayed,
            }
            if self.server.ack_mutator:
                ack = self.server.ack_mutator(ack)
            data = ack if isinstance(ack, bytes) else json.dumps(ack).encode()
            self.send_response(self.server.code)
            if mode == "redirect":
                self.send_header("Location", self.server.redirect_to)
            self.send_header("Content-Length", str(len(data) if mode != "oversize" else 5000))
            self.end_headers()
            if mode == "partial":
                self.wfile.write(data[: len(data) // 2])
                self.wfile.flush()
                self.server.partial.set()
                self.server.release.wait(8)
                self.wfile.write(data[len(data) // 2 :])
            elif mode == "drip":
                for byte in data:
                    self.wfile.write(bytes((byte,)))
                    self.wfile.flush()
                    time.sleep(0.05)
            else:
                self.wfile.write(data)
            self.wfile.flush()
            self.server.ack_sent.set()
        except (OSError, ValueError):
            pass


class OutboxTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name).resolve()
        self.directory = self.root / "outbox"
        self.servers = []

    def tearDown(self):
        for server in self.servers:
            server.close()
        self.temporary.cleanup()

    def server(self, port=0):
        recorder = Recorder(port)
        self.servers.append(recorder)
        return recorder

    def env(self, origin="http://127.0.0.1:1", directory=None):
        env = dict(os.environ)
        env.pop("SBA_AGENT_SOURCE", None)
        env.pop("SBA_CAPTURE_HTTPS_ORIGIN", None)
        env.update(
            SBA_CAPTURE_DURABLE="1",
            SBA_CAPTURE_OUTBOX_DIR=str(directory or self.directory),
            SBA_AGENTIC_URL=origin,
        )
        return env

    def cli(
        self,
        command,
        payload=None,
        origin="http://127.0.0.1:1",
        extra=(),
        directory=None,
        env_extra=None,
    ):
        env = self.env(origin, directory)
        if env_extra:
            env.update(env_extra)
        data = json.dumps(payload).encode() if payload is not None else None
        return subprocess.run(
            [sys.executable, str(PROGRAM), command, *extra],
            input=data,
            capture_output=True,
            env=env,
            timeout=7,
        )

    def hook(self, payload, origin="http://127.0.0.1:1", source="codex", extra_env=None):
        env = self.env(origin)
        if extra_env:
            env.update(extra_env)
        data = json.dumps(payload) if not isinstance(payload, str) else payload
        return subprocess.run(
            [str(HOOK), source], input=data, text=True, capture_output=True, env=env, timeout=7
        )

    def connection(self, *, autocommit=False):
        path = self.directory / outbox.DB_NAME
        if autocommit:
            return contextlib.closing(sqlite3.connect(str(path), isolation_level=None))
        return contextlib.closing(sqlite3.connect(str(path)))

    def rows(self):
        with self.connection() as database:
            database.row_factory = sqlite3.Row
            return [dict(row) for row in database.execute("SELECT * FROM captures ORDER BY id")]

    def seed(self, origin, payload=None):
        queue = outbox.Queue(self.directory)
        try:
            return queue.enqueue(origin, outbox.sanitize_event(payload or event()))
        finally:
            queue.close()

    def start_drain(self, origin):
        return subprocess.Popen(
            [sys.executable, str(PROGRAM), "drain"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=self.env(origin),
            start_new_session=True,
        )

    def kill(self, process):
        os.killpg(process.pid, signal.SIGKILL)
        process.communicate(timeout=3)

    def test_outage_is_queued_by_actual_opted_in_hook(self):
        result = self.hook(
            {
                "session_id": "fixture",
                "hook_event_name": "Stop",
                "last_assistant_message": "Recover this result",
            }
        )
        self.assertEqual(result.returncode, 0)
        rows = self.rows()
        self.assertEqual(len(rows), 1)
        stored = json.loads(rows[0]["event_bytes"])
        self.assertEqual(stored["role"], "assistant")
        self.assertEqual(stored["text"], "Recover this result")
        self.assertEqual(stored["metadata"], {})
        self.assertTrue(outbox.canonical_uuid(rows[0]["capture_id"]))
        self.assertNotIn("sanitizerVersion", stored)
        self.assertEqual(rows[0]["sanitizer_version"], 1)

    def test_self_mcp_responses_never_open_an_outbox_or_contact_the_recorder(self):
        server = self.server()
        cases = [
            ("claude", {"tool_name": "mcp__sba-agentic__captureDecision"}),
            ("codex", {"toolName": "mcp__sba_agentic__recallContext"}),
            ("codex", {"tool_name": "mcp__codex_apps__black_box_context__fetch_record"}),
            ("claude", {"tool_name": "mcp__black-box__searchContext"}),
            (
                "antigravity",
                {
                    "tool_name": "call_mcp_tool",
                    "tool_input": {
                        "ServerName": "sba_agentic",
                        "ToolName": "captureEvidence",
                        "Arguments": {},
                    },
                },
            ),
            (
                "antigravity",
                {
                    "toolCall": {
                        "name": "call_mcp_tool",
                        "args": {
                            "ServerName": "sba-agentic",
                            "ToolName": "recallContext",
                            "Arguments": {},
                        },
                    }
                },
            ),
        ]

        def run(case):
            durable, kind, (source, fields) = case
            return self.hook(
                {
                    "session_id": "self-response",
                    "hook_event_name": kind,
                    "result": "fixture-only response",
                    **fields,
                },
                server.origin,
                source,
                {"SBA_CAPTURE_DURABLE": durable},
            )

        with ThreadPoolExecutor(max_workers=4) as workers:
            deliveries = [
                (durable, kind, case)
                for durable in ("0", "1")
                for kind in ("post-tool-use", "post_tool_use_failure")
                for case in cases
            ]
            for result in workers.map(run, deliveries):
                self.assertEqual(result.returncode, 0)
                self.assertEqual(result.stderr, "")
        self.assertEqual(server.received, [])
        self.assertFalse(self.directory.exists())

    def test_self_mcp_filter_preserves_neighboring_tools_and_deliberate_repetitions(self):
        server = self.server()
        cases = [
            ("PostToolUse", {"tool_name": "mcp__black-box-mirror__recallContext"}),
            ("PostToolUse", {"tool_name": "mcp__other__recallContext"}),
            ("PostToolUseFailure", {"tool_name": "mcp__other__recallContext"}),
            (
                "PostToolUse",
                {"tool_name": "Bash", "tool_input": {"command": "mcp__sba-agentic__recallContext"}},
            ),
            (
                "PostToolUse",
                {
                    "toolCall": {
                        "name": "call_mcp_tool",
                        "args": {
                            "ServerName": "other",
                            "ToolName": "recallContext",
                            "Arguments": {"ServerName": "sba-agentic"},
                        },
                    }
                },
            ),
            (
                "PostToolUse",
                {"tool_name": "Edit", "toolCall": {"name": "mcp__sba-agentic__recallContext"}},
            ),
            ("PreToolUse", {"tool_name": "mcp__sba_agentic__captureDecision"}),
            ("Stop", {"tool_name": "mcp__sba-agentic__recallContext"}),
        ]
        for kind, fields in cases:
            result = self.hook(
                {"session_id": "fixture", "hook_event_name": kind, **fields},
                server.origin,
                "antigravity",
            )
            self.assertEqual(result.returncode, 0)
        for _ in range(2):
            self.hook(
                {
                    "session_id": "fixture",
                    "hook_event_name": "Observation",
                    "prompt": "same intentional capture",
                },
                server.origin,
            )
        events = [json.loads(raw)["event"] for _, raw in server.received]
        self.assertEqual(
            [e["eventType"] for e in events], [kind for kind, _ in cases] + ["Observation"] * 2
        )
        self.assertEqual(len(server.committed), len(events))

    def test_raw_hook_jq_input_never_uses_a_regular_temporary_file(self):
        real_jq = shutil.which("jq")
        wrapper = self.root / "bin"
        wrapper.mkdir()
        audit = self.root / "stdin-types"
        executable = wrapper / "jq"
        executable.write_text(
            "#!" + sys.executable + "\n"
            "import os, stat\n"
            "with open(os.environ['JQ_STDIN_AUDIT'], 'a') as log:\n"
            "    log.write(str(stat.S_ISREG(os.fstat(0).st_mode)) + '\\n')\n"
            "os.execv("
            + repr(real_jq)
            + ", ["
            + repr(real_jq)
            + "] + __import__('sys').argv[1:])\n"
        )
        executable.chmod(0o700)
        result = self.hook(
            {"session_id": "pipe-proof", "prompt": "password=syntheticsecret " + "x" * 78000},
            extra_env={
                "PATH": str(wrapper) + os.pathsep + os.environ["PATH"],
                "JQ_STDIN_AUDIT": str(audit),
            },
        )
        self.assertEqual(result.returncode, 0)
        kinds = audit.read_text().splitlines()
        self.assertGreater(len(kinds), 0)
        self.assertNotIn("True", kinds)
        self.assertEqual(len(self.rows()), 1)

    def test_an_object_under_an_identity_name_is_content_and_the_capture_is_kept(self):
        # An image block is {"type": "image", "source": {...}}: that "source" is not an identity.
        image = {"type": "base64", "data": "aGk=", "note": "password=synthetic-value"}
        output = [{"type": "image", "source": image}]
        stored = json.loads(outbox.sanitize_event({**event(), "toolOutput": output}))
        source = stored["toolOutput"][0]["source"]
        self.assertEqual(source["data"], "aGk=")
        self.assertNotIn("synthetic-value", source["note"])

        with self.assertRaisesRegex(outbox.OutboxError, "unsafe_identity"):
            outbox.sanitize_event({**event(), "toolOutput": {"source": "password=synthetic-value"}})
        with self.assertRaisesRegex(outbox.OutboxError, "invalid_capture"):
            outbox.sanitize_event({**event(), "source": {"type": "base64"}})

    def test_long_object_keys_are_clipped_and_the_capture_is_kept(self):
        # A question tool keys its answers by the whole question text, which is often past 256
        # characters. Rejecting that key used to drop the entire capture.
        shared = "Which one should run first? " + "context " * 60
        answers = {shared + "A": "yes", shared + "B": "no", "short": "kept"}
        stored = json.loads(outbox.sanitize_event({**event(), "toolOutput": {"answers": answers}}))
        kept = stored["toolOutput"]["answers"]
        self.assertEqual(sorted(kept.values()), ["kept", "no", "yes"])
        self.assertEqual(kept["short"], "kept")
        for key in kept:
            self.assertLessEqual(len(key), 256)
        long_keys = [key for key in kept if key != "short"]
        self.assertTrue(all(key.startswith("Which one should run first?") for key in long_keys))

    def test_a_long_object_key_is_still_checked_for_secrets_before_it_is_clipped(self):
        provider = "sk-" + "x" * 24
        output = {
            "q " * 200 + "password": "synthetic-value",
            "q " * 118 + provider + " tail" * 40: "plain",
        }
        stored = outbox.sanitize_event({**event(), "toolOutput": output}).decode("utf-8")
        self.assertNotIn("synthetic-value", stored)
        self.assertNotIn("sk-x", stored)

    def test_secret_json_member_names_are_sanitized_in_every_branch(self):
        secret = "sk-proj-" + "syntheticcredential" * 3
        payload = event()
        payload["toolInput"] = {"password " + secret: "another-secret", secret: "ordinary"}
        result = self.cli("enqueue", payload)
        self.assertEqual(result.returncode, 0)
        self.assertFalse(
            secret.encode() in (self.directory / outbox.DB_NAME).read_bytes(),
            "Secret in database bytes",
        )
        self.assertNotIn(secret.encode(), self.rows()[0]["event_bytes"])

    def test_entire_hook_is_bounded_when_input_never_finishes(self):
        started = time.monotonic()
        process = subprocess.Popen(
            [str(HOOK), "codex"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=self.env(),
            start_new_session=True,
        )
        try:
            process.stdin.write(b'{"session_id":"unfinished"')
            process.stdin.flush()
            process.wait(timeout=4.5)
            self.assertEqual(process.returncode, 0)
            self.assertLess(time.monotonic() - started, 4.5)
            self.assertFalse(self.directory.exists())
        finally:
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGKILL)
            process.communicate(timeout=3)

    def test_large_actual_hook_normalization_and_delivery_share_one_deadline(self):
        server = self.server()
        server.mode = "hold"
        started = time.monotonic()
        result = self.hook(
            {"session_id": "large-deadline", "prompt": "password=syntheticsecret " + "x" * 900000},
            server.origin,
        )
        elapsed = time.monotonic() - started
        self.assertEqual(result.returncode, 0)
        self.assertGreater(elapsed, 2.5)
        self.assertLess(elapsed, 4.5)
        self.assertTrue(server.entered.is_set())
        self.assertEqual(len(self.rows()), 1)
        self.assertFalse(b"syntheticsecret" in self.rows()[0]["event_bytes"])
        server.release.set()
        server.mode = "ok"
        self.cli("drain", origin=server.origin)
        self.assertEqual(self.rows(), [])
        self.assertEqual(len(server.committed), 1)

    def test_hook_supervisor_signals_fail_soft_and_preserve_accepted_rows(self):
        for signum in (signal.SIGTERM, signal.SIGINT):
            with self.subTest(signal=signum):
                server = self.server()
                server.mode = "hold"
                process = subprocess.Popen(
                    [str(HOOK), "codex"],
                    stdin=subprocess.PIPE,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    env=self.env(server.origin),
                    start_new_session=True,
                )
                process.stdin.write(
                    json.dumps({"session_id": "signal", "prompt": "Keep this"}).encode()
                )
                process.stdin.close()
                process.stdin = None
                try:
                    self.assertTrue(server.entered.wait(2))
                    process.send_signal(signum)
                    process.communicate(timeout=2)
                    self.assertEqual(process.returncode, 0)
                    self.assertEqual(len(self.rows()), 1)
                finally:
                    if process.poll() is None:
                        self.kill(process)
                server.release.set()
                server.mode = "ok"
                self.cli("drain", origin=server.origin)
                self.assertEqual(self.rows(), [])
                self.assertEqual(len(server.committed), 1)

    def test_actual_hook_outage_recovery_reuses_identity_bytes_and_time(self):
        with socket.socket() as bound:
            bound.bind(("127.0.0.1", 0))
            port = bound.getsockname()[1]
        origin = "http://127.0.0.1:" + str(port)
        self.hook(
            {
                "session_id": "parent",
                "hook_event_name": "SubagentStop",
                "agent_id": "child",
                "agent_type": "Explore",
                "last_assistant_message": "Done\n\n",
            },
            origin,
        )
        before = self.rows()[0]
        stored = json.loads(before["event_bytes"])
        self.assertEqual(stored["clientSessionId"], "parent:child")
        self.assertEqual(
            stored["metadata"],
            {"agentId": "child", "agentType": "Explore", "parentClientSessionId": "parent"},
        )
        self.assertEqual(stored["text"], "Done")
        server = self.server(port)
        self.cli("drain", origin=origin)
        self.assertEqual(self.rows(), [])
        path, raw = server.received[0]
        self.assertEqual(path, "/api/events/idempotent")
        delivered = json.loads(raw)
        self.assertEqual(delivered["captureId"], before["capture_id"])
        self.assertEqual(delivered["event"], stored)
        self.assertIn(before["event_bytes"], raw)

    def test_cli_preserves_all_canonical_utc_fractional_precisions(self):
        for precision in range(10):
            with self.subTest(precision=precision):
                fraction = "." + "123456789"[:precision] if precision else ""
                observed = "2026-10-03T12:00:00" + fraction + "Z"
                payload = event("precision-" + str(precision))
                payload["observedAt"] = observed
                result = self.cli("enqueue", payload)
                self.assertEqual(result.returncode, 0)
                self.assertEqual(result.stderr, b"")
                row = self.rows()[-1]
                self.assertEqual(json.loads(row["event_bytes"])["observedAt"], observed)
                self.assertTrue(outbox.canonical_uuid(row["capture_id"]))
                self.assertEqual(row["sanitizer_version"], 1)
        rows = self.rows()
        self.assertEqual(len(rows), 10)
        self.assertEqual(len({row["capture_id"] for row in rows}), 10)

    def test_invalid_or_unsupported_utc_instants_are_refused_before_queue_creation(self):
        invalid = (
            "2026-02-30T12:00:00.123456789Z",
            "2025-02-29T12:00:00.1Z",
            "0000-10-03T12:00:00.1Z",
            "2026-13-03T12:00:00.1Z",
            "2026-10-03T24:00:00.1Z",
            "2026-10-03T12:60:00.1Z",
            "2026-10-03T12:00:60.1Z",
            "2026-10-03T12:00:00.1234567890Z",
            "2026-10-03T12:00:00.Z",
            "2026-10-03T12:00:00.123456789junkZ",
            "2026-10-03T12:00:00.1junkZ",
            "2026-10-03T12:00:00.123+00:00Z",
            "2026-10-03T12:00:00.123456789\nZ",
            "2026-10-03T12:00:00.123456789\rZ",
            "2026-10-03T12:00:00.123456789\r\nZ",
            "2026-10-03T12:00:00.123456789.12Z",
            "2026-10-03T12:00:00.１２３Z",
            "2026-10-03T12:00:00.123456789",
            "2026-10-03T12:00:00.123456",
        )
        for index, observed in enumerate(invalid):
            with self.subTest(observed=observed):
                directory = self.root / ("invalid-instant-" + str(index))
                payload = event()
                payload["observedAt"] = observed
                result = self.cli("enqueue", payload, directory=directory)
                self.assertEqual(result.returncode, 0)
                self.assertIn(b"invalid_capture", result.stderr)
                self.assertFalse(directory.exists())

    def test_existing_legacy_zoned_timestamp_formats_remain_byte_identical(self):
        for observed in (
            "2026-10-03T12:00:00+02:30",
            "2026-10-03T12:00:00.123-04:00",
            "2026-10-03 12:00:00.123456+00:00",
            "2026-10-03T12:00:00+00:00:30",
        ):
            with self.subTest(observed=observed):
                payload = event()
                payload["observedAt"] = observed
                result = self.cli("enqueue", payload)
                self.assertEqual(result.returncode, 0)
                self.assertEqual(result.stderr, b"")
                self.assertEqual(json.loads(self.rows()[-1]["event_bytes"])["observedAt"], observed)

    def test_alarm_cannot_interrupt_the_deadline_diagnostic(self):
        # The SQLite deadline can expire just before the process timer fires.
        def write_diagnostic(*args, **kwargs):
            if signal.getitimer(signal.ITIMER_REAL)[0] > 0:
                signal.raise_signal(signal.SIGALRM)
            print(*args, **kwargs)

        with (
            patch.object(outbox.Queue, "drain", side_effect=outbox.OutboxError("deadline")),
            patch.object(outbox, "print", write_diagnostic, create=True),
        ):
            _, errors, _ = self.https_command("enqueue", "https://example.invalid")

        self.assertEqual(errors, "Black Box outbox: deadline.\n")
        self.assertEqual(len(self.rows()), 1)

    def test_nanosecond_outage_and_lost_ack_retry_keep_identity_bytes_and_time(self):
        observed = "2026-10-03T12:00:00.123456789Z"
        payload = event("nanosecond-replay")
        payload["observedAt"] = observed
        with socket.socket() as unavailable:
            unavailable.bind(("127.0.0.1", 0))
            port = unavailable.getsockname()[1]
            origin = "http://127.0.0.1:" + str(port)
            result = self.cli("enqueue", payload, origin)
            self.assertEqual(result.returncode, 0, result.stderr)
        before = self.rows()[0]
        server = self.server(port)
        server.mode = "drop"
        self.cli("drain", origin=origin)
        retained = self.rows()[0]
        for field in ("capture_id", "event_bytes", "created_at", "sanitizer_version"):
            self.assertEqual(retained[field], before[field])
        self.assertEqual(json.loads(retained["event_bytes"])["observedAt"], observed)
        server.mode = "ok"
        self.cli("drain", origin=origin)
        self.assertEqual(self.rows(), [])
        self.assertEqual(len(server.committed), 1)
        self.assertEqual(len(server.received), 2)
        self.assertEqual(server.received[0][1], server.received[1][1])
        delivered = json.loads(server.received[1][1])
        self.assertEqual(delivered["captureId"], before["capture_id"])
        self.assertEqual(delivered["event"]["observedAt"], observed)

    def test_commit_then_response_close_retries_without_duplicate_event(self):
        server = self.server()
        server.mode = "drop"
        self.hook(
            {
                "session_id": "response-loss",
                "hook_event_name": "UserPromptSubmit",
                "prompt": "retain me",
            },
            server.origin,
        )
        before = self.rows()[0]
        self.assertEqual(len(server.committed), 1)
        server.mode = "ok"
        self.cli("drain", origin=server.origin)
        self.assertEqual(self.rows(), [])
        self.assertEqual(len(server.committed), 1)
        self.assertEqual(server.received[0][1], server.received[1][1])
        self.assertEqual(json.loads(server.received[1][1])["captureId"], before["capture_id"])

    def test_golden_java_and_stronger_outbox_redaction_cases(self):
        fixtures = json.loads((HERE / "fixtures" / "capture-redaction-v1.json").read_text())
        # Assemble synthetic credentials only in memory, as in RedactionServiceTest.
        for index, fixture in enumerate(fixtures["javaCases"] + fixtures["outboxCases"]):
            with self.subTest(case=index):
                text = "".join(fixture["input"])
                self.assertEqual(
                    outbox.redact_text(text), fixture.get("outboxExpected", fixture["expected"])
                )

    def test_authorization_scheme_cannot_expose_an_already_masked_value(self):
        fixtures = json.loads((HERE / "fixtures" / "capture-redaction-v1.json").read_text())
        header = "Authorization: Scheme "
        for index, fixture in enumerate(fixtures["javaCases"] + fixtures["outboxCases"]):
            with self.subTest(case=index):
                text = "".join(fixture["input"])
                masked = outbox.redact_text(text)
                self.assertIn(
                    outbox.redact_text(header + text),
                    ("Authorization: [REDACTED] " + masked, outbox.redact_text(header + masked)),
                )

    def test_masks_successive_assignments_across_scheme_boundaries(self):
        import random

        rng = random.Random(42)
        for first in ("token_type: Basic", "Authorization: Bearer", "API_KEY=Token"):
            for gap in ("\n", "\r\n", "\\n", "\\t", " "):
                for separator in (": ", " = ", " => "):
                    for quote in ("", '"', '\\"', '\\\\\\"'):
                        value = f"sample{rng.getrandbits(32):08x}"
                        text = first + gap + "client_secret" + separator + quote + value + quote
                        self.assertNotIn(value, outbox.redact_text(text), text)

    def test_masks_credential_values_in_shared_examples(self):
        fixtures = json.loads((HERE / "fixtures" / "capture-redaction-v1.json").read_text())
        marker = "sample9qA3"
        for parts in fixtures["alwaysMasked"]["values"]:
            text = "".join(parts).replace("%s", marker)
            with self.subTest(text=text):
                result = outbox.redact_text(text)
                self.assertIn("[REDACTED]", result)
                self.assertNotIn(marker, result)
                self.assertNotIn("segment7zY4", result)
                self.assertNotIn("argument7zY4", result)

    def test_masks_credential_arguments_in_lists(self):
        value = "sample" + "5qR"
        for arguments in (
            ["--api-key", value, "--port", "80"],
            ["--token", value],
            ["--token", "--password", value],
            ["tool", "--token", value, "--secret", value],
        ):
            masked = ["[REDACTED]" if arg == value else arg for arg in arguments]
            payload = {**event(), "toolInput": {"argv": arguments}}
            with self.subTest(arguments=arguments):
                queued = json.loads(outbox.sanitize_event(payload))
                self.assertEqual(queued["toolInput"]["argv"], masked)

            for render in (json.dumps, lambda args: json.dumps(args, separators=(",", ":")), repr):
                text = render(arguments)
                for depth in range(4):
                    with self.subTest(text=text):
                        self.assertEqual(
                            outbox.redact_text(text), text.replace(value, "[REDACTED]")
                        )
                    text = json.dumps({"log": text})

    def test_masks_quoted_credential_arguments_at_each_json_depth(self):
        for tail in (' "two words"', "\\", '", "more'):
            value = "sample" + "5qR" + tail
            text = json.dumps(["tool", "--password", value, "--port", "80"], indent=2)
            expected = json.dumps(["tool", "--password", "[REDACTED]", "--port", "80"], indent=2)
            for depth in range(4):
                with self.subTest(text=text):
                    self.assertEqual(outbox.redact_text(text), expected)
                text = json.dumps({"log": text})
                expected = json.dumps({"log": expected})

    def test_masks_only_credential_arguments_in_mixed_option_lists(self):
        value = "sample" + "6qP"
        for switch in ("--no-password", "--no-api-key", "--password-stdin", "--token-file"):
            args = ["tool", switch, "run", "--api-key", value]
            for text in (" ".join(args), json.dumps(args)):
                with self.subTest(text=text):
                    self.assertEqual(
                        outbox.redact_text(text), text.replace(value, "[REDACTED]")
                    )
            payload = {**event(), "toolInput": args}
            queued = json.loads(outbox.sanitize_event(payload))
            self.assertEqual(queued["toolInput"], [*args[:-1], "[REDACTED]"])

    def test_masks_command_arguments_in_nested_text(self):
        fixtures = json.loads((HERE / "fixtures" / "capture-redaction-v1.json").read_text())
        marker = "sample" + "5qR"
        for parts in fixtures["alwaysMasked"]["commands"]:
            text = "".join(parts).replace("%s", marker)
            for depth in range(4):
                with self.subTest(text=text):
                    expected = text.replace(marker, "[REDACTED]")
                    self.assertEqual(outbox.redact_text(text), expected)
                    self.assertEqual(outbox.redact_text(expected), expected)
                text = json.dumps({"message": text})

    def test_masks_credential_fields_in_nested_tool_records(self):
        fixtures = json.loads((HERE / "fixtures" / "capture-redaction-v1.json").read_text())
        for parts in fixtures["alwaysMasked"]["records"]:
            text = "".join(parts).replace("%s", "sample9qA3").replace("%p", "plain5hX2")
            for depth in range(4):
                with self.subTest(text=text):
                    masked = outbox.redact_text(text)
                    self.assertIn("[REDACTED]", masked)
                    self.assertIn("plain5hX2", masked)
                    self.assertNotIn("sample9qA3", masked)
                    for _ in range(depth):
                        masked = json.loads(masked)["message"]
                text = json.dumps({"message": text}, separators=(",", ":"))

    def test_always_masks_authorization_values(self):
        fixtures = json.loads((HERE / "fixtures" / "capture-redaction-v1.json").read_text())
        for i in range(256):
            marker = "sample" + chr(ord("a") + i // 16) + chr(ord("a") + i % 16)
            for header in ("Authorization: ", "Proxy-Authorization:\t"):
                for pattern in fixtures["alwaysMasked"]["authorization"]:
                    text = header + pattern % marker
                    result = outbox.redact_text(text)
                    self.assertIn("[REDACTED]", result, text)
                    self.assertNotIn(marker, result, text)

    def test_authorization_schemes_preserve_adjacent_punctuation(self):
        for scheme in ("Basic", "Bearer"):
            for gap in ("\t", " \t", " "):
                for tail in (",next", "}next", "]next", "; next", ";next"):
                    with self.subTest(scheme=scheme, gap=gap, tail=tail):
                        text = f"Authorization: {scheme}{gap}SYNTHETIC_VALUE=={tail}"
                        suffix = "" if tail == ";next" else tail
                        expected = f"Authorization: {scheme} [REDACTED]{suffix}"
                        self.assertEqual(outbox.redact_text(text), expected)
                        self.assertEqual(outbox.redact_text(expected), expected)

    def test_clipped_provider_prefixes_scan_once_even_when_the_suffix_cannot_match(self):
        # Put the non-token character inside the scanned window, not just past the cut.
        for prefix in ("xoxe-", "glrt-", "GOCSPX-", "sk-"):
            body = (prefix * outbox.MAX_SCAN_CHARS)[: outbox.MAX_SCAN_CHARS - 1] + "!"
            start = time.monotonic()
            result = outbox.redact_text(body + "tail")
            self.assertLess(time.monotonic() - start, 1)
            self.assertTrue(result.endswith("!" + outbox.CLIPPED))

    def test_drop_partial_token_at_the_scan_boundary(self):
        for marker in (
            "glpat-",
            "npm_",
            "rk_live_",
            "sk_test_",
            "AIza",
            "xapp-",
            "eyJ",
            "xoxe-",
            "glrt-",
            "whsec_",
            "GOCSPX-",
            "hf_",
        ):
            sample = marker + "A7b"
            prefix = " " * (outbox.MAX_SCAN_CHARS - len(sample))
            self.assertNotIn(sample, outbox.redact_text(prefix + sample + "z" * 50))

    def test_masks_complete_arrow_values_in_configuration_displays(self):
        # Keep the complete separator for the server's displayed-configuration rules.
        cases = (
            (
                "\t\tSBA_DB_PASSWORD => F4KE7" + "durablePw durableTail",
                "\t\tSBA_DB_PASSWORD => [REDACTED]",
            ),
            (
                '  "SBA_DB_PASSWORD" => "F4KE7' + 'plutilPw tail"',
                '  "SBA_DB_PASSWORD" => "[REDACTED]"',
            ),
            (
                '"SBA_X_TOKEN" =\\u003e "F4KE7' + 'htmlSafe"',
                '"SBA_X_TOKEN" =\\u003e "[REDACTED]"',
            ),
            (
                '{"stdout":"\\t\\tSBA_DB_PASSWORD => F4KE7'
                + 'escaped tail\\n\\t\\tPATH => /usr/bin"}',
                '{"stdout":"\\t\\tSBA_DB_PASSWORD => [REDACTED]\\n\\t\\tPATH => /usr/bin"}',
            ),
        )
        for text, expected in cases:
            with self.subTest(text=text):
                self.assertEqual(outbox.redact_text(text), expected)
                self.assertEqual(outbox.redact_text(expected), expected)

        entry = "\t\tclient_secret => "
        key = '  "API_TOKEN" => '
        wrapped = ("sample", "9qA3")
        for prefix, value, expected in (
            (entry, "Basic\n  " + "".join(wrapped), "[REDACTED]"),
            (entry, "Bearer \r\n" + "".join(wrapped) + "==", "[REDACTED]"),
            (entry, "auth Bearer \r\n" + "".join(wrapped) + "==", "[REDACTED]"),
            (key, '"Basic\n  ' + "".join(wrapped) + '"', '"[REDACTED]"'),
        ):
            with self.subTest(prefix=prefix):
                self.assertEqual(outbox.redact_text(prefix + value), prefix + expected)

        following = "\n\t\tPATH => /usr/bin"
        for prefix, parts, replacement in (
            (entry, ("sample", "9qA3", " two words, ", "tail"), "[REDACTED]"),
            (entry, ("sample", "9qA3", "\\n", "tail\\"), "[REDACTED]"),
            (key, ('"sample', '9qA3"embedded', ' quote"'), '"[REDACTED]"'),
        ):
            text = prefix + "".join(parts) + following
            expected = prefix + replacement + following
            for _ in range(4):
                with self.subTest(text=text):
                    self.assertEqual(outbox.redact_text(text), expected)
                text = json.dumps({"stdout": text})
                expected = json.dumps({"stdout": expected})

    def test_masks_plain_and_colon_credential_assignments(self):
        text = "password=>" + "F4KE7" + "compact"
        self.assertEqual(outbox.redact_text(text), text)
        self.assertEqual(
            outbox.redact_text("password=F4KE7" + "plain tail"), "password=[REDACTED] tail"
        )
        self.assertEqual(outbox.redact_text("api_key: F4KE7" + "colon"), "api_key: [REDACTED]")

    def test_redaction_marker_does_not_exempt_attached_credential_text(self):
        for value in (
            "[REDACTED]",
            "[REDACTED]SYNTHETIC_SUFFIX",
            "ghp_abcdefghijklmnopqrstuvwxyz0123456789AB.SYNTHETIC_SUFFIX",
            "[REDACTED].[REDACTED].SYNTHETIC_SUFFIX",
            "prefix[REDACTED]SYNTHETIC_SUFFIX",
            "ghp_abcdefghijklmnopqrstuvwxyz0123456789AB.sk-abcdefghijklmnopqrstuvwxyz0123456789.SYNTHETIC_SUFFIX",
        ):
            for tail in (" neighboring=evidence", ",next=evidence", "}next", "]next"):
                with self.subTest(value=value, tail=tail):
                    result = outbox.redact_text("token=" + value + tail)
                    self.assertEqual(result, "token=[REDACTED]" + tail)
                    self.assertEqual(outbox.redact_text(result), result)
        self.assertEqual(
            outbox.redact_text("ordinary [REDACTED]SYNTHETIC_SUFFIX"),
            "ordinary [REDACTED]SYNTHETIC_SUFFIX",
        )

    def test_marker_suffix_is_removed_before_hook_queue_disk_and_replayed_delivery(self):
        server = self.server()
        server.mode = "drop"
        secret = "SYNTHETIC_MARKER_REMAINDER"
        result = self.hook(
            {
                "session_id": "marker-fixture",
                "hook_event_name": "Stop",
                "last_assistant_message": "token=ghp_abcdefghijklmnopqrstuvwxyz0123456789AB.sk-abcdefghijklmnopqrstuvwxyz0123456789."
                + secret
                + " neighboring=evidence",
            },
            server.origin,
        )
        self.assertEqual(result.returncode, 0)
        row = self.rows()[0]
        self.assertEqual(
            json.loads(row["event_bytes"])["text"], "token=[REDACTED] neighboring=evidence"
        )
        with self.connection(autocommit=True) as database:
            database.execute("BEGIN IMMEDIATE")
            database.execute("UPDATE captures SET attempts=attempts+1")
            disk = b"".join(
                path.read_bytes() for path in self.directory.iterdir() if path.is_file()
            )
            database.execute("ROLLBACK")
        self.assertNotIn(secret.encode(), disk + result.stdout.encode() + result.stderr.encode())
        self.assertNotIn(secret.encode(), server.received[0][1])
        server.mode = "ok"
        self.cli("drain", origin=server.origin)
        self.assertEqual(self.rows(), [])
        self.assertEqual(len(server.committed), 1)
        self.assertEqual(server.received[0][1], server.received[1][1])
        self.assertEqual(json.loads(server.received[1][1])["captureId"], row["capture_id"])

    def test_nested_secret_keys_raw_hook_and_oversized_strings_are_sanitized_before_disk(self):
        secrets = (
            "sensitive-short",
            "longsyntheticsecretvalue",
            "private material never stored",
            "raw-hook-only-secret",
        )
        payload = event(text="password=" + secrets[1] + " " + "x" * 70000)
        payload["toolInput"] = {
            "nested": [{"api_key": secrets[0]}, {"Authorization": "Bearer " + secrets[1]}]
        }
        payload["toolOutput"] = {"stdout": "-----BEGIN PRIVATE KEY-----\n" + secrets[2]}
        payload["metadata"] = {"rawHook": {"prompt": secrets[3]}, "safe": "context"}
        result = self.cli("enqueue", payload)
        self.assertEqual(result.returncode, 0)
        row = self.rows()[0]
        saved = json.loads(row["event_bytes"])
        self.assertEqual(saved["metadata"], {"safe": "context"})
        self.assertEqual(saved["toolInput"]["nested"][0]["api_key"], "[REDACTED]")
        self.assertEqual(saved["toolOutput"]["stdout"], "[REDACTED]")
        self.assertTrue(saved["text"].endswith("…[truncated]"))
        # Force a live rollback journal so privacy inspection covers old page images too.
        with self.connection(autocommit=True) as database:
            database.execute("BEGIN IMMEDIATE")
            database.execute("UPDATE captures SET attempts=attempts+1")
            disk = b"".join(
                path.read_bytes() for path in self.directory.iterdir() if path.is_file()
            )
            database.execute("ROLLBACK")
        for secret in secrets:
            self.assertNotIn(secret.encode(), disk + result.stdout + result.stderr)
        self.assertLess(len(saved["text"]), 51000)

    def test_repeated_authorization_fields_are_bounded(self):
        for field in (
            "Authorization: Scheme password: sample ",
            "Authorization: Digest name=sample;other, nonce=code ",
        ):
            text = field * (outbox.MAX_SCAN_CHARS // len(field))
            start = time.monotonic()
            result = outbox.redact_text(text)
            self.assertLess(time.monotonic() - start, 1)
            self.assertNotIn("sample", result)

    def test_masks_dense_assignments_in_one_pass(self):
        for text in ("token=" * 8000, 'token="a"' * 5000, "token=x" + " " * 22000 + "a=b " * 6400):
            start = time.monotonic()
            self.assertIn("[REDACTED]", outbox.redact_text(text))
            self.assertLess(time.monotonic() - start, 1)

    def test_hostile_keyword_dense_input_is_bounded(self):
        start = time.monotonic()
        output = outbox.redact_text("token " * 17000)
        self.assertLess(time.monotonic() - start, 1)
        self.assertLess(len(output), 50100)
        self.assertIn("truncated", output)

    def test_truncation_drops_short_provider_fragment_at_scan_boundary(self):
        prefix = "x " * 24995
        output = outbox.redact_text(prefix + "sk-proj-abcdefghijklmnopqrstuvwxyz")
        self.assertNotIn("sk-proj", output)
        self.assertTrue(output.endswith("[REDACTED] …[truncated]"))

    def test_suspicious_identity_or_path_is_rejected_before_queue_creation(self):
        for field in ("source", "clientSessionId", "cwd", "turnId"):
            payload = event()
            payload[field] = "sk-proj-abc123def456ghi789jkl"
            result = self.cli("enqueue", payload)
            self.assertEqual(result.returncode, 0)
            self.assertIn(b"unsafe_identity", result.stderr)
            self.assertFalse(self.directory.exists())
        payload = event()
        payload["toolInput"] = {"path": "/secret/ghp_abcdefghijklmnopqrstuvwxyz0123456789AB"}
        self.cli("enqueue", payload)
        self.assertFalse(self.directory.exists())

    def test_invalid_origins_are_rejected_without_queue_creation(self):
        bad = (
            "http://localhost:8766",
            "https://127.0.0.1:8766",
            "http://127.0.0.1",
            "http://127.0.0.1:8766/",
            "http://127.0.0.1:8766?",
            "http://127.0.0.1:8766#",
            "http://user:pass@127.0.0.1:8766",
            "http://192.0.2.1:8766",
            "http://2130706433:8766",
            "http://[::1%lo0]:8766",
            "",
        )
        for origin in bad:
            with self.subTest(origin=origin):
                result = self.cli("enqueue", event(), origin=origin)
                self.assertIn(b"invalid_origin", result.stderr)
                self.assertFalse(self.directory.exists())
        self.assertEqual(
            outbox.normalized_origin("HTTP://[0:0:0:0:0:0:0:1]:08766")[0], "http://[::1]:8766"
        )

    def test_origins_never_retarget_and_proxy_environment_is_ignored(self):
        first = self.server()
        second = self.server()
        first.mode = "drop"
        self.cli("enqueue", event("first"), first.origin)
        first.mode = "ok"
        self.cli("drain", origin=second.origin)
        self.assertEqual(len(self.rows()), 1)
        self.assertEqual(len(first.received), 1)
        self.assertEqual(second.received, [])
        self.cli(
            "drain",
            origin=first.origin,
            env_extra={
                "HTTP_PROXY": "http://127.0.0.1:1",
                "http_proxy": "http://127.0.0.1:1",
                "NO_PROXY": "",
            },
        )
        self.assertEqual(self.rows(), [])

    def tls_server(self):
        certificate = self.root / "fixture-cert.pem"
        key = self.root / "fixture-key.pem"
        config = self.root / "fixture-cert.cnf"
        config.write_text(
            "[req]\ndistinguished_name=dn\nx509_extensions=ext\nprompt=no\n"
            "[dn]\nCN=localhost\n[ext]\nsubjectAltName=DNS:localhost\n"
            "basicConstraints=critical,CA:TRUE\n"
        )
        subprocess.run(
            [
                "openssl",
                "req",
                "-x509",
                "-newkey",
                "rsa:2048",
                "-nodes",
                "-days",
                "1",
                "-keyout",
                str(key),
                "-out",
                str(certificate),
                "-config",
                str(config),
            ],
            check=True,
            capture_output=True,
            timeout=10,
        )
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(certificate, key)
        recorder = Recorder(tls_context=context)
        self.servers.append(recorder)
        return recorder, certificate

    def https_command(
        self,
        command,
        origin,
        payload=None,
        secret=b"fixture-bearer\n",
        certificate=None,
        extra=(),
        credential_error=None,
        env_extra=None,
    ):
        env = self.env(origin)
        env["SBA_CAPTURE_HTTPS_ORIGIN"] = origin
        env.pop("SSL_CERT_FILE", None)
        if certificate:
            env["SSL_CERT_FILE"] = str(certificate)
        if env_extra:
            env.update(env_extra)
        # Apple's bundled Python may ignore SSL_CERT_FILE when loading system roots. Keep this
        # fixture CA inside the test's verified context; never change machine trust or verification.
        tls_context = (
            ssl.create_default_context(cafile=str(certificate))
            if certificate
            else ssl.create_default_context()
        )
        output, errors = io.StringIO(), io.StringIO()
        stdin = io.TextIOWrapper(io.BytesIO(json.dumps(payload or event()).encode()))
        handlers = {
            sig: signal.getsignal(sig) for sig in (signal.SIGALRM, signal.SIGTERM, signal.SIGINT)
        }
        try:
            with (
                patch.dict(os.environ, env, clear=True),
                patch.object(sys, "stdin", stdin),
                contextlib.redirect_stdout(output),
                contextlib.redirect_stderr(errors),
                patch.object(outbox.ssl, "create_default_context", return_value=tls_context),
                patch.object(
                    outbox.subprocess,
                    "run",
                    return_value=subprocess.CompletedProcess([], 0, secret),
                    side_effect=credential_error,
                ) as lookup,
            ):
                outbox.main([command, *extra])
        finally:
            for sig, handler in handlers.items():
                signal.signal(sig, handler)
        return output.getvalue(), errors.getvalue(), lookup

    def test_https_requires_exact_explicit_origin_and_strict_grammar(self):
        self.assertEqual(
            outbox.normalized_origin("https://EXAMPLE.test:0443", "https://example.test"),
            ("https://example.test", "example.test", 443),
        )
        self.assertEqual(
            outbox.normalized_origin("https://[::1]:8443", "https://[0:0:0:0:0:0:0:1]:8443"),
            ("https://[::1]:8443", "::1", 8443),
        )
        invalid = (
            "https://user:pass@example.test",
            "https://example.test/",
            "https://example.test?",
            "https://example.test#",
            "https://example.test:0",
            "https://example.test:65536",
            "https://example.test.",
            "https://ex ample.test",
            "https://example%2etest",
            "https://-example.test",
            "https://example..test",
            "https://2130706433",
            "https://[::1%lo0]",
            "https://éxample.test",
            "https://example.test\n",
        )
        for origin in invalid:
            with self.subTest(origin=origin), self.assertRaises(outbox.OutboxError):
                outbox.normalized_origin(origin, origin)
        for allow in (None, "", "https://different.test", "https://example.test:8443"):
            with self.subTest(allow=allow), self.assertRaises(outbox.OutboxError):
                outbox.normalized_origin("https://example.test", allow)

    def test_https_entrypoint_delivers_with_origin_bound_bearer_and_no_disk_secret(self):
        server, certificate = self.tls_server()
        output, errors, lookup = self.https_command(
            "enqueue",
            server.origin,
            certificate=certificate,
            env_extra={"HTTPS_PROXY": "http://127.0.0.1:1", "NO_PROXY": ""},
        )
        self.assertEqual(self.rows(), [])
        self.assertEqual(server.auth_headers, ["Bearer fixture-bearer"])
        self.assertEqual(len(server.received), 1)
        args, kwargs = lookup.call_args
        self.assertEqual(
            args[0],
            [
                "/usr/bin/security",
                "find-generic-password",
                "-s",
                "blackbox-capture",
                "-a",
                server.origin,
                "-w",
            ],
        )
        self.assertLessEqual(kwargs["timeout"], 3)
        self.assertEqual(kwargs["stderr"], subprocess.DEVNULL)
        disk = b"".join(p.read_bytes() for p in self.directory.iterdir())
        self.assertNotIn(b"fixture-bearer", disk + output.encode() + errors.encode())
        self.assertNotIn("fixture-bearer", str(args))

    def test_https_credential_failure_happens_after_durable_acceptance_and_status_never_reads_it(
        self,
    ):
        origin = "https://example.invalid"

        def missing(*args, **kwargs):
            self.assertEqual(len(self.rows()), 1)
            raise FileNotFoundError("sensitive raw error")

        output, errors, lookup = self.https_command("enqueue", origin, credential_error=missing)
        self.assertEqual(self.rows()[0]["reason"], "credential_unavailable")
        self.assertEqual(self.rows()[0]["category"], "paused")
        self.assertNotIn("sensitive", output + errors)
        output, errors, lookup = self.https_command("status", origin)
        lookup.assert_not_called()
        self.assertEqual(json.loads(output)["count"], 1)

    def test_https_invalid_credentials_never_create_anonymous_requests(self):
        server, certificate = self.tls_server()
        for secret in (
            b"",
            b"bad\r\nInjected: value",
            b"bad\n\n",
            b"space token\n",
            b"x" * 4100,
            b"\xff",
        ):
            self.https_command("enqueue", server.origin, secret=secret, certificate=certificate)
            self.https_command(
                "drain",
                server.origin,
                secret=secret,
                certificate=certificate,
                extra=("--retry-paused",),
            )
        self.assertEqual(server.received, [])
        self.assertEqual(len(self.rows()), 6)

    def test_https_untrusted_and_wrong_hostname_certificates_retain_capture(self):
        server, certificate = self.tls_server()
        self.https_command("enqueue", server.origin)
        self.assertEqual(len(self.rows()), 1)
        self.assertEqual(server.received, [])
        wrong_host = server.origin.replace("localhost", "127.0.0.1")
        self.https_command("enqueue", wrong_host, certificate=certificate)
        self.assertEqual(len(self.rows()), 2)
        self.assertEqual(server.received, [])
        self.https_command("drain", server.origin, certificate=certificate)
        self.assertEqual(len(self.rows()), 1)
        self.assertEqual(self.rows()[0]["origin"], wrong_host)

    def test_https_redirect_never_forwards_payload_or_credential(self):
        server, certificate = self.tls_server()
        other = self.server()
        server.mode, server.code = "redirect", 302
        server.redirect_to = other.origin + "/api/events/idempotent"
        self.https_command("enqueue", server.origin, certificate=certificate)
        self.assertEqual(len(self.rows()), 1)
        self.assertEqual(other.received, [])
        self.assertEqual(other.auth_headers, [])

    def test_https_rotated_token_preserves_retry_bytes_identity_and_origin_partition(self):
        server, certificate = self.tls_server()
        server.code = 401
        self.https_command(
            "enqueue", server.origin, certificate=certificate, secret=b"first-token\n"
        )
        original = self.rows()[0]
        self.https_command(
            "drain", server.origin, certificate=certificate, secret=b"second-token\n"
        )
        self.assertEqual(len(server.received), 1)
        output, errors, lookup = self.https_command("drain", "https://other.invalid")
        lookup.assert_not_called()
        server.code = 200
        self.https_command(
            "drain",
            server.origin,
            certificate=certificate,
            secret=b"second-token\n",
            extra=("--retry-paused",),
        )
        self.assertEqual(self.rows(), [])
        self.assertEqual(server.auth_headers, ["Bearer first-token", "Bearer second-token"])
        self.assertEqual(server.received[0][1], server.received[1][1])
        self.assertEqual(json.loads(server.received[1][1])["captureId"], original["capture_id"])

    def test_https_keychain_timeout_retains_capture_without_raw_error(self):
        origin = "https://example.invalid"
        error = subprocess.TimeoutExpired(["secret-raw-argument"], 0.1, output=b"secret-output")
        output, errors, lookup = self.https_command("enqueue", origin, credential_error=error)
        self.assertEqual(len(self.rows()), 1)
        self.assertNotIn("secret", output + errors)
        self.assertLessEqual(lookup.call_args.kwargs["timeout"], 3)

    def test_https_credential_timeout_reaps_its_actual_subprocess(self):
        pid_file = self.root / "credential-fixture.pid"
        fixture = (
            "import os,time,pathlib; pathlib.Path("
            + repr(str(pid_file))
            + ").write_text(str(os.getpid())); time.sleep(30)"
        )
        real_run = subprocess.run

        def slow_credential(unused_args, **kwargs):
            return real_run([sys.executable, "-c", fixture], **kwargs)

        started = time.monotonic()
        self.https_command("enqueue", "https://example.invalid", credential_error=slow_credential)
        self.assertLess(time.monotonic() - started, 2.5)
        self.assertEqual(self.rows()[0]["category"], "paused")
        self.assertTrue(pid_file.exists())
        with self.assertRaises(ProcessLookupError):
            os.kill(int(pid_file.read_text()), 0)

    def test_redirect_is_not_followed(self):
        first = self.server()
        second = self.server()
        first.mode = "redirect"
        first.code = 302
        first.redirect_to = second.origin + "/api/events/idempotent"
        self.cli("enqueue", event(), first.origin)
        self.assertEqual(second.received, [])
        self.assertEqual(len(self.rows()), 1)

    def test_wrong_malformed_missing_and_oversize_acknowledgements_retain_row(self):
        cases = [
            lambda ack: dict(ack, captureId=str(uuid.uuid4())),
            lambda ack: dict(ack, eventId="not-a-uuid"),
            lambda ack: dict(ack, sessionId="1-1-1-1-1"),
            lambda ack: dict(ack, replayed=1),
            lambda ack: {"captureId": ack["captureId"]},
            lambda ack: [],
            lambda ack: b"not json",
            lambda ack: b"x" * 4097,
            lambda ack: b'{"captureId":"wrong",' + json.dumps(ack).encode()[1:],
        ]
        server = self.server()
        self.seed(server.origin)
        for mutate in cases:
            server.ack_mutator = mutate
            self.cli("drain", origin=server.origin)
            self.assertEqual(len(self.rows()), 1)
        server.ack_mutator = None
        server.mode = "oversize"
        self.cli("drain", origin=server.origin)
        self.assertEqual(len(self.rows()), 1)
        server.mode = "ok"
        self.cli("drain", origin=server.origin)
        self.assertEqual(self.rows(), [])

    def test_auth_or_unsupported_endpoint_pauses_until_explicit_drain(self):
        server = self.server()
        for code in (401, 403, 404, 405):
            with self.subTest(code=code):
                server.code = code
                self.cli("enqueue", event(str(code)), server.origin)
                self.assertEqual(self.rows()[0]["category"], "paused")
                count = len(server.received)
                server.code = 200
                self.cli("drain", origin=server.origin)
                self.assertEqual(len(server.received), count)
                self.cli("drain", origin=server.origin, extra=("--retry-paused",))
                self.assertEqual(self.rows(), [])
        self.assertTrue(all(path == "/api/events/idempotent" for path, raw in server.received))

    def test_permanent_errors_are_retained_as_gaps_while_later_events_can_send(self):
        server = self.server()
        for code in (400, 409, 413, 422):
            server.code = code
            self.cli("enqueue", event(str(code)), server.origin)
        self.assertEqual([row["category"] for row in self.rows()], ["rejected"] * 4)
        server.code = 200
        self.cli("enqueue", event("after gaps"), server.origin)
        self.assertEqual(len(self.rows()), 4)
        self.assertEqual(len(server.received), 5)
        status = json.loads(self.cli("status", origin=server.origin).stdout)
        self.assertEqual(status["categories"], {"rejected": 4})
        self.assertNotIn("after gaps", json.dumps(status))

    def test_retryable_responses_keep_oldest_first(self):
        server = self.server()
        for code in (408, 429, 500, 503):
            server.code = code
            self.cli("enqueue", event(str(code)), server.origin)
        rows = self.rows()
        self.assertEqual(len(rows), 4)
        attempts = [json.loads(raw)["captureId"] for path, raw in server.received]
        self.assertEqual(set(attempts), {rows[0]["capture_id"]})
        server.code = 200
        self.cli("drain", origin=server.origin, extra=("--max-events", "2"))
        self.assertEqual(len(self.rows()), 2)

    def test_slow_and_dripping_responses_are_bounded_and_fail_soft(self):
        server = self.server()
        for mode in ("hold", "drip"):
            server.mode = mode
            start = time.monotonic()
            result = self.hook(
                {"session_id": mode, "hook_event_name": "Stop", "message": "bounded"}, server.origin
            )
            elapsed = time.monotonic() - start
            self.assertEqual(result.returncode, 0)
            self.assertLess(elapsed, 4.5)
            self.assertGreater(elapsed, 2.5)
        self.assertEqual(len(self.rows()), 2)

    def test_private_permissions_and_filesystem_rejections(self):
        self.seed("http://127.0.0.1:1")
        self.cli("drain")
        self.assertEqual(stat.S_IMODE(self.directory.stat().st_mode), 0o700)
        for path in self.directory.iterdir():
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
        for name in (outbox.DB_NAME, outbox.LOCK_NAME, outbox.DB_NAME + "-journal"):
            with self.subTest(name=name):
                separate = self.root / ("unsafe-" + name)
                separate.mkdir(mode=0o700)
                target = self.root / ("target-" + name)
                target.write_text("do not change")
                (separate / name).symlink_to(target)
                result = self.cli("enqueue", event(), directory=separate)
                self.assertEqual(result.returncode, 0)
                self.assertEqual(target.read_text(), "do not change")
        self.directory.chmod(0o755)
        self.assertIn(b"unsafe_directory", self.cli("enqueue", event()).stderr)
        self.directory.chmod(0o700)
        (self.directory / outbox.DB_NAME).chmod(0o644)
        self.assertIn(b"unsafe_file", self.cli("enqueue", event()).stderr)

    def test_symlink_ancestor_hardlink_and_fifo_are_refused(self):
        actual = self.root / "actual"
        actual.mkdir(mode=0o700)
        alias = self.root / "alias"
        alias.symlink_to(actual, target_is_directory=True)
        self.cli("enqueue", event(), directory=alias / "outbox")
        self.assertFalse((actual / "outbox").exists())
        self.directory.mkdir(mode=0o700)
        target = self.root / "linked-file"
        target.touch(mode=0o600)
        os.link(target, self.directory / outbox.DB_NAME)
        self.assertIn(b"unsafe_file", self.cli("enqueue", event()).stderr)

        (self.directory / outbox.DB_NAME).unlink()
        os.mkfifo(self.directory / outbox.DB_NAME, 0o600)
        self.assertIn(b"unsafe_file", self.cli("enqueue", event()).stderr)

    def test_owner_mismatch_is_refused_without_permission_repair(self):
        self.directory.mkdir(mode=0o700)
        original_mode = self.directory.stat().st_mode
        with patch.object(outbox.os, "getuid", return_value=os.getuid() + 1):
            with self.assertRaises(outbox.OutboxError):
                outbox.Queue(self.directory)
        self.assertEqual(self.directory.stat().st_mode, original_mode)
        self.assertFalse((self.directory / outbox.DB_NAME).exists())

    def test_sqlite_commit_unlinks_open_journal_before_guard_without_losing_enqueue(self):
        for replacement in (False, True):
            with self.subTest(replacement=replacement):
                directory = self.root / ("replaced-journal" if replacement else "removed-journal")
                queue = outbox.Queue(directory, time.monotonic() + 2)
                original = outbox.sanitize_event(event("existing"))
                first = queue.enqueue("http://127.0.0.1:1", original)
                holder = sqlite3.connect(str(directory / outbox.DB_NAME), isolation_level=None)
                journal_name = outbox.DB_NAME + "-journal"
                journal = directory / journal_name
                real_open = os.open
                removed = []
                rechecked = []
                try:
                    holder.execute("BEGIN IMMEDIATE")
                    holder.execute("UPDATE captures SET attempts=attempts+1")

                    def commit_after_open(name, *args, **kwargs):
                        if name == journal_name and removed:
                            # Verify cleanup before opening a replacement can reuse the fd.
                            with self.assertRaises(OSError):
                                os.fstat(removed[0])
                            rechecked.append(True)
                        descriptor = real_open(name, *args, **kwargs)
                        if name == journal_name and not removed:
                            before = os.fstat(descriptor)
                            self.assertEqual(before.st_nlink, 1)
                            holder.execute("COMMIT")
                            after = os.fstat(descriptor)
                            self.assertEqual(after.st_nlink, 0)
                            self.assertEqual(
                                (before.st_dev, before.st_ino), (after.st_dev, after.st_ino)
                            )
                            self.assertFalse(journal.exists())
                            removed.append(descriptor)
                            if replacement:
                                journal.touch(mode=0o600)
                        return descriptor

                    data = outbox.sanitize_event(event("new-capture"))
                    with patch.object(outbox.os, "open", side_effect=commit_after_open):
                        second = queue.enqueue("http://127.0.0.1:1", data)
                    self.assertEqual(len(removed), 1)
                    self.assertTrue(rechecked)
                    self.assertNotEqual(first, second)
                    self.assertEqual(
                        queue.db.execute(
                            "SELECT capture_id,event_bytes,attempts FROM captures ORDER BY id"
                        ).fetchall(),
                        [(first, original, 1), (second, data, 0)],
                    )
                    self.assertFalse(queue.db.in_transaction)
                finally:
                    holder.close()
                    queue.close()

    def test_unlinked_journal_replacement_must_still_pass_private_file_guards(self):
        for kind in ("symlink", "hardlink", "mode", "fifo", "directory", "owner"):
            with self.subTest(kind=kind):
                directory = self.root / ("replacement-" + kind)
                queue = outbox.Queue(directory, time.monotonic() + 2)
                data = outbox.sanitize_event(event("existing"))
                capture_id = queue.enqueue("http://127.0.0.1:1", data)
                journal_name = outbox.DB_NAME + "-journal"
                journal = directory / journal_name
                journal.touch(mode=0o600)
                target = self.root / ("untouched-" + kind)
                target.write_text("owned fixture, do not change")
                target.chmod(0o600)
                real_open, real_fstat = os.open, os.fstat
                opened = []
                replacements = []
                try:

                    def replace_after_open(name, *args, **kwargs):
                        if name == journal_name and opened:
                            with self.assertRaises(OSError):
                                real_fstat(opened[0])
                        descriptor = real_open(name, *args, **kwargs)
                        if name == journal_name:
                            if not opened:
                                opened.append(descriptor)
                                journal.unlink()
                                if kind == "symlink":
                                    journal.symlink_to(target)
                                elif kind == "hardlink":
                                    os.link(target, journal)
                                elif kind == "fifo":
                                    os.mkfifo(journal, 0o600)
                                elif kind == "directory":
                                    journal.mkdir(mode=0o700)
                                else:
                                    journal.touch(mode=0o600)
                                    if kind == "mode":
                                        journal.chmod(0o644)
                            else:
                                replacements.append(descriptor)
                        return descriptor

                    def inspect_replacement(descriptor):
                        info = real_fstat(descriptor)
                        if kind == "owner" and descriptor in replacements:
                            values = list(info)
                            values[4] = os.getuid() + 1
                            return os.stat_result(values)
                        return info

                    with (
                        patch.object(outbox.os, "open", side_effect=replace_after_open),
                        patch.object(outbox.os, "fstat", side_effect=inspect_replacement),
                    ):
                        with self.assertRaises((outbox.OutboxError, OSError)):
                            queue.enqueue(
                                "http://127.0.0.1:1", outbox.sanitize_event(event("refused"))
                            )
                    for descriptor in opened + replacements:
                        with self.assertRaises(OSError):
                            real_fstat(descriptor)
                    self.assertEqual(target.read_text(), "owned fixture, do not change")
                    if journal.is_dir():
                        journal.rmdir()
                    else:
                        journal.unlink()
                    self.assertEqual(
                        queue.db.execute("SELECT capture_id,event_bytes FROM captures").fetchall(),
                        [(capture_id, data)],
                    )
                    self.assertFalse(queue.db.in_transaction)
                finally:
                    queue.close()

    def test_unlinked_database_lock_and_unsafe_journal_remain_rejected(self):
        for name, mode, writable in (
            (outbox.DB_NAME, 0o600, False),
            (outbox.LOCK_NAME, 0o600, False),
            (outbox.DB_NAME + "-journal", 0o644, False),
            (outbox.DB_NAME + "-journal", 0o600, True),
        ):
            with self.subTest(name=name, mode=mode, writable=writable):
                directory, directory_fd = outbox.open_private_directory(self.directory)
                path = directory / name
                path.touch(mode=mode)
                path.chmod(mode)  # Earlier in-process CLI cases intentionally install umask 077.
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), mode)
                real_open = os.open
                opened = []
                try:

                    def unlink_after_open(*args, **kwargs):
                        descriptor = real_open(*args, **kwargs)
                        opened.append(descriptor)
                        path.unlink()
                        return descriptor

                    with patch.object(outbox.os, "open", side_effect=unlink_after_open):
                        with self.assertRaisesRegex(outbox.OutboxError, "unsafe_file"):
                            outbox.private_file(directory_fd, name, writable=writable)
                    self.assertEqual(len(opened), 1)
                    with self.assertRaises(OSError):
                        os.fstat(opened[0])
                finally:
                    os.close(directory_fd)

    def test_repeated_journal_disappearance_uses_shared_deadline_and_closes_each_fd(self):
        queue = outbox.Queue(self.directory)
        journal_name = outbox.DB_NAME + "-journal"
        journal = self.directory / journal_name
        real_open = os.open
        opened = []
        try:
            queue.deadline = 10.1

            def vanish_after_open(name, *args, **kwargs):
                if name == journal_name:
                    if opened:
                        with self.assertRaises(OSError):
                            os.fstat(opened[-1])
                    journal.touch(mode=0o600)
                descriptor = real_open(name, *args, **kwargs)
                if name == journal_name:
                    journal.unlink()
                    opened.append(descriptor)
                return descriptor

            with (
                patch.object(outbox.os, "open", side_effect=vanish_after_open),
                patch.object(outbox.time, "monotonic", side_effect=(10.0, 10.05, 10.1)),
            ):
                with self.assertRaisesRegex(outbox.OutboxError, "deadline"):
                    queue.check_files()
            self.assertEqual(len(opened), 3)
            with self.assertRaises(OSError):
                os.fstat(opened[-1])
            self.assertFalse(queue.db.in_transaction)
        finally:
            queue.close()

    def test_private_file_closes_descriptor_when_fstat_fails(self):
        directory, directory_fd = outbox.open_private_directory(self.directory)
        (directory / outbox.DB_NAME).touch(mode=0o600)
        real_open = os.open
        opened = []
        try:

            def remember_open(*args, **kwargs):
                descriptor = real_open(*args, **kwargs)
                opened.append(descriptor)
                return descriptor

            with (
                patch.object(outbox.os, "open", side_effect=remember_open),
                patch.object(outbox.os, "fstat", side_effect=OSError("fixture fstat failure")),
            ):
                with self.assertRaisesRegex(OSError, "fixture fstat failure"):
                    outbox.private_file(directory_fd, outbox.DB_NAME)
            with self.assertRaises(OSError):
                os.fstat(opened[0])
        finally:
            os.close(directory_fd)

    def test_sqlite_full_transaction_preserves_previously_queued_row(self):
        queue = outbox.Queue(self.directory)
        try:
            first = queue.enqueue("http://127.0.0.1:1", outbox.sanitize_event(event("existing")))
            pages = queue.db.execute("PRAGMA page_count").fetchone()[0]
            queue.db.execute("PRAGMA max_page_count=" + str(pages))
            with self.assertRaises(sqlite3.DatabaseError):
                queue.enqueue(
                    "http://127.0.0.1:1", outbox.sanitize_event(event("full", "x" * 50000))
                )
            self.assertEqual(
                queue.db.execute("SELECT capture_id FROM captures").fetchall(), [(first,)]
            )
        finally:
            queue.close()

    def test_corrupt_database_and_invalid_large_input_are_fail_soft(self):
        self.directory.mkdir(mode=0o700)
        database = self.directory / outbox.DB_NAME
        database.write_bytes(b"corrupt sqlite fixture")
        database.chmod(0o600)
        result = self.hook({"session_id": "corrupt", "hook_event_name": "Stop"})
        self.assertEqual(result.returncode, 0)
        if RESETS_NON_DATABASE:
            self.assertIn("corrupt_database_repaired", result.stderr)
            self.assertEqual(len(self.rows()), 1)
        else:
            self.assertEqual(database.read_bytes(), b"corrupt sqlite fixture")
        shutil.rmtree(self.directory)
        result = self.hook("x" * (outbox.MAX_PAYLOAD + 1))
        self.assertEqual(result.returncode, 0)
        self.assertFalse(self.directory.exists())
        self.assertNotIn("x" * 100, result.stderr)

    def test_cli_enqueue_waits_for_short_startup_writer_lock(self):
        queue = outbox.Queue(self.directory)
        queue.close()
        with self.connection(autocommit=True) as holder:
            holder.execute("BEGIN IMMEDIATE")
            with ThreadPoolExecutor(max_workers=1) as worker:
                pending = worker.submit(self.cli, "enqueue", event("short-lock"))
                # Longer than the old 200 ms timeout, comfortably inside the invocation budget.
                time.sleep(0.55)
                holder.execute("ROLLBACK")
                result = pending.result(timeout=4)
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stderr, b"")
        rows = self.rows()
        self.assertEqual(len(rows), 1)
        self.assertEqual(json.loads(rows[0]["event_bytes"])["clientSessionId"], "short-lock")
        self.assertTrue(outbox.canonical_uuid(rows[0]["capture_id"]))

    def test_enqueue_retries_busy_begin_and_commit_without_repeating_insert(self):
        for lock_at in ("begin", "commit"):
            with self.subTest(lock_at=lock_at):
                directory = self.root / lock_at
                queue = outbox.Queue(directory, time.monotonic() + 2)
                holder = sqlite3.connect(str(directory / outbox.DB_NAME), isolation_level=None)
                statements = []
                queue.db.set_trace_callback(statements.append)
                data = outbox.sanitize_event(event(lock_at))
                try:
                    holder.execute("BEGIN IMMEDIATE" if lock_at == "begin" else "BEGIN")
                    if lock_at == "commit":
                        holder.execute("SELECT count(*) FROM captures").fetchone()

                    def unlock(unused_delay):
                        self.assertEqual(queue.db.in_transaction, lock_at == "commit")
                        holder.execute("ROLLBACK")

                    with (
                        patch.object(outbox.time, "sleep", side_effect=unlock) as waited,
                        patch.object(outbox.uuid, "uuid4", wraps=uuid.uuid4) as identities,
                    ):
                        capture_id = queue.enqueue("http://127.0.0.1:1", data)
                    waited.assert_called_once()
                    identities.assert_called_once()
                    self.assertEqual(
                        sum(sql.startswith("INSERT INTO captures") for sql in statements), 1
                    )
                    self.assertEqual(
                        queue.db.execute("SELECT capture_id,event_bytes FROM captures").fetchall(),
                        [(capture_id, data)],
                    )
                    self.assertFalse(queue.db.in_transaction)
                finally:
                    holder.close()
                    queue.close()

    def test_busy_commit_deadline_rolls_back_unaccepted_row(self):
        queue = outbox.Queue(self.directory)
        holder = sqlite3.connect(str(self.directory / outbox.DB_NAME), isolation_level=None)
        try:
            holder.execute("BEGIN")
            holder.execute("SELECT count(*) FROM captures").fetchone()
            queue.deadline = time.monotonic() + 0.08
            with self.assertRaisesRegex(outbox.OutboxError, "^deadline$"):
                queue.enqueue("http://127.0.0.1:1", outbox.sanitize_event(event()))
            self.assertFalse(queue.db.in_transaction)
            self.assertEqual(queue.db.execute("SELECT count(*) FROM captures").fetchone()[0], 0)
            holder.execute("ROLLBACK")
            queue.deadline = time.monotonic() + 1
            queue.enqueue("http://127.0.0.1:1", outbox.sanitize_event(event("later")))
            self.assertEqual(len(self.rows()), 1)
        finally:
            holder.close()
            queue.close()

    def test_drain_autocommit_busy_update_and_delete_apply_once(self):
        for acknowledged in (False, True):
            with self.subTest(acknowledged=acknowledged):
                server = self.server()
                server.code = 200 if acknowledged else 500
                directory = self.root / ("drain-release-" + str(acknowledged))
                queue = outbox.Queue(directory)
                data = outbox.sanitize_event(event("autocommit"))
                capture = queue.enqueue(server.origin, data)
                holder = sqlite3.connect(str(directory / outbox.DB_NAME), isolation_level=None)
                statements = []
                queue.db.set_trace_callback(statements.append)
                try:
                    holder.execute("BEGIN")
                    holder.execute("SELECT * FROM captures").fetchall()
                    queue.deadline = time.monotonic() + 2

                    def unlock(unused_delay):
                        # A failed autocommit statement must have rolled itself back.
                        self.assertFalse(queue.db.in_transaction)
                        self.assertEqual(
                            holder.execute("SELECT attempts FROM captures").fetchall(), [(0,)]
                        )
                        holder.execute("ROLLBACK")

                    with patch.object(outbox.time, "sleep", side_effect=unlock) as waited:
                        sent = queue.drain(
                            server.origin, "127.0.0.1", server.server_port, queue.deadline, 1
                        )
                    waited.assert_called_once()
                    mutation = (
                        "DELETE FROM captures" if acknowledged else "UPDATE captures SET category="
                    )
                    self.assertEqual(sum(sql.startswith(mutation) for sql in statements), 2)
                    self.assertEqual(sent, int(acknowledged))
                    self.assertFalse(queue.db.in_transaction)
                    rows = queue.db.execute(
                        "SELECT capture_id,event_bytes,category,attempts FROM captures"
                    ).fetchall()
                    self.assertEqual(rows, [] if acknowledged else [(capture, data, "retry", 1)])
                    self.assertEqual(len(server.received), 1)
                finally:
                    holder.close()
                    queue.close()

    def test_drain_autocommit_deadline_leaves_original_row_and_replays(self):
        for acknowledged in (False, True):
            with self.subTest(acknowledged=acknowledged):
                server = self.server()
                server.code = 200 if acknowledged else 500
                directory = self.root / ("drain-deadline-" + str(acknowledged))
                queue = outbox.Queue(directory)
                queue.enqueue(server.origin, outbox.sanitize_event(event("autocommit-deadline")))
                before = queue.db.execute("SELECT * FROM captures").fetchall()
                holder = sqlite3.connect(str(directory / outbox.DB_NAME), isolation_level=None)
                statements = []
                queue.db.set_trace_callback(statements.append)
                try:
                    holder.execute("BEGIN")
                    holder.execute("SELECT * FROM captures").fetchall()
                    queue.deadline = time.monotonic() + 0.15
                    with self.assertRaisesRegex(outbox.OutboxError, "^deadline$"):
                        queue.drain(
                            server.origin, "127.0.0.1", server.server_port, queue.deadline, 1
                        )
                    mutation = (
                        "DELETE FROM captures" if acknowledged else "UPDATE captures SET category="
                    )
                    self.assertGreater(sum(sql.startswith(mutation) for sql in statements), 1)
                    self.assertFalse(queue.db.in_transaction)
                    self.assertEqual(queue.db.execute("SELECT * FROM captures").fetchall(), before)
                    self.assertEqual(len(server.received), 1)
                    holder.execute("ROLLBACK")
                    server.code = 200
                    queue.deadline = time.monotonic() + 2
                    self.assertEqual(
                        queue.drain(
                            server.origin, "127.0.0.1", server.server_port, queue.deadline, 1
                        ),
                        1,
                    )
                    self.assertEqual(queue.db.execute("SELECT * FROM captures").fetchall(), [])
                    self.assertEqual(len(server.committed), 1)
                    self.assertEqual(server.received[0][1], server.received[1][1])
                finally:
                    holder.close()
                    queue.close()

    def test_constructor_deadline_closes_partial_handles(self):
        queue = outbox.Queue(self.directory)
        queue.close()
        with self.connection(autocommit=True) as holder:
            holder.execute("BEGIN IMMEDIATE")
            incomplete = outbox.Queue.__new__(outbox.Queue)
            with self.assertRaisesRegex(outbox.OutboxError, "^deadline$"):
                incomplete.__init__(self.directory, time.monotonic() + 0.08)
            self.assertIsNone(incomplete.db)
            self.assertIsNone(incomplete.directory_fd)
            holder.execute("ROLLBACK")
        self.assertEqual(self.rows(), [])

    def test_only_verified_sqlite_contention_retries(self):
        for message in (
            "database is locked",
            "database table is locked",
            "database schema is locked: main",
        ):
            self.assertTrue(outbox.sqlite_contention(sqlite3.OperationalError(message)))
        for message in (
            "database disk image is malformed",
            "attempt to write a readonly database",
            "database is locked: unrelated failure",
            "no such table: captures",
        ):
            self.assertFalse(outbox.sqlite_contention(sqlite3.OperationalError(message)))
        for code, expected in (
            (5, True),
            (6, True),
            (5 | (1 << 8), True),
            (13, False),
            (11, False),
        ):
            error = sqlite3.OperationalError("database is locked")
            error.sqlite_errorcode = code
            self.assertEqual(outbox.sqlite_contention(error), expected)
        queue = outbox.Queue(self.directory, time.monotonic() + 2)
        try:
            with patch.object(outbox.time, "sleep") as waited:
                with self.assertRaises(sqlite3.OperationalError):
                    queue.execute("INSERT INTO missing_table VALUES(1)")
                waited.assert_not_called()
        finally:
            queue.close()

    def test_file_guards_remain_active_during_contention(self):
        queue = outbox.Queue(self.directory, time.monotonic() + 2)
        holder = sqlite3.connect(str(self.directory / outbox.DB_NAME), isolation_level=None)
        unsafe = self.directory / outbox.LOCK_NAME
        try:
            holder.execute("BEGIN IMMEDIATE")

            def change_guard(unused_delay):
                unsafe.write_text("fixture")
                unsafe.chmod(0o644)
                holder.execute("ROLLBACK")

            with patch.object(outbox.time, "sleep", side_effect=change_guard) as waited:
                with self.assertRaisesRegex(outbox.OutboxError, "^unsafe_file$"):
                    queue.enqueue("http://127.0.0.1:1", outbox.sanitize_event(event()))
                waited.assert_called_once()
            self.assertFalse(queue.db.in_transaction)
            self.assertEqual(self.rows(), [])
        finally:
            holder.close()
            queue.close()

    def test_file_guards_keep_this_process_write_lock_mid_transaction(self):
        # Closing any descriptor on the database releases this process's POSIX locks, SQLite's
        # included. A guard that opened it during a busy COMMIT let a second writer in mid-
        # transaction, which corrupted the live queue's freelist.
        queue = outbox.Queue(self.directory, time.monotonic() + 2)
        try:
            queue.execute("BEGIN IMMEDIATE")
            queue.check_files()
            self.assertFalse(
                other_process_can_write(self.directory / outbox.DB_NAME),
                "another process took the held write lock",
            )
            queue.execute("ROLLBACK")
        finally:
            queue.close()

    def test_corruption_is_recognised_by_result_code(self):
        for code, expected in ((11, True), (26, True), (11 | (1 << 8), True), (5, False)):
            error = sqlite3.DatabaseError("fixture")
            error.sqlite_errorcode = code
            self.assertEqual(outbox.sqlite_corruption(error), expected)

    def test_damaged_queue_is_rebuilt_in_place_with_every_readable_row(self):
        kept = [self.seed("http://127.0.0.1:1", event(text="kept " + str(index))) for index in range(3)]
        database = self.directory / outbox.DB_NAME
        inode = database.stat().st_ino
        break_freelist(database)

        # A large capture needs new pages, so its enqueue meets the broken freelist.
        result = self.cli("enqueue", event(text="x" * 20000))

        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stderr, b"Black Box outbox: corrupt_database_repaired.\n")
        rows = self.rows()
        self.assertEqual([row["capture_id"] for row in rows[:3]], kept)
        self.assertEqual(len(rows), 4)
        self.assertEqual(database.stat().st_ino, inode, "the queue was replaced, not repaired")
        with self.connection() as check:
            self.assertEqual(check.execute("PRAGMA integrity_check").fetchall(), [("ok",)])
        status = json.loads(self.cli("status").stdout)
        self.assertEqual(status["lastRepair"]["keptRows"], 3)
        marker = self.directory / outbox.REPAIR_NAME
        self.assertEqual(stat.S_IMODE(marker.stat().st_mode), 0o600)

    def test_file_that_is_not_a_database_is_reset_in_place(self):
        self.directory.mkdir(mode=0o700)
        database = self.directory / outbox.DB_NAME
        database.write_bytes(b"corrupt sqlite fixture")
        database.chmod(0o600)
        inode = database.stat().st_ino

        result = self.cli("enqueue", event())

        self.assertEqual(result.returncode, 0)
        if not RESETS_NON_DATABASE:
            self.assertEqual(result.stderr, b"Black Box outbox: corrupt_database.\n")
            self.assertEqual(database.read_bytes(), b"corrupt sqlite fixture")
            return
        self.assertEqual(result.stderr, b"Black Box outbox: corrupt_database_repaired.\n")
        self.assertEqual(database.stat().st_ino, inode)
        self.assertEqual(stat.S_IMODE(database.stat().st_mode), 0o600)
        self.assertEqual(len(self.rows()), 1)
        self.assertEqual(json.loads(self.cli("status").stdout)["lastRepair"]["keptRows"], 0)

    def test_no_other_process_can_write_while_the_queue_is_rebuilt(self):
        self.seed("http://127.0.0.1:1")
        database = self.directory / outbox.DB_NAME
        break_freelist(database)
        writable = []
        replace_contents = outbox.replace_contents

        def probe_around(source, db, deadline):
            writable.append(other_process_can_write(database))
            replace_contents(source, db, deadline)
            writable.append(other_process_can_write(database))

        with patch.object(outbox, "replace_contents", side_effect=probe_around):
            outcome = outbox.repair_queue(self.directory, time.monotonic() + 5)

        self.assertEqual(outcome, "repaired")
        self.assertEqual(writable, [False, False])
        self.assertTrue(other_process_can_write(database))

    def test_repair_waits_for_the_sender_lock_and_leaves_the_file(self):
        self.directory.mkdir(mode=0o700)
        database = self.directory / outbox.DB_NAME
        database.write_bytes(b"corrupt sqlite fixture")
        database.chmod(0o600)
        lock = self.directory / outbox.LOCK_NAME
        lock.touch()
        lock.chmod(0o600)

        with open(lock, "r+b") as held:
            fcntl.flock(held, fcntl.LOCK_EX)
            result = self.cli("enqueue", event())

        self.assertEqual(result.stderr, b"Black Box outbox: corrupt_database.\n")
        self.assertEqual(database.read_bytes(), b"corrupt sqlite fixture")
        self.assertFalse((self.directory / outbox.REPAIR_NAME).exists())

    def test_repair_never_resets_a_healthy_queue(self):
        captured = self.seed("http://127.0.0.1:1")

        self.assertEqual(outbox.repair_queue(self.directory, time.monotonic() + 2), "not_needed")

        self.assertEqual([row["capture_id"] for row in self.rows()], [captured])
        self.assertFalse((self.directory / outbox.REPAIR_NAME).exists())

    def test_salvage_keeps_rows_read_before_a_damaged_page(self):
        class DamagedCursor:
            closed = False

            def execute(self, unused_statement):
                yield (1,)
                yield (2,)
                raise sqlite3.DatabaseError("database disk image is malformed")

            def close(self):
                self.closed = True

        cursor = DamagedCursor()

        class Database:
            def cursor(self):
                return cursor

        self.assertEqual(outbox.salvage(Database()), [(1,), (2,)])
        self.assertTrue(cursor.closed)

    def test_cli_sustained_lock_exhausts_one_deadline_without_acceptance(self):
        queue = outbox.Queue(self.directory)
        queue.close()
        with self.connection(autocommit=True) as holder:
            holder.execute("BEGIN IMMEDIATE")
            started = time.monotonic()
            result = self.cli("enqueue", event("expired"), extra=("--max-seconds", "0.35"))
            elapsed = time.monotonic() - started
            self.assertEqual(result.returncode, 0)
            self.assertGreater(elapsed, 0.3)
            self.assertLess(elapsed, 1.5)
            self.assertTrue(b"interrupted" in result.stderr or b"deadline" in result.stderr)
            holder.execute("ROLLBACK")
        self.assertEqual(self.rows(), [])
        self.assertEqual(self.cli("enqueue", event("after-unlock")).stderr, b"")
        self.assertEqual(len(self.rows()), 1)

    def test_hook_sustained_lock_keeps_supervisor_deadline_and_reaps_children(self):
        wrapper = self.root / "bin"
        wrapper.mkdir()
        audit = self.root / "owned-child-group"
        executable = wrapper / "python3"
        executable.write_text(
            "#!" + sys.executable + "\n"
            "import os,sys\n"
            "if sys.argv[2:3] == ['enqueue']:\n"
            "    with open(os.environ['OUTBOX_GROUP_AUDIT'], 'w') as log:\n"
            "        log.write(str(os.getpgrp()))\n"
            "os.execv(sys.executable, [sys.executable] + sys.argv[1:])\n"
        )
        executable.chmod(0o700)
        env = self.env()
        env.update(PATH=str(wrapper) + os.pathsep + env["PATH"], OUTBOX_GROUP_AUDIT=str(audit))
        queue = outbox.Queue(self.directory)
        queue.close()
        with self.connection(autocommit=True) as holder:
            holder.execute("BEGIN IMMEDIATE")
            started = time.monotonic()
            process = subprocess.Popen(
                [str(HOOK), "codex"],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                env=env,
                start_new_session=True,
            )
            child = None
            try:
                process.stdin.write(
                    json.dumps({"session_id": "held-lock", "prompt": "fixture"}).encode()
                )
                process.stdin.close()
                process.stdin = None
                until = time.monotonic() + 1.5
                while child is None and time.monotonic() < until:
                    if audit.exists() and audit.read_text():
                        child = int(audit.read_text())
                    else:
                        time.sleep(0.01)
                self.assertIsNotNone(child, "supervised hook child observed")
                output, errors = process.communicate(timeout=4.5)
                self.assertEqual(process.returncode, 0)
                self.assertGreater(time.monotonic() - started, 2.5)
                self.assertLess(time.monotonic() - started, 4.5)
                with self.assertRaises(ProcessLookupError):
                    os.killpg(child, 0)
            finally:
                if process.poll() is None:
                    self.kill(process)
                holder.execute("ROLLBACK")
        self.assertEqual(self.rows(), [])

    def test_concurrent_enqueue_can_progress_while_one_sender_holds_flock(self):
        server = self.server()
        server.mode = "hold"
        self.seed(server.origin)
        sender = self.start_drain(server.origin)
        try:
            self.assertTrue(server.entered.wait(2))
            with ThreadPoolExecutor(max_workers=6) as workers:
                results = list(
                    workers.map(
                        lambda index: self.cli(
                            "enqueue", event("worker-" + str(index)), server.origin
                        ),
                        range(6),
                    )
                )
            for result in results:
                self.assertEqual((result.returncode, result.stdout, result.stderr), (0, b"", b""))
            rows = self.rows()
            self.assertEqual(len(rows), 7)
            self.assertEqual(
                {json.loads(row["event_bytes"])["clientSessionId"] for row in rows},
                {"fixture"} | {"worker-" + str(index) for index in range(6)},
            )
            accepted = {
                row["capture_id"]: b'{"captureId":"'
                + row["capture_id"].encode("ascii")
                + b'","event":'
                + row["event_bytes"]
                + b"}"
                for row in rows
            }
            self.assertEqual(len(accepted), 7)
            self.assertTrue(all(outbox.canonical_uuid(capture_id) for capture_id in accepted))
            self.assertEqual(len(server.received), 1)
            self.assertIsNone(sender.poll())
        finally:
            server.release.set()
            output, errors = sender.communicate(timeout=5)
        self.assertEqual((sender.returncode, errors), (0, b""))
        self.assertEqual(json.loads(output), {"sent": 7})
        result = self.cli("drain", origin=server.origin)
        self.assertEqual((result.returncode, result.stderr), (0, b""))
        self.assertEqual(json.loads(result.stdout), {"sent": 0})
        self.assertEqual(self.rows(), [])
        self.assertEqual(
            {capture_id: receipt[0] for capture_id, receipt in server.committed.items()}, accepted
        )
        self.assertEqual(len(server.received), 7)

    def test_quota_is_atomic_never_evicts_and_checks_logical_bytes(self):
        queue = outbox.Queue(self.directory)
        try:
            data = outbox.sanitize_event(event())
            queue.db.execute("BEGIN IMMEDIATE")
            queue.db.executemany(
                """INSERT INTO captures(origin,capture_id,event_bytes,sanitizer_version,created_at,logical_bytes)
                VALUES(?,?,?,?,?,?)""",
                (
                    ("http://127.0.0.1:1", str(uuid.uuid4()), data, 1, time.time(), len(data) + 64)
                    for unused in range(outbox.MAX_QUEUE_ROWS - 1)
                ),
            )
            queue.db.execute("COMMIT")
        finally:
            queue.close()
        with ThreadPoolExecutor(max_workers=5) as workers:
            results = list(
                workers.map(
                    lambda index: self.cli("enqueue", event("quota-" + str(index))), range(5)
                )
            )
        self.assertEqual(len(self.rows()), outbox.MAX_QUEUE_ROWS)
        # Contenders may hit the bounded SQLite busy timeout before observing the full queue.
        # Verify the quota response after contention, independently of process scheduling.
        self.assertTrue(all(result.returncode == 0 for result in results))
        self.assertIn(b"queue_full", self.cli("enqueue", event("after contention")).stderr)
        self.assertEqual(len(self.rows()), outbox.MAX_QUEUE_ROWS)
        with self.connection() as database, database:
            database.execute("DELETE FROM captures WHERE id != (SELECT min(id) FROM captures)")
            database.execute("UPDATE captures SET logical_bytes=?", (outbox.MAX_QUEUE_BYTES - 1,))
        result = self.cli("enqueue", event("byte quota"))
        self.assertIn(b"queue_full", result.stderr)
        self.assertEqual(len(self.rows()), 1)

    def test_kill_before_and_during_ack_retains_row_then_deduplicates(self):
        for mode in ("hold", "partial"):
            with self.subTest(mode=mode):
                server = self.server()
                server.mode = mode
                self.seed(server.origin, event(mode))
                sender = self.start_drain(server.origin)
                signal_event = server.entered if mode == "hold" else server.partial
                self.assertTrue(signal_event.wait(2))
                self.kill(sender)
                self.assertEqual(len(self.rows()), 1)
                server.release.set()
                server.mode = "ok"
                self.cli("drain", origin=server.origin)
                self.assertEqual(self.rows(), [])
                self.assertEqual(len(server.committed), 1)
                self.assertEqual(server.received[0][1], server.received[1][1])

    def test_kill_after_ack_before_local_delete_retains_recoverable_row(self):
        server = self.server()
        server.mode = "hold"
        self.seed(server.origin)
        sender = self.start_drain(server.origin)
        self.assertTrue(server.entered.wait(2))
        # A real competing SQLite writer blocks only the acknowledgement-delete transaction.
        with self.connection(autocommit=True) as database:
            database.execute("BEGIN IMMEDIATE")
            server.release.set()
            self.assertTrue(server.ack_sent.wait(2))
            self.kill(sender)
            database.execute("ROLLBACK")
        self.assertEqual(len(self.rows()), 1)
        server.mode = "ok"
        self.cli("drain", origin=server.origin)
        self.assertEqual(self.rows(), [])
        self.assertEqual(len(server.committed), 1)

    @contextlib.contextmanager
    def held_sender(self):
        queue = outbox.Queue(self.directory)
        queue.close()
        descriptor = os.open(self.directory / outbox.LOCK_NAME, os.O_RDWR | os.O_CREAT, 0o600)
        try:
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
            yield
        finally:
            os.close(descriptor)

    def test_actual_hook_projects_transcript_path_with_explicit_precedence(self):
        cases = (
            (
                {
                    "transcript_path": "/fixture/snake.jsonl",
                    "transcriptPath": "/fixture/camel.jsonl",
                },
                "/fixture/snake.jsonl",
            ),
            ({"transcriptPath": "/fixture/camel.jsonl"}, "/fixture/camel.jsonl"),
            (
                {"transcript_path": " \t", "transcriptPath": "/fixture/camel.jsonl"},
                "/fixture/camel.jsonl",
            ),
            (
                {"transcript_path": 7, "transcriptPath": "/fixture/camel.jsonl"},
                "/fixture/camel.jsonl",
            ),
            ({"transcript_path": " /fixture/space name.jsonl "}, " /fixture/space name.jsonl "),
            ({"transcript_path": "x" * 4096}, "x" * 4096),
            ({"transcript_path": "x" * 4097, "transcriptPath": "/fixture/camel.jsonl"}, None),
            (
                {
                    "transcript_path": "/fixture/nu\x00l.jsonl",
                    "transcriptPath": "/fixture/camel.jsonl",
                },
                None,
            ),
            ({"transcript_path": None, "transcriptPath": ["not a path"]}, None),
            ({"agent_transcript_path": "/fixture/child.jsonl"}, None),
            ({}, None),
        )
        with self.held_sender():
            for fields, expected in cases:
                with self.subTest(fields=fields):
                    previous_count = len(self.rows())
                    result = self.hook(
                        {
                            "session_id": "main",
                            "hook_event_name": "Stop",
                            "last_assistant_message": "Useful answer",
                            **fields,
                        },
                        source="claude",
                    )
                    self.assertEqual(result.returncode, 0)
                    self.assertEqual(result.stderr, "")
                    rows = self.rows()
                    self.assertEqual(
                        len(rows), previous_count + 1, "each hook must retain a new capture"
                    )
                    row = rows[-1]
                    stored = json.loads(row["event_bytes"])
                    self.assertEqual(row["attempts"], 0)
                    self.assertEqual(
                        stored["metadata"],
                        {} if expected is None else {"transcript_path": expected},
                    )
                    self.assertEqual(stored["text"], "Useful answer")
                    self.assertEqual(stored["clientSessionId"], "main")

    def test_actual_child_hook_uses_only_child_locator_and_keeps_lineage(self):
        with self.held_sender():
            for event_type in ("SubagentStart", "subagent_stop"):
                for fields, expected in (
                    ({}, None),
                    (
                        {
                            "agent_transcript_path": "/fixture/child.jsonl",
                            "agentTranscriptPath": "/fixture/other.jsonl",
                        },
                        "/fixture/child.jsonl",
                    ),
                    (
                        {
                            "agent_transcript_path": "",
                            "agentTranscriptPath": "/fixture/camel-child.jsonl",
                        },
                        "/fixture/camel-child.jsonl",
                    ),
                    (
                        {
                            "agent_transcript_path": False,
                            "agentTranscriptPath": "/fixture/camel-child.jsonl",
                        },
                        "/fixture/camel-child.jsonl",
                    ),
                ):
                    with self.subTest(event_type=event_type, fields=fields):
                        previous_count = len(self.rows())
                        result = self.hook(
                            {
                                "session_id": "parent",
                                "hook_event_name": event_type,
                                "agent_id": "child",
                                "agent_type": "Explore",
                                "last_assistant_message": "Useful answer",
                                "transcript_path": "/fixture/parent.jsonl",
                                **fields,
                            },
                            source="claude",
                        )
                        self.assertEqual(result.returncode, 0)
                        self.assertEqual(result.stderr, "")
                        rows = self.rows()
                        self.assertEqual(
                            len(rows),
                            previous_count + 1,
                            "each child hook must retain a new capture",
                        )
                        row = rows[-1]
                        stored = json.loads(row["event_bytes"])
                        metadata = {
                            "agentId": "child",
                            "agentType": "Explore",
                            "parentClientSessionId": "parent",
                        }
                        if expected is not None:
                            metadata["transcript_path"] = expected
                        self.assertEqual(stored["metadata"], metadata)
                        self.assertEqual(stored["clientSessionId"], "parent:child")
                        self.assertEqual(row["attempts"], 0)
            self.hook(
                {
                    "session_id": "parent",
                    "hook_event_name": "SubagentStop",
                    "transcript_path": "/fixture/parent.jsonl",
                    "agent_transcript_path": "/fixture/child.jsonl",
                }
            )
            stored = json.loads(self.rows()[-1]["event_bytes"])
            self.assertEqual(stored["clientSessionId"], "parent")
            self.assertEqual(stored["metadata"], {"transcript_path": "/fixture/parent.jsonl"})

    def test_actual_hook_omits_secret_locator_without_losing_capture_or_leaking_to_queue(self):
        secret = "sk-" + "x" * 24
        with self.held_sender():
            self.hook(
                {
                    "session_id": "parent",
                    "hook_event_name": "SubagentStop",
                    "agent_id": "child",
                    "last_assistant_message": "Keep this answer",
                    "agent_transcript_path": "/fixture/" + secret + "/child.jsonl",
                    "agentTranscriptPath": "/fixture/lower-priority.jsonl",
                }
            )
        row = self.rows()[0]
        stored = json.loads(row["event_bytes"])
        self.assertEqual(stored["text"], "Keep this answer")
        self.assertEqual(stored["clientSessionId"], "parent:child")
        self.assertEqual(
            stored["metadata"],
            {"agentId": "child", "agentType": "", "parentClientSessionId": "parent"},
        )
        self.assertNotIn(
            secret.encode(), b"".join(path.read_bytes() for path in self.directory.iterdir())
        )

    def test_optional_top_level_transcript_locator_is_omitted_not_rewritten_or_rejected(self):
        secret_path = "/fixture/sk-" + "x" * 24 + "/session.jsonl"
        for key in ("transcript_path", "transcriptPath"):
            for value in (
                None,
                False,
                7,
                [],
                {},
                "",
                " \t",
                "x" * 4097,
                "nu\x00l",
                secret_path,
                "/fixture/password=fake-sentinel/session.jsonl",
            ):
                with self.subTest(key=key, value=value):
                    payload = event()
                    payload["metadata"] = {
                        key: value,
                        "parentClientSessionId": "parent",
                        "note": "keep",
                    }
                    stored = json.loads(outbox.sanitize_event(payload))
                    self.assertEqual(
                        stored["metadata"], {"parentClientSessionId": "parent", "note": "keep"}
                    )
                    self.assertEqual(stored["text"], payload["text"])
        payload = event()
        payload["metadata"] = {"transcript_path": " /fixture/space name.jsonl "}
        self.assertEqual(
            json.loads(outbox.sanitize_event(payload))["metadata"], payload["metadata"]
        )

    def test_transcript_locator_exception_does_not_change_nested_tool_or_identity_rules(self):
        secret_path = "/fixture/sk-" + "x" * 24 + "/session.jsonl"
        payload = event()
        payload["metadata"] = {"nested": {"transcript_path": secret_path}}
        payload["toolInput"] = {"transcript_path": secret_path}
        payload["toolOutput"] = {"transcriptPath": 7}
        stored = json.loads(outbox.sanitize_event(payload))
        self.assertEqual(
            stored["metadata"]["nested"]["transcript_path"], "/fixture/[REDACTED]/session.jsonl"
        )
        self.assertEqual(
            stored["toolInput"]["transcript_path"], "/fixture/[REDACTED]/session.jsonl"
        )
        self.assertEqual(stored["toolOutput"], {"transcriptPath": 7})
        payload["toolInput"] = {"path": secret_path}
        with self.assertRaisesRegex(outbox.OutboxError, "unsafe_identity"):
            outbox.sanitize_event(payload)

    def test_actual_hook_normalizes_non_json_and_large_text_without_raw_payload(self):
        result = self.hook("password=supersecret123 " + "x" * 70000)
        self.assertEqual(result.returncode, 0)
        stored = json.loads(self.rows()[0]["event_bytes"])
        self.assertEqual(stored["eventType"], "RawText")
        self.assertTrue(stored["text"].startswith("password=[REDACTED]"))
        self.assertTrue(stored["text"].endswith("…[truncated]"))
        self.assertEqual(stored["metadata"], {})

    def test_actual_durable_hook_keeps_legacy_role_and_tool_precedence(self):
        server = self.server()
        cases = (
            ("UserPromptSubmit", "user"),
            ("user_prompt_submit", "user"),
            ("beforeSubmitPrompt", "user"),
            ("Stop", "assistant"),
            ("AssistantMessage", "assistant"),
            ("pre-tool-use", "tool"),
            ("POST_TOOL_USE", "tool"),
            ("Notification", "agent"),
        )
        for event_type, role in cases:
            payload = {
                "session_id": "role-fixture",
                "hook_event_name": event_type,
                "message": "text",
                "tool_input": {"command": "echo fixture"},
                "tool_response": {"stdout": "preferred"},
                "tool_output": {"stdout": "lower priority"},
            }
            self.hook(payload, server.origin)
            normalized = json.loads(server.received[-1][1])["event"]
            self.assertEqual(normalized["role"], role)
            self.assertEqual(normalized["eventType"], event_type)
            self.assertEqual(normalized["toolInput"], {"command": "echo fixture"})
            self.assertEqual(normalized["toolOutput"], {"stdout": "preferred"})
        self.assertEqual(self.rows(), [])

    def test_failed_command_keeps_the_error_through_durable_delivery(self):
        server = self.server()
        self.hook(
            {
                "session_id": "failed-command",
                "hook_event_name": "post_tool_use_failure",
                "tool_name": "Bash",
                "tool_use_id": "call",
                "error": "fixture failed",
            },
            server.origin,
            source="claude",
        )
        event = json.loads(server.received[-1][1])["event"]
        self.assertEqual(event["role"], "tool")
        self.assertEqual(event["toolOutput"], {"error": "fixture failed"})
        self.assertEqual(event["metadata"], {"tool_use_id": "call"})
        self.assertIsNone(event["text"])
        self.assertEqual(self.rows(), [])

    def test_post_tool_output_preserves_results_and_provenance_without_queueing_raw_fields(self):
        server = self.server()
        for source, output_fields, expected in (
            ("claude", {"tool_response": {"stdout": "body"}}, {"stdout": "body"}),
            ("codex", {"toolResponse": False}, False),
            (
                " \tAntiGravity\r",
                {"result": False, "error": None},
                {"result": False, "error": None},
            ),
            (
                "antigravity",
                {"error": "failed", "tool_output": {"error": "failed"}},
                {"error": "failed"},
            ),
            (
                "antigravity",
                {"result": [], "tool_output": "separate"},
                {"result": [], "toolOutput": "separate"},
            ),
        ):
            self.hook(
                {
                    "session_id": "post-tool",
                    "hook_event_name": "post_tool_use",
                    "duration_ms": 0,
                    "prompt_id": "prompt",
                    "tool_use_id": "call",
                    "unknown": "raw-only",
                    **output_fields,
                },
                server.origin,
                source=source,
            )
            event = json.loads(server.received[-1][1])["event"]
            self.assertEqual(event["toolOutput"], expected)
            self.assertIsNone(event["text"])
            self.assertEqual(
                event["metadata"],
                {
                    "duration_ms": 0,
                    "prompt_id": "prompt",
                    "tool_use_id": "call",
                },
            )

    def test_actual_hook_preserves_identity_delimiters_and_command_substitution_trimming(self):
        payload = {
            "hook_event_name": "SubagentStop\n\n",
            "session_id": "par\x00ent\ninside\n\n",
            "turn_id": "turn\ninside\n\n",
            "cwd": "/fixture/café\ninside\n\n",
            "tool_name": "Read\ninside\n\n",
            "agent_id": "chi\x00ld\n\n",
            "agent_type": "Explore\ninside\n\n",
            "last_assistant_message": "Answer with an interior\nline.\n\n",
        }
        server = self.server()
        result = self.hook(payload, server.origin, source="claude")
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stderr, "")
        stored = json.loads(server.received[0][1])["event"]
        self.assertEqual(stored["eventType"], "SubagentStop")
        self.assertEqual(stored["clientSessionId"], "parent\ninside:child")
        self.assertEqual(stored["turnId"], "turn\ninside")
        self.assertEqual(stored["cwd"], "/fixture/café\ninside")
        self.assertEqual(stored["toolName"], "Read\ninside")
        self.assertEqual(stored["role"], "assistant")
        self.assertEqual(stored["text"], "Answer with an interior\nline.")
        self.assertEqual(
            stored["metadata"],
            {
                "agentId": "child",
                "agentType": "Explore\ninside",
                "parentClientSessionId": "parent\ninside",
            },
        )

    def test_actual_hook_keeps_numeric_identity_and_empty_alias_precedence(self):
        server = self.server()
        result = self.hook(
            {
                "hook_event_name": "Stop",
                "session_id": 42,
                "sessionId": "lower-priority",
                "turn_id": 0,
                "cwd": 7,
                "tool_name": "",
                "toolName": "lower-priority",
                "last_assistant_message": "done",
            },
            server.origin,
        )
        self.assertEqual(result.returncode, 0)
        stored = json.loads(server.received[0][1])["event"]
        self.assertEqual(stored["clientSessionId"], "42")
        self.assertEqual(stored["turnId"], "0")
        self.assertEqual(stored["cwd"], "7")
        self.assertIsNone(stored["toolName"])


if __name__ == "__main__":
    unittest.main()
