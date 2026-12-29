# Database snapshots and recovery rehearsals

> **Audience and status:** operators. The backup CLI is shipped; the rehearsal described here was
> verified only with disposable fixtures, not against an installed service.

Black Box's selected relational database is canonical. SQLite remains the local default;
PostgreSQL is a separate optional deployment. A snapshot preserves that database's recorded state;
it does not synchronize deployments or prove that every external transcript was captured.

The standalone [backup CLI](../scripts/storage/blackbox_backup.py) never starts Spring, runs startup
migrations, or retires legacy tables. It uses SQLite's native backup API or a PostgreSQL custom-format
archive. It does not export a known table list or reconstruct vector indexes from logical records.

The verification described here uses disposable fixtures and does not establish recovery for an
installed database. A production recovery plan still needs a chosen destination, protected artifact storage, retention,
restore rehearsal, and confirmation of the external files required by that deployment.

## Plan before executing

The recovery commands and hook audit require Python 3.9 or newer. Copy verification, hook
projection and the delta rehearsal need Python 3.11+ for SQLite row limits.
Recovery commands without `--execute` print one JSON plan and return without
opening a database, invoking PostgreSQL tools, or creating an output file or directory. Plan output
checks argument syntax; it does not prove source availability, credentials, disk space, or restore
readiness.

These paths and connection settings are disposable examples, not an installed service:

```bash
python3 scripts/storage/blackbox_backup.py sqlite \
  --source ./fixtures/blackbox.db --output ./artifacts/blackbox.snapshot.db

python3 scripts/storage/blackbox_backup.py postgres \
  --host 127.0.0.1 --port 55432 --database blackbox_fixture \
  --username fixture_owner --schema rehearsal_001 \
  --output ./artifacts/blackbox.snapshot.dump
```

To create an artifact, inspect the plan, create a private destination directory separately, and
repeat the chosen command with `--execute`. The output must not exist. Existing files, directories,
and even dangling output symlinks are refused. Output directory components must be real directories,
not symlinks; use their canonical paths on systems with temporary-directory aliases. The caller
must control the destination directory and keep its ancestors stable during execution.

The tool stages data in a private directory, validates it, computes its SHA-256, and publishes the
finished file atomically without replacing any existing name. Files have mode `0600`; staging
directories have mode `0700`, independent of a permissive umask. Use a local filesystem supporting
hard links and file/directory fsync. Normal failures remove staging data and never report completion.
An abrupt process kill or machine failure can leave a hidden `.blackbox-backup-*` staging directory;
it is not a completed backup. A crash after atomic publication can leave a valid artifact even if
completion JSON was never delivered. Inspect and rehearse that artifact before relying on it.

Successful execution prints one JSON object:

```json
{
  "status": "complete",
  "backend": "sqlite",
  "format": "sqlite3",
  "scope": { "source": "/example/fixtures/blackbox.db" },
  "output": "/example/artifacts/blackbox.snapshot.db",
  "bytes": 8192,
  "sha256": "<64 lowercase hexadecimal characters>"
}
```

A plan has `status: "planned"` and omits `bytes` and `sha256`. PostgreSQL uses
`format: "postgres-custom"` and a scope containing `host`, integer `port`, `database`, `username`, and
`schema`. The artifact is exactly the requested output file; there is no metadata sidecar. Preserve
completion metadata separately with the artifact. A checksum detects later byte changes; it is not
a restore rehearsal or proof of capture completeness.

