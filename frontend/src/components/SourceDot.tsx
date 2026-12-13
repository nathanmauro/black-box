import type { JSX } from "solid-js";
import { sourceColor, sourceLabel } from "../lib/format";

type SourceDotProps = {
  source?: string | null;
  label?: boolean;
  glyph?: JSX.Element;
};

export default function SourceDot(props: SourceDotProps) {
  return (
    <span
      class="source-dot-wrap"
      title={sourceLabel(props.source)}
      style={{ "--source-color": sourceColor(props.source) }}
    >
      {props.glyph}
      <span class="source-dot" aria-hidden="true" />
      {props.label ? <span>{sourceLabel(props.source)}</span> : null}
    </span>
  );
}
