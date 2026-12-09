import { useSearchParams } from "@solidjs/router";
import { createMemo, createSignal, For, Show } from "solid-js";
import BroadcastList from "../components/BroadcastList";
import {
  reviewBroadcast,
  type BroadcastAction,
  type BroadcastKind,
  type ProjectBroadcast,
} from "../lib/api";
import { createLiveBroadcasts } from "../lib/broadcasts";
import { truncatePath } from "../lib/format";

const KINDS: BroadcastKind[] = ["hazard", "invariant", "tentacle"];
const LIST_LIMIT = 200;
const ACTIONS = [
  { action: "resolve", label: "Resolve", key: "d" },
  { action: "renew", label: "Renew", key: "r" },
  { action: "abandon", label: "Abandon", key: "a" },
] as const;

type BroadcastParams = {
  kind?: string;
  stale?: string;
  cleared?: string;
};

export default function BroadcastsPage() {
  const [params, setParams] = useSearchParams<BroadcastParams>();
  const kind = createMemo(() => KINDS.find((value) => value === params.kind));
  const staleOnly = () => params.stale === "1";
  const includeCleared = () => params.cleared === "1";
  const displayedKind = () => (staleOnly() ? "tentacle" : kind());

  const [pending, setPending] = createSignal(false);
  const [feedback, setFeedback] = createSignal("");
  const { list, refetch } = createLiveBroadcasts(() => ({
    kind: displayedKind(),
    staleOnly: staleOnly(),
    includeCleared: includeCleared(),
    limit: LIST_LIMIT,
  }));

  const broadcasts = createMemo(() => (list.error ? [] : list().broadcasts));
  const groups = createMemo(() => groupByProject(broadcasts()));

  async function review(row: ProjectBroadcast, action: BroadcastAction) {
    if (pending()) return;
    setPending(true);
    setFeedback("");
    try {
      await reviewBroadcast(row, action);
      const label = { resolve: "Resolved", renew: "Renewed", abandon: "Abandoned" }[action];
      setFeedback(`${label} ${row.key}.`);
    } catch (error) {
      setFeedback(
        `Could not ${action} ${row.key}. ${error instanceof Error ? error.message : String(error)}`,
      );
    } finally {
      try {
        await refetch();
      } catch {
        // The resource exposes its own reload error below.
      } finally {
        setPending(false);
      }
    }
  }

  return (
    <section class="page ideas-page broadcasts-page">
      <header class="ideas-hero">
        <div>
          <p class="eyebrow">live project state</p>
          <h1>Broadcasts</h1>
          <p>With a row action focused, press D to resolve, R to renew, or A to abandon.</p>
        </div>
      </header>

      <div class="ideas-filters" role="group" aria-label="Filter broadcasts">
        <div class="ideas-chip-row" role="group" aria-label="Kind">
          <span class="ideas-chip-label">kind</span>
          <For each={KINDS}>
            {(value) => (
              <button
                type="button"
                class="ideas-chip"
                aria-pressed={displayedKind() === value}
                onClick={() =>
                  setParams({
                    kind: displayedKind() === value ? undefined : value,
                    stale: undefined,
                  })
                }
              >
                {value}
              </button>
            )}
          </For>
          <span class="ideas-chip-label">show</span>
          <button
            type="button"
            class="ideas-chip"
            aria-pressed={staleOnly()}
            onClick={() =>
              setParams({
                stale: staleOnly() ? undefined : "1",
                kind: !staleOnly() && kind() !== "tentacle" ? undefined : kind(),
              })
            }
          >
            stale tentacles only
          </button>
          <button
            type="button"
            class="ideas-chip"
            aria-pressed={includeCleared()}
            onClick={() => setParams({ cleared: includeCleared() ? undefined : "1" })}
          >
            include cleared
          </button>
        </div>
      </div>

      <p class="broadcast-feedback" role="status">
        {feedback()}
      </p>
      <Show when={list.error}>
        <p class="ideas-error" role="alert">
          Broadcasts unavailable: {String((list.error as Error)?.message ?? list.error)}
        </p>
      </Show>

      <Show
        when={groups().length}
        fallback={
          <Show when={!list.loading && !list.error}>
            <div class="ideas-empty">
              <h2>No broadcasts match</h2>
              <p>
                Nothing is live for these filters. Agents publish with setBroadcast; new ones appear
                here as they are set.
              </p>
            </div>
          </Show>
        }
      >
        <For each={groups()}>
          {(group) => (
            <section class="ideas-section broadcast-group" aria-label={group.scope}>
              <header class="ideas-section-head">
                <h2 title={group.scope}>{truncatePath(group.scope)}</h2>
                <span class="ideas-section-count">{group.items.length}</span>
              </header>
              <BroadcastList
                broadcasts={group.items}
                actions={(row) => (
                  <Show
                    when={row.status !== "cleared"}
                    fallback={
                      <small class="broadcast-meta">
                        Cleared{row.clearReason ? ` · ${row.clearReason}` : ""}
                      </small>
                    }
                  >
                    <div
                      class="broadcast-actions"
                      role="group"
                      aria-label={`Review ${row.key}`}
                      onKeyDown={(event) => {
                        if (
                          event.repeat ||
                          event.ctrlKey ||
                          event.metaKey ||
                          event.altKey ||
                          event.shiftKey
                        )
                          return;
                        const selected = ACTIONS.find((item) => item.key === event.key);
                        if (selected) {
                          event.preventDefault();
                          void review(row, selected.action);
                        }
                      }}
                    >
                      <For each={ACTIONS}>
                        {(item) => (
                          <button
                            type="button"
                            class="ideas-chip"
                            disabled={pending()}
                            aria-keyshortcuts={item.key.toUpperCase()}
                            onClick={() => void review(row, item.action)}
                          >
                            {item.label}
                          </button>
                        )}
                      </For>
                    </div>
                  </Show>
                )}
              />
            </section>
          )}
        </For>
      </Show>
    </section>
  );
}

/** Groups keep the server's priority order; a group sorts by its first (most urgent) row. */
function groupByProject(broadcasts: ProjectBroadcast[]) {
  const groups = new Map<string, ProjectBroadcast[]>();

  for (const broadcast of broadcasts) {
    const items = groups.get(broadcast.projectScope) ?? [];

    items.push(broadcast);
    groups.set(broadcast.projectScope, items);
  }

  return [...groups.entries()].map(([scope, items]) => ({ scope, items }));
}
