# Tool output retention and the trimmed rebuild (design, not shipped)

Status: proposal, rehearsed offline on a copy. Nothing here runs against a live recorder, and no
code path trims stored events today.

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

| Source      | Where the tool call lives                                                                                         | Resolves                         |
| ----------- | ----------------------------------------------------------------------------------------------------------------- | -------------------------------- |
| Claude      | `<session>.jsonl`, or anywhere under the `<session>/` folder (subagents, workflow agents, spilled `tool-results`) | 95 to 99% of files exist         |
| Codex       | `rollout-*.jsonl`; older rollouts are compressed in place to `rollout-*.jsonl.zst`                                | files exist once `.zst` is tried |
| Antigravity | `transcript_full.jsonl` has no tool ids; the hook's `hookExtras.stepIdx` equals the step's `step_index`           | step found                       |

On a 40,000-row slice from early November, 94% of tool rows resolved (file present and id
found), 4% had a missing file, 0.3% had an id absent from the file and 1% had no pointer.

## Rehearsal

`scripts/maintenance/rehearse_trimmed_rebuild.py` builds three fresh databases from a rowid slice
of a copy, each with the production indexes and a filled FTS5 table. Slice 600,001 to 640,000:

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

## Red-team findings that change the design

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

## Proposed order

1. Lossless dedup in the rebuild (about 26% on old rows, nothing lost).
2. Decide between transcript pointers (Nathan's original preference, no new store) and a
   sidecar blob file, with the guards above either way.
3. Rebuild only on a quiet machine with explicit approval: offline build from a verified
   snapshot, then the guarded cutover.
