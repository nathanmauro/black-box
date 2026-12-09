"""Compare servlet thread limits on fresh copies of one synthetic SQLite database."""

import argparse
import collections
import concurrent.futures
import hashlib
import http.client
import json
import os
import re
import shutil
import sqlite3
import subprocess
import tempfile
import threading
import time
import uuid
import zipfile
from pathlib import Path

from run import app_options, free_port, listener_pid, seed, service, wait_ready
from workload import Client, Observer, capture, quantile


def add_read_fixture(db, rows):
    with sqlite3.connect(db) as cx:
        cx.execute(
            """INSERT INTO agent_sessions(id,source,client_session_id,title,cwd,started_at,
                last_seen_at,event_count) VALUES('tomcat-reader','manual','tomcat-reader',
                'Synthetic diagnostics','/fixture/tomcat','2026-01-01','2026-01-01',?)""",
            (rows,),
        )
        cx.execute(
            """WITH RECURSIVE seq(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM seq WHERE n<?)
            INSERT INTO agent_events(id,session_id,source,client_session_id,event_type,role,text,
                                     tool_name,observed_at)
            SELECT 'tomcat-read-'||n,'tomcat-reader','manual','tomcat-reader','PostToolUse','tool',
            'synthetic mark benchmark read fanout thread limit '||n,'Bash','2026-01-01T00:00:00Z'
            FROM seq""",
            (rows,),
        )
        cx.execute("ANALYZE")


def metric(client, name):
    code, result, _ = client.request("/actuator/metrics/" + name)
    if code != 200:
        raise RuntimeError(f"fixture metric {name} returned {code}")
    return result["measurements"][0]["value"]


def process_sample(pid):
    usage = subprocess.check_output(["ps", "-p", str(pid), "-o", "time=,rss="], text=True)
    clock, rss = usage.split()
    seconds = 0
    for part in clock.split(":"):
        seconds = 60 * seconds + float(part)
    return seconds, int(rss) / 1024


def request_asset(port, asset):
    cx = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
    try:
        cx.request("GET", asset, headers={"Accept-Encoding": "gzip"})
        response = cx.getresponse()
        if not response.read():
            raise ValueError("fixture asset is empty")
        return response.status
    finally:
        cx.close()


def subscribe(port, cursor):
    observer = Observer(port, cursor)
    observer.start()
    deadline = time.monotonic() + 10
    while observer.is_alive() and time.monotonic() < deadline:
        if observer.ready.wait(0.01):
            return 200, observer
    observer.stop()
    if observer.error and observer.error.startswith("SSE returned "):
        return int(observer.error.rsplit(" ", 1)[1]), None
    raise RuntimeError(f"SSE connection failed: {observer.error}")


def catch_up(observers, event_ids):
    end = time.monotonic() + 15
    while not all(event_ids <= observer.ids for observer in observers):
        if time.monotonic() > end:
            missing = [
                (index, len(event_ids - observer.ids), observer.cursor, observer.error)
                for index, observer in enumerate(observers)
                if not event_ids <= observer.ids
            ]
            raise RuntimeError(f"SSE observer missed a fixture capture: {missing}")
        time.sleep(0.01)
    if any(observer.error or observer.resets for observer in observers):
        raise RuntimeError("fixture stream errored or reset its cursor")


def summarize(samples):
    return {
        name: {
            "count": len(values),
            "p50_ms": quantile([v[0] for v in values], 0.5),
            "p95_ms": quantile([v[0] for v in values], 0.95),
            "max_ms": round(max(v[0] for v in values), 2),
            "statuses": dict(collections.Counter(v[1] for v in values)),
        }
        for name, values in samples.items()
    }


