# Tool output retention and the trimmed rebuild

Status: shipped behind flags (2026-12-13). The retention job is off by default
(`sba.retention.tool-output.enabled`), `rebuild-trimmed` is a dry run unless `--apply`, and the
guarded cutover has run once, on a local 20.9 GB recorder (see "Full rebuild" below). Operator
steps: [operations](../operations.md),
"Tool output retention". The design and measurements that led here follow the shipped section.

## What shipped

One trimmer (`ToolOutputTrimmer`) serves the going-forward job and the offline rebuild; one
restorer (`ToolOutputRestorer`) serves the load endpoint, the trim-time proof and the rebuild's
sampled check.

- **Shape kept, state out of band.** Only string values longer than 2,048 characters are replaced,
  by their first 1,536 and last 512 characters around `…[trimmed N chars; full output in
transcript]…`. Every other byte of the stored JSON stays as captured. Trim state (pointer, and
  per clipped string its column, leaf, length, SHA-256 and kept lengths) lives in
  `event_payload_trims`, never in the payload.
- **Exact verify-before-trim.** A string is clipped only when the transcript records naming the
  same tool call prove it: verbatim, or, for a string the capture bridge had already clipped, a
  verbatim start and end around a notice of at most 1,024 characters that the trim record keeps.
  The trimmed row is then restored through the restorer and must equal the stored row byte for
  byte before anything is written.
- **Lossless dedup.** `rawHook.tool_input` and `rawHook.tool_response` are dropped when their raw
  JSON equals `tool_input_json` or `tool_output_json` exactly; the trim record restores them.
- **Never trimmed:** intent (decisions, handoffs, observations, ideas, evidence, projections, by
  event type or `metadata.kind`), prompts and every other non-tool event, rows younger than
  `min-age` (14 days).
- **Transcripts.** Claude `<session>.jsonl` plus every `*.jsonl` under `<session>/` (subagents,
  workflow agents) and spilled `tool-results/` files; Codex rollouts, compressed ones through the
  `zstd` command and archived ones by file name under `archived_sessions`; Antigravity `transcript_full.jsonl` by `step_index` = `hookExtras.stepIdx`.
  Paths must resolve, after symlinks, under the configured transcript roots.
- **Load endpoint.** `GET /api/events/{id}/tool-output`: loopback client, `Host` and `Origin`
  only, `Cache-Control: no-store`, 404 when not trimmed, 410 with a reason when the transcript
  can no longer prove the original. Restored text is not redacted (deferred: Black Box is a local
  tool for now); a restore can only ever return the exact stored value, because every clipped
  string must hash to its recorded SHA-256.
- **UI.** Tool rows and command rows with a trimmed preview show **Load full output**, which
  swaps the verified value into the existing renderer.
- **Retention job.** Off by default. Cursor walk over rowids, reads on the reader pool, transcript
  reads outside transactions, `BEGIN IMMEDIATE` batches of at most 200 rows or 50 ms followed by
  an equal pause, a row-unchanged guard on every update, a passive checkpoint every 5 batches, and
  a stop while the WAL is over 256 MB or captures exceed 120 a minute. Full-text search follows
  through the update trigger, so it indexes the preview.
- **Rebuild.** `java -jar … rebuild-trimmed`: never opens the configured database. Clone of the
  snapshot, trim with no batching, full-text index rebuilt through the app's resumable backfill
  (from the trimmed rows, so the live job and the rebuild index the same text), `VACUUM INTO`,
  WAL mode, `ANALYZE`, then a verification report. `--install-dirty-log` and `--cutover` are the
  separate guarded steps.

## Slice rehearsal (2026-12-13)

The machine was shared (load average 7 to 29 on 16 cores), so the rehearsal ran at `nice 15` on a
100,000-event slice, not the whole snapshot. The slice is rowids 600,001 to 700,000 (captured
2026-11-06 to 2026-11-23) of an APFS clone of the verified `pre-deploy-168760d0` snapshot, built
into a standalone database with the production schema, every session and small table, and the
slice's own stream positions, judgments, receipts and embeddings: 2,578,944,000 bytes. The jar
ran with `-Xmx6g --threads=4`.

| Phase                  | Seconds | Notes                                                                 |
| ---------------------- | ------: | --------------------------------------------------------------------- |
| Dry run (default mode) |    69.0 | scan 2.2, trim 66.8; nothing written                                  |
| Scan                   |     6.7 | 90,761 eligible tool rows, 1,186 transcripts                          |
| Trim                   |    68.5 | every transcript read once; 4 worker threads                          |
| Full-text rebuild      |    10.9 | backfill plus `optimize`                                              |
| `VACUUM INTO`          |     2.1 |                                                                       |
| `ANALYZE`              |     0.1 |                                                                       |
| Verify                 |    37.6 | identity 1.3, other tables 2.1, FTS 1.7, restores 29.6, integrity 2.9 |
| Total (`--apply`)      |   127.3 | peak resident memory 5.5 GB                                           |

Result: 2,578,944,000 bytes in, 1,374,576,640 out (53%). Per event, excluding the fixed tables,
24.6 KB became 12.5 KB.

