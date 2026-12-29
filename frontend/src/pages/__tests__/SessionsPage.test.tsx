import { fireEvent, render, screen, waitFor, within } from "@solidjs/testing-library";
import { createSignal } from "solid-js";
import { beforeEach, describe, expect, it, onTestFinished, vi } from "vitest";
import {
  getEvent,
  getProjectSessions,
  getSession,
  getSessionChildCounts,
  getSessionDag,
  getSessionEvents,
  getSessionLinks,
  getSessionTranscript,
  getSessions,
} from "../../lib/api";
import type {
  AgentEvent,
  AgentSession,
  DagResponse,
  SessionLinksResponse,
  SessionTranscriptParams,
  SessionTranscriptResponse,
} from "../../lib/api";
import { humanOnly, setHumanOnly } from "../../lib/humanOnly";
import { createSessionsResource, sourceFilter } from "../../lib/stores";
import SessionsPage from "../SessionsPage";
import {
  LiveStoreContext,
  type LiveStore,
  type LiveStatus,
  type EventAppended,
} from "../../lib/sse";

const navigate = vi.fn();
let routeReveal: string | undefined;
let routeSessionId: () => string;
let setRouteSessionId: (id: string) => void;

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

const events: AgentEvent[] = [
  {
    id: "evt-tool",
    sessionId: "session-1",
    source: "codex",
    clientSessionId: "client-1",
    eventType: "PostToolUse",
    role: "tool",
    toolName: "Read",
    toolInputJson:
      '{"file_path":"/Users/sample/Developer/proj/sba-agentic/src/hidden-tool-output.ts"}',
    toolOutputJson: '{"ok":true}',
    observedAt: "2026-06-22T20:03:00Z",
  },
  {
    id: "evt-decision",
    sessionId: "session-1",
    source: "codex",
    clientSessionId: "client-1",
    eventType: "Decision",
    role: "assistant",
    text: "Use the calmer session layout",
    metadata: {
      decision: "Use the calmer session layout",
      rationale: "The default view should prioritize reading over tool telemetry.",
      confidence: 0.84,
    },
    observedAt: "2026-06-22T20:02:00Z",
  },
  {
    id: "evt-observation",
    sessionId: "session-1",
    source: "codex",
    clientSessionId: "client-1",
    eventType: "Observation",
    role: "assistant",
    text: "Reader should keep memory cards behind a layer toggle.",
    observedAt: "2026-06-22T20:01:30Z",
  },
  {
    id: "evt-assistant",
    sessionId: "session-1",
    source: "codex",
    clientSessionId: "client-1",
    eventType: "Stop",
    role: "agent",
    text: "I made the reading view calmer.",
    observedAt: "2026-06-22T20:01:00Z",
  },
  {
    id: "evt-user",
    sessionId: "session-1",
    source: "codex",
    clientSessionId: "client-1",
    eventType: "UserPromptSubmit",
    role: "agent",
    text: "Focus the session reader.",
    observedAt: "2026-06-22T20:00:00Z",
  },
];

function transcriptResponse(
  responseEvents: AgentEvent[] = events,
  overrides: Partial<SessionTranscriptResponse> = {},
): SessionTranscriptResponse {
  return {
    sessionId: "session-1",
    available: true,
    complete: true,
    reason: null,
    limit: 50,
    count: responseEvents.length,
    events: responseEvents,
    nextBefore: null,
    ...overrides,
  };
}

const childLinks: SessionLinksResponse = {
  parents: [],
  children: [
    {
      linkId: "link-1",
      parentSessionId: "session-1",
      childSessionId: "child-1",
      linkType: "spawned",
      createdAt: "2026-06-22T20:05:00Z",
      session: { id: "child-1", title: "code-reviewer", source: "claude" },
    },
  ],
};

vi.mock("@solidjs/router", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@solidjs/router")>();

  return {
    ...actual,
    useNavigate: () => navigate,
    useParams: () => ({
      get sessionId() {
        return routeSessionId();
      },
    }),
    useSearchParams: () => [
      {
        get reveal() {
          return routeReveal;
        },
      },
      vi.fn(),
    ],
  };
});

vi.mock("../../lib/stores", () => ({
  createSessionsResource: vi.fn(() => [() => sessions]),
  sourceFilter: {
    key: vi.fn(() => ""),
    matches: vi.fn(<T,>(items: T[]) => items),
  },
}));

vi.mock("../../lib/api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../../lib/api")>();

  return {
    ...actual,
    getSessions: vi.fn(async () => sessions),
    getSession: vi.fn(
      async (id: string) => sessions.find((session) => session.id === id) ?? sessions[0],
    ),
    getEvent: vi.fn(),
    getProjectSessions: vi.fn(async () => [sessions[0]]),
    getSessionEvents: vi.fn(async () => events),
    getSessionTranscript: vi.fn(async () => transcriptResponse()),
    getSessionDag: vi.fn(async () => ({ nodes: [], edges: [] })),
    getSessionLinks: vi.fn(async () => ({ parents: [], children: [] })),
    getSessionChildCounts: vi.fn(async () => ({})),
  };
});

beforeEach(() => {
  localStorage.clear();
  routeReveal = undefined;
  [routeSessionId, setRouteSessionId] = createSignal("session-1");
  setHumanOnly(false);
  navigate.mockReset();
  vi.mocked(createSessionsResource).mockClear();
  vi.mocked(getSessions).mockReset();
  vi.mocked(getSessions).mockResolvedValue(sessions);
  vi.mocked(getSession).mockReset();
  vi.mocked(getSession).mockImplementation(
    async (id: string) => sessions.find((session) => session.id === id) ?? sessions[0],
  );
  vi.mocked(getEvent).mockReset();
  vi.mocked(getProjectSessions).mockReset();
  vi.mocked(getProjectSessions).mockResolvedValue([sessions[0]]);
  vi.mocked(getSessionEvents).mockReset();
  vi.mocked(getSessionEvents).mockResolvedValue(events);
  vi.mocked(getSessionTranscript).mockReset();
  vi.mocked(getSessionTranscript).mockImplementation(async (id: string) =>
    transcriptResponse(events, { sessionId: id }),
  );
  vi.mocked(getSessionDag).mockReset();
  vi.mocked(getSessionDag).mockResolvedValue({ nodes: [], edges: [] });
  vi.mocked(getSessionLinks).mockReset();
  vi.mocked(getSessionLinks).mockResolvedValue({ parents: [], children: [] });
  vi.mocked(getSessionChildCounts).mockReset();
  vi.mocked(getSessionChildCounts).mockResolvedValue({});
  vi.mocked(sourceFilter.key).mockReset();
  vi.mocked(sourceFilter.key).mockReturnValue("");
  vi.mocked(sourceFilter.matches).mockReset();
  vi.mocked(sourceFilter.matches).mockImplementation(
    <T extends { source: string }>(items: T[]) => items,
  );
});

