import { createMemo, createSignal, createUniqueId, Show } from "solid-js";
import { readerTextPreview } from "../../lib/payloadPreview";

export function ReaderText(props: { text: string; expanded?: boolean }) {
  const [override, setOverride] = createSignal<boolean | null>(null);
  const expanded = () => override() ?? props.expanded ?? false;
  const textId = createUniqueId();
  const preview = createMemo(() => readerTextPreview(props.text));
  const compact = () => preview().truncated;
  const collapsed = () => compact() && !expanded();

  return (
    <>
      <p id={textId} classList={{ "reader-text": true, "reader-text--collapsed": collapsed() }}>
        {collapsed() ? preview().text : props.text}
      </p>
      <Show when={compact()}>
        <button
          type="button"
          class="reader-text-toggle"
          aria-expanded={!collapsed()}
          aria-controls={textId}
          onClick={() => setOverride(!expanded())}
        >
          {collapsed() ? "Show full message" : "Collapse message"}
        </button>
      </Show>
    </>
  );
}
