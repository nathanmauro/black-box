import { fireEvent, render, screen, waitFor, within } from "@solidjs/testing-library";
import type { JSX } from "solid-js";
import { createStore, type SetStoreFunction } from "solid-js/store";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { getBroadcasts, reviewBroadcast, type ProjectBroadcast } from "../../lib/api";
import { LiveStoreContext, type BroadcastChanged, type LiveStore } from "../../lib/sse";
import BroadcastsPage from "../BroadcastsPage";

type Params = { kind?: string; stale?: string; cleared?: string };

let params: Params;
let updateParams: SetStoreFunction<Params>;
const setParams = vi.fn();

vi.mock("@solidjs/router", () => ({
  A: (props: { href: string; children: JSX.Element }) => <a href={props.href}>{props.children}</a>,
  useSearchParams: () => [params, setParams],
}));

vi.mock("../../lib/api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../../lib/api")>();

  return { ...actual, getBroadcasts: vi.fn(), reviewBroadcast: vi.fn() };
});

function broadcast(overrides: Partial<ProjectBroadcast>): ProjectBroadcast {
  return {
    id: "b-1",
    projectScope: "/work/black-box",
    key: "release-lock",
    kind: "hazard",
    message: "Release build running; do not package over the live jar.",
    severity: "warn",
    createdAt: "2026-11-22T10:00:00Z",
    updatedAt: "2026-11-22T10:00:00Z",
    status: "active",
    stale: false,
    ...overrides,
  };
}

const HAZARD = broadcast({});
const TENTACLE = broadcast({
  id: "b-2",
  projectScope: "/work/catalog",
  key: "worktree:broadcasts-ui",
  kind: "tentacle",
  severity: "info",
  message: "Broadcasts UI branch is unpushed.",
  followUpAt: "2026-11-20T00:00:00Z",
  stale: true,
});

function liveStore() {
  const listeners = new Set<(event: BroadcastChanged) => void>();
  const store: LiveStore = {
    status: () => "live",
    events: () => [],
    onEventAppended: () => () => undefined,
    onSessionUpdated: () => () => undefined,
    onBroadcastChanged: (callback) => {
      listeners.add(callback);

      return () => listeners.delete(callback);
    },
  };
  const emit = (event: BroadcastChanged) => listeners.forEach((listener) => listener(event));

  return { store, emit };
}

function renderPage(store: LiveStore) {
  return render(() => (
    <LiveStoreContext.Provider value={store}>
      <BroadcastsPage />
    </LiveStoreContext.Provider>
  ));
}

beforeEach(() => {
  [params, updateParams] = createStore<Params>({});
  setParams.mockReset();
  setParams.mockImplementation((next: Params) => updateParams(next));
  vi.mocked(getBroadcasts).mockReset();
  vi.mocked(getBroadcasts).mockResolvedValue({
    broadcasts: [HAZARD, TENTACLE],
    count: 2,
    staleAfterHours: 72,
    asOf: "2026-11-22T12:00:00Z",
  });
});

describe("BroadcastsPage", () => {
  it("distinguishes a quiet project from a filtered list and offers a return path", async () => {
    vi.mocked(getBroadcasts).mockResolvedValue({
      broadcasts: [],
      count: 0,
      staleAfterHours: 72,
      asOf: "2026-11-22T12:00:00Z",
    });
    renderPage(liveStore().store);
    await screen.findByRole("heading", { name: "No active broadcasts" });
    fireEvent.click(screen.getByRole("button", { name: "View cleared broadcasts" }));
    await screen.findByRole("heading", { name: "No broadcasts match" });
    expect(params.cleared).toBe("1");
    fireEvent.click(screen.getByRole("button", { name: "Show active broadcasts" }));
    await screen.findByRole("heading", { name: "No active broadcasts" });
    expect(params.cleared).toBeUndefined();
  });

  it("groups every project's live broadcasts and flags stale tentacles", async () => {
    renderPage(liveStore().store);

    const blackBox = await screen.findByRole("region", { name: "/work/black-box" });

    expect(within(blackBox).getByText(HAZARD.message)).toBeTruthy();
    expect(within(blackBox).getByText("warn")).toBeTruthy();

    const catalog = screen.getByRole("region", { name: "/work/catalog" });

    expect(within(catalog).getByText("stale")).toBeTruthy();
    expect(within(catalog).getByText(/follow-up due/)).toBeTruthy();
    expect(getBroadcasts).toHaveBeenCalledWith(
      expect.objectContaining({ staleOnly: false, includeCleared: false }),
    );
  });

  it("passes kind and stale filters through to the list endpoint", async () => {
    renderPage(liveStore().store);
    await screen.findByText(HAZARD.message);

    fireEvent.click(screen.getByRole("button", { name: "tentacle" }));
    fireEvent.click(screen.getByRole("button", { name: "stale tentacles only" }));

    await waitFor(() =>
      expect(getBroadcasts).toHaveBeenLastCalledWith(
        expect.objectContaining({ kind: "tentacle", staleOnly: true }),
      ),
    );
  });

  it("limits stale-only filters to tentacles even for an incompatible saved URL", async () => {
    updateParams({ kind: "hazard", stale: "1" });
    renderPage(liveStore().store);
    await screen.findByText(HAZARD.message);
    expect(screen.getByRole("button", { name: "tentacle" })).toHaveAttribute(
      "aria-pressed",
      "true",
    );
    expect(getBroadcasts).toHaveBeenCalledWith(
      expect.objectContaining({ kind: "tentacle", staleOnly: true }),
    );
    fireEvent.click(screen.getByRole("button", { name: "invariant" }));
    await waitFor(() =>
      expect(getBroadcasts).toHaveBeenLastCalledWith(
        expect.objectContaining({ kind: "invariant", staleOnly: false }),
      ),
    );
  });

  it("keeps the row and refreshes when another session changed it before review", async () => {
    vi.mocked(reviewBroadcast).mockRejectedValueOnce(new Error("Review the newer revision."));
    renderPage(liveStore().store);
    const actions = await screen.findByRole("group", { name: `Review ${HAZARD.key}` });
    fireEvent.click(within(actions).getByRole("button", { name: "Resolve" }));
    expect(await screen.findByText(/Review the newer revision/)).toBeInTheDocument();
    await waitFor(() => expect(getBroadcasts).toHaveBeenCalledTimes(2));
    expect(reviewBroadcast).toHaveBeenCalledWith(HAZARD, "resolve");
    expect(screen.getByText(HAZARD.message)).toBeInTheDocument();
  });

  it("reloads when the stream reports a broadcast change", async () => {
    const live = liveStore();

    renderPage(live.store);
    await screen.findByText(HAZARD.message);

    vi.mocked(getBroadcasts).mockResolvedValue({
      broadcasts: [TENTACLE],
      count: 1,
      staleAfterHours: 72,
      asOf: "2026-11-22T12:01:00Z",
    });
    live.emit({
      projectScope: HAZARD.projectScope,
      key: HAZARD.key,
      kind: "hazard",
      change: "cleared",
    });

    await waitFor(() => expect(screen.queryByText(HAZARD.message)).toBeNull());
    expect(getBroadcasts).toHaveBeenCalledTimes(2);
  });
});
