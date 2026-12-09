import { randomUUID } from "node:crypto";
import { expect, test } from "@playwright/test";

for (const width of [1440, 390]) {
  test(`a live tool failure keeps its open command, and a detached failure stays readable at ${width}px`, async ({
    page,
    request,
  }) => {
    await page.setViewportSize({ width, height: 900 });
    const clientSessionId = randomUUID();

    const capture = async (eventType: string, fields: Record<string, unknown>) => {
      const response = await request.post("/api/events", {
        data: {
          clientSessionId,
          source: "claude",
          cwd: "/fixtures/failed-command",
          eventType,
          toolName: "Bash",
          role: "tool",
          ...fields,
        },
      });

      expect(response.ok()).toBeTruthy();

      return (await response.json()) as { sessionId: string; eventId: string };
    };

    const start = await capture("PreToolUse", {
      toolInput: { command: "fixture command" },
      metadata: { tool_use_id: "fixture-call" },
    });
    const archiveFetches: string[] = [];

    page.on("request", (r) => {
      if (r.url().endsWith("/command-output")) {
        archiveFetches.push(r.url());
      }
    });
    await page.goto(`/sessions/${start.sessionId}?reveal=session`);
    await page.getByRole("button", { name: "Commands", exact: true }).click();
    const row = page.locator("#command-" + start.eventId);

    await row.getByRole("button", { name: "fixture command", exact: true }).click();
    const failed = await capture("PostToolUseFailure", {
      metadata: {
        rawHook: {
          tool_use_id: "fixture-call",
          duration_ms: 0,
          error: "unretained-start" + "x".repeat(8500) + " retained-failure-end",
        },
      },
    });
    const saved = await (await request.get("/api/events/" + failed.eventId)).json();

    expect(saved.metadata.commandReceipt).toMatchObject({ truncated: true, version: 1 });
    await expect(page.locator(".command-row")).toHaveCount(1);
    const label = row.getByRole("button", { name: "fixture command", exact: true });

    await expect(label).toHaveAttribute("aria-expanded", "true");
    await expect(label).toHaveAccessibleDescription("Recorded duration 0 ms");
    await expect(row).toContainText("Recorded tool failure");
    await expect(row.getByLabel("Output tail")).toContainText("retained-failure-end");
    await expect(row.getByLabel("Output tail")).not.toContainText("unretained-start");
    await expect(row.getByRole("button", { name: "Copy tail" })).toBeEnabled();
    const detached = await capture("PostToolUseFailure", {
      toolOutput: { error: "unassociated fixture failure" },
    });
    const unknown = page.locator("#command-" + detached.eventId);

    await unknown.getByRole("button", { name: "Command text unavailable", exact: true }).click();
    await expect(unknown.getByRole("button", { name: "Copy command" })).toHaveCount(0);
    await expect(unknown.getByLabel("Output tail")).toContainText("unassociated fixture failure");
    await expect(unknown.getByRole("button", { name: "Copy output" })).toBeEnabled();
    await expect(page.getByRole("group", { name: "Command timing" })).toContainText(
      "1 of 2 loaded commands timed",
    );
    expect(archiveFetches).toEqual([]);
    expect(
      await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
    ).toBeTruthy();
  });
}
