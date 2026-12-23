# Recall quality benchmark

> **Audience and status:** maintainer regression harness. It runs fully offline: a throwaway
> SQLite file, no model server, no network. Scores come from a synthetic corpus
> and a deterministic stand-in embedder, so they track ranking regressions in Black Box's own
> pipeline. They do not measure any real embedding model or predict quality on real history.

The benchmark seeds a fixed corpus through the real capture use cases, then queries the real
recall, compact-search, and braid-discovery surfaces and scores each ranking against graded
relevance judgments. Only the embedder is substituted. SQLite, sqlite-vec, reciprocal-rank
fusion, the relevance floor, and project scoping all run unchanged.

For the separate Docker experiment that asks whether recall helps a coding agent finish tasks,
see [memory-benchmark.md](memory-benchmark.md).

## Run it

```bash
scripts/recall-benchmark.sh                      # 5 measured iterations per query
scripts/recall-benchmark.sh --iterations 20 --report-dir /tmp/bench
mvn test -Dtest=RecallQualityBenchmarkTest       # same gate, 3 iterations, part of `mvn test`
```

Each run writes `recall-benchmark.json` (every query's ranked fixture keys, metrics, and raw
latencies) and `recall-benchmark.md` (the summary table) to `target/recall-benchmark/` by
default. The command exits non-zero when a quality floor regresses.

## Corpus

`SyntheticRecallCorpus` (seed `20261119`) builds:

- 6 projects (`/bench/atlas-api` ... `/bench/fjord-infra`) and 8 engineering topics. Odd-indexed
  projects carry all 8 topics; even-indexed projects carry 4.
- One decision, handoff, and observation per project-topic pair (108 events), plus 18
  hard-negative distractor observations that share surface words with real topics.
- 18 braids, one per consecutive pair of topics a project carries.

Capture order is shuffled with the seed, and timestamps are pinned to one-second steps after
seeding, so recency (the lexical tie-breaker) is uncorrelated with relevance and never ties.
Judgments are keyed by fixture key (`project/topic/kind`), never by database id. Grades:
decision 3, handoff 2, observation 1, distractor 0.

`HashingTextEmbedder` maps stemmed tokens through a small concept lexicon, then feature-hashes
them into a 256-dimension unit vector (FNV-1a buckets, so no JVM hash seed is involved). A
paraphrase matches only where the lexicon links its words to the original. That is the honest
limit of the semantic numbers.

## Suites and metrics

| Suite                       | Query                                  | Surface                                 |
| --------------------------- | -------------------------------------- | --------------------------------------- |
| `recall.exact.hybrid`       | the topic's literal phrase, unscoped   | `recall(query=...)`, embedder on        |
| `recall.paraphrase.hybrid`  | a paraphrase with no shared phrase     | same                                    |
| `recall.paraphrase.lexical` | same paraphrases                       | embedder off: the lexical-only ablation |
| `recall.project.hybrid`     | paraphrase, one per project-topic pair | `recall(project=..., query=...)`        |
| `search.compact`            | 2-3 topic keywords                     | `CompactSearchOperations.search`        |
| `braids.find`               | the topic's literal phrase             | `BraidDiscoveryOperations.find`         |

Per query: P@1, P@5 (empty slots count as misses), R@10, reciprocal rank, and NDCG@10 with
exponential gain `2^grade - 1`. Per suite: means, MRR, zero-result rate, modes reported by
recall, nearest-rank latency percentiles (p50/p90/p99/max over every measured call, after one
warm-up per query), and two hard invariants:

- **Leaked items:** project-scoped results from another project. Must be zero.
- **Unstable queries:** rankings that change between iterations in one run. Must be zero.

## Baseline (2026-11-19, lexical row 2026-12-23)

