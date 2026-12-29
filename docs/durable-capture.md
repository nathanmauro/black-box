# Durable hook capture (opt-in)

> **Status:** shipped and off by default. Requires Python 3 on macOS or Linux; HTTPS delivery to a
> remote server is macOS-only because the bearer is read from Keychain. See
> [platform support](installation.md#platform-support).

Set `SBA_CAPTURE_DURABLE=1` on the existing capture hook to queue sanitized events locally before
sending them to the [idempotent capture endpoint](idempotent-capture.md). Without that setting, the
hook keeps its existing direct `/api/events` behavior. Installing or updating these files does not
register hooks or turn durable capture on.

The durable path requires Bash at `/bin/bash`, jq, and Python 3.9 or later with its standard `sqlite3` and POSIX
`fcntl` modules. It preserves the hook's field precedence, semantic roles, and subagent lineage.
A foreground supervisor gives the complete invocation approximately three seconds, including stdin
reading, normalization, queue acceptance, and HTTP delivery. It waits for its own child group and
stops that group on timeout or interruption; there is no background sender or scheduler. The hook
returns zero on ordinary failures and handled signals so capture cannot fail the host agent's turn.

## Enable and inspect

Use this environment on a registered capture command, or try a synthetic event manually:

```bash
printf '%s' '{"hook_event_name":"UserPromptSubmit","session_id":"durable-example","prompt":"Remember this synthetic example"}' |
  SBA_CAPTURE_DURABLE=1 scripts/hooks/sba-agent-hook.sh manual

python3 scripts/hooks/capture_outbox.py status
python3 scripts/hooks/capture_outbox.py drain --max-events 100 --max-seconds 10
```

The default destination is `http://127.0.0.1:8766`, and the queue directory is
`~/.blackbox/outbox`. Override them with `SBA_AGENTIC_URL` and `SBA_CAPTURE_OUTBOX_DIR`, or pass
`--url` and `--directory` to the Python commands. An explicit directory must be an absolute local
path with no symlink components. Existing queue directories must be owned by the current user with
mode `0700`; database, journal, and lock files must be regular, singly linked, user-owned `0600`
files. Unsafe files, ownership, and permissions are refused rather than repaired. Do not put the
queue on a shared or synchronized filesystem.

By default only numeric loopback HTTP origins with an explicit port are accepted, such as
`http://127.0.0.1:8766` or `http://[::1]:8766`. HTTP `localhost`, credentials, a trailing slash,
other paths, query strings, fragments, and remote HTTP addresses are rejected. An explicit unsupported
or empty URL is never replaced with the default. Proxy environment variables and redirects are
ignored. A destination is a local routing choice, not authentication of the listening process.

### Explicit HTTPS delivery

For an existing authenticated server, set `SBA_AGENTIC_URL` and `SBA_CAPTURE_HTTPS_ORIGIN` to the
same HTTPS origin, for example `https://blackbox.example.com`. Both settings are required for
remote capture; changing the base URL alone does not authorize it. DNS names are ASCII, ports are
optional (443 is normalized away), and credentials, paths, trailing slashes, queries and fragments
are refused. An HTTPS URL must match the separately configured origin after normalization.

Use the [Bearer token alphabet](authentication.md#configuration). An invalid token can
produce `credential_unavailable` even when the server accepted the setting at startup.

On macOS, store the server's machine bearer as a generic password in Keychain Access, service
`blackbox-capture`, account equal to the normalized HTTPS origin. Do not put the secret in shell
arguments, URLs or a hook payload. The outbox reads that one account through `/usr/bin/security`
only when an eligible queued row is ready to send, after local acceptance, within the remaining
invocation deadline (at most one second for credential lookup). `status` never reads credentials. The HTTP loopback path needs no Keychain
and remains portable; HTTPS credential lookup currently requires macOS.

TLS uses normal certificate and hostname verification, with no insecure mode. Bearers are sent
only as an Authorization header, never stored with the queue or printed. No proxy, redirect,
downgrade or unauthenticated HTTPS fallback is used. Missing, locked, invalid or timed-out
credentials retain the accepted row and pause that origin. After fixing credentials, use
`drain --retry-paused` with both origin settings present. A changed destination cannot consume
another origin's queue or credential.

This prepares transport only: it does not provision a server, activate hooks, schedule retries,
migrate history or make the Mac-independent service available. See
[cloud transport readiness](cloud-transport-readiness.md) for the remaining release boundary.

Rows belong to the normalized origin at capture time. Changing the configured URL does not move
old rows; run `status` or `drain` with the original URL to inspect or retry that partition. The row
and byte quotas cover all origin partitions together.

`enqueue` also accepts a normalized event JSON object on stdin. It sanitizes and queues that event,
then attempts a bounded drain. All commands default to 20 attempted events and three seconds;
`--max-events` accepts 1–1000 and `--max-seconds` accepts a positive value up to 30. `status` prints
the selected origin, row count, logical bytes, oldest age in seconds, and category counts. It never
prints payload previews. `drain` prints the number acknowledged in that invocation. Exit zero is a
fail-soft convention, not proof of queue acceptance or delivery; inspect status and the recorder
when that distinction matters.

## Acceptance and retry behavior

Queue acceptance is a committed SQLite transaction using a rollback journal and full
synchronization. Each accepted row keeps one capture UUID, sanitized event byte sequence, and
observation timestamp. Retry does not re-sanitize, re-normalize, mint a new identity, or advance the
timestamp. The sanitizer version is stored separately from the event.

Normalized `enqueue` events accept canonical UTC `observedAt` timestamps with one through nine
fractional digits on Python 3.9 and later within the existing Python calendar range (years 1–9999),
preserving the original timestamp string in queued and retried bytes. Calendar/time validation
uses a separate compatibility copy; it does not round the stored value. Canonical UTC fractions
are checked for exactly 1–9 ASCII digits before calendar parsing, so trailing junk or embedded
line breaks cannot be silently accepted by newer Python versions. Empty fractions, more than nine
UTC fractional digits, impossible dates/times, unsupported years and missing timezones are rejected.
Previously supported legacy timezone formats remain accepted.
The Bash hook still generates whole-second UTC timestamps; this does not add precision to them.

SQLite busy/locked contention during queue setup, acceptance or bookkeeping is retried within
that same invocation deadline, with short waits and private-file checks before each retry. A busy
commit keeps the original transaction and capture ID. Other database errors and unsafe files
fail immediately; an exhausted deadline rolls back unaccepted work. Waiting never extends the
hook supervisor's three-second budget, and a lock that outlasts it can still prevent acceptance.
The guard checks the database file by name and never opens it: closing any descriptor on the
database releases every POSIX lock the process holds on it, SQLite's included, which would let a
second writer into an open transaction and corrupt the queue.

SQLite may remove a rollback journal during a concurrent commit after the guard has opened it.
If that descriptor is otherwise a private regular file but now has no links, the guard closes
it and rechecks the current journal entry within the same deadline. A missing entry is normal;
a replacement still must satisfy every file guard. This exception does not apply to the database
or sender-lock file, and does not extend the acceptance budget.

A nonblocking file lock permits one sender per queue directory. Enqueuers use short database
transactions and can commit while another process waits for HTTP. The sender posts only to
`/api/events/idempotent`. It deletes a row only after HTTP 200 with its matching capture UUID,
canonical event and session UUIDs, and a boolean `replayed` field. That acknowledgement confirms
canonical server persistence; optional indexing and model work are separate. If the server commits
and the response is lost, the same request can be retried and acknowledged with the original event.

| Result                                                                                           | Local action                                    |
| ------------------------------------------------------------------------------------------------ | ----------------------------------------------- |
| Valid matching acknowledgement                                                                   | Delete that row                                 |
| Timeout, connection failure, interruption, 408, 429, 5xx, redirect, or malformed acknowledgement | Retain; stop this drain and retry later         |
| 401, 403, 404, or 405                                                                            | Retain and pause delivery for this origin       |
| HTTPS credential missing, invalid, locked or timed out                                           | Retain and pause delivery for this origin       |
| 400, 409, 413, or 422                                                                            | Retain as rejected; later rows may be attempted |

Attempts follow insertion order within the selected origin. A retryable failure blocks later
attempts in that drain. Retained rejected rows form visible gaps and are skipped; their payload and
identity are never rewritten automatically. After resolving an authentication or unsupported-server
problem, explicitly resume the origin:

```bash
python3 scripts/hooks/capture_outbox.py drain --retry-paused --max-events 100 --max-seconds 10
```

There is no fallback to the legacy endpoint, automatic retargeting, queue eviction, or automatic
forget command. Rejected rows remain available for a separately reviewed recovery decision. A new
hook invocation retries eligible rows, and explicit `drain` supports recovery when no hooks arrive.
Neither mechanism guarantees delivery while the client remains idle.

## Transcript provenance

Both hook modes project an explicit locator into `metadata.transcript_path`. For ordinary sessions,
the hook chooses the first nonblank string from `transcript_path`, then `transcriptPath`. When
`SubagentStart` or `SubagentStop` actually derives a child session ID from its agent ID, it instead
chooses from `agent_transcript_path`, then `agentTranscriptPath`. A parent's general transcript
path is never projected as the child's locator. Without a derived child identity, ordinary-session
selection still applies.

The selected string is preserved exactly, including surrounding whitespace. A selected path
longer than 4,096 characters or containing NUL is omitted; the hook does not try a lower-priority
field after that rejection. Missing, blank and nonstring fields add no locator. In durable mode,
the sanitizer also omits a top-level `metadata.transcript_path` or `metadata.transcriptPath` if
redaction would change it. This optional omission keeps the useful capture and lineage rather than
rejecting the event or storing a rewritten filesystem path. Length is checked before redaction.
Nested tool and metadata fields retain their existing sanitization rules.

The hook does not read the referenced file or establish its ownership. Existing server-side
transcript loading still checks allowed roots, file type/size and session identity. For a Claude
child it checks the parent session, agent identity and subagent file location. Direct capture
retains its original `metadata.rawHook` for lifecycle events, including any parent path, and uses server-side
redaction. The reader rejects a mismatched parent candidate and can try the explicit child path;
an unavailable transcript does not discard recorded events. Durable mode continues excluding
`rawHook` entirely. This projection does not install client hooks, make a remote file local or
prove live transcript completeness.

For a post-tool event, both modes keep one structured output and preserve any separate status
text. Antigravity output includes the original `result` and `error` fields. Durable metadata
also retains supplied `duration_ms`, `prompt_id` and `tool_use_id` through the existing local
sanitizer. Direct mode keeps remaining hook fields in `metadata.hookExtras`. When reading
older successful or failed tool completions, the transcript can also recover these metadata
fields and the Antigravity result or error from a stored hook envelope. This happens at read
time and preserves the stored event.

## Privacy and limits

In direct mode (the default), the hook posts the normalized event to `SBA_AGENTIC_URL` before
server redaction. This can include prompt text, tool arguments and results, working directories,
session identifiers and additional hook fields. If you choose a remote recorder, that content
leaves this computer and may pass through a configured proxy. Use HTTPS and a recorder you trust.

Raw hook input stays in process memory and pipes through Bash/jq normalization. The durable path
does not use raw-payload here-strings, which some Bash versions spill to temporary files. It removes
`metadata.rawHook` and sanitizes recognized event content before opening queue storage. Sanitization
covers AWS, GitHub, GitLab access and runner tokens, npm, Stripe secret, restricted and webhook
keys, Google API keys and OAuth client secrets, Slack app and refresh tokens, Hugging Face tokens,
signed JWTs, Bearer tokens, Authorization and Proxy-Authorization headers (including Token,
ApiKey and Digest), complete and unterminated private-key blocks, secret assignments and explicit secret JSON keys
recursively, including secret-bearing member names. Recognized suspicious identity or path fields are rejected instead of silently
changing session identity or routing, except for the optional top-level transcript locator omitted
as described above. An object or list nested under an identity name, like the `source` of an image
block, is not an identity: it is kept and redacted like other content.

Credential assignments containing `[REDACTED]` markers are still scanned through any attached
suffix, including repeated markers; markers cannot exempt the rest of a value. This applies before new queue writes.
Previously queued captures retain their original bytes and capture IDs for idempotent delivery;
updating the hook does not resanitize or scrub existing rows.

This is lossy, best-effort sanitization. Strings are scanned up to 50,000 characters, the remaining
tail is dropped, and truncation is marked. An object key over 256 characters is redacted, then clipped
to a prefix, the same marker and a short digest that keeps two clipped keys apart. Deep or excessively
complex structures are rejected.
Unknown secrets may remain, benign text may be redacted, and redacted JSON key collisions can lose
fields. Custom server redaction rules are not available to this local sanitizer and cannot protect
the local queue before delivery. Neither are the server's displayed-configuration rules
(`=>` pairs, JSON-escaped quotes and line breaks, property-list values, credential flags and write
commands, decoded HTML-safe escapes and the `apikey_<hex>` key shape) or its `passphrase` and
environment-style `_KEY` names (see the [redaction policy](operations.md#configuration)): a queued
row can hold such a value until it is delivered, and the server applies them on receipt. The local
sanitizer leaves `=>` (also `=\u003e`) alone rather than treating its `=` as an assignment, so a
`launchctl print` or `plutil -p` pair reaches the server whole. Its own assignment rule can still
replace part of a value, such as the first word of a `PlistBuddy -c Print` value; the server
replaces the rest of that line when its rules cover the form. In JSON-escaped text, such as the
hook's `jq tojson` text of a tool result, that rule reads an unquoted value through an escaped line
break (`\n`) to the next whitespace, so it can replace the start of the next line with the value:
when that start is a quoted credential name (`SBA_X_SECRET=…\n{\"SBA_Y_PASSWORD\": \"…\"}`), the
server no longer sees the name and stores that line's value. Queue privacy relies
on normal local filesystem ownership; it is not encryption or protection against another process
already running as the same user. Host clients' own input files, operating-system swap, and
external logging are outside this hook's storage boundary.

Input and sanitized HTTP payloads are bounded to 1 MiB. Acceptance stops at 10,000 rows or 64 MiB
of logical queued data; SQLite page/index/journal overhead is additional. Quota checks and insertion
share one transaction, and no unacknowledged row is evicted to make room. A new capture can be lost
if its input is unfinished, normalization exceeds the time budget, validation rejects it, Python or
jq is unavailable, or local permissions, contention, disk space, corruption, or quota prevent queue
acceptance. Already accepted rows survive interrupted sends and ambiguous acknowledgements.
Failure diagnostics contain fixed categories, never request bodies or raw exception messages.
A damaged queue would lose every later capture, so the first enqueue or drain that meets SQLite
corruption rebuilds it in place and retries once. Holding the sender lock and an exclusive SQLite
lock, it confirms the damage with `PRAGMA quick_check`, keeps every row SQLite can still read, and
copies a rebuilt queue over the file in one journaled write; an interrupted repair leaves the
damaged file for the next attempt. The file is never renamed aside, because a hook that still has it
open would write its rollback journal under the queue's name. The hook reports
`corrupt_database_repaired`, writes a private `repair.json` marker, and `status` then includes
`lastRepair` with the time and the number of rows kept. A file that is no longer a database at all
needs Python 3.12 or later to reset; older Pythons, or a repair that finds the sender lock held,
report `corrupt_database` and leave the file for the next hook.

## Verification

```bash
scripts/test-agent-hook.sh
python3 scripts/hooks/test_capture_outbox.py
```

The combined command includes the existing legacy normalization/lineage smoke and disposable
durable tests. Durable tests use temporary directories, real local HTTP servers, concurrent
processes, process interruption, SQLite storage inspection, and synthetic sanitizer fixtures.
They cover outage recovery, lost acknowledgements, stable retry bytes, origin separation, malformed
acknowledgements, quotas, unsafe files, corruption, partial responses, held-open input, and the shared
hook deadline. Held-sender and fake-curl fixtures also verify transcript locator precedence, child
isolation, exact accepted strings and omission without capture loss. An existing HTTP controller
test covers mixed legacy parent and explicit child transcript candidates. HTTPS checks use local
TLS servers, a test-scoped trust context and mocked Keychain
responses: opt-in, credentials, certificate/hostname rejection, redirects and immutable retries.
They do not read the real Keychain, change system trust, activate installed client hooks or write
to a running Black Box database.
