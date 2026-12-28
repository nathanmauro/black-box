# Read Black Box through its Java tests

The tests describe a loop: record what an agent learned, retrieve that evidence,
resume work, and preserve the result. Start with the capability stories below,
then follow the smaller suites when you need the rules behind a behavior.

Paths in this guide are relative to
[`src/test/java/dev/nathan/sbaagentic`](../src/test/java/dev/nathan/sbaagentic).
The named JUnit chapters are navigation, not execution dependencies: each test
sets up its own scenario and must pass on its own.

## The capability stories

| Read in this order | What it demonstrates |
| --- | --- |
| [`context/ContextLoopTest.java`](../src/test/java/dev/nathan/sbaagentic/context/ContextLoopTest.java) | Capture a decision with its rationale, find it by repository or topic, leave a handoff and resume by its ID, recall possible futures alongside the project graph, and recall evidence and ideas when their kinds are requested. |
| [`recording/IdempotentCaptureHttpTest.java`](../src/test/java/dev/nathan/sbaagentic/recording/IdempotentCaptureHttpTest.java) | Retry a capture without duplicating it; reject conflicting reuse and preserve atomicity across concurrency, failure, and restart. |
| [`recording/ConfigSecretRedactionHttpTest.java`](../src/test/java/dev/nathan/sbaagentic/recording/ConfigSecretRedactionHttpTest.java) | Capture an agent displaying or writing a service's launchd configuration, including Claude Code payloads sent through the real capture hook in its default and durable modes (`launchctl print` with quotes, lowercase names and multi-line values, `grep -n` gutters, `plutil -p`, binary property-list bytes, `plutil -replace`, `launchctl setenv`, PlistBuddy, a pasted prompt, a Stop message, names with more than forty characters before their credential word, Grep context, an Edit patch), and keep that evidence, while the stored event, its full-text index, event reads and the session title never hold the credential. `ConfigSecretRedactionTest` owns the display forms at every JSON encoding level, raw and inside a tool-result object, names of 60 to 120 characters in every form, the benign code, prose, help output and manual pages that must survive, credential flags that still take real arguments (aligned scripts, flag tables, argument slices, words that only start like prose), stored values and stored tool JSON the summary path must send unchanged, the credentials it still removes from stored JSON (a flag's next list element, a private key split across patch lines, also when the scan budget cuts the key), the scan budget of a stored tool JSON for summaries and meld previews and the bounded work behind it, also for stored JSON made of empty strings, names, arrays or objects, and the per-rule near-miss scan bounds, including PlistBuddy writes on JSON-escaped lines and dense near misses that one escaped markup character sends through the decoded second scan. |
| [`summary/SummaryRedactionHttpTest.java`](../src/test/java/dev/nathan/sbaagentic/summary/SummaryRedactionHttpTest.java) | Summarize a session whose stored text predates a redaction rule, and preview a direct meld from it: the external summary command never receives the credential, and the summary and title it answers with are stored redacted. An ordinary session reaches the command as stored, including tool inputs whose values ingestion replaced, Grep patterns and Edit strings that end with a name and separator, and a Write longer than the scan budget, all still valid JSON, while a tool input with many long strings is cut after the scan budget; a meld preview sends every selected session's evidence, and for an ordinary session exactly the bundle it returns locally, also when a stored output is far longer than the bundle shows. |
| [`context/ProjectContinuityTest.java`](../src/test/java/dev/nathan/sbaagentic/context/ProjectContinuityTest.java) | Recall a project and its aliases before ranking, and replace a decision without rewriting its history. Only one concurrent replacement wins; invalid or unscoped targets fail without partial writes. |
| [`web/AgenticControllerTest.java`](../src/test/java/dev/nathan/sbaagentic/web/AgenticControllerTest.java) | Browse sessions and transcripts, including subagent transcripts, filter read surfaces to human turns, inspect projects and timelines, preview and save combined session summaries, export summaries, and inspect Ask dependencies. |
| [`context/HandoffLoopLedgerHttpTest.java`](../src/test/java/dev/nathan/sbaagentic/context/HandoffLoopLedgerHttpTest.java) | Hand work over with the shipped settings: an open loop the next handoff leaves out is set aside under a stable id, the same id appears in the reply, recall and the listing, and a later handoff rewords, closes or supersedes the loop by that id. `HandoffCarryForwardHttpTest` tells the same story with copying switched on. |
| [`project/ProjectAliasIntegrationTest.java`](../src/test/java/dev/nathan/sbaagentic/project/ProjectAliasIntegrationTest.java) | Treat verified worktrees and manual aliases as one logical project without losing historical URLs or introducing alias cycles. |
| [`project/ProjectlessBraidHttpTest.java`](../src/test/java/dev/nathan/sbaagentic/project/ProjectlessBraidHttpTest.java) | Save a braid of sessions from different projects without choosing a project, keep its provenance across session moves and restarts, and roll back a failed save. |
| [`search/CompactSearchHttpTest.java`](../src/test/java/dev/nathan/sbaagentic/search/CompactSearchHttpTest.java) | Recover evidence within a byte budget, preserve provenance, apply exclusions before limiting candidates, and report incomplete searches. |
| [`memory/internal/application/ContextServiceHybridRecallTest.java`](../src/test/java/dev/nathan/sbaagentic/memory/internal/application/ContextServiceHybridRecallTest.java) | Combine lexical and semantic recall while respecting relevance, kind, age, and repository boundaries. |
| [`memory/internal/application/ContextServiceWordRecallTest.java`](../src/test/java/dev/nathan/sbaagentic/memory/internal/application/ContextServiceWordRecallTest.java) | With no model running, find a decision by the words of a question, keep the exact phrase first, and return nothing for a subject never recorded. |
| [`memory/internal/adapter/in/web/EvidenceHttpMcpTest.java`](../src/test/java/dev/nathan/sbaagentic/memory/internal/adapter/in/web/EvidenceHttpMcpTest.java) | Attach evidence to every revision of an idea over HTTP and MCP with canonical provenance, and reject invalid evidence without writing an event or session. |
| [`ask/internal/application/AskServiceTest.java`](../src/test/java/dev/nathan/sbaagentic/ask/internal/application/AskServiceTest.java) | Answer from retrieved evidence with stable citations, and explain missing evidence or unavailable synthesis. |
| [`web/SessionLinkApiContractTest.java`](../src/test/java/dev/nathan/sbaagentic/web/SessionLinkApiContractTest.java) | Connect agent sessions before their transcripts arrive, read links in both directions, count children, and project a bounded lineage graph. Obsolete task associations are ignored. |
| [`web/Release060UpgradeTest.java`](../src/test/java/dev/nathan/sbaagentic/web/Release060UpgradeTest.java) | Start the current application on a SQL export from the tagged v0.6.0 offline JAR. Compare every fixture row, read each event and session, replay a receipt and account for both old loops on the first new handoff. |
| [`web/RetiredWorkflowUpgradeApiTest.java`](../src/test/java/dev/nathan/sbaagentic/web/RetiredWorkflowUpgradeApiTest.java) | Upgrade a database created before the board retirement: remove the task tables while keeping completion handoffs recallable and session links readable. |
| [`platform/internal/adapter/in/web/security/AuthenticationHttpTest.java`](../src/test/java/dev/nathan/sbaagentic/platform/internal/adapter/in/web/security/AuthenticationHttpTest.java) | Log in, capture, subscribe, and log out with browser sessions and CSRF protection while agent requests remain stateless. |
| [`platform/internal/adapter/in/sse/EventStreamTest.java`](../src/test/java/dev/nathan/sbaagentic/platform/internal/adapter/in/sse/EventStreamTest.java) | Receive appended events over HTTP, replay from a cursor after a disconnect without skipping late or tied captures, and keep an idle stream alive with heartbeats. |
| [`platform/internal/adapter/in/sse/StreamShutdownTest.java`](../src/test/java/dev/nathan/sbaagentic/platform/internal/adapter/in/sse/StreamShutdownTest.java) | Restart while `/api/stream` and MCP listening clients are attached: their streams end as shutdown begins, so it finishes well inside a service manager's 5-second stop timeout, and a reconnect after the restart resumes after the last delivered event. |

