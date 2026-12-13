import { displayEventType } from "../../lib/eventType";
import { A } from "@solidjs/router";
import { For, Show } from "solid-js";
import type { EventFeedItem } from "../../lib/api";
import { timeAgo, truncatePath } from "../../lib/format";
import { GENERIC_MARK, kindMarkOf } from "../../lib/presenters/marks";
import { isStreamLandmark } from "../../lib/streamGroups";
import { sessionConversationRole } from "../../lib/sessionTranscript";
import ActivityGlyph from "../ActivityGlyph";
import KindBadge from "../KindBadge";
import { EventRenderer, eventHeadline, eventHeadlineSpans } from "./EventRow";
import TurnFollowup from "./TurnFollowup";

type StreamRowProps = {
  item: EventFeedItem;
  expanded: boolean;
  textExpanded?: boolean;
  // Human-turns mode: item.text already carries the verbatim human text; keep its line breaks.
  humanMode?: boolean;
  sessionHref: string;
  // "Trajectory →" target for expanded landmark cards (spec §9, D14); omitted when the row's
  // cwd does not resolve to a catalog project — the link is never guessed.
  trajectoryHref?: string;
  onToggle: () => void;
  // A row whose cwd differs from its run's shows its own cwd inline, dim (spec §4.1) — the
  // only per-row cwd; shared context lives on the run header (P2).
  cwdException?: boolean;
};

// The shared 92px first column fits the longest landmark badge ("Observation");
// UserPromptSubmit shortens to "Prompt" so the prompt badge fits the same column.
const BADGE_LABELS: Record<string, string> = { UserPromptSubmit: "Prompt" };

export default function StreamRow(props: StreamRowProps) {
  const item = () => props.item;
  const headline = () => eventHeadline(item());
  const kind = () => displayEventType(item().eventType);
  const landmark = () => isStreamLandmark(item().eventType);
  const mark = () => kindMarkOf(item());

  const glyph = () => {
    if (kind() === "UserPromptSubmit") {
      return "user";
    }

    if (landmark() || kind() === "Projection") {
      return kind();
    }

    if (mark().label !== GENERIC_MARK) {
      return mark().label;
    }

    return sessionConversationRole(item()) === "assistant" ? "response" : "other";
  };

  return (
    <article
      classList={{
        "stream-row-wrap": true,
        "stream-row-wrap--expanded": props.expanded,
        "stream-row-wrap--human": props.humanMode,
      }}
    >
      <button
        type="button"
        classList={{
          "stream-row": true,
          "stream-row--landmark": landmark(),
          [`stream-row--landmark-${kindClass(kind())}`]: landmark(),
        }}
        aria-expanded={props.expanded}
        aria-label={headline()}
        data-event-id={item().id}
        onClick={props.onToggle}
      >
        <ActivityGlyph name={glyph()} />
        <Show
          when={landmark()}
          fallback={
            <span
              classList={{ "kind-mark": true, "kind-mark--error": mark().error }}
              aria-hidden="true"
            >
              <Show
                when={glyph() === "response" || glyph() === "Projection"}
                fallback={mark().label}
              >
                <span class="stream-reply">
                  {glyph() === "Projection" ? "Projection" : "reply"}
                </span>
                <span class="stream-reply-dot">{mark().label}</span>
              </Show>
            </span>
          }
        >
          <KindBadge kind={item().eventType} label={BADGE_LABELS[kind()]} />
        </Show>
        <span class="stream-row-headline" title={headline()}>
          <For each={eventHeadlineSpans(item())}>
            {(span) =>
              span.kind === "arg" ? <span class="headline-arg">{span.text}</span> : span.text
            }
          </For>
          <Show when={props.cwdException}>
            <span class="stream-row-cwd"> · {truncatePath(item().cwd)}</span>
          </Show>
        </span>
        <time dateTime={item().observedAt} title={item().observedAt}>
          {timeAgo(item().observedAt)}
        </time>
      </button>
      {props.expanded ? (
        <div class={`stream-row-expanded stream-row-expanded--${kindClass(kind())}`}>
          {/* Session title and context-zone actions live on RunHeader (spec §4.3); the card
              keeps only the precise per-event position link — the §9 vocabulary. */}
          <div class="stream-row-expanded-head">
            <A href={props.sessionHref} class="stream-session-link">
              Open at this event <span aria-hidden="true">→</span>
            </A>
            <Show when={props.trajectoryHref}>
              {(href) => (
                <A href={href()} class="stream-session-link stream-trajectory-link">
                  Trajectory <span aria-hidden="true">→</span>
                </A>
              )}
            </Show>
          </div>
          <Show
            when={props.humanMode}
            fallback={
              <EventRenderer event={item()} textExpanded={props.textExpanded} offerCitation />
            }
          >
            {/* The headline unclamps when expanded, so the turn itself is not repeated here. */}
            <TurnFollowup eventId={item().id} textExpanded={props.textExpanded} />
          </Show>
        </div>
      ) : null}
    </article>
  );
}

function kindClass(kind: string | null | undefined): string {
  return String(kind || "event")
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "-");
}
