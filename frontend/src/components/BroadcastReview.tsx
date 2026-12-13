import { createSignal, For } from "solid-js";
import { reviewBroadcast, type BroadcastAction, type ProjectBroadcast } from "../lib/api";

const ACTIONS = [
  { action: "resolve", label: "Resolve", key: "d" },
  { action: "renew", label: "Renew", key: "r" },
  { action: "abandon", label: "Abandon", key: "a" },
] as const;

export function createBroadcastReview(
  refetch: () => unknown,
  currentScope: () => string = () => "",
) {
  const [pending, setPending] = createSignal(false);
  const [feedback, setFeedback] = createSignal("");
  async function review(row: ProjectBroadcast, action: BroadcastAction) {
    if (pending()) return;
    setPending(true);
    setFeedback("");
    const scope = currentScope();
    try {
      await reviewBroadcast(row, action);
      const label = { resolve: "Resolved", renew: "Renewed", abandon: "Abandoned" }[action];
      if (currentScope() === scope) setFeedback(`${label} ${row.key}.`);
    } catch (error) {
      if (currentScope() === scope)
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

  return { pending, feedback, setFeedback, review };
}

export function BroadcastReviewActions(props: {
  row: ProjectBroadcast;
  disabled: boolean;
  review: (row: ProjectBroadcast, action: BroadcastAction) => Promise<void>;
}) {
  return (
    <div
      class="broadcast-actions"
      role="group"
      aria-label={`Review ${props.row.key}`}
      onKeyDown={(event) => {
        if (event.repeat || event.ctrlKey || event.metaKey || event.altKey || event.shiftKey)
          return;
        const selected = ACTIONS.find((item) => item.key === event.key);
        if (selected) {
          event.preventDefault();
          void props.review(props.row, selected.action);
        }
      }}
    >
      <For each={ACTIONS}>
        {(item) => (
          <button
            type="button"
            class="ideas-chip"
            disabled={props.disabled}
            aria-keyshortcuts={item.key.toUpperCase()}
            onClick={() => void props.review(props.row, item.action)}
          >
            {item.label}
          </button>
        )}
      </For>
    </div>
  );
}
