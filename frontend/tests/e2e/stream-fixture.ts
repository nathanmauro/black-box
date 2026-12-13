import { expect, test, type APIRequestContext } from "@playwright/test";
import { randomUUID } from "node:crypto";
import { assertSafeSeedBaseUrl } from "../../src/e2e/seedData";
import type { IngestResponse } from "../../src/lib/api";

export async function captureStreamFixture(request: APIRequestContext) {
  assertSafeSeedBaseUrl(test.info().project.use.baseURL || "http://127.0.0.1:8799");
  const id = randomUUID();
  const repo = `/tmp/stream-source-${id}`;
  const identity = { source: "codex", clientSessionId: `stream-source-${id}` };
  const decision = `Choose local storage for stream source ${id}`;
  const rationale = `Keep canonical recording independent of optional indexes (${id}).`;
  const observation = `Verified stream source ${id}.`;
  const prompt = `Inspect stream source ${id}`;
  expect(
    (
      await request.post("/api/events", {
        data: { ...identity, cwd: repo, eventType: "UserPromptSubmit", role: "user", text: prompt },
      })
    ).ok(),
  ).toBeTruthy();
  const response = await request.post("/api/decisions", {
    data: { ...identity, repo, decision, rationale },
  });
  expect(response.ok()).toBeTruthy();
  const captured = (await response.json()) as IngestResponse;
  expect(
    (
      await request.post("/api/events", {
        data: {
          ...identity,
          cwd: repo,
          eventType: "Observation",
          role: "assistant",
          text: observation,
        },
      })
    ).ok(),
  ).toBeTruthy();
  return { identity, repo, decision, rationale, observation, prompt, captured };
}
