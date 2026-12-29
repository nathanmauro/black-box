# Storage diagnostics

`GET /api/diagnostics/storage` returns one read-only snapshot of storage health: the database
footprint, per-table row counts, full-text and embedding index parity, redaction counters, and the
state of the nightly backup manifests. It is for operators and agents checking that the recorder,
its indexes, and its backups agree with each other.

```bash
curl -fsS http://localhost:8766/api/diagnostics/storage | jq
curl -fsS 'http://localhost:8766/api/diagnostics/storage?verifyIndexBindings=true' | jq .indexes.fullText
curl -fsS 'http://localhost:8766/api/diagnostics/storage?verifyChecksums=true' | jq .backups
```

The endpoint sits behind the same [authentication](authentication.md) boundary as the rest of
`/api` when authentication is enabled. Only `GET` is routed.

## Safety contract

- **Read-only.** Counts, `PRAGMA` readings, file sizes, and a directory listing. No checkpoint,
  `VACUUM`, `ANALYZE`, repair, or rebuild, and nothing is written to the database or the backup
  directory.
- **Sanitized.** File names but never directories. Counts but never content. No hash, salt, MAC,
  configured value, redaction pattern, or setting name. Tests assert that none of those, including
  the temporary directory and home path, appear in a response.
- **No secrets held.** The backup passphrase is never read. Manifest MACs are therefore reported as
  `"authentication": "not_verified"`. Cryptographic verification stays with the offline
  `restore-test` (see [database recovery](database-recovery.md)).

### Capture availability during a scan

On SQLite, database footprint, ordinary-table counts and each index parity check use the
reader pool. The per-table counts share one read transaction. Each parity check compares
its own counts in one read transaction. Captures can commit between sections. Backup
listing and optional checksumming run after those transactions release their connections.

If a SQLite full-text feed or parity check exceeds its read deadline, HTTP returns `503` with
`sqlite_read_timeout` and `Retry-After: 2`; a facet count reports `reason: "timeout"` instead.
The next search can use the same index.
A broken index still triggers the existing fallback and re-probe.

An isolated recorder scanned copies of a 622,085-event backup while accepting synthetic
captures. Each of four scans overlapped 20 queued-in-sequence HTTP captures. On the
previous build, the slowest capture in each round took 396–6,669 ms. With diagnostics
on readers the slowest took 11–22 ms. All 160 captures across the two builds succeeded.
The cold scans themselves still took 7–10 seconds. SQLite's progress handler checks VM
work and does not provide a wall-clock limit on every page read. For routine monitoring,
the lightweight doctor endpoint omits per-table counts and index comparisons.

## Fields

| Section              | What it reports                                                                                                                                                                                                                                                                                                                                                                                                |
| -------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `database`           | `backend`, main file name, `fileBytes`, `walBytes`, `shmBytes` (0 when absent), `journalMode`, `pageSize`, `pageCount`, `freelistPages`. File fields are null on PostgreSQL.                                                                                                                                                                                                                                   |
| `tableRows`          | Row count per ordinary table. Virtual tables are skipped and their shadow tables are counted, which is the same selection the backup manifest records, so the two can be compared directly.                                                                                                                                                                                                                    |
| `indexes.fullText`   | `agent_events` rows against `event_fts` rows. `in_sync`, `drift` (counts or verified row IDs differ after backfill), `backfilling`, `unavailable`, or `not_applicable` on PostgreSQL, plus the resumable backfill's progress.                                                                                                                                                                                                      |
| `indexes.embeddings` | Embeddable events (decision, handoff, observation, idea, evidence) against current-model embeddings, orphaned and other-model embeddings, session summaries, and, with sqlite-vec, `memory_vec` rows against canonical current-model rows. Status is `vector_drift` first, then `in_sync`, `missing_embeddings`, or `embedding_disabled`. An event with blank text counts as embeddable but is never embedded. |
| `redaction`          | Process-lifetime counters per channel (`ingest`, `export`, `summary`): texts inspected, texts changed, characters inspected. Also whether ingestion rules are on, whether they are the defaults, and how many configured secret values are masked. Counters reset when the service restarts.                                                                                                                   |
| `backups`            | The newest manifests (at most 12) in the configured directory, each checked for the sealed envelope and fixed KDF parameters, supported format and archive cipher, a label that matches the file name, a valid `created_utc`, `integrity_check = ok`, and a sibling archive whose size matches. Archive names that look like paths are refused, not resolved. Symlinked manifests are ignored.                 |

