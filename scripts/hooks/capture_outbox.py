#!/usr/bin/env python3
"""Opt-in sanitized event outbox; loopback HTTP or explicitly authorized HTTPS."""
import argparse
import datetime
import fcntl
import hashlib
import heapq
import http.client
import ipaddress
import json
import math
import os
from pathlib import Path
import re
import signal
import sqlite3
import ssl
import stat
import subprocess
import sys
import time
import uuid

SANITIZER_VERSION = 1
MAX_PAYLOAD = 1024 * 1024
MAX_QUEUE_BYTES = 64 * 1024 * 1024
MAX_QUEUE_ROWS = 10000
MAX_SCAN_CHARS = 50000
MAX_NODES = 20000
MAX_DEPTH = 32
MAX_KEY_CHARS = 256
MAX_ACK_BYTES = 4096
DB_NAME = "outbox.sqlite3"
LOCK_NAME = "sender.lock"
REPAIR_NAME = "repair.json"
REDACTED = "[REDACTED]"
CLIPPED = " …[truncated]"
SECRET_WORDS = ("apikey", "secret", "token", "passwd", "password", "authorization", "credential", "privatekey")
IDENTITY_KEYS = frozenset(("source", "clientsessionid", "sessionid", "parentclientsessionid", "agentid",
                           "agenttype", "turnid", "eventtype", "role", "cwd", "toolname", "path", "filepath",
                           "filename", "repo", "repository", "worktree"))
PRIVATE_BEGIN = re.compile(r"-----BEGIN [^\r\n-]{0,80}PRIVATE KEY-----", re.I)
PRIVATE_END = re.compile(r"-----END [^\r\n-]{0,80}PRIVATE KEY-----", re.I)
# Mask arrows within a sequence of credential assignments.
ASSIGNMENT = re.compile(
    r"""(?:(?<![A-Za-z0-9_-])|(?<=\\[nrt])|(?<=\\u003[dDeE]))(\\{1,15}"|["']?)"""
    r"""([A-Za-z0-9_-]+)\1(\s*(?:(=>|=\\{1,15}u003[eE])|=|:|\\{0,15}"\s*:|\\{1,15}u003[dD])\s*)"""
)
FLAG = re.compile(
    r"(?:(?<![A-Za-z0-9_-])|(?<=\\[nrt]))(--[A-Za-z0-9_.-]{1,128})(?:[ \t]|\\+t)+(?![ \t=:])"
)
LIST_FLAG = re.compile(
    r"""(?<!\\)(\\{0,15}"|')(--[A-Za-z0-9_.-]{1,128})\1"""
    r"""(?:\s|\\+[nrt])*,(?:\s|\\+[nrt])*(?=\1(?!-))"""
)
SECRET_FLAG = re.compile(
    r"--(?!no-)(?:[a-z0-9]+[._-])*(?<!page[._-])(?<!next[._-])(?<!continuation[._-])"
    r"(?<!starting[._-])(?<!sync[._-])"
    r"(?:api[_-]?key|private[_-]?key|token|secret|passwd|password|passphrase|authorization)",
    re.I,
)
FLAG_DESCRIPTION = re.compile(
    r"(?:--|[<>|&;)#]|(?:flag|option|for|to|or|and|with|is|support|string|value)(?=\s|[.,;)]|$))"
)
HORIZONTAL = r"(?:[ \t]|\\+t)"
BREAK = r"(?:[\r\n]|\\+[nr])"
BASIC_LINE = re.compile(
    BREAK + "+" + HORIZONTAL + r"""*[A-Za-z0-9+/]+={0,2}(?=$|[\r\n\\"',}\]])"""
)
AUTH_SCHEME = re.compile(r"(basic|bearer)[ \t]+", re.I)
FOLDED_SCHEME = re.compile(
    r"(?:\\+t)*(bearer|basic(?=" + HORIZONTAL + "|" + BREAK + "+" + HORIZONTAL + "))"
    + HORIZONTAL + "*" + BREAK + r"(?:\s|\\+[nrt])*(?=[a-z0-9._~+/=-])", re.I
)
BETWEEN = re.compile(r"""(?:[\s,;&"'}\]]|\\[nrt"'])*\\?""")
HEADER_SCHEME = re.compile(r"(?:\\+t)*([A-Za-z0-9!#$%&'*+.^_`|~-]+)" + HORIZONTAL + "+")
QUOTES = re.compile(r"""\\+["']?|["'\r\n]""")
AUTH_PARAM = re.compile(r"""[A-Za-z0-9_.-]+[ \t]*=>?[ \t]*(?![=>\s,}\]])""")
AUTH_VALUE = re.compile(r"""(?:\[REDACTED\]|[^\s,;}\]"'])+""")
AUTH_COMMA = re.compile(r"""[ \t]*,[ \t]*""")
BEARER = re.compile(r"\bbearer\s+([A-Za-z0-9._~+/=-]+)", re.I)
BEARER_VALUE = re.compile(r"(?:\s|\\+[nrt])+([A-Za-z0-9._~+/=-]+)")
# Keep provider examples shared with RedactionServiceTest in capture-redaction-v1.json.
GENERATED = r"(?=[a-z_-]{0,64}[A-Z0-9])"
TOKEN_CHAR = re.compile(r"[A-Za-z0-9_./+=-]")
PARTIAL_PROVIDER = re.compile(
    r"\b(?:sk-|gh[pousr]_|xox[baprs]-|github_pat_|AKIA|ASIA|A3T[A-Z0-9]|"
    r"glpat-|npm_|[rs]k_(?:live|test)_|AIza|xapp-|eyJ|xoxe-|glrt-|whsec_|GOCSPX-|hf_)"
)
PROVIDERS = (
    re.compile(r"\b(?:AKIA|ASIA|A3T[A-Z0-9])[A-Z0-9]{16}\b"),
    re.compile(r"\bgh[pousr]_[A-Za-z0-9]{36,}\b"),
    re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}\b"),
    re.compile(r"\bsk-[A-Za-z0-9_-]{20,}\b"),
    re.compile(r"\bxox[baprs]-[A-Za-z0-9-]{10,}\b"),
    re.compile(r"\bxapp-" + GENERATED + r"[A-Za-z0-9-]{10,}"),
    re.compile(r"\bxoxe-" + GENERATED + r"[A-Za-z0-9_-]{10,}"),
    re.compile(r"\b(?:glrt-|whsec_|GOCSPX-)" + GENERATED + r"[A-Za-z0-9_-]{16,}"),
    re.compile(r"\bhf_" + GENERATED + r"[A-Za-z0-9]{20,}"),
    re.compile(r"\bglpat-" + GENERATED + r"[A-Za-z0-9_-]{20,}"),
    re.compile(r"\bnpm_" + GENERATED + r"[A-Za-z0-9]{36}\b"),
    re.compile(r"\b[rs]k_(?:live|test)_" + GENERATED + r"[A-Za-z0-9]{16,}"),
    re.compile(r"\bAIza[A-Za-z0-9_-]{35}"),
    re.compile(
        r"(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{16,}"
    ),
)


