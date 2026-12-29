import { fireEvent, render, screen, waitFor, within } from "@solidjs/testing-library";
import { ErrorBoundary } from "solid-js";
import { createStore, type SetStoreFunction } from "solid-js/store";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { AgentSession } from "../../lib/api";
import ActivityPage from "../ActivityPage";

type ActivitySearchParams = {
  q?: string;
  session?: string;
  view?: string;
  project?: string;
  event?: string;
};

let params: ActivitySearchParams;
let setParams: SetStoreFunction<ActivitySearchParams>;

const sessions: AgentSession[] = [
  {
    id: "session-1",
    source: "codex",
    clientSessionId: "client-1",
    title: "Focused session",
    cwd: "/Users/sample/Developer/proj/sba-agentic",
    summary: "A concise summary.",
    startedAt: "2026-06-22T20:00:00Z",
    lastSeenAt: "2026-06-22T20:10:00Z",
    eventCount: 4,
  },
  {
    id: "session-2",
    source: "claude",
    clientSessionId: "client-2",
    title: "Catalog cleanup",
    cwd: "/Users/sample/Developer/proj/catalog",
    summary: null,
    startedAt: "2026-06-22T19:00:00Z",
    lastSeenAt: "2026-06-22T19:20:00Z",
    eventCount: 8,
  },
];

const navigate = vi.fn();
const apiMocks = vi.hoisted(() => ({
  askStatus: vi.fn(),
  getSession: vi.fn(),
  getSessions: vi.fn(),
  getSessionEvents: vi.fn(),
  getSessionChildCounts: vi.fn(),
  getSessionLinks: vi.fn(),
  getSessionDag: vi.fn(),
  getEventFeed: vi.fn(),
  getProjects: vi.fn(),
  getProjectSessions: vi.fn(),
  search: vi.fn(),
  searchValues: vi.fn(),
}));

vi.mock("@solidjs/router", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@solidjs/router")>();
  return {
    ...actual,
    A: (props: {
      href: string;
      class?: string;
      onClick?: (event: MouseEvent) => void;
      children?: Element;
    }) => (
      <a href={props.href} class={props.class} onClick={props.onClick}>
        {props.children}
      </a>
    ),
    useNavigate: () => navigate,
    useParams: () => ({}),
    useSearchParams: () => [params, setParams],
  };
});

vi.mock("../../lib/stores", () => ({
  createSessionsResource: () => [() => sessions],
  sourceFilter: {
    key: () => "",
    matches: <T,>(items: T[]) => items,
  },
}));

vi.mock("../../lib/api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../../lib/api")>();
  return {
    ...actual,
    askStatus: apiMocks.askStatus,
    getSession: apiMocks.getSession,
    getSessions: apiMocks.getSessions,
    getSessionEvents: apiMocks.getSessionEvents,
    getSessionChildCounts: apiMocks.getSessionChildCounts,
    getSessionLinks: apiMocks.getSessionLinks,
    getSessionDag: apiMocks.getSessionDag,
    getEventFeed: apiMocks.getEventFeed,
    getProjects: apiMocks.getProjects,
    getProjectSessions: apiMocks.getProjectSessions,
    search: apiMocks.search,
    searchValues: apiMocks.searchValues,
  };
});

vi.mock("../../lib/sse", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../../lib/sse")>();
  return {
    ...actual,
    useLiveStore: () => ({
      status: () => "live",
      events: () => [],
      onSessionUpdated: () => () => undefined,
    }),
  };
});

