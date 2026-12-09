import { useNavigate } from "@solidjs/router";
import { createMemo, createSignal, For, onCleanup, Show } from "solid-js";
import { ApiError, getEvent, getIdeaDetail, type AgentEvent } from "../../lib/api";
import { timeAgo } from "../../lib/format";
import { recalledItemHref } from "../../lib/recall";
import CopyCitation from "../CopyCitation";
import KindBadge from "../KindBadge";
import SourceDot from "../SourceDot";
import { parseMetadata } from "./eventData";
import RecordedBody from "./RecordedBody";
import { ReaderText } from "./ReaderText";

function recordedText(value: unknown): string {
  return typeof value === "string" ? value : "";
}

function references(value: unknown): string[] {
  return Array.isArray(value)
    ? value.filter((ref): ref is string => typeof ref === "string" && Boolean(ref.trim()))
    : [];
}

function targetFor(ref: string) {
  const value = ref.trim();
  const idea = /^idea:(.+)$/is.exec(value);
  if (idea && idea[1].trim()) return { kind: "idea", id: idea[1].trim() } as const;
  const event = /^(?:event:)?([a-f0-9-]{8,36})$/i.exec(value);
  return event ? ({ kind: "event", id: event[1].toLowerCase() } as const) : null;
}

export default function EvidenceCard(props: { event: AgentEvent; textExpanded?: boolean }) {
  const meta = createMemo(() => parseMetadata(props.event.metadata));
  const claim = () => recordedText(meta().claim);
  const excerpt = () => recordedText(meta().excerpt);
  const source = () => recordedText(meta().sourceRef);
  const details = createMemo(() =>
    [
      ["Source", source()],
      ["Digest", recordedText(meta().outputDigest)],
      ["Observed", recordedText(meta().observedAt)],
      ["Captured by", recordedText(meta().capturedBy)],
      ["Notes", recordedText(meta().notes)],
      ["Project", recordedText(meta().project)],
    ].filter(([, value]) => value),
  );
  return (
    <article class="event-card event-card--evidence">
      <div class="event-card-head">
        <SourceDot source={props.event.source} />
        <KindBadge kind="Evidence" />
        <Show when={claim()}>{(text) => <strong>{text()}</strong>}</Show>
        <Show when={props.event.role}>
          {(role) => <span class="event-card-meta">{role()}</span>}
        </Show>
        <span class="event-card-time">{timeAgo(props.event.observedAt)}</span>
      </div>
      <Show when={excerpt()}>
        {(text) => (
          <blockquote aria-label="Recorded excerpt">
            <ReaderText text={text()} expanded={props.textExpanded} />
          </blockquote>
        )}
      </Show>
      <Show when={details().length}>
        <dl class="evidence-fields">
          <For each={details()}>
            {([label, value]) => (
              <div>
                <dt>{label}</dt>
                <dd>{value}</dd>
              </div>
            )}
          </For>
        </dl>
      </Show>
      <EvidenceReferences
        supports={references(meta().supports)}
        refutes={references(meta().refutes)}
      />
      <RecordedBody
        text={props.event.text}
        structured={Boolean(claim() && source() && props.event.text?.startsWith("[Evidence] "))}
        expanded={props.textExpanded}
      />
      <CopyCitation source={props.event} headline={claim() || props.event.text} />
    </article>
  );
}

function EvidenceReferences(props: { supports: string[]; refutes: string[] }) {
  const navigate = useNavigate();
  const [feedback, setFeedback] = createSignal("");
  let pending: AbortController | undefined;
  onCleanup(() => pending?.abort());

  async function open(ref: string) {
    const target = targetFor(ref);
    if (!target) return;
    pending?.abort();
    const request = new AbortController();
    pending = request;
    setFeedback("Opening " + ref + "…");
    try {
      let sessionId: string;
      let eventId: string;
      if (target.kind === "idea") {
        const { idea } = await getIdeaDetail(target.id, request.signal);
        if (idea.ideaKey !== target.id) throw new Error("Unexpected idea key.");
        sessionId = idea.sessionId;
        eventId = idea.eventId;
      } else {
        const event = await getEvent(target.id, request.signal);
        if (event.id !== target.id) throw new Error("Unexpected event ID.");
        sessionId = event.sessionId;
        eventId = event.id;
      }
      if (!sessionId || !eventId) throw new Error("Missing source identity.");
      if (!request.signal.aborted) navigate(recalledItemHref({ sessionId, eventId }));
    } catch (error) {
      if (request.signal.aborted) return;
      setFeedback(
        error instanceof ApiError && error.status === 404
          ? "Reference unavailable: " + ref
          : "Could not open " + ref + ". Try again.",
      );
    }
  }

  function group(label: string, refs: string[]) {
    return (
      <Show when={refs.length}>
        <div class="metadata-list">
          <span>{label}</span>
          <ul aria-label={label}>
            <For each={refs}>
              {(ref) => (
                <li>
                  <Show when={targetFor(ref)} fallback={ref}>
                    <button
                      type="button"
                      class="secondary-action evidence-ref"
                      aria-label={`Open ${ref}`}
                      onClick={() => void open(ref)}
                    >
                      {ref}
                    </button>
                  </Show>
                </li>
              )}
            </For>
          </ul>
        </div>
      </Show>
    );
  }
  return (
    <>
      {group("Supports", props.supports)}
      {group("Refutes", props.refutes)}
      <Show when={feedback()}>{(message) => <p role="status">{message()}</p>}</Show>
    </>
  );
}
