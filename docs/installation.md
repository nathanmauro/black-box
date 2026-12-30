# Install Black Box

Black Box is a single Java process that serves the web UI, REST API, and MCP endpoint on
`http://127.0.0.1:8766`. SQLite holds its canonical history by default; live database sidecars and
optional outbox or gateway state need separate care when [backing up](database-recovery.md).
This guide covers three ways to get it running, platform support, and what data can leave your machine.

## Choose a path

| Path                                    | Use it when                                                                    | Needs                                                         |
| --------------------------------------- | ------------------------------------------------------------------------------ | ------------------------------------------------------------- |
| [Release JAR](#run-the-release-jar)     | You want the last published build without cloning the repository               | Java 21+                                                      |
| [Source build](#build-from-source)      | You want the current `main` branch, the hook scripts, or the service templates | JDK 21+, Git, `curl`, `unzip`                                 |
| [Isolated demo](#try-the-isolated-demo) | You want to see capture and recall work before connecting a real agent         | Source checkout, JDK 21+, Bash, `curl`, `unzip`, `jq`, `lsof` |

The `0.6.0` build packages `target/black-box-0.6.0.jar` ([v0.6.0 release notes](releases/v0.6.0.md)).
The earlier published [v0.2.0](releases/v0.2.0.md) JAR (`sba-agentic-0.2.0.jar`, 2026-09-20) predates
the task-board retirement and later UI/recall changes. The README screenshots are from 2026-12-13, just before
`0.6.0`; the navigation now also has a Board link.

The JAR includes the built UI and runs without Node.js. Install Node for frontend development
and the optional [browser smoke check](authentication.md).
See [frontend standards](frontend-standards.md) for setup.

## Platform support

| Capability                                      | macOS                                            | Linux                          | Windows                                                  |
| ----------------------------------------------- | ------------------------------------------------ | ------------------------------ | -------------------------------------------------------- |
| Run the server JAR (Java 21)                    | Supported                                        | Supported                      | Not qualified; see [manual command](#windows-unverified) |
| Build from source with Maven                    | Supported (primary development platform)         | Supported (CI runs on Ubuntu)  | Not qualified                                            |
| `scripts/quickstart.sh` and `scripts/demo.sh`   | Supported                                        | Supported (bash, `jq`, `lsof`) | Not supported natively                                   |
| Background service                              | `launchd` template and `scripts/deploy-local.sh` | `systemd --user` unit template | None supplied                                            |
| Capture and recall hooks (`scripts/hooks/*.sh`) | Supported                                        | Supported                      | Not supported natively (bash, `jq`, Python `fcntl`)      |
| Durable hook outbox to a loopback server        | Supported                                        | Supported                      | Not supported                                            |
| Durable outbox to an HTTPS server               | Supported (bearer read from macOS Keychain)      | Not available                  | Not available                                            |
| macOS companion panel (`companion/macos`)       | Supported                                        | Not applicable                 | Not applicable                                           |

"Not qualified" means it is not covered by this repository's documented qualification or CI.
The manual Windows JAR command below is a starting point that still needs verification on Windows.
The shell scripts and hooks assume a POSIX shell, and the durable outbox uses Python `fcntl` file
locking, which Windows Python does not provide.

## Check Java

Run `java -version` in the terminal where you will start Black Box. Use Java 21 or newer.
If the command is missing or the JAR reports `UnsupportedClassVersionError`, check which
Java that terminal uses with `command -v java`.

On Ubuntu 24.04, run `apt-get update` as an administrator, then install one of these.

- For the JAR, run `apt-get install openjdk-21-jre-headless`.
- For source, run `apt-get install openjdk-21-jdk-headless git curl unzip`.

Check `java -version` again. For a source build check `javac -version` too.

## Run the release JAR

Download `black-box-0.6.0.jar` and `SHA256SUMS` from the
[v0.6.0 release](https://github.com/nathanmauro/black-box/releases/tag/v0.6.0) (or `sba-agentic-0.2.0.jar`
for v0.2.0) into one directory, then verify and start it:

```bash
shasum -a 256 -c SHA256SUMS        # macOS; on Linux use: sha256sum -c SHA256SUMS
java -jar black-box-0.6.0.jar --spring.profiles.active=offline
```

Leave the terminal open. Once the server starts, open <http://127.0.0.1:8766> and check
<http://127.0.0.1:8766/api/status>. The `storage` section gives event and session counts.
Press Ctrl+C to stop the server. Start it from the same directory next time.

If the port is in use, check whether Black Box is already running. **Stop 0.6.0 before
upgrading.** That release has no SQLite startup guard. With two current source builds on
the same Mac or Linux host, a second server [checks the database file](operations.md#sqlite-server-startup)
even on a different port. If it is busy, the message names the file and the process using it.

To run a separate copy, use a different data directory and a free port, for example
`SBA_PORT=8797 java -jar black-box-0.6.0.jar --spring.profiles.active=offline`.
Use that same port in the browser, client setup and hooks.

The `offline` profile makes no model or external calls. Sessions with
a qualifying handoff can use it as their summary and recall stays lexical. The 0.6.0 JAR also
uses compacted transcripts for other sessions. Current source builds leave them unchanged. Without it, the 0.6.0 JAR tries embeddings at `localhost:11434` during
recall; JARs up to v0.4.0 also schedule a summary through the default external Codex wrapper
when one is present (see [data leaving your machine](#data-leaving-your-machine)). The database is
created as `sba-agentic.db` in the current directory, so start the JAR from a stable directory or
set `SBA_DATASOURCE_URL=jdbc:sqlite:/path/to/blackbox/sba-agentic.db`.

The release JAR does not include the repository's `scripts/` directory: no hooks, summary wrappers,
or service templates. Clone the repository at the matching release tag if you want those to match
the release.

### SQLite cannot load its native library on Linux

If startup ends with `UnsatisfiedLinkError` for `org.sqlite.core.NativeDB`, check whether the
Java temporary directory is mounted with `noexec`. SQLite loads a native library there.
Choose a private directory on a filesystem that permits this. For example, if your home
directory permits it, run these commands from the directory with the JAR.

```bash
mkdir -m 700 "$HOME/black-box-tmp"
java -Djava.io.tmpdir="$HOME/black-box-tmp" -jar black-box-0.6.0.jar --spring.profiles.active=offline
```

Create the directory once. Keep the Java option on subsequent starts.

### Windows (unverified)

This is a manual, untested equivalent for PowerShell. Compare the printed hash with the line for the
JAR in `SHA256SUMS` yourself.

```powershell
Get-FileHash .\black-box-0.6.0.jar -Algorithm SHA256
java -jar .\black-box-0.6.0.jar --spring.profiles.active=offline
```

## Build from source

On a first build, the wrapper downloads Maven and dependencies from Maven Central. The
`-q` flag hides progress. Omit it to see the downloads. The build is done when the command
exits successfully and the JAR is in `target/`.

```bash
git clone https://github.com/nathanmauro/black-box.git
cd black-box
./mvnw -q -DskipTests package
java -jar target/black-box-0.6.0.jar --spring.profiles.active=offline
```

The wrapper CLI needs `python3` on your `PATH` to find the JAR for commands such as
`./scripts/blackbox start --offline`, `init`, and `export-adr`. Remote `doctor --url=…` also
needs `python3` to read the response. Both remote `doctor` and `status` use `curl`.

The `offline` profile
disables external summary scripts, local model calls, memory/Ask embeddings, and continuation
synthesis in a single flag (equivalent to setting `SBA_SUMMARY_BACKEND=local`,
`SBA_LOCAL_AI_ENABLED=false`, `SBA_MEMORY_EMBEDDING_ENABLED=false`, and
`SBA_ASK_EMBEDDING_ENABLED=false`).

Environment variables and command-line settings can override profile values. Clear existing
summary, model and embedding overrides before relying on `offline` for a disconnected run.

Run `./mvnw test` for the backend suite. Never run `./mvnw package` in a checkout whose JAR a running
service is using: packaging replaces the file under the live process.
[Operations](operations.md#run-as-a-service) explains how to run and update a service safely.

## Export decisions for review

Run `./scripts/blackbox export-adr --project=/path/to/repo` to preview up to 50 recent decisions
from the last year. Superseded decisions are included unless you pass
`--include-superseded=false`. Review the redacted preview before adding `--apply`.
The default destination is `docs/adr` under the project. Black Box recognizes 0.6.0 exports by
the numbered heading and source event id on each decision, and by the heading and export line
on the index. Running `--apply` again overwrites edits inside these files, so use
`--output=/path/to/empty-directory` to compare versions first. An unrecognized file, directory
or symbolic link at any target stops the export before it writes and the error names the target.

The preview lists recognized files under `wouldOverwrite` when their contents differ from the
planned Markdown, including edits to `DECISIONS.md`. It cannot distinguish local edits from
changes to the recorded decisions. The list is empty in the applied report.

The preview and applied report list earlier files under `staleFiles` when a title, number or
selection changes. If an old filename contains a recognized credential, the report keeps its
number and masks the rest. Review those files separately. The exporter never deletes them.

## Try the isolated demo

From a source checkout:

```bash
./scripts/quickstart.sh
```

The quickstart checks prerequisites, builds the JAR, starts a server on a throwaway demo database,
seeds a short cross-agent story, and prints a recall result. Model and embedding calls are
disabled for the demo, and it never touches an existing database. On macOS it opens the UI in your
browser; elsewhere it prints the URL. `./scripts/demo.sh` is the same demo without the prerequisite
report. Both leave the demo server running and print its PID so you can stop it; set
`SBA_DEMO_PORT` if another Black Box already uses port 8766.

## Data leaving your machine

Black Box stores its data locally, but some optional features send text elsewhere. Local storage
is not a promise that nothing leaves the machine.

- **One-flag offline mode (`--spring.profiles.active=offline` or `./scripts/blackbox start --offline`).**
  The `offline` profile disables summary model calls, memory embeddings, Ask embeddings and
  continuation synthesis.
- **Builds since 0.5.0 disable model-generated summaries by default.** A terminal event
  (`SessionEnd`, `Stop`, or `SubagentStop`) can save a qualifying handoff as the session summary.
  Set `SBA_SUMMARY_BACKEND=external` to opt into a summary command. The bundled
  [Codex wrapper](../scripts/summarize-with-codex.sh) sends transcript text to the Codex CLI and its
  provider. Published JARs up to v0.4.0 default to this external mode.
- **"Local" model endpoints are whatever you point them at.** `SBA_SUMMARY_BACKEND=local` calls
  `SBA_LOCAL_AI_BASE_URL` (default `http://localhost:1234`, for LM Studio or another
  OpenAI-compatible server). Recall embeddings call `SBA_MEMORY_EMBEDDING_URL` (default
  `http://localhost:11434`, an Ollama-style endpoint). If you point either at a remote host, text
  goes there. Set **both** `SBA_SUMMARY_BACKEND=local` and `SBA_LOCAL_AI_ENABLED=false` to disable
  summary model calls. Disabling local AI has no effect on an
  external summary command. `SBA_MEMORY_EMBEDDING_ENABLED=false` disables memory embeddings, and
  recall and Ask stay lexical. Ask embeds questions through the same memory embedding endpoint;
  `SBA_ASK_EMBEDDING_ENABLED=false` keeps Ask lexical even while recall uses embeddings.
- **Ask answer synthesis sends recorded event text to `SBA_LOCAL_AI_BASE_URL`.** Since 0.6.0 Ask
  cites any recorded event (prompts, tool output, every project) and posts the question with each
  citation's title, source path and a snippet of up to 480 characters (6 citations by default) to
  that chat endpoint. Nothing leaves the machine with the default `localhost` URL; a remote URL
  receives those snippets. `SBA_LOCAL_AI_ENABLED=false` turns synthesis off and Ask returns
  citations only.
- **Optional integrations send what you configure them to send**, such as an authenticated HTTPS
  deployment or the [ChatGPT gateway](chatgpt-mcp.md).

Capture, browsing, lineage, search, lexical recall, and Ask retrieval work with no model and no
external service. The full
variable list is in [Operations: configuration](operations.md#configuration).

## Security defaults

The server binds to `127.0.0.1` and has no authentication by default. Anything on the machine that
can reach the port can read and write your history. Before binding to another interface, enable the
[authentication boundary](authentication.md) and put HTTPS in front of it.

A new database file is readable by your user only, and the service templates apply the same to logs
and exports. An installation made before this keeps its permissions; tighten them with `chmod 600` on
the database file and its `-wal` and `-shm` files.

It accepts `localhost`, IPv4 loopback addresses (`127.0.0.0/8`) and IPv6 loopback (`[::1]`). To reach
it by another name, list that name in [`SBA_ALLOWED_HOSTS`](operations.md#host-names).

## Next steps

- [Connect an agent](agent-integration.md): register the MCP endpoint in Claude Code or Codex, and
  optionally install capture and recall hooks.
- [Operations](operations.md): run as a `launchd` or `systemd` service, Docker, and every
  configuration variable.
- [PostgreSQL backend](postgres-backend.md): an optional shared database. It is a separate canonical
  store with no SQLite synchronization and supports one API instance.
- [Database recovery](database-recovery.md): back up and restore before upgrades.
- [Companion](companion.md): the ambient `/companion` view and macOS menubar panel.