beforeEach(() => {
  [params, setParams] = createStore<ActivitySearchParams>({});
  localStorage.clear();
  navigate.mockReset();
  apiMocks.askStatus.mockReset();
  apiMocks.askStatus.mockResolvedValue({
    chat: { enabled: true, available: true },
    lexical: { enabled: true, available: true },
  });
  apiMocks.getSessions.mockReset();
  apiMocks.getSessions.mockResolvedValue(sessions);
  apiMocks.getSession.mockReset();
  apiMocks.getSession.mockImplementation(async (id: string) =>
    sessions.find((session) => session.id === id),
  );
  apiMocks.getSessionEvents.mockReset();
  apiMocks.getSessionEvents.mockResolvedValue([]);
  apiMocks.getSessionChildCounts.mockReset();
  apiMocks.getSessionChildCounts.mockResolvedValue({});
  apiMocks.getSessionLinks.mockReset();
  apiMocks.getSessionLinks.mockResolvedValue({ parents: [], children: [] });
  apiMocks.getSessionDag.mockReset();
  apiMocks.getSessionDag.mockResolvedValue({ nodes: [], edges: [] });
  apiMocks.getEventFeed.mockReset();
  apiMocks.getEventFeed.mockResolvedValue({
    limit: 100,
    count: 0,
    items: [],
    nextBefore: null,
  });
  apiMocks.getProjects.mockReset();
  apiMocks.getProjects.mockResolvedValue([
    {
      projectKey: "sba-key",
      canonicalKey: "/Users/sample/Developer/proj/sba-agentic",
      label: "~/Developer/proj/sba-agentic",
      sessionCount: 1,
      eventCount: 4,
      savedMeldCount: 0,
      lastSeenAt: "2026-06-22T20:10:00Z",
      scopes: [
        {
          projectKey: "sba-key",
          canonicalKey: "/Users/sample/Developer/proj/sba-agentic",
          label: "~/Developer/proj/sba-agentic",
          primary: true,
        },
        {
          projectKey: "sba-worktree-key",
          canonicalKey: "/Users/sample/.codex/worktrees/abc/sba-agentic",
          label: "SBA worktree",
          primary: false,
        },
      ],
    },
    {
      projectKey: "catalog-key",
      canonicalKey: "/Users/sample/Developer/proj/catalog",
      label: "~/Developer/proj/catalog",
      sessionCount: 1,
      eventCount: 8,
      savedMeldCount: 0,
      lastSeenAt: "2026-06-22T19:20:00Z",
    },
  ]);
  apiMocks.getProjectSessions.mockReset();
  apiMocks.getProjectSessions.mockResolvedValue([sessions[0]]);
  apiMocks.search.mockReset();
  apiMocks.search.mockImplementation(async (query: string) => ({
    query,
    local: query
      ? [
          {
            id: "event-frontend-build",
            sessionId: "session-1",
            source: "codex",
            clientSessionId: "client-1",
            eventType: "UserPromptSubmit",
            role: "user",
            text: "Open the focused session from search.",
            cwd: "/Users/sample/Developer/proj/sba-agentic",
            observedAt: "2026-06-22T20:04:00Z",
          },
        ]
      : [],
  }));
  apiMocks.searchValues.mockReset();
  apiMocks.searchValues.mockResolvedValue([]);
});

