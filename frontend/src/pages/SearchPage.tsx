import EmptyState from "../components/EmptyState";
import { displayEventType } from "../lib/eventType";
import { A, useSearchParams } from "@solidjs/router";
import { humanOnly } from "../lib/humanOnly";
import {
  createEffect,
  createMemo,
  createResource,
  createSignal,
  For,
  onCleanup,
  Show,
} from "solid-js";
import SourceDot from "../components/SourceDot";
import { EventRenderer } from "../components/events/EventRow";
import {
  ask,
  askStatus,
  search,
  searchValues,
  type AgentEvent,
  type ProjectSummary,
  type SearchResponse,
} from "../lib/api";
import {
  FACET_FIELDS,
  parseQuery,
  removeFacetValue,
  setFacet,
  stripProjectIncludes,
  type FacetField,
  type FacetKey,
  type FacetMode,
} from "../lib/query";
import { primaryProjectScope } from "../lib/projects";
import { SOURCES, timeAgo, truncatePath } from "../lib/format";

const STRUCTURED = new Set(["Decision", "Handoff", "Observation", "Idea"]);

// UI facet key -> the physical field name the /search/values endpoint understands.
const VALUE_FIELD: Record<FacetField["key"], string> = {
  source: "source",
  kind: "event_type",
  tool: "tool_name",
  project: "cwd",
};

const QUICK_VALUES: Record<FacetField["key"], string[]> = {
  source: [...SOURCES],
  kind: ["Decision", "Handoff", "Observation", "Idea", "UserPromptSubmit", "PostToolUse"],
  tool: [],
  project: [],
};

export type SearchMode = "find" | "ask";

type SearchPageProps = {
  mode?: SearchMode;
  showModeTabs?: boolean;
  project?: ProjectSummary | null;
  projectScopePending?: boolean;
  onSelectSession?: (id: string, eventId?: string) => void;
  params?: unknown;
  location?: unknown;
  data?: unknown;
  children?: unknown;
};

