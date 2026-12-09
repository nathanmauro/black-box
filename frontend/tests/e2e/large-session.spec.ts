import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { readFileSync, realpathSync } from "node:fs";
import path from "node:path";
import { expect, test, type Page } from "@playwright/test";
import { assertIsolatedDatabase } from "./runtime-safety";

const total = 16_000;

function seedSession() {
  const db = process.env.SBA_E2E_DB_PATH || "";
  const directory = process.env.SBA_E2E_TEMP_DIR || "";

  assertIsolatedDatabase(db, directory);
  expect(realpathSync(db)).toBe(path.join(realpathSync(directory), path.basename(db)));
  const owner = readFileSync(path.join(directory, ".black-box-saga-e2e-owned"), "utf8").trim();

  expect(owner).toBeTruthy();
  expect(owner).toBe(process.env.SBA_E2E_RUN_TOKEN);
  const id = randomUUID();

  execFileSync("sqlite3", ["-bail", db], {
    input: `
      .timeout 10000
      BEGIN;
      INSERT INTO agent_sessions
        (id, source, client_session_id, title, cwd, started_at, last_seen_at, event_count)
      VALUES ('${id}', 'manual', '${id}', 'Long reader fixture', '/tmp/reader-fixture',
              '2020-01-01T00:00:00Z', '2020-01-01T04:26:40Z', ${total});
      WITH RECURSIVE seq(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM seq WHERE n < ${total})
      INSERT INTO agent_events
        (id, session_id, source, client_session_id, event_type, role, text, tool_name,
         tool_input_json, tool_output_json, metadata_json, observed_at)
      SELECT '${id}-' || printf('%05d', n), '${id}', 'manual', '${id}',
        CASE n%4 WHEN 1 THEN 'UserPromptSubmit' WHEN 3 THEN 'AssistantMessage' ELSE 'PostToolUse' END,
        CASE n%4 WHEN 1 THEN 'user' WHEN 3 THEN 'assistant' ELSE 'tool' END,
        CASE n%4 WHEN 1 THEN 'Prompt number ' || n WHEN 3 THEN 'Answer number ' || n END,
        CASE WHEN n%2=0 THEN 'Bash' END,
        CASE WHEN n%2=0 THEN json_object('command', 'echo command-' || n) END,
        CASE WHEN n%2=0 THEN json_object('output', 'Output number ' || n, 'exit_code', 0) END,
        CASE WHEN n%4=0 THEN json_object('duration_ms', 50*(n%100)) END,
        strftime('%Y-%m-%dT%H:%M:%SZ', '2020-01-01', '+' || n || ' seconds')
      FROM seq;
      COMMIT;
    `.trim(),
  });

  return id;
}

async function metrics(page: Page, position: string) {
  const cdp = await page.context().newCDPSession(page);

  try {
    await cdp.send("HeapProfiler.collectGarbage");
    const { usedSize } = await cdp.send("Runtime.getHeapUsage");
    const nodes = await page.evaluate(() => {
      const walker = document.createTreeWalker(document, NodeFilter.SHOW_ALL);
      let count = 1;

      while (walker.nextNode()) {
        count++;
      }

      return count;
    });

    console.log(
      `Reader ${position}: ${nodes} connected DOM nodes, ${(usedSize / 1048576).toFixed(1)} MiB JS heap`,
    );
    expect(nodes).toBeLessThanOrEqual(3_000);
    expect(usedSize).toBeLessThanOrEqual(80 * 1048576);
  } finally {
    await cdp.detach();
  }
}

async function topRow(page: Page) {
  return page.locator(".timeline-pane").evaluate((pane) => {
    const top = pane.getBoundingClientRect().top;
    const row = [...pane.querySelectorAll(".event-flow-row")].find(
      (el) => el.getBoundingClientRect().bottom > top + 2,
    );

    if (!row) {
      throw new Error("No visible transcript row");
    }

    return { id: row.id, y: row.getBoundingClientRect().top - top };
  });
}

