# Exact aggregation for filtered event facets

Black Box computes a total and four sets of counts for a filtered event stream. When the
four predicates match, the shipped SQL materializes the matching event rows once, then counts
sources, kinds, tools and normalized project directories. The candidate first groups by
source, kind, tool and session, then sums those counts for each facet. Keep the shipped
aggregation. The candidate adds a full grouping step for diverse events and materially
increases p95 on both supported databases.

## Method

The probe calls `RecordingSqlStore.facetCounts` twice against the same database snapshot.
For the candidate it replaces only the outer aggregation. Both paths use the same parser,
filter SQL, parameters, project-directory normalization, result mapper and top-25 ordering.
Each pair must agree on the expected total, every raw SQL bucket and the entire returned
object. This includes ties beyond the top 25, null tools and root, missing or shared paths.

The synthetic fixture contains 620,000 events with one grouping tuple and 160,000 events
with distinct tuples across 20,000 other sessions. Each case runs one warmup pair and
20 measured pairs, alternating which query runs first. Times include JDBC decoding and
bucket comparison instrumentation. They exclude fixture creation and equality assertions.
The fixture models the columns used by these queries, with primary keys and a session
lookup index. This is a single warm reader without concurrent captures.

SQLite used the bundled 3.45.3 driver, an 8 MiB page cache and in-memory temporary
storage. The six text controls used an FTS5 index over the fixture text. PostgreSQL 16.15
used 4 MiB `work_mem` and allowed two parallel workers per gather. Its free-text control
returned the product's `backfill` reason before aggregation, since the SQLite FTS5 index
is unavailable there. The shared structural cases exercise both databases.

## Results

At commit `d0d5bd93`, all 360 measured pairs and 18 warmup pairs returned identical
counts. Values below are p95 in milliseconds, rounded. A pair of times shows
shipped / candidate.

| Filter and matched events                              | Raw buckets |      SQLite |  PostgreSQL |
| ------------------------------------------------------ | ----------: | ----------: | ----------: |
| One session, 620,000 events with one tuple             |           5 |   401 / 284 |   345 / 319 |
| Exclude the repetitive source, 160,000 distinct tuples |         356 |   199 / 303 |   156 / 240 |
| Both populations, 780,000                              |         360 |   768 / 723 |   457 / 266 |
| Exclude two sources, 140,000 distinct tuples           |         355 |   185 / 274 |   144 / 202 |
| One eight-event session                                |          24 | 1.04 / 0.96 | 1.84 / 1.75 |
| Missing session, zero events                           |           1 | 0.83 / 0.89 | 1.08 / 1.16 |

With SQLite FTS5, the repetitive 620,000-match query improved from 457 to 333 ms.
The 160,000-match diverse query rose from 156 to 270 ms. Excluding one source from the
latter left 140,000 events and raised p95 from 172 to 267 ms. Matching both populations
took 686 / 664 ms. The one-match and empty FTS controls stayed under 0.2 ms. Query
selectivity alone cannot predict which aggregation wins.

A packaged recorder serving a separate synthetic SQLite database also returned HTTP 200
from `/api/events/facets` with exact FTS totals of 620,000, 160,000, one and zero. The
diverse query returned 25 tools and 25 projects as required by the response limit.

## Reproduce

Use Java 21 and a new output directory for each run.

```sh
mvn -q -DskipTests compile dependency:build-classpath -Dmdep.outputFile=target/facet-classpath.txt
facet_cp="target/classes:$(cat target/facet-classpath.txt)"
java -Xmx512m -cp "$facet_cp" scripts/benchmarks/facets/FacetTupleProbe.java sqlite /tmp/facet-sqlite-run
```

For PostgreSQL, use a disposable PostgreSQL 16 cluster with database `blackbox_test` and a
fixture role allowed to create schemas and read the data-directory setting. Supply
`SBA_POSTGRES_TEST_URL`, `SBA_POSTGRES_TEST_USERNAME`, `SBA_POSTGRES_TEST_PASSWORD` and
`SBA_POSTGRES_TEST_EXPECTED_DATA_DIRECTORY` for that cluster. The probe checks the database,
version and data directory before creating a randomly named schema, and drops the schema on
exit. It measures both plans in one repeatable-read, read-only transaction.

```sh
java -Xmx512m -cp "$facet_cp" scripts/benchmarks/facets/FacetTupleProbe.java postgres /tmp/facet-pg-run
```

Each output directory contains a JSON report with every case's bucket count and p50/p95 for
both variants. The SQLite directory also contains the generated fixture.
