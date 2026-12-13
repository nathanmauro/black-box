#!/usr/bin/env python3
"""Compare JVM settings using identical synthetic SQLite fixtures and isolated process restarts."""

import argparse
import contextlib
import hashlib
import json
import os
import re
import shutil
import socket
import sqlite3
import statistics
import subprocess
import sys
import threading
import time
import uuid
from dataclasses import dataclass
from pathlib import Path

from fixture import DIMENSIONS, EVENT_VECTORS, MODEL, SUMMARY_VECTORS, populate
from workload import Client, Observer, capture, exercise, warm


@dataclass(frozen=True)
class Profile:
    heap_mib: int
    collector: str | None = None
    processors: int | None = None

    def flags(self):
        flags = [f"-Xmx{self.heap_mib}m"]
        if self.collector:
            flags.append(f"-XX:+Use{self.collector}GC")
        if self.processors:
            flags.append(f"-XX:ActiveProcessorCount={self.processors}")
        return flags


PROFILES = {
    "default512": Profile(512),
    "g1_512": Profile(512, "G1"),
    "g1_256": Profile(256, "G1"),
    "serial256": Profile(256, "Serial"),
    "serial512": Profile(512, "Serial"),
    "g1_512_cpu4": Profile(512, "G1", 4),
}
MATRICES = {
    "pair": ("default512", "serial256"),
    "crossed": ("g1_512", "serial256", "g1_512_cpu4", "g1_256", "serial512"),
    "processors": ("g1_512", "g1_512_cpu4"),
}


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def app_options(database):
    return [
        "--spring.profiles.active=offline",
        f"--spring.datasource.url=jdbc:sqlite:{database}",
        "--sba.storage.backend=sqlite",
        "--sba.memory.vector.sqlite-vec-path=",
        "--sba.diagnostics.backup-dir=",
        "--sba.summary.backend=none",
        "--sba.elasticsearch.enabled=false",
        "--sba.local-ai.enabled=false",
        "--sba.ask.embedding-enabled=false",
        "--sba.continuation.synthesis.enabled=false",
        "--logging.level.root=WARN",
    ]


def seed(jar, folder):
    db = folder / "seed.db"
    cli = [shutil.which("java"), "-jar", str(jar), "sessions", "--limit=1", *app_options(db)]
    with (folder / "seed.log").open("wb") as log:
        subprocess.run(cli, cwd=folder, stdout=log, stderr=subprocess.STDOUT, check=True)
        counts = populate(db)
        # Complete the same startup migrations before every measured copy.
        subprocess.run(cli, cwd=folder, stdout=log, stderr=subprocess.STDOUT, check=True)
    if counts != {"event": EVENT_VECTORS, "session_summary": SUMMARY_VECTORS}:
        raise RuntimeError(f"incomplete vector fixture: {counts}")
    return db


@contextlib.contextmanager
def service(label, argv, folder):
    configured = os.environ.get("BLACKBOX_BENCH_SERVICE_MANAGER")
    if configured:
        manager = shutil.which(configured)
        if not manager:
            raise ValueError("configured benchmark service manager is unavailable")
        subprocess.run([manager, "up", label, "--", *argv], check=True, capture_output=True)
        try:
            yield None
        finally:
            subprocess.run([manager, "down", label], check=True, capture_output=True)
    else:
        # Ordinary foreground CI test harness: own and reap this specific child on every exit path.
        with (folder / (label + ".log")).open("wb") as log:
            child = subprocess.Popen(argv, cwd=folder, stdout=log, stderr=subprocess.STDOUT)
            try:
                yield child.pid
            finally:
                child.terminate()
                try:
                    child.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait()


def wait_ready(client):
    started = time.monotonic()
    while time.monotonic() - started < 45:
        try:
            if client.request("/actuator/health")[0] == 200:
                return round(time.monotonic() - started, 3)
        except (ValueError, OSError):
            pass
        time.sleep(0.15)
    raise RuntimeError("disposable server failed to become ready")


def listener_pid(port):
    ids = subprocess.check_output(
        ["lsof", "-nP", f"-iTCP:{port}", "-sTCP:LISTEN", "-t"], text=True
    ).split()
    if len(set(ids)) != 1:
        raise RuntimeError("unable to identify the unique fixture listener")
    return int(ids[0])


def memory_sample(pid, client):
    code, data, _ = client.request("/actuator/metrics/jvm.memory.used?tag=area:heap")
    if code != 200:
        raise RuntimeError(f"JVM heap metrics returned {code}")
    rss_kib = int(subprocess.check_output(["ps", "-p", str(pid), "-o", "rss="], text=True))
    return {
        "rss_mib": round(rss_kib / 1024, 2),
        "heap_used_mib": round(data["measurements"][0]["value"] / 1048576, 2),
    }


