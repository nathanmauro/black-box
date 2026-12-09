import { A, useSearchParams } from "@solidjs/router";
import {
  createEffect,
  createMemo,
  createResource,
  createSignal,
  For,
  onCleanup,
  Show,
  useContext,
  untrack,
} from "solid-js";
import BroadcastList from "../components/BroadcastList";
import { BroadcastReviewActions, createBroadcastReview } from "../components/BroadcastReview";
import CopyCitation from "../components/CopyCitation";
import { headlineOf } from "../lib/companion/model";
import { getBroadcasts, getEventFeed, getProjects, getSessions } from "../lib/api";
import { findProjectByIdentifier } from "../lib/projects";
import { appendProjectGroupScope } from "../lib/query";
import { recalledItemHref } from "../lib/recall";
import { LiveStoreContext } from "../lib/sse";
import { timeAgo } from "../lib/format";

const LIMIT = 6;
const GROUPS = [
  { title: "Active hazards", kind: "hazard", empty: "No active hazards." },
  { title: "Due open loops", kind: "tentacle", empty: "No open loops need review." },
  { title: "Invariants", kind: "invariant", empty: "No active invariants." },
] as const;
const DEMO_COMMAND = "SBA_DEMO_PORT=8877 ./scripts/quickstart.sh";

async function loadBoard(scope: string) {
  const query = scope ? appendProjectGroupScope("kind:Decision", scope) : "kind:Decision";
  const [groups, decisions] = await Promise.all([
    Promise.all(
      GROUPS.map(({ kind }) =>
        getBroadcasts({
          project: scope,
          kind,
          staleOnly: kind === "tentacle",
          limit: LIMIT + 1,
        }),
      ),
    ),
    getEventFeed({ q: query, limit: LIMIT + 1 }),
  ]);
  const empty = !groups.some((group) => group.count) && !decisions.count;
  const firstRun = empty && !scope && (await getSessions(1, true)).length === 0;
  return { scope, groups, decisions: decisions.items, empty, firstRun };
}