async function expectReadingPosition(page: Page, anchor: { id: string; y: number }) {
  const row = page.locator("#" + anchor.id);

  await expect(row).toBeInViewport();
  await expect
    .poll(() =>
      row.evaluate(
        (element, target) =>
          Math.abs(
            element.getBoundingClientRect().top -
              element.closest(".timeline-pane")!.getBoundingClientRect().top -
              target,
          ),
        anchor.y,
      ),
    )
    .toBeLessThan(5);
}

for (const width of [1440, 390]) {
  test(`16,000 recorded events stay navigable within reader budgets at ${width}px`, async ({
    page,
    request,
  }) => {
    test.setTimeout(150_000);
    await page.setViewportSize({ width, height: 900 });
    const session = seedSession();

    await page.goto(`/?view=browse&session=${session}&project=`);
    const loadOlder = page.getByRole("button", { name: "Load older events" });
    const pane = page.locator(".timeline-pane");

    await expect(loadOlder).toBeVisible();
    await expect(pane.locator(".event-flow-row").first()).toBeVisible();
    await pane.focus();
    await Promise.all([
      pane.evaluate(
        (el) =>
          new Promise<void>((resolve) =>
            el.addEventListener("scrollend", () => resolve(), { once: true }),
          ),
      ),
      page.keyboard.press("PageDown"),
    ]);
    await expect.poll(() => pane.evaluate((el) => el.scrollTop)).toBeGreaterThan(100);
    const anchor = await topRow(page);

    for (let count = 0; await loadOlder.count(); count++) {
      expect(count).toBeLessThan(330);
      const response = page.waitForResponse(
        (r) =>
          r.url().includes(`/api/sessions/${session}/transcript?`) && r.url().includes("before="),
      );

      await loadOlder.click();
      expect((await response).ok()).toBeTruthy();
      await expect(page.getByRole("button", { name: "Loading older…" })).toHaveCount(0);

      if (count === 0) {
        await expect.poll(async () => (await topRow(page)).id).toBe(anchor.id);
        expect(Math.abs((await topRow(page)).y - anchor.y)).toBeLessThan(5);
      }

      if (count === 9) {
        await metrics(page, `${width}px after ten older pages`);
      }
    }

    const outline = page.getByRole("navigation", { name: "Conversation outline" });

    await expect(outline).toContainText("4,000");
    const row = (n: number) => pane.locator(`#event-${session}-${String(n).padStart(5, "0")}`);
    const link = outline.locator("a[tabindex='0']");

    await link.focus();
    await page.keyboard.press("Home");
    await page.keyboard.press("Enter");
    await expect(row(1)).toBeInViewport();
    await metrics(page, `${width}px first of 16,000`);
    await pane.evaluate((el) => (el.scrollTop = el.scrollHeight / 2));
    await expect
      .poll(() => pane.locator(".virtual-reader-row").first().getAttribute("data-index"))
      .toMatch(/^[6-9]\d{3}$/);
    await metrics(page, `${width}px middle`);
    await link.focus();
    await page.keyboard.press("End");
    await page.keyboard.press("Enter");
    await expect(row(15997)).toBeInViewport();
    await pane.focus();
    await page.keyboard.press("End");
    await expect(row(16000)).toBeInViewport();
    const appended = await request.post("/api/events", {
      data: {
        source: "manual",
        clientSessionId: session,
        cwd: "/tmp/reader-fixture",
        eventType: "AssistantMessage",
        role: "assistant",
        text: "A new tail after pagination",
      },
    });

    expect(appended.ok()).toBeTruthy();
    await expect(pane.getByText("A new tail after pagination")).toBeInViewport();
    await expect(outline).toContainText("4,000");
    await metrics(page, `${width}px live tail`);
    const savedTurn = await topRow(page);
    const search = page.locator("#session-transcript-search");

    await search.fill('"Prompt number 8001"');
    await expect(row(8001)).toBeInViewport();
    await page.getByRole("button", { name: "Clear transcript search" }).click();
    await expect(outline).toContainText("4,000");
    await expect(loadOlder).toHaveCount(0);
    await expectReadingPosition(page, savedTurn);
    const modes = page.getByRole("group", { name: "Transcript view" });

    await modes.getByRole("button", { name: "Commands" }).click();
    await expect(pane.locator(".virtual-reader-row").first()).toBeVisible();
    await pane.focus();
    await page.keyboard.press("Home");
    await expect(
      pane.getByRole("button", { name: "echo command-2", exact: true }),
    ).toBeInViewport();
    await pane.focus();
    await page.keyboard.press("End");
    const last = pane.getByRole("button", { name: "echo command-16000", exact: true });

    await expect(last).toBeInViewport();
    await last.click();
    await expect(pane.getByLabel("Output tail")).toHaveText("Output number 16000");
    await expect(page.getByRole("group", { name: "Command timing" })).toContainText(
      "4,000 of 8,000 loaded commands timed",
    );
    const distribution = page.locator(".command-distribution");

    await distribution.locator("summary").click();
    const counts = distribution.getByRole("table").locator("tbody tr td:last-child");

    await expect.poll(() => counts.count()).toBeGreaterThan(1);
    const timed = (await counts.allTextContents()).reduce(
      (total, count) => total + Number(count.replaceAll(",", "")),
      0,
    );

    expect(timed).toBe(4_000);
    await metrics(page, `${width}px 8,000 commands with timing distribution`);
    await modes.getByRole("button", { name: "Turns" }).click();
    await expectReadingPosition(page, savedTurn);
  });
}

