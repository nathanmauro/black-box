# Durable stream recovery

> **Audience:** contributors and client authors who consume `/api/stream`. This describes the shipped
> replay contract; ordinary users do not need it.

`GET /api/stream` delivers `event.appended` in database append order. The event JSON envelope and
original `observedAt` are unchanged. A delayed hook, migrated Idea, or two captures with the same
timestamp can therefore replay after a disconnect. Business time is not a continuation cursor.

Every canonical append stores a position in the same transaction as its event/session and any
receipt or Decision-replacement relation. Updating a singleton counter holds a PostgreSQL row lock
until commit; SQLite already serializes writers. Receipt retries return the existing identity and
do not allocate or publish another append. Live callbacks wake database drains instead of selecting
the next frame themselves, so callback order cannot move a subscriber past an earlier commit.
The 15-second heartbeat also checks for captures whose optional publication was interrupted.

## Client contract

Treat SSE IDs as opaque. Return the last ID in `Last-Event-ID`; native browser `EventSource` does
this automatically. The versioned cursor binds a database generation, append position and event
identity. A `stream.checkpoint` frame establishes a cursor even when a connection has seen no
captures, and advances through positions whose payloads were deleted or filtered out.

Each connected client has one delivery worker. Capture publishes a wakeup and returns while
the worker reads committed positions and writes frames. Repeated wakeups coalesce. A pending
`session.updated` hint is replaced by a later hint for the same session, as is a pending
`broadcast.changed` hint for the same project and key. The worker rechecks authorization before
each send. Clients that need current session or broadcast state can read a canonical snapshot
after reconnecting.

The browser's broadcast lists, project rail and badge refetch on `broadcast.changed`.
Reconnect and `replay.reset` alone do not refresh those views. After an interruption, reload
the page to see changes missed while disconnected.

The delivery worker waits up to two seconds for the servlet socket to become writable. If the
socket stays full, the server ends that subscription. A client can also have up to 64 distinct
pending signals. Overflow ends only that subscription. The client resumes from its last
delivered cursor. The default limit of 32 simultaneous stream workers
can be set from 1 to 256 with `SBA_STREAM_MAX_SUBSCRIBERS`. A new connection at capacity
receives HTTP 503. A slot becomes available when its worker finishes. An idle peer that
disappears may occupy a slot until a subsequent frame or heartbeat detects the disconnect.
Clients that open their own streams should back off before retrying a capacity response.

A stopping server interrupts delivery and completes the streams before waiting for in-flight
requests. A stream opened while it stops delivers its opening comment and checkpoint, then
ends. The restarted server resumes after the last ID the client received, including captures
committed while it was away.

Each drain examines at most 2,000 positions plus one look-ahead. If another page exists,
`replay.more` includes the last examined cursor and closes the connection. Reconnect to continue.
No omitted look-ahead row advances the cursor. Consumers should tolerate repeated event IDs around
network failure and reconcile against canonical HTTP responses when they need a current snapshot.

Legacy `<observedAt>|<id>` cursors, invalid cursors, another database's generation and restored-away
anchors produce `replay.reset` with a fresh checkpoint, then close. Refresh the canonical snapshot;
do not interpret this as a complete historical replay. The browser refreshes Activity Stream, the companion and
open session reader on reset/reconnect, and replayed events wake transcript refreshes. Activity
Stream replaces its loaded pages, pending rows and counts with a fresh snapshot under the current
query, project and human-turn filters; older HTTP responses and scheduled head refreshes cannot
restore discarded rows. This also applies to historical queries and empty feeds. Normal reconnect
uses the same full reload so backdated captures are not excluded by the old head timestamp.
While connected, an empty feed or a backdated/tied notification requests that same canonical reload;
a mixed burst keeps that requirement until the coalesced refresh. Ordinary newer notifications keep
the existing pending-row behavior and continue after the 50-notification buffer fills. An explicit
past `until:` filter continues to pause ordinary live updates; reset/reconnect still reconciles it. The existing
`session.updated` frame remains transient and has no durable event cursor.

