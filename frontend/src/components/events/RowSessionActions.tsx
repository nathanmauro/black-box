import { createSignal, onCleanup } from "solid-js";

type RowSessionActionsProps = {
  sessionId: string;
  streamLink: string;
  onFilterToSession: (sessionId: string) => void;
};

// Per-run affordances (spec §7): "Filter to this session" patches the visible q with a session:
// token; "Copy link" copies an absolute /stream deep link built from the visible q (never the
// hidden project_group injection). Mounted on both RunHeader variants (spec §4.1).
export default function RowSessionActions(props: RowSessionActionsProps) {
  const [message, setMessage] = createSignal("");

  let dismiss: ReturnType<typeof setTimeout> | undefined;

  onCleanup(() => clearTimeout(dismiss));

  function report(text: string) {
    setMessage(text);
    clearTimeout(dismiss);
    dismiss = setTimeout(() => setMessage(""), 3000);
  }

  function filter(event: MouseEvent) {
    event.stopPropagation();
    props.onFilterToSession(props.sessionId);
  }

  async function copyLink(event: MouseEvent) {
    event.stopPropagation();

    try {
      if (!navigator.clipboard?.writeText) {
        throw new Error("Clipboard unavailable");
      }

      await navigator.clipboard.writeText(props.streamLink);
      report("Link copied.");
    } catch {
      report("Could not copy link.");
    }
  }

  return (
    <span class="row-session-actions">
      <button
        type="button"
        class="row-session-action"
        title="Filter to this session"
        onClick={filter}
      >
        <svg
          width="18"
          height="18"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="1.8"
          stroke-linejoin="round"
          aria-hidden="true"
        >
          <path d="M3 5h18l-7 8v6l-4 2v-8Z" />
        </svg>
        <span>Filter to this session</span>
      </button>
      <button type="button" class="row-session-action" title={props.streamLink} onClick={copyLink}>
        <svg
          width="18"
          height="18"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="1.8"
          stroke-linecap="round"
          aria-hidden="true"
        >
          <path d="m10 7 3-3a5 5 0 0 1 7 7l-3 3M7 10l-3 3a5 5 0 0 0 7 7l3-3M8 16l8-8" />
        </svg>
        <span>Copy link</span>
      </button>
      <span class="row-session-actions-status" aria-live="polite">
        {message()}
      </span>
    </span>
  );
}
