#!/usr/bin/env bash
# Build separately so a local check preserves any source or bundle changes under review.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
output="$(mktemp -d)"
trap 'rm -rf -- "$output"' EXIT
bundle="$(cd "$output" && pwd)/static"

npm --prefix "$root/frontend" run build -- --outDir "$bundle"
if ! diff -qr "$root/src/main/resources/static" "$bundle"; then
    echo "Rebuild the packaged frontend with npm --prefix frontend run build." >&2
    exit 1
fi