describe("SessionsPage", () => {
  it("keeps a failed project list scoped when the list request fails", async () => {
    vi.mocked(getProjectSessions).mockRejectedValue(new Error("HTTP 503"));
    render(() => (
      <SessionsPage
        project={{
          projectKey: "sba-key",
          canonicalKey: sessions[0].cwd!,
          label: "SBA",
          sessionCount: 2,
          eventCount: 12,
          savedMeldCount: 0,
        }}
      />
    ));
    expect(await screen.findByText(/Session list unavailable/)).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Focused session" })).toBeInTheDocument();
    expect(getSessions).not.toHaveBeenCalled();
  });

  it("keeps the parent visible when the list request fails for subagents", async () => {
    vi.mocked(getSessionChildCounts).mockResolvedValue({ "session-1": 1 });
    vi.mocked(getSessionLinks).mockRejectedValueOnce(new Error("HTTP 503"));
    render(() => <SessionsPage />);
    fireEvent.click(await screen.findByRole("button", { name: "Toggle 1 subagent sessions" }));
    expect(await screen.findByText(/Subagent sessions unavailable/)).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Focused session" })).toBeInTheDocument();
  });

  it("keeps the session view mounted when the list request fails", async () => {
    setRouteSessionId("");
    vi.mocked(getSessions).mockRejectedValue(new Error("HTTP 401"));
    render(() => <SessionsPage />);
    expect(await screen.findByText(/Session list unavailable/)).toBeInTheDocument();
  });

  it("hides retained lineage from another session while its own relationships load", async () => {
    const dag = (id: string): DagResponse => ({
      nodes: [
        { id: `session:${id}`, type: "session", label: id, ref: id },
        { id: `session:${id}-child`, type: "session", label: `${id} child`, ref: `${id}-child` },
      ],
      edges: [{ from: `session:${id}`, to: `session:${id}-child`, type: "spawned" }],
    });
    let finishSecond!: (value: DagResponse) => void;

    vi.mocked(getSessionDag).mockImplementation((id) =>
      id === "session-2"
        ? new Promise((resolve) => {
            finishSecond = resolve;
          })
        : Promise.resolve(dag(id)),
    );
    vi.mocked(getSessionTranscript).mockImplementation(async (id) =>
      transcriptResponse(
        [{ ...events[4], id: `prompt-${id}`, sessionId: id, text: `Reader ${id}` }],
        { sessionId: id },
      ),
    );
    render(() => <SessionsPage />);
    await screen.findByRole("button", { name: "Subagent: session-1 child" });
    setRouteSessionId("session-2");
    await screen.findByRole("heading", { name: "Catalog cleanup" });
    await screen.findByText("Reader session-2");
    expect(screen.queryByRole("navigation", { name: "Agent lineage" })).not.toBeInTheDocument();
    finishSecond(dag("session-2"));
    await screen.findByRole("button", { name: "Current agent: session-2" });
    expect(
      screen.queryByRole("button", { name: "Subagent: session-1 child" }),
    ).not.toBeInTheDocument();
  });

  it.each(["success", "error"])(
    "keeps B pagination independent of A's late %s and finally",
    async (outcome) => {
      let finishA!: (value: SessionTranscriptResponse) => void;
      let failA!: (reason: Error) => void;
      let finishB!: (value: SessionTranscriptResponse) => void;
      const row = (id: string, text: string): AgentEvent => ({
        ...events[4],
        id: text,
        sessionId: id,
        text,
      });

      vi.mocked(getSessionTranscript).mockImplementation(async (id, params = {}) => {
        if (params.before) {
          return new Promise((resolve, reject) => {
            if (id === "session-1") {
              finishA = resolve;
              failA = reject;
            } else {
              finishB = resolve;
            }
          });
        }

        return transcriptResponse([row(id, `Reader ${id}`)], {
          sessionId: id,
          nextBefore: `older-${id}`,
        });
      });
      render(() => <SessionsPage />);
      await screen.findByText("Reader session-1");
      fireEvent.click(screen.getByRole("button", { name: "Load older events" }));
      await waitFor(() => expect(finishA).toBeDefined());
      setRouteSessionId("session-2");
      await screen.findByText("Reader session-2");
      const next = screen.getByRole("button", { name: "Load older events" });

      expect(next).toBeEnabled();
      fireEvent.click(next);
      await waitFor(() => expect(finishB).toBeDefined());

      if (outcome === "success") {
        finishA(transcriptResponse([row("session-1", "Stale A page")]));
      } else {
        failA(new Error("Old A request failed"));
      }

      await Promise.resolve();
      await Promise.resolve();
      expect(screen.getByRole("button", { name: "Loading older…" })).toBeDisabled();
      expect(screen.queryByText("Stale A page")).not.toBeInTheDocument();
      expect(
        screen.queryByText("Older transcript events could not be loaded. Try again."),
      ).not.toBeInTheDocument();
      finishB(transcriptResponse([row("session-2", "Older B page")], { sessionId: "session-2" }));
      await screen.findByText("Older B page");
      expect(
        screen.queryByRole("button", { name: /Load older|Loading older/ }),
      ).not.toBeInTheDocument();
    },
  );

  it("rejects an older request after A to B to A even when its session ID matches again", async () => {
    const pending: ((value: SessionTranscriptResponse) => void)[] = [];

    vi.mocked(getSessionTranscript).mockImplementation(async (id, params = {}) => {
      if (params.before) {
        return new Promise((resolve) => pending.push(resolve));
      }

      return transcriptResponse(
        [{ ...events[4], id: `prompt-${id}`, sessionId: id, text: `Reader ${id}` }],
        { sessionId: id, nextBefore: `older-${id}` },
      );
    });
    render(() => <SessionsPage />);
    await screen.findByText("Reader session-1");
    fireEvent.click(screen.getByRole("button", { name: "Load older events" }));
    await waitFor(() => expect(pending).toHaveLength(1));
    setRouteSessionId("session-2");
    await screen.findByText("Reader session-2");
    setRouteSessionId("session-1");
    await screen.findByText("Reader session-1");
    fireEvent.click(screen.getByRole("button", { name: "Load older events" }));
    await waitFor(() => expect(pending).toHaveLength(2));
    pending[0](
      transcriptResponse([{ ...events[4], id: "obsolete-page", text: "Obsolete first A page" }], {
        nextBefore: null,
      }),
    );
    await Promise.resolve();
    await Promise.resolve();
    expect(screen.queryByText("Obsolete first A page")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Loading older…" })).toBeDisabled();
    pending[1](
      transcriptResponse([{ ...events[4], id: "new-page", text: "Current A page" }], {
        nextBefore: null,
      }),
    );
    await screen.findByText("Current A page");
    expect(
      screen.queryByRole("button", { name: /Load older|Loading older/ }),
    ).not.toBeInTheDocument();
  });

  it.each(["query", "human mode"])("releases paging ownership when %s changes", async (context) => {
    const human = { ...sessions[0], firstHumanTurn: "A human turn" };

    vi.mocked(getSessions).mockResolvedValue([human]);
    vi.mocked(getSession).mockResolvedValue(human);
    let finishOld!: (value: SessionTranscriptResponse) => void;

    vi.mocked(getSessionTranscript).mockImplementation(async (id, params = {}) => {
      if (params.before) {
        return new Promise((resolve) => {
          finishOld = resolve;
        });
      }

      return transcriptResponse([events[4]], { sessionId: id, nextBefore: "more-events" });
    });
    render(() => <SessionsPage />);
    await screen.findByText("Focus the session reader.");
    fireEvent.click(screen.getByRole("button", { name: "Load older events" }));
    await waitFor(() => expect(finishOld).toBeDefined());

    if (context === "query") {
      fireEvent.input(screen.getByRole("searchbox", { name: "Find in session" }), {
        target: { value: "Focus" },
      });
      await waitFor(() =>
        expect(getSessionTranscript).toHaveBeenLastCalledWith(
          "session-1",
          expect.objectContaining({ q: "Focus" }),
        ),
      );
    } else {
      setHumanOnly(true);
      await waitFor(() =>
        expect(getSessionTranscript).toHaveBeenLastCalledWith(
          "session-1",
          expect.objectContaining({ humanOnly: true }),
        ),
      );
    }

    await waitFor(() =>
      expect(screen.getByRole("button", { name: /Load older (events|matches)/ })).toBeEnabled(),
    );
    finishOld(transcriptResponse([{ ...events[4], id: "old-context", text: "Old context page" }]));
    await Promise.resolve();
    await Promise.resolve();
    expect(screen.queryByText("Old context page")).not.toBeInTheDocument();
  });

  it.each(["success", "error"])(
    "preserves a live-refreshed cursor after an older page's late %s",
    async (outcome) => {
      let appended!: (event: EventAppended) => void;
      let finishOlder!: (value: SessionTranscriptResponse) => void;
      let failOlder!: (reason: Error) => void;
      let refreshed = false;
      const live: LiveStore = {
        status: () => "live",
        events: () => [],
        onEventAppended: (callback) => {
          appended = callback;

          return () => {};
        },
        onSessionUpdated: () => () => {},
      };

      vi.mocked(getSessionTranscript).mockImplementation(async (id, params = {}) => {
        if (params.before === "original-cursor") {
          return new Promise((resolve, reject) => {
            finishOlder = resolve;
            failOlder = reject;
          });
        }

        if (params.before === "refreshed-cursor") {
          return transcriptResponse([
            { ...events[4], id: "intervening", text: "Intervening evidence" },
          ]);
        }

        return transcriptResponse(
          [
            {
              ...events[4],
              id: refreshed ? "fresh" : "initial",
              text: refreshed ? "Refreshed first page" : "Original first page",
            },
          ],
          {
            sessionId: id,
            nextBefore: refreshed ? "refreshed-cursor" : "original-cursor",
          },
        );
      });
      render(() => (
        <LiveStoreContext.Provider value={live}>
          <SessionsPage />
        </LiveStoreContext.Provider>
      ));
      await screen.findByText("Original first page");
      fireEvent.click(screen.getByRole("button", { name: "Load older events" }));
      await waitFor(() => expect(finishOlder).toBeDefined());
      refreshed = true;
      appended({
        id: "fresh",
        sessionId: "session-1",
        source: "codex",
        eventType: "UserPromptSubmit",
        observedAt: "2026-10-03T12:00:00Z",
      });
      await screen.findByText("Refreshed first page");

      if (outcome === "success") {
        finishOlder(
          transcriptResponse([{ ...events[4], id: "obsolete", text: "Obsolete older page" }], {
            nextBefore: "skipped-intervening-cursor",
          }),
        );
      } else {
        failOlder(new Error("Old cursor failed"));
      }

      await waitFor(() =>
        expect(screen.queryByRole("button", { name: "Loading older…" })).not.toBeInTheDocument(),
      );
      expect(screen.queryByText("Obsolete older page")).not.toBeInTheDocument();
      expect(
        screen.queryByText("Older transcript events could not be loaded. Try again."),
      ).not.toBeInTheDocument();
      expect(screen.getByText("Refreshed first page")).toBeInTheDocument();
      fireEvent.click(screen.getByRole("button", { name: "Load older events" }));
      await screen.findByText("Intervening evidence");
      expect(getSessionTranscript).toHaveBeenLastCalledWith("session-1", {
        limit: 50,
        before: "refreshed-cursor",
        q: undefined,
        humanOnly: undefined,
      });
    },
  );

  it("reveals an explicitly linked direct session despite incompatible saved Browse filters", async () => {
    routeReveal = "session";
    setHumanOnly(true);
    const human = { ...sessions[1], firstHumanTurn: "An unrelated human aside" };

    vi.mocked(getSessions).mockResolvedValue([human]);
    vi.mocked(sourceFilter.key).mockReturnValue("claude");
    vi.mocked(sourceFilter.matches).mockImplementation(<T extends { source: string }>(items: T[]) =>
      items.filter((item) => item.source === "claude"),
    );
    vi.mocked(getSessionTranscript).mockResolvedValue(transcriptResponse([events[3]]));
    render(() => <SessionsPage />);
    await screen.findByRole("heading", { name: "Focused session" });
    expect(await screen.findByText("I made the reading view calmer.")).toBeInTheDocument();
    expect(getSessionTranscript).toHaveBeenLastCalledWith("session-1", {
      limit: 50,
      q: undefined,
      humanOnly: undefined,
    });
    expect(
      screen.getByText("Showing this linked session in full. Saved Browse filters are unchanged."),
    ).toBeInTheDocument();
    expect(humanOnly()).toBe(true);
    expect(sourceFilter.key()).toBe("claude");
    expect(navigate).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: /An unrelated human aside/ }));
    expect(navigate).toHaveBeenLastCalledWith("/sessions/session-2");
  });

  it("does not show linked session A while requested session B is still loading", async () => {
    routeReveal = "session";
    setHumanOnly(true);
    let resolveSecond!: (value: AgentSession) => void;
    const second = new Promise<AgentSession>((resolve) => {
      resolveSecond = resolve;
    });

    vi.mocked(getSession).mockImplementation((id) =>
      id === "session-2" ? second : Promise.resolve(sessions[0]),
    );
    vi.mocked(getSessionTranscript).mockImplementation(async (id) =>
      transcriptResponse([{ ...events[3], sessionId: id, text: `Reader for ${id}` }], {
        sessionId: id,
      }),
    );
    render(() => <SessionsPage />);
    await screen.findByText("Reader for session-1");
    setRouteSessionId("session-2");
    await screen.findByRole("heading", { name: "Loading linked session…" });
    expect(screen.queryByText("Reader for session-1")).not.toBeInTheDocument();
    resolveSecond(sessions[1]);
    await screen.findByRole("heading", { name: "Catalog cleanup" });
    await screen.findByText("Reader for session-2");
    expect(humanOnly()).toBe(true);
    expect(navigate).not.toHaveBeenCalled();
  });

  it("uses full-reader styling for a revealed prompt while My turns remains on", async () => {
    routeReveal = "session";
    setHumanOnly(true);
    vi.mocked(getSessionTranscript).mockResolvedValue(
      transcriptResponse([{ ...events[4], humanText: "Clean aside" }]),
    );
    render(() => <SessionsPage />);
    await screen.findByText("Focus the session reader.");
    expect(document.querySelector(".conversation-message .human-verbatim")).toBeNull();
    expect(humanOnly()).toBe(true);
  });

  it("does not fall back from a missing explicit source session and permits retry", async () => {
    routeReveal = "session";
    setHumanOnly(true);
    vi.mocked(getSession)
      .mockRejectedValueOnce(new Error("Not found"))
      .mockResolvedValueOnce(sessions[0]);
    vi.mocked(getSessions).mockResolvedValue([
      { ...sessions[1], firstHumanTurn: "Unrelated human" },
    ]);
    render(() => <SessionsPage />);
    await screen.findByRole("heading", { name: "Linked session unavailable" });
    expect(getSessionTranscript).not.toHaveBeenCalled();
    expect(navigate).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "Retry linked session" }));
    await screen.findByRole("heading", { name: "Focused session" });
    expect(humanOnly()).toBe(true);
  });

  it("does not apply a reveal query flag to ordinary embedded Activity selection", async () => {
    routeReveal = "session";
    setHumanOnly(true);
    vi.mocked(getSessions).mockResolvedValue([{ ...sessions[1], firstHumanTurn: "A human aside" }]);
    const selected = vi.fn();

    render(() => (
      <SessionsPage selectedSessionId="session-1" defaultToFirst onSelectSession={selected} />
    ));
    await screen.findByRole("heading", { name: "Catalog cleanup" });
    expect(selected).toHaveBeenCalledWith("session-2");
    expect(
      screen.queryByText(
        "Showing this linked session in full. Saved Browse filters are unchanged.",
      ),
    ).not.toBeInTheDocument();
  });

  it.each(["source", "project"])(
    "does not rewrite a nonhuman request excluded by %s scope",
    async (scope) => {
      setHumanOnly(true);
      const human = { ...sessions[1], firstHumanTurn: "A scoped human aside" };
      const selected = vi.fn();

      vi.mocked(getSessions).mockResolvedValue([human]);
      vi.mocked(getProjectSessions).mockResolvedValue([human]);

      if (scope === "source") {
        vi.mocked(sourceFilter.matches).mockImplementation(
          <T extends { source: string }>(items: T[]) =>
            items.filter((item) => item.source === "claude"),
        );
      }

      render(() => (
        <SessionsPage
          selectedSessionId="session-1"
          defaultToFirst
          onSelectSession={selected}
          project={
            scope === "project"
              ? {
                  projectKey: "catalog",
                  canonicalKey: human.cwd!,
                  label: "Catalog",
                  sessionCount: 1,
                  eventCount: 8,
                  savedMeldCount: 0,
                }
              : undefined
          }
        />
      ));
      await screen.findByRole("heading", { name: "Catalog cleanup" });
      expect(selected).not.toHaveBeenCalled();
    },
  );

  it("says the recorder is empty rather than blaming filters when no session exists", async () => {
    vi.mocked(getSessions).mockResolvedValue([]);
    vi.mocked(getSession).mockRejectedValue(new Error("missing"));

    render(() => <SessionsPage />);

    expect(await screen.findByText("No sessions recorded yet.")).toBeInTheDocument();
    setHumanOnly(true);
    expect(
      await screen.findByText("No sessions with human turns recorded yet."),
    ).toBeInTheDocument();
    setHumanOnly(false);

    fireEvent.input(screen.getByLabelText("Find sessions"), { target: { value: "source:codex" } });
    expect(await screen.findByText("No sessions match the active filters.")).toBeInTheDocument();
  });

  it("describes an empty source-filtered list as filtered results", async () => {
    vi.mocked(getSessions).mockResolvedValue([]);
    vi.mocked(getSession).mockRejectedValue(new Error("missing"));
    vi.mocked(sourceFilter.key).mockReturnValue("claude");
    render(() => <SessionsPage />);
    expect(await screen.findByText("No sessions match the active filters.")).toBeInTheDocument();
    expect(screen.queryByText("No sessions recorded yet.")).not.toBeInTheDocument();
  });

  it("does not replace an unknown direct session with an unrelated human session", async () => {
    setHumanOnly(true);
    vi.mocked(getSession).mockRejectedValue(new Error("Not found"));
    vi.mocked(getSessions).mockResolvedValue([{ ...sessions[1], firstHumanTurn: "A human aside" }]);
    render(() => <SessionsPage selectedSessionId="missing-session" />);
    await waitFor(() => expect(getSessions).toHaveBeenCalled());
    await waitFor(() => expect(getSession).toHaveBeenCalledWith("missing-session"));
    await waitFor(() => expect(document.querySelector(".session-row")).toBeInTheDocument());
    expect(screen.getByRole("heading", { name: "Select a session" })).toBeInTheDocument();
    expect(getSessionTranscript).not.toHaveBeenCalled();
    expect(navigate).not.toHaveBeenCalled();
  });

  it("filters ordinary requested sessions reactively but retains exact evidence in human mode", async () => {
    const human = { ...sessions[1], firstHumanTurn: "A human aside" };

    vi.mocked(getSessions).mockImplementation(async (_limit, _children, humanOnly) =>
      humanOnly ? [human] : [sessions[0], human],
    );
    const [target, setTarget] = createSignal<string | undefined>();

    render(() => (
      <SessionsPage selectedSessionId="session-1" targetEventId={target()} defaultToFirst />
    ));
    await screen.findByRole("heading", { name: "Focused session" });
    setHumanOnly(true);
    await screen.findByRole("heading", { name: "Catalog cleanup" });
    expect(getSessions).toHaveBeenLastCalledWith(120, false, true);
    expect(document.querySelector(".session-list-pane")).not.toHaveTextContent("Focused session");
    setTarget("evt-tool");
    await screen.findByRole("heading", { name: "Focused session" });
    setTarget(undefined);
    await screen.findByRole("heading", { name: "Catalog cleanup" });
    setHumanOnly(false);
    await screen.findByRole("heading", { name: "Focused session" });
    expect(getSessions).toHaveBeenLastCalledWith(120, false, false);
  });

  it("passes human mode to project session retrieval before choosing an ordinary session", async () => {
    const human = { ...sessions[1], cwd: sessions[0].cwd, firstHumanTurn: "A human aside" };

    vi.mocked(getProjectSessions).mockImplementation(async (_key, _limit, humanOnly) =>
      humanOnly ? [human] : [sessions[0], human],
    );
    render(() => (
      <SessionsPage
        project={{
          projectKey: "sba-key",
          canonicalKey: sessions[0].cwd!,
          label: "SBA",
          sessionCount: 2,
          eventCount: 12,
          savedMeldCount: 0,
        }}
        defaultToFirst
      />
    ));
    await screen.findByRole("heading", { name: "Focused session" });
    setHumanOnly(true);
    await screen.findByRole("heading", { name: "Catalog cleanup" });
    expect(getProjectSessions).toHaveBeenLastCalledWith("sba-key", 120, true);
    expect(getSessions).not.toHaveBeenCalled();
  });

  it("offers a compact mobile chooser and details with Escape focus and responsive recovery", async () => {
    let compact = true;
    const listeners = new Set<() => void>();

    vi.stubGlobal("matchMedia", (query: string) => ({
      get matches() {
        return query === "(max-width: 880px)" && compact;
      },
      addEventListener: (_name: string, listener: () => void) => listeners.add(listener),
      removeEventListener: (_name: string, listener: () => void) => listeners.delete(listener),
    }));
    onTestFinished(() => {
      vi.unstubAllGlobals();
    });
    const [selected, setSelected] = createSignal("session-1");

    render(() => <SessionsPage selectedSessionId={selected()} onSelectSession={setSelected} />);
    const heading = await screen.findByRole("heading", { name: "Focused session" });
    const chooser = screen.getByRole("button", { name: /^Sessions / });
    const details = screen.getByRole("button", { name: "Session details" });
    const list = document.getElementById(chooser.getAttribute("aria-controls")!)!;

    expect(chooser).toHaveAttribute("aria-expanded", "false");
    expect(list).not.toBeVisible();
    expect(screen.getByText("A concise summary.")).not.toBeVisible();
    expect(await screen.findByRole("checkbox", { name: "Show memory events" })).toBeVisible();

    fireEvent.click(chooser);
    expect(chooser).toHaveAttribute("aria-expanded", "true");
    await waitFor(() => expect(screen.getByLabelText("Find sessions")).toHaveFocus());
    expect(heading).not.toBeVisible();
    fireEvent.input(screen.getByLabelText("Find sessions"), {
      target: { value: "no matching session" },
    });
    expect(selected()).toBe("session-1");
    fireEvent.keyDown(screen.getByLabelText("Find sessions"), { key: "Escape" });
    expect(chooser).toHaveFocus();
    expect(heading).toBeVisible();
    compact = false;
    listeners.forEach((listener) => listener());
    await waitFor(() => expect(heading).toBeVisible());
    compact = true;
    listeners.forEach((listener) => listener());
    fireEvent.click(chooser);
    fireEvent.input(screen.getByLabelText("Find sessions"), { target: { value: "Catalog" } });
    fireEvent.click(await within(list).findByRole("button", { name: /Catalog cleanup/ }));
    const nextHeading = await screen.findByRole("heading", { name: "Catalog cleanup" });

    await waitFor(() => expect(nextHeading).toHaveFocus());
    expect(list).not.toBeVisible();
    expect(selected()).toBe("session-2");

    fireEvent.click(details);
    expect(details).toHaveAttribute("aria-expanded", "true");

    for (const id of details.getAttribute("aria-controls")!.split(" ")) {
      expect(document.getElementById(id)).toBeVisible();
    }

    fireEvent.keyDown(details, { key: "Escape" });
    expect(details).toHaveFocus();
    expect(details).toHaveAttribute("aria-expanded", "false");
    compact = false;
    listeners.forEach((listener) => listener());
    await waitFor(() => expect(nextHeading).toHaveFocus());
    expect(chooser).not.toBeVisible();
    expect(list).toBeVisible();
    expect(screen.getByText("No summary captured yet.")).toBeVisible();
    screen.getByLabelText("Find sessions").focus();
    compact = true;
    listeners.forEach((listener) => listener());
    await waitFor(() => expect(chooser).toHaveFocus());
    expect(list).not.toBeVisible();
  });

  it("refreshes the open transcript after replay, reconnect and cursor reset", async () => {
    const [status, setStatus] = createSignal<LiveStatus>("live");
    let appended: ((event: EventAppended) => void) | undefined;
    let reset: (() => void) | undefined;
    const live: LiveStore = {
      status,
      events: () => [],
      onEventAppended: (callback) => {
        appended = callback;

        return () => {};
      },
      onSessionUpdated: () => () => {},
      onReset: (callback) => {
        reset = callback;

        return () => {};
      },
    };

    render(() => (
      <LiveStoreContext.Provider value={live}>
        <SessionsPage />
      </LiveStoreContext.Provider>
    ));
    await waitFor(() => expect(getSessionTranscript).toHaveBeenCalled());
    vi.mocked(getSessionTranscript).mockClear();
    appended?.({
      id: "missed",
      sessionId: "session-1",
      source: "codex",
      eventType: "Observation",
      observedAt: "2000-01-01T00:00:00Z",
    });
    await waitFor(() => expect(getSessionTranscript).toHaveBeenCalled());
    vi.mocked(getSessionTranscript).mockClear();
    setStatus("down");
    setStatus("live");
    await waitFor(() => expect(getSessionTranscript).toHaveBeenCalled());
    vi.mocked(getSessionTranscript).mockClear();
    reset?.();
    await waitFor(() => expect(getSessionTranscript).toHaveBeenCalled());
  });

  it("drops removed search baseline and ignores older pages started before reset", async () => {
    let reset: (() => void) | undefined;
    let finishOlder!: (response: SessionTranscriptResponse) => void;
    let removed = false;
    const live: LiveStore = {
      status: () => "live",
      events: () => [],
      onEventAppended: () => () => {},
      onSessionUpdated: () => () => {},
      onReset: (callback) => {
        reset = callback;

        return () => {};
      },
    };

    vi.mocked(getSessionTranscript).mockImplementation(async (id, params = {}) => {
      if (params.before) {
        return new Promise<SessionTranscriptResponse>((resolve) => {
          finishOlder = resolve;
        });
      }

      return transcriptResponse(removed ? [] : events, {
        sessionId: id,
        nextBefore: removed ? null : "older-cursor",
      });
    });
    render(() => (
      <LiveStoreContext.Provider value={live}>
        <SessionsPage />
      </LiveStoreContext.Provider>
    ));
    await screen.findByText("I made the reading view calmer.");
    const search = await screen.findByRole("searchbox", { name: "Find in session" });

    fireEvent.input(search, { target: { value: "reading view" } });
    await waitFor(() =>
      expect(getSessionTranscript).toHaveBeenCalledWith(
        "session-1",
        expect.objectContaining({ q: "reading view" }),
      ),
    );
    fireEvent.click(await screen.findByRole("button", { name: "Load older matches" }));
    await waitFor(() => expect(finishOlder).toBeDefined());
    removed = true;
    reset?.();
    await waitFor(() =>
      expect(screen.queryByText("I made the reading view calmer.")).not.toBeInTheDocument(),
    );
    finishOlder(transcriptResponse(events, { sessionId: "session-1", nextBefore: null }));
    await Promise.resolve();
    await waitFor(() =>
      expect(screen.queryByText("I made the reading view calmer.")).not.toBeInTheDocument(),
    );
  });

  it("leads the session header with the first human turn ahead of the summary", async () => {
    const original = sessions[0];

    sessions[0] = {
      ...original,
      firstHumanTurn: "quick tangent:\nwhat if the stream led with me",
    };
    onTestFinished(() => {
      sessions[0] = original;
    });
    render(() => <SessionsPage />);

    const lead = await waitFor(() => {
      const node = document.querySelector(".detail-first-turn");

      expect(node).not.toBeNull();

      return node as HTMLElement;
    });

    expect(lead.textContent).toContain("First turn");
    expect(lead.textContent).toContain("what if the stream led with me");
    const summary = document.querySelector(".detail-summary") as HTMLElement;

    expect(lead.compareDocumentPosition(summary) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  });

  it("omits the first-turn lead when there is none", async () => {
    render(() => <SessionsPage />);
    await screen.findByRole("heading", { name: "Focused session" });
    expect(document.querySelector(".detail-first-turn")).not.toBeInTheDocument();
  });

  it("discloses the exact first turn without keeping its collapsed tail in labels", async () => {
    const original = sessions[0];
    const text = "First turn evidence. ".repeat(30) + "ORIGINAL_FIRST_TURN_TAIL";

    sessions[0] = { ...original, firstHumanTurn: text };
    onTestFinished(() => {
      sessions[0] = original;
    });
    render(() => <SessionsPage />);
    const expand = await screen.findByRole("button", { name: "Show all" });
    const paragraph = document.querySelector(".detail-first-turn-text")!;

    expect(paragraph.textContent).not.toContain("ORIGINAL_FIRST_TURN_TAIL");
    expect(paragraph.textContent!.length).toBeLessThanOrEqual(281);
    expect(expand).toHaveAttribute("aria-controls", paragraph.id);
    const label = document.querySelector(".session-row--active .session-row-main strong")!;

    expect(label.textContent).not.toContain("ORIGINAL_FIRST_TURN_TAIL");
    expect(label.textContent!.length).toBeLessThanOrEqual(161);
    fireEvent.click(expand);
    expect(paragraph.textContent).toBe(text);
    expect(expand).toHaveAttribute("aria-expanded", "true");
    fireEvent.click(expand);
    expect(paragraph.textContent).not.toContain("ORIGINAL_FIRST_TURN_TAIL");
    expect(expand).toHaveAttribute("aria-expanded", "false");
  });

  it("passes humanOnly to the transcript fetch and refetches when toggled", async () => {
    const humanSession = { ...sessions[0], firstHumanTurn: "Focus the session reader." };

    vi.mocked(getSessions).mockResolvedValue([humanSession]);
    vi.mocked(getSession).mockResolvedValue(humanSession);
    render(() => <SessionsPage />);
    await screen.findByRole("heading", { name: "Focused session" });
    await waitFor(() => expect(getSessionTranscript).toHaveBeenCalled());
    expect(vi.mocked(getSessionTranscript).mock.calls.at(-1)?.[1]?.humanOnly).toBeUndefined();

    vi.mocked(getSessionTranscript).mockClear();
    setHumanOnly(true);
    await waitFor(() =>
      expect(vi.mocked(getSessionTranscript).mock.calls.at(-1)?.[1]).toMatchObject({
        humanOnly: true,
      }),
    );
  });

  it("filters the session rail by text, project, and source facets", async () => {
    render(() => <SessionsPage />);

    const rail = document.querySelector(".session-list-pane") as HTMLElement;

    expect(await within(rail).findByText("Focused session")).toBeInTheDocument();
    expect(within(rail).getByText("Catalog cleanup")).toBeInTheDocument();
    expect(rail.querySelector(".virtual-spacer")).not.toBeInTheDocument();

    fireEvent.input(screen.getByLabelText("Find sessions"), {
      target: { value: "project:catalog" },
    });
    await waitFor(() =>
      expect(within(rail).queryByText("Focused session")).not.toBeInTheDocument(),
    );
    expect(within(rail).getByText("Catalog cleanup")).toBeInTheDocument();

    fireEvent.input(screen.getByLabelText("Find sessions"), {
      target: { value: "source:codex focused" },
    });
    await waitFor(() =>
      expect(within(rail).queryByText("Catalog cleanup")).not.toBeInTheDocument(),
    );
    expect(within(rail).getByText("Focused session")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Clear session filters" }));
    expect(await within(rail).findByText("Catalog cleanup")).toBeInTheDocument();
  });

  it("applies negative source and project facets to the session rail", async () => {
    render(() => <SessionsPage />);

    const rail = document.querySelector(".session-list-pane") as HTMLElement;

    expect(await within(rail).findByText("Focused session")).toBeInTheDocument();
    expect(within(rail).getByText("Catalog cleanup")).toBeInTheDocument();

    fireEvent.input(screen.getByLabelText("Find sessions"), { target: { value: "-source:codex" } });
    await waitFor(() =>
      expect(within(rail).queryByText("Focused session")).not.toBeInTheDocument(),
    );
    expect(within(rail).getByText("Catalog cleanup")).toBeInTheDocument();

    fireEvent.input(screen.getByLabelText("Find sessions"), {
      target: { value: "NOT project:catalog" },
    });
    await waitFor(() =>
      expect(within(rail).queryByText("Catalog cleanup")).not.toBeInTheDocument(),
    );
    expect(within(rail).getByText("Focused session")).toBeInTheDocument();
  });

  it("opens a memory-only session from the empty reader without changing the default", async () => {
    vi.mocked(getSessionTranscript).mockResolvedValue(transcriptResponse([events[1], events[2]]));
    render(() => <SessionsPage selectedSessionId="session-1" />);
    const reveal = await screen.findByRole("button", { name: "Show memory events" });
    const toggle = screen.getByRole("checkbox", { name: "Show memory events" });

    expect(toggle).not.toBeChecked();
    fireEvent.click(reveal);
    expect(toggle).toBeChecked();
    expect(await screen.findByText("Use the calmer session layout")).toBeVisible();
    expect(reveal).not.toBeInTheDocument();
    expect(document.querySelector(".detail-header h1")).toHaveFocus();
  });

  it("renders prompts, agent responses, and tools by default with memory events opt-in", async () => {
    render(() => <SessionsPage />);

    expect(await screen.findByRole("heading", { name: "Focused session" })).toBeInTheDocument();
    await waitFor(() =>
      expect(screen.getAllByText("Focus the session reader.")).not.toHaveLength(0),
    );
    expect(screen.getAllByText("I made the reading view calmer.")).not.toHaveLength(0);

    const promptTurns = document.querySelectorAll(".prompt-turn");

    expect(promptTurns).toHaveLength(1);
    expect(promptTurns[0]).toHaveAttribute("id", "prompt-evt-user");
    expect(
      within(promptTurns[0] as HTMLElement).getAllByText("Focus the session reader."),
    ).not.toHaveLength(0);
    expect(
      within(promptTurns[0] as HTMLElement).getAllByText("I made the reading view calmer."),
    ).not.toHaveLength(0);

    expect(document.querySelector(".outline-pane")).not.toBeInTheDocument();
    expect(document.querySelector(".timeline-pane .virtual-spacer")).not.toBeInTheDocument();
    const conversationOutline = screen.getByRole("navigation", { name: "Conversation outline" });

    expect(conversationOutline).toBeInTheDocument();
    expect(
      within(conversationOutline).getByRole("link", { name: "Turn 1: Focus the session reader." }),
    ).toHaveAttribute("href", "#prompt-evt-user");
    expect(within(promptTurns[0] as HTMLElement).getByText("You")).toBeInTheDocument();
    expect(within(promptTurns[0] as HTMLElement).getByText("Codex")).toBeInTheDocument();
    expect(within(promptTurns[0] as HTMLElement).getByText("agent response")).toBeInTheDocument();

    expect(screen.queryByText("Use the calmer session layout")).not.toBeInTheDocument();
    expect(
      screen.queryByText("Reader should keep memory cards behind a layer toggle."),
    ).not.toBeInTheDocument();
    expect(await screen.findByText(/hidden-tool-output/)).toBeInTheDocument();
    expect(screen.queryByRole("checkbox", { name: "Show tool events" })).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("checkbox", { name: "Show memory events" }));
    expect(await screen.findByText("Use the calmer session layout")).toBeInTheDocument();
    expect(
      screen.getByText("Reader should keep memory cards behind a layer toggle."),
    ).toBeInTheDocument();
    expect(screen.getByText(/hidden-tool-output/)).toBeInTheDocument();
  });

  it.each([
    ["Projection", false],
    ["Projection", true],
    ["Evidence", false],
    ["Evidence", true],
  ] as const)(
    "keeps %s in the memory layer while preserving exact sources (target=%s)",
    async (eventType, exactTarget) => {
      const projection: AgentEvent = {
        ...events[2],
        id: "evt-projection",
        eventType,
        role: "assistant",
        text: "Possibilities: continue locally, or evaluate a shared server.",
        metadata: {
          kind: "projection",
          paths: [
            { title: "Continue locally", confidence: 0.8 },
            { title: "Evaluate a shared server", confidence: 0.2 },
          ],
        },
      };

      vi.mocked(getSessionTranscript).mockResolvedValue(
        transcriptResponse([projection, ...events]),
      );
      render(() => (
        <SessionsPage
          selectedSessionId="session-1"
          targetEventId={exactTarget ? projection.id : undefined}
        />
      ));
      const toggle = await screen.findByRole("checkbox", { name: "Show memory events" });

      expect(toggle).not.toBeChecked();
      const row = () => document.getElementById(`event-${projection.id}`);

      if (exactTarget) {
        expect(row()).toHaveClass("event-flow-row--target");
        expect(within(row()!).getByText(eventType, { exact: true })).toBeInTheDocument();
        expect(within(row()!).queryByText("agent response")).not.toBeInTheDocument();
      } else {
        expect(row()).not.toBeInTheDocument();
        expect(screen.queryByText(projection.text!)).not.toBeInTheDocument();
      }

      expect(screen.getByText("I made the reading view calmer.")).toBeInTheDocument();
      fireEvent.click(toggle);
      expect(toggle).toBeChecked();
      expect(within(row()!).getByText(eventType, { exact: true })).toBeInTheDocument();
      expect(within(row()!).getAllByText(projection.text!)).not.toHaveLength(0);
      expect(within(row()!).queryByText("agent response")).not.toBeInTheDocument();
      expect(within(row()!).getByText("assistant", { exact: true })).toBeInTheDocument();
      fireEvent.click(toggle);

      if (exactTarget) {
        expect(row()).toHaveClass("event-flow-row--target");
      } else {
        expect(row()).not.toBeInTheDocument();
      }
    },
  );

  it("searches message and tool fields, retains complete matching turns, and navigates matches", async () => {
    const searchableEvents: AgentEvent[] = [
      {
        id: "evt-answer-2",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "response_item",
        role: "assistant",
        text: "The second turn stays independent.",
        observedAt: "2026-06-22T20:06:00Z",
      },
      {
        id: "evt-tool-2",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "tool_result",
        role: "tool",
        toolName: "Bash",
        toolInputJson: '{"command":"npm test"}',
        toolOutputJson: '{"output":"42 tests passed"}',
        observedAt: "2026-06-22T20:05:30Z",
      },
      {
        id: "evt-prompt-2",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "response_item",
        role: "user",
        text: "Run the checks.",
        observedAt: "2026-06-22T20:05:00Z",
      },
      {
        id: "evt-answer-1",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "response_item",
        role: "assistant",
        text: "This full answer remains visible for turn context.",
        observedAt: "2026-06-22T20:02:00Z",
      },
      {
        id: "evt-tool-1",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "tool_call",
        role: "tool",
        toolName: "Read",
        toolInputJson: '{"file_path":"frontend/vite.config.ts"}',
        toolOutputJson: '{"content":"defineConfig"}',
        observedAt: "2026-06-22T20:01:30Z",
      },
      {
        id: "evt-prompt-1",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "response_item",
        role: "user",
        text: "Inspect the frontend config.",
        observedAt: "2026-06-22T20:01:00Z",
      },
    ];

    vi.mocked(getSessionTranscript).mockImplementation(
      async (id: string, params: SessionTranscriptParams = {}) => {
        if (params.q === 'read "vite.config"') {
          return transcriptResponse([searchableEvents[4]], { sessionId: id, count: 1 });
        }

        if (params.q === "42 tests passed") {
          return transcriptResponse([searchableEvents[1]], { sessionId: id, count: 1 });
        }

        return transcriptResponse(searchableEvents, { sessionId: id });
      },
    );
    const scrollIntoView = vi.fn();

    Object.defineProperty(HTMLElement.prototype, "scrollIntoView", {
      configurable: true,
      value: scrollIntoView,
    });

    render(() => <SessionsPage />);

    const search = await screen.findByRole("searchbox", { name: "Find in session" });

    await waitFor(() => expect(document.querySelectorAll(".prompt-turn")).toHaveLength(2));
    fireEvent.input(search, { target: { value: 'read "vite.config"' } });

    expect(await screen.findByText("1 matching turn")).toBeInTheDocument();
    expect(getSessionTranscript).toHaveBeenCalledWith("session-1", {
      limit: 50,
      q: 'read "vite.config"',
    });
    expect(document.querySelectorAll(".prompt-turn")).toHaveLength(1);
    expect(screen.getByText("Inspect the frontend config.")).toBeInTheDocument();
    expect(
      screen.getByText("This full answer remains visible for turn context."),
    ).toBeInTheDocument();
    expect(screen.queryByText("Run the checks.")).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Next transcript match" }));
    await waitFor(() =>
      expect(scrollIntoView).toHaveBeenLastCalledWith({ block: "center", behavior: "smooth" }),
    );
    expect(document.getElementById("prompt-evt-prompt-1")).toHaveClass(
      "prompt-turn--search-active",
    );
    expect(screen.getByText("1 of 1 matching turn")).toBeInTheDocument();

    fireEvent.input(search, { target: { value: "42 tests passed" } });
    expect(await screen.findByText("Run the checks.")).toBeInTheDocument();
    expect(screen.getByText("The second turn stays independent.")).toBeInTheDocument();
    expect(screen.queryByText("Inspect the frontend config.")).not.toBeInTheDocument();

    fireEvent.keyDown(search, { key: "Enter" });
    expect(document.getElementById("prompt-evt-prompt-2")).toHaveClass(
      "prompt-turn--search-active",
    );
    fireEvent.keyDown(search, { key: "Escape" });
    expect(search).toHaveValue("");
    expect(await screen.findByText("Inspect the frontend config.")).toBeInTheDocument();
    expect(document.querySelectorAll(".prompt-turn")).toHaveLength(2);
  });

  it("groups event-name variants, preserves repeated responses, and navigates with dock proximity", async () => {
    const variantEvents: AgentEvent[] = [
      {
        id: "evt-blank-stop",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "Stop",
        role: "agent",
        text: "   ",
        observedAt: "2026-06-22T20:06:00Z",
      },
      {
        id: "evt-session-end",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "SessionEnd",
        role: "agent",
        text: "Lifecycle metadata should stay hidden.",
        observedAt: "2026-06-22T20:05:00Z",
      },
      {
        id: "evt-stop-2",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "Stop",
        role: "agent",
        text: "Second captured response.",
        observedAt: "2026-06-22T20:04:00Z",
      },
      {
        id: "evt-response-2",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "response_item",
        role: "assistant",
        text: "Second captured response.",
        observedAt: "2026-06-22T20:03:59Z",
      },
      {
        id: "evt-user-2",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "user_prompt_submit",
        role: "agent",
        text: "Show me the second exchange.",
        observedAt: "2026-06-22T20:03:00Z",
      },
      {
        id: "evt-stop-1",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "Stop",
        role: "agent",
        text: "First captured response.",
        observedAt: "2026-06-22T20:02:00Z",
      },
      {
        id: "evt-user-1-archive",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "response_item",
        role: "user",
        text: "  SHOW me the first   exchange. ",
        observedAt: "2026-06-22T20:01:01Z",
      },
      {
        id: "evt-user-1",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "beforeSubmitPrompt",
        role: "agent",
        text: "Show me the first exchange.",
        observedAt: "2026-06-22T20:01:00Z",
      },
      {
        id: "evt-session-start",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "SessionStart",
        role: "agent",
        text: "Startup metadata should stay hidden.",
        observedAt: "2026-06-22T20:00:00Z",
      },
    ];

    vi.mocked(getSessionTranscript).mockResolvedValue(transcriptResponse(variantEvents));
    const scrollIntoView = vi.fn();

    Object.defineProperty(HTMLElement.prototype, "scrollIntoView", {
      configurable: true,
      value: scrollIntoView,
    });

    render(() => <SessionsPage />);

    await waitFor(() => expect(document.querySelectorAll(".prompt-turn")).toHaveLength(2));
    const turns = document.querySelectorAll(".prompt-turn");

    expect(
      within(turns[0] as HTMLElement).getByText("Show me the first exchange."),
    ).toBeInTheDocument();
    expect(
      within(turns[0] as HTMLElement).queryByText(/SHOW me the first/),
    ).not.toBeInTheDocument();
    expect(
      within(turns[0] as HTMLElement).getByText("First captured response."),
    ).toBeInTheDocument();
    expect(
      within(turns[1] as HTMLElement).getByText("Show me the second exchange."),
    ).toBeInTheDocument();
    expect(within(turns[1] as HTMLElement).getAllByText("Second captured response.")).toHaveLength(
      2,
    );
    expect(screen.queryByText("Lifecycle metadata should stay hidden.")).not.toBeInTheDocument();
    expect(screen.queryByText("Startup metadata should stay hidden.")).not.toBeInTheDocument();

    const outline = screen.getByRole("navigation", { name: "Conversation outline" });
    const first = within(outline).getByRole("link", {
      name: "Turn 1: Show me the first exchange.",
    });
    const second = within(outline).getByRole("link", {
      name: "Turn 2: Show me the second exchange.",
    });

    expect(first).toHaveAttribute("href", "#prompt-evt-user-1");
    expect(second).toHaveAttribute("href", "#prompt-evt-user-2");

    fireEvent.mouseEnter(second);
    const markers = outline.querySelectorAll(".conversation-navigator-item");

    expect(markers[0]).toHaveAttribute("data-distance", "1");
    expect(markers[1]).toHaveAttribute("data-distance", "0");
    expect(markers[1]).toHaveAttribute("data-preview", "true");
    expect(within(outline).getByText("Codex response")).toBeInTheDocument();

    first.focus();
    fireEvent.keyDown(first, { key: "ArrowDown" });
    expect(second).toHaveFocus();
    fireEvent.click(second);
    expect(scrollIntoView).toHaveBeenCalledWith({ block: "start", behavior: "smooth" });
    expect(second).toHaveAttribute("aria-current", "location");
  });

  it("uses a flat session rail scoped to the selected project", async () => {
    render(() => (
      <SessionsPage
        project={{
          projectKey: "sba-key",
          canonicalKey: "/Users/sample/Developer/proj/sba-agentic",
          label: "~/Developer/proj/sba-agentic",
          sessionCount: 1,
          eventCount: 4,
          savedMeldCount: 0,
        }}
        defaultToFirst
      />
    ));

    const rail = document.querySelector(".session-list-pane") as HTMLElement;

    expect(await within(rail).findByText("Focused session")).toBeInTheDocument();
    expect(within(rail).queryByText("Catalog cleanup")).not.toBeInTheDocument();
    expect(rail.querySelector(".session-group")).not.toBeInTheDocument();
    expect(getProjectSessions).toHaveBeenCalledWith("sba-key", 120, false);
    expect(createSessionsResource).not.toHaveBeenCalled();
    expect(getSessions).not.toHaveBeenCalled();
  });

  it("hydrates an exact session that is outside the recent session rail", async () => {
    const oldSession: AgentSession = {
      id: "session-old",
      source: "codex",
      clientSessionId: "client-old",
      title: "Older exact session",
      cwd: "/Users/sample/Developer/proj/sba-agentic",
      summary: "Loaded directly by id.",
      startedAt: "2026-05-01T20:00:00Z",
      lastSeenAt: "2026-05-01T20:10:00Z",
      eventCount: 3,
    };

    vi.mocked(getSessions).mockResolvedValue([sessions[0]]);
    vi.mocked(getSession).mockResolvedValue(oldSession);

    render(() => <SessionsPage selectedSessionId="session-old" defaultToFirst />);

    expect(await screen.findByRole("heading", { name: "Older exact session" })).toBeInTheDocument();
    expect(getSession).toHaveBeenCalledWith("session-old");
    expect(getSessionTranscript).toHaveBeenCalledWith("session-old", { limit: 50, q: undefined });
    expect(getSessionEvents).not.toHaveBeenCalled();
  });

  it("loads older transcript pages by cursor without a client-side event cap", async () => {
    const olderPage: AgentEvent[] = [
      {
        id: "evt-older-response",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "response_item",
        role: "assistant",
        text: "An older response loaded on demand.",
        observedAt: "2026-06-22T19:01:00Z",
      },
      {
        id: "evt-older-prompt",
        sessionId: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        eventType: "response_item",
        role: "user",
        text: "Load the older exchange.",
        observedAt: "2026-06-22T19:00:00Z",
      },
    ];

    vi.mocked(getSessionTranscript).mockImplementation(
      async (id: string, params: SessionTranscriptParams = {}) =>
        params.before
          ? transcriptResponse(olderPage, { sessionId: id, nextBefore: null })
          : transcriptResponse(events, {
              sessionId: id,
              nextBefore: "2026-06-22T20:00:00Z|evt-user",
            }),
    );

    render(() => <SessionsPage />);

    const loadOlder = await screen.findByRole("button", { name: "Load older events" });

    expect(screen.getByText(`${events.length} loaded`)).toBeInTheDocument();
    fireEvent.click(loadOlder);

    expect(await screen.findByText("Load the older exchange.")).toBeInTheDocument();
    expect(screen.getByText("An older response loaded on demand.")).toBeInTheDocument();
    expect(getSessionTranscript).toHaveBeenCalledWith("session-1", {
      limit: 50,
      before: "2026-06-22T20:00:00Z|evt-user",
      q: undefined,
    });
    expect(screen.queryByRole("button", { name: "Load older events" })).not.toBeInTheDocument();
  });

  it("uses recorded events returned with an unavailable transcript without falling back", async () => {
    vi.mocked(getSessionTranscript).mockResolvedValue(
      transcriptResponse(events, {
        available: false,
        complete: false,
        reason: "missing",
      }),
    );

    render(() => <SessionsPage />);

    expect(await screen.findByText("I made the reading view calmer.")).toBeInTheDocument();
    expect(document.querySelector(".session-transcript-status")).toHaveTextContent(
      "Source transcript unavailable; showing recorded events (missing).",
    );
    expect(getSessionEvents).not.toHaveBeenCalled();
  });

  it("degrades to the legacy recorded-event endpoint only when the transcript request fails", async () => {
    vi.mocked(getSessionTranscript).mockRejectedValue(new Error("route unavailable"));
    vi.mocked(getSessionEvents).mockResolvedValue(events);

    render(() => <SessionsPage />);

    expect(await screen.findByText("I made the reading view calmer.")).toBeInTheDocument();
    expect(getSessionEvents).toHaveBeenCalledWith("session-1", 2_000);
    expect(document.querySelector(".session-transcript-status")).toHaveTextContent(
      "Full transcript service could not be reached; showing recorded events.",
    );
  });

  it("clears previous project sessions while the next project is loading", async () => {
    const [project, setProject] = createSignal({
      projectKey: "project-a",
      canonicalKey: "/Users/sample/Developer/proj/sba-agentic",
      label: "~/Developer/proj/sba-agentic",
      sessionCount: 1,
      eventCount: 4,
      savedMeldCount: 0,
    });

    vi.mocked(getProjectSessions).mockImplementation((projectKey: string) => {
      if (projectKey === "project-a") {
        return Promise.resolve([sessions[0]]);
      }

      return new Promise<AgentSession[]>(() => undefined);
    });

    render(() => <SessionsPage project={project()} defaultToFirst />);

    const rail = document.querySelector(".session-list-pane") as HTMLElement;

    expect(await within(rail).findByText("Focused session")).toBeInTheDocument();
    await waitFor(() =>
      expect(getSessionTranscript).toHaveBeenCalledWith("session-1", { limit: 50, q: undefined }),
    );
    vi.mocked(getSessionTranscript).mockClear();

    setProject({
      projectKey: "project-b",
      canonicalKey: "/Users/sample/Developer/proj/catalog",
      label: "~/Developer/proj/catalog",
      sessionCount: 1,
      eventCount: 8,
      savedMeldCount: 0,
    });

    await waitFor(() => expect(getProjectSessions).toHaveBeenCalledWith("project-b", 120, false));
    expect(within(rail).queryByText("Focused session")).not.toBeInTheDocument();
    expect(getSessionTranscript).not.toHaveBeenCalled();
  });

  it("applies source filtering to project-scoped sessions", async () => {
    vi.mocked(getProjectSessions).mockResolvedValue(sessions);
    vi.mocked(sourceFilter.matches).mockImplementation(<T extends { source: string }>(items: T[]) =>
      items.filter((item) => item.source === "codex"),
    );

    render(() => (
      <SessionsPage
        project={{
          projectKey: "sba-key",
          canonicalKey: "/Users/sample/Developer/proj/sba-agentic",
          label: "~/Developer/proj/sba-agentic",
          sessionCount: 2,
          eventCount: 12,
          savedMeldCount: 0,
        }}
        defaultToFirst
      />
    ));

    const rail = document.querySelector(".session-list-pane") as HTMLElement;

    expect(await within(rail).findByText("Focused session")).toBeInTheDocument();
    await waitFor(() => expect(sourceFilter.matches).toHaveBeenCalledWith(sessions));
    expect(within(rail).queryByText("Catalog cleanup")).not.toBeInTheDocument();
  });

  it("falls back from a stale selected session to the first project-scoped session", async () => {
    render(() => (
      <SessionsPage
        selectedSessionId="session-2"
        project={{
          projectKey: "sba-key",
          canonicalKey: "/Users/sample/Developer/proj/sba-agentic",
          label: "~/Developer/proj/sba-agentic",
          sessionCount: 1,
          eventCount: 4,
          savedMeldCount: 0,
        }}
        defaultToFirst
      />
    ));

    expect(await screen.findByRole("heading", { name: "Focused session" })).toBeInTheDocument();
    expect(getProjectSessions).toHaveBeenCalledWith("sba-key", 120, false);
    await waitFor(() =>
      expect(getSessionTranscript).toHaveBeenCalledWith("session-1", { limit: 50, q: undefined }),
    );
    expect(getSessionTranscript).not.toHaveBeenCalledWith("session-2", expect.anything());
  });

  it("reveals and highlights a target event", async () => {
    render(() => <SessionsPage selectedSessionId="session-1" targetEventId="evt-decision" />);

    await screen.findAllByText("Use the calmer session layout");
    const row = document.getElementById("event-evt-decision");

    expect(row).toHaveClass("event-flow-row--target");
    expect(getEvent).not.toHaveBeenCalled();
  });

  it("scrolls to each deep link once across live transcript refreshes", async () => {
    const original = Object.getOwnPropertyDescriptor(HTMLElement.prototype, "scrollIntoView");
    const scrolled: string[] = [];
    Object.defineProperty(HTMLElement.prototype, "scrollIntoView", {
      configurable: true,
      value(this: HTMLElement) {
        scrolled.push(this.id);
      },
    });
    try {
      let appended!: (event: EventAppended) => void;
      const live: LiveStore = {
        status: () => "live",
        events: () => [],
        onEventAppended: (callback) => {
          appended = callback;
          return () => {};
        },
        onSessionUpdated: () => () => {},
      };
      const [target, setTarget] = createSignal("evt-decision");
      render(() => (
        <LiveStoreContext.Provider value={live}>
          <SessionsPage selectedSessionId="session-1" targetEventId={target()} />
        </LiveStoreContext.Provider>
      ));
      await waitFor(() => expect(scrolled).toContain("event-evt-decision"));
      scrolled.length = 0;
      const fresh = { ...events[4], id: "fresh-deep-link", text: "Extra live reading evidence" };
      vi.mocked(getSessionTranscript).mockResolvedValue(transcriptResponse([...events, fresh]));
      appended(fresh);
      await screen.findByText("Extra live reading evidence");
      expect(scrolled).not.toContain("event-evt-decision");
      setTarget("evt-assistant");
      await waitFor(() => expect(scrolled).toContain("event-evt-assistant"));
      setTarget("evt-decision");
      await waitFor(() => expect(scrolled).toContain("event-evt-decision"));
    } finally {
      if (original) Object.defineProperty(HTMLElement.prototype, "scrollIntoView", original);
      else Reflect.deleteProperty(HTMLElement.prototype, "scrollIntoView");
    }
  });

  it("hydrates and highlights an exact target outside the capped session event batch", async () => {
    const olderTarget: AgentEvent = {
      id: "evt-older-decision",
      sessionId: "session-1",
      source: "codex",
      clientSessionId: "client-1",
      eventType: "Decision",
      role: "assistant",
      text: "Keep the exact older decision reachable",
      metadata: { decision: "Keep the exact older decision reachable" },
      observedAt: "2026-05-01T20:00:00Z",
    };

    vi.mocked(getSessionTranscript).mockResolvedValue(
      transcriptResponse(events.filter((event) => event.id !== olderTarget.id)),
    );
    vi.mocked(getEvent).mockResolvedValue(olderTarget);

    render(() => <SessionsPage selectedSessionId="session-1" targetEventId={olderTarget.id} />);

    expect(await screen.findByText("Keep the exact older decision reachable")).toBeInTheDocument();
    expect(document.getElementById(`event-${olderTarget.id}`)).toHaveClass(
      "event-flow-row--target",
    );
    expect(getSessionTranscript).toHaveBeenCalledWith("session-1", { limit: 50, q: undefined });
    expect(getEvent).toHaveBeenCalledOnce();
    expect(getEvent).toHaveBeenCalledWith(olderTarget.id);
  });

  it("keeps an older exact answer before the next prompt and reattaches it after loading its prompt", async () => {
    const shared = { sessionId: "session-1", source: "codex", clientSessionId: "client-1" };
    const earlierPrompt: AgentEvent = {
      ...shared,
      id: "earlier-prompt",
      eventType: "UserPromptSubmit",
      role: "user",
      text: "Explain the earlier task",
      observedAt: "2026-10-03T12:00:00.123456787Z",
    };
    const target: AgentEvent = {
      ...shared,
      id: "previous-answer",
      eventType: "AssistantMessage",
      role: "assistant",
      text: "Answer to the earlier task",
      observedAt: "2026-10-03T12:00:00.123456788Z",
    };
    const prompt: AgentEvent = {
      ...shared,
      id: "next-prompt",
      eventType: "UserPromptSubmit",
      role: "user",
      text: "Start an unrelated next task",
      observedAt: "2026-10-03T12:00:00.123456789Z",
    };
    const replies: AgentEvent[] = Array.from({ length: 49 }, (_, i) => ({
      ...shared,
      id: `next-reply-${i}`,
      eventType: "AssistantMessage",
      role: "assistant",
      text: `Response fragment ${i} for the next task`,
      observedAt: `2026-10-03T12:00:00.${123456790 + i}Z`,
    }));
    const head = [...replies].reverse().concat(prompt);
    const cursor = `${prompt.observedAt}|${prompt.id}`;

    vi.mocked(getSessionTranscript).mockImplementation(async (_id, params = {}) =>
      params.before
        ? transcriptResponse([target, earlierPrompt])
        : transcriptResponse(head, { nextBefore: cursor }),
    );
    vi.mocked(getEvent).mockResolvedValue(target);

    render(() => <SessionsPage selectedSessionId="session-1" targetEventId={target.id} />);

    const answer = await screen.findByText(target.text!);

    expect(answer.closest(".prompt-turn")).toHaveClass("prompt-turn--preamble");
    expect(document.getElementById(`event-${target.id}`)).toHaveClass("event-flow-row--target");
    expect(getEvent).toHaveBeenCalledWith(target.id);
    expect([...document.querySelectorAll(".event-flow-row")].map((row) => row.id)).toEqual([
      `event-${target.id}`,
      `event-${prompt.id}`,
      ...replies.map((reply) => `event-${reply.id}`),
    ]);

    fireEvent.click(screen.getByRole("button", { name: "Load older events" }));
    await screen.findByText(earlierPrompt.text!);
    const turn = screen.getByText(target.text!).closest(".prompt-turn") as HTMLElement;

    expect(turn).not.toHaveClass("prompt-turn--preamble");
    expect(within(turn).getByText(earlierPrompt.text!)).toBeInTheDocument();
    expect(within(turn).queryByText(prompt.text!)).not.toBeInTheDocument();
    expect(screen.getAllByText(target.text!)).toHaveLength(1);
    expect(document.querySelectorAll(".prompt-turn")).toHaveLength(2);
    expect(document.getElementById(`event-${target.id}`)).toHaveClass("event-flow-row--target");
    expect(getSessionTranscript).toHaveBeenLastCalledWith("session-1", {
      limit: 50,
      before: cursor,
      q: undefined,
    });
    expect(screen.queryByRole("button", { name: "Load older events" })).not.toBeInTheDocument();
  });

  it("does not merge an exact target that belongs to another session", async () => {
    vi.mocked(getEvent).mockResolvedValue({
      ...events[1],
      id: "evt-other-session",
      sessionId: "session-2",
      text: "Wrong owning session",
    });

    render(() => <SessionsPage selectedSessionId="session-1" targetEventId="evt-other-session" />);

    await waitFor(() => expect(getEvent).toHaveBeenCalledWith("evt-other-session"));
    expect(screen.queryByText("Wrong owning session")).not.toBeInTheDocument();
    expect(document.getElementById("event-evt-other-session")).not.toBeInTheDocument();
  });

  it("keeps the session rail rendered when the batch child-count request is rejected", async () => {
    vi.mocked(getSessionChildCounts).mockRejectedValue(new Error("request-uri too large"));

    render(() => <SessionsPage />);

    const rail = document.querySelector(".session-list-pane") as HTMLElement;

    expect(await within(rail).findByText("Focused session")).toBeInTheDocument();
    expect(within(rail).getByText("Catalog cleanup")).toBeInTheDocument();
    expect(
      within(rail).queryByRole("button", { name: /subagent sessions/ }),
    ).not.toBeInTheDocument();
  });

  it("renders an expander with the batch child count for parent sessions", async () => {
    vi.mocked(getSessionChildCounts).mockResolvedValue({ "session-1": 2 });

    render(() => <SessionsPage />);

    const rail = document.querySelector(".session-list-pane") as HTMLElement;

    expect(
      await within(rail).findByRole("button", { name: "Toggle 2 subagent sessions" }),
    ).toHaveAttribute("aria-expanded", "false");
    expect(getSessionChildCounts).toHaveBeenCalledWith(["session-1", "session-2"]);
    expect(getSessions).toHaveBeenCalledWith(120, false, false);
    const catalogRow = within(rail)
      .getByText("Catalog cleanup")
      .closest(".session-row-block") as HTMLElement;

    expect(
      within(catalogRow).queryByRole("button", { name: /subagent sessions/ }),
    ).not.toBeInTheDocument();
    expect(getSessionLinks).not.toHaveBeenCalled();
  });

  it("lazy-loads child rows with agent type badges on expand and collapses locally", async () => {
    vi.mocked(getSessionChildCounts).mockResolvedValue({ "session-1": 1 });
    vi.mocked(getSessionLinks).mockResolvedValue(childLinks);

    render(() => <SessionsPage />);

    const rail = document.querySelector(".session-list-pane") as HTMLElement;
    const expander = await within(rail).findByRole("button", {
      name: "Toggle 1 subagent sessions",
    });

    expect(getSessionLinks).not.toHaveBeenCalled();

    fireEvent.click(expander);
    await waitFor(() => expect(getSessionLinks).toHaveBeenCalledWith("session-1"));
    expect(
      await within(rail).findByText("code-reviewer", { selector: ".agent-type-badge" }),
    ).toBeInTheDocument();
    expect(expander).toHaveAttribute("aria-expanded", "true");

    fireEvent.click(
      within(rail).getByText("code-reviewer", { selector: ".session-row--child strong" }),
    );
    expect(navigate).toHaveBeenCalledWith("/sessions/child-1");

    fireEvent.click(expander);
    expect(
      within(rail).queryByText("code-reviewer", { selector: ".agent-type-badge" }),
    ).not.toBeInTheDocument();
  });

  it("shows the compact lineage rail and opens its horizontal relationship map", async () => {
    vi.mocked(getSessionDag).mockResolvedValue({
      nodes: [
        { id: "session:session-1", type: "session", label: "Focused session", ref: "session-1" },
        { id: "session:child-1", type: "session", label: "code-reviewer", ref: "child-1" },
      ],
      edges: [{ from: "session:session-1", to: "session:child-1", type: "spawned" }],
    });

    render(() => <SessionsPage />);

    expect(await screen.findByRole("navigation", { name: "Agent lineage" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Current agent: Focused session" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(screen.getByRole("button", { name: "Subagent: code-reviewer" })).toBeInTheDocument();
    const toggle = screen.getByRole("button", { name: "Expand lineage map" });

    expect(toggle).toHaveAttribute("aria-expanded", "false");
    fireEvent.click(toggle);
    expect(screen.getByRole("region", { name: "Agent lineage map" })).toBeInTheDocument();
    expect(document.querySelector(".dag-stage--lineage")).toBeInTheDocument();
    const lineage = document.querySelector(".session-lineage") as HTMLElement;

    expect(lineage).toBeInTheDocument();
    expect(lineage.querySelector('[data-node-id="session:session-1"]')).toHaveClass(
      "dag-node--current",
    );
    expect(getSessionDag).toHaveBeenCalledWith("session-1");
    expect(document.querySelector(".tendril-header")).not.toBeInTheDocument();
  });

  it("keeps the lineage dock hidden when the DAG has no related agent session", async () => {
    vi.mocked(getSessionDag).mockResolvedValue({
      nodes: [
        { id: "session:session-1", type: "session", label: "Focused session", ref: "session-1" },
      ],
      edges: [],
    });

    render(() => <SessionsPage />);

    await waitFor(() => expect(getSessionDag).toHaveBeenCalledWith("session-1"));
    expect(document.querySelector(".session-lineage")).not.toBeInTheDocument();
  });
});
