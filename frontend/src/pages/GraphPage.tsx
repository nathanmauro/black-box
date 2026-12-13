import { createMemo, createResource, createSignal, For, Show } from "solid-js";
import EmptyState from "../components/EmptyState";
import ProjectNavigation from "../components/ProjectNavigation";
import SourceDot from "../components/SourceDot";
import { getRecall, type RecalledItem } from "../lib/api";
import { sourceColor, sourceLabel, timeAgo, truncatePath } from "../lib/format";
import { recalledItemHref } from "../lib/recall";
import { sourceFilter } from "../lib/stores";

const GRAPH_WITHIN_HOURS = 720;
const GRAPH_KINDS = ["decision", "handoff", "observation"];
const ROW_HEIGHT = 76;

type RecordNode = { item: RecalledItem; label: string; tooltip: string };
type Branch = {
  project: { label: string; tooltip: string; source: string };
  records: RecordNode[];
};
type Wing = { branches: (Branch & { top: number })[]; height: number };

export default function GraphPage() {
  const [result, { refetch }] = createResource(() =>
    getRecall("", GRAPH_WITHIN_HOURS, GRAPH_KINDS),
  );
  const [kind, setKind] = createSignal<string>();
  const visible = createMemo(() =>
    sourceFilter.matches(result.error ? [] : (result()?.items ?? [])),
  );
  const counts = createMemo(() => {
    const byKind = new Map<string, number>();

    for (const item of visible()) {
      const name = normalizeKind(item.kind);

      byKind.set(name, (byKind.get(name) ?? 0) + 1);
    }

    return byKind;
  });
  const selected = createMemo(() => {
    const name = kind();

    return name && counts().has(name) ? name : undefined;
  });
  const records = createMemo(() =>
    selected() ? visible().filter((item) => normalizeKind(item.kind) === selected()) : visible(),
  );
  const branches = createMemo(() => buildConstellation(records()));
  const wings = createMemo(() => placeBranches(branches()));

  return (
    <>
      <ProjectNavigation current="graph" />
      <section class="page graph-page">
        <header class="graph-hero">
          <div>
            <h1>Map recalled intent by project</h1>
            <p>Last 30 days · Select a record to open its source in Browse.</p>
          </div>
          <a class="secondary-action" href="/recall">
            Search Recall <span aria-hidden="true">↗</span>
          </a>
        </header>
        <Show when={result.error}>
          {(error) => (
            <div class="inline-error graph-error" role="alert">
              <span>Couldn’t load the graph. {errorMessage(error())}</span>
              <button class="secondary-action" type="button" onClick={() => void refetch()}>
                Retry
              </button>
            </div>
          )}
        </Show>
        <Show when={!result.loading && !result.error}>
          <Show
            when={visible().length}
            fallback={
              <EmptyState
                art="graph"
                title={
                  result()?.items.length
                    ? "No records from these sources"
                    : "No recalled intent in range"
                }
              >
                <Show
                  when={result()?.items.length}
                  fallback={
                    <p>
                      Decisions, handoffs and observations recorded in the last 30 days appear here.
                    </p>
                  }
                >
                  <button
                    class="secondary-action"
                    type="button"
                    onClick={() => sourceFilter.clear()}
                  >
                    Show all sources
                  </button>
                </Show>
              </EmptyState>
            }
          >
            <div class="graph-summary" role="group" aria-label="Filter graph by kind">
              <button type="button" aria-pressed={!selected()} onClick={() => setKind(undefined)}>
                All records <span>{visible().length}</span>
              </button>
              <For each={GRAPH_KINDS}>
                {(name) => {
                  const count = () => counts().get(name) ?? 0;

                  return (
                    <button
                      type="button"
                      data-kind={name}
                      disabled={!count()}
                      aria-pressed={selected() === name}
                      onClick={() => setKind(selected() === name ? undefined : name)}
                    >
                      <i aria-hidden="true" class="graph-glyph" />
                      {titleKind(name)} <span>{count()}</span>
                    </button>
                  );
                }}
              </For>
              <div class="graph-sources">
                <For each={summarizeSources(records())}>
                  {(source) => (
                    <span>
                      <SourceDot source={source.source} label /> {source.count}
                    </span>
                  )}
                </For>
              </div>
            </div>
            <section class="graph-stage" aria-label="Recall constellation">
              <div class="graph-origin">
                <div class="graph-core">
                  <img src="/favicon.svg" alt="Black Box" width="46" height="46" />
                </div>
                <span aria-live="polite">
                  {branches().length} {branches().length === 1 ? "group" : "groups"}
                </span>
              </div>
              <For each={wings()}>{(wing) => <GraphWing wing={wing} />}</For>
            </section>
          </Show>
        </Show>
        <Show when={result.loading}>
          <div class="graph-skeleton" role="status">
            Loading graph…
          </div>
        </Show>
      </section>
    </>
  );
}

