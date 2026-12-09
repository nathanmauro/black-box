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
