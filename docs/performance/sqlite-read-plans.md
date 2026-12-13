# SQLite read plans on a large ledger

Measured 2026-12-13 against an APFS clone of a 20.6 GB recorder snapshot (1,187,180 events),
the same build serving it on a spare port. Times are cold first request, then warm.

Two properties of the ledger drive these plans:

- `agent_events.observed_at` is stored after the large text and JSON columns, so reading it from
  the table walks each row's overflow pages. Sorting thousands of rows by time is therefore
  expensive, while the time-ordered expression indexes are cheap to walk.
- `agent_sessions` has about 18,000 rows, so scanning it to resolve a project is cheap.

## Free text

The feed and search used to drive from the FTS5 match set and sort every match by time. They now
walk the chronology index and probe the match set (a unary `+` on `e.rowid` keeps SQLite from
choosing the rowid plan). Facet counts keep the rowid plan because they visit every match.

| Request | Before | After |
| --- | --- | --- |
| Stream feed, `sqlite` (68,887 matches) | 12.7 s, 1.9 s | 0.20 s, 0.03 s |
| Stream feed, no match | 0.007 s | 2.0 s, 0.07 s |
| `GET /api/search?q=sqlite` | 1.05 s, 0.34 s | 0.02 s |

A term with no matches now walks the whole index once (about 70 MB). That is the cost accepted
for making common terms fast.

## Exact projects

Walking the chronology index finds a page at once for a busy project but visits every newer event
for a quiet one. `ProjectEventScan` estimates both costs from `agent_sessions` (event counts and
last activity) plus a count of newer index entries bounded by the project's size, and picks the
cheaper plan. Counts always resolve sessions first.

| Request | Before | After |
| --- | --- | --- |
| Stream feed, five-event project | 503 at the 20 s deadline, 9.5 s | 0.03 s |
| Stream feed, 120,000-event active project | 0.04 s | 0.49 s, 0.05 s |
| `searchContext`, five-event project | 1.5 s | 0.03 s |

## Whole-corpus facet counts

Query-free facet counts read only the source/kind, tool and session indexes; the meaningful view
subtracts the no-tool rows the meaningful predicate drops. `EventFacetSnapshots` then serves those
query-free counts for 15 s, and for up to 2 minutes more while one background refresh recomputes
them. Degraded answers (`busy`, `timeout`, `backfill`) are never cached.

| Request | Before | After |
| --- | --- | --- |
| `/api/events/facets` | 5 s timeout | 0.36 s, then 3 ms from the snapshot |
| `/api/events/facets?meaningful=true` | 5 s timeout | timeout until the no-tool rows are cached, then 0.8 s, then cached |
