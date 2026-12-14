# Tomcat thread capacity during broad SQLite reads

Keep the packaged Tomcat worker default. The proposed 12-thread limit
delayed captures, status requests, hashed assets and stream reconnects when multiple clients issued
broad facet searches at once.

## Reproduce

From an isolated checkout with Java 21, Python 3.11 or later, and `ps` available, build the JAR
and choose a new output directory.

```shell
mvn -DskipTests package
python3 scripts/benchmarks/runtime_envelope/tomcat.py \
  --jar target/black-box-0.5.0.jar --output /tmp/black-box-thread-comparison
```

The harness stages one JAR, seeds a fresh SQLite database, and starts four loopback JVMs in
default/12/12/default order on independent database copies. It verifies each fixture identity
over HTTP. Each JVM uses a 512 MiB heap, four SQLite readers and one writer, eight continuously
reading SSE clients, and the same 646,512 synthetic canonical events. A filtered facet request
matches 620,000 command rows and counts the full matching population. Filtered requests bypass
the whole-corpus snapshot cache.

Each phase runs 12 waves. An idle wave issues two status requests, two hashed JavaScript asset
requests and one stream reconnect. A normal wave also starts a broad facet read, waits 50 ms,
then issues the foreground requests and two idempotent hook captures. The burst wave uses the
same timing and 20 simultaneous broad reads. All eight standing clients and each new reader
must receive every new acknowledged event for its wave. The JSON report includes per-route
p50, p95, maximum, HTTP status counts, process CPU, peak sampled RSS, Hikari occupancy and
Tomcat worker counts. The optional service-manager interface is documented in
[runtime envelope](runtime-envelope.md).

## Results

The four recordings used Java 21 and the same application build at `e5467e94`. Across the runs,
all 1,920 measured requests returned HTTP 200. The 192 hook requests produced 192 acknowledged
captures across four database copies. Every reading client received its expected events.

The table gives whole-millisecond ranges for the two runs per configuration. Latency includes
Tomcat admission and waiting for a reader connection. The SQLite progress deadline applies to
statement execution after a connection is acquired.

| Burst operation   | 200 threads p50 | 200 threads p95 | 12 threads p50 | 12 threads p95 |
| ----------------- | --------------: | --------------: | -------------: | -------------: |
| Hook capture      |           18–22 |           28–31 |    1,580–1,596 |    2,710–2,933 |
| Recorder status   |              15 |           27–31 |    1,578–1,590 |    2,686–2,943 |
| Hashed JavaScript |             3–6 |           10–11 |    1,582–1,596 |    2,698–2,952 |
| SSE reconnect     |           21–24 |           32–34 |    1,580–1,591 |    2,717–2,952 |
| Broad facet read  |     1,517–1,874 |     2,719–3,689 |    1,662–1,790 |    3,277–3,740 |

Both configurations used all four SQLite readers during bursts. The default created 28 servlet
workers and the sampler observed up to 25 busy and 16 waiting for a reader. At the cap, all 12
servlet workers were busy and up to seven waited for a reader. Requests for static files had to
wait for an available worker as well.

During the one-reader waves, hook p95 ranged from 21–29 ms at the default and 20–50 ms at 12.
Idle reconnect p95 was 25–27 ms and 25–30 ms respectively. During bursts, peak sampled RSS
was 860–885 MiB at the default and 843–871 MiB at 12. JVM CPU averaged 345–392% and 340–354%,
where 100% corresponds to one logical CPU. These were shared-host runs on 16 logical CPUs.
One-minute load averages ranged from 37 to 77 across the phases. The repeated foreground
queueing supports retaining the default for this workload. RSS and CPU figures describe these
four recorder lifetimes.
