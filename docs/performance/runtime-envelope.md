# Measuring the recorder's JVM memory envelope

This loopback workload compares JVM settings on a recorder under concurrent capture and reads.
Each profile uses the same JAR and starts from a separate copy of the same synthetic SQLite
database. The default pair compares a 512 MiB heap using the JVM's chosen collector with a
256 MiB heap using Serial GC. The crossed matrix isolates heap size, collector and processor count.

## Reproduce

Use a POSIX host with JDK 21 (`java` and `jcmd` on PATH), Maven, Python 3.11+ and `ps`.
In CI the harness owns and reaps its child processes. To use an existing service manager, set
`BLACKBOX_BENCH_SERVICE_MANAGER` to an executable accepting `up NAME -- COMMAND ...` and
`down NAME`. Managed runs use `lsof` to locate the JVM. Run from the repository root.

```sh
mvn -q -DskipTests package
out="$(mktemp -d)/envelope"
python3 scripts/benchmarks/runtime_envelope/run.py \
  --jar target/black-box-0.5.0.jar --output "$out" --seconds 120 --rounds 2
```

The output directory must be new. It contains `report.json`, per-process GC logs and memory
samples, and the disposable fixture databases. Allow 1 GiB of disk for two rounds.
A short harness check can use `--seconds 3 --rounds 1`. Use the longer workload for comparisons.

For the crossed comparison, add `--matrix crossed`. It compares G1 and Serial at each of
256 MiB and 512 MiB. A fifth profile uses 512 MiB, G1 and `-XX:ActiveProcessorCount=4`.
Two rounds produce twenty JVM lifetimes. Use `--matrix processors` to repeat only the two
512 MiB G1 profiles with the host's default processor count and the four-processor cap.
The cap controls HotSpot's available processor count for sizing pools and heuristics. It does
not enforce CPU affinity or a CPU-time limit.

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
- The second round runs the profiles in reverse order. Each case restarts the disposable JVM on
  the same database, yielding four measured lifetimes per profile. The report records latency from the
  scheduled request time including client queueing, end-to-end HTTP statuses, persisted event
  counts, replayed IDs, sampled RSS and JVM heap usage, and GC pause durations. The harness checks
  the heap limit, explicitly selected collector and any requested processor cap against the running
  JVM. It records the host's one-minute load averages at the window boundaries. RSS and heap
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

## Separating heap size, collector and processor count

On build `6fb6adf4`, the smallest peak RSS observed in any of twenty lifetimes was 469 MiB.
All five configurations exceeded the 420 MiB burst target. At the same heap limit, G1 had lower
peak RSS than Serial in all four lifetimes at each setting. Reducing the Serial heap from 512 to
256 MiB also reduced peak RSS. The two G1 heap sizes overlapped, as did the two processor counts
at 512 MiB. Keep the existing deployment flags. These trials cover a sustained nine requests per
second over one-minute windows on a shared host.

The same 16-CPU host and Java 21.0.12 ran `--matrix crossed --seconds 60 --rounds 2`.
The JAR's SHA-256 was `1bdadc925879ca40b3c78b6a3600fc0faebb5f8e8111da1c15da02b92c08483b`.
All 10,800 timed requests returned HTTP 200. All 4,800 captures persisted and all 4,810 expected
IDs reached the stream, including ten restart gap markers. There were zero replay resets,
sampling errors or semantic fallback responses. Host-wide one-minute load ranged from 39 to 106.
Across 127 separate ten-second host CPU samples, idle ranged from 0% to 61% with a median of 19%.
Small latency differences are within the variability observed here.

Each memory range is across four independent lifetimes. Memory units are MiB. GC totals sum
only the four timed windows per profile.

| Heap, GC, CPUs  | RSS after warmup | Median RSS | Peak RSS | Peak used heap | GC count | GC total, ms | Longest GC, ms |
| --------------- | ---------------: | ---------: | -------: | -------------: | -------: | -----------: | -------------: |
| 256, G1, 16     |          364–400 |    450–460 |  469–520 |        112–125 |      331 |          475 |           22.1 |
| 512, G1, 16     |          375–419 |    439–497 |  474–531 |        102–137 |      308 |          424 |           12.3 |
| 256, Serial, 16 |          404–432 |    495–503 |  523–544 |        165–167 |      163 |          496 |            7.7 |
| 512, Serial, 16 |          472–518 |    555–572 |  584–607 |        200–205 |       80 |          286 |            9.1 |
| 512, G1, 4      |          352–402 |    456–527 |  474–560 |        127–229 |      244 |          389 |           12.1 |

Each cell below gives the range of per-lifetime p50 values followed by the range of p95 values,
in milliseconds. Scheduled-to-response latency includes client-side queueing.

| Heap, GC, CPUs  | Capture p50 / p95 | Hybrid recall p50 / p95 | Graph p50 / p95 | Transcript p50 / p95 |
| --------------- | ----------------: | ----------------------: | --------------: | -------------------: |
| 256, G1, 16     |     29–31 / 40–47 |           58–62 / 75–93 |   36–38 / 46–51 |        29–31 / 40–44 |
| 512, G1, 16     |     27–32 / 41–75 |          58–67 / 72–114 |   34–38 / 46–60 |        27–32 / 38–49 |
| 256, Serial, 16 |    28–33 / 39–127 |          57–63 / 71–136 |  36–38 / 43–102 |        27–30 / 38–45 |
| 512, Serial, 16 |     31–35 / 41–49 |           59–66 / 74–94 |   37–40 / 44–56 |        30–34 / 39–53 |
| 512, G1, 4      |     29–32 / 40–55 |          56–65 / 79–105 |   35–40 / 43–55 |        27–33 / 37–47 |

The servlet-capacity comparison measures how concurrent database reads affect HTTP and stream
latency. A separate JDBC benchmark isolates SQLite reader memory and temporary files.
[Tomcat capacity](tomcat-concurrency.md) · [SQLite reader temporary storage](sqlite-reader-temp.md)
