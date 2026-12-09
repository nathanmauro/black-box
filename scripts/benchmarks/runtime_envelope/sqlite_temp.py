"""Measure packaged SQLite facet queries and temp files on a closed synthetic database."""

import argparse
import contextlib
import hashlib
import json
import os
import platform
import shutil
import sqlite3
import subprocess
import tempfile
import time
import zipfile
from pathlib import Path

from run import seed
from tomcat import add_read_fixture, process_sample
from workload import quantile


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def make_classpath(jar, root):
    classes = root / "classes"
    libs = root / "lib"
    classes.mkdir()
    libs.mkdir()
    with zipfile.ZipFile(jar) as archive:
        for name in archive.namelist():
            if name.startswith("BOOT-INF/classes/") and name.endswith(".class"):
                target = classes / name.removeprefix("BOOT-INF/classes/")
                if not target.resolve().is_relative_to(classes):
                    raise ValueError("invalid packaged class path")
                target.parent.mkdir(parents=True, exist_ok=True)
            elif name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                target = libs / Path(name).name
            else:
                continue
            with archive.open(name) as source, target.open("wb") as output:
                shutil.copyfileobj(source, output)
    cp = os.pathsep.join((str(classes), str(libs / "*")))
    probe = Path(__file__).with_name("ReaderTempProbe.java")
    subprocess.run(["javac", "--release", "21", "-cp", cp, "-d", str(classes), probe], check=True)
    return cp


def open_temp_sizes(pid, temp, require_process=False):
    listing = subprocess.run(
        ["lsof", "-nP", "-a", "-p", str(pid), "-F", "fsn"], capture_output=True, text=True
    )
    if listing.returncode not in (0, 1):
        raise RuntimeError(f"lsof failed: {listing.stderr}")
    if require_process and not listing.stdout.startswith(f"p{pid}\n"):
        raise RuntimeError("cannot inspect the fixture process file descriptors")
    size = total = count = 0
    name = None
    for line in [*listing.stdout.splitlines(), "fEND"]:
        if not line:
            continue
        if line.startswith("f"):
            if name and name.startswith(str(temp) + "/etilqs_"):
                total += size
                count += 1
            size = 0
            name = None
        elif line.startswith("s"):
            size = int(line[1:])
        elif line.startswith("n"):
            name = line[1:]
    return total, count


