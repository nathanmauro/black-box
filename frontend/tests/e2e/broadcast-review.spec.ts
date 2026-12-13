import { expect, test } from "@playwright/test";

test("review an overdue broadcast and retain its clear outcome in project history", async ({
  page,
  request,
}) => {
  const repo = `/fixtures/review-${crypto.randomUUID()}`;
  const endpoint = "/api/broadcasts";
  for (const key of ["investigation", "prototype"]) {
    const response = await request.post(endpoint, {
      data: {
        repo,
        key,
        message: key,
        kind: "tentacle",
        source: "fixture",
        followUpAt: "2000-01-01",
      },
    });
    expect(response.ok()).toBe(true);
  }
  const recalledKeys = async () => {
    const response = await request.get("/api/recall", { params: { project: repo } });
    expect(response.ok()).toBe(true);
    const recalled = await response.json();
    return recalled.broadcasts.map((row: { key: string }) => row.key);
  };
  expect(await recalledKeys()).toEqual([]);
  await page.goto("/broadcasts?stale=1");
  const project = page.getByRole("region", { name: repo, exact: true });
  const investigation = project.getByRole("group", { name: "Review investigation" });
  await investigation.getByRole("button", { name: "Renew" }).click();
  await expect(investigation).toHaveCount(0);
  expect(await recalledKeys()).toEqual(["investigation"]);
  await project
    .getByRole("group", { name: "Review prototype" })
    .getByRole("button", { name: "Abandon" })
    .click();
  await expect(project).toHaveCount(0);

  await page.getByRole("button", { name: "stale tentacles only" }).click();
  await investigation.getByRole("button", { name: "Resolve" }).focus();
  await page.keyboard.press("d");
  await expect(project).toHaveCount(0);
  expect(await recalledKeys()).toEqual([]);
  await page.getByRole("button", { name: "include cleared" }).click();
  await expect(project.getByText("Cleared · resolved")).toBeVisible();
  await expect(project.getByText("Cleared · abandoned")).toBeVisible();
  await expect(project.getByRole("button")).toHaveCount(0);
  const history = await request.get(endpoint, {
    params: { project: repo, includeCleared: "true" },
  });
  expect(history.ok()).toBe(true);
  const { broadcasts } = await history.json();
  expect(broadcasts.map((row: { clearReason: string }) => row.clearReason).sort()).toEqual([
    "abandoned",
    "resolved",
  ]);
});
