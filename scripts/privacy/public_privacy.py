#!/usr/bin/env python3
"""Check indexed text and filenames before publishing. Never print the matched value."""

import functools
import hashlib
import os
import re
import subprocess
import sys
from urllib.parse import unquote

# Digests identify the known private tool and issue prefix without adding the terms to this repo.
PRIVATE_TOOL = "1f4f4954cb64b1723252fd0090cc461eaf0162bbea0bb541402961e68104c5b7"
PRIVATE_WORKSPACE = "ead3f225ce49dd96960f26ba5d8e2610eb448dd38e6587aa42e72c2032810bef"
PRIVATE_TRACKER = "d919a100ce6b45524d415d52d088d5817587c6dd8c3691b03b8063c44d043523"
LEGACY_WIRE_FIELD = "97247fa3195a2170a8385484d285058baebc86a59d7ab9de5c061863e017ece0"
WIRE_READERS = {
    "scripts/hooks/sba-agent-hook.sh",
    "scripts/test-agent-hook.sh",
    "src/main/java/dev/nathan/sbaagentic/recording/internal/adapter/out/sqlite/RecordingSqlStore.java",
}
HOME = re.compile(r"(?<![\w.-])/(users|home)/([\w.+~-]+)", re.I)
EXAMPLE_USERS = {"sample", "example", "private", "user"}
SERVICE_USERS = {"node", "blackbox"}
PERSONAL_EMAIL = re.compile(
    r"[\w.+%-]+@(?:gmail|googlemail|icloud|me|hotmail|outlook|yahoo)\.com\b", re.I
)
WORD = re.compile(r"[a-zA-Z_][a-zA-Z_0-9]*")
NAME_PARTS = re.compile(
    r"(?<![a-z0-9])(?=([a-z]+)(?:[ _-]+([a-z]+))?(?![a-z0-9]))", re.I | re.ASCII
)
TICKET = re.compile(r"\b([a-zA-Z]{2,12})-\d+\b")


@functools.lru_cache(maxsize=16384)
def fingerprint(word):
    return hashlib.sha256(word.lower().encode("ascii")).hexdigest()


def violations(path, text):
    text = unquote(text).replace(r"\/", "/")
    findings = set()
    for platform, user in HOME.findall(text.lower()):
        if user not in EXAMPLE_USERS and not (platform == "home" and user in SERVICE_USERS):
            findings.add("workstation home path")
    if PERSONAL_EMAIL.search(text):
        findings.add("personal email address")
    if any(fingerprint(prefix) == PRIVATE_TRACKER for prefix in TICKET.findall(text)):
        findings.add("private issue reference")
    for first, second in NAME_PARTS.findall(text):
        if fingerprint(first) == PRIVATE_WORKSPACE or (
            second and fingerprint(first + second) == PRIVATE_WORKSPACE
        ):
            findings.add("private workspace name")
            break
    for word in WORD.findall(text):
        if path in WIRE_READERS and fingerprint(word) == LEGACY_WIRE_FIELD:
            continue
        if any(fingerprint(part) == PRIVATE_TOOL for part in word.split("_")):
            findings.add("private tool name")
            break
    return findings


def scan():
    failed = False
    paths = subprocess.check_output(["git", "ls-files", "--cached", "-z"]).split(b"\0")
    hidden = set()
    for raw_path in paths:
        if raw_path and violations("", os.fsdecode(raw_path)):
            print("Private value in tracked filename", file=sys.stderr)
            hidden.add(raw_path)
            failed = True
    # -I excludes binary blobs. NUL separators keep paths containing spaces or colons intact.
    command = ["git", "grep", "--cached", "-I", "-n", "-z", "--no-color", "-e", "."]
    result = subprocess.run(command, stdout=subprocess.PIPE, check=False)
    if result.returncode not in (0, 1):
        return result.returncode
    for entry in re.finditer(rb"([^\0]+)\0([0-9]+)\0([^\n]*)\n", result.stdout):
        raw_path, line, raw_text = entry.groups()
        path = os.fsdecode(raw_path)
        findings = violations(path, raw_text.decode("utf-8", errors="replace"))
        if findings:
            label = "<tracked filename>" if raw_path in hidden else ascii(path)
            print(f"{label}:{int(line)}: {', '.join(sorted(findings))}", file=sys.stderr)
            failed = True
    return int(failed)


if __name__ == "__main__":
    sys.exit(scan())
