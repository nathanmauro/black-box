import type { JSX } from "solid-js";

type Instrument = "activity" | "braids" | "graph" | "ideas" | "lens" | "signal";

export default function EmptyState(props: {
  art: Instrument;
  title: string;
  children: JSX.Element;
}) {
  return (
    <div class="workspace-empty" data-art={props.art}>
      <div class="workspace-empty-layout">
        <div class="workspace-empty-copy">
          <h2>{props.title}</h2>
          {props.children}
        </div>
        <svg viewBox="0 0 480 300" aria-hidden="true">
          <use href={`/instruments.svg#${props.art}`} />
        </svg>
      </div>
    </div>
  );
}
