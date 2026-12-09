import { fireEvent, render, screen, waitFor, within } from "@solidjs/testing-library";
import { describe, expect, it, vi } from "vitest";
import * as api from "../../lib/api";
import type { AgentEvent } from "../../lib/api";
import { EventRenderer, eventHeadline } from "./EventRow";

const navigate = vi.hoisted(() => vi.fn());
vi.mock("@solidjs/router", async (original) => ({
  ...(await original<typeof import("@solidjs/router")>()),
  useNavigate: () => navigate,
}));

const base: AgentEvent = {
  id: "12345678",
  sessionId: "source-session",
  clientSessionId: "source-client",
  source: "manual",
  eventType: "Evidence",
  observedAt: "2026-01-01T00:00:00Z",
};

describe("recorded evidence and projections", () => {
  it("separates provenance and the two directions of evidence", () => {
    const event = {
      ...base,
      text: "Recorded source body",
      metadata: {
        claim: "A measured change",
        sourceRef: "report.txt:14",
        supports: ["event:1234abcd"],
        refutes: ["idea:preserve-case"],
        outputDigest: "sha256:sample",
        notes: "Repeat after warm-up",
      },
    };
    render(() => <EventRenderer event={event} />);
    expect(eventHeadline(event)).toBe("A measured change");
    expect(screen.getByText("report.txt:14")).toBeVisible();
    expect(
      within(screen.getByRole("list", { name: "Supports" })).getByRole("button"),
    ).toHaveTextContent("event:1234abcd");
    expect(
      within(screen.getByRole("list", { name: "Refutes" })).getByRole("button"),
    ).toHaveTextContent("idea:preserve-case");
    expect(screen.getByText("sha256:sample")).toBeVisible();
    expect(screen.getByText("Repeat after warm-up")).toBeVisible();
  });
  it("ignores an earlier reference when a different target is selected", async () => {
    let finish!: (event: AgentEvent) => void;
    const first = "01234567";
    const second = "89abcdef";
    const lookup = vi
      .spyOn(api, "getEvent")
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            finish = resolve;
          }),
      )
      .mockResolvedValueOnce({ ...base, id: second, sessionId: "second-session" });
    try {
      render(() => (
        <EventRenderer
          event={{
            ...base,
            metadata: {
              claim: "Check these records",
              sourceRef: "fixture.txt",
              supports: ["event:" + first],
              refutes: ["event:" + second],
            },
          }}
        />
      ));
      expect(lookup).not.toHaveBeenCalled();
      fireEvent.click(screen.getByRole("button", { name: "Open event:" + first }));
      fireEvent.click(screen.getByRole("button", { name: "Open event:" + second }));
      await waitFor(() => expect(navigate).toHaveBeenCalledTimes(1));
      expect(lookup.mock.calls[0][1]?.aborted).toBe(true);
      expect(new URL(navigate.mock.calls[0][0], "http://localhost").searchParams.get("event")).toBe(
        second,
      );
      finish({ ...base, id: first });
      await Promise.resolve();
      expect(navigate).toHaveBeenCalledTimes(1);
    } finally {
      lookup.mockRestore();
      navigate.mockReset();
    }
  });

  it("retains zero confidence, distinguishes missing confidence and preserves partial legacy text", () => {
    const event = {
      ...base,
      eventType: "Projection",
      text: "Original body",
      metadata: {
        basis: "Historical sample",
        paths: [
          { title: "Measured", description: "Recorded scenario", confidence: 0 },
          { title: "Unrated" },
          null,
          { confidence: 1 },
        ],
      },
    };
    render(() => <EventRenderer event={event} />);
    const paths = screen.getByRole("list", { name: "Possible paths" });
    expect(eventHeadline(event)).toBe("Measured");
    expect(within(paths).getAllByRole("listitem")).toHaveLength(2);
    expect(within(paths).getAllByText(/0%/)).toHaveLength(1);
    expect(screen.getByText("Historical sample")).toBeVisible();
    expect(screen.getByText("Original body")).toBeVisible();
    expect(screen.getByText("Recorded scenario")).toBeVisible();
  });
});
