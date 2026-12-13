// Render only local artwork. These fixtures never load the application or its API.
import { fileURLToPath } from "node:url";
import { chromium } from "@playwright/test";

const assetPath = (path) => fileURLToPath(new URL(path, import.meta.url));
const browser = await chromium.launch();

try {
  const cover = await browser.newPage({
    viewport: { width: 1280, height: 384 },
    deviceScaleFactor: 1.5,
  });
  const failed = [];

  cover.on("requestfailed", (request) => failed.push(request.url()));
  await cover.goto(new URL("cover.html", import.meta.url).href);
  await cover.evaluate(async () => {
    const faces = await document.fonts.load("700 96px Plex");

    if (!faces.length) {
      throw new Error("Missing local cover font");
    }

    await document.fonts.ready;
  });

  if (failed.length) {
    throw new Error(`Missing cover assets: ${failed.join(", ")}`);
  }

  await cover.screenshot({ path: assetPath("../../docs/assets/cover.png") });

  const icons = await browser.newPage();

  await icons.goto(new URL("../public/favicon.svg", import.meta.url).href);

  // Touch and maskable icons extend to the edges so the OS can apply its own mask.
  for (const [name, size, mask] of [
    ["icon-192", 192, "rounded"],
    ["icon-512", 512, "rounded"],
    ["apple-touch-icon", 180, "square"],
    ["maskable-512", 512, "safe"],
  ]) {
    await icons.reload();
    await icons.setViewportSize({ width: size, height: size });
    await icons.evaluate(
      ({ size, mask }) => {
        const svg = document.documentElement;

        svg.setAttribute("width", size);
        svg.setAttribute("height", size);

        if (mask !== "rounded") {
          svg.querySelector("rect").removeAttribute("rx");
        }

        // Inset the glyph inside the central 80% safe circle.
        if (mask === "safe") {
          svg.querySelectorAll("path").forEach((path) => {
            path.setAttribute("transform", "translate(6.4 6.4) scale(.8)");
          });
        }
      },
      { size, mask },
    );
    await icons.screenshot({ path: assetPath(`../public/${name}.png`), omitBackground: true });
  }
} finally {
  await browser.close();
}
