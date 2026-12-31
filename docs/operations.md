# Run it

Black Box runs as one Spring Boot process, with SQLite as the default canonical store. Capture,
session lineage, search, lexical recall and Ask retrieval need no model and no external service. An optional PostgreSQL
profile owns a separate database for shared clients; it does not synchronize local history.
Commands below assume the repository root unless a path is explicit. To download or build Black
Box for the first time, start with [Install Black Box](installation.md), which also lists what each
platform supports.

Use the [open-loop inventory](open-loop-measurement.md) to measure stale broadcasts and the
coverage of closure evidence from a SQLite backup or one read-only transaction.

## Command-line help

Discover the JAR's commands without starting the application:

```bash
java -jar target/black-box-0.6.0.jar --help
java -jar target/black-box-0.6.0.jar ingest --help
java -jar target/black-box-0.6.0.jar help search
```

Top-level `-h` and `help`, and a known command followed by `-h`, also print help and exit
successfully. Help is handled before Spring reads configuration, opens a database, starts HTTP,
contacts a provider, or reads stdin. Command-specific help lists that command's implemented options.
Unknown or retired leading commands remain errors even when followed by `--help`; `help unknown`
is also an error, with no application startup.

Help flags must be separate arguments. Values such as `--text=--help`, `--q=--help`, and the
positional query `search help` remain normal command data. Running without a command starts the
HTTP service. Running a command without a help flag performs its normal operation: `ingest` writes
an event, summary commands use the configured summary backend and persist results, and
`embeddings-backfill --apply` generates and writes missing embeddings. The help-only guarantee
does not make those operations read-only or disable their configured providers.

A normal command closes its application context and exits after its synchronous operation finishes.
A command failure still exits nonzero. Successful `ingest` confirms canonical capture; optional
background terminal summaries can be interrupted during shutdown. Run `summarize`
or `summarize-missing` explicitly when you need to wait for the summary operation and its stored
result. No-command HTTP service mode stays running until shutdown.

## CLI capture input

Use equals-form options, for example `ingest --session=review --text='Keep the existing schema'`.
Ingest rejects extra positional arguments, including a value separated from its option by a space.
A present capture option must have a value (`--name=value`); a bare `--session` or `--tool` is an
error instead of selecting a default. Source, session and type must be nonblank when supplied.
These argument errors fail before stdin is read or a capture is persisted. Omitted options retain
their defaults, optional fields may still be explicitly empty, and Spring configuration options
remain supported. Other commands keep their existing argument syntax.

`ingest --text='note'` uses that value without reading stdin. An explicit empty or whitespace-only
value is also authoritative; use `--text=''` for a metadata-only capture. A bare `--text` without a
value is an error.

Without `--text`, piped, redirected or headless stdin is read through EOF, so a slow producer can
finish sending the capture before it is acknowledged. Input must be valid UTF-8 and at most 1 MiB
(1,048,576 bytes). Oversized input, malformed UTF-8 or a read error fails before any event is saved;
empty EOF permits a no-text capture. Accepted input still follows the configured canonical
redaction and text-length limits, so the input byte cap does not promise that all text is retained.

An attached Java console is not read, preserving nonwaiting metadata-only capture. Java can report
no console when stdout is redirected even if stdin is still a terminal; that case waits for EOF
unless `--text` is supplied. A pipe that never closes likewise waits for its producer to finish.

## Run as a service

An optional macOS menu bar helper, [macOS quick recall](macos-quick-recall.md), searches an already
running server from a **Control–Option–B** shortcut. It installs its own app and login agent
(`dev.blackbox.quick-recall`), never this server service. The
[companion](companion.md)'s recall field is the embedded alternative. Both open the Recall page with
`run=1`; the helper uses the legacy `scope` parameter, which the page still accepts.

### SQLite server startup

If another Black Box server has the file, startup waits up to two seconds for it to close.
Then it exits with code 73 before opening SQLite. Use the running server or stop it first.
If a cutover is running, let it finish. Live backups still work.

Local commands such as `doctor`, `sessions` and `ingest` run the same database setup as
the server. They wait up to two seconds for startup or cutover to finish. If the file
is still busy, they exit 73 and report the file and holder. A ready server allows commands.

Stop older servers before running **any** new JAR command that opens their database.
Even a local read command can add columns and fill in project keys. A 0.6.0 server
cannot signal that it has the file open. If it writes more entries, the next startup
fills their missing keys.

On the first upgrade the server fills project keys and builds indexes before accepting
requests. A large history can exceed the deploy script's 60-second readiness timeout.
Time the upgrade on a verified backup first and set `SBA_DEPLOY_READY_TIMEOUT` above
that duration, allowing for disk load. A binary rollback leaves committed batches in
place. SQLite first analyzes the project indexes at startup with at least 1,024 events.
It refreshes those statistics when the history reaches four times the analyzed size.

On macOS and Linux the server reserves the real path beside the database (`-server.lock`)
and the device and inode in `/tmp`. This catches links to the same file and a replacement
at the same path. A first start through a symlink reserves the target even if SQLite
has yet to create the file. The OS releases the locks on exit, even after a crash.
Leave the labels alone. The next start reclaims them. Always stop the server before
replacing a database.

Every 30 minutes the holder refreshes the inode label through its open file handle.
If the label disappears, the holder tries to put back an already locked label at the
next check. A different path to the file can escape detection in between. If another
server wins that race, the first server warns once and keeps running. Check which
processes have the file open before continuing.

Both servers need the guard. Older builds, including 0.6.0 and `ac7aeb17`, and other
SQLite clients ignore it. Keep the database on local storage. Separate hosts or containers
may not share locks or the same `/tmp`. If a lock is unavailable, startup warns once and
continues with any remaining protection. When access is denied, another operating
system user may be running a server on the file. Check for another server yourself.

### HTTP caching and compression

The server enables HTTP compression for eligible responses when the client accepts it. The
content-hashed Vite files under `/assets/` have a one-year, private, immutable cache lifetime.
HTML, the web manifest, and other unversioned static resources use `no-store`, so a page reload
can discover a new bundle.

### macOS launchd

The deployment script updates an **existing healthy installation**. For initial setup, render and install
[`scripts/black-box.plist.template`](../scripts/black-box.plist.template) with the actual Java,
JAR, database, log, service-label and working-directory settings. Use the canonical absolute
checkout path for `@WORKING_DIRECTORY@` when rebuilding in place. Build the initial JAR while no
service uses it. Create `~/Library/LaunchAgents`, the log directory and the database parent
directory first. Use absolute paths in the plist and XML-escape values such as `&` as `&amp;`.
Follow the bootstrap example in the template and verify `/api/status` on the configured port.

Keep the installed label when upgrading. If changing labels manually, boot out the old job
and move its plist out of LaunchAgents before loading the replacement. For removal, run the
template's bootout command with the installed label and remove that plist to prevent a restart
on login. This keeps the database, JAR, logs and client configuration. Remove any hooks and MCP
entries you added from each client separately.

For subsequent updates with the same label, run

```bash
./scripts/deploy-local.sh
```

The launchd template sends application records to `@LOG_DIR@/black-box.log` through Logback.
It rotates at 20 MB per segment and retains up to seven daily periods of compressed archives,
with a combined archive cap of 200 MB. Several segments can roll on a busy day. The active
file is separate from the archive cap. Foreground runs, containers and journald keep their
normal console output unless file logging is configured.

For an existing launch agent, set `LOGGING_FILE_NAME` to a writable absolute log path and
`LOGGING_THRESHOLD_CONSOLE=OFF` in the plist environment at its next planned update.
Use a different file from both `StandardOutPath` and `StandardErrorPath`: launchd holds
those descriptors open while Logback rotates its own file. They still receive direct process
output such as the startup banner or JVM diagnostics. Existing stdout logs require separate
operator handling. Replacing the JAR alone preserves the installed plist.

The script supports only an **unauthenticated loopback** installation: its readiness check is an
unauthenticated `GET /api/status` on a [loopback address](#host-names), and enabling
[authentication](authentication.md) protects that route. An already authenticated installation
fails the initial health preflight before any service replacement; a new candidate that fails
readiness triggers rollback. It requires Python 3.9+, an existing healthy installation, and an installed plist with an
absolute `WorkingDirectory` and an explicit `java -jar /absolute/path/to/application.jar` command.
`/usr/bin/env KEY=value ... java -jar ...` is also supported. Other wrappers, JVM/application
arguments, path aliases, and hard-linked JARs are rejected. Fill in the existing
`WorkingDirectory` in the template. The deploy script preserves the installed plist bytes. It compares the loaded
program, arguments, working directory, and environment with that plist before deployment and
after restart, rejecting unpinned inherited application/JVM settings. External configuration
files and external commands referenced by the installation are not fingerprinted or restored.

For a reviewed build made in an isolated checkout, use its absolute canonical path:

```bash
./scripts/deploy-local.sh --prebuilt-jar /path/to/isolated-build/target/black-box-0.6.0.jar
```

Prebuilt mode never runs Maven. Rebuilding uses the checkout's executable `./mvnw` and needs JDK 21
and network access for uncached dependencies. The `frontend` profile downloads the
pinned Node distribution, installs the locked npm packages and rewrites the tracked web
assets in `src/main/resources/static/`. Use a clean checkout or build separately and pass
`--prebuilt-jar` to preserve local edits.

Without `--prebuilt-jar`, deployment clean-builds the frontend and
JAR in this checkout, which must exactly match the installed `WorkingDirectory` and Maven output.
Tests are skipped unless `--with-tests` is passed. Build and review a candidate separately when the
installed checkout has unrelated dirty work.

For a new installation use `local.black-box` for `@LABEL@` and name the file
`~/Library/LaunchAgents/local.black-box.plist`. Keep an existing `com.nathan.sba-agentic` service
under its original name. The script finds the loaded service and updates it in place. If both
are loaded, automatic selection stops before changing either. For a custom installation,
`SBA_LAUNCHD_LABEL` selects `~/Library/LaunchAgents/<label>.plist` and must match its `Label`.
`SBA_LAUNCHD_PLIST` selects an explicit plist path.
Only the current user's `gui/<uid>` domain is supported. `SBA_JAR_PATH` and
`SBA_PORT` are optional assertions and must agree with the plist. `SBA_STATUS_URL` must address
`/api/status` on that installed local port, with no credentials or redirects. The default is
`http://127.0.0.1:<installed-port>/api/status`. The readiness port must belong to the exact new
launchd PID; a healthy response from another process does not count.

Before stopping, deployment validates the Boot archives, checks existing process health, stages
a supplied prebuilt candidate, and saves a hashed copy of the previous JAR outside `target/`. It acquires an
exclusive installation lock and refuses to build or replace a JAR while the previous PID or any
other JAR consumer remains alive. Stop errors are fatal. Installation uses an atomic rename,
then bootstraps the unchanged plist and verifies the new PID, HTTP 200, and the canonical
`storage.events`/`storage.sessions` count fields. Optional model/index availability is not required.

Build, installation, bootstrap, readiness, and handled interruption failures trigger binary
rollback and a readiness check of the restored service. The command still returns failure after
a successful rollback. `SBA_DEPLOY_STOP_TIMEOUT` defaults to 20 seconds and
`SBA_DEPLOY_READY_TIMEOUT` to 60 seconds; each phase is bounded. Recovery files are retained in a
private `.blackbox-deploy/<installation-id>/recovery-*` directory beside the installed checkout.
The command prints its exact location; it includes `previous.jar`, the original plist bytes,
checksums/identity in `recovery.json`, and a build log when applicable. These files can contain
private installation configuration: keep them local and remove obsolete recovery directories
only after verifying the deployment.

If rollback is not verified, preserve that directory and inspect the reported service identity.
Stop the service and confirm its PID and all JAR consumers are gone before restoring
`previous.jar` to the recorded destination. Verify its SHA-256 against `recovery.json`, bootstrap
the unchanged installed plist, and check the new PID, port ownership, and `/api/status`. The script
does not kill unrelated consumers or rewrite a plist that changed during deployment. An
uncatchable termination or machine crash requires this manual recovery procedure; the OS releases
the advisory deployment lock automatically.

Binary rollback does **not** reverse database migrations or writes made by the candidate. Deploy
only backward-compatible schema changes when relying on binary rollback, and maintain a separate
verified database backup/recovery procedure. Additive capture-receipt tables, for example, remain
in the database after restoring an older binary. The script does not back up or restore databases.
Use the separate [database snapshot and restore rehearsal](database-recovery.md) to verify recovery
before relying on a backup or performing an irreversible schema change.

Do not replace the executable JAR underneath a running JVM. An ordinary `mvn package`, including
packaging performed for E2E tests, can overwrite `target/` while a service is using it. Use the
managed deploy sequence or build in an isolated checkout/output location. A live PID alone does
not establish health: check `/api/status`, the UI, and a representative API route after restart.

The local model health probe uses at most 500 ms each for connection and read, or less if
configured. `GET /api/ask/status` separately checks `/v1/models` using the synthesis client.
It can wait for the provider timeout, 30 seconds by default. A fast health check does not
guarantee a fast Ask status response.

### Stopping and restarting

Stopping the service first ends every `/api/stream` subscription, because those responses never
finish on their own. They end cleanly, so browsers and other `EventSource` clients reconnect with
`Last-Event-ID` and resume after their last event (see
[durable stream recovery](durable-stream-recovery.md)). During shutdown a new `/api/stream` request
ends after its opening frames. MCP is stateless: each `POST /mcp` is answered on its own, there is
no `Mcp-Session-Id` and no listening stream (`GET /mcp` answers 405), so MCP clients keep working
across a restart without reconnecting a session. A request for an unsupported MCP method,
including `server/discover`, returns JSON-RPC error `-32601` with the original request ID.
Graceful shutdown then waits for
in-flight requests and their post-commit fan-out, such as the live stream and lineage, for at most
`spring.lifecycle.timeout-per-shutdown-phase` (2 seconds) per shutdown phase. That bound also ends
shutdown before browsers reconnect, 3 seconds after a stream ends; a reconnect answered with 503 by
the stopping server would end the browser's `EventSource`.

Background session summaries get 1 second; queued summaries are not started after that. With the
external backend a summary still running is stopped together with its command; a local-model
request cannot be interrupted, so it is abandoned when the process exits unless it finishes within
another half second. A warning names the sessions left without a summary; they keep none until
`summarize-missing` (CLI) or `POST /api/sessions/summarize-missing` backfills them. Backfill uses a
session's handoff where one still stands, so those sessions make no model call.
These limits keep a stop inside launchd's exit timeout, 5 seconds for a job installed from the template (it sets no
`ExitTimeOut`), after which launchd sends SIGKILL. A service manager with a shorter stop timeout
needs a smaller phase timeout, for example
`--spring.lifecycle.timeout-per-shutdown-phase=1s`.