class OutboxError(Exception):
    """Contains a fixed diagnostic code only, never an event or filesystem value."""


def key_kind(value):
    return re.sub(r"[^a-z0-9]", "", value.lower())


def secret_key(value):
    normalized = key_kind(value)
    return any(word in normalized for word in SECRET_WORDS)


def header_secret(name):
    return (secret_key(name) or "passphrase" in name.lower()
            or re.fullmatch(r"(?:[A-Z0-9]+_)+KEY", name) is not None)


def secret_flag(name):
    return isinstance(name, str) and len(name) <= 130 and SECRET_FLAG.fullmatch(name) is not None


def quoted_span(text, start, in_scheme=False, in_list=False):
    opening = QUOTES.match(text, start)
    if not opening or opening.group()[-1] not in "\"'":
        return None
    quote = opening.group()
    if len(quote) > 16:
        return len(text), REDACTED
    # Match quotes at the opening JSON depth. A deeper pair belongs to this value.
    for mark in QUOTES.finditer(text, opening.end()):
        if in_scheme and mark.group() in ("\r", "\n"):
            return mark.start(), REDACTED
        # An argument can end in escaped backslashes just before the closing quote.
        if mark.group() == quote or (
            (in_list or len(quote) == 1)
            and mark.group()[-1] == quote[-1]
            and len(mark.group()) % (2 * len(quote)) == len(quote)
        ):
            return mark.end(), quote + REDACTED + quote
    return len(text), quote + REDACTED


ESCAPE_RUN = re.compile(r"\\+([nrt])?")


DISPLAY_MARK = re.compile(r'\\+[nr"]?|["\r\n]')


def arrow_value(text, match, name, display):
    # Environment and property list displays give each field a line of its own.
    quote = match.group(1)
    at = match.start(1) if quote else match.end(2) - len(name)
    while at:
        if text[at - 1] in " \t":
            at -= 1
        elif text.endswith("\\t", 0, at):
            at -= 1
            while at and text[at - 1] == "\\":
                at -= 1
        else:
            break

    # Count backslashes at the opening string or line break to find its JSON depth.
    level = 0
    if at and text[at - 1] not in "\r\n":
        if not display or text[at - 1] not in 'nr"':
            return None
        level = int(text[at - 1] == '"')
        at -= 1
        while at and text[at - 1] == "\\":
            level += 1
            at -= 1
        if not level:
            return None

    end = len(text)
    for mark in DISPLAY_MARK.finditer(text, match.end()):
        token = mark.group()
        if token in ("\r", "\n"):
            end = mark.start()
            break
        if level and token[-1] in 'nr"':
            # A literal backslash occupies two runs at this depth.
            width = level - int(token[-1] == '"')
            if (len(token) - 1) % (2 * level) == width:
                end = mark.end() - width - 1
                break

    # A display line can end in the space between a scheme and its folded token.
    word = end
    while word > match.end() and text[word - 1] in " \t":
        word -= 1
    end = max(end, bearer_end(text, word))
    if quote and text.startswith(quote, match.end()):
        return end, quote + REDACTED + quote
    return end, REDACTED


def displayed_boundary(text, sep, header, display):
    at = sep.end()
    if display and (at == len(text) or text[at].isspace() or text.startswith(("--", "}", '"'), at)):
        return True
    field = ASSIGNMENT.match(text, at)
    if not field:
        return False
    if header and field.group(3).startswith(":") and header_secret(field.group(2)):
        return True
    if not display or sep.group(1) == "t":
        return False
    value = field.end()
    return value < len(text) and not text.startswith(("=", ",", "]", "}", "\\n", "\\r"), value)


# Match a surrounding shell or display delimiter at its own JSON depth.
COMMAND_MARK = re.compile(r"""\\+"?|["'`()\r\n]""")


class CommandDelimiters:
    def __init__(self):
        self.scanned = 0
        self.closers = []

    def argument_end(self, text, flag, start, end):
        at = end
        if at > start and text[at - 1] in ".;:":
            at -= 1
        if at <= start or text[at - 1] not in "\"'`)":
            return end

        # Flags arrive in source order. Read each prefix only once.
        for match in COMMAND_MARK.finditer(text, self.scanned, flag):
            mark = match.group()
            if mark in "\r\n":
                self.closers.clear()
            elif self.closers and mark == self.closers[-1]:
                self.closers.pop()
            elif mark != ")" and not mark.endswith("\\") and len(mark) <= 16:
                self.closers.append(")" if mark == "(" else mark)
        self.scanned = flag

        # Only trim matching delimiters at the end of the entire masked word.
        first = at
        while first > start and text[first - 1] in "\\\"'`)":
            first -= 1
        pos = first
        for closer in reversed(self.closers):
            if not text.startswith(closer, pos):
                break
            pos += len(closer)
            if pos == at:
                return first
        return end


def bare_value_end(text, end, header, display):
    # Every marker is an atomic span, including ones introduced by provider
    # redaction inside this value. Its bracket must not expose an attached suffix.
    while end < len(text) and not text[end].isspace():
        if text.startswith(REDACTED, end):
            end += len(REDACTED)
        elif text[end] == "\\":
            sep = ESCAPE_RUN.match(text, end)
            if sep.group(1) and displayed_boundary(text, sep, header, display):
                break
            if display and text.startswith('"', sep.end()) and closes_string(text, sep.end() + 1):
                break
            end = sep.end()
        elif text[end] in ",}]" or (
            header and text[end] == ";" and end + 1 < len(text) and text[end + 1].isspace()
        ):
            break
        elif text[end] in "\"'" and (header or display or text.endswith(REDACTED, 0, end)):
            after = end + 1
            if after == len(text) or text[after].isspace() or text[after] in ",}])":
                break
            if text[after] == ":" and not text.endswith("\\", 0, end):
                break
            if text[after] == ";" and (after + 1 == len(text) or text[after + 1].isspace()):
                break
            end += 1
        else:
            end += 1
    return end


def complete_label(name):
    return key_kind(name) in SECRET_WORDS or name.isupper()


