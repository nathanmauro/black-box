# Connect an agent

Recall is on demand by design: an agent asks for prior context when it is useful, rather than being
handed history at every session start. The `SessionStart` hook below is an optional way to request a
small packet automatically; connecting MCP does not enable it.

Black Box exposes MCP over Streamable HTTP at `http://localhost:8766/mcp`.

Codex:

```bash
codex mcp add black-box --url http://localhost:8766/mcp
codex mcp list
```

Claude Code:

```bash
claude mcp add --transport http --scope user black-box http://localhost:8766/mcp
claude mcp list
```

Restart the client if the tools do not appear. Existing client setups registered under the
historical `sba-agentic` alias keep working. The source wrapper `./scripts/blackbox init` prints
the registration commands for your endpoint and previews hook and skill files. The wrapper uses
its own checkout for hooks and the project skill even if you invoke it from another directory.
You can override that path with `--repo-root=/path/to/black-box`.

In a current source build, `java -jar <jar> init --dry-run` prints its JSON plan without opening
a database or contacting a provider. The MCP registration commands in the report are for you to run.
When invoking the JAR directly, pass `--repo-root=/path/to/black-box` to locate the checkout's
`scripts/hooks/`. That checkout is also the destination for the project skill. A standalone JAR
without these scripts reports `skipped_missing_hooks` and leaves the affected client configs alone.
Use `--apply` to write available targets. If a client file has duplicate JSON keys, trailing
content, or an incompatible hook layout, the plan reports `skipped_invalid_json` and leaves that
file untouched. Setup writes each changed file privately and replaces it atomically. An interrupted
run can finish one client before the other. Check both clients in the report and rerun as needed.

Setup prints the server URL and writes it into the project skill. Use an HTTP or HTTPS base URL
without credentials, query parameters or a fragment. Keep secrets out of URL paths too.

When using a different local port, preview `init --url=http://127.0.0.1:8797` and repeat with
`--apply`. Generated hook commands set `SBA_AGENTIC_URL` themselves. Running setup again updates
the address in standard registrations from the same checkout. Check customized commands and
registrations from older checkout paths yourself. Automatic hooks accept HTTP on `localhost`,
a dotted decimal address in `127.0.0.0/8` or IPv6 loopback `[::1]` with an explicit port. Use a numeric address for durable capture.
Other MCP URLs report `skipped_hook_url` and leave existing hooks in place. Check those hooks before
switching servers, since they can still send events to the previous recorder.

### Memory tools

The default server advertises all 17 tools below. To give clients a smaller discovery
response, set `SBA_MCP_COMPACT_CATALOG=true` on the Black Box server and reconnect clients
after the server starts. Every client of that process sees the following nine tools.

- `captureDecision`, `captureHandoff`, `captureObservation`
- `setBroadcast`, `clearBroadcast`, `listBroadcasts`
- `recallContext` (including exact-ID fetch), `recentSessions`, `searchContext`

Calls to omitted MCP names return an unknown-tool error. Existing HTTP routes continue to
serve their respective captures and queries, including `POST /api/ideas`.

In a packaged server probe, the complete `tools/list` JSON-RPC response measured 19,883
UTF-8 bytes and 4,324 o200k_base tokens with the full catalog, and 11,731 bytes and 2,535
tokens with the compact catalog. The nine retained tools advertised identical descriptors
in both responses. Client-specific prompt wrappers and caching affect actual model input.

| Tool                 | Purpose                                                                                                                 |
| -------------------- | ----------------------------------------------------------------------------------------------------------------------- |
| `captureDecision`    | Preserve a choice, rationale, rejected alternatives, confidence, and open loops                                         |
| `captureHandoff`     | Leave context, open loops, and one next action; each earlier open loop is kept, closed by id, or set aside              |
| `unaccountedLoops`   | List the loops no handoff has closed, across sessions and projects: open, set aside, or expired, oldest first           |
| `captureObservation` | Record a concise fact or note                                                                                           |
| `captureProjection`  | Capture one to five plausible future paths for the project graph                                                        |
| `captureIdea`        | Capture an idea someone proposed that is not being acted on now (a human's aside or an agent's suggestion)              |
| `captureEvidence`    | Capture a verifiable fact with provenance and optional support or refute links                                          |
| `recallIdea`         | Return an idea with supporting and refuting Evidence across revisions                                                   |
| `setBroadcast`       | Add or refresh a keyed hazard, invariant or tentacle. Each project has seven open tentacle slots.                       |
| `clearBroadcast`     | Subtract a broadcast once its condition ends; idempotent, keeps history                                                 |
| `listBroadcasts`     | List a project's broadcasts, or stale tentacles across every project with `allProjects` and `staleOnly`                 |
| `recallContext`      | Recall Decisions, Handoffs, Observations, Ideas, and Evidence lexically or semantically; Projections are lexical-only   |
| `searchContext`      | Bounded discovery excerpts, filter diagnostics, provenance and source references                                        |
| `findBraids`         | Bounded discovery and exact lookup of saved braid artifacts across assigned and unassigned projects                     |
| `searchSessions`     | Legacy raw diagnostic search; row limits do not bound payload size. `humanOnly=true` matches only the human's own turns |
| `recentSessions`     | List recent agent sessions, each with `firstHumanTurn`. `humanOnly=true` keeps only sessions that contain a human turn  |
| `localModelStatus`   | Inspect the optional local model backend                                                                                |