## Where detailed coverage belongs

Each boundary owns a different question. Similar setup alone is not duplicate
coverage; repeated assertions against the same implementation usually are.

| Area | Responsibility of its focused suites |
| --- | --- |
| `recording`, `event`, `session` | Capture normalization, validation, and identity; open-loop accounting (`HandoffLoopsTest` owns the rules for one handoff, `HandoffCarryForwardTest` the settings, cap, expiry, listing and fail-safe, `OpenLoopReplayTest` the replay behind [the report](carry-forward-loop-ids.md)); redaction; acknowledgement after the canonical commit; canonical time and chronology; human turns; transcripts; lifecycle publication; migrations; SQLite writer-lock transactions; and feed SQL. |
| `query`, `search` | Query grammar and time resolution, search SQL and facets, compact response budgets, and the full-text index fallback. Feed SQL and search SQL are separate implementations. |
| `memory` | Ranking and relevance rules, recall telemetry and fallback, idea and evidence capture and revisions, embedding/indexing/backfill lifecycle, serialization, and each vector-store implementation. Live model evaluations are separately gated measurements. |
| `summary`, `ask` | Backend selection, subprocess and HTTP contracts, redaction of what a summary backend is sent and of the summary it returns, chunk budgets and ordering, bounded background summaries at shutdown, safe export writes, answer citations, and unavailable-model behavior. |
| `lineage` | Session-link storage and deduplication, and parent/child links derived from recorded subagent hooks. HTTP suites own external representations and errors. |
| `project` | Alias identity and cycles, graph assembly, timeline/query-plan guarantees, saved meld and braid storage, reads that finish on one pooled connection, discovery, redaction, and migrations, safe file navigation, editor configuration, and process launch arguments. Alias-scoped journeys protect scope resolution separately from ordinary project journeys. |
| `platform` | Configuration, CLI parsing, API errors, static routing, authentication and cookies, SSE authorization, payloads, replay ordering, heartbeat and shutdown lifecycle, and the retired-workflow schema migration. Live socket tests own scheduling and transport behavior. The root `Cli*ProcessTest` suites run the CLI as a separate process. |
| `contracts` | `WireContractFixtureTest` owns shared DTO/enum/frame fixtures, including the recall result and item shapes. `RestContractSnapshotTest` owns REST mappings and the endpoint matrix. `McpContractSnapshotTest` owns advertised tool names, annotations, and schemas. |
| `architecture` | Module dependencies and package rules, and isolated bootstrap of the lineage, memory, and recording modules. A module loading in isolation is distinct from the full app loading. |
| `postgres` | The real PostgreSQL engine's SQL, HTTP, transaction, concurrency, and migration contracts. SQLite passing does not establish PostgreSQL behavior. |