def closes_string(text, after):
    return after == len(text) or text[after].isspace() or text[after] in ",}]);:"


def scheme_value(text, header, known, outer, display):
    start = header.end()
    pair = ASSIGNMENT.match(text, start)
    if pair and not header_secret(pair.group(2)):
        pair = None
    if pair and header.re is FOLDED_SCHEME:
        return header.end(1), REDACTED
    while True:
        param = pair or AUTH_PARAM.match(text, start)
        at = param.end() if param else start
        if at == len(text) or text[at] in "=,}]":
            at = start
        quoted = quoted_span(text, at, in_scheme=True)
        if (
            quoted
            and at != start
            and start == header.end()
            and closes_string(text, at + 1)
            and (
                outer == text[at]
                or text[quoted[0] - 1] != text[at]
                or not AUTH_VALUE.search(text, at + 1, quoted[0])
            )
        ):
            # Keep the enclosing quote around a padded token.
            at, quoted = start, None
        end = quoted[0] if quoted else at
        if not (known and quoted and at == start and text.startswith("(", end)):
            end = bare_value_end(text, end, True, display)
        if at == header.end() and header.group(1).lower() == "basic":
            # Base64 can wrap across several lines, up to the padding.
            while end > at and text[end - 1] != "=":
                line = BASIC_LINE.match(text, end)
                if not line:
                    break
                end = line.end()
        comma = AUTH_COMMA.match(text, end)
        padded = at == start and end > at and text[end - 1] == "="
        if padded or not comma or not AUTH_PARAM.match(text, comma.end()):
            # A single assignment gets its own mask. A parameter list shares one.
            if (
                pair
                and at != start
                and complete_label(pair.group(2))
            ):
                return header.end(1), REDACTED
            prefix = known.group(1).title() + " " if known and at == header.end() else ""
            return end, prefix + REDACTED
        start, pair = comma.end(), None


def bearer_end(text, end):
    # A masked scheme still introduces a token. Keep a named field for its own mask.
    while end >= 6 and text[end - 6 : end].lower() == "bearer":
        token = BEARER_VALUE.match(text, end)
        if not token:
            break
        field = ASSIGNMENT.match(text, token.start(1))
        if field and header_secret(field.group(2)):
            break
        end = token.end()
    return end


def json_display(text):
    # Only a complete container establishes that written breaks are display separators.
    if not text.lstrip().startswith(("{", "[")):
        return False
    try:
        json.loads(text)
        return True
    except (ValueError, RecursionError):
        return False


def redact_text(value):
    # Drop the unscanned tail. Never truncate first and then persist that tail elsewhere.
    text = value[:MAX_SCAN_CHARS]
    clipped = len(value) > MAX_SCAN_CHARS
    display = not clipped and json_display(text)
    pieces = []
    cursor = 0
    while True:
        begin = PRIVATE_BEGIN.search(text, cursor)
        if begin is None:
            pieces.append(text[cursor:])
            break
        pieces.append(text[cursor : begin.start()])
        pieces.append(REDACTED)
        end = PRIVATE_END.search(text, begin.end())
        if end is None:
            cursor = len(text)
            break
        cursor = end.end()
    text = "".join(pieces)
    if clipped:
        # A provider token cut at the scan boundary can be shorter than its normal recognition
        # threshold. Drop that partial token rather than retain a credential fragment.
        # Search only the final run. Testing a greedy suffix after every hyphenated
        # prefix would rescan the same run on each miss.
        start = len(text)
        while start and TOKEN_CHAR.fullmatch(text[start - 1]):
            start -= 1
        partial = PARTIAL_PROVIDER.search(text, start)
        if partial:
            text = text[: partial.start()] + REDACTED
    for pattern in PROVIDERS:
        text = pattern.sub(REDACTED, text)

    # Visit every key once, including keys inside another mask. Overlapping
    # values extend the existing mask through the end of the complete value.
    pieces = []
    cursor = bare_end = previous = 0
    pairs = ASSIGNMENT.finditer(text)
    tokens = BEARER.finditer(text)
    flags = FLAG.finditer(text)
    arguments = LIST_FLAG.finditer(text)
    delimiters = CommandDelimiters()
    # At the same offset, mask the whole bearer value before extending any nested assignment.
    for match in heapq.merge(tokens, pairs, flags, arguments, key=lambda m: m.start(1)):
        inside = match.start(1) < cursor
        if match.re is LIST_FLAG:
            if not secret_flag(match.group(2)):
                continue
            start = match.end()
            end, replacement = quoted_span(text, start, in_list=True)
        elif match.re is BEARER:
            start, end = match.span(1)
            if match.start() < cursor <= start:
                pair = ASSIGNMENT.match(text, start)
                if pair and (
                    complete_label(pair.group(2)) or FOLDED_SCHEME.match(text, match.start())
                ):
                    continue
            replacement = REDACTED
        else:
            start = match.end()
            linked = inside or (
                cursor and previous <= cursor and BETWEEN.fullmatch(text, cursor, match.start())
            )
            if match.re is FLAG:
                name = match.group(1)
                if not inside and (not secret_flag(name) or FLAG_DESCRIPTION.match(text, start)):
                    continue
            else:
                previous = start
                name = match.group(2)
                if match.start(2) and text[match.start(2) - 1] == "\\" and name[0] in "nrt":
                    name = name[1:]
                if match.group(4) and not cursor:
                    at = match.end(2) - len(name)
                    if not (match.group(1) or name.isupper() or text.endswith(("\t", "\\t"), 0, at)):
                        continue
                if (
                    not linked
                    and match.group(3) != "="
                    and (name.endswith("_KEY") and not secret_key(name))
                ):
                    continue
            if not header_secret(name):
                continue
            # Mask a padded token up to its enclosing quote.
            if inside and start == cursor and text[start - 1] == "=" and not complete_label(name):
                if text[start : start + 1] in ('"', "'") and closes_string(text, start + 1):
                    continue
            arrow = None
            if not inside and match.re is ASSIGNMENT and match.group(4):
                arrow = arrow_value(text, match, name, display)
            quoted = quoted_span(text, start)
            if quoted:
                end, replacement = quoted
                if end < cursor:
                    continue
                if not (arrow and display) and (
                    linked or text[start] == "\\" or (end < len(text) and text[end].isalnum())
                ):
                    end = bare_value_end(text, end, True, display)
            else:
                auth = key_kind(name) in ("authorization", "proxyauthorization")
                folded = FOLDED_SCHEME.match(text, start)
                known = folded or AUTH_SCHEME.match(text, start)
                header = folded or (HEADER_SCHEME.match(text, start) if auth or known else None)
                if header:
                    key_start = match.start(2) if match.re is ASSIGNMENT else match.start()
                    outer = text[key_start - 1] if key_start else ""
                    end, replacement = scheme_value(text, header, known, outer, display)
                elif arrow:
                    end, replacement = arrow
                elif start < bare_end:
                    continue
                else:
                    bare_end = end = bare_value_end(text, start, linked or auth, display)
                    if match.re is FLAG and not inside:
                        end = delimiters.argument_end(text, match.start(), start, end)
                    replacement = REDACTED
            if arrow:
                # A wrapped credential or quoted value can span several display lines.
                end = max(end, arrow[0])
                replacement = arrow[1]
                bare_end = end
        if end > start:
            if not inside:
                pieces.extend((text[cursor:start], replacement))
            if end > cursor:
                cursor = bearer_end(text, end)
    pieces.append(text[cursor:])
    return "".join(pieces) + (CLIPPED if clipped else "")


