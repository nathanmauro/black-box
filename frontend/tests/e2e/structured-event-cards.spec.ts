import { randomUUID } from "node:crypto";
import { expect, test } from "@playwright/test";
import { assertSafeSeedBaseUrl } from "../../src/e2e/seedData";

test("Browse preserves explicit zero confidence and displays a handoff once", async ({
  page,
  request,
}) => {
  assertSafeSeedBaseUrl(test.info().project.use.baseURL || "http://127.0.0.1:8799");
  const clientSessionId = randomUUID();

  const capture = async (eventType: string, text: string, metadata: Record<string, unknown>) => {
    const response = await request.post("/api/events", {
      data: {
        source: "manual",
        clientSessionId,
        cwd: "/tmp/card-fixture",
        eventType,
        text,
        metadata,
      },
    });

    expect(response.ok()).toBeTruthy();

    return (await response.json()) as { sessionId: string; eventId: string };
  };

  const absent = await capture("Decision", "Defer the change", {});
  const zero = await capture("Decision", "Retire the estimate", { confidence: 0 });
  const summary = "The old estimate is retired. Review the next estimate tomorrow.";
  const handoff = await capture("Handoff", summary, { contextSummary: summary });

  await page.goto(`/?view=browse&session=${absent.sessionId}&project=`);
  await page.getByRole("checkbox", { name: "Show memory events" }).check();
  const missing = page.locator(`#event-${absent.eventId}`);

  await expect(missing).toBeVisible();
  await expect(missing.getByRole("meter")).toHaveCount(0);
  await expect(page.locator(`#event-${zero.eventId}`).getByRole("meter")).toHaveAttribute(
    "value",
    "0",
  );
  const reader = page.locator(`#event-${handoff.eventId}`);

  await expect(reader.getByText(summary, { exact: true })).toHaveCount(1);
  await expect(reader.getByText(summary, { exact: true })).toBeVisible();
});

test("decision citations lead to exact evidence from Stream search, Recall and Browse", async ({
  page,
  request,
  context,
}) => {
  const origin = test.info().project.use.baseURL || "http://127.0.0.1:8799";
  assertSafeSeedBaseUrl(origin);
  await context.grantPermissions(["clipboard-read", "clipboard-write"], { origin });
  await page.setViewportSize({ width: 390, height: 844 });
  const marker = "citation" + randomUUID().replaceAll("-", "");
  const repo = "/tmp/decision-citation-" + marker;
  const headline = "Retain " + marker;
  const creation = await request.post("/api/decisions", {
    data: {
      source: "manual",
      clientSessionId: marker,
      repo,
      decision: headline,
      rationale: "A stored receipt supports later inspection.",
      alternatives: [
        "Nightly reconciliation: rejected because it delays inspection",
        "Cloud-only storage",
      ],
    },
  });
  expect(creation.ok()).toBeTruthy();
  const stored = (await creation.json()) as { eventId: string; sessionId: string };
  const term = encodeURIComponent("kind:Decision " + marker);
  await page.goto("/?project=&q=" + term);
  const result = page
    .locator(".stream-row-wrap")
    .filter({ has: page.locator('[data-event-id="' + stored.eventId + '"]') });
  await result.getByRole("button", { name: headline, exact: true }).click();
  const link = result.getByRole("link", { name: "Open at this event" });
  const href = await link.getAttribute("href");
  const expectedUrl = new URL(href!, origin);
  expect(expectedUrl.searchParams.get("session")).toBe(stored.sessionId);
  expect(expectedUrl.searchParams.get("event")).toBe(stored.eventId);
  expectedUrl.searchParams.set("project", "");
  const expectedRef =
    "[Black Box decision " + stored.eventId + "] " + headline + "\n" + expectedUrl.href;
  const check = async (card: typeof result) => {
    const rejected = card.getByRole("list", { name: "Rejected alternatives" });
    await expect(rejected.locator("s")).toHaveText([
      "Nightly reconciliation",
      "Cloud-only storage",
    ]);
    await expect(rejected.getByText(/rejected because it delays inspection/)).toHaveCSS(
      "text-decoration-line",
      "none",
    );
    await card.getByRole("button", { name: "Copy citation" }).click();
    await expect(card.getByRole("status")).toHaveText("Citation copied.");
    await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(expectedRef);
  };
  await check(result);
  await page.goto(
    "/recall?project=" + encodeURIComponent(repo) + "&kinds=decision&query=" + marker + "&run=1",
  );
  const recalled = page.getByRole("article", { name: headline });
  await check(recalled);
  await page.goto(
    await page.evaluate(() =>
      navigator.clipboard.readText().then((text) => text.split("\n").at(-1)!),
    ),
  );
  const evidence = page.locator("#event-" + stored.eventId);
  await expect(evidence).toHaveClass(/event-flow-row--target/);
  await check(evidence);
});

test("historical decisions retain rationale, rejection and keyboard citation from search into Browse", async ({
  page,
  request,
  context,
}) => {
  const origin = test.info().project.use.baseURL || "http://127.0.0.1:8799";
  assertSafeSeedBaseUrl(origin);
  await context.grantPermissions(["clipboard-read", "clipboard-write"], { origin });
  const marker = "historical" + randomUUID().replaceAll("-", "");
  const headline = "Keep " + marker;
  const record = await request.post("/api/events", {
    data: {
      source: "manual",
      clientSessionId: marker,
      cwd: "/fixtures/historical-decisions",
      eventType: "decision",
      text: "Archived decision envelope " + marker,
      metadata: {
        decision: headline,
        rationale: "Inspect the recorded output.",
        alternatives: ["Re-run: rejected because the inputs changed."],
      },
    },
  });
  expect(record.ok()).toBeTruthy();
  const { eventId, sessionId } = (await record.json()) as { eventId: string; sessionId: string };
  await page.goto("/search?project=&q=" + marker);
  const landmark = page.getByRole("button", { name: headline, exact: true });
  await expect(landmark).toHaveClass(/stream-row--landmark-decision/);
  await landmark.focus();
  await page.keyboard.press("Enter");
  const result = page.locator(".stream-row-wrap").filter({ has: landmark });
  await expect(result.getByRole("link", { name: "Open at this event" })).toHaveAttribute(
    "href",
    new RegExp(eventId),
  );
  const card = result.locator(".event-card--decision");
  await expect(card.getByText("Inspect the recorded output.")).toBeVisible();
  await expect(card.getByRole("list", { name: "Rejected alternatives" }).locator("s")).toHaveText(
    "Re-run",
  );
  const copy = card.getByRole("button", { name: "Copy citation" });
  await copy.focus();
  await page.keyboard.press("Enter");
  await expect(card.getByRole("status")).toHaveText("Citation copied.");
  const citation = await page.evaluate(() => navigator.clipboard.readText());
  const [title, href] = citation.split("\n");
  expect(title).toBe(`[Black Box decision ${eventId}] ${headline}`);
  const target = new URL(href);
  expect(target.searchParams.get("session")).toBe(sessionId);
  expect(target.searchParams.get("event")).toBe(eventId);
  await page.goto(href);
  const row = page.locator("#event-" + eventId);
  await expect(row).toHaveClass(/event-flow-row--target/);
  await expect(row.getByRole("list", { name: "Rejected alternatives" })).toContainText(
    "the inputs changed.",
  );

  await expect(row.getByText("Inspect the recorded output.")).toBeVisible();
});
