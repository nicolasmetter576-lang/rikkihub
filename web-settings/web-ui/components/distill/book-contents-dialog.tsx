import * as React from "react";
import {
  ArrowLeft,
  Ban,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronUp,
  Copy,
  FileDown,
  FileScan,
  GitMerge,
  Highlighter,
  Loader2,
  Pencil,
  Scissors,
  Search,
  Sparkles,
  Trash2,
  X,
} from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import { distillApi } from "@overlay/lib/distill";
import { PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS } from "./library-surface";
import type {
  DistillMaterial,
  DistillMaterialMatch,
  DistillMaterialSection,
  DistillTextRange,
} from "@overlay/lib/distill-types";
import type { DistillMarkdownRefineMode } from "./distill-extension-contracts";
import {
  computeAllowedRanges,
  getMaterialSampling,
  intersectRanges,
  normalizeRanges,
  snapSurrogateOffset,
  sumRangeChars,
} from "./distill-ranges";
import { formatDistillApiError } from "./job-banner";

const TOC_ROW_HEIGHT = 54;
const TOC_OVERSCAN = 12;
const READER_CHUNK_CHARS = 40_000;
const MAX_REQUEST_CHARS = 180_000;

export function getSectionSubtreeEnd(
  sections: readonly DistillMaterialSection[],
  index: number,
): number {
  const baseLevel = sections[index]?.level ?? 0;
  let end = index + 1;
  while (end < sections.length && sections[end].level > baseLevel) {
    end += 1;
  }
  return end;
}

export function getSectionCheckState(
  sections: readonly DistillMaterialSection[],
  index: number,
): boolean | "indeterminate" {
  const section = sections[index];
  if (!section) return false;
  const end = getSectionSubtreeEnd(sections, index);
  if (end <= index + 1) {
    return section.selected;
  }
  const startCheck = section.end <= section.start ? index + 1 : index;
  let selectedCount = 0;
  const totalCount = end - startCheck;
  for (let i = startCheck; i < end; i += 1) {
    if (sections[i].selected) selectedCount += 1;
  }
  if (selectedCount === 0) return false;
  if (selectedCount === totalCount) return true;
  return "indeterminate";
}

export function toggleSectionSelection(
  sections: readonly DistillMaterialSection[],
  index: number,
): number[] {
  const currentState = getSectionCheckState(sections, index);
  const nextSelected = currentState !== true;
  const end = getSectionSubtreeEnd(sections, index);
  const flags = sections.map((section) => section.selected);
  for (let i = index; i < end; i += 1) {
    flags[i] = nextSelected;
  }
  // Keep zero-length parent container sections aligned with their children.
  for (let i = sections.length - 1; i >= 0; i -= 1) {
    const subEnd = getSectionSubtreeEnd(sections, i);
    if (subEnd > i + 1 && sections[i].end <= sections[i].start) {
      let allChildrenSelected = true;
      for (let j = i + 1; j < subEnd; j += 1) {
        if (!flags[j]) {
          allChildrenSelected = false;
          break;
        }
      }
      flags[i] = allChildrenSelected;
    }
  }
  const selectedIndexes: number[] = [];
  for (let i = 0; i < flags.length; i += 1) {
    if (flags[i]) selectedIndexes.push(i);
  }
  return selectedIndexes;
}

export function sectionDisplayTitle(
  section: DistillMaterialSection,
  index: number,
  t: TFunction<"distill">,
): string {
  const title = section.title.trim();
  if (title) return title;
  const preview = section.preview.trim();
  if (preview) return preview;
  return t("book.untitledPart", { index: index + 1 });
}

export function formatCharCount(chars: number, isZh: boolean): string {
  if (isZh) {
    if (chars >= 10_000) {
      return `${(chars / 10_000).toFixed(1).replace(/\.0$/, "")} 万字`;
    }
    return `${chars.toLocaleString("zh-CN")} 字`;
  }
  if (chars >= 10_000) {
    return `${(chars / 1_000).toFixed(1).replace(/\.0$/, "")}k chars`;
  }
  return `${chars.toLocaleString("en-US")} chars`;
}

export function formatTokenCount(tokens: number, isZh: boolean): string {
  if (isZh) {
    if (tokens >= 100_000) {
      return `${Math.round(tokens / 10_000)} 万`;
    }
    if (tokens >= 10_000) {
      return `${(tokens / 10_000).toFixed(1).replace(/\.0$/, "")} 万`;
    }
    return tokens.toLocaleString("zh-CN");
  }
  if (tokens >= 100_000) {
    return `${Math.round(tokens / 1_000)}k`;
  }
  if (tokens >= 1_000) {
    return `${(tokens / 1_000).toFixed(1).replace(/\.0$/, "")}k`;
  }
  return tokens.toLocaleString("en-US");
}

export function findSectionIndexForOffset(
  sections: readonly DistillMaterialSection[],
  offset: number,
): number {
  if (sections.length === 0) return 0;
  const exactEmpty = sections.findIndex((s) => s.start === offset && s.end === offset);
  if (exactEmpty >= 0) return exactEmpty;
  const containing = sections.findIndex((s) => offset >= s.start && offset < s.end);
  if (containing >= 0) return containing;
  let fallback = 0;
  for (let i = 0; i < sections.length; i += 1) {
    if (sections[i].start <= offset) fallback = i;
  }
  return fallback;
}

export function computeSelectedTextRanges(
  sections: readonly DistillMaterialSection[],
): DistillTextRange[] {
  const ranges: DistillTextRange[] = [];
  for (const section of sections) {
    if (!section.selected || section.end <= section.start) continue;
    const last = ranges[ranges.length - 1];
    if (last && last.end === section.start) {
      last.end = section.end;
    } else {
      ranges.push({ start: section.start, end: section.end });
    }
  }
  return ranges;
}

export function isMaterialExcerpt(sections: readonly DistillMaterialSection[]): boolean {
  return sections.some((s) => !s.selected && !s.supplement && s.end > s.start);
}

export function getSelectedMaterialStats(sections: readonly DistillMaterialSection[]): {
  selectedCount: number;
  totalCount: number;
  selectedChars: number;
  selectedTokens: number;
} {
  let selectedCount = 0;
  let selectedChars = 0;
  let selectedTokens = 0;
  let totalCount = 0;
  for (let index = 0; index < sections.length; index += 1) {
    const section = sections[index];
    // A volume title without text of its own is a heading, not a chapter.
    const isHeading =
      section.end <= section.start && (sections[index + 1]?.level ?? 0) > section.level;
    if (!isHeading) totalCount += 1;
    if (section.selected) {
      if (!isHeading) selectedCount += 1;
      selectedChars += Math.max(0, section.end - section.start);
      selectedTokens += Math.max(0, section.tokens);
    }
  }
  return {
    selectedCount,
    totalCount,
    selectedChars,
    selectedTokens,
  };
}

interface TextParagraph {
  globalStart: number;
  globalEnd: number;
  text: string;
}