def bounded_key(value):
    """Clip a long object key instead of losing the capture; a digest keeps clipped keys distinct.

    Takes redacted text, so neither the kept prefix nor the digest comes from a recognized secret.
    """
    if len(value) <= MAX_KEY_CHARS:
        return value
    mark = CLIPPED + hashlib.sha256(value.encode("utf-8", "surrogatepass")).hexdigest()[:12]
    return value[:MAX_KEY_CHARS - len(mark)] + mark


def identity(value, optional=False):
    if optional and value is None:
        return None
    if not isinstance(value, str) or (not optional and not value.strip()) or len(value) > 4096:
        raise OutboxError("invalid_capture")
    if redact_text(value) != value:
        raise OutboxError("unsafe_identity")
    return value


def valid_transcript_locator(value):
    # This optional top-level metadata field locates evidence; losing it must not lose the capture.
    # Bound first, then reject redaction-changing values instead of persisting a rewritten path.
    return (isinstance(value, str) and bool(value.strip()) and len(value) <= 4096
            and "\x00" not in value and redact_text(value) == value)


def sanitize_event(event):
    if not isinstance(event, dict):
        raise OutboxError("invalid_capture")
    remaining = [MAX_NODES]

    def walk(value, depth=0):
        remaining[0] -= 1
        if remaining[0] < 0 or depth > MAX_DEPTH:
            raise OutboxError("capture_too_complex")
        if value is None or isinstance(value, bool) or isinstance(value, int):
            return value
        if isinstance(value, float):
            if not math.isfinite(value):
                raise OutboxError("invalid_capture")
            return value
        if isinstance(value, str):
            return redact_text(value)
        if isinstance(value, list):
            items = [walk(item, depth + 1) for item in value]
            for index in range(1, len(items)):
                if not secret_flag(items[index - 1]):
                    continue
                item = items[index]
                if isinstance(item, str) and item and not item.startswith("-"):
                    items[index] = REDACTED
            return items
        if isinstance(value, dict):
            result = {}
            for key, item in value.items():
                if not isinstance(key, str):
                    raise OutboxError("invalid_capture")
                kind = key_kind(key)
                if kind == "rawhook":
                    continue
                safe_key = bounded_key(redact_text(key))
                if secret_key(key):
                    result[safe_key] = REDACTED
                elif kind in IDENTITY_KEYS and not isinstance(item, (dict, list)):
                    result[safe_key] = identity(item, optional=True)
                else:
                    result[safe_key] = walk(item, depth + 1)
            return result
        raise OutboxError("invalid_capture")

    sanitized = {}
    for field in ("source", "clientSessionId", "eventType"):
        sanitized[field] = identity(event.get(field))
    for field in ("turnId", "role", "cwd", "toolName"):
        sanitized[field] = identity(event.get(field), optional=True)
    text = event.get("text")
    if text is not None and not isinstance(text, str):
        raise OutboxError("invalid_capture")
    sanitized["text"] = walk(text)
    for field in ("toolInput", "toolOutput"):
        sanitized[field] = walk(event.get(field))
    metadata = event.get("metadata")
    if metadata is not None and not isinstance(metadata, dict):
        raise OutboxError("invalid_capture")
    metadata = {key: value for key, value in (metadata or {}).items()
                if key not in ("transcript_path", "transcriptPath") or valid_transcript_locator(value)}
    sanitized["metadata"] = walk(metadata)
    observed = event.get("observedAt")
    if observed is None:
        observed = datetime.datetime.now(datetime.timezone.utc).isoformat().replace("+00:00", "Z")
    if not isinstance(observed, str) or len(observed) > 64:
        raise OutboxError("invalid_capture")
    try:
        validation = observed
        # Recognize malformed fractions too: newer parsers may ignore trailing junk.
        utc_fraction = re.fullmatch(r"([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})\.(.*)Z", observed, re.DOTALL)
        if utc_fraction is not None:
            clock, fraction = utc_fraction.groups()
            if re.fullmatch(r"[0-9]{1,9}", fraction) is None:
                raise ValueError()
            # Python 3.9 accepts only three or six digits. This copy validates calendar/time;
            # the original timestamp, including nanoseconds, stays in the stored event bytes.
            validation = clock + "." + (fraction + "000000")[:6] + "Z"
        parsed = datetime.datetime.fromisoformat(validation.replace("Z", "+00:00"))
        if parsed.tzinfo is None:
            raise ValueError()
    except ValueError:
        raise OutboxError("invalid_capture") from None
    sanitized["observedAt"] = observed
    data = json.dumps(sanitized, ensure_ascii=False, allow_nan=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    if len(data) + 64 > MAX_PAYLOAD:
        raise OutboxError("capture_too_large")
    return data


def normalized_https_origin(value):
    # Deliberately accept an origin, not a URL that a permissive parser can reinterpret.
    if not isinstance(value, str) or len(value) > 300:
        raise OutboxError("invalid_origin")
    match = re.fullmatch(r"https://(\[[0-9a-fA-F:]+\]|[A-Za-z0-9.-]+)(?::([0-9]{1,5}))?", value, re.I)
    if match is None:
        raise OutboxError("invalid_origin")
    host = match.group(1).lower()
    port = int(match.group(2) or 443)
    if not 1 <= port <= 65535:
        raise OutboxError("invalid_origin")
    if host.startswith("["):
        try:
            address = ipaddress.IPv6Address(host[1:-1])
        except ValueError:
            raise OutboxError("invalid_origin") from None
        host = str(address)
        wire_host = "[" + host + "]"
    else:
        if len(host) > 253 or any(not re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label)
                                  for label in host.split(".")):
            raise OutboxError("invalid_origin")
        if re.fullmatch(r"[0-9.]+", host):
            try:
                host = str(ipaddress.IPv4Address(host))
            except ValueError:
                raise OutboxError("invalid_origin") from None
        wire_host = host
    return "https://" + wire_host + (":" + str(port) if port != 443 else ""), host, port


