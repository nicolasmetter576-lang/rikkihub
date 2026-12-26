import type { TFunction } from "i18next";
import {
  DISTILL_BUILTIN_BLOCK_KEYS,
  type DistillBlockFilter,
  type DistillBlockSummary,
  type DistillBuiltinBlockKey,
  type DistillCombineBlockSelection,
  type DistillLibraryLayout,
  type DistillLibrarySort,
  type DistillMergeSourceSpec,
  type DistillSelectionItem,
  type DistillSourceAttribution,
  type DistillStyleSummary,
} from "./distill-types";

export const DISTILL_LAYOUT_STORAGE_KEY = "rikkihub:distill:layout";

const BUILTIN_KEY_SET = new Set<string>(DISTILL_BUILTIN_BLOCK_KEYS);

export function readDistillLayout(
  storage: Pick<Storage, "getItem"> | null = defaultStorage(),
): DistillLibraryLayout {
  if (!storage) return "single";
  try {
    return storage.getItem(DISTILL_LAYOUT_STORAGE_KEY) === "masonry" ? "masonry" : "single";
  } catch {
    return "single";
  }
}

export function writeDistillLayout(
  layout: DistillLibraryLayout,
  storage: Pick<Storage, "setItem"> | null = defaultStorage(),
): void {
  if (!storage) return;
  try {
    storage.setItem(DISTILL_LAYOUT_STORAGE_KEY, layout);
  } catch {
    // Restricted browser storage still keeps the in-memory layout switch working.
  }
}

function defaultStorage(): Storage | null {
  if (typeof window === "undefined") return null;
  try {
    return window.localStorage;
  } catch {
    return null;
  }
}

export function isBuiltinBlockKey(key: string | null | undefined): key is DistillBuiltinBlockKey {
  return typeof key === "string" && BUILTIN_KEY_SET.has(key);
}

export function resolveBlockDisplayTitle(
  block: { key?: string | null; title?: string | null },
  t: TFunction<"distill">,
): string {
  const customTitle = block.title?.trim();
  if (customTitle) return customTitle;
  if (isBuiltinBlockKey(block.key)) return t(`blocks.${block.key}`);
  return t("blocks.unnamed");
}

export function matchesBlockFilter(
  block: DistillBlockSummary,
  filter: DistillBlockFilter | null,
): boolean {
  if (!filter) return true;
  if (filter.key) return block.key === filter.key;
  if (filter.blockId) return block.id === filter.blockId;
  return false;
}

export function findMatchingBlock(
  style: DistillStyleSummary,
  filter: DistillBlockFilter | null,
): DistillBlockSummary | undefined {
  if (!filter) return undefined;
  return style.blocks.find((block) => matchesBlockFilter(block, filter));
}

export function formatSourceAttributions(sourceMeta: readonly DistillSourceAttribution[]): string {
  return sourceMeta
    .map((entry) => [entry.workTitle.trim(), entry.author.trim()].filter(Boolean).join(" · "))
    .filter(Boolean)
    .join(" / ");
}

/**
 * Resolve card snippet:
 * - When browsing a specific block filter: show that block's preview text.
 * - Otherwise: manual summary -> server effectiveSummary -> positioning -> first non-empty block.
 */
export function resolveStyleSnippet(
  style: DistillStyleSummary,
  blockFilter: DistillBlockFilter | null,
): { text: string; block?: DistillBlockSummary; fromManualSummary: boolean } {
  if (blockFilter) {
    const matched = findMatchingBlock(style, blockFilter);
    return { text: matched?.preview.trim() ?? "", block: matched, fromManualSummary: false };
  }
  const manual = style.summary.trim();
  if (manual) {
    return { text: manual, fromManualSummary: true };
  }
  const effective = style.effectiveSummary?.trim();
  if (effective) {
    return { text: effective, fromManualSummary: false };
  }
  const positioning = style.blocks.find(
    (block) => block.key === "positioning" && block.preview.trim().length > 0,
  );
  if (positioning) {
    return { text: positioning.preview.trim(), block: positioning, fromManualSummary: false };
  }
  const firstEnabled = style.blocks.find(
    (block) => block.enabled && block.preview.trim().length > 0,
  );
  if (firstEnabled) {
    return { text: firstEnabled.preview.trim(), block: firstEnabled, fromManualSummary: false };
  }
  const firstAny = style.blocks.find((block) => block.preview.trim().length > 0);
  if (firstAny) {
    return { text: firstAny.preview.trim(), block: firstAny, fromManualSummary: false };
  }
  return { text: "", fromManualSummary: false };
}