| Characters (millions) | Before | After |
| --------------------- | -----: | ----: |
| `text`                |  478.4 | 273.2 |
| `tool_input_json`     |   95.4 |  65.6 |
| `tool_output_json`    |  477.9 | 264.5 |
| `metadata_json`       |  707.0 | 131.0 |

Every one of the 90,761 eligible rows was trimmed (68,895 clipped strings, 181,120 `rawHook`
copies removed, 1,024,350,280 characters). Transcript evidence: 86,623 found, 2,912 missing file,
546 id not found, 680 no pointer; those rows got the lossless dedup only. Pages on disk:
`agent_events` 1,871 MB to 851 MB, full-text index 487 MB to 274 MB, new `event_payload_trims`
71 MB.

Verification passed every check: per source and type counts, rowids, untrimmed rows and all 17
other tables byte-identical, 0 of 480 intent rows trimmed, a complete full-text index with a clean
FTS5 `integrity-check`, `integrity_check`, `foreign_key_check`, and 1,000 of 1,000 random trimmed
rows restored exactly.

Through the real endpoint: the trimmed output served by the packaged jar answered 1,000 random
trimmed events with 1,000 byte-exact originals, all `Cache-Control: no-store` (p50 2 ms, p95
6.9 s, max 7.5 s; slow loads are Claude sessions whose folders hold many workflow agents, read in
full each time). Non-loopback `Host` or `Origin` got 403. An earlier pass returned one
`410 unreadable` while a live session folder changed mid-walk; the walk now skips files that
vanish.

What stays long: Claude transcripts keep `Edit`'s `originalFile` empty and omit some `Read`
results, so those values cannot be proven and are kept; `text` that is not JSON is clipped only
when it appears whole in the transcript.

Extrapolation, unverified: the snapshot's rows older than 14 days hold roughly 18 GB; at the
slice's 0.51 ratio the whole 20.6 GB database would rebuild to about 11 to 12 GB. Trimming would
take about 11 minutes at 4 threads and the whole `--apply` run 20 to 30 minutes. The slice is
heavier per event than the average old row, so treat both figures as rough.

## Full rebuild (2026-12-13)

A full `--apply` run on a verified 20.9 GB snapshot of a local recorder wrote a 13.47 GB database
that passed every verification check, including 1,000 of 1,000 sampled restores. The guarded
cutover then copied the 697 events captured after the snapshot and replayed 0 logged updates.
The first attempt failed its sampled restores at 998 of 1,000: two reads of transcripts that
changed while they were read returned `unreadable`. A rerun passed, and a separate check of 3,000
trimmed events through the load endpoint returned every original.

## Where the space goes

Measured 2026-12-13 on an APFS clone of a 20.6 GB recorder snapshot (1,187,180 events).

- Tool events are about 96% of payload bytes.
- Rows captured before about 2026-12-12 average 15 KB. Their `metadata.rawHook` repeated the
  hook payload, including the tool input and output already stored in their own columns, and
  `text` repeated a rendering of the output.
- Rows since then average 3 to 9 KB. The capture hook writes a compact envelope
  (`compact_tool_capture.v1`) that clips strings at 16,000 characters, omits `rawHook` on tool
  events and records a replay pointer: transcript path and tool-use id.
- Intake is about 39,000 events per 14 hours: roughly 95 MB tool output, 78 MB tool input and
  40 MB metadata. A per-field ingest cap would save 1% (32 KB) to 14% (16 KB on input) of that,
  so no new ingest cap is proposed; ingestion redaction already clips each string at 50,000
  characters.

## Transcript pointers

97 to 100% of tool events since the first capture carry a transcript path and a tool id, either
at the top of `metadata` or inside `rawHook`. Whether the transcript still holds that id:

| Source      | Where the tool call lives                                                                                          | Resolves                                                  |
| ----------- | ------------------------------------------------------------------------------------------------------------------ | --------------------------------------------------------- |
| Claude      | `<session>.jsonl`, or anywhere under the `<session>/` folder (subagents, workflow agents, spilled `tool-results`)  | 95 to 99% of files exist                                  |
| Codex       | `rollout-*.jsonl`; older rollouts are compressed in place to `rollout-*.jsonl.zst` or moved to `archived_sessions` | files exist once `.zst` and `archived_sessions` are tried |
| Antigravity | `transcript_full.jsonl` has no tool ids; the hook's `hookExtras.stepIdx` equals the step's `step_index`            | step found                                                |

On a 40,000-row slice from early November, 94% of tool rows resolved (file present and id
found), 4% had a missing file, 0.3% had an id absent from the file and 1% had no pointer.

## Rehearsal

`scripts/maintenance/rehearse_trimmed_rebuild.py` builds three fresh databases from a rowid slice
of a copy, each with the production indexes and a filled FTS5 table. Use a new private output
directory. The script refuses to overwrite `full.db`, `trim.db` or `dedup.db`. Choose a rowid
range containing events and use Python with SQLite 3.43 or newer and FTS5. Put `zstd` on PATH
when checking compressed transcripts. If a run stops after writing outputs, retry with a
fresh directory.

