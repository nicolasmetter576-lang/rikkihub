export function panelPosition(viewport: HTMLElement) {
  const bounds = viewport.getBoundingClientRect();
  const rows = viewport.querySelectorAll<HTMLElement>("[data-panel-row]");
  let start = 0;
  let end = rows.length;
  while (start < end) {
    const middle = Math.floor((start + end) / 2);
    if (rows[middle].getBoundingClientRect().bottom > bounds.top) end = middle;
    else start = middle + 1;
  }
  const row = rows[start];
  const top = row?.getBoundingClientRect().top;
  if (top == null || top >= bounds.bottom) return { top: viewport.scrollTop, offset: 0 };
  return {
    top: viewport.scrollTop,
    offset: top - bounds.top,
    id: row.dataset.panelRow,
    next: rows[start + 1]?.dataset.panelRow,
    previous: rows[start - 1]?.dataset.panelRow,
  };
}

export function restorePanelPosition(viewport: HTMLElement, saved: ReturnType<typeof panelPosition>) {
  for (const id of [saved.id, saved.next, saved.previous]) {
    if (!id) continue;
    const row = viewport.querySelector<HTMLElement>(`[data-panel-row="${CSS.escape(id)}"]`);
    if (row) {
      viewport.scrollTop += row.getBoundingClientRect().top - viewport.getBoundingClientRect().top - saved.offset;
      return;
    }
  }
  viewport.scrollTop = saved.top;
}
