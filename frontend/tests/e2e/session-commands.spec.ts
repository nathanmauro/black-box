import { randomUUID } from "node:crypto";
import { expect, test } from "@playwright/test";
import { assertSafeSeedBaseUrl } from "../../src/e2e/seedData";

test("Commands shows a single pre/post execution, its output tail, and exact clipboard text", async ({
  page,
  request,
  context,
}) => {
  const url = test.info().project.use.baseURL || "http://127.0.0.1:8799";

  assertSafeSeedBaseUrl(url);
  await context.grantPermissions(["clipboard-read", "clipboard-write"], { origin: url });
  const clientSessionId = randomUUID();
  const command = "printf 'hello  world'\npwd  ";
  const output =
    Array.from({ length: 18 }, (_, i) => `recorded line ${i + 1}`).join("\r\n") + "\r\n";

  const capture = async (eventType: string, fields: Record<string, unknown>) => {
    const response = await request.post("/api/events", {
      data: {
        source: "manual",
        clientSessionId,
        cwd: "/tmp/commands-fixture",
        eventType,
        ...fields,
      },
    });

    expect(response.ok()).toBeTruthy();

    return (await response.json()) as { sessionId: string };
  };

  const first = await capture("PreToolUse", {
    toolName: "Bash",
    toolInput: { command },
    metadata: { tool_use_id: "one" },
  });

  await capture("PostToolUse", {
    toolName: "Bash",
    toolInput: { command },
    toolOutput: { output, exit_code: 0 },
    metadata: { tool_use_id: "one" },
  });
  await capture("PostToolUse", {
    toolName: "Bash",
    toolInput: { command: "pwd" },
    toolOutput: { stdout: "", exit_code: 0 },
  });
  await capture("PostToolUse", { toolName: "Read", toolInput: { file_path: "README.md" } });
  await page.goto(`/?view=browse&session=${first.sessionId}&project=`);
  const modes = page.getByRole("group", { name: "Transcript view" });

  await modes.getByRole("button", { name: "Commands" }).click();
  await expect(page.locator(".command-row")).toHaveCount(2);
  const row = page.locator(".command-row").filter({ hasText: "hello  world" }).first();

  await row.locator(".command-label").focus();
  await page.keyboard.press("Enter");
  const tail = row.getByLabel("Output tail");

  await expect(tail).toHaveText(output.trimEnd().split("\r\n").slice(-12).join("\n"));
  await expect(row).toContainText("Exit 0");
  await row.getByRole("button", { name: "Copy command" }).click();
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(command);
  await row.getByRole("button", { name: "Copy output" }).click();
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(output);
  await page.locator("#session-transcript-search").fill('"recorded line 4"');
  await expect(page.locator(".command-row")).toHaveCount(1);
  await expect(page.locator(".command-label")).toContainText("hello");
  await modes.getByRole("button", { name: "Turns" }).click();
  await expect(modes.getByRole("button", { name: "Turns" })).toHaveAttribute(
    "aria-pressed",
    "true",
  );
});

for (const width of [1440, 390]) {
  test(`recorded command duration coverage survives search and a live completion at ${width}px`, async ({
    page,
    request,
  }) => {
    await page.setViewportSize({ width, height: 900 });
    const clientSessionId = randomUUID();

    const capture = async (
      eventType: string,
      cmd: string,
      metadata: Record<string, unknown>,
      post = true,
    ) => {
      const r = await request.post("/api/events", {
        data: {
          eventType,
          source: "claude",
          clientSessionId,
          cwd: "/fixtures/command-timing",
          toolName: "Bash",
          toolInput: { command: cmd },
          toolOutput: post ? { output: "Recorded output" } : undefined,
          metadata,
        },
      });

      expect(r.ok()).toBe(true);

      return (await r.json()) as { sessionId: string; eventId: string };
    };

    const first = await capture(
      "PreToolUse",
      "echo timed-legacy",
      { tool_use_id: "one", duration_ms: 9999999 },
      false,
    );
    const legacy = await capture("PostToolUse", "echo timed-legacy", {
      rawHook: { duration_ms: 2450, tool_use_id: "one" },
    });

    await capture("PostToolUse", "echo timed-zero", { duration_ms: 0 });
    await capture("PostToolUse", "echo outlier", { duration_ms: 180000000 });
    await capture("PostToolUse", "echo missing", {});
    await capture("PreToolUse", "echo pending", { tool_use_id: "last" }, false);
    const transcript = await request.get("/api/sessions/" + first.sessionId + "/transcript");
    const events = (await transcript.json()).events as Array<{
      id: string;
      metadata: Record<string, unknown>;
    }>;

    expect(events.find((e) => e.id === legacy.eventId)?.metadata).toMatchObject({
      duration_ms: 2450,
      tool_use_id: "one",
    });
    await page.goto(
      "/?" + new URLSearchParams({ view: "browse", session: first.sessionId, project: "" }),
    );
    await page.getByRole("button", { name: "Commands", exact: true }).click();
    const summary = page.getByRole("group", { name: "Command timing" });

    await expect(summary).toBeVisible();
    await expect(summary).toContainText("3 of 5 loaded commands timed");
    await expect(summary).toContainText("50 h total recorded time");
    const exact = (name: string) => page.getByRole("button", { name, exact: true });

    await expect(exact("echo timed-legacy")).toHaveAccessibleDescription(
      "Recorded duration 2.45 s",
    );
    await expect(exact("echo timed-zero")).toHaveAccessibleDescription("Recorded duration 0 ms");
    await expect(exact("echo outlier")).toHaveAccessibleDescription("Recorded duration 50 h");
    await expect(exact("echo missing")).toHaveAccessibleDescription("");
    const distribution = page.locator(".command-distribution");
    const disclosure = distribution.locator("summary");

    await expect(disclosure).toBeVisible();
    await expect(distribution.locator(".duration-bars span")).toHaveCount(56);
    await disclosure.focus();
    await page.keyboard.press("Enter");
    const counts = distribution.getByRole("table");

    await expect(counts.getByRole("row")).toHaveCount(4);

    for (const range of ["0 ms", "2.45 s", "50 h"]) {
      await expect(counts.getByRole("row", { name: range + " 1", exact: true })).toBeVisible();
    }

    await page.keyboard.press("Space");
    await expect(counts).toHaveCount(0);
    const search = page.getByRole("searchbox", { name: "Find in session" });

    await search.fill("timed-zero");
    await expect(summary).toHaveText(/0 ms total recorded time.*1 of 1 matching command timed/);
    await expect(distribution).toHaveCount(0);
    await search.fill("missing");
    await expect(summary).toHaveText("No recorded durations for 1 matching command.");
    await expect(distribution).toHaveCount(0);
    await search.press("Escape");
    await expect(summary).toContainText("3 of 5 loaded commands timed");
    await capture("PostToolUse", "echo pending", { tool_use_id: "last", duration_ms: 12 });
    await expect(summary).toContainText("4 of 5 loaded commands timed");
    await expect(exact("echo pending")).toHaveAccessibleDescription("Recorded duration 12 ms");
    await disclosure.click();
    await expect(counts.getByRole("row", { name: "12 ms 1", exact: true })).toBeVisible();
    await expect(page.locator(".command-row")).toHaveCount(5);
    expect(
      await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
    ).toBeTruthy();
  });
}
