<h1 align="center">
  <img src="docs/assets/cover.png" width="100%" alt="Black Box. Shared memory for coding agents.">
</h1>

<p align="center">
  <a href="#run-a-disposable-demo">Try the demo</a> ·
  <a href="docs/installation.md">Install</a> ·
  <a href="docs/agent-integration.md">Connect an agent</a> ·
  <a href="docs/README.md">Documentation</a> ·
  <a href="https://github.com/nathanmauro/agent-field-manual">Agent Field Manual</a>
</p>

**Why did we choose token rotation? What still needs to happen at logout?**

Black Box lets one coding agent save a decision and another pick up the work in a fresh session.
In this example, Codex records the tradeoffs and the unfinished logout step. Claude Code can
retrieve both through MCP. You can open the same records in the browser and follow each one
back to the event that produced it.

Black Box runs locally with SQLite by default. Capture and recall work without a model or an
external search service.

![Recall shows the logout handoff beside the open questions, with the original token decision below.](docs/assets/recall.png)

## Try the loop

1. **Record a decision** with the reason and alternatives you considered.
2. **Leave a handoff** with the verified state, open questions, and one useful next action.
3. **Start a fresh session** and call `recallContext` with the project or topic to retrieve the
   records and their sources.

![The demo saves a decision and a handoff, then retrieves the unfinished logout step.](docs/assets/demo.gif)

The [recorded demo](docs/showcase.md) uses the real API with synthetic sessions. It runs without
launching a coding agent.

### Run a disposable demo

On **macOS or Linux**, install a JDK (21+), Git, Bash, `curl`, `unzip`, `jq`, and `lsof`.
Then run the quickstart.

```bash
git clone https://github.com/nathanmauro/black-box.git
cd black-box
./scripts/quickstart.sh
```

