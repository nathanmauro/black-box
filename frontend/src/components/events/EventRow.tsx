import { displayEventType } from "../../lib/eventType";
import CopyCitation from "../CopyCitation";
import { createMemo, createSignal, For, Show } from "solid-js";
import type { AgentEvent } from "../../lib/api";
import { timeAgo, truncatePath } from "../../lib/format";
import { ideaFieldsFromEvent, ideaHeadline } from "../../lib/ideas";
import { presentationOf } from "../../lib/presenters/registry";
import { hasTrimmedOutput, withFullOutput } from "../../lib/toolOutput";
import { ReaderText } from "./ReaderText";
export { ReaderText } from "./ReaderText";
import EvidenceCard from "./EvidenceCard";
import ProjectionCard, { projectionPaths } from "./ProjectionCard";
import KindBadge from "../KindBadge";
import SourceDot from "../SourceDot";
import DecisionCard from "./DecisionCard";
import HandoffCard from "./HandoffCard";
import IdeaCard from "./IdeaCard";
import InlineSpans from "./InlineSpans";
import LoadFullOutput from "./LoadFullOutput";
import ObservationCard from "./ObservationCard";
import BlockView from "./blocks/BlockView";
import { looksLikeJson, parseJsonObject, parseMetadata } from "./eventData";
import ToolPayload, { payloadText } from "./ToolPayload";

type EventRowProps = {
  event: AgentEvent;
  textExpanded?: boolean;
  offerCitation?: boolean;
};

const PRIMARY_KEYS = [
  "command",
  "cmd",
  "script",
  "file_path",
  "filePath",
  "target_file",
  "targetFile",
  "path",
  "url",
  "query",
  "pattern",
  "prompt",
  "question",
  "text",
  "content",
];

export default function EventRow(props: EventRowProps) {
  const [full, setFull] = createSignal<AgentEvent | null>(null);
  const [loadStatus, setLoadStatus] = createSignal("");
  // A trimmed event shows its stored preview until the full output is loaded and verified.
  // A recycled row may receive another event; a loaded output only ever replaces its own event.
  const loaded = () => (full()?.id === props.event.id ? full() : null);
  const event = () => loaded() ?? props.event;
  const trimmed = createMemo(() => !loaded() && hasTrimmedOutput(props.event));
  const headline = () => eventHeadline(event());
  const kind = () => displayEventType(event().eventType);
  const presentation = () => (event().toolName ? presentationOf(event()) : null);
  const body = createMemo(() => {
    const text = event().text;

    return text && !looksLikeJson(text) && !duplicatesToolOutput(event()) ? text : null;
  });

  return (
    <article
      classList={{
        "event-card": true,
        "event-card--muted": kind() === "PostToolUse",
        "event-card--verbatim":
          !!body() && !presentation()?.headline.length && body() === headline(),
      }}
    >
      <div class="event-card-head">
        <SourceDot source={event().source} />
        <KindBadge kind={event().eventType} />
        <Show when={presentation()} fallback={<strong>{headline()}</strong>}>
          {(current) => (
            <>
              <span class={`tone-pill tone-pill--${current().kindPill.tone}`}>
                {current().kindPill.label}
              </span>
              <strong>
                <Show when={current().headline.length} fallback={headline()}>
                  <InlineSpans spans={current().headline} />
                </Show>
              </strong>
            </>
          )}
        </Show>
        <span class="event-card-time">{timeAgo(event().observedAt)}</span>
      </div>
      <div class="event-card-meta">
        {event().role ? <span>{event().role}</span> : null}
        {event().toolName && !presentation() ? <span>{event().toolName}</span> : null}
        <span>seq {event().turnId || event().id.slice(0, 8)}</span>
      </div>
      <Show when={body()}>
        {(text) => <ReaderText text={text()} expanded={props.textExpanded} />}
      </Show>
      <Show
        when={presentation()}
        fallback={
          event().toolInputJson || event().toolOutputJson ? (
            <ToolPayload
              toolName={event().toolName}
              inputJson={event().toolInputJson}
              outputJson={event().toolOutputJson}
            />
          ) : null
        }
      >
        {(current) => (
          <For each={current().blocks}>
            {(block, index) => <BlockView block={block} eventId={event().id} index={index()} />}
          </For>
        )}
      </Show>
      <Show when={trimmed() || loadStatus()}>
        <div class="command-actions tool-output-load">
          <Show when={trimmed()}>
            <LoadFullOutput
              eventId={props.event.id}
              onLoaded={(loaded) => setFull(withFullOutput(props.event, loaded))}
              report={setLoadStatus}
            />
          </Show>
          <span role="status">{loadStatus()}</span>
        </div>
      </Show>
      <Show when={props.offerCitation}>
        <CopyCitation source={event()} headline={headline()} />
      </Show>
    </article>
  );
}