for (const width of [1440, 390]) {
  test(`reading away from a deep link survives live appends at ${width}px`, async ({
    page,
    request,
  }) => {
    await page.setViewportSize({ width, height: 900 });
    const session = seedSession();
    const targetId = session + "-15997";

    await page.goto("/?view=browse&session=" + session + "&event=" + targetId + "&project=");
    const pane = page.locator(".timeline-pane");
    const target = pane.locator("#event-" + targetId);

    await expect(target).toBeInViewport();
    const loadOlder = page.getByRole("button", { name: "Load older events" });

    await loadOlder.click();
    await expect(page.getByRole("button", { name: "Loading older…" })).toHaveCount(0);
    const firstTurn = page.getByRole("link", { name: "Turn 1: Prompt number 15901" });

    await firstTurn.focus();
    await page.keyboard.press("Enter");
    const initial = pane.locator("#event-" + session + "-15901");

    await expect(initial).toBeInViewport();
    await expect(target).not.toBeInViewport();
    const anchor = await topRow(page);
    const response = page.waitForResponse((r) =>
      r.url().includes("/api/sessions/" + session + "/transcript?"),
    );
    const append = await request.post("/api/events", {
      data: {
        source: "manual",
        clientSessionId: session,
        cwd: "/tmp/reader-fixture",
        eventType: "AssistantMessage",
        role: "assistant",
        text: "A live update while reading away from a deep link",
      },
    });

    expect(append.ok()).toBeTruthy();
    expect((await response).ok()).toBeTruthy();
    // Let the server response render and the virtualizer finish its scheduled scroll.
    await page.evaluate(
      () =>
        new Promise<void>((done) =>
          requestAnimationFrame(() => requestAnimationFrame(() => done())),
        ),
    );
    await expect.poll(async () => (await topRow(page)).id).toBe(anchor.id);
    expect(Math.abs((await topRow(page)).y - anchor.y)).toBeLessThan(5);
    await expect(initial).toBeInViewport();
  });
}

