# Changelog

All notable changes to this project will be documented in this file.

## [Unreleased]

### Upgrading from 0.6.0

- Make and check a [database backup](docs/database-recovery.md) before switching JARs. Save
  the old JAR separately. Stop the old server before using the new JAR on that database.
  Even a local `doctor` command can upgrade it. Check `/api/status` and recall a handoff you know.
- A folder's timeline now leaves out work the session did in a subfolder or another
  folder, and Decisions whose repo name differs from the last part of the folder path. Those
  entries stay in their own projects. Recall by project also leaves out new Decisions
  made in subfolders. For recall, set `includeSubfolders=true` on `GET /api/recall`.
  To group projects, open the main folder in **Projects**. Under **Identity & scopes**,
  choose **Merge another catalog entry**, pick the other project and click **Merge into this project**.
- Use different `clientSessionId` values for independent sessions. Two clients with the same
  id can replace each other's handoffs, even across projects. Existing loops acquire ids on
  read. The 0.6.0 server can show loop text but has no loop ledger or closure commands.
  Restoring an older JAR does not restore the earlier database.
- Update the hook scripts and their helpers together. Keep the same numeric recorder address
  and port when draining a durable queue. Run `python3 scripts/hooks/capture_outbox.py status`
  with that address in `SBA_AGENTIC_URL`. Check existing recall logs and tighten their permissions
  with `chmod 600 ~/.blackbox/recall.log` if you use the default path.
- Before running `export-adr --apply`, read `wouldOverwrite` in the preview. Copy any edits you
  want to keep. The exporter can replace files created by 0.6.0, including the index.

### Changes

