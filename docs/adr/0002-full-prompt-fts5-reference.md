# Compare a full-prompt SQLite BM25 reference with the frozen recall arms

## Preregistered method

This commit fixes the evaluation method before the reference runs on the private labels.
The comparison measures an offline candidate retrieval policy. It cannot establish how often
an agent would ask a focused question or use the returned evidence.

Use the same 30 frozen prompts, first 600 whitespace-normalized Unicode code points, exact
project, five structured kinds, inclusive 90-day window, same-session exclusions and as-of
decision replacements as [the original replay](0001-offline-explicit-pull-replay.md). For each
prompt, build a fresh in-memory SQLite FTS5 index from only the eligible events' canonical
text. Each eligible event contributes one document, even if its text is empty. Other projects,
later events and superseded decisions must never affect document frequencies or lengths.

Use FTS5's default `unicode61` tokenizer on both the copied evidence and the complete normalized
prompt. Use all distinct query tokens in first-occurrence order as quoted alternatives joined
by `OR`. Apply no stopword list, stemming, synonym expansion, query rewriting, minimum score,
metadata boosts or term selection informed by the labels. An empty token list returns zero
hits. Rank matches by SQLite's unweighted `bm25` ascending, then canonical observed time
descending, then event ID descending. Keep the first five unique event IDs.

Use the original exact prompt/event judgments. Report useful, junk, neutral, unjudged, empty
prompts, filled slots out of 150, and returned hits as separate denominators. For each quality
target, report the possible fraction if all unjudged hits belonged to that category and if
none did. Keep the published thresholds of at least 40% useful and at most 30% junk. Report
how many of the five known eligible useful prompt/event pairs the reference retrieves.

Fetch its ordered IDs through the registered compact MCP tool. Verify event and session ID,
source, kind, timestamp, complete text or a marked exact prefix, and measure fetch JSON bytes
and o200k tokens. The reference produces no production discovery response, so its index wire
cost is unmeasured. Preserve prior arms, report only aggregates, and keep source text, prompt
text, identifiers, per-prompt labels and per-prompt results on the evaluating machine.

Synthetic verification must cover quoted operators and Unicode, repeated tokens, an empty query,
BM25 ranking and deterministic ties, and ineligible documents' exclusion before indexing.
Results cannot promote this reference into production or select embeddings without independent
evidence from explicit pulls.

## Results

The reference filled 148 of 150 possible slots across 30 prompts, with zero empty prompts.
Thirteen of the 148 hits had a frozen judgment (8.8% coverage). Two were useful, seven junk,
four neutral and 135 unjudged. It recovered two of the five known eligible useful pairs.
For comparison, the archived hybrid recovered four and the project recency control recovered
three. The shipped full-query recall and compact search routes returned zero in this replay.

| Category | Known / returned | Possible share with unjudged hits |       Target |
| -------- | ---------------: | --------------------------------: | -----------: |
| Useful   |            2/148 |                      1.35%–92.57% | At least 40% |
| Junk     |            7/148 |                      4.73%–95.95% |  At most 30% |

Both targets fall inside the corresponding interval. New independent judgments of the retrieved
evidence would be necessary to establish either result. All 148 exact fetches matched canonical
provenance and text, including four complete texts and 144 marked prefixes. Thirty fetch calls
used at most 5,776 UTF-8 bytes and 1,469 o200k tokens each. There is no discovery wire measurement
for this offline reference. The result supports no change to production ranking.

Run the numeric-only offline command in [the original replay](0001-offline-explicit-pull-replay.md).
Its `fullPromptFtsReference` object contains the independent ranking and fetch aggregates.
