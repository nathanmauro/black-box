#!/bin/sh
# Extract raw input and output JSON only from a deliberately prepared synthetic database.
# These files are tracked. Never supply a personal or production database.
set -eu
if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then
    printf 'Usage: %s <synthetic-database-path>\n' "$0" >&2
    exit 64
fi
umask 077
SNAP_DIR="$(mktemp -d)"
trap 'rm -rf "$SNAP_DIR"' EXIT
trap 'exit 1' HUP INT TERM
SNAP="$SNAP_DIR/fixtures-snapshot.db"
OUT="frontend/src/lib/presenters/__fixtures__"

# Use an encoded read-only URI and SQLite's backup API, avoiding dot-command quoting.
python3 - "$1" "$SNAP" <<'PYTHON'
from contextlib import closing
from pathlib import Path
import sqlite3
import sys

uri = Path(sys.argv[1]).resolve().as_uri() + "?mode=ro"
with closing(sqlite3.connect(uri, uri=True)) as source, closing(sqlite3.connect(sys.argv[2])) as copy:
    source.backup(copy)
PYTHON

for tool in Bash Edit Write Read apply_patch; do
    file="$SNAP_DIR/$(printf '%s' "$tool" | tr '[:upper:]' '[:lower:]').json"
    sqlite3 -json "$SNAP" "
    SELECT tool_name AS toolName, event_type AS eventType,
           tool_input_json AS toolInputJson, tool_output_json AS toolOutputJson
    FROM agent_events
    WHERE tool_name = '$tool'
      AND tool_input_json IS NOT NULL
      AND length(coalesce(tool_input_json, '')) BETWEEN 40 AND 4000
      AND length(coalesce(tool_output_json, '')) < 8000
    ORDER BY observed_at DESC
    LIMIT 3;" >"$file"
    [ -s "$file" ] || printf '[]\n' >"$file" # sqlite3 -json emits nothing (not []) for empty results
done

mkdir -p "$OUT"
for file in "$SNAP_DIR"/*.json; do
    mv "$file" "$OUT/"
    echo "wrote $OUT/${file##*/}"
done