export default function SearchPage(props: SearchPageProps = {}) {
  let inputRef: HTMLInputElement | undefined;
  let inputWrapRef: HTMLDivElement | undefined;
  const [params, setParams] = useSearchParams<{ q?: string }>();
  const [draft, setDraft] = createSignal(params.q ?? "");
  const [internalMode, setInternalMode] = createSignal<SearchMode>(props.mode ?? "find");
  const [meaningfulOnly, setMeaningfulOnly] = createSignal(true);
  const [suggestionsOpen, setSuggestionsOpen] = createSignal(false);

  // The URL's q is the source of truth for what was actually searched.
  const submitted = () => params.q ?? "";
  // Same span-based strip as the Stream: idempotent, so the URL normalization below settles.
  const visibleSubmitted = createMemo(() =>
    props.project ? stripProjectIncludes(submitted()) : submitted(),
  );
  const apiQuery = createMemo(() =>
    props.project
      ? appendProjectGroupScope(visibleSubmitted(), primaryProjectScope(props.project).canonicalKey)
      : submitted(),
  );

  createEffect(() => setDraft(visibleSubmitted()));
  createEffect(() => {
    const visible = visibleSubmitted();

    if (props.project && visible !== submitted()) {
      // Replace, never push: Back would land on the unnormalized URL and come straight forward.
      setParams({ q: visible || undefined }, { replace: true });
    }
  });
  createEffect(() => {
    if (props.mode) {
      setInternalMode(props.mode);
    }
  });
  const mode = () => props.mode ?? internalMode();
  const setMode = (next: SearchMode) => setInternalMode(next);
  const showModeTabs = () => props.showModeTabs !== false;

  function recallHref() {
    const query = new URLSearchParams();

    if (props.project) {
      query.set("project", props.project.projectKey);
    }

    if (draft().trim()) {
      query.set("query", draft().trim());
    }

    return query.size ? "/recall?" + query : "/recall";
  }

  const searchRequest = createMemo(() => ({
    submitted: visibleSubmitted(),
    api: apiQuery(),
    projectScopePending: props.projectScopePending === true,
    humanOnly: humanOnly(),
  }));
  const [response, { refetch: refetchSearch }] = createResource<
    SearchResponse,
    { submitted: string; api: string; projectScopePending: boolean; humanOnly: boolean }
  >(searchRequest, async (request) =>
    !request.projectScopePending && request.submitted.trim()
      ? request.humanOnly
        ? search(request.api, 120, true)
        : search(request.api, 120)
      : emptySearchResponse(),
  );

  // Ask mode is offered only when the backend reports a way to retrieve or answer.
  const [askReady] = createResource(async () => {
    try {
      const status = await askStatus();

      return Boolean(status.chat?.available || status.lexical?.available);
    } catch {
      return false;
    }
  });

  const parsed = createMemo(() => parseQuery(visibleSubmitted()));

  function run(next: string) {
    setParams({ q: next.trim() || undefined });
  }

  function submit(event: SubmitEvent) {
    event.preventDefault();
    run(draft().trim());
  }

  function applyFacet(
    key: FacetField["key"],
    value: string | null,
    mode: "include" | "exclude" = "include",
  ) {
    run(setFacet(visibleSubmitted(), key, value, mode));
  }

  function removeFacetChip(key: FacetKey, value: string, mode: FacetMode = "include") {
    run(removeFacetValue(visibleSubmitted(), key, value, mode));
  }

  // Solid resource accessors throw after a rejected request. Guard the accessor so Find can
  // render a retryable failure without escaping through the route's render tree.
  const local = () => (response.error ? [] : (response()?.local ?? []));
  const filtered = createMemo(() => {
    const hasKindFacet = Boolean(parsed().facets.kind?.length);

    return local().filter(
      (event) =>
        !(meaningfulOnly() && !hasKindFacet && displayEventType(event.eventType) === "PostToolUse"),
    );
  });
  const structured = () =>
    filtered().filter((event) => STRUCTURED.has(displayEventType(event.eventType)));
  const others = () =>
    filtered().filter((event) => !STRUCTURED.has(displayEventType(event.eventType)));
  const sessionCount = () => new Set(filtered().map((event) => event.sessionId)).size;

  // --- value autocomplete for the token currently being typed -------------------
  const editing = createMemo(() => {
    const tokens = draft().split(/\s+/);
    const last = tokens[tokens.length - 1] ?? "";
    const sep = last.indexOf(":");

    if (sep <= 0) {
      return null;
    }

    const raw = last.slice(0, sep).toLowerCase();
    const field = FACET_FIELDS.find(
      (f) => f.key === raw || (raw === "agent" && f.key === "source"),
    );

    if (!field) {
      return null;
    }

    return { key: field.key, prefix: last.slice(sep + 1) };
  });
  const [suggestions] = createResource(editing, async (edit) =>
    edit ? searchValues(VALUE_FIELD[edit.key], edit.prefix, 8).catch(() => []) : [],
  );
  const showSuggestions = () =>
    suggestionsOpen() && editing() !== null && (suggestions()?.length ?? 0) > 0;

  createEffect(() => {
    if (editing() === null) {
      setSuggestionsOpen(false);
    }
  });

  function dismissSuggestions() {
    setSuggestionsOpen(false);
  }

  function pickSuggestion(value: string) {
    const edit = editing();

    if (!edit) {
      return;
    }

    const tokens = draft().split(/\s+/);

    tokens[tokens.length - 1] = `${edit.key}:${/\s/.test(value) ? `"${value}"` : value}`;
    setDraft(tokens.join(" ") + " ");
    dismissSuggestions();
    inputRef?.focus();
  }

  function handleDocumentPointerDown(event: PointerEvent) {
    if (!inputWrapRef?.contains(event.target as Node)) {
      dismissSuggestions();
    }
  }

  document.addEventListener("pointerdown", handleDocumentPointerDown);
  onCleanup(() => document.removeEventListener("pointerdown", handleDocumentPointerDown));

  return (
    <section class="page page--search">
      <div class="search-head">
        <Show when={showModeTabs()}>
          <div class="mode-tabs">
            <button
              type="button"
              classList={{ "mode-tab": true, "mode-tab--active": mode() === "find" }}
              onClick={() => setMode("find")}
            >
              Find
            </button>
            <Show when={askReady()}>
              <button
                type="button"
                classList={{ "mode-tab": true, "mode-tab--active": mode() === "ask" }}
                onClick={() => setMode("ask")}
              >
                Ask
              </button>
            </Show>
          </div>
        </Show>

        <Show
          when={mode() === "find"}
          fallback={
            <Show
              when={askReady()}
              fallback={
                <Show
                  when={!askReady.loading}
                  fallback={<p class="empty-state">Checking Ask dependencies...</p>}
                >
                  <EmptyState art="lens" title="Ask is unavailable on this server.">
                    <p>
                      You can still search decisions, handoffs and observations directly in Recall.
                    </p>
                    <Show when={!props.projectScopePending}>
                      <a class="secondary-action" href={recallHref()}>
                        Open Recall <span aria-hidden="true">↗</span>
                      </a>
                    </Show>
                  </EmptyState>
                </Show>
              }
            >
              <AskPanel project={props.project} />
            </Show>
          }
        >
          <form class="search-form" onSubmit={submit} autocomplete="off">
            <div ref={inputWrapRef} class="search-input-wrap">
              <input
                ref={inputRef}
                class="search-input"
                value={draft()}
                onInput={(event) => {
                  setDraft(event.currentTarget.value);
                  setSuggestionsOpen(true);
                }}
                onKeyDown={(event) => {
                  if (event.key === "Escape") {
                    dismissSuggestions();
                  }
                }}
                placeholder="source:codex kind:Decision recall bug"
                aria-label="Search query"
              />
              <button type="submit">Search</button>
              <Show when={showSuggestions()}>
                <ul class="suggest-popover" role="listbox">
                  <For each={suggestions()}>
                    {(value) => (
                      <li>
                        <button type="button" onClick={() => pickSuggestion(value)}>
                          {value}
                        </button>
                      </li>
                    )}
                  </For>
                </ul>
              </Show>
            </div>
          </form>

          <div class="facet-rail">
            <For each={FACET_FIELDS}>
              {(field) => (
                <div class="facet-group">
                  <span class="facet-label">{field.label}</span>
                  <For each={parsed().facets[field.key] ?? []}>
                    {(value) => (
                      <button
                        type="button"
                        class="facet-chip facet-chip--active"
                        onClick={() => removeFacetChip(field.key, value)}
                      >
                        {value} ✕
                      </button>
                    )}
                  </For>
                  <For each={parsed().excludeFacets[field.key] ?? []}>
                    {(value) => (
                      <button
                        type="button"
                        class="facet-chip facet-chip--active facet-chip--exclude"
                        aria-label={`${field.key} != ${value}`}
                        onClick={() => removeFacetChip(field.key, value, "exclude")}
                      >
                        {field.key} != {value} x
                      </button>
                    )}
                  </For>
                  <Show
                    when={
                      !parsed().facets[field.key]?.length &&
                      !parsed().excludeFacets[field.key]?.length
                    }
                  >
                    <div class="facet-quick">
                      <For each={QUICK_VALUES[field.key]}>
                        {(value) => (
                          <button
                            type="button"
                            class="facet-chip"
                            onClick={() => applyFacet(field.key, value)}
                          >
                            {value}
                          </button>
                        )}
                      </For>
                      <Show when={QUICK_VALUES[field.key].length === 0}>
                        <span class="facet-hint">type {field.key}:…</span>
                      </Show>
                    </div>
                  </Show>
                </div>
              )}
            </For>
            <label class="meaningful-toggle">
              <input
                type="checkbox"
                checked={meaningfulOnly()}
                onChange={(e) => setMeaningfulOnly(e.currentTarget.checked)}
              />
              meaningful events only
            </label>
          </div>
        </Show>
      </div>

      <Show when={mode() === "find"}>
        <Show
          when={!props.projectScopePending}
          fallback={<p class="empty-state">Resolving project scope…</p>}
        >
          <Show
            when={visibleSubmitted().trim()}
            fallback={
              <EmptyState art="lens" title="Search the recorded memory">
                <p>Enter a phrase or narrow your search by source and kind.</p>
                <button
                  class="secondary-action"
                  type="button"
                  onClick={() => {
                    setDraft("source:codex kind:Decision");
                    inputRef?.focus();
                  }}
                >
                  Try a sample query
                </button>
              </EmptyState>
            }
          >
            <Show when={!response.loading} fallback={<p class="empty-state">Searching…</p>}>
              <Show
                when={!response.error}
                fallback={
                  <div class="inline-error" role="alert">
                    <strong>
                      {props.project ? "Scoped project search unavailable." : "Search unavailable."}
                    </strong>{" "}
                    {searchErrorMessage(response.error)}
                    <Show when={props.project}>
                      <span>
                        {" "}
                        The selected project scope was preserved; Black Box did not load global
                        results.
                      </span>
                    </Show>{" "}
                    <button
                      type="button"
                      class="secondary-action"
                      onClick={() => void refetchSearch()}
                    >
                      Retry search
                    </button>
                  </div>
                }
              >
                <p class="result-summary">
                  {filtered().length.toLocaleString()} events · {sessionCount().toLocaleString()}{" "}
                  sessions
                </p>

                <Show when={structured().length}>
                  <div class="result-group">
                    <h2 class="result-group-title">Decisions &amp; handoffs</h2>
                    <For each={structured()}>
                      {(event) => (
                        <ResultRow event={event} onSelectSession={props.onSelectSession} />
                      )}
                    </For>
                  </div>
                </Show>

                <Show when={others().length}>
                  <div class="result-group">
                    <h2 class="result-group-title">Events</h2>
                    <For each={others()}>
                      {(event) => (
                        <ResultRow event={event} onSelectSession={props.onSelectSession} />
                      )}
                    </For>
                  </div>
                </Show>

                <Show when={!filtered().length}>
                  <EmptyState art="lens" title="No results">
                    <p>Remove a facet or try a broader phrase.</p>
                    <button
                      class="secondary-action"
                      type="button"
                      onClick={() => inputRef?.select()}
                    >
                      Edit search
                    </button>
                  </EmptyState>
                </Show>
              </Show>
            </Show>
          </Show>
        </Show>
      </Show>
    </section>
  );
}

