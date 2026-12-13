import { Index, Show } from "solid-js";
import type { CompanionModel } from "../../lib/companion/model";
import { timeAgo } from "../../lib/format";
import KindBadge from "../KindBadge";

type CompactListProps = {
  model: CompanionModel;
  loading?: boolean;
  onOpenProject: (projectKey: string) => void;
  onOpenRiver: () => void;
  onCollapse: () => void;
  // Lets CompanionPage hand focus to this level's primary control (the first project row, or River
  // when there are none) when the user steps into compact, instead of leaving focus on <body>.
  focusRef?: (el: HTMLButtonElement) => void;
};

// An aria-label overrides a button's whole accessible name, so it has to carry everything the row
// visibly says (spec 4: name, live count, unseen, latest headline, kind, age) — a shorter one built
// separately from the visible text drifts out of sync (e.g. always saying "0 live" for a row that
// visibly reads "quiet") and silently drops content for assistive tech.
function projectRowLabel(card: {
  name: string;
  liveSessions: number;
  unseen: number;
  latest: { eventType: string; headline: string } | null;
}): string {
  const live = card.liveSessions > 0 ? `${card.liveSessions} live` : "quiet";
  const latest = card.latest ? `, latest ${card.latest.eventType}: ${card.latest.headline}` : "";

  return `${card.name}: ${live}, ${card.unseen} unseen${latest}`;
}

export function pulseText(model: CompanionModel): string {
  switch (model.pulse) {
    case "disconnected":
      return "Disconnected from Black Box";
    case "connecting":
      return "Connecting…";
    case "live":
      return `Live · last event ${timeAgo(model.lastEventAt)} ago`;
    default:
      return model.lastEventAt ? `Idle · last event ${timeAgo(model.lastEventAt)} ago` : "Idle";
  }
}

export default function CompactList(props: CompactListProps) {
  return (
    <div class="companion-panel">
      <header class="companion-header">
        <img src="/favicon.svg" width="24" height="24" alt="" />
        <span class="companion-title">Projects</span>
        <button
          type="button"
          class="companion-link-button"
          ref={props.model.projects.length === 0 ? props.focusRef : undefined}
          onClick={() => props.onOpenRiver()}
        >
          River
        </button>
        <button
          type="button"
          class="companion-icon-button"
          aria-label="Collapse"
          onClick={() => props.onCollapse()}
        >
          –
        </button>
      </header>
      {/* Loading only replaces the list before the first load has ever produced a project; a later
          refresh (reconnect live->down->live, the 30s error-retry tick) with rows already on screen
          must keep them mounted instead of unmounting into "Loading…" and dropping focus to body. */}
      <Show
        when={!(props.loading && props.model.projects.length === 0)}
        fallback={<p class="companion-empty">Loading…</p>}
      >
        <Show
          when={props.model.projects.length > 0}
          fallback={
            <Show when={props.model.pulse !== "disconnected" && props.model.pulse !== "connecting"}>
              <p class="companion-empty">
                <svg viewBox="0 0 480 300" aria-hidden="true">
                  <use href="/instruments.svg#signal" />
                </svg>
                Quiet. No active projects in the last 24h.
              </p>
            </Show>
          }
        >
          <ul class="companion-projects">
            <Index each={props.model.projects}>
              {(card, index) => (
                <li>
                  <button
                    type="button"
                    class="companion-project-row"
                    aria-label={projectRowLabel(card())}
                    ref={index === 0 ? props.focusRef : undefined}
                    onClick={() => props.onOpenProject(card().key)}
                  >
                    <span
                      class={`companion-live-dot${card().liveSessions > 0 ? " companion-live-dot--on" : ""}`}
                      aria-hidden="true"
                    />
                    <span class="companion-project-name">{card().name}</span>
                    <span class="companion-project-meta">
                      {card().liveSessions > 0 ? `${card().liveSessions} live` : "quiet"}
                    </span>
                    <Show when={card().unseen > 0}>
                      <span class="companion-count">{card().unseen}</span>
                    </Show>
                    <Show when={card().latest}>
                      {(latest) => (
                        <span class="companion-project-latest">
                          <KindBadge kind={latest().eventType} />
                          <span class="companion-project-headline">{latest().headline}</span>
                          <span class="companion-age">{timeAgo(latest().observedAt)}</span>
                        </span>
                      )}
                    </Show>
                  </button>
                </li>
              )}
            </Index>
          </ul>
        </Show>
      </Show>
      <footer class={`companion-footer companion-footer--${props.model.pulse}`}>
        {pulseText(props.model)}
      </footer>
    </div>
  );
}