### Retired runner state

The task board and runner are retired. The runner CLI, deployment script, launchd template, and
example configuration are no longer supplied. Repository cleanup leaves existing machine-local
runner files, services, logs, registries, and worktrees untouched. Recovering or removing them is a
separate operator action; do not start an old runner against the updated API. See
[retirement and upgrade notes](board-retirement.md).

### Linux systemd

Follow the directory and startup commands in [`scripts/black-box.service`](../scripts/black-box.service).
Save the edited unit under `~/.config/systemd/user/`. Keep the quotes around the JAR path
and database environment assignment so spaces are preserved. The default data file here is
`~/.local/share/black-box/black-box.db`. Use that same path for backups and upgrades.
Confirm that the user service can find Java 21 and check `/api/status` on its port.
The template sets `RestartPreventExitStatus=73` to stop repeated starts on a busy SQLite
file. After resolving the conflict, start the service again.
The template treats Java exit code 143 after a normal stop as success. For an existing unit,
add `SuccessExitStatus=143` and `RestartPreventExitStatus=73` under `[Service]`, then run
`systemctl --user daemon-reload`.

To uninstall, follow the disable, removal and reload commands in the template. These leave
the database, JAR and client settings in place. Remove configured hooks and MCP entries separately.

The template does not set `WorkingDirectory`. Configure one at the checkout, or set
`SBA_SUMMARY_EXTERNAL_COMMAND` to an absolute wrapper path, before using external summaries.
The same relative-command consideration applies to the launchd template.

### Docker for local development

Build from a checkout whose JAR is not serving a running process:

```bash
./mvnw clean -DskipTests package
docker build -t black-box .
docker run --rm -p 127.0.0.1:8766:8766 -v black-box-data:/data black-box
```

The image binds all interfaces inside the container; this command publishes only host loopback.
The named volume retains `/data/black-box.db`. The default profile targets Ollama at
`localhost:11434` inside the container. To run without model calls, add
`-e SPRING_PROFILES_ACTIVE=offline` before the image name. The local image copies only the JAR. It omits the bundled external summary wrapper, provider CLI, or credentials. To use
`SBA_SUMMARY_BACKEND=external`, provision those dependencies. For `SBA_SUMMARY_BACKEND=local`, configure a reachable
OpenAI-compatible local server. If it cannot produce a summary, the request fails and keeps
the previous summary and title. The cloud build uses [`Dockerfile.cloud`](../Dockerfile.cloud).

## Configuration

Defaults are defined in [`application.yml`](../src/main/resources/application.yml),
[`application-postgres.yml`](../src/main/resources/application-postgres.yml), and
[`AuthSettings`](../src/main/java/dev/nathan/sbaagentic/platform/internal/adapter/in/web/security/AuthSettings.java).
Only the packaged files are read by default; an `application.yml` in the working directory or beside
the JAR is not. To add a file of your own, name it:
`SPRING_CONFIG_ADDITIONAL_LOCATION=file:/path/to/application.yml`.
These tables cover the application variables; hook and wrapper variables are separate below.

### Server, storage, authentication, and navigation

