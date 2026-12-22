import * as React from "react";
import { usePanelDraft } from "~/hooks/use-panel-draft";

interface Position {
  top: number;
  id: string;
  offset: number;
}

export interface LoadedResults<T> {
  items: T[];
  truncated: boolean;
  offset: number;
  pages: number;
}

export async function loadPickerResults<T>(
  cached: LoadedResults<T> | undefined,
  intent: "open" | "more" | "refresh",
  signal: AbortSignal,
  identify: (item: T) => string,
  read: (offset: number) => Promise<{ items: T[]; truncated: boolean }>,
): Promise<LoadedResults<T>> {
  const previous = intent === "more" ? cached : undefined;
  const items = previous ? [...previous.items] : [];
  const seen = new Set(items.map(identify));
  let offset = previous?.offset ?? 0;
  let pages = previous?.pages ?? 0;
  let truncated: boolean;
  do {
    const page = await read(offset);
    signal.throwIfAborted();
    // Only a re-open with the same first page can reuse the already loaded tail.
    if (intent === "open" && !pages && cached && page.truncated &&
      cached.items.length > page.items.length &&
      page.items.every((item, index) => identify(item) === identify(cached.items[index]))) {
      return { ...cached, items: [...page.items, ...cached.items.slice(page.items.length)] };
    }
    const before = items.length;
    for (const item of page.items) {
      const id = identify(item);
      if (seen.has(id)) continue;
      seen.add(id);
      items.push(item);
    }
    offset += page.items.length;
    pages++;
    truncated = page.truncated && items.length > before;
  } while (truncated && intent !== "more" && cached && (pages < cached.pages || offset < cached.offset));
  return { items, truncated, offset, pages };
}

function offsetFromRoot(node: HTMLElement): number {
  let top = 0;
  for (let current: HTMLElement | null = node; current; ) {
    top += current.offsetTop;
    current = current.offsetParent as HTMLElement | null;
    if (current) top += current.clientTop;
  }
  return top;
}

function viewportOrigin(element: HTMLElement): number {
  return offsetFromRoot(element) + element.clientTop;
}

function isLaidOut(element: HTMLElement): boolean {
  return element.offsetHeight > 0 || element.clientHeight > 0;
}

function hasRowLayout(row: HTMLElement): boolean {
  return row.offsetHeight > 0 || row.offsetParent !== null;
}

export function usePickerResults(key: string) {
  const [saved, remember] = usePanelDraft<{ query: string; pages: number; position?: Position }>(key);
  const [open, show] = React.useState(false);
  const [query, setFilter] = React.useState(saved?.query ?? "");
  const [pages, setPages] = React.useState(saved?.pages ?? 1);
  const position = React.useRef(saved?.position);
  const elementRef = React.useRef<HTMLDivElement | null>(null);
  // Ignore scroll events caused by our own restore/reset writes so intermediate or clamped frames cannot overwrite the saved anchor.
  const restoring = React.useRef<{ active: boolean; consumed: boolean; top: number | null }>({
    active: false,
    consumed: false,
    top: null,
  });
  const applyScrollTop = React.useCallback((element: HTMLDivElement, target: number) => {
    const before = element.scrollTop;
    restoring.current.active = true;
    restoring.current.consumed = false;
    try {
      element.scrollTop = target;
    } finally {
      restoring.current.active = false;
    }
    const after = element.scrollTop;
    if (after !== before) {
      restoring.current.top = restoring.current.consumed ? null : after;
    }
  }, []);
  const setQuery = (value: string) => {
    position.current = undefined;
    restoring.current.top = null;
    if (elementRef.current) applyScrollTop(elementRef.current, 0);
    setFilter(value);
  };
  function setOpen(next: boolean) {
    if (!next) remember({ query, pages, position: position.current });
    show(next);
  }
  const onScroll = (event: React.UIEvent<HTMLDivElement>) => {
    const element = event.currentTarget;
    if (restoring.current.active) {
      restoring.current.consumed = true;
      return;
    }
    if (restoring.current.top !== null) {
      const expected = restoring.current.top;
      restoring.current.top = null;
      if (Math.abs(element.scrollTop - expected) <= 1) return;
    }
    if (!isLaidOut(element)) return;
    const rows = element.querySelectorAll<HTMLElement>("[data-result-id]");
    const origin = viewportOrigin(element);
    const scrollTop = element.scrollTop;
    let start = 0;
    let end = rows.length;
    while (start < end) {
      const middle = Math.floor((start + end) / 2);
      const row = rows[middle];
      if (offsetFromRoot(row) - origin + row.offsetHeight > scrollTop) end = middle;
      else start = middle + 1;
    }
    const anchor = rows[start];
    if (anchor && hasRowLayout(anchor)) position.current = {
      top: scrollTop,
      id: anchor.dataset.resultId!,
      offset: offsetFromRoot(anchor) - origin - scrollTop,
    };
  };
  const restore = React.useCallback(() => {
    const saved = position.current;
    const element = elementRef.current;
    if (!element || !saved || !isLaidOut(element)) return;
    const rows = element.querySelectorAll<HTMLElement>("[data-result-id]");
    if (!rows.length) return;
    const row = Array.from(rows).find(item => item.dataset.resultId === saved.id);
    const target = Math.max(
      0,
      row && hasRowLayout(row)
        ? offsetFromRoot(row) - viewportOrigin(element) - saved.offset
        : saved.top,
    );
    applyScrollTop(element, target);
  }, [applyScrollTop]);
  const viewport = React.useCallback((element: HTMLDivElement | null) => {
    elementRef.current = element;
    if (!element) {
      restoring.current.top = null;
      return;
    }
    restore();
  }, [restore]);
  return { open, setOpen, query, setQuery, pages, setPages, viewport, onScroll, restore };
}
