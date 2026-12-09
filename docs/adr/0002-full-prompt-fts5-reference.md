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
