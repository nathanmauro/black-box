import { createVirtualizer } from "@tanstack/solid-virtual";
import {
  createEffect,
  on,
  createMemo,
  createSignal,
  For,
  onCleanup,
  onMount,
  Show,
  type JSX,
} from "solid-js";

export type ReaderScroll = (index: number, align: "start" | "center") => void;

export default function VirtualReaderList<T extends { id: string }>(props: {
  items: T[];
  pane: HTMLElement;
  estimate?: number;
  children: (item: T) => JSX.Element;
  onReady: (scroll?: ReaderScroll) => void;
  onVisible?: (item: T) => void;
}) {
  const [margin, setMargin] = createSignal(0);
  let list!: HTMLDivElement;
  const itemKey = createMemo(() => {
    const items = props.items;

    return (index: number) => items[index].id;
  });
  const window = createVirtualizer<HTMLElement, HTMLDivElement>({
    get count() {
      return props.items.length;
    },
    getScrollElement: () => props.pane,
    get getItemKey() {
      return itemKey();
    },
    get scrollMargin() {
      return margin();
    },
    estimateSize: () => props.estimate ?? 108,
    overscan: 3,
    anchorTo: "end",
    followOnAppend: true,
    onChange(instance) {
      const index = instance.range?.startIndex;

      if (index != null && props.items[index]) {
        props.onVisible?.(props.items[index]);
      }
    },
  });

  onMount(() => {
    const measureMargin = () =>
      setMargin(
        list.getBoundingClientRect().top -
          props.pane.getBoundingClientRect().top +
          props.pane.scrollTop,
      );

    createEffect(
      on(
        () => props.items.length,
        () => queueMicrotask(measureMargin),
      ),
    );
    measureMargin();
    const observer = new ResizeObserver(measureMargin);

    observer.observe(props.pane);
    props.onReady((index, align) => window.scrollToIndex(index, { align, behavior: "instant" }));
    onCleanup(() => {
      observer.disconnect();
      props.onReady();
    });
  });

  return (
    <div ref={list} class="virtual-reader-list" style={{ height: `${window.getTotalSize()}px` }}>
      <For each={window.getVirtualItems()}>
        {(item) => (
          <div
            class="virtual-reader-row"
            data-index={item.index}
            style={{ transform: `translateY(${item.start - margin()}px)` }}
            ref={(element) => queueMicrotask(() => window.measureElement(element))}
          >
            <Show when={props.items[item.index]} keyed>
              {props.children}
            </Show>
          </div>
        )}
      </For>
    </div>
  );
}