def phase(client, pid, asset, standing, name, waves, readers, reads_count):
    samples = collections.defaultdict(list)
    ids = set()
    cpu0, rss0 = process_sample(pid)
    utilization = {
        "peak_rss_mib": rss0,
        "busy_servlets": 0,
        "active_readers": 0,
        "waiting_readers": 0,
    }
    failures = []
    done = threading.Event()
    start = time.monotonic()

    def sample():
        try:
            while not done.is_set():
                _, rss = process_sample(pid)
                utilization["peak_rss_mib"] = max(utilization["peak_rss_mib"], rss)
                for key, meter in [
                    ("busy_servlets", "tomcat.threads.busy"),
                    ("active_readers", "hikaricp.connections.active?tag=pool:black-box-reader"),
                    ("waiting_readers", "hikaricp.connections.pending?tag=pool:black-box-reader"),
                ]:
                    utilization[key] = max(utilization[key], metric(client, meter))
                done.wait(0.15)
        except Exception as exc:
            failures.append(str(exc))

    def timed(role, operation, *args):
        at = time.monotonic()
        value = operation(*args)
        duration = 1000 * (time.monotonic() - at)
        code = value[0] if isinstance(value, tuple) else value if isinstance(value, int) else 200
        return role, duration, code, value

    def read(gate):
        gate.wait(timeout=10)
        return timed("facet", client.request, "/api/events/facets?q=mark")

    observer = threading.Thread(target=sample, daemon=True)
    observer.start()
    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=readers + 16) as workers:
            for wave in range(waves):
                gate = threading.Barrier(readers + 1)
                jobs = [workers.submit(read, gate) for _ in range(readers)]
                anchor = standing[0].cursor
                gate.wait(timeout=10)
                if readers:
                    time.sleep(0.05)
                for i in range(2):
                    jobs.append(workers.submit(timed, "status", client.request, "/api/status"))
                    jobs.append(workers.submit(timed, "asset", request_asset, client.port, asset))
                    if name != "idle":
                        payload = capture(wave * 2 + i + 1, name)
                        jobs.append(
                            workers.submit(
                                timed, "hook", client.request, "/api/events/idempotent", payload
                            )
                        )
                jobs.append(workers.submit(timed, "reconnect", subscribe, client.port, anchor))
                current = set()
                reconnect = None
                try:
                    for job in concurrent.futures.as_completed(jobs):
                        role, ms, code, value = job.result()
                        samples[role].append((ms, code))
                        if role == "hook" and code == 200:
                            current.add(value[1]["eventId"])
                        if role == "facet" and code == 200 and value[1]["total"] != reads_count:
                            raise RuntimeError("unexpected synthetic broad-filter population")
                        if role == "reconnect":
                            reconnect = value[1]
                    observed = standing if reconnect is None else [*standing, reconnect]
                    catch_up(observed, current)
                    ids.update(current)
                finally:
                    if reconnect is not None:
                        reconnect.stop()
    finally:
        done.set()
        observer.join(timeout=12)
    end = time.monotonic()
    cpu1, rss1 = process_sample(pid)
    if observer.is_alive() or failures:
        raise RuntimeError(f"fixture sampler failed: {failures}")
    info = {
        "requests": summarize(samples),
        "unique_captures": len(ids),
        "elapsed_s": round(end - start, 2),
        "process_cpu_percent": round(100 * (cpu1 - cpu0) / (end - start), 1),
        "servlet_threads_after": metric(client, "tomcat.threads.current"),
        "host_one_min_load": os.getloadavg()[0],
        **utilization,
    }
    info["peak_rss_mib"] = round(max(utilization["peak_rss_mib"], rss1), 1)
    return info


def trial(jar, database, folder, cap, asset, waves, broad_rows):
    db = folder / "trial.db"
    shutil.copyfile(database, db)
    port = free_port()
    identity = uuid.uuid4().hex
    args = [
        shutil.which("java"),
        "-Xmx512m",
        "-jar",
        str(jar),
        *app_options(db),
        f"--server.port={port}",
        "--server.address=127.0.0.1",
        "--sba.memory.embedding.enabled=false",
        "--server.tomcat.mbeanregistry.enabled=true",
        "--management.endpoints.web.exposure.include=health,metrics,info",
        "--management.info.env.enabled=true",
        f"--info.fixtureid={identity}",
    ]
    if cap != "default":
        args.append(f"--server.tomcat.threads.max={cap}")
    with service(f"bb-http-concurrency-{port}", args, folder) as child:
        client = Client(port)
        observers = []
        try:
            wait_ready(client)
            if client.request("/actuator/info")[1].get("fixtureid") != identity:
                raise RuntimeError("fixture ownership check failed")
            threads = metric(client, "tomcat.threads.config.max")
            for _ in range(8):
                status, observer = subscribe(port, None)
                if status != 200:
                    raise RuntimeError(f"standing SSE connection returned HTTP {status}")
                observers.append(observer)
            warm = client.request("/api/events/idempotent", capture(0, "warm"))[1]["eventId"]
            catch_up(observers, {warm})
            assert client.request("/api/events/facets?q=mark")[1]["total"] == broad_rows
            pid = child or listener_pid(port)
            result = {"configuration": cap, "measured_thread_limit": threads}
            for name, readers in [("idle", 0), ("normal", 1), ("burst", 20)]:
                result[name] = phase(
                    client, pid, asset, observers, name, waves, readers, broad_rows
                )
                print(cap, name, result[name], flush=True)
            return result
        finally:
            for observer in observers:
                observer.stop()
            client.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path, help="new benchmark directory")
    parser.add_argument("--waves", type=int, default=12)
    parser.add_argument("--rounds", type=int, default=2)
    parser.add_argument("--broad-rows", type=int, default=620_000)
    options = parser.parse_args()
    if min(options.waves, options.rounds, options.broad_rows) < 1:
        parser.error("counts must be positive")
    source_jar = options.jar.resolve(strict=True)
    folder = options.output.resolve()
    folder.mkdir()
    jar = folder / "recorder.jar"
    shutil.copyfile(source_jar, jar)
    db = seed(jar, folder)
    add_read_fixture(db, options.broad_rows)
    with zipfile.ZipFile(jar) as archive:
        html = archive.read("BOOT-INF/classes/static/index.html").decode()
        asset = re.search(r'src="(/assets/[^"]+)"', html).group(1)
    with jar.open("rb") as source:
        digest = hashlib.file_digest(source, "sha256").hexdigest()
    report = {
        "jar_sha256": digest,
        "logical_cpus": os.cpu_count(),
        "broad_rows": options.broad_rows,
        "runs": [],
    }
    for round_ in range(options.rounds):
        caps = ["default", "12"]
        for cap in reversed(caps) if round_ % 2 else caps:
            with tempfile.TemporaryDirectory(dir=folder) as scratch:
                report["runs"].append(
                    trial(jar, db, Path(scratch), cap, asset, options.waves, options.broad_rows)
                )
                (folder / "report.json").write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    main()
