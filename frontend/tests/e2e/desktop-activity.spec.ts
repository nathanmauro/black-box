import { randomUUID } from "node:crypto";
import { expect, test, type Locator } from "@playwright/test";
import { assertSafeSeedBaseUrl } from "../../src/e2e/seedData";
import type { IngestResponse, ProjectSummary } from "../../src/lib/api";

async function completeRows(rows: Locator, container: string) {
  return rows.evaluateAll((elements, selector) => {
    const pane = document.querySelector(selector)!.getBoundingClientRect();

    return elements.filter((element) => {
      const box = element.getBoundingClientRect();

      return (
        box.height > 0 && box.top >= pane.top && box.bottom <= Math.min(pane.bottom, innerHeight)
      );
    }).length;
  }, container);
}

test("desktop event index follows visible reading order and opens a folded event", async ({
  baseURL,
  page,
  request,
}) => {
  assertSafeSeedBaseUrl(baseURL!);
  await page.setViewportSize({ width: 1280, height: 800 });

  const id = randomUUID();
  const cwd = `/tmp/activity-${id}`;
  // Keep this run inside one calendar day, even when the test runs at midnight.
  const start = new Date();

  start.setDate(start.getDate() - 1);
  start.setHours(12, 0, 0, 0);

  async function record(session: number, eventType: string, text: string) {
    const tool = eventType === "PostToolUse";

    start.setSeconds(start.getSeconds() + 1);
    const response = await request.post("/api/events", {
      data: {
        source: "codex",
        clientSessionId: `${id}-${session}`,
        cwd,
        observedAt: start.toISOString(),
        role: tool ? "tool" : eventType === "UserPromptSubmit" ? "user" : "assistant",
        toolName: tool ? "Read" : undefined,
        eventType,
        text,
      },
    });

    expect(response.ok()).toBeTruthy();

    return (await response.json()) as IngestResponse;
  }

  for (let session = 1; session <= 10; session++) {
    await record(session, "Observation", `Other session ${session}`);
  }

  const title = "Check the map cache";
  const prompt = await record(0, "UserPromptSubmit", title);

  for (let n = 0; n < 14; n++) {
    await record(0, "AssistantMessage", `Reading trace ${n}`);
  }

  for (let n = 1; n <= 4; n++) {
    await record(0, "PostToolUse", `Read file ${n}`);
  }

  // This second session arrived later than the tools. Stitching keeps all four with their run.
  await record(1, "Observation", "A separate session");
  const last = await record(0, "Decision", "Keep the previous layer");

  const projects: ProjectSummary[] = await (await request.get("/api/projects")).json();
  const project = projects.find((item) => item.canonicalKey === cwd)!;

  await page.goto(`/?project=${encodeURIComponent(project.projectKey)}`);
  const index = page.getByRole("button", { name: "Jump to loaded event" });

  await expect(page.locator(".stream-fold")).toHaveCount(1);
  await page.evaluate(() => document.fonts.ready);
  expect(await completeRows(page.locator(".stream-row"), ".stream-feed")).toBeGreaterThanOrEqual(
    15,
  );

  await index.focus();
  await index.press("Home");
  await index.press("ArrowRight");
  await index.press("ArrowRight");
  await expect(page.locator(".event-index-tip")).toContainText("Read file 3");
  await index.press("Enter");
  const target = page.getByRole("button", { name: "Read file 3", exact: true });

  await expect(target).toBeFocused();
  await expect(target).toBeInViewport();
  await expect(page.locator(".stream-fold")).toHaveCount(0);
  await page.locator(".stream-session-link").first().click();

  await expect(page.locator(".detail-header h1")).toHaveText(title);
  await expect(page.locator(".session-row")).toHaveCount(11);
  await expect(page.locator(".event-flow-row")).toHaveCount(19);
  expect(await completeRows(page.locator(".session-row"), ".session-rows")).toBeGreaterThanOrEqual(
    9,
  );
  expect(
    await completeRows(page.locator(".event-flow-row"), ".timeline-pane"),
  ).toBeGreaterThanOrEqual(6);

  await index.click({ position: { x: 2, y: 12 } });
  await expect(page.locator(`#event-${prompt.eventId}`)).toBeFocused();
  await page.getByRole("checkbox", { name: "Show memory events" }).check();
  await expect(page.locator(".event-flow-row")).toHaveCount(20);
  await index.press("End");
  await index.press("Enter");
  await expect(page.locator(`#event-${last.eventId}`)).toBeFocused();
  await expect(page.locator(`#event-${last.eventId}`)).toBeInViewport();
  await page.setViewportSize({ width: 390, height: 844 });
  await expect(index).toHaveCount(0);
});
