import { createSignal } from "solid-js";
import { fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { AgentEvent } from "../lib/api";
import CommandRow from "./CommandRow";

const tail = "OK🙂\n";
const digest = "a".repeat(64);
const event: AgentEvent = {
  id: "post",
  sessionId: "session",
  source: "manual",
  clientSessionId: "client",
  eventType: "PostToolUse",
  toolName: "Bash",
  toolInputJson: '{"command":"pwd"}',
  toolOutputJson: JSON.stringify({ output: tail, exit_code: 0 }),
  observedAt: "2020-01-01T00:00:00Z",
};

function show(receipt?: Record<string, unknown>, fields: Partial<AgentEvent> = {}) {
  const result = { ...event, ...fields, metadata: receipt ? { commandReceipt: receipt } : {} };

  return render(() => {
    const [expanded, setExpanded] = createSignal(false);

    return (
      <CommandRow
        row={{
          id: "pre",
          source: { ...event, id: "pre" },
          command: "pwd",
          result,
          durationMs: null,
          toolFailure: false,
        }}
        expanded={expanded()}
        onToggle={() => setExpanded((value) => !value)}
      />
    );
  });
}

describe("command output receipts", () => {
  afterEach(() => vi.unstubAllGlobals());
  it("distinguishes the retained UTF-8 bytes from redacted JSON bytes", async () => {
    const fetcher = vi.fn();

    vi.stubGlobal("fetch", fetcher);
    show({ version: 1, outputBytes: 12_345, sha256: digest, truncated: true });
    fireEvent.click(screen.getByRole("button", { name: "pwd" }));
    expect(screen.getByRole("button", { name: "Copy tail" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Copy output" })).not.toBeInTheDocument();
    expect(screen.getByText(/7 bytes/)).toHaveTextContent(/12,345 bytes/);
    expect(screen.queryByRole("button", { name: /archived JSON/i })).not.toBeInTheDocument();
    expect(fetcher).not.toHaveBeenCalled();
  });
  it("loads only the result event archive after explicit activation and keeps an expired row open", async () => {
    const fetcher = vi.fn().mockResolvedValue(new Response(null, { status: 404 }));

    vi.stubGlobal("fetch", fetcher);
    show({ version: 1, outputBytes: 12000, sha256: digest, truncated: true, fullAtCapture: true });
    fireEvent.click(screen.getByRole("button", { name: "pwd" }));
    expect(fetcher).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "Download archived JSON" }));
    await waitFor(() =>
      expect(screen.getByRole("status")).toHaveTextContent(/archive.*no longer available/i),
    );
    expect(fetcher.mock.calls[0][0]).toBe("/api/events/post/command-output");
    expect(screen.getByRole("button", { name: "pwd" })).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByRole("button", { name: "Copy tail" })).toBeEnabled();
  });
  it("offers the transcript's full output for a trimmed result and swaps it in", async () => {
    const preview = "first lines\n…[trimmed 9000 chars; full output in transcript]…\nlast line\n";
    const full = "every line\n".repeat(900);
    const fetcher = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          eventId: "post",
          verified: true,
          source: "transcript",
          toolInputJson: event.toolInputJson,
          toolOutputJson: JSON.stringify({ output: full, exit_code: 0 }),
          metadataJson: "{}",
        }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      ),
    );

    vi.stubGlobal("fetch", fetcher);
    show(undefined, { toolOutputJson: JSON.stringify({ output: preview, exit_code: 0 }) });
    fireEvent.click(screen.getByRole("button", { name: "pwd" }));
    fireEvent.click(screen.getByRole("button", { name: "Load full output" }));
    await waitFor(() =>
      expect(screen.getByLabelText("Output tail")).not.toHaveTextContent("[trimmed"),
    );
    expect(fetcher.mock.calls[0][0]).toBe("/api/events/post/tool-output");
    expect(screen.queryByRole("button", { name: /full output/ })).not.toBeInTheDocument();
  });
  it("describes redactor-limited capture even on a small receipt", () => {
    show({ version: 1, outputBytes: 31, sha256: digest, truncated: false, captureLimited: true });
    fireEvent.click(screen.getByRole("button", { name: "pwd" }));
    expect(screen.getByText(/redactor withheld/i)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Copy captured output" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /archived JSON/i })).not.toBeInTheDocument();
  });
  it("copies text-only sender receipts verbatim", async () => {
    const text = '"12345678901234567890"\r\n';
    const writeText = vi.fn().mockResolvedValue(undefined);

    vi.stubGlobal("navigator", { clipboard: { writeText } });
    show({ version: 1, outputBytes: 3072, truncated: true }, { toolOutputJson: null, text });
    fireEvent.click(screen.getByRole("button", { name: "pwd" }));
    fireEvent.click(screen.getByRole("button", { name: "Copy tail" }));
    expect(writeText).toHaveBeenCalledWith(text);
  });
  it("keeps output available when a new receipt is complete", () => {
    show({ version: 1, outputBytes: 7, truncated: false });
    fireEvent.click(screen.getByRole("button", { name: "pwd" }));
    expect(screen.getByRole("button", { name: "Copy output" })).toBeEnabled();
    expect(screen.queryByText(/retained tail/i)).not.toBeInTheDocument();
  });
  it("retains legacy output copying", () => {
    show();
    fireEvent.click(screen.getByRole("button", { name: "pwd" }));
    expect(screen.getByRole("button", { name: "Copy output" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /archived JSON/i })).not.toBeInTheDocument();
  });
});