Capture tools require nonblank `source` and `clientSessionId`. Decisions also require `decision`,
Handoffs require `contextSummary`, Observations require `text`, Projections require at least one
path with a title, Ideas require `title`, `oneLiner`, and `origin`, and Evidence requires
`claim` and `sourceRef`. Missing, null, or blank required fields return an MCP tool error naming the field and do not write an event. Correct the
named field before retrying. Optional handoff fields such as recipient, open loops, and next action
retain their existing behavior; see [Open loops keep their ids](#open-loops-keep-their-ids) for how a
new handoff treats the loops its predecessor left.

Decision confidence and confidence on retained Projection paths are optional. A supplied value must
be finite and between `0.0` and `1.0`, inclusive; omission and `null` remain valid. Both REST and MCP
reject invalid confidence before creating an event or session, naming `confidence` or the original
input path such as `paths[2].confidence`. Decision replacements follow the same rule. Projection
filtering/capping is unchanged: null/untitled entries are discarded, MCP retains the first five
titled paths, and REST still rejects a list longer than five. Discarded paths add no confidence
validation requirement.

A successful capture acknowledgement identifies the event committed to the canonical database.
Failures while publishing optional downstream notifications are logged without turning that commit
into an HTTP or MCP tool error. Terminal captures attempt their session-stop notification even if
publishing the event notification fails. Validation and database failures still return errors.

Structured capture endpoints and MCP capture tools remain append-only: a genuinely lost network
response does not make a retry safe, and repeating the request can create another event. Clients
that need receipt-based retries can use `POST /api/events/idempotent` with a stable `captureId` and
unchanged event body; see [Idempotent event capture](idempotent-capture.md).

### Saved braid discovery

`findBraids` searches persisted saved braid artifacts across project-owned and unassigned storage.
It excludes ordinary melds and fallback captured `Braid` events. With no selectors it returns recent
artifacts, ordered by precise save-time `createdAt` then artifact ID, both descending. Optional
`query` is a literal case-sensitive title/body substring, trimmed and nonblank, at most 1024 UTF-16
units; `%`, `_`, quotes and valid Unicode are literal. For portable database behavior, selectors
reject U+0000 and isolated UTF-16 surrogates before querying; decoded cursor IDs also reject U+0000.
Optional `sessionId` is exact **internal Black Box session** membership, AND with query; it is not a
client-session alias. Historical orphan membership
can still match. Filters apply before the result limit.

Use `id` for one exact saved braid; it cannot be combined with query, sessionId or before. Missing
IDs and ordinary meld IDs return `status: "not_found"`. Limit defaults to 10 and must be 1–20.
The response includes artifactId, artifactKind=braid, sourceType=saved_meld, explicit project/unassigned
ownership with nullable projectKey/canonicalKey, caller-declared provider/model and ordered source
references. These artifact IDs are not event
citations. Opaque metadata, members and evidence IDs are omitted. `detailPath` addresses the existing
REST artifact; discovery does not change storage or the unassigned REST API.

Source provenance is labeled `save_snapshot`, `current_session` for legacy joined data, or
`unavailable` for missing historical sources. `ownership` remains project/unassigned independently
of exported path text. Built-in export redaction applies to title, body, ownership paths, provider,
model and provenance strings even when ingestion redaction is disabled. `transformed` means the
export redactor changed text through known-secret redaction or its scalar scan limit. The encoded
projectKey is null when the corresponding path was transformed or clipped, so it cannot disclose
the original path. Internal artifact/session IDs and detail paths remain exact.

`maxBytes` defaults to 24000 and must be 2048–64000: it bounds the exact serialized application JSON
in MCP's text result, measured in UTF-8 bytes. MCP framing adds bytes. `titleTruncated`,
`bodyTruncated`, `provenanceTruncated` and per-source `truncated` describe **additional output-budget
clipping**; `textComplete: false` also covers the export redactor's transformations/scan limit.
A false budget-truncation flag alone does not establish verbatim completeness. `textComplete` only
describes this export, not completeness of the original evidence. The body may already
have been limited when the artifact was originally saved. Clipping respects Unicode code points.

Body clipping is attempted first to preserve title, ownership and provenance. If that envelope itself
does not fit, other free text is clipped as well. A tight budget can return a `referenceOnly` hit,
retaining ordered internal IDs and provenance basis.
If even the first artifact's identity/reference envelope cannot fit, `budget_exceeded` returns no
items or continuation; increase maxBytes rather than assuming absence. Invalid options/cursors
return bounded `invalid_request` diagnostics. For an invalid requested byte budget, the error response
reports an applied `maxBytes: 2048`; this does not accept the invalid request. Top-level `truncated`
indicates output-budget clipping or a reference-only hit, not ordinary next-page availability.
Follow `nextBefore` using the same normalized query and exact session filter; changing filters is rejected, while limit/budget may change. Continuation
always anchors the last returned artifact, including budget-limited pages. Exact-ID mode never
returns a next cursor. Newer concurrent saves require a first-page refresh; this is not snapshot
isolation, semantic recall, a model call or a restricted-gateway tool.

### Projection evidence

Explicit `kinds=projection` on REST recall or `kinds: ["projection"]` on MCP recall returns the
canonical rendered Projection text in `body`: its plausible futures, path descriptions and
confidences, and shared basis. `headline` and `confidence` retain their historical meaning as the
first listed path's title and confidence. They do not identify a chosen decision or an aggregate
confidence across futures; read `body` for the alternatives and conditions.

`body` preserves stored text after capture redaction and length limits. An oversized capture can
already end in `[truncated]` while its event metadata retains fuller `paths` and `basis`; use
`GET /api/events/{eventId}` for that canonical evidence. MCP can additionally shorten `body` under
`maxChars`, with a visible omission suffix and result-level `truncated: true`. That result flag
reports recall presentation limits, not whether ingest previously capped the text. The source
`eventId`, `sessionId`, and `observedAt` remain available when MCP clips a body.

Projections remain lexical-only and excluded from default Decisions/Handoffs recall. Select
**Projection** in the Recall page to inspect recorded paths, or open a link with
`kinds=projection&run=1`. The reader and copied context label them as possibilities. The card does
not show the legacy first-path confidence as an overall score; each path's declared confidence
remains in the body. Older responses without a body link to the source capture for full evidence.

### Evidence and project lanes

`Evidence` records one verifiable fact with provenance. Capture it using `captureEvidence` or
`POST /api/evidence`: provide a one-sentence `claim` and a `sourceRef` such as a session id,
`path:line`, URL, or command. Optional `excerpt` holds verbatim proof, `outputDigest` holds at most
200 characters, and `observedAt` accepts an ISO-8601 instant or offset date-time and is stored as
an instant without changing the capture time. Nonblank excerpt indentation and trailing newlines
are preserved before normal capture redaction and length limits. `capturedBy` defaults to the capture source in the
read view. `notes` holds optional markdown.

`supports` and `refutes` link to `idea:<ideaKey>` or `event:<eventId>`. A bare 8–36 character
hex-and-dash event id or prefix becomes an `event:` reference. Prefixes are case-insensitive;
event ids are stored in lowercase while idea keys retain their case. References are trimmed and
deduplicated within each list. Each list accepts at most 50 entries,
and the same reference cannot be in both lists. A target need not exist yet.

Ideas and Evidence accept a `project` home lane and up to 20 `alsoIn` entries of
`{project, score}`. Each secondary project must be distinct from the home lane and from other
entries, ignoring case and surrounding spaces; scores must be finite and between 0 and 1. When
`project` is omitted, `repo` is the home lane for this check. Empty `alsoIn`, `supports`, and
`refutes` lists are treated as absent. Read views use `repo` as the home lane when `project` was
omitted, and remove any older secondary lane that becomes the home lane. Idea lanes survive a
status-only re-capture.

`GET /api/evidence` returns `{items, count}` newest first. Filter with `target` (a typed reference),
`project` or `repo` (resolved project scope), `q` (all terms, including event text), and `limit`
(default 100, max 500). A blank `target` is ignored.
`GET /api/ideas/detail?ideaKey=<key>` returns `{idea, supports, refutes}`. It joins Evidence linked
to the stable idea key or to any revision's exact event id or an event id prefix of at least eight
characters. `recallIdea(ideaKey)` returns the same detail over MCP. Unknown keys return a typed
404 `request_failed` envelope from REST and a tool error over MCP.

`recallContext` and `/api/recall` include Evidence when `kinds` includes `evidence`; the headline
is its claim and the rationale is its excerpt. Its `body` contains the canonical rendered text,
including provenance, typed references, observation time and notes when those fit within capture
limits. Evidence is also indexed for semantic recall. MCP may further clip the body under `maxChars`
while retaining the event/session/time anchor and reporting `truncated: true`. Capture-time limits
are separate: stored text may already end in `[truncated]`; fetch the event for its stored metadata.

Evidence is opt-in in Recall; default kinds remain Decisions/Handoffs. Browse classifies it as a
memory event, revealed by the existing memory toggle or an exact source link. Stream's existing
kind facet includes Evidence. There is no dedicated Evidence or project-lane view.

The Ideas and Evidence lists match `project` against the repository, home lane and secondary
`alsoIn` lanes, including aliases. Use `repo` to match just the repository. Continuation evidence
uses the same project matching as the Evidence list.

The ChatGPT gateway accepts text-only `kind=evidence` through its existing generic event capture,
with transport provenance. It does not infer structured `sourceRef`, excerpt, or supports/refutes
from prose. Use dedicated REST/MCP Evidence capture for those fields; generic captures retain their
full stored text in recall `body`.

### Ideas

An `Idea` records something someone proposed that nobody is acting on now: the human's aside or an
agent's suggestion that would otherwise vanish into a transcript. Capture it with `captureIdea` or
`POST /api/ideas`.

- `origin` is `human-aside`, `agent-proposed`, or `joint`; a legacy historical value, `nathan-aside`, is
  still accepted and stored as `human-aside`. `status` is `untouched` (default), `partially-built`, `built-unused`,
  `superseded`, or `tracked`. `legs` (how much the idea has going for it) is an integer 0–10. Any
  other value is rejected with a message listing the allowed ones.
- A nonblank `quote` preserves indentation, surrounding spaces and trailing newlines in stored
  metadata and its rendered quotation, subject to the existing redaction and capture-length limits.
  Omitted, null, empty and whitespace-only quotes are absent on the new event; the collapsed
  listing and Idea detail inherit the newest earlier nonblank quote. A new nonblank quote replaces
  that view's value without changing older events. Previously stripped whitespace is not recoverable
  from stored records.
- Captures are append-only. To change an idea's status, capture it again with the same `ideaKey`.
  The default key is a slug of the repo's last path segment plus the title (for example
  `sba-agentic-evidence-capture-kind`). Clones that share a directory name key the same way. A
  worktree or clone under a different directory name gets a different key, so pass an explicit
  `ideaKey` when an idea is captured from more than one checkout. A re-capture only needs the
  required fields: optional fields it omits keep their earlier values in the listing.
  Project attribution uses the newest revision with a nonblank captured `repo` or legacy session
  cwd, preferring captured `repo` within that revision. A newer explicit repo or cwd still wins;
  an unattributed revision inherits an older project without rewriting either event.