export default function BoardPage() {
  const [params, setParams] = useSearchParams<{ project?: string; projectKey?: string }>();
  const [draft, setDraft] = createSignal("");
  const [lookup, { refetch: retryLookup }] = createResource(
    () => params.projectKey || false,
    async (key) => {
      const project = findProjectByIdentifier(await getProjects(), key);
      if (!project) throw new Error("This project is outside the current catalog.");
      return { key, scope: project.canonicalKey };
    },
  );
  const scope = createMemo(() => {
    if (!params.projectKey) return params.project?.trim() || "";
    if (lookup.error) return undefined;
    const result = lookup();
    return result?.key === params.projectKey ? result.scope : undefined;
  });
  createEffect(() => {
    const key = params.projectKey;
    const resolved = scope();
    if (key && resolved) setParams({ projectKey: undefined, project: resolved }, { replace: true });
  });
  const [data, { refetch }] = createResource(scope, loadBoard);
  const failedLookup = () => params.projectKey && lookup.error;
  const failure = () => failedLookup() || (scope() !== undefined && data.error);
  const current = createMemo(() =>
    data.error ? undefined : data()?.scope === scope() ? data() : undefined,
  );
  const { pending, feedback, setFeedback, review } = createBroadcastReview(
    refetch,
    () => scope() ?? "",
  );
  createEffect(() => {
    setDraft(scope() ?? params.projectKey ?? "");
    setFeedback("");
  });
  const live = useContext(LiveStoreContext);
  let timer: ReturnType<typeof setTimeout> | undefined;
  function refreshSoon() {
    if (document.hidden || timer !== undefined) return;
    timer = setTimeout(() => {
      timer = undefined;
      if (!document.hidden) void refetch();
    }, 180);
  }
  // A lease can expire while the tab is in the background without an SSE message.
  document.addEventListener("visibilitychange", refreshSoon);
  const unsubscribe = live?.onBroadcastChanged?.(refreshSoon);
  const stopEvents = live?.onEventAppended((event) => {
    if (event.eventType === "Decision" || untrack(current)?.firstRun) refreshSoon();
  });
  const stopReset = live?.onReset?.(refreshSoon);
  onCleanup(() => {
    document.removeEventListener("visibilitychange", refreshSoon);
    clearTimeout(timer);
    unsubscribe?.();
    stopEvents?.();
    stopReset?.();
  });

  function applyProject(project: string) {
    setParams({ project: project.trim() || undefined, projectKey: undefined });
  }
  function reviewHref(kind: string) {
    const query = new URLSearchParams({ kind });
    const project = scope();
    if (project) query.set("project", project);
    if (kind === "tentacle") query.set("stale", "1");
    return "/broadcasts?" + query;
  }

  return (
    <section class="page board-page">
      <header class="board-header">
        <h1>Board</h1>
        <form
          class="board-scope"
          onSubmit={(event) => {
            event.preventDefault();
            applyProject(draft());
          }}
        >
          <label for="board-scope">Project path or alias</label>
          <div>
            <input
              id="board-scope"
              value={draft()}
              placeholder="All projects"
              onInput={(event) => setDraft(event.currentTarget.value)}
            />
            <button type="submit" class="secondary-action">
              Apply
            </button>
            <Show when={params.project || params.projectKey}>
              <button type="button" class="secondary-action" onClick={() => applyProject("")}>
                All projects
              </button>
            </Show>
          </div>
        </form>
        <button
          type="button"
          class="secondary-action"
          disabled={scope() === undefined || data.loading}
          onClick={() => void refetch()}
        >
          Refresh board
        </button>
      </header>
      <Show when={failure()}>
        <p role="alert">
          Board unavailable. {String(failure()?.message || "")}{" "}
          <button
            type="button"
            class="secondary-action"
            onClick={() => void (failedLookup() ? retryLookup() : refetch())}
          >
            Retry
          </button>
        </p>
      </Show>
      <Show when={!current() && !failure()}>
        <p role="status">Loading board…</p>
      </Show>
      <Show when={feedback()}>{(message) => <p role="status">{message()}</p>}</Show>
      <Show when={current()}>
        {(board) => (
          <Show when={!board().firstRun} fallback={<FirstRun />}>
            <Show when={board().empty}>
              <p>
                {board().scope
                  ? "No board items for this project."
                  : "No active broadcasts or recorded decisions yet."}
              </p>
            </Show>
            <div class="board-grid">
              <For each={GROUPS}>
                {(group, index) => (
                  <section class="board-section" aria-label={group.title}>
                    <h2>{group.title}</h2>
                    <Show when={board().groups[index()].count} fallback={<p>{group.empty}</p>}>
                      <BroadcastList
                        broadcasts={board().groups[index()].broadcasts.slice(0, LIMIT)}
                        showProject={!board().scope}
                        actions={(row) => (
                          <BroadcastReviewActions row={row} disabled={pending()} review={review} />
                        )}
                      />
                      <Show when={board().groups[index()].count > LIMIT}>
                        <A href={reviewHref(group.kind)}>Review more {group.title.toLowerCase()}</A>
                      </Show>
                    </Show>
                  </section>
                )}
              </For>
              <section class="board-section" aria-label="Recent decisions">
                <h2>Recent decisions</h2>
                <Show when={board().decisions.length} fallback={<p>No recorded decisions.</p>}>
                  <ol class="board-decisions">
                    <For each={board().decisions.slice(0, LIMIT)}>
                      {(decision) => (
                        <li>
                          <A
                            href={recalledItemHref({
                              sessionId: decision.sessionId,
                              eventId: decision.id,
                            })}
                          >
                            {headlineOf(decision)}
                          </A>
                          <small>
                            <time datetime={decision.observedAt}>
                              {timeAgo(decision.observedAt)} ago
                            </time>
                            {" · "}
                            <code>{decision.id}</code>
                          </small>
                          <CopyCitation source={decision} headline={headlineOf(decision)} />
                        </li>
                      )}
                    </For>
                  </ol>
                  <Show when={board().decisions.length > LIMIT}>
                    <A
                      href={
                        "/recall?" +
                        new URLSearchParams({ project: board().scope, kinds: "decision", run: "1" })
                      }
                    >
                      Find more decisions
                    </A>
                  </Show>
                </Show>
              </section>
            </div>
          </Show>
        )}
      </Show>
    </section>
  );
}

function FirstRun() {
  const [copied, setCopied] = createSignal("");
  async function copyDemo() {
    try {
      await navigator.clipboard.writeText(DEMO_COMMAND);
      setCopied("Demo command copied.");
    } catch {
      setCopied("Select the command to copy it.");
    }
  }
  return (
    <section class="board-first-run" aria-labelledby="board-setup-title">
      <h2 id="board-setup-title">Start recording</h2>
      <ol>
        <li>
          <strong>Recorder connected</strong>
          <p>No sessions have been recorded yet.</p>
        </li>
        <li>
          <strong>Preview your client setup</strong>
          <p>From a source checkout, print the hook and MCP configuration plan.</p>
          <code>./scripts/blackbox init --dry-run</code>
        </li>
        <li>
          <strong>Try the isolated demo</strong>
          <p>
            Run the command from a source checkout to capture and recall a sample decision in a
            separate database on port 8877.
          </p>
          <code>{DEMO_COMMAND}</code>
          <button type="button" class="secondary-action" onClick={() => void copyDemo()}>
            Copy demo command
          </button>
        </li>
      </ol>
      <Show when={copied()}>
        <span role="status">{copied()}</span>
      </Show>
    </section>
  );
}
