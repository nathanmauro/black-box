import { randomUUID } from "node:crypto";
import { expect, test } from "@playwright/test";
import { assertSafeSeedBaseUrl } from "../../src/e2e/seedData";

for (const width of [1440, 390]) {
  test(`Browse expands recorded plans and Markdown sources at ${width}px`, async ({
    page,
    request,
    context,
  }) => {
    const origin = test.info().project.use.baseURL || "http://127.0.0.1:8799";
    assertSafeSeedBaseUrl(origin);
    await context.grantPermissions(["clipboard-read", "clipboard-write"], { origin });
    await page.setViewportSize({ width, height: 900 });
    const client = randomUUID();
    const capture = async (toolName: string, toolInput: unknown, toolOutput?: unknown) => {
      const response = await request.post("/api/events", {
        data: {
          source: "manual",
          clientSessionId: client,
          cwd: "/fixtures",
          eventType: "PostToolUse",
          role: "tool",
          toolName,
          toolInput,
          toolOutput,
        },
      });
      expect(response.ok()).toBeTruthy();
      return (await response.json()) as { sessionId: string; eventId: string };
    };
    const steps = Array.from({ length: 512 }, (_, index) => ({
      step: `Recorded step ${index + 1}`,
      status: index === 0 ? "in_progress" : "pending",
    }));
    const plan = await capture(
      "update_plan",
      { explanation: "Review retained evidence", plan: steps },
      { error: "Recorded warning" },
    );
    const todo = await capture("TodoWrite", {
      todos: [{ content: "Operator review", status: "paused", activeForm: "Reviewing" }],
    });
    const markdown =
      "## Validation\n\n- Preserve local sources\n- ![example](https://example.invalid/media)\n\n```html\n<img src=x>\n```\n\n" +
      "- Bounded document detail\n".repeat(1200);
    const doc = await capture("Read", { file_path: "/fixtures/notes.md" }, { output: markdown });
    const fromApi = await (await request.get(`/api/events/${plan.eventId}`)).json();
    const storedDoc = await (await request.get(`/api/events/${doc.eventId}`)).json();
    const expectedMarkdown = JSON.parse(storedDoc.toolOutputJson).output as string;
    const remoteRequests: string[] = [];
    await page.route("https://example.invalid/**", (route) => {
      remoteRequests.push(route.request().url());
      return route.abort();
    });
    await page.goto(`/sessions/${plan.sessionId}?reveal=session`);
    const planCard = page.locator("#event-" + plan.eventId);
    const todoCard = page.locator("#event-" + todo.eventId);
    const docCard = page.locator("#event-" + doc.eventId);
    const planToggle = planCard.locator("summary", { hasText: "Plan (512 steps)" });
    await expect(planToggle).toBeVisible();
    await expect(planCard.locator(".recorded-plan li")).toHaveCount(0);
    await planToggle.focus();
    await page.keyboard.press("Enter");
    await expect(planCard.locator(".recorded-plan li")).toHaveCount(24);
    await expect(planCard.locator("li").first()).toContainText("In progress");
    await expect(planCard.getByText("Showing 24 of 512 steps.")).toBeVisible();
    await expect(planCard.getByText("Recorded warning", { exact: true })).toBeVisible();
    await planCard.getByRole("button", { name: "Copy plan input" }).click();
    expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(fromApi.toolInputJson);
    await todoCard.locator("summary", { hasText: "Plan (1 step)" }).click();
    await expect(todoCard.getByRole("listitem")).toContainText("paused");
    await expect(todoCard.getByRole("listitem")).toContainText("Operator review");
    await docCard
      .locator("summary")
      .filter({ hasText: /^Content / })
      .click();
    await expect(docCard.getByRole("heading", { name: "Validation" })).toBeVisible();
    await expect(docCard.locator("pre code")).toHaveText("<img src=x>");
    await expect(docCard.getByText("Markdown preview shortened.")).toBeVisible();
    const count = await docCard.locator(".recorded-markdown *").count();
    console.log(
      `Recorded source preview at ${width}px: ${count} elements, 24 of 512 steps mounted`,
    );
    expect(count).toBeLessThan(100);
    expect(await docCard.locator("img, iframe, script").count()).toBe(0);
    await docCard.getByRole("button", { name: "Copy Markdown" }).click();
    expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(expectedMarkdown);
    expect(expectedMarkdown).toBe(markdown);
    expect(remoteRequests).toEqual([]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
  });
}
