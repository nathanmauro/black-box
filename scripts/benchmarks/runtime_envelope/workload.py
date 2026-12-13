"""Concurrent HTTP clients and cursor verification for the synthetic runtime workload."""

import base64
import concurrent.futures
import gzip
import http.client
import json
import math
import socket
import threading
import time
import urllib.parse
import uuid
from collections import Counter, defaultdict

from fixture import GRAPH, LONG_SESSION, VECTORS

GRAPH_ROUTE = (
    "/api/projects/" + base64.urlsafe_b64encode(GRAPH.encode()).decode().rstrip("=") + "/graph"
)
RECALL_ROUTE = "/api/recall?" + urllib.parse.urlencode(
    {
        "project": VECTORS,
        "query": "unworded semantic fixture concept",
        "kinds": "observation",
        "withinHours": 168,
        "limit": 5,
    }
)
TRANSCRIPT_ROUTE = f"/api/sessions/{LONG_SESSION}/transcript?limit=100"


class Client:
    def __init__(self, port):
        self.port = port
        self.threads = threading.local()
        self.connections = []

    def request(self, path, payload=None, headers=None):
        cx = getattr(self.threads, "connection", None)
        if cx is None:
            cx = http.client.HTTPConnection("127.0.0.1", self.port, timeout=8)
            self.threads.connection = cx
            self.connections.append(cx)
        request_headers = {"Accept-Encoding": "gzip", "Content-Type": "application/json"}
        request_headers.update(headers or {})
        body = json.dumps(payload).encode() if payload is not None else None
        try:
            cx.request("POST" if body is not None else "GET", path, body, request_headers)
            response = cx.getresponse()
            raw = response.read()
            if response.getheader("Content-Encoding") == "gzip":
                raw = gzip.decompress(raw)
            return response.status, (json.loads(raw) if raw else None), response.getheader("ETag")
        except (OSError, http.client.HTTPException):
            cx.close()
            raise

    def close(self):
        for connection in self.connections:
            connection.close()


class Observer(threading.Thread):
    def __init__(self, port, cursor):
        super().__init__(daemon=True)
        self.port = port
        self.cursor = cursor
        self.ids = set()
        self.ready = threading.Event()
        self.finishing = False
        self.sock = None
        self.error = None
        self.resets = 0

    def run(self):
        cx = http.client.HTTPConnection("127.0.0.1", self.port, timeout=90)
        headers = {"Accept": "text/event-stream"}
        if self.cursor:
            headers["Last-Event-ID"] = self.cursor
        try:
            cx.request("GET", "/api/stream", headers=headers)
            self.sock = cx.sock
            response = cx.getresponse()
            if response.status != 200:
                raise ValueError(f"SSE returned {response.status}")
            self.ready.set()
            event, cursor = None, None
            for raw in response:
                line = raw.decode().rstrip("\r\n")
                if line.startswith("event:"):
                    event = line[6:].strip()
                    self.resets += int(event == "replay.reset")
                elif line.startswith("id:"):
                    cursor = line[3:].strip()
                elif line.startswith("data:") and event == "event.appended":
                    self.ids.add(json.loads(line[5:])["id"])
                elif not line:
                    self.cursor = cursor or self.cursor
                    event, cursor = None, None
            if not self.finishing:
                self.error = "unexpected end of event stream"
        except (OSError, ValueError, http.client.HTTPException) as exc:
            if not self.finishing:
                self.error = str(exc)
        finally:
            cx.close()

    def stop(self):
        self.finishing = True
        if self.sock is not None:
            try:
                self.sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
        self.join(timeout=5)
        if self.is_alive():
            raise RuntimeError("fixture SSE observer failed to close")


