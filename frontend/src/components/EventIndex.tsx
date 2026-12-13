import { createMemo, createSignal, createUniqueId, For, Show } from "solid-js";
import { Portal } from "solid-js/web";
import type { AgentEvent } from "../lib/api";
import { sourceLabel } from "../lib/format";
import { sessionConversationRole } from "../lib/sessionTranscript";
import { eventHeadline } from "./events/EventRow";

type EventIndexProps = {
  mount?: HTMLElement;
  events: AgentEvent[];
  onJump: (id: string) => void;
};

function label(event: AgentEvent) {
  const role = sessionConversationRole(event);

  if (role === "user") {
    return "Prompt";
  }

  if (role === "assistant") {
    return "Reply";
  }

  return event.toolName || event.eventType;
}

function ink(event: AgentEvent) {
  switch (event.eventType) {
    case "Decision":
      return "decision";
    case "Handoff":
      return "handoff";
    case "Observation":
      return "observation";
    case "Idea":
      return "idea";
    default:
      return sessionConversationRole(event) ?? "other";
  }
}

const height = {
  decision: 24,
  handoff: 20,
  observation: 16,
  idea: 18,
  user: 22,
  assistant: 13,
  other: 7,
};

// A mark represents one event in reading order, independent of elapsed time. Group the strokes
// by kind so loading older pages doesn't add hundreds of interactive nodes to the tab order.
function tracks(events: AgentEvent[]) {
  const lines = new Map<keyof typeof height, string>();

  events.forEach((event, i) => {
    const kind = ink(event);
    const h = height[kind];

    lines.set(kind, (lines.get(kind) ?? "") + `M${i + 0.5} ${13 - h / 2}v${h}`);
  });

  return [...lines];
}

export default function EventIndex(props: EventIndexProps) {
  const help = createUniqueId();
  const [cursor, setCursor] = createSignal<string>();
  const count = () => props.events.length;
  const paths = createMemo(() => tracks(props.events));

  // Keep the selected event steady if a live arrival prepends another row.
  const position = createMemo(() => {
    const id = cursor();

    return id ? props.events.findIndex((item) => item.id === id) : -1;
  });
  const event = () => props.events[position()];

  function select(index: number) {
    const bounded = Math.max(0, Math.min(count() - 1, index));

    setCursor(props.events[bounded]?.id);
  }

  function point(target: HTMLElement, x: number) {
    const box = target.getBoundingClientRect();
    const ratio = (x - box.left) / box.width;

    select(Math.floor(ratio * count()));
  }

  function move(key: KeyboardEvent) {
    switch (key.key) {
      case "ArrowLeft":
        select(position() - 1);
        break;
      case "ArrowRight":
        select(position() + 1);
        break;
      case "Home":
        select(0);
        break;
      case "End":
        select(count() - 1);
        break;
      case "Escape":
        setCursor(undefined);
        break;
      default:
        return;
    }

    key.preventDefault();
  }

  return (
    <Show when={count() > 0 && props.mount}>
      {(mount) => (
        <Portal mount={mount()}>
          <div class="event-index">
            <div class="event-index-count">
              <strong>{count().toLocaleString()}</strong>
              <span>loaded</span>
            </div>
            <button
              type="button"
              class="event-index-track"
              aria-label="Jump to loaded event"
              aria-describedby={help}
              aria-keyshortcuts="ArrowLeft ArrowRight Home End"
              onFocus={() => select(Math.max(0, position()))}
              onBlur={() => setCursor(undefined)}
              onPointerLeave={(e) => {
                if (!e.currentTarget.matches(":focus-visible")) {
                  setCursor(undefined);
                }
              }}
              onPointerMove={(e) => point(e.currentTarget, e.clientX)}
              onKeyDown={move}
              onClick={(e) => {
                if (e.detail) {
                  point(e.currentTarget, e.clientX);
                }

                props.onJump((event() ?? props.events[0]).id);
                setCursor(undefined);
              }}
            >
              <svg
                aria-hidden="true"
                viewBox={`0 0 ${count()} 26`}
                preserveAspectRatio="none"
                style={{ "stroke-width": `clamp(1px, ${68 / count()}cqw, 7px)` }}
              >
                <For each={paths()}>
                  {([kind, d]) => (
                    <path class={`event-index-${kind}`} d={d} vector-effect="non-scaling-stroke" />
                  )}
                </For>
              </svg>
              <Show when={count() <= 6}>
                <span class="event-index-labels" aria-hidden="true">
                  <For each={props.events}>{(item) => <span>{label(item)}</span>}</For>
                </span>
              </Show>
              <Show when={event()}>
                <span
                  class="event-index-cursor"
                  style={{ left: `${(100 * (position() + 0.5)) / count()}%` }}
                />
              </Show>
            </button>
            <span id={help} class="event-index-tip">
              <span aria-live="polite">
                <Show when={event()}>
                  {(selected) => (
                    <>
                      {position() + 1} / {count()} · {sourceLabel(selected().source)} ·{" "}
                      {label(selected())}
                      <strong>{eventHeadline(selected()).slice(0, 120)}</strong>
                    </>
                  )}
                </Show>
              </span>
              ← → to choose · Enter to jump
            </span>
          </div>
        </Portal>
      )}
    </Show>
  );
}
