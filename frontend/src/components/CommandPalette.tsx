import { readerTextPreview } from "../lib/payloadPreview";
import { useNavigate } from "@solidjs/router";
import {
  createEffect,
  createMemo,
  createResource,
  createSignal,
  For,
  onCleanup,
  Show,
} from "solid-js";
import { getSessions, search, type AgentSession } from "../lib/api";
import { humanOnly, leadLine, toggleHumanOnly } from "../lib/humanOnly";
import { sourceLabel, timeAgo, truncatePath } from "../lib/format";
import KindBadge from "./KindBadge";
import SourceDot from "./SourceDot";

type CommandPaletteProps = {
  open: boolean;
  onClose: () => void;
};

type CommandItem = {
  id: string;
  label: string;
  meta: string;
  kind: "nav" | "session" | "search" | "event";
  eventKind?: string;
  run: () => void;
};

type RemoteQuery = { q: string; human: boolean };

const NAV_ITEMS = [
  {
    id: "nav-activity",
    label: "Activity",
    path: "/",
    meta: "filter the recorded event stream",
  },
  {
    id: "nav-board",
    label: "Board",
    path: "/board",
    meta: "review hazards, open loops and decisions",
  },
  {
    id: "nav-projects",
    label: "Projects",
    path: "/projects",
    meta: "inspect grouped project history and storylines",
  },
  {
    id: "nav-browse",
    label: "Browse",
    path: "/?view=browse",
    meta: "read session turns and commands",
  },
  { id: "nav-ask", label: "Ask", path: "/?view=ask", meta: "ask a question about recorded memory" },
  {
    id: "nav-broadcasts",
    label: "Broadcasts",
    path: "/broadcasts",
    meta: "review and update project notices",
  },
  { id: "nav-graph", label: "Graph", path: "/graph", meta: "map recalled intent by project" },
  { id: "nav-recall", label: "Recall", path: "/recall", meta: "structured decisions and handoffs" },
  {
    id: "nav-ideas",
    label: "Ideas",
    path: "/ideas",
    meta: "open ideas: agent proposals and human asides nobody acted on",
  },
];

