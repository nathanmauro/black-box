import { createSignal, onCleanup } from "solid-js";

export function createMediaQuery(query: string) {
  const media = window.matchMedia?.(query);
  const [matches, setMatches] = createSignal(media?.matches ?? false);
  const update = (event: MediaQueryListEvent) => setMatches(event.matches);

  media?.addEventListener("change", update);
  onCleanup(() => media?.removeEventListener("change", update));

  return matches;
}