function splitTextIntoParagraphs(text: string, sectionStart: number): TextParagraph[] {
  const paragraphs: TextParagraph[] = [];
  let pos = 0;
  while (pos < text.length) {
    const nl = text.indexOf("\n", pos);
    const lineEnd = nl === -1 ? text.length : nl;
    const line = text.slice(pos, lineEnd);
    if (line.trim().length > 0) {
      paragraphs.push({
        globalStart: sectionStart + pos,
        globalEnd: sectionStart + lineEnd,
        text: line,
      });
    }
    pos = nl === -1 ? text.length : nl + 1;
  }
  return paragraphs;
}

function hasActiveTextSelection(): boolean {
  if (typeof window === "undefined") return false;
  const sel = window.getSelection();
  return Boolean(sel && !sel.isCollapsed && sel.toString().trim().length > 0);
}

function findParagraphElement(node: Node | null, root: HTMLElement): HTMLElement | null {
  let current: Node | null = node;
  while (current && current !== root) {
    if (
      current instanceof HTMLElement &&
      current.hasAttribute("data-para-start") &&
      current.hasAttribute("data-para-end")
    ) {
      return current;
    }
    current = current.parentNode;
  }
  return null;
}

function measureLocalOffsetInParagraph(paraEl: HTMLElement, node: Node, offset: number): number {
  const probe = document.createRange();
  probe.selectNodeContents(paraEl);
  probe.setEnd(node, offset);
  return probe.toString().length;
}

/**
 * Resolve the user's DOM selection inside the reader container into an exact UTF-16 half-open
 * `[start, end)` range anchored to the material's absolute coordinates without string search.
 */
function resolveReaderSelectionRange(
  root: HTMLElement | null,
  loadedText: string,
  sectionStart: number,
  loadedEnd: number,
): { range: DistillTextRange; text: string } | null {
  if (!root || typeof window === "undefined") return null;
  const sel = window.getSelection();
  if (!sel || sel.isCollapsed || sel.rangeCount === 0) return null;
  const domRange = sel.getRangeAt(0);
  if (
    !root.contains(domRange.commonAncestorContainer) &&
    !root.contains(domRange.startContainer) &&
    !root.contains(domRange.endContainer)
  ) {
    return null;
  }

  let startGlobal: number | null = null;
  let endGlobal: number | null = null;

  const startPara = findParagraphElement(domRange.startContainer, root);
  if (startPara) {
    const paraStart = Number(startPara.getAttribute("data-para-start"));
    const paraEnd = Number(startPara.getAttribute("data-para-end"));
    if (Number.isFinite(paraStart) && Number.isFinite(paraEnd)) {
      const local = measureLocalOffsetInParagraph(
        startPara,
        domRange.startContainer,
        domRange.startOffset,
      );
      startGlobal = Math.min(paraEnd, paraStart + local);
    }
  }

  const endPara = findParagraphElement(domRange.endContainer, root);
  if (endPara) {
    const paraStart = Number(endPara.getAttribute("data-para-start"));
    const paraEnd = Number(endPara.getAttribute("data-para-end"));
    if (Number.isFinite(paraStart) && Number.isFinite(paraEnd)) {
      const local = measureLocalOffsetInParagraph(
        endPara,
        domRange.endContainer,
        domRange.endOffset,
      );
      endGlobal = Math.min(paraEnd, paraStart + local);
    }
  }

  if (startGlobal === null || endGlobal === null) {
    const allParas = Array.from(root.querySelectorAll<HTMLElement>("[data-para-start]"));
    for (const paraEl of allParas) {
      if (!domRange.intersectsNode(paraEl)) continue;
      const paraStart = Number(paraEl.getAttribute("data-para-start"));
      const paraEnd = Number(paraEl.getAttribute("data-para-end"));
      if (!Number.isFinite(paraStart) || !Number.isFinite(paraEnd)) continue;
      if (startGlobal === null) startGlobal = paraStart;
      endGlobal = paraEnd;
    }
  }

  if (startGlobal === null || endGlobal === null || endGlobal <= startGlobal) return null;

  const clampedStart = Math.max(sectionStart, Math.min(loadedEnd, startGlobal));
  const clampedEnd = Math.max(clampedStart, Math.min(loadedEnd, endGlobal));
  const localStart = snapSurrogateOffset(loadedText, clampedStart - sectionStart, false);
  const localEnd = snapSurrogateOffset(loadedText, clampedEnd - sectionStart, true);
  if (localEnd <= localStart) return null;

  const text = loadedText.slice(localStart, localEnd);
  if (text.trim().length === 0) return null;

  return {
    range: {
      start: sectionStart + localStart,
      end: sectionStart + localEnd,
    },
    text,
  };
}

export interface BookContentsDialogProps {
  open: boolean;
  material: DistillMaterial | null;
  initialFocusSection?: number | null;
  initialReaderRange?: DistillTextRange | null;
  busyEdit?: boolean;
  onOpenChange: (open: boolean) => void;
  onSelectSections: (materialId: string, selectedIndexes: number[]) => void;
  onRenameSection: (
    materialId: string,
    sectionIndex: number,
    title: string,
  ) => Promise<DistillMaterial | null>;
  onSplitSection: (
    materialId: string,
    offset: number,
    title?: string,
  ) => Promise<DistillMaterial | null>;
  onMergeUpSection: (
    materialId: string,
    sectionIndex: number,
  ) => Promise<DistillMaterial | null>;
  onAddSampleRange?: (
    materialId: string,
    range: DistillTextRange,
  ) => Promise<DistillMaterial | null>;
  onExcludeRange?: (
    materialId: string,
    range: DistillTextRange,
  ) => Promise<DistillMaterial | null>;
  onRemoveExcludedRange?: (
    materialId: string,
    range: DistillTextRange,
  ) => Promise<DistillMaterial | null>;
  onConfirmRangesReviewed?: (materialId: string) => Promise<DistillMaterial | null>;
  onOpenPdfProofread?: (material: DistillMaterial, initialPage?: number | null) => void;
  onOpenMarkdownRefine?: (material: DistillMaterial, mode: DistillMarkdownRefineMode) => void;
}

