import RejectedAlternatives from "../RejectedAlternatives";
import CopyCitation from "../CopyCitation";
import { For, Show } from "solid-js";
import type { AgentEvent } from "../../lib/api";
import { timeAgo, truncatePath } from "../../lib/format";
import KindBadge from "../KindBadge";
import SourceDot from "../SourceDot";
import { looksLikeJson, metadataList, metadataText, parseMetadata } from "./eventData";

type DecisionCardProps = {
  event: AgentEvent;
};

export default function DecisionCard(props: DecisionCardProps) {
  const meta = () => parseMetadata(props.event.metadata);
  const decision = () =>
    metadataText(meta().decision) ||
    (props.event.text && !looksLikeJson(props.event.text) ? props.event.text : "") ||
    "Decision";
  const confidence = () => readConfidence(meta().confidence);

  return (
    <article class="event-card event-card--decision">
      <div class="event-card-head">
        <SourceDot source={props.event.source} />
        <KindBadge kind="Decision" />
        <strong>{truncatePath(decision())}</strong>
        <span class="event-card-time">{timeAgo(props.event.observedAt)}</span>
      </div>
      {metadataText(meta().rationale) ? (
        <p class="event-rationale">{truncatePath(metadataText(meta().rationale))}</p>
      ) : null}
      <Show when={confidence()}>
        {(value) => (
          <div class="confidence-row">
            <span>confidence</span>
            <meter aria-label="Confidence" min="0" max="1" value={value().score}>
              {value().score}
            </meter>
            <span>{Math.round(value().score * 100)}%</span>
          </div>
        )}
      </Show>
      <RejectedAlternatives items={metadataList(meta().alternatives)} />
      <MetadataList title="open loops" items={metadataList(meta().openLoops)} />
      <CopyCitation source={props.event} headline={decision()} />
    </article>
  );
}

function MetadataList(props: { title: string; items: string[] }) {
  if (!props.items.length) {
    return null;
  }

  return (
    <div class="metadata-list">
      <span>{props.title}</span>
      <ul>
        <For each={props.items}>{(item) => <li>{truncatePath(item)}</li>}</For>
      </ul>
    </div>
  );
}

function readConfidence(raw: unknown) {
  if (typeof raw !== "number" && (typeof raw !== "string" || !raw.trim())) {
    return null;
  }

  const score = Number(raw);

  return Number.isFinite(score) ? { score: Math.max(0, Math.min(1, score)) } : null;
}
