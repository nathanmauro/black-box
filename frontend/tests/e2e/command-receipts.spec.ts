import { randomUUID } from "node:crypto";
import { readFile } from "node:fs/promises";
import { expect, test } from "@playwright/test";
import { assertSafeSeedBaseUrl } from "../../src/e2e/seedData";
import type { AgentEvent, SessionTranscriptResponse } from "../../src/lib/api";

test("receipts fetch exact archived JSON only on demand and keep expired tails readable", async ({
  page,
  request,
  context,
}) => {
  const origin = test.info().project.use.baseURL || "http://127.0.0.1:8799";
  assertSafeSeedBaseUrl(origin);
  await context.grantPermissions(["clipboard-read", "clipboard-write"], { origin });
  await page.setViewportSize({ width: 390, height: 844 });
  const clientSessionId = randomUUID();
  const captured = await request.post("/api/events", {
    data: {
      source: "manual",
      clientSessionId,
      cwd: "/tmp/reader-receipt",
      eventType: "AssistantMessage",
      text: "Command receipt reader fixture",
    },
  });
  expect(captured.ok()).toBeTruthy();
  const { sessionId } = (await captured.json()) as { sessionId: string };
  const tail = "Last retained 😀 line\r\n";
  const archived = '{"number":9007199254740993,"output":"prefix\\r\\n😀"}\n';
  const digest = "a".repeat(64);
  const entries: AgentEvent[] = Array.from({ length: 100 }, (_, i) => ({
    id: "command-" + i,
    sessionId,
    source: "manual",
    clientSessionId,
    eventType: "PostToolUse",
    observedAt: new Date(1590000000000 + i).toISOString(),
    toolName: "Bash",
    toolInputJson: JSON.stringify({ command: "echo item-" + i }),
    toolOutputJson: JSON.stringify({ output: tail, exit_code: 0 }),
    metadata: {
      commandReceipt: {
        version: 1,
        outputBytes: 12345,
        truncated: true,
        sha256: digest,
        fullAtCapture: i !== 2,
      },
    },
  }));
  const transcript: SessionTranscriptResponse = {
    sessionId,
    available: true,
    complete: true,
    limit: entries.length,
    count: entries.length,
    events: entries.reverse(),
    nextBefore: null,
  };
  await page.route("**/api/sessions/*/transcript?*", (route) =>
    route.fulfill({ json: transcript }),
  );
  const archiveRequests: string[] = [];
  await page.route("**/api/events/*/command-output", (route) => {
    const id = new URL(route.request().url()).pathname.split("/")[3];
    archiveRequests.push(id);
    return id === "command-0"
      ? route.fulfill({ body: archived, contentType: "application/json" })
      : route.fulfill({ status: 404, body: "" });
  });

  await page.goto("/?view=browse&session=" + sessionId + "&project=");
  await page.getByRole("button", { name: "Commands", exact: true }).click();
  const pane = page.locator(".timeline-pane");
  await pane.focus();
  await page.keyboard.press("End");
  await expect(pane.getByRole("button", { name: "echo item-99", exact: true })).toBeInViewport();
  await page.keyboard.press("Home");
  const first = pane.locator("#command-command-0");
  await first.getByRole("button", { name: "echo item-0", exact: true }).click();
  await expect(first).toContainText("Retained tail 25 bytes · Redacted JSON 12,345 bytes");
  await first.locator("summary").click();
  await expect(first.locator(".command-digest code")).toHaveText(digest);
  await first.getByRole("button", { name: "Copy tail" }).click();
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(tail);
  expect(archiveRequests).toEqual([]);
  const download = page.waitForEvent("download");
  await first.getByRole("button", { name: "Download archived JSON" }).click();
  const saved = await download;
  expect(saved.suggestedFilename()).toBe("command-output.json");
  expect(await readFile((await saved.path())!)).toEqual(Buffer.from(archived));
  await expect(first.getByRole("status")).toContainText("download started");

  const second = pane.locator("#command-command-1");
  await second.getByRole("button", { name: "echo item-1", exact: true }).click();
  await second.getByRole("button", { name: "Download archived JSON" }).click();
  await expect(second.getByRole("status")).toHaveText("Archived JSON is no longer available.");
  await expect(second.getByRole("button", { name: "Copy tail" })).toBeEnabled();
  const third = pane.locator("#command-command-2");
  await third.getByRole("button", { name: "echo item-2", exact: true }).click();
  await expect(third.getByRole("button", { name: "Copy tail" })).toBeEnabled();
  await expect(third.getByRole("button", { name: /archived json/i })).toHaveCount(0);
  expect(archiveRequests).toEqual(["command-0", "command-1"]);
});