`since=<ISO-8601>` is an optional inclusive observed-time filter, applied to both replay and live
drains, including reconnects to the same URL. Matching frames still arrive in append order. A
malformed timestamp returns HTTP 400. An initial time-filtered subscription seeks past the leading
historical prefix that cannot match, without changing append order or skipping concurrent late
captures. The coarse seek retains the full boundary second; the payload filter compares exact
nanoseconds. Old/deleted positions interleaved after that initial candidate still consume bounded
pages. The default browser stream has no time filter.

On SQLite, a recent initial time filter looks up candidate event IDs in the raw timestamp index,
then finds their earliest durable position. The first anchor also gives a fast answer when the
filter includes the entire history. Extended years, ties and later arrivals keep their existing
cursor semantics. A PostgreSQL server uses its existing seek.

Two isolated recorders opened copies of the same 685,173-event database. The first checkpoint
for a cutoff beyond its last event took 36.3 s and 4.4 s on the previous build, then 18 ms and
15 ms with the indexed seek. A cutoff on its last recorded day took 5.07 s and 4.93 s before,
then 46 ms and 17 ms. Both builds delivered identical starting checkpoints for each cutoff.

## Migration, deletion and restore

Startup adds `event_stream_state` and `event_stream_positions`, then atomically assigns missing
historical events stable positions before accepting requests. Original commit order cannot be
reconstructed for preexisting rows. Migration never rewrites event payloads/timestamps, renumbers
existing anchors, or lowers the counter. Backfill is SQL-side; first-start cost grows with existing
history, while subsequent starts check for missing anchors. SQLite and PostgreSQL use the same
transactional migration. A failed backfill rolls back its counter and position writes.

On an established SQLite database the startup check compares the two ordered event-ID
indexes, then fetches timestamps only for missing IDs. Deleted-event anchors survive. On
matched scratch copies with 622,205 anchors, six warmed checks took 50–60 ms, down from
722–843 ms. With three missing IDs and three tombstones, both versions assigned the same
positions. Repair took 93–97 ms on the new path versus 848–956 ms previously. In four
alternating recorder launches on fresh copies, time to the first successful status request
was 4.95–5.61 seconds with this check and 8.61–9.17 seconds on the baseline. All four
recorders accepted a new event at the expected next position. First-time migration and
PostgreSQL retain the original historical scan.

Position rows deliberately retain event IDs without an event foreign key. There is no production
event deletion or position-retention API in this slice. If an operator removes a payload, its compact
anchor remains and stream progress skips the absent body. Do not truncate/rebuild position tables
or reset the counter as cleanup: that changes cursor identity. Partial database imports are outside
the restore contract; normal captures and supported Idea migration allocate fresh positions.

Native full-database/schema backups preserve both tables with canonical events. Restart preserves
valid cursors. Restoring an older snapshot can make a cursor out of range or change its position's
event identity; the server then requires a snapshot reset. This contract is for one API instance;
it does not establish safe multiple writers outside the application's capture transaction.

## Verification

`StreamReplayOrderingTest` covers late/tied timestamps, stable migration and failure rollback,
retained anchors, invalid/restored cursors, reversed callbacks, heartbeat recovery and bounded pages.
`EventStreamTest` exercises real HTTP disconnect/checkpoint/reconnect. `StreamShutdownTest` stops
the server with attached stream clients, restarts it on the same database, and resumes after the
last delivered ID. `StreamPositionPostgresTest` uses an explicitly configured disposable PostgreSQL
schema and latch-controlled concurrent commits and rollback; CI requires it to run.
`DatabaseRestoreContractTest` compares both new tables during native SQLite/PostgreSQL recovery.
Frontend unit and browser tests exercise transcript catch-up.
