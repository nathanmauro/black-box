# Measuring the recorder's JVM memory envelope

This loopback workload compares a 512 MiB maximum heap with the JVM's default collector against
a 256 MiB maximum heap with Serial GC. Each profile runs the same JAR and starts from a separate
copy of the same synthetic SQLite database. The two settings change together, so the comparison
cannot attribute a difference to the heap limit or collector individually.

## Reproduce

Use a POSIX host with JDK 21 (`java` and `jcmd` on PATH), Maven, Python 3.11+ and `ps`.
In CI the harness owns and reaps its child processes. To use an existing service manager, set
`BLACKBOX_BENCH_SERVICE_MANAGER` to an executable accepting `up NAME -- COMMAND ...` and
`down NAME`. Managed runs use `lsof` to locate the JVM. Run from the repository root.

```sh
mvn -q -DskipTests package
out="$(mktemp -d)/envelope"
python3 scripts/benchmarks/runtime_envelope/run.py \
  --jar target/black-box-0.3.0.jar --output "$out" --seconds 120 --rounds 2
```

The output directory must be new. It contains `report.json`, per-process GC logs and memory
samples, and the disposable fixture databases. Allow 1 GiB of disk for two rounds.
A short harness check can use `--seconds 3 --rounds 1`. Use the longer workload for comparisons.

## Workload and measurements

- A 16,000-event transcript holds 4,000 prompts, 4,000 answers and 8,000 command events.
  A separate project graph holds 6,000 events, including 1,500 decisions.
- The vector fixture holds 4,512 observation and 13,739 archived summary vectors, each with
  768 deterministic synthetic float coordinates. The JVM fallback loads event vectors for recall.
  A loopback embedding stub supplies a deterministic query vector. Every measured recall requires
  a hybrid result with a positive score. This run excludes the native SQLite vector extension.
- Each server lifetime begins with four warmup rounds. The workload then schedules four
  idempotent captures, two hybrid recalls, two project graph reads and one transcript page each
  second. Half of graph requests include a previously obtained ETag. The SSE observer verifies
  each capture's returned event ID. Every restart also checks a capture made before reconnecting
  with the previous durable cursor.
- Two rounds run in A-B then B-A order. Each case restarts the disposable JVM once using the same
  case database, yielding four measured lifetimes per profile. The report records latency from the
  scheduled request time including client queueing, end-to-end HTTP statuses, persisted event
  counts, replayed IDs, sampled RSS and JVM heap usage, and GC pause durations. RSS and heap
  samples occur about once per second and can miss shorter peaks.

## Observed on Java 21

On a shared Apple M4 Max host (16 logical CPUs, 128 GiB RAM), the 256 MiB Serial profile served
the entire workload. Its peak RSS overlapped the 512 MiB profile's range and its longest measured GC
pause was 83 ms. These results support keeping the current default JVM settings. A smaller heap cap
can still be useful where that limit itself is a requirement.

The measured build was `d0aee1da` on arm64 macOS with Oracle GraalVM JDK 21.0.12. The JVM
selected G1 for the 512 MiB profile. The JAR's SHA-256 was
`9eefd69fa186db3570897863b9af0922a3614c7da2877a053254e90d236b400e`.
Each latency cell gives the range of independently calculated percentiles from four 120-second
lifetimes, in milliseconds.

| Route              | 512 MiB G1 p50 | 512 MiB G1 p95 | 256 MiB Serial p50 | 256 MiB Serial p95 |
| ------------------ | -------------: | -------------: | -----------------: | -----------------: |
| Idempotent capture |      25.8–30.9 |      37.6–43.0 |          26.2–28.1 |          39.6–41.8 |
| Hybrid recall      |      54.8–58.2 |      62.5–82.3 |          55.3–57.7 |          65.9–78.3 |
| Project graph      |      33.3–36.1 |      40.8–48.3 |          35.3–36.3 |          42.7–46.1 |
| Transcript page    |      24.5–30.5 |      36.3–42.9 |          26.2–27.7 |          38.6–41.9 |

| Observed per profile                     |     512 MiB G1 |   256 MiB Serial |
| ---------------------------------------- | -------------: | ---------------: |
| Startup to health, seconds               |      1.96–3.54 |        2.12–4.10 |
| RSS just after warmup, MiB               |        368–407 |          404–432 |
| Peak sampled RSS per lifetime, MiB       |        513–580 |          550–579 |
| Peak sampled used heap per lifetime, MiB |        122–184 |          178–184 |
| GC pauses in measured windows            |            481 |              324 |
| Total measured GC pause time             | 606 ms (0.13%) | 1,187 ms (0.25%) |
| Longest measured GC pause                |        11.9 ms |          83.1 ms |
| Longest measured HTTP request            |       117.6 ms |         232.6 ms |

Across all eight lifetimes, all 8,640 measured requests returned HTTP 200. Graph captures
changed the project's revision, so conditional graph requests in this workload also returned 200.
All 3,840 measured captures persisted. The stream delivered all 3,844 expected IDs including the
four restart gap events, with zero replay resets or sampling errors. The evidence covers backend
behavior at this request rate, corpus size and run duration with a loopback synthetic model.
