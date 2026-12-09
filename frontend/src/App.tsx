import { createEffect, createMemo, createSignal, For, onCleanup, Show, type JSX } from "solid-js";
import { A, useLocation, useSearchParams } from "@solidjs/router";
import CommandPalette from "./components/CommandPalette";
import SourceChips from "./components/SourceChips";
import { CodeNavigationProvider } from "./lib/codeNavigation";
import { humanOnly, toggleHumanOnly } from "./lib/humanOnly";
import { createLiveBroadcasts, needsAttention } from "./lib/broadcasts";
import { createLiveStore, LiveStoreContext } from "./lib/sse";

type AppProps = {
  children?: JSX.Element;
};

type UtilityLinkId = "board" | "stream" | "browse" | "projects" | "recall" | "ideas" | "broadcasts";

const UTILITY_LINKS: Array<{
  id: UtilityLinkId;
  href: string;
  label: string;
  icon: UtilityIconKind;
}> = [
  { id: "board", href: "/board", label: "Board", icon: "board" },
  { id: "stream", href: "/", label: "Stream", icon: "activity" },
  { id: "browse", href: "/?view=browse", label: "Browse", icon: "browse" },
  { id: "projects", href: "/projects", label: "Projects", icon: "projects" },
  { id: "recall", href: "/recall", label: "Recall", icon: "recall" },
  { id: "ideas", href: "/ideas", label: "Ideas", icon: "ideas" },
  { id: "broadcasts", href: "/broadcasts", label: "Broadcasts", icon: "broadcasts" },
];

