import * as React from "react";
import {
  ArrowDown,
  ArrowUp,
  BookOpen,
  Check,
  ChevronDown,
  ChevronUp,
  Copy,
  FilePenLine,
  Flame,
  FlaskConical,
  Download,
  GitMerge,
  Loader2,
  MoreHorizontal,
  Pencil,
  Star,
  Trash2,
} from "lucide-react";
import { useTranslation } from "react-i18next";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { cn } from "~/lib/utils";
import { formatEpochMillis } from "@overlay/lib/storage-utils";
import { distillCoverUrl, isDistillJobActive, isDistillJobAttention } from "@overlay/lib/distill";
import "@overlay/lib/distill-furnace";
import {
  findMatchingBlock,
  formatSourceAttributions,
  isBlockItemSelected,
  isStyleWholeSelected,
  resolveBlockDisplayTitle,
  resolveStyleSnippet,
} from "@overlay/lib/distill-library";
import type {
  DistillBlockFilter,
  DistillBlockSummary,
  DistillLibraryLayout,
  DistillSelectionItem,
  DistillStyleSummary,
} from "@overlay/lib/distill-types";
import { FurnaceGlyph, TOUCH_BTN_CLASS, TOUCH_ICON_CLASS } from "./library-surface";

export interface LibraryCardProps {
  style: DistillStyleSummary;
  index: number;
  column: 0 | 1;
  total: number;
  layout: DistillLibraryLayout;
  expanded: boolean;
  blockFilter: DistillBlockFilter | null;
  manualSort: boolean;
  selectionMode: boolean;
  pickingForAssistant?: boolean;
  selectedItems: readonly DistillSelectionItem[];
  coverFailed: boolean;
  onCoverError: (coverId: string) => void;
  onMeasureHeight?: (styleId: string, height: number) => void;
  onOpenStyle: (styleId: string) => void;
  onDirectUseForAssistant?: (style: DistillStyleSummary) => void;
  onOpenTrial?: (styleId: string) => void;
  onOpenJob: (styleId: string) => void;
  onToggleExpand: (styleId: string) => void;
  onOpenReader: (styleId: string) => void;
  onEditMeta: (style: DistillStyleSummary) => void;
  onToggleFavorite: (style: DistillStyleSummary) => void;
  onMoveOrder?: (styleId: string, direction: "up" | "down") => void;
  onCopyText: (style: DistillStyleSummary) => void;
  onExport: (style: DistillStyleSummary) => void;
  onDuplicate: (style: DistillStyleSummary) => void;
  onMerge: (style: DistillStyleSummary) => void;
  onSendToForge?: (style: DistillStyleSummary) => void;
  onAddToFurnace?: (style: DistillStyleSummary) => void;
  onPickBlocksToFurnace?: (style: DistillStyleSummary) => void;
  onDelete: (style: DistillStyleSummary) => void;
  onSelectTag: (tag: string) => void;
  onToggleStyleSelection: (style: DistillStyleSummary) => void;
  onToggleBlockSelection: (style: DistillStyleSummary, block: DistillBlockSummary) => void;
}

function hasActiveTextSelection(): boolean {
  if (typeof window === "undefined") return false;
  const selection = window.getSelection();
  return Boolean(selection && !selection.isCollapsed && selection.toString().trim().length > 0);
}

