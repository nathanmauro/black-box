import { createMemo, For, Show } from "solid-js";
import type { AgentEvent } from "../../lib/api";
import { timeAgo } from "../../lib/format";
import CopyCitation from "../CopyCitation";
import KindBadge from "../KindBadge";
import SourceDot from "../SourceDot";
import { parseMetadata } from "./eventData";
import RecordedBody from "./RecordedBody";

type Path = { title: string; description?: string; confidence?: number };

export function projectionPaths(value: unknown): Path[] {
  if (!Array.isArray(value)) return [];
  return value.flatMap((entry) => {
    if (!entry || typeof entry !== "object" || Array.isArray(entry)) return [];
    const { title, description, confidence } = entry as Record<string, unknown>;
    if (typeof title !== "string" || !title.trim()) return [];
    return [
      {
        title: title.trim(),
        description: typeof description === "string" ? description : undefined,
        confidence:
          typeof confidence === "number" && confidence >= 0 && confidence <= 1
            ? confidence
            : undefined,
      },
    ];
  });
}

export default function ProjectionCard(props: { event: AgentEvent; textExpanded?: boolean }) {
  const meta = createMemo(() => parseMetadata(props.event.metadata));
  const paths = createMemo(() => projectionPaths(meta().paths));
  const basis = () => (typeof meta().basis === "string" ? (meta().basis as string) : "");
  const title = () => paths()[0]?.title || "Projected futures";
  return (
    <article class="event-card event-card--projection">
      <div class="event-card-head">
        <SourceDot source={props.event.source} />
        <KindBadge kind="Projection" />
        <strong>{title()}</strong>
        <Show when={props.event.role}>
          {(role) => <span class="event-card-meta">{role()}</span>}
        </Show>
        <span class="event-card-time">{timeAgo(props.event.observedAt)}</span>
      </div>
      <Show when={basis()}>{(text) => <p class="event-rationale">{text()}</p>}</Show>
      <Show when={paths().length}>
        <div class="metadata-list">
          <span>Possible paths</span>
          <ul aria-label="Possible paths">
            <For each={paths()}>
              {(path) => (
                <li>
                  <strong>{path.title}</strong>
                  <Show when={path.description}>
                    {" "}
                    <span>{path.description}</span>
                  </Show>
                  <Show when={path.confidence !== undefined}>
                    {" "}
                    <span>{Math.round(path.confidence! * 100)}% confidence</span>
                  </Show>
                </li>
              )}
            </For>
          </ul>
        </div>
      </Show>
      <RecordedBody
        text={props.event.text}
        structured={
          paths().length > 0 && Boolean(props.event.text?.startsWith("Projected futures:"))
        }
        expanded={props.textExpanded}
      />
      <CopyCitation source={props.event} headline={paths()[0]?.title || props.event.text} />
    </article>
  );
}