export default function App(props: AppProps) {
  const live = createLiveStore();
  const location = useLocation();
  const bare = () => location.pathname === "/companion";
  const [params] = useSearchParams<{ view?: string; project?: string; projectKey?: string }>();
  const onBoard = () => location.pathname === "/board";
  // The Board reads each scoped category separately. Skip the global badge read on this route.
  const { list: broadcasts } = createLiveBroadcasts(() => {
    if (bare() || onBoard()) return null;
    if (location.pathname === "/broadcasts" && params.project) return { project: params.project };
    return {};
  }, live);
  const attentionCount = createMemo(() =>
    onBoard() || broadcasts.error ? 0 : broadcasts().broadcasts.filter(needsAttention).length,
  );
  function utilityHref(item: (typeof UTILITY_LINKS)[number]) {
    if (item.id === "board") {
      if (location.pathname.startsWith("/projects/"))
        return (
          "/board?" +
          new URLSearchParams({
            projectKey: location.pathname.slice("/projects/".length),
          })
        );
      if (params.project)
        return (
          "/board?" +
          new URLSearchParams(
            location.pathname === "/" || location.pathname === "/stream"
              ? { projectKey: params.project }
              : { project: params.project },
          )
        );
      if (onBoard() && params.projectKey)
        return "/board?" + new URLSearchParams({ projectKey: params.projectKey });
    }
    const boardProject = params.project || params.projectKey;
    if (item.id === "broadcasts" && onBoard() && boardProject)
      return "/broadcasts?" + new URLSearchParams({ project: boardProject });
    return item.href;
  }
  const [paletteOpen, setPaletteOpen] = createSignal(false);
  const [sourcesOpen, setSourcesOpen] = createSignal(false);
  let sourcesMenuRef: HTMLDivElement | undefined;
  let sourcesTriggerRef: HTMLButtonElement | undefined;

  // Escape returns focus to Sources; an outside pointer press closes without stealing focus.
  // Listeners exist only while this panel is open.
  createEffect(() => {
    if (!sourcesOpen()) return;
    const onPointerDown = (event: PointerEvent) => {
      if (!sourcesMenuRef?.contains(event.target as Node)) setSourcesOpen(false);
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== "Escape" || event.defaultPrevented) return;
      event.preventDefault();
      setSourcesOpen(false);
      sourcesTriggerRef?.focus();
    };
    document.addEventListener("pointerdown", onPointerDown);
    document.addEventListener("keydown", onKeyDown);
    onCleanup(() => {
      document.removeEventListener("pointerdown", onPointerDown);
      document.removeEventListener("keydown", onKeyDown);
    });
  });

  createEffect(() => {
    const handler = (event: KeyboardEvent) => {
      if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === "k") {
        event.preventDefault();
        setPaletteOpen((open) => !open);
        return;
      }
      if (
        event.key.toLowerCase() === "h" &&
        !event.metaKey &&
        !event.ctrlKey &&
        !event.altKey &&
        !event.defaultPrevented &&
        !paletteOpen() &&
        !isEditableTarget(event.target)
      ) {
        event.preventDefault();
        toggleHumanOnly();
      }
    };
    window.addEventListener("keydown", handler);
    onCleanup(() => window.removeEventListener("keydown", handler));
  });

  return (
    <LiveStoreContext.Provider value={live}>
      <CodeNavigationProvider>
        <div class={bare() ? "app-shell app-shell--bare" : "app-shell"}>
          <Show when={!bare()}>
            <header class="app-utility-bar" aria-label="Black Box utility bar">
              <div class="utility-cluster">
                <A href="/" class="brand utility-brand" aria-label="Black Box overview">
                  <span class="brand-mark" aria-hidden="true">
                    <svg viewBox="0 0 32 32">
                      <rect
                        x="5.5"
                        y="8.5"
                        width="21"
                        height="15"
                        fill="none"
                        stroke="currentColor"
                        stroke-width="2"
                      />
                      <path
                        d="M5.5 16 H10 L12.5 11 L16 21 L19 13.5 L21 16 H26.5"
                        fill="none"
                        stroke="currentColor"
                        stroke-width="1.6"
                        stroke-linejoin="round"
                        stroke-linecap="round"
                      />
                    </svg>
                  </span>
                  <span class="brand-word">
                    BLACK<span>BOX</span>
                  </span>
                </A>

                <nav class="utility-nav" aria-label="Utility">
                  <For each={UTILITY_LINKS}>
                    {(item) => (
                      <A
                        href={utilityHref(item)}
                        activeClass=""
                        class={utilityLinkClass(item, location.pathname, params.view)}
                        aria-label={utilityLinkLabel(item, attentionCount())}
                        title={utilityLinkLabel(item, attentionCount())}
                      >
                        <UtilityIcon kind={item.icon} />
                        <Show when={item.id === "broadcasts" && attentionCount() > 0}>
                          <span class="utility-badge" aria-hidden="true">
                            {attentionCount()}
                          </span>
                        </Show>
                      </A>
                    )}
                  </For>
                </nav>

                <div class="utility-controls" role="group" aria-label="Display controls">
                  <div ref={sourcesMenuRef} class="sources-menu">
                    <button
                      type="button"
                      ref={sourcesTriggerRef}
                      class="utility-icon-button sources-menu-trigger"
                      aria-label="Filter sources"
                      aria-expanded={sourcesOpen()}
                      aria-controls="source-filter-panel"
                      title="Filter sources"
                      onClick={() => setSourcesOpen((open) => !open)}
                    >
                      <UtilityIcon kind="sources" />
                    </button>
                    <div
                      id="source-filter-panel"
                      class="sources-menu-panel"
                      hidden={!sourcesOpen()}
                    >
                      <span class="sources-menu-title">Sources</span>
                      <SourceChips />
                    </div>
                  </div>

                  <button
                    type="button"
                    class="human-toggle"
                    aria-pressed={humanOnly()}
                    title="Show only human turns (H)"
                    onClick={() => toggleHumanOnly()}
                  >
                    <UtilityIcon kind="human" />
                    <span>My turns</span>
                  </button>

                  <span
                    class={`live-pill utility-status live-pill--${live.status()}`}
                    aria-label={`Connection status ${live.status()}`}
                  >
                    <span class="live-dot" />
                    {live.status()}
                  </span>
                  <button
                    type="button"
                    class="command-button utility-command-button"
                    aria-label="Open command palette"
                    onClick={() => setPaletteOpen(true)}
                  >
                    <span>⌘K</span>
                  </button>
                </div>
              </div>
            </header>
          </Show>
          <main class="app-main">{props.children}</main>
          <Show when={!bare()}>
            <CommandPalette open={paletteOpen()} onClose={() => setPaletteOpen(false)} />
          </Show>
        </div>
      </CodeNavigationProvider>
    </LiveStoreContext.Provider>
  );
}

function isEditableTarget(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false;
  const tag = target.tagName;
  return tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || target.isContentEditable;
}