def normalized_origin(value, https_origin=None):
    # Parsing only this grammar excludes DNS names, credentials, paths, escapes, query,
    # fragment, implicit ports, and parser normalization of an explicitly supplied URL.
    if not isinstance(value, str):
        raise OutboxError("invalid_origin")
    if value.lower().startswith("https://"):
        origin = normalized_https_origin(value)
        if not https_origin or normalized_https_origin(https_origin)[0] != origin[0]:
            raise OutboxError("invalid_origin")
        return origin
    match = re.fullmatch(r"http://(\[[0-9a-fA-F:]+\]|[0-9.]+):([0-9]{1,5})", value, re.I)
    if match is None:
        raise OutboxError("invalid_origin")
    try:
        address = ipaddress.ip_address(match.group(1).strip("[]"))
        port = int(match.group(2))
    except ValueError:
        raise OutboxError("invalid_origin") from None
    if not address.is_loopback or not 1 <= port <= 65535:
        raise OutboxError("invalid_origin")
    host = str(address)
    wire_host = "[" + host + "]" if address.version == 6 else host
    return "http://" + wire_host + ":" + str(port), host, port


def open_private_directory(path):
    path = Path(path).expanduser()
    if not path.is_absolute() or ".." in path.parts:
        raise OutboxError("unsafe_directory")
    descriptor = os.open("/", os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        for index, part in enumerate(path.parts[1:]):
            try:
                os.mkdir(part, 0o700, dir_fd=descriptor)
            except FileExistsError:
                pass
            child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=descriptor)
            info = os.fstat(child)
            mode = stat.S_IMODE(info.st_mode)
            final = index == len(path.parts) - 2
            safe_parent = info.st_uid in (0, os.getuid()) and (
                not mode & 0o022 or (info.st_uid == 0 and mode & stat.S_ISVTX))
            if (final and (info.st_uid != os.getuid() or mode != 0o700)) or (not final and not safe_parent):
                os.close(child)
                raise OutboxError("unsafe_directory")
            os.close(descriptor)
            descriptor = child
        if len(path.parts) < 2:
            raise OutboxError("unsafe_directory")
        return path, descriptor
    except BaseException:
        os.close(descriptor)
        raise


def private_file(directory_fd, name, create=False, writable=False, deadline=None):
    flags = (os.O_RDWR if writable else os.O_RDONLY) | os.O_NOFOLLOW | os.O_NONBLOCK
    if create:
        flags |= os.O_CREAT
    deadline = deadline if deadline is not None else time.monotonic() + 0.2
    while True:
        descriptor = os.open(name, flags, 0o600, dir_fd=directory_fd)
        try:
            info = os.fstat(descriptor)
            if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                    or stat.S_IMODE(info.st_mode) != 0o600):
                raise OutboxError("unsafe_file")
            if info.st_nlink == 1:
                return descriptor
            if name != DB_NAME + "-journal" or create or writable or info.st_nlink != 0:
                raise OutboxError("unsafe_file")
        except BaseException:
            os.close(descriptor)
            raise
        # A concurrent SQLite COMMIT can unlink a safe journal after open. Close it
        # and validate the current entry; never reuse it or accept an unchecked replacement.
        os.close(descriptor)
        if time.monotonic() >= deadline:
            raise OutboxError("deadline")


def sqlite_contention(error):
    code = getattr(error, "sqlite_errorcode", None)
    if code is not None:
        # Extended result codes retain the primary BUSY (5) or LOCKED (6) low byte.
        return code & 0xff in (5, 6)
    # Python 3.9/3.10 do not expose result codes. Match only SQLite's fixed messages,
    # never arbitrary substrings or other OperationalError conditions.
    return str(error) in ("database is locked", "database table is locked", "database schema is locked: main")


def sqlite_corruption(error):
    """Name a damaged queue file so the hook log does not hide it as a generic deferral."""
    code = getattr(error, "sqlite_errorcode", None)
    if code is not None:
        # CORRUPT (11) and NOTADB (26), with or without extended result bits.
        return code & 0xff in (11, 26)
    return str(error) in ("database disk image is malformed", "file is not a database")


SCHEMA = (
    """CREATE TABLE IF NOT EXISTS captures (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                origin TEXT NOT NULL,
                capture_id TEXT NOT NULL UNIQUE,
                event_bytes BLOB NOT NULL,
                sanitizer_version INTEGER NOT NULL,
                created_at REAL NOT NULL,
                logical_bytes INTEGER NOT NULL,
                category TEXT NOT NULL DEFAULT 'pending' CHECK(category IN ('pending','retry','paused','rejected')),
                attempts INTEGER NOT NULL DEFAULT 0,
                reason TEXT
            )""",
    "CREATE INDEX IF NOT EXISTS capture_delivery ON captures(origin, category, id)",
)
CAPTURE_COLUMNS = ("id,origin,capture_id,event_bytes,sanitizer_version,created_at,logical_bytes,"
                   "category,attempts,reason")


def database_entry(directory_fd):
    """Stat the queue database by name, or None when it is absent.

    Never open it here. Closing any descriptor on the database releases every POSIX lock this
    process holds on the file, SQLite's included, so a check during a busy COMMIT let a second
    writer into an open transaction and corrupted the queue.
    """
    try:
        info = os.stat(DB_NAME, dir_fd=directory_fd, follow_symlinks=False)
    except FileNotFoundError:
        return None
    if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
            or stat.S_IMODE(info.st_mode) != 0o600 or info.st_nlink != 1):
        raise OutboxError("unsafe_file")
    return info


def contended(deadline, operation):
    """Run one SQLite operation, retrying only verified busy/locked contention until the deadline."""
    while True:
        try:
            return operation()
        except sqlite3.OperationalError as error:
            if not sqlite_contention(error):
                raise
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise OutboxError("deadline") from None
            time.sleep(min(0.025, remaining))


def healthy(db):
    try:
        return db.execute("PRAGMA quick_check").fetchall() == [("ok",)]
    except sqlite3.DatabaseError as error:
        if not sqlite_corruption(error):
            raise
        return False


def full_sync(db):
    # SQLite reads the file header for this, which a file that is not a database lacks until reset.
    try:
        db.execute("PRAGMA synchronous=FULL")
    except sqlite3.DatabaseError as error:
        if not sqlite_corruption(error):
            raise