- `GET /api/ideas` returns `{items, count}`, newest first, collapsed to the latest event per
  `ideaKey`, with `revisions`, `firstCapturedAt`, and `migratedFrom`. Filters: `status` (repeatable
  or comma-separated), `origin`, `project` or `repo` (a project path, alias-aware like the stream's
  project group), `q` (all terms must appear in the idea's text fields), and `limit` (default 100,
  clamped to 1–500). `count` is the number of items returned.
- `recallContext` and `/api/recall` return ideas only when `kinds` includes `idea`; the headline is
  the title, the rationale is the one-liner, and `nextAction` is the resume step.
- `POST /api/ideas/migrate-observations` parses Observations whose text starts with `[Idea]`. It is
  a dry run by default and writes nothing; `?apply=true` captures one `Idea` per candidate (one
  session per repo, `idea-migration:<repo>`, so recall and project scoping file each idea under its
  own repo; `sourceRef` set to the observation's session, `notes` set to the original body,
  `migratedFrom` set to the observation id, and the capture time set to the observation's, so a
  newer native capture of the same `ideaKey` stays the latest state). Re-running skips observations
  already migrated, and the observations themselves are never changed.

### Human turns

Prompt hooks fire for far more than human input (background-task notifications, relayed subagent
reports, automation prompts), so Black Box classifies each prompt event when it is captured.
`HumanTurns` is the single rule set: it strips harness blocks such as `<system-reminder>` and
`<task-notification>`, unwraps typed slash commands, and rejects known automation prompt shapes.
The result is stored beside the event, never in place of it:

- Events carry `humanText` (`agent_events.human_text`): the cleaned text of a human turn, else
  `null`. The stored `text` is unchanged.
- Sessions carry `firstHumanTurn` (`agent_sessions.first_human_turn`): the earliest human turn.
  A human turn also titles its session (`TitleRank.HUMAN`), above fallback, tool, text and
  client-supplied titles but below an AI summary title.
- `humanOnly=true` (default `false`) narrows `GET /api/events`, `/api/events/facets`,
  `/api/sessions` (only sessions with a human turn), `/api/sessions/{id}/events`,
  `/api/sessions/{id}/transcript` (recorded human turns only; transcript-file messages are not
  classified) and `/api/search`. MCP
  `recentSessions` and `searchSessions` take the same `humanOnly` argument. By default
  `recentSessions` returns three IDs with title and first-human-turn excerpts. Pass
  `{"id":"<session-id>"}` to fetch one complete record or `{"detail":"full","limit":5}`
  for complete records from the listing.
- Classification is heuristic: an unrecognized automation prompt, or a short agent-written brief
  sent to a headless session, can still classify as human. Bumping `HumanTurns.VERSION`
  reclassifies stored rows on the next start. The recorder processes up to 64 prompt rows at a
  time. Event classifications, first turns, titles, and the version in `human_turn_state` commit
  together. An interrupted upgrade retries from the previous version on restart. Once the version
  is current, startup skips the scan. Semantic recall does not index human turns.

### Session transcript tool output

The direct and durable capture hooks store new `PostToolUse` results once in `toolOutput`.
The event's `text` holds a separate prompt or status message when supplied. Antigravity's
`result` and `error` are members of the output object, including explicit nulls. An independently
supplied output is retained alongside them. Hook-provided `duration_ms`, `prompt_id` and
`tool_use_id` travel in metadata. Direct capture retains replay provenance in event metadata
and remaining hook fields in `hookExtras`. Durable capture queues only projected fields.
The bridge skips both `PostToolUse` and `PostToolUseFailure` responses from Black Box's own MCP
namespaces before delivery or enqueue. It recognizes the `sba-agentic` and `black-box` server names, their underscore forms,
the Black Box context connector, and Antigravity's `call_mcp_tool` server and tool fields.
Structured captures written by those MCP tools retain their canonical events.
SQLite feed search covers the first 6,000 characters of stored structured tool output.

The [receipt storage measurement](performance/command-receipt-storage.md) compares paired
captures and SQLite growth. For new shell results, the recorder emits `metadata.commandReceipt`. Version 1 records
`sha256` and `outputBytes` over the UTF-8 JSON serialization of the redacted result. When a
sender provides a distinct status, the hashed object contains both `toolOutput` and `message`.
Results over 2,048 serialized bytes set `truncated` and keep up to 2,048 UTF-8 bytes of display
text across the output tail and separate status. A text-only sender keeps its tail in `text`.
The receipt reports `captureLimited` when an earlier scan limit marked some source unavailable.
For that receipt, the hash, byte count and tail describe the redacted material available at capture.

This policy covers Bash, Shell, exec_command, shell_command, run_command and run_terminal_command
completion and failure events, including the `functions.` spelling. Existing event rows keep
their original payloads. The optional [durable outbox](durable-capture.md) transports sanitized
events to the recorder before the recorder computes receipts. An unacknowledged queue entry can
therefore contain more than the canonical tail until delivery succeeds.

`GET /api/sessions/{id}/transcript` omits repeated event `text` when it equals the decoded
canonical `toolOutputJson` string after trimming surrounding whitespace. This projection works
for durable captures and legacy captures alike. The transcript projects historical Antigravity
results and errors and historical tool timing and IDs from `rawHook` before omitting that
envelope. The event detail endpoint continues to return the original historical row.
Distinct status text, malformed/non-string JSON outputs and truncated prefixes remain visible.
The browser already suppresses exact short duplicates separately; this API rule does not solve
ambiguous truncated-prefix duplication or require local JSONL files.

### Bounded evidence discovery

Use `recallContext` first to recover structured prior intent. For broader discovery, prefer
`searchContext` (HTTP: `GET /api/search/compact?q=...`) to raw `searchSessions`. Both compact
surfaces return the same JSON shape; they leave existing raw search, event reads and recall intact.

```json
{ "query": "backend kind:Handoff until:2026-08-18", "limit": 10, "maxBytes": 24000 }
```

MCP defaults to three hits, 2,400 bytes and 600 o200k_base tokens. HTTP defaults to ten hits
and 24,000 bytes.
Both accept a limit of 1–50 and a `maxBytes` budget of 2,048–64,000. The budget
bounds the complete serialized application JSON in UTF-8, including escaped
strings and metadata; HTTP headers and MCP framing add bytes. This differs from recall's text-field
`maxChars`. A response can contain fewer hits to fit the budget; the first excerpt is shortened
before its source reference is dropped. Invalid requests return compact diagnostics (HTTP 400;
MCP callers inspect `status`, which is not `ok`).

Each hit carries `eventId`, `sessionId`,
`clientSessionId`, `source`, `eventType`, `role`, `observedAt`, `excerpt`, `excerptTruncated`,
`backends`, `provenance`, `sourceReference`, and observer-similarity fields. Excerpts contain at
most 600 Unicode code points. They are captured text, not generated summaries; a match may be in
metadata absent from the excerpt. Full metadata, tool JSON and raw hooks are not returned.
The local projection does not fetch/decode those payload fields.

On SQLite, once the full-text index has caught up, free-text terms in `searchContext`,
`searchSessions` and `GET /api/search` match the way the Stream does: each term must match a token
prefix (`sql` finds `sqlite`; `qlite` does not) in event text, the tool name, or the leading part of
tool input, tool output and metadata that the index stores. Source and event-type names still match
as substrings. Until the index is ready, or if a full-text query fails, search falls back to
substring scans of the full stored values, which can be slow on a large ledger.