function utilityLinkLabel(item: (typeof UTILITY_LINKS)[number], attention: number): string {
  if (item.id !== "broadcasts" || attention === 0) return item.label;
  return `${item.label}: ${attention} need attention`;
}

function utilityLinkClass(
  item: (typeof UTILITY_LINKS)[number],
  pathname: string,
  view: string | undefined,
): string {
  const active =
    item.id === "stream"
      ? pathname === "/stream" || (pathname === "/" && (!view || view === "stream"))
      : item.id === "browse"
        ? pathname === "/" && view === "browse"
        : item.id === "projects"
          ? pathname === "/projects" || pathname.startsWith("/projects/")
          : pathname === item.href;
  return active ? "utility-icon-link active" : "utility-icon-link";
}

type UtilityIconKind =
  | "board"
  | "activity"
  | "browse"
  | "projects"
  | "recall"
  | "ideas"
  | "broadcasts"
  | "sources"
  | "human";

function UtilityIcon(props: { kind: UtilityIconKind }) {
  if (props.kind === "activity") {
    return (
      <svg class="utility-icon" viewBox="0 0 20 20" aria-hidden="true">
        <path d="M3 13.5h3.2l1.8-7 3.2 9 2.1-5H17" />
      </svg>
    );
  }

  if (props.kind === "browse") {
    return (
      <svg class="utility-icon" viewBox="0 0 20 20" aria-hidden="true">
        <path d="M4 5.4h12" />
        <path d="M4 10h12" />
        <path d="M4 14.6h12" />
        <path d="M7 3.8v12.4" />
      </svg>
    );
  }

  if (props.kind === "projects") {
    return (
      <svg class="utility-icon" viewBox="0 0 20 20" aria-hidden="true">
        <path d="M3.2 6.2h5l1.4-2h7.2v11.6H3.2z" />
        <path d="M3.2 8.6h13.6" />
      </svg>
    );
  }

  if (props.kind === "recall") {
    return (
      <svg class="utility-icon" viewBox="0 0 20 20" aria-hidden="true">
        <path d="M6.5 5.4a5.4 5.4 0 1 1-1.2 6" />
        <path d="M5.4 3.2v2.6h2.7" />
      </svg>
    );
  }

  if (props.kind === "ideas") {
    return (
      <svg class="utility-icon" viewBox="0 0 20 20" aria-hidden="true">
        <path d="M7.6 13.4c0-1.8-2.5-2.9-2.5-5.9a4.9 4.9 0 0 1 9.8 0c0 3-2.5 4.1-2.5 5.9z" />
        <path d="M7.9 15.6h4.2" />
        <path d="M8.7 17.6h2.6" />
      </svg>
    );
  }

  if (props.kind === "broadcasts") {
    return (
      <svg class="utility-icon" viewBox="0 0 20 20" aria-hidden="true">
        <circle cx="10" cy="10" r="1.6" />
        <path d="M6.6 6.6a4.8 4.8 0 0 0 0 6.8" />
        <path d="M13.4 6.6a4.8 4.8 0 0 1 0 6.8" />
        <path d="M4.2 4.2a8.2 8.2 0 0 0 0 11.6" />
        <path d="M15.8 4.2a8.2 8.2 0 0 1 0 11.6" />
      </svg>
    );
  }

  if (props.kind === "human") {
    return (
      <svg class="utility-icon" viewBox="0 0 20 20" aria-hidden="true">
        <circle cx="10" cy="6.8" r="3" />
        <path d="M4.2 16.2c.6-3.2 2.9-4.9 5.8-4.9s5.2 1.7 5.8 4.9" />
      </svg>
    );
  }

  return (
    <svg class="utility-icon" viewBox="0 0 20 20" aria-hidden="true">
      <Show
        when={props.kind === "board"}
        fallback={
          <>
            <path d="M3.2 5.4h13.6" />
            <path d="M3.2 10h13.6" />
            <path d="M3.2 14.6h13.6" />
            <circle cx="7.2" cy="5.4" r="1.5" />
            <circle cx="12.6" cy="10" r="1.5" />
            <circle cx="9.4" cy="14.6" r="1.5" />
          </>
        }
      >
        <rect x="3" y="3.5" width="14" height="13" rx="1.5" />
        <path d="M9 4v12M9 9h8" />
      </Show>
    </svg>
  );
}
