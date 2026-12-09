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