def salvage(db):
    """Every row SQLite can still read, in queue order, stopping at the first damaged page."""
    rows = []
    cursor = db.cursor()
    try:
        for row in cursor.execute("SELECT " + CAPTURE_COLUMNS + " FROM captures ORDER BY id"):
            rows.append(row)
    except sqlite3.DatabaseError as error:
        if not sqlite_corruption(error):
            raise
    finally:
        cursor.close()
    return rows


def write_repair_marker(directory_fd, kept):
    repaired_at = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    marker = json.dumps({"repairedAt": repaired_at, "keptRows": kept}, sort_keys=True).encode("ascii")
    descriptor = private_file(directory_fd, REPAIR_NAME, create=True, writable=True)
    try:
        os.ftruncate(descriptor, 0)
        os.write(descriptor, marker)
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def read_repair_marker(directory_fd):
    try:
        descriptor = private_file(directory_fd, REPAIR_NAME)
    except FileNotFoundError:
        return None
    try:
        marker = json.loads(os.read(descriptor, MAX_ACK_BYTES).decode("ascii"))
    except ValueError:
        return None
    finally:
        os.close(descriptor)
    if (not isinstance(marker, dict) or not isinstance(marker.get("repairedAt"), str)
            or type(marker.get("keptRows")) is not int):
        return None
    return {"repairedAt": marker["repairedAt"][:32], "keptRows": marker["keptRows"]}


def repair_queue(directory, deadline):
    """Rebuild a damaged queue in place, keeping every row SQLite can still read.

    The file is never renamed aside: a hook that still has it open would write its rollback
    journal under the queue's name, and the fresh queue would replay that journal as its own.
    Every write goes through SQLite's locks and journal, so an interrupted repair leaves the
    damaged file as it was for the next attempt. Returns repaired, not_needed, busy or
    unsupported.
    """
    path, directory_fd = open_private_directory(directory)
    lock = None
    db = None
    try:
        lock = private_file(directory_fd, LOCK_NAME, create=True, writable=True)
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return "busy"
        expected = database_entry(directory_fd)
        if expected is None:
            return "not_needed"
        db = sqlite3.connect(str(path / DB_NAME), timeout=0, isolation_level=None)
        current = database_entry(directory_fd)
        if current is None or (current.st_dev, current.st_ino) != (expected.st_dev, expected.st_ino):
            raise OutboxError("unsafe_file")
        # In this locking mode the connection keeps every lock it takes until it closes, even past
        # ROLLBACK. From the health check through the rebuild no other process can write, so no
        # accepted capture lands unseen and is lost. A file that is not a database cannot be
        # locked, or written by anyone; the reset below takes the lock for it.
        db.execute("PRAGMA locking_mode=EXCLUSIVE")
        full_sync(db)
        try:
            contended(deadline, lambda: db.execute("BEGIN EXCLUSIVE"))
        except sqlite3.DatabaseError as error:
            if not sqlite_corruption(error):
                raise
        if healthy(db):
            return "not_needed"
        rows = salvage(db)
        if db.in_transaction:
            # Nothing was written; the backup below needs no open transaction on its destination.
            db.execute("ROLLBACK")
        rebuilt = sqlite3.connect(":memory:", isolation_level=None)
        try:
            rebuilt.execute("BEGIN")
            for statement in SCHEMA:
                rebuilt.execute(statement)
            rebuilt.execute("PRAGMA user_version=1")
            rebuilt.executemany("INSERT OR IGNORE INTO captures (" + CAPTURE_COLUMNS + ") VALUES "
                                "(?,?,?,?,?,?,?,?,?,?)", rows)
            rebuilt.execute("COMMIT")
            replace_contents(rebuilt, db, deadline)
        finally:
            rebuilt.close()
        if not healthy(db):
            raise OutboxError("repair_failed")
        write_repair_marker(directory_fd, len(rows))
        return "repaired"
    except OutboxError as error:
        if str(error) == "unsupported":
            return "unsupported"
        raise
    finally:
        if db is not None:
            db.close()
        if lock is not None:
            os.close(lock)
        os.close(directory_fd)


def replace_contents(source, db, deadline):
    """Copy the rebuilt queue over the damaged one in a single journaled write."""
    def past_deadline(unused_status, unused_remaining, unused_total):
        # Python's backup loop retries busy steps itself; this bounds it by the shared deadline.
        if time.monotonic() >= deadline:
            raise OutboxError("deadline")

    try:
        source.backup(db, progress=past_deadline, sleep=0.025)
        return
    except sqlite3.DatabaseError as error:
        if not sqlite_corruption(error):
            raise
    # Not a database at all, so no row was readable. SQLite resets it in place, then the copy runs.
    if not hasattr(db, "setconfig") or not hasattr(sqlite3, "SQLITE_DBCONFIG_RESET_DATABASE"):
        raise OutboxError("unsupported")
    db.setconfig(sqlite3.SQLITE_DBCONFIG_RESET_DATABASE, True)
    try:
        contended(deadline, lambda: db.execute("VACUUM"))
    finally:
        db.setconfig(sqlite3.SQLITE_DBCONFIG_RESET_DATABASE, False)
    full_sync(db)
    source.backup(db, progress=past_deadline, sleep=0.025)


