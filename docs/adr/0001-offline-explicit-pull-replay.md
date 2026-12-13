# Evaluate explicit recall against evidence available at prompt time

## Decision

Evaluate the shipped two-step MCP interfaces offline using paired frozen judgments. Keep automatic
injection disabled. A prompt delivered to an agent, a focused query that agent chooses to make,
and a source that helps the agent complete a task are three different observations. This replay
measures retrieval and response cost. The historical experiment supplies no independent judgments
of intentional agent queries or resulting task success.

## Method

Pair the frozen prompt, project and timestamp exactly across both inputs. Normalize whitespace
and take the same first 600 Unicode code points the historical experiment sent. Use the exact
recorded project, five structured-intent kinds, and the inclusive 90 days ending at the prompt.
Exclude its own internal/client session. Use event-specific project metadata before the recorded
session directory. Apply recorded decision replacements only when both the replacement and its
relation were observable at the cutoff and the replacing session is eligible for consideration.
Alias changes, broadcasts and ingest-time history have no frozen historical snapshot. Ordering and
eligibility use the canonical observed timestamp. A later import with an earlier observed timestamp
cannot be distinguished.

Preserve the original hybrid ordering, discard ineligible candidates, then take the first five
remaining from its archived top eight. This is a retrospective reference with a bounded candidate
pool. The inputs contain no archived query vectors for an independent exact hybrid rerun.

Run the registered Spring AI tools against the eligible source view with the same query and an
explicit limit of five. The SQLite implementations on this revision use a full-query substring
for explicit `recallContext` and conjunctive terms ordered by recency for `searchContext`.
The recordings feed's FTS5 index and Elasticsearch's optional BM25 path do not establish a
BM25 implementation for either measured local MCP route. No terms are selected or rewritten
using judgments. A separate blank-query project recency control tests index and fetch costs on
populated results. Score only an exact prompt/event judgment. Keep every unjudged hit in its own
count and report the 150 possible slots separately from actual hits.

Send each ordered nonempty index result to `recallContext(ids)`. Check ID, session, source, kind,
timestamp and exact text against the canonical record. A flagged clipped result must be an exact
prefix with the clipping marker, or empty under its byte allowance. Measure the complete tool
result JSON in UTF-8 bytes and ordinary o200k_base tokens with a bundled local vocabulary.
JSON-RPC framing, system prompts and client-side wrapping are outside these counts.

## Reproduce

The synthetic SQLite fixture runs without any private input. The second command accepts the
paired local artifacts and an existing canonical SQLite source. Run it from this revision with
the project's Java and Maven dependencies available locally.

```sh
mvn -o -q -Dtest=RecallQualityReplayTest test
python3 scripts/evaluation/recall_quality.py \
  --gold "$GOLD" --ranked "$RANKED" --source "$SOURCE"
```

The gold JSON array contains `prompt`, `project`, `promptAt` and ordered `items` with `eventId`,
`label`, `postdatesPrompt` and `sameSessionAsPrompt`. The paired ranked array contains `prompt`,
`project`, `promptTimestampMs`, `promptSessionId`, `mode` and ordered `raw` with `eventId`,
`clientSessionId` and `observedAt`. Keep both inputs local. The runner opens the source in SQLite
read-only mode, copies the scoped source rows into memory in one read transaction, and detaches
the source before ranking or tokenization. Maven runs offline.
Embedding and search provider calls are disabled and checked. The command emits numeric
aggregates only.

## Observed results

The 30 prompts yielded 164 archived prompt/event pairs, including 14 useful, 125 junk and
25 neutral. Eighty-five pairs postdated their prompt and five came from the same session,
with four satisfying both conditions. Six additional pairs fell outside the eligible scope or
window. All frozen event IDs existed in the source. Seventy-two eligible pairs remained, including
five useful, 56 junk and 11 neutral. Four prompts had at least one known eligible useful result.