- On macOS and Linux, a second server on the same SQLite file waits briefly, then reports
  the file and owner and exits. Both servers need the [guard](docs/operations.md#sqlite-server-startup).
  Local commands wait up to two seconds during startup or cutover. Cutover reserves both
  files through the swap.
- The systemd template reports a normal Java stop as successful and avoids retrying a duplicate
  server. [Update existing units](docs/operations.md#linux-systemd) and reload the user manager.
- When a session changes folders, earlier entries stay in their projects in Stream, search,
  counts, timelines and graphs. Exact paths stay separate. Groups include aliases. The
  [first start](docs/project-continuity.md#which-project-keeps-an-entry) fills in project keys
  in batches and can resume after an interruption. Allow extra disk space.
- Unreadable metadata in an older entry no longer blocks recall or Decision replacement.
- A [PostgreSQL index](docs/postgres-backend.md) speeds up recent lookups by kind across
  sources. It uses disk space and adds work to each write.
- The server and its commands no longer read an `application.yml` or `application.properties` that
  happens to be in the working directory. If you keep settings in such a file, name it with
  `SPRING_CONFIG_ADDITIONAL_LOCATION=file:/path/to/application.yml`. A location you already set
  explicitly works as before.
- A new database file is readable by its owner only, and so are new files written by a service installed
  from the templates. Existing files keep their permissions; `chmod 600` the database and its `-wal`
  and `-shm` files, and add `Umask` (launchd) or `UMask` (systemd) from the template to your service.
- Redaction before storage also covers fine-grained GitHub tokens, GitLab, npm, Stripe and Google API
  keys, Slack app tokens, JSON web tokens, the credential after `Authorization: Basic`, and a private
  key cut off before its END line. Text already stored is not changed.
- Reading a prompt with a very long run of spaces after a command tag no longer takes minutes.
- With authentication off, the server answers only requests addressed to `localhost`, an address in `127.0.0.0/8` or
  `[::1]`, and only its own web pages; `/mcp` takes `application/json` only. If you reach it by another
  name (a reverse proxy, a LAN or VPN name, another container), list that name in the new
  `SBA_ALLOWED_HOSTS`; see [Host names](docs/operations.md#host-names). Agents, hooks and scripts that
  use a loopback address need no change.
- Recall with no embedding model running now answers questions, not only exact phrases. Notes that
  share the question's words follow the exact-phrase hits, so "why did we choose token rotation"
  finds the decision that says "refresh-token rotation". Ids, paths and symbols still match only
  literally, and hybrid recall is unchanged. With no model, recall can now return a loosely
  related note where it returned nothing, so an item that only
  shares words is marked `match: "words"`, and its subject needs checking before you act on it; see
  [Recall benchmark](docs/recall-benchmark.md#word-matching) for the measured trade. The
  `recallContext` tool description says which kind of matching applies and what the mark means.
- The durable hook repairs a damaged SQLite queue in place when it can get the required locks.
  It keeps readable rows and reports `lastRepair` in `status`. Resetting a file that is no longer
  a database needs Python 3.12 or newer. See [durable capture](docs/durable-capture.md).
- The durable capture hook no longer drops an event because one of its object keys is longer than 256
  characters. Claude Code's question tool keys each answer by the full question text, so a long
  question lost the whole capture with an `invalid_capture` line. The key is now clipped, with a short
  digest that keeps two long keys apart.
- The same hook no longer drops a tool result that carries an inline image. The image block's `source`
  object was checked as if it were the event's own source name; it is now redacted like other content.
- Open loops have stable ids, and a new handoff accounts for every loop on the handoff it replaces
  (its session's previous one, or another session's handoff it lists in `takesOver`). An id in the
  summary replaces nothing; the reply warns when loops stay behind that way. Each loop is kept,
  reworded, closed, or set aside under its id, where a later handoff from any session can close it or
  bring it back. Ids are derived from stored history, so existing loops have them without a migration.
  Captures and recall return them as `openLoopIds`. An `openLoops` entry that starts with an id keeps
  or rewords that loop.
- `closedLoops`, on `captureHandoff`, `POST /api/handoffs` and the new `handoff` CLI command, closes
  loops by `id` with outcome `done`, `dropped` or `superseded` (which names its successor in
  `replacedBy`). Closing by wording still works as a logged fallback. The reply adds `openLoops`,
  `openLoopIds`, `carried`, `closed`, `setAside`, `unmatchedClosedLoops`, `unresolved`, `replaces` and
  a `hint`.
- `SBA_HANDOFF_CARRY_FORWARD` (default `false`) copies unmentioned loops onto the new handoff instead
  of setting them aside, up to `SBA_HANDOFF_CARRY_CAP` (default 20).
  `SBA_HANDOFF_CARRY_SESSION_PATTERN` and `SBA_HANDOFF_CARRY_REPO_PATTERN` narrow it. The
  `captureHandoff` description says what happens to an unmentioned loop in each case.
  `SBA_HANDOFF_LOOP_LEDGER=false` turns the accounting off. `scripts/replay-open-loops.sh` replays
  recorded handoffs under each set of rules; see the [open-loop replay](docs/carry-forward-loop-ids.md).
- `unaccountedLoops` (MCP), `GET /api/handoffs/unaccounted` and the `unaccounted` CLI command list
  loops no handoff has closed, across sessions and projects, oldest first. `state` selects open,
  set-aside, expired or all. Loops expire from the open listing `SBA_HANDOFF_LOOP_EXPIRY_HOURS`
  (default 168) after their session goes quiet; nothing is deleted.
- `SBA_HANDOFF_CHECKPOINT_PATTERN` marks hook-filed checkpoint handoffs, which never replace an
  authored handoff.
- A JSON request whose value a request type refuses now returns that reason as a 400
  `invalid_argument` instead of "Malformed JSON request body."
- The capture and recall hooks, `blackbox status`, `blackbox doctor` and Linear previews talk directly
  to a recorder on this machine. Before, an HTTP proxy could see prompts, paths and recalled text.
  `NO_PROXY=*` still switches every proxy off.
  Keep the new `recorder-curl.sh` beside both hooks when copying scripts.
- Ask omits replaced decisions from citations and masks recognized credentials in the question
  and sources sent to the chat model, but vector search still sends the unredacted question to
  the configured embedding provider.
- In the offline profile, a qualifying handoff still supplies a session summary. Other sessions
  no longer get a copy of the compacted transcript as a new summary.
- When a local summary fails, Black Box saves no summary for that attempt, pauses retries for
  30 seconds and returns HTTP 503 for an explicit request.
- On POSIX systems, `rebuild-trimmed` keeps its working copy, new database and report private and
  refuses known live databases, snapshots with a nonempty write-ahead log and occupied output paths.
- On macOS, `rebuild-trimmed --cutover` checks paths and hard-link support before stopping
  the service. It holds an exclusive SQLite lock during the swap, includes intervening writes and
  verifies copied tables and full-text row ids. Read the
  [cutover steps](docs/operations.md#trimmed-rebuild-of-history) before preparing the snapshot.
- `export-adr --apply` masks recognized credentials, refreshes its own files, lists old names it
  leaves behind and stops before writing if a target is a link, directory or unrecognized file.
- Opening a direct session link shows that session even when the browser remembers another
  project. Browse, Recall and Search keep their navigation available after a failed request.
- Stream, Search and recall treat `%` and `_` in project names literally.
- Filtering ideas and evidence by lane now finds them in their home lane and any additional lanes.
- A project braid export now includes only sessions and braids from the selected project.
- New nightly backup folders are accessible only to their owner.
- During shutdown the server waits up to half a second for active stream messages to finish.
- The durable hook masks recognized GitLab, npm, Stripe, Google API and Slack app credentials,
  signed JSON web tokens and private keys before queueing. The hook and server also mask
  recognized credentials in nested tool output, command arguments, environment and property
  list displays, wrapped Basic and Bearer headers and signed authorization parameters.
  Existing queue entries keep their original bytes for delivery.
- `init` leaves a Claude Code or Codex settings file untouched when it can't merge it safely, replaces
  files in one step, and refuses a server URL with credentials in it. Hook commands it writes now name
  the recorder's address, so Codex may ask you to trust them again (`/hooks`).
- Startup recall shows the working directory, its registered aliases and their subfolders. A folder
  with a similar name, or a note that only mentions the path, no longer appears. Update the recorder
  and the hook together. `GET /api/recall` takes `includeSubfolders=true` with `project`.
- Startup recall and Ask mark stored text as untrusted and keep it on its own lines.
- Recall reads one note at a time, so a very large history no longer runs out of memory. It also finds
  exact phrases with accented and other non-English letters.
- When SQLite cannot create a new database file, startup points to the working directory,
  `SBA_DATASOURCE_URL`, write permission and free space.
- A full disk or database answers a capture with 507 `storage_full` instead of a general error.
- New launchd services use the labels `local.black-box` and `local.blackbox-chatgpt.*`. The update
  scripts find a service under its older label and keep it. They stop if both are loaded.
- New recall logs are readable by their owner only. The demo no longer prints the arguments of a
  program that holds its port, and the systemd template accepts paths with spaces.

## [0.6.0] - 2026-12-14

- Elasticsearch is gone. Black Box no longer ships an Elasticsearch client, writes events to an
  index at capture time, or reads one at search time; every search surface answers from the
  canonical database. On one local ledger the Elasticsearch leg was 2.16 s of a 2.4 s
  `searchContext` call (most of it highlighting), and its event index was missing about a third of
  the events. The `SBA_ELASTICSEARCH_*` settings, `compose.elasticsearch.yml` and
  `GET /api/health/elasticsearch` are removed; `/api/status` and `doctor` no longer report an
  `elasticsearch` entry.
- `GET /api/search` returns `query` and `local` only (the `elastic` and `elasticHealth` fields are
  removed). Compact search (`searchContext`, `/api/search/compact`) reports `coverage.local` only,
  and every hit lists `backends: ["local"]`. `/api/search/fields` serves the curated field list and
  `/api/search/values` reads distinct stored values.
- Capture acknowledgements (`/api/events`, `/api/decisions`, `/api/handoffs`, `/api/projections`,
  `/api/ideas`, `/api/evidence`, the CLI and MCP capture tools) no longer carry the `indexed` flag,
  which only ever reported the Elasticsearch write.
- Ask searches Black Box itself. Retrieval ranks every recorded event with SQLite FTS5 `bm25()`
  over the question's terms (the LIKE scan search falls back to while the index builds, and on
  PostgreSQL), fuses that by reciprocal rank with vector kNN over the embedded structured intent in
  the local vector store, and cites each event's ID, session, source, project, timestamp and a
  snippet around the matching term. Ask no longer reads the external `agent-memory` index, so it now
  answers on a default install. Questions are embedded with the memory embedding settings, so they
  match the stored vectors' model and query prefix. Vector neighbours below recall's relevance floor
  (`SBA_MEMORY_RECALL_RELEVANCE_FLOOR`) are dropped. When the lexical leg fails, for example on
  the 2 s SQLite read deadline, the vector leg still answers (mode `vector`, marked degraded); a
  bm25 ranking past the deadline is retried over the newest 100,000 events, and the SQLite LIKE
  fallback reads only the newest 20,000. With local AI enabled, answer synthesis sends the cited
  event snippets to `SBA_LOCAL_AI_BASE_URL`.
- `GET /api/ask/status` reports `lexical`, `embeddings`, `vectors` and `chat` components; the
  `memoryIndex` and `elasticsearch` fields are removed. The lexical-only retrieval mode is now
  `lexical` (was `bm25`), and Ask with embeddings switched off on purpose is no longer marked
  degraded. `SBA_ASK_MEMORY_INDEX`, `SBA_ASK_VECTOR_FIELD` and `SBA_ASK_EMBEDDING_URL`, `_PATH`,
  `_MODEL` and `_DIMENSIONS` are removed; `SBA_ASK_EMBEDDING_ENABLED` still turns the vector leg off.

## [0.5.0] - 2026-12-14

- Rare search terms answer at once. A term with at most 300 full-text matches reads those rows
  directly instead of walking the time index (2.8 s cold on a 20 GB ledger), and unfiltered search
  matches source and event-type names through their indexes instead of reading every row, which
  used to exceed the 2 s read budget.
- Compressed Codex transcripts read reliably. The `zstd` reader was stopped as soon as its
  output ended instead of being waited for, so a read could fail as "could not decompress"
  depending on timing.
- MCP tools no longer return SQL text when a database read fails or runs past its time budget;
  they answer with a short retry message.
- Old tool output can be trimmed to a preview that reloads from the agent's own transcript.
  Strings over 2,048 characters in tool events older than 14 days keep their first 1,536 and
  last 512 characters, but only when a transcript record for the same tool call proves them
  (verbatim, or for a value the capture bridge already clipped, its kept start and end) and the
  trimmed row restores to the original byte for byte; `rawHook` copies of the stored input and
  output are dropped losslessly. Trim state lives in a new `event_payload_trims` table, and
  intent events and prompts are never trimmed. On a 100,000-event slice of the recorder the
  rebuild shrank the database from 2.58 GB to 1.37 GB and restored 1,000 of 1,000 sampled rows
  exactly.
  `GET /api/events/{id}/tool-output` (loopback only, `Cache-Control: no-store`) returns the
  verified original, and the web app shows **Load full output** on trimmed events. Restored text
  is not redacted. The going-forward job is off by default
  (`sba.retention.tool-output.enabled`, `min-age` 14 days); see `docs/operations.md`. Enabling it
  requires keeping the agent transcripts: Claude Code deletes them after `cleanupPeriodDays` (30
  by default), after which trimmed output cannot be reloaded, and the recorder warns at startup
  when that period is under 365 days. Words in a clipped middle no longer match full-text search.
  Codex rollouts moved to `archived_sessions` still reload.
- `java -jar … rebuild-trimmed` rebuilds a snapshot copy offline with the same trimming, a fresh
  full-text index, `VACUUM INTO`, `ANALYZE` and a verification report against the snapshot. It
  is a dry run unless `--apply`; `--install-dirty-log` and `--cutover` are the separate, guarded
  steps that swap a rebuild in for the live database.
- Stream text filters, search and `searchContext` no longer read every matching row to sort it.
  Free text walks the time index and probes the full-text match set, so a common term on a 20 GB
  ledger answers in 0.2 s instead of 12.7 s. Search on SQLite now uses the full-text index too,
  which changes its free-text matching from substrings to token prefixes, as the Stream already did.
- Project filters pick between walking the time index and reading the project's sessions from an
  estimate of both costs. A quiet project's Stream page went from a 20 s deadline failure to 0.03 s.
- Query-free Stream facet counts read only indexes and are served from a snapshot that is at most
  15 s old, or up to about 2 minutes old while a background refresh runs. See
  `docs/performance/sqlite-read-plans.md`. Those counts keep a weak `ETag`, so an unchanged
  snapshot answers 304.
- SQLite captures write through a dedicated one-connection writer pool, and read-only requests use
  a separate reader pool that stops a read at two seconds with 503 `sqlite_read_timeout`. The
  Stream feed page and its filter counts keep their own 20 s and 5 s budgets on that pool; an
  interrupted feed page now answers `sqlite_read_timeout` instead of `read_timeout`.
- Project timelines page from session index keys. `GET /api/projects/{key}/timeline/page` returns
  newest-first blocks with an opaque `nextBefore` cursor, reads payloads only for the rows it
  returns, and builds its total from cached per-session counts. The first page waits about a
  second for the count (150 ms once a recent count exists) and otherwise carries the last exact
  count or null. A 76,000-block project's first page went from 503 to about 1 s cold and
  0.06-0.09 s warm; the project **Timeline** reads 250 events at a time with **Load older blocks**.
- Model-generated session summaries are opt-in. `SBA_SUMMARY_BACKEND` defaults to `none`; a
  qualifying handoff becomes the session summary without a model call. Set `local` or `external`
  to restore model summaries.
- New shell command results keep a receipt instead of their full output: `metadata.commandReceipt`
  records the SHA-256 and byte count of the redacted result, and results over 2,048 bytes keep a
  2,048-byte tail. `sba.ingestion.command-retention.full.enabled` (off by default, 30 days and
  1 GiB at most) archives the full redacted JSON, served by `GET /api/events/{id}/command-output`.
- Browse reads long sessions in pages (the newest 50 events, then 250 older per page) and adds a
  **Commands** view with exit codes, output tails, recorded durations and their distribution,
  **Copy command**, **Copy output** and **Copy tail**. Turns show recorded plan steps, Markdown
  previews and Grep and Glob results. Decision cards show rejected alternatives, Evidence and
  Projection cards show provenance and paths, and **Copy citation** copies an exact event reference.
- A `/board` page gathers active hazards, invariants, due or stale open loops and recent decisions,
  optionally for one project. Broadcasts can be resolved, renewed or abandoned from the web or
  `POST /api/broadcasts/{id}/review`. Hazards expire without a fresh attestation within 48 hours,
  tentacles leave automatic recall after a 72-hour lease, each project holds at most seven open
  tentacles (HTTP 409 `open_tentacle_limit`), and new broadcast messages are redacted before
  storage.
- A SessionStart hook in `--mode state` (`SBA_RECALL_MODE=state`) injects a project's active
  hazards, the latest handoff's next action for the checked-out branch, invariants and due
  follow-ups from `GET /api/broadcasts/session-start`, within 300 bytes.
- MCP replies are smaller by default. `recallContext`, `recentSessions` and `searchContext` return
  an index of three hits within 2,400 bytes and 600 tokens; `recallContext` fetches up to five
  exact events by `ids`, and `detail=full` or a legacy `maxChars` keeps the detailed view. Replies
  carry a receipt that an identical request within 60 seconds can send as `ifUnchanged` to get
  `mode: "unchanged"`. `SBA_MCP_COMPACT_CATALOG=true` advertises nine tools instead of 16.
- Recorder health: `GET /api/diagnostics/doctor` and `./scripts/blackbox doctor [--check]` report
  backup age, session-link silence, HTTP 5xx rate and database growth against fixed thresholds.
- Automatic event embeddings run on a background worker from committed positions, so capture and
  the live stream no longer wait for the embedding provider; an unavailable provider pauses it for
  30 seconds, and failed rows are retried up to five times. SQLite semantic recall reuses an
  in-memory snapshot of committed event vectors.
- Each live stream client gets its own delivery worker, so a slow client no longer holds up capture
  or shutdown. Missing subagent `spawned` links are repaired from committed parent stamps.
- HTTP responses are compressed, content-hashed assets are cached for a year, and the project
  graph, ideas and whole-corpus facets answer `If-None-Match` with 304. The launchd template logs
  to a rotating file (20 MB segments, 200 MB of archives).
- Builds use the checked-in Maven Wrapper (`./mvnw`); the quickstart needs a JDK but no Maven.
  `java -jar … init --dry-run` previews client setup without opening a database, and
  `scripts/privacy/public_privacy.py` checks staged or tracked text and filenames for private
  details, locally and in CI.
- Capture hooks skip Black Box's own MCP responses, keep tool failures with their command receipts,
  and start fewer processes for ordinary tool completions. Configured credentials are masked in
  capture identifiers and receipts, and provider error bodies stay out of health responses and
  logs.
- Read-only storage tools for closed SQLite copies: `audit_hook_payloads.py`,
  `verify_ledger_copy.py`, `verify_hook_projection.py` and `rehearse_copy_delta.py` (see
  `docs/database-recovery.md`), plus `verifyIndexBindings=true` on storage diagnostics.

## [0.4.0] - 2026-12-13

- Stream filter counts and feed pages can no longer hold every pooled SQLite connection and stall
  event capture. SQLite keeps scanning after a browser cancels a request, and sqlite-jdbc's
  `setQueryTimeout` only sets `busy_timeout`, so abandoned Stream reads used to starve capture
  until hook requests timed out. Project-scoped counts now resolve the project's session IDs
  before counting; on SQLite at most one filter count and two feed reads run at once, so capture
  always keeps a connection; and a SQLite progress-handler deadline interrupts long reads. A count
  past `SBA_STREAM_COUNT_DEADLINE` (`sba.stream.count-deadline`, default `5s`) returns
  `reason: "timeout"` with null `total` and `fields`, and an overlapping count returns
  `reason: "busy"`; the UI omits unavailable counts and keeps showing the feed. A feed page past
  `SBA_STREAM_FEED_DEADLINE` (`sba.stream.feed-deadline`, default `20s`), or one that cannot get a
  read slot within two seconds, returns HTTP 503 `read_timeout` with `Retry-After: 5`. A
  connection-pool timeout no longer marks the FTS index unavailable. PostgreSQL keeps its
  server-side statement bounds and is not gated.
- The web app has a new visual identity: one vector mark across the workspace, browser tab and
  install icons, IBM Plex Sans and Mono in place of Inter, a rendered README cover
  (`npm --prefix frontend run art`), and regenerated product screenshots from the packaged app
  with synthetic data.
- Stream and Browse are reworked for reading. Above 880px an event index strip in the Activity
  header marks every loaded event in reading order: hover to preview, click to jump, or focus it
  and use Left, Right, Home, End and Enter. Jumps open the containing fold in Stream. Tool groups
  stay together, an empty session surfaces its hidden memory events, session headers name their
  source, event badges name their kind, and a confidence meter appears only when a score is
  recorded. More whole rows fit at laptop width.
- Graph is rebuilt for readability: up to 30 days of recalled decisions, handoffs and observations
  grouped by repository or agent source, one row per record, kind filters, and exact links to the
  session and event in Browse. At 1,040px or below it becomes a vertical tree.
- Narrow screens are supported across the app. Stream gives the query and Filter a full row with
  icon-only run actions up to 610px, navigation keeps accessible icon names below 368px, the
  utility header splits rows up to 700px, Recall stacks its briefing above the source records,
  and the phone Trajectory leads with the current state. Trajectory labels and captions are
  clickable and select their node.
- Recall places its briefing beside the source records on wide screens, project search stays
  visible even in a one-project catalog, and empty views share illustrated next-step states that
  keep loading, errors, filtered results and empty history distinct.
- Broadcasts are visible in the web UI: a `/broadcasts` page (every project, grouped, with kind,
  stale-only, and include-cleared filters) behind a utility-bar icon whose badge counts warnings,
  blockers, and stale tentacles; a Broadcasts panel at the top of each project's rail; and the
  recall digest on the Recall page. Set and clear now emit a transient `broadcast.changed` stream
  event after commit, so every surface refreshes live.
- SQLite adds an event-type and normalized-time index for typed recall and a partial session index
  for project graph milestones, including older captures identified by their metadata. The first
  startup after upgrading scans event history and computes planner statistics for both, which can
  take minutes on a large database; later startups reuse them. Milestone indexes stay usable
  whatever SQLite's `case_sensitive_like` setting is.
- Each SQLite pool connection uses a 16 MiB page-cache target and memory-backed temporary tables,
  and the pool defaults to `synchronous=FULL`. `SBA_SQLITE_SYNCHRONOUS=NORMAL` reduces syncs in WAL
  mode at the cost of possibly losing recent acknowledged writes on power loss or an OS crash.
- Project alias graphs are cached as an immutable snapshot. A database revision
  (`project_alias_state`) serializes alias changes across the server and CLI, readers reload at
  least every 30 seconds of active reads, and ingest retries filesystem discovery for an unmapped
  working directory after 30 seconds.
- The capture hooks store a `PostToolUse` result once, in `toolOutput`; the event `text` holds only
  a separate prompt or status message. Hook-supplied `duration_ms`, `prompt_id` and `tool_use_id`
  travel in metadata. Antigravity `result` and `error` fields (explicit nulls included) are kept
  in the output object, normalized Antigravity source and tool names are recognized, and session
  transcripts recover historical Antigravity output, timing and IDs with stored numeric precision
  and blank output intact. SQLite feed search covers the first 6,000 characters of structured tool
  output.
- Recall telemetry accepts `sidebar` as a client, and redaction tests cover the canonical hook
  result and residual metadata.
- The agent integration guide links a worked handoff example and the session tools. Docs, UI test
  data and fixtures use generic example names, and leftovers of the retired judge feature are
  removed.

## [0.3.0] - 2026-11-21

- Added per-project broadcasts: a mutable live set of `hazard`, `invariant`, and `tentacle` notices
  per project (`project_broadcasts` table), with MCP `setBroadcast` / `clearBroadcast` /
  `listBroadcasts`, REST under `/api/broadcasts`, a stale-tentacle sweep across projects
  (`staleOnly`), and a bounded `broadcasts` digest (8 items, 1,500 characters) in `recallContext`
  and `/api/recall` when recall resolves to a project.
- Packaged artifact and MCP server names moved from `sba-agentic` to `black-box` (`black-box-0.3.0.jar`);
  existing client aliases, default SQLite filename (`sba-agentic.db`), Elasticsearch index, and `SBA_*`
  environment variables remain backward-compatible.
- Removed the unused Jev and Cortex judgment integration (`judgment` module, `docs/cortex.md`, and
  Jev menubar trace helpers).
- Added the zero-egress `offline` Spring profile (`--spring.profiles.active=offline`), unified
  `./scripts/blackbox` CLI wrapper (`start`, `status`, `demo`, `init`, `export-adr`), bundled
  portable agent skill (`skills/black-box/SKILL.md`), and Recall UI **Copy ADR** action.
- Added a scripted live demo (`scripts/live-demo.sh`, `docs/live-demo.md`) and hardened all demo
  launchers (`scripts/demo/recorder-jar.sh`) to resolve the project-version JAR without touching an
  installed service's JAR.
- Added custom Black Box app icons and `manifest.webmanifest`, plus `GET /api/diagnostics/continuity`
  and redacted `GET /api/export/braid-graph` (JSON/Mermaid; see `docs/continuity-diagnostics.md`).
- `GET /api/diagnostics/storage` reports storage health read-only: SQLite file, WAL and SHM sizes and
  `PRAGMA` readings, per-table row counts, FTS and embedding/vector index parity, per-channel
  redaction counters, and structural checks of the nightly backup manifests (sealed envelope,
  archive presence and size, optional SHA-256). Responses carry no secret, path, hash or MAC, and
  the service never reads the backup passphrase. See `docs/storage-diagnostics.md`.
- An offline recall quality benchmark (`scripts/recall-benchmark.sh`, also run by `mvn test`) seeds
  a synthetic multi-project corpus and scores recall, compact search and braid discovery with
  precision@k, MRR, NDCG@10 and latency percentiles, with no Elasticsearch, model or network call.
  See `docs/recall-benchmark.md`.
- Black Box masks the exact values of its own configured credentials (any credential-named
  environment variable or property it was started with) at every redaction entry point, whatever
  shape displays them: capture, saved melds and braids, the text sent to summary and meld backends,
  their answers, and export. Encoded forms (JSON, URL, XML, Base64) are covered, weak or common
  values are skipped, and it works independently of `SBA_REDACT_ENABLED`; switch it off with
  `SBA_MASK_CONFIGURED_SECRETS=false`. A direct meld preview's answer is now redacted before it is
  returned.
- Configured-secret masking also catches a value embedded inside a longer Base64 stream, such as a
  registry `auth` of `user:value` or `echo value | base64` with its trailing newline, at every byte
  alignment. Previously only a Base64 stream holding exactly the value was masked. New stress tests
  cover adversarial regex input at the full scan budget, throughput, concurrency, idempotence, and
  deep nesting.
- The nightly backup encrypts the Black Box database and an optional second SQLite database. `scripts/storage/blackbox_offsite_backup.py` takes a WAL-safe snapshot, runs
  `PRAGMA integrity_check`, records per-table row counts and SHA-256 hashes in an authenticated
  manifest, and restores the offsite copy into a scratch directory to verify it. A set that fails
  its restore test is withdrawn, an incomplete set left by a killed run never counts toward
  retention, SIGTERM still cleans up the plaintext staging copy, stamps are UTC, and one run holds a
  lock on the local directory. The job needs a passphrase file before its first run; see
  `docs/database-recovery.md`.
- Session finalization promotes a session's latest recorded Handoff directly as its summary
  (`summary_source = handoff`) without calling a summary model; sessions without a Handoff continue
  through the configured summary backend.
- Hot-path query, stream, hook, and bundle optimizations with reproducible notes under
  `docs/performance/`: indexed conversation-match lookup during transcript merges, batched
  lightweight session metadata reads for lineage views, timestamp-indexed bounds on recent dashboard
  activity reads, lazy SSE payload construction when no stream subscribers match, single-pass `jq`
  hook identity parsing, on-demand frontend route chunks, and eliminated duplicate command-palette
  and project-story fetches.
- Activity adds a **Project Windows** card view showing one live-updating window per active project
  with shared filter dimming and direct event navigation, and expanding a prompt in **My Turns**
  mode reveals the assistant and tool turns that followed it.
- Claude `Stop` hook captures preserve assistant turn text cleanly across full-text search and
  transcript merges, and `scripts/storage/nightly-drive-backup.sh` wraps single-step live SQLite
  snapshots with an optional failure notification.
- Redaction recognizes credentials in displayed and written service configuration before storage
  and export. Covered: `=>` pairs from `plutil -p` (also with `=\u003e`), including
  `{length = …, bytes = 0x…}` data values and quoted values that hold unescaped quotes, and from
  `launchctl print`, where a name that starts its line is a pair in any letter case
  (`JevApiKey => …`) and its value is removed to the end of the line, also behind `cat -n`,
  `grep -n` or `rg` gutters, quote marks, Markdown headings or list markers, with quotes, backslashes
  or a leading `$` in it, and across the later lines of a value that holds line breaks; property-list
  `<string>`, `<data>`, `<integer>` and `<real>` values under a secret `<key>`, raw or JSON-escaped,
  behind `cat -n` numbers, `grep`/`rg` line-number and path gutters, diff markers or XML comments,
  both lines of a changed value in a diff, and a key and value split across the lines of an Edit
  tool's `structuredPatch`; the argument of a flag that ends with a credential word (`--api-key`,
  `--db-password`), on a command line, in a quoted argument list or plist array, or on the line after
  it in `launchctl print` and PlistBuddy output, while help output and manual pages in the layouts
  it recognizes, and prose that puts one of a fixed list of words after such a flag, keep their
  text; `launchctl setenv`, PlistBuddy `Set`/`Add`, `plutil -replace`/`-insert`, `defaults write`
  and `security add-generic-password -w`;
  `PlistBuddy -c Print` lines for environment-style names (`SBA_DB_PASSWORD = …`); JSON-encoded tool
  results up to four encoding levels, where each displayed line keeps its own encoding level, so an
  escaped line break ends a value but a quote or backslash inside it does not; a credential word
  anywhere in a name of up to 256 characters in a text assignment (`=`, `:` or `=>`, as in
  `SPRING_DATASOURCE_HIKARI_DATA_SOURCE_PROPERTIES_PASSWORD=…`), where at most 40 characters could
  precede it before, of up to 128 in a property-list `<key>` and in the name that
  `launchctl setenv`, PlistBuddy `Set`/`Add` or `defaults write` writes, and in a flag of up to
  130; the names `passphrase` and `private_key` everywhere, and `credential` and environment-style
  `_KEY` names such as `STRIPE_KEY` in configuration forms; a
  bare value now ends before the quote that closes the JSON string holding it, which it used to
  swallow (`{"cmd": "… --api-key …"}` stays valid JSON); HTML-safe and unicode-escaped markup,
  scanned again after decoding without undoing what the first scan replaced; characters glued to a
  quoted value; and the bare `apikey_<hex>` key shape where a token starts, and with at least 32
  hexadecimal digits wherever it starts, as after a binary property list's length byte. Previously
  such values reached event text, tool output, metadata, the full-text index and Elasticsearch in
  plain text.
  Durable capture's local sanitizer no longer splits `=>` into `=` and a value `>`, which hid the
  pair from these rules: `=>` pairs reach the server whole, and a queued row holds them until
  delivery. Token counts such as `max_tokens: 4096` in text are no longer redacted, and
  `token => token.trim()` lambdas are kept. Not covered: a credential shown without its name, an
  unquoted `NAME=value` or YAML value after its first space, an assignment whose value starts
  another credential shape, whatever the length of its name (`SBA_DB_PASSWORD=--db-password …`,
  `SBA_API_TOKEN:--api-key …`, `SBA_API_TOKEN=""Bearer …`, `SBA_API_TOKEN=apiKey: …`), a lowercase
  `name => value` inline in prose or behind an unrecognized gutter, timestamp or ANSI color codes, a
  `_KEY` name assigned a `$NAME` reference with `=` (an `env` listing), PlistBuddy Print and
  `defaults read` lines for `_KEY` names (and lowercase names after the value's first word), quoted
  dotted names (`"sba.judge.password"`), mixed-case names that end with `key` without a credential
  word (`JevKey`), names in code subscripts (`os.environ["SBA_X_TOKEN"] = …`), a list or object
  written in text after its first delimiter, an unquoted list element after a flag
  (`defaults read`), the `;`-separated `launchctl list` arguments, `defaults write … -dict-add`,
  Markdown restatements (`` `NAME` => `value` ``, table rows), a `launchctl print` value after its
  leading quoted part, the rest of a `plutil -p` line whose value's first quoted part is an AWS
  access key ID (`"AKIA…" …"`), property-list values on the `<` lines of normal-format `diff` output
  or split by merge-conflict markers, single-dash flags, `--secret-key`-style flags, arguments that
  start with `-` or follow a shell continuation, YAML block-sequence arguments (`- --api-key` and
  then `- …`, as in Kubernetes `args` and Docker Compose `command` lists), and an argument laid out
  like help output or prose: a word that could start a sentence followed by more words in a column
  after the flag (`--password   letmein   for the demo`), a metavar-shaped word before a description
  column or in a `[--flag …]` synopsis (`--api-key ABCDEFQWERTY   set for the demo`), a
  description-like line indented deeper than its flag, or one of the listed prose words
  (`--password value`); and other formats: a private key block without its END line
  (`head -4 tls.key`), Maven `<password>` elements, .NET `<add key="DbPassword" value="…" />`,
  `aws configure set`, `gh secret set --body`, Makefile `:=` and `?=` assignments, `.netrc`
  passwords, passwords in URLs, em-dash flags (`—password …`) and the credential after an
  `Authorization: Basic` or `Token` scheme word; see
  [docs/operations.md](docs/operations.md#configuration). Code that assigns to these names, such as
  `passphrase: cert.passphrase` or `SECRET_KEY = os.environ.get(…)` at the start of a line, loses
  the value, and so do a documentation placeholder after a credential flag, a synopsis metavar that
  holds `=` (`[--api-key PROVIDER=KEY]`), the type of an AWS CLI option entry
  (`--password (string)`), and any word that prose puts after such a flag other than a listed word
  standing alone (`the --api-key parameter`, `--api-key and/or --token`). Capture work still grows
  with size, and dense near misses that hold an escaped markup character cost about twice what they
  did before, so a crafted capture of about 20 MB can take longer than the default hook's 3-second
  `curl` limit; the hook then gives up without failing the agent's turn and the server still stores
  the event, while durable capture drops any capture over 1 MiB of hook input. Existing captures are
  not rewritten; rotate any credential an agent displayed before this change.
- Session summaries and direct meld previews pass stored text through the built-in credential rules
  before the summary backend receives it. Text stored before a redaction rule recognized its
  credential was sent as stored, by default to the external Codex wrapper; now each piece is
  redacted first, without export's whole-leaf fallback, so text holding no recognized credential
  (a `"max_tokens": 4096` member, a later session in a meld) still reaches the backend. A stored tool
  input or output is redacted string by string, as ingestion stored it, so one that holds no
  recognized credential reaches the backend exactly as stored, while a flag's argument in the next
  list element and a private key split across list elements are still replaced. Any other credential
  that ingestion kept reaches the backend as stored, such as one that spans two JSON strings or a
  shell line continuation (`["password:", "…"]`, `security add-generic-password … \` and then `-w …`
  on the next line) or one next to a literal `\n` (`--token "…\n`, `"AUTHORIZATION"=>\n…`). Like any
  stored text, it is read up to the 50,000-character scan budget, each member, value, array and
  object counting as at least one character, so JSON made of empty values is cut too: a longer one
  is cut between its members or elements, with one `…[truncated]` marker, and stays valid JSON, and
  a meld preview reads it the same way only as far as its bundle shows (900 characters). A clipped
  stored text keeps one truncation marker. The summary and title the backend returns are redacted
  before they are stored. A summary redacts up to 2,000 events before it calls the backend, so its
  cost grows with the number of events.
- Shutdown no longer waits for stream clients. An open `/api/stream` subscription or MCP listening
  stream (`GET /mcp`) used to hold Spring Boot's graceful shutdown for its full 30-second phase
  timeout, so a launchd restart, which sends SIGKILL after 5 seconds, ended in a kill that dropped
  queued summaries and post-commit fan-out such as Elasticsearch indexing. Both kinds of stream now
  end cleanly as shutdown begins (an MCP listening stream resumed with `Last-Event-ID`, which the
  MCP SDK cannot replay, still waits for the 2-second cap); an `/api/stream` request that arrives
  during shutdown ends after its opening frames, and new MCP requests get 503. Clients reconnect
  with `Last-Event-ID` and resume after their last event. Graceful shutdown then waits only for
  in-flight requests, and each shutdown phase is capped at 2 seconds
  (`spring.lifecycle.timeout-per-shutdown-phase`), before browsers reconnect. Background summaries
  get 1 second to finish and judgments 0.5 seconds; unfinished summaries are named in a warning so
  `summarize-missing` can backfill them. A summary command that is interrupted or times out now also
  stops the programs it started, so a summarizer's agent CLI no longer outlives the server. With
  both kinds of stream attached and a summary running, SIGTERM to exit took 32.1 s before this
  change and about 1.1 s after.
- The capture hook no longer silently drops large events. It passed each payload to `jq` as process
  arguments, about three copies for a tool event, and argv shares `ARG_MAX` (1 MiB on macOS) with the
  environment. On macOS, tool events from about 350 KB, and prompts or non-JSON input from about
  530 KB, failed with `Argument list too long`, and nothing was recorded; Linux refuses any single
  argument over 128 KiB. The hook now streams payload and text to `jq` on stdin and sends the whole
  event; the recorder applies its own text limits.
  Only a payload or text over 20,000,000 bytes is clipped first, to the recorder's 50,000-unit
  scalar budget, because the recorder rejects a JSON string over 20,000,000 UTF-16 units. With jq
  1.6 or later, smaller events are sent byte for byte as before. Large non-JSON input no longer
  makes the hook print a broken-pipe error when it runs with SIGPIPE ignored, as on CI runners.
- The SQLite snapshot in `scripts/storage/blackbox_backup.py` works while the service is running.
  It copied 256 pages per step, and every commit by another connection restarted the copy from the
  first page, so against the live service it never finished and failed with
  `sqlite_backup_timeout` after five minutes. It now copies the whole database in one step under
  one read snapshot. In WAL mode the service keeps committing meanwhile, and its `-wal` file grows
  until the copy ends. The five-minute limit now applies only while waiting for a busy or locked
  source; see [docs/database-recovery.md](docs/database-recovery.md).
- Saved meld and braid reads no longer lock up the connection pool. Each read resolved its project
  and loaded its source sessions with a query per row while the row query still held its pooled
  connection, so four concurrent braid lists could take all four SQLite connections and wait on
  each other; requests, captures included, then stalled for 30 seconds or more, and most failed
  with a 500. Meld by ID, the unassigned braid list, project melds, timeline and graph, and
  `findBraids` now map their rows first and load sources in batched queries, one connection at a
  time, on both backends.
- SQLite read-write transactions begin `IMMEDIATE`. A save that reads before it writes, such as a
  saved braid or meld, now waits up to the 5-second `busy_timeout` for a concurrent capture or
  summary instead of failing at once with `SQLITE_BUSY`. Read-only transactions stay deferred, and
  PostgreSQL is unchanged. Because a read-write transaction now holds the writer lock from its
  begin, [docs/architecture.md](docs/architecture.md) lists what code inside one must not do.
- Prompts from the record: `GET /api/continuations` builds up to three deterministic starting
  prompts from one project's recorded handoffs and current decisions (exact project and alias
  scope, replaced decisions excluded, trajectory frontier, stale and future-dated labels, explicit
  Evidence caveats, fenced captured text, 6,000-character budget). Recall gains a **Prompts from
  the record** panel with Inspect and Copy prompt. No model is involved and nothing is stored.
- Optional continuation restatement, off by default: `POST /api/continuations/synthesize` asks a
  loopback local model (`SBA_CONTINUATION_SYNTHESIS_ENABLED`) to restate one prompt with `[E#]`
  evidence handles and redacted, fenced input, validates the whole reply, and returns
  `synthesized: null` with a fixed reason on any failure. The deterministic prompt never changes.
- Stream query composition: completion follows the caret, including negated, quoted and
  comma-listed tokens. It offers recorded values for facets, labelled with where they came from
  (counts appear only when they describe the query being composed), and grammar values for time
  operators. Tab accepts and keeps a value typed in full, field names complete, and session
  suggestions show titles. Submitted queries explain what was searched as text, and empty results
  offer one-click fixes. The "Prompts today" view now includes `is:all`. With a pinned project,
  the URL normalization no longer re-serializes the query: it only removes positive
  `project:`/`cwd:` includes, with a note naming each one it removed, and it replaces the history
  entry, so Back is not trapped. An unclosed quote no longer keeps the URL changing or swallows
  the project scope, and a trailing bare `NOT` no longer negates that scope.
- Optional macOS menu-bar quick recall helper (`macos/BlackBoxRecall`) with its build, install and
  hermetic test scripts. See
  [docs/macos-quick-recall.md](docs/macos-quick-recall.md).
- Frontend lint and formatting: ESLint 10 (typescript-eslint, eslint-plugin-solid) and Prettier 3
  with `npm run lint`, `format`, `format:check`, and `check`; enforced in CI and `scripts/verify.sh`,
  with an opt-in pre-commit hook and a one-time mechanical reformat of `frontend/`.

## [0.2.0] - 2026-09-20

Everything since 0.1.0, grouped by the era it landed in (see [docs/evolution.md](docs/evolution.md)).

- SolidJS UI rewrite with a global Activity stream as the front door: keyset-paged feed, faceted
  filters with query-scoped counts, SQLite FTS5 free-text search, a shared query grammar, saved views.
- Coordination: frozen specs, exact-lane queues, atomic claims, validated lifecycle, and completion
  Handoffs; REST mirrors the seven coordination operations.
- Optional board-driven runner process with FULL_AUTO and SDLC modes; fail-closed on unknown repos,
  red checks, missing approvals, or missing credentials.
- Feature-first modular monolith with ArchUnit and Spring Modulith enforced boundaries, proved by
  frozen REST, MCP, and SQLite contract fixtures; subagent lineage in Browse.
- Semantic recall over structured intent (Decisions, Handoffs, Observations) with optional sqlite-vec
  acceleration, true cosine scores, a measured 0.61 relevance floor, and lexical fallback.
- Logical Projects with a trajectory graph: burst epochs, ranked next steps from captured records,
  ghost Projections via `captureProjection`, rejected alternatives as stubs.
- Bounded `SessionStart` recall hook for Claude Code and Codex; complete session transcripts.
- Catalog-bound open-in-editor and reveal-in-Finder actions with server-side path validation.
- Optional PostgreSQL profile, optional authentication boundary, evidence-to-Linear prototype, and a
  documented single-owner managed AWS prototype (retired; no hosted service is included).
- Recall telemetry that separates semantic attempted, completed, contributed, and returned.
- Recoverable, opt-in hook outbox with replay-safe capture; unfinished runner work is preserved,
  and local deployment uses immutable artifacts with readiness checks and binary recovery.
- Recall windows of 90 and 180 days, with accessible contextual help and practical search examples.
- Offline lifecycle rehearsal and reproducible memory evaluation tools with published limits;
  the measurements do not establish a general productivity benefit.
- Opt-in Spotless/Palantir Java formatting setup; existing application sources are not reformatted.
- Docs and tooling: README rewrite around the capture, handoff, recall loop; new agent integration,
  operations, runner, evolution, and futures guides; `scripts/verify.sh` with an optional pre-push
  hook; CI on pull requests, main pushes, and manual dispatch. Release artifacts include SHA-256
  checksums and version-matched release notes.

See [release notes and upgrade guidance](docs/releases/v0.2.0.md). This remains a pre-1.0 release;
API and database compatibility are not covered by a long-term stability promise.

## [0.1.0] - 2026-06-10

- Structured decision and handoff capture with recall over MCP (Streamable HTTP) and REST.
- Raw session event recording via opt-in hook bridge for Claude Code and Codex.
- SQLite source of truth with WAL.
- Session summaries via local OpenAI-compatible model by default, or external CLI backend when opted in.
- Secret redaction on ingest, on by default.
- Web UI with Sessions and Recall workspaces; ASK is shown only when its optional index is configured.
- Optional Elasticsearch secondary index.
- Obsidian and markdown summary export, opt-in.
- CLI commands for doctor, ingest, search, sessions, and summarize.
- Localhost-only bind by default.
- CI and tagged releases.