function emptySearchResponse(): SearchResponse {
  return { query: "", local: [] };
}

function searchErrorMessage(error: unknown): string {
  return error instanceof Error && error.message
    ? error.message
    : "Black Box could not complete this search.";
}

function appendProjectGroupScope(query: string, canonicalKey: string): string {
  return [query.trim(), `project_group:${quoteHiddenFacet(canonicalKey)}`]
    .filter(Boolean)
    .join(" ");
}

// Commas trigger quoting too: an unquoted comma in a facet value now splits into an IN-list, so a
// canonicalKey containing one would fan out into bogus project groups.
function quoteHiddenFacet(value: string): string {
  return /[\s",]/u.test(value) ? `"${value.replace(/"/g, '\\"')}"` : value;
}

function ResultRow(props: {
  event: AgentEvent;
  onSelectSession?: (id: string, eventId?: string) => void;
}) {
  function select(event: MouseEvent) {
    if (!props.onSelectSession) {
      return;
    }

    event.preventDefault();
    props.onSelectSession(props.event.sessionId, props.event.id);
  }

  return (
    <article class="result-row">
      <div class="result-row-meta">
        <SourceDot source={props.event.source} label />
        <span class="result-row-time">{timeAgo(props.event.observedAt)}</span>
        <A
          href={`/sessions/${encodeURIComponent(props.event.sessionId)}`}
          class="result-row-session-link"
          onClick={select}
        >
          View session
        </A>
      </div>
      <div class="result-row-body">
        <EventRenderer event={props.event} />
      </div>
    </article>
  );
}

function AskPanel(props: { project?: ProjectSummary | null } = {}) {
  const [params] = useSearchParams<{ q?: string }>();
  // ?q= prefills the question (the Stream's "Ask memory about «text» →" affordance, spec §6.3);
  // asking still requires an explicit submit.
  const [question, setQuestion] = createSignal(params.q ?? "");
  const [asked, setAsked] = createSignal("");
  const [answer, { refetch }] = createResource(asked, async (q) => (q.trim() ? ask(q) : null));

  return (
    <form
      class="ask-form"
      onSubmit={(event) => {
        event.preventDefault();
        const next = question().trim();
        if (answer.error && asked() === next) {
          void refetch();
        } else {
          setAsked(next);
        }
      }}
    >
      <Show when={props.project}>
        <p class="ask-scope-note">
          Project context is not applied to Ask yet. Ask will search across all recorded memory.
        </p>
      </Show>
      <textarea
        class="ask-input"
        rows="3"
        value={question()}
        onInput={(event) => setQuestion(event.currentTarget.value)}
        placeholder="Ask across the recorded memory…"
      />
      <button type="submit">Ask</button>
      <Show when={answer.loading}>
        <p class="empty-state">Thinking…</p>
      </Show>
      <Show when={answer.error}>
        <p class="empty-state" role="alert">
          Ask unavailable. Retry or reload to sign in.
        </p>
      </Show>
      <Show when={answer.error ? null : answer()}>
        {(result) => (
          <div class="ask-answer">
            <p>{result().answer}</p>
            <Show when={result().citations?.length}>
              <ol class="ask-citations">
                <For each={result().citations}>
                  {(cite) => (
                    <li>
                      <Show
                        when={cite.sessionId}
                        fallback={<span>{cite.title || cite.snippet}</span>}
                      >
                        <A href={`/sessions/${encodeURIComponent(cite.sessionId!)}`}>
                          {cite.title || truncatePath(cite.sourcePath || "")}
                        </A>
                      </Show>
                    </li>
                  )}
                </For>
              </ol>
            </Show>
          </div>
        )}
      </Show>
    </form>
  );
}
