# SQLite write latency and WAL checkpoints

This experiment exercises the packaged capture API against a disposable WAL-mode SQLite database.
It compares SQLite's automatic checkpoint threshold of 1,000 pages with a separate connection
running `PRAGMA wal_checkpoint(PASSIVE)` every 30 seconds. Both writers use `synchronous=FULL`.

Keep SQLite's automatic checkpoints. In these runs, the 30-second schedule grew the peak WAL
from about 173 MiB to 323 MiB. Capture p95 was similar and p99 reached 79 ms under the schedule.

## Reproduce

Run from the repository root on a POSIX host with Maven, JDK 21 and Python 3.11+.
In CI the harness owns its child processes. To use an existing service manager, set
`BLACKBOX_BENCH_SERVICE_MANAGER` as described in the [JVM benchmark](runtime-envelope.md).

```sh
mvn -q -DskipTests package
out="$(mktemp -d)/checkpoints"
python3 scripts/benchmarks/runtime_envelope/wal.py \
  --jar target/black-box-0.3.0.jar --output "$out"
```

Each of four server lifetimes starts with an empty database and twelve warmup commands. The
benchmark posts bursts of four idempotent command captures, eight times per second for 70 seconds,
with 52,000 bytes of synthetic stdout per command. From approximately 12 to 48 seconds it pins a
separate read transaction and verifies that the reader observes the same receipt count
throughout. Four client workers measure elapsed time from each scheduled burst, including queueing.
The harness also records HTTP round-trip p99 and samples the WAL file length every 100 ms.
The two rounds reverse the order of configurations.

After traffic completes, the harness takes a writer lock on its disposable database, copies its
main file and WAL, and opens the copy without the source's shared-memory file. It checks every
acknowledged capture ID against its event ID, runs `quick_check` and checks foreign keys. Reading
only the main file first records how many receipts still require the WAL. A separate post-run
probe puts two checkpointers in contention, releases the pin and retries PASSIVE.

`report.json` contains each run's latency, file sizes, frame counts and recovery checks.
For a short functional check, add `--seconds 8 --interval 3 --bursts 4 --rounds 1`.

## Results

The same JAR at `46946a30` ran four times on one shared M4 Max, Java 21.0.12 and SQLite JDBC
3.45.3.0. Direct queries on both Hikari pools confirmed WAL mode, `synchronous=2` (FULL) and
the configured 1,000- or zero-page automatic threshold. Each database used 4,096-byte pages.
Each table cell shows the range of two independently measured runs.

| Measurement                                             | Automatic, 1,000 pages | PASSIVE every 30 s |
| ------------------------------------------------------- | ---------------------: | -----------------: |
| Capture p50 including queue, ms                         |              21.6–22.1 |          20.5–21.0 |
| Capture p95 including queue, ms                         |              40.6–43.9 |          39.9–40.6 |
| Capture p99 including queue, ms                         |              54.1–61.0 |          55.1–79.5 |
| Capture HTTP round-trip p99, ms                         |              48.6–58.1 |          50.0–57.5 |
| Peak WAL before the read transaction, MiB               |              4.07–4.11 |        49.77–49.93 |
| Peak WAL while the reader held its snapshot, MiB        |          172.05–173.42 |      220.33–220.88 |
| Peak WAL across the entire run, MiB                     |          172.81–173.59 |      322.67–322.73 |
| Acknowledged receipts recovered from the WAL at the end |                  17–18 |                320 |

All 8,960 timed captures returned their receipts. The four recovery copies matched all 9,008
acknowledgements including warmup, with successful database and foreign-key checks. At 30 seconds
the pinned reader limited the scheduled checkpoints to 12,734 of 33,935 frames and 12,737 of
34,002. Both returned a zero busy flag despite partial progress. At 60 seconds, after release,
the next scheduled checkpoints copied all 70,059 and 70,213 frames in 12–19 ms. The separate
contention probe returned busy immediately in each run and a subsequent PASSIVE completed.

The comparison covers one local filesystem, the stated capture rate and a short-lived pinned
reader. End-to-end timings include the hook payload's decoding and redaction. The observed WAL
growth and tail latency give no operational reason here to replace SQLite's default scheduling.
