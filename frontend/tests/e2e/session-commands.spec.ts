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
