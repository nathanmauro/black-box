import { fireEvent, render, screen, waitFor, within } from "@solidjs/testing-library";
import type { JSX } from "solid-js";
import { createStore, type SetStoreFunction } from "solid-js/store";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { AgentEvent, ProjectSummary } from "../../lib/api";
import { CodeNavigationContext } from "../../lib/codeNavigation";
import SearchPage from "../SearchPage";

let params: { q?: string };
let setParams: SetStoreFunction<{ q?: string }>;

const mocks = vi.hoisted(() => ({
  ask: vi.fn(),
  askStatus: vi.fn(),
  openInEditor: vi.fn(),
  search: vi.fn(),
  // Every search-params navigation, with whether it replaced the history entry.
  navigations: [] as Array<{ q?: string; replace: boolean }>,
}));

const search = mocks.search;
const selectedProject: ProjectSummary = {
  projectKey: "sba-key",
  canonicalKey: "/Users/sample/Developer/proj/sba-agentic",
  label: "~/Developer/proj/sba-agentic",
  sessionCount: 1,
  eventCount: 1,
  savedMeldCount: 0,
};

vi.mock("@solidjs/router", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@solidjs/router")>();
  return {
    ...actual,
    A: (props: {
      href: string;
      class?: string;
      onClick?: JSX.EventHandlerUnion<HTMLAnchorElement, MouseEvent>;
      children?: JSX.Element;
    }) => (
      <a href={props.href} class={props.class} onClick={props.onClick}>
        {props.children}
      </a>
    ),
    // Like the router's setter, this takes navigation options; it records them and updates q.
    useSearchParams: () => [
      params,
      (next: { q?: string }, options?: { replace?: boolean }) => {
        mocks.navigations.push({ q: next.q, replace: options?.replace === true });
        setParams(next);
      },
    ],
  };
});

vi.mock("../../lib/api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../../lib/api")>();
  return {
    ...actual,
    ask: mocks.ask,
    askStatus: mocks.askStatus,
    openInEditor: mocks.openInEditor,
    search: mocks.search,
    searchValues: vi.fn(async (_field: string, prefix: string) =>
      ["Decision", "Handoff", "Observation"].filter((value) =>
        value.toLowerCase().startsWith(prefix.toLowerCase()),
      ),
    ),
  };
});

beforeEach(() => {
  [params, setParams] = createStore<{ q?: string }>({});
  mocks.navigations.length = 0;
  mocks.askStatus.mockReset();
  mocks.askStatus.mockResolvedValue({
    chat: { enabled: false, available: false },
    lexical: { enabled: false, available: false },
  });
  search.mockReset();
  search.mockImplementation(async (query: string) => ({
    query,
    local: [],
  }));
  mocks.openInEditor.mockReset();
  mocks.openInEditor.mockResolvedValue({ status: "opened" });
});