## Keeping the suite readable

- Extend an existing capability story when the new assertion describes its next
  observable result. Avoid repeating its entire setup in a second happy-path test.
- Give an independent failure or boundary condition its own test. Do not grow a
  single ordered scenario that hides which rule failed.
- Use `@Nested` and `@DisplayName` for capability chapters in broad suites, and
  descriptive method names for the individual behaviors.
- Use named parameterized cases when only the input and expected answer change.
  Preserve every meaningful input and boundary; a lower method count alone is
  not the goal.
- Keep fixtures local and explicit. Introduce a shared helper only when its
  contract is clearer than the setup it replaces.
- Before deleting overlap, identify the surviving test and move any unique
  assertion there. Transport serialization, transactions, authorization, and
  concurrency need evidence at their actual boundary.

## Running the stories

```bash
# Core capture, recall, and resume stories, including nested chapters
mvn test -Dtest=ContextLoopTest,ProjectContinuityTest

# Browser-facing API capabilities
mvn test -Dtest=AgenticControllerTest,ProjectAliasIntegrationTest

# One behavior inside a chapter
mvn test '-Dtest=ContextLoopTest*#projectionPostEndpointValidatesAndStoresPaths'

# Stress word recall with 152 MB of synthetic note text under a 128 MiB heap
mvn test '-Dtest=ContextServiceWordRecallTest#longHistory*' -DwordRecallRows=8000 -DargLine=-Xmx128m

# All Java tests
mvn test
```

A plain `Class#method` selector does not reach a method inside a `@Nested` chapter;
it runs nothing and still succeeds. Add `*` after the class name, as above, or name
the chapter class (`ContextLoopTest$CaptureOverHttp#...`). Contract-matrix entries
such as `AgenticControllerTest#ingestAndListSessions` name the top-level class.

Surefire keeps one report file per top-level test class. Inside it, a test case's
class name is the `@DisplayName` of its class or chapter when one is declared.

The default suite uses temporary databases, fake providers, and isolated processes
for its ordinary scenarios. Tests requiring a live model use
`SBA_EVAL_LIVE_MODEL=true`; PostgreSQL contracts require `SBA_POSTGRES_TEST_URL`
and a disposable database as described in [PostgreSQL backend](postgres-backend.md).
Other environment assumptions can also skip tests. Inspect the Surefire report
before claiming those optional integrations were exercised. Do not enable live
provider or database tests merely to reduce the skipped count.