def trial(cp, db, folder, mode, kib, readers, passes, rows, workload):
    folder.mkdir()
    temp = folder / "sql-temp"
    temp.mkdir()
    darwin = platform.system() == "Darwin"
    args = [
        "java",
        "-Xms64m",
        "-Xmx64m",
        "-XX:+UseSerialGC",
        "-XX:+AlwaysPreTouch",
        "-cp",
        cp,
        "dev.nathan.sbaagentic.recording.internal.adapter.out.sqlite.ReaderTempProbe",
        str(db),
        mode,
        str(kib),
        str(readers),
        str(passes),
        str(rows),
        str(folder),
        workload,
    ]
    env = {**os.environ, "SQLITE_TMPDIR": str(temp), "LC_ALL": "C"}
    log_path = folder / "process.log"
    with log_path.open("w") as log:
        child = subprocess.Popen(args, stdout=log, stderr=log, env=env)
        try:
            end = time.monotonic() + 30
            while not (folder / "ready").exists():
                if child.poll() is not None or time.monotonic() > end:
                    raise RuntimeError(f"fixture did not initialize; see {log_path}")
                time.sleep(0.02)
            pid = child.pid
            _, baseline = process_sample(pid)
            if open_temp_sizes(pid, temp, require_process=True) != (0, 0):
                raise RuntimeError("pre-query SQLite temp files unexpectedly open")
            (folder / "go").touch()
            high = max_files = samples = 0
            start = time.monotonic()
            end = start + max(90, 30 * passes)
            while True:
                exited, status, usage = os.wait4(pid, os.WNOHANG)
                if exited:
                    child.returncode = os.waitstatus_to_exitcode(status)
                    peak_rss_bytes = usage.ru_maxrss * (1 if darwin else 1024)
                    break
                if time.monotonic() > end:
                    raise RuntimeError("fixture exceeded its bounded trial duration")
                size, count = open_temp_sizes(pid, temp)
                high = max(high, size)
                max_files = max(max_files, count)
                samples += 1
                time.sleep(0.05)
            if child.returncode:
                raise RuntimeError(f"fixture exit {child.returncode}; see {log_path}")
        finally:
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait()
    java = json.loads((folder / "queries.json").read_text())
    kinds = {}
    expected = {"mark": 1, f"mark {rows}": 1}
    if workload == "varied":
        expected = {"varied": min(256, (rows + 1) // 2)}
    for q, keys in expected.items():
        group = [v for v in java["results"] if v["query"] == q]
        times = [v["micros"] / 1000 for v in group]
        if len(group) != readers * passes * keys:
            raise RuntimeError("incomplete set of fixture queries")
        kinds[q] = {
            "count": len(group),
            "deadlines": sum(v["deadline"] for v in group),
            "digests": sorted({v["digest"] for v in group if not v["deadline"]}),
            "p50_ms": quantile(times, 0.5),
            "p95_ms": quantile(times, 0.95),
            "max_ms": round(max(times), 2),
        }
    return {
        "workload": workload,
        "temp_store": mode,
        "cache_kib": kib,
        "readers": readers,
        "sqlite": java["sqlite"],
        "queries": kinds,
        "heap_committed_mib": round(java["heapCommittedBytes"] / 1048576, 2),
        "heap_used_at_finish_mib": round(java["heapUsedBytes"] / 1048576, 2),
        "rss_before_queries_mib": round(baseline, 2),
        "rss_max_mib": round(peak_rss_bytes / 1048576, 2),
        "temp_max_open_mib": round(high / 1048576, 2),
        "temp_max_files": max_files,
        "temp_samples": samples,
        "elapsed_s": round(time.monotonic() - start, 2),
        "host_one_min_load": round(os.getloadavg()[0], 2),
    }


def integrity(db):
    with contextlib.closing(sqlite3.connect(db.as_uri() + "?mode=ro&immutable=1", uri=True)) as cx:
        if cx.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
            raise RuntimeError("generated SQLite fixture failed integrity check")
        rows = cx.execute(
            """SELECT (SELECT count(*) FROM agent_events), (SELECT count(*) FROM event_fts),
            (SELECT complete FROM search_index_state WHERE id='event_fts_backfill')"""
        ).fetchone()
        if rows[0] != rows[1] or rows[2] != 1:
            raise RuntimeError("generated fixture requires a complete FTS index")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument(
        "--output", type=Path, required=True, help="new fixture and report directory"
    )
    parser.add_argument("--rows", type=int, default=620_000)
    parser.add_argument("--passes", type=int, default=8)
    parser.add_argument("--rounds", type=int, default=2)
    args = parser.parse_args()
    if min(args.rows, args.passes, args.rounds) < 1:
        parser.error("counts must be positive")
    if platform.system() not in ("Darwin", "Linux") or not shutil.which("lsof"):
        parser.error("this resource comparison requires macOS or Linux and lsof")
    root = args.output.resolve()
    root.mkdir()
    jar = root / "recorder.jar"
    shutil.copyfile(args.jar.resolve(strict=True), jar)
    cp = make_classpath(jar, root)
    db = root / "snapshot.db"
    with tempfile.TemporaryDirectory(dir=root) as staging:
        source = seed(jar, Path(staging))
        add_read_fixture(source, args.rows)
        with contextlib.closing(sqlite3.connect(source)) as origin:
            with contextlib.closing(sqlite3.connect(db)) as destination:
                origin.backup(destination)
    if any(Path(str(db) + side).exists() for side in ("-wal", "-shm")):
        raise RuntimeError("snapshot has unexpected sidecars before measuring reads")
    integrity(db)
    report = {"jar_sha256": digest(jar), "db_sha256": digest(db), "rows": args.rows, "trials": []}
    cases = [
        ("aggregate", mode, kib, readers)
        for readers in (1, 4)
        for mode, kib in (("MEMORY", 8192), ("FILE", 2048), ("FILE", 8192), ("MEMORY", 2048))
    ]
    cases.extend(("varied", "MEMORY", kib, readers) for readers in (1, 4) for kib in (2048, 8192))
    for n in range(args.rounds):
        for workload, mode, kib, readers in reversed(cases) if n % 2 else cases:
            folder = root / f"round-{n + 1}-{workload}-{mode.lower()}-{kib}-{readers}"
            result = trial(cp, db, folder, mode, kib, readers, args.passes, args.rows, workload)
            report["trials"].append(result)
            (root / "report.json").write_text(json.dumps(report, indent=2) + "\n")
            print(
                folder.name,
                result["rss_max_mib"],
                result["temp_max_open_mib"],
                result["queries"]["varied" if workload == "varied" else "mark"],
                flush=True,
            )
    integrity(db)
    if digest(db) != report["db_sha256"]:
        raise RuntimeError("the closed fixture changed during the comparison")
    for query in ("mark", f"mark {args.rows}", "varied"):
        digests = {
            d
            for item in report["trials"]
            if query in item["queries"]
            for d in item["queries"][query]["digests"]
        }
        if len(digests) != 1:
            raise RuntimeError("facet results diverged or all attempts hit their deadline")


if __name__ == "__main__":
    main()
