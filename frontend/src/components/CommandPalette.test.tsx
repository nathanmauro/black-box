import { fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { createSignal } from "solid-js";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { getSessions, searchPalette, type PaletteSearchHit } from "../lib/api";
import { setHumanOnly } from "../lib/humanOnly";
import CommandPalette from "./CommandPalette";

const navigate = vi.fn();

vi.mock("@solidjs/router", () => ({
  useNavigate: () => navigate,
}));

vi.mock("../lib/api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../lib/api")>();

  return {
    ...actual,
    getSessions: vi.fn(async () => [
      {
        id: "session-1",
        source: "codex",
        clientSessionId: "client-1",
        title: "Focused session",
        cwd: "/Users/sample/Developer/proj/sba-agentic",
        summary: null,
        startedAt: "2026-07-01T12:00:00Z",
        lastSeenAt: "2026-07-01T12:05:00Z",
        eventCount: 3,
      },
    ]),
    searchPalette: vi.fn(async () => []),
  };
});

beforeEach(() => {
  navigate.mockReset();
  setHumanOnly(false);
  vi.mocked(getSessions).mockClear();
  vi.mocked(searchPalette).mockReset().mockResolvedValue([]);
});

afterEach(() => vi.useRealTimers());

describe("CommandPalette", () => {
  it("keeps commands available after a session request fails", async () => {
    vi.mocked(getSessions).mockRejectedValueOnce(new Error("HTTP 401"));
    render(() => <CommandPalette open onClose={vi.fn()} />);
    expect(await screen.findByText(/Session search unavailable/)).toBeInTheDocument();
    const input = screen.getByRole("textbox");
    fireEvent.input(input, { target: { value: "Browse" } });
    fireEvent.keyDown(input, { key: "Enter" });
    expect(navigate).toHaveBeenCalledWith("/?view=browse");
  });

  it("keeps the palette open when remote results fail", async () => {
    vi.mocked(searchPalette).mockRejectedValueOnce(new Error("HTTP 503"));
    render(() => <CommandPalette open onClose={vi.fn()} />);
    fireEvent.input(screen.getByRole("textbox"), { target: { value: "missing session" } });
    expect(await screen.findByText(/Session search unavailable/)).toBeInTheDocument();
    expect(screen.getByRole("textbox")).toHaveValue("missing session");
  });

  it.each([
    ["Broadcasts", "/broadcasts"],
    ["Graph", "/graph"],
    ["Browse", "/?view=browse"],
    ["Ask", "/?view=ask"],
  ])("opens %s on Enter after filtering an existing selection", (label, path) => {
    const close = vi.fn();
    render(() => <CommandPalette open onClose={close} />);
    const input = screen.getByRole("textbox");
    fireEvent.keyDown(input, { key: "ArrowDown" });
    fireEvent.input(input, { target: { value: label } });
    fireEvent.keyDown(input, { key: "Enter" });
    expect(navigate).toHaveBeenCalledWith(path);
    expect(close).toHaveBeenCalledOnce();
  });

  it("searches remotely once after rapid typing while local commands update immediately", async () => {
    vi.useFakeTimers();
    render(() => <CommandPalette open onClose={vi.fn()} />);
    const input = screen.getByPlaceholderText("Jump to session or filter Stream...");

    fireEvent.input(input, { target: { value: "projects" } });
    expect(screen.getByRole("option", { name: /Projects/ })).toBeInTheDocument();
    expect(searchPalette).not.toHaveBeenCalled();

    for (let length = 1; length <= "performance".length; length += 1) {
      fireEvent.input(input, { target: { value: "performance".slice(0, length) } });
      await vi.advanceTimersByTimeAsync(10);
    }

    expect(searchPalette).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(200);
    expect(searchPalette).toHaveBeenCalledExactlyOnceWith("performance", 8, false);
  });

  it("cancels pending searches on close, short queries, and unmount", async () => {
    vi.useFakeTimers();
    const [open, setOpen] = createSignal(true);
    const view = render(() => <CommandPalette open={open()} onClose={() => setOpen(false)} />);

    fireEvent.input(screen.getByRole("textbox"), { target: { value: "closed" } });
    fireEvent.keyDown(screen.getByRole("textbox"), { key: "Escape" });
    await vi.advanceTimersByTimeAsync(250);
    expect(searchPalette).not.toHaveBeenCalled();

    setOpen(true);
    fireEvent.input(screen.getByRole("textbox"), { target: { value: "cleared" } });
    fireEvent.input(screen.getByRole("textbox"), { target: { value: "c" } });
    await vi.advanceTimersByTimeAsync(250);
    expect(searchPalette).not.toHaveBeenCalled();

    fireEvent.input(screen.getByRole("textbox"), { target: { value: "reopened" } });
    await vi.advanceTimersByTimeAsync(200);
    expect(searchPalette).toHaveBeenCalledExactlyOnceWith("reopened", 8, false);
    fireEvent.input(screen.getByRole("textbox"), { target: { value: "unmounted" } });
    view.unmount();
    await vi.advanceTimersByTimeAsync(250);
    expect(searchPalette).toHaveBeenCalledTimes(1);
  });

  it("hides completed and late results as soon as the query or human mode changes", async () => {
    vi.useFakeTimers();
    const response: PaletteSearchHit[] = [
      {
        id: "stale-event",
        sessionId: "stale-session",
        source: "claude",
        eventType: "Observation",
        label: "An earlier search result",
        observedAt: "2026-07-01T12:00:00Z",
      },
    ];
    let finishLateSearch!: (result: PaletteSearchHit[]) => void;

    vi.mocked(searchPalette)
      .mockResolvedValueOnce(response)
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            finishLateSearch = resolve;
          }),
      );
    render(() => <CommandPalette open onClose={vi.fn()} />);
    const input = screen.getByRole("textbox");

    fireEvent.input(input, { target: { value: "earlier" } });
    await vi.advanceTimersByTimeAsync(200);
    expect(screen.getByRole("option", { name: /An earlier search result/ })).toBeInTheDocument();
    setHumanOnly(true);
    expect(screen.queryByRole("option", { name: /An earlier/ })).not.toBeInTheDocument();
    await vi.advanceTimersByTimeAsync(200);
    expect(searchPalette).toHaveBeenLastCalledWith("earlier", 8, true);
    fireEvent.input(input, { target: { value: "latest" } });
    finishLateSearch(response);
    await vi.advanceTimersByTimeAsync(0);
    expect(screen.queryByRole("option", { name: /An earlier/ })).not.toBeInTheDocument();
    await vi.advanceTimersByTimeAsync(200);
    expect(searchPalette).toHaveBeenLastCalledWith("latest", 8, true);
  });

  it("opens the exact source of a projected event label", async () => {
    vi.mocked(searchPalette).mockResolvedValueOnce([
      {
        id: "event-long",
        sessionId: "session-long",
        source: "codex",
        eventType: "Observation",
        label: "Long event rationale…",
        observedAt: "2026-07-01T12:00:00Z",
      },
    ]);
    render(() => <CommandPalette open onClose={vi.fn()} />);
    fireEvent.input(screen.getByRole("textbox"), { target: { value: "fixture" } });
    fireEvent.click(await screen.findByRole("option", { name: /Long event rationale…/ }));
    expect(navigate).toHaveBeenCalledWith("/?view=browse&session=session-long&event=event-long");
  });

  it("clears fallback event results when the query becomes too short", async () => {
    setHumanOnly(true);
    vi.mocked(searchPalette).mockResolvedValueOnce([
      {
        id: "event-aside",
        sessionId: "session-aside",
        source: "codex",
        eventType: "UserPromptSubmit",
        label: "Unique cleaned human aside",
        observedAt: "2026-07-01T12:00:00Z",
      },
    ]);
    render(() => <CommandPalette open onClose={() => {}} />);
    const input = screen.getByPlaceholderText("Jump to session or filter Stream...");

    fireEvent.input(input, { target: { value: "aside" } });
    await screen.findByRole("option", { name: /Unique cleaned human aside/ });
    fireEvent.input(input, { target: { value: "" } });
    await waitFor(() =>
      expect(
        screen.queryByRole("option", { name: /Unique cleaned human aside/ }),
      ).not.toBeInTheDocument(),
    );
  });

  it("refreshes session picks and fallback search when human mode changes", async () => {
    render(() => <CommandPalette open onClose={() => {}} />);
    await screen.findByRole("option", { name: /Focused session/ });
    fireEvent.input(screen.getByPlaceholderText("Jump to session or filter Stream..."), {
      target: { value: "aside" },
    });
    await waitFor(() => expect(searchPalette).toHaveBeenLastCalledWith("aside", 8, false));
    setHumanOnly(true);
    await waitFor(() =>
      expect(getSessions).toHaveBeenLastCalledWith(120, false, true, { includeSummary: false }),
    );
    await waitFor(() => expect(searchPalette).toHaveBeenLastCalledWith("aside", 8, true));
    expect(screen.queryByRole("option", { name: /Focused session/ })).not.toBeInTheDocument();
    setHumanOnly(false);
    await waitFor(() =>
      expect(getSessions).toHaveBeenLastCalledWith(120, false, false, { includeSummary: false }),
    );
  });

  it("offers Projects as a first-class navigation command", async () => {
    const onClose = vi.fn();

    render(() => <CommandPalette open onClose={onClose} />);

    fireEvent.input(screen.getByPlaceholderText("Jump to session or filter Stream..."), {
      target: { value: "projects" },
    });
    fireEvent.click(await screen.findByRole("option", { name: /Projects/ }));

    expect(navigate).toHaveBeenCalledWith("/projects");
    expect(onClose).toHaveBeenCalled();
  });

  it("offers the Ideas view for an 'open ideas' query", async () => {
    const onClose = vi.fn();

    render(() => <CommandPalette open onClose={onClose} />);

    fireEvent.input(screen.getByPlaceholderText("Jump to session or filter Stream..."), {
      target: { value: "open ideas" },
    });
    fireEvent.click(await screen.findByRole("option", { name: /Ideas.*open ideas/ }));

    expect(navigate).toHaveBeenCalledWith("/ideas");
    expect(onClose).toHaveBeenCalled();
  });

  it("opens session picks in the Activity browse view", async () => {
    const onClose = vi.fn();

    render(() => <CommandPalette open onClose={onClose} />);

    fireEvent.click(await screen.findByRole("option", { name: /Focused session/ }));

    await waitFor(() => expect(navigate).toHaveBeenCalledWith("/?view=browse&session=session-1"));
    expect(onClose).toHaveBeenCalled();
  });

  it("sends free-form queries to the Activity Stream", async () => {
    const onClose = vi.fn();

    render(() => <CommandPalette open onClose={onClose} />);

    fireEvent.input(screen.getByPlaceholderText("Jump to session or filter Stream..."), {
      target: { value: "kind:PostToolUse" },
    });
    fireEvent.click(await screen.findByRole("option", { name: /Filter Stream for/ }));

    expect(navigate).toHaveBeenCalledWith("/?q=kind%3APostToolUse");
    expect(onClose).toHaveBeenCalled();
  });
});