| Suite                     |   P@1 |   P@5 |  R@10 |   MRR |     NDCG@10 |
| ------------------------- | ----: | ----: | ----: | ----: | ----------: |
| recall.exact.hybrid       | 1.000 | 1.000 | 0.708 | 1.000 | 0.883-0.894 |
| recall.paraphrase.hybrid  | 1.000 | 1.000 | 0.688 | 1.000 |       0.804 |
| recall.paraphrase.lexical | 0.500 | 0.475 | 0.208 | 0.500 |       0.282 |
| recall.project.hybrid     | 1.000 | 0.522 | 0.870 | 1.000 |       0.830 |
| search.compact            | 1.000 | 1.000 | 0.667 | 1.000 |       0.863 |
| braids.find               | 1.000 | 0.900 | 1.000 | 1.000 |       1.000 |

Latencies on a laptop are single-digit milliseconds per call. Treat them as relative, not as
service-level numbers. The test only checks that they are positive.

What the baseline shows:

- Without a model, half the paraphrases return nothing because they share too few words with their
  topic. Before word matching all of them did (0.000 in every column). The rest of paraphrase
  recall still comes from the semantic leg, and the hybrid rows did not move.
- The webhook-backoff paraphrase scores NDCG@10 near 0.1. Its decision and handoff fall below the
  0.61 cosine relevance floor, and only the observation is admitted. That is the floor working as
  designed on a weak lexicon link, not a pipeline bug.
- Exact-phrase NDCG moves by about 0.01 between runs. Reciprocal-rank fusion breaks score ties by
  event id, and event ids are random UUIDs, so tied items swap places between processes. Within
  one run, rankings are fully reproducible.

## Word matching

When no semantic result set is available, recall appends notes that share the query's words after
the exact-phrase hits (`WordRecall`). Its one tuned number, the 40% weight share, was chosen on 50
questions about real decisions, written by a model told to use everyday wording and not to copy a
three-word run. It was then run once on 60 fresh questions and 40 fresh off-topic ones, through the
packaged JAR with embeddings off, on a copy of a private store of about 5,000 structured notes.
Every search covered one year, not the seven-day default.
The questions quote private notes, so they are not in this repository.

| Measure                                                  | Phrase only | With words |
| -------------------------------------------------------- | ----------: | ---------: |
| Target decision ranked first (60 fresh questions)        |           0 |         17 |
| Target in the top 3                                      |           0 |         24 |
| Target in the top 10                                     |           0 |         25 |
| Answered, but without the target                         |           0 |         24 |
| Nothing returned                                         |          60 |         11 |
| Off-topic lookups that returned something (40 x 5 projects) |     0 / 200 |   21 / 200 |
| Median time in one project (357 queries)                 |       22 ms |     112 ms |
| 95th percentile                                          |       28 ms |     374 ms |

So a question with no model finds its decision under half the time, and an answer is not proof that
the decision is in it. [Recall scope and limits](agent-integration.md#recall-scope-and-limits) says
how to read one. With a model running nothing here applies: hybrid recall does not match by words.

Two rules carry most of the precision. A note needs two matching words, and
a word no note contains keeps the highest weight: ignoring such words instead raised off-topic
answers from 7 to 41 of 75 on the tuning set.

## With a model running

A separate run on 2026-12-23 used hybrid recall with Ollama, `nomic-embed-text` and the default 0.61
floor. It asked 120 questions, each inside its decision's project, and 60 off-topic questions in
each of five projects.

| Measure                                   |    Result |
| ----------------------------------------- | --------: |
| Target decision ranked first              |  71 / 120 |
| Target in the top 10                      | 105 / 120 |
| Answered, but without the target          |  13 / 120 |
| Nothing returned                          |   2 / 120 |
| Off-topic lookups that returned something |  93 / 300 |

So a result is not proof that the subject was ever recorded: the floor lets some off-topic matches
through, and they carry no mark.

Limits: this is one private store, searched over a one-year window rather than the default seven
days. Each question had one target, so another useful record counts as a miss. A model wrote the
questions, which quote private notes and are not in this repository. They are not the questions
used under [Word matching](#word-matching), so the two tables cannot be compared.

## Changing the gates

The floors in `RecallQualityBenchmarkTest` sit just under the baseline. Raise one when a ranking
change genuinely improves the suite. Lower one only alongside a recorded reason, such as a
deliberate trade-off. If you change the corpus, lexicon, or seed, the baseline above no longer
applies: rerun, update this table, and set new floors.
