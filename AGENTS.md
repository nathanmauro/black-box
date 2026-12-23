# Black Box - agent guide

Black Box is the public/product name for this repo, and the Maven artifact is `black-box`. The Java
package (`dev.nathan.sbaagentic`), the `SBA_*` settings and the default database file keep the older
`sba-agentic` name.

Black Box is a local-first, writable/queryable memory bus for coding agents. Agents commit
structured intent through decisions, handoffs, and observations, then recall that context later
through MCP, HTTP, CLI, or the web surface. The selected relational database is canonical:
SQLite remains the local default; the optional PostgreSQL profile supports a shared server.
Search and Ask answer from that database alone (SQLite FTS5 and the local vector store); treat
embedding models, the local chat model and model summaries as optional supporting systems.

## Response style

Default to normal prose: concise, direct, professional, and complete.

## Working here

- Keep machine-specific operations and private integrations outside this product repository.
- Keep public docs honest: semantic/vector recall currently surfaces structured intent
  (`Decision`, `Handoff`, `Observation`, `Idea`, `Evidence`) only. The memory index also stores
  session-summary vectors for backfill/future retrieval, but recall does not return summaries
  today; the full event corpus is not semantically indexed. Do not claim streaming UI behavior or
  other roadmap items until they exist and are verified.
- Never commit private machine state: local databases (such as `sba-agentic.db*`), `.codex` or
  `.claude` configs, IDE files, hook payload dumps, credentials, env files, and absolute workstation
  paths. The one exception is a path clearly marked as an example.
- Preserve local-first behavior and the SQLite default. A PostgreSQL deployment owns its separate
  canonical database; selecting a profile does not synchronize history or permit multiple API
  replicas. Model-generated summaries are off by default. To enable model summaries,
  choose `SBA_SUMMARY_BACKEND=local` for an OpenAI-compatible server or `external` for a command.
  Document that transcript text can leave the machine through the selected provider.
- Preserve the write-plus-query loop as the core product distinction. Black Box is not a passive
  transcript dashboard.
- Follow existing Java, Spring Boot, Maven, shell, and static frontend patterns before adding new
  abstractions.
- Keep edits narrow. Avoid unrelated refactors, public copy churn, or visual redesign drift unless
  the task asks for it.

## Methodical workflow

Use this workflow for multi-step work or anything that touches storage, hooks, MCP, search, exports,
or live services.

1. Recall
   - Read the nearest `AGENTS.md`, plus relevant repo docs.
   - Check recent local decisions or handoffs when prior context matters.
   - Inspect real files, commands, process state, API responses, DB rows, or UI behavior before
     assuming.

2. Frame
   - State the current slice and what is out of scope.
   - Identify external or persistent systems involved: SQLite DBs, local model servers, MCP
     clients, hook config, launchd jobs, exported docs, or browser state.
   - For risky changes, write down the safety contract before changing code.

