#!/usr/bin/env bash
# Schedule this wrapper after configuring the destination and passphrase file.
# See docs/database-recovery.md for configuration and dry-run instructions.
set -euo pipefail

config="${SBA_BACKUP_CONFIG:-$HOME/.config/blackbox/nightly-backup.env}"
if [[ -f "$config" ]]; then
    # shellcheck disable=SC1090
    source "$config"
elif [[ -n "${SBA_BACKUP_CONFIG:-}" ]]; then
    printf '%s\n' 'backup_config_missing' >&2
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SOURCE_DB="${SBA_BACKUP_SOURCE:-$HOME/.local/share/sba-agentic/sba-agentic.db}"
EXTRA_DB="${SBA_BACKUP_EXTRA_SOURCE-}"
EXTRA_LABEL="${SBA_BACKUP_EXTRA_LABEL:-additional-nightly}"
LOCAL_DIR="${SBA_BACKUP_LOCAL_DIR:-$HOME/.local/share/sba-agentic/backups/nightly}"
REMOTE_DIR="${SBA_BACKUP_REMOTE_DIR:?Set SBA_BACKUP_REMOTE_DIR to the offsite directory}"
DRIVE_ROOT="${SBA_BACKUP_DRIVE_ROOT:-$REMOTE_DIR}"
PASSPHRASE_FILE="${SBA_BACKUP_PASSPHRASE_FILE:?Set SBA_BACKUP_PASSPHRASE_FILE to the passphrase file}"
KEEP_REMOTE="${SBA_BACKUP_KEEP_REMOTE:-3}"
KEEP_LOCAL="${SBA_BACKUP_KEEP_LOCAL:-1}"
DRY_RUN="${SBA_BACKUP_DRY_RUN:-0}"

log() {
    printf '%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*"
}

fail() {
    log "FAILED: $1"
    if [[ -n "${SBA_BACKUP_FAILURE_HOOK:-}" ]]; then
        "$SBA_BACKUP_FAILURE_HOOK" "Black Box nightly backup failed: $1" >/dev/null 2>&1 || true
    fi
    exit 1
}

args=(
    backup
    --database "blackbox-nightly=$SOURCE_DB"
    --local-dir "$LOCAL_DIR"
    --offsite-dir "$REMOTE_DIR"
    --passphrase-file "$PASSPHRASE_FILE"
    --keep-local "$KEEP_LOCAL"
    --keep-offsite "$KEEP_REMOTE"
)

if [ -n "$EXTRA_DB" ]; then
    args+=(--database "$EXTRA_LABEL=$EXTRA_DB")
fi

if [ "$DRY_RUN" = "1" ]; then
    result="$(python3 "$SCRIPT_DIR/blackbox_offsite_backup.py" "${args[@]}")" ||
        fail "$(printf '%s' "$result" | tr -d '\n')"
    log "dry run $result"
    exit 0
fi

[ -d "$DRIVE_ROOT" ] || fail "drive_not_mounted"
# Under set -e a bare mkdir failure would exit before fail, without an alert.
umask 077
mkdir -p "$LOCAL_DIR" "$REMOTE_DIR" || fail "backup_dir_unavailable"

log "backup start"
result="$(python3 "$SCRIPT_DIR/blackbox_offsite_backup.py" "${args[@]}" --execute)" ||
    fail "$(printf '%s' "$result" | tr -d '\n')"
log "done $result"
