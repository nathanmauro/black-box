"""Rehearse the trimmed rebuild on a rowid slice of a recorder copy. Never touches the live DB.

usage: python3 -I rehearse_trimmed_rebuild.py SOURCE_DB OUT_DIR FIRST_ROWID LAST_ROWID

SOURCE_DB must be a copy (an APFS clone of a verified snapshot is free); it is opened read-only.
Builds three fresh databases from the rowid slice, each with the source's indexes and a filled
FTS5 table: full.db (verbatim), dedup.db (rawHook keys that equal stored columns removed, which
is lossless) and trim.db (tool payloads whose transcript pointer resolves replaced by previews).
Reports sizes, timings and pointer coverage. See docs/performance/tool-output-retention.md.
"""

import hashlib
import json
import os
import re
import sqlite3
import subprocess
import sys
import time
from pathlib import Path

INTENT_TYPES = {"decision", "handoff", "observation", "idea", "evidence", "projection"}
TOOL_TYPES = {"posttooluse", "post_tool_use", "posttoolusefailure"}
PREVIEW_HEAD = 1536
PREVIEW_TAIL = 512
TEXT_KEEP = 2048
FTS_EXTRA = (
    "substr(coalesce(tool_output_json, ''), 1, 6000) || ' ' || "
    "substr(coalesce(metadata_json, ''), 1, 4000) || ' ' || "
    "substr(coalesce(tool_input_json, ''), 1, 2000)"
)


def pointer(source, meta):
    raw = meta.get("rawHook") if isinstance(meta.get("rawHook"), dict) else {}
    extras = meta.get("hookExtras") if isinstance(meta.get("hookExtras"), dict) else {}
    path = meta.get("transcript_path") or raw.get("transcript_path") or extras.get("transcriptPath")
    tool_id = meta.get("tool_use_id") or raw.get("tool_use_id") or raw.get("call_id")
    if not tool_id and isinstance(extras.get("toolCall"), dict):
        tool_id = extras["toolCall"].get("id")
    step = extras.get("stepIdx")
    if not path:
        return None

    return {"path": path, "toolUseId": tool_id, "stepIdx": step, "source": source}


ID_PATTERN = re.compile(
    rb'toolu_[A-Za-z0-9]+|exec-[0-9a-f-]{36}|call_[A-Za-z0-9_]+|"step_index": ?"?([0-9]+)'
)


class TranscriptIndex:
    """Reads each transcript (plus its session folder) once and keeps only the tool ids in it."""

    def __init__(self):
        self.ids = {}
        self.bytes_read = 0

    def _scan(self, blob, found):
        self.bytes_read += len(blob)
        for match in ID_PATTERN.finditer(blob):
            found.add(match.group(1).decode() if match.group(1) else match.group(0).decode())

    def _load(self, path):
        if path in self.ids:
            return self.ids[path]
        found = None
        for candidate in (path, path + ".zst"):
            if not os.path.exists(candidate):
                continue
            found = set()
            if candidate.endswith(".zst"):
                try:
                    blob = subprocess.run(
                        ["zstd", "-dcq", candidate], capture_output=True, check=False
                    ).stdout
                except FileNotFoundError:
                    raise SystemExit("Install zstd to read compressed transcripts.") from None
            else:
                with open(candidate, "rb") as handle:
                    blob = handle.read()
            self._scan(blob, found)
            break
        base = path[: -len(".jsonl")] if path.endswith(".jsonl") else None
        if found is not None and base and os.path.isdir(base):
            # Subagents and workflow agents write their own transcripts under the session folder.
            for folder, _, names in os.walk(base):
                for name in names:
                    if name.endswith((".jsonl", ".txt", ".json")):
                        with open(os.path.join(folder, name), "rb") as handle:
                            self._scan(handle.read(), found)
        self.ids[path] = found

        return found

    def resolves(self, ptr):
        found = self._load(ptr["path"])
        if found is None:
            return "missing_file"
        if ptr["toolUseId"] and ptr["toolUseId"] in found:
            return "ok"
        if ptr["stepIdx"] is not None and str(ptr["stepIdx"]) in found:
            return "ok"

        return "id_not_found"


def preview(value):
    if value is None or len(value) <= PREVIEW_HEAD + PREVIEW_TAIL:
        return value
    digest = hashlib.sha256(value.encode("utf-8")).hexdigest()

    return json.dumps(
        {
            "blackboxPreview": 1,
            "bytes": len(value.encode("utf-8")),
            "sha256": digest,
            "head": value[:PREVIEW_HEAD],
            "tail": value[-PREVIEW_TAIL:],
        },
        separators=(",", ":"),
    )


def create_schema(source, target, with_indexes):
    rows = source.execute(
        "SELECT type, name, sql FROM sqlite_master WHERE sql IS NOT NULL "
        "AND name NOT LIKE 'event_fts%' AND name NOT LIKE 'sqlite_%' "
        "AND tbl_name IN ('agent_events', 'agent_sessions')"
    ).fetchall()
    if not with_indexes:
        for kind, name, sql in rows:
            if kind == "table":
                target.execute(sql)
    else:
        for kind, name, sql in rows:
            if kind == "index":
                target.execute(sql)
        target.execute(
            "CREATE VIRTUAL TABLE event_fts USING fts5(text, tool_name, extra, content='', contentless_delete=1)"
        )


