import type { AgentEvent } from "../api";
import { truncatePath } from "../format";
import { parseJsonObject, payloadText } from "../payload";
import { outputLooksFailed } from "./failure";
import { genericPresenter } from "./generic";
import type { Presentation } from "./types";

const LANGS: Record<string, string> = {
  ts: "typescript",
  tsx: "tsx",
  js: "javascript",
  jsx: "jsx",
  mjs: "javascript",
  java: "java",
  py: "python",
  rb: "ruby",
  go: "go",
  rs: "rust",
  sh: "shell",
  zsh: "shell",
  css: "css",
  html: "html",
  json: "json",
  yml: "yaml",
  yaml: "yaml",
  md: "markdown",
  markdown: "markdown",
  sql: "sql",
  xml: "xml",
  toml: "toml",
};

export function langForPath(path: string): string | null {
  const extension = /\.([a-z0-9]+)$/i.exec(path)?.[1]?.toLowerCase();
  return extension ? (LANGS[extension] ?? null) : null;
}

export function readPresenter(event: AgentEvent): Presentation {
  const input = parseJsonObject(event.toolInputJson) ?? {};
  const pathValue = input.file_path ?? input.filePath ?? input.path;
  if (typeof pathValue !== "string" || !pathValue.trim()) return genericPresenter(event);
  const offset = typeof input.offset === "number" ? input.offset : null;
  const limit = typeof input.limit === "number" ? input.limit : null;
  const file = { path: pathValue, line: offset };
  const content = payloadText(event.toolOutputJson);
  const range = offset !== null ? `:${offset}${limit !== null ? `–${offset + limit}` : ""}` : "";

  const lang = langForPath(pathValue);
  const label = `Content (${content?.length.toLocaleString("en-US") ?? 0} chars)`;
  const failed = outputLooksFailed(event.toolOutputJson);

  return {
    kindPill: { label: "Read", tone: failed ? "error" : "read" },
    headline: [{ kind: "fileLink", label: `${truncatePath(pathValue)}${range}`, file }],
    blocks: !content
      ? []
      : lang === "markdown" && !failed
        ? [{ kind: "markdown", text: content, label }]
        : [{ kind: "code", lang, text: content, file, label }],
    sizes: {
      inputChars: event.toolInputJson?.length ?? 0,
      outputChars: event.toolOutputJson?.length ?? 0,
    },
    refs: [file],
  };
}