def gc_report(path, start_byte=0, stop_byte=None):
    with path.open("rb") as stream:
        stream.seek(start_byte)
        lines = (
            stream.read(-1 if stop_byte is None else stop_byte - start_byte).decode().splitlines()
        )
    collectors = [line.split("Using ", 1)[1] for line in lines if "Using " in line]
    pauses = [
        float(match.group(1))
        for line in lines
        if "Pause " in line
        if (match := re.search(r" ([0-9.]+)ms$", line))
    ]
    return {
        **({"collector": collectors[0]} if collectors else {}),
        "count": len(pauses),
        "total_pause_ms": round(sum(pauses), 2),
        "max_pause_ms": max(pauses, default=0),
    }


def run_half(jar, db, folder, profile, model_port, phase, seconds, previous):
    port = free_port()
    run_id = uuid.uuid4().hex
    label = f"bb-envelope-{port}"
    gc_log = folder / (phase + "-gc.log")
    argv = [
        shutil.which("java"),
        *PROFILES[profile].flags(),
        f"-Xlog:gc:file={gc_log}:uptime",
        "-jar",
        str(jar),
        *app_options(db),
        f"--server.port={port}",
        "--server.address=127.0.0.1",
        "--management.endpoints.web.exposure.include=health,metrics,info",
        "--management.info.env.enabled=true",
        f"--info.fixtureid={run_id}",
        "--sba.memory.embedding.enabled=true",
        f"--sba.memory.embedding.model={MODEL}",
        f"--sba.memory.embedding.dimensions={DIMENSIONS}",
        f"--sba.memory.embedding.base-url=http://127.0.0.1:{model_port}",
    ]
    with service(label, argv, folder) as child_pid:
        client = Client(port)
        observer = Observer(port, previous)
        sampler = None
        stop_samples = threading.Event()
        samples, errors = [], []
        try:
            startup = wait_ready(client)
            code, info, _ = client.request("/actuator/info")
            if code != 200 or info.get("fixtureid") != run_id:
                raise RuntimeError("listener identity does not match this disposable fixture")
            pid = child_pid or listener_pid(port)
            missing = set()
            if previous:
                code, result, _ = client.request(
                    "/api/events/idempotent", capture(50001, phase + "-gap")
                )
                if code != 200:
                    raise RuntimeError("restart gap marker was not recorded")
                missing.add(result["eventId"])
            warm(client, observer, phase)
            flags = subprocess.check_output(["jcmd", str(pid), "VM.flags"], text=True)
            heap_cap = int(re.search(r"-XX:MaxHeapSize=(\d+)", flags).group(1)) // 1048576
            code, data, _ = client.request("/actuator/metrics/system.cpu.count")
            if code != 200:
                raise RuntimeError(f"JVM processor count returned {code}")
            processors = int(data["measurements"][0]["value"])
            load_start = os.getloadavg()[0]
            initial = memory_sample(pid, client)
            gc_start = gc_log.stat().st_size

            def sample():
                metrics = Client(port)
                try:
                    while not stop_samples.wait(1):
                        samples.append(memory_sample(pid, metrics))
                except (OSError, ValueError, RuntimeError) as exc:
                    errors.append(str(exc))
                finally:
                    metrics.close()

            sampler = threading.Thread(target=sample, daemon=True)
            sampler.start()
            measured, ids = exercise(client, seconds, phase)
            expected = ids | missing
            deadline = time.monotonic() + 8
            while not expected.issubset(observer.ids) and time.monotonic() < deadline:
                time.sleep(0.05)
            stop_samples.set()
            sampler.join(timeout=10)
            # Main-thread HTTP was idle throughout the load. Measure with a fresh connection.
            final_metrics = Client(port)
            try:
                samples.append(memory_sample(pid, final_metrics))
            finally:
                final_metrics.close()
            gc_end = gc_log.stat().st_size
            measured.update(
                {
                    "phase": phase,
                    "ready_seconds": startup,
                    "heap_cap_mib": heap_cap,
                    "active_processors": processors,
                    "host_load_1m_start": load_start,
                    "host_load_1m_end": os.getloadavg()[0],
                    "post_warmup": initial,
                    "memory_samples": len(samples),
                    "peak": {key: max(row[key] for row in [initial, *samples]) for key in initial},
                    "median": {
                        key: statistics.median(row[key] for row in [initial, *samples])
                        for key in initial
                    },
                    "captured": len(ids),
                    "sse_confirmed": len(expected & observer.ids),
                    "sse_expected": len(expected),
                    "sse_resets": observer.resets,
                    "sse_error": observer.error,
                    "metric_errors": errors,
                }
            )
            cursor = observer.cursor
            (folder / (phase + "-memory.json")).write_text(json.dumps(samples))
        finally:
            stop_samples.set()
            if sampler is not None:
                sampler.join(timeout=10)
            if observer.ident is not None:
                observer.stop()
            client.close()
    measured["gc_lifetime"] = gc_report(gc_log)
    measured["gc_measured"] = gc_report(gc_log, gc_start, gc_end)
    return measured, cursor