`backups.status` is decided by the newest manifest per database label: `ok`, `stale` (older than
`backup-max-age-hours`), `failed` (any problem code), `no_manifests`, `missing_directory`, or
`not_configured`. Older sets are listed but do not affect the status.

The default full-text check compares row counts. With `verifyIndexBindings=true`, it also
checks membership of every canonical SQLite row ID when the counts agree after backfill.
`rowIdsMatch` is true or false for a verified result and null when unverified. This optional
scan uses the ordinary reader deadline and returns HTTP 503 if it runs out of time. It verifies
row IDs only. The offline copy verifier also compares ranked search results.

`verifyChecksums=true` also recomputes the SHA-256 of the newest archive per label. That reads every
archive byte, so it is off by default.

## Configuration

| Variable                               | Default                                      | Purpose                                                                                              |
| -------------------------------------- | -------------------------------------------- | ---------------------------------------------------------------------------------------------------- |
| `SBA_DIAGNOSTICS_BACKUP_DIR`           | `~/.local/share/sba-agentic/backups/nightly` | Directory holding the local copy of the sealed manifests and archives. Blank skips the backup check. |
| `SBA_DIAGNOSTICS_BACKUP_MAX_AGE_HOURS` | `36`                                         | Age after which the newest manifest for a label is reported `stale`.                                 |

The default matches the nightly job's `SBA_BACKUP_LOCAL_DIR`. If that job writes elsewhere, point
`SBA_DIAGNOSTICS_BACKUP_DIR` at the same directory.

For the decision, handoff and braid trail itself, see
[Continuity diagnostics and braid-graph export](continuity-diagnostics.md).

## Recorder health

Open `/api/diagnostics/doctor` in a browser signed in to the recorder, or run the live check
from the repository.

```sh
./scripts/blackbox doctor --url=http://127.0.0.1:8766
./scripts/blackbox doctor --url=http://127.0.0.1:8766 --check
```

Each response includes an overall status, per-check values, units, thresholds, observation
counts, and a next action. An alert takes priority over unknown evidence. With `--check`,
the command exits 0 for `ok`, 1 for `alert`, and 2 for `unknown`. HTTP or connection failures
return the curl exit code. On a protected deployment, a signed-in browser or an authenticated
API client can read the same endpoint. The command sends no credentials automatically.

| Check           | When it alerts                                                                    | Evidence                                                                                                                                                                                                                            |
| --------------- | --------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Backup age      | More than 26 hours old, or the newest local SQLite backup fails structural checks | The newest sealed manifest and sibling archive for `blackbox-nightly`. The offline restore test verifies its contents and authentication. Missing or unreadable manifests and PostgreSQL backups report `unknown`.                  |
| Link silence    | More than 7 days since the last session link                                      | The latest link creation time across all relationship types. An empty link table or future timestamp reports `unknown`.                                                                                                             |
| HTTP 5xx rate   | More than 1% of completed requests return a 5xx, with at least 20 observations    | The current UTC minute and four preceding minutes of REST and MCP requests. Doctor reads, static assets, and Actuator traffic are excluded. Fewer observations report `unknown`.                                                    |
| Database growth | More than 1 GiB/day                                                               | Two size readings from the same running process, at least 1 hour and at most 48 hours apart. SQLite uses committed database pages, including free pages. PostgreSQL uses the size of the current database, including other schemas. |

Size readings are taken when doctor runs. A fresh server, a long gap between reads, or a
standalone JAR process has no growth baseline. Run the live check again in 1 to 48 hours.
The standalone `java -jar <application.jar> doctor` returns `storage`, `localAi` and `health`.
Use the storage diagnostics endpoint for index details. Its request window starts empty.

Set `sba.diagnostics.doctor.backup-label` to select a different SQLite backup label.
Set `sba.diagnostics.doctor.max-error-percent` and
`sba.diagnostics.doctor.max-growth-bytes-per-day` for local thresholds. Doctor reads
manifest structure and archive sizes without hashing archives, recomputing table counts, or
sending alerts to an external system.
