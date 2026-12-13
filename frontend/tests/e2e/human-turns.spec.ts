import { expect, test } from "@playwright/test";
import { captureStreamFixture } from "./stream-fixture";

test("human-turns toggle keeps only the human aside, persists, and restores the stream", async ({
  page,
  request,
}) => {
  const fixture = await captureStreamFixture(request);
  const machine = `<task-notification><task-id>${fixture.identity.clientSessionId}</task-id></task-notification>`;
  const notification = await request.post("/api/events", {
    data: {
      ...fixture.identity,
      cwd: fixture.repo,
      eventType: "UserPromptSubmit",
      role: "user",
      text: machine,
    },
  });
  expect(notification.ok()).toBeTruthy();
  await page.goto("/");
  const toggle = page.getByRole("button", { name: /My turns/ });
  await expect(toggle).toHaveAttribute("aria-pressed", "false");
  await expect(page.getByText(fixture.decision).first()).toBeVisible();

  await page.keyboard.press("h");
  await expect(toggle).toHaveAttribute("aria-pressed", "true");
  await expect(page.getByText(fixture.prompt).first()).toBeVisible();
  await expect(page.getByText(machine)).toHaveCount(0);
  await expect(page.getByText(fixture.decision)).toHaveCount(0);

  await page.reload();
  await expect(page.getByRole("button", { name: /My turns/ })).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await expect(page.getByText(fixture.prompt).first()).toBeVisible();

  await page.keyboard.press("h");
  await expect(page.getByRole("button", { name: /My turns/ })).toHaveAttribute(
    "aria-pressed",
    "false",
  );
  await expect(page.getByText(fixture.decision).first()).toBeVisible();
});
