# Storage cost of new command receipts

Two disjoint samples of historical post-tool hooks ran through the current direct hook. Each
normalized event went to two fresh, offline SQLite recorders. The first stored the complete
redacted result. The second used the default command receipt and 2,048-byte output tail.
The historical database was opened read-only, and all four fixture databases passed
`PRAGMA integrity_check`.

| Measurement (bytes unless noted)                    |   Sample A |   Sample B |
| --------------------------------------------------- | ---------: | ---------: |
| Matching events stored by each recorder             |      1,244 |      1,235 |
| Historical text, input, output and metadata columns | 21,494,102 | 18,544,992 |
| Same four columns after hook normalization          |  8,607,406 |  7,426,487 |
| Same four columns with command receipts             |  6,264,549 |  5,311,977 |
| Database growth after normalization                 | 14,180,352 | 12,947,456 |
| Database growth with receipts                       | 11,513,856 | 10,440,704 |
| FTS5 growth after normalization                     |  2,961,408 |  2,842,624 |
| FTS5 growth with receipts                           |  2,543,616 |  2,408,448 |

The second recorder produced 1,624 command receipts, including 748 truncated results.
Every hash and byte count matched the full redacted JSON in its paired baseline. Event
types and casing, input, time, source, session identifier, text, and all other metadata
matched across all 2,479 pairs. The 855 outputs without a command receipt and 876 small command outputs
were byte-identical. Each FTS index contained one entry per stored event.

The four payload columns were 71.1% smaller than the historical columns across both samples.
Total database growth averaged 8,856 bytes per sampled post-tool event. This workload alone
does not establish the 2 GB per million events storage target.

## Measurement method

The closed source contained 685,173 events. The two samples selected positive SQLite rowids
congruent to 211 and 74 modulo 503. Each covered 1,366 possible positions. Seven positions
had no row, 206 were outside the selected post-tool sources or event types, one lacked a
replayable raw hook, and the hook emitted no capture for 39. The retained samples contained
Claude and Codex hooks. Separate migration fixtures cover Antigravity result/error semantics.

For each eligible event, the hook read its historical raw object on stdin. Both recorders
received the same normalized body with a fixture project, a stable pseudonymous session ID
and the original observation time. This preserves session grouping and avoids workstation
lookups during ingest. Neither recorder contacted a model or an external index. No archive
was enabled. After shutdown, database size was computed as page count times page size,
subtracting that recorder's empty schema footprint. FTS size is the sum of its virtual and
shadow table pages from SQLite `dbstat`. The samples measure new writes and do not estimate
the effect of rewriting historical rows.
