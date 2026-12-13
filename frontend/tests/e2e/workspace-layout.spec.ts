import { expect, test } from "@playwright/test";
import { E2E_PROJECT_CWD } from "../../src/e2e/seedData";
import type { ProjectSummary } from "../../src/lib/api";

// A right-aligned, fixed-width popover used to put the start of every project name
// outside the clipped pane. A document scroll-width assertion alone misses this.
for (const width of [320, 390, 768, 1440]) {
  test(`project search stays readable and returns focus at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });

    // A tall catalog hides vertical clipping. Keep one real project regardless of test order.
    await page.route("**/api/projects", async (route) => {
      const response = await route.fetch();
      const projects = (await response.json()) as ProjectSummary[];
      const fixture = projects.filter((project) => project.canonicalKey === E2E_PROJECT_CWD);

      expect(fixture).toHaveLength(1);
      await route.fulfill({ response, json: fixture });
    });

    for (const route of ["/recall", "/", "/projects"]) {
      await page.goto(route);
      const picker = page.locator(".project-picker").first();
      const trigger = picker.getByRole("button", { name: /^Project / });

      await trigger.click();

      const input = picker.getByRole("combobox", { name: "Search projects" });

      await expect(input).toBeFocused();
      await expect(input).toBeInViewport({ ratio: 1 });
      await input.fill("black-box-e2e");
      await expect(picker.getByRole("option").first()).toBeInViewport({ ratio: 1 });
      await input.press("Escape");
      await expect(trigger).toBeFocused();
      await expect(input).toBeHidden();
    }
  });
}