| Variable                               | Default                                      | Purpose                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| -------------------------------------- | -------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `SBA_MCP_COMPACT_CATALOG`              | `false`                                      | Serve the nine-tool compact MCP catalog for every client of this process. The default catalog has 17 tools. [Agent integration](agent-integration.md#memory-tools)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| `SBA_HANDOFF_CARRY_FORWARD`            | `false`                                      | Copy each earlier open loop a new handoff neither states nor closes onto that handoff, instead of setting it aside under its id. [Agent integration](agent-integration.md#open-loops-keep-their-ids)                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| `SBA_HANDOFF_LOOP_LEDGER`              | `true`                                       | Account for earlier open loops on each new handoff. With this and carry-forward both off, handoffs are stored exactly as given                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `SBA_HANDOFF_CARRY_CAP`                | `20`                                         | The most loops one handoff carries forward; the rest are set aside. Zero or less means no limit                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| `SBA_HANDOFF_LOOP_EXPIRY_HOURS`        | `168`                                        | Hours after a session's last recorded event before its loops are listed as expired. Changes the listing only. Zero or less means never                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| `SBA_HANDOFF_CHECKPOINT_PATTERN`       | blank                                        | Regex found in the opening of a hook-filed checkpoint handoff's summary; checkpoints never replace authored handoffs                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| `SBA_HANDOFF_CARRY_SESSION_PATTERN`    | blank                                        | Limit carry-forward to client session ids this regex fully matches                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| `SBA_HANDOFF_CARRY_REPO_PATTERN`       | blank                                        | Limit carry-forward to repo paths this regex fully matches; carries nothing unless `SBA_HANDOFF_CARRY_FORWARD` is `true`                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| `SBA_PORT`                             | `8766`                                       | HTTP port                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| `SBA_BIND_ADDRESS`                     | `127.0.0.1`                                  | Bind address; authentication is optional and disabled by default. Enable [authentication](authentication.md) and HTTPS before network exposure.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| `SBA_ALLOWED_HOSTS`                    | Empty                                        | Extra host names this server answers to while authentication is off, comma-separated, each with an optional port. [Host names](#host-names)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `SBA_DATASOURCE_URL`                   | `jdbc:sqlite:sba-agentic.db`                 | Default SQLite location; the PostgreSQL profile defaults to `jdbc:postgresql://localhost:5432/blackbox`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| `SPRING_PROFILES_ACTIVE`               | No PostgreSQL profile                        | Set `postgres` to select the PostgreSQL driver, schema, and SQL behavior.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| `SBA_DATASOURCE_USERNAME`              | `blackbox`                                   | PostgreSQL database role                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| `SBA_DATASOURCE_PASSWORD`              | Empty                                        | PostgreSQL password, supplied through a protected runtime environment                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| `SBA_DATASOURCE_POOL_SIZE`             | `8`                                          | PostgreSQL maximum connections (SQLite has separate read and write pools)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| `SBA_AUTH_ENABLED`                     | `false`                                      | Enable the browser-session and agent-bearer authentication boundary                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| `SBA_AUTH_USERNAME`                    | `blackbox`                                   | Browser login name                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| `SBA_AUTH_PASSWORD`                    | Empty                                        | Independently generated browser secret; required when authentication is enabled                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| `SBA_AUTH_API_TOKEN`                   | Empty                                        | Separate independently generated agent bearer secret; required when authentication is enabled                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| `SBA_AUTH_SECURE_COOKIES`              | `true`                                       | Secure browser cookies; disable only in trusted loopback HTTP fixtures                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| `SBA_REDACT_ENABLED`                   | `true`                                       | Redact secret-looking text and structured secret fields before persistence                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| `SBA_MASK_CONFIGURED_SECRETS`          | `true`                                       | Replace the exact values of this service's own credential-named settings wherever they appear in captured, summarized or exported text; independent of `SBA_REDACT_ENABLED`                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `SBA_DIAGNOSTICS_BACKUP_DIR`           | `~/.local/share/sba-agentic/backups/nightly` | Local backup manifests read by `GET /api/diagnostics/storage`; blank skips the check. See [Storage diagnostics](storage-diagnostics.md).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| `SBA_DIAGNOSTICS_BACKUP_MAX_AGE_HOURS` | `36`                                         | Age after which the newest backup manifest for a database is reported `stale`                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| `SBA_EDITOR_ENABLED`                   | `true`                                       | Enable catalog-bound open-in-editor actions                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `SBA_EDITOR_COMMAND`                   | Cursor application CLI on macOS              | Absolute Cursor/VS Code-compatible executable                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| `SBA_EDITOR_ALLOWLIST`                 | Fixed Cursor and VS Code CLI locations       | Comma-separated absolute executable allowlist; not automatic discovery of installed editors                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `SBA_EDITOR_TIMEOUT`                   | `5s`                                         | Maximum editor/Finder handoff time                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| `SBA_STREAM_COUNT_DEADLINE`            | `5s`                                         | Longest a Stream filter-count read runs on SQLite; past it the counts report `reason: "timeout"`                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| `SBA_STREAM_FEED_DEADLINE`             | `20s`                                        | Longest a Stream feed page runs on SQLite; past it `GET /api/events` returns 503 `sqlite_read_timeout`                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| `SBA_EXPORT_OBSIDIAN_DIR`              | Empty                                        | Configure the built-in Markdown summary export target; export is explicitly requested through API/UI                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| `SBA_PROJECTS_VOICE_CANONICAL_SCOPE`   | Empty                                        | Existing absolute dated Codex voice directory under the JVM user's home. Generic project paths fail startup. See [voice setup](chatgpt-mcp.md). When set, exact dated Codex voice-session directories (`~/Documents/Codex/YYYY-MM-DD/realtime-voice-chat[-N]` or `YYYY-MM-DD-new-realtime-voice-chat`) are grouped under it as reversible `codex-voice` aliases. Recorded session paths are preserved and captures are never classified by a project mentioned in conversation. Leave unset to disable; existing `codex-voice` aliases can be removed with `DELETE /api/project-aliases?aliasKey=...`. See [ChatGPT MCP gateway](chatgpt-mcp.md). |

Ingestion redaction applies before storage to event text, tool input/output, and metadata. The
stored human turn, session title and first human turn, and the SQLite full-text index are derived
from those redacted values. It also
applies to newly saved melds and braids: title, body, caller-declared provider/model/prompt version,
and metadata. The save response and subsequent reads contain the accepted sanitized values.
Canonical project ownership, ordered input IDs, server-derived source provenance, execution mode,
and artifact kind validation are unchanged. Artifact kind is determined from the validated request
before metadata sanitization, so custom rules that alter `metadata.kind` cannot reclassify a braid.
No existing saved artifacts or captures are scrubbed by this write policy.

With the default patterns, nested JSON member names are matched case-insensitively after removing
non-alphanumeric separators. Names containing `apikey`, `secret`, `token`, `passwd`, `password`,
`passphrase`, `authorization`, `credential`, or `privatekey`, and environment-style names (capital
letters, digits and underscores) ending in `_KEY` such as `STRIPE_KEY`, replace the **entire value**
with `[REDACTED]`, including short strings, numbers, nulls, lists, and objects. This changes the
JSON type for numeric fields such as `tokenCount` or `inputTokens`: `1234` becomes the string
`"[REDACTED]"`, including in saved meld metadata. The
[durable hook](durable-capture.md#privacy-and-limits) applies the same policy without `passphrase`
and the `_KEY` names. Ordinary identity and metadata fields keep their structure.

Default text rules also scan named assignments inside string leaves, including JSON text returned
by tools. A name in text is a run of up to 256 letters, digits, underscores and hyphens; a longer
run is not read as a name. A name is a credential name in every text form when it contains
`password`, `passwd`, `passphrase`, `secret`, `token`, `authorization`, `api_key`/`apikey` or
`private_key`/`privatekey` in any letter case, anywhere in the name, so `client_secret`,
`access_token`, `privateKey` and `SPRING_DATASOURCE_HIKARI_DATA_SOURCE_PROPERTIES_PASSWORD` count.
Two weaker signals count only in configuration forms, because ordinary code uses them too:

- An environment-style name ending in `_KEY` or containing `CREDENTIAL` (`STRIPE_KEY`,
  `SBA_DB_CREDENTIAL`) counts in `=>` pairs, as a quoted key (`"STRIPE_KEY": …`), and in
  `NAME=value` or `NAME: value` with the value on the same line. A spaced code assignment
  (`ENTER_KEY = 13`), a value on the next line (a block colon such as `!= FAKE_KEY:`) and, outside
  `=>` pairs, a shell reference (`EVENT_KEY="$(…)"`, `SSH_KEY=$HOME/…`, `${NAME}`) are kept. A
  `$`-prefixed literal such as a bcrypt hash (`$2b$10$…`) is not a reference.
- A name with lowercase letters that contains `credential` counts only in `=>` pairs, so
  `credentials: 'include'` and `"credential-management":` are kept. Structured JSON members and
  property-list keys still use the full policy above.

Assignments accept `=`, `:` or `=>`, bare, matching single/double quoted, JSON-escaped quoted or
unicode-escaped quoted (`\u0022`) keys, and values of any length. Quoted values can contain
whitespace and backslash-escaped quotes; bare values end at whitespace, a JSON comma/closing
bracket/brace, a JSON-escaped line break or tab (`\n`, `\t`, `\\n`) that another recognized field
or display line follows, or a
quote, raw or backslash-escaped, that closes the string holding the value: one followed by
whitespace, `,`, `}`, `]`, `)`, `;`, `:`, an escaped line break or tab, or the end of the text, or
one directly after a `[REDACTED]` marker. So `{"cmd": "export DB_PASSWORD=…"}` keeps its closing
quote, and so does a value ingestion already replaced when stored text is redacted again for a
summary backend. Complete `[REDACTED]` markers inside a bare credential are consumed as whole spans,
so repeated markers cannot expose a trailing credential suffix. Genuine closing delimiters still end
the value.
Other text is preserved. An unclosed quoted credential consumes the remainder of the scanned scalar.
Characters glued to a closing quote, as in the shell word `"abc"def`, are redacted with the value; a
delimiter, another quote or a JSON escape after the quote ends it.

The same names also match displayed service configuration:

- `=>` pairs, as printed by `plutil -p` (`"SBA_API_KEY" => "…"`), `launchctl print`
  (`SBA_API_KEY => …`), Ruby and PHP, also with an HTML-safe `=\u003e`. A `=>` value is never
  read as a shell reference, so `SBA_SIGNING_KEY => $…` loses it.
- A name that starts its displayed line is a key/value pair in any letter case (`ApiKey => …`,
  `db_password => …`, `db.password => …`). It starts its line when only indentation stands
  before it, optionally after a `cat -n`, file-view or `grep -n`/`rg` gutter with or without a path
  (`24:`, `path:12:`, `path-13-`), quote marks, a Markdown heading, a list or diff marker, an
  opening code span or bold marker, or the dotted prefix of the name when it holds up to 128
  characters (a longer one counts only when a single segment takes it past 128, and never past 256).
  An unquoted value after such a name runs to the end of its line, so its spaces, commas, quotes and
  backslashes go too; inside a code span or bold text that opened before the name it ends at the
  closer, so `` `ApiKey => …` is shown`` keeps the prose after it. A spaced `name => value` whose
  name has lowercase letters is kept as a lambda or arrow-function parameter when the name does not
  start its line (`tokens.map(token => …)`) or when the value opens a block or parenthesis or uses
  the name itself (`token => token.trim()`). The same name inline in prose keeps the rest of its
  line.
- `launchctl print` indents its entries with tabs, so lines after an entry that are not
  tab-indented are the rest of a value that holds line breaks; they are taken when another
  tab-indented line follows them.
- `plutil -p` does not escape quotes inside a value, so a quoted value after a quoted name that
  starts its line ends at the last quote on that line. When its first quoted part is already a
  `[REDACTED]` marker, such as an AWS access key ID that an earlier rule replaced, it ends right
  after that marker instead, and the rest of the line is kept
  (`"SBA_DB_PASSWORD" => "AKIA…" …"` keeps the text after the key). A `plutil -p` data value
  (`{length = 16, bytes = 0x…}`) is removed whole.
- `PlistBuddy -c Print` shows an entry as `NAME = value` through the end of its line: an
  environment-style name with a credential word followed by `=` at the start of a line
  (`SBA_DB_PASSWORD = …`) loses the rest of the line.
- JSON-encoded text, such as a tool result the capture hook stored with `jq tojson`:
  backslash-escaped key and value quotes (`\"api_key\": \"…\"`, up to four encoding levels) are
  matched like ordinary quotes, and a value ends at the matching escaped quote. A displayed line's
  encoding level is read from the escaped line break, tab or quote that starts it, so a quote or a
  literal backslash inside a value belongs to it, and the value ends at its own line's escaped line
  break or at the quote that closes its string. Each entry of an escaped `env` or
  `launchctl print` listing is matched on its own. After any other escaped line break a bare value
  can go on, so the first word of the next line can be masked with it.
- Property-list XML: a `<key>` (closed by `</key>` or the slash-escaped `<\/key>`) whose name the
  structured policy above treats as secret keeps its tags but has the next `<string>`, `<data>`,
  `<integer>` or `<real>` value replaced, when only non-markup text of up to 1,024 characters and
  at most four XML comments stand between them. Same-line and later-line values, raw or
  JSON-escaped whitespace, `cat -n` and file-view line numbers, `grep -n`/`rg` gutters with or
  without a path (`path:12:` and `path-13-`), diff markers, and JSON or Python list separators all
  fit. A value element directly after a replaced one, such as the old and new lines of a diff, is
  replaced too. When a key and its value are separate strings of one JSON list, such as the lines
  of an Edit tool's `structuredPatch`, the value at the start of the next string is replaced. A
  token count keeps its integer (`<key>tokenCount</key><integer>42</integer>`). A `<string>` that
  holds a credential flag (`<string>--api-key</string>`, see below) names the next `<string>` the
  same way, and its chain of replaced values stops at the next flag.
- Credential flags: a flag of up to 130 characters whose name ends with a credential word
  (`--api-key`, `--db-password`, `--client-secret`, `--auth-token`) loses its argument: the next
  word on a command line, quoted or bare, the next element of a list quoted the same way
  (`["--api-key", "…"]`, `plutil -p` arguments), or the next line when the flag is alone on its line
  (`launchctl print` and PlistBuddy arguments) and that line is not a help description indented
  under it (see below). Flags that name where a credential is, read one or page results
  (`--secret-id`, `--token-file`, `--api-key-env`, `--password-stdin`, `--next-token`) and token
  limits (`--max-tokens`) keep theirs. `--api-key=value` is an ordinary assignment.
- What a flag is followed by in help output, manual pages and prose is kept in these cases only;
  any other word after a credential flag is taken as its argument (see the limits below):
  - A word from a fixed list that prose puts after a flag, in lower case and standing alone:
    English function words (`a`, `also`, `an`, `and`, `are`, `as`, `at`, `be`, `but`, `by`, `can`,
    `does`, `for`, `from`, `has`, `if`, `in`, `into`, `is`, `it`, `must`, `not`, `of`, `on`, `or`,
    `should`, `than`, `that`, `the`, `then`, `this`, `to`, `was`, `when`, `which`, `will`, `with`,
    `without`) and `flag`, `flags`, `option`, `options`, `prompt`, `read`, `string`, `support`,
    `usage` and `value`. Standing alone means that whitespace, a raw or JSON-escaped line break or
    tab, a quote that closes its string or the end of the text follows the word, directly or after
    one or two of `.`, `,`, `;`, `:` and `)`. An argument that only starts with such a word
    (`not-a-secret`, `will.i.am`, `value@prod`) is taken.
  - In a usage synopsis, a metavar (see below) between a `[` directly before the flag and a `]` or
    `|` after it (`[--api-key API_KEY]`, `[--token TOKEN | --token-file PATH]`). An argument slice
    such as Go prints for `os.Args` (`[--api-key F4KE… --port 8080]`) is taken.
  - A help entry's metavar and description. A help entry starts its line with the flag, after any
    short alias (`-p, --password`, `-k API_KEY, --api-key`), and follows it with an optional metavar
    after one space (an upper-case word without digits such as `API_KEY`, a bracketed name such as
    `<token>`, or a type name such as `string` or `stringArray`) and then a description, either in a
    column after two or more spaces or a tab, or on the next line indented at least two columns
    deeper than the entry, after the same kind of line-number or path gutter. A description reads as
    prose: its first word is up to 20 letters, optionally followed by one of `.`, `,`, `:` and `;`,
    and another word follows that opens neither a `#` comment nor a parenthesized note. Where the
    description stands right after the flag, its first word must also be lower case, capitalized or
    an acronym of up to five capitals (`Read token from standard input`, `prompt for passwords`,
    `API key for the service`). A line that ends with a shell continuation (`\`, or a `` ` `` or `^`
    after a blank) is a command. So an aligned argument with digits or symbols
    (`--api-key   F4KE…   prod key`), one that a comment or note follows
    (`--db-password    hunter2   (from file)`) and one on a continued line (`--api-key   VALUE \`)
    are still taken.
- Commands that write a credential: `launchctl setenv NAME value`, PlistBuddy `Set :…:NAME value`
  and `Add :…:NAME type value` (through the end of the `-c` argument), `plutil -replace` or
  `-insert` with a key path ending in the name and a type, `defaults write domain NAME [-type]
value`, and the `-w` password of `security add-generic-password` or `add-internet-password`.
  The name follows the structured policy above, so `_KEY` names count.
- HTML-safe JSON escapes for `<` and `>` (`\u003c`, `\u003e`) and unicode-escaped quotes
  (`\u0022`, `\u0027`) are decoded in the first scan's result, which is then scanned again. Values
  the first scan replaced stay replaced, so the second scan only adds replacements; when it adds
  one, the stored string keeps the decoded characters. A quoted value that holds its own quote as
  such an escape (`'don\u0027t …'`, System.Text.Json's `\u0022`) is replaced whole.
- The provider key shape `apikey_<hex>[_<hex>…]` with at least 16 hexadecimal digits is replaced
  where a token starts: after a non-word character, a JSON-escaped line break or tab, a
  percent-encoded byte (`%22`, `%3D`) or a `\uXXXX` escape. With at least 32 digits it is replaced
  wherever it starts, such as after the length byte a binary property list stores before a string
  (`Hapikey_…` in `strings` output). Text glued after the hexadecimal digits stays
  (`apikey_…PID`). Shorter identifiers such as `apikey_cafe` are kept.

A token count is not a credential: a name containing `tokens` or `tokenCount` and no other secret
word (`max_tokens`, `context_tokens`, `promptTokenCount`) keeps an unquoted value of one to twelve
digits that is followed by whitespace, a JSON delimiter, an escaped line break, or closing
punctuation not glued to more letters or digits. Other values of those names are still redacted.
Structured JSON members named that way are unchanged: their entire value is still replaced.

Input is clipped before scanning at 50,000 UTF-16 code units with Unicode-safe clipping and the
existing truncation marker; replacement markers can expand short values. A text that already ends
with that marker, such as stored text redacted again for a summary backend, keeps a single marker:
only the text before it is scanned, and clipped if it is longer than the budget. The rules are
written so that their work grows linearly with the text they scan: the rules for names and write
commands try their patterns only where a match can start, the flag rule reads each run of flag
characters once, and a run of backslashes or the stretch before a line's start is read once, however
many names or flags it holds. Tests scan 4 MB of near-miss text for each rule within a fixed time
bound, including PlistBuddy, `launchctl setenv` and `defaults write` commands for credential names
on JSON-escaped lines, and near misses that one escaped markup character sends through the second,
decoded scan. That second scan reads the whole scalar again, so a scalar that holds such an escape
costs about twice as much as one that does not. These bounds cover each scanned scalar, not a
capture, whose cost still grows with its size and number of strings: a crafted capture of about
20 MB of escaped near misses can take longer than the default capture hook's 3 seconds
(`curl --max-time 3` in `scripts/hooks/sba-agent-hook.sh`). The hook then gives up and returns
without failing the agent's turn, and the server still stores the event when it finishes. Durable
capture reads at most 1 MiB of hook input, so it drops such a capture before queueing it
(`invalid_capture`). This is a small assignment grammar, not a shell parser, JSON decoder, or
general detector for encoded or unlabelled secrets.
Known limits:

- A credential shown without its name is not recognized, such as `echo "$TOKEN"`,
  `launchctl getenv NAME`, the output of `security find-generic-password -w`, a positional
  argument, or an Edit whose old and new strings hold only a `<string>` line.
- An unquoted `NAME=value` or `name: value` ends at whitespace, so a value with spaces printed by
  `env` or `printenv`, or a YAML value with spaces, keeps everything after its first space. Only
  `=>` values, `NAME = value` with an environment-style name, and flags alone on their line run to
  the end of the line, and only when the name starts its line.
- An assignment whose value starts another credential shape hides that shape, whatever the length
  of its name: `SBA_DB_PASSWORD=--db-password …`, `SBA_API_TOKEN:--api-key …`,
  `SBA_API_TOKEN=""Bearer …` and `SBA_API_TOKEN=apiKey: …` lose only the flag, `""Bearer` or
  `apiKey:` as the value and keep the credential after it.
- A `name => value` whose name has lowercase letters is kept when the name does not start its
  line, and when the value opens a block or parenthesis or uses the name itself.
- An environment-style `_KEY` or `CREDENTIAL` name assigned with `=` or `:` to a value that reads
  as a shell reference (`$NAME`, `${…}`, `$(…)`) keeps it, so an `env` listing whose such value
  starts with `$` and a letter keeps it. With `=>` the value is replaced.
- `PlistBuddy -c Print` and `defaults read`: a `_KEY` or `CREDENTIAL` name followed by `=`
  (`STRIPE_KEY = …`) keeps its value, a name with lowercase letters followed by `=`
  (`password = …`) keeps everything after the first word of its value, and an unquoted list element
  after a quoted flag, as `defaults read` prints an alphanumeric string, is kept.
- Flags: single-dash flags (`-p`, and `-w` outside `security add-…-password`), an argument on the
  line after a shell `\` continuation, whether or not the flag starts its line, an argument that
  starts with `-`, an unquoted list element (code such as `["--api-key", key]`), a YAML
  block-sequence item after a flag item (`- --api-key` and then `- …` on the next line, quoted or
  not, as Kubernetes `args`, Docker Compose `command` lists and `kubectl get -o yaml` print them),
  and the argument of `--secret-key`, `--access-key` or `--signing-key`, whose names end with `key`
  rather than a credential word, are kept. An argument that only names where the credential is or a
  documentation placeholder (`--api-key env:NAME`, `--secret xxx`) is replaced anyway.
- Help layouts and prose words are recognized by shape, not by content, so an argument laid out
  like them is kept. The open layouts, all for a flag that starts its line unless noted:
  - after two or more spaces or a tab, a word that could start a sentence followed by another word
    (`--password   letmein   for the demo`, or a tab-separated row
    `--db-password<TAB>hunter<TAB>staging`);
  - after one space, a metavar-shaped argument followed by a description column
    (`--api-key ABCDEFQWERTY   set for the demo`);
  - a line indented at least two columns deeper than a flag that is alone on its line, or followed
    only by a metavar-shaped argument, when that line starts with a word of letters and holds another
    word (`--password` above `      letmein for the demo`);
  - anywhere on a line, a metavar-shaped argument of a flag directly after `[` when `]` or `|`
    follows it (`[--api-key ABCDEFQWERTY]`);
  - anywhere, an argument that is exactly one of the prose words above (`--password value`,
    `--token not`).

  Help and prose outside these layouts lose the word after a credential flag: a description after a
  single space (`--with-token Read token …`), a description column right after the flag that starts
  with a digit, a symbol, a mixed-case word or more than five capitals
  (`--github-token   GitHub token`), a description of one word or one that a note follows
  (`--secret   Secret (required)`), a description after a lone colon, which reads as a
  `name : value` pair (`--federated-token : Federated token …` loses `Federated`), a placeholder
  (`--password password`, `--change-passphrase user-id`), a GNU `--password=PASS` metavar, which is
  an assignment, a synopsis metavar that holds `=` (`[--api-key PROVIDER=KEY]`), the type of an AWS
  CLI option entry whose description is on the next line (`--password (string)` loses `(string)`),
  and prose that puts any other word after a flag (`Added the --api-key parameter`,
  `--token now reads …`, `Make --api-key required.`), including a listed word glued to `/`, an
  apostrophe, a hyphen, an em dash, an ellipsis or `!` (`--api-key and/or --token`,
  `--token that's all`).

- Names: a quoted name with dots is not matched (`"db.password" => …`,
  `{"db.password": …}`, `defaults read`'s `"sync.auth.token" = …;`), nor is a lowercase or
  mixed-case name that ends with `key` but holds no credential word (`sort_key`, `SortKey`), a name
  written as a code subscript or argument (`plist['EnvironmentVariables']['SBA_DB_PASSWORD'] = …`,
  `os.environ["SBA_X_TOKEN"] = …`, `System.setProperty("db.password", …)`), or a run of more
  than 256 name characters. A property-list `<key>` and the name that `launchctl setenv`,
  PlistBuddy `Set`/`Add` or `defaults write` writes are read only up to 128 characters, so a longer
  name keeps its value there (`launchctl setenv` with a 129-character `…_PASSWORD` name). A list
  or object written in text under a credential name is not removed whole: only its text up to the
  first delimiter goes, so `"api_tokens": ["…", "…"]` keeps its second element and
  `"SBA_SECRETS": {"db": "…"}` keeps its values; a structured JSON member still loses its whole
  value.
- Displays and restatements: `launchctl list` prints `ProgramArguments` as a `;`-separated list,
  whose element after a credential flag is kept; `defaults write … -dict` and `-dict-add NAME value`
  keep the value; Markdown restatements (`` `NAME` => `value` ``, `**NAME**: value`, a table row)
  keep it; a `launchctl print` value that starts with a quote loses only the quoted part, and the
  rest of its line is kept; so is the rest of a `plutil -p` line whose value's first quoted part is
  an AWS access key ID (`"SBA_DB_PASSWORD" => "AKIA…" …"`, see above); a property-list value on
  the `<` lines of a `diff` normal-format listing is kept (its `>` lines are covered), while
  unified, context and side-by-side listings are covered.
- Gutters and colors: only the `cat -n`, file-view arrow and `grep -n`/`rg` gutters described above
  are recognized. Behind another prefix, such as `path:line:column:`, a `grep` path with spaces,
  `less -N` or `awk` line numbers, `bat`'s grid, `cat -A`'s `^I`, a timestamp or ANSI color codes,
  a name does not start its line, so a lowercase `name => value` there is kept and other values end
  at whitespace.
- A multi-line `launchctl print` value keeps a later line that starts with a tab, and all of its
  later lines when no tab-indented line follows them (the end of the text or a blank line comes
  first). In raw text, a value whose first line is empty (`NAME => ` and a line break) is instead
  taken from the next line that holds text, even when that line is the next entry.
- A property-list value is missed when a merge-conflict marker or other markup stands between it
  and its key, when more than 1,024 characters do, or when an XML comment between them contains
  `>`. HTML-entity-escaped markup (`&lt;key&gt;`) and percent-encoded assignments are not decoded.
- The server and durable hook mask credentials in `Authorization` and `Proxy-Authorization`
  headers, including Token, ApiKey and Digest. They also recognize the underscore and camel-case
  proxy header names. Both mask recognized Slack refresh tokens, GitLab runner tokens,
  Stripe webhook secrets, Google OAuth client secrets and Hugging Face tokens.
  The value is masked even when it reads like prose. For example,
  `Authorization: failed to validate` becomes `Authorization: [REDACTED] validate`.
- Other formats keep their credential: Maven `settings.xml` `<password>…</password>`, .NET
  `<add key="DbPassword" value="…" />`, `aws configure set aws_secret_access_key …`,
  `gh secret set NAME --body …`, Makefile `DB_PASSWORD := …` and `API_TOKEN ?= …`, a `.netrc`
  `password …`, a password in a URL (`postgres://app:…@db.internal/app`) and an em-dash flag
  (`—password …`). A private key block without its END line (`head -4 tls.key`) loses its
  full lines of key text, also behind the line numbers, file names or `>` that `cat -n`, `grep -A`
  and quoting add; a last line of fewer than 16 characters stays. A provider key with neither a
  digit nor a capital in its first 64 characters stays, since names look like that.
- Code is redacted too when it assigns to a credential name: `passphrase: cert.passphrase`,
  `privateKeyLoc = null` and `PrivateKeyword = 123` lose their values, as `password: …` and
  `token = …` already did, and an environment-style `_KEY` code followed by a colon loses the next
  word (`INVALID_DOTENV_KEY: [REDACTED] key part`). An environment-style credential name followed by
  `=` at the start of a line loses the rest of that line (`SECRET_KEY = os.environ.get(…)`), and a
  double-quoted `=>` key at the start of a line loses its line through the last quote, including
  later pairs on a one-line Ruby or PHP hash (`"password" => "…", "user" => "me"`); a single-quoted
  or symbol key keeps them. A long name holds a credential word more often by chance:
  the localized TypeScript message key
  `The_parser_expected_to_find_a_1_to_match_the_0_token_here_1007` loses its message, and the GNU
  help metavar in `--authentication-openid-connect-client-id-token-file=name` is replaced.

Model export also applies these default rules independently of ingestion settings and retains its
conservative fallback for escaped quoted credential keys, which may remove the rest of a text leaf;
that fallback uses the first word list only, not the weaker signals.

String member names are also scanned with the active text-redaction patterns. If redacting a name
would collide with another member, the changed name gains a ` (redacted key N)` suffix so that the
other field is preserved. Custom `sba.ingestion.redact-patterns` replace the default text patterns
**and disable the default secret-key classification**; those custom patterns still scan string
values and member names. Disabling ingestion redaction leaves those inputs unchanged. This is
best-effort sanitization, not a guarantee that arbitrary secrets are recognized, and does not
retroactively scrub existing captures or saved artifacts. When enabled, the 50,000 UTF-16 code-unit
scan ceiling applies with either default or custom patterns to each meld/braid free-text field
and each metadata string scalar, with Unicode-safe clipping and a truncation marker; trailing
unscanned content is discarded. Disabling
redaction also disables this scan clipping. Event ingestion has separate text-length limits.
Summary/model export has a separate, mandatory redaction boundary; configuring ingestion does not
replace it. Session summaries and direct meld previews pass each piece of stored text they send to
the configured summary backend, local or external, through the default credential rules above,
independently of ingestion settings, so a capture stored before a rule existed is not sent as
stored. They do not use export's whole-leaf fallback, so stored text that holds no recognized
credential, such as a JSON token count (`"max_tokens": 4096`), reaches the backend unchanged. A stored
tool input or output is JSON whose strings ingestion redacted one by one, so it is parsed and each
string, member names included, is redacted the same way, and a member whose name is a secret key
loses its whole value: a string that ends with a name and separator (a Grep pattern `password:`) or
with a value ingestion replaced never runs on into the JSON after it, and a tool input or output
that holds no recognized credential reaches the backend exactly as stored. Like any stored text, it
is read up to the scan budget: in document order, members and elements are read until 50,000
characters of names, strings and other values have been read, each member, value, array and object
counting as at least one character, so JSON made of empty strings, names or containers is cut like
any other. Each string read is redacted whole, and one `…[truncated]` marker stands in for the rest
(a member keeps its name), so the backend still receives valid JSON and the work stays within the
budget and the one string that crosses it. A direct meld preview reads each stored tool input and
output the same way with a budget of 900 characters, only as far as its bundle shows, so the bundle
it sends for an ordinary session is still the one it returns locally. Across the strings of a list,
the element after a credential flag that is a whole element (`["--api-key", "…"]`) and a private key
whose lines are separate elements, as in an Edit's `structuredPatch`, are replaced too, although
ingestion keeps them; when the budget cuts such a key before its END line, it is replaced from its
BEGIN line through the last line read. Any other credential that ingestion kept in a stored tool
input or output reaches the backend and a direct meld preview as stored: one that spans two JSON
strings or a shell line continuation, such as the string after a name and separator
(`["password:", "…"]`) or a `-w` password on the line after a continuation
(`security add-generic-password -a ci -s svc \` and then `-w …`), and one the rules miss within a
string, such as a quoted argument that runs into a literal `\n` after a flag that starts its string
(`--token "…\n`) or a `"AUTHORIZATION"=>` value after an escaped line break
(`"AUTHORIZATION"=>\n…`). Stored text that is not JSON is redacted whole. A stored string that
ingestion clipped keeps its one truncation marker; if replacements grew it past the scan budget, it
is clipped there again, still with one marker. A direct meld preview redacts each piece (session
title, summary, evidence text, tool input and output) before it is clipped into the bundle, so no
piece costs the bundle its later sessions; the bundle the preview returns locally is built from
stored text, as before. The summary and title that come back are redacted with the ingestion rules
before they are stored. The scan budget bounds each piece, not a summary: requested or in the
background, a summary redacts up to 2,000 events before it calls the backend, so its cost grows with
the number of events (about 15 seconds for 2,000 Bash commands of 49,000 characters of dense escaped
near misses each).

**Configured secret values.** The rules above recognize a credential by the shape around it: a
name, a flag, a property-list key. Black Box also masks the exact values of its own credentials,
whatever is around them, the way a CI system masks its registered secrets. At startup it reads
every setting whose name is a credential name by the secret-key policy above (`sba.judge.api-key`,
`SBA_AUTH_API_TOKEN`, `spring.datasource.password`, `TYPESAFE_API_KEY`), from every source the
process was started with: environment variables, system properties, command-line arguments,
configuration files and files brought in with `spring.config.import`. A name that counts tokens
(`max-tokens`) is not a credential name. Each value is then replaced with `[REDACTED]` at every
redaction entry point: event text, tool input and output, metadata and member names at ingestion;
saved melds and braids; the text sent to a summary or meld backend; the summary, title and direct
meld preview that come back; and export. So a plain `diff`, a Markdown table, a `launchctl list`
argument or any other display no rule knows still cannot carry one of these values into storage.

When ingestion redaction or configured-value masking is active, each tool input, tool output or
metadata tree has a separate scan budget of 50,000 visited values and member names, and
4,194,304 UTF-16 code units across strings and names. If either
limit is exceeded, the recorder replaces that entire field with a redaction marker and keeps
the rest of the event. Object and array fields retain their outer type. The depth and individual
scalar limits still apply within the budget.

A capture containing a registered credential in its source, session ID, turn ID, event type,
role, cwd, tool name or retry receipt ID returns HTTP 400 before a database write. The response
omits the value. These fields identify or group evidence, so replacing them with a common marker
could combine unrelated records. Both regular and idempotent captures enforce this check.

- A value is matched as written and as a display can encode it: JSON-escaped (also with escaped
  slashes, HTML-safe `\u003c` escapes in either hex case, and escaped twice as JSON inside a JSON
  string), URL-encoded (`+` or `%20`, either hex case), XML-escaped, and Base64 (standard and URL
  alphabets). Matching is exact and case-sensitive.
- A value is registered only when it is specific enough to replace everywhere: at least 8
  characters, at least 5 distinct characters, not a number or date, and either 16 characters or
  longer or a mix of letter cases, digits and punctuation. Common development values (`postgres`,
  `password`, `changeme`, `lm-studio`) are never registered, so a development password does not
  turn every mention of PostgreSQL into a marker. An unresolved `${...}` placeholder, a plain URL
  and a path that exists on disk (a setting that names where a credential is) are not values; a
  URL of the form `scheme://user:password@host` registers its password.
- Masking runs before the rules and again after them, and applies even when
  `SBA_REDACT_ENABLED=false` or custom `sba.ingestion.redact-patterns` replace the rules. Set
  `SBA_MASK_CONFIGURED_SECRETS=false` to switch it off on its own. With redaction disabled, text
  that holds no configured value is still stored exactly as received.
- A value that crosses the 50,000-character scan boundary is replaced whole before the text is
  clipped, so no prefix of it is kept.
- The startup log reports how many values are registered, never a name or a value.

Limits: values are read once at startup, so a credential rotated without a restart is masked by
its old value only. Only this process's settings are known: a credential that belongs to another
program is still a matter for the rules above. A value split across two JSON strings or two lines,
transformed (hashed, reversed, truncated, upper-cased) or embedded in a longer Base64 payload is
not matched. Rows stored before a value was configured are not rewritten; reads of those rows,
including the local bundle a direct meld preview returns, show them as stored, while the text sent
to a summary or meld backend is masked on the way out. The capture hook's own outbox redaction
runs in the agent's process and does not know the service's values; the service masks them when
the capture arrives.

Summary Markdown export resolves its explicitly configured root to a canonical directory; a
configured root alias is supported. Descendant directory symlinks and symbolic-link/non-regular destination
notes are rejected. Existing hard-linked notes are replaced without changing their other aliases. Ordinary repeat exports replace the completed note atomically, preserving
existing POSIX permissions where supported. Failed rendering, staging or atomic publication leaves
the previous note intact; filesystems without stable file identities or atomic replacement fail
closed. New staged files use the platform's private temporary-file permissions.

Export directories must be caller-controlled and remain stable during the operation. Identity
checks detect observed directory/file replacements, but portable Java filesystem operations do
not guarantee resistance to adversarial concurrent directory renames. This is not a crash-durability
or cross-process editing protocol. Normal failures clean up staging files. If a directory moves
mid-export, a `.blackbox-export-*.tmp` file may remain in the displaced directory: cleanup avoids
following the replacement path. Inspect that orphan only after restoring a trusted directory layout.

Authentication represents one trusted workspace with one browser user and one agent token, not
tenant isolation or per-agent permissions. Both secrets must be independently generated, different,
at least 32 characters, and satisfy startup validation; never put secret values in command
arguments or tracked files. See [Authentication](authentication.md) for the complete boundary.

PostgreSQL support starts with one authoritative API replica. It adds neither local/cloud sync nor
multi-replica coordination. The opt-in contract test reads `SBA_POSTGRES_TEST_URL`,
`SBA_POSTGRES_TEST_USERNAME`, and `SBA_POSTGRES_TEST_PASSWORD`; these select a disposable test
database, not the service database. See [PostgreSQL](postgres-backend.md).

#### Host names

With authentication off, the server accepts `localhost`, dotted decimal IPv4 loopback addresses
(`127.0.0.0/8`, four octets without leading zeroes) and bracketed IPv6 loopback (`[::1]` or
its expanded forms). The default listener still binds to `127.0.0.1`. Loopback checks use the
literal host without a DNS lookup. Agents, hooks and command-line clients that call one of
those names need no setting. Any other name gets `403` with `host_not_allowed` or
`origin_not_allowed`, and the log names the refused value once. Another site may link to a page here,
but a browser that reports a cross-site image, script or form gets `403` with `cross_site_not_allowed`.

Set `SBA_ALLOWED_HOSTS` when clients reach the server by another name: a reverse proxy, a LAN or VPN
name, another container, or `host.docker.internal`. For example,
`SBA_ALLOWED_HOSTS=box.example:8766,black-box:8766`. Schemes, paths and wildcards fail startup even with authentication enabled.
Give the port when other apps share the name, as in `box.example:8766`: an entry without a port
covers every port, so pages of every other app on that name can write here too. The setting is not a
login: whoever can reach the port under an allowed name can read and write the history.

`/mcp` accepts `Content-Type: application/json` only and answers `415` to anything else.

### Summaries and local AI

| Variable                       | Default                           | Purpose                                                                                                            |
| ------------------------------ | --------------------------------- | ------------------------------------------------------------------------------------------------------------------ |
| `SBA_SUMMARY_BACKEND`          | `none`                            | Set to `local` or `external` to enable model-generated summaries                                                   |
| `SBA_SUMMARY_EXTERNAL_COMMAND` | `scripts/summarize-with-codex.sh` | External summary command, executed through `/bin/sh -c`                                                            |
| `SBA_SUMMARY_TIMEOUT`          | `10m`                             | External summary subprocess timeout                                                                                |
| `SBA_LOCAL_AI_ENABLED`         | `true`                            | Enable OpenAI-compatible local model calls                                                                         |
| `SBA_LOCAL_AI_BASE_URL`        | `http://localhost:1234`           | Local model base URL                                                                                               |
| `SBA_LOCAL_AI_CHAT_PATH`       | `/v1/chat/completions`            | Chat endpoint path, resolved against the base URL; an absolute URL (a scheme or a leading `//`) names its own host |
| `SBA_LOCAL_AI_MODEL`           | `local-model`                     | Configured local model identifier                                                                                  |
| `SBA_LOCAL_AI_API_KEY`         | `lm-studio`                       | Local-compatible API credential; replace when the selected server requires it                                      |
| `SBA_LOCAL_AI_MAX_INPUT_CHARS` | `8000`                            | Per-request input window; larger transcripts are map-reduced                                                       |

Terminal events (`SessionEnd`, `Stop`, or `SubagentStop`) schedule background finalization.
With the default backend, a qualifying handoff supplies the summary. Other sessions keep their
existing summary or stay unsummarized. The `summarize-missing` command applies the same rules.
Explicit `summarize` requests require a configured model backend and return HTTP 503 when disabled.
For interrupted summaries, see [Stopping and restarting](#stopping-and-restarting).

With `SBA_SUMMARY_BACKEND=external`, the summary command can send transcript text
to the selected vendor. That text passes export redaction first (see
[Configuration](#configuration)), which removes recognized credentials but is not a guarantee. Both
[`summarize-with-codex.sh`](../scripts/summarize-with-codex.sh) and
[`summarize-with-claude.sh`](../scripts/summarize-with-claude.sh) are supplied. Select the latter
with `SBA_SUMMARY_EXTERNAL_COMMAND=/path/to/black-box/scripts/summarize-with-claude.sh`.
`SBA_SUMMARY_BACKEND=local` chooses LM Studio or another OpenAI-compatible server at
`SBA_LOCAL_AI_BASE_URL`. "Local" names the backend, not a network restriction: the URL defaults to
loopback, but a remote URL receives the transcript text. When local AI is off or a model call
fails, the existing title and summary stay in place. A session without a summary remains eligible
for `summarize-missing` when the model is available again. After a failed local summary the
recorder waits 30 seconds before asking that model again across all sessions. This delay lives
in memory. Backfill continues through the batch and reports a `failed` count, including model
requests deferred during the delay. Qualifying handoffs can still supply summaries immediately.

### Continuation restatement (optional)

`POST /api/continuations/synthesize` can ask the local model above to restate one deterministic
continuation prompt. It is off by default; `GET /api/continuations` never calls a model.

| Variable                                        | Default | Purpose                                                                                                                                                |
| ----------------------------------------------- | ------- | ------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `SBA_CONTINUATION_SYNTHESIS_ENABLED`            | `false` | Create the restatement adapter; without it every request reports `disabled`                                                                            |
| `SBA_CONTINUATION_SYNTHESIS_ALLOW_NON_LOOPBACK` | `false` | Allow a chat completions URL (`SBA_LOCAL_AI_CHAT_PATH` resolved against `SBA_LOCAL_AI_BASE_URL`) whose host is not `localhost`, `127.0.0.0/8` or `::1` |
| `SBA_CONTINUATION_SYNTHESIS_MAX_OUTPUT_TOKENS`  | `512`   | `max_tokens` for the model call, when one is made                                                                                                      |
| `SBA_CONTINUATION_SYNTHESIS_MAX_OUTPUT_CHARS`   | `4000`  | Longest reply accepted; a longer reply is rejected as `truncated`                                                                                      |

When enabled, each POST recomputes the deterministic candidates and makes at most one call to the
chat completions URL (with `SBA_LOCAL_AI_ENABLED=true`), using the local client's timeout. It makes
none for a 400 or 404 (unknown candidate) or when the reason is `disabled`,
`remote_model_not_allowed` or `input_over_budget`. That URL is `SBA_LOCAL_AI_CHAT_PATH` resolved
against `SBA_LOCAL_AI_BASE_URL`, exactly as the client calls it, so the loopback rule also refuses
an absolute chat path that names another host. The model sees evidence handles (`[E1]`), never event
IDs, and every captured string passes through export redaction. Input longer than
`SBA_LOCAL_AI_MAX_INPUT_CHARS` (minimum 500) is refused, not elided. The reply is rejected whole
unless it is non-blank, finished with `finish_reason: stop`, within the output bound, cites at least
one handle in square brackets, mentions no handle other than the known ones (any `E` followed by
digits, in any case, bracketed or not, such as `(E9)`, `[E9; E1]` or `[e9]`) and mentions no other
event ID. Failures return `synthesized: null` with one reason: `disabled`,
`remote_model_not_allowed`, `input_over_budget`, `unavailable`, `timeout`, `truncated`,
`invalid_reference` or `empty`. Prompt text and model replies are never logged; a failed call logs
only the exception class. Nothing is cached or retried, and the deterministic prompt is unchanged. A
non-loopback URL with `SBA_CONTINUATION_SYNTHESIS_ALLOW_NON_LOOPBACK=true` sends that evidence to
the configured host.

For an OpenAI-compatible server, set both `SBA_LOCAL_AI_BASE_URL` and `SBA_LOCAL_AI_MODEL`.
Use the server root, since the client adds `/v1/chat/completions`, and copy the actual model ID
from `GET /v1/models`. For example, with Ollama the root is usually `http://localhost:11434`.
The placeholder `local-model` must match a model the server actually serves.

To export summaries, set `SBA_EXPORT_OBSIDIAN_DIR` to the chosen private directory and
restart the recorder. Inspect `GET /api/exports/targets`. After creating a summary, call
`POST /api/sessions/{sessionId}/exports/obsidian` to write the Markdown file. A session
with no summary returns HTTP 409. Enabling an export target does not enable model summaries.

The wrappers have their own environment settings.

| Variable                    | Checked-in default                                  | Purpose                                                                  |
| --------------------------- | --------------------------------------------------- | ------------------------------------------------------------------------ |
| `SBA_SUMMARY_CODEX_BIN`     | `/opt/homebrew/bin/codex`                           | Override with the installed Codex executable                             |
| `SBA_SUMMARY_CODEX_AUTH`    | `auth.json` in the configured Codex state directory | Wrapper credential source; honors `CODEX_HOME` for its default directory |
| `SBA_SUMMARY_CODEX_MODEL`   | Unset                                               | Omit `--model` unless explicitly configured                              |
| `SBA_SUMMARY_CLAUDE_BIN`    | `claude`                                            | Claude executable                                                        |
| `SBA_SUMMARY_CLAUDE_MODEL`  | `claude-opus-4-8`                                   | Wrapper model argument; check support in the installed client/provider   |
| `SBA_SUMMARY_CLAUDE_EFFORT` | `max`                                               | Wrapper effort argument                                                  |

These are source defaults, not a claim that a particular client or provider currently accepts
every model argument. External wrappers require their CLI and credentials in the service context.

The Codex wrapper uses the configured executable directly. On Linux, Intel Macs or npm
installations, set `SBA_SUMMARY_CODEX_BIN` to the absolute path returned by `command -v codex`
in the service account. Supply a readable `auth.json` with `SBA_SUMMARY_CODEX_AUTH` when
needed. An API key alone does not meet the wrapper's file check. The service discards command
stderr. To diagnose a failure, run the wrapper with a short synthetic input in that same
environment, taking care that the chosen provider can receive that input.

### Memory recall

For the default embedding configuration, start an Ollama server on the recorder host,
run `ollama pull nomic-embed-text` there and check `GET /api/tags` on port 11434. Model
downloads need network access. For existing captures, preview with
`POST /api/memory/embeddings/backfill`. After checking the destination and the data it
will receive, `POST /api/memory/embeddings/backfill?apply=true` writes the optional index.
The offline profile disables embedding calls.

SQLite can use cosine search without any extension. To accelerate it, obtain a matching
native loadable extension from the [sqlite-vec releases](https://github.com/asg017/sqlite-vec/releases).
Choose the recorder's OS and architecture, unpack the archive and set `SBA_SQLITE_VEC_PATH`
to the trusted library's absolute path, such as `/opt/sqlite-vec/vec0.dylib` on macOS or
`/opt/sqlite-vec/vec0.so` on Linux. A literal `~` is not expanded. Restart the recorder and
check the vector status in `GET /api/ask/status`. The native library runs inside the recorder.

| Variable                               | Default                  | Purpose                                                                                                          |
| -------------------------------------- | ------------------------ | ---------------------------------------------------------------------------------------------------------------- |
| `SBA_MEMORY_EMBEDDING_ENABLED`         | `true`                   | Enable structured-intent semantic recall; unavailable embeddings leave lexical recall usable                     |
| `SBA_MEMORY_EMBEDDING_URL`             | `http://localhost:11434` | Ollama-compatible memory embedding base URL                                                                      |
| `SBA_MEMORY_EMBEDDING_PATH`            | `/api/embeddings`        | Embedding request path                                                                                           |
| `SBA_MEMORY_EMBEDDING_MODEL`           | `nomic-embed-text`       | Model for structured intent and stored summary vectors                                                           |
| `SBA_MEMORY_EMBEDDING_DIMENSIONS`      | `768`                    | Expected vector dimensions                                                                                       |
| `SBA_MEMORY_EMBEDDING_DOCUMENT_PREFIX` | `search_document: `      | Stored-text prefix, including trailing space; empty disables                                                     |
| `SBA_MEMORY_EMBEDDING_QUERY_PREFIX`    | `search_query: `         | Query prefix, including trailing space; empty disables                                                           |
| `SBA_MEMORY_RECALL_RELEVANCE_FLOOR`    | `0.61`                   | Cosine floor for semantic-only additions; values at or below zero disable it                                     |
| `SBA_RECALL_TELEMETRY_PROJECT_ALIASES` | Empty                    | Comma-separated allowlist of safe declared telemetry project aliases                                             |
| `SBA_SQLITE_VEC_PATH`                  | Empty                    | Optional SQLite native accelerator; empty uses portable Java cosine ranking. PostgreSQL skips extension loading. |

Semantic recall returns Decisions, Handoffs, Observations, Ideas, and Evidence. Projections are lexical-only;
summary vectors are stored but not returned by recall, and the full event corpus is not
semantically indexed. The floor is a dated
measurement, not a universal relevance guarantee; remeasure when the model or corpus changes.

#### Automatic event embeddings

With memory embeddings enabled, a single worker reads new committed positions on SQLite and
PostgreSQL. It sends eligible structured event text to the configured embedding URL. The default
URL uses loopback. The embedding server receives query text, eligible stored text and backfilled
session summaries without an additional export redaction pass. Use a trusted endpoint, especially
for older records that may contain secrets. The offline profile disables memory embeddings.
The first enabled startup sets
its starting position at the current database tip. Explicit backfill remains available for older
records. A subsequent enabled startup resumes its existing interval. Disabling the setting closes
the interval, so events captured during that disabled period stay outside automatic indexing.
Pending work from an earlier enabled interval can resume when the operator re-enables embeddings.

HTTP capture and SSE can complete while the worker waits for the provider. The worker acknowledges a canonical
vector after checking the content hash, configured model, dimensions and stored BLOB length.
The SQLite acceleration index has a separate availability signal. Summary embedding and explicit
backfill retain their existing entry points. CLI reads do not drive the recorder's projection.
A direct CLI ingest keeps synchronous optional embedding for its own newly captured event.

Recovery examines up to 64 committed positions and four due retries per page. An unavailable
provider pauses the worker for 30 seconds, with the retry time saved across restarts. A source
or storage failure retains its commit position for retry, allowing other eligible events to
proceed. After five failed attempts the row remains available for operator inspection. Each
generation holds at most 256 retry rows, including exhausted jobs. At capacity, discovery pauses
and later events retain their original positions until a failure is resolved. The
following read-only query reports both pending retries and exhausted attempts. A successful
explicit embedding backfill can repair a previously failed canonical vector.

Embedding failure logs report the operation and error type. Provider HTTP failures expose
their numeric status. Older application logs and their backups can contain verbatim provider
error bodies written by earlier versions and remain subject to their existing retention.

```sql
SELECT attempts, count(*) AS events
FROM memory_embedding_retries
GROUP BY attempts
ORDER BY attempts;
```

To recheck one exhausted job after repairing its cause, bind the selected generation and commit
position to the following statement in an operator-owned transaction. The worker verifies an
existing canonical vector before making a provider call and clears the retry after success.

```sql
UPDATE memory_embedding_retries
SET attempts = 1, retry_at = 0
WHERE generation = ? AND position = ? AND attempts = 5;
```

### Conditional graph, idea and event facet reads

The default JSON representations of `GET /api/projects/{projectKey}/graph`, `GET /api/ideas` and the whole-corpus
`GET /api/events/facets` views return weak entity tags. The facet endpoint shares validators
for equivalent whole-corpus requests, including `is:all`. Filtered queries and relative time
windows continue to read current data. Other media types and explicit charsets use normal MVC negotiation.
A client can send the previous tag in `If-None-Match` and receive HTTP 304 with an empty body.
Authentication still applies to conditional requests.

Whole-corpus event facets have a separate time-based snapshot on both SQLite and PostgreSQL.
They are fresh for 15 seconds and can be served stale for up to two minutes. Writes do not
invalidate them immediately. This snapshot stores no precompressed copy.

For graph and idea reads on file-backed SQLite, the server retains up to 128 serialized
responses and 16 MiB across the two routes, including identity and gzip bytes. When server compression is enabled for JSON,
a plain gzip offer can reuse a compressed copy for responses from the configured compression
minimum through 8 MiB. Weighted encoding offers, custom user-agent exclusions, and larger
responses use the server's streaming compression. Only one in-memory compressor runs at a
time. Both encodings share a weak entity tag and vary on `Accept-Encoding`.

One read-only SQLite connection checks `PRAGMA data_version` in autocommit mode
to detect changes committed by the server, CLI or another process. It holds no read transaction
between checks. A commit during query execution prevents that result from entering the cache.
With PostgreSQL or private in-memory SQLite, the server computes graph and idea responses
directly. A newly generated graph includes a fresh `generatedAt` timestamp, so its tag can
change even without writes. Expect a full response in that case.

### Ask

When preparing the prompt for the chat model at `SBA_LOCAL_AI_BASE_URL`, Ask masks recognized
credentials in the question and each citation field separately. It masks stored event text
before taking the first 4,000 characters for citation snippets, including for events recorded
before a credential pattern was added. The scan budget is 50,000 characters per source.
This masking is best effort.
Vector search sends the question without redaction to the embedding provider at
`SBA_MEMORY_EMBEDDING_URL`, with the configured query prefix. A remote provider receives
that text. Use the offline profile to avoid model calls, with conflicting environment settings unset.

Ask searches the recorder database. Both retrieval paths exclude explicitly replaced decisions
from citations. To inspect those decisions, use recall with `includeSuperseded=true`.
Ask combines the following results by reciprocal rank.

- **Lexical:** every recorded event, ranked on SQLite by FTS5 `bm25()` over the question's terms
  (any term may match; common question words are dropped). While the full-text index is still
  backfilling, or on PostgreSQL, the same per-term LIKE predicates that search falls back to select
  recent candidates, ranked by how many distinct terms each contains.
- **Vector:** kNN over the embedded structured intent (Decisions, Handoffs, Observations, Ideas,
  Evidence) in the local vector store (sqlite-vec when configured, otherwise brute-force cosine).
  Questions are embedded with the memory embedding settings above, so they share the stored
  vectors' model and query prefix. Neighbours below recall's cosine floor
  (`SBA_MEMORY_RECALL_RELEVANCE_FLOOR`, default `0.61`) are dropped. The floor removes many weak
  matches, but some off-topic ones still pass, so check that a citation is about the question. In a
  [recall test](recall-benchmark.md#with-a-model-running) with the same floor and query prefix, 93 of
  300 off-topic lookups returned something. Ask itself was not measured.

On SQLite each lexical attempt runs under the 2 s read deadline. Questions made of very common
terms can outrun it on a large ledger; Ask then ranks only the newest 100,000 events by bm25, so
older matches drop out of that answer. The SQLite LIKE fallback always reads only the newest 20,000
events, because a rare term would otherwise scan the whole table. If the lexical leg still fails,
the vector leg answers alone: retrieval mode `vector`, marked `degraded`, with the lexical failure as
the status message. With embeddings off as well, mode is `unavailable` and the answer is the no-hit
string below.

With embeddings disabled (`SBA_MEMORY_EMBEDDING_ENABLED=false` or `SBA_ASK_EMBEDDING_ENABLED=false`)
retrieval mode is `lexical`; an embedding failure also falls back to `lexical` and marks the
response `degraded`. The local chat model adds answer synthesis; when retrieval found citations but
synthesis fails, Ask returns those citations with a degraded-synthesis message. When neither leg
finds a matching event the answer is the fixed string "Answer not found in memory." Each citation
carries the event ID, session, source, project path, timestamp, and a snippet cut around the first
matching term. Synthesis sends the question and each citation's title, source path and snippet
(6 citations by default, at most 50 per request; snippets up to 480 characters, cut from any
recorded event: prompts, tool output, every project) to `SBA_LOCAL_AI_BASE_URL`, which has no
loopback guard; keep it local unless you mean that text to leave the machine. `GET /api/ask/status` reports the `lexical`, `embeddings`, `vectors` and
`chat` components.

| Variable                           | Default | Purpose                                                              |
| ---------------------------------- | ------- | -------------------------------------------------------------------- |
| `SBA_ASK_EMBEDDING_ENABLED`        | `true`  | Use the vector leg; the embedding client is `SBA_MEMORY_EMBEDDING_*` |
| `SBA_ASK_DEFAULT_CITATIONS`        | `6`     | Default answer citation count                                        |
| `SBA_ASK_DEFAULT_RETRIEVE_RESULTS` | `10`    | Default retrieval result count                                       |
| `SBA_ASK_ANSWER_MAX_TOKENS`        | `640`   | Answer token budget                                                  |

### Hook environment variables

Capture and recall hooks are opt-in; see [Connect an agent](agent-integration.md) for registration.

| Variable                   | Default                                         | Purpose                                                                                                               |
| -------------------------- | ----------------------------------------------- | --------------------------------------------------------------------------------------------------------------------- |
| `SBA_AGENTIC_URL`          | `http://localhost:8766`                         | Capture/recall service URL                                                                                            |
| `SBA_AGENT_SOURCE`         | Positional source argument, otherwise `unknown` | Capture source override                                                                                               |
| `SBA_CAPTURE_DURABLE`      | `0`                                             | Set `1` to enable the sanitized local outbox; its default URL is numeric-loopback `http://127.0.0.1:8766`             |
| `SBA_CAPTURE_OUTBOX_DIR`   | `~/.blackbox/outbox`                            | Private local capture queue directory                                                                                 |
| `SBA_CAPTURE_HTTPS_ORIGIN` | Unset                                           | Exact normalized HTTPS destination opt-in; must match the selected URL and uses an origin-bound macOS Keychain bearer |
| `SBA_RECALL_WITHIN_HOURS`  | `720`                                           | Recall lookback, 30 days                                                                                              |
| `SBA_RECALL_LIMIT`         | `3`                                             | Maximum hook items                                                                                                    |
| `SBA_RECALL_MAX_CHARS`     | `4000`                                          | Hook context-block budget, separate from MCP's default 24,000-character item-text clamp                               |
| `SBA_RECALL_CLIENT`        | `unknown`                                       | Client label; `--client` takes precedence                                                                             |
| `SBA_RECALL_MODE`          | `history`                                       | `state` reads project broadcasts. The command-line `--mode` takes precedence.                                         |
| `SBA_RECALL_LOG`           | `$HOME/.blackbox/recall.log`                    | Fire log; explicit empty value or `off` disables it                                                                   |
| `SBA_RECALL_PURPOSE`       | `normal`                                        | Declared `normal`, `audit`, or `test` use; other values normalize to `unknown`                                        |
| `SBA_RECALL_PROJECT_ALIAS` | `unknown`                                       | Safe declared alias; must satisfy the format and server allowlist                                                     |

Hook success does not prove persistence or delivery: the bridges deliberately do not fail the
host turn. Legacy direct capture and recall hooks do not attach bearer authentication; setting
server-side `SBA_AUTH_API_TOKEN` does not wire these clients. The optional
[durable capture outbox](durable-capture.md#explicit-https-delivery) supports explicit HTTPS
delivery with a destination-bound credential. Fire logs contain paths and
session identifiers; keep them private. Server [recall telemetry](recall-observability.md) excludes
raw query/result text and does not prove that returned context was read or useful.

## Secure file navigation

Expanded Stream, Browse, Find, and Projects event cards make file references actionable only when
the path belongs to a filesystem-verified Git scope in the project catalog. The browser sends a
`CodeReference` with a `projectKey`, a relative path, and an optional line/column to
`POST /api/open-in-editor` or `POST /api/reveal-in-finder`, so a target is addressed by key plus
relative path rather than by a client-supplied absolute path. The key is a stable, URL-safe encoding
of the catalog root, not a secret: the safety property is the server-side revalidation below, not
path hiding. Paths outside eligible roots remain visible and copyable.

The server revalidates catalog membership, exact-scope confinement, symlinks, file existence, and
line bounds on each request. It invokes only a configured, allowlisted absolute executable with
discrete argv; file contents and event data are never evaluated by a shell. Cursor is the macOS
default, and VS Code uses the same `-g file:line:column` adapter. Finder reveal uses the same
resolver on macOS and a fixed `/usr/bin/open -R` command. Other platforms report that
Finder is unavailable. Typed failures render beside the path.

For a Linux desktop, point `SBA_EDITOR_COMMAND` and `SBA_EDITOR_ALLOWLIST` at the actual
absolute executable, for example `/usr/bin/code` if installed there. The launcher needs a
desktop session and an editor that understands `-g`. The editor defaults assume macOS.

Both actions run on the recorder host. They use the general request and authentication
checks with no separate loopback restriction. `SBA_EDITOR_ENABLED=false` disables the editor
command only. For a shared or headless deployment, block both POST routes at the reverse
proxy if clients should have no access to that desktop.

## Client disconnects

A browser that closes a page, popup, or event stream mid-response is not a server failure. Tomcat's
typed `ClientAbortException` (directly or as a cause of a converter failure) and Spring's
`AsyncRequestNotUsableException` for streams are logged at DEBUG by `ApiExceptionHandler` and get no
response body, since a JSON error envelope cannot be written under an already-set content type such
as `font/woff2`. Enable `logging.level.dev.nathan.sbaagentic.platform.internal.adapter.in.web=DEBUG`
to see them. Plain `IOException`, `EOFException`, and other failures, including ones whose message
mentions a broken pipe or connection reset, still return the typed 500 `internal_error` body and an
ERROR log.

## Schema evolution

There is no migration framework such as Flyway or Liquibase. Spring's `sql.init.mode=always`
reapplies idempotent creation DDL in [`schema.sql`](../src/main/resources/schema.sql) on boot.
`CREATE TABLE IF NOT EXISTS` creates missing tables; it does not update existing table columns.

For existing SQLite databases,
[`RecordingSqlStore.ensureSchema`](../src/main/java/dev/nathan/sbaagentic/recording/internal/adapter/out/sqlite/RecordingSqlStore.java)
inspects `PRAGMA table_info(agent_sessions)` and performs guarded `ALTER TABLE` additions for
`title_rank` and `spawned_by`. Legacy titles receive a protective rank. The PostgreSQL profile
uses [`schema-postgres.sql`](../src/main/resources/schema-postgres.sql) and skips SQLite PRAGMAs,
FTS5 initialization, and native-extension loading. This is not a versioned migration history,
rollback facility, or database synchronization mechanism.

The board retirement adds an idempotent, opt-in retirement migration for both database profiles. Fresh schemas
omit the board; existing databases preserve legacy data unless `SBA_RETIRE_WORKFLOW=true`
(`sba.storage.retire-workflow=true`) is explicitly set. With that flag, startup removes `specs`,
`tasks`, and `task_events` and nulls/drops `session_links.task_id`, while retaining session links
and recorded events, including historical completion Handoffs. Verify a database backup before
enabling retirement. Binary rollback cannot restore the removed task data or its schema;
do not run an old binary against the migrated database. See [retirement notes](board-retirement.md).

SQLite FTS5 is rebuildable. Its triggers maintain the event index during canonical writes. The background backfill
commits up to 512 historical rows per transaction and pauses 2 ms between batches so captures can
use the writer. [Backfill measurements](performance/sqlite-read-pools.md#search-backfill-and-foreground-captures)

If a restore preserved an old search checkpoint but omitted the FTS table, startup recreates the
table and resets its checkpoint together. Search uses the fallback during backfill. If that
backfill stops, the next launch resumes from its last committed batch. An intact FTS table keeps
its existing progress.

Do not run `VACUUM` on the live SQLite database without rebuilding FTS afterward: implicit event
rowids can change. LIKE fallback uses substring matching; it is not identical to FTS5 token-prefix
matching. See [Architecture](architecture.md#local-first-and-model-boundaries).

## Related guides

[Authentication](authentication.md) covers browser sessions, bearer requests, and HTTPS deployment.
[PostgreSQL](postgres-backend.md) covers shared storage and its single-server limits.
[Local writes and search](local-writes.md) covers write paths and checking that a write is searchable.
[Storage diagnostics](storage-diagnostics.md) covers the read-only storage, index-parity, redaction,
and backup health endpoint. [Recall benchmark](recall-benchmark.md) covers the offline recall
quality gate.
The former managed AWS prototype has been retired and is not a running or public service; its
historical design is in [docs/lightsail-prototype.md](lightsail-prototype.md).

## Canonical event chronology indexes

Startup adds three derived expression indexes for global event chronology, session event chronology,
and the human-turn subset. They normalize the stored UTC timestamp only inside index/query keys, with
nine fractional digits and an ordered signed-year encoding; canonical event bytes and existing indexes
remain unchanged. Repeated startup reuses the indexes. The first startup after this upgrade builds them
against existing history, which adds a one-time startup/disk cost and ordinary index maintenance on
subsequent writes. SQLite remains the default.

Feed and session transcript cursors retain their existing wire format. They compare normalized time
and event ID together, so whole-second, fractional and nanosecond events do not disappear when pages
are merged with transcript-file events. A later-arriving older event can appear in a remaining page;
this is keyset navigation, not a frozen database snapshot. Newer arrivals above an already-consumed
cursor require a head refresh, as before.

A disposable 50,000-event SQLite fixture (1% intent, 99% hook events) built all three indexes in
98 ms, adding about 6.0 MiB; repeat initialization took 9 ms. The first page used the ordered index
(80 microseconds); global, session and human deep-page queries used indexed range seeks with no
temporary sort (73–89 microseconds). Retrieving 100 recent intent events through the real recall
adapter took 2.9 ms. These are measured warmed fixture results, not production latency guarantees.
Deployment time, index space and filtered-query cost depend on database size, storage and workload.

SQLite also builds an event-type and normalized-time index for typed recall and a partial
session index for graph milestones. The latter includes older captures identified by their
metadata. The first startup scans event history and computes planner statistics for the two new
indexes inside one transaction. Allow time and disk space for that startup on large databases.
Subsequent startups reuse both indexes. SQLite maintains their entries on writes.

SQLite reserves one connection for writes and unmarked operations. Explicit read-only transactions
use up to four other connections. The reader connections enforce `PRAGMA query_only=ON` and
use deferred transactions. A read inside an existing write transaction stays on the writer and
can see its pending changes. Each reader has an 8 MiB page-cache target, and the writer has a
16 MiB target. Temporary tables are memory-backed. SQLite keeps WAL auto-checkpointing and
defaults to `synchronous=FULL`. Set `SBA_SQLITE_SYNCHRONOUS=NORMAL` to trade some durability for
lower commit latency in WAL mode. A power loss or operating-system crash can then lose recent acknowledged writes.

Read-only SQLite transactions have a two-second wall-clock budget. The transaction manager
unwraps the reader at transaction begin, so the budget can include time before the first SQL
statement. SQLite checks it every 4,096 virtual-machine instructions. A query
that crosses the budget stops, and the HTTP API returns 503 with error type
`sqlite_read_timeout` and `Retry-After: 2`. The deadline applies to SQLite computation.
Connection-pool acquisition and SQLite lock waits have separate timeouts. Writer transactions,
startup migrations and PostgreSQL use their own timeout settings. The Stream feed page and its
filter counts replace this budget with their own, `SBA_STREAM_FEED_DEADLINE` (20 s) and
`SBA_STREAM_COUNT_DEADLINE` (5 s): a cold, large ledger legitimately needs longer for a text walk
with no match or for the meaningful counts. An interrupted feed page also answers 503
`sqlite_read_timeout`; interrupted counts report `reason: "timeout"`.

### Saved braid ownership upgrade

Startup now upgrades saved-meld ownership on both database profiles to support explicitly unassigned
braids. See [saved braids and recovery boundaries](projectless-braids.md) before upgrading existing
storage. Older binaries are unsupported after null-owned braid writes; use forward repair or an
explicitly restored verified backup. This does not attach artifacts to projects or synchronize databases.

## Optional full command output retention

Full command JSON can be retained for newly recorded commands with
`--sba.ingestion.command-retention.full.enabled=true`. The default is disabled.
For a truncated receipt, the recorder stores the already-redacted JSON alongside its event in
the same transaction and sets `metadata.commandReceipt.fullAtCapture` to true. Small, complete
outputs are already part of the event. Fetch `GET /api/events/{id}/command-output` to read an
archived payload. The response uses `application/json` and `Cache-Control: no-store`. Missing,
expired and evicted entries return HTTP 404. The event continues to expose its original receipt
and tail. Replaying a capture
preserves its original expiry.

| Setting                                          | Default and maximum | What it controls                                       |
| ------------------------------------------------ | ------------------- | ------------------------------------------------------ |
| `sba.ingestion.command-retention.full.max-age`   | 30 days (`30d`)     | Time from retention until exact-ID lookup expires      |
| `sba.ingestion.command-retention.full.max-bytes` | 1,073,741,824       | Total UTF-8 bytes of retained JSON across all commands |

The store evicts the oldest retained payloads first when a new one fits only after eviction.
A single payload larger than the configured budget is skipped. Its receipt and earlier payloads
are preserved. Database pages, indexes and the SQLite WAL have separate space requirements.

Expired output becomes unavailable to lookups at its deadline. New writes, startup and an hourly
sweep remove expired payload rows. A recorder that was offline performs cleanup when it starts.
Turning retention off stops new full-output writes. Previously retained payloads continue to
expire. The sweep operates on the optional payload store.

A database backup includes the payloads present at the time of the snapshot. After a restore,
the recorder honors their original expiry timestamps and byte budget. Backup files keep their
own retention schedule. Replaying an acknowledged capture after an eviction preserves its
receipt and tail.

## Tool output retention (preview and pointer)

Old tool events can keep a preview of each long string and reload the full text from the agent's
own transcript. Design, red-team findings and measurements:
[tool output retention](performance/tool-output-retention.md).

A row is trimmed only when all of this holds:

- It is a completed tool call (`PostToolUse` or `PostToolUseFailure`) older than the minimum age.
  Decisions, handoffs, observations, ideas, evidence and projections (by event type or
  `metadata.kind`) and human prompts are never trimmed.
- A string longer than 2,048 characters becomes its first 1,536 and last 512 characters around
  `…[trimmed N chars; full output in transcript]…`. Only strings whose full text appears verbatim
  in a transcript record that names the same tool call are clipped, and only when the stored JSON
  escape style can be reproduced exactly. The JSON keeps its shape: keys, numbers, whitespace and
  every unclipped byte stay as captured. A `text` column that holds JSON (tool events usually
  store a rendering of the output there) has its string values clipped the same way; other `text`
  is clipped as one string.
- A string the capture bridge had already clipped (`…[... <bridge> clipped N chars; replay via …]…`)
  is clipped too when its kept start and end both appear verbatim in the transcript and the part
  between them is at most 1,024 characters. That short part is kept in the trim record, so the
  stored string, notice included, restores exactly.
- `metadata.rawHook.tool_input` and `rawHook.tool_response` are removed when their raw JSON is
  exactly the text of `tool_input_json` or `tool_output_json`. This needs no transcript.
- Before writing, the trimmed row is restored through the same code the load endpoint runs and
  must equal the original byte for byte. Otherwise the row is left alone.

Trim state lives in `event_payload_trims` (one row per event: pointer, and per clipped string its
column, position, length, SHA-256 and kept head and tail lengths), never inside the payload.
Full-text search indexes the trimmed row, so a word that survives only in the omitted middle of
an old output no longer matches.

Pointers come from a nested `metadata.<envelope>.replay` block, top-level `transcript_path` and
`tool_use_id`, `rawHook` (`transcript_path`, `tool_use_id`, `call_id`) or Antigravity's
`hookExtras` (`transcriptPath`, `toolCall.id`, `stepIdx`). Claude evidence includes every
`*.jsonl` under the session folder (subagents, workflow agents) and spilled
`tool-results/` files the transcript names; Codex rollouts compressed to `.jsonl.zst` are read
with the `zstd` command (rows stay untrimmed when it is missing); Antigravity transcripts have no
tool ids, so the hook's `stepIdx` selects the record by `step_index`.

### Loading the full output

`GET /api/events/{id}/tool-output` re-reads the transcript, finds each clipped string by head,
tail, length and SHA-256, and returns the original `text`, `toolInputJson`, `toolOutputJson` and
`metadataJson` with `verified: true`. It answers 404 when the event was not trimmed, 410 with a
`reason` (`missing_file`, `id_not_found`, `not_in_transcript`, `zstd_unavailable`, ...) when the
original cannot be verified any more, and 403 unless the client address, `Host` and any
`Origin` are loopback, because it reads local files. Responses carry `Cache-Control: no-store`.
Transcript paths are resolved through symlinks and must sit under a transcript root. The web
app shows **Load full output** on trimmed events and swaps in the verified value.

Restored text is not redacted. Black Box is a local tool, and transcript redaction is deferred.
The endpoint still returns exactly what was stored, never more: a restore is
accepted only when every clipped string hashes to its recorded SHA-256, so a value that ingest
redacted comes back redacted, with the secret's transcript text never substituted in.

### Settings

The job is off by default. It wakes every minute, runs at most once per `interval`, and skips a
run when more than `quiet-events-per-minute` events arrived in the last minute. It walks rowids
from a stored cursor, reads candidates on the reader pool, reads transcripts outside any
transaction, and writes in IMMEDIATE transactions of at most `batch-rows` rows or
`batch-lock-hold`, each followed by an equal pause. Every write re-checks that the row still
holds the exact values it read. A passive checkpoint runs every `checkpoint-every-batches`
batches, and the run stops while the WAL is larger than `max-wal-bytes`.

| Setting (`sba.retention.tool-output.`) | Default                                                                                                             |
| -------------------------------------- | ------------------------------------------------------------------------------------------------------------------- |
| `enabled`                              | `false` (`SBA_RETENTION_TOOL_OUTPUT_ENABLED`)                                                                       |
| `min-age`                              | `14d` (`SBA_RETENTION_TOOL_OUTPUT_MIN_AGE`), at least `1d`                                                          |
| `interval`                             | `10m`                                                                                                               |
| `batch-rows` / `batch-lock-hold`       | `200` / `50ms`                                                                                                      |
| `checkpoint-every-batches`             | `5`                                                                                                                 |
| `max-wal-bytes`                        | `268435456` (256 MB)                                                                                                |
| `quiet-events-per-minute`              | `120`                                                                                                               |
| `max-rows-per-run`                     | `20000`                                                                                                             |
| `transcript-roots`                     | `~/.claude/projects` and any `~/.claude-*/projects`, `~/.codex/sessions`, `~/.codex/archived_sessions`, `~/.gemini` |
| `zstd-command`                         | `zstd`                                                                                                              |

Trimming runs on SQLite only. A launchd job's `PATH` may not include Homebrew; set
`zstd-command` to `/opt/homebrew/bin/zstd` there. A restore on another machine needs the same
transcripts at the same paths; back them up with the database if that matters.

**Keep the transcripts before you enable trimming.** Once a row is trimmed, the agent's
transcript holds the only full copy of the clipped middle; if the transcript is deleted, that
text is gone for good. Claude Code deletes transcripts after `cleanupPeriodDays`, which defaults
to 30 days, so with default Claude settings a row trimmed at 14 days loses its full output about
two weeks later. Set `cleanupPeriodDays` high (for example `36500`) in each Claude config folder's
`settings.json` (`~/.claude`, and any `~/.claude-<name>`), or back the transcript folders up. When the
job is enabled, the recorder logs a warning at startup for every Claude `projects` root whose
effective `cleanupPeriodDays` is under 365, and `rebuild-trimmed` prints the same warnings and
lists them as `transcriptCleanupWarnings` in its report. Codex and Antigravity keep transcripts
until you delete them; Codex archiving moves a rollout into `~/.codex/archived_sessions`, where
the load endpoint finds it by file name.

### Trimmed rebuild of history

On POSIX filesystems the new rebuilt database and its JSON report start with owner-only
permissions. Choose unused paths for both files. Check the permissions of any earlier rebuild
before using it for cutover. Keep the snapshot and working directory private.

`rebuild-trimmed` applies the same trimming to a whole snapshot offline and writes a new, compact
database. Use a closed, verified copy. Without starting the server, the command checks the
two standard user service locations. It looks for a configured database in the
`spring.datasource.url` system property, then `SPRING_DATASOURCE_URL`, then `SBA_DATASOURCE_URL`,
using the first nonblank value. Without an override, the recorder defaults to `./sba-agentic.db`.
The check compares file identity, including links. SQLite `file:` URLs can contain spaces or use `//localhost`.
If the command cannot parse the address or the URL names a remote host, it stops before opening
the snapshot. It refuses the live files and a snapshot with a nonempty WAL. A snapshot can keep
the name `sba-agentic.db`. A live file at an undeclared custom path cannot always be identified.
The working copy is kept in a private directory and removed on success or error.

```bash
# Dry run (the default): what would be trimmed, nothing written.
java -Xmx12g -jar target/black-box-0.6.0.jar rebuild-trimmed --snapshot=/path/to/verified-copy.db

# Build and verify a new database from the snapshot copy.
java -Xmx12g -jar target/black-box-0.6.0.jar rebuild-trimmed --snapshot=/path/to/verified-copy.db \
  --apply --output=/path/to/trimmed.db [--sample=1000] [--threads=6] [--min-age=14d]
```

`--apply` clones the snapshot (an APFS clone where possible), drops the full-text index and its
triggers on the clone, trims every eligible row in parallel (transcripts read once each),
rebuilds the full-text index through the application's own resumable backfill, compacts with
`VACUUM INTO`, sets WAL mode, runs `ANALYZE`, and verifies the result against the snapshot: event
counts per source and type, every event at the same rowid, untrimmed rows and every other table
byte-identical, intent never trimmed, a complete full-text index, `integrity_check`,
`foreign_key_check`, and a random sample of trimmed rows restored exactly from their
transcripts. The report prints as JSON and is saved next to the output as
`<output>.report.json`; the exit code is 2 when any check fails.

Automatic cutover supports only an unauthenticated macOS launchd recorder. It uses
`launchctl` and verifies the result with an unauthenticated status check and event write.
Keep authentication enabled on servers that require it. On those servers and on Linux,
stop after the offline rebuild. Plan a separate migration that preserves intervening writes.

Swapping a rebuild in for the live database requires the owner's approval at the time.

1. Install the dirty-row log on the live database **before** taking the snapshot:
   `rebuild-trimmed --install-dirty-log --live=<db> --confirm-live-write`. Triggers then record
   every later update and delete of `agent_events`.
2. Take and verify the snapshot, then run `--apply` with `--output` in the live database's own
   directory.
3. `rebuild-trimmed --cutover --live=<db> --rebuilt=<new.db> --confirm=<build id from the report>
--swap-live-database --launchd-label=<label> --launchd-plist=<plist> --url=http://127.0.0.1:8766`
   refuses to run without every one of those flags, a passing verification and a snapshot that
   had the dirty-row log. It tests hard-link support in the same directory before stopping
   the job. If the volume cannot create hard links, plan an offline migration that preserves
   intervening writes. Cutover reserves the rebuild first. It stops the job, waits for the
   database and its sidecars to close, then reserves the live file too. It releases both
   [server locks](#sqlite-server-startup) before any restart, including after a failed swap.
   It checkpoints both databases, merges events added since the snapshot,
   replays updates and deletes logged since then and copies all other ordinary tables,
   including tables added after the snapshot. It removes application triggers while copying
   and restores them in creation order. It checks integrity and foreign keys, drains the rebuilt
   WAL, checks for file holders again and prints the backup path.
4. The command takes an exclusive SQLite lock on the original, compares it with the merged
   database and holds the lock through creation of the hard link at
   `<db>.pre-trim-<timestamp>` and atomic replacement of the live path. A nonempty rollback
   journal or a WAL that cannot be drained stops the swap. Leave other clients closed until
   the command restarts the job and verifies `/api/status` and one capture.

Leave the dirty log intact until cutover. The rebuild records the last sequence in its
snapshot and a checksum of those log entries. Cutover refuses a changed log prefix.
An upgrade that filled keys before the snapshot therefore leaves the new trims in place.
A rebuild made without a sequence boundary still replays the entire log.

The final comparison checks event counts, rowids and all event columns except individual
fields marked as clipped or deduplicated in a trim record. It checks every live trim record
and permits new trims. Both dirty-log triggers must exist. The command compares table, index,
view and trigger definitions, checks each copied table in both directions and preserves the
`sqlite_sequence` counters for ordinary tables.
The full-text check covers event rowids and count. Individual postings, index progress,
the dirty log, rebuild metadata and SQLite statistics are outside the table comparison.

The recorder recreates the vector revision counter and its triggers at startup. With
sqlite-vec enabled it also rebuilds `memory_vec` from the canonical embeddings.
The offline command omits those caches, the native index’s backing tables and their
`sqlite_sequence` counters. It needs no native extension. An unsupported virtual table or
duplicate rows without a distinguishing key stop cutover before the recorder is stopped.
The error names the table. A changed schema may require a new snapshot.

If only lock cleanup fails after replacement, the command warns about the leftover file
and still restarts and verifies the recorder. If replacement fails, the command checks
or restores the original before restarting. If recovery fails, the recorder stays off
and the error names the kept file. Do not overwrite a
different file that has appeared at the live path. After resolving a failure before replacement,
retry with the same `--rebuilt` and build ID. The merge rebuilds the tail from the original
snapshot boundary each time. If the newest event in the snapshot was deleted and its rowid
reused, the swap refuses to proceed and you need a new snapshot.
Once replacement succeeds, `--rebuilt` has become the live
file. Resolve a startup or health check failure there without rerunning the swap.

The lock connection uses a private hard link named `.cutover-lock-<uuid>` so it cannot
remove a new writer’s WAL when it closes. A kill can leave that link and its empty
sidecars in the database directory. With clients stopped, confirm it points to the live
or kept original before unlinking it. Never open the link as a separate database.
Preserve any nonempty sidecar for recovery.

After an interruption, check the live and printed backup paths **before** starting the job.
If they still refer to the same file, writes through either name change both. Keep the job off
and remove the extra link only after confirming both names identify the same original. A job
configured to start on login may start again on reboot.