3. Plan
   - For substantial work, publish the spec and its tickets to Linear (see
     [Issue tracker](#issue-tracker) below). An agent whose harness still uses a plan-file workflow may
     write the plan under `docs/superpowers/plans/` instead; the plans and specs already there
     stay as history.
   - Keep tasks independently verifiable.
   - Record observed results when they differ from expectations.

4. Fake first
   - Prefer fixtures, fake servers, in-memory databases, and targeted tests before live systems.
   - Test failure modes as well as the happy path.
   - Use read-only proof before any live write.

5. Gate mutations
   - Default to dry-run or read-only checks when touching live or user-visible systems.
   - Require explicit flags or allowlists for separate write behaviors.
   - Fail closed when credentials, scopes, runtime state, or prerequisites are missing.
   - Do not broaden scopes or use destructive APIs to get around a blocker.

6. Implement narrowly
   - Keep changes close to the requested behavior.
   - Prefer structured parsing and explicit state over ad hoc text handling.
   - Leave unrelated behavior, docs, and generated assets alone.

7. Verify
   - Run the smallest targeted test first.
   - Run the relevant suite before claiming completion.
   - Run `git diff --check` on touched files.
   - When behavior is live, verify the real local surface: command output, HTTP response, DB row,
     generated file, hook log, MCP result, UI state, or process state.

8. Document and close
   - Repo behavior, commands, tests, architecture, and agent instructions belong in repo docs.
   - Durable human-facing knowledge belongs in the designated private vault.
   - Concrete actions belong in Linear, not in Black Box.
   - Decisions, handoffs, observations, and parked tangents belong in Black Box.
   - If future work remains, leave a concise handoff with current state, verification, open loops,
     and one next useful action.

## Black Box event discipline

Use Black Box for structured continuity, not for bulk transcript storage or task management.

- `Decision`: use when choosing a path future agents should not re-litigate without new evidence.
  Include rationale, rejected alternatives, confidence, open loops, and repo or topic.
- `Handoff`: use when stopping with work still open. Include current state, files changed or
  inspected, verification already run, open loops, next action, and whether any live system was
  touched.
- `Observation`: use for concrete facts that may matter later, such as command output summaries,
  API errors, counts, IDs, paths, process state, or UI behavior.
- `Idea`: use for an idea someone proposed that nobody is acting on now, whether the human's aside
  or an agent's suggestion. Capture it with `captureIdea` (origin, one-liner, verbatim quote, legs,
  status); record a later status change as a new capture with the same `ideaKey`.
- `Evidence`: use for a verifiable fact with provenance, optionally linked to an Idea, Decision,
  or Handoff as supporting or refuting evidence. Include the claim and source reference.
- `Parked tangent`: use when a related side path would derail the current task but should be
  findable later.

Do not put secrets, raw env files, large logs, full duplicate docs, or ordinary Linear tasks into
Black Box.

Clients outside this Mac (ChatGPT, cloud coding agents, voice, automation) follow the
[cross-environment capture contract](docs/cross-environment-capture.md): declare an `origin`, keep
provenance, capture only durable kinds, and end substantial work with a templated handoff.

## Verification commands

Use the narrowest relevant set for the change:

```bash
mvn test
mvn -q -DskipTests package
curl -fsS http://localhost:8766/api/status | jq
curl -fsS 'http://localhost:8766/api/recall?scope=/repos/black-box&withinHours=168&kinds=decision,handoff' | jq
git diff --check
```

For hook work, smoke-test `scripts/hooks/sba-agent-hook.sh` with a small fixture before documenting
or trusting live client wiring.

For demo or showcase work, run `./scripts/demo.sh` and verify the visible recall loop before updating
README claims or assets.

Frontend lint and formatting are standard npm scripts under `frontend/`: `npm run lint`
(ESLint with typescript-eslint and eslint-plugin-solid), `npm run format` (Prettier, in place) and
`npm run format:check`. Run `npm run format` on any frontend file you edit before committing; CI and
`scripts/verify.sh` fail on lint errors or unformatted files. Do not switch rules off to get a green
run; scope a justified exemption to the narrowest file set and say why in `eslint.config.js`. See
[Frontend standards](docs/frontend-standards.md).

Java formatting is opt-in through `mvn -Pjava-format spotless:check` / `spotless:apply`.
Use the pinned Palantir formatter and the AST-based blank-before-return step; do not substitute
Eclipse or regex rewrites over Java source. Scope routine formatting with `spotlessFiles` (an
absolute-path regex), preserve unrelated dirty work, and reserve a whole-project apply for an
explicit formatting pass. See [Java formatting](docs/java-formatting.md) for exact commands and
disposable verification. Normal Maven builds intentionally have no formatting gate.

## Agent skills

Use the project workflow above. Keep operator-specific skills outside this repository.

### Issue tracker

The maintainers track specs and implementation tickets in Linear. Record the project and title
when an issue reference belongs in private operations notes.

### Domain docs

Single-context: `GLOSSARY.md` and `docs/adr/` at the repo root, created lazily. See
`docs/agents/domain.md`.

## Docs routing

Keep operator documentation in the designated private vault. Update
repo docs automatically when version-controlled behavior, commands, setup, tests, architecture, or
agent instructions change. The vault and in-repo docs are complementary.

Keep public-facing repo docs product-focused and machine-neutral. Keep private machine-operation
notes in the private operator workspace.

## Commit style

Use human-readable changelog commit subjects, not Conventional Commits. Keep subjects concise,
title-case where natural, and descriptive of the shipped change.

Do not add assistant/model co-author trailers or generated-by marketing lines to commits, PRs, or
merge messages.

## Commands and architecture

Each doc below is the source of truth; this list only says where to look and what not to miss.

- Backend tests (Java 21, Maven; `mvn test`, `mvn test -Dtest=Class#method`):
  [Java tests](docs/java-tests.md). Run the app with `mvn spring-boot:run` on port 8766.
- Frontend (`frontend/`, SolidJS + Vite; `npm test`, `npx vitest run <file>`, `npm run check`,
  `npm run e2e`): [Frontend standards](docs/frontend-standards.md). `npm run build` writes the
  committed `src/main/resources/static/`; rebuild and commit it when frontend changes ship. The
  E2E suite never touches port 8766 or the production database.
- macOS companion (`companion/macos/`; `swift build`, `swift test`, `--self-test`):
  [Companion](docs/companion.md).
- Smoke and demo: hook bridge `scripts/test-agent-hook.sh`
  ([agent integration](docs/agent-integration.md)), `./scripts/demo.sh`
  ([showcase](docs/showcase.md)), `./scripts/quickstart.sh` ([README](README.md)).
- Local service: never package over a JAR a running service uses; build in an isolated checkout
  and use the verified prebuilt deployment path in [Operations](docs/operations.md). Leave retired
  runner state alone unless a separate operator request authorizes recovery or cleanup.
- Architecture: feature-first Spring Modulith monolith under `dev.nathan.sbaagentic`, modules
  `recording`, `memory`, `lineage`, `project`, `summary`, `ask`, `query`, `platform`, each with a
  hexagonal `internal/` layout ([architecture](docs/architecture.md)).
  [Package conventions](docs/architecture/package-conventions.md) are enforced by ArchUnit: import
  another module's root API, never its `internal`; controllers never call repositories; no global
  `controller`/`service`/`util`/`common` buckets; tests mirror production packages.
- Captures commit before optional fan-out (embeddings, SSE broadcast, discovery, summaries).
  Optional indexes are rebuildable; the relational database stays canonical.
- Wire surfaces: MCP at `/mcp` (historical server id `sba-agentic`), opt-in hooks under
  `scripts/hooks/` ([agent integration](docs/agent-integration.md)); SSE `/api/stream` replays
  durable `event.appended` only ([durable stream recovery](docs/durable-stream-recovery.md));
  `/companion` ([companion](docs/companion.md)). Task tools are retired; cached MCP clients must
  reload their tool inventory ([board retirement](docs/board-retirement.md)).
- Configuration: `application.yml` plus `SBA_*` env vars ([operations](docs/operations.md)).
  Binds `127.0.0.1:8766` with auth off; enable auth and HTTPS for any network deployment
  ([authentication](docs/authentication.md)). PostgreSQL support does not mean shared history
  or multiple API replicas ([PostgreSQL backend](docs/postgres-backend.md)).