export function collectLibraryTags(styles: readonly DistillStyleSummary[]): string[] {
  const seen = new Set<string>();
  const ordered: string[] = [];
  for (const style of styles) {
    for (const raw of style.tags) {
      const tag = raw.trim();
      if (tag && !seen.has(tag)) {
        seen.add(tag);
        ordered.push(tag);
      }
    }
  }
  return ordered;
}

export function collectLibraryBlockFilters(
  styles: readonly DistillStyleSummary[],
  t: TFunction<"distill">,
): DistillBlockFilter[] {
  const builtInPresent = new Set<string>();
  const customSeen = new Set<string>();
  const customFilters: DistillBlockFilter[] = [];

  for (const style of styles) {
    for (const block of style.blocks) {
      if (!block.hasContent && !block.preview.trim()) continue;
      if (isBuiltinBlockKey(block.key)) {
        builtInPresent.add(block.key);
      } else if (!customSeen.has(block.id)) {
        customSeen.add(block.id);
        customFilters.push({
          blockId: block.id,
          title: resolveBlockDisplayTitle(block, t),
        });
      }
    }
  }

  const orderedBuiltIns: DistillBlockFilter[] = [];
  for (const key of DISTILL_BUILTIN_BLOCK_KEYS) {
    if (builtInPresent.has(key)) {
      orderedBuiltIns.push({ key, title: t(`blocks.${key}`) });
    }
  }
  return [...orderedBuiltIns, ...customFilters];
}

export interface DistillLibraryFilterState {
  query: string;
  favoritesOnly: boolean;
  selectedTag: string | null;
  blockFilter: DistillBlockFilter | null;
  sort: DistillLibrarySort;
}

export function filterAndSortStyles(
  styles: readonly DistillStyleSummary[],
  filter: DistillLibraryFilterState,
): DistillStyleSummary[] {
  const keyword = filter.query.trim().toLocaleLowerCase();

  const matched = styles.filter((style) => {
    if (filter.favoritesOnly && !style.favorite) return false;
    if (filter.selectedTag && !style.tags.includes(filter.selectedTag)) return false;
    if (filter.blockFilter) {
      const block = findMatchingBlock(style, filter.blockFilter);
      if (!block || (!block.hasContent && !block.preview.trim())) return false;
    }
    if (!keyword) return true;
    if (style.name.toLocaleLowerCase().includes(keyword)) return true;
    if (style.summary.toLocaleLowerCase().includes(keyword)) return true;
    if (style.effectiveSummary?.toLocaleLowerCase().includes(keyword)) return true;
    if (
      style.sourceMeta.some(
        (item) =>
          item.workTitle.toLocaleLowerCase().includes(keyword) ||
          item.author.toLocaleLowerCase().includes(keyword),
      )
    ) {
      return true;
    }
    if (style.tags.some((tag) => tag.toLocaleLowerCase().includes(keyword))) return true;
    return style.blocks.some(
      (block) =>
        block.title.toLocaleLowerCase().includes(keyword) ||
        block.preview.toLocaleLowerCase().includes(keyword),
    );
  });

  return [...matched].sort((a, b) => {
    if (filter.sort === "manual_order") {
      if (a.manualOrder !== b.manualOrder) return a.manualOrder - b.manualOrder;
      return b.updatedAt - a.updatedAt || a.id.localeCompare(b.id);
    }
    if (filter.sort === "created_desc") {
      if (b.createdAt !== a.createdAt) return b.createdAt - a.createdAt;
      return a.id.localeCompare(b.id);
    }
    if (filter.sort === "name_asc") {
      const cmp = a.name.localeCompare(b.name);
      if (cmp !== 0) return cmp;
      return b.updatedAt - a.updatedAt;
    }
    if (b.updatedAt !== a.updatedAt) return b.updatedAt - a.updatedAt;
    return a.manualOrder - b.manualOrder || a.id.localeCompare(b.id);
  });
}

export interface MasonryPlacedItem {
  style: DistillStyleSummary;
  index: number;
  column: 0 | 1;
}

/**
 * Distribute cards into two masonry lanes by estimated/measured height, preserving original index.
 * Cards without a valid cover contribute zero cover height (no blank cover placeholder).
 */