export default function CommandPalette(props: CommandPaletteProps) {
  let inputRef: HTMLInputElement | undefined;
  const navigate = useNavigate();
  const [query, setQuery] = createSignal("");
  const [active, setActive] = createSignal(0);
  const [remoteQuery, setRemoteQuery] = createSignal<RemoteQuery>();
  const [sessions] = createResource(
    () => (props.open ? { human: humanOnly() } : undefined),
    async ({ human }) => getSessions(120, false, human, { includeSummary: false }),
    {
      initialValue: [] as AgentSession[],
    },
  );
  const [fallback] = createResource(remoteQuery, async (request) => ({
    request,
    response: await search(request.q, 8, request.human),
  }));
  const remoteResult = createMemo(() => {
    const result = fallback();

    // A resource retains its last value while refetching; never show it for a changed input.
    return result?.request === remoteQuery() ? result?.response : undefined;
  });

  createEffect(() => {
    const q = query().trim();
    const human = humanOnly();

    setRemoteQuery(undefined);

    if (!props.open || q.length < 2) {
      return;
    }

    const timer = setTimeout(() => setRemoteQuery({ q, human }), 200);

    onCleanup(() => clearTimeout(timer));
  });

  const items = createMemo<CommandItem[]>(() => {
    const q = normalize(query());
    const nav = NAV_ITEMS.filter(
      (item) => !q || normalize(`${item.label} ${item.meta}`).includes(q),
    ).map((item) => ({
      id: item.id,
      label: item.label,
      meta: item.meta,
      kind: "nav" as const,
      run: () => {
        navigate(item.path);
        close();
      },
    }));
    const humanCommand = {
      id: "cmd-human-only",
      label: humanOnly() ? "Show all events" : "Show only human turns",
      meta: "toggle the human-turns filter (H)",
      kind: "nav" as const,
      run: () => {
        toggleHumanOnly();
        close();
      },
    };
    const commands = [humanCommand].filter(
      (item) => !q || normalize(`${item.label} ${item.meta} human turns my turns`).includes(q),
    );
    const matchedSessions = sessions()
      .filter(
        (session) =>
          (!humanOnly() || Boolean(session.firstHumanTurn?.trim())) && (!q || fuzzy(session, q)),
      )
      .slice(0, 7)
      .map((session) => sessionItem(session, navigate, close));
    const remoteEvents =
      remoteResult()
        ?.local?.filter((event) => !humanOnly() || Boolean(event.humanText?.trim()))
        .slice(0, 5)
        .map((event) => ({
          id: `event-${event.id}`,
          label: humanOnly()
            ? leadLine(event.humanText) || event.eventType
            : event.text?.trim()
              ? eventLabel(event.text)
              : event.toolName || event.eventType,
          meta: `${sourceLabel(event.source)} · ${timeAgo(event.observedAt)}`,
          kind: "event" as const,
          eventKind: event.eventType,
          run: () => {
            navigate(
              `/?view=browse&session=${encodeURIComponent(event.sessionId)}&event=${encodeURIComponent(event.id)}`,
            );
            close();
          },
        })) || [];
    const searchItem = query().trim()
      ? [
          {
            id: "search-query",
            label: `Filter Stream for "${query().trim()}"`,
            meta: "filter Activity Stream",
            kind: "search" as const,
            run: () => {
              navigate(`/?q=${encodeURIComponent(query().trim())}`);
              close();
            },
          },
        ]
      : [];

    return [...nav, ...commands, ...matchedSessions, ...remoteEvents, ...searchItem];
  });

  createEffect(() => {
    if (!props.open) {
      return;
    }

    setActive(0);
    queueMicrotask(() => inputRef?.focus());
  });

  function close() {
    setQuery("");
    props.onClose();
  }

  function onKeyDown(event: KeyboardEvent) {
    if (event.key === "Escape") {
      event.preventDefault();
      close();

      return;
    }

    if (event.key === "ArrowDown") {
      event.preventDefault();
      setActive((index) => Math.min(index + 1, Math.max(items().length - 1, 0)));

      return;
    }

    if (event.key === "ArrowUp") {
      event.preventDefault();
      setActive((index) => Math.max(index - 1, 0));

      return;
    }

    if (event.key === "Enter") {
      event.preventDefault();
      items()[active()]?.run();

      return;
    }

    if (event.key === "Tab") {
      event.preventDefault();
      inputRef?.focus();
    }
  }

  return (
    <Show when={props.open}>
      <div class="palette-backdrop" onMouseDown={close}>
        <section
          class="command-palette"
          role="dialog"
          aria-modal="true"
          aria-label="Command palette"
          onMouseDown={(event) => event.stopPropagation()}
          onKeyDown={onKeyDown}
        >
          <input
            ref={inputRef}
            class="palette-input"
            value={query()}
            onInput={(event) => {
              setQuery(event.currentTarget.value);
              setActive(0);
            }}
            placeholder="Jump to session or filter Stream..."
            autocomplete="off"
          />
          <div class="palette-results" role="listbox">
            <For each={items()}>
              {(item, index) => (
                <button
                  type="button"
                  role="option"
                  aria-selected={active() === index()}
                  classList={{ "palette-item": true, "palette-item--active": active() === index() }}
                  onMouseEnter={() => setActive(index())}
                  onMouseDown={(event) => event.preventDefault()}
                  onClick={item.run}
                >
                  <PaletteIcon item={item} />
                  <span class="palette-item-text">
                    <strong>{item.label}</strong>
                    <small>{item.meta}</small>
                  </span>
                </button>
              )}
            </For>
            <Show when={!items().length}>
              <p class="empty-state">No command matches.</p>
            </Show>
          </div>
        </section>
      </div>
    </Show>
  );
}

function PaletteIcon(props: { item: CommandItem }) {
  if (props.item.kind === "event") {
    return <KindBadge kind={props.item.eventKind} />;
  }

  if (props.item.kind === "session") {
    return <SourceDot source={props.item.meta.split(" · ")[0].toLowerCase()} />;
  }

  return (
    <span class={`palette-glyph palette-glyph--${props.item.kind}`}>
      {props.item.kind === "search" ? "⌕" : "↗"}
    </span>
  );
}

function sessionItem(
  session: AgentSession,
  navigate: ReturnType<typeof useNavigate>,
  close: () => void,
): CommandItem {
  return {
    id: `session-${session.id}`,
    label: leadLine(session.firstHumanTurn) || session.title || session.clientSessionId,
    meta: [
      sourceLabel(session.source),
      truncatePath(session.cwd),
      timeAgo(session.lastSeenAt),
      leadLine(session.firstHumanTurn) && session.title ? session.title : null,
    ]
      .filter(Boolean)
      .join(" · "),
    kind: "session",
    run: () => {
      navigate(`/?view=browse&session=${encodeURIComponent(session.id)}`);
      close();
    },
  };
}

function fuzzy(session: AgentSession, q: string): boolean {
  return normalize(
    `${session.title} ${session.firstHumanTurn || ""} ${session.cwd || ""} ${session.source} ${session.clientSessionId}`,
  ).includes(q);
}

function normalize(value: string): string {
  return value.toLowerCase().replace(/\s+/g, " ").trim();
}

// Presentation only: keep search and exact-source navigation on the complete canonical event.
function eventLabel(text: string): string {
  const singleLine = text.replace(/\s+/g, " ").trim();

  return singleLine.length <= 120
    ? singleLine
    : readerTextPreview(singleLine, { chars: 119, nonemptyLines: 1 }).text;
}
