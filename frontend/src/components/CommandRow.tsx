import { createMemo, createSignal, onCleanup, Show } from "solid-js";
import { getCommandArchive, type AgentEvent } from "../lib/api";
import { downloadBlob } from "../lib/download";
import { hasTrimmedOutput, withFullOutput } from "../lib/toolOutput";
import LoadFullOutput from "./events/LoadFullOutput";
import {
  commandReceipt,
  commandOutput,
  formatCommandDuration,
  outputTail,
  type SessionCommand,
} from "../lib/sessionCommands";

export default function CommandRow(props: {
  row: SessionCommand;
  expanded: boolean;
  current?: boolean;
  onToggle: () => void;
}) {
  const [feedback, setFeedback] = createSignal("");
  const [full, setFull] = createSignal<AgentEvent | null>(null);
  const durationId = () => `command-duration-${props.row.id}`;
  // A trimmed result keeps its preview (with the output tail) until the full output is loaded.
  const loaded = () => (full() && full()?.id === props.row.result?.id ? full() : null);
  const resultEvent = () => loaded() ?? props.row.result;
  const trimmedResult = () =>
    !loaded() && props.row.result && hasTrimmedOutput(props.row.result) ? props.row.result : null;
  const result = createMemo(() => (props.expanded ? commandOutput(resultEvent()) : null));

  const receipt = createMemo(() => (props.expanded ? commandReceipt(resultEvent()) : null));
  const copyLabel = () =>
    receipt()?.truncated ? "tail" : receipt()?.captureLimited ? "captured output" : "output";
  const receiptSize = createMemo(() => {
    const item = receipt();

    if (!item) {
      return "";
    }

    const parts: string[] = [];

    if (item.truncated) {
      const tailBytes = new TextEncoder().encode(result()?.output ?? "").length;

      parts.push(`Retained tail ${byteCount(tailBytes)}`);
    }

    if (item.outputBytes !== null) {
      parts.push(`Redacted JSON ${byteCount(item.outputBytes)}`);
    }

    return parts.join(" · ");
  });

  async function copy(text: string, label: string) {
    try {
      await navigator.clipboard.writeText(text);
      setFeedback(`${label} copied`);
    } catch {
      setFeedback("Clipboard unavailable");
    }
  }

  return (
    <article
      class="command-row"
      id={`command-${props.row.id}`}
      aria-current={props.current ? "true" : undefined}
    >
      <button
        type="button"
        class="command-label"
        aria-expanded={props.expanded}
        aria-describedby={props.row.durationMs === null ? undefined : durationId()}
        onClick={() => {
          setFeedback("");
          props.onToggle();
        }}
      >
        <span aria-hidden="true">{props.expanded ? "▾" : "▸"}</span>
        <Show when={props.row.command} fallback={<span>Command text unavailable</span>}>
          {(command) => <code>{command()}</code>}
        </Show>
      </button>
      {props.row.durationMs !== null && (
        <span
          id={durationId()}
          class="command-duration"
          title={`${props.row.durationMs} ms recorded`}
        >
          <span class="visually-hidden">Recorded duration </span>
          {formatCommandDuration(props.row.durationMs)}
        </span>
      )}
      <Show when={props.expanded}>
        <div class="command-details">
          <Show when={props.row.toolFailure}>
            <span>Recorded tool failure</span>
          </Show>
          <Show when={receipt()}>
            {(item) => (
              <>
                <Show when={receiptSize()}>{(size) => <p>{size()}</p>}</Show>
                <Show when={item().captureLimited}>
                  <p>The redactor withheld unscanned source content.</p>
                </Show>
                <Show when={item().sha256}>
                  {(hash) => (
                    <details class="command-digest">
                      <summary>SHA-256 of redacted JSON</summary>
                      <code>{hash()}</code>
                    </details>
                  )}
                </Show>
              </>
            )}
          </Show>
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
            <Show when={props.row.command}>
              {(command) => (
                <button type="button" onClick={() => void copy(command(), "Command")}>
                  Copy command
                </button>
              )}
            </Show>
            <Show when={result()}>
              {(current) => (
                <button
                  type="button"
                  title={
                    current().stderr && current().output
                      ? "Copy both streams as recorded JSON"
                      : undefined
                  }
                  onClick={() =>
                    void copy(current().copy, receipt()?.truncated ? "Tail" : "Output")
                  }
                >
                  Copy {copyLabel()}
                </button>
              )}
            </Show>
            <Show when={trimmedResult()}>
              {(trimmed) => (
                <LoadFullOutput
                  eventId={trimmed().id}
                  onLoaded={(loaded) => setFull(withFullOutput(trimmed(), loaded))}
                  report={setFeedback}
                />
              )}
            </Show>
            <Show when={receipt()?.fullAtCapture && props.row.result?.id}>
              {(id) => <ArchiveButton eventId={id()} report={setFeedback} />}
            </Show>
            <span role="status">{feedback()}</span>
          </div>
        </div>
      </Show>
    </article>
  );
}

function byteCount(size: number) {
  return `${size.toLocaleString()} ${size === 1 ? "byte" : "bytes"}`;
}

function ArchiveButton(props: { eventId: string; report: (text: string) => void }) {
  const [busy, setBusy] = createSignal(false);
  const [expired, setExpired] = createSignal(false);
  let pending: AbortController | undefined;

  onCleanup(() => pending?.abort());

  async function download() {
    if (busy() || expired()) {
      return;
    }

    const controller = new AbortController();

    pending = controller;
    setBusy(true);
    props.report("");

    try {
      const blob = await getCommandArchive(props.eventId, controller.signal);

      if (controller.signal.aborted) {
        return;
      }

      if (blob === null) {
        setExpired(true);
        props.report("Archived JSON is no longer available.");
      } else {
        downloadBlob(blob, "command-output.json");
        props.report("Archived JSON download started.");
      }
    } catch {
      if (!controller.signal.aborted) {
        props.report("Could not download archived JSON. Try again.");
      }
    } finally {
      if (!controller.signal.aborted) {
        setBusy(false);
      }
    }
  }

  return (
    <button type="button" disabled={busy() || expired()} onClick={() => void download()}>
      {busy() ? "Downloading archived JSON…" : "Download archived JSON"}
    </button>
  );
}