class Queue:
    def __init__(self, directory, deadline=None):
        self.deadline = deadline
        self.path, self.directory_fd = open_private_directory(directory)
        self.db = None
        try:
            self.check_files()
            descriptor = private_file(self.directory_fd, DB_NAME, create=True, writable=True)
            try:
                expected = os.fstat(descriptor)
                self.db = sqlite3.connect(str(self.path / DB_NAME), timeout=0, isolation_level=None)
                current = os.stat(DB_NAME, dir_fd=self.directory_fd, follow_symlinks=False)
                if (current.st_dev, current.st_ino) != (expected.st_dev, expected.st_ino):
                    raise OutboxError("unsafe_file")
            finally:
                os.close(descriptor)
            self.execute("PRAGMA temp_store=MEMORY")
            if self.execute("PRAGMA journal_mode=DELETE").fetchone()[0] != "delete":
                raise OutboxError("unsafe_database")
            self.execute("PRAGMA synchronous=FULL")
            self.execute("PRAGMA secure_delete=ON")
            self.execute("BEGIN IMMEDIATE")
            version = self.execute("PRAGMA user_version").fetchone()[0]
            if version not in (0, 1):
                raise OutboxError("unsupported_database")
            for statement in SCHEMA:
                self.execute(statement)
            self.execute("PRAGMA user_version=1")
            self.execute("COMMIT")
            self.check_files()
        except BaseException:
            self.close()
            raise

    def execute(self, statement, parameters=()):
        # Direct in-process callers retain the previous short wait; CLI operations share
        # one absolute deadline across setup, acceptance and delivery, never per retry.
        deadline = self.deadline if self.deadline is not None else time.monotonic() + 0.2
        while True:
            if time.monotonic() >= deadline:
                raise OutboxError("deadline")
            try:
                return self.db.execute(statement, parameters)
            except sqlite3.OperationalError as error:
                if not sqlite_contention(error):
                    raise
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise OutboxError("deadline") from None
                time.sleep(min(0.025, remaining))
                # Recheck after the wait, before a now-unblocked statement can run.
                self.check_files()

    def check_files(self):
        database_entry(self.directory_fd)
        # SQLite holds no locks on the journal, and the sender lock is flock()ed, not fcntl()ed.
        for name in (DB_NAME + "-journal", LOCK_NAME):
            try:
                descriptor = private_file(self.directory_fd, name, deadline=self.deadline)
            except FileNotFoundError:
                continue
            os.close(descriptor)
        for name in (DB_NAME + "-wal", DB_NAME + "-shm"):
            try:
                os.stat(name, dir_fd=self.directory_fd, follow_symlinks=False)
            except FileNotFoundError:
                continue
            raise OutboxError("unsafe_database")

    def close(self):
        if self.db is not None:
            self.db.close()
            self.db = None
        if self.directory_fd is not None:
            os.close(self.directory_fd)
            self.directory_fd = None

    def enqueue(self, origin, data):
        capture_id = str(uuid.uuid4())
        logical_bytes = len(data) + len(origin.encode("ascii")) + 64
        self.check_files()
        try:
            self.execute("BEGIN IMMEDIATE")
            count, size = self.execute("SELECT count(*), coalesce(sum(logical_bytes),0) FROM captures").fetchone()
            if count >= MAX_QUEUE_ROWS or size + logical_bytes > MAX_QUEUE_BYTES:
                raise OutboxError("queue_full")
            self.execute("""INSERT INTO captures
                (origin,capture_id,event_bytes,sanitizer_version,created_at,logical_bytes)
                VALUES (?,?,?,?,?,?)""", (origin, capture_id, data, SANITIZER_VERSION, time.time(), logical_bytes))
            self.execute("COMMIT")
        except BaseException:
            if self.db.in_transaction:
                self.db.execute("ROLLBACK")
            raise
        return capture_id

    def status(self, origin):
        rows = self.execute("""SELECT category,count(*),coalesce(sum(logical_bytes),0),min(created_at)
            FROM captures WHERE origin=? GROUP BY category""", (origin,)).fetchall()
        if any(row[0] not in ("pending", "retry", "paused", "rejected") for row in rows):
            raise OutboxError("invalid_database")
        result = {"origin": origin, "count": sum(row[1] for row in rows),
                  "logicalBytes": sum(row[2] for row in rows),
                  "oldestAgeSeconds": max([0] + [max(0, int(time.time() - row[3])) for row in rows]),
                  "categories": {row[0]: row[1] for row in rows}}
        repair = read_repair_marker(self.directory_fd)
        if repair is not None:
            result["lastRepair"] = repair
        return result

    def drain(self, origin, host, port, deadline, max_events, retry_paused=False):
        self.check_files()
        lock = private_file(self.directory_fd, LOCK_NAME, create=True, writable=True)
        sent = 0
        try:
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                return sent
            if retry_paused:
                self.execute("UPDATE captures SET category='retry',reason=NULL WHERE origin=? AND category='paused'", (origin,))
            if self.execute("SELECT 1 FROM captures WHERE origin=? AND category='paused' LIMIT 1", (origin,)).fetchone():
                return sent
            for unused in range(max_events):
                if time.monotonic() >= deadline:
                    break
                row = self.execute("""SELECT id,capture_id,event_bytes,sanitizer_version FROM captures
                    WHERE origin=? AND category IN ('pending','retry') ORDER BY id LIMIT 1""", (origin,)).fetchone()
                if row is None:
                    break
                row_id, capture_id, data, version = row
                if (version != SANITIZER_VERSION or not canonical_uuid(capture_id)
                        or not isinstance(data, bytes) or len(data) + 64 > MAX_PAYLOAD):
                    category, reason = "rejected", "unsupported_capture"
                else:
                    category, reason = deliver(host, port, capture_id, data, deadline, origin=origin)
                self.check_files()
                if category == "acknowledged":
                    self.execute("DELETE FROM captures WHERE id=? AND capture_id=? AND origin=?", (row_id, capture_id, origin))
                    sent += 1
                else:
                    self.execute("UPDATE captures SET category=?,reason=?,attempts=attempts+1 WHERE id=?", (category, reason, row_id))
                    if category in ("retry", "paused"):
                        break
            return sent
        finally:
            os.close(lock)


def canonical_uuid(value):
    if not isinstance(value, str):
        return False
    try:
        return str(uuid.UUID(value)) == value
    except ValueError:
        return False


def unique_object(pairs):
    value = {}
    for key, item in pairs:
        if key in value:
            raise ValueError("Duplicate JSON member")
        value[key] = item
    return value


