import { createMemo, For, Show } from "solid-js";
import { Dynamic } from "solid-js/web";
import { readerTextPreview } from "../../../lib/payloadPreview";
import RecordedSource from "./RecordedSource";

type Part =
  | { kind: "heading"; level: number; text: string }
  | { kind: "paragraph" | "code"; text: string }
  | { kind: "list"; ordered: boolean; items: { text: string; ordinal?: number }[] };

// A bounded, text-only block preview. Links, images and HTML remain literal source text.
function parseBlocks(text: string): Part[] {
  const parts: Part[] = [];
  const lines = text.split(/\r\n?|\n/u);
  let fence = "";
  let code: string[] = [];
  for (const line of lines) {
    if (fence) {
      if (line.trim().startsWith(fence) && !line.trim().replaceAll(fence[0], "")) {
        parts.push({ kind: "code", text: code.join("\n") });
        fence = "";
        code = [];
      } else code.push(line);
      continue;
    }
    const opening = /^ {0,3}(`{3,}|~{3,})(.*)$/u.exec(line);
    if (opening) {
      fence = opening[1];
      continue;
    }
    const heading = /^ {0,3}(#{1,6})[ \t]+(.+)$/u.exec(line);
    if (heading) {
      parts.push({ kind: "heading", level: heading[1].length, text: heading[2] });
      continue;
    }
    const list = /^ {0,3}(?:[-*+]|(\d{1,9})[.)])[ \t]+(.+)$/u.exec(line);
    if (list) {
      const ordered = list[1] !== undefined;
      const item = { text: list[2], ordinal: ordered ? Number(list[1]) : undefined };
      const previous = parts.at(-1);
      if (previous?.kind === "list" && previous.ordered === ordered) previous.items.push(item);
      else parts.push({ kind: "list", ordered, items: [item] });
      continue;
    }
    if (line.trim()) parts.push({ kind: "paragraph", text: line });
  }
  if (fence) parts.push({ kind: "code", text: code.join("\n") });
  return parts;
}

export default function MarkdownBlock(props: { text: string }) {
  const preview = createMemo(() =>
    readerTextPreview(props.text, { chars: 8192, nonemptyLines: 80 }),
  );
  return (
    <div class="recorded-markdown">
      <For each={parseBlocks(preview().text)}>
        {(part) => {
          switch (part.kind) {
            case "heading":
              return <Dynamic component={`h${part.level}`}>{part.text}</Dynamic>;
            case "paragraph":
              return <p>{part.text}</p>;
            case "code":
              return (
                <pre class="detail-pre">
                  <code>{part.text}</code>
                </pre>
              );
            case "list":
              return (
                <Dynamic component={part.ordered ? "ol" : "ul"}>
                  <For each={part.items}>{(item) => <li value={item.ordinal}>{item.text}</li>}</For>
                </Dynamic>
              );
          }
        }}
      </For>
      <Show when={preview().truncated}>
        <p class="tool-payload-note">Markdown preview shortened.</p>
      </Show>
      <RecordedSource text={props.text} label="Markdown" />
    </div>
  );
}
