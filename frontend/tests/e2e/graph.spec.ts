import { expect, test } from "@playwright/test";

const records = Array.from({ length: 10 }, (_, index) => ({
  eventId: `record-${index}`,
  sessionId: `session-${index}`,
  kind: ["decision", "handoff", "observation"][index % 3],
  source: index % 2 ? "codex" : "claude",
  observedAt: "2026-12-11T12:00:00Z",
  repo: index < 7 ? "/one/application" : index < 9 ? "/two/application" : "/three/release",
  headline: `Record ${index} keeps a long explanation of why this choice matters to the project`,
}));

test("project branches stay readable and filter down to exact session links", async ({ page }) => {
  await page.route("**/api/recall?**", (route) =>
    route.fulfill({ json: { items: records, count: records.length, withinHours: 720 } }),
  );
  await page.goto("/graph");
  const links = page.getByRole("link", { name: /in Browse/ });

  await expect(links).toHaveCount(records.length);
  await page.evaluate(() => document.fonts.ready);

  for (const width of [1440, 1041, 768, 390, 320]) {
    await page.setViewportSize({ width, height: 844 });
    const collisions = await page
      .locator(".graph-label--leaf, .graph-hub span")
      .evaluateAll((labels) => {
        const boxes = labels.map((label) => label.getBoundingClientRect());

        return boxes.filter(
          (box, index) =>
            box.width < 1 ||
            box.left < 0 ||
            box.right > innerWidth ||
            boxes
              .slice(index + 1)
              .some(
                (other) =>
                  Math.min(box.right, other.right) > Math.max(box.left, other.left) &&
                  Math.min(box.bottom, other.bottom) > Math.max(box.top, other.top),
              ),
        ).length;
      });

    expect(collisions, `Labels at ${width}px`).toBe(0);
  }

  const decisions = page.getByRole("button", { name: "Decision 4" });

  await decisions.press("Enter");
  await expect(decisions).toHaveAttribute("aria-pressed", "true");
  await expect(links).toHaveCount(4);
  await expect(links.filter({ hasText: "Record 9" })).toHaveAttribute(
    "href",
    "/?view=browse&session=session-9&event=record-9&project=",
  );
  await page.getByRole("button", { name: "All records 10" }).click();
  await expect(links).toHaveCount(records.length);
});

test("the graph distinguishes an outage from an empty recall window", async ({ page }) => {
  let offline = true;

  await page.route("**/api/recall?**", (route) =>
    offline
      ? route.fulfill({ status: 503, json: { error: { message: "Fixture offline" } } })
      : route.fulfill({ json: { items: [], count: 0, withinHours: 720 } }),
  );
  await page.goto("/graph");
  const empty = page.getByRole("heading", { name: "No recalled intent in range" });

  await expect(page.getByRole("alert")).toContainText("Couldn’t load the graph");
  await expect(empty).toHaveCount(0);
  offline = false;
  await page.getByRole("button", { name: "Retry" }).click();
  await expect(empty).toBeVisible();
  await expect(page.getByRole("alert")).toHaveCount(0);
  await expect(page.locator(".workspace-empty svg use")).toHaveAttribute(
    "href",
    "/instruments.svg#graph",
  );
});
