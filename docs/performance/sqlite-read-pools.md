# SQLite capture under concurrent reads

Two packaged builds ran the same HTTP workload on separate disposable SQLite databases. The
baseline was `300dddb5`. In each of three rounds, four clients requested the unassigned braid
list. Four more posted an observation each 200 ms later. Both builds used a one-second Hikari
acquisition timeout and the offline profile. The test queried each database afterward to count
the stored observations.

The braid list had one row. A fixture view over its table used a 50-million-step recursive
counter in the predicate to keep all four readers busy. This measures behavior under saturation;
ordinary list latency depends on the actual query and data.

| Measurement | Shared pool | Dedicated writer and bounded readers |
| --- | ---: | ---: |
| Captures returning HTTP 200 | 0/12 | 12/12 |
| Captures persisted | 0/12 | 12/12 |
| Median capture response | 1,013 ms (HTTP 500) | 17 ms (HTTP 200) |
| Slowest capture response | 1,030 ms | 35 ms |
| Median deliberately slow read | 5,769 ms (HTTP 200) | 2,011 ms (HTTP 503) |
| Slowest deliberately slow read | 7,225 ms | 2,031 ms |

Each interrupted read returned `Retry-After: 2` and logged one warning without a stack trace.
The HTTP regression test exercises reader reuse after an interruption and read-your-writes in
a nested operation. The saved-meld HTTP test exercises concurrent successful list and capture
requests against ordinary rows.

```sh
mvn -Dtest=SqliteReadPoolHttpTest,SavedMeldReadPoolHttpTest,SqliteTransactionManagerTest test
```

## Project alias lookups

A packaged server and an independent CLI process shared a disposable SQLite database. The
server first read a project graph for an unlinked path. After Git metadata appeared, a CLI
capture discovered the worktree. The next graph request resolved the new owner. Adding and
deleting a manual merge via HTTP changed the graph immediately while preserving the session cwd.

A second fixture in each database added 835 aliases and 1,494 sessions. Each endpoint had
three warmup requests followed by 25 measured requests with JDBC SQL logging enabled.

| Operation | Revision queries before | Revision queries after | Median before | Median after |
| --- | ---: | ---: | ---: | ---: |
| Repeated capture in one ordinary cwd | 25 | 0 | 3.66 ms | 2.70 ms |
| Project graph through an alias | 100 | 25 | 4.19 ms | 2.84 ms |
| Project catalog | 25 | 25 | 11.96 ms | 9.27 ms |

Both builds reused the full alias graph throughout the measured requests. Timings vary with
local load. Each graph now expands its scopes once and uses that list for its events, saved melds
and total count. Catalog reads keep one revision check to see writes by other processes.

A session pin tracks the raw cwd. Discovered Git aliases remain durable when a worktree moves.
Manual and voice pins check the database revision because operators can delete those aliases.
For a previously unlinked cwd, discovery rechecks the recorded paths and their file identities.
It also checks modification time and size for Git pointer files. A new marker at an intermediate
ancestor is picked up within 30 seconds on an active session. The cwd and session caches each
hold up to 4,096 entries and evict the least recently used entry.

## Whole-corpus event facets

Two isolated servers queried copies of a frozen SQLite backup containing 622,085 events and
11,514 sessions. All requests used the two-second reader deadline. A reference aggregation
checked every field's top 25 values, the totals and their ordering against the HTTP responses.
The unfiltered query produced 1,742 distinct groups before ranking. The meaningful and human
views counted 578,739 and 11,828 events respectively.

The former materialized query exceeded the deadline on five consecutive first-round reads of
the whole corpus. Using the existing source/kind, tool and session indexes made five of five
reads succeed with a median of 128 ms. For meaningful events, subtracting the excluded no-tool
rows preserves the same ranking. In six alternating warmed requests on each version, the
previous query completed once. All six new requests succeeded in 447–634 ms.

With serialized snapshots enabled, 18 repeated reads per view had median response times of
1.2–2.4 ms. Conditional requests returned HTTP 304 with empty bodies in 1.3–2.3 ms.
The first successful full and meaningful snapshot reads took 900 and 1,441 ms. A subsequent
capture changed the validator and increased the count by exactly one. Cold paging and concurrent
database work can still exceed the read deadline. Filtered and relative-time queries bypass the
snapshot. These measurements use the existing indexes and add no database migration.

