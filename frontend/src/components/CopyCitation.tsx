import { createSignal, Show } from "solid-js";
import type { AgentEvent, RecalledItem } from "../lib/api";
import { recalledItemHref } from "../lib/recall";

type Source =
  | Pick<AgentEvent, "sessionId" | "eventType" | "id">
  | Pick<RecalledItem, "sessionId" | "kind" | "eventId">;

export default function CopyCitation(props: {
  source: Source;
  headline?: string | null;
  nextAction?: string | null;
}) {
  const [feedback, setFeedback] = createSignal<{ href: string; text: string }>();
  const href = () =>
    recalledItemHref({
      sessionId: props.source.sessionId,
      eventId: "eventId" in props.source ? props.source.eventId : props.source.id,
    });

  async function copy() {
    const source = props.source;
    const id = "eventId" in source ? source.eventId : source.id;
    const kind = "kind" in source ? source.kind : source.eventType;
    const path = href();
    // A citation identifies one event. Leave long formatted bodies in the linked source.
    const heading = props.headline?.trim().split(/\r?\n/, 1)[0];
    const title = [`[Black Box ${kind.toLowerCase()} ${id}]`, heading].filter(Boolean).join(" ");
    const action = props.nextAction?.trim();
    const text =
      (action ? title + " · next: " + action : title) +
      "\n" +
      new URL(path, window.location.origin).href;
    try {
      await navigator.clipboard.writeText(text);
      setFeedback({ href: path, text: "Citation copied." });
    } catch {
      setFeedback({ href: path, text: "Clipboard unavailable." });
    }
  }

  return (
    <span class="capture-citation">
      <button type="button" class="secondary-action" onClick={() => void copy()}>
        Copy citation
      </button>
      <Show when={feedback()?.href === href()}>
        <span role="status">{feedback()?.text}</span>
      </Show>
    </span>
  );
}