for (const width of [1440, 390]) {
  test(`searching 8,000 commands preserves the selected match and original reading position at ${width}px`, async ({
    page,
    request,
  }) => {
    test.setTimeout(100_000);
    await page.setViewportSize({ width, height: 900 });
    const session = seedSession();
    const pane = page.locator(".timeline-pane");

    await page.goto("/?view=browse&session=" + session + "&project=");
    const older = page.getByRole("button", { name: "Load older events" });

    await expect(older).toBeVisible();

    for (let pages = 0; await older.count(); pages++) {
      expect(pages).toBeLessThan(330);
      const pageResponse = page.waitForResponse(
        (r) => r.url().includes("/transcript?") && r.url().includes("before="),
      );

      await older.click();
      expect((await pageResponse).ok()).toBeTruthy();
      await expect(page.getByRole("button", { name: "Loading older…" })).toHaveCount(0);
    }

    await page.getByRole("button", { name: "Commands", exact: true }).click();
    await expect(pane.locator(".virtual-reader-list")).toBeVisible();
    await pane.evaluate((el) => el.scrollTo({ top: el.scrollHeight / 2, behavior: "instant" }));
    await expect
      .poll(() => pane.locator(".virtual-reader-row").first().getAttribute("data-index"))
      .toMatch(/^[3-5]\d{3}$/);
    const capture = () =>
      pane.evaluate((el) => {
        const top = el.getBoundingClientRect().top;
        const row = [...el.querySelectorAll(".command-row")].find(
          (r) => r.getBoundingClientRect().bottom > top + 2,
        );

        if (!row) {
          throw new Error("No visible command");
        }

        return { id: row.id, y: row.getBoundingClientRect().top - top };
      });
    const near = await pane.evaluate((el) => {
      const top = el.getBoundingClientRect().top;
      const row = [...el.querySelectorAll(".command-row")].find(
        (r) => r.getBoundingClientRect().top > top + 30,
      );

      if (!row) {
        throw new Error("No command below the reading line");
      }

      return row.id;
    });
    const label = pane.locator("#" + near + " .command-label");

    await label.click();
    await expect(label).toHaveAttribute("aria-expanded", "true");
    const anchor = await capture();
    const live = page.waitForResponse((r) =>
      r.url().includes("/api/sessions/" + session + "/transcript?"),
    );
    const incoming = await request.post("/api/events", {
      data: {
        source: "manual",
        clientSessionId: session,
        cwd: "/tmp/reader-fixture",
        eventType: "AssistantMessage",
        role: "assistant",
        text: "New evidence while inspecting command output",
      },
    });

    expect(incoming.ok()).toBeTruthy();
    expect((await live).ok()).toBeTruthy();
    await page.evaluate(
      () =>
        new Promise<void>((done) =>
          requestAnimationFrame(() => requestAnimationFrame(() => done())),
        ),
    );
    await expect(label).toHaveAttribute("aria-expanded", "true");
    const find = page.getByRole("searchbox", { name: "Find in session" });

    await find.fill('"Output number 2480"');
    await expect(pane.locator(".command-row")).toHaveCount(1);
    const hit = pane.locator(".command-row");

    await expect(hit).toContainText("echo command-2480");
    await find.press("Enter");
    const status = page.locator("output[for='session-transcript-search']");

    await expect(status).toHaveText("1 of 1 matching command");
    await expect(hit).toHaveAttribute("aria-current", "true");
    await find.fill('"command-16"');
    await expect(status).toHaveText(/^\d+ matching commands$/);
    const matchCount = Number.parseInt((await status.textContent()) || "", 10);

    expect(matchCount).toBeGreaterThan(20);
    const current = pane.locator('.command-row[aria-current="true"]');

    await find.press("Enter");
    await expect(status).toHaveText(`1 of ${matchCount} matching commands`);
    await expect(current).toBeInViewport();
    const first = await current.evaluate((element) => element.id);

    await find.press("Shift+Enter");
    await expect(status).toHaveText(`${matchCount} of ${matchCount} matching commands`);
    await expect(current).toBeInViewport();
    expect(await current.getAttribute("id")).not.toBe(first);
    await find.press("Enter");
    await expect(current).toHaveAttribute("id", first);
    await find.press("Escape");
    await expect(pane.locator(".virtual-reader-list")).toBeVisible();
    await expect.poll(async () => (await capture()).id).toBe(anchor.id);
    expect(Math.abs((await capture()).y - anchor.y)).toBeLessThan(5);
    await expect(label).toHaveAttribute("aria-expanded", "true");
    await metrics(page, width + "px restored command reading position");
  });
}

