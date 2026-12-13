#!/usr/bin/env python3
"""Compare automatic SQLite WAL checkpoints with a 30-second PASSIVE checkpoint under real captures."""

import argparse
import concurrent.futures
import contextlib
import hashlib
import json
import shutil
import sqlite3
import threading
import time
import uuid
from pathlib import Path

from run import app_options, free_port, service, wait_ready
from workload import Client, capture, quantile


def row_count(cx):
    return cx.execute("SELECT count(*) FROM event_capture_receipts").fetchone()[0]


def checkpoint(db, mode):
    with contextlib.closing(sqlite3.connect(db, timeout=3)) as cx:
        cx.execute("PRAGMA synchronous=FULL")
        started = time.monotonic()
        busy, frames, copied = cx.execute("PRAGMA wal_checkpoint(" + mode + ")").fetchone()
        return dict(
            busy=busy,
            frames=frames,
            copied=copied,
            elapsed_ms=round((time.monotonic() - started) * 1000, 2),
        )


def recovery(db, folder, acknowledged):
    with contextlib.closing(sqlite3.connect(db, timeout=15)) as writer:
        writer.execute("BEGIN IMMEDIATE")
        main = folder / "recovered.db"
        shutil.copyfile(db, main)
        shutil.copyfile(str(db) + "-wal", str(main) + "-wal")
        writer.rollback()
    # Immutable mode looks only at the main file. Reopen normally to replay the committed WAL.
    with contextlib.closing(sqlite3.connect(f"file:{main}?immutable=1", uri=True)) as cx:
        main_only = row_count(cx)
    with contextlib.closing(sqlite3.connect(main)) as cx:
        actual = dict(cx.execute("SELECT capture_id, event_id FROM event_capture_receipts"))
        if actual != acknowledged or cx.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
            raise RuntimeError("recovered database does not match all acknowledged captures")
        if cx.execute("PRAGMA foreign_key_check").fetchone():
            raise RuntimeError("recovered database has broken references")
    return dict(
        main_only=main_only, with_wal=len(actual), recovered_from_wal=len(actual) - main_only
    )


def competing_checkpoint(db):
    """After scoring, hold a checkpoint lock and exercise PASSIVE's retryable busy result."""
    with contextlib.closing(sqlite3.connect(db)) as seed:
        seed.execute("CREATE TABLE wal_fixture_contention (id INTEGER PRIMARY KEY)")
        seed.commit()
        checkpoint(db, "TRUNCATE")
        with contextlib.closing(sqlite3.connect(db)) as pinned:
            pinned.execute("BEGIN")
            row_count(pinned)
            seed.execute("INSERT INTO wal_fixture_contention VALUES (1)")
            seed.commit()
            with concurrent.futures.ThreadPoolExecutor(max_workers=1) as worker:
                blocked = worker.submit(checkpoint, db, "FULL")
                deadline = time.monotonic() + 2
                try:
                    while time.monotonic() < deadline:
                        attempt = checkpoint(db, "PASSIVE")
                        if attempt["busy"]:
                            break
                        time.sleep(0.01)
                    else:
                        raise RuntimeError("competing checkpointer never reported busy")
                finally:
                    pinned.rollback()
                completed = blocked.result()
    retry = checkpoint(db, "PASSIVE")
    if completed["busy"] or retry["busy"] or retry["copied"] != retry["frames"]:
        raise RuntimeError("checkpoint did not recover after the conflicting reader released")
    return {"busy_probe": attempt, "holder_after_release": completed, "retry": retry}


def run_case(jar, folder, variant, seconds, interval, bursts):
    folder.mkdir()
    db = folder / "fixture.db"
    port = free_port()
    identity = uuid.uuid4().hex
    threshold = 1000 if variant == "automatic" else 0
    args = [
        shutil.which("java"),
        "-Xmx512m",
        "-jar",
        str(jar),
        *app_options(db),
        f"--server.port={port}",
        "--server.address=127.0.0.1",
        "--spring.datasource.hikari.data-source-properties.synchronous=FULL",
        f"--spring.datasource.hikari.connection-init-sql=PRAGMA wal_autocheckpoint={threshold}",
        "--sba.memory.embedding.enabled=false",
        "--management.endpoints.web.exposure.include=health,info",
        "--management.info.env.enabled=true",
        f"--info.fixtureid={identity}",
    ]
    with service("bb-wal-" + str(port), args, folder):
        client = Client(port)
        try:
            wait_ready(client)
            if client.request("/actuator/info")[1].get("fixtureid") != identity:
                raise RuntimeError("fixture listener identity mismatch")
            return traffic(client, db, folder, variant, seconds, interval, bursts)
        finally:
            client.close()