The script builds the app with the checked-in Maven Wrapper, starts a private scratch database,
and runs the capture-and-recall example. It serves the UI at [localhost:8766](http://localhost:8766)
and opens it automatically on macOS. The demo disables model calls, external summaries, and editor
launching. If that port is in use, run `SBA_DEMO_PORT=8877 ./scripts/quickstart.sh`.
The script prints how to stop its process and remove its scratch directory when you are done.

For a persistent installation, downloads, Windows guidance, and service setup, follow the
[installation guide](docs/installation.md).

**Source vs. tagged release:** this README describes `main` (`0.6.0`, [release notes](docs/releases/v0.6.0.md)).
The earlier [v0.2.0](https://github.com/nathanmauro/black-box/releases/tag/v0.2.0) JAR predates the
decision-ledger narrowing and still includes the retired task board; see its
[release boundaries](docs/releases/v0.2.0.md) and [board retirement notes](docs/board-retirement.md)
before upgrading an existing installation.
Current source builds serve the [coordination Board](docs/project-continuity.md#board) at `/board`.

## Connect your agents

A running Black Box server exposes Streamable HTTP MCP at `http://localhost:8766/mcp`:

```bash
codex mcp add black-box --url http://localhost:8766/mcp
claude mcp add --transport http --scope user black-box http://localhost:8766/mcp
```

(Existing client registrations using the historical `sba-agentic` alias continue working unchanged.)
From a source checkout, `./scripts/blackbox init` prints MCP registration commands and previews
client hook and project skill files. Pass `--apply` to write available files, then run the printed
registration commands for your clients. Use your chosen port if it differs. Once
registered against a running server, agents can call `recallContext` at the start of a task and
`captureDecision` or `captureHandoff` at closeout. Opt-in hooks can also record session events
(including Claude `Stop` responses) or inject a compact startup recall packet; see
[Agent integration](docs/agent-integration.md) and the restricted
[ChatGPT gateway](docs/chatgpt-mcp.md).

## Find the context behind the work

**Recall** separates the project from the question. Read decisions and handoffs, copy a briefing,
follow supporting evidence, and explicitly record when a decision has been replaced.

**Activity and [Browse](docs/assets/browse.png)** let you search recorded events, filter by source or kind, inspect sessions,
and follow parent/child agent relationships. Saved views and projectless braids help collect
related work without moving the underlying records. On desktop, hover over the event strip to
preview a record and click to jump to it. With the strip focused, use the arrow keys and Enter.

![Activity shows the handoff from Codex and the subsequent Claude session that finished logout.](docs/assets/hero.png)

**[Graph](docs/assets/graph.png)** groups the last 30 days of recalled decisions, handoffs and
observations by repository or agent source. Filter by kind and open any record in Browse.

**Trajectories** put recorded history beside proposed next steps. Selecting a node reveals its
source. Projections are possibilities written by an agent; their declared confidence is not a
calibrated prediction.

![A project trajectory with a selected node and its supporting record.](docs/assets/trajectory.png)

The optional [macOS companion](docs/companion.md) provides a small activity view and opens
project-scoped recall. The browser interface remains available without the native companion.

## What to expect

| Area                | Current behavior                                                                                                                                                                                                                                                                                                                                                                          |
| ------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Storage             | SQLite by default. Optional PostgreSQL owns a separate database for a single API server; local and PostgreSQL histories do not auto-synchronize.                                                                                                                                                                                                                                          |
| Recall              | Lexical retrieval works without a model. Optional semantic recall indexes structured intent (`Decision`, `Handoff`, `Observation`, `Idea`, `Evidence`) and falls back to lexical search when embeddings are unavailable; projections are lexical-only, session-summary vectors are stored for backfill rather than returned by recall today, and the raw event log is searched lexically. |
| Summaries           | A session that closes with a standing handoff reuses that handoff directly as its summary (`summary_source = handoff`) with no model call; sessions that moved past their last handoff fall back to the configured summary backend.                                                                                                                                                       |
| Capture & streaming | Explicit MCP/REST tools plus opt-in hooks, idempotent capture keys, an optional local retry outbox, and cursor-based SSE replay for `event.appended` notifications.                                                                                                                                                                                                                       |
| Scope               | Self-hosted memory and lineage server; it records and retrieves context rather than executing coding agents, and no hosted service is offered here.                                                                                                                                                                                                                                       |

**Data and access:** the default server listens on `127.0.0.1:8766` without authentication. Network
exposure requires [authentication and HTTPS](docs/authentication.md). Builds since 0.5.0 default to
`SBA_SUMMARY_BACKEND=none`. Set `local` to use a configured local model, or `external` to run
a summary command. The bundled external Codex command sends transcript text to that provider.
Published JARs up to v0.4.0 predate this default. Their [installation instructions](docs/installation.md)
use the `offline` profile. Ingestion redaction is best-effort. See [redaction limits](docs/operations.md#configuration).

## Architecture and measured behavior

Black Box is structured as a feature-first modular monolith (`recording`, `memory`, `lineage`,
`project`, `summary`, `ask`, `query`, `platform`) on Java 21, Spring Boot, and Spring
Modulith, with SolidJS/TypeScript compiled into the JAR:

- **Enforced module boundaries:** cross-module and hexagonal dependency rules are checked in tests
  by Spring Modulith and ArchUnit (`ApplicationModuleStructureTest`, `PackageArchitectureTest`).
  Canonical relational writes commit before optional SSE, embedding, or summary fan-out.
- **Measured hot-path optimizations:** reproducible query-plan, work-count, service-merge, and
  Playwright byte-budget checks cover
  [indexed transcript deduplication](docs/performance/transcript-deduplication.md),
  [batched lineage header projections](docs/performance/lineage-metadata.md),
  [covering-index dashboard range bounds](docs/performance/dashboard-activity-range.md),
  [lazy SSE stream payloads](docs/performance/stream-payload-work.md),
  [on-demand frontend route chunks](docs/performance/frontend-route-loading.md), and
  [palette/story request budgets](docs/performance/frontend-request-budgets.md).
- **Dogfooding and bounded evaluations:** Black Box is used daily while developing Black Box. Read
  the [traceable development case study](docs/building-black-box.md),
  [project evolution and retired designs](docs/evolution.md), and the
  [resumption evaluation](docs/real-resumption-evaluation.md) (which separates measured checkpoint
  reconstruction from broader, unproven productivity claims).
- **How often it gets used, from the author's transcripts:** from 2026-10-30 to 2026-12-13, 825
  of 1,524 Claude Code sessions with at least 30 assistant lines called the handoff tool (54%) and
  246 called `recallContext` (16%). These count call attempts, not confirmed writes or useful
  recalls. Writing is the easy half.

## Develop and contribute

The backend uses Java 21, Spring Boot, and Spring Modulith. The frontend uses SolidJS and TypeScript;
its built assets are included in the JAR. Node is needed for frontend development, not for running a
downloaded release.

Run commands from the repository root. On first use, `./mvnw` downloads and verifies the pinned
Maven distribution.

```bash
./mvnw test
(cd frontend && npm ci && npm test)
(cd frontend && npm run check)
(cd frontend && npm run build)
./scripts/verify.sh --e2e
```

Use a separate checkout for verification builds if a service is running from your working copy;
packaging replaces files under `target/`. The full verification path includes packaged browser
journeys against disposable storage. To run the privacy check on staged filenames and text, use
`python3 -B scripts/privacy/public_privacy.py`. See
[frontend standards](docs/frontend-standards.md), [Java formatting](docs/java-formatting.md),
[Java test stories](docs/java-tests.md), [architecture](docs/architecture.md), and
[package conventions](docs/architecture/package-conventions.md).
The [documentation index](docs/README.md) separates user guides, contributor references, experiments,
and historical design records.

## License

[MIT](LICENSE) © 2026 [Nathan Mauro](https://nathanmauro.io)