That commit-keyed snapshot was later replaced for facets by a time-boxed one (see
[SQLite read plans](sqlite-read-plans.md#whole-corpus-facet-counts)): captures land every few
seconds on a live recorder, so a commit-keyed snapshot recounted the ledger on nearly every load.
Query-free counts now stay at most 15 s old and keep the weak validator, so 304s still apply
while the snapshot is unchanged. Graph and idea snapshots stay commit-keyed.

## Continuity diagnostics

A disposable recorder served the same 622,086-event database throughout this comparison.
The lint examined 3,207 typed captures and returned 527 findings. Three requests each
covered the default report, an unmatched project and a 1,000-finding limit.

With the event type and chronology index present, all nine requests succeeded in
50–145 ms. After removing only that derived index from the disposable database, all nine
returned a retryable HTTP 503 at the two-second reader deadline. Recreating the index
and its planner statistics restored all nine requests in 50–98 ms. The scan counts,
rule totals, finding IDs and ordering matched the first round for all three request
shapes. The comparison excluded the request timestamp and the changing age in hours.

## Search backfill and foreground captures

A startup backfill shares SQLite's single writer with ordinary captures. A local rehearsal used
two closed snapshots. From each, eight evenly spaced windows of 5,000 rows supplied the original
indexed text, tool name and JSON fields to an isolated fixture with synthetic identities and one
seed row. Every run opened a fresh copy with empty FTS postings. Optional providers were disabled.

The packaged recorder ran its normal startup pump. Six warmup captures and an open SSE subscription
preceded 48 Claude PostToolUse shell hooks, scheduled 75 ms apart with up to ten simultaneous
callers. Each hook carried about 18 KB of synthetic output and used its ordinary three-second HTTP
deadline. A local probe measured each batch from entry after transaction acquisition through
commit and writer release. A run without foreground requests measured rebuild cost separately.

Each setting had four loaded runs, two per corpus. HTTP p95 is the range of per-run values
for attempts overlapping backfill and includes timeouts. Writer hold is the largest observed
batch under load. Rebuild time is the median of the four runs.

| Rows per transaction | Pause after commit | HTTP ACKs within 3 s | Longest writer hold | Overlapping HTTP attempt p95 | Loaded rebuild |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 10,000 | 0 ms | 122 / 192 | 2,568 ms | 3,010–3,012 ms | 6.86 s |
| 512 | 0 ms | 176 / 192 | 260 ms | 2,637–3,010 ms | 7.96 s |
| 512 | 2 ms | 192 / 192 | 246 ms | 185–1,335 ms | 8.21 s |
| 1,024 | 2 ms | 192 / 192 | 459 ms | 1,640–1,839 ms | 6.96 s |
| 1,024 | 5 ms | 192 / 192 | 660 ms | 763–1,541 ms | 8.47 s |

The 512-row, 2 ms setting had the shortest measured maximum writer hold and the lowest worst-run
foreground HTTP p95. Its no-capture median was 7.96 s across four runs, compared with 6.75 s at 10,000 rows.
The pause starts after the batch commits and releases its connection. Historical text length,
FTS segment merges and storage latency still affect each transaction's duration.

All 960 measured hooks committed once, appeared in durable SSE order and matched the capture
search term. The baseline included commits whose HTTP response missed the hook deadline. Eight
fixed FTS terms produced the same ordered event IDs and BM25 scores in every loaded run. The first
corpus returned 51,658 term hits and the second returned 57,681. The regression suite checks
the 512-row limit with gaps in SQLite rowids and verifies final search coverage.

```bash
./mvnw -Dtest=EventFtsIndexTest,EventFtsUpdateProjectionTest test
```

### Stopping during backfill

When the recorder's application context closes, the pump stops requesting batches. It checks
again after acquiring a queued writer. A transaction already posting a batch can finish and
commit its progress. On restart the pump resumes at that committed rowid, while incomplete-index
search remains available through the fallback query.

A packaged SQLite rehearsal sent SIGTERM while real hook traffic was active and a slow HTTP
upload was draining. With the signal between batches, the previous worker started 29 more
transactions during shutdown. The revised worker kept its checkpoint at row 1,024. With the
signal inside a batch, the previous worker started 32 additional transactions. The revised
worker committed the active batch from 512 to 1,024 and started zero further batches.

The second fixture restarted with 80,001 original target rows. All four shell-hook submissions
and the in-flight HTTP capture were acknowledged and replayed in durable order. Search worked
before the interruption and immediately after restart. The finished index covered all 80,006
stored events. The stop produced no backfill failure warning or premature completion message.
