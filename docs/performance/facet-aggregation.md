# Exact aggregation for filtered event facets

Black Box computes a total and four sets of counts for a filtered event stream. When the
four predicates match, the shipped SQL materializes the matching event rows once, then counts
sources, kinds, tools and normalized project directories. The candidate first groups by
source, kind, tool and project, then sums those counts for each facet. Keep the shipped
aggregation. The candidate adds a full grouping step for diverse events and materially
increases p95 on both supported databases.

The numbers below describe the earlier session-based lookup. The probe now groups both
queries by the project key on each event.

## Method

The probe calls `RecordingSqlStore.facetCounts` twice against the same database snapshot.
It observes SQL on a dedicated fixture connection outside the server's reader pool and
SQLite request deadline.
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

## Counts after selecting a facet

Selecting a source, kind, tool or project has different semantics from the filters above.
Its own list shows the counts available if the user switches their selection. The other lists
and total keep the original filter. With one or two selected fields, SQLite now materializes
the fully filtered rows once and runs a separate query for each selected field. Exclusions,
session filters and text search apply to both paths. SQLite orders tied values before the
top-25 cutoff so that supplementary Unicode and BMP labels retain their database ordering.

Across twelve SQLite cases with twelve alternating pairs apiece, every response matched
the baseline. The first and second times in each cell are p50 and p95 in milliseconds.
With twelve measurements, the p95 is the slowest observed call. Other local work ran during
this comparison. The independent and shared queries alternated on the same database.

| Filter                                | Matches | Independent |      Shared |
| ------------------------------------- | ------: | ----------: | ----------: |
| One broad source                      | 620,000 |   504 / 576 |   374 / 488 |
| One narrower source                   |  20,000 |   423 / 464 |   103 / 118 |
| Tool                                  |   1,932 |   686 / 873 |   144 / 172 |
| Project substring and excluded source | 154,768 | 1262 / 1390 |   429 / 628 |
| Source and kind                       |   1,177 |  485 / 1105 |   274 / 540 |
| Broad source with a text search       | 620,000 |   862 / 944 |   570 / 640 |
| Source and one-match text search      |       1 | 0.34 / 0.53 | 0.21 / 0.37 |
| Source and one-match session          |       1 | 0.16 / 0.18 | 0.16 / 0.19 |
| Missing source                        |       0 |   410 / 566 |    78 / 267 |

PostgreSQL keeps its independent plans. Sharing rows there slowed a broad 620,000-match
single-source query from 207 to 235 ms p95, and a two-field selection on the same population
from 264 to 283 ms. SQLite keeps independent plans for three or four selected fields.

Both packaged recorders returned identical HTTP 200 responses on a separate SQLite fixture
for five source, text, kind and exclusion combinations. Each had one warmup and four
measured requests. Median HTTP latency fell from 1,352 to 624 ms for 620,000 matches,
233 to 102 ms for 20,000, and 28 to 10 ms for a single FTS match. Each unchanged facet
returns at most 25 rows from SQL before JDBC decoding.

The include probe uses the same 780,000 rows with source/kind, tool, event-type and
session indexes. It loads a compiled baseline recorder alongside the current recorder,
runs both against the same connection, and checks the full response and expected total on
every pair. Compile the baseline revision in a separate checkout. The following commands
use its `target/classes` and the current checkout's `facet_cp` from above.

```sh
mkdir -p target/facet-probe
javac --release 21 -cp "$facet_cp" -d target/facet-probe scripts/benchmarks/facets/*.java
java -Xmx512m -cp "target/facet-probe:$facet_cp" FacetIncludeProbe \
  sqlite /tmp/facet-includes-run 12 /path/to/baseline/target/classes
```

Use `postgres` with the guarded fixture configuration above for the PostgreSQL control.