def traffic(client, db, folder, variant, seconds, interval, bursts):
    acknowledged = {}

    def post(index, phase):
        payload = capture(index, phase)
        event = payload["event"]
        event.update(eventType="PostToolUse", role="tool")
        event["toolOutput"] = {"stdout": "synthetic command output\n" * 2080, "exit_code": 0}
        status, result, _ = client.request("/api/events/idempotent", payload)
        if status != 200 or not result.get("eventId"):
            raise RuntimeError(f"capture returned {status}: {result}")
        return payload["captureId"], result["eventId"]

    for i in range(12):
        key, event_id = post(i, "wal-warm")
        acknowledged[key] = event_id
    checkpoint(db, "TRUNCATE")
    with contextlib.closing(sqlite3.connect(db)) as cx:
        if cx.execute("PRAGMA journal_mode").fetchone() != ("wal",):
            raise RuntimeError("fixture has no WAL")
        page_size = cx.execute("PRAGMA page_size").fetchone()[0]

    start = time.monotonic()
    pin_at = seconds * 0.17
    release_at = seconds * 0.69
    done = threading.Event()
    samples, sweeps, errors, snapshot = [], [], [], {}

    def after(offset):
        return done.wait(max(0, start + offset - time.monotonic()))

    def phase_at(elapsed):
        if elapsed < pin_at:
            return "before"
        return "pinned" if elapsed < release_at else "released"

    def monitor():
        wal = Path(str(db) + "-wal")
        while not done.wait(0.1):
            elapsed = time.monotonic() - start
            samples.append(
                (round(elapsed, 3), phase_at(elapsed), wal.stat().st_size if wal.exists() else 0)
            )

    def pinned():
        if after(pin_at):
            return
        with contextlib.closing(sqlite3.connect(f"file:{db}?mode=ro", uri=True)) as reader:
            reader.execute("BEGIN")
            snapshot["initial"] = row_count(reader)
            after(release_at)
            snapshot["before_release"] = row_count(reader)
            reader.rollback()

    def periodic():
        offset = interval
        while not after(offset):
            result = checkpoint(db, "PASSIVE")
            result["started_s"] = offset
            sweeps.append(result)
            offset += interval

    def guarded(action):
        try:
            action()
        except Exception as error:
            errors.append(repr(error))

    jobs = [monitor, pinned]
    if variant == "periodic":
        jobs.append(periodic)
    threads = [threading.Thread(target=guarded, args=(f,)) for f in jobs]
    for thread in threads:
        thread.start()

    def timed(index, when):
        begin = time.monotonic()
        key, event_id = post(index, "wal-traffic")
        end = time.monotonic()
        return phase_at(when - start), (end - when) * 1000, (end - begin) * 1000, key, event_id

    timings = []
    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as executor:
            futures = []
            for tick in range(seconds * bursts):
                when = start + tick / bursts
                time.sleep(max(0, when - time.monotonic()))
                futures.extend(executor.submit(timed, tick * 4 + i, when) for i in range(4))
            for future in futures:
                phase, elapsed, round_trip, key, event_id = future.result()
                timings.append((phase, elapsed, round_trip))
                acknowledged[key] = event_id
    finally:
        done.set()
        for thread in threads:
            thread.join()
    if errors or snapshot.get("initial") != snapshot.get("before_release") or not snapshot:
        raise RuntimeError(f"incomplete fixture observations: {errors}, {snapshot}")
    if len(acknowledged) != 12 + seconds * bursts * 4:
        raise RuntimeError("missing or duplicate capture acknowledgement")
    if variant == "periodic" and len(sweeps) != (seconds - 1) // interval:
        raise RuntimeError("incomplete checkpoint cadence")
    result = {
        "variant": variant,
        "page_size": page_size,
        "measured_captures": len(timings),
        "acknowledged_including_warmup": len(acknowledged),
        "pinned_snapshot": snapshot,
        "periodic": sweeps,
        "recovery": recovery(db, folder, acknowledged),
        "end_checkpoint": checkpoint(db, "PASSIVE"),
        "competing_checkpoint": competing_checkpoint(db),
        "phases": {},
    }
    for phase in ["all", "before", "pinned", "released"]:
        rows = [r for r in timings if phase == "all" or r[0] == phase]
        sizes = [size for _, p, size in samples if phase == "all" or p == phase]
        result["phases"][phase] = {
            "requests": len(rows),
            "wal_peak_mib": round(max(sizes) / 1048576, 2),
            "scheduled_ms": {
                p: quantile([r[1] for r in rows], n)
                for p, n in [("p50", 0.50), ("p95", 0.95), ("p99", 0.99), ("max", 1)]
            },
            "round_trip_p99_ms": quantile([r[2] for r in rows], 0.99),
        }
    (folder / "wal-bytes.json").write_text(json.dumps(samples))
    (folder / "result.json").write_text(json.dumps(result, indent=2))
    print(folder.name, result["phases"]["all"], result["recovery"], flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--seconds", type=int, default=70)
    parser.add_argument("--interval", type=int, default=30)
    parser.add_argument("--rounds", type=int, default=2)
    parser.add_argument(
        "--bursts", type=int, default=8, help="bursts of four concurrent captures per second"
    )
    args = parser.parse_args()
    if args.seconds <= 2 * args.interval or min(args.interval, args.rounds, args.bursts) < 1:
        parser.error("use positive counts and a duration greater than two checkpoint intervals")
    jar = args.jar.resolve(strict=True)
    folder = args.output.resolve()
    folder.mkdir()
    cases = []
    for i in range(args.rounds):
        order = ["automatic", "periodic"] if i % 2 == 0 else ["periodic", "automatic"]
        for variant in order:
            cases.append(
                run_case(
                    jar,
                    folder / f"{i}-{variant}",
                    variant,
                    args.seconds,
                    args.interval,
                    args.bursts,
                )
            )
    with jar.open("rb") as inp:
        digest = hashlib.file_digest(inp, "sha256").hexdigest()
    (folder / "report.json").write_text(
        json.dumps({"jar_sha256": digest, "cases": cases}, indent=2)
    )


if __name__ == "__main__":
    main()
