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

Any persisted resolution must compare-and-set the same open tentacle ID and version, and store
the observed tip in the same database transaction. A repeated check can return that proof. A
refresh, new row with the same key or change to the armed condition requires a fresh generation.
An incoming receipt could wake a verifier, but only an independent Git observation establishes
the local fact. The fixture exercises two temporary worktrees without reading a configured
operator repository.