def run_case(jar, seed_db, folder, profile, model_port, seconds):
    folder.mkdir()
    db = folder / "fixture.db"
    with contextlib.closing(sqlite3.connect(f"file:{seed_db}?mode=ro", uri=True)) as src:
        with contextlib.closing(sqlite3.connect(db)) as dst:
            src.backup(dst)
    halves = []
    cursor = None
    for phase in ("initial", "restart"):
        measured, cursor = run_half(jar, db, folder, profile, model_port, phase, seconds, cursor)
        halves.append(measured)
        if not cursor:
            raise RuntimeError("event stream returned no durable cursor")
    with contextlib.closing(sqlite3.connect(f"file:{db}?mode=ro", uri=True)) as cx:
        persisted = cx.execute("""SELECT count(*) FROM agent_events WHERE source='benchmark'
            AND json_extract(metadata_json,'$.fixturePhase') IN ('initial','restart')""").fetchone()[
            0
        ]
    result = {"profile": profile, "halves": halves, "persisted_measurement_captures": persisted}
    (folder / "result.json").write_text(json.dumps(result, indent=2))
    print(profile, "persisted", persisted, "SSE", [h["sse_confirmed"] for h in halves], flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument(
        "--output", type=Path, required=True, help="new directory for the report and disposable DBs"
    )
    parser.add_argument(
        "--seconds", type=int, default=120, help="scheduled traffic per server lifetime"
    )
    parser.add_argument(
        "--rounds",
        type=int,
        default=2,
        help="repeat the matrix, reversing order on alternate rounds",
    )
    parser.add_argument("--matrix", choices=MATRICES, default="pair")
    args = parser.parse_args()
    if args.seconds < 2 or args.rounds < 1:
        parser.error("--seconds must be at least two and --rounds must be positive")
    folder = args.output.resolve()
    folder.mkdir()
    jar = args.jar.resolve(strict=True)
    db = seed(jar, folder)
    model_port = free_port()
    results = []
    with service(
        f"bb-envelope-embedder-{model_port}",
        [sys.executable, str(Path(__file__).with_name("fixture.py").resolve()), str(model_port)],
        folder,
    ):
        for run in range(args.rounds):
            order = MATRICES[args.matrix]
            profiles = order if run % 2 == 0 else reversed(order)
            for profile in profiles:
                results.append(
                    run_case(
                        jar, db, folder / f"{run}-{profile}", profile, model_port, args.seconds
                    )
                )
    with jar.open("rb") as binary:
        digest = hashlib.file_digest(binary, "sha256").hexdigest()
    report = {
        "jar_sha256": digest,
        "java": subprocess.run(
            ["java", "-version"], capture_output=True, text=True, check=True
        ).stderr.splitlines()[0],
        "seconds_per_lifetime": args.seconds,
        "rounds": args.rounds,
        "matrix": args.matrix,
        "host_logical_processors": os.cpu_count(),
        "results": results,
    }
    (folder / "report.json").write_text(json.dumps(report, indent=2))
    for run in results:
        expected = PROFILES[run["profile"]]
        for part in run["halves"]:
            valid = all(
                set(route["statuses"]) <= ({"200", "304"} if name == "graph" else {"200"})
                for name, route in part["requests"].items()
            )
            if (
                not valid
                or part["heap_cap_mib"] != expected.heap_mib
                or (
                    expected.collector
                    and part["gc_lifetime"].get("collector") != expected.collector
                )
                or (expected.processors and part["active_processors"] != expected.processors)
                or part["captured"] != args.seconds * 4
                or part["sse_expected"] != part["sse_confirmed"]
                or part["sse_error"]
                or part["sse_resets"]
                or part["metric_errors"]
            ):
                raise SystemExit(
                    "workload errors recorded; inspect the report before using the timings"
                )
        if run["persisted_measurement_captures"] != args.seconds * 8:
            raise SystemExit("capture-count mismatch; inspect the report")


if __name__ == "__main__":
    main()
