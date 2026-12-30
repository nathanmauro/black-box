# PostgreSQL backend

Black Box keeps SQLite as its default local database. The optional `postgres` Spring profile uses
PostgreSQL through the same capture, recall, project, and session-lineage APIs. Choose one
authoritative server for shared clients; this profile does not synchronize a local SQLite database
with a cloud PostgreSQL database.

In short:

- **Separate canonical store.** A PostgreSQL deployment starts its own history. Nothing is copied
  from, merged with, or synchronized to a SQLite database.
- **One API instance.** Run exactly one Black Box server against a given PostgreSQL database; multiple
  API replicas are not supported (see [behavior and limits](#behavior-and-limits) below).
- **Network exposure needs authentication.** Enable [authentication](authentication.md) and HTTPS
  before clients reach the server over a network.

## Configuration

Set these variables in the service's secret/configuration system before starting the existing JAR
or container:

| Variable                          | Purpose                                                                                                    |
| --------------------------------- | ---------------------------------------------------------------------------------------------------------- |
| `SPRING_PROFILES_ACTIVE=postgres` | Select the PostgreSQL driver, schema, and SQL behavior.                                                    |
| `SBA_DATASOURCE_URL`              | JDBC URL, such as `jdbc:postgresql://database:5432/blackbox`. Add the TLS options appropriate to the host. |
| `SBA_DATASOURCE_USERNAME`         | Database user; defaults to `blackbox`.                                                                     |
| `SBA_DATASOURCE_PASSWORD`         | Database password; defaults to empty, not an embedded credential.                                          |
| `SBA_DATASOURCE_POOL_SIZE`        | Maximum connections; defaults to 8.                                                                        |

The PostgreSQL profile excludes SQLite connection properties, SQLite-specific migrations, FTS5
creation, and native extension loading. Startup creates the canonical tables and indexes if absent. It does not import
history or change an existing SQLite database. Database credentials need permission to create the
schema's tables and indexes on first startup. Upgrading an existing database also requires
permission to alter and update `agent_events` for [event projects](project-continuity.md#which-project-keeps-an-entry). Opting into legacy data retirement with
`SBA_RETIRE_WORKFLOW=true` also requires permission to alter `session_links` and drop the retired task tables; see
[retirement and upgrade notes](board-retirement.md).

Schedule the first upgrade while other writers are stopped. PostgreSQL takes a share
lock while building indexes. A project hash index handles paths of any length. A
smaller index lets timeline counts skip entries that never appear on the timeline.

The index on event type, observation time and ID covers type names up to 512 characters.
Longer custom names still work. On 300,000 synthetic events, the index took 1.1 seconds
and 32 MiB to build. Finding the latest 50 Decisions took 0.04 ms instead of 0.56 ms.
Inserting 10,000 rows took 363 ms instead of 298 ms. Read and write times
are medians from four trials on PostgreSQL 16. After rolling back to an older server,
you can reclaim this index's space with `DROP INDEX IF EXISTS idx_agent_events_type_chronology_v1`.

For a core deployment without model services, set `SBA_LOCAL_AI_ENABLED=false`,
`SBA_MEMORY_EMBEDDING_ENABLED=false`, and `SBA_SUMMARY_BACKEND=none`; Ask then stays lexical.
PostgreSQL has no FTS5 index, so search and Ask's lexical leg use per-term LIKE scans over the
canonical tables.

## Cloud image startup contract

`Dockerfile.cloud` has a stricter startup contract than the ordinary JAR. Its entrypoint refuses to
launch Java until `SPRING_PROFILES_ACTIVE=postgres`, an explicit `jdbc:postgresql://host/database`
URL, nonempty `SBA_DATASOURCE_USERNAME` and `SBA_DATASOURCE_PASSWORD`, and `SBA_AUTH_ENABLED=true`
are present. Supply separate generated `SBA_AUTH_PASSWORD` and `SBA_AUTH_API_TOKEN` secrets as
described in [authentication](authentication.md). `SBA_AUTH_SECURE_COOKIES` may be unset (the secure
default) or `true`; the cloud image rejects `false` and empty values. The application still checks
credential quality before serving requests.

Inject secrets through the deployment's protected environment. Do not pass command arguments to
this image: its entrypoint accepts none. It prevents Java option environment overrides, alternate
Spring configuration/profile inputs and JSON configuration (including relaxed case/dot/underscore
spellings), the entire competing `SPRING_DATASOURCE_*`
namespace (including pool connection and JNDI settings, and relaxed spelling variants) and `SBA_STORAGE_BACKEND` from reaching Java. Unsupported settings are rejected; dotted or hyphenated environment names may instead be removed by the platform shell before the guard runs. Use the documented `SBA_DATASOURCE_*` settings;
the PostgreSQL profile selects the backend. Startup loads only the packaged `application.yml` and
its PostgreSQL profile; mounted working-directory configuration files are excluded.
The guard prints setting names, never secret values,
and execs Java with the image's fixed memory limits. This prevents accidental configuration drift;
an operator who replaces the entrypoint or image still controls the process.

TLS termination, a private internal listener and database TLS are deployment responsibilities.
The gate does not provision them. The ordinary JAR and local launcher retain their SQLite and
loopback defaults; this cloud-only guard does not change local operation.

## Behavior and limits

- Capture, structured lexical recall, project aliases, timelines, saved synthesis, and session
  lineage retain their public contracts. Historical completion Handoffs remain normal events.
- Timestamp and JSON columns retain their original text. PostgreSQL timestamp types are not used to
  avoid rounding the nanosecond precision in existing event history. Embeddings retain their
  float32 binary representation in a `BYTEA` column.
- Free-text event feeds use the existing bounded LIKE fallback. FTS5 token-prefix matching and LIKE
  substring matching differ; free-text facet counts report unavailable without the native index.
- Optional semantic recall uses Java cosine ranking over the canonical embedding table. No pgvector
  extension is required. This is a correctness baseline, not a claim of large-corpus vector speed.
- Use one API replica initially. In-process alias coordination and SSE ownership still require it.
- Durable stream positions use a short singleton-row write lock in each capture transaction.
  This serializes append commit order across sessions; a receipt replay adds no position. See
  [stream recovery](durable-stream-recovery.md) for migration and cursor compatibility.
  Adding PostgreSQL alone does not provide multi-replica safety.
- Transcript-file hydration, editor integration, and export paths remain server-local. The profile
  does not upload transcript files or migrate machine configuration.

The JDBC repositories retain their existing package locations to keep this change narrow. Small
module-local dialect helpers handle the differing SQL; there is no duplicate PostgreSQL repository
implementation.

## Verification

The ordinary `mvn test` suite exercises SQLite and skips opt-in PostgreSQL contract checks
when `SBA_POSTGRES_TEST_URL` is absent. CI supplies a disposable PostgreSQL 16 service and rejects
a skipped PostgreSQL contract class.
To exercise PostgreSQL, first start a disposable PostgreSQL instance, then set:

```bash
export SBA_POSTGRES_TEST_URL='jdbc:postgresql://127.0.0.1:5432/blackbox_test'
export SBA_POSTGRES_TEST_USERNAME='blackbox_test'
# Set SBA_POSTGRES_TEST_PASSWORD through your test environment.
mvn -Dtest=PostgresBackendContractTest,AuthenticatedPostgresConsumerContractTest test
```

The two classes above create randomly named `bb_contract_...` or `bb_auth_contract_...` schemas,
use them for real HTTP servers, close the servers, and drop only those schemas. The database role
needs CREATE SCHEMA permission. The full suite also runs `EvidencePostgresHttpMcpTest`, which uses
its own random `bb_evidence_...` schema and verifies Evidence capture, recall and Idea links, and
`ContinuationPostgresApiTest`, which uses a random `bb_continuation_...` schema for the
continuation prompt checks.

For those fixtures, set an explicit port in the JDBC URL (1–65535), using `127.0.0.1` or
`localhost`, database `blackbox_test` and username `blackbox_test`. Port 5432 is an example;
another explicitly provisioned disposable server port is supported equally inside and outside CI.
URL query parameters, user information and fragments are rejected. Before creating or deleting
its schema, each fixture checks the observed database, user and server port against those settings.
Port forwarding that changes the observed server port is not supported. Optionally set
`SBA_POSTGRES_TEST_EXPECTED_DATA_DIRECTORY` to the disposable server's exact `data_directory`;
a mismatch also stops the fixture before schema changes. These checks do not make a live database
a safe test target: provision a disposable instance first.

Use a disposable database. Checks cover restart persistence, capture/recall, redaction, project
queries, nanosecond ordering, aliases, saved synthesis, session lineage, and canonical embeddings
without native extensions. The opt-in retirement migration also applies to PostgreSQL: see
[retirement and upgrade notes](board-retirement.md) before upgrading an existing database.

`AuthenticatedPostgresConsumerContractTest` composes the current consumer paths on one authenticated
server: anonymous and wrong-token read/write denial, bearer-only requests without session cookies,
idempotent capture/replay, full tool input/output and provenance retrieval, bounded MCP discovery
with source follow-through, MCP capture/recall, exact project isolation, Decision replacement/history,
SSE event delivery and a scheduled heartbeat, and persistence plus idempotent replay after restart.
Model services are disabled. This is a direct loopback service check; it does not
prove managed-proxy buffering/timeouts, TLS, browser or phone use, OAuth, migration, or backup/restore.

Run the cloud startup guard without a JVM or database:

```bash
python3 -B -m unittest discover -s scripts/cloud -p 'cloud_entrypoint_test.py'
```

The [database recovery guide](database-recovery.md) covers explicit schema snapshots and a
disposable restore contract. That contract also needs compatible `pg_dump` and `pg_restore`
executables on `PATH`; CI installs PostgreSQL 16 clients and requires the restore checks to run.

`./scripts/verify.sh` includes that offline guard. Export the PostgreSQL fixture variables above
before running it to include the same database contracts required by CI. The cloud image's Docker
build context admits only built `target/*.jar` files and the one required entrypoint script.

### Saved braid ownership upgrade

Startup now upgrades saved-meld ownership on both database profiles to support explicitly unassigned
braids. See [saved braids and recovery boundaries](projectless-braids.md) before upgrading existing
storage. Older binaries are unsupported after null-owned braid writes; use forward repair or an
explicitly restored verified backup. This does not attach artifacts to projects or synchronize databases.

An unreadable metadata document supplies no project path. The upgrade preserves its
original text. Project recall and Decision replacement use the stored key, so a bad
document cannot interrupt either lookup.
