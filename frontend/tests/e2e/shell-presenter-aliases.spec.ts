import { randomUUID } from "node:crypto";
import { test, expect } from "@playwright/test";

for (const width of [1440, 390]) {
  test(`recorded shell aliases keep commands and diagnostics in Turns and Commands at ${width}px`, async ({
    page,
    request,
  }) => {
    await page.setViewportSize({ width, height: 900 });
    const sessions = [
      {
        source: "codex",
        toolName: "functions.exec_command",
        toolInput: { cmd: "echo codex", workdir: "/fixtures" },
        toolOutput: { stdout: "codex output", exit_code: 0 },
      },
      {
        source: "antigravity",
        toolName: "run_command",
        toolInput: { CommandLine: "echo terminal", Cwd: "/fixtures", WaitMsBeforeAsync: 250 },
        toolOutput: { result: { stdout: "nested diagnostic" }, error: "interrupted fixture" },
      },
      {
        source: "cursor",
        toolName: "run_terminal_command",
        toolInput: { command: "echo cursor", cwd: "/fixtures" },
        toolOutput: { output: "cursor output", exit_code: 2 },
      },
      {
        source: "gemini",
        toolName: "shell_command",
        toolInput: { command: "echo gemini", cwd: "/fixtures" },
        toolOutput: { output: "gemini output" },
      },
    ];

    for (const sample of sessions) {
      const response = await request.post("/api/events", {
        data: {
          ...sample,
          clientSessionId: randomUUID(),
          cwd: "/fixtures",
          eventType: "PostToolUse",
          role: "tool",
        },
      });

      expect(response.ok()).toBeTruthy();
      const { eventId, sessionId } = await response.json();
      const command =
        sample.toolInput.cmd ?? sample.toolInput.CommandLine ?? sample.toolInput.command!;

      await page.goto(`/sessions/${sessionId}?reveal=session`);
      const card = page.locator("#event-" + eventId);

      await expect(card.locator(".bash-command")).toHaveText(command);
      await expect(card.locator(".bash-cwd")).toHaveText("/fixtures");

      if (sample.toolName === "run_command") {
        await expect(card.getByLabel("Input", { exact: true })).toContainText(
          "Wait Ms Before Async",
        );
        await expect(card.getByRole("region", { name: "Result", exact: true })).toContainText(
          "interrupted fixture",
        );
      } else {
        await expect(card.locator(".tool-payload")).toHaveCount(0);
        await card.locator(".bash-block summary").click();
        await expect(card.locator(".detail-pre")).toHaveText(
          sample.toolOutput.stdout ?? sample.toolOutput.output!,
        );
      }

      await page.getByRole("button", { name: "Commands", exact: true }).click();
      await page.getByRole("button", { name: command, exact: true }).click();
      const row = page.locator(".command-row");

      await expect(row.getByRole("button", { name: "Copy command" })).toBeVisible();

      if (sample.toolName === "run_command") {
        await expect(row.getByLabel("Output tail")).toContainText("nested diagnostic");
      }

      expect(
        await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
      ).toBeTruthy();
    }
  });
}
