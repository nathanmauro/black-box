import { createMemo, createSignal, createUniqueId, Show } from "solid-js";
import { readerTextPreview } from "../../lib/payloadPreview";
import { ReaderText } from "./ReaderText";

// Keep a legacy capture's free-form text visible. Typed captures already present its fields.
export default function RecordedBody(props: {
  text?: string | null;
  structured: boolean;
  expanded?: boolean;
}) {
  const [override, setOverride] = createSignal<boolean>();
  const open = () => override() ?? props.expanded ?? false;
  const long = createMemo(() => readerTextPreview(props.text ?? "").truncated);
  const id = createUniqueId();
  return (
    <Show when={props.text}>
      {(text) => (
        <Show
          when={props.structured}
          fallback={<ReaderText text={text()} expanded={props.expanded} />}
        >
          <div class="capture-body">
            <button
              type="button"
              class="reader-text-toggle"
              aria-expanded={open()}
              aria-controls={id}
              onClick={() => setOverride(!open())}
            >
              {open() ? "Collapse message" : long() ? "Show full message" : "Recorded text"}
            </button>
            <div id={id} hidden={!open()}>
              <Show when={open()}>
                <p class="reader-text">{text()}</p>
              </Show>
            </div>
          </div>
        </Show>
      )}
    </Show>
  );
}
