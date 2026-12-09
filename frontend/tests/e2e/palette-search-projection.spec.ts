import { get } from "node:http";
import { randomUUID } from "node:crypto";
import { expect, test } from "@playwright/test";
import { readerTextPreview } from "../../src/lib/payloadPreview";
import { leadLine } from "../../src/lib/humanOnly";
import type { SearchResponse, PaletteSearchHit } from "../../src/lib/api";
import { assertSafeSeedBaseUrl } from "../../src/e2e/seedData";

async function wireSize(url: URL): Promise<number> {
  return new Promise((resolve, reject) => {
    get(url, { headers: { "Accept-Encoding": "gzip" } }, (response) => {
      if (response.statusCode !== 200) {
        response.resume();
        reject(new Error("Search response " + response.statusCode));
        return;
      }
      let bytes = 0;
      response.on("data", (chunk) => {
        bytes += chunk.length;
      });
      response.on("end", () => resolve(bytes));
      response.on("error", reject);
    }).on("error", reject);
  });
}

test("palette search preserves local match order and source links in both modes", async ({
  page,
  request,
}) => {
  const origin = test.info().project.use.baseURL || "http://127.0.0.1:8799";
  assertSafeSeedBaseUrl(origin);
  const key = "palette-" + randomUUID();
  const session = randomUUID();
  for (let index = 0; index < 16; index++) {
    const human = index % 2 === 0;
    const capture = await request.post("/api/events", {
      data: {
        source: "claude",
        clientSessionId: session,
        cwd: "/fixtures/palette",
        eventType: human ? "UserPromptSubmit" : "Observation",
        role: human ? "user" : "agent",
        text: ` ${key} ${index}   first line\n second line ` + "x".repeat(12000),
        metadata: { fixturePayload: Array.from({ length: 500 }, () => randomUUID()).join(" ") },
        observedAt: new Date(1700000000000 + index * 1000).toISOString(),
      },
    });
    expect(capture.ok()).toBeTruthy();
  }
  for (const human of [false, true]) {
    const params = new URLSearchParams({ q: key, limit: "8", humanOnly: String(human) });
    const full = await request.get("/api/search?" + params);
    expect(full.ok()).toBeTruthy();
    const data = (await full.json()) as SearchResponse;
    const expected = data.local
      .map((event) => {
        const compact = event.text?.replace(/\s+/gu, " ").trim();
        const allLabel = compact
          ? compact.length <= 120
            ? compact
            : readerTextPreview(compact, { chars: 119, nonemptyLines: 1 }).text
          : event.toolName || event.eventType;
        return {
          id: event.id,
          sessionId: event.sessionId,
          source: event.source,
          eventType: event.eventType,
          observedAt: event.observedAt,
          label: human ? leadLine(event.humanText) : allLabel,
        };
      })
      .filter((event) => event.label !== null);
    const endpoint = "/api/search?" + params;
    const projection = await request.get(endpoint + "&view=palette");
    expect(projection.ok()).toBeTruthy();
    const hits = (await projection.json()) as PaletteSearchHit[];
    expect(hits).toEqual(expected);
    expect(hits).toHaveLength(8);
    const fullBytes = (await full.body()).length;
    const compactBytes = (await projection.body()).length;
    const fullWire = await wireSize(new URL(endpoint, origin));
    const compactWire = await wireSize(new URL(endpoint + "&view=palette", origin));
    console.log(
      `Palette ${human ? "human" : "all"} 8 results: ${fullBytes} → ${compactBytes} decoded bytes, ${fullWire} → ${compactWire} negotiated wire bytes`,
    );
    expect(compactBytes).toBeLessThan(fullBytes / 50);
    expect(compactWire).toBeLessThan(fullWire / 10);
    await page.goto("/");
    if (human) await page.getByRole("button", { name: "My turns", exact: true }).click();
    await page.getByRole("button", { name: "Open command palette" }).click();
    const palette = page.getByRole("dialog", { name: "Command palette" });
    const endpointObserved = page.waitForResponse((r) => {
      const u = new URL(r.url());
      return (
        u.pathname === "/api/search" &&
        u.searchParams.get("view") === "palette" &&
        u.searchParams.get("q") === key
      );
    });
    await palette.getByRole("textbox").fill(key);
    expect((await endpointObserved).ok()).toBeTruthy();
    const first = hits[0];
    const option = palette
      .getByRole("option")
      .filter({ has: page.getByText(first.label, { exact: true }) });
    await expect(option).toHaveCount(1);
    const position = await option.evaluate((element) =>
      Array.from(element.parentElement!.children).indexOf(element),
    );
    for (let index = 0; index < position; index++) await page.keyboard.press("ArrowDown");
    await expect(option).toHaveAttribute("aria-selected", "true");
    await page.keyboard.press("Enter");
    await expect(page).toHaveURL(new RegExp(`session=${first.sessionId}&event=${first.id}`));
    await expect(page.locator("#event-" + first.id)).toBeVisible();
  }
});
