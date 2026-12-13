# Dashboard Activity Range

The activity query avoids scanning historical events for the SQLite dashboard's recent-activity chart.
The other dashboard counts and the PostgreSQL query are unchanged.

## Change

The original query wraps `observed_at` in `date()` in its filters, preventing a bounded search of
`idx_agent_events_observed`. Add coarse raw timestamp bounds while retaining the exact date filters.
The coarse range includes one extra day at each end so timezone offsets and fractional seconds
near midnight retain SQLite's original date buckets. Recorded timestamps use ISO UTC text; no
schema change or additional index is needed.

On the bundled SQLite 3.45.3 driver, `EXPLAIN QUERY PLAN` changes from a covering index scan to:

```text
SEARCH agent_events USING COVERING INDEX idx_agent_events_observed (observed_at>? AND observed_at<?)
```

## Measurement

A disposable database contains 300,000 events spread over 3,000 days, with 1,400 events in the
14-day chart. The benchmark runs the actual production daily query and the previous SQL against
the same database. After two warmups, median times across 11 samples on Java 21 were:

| Daily-activity query                  |    Median |
| ------------------------------------- | --------: |
| Previous date-only filter             | 18.794 ms |
| Indexed coarse range plus date filter |  0.885 ms |

These are local warm-query measurements, not whole-dashboard request latency. Other total and
breakdown queries still inspect the wider history. Timing assertions are deliberately absent.

## Verification

### Can the original timestamp indexes be retired?

The raw `idx_agent_events_observed` index still supplies the dashboard's bounded timestamp
range. Its normalized-instant counterpart serves a different ordering expression. Removing
both the raw event-time index and three other legacy indexes on a scratch copy changed
the daily query from a range search to a full covering scan of the tool-name index.

The copy contained 685,173 events. The chart's reference date was the last recorded day so
its 14 buckets contained real activity. Using the packaged SQLite 3.45.3 driver, one warmup
and five measured reads per configuration gave the following medians.

| Raw indexes                 | Daily query | Query plan                   |
| --------------------------- | ----------: | ---------------------------- |
| Present                     |     25.7 ms | Bounded raw timestamp search |
| Temporarily removed on copy |     77.9 ms | Full covering index scan     |
| Restored on copy            |     47.5 ms | Bounded raw timestamp search |

Every ordered result matched across all three runs. Six other query shapes covered recent
sessions, the human feed and count, one session's event page and count, and facet counts
grouped by session. All six used normalized chronology indexes in this fixture. Across the
four original indexes, SQLite attributed 85,798,912 bytes to event time, 78,241,792 to
session/event time, 1,822,720 to human event time, and 724,992 to session last-seen time.
These figures describe allocated index pages. Proving equivalent production plans for all
callers of the other three indexes remains a separate retirement step.

### Regression coverage

- The query-plan assertion fails on the previous implementation and passes with the bounds.
- Results match the previous SQL across both chart edges, including nanosecond text, midnight,
  SQLite's `24:00:00` form, space-separated dates and offsets through `+14:00` and `-14:00`.
- Dashboard/API regression tests pass with Java 21.
- A packaged application on a random loopback port with disposable SQLite storage accepts an old,
  recent and future event. `/api/stats` reports all three in totals and only the recent event in
  the chart. The process and temporary database are removed afterward.
- Independent review found no actionable issues. Production storage and services were untouched.

Run the focused tests and optional measurement with:

```bash
mvn -Dtest=DashboardActivityRangeTest,AgenticControllerTest test
mvn -Dtest=DashboardActivityRangeTest -Dsba.performance.benchmark=true test
```

Use Java 21 as required by the project.