| Retrieval arm                        | Hits / 150 slots | Empty prompts | Useful | Junk | Neutral | Unjudged |
| ------------------------------------ | ---------------: | ------------: | -----: | ---: | ------: | -------: |
| Archived hybrid, first eligible five |               64 |             9 |      4 |   50 |      10 |        0 |
| Explicit recall, original full query |                0 |            30 |      0 |    0 |       0 |        0 |
| Compact search, original full query  |                0 |            30 |      0 |    0 |       0 |        0 |
| Project recency control              |              148 |             0 |      3 |    2 |       0 |      143 |

The archived reference had 6.25% useful and 78.13% junk among its 64 returned hits, missing both
the 40% useful and 30% maximum junk thresholds. Both shipped local query routes returned zero
sources across 150 possible slots. Their returned-hit percentages are undefined. The recency
control had judgments for only 5/148 returned hits. Its possible useful share ranges from
3/148 to 146/148 and its possible junk share from 2/148 to 145/148. The original judgments cannot
qualify explicit pull against either target.

| Tool result                    | Calls | Max UTF-8 bytes | Max tokens | Over token target |
| ------------------------------ | ----: | --------------: | ---------: | ----------------: |
| Explicit recall index          |    30 |             347 |         98 |              0/30 |
| Compact search index           |    30 |             858 |        227 |              0/30 |
| Recency control index          |    30 |           2,241 |        848 |             27/30 |
| Fetch of archived eligible IDs |    21 |           5,998 |      1,791 |              9/21 |
| Fetch of recency control IDs   |    30 |           5,998 |      1,944 |             26/30 |

The two empty query arms generated no follow-up fetch. For the populated recency control,
148/148 identifiers returned their canonical provenance and text or a flagged exact prefix.
Twenty-one were complete and 127 were clipped. For the historical IDs, 64/64 were verified,
including 25 complete and 39 clipped. These counts overlap across arms and prompts. The measured
tool JSON respected the 2,400/6,000 byte limits, while populated cases exceeded the 600/1,500
token targets. No model, external judge, production ranking, or embedding configuration changed.

## Follow-up after enforcing the compact token limits

The receipt-enabled baseline exceeded the discovery target on 27/30 populated indexes and
the fetch target on 28/30 populated fetches. After enforcing the limits, all 148 ranked
recency identifiers remained available. All 148 fetched records matched their source,
including 12 complete texts and 136 marked prefixes. Historical fetches preserved all 64
references, including 20 complete texts and 44 prefixes. Both original full-prompt queries
still returned zero hits. The quality judgments above therefore remain the same.

| Complete tool result         | Calls | Maximum UTF-8 bytes | Maximum o200k tokens | Over target |
| ---------------------------- | ----: | ------------------: | -------------------: | ----------: |
| Recency control index        |    30 |               1,672 |                  566 |           0 |
| Recency control fetch        |    30 |               5,744 |                1,469 |           0 |
| Historical eligible ID fetch |    21 |               5,851 |                1,466 |           0 |

These maxima include the actual receipt from this replay. Restarting rotates its signing key
and can vary its token count. The final wire budget check includes that variation.

JTokkit 1.1.0 already shipped in the application archive. Its MIT-licensed dependency JAR is
3,246,331 bytes, including 1,694,468 compressed bytes for the 3,613,922-byte o200k vocabulary.
The pre-change and post-change dependency JARs were byte-identical. The first dense synthetic
index in a packaged JVM took 204 ms. A separate paired benchmark after warmup measured a
28.1 MiB increase in retained heap over the byte-only baseline. Over 30 calls per route,
median index latency went from 0.74 to 2.00 ms and median fetch latency from 0.75 to 3.63 ms.
[Upstream license](https://github.com/knuddelsgmbh/jtokkit/blob/main/LICENSE)

With networking denied at the OS level and an empty home directory, a packaged JVM returned
all five synthetic references in 562 index tokens and 1,437 fetch tokens. Removing only the
bundled vocabulary from a disposable copy exercised the conservative UTF-8 bound. Its index
retained two references in 578 bytes, and an explicit fetch returned all five in 1,421 bytes.
Neither run created files in its home directory.