// Use the full repository identity. Two paths can share a basename or differ only in punctuation.
export function buildConstellation(items: RecalledItem[]) {
  const grouped = new Map<string, RecalledItem[]>();

  for (const item of items) {
    const { key } = clusterTarget(item);
    const existing = grouped.get(key);

    if (existing) {
      existing.push(item);
    } else {
      grouped.set(key, [item]);
    }
  }

  const branches: Branch[] = Array.from(grouped.values(), (members) => {
    const { label, tooltip } = clusterTarget(members[0]);

    return {
      project: { label, tooltip, source: dominantSource(members) },
      records: members.sort(sortItems).map((item) => ({
        item,
        label: labelForItem(item),
        tooltip: tooltipForItem(item, label),
      })),
    };
  });

  return branches.sort(
    (a, b) => b.records.length - a.records.length || a.project.label.localeCompare(b.project.label),
  );
}

// Reserve a row per record and enough space for a project name even for singletons.
// Balance whole projects between sides so branches never cross one another.
function branchHeight(branch: Branch) {
  return Math.max(2, branch.records.length) * ROW_HEIGHT;
}

export function placeBranches(branches: Branch[]): Wing[] {
  const wings: Wing[] = [
    { branches: [], height: 0 },
    { branches: [], height: 0 },
  ];

  for (const branch of branches) {
    const wing = wings[0].height <= wings[1].height ? wings[0] : wings[1];

    wing.branches.push({ ...branch, top: wing.height });
    wing.height += branchHeight(branch);
  }

  return wings.filter((wing) => wing.branches.length);
}

function GraphWing(props: { wing: Wing }) {
  return (
    <div class="graph-wing" style={{ "--row": ROW_HEIGHT + "px" }}>
      <For each={props.wing.branches}>
        {(branch) => {
          const height = branchHeight(branch);
          const center = height / 2;
          const origin = props.wing.height / 2 - branch.top;

          const project = branch.project;

          return (
            <section
              class="graph-branch"
              aria-label={project.tooltip}
              style={{ "--source": sourceColor(project.source), "--branch-height": height + "px" }}
            >
              <svg
                class="graph-wire"
                aria-hidden="true"
                viewBox={`0 0 100 ${height}`}
                preserveAspectRatio="none"
              >
                <path d={`M0 ${origin} C30 ${origin} 20 ${center} 50 ${center}`} />
              </svg>
              <div class="graph-hub" title={project.tooltip}>
                <strong>{branch.records.length}</strong>
                <span>{project.label}</span>
              </div>
              <For each={branch.records}>
                {(record, i) => (
                  <RecordLink
                    record={record}
                    offset={(i() - (branch.records.length - 1) / 2) * ROW_HEIGHT}
                  />
                )}
              </For>
            </section>
          );
        }}
      </For>
    </div>
  );
}