describe("SearchPage", () => {
  it("renders and removes exclude facet chips", async () => {
    [params, setParams] = createStore<{ q?: string }>({ q: "NOT kind:PostToolUse" });
    render(() => <SearchPage />);

    const chip = await screen.findByRole("button", { name: "kind != PostToolUse" });
    expect(chip).toHaveClass("facet-chip--exclude");

    fireEvent.click(chip);
    await waitFor(() => expect(params.q).toBeUndefined());
  });

  it("dismisses facet suggestions after selection, Escape, and click-away", async () => {
    render(() => <SearchPage />);

    const input = screen.getByLabelText("Search query");
    fireEvent.input(input, { target: { value: "kind:Dec" } });

    expect(await screen.findByRole("listbox")).toBeInTheDocument();

    fireEvent.click(within(screen.getByRole("listbox")).getByRole("button", { name: "Decision" }));
    await waitFor(() => expect(screen.queryByRole("listbox")).not.toBeInTheDocument());
    expect(input).toHaveValue("kind:Decision ");

    fireEvent.click(screen.getByRole("button", { name: "Search" }));
    await waitFor(() =>
      expect(document.querySelector(".facet-chip--active")).toHaveTextContent("Decision"),
    );
    expect(screen.queryByRole("listbox")).not.toBeInTheDocument();

    fireEvent.click(document.querySelector(".facet-chip--active") as HTMLElement);
    await waitFor(() =>
      expect(document.querySelector(".facet-chip--active")).not.toBeInTheDocument(),
    );

    fireEvent.input(input, { target: { value: "kind:Han" } });
    expect(await screen.findByRole("listbox")).toBeInTheDocument();
    fireEvent.keyDown(input, { key: "Escape" });
    await waitFor(() => expect(screen.queryByRole("listbox")).not.toBeInTheDocument());

    fireEvent.input(input, { target: { value: "kind:Obs" } });
    expect(await screen.findByRole("listbox")).toBeInTheDocument();
    fireEvent.pointerDown(document.body);
    await waitFor(() => expect(screen.queryByRole("listbox")).not.toBeInTheDocument());
  });

  it("passes selected project as a hidden search facet", async () => {
    render(() => <SearchPage project={selectedProject} />);

    fireEvent.input(screen.getByLabelText("Search query"), { target: { value: "kind:Decision" } });
    fireEvent.click(screen.getByRole("button", { name: "Search" }));

    await waitFor(() =>
      expect(search).toHaveBeenLastCalledWith(
        "kind:Decision project_group:/Users/sample/Developer/proj/sba-agentic",
        120,
      ),
    );
  });

  it("keeps a failed project search scoped and retries without crashing the route", async () => {
    [params, setParams] = createStore<{ q?: string }>({ q: "kind:Decision" });
    search.mockRejectedValueOnce(new Error("search backend offline")).mockResolvedValueOnce({
      query: "kind:Decision project_group:/Users/sample/Developer/proj/sba-agentic",
      local: [],
    });

    render(() => <SearchPage project={selectedProject} />);

    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("Scoped project search unavailable.");
    expect(alert).toHaveTextContent("search backend offline");
    expect(alert).toHaveTextContent(
      "The selected project scope was preserved; Black Box did not load global results.",
    );
    expect(search).toHaveBeenCalledTimes(1);

    fireEvent.click(within(alert).getByRole("button", { name: "Retry search" }));

    await waitFor(() => expect(search).toHaveBeenCalledTimes(2));
    await waitFor(() =>
      expect(document.querySelector(".result-summary")).toHaveTextContent("0 events · 0 sessions"),
    );
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("does not search globally while project scope is pending", async () => {
    [params, setParams] = createStore<{ q?: string }>({ q: "kind:Decision" });

    render(() => <SearchPage projectScopePending />);

    await Promise.resolve();
    expect(search).not.toHaveBeenCalled();
  });

  it("removes visible positive project facets before applying hidden project scope", async () => {
    [params, setParams] = createStore<{ q?: string }>({ q: "project:catalog kind:Decision" });

    render(() => <SearchPage project={selectedProject} />);

    await waitFor(() => expect(params.q).toBe("kind:Decision"));
    const projectGroup = Array.from(document.querySelectorAll(".facet-group")).find((element) =>
      within(element as HTMLElement).queryByText("Project"),
    ) as HTMLElement;
    expect(within(projectGroup).queryByRole("button", { name: /catalog/ })).not.toBeInTheDocument();
    expect(search).toHaveBeenLastCalledWith(
      "kind:Decision project_group:/Users/sample/Developer/proj/sba-agentic",
      120,
    );
  });

  it("replaces the history entry when the pinned project normalizes the URL", async () => {
    [params, setParams] = createStore<{ q?: string }>({ q: "project:catalog kind:Decision" });
    render(() => <SearchPage project={selectedProject} />);

    // A pushed entry would trap Back: the previous URL normalizes forward again.
    await waitFor(() => expect(params.q).toBe("kind:Decision"));
    expect(mocks.navigations).toEqual([{ q: "kind:Decision", replace: true }]);

    // A submitted search is still a new history entry.
    fireEvent.input(screen.getByLabelText("Search query"), { target: { value: "kind:Handoff" } });
    fireEvent.click(screen.getByRole("button", { name: "Search" }));
    await waitFor(() => expect(params.q).toBe("kind:Handoff"));
    expect(mocks.navigations.at(-1)).toEqual({ q: "kind:Handoff", replace: false });
  });

  it("settles the pinned-project URL without rewriting other text", async () => {
    // The old re-serializing strip never converged for an unclosed quote and rewrote last:/-x.
    [params, setParams] = createStore<{ q?: string }>({ q: 'last:2H -kind:x "ask history' });
    const setSpy = vi.fn(setParams);
    setParams = setSpy as unknown as SetStoreFunction<{ q?: string }>;

    render(() => <SearchPage project={selectedProject} />);

    await waitFor(() => expect(search).toHaveBeenCalled());
    expect(params.q).toBe('last:2H -kind:x "ask history');
    expect(setSpy).not.toHaveBeenCalled();
  });

  it("keeps a question editable when Ask fails", async () => {
    mocks.askStatus.mockResolvedValue({ lexical: { available: true } });
    mocks.ask.mockRejectedValueOnce(new Error("HTTP 503")).mockResolvedValueOnce({
      answer: "Recovered result",
      citations: [],
    });
    render(() => <SearchPage mode="ask" showModeTabs={false} />);
    const input = await screen.findByPlaceholderText("Ask across the recorded memory…");
    fireEvent.input(input, { target: { value: "What changed?" } });
    fireEvent.click(screen.getByRole("button", { name: "Ask" }));
    expect(await screen.findByRole("alert")).toHaveTextContent(/Ask unavailable/);
    expect(input).toHaveValue("What changed?");
    fireEvent.click(screen.getByRole("button", { name: "Ask" }));
    expect(await screen.findByText("Recovered result")).toBeInTheDocument();
  });

  it("warns that Ask is not scoped by selected project", async () => {
    mocks.askStatus.mockResolvedValue({
      chat: { enabled: true, available: true },
      lexical: { enabled: true, available: true },
    });

    render(() => <SearchPage mode="ask" showModeTabs={false} project={selectedProject} />);

    expect(
      await screen.findByText(
        "Project context is not applied to Ask yet. Ask will search across all recorded memory.",
      ),
    ).toBeInTheDocument();
    expect(
      await screen.findByPlaceholderText("Ask across the recorded memory…"),
    ).toBeInTheDocument();
  });

  it("groups historical intent and suppresses variant tool receipts only in meaningful mode", async () => {
    const event: AgentEvent = {
      id: "intent",
      sessionId: "session",
      source: "manual",
      clientSessionId: "client",
      eventType: "hAndOff",
      text: "Recorded handoff",
      metadata: { contextSummary: "Recorded handoff", nextAction: "Read the evidence" },
      observedAt: "2026-01-01T00:00:00Z",
    };
    [params, setParams] = createStore<{ q?: string }>({ q: "fixture" });
    search.mockResolvedValue({
      query: "fixture",
      local: [
        event,
        {
          ...event,
          id: "receipt",
          eventType: "post_tool_use",
          text: "receipt output",
          metadata: {},
        },
      ],
    });
    render(() => <SearchPage />);
    const group = (await screen.findByRole("heading", { name: "Decisions & handoffs" }))
      .parentElement!;
    expect(within(group).getByText("next: Read the evidence")).toBeVisible();
    expect(within(group).getByRole("button", { name: "Copy citation" })).toBeEnabled();
    expect(screen.queryByText("receipt output")).toBeNull();
  });

  it("keeps file actions independent from the explicit result session link", async () => {
    const path = "/Users/sample/Developer/proj/samples/widget/src/service.ts";
    const event: AgentEvent = {
      id: "evt-read",
      sessionId: "session-read",
      source: "codex",
      clientSessionId: "client-read",
      eventType: "PreToolUse",
      role: "assistant",
      toolName: "Read",
      toolInputJson: JSON.stringify({ file_path: path, offset: 40 }),
      observedAt: "2026-07-29T18:00:00Z",
    };
    [params, setParams] = createStore<{ q?: string }>({ q: "tool:Read" });
    search.mockResolvedValue({
      query: "tool:Read",
      local: [event],
    });
    const selectSession = vi.fn();

    render(() => (
      <CodeNavigationContext.Provider
        value={{
          scopes: () => [
            {
              projectKey: "t3-key",
              root: "/Users/sample/Developer/proj/samples/widget",
            },
          ],
          catalogStatus: () => "ready",
          catalogError: () => null,
          refreshCatalog: () => undefined,
        }}
      >
        <SearchPage onSelectSession={selectSession} />
      </CodeNavigationContext.Provider>
    ));

    const fileButton = await screen.findByRole("button", { name: `Open ${path} in editor` });
    fireEvent.click(fileButton);
    await waitFor(() =>
      expect(mocks.openInEditor).toHaveBeenCalledWith({
        projectKey: "t3-key",
        relativePath: "src/service.ts",
        line: 40,
      }),
    );
    expect(selectSession).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole("link", { name: "View session" }));
    expect(selectSession).toHaveBeenCalledWith("session-read", "evt-read");
  });
});
