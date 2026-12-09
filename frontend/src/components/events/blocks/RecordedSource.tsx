import { createSignal, Show } from "solid-js";
import LazyDetails from "./LazyDetails";

export default function RecordedSource(props: { text: string; label: string }) {
  const [feedback, setFeedback] = createSignal("");
  async function copy() {
    try {
      await navigator.clipboard.writeText(props.text);
      setFeedback("Copied.");
    } catch {
      setFeedback("Clipboard unavailable.");
    }
  }
  return (
    <>
      <button type="button" class="secondary-action" onClick={() => void copy()}>
        Copy {props.label}
      </button>
      <Show when={feedback()}>
        <span role="status">{feedback()}</span>
      </Show>
      <LazyDetails summary={`Original ${props.label}`}>
        <pre class="detail-pre">{props.text}</pre>
      </LazyDetails>
    </>
  );
}
