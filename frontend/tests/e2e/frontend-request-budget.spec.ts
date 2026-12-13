import { randomUUID } from "node:crypto";
import { expect, test } from "@playwright/test";
import { assertSafeSeedBaseUrl } from "../../src/e2e/seedData";

test("palette coalesces rapid typing and opens the exact captured event", async ({
  page,
  request,
}) => {
  assertSafeSeedBaseUrl(test.info().project.use.baseURL || "http://127.0.0.1:8799");
  const id = randomUUID();
  const text = `performance remote result ${id}`;
  const captured = await request.post("/api/events", {
    data: {
      source: "claude",
      clientSessionId: `request-budget-${id}`,
      cwd: "/tmp/black-box-request-budget",
      eventType: "Observation",
      text,
      metadata: { title: "Request budget fixture" },
    },
  });

  expect(captured.ok()).toBeTruthy();
  const event = (await captured.json()) as { eventId: string; sessionId: string };
  const searches: string[] = [];

  page.on("request", (request) => {
    const url = new URL(request.url());

    if (url.pathname === "/api/search" && url.searchParams.get("limit") === "8") {
      searches.push(url.searchParams.get("q") || "");
    }
  });
  await page.goto("/");
  await page.getByRole("button", { name: "Open command palette" }).click();
  const palette = page.getByRole("dialog", { name: "Command palette" });

  await palette.getByRole("textbox").pressSequentially("performance");
  const result = palette.getByRole("option").filter({ hasText: text });

  await expect(result).toBeVisible();
  expect(searches).toEqual(["performance"]);
  await result.click();
  await expect(page).toHaveURL(new RegExp(`session=${event.sessionId}&event=${event.eventId}`));
  await expect(page.locator(".event-flow-row--target")).toContainText(text);
});

test("project stories fetch on selection and preserve the persisted Timeline view", async ({
  page,
  request,
}) => {
  const projects = (await (await request.get("/api/projects")).json()) as Array<{
    projectKey: string;
    canonicalKey: string;
  }>;
  const project = projects.find((item) => item.canonicalKey === "/tmp/black-box-e2e");

  expect(project).toBeDefined();
  const requests = { timeline: 0, trajectory: 0 };

  page.on("request", (request) => {
    const pathname = new URL(request.url()).pathname;

    if (pathname === `/api/projects/${project!.projectKey}/timeline/page`) {
      requests.timeline += 1;
    }

    if (pathname === `/api/projects/${project!.projectKey}/graph`) {
      requests.trajectory += 1;
    }
  });
  await page.goto(`/projects/${project!.projectKey}`);
  await expect(page.locator('.project-trajectory [data-node-kind="head"]')).toBeVisible();
  expect(requests).toEqual({ timeline: 0, trajectory: 1 });

  await page.getByRole("button", { name: "Timeline", exact: true }).click();
  await expect(page.locator(".project-timeline-row").first()).toBeVisible();
  expect(requests).toEqual({ timeline: 1, trajectory: 1 });

  requests.timeline = 0;
  requests.trajectory = 0;
  await page.reload();
  await expect(page.getByRole("button", { name: "Timeline", exact: true })).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await expect(page.locator(".project-timeline-row").first()).toBeVisible();
  expect(requests).toEqual({ timeline: 1, trajectory: 0 });
});

test("older project timeline blocks stay anchored when a new capture arrives", async ({
  page,
  request,
}) => {
  assertSafeSeedBaseUrl(test.info().project.use.baseURL || "http://127.0.0.1:8799");
  const session = randomUUID();
  const cwd = `/fixtures/timeline-${session}`;
  const projectKey = Buffer.from(cwd).toString("base64url");
  const label = (n: number) => `Timeline block ${String(n).padStart(3, "0")}`;
  async function capture(n: number) {
    const response = await request.post("/api/events", {
      data: {
        source: "codex",
        clientSessionId: session,
        cwd,
        eventType: "Observation",
        role: "assistant",
        text: label(n),
        observedAt: `2021-01-01T00:00:00.${String(n).padStart(9, "0")}Z`,
      },
    });
    expect(response.ok()).toBeTruthy();
    await response.dispose();
  }
  for (let start = 1; start <= 252; start += 8) {
    const group = Array.from({ length: Math.min(8, 253 - start) }, (_, i) => capture(start + i));
    await Promise.all(group);
  }

  const path = `/api/projects/${projectKey}/timeline`;
  const pages: URL[] = [];
  page.on("request", (request) => {
    const url = new URL(request.url());
    if (url.pathname.startsWith(path)) pages.push(url);
  });
  await page.goto(`/projects/${projectKey}`);
  await page.getByRole("button", { name: "Timeline", exact: true }).click();
  const rows = page.locator(".project-timeline-row .event-card-head strong");
  await expect(rows).toHaveCount(250);
  await expect(rows.first()).toHaveText(label(252));
  await expect(rows.last()).toHaveText(label(3));
  expect(pages.map((url) => url.pathname)).toEqual([path + "/page"]);
  expect(pages[0].searchParams.has("before")).toBe(false);

  await capture(253);
  const older = page.getByRole("button", { name: "Load older blocks" });
  await older.click();
  await expect(older).toHaveCount(0);
  expect(await rows.allTextContents()).toEqual(
    Array.from({ length: 252 }, (_, i) => label(252 - i)),
  );
  expect(pages).toHaveLength(2);
  expect(pages[1].searchParams.get("before")).toBeTruthy();

  await page.reload();
  await expect(rows.first()).toHaveText(label(253));
  await expect(page.getByText("253 blocks", { exact: true })).toBeVisible();
});
