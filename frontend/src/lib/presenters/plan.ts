import type { AgentEvent } from "../api";
import { parseJsonObject } from "../payload";
import { outputLooksFailed } from "./failure";
import { genericPresenter } from "./generic";
import type { DetailBlock, PlanStep, Presentation } from "./types";

const MAX_PLAN_INPUT = 131_072;
const STEP_PREVIEW = 24;

export function planPresenter(event: AgentEvent): Presentation {
  const raw = event.toolInputJson;
  if (!raw || raw.length > MAX_PLAN_INPUT) return genericPresenter(event);
  const input = parseJsonObject(raw);
  if (!input) return genericPresenter(event);
  const todo = event.toolName?.toLowerCase().split("__").at(-1) === "todowrite";
  const items = todo ? input.todos : input.plan;
  if (!Array.isArray(items)) return genericPresenter(event);

  const steps: PlanStep[] = [];
  for (const item of items.slice(0, STEP_PREVIEW)) {
    if (!item || typeof item !== "object") return genericPresenter(event);
    const label = todo ? item.content : item.step;
    if (typeof label !== "string" || !label.trim() || typeof item.status !== "string") {
      return genericPresenter(event);
    }
    steps.push({ step: label, status: item.status });
  }

  const blocks: DetailBlock[] = [
    {
      kind: "plan",
      explanation: typeof input.explanation === "string" ? input.explanation : null,
      steps,
      total: items.length,
      input: raw,
    },
  ];
  if (event.toolOutputJson) {
    blocks.push({
      kind: "fallback",
      toolName: event.toolName ?? null,
      inputJson: null,
      outputJson: event.toolOutputJson,
    });
  }
  return {
    kindPill: {
      label: todo ? "TodoWrite" : "Plan",
      tone: outputLooksFailed(event.toolOutputJson) ? "error" : "plan",
    },
    headline: [
      {
        kind: "text",
        text: items.length + (items.length === 1 ? " recorded step" : " recorded steps"),
      },
    ],
    blocks,
    sizes: { inputChars: raw.length, outputChars: event.toolOutputJson?.length ?? 0 },
    refs: [],
  };
}
