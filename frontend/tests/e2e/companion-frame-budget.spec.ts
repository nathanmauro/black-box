import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import path from "node:path";
import { test, expect, type Page } from "@playwright/test";
import { assertIsolatedDatabase } from "./runtime-safety";

type Counts = {
  scans: number;
  cardSorts: number;
  unrelatedReads: number;
  frames: number;
  ms: number[];
  active: boolean;
};
declare global {
  interface Window {
    frameCounts: Counts;
  }
}

async function measure(page: Page, witness: string) {
  await page.addInitScript((witness) => {
    const counts: Counts = {
      scans: 0,
      cardSorts: 0,
      unrelatedReads: 0,
      frames: 0,
      ms: [],
      active: false,
    };

    window.frameCounts = counts;
    const find = Array.prototype.find;

    Array.prototype.find = function (callback, arg) {
      if (counts.active && this.length >= 1_490 && this[0]?.projectKey) {
        counts.scans++;
      }

      return find.call(this, callback, arg);
    };

    const sort = Array.prototype.sort;

    Array.prototype.sort = function (compare) {
      if (counts.active && this[0] && typeof this[0] === "object" && "liveSessions" in this[0]) {
        counts.cardSorts++;
      }

      return sort.call(this, compare);
    };

    const read = Response.prototype.json;

    Response.prototype.json = async function () {
      const value = await read.call(this);

      if (new URL(this.url).pathname === "/api/projects" && Array.isArray(value)) {
        for (const row of value) {
          if (row.canonicalKey !== witness) {
            continue;
          }

          const last = row.lastSeenAt;

          Object.defineProperty(row, "lastSeenAt", {
            enumerable: true,
            configurable: true,
            get() {
              if (counts.active) {
                counts.unrelatedReads++;
              }

              return last;
            },
          });
        }
      }

      return value;
    };

    const add = EventSource.prototype.addEventListener;

    EventSource.prototype.addEventListener = function (type, listener, options) {
      if (type !== "event.appended" || typeof listener !== "function") {
        return add.call(this, type, listener, options);
      }

      return add.call(
        this,
        type,
        (event: Event) => {
          const start = performance.now();

          listener.call(this, event);

          if (counts.active) {
            counts.frames++;
            counts.ms.push(performance.now() - start);
          }
        },
        options,
      );
    };
  }, witness);
}

