import { fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { AgentEvent } from "../../lib/api";
import EventRow from "./EventRow";

const fullOutput = "line of build output\n".repeat(200);
const preview = `head of output\n…[trimmed 3600 chars; full output in transcript]…\ntail of output`;
const trimmed: AgentEvent = {
  id: "evt-1",
  sessionId: "session",
  source: "claude",
  clientSessionId: "client",
  eventType: "PostToolUse",
  // No presenter: the generic payload view shows the stored preview text itself.
  toolName: null,
  toolInputJson: '{"file_path":"/repo/build.log"}',
  toolOutputJson: JSON.stringify({ file: { content: preview } }),
  observedAt: "2026-11-01T00:00:00Z",
};

const fullJson = JSON.stringify({ file: { content: fullOutput } });

function resultSummary(raw: string) {
  return `Result (${raw.length.toLocaleString("en-US")} chars)`;
}

function respond(status: number, body: unknown) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

describe("trimmed tool output", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("loads the verified full output only when asked and swaps it into the renderer", async () => {
    const fetcher = vi.fn().mockResolvedValue(
      respond(200, {
        eventId: "evt-1",
        verified: true,
        source: "transcript",
        text: null,
        toolInputJson: trimmed.toolInputJson,
        toolOutputJson: fullJson,
        metadataJson: "{}",
      }),
    );
    vi.stubGlobal("fetch", fetcher);

    render(() => <EventRow event={trimmed} />);

    expect(fetcher).not.toHaveBeenCalled();
    expect(document.body.textContent).toContain("[trimmed 3600 chars");
    fireEvent.click(screen.getByRole("button", { name: "Load full output" }));
    // Large payloads render behind a summary that states their length.
    await waitFor(() => expect(document.body.textContent).toContain(resultSummary(fullJson)));
    expect(document.body.textContent).not.toContain("[trimmed 3600 chars");
    expect(fetcher.mock.calls[0][0]).toBe("/api/events/evt-1/tool-output");
    expect(screen.queryByRole("button", { name: /full output/ })).not.toBeInTheDocument();
  });

  it("explains a transcript that no longer holds the output", async () => {
    vi.stubGlobal(
      "fetch",
      vi
        .fn()
        .mockResolvedValue(
          respond(410, { eventId: "evt-1", verified: false, reason: "missing_file" }),
        ),
    );

    render(() => <EventRow event={trimmed} />);
    fireEvent.click(screen.getByRole("button", { name: "Load full output" }));

    await waitFor(() =>
      expect(screen.getByRole("status")).toHaveTextContent(/transcript no longer holds/i),
    );
    expect(screen.getByRole("button", { name: "Load full output" })).toBeDisabled();
  });

  it("offers nothing for untrimmed events", () => {
    render(() => (
      <EventRow
        event={{ ...trimmed, toolOutputJson: JSON.stringify({ file: { content: "ok" } }) }}
      />
    ));

    expect(screen.queryByRole("button", { name: "Load full output" })).not.toBeInTheDocument();
  });
});