export function distributeMasonryColumns(
  styles: readonly DistillStyleSummary[],
  options?: {
    measuredHeights?: ReadonlyMap<string, number>;
    failedCovers?: ReadonlySet<string>;
    expandedIds?: ReadonlySet<string>;
    blockFilter?: DistillBlockFilter | null;
  },
): [MasonryPlacedItem[], MasonryPlacedItem[]] {
  const left: MasonryPlacedItem[] = [];
  const right: MasonryPlacedItem[] = [];
  let leftHeight = 0;
  let rightHeight = 0;

  for (let index = 0; index < styles.length; index += 1) {
    const style = styles[index];
    const measured = options?.measuredHeights?.get(style.id);
    let weight: number;
    if (measured !== undefined && measured > 0) {
      weight = measured;
    } else {
      const hasCover = Boolean(style.coverId && !options?.failedCovers?.has(style.coverId));
      const coverWeight = hasCover ? 220 : 0;
      const snippet = resolveStyleSnippet(style, options?.blockFilter ?? null).text;
      const expanded = options?.expandedIds?.has(style.id) ?? false;
      const textWeight = expanded
        ? Math.min(480, Math.max(88, Math.ceil(snippet.length / 18) * 20))
        : Math.min(132, Math.max(56, Math.ceil(Math.min(snippet.length, 90) / 18) * 20));
      weight = 76 + coverWeight + textWeight;
    }

    if (leftHeight <= rightHeight) {
      left.push({ style, index, column: 0 });
      leftHeight += weight;
    } else {
      right.push({ style, index, column: 1 });
      rightHeight += weight;
    }
  }

  return [left, right];
}

export interface LibraryScrollAnchor {
  styleId: string;
  offset: number;
}

export interface MeasuredCardBox {
  styleId: string;
  index: number;
  column: number;
  top: number;
  bottom: number;
}

/**
 * Pick the scroll anchor across columns:
 * for each column find its first visible card (bottom > viewportTop + 1 with smallest top),
 * then pick the card whose original list index is smallest (mirrors Compose LazyStaggeredGrid).
 */
export function selectLibraryScrollAnchor(
  cards: readonly MeasuredCardBox[],
  viewportTop: number,
): LibraryScrollAnchor | null {
  const firstByColumn = new Map<number, MeasuredCardBox>();
  for (const card of cards) {
    if (card.bottom <= viewportTop + 1) continue;
    const prev = firstByColumn.get(card.column);
    if (!prev || card.top < prev.top) {
      firstByColumn.set(card.column, card);
    }
  }
  let chosen: MeasuredCardBox | null = null;
  for (const candidate of firstByColumn.values()) {
    if (!chosen || candidate.index < chosen.index) {
      chosen = candidate;
    }
  }
  return chosen ? { styleId: chosen.styleId, offset: chosen.top - viewportTop } : null;
}

export function captureLibraryScrollAnchor(
  container: HTMLElement | null,
  stickyTopOffset = 0,
): LibraryScrollAnchor | null {
  if (!container) return null;
  const containerRect = container.getBoundingClientRect();
  const viewportTop = containerRect.top + stickyTopOffset;
  const nodes = container.querySelectorAll<HTMLElement>("[data-distill-card-id]");
  const boxes: MeasuredCardBox[] = [];
  nodes.forEach((node) => {
    const styleId = node.dataset.distillCardId;
    if (!styleId) return;
    const index = Number(node.dataset.distillCardIndex ?? "0");
    const column = Number(node.dataset.distillColumn ?? "0");
    const rect = node.getBoundingClientRect();
    boxes.push({ styleId, index, column, top: rect.top, bottom: rect.bottom });
  });
  return selectLibraryScrollAnchor(boxes, viewportTop);
}

export function restoreLibraryScrollAnchor(
  container: HTMLElement | null,
  anchor: LibraryScrollAnchor | null,
  stickyTopOffset = 0,
): boolean {
  if (!container || !anchor) return false;
  const nodes = container.querySelectorAll<HTMLElement>("[data-distill-card-id]");
  let target: HTMLElement | null = null;
  for (const node of nodes) {
    if (node.dataset.distillCardId === anchor.styleId) {
      target = node;
      break;
    }
  }
  if (!target) return false;
  const viewportTop = container.getBoundingClientRect().top + stickyTopOffset;
  const currentOffset = target.getBoundingClientRect().top - viewportTop;
  const delta = currentOffset - anchor.offset;
  if (Math.abs(delta) > 0.5) {
    container.scrollTop = Math.max(0, container.scrollTop + delta);
  }
  return true;
}

export function selectionKeyForStyle(styleId: string): string {
  return `style:${styleId}`;
}

export function selectionKeyForBlock(styleId: string, blockId: string): string {
  return `block:${styleId}:${blockId}`;
}

export function isStyleWholeSelected(
  selected: readonly DistillSelectionItem[],
  styleId: string,
): boolean {
  const key = selectionKeyForStyle(styleId);
  return selected.some((item) => item.key === key);
}

export function isBlockItemSelected(
  selected: readonly DistillSelectionItem[],
  styleId: string,
  blockId: string,
): boolean {
  const blockKey = selectionKeyForBlock(styleId, blockId);
  const styleKey = selectionKeyForStyle(styleId);
  return selected.some((item) => item.key === blockKey || item.key === styleKey);
}