def build(source_path, out_path, first, last, trim, report, dedup=False):
    source = sqlite3.connect(Path(source_path).resolve().as_uri() + "?mode=ro", uri=True)
    session_ids = {
        r[0]
        for r in source.execute(
            "SELECT DISTINCT session_id FROM agent_events WHERE rowid BETWEEN ? AND ?",
            (first, last),
        )
    }
    if not session_ids:
        raise SystemExit("No events in that rowid range. Choose a slice containing events.")
    os.close(os.open(out_path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600))
    target = sqlite3.connect(out_path)
    target.execute("PRAGMA journal_mode=OFF")
    target.execute("PRAGMA synchronous=OFF")
    create_schema(source, target, with_indexes=False)
    started = time.monotonic()
    columns = [r[1] for r in source.execute("PRAGMA table_info(agent_sessions)")]
    marks = ", ".join("?" for _ in columns)
    for sid in session_ids:
        row = source.execute("SELECT * FROM agent_sessions WHERE id = ?", (sid,)).fetchone()
        target.execute(f"INSERT INTO agent_sessions VALUES ({marks})", row)

    event_columns = [r[1] for r in source.execute("PRAGMA table_info(agent_events)")]
    index_of = {name: i for i, name in enumerate(event_columns)}
    marks = ", ".join("?" for _ in range(len(event_columns) + 1))
    transcripts = TranscriptIndex()
    stats = {
        "rows": 0,
        "trimmed": 0,
        "intent_kept": 0,
        "no_pointer": 0,
        "missing_file": 0,
        "id_not_found": 0,
    }
    for row in source.execute(
        "SELECT rowid, * FROM agent_events WHERE rowid BETWEEN ? AND ? ORDER BY rowid",
        (first, last),
    ):
        rowid, values = row[0], list(row[1:])
        stats["rows"] += 1
        if dedup:
            stats.setdefault("raw_keys_dropped", 0)
            meta_text = values[index_of["metadata_json"]]
            meta = json.loads(meta_text) if meta_text else {}
            raw = meta.get("rawHook") if isinstance(meta, dict) else None
            if isinstance(raw, dict):
                stored = {
                    "tool_input": values[index_of["tool_input_json"]],
                    "tool_response": values[index_of["tool_output_json"]],
                }
                for key, column in stored.items():
                    if key in raw and column is not None and json.loads(column) == raw[key]:
                        del raw[key]
                        stats["raw_keys_dropped"] += 1
                if "prompt" in raw and raw["prompt"] == values[index_of["text"]]:
                    del raw["prompt"]
                    stats["raw_keys_dropped"] += 1
                values[index_of["metadata_json"]] = json.dumps(meta, separators=(",", ":"))
        if trim:
            event_type = (values[index_of["event_type"]] or "").lower()
            meta_text = values[index_of["metadata_json"]]
            meta = json.loads(meta_text) if meta_text else {}
            kind = str(meta.get("kind", "")).lower() if isinstance(meta, dict) else ""
            if event_type in INTENT_TYPES or kind in INTENT_TYPES:
                stats["intent_kept"] += 1
            elif event_type in TOOL_TYPES and isinstance(meta, dict):
                ptr = pointer(values[index_of["source"]], meta)
                verdict = transcripts.resolves(ptr) if ptr else "no_pointer"
                if verdict == "ok":
                    stats["trimmed"] += 1
                    meta.pop("rawHook", None)
                    meta["blackboxTranscript"] = ptr
                    values[index_of["metadata_json"]] = json.dumps(meta, separators=(",", ":"))
                    values[index_of["tool_output_json"]] = preview(
                        values[index_of["tool_output_json"]]
                    )
                    values[index_of["tool_input_json"]] = preview(
                        values[index_of["tool_input_json"]]
                    )
                    text = values[index_of["text"]]
                    if text and len(text) > TEXT_KEEP:
                        values[index_of["text"]] = text[:TEXT_KEEP] + "\n[preview]"
                else:
                    stats[verdict] += 1
        target.execute(
            f"INSERT INTO agent_events (rowid, {', '.join(event_columns)}) VALUES ({marks})",
            [rowid] + values,
        )
    target.commit()
    copied = time.monotonic()
    create_schema(source, target, with_indexes=True)
    target.execute(
        f"INSERT INTO event_fts(rowid, text, tool_name, extra) SELECT rowid, coalesce(text, ''), "
        f"coalesce(tool_name, ''), {FTS_EXTRA} FROM agent_events"
    )
    target.commit()
    indexed = time.monotonic()
    target.execute("ANALYZE")
    target.commit()
    check = target.execute("PRAGMA quick_check").fetchone()[0]
    target.close()
    stats.update(
        {
            "copy_s": round(copied - started, 1),
            "index_fts_s": round(indexed - copied, 1),
            "bytes": os.path.getsize(out_path),
            "transcript_mb_read": round(transcripts.bytes_read / 1e6),
            "quick_check": check,
        }
    )
    report[os.path.basename(out_path)] = stats


def main():
    source_path, out_dir, first, last = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
    os.makedirs(out_dir, exist_ok=True)
    for name in ("full.db", "trim.db", "dedup.db"):
        path = os.path.join(out_dir, name)
        if os.path.lexists(path):
            raise SystemExit(f"Output already exists: {path}. Choose a fresh output directory.")
    report = {"slice": [first, last]}
    build(source_path, os.path.join(out_dir, "full.db"), first, last, False, report)
    build(source_path, os.path.join(out_dir, "trim.db"), first, last, True, report)
    build(source_path, os.path.join(out_dir, "dedup.db"), first, last, False, report, dedup=True)
    report["bytes_per_row_dedup"] = report["dedup.db"]["bytes"] // report["dedup.db"]["rows"]
    full, trim = report["full.db"], report["trim.db"]
    report["bytes_per_row_full"] = full["bytes"] // full["rows"]
    report["bytes_per_row_trim"] = trim["bytes"] // trim["rows"]
    print(json.dumps(report, indent=1))


if __name__ == "__main__":
    main()
