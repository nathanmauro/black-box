import { For, Show } from "solid-js";

export default function RejectedAlternatives(props: { items: string[] }) {
  return (
    <Show when={props.items.length}>
      <div class="metadata-list rejected-alternatives">
        <span>Rejected alternatives</span>
        <ul aria-label="Rejected alternatives">
          <For each={props.items}>
            {(item) => {
              // The capture contract is a list of strings. "Option: reason" preserves both fields.
              const split = item.search(/:\s+\S/);
              return (
                <li>
                  <s>{split > 0 ? item.slice(0, split) : item}</s>
                  {split > 0 && <span>{item.slice(split)}</span>}
                </li>
              );
            }}
          </For>
        </ul>
      </div>
    </Show>
  );
}
