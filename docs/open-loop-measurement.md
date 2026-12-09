# Measure open-loop outcomes

Run the standard-library Python inventory against a closed SQLite backup. Supply the timestamp
when the backup was sealed. The optional `--as-of` cutoff must fall at or before that timestamp.

```bash
python3 scripts/evaluation/open_loop_inventory.py /backups/recorder.sqlite \
  --snapshot-at 2026-06-01T00:00:00Z
```

For a running SQLite recorder, pass its database path and `--live`. This opens one read-only
transaction that sees committed WAL contents. The inventory reads the broadcast schema and at
most 10,001 broadcast rows, waits up to 300 ms for a lock and interrupts long queries after two
seconds. A count above 10,000 fails the run. A closed snapshot with transaction sidecars also
fails. Output contains aggregate counts, dates and schema status. The query never selects
project names, keys, messages, clear reasons, event payloads or handoff prose.

**Stale share** uses stale tentacles as the numerator and all uncleared broadcast rows at cutoff
as the denominator, including expired hazards. The separate open-tentacle count supports a
tentacle-only comparison. A tentacle is stale at or after expiry or its scheduled follow-up. If
both are absent, a 72-hour age marks it stale unless the writer explicitly selected a sticky
lease. Older schemas preserve finite explicit leases. An earlier cutoff can precede the latest
upsert and the old kind or deadlines can then be unrecoverable. Those rows stay in the denominator
and widen the reported bounds.

**Closure shares** use every row cleared in the preceding 30 days, with an exclusive lower bound
and inclusive cutoff. A new set after a clear creates another row. The output includes the number
of tentacles at closure. Both supported schemas lack a typed closure receipt and a separately
retained opening session. Upserts replace the setter, and older writers could replace it within
the same timestamp. A text reason, matching timestamp, expiry or missing receipt cannot establish
a predicate match or opening-session identity. Unknown outcomes stay in the denominator. An empty
denominator yields a null percentage range.

The latest-setter comparison uses the stored source/session pair and the API's declared clear actor.
The API accepts either a lower-case source alone (up to 40 UTF-16 units) or `source:session`.
Both components can contain colons. For API-written rows the inventory counts different identities
when a session is necessary and the reported combination differs. It counts a matching identity
only when the combination matches and has a single colon. All other cases stay unknown.
These counts describe declared writer identities. The opening session remains unobservable.

The day-30 targets are **under 15% stale**, **at least 40% predicate-closed** and **at least 30%
closed by a different opening session**. Compare each threshold to the entire reported range.
Use `--tracking-since` only with independent evidence of continuous observation from that instant
through the cutoff. A 30-day date filter alone does not establish a 30-day deployment. A missing
broadcast table or unsupported schema returns null measures. Evaluate the intervention against a
post-deployment day-30 snapshot.

```bash
python3 -m unittest discover -s scripts/evaluation -p 'test_open_loop_inventory.py'
```
