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