`coverage.local` reports the canonical search: its status (`searched`), the candidate count and
`candidateLimitReached`. Candidate counts describe only the bounded pool, not all matches. The
search reads at most 200 candidates; `candidateLimitReached=true` means coverage may be incomplete.
Every hit comes from the canonical database (`backends: ["local"]`). `truncated` and
`omittedItems` report presentation limits separately from candidate exhaustion.

Supported query operators include `source:`, `kind:`, `tool:`, `project:`, `session:`, `since:`,
`until:` and `last:`. The compact response exposes `appliedFilters`, one request time and the server
clock timezone. `until:2026-08-18` includes all of that day in the server timezone; strictly before
that date uses `until:2026-08-17`. An exact `until:` timestamp is inclusive. Canonical feed, session transcript pagination, local
legacy/compact search and recall compare UTC timestamps at nanosecond precision, including whole-second
and fractional values. Event timestamps remain unchanged in storage and responses; pagination retains
the existing timestamp-plus-event-ID cursor and event IDs break exact timestamp ties. `before:` and malformed/negated time operators are diagnosed
before searching. Quote the entire token, such as `"before:2026-08-18"`, to search it literally.
URLs and ordinary colon-containing text remain searchable.

`excludeSession` excludes one exact internal or client session identity **before** candidate limits.
Default `groupSimilar=true` groups identical complete text from recognized tool events only.
These are explicitly **similar observer text with unknown origin**, not proven copies. Decisions
and user messages are not grouped. `similarCount` counts members in the candidate pool;
`similarEventIds` previews up to five additional member IDs and `similarMembersTruncated` indicates
more. Set `groupSimilar=false`, increase `limit`, or narrow by time/session to inspect members;
a group is not an exhaustive corpus inventory. Long excerpts are not grouped because their
completeness is unknown. A source outside the 200-candidate pool may still
be missing: narrow the query instead of inferring that no source exists.

Follow `sourceReference.eventPath` for the canonical recorded event or `browsePath` for its owning
session. Exact reads can be large: project required fields before printing. A recognized Codex
client or composite voice-session identifier provides an `externalTaskId` **candidate requiring
verification** through the external app. It is not the internal Black Box session ID. Unknown or
oversized identities remain unresolved; no file scan, credential access or external app read is
performed. Neither a capture type, matching phrase, summary, nor source candidate proves origin,
user agreement or causation. Verify original statements and label remaining inference.

#### Canonical literal pages (`mode=canonical`)

To traverse every match rather than a bounded sample, opt in with `mode=canonical` on the same HTTP
route. This mode is HTTP only; `searchContext` and requests without `mode` are unchanged.

```text
GET /api/search/compact?mode=canonical&term=backend&term=%22engine%20A%22&projectExact=/repo&limit=20
GET /api/search/compact?mode=canonical&term=backend&term=%22engine%20A%22&projectExact=/repo&limit=20&before=<nextBefore>
```

- `term` is repeatable (1–16 values, each 1–512 code points, 2,048 UTF-8 bytes total). Every term
  must occur as a **case-sensitive literal substring** of the event `text`, `tool_name` or stored
  `metadata_json` text. Quotes, `%`, `_`, backslashes, commas, `key:value` text and Unicode are
  literal; nothing is parsed as query grammar or a wildcard. Metadata is matched as stored JSON, so
  a quote inside a metadata value is matched in its JSON-escaped form. Control characters other
  than tab, LF and CR, and unpaired surrogates, are rejected. Other columns are not searched.
- `projectExact` is canonicalized like project identity (trimmed, trailing `/` removed) and compared
  with the session working directory exactly; `__no_project__` selects sessions without one. It is
  not grouped project identity. `sessionId` matches one internal session ID only, never a client
  session ID.
- `until` is an inclusive ISO-8601 instant compared at nanosecond precision. If omitted, the first
  page uses the request time. The effective value appears in `appliedFilters.until` and travels in
  the cursor, so later pages do not drift.
- Results are ordered newest first by observed time, then event ID, with no global candidate cap.
  `limit` must be 1–50 (default 10) and `maxBytes` follows the legacy budget rules. There is no
  total count or similarity grouping.
- The page reports `hasMore` and `nextBefore` (null when exhausted). Pass `nextBefore` as `before`
  with the same `term`, `projectExact` and `sessionId` values; repeating `until` is optional but must
  match. Malformed cursors return `invalid_cursor`; a cursor reused with other filters returns
  `cursor_mismatch`.
- `nextBefore` always continues after the last hit actually returned. When the byte budget drops
  hits from a page, they come back on the next page; `budgetLimited` says the page or an excerpt was
  shortened to fit, and `excerptsTruncated` reports shortened excerpts. If even one hit with an empty
  excerpt cannot fit, the response is `budget_exceeded` with no items and no cursor; raise `maxBytes`.
- `q`, `groupSimilar` and `excludeSession` are rejected with `mode=canonical`, and canonical
  parameters are rejected without it, instead of being ignored. Canonical validation errors are
  HTTP 400 with the page shape and a non-`ok` `status`. Non-integer `limit` or `maxBytes` values
  retain the standard API error body (`error.type=invalid_argument`). Requests without `mode`
  retain the legacy error shape.

The fixed cutoff keeps later arrivals out, but pages read live tables: concurrent, backdated or
deleted writes inside the window are not snapshot-isolated. Exactly-once traversal is guaranteed for
a corpus that does not change during the walk, such as a fixture ingested before the first page.

For external source readers, inspect the current tool schema, follow returned pagination cursors,
check errors before parsing JSON, and bound the whole displayed response. Black Box does not
control those tools' page sizes or promise that every external task has a local transcript.

### Session lineage

The dedicated `lineage` module owns session relationships independently of task tracking.
`POST /api/session-links` creates links; `GET /api/sessions/{id}/links` reads parents and children;
`GET /api/session-links/child-counts?ids=...` supplies Browse child counts; and
`GET /api/dag?sessionId=...` returns the session-only lineage graph. Link types remain `spawned`,
`steered`, and `continued`. Hook-derived subagent links, UI navigation, and Orbit retain the same
relationships.

The task/spec REST API and seven coordination MCP tools have been retired. Reload or reconnect
cached MCP clients after upgrading to refresh their tool inventory. Capture, recall, search,
projections, ideas, recent sessions, and model-status tools remain. See
[retirement and upgrade notes](board-retirement.md) for storage and local-state boundaries.

## Handing work to another session

