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

| Request                                | Before         | After          |
| -------------------------------------- | -------------- | -------------- |
| Stream feed, `sqlite` (68,887 matches) | 12.7 s, 1.9 s  | 0.20 s, 0.03 s |
| Stream feed, no match                  | 0.007 s        | 2.0 s, 0.07 s  |
| `GET /api/search?q=sqlite`             | 1.05 s, 0.34 s | 0.02 s         |

Walking the index costs a rare term the most: one with no matches walked all of it, 2.0-2.8 s
cold. So a page first counts the term's matches, stopping past 300; at or below that it reads the
matched rows directly (a no-match term: 0.6 ms on the cold copy), and above it walks the index.
Unfiltered search also matches each term against source and event-type names; those names now
come from an index seek (about 40 values, under 6 ms) and are probed through their indexes, where
a per-row `LIKE` used to read every event for a rare term and exceed the 2 s read budget.

## Exact projects

These measurements predate event project keys. The current SQLite index orders each
project's events by observation time and ID, so a single exact path needs one seek.

### Earlier session lookup

Walking the chronology index finds a page at once for a busy project but visits every newer event
for a quiet one. `ProjectEventScan` estimates both costs from `agent_sessions` (event counts and
last activity) plus a count of newer index entries bounded by the project's size, and picks the
cheaper plan. Counts always resolve sessions first.

| Request                                   | Before                          | After          |
| ----------------------------------------- | ------------------------------- | -------------- |
| Stream feed, five-event project           | 503 at the 20 s deadline, 9.5 s | 0.03 s         |
| Stream feed, 120,000-event active project | 0.04 s                          | 0.49 s, 0.05 s |
| `searchContext`, five-event project       | 1.5 s                           | 0.03 s         |

## Whole-corpus facet counts

Query-free facet counts read only the source/kind, tool and session indexes; the meaningful view
subtracts the no-tool rows the meaningful predicate drops. `EventFacetSnapshots` then serves those
query-free counts for 15 s, and for up to 2 minutes more while one background refresh recomputes
them. Degraded answers (`busy`, `timeout`, `backfill`) are never cached.

| Request                              | Before      | After                                                              |
| ------------------------------------ | ----------- | ------------------------------------------------------------------ |
| `/api/events/facets`                 | 5 s timeout | 0.36 s, then 3 ms from the snapshot                                |
| `/api/events/facets?meaningful=true` | 5 s timeout | timeout until the no-tool rows are cached, then 0.8 s, then cached |

## Project timeline pages

`GET /api/projects/{key}/timeline/page` used to sort every candidate row of the project together
with its payload columns, then count the project's storyline rows in one read. On a cold ledger
both exceeded the 2 s read budget for a 64,000-event project and the page returned 503.

- The page orders the project's events by keys from `idx_agent_events_session_chronology_v1`
  alone, tests the storyline predicate on a batch of the newest keys, widens the batch until one
  page plus one row survives, merges saved melds, and only then reads the payloads it returns.
- The count is a sum of per-session counts (`TimelineCountSnapshots`): small sessions in batches
  of up to 5,000 events per read, a longer session in slices of 5,000 events keyed from
  `idx_agent_events_session_observed`. A session's count is cached once it has been quiet for
  5 minutes and reused while its last-seen time and its event count in the session index are
  unchanged. Later counts therefore read the session index (index-only, up to 50,000 entries
  per read) and reread only active or changed sessions.
- The first page starts the count before reading its rows and waits for it until 1 s after the
  request began. A count still running finishes in the background, and the page carries the last
  exact count (at most 30 minutes old) or null.

| Request                                             | Before                       | After                                                        |
| --------------------------------------------------- | ---------------------------- | ------------------------------------------------------------ |
| First page, 76,000-block project (aliases included) | 503, 503, 2.08 s, then 0.5 s | 1.05 s, 1.01 s (count null), then 0.06-0.09 s with the count |
| First page, 113,000-block project                   | not measured                 | 1.01 s, 1.01 s (count null), 0.81 s (count), then 0.07 s     |
| Second page (`before`)                              | not measured                 | 0.04-0.08 s                                                  |

The legacy offset endpoint still counts the whole project in one read. On the same clone, after
the first pages had run, `/timeline?limit=1` for the 113,000-block project returned 503 twice
before the rows it needed were cached.

A partial index over storyline rows (`WHERE <storyline predicate>`) would make both the page and
the count index-only. It is left as a rebuild-time option: building it reads every event payload
once, which belongs in a planned rebuild or migration window rather than at startup.