export function toggleStyleSelection(
  selected: readonly DistillSelectionItem[],
  style: DistillStyleSummary,
  untitledLabel: string,
): DistillSelectionItem[] {
  const styleKey = selectionKeyForStyle(style.id);
  if (selected.some((item) => item.key === styleKey)) {
    return selected.filter((item) => item.key !== styleKey);
  }
  const withoutChildBlocks = selected.filter(
    (item) => !(item.scope === "block" && item.styleId === style.id),
  );
  return [
    ...withoutChildBlocks,
    {
      key: styleKey,
      styleId: style.id,
      styleName: style.name.trim() || untitledLabel,
      scope: "style",
    },
  ];
}

export function toggleBlockSelection(
  selected: readonly DistillSelectionItem[],
  style: DistillStyleSummary,
  block: DistillBlockSummary,
  untitledLabel: string,
  t: TFunction<"distill">,
): DistillSelectionItem[] {
  const styleKey = selectionKeyForStyle(style.id);
  const blockKey = selectionKeyForBlock(style.id, block.id);

  if (selected.some((item) => item.key === styleKey)) {
    const styleName = style.name.trim() || untitledLabel;
    const withoutWhole = selected.filter((item) => item.key !== styleKey);
    const remaining = style.blocks
      .filter((candidate) => candidate.id !== block.id && candidate.enabled && candidate.hasContent)
      .map<DistillSelectionItem>((candidate) => ({
        key: selectionKeyForBlock(style.id, candidate.id),
        styleId: style.id,
        styleName,
        scope: "block",
        blockId: candidate.id,
        blockKey: candidate.key,
        blockTitle: resolveBlockDisplayTitle(candidate, t),
        preview: candidate.preview.trim(),
      }));
    return [...withoutWhole, ...remaining];
  }

  if (selected.some((item) => item.key === blockKey)) {
    return selected.filter((item) => item.key !== blockKey);
  }

  return [
    ...selected,
    {
      key: blockKey,
      styleId: style.id,
      styleName: style.name.trim() || untitledLabel,
      scope: "block",
      blockId: block.id,
      blockKey: block.key,
      blockTitle: resolveBlockDisplayTitle(block, t),
      preview: block.preview.trim(),
    },
  ];
}

export function removeSelectionByKey(
  selected: readonly DistillSelectionItem[],
  key: string,
): DistillSelectionItem[] {
  return selected.filter((item) => item.key !== key);
}

/**
 * Convert cross-filter multi-select items into D1's `DistillMergeSourceSpec[]`.
 * Identically named styles and blocks remain separate items by distinct styleId / blockId.
 */
export function buildSelectionMergeSources(
  selected: readonly DistillSelectionItem[],
): DistillMergeSourceSpec[] {
  const sources: DistillMergeSourceSpec[] = [];
  for (const item of selected) {
    if (item.scope === "style") {
      sources.push({ styleId: item.styleId, versionMode: "current", blockIds: null });
    } else if (item.blockId) {
      sources.push({ styleId: item.styleId, versionMode: "current", blockIds: [item.blockId] });
    }
  }
  return sources;
}

/** Expand selection into A's `DistillCombineBlockSelection[]` preserving order and per-source identity. */
export function buildCombineBlockSelections(
  selected: readonly DistillSelectionItem[],
  stylesById: ReadonlyMap<string, DistillStyleSummary>,
): DistillCombineBlockSelection[] {
  const selections: DistillCombineBlockSelection[] = [];
  for (const item of selected) {
    if (item.scope === "style") {
      const style = stylesById.get(item.styleId);
      if (!style) continue;
      for (const block of style.blocks) {
        if (!block.enabled || (!block.hasContent && !block.preview.trim())) continue;
        selections.push({ sourceStyleId: item.styleId, sourceBlockId: block.id });
      }
    } else if (item.blockId) {
      selections.push({ sourceStyleId: item.styleId, sourceBlockId: item.blockId });
    }
  }
  return selections;
}

export function parseTagsInput(raw: string): string[] {
  const seen = new Set<string>();
  const tags: string[] = [];
  for (const part of raw.split(/[,，、\n]/)) {
    const trimmed = part.trim();
    if (trimmed && !seen.has(trimmed)) {
      seen.add(trimmed);
      tags.push(trimmed);
    }
  }
  return tags;
}

export function formatStylePlainText(
  blocks: ReadonlyArray<{ title: string; content: string; enabled?: boolean }>,
  includeDisabled = false,
): string {
  return blocks
    .filter((block) => (includeDisabled || block.enabled !== false) && block.content.trim().length > 0)
    .map((block) => (block.title.trim() ? `## ${block.title.trim()}\n${block.content}` : block.content))
    .join("\n\n");
}