describe("ActivityPage", () => {
  it("combines stream, session browsing, and Ask in one workspace", async () => {
    render(() => <ActivityPage />);

    expect(screen.getByRole("heading", { name: "Activity" })).toBeInTheDocument();
    const modes = screen.getByRole("tablist", { name: "Activity mode" });
    expect(within(modes).getByRole("tab", { name: "Stream" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(within(modes).getByRole("tab", { name: "Browse" })).toHaveAttribute(
      "aria-selected",
      "false",
    );
    expect(within(modes).queryByRole("tab", { name: "Find" })).not.toBeInTheDocument();
    expect(within(modes).getByRole("tab", { name: "Ask" })).toBeInTheDocument();

    fireEvent.click(within(modes).getByRole("tab", { name: "Browse" }));
    expect(within(modes).getByRole("tab", { name: "Browse" })).toHaveAttribute(
      "aria-selected",
      "true",
    );

    await screen.findByLabelText("Find sessions");
    const rail = document.querySelector(".session-list-pane") as HTMLElement;
    const detail = document.querySelector(".session-detail-pane") as HTMLElement;
    expect(await within(rail).findByText("Focused session")).toBeInTheDocument();
    expect(
      await within(detail).findByRole("heading", { name: "Focused session" }),
    ).toBeInTheDocument();

    fireEvent.click(within(rail).getByRole("button", { name: /Catalog cleanup/ }));
    await waitFor(() =>
      expect(within(detail).getByRole("heading", { name: "Catalog cleanup" })).toBeInTheDocument(),
    );
    expect(navigate).not.toHaveBeenCalled();
    expect(params.session).toBe("session-2");

    fireEvent.input(screen.getByLabelText("Find sessions"), {
      target: { value: "project:catalog" },
    });
    await waitFor(() =>
      expect(within(rail).queryByText("Focused session")).not.toBeInTheDocument(),
    );
    expect(within(rail).getByText("Catalog cleanup")).toBeInTheDocument();

    fireEvent.click(within(modes).getByRole("tab", { name: "Ask" }));
    expect(
      await screen.findByPlaceholderText("Ask across the recorded memory…"),
    ).toBeInTheDocument();
  });

  it("normalizes legacy Activity Find URLs into the Stream without losing the query", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({
      q: "focused",
      view: "find",
    });
    render(() => <ActivityPage />);

    await waitFor(() => expect(params.view).toBeUndefined());
    expect(params.q).toBe("focused");
    const modes = screen.getByRole("tablist", { name: "Activity mode" });
    expect(within(modes).getByRole("tab", { name: "Stream" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
    await waitFor(() =>
      expect(apiMocks.getEventFeed).toHaveBeenCalledWith({
        limit: 100,
        q: "focused",
        meaningful: true,
      }),
    );
  });

  it("selects a shared Activity project and stores it in the URL", async () => {
    render(() => <ActivityPage />);

    fireEvent.click(await screen.findByRole("button", { name: /All projects/ }));
    fireEvent.input(screen.getByLabelText("Search projects"), { target: { value: "sba" } });
    fireEvent.click(await screen.findByRole("option", { name: /sba-agentic/ }));

    await waitFor(() => expect(params.project).toBe("sba-key"));
  });

  it("restores remembered project when the URL has neither a project nor a deep-linked target", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({});
    localStorage.setItem("blackbox.activity.projectKey", "sba-key");
    render(() => <ActivityPage />);

    expect(await screen.findByRole("button", { name: /^Project sba-agentic/ })).toBeInTheDocument();
    await waitFor(() => expect(params.project).toBe("sba-key"));
  });

  // A companion "Unassigned" row links to `/?view=browse&session=S&event=E` with no project param
  // (spec 4; docs/companion.md's "exact event" promise). Restoring a remembered project scope over
  // that link would filter the deep-linked session out of view instead of opening it.
  it("preserves a deep-linked session and event instead of clobbering them with a remembered project", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({
      session: "session-2",
      event: "event-old",
      view: "browse",
    });
    localStorage.setItem("blackbox.activity.projectKey", "sba-key");
    render(() => <ActivityPage />);

    expect(await screen.findByRole("button", { name: /All projects/ })).toBeInTheDocument();
    await waitFor(() => expect(apiMocks.getProjects).toHaveBeenCalled());
    expect(await screen.findByRole("heading", { name: "Catalog cleanup" })).toBeInTheDocument();
    expect(apiMocks.getProjectSessions).not.toHaveBeenCalled();
    expect(params.project).toBeUndefined();
    expect(params.session).toBe("session-2");
    expect(params.event).toBe("event-old");
  });

  it("honors an explicit all-project Browse link without losing its target to remembered scope", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({
      project: "",
      session: "session-2",
      event: "event-old",
      view: "browse",
    });
    localStorage.setItem("blackbox.activity.projectKey", "sba-key");

    render(() => <ActivityPage />);

    expect(await screen.findByRole("button", { name: /All projects/ })).toBeInTheDocument();
    expect(await screen.findByRole("heading", { name: "Catalog cleanup" })).toBeInTheDocument();
    expect(params.project).toBe("");
    expect(params.session).toBe("session-2");
    expect(params.event).toBe("event-old");
    expect(localStorage.getItem("blackbox.activity.projectKey")).toBe("sba-key");
    expect(apiMocks.getProjectSessions).not.toHaveBeenCalled();
  });

  it("normalizes alias project IDs in the URL and local storage to the primary identity", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({ project: "sba-worktree-key" });
    localStorage.setItem("blackbox.activity.projectKey", "sba-worktree-key");

    render(() => <ActivityPage />);

    await waitFor(() => expect(params.project).toBe("sba-key"));
    expect(localStorage.getItem("blackbox.activity.projectKey")).toBe("sba-key");
    await waitFor(() =>
      expect(apiMocks.getEventFeed).toHaveBeenLastCalledWith({
        limit: 100,
        q: "project_group:/Users/sample/Developer/proj/sba-agentic",
        meaningful: true,
      }),
    );
  });

  it("clears a stale remembered project when the URL has no project", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({
      session: "session-2",
      event: "event-old",
    });
    localStorage.setItem("blackbox.activity.projectKey", "missing-key");
    render(() => <ActivityPage />);

    await waitFor(() => expect(apiMocks.getProjects).toHaveBeenCalled());
    await screen.findByRole("button", { name: /All projects/ });
    expect(localStorage.getItem("blackbox.activity.projectKey")).toBeNull();
    expect(params.project).toBeUndefined();
    expect(params.session).toBeUndefined();
    expect(params.event).toBeUndefined();
  });

  it("defers Activity Stream fetches while a URL project is unresolved", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({ project: "sba-key" });
    apiMocks.getProjects.mockImplementation(() => new Promise(() => undefined));

    render(() => <ActivityPage />);

    await waitFor(() => expect(apiMocks.getProjects).toHaveBeenCalled());
    expect(apiMocks.getEventFeed).not.toHaveBeenCalled();
  });

  it("defers Activity Browse fetches while a URL project is unresolved", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({
      project: "sba-key",
      view: "browse",
    });
    apiMocks.getProjects.mockImplementation(() => new Promise(() => undefined));

    render(() => <ActivityPage />);

    await waitFor(() => expect(apiMocks.getProjects).toHaveBeenCalled());
    expect(apiMocks.getSessions).not.toHaveBeenCalled();
    expect(apiMocks.getProjectSessions).not.toHaveBeenCalled();
    expect(screen.getByText("Resolving project scope…")).toBeInTheDocument();
    expect(document.querySelector(".sessions-page")).not.toBeInTheDocument();
  });

  it("shows a project picker error when project loading fails", async () => {
    apiMocks.getProjects.mockRejectedValue(new Error("Project load failed."));
    render(() => (
      <ErrorBoundary fallback={<p>Project resource crashed.</p>}>
        <ActivityPage />
      </ErrorBoundary>
    ));

    fireEvent.click(await screen.findByRole("button", { name: /All projects/ }));

    expect(await screen.findByText("Unable to load projects.")).toBeInTheDocument();
  });

  it("fails closed for a stale URL project instead of loading global activity", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({
      project: "missing-key",
      session: "session-2",
      event: "event-old",
    });
    localStorage.setItem("blackbox.activity.projectKey", "missing-key");

    render(() => <ActivityPage />);

    expect(
      await screen.findByRole("heading", { name: "Scoped activity is paused" }),
    ).toBeInTheDocument();
    expect(params.project).toBe("missing-key");
    expect(params.session).toBe("session-2");
    expect(params.event).toBe("event-old");
    expect(localStorage.getItem("blackbox.activity.projectKey")).toBeNull();
    expect(screen.getByText(/not present in the current catalog/)).toBeInTheDocument();
    expect(apiMocks.getEventFeed).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole("button", { name: "Clear project" }));
    await waitFor(() => expect(params.project).toBeUndefined());
    expect(params.session).toBeUndefined();
    expect(params.event).toBeUndefined();
  });

  it("fails closed when the catalog fails with a URL project", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({ project: "sba-key" });
    localStorage.setItem("blackbox.activity.projectKey", "sba-key");
    apiMocks.getProjects.mockRejectedValue(new Error("Project load failed."));

    render(() => (
      <ErrorBoundary fallback={<p>Project resource crashed.</p>}>
        <ActivityPage />
      </ErrorBoundary>
    ));

    expect(
      await screen.findByRole("heading", { name: "Scoped activity is paused" }),
    ).toBeInTheDocument();
    expect(params.project).toBe("sba-key");
    expect(localStorage.getItem("blackbox.activity.projectKey")).toBe("sba-key");
    expect(apiMocks.getEventFeed).not.toHaveBeenCalled();
    expect(
      screen.getByText(/will not broaden this scoped view to global activity/),
    ).toBeInTheDocument();

    fireEvent.click(await screen.findByRole("button", { name: /All projects/ }));
    expect(await screen.findByText("Unable to load projects.")).toBeInTheDocument();
  });

  it("fails closed when a remembered project cannot be resolved because the catalog failed", async () => {
    localStorage.setItem("blackbox.activity.projectKey", "sba-key");
    apiMocks.getProjects.mockRejectedValue(new Error("Project load failed."));

    render(() => (
      <ErrorBoundary fallback={<p>Project resource crashed.</p>}>
        <ActivityPage />
      </ErrorBoundary>
    ));

    expect(
      await screen.findByRole("heading", { name: "Scoped activity is paused" }),
    ).toBeInTheDocument();
    expect(params.project).toBeUndefined();
    expect(localStorage.getItem("blackbox.activity.projectKey")).toBe("sba-key");
    expect(apiMocks.getEventFeed).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole("button", { name: "Clear project" }));
    await waitFor(() =>
      expect(apiMocks.getEventFeed).toHaveBeenCalledWith({ limit: 100, q: "", meaningful: true }),
    );
  });

  it("keeps ?view=stream on / rendering the stream", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({ view: "stream", q: "kind:Decision" });
    render(() => <ActivityPage />);

    const modes = screen.getByRole("tablist", { name: "Activity mode" });
    expect(within(modes).getByRole("tab", { name: "Stream" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
    await waitFor(() =>
      expect(apiMocks.getEventFeed).toHaveBeenCalledWith({
        limit: 100,
        q: "kind:Decision",
        meaningful: true,
      }),
    );
  });

  it("locks the /stream route to stream mode regardless of ?view=", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({ view: "browse" });
    render(() => <ActivityPage lockedMode="stream" />);

    const modes = screen.getByRole("tablist", { name: "Activity mode" });
    expect(within(modes).getByRole("tab", { name: "Stream" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(within(modes).getByRole("tab", { name: "Browse" })).toHaveAttribute(
      "aria-selected",
      "false",
    );
    await waitFor(() =>
      expect(apiMocks.getEventFeed).toHaveBeenCalledWith({ limit: 100, q: "", meaningful: true }),
    );
    expect(document.querySelector(".sessions-page")).not.toBeInTheDocument();
  });

  it("navigates mode tabs off /stream to / while preserving q", async () => {
    [params, setParams] = createStore<ActivitySearchParams>({ q: "source:codex last:2h" });
    render(() => <ActivityPage lockedMode="stream" />);

    const modes = screen.getByRole("tablist", { name: "Activity mode" });
    fireEvent.click(within(modes).getByRole("tab", { name: "Browse" }));
    expect(navigate).toHaveBeenCalledWith(
      `/?${new URLSearchParams({ view: "browse", q: "source:codex last:2h" }).toString()}`,
    );
    // navigate(), never setParams: /stream must not render a non-stream mode at a lying address.
    expect(params.view).toBeUndefined();

    fireEvent.click(within(modes).getByRole("tab", { name: "Ask" }));
    expect(navigate).toHaveBeenLastCalledWith(
      `/?${new URLSearchParams({ view: "ask", q: "source:codex last:2h" }).toString()}`,
    );

    fireEvent.click(within(modes).getByRole("tab", { name: "Stream" }));
    expect(navigate).toHaveBeenCalledTimes(2);
  });
});