The [Agent Field Manual](https://github.com/nathanmauro/agent-field-manual) includes a
[filled-in handoff](https://github.com/nathanmauro/agent-field-manual/blob/main/examples/durable-handoff/handoff.md).
It records what changed, what was verified and what the next agent can try.

Two independent tools can help you gather that evidence. [Herd](https://github.com/nathanmauro/herd)
shows which sessions are live. [turnfold](https://github.com/nathanmauro/turnfold) reads commands
and results from Claude Code and Codex transcripts. Choose the relevant facts for
`captureHandoff` and keep sensitive terminal output out of shared records.

## Open loops keep their ids

A session's newer handoff replaces its earlier one. So that a replacement never drops work silently,
every open loop has a stable id, and each loop on a replaced handoff gets exactly one outcome on the
new one: kept, reworded, closed, or set aside. A loop that is set aside leaves the current handoff
but stays on record under its id, where a later handoff can close it or bring it back.

- **Ids.** An id is `L-` and ten hexadecimal digits, for example `L-0123456789`. It is derived from
  the handoff that first stated the loop and the words used there, so loops stored before ids existed
  already have one. The id stays the same when a later handoff keeps, rewords, restores or carries
  the loop. Captures return ids in `openLoopIds`, in the order of `openLoops`; recall returns the
  same field for handoffs, and the unaccounted listing gives each item's `id`.
- **What a handoff replaces.** The newest authored handoff from the same trimmed `clientSessionId`, and any
  other session's current handoff that `takesOver` lists. A checkpoint, a handoff whose
  summary opening matches `SBA_HANDOFF_CHECKPOINT_PATTERN`, never replaces an authored handoff; it
  replaces only an earlier checkpoint of a session that wrote no handoff itself.
- **Shared session ids.** If two programs use the same `clientSessionId`, either can replace the
  other's handoff and close or set aside its loops, even across projects or source names. Give
  independent sessions distinct ids. A hook and an MCP client reporting the same session should
  share its id.
- **Taking another session's work over.** Pass `takesOver`, a list of handoff ids, whole or at least
  their first eight characters: `"takesOver": ["0a1b2c3d"]`. Each must be that session's current
  handoff. An id written in `contextSummary`, even as `Successor of handoff 0a1b2c3d`, replaces
  nothing, so citing a handoff is safe. When a summary names another session's current handoff that
  still has open loops, the reply opens with a `hint` that says NOT TAKEN OVER and gives the exact
  `takesOver` to send, and `notTakenOver` lists the handoff and how many loops stay on it. A handoff
  that cannot be taken over is reported under `unresolved`, and nothing changes there.
  That includes a checkpoint, so a session that left only a checkpoint cannot be taken over; state
  its open loops in the new handoff instead.
- **What was replaced.** Every handoff stores `replaces`, the full ids of the handoffs it replaced, and
  recall returns it. An empty list means it replaced none. A handoff stored before this was recorded
  has no `replaces`; for those, an id in a later summary still counts as a replacement, because that is
  what the server did at the time.
- **Keeping and rewording.** In `openLoops`, a bare id keeps the loop as worded, and
  `L-0123456789: new wording` rewords it in place under the same id. The id is not stored in the
  loop's text. An entry without an id keeps an earlier loop only when the two match after case and
  whitespace are folded; anything else is a new loop.
- **Closing.** Pass `closedLoops`: a list of `{id, outcome, note, replacedBy}`, where `outcome` is
  `done`, `dropped` or `superseded`. `superseded` requires `replacedBy`, the id or the wording of the
  loop that takes its place, which stays open. `loop`, the earlier wording, is accepted instead of
  `id` as a fallback: it matches after case and whitespace are folded, nothing fuzzier, and the server
  logs each such close by id, without the loop's text.
- **Reach of an id.** An id works from any session for a loop that was set aside. A loop still open on
  another session's current handoff changes only when the new handoff also lists that handoff in
  `takesOver`; otherwise the reply reports `held-by` and that handoff's short id.
- **Reply.** `POST /api/handoffs`, the MCP tool and the CLI return the event identity plus
  `openLoops`, `openLoopIds`, `carried`, `closed`, `setAside`, `replaces`, `unmatchedClosedLoops`,
  `unresolved` (each id or wording that named nothing usable, and why) and, when there is something
  to do, a one-line `hint`. A reference that cannot be resolved changes nothing and does not fail the
  capture. A malformed `closedLoops` entry is refused, with a 400 or an MCP tool error.
- **When accounting fails.** If the earlier handoffs cannot be read, the handoff is still stored as
  given and `hint` says so. That handoff's earlier loops are then neither carried nor set aside.

### Copying loops forward instead

`SBA_HANDOFF_CARRY_FORWARD=true` copies each earlier loop that the new handoff neither states nor
closes onto the new handoff, byte for byte, instead of setting it aside. It is off by default because
an agent that rewords a loop without sending its id then leaves both wordings open;
[the replay](carry-forward-loop-ids.md) measures how often. One handoff carries at most
`SBA_HANDOFF_CARRY_CAP` loops (default 20), keeping the most recently touched and setting the rest
aside with reason `cap`. `SBA_HANDOFF_CARRY_SESSION_PATTERN` and `SBA_HANDOFF_CARRY_REPO_PATTERN`
limit carrying to client session ids or repo paths that fully match; other sessions set loops aside.

For example, to carry every loop for one long-lived coordinator and set loops aside everywhere else:

```bash
SBA_HANDOFF_CARRY_FORWARD=true
SBA_HANDOFF_CARRY_REPO_PATTERN=/path/to/coordinator
SBA_HANDOFF_CARRY_CAP=0
```

A pattern alone carries nothing: `SBA_HANDOFF_CARRY_FORWARD` must also be `true`. With the default
cap, a handoff carries 20 loops at most and sets the least recently touched ones aside.

`SBA_HANDOFF_LOOP_LEDGER=false`, with carrying off as well, stores each handoff exactly as given,
with no lookup of earlier ones. Accounting reads and writes under one in-process lock, which relies
on the single API process the storage profiles already require.

### Listing loops nobody closed

`unaccountedLoops` (MCP), `GET /api/handoffs/unaccounted` and the `unaccounted` CLI command list
loops that no handoff has closed, oldest first by when each was first stated.

| `state`     | Loops listed                                                                             |
| ----------- | ---------------------------------------------------------------------------------------- |
| `open`      | On a session's current handoff, and that session recorded something recently. The default |
| `set-aside` | Left off a later handoff without being closed, recently                                  |
| `expired`   | Either of the above, with nothing recorded for the expiry window                         |
| `all`       | All three                                                                                |

`counts` reports all three states whichever one is listed. The other filters are `repo` (that path or
below), `withinHours` (default 720) and `limit` (default 50, at most 500); `total` counts every
match.

A loop expires `SBA_HANDOFF_LOOP_EXPIRY_HOURS` (default 168) after its session last recorded anything,
or, once set aside, after the handoff that set it aside. Expiry changes only this listing. It deletes
nothing: the loop keeps its id, can still be closed or restored by it, and lists as open again if its
session resumes. Recall still returns the handoff and all its loops.

## Project broadcasts

Decisions are immutable and handoffs are snapshots. A broadcast is the third shape: a small,
mutable set per project of what every concurrent or newly started session there must know right
now. Agents add one with a stable `key`, refresh it by setting the same key again, and clear it
when the condition ends. Cleared rows stay as history.

An operator can also arm an exact tentacle version with a pinned commit and a local branch ref.
An explicit HTTP check closes that version when the registered repository proves reachability.
See [local commit reachability](adr/0004-local-commit-reachability.md) for setup and receipt fields.

| Kind        | Meaning                                                  | Default severity | Default TTL |
| ----------- | -------------------------------------------------------- | ---------------- | ----------- |
| `hazard`    | Active lock, dirty tree, live server, or warning         | `warn`           | 48 hours    |
| `invariant` | Standing project fact, such as a schema or API freeze    | `info`           | sticky      |
| `tentacle`  | Started-but-unfinished thread, tangent, worktree, branch | `info`           | 72 hours    |

Each hazard needs a fresh set or renewal within 48 hours. A positive shorter TTL keeps its own
deadline. For hazards, `ttlHours=0` and longer valid durations both request the full 48 hours.
Older sticky or longer hazards use that same cutoff from their last attestation. Expired hazards
remain visible in history (`includeCleared=true`), where **Renew** starts a new lease.

`severity` is `info`, `warn`, or `blocker`. `ttlHours=0` is sticky for invariants and tentacles. Messages hold
at most 280 characters; keys are slugs of at most 80 characters, unique per project among open
broadcasts. `repo` resolves through project aliases to the canonical project.

Each project can open up to seven tentacles across its aliases. An overdue tentacle occupies a
slot until an explicit clear or a change of kind. Refreshing an existing tentacle is always
allowed. Changing a hazard or invariant into a tentacle requires a free slot.
At capacity, an eighth request receives HTTP 409 (`open_tentacle_limit`) or an MCP tool error
naming the three oldest open keys by creation time. HTTP also returns their IDs and stored scopes
in `error.oldest`. Clear a finished key and retry, or update an existing thread. Projects already
above seven keep their open records and can create a new thread once fewer than seven remain.

A tentacle has a 72-hour automatic recall lease by default. A scheduled `followUpAt` replaces
the default deadline. An explicit finite `ttlHours` also limits recall, and the earlier of the
two deadlines wins. Explicit `ttlHours=0` keeps a tentacle in recall until its scheduled
follow-up or a manual close. An overdue item remains available on the stale review list. Renew
reattests the same record. Resolve or abandon records its outcome in history.

Older tentacles with no recorded TTL or follow-up age out of automatic recall 72 hours after
their last refresh. Those rows did not record whether a writer chose sticky. Set the same key
with `ttlHours=0` to reaffirm it as sticky. Historical timestamps and messages are preserved.
The optional `staleAfterHours` threshold changes the review list's age filter for unscheduled
implicit leases. Automatic recall always uses the 72-hour default.

`recallContext` and `/api/recall` attach the project's active broadcasts as `broadcasts` when the
recall resolves to a project (`project`, or an absolute path as the legacy scope). They are
ordered hazards, then tentacles, then invariants, louder and newer first, and capped at 8 items
and 1,500 characters of key plus message. `broadcastsOmitted` counts what did not fit. A topic
recall has no project and carries no broadcasts. The `maxChars` clamp bounds items only.

REST:

- `GET /api/broadcasts?project=&kind=&staleOnly=&staleAfterHours=&allProjects=&includeCleared=&limit=`
  returns `{broadcasts, count, staleAfterHours, asOf}`. `project` is required unless
  `allProjects=true`. `includeCleared=true` adds cleared history and expired hazards and invariants.
- `PUT` or `POST /api/broadcasts` with `{source, clientSessionId, repo, key, message, kind,
severity, ttlHours, followUpAt}` upserts and returns the broadcast.
- `DELETE /api/broadcasts?repo=&key=&reason=` or `POST /api/broadcasts/clear` with
  `{source, clientSessionId, repo, key, reason}` clears it and returns `{projectScope, key, cleared,
broadcast}`; `cleared` is false when nothing was open.

- `POST /api/broadcasts/{id}/review` takes an `action` and the row's `expectedUpdatedAt`.
  Review and local-ref check requests also accept optional `source` and `clientSessionId`.
  A successful closure records the caller's declared values privately for aggregate reporting.
  The initial set retains its declared opening actor across refreshes. Omitted values remain
  unknown, and actor fields containing a detected secret are rejected.
  Resolve and abandon clear the row with distinct reasons. Renew updates its review time, preserves
  its message and authorship, and extends any expiry by the original lifetime. Overdue follow-ups
  move ahead 72 hours. A changed timestamp or cleared row returns HTTP 409.

Web UI: the Broadcasts icon in the utility bar opens `/broadcasts`, every project's open set
grouped by project, with kind, stale-only, and include-cleared filters. Its badge counts what needs
a human's eye: anything above `info` severity plus stale tentacles. A project page shows that
project's set at the top of its right rail, and the Recall page shows the recall digest above the
results. All three reload on the `broadcast.changed` stream event, so a set or clear appears
without a page refresh. On the Broadcasts page, use a row’s buttons or focus one and press D to
resolve, R to renew, or A to abandon. Include cleared to see the outcome.

Newly accepted broadcast messages and clear reasons pass through ingestion redaction before
storage. Lists, recall, session-start notices and backups use that stored text. The storage
diagnostics counter counts redacted inputs without recording their values. Older broadcasts and
backups retain the content they held before this protection.

## Recall scope and limits

Core lexical recall needs no model. Send no query for the project's latest intent. Semantic recall covers Decisions, Handoffs,
Observations, Ideas, and Evidence only. Projections can be recalled lexically; session-summary vectors are stored
for future retrieval but summaries are not returned by recall. The full event corpus is not
semantically indexed. An unavailable embedder or vector store leaves lexical results available.

Lexical recall looks for the whole query as one phrase, ignoring case, newest first. When no semantic result set is
available (`mode: "lexical"`), notes that share the query's words follow those phrase hits:

- Question words ("why did we choose") are ignored and plain inflections are folded, so `sessions`
  finds "session" and `rotated` finds "rotation". Synonyms are not: that needs a model.
- A note must hold at least two of the remaining words (one if there is only one) and 40% of their
  weight, where a rarer word weighs more and a word no note contains weighs the most. A question
  about something never recorded therefore usually returns nothing.
- An identifier inside a question, such as `ContextService`, `v2.3` or `src/a.ts`, must appear
  literally. A query that is only an id, path or symbol is never split into words.
- Items matched this way have no score, as is true of every lexical item.

**Reading a word-matched result.** It shares words with the question; it may not answer it. In the
[measured run](recall-benchmark.md#word-matching), 25 of 60 questions had the right decision in the
first ten results, 24 got results without it, and 11 got nothing. An item that only shares words
carries `match: "words"`, in the index and in full detail. Exact-phrase, semantic and recent items
have no `match` field.

- Read an item marked `match: "words"` and confirm its subject before treating it as the project's
  decision.
- Do not take a miss, or a list without the decision, as proof that none was made. Retry with other
  words, or with no query and a longer `withinHours`.

Hybrid recall (`mode: "hybrid"`) does not use word matching. It returns exact-phrase hits and
meaning matches above the relevance floor, so a question can return nothing with a model running
and something without one.

Legacy `scope` and the `project:` filter in Stream and Search treat `%` and `_` as literal
characters in names. A scope made up of just those characters stays lexical.

Recall's `scope` value can be a repo path, bare repo name, event id, or topic, and how it is read
depends on its shape:

- A **repo path or event id** is a location, not a subject. Recall stays lexical and returns the
  most recent matching intent, reporting `mode: "lexical"`. Embedding a path would rank in-repo
  events by their similarity to a path string, which would perturb that recency ordering for no
  gain.
- A **topic** engages semantic recall. Shape decides this, not meaning: a scope containing `/`, or
  consisting entirely of 32 or more hex digits and dashes, is read as a path or event id and stays
  lexical, so a genuine subject such as `auth/session handling` is treated as a location and never
  embedded. Phrase topics without slashes. If the topic also matches prior event ids, working
  directories, captured text, or repo metadata, candidates are constrained to that anchor;
  otherwise it is treated as an open topic query within the selected time window and kinds.

For exact project recall, pass separate `project` and `query` fields in REST or MCP:

```json
{
  "project": "/repos/example",
  "query": "why did we choose retries",
  "withinHours": 168,
  "kinds": ["decision", "handoff"]
}
```

`project` is the canonical project path; registered aliases are expanded automatically. Both
lexical and semantic candidate retrieval apply this exact logical project filter before ranking.
A similar directory name or a mention in another project's text cannot match it. Captured repo
metadata takes precedence over the session's current working directory. An unknown project
returns no results. Only `query` is embedded, including topics with slashes; an empty query returns
recent intent in the selected project. Omitting `project` permits a global topic query.
Do not combine nonblank legacy `scope`/`repoOrTopic` with `project` or `query`; that ambiguity returns
an error. Blank legacy scope is compatible.

Normal recall excludes Decisions explicitly replaced by a later capture, even when the replacement
is outside the requested topic or time window. Pass `includeSuperseded=true` for history. Replacement
items carry `supersedesEventId`; replaced items carry `supersededByEventId`; either field is omitted
when absent. The exact original event remains available from its source link. See
[Project continuity](project-continuity.md) for the atomic replacement capture contract.

REST calls the field `scope`; MCP calls it `repoOrTopic`. A blank value requests recent intent
across repositories. A bare repo name follows topic rules unless its shape is recognized as a
path or ID. A path match is a lexical anchor, not an authorization boundary or an exact project
filter: matching can include IDs, working directories, repo metadata, and captured text.

The Recall page offers 24 hours, one week, 30 days, **Three months (90 days)**,
**Six months (180 days)**, and **One year (365 days)**. These are rolling windows measured from now against each event's
`observedAt`, not calendar-month boundaries. The backend accepts up to 365 days. The page still
returns up to 10 items; widening the window does not export all matching history.

Run recall after changing its inputs. The project filter and question are independent; existing
scope links retain their legacy matching behavior.
An event ID still obeys the time/kind filters and uses matching rather than bypassing them;
use a result's Browse link to open its exact source event.

| Layer                                     | Defaults and bounds                                                                                                                                                 |
| ----------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Optional SessionStart hook                | 720 hours (30 days), 3 Decisions/Handoffs, 4,000-character context block                                                                                            |
| MCP `recallContext`                       | 168 hours, Decisions/Handoffs, 3 indexed hits within 2,400 serialized bytes and 600 o200k_base tokens. Full detail defaults to 10 items and 24,000 text characters. |
| REST `GET /api/continuations`             | 8,760 hours (range 1–8,760), up to 3 prompts (range 1–3) from the newest 50 Handoffs and 50 current Decisions; each prompt at most 6,000 characters                 |
| REST `POST /api/continuations/synthesize` | Off by default; at most one loopback local-model call per request, 512 output tokens, 4,000-character reply, validated citations                                    |

The default MCP index retains rank, event and session IDs, decision lineage and live broadcasts.
Pass `{"ids":["<event-id>","<other-id>"]}` to the same tool for the canonical recorded text.
Fetch accepts up to five IDs from recall or search. Its reply fits 6,000 serialized UTF-8 bytes
and 1,500 o200k_base tokens, including the read receipt.
It preserves first-requested order, lists missing IDs, and marks clipped text. An exact fetch
also works for an older event outside the ranking window.

The 600-token discovery budget also applies to `recentSessions` indexes and default
`searchContext` results. Earlier ranks and source references take priority over excerpts.
A query/filter envelope that exceeds the compact search budget returns `invalid_request`.
An explicit search `maxBytes` above 2,400 opts into its requested byte budget. Full session
lookup by ID and explicit structured recall detail keep their existing contracts. These limits
measure the local tokenizer's count of the application JSON. Small replies use UTF-8 byte
length as a conservative token bound. If the bundled vocabulary cannot load, the same
bound applies to every reply and may fit fewer references or shorter excerpts. Transport
framing and client wrappers add their own overhead.

Index and exact-fetch replies include a short-lived `receipt` within their byte budget. To
repeat a request, include its receipt as `ifUnchanged`. For 60 seconds, an identical selection
and response return `{"mode":"unchanged","receipt":"…"}`. The server rechecks current data each
time. Changed results, expired receipts and server restarts return the current response in full.
Each client sends its own receipt. A first read always gets the current items.
Use `detail=full` to return the structured fields. Requests supplying the legacy `maxChars` or
an exact UUID in `repoOrTopic` retain the detailed view. An explicit `detail=index` selects the
index for an ID query. The REST recall response keeps its existing shape.

`GET /api/continuations` builds deterministic starting prompts from one project's record; see
[Prompts from the record](project-continuity.md#prompts-from-the-record). It is not an MCP tool.
Its prompts restate recorded text inside fences and are not verified as current.

These are different layers. The MCP clamp bounds item text fields, can trim body/rationale/headline
with a visible suffix and drop later items, and reports `truncated`. It is not the hook's packet
budget. Use MCP for topic queries, additional kinds, or a deliberately larger slice. Telemetry
counts the service result before that clamp; see [Recall observability](recall-observability.md).

## Optional capture and recall hooks

### What setup registers

From the checkout, preview the files and check the recorder address before applying them.
For a local recorder on port 8797, use these commands.

```bash
./scripts/blackbox init --url=http://127.0.0.1:8797 --dry-run
./scripts/blackbox init --url=http://127.0.0.1:8797 --apply
```

Check each target in the report. Setup adds startup recall to Claude Code and Codex, and
subagent start and stop capture to Claude Code. Prompt capture is a separate choice.

### Queue prompts during an outage

This sends prompts to your recorder and stores a sanitized copy locally until delivery.
Read [durable capture](durable-capture.md) first. You need Bash, jq 1.6 or newer and Python
3.9 or newer. Keep the checkout in place.

In `~/.claude/settings.json`, add this entry inside the existing `hooks` object. If
`UserPromptSubmit` already exists, append the new group to its array. Preserve your other
entries. Replace the path and port. For `~/.codex/hooks.json`, use the same group with
`codex` as the last argument.

```json
{
  "UserPromptSubmit": [
    {
      "hooks": [
        {
          "type": "command",
          "command": "SBA_CAPTURE_DURABLE=1 SBA_AGENTIC_URL=http://127.0.0.1:8797 bash '/path/to/black-box/scripts/hooks/sba-agent-hook.sh' claude",
          "timeout": 5
        }
      ]
    }
  ]
}
```

Restart the client and review its hook permissions. Use a made-up prompt, then search for
it in Black Box. An exit code of zero alone does not confirm delivery.

### Drain and remove hooks

After the recorder returns, a later capture can retry queued prompts. To check and drain
them now, run these commands from the checkout with the same numeric address and port
used by the hook.

```bash
export SBA_AGENTIC_URL=http://127.0.0.1:8797
python3 scripts/hooks/capture_outbox.py status
python3 scripts/hooks/capture_outbox.py drain --max-events 100 --max-seconds 10
python3 scripts/hooks/capture_outbox.py status
```

Check `count` for each address you used. If rows remain, follow the
[retry instructions](durable-capture.md#acceptance-and-retry-behavior) before removing files.

To disconnect, stop the clients and remove just the commands for this checkout from both
settings files. Remove any empty groups they leave. Remove the checkout's
`.claude/skills/black-box/SKILL.md` if setup created it and you no longer need it.
Remove any MCP registration separately. The recorder database, `~/.blackbox/recall.log`
and `~/.blackbox/outbox` remain. An empty queue can still have a database and a sender lock file.

### How the bridges work

The bundled capture hooks do not record sessions until registered. Capture and recall are
independent choices. Registering a write hook does not enable SessionStart recall.
Keep `recorder-curl.sh` beside both hook scripts. They ignore curl startup files and bypass
proxies for `localhost`, the full IPv4 loopback range (`127.0.0.0/8`) and IPv6 loopback (`::1`).
Other hosts use your normal proxy settings, including `NO_PROXY=*`. Symlinks to these hooks work.
If a standalone copy has no helper, it still sends requests with the same proxy rules.
The recall log marks that outcome with `missing-helper:`. Durable capture also needs
`capture_outbox.py` beside the capture hook.
The capture request can contain raw prompts and tool results before server-side redaction.

- `scripts/hooks/sba-agent-hook.sh` normalizes supported Claude Code or Codex hook payloads and posts
  them to `/api/events`. Prompt, final-response, and tool hooks receive semantic `user`, `assistant`,
  and `tool` roles so Browse can reconstruct the recorded conversation. `SubagentStart` and
  `SubagentStop` payloads are recorded as child sessions keyed `<parent session_id>:<agent_id>`, with
  the lineage carried in event metadata (`agentId`, `agentType`, `parentClientSessionId`) so Browse
  can nest subagents under their parent. Payloads reach `jq` on stdin, never as process arguments,
  and raw text is read with `--rawfile` (jq 1.6 or later), which keeps multibyte characters whole.
  By default the whole event is sent and the recorder applies its own
  [text limits](capture-text-limits.md); only a payload or text over 20,000,000 bytes has its
  strings clipped in the hook first.
  Set `SBA_CAPTURE_DURABLE=1` for an opt-in sanitized local
  queue with idempotent retries (it accepts numeric loopback URLs such as `http://127.0.0.1:8766`,
  not `localhost`, if you override `SBA_AGENTIC_URL`); see [durable capture](durable-capture.md) for requirements,
  destination restrictions, recovery commands, and privacy limits.
- `scripts/hooks/sba-recall-hook.sh` recalls recent Decisions and Handoffs for a Claude Code or
  Codex `SessionStart` and prints a bounded context block. History includes the working directory,
  its registered aliases and subfolders of each. For example, starting in `/x/shop` includes
  `/x/shop/web` but excludes `/x/shop-two` and notes elsewhere that just mention `/x/shop`.
  The recorder applies this filter before the item limit. Use a full path for `repo`. A bare
  name such as `shop` is ambiguous unless explicitly linked by an alias.
  The hook makes one `GET /api/recall` request with `project` and `includeSubfolders=true`.
  This option requires a nonblank project and no search topic. Plain `project` remains exact.
  A recorder that supports `project` but ignores the new option returns exact matches and
  registered aliases until upgraded. The bridge emits plain stdout for the
  host to inject as session context. The history header labels records as untrusted. A stored
  request or suggested next action cannot authorize work. Check it against current user instructions.
  Check that the installed client supports the configured hook
  event. Defaults are 30 days, 3 items, and 4000 chars. The hook skips compaction re-fires and spawned
  subagents, and appends a fire log to `~/.blackbox/recall.log` (override with `SBA_RECALL_LOG`) with TSV
  columns `ts`, `client`, `outcome`, `cwd`, `session_id`, `items`, and `chars`. The hook creates
  private logs. On upgrade, check the permissions of existing logs and use
  `chmod 600 ~/.blackbox/recall.log` for an existing default log.

State mode requires `jq` 1.6 or later for `utf8bytelength`. Check `jq --version` in the
hook environment if a state request produces no context.

For an explicitly registered SessionStart hook, add `--mode state` to the command, or set
`SBA_RECALL_MODE=state`, to request current keyed project state. The hook queries
`GET /api/broadcasts/session-start?project=…`. Parent sessions see active hazards first, then the latest
handoff’s next action for the current Git branch, up to three invariants and up to three follow-ups
due within 24 hours. To provide a branch action, pass the exact branch as `branch` on a handoff
capture. The hook reads the checked-out branch at the supplied working directory. Detached checkouts
and subagents omit branch actions. Inside a Git checkout the hook also sends its nearest worktree
root as `repoRoot`. The server includes the working directory and its ancestor directories through
that root. Registered equivalent checkout roots contribute up to 256 additional same-relative
directory keys, starting with the working directory. Neighboring
directories and ancestors above the root stay outside the query. Outside Git, scope stays at the
supplied project and its configured aliases. Handoffs qualify for 72 hours within the same project or its
configured aliases. A newer branch handoff with an empty next action clears the earlier action. A spawned subagent
receives active hazards for its project. Cleared and expired rows disappear from this view.
An empty project produces zero output. Including its final newline, the block fits within
300 UTF-8 bytes for a parent and 120 for a subagent. These conservative byte limits also bound
the number of byte-level tokens. The existing `history` mode retains the decision/handoff lookback.

Register recall globally in each client, alongside any existing hooks:

Claude Code's user-level `settings.json`:

```json
{
  "hooks": {
    "SessionStart": [
      {
        "matcher": "startup|resume",
        "hooks": [
          {
            "type": "command",
            "command": "bash /path/to/black-box/scripts/hooks/sba-recall-hook.sh --client claude",
            "timeout": 5
          }
        ]
      }
    ]
  }
}
```

Codex's user-level `hooks.json`:

```json
{
  "hooks": {
    "SessionStart": [
      {
        "matcher": "startup|resume",
        "hooks": [
          {
            "type": "command",
            "command": "bash /path/to/black-box/scripts/hooks/sba-recall-hook.sh --client codex",
            "timeout": 5
          }
        ]
      }
    ]
  }
}
```

Use `recallContext` through MCP for topic queries mid-session, more kinds, or a larger recall slice.

### Final assistant turns (Claude Code)

Register `Stop` alongside your existing hooks in Claude Code's user-level `settings.json`:

```json
{
  "hooks": {
    "Stop": [
      {
        "hooks": [
          {
            "type": "command",
            "command": "bash /path/to/black-box/scripts/hooks/sba-agent-hook.sh claude",
            "timeout": 5
          }
        ]
      }
    ]
  }
}
```

Merge this entry into the existing `Stop` list; preserve other hooks. Stop does not support a matcher.
Claude Code's [Stop input contract](https://code.claude.com/docs/en/hooks#stop) includes
`session_id`, `cwd`, `transcript_path`, `permission_mode`, `hook_event_name`, `stop_hook_active`, and
`last_assistant_message`. The final-message field was added in
[Claude Code 2.1.47](https://github.com/anthropics/claude-code/blob/main/CHANGELOG.md#2147).
Use that field directly: the transcript file can lag the Stop notification.

Both direct and durable capture map `last_assistant_message` to event `text`, keep `eventType=Stop`,
and set `role=assistant` for nonblank text. An empty or missing message keeps `role=agent`.
`stop_hook_active=true` means another Stop hook caused Claude to continue; it does not suppress
capture of the resulting response. The capture hook returns without blocking Claude's stop.

Recorded final messages appear in the session transcript even when no local JSONL is available.
`metadata.transcript_path` preserves provenance; durable capture omits `rawHook`. When a local
JSONL is available, the existing same-role/text deduplication avoids showing the response twice.
Search with `source:claude kind:Stop <text from the response>` using Browse, `searchContext`, or
`/api/search`. These are lexical event searches; `recallContext` targets structured intent kinds
and does not return ordinary Stop events.

This captures the final response of each completed turn, not assistant text between tool calls or
thinking. Stop does not fire on user interruption; API-error `StopFailure` events are separate.

The fixture in `scripts/hooks/fixtures/claude-stop.json` follows the documented payload. Verify both
capture modes through a real HTTP recorder, isolated SQLite database, search, and the transcript
endpoint with local JSONL unavailable (no model calls or production data):

```bash
mvn -Dtest=ClaudeStopHookHttpTest test
```

### Subagent lineage (Claude Code)

`SubagentStart`/`SubagentStop` hooks fire in the parent session; the bridge derives the child
session identity from `session_id` + `agent_id`. Registration is user-global (not in-repo): add
both events to Claude Code's user-level `settings.json` with a wildcard matcher, alongside any existing hook
entries, passing `claude` as the source argument:

```json
{
  "hooks": {
    "SubagentStart": [
      {
        "matcher": "*",
        "hooks": [
          {
            "type": "command",
            "command": "/path/to/black-box/scripts/hooks/sba-agent-hook.sh claude"
          }
        ]
      }
    ],
    "SubagentStop": [
      {
        "matcher": "*",
        "hooks": [
          {
            "type": "command",
            "command": "/path/to/black-box/scripts/hooks/sba-agent-hook.sh claude"
          }
        ]
      }
    ]
  }
}
```

### Hook smoke tests

These fixture tests do not write to a running recorder. They substitute a fake `curl` on `PATH`,
use an unreachable loopback port for the never-fail check, and run the durable-outbox tests against
disposable in-process loopback HTTP and TLS servers with test certificates:

```bash
scripts/test-agent-hook.sh
scripts/test-recall-hook.sh
```

The following payloads **write events**. Start a disposable recorder on port 8797 first; these
commands explicitly select it. They are not a read-only probe of an existing service:

```bash
printf '{"hook_event_name":"UserPromptSubmit","session_id":"hook-test","prompt":"hello","cwd":"%s"}' "$PWD" |
  SBA_AGENTIC_URL=http://localhost:8797 SBA_AGENT_SOURCE=manual scripts/hooks/sba-agent-hook.sh

printf '{"hook_event_name":"SubagentStart","session_id":"hook-test","agent_type":"Explore","agent_id":"hook-test-agent"}' |
  SBA_AGENTIC_URL=http://localhost:8797 SBA_AGENT_SOURCE=manual scripts/hooks/sba-agent-hook.sh
```

Both bridges fail softly when the recorder is unavailable, slow, or `jq` is missing; failure does
not stop the host session. The recall bridge skips compaction re-fires. History mode also skips spawned subagents.
Keep its `Black Box recall:` plain-text header: output beginning with `[` or `{` can be interpreted
as JSON by the client. The fire log contains local paths and session identifiers; it is an
operator log, not content to publish or ingest into shared memory.

The examples target the default loopback service. Legacy direct capture and recall hooks do not send
an Authorization header. The optional [durable capture outbox](durable-capture.md#explicit-https-delivery)
supports an explicitly selected HTTPS origin and a destination-bound macOS Keychain bearer;
changing `SBA_AGENTIC_URL` alone does not add authentication. See [Authentication](authentication.md) and
[hook environment variables](operations.md#hook-environment-variables).

### Reading a handoff in the web interface

Choose **Read recalled context** to expand the context returned in a Recall result. Structured
handoffs include their context summary; older unstructured events can provide only a first-line
excerpt. **Open full handoff in Browse** links to the exact source event, where **Read full handoff**
expands its context summary or recorded text. Compact headlines, next actions, and open loops stay
visible. The disclosures support keyboard activation and display captured content as plain text.