test("companion and project cards update locally under a 1,494-project event burst", async ({
  page,
  request,
}) => {
  test.setTimeout(180_000);
  const db = process.env.SBA_E2E_DB_PATH || "";
  const directory = process.env.SBA_E2E_TEMP_DIR || "";

  assertIsolatedDatabase(db, directory);
  expect(readFileSync(path.join(directory, ".black-box-saga-e2e-owned"), "utf8").trim()).toBe(
    process.env.SBA_E2E_RUN_TOKEN,
  );
  const prefix = "frame-" + randomUUID();
  const initial = await (await request.get("/api/projects")).json();
  const n = Math.max(24, 1494 - initial.length);
  const projectName = (index: number) => prefix + "-project-" + index;
  const cwd = (index: number) => "/fixtures/" + projectName(index);
  const sql = (query: string) =>
    execFileSync("sqlite3", ["-bail", db], { input: ".timeout 15000\n" + query });

  sql(`WITH RECURSIVE seq(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM seq WHERE n<${n})
    INSERT INTO agent_sessions(id,source,client_session_id,title,cwd,started_at,last_seen_at,event_count)
    SELECT '${prefix}-'||n,'manual','${prefix}-'||n,'Fixture '||n,'/fixtures/${prefix}-project-'||n,
    '2020-01-01T00:00:00Z', CASE WHEN n=${n} THEN strftime('%Y-%m-%dT%H:%M:%fZ','now','-2 minutes')
    WHEN n > ${n - 24} THEN strftime('%Y-%m-%dT%H:%M:%fZ','now','-1 minute') ELSE '2020-01-01T00:00:00Z' END,0 FROM seq;`);

  try {
    const projectCount = (await (await request.get("/api/projects")).json()).length;

    expect(projectCount).toBeGreaterThanOrEqual(1494);

    const capture = async (eventType: string, text?: string) => {
      const reply = await request.post("/api/events", {
        data: {
          source: "manual",
          clientSessionId: prefix + "-" + n,
          cwd: cwd(n),
          eventType,
          role: eventType === "PostToolUse" ? "tool" : "assistant",
          toolName: eventType === "PostToolUse" ? "Bash" : undefined,
          text,
          toolInput: eventType === "PostToolUse" ? { command: "fixture" } : undefined,
        },
      });

      expect(reply.ok()).toBeTruthy();
    };

    await measure(page, cwd(n - 1));

    for (const surface of ["companion", "grid"]) {
      if (surface === "grid") {
        await page.clock.install({ time: new Date() });
      }

      await page.goto(surface === "companion" ? "/companion" : "/?view=stream&layout=cards");
      const pair = page.getByRole("button", {
        name: new RegExp("^" + prefix + "-project-(" + n + "|" + (n - 1) + "):"),
      });

      if (surface === "companion") {
        await page.locator(".companion-chip").click();
        await expect(pair.first()).toHaveAccessibleName(new RegExp("^" + projectName(n - 1) + ":"));
      } else {
        await expect(
          page.getByRole("listitem", { name: projectName(n - 1), exact: true }),
        ).toBeVisible();
      }

      await page.evaluate(() => {
        window.frameCounts.active = true;
      });
      await Promise.all(Array.from({ length: 24 }, () => capture("PostToolUse")));
      await expect
        .poll(() => page.evaluate(() => window.frameCounts.frames))
        .toBeGreaterThanOrEqual(24);

      // Allow the current project activity to settle after the SSE burst and the grid head debounce.
      if (surface === "grid") {
        const card = page.getByRole("listitem", { name: projectName(n), exact: true });

        await expect(card.locator(".project-window-dot--live")).toBeVisible();
        await expect(card.locator(".project-window-age")).toContainText(/now|\ds/);
      } else {
        await expect(pair.first()).toHaveAccessibleName(new RegExp("^" + projectName(n) + ":"));
      }

      const counts = await page.evaluate(() => {
        window.frameCounts.active = false;

        return window.frameCounts;
      });
      const times = counts.ms.sort((a, b) => a - b);

      console.log(
        `Frame budget ${surface}: ${projectCount} projects, ${counts.frames} real frames, ${counts.scans} catalog scans, ${counts.cardSorts} card sorts, ${counts.unrelatedReads} unrelated timestamp reads, listener p50 ${times[Math.floor(times.length / 2)]?.toFixed(3)} ms / p95 ${times[Math.floor(times.length * 0.95)]?.toFixed(3)} ms`,
      );
      expect.soft(counts.scans).toBe(0);

      if (surface === "companion") {
        expect.soft(counts.cardSorts).toBeLessThan(counts.frames);
        await capture("Decision", "Frame budget decision");
        await expect(page.locator(".companion-projects")).toContainText("Frame budget decision");
        await page
          .locator(".companion-projects button")
          .filter({ hasText: "Frame budget decision" })
          .click();
        await expect(page.locator(".companion")).toHaveAttribute("data-mode", "expanded");
        await capture("PostToolUse");
        await expect(page.locator(".companion")).toContainText("1 live");
        await expect(page.locator(".companion")).toContainText("Frame budget decision");
      } else {
        expect.soft(counts.unrelatedReads).toBeLessThan(5);
        const witness = page.getByRole("listitem", { name: projectName(n - 1), exact: true });

        await expect(witness.locator(".project-window-dot--live")).toBeVisible();
        await page.evaluate(() => {
          Object.defineProperty(document, "visibilityState", {
            configurable: true,
            value: "hidden",
          });
          document.dispatchEvent(new Event("visibilitychange"));
        });
        await page.clock.fastForward(11 * 60_000);
        await expect(witness.locator(".project-window-dot--live")).toBeVisible();
        await page.evaluate(() => {
          Object.defineProperty(document, "visibilityState", {
            configurable: true,
            value: "visible",
          });
          document.dispatchEvent(new Event("visibilitychange"));
        });
        await expect(witness.locator(".project-window-dot--live")).toHaveCount(0);
      }
    }
  } finally {
    sql(
      `PRAGMA foreign_keys=ON; DELETE FROM agent_sessions WHERE client_session_id LIKE '${prefix}-%' AND source='manual'
      AND NOT EXISTS (SELECT 1 FROM agent_events WHERE session_id=agent_sessions.id);`,
    );
  }
});