export const LibraryCard = React.memo(function LibraryCard({
  style,
  index,
  column,
  total,
  layout,
  expanded,
  blockFilter,
  manualSort,
  selectionMode,
  pickingForAssistant = false,
  selectedItems,
  coverFailed,
  onCoverError,
  onMeasureHeight,
  onOpenStyle,
  onDirectUseForAssistant,
  onOpenTrial,
  onOpenJob,
  onToggleExpand,
  onOpenReader,
  onEditMeta,
  onToggleFavorite,
  onMoveOrder,
  onCopyText,
  onExport,
  onDuplicate,
  onMerge,
  onSendToForge,
  onAddToFurnace,
  onPickBlocksToFurnace,
  onDelete,
  onSelectTag,
  onToggleStyleSelection,
  onToggleBlockSelection,
}: LibraryCardProps) {
  const { t, i18n } = useTranslation("distill");
  const { t: tf } = useTranslation("distillFurnace");
  const cardRef = React.useRef<HTMLElement>(null);
  const pointerOriginRef = React.useRef<{ x: number; y: number } | null>(null);
  const [blocksPickerOpen, setBlocksPickerOpen] = React.useState(false);

  React.useEffect(() => {
    if (!selectionMode) setBlocksPickerOpen(false);
  }, [selectionMode]);

  React.useLayoutEffect(() => {
    const element = cardRef.current;
    if (!element || !onMeasureHeight || typeof ResizeObserver === "undefined") return;
    const report = () => {
      const height = element.getBoundingClientRect().height;
      if (height > 0) onMeasureHeight(style.id, height);
    };
    const observer = new ResizeObserver(report);
    observer.observe(element);
    report();
    return () => observer.disconnect();
  }, [onMeasureHeight, style.id]);

  const displayName = style.name.trim() || t("library.untitled");
  const showCover = Boolean(style.coverId && !coverFailed);
  const coverSrc = showCover && style.coverId ? distillCoverUrl(style.coverId) : null;

  const snippetInfo = resolveStyleSnippet(style, blockFilter);
  const matchedBlock = blockFilter ? findMatchingBlock(style, blockFilter) : undefined;
  const selectableBlocks = React.useMemo(
    () => style.blocks.filter((block) => block.hasContent || block.preview.trim().length > 0),
    [style.blocks],
  );

  const wholeSelected = isStyleWholeSelected(selectedItems, style.id);
  const filteredBlockSelected = matchedBlock
    ? isBlockItemSelected(selectedItems, style.id, matchedBlock.id)
    : false;
  const selectedBlockCount = React.useMemo(() => {
    if (wholeSelected) return selectableBlocks.length;
    return selectedItems.filter((item) => item.scope === "block" && item.styleId === style.id).length;
  }, [selectableBlocks.length, selectedItems, style.id, wholeSelected]);

  const cardHighlighted = selectionMode && (wholeSelected || selectedBlockCount > 0);
  const activeJobStatus = style.activeJob?.status ?? null;
  const hasAttentionJob = Boolean(style.activeJob && isDistillJobAttention(activeJobStatus));
  const isJobRunning = isDistillJobActive(activeJobStatus);

  const statusBadge = React.useMemo(() => {
    if (hasAttentionJob) {
      if (isJobRunning) return { label: t("library.statusRunning"), tone: "running" as const };
      if (activeJobStatus === "paused") return { label: t("library.statusPaused"), tone: "warn" as const };
      return { label: t("library.statusNeedsCheck"), tone: "warn" as const };
    }
    if (style.finalizedVersionId && style.hasUnfinalizedChanges) {
      return { label: t("library.statusModified"), tone: "muted" as const };
    }
    if (style.finalizedVersionId) {
      return { label: t("library.statusFinalized"), tone: "finalized" as const };
    }
    if (!snippetInfo.text) {
      return { label: t("library.pendingSummary"), tone: "muted" as const };
    }
    return null;
  }, [
    activeJobStatus,
    hasAttentionJob,
    isJobRunning,
    snippetInfo.text,
    style.finalizedVersionId,
    style.hasUnfinalizedChanges,
    t,
  ]);

  const handleSnippetPointerDown = (event: React.PointerEvent<HTMLDivElement>) => {
    pointerOriginRef.current = { x: event.clientX, y: event.clientY };
  };

  // Click priority: 1) multi-select -> 2) assistant pick mode -> 3) open editor.
  const handlePrimaryCardAction = () => {
    if (selectionMode) {
      if (blockFilter && matchedBlock) {
        onToggleBlockSelection(style, matchedBlock);
      } else {
        onToggleStyleSelection(style);
      }
      return;
    }
    if (pickingForAssistant && onDirectUseForAssistant) {
      onDirectUseForAssistant(style);
      return;
    }
    onOpenStyle(style.id);
  };

  const handleSnippetClick = (event: React.MouseEvent<HTMLDivElement>) => {
    if (hasActiveTextSelection()) return;
    const origin = pointerOriginRef.current;
    pointerOriginRef.current = null;
    if (origin) {
      const dx = Math.abs(event.clientX - origin.x);
      const dy = Math.abs(event.clientY - origin.y);
      if (dx > 6 || dy > 6) return;
    }
    if (selectionMode) {
      handlePrimaryCardAction();
      return;
    }
    if (pickingForAssistant && onDirectUseForAssistant) {
      onDirectUseForAssistant(style);
      return;
    }
    onToggleExpand(style.id);
  };

  const handleSnippetKeyDown = (event: React.KeyboardEvent<HTMLDivElement>) => {
    if (event.key === "Enter" || event.key === " ") {
      event.preventDefault();
      if (selectionMode || (pickingForAssistant && onDirectUseForAssistant)) {
        handlePrimaryCardAction();
      } else {
        onToggleExpand(style.id);
      }
    }
  };

  const sourceLine = formatSourceAttributions(style.sourceMeta);

  const coverNode = coverSrc ? (
    <button
      type="button"
      onClick={handlePrimaryCardAction}
      aria-label={`${pickingForAssistant ? t("library.merge") : t("library.edit")} ${displayName}`}
      className={cn(
        "relative block shrink-0 overflow-hidden bg-muted/60 text-left focus-visible:outline-2 focus-visible:outline-ring",
        layout === "masonry"
          ? "w-full aspect-[3/4.25]"
          : "w-[66px] sm:w-[74px] aspect-[3/4.25] rounded-md border border-border/60 shadow-xs",
      )}
    >
      <img
        src={coverSrc}
        alt={t("library.coverAlt", { name: displayName })}
        loading="lazy"
        decoding="async"
        className="size-full object-cover"
        onError={() => {
          if (style.coverId) onCoverError(style.coverId);
        }}
      />
    </button>
  ) : null;

  return (
    <article
      ref={cardRef}
      data-distill-card-id={style.id}
      data-distill-card-index={index}
      data-distill-column={column}
      className={cn(
        "min-w-0 transition-colors",
        layout === "masonry"
          ? "mb-2.5 overflow-hidden rounded-lg border border-border/70 bg-background"
          : "flex items-start gap-3 border-b border-border/70 py-3",
        cardHighlighted && "ring-1 ring-primary/50 bg-primary/[0.04]",
        pickingForAssistant && !selectionMode && "hover:bg-primary/[0.04]",
      )}
    >
      {coverNode}

      <div className={cn("min-w-0 flex-1", layout === "masonry" && "p-2.5")}>
        <div className="flex items-start gap-1">
          {selectionMode && (
            <div className="mt-1 shrink-0 pr-1">
              {blockFilter && matchedBlock ? (
                <Checkbox
                  checked={filteredBlockSelected}
                  onCheckedChange={() => onToggleBlockSelection(style, matchedBlock)}
                  aria-label={t("multiselect.itemLabel", {
                    style: displayName,
                    block: resolveBlockDisplayTitle(matchedBlock, t),
                  })}
                />
              ) : (
                <Checkbox
                  checked={wholeSelected}
                  onCheckedChange={() => onToggleStyleSelection(style)}
                  aria-label={`${t("multiselect.selectWhole")} ${displayName}`}
                />
              )}
            </div>
          )}

          <button
            type="button"
            onClick={handlePrimaryCardAction}
            className={cn(
              "min-h-10 sm:min-h-7 min-w-0 flex-1 rounded-sm py-1 text-left font-semibold leading-snug text-foreground hover:text-primary focus-visible:outline-2 focus-visible:outline-ring",
              layout === "masonry" ? "text-sm" : "text-[15px]",
            )}
          >
            <span className="line-clamp-2 [overflow-wrap:anywhere]">{displayName}</span>
          </button>

          <div className="flex shrink-0 items-center gap-0.5">
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className={cn(TOUCH_ICON_CLASS, "text-primary")}
              aria-label={`${t("library.read")} ${displayName}`}
              title={t("library.read")}
              onClick={() => onOpenReader(style.id)}
            >
              <BookOpen className="size-4" />
            </Button>

            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className={cn(
                TOUCH_ICON_CLASS,
                style.favorite ? "text-amber-500" : "text-muted-foreground",
              )}
              aria-label={style.favorite ? t("library.unfavorite") : t("library.favorite")}
              aria-pressed={style.favorite}
              title={style.favorite ? t("library.unfavorite") : t("library.favorite")}
              onClick={() => onToggleFavorite(style)}
            >
              <Star className={cn("size-3.5", style.favorite && "fill-current")} />
            </Button>

            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button
                  type="button"
                  variant="ghost"
                  size="icon-sm"
                  className={cn(TOUCH_ICON_CLASS, "text-muted-foreground")}
                  aria-label={`${t("library.moreActions")} ${displayName}`}
                  title={t("library.moreActions")}
                >
                  <MoreHorizontal className="size-4" />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end" className="w-48">
                <DropdownMenuItem onSelect={() => onOpenStyle(style.id)}>
                  <FilePenLine className="size-4" />
                  <span>{t("library.edit")}</span>
                </DropdownMenuItem>
                {onOpenTrial && (
                  <DropdownMenuItem onSelect={() => onOpenTrial(style.id)}>
                    <FlaskConical className="size-4" />
                    <span>{t("library.trial")}</span>
                  </DropdownMenuItem>
                )}
                <DropdownMenuItem onSelect={() => onEditMeta(style)}>
                  <Pencil className="size-4" />
                  <span>{t("library.editInfo")}</span>
                </DropdownMenuItem>
                <DropdownMenuItem onSelect={() => onCopyText(style)}>
                  <Copy className="size-4" />
                  <span>{t("library.copyText")}</span>
                </DropdownMenuItem>
                <DropdownMenuItem onSelect={() => onExport(style)}>
                  <Download className="size-4" />
                  <span>{t("styleFiles.export")}</span>
                </DropdownMenuItem>
                <DropdownMenuItem onSelect={() => onDuplicate(style)}>
                  <Copy className="size-4" />
                  <span>{t("library.duplicate")}</span>
                </DropdownMenuItem>
                <DropdownMenuItem onSelect={() => onMerge(style)}>
                  <GitMerge className="size-4" />
                  <span>{t("library.merge")}</span>
                </DropdownMenuItem>
                {onSendToForge && (
                  <DropdownMenuItem onSelect={() => onSendToForge(style)}>
                    <FurnaceGlyph className="size-4" />
                    <span>{t("library.sendToForge")}</span>
                  </DropdownMenuItem>
                )}
                {onAddToFurnace && (
                  <DropdownMenuItem onSelect={() => onAddToFurnace(style)}>
                    <Flame className="size-4" />
                    <span>{tf("entry.addToFurnace")}</span>
                  </DropdownMenuItem>
                )}
                {onPickBlocksToFurnace && selectableBlocks.length > 1 && (
                  <DropdownMenuItem onSelect={() => onPickBlocksToFurnace(style)}>
                    <Flame className="size-4" />
                    <span>{tf("entry.pickBlocksForFurnace")}</span>
                  </DropdownMenuItem>
                )}
                {manualSort && onMoveOrder && (
                  <>
                    <DropdownMenuSeparator />
                    <DropdownMenuItem
                      disabled={index === 0}
                      onSelect={() => onMoveOrder(style.id, "up")}
                    >
                      <ArrowUp className="size-4" />
                      <span>{t("library.moveUp")}</span>
                    </DropdownMenuItem>
                    <DropdownMenuItem
                      disabled={index >= total - 1}
                      onSelect={() => onMoveOrder(style.id, "down")}
                    >
                      <ArrowDown className="size-4" />
                      <span>{t("library.moveDown")}</span>
                    </DropdownMenuItem>
                  </>
                )}
                <DropdownMenuSeparator />
                <DropdownMenuItem variant="destructive" onSelect={() => onDelete(style)}>
                  <Trash2 className="size-4" />
                  <span>{t("library.delete")}</span>
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
          </div>
        </div>

        {snippetInfo.text ? (
          <div
            role="button"
            tabIndex={0}
            aria-expanded={expanded}
            aria-label={expanded ? t("library.collapseCard") : t("library.expandCard")}
            onPointerDown={handleSnippetPointerDown}
            onClick={handleSnippetClick}
            onKeyDown={handleSnippetKeyDown}
            className={cn(
              "mt-1 cursor-pointer select-text rounded-sm text-sm leading-relaxed text-muted-foreground transition-colors hover:text-foreground/90 focus-visible:outline-2 focus-visible:outline-ring",
              expanded
                ? "whitespace-pre-wrap [overflow-wrap:anywhere]"
                : layout === "masonry"
                  ? showCover
                    ? "line-clamp-2 [overflow-wrap:anywhere]"
                    : "line-clamp-4 [overflow-wrap:anywhere]"
                  : "line-clamp-2 [overflow-wrap:anywhere]",
            )}
          >
            {snippetInfo.text}
          </div>
        ) : (
          <p className="mt-1 text-xs text-muted-foreground">{t("library.noSummary")}</p>
        )}

        <div className="mt-1.5 flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-muted-foreground">
          {statusBadge &&
            (hasAttentionJob ? (
              <button
                type="button"
                onClick={() => onOpenJob(style.id)}
                className={cn(
                  "inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] font-medium transition-colors",
                  statusBadge.tone === "running"
                    ? "bg-primary/15 text-primary hover:bg-primary/25"
                    : "bg-amber-500/15 text-amber-700 hover:bg-amber-500/25 dark:text-amber-300",
                )}
              >
                {isJobRunning && <Loader2 className="size-3 motion-safe:animate-spin" />}
                <span>{statusBadge.label}</span>
              </button>
            ) : (
              <Badge
                variant={statusBadge.tone === "finalized" ? "secondary" : "outline"}
                className="h-5 px-1.5 text-[11px] font-normal"
              >
                {statusBadge.label}
              </Badge>
            ))}

          {sourceLine && (
            <span className="max-w-full truncate" title={sourceLine}>
              {sourceLine}
            </span>
          )}

          {style.updatedAt > 0 && (
            <span className="tabular-nums">{formatEpochMillis(style.updatedAt, i18n.language)}</span>
          )}
        </div>

        {style.tags.length > 0 && (
          <div className="mt-1.5 flex flex-wrap gap-1">
            {style.tags.map((tag) => (
              <button
                key={tag}
                type="button"
                onClick={() => onSelectTag(tag)}
                className="rounded-md bg-muted px-1.5 py-0.5 text-[11px] text-muted-foreground transition-colors hover:bg-accent hover:text-foreground"
              >
                {tag}
              </button>
            ))}
          </div>
        )}

        {/* Visible direct actions ("给助手用" / "送去炼") right on the card */}
        {!selectionMode && (
          <div className="mt-2 flex flex-wrap items-center gap-1.5">
            <Button
              type="button"
              variant="ghost"
              size="xs"
              className={cn(TOUCH_BTN_CLASS, "px-2 text-xs font-medium text-primary")}
              onClick={() => {
                if (pickingForAssistant && onDirectUseForAssistant) {
                  onDirectUseForAssistant(style);
                } else {
                  onMerge(style);
                }
              }}
            >
              <GitMerge className="size-3.5" />
              <span>{t("library.merge")}</span>
            </Button>
            {onSendToForge && (
              <Button
                type="button"
                variant="ghost"
                size="xs"
                className={cn(TOUCH_BTN_CLASS, "px-2 text-xs text-muted-foreground hover:text-foreground")}
                onClick={() => onSendToForge(style)}
              >
                <FurnaceGlyph className="size-3.5" />
                <span>{t("library.sendToForge")}</span>
              </Button>
            )}
          </div>
        )}

        {selectionMode && !blockFilter && selectableBlocks.length > 0 && (
          <div className="mt-2 border-t border-border/60 pt-1.5">
            <button
              type="button"
              onClick={() => setBlocksPickerOpen((open) => !open)}
              aria-expanded={blocksPickerOpen}
              className="inline-flex items-center gap-1 text-xs font-medium text-primary hover:underline"
            >
              <span>
                {selectedBlockCount > 0 && !wholeSelected
                  ? t("multiselect.countBlocks", { count: selectedBlockCount })
                  : t("multiselect.pickBlocks")}
              </span>
              {blocksPickerOpen ? (
                <ChevronUp className="size-3.5" />
              ) : (
                <ChevronDown className="size-3.5" />
              )}
            </button>

            {blocksPickerOpen && (
              <div className="mt-1.5 flex flex-wrap gap-1">
                {selectableBlocks.map((block) => {
                  const picked = isBlockItemSelected(selectedItems, style.id, block.id);
                  const blockLabel = resolveBlockDisplayTitle(block, t);
                  return (
                    <button
                      key={block.id}
                      type="button"
                      aria-pressed={picked}
                      onClick={() => onToggleBlockSelection(style, block)}
                      className={cn(
                        "inline-flex items-center gap-1 rounded-md border px-2 py-0.5 text-xs transition-colors",
                        picked
                          ? "border-primary bg-primary/10 font-medium text-primary"
                          : "border-border bg-background text-muted-foreground hover:bg-accent",
                      )}
                    >
                      {picked && <Check className="size-3" />}
                      <span className="max-w-32 truncate">{blockLabel}</span>
                    </button>
                  );
                })}
              </div>
            )}
          </div>
        )}
      </div>
    </article>
  );
});