Failures exit nonzero and print only `{"status":"failed","error":"<stable_code>"}`. The tool does
not echo arguments, exception details, tool stderr, passfile paths, or credentials on failure.
Common codes include `output_exists`, `unsafe_or_missing_output_parent`, `sqlite_sidecar_destination`,
`invalid_sqlite_source`, `sqlite_backup_failed`, `sqlite_backup_timeout`, `postgres_tools_missing`,
`postgres_dump_failed`, and `postgres_archive_invalid`. The PostgreSQL dump and its offline archive
validation each have a five-minute limit; large PostgreSQL deployments need a separately reviewed
backup approach. A SQLite snapshot gives up on a busy or locked source after about five minutes
with `sqlite_backup_timeout`. Once the SQLite copy starts, it runs to completion (see
[SQLite: preserve the native database](#sqlite-preserve-the-native-database)).

## SQLite: preserve the native database

The source is opened with SQLite URI `mode=ro`; the backup API reads committed WAL contents. The tool
never uses `immutable=1`, writes source data, or asks the source to checkpoint. SQLite can still
update shared-memory reader bookkeeping while reading a WAL database. A source symlink, missing
file, zero-byte file, or corrupt database fails closed.

The snapshot can be taken while the service is running, which is when a pre-deploy snapshot is
needed. The tool copies the whole database in one backup step under one read snapshot. The artifact
is the committed state at the moment the copy began: it leaves out later commits and never contains
part of a commit. A copy made in many small steps would restart from the first page whenever another
connection committed between two steps, so against a service that commits about once a second it
would never finish. The one step cannot be interrupted part way. Ctrl-C takes effect when the step
ends, and nothing is published.

Black Box keeps its database in WAL mode, where the copy does not block the service and captures
keep committing. SQLite cannot checkpoint past the copy's read snapshot, though, so the source
`-wal` file grows by the pages committed while the copy runs. When the copy ends, automatic
checkpoints catch up and SQLite reuses the WAL from its start. It does not shrink the file, which
keeps its larger size until the service closes its last database connection. At about one commit per
second, a copy lasting tens of seconds adds little. In one measurement on a local SSD, a 2.9 GB
database was copied and checked in under five seconds while another process committed 20 times a
second. Copy time grows with database size and disk speed. A rollback-journal (non-WAL) source
behaves differently: the copy holds a shared lock, so no writer can commit until it finishes.

Never use the source database's `-journal`, `-wal`, or `-shm` path as a snapshot
destination, even when the sidecar does not exist. SQLite owns those names: a later
source write can delete or overwrite an apparently completed artifact. The CLI
reserves case variants and canonically equivalent Unicode spellings too, even on
filesystems that distinguish them. This uses canonical normalization and casefold,
not compatibility normalization. It rejects
obvious reserved names while planning, without filesystem access. Execution
also checks parent directory identities before staging or opening SQLite, so a source
parent symlink cannot bypass the check. This does not follow source leaf symlinks or
validate a plan's source availability. Keep source and destination directory paths
stable during execution.

Only the destination is placed in rollback-journal mode so the artifact is a standalone database
file. Physical `quick_check` must pass; application-defined CHECK expressions are disabled for this
check so an unavailable custom function does not force reconstruction or extension loading.
This check does not validate application semantics or run virtual-table extension integrity hooks.

The snapshot preserves rowids, IDs, BLOB bytes, timestamps, JSON, null-versus-empty values, receipts,
project aliases, decision-replacement relations, legacy Board tables, unknown objects, FTS tables
and their shadow pages, and native vector tables and their shadow pages. No table allowlist or
logical rebuild is used. Native extensions are not loaded by the tool. Using an extension-backed
virtual table after restore still requires the matching extension in the application environment.

Do not copy just the main file from a running WAL database: recent committed rows may live only in
its WAL. A raw copy of a source is safe only after a controlled shutdown/checkpoint and verified
absence of required WAL state, or through a separately designed coherent filesystem snapshot. The
native backup API is the implemented path here. See the [SQLite backup API](https://www.sqlite.org/backup.html)
and [WAL documentation](https://www.sqlite.org/wal.html).

For a disposable restore rehearsal, retain the snapshot as a protected, read-only master. Copy its
bytes into a **new, empty destination directory**, creating the database file exclusively; refuse an
existing destination or any destination `-wal`, `-shm`, or `-journal` files. Do not open the protected
master as the application's writable database. Verify the copied file against the recorded hash
before startup. Never restore over a running application's database or combine a snapshot with old
sidecars. Keep startup's explicit legacy-retirement option off when checking retained legacy data.

After opening only the disposable copy, verify schema/row counts and typed values, then exercise
capture, exact-project recall, decision relations, search, and a restart. FTS rowid alignment and
vector queries deserve direct checks; an empty rebuilt vector table is not a successful restore.

## PostgreSQL: one exact schema

Install a `pg_dump` compatible with the source server and a `pg_restore` capable of reading its
archive on PATH. Version mismatches fail; the tool does not install clients or silently choose a
different server. The host must be a single DNS name or IP address, the port must be explicit, and
the database must be a literal name, not a URI or libpq connection string. Unix-socket directories
and multi-host failover strings are not accepted by this CLI.

`pg_dump --format=custom` captures both definitions and data for the specified schema, including
unknown and legacy objects selected by PostgreSQL. The schema argument is quoted as one literal
identifier, so wildcard characters cannot widen scope. `--strict-names` requires it to exist.
No application migrations, table filtering, or vector rebuilding occurs during the dump.

The archive excludes other schemas, cluster-global roles/tablespaces, database-wide settings, and
non-schema large objects. Dependencies outside the schema, extension installation/binaries, and
role/ownership prerequisites require separate recovery planning. This is a **schema backup**, not a
whole-cluster disaster-recovery artifact. PostgreSQL explains these selection limits in the
[`pg_dump` documentation](https://www.postgresql.org/docs/current/app-pgdump.html).

Provide a password only through `PGPASSWORD` or an explicitly selected `PGPASSFILE` supplied by your
credential workflow. Do not place passwords in CLI arguments or a connection URI. The tool sets
`--no-password`, closes child stdin, and disables implicit default passfile discovery when no
`PGPASSFILE` is given. Ambient libpq routing and behavior overrides such as `PGSERVICE`, `PGHOSTADDR`,
`PGDATABASE`, `PGUSER`, and `PGOPTIONS` are removed. Explicit host/port/database/user arguments own
the destination. Explicit TLS/GSS protection environment settings are retained; this tool does not
configure or weaken server transport security.

Before publishing, the tool checks the custom archive header and size, then uses `pg_restore` to
decode the entire archive into the null device. This performs **no database connection or SQL
execution** and catches unreadable or truncated data that a table-of-contents listing alone can
miss. It cannot prove the archive restores correctly with the destination's roles and extensions.
Tool stderr is discarded to avoid leaking connection details; a failed operation returns a stable
code, not a raw PostgreSQL error.

A real restore rehearsal must target a separately provisioned disposable database/schema with
compatible extensions and roles. Compare native typed records and application behavior after
restore and after restart. Never use a broad cleanup against a shared cluster to make a rehearsal
pass. This change intentionally provides no production restore command.

## Scheduled encrypted offsite backups

The [backup wrapper](../scripts/storage/nightly-drive-backup.sh) takes a Black Box snapshot and
can include a second SQLite database. It calls the [offsite backup
tool](../scripts/storage/blackbox_offsite_backup.py), which performs the following steps for each database.

1. Takes a snapshot with the backup CLI above, so rows that live only in the WAL are included.
2. Runs `PRAGMA integrity_check` on the snapshot and counts the rows of every ordinary table.
3. Compresses it with zstd when zstd is installed, then encrypts it with `openssl enc`
   (AES-256-CBC, PBKDF2-HMAC-SHA256, 600,000 iterations).
4. Writes a manifest with the SHA-256 of the archive and of the snapshot, the schema fingerprint
   and the row counts. The manifest carries an HMAC keyed from the same passphrase, so an edited
   manifest or a wrong passphrase is rejected before anything is decrypted.
5. Copies the archive and then the manifest into the local directory and the offsite directory,
   under a hidden partial name first, flushes each copy to disk, and re-reads each published
   archive to check its hash.
6. Restores the offsite copy into a new scratch directory and compares its hash, schema and row
   counts with the manifest, then deletes the scratch copy. A set that fails this check is removed
   from both directories again, so it never counts as a kept set or looks healthy.
7. Keeps the set it just wrote plus the newest complete sets, 3 offsite and 1 locally. A set with
   an archive but no manifest (or the reverse) is what a killed run left behind; it is removed and
   never counted. It prunes only its own `<label>-<stamp>.sqlite3[.zst].enc` and
   `<label>-<stamp>.manifest.json` names.

The stamp is UTC (`YYYYMMDD-HHMMSS`), so a DST change or a time-zone move never makes an older set
sort as the newest. One run holds a lock on the local directory; a second one fails with
`backup_in_progress`. At its start a run removes the hidden staging directories and partial copies
an earlier killed run left, and SIGTERM (launchd bootout, shutdown) still runs the cleanup. A
failure on one database does not skip the next: every database is attempted, and the result names
each failure. The local directory may not be the offsite directory or inside it, because the
plaintext snapshot is staged there.

The offsite directory can be a mounted drive or a folder managed by a sync client. The wrapper
checks that the mount root exists before creating any directories. A manifest contains unencrypted
table names and row counts. An optional failure hook receives a stable error message.

### One-time setup

Create a private passphrase file on the host and keep a second copy somewhere you can reach after
disk loss. Run `chmod 600 "$SBA_BACKUP_PASSPHRASE_FILE"` after setting that variable.
The script rejects files with group or other permission bits. Use a private backup directory
and check existing directory permissions separately. Newly created folders are owner-only on
POSIX filesystems. The passphrase is the first line without its newline. A carriage return, a NUL, or more
than 1023 bytes gives `passphrase_invalid`.

Set the following variables in the environment or a private shell configuration file. The wrapper
reads `$HOME/.config/blackbox/nightly-backup.env` if present. Set `SBA_BACKUP_CONFIG` to use a
different file. Restrict write access to your account because the shell sources this file.

| Variable                                             | Value                                                                                            |
| ---------------------------------------------------- | ------------------------------------------------------------------------------------------------ |
| `SBA_BACKUP_SOURCE`                                  | Black Box SQLite path. Defaults to `~/.local/share/sba-agentic/sba-agentic.db`.                  |
| `SBA_BACKUP_LOCAL_DIR`                               | Local staging and retention directory. Defaults to `~/.local/share/sba-agentic/backups/nightly`. |
| `SBA_BACKUP_REMOTE_DIR`                              | Required offsite directory.                                                                      |
| `SBA_BACKUP_DRIVE_ROOT`                              | Directory that must already exist. Defaults to the offsite directory.                            |
| `SBA_BACKUP_PASSPHRASE_FILE`                         | Required path to the private passphrase file.                                                    |
| `SBA_BACKUP_EXTRA_SOURCE` / `SBA_BACKUP_EXTRA_LABEL` | Optional second SQLite path and archive label. The label defaults to `additional-nightly`.       |
| `SBA_BACKUP_KEEP_REMOTE` / `SBA_BACKUP_KEEP_LOCAL`   | Retained verified sets per database. Defaults to 3 and 1.                                        |
| `SBA_BACKUP_FAILURE_HOOK`                            | Optional executable that accepts one error message as its argument.                              |
| `SBA_BACKUP_DRY_RUN`                                 | Set to `1` to print the plan without taking a snapshot.                                          |

Verify the configured paths before scheduling the command:

```bash
SBA_BACKUP_DRY_RUN=1 scripts/storage/nightly-drive-backup.sh
```

For the Linux systemd example set `SBA_BACKUP_SOURCE="$HOME/.local/share/black-box/black-box.db"`
in the private configuration. The wrapper otherwise looks under `~/.local/share/sba-agentic/`.
Verify the chosen file with a dry run before scheduling.

The scheduled job needs Python 3 and an `openssl enc` that accepts `-pbkdf2 -iter` on its own
`PATH`. For a separate OpenSSL installation, prepend its absolute bin directory in the plist.
To retain output, set `StandardOutPath` and `StandardErrorPath` to private files in an existing
directory and rotate them. Configure the failure hook for alerts.

On macOS, copy the [example launch agent](../scripts/storage/blackbox-backup.plist.example) to
`~/Library/LaunchAgents/local.blackbox.backup.plist`. Set its absolute executable path and desired
schedule, then load it with `launchctl bootstrap "gui/$(id -u)" ~/Library/LaunchAgents/local.blackbox.backup.plist`.

### Checking backup health from the service

`GET /api/diagnostics/storage` lists the newest local manifests and reports, per database label,
whether the newest set is sealed, complete, fresh, and backed by an archive of the recorded size
(`?verifyChecksums=true` also rehashes it). The service never reads the passphrase, so it cannot
check the MAC; `restore-test` below remains the cryptographic proof. See
[Storage diagnostics](storage-diagnostics.md).

### Rehearsing a restore

`restore-test` verifies any published set without touching a live database. It checks the
manifest HMAC and the archive hash, decrypts into a directory that must not exist yet, and
compares the result with the manifest. The manifest must keep its published
`<label>-<stamp>.manifest.json` name and name its own archive, so an older set cannot pass for a
newer one. Without `--execute` it prints the plan only.

```bash
python3 scripts/storage/blackbox_offsite_backup.py restore-test \
  --manifest "<offsite dir>/blackbox-nightly-<stamp>.manifest.json" \
  --passphrase-file "<your private passphrase file>" \
  --scratch-dir /tmp/blackbox-restore-test \
  --keep-restored --execute
```

`--keep-restored` leaves `<scratch dir>/<label>.sqlite3` for inspection; without it the scratch
directory is deleted after verification. To put a restored file into service, follow the
disposable restore rehearsal rules above. Never decrypt over the running service's database.

To try the whole path against throwaway copies, point every variable at a temporary directory:

```bash
python3 -B -m unittest discover -s scripts/storage -p 'test_blackbox_offsite_backup.py'
```

## Outside the artifact

- External transcript files and their availability/retention remain separate from recorded events.
- Hook outboxes and pending capture queues may contain input not yet committed to the canonical DB.
- Gateway receipts, publisher delivery ledgers, and other companion databases are separate stores.
- Credentials, passfiles, model configuration, extension binaries, and deployment configuration
  require their own protected recovery process.
- Embeddings and model summaries are supporting systems, not substitutes for canonical records.

A database snapshot alone does not prove a lossless cutover to event-backed transcripts. Preserve
original evidence until measured capture completeness and the owner's accepted loss budget support
that separate decision.

## Verification

The native restore tests use a synthetic configured secret in a full command payload, a
branch-qualified handoff and an embedding provider failure. They verify the redacted
download and its SHA-256, the populated branch and retry tables, restored capture/search,
and SQLite FTS. The provider runs on loopback and receives the redacted document.
Native snapshots preserve historical data verbatim. Captures written before masking was
enabled and backups already containing those values still require their own retention decisions.

The Python suite invokes the actual CLI against temporary SQLite databases and fake PostgreSQL
executables:

```bash
python3 -m unittest discover -s scripts/storage -p 'test_*.py' -v
```

It covers WAL commits, stable source DB/WAL bytes, rowids, FTS, legacy/unknown objects, an unavailable
virtual-module schema with retained shadow pages, private permissions, dry runs, missing/corrupt
sources, reserved SQLite sidecar destinations (including source-parent aliases), snapshots that
remain unchanged after later source commits, output symlinks/collisions including publication races, connection-override rejection,
credential-safe errors, and truncated archive rejection. It also snapshots a multi-megabyte WAL
source while another connection keeps committing, and checks that the result is one consistent
point in time: every table, including rows on pages copied long before the end, shows the same
commit. A locked source must stop at the wait limit without publishing, while a finished copy is
never discarded. The fake PostgreSQL tools check subprocess boundaries; native PostgreSQL restore
evidence is a separate integration check.

The companion `DatabaseRestoreContractTest` rehearses real SQLite/WAL and optional PostgreSQL
backup/restore journeys with exact typed comparisons across all 13 canonical tables, including stream counter/generation and position anchors, retained legacy
objects, unknown schema objects, FTS, HTTP/MCP behavior, and restart. Its PostgreSQL method requires
an explicitly configured disposable `SBA_POSTGRES_TEST_URL`, username/password test environment, and
compatible PostgreSQL tools on PATH. This contract preserves canonical embedding bytes; native
`vec0` is disabled there. Native vector query/hydration acceptance belongs to its separate fixture
lane and is not claimed by these portable tests.

See the [backup rehearsal plan](superpowers/plans/2026-10-02-database-backup-rehearsal.md) for the work
boundary and verification record.

## Audit historical hook payloads

Before changing historical event storage, run the aggregate audit on a closed, standalone
SQLite snapshot. The command opens it in immutable read-only mode, refuses journal or WAL
sidecars and prints counts and UTF-8 byte totals. It never emits event content or IDs.

```bash
python3 -B scripts/storage/audit_hook_payloads.py --snapshot /path/to/closed-snapshot.db
```

For each readable `metadata_json.rawHook` object the audit compares input/output fields
with their stored columns, separates `result`, `error`, `duration_ms` and `prompt_id`, and
reassembles the original object with its remaining fields. Comparison preserves numeric
spellings, JSON types, empty values and explicit nulls. Malformed or duplicate JSON keys,
non-object hooks and rows larger than 16 MiB are counted for verbatim preservation. A
conflicting top-level field needs separate storage for its raw value. Text that is neither
the exact output column nor its decoded string is counted for preservation. A missing
counter means zero. Counts of matching bytes describe logical columns, not recoverable
disk space.

On a 685,173-event snapshot the audit reassembled 673,934 hook objects. Of those, 673,932
still carried residual fields. In 377,530 Claude rows, timing was available in the hook and absent from top-level
metadata. The same was true of 324,398 prompt IDs. It found 419,021 post-tool texts equal to their
output (1,681,454,399 bytes), and 182,764 nonempty texts that required retention. This
snapshot had no post-tool result stored solely under Antigravity's raw result or error
fields. Disposable fixtures exercise that case, including a null result and false error.
The audit leaves the source intact. A future migration still needs to prove the same
properties against its written destination and retain any unverified original.

A separate rehearsal verified the decompressed source database against its backup manifest,
launched an offline recorder on a private copy, then closed it. Framed SHA-256 comparisons
covered all 14 original event columns on all 685,173 rows, the 3,509 typed intent rows,
every ordered stream position/ID pair, the generation and the last position. All matched.
The input and output columns still held 488,420,878 and 2,826,647,883 bytes respectively.
Both databases passed SQLite integrity and foreign-key checks. Eight fixed full-text terms
returned the same ordered top ten row IDs. These measurements cover additive startup
migrations on this snapshot; a later rewrite needs its own destination comparison.

## Compare replay and intent across closed SQLite copies

Use Python 3.11+ with a SQLite build that can read the snapshot's FTS5 schema. Supply two
different, closed standalone files. The verifier opens both with immutable, read-only SQLite
connections and checks for sidecars and file changes. It prints aggregate counts and pass/fail
checks. Exit codes are 0 for matching checks, 1 for a mismatch, and 2 for an incomplete comparison.

```bash
python3 -B scripts/storage/verify_ledger_copy.py \
  --source /path/to/closed-original.db --candidate /path/to/closed-candidate.db
```

The replay comparison starts at position zero and visits every stored anchor in commit order.
It checks the generation, high-water mark, deleted anchors and the event and session fields used
by durable SSE, including exact event-type casing and the original timestamp. Each visible event
must have an anchor. A second comparison checks all 14 original SQLite values and their storage
types on every Decision, Handoff, Observation, Idea, Evidence, Braid and Projection, including
mixed-case spellings. A candidate with reassigned physical rowids can pass.

Both copies undergo SQLite integrity and foreign-key checks. Every FTS document must bind to
an event, and every event must have an indexed document. For eight fixed terms the verifier
compares **all** matching logical event IDs and BM25 scores, with ties ordered by event ID.
Searches outside those terms need separate coverage. Schema changes must preserve the readable
v3 event fields and the FTS-to-event rowid mapping for this comparison. A SQLite value or result
row above the 64 MiB bound makes the comparison incomplete.

The closed-copy rehearsal above passed these checks on all 685,173 anchors and 3,509 intent rows.
That snapshot contained zero tombstones. A synthetic fixture covers deleted anchors and remapped
physical rowids. A future vertical split still needs a destination-side proof of exact original
hook reconstruction or verbatim quarantine, coverage for the other canonical stores, and a
rehearsal of the final delta and cutover interval.

### Rehearse hook reconstruction from stored parts

The bounded hook rehearsal requires Python 3.11+. It writes a **private temporary candidate**, closes it, and verifies the
persisted values against the closed original. Supply a scratch filesystem suitable for captured
content via `TMPDIR`. The candidate file is private to the caller and the rehearsal removes it on
normal completion. An existing closed candidate in the same scratch schema can be checked with
`--candidate /path/to/candidate.db` in place of `--rehearse`. Both inputs in that mode are read-only.

```bash
python3 -B scripts/storage/verify_hook_projection.py --source /path/to/closed-original.db \
  --rehearse --after-position 0 --limit 256
```

A scratch origin row binds the stream generation. Each hook record binds its position and event ID
to the surrounding metadata, the remaining raw hook fields, explicit lifts and references to exact
input/output aliases in a separate payload row. The reader rejects an ambiguous or overlapping
reference. It reassembles the **whole metadata object**, compares its canonical SHA-256 with the
original and checks the original input/output storage types and bytes. This preserves conflicts
between outer metadata and nested fields, null, false, empty values, array order and original JSON
number spellings. Object order, whitespace and equivalent string escapes are normalized.

Malformed or duplicate-key JSON, non-object hooks and inputs above the 16 MiB parsing bound require
a quarantine row carrying the exact original metadata bytes and storage type. The same event's input
and output bytes must still be available. Absent hooks retain their original metadata, and deleted
anchors retain their identity. The published command emits counts, generation agreement and pass/fail.
Each run accepts at most 2,048 source positions. The candidate allocation is capped at 256 MiB, and
an unreadable row or exhausted limit leaves the comparison incomplete.

Four windows of 256 positions starting at successive quarters of the same closed snapshot verified
1,001 reconstructed metadata objects and 23 originals without hooks. This sample contained zero
quarantines. Synthetic fixtures cover ambiguous data, missing or swapped components, conflicting
outer fields, Antigravity `result` and `error`, and Claude `duration_ms` and `prompt_id`. This
schema is a scratch proof. A production projection needs its own persisted adapter, full-corpus
comparison, final delta, and cutover rehearsal.

### Rehearse the final delta

Use Python 3.11+ with SQLite FTS5 support.

```bash
python3 -B scripts/storage/rehearse_copy_delta.py
```

This command accepts no database paths. It creates a synthetic WAL source and copies it while
a second connection commits between backup pages. The read transaction pins the initial checkpoint.
A source transaction rolls back its allocated position. Three later anchors commit, including one
late-timestamp event and one event deleted after capture. A simulated interruption tests atomic
rollback of the candidate's event, index, session and checkpoint state. Retry restores the three
anchors, and a second replay applies zero. The independent closed-copy verifier checks the result.

Additional writes change an existing broadcast and a historical prompt's inferred human text.
All nine ledger checks still pass, while direct comparisons of those mutable fields fail.
An edit to a session without new events and deletion of an older event then make replay diverge.
The stream generation and high-water still match and the position delta discovers zero anchors.
A fresh closed reference copy passes each check. The command exits successfully when it observes
this entire sequence, including the expected mismatches.

A separate packaged-recorder rehearsal cleared a broadcast through its ordinary HTTP endpoint
while a native SQLite backup was copying pages. The source and backup both finished at stream
position one. The source held one cleared broadcast and the backup held zero.

A final cutover therefore needs a consistent final read of each mutable relation, or a complete
transactional change log that covers updates and deletes as well as inserts. This includes changes
to older event payloads and to session state, even when no recent event references the session.
The fixture establishes this correctness requirement. It supplies no production cutover timing.
