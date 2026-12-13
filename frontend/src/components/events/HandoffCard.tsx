import CopyCitation from "../CopyCitation";
import { For } from "solid-js";
import type { AgentEvent } from "../../lib/api";
import { timeAgo, truncatePath } from "../../lib/format";
import KindBadge from "../KindBadge";
import SourceDot from "../SourceDot";
import { looksLikeJson, metadataList, metadataText, parseMetadata } from "./eventData";

type HandoffCardProps = {
  event: AgentEvent;
};

export default function HandoffCard(props: HandoffCardProps) {
  const meta = () => parseMetadata(props.event.metadata);
  const summary = () =>
    metadataText(meta().contextSummary) ||
    (props.event.text && !looksLikeJson(props.event.text) ? props.event.text : "");

  return (
    <article class="event-card event-card--handoff">
      <div class="event-card-head">
        <SourceDot source={props.event.source} />
        <KindBadge kind="Handoff" />
        <span class="event-card-time">{timeAgo(props.event.observedAt)}</span>
      </div>
      {summary() ? <p>{summary()}</p> : null}
      <div class="event-card-meta">
        {metadataText(meta().toAgent) ? <span>to {metadataText(meta().toAgent)}</span> : null}
        {metadataText(meta().nextAction) ? (
          <span>next: {truncatePath(metadataText(meta().nextAction))}</span>
        ) : null}
      </div>
      <OpenLoops loops={metadataList(meta().openLoops)} />
      <CopyCitation
        source={props.event}
        headline={summary()}
        nextAction={metadataText(meta().nextAction)}
      />
    </article>
  );
}

function OpenLoops(props: { loops: string[] }) {
  if (!props.loops.length) {
    return null;
  }

  return (
    <div class="metadata-list">
      <span>open loops</span>
      <ul>
        <For each={props.loops}>{(item) => <li>{truncatePath(item)}</li>}</For>
      </ul>
    </div>
  );
}
