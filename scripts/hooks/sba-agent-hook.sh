#!/usr/bin/env bash
# Black Box capture bridge. Reads a Claude Code or Codex hook payload on stdin, normalizes the common
# fields, and posts an event to the local recorder.
#
# Safety contract: this hook must NEVER fail its host agent's turn. If the recorder is down, slow, or
# jq is missing, the agent should carry on as if nothing happened. So we do not use `set -e`, we cap
# the request with a short timeout, we swallow any network failure, and we always exit 0.
set -uo pipefail

if [[ "${SBA_CAPTURE_DURABLE:-0}" == "1" ]]; then
    # An explicit URL (including an empty or unsupported one) is never silently retargeted.
    SBA_AGENTIC_URL="${SBA_AGENTIC_URL-http://127.0.0.1:8766}"
else
    SBA_AGENTIC_URL="${SBA_AGENTIC_URL:-http://localhost:8766}"
    SBA_AGENTIC_URL="${SBA_AGENTIC_URL%/}"
fi
# Follow installed links to the distributed helpers. A standalone copy still works.
hook_file="${BASH_SOURCE[0]}"
while [[ -L "$hook_file" ]]; do
    link="$(readlink "$hook_file")" || break
    [[ "$link" == /* ]] || link="$(dirname "$hook_file")/$link"
    hook_file="$link"
done
SCRIPT_DIR="$(cd -P "$(dirname "$hook_file")" && pwd -P)"
if [[ ! -r "$SCRIPT_DIR/recorder-curl.sh" ]] || ! source "$SCRIPT_DIR/recorder-curl.sh"; then
    # Standalone installs still need the same proxy policy. The transport test checks parity.
    blackbox_loopback_url() {
        local LC_ALL=C authority host address
        local octet='(0|[1-9][0-9]?|1[0-9]{2}|2[0-4][0-9]|25[0-5])'
        [[ "$1" =~ ^[Hh][Tt][Tt][Pp][Ss]?://([^/?#]+) ]] || return 1
        authority="${BASH_REMATCH[1]##*@}"
        [[ "$authority" =~ ^([^:]+|\[[0-9:]+\])(:[0-9]+)?$ ]] || return 1
        host="${BASH_REMATCH[1]}"
        if [[ "$host" =~ ^[Ll][Oo][Cc][Aa][Ll][Hh][Oo][Ss][Tt]$ || "$host" =~ ^127(\.$octet){3}$ ]]; then
            return 0
        fi

        # :: must stand for at least one zero group. Omit it and count the written groups.
        [[ "$host" == \[*\] ]] || return 1
        address="${host:1:${#host}-2}"
        case "$address" in
            ::*) address="${address#::}" ;;
            *::*) address="${address/::/:}" ;;
            *) [[ "$address" =~ ^(0{1,4}:){7}0{0,3}1$ ]]; return ;;
        esac
        [[ "$address" =~ ^(0{1,4}:){0,6}0{0,3}1$ ]]
    }

    blackbox_curl() {
        local url="$1" direct="${no_proxy:-${NO_PROXY:-}}"
        shift
        # A list entry like localhost also matches subdomains. Only a complete star disables
        # every proxy, so leave the user's value intact unless the actual target is local.
        if blackbox_loopback_url "$url"; then
            direct='*'
        fi
        command curl -q --noproxy "$direct" "$@" -- "$url"
    }
fi
SOURCE="${SBA_AGENT_SOURCE:-${1:-unknown}}"

if [[ "${SBA_CAPTURE_DURABLE:-0}" == "1" && "${2:-}" != "--outbox-supervised" ]]; then
    command -v python3 >/dev/null 2>&1 || exit 0
    # The foreground supervisor bounds stdin reading, normalization, enqueue, and HTTP together.
    # It waits for this invocation only and cleans up its own child group on timeout or signal.
    exec python3 "$SCRIPT_DIR/capture_outbox.py" _hook "$SOURCE"
    exit 0
fi

# If jq is unavailable there is nothing useful we can do — never fail the host agent over it.
command -v jq >/dev/null 2>&1 || exit 0

if [[ "${SBA_CAPTURE_DURABLE:-0}" == "1" ]]; then
    command -v python3 >/dev/null 2>&1 || exit 0
    RAW="$(python3 -c 'import signal,sys; signal.alarm(3); data=sys.stdin.buffer.read(1048577); sys.exit(1) if len(data)>1048576 else sys.stdout.write(data.decode("utf-8"))' 2>/dev/null)" || {
        echo "Black Box outbox: invalid_capture." >&2
        exit 0
    }
else
    RAW="$(cat)"
fi
# Payload-sized values never travel as process arguments: argv and the environment share ARG_MAX
# (1 MiB on macOS), so an oversized jq argument fails with E2BIG and the event is lost. Feed them
# to jq on stdin; only short identity values below are passed with --arg.
#
# Raw text goes in with --rawfile on stdin, not -R: before jq 1.8, -R reads a long line in 4 KiB
# pieces and turns a multibyte character split between two of them into U+FFFD, while --rawfile
# keeps it whole. Only jq 1.5, which has no --rawfile, falls back to -Rs.
#
# Some readers stop before the end of their input: jq -e rejects non-JSON at its first bad byte,
# and a jq without --rawfile exits at once. When the hook inherits an ignored SIGPIPE, as on CI
# runners, writing the unread rest then fails with EPIPE and bash reports it on stderr, so these
# writes drop that expected error. The reader's own status still decides the outcome.
pipe_text() { printf '%s' "$1" 2>/dev/null; }

# Bash can spill large here-strings to disk. Durable input must stay in a pipe until sanitized.
jq_payload() {
    if [[ "${SBA_CAPTURE_DURABLE:-0}" == "1" ]]; then
        printf '%s' "$PAYLOAD" | jq "$@"
    else
        jq "$@" <<<"$PAYLOAD"
    fi
}

# Parse the small identity fields together. NUL separators preserve embedded whitespace without
# shell evaluation; strip trailing newlines exactly as the former command substitutions did.
# Keep large message text out of read's delimiter loop and on its existing streaming path below.
read_identity() {
    local value=""
    IFS= read -r -d '' value || true
    value="${value%"${value##*[!$'\n']}"}"
    printf -v "$1" '%s' "$value"
}
MESSAGE_FILTER='.prompt // .last_assistant_message // .lastAssistantMessage // .message'
IDENTITY_FILTER='
  def identity: if type == "string" then gsub("\u0000"; "") else . end;
  def self_mcp:
    (.tool_name // .toolName // "") as $top |
    (if (.toolCall | type) == "object" then .toolCall else {} end) as $call |
    (if ($call | length) == 0 then false else
      $source | gsub("^[\\x00-\\x20]+|[\\x00-\\x20]+$"; "") | ascii_downcase == "antigravity" end) as $agy |
    (if $agy and ($top | type) == "string" and ($top | test("^\\s*$"))
     then $call.name else $top end) as $tool |
    if ($tool | type) != "string" then false
    elif ($tool | startswith("mcp__")) then
      $tool | test("^mcp__(sba[-_]agentic|black[-_]box([-_]context)?|codex_apps__black_box_context)__[A-Za-z0-9_][A-Za-z0-9_.-]*$")
    elif $tool == "call_mcp_tool" then
      ([.tool_input, .toolInput, (if $agy then $call.args else null end)]
       | map(select(. != null)) | .[0]) as $args |
      if ($args | type) != "object" then false else
        ($args.ServerName // $args.serverName // $args.server_name) as $server |
        ($args.ToolName // $args.toolName // $args.tool_name) as $method |
        ($server | type) == "string" and ($server | test("^(sba[-_]agentic|black[-_]box([-_]context)?)$"))
          and ($method | type) == "string" and ($method | test("^[A-Za-z0-9_][A-Za-z0-9_.-]*$"))
      end
    else false end;
  (if $single then select(length == 1) | .[0] | objects else . end) |
  (.hook_event_name // .hookEventName // .event // "HookEvent" | identity) as $event |
  $event, "\u0000", ($event | tostring | ascii_downcase | gsub("[^a-z0-9]"; "")), "\u0000",
  (.session_id // .sessionId // .conversation_id // .conversationId // .turn_id // .turnId //
    "unknown-session" | identity), "\u0000",
  (.turn_id // .turnId // "" | identity), "\u0000",
  (.cwd // .workspace // env.PWD | identity), "\u0000",
  (.tool_name // .toolName // "" | identity), "\u0000",
  (.agent_id // .agentId // "" | identity), "\u0000",
  (.agent_type // .agentType // "" | identity), "\u0000",
  self_mcp, "\u0000", (('"${MESSAGE_FILTER}"' // "") == ""), "\u0000"
'

read_hook_identity() {
    local single="$1"
    shift
    {
        read_identity EVENT_TYPE
        read_identity EVENT_KEY
        read_identity SESSION_ID
        read_identity TURN_ID
        read_identity CWD
        read_identity TOOL_NAME
        read_identity AGENT_ID
        read_identity AGENT_TYPE
        read_identity SELF_MCP
        IFS= read -r -d '' NO_MESSAGE
    } < <(pipe_text "$PAYLOAD" | jq -j "$@" --arg source "$SOURCE" --argjson single "$single" "$IDENTITY_FILTER")
}

# Slurp validates the whole document before emitting an identity. Most hooks are single JSON
# objects. Non-JSON, scalars and multi-document inputs retain their legacy handling below.
PAYLOAD="$RAW"
if ! read_hook_identity true -s 2>/dev/null; then
    if ! pipe_text "$RAW" | jq -e . >/dev/null 2>&1; then
        PAYLOAD="$(pipe_text "$RAW" | jq -n --rawfile t /dev/stdin '{hook_event_name: "RawText", prompt: $t}' 2>/dev/null)" ||
            PAYLOAD="$(pipe_text "$RAW" | jq -Rs '{hook_event_name: "RawText", prompt: .}' 2>/dev/null)"
    fi
    read_hook_identity false
fi
if [[ "$SELF_MCP" == "true" && ("$EVENT_KEY" == "posttooluse" || "$EVENT_KEY" == "posttoolusefailure") ]]; then
    # A Black Box MCP response can contain recorder data even when the tool fails.
    exit 0
fi
# A tool result already has a structured output column. Only a separate message belongs in text.
TEXT_FILTER='
  def stringify: if type == "string" then . else tojson end;
  ('"${MESSAGE_FILTER}"' //
    (if $eventKey == "posttooluse" or $eventKey == "posttoolusefailure" then null
     else .tool_response // .toolResponse // .tool_output // .toolOutput end) // "") | stringify'
# Ordinary tool completions have structured output and no separate text. Avoid parsing
# and serializing an empty string; a supplied message keeps the full legacy text path.
EMPTY_TOOL_TEXT=false
TEXT=""
if [[ "$NO_MESSAGE" == true && ("$EVENT_KEY" == "posttooluse" || "$EVENT_KEY" == "posttoolusefailure") ]]; then
    EMPTY_TOOL_TEXT=true
else
    TEXT="$(jq_payload -r --arg eventKey "$EVENT_KEY" "$TEXT_FILTER")"
fi
ROLE="agent"
case "$EVENT_KEY" in
userpromptsubmit | beforesubmitprompt)
    ROLE="user"
    ;;
stop | assistantmessage | subagentstop)
    if [[ -n "${TEXT//[[:space:]]/}" ]]; then
        ROLE="assistant"
    fi
    ;;
pretooluse | posttooluse | posttoolusefailure)
    ROLE="tool"
    ;;
esac

# Subagent hooks fire in the PARENT session: the payload's session_id is the parent's id and
# agent_id is unique per spawn. Derive the child session key "<parent>:<agent_id>" and carry the
# lineage in metadata (SubagentStart keeps the default agent role above). Non-subagent events
# never enter this branch, so their session identity stays unchanged.
SUBAGENT_METADATA="null"
if [[ "$EVENT_KEY" == "subagentstart" || "$EVENT_KEY" == "subagentstop" ]] && [[ -n "$AGENT_ID" ]]; then
    PARENT_SESSION_ID="$SESSION_ID"
    SESSION_ID="${PARENT_SESSION_ID}:${AGENT_ID}"
    SUBAGENT_METADATA="$(jq -n \
        --arg agentId "$AGENT_ID" \
        --arg agentType "$AGENT_TYPE" \
        --arg parentClientSessionId "$PARENT_SESSION_ID" \
        '{agentId: $agentId, agentType: $agentType, parentClientSessionId: $parentClientSessionId}')"
fi

# Optional transcript provenance follows the session we actually derived. A child's general
# transcript_path belongs to the parent, so only its explicit agent locator may be projected.
# Keep this shared jq program on both normalization paths; raw path text stays in the stdin pipe
# in durable mode. Selection precedes validation: an invalid preferred locator is omitted.
CAPTURE_FILTER='
def transcript_metadata($child):
  (if $child then [.agent_transcript_path, .agentTranscriptPath]
   else [.transcript_path, .transcriptPath] end
   | map(select(type == "string") | select(test("\\S"))) | .[0]) as $path |
  if $path == null then {}
  elif ($path | length) > 4096 or ($path | index("\u0000")) != null then {}
  else {transcript_path: $path} end;
# Preserve false, empty strings and empty collections as real tool results.
def first_output:
  [.tool_response, .toolResponse, .tool_output, .toolOutput] | map(select(. != null)) | .[0];
def result_fields:
  with_entries(select(.key == "result" or .key == "error"));
def post_output($primary; $agy):
  if ($agy | length) == 0 then $primary
  elif $primary == null or $primary == $agy or $primary == $agy.result or
       ($agy | has("error")) and
       ($primary == {error: $agy.error} or
        ($agy.error | type) == "string" and $primary == {error: ($agy.error | gsub("^\\s+|\\s+$"; ""))})
  then $agy
  else $agy + {toolOutput: $primary} end;
def lifted:
  with_entries(select(.key == "duration_ms" or .key == "prompt_id" or .key == "tool_use_id"));
def hook_extras($inputValue; $primary; $agy; $text):
  del(.duration_ms, .prompt_id, .tool_use_id, .cockpit_capture) |
  if (.toolCall | type) == "object" and .toolCall.args == $inputValue
  then del(.toolCall.args) else . end |
  with_entries(select(
    (((.key == "tool_input" or .key == "toolInput") and .value == $inputValue) or
     ((.key == "prompt" or .key == "message" or .key == "last_assistant_message" or
       .key == "lastAssistantMessage") and (.value == $text or .value == $primary)) or
     ((.key == "tool_response" or .key == "toolResponse" or .key == "tool_output" or
       .key == "toolOutput") and .value == $primary) or (.key as $key | $agy | has($key))) | not));
def compact_post_tool($raw; $durable):
  if $eventKey != "posttooluse" and $eventKey != "posttoolusefailure" then . else
    # The recorder trims characters through U+0020 and lowercases the source before persistence.
    ($source | gsub("^[\\x00-\\x20]+|[\\x00-\\x20]+$"; "") | ascii_downcase == "antigravity") as $antigravity |
    ($raw | first_output) as $primary |
    (if $antigravity then ($raw | result_fields)
     elif $eventKey == "posttoolusefailure" then ($raw | with_entries(select(.key == "error")))
     else {} end) as $agy |
    if $antigravity and ($raw.toolCall | type) == "object" then
      .toolInput = ([$raw.tool_input, $raw.toolInput, $raw.toolCall.args] | map(select(. != null)) | .[0]) |
      if ((.toolName // "") | test("^\\s*$")) and ($raw.toolCall.name | type) == "string"
      then .toolName = $raw.toolCall.name else . end
    else . end |
    .toolInput as $inputValue |
    .text as $text |
    .toolOutput = post_output($primary; $agy) |
    if $text != null and .toolOutput != null and
       ($text == .toolOutput or ((.toolOutput | type) != "string" and $text == (.toolOutput | tojson)))
    then .text = null else . end |
    .metadata = ((.metadata | del(.rawHook)) + ($raw | lifted)) |
    if $durable then . else
      ($raw | hook_extras($inputValue; $primary; $agy; $text)) as $extras |
      .metadata += {hookExtras: $extras} |
      if ($raw | has("cockpit_capture")) then .metadata.cockpit_capture = $raw.cockpit_capture else . end
    end
  end;
'

if [[ "${SBA_CAPTURE_DURABLE:-0}" == "1" ]]; then
    # Keep the same jq field precedence/role/lineage. Read large text and tools from stdin rather
    # than process arguments, and omit rawHook before the in-memory sanitizer opens queue storage.
    printf '%s' "$PAYLOAD" | jq \
        --arg eventKey "$EVENT_KEY" \
        --arg source "$SOURCE" \
        --arg clientSessionId "$SESSION_ID" \
        --arg turnId "$TURN_ID" \
        --arg eventType "$EVENT_TYPE" \
        --arg role "$ROLE" \
        --arg cwd "$CWD" \
        --arg toolName "$TOOL_NAME" \
        --argjson subagent "$SUBAGENT_METADATA" \
        "${CAPTURE_FILTER}"'
    . as $raw | ('"${TEXT_FILTER}"' | sub("\n+$"; "")) as $text |
    {
      source: $source, clientSessionId: $clientSessionId,
      turnId: (if $turnId | length > 0 then $turnId else null end),
      eventType: $eventType, role: $role,
      text: (if $text | length > 0 then $text else null end), cwd: $cwd,
      toolName: (if $toolName | length > 0 then $toolName else null end),
      toolInput: (.tool_input // .toolInput // null),
      toolOutput: (.tool_response // .toolResponse // .tool_output // .toolOutput // null),
      metadata: (($subagent // {}) + transcript_metadata($subagent != null)), observedAt: now | todateiso8601
    } | compact_post_tool($raw; true)' 2>/dev/null |
        python3 "$SCRIPT_DIR/capture_outbox.py" enqueue --url "$SBA_AGENTIC_URL" ||
        echo "Black Box outbox: normalization_failed." >&2
    exit 0
fi

# The recorder truncates text and clips string scalars itself (docs/capture-text-limits.md), so the
# whole event is sent. Its JSON parser rejects only a string over 20,000,000 UTF-16 units, which
# needs a payload or text over 20,000,000 bytes (every unit takes at least one byte; count bytes in
# the C locale). For those alone, apply the recorder's 50,000-unit scalar clip here, keeping a
# code-point prefix at least as long as the one it stores, so the event is still recorded.
CLIP_SCALARS=false
large_input() {
    local LC_ALL=C
    ((${#PAYLOAD} > 20000000 || ${#TEXT} > 20000000))
}
if large_input; then
    CLIP_SCALARS=true
fi

# Stream the event's large parts on stdin: the payload first, where jq still skips a leading byte
# order mark, then TEXT (normalized above) as one JSON string, read with --rawfile as above. The
# payload must be exactly one JSON document, as --argjson required.
{
    printf '%s\n' "$PAYLOAD"
    if [[ "$EMPTY_TOOL_TEXT" == true ]]; then
        printf '""\n'
    else
        pipe_text "$TEXT" | jq -n --rawfile t /dev/stdin '$t' 2>/dev/null || pipe_text "$TEXT" | jq -Rs .
    fi
} | jq -n \
    --arg eventKey "$EVENT_KEY" \
    --arg source "$SOURCE" \
    --arg clientSessionId "$SESSION_ID" \
    --arg turnId "$TURN_ID" \
    --arg eventType "$EVENT_TYPE" \
    --arg role "$ROLE" \
    --arg cwd "$CWD" \
    --arg toolName "$TOOL_NAME" \
    --argjson subagent "$SUBAGENT_METADATA" \
    --argjson clipScalars "$CLIP_SCALARS" \
    "${CAPTURE_FILTER}"'
  def clip_scalars:
    if type == "string" then (if length > 50000 then .[:50000] + " …[truncated]" else . end)
    elif type == "array" then map(clip_scalars)
    elif type == "object" then map_values(clip_scalars)
    else . end;
  [inputs] as $inputs |
  if ($inputs | length) != 2 then error("one hook payload expected") else $inputs[0] end |
  . as $raw | $inputs[1] as $text |
  {
    source: $source,
    clientSessionId: $clientSessionId,
    turnId: (if $turnId | length > 0 then $turnId else null end),
    eventType: $eventType,
    role: $role,
    text: (if $text | length > 0 then $text else null end),
    cwd: $cwd,
    toolName: (if $toolName | length > 0 then $toolName else null end),
    toolInput: (.tool_input // .toolInput // null),
    toolOutput: (.tool_response // .toolResponse // .tool_output // .toolOutput // null),
    metadata: ({ rawHook: $raw } + ($subagent // {}) + ($raw | transcript_metadata($subagent != null))),
    observedAt: now | todateiso8601
  } |
  compact_post_tool($raw; false) |
  if $clipScalars then (.text, .toolInput, .toolOutput, .metadata) |= clip_scalars else . end' |
    blackbox_curl "$SBA_AGENTIC_URL/api/events" -fsS --max-time 3 \
        -H "Content-Type: application/json" \
        -X POST \
        --data-binary @- >/dev/null 2>&1 || true

exit 0
