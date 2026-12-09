#!/usr/bin/env python3
"""Count answer exposure in a local historical pilot without emitting its contents."""

import argparse
import json
import os
import re
import subprocess
import sys
from collections import Counter
from pathlib import Path

REVISION = re.compile(r"(?<![A-Za-z0-9])[a-f0-9]{7,40}(?![A-Za-z0-9])")


def git(repo, arguments, data=None):
    env = dict(os.environ, GIT_NO_LAZY_FETCH="1", GIT_OPTIONAL_LOCKS="0", GIT_TERMINAL_PROMPT="0")
    return subprocess.run(
        ["git", "-C", str(repo), *arguments],
        input=data,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        env=env,
        check=False,
    )


def resolve(repos, token):
    if not REVISION.fullmatch(token):
        return None
    matches = {}
    for repo in repos:
        found = git(repo, ["show", "-s", "--format=%H %ct", token + "^{commit}"])
        if found.returncode == 0:
            sha, epoch = found.stdout.decode("ascii").strip().split()
            matches[sha] = (repo, sha, int(epoch))
    return next(iter(matches.values())) if len(matches) == 1 else None


def includes_literal(commit, expected):
    # Use stdin so answer keys never appear in the process table or diagnostics.
    if not expected or any(c in expected for c in "\r\n\0"):
        return None
    repo, sha, _ = commit
    result = git(
        repo,
        ["grep", "--no-textconv", "-q", "-F", "-f", "-", sha, "--"],
        (expected + "\n").encode("utf-8"),
    )
    if result.returncode not in (0, 1):
        raise ValueError("Git evidence unavailable")
    return result.returncode == 0


def audit(document, repos):
    tasks = document["manifest"]["tasks"]
    if not isinstance(tasks, list) or not tasks:
        raise ValueError("Missing frozen cases")
    counts = Counter()
    for task in tasks:
        counts["development_cases"] += 1
        cutoff = float(task["cutoff_epoch"])
        revisions = set(REVISION.findall(task["as_of"]))
        worker = resolve(repos, next(iter(revisions))) if len(revisions) == 1 else None
        if worker:
            counts["resolved_worker_revisions"] += 1
            counts["worker_revisions_after_cutoff"] += worker[2] > cutoff
        counts["cases_with_registered_handoff_id"] += bool(task.get("event_id"))
        for fact in task["facts"]:
            answer = fact["expected"]
            counts["facts"] += 1
            counts["facts_literal_in_shared_context"] += (
                answer.casefold() in task["shared_context"].casefold()
            )
            if worker:
                found = includes_literal(worker, answer)
                counts["facts_worker_tree_checked"] += found is not None
                counts["facts_literal_in_worker_tree"] += found is True
            references = (
                resolve(repos, token) for token in set(REVISION.findall(fact["evidence"]))
            )
            earlier = [ref for ref in references if ref and ref[2] <= cutoff]
            observations = [includes_literal(ref, answer) for ref in earlier]
            counts["facts_pre_cutoff_evidence_tree_checked"] += any(
                v is not None for v in observations
            )
            counts["facts_literal_in_pre_cutoff_evidence_tree"] += any(
                v is True for v in observations
            )
    return dict(sorted(counts.items()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--frozen", required=True, type=Path)
    parser.add_argument("--repo", action="append", required=True, type=Path)
    args = parser.parse_args()
    try:
        with args.frozen.open(encoding="utf-8") as stream:
            result = audit(json.load(stream), args.repo)
    except (OSError, ValueError, KeyError, TypeError):
        print("Unable to qualify the local pilot evidence.", file=sys.stderr)
        return 1
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