export type HeadlineSpan = { kind: "label" | "arg"; text: string };

/**
 * The collapsed-row headline split into label vs machine-literal spans
 * (spec §4.3: bold = intent, mono = machine artifact). Extraction logic is
 * unchanged from eventHeadline — presenter spans first, then the primary-arg
 * fallback; `code`/`fileLink`/`url` presenter spans are the machine literals.
 */
export function eventHeadlineSpans(event: AgentEvent): HeadlineSpan[] {
  const kind = displayEventType(event.eventType);
  if (kind === "Evidence") {
    const claim = parseMetadata(event.metadata).claim;
    if (typeof claim === "string" && claim.trim()) return [{ kind: "label", text: claim }];
  }
  if (kind === "Projection") {
    const first = projectionPaths(parseMetadata(event.metadata).paths)[0];
    if (first) return [{ kind: "label", text: first.title }];
  }
  if (kind === "Decision") {
    const decision = parseMetadata(event.metadata).decision;
    if (typeof decision === "string" && decision.trim()) return [{ kind: "label", text: decision }];
  }
  if (kind === "Idea") {
    // "title — oneLiner" from the structured fields, never the multi-line rendered text.
    return [
      {
        kind: "label",
        text: ideaHeadline(ideaFieldsFromEvent(parseMetadata(event.metadata), event.text)),
      },
    ];
  }

  if (event.toolName) {
    const spans = presentationOf(event)
      .headline.map((span): HeadlineSpan =>
        span.kind === "text"
          ? { kind: "label", text: span.text }
          : { kind: "arg", text: span.kind === "code" ? span.text : span.label },
      )
      .filter((span) => span.text);

    if (spans.some((span) => span.text.trim())) {
      return spans;
    }
  }

  const input = parseJsonObject(event.toolInputJson);
  const key = input ? primaryArgKey(input) : null;

  if (key && input) {
    return [{ kind: "arg", text: commandHeadline(String(input[key]), event.toolName) }];
  }

  if (event.text && !looksLikeJson(event.text)) {
    return [{ kind: "label", text: event.text || "" }];
  }

  return [{ kind: "label", text: event.toolName || event.role || event.eventType || "Event" }];
}

export function eventHeadline(event: AgentEvent): string {
  return eventHeadlineSpans(event)
    .map((span) => span.text)
    .join("")
    .trim();
}

export function EventRenderer(props: EventRowProps) {
  switch (displayEventType(props.event.eventType)) {
    case "Decision":
      return <DecisionCard event={props.event} />;
    case "Handoff":
      return <HandoffCard event={props.event} />;
    case "Evidence":
      return <EvidenceCard event={props.event} textExpanded={props.textExpanded} />;
    case "Projection":
      return <ProjectionCard event={props.event} textExpanded={props.textExpanded} />;
    case "Observation":
      return <ObservationCard event={props.event} />;
    case "Idea":
      return <IdeaCard event={props.event} />;
    default:
      return (
        <EventRow
          event={props.event}
          textExpanded={props.textExpanded}
          offerCitation={props.offerCitation}
        />
      );
  }
}

function primaryArgKey(args: Record<string, unknown>): string | null {
  for (const key of PRIMARY_KEYS) {
    if (typeof args[key] === "string" && args[key].trim()) {
      return key;
    }
  }

  return (
    Object.keys(args).find((key) => typeof args[key] === "string" && String(args[key]).trim()) ||
    null
  );
}

function duplicatesToolOutput(event: AgentEvent): boolean {
  if (!event.text || !event.toolOutputJson) {
    return false;
  }

  return payloadText(event.toolOutputJson)?.trim() === event.text.trim();
}

function commandHeadline(value: string, toolName: string | null | undefined): string {
  const patchFile = /^\*\*\*\s+(?:Update|Add|Delete) File:\s*(.+)$/mu.exec(value)?.[1];

  if (String(toolName || "").toLowerCase() === "apply_patch" && patchFile) {
    return `Patch ${truncatePath(patchFile.trim())}`;
  }

  const lines = value
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean);
  const firstUseful = lines.find((line) => !line.startsWith("#")) ?? lines[0] ?? value.trim();
  const suffix = lines.length > 1 ? ` +${lines.length - 1} lines` : "";

  return `${truncatePath(firstUseful).slice(0, 180)}${suffix}`;
}
