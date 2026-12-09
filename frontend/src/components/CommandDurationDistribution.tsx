import { createMemo, createSignal, For, Show } from "solid-js";
import {
  commandDurationDistribution,
  formatDurationRange,
} from "../lib/commandDurationDistribution";
import type { SessionCommand } from "../lib/sessionCommands";

export default function CommandDurationDistribution(props: { commands: SessionCommand[] }) {
  const chart = createMemo(() => commandDurationDistribution(props.commands));
  const [open, setOpen] = createSignal(false);

  return (
    <Show when={chart()}>
      {(data) => (
        <details
          class="command-distribution"
          onToggle={(event) => setOpen(event.currentTarget.open)}
        >
          <summary>
            <span>Duration distribution</span>
            <span class="duration-bars" aria-hidden="true">
              <For each={data().buckets}>
                {(bucket) => (
                  <span
                    style={{
                      height: bucket ? `max(2px, ${(100 * bucket.count) / data().maxCount}%)` : "0",
                    }}
                  />
                )}
              </For>
            </span>
            <span class="duration-axis" aria-hidden="true">
              {formatDurationRange(data().minMs, data().maxMs)}
            </span>
          </summary>
          <Show when={open()}>
            <div class="duration-counts" role="region" aria-label="Duration counts" tabindex="0">
              <table>
                <caption>
                  Recorded durations on a logarithmic scale. Bar height counts commands.
                </caption>
                <thead>
                  <tr>
                    <th scope="col">Observed duration</th>
                    <th scope="col">Commands</th>
                  </tr>
                </thead>
                <tbody>
                  <For each={data().buckets}>
                    {(bucket) =>
                      bucket && (
                        <tr>
                          <td>{formatDurationRange(bucket.minMs, bucket.maxMs)}</td>
                          <td>{bucket.count.toLocaleString()}</td>
                        </tr>
                      )
                    }
                  </For>
                </tbody>
              </table>
            </div>
          </Show>
        </details>
      )}
    </Show>
  );
}
