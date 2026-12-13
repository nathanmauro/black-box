import { fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import type { JSX } from "solid-js";
import { createStore, type SetStoreFunction } from "solid-js/store";
import { beforeEach, describe, expect, it, vi } from "vitest";
import {
  getBroadcasts,
  getEventFeed,
  getProjects,
  getSessions,
  type EventFeedResponse,
} from "../../lib/api";
import BoardPage from "../BoardPage";

type Params = { project?: string; projectKey?: string };
let params: Params;
let updateParams: SetStoreFunction<Params>;
vi.mock("@solidjs/router", () => ({
  A: (props: { href: string; children: JSX.Element }) => <a href={props.href}>{props.children}</a>,
  useSearchParams: () => [params, (next: Params) => updateParams(next)],
}));
vi.mock("../../lib/api", async (original) => ({
  ...(await original<typeof import("../../lib/api")>()),
  getBroadcasts: vi.fn(),
  getEventFeed: vi.fn(),
  getProjects: vi.fn(),
  getSessions: vi.fn(),
}));
const empty: EventFeedResponse = { items: [], count: 0, limit: 7 };
beforeEach(() => {
  [params, updateParams] = createStore<Params>({});
  vi.mocked(getBroadcasts)
    .mockReset()
    .mockResolvedValue({ broadcasts: [], count: 0, staleAfterHours: 72, asOf: "" });
  vi.mocked(getEventFeed).mockReset().mockResolvedValue(empty);
  vi.mocked(getSessions).mockReset().mockResolvedValue([]);
  vi.mocked(getProjects).mockReset().mockResolvedValue([]);
});

describe("Board", () => {
  it("reserves onboarding for a confirmed empty recorder and a successful bounded read", async () => {
    vi.mocked(getSessions).mockRejectedValueOnce(new Error("Read failed"));
    render(() => <BoardPage />);
    expect(await screen.findByRole("alert")).toHaveTextContent("Read failed");
    expect(screen.queryByText("Start recording")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Retry" }));
    expect(await screen.findByRole("region", { name: "Start recording" })).toBeVisible();
    expect(getSessions).toHaveBeenCalledWith(1, true);
    expect(getEventFeed).toHaveBeenCalledWith({ q: "kind:Decision", limit: 7 });
  });

  it("never falls back to unscoped rows when a project key is missing, changing, or late", async () => {
    updateParams({ projectKey: "missing" });
    render(() => <BoardPage />);
    expect(await screen.findByRole("alert")).toHaveTextContent("outside the current catalog");
    expect(getEventFeed).not.toHaveBeenCalled();
    expect(getBroadcasts).not.toHaveBeenCalled();
    let finishSlow!: (response: EventFeedResponse) => void;
    const slow = new Promise<EventFeedResponse>((resolve) => {
      finishSlow = resolve;
    });
    vi.mocked(getEventFeed).mockImplementationOnce(() => slow);
    updateParams({ projectKey: undefined, project: "/fixtures/older" });
    await waitFor(() => expect(getEventFeed).toHaveBeenCalledTimes(1));
    updateParams({ project: "/fixtures/new" });
    await screen.findByText("No board items for this project.");
    finishSlow({
      ...empty,
      count: 1,
      items: [
        {
          id: "older-id",
          sessionId: "old-session",
          source: "manual",
          clientSessionId: "old",
          eventType: "Decision",
          observedAt: "2020-01-01T00:00:00Z",
          text: "Wrong project",
        },
      ],
    });
    await slow;
    expect(screen.queryByText("Wrong project")).toBeNull();
    expect(getSessions).not.toHaveBeenCalled();
    expect(vi.mocked(getBroadcasts).mock.calls.every(([filter]) => Boolean(filter?.project))).toBe(
      true,
    );
  });
});
