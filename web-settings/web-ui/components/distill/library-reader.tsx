import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { Drawer as VaulDrawer } from "vaul";
import {
  Check,
  ChevronLeft,
  ChevronRight,
  Copy,
  FilePenLine,
  Flame,
  FlaskConical,
  Loader2,
  Maximize2,
  Minimize2,
  Plus,
  RefreshCw,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { ReadingSurface } from "~/components/reading-surface";
import { Button } from "~/components/ui/button";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import { distillApi } from "@overlay/lib/distill";
import {
  formatStylePlainText,
  isBlockItemSelected,
  isStyleWholeSelected,
  matchesBlockFilter,
  resolveBlockDisplayTitle,
} from "@overlay/lib/distill-library";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import { DISTILL_TRIAL_QUERY_KEYS, distillTrialApi } from "@overlay/lib/distill-trial";
import { snapUtf16Boundary, type FurnaceInput } from "@overlay/lib/distill-furnace";
import { TrialSamplesPanel } from "./trial-samples-panel";
import {
  BlockedActionButton,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
  TOUCH_ICON_CLASS,
} from "./library-surface";
import type {
  DistillBlockFilter,
  DistillBlockSummary,
  DistillSelectionItem,
  DistillStyleSummary,
} from "@overlay/lib/distill-types";

const SNAP_HALF = 0.58;
const SNAP_FULL = 1;
const SNAP_POINTS: (number | string)[] = [SNAP_HALF, SNAP_FULL];

export interface LibraryReaderProps {
  open: boolean;
  styles: readonly DistillStyleSummary[];
  activeStyleId: string | null;
  blockFilter: DistillBlockFilter | null;
  selectionMode: boolean;
  selectedItems: readonly DistillSelectionItem[];
  onNavigate: (styleId: string) => void;
  onClose: (lastViewedStyleId: string | null) => void;
  onEditStyle: (styleId: string) => void;
  onOpenTrial?: (styleId: string) => void;
  onAddToFurnace?: (inputs: FurnaceInput[]) => Promise<void> | void;
  onToggleStyleSelection: (style: DistillStyleSummary) => void;
  onToggleBlockSelection: (style: DistillStyleSummary, block: DistillBlockSummary) => void;
}

function getSelectedText(): string {
  if (typeof window === "undefined") return "";
  return window.getSelection()?.toString() ?? "";
}

export function LibraryReader({
  open,
  styles,
  activeStyleId,
  blockFilter,
  selectionMode,
  selectedItems,
  onNavigate,
  onClose,
  onEditStyle,
  onOpenTrial,
  onAddToFurnace,
  onToggleStyleSelection,
  onToggleBlockSelection,
}: LibraryReaderProps) {
  const { t } = useTranslation("distill");
  const { t: tf } = useTranslation("distillFurnace");
  const [snap, setSnap] = React.useState<number | string | null>(SNAP_HALF);
  const [readerTab, setReaderTab] = React.useState<"style" | "samples">("style");
  const [copied, setCopied] = React.useState(false);
  const [selectedSnippet, setSelectedSnippet] = React.useState("");
  const [selectedExcerpts, setSelectedExcerpts] = React.useState<FurnaceInput[]>([]);
  const touchSwipeRef = React.useRef<{ x: number; y: number; time: number; hadSelection: boolean } | null>(null);
  const bodyRef = React.useRef<HTMLDivElement>(null);

  const currentIndex = React.useMemo(
    () => (activeStyleId ? styles.findIndex((item) => item.id === activeStyleId) : -1),
    [activeStyleId, styles],
  );
  const currentStyle = currentIndex >= 0 ? styles[currentIndex] : null;
  const hasPrev = currentIndex > 0;
  const hasNext = currentIndex >= 0 && currentIndex < styles.length - 1;
  const isFull = snap === SNAP_FULL;

  const detailQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.style(currentStyle?.id ?? ""),
    queryFn: ({ signal }) => distillApi.getStyle(currentStyle!.id, { signal }),
    enabled: open && Boolean(currentStyle?.id),
    retry: false,
    staleTime: 15_000,
  });

  const trialLibraryQuery = useQuery({
    queryKey: DISTILL_TRIAL_QUERY_KEYS.library(currentStyle?.id ?? ""),
    queryFn: ({ signal }) => distillTrialApi.getLibrary(currentStyle!.id, { signal }),
    enabled: open && Boolean(currentStyle?.id),
    retry: false,
    staleTime: 15_000,
  });

  const activeSamples = React.useMemo(
    () => (trialLibraryQuery.data?.samples ?? []).filter((item) => !item.deleted),
    [trialLibraryQuery.data?.samples],
  );

  React.useEffect(() => {
    if (open) {
      setSnap(SNAP_HALF);
      setReaderTab("style");
      setCopied(false);
      setSelectedSnippet("");
      setSelectedExcerpts([]);
    }
  }, [open]);

  React.useEffect(() => {
    setReaderTab("style");
    setCopied(false);
    setSelectedSnippet("");
    setSelectedExcerpts([]);
    if (bodyRef.current) bodyRef.current.scrollTop = 0;
  }, [activeStyleId]);

  const computeReaderExcerpts = React.useCallback((): FurnaceInput[] => {
    if (typeof window === "undefined" || readerTab !== "style") return [];
    const detail = detailQuery.data;
    if (!currentStyle || !detail || detail.id !== currentStyle.id) return [];
    const containerRoot = bodyRef.current;
    if (!containerRoot) return [];
    const sel = window.getSelection();
    if (!sel || sel.isCollapsed || sel.rangeCount === 0) return [];
    const range = sel.getRangeAt(0);
    if (!containerRoot.contains(range.commonAncestorContainer)) return [];

    const blockNodes = containerRoot.querySelectorAll<HTMLElement>("[data-reader-block-id]");
    const out: FurnaceInput[] = [];
    for (const node of blockNodes) {
      if (!range.intersectsNode(node)) continue;
      const blockId = node.dataset.readerBlockId;
      if (!blockId) continue;
      const block = detail.blocks.find((b) => b.id === blockId);
      if (!block || !block.content) continue;

      const sub = document.createRange();
      sub.selectNodeContents(node);
      if (range.compareBoundaryPoints(Range.START_TO_START, sub) > 0) {
        sub.setStart(range.startContainer, range.startOffset);
      }
      if (range.compareBoundaryPoints(Range.END_TO_END, sub) < 0) {
        sub.setEnd(range.endContainer, range.endOffset);
      }

      const preStart = document.createRange();
      preStart.selectNodeContents(node);
      preStart.setEnd(sub.startContainer, sub.startOffset);
      const rawStart = preStart.toString().length;

      const preEnd = document.createRange();
      preEnd.selectNodeContents(node);
      preEnd.setEnd(sub.endContainer, sub.endOffset);
      const rawEnd = preEnd.toString().length;

      const start = snapUtf16Boundary(block.content, rawStart, false);
      const end = snapUtf16Boundary(block.content, rawEnd, true);
      if (end <= start) continue;
      const quote = block.content.slice(start, end);
      if (!quote.trim()) continue;
      out.push({
        kind: "excerpt",
        styleId: detail.id,
        blockId: block.id,
        start,
        end,
        quote,
      });
    }
    return out;
  }, [currentStyle, detailQuery.data, readerTab]);

  React.useEffect(() => {
    if (!open || typeof document === "undefined") return;
    const onSelectionChange = () => {
      const text = getSelectedText().trim();
      setSelectedSnippet(text);
      setSelectedExcerpts(text ? computeReaderExcerpts() : []);
    };
    document.addEventListener("selectionchange", onSelectionChange);
    return () => document.removeEventListener("selectionchange", onSelectionChange);
  }, [computeReaderExcerpts, open]);

  const goPrev = React.useCallback(() => {
    if (!hasPrev) return;
    onNavigate(styles[currentIndex - 1].id);
  }, [currentIndex, hasPrev, onNavigate, styles]);

  const goNext = React.useCallback(() => {
    if (!hasNext) return;
    onNavigate(styles[currentIndex + 1].id);
  }, [currentIndex, hasNext, onNavigate, styles]);

  React.useEffect(() => {
    if (!open || typeof window === "undefined") return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.isComposing) return;
      const target = event.target as HTMLElement | null;
      if (target && (target.tagName === "INPUT" || target.tagName === "TEXTAREA" || target.isContentEditable)) {
        return;
      }
      if (getSelectedText().trim().length > 0) return;
      if (event.key === "ArrowLeft" && hasPrev) {
        event.preventDefault();
        goPrev();
      } else if (event.key === "ArrowRight" && hasNext) {
        event.preventDefault();
        goNext();
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [goNext, goPrev, hasNext, hasPrev, open]);

  const displayBlocks = React.useMemo(() => {
    if (!currentStyle) return [];
    const detail = detailQuery.data;
    if (detail && detail.id === currentStyle.id && detail.blocks.length > 0) {
      const filtered = blockFilter
        ? detail.blocks.filter((block) =>
            blockFilter.key ? block.key === blockFilter.key : block.id === blockFilter.blockId,
          )
        : detail.blocks.filter((block) => block.enabled && block.content.trim().length > 0);
      return filtered.map((block) => ({
        id: block.id,
        key: block.key ?? null,
        title: resolveBlockDisplayTitle(block, t),
        content: block.content,
        enabled: block.enabled,
      }));
    }
    const summaries = blockFilter
      ? currentStyle.blocks.filter((block) => matchesBlockFilter(block, blockFilter))
      : currentStyle.blocks.filter((block) => block.enabled && (block.hasContent || block.preview.trim().length > 0));
    return summaries.map((block) => ({
      id: block.id,
      key: block.key ?? null,
      title: resolveBlockDisplayTitle(block, t),
      content: block.preview,
      enabled: block.enabled,
    }));
  }, [blockFilter, currentStyle, detailQuery.data, t]);

  const matchedSummaryBlock = React.useMemo(() => {
    if (!currentStyle || !blockFilter) return undefined;
    return currentStyle.blocks.find((block) => matchesBlockFilter(block, blockFilter));
  }, [blockFilter, currentStyle]);

  const isSelectedHere = React.useMemo(() => {
    if (!currentStyle) return false;
    if (matchedSummaryBlock) {
      return isBlockItemSelected(selectedItems, currentStyle.id, matchedSummaryBlock.id);
    }
    return isStyleWholeSelected(selectedItems, currentStyle.id);
  }, [currentStyle, matchedSummaryBlock, selectedItems]);

  const handleCopy = async () => {
    const picked = getSelectedText().trim();
    const payload =
      picked ||
      (displayBlocks.length === 1
        ? displayBlocks[0].content
        : formatStylePlainText(displayBlocks, true));
    if (!payload) return;
    try {
      await copyTextToClipboard(payload);
      setCopied(true);
      toast.success(t("reader.copied"));
      window.setTimeout(() => setCopied(false), 1800);
    } catch {
      toast.error(t("library.copyFailed"));
    }
  };

  // Touch-only horizontal swipe paging: strictly yields to text selection and vertical scrolling.
  const handleTouchStart = (event: React.TouchEvent<HTMLDivElement>) => {
    if (event.touches.length !== 1) {
      touchSwipeRef.current = null;
      return;
    }
    const touch = event.touches[0];
    touchSwipeRef.current = {
      x: touch.clientX,
      y: touch.clientY,
      time: Date.now(),
      hadSelection: getSelectedText().trim().length > 0,
    };
  };

  const handleTouchEnd = (event: React.TouchEvent<HTMLDivElement>) => {
    const start = touchSwipeRef.current;
    touchSwipeRef.current = null;
    if (!start || start.hadSelection || event.changedTouches.length !== 1) return;
    if (getSelectedText().trim().length > 0) return;
    const elapsed = Date.now() - start.time;
    if (elapsed > 450) return;
    const touch = event.changedTouches[0];
    const dx = touch.clientX - start.x;
    const dy = touch.clientY - start.y;
    if (Math.abs(dx) > 64 && Math.abs(dx) > Math.abs(dy) * 1.8) {
      if (dx < 0) goNext();
      else goPrev();
    }
  };

  const styleName = currentStyle?.name.trim() || t("library.untitled");
  const filterLabel = blockFilter ? blockFilter.title : t("reader.allBlocks");

  return (
    <VaulDrawer.Root
      open={open && currentStyle !== null}
      onOpenChange={(nextOpen) => {
        if (!nextOpen) onClose(currentStyle?.id ?? activeStyleId);
      }}
      handleOnly
      snapPoints={SNAP_POINTS}
      fadeFromIndex={0}
      activeSnapPoint={snap}
      setActiveSnapPoint={setSnap}
      modal
    >
      <VaulDrawer.Portal>
        <VaulDrawer.Overlay className="fixed inset-0 z-50 bg-black/45 data-[state=open]:animate-in data-[state=closed]:animate-out data-[state=closed]:fade-out-0 data-[state=open]:fade-in-0" />
        <VaulDrawer.Content
          data-testid="distill-reader-sheet"
          aria-describedby="distill-reader-meta"
          className={cn(
            "fixed inset-x-0 bottom-0 z-50 flex flex-col border-t bg-background shadow-lg outline-none",
            "h-[100dvh]",
            isFull ? "rounded-t-xl" : "rounded-t-2xl",
          )}
        >
          <div className="flex min-h-0 flex-col" style={{ height: isFull ? "100%" : SNAP_HALF * 100 + "%" }}>
          {/* Dedicated drag handle: ONLY this bar drags the Vaul drawer between half and full screen. */}
          <div
            data-testid="distill-reader-handle"
            className="flex shrink-0 cursor-ns-resize touch-none flex-col items-center py-2.5"
            aria-label={t("reader.dragHandle")}
          >
            <VaulDrawer.Handle className="h-1.5 w-12 rounded-full bg-muted-foreground/30" />
          </div>

          {/* Reader header */}
          <div className="flex shrink-0 flex-wrap items-center gap-1.5 border-b px-3 pb-2 sm:px-4">
            <div className="min-w-0 flex-1">
              <VaulDrawer.Title className="truncate text-base font-semibold">
                {styleName}
              </VaulDrawer.Title>
              <VaulDrawer.Description
                id="distill-reader-meta"
                className="flex flex-wrap items-center gap-1.5 text-xs text-muted-foreground"
              >
                <span>{t("reader.position", { index: currentIndex + 1, total: styles.length })}</span>
                <span>·</span>
                <span>{t("reader.currentFilter", { label: filterLabel })}</span>
              </VaulDrawer.Description>
            </div>

            <div className="flex shrink-0 items-center gap-1">
              <Button
                type="button"
                variant="outline"
                size="icon-sm"
                className={TOUCH_ICON_CLASS}
                disabled={!hasPrev}
                onClick={goPrev}
                aria-label={t("reader.prev")}
                title={t("reader.prev")}
              >
                <ChevronLeft className="size-4" />
              </Button>
              <Button
                type="button"
                variant="outline"
                size="icon-sm"
                className={TOUCH_ICON_CLASS}
                disabled={!hasNext}
                onClick={goNext}
                aria-label={t("reader.next")}
                title={t("reader.next")}
              >
                <ChevronRight className="size-4" />
              </Button>
              <Button
                type="button"
                variant="ghost"
                size="icon-sm"
                className={TOUCH_ICON_CLASS}
                onClick={() => setSnap(isFull ? SNAP_HALF : SNAP_FULL)}
                aria-label={isFull ? t("reader.collapseHalf") : t("reader.expandFull")}
                title={isFull ? t("reader.collapseHalf") : t("reader.expandFull")}
              >
                {isFull ? <Minimize2 className="size-4" /> : <Maximize2 className="size-4" />}
              </Button>
              <Button
                type="button"
                variant="ghost"
                size="icon-sm"
                className={TOUCH_ICON_CLASS}
                onClick={() => onClose(currentStyle?.id ?? activeStyleId)}
                aria-label={t("reader.close")}
                title={t("reader.close")}
              >
                <X className="size-4" />
              </Button>
            </div>
          </div>

          {activeSamples.length > 0 && (
            <div className="flex shrink-0 items-center gap-1 border-b px-3 py-1.5 sm:px-4">
              <button
                type="button"
                aria-pressed={readerTab === "style"}
                onClick={() => setReaderTab("style")}
                className={cn(
                  "min-h-10 rounded-md px-3 py-1 text-xs font-medium transition-colors sm:min-h-8",
                  readerTab === "style"
                    ? "bg-primary/15 text-primary dark:bg-primary/25 dark:text-foreground"
                    : "text-muted-foreground hover:bg-accent hover:text-foreground",
                )}
              >
                {t("reader.tabStyle")}
              </button>
              <button
                type="button"
                aria-pressed={readerTab === "samples"}
                onClick={() => setReaderTab("samples")}
                className={cn(
                  "min-h-10 rounded-md px-3 py-1 text-xs font-medium transition-colors sm:min-h-8",
                  readerTab === "samples"
                    ? "bg-primary/15 text-primary dark:bg-primary/25 dark:text-foreground"
                    : "text-muted-foreground hover:bg-accent hover:text-foreground",
                )}
              >
                {t("reader.tabSamples")} ({activeSamples.length})
              </button>
            </div>
          )}

          {/* Reading content surface: inherits ReadingSurface appearance, no Vaul drag interception, text selection first */}
          <ReadingSurface
            scene="preview"
            containerRef={bodyRef}
            className="min-h-0 flex-1 overflow-y-auto overscroll-contain touch-pan-y"
          >
            <div
              data-vaul-no-drag=""
              data-testid="distill-reader-body"
              onTouchStart={handleTouchStart}
              onTouchEnd={handleTouchEnd}
              className="rw-body mx-auto max-w-2xl select-text space-y-5 px-4 py-4 pb-8 text-[15px] leading-8"
            >
              {detailQuery.isFetching && displayBlocks.length === 0 && (
                <p className="flex items-center gap-2 text-sm text-muted-foreground" role="status">
                  <Loader2 className="size-4 motion-safe:animate-spin" />
                  <span>{t("reader.loading")}</span>
                </p>
              )}

              {detailQuery.isError && (
                <div
                  role="alert"
                  className="flex flex-wrap items-center gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
                >
                  <span>{t("reader.loadFailed")}</span>
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    onClick={() => void detailQuery.refetch()}
                  >
                    <RefreshCw className="size-3" />
                    {t("reader.retry")}
                  </Button>
                </div>
              )}

              {readerTab === "samples" && currentStyle && activeSamples.length > 0 ? (
                <TrialSamplesPanel
                  styleId={currentStyle.id}
                  samples={activeSamples}
                  readOnly
                />
              ) : displayBlocks.length === 0 && !detailQuery.isFetching ? (
                <p className="text-sm text-muted-foreground">{t("reader.emptyBlock")}</p>
              ) : (
                displayBlocks.map((block) => (
                  <section key={block.id} className="space-y-1.5">
                    {(!blockFilter || displayBlocks.length > 1) && (
                      <h3 className="text-sm font-semibold tracking-wide text-primary">
                        {block.title}
                      </h3>
                    )}
                    <div
                      data-reader-block-id={block.id}
                      className="whitespace-pre-wrap [overflow-wrap:anywhere]"
                    >
                      {block.content}
                    </div>
                  </section>
                ))
              )}
            </div>
          </ReadingSurface>

          {/* Compact footer actions */}
          <div className="flex shrink-0 flex-wrap items-center gap-2 border-t bg-background px-3 py-2 sm:px-4">
            <BlockedActionButton
              type="button"
              variant="outline"
              size="sm"
              onClick={() => void handleCopy()}
              blockedReason={!selectedSnippet && displayBlocks.length === 0 ? t("reader.emptyBlock") : null}
            >
              {copied ? <Check className="size-4" /> : <Copy className="size-4" />}
              <span>
                {copied
                  ? t("reader.copied")
                  : selectedSnippet
                    ? t("reader.copySelection")
                    : blockFilter
                      ? t("reader.copyBlock")
                      : t("reader.copyAll")}
              </span>
            </BlockedActionButton>

            {currentStyle && onAddToFurnace && readerTab === "style" && (
              <BlockedActionButton
                type="button"
                variant={selectedExcerpts.length > 0 ? "secondary" : "outline"}
                size="sm"
                blockedReason={
                  selectedExcerpts.length === 0 && displayBlocks.length === 0
                    ? t("reader.emptyBlock")
                    : null
                }
                onClick={() => {
                  const latestExcerpts = selectedExcerpts.length > 0 ? selectedExcerpts : computeReaderExcerpts();
                  if (latestExcerpts.length > 0) {
                    void onAddToFurnace(latestExcerpts);
                    window.getSelection()?.removeAllRanges();
                    setSelectedSnippet("");
                    setSelectedExcerpts([]);
                    return;
                  }
                  if (matchedSummaryBlock) {
                    void onAddToFurnace([
                      { kind: "block", styleId: currentStyle.id, blockId: matchedSummaryBlock.id },
                    ]);
                  } else {
                    void onAddToFurnace([{ kind: "style", styleId: currentStyle.id }]);
                  }
                }}
              >
                <Flame className="size-4 text-primary" />
                <span>
                  {selectedExcerpts.length > 0
                    ? tf("entry.addSelectionToFurnace")
                    : tf("entry.addToFurnace")}
                </span>
              </BlockedActionButton>
            )}

            {currentStyle && (selectionMode || isSelectedHere) && (
              <Button
                type="button"
                variant={isSelectedHere ? "secondary" : "outline"}
                size="sm"
                className={TOUCH_BTN_CLASS}
                onClick={() => {
                  if (matchedSummaryBlock) {
                    onToggleBlockSelection(currentStyle, matchedSummaryBlock);
                  } else {
                    onToggleStyleSelection(currentStyle);
                  }
                }}
              >
                {isSelectedHere ? <Check className="size-4" /> : <Plus className="size-4" />}
                <span>
                  {isSelectedHere ? t("reader.selectedInReader") : t("reader.selectInReader")}
                </span>
              </Button>
            )}

            {currentStyle && (
              <div className="ml-auto flex items-center gap-1.5">
                {onOpenTrial && (
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    className={TOUCH_BTN_CLASS}
                    onClick={() => {
                      const id = currentStyle.id;
                      onClose(id);
                      onOpenTrial(id);
                    }}
                  >
                    <FlaskConical className="size-4" />
                    <span>{t("reader.trialStyle")}</span>
                  </Button>
                )}
                <Button
                  type="button"
                  size="sm"
                  className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                  onClick={() => {
                    const id = currentStyle.id;
                    onClose(id);
                    onEditStyle(id);
                  }}
                >
                  <FilePenLine className="size-4" />
                  <span>{t("reader.editStyle")}</span>
                </Button>
              </div>
            )}
          </div>
          </div>
        </VaulDrawer.Content>
      </VaulDrawer.Portal>
    </VaulDrawer.Root>
  );
}