def keychain_bearer(origin, deadline):
    """Read an origin-bound secret only after queue acceptance; never expose raw errors."""
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise OutboxError("credential_unavailable")
    try:
        result = subprocess.run(
            ["/usr/bin/security", "find-generic-password", "-s", "blackbox-capture", "-a", origin, "-w"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=min(1.0, remaining), check=False)
    except (OSError, subprocess.SubprocessError):
        raise OutboxError("credential_unavailable") from None
    raw = result.stdout
    # security terminates its output with one newline. Interior/control characters are refused.
    if raw.endswith(b"\n"):
        raw = raw[:-1]
    if result.returncode != 0 or len(raw) > 4096 or not re.fullmatch(rb"[A-Za-z0-9._~+/-]+={0,2}", raw):
        raise OutboxError("credential_unavailable")
    return raw.decode("ascii")


def deliver(host, port, capture_id, data, deadline, origin=None):
    connection = None
    try:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return "retry", "deadline"
        headers = {"Content-Type": "application/json"}
        if origin and origin.startswith("https://"):
            headers["Authorization"] = "Bearer " + keychain_bearer(origin, deadline)
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return "retry", "deadline"
            connection = http.client.HTTPSConnection(host, port, timeout=remaining, context=ssl.create_default_context())
        else:
            connection = http.client.HTTPConnection(host, port, timeout=remaining)
        body = b'{"captureId":"' + capture_id.encode("ascii") + b'","event":' + data + b'}'
        connection.request("POST", "/api/events/idempotent", body=body, headers=headers)
        response = connection.getresponse()
        if response.status in (401, 403, 404, 405):
            return "paused", "endpoint_unavailable"
        if response.status in (400, 409, 413, 422):
            return "rejected", "request_rejected"
        if response.status != 200:
            return "retry", "http_failure"
        if response.getheader("Content-Encoding", "identity").lower() != "identity":
            return "retry", "invalid_acknowledgement"
        declared = response.getheader("Content-Length")
        if declared is not None and (not declared.isdigit() or int(declared) > MAX_ACK_BYTES):
            return "retry", "invalid_acknowledgement"
        raw = response.read(MAX_ACK_BYTES + 1)
        if len(raw) > MAX_ACK_BYTES:
            return "retry", "invalid_acknowledgement"
        ack = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
        if (not isinstance(ack, dict) or ack.get("captureId") != capture_id
                or not canonical_uuid(ack.get("captureId")) or not canonical_uuid(ack.get("eventId"))
                or not canonical_uuid(ack.get("sessionId")) or type(ack.get("replayed")) is not bool):
            return "retry", "invalid_acknowledgement"
        return "acknowledged", None
    except OutboxError as error:
        if str(error) == "credential_unavailable":
            return "paused", "credential_unavailable"
        raise
    except (OSError, ValueError, http.client.HTTPException):
        return "retry", "delivery_failed"
    finally:
        if connection is not None:
            connection.close()


class Parser(argparse.ArgumentParser):
    def error(self, message):
        raise OutboxError("invalid_arguments")


def interrupted(unused_signum, unused_frame):
    raise OutboxError("interrupted")


def supervise_hook(arguments):
    """Wait for one hook invocation; never leave its normalization/delivery children running."""
    child = None
    os.umask(0o077)
    try:
        if len(arguments) != 1:
            raise OutboxError("invalid_arguments")
        signal.signal(signal.SIGTERM, interrupted)
        signal.signal(signal.SIGINT, interrupted)
        child = subprocess.Popen(["/bin/bash", str(Path(__file__).with_name("sba-agent-hook.sh")),
                                  arguments[0], "--outbox-supervised"], start_new_session=True)
        child.wait(timeout=3.0)
    except subprocess.TimeoutExpired:
        print("Black Box outbox: deadline.", file=sys.stderr)
    except (Exception, KeyboardInterrupt):
        print("Black Box outbox: operation_deferred.", file=sys.stderr)
    finally:
        if child is not None and child.poll() is None:
            # Kill only the process group created above, including a blocked reader or jq.
            # SQLite's journal protects a committed queue row if this interrupts local deletion.
            try:
                os.killpg(child.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            child.wait()
    return 0


def run_command(argv):
    os.umask(0o077)
    queue = None
    try:
        parser = Parser(description=__doc__)
        parser.add_argument("command", choices=("enqueue", "status", "drain"))
        parser.add_argument(
            "--url", default=os.environ.get("SBA_AGENTIC_URL", "http://127.0.0.1:8766")
        )
        parser.add_argument(
            "--directory",
            default=os.environ.get(
                "SBA_CAPTURE_OUTBOX_DIR", str(Path.home() / ".blackbox" / "outbox")
            ),
        )
        parser.add_argument("--max-events", type=int, default=20)
        parser.add_argument("--max-seconds", type=float, default=3.0)
        parser.add_argument("--retry-paused", action="store_true")
        args = parser.parse_args(argv)
        if (
            not 1 <= args.max_events <= 1000
            or not 0 < args.max_seconds <= 30
            or not math.isfinite(args.max_seconds)
        ):
            raise OutboxError("invalid_arguments")
        if args.retry_paused and args.command != "drain":
            raise OutboxError("invalid_arguments")
        origin, host, port = normalized_origin(args.url, os.environ.get("SBA_CAPTURE_HTTPS_ORIGIN"))
        signal.signal(signal.SIGALRM, interrupted)
        signal.signal(signal.SIGTERM, interrupted)
        signal.signal(signal.SIGINT, interrupted)
        signal.setitimer(signal.ITIMER_REAL, args.max_seconds)
        deadline = time.monotonic() + args.max_seconds
        data = None
        if args.command == "enqueue":
            raw = sys.stdin.buffer.read(MAX_PAYLOAD + 1)
            if len(raw) > MAX_PAYLOAD:
                raise OutboxError("capture_too_large")
            data = sanitize_event(json.loads(raw.decode("utf-8")))
        accepted = False

        def run():
            nonlocal queue, accepted
            queue = Queue(args.directory, deadline)
            if args.command == "status":
                print(json.dumps(queue.status(origin), sort_keys=True))
                return
            if data is not None and not accepted:
                queue.enqueue(origin, data)
                accepted = True
            sent = queue.drain(origin, host, port, deadline, args.max_events, args.retry_paused)
            if args.command == "drain":
                print(json.dumps({"sent": sent}))

        try:
            run()
        except sqlite3.DatabaseError as error:
            # A damaged queue drops every later capture until it is rebuilt: repair it once, then
            # retry this command. Status stays read-only.
            if args.command == "status" or not sqlite_corruption(error):
                raise
            if queue is not None:
                queue.close()
                queue = None
            outcome = repair_queue(args.directory, deadline)
            if outcome not in ("repaired", "not_needed"):
                raise
            if outcome == "repaired":
                print("Black Box outbox: corrupt_database_repaired.", file=sys.stderr)
            run()
    finally:
        # SQLite and the alarm share a deadline. Disarm before reporting an error
        # so a late alarm cannot interrupt its own diagnostic.
        try:
            signal.setitimer(signal.ITIMER_REAL, 0)
        finally:
            if queue is not None:
                queue.close()


def main(argv=None):
    try:
        run_command(argv)
    except OutboxError as error:
        # OutboxError values are fixed internal codes. Never include exception text from other
        # libraries: URLs, paths, SQL, requests, responses, and secrets can occur in those messages.
        print("Black Box outbox: " + str(error) + ".", file=sys.stderr)
    except sqlite3.DatabaseError as error:
        code = "corrupt_database" if sqlite_corruption(error) else "operation_deferred"
        print("Black Box outbox: " + code + ".", file=sys.stderr)
    except (Exception, KeyboardInterrupt):
        print("Black Box outbox: operation_deferred.", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(supervise_hook(sys.argv[2:]) if sys.argv[1:2] == ["_hook"] else main())