function RecordLink(props: { record: RecordNode; offset: number }) {
  const item = () => props.record.item;
  const kind = () => normalizeKind(item().kind);
  const center = ROW_HEIGHT / 2;
  const start = () => center - props.offset;

  return (
    <a
      class="graph-node graph-node--leaf"
      data-kind={kind()}
      href={recalledItemHref(item())}
      aria-label={`Open ${titleKind(kind())} in Browse — ${props.record.label}`}
      title={props.record.tooltip}
    >
      <svg
        class="graph-wire"
        viewBox={`0 0 100 ${ROW_HEIGHT}`}
        preserveAspectRatio="none"
        aria-hidden="true"
      >
        <path d={`M0 ${start()} C48 ${start()} 52 ${center} 100 ${center}`} />
      </svg>
      <i class="graph-glyph" aria-hidden="true" />
      <span class="graph-record">
        <span class="graph-meta">
          <strong>{titleKind(kind())}</strong>
          <span>{sourceLabel(item().source)}</span>
          <time>{timeAgo(item().observedAt)}</time>
        </span>
        <span class="graph-label--leaf">{props.record.label}</span>
      </span>
    </a>
  );
}

function clusterTarget(item: RecalledItem): { key: string; label: string; tooltip: string } {
  const repo = humanText(item.repo);

  if (repo) {
    const label = projectLabel(repo);

    return {
      key: `project:${repo}`,
      label,
      tooltip: repo,
    };
  }

  const source = humanText(item.source) || "unknown";
  const label = sourceLabel(source);

  return {
    key: `source:${source.toLowerCase()}`,
    label,
    tooltip: `${label} source`,
  };
}

function labelForItem(item: RecalledItem): string {
  const headline = humanText(item.headline);

  if (headline) {
    return headline;
  }

  return `${titleKind(item.kind)} from ${item.source || "unknown"}`;
}

function tooltipForItem(item: RecalledItem, clusterLabel: string): string {
  const details = [
    titleKind(item.kind),
    sourceLabel(item.source),
    clusterLabel,
    item.confidence != null ? `${Math.round(Number(item.confidence) * 100)}% confidence` : "",
    timeAgo(item.observedAt),
  ].filter(Boolean);
  const body =
    humanText(item.headline) ||
    humanText(item.rationale) ||
    humanText(item.nextAction) ||
    item.clientSessionId ||
    "";

  return `${details.join(" - ")}${body ? `\n${clamp(body, 120)}` : ""}`;
}

function projectLabel(repo: string): string {
  const trimmed = repo.replace(/\/+$/, "");
  const segment = trimmed.split("/").filter(Boolean).at(-1);

  return segment || truncatePath(repo);
}

function summarizeSources(items: RecalledItem[]) {
  const counts = new Map<string, number>();

  for (const item of items) {
    const source = item.source || "unknown";

    counts.set(source, (counts.get(source) || 0) + 1);
  }

  return [...counts.entries()]
    .map(([source, count]) => ({ source, count }))
    .sort((a, b) => b.count - a.count || a.source.localeCompare(b.source));
}

function dominantSource(items: RecalledItem[]): string {
  return summarizeSources(items)[0]?.source || "unknown";
}

function sortItems(a: RecalledItem, b: RecalledItem): number {
  return (
    Date.parse(b.observedAt || "") - Date.parse(a.observedAt || "") ||
    labelForItem(a).localeCompare(labelForItem(b))
  );
}

function normalizeKind(kind: string | null | undefined): string {
  const normalized = String(kind || "intent").toLowerCase();

  if (normalized === "decisions") {
    return "decision";
  }

  if (normalized === "handoffs") {
    return "handoff";
  }

  if (normalized === "observations") {
    return "observation";
  }

  return normalized || "intent";
}

function titleKind(kind: string | null | undefined): string {
  const normalized = normalizeKind(kind);

  if (normalized === "decision") {
    return "Decision";
  }

  if (normalized === "handoff") {
    return "Handoff";
  }

  if (normalized === "observation") {
    return "Observation";
  }

  return normalized.charAt(0).toUpperCase() + normalized.slice(1);
}

function humanText(value: string | null | undefined): string {
  const trimmed = String(value || "")
    .trim()
    .replace(/\s+/g, " ");

  if (!trimmed || looksLikeJson(trimmed)) {
    return "";
  }

  return trimmed;
}

function looksLikeJson(value: string): boolean {
  return (
    (value.startsWith("{") && value.endsWith("}")) || (value.startsWith("[") && value.endsWith("]"))
  );
}

function clamp(value: string, max: number): string {
  return value.length <= max ? value : `${value.slice(0, max - 3)}...`;
}

function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}
