import { createMemo, For, Show, type JSX } from "solid-js";
import { parseApplyPatch } from "../../../lib/patch";
import type { DetailBlock } from "../../../lib/presenters/types";
import type { PatchFileStub } from "../../../lib/patch";
import { readerTextPreview } from "../../../lib/payloadPreview";
import RecordedSource from "./RecordedSource";
import MarkdownBlock from "./MarkdownBlock";
import ToolPayload from "../ToolPayload";
import FileReferenceActions from "../FileReferenceActions";
import BashBlock from "./BashBlock";
import DiffBlock, { DiffHunks } from "./DiffBlock";
import LazyDetails from "./LazyDetails";

/**
 * A block value is immutable for a given event, so a plain switch (not <Switch>)
 * is safe: no prop path here is reactive.
 */
export default function BlockView(props: {
  block: DetailBlock;
  eventId: string;
  index: number;
}): JSX.Element {
  const block = props.block;
  switch (block.kind) {
    case "bash":
      return <BashBlock block={block} />;
    case "diff":
      return (
        <DiffBlock
          eventId={props.eventId}
          index={props.index}
          file={block.file}
          oldText={block.oldText}
          newText={block.newText}
          label={block.label}
        />
      );
    case "patch":
      return <PatchBlock command={block.command} files={block.files} />;
    case "code":
      return (
        <LazyDetails summary={block.label} class="detail-block detail-block--code">
          <pre class="detail-pre">{block.text}</pre>
        </LazyDetails>
      );
    case "markdown":
      return (
        <LazyDetails summary={block.label}>
          <MarkdownBlock text={block.text} />
        </LazyDetails>
      );
    case "fileSearch":
      return (
        <LazyDetails summary={block.summary}>
          <Show when={block.preview} fallback={<p>No results returned.</p>}>
            <pre class="detail-pre">{block.preview}</pre>
          </Show>
          <Show when={block.clipped}>
            <p class="tool-payload-note">Preview shortened.</p>
          </Show>
          <For each={block.notes}>{(note) => <p class="tool-payload-note">{note}</p>}</For>
          <RecordedSource label="search input" text={block.input} />
          <RecordedSource label="search result" text={block.output} />
        </LazyDetails>
      );
    case "plan":
      return (
        <LazyDetails summary={`Plan (${block.total} ${block.total === 1 ? "step" : "steps"})`}>
          <Show when={block.explanation}>
            {(value) => <p>{readerTextPreview(value()).text}</p>}
          </Show>
          <ol class="recorded-plan">
            <For each={block.steps}>
              {(item) => (
                <li>
                  <span class="plan-step-status">{displayStatus(item.status)}</span>{" "}
                  <span>{readerTextPreview(item.step, { chars: 360, nonemptyLines: 3 }).text}</span>
                </li>
              )}
            </For>
          </ol>
          <Show when={block.total > block.steps.length}>
            <p class="tool-payload-note">
              Showing {block.steps.length} of {block.total} steps.
            </p>
          </Show>
          <RecordedSource label="plan input" text={block.input} />
        </LazyDetails>
      );
    case "text":
      return (
        <LazyDetails summary={block.label} class="detail-block">
          <pre class="detail-pre">{block.text}</pre>
        </LazyDetails>
      );
    case "json":
      return (
        <LazyDetails summary={block.label} class="detail-block detail-block--json">
          <pre class="detail-pre">{safeStringify(block.value)}</pre>
        </LazyDetails>
      );
    case "fallback":
      return (
        <ToolPayload
          toolName={block.toolName}
          inputJson={block.inputJson}
          outputJson={block.outputJson}
        />
      );
  }
}

function PatchBlock(props: { command: string; files: PatchFileStub[] }) {
  const summary = () =>
    `Patch — ${props.files.length || "?"} file${props.files.length === 1 ? "" : "s"} (${props.command.length.toLocaleString("en-US")} chars)`;
  return (
    <LazyDetails summary={summary()} class="detail-block detail-block--diff">
      <PatchBody command={props.command} />
    </LazyDetails>
  );
}

function PatchBody(props: { command: string }) {
  const parsed = createMemo(() => parseApplyPatch(props.command));
  return (
    <Show when={parsed()} fallback={<pre class="detail-pre">{props.command}</pre>}>
      {(files) => (
        <For each={files()}>
          {(file) => (
            <div class="patch-file">
              <div class="patch-file-head">
                <span class={`patch-op patch-op--${file.op}`}>{file.op}</span>
                <FileReferenceActions file={{ path: file.path }} label={file.path} />
                <Show when={file.movedTo}>
                  {(target) => (
                    <span class="patch-move">
                      → <FileReferenceActions file={{ path: target() }} label={target()} />
                    </span>
                  )}
                </Show>
              </div>
              <DiffHunks hunks={file.hunks} />
            </div>
          )}
        </For>
      )}
    </Show>
  );
}

function safeStringify(value: unknown): string {
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return String(value);
  }
}

function displayStatus(status: string): string {
  switch (status) {
    case "in_progress":
      return "In progress";
    case "completed":
      return "Completed";
    case "pending":
      return "Pending";
    default:
      return (
        readerTextPreview(status, { chars: 60, nonemptyLines: 1 }).text || "Status unavailable"
      );
  }
}
