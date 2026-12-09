import { createMemo, createSignal, Show } from "solid-js";
import { commandOutput, outputTail, type SessionCommand } from "../lib/sessionCommands";

export default function CommandRow(props: { row: SessionCommand }) {
  const [open, setOpen] = createSignal(false);
  const [feedback, setFeedback] = createSignal("");
  const result = createMemo(() => (open() ? commandOutput(props.row.result) : null));

  async function copy(text: string, label: string) {
    try {
      await navigator.clipboard.writeText(text);
      setFeedback(`${label} copied`);
    } catch {
      setFeedback("Clipboard unavailable");
    }
  }

  return (
    <article class="command-row" id={`command-${props.row.id}`}>
      <button
        type="button"
        class="command-label"
        aria-expanded={open()}
        onClick={() => {
          setFeedback("");
          setOpen(!open());
        }}
      >
        <span aria-hidden="true">{open() ? "▾" : "▸"}</span>
        <code>{props.row.command}</code>
      </button>
      <Show when={open()}>
        <div class="command-details">
          <Show when={result()} fallback={<p>Output not recorded.</p>}>
            {(current) => (
              <>
                <Show when={current().exitCode !== null}>
                  <small>Exit {current().exitCode}</small>
                </Show>
                <Show when={current().output} fallback={!current().stderr && <p>Empty output.</p>}>
                  {(text) => <pre aria-label="Output tail">{outputTail(text())}</pre>}
                </Show>
                <Show when={current().stderr}>
                  {(text) => (
                    <>
                      <small>Stderr</small>
                      <pre aria-label="Stderr tail">{outputTail(text())}</pre>
                    </>
                  )}
                </Show>
              </>
            )}
          </Show>
          <div class="command-actions">
            <button type="button" onClick={() => void copy(props.row.command, "Command")}>
              Copy command
            </button>
            <Show when={result()}>
              {(current) => (
                <button
                  type="button"
                  title={
                    current().stderr && current().output
                      ? "Copy both streams as recorded JSON"
                      : undefined
                  }
                  onClick={() => void copy(current().copy, "Output")}
                >
                  Copy output
                </button>
              )}
            </Show>
            <span role="status">{feedback()}</span>
          </div>
        </div>
      </Show>
    </article>
  );
}