for (const width of [1440, 390]) {
  test(`backdated commands join loaded history without moving the active reader at ${width}px`, async ({
    page,
    request,
  }) => {
    await page.setViewportSize({ width, height: 900 });
    const session = seedSession();
    const pane = page.locator(".timeline-pane");
    const cdp = await page.context().newCDPSession(page);
    await cdp.send("Network.enable");
    const frames: string[] = [];
    cdp.on("Network.eventSourceMessageReceived", (frame) => {
      if (frame.eventName === "event.appended") {
        const payload = JSON.parse(frame.data) as { id: string };
        frames.push(payload.id);
      }
    });
    await page.goto("/?view=browse&session=" + session + "&project=");
    const older = page.getByRole("button", { name: "Load older events" });
    async function loadPage() {
      const response = page.waitForResponse(
        (r) =>
          r.url().includes("/api/sessions/" + session + "/transcript?") &&
          r.url().includes("before="),
      );
      await older.click();
      expect((await response).ok()).toBeTruthy();
      await expect(page.getByRole("button", { name: "Loading older…" })).toHaveCount(0);
    }
    await loadPage();
    await loadPage();
    await page.getByRole("button", { name: "Commands", exact: true }).click();
    const timing = page.getByRole("group", { name: "Command timing" });
    await expect(timing).toContainText("of 175 loaded commands");
    await pane.evaluate((el) => el.scrollTo({ top: el.scrollHeight / 2, behavior: "instant" }));
    const capture = () =>
      pane.evaluate((el) => {
        const top = el.getBoundingClientRect().top;
        const row = [...el.querySelectorAll(".command-row")].find(
          (r) => r.getBoundingClientRect().bottom > top + 2,
        );
        if (!row) throw new Error("Missing visible command");
        return { id: row.id, y: row.getBoundingClientRect().top - top };
      });
    const pickVisible = () =>
      pane.evaluate((el) => {
        const box = el.getBoundingClientRect();
        return [...el.querySelectorAll(".command-row")].find((row) => {
          const rect = row.getBoundingClientRect();
          return rect.top > box.top + 40 && rect.bottom < box.bottom;
        })?.id;
      });
    await expect.poll(pickVisible).toBeTruthy();
    const pick = await pickVisible();
    expect(pick).toContain(session);
    const selected = pane.locator("#" + pick + " .command-label");
    await selected.click();
    await expect(selected).toHaveAttribute("aria-expanded", "true");
    const anchor = await capture();
    await loadPage();
    await expect(timing).toContainText("of 300 loaded commands");
    await expect.poll(async () => (await capture()).id).toBe(anchor.id);
    const afterPage = await capture();
    expect(Math.abs(afterPage.y - anchor.y)).toBeLessThan(5);
    await expect(selected).toHaveAttribute("aria-expanded", "true");
    await expect(page.getByLabel("Connection status live")).toBeAttached();
    const repairSizes: number[] = [];
    page.on("request", (req) => {
      const url = new URL(req.url());
      if (
        url.pathname === "/api/sessions/" + session + "/transcript" &&
        url.searchParams.has("before")
      ) {
        repairSizes.push(Number(url.searchParams.get("limit")));
      }
    });
    let refreshStatus: number | undefined;
    page.on("response", (response) => {
      const url = new URL(response.url());
      if (
        url.pathname === "/api/sessions/" + session + "/transcript" &&
        !url.searchParams.has("before")
      )
        refreshStatus = response.status();
    });
    const response = await request.post("/api/events", {
      data: {
        source: "manual",
        clientSessionId: session,
        cwd: "/tmp/reader-fixture",
        eventType: "PostToolUse",
        role: "tool",
        toolName: "Bash",
        toolInput: { command: "echo late-receipt" },
        toolOutput: { output: "Historical receipt" },
        observedAt: new Date(Date.UTC(2020, 0, 1) + 15500_500).toISOString(),
      },
    });
    expect(response.ok()).toBeTruthy();
    const saved = await response.json();
    expect(saved.sessionId).toBe(session);
    await expect.poll(() => frames).toContain(saved.eventId);
    await expect.poll(() => refreshStatus).toBe(200);
    await expect(timing).toContainText("of 301 loaded commands", { timeout: 4000 });
    await expect.poll(async () => (await capture()).id).toBe(anchor.id);
    expect(repairSizes).toEqual([1]);
    const afterLive = await capture();
    expect(Math.abs(afterLive.y - anchor.y)).toBeLessThan(5);
    await expect(selected).toHaveAttribute("aria-expanded", "true");
  });
}
