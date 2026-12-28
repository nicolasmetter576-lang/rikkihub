import * as React from "react";
import { Link, useNavigate } from "react-router";
import { useQueryClient } from "@tanstack/react-query";
import {
  ArrowLeft,
  ArrowUpDown,
  BookMarked,
  CheckSquare,
  Columns2,
  Flame,
  List,
  Loader2,
  MoreHorizontal,
  Upload,
  PenLine,
  Plus,
  RefreshCw,
  Search,
  Settings,
  Star,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { useDistillPublication } from "./publication";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { StyleFileDialog } from "./style-file-dialog";
import { copyTextToClipboard } from "~/lib/clipboard";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import {
  buildFurnaceInputsFromSelection,
  type FurnaceInput,
  type FurnaceLoaded,
} from "@overlay/lib/distill-furnace";
import {
  createDistillOperationId,
  distillApi,
  isDistillJobActive,
  isDistillJobAttention,
} from "@overlay/lib/distill";
import {
  FORGE_QUERY_KEYS,
  writeLastDistillSurface,
  type ForgeMethod,
} from "@overlay/lib/distill-session";
import {
  buildCombineBlockSelections,
  buildSelectionMergeSources,
  captureLibraryScrollAnchor,
  collectLibraryBlockFilters,
  collectLibraryTags,
  distributeMasonryColumns,
  filterAndSortStyles,
  findMatchingBlock,
  formatStylePlainText,
  readDistillLayout,
  removeSelectionByKey,
  resolveBlockDisplayTitle,
  restoreLibraryScrollAnchor,
  toggleBlockSelection,
  toggleStyleSelection,
  writeDistillLayout,
  type LibraryScrollAnchor,
} from "@overlay/lib/distill-library";
import type {
  DistillBlockFilter,
  DistillBlockSummary,
  DistillJobBrief,
  DistillLibraryLayout,
  DistillLibrarySort,
  DistillMergeSourceSpec,
  DistillMergeTargetContext,
  DistillSelectionItem,
  DistillStyleDetail,
  DistillStyleSummary,
  DistillWorkspaceTab,
} from "@overlay/lib/distill-types";
import { DistillEditorForgeDialog, buildEditorForgeTitle, type EditorForgePrepareResult } from "./editor-forge-dialog";
import { LibraryCard } from "./library-card";
import { LibraryMetaDialog } from "./library-meta-dialog";
import { LibraryReader } from "./library-reader";
import { LibrarySelectionBar } from "./library-selection-bar";
import {
  BlockedActionButton,
  DistillSegmented,
  DistillSideSheet,
  FurnaceGlyph,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
  TOUCH_ICON_CLASS,
} from "./library-surface";
import { RecipeDialog } from "./recipe-dialog";

export interface LibraryViewProps {
  chatPath: string;
  styles: readonly DistillStyleSummary[];
  activeJobs: readonly DistillJobBrief[];
  loading: boolean;
  error: unknown;
  furnaceItemCount?: number;
  mergeTarget?: DistillMergeTargetContext | null;
  onClearMergeTarget?: () => void;
  onRefresh: () => Promise<void>;
  onCreateNew: (tab?: "source" | "style") => void;
  onOpenStyle: (styleId: string, tab?: DistillWorkspaceTab) => void;
  onOpenMerge: (sources: DistillMergeSourceSpec[]) => void;
  onOpenForge?: () => void;
  onOpenFurnace?: () => void;
  onOpenLoadedFurnace?: (loaded: FurnaceLoaded) => void;
  onAddToFurnace?: (inputs: FurnaceInput[]) => Promise<void> | void;
  onStyleUpdated: (style: DistillStyleDetail) => void;
}

export function LibraryView({
  chatPath,
  styles,
  activeJobs,
  loading,
  error,
  furnaceItemCount = 0,
  mergeTarget,
  onClearMergeTarget,
  onRefresh,
  onCreateNew,
  onOpenStyle,
  onOpenMerge,
  onOpenForge,
  onOpenFurnace,
  onOpenLoadedFurnace,
  onAddToFurnace,
  onStyleUpdated,
}: LibraryViewProps) {
  const { t, i18n } = useTranslation("distill");
  const { t: tf } = useTranslation("distillFurnace");
  const isZh = (i18n.resolvedLanguage ?? i18n.language ?? "").toLowerCase().startsWith("zh");
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { publish, review } = useDistillPublication();
  const fileInput = React.useRef<HTMLInputElement>(null);
  const [fileAction, setFileAction] = React.useState<File | DistillStyleSummary | null>(null);
  const scrollContainerRef = React.useRef<HTMLDivElement>(null);
  const pendingAnchorRef = React.useRef<LibraryScrollAnchor | null>(null);
  const measuredHeightsRef = React.useRef<Map<string, number>>(new Map());
  const lastScrollTopRef = React.useRef(0);

  const [layout, setLayout] = React.useState<DistillLibraryLayout>(() => readDistillLayout());
  const [query, setQuery] = React.useState("");
  const [favoritesOnly, setFavoritesOnly] = React.useState(false);
  const [selectedTag, setSelectedTag] = React.useState<string | null>(null);
  const [blockFilter, setBlockFilter] = React.useState<DistillBlockFilter | null>(null);
  const [sort, setSort] = React.useState<DistillLibrarySort>("recently_updated");

  const [expandedIds, setExpandedIds] = React.useState<Set<string>>(() => new Set());
  const [failedCovers, setFailedCovers] = React.useState<Set<string>>(() => new Set());
  const [selectionMode, setSelectionMode] = React.useState(false);
  const [selectedItems, setSelectedItems] = React.useState<DistillSelectionItem[]>([]);
  const [selectionCollapsed, setSelectionCollapsed] = React.useState(false);
  const [comboDialogOpen, setComboDialogOpen] = React.useState(false);
  const [comboNameInput, setComboNameInput] = React.useState("");
  const [comboSaving, setComboSaving] = React.useState(false);

  const [readerStyleId, setReaderStyleId] = React.useState<string | null>(null);
  const [editingMetaStyle, setEditingMetaStyle] = React.useState<DistillStyleSummary | null>(null);
  const [recipesDialogOpen, setRecipesDialogOpen] = React.useState(false);
  const [pickBlocksStyle, setPickBlocksStyle] = React.useState<DistillStyleSummary | null>(null);
  const [pickedBlockIds, setPickedBlockIds] = React.useState<string[]>([]);
  const [forgeSendStyle, setForgeSendStyle] = React.useState<DistillStyleDetail | null>(null);
  const directMergeBusyRef = React.useRef(false);

  React.useEffect(() => {
    if (comboDialogOpen) {
      setComboNameInput(t("multiselect.comboDefaultName"));
    }
  }, [comboDialogOpen, t]);

  React.useEffect(() => {
    if (!pickBlocksStyle) {
      setPickedBlockIds([]);
      return;
    }
    const contentIds = pickBlocksStyle.blocks
      .filter((b) => b.enabled && (b.hasContent || b.preview.trim().length > 0))
      .map((b) => b.id);
    setPickedBlockIds(contentIds);
  }, [pickBlocksStyle]);

  const tags = React.useMemo(() => collectLibraryTags(styles), [styles]);
  const blockFilters = React.useMemo(() => collectLibraryBlockFilters(styles, t), [styles, t]);

  // Drop stale tag/block filters only if the backing tag disappeared completely.
  React.useEffect(() => {
    if (selectedTag && !tags.includes(selectedTag)) {
      setSelectedTag(null);
    }
  }, [selectedTag, tags]);

  const searchTerm = query.trim();
  const [matches, setMatches] = React.useState<{ query: string; ids: Set<string> } | null>(null);
  React.useEffect(() => {
    if (!searchTerm) {
      setMatches(null);
      return;
    }
    const controller = new AbortController();
    const timer = window.setTimeout(async () => {
      try {
        const result = await distillApi.listStyles({ signal: controller.signal }, searchTerm);
        if (!controller.signal.aborted) {
          setMatches({ query: searchTerm, ids: new Set(result.styles.map((style) => style.id)) });
        }
      } catch {
        if (!controller.signal.aborted) {
          setMatches(null);
          toast.error(t("common.loadFailed"));
        }
      }
    }, 180);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [searchTerm, styles, t]);
  const filteredStyles = React.useMemo(
    () =>
      filterAndSortStyles(matches?.query === searchTerm ? styles.filter((style) => matches.ids.has(style.id)) : styles, {
        query: matches?.query === searchTerm ? "" : searchTerm,
        favoritesOnly,
        selectedTag,
        blockFilter,
        sort,
      }),
    [blockFilter, favoritesOnly, matches, searchTerm, selectedTag, sort, styles],
  );

  const hasFilters = Boolean(query.trim() || favoritesOnly || selectedTag || blockFilter);

  const masonryColumns = React.useMemo(
    () =>
      layout === "masonry"
        ? distributeMasonryColumns(filteredStyles, {
            measuredHeights: measuredHeightsRef.current,
            failedCovers,
            expandedIds,
            blockFilter,
          })
        : null,
    [blockFilter, expandedIds, failedCovers, filteredStyles, layout],
  );

  // Restore scroll anchor immediately after layout mode switches or reader closes.
  React.useLayoutEffect(() => {
    const anchor = pendingAnchorRef.current;
    if (!anchor) return;
    const container = scrollContainerRef.current;
    if (!container) return;
    restoreLibraryScrollAnchor(container, anchor);
    const frameId = requestAnimationFrame(() => {
      if (pendingAnchorRef.current === anchor) {
        restoreLibraryScrollAnchor(scrollContainerRef.current, anchor);
        pendingAnchorRef.current = null;
      }
    });
    return () => cancelAnimationFrame(frameId);
  }, [layout, readerStyleId, filteredStyles]);

  const handleToggleLayout = () => {
    const anchor = captureLibraryScrollAnchor(scrollContainerRef.current);
    pendingAnchorRef.current = anchor;
    const next: DistillLibraryLayout = layout === "single" ? "masonry" : "single";
    writeDistillLayout(next);
    setLayout(next);
  };

  const handleScroll = React.useCallback(() => {
    const container = scrollContainerRef.current;
    if (!container) return;
    const top = container.scrollTop;
    const delta = top - lastScrollTopRef.current;
    lastScrollTopRef.current = top;
    if (pendingAnchorRef.current) return;
    if (selectionMode && selectedItems.length > 0 && !selectionCollapsed && delta > 18) {
      setSelectionCollapsed(true);
    }
  }, [selectedItems.length, selectionCollapsed, selectionMode]);

  const handleMeasureHeight = React.useCallback((styleId: string, height: number) => {
    measuredHeightsRef.current.set(styleId, height);
  }, []);

  const handleCoverError = React.useCallback((coverId: string) => {
    setFailedCovers((prev) => {
      if (prev.has(coverId)) return prev;
      const next = new Set(prev);
      next.add(coverId);
      return next;
    });
  }, []);

  const handleToggleExpand = React.useCallback((styleId: string) => {
    setExpandedIds((prev) => {
      const next = new Set(prev);
      if (next.has(styleId)) next.delete(styleId);
      else next.add(styleId);
      return next;
    });
  }, []);

  const handleOpenReader = React.useCallback((styleId: string) => {
    const anchor = captureLibraryScrollAnchor(scrollContainerRef.current);
    pendingAnchorRef.current = anchor ?? { styleId, offset: 0 };
    setReaderStyleId(styleId);
  }, []);

  const handleCloseReader = React.useCallback((lastViewedStyleId: string | null) => {
    if (lastViewedStyleId) {
      pendingAnchorRef.current = {
        styleId: lastViewedStyleId,
        offset: pendingAnchorRef.current?.styleId === lastViewedStyleId ? pendingAnchorRef.current.offset : 12,
      };
    }
    setReaderStyleId(null);
  }, []);

  const handleToggleFavorite = React.useCallback(
    async (style: DistillStyleSummary) => {
      try {
        const result = await distillApi.updateStyle(style.id, {
          operationId: createDistillOperationId(),
          styleId: style.id,
          baseRevision: style.revision,
          metadataPatch: {
            favorite: { base: style.favorite, next: !style.favorite },
          },
        });
        if (result.type === "applied" || result.type === "partial_conflict") {
          onStyleUpdated(result.style);
        }
      } catch (err) {
        toast.error(extractErrorMessage(err, t("meta.saveFailed")));
      }
    },
    [onStyleUpdated, t],
  );

  const handleMoveOrder = React.useCallback(
    async (styleId: string, direction: "up" | "down") => {
      const currentOrder = [...styles]
        .sort((a, b) => a.manualOrder - b.manualOrder || b.updatedAt - a.updatedAt)
        .map((item) => item.id);
      const index = currentOrder.indexOf(styleId);
      const targetIndex = direction === "up" ? index - 1 : index + 1;
      if (index < 0 || targetIndex < 0 || targetIndex >= currentOrder.length) return;
      [currentOrder[index], currentOrder[targetIndex]] = [
        currentOrder[targetIndex],
        currentOrder[index],
      ];
      try {
        await distillApi.reorderStyles(currentOrder);
        await onRefresh();
      } catch (err) {
        toast.error(extractErrorMessage(err, t("library.reorderFailed")));
      }
    },
    [onRefresh, styles, t],
  );

  const handleCopyStyleText = React.useCallback(
    async (style: DistillStyleSummary) => {
      try {
        const detail = await distillApi.getStyle(style.id);
        const text = formatStylePlainText(detail.blocks, false);
        if (!text) return;
        await copyTextToClipboard(text);
        toast.success(t("library.copiedToast"));
      } catch (err) {
        toast.error(extractErrorMessage(err, t("library.copyFailed")));
      }
    },
    [t],
  );

  const handleDuplicateStyle = React.useCallback(
    async (style: DistillStyleSummary) => {
      try {
        const created = await distillApi.duplicateStyle(style.id);
        toast.success(t("library.duplicatedToast", { name: created.name || t("library.untitled") }));
        await onRefresh();
      } catch (err) {
        toast.error(extractErrorMessage(err, t("common.loadFailed")));
      }
    },
    [onRefresh, t],
  );

  const handleDeleteStyle = React.useCallback(
    async (style: DistillStyleSummary) => {
      const displayName = style.name.trim() || t("library.untitled");
      try {
        const result = await publish((impactFingerprint, resolutions) =>
          distillApi.deleteStyle(style.id, {
            baseRevision: style.revision,
            impactFingerprint,
            resolutions,
          }),
        );
        if (!result) return;
        setSelectedItems((prev) => prev.filter((item) => item.styleId !== style.id));
        await onRefresh();
        toast.success(t("library.deletedToast", { name: displayName }), {
          duration: 6000,
          action: {
            label: t("library.undo"),
            onClick: () => {
              void distillApi
                .restoreStyle(style.id, { undoOperationId: result.undoOperationId })
                .then(() => onRefresh())
                .catch((undoErr) => {
                  toast.error(extractErrorMessage(undoErr, t("library.undoFailed")));
                });
            },
          },
        });
      } catch (err) {
        toast.error(extractErrorMessage(err, t("common.loadFailed")));
      }
    },
    [onRefresh, publish, t],
  );

  const handleToggleStyleSelection = React.useCallback(
    (style: DistillStyleSummary) => {
      setSelectedItems((prev) => toggleStyleSelection(prev, style, t("library.untitled")));
      setSelectionCollapsed(false);
    },
    [t],
  );

  const handleToggleBlockSelection = React.useCallback(
    (style: DistillStyleSummary, block: DistillBlockSummary) => {
      setSelectedItems((prev) =>
        toggleBlockSelection(
          prev,
          style,
          block,
          t("library.untitled"),
          t,
        ),
      );
      setSelectionCollapsed(false);
    },
    [t],
  );

  const handleSaveCombo = async (comboName: string) => {
    if (selectedItems.length === 0 || comboSaving) return;
    setComboSaving(true);
    try {
      const finalName = comboName.trim() || t("multiselect.comboDefaultName");
      const summariesById = new Map<string, DistillStyleSummary>(
        styles.map((summary) => [summary.id, summary]),
      );
      const combineSelections = buildCombineBlockSelections(selectedItems, summariesById);
      if (combineSelections.length === 0) {
        toast.error(t("multiselect.emptySelection"));
        return;
      }
      const created = await distillApi.combineStyles({
        name: finalName,
        selections: combineSelections,
      });
      toast.success(t("multiselect.comboSaved", { name: created.name || finalName }));
      setComboDialogOpen(false);
      setSelectedItems([]);
      setSelectionMode(false);
      await onRefresh();
      onOpenStyle(created.id, "style");
    } catch (err) {
      toast.error(extractErrorMessage(err, t("meta.saveFailed")));
    } finally {
      setComboSaving(false);
    }
  };

  const attentionJobs = React.useMemo(() => {
    const byStyleId = new Map<
      string,
      { styleId: string; styleName: string; status: DistillJobBrief["status"] }
    >();
    for (const job of activeJobs) {
      if (!isDistillJobAttention(job.status)) continue;
      const style = styles.find((s) => s.id === job.styleId);
      byStyleId.set(job.styleId, {
        styleId: job.styleId,
        styleName: style?.name.trim() || t("library.untitled"),
        status: job.status,
      });
    }
    for (const style of styles) {
      if (
        style.activeJob &&
        isDistillJobAttention(style.activeJob.status) &&
        !byStyleId.has(style.id)
      ) {
        byStyleId.set(style.id, {
          styleId: style.id,
          styleName: style.name.trim() || t("library.untitled"),
          status: style.activeJob.status,
        });
      }
    }
    return Array.from(byStyleId.values());
  }, [activeJobs, styles, t]);

  // When entered from an assistant, one-tap card applies directly if unambiguous & conflict-free.
  const handleDirectUseForAssistant = React.useCallback(
    async (style: DistillStyleSummary) => {
      if (!mergeTarget?.assistantId) {
        onOpenMerge([{ styleId: style.id, versionMode: "current", blockIds: null }]);
        return;
      }
      if (mergeTarget.entryId) {
        onOpenMerge([{ styleId: style.id, versionMode: "current", blockIds: null }]);
        return;
      }
      if (directMergeBusyRef.current) return;
      directMergeBusyRef.current = true;
      const versionMode = style.finalizedVersionId ? "finalized" : "current";
      const sourceSpec: DistillMergeSourceSpec = {
        styleId: style.id,
        versionMode,
        blockIds: null,
      };
      try {
        const previewRes = await distillApi.previewMerge({
          sources: [sourceSpec],
          target: { mode: "existing", assistantId: mergeTarget.assistantId },
        });
        if (previewRes.type !== "ready") {
          onOpenMerge([sourceSpec]);
          return;
        }
        const pv = previewRes.preview;
        const needsUserReview =
          pv.hasUnresolvedConflicts ||
          pv.items.some(
            (item) =>
              item.action === "conflict_manual_edit" || item.action === "previously_deleted",
          );
        const actionable = pv.items.filter(
          (item) => item.selected && (item.action === "add_new" || item.action === "update_existing"),
        );
        if (needsUserReview || actionable.length === 0) {
          onOpenMerge([sourceSpec]);
          return;
        }
        const applied = await distillApi.commitMerge({
          operationId: pv.operationId,
          orderedItemKeys: pv.items.map((item) => item.itemKey),
          itemChoices: pv.items.map((item) => ({
            itemKey: item.itemKey,
            selected: item.selected,
            resolution: item.resolution ?? null,
            literalText: item.literalText,
            followFinalized: item.followFinalized,
          })),
        });
        if (applied.status === "applied" || applied.status === "replayed") {
          const appliedCount = applied.appliedItems.filter(
            (item) => item.outcome !== "skipped" && item.outcome !== "unchanged",
          ).length;
          toast.success(
            t("merge.mergedToast", {
              name:
                (applied.targetAssistantName || pv.targetAssistantName).trim() ||
                t("common.unnamed"),
              count: appliedCount || actionable.length,
            }),
            applied.undoOperationId
              ? {
                  duration: 7000,
                  action: {
                    label: t("merge.undoMerge"),
                    onClick: () => {
                      void distillApi
                        .undoMerge({
                          mergeOperationId: applied.operationId,
                          undoOperationId: applied.undoOperationId,
                        })
                        .then(() => toast.success(t("merge.undoSuccess")))
                        .catch((undoErr) =>
                          toast.error(extractErrorMessage(undoErr, t("merge.undoFailed"))),
                        );
                    },
                  },
                }
              : undefined,
          );
          const returnDest = mergeTarget.returnTo;
          onClearMergeTarget?.();
          if (returnDest) {
            void navigate(returnDest);
          }
          return;
        }
        onOpenMerge([sourceSpec]);
      } catch {
        onOpenMerge([sourceSpec]);
      } finally {
        directMergeBusyRef.current = false;
      }
    },
    [mergeTarget, navigate, onClearMergeTarget, onOpenMerge, t],
  );

  const handleOpenSendToForge = React.useCallback(
    async (style: DistillStyleSummary) => {
      try {
        const detail = await distillApi.getStyle(style.id);
        setForgeSendStyle(detail);
      } catch (err) {
        toast.error(extractErrorMessage(err, t("common.loadFailed")));
      }
    },
    [t],
  );

  const prepareLibraryForgeSource = React.useCallback(
    async (
      scope: "style" | "blocks" | "selection",
      requestedBlockIds: readonly string[],
    ): Promise<EditorForgePrepareResult> => {
      if (!forgeSendStyle) {
        return { ok: false, reason: "empty" };
      }
      const blocks = forgeSendStyle.blocks;
      const baseSource = {
        kind: "style",
        styleId: forgeSendStyle.id,
        revision: forgeSendStyle.revision,
        versionId: null,
        candidateId: null,
        name: forgeSendStyle.name,
      } as const;
      if (scope === "blocks") {
        const chosen = blocks.filter(
          (b) => requestedBlockIds.includes(b.id) && b.enabled && b.content.trim().length > 0,
        );
        if (chosen.length === 0) {
          return {
            ok: false,
            reason: "empty",
            message: isZh
              ? "请至少选择一个已启用且非空的类块。"
              : "Select at least one enabled, non-empty block.",
          };
        }
        return {
          ok: true,
          material: {
            source: { ...baseSource, blockIds: chosen.map((b) => b.id), ranges: [] },
            title: buildEditorForgeTitle(forgeSendStyle.name, "blocks", chosen, [], isZh),
          },
        };
      }
      const enabledNonEmpty = blocks.filter((b) => b.enabled && b.content.trim().length > 0);
      if (enabledNonEmpty.length === 0) {
        return {
          ok: false,
          reason: "empty",
          message: isZh
            ? "该文风暂无可送入的已启用正文。"
            : "No enabled content blocks to send.",
        };
      }
      return {
        ok: true,
        material: {
          source: { ...baseSource, blockIds: null, ranges: [] },
          title: buildEditorForgeTitle(forgeSendStyle.name, "style", enabledNonEmpty, [], isZh),
        },
      };
    },
    [forgeSendStyle, isZh],
  );

  const handleLibraryForgeSessionCreated = React.useCallback(
    (method: ForgeMethod, sessionId: string) => {
      setForgeSendStyle(null);
      void queryClient.invalidateQueries({
        queryKey: FORGE_QUERY_KEYS.library(method, false),
      });
      writeLastDistillSurface({ view: "forge", method, sessionId });
      void navigate(
        `/distill?method=${encodeURIComponent(method)}&session=${encodeURIComponent(sessionId)}`,
      );
    },
    [navigate, queryClient],
  );

  const renderCard = (style: DistillStyleSummary, index: number, column: 0 | 1) => (
    <LibraryCard
      key={style.id}
      style={style}
      index={index}
      column={column}
      total={filteredStyles.length}
      layout={layout}
      expanded={expandedIds.has(style.id)}
      blockFilter={blockFilter}
      manualSort={sort === "manual_order" && !hasFilters}
      selectionMode={selectionMode}
      pickingForAssistant={Boolean(mergeTarget?.assistantId)}
      selectedItems={selectedItems}
      coverFailed={Boolean(style.coverId && failedCovers.has(style.coverId))}
      onCoverError={handleCoverError}
      onMeasureHeight={handleMeasureHeight}
      onOpenStyle={(id) => onOpenStyle(id, "style")}
      onDirectUseForAssistant={(item) => void handleDirectUseForAssistant(item)}
      onOpenTrial={(id) => onOpenStyle(id, "trial")}
      onOpenJob={(id) => onOpenStyle(id, "source")}
      onToggleExpand={handleToggleExpand}
      onOpenReader={handleOpenReader}
      onEditMeta={(item) => setEditingMetaStyle(item)}
      onToggleFavorite={(item) => void handleToggleFavorite(item)}
      onMoveOrder={(id, dir) => void handleMoveOrder(id, dir)}
      onCopyText={(item) => void handleCopyStyleText(item)}
      onExport={setFileAction}
      onDuplicate={(item) => void handleDuplicateStyle(item)}
      onMerge={(item) => onOpenMerge([{ styleId: item.id, versionMode: "current", blockIds: null }])}
      onSendToForge={onOpenForge ? (item) => void handleOpenSendToForge(item) : undefined}
      onAddToFurnace={
        onAddToFurnace
          ? (item) => {
              const matched = blockFilter ? findMatchingBlock(item, blockFilter) : undefined;
              if (matched) {
                void onAddToFurnace([{ kind: "block", styleId: item.id, blockId: matched.id }]);
              } else {
                void onAddToFurnace([{ kind: "style", styleId: item.id }]);
              }
            }
          : undefined
      }
      onPickBlocksToFurnace={onAddToFurnace ? (item) => setPickBlocksStyle(item) : undefined}
      onDelete={(item) => void handleDeleteStyle(item)}
      onSelectTag={(tag) => setSelectedTag((current) => (current === tag ? null : tag))}
      onToggleStyleSelection={handleToggleStyleSelection}
      onToggleBlockSelection={handleToggleBlockSelection}
    />
  );

  return (
    <div className="rk-management flex h-dvh flex-col overflow-hidden">
      <a
        href="#distill-library-main"
        className="sr-only focus:not-sr-only focus:fixed focus:top-2 focus:left-2 focus:z-50 focus:rounded-md focus:bg-background focus:px-3 focus:py-2 focus:text-sm focus:shadow-md"
      >
        {isZh ? "跳到文风列表" : "Skip to styles"}
      </a>
      {review}
      {/* Top navigation bar: strictly single-row at 360px (Back, Title, New, More) */}
      <header className="rk-tool-bar shrink-0 border-b">
        <div className="mx-auto flex min-h-12 w-full max-w-[1440px] items-center gap-1.5 px-2.5 py-1 sm:px-4">
          <Button
            variant="ghost"
            size="sm"
            asChild
            className={cn(TOUCH_BTN_CLASS, "shrink-0 px-2 sm:px-3")}
          >
            <Link
              to={mergeTarget?.returnTo || chatPath}
              aria-label={t("nav.backToChat")}
              title={t("nav.backToChat")}
            >
              <ArrowLeft className="size-4" />
              <span className="hidden sm:inline">{t("nav.backToChat")}</span>
            </Link>
          </Button>
          <h1 className="mr-auto min-w-0 truncate text-sm font-semibold sm:text-base">
            {t("nav.library")}
          </h1>

          {onOpenForge && (
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="hidden sm:inline-flex"
              onClick={onOpenForge}
            >
              <FurnaceGlyph className="size-4 text-primary" />
              <span>{t("nav.title")}</span>
            </Button>
          )}

          {onOpenFurnace && (
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="hidden md:inline-flex"
              onClick={onOpenFurnace}
            >
              <Flame className="size-4 text-primary" />
              <span>
                {furnaceItemCount > 0
                  ? tf("entry.furnaceWithCount", { count: furnaceItemCount })
                  : tf("entry.furnace")}
              </span>
            </Button>
          )}

          <Button
            type="button"
            variant={selectionMode ? "secondary" : "ghost"}
            size="sm"
            aria-pressed={selectionMode}
            className="hidden sm:inline-flex"
            onClick={() => {
              setSelectionMode((active) => {
                if (active) setSelectedItems([]);
                return !active;
              });
              setSelectionCollapsed(false);
            }}
          >
            <CheckSquare className="size-4" />
            <span>{selectionMode ? t("multiselect.exit") : t("multiselect.enter")}</span>
          </Button>

          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            className="hidden md:inline-flex"
            onClick={handleToggleLayout}
            aria-label={layout === "single" ? t("library.layoutMasonry") : t("library.layoutSingle")}
            title={layout === "single" ? t("library.layoutMasonry") : t("library.layoutSingle")}
          >
            {layout === "single" ? <Columns2 className="size-4" /> : <List className="size-4" />}
          </Button>

          <Button
            variant="ghost"
            size="icon-sm"
            asChild
            className="hidden md:inline-flex"
            title={t("nav.settings")}
          >
            <Link to="/settings/distill" aria-label={t("nav.settings")}>
              <Settings className="size-4" />
            </Link>
          </Button>

          <Button
            type="button"
            size="sm"
            className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS, "shrink-0")}
            onClick={() => onCreateNew("source")}
          >
            <Plus className="size-4" />
            <span>{t("library.newDistill")}</span>
          </Button>

          <input
            ref={fileInput}
            type="file"
            accept=".json,.md,.markdown,.txt,application/json,text/markdown,text/plain"
            className="hidden"
            onChange={(event) => {
              const file = event.target.files?.[0];
              if (file) setFileAction(file);
              event.target.value = "";
            }}
          />
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button
                variant="ghost"
                size="icon-sm"
                className={cn(TOUCH_ICON_CLASS, "shrink-0")}
                aria-label={t("library.moreActions")}
              >
                <MoreHorizontal className="size-4" />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="w-52">
              {onOpenForge && (
                <DropdownMenuItem className="sm:hidden" onSelect={onOpenForge}>
                  <FurnaceGlyph className="size-4 text-primary" />
                  <span>{t("nav.title")}</span>
                </DropdownMenuItem>
              )}
              {onOpenFurnace && (
                <DropdownMenuItem className="md:hidden" onSelect={onOpenFurnace}>
                  <Flame className="size-4 text-primary" />
                  <span>
                    {furnaceItemCount > 0
                      ? tf("entry.furnaceWithCount", { count: furnaceItemCount })
                      : tf("entry.furnace")}
                  </span>
                </DropdownMenuItem>
              )}
              <DropdownMenuItem
                className="sm:hidden"
                onSelect={() => {
                  setSelectionMode((active) => {
                    if (active) setSelectedItems([]);
                    return !active;
                  });
                  setSelectionCollapsed(false);
                }}
              >
                <CheckSquare className="size-4" />
                <span>{selectionMode ? t("multiselect.exit") : t("multiselect.enter")}</span>
              </DropdownMenuItem>
              <DropdownMenuItem className="md:hidden" onSelect={handleToggleLayout}>
                {layout === "single" ? <Columns2 className="size-4" /> : <List className="size-4" />}
                <span>
                  {layout === "single" ? t("library.layoutMasonry") : t("library.layoutSingle")}
                </span>
              </DropdownMenuItem>
              <DropdownMenuItem
                className="sm:hidden"
                onSelect={() =>
                  setSort((prev) =>
                    prev === "manual_order" ? "recently_updated" : "manual_order",
                  )
                }
              >
                <ArrowUpDown className="size-4" />
                <span>
                  {sort === "manual_order" ? t("library.sortRecent") : t("library.sortManual")}
                </span>
              </DropdownMenuItem>
              <DropdownMenuSeparator className="md:hidden" />
              <DropdownMenuItem onSelect={() => fileInput.current?.click()}>
                <Upload className="size-4" />
                {t("styleFiles.import")}
              </DropdownMenuItem>
              {onOpenLoadedFurnace && (
                <DropdownMenuItem onSelect={() => setRecipesDialogOpen(true)}>
                  <BookMarked className="size-4" />
                  {tf("entry.myRecipes")}
                </DropdownMenuItem>
              )}
              <DropdownMenuItem onSelect={() => onCreateNew("style")}>
                <PenLine className="size-4" />
                {t("library.newBlank")}
              </DropdownMenuItem>
              <DropdownMenuSeparator className="md:hidden" />
              <DropdownMenuItem asChild className="md:hidden">
                <Link to="/settings/distill">
                  <Settings className="size-4" />
                  <span>{t("nav.settings")}</span>
                </Link>
              </DropdownMenuItem>
            </DropdownMenuContent>
          </DropdownMenu>
        </div>
      </header>

      {/* Merge target context banner when entered from Assistant Prompt Layout */}
      {mergeTarget?.assistantId && (
        <div className="shrink-0 border-b bg-primary/10 px-3 py-1.5 text-xs text-primary sm:px-4">
          <div className="mx-auto flex max-w-[1440px] items-center justify-between gap-2">
            <span className="truncate font-medium">
              {t("merge.forAssistantBanner", {
                name: mergeTarget.assistantName || mergeTarget.assistantId,
              })}
            </span>
            {onClearMergeTarget && (
              <Button
                type="button"
                variant="ghost"
                size="xs"
                className={cn(TOUCH_BTN_CLASS, "text-primary")}
                onClick={onClearMergeTarget}
              >
                {t("merge.clearTarget")}
              </Button>
            )}
          </div>
        </div>
      )}

      {/* Active / needs-check jobs bar */}
      {attentionJobs.length > 0 && (
        <div className="shrink-0 border-b bg-muted/40 px-3 py-1.5 sm:px-4">
          <div className="mx-auto flex max-w-[1440px] flex-wrap items-center gap-1.5 text-xs">
            <span className="font-medium text-muted-foreground">
              {t("library.activeJobsCount", { count: attentionJobs.length })}
            </span>
            {attentionJobs.map((item) => (
              <button
                key={item.styleId}
                type="button"
                onClick={() => onOpenStyle(item.styleId, "source")}
                className="inline-flex min-h-8 items-center gap-1.5 rounded-md border bg-background px-2.5 py-0.5 text-xs font-medium text-foreground transition-colors hover:border-primary hover:text-primary"
              >
                {isDistillJobActive(item.status) && (
                  <Loader2 className="size-3 text-primary motion-safe:animate-spin" />
                )}
                <span className="max-w-36 truncate">{item.styleName}</span>
                <span className="text-muted-foreground">
                  {isDistillJobActive(item.status)
                    ? t("library.statusRunning")
                    : item.status === "paused"
                      ? t("library.statusPaused")
                      : t("library.statusNeedsCheck")}
                </span>
              </button>
            ))}
          </div>
        </div>
      )}

      {/* Search & filter controls */}
      <div className="shrink-0 border-b bg-background px-3 py-2 sm:px-4">
        <div className="mx-auto max-w-[1440px] space-y-2">
          <div className="flex flex-wrap items-center gap-2">
            <div className="relative min-w-44 flex-1">
              <Search className="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground" />
              <Input
                type="search"
                value={query}
                onChange={(event) => setQuery(event.target.value)}
                placeholder={t("library.searchPlaceholder")}
                aria-label={t("library.searchPlaceholder")}
                className="h-10 pl-8 pr-9 text-sm sm:h-8"
              />
              {query && (
                <button
                  type="button"
                  onClick={() => setQuery("")}
                  aria-label={t("library.clearSearch")}
                  className="absolute top-1/2 right-1 inline-flex size-8 -translate-y-1/2 items-center justify-center rounded-sm text-muted-foreground hover:text-foreground sm:size-6"
                >
                  <X className="size-3.5" />
                </button>
              )}
            </div>

            <Button
              type="button"
              variant={favoritesOnly ? "secondary" : "outline"}
              size="sm"
              className={cn(TOUCH_BTN_CLASS)}
              aria-pressed={favoritesOnly}
              onClick={() => setFavoritesOnly((prev) => !prev)}
            >
              <Star className={cn("size-3.5", favoritesOnly && "fill-current text-amber-500")} />
              <span>{t("library.filterFavorites")}</span>
            </Button>

            <div className="hidden sm:block">
              <DistillSegmented
                value={sort === "manual_order" ? "manual_order" : "recently_updated"}
                onChange={(next) => setSort(next)}
                options={[
                  { value: "recently_updated", label: t("library.sortRecent") },
                  { value: "manual_order", label: t("library.sortManual") },
                ]}
              />
            </div>
          </div>

          {/* Content / Block filter strip (soft active tint, never competing solid primary) */}
          {blockFilters.length > 0 && (
            <div
              className="flex items-center gap-1.5 overflow-x-auto pb-0.5 [scrollbar-width:none]"
              role="group"
              aria-label={t("library.viewContent")}
            >
              <button
                type="button"
                aria-pressed={blockFilter === null}
                onClick={() => setBlockFilter(null)}
                className={cn(
                  "shrink-0 rounded-md px-2.5 py-1.5 text-xs font-medium transition-colors sm:py-1",
                  blockFilter === null
                    ? "bg-primary/15 text-primary dark:bg-primary/25 dark:text-foreground"
                    : "bg-muted text-muted-foreground hover:bg-accent hover:text-foreground",
                )}
              >
                {t("library.viewSummary")}
              </button>
              {blockFilters.map((candidate) => {
                const active = Boolean(
                  blockFilter &&
                    (candidate.key
                      ? blockFilter.key === candidate.key
                      : blockFilter.blockId === candidate.blockId),
                );
                const filterKey = candidate.key ? `key:${candidate.key}` : `id:${candidate.blockId}`;
                return (
                  <button
                    key={filterKey}
                    type="button"
                    aria-pressed={active}
                    onClick={() => setBlockFilter(active ? null : candidate)}
                    className={cn(
                      "shrink-0 rounded-md px-2.5 py-1.5 text-xs font-medium transition-colors sm:py-1",
                      active
                        ? "bg-primary/15 text-primary dark:bg-primary/25 dark:text-foreground"
                        : "bg-muted text-muted-foreground hover:bg-accent hover:text-foreground",
                    )}
                  >
                    {candidate.title}
                  </button>
                );
              })}
            </div>
          )}

          {/* Tag strip: hidden when no tags exist */}
          {tags.length > 0 && (
            <div
              className="flex items-center gap-1.5 overflow-x-auto pb-0.5 [scrollbar-width:none]"
              role="group"
              aria-label={t("library.tagsLabel")}
            >
              <button
                type="button"
                aria-pressed={selectedTag === null}
                onClick={() => setSelectedTag(null)}
                className={cn(
                  "shrink-0 rounded-md px-2 py-0.5 text-xs transition-colors",
                  selectedTag === null
                    ? "bg-secondary font-medium text-secondary-foreground"
                    : "text-muted-foreground hover:bg-accent hover:text-foreground",
                )}
              >
                {t("library.filterAll")}
              </button>
              {tags.map((tag) => {
                const active = selectedTag === tag;
                return (
                  <button
                    key={tag}
                    type="button"
                    aria-pressed={active}
                    onClick={() => setSelectedTag(active ? null : tag)}
                    className={cn(
                      "shrink-0 rounded-md px-2 py-0.5 text-xs transition-colors",
                      active
                        ? "bg-primary/15 font-medium text-primary"
                        : "bg-muted/70 text-muted-foreground hover:bg-accent hover:text-foreground",
                    )}
                  >
                    {tag}
                  </button>
                );
              })}
            </div>
          )}
        </div>
      </div>

      {/* Main scrollable library container */}
      <main
        id="distill-library-main"
        ref={scrollContainerRef}
        onWheel={() => { pendingAnchorRef.current = null; }}
        onTouchStart={() => { pendingAnchorRef.current = null; }}
        onScroll={handleScroll}
        data-testid="distill-library-scroll"
        className="min-h-0 flex-1 overflow-y-auto px-3 py-2 sm:px-4"
      >
        <div className="mx-auto max-w-[1440px] pb-8">
          {Boolean(error) && (
            <div
              role="alert"
              className="mb-3 flex flex-wrap items-center gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-sm text-destructive"
            >
              <span>{extractErrorMessage(error, t("common.loadFailed"))}</span>
              <Button
                type="button"
                variant="outline"
                size="xs"
                className={TOUCH_BTN_CLASS}
                onClick={() => void onRefresh()}
              >
                <RefreshCw className="size-3.5" />
                <span>{t("common.retry")}</span>
              </Button>
            </div>
          )}

          {loading && styles.length === 0 ? (
            <div className="flex items-center justify-center gap-2 py-16 text-sm text-muted-foreground" role="status">
              <Loader2 className="size-4 motion-safe:animate-spin" />
              <span>{t("common.loading")}</span>
            </div>
          ) : Boolean(error) && styles.length === 0 ? null : styles.length === 0 ? (
            <div className="mx-auto max-w-md py-16 text-center space-y-4">
              <h2 className="text-base font-semibold">{t("library.emptyTitle")}</h2>
              <p className="text-sm text-muted-foreground">{t("library.emptyDesc")}</p>
              <div className="flex flex-wrap justify-center gap-2">
                <Button
                  type="button"
                  variant="outline"
                  className={TOUCH_BTN_CLASS}
                  onClick={() => onCreateNew("source")}
                >
                  <Plus className="size-4 text-primary" />
                  <span>{t("library.emptyActionPaste")}</span>
                </Button>
                {onOpenForge && (
                  <Button
                    type="button"
                    variant="outline"
                    className={TOUCH_BTN_CLASS}
                    onClick={onOpenForge}
                  >
                    <FurnaceGlyph className="size-4 text-primary" />
                    <span>{t("library.emptyActionHeart")}</span>
                  </Button>
                )}
                <Button
                  type="button"
                  variant="outline"
                  className={TOUCH_BTN_CLASS}
                  onClick={() => onCreateNew("style")}
                >
                  <PenLine className="size-4" />
                  <span>{t("library.emptyActionManual")}</span>
                </Button>
                {onOpenFurnace && (
                  <Button
                    type="button"
                    variant="outline"
                    className={TOUCH_BTN_CLASS}
                    onClick={onOpenFurnace}
                  >
                    <Flame className="size-4 text-primary" />
                    <span>
                      {furnaceItemCount > 0
                        ? tf("entry.furnaceWithCount", { count: furnaceItemCount })
                        : tf("entry.furnace")}
                    </span>
                  </Button>
                )}
              </div>
            </div>
          ) : filteredStyles.length === 0 ? (
            <div className="py-16 text-center space-y-3">
              <p className="text-sm text-muted-foreground">{t("library.emptyFiltered")}</p>
              {hasFilters && (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  className={TOUCH_BTN_CLASS}
                  onClick={() => {
                    setQuery("");
                    setFavoritesOnly(false);
                    setSelectedTag(null);
                    setBlockFilter(null);
                  }}
                >
                  {t("library.resetFilters")}
                </Button>
              )}
            </div>
          ) : layout === "masonry" && masonryColumns ? (
            <div
              data-testid="distill-library-masonry"
              className="grid grid-cols-2 items-start gap-2.5 pt-1"
            >
              <div className="min-w-0">
                {masonryColumns[0].map((placed) =>
                  renderCard(placed.style, placed.index, 0),
                )}
              </div>
              <div className="min-w-0">
                {masonryColumns[1].map((placed) =>
                  renderCard(placed.style, placed.index, 1),
                )}
              </div>
            </div>
          ) : (
            <div data-testid="distill-library-single" className="mx-auto max-w-4xl divide-y-0">
              {filteredStyles.map((style, index) => renderCard(style, index, 0))}
            </div>
          )}
        </div>
      </main>

      {/* Multi-select bottom tray */}
      {(selectionMode || selectedItems.length > 0) && (
        <LibrarySelectionBar
          selected={selectedItems}
          collapsed={selectionCollapsed}
          onToggleCollapsed={() => setSelectionCollapsed((prev) => !prev)}
          onRemoveItem={(key) => setSelectedItems((prev) => removeSelectionByKey(prev, key))}
          onClear={() => setSelectedItems([])}
          onExit={() => {
            setSelectedItems([]);
            setSelectionMode(false);
          }}
          onSaveCombo={() => setComboDialogOpen(true)}
          onMerge={() => {
            const sources = buildSelectionMergeSources(selectedItems);
            if (sources.length === 0) {
              toast.error(t("multiselect.emptySelection"));
              return;
            }
            onOpenMerge(sources);
          }}
          onAddToFurnace={
            onAddToFurnace
              ? () => {
                  const summariesById = new Map<string, DistillStyleSummary>(
                    styles.map((summary) => [summary.id, summary]),
                  );
                  const inputs = buildFurnaceInputsFromSelection(selectedItems, summariesById);
                  if (inputs.length === 0) {
                    toast.error(t("multiselect.emptySelection"));
                    return;
                  }
                  void onAddToFurnace(inputs);
                }
              : undefined
          }
        />
      )}

      {/* Reading drawer */}
      <LibraryReader
        open={readerStyleId !== null}
        styles={filteredStyles}
        activeStyleId={readerStyleId}
        blockFilter={blockFilter}
        selectionMode={selectionMode}
        selectedItems={selectedItems}
        onNavigate={(nextId) => setReaderStyleId(nextId)}
        onClose={handleCloseReader}
        onEditStyle={(styleId) => onOpenStyle(styleId, "style")}
        onOpenTrial={(styleId) => onOpenStyle(styleId, "trial")}
        onAddToFurnace={onAddToFurnace}
        onToggleStyleSelection={handleToggleStyleSelection}
        onToggleBlockSelection={handleToggleBlockSelection}
      />

      {fileAction && (
        <StyleFileDialog
          action={fileAction}
          styles={styles}
          onClose={() => setFileAction(null)}
          onImported={(id) => {
            setFileAction(null);
            void onRefresh();
            onOpenStyle(id, "style");
          }}
        />
      )}
      {/* Metadata & vertical cover edit dialog */}
      <LibraryMetaDialog
        style={editingMetaStyle}
        open={editingMetaStyle !== null}
        onOpenChange={(open) => {
          if (!open) setEditingMetaStyle(null);
        }}
        onUpdated={(updated) => {
          onStyleUpdated(updated);
          setEditingMetaStyle(null);
        }}
      />

      {/* Save selection as new combined style (non-blocking side panel / bottom drawer) */}
      <DistillSideSheet
        open={comboDialogOpen}
        onOpenChange={(next) => {
          if (!comboSaving) setComboDialogOpen(next);
        }}
        title={t("multiselect.comboTitle")}
        size="sm"
        dismissDisabled={comboSaving}
        footer={
          <>
            <Button
              type="button"
              variant="outline"
              disabled={comboSaving}
              className={TOUCH_BTN_CLASS}
              onClick={() => setComboDialogOpen(false)}
            >
              {t("common.cancel")}
            </Button>
            <BlockedActionButton
              type="button"
              busy={comboSaving}
              blockedReason={
                !comboNameInput.trim() ? t("multiselect.comboPlaceholder") : null
              }
              onClick={() => void handleSaveCombo(comboNameInput)}
            >
              {comboSaving ? t("common.saving") : t("common.save")}
            </BlockedActionButton>
          </>
        }
      >
        <form
          className="space-y-3"
          onSubmit={(event) => {
            event.preventDefault();
            if (comboNameInput.trim()) void handleSaveCombo(comboNameInput);
          }}
        >
          <Input
            value={comboNameInput}
            onChange={(event) => setComboNameInput(event.target.value)}
            placeholder={t("multiselect.comboPlaceholder")}
            autoFocus
          />
        </form>
      </DistillSideSheet>

      {/* Pick specific blocks of a style to add to Free Blend (non-blocking side sheet) */}
      {pickBlocksStyle && onAddToFurnace && (
        <DistillSideSheet
          open
          onOpenChange={(next) => {
            if (!next) setPickBlocksStyle(null);
          }}
          title={tf("entry.pickBlocksTitle")}
          description={tf("entry.pickBlocksDesc", {
            name: pickBlocksStyle.name.trim() || t("library.untitled"),
          })}
          size="sm"
          footer={
            <>
              <Button
                type="button"
                variant="outline"
                className={TOUCH_BTN_CLASS}
                onClick={() => setPickBlocksStyle(null)}
              >
                {t("common.cancel")}
              </Button>
              <BlockedActionButton
                type="button"
                blockedReason={
                  pickedBlockIds.length === 0 ? t("multiselect.emptySelection") : null
                }
                onClick={() => {
                  const availableIds = pickBlocksStyle.blocks
                    .filter((b) => b.enabled && (b.hasContent || b.preview.trim().length > 0))
                    .map((b) => b.id);
                  const inputs: FurnaceInput[] =
                    availableIds.length > 1 &&
                    availableIds.every((id) => pickedBlockIds.includes(id))
                      ? [{ kind: "style", styleId: pickBlocksStyle.id }]
                      : pickedBlockIds.map((blockId) => ({
                          kind: "block",
                          styleId: pickBlocksStyle.id,
                          blockId,
                        }));
                  void onAddToFurnace(inputs);
                  setPickBlocksStyle(null);
                }}
              >
                <Flame className="size-4" />
                <span>
                  {tf("entry.pickBlocksSubmit", { count: pickedBlockIds.length })}
                </span>
              </BlockedActionButton>
            </>
          }
        >
          {(() => {
            const available = pickBlocksStyle.blocks.filter(
              (b) => b.enabled && (b.hasContent || b.preview.trim().length > 0),
            );
            if (available.length === 0) {
              return (
                <p className="text-sm text-muted-foreground">{tf("entry.noContentBlocks")}</p>
              );
            }
            return (
              <div className="space-y-2">
                <div className="flex items-center gap-2">
                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    onClick={() => setPickedBlockIds(available.map((b) => b.id))}
                  >
                    {tf("entry.selectAllBlocks")}
                  </Button>
                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    onClick={() => setPickedBlockIds([])}
                  >
                    {tf("entry.clearBlockSelection")}
                  </Button>
                </div>
                <div className="space-y-1.5">
                  {available.map((block) => {
                    const checked = pickedBlockIds.includes(block.id);
                    const label = resolveBlockDisplayTitle(block, t);
                    return (
                      <label
                        key={block.id}
                        className="flex min-h-11 cursor-pointer items-start gap-2.5 rounded-md border px-2.5 py-2 text-xs hover:bg-accent/40"
                      >
                        <Checkbox
                          checked={checked}
                          onCheckedChange={(val) => {
                            setPickedBlockIds((prev) =>
                              val === true
                                ? prev.includes(block.id)
                                  ? prev
                                  : [...prev, block.id]
                                : prev.filter((id) => id !== block.id),
                            );
                          }}
                        />
                        <div className="min-w-0 flex-1">
                          <p className="font-medium text-foreground">{label}</p>
                          {block.preview && (
                            <p className="line-clamp-1 text-[11px] text-muted-foreground">
                              {block.preview}
                            </p>
                          )}
                        </div>
                      </label>
                    );
                  })}
                </div>
              </div>
            );
          })()}
        </DistillSideSheet>
      )}

      {/* Send style from Library directly to Forge */}
      {forgeSendStyle && (
        <DistillEditorForgeDialog
          open
          onOpenChange={(next) => {
            if (!next) setForgeSendStyle(null);
          }}
          blocks={forgeSendStyle.blocks}
          styleName={forgeSendStyle.name}
          hasUnsavedChanges={false}
          hasActiveConflict={false}
          allowExtract={!forgeSendStyle.unfiled}
          initialScope="style"
          initialBlockIds={[]}
          capturedSelectionSpans={[]}
          onOpenConflict={() => {}}
          onRefreshStyle={onRefresh}
          onPrepareSource={prepareLibraryForgeSource}
          onSessionCreated={handleLibraryForgeSessionCreated}
        />
      )}

      {/* My Recipes dialog opened from Library overflow menu */}
      {onOpenLoadedFurnace && (
        <RecipeDialog
          open={recipesDialogOpen}
          onOpenChange={setRecipesDialogOpen}
          onLoaded={(loaded) => onOpenLoadedFurnace(loaded)}
        />
      )}
    </div>
  );
}
