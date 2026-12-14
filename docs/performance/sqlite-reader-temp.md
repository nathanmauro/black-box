# SQLite reader temporary storage and cache size

Keep in-memory temp storage and the 8 MiB reader cache as the packaged defaults. File-backed
storage with a 2 MiB cache reduced peak memory during four broad reads, consumed about 226 MiB
of temporary space and increased broad-query p95.

This benchmark exercises the recorder's JDBC facet query and two-second SQLite read deadline on
a closed, synthetic database snapshot. Each read-only connection reports its effective
`temp_store` and `cache_size` settings. The main database, FTS5 counts and facet results are
checked before and after the comparison.

## Reproduce

Run with JDK 21, Maven, Python 3.11 or later, `ps` and `lsof` on macOS or Linux. Choose a new
output directory.

```sh
mvn -q -DskipTests package
python3 scripts/benchmarks/runtime_envelope/sqlite_temp.py \
  --jar target/black-box-0.5.0.jar --output /tmp/black-box-reader-temp
```

The driver stages the supplied JAR, creates a synthetic corpus, and uses SQLite's backup API to
make the snapshot. It checks the snapshot checksum after the last trial. Probe connections use
`mode=ro&immutable=1` and `query_only=ON`. Each owns its page cache. The Java probe executes the
packaged `RecordingSqlStore.facetCounts` under `SqliteTransactionManager` with the bundled SQLite
driver. FTS startup writes are unnecessary because the fixture has completed backfill and the
index row count matches canonical events.

Each trial runs in its own JVM with a fixed, pre-touched 64 MiB heap. The kernel reports peak
resident set size for the whole JDBC process, including native allocations. A separate Java heap
reading is recorded at the end. The harness samples the logical sizes of open SQLite temp files
in a private directory, including files unlinked while their descriptors remain open. These
numbers describe simultaneous spill space. Physical device writes depend on the filesystem.

Eight aggregate configurations cross in-memory or file-backed temp storage, a 2 or 8 MiB cache
per connection, and one or four simultaneous readers. A wave counts 620,000 matching rows, then
queries one matching row. A second workload varies the numeric term across 256 distinct FTS
queries with one match each and in-memory temp storage. Both workloads repeat eight times per process. The second
round reverses trial order. The JSON report records latency, timeouts, memory, temp files and
SHA-256 hashes of the complete grouped results.

## Results

The 24 Java 21 processes completed 41,600 queries with zero deadline interruptions. All
configurations returned the same full facet results for the corresponding query. The bundled
SQLite version was 3.45.3. The snapshot retained all 646,512 indexed events, passed both
integrity checks and had the same SHA-256 before and after. Ranges cover the two orders.

| Readers | Temp storage | Cache per reader | Peak process RSS, MiB | Peak sampled temp files, MiB | Broad p95, ms |
| ------: | ------------ | ---------------: | --------------------: | ---------------------------: | ------------: |
|       1 | Memory       |            8 MiB |               325–343 |                            0 |       519–584 |
|       1 | Memory       |            2 MiB |                   332 |                            0 |       483–520 |
|       1 | File         |            8 MiB |               382–405 |                           56 |       562–807 |
|       1 | File         |            2 MiB |               259–279 |                           56 |     567–1,140 |
|       4 | Memory       |            8 MiB |               546–559 |                            0 |       588–678 |
|       4 | Memory       |            2 MiB |               528–537 |                            0 |       582–783 |
|       4 | File         |            8 MiB |               617–649 |                      221–223 |     809–1,110 |
|       4 | File         |            2 MiB |               326–341 |                          226 |       734–806 |

On the 256 single-match search terms, one reader's p95 was 13–15 ms with an 8 MiB cache and
15–30 ms with 2 MiB. Four readers measured 15–18 and 14–19 ms respectively. This control did
not establish a consistent latency benefit for the smaller cache. Initial JVM RSS ranged from
203 to 289 MiB and Java heap use at trial completion ranged from 9 to 26 MiB. The results
isolate the read adapter and include native SQLite and JVM allocations. Full-recorder memory
under concurrent HTTP work is covered by the [Tomcat comparison](tomcat-concurrency.md).

One-minute host load ranged from 34 to 88 on 16 logical CPUs. Absolute timings depend on
concurrent work, filesystem and cache warmth. The file-backed configurations consistently
required additional temporary space and produced different memory behavior at 2 and 8 MiB.