Results for the slice from 600,001 to 640,000 follow.

| Variant             | Bytes per row | Notes                                                                            |
| ------------------- | ------------: | -------------------------------------------------------------------------------- |
| Verbatim            |        24,756 | baseline                                                                         |
| Lossless dedup      |        18,322 | `rawHook` keys equal to the stored input, output or prompt removed (75,366 keys) |
| Preview and pointer |         7,382 | resolvable tool rows keep a 2 KB preview; 34,997 rows trimmed                    |

The trimmed build took 34 s for 40,000 rows, including 4.5 GB of transcript reads; `quick_check`
passed on every output. Only 1.7 MB of the slice's 199 MB of tool-event `text` exactly equals an
output string, so dropping `text` is not provably lossless.

Extrapolation, unverified: applying the slice's ratios (0.30 and 0.74) to the roughly 18 GB held by
rows older than 14 days, and keeping the 290,000 recent rows (about 2.6 GB) as they are, the
whole database would rebuild to about 8 GB with previews, or about 16 GB with lossless dedup
alone. The slice is heavier than the average row, so treat both as rough.

## Red-team findings that changed the design

What shipped handles findings 1, 3, 4 and 5 as written. These are not done, or done differently:

- **Finding 2, redaction.** Transcript redaction on load is deferred while Black Box is a
  local tool.
  The rule "rows where ingest redaction fired are never trimmed" is not implemented: the trimmer
  has no redaction check and relies on exact verification instead. A string redacted at ingest
  differs from the transcript, so it is trimmed only when the transcript still proves the stored
  value: its head and tail verbatim around a short middle that the trim record stores, and that
  middle is then the redaction marker, not the secret. A restore rebuilds the stored, redacted
  value and checks its SHA-256, so the endpoint never returns the secret; a string that cannot be
  proven that way stays untrimmed. The rest of finding 2 (root confinement after symlinks, matched
  result only, `no-store`, Host and Origin checks) shipped.
- **Finding 6, full-text search.** Done the opposite way. The rebuild indexes the trimmed rows,
  and the going-forward job reindexes the preview through the update trigger, so words that sit
  only in a clipped middle stop matching. Filling the index from untrimmed values was not built.
- **Finding 7, portable pointers.** Pointers are still absolute paths. Codex rollouts moved to
  `archived_sessions` are found by file name; nothing else is relocated.

Transcripts are now the only full copy of a trimmed value, so their retention matters: Claude
Code deletes transcripts after `cleanupPeriodDays` (30 days by default). The recorder warns at
startup, and `rebuild-trimmed` warns in its report, when a Claude config folder keeps that period
under 365 days; see `docs/operations.md`.

An adversarial review (`ask-logos --mode redteam`, 2026-12-13) found these, in severity order:

1. **"Resolves" is not "reproduces".** The transcript's tool result is a different
   representation from the stored hook payload, and an id being present proves neither that the
   full value is there nor that it is the same. A trim must run the real loader, apply the
   current redactor, and compare the result with the stored value before deleting anything. The
   verified snapshot stays as the last full copy.
2. **The load endpoint bypasses redaction and reads paths from metadata.** It must confine reads
   to the known transcript roots after resolving symlinks, return only the matched tool result,
   redact it, send `Cache-Control: no-store` and check Host and Origin. Rows where ingest
   redaction fired are never trimmed.
3. **A cutover that copies only rows newer than the snapshot misses later updates.** Only
   `HumanTurnBackfill` updates `agent_events` today, but the cutover should log updated and
   deleted rowids with triggers from the snapshot onwards and replay them.
4. **The file swap can replay a stale WAL or split writes across inodes.** Stop the service
   through launchd, confirm no process holds the file, checkpoint with `TRUNCATE` until no `-wal`
   remains, and swap within one volume.
5. **An in-band preview object breaks structured readers** (`json_extract` on tool input, diff
   views) and can be forged by tool output that contains the marker. Keep the JSON shape, clip
   only long string leaves, and record trim state outside the payload.
6. **FTS drift.** A contentless FTS5 delete must replay exactly the indexed values. A rebuild
   should fill FTS from the untrimmed values, so search keeps today's recall and "same MATCH
   rowid sets before and after" becomes an exact check.
7. **Restores on another machine get dead pointers.** Store pointers as a root plus a relative
   path, and add transcript roots to the backup set or clone transcripts into a Black Box folder
   at trim time.

Its cheaper alternative: lossless dedup first, and, instead of transcript pointers, a
content-addressed, zstd-compressed sidecar file for values over 2 KB. Full output then stays
redacted and byte-verifiable, with no path handling and no unresolvable rows.

## Order proposed before the build (history)

1. Lossless dedup in the rebuild (about 26% on old rows, nothing lost).
2. Decide between transcript pointers (no new store) and a
   sidecar blob file, with the guards above either way.
3. Rebuild only on a quiet machine with explicit approval: offline build from a verified
   snapshot, then the guarded cutover.