export function BookContentsDialog({
  open,
  material,
  initialFocusSection = null,
  initialReaderRange = null,
  busyEdit = false,
  onOpenChange,
  onSelectSections,
  onRenameSection,
  onSplitSection,
  onMergeUpSection,
  onAddSampleRange,
  onExcludeRange,
  onRemoveExcludedRange,
  onConfirmRangesReviewed,
  onOpenPdfProofread,
  onOpenMarkdownRefine,
}: BookContentsDialogProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");

  const [searchQuery, setSearchQuery] = React.useState("");
  const [searchMatches, setSearchMatches] = React.useState<DistillMaterialMatch[]>([]);
  const [searchTruncated, setSearchTruncated] = React.useState(false);
  const [searchingText, setSearchingText] = React.useState(false);

  const [readerSectionIndex, setReaderSectionIndex] = React.useState<number | null>(null);
  const [highlightRange, setHighlightRange] = React.useState<DistillTextRange | null>(null);
  const [focusedTocSection, setFocusedTocSection] = React.useState<number | null>(null);
  const [excludedExpanded, setExcludedExpanded] = React.useState(false);
  const [readerSelection, setReaderSelection] = React.useState<{
    range: DistillTextRange;
    text: string;
  } | null>(null);

  const [loadedText, setLoadedText] = React.useState("");
  const [loadedEnd, setLoadedEnd] = React.useState(0);
  const [loadingText, setLoadingText] = React.useState(false);
  const [loadingMore, setLoadingMore] = React.useState(false);
  const [textError, setTextError] = React.useState<string | null>(null);
  const [textReloadNonce, setTextReloadNonce] = React.useState(0);
  const [activeSplitOffset, setActiveSplitOffset] = React.useState<number | null>(null);
  const [renameSectionOpen, setRenameSectionOpen] = React.useState(false);

  const tocScrollRef = React.useRef<HTMLDivElement>(null);
  const [tocScrollTop, setTocScrollTop] = React.useState(0);
  const [tocViewportHeight, setTocViewportHeight] = React.useState(480);

  const readerScrollRef = React.useRef<HTMLDivElement>(null);
  const highlightMarkRef = React.useRef<HTMLElement>(null);

  const sections = material?.sections ?? [];
  const materialId = material?.id ?? null;
  const textAvailable = material?.textAvailable ?? false;
  const materialCharset = material?.charset ?? null;
  const isPdf = (material?.format ?? "").toLowerCase() === "pdf";
  const excludedRanges = React.useMemo(
    () => normalizeRanges(material?.excluded ?? []),
    [material?.excluded],
  );
  const samplingRanges = React.useMemo(() => {
    if (!material) return [];
    const sampling = getMaterialSampling(material);
    if (sampling.mode === "full") return [];
    return intersectRanges(sampling.ranges, computeAllowedRanges(material));
  }, [material]);
  const stats = React.useMemo(() => getSelectedMaterialStats(sections), [sections]);

  const minLevel = React.useMemo(() => {
    if (sections.length === 0) return 1;
    let min = sections[0].level;
    for (let i = 1; i < sections.length; i += 1) {
      if (sections[i].level < min) min = sections[i].level;
    }
    return min;
  }, [sections]);

  const latestSectionsRef = React.useRef(sections);
  latestSectionsRef.current = sections;

  // Reset transient state when dialog opens/closes or caller passes a new jump target.
  React.useEffect(() => {
    if (!open) {
      setReaderSectionIndex(null);
      setHighlightRange(null);
      setActiveSplitOffset(null);
      setRenameSectionOpen(false);
      setFocusedTocSection(null);
      setReaderSelection(null);
      setExcludedExpanded(false);
      return;
    }
    const currentSections = latestSectionsRef.current;
    if (initialReaderRange && currentSections.length > 0) {
      const targetIdx = findSectionIndexForOffset(currentSections, initialReaderRange.start);
      setSearchQuery("");
      setFocusedTocSection(null);
      setHighlightRange(initialReaderRange);
      setReaderSectionIndex(targetIdx);
      setReaderSelection(null);
      return;
    }
    if (initialFocusSection != null) {
      setSearchQuery("");
      setReaderSectionIndex(null);
      setHighlightRange(null);
      setReaderSelection(null);
      setFocusedTocSection(initialFocusSection);
    }
  }, [initialFocusSection, initialReaderRange, open]);

  // Keep reader index valid after structural edits (split / merge / conflict refresh).
  React.useEffect(() => {
    if (readerSectionIndex === null) return;
    if (sections.length === 0) {
      setReaderSectionIndex(null);
    } else if (readerSectionIndex >= sections.length) {
      setReaderSectionIndex(sections.length - 1);
    }
  }, [readerSectionIndex, sections.length]);

  // Measure virtualized TOC viewport height.
  React.useLayoutEffect(() => {
    const el = tocScrollRef.current;
    if (!open || readerSectionIndex !== null || !el) return;
    const update = () => {
      if (el.clientHeight > 0) setTocViewportHeight(el.clientHeight);
    };
    update();
    if (typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(update);
    observer.observe(el);
    return () => observer.disconnect();
  }, [open, readerSectionIndex, searchQuery]);

  // Scroll TOC to target section when jumped from an issue item.
  React.useEffect(() => {
    if (!open || readerSectionIndex !== null || focusedTocSection === null) return;
    const el = tocScrollRef.current;
    if (!el) return;
    const targetTop = Math.max(0, focusedTocSection * TOC_ROW_HEIGHT - tocViewportHeight / 3);
    el.scrollTop = targetTop;
    setTocScrollTop(targetTop);
    const timer = setTimeout(() => {
      setFocusedTocSection(null);
    }, 2400);
    return () => clearTimeout(timer);
  }, [focusedTocSection, open, readerSectionIndex, tocViewportHeight]);

  // Debounced full-text search via backend API.
  const trimmedQuery = searchQuery.trim();
  React.useEffect(() => {
    if (!open || materialId === null || !textAvailable || !trimmedQuery) {
      setSearchMatches([]);
      setSearchTruncated(false);
      setSearchingText(false);
      return;
    }
    let cancelled = false;
    const controller = new AbortController();
    setSearchingText(true);
    const timer = setTimeout(() => {
      void distillApi
        .searchMaterial(materialId, trimmedQuery, { signal: controller.signal })
        .then((res) => {
          if (cancelled) return;
          setSearchMatches(res.matches ?? []);
          setSearchTruncated(Boolean(res.truncated));
        })
        .catch((err) => {
          if (cancelled || (err instanceof Error && err.name === "AbortError")) return;
          setSearchMatches([]);
          setSearchTruncated(false);
        })
        .finally(() => {
          if (!cancelled) setSearchingText(false);
        });
    }, 250);

    return () => {
      cancelled = true;
      clearTimeout(timer);
      controller.abort();
    };
  }, [materialCharset, materialId, open, textAvailable, trimmedQuery]);

  // Filtered TOC indexes (local instant match against title & preview).
  const visibleSectionIndexes = React.useMemo(() => {
    if (!trimmedQuery) {
      return sections.map((_, index) => index);
    }
    const lower = trimmedQuery.toLowerCase();
    const matched: number[] = [];
    for (let i = 0; i < sections.length; i += 1) {
      const s = sections[i];
      if (
        s.title.toLowerCase().includes(lower) ||
        s.preview.toLowerCase().includes(lower)
      ) {
        matched.push(i);
      }
    }
    return matched;
  }, [sections, trimmedQuery]);

  // Reset TOC scroll when query changes.
  React.useEffect(() => {
    if (tocScrollRef.current) {
      tocScrollRef.current.scrollTop = 0;
    }
    setTocScrollTop(0);
  }, [trimmedQuery]);

  // Load section text on demand (chunked, or up to search highlight offset).
  const activeSection =
    readerSectionIndex !== null ? (sections[readerSectionIndex] ?? null) : null;
  const activeSectionStart = activeSection?.start ?? 0;
  const activeSectionEnd = activeSection?.end ?? 0;

  // Depends on what decides the text, not on the material object: selecting chapters replaces that
  // object while the text and the reading position must stay.
  React.useEffect(() => {
    if (!open || materialId === null || readerSectionIndex === null) return;
    if (!textAvailable) {
      setLoadedText("");
      setLoadedEnd(activeSectionStart);
      setLoadingText(false);
      setTextError(null);
      return;
    }
    if (activeSectionEnd <= activeSectionStart) {
      setLoadedText("");
      setLoadedEnd(activeSectionStart);
      setLoadingText(false);
      setTextError(null);
      return;
    }

    const needUpTo =
      highlightRange &&
      highlightRange.start >= activeSectionStart &&
      highlightRange.start < activeSectionEnd
        ? Math.min(activeSectionEnd, Math.max(activeSectionStart + READER_CHUNK_CHARS, highlightRange.end + 4_000))
        : Math.min(activeSectionEnd, activeSectionStart + READER_CHUNK_CHARS);

    let cancelled = false;
    const controller = new AbortController();
    setLoadingText(true);
    setTextError(null);
    setActiveSplitOffset(null);

    const loadInitial = async () => {
      try {
        let cursor = activeSectionStart;
        const parts: string[] = [];
        while (cursor < needUpTo) {
          const chunkEnd = Math.min(needUpTo, cursor + MAX_REQUEST_CHARS);
          const text = await distillApi.readMaterialText(materialId, cursor, chunkEnd, {
            signal: controller.signal,
          });
          if (cancelled) return;
          parts.push(text);
          cursor = chunkEnd;
        }
        setLoadedText(parts.join(""));
        setLoadedEnd(cursor);
        if (!highlightRange && readerScrollRef.current) {
          readerScrollRef.current.scrollTop = 0;
        }
      } catch (err) {
        if (cancelled || (err instanceof Error && err.name === "AbortError")) return;
        setTextError(formatDistillApiError(t, err, "book.loadTextFailed", isZh));
      } finally {
        if (!cancelled) setLoadingText(false);
      }
    };

    void loadInitial();

    return () => {
      cancelled = true;
      controller.abort();
    };
  }, [
    activeSectionEnd,
    activeSectionStart,
    highlightRange,
    isZh,
    materialCharset,
    materialId,
    open,
    readerSectionIndex,
    t,
    textAvailable,
    textReloadNonce,
  ]);

  // Scroll highlighted search match into view once text finishes loading.
  React.useEffect(() => {
    if (!highlightRange || loadingText) return;
    const mark = highlightMarkRef.current;
    if (mark) {
      mark.scrollIntoView({ block: "center", behavior: "smooth" });
    }
  }, [highlightRange, loadedText, loadingText]);

  const handleLoadMoreText = React.useCallback(async () => {
    if (!material || !activeSection || loadingMore || loadingText) return;
    if (loadedEnd >= activeSection.end) return;
    setLoadingMore(true);
    setTextError(null);
    try {
      const nextEnd = Math.min(activeSection.end, loadedEnd + READER_CHUNK_CHARS);
      const chunk = await distillApi.readMaterialText(material.id, loadedEnd, nextEnd);
      setLoadedText((prev) => prev + chunk);
      setLoadedEnd(nextEnd);
    } catch (err) {
      setTextError(formatDistillApiError(t, err, "book.loadTextFailed", isZh));
    } finally {
      setLoadingMore(false);
    }
  }, [activeSection, isZh, loadedEnd, loadingMore, loadingText, material, t]);

  const handleReaderScroll = (event: React.UIEvent<HTMLDivElement>) => {
    const el = event.currentTarget;
    if (
      activeSection &&
      loadedEnd < activeSection.end &&
      !loadingMore &&
      !loadingText &&
      el.scrollHeight - el.scrollTop - el.clientHeight < 260
    ) {
      void handleLoadMoreText();
    }
  };

  const openSectionReader = (index: number, highlight: DistillTextRange | null = null) => {
    setHighlightRange(highlight);
    setActiveSplitOffset(null);
    setReaderSelection(null);
    setReaderSectionIndex(index);
  };

  const syncReaderSelection = React.useCallback(() => {
    if (!open || readerSectionIndex === null || !activeSection) {
      setReaderSelection(null);
      return;
    }
    const resolved = resolveReaderSelectionRange(
      readerScrollRef.current,
      loadedText,
      activeSection.start,
      loadedEnd,
    );
    setReaderSelection(resolved);
  }, [activeSection, loadedEnd, loadedText, open, readerSectionIndex]);

  React.useEffect(() => {
    if (!open || readerSectionIndex === null || typeof document === "undefined") return;
    const handleSelectionChange = () => {
      syncReaderSelection();
    };
    document.addEventListener("selectionchange", handleSelectionChange);
    return () => document.removeEventListener("selectionchange", handleSelectionChange);
  }, [open, readerSectionIndex, syncReaderSelection]);

  const clearDomSelection = () => {
    setReaderSelection(null);
    if (typeof window !== "undefined") {
      window.getSelection()?.removeAllRanges();
    }
  };

  const handleAddSelectionToSamples = async () => {
    if (!material || !readerSelection || !onAddSampleRange || busyEdit) return;
    const updated = await onAddSampleRange(material.id, readerSelection.range);
    if (updated) {
      clearDomSelection();
      toast.success(t("sampling.addedSampleToast"));
    }
  };

  const handleExcludeSelection = async () => {
    if (!material || !readerSelection || !onExcludeRange || busyEdit) return;
    const updated = await onExcludeRange(material.id, readerSelection.range);
    if (updated) {
      clearDomSelection();
      toast.success(t("sampling.excludedToast"));
    }
  };

  const handleCopyReaderSelection = async () => {
    if (!readerSelection) return;
    try {
      await copyTextToClipboard(readerSelection.text);
      toast.success(t("common.copied"));
    } catch {
      toast.error(t("library.copyFailed"));
    }
  };

  const handleSelectAll = () => {
    if (!material) return;
    onSelectSections(
      material.id,
      sections.map((_, index) => index),
    );
  };

  const handleSelectBodyOnly = () => {
    if (!material) return;
    const bodyIndexes: number[] = [];
    for (let i = 0; i < sections.length; i += 1) {
      if (!sections[i].supplement) bodyIndexes.push(i);
    }
    onSelectSections(material.id, bodyIndexes);
  };

  const handleSelectNone = () => {
    if (!material) return;
    onSelectSections(material.id, []);
  };

  const handleToggleSection = (index: number) => {
    if (!material) return;
    onSelectSections(material.id, toggleSectionSelection(sections, index));
  };

  const handleConfirmRenameSection = async (nextTitle: string) => {
    if (!material || readerSectionIndex === null) return;
    const updated = await onRenameSection(material.id, readerSectionIndex, nextTitle.trim());
    if (updated) {
      setRenameSectionOpen(false);
    }
  };

  const handleSplitAtOffset = async (offset: number) => {
    if (!material || readerSectionIndex === null || busyEdit) return;
    const currentIndex = readerSectionIndex;
    const updated = await onSplitSection(material.id, offset, "");
    if (updated) {
      setActiveSplitOffset(null);
      setHighlightRange(null);
      setReaderSectionIndex(Math.min(currentIndex + 1, Math.max(0, updated.sections.length - 1)));
      toast.success(t("book.splitToast"));
    }
  };

  const handleMergeUp = async () => {
    if (!material || readerSectionIndex === null || readerSectionIndex <= 0 || busyEdit) return;
    const targetIndex = readerSectionIndex - 1;
    const updated = await onMergeUpSection(material.id, readerSectionIndex);
    if (updated) {
      setActiveSplitOffset(null);
      setHighlightRange(null);
      setReaderSectionIndex(Math.min(targetIndex, Math.max(0, updated.sections.length - 1)));
      toast.success(t("book.mergedUpToast"));
    }
  };

  const paragraphs = React.useMemo(
    () => (activeSection ? splitTextIntoParagraphs(loadedText, activeSection.start) : []),
    [activeSection, loadedText],
  );

  // Virtual window calculation for TOC list.
  const totalTocRows = visibleSectionIndexes.length;
  const startRow = Math.max(0, Math.floor(tocScrollTop / TOC_ROW_HEIGHT) - TOC_OVERSCAN);
  const endRow = Math.min(
    totalTocRows,
    Math.ceil((tocScrollTop + tocViewportHeight) / TOC_ROW_HEIGHT) + TOC_OVERSCAN,
  );
  const visibleRows = visibleSectionIndexes.slice(startRow, endRow);

  const renderSnippet = (match: DistillMaterialMatch) => {
    const matchLen = Math.max(0, match.end - match.start);
    const before = match.snippet.slice(0, match.snippetStart);
    const hit = match.snippet.slice(match.snippetStart, match.snippetStart + matchLen);
    const after = match.snippet.slice(match.snippetStart + matchLen);
    return (
      <>
        {before}
        <mark className="rounded-xs bg-amber-300/70 px-0.5 text-foreground dark:bg-amber-500/40">
          {hit}
        </mark>
        {after}
      </>
    );
  };

  const renderParagraphText = (para: TextParagraph) => {
    const pStart = para.globalStart;
    const pEnd = para.globalEnd;
    const points = new Set<number>([pStart, pEnd]);

    const addClipped = (range: DistillTextRange) => {
      if (range.end <= pStart || range.start >= pEnd) return;
      points.add(Math.max(pStart, range.start));
      points.add(Math.min(pEnd, range.end));
    };

    if (highlightRange) addClipped(highlightRange);
    for (const r of excludedRanges) addClipped(r);
    for (const r of samplingRanges) addClipped(r);

    if (points.size <= 2) {
      const isHighlight =
        highlightRange != null && highlightRange.start <= pStart && highlightRange.end >= pEnd;
      const isExcluded = excludedRanges.some((r) => r.start <= pStart && r.end >= pEnd);
      const isSampled = samplingRanges.some((r) => r.start <= pStart && r.end >= pEnd);
      if (!isHighlight && !isExcluded && !isSampled) return para.text;
    }

    const sorted = Array.from(points).sort((a, b) => a - b);
    let assignedMarkRef = false;

    return sorted.slice(0, -1).map((segStart, idx) => {
      const segEnd = sorted[idx + 1];
      const text = para.text.slice(segStart - pStart, segEnd - pStart);
      if (!text) return null;

      const isHighlight =
        highlightRange != null && highlightRange.start <= segStart && highlightRange.end >= segEnd;
      const isExcluded = excludedRanges.some((r) => r.start <= segStart && r.end >= segEnd);
      const isSampled = samplingRanges.some((r) => r.start <= segStart && r.end >= segEnd);

      if (isHighlight) {
        const refProp = !assignedMarkRef ? highlightMarkRef : undefined;
        assignedMarkRef = true;
        return (
          <mark
            key={segStart}
            ref={refProp}
            className="rounded-xs bg-amber-300/80 text-foreground dark:bg-amber-500/45"
          >
            {text}
          </mark>
        );
      }
      if (isExcluded) {
        return (
          <span
            key={segStart}
            title={t("sampling.excludedSegmentTitle")}
            className="rounded-xs bg-destructive/15 text-muted-foreground line-through decoration-destructive/70"
          >
            {text}
          </span>
        );
      }
      if (isSampled) {
        return (
          <span
            key={segStart}
            title={t("sampling.sampledSegmentTitle")}
            className="rounded-xs bg-primary/15 text-foreground"
          >
            {text}
          </span>
        );
      }
      return <React.Fragment key={segStart}>{text}</React.Fragment>;
    });
  };

  const currentReaderTitle =
    activeSection && readerSectionIndex !== null
      ? sectionDisplayTitle(activeSection, readerSectionIndex, t)
      : "";

  const currentReaderCheckState =
    readerSectionIndex !== null ? getSectionCheckState(sections, readerSectionIndex) : false;

  return (
    <>
      <Dialog open={open} onOpenChange={onOpenChange}>
        <DialogContent
          className="flex h-[88dvh] max-h-[88dvh] w-full max-w-[calc(100%-1rem)] flex-col gap-0 overflow-hidden p-0 sm:max-w-3xl"
          onEscapeKeyDown={(event) => {
            if (renameSectionOpen) return;
            if (readerSelection) {
              event.preventDefault();
              clearDomSelection();
              return;
            }
            if (readerSectionIndex !== null) {
              event.preventDefault();
              setReaderSectionIndex(null);
              setHighlightRange(null);
              setActiveSplitOffset(null);
            }
          }}
        >
          {readerSectionIndex === null ? (
            /* ---- TOC View ---- */
            <>
              <DialogHeader className="shrink-0 border-b px-4 py-3 pr-10 text-left">
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div className="min-w-0 flex-1">
                    <DialogTitle className="truncate text-base">
                      {material?.title || material?.fileName || t("book.contentsTitle")}
                    </DialogTitle>
                    <DialogDescription className="flex flex-wrap items-center gap-x-2 text-xs">
                      {material?.author && <span className="truncate">{material.author}</span>}
                      <span>
                        {t("book.bookStats", {
                          selected: stats.selectedCount,
                          total: stats.totalCount,
                          chars: formatCharCount(stats.selectedChars, isZh),
                        })}
                      </span>
                      {excludedRanges.length > 0 && (
                        <span>
                          · {t("sampling.excludedCountBadge", { count: excludedRanges.length })}
                        </span>
                      )}
                    </DialogDescription>
                  </div>

                  {material && (
                    <div className="flex flex-wrap items-center gap-1.5">
                      {isPdf && onOpenPdfProofread && (
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          onClick={() => onOpenPdfProofread(material, null)}
                        >
                          <FileScan className="size-3.5" />
                          <span>{t("book.pdfProofreadAction")}</span>
                        </Button>
                      )}
                      {onOpenMarkdownRefine && (
                        <>
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            onClick={() => onOpenMarkdownRefine(material, "export")}
                          >
                            <FileDown className="size-3.5" />
                            <span>{t("book.exportMarkdownAction")}</span>
                          </Button>
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            onClick={() => onOpenMarkdownRefine(material, "refine")}
                          >
                            <Sparkles className="size-3.5" />
                            <span>{t("book.aiRefineAction")}</span>
                          </Button>
                        </>
                      )}
                    </div>
                  )}
                </div>
              </DialogHeader>

              {/* Search bar */}
              <div className="shrink-0 space-y-2 border-b px-3 py-2.5 sm:px-4">
                <div className="relative">
                  <Search className="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground" />
                  <Input
                    value={searchQuery}
                    onChange={(event) => setSearchQuery(event.target.value)}
                    placeholder={t("book.searchPlaceholder")}
                    aria-label={t("book.searchPlaceholder")}
                    className="h-9 pr-8 pl-8 text-sm"
                  />
                  {searchQuery && (
                    <button
                      type="button"
                      onClick={() => setSearchQuery("")}
                      aria-label={t("book.clearSearch")}
                      className="absolute top-1/2 right-2 -translate-y-1/2 rounded-xs p-1 text-muted-foreground hover:bg-accent hover:text-foreground"
                    >
                      <X className="size-3.5" />
                    </button>
                  )}
                </div>

                {/* Quick actions row */}
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Button type="button" variant="outline" size="xs" onClick={handleSelectAll}>
                      {t("book.selectAll")}
                    </Button>
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={handleSelectBodyOnly}
                    >
                      {t("book.selectBodyOnly")}
                    </Button>
                    <Button type="button" variant="outline" size="xs" onClick={handleSelectNone}>
                      {t("book.selectNone")}
                    </Button>
                    {excludedRanges.length > 0 && (
                      <Button
                        type="button"
                        variant={excludedExpanded ? "secondary" : "outline"}
                        size="xs"
                        aria-expanded={excludedExpanded}
                        onClick={() => setExcludedExpanded((prev) => !prev)}
                      >
                        <Ban className="size-3" />
                        <span>
                          {t("sampling.excludedCountBadge", { count: excludedRanges.length })}
                        </span>
                        {excludedExpanded ? (
                          <ChevronUp className="size-3" />
                        ) : (
                          <ChevronDown className="size-3" />
                        )}
                      </Button>
                    )}
                  </div>
                  <span className="text-xs tabular-nums text-muted-foreground">
                    {t("book.selectedSummary", {
                      selected: stats.selectedCount,
                      total: stats.totalCount,
                    })}
                  </span>
                </div>

                {material?.rangesNeedReview && onConfirmRangesReviewed && (
                  <div
                    role="alert"
                    className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-2.5 py-2 text-xs text-amber-800 dark:text-amber-200"
                  >
                    <span className="min-w-0 flex-1">
                      {t("sampling.reviewMaterialSummary", {
                        samples: samplingRanges.length,
                        sampleChars: formatCharCount(sumRangeChars(samplingRanges), isZh),
                        excluded: excludedRanges.length,
                        excludedChars: formatCharCount(sumRangeChars(excludedRanges), isZh),
                      })}
                    </span>
                    <Button
                      type="button"
                      variant="secondary"
                      size="xs"
                      disabled={busyEdit}
                      onClick={() => void onConfirmRangesReviewed(material.id)}
                    >
                      {t("sampling.confirmRangesReviewed")}
                    </Button>
                  </div>
                )}

                {excludedExpanded && excludedRanges.length > 0 && material && (
                  <div className="max-h-36 space-y-1 overflow-y-auto rounded-md border bg-muted/25 p-2 text-xs">
                    {excludedRanges.map((range) => {
                      const secIdx = findSectionIndexForOffset(sections, range.start);
                      const sec = sections[secIdx];
                      const secTitle = sec
                        ? sectionDisplayTitle(sec, secIdx, t)
                        : t("book.untitledPart", { index: secIdx + 1 });
                      return (
                        <div
                          key={`${range.start}-${range.end}`}
                          className="flex items-center justify-between gap-2 rounded bg-background/80 px-2 py-1"
                        >
                          <button
                            type="button"
                            onClick={() => openSectionReader(secIdx, range)}
                            className="min-w-0 flex-1 truncate text-left hover:text-primary"
                          >
                            <span className="font-medium text-foreground">{secTitle}</span>
                            <span className="ml-1.5 tabular-nums text-muted-foreground">
                              ({formatCharCount(range.end - range.start, isZh)})
                            </span>
                          </button>
                          {onRemoveExcludedRange && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="xs"
                              disabled={busyEdit}
                              onClick={() => void onRemoveExcludedRange(material.id, range)}
                            >
                              <Trash2 className="size-3" />
                              <span>{t("sampling.restoreExcluded")}</span>
                            </Button>
                          )}
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>

              {/* TOC list + optional full-text search results below */}
              <div className="flex min-h-0 flex-1 flex-col overflow-hidden">
                {trimmedQuery && (
                  <div className="shrink-0 border-b bg-muted/30 px-3 py-1 text-xs font-medium text-muted-foreground sm:px-4">
                    {t("book.matchedChapters", { count: totalTocRows })}
                  </div>
                )}

                <div
                  ref={tocScrollRef}
                  onScroll={(event) => setTocScrollTop(event.currentTarget.scrollTop)}
                  className={cn(
                    "min-h-0 overflow-y-auto",
                    trimmedQuery ? "max-h-[45%] shrink-0 border-b" : "flex-1",
                  )}
                >
                  {totalTocRows === 0 ? (
                    <p className="px-4 py-6 text-center text-xs text-muted-foreground">
                      {t("book.noSearchResults")}
                    </p>
                  ) : (
                    <div
                      className="relative w-full"
                      style={{ height: totalTocRows * TOC_ROW_HEIGHT }}
                    >
                      <div
                        className="absolute right-0 left-0"
                        style={{ transform: `translateY(${startRow * TOC_ROW_HEIGHT}px)` }}
                      >
                        {visibleRows.map((sectionIndex) => {
                          const section = sections[sectionIndex];
                          const checkState = getSectionCheckState(sections, sectionIndex);
                          const indentPx = Math.min(Math.max(0, section.level - minLevel), 4) * 16;
                          const hasTitle = section.title.trim().length > 0;
                          const label = sectionDisplayTitle(section, sectionIndex, t);
                          const charLen = sections[getSectionSubtreeEnd(sections, sectionIndex) - 1].end - section.start;
                          const isFocused = focusedTocSection === sectionIndex;

                          return (
                            <div
                              key={sectionIndex}
                              style={{ height: TOC_ROW_HEIGHT, paddingLeft: 12 + indentPx }}
                              className={cn(
                                "flex items-center gap-2 border-b border-border/50 pr-3 transition-colors hover:bg-accent/40",
                                isFocused && "bg-primary/10 ring-1 ring-inset ring-primary/40",
                              )}
                            >
                              <Checkbox
                                checked={checkState}
                                onCheckedChange={() => handleToggleSection(sectionIndex)}
                                aria-label={t("book.toggleSection", { title: label })}
                                className="shrink-0"
                              />
                              <button
                                type="button"
                                onClick={() => openSectionReader(sectionIndex)}
                                aria-label={t("book.openSection", { title: label })}
                                className="flex min-w-0 flex-1 flex-col justify-center py-1 text-left focus-visible:outline-2 focus-visible:outline-ring"
                              >
                                <span
                                  className={cn(
                                    "truncate text-sm leading-snug",
                                    hasTitle ? "text-foreground" : "text-muted-foreground",
                                  )}
                                >
                                  {label}
                                </span>
                                {section.supplement && (
                                  <span className="truncate text-[11px] leading-tight text-muted-foreground">
                                    {t("book.supplementHint")}
                                  </span>
                                )}
                              </button>
                              <span className="shrink-0 text-xs tabular-nums text-muted-foreground">
                                {formatCharCount(charLen, isZh)}
                              </span>
                            </div>
                          );
                        })}
                      </div>
                    </div>
                  )}
                </div>

                {/* Full-text search matches below */}
                {trimmedQuery && (
                  <div className="flex min-h-0 flex-1 flex-col overflow-hidden">
                    <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b bg-muted/30 px-3 py-1 text-xs text-muted-foreground sm:px-4">
                      <span className="font-medium">
                        {t("book.textMatches", { count: searchMatches.length })}
                      </span>
                      {searchingText && (
                        <span className="flex items-center gap-1">
                          <Loader2 className="size-3 motion-safe:animate-spin" />
                          <span>{t("book.searching")}</span>
                        </span>
                      )}
                      {!searchingText && searchTruncated && (
                        <span>{t("book.textMatchesTruncated", { count: searchMatches.length })}</span>
                      )}
                    </div>

                    <div className="min-h-0 flex-1 overflow-y-auto">
                      {!material?.textAvailable ? (
                        <p className="px-4 py-4 text-xs text-muted-foreground">
                          {t("book.textUnavailable")}
                        </p>
                      ) : !searchingText && searchMatches.length === 0 ? (
                        <p className="px-4 py-6 text-center text-xs text-muted-foreground">
                          {t("book.noSearchResults")}
                        </p>
                      ) : (
                        <ul className="divide-y divide-border/50">
                          {searchMatches.map((match, idx) => {
                            // Chapters may have been split or merged since the search ran.
                            const sectionIndex = findSectionIndexForOffset(sections, match.start);
                            const sec = sections[sectionIndex];
                            const secLabel = sec
                              ? sectionDisplayTitle(sec, sectionIndex, t)
                              : t("book.untitledPart", { index: sectionIndex + 1 });
                            return (
                              <li key={`${sectionIndex}-${match.start}-${idx}`}>
                                <button
                                  type="button"
                                  onClick={() =>
                                    openSectionReader(sectionIndex, {
                                      start: match.start,
                                      end: match.end,
                                    })
                                  }
                                  className="flex w-full flex-col gap-0.5 px-3 py-2 text-left transition-colors hover:bg-accent/50 sm:px-4"
                                >
                                  <span className="truncate text-xs font-medium text-primary">
                                    {secLabel}
                                  </span>
                                  <span className="line-clamp-2 text-xs leading-relaxed text-muted-foreground">
                                    {renderSnippet(match)}
                                  </span>
                                </button>
                              </li>
                            );
                          })}
                        </ul>
                      )}
                    </div>
                  </div>
                )}
              </div>
            </>
          ) : (
            /* ---- Section Reader View ---- */
            <>
              <DialogHeader className="shrink-0 space-y-2 border-b px-3 py-2.5 pr-10 text-left sm:px-4">
                <div className="flex items-center gap-2">
                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    onClick={() => {
                      setReaderSectionIndex(null);
                      setHighlightRange(null);
                      setActiveSplitOffset(null);
                    }}
                    aria-label={t("book.backToContents")}
                    className="shrink-0"
                  >
                    <ArrowLeft className="size-3.5" />
                    <span>{t("book.contentsTitle")}</span>
                  </Button>
                  <DialogTitle className="min-w-0 flex-1 truncate text-sm font-semibold">
                    {currentReaderTitle}
                  </DialogTitle>
                </div>
                <DialogDescription className="sr-only">
                  {t("book.paragraphSplitHint")}
                </DialogDescription>

                <div className="flex flex-wrap items-center justify-between gap-1.5">
                  <div className="flex flex-wrap items-center gap-1.5">
                    <label className="flex cursor-pointer items-center gap-1.5 rounded-md border px-2 py-1 text-xs">
                      <Checkbox
                        checked={currentReaderCheckState}
                        onCheckedChange={() => handleToggleSection(readerSectionIndex)}
                        aria-label={t("book.toggleCurrentChapter")}
                      />
                      <span>{t("book.toggleCurrentChapter")}</span>
                    </label>

                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      disabled={readerSectionIndex <= 0}
                      onClick={() => openSectionReader(readerSectionIndex - 1)}
                      aria-label={t("book.prevChapter")}
                    >
                      <ChevronLeft className="size-3.5" />
                      <span>{t("book.prevChapter")}</span>
                    </Button>
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      disabled={readerSectionIndex >= sections.length - 1}
                      onClick={() => openSectionReader(readerSectionIndex + 1)}
                      aria-label={t("book.nextChapter")}
                    >
                      <span>{t("book.nextChapter")}</span>
                      <ChevronRight className="size-3.5" />
                    </Button>
                  </div>

                  <div className="flex flex-wrap items-center gap-1.5">
                    {material && isPdf && onOpenPdfProofread && (
                      <Button
                        type="button"
                        variant="outline"
                        size="xs"
                        onClick={() => onOpenPdfProofread(material, null)}
                      >
                        <FileScan className="size-3" />
                        <span>{t("book.pdfProofreadAction")}</span>
                      </Button>
                    )}
                    {material && onOpenMarkdownRefine && (
                      <>
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          onClick={() => onOpenMarkdownRefine(material, "export")}
                        >
                          <FileDown className="size-3" />
                          <span>{t("book.exportMarkdownAction")}</span>
                        </Button>
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          onClick={() => onOpenMarkdownRefine(material, "refine")}
                        >
                          <Sparkles className="size-3" />
                          <span>{t("book.aiRefineAction")}</span>
                        </Button>
                      </>
                    )}
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      disabled={busyEdit}
                      onClick={() => setRenameSectionOpen(true)}
                    >
                      <Pencil className="size-3" />
                      <span>{t("book.renameSection")}</span>
                    </Button>
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      disabled={busyEdit || readerSectionIndex <= 0}
                      onClick={() => void handleMergeUp()}
                    >
                      <GitMerge className="size-3" />
                      <span>{t("book.mergeUp")}</span>
                    </Button>
                  </div>
                </div>

                {/* Inline chapter rename strip (eliminates nested CreateNameDialog) */}
                {renameSectionOpen && (
                  <form
                    onSubmit={(event) => {
                      event.preventDefault();
                      const input = event.currentTarget.elements.namedItem(
                        "rename-section-input",
                      ) as HTMLInputElement | null;
                      void handleConfirmRenameSection(input?.value ?? activeSection?.title ?? "");
                    }}
                    className="flex flex-wrap items-center gap-2 rounded-md border border-primary/35 bg-primary/5 p-2"
                  >
                    <Input
                      name="rename-section-input"
                      defaultValue={activeSection?.title ?? ""}
                      disabled={busyEdit}
                      placeholder={t("book.renameSectionPlaceholder")}
                      className="h-9 min-w-[160px] flex-1 bg-background text-xs sm:h-8"
                      autoFocus
                    />
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      className={TOUCH_BTN_CLASS}
                      disabled={busyEdit}
                      onClick={() => setRenameSectionOpen(false)}
                    >
                      {t("common.cancel")}
                    </Button>
                    <Button
                      type="submit"
                      size="xs"
                      className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                      disabled={busyEdit}
                    >
                      {t("common.save")}
                    </Button>
                  </form>
                )}

                {readerSelection && (
                  <div
                    role="region"
                    aria-label={t("sampling.readerSelectionBar")}
                    className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-primary/40 bg-primary/5 px-2.5 py-1.5 text-xs"
                  >
                    <span className="font-medium text-foreground tabular-nums">
                      {t("sampling.readerSelectedSummary", {
                        count: readerSelection.range.end - readerSelection.range.start,
                      })}
                    </span>
                    <div className="flex flex-wrap items-center gap-1.5">
                      {onAddSampleRange && (
                        <Button
                          type="button"
                          size="xs"
                          disabled={busyEdit}
                          onClick={() => void handleAddSelectionToSamples()}
                        >
                          <Highlighter className="size-3" />
                          <span>{t("sampling.addToSample")}</span>
                        </Button>
                      )}
                      {onExcludeRange && (
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          disabled={busyEdit}
                          onClick={() => void handleExcludeSelection()}
                        >
                          <Ban className="size-3" />
                          <span>{t("sampling.excludeSelection")}</span>
                        </Button>
                      )}
                      <Button
                        type="button"
                        variant="ghost"
                        size="xs"
                        onClick={() => void handleCopyReaderSelection()}
                      >
                        <Copy className="size-3" />
                        <span>{t("common.copy")}</span>
                      </Button>
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-xs"
                        aria-label={t("common.cancel")}
                        onClick={clearDomSelection}
                      >
                        <X className="size-3" />
                      </Button>
                    </div>
                  </div>
                )}
              </DialogHeader>

              <div
                ref={readerScrollRef}
                onScroll={handleReaderScroll}
                onMouseUp={syncReaderSelection}
                onKeyUp={syncReaderSelection}
                className="min-h-0 flex-1 overflow-y-auto px-4 py-3"
              >
                {!material?.textAvailable ? (
                  <p className="text-sm text-muted-foreground">{t("book.textUnavailable")}</p>
                ) : loadingText ? (
                  <p
                    role="status"
                    className="flex items-center gap-2 py-8 text-sm text-muted-foreground"
                  >
                    <Loader2 className="size-4 motion-safe:animate-spin" />
                    <span>{t("book.loadingText")}</span>
                  </p>
                ) : textError ? (
                  <div role="alert" className="space-y-2 py-6 text-sm text-destructive">
                    <p>{textError}</p>
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => {
                        setTextError(null);
                        setTextReloadNonce((n) => n + 1);
                      }}
                    >
                      {t("common.retry")}
                    </Button>
                  </div>
                ) : paragraphs.length === 0 ? (
                  <p className="py-8 text-center text-sm text-muted-foreground">
                    {t("book.emptyChapterText")}
                  </p>
                ) : (
                  <div className="space-y-2.5 pb-6">
                    <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-muted-foreground">
                      <span>{t("book.paragraphSelectionAndSplitHint")}</span>
                      {activeSection?.supplement && (
                        <Badge variant="outline" className="text-[11px] font-normal">
                          {t("book.supplementHint")}
                        </Badge>
                      )}
                    </div>

                    {paragraphs.map((para) => {
                      const canSplitHere =
                        activeSection != null &&
                        para.globalStart > activeSection.start &&
                        para.globalStart < activeSection.end;
                      const isSplitActive = canSplitHere && activeSplitOffset === para.globalStart;

                      return (
                        <div key={para.globalStart} className="space-y-1">
                          {isSplitActive && (
                            <div className="flex items-center gap-2 rounded-md border border-primary/40 bg-primary/5 px-2.5 py-1.5">
                              <Button
                                type="button"
                                size="xs"
                                disabled={busyEdit}
                                onClick={() => void handleSplitAtOffset(para.globalStart)}
                              >
                                <Scissors className="size-3" />
                                <span>{t("book.splitHere")}</span>
                              </Button>
                              <Button
                                type="button"
                                variant="ghost"
                                size="xs"
                                onClick={() => setActiveSplitOffset(null)}
                              >
                                {t("common.cancel")}
                              </Button>
                            </div>
                          )}
                          <p
                            data-para-start={para.globalStart}
                            data-para-end={para.globalEnd}
                            onClick={() => {
                              if (!canSplitHere || hasActiveTextSelection()) return;
                              setActiveSplitOffset((prev) =>
                                prev === para.globalStart ? null : para.globalStart,
                              );
                            }}
                            className={cn(
                              "select-text whitespace-pre-wrap break-words rounded px-1.5 py-0.5 text-sm leading-relaxed text-foreground transition-colors",
                              canSplitHere && "cursor-pointer hover:bg-accent/40",
                              isSplitActive && "bg-primary/5 ring-1 ring-primary/30",
                            )}
                          >
                            {renderParagraphText(para)}
                          </p>
                        </div>
                      );
                    })}

                    {activeSection && loadedEnd < activeSection.end && (
                      <div className="flex justify-center pt-2">
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          disabled={loadingMore}
                          onClick={() => void handleLoadMoreText()}
                        >
                          {loadingMore && (
                            <Loader2 className="size-3.5 motion-safe:animate-spin" />
                          )}
                          <span>
                            {t("book.loadMore", {
                              remaining: formatCharCount(activeSection.end - loadedEnd, isZh),
                            })}
                          </span>
                        </Button>
                      </div>
                    )}
                  </div>
                )}
              </div>
            </>
          )}
        </DialogContent>
      </Dialog>
    </>
  );
}

export default BookContentsDialog;