def capture(sequence, phase):
    body = {
        "source": "benchmark",
        "clientSessionId": f"hook-{sequence % 8}",
        "cwd": GRAPH,
        "eventType": "PostToolUse",
        "role": "tool",
        "toolName": "Bash",
        "toolInput": {"command": "echo local fixture"},
        "toolOutput": {"stdout": "synthetic output " * 32, "exit_code": 0},
        "metadata": {"provider": "codex", "fixturePhase": phase, "fixtureSequence": sequence},
    }
    if sequence % 100 == 0:
        body.update(eventType="Observation", role="assistant", text="Synthetic hook observation")
    return {
        "captureId": str(uuid.uuid5(uuid.NAMESPACE_URL, f"blackbox/envelope/{phase}/{sequence}")),
        "event": body,
    }


def check_semantic(result):
    return bool(
        result
        and result.get("mode") == "hybrid"
        and any((item.get("score") or 0) > 0 for item in result.get("items", []))
    )


def warm(client, observer, phase):
    observer.start()
    for i in range(4):
        code, _, _ = client.request("/api/events/idempotent", capture(10000 + i, phase + "-warm"))
        if code != 200:
            raise RuntimeError(f"warmup capture returned {code}")
        for route in (GRAPH_ROUTE, TRANSCRIPT_ROUTE, RECALL_ROUTE):
            code, result, _ = client.request(route)
            if code != 200:
                raise RuntimeError(f"warmup route returned {code}")
            if route == RECALL_ROUTE and not check_semantic(result):
                raise RuntimeError(
                    f"semantic fixture was not selected (mode={result.get('mode')}, count={result.get('count')})"
                )
    if not observer.ready.wait(5):
        raise RuntimeError(f"SSE never became ready: {observer.error}")


def quantile(values, fraction):
    return round(sorted(values)[max(0, math.ceil(len(values) * fraction) - 1)], 2)


def exercise(client, seconds, phase):
    samples = defaultdict(list)
    statuses = defaultdict(Counter)
    queues = defaultdict(list)
    event_ids = set()
    tag = client.request(GRAPH_ROUTE)[2]
    if not tag:
        raise RuntimeError("graph fixture did not return a validator")

    def execute(role, sequence, scheduled):
        queued = (time.monotonic() - scheduled) * 1000
        try:
            if role == "capture":
                code, data, _ = client.request("/api/events/idempotent", capture(sequence, phase))
                identity = data.get("eventId") if code == 200 else None
            elif role == "graph":
                code, _, _ = client.request(
                    GRAPH_ROUTE, headers={"If-None-Match": tag} if sequence % 2 else {}
                )
                identity = None
            elif role == "recall":
                code, data, _ = client.request(RECALL_ROUTE)
                identity = None
                if code == 200 and not check_semantic(data):
                    code = "semantic-miss"
            else:
                code, _, _ = client.request(TRANSCRIPT_ROUTE)
                identity = None
        except (ValueError, OSError, http.client.HTTPException) as exc:
            code, identity = type(exc).__name__, None
        return role, str(code), (time.monotonic() - scheduled) * 1000, queued, identity

    start = time.monotonic()
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as workers:
        futures = []
        for tick in range(seconds * 2):
            scheduled = start + tick / 2
            time.sleep(max(0, scheduled - time.monotonic()))
            # Four hook captures, two semantic recalls, two graph reads and one transcript page/second.
            for i in range(2):
                futures.append(workers.submit(execute, "capture", tick * 2 + i, scheduled))
            for role in ("recall", "graph"):
                futures.append(workers.submit(execute, role, tick, scheduled))
            if tick % 2 == 0:
                futures.append(workers.submit(execute, "transcript", tick, scheduled))
        for future in futures:
            role, code, duration, queued, identity = future.result()
            queues[role].append(queued)
            statuses[role][code] += 1
            samples[role].append(duration)
            if identity:
                event_ids.add(identity)
    return {
        "elapsed_seconds": round(time.monotonic() - start, 2),
        "requests": {
            role: {
                "count": len(times),
                "p50_ms": quantile(times, 0.5),
                "p95_ms": quantile(times, 0.95),
                "queue_p95_ms": quantile(queues[role], 0.95),
                "max_ms": round(max(times), 2),
                "statuses": dict(statuses[role]),
            }
            for role, times in samples.items()
        },
    }, event_ids
