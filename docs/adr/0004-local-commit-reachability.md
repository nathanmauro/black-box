# Local commit reachability for a tentacle

Command output receipts preserve the result accepted by the recorder. A submitter supplies the
tool input, output and session identity. An accepted event can also arrive from an offline queue
after the original command ran. Those facts cannot establish that a Git operation occurred after
a tentacle opened.

The verifiable local condition is that a pinned commit became reachable from one direct local
branch ref. Its identity consists of the tentacle ID, exact broadcast version and stored project
scope. The operator must explicitly map that scope to a local worktree root. A path from a
capture or an alias lookup cannot select a repository.

At arm time, resolve the registered real worktree and common Git directory, confirm a complete
local graph, then record the source commit and the target ref's current commit. The target must
still exclude the source. Bind the observation to an opaque fingerprint of the worktree path,
real common directory and its filesystem identity. The source and baseline remain immutable for
that tentacle version.

At check time, require the same tentacle version, repository identity and direct local ref.
Read the target OID, require it to descend from the armed baseline, test the pinned source for
ancestry and re-read the target and repository identity. A successful check proves reachability
at that observed tip. A different observed tip needs its own check. Cherry-picks and squash
merges can have matching content without including the pinned source in their ancestry.
PR state, who performed the change and which command produced it require separate evidence.

The verifier uses fixed Git arguments with a two-second total deadline and optional locks,
replacement objects, lazy object fetching and transport protocols disabled. It requires local
Git support for those flags, a stable filesystem identity and a normal worktree root.
Shallow repositories, promisor or partial repositories, object alternates, grafts, indirect refs,
missing objects, removed refs and target histories diverging from the baseline are ineligible.

The operator can enable two explicit HTTP actions through Spring configuration. The default
keeps both routes and their proof table uninstalled on a fresh database. Use the stored
broadcast project scope as the map key, including Spring's brackets around keys containing a
slash. The worktree value is a path on the recorder host. For example:

```yaml
sba:
  broadcasts:
    local-ref:
      enabled: true
      repositories:
        '[/projects/example]': /srv/repos/example
```

First create a tentacle through `POST /api/broadcasts` and keep its returned `id` and `updatedAt`.
Send `POST /api/broadcasts/{id}/local-ref/arm` with `expectedUpdatedAt`, the exact `ref` and a full
`sourceCommit`. The response includes `projectScope`, an opaque `repositoryId` and the pinned
`baselineCommit`. A repeat returns the same arm.
A second source or ref for the same version returns 409. Sensitive refs that the configured
ingestion redactor would change are ineligible.

Send `POST /api/broadcasts/{id}/local-ref/check` with just `expectedUpdatedAt`. An eligible tip
that still excludes the source returns 200 with null `observedTip` and `resolvedAt`. Once the
source is reachable, both fields identify the recorded proof. An unavailable repository or stale
generation returns 409. Both actions inherit the configured API authentication and browser
write protections. The proof response uses `Cache-Control: no-store`.

The closure and proof commit together on SQLite and PostgreSQL. A repeat returns the original
observed tip. A refreshed tentacle needs a new arm. Reopening a cleared key creates a new
tentacle ID and leaves the earlier proof attached to its original row. Captures and background
jobs never trigger checks. The fixtures use only temporary repositories.
