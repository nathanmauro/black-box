#!/usr/bin/env bash
#
# replay-open-loops.sh - replay handoffs under each set of open-loop rules and print the table.
#
# Captures a recorded history again, in memory, through the real handoff capture service: as it was
# recorded, with every loop carried forward, with loop ids and the set-aside ledger, and with capped
# carrying. The database is opened read-only and the report holds counts, never a loop's words.
# Without --db it replays a small invented history.
#
# Usage:
#   scripts/replay-open-loops.sh [--db FILE] [--until ISO-INSTANT] [--hours N]
#       [--checkpoint-pattern REGEX] [--flag-pattern REGEX] [--similarity 0.6] [--report FILE]
#
# --until defaults to now with --db. Point --db at a backup copy, not at a database in use.

set -euo pipefail

repo_dir="$(cd "$(dirname "$0")/.." && pwd)"
report="$repo_dir/target/open-loop-replay.md"
args=()
db=""
until_time=""

while [[ $# -gt 0 ]]; do
    case "$1" in
    --db)
        db="${2:?--db needs a value}"
        shift 2
        ;;
    --until)
        until_time="${2:?--until needs a value}"
        shift 2
        ;;
    --hours | --checkpoint-pattern | --flag-pattern | --similarity)
        args+=("-Dsba.replay.${1#--}=${2:?$1 needs a value}")
        shift 2
        ;;
    --report)
        report="${2:?--report needs a value}"
        shift 2
        ;;
    -h | --help)
        sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'
        exit 0
        ;;
    *)
        echo "unknown argument: $1" >&2
        exit 2
        ;;
    esac
done

if [[ -n "$db" ]]; then
    [[ -f "$db" ]] || { echo "no such database: $db" >&2; exit 2; }
    # Compare sidecar names against the file SQLite opens, even before those files exist.
    db="$(cd -P "$(dirname "$db")" && pwd -P)/$(basename "$db")"
    while [[ -L "$db" ]]; do
        target="$(readlink "$db")"
        [[ "$target" == /* ]] || target="$(dirname "$db")/$target"
        db="$(cd -P "$(dirname "$target")" && pwd -P)/$(basename "$target")"
    done
    args+=("-Dsba.replay.db=$db")
    until_time="${until_time:-$(date -u +%Y-%m-%dT%H:%M:%SZ)}"
fi
if [[ -n "$until_time" ]]; then
    args+=("-Dsba.replay.until=$until_time")
fi
case "$report" in
/*) ;;
*) report="$PWD/$report" ;;
esac

# The shell removes the previous report and truncates its log before Java reads any rows.
if [[ -n "$db" ]]; then
    for input in "$db" "$db-wal" "$db-shm" "$db-journal"; do
        for output in "$report" "$report.log"; do
            if [[ "$output" -ef "$input" ]] ||
                [[ "${output##*/}" == "${input##*/}" && "$(dirname "$output")" -ef "$(dirname "$input")" ]]; then
                echo "Choose a report and log separate from the database and its sidecars." >&2
                exit 2
            fi
        done
    done
fi

mkdir -p "$(dirname "$report")"
rm -f "$report"
status=0
"$repo_dir/mvnw" -q -f "$repo_dir/pom.xml" test \
    -Dtest=OpenLoopReplayTest \
    -Dsurefire.failIfNoSpecifiedTests=false \
    -Dsba.replay.report="$report" \
    ${args[@]+"${args[@]}"} >"$report.log" 2>&1 || status=$?

if [[ -f "$report" ]]; then
    cat "$report"
fi
if [[ $status -ne 0 ]]; then
    echo "replay failed (exit $status); Maven output: $report.log" >&2
    grep -E "AssertionError|Expecting|expected|\[ERROR\]" "$report.log" | head -20 >&2 || true
fi
exit "$status"
