import { randomUUID } from "node:crypto";
import { expect, test } from "@playwright/test";
import type { ProjectSummary } from "../../src/lib/api";

test("Board scopes decisions and writable broadcast review to the selected project", async ({
  page,
  request,
  context,
}) => {
  const repo = "/fixtures/board-" + randomUUID();
  const other = repo + "-other";
  const writes: string[] = [];
  const scopes: string[] = [];
  page.on("request", (req) => {
    const url = new URL(req.url());
    if (url.pathname === "/api/broadcasts" && req.method() === "GET")
      scopes.push(url.searchParams.get("project") || "");
    if (!["GET", "HEAD"].includes(req.method())) writes.push(req.method() + " " + req.url());
  });
  const scopedBoard = "/board?" + new URLSearchParams({ project: repo });
  await page.goto(scopedBoard);
  await expect(page.getByRole("heading", { level: 1, name: "Board" })).toBeVisible();
  await expect(page.getByText("No board items for this project.")).toBeVisible();
  expect(writes).toEqual([]);
  expect(scopes).toEqual([repo, repo, repo]);

  const set = async (project: string, kind: string, key: string, extra = {}) => {
    const response = await request.post("/api/broadcasts", {
      data: { repo: project, key, message: key, kind, ...extra },
    });
    expect(response.ok()).toBeTruthy();
  };
  await set(repo, "hazard", "release-lock", { severity: "blocker" });
  await set(repo, "invariant", "local-storage");
  await set(repo, "tentacle", "review-due", { followUpAt: "2000-01-01" });
  await set(repo, "tentacle", "future-review", { followUpAt: "2099-01-01" });
  await set(other, "hazard", "outside-hazard");
  const capture = async (project: string, decision: string) => {
    const response = await request.post("/api/events", {
      data: {
        source: "manual",
        clientSessionId: randomUUID(),
        cwd: project,
        eventType: "Decision",
        role: "assistant",
        metadata: { decision },
        text: decision,
      },
    });
    expect(response.ok()).toBeTruthy();
    return (await response.json()) as { eventId: string; sessionId: string };
  };
  const target = await capture(repo, "Keep the local index canonical");
  await capture(other, "Outside decision");
  const decisions = page.getByRole("region", { name: "Recent decisions" });
  const citation = decisions.getByRole("link", { name: "Keep the local index canonical" });
  await expect(citation).toBeVisible();
  await expect(citation).toHaveAttribute("href", new RegExp("event=" + target.eventId));
  const base = new URL(page.url()).origin;
  await context.grantPermissions(["clipboard-read", "clipboard-write"], { origin: base });
  await decisions.getByRole("button", { name: "Copy citation" }).click();
  await expect
    .poll(() => page.evaluate(() => navigator.clipboard.readText()))
    .toContain(target.eventId);
  await expect(page.getByRole("region", { name: "Active hazards" })).toContainText("release-lock");
  await expect(page.getByRole("region", { name: "Invariants" })).toContainText("local-storage");
  const due = page.getByRole("region", { name: "Due open loops" });
  await expect(due).toContainText("review-due");
  await expect(page.getByText("outside-hazard")).toHaveCount(0);
  await expect(page.getByText("Outside decision")).toHaveCount(0);
  await expect(page.getByText("future-review")).toHaveCount(0);
  expect(writes).toEqual([]);
  await due.getByRole("button", { name: "Renew" }).click();
  await expect(due.getByText("review-due", { exact: true })).toHaveCount(0);
  await expect(page.getByRole("status").filter({ hasText: "Renewed review-due." })).toBeVisible();
  expect(writes.length).toBe(1);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.reload();
  await expect(citation).toBeVisible();
  expect(
    await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
  ).toBeTruthy();
  const nodes = await page.locator("*").count();
  console.log(`Board mobile: ${nodes} elements`);
  expect(nodes).toBeLessThan(500);

  const projects = await request.get("/api/projects");
  expect(projects.ok()).toBeTruthy();
  const project = ((await projects.json()) as ProjectSummary[]).find(
    (p) => p.canonicalKey === repo,
  );
  if (!project) throw new Error("Synthetic project is missing from the catalog");
  await page.goto("/?view=browse&" + new URLSearchParams({ project: project.projectKey }));
  await page
    .getByRole("navigation", { name: "Utility" })
    .getByRole("link", { name: "Board" })
    .click();
  await expect(page).toHaveURL(base + scopedBoard);
  await expect(citation).toBeVisible();
  await expect(page.getByText("Outside decision")).toHaveCount(0);
});
