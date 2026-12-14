# Local writes and search

This project accepts captured agent events through HTTP, CLI, hooks, and MCP. The selected
relational database is canonical (SQLite by default, or a separate PostgreSQL profile). Every read
surface, including search, recall and Ask, answers from that database; there is no external search
index to keep in sync.

Capture commits to the canonical database before any optional fan-out (the live stream, session
lineage, embeddings for structured intent, and summaries), so a failing subscriber never rolls back
or blocks a recorded event. On SQLite, an FTS5 index over event text is maintained by triggers in
the same transaction as the write, so a committed event is searchable immediately.

## Runtime setup

Hook capture is opt-in: the bundled
[`sba-agent-hook.sh`](../scripts/hooks/sba-agent-hook.sh) accepts supported Claude Code or Codex
payloads and posts normalized events to `/api/events`. Client hook registration and subagent
lineage are described in [Connect an agent](agent-integration.md).

A client may require trust approval before running a locally registered hook. Capture hooks are a
best-effort recording layer: they use a short HTTP timeout and do not block the host turn when
recording fails. Captured prompt and tool output can make broad search results noisy.

Capture and context injection are separate. A write hook records events; an optional SessionStart
recall hook prints a bounded context packet. On-demand MCP recall is available without either hook.
There is no requirement to recall at every session start. Client hook protocols vary, so a
human-visible status message should not be treated as evidence of model-visible context injection.

An MCP client can register the same local server. For example, the Codex configuration entry is:

```toml
[mcp_servers.sba-agentic]
url = "http://localhost:8766/mcp"
```

These examples assume the default loopback deployment. Shared deployments require
[authentication](authentication.md). The default direct hook path and the SessionStart recall hook do
not send a bearer header. Only the opt-in [durable outbox](durable-capture.md) authenticates, and only
to an explicitly selected HTTPS origin, using a bearer it reads from macOS Keychain.
Service configuration, summary privacy boundaries, and schema evolution are in [Run it](operations.md).

## Write paths

The commands below persist example events. Use a disposable recorder/database for smoke tests.

HTTP write:

```bash
curl -fsS -H 'Content-Type: application/json' \
  -X POST http://localhost:8766/api/events \
  --data '{
    "source": "manual",
    "clientSessionId": "manual-session",
    "eventType": "ManualCapture",
    "role": "user",
    "text": "first note",
    "metadata": { "title": "ManualCapture" }
  }' | jq
```

CLI write:

```bash
java -jar target/black-box-0.6.0.jar ingest \
  --source=manual \
  --session=test \
  --type=ManualCapture \
  --text='first note'
```

Hook write:

```bash
SBA_AGENT_SOURCE=codex \
SBA_AGENTIC_URL=http://localhost:8766 \
/path/to/black-box/scripts/hooks/sba-agent-hook.sh
```

The hook reads its payload from stdin; replace `/path/to/black-box` with the checkout path.

Register that command for supported capture events such as `UserPromptSubmit` and `PostToolUse`
in the client hook settings, preserving existing entries.

MCP write:

```bash
codex mcp add sba-agentic --url http://localhost:8766/mcp
```

After the MCP client restarts, use the `captureObservation` tool to write notes into the same store.

## Verify a write is searchable

Write a test event:

```bash
curl -fsS -H 'Content-Type: application/json' \
  -X POST http://localhost:8766/api/events \
  --data '{
    "source": "manual",
    "clientSessionId": "search-smoke",
    "eventType": "ManualCapture",
    "role": "user",
    "text": "search smoke test note",
    "metadata": { "title": "Search smoke test" }
  }' | jq
```

The response carries the new `eventId` and `sessionId`. Search for it through the app:

```bash
curl -fsS 'http://localhost:8766/api/search?q=search%20smoke&limit=25' | jq '.local[0].id'
```

Ask's retrieval leg ranks the same event with FTS5 `bm25()`:

```bash
curl -fsS 'http://localhost:8766/api/ask/retrieve?q=search%20smoke%20note' | jq '.results[0]'
```

While the FTS5 index is still backfilling an older database, search and Ask fall back to a LIKE
scan, which matches differently: FTS5 matches whole tokens, or token prefixes for terms of four or
more characters, while LIKE matches substrings anywhere in the text, tool name or metadata JSON.
Ask's LIKE fallback reads only the newest 20,000 events and ranks a recency-bounded window of
candidates. `GET /api/ask/status` reports which path is active.
