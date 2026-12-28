import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import {
  ArrowDown,
  ArrowUp,
  ChevronDown,
  ChevronRight,
  ChevronUp,
  Lock,
  Pencil,
  Plus,
  RefreshCw,
  Save,
  Scissors,
  Trash2,
  X,
} from "lucide-react";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import type { AssistantProfile } from "@overlay/types/settings";
import { distillApi } from "@overlay/lib/distill";
import { ForgeBookPicker } from "./forge-book-picker";
import { createId } from "@overlay/lib/id";
import { distillTrialApi, type DistillTrialTask } from "@overlay/lib/distill-trial";
import type {
  DistillBlock,
  DistillStyleDetail,
  DistillStyleSummary,
  DistillTemplate,
} from "@overlay/lib/distill-types";
import {
  DEFAULT_FORGE_IDENTITY,
  forgeApi,
  type ForgeDraft,
  type ForgeSource,
  type ForgeSpan,
  type ForgeWorkBindings,
} from "@overlay/lib/distill-session";
import {
  makeForgeSource,
  makeForgeSpan,
  SectionHeader,
  SegmentSwitch,
  snapUtf16Offset,
  sourceDisplayName,
  translateBlockTitle,
  tWork,
  useMissingTarget,
} from "./forge-work-shared";

export type MarkKind = "lock" | "delete" | "keep" | "comment";
export type NonStyleSourceKind = "prose" | "prompt" | "text";

const NO_ASSISTANTS: readonly AssistantProfile[] = [];

function markKindLabel(kind: string, zh: boolean): string {
  switch (kind) {
    case "lock":
      return tWork(zh, "materials.lockSpan");
    case "delete":
      return tWork(zh, "materials.markDelete");
    case "keep":
      return tWork(zh, "materials.markKeep");
    case "comment":
      return tWork(zh, "materials.markComment");
    default:
      return kind;
  }
}

function resolveVersionBlocks(
  detail: DistillStyleDetail | undefined,
  source: ForgeSource,
  candidates: readonly {
    id: string;
    items: readonly { targetBlockId?: string | null; heading: string; content: string }[];
  }[],
): DistillBlock[] {
  if (!detail) return [];
  if (source.candidateId) {
    const cand = candidates.find((c) => c.id === source.candidateId);
    if (cand && cand.items.length > 0) {
      return detail.blocks.map((block) => {
        const matched = cand.items.find((item) => item.targetBlockId === block.id);
        return matched ? { ...block, content: matched.content } : block;
      });
    }
  }
  return detail.blocks;
}

interface JobOption {
  jobId: string;
  label: string;
}

// ---- Query error strip ----

function QueryErrorNotice({
  zh,
  label,
  hasCachedData,
  onRetry,
}: {
  zh: boolean;
  label?: string;
  hasCachedData?: boolean;
  onRetry: () => void;
}) {
  return (
    <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-muted/60 px-3 py-2 text-xs text-muted-foreground">
      <span>
        {hasCachedData
          ? tWork(zh, "common.refreshFailed")
          : label || tWork(zh, "common.loadFailed")}
      </span>
      <button
        type="button"
        onClick={onRetry}
        className="inline-flex items-center gap-1 font-medium text-primary hover:underline"
      >
        <RefreshCw className="size-3" />
        {tWork(zh, "common.retry")}
      </button>
    </div>
  );
}

// ---- Single Style Source Row ----

function StyleSourceRow({
  source,
  index,
  isFirstRow,
  isPrimary,
  isEmptyBlockSelection,
  canMoveUp,
  canMoveDown,
  canRemove,
  styles,
  marks,
  markKinds,
  showMaterialRef,
  showJobPicker,
  sourceNote,
  defaultExpanded,
  forceExpandSignal,
  busy,
  zh,
  onUpdateSource,
  onSetEmptySelection,
  onRemove,
  onMove,
  onMakePrimary,
  onAddMark,
  onRemoveMark,
}: {
  source: ForgeSource;
  index: number;
  isFirstRow: boolean;
  isPrimary: boolean;
  isEmptyBlockSelection: boolean;
  canMoveUp: boolean;
  canMoveDown: boolean;
  canRemove: boolean;
  styles: readonly DistillStyleSummary[];
  marks: readonly ForgeSpan[];
  markKinds: readonly MarkKind[];
  showMaterialRef: boolean;
  showJobPicker: boolean;
  sourceNote?: string;
  defaultExpanded?: boolean;
  forceExpandSignal: number;
  busy: boolean;
  zh: boolean;
  onUpdateSource: (next: ForgeSource, primarySwitched?: boolean, prevBlockIds?: string[]) => void;
  onSetEmptySelection: (empty: boolean) => void;
  onRemove: () => void;
  onMove: (delta: -1 | 1) => void;
  onMakePrimary?: () => void;
  onAddMark: (mark: ForgeSpan) => void;
  onRemoveMark: (index: number) => void;
}) {
  const styleId = source.styleId?.trim() ?? "";
  const [expanded, setExpanded] = React.useState(Boolean(defaultExpanded || !styleId));
  const [activeBlockId, setActiveBlockId] = React.useState<string | null>(null);
  const [locksOpen, setLocksOpen] = React.useState(false);
  const [pendingSelection, setPendingSelection] = React.useState<{
    blockId: string;
    start: number;
    end: number;
    quote: string;
  } | null>(null);
  const [markComment, setMarkComment] = React.useState("");

  React.useEffect(() => {
    if (forceExpandSignal > 0) {
      setExpanded(true);
    }
  }, [forceExpandSignal]);

  const detailQuery = useQuery({
    queryKey: ["distill", "forge-style-detail", styleId],
    queryFn: ({ signal }) => distillApi.getStyle(styleId, { signal }),
    enabled: Boolean(styleId),
    retry: false,
    staleTime: 30_000,
  });

  const versionsQuery = useQuery({
    queryKey: ["distill", "forge-style-versions", styleId],
    queryFn: ({ signal }) => distillApi.listVersions(styleId, { signal }),
    enabled: Boolean(styleId) && (expanded || showJobPicker),
    retry: false,
    staleTime: 30_000,
  });

  const candidatesQuery = useQuery({
    queryKey: ["distill", "forge-style-candidates", styleId],
    queryFn: ({ signal }) => distillApi.listCandidates(styleId, { signal }),
    enabled: Boolean(styleId) && (expanded || showJobPicker),
    retry: false,
    staleTime: 30_000,
  });

  const materialsQuery = useQuery({
    queryKey: ["distill", "forge-style-materials", styleId],
    queryFn: ({ signal }) => distillApi.listMaterials(styleId, { signal }),
    enabled: Boolean(styleId) && expanded && showMaterialRef,
    retry: false,
    staleTime: 30_000,
  });

  const versionDetailQuery = useQuery({
    queryKey: ["distill", "forge-style-version-detail", styleId, source.versionId ?? ""],
    queryFn: ({ signal }) =>
      distillApi.getVersion(styleId, source.versionId ?? "", { signal }),
    enabled: Boolean(styleId && source.versionId && expanded),
    retry: false,
    staleTime: 60_000,
  });

  const detail = detailQuery.data;
  const versions = versionsQuery.data ?? [];
  const candidates = candidatesQuery.data ?? [];
  const materials = materialsQuery.data ?? [];
  const summaryStyle = React.useMemo(
    () => styles.find((s) => s.id === styleId),
    [styleId, styles],
  );

  const blocks: DistillBlock[] = React.useMemo(() => {
    if (source.versionId && versionDetailQuery.data?.snapshot?.blocks) {
      return versionDetailQuery.data.snapshot.blocks;
    }
    return resolveVersionBlocks(detail, source, candidates);
  }, [candidates, detail, source, versionDetailQuery.data]);

  const jobOptions = React.useMemo<JobOption[]>(() => {
    if (!showJobPicker || !styleId) return [];
    const seen = new Set<string>();
    const list: JobOption[] = [];
    const pushJob = (jobId: string | null | undefined, label: string) => {
      const clean = jobId?.trim();
      if (!clean || seen.has(clean)) return;
      seen.add(clean);
      list.push({ jobId: clean, label });
    };

    if (detail?.activeJob?.jobId) {
      pushJob(
        detail.activeJob.jobId,
        tWork(zh, "materials.jobItem", {
          attempt: detail.activeJob.attempt || 1,
          label: tWork(zh, "common.status." + detail.activeJob.status),
        }),
      );
    }
    for (const ver of versions) {
      if (ver.sourceJobId) {
        pushJob(
          ver.sourceJobId,
          `v${ver.versionNumber}${ver.name ? ` · ${ver.name}` : ""}`,
        );
      }
    }
    candidates.forEach((cand, idx) => {
      if (cand.jobId) {
        pushJob(
          cand.jobId,
          tWork(zh, "materials.candidateLabel", { n: idx + 1 }),
        );
      }
    });
    if (source.jobId?.trim() && !seen.has(source.jobId.trim())) {
      pushJob(source.jobId.trim(), tWork(zh, "materials.jobLabel"));
    }
    return list;
  }, [candidates, detail?.activeJob, showJobPicker, source.jobId, styleId, versions, zh]);

  const enabledBlocks = React.useMemo(
    () => blocks.filter((b) => b.enabled !== false),
    [blocks],
  );

  // null means enabled blocks; emptySourceIndexes overrides display to empty without writing invalid [].
  const effectiveSelectedIds = React.useMemo<Set<string>>(() => {
    if (isEmptyBlockSelection) return new Set();
    if (source.blockIds === null || source.blockIds === undefined) {
      if (blocks.length > 0) {
        return new Set(enabledBlocks.map((b) => b.id));
      }
      if (summaryStyle?.blocks?.length) {
        return new Set(
          summaryStyle.blocks.filter((b) => b.enabled !== false).map((b) => b.id),
        );
      }
      return new Set();
    }
    return new Set(source.blockIds);
  }, [blocks.length, enabledBlocks, isEmptyBlockSelection, source.blockIds, summaryStyle?.blocks]);

  const blockTitleSummary = React.useMemo(() => {
    if (!styleId) return "";
    if (isEmptyBlockSelection) return tWork(zh, "materials.noBlocksSelected");
    const listSource =
      blocks.length > 0
        ? blocks
        : (summaryStyle?.blocks ?? []);
    const activeBlocks =
      source.blockIds === null || source.blockIds === undefined
        ? listSource.filter((b) => b.enabled !== false)
        : listSource.filter((b) => source.blockIds!.includes(b.id));
    if (activeBlocks.length === 0) return sourceNote || "";
    return activeBlocks.map((b) => translateBlockTitle(b, zh)).join(" ");
  }, [blocks, isEmptyBlockSelection, source.blockIds, sourceNote, styleId, summaryStyle?.blocks, zh]);

  const ranges = source.ranges ?? [];
  const sourceMarks = marks
    .map((mark, idx) => ({ mark, idx }))
    .filter(({ mark }) => blocks.some((b) => b.id === mark.blockId));

  const versionSelectValue = source.versionId
    ? `v:${source.versionId}`
    : source.candidateId
      ? `c:${source.candidateId}`
      : "current";

  const rebuildSource = (patch: Partial<ForgeSource>): ForgeSource =>
    makeForgeSource({
      kind: "style",
      styleId: patch.styleId ?? styleId,
      revision: patch.revision ?? detail?.revision ?? source.revision ?? 0,
      versionId: patch.versionId !== undefined ? patch.versionId : (source.versionId ?? null),
      candidateId:
        patch.candidateId !== undefined ? patch.candidateId : (source.candidateId ?? null),
      name: patch.name ?? (source.name || detail?.name || summaryStyle?.name || ""),
      blockIds: patch.blockIds !== undefined ? patch.blockIds : (source.blockIds ?? null),
      materialId:
        patch.materialId !== undefined ? patch.materialId : (source.materialId ?? null),
      jobId: patch.jobId !== undefined ? patch.jobId : (source.jobId ?? null),
      ranges: patch.ranges !== undefined ? patch.ranges : ranges,
    });

  const handleStylePick = (nextStyleId: string) => {
    const summary = styles.find((s) => s.id === nextStyleId);
    const prevBlockIds = blocks.map((b) => b.id);
    setActiveBlockId(null);
    setPendingSelection(null);
    onSetEmptySelection(false);
    onUpdateSource(
      makeForgeSource({
        kind: "style",
        styleId: nextStyleId,
        revision: summary?.revision ?? 0,
        name: summary?.name ?? "",
        blockIds: null,
        ranges: [],
      }),
      isPrimary && nextStyleId !== styleId,
      prevBlockIds,
    );
  };

  const handleVersionPick = (raw: string) => {
    setPendingSelection(null);
    if (raw === "current") {
      onUpdateSource(rebuildSource({ versionId: null, candidateId: null }));
      return;
    }
    if (raw.startsWith("v:")) {
      onUpdateSource(rebuildSource({ versionId: raw.slice(2), candidateId: null }));
      return;
    }
    if (raw.startsWith("c:")) {
      onUpdateSource(rebuildSource({ versionId: null, candidateId: raw.slice(2) }));
    }
  };

  // toggling a block uses exact enabled set; clearing to 0 keeps local empty selection without writing [] or null!
  const toggleBlock = (blockId: string) => {
    if (isEmptyBlockSelection) {
      onSetEmptySelection(false);
      onUpdateSource(rebuildSource({ blockIds: [blockId] }));
      return;
    }
    const nextSet = new Set(effectiveSelectedIds);
    if (nextSet.has(blockId)) {
      nextSet.delete(blockId);
    } else {
      nextSet.add(blockId);
    }
    if (nextSet.size === 0) {
      onSetEmptySelection(true);
      return;
    }
    onSetEmptySelection(false);
    onUpdateSource(rebuildSource({ blockIds: Array.from(nextSet) }));
  };

  const selectAllEnabledBlocks = () => {
    onSetEmptySelection(false);
    onUpdateSource(rebuildSource({ blockIds: null }));
  };

  const displayName = styleId
    ? sourceDisplayName(source, styles, index, zh)
    : tWork(zh, "materials.pickStylePlaceholder");

  return (
    <div className={cn(!isFirstRow && "border-t border-border/80")}>
      {/* Compact single-row summary matching app.js src() */}
      <div className="flex min-h-[42px] items-center gap-2 py-1.5 text-sm">
        <button
          type="button"
          onClick={() => setExpanded((v) => !v)}
          className="flex min-w-0 flex-1 items-center gap-2 text-left"
        >
          <span
            className={cn(
              "truncate font-semibold",
              styleId ? "text-foreground" : "text-muted-foreground font-normal",
            )}
          >
            {displayName}
          </span>
          {isPrimary ? (
            <span className="shrink-0 text-xs text-muted-foreground">
              {tWork(zh, "materials.primaryTag")}
            </span>
          ) : null}
          <span
            className={cn(
              "ml-auto truncate text-right text-[13px]",
              isEmptyBlockSelection ? "text-destructive" : "text-muted-foreground",
            )}
          >
            {sourceNote && !isEmptyBlockSelection && source.blockIds == null
              ? sourceNote
              : blockTitleSummary}
          </span>
          {expanded ? (
            <ChevronUp className="size-4 shrink-0 text-muted-foreground" />
          ) : (
            <ChevronRight className="size-4 shrink-0 text-muted-foreground" />
          )}
        </button>

        {onMakePrimary && !isPrimary && styleId ? (
          <button
            type="button"
            disabled={busy}
            onClick={onMakePrimary}
            className="shrink-0 px-1.5 text-xs font-medium text-primary hover:underline disabled:opacity-50"
          >
            {tWork(zh, "materials.setPrimary")}
          </button>
        ) : null}
        {canRemove ? (
          <button
            type="button"
            disabled={busy}
            aria-label={tWork(zh, "common.remove")}
            onClick={onRemove}
            className="inline-flex size-7 shrink-0 items-center justify-center rounded-md text-muted-foreground hover:bg-muted hover:text-destructive disabled:opacity-50"
          >
            <Trash2 className="size-3.5" />
          </button>
        ) : null}
      </div>

      {/* Expanded inline details (matching app.js sheets.src) */}
      {expanded ? (
        <div className="space-y-3 pb-3 pt-1">
          {/* Style picker + ordering controls */}
          <div className="flex flex-wrap items-center gap-2">
            <select
              aria-label={tWork(zh, "materials.pickStylePlaceholder")}
              value={styleId}
              disabled={busy}
              onChange={(e) => handleStylePick(e.target.value)}
              className="h-9 min-w-[160px] flex-1 rounded-lg border border-input bg-background px-2.5 text-sm text-foreground focus-visible:outline-2 focus-visible:outline-ring"
            >
              <option value="">{tWork(zh, "materials.pickStylePlaceholder")}</option>
              {styles.map((item) => (
                <option key={item.id} value={item.id}>
                  {item.name}
                  {item.finalizedVersionId ? ` · ${tWork(zh, "materials.finalizedTag")}` : ""}
                </option>
              ))}
            </select>
            {canMoveUp ? (
              <Button
                type="button"
                variant="ghost"
                size="icon"
                disabled={busy}
                aria-label={tWork(zh, "materials.moveUp")}
                onClick={() => onMove(-1)}
                className="size-8"
              >
                <ArrowUp className="size-3.5" />
              </Button>
            ) : null}
            {canMoveDown ? (
              <Button
                type="button"
                variant="ghost"
                size="icon"
                disabled={busy}
                aria-label={tWork(zh, "materials.moveDown")}
                onClick={() => onMove(1)}
                className="size-8"
              >
                <ArrowDown className="size-3.5" />
              </Button>
            ) : null}
          </div>

          {styleId ? (
            <>
              {/* Query error feedback without hiding cached data */}
              {detailQuery.isError ? (
                <QueryErrorNotice
                  zh={zh}
                  label={tWork(zh, "materials.stylesLoadedError")}
                  hasCachedData={Boolean(detail)}
                  onRetry={() => void detailQuery.refetch()}
                />
              ) : null}

              {/* Block chips */}
              {detailQuery.isLoading && blocks.length === 0 ? (
                <p className="text-xs text-muted-foreground">{tWork(zh, "common.loading")}</p>
              ) : blocks.length > 0 ? (
                <div className="space-y-2">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <span className="text-xs text-muted-foreground">
                      {tWork(zh, "materials.blocksLabel")}
                    </span>
                    {source.blockIds !== null || isEmptyBlockSelection ? (
                      <button
                        type="button"
                        disabled={busy}
                        onClick={selectAllEnabledBlocks}
                        className="text-xs font-medium text-primary hover:underline disabled:opacity-50"
                      >
                        {tWork(zh, "materials.selectAllEnabled")}
                      </button>
                    ) : null}
                  </div>

                  <div className="flex flex-wrap gap-1.5">
                    {blocks.map((block) => {
                      const isDisabledBlock = block.enabled === false;
                      const selected =
                        !isEmptyBlockSelection &&
                        effectiveSelectedIds.has(block.id) &&
                        (!isDisabledBlock || source.blockIds !== null);
                      return (
                        <button
                          key={block.id}
                          type="button"
                          disabled={busy}
                          aria-pressed={selected}
                          onClick={() => toggleBlock(block.id)}
                          className={cn(
                            "inline-flex h-[30px] items-center gap-1 rounded-lg px-2.5 text-[13px] font-medium transition-colors",
                            selected
                              ? "bg-primary/15 text-primary"
                              : "bg-muted text-muted-foreground hover:text-foreground",
                            isDisabledBlock && !selected && "opacity-60",
                          )}
                        >
                          <span>{translateBlockTitle(block, zh)}</span>
                          {isDisabledBlock ? (
                            <span className="text-[11px] opacity-80">
                              ({tWork(zh, "common.disabled")})
                            </span>
                          ) : null}
                        </button>
                      );
                    })}
                  </div>

                  {isEmptyBlockSelection ? (
                    <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-destructive/10 px-3 py-2 text-xs text-destructive">
                      <span>{tWork(zh, "materials.noBlocksSelected")}</span>
                      <div className="flex items-center gap-2">
                        <button
                          type="button"
                          onClick={selectAllEnabledBlocks}
                          className="font-medium underline"
                        >
                          {tWork(zh, "materials.selectAllEnabled")}
                        </button>
                        {canRemove ? (
                          <button
                            type="button"
                            onClick={onRemove}
                            className="font-medium underline"
                          >
                            {tWork(zh, "common.remove")}
                          </button>
                        ) : null}
                      </div>
                    </div>
                  ) : null}
                </div>
              ) : null}

              {/* Version / Candidate row (all versions & candidates, no 8-item cap) */}
              <div className="flex min-h-[40px] flex-wrap items-center justify-between gap-2 border-t border-border/70 pt-2 text-[13px]">
                <span className="text-foreground">{tWork(zh, "materials.versionLabel")}</span>
                <select
                  aria-label={tWork(zh, "materials.versionLabel")}
                  value={versionSelectValue}
                  disabled={busy}
                  onChange={(e) => handleVersionPick(e.target.value)}
                  className="h-8 max-w-[240px] rounded-md border border-input bg-background px-2 text-xs text-foreground"
                >
                  <option value="current">{tWork(zh, "materials.versionCurrent")}</option>
                  {versions.map((ver) => (
                    <option key={ver.id} value={`v:${ver.id}`}>
                      {`v${ver.versionNumber}`}
                      {ver.name ? ` · ${ver.name}` : ""}
                      {ver.isFinalized ? ` (${tWork(zh, "materials.finalizedTag")})` : ""}
                    </option>
                  ))}
                  {candidates.map((cand, idx) => (
                    <option key={cand.id} value={`c:${cand.id}`}>
                      {tWork(zh, "materials.candidateLabel", { n: idx + 1 })}
                    </option>
                  ))}
                </select>
              </div>
              {versionsQuery.isError || candidatesQuery.isError ? (
                <QueryErrorNotice
                  zh={zh}
                  hasCachedData={versions.length > 0 || candidates.length > 0}
                  onRetry={() => {
                    if (versionsQuery.isError) void versionsQuery.refetch();
                    if (candidatesQuery.isError) void candidatesQuery.refetch();
                  }}
                />
              ) : null}

              {/* Material & extraction job selectors (Extract find_evidence & Blend) */}
              {showMaterialRef && materials.length > 0 ? (
                <div className="flex min-h-[40px] flex-wrap items-center justify-between gap-2 border-t border-border/70 pt-2 text-[13px]">
                  <span className="text-foreground">{tWork(zh, "materials.materialLabel")}</span>
                  <select
                    aria-label={tWork(zh, "materials.materialLabel")}
                    value={source.materialId ?? ""}
                    disabled={busy}
                    onChange={(e) =>
                      onUpdateSource(rebuildSource({ materialId: e.target.value || null }))
                    }
                    className="h-8 max-w-[240px] rounded-md border border-input bg-background px-2 text-xs text-foreground"
                  >
                    <option value="">{tWork(zh, "materials.materialAll")}</option>
                    {materials.map((mat) => (
                      <option key={mat.id} value={mat.id}>
                        {mat.title || mat.fileName} (
                        {tWork(zh, "materials.charCount", {
                          count: mat.charLength.toLocaleString(),
                        })}
                        )
                      </option>
                    ))}
                  </select>
                </div>
              ) : null}
              {showMaterialRef && materialsQuery.isError ? (
                <QueryErrorNotice
                  zh={zh}
                  hasCachedData={materials.length > 0}
                  onRetry={() => void materialsQuery.refetch()}
                />
              ) : null}

              {showJobPicker && jobOptions.length > 0 ? (
                <div className="flex min-h-[40px] flex-wrap items-center justify-between gap-2 border-t border-border/70 pt-2 text-[13px]">
                  <span className="text-foreground">{tWork(zh, "materials.jobLabel")}</span>
                  <select
                    aria-label={tWork(zh, "materials.jobLabel")}
                    value={source.jobId ?? ""}
                    disabled={busy}
                    onChange={(e) =>
                      onUpdateSource(rebuildSource({ jobId: e.target.value || null }))
                    }
                    className="h-8 max-w-[240px] rounded-md border border-input bg-background px-2 text-xs text-foreground"
                  >
                    <option value="">{tWork(zh, "materials.jobAuto")}</option>
                    {jobOptions.map((opt) => (
                      <option key={opt.jobId} value={opt.jobId}>
                        {opt.label}
                      </option>
                    ))}
                  </select>
                </div>
              ) : null}

              {/* Verbatim locks & span ranges (collapsed by default behind clean row matching app.js sheets.src) */}
              {blocks.length > 0 ? (
                <div className="border-t border-border/70 pt-2">
                  <button
                    type="button"
                    aria-expanded={locksOpen}
                    onClick={() => setLocksOpen((v) => !v)}
                    className="flex min-h-[36px] w-full items-center justify-between gap-2 text-[13px]"
                  >
                    <span className="text-foreground">
                      {tWork(zh, "materials.locksRowLabel")}
                    </span>
                    <span className="flex items-center gap-1 text-muted-foreground">
                      <span>
                        {sourceMarks.length + ranges.length > 0
                          ? tWork(zh, "materials.locksCount", {
                              count: sourceMarks.length + ranges.length,
                            })
                          : tWork(zh, "materials.locksNone")}
                      </span>
                      {locksOpen ? (
                        <ChevronUp className="size-3.5" />
                      ) : (
                        <ChevronRight className="size-3.5" />
                      )}
                    </span>
                  </button>

                  {locksOpen ? (
                    <div className="mt-2 space-y-2">
                      {blocks.map((block) => {
                        const isInspecting = activeBlockId === block.id;
                        const blockMarks = marks
                          .map((mark, idx) => ({ mark, idx }))
                          .filter(({ mark }) => mark.blockId === block.id);
                        const blockRanges = ranges
                          .map((span, idx) => ({ span, idx }))
                          .filter(({ span }) => span.blockId === block.id);
                        const wholeLocked = blockMarks.some(
                          ({ mark }) =>
                            mark.kind === "lock" &&
                            mark.start === 0 &&
                            mark.end >= block.content.length &&
                            block.content.length > 0,
                        );

                        return (
                          <div
                            key={block.id}
                            className="space-y-1.5 border-t border-border/50 pt-2 first:border-t-0 first:pt-0 text-xs"
                          >
                            <div className="flex flex-wrap items-center justify-between gap-2">
                              <span className="font-medium text-foreground">
                                {translateBlockTitle(block, zh)}
                                {wholeLocked ? (
                                  <span className="ml-1.5 text-[11px] font-normal text-primary">
                                    · {tWork(zh, "materials.lockWholeBlock")}
                                  </span>
                                ) : null}
                              </span>
                              <div className="flex items-center gap-1">
                                {markKinds.includes("lock") && block.content.trim() ? (
                                  <Button
                                    type="button"
                                    variant="ghost"
                                    size="sm"
                                    disabled={busy}
                                    onClick={() => {
                                      if (wholeLocked) {
                                        const match = blockMarks.find(
                                          ({ mark }) =>
                                            mark.kind === "lock" &&
                                            mark.start === 0 &&
                                            mark.end >= block.content.length,
                                        );
                                        if (match) onRemoveMark(match.idx);
                                      } else {
                                        onAddMark(
                                          makeForgeSpan({
                                            blockId: block.id,
                                            start: 0,
                                            end: block.content.length,
                                            quote: block.content,
                                            kind: "lock",
                                            comment: displayName,
                                          }),
                                        );
                                      }
                                    }}
                                    className="h-7 px-2 text-[11px]"
                                  >
                                    <Lock className="size-3" />
                                    {wholeLocked
                                      ? tWork(zh, "materials.unlockWholeBlock")
                                      : tWork(zh, "materials.lockWholeBlock")}
                                  </Button>
                                ) : null}
                                <Button
                                  type="button"
                                  variant="ghost"
                                  size="sm"
                                  onClick={() => {
                                    setActiveBlockId(isInspecting ? null : block.id);
                                    setPendingSelection(null);
                                  }}
                                  className="h-7 px-2 text-[11px]"
                                >
                                  <Scissors className="size-3" />
                                  {isInspecting
                                    ? tWork(zh, "materials.hideText")
                                    : tWork(zh, "materials.selectSpan")}
                                </Button>
                              </div>
                            </div>

                            {isInspecting ? (
                              <div className="space-y-2 pt-1">
                                <p className="text-[11px] text-muted-foreground">
                                  {tWork(zh, "materials.spanHint")}
                                </p>
                                <Textarea
                                  readOnly
                                  rows={Math.min(
                                    8,
                                    Math.max(3, Math.ceil(block.content.length / 48)),
                                  )}
                                  value={block.content}
                                  onSelect={(e) => {
                                    const el = e.currentTarget;
                                    const rawStart = el.selectionStart ?? 0;
                                    const rawEnd = el.selectionEnd ?? rawStart;
                                    const start = snapUtf16Offset(block.content, rawStart, false);
                                    const end = snapUtf16Offset(block.content, rawEnd, true);
                                    if (end > start) {
                                      setPendingSelection({
                                        blockId: block.id,
                                        start,
                                        end,
                                        quote: block.content.slice(start, end),
                                      });
                                    }
                                  }}
                                  className="bg-muted/40 font-serif text-sm leading-relaxed select-text"
                                />

                                {pendingSelection && pendingSelection.blockId === block.id ? (
                                  <div className="space-y-2 rounded-lg bg-primary/[0.08] p-2.5">
                                    <div className="line-clamp-3 font-serif text-xs text-foreground">
                                      “{pendingSelection.quote}”
                                    </div>
                                    {markKinds.includes("comment") ? (
                                      <Input
                                        value={markComment}
                                        onChange={(e) => setMarkComment(e.target.value)}
                                        placeholder={tWork(zh, "feedback.commentPlaceholder")}
                                        className="h-8 text-xs"
                                      />
                                    ) : null}
                                    <div className="flex flex-wrap items-center gap-1.5">
                                      <Button
                                        type="button"
                                        size="sm"
                                        variant="outline"
                                        disabled={busy}
                                        className="h-7 px-2 text-xs"
                                        onClick={() => {
                                          onUpdateSource(
                                            rebuildSource({
                                              ranges: [
                                                ...ranges,
                                                makeForgeSpan({
                                                  blockId: block.id,
                                                  start: pendingSelection.start,
                                                  end: pendingSelection.end,
                                                  quote: pendingSelection.quote,
                                                  kind: "keep",
                                                }),
                                              ],
                                            }),
                                          );
                                          setPendingSelection(null);
                                        }}
                                      >
                                        {tWork(zh, "materials.onlySendSpan")}
                                      </Button>
                                      {markKinds.map((mk) => (
                                        <Button
                                          key={mk}
                                          type="button"
                                          size="sm"
                                          variant="secondary"
                                          disabled={busy}
                                          className="h-7 px-2 text-xs"
                                          onClick={() => {
                                            onAddMark(
                                              makeForgeSpan({
                                                blockId: block.id,
                                                start: pendingSelection.start,
                                                end: pendingSelection.end,
                                                quote: pendingSelection.quote,
                                                kind: mk,
                                                comment: markComment.trim(),
                                              }),
                                            );
                                            setPendingSelection(null);
                                            setMarkComment("");
                                          }}
                                        >
                                          {markKindLabel(mk, zh)}
                                        </Button>
                                      ))}
                                      <Button
                                        type="button"
                                        size="sm"
                                        variant="ghost"
                                        className="h-7 px-2 text-xs"
                                        onClick={() => setPendingSelection(null)}
                                      >
                                        {tWork(zh, "common.cancel")}
                                      </Button>
                                    </div>
                                  </div>
                                ) : null}
                              </div>
                            ) : null}

                            {blockRanges.length > 0 ? (
                              <div className="flex flex-wrap gap-1.5 pt-0.5">
                                {blockRanges.map(({ span, idx }) => (
                                  <span
                                    key={`${span.start}-${span.end}-${idx}`}
                                    className="inline-flex max-w-full items-center gap-1 rounded-md bg-muted px-2 py-0.5 text-[11px] text-foreground"
                                  >
                                    <span className="max-w-[220px] truncate">{span.quote}</span>
                                    <button
                                      type="button"
                                      disabled={busy}
                                      aria-label={tWork(zh, "materials.removeSpan")}
                                      onClick={() =>
                                        onUpdateSource(
                                          rebuildSource({
                                            ranges: ranges.filter((_, i) => i !== idx),
                                          }),
                                        )
                                      }
                                      className="rounded p-0.5 text-muted-foreground hover:text-foreground"
                                    >
                                      <X className="size-3" />
                                    </button>
                                  </span>
                                ))}
                              </div>
                            ) : null}

                            {blockMarks.length > 0 ? (
                              <div className="flex flex-wrap gap-1.5 pt-0.5">
                                {blockMarks.map(({ mark, idx }) => (
                                  <span
                                    key={`${mark.kind}-${mark.start}-${mark.end}-${idx}`}
                                    className="inline-flex max-w-full items-center gap-1 rounded-md bg-primary/10 px-2 py-0.5 text-[11px] text-foreground"
                                  >
                                    <span className="font-medium text-primary">
                                      {markKindLabel(mark.kind ?? "lock", zh)}
                                    </span>
                                    <span className="max-w-[200px] truncate">
                                      {mark.quote.slice(0, 50)}
                                      {mark.quote.length > 50 ? "…" : ""}
                                    </span>
                                    <button
                                      type="button"
                                      disabled={busy}
                                      aria-label={tWork(zh, "materials.removeMark")}
                                      onClick={() => onRemoveMark(idx)}
                                      className="rounded p-0.5 text-muted-foreground hover:text-foreground"
                                    >
                                      <X className="size-3" />
                                    </button>
                                  </span>
                                ))}
                              </div>
                            ) : null}
                          </div>
                        );
                      })}
                    </div>
                  ) : null}
                </div>
              ) : null}
            </>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}

// ---- Non-Style Source Row (prose / prompt / text) ----

function TextSourceRow({
  source,
  index,
  isFirstRow,
  canMoveUp,
  canMoveDown,
  canRemove,
  busy,
  zh,
  onUpdateSource,
  onRemove,
  onMove,
}: {
  source: ForgeSource;
  index: number;
  isFirstRow: boolean;
  canMoveUp: boolean;
  canMoveDown: boolean;
  canRemove: boolean;
  busy: boolean;
  zh: boolean;
  onUpdateSource: (next: ForgeSource) => void;
  onRemove: () => void;
  onMove: (delta: -1 | 1) => void;
}) {
  const kind = (source.kind ?? "prose") as NonStyleSourceKind;
  const [expanded, setExpanded] = React.useState(!(source.text ?? "").trim());
  const kindLabel =
    kind === "prose"
      ? tWork(zh, "materials.addProseTitle")
      : kind === "prompt"
        ? tWork(zh, "materials.addPromptTitle")
        : tWork(zh, "materials.addTextTitle");

  const title = source.name?.trim() || `${kindLabel} ${index + 1}`;
  const charCount = (source.text ?? "").length;

  return (
    <div className={cn(!isFirstRow && "border-t border-border/80")}>
      <div className="flex min-h-[42px] items-center gap-2 py-1.5 text-sm">
        <button
          type="button"
          onClick={() => setExpanded((v) => !v)}
          className="flex min-w-0 flex-1 items-center gap-2 text-left"
        >
          <span className="truncate font-semibold text-foreground">{title}</span>
          <span className="shrink-0 text-xs text-muted-foreground">{kindLabel}</span>
          <span className="ml-auto shrink-0 text-[13px] text-muted-foreground">
            {tWork(zh, "materials.charCount", { count: charCount.toLocaleString() })}
          </span>
          {expanded ? (
            <ChevronUp className="size-4 shrink-0 text-muted-foreground" />
          ) : (
            <ChevronRight className="size-4 shrink-0 text-muted-foreground" />
          )}
        </button>

        {canRemove ? (
          <button
            type="button"
            disabled={busy}
            aria-label={tWork(zh, "common.remove")}
            onClick={onRemove}
            className="inline-flex size-7 shrink-0 items-center justify-center rounded-md text-muted-foreground hover:bg-muted hover:text-destructive disabled:opacity-50"
          >
            <Trash2 className="size-3.5" />
          </button>
        ) : null}
      </div>

      {expanded ? (
        <div className="space-y-2 pb-3 pt-1">
          <div className="flex items-center gap-2">
            <Input
              value={source.name ?? ""}
              disabled={busy}
              onChange={(e) =>
                onUpdateSource(
                  makeForgeSource({
                    kind,
                    name: e.target.value,
                    text: source.text ?? "",
                    materialId: source.materialId ?? null,
                    stepId: source.stepId ?? null,
                    ranges: source.ranges ?? [],
                  }),
                )
              }
              placeholder={tWork(zh, "materials.sourceNamePlaceholder")}
              className="h-8 flex-1 text-xs"
            />
            {canMoveUp ? (
              <Button
                type="button"
                variant="ghost"
                size="icon"
                disabled={busy}
                aria-label={tWork(zh, "materials.moveUp")}
                onClick={() => onMove(-1)}
                className="size-8"
              >
                <ArrowUp className="size-3.5" />
              </Button>
            ) : null}
            {canMoveDown ? (
              <Button
                type="button"
                variant="ghost"
                size="icon"
                disabled={busy}
                aria-label={tWork(zh, "materials.moveDown")}
                onClick={() => onMove(1)}
                className="size-8"
              >
                <ArrowDown className="size-3.5" />
              </Button>
            ) : null}
          </div>

          <Textarea
            rows={4}
            disabled={busy}
            value={source.text ?? ""}
            onChange={(e) =>
              onUpdateSource(
                makeForgeSource({
                  kind,
                  name: source.name ?? "",
                  text: e.target.value,
                  materialId: source.materialId ?? null,
                  stepId: source.stepId ?? null,
                  ranges: source.ranges ?? [],
                }),
              )
            }
            placeholder={
              kind === "prose"
                ? tWork(zh, "materials.prosePlaceholder")
                : kind === "prompt"
                  ? tWork(zh, "materials.promptPlaceholder")
                  : tWork(zh, "materials.textPlaceholder")
            }
            className="bg-muted/50 font-serif text-[15px] leading-relaxed"
          />
        </div>
      ) : null}
    </div>
  );
}

// ---- Main SourceMaterialsPanel ----

export function SourceMaterialsPanel({
  mode,
  draft,
  styles,
  busy,
  zh,
  markKinds = ["lock"],
  allowNonStyleKinds = [],
  showPrimaryBadge = false,
  showMaterialRef = false,
  showJobPicker = false,
  showTemplatePicker = false,
  title,
  addLabel,
  sourceNote,
  onChange,
  ui,
}: {
  mode: "single" | "multi";
  draft: ForgeDraft;
  styles: readonly DistillStyleSummary[];
  busy: boolean;
  zh: boolean;
  markKinds?: readonly MarkKind[];
  allowNonStyleKinds?: readonly NonStyleSourceKind[];
  showPrimaryBadge?: boolean;
  showMaterialRef?: boolean;
  showJobPicker?: boolean;
  showTemplatePicker?: boolean;
  title?: string;
  addLabel?: string;
  sourceNote?: string;
  onChange: (next: ForgeDraft) => void;
  ui: ForgeWorkBindings;
}) {
  const containerRef = React.useRef<HTMLDivElement | null>(null);
  const [addMenuOpen, setAddMenuOpen] = React.useState(false);
  const [stylePickerOpen, setStylePickerOpen] = React.useState(false);
  const [forceExpandSignal, setForceExpandSignal] = React.useState(0);

  const inputWork = ui.workFor(null);
  const emptySourceIndexes = inputWork.emptySourceIndexes;

  const missingHighlighted = useMissingTarget(ui, "sources", containerRef, () => {
    if (mode === "multi" && draft.sources.length === 0) {
      setAddMenuOpen(true);
      setStylePickerOpen(true);
    } else {
      setForceExpandSignal((n) => n + 1);
    }
  });

  const templatesQuery = useQuery({
    queryKey: ["distill", "forge-templates"],
    queryFn: ({ signal }) => distillApi.listTemplates({ signal }),
    enabled: showTemplatePicker,
    retry: false,
    staleTime: 60_000,
  });
  const templates: DistillTemplate[] = templatesQuery.data ?? [];

  const sources = draft.sources;
  const marks = draft.marks;

  const updateEmptyIndexes = (transform: (current: number[]) => number[]) => {
    ui.updateWork(null, (w) => ({
      ...w,
      emptySourceIndexes: Array.from(new Set(transform(w.emptySourceIndexes))).sort(
        (a, b) => a - b,
      ),
    }));
  };

  const setEmptyForIndex = (idx: number, empty: boolean) => {
    updateEmptyIndexes((curr) =>
      empty ? [...curr, idx] : curr.filter((item) => item !== idx),
    );
  };

  const updateSourceAt = (
    idx: number,
    nextSource: ForgeSource,
    primarySwitched?: boolean,
    prevBlockIds?: string[],
  ) => {
    const nextSources = sources.slice();
    if (nextSources.length === 0) {
      nextSources.push(nextSource);
    } else {
      nextSources[idx] = nextSource;
    }

    if (primarySwitched && showPrimaryBadge) {
      // actively changing primary clears old primary-only locks & prior blend decisions.
      const prevSet = new Set(prevBlockIds ?? []);
      const keptMarks = marks.filter(
        (m) => m.blockId === "prose" || (prevSet.size > 0 && !prevSet.has(m.blockId)),
      );
      onChange({
        ...draft,
        sources: nextSources,
        marks: keptMarks,
        choices: [],
      });
      return;
    }

    onChange({ ...draft, sources: nextSources });
  };

  const removeSourceAt = (idx: number) => {
    updateEmptyIndexes((curr) =>
      curr
        .filter((i) => i !== idx)
        .map((i) => (i > idx ? i - 1 : i)),
    );
    onChange({ ...draft, sources: sources.filter((_, i) => i !== idx) });
  };

  const moveSource = (idx: number, delta: -1 | 1) => {
    const target = idx + delta;
    if (target < 0 || target >= sources.length) return;
    const nextSources = sources.slice();
    const [moved] = nextSources.splice(idx, 1);
    nextSources.splice(target, 0, moved);
    updateEmptyIndexes((curr) =>
      curr.map((i) => (i === idx ? target : i === target ? idx : i)),
    );
    onChange({ ...draft, sources: nextSources });
  };

  const makePrimaryAt = (idx: number) => {
    if (idx <= 0 || idx >= sources.length) return;
    const nextSources = sources.slice();
    const [picked] = nextSources.splice(idx, 1);
    nextSources.unshift(picked);
    updateEmptyIndexes((curr) =>
      curr.map((i) => (i === idx ? 0 : i < idx ? i + 1 : i)),
    );
    // switching primary clears old blend decisions & old non-prose locks tied to previous primary.
    const nextMarks = showPrimaryBadge
      ? marks.filter((m) => m.blockId === "prose")
      : marks;
    const nextChoices = showPrimaryBadge ? [] : draft.choices;
    onChange({
      ...draft,
      sources: nextSources,
      marks: nextMarks,
      choices: nextChoices,
    });
  };

  // first style added into a primary-required blend without a primary style goes to index 0!
  const addSpecificStyle = (summary: DistillStyleSummary) => {
    const nextSource = makeForgeSource({
      kind: "style",
      styleId: summary.id,
      revision: summary.revision ?? 0,
      name: summary.name ?? "",
      blockIds: null,
      ranges: [],
    });
    if (mode === "single") {
      setEmptyForIndex(0, false);
      onChange({ ...draft, sources: [nextSource] });
      setAddMenuOpen(false);
      setStylePickerOpen(false);
      return;
    }

    const firstIsValidStyle =
      sources.length > 0 &&
      (sources[0].kind ?? "style") === "style" &&
      Boolean(sources[0].styleId?.trim());
    if (showPrimaryBadge && !firstIsValidStyle) {
      updateEmptyIndexes((curr) => curr.map((i) => i + 1));
      onChange({ ...draft, sources: [nextSource, ...sources] });
    } else {
      onChange({ ...draft, sources: [...sources, nextSource] });
    }
  };

  const addTextSource = (kind: NonStyleSourceKind) => {
    const nextSource = makeForgeSource({
      kind,
      name: "",
      text: "",
      ranges: [],
    });
    onChange({ ...draft, sources: [...sources, nextSource] });
    setAddMenuOpen(false);
    setStylePickerOpen(false);
  };

  const handleAddMark = (mark: ForgeSpan) => {
    onChange({ ...draft, marks: [...marks, mark] });
  };

  const handleRemoveMark = (markIdx: number) => {
    onChange({ ...draft, marks: marks.filter((_, i) => i !== markIdx) });
  };

  const displaySources =
    mode === "single"
      ? sources.length > 0
        ? [sources[0]]
        : [makeForgeSource({ kind: "style", styleId: "", revision: 0, name: "", blockIds: null })]
      : sources;

  const extraSingleSources = mode === "single" && sources.length > 1 ? sources.slice(1) : [];

  const firstSourceMissingPrimary =
    showPrimaryBadge &&
    sources.length > 0 &&
    ((sources[0].kind ?? "style") !== "style" || !sources[0].styleId?.trim());

  const headerTitle =
    title ??
    (mode === "single"
      ? tWork(zh, "materials.titleSingle")
      : tWork(zh, "materials.titleMulti"));

  return (
    <div
      ref={containerRef}
      className={cn(
        "space-y-2 rounded-lg transition-colors",
        missingHighlighted && "bg-primary/[0.06] ring-1 ring-primary/40 px-2 py-1.5 -mx-2",
      )}
    >
      {mode === "multi" || title ? (
        <SectionHeader
          title={headerTitle}
          action={
            mode === "multi" ? (
              <button
                type="button"
                disabled={busy}
                onClick={() => {
                  setAddMenuOpen((v) => !v);
                  if (addMenuOpen) setStylePickerOpen(false);
                }}
                className="text-[13px] font-medium text-primary hover:underline disabled:opacity-50"
              >
                {addLabel ?? tWork(zh, "materials.addButton")}
              </button>
            ) : null
          }
        />
      ) : null}

      {/* Single unified "加材料" inline sheet/panel */}
      {mode === "multi" && addMenuOpen ? (
        <div className="space-y-1 rounded-lg bg-muted/40 px-3 py-2 text-sm">
          <button
            type="button"
            disabled={busy || styles.length === 0}
            onClick={() => setStylePickerOpen((v) => !v)}
            className="flex min-h-[42px] w-full items-center justify-between gap-2 text-left disabled:opacity-50"
          >
            <span className="font-semibold text-foreground">
              {tWork(zh, "materials.addStyleTitle")}
            </span>
            <span className="text-xs text-muted-foreground">
              {styles.length === 0
                ? tWork(zh, "materials.noStylesAvailable")
                : tWork(zh, "materials.addStyleDesc")}
            </span>
          </button>

          {stylePickerOpen && styles.length > 0 ? (
            <div className="flex flex-wrap gap-1.5 pb-2">
              {styles.map((item) => {
                const alreadyAdded = sources.some(
                  (s) => (s.kind ?? "style") === "style" && s.styleId === item.id,
                );
                return (
                  <button
                    key={item.id}
                    type="button"
                    disabled={busy}
                    onClick={() => addSpecificStyle(item)}
                    className={cn(
                      "inline-flex h-[30px] items-center gap-1 rounded-lg px-2.5 text-xs font-medium transition-colors",
                      alreadyAdded
                        ? "bg-primary/15 text-primary"
                        : "bg-background text-foreground hover:bg-accent",
                    )}
                  >
                    <Plus className="size-3" />
                    <span>{item.name}</span>
                  </button>
                );
              })}
            </div>
          ) : null}

          {allowNonStyleKinds.includes("prose") ? (
            <button
              type="button"
              disabled={busy}
              onClick={() => addTextSource("prose")}
              className="flex min-h-[42px] w-full items-center justify-between gap-2 border-t border-border/70 text-left disabled:opacity-50"
            >
              <span className="font-semibold text-foreground">
                {tWork(zh, "materials.addProseTitle")}
              </span>
              <span className="text-xs text-muted-foreground">
                {tWork(zh, "materials.addProseDesc")}
              </span>
            </button>
          ) : null}

          {allowNonStyleKinds.includes("prose") ? (
            <div className="flex min-h-[42px] items-center justify-between gap-2 border-t border-border/70 py-1">
              <div className="min-w-0">
                <span className="font-semibold text-foreground">
                  {tWork(zh, "materials.addBookTitle")}
                </span>
                <span className="ml-2 text-xs text-muted-foreground">
                  {tWork(zh, "materials.addBookDesc")}
                </span>
              </div>
              <ForgeBookPicker
                zh={zh}
                onPicked={(pickedSource) => {
                  onChange({ ...draft, sources: [...sources, pickedSource] });
                  setAddMenuOpen(false);
                }}
              />
            </div>
          ) : null}

          {allowNonStyleKinds.includes("prompt") ? (
            <button
              type="button"
              disabled={busy}
              onClick={() => addTextSource("prompt")}
              className="flex min-h-[42px] w-full items-center justify-between gap-2 border-t border-border/70 text-left disabled:opacity-50"
            >
              <span className="font-semibold text-foreground">
                {tWork(zh, "materials.addPromptTitle")}
              </span>
              <span className="text-xs text-muted-foreground">
                {tWork(zh, "materials.addPromptDesc")}
              </span>
            </button>
          ) : null}

          {allowNonStyleKinds.includes("text") ? (
            <button
              type="button"
              disabled={busy}
              onClick={() => addTextSource("text")}
              className="flex min-h-[42px] w-full items-center justify-between gap-2 border-t border-border/70 text-left disabled:opacity-50"
            >
              <span className="font-semibold text-foreground">
                {tWork(zh, "materials.addTextTitle")}
              </span>
              <span className="text-xs text-muted-foreground">
                {tWork(zh, "materials.addTextDesc")}
              </span>
            </button>
          ) : null}
        </div>
      ) : null}

      {firstSourceMissingPrimary ? (
        <p className="text-xs text-destructive">{tWork(zh, "materials.needPrimaryHint")}</p>
      ) : null}

      {mode === "multi" && sources.length === 0 ? (
        <p className="py-2 text-xs text-muted-foreground">
          {tWork(zh, "materials.emptyMulti")}
        </p>
      ) : (
        <div>
          {displaySources.map((src, idx) => {
            const isStyle = (src.kind ?? "style") === "style";
            if (isStyle) {
              const isPrimarySlot =
                showPrimaryBadge && idx === 0 && Boolean(src.styleId?.trim());
              return (
                <StyleSourceRow
                  key={`src-${idx}-${src.styleId ?? ""}`}
                  source={src}
                  index={idx}
                  isFirstRow={idx === 0}
                  isPrimary={isPrimarySlot}
                  isEmptyBlockSelection={emptySourceIndexes.includes(idx)}
                  canMoveUp={mode === "multi" && idx > 0}
                  canMoveDown={mode === "multi" && idx < sources.length - 1}
                  canRemove={mode === "multi"}
                  styles={styles}
                  marks={marks}
                  markKinds={markKinds}
                  showMaterialRef={showMaterialRef}
                  showJobPicker={showJobPicker}
                  sourceNote={idx === 0 ? sourceNote : undefined}
                  defaultExpanded={mode === "single" && !src.styleId?.trim()}
                  forceExpandSignal={forceExpandSignal}
                  busy={busy}
                  zh={zh}
                  onUpdateSource={(next, switched, prevBlockIds) =>
                    updateSourceAt(idx, next, switched, prevBlockIds)
                  }
                  onSetEmptySelection={(empty) => setEmptyForIndex(idx, empty)}
                  onRemove={() => removeSourceAt(idx)}
                  onMove={(delta) => moveSource(idx, delta)}
                  onMakePrimary={
                    showPrimaryBadge && mode === "multi" && idx > 0
                      ? () => makePrimaryAt(idx)
                      : undefined
                  }
                  onAddMark={handleAddMark}
                  onRemoveMark={handleRemoveMark}
                />
              );
            }
            return (
              <TextSourceRow
                key={`txt-${idx}-${src.kind ?? "prose"}`}
                source={src}
                index={idx}
                isFirstRow={idx === 0}
                canMoveUp={mode === "multi" && idx > 0}
                canMoveDown={mode === "multi" && idx < sources.length - 1}
                canRemove={mode === "multi" || sources.length > 1}
                busy={busy}
                zh={zh}
                onUpdateSource={(next) => updateSourceAt(idx, next)}
                onRemove={() => removeSourceAt(idx)}
                onMove={(delta) => moveSource(idx, delta)}
              />
            );
          })}
        </div>
      )}

      {/* Show unused extra materials on old multi-source single-parent records without deleting them */}
      {extraSingleSources.length > 0 ? (
        <div className="space-y-1 rounded-lg bg-muted/40 px-3 py-2 text-xs text-muted-foreground">
          <p>
            {tWork(zh, "materials.singleExtraNotice", { count: extraSingleSources.length })}
          </p>
          <div className="flex flex-wrap gap-2">
            {extraSingleSources.map((extra, offset) => {
              const realIdx = offset + 1;
              return (
                <span key={realIdx} className="inline-flex items-center gap-1.5 text-foreground">
                  <span>{sourceDisplayName(extra, styles, realIdx, zh)}</span>
                  {(extra.kind ?? "style") === "style" && extra.styleId ? (
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() => makePrimaryAt(realIdx)}
                      className="font-medium text-primary hover:underline"
                    >
                      {tWork(zh, "materials.switchToParent")}
                    </button>
                  ) : null}
                </span>
              );
            })}
          </div>
        </div>
      ) : null}

      {/* Compact template row matching app.js */}
      {showTemplatePicker && templates.length > 0 ? (
        <div className="flex min-h-[42px] items-center justify-between gap-2 border-t border-border/80 text-sm">
          <span className="text-foreground">{tWork(zh, "common.formatRowLabel")}</span>
          <select
            aria-label={tWork(zh, "common.formatRowLabel")}
            value={draft.templateId ?? ""}
            disabled={busy}
            onChange={(e) => {
              const val = e.target.value;
              const next: ForgeDraft = { ...draft };
              if (val) next.templateId = val;
              else delete next.templateId;
              onChange(next);
            }}
            className="h-8 max-w-[220px] rounded-md border border-input bg-background px-2 text-xs text-foreground"
          >
            <option value="">{tWork(zh, "common.defaultTemplate")}</option>
            {templates.map((tpl) => (
              <option key={tpl.id} value={tpl.id}>
                {tpl.name}
              </option>
            ))}
          </select>
        </div>
      ) : null}
      {showTemplatePicker && templatesQuery.isError ? (
        <QueryErrorNotice
          zh={zh}
          hasCachedData={templates.length > 0}
          onRetry={() => void templatesQuery.refetch()}
        />
      ) : null}
    </div>
  );
}

// ---- Reusable Task Bank + Writing Identity Panel ----

export function TaskBankPanel({
  draft,
  styleId,
  selectedTaskIds,
  onSelectedTaskIdsChange,
  busy,
  zh,
  title,
  showIdentityPicker = true,
  onChange,
  ui,
}: {
  draft: ForgeDraft;
  styleId?: string | null;
  selectedTaskIds: ReadonlySet<string>;
  onSelectedTaskIdsChange: (next: Set<string>) => void;
  busy: boolean;
  zh: boolean;
  title?: string;
  showIdentityPicker?: boolean;
  onChange: (next: ForgeDraft) => void;
  ui: ForgeWorkBindings;
}) {
  const panelRef = React.useRef<HTMLDivElement | null>(null);
  const [libraryOpen, setLibraryOpen] = React.useState(false);
  const [identityOpen, setIdentityOpen] = React.useState(false);
  const [editingTaskId, setEditingTaskId] = React.useState<string | null>(null);
  const [savingTaskId, setSavingTaskId] = React.useState<string | null>(null);

  // Safe Zustand selector: fallback outside selector!
  const settings = useSettingsStore((state) => state.settings);
  const assistants = settings?.assistants ?? NO_ASSISTANTS;

  const missingHighlighted = useMissingTarget(ui, "tasks", panelRef, () => {
    if (draft.tasks.length === 0) setLibraryOpen(true);
  });

  const publicTasksQuery = useQuery({
    queryKey: ["distill", "forge-public-tasks"],
    queryFn: () => forgeApi.publicTasks(),
    retry: false,
    staleTime: 60_000,
  });

  const styleLibraryQuery = useQuery({
    queryKey: ["distill", "forge-style-tasks", styleId ?? ""],
    queryFn: ({ signal }) => distillTrialApi.getLibrary(styleId ?? "", { signal }),
    enabled: Boolean(styleId),
    retry: false,
    staleTime: 60_000,
  });

  const publicTasks = (publicTasksQuery.data ?? []).filter((t) => !t.deleted);
  const styleTasks = (styleLibraryQuery.data?.tasks ?? []).filter(
    (t) => !t.deleted && Boolean(t.styleId),
  );

  const draftTasks = draft.tasks;

  const identityMode: "temp" | "assistant" = draft.assistantId?.trim() ? "assistant" : "temp";
  const selectedAssistant = assistants.find((a) => a.id === draft.assistantId);
  const identitySummary =
    identityMode === "assistant"
      ? selectedAssistant?.name?.trim() || tWork(zh, "tasks.pickAssistant")
      : (draft.identity ?? "").trim() && draft.identity !== DEFAULT_FORGE_IDENTITY
        ? draft.identity.trim().slice(0, 18) + (draft.identity.trim().length > 18 ? "…" : "")
        : tWork(zh, "tasks.identityDefault");

  const addTaskSnapshot = (sourceTask: DistillTrialTask) => {
    const exists = draftTasks.some((t) => t.id === sourceTask.id);
    const snapshot: DistillTrialTask = {
      ...sourceTask,
      id: exists ? createId() : sourceTask.id || createId(),
    };
    const nextTasks = [...draftTasks, snapshot];
    onChange({ ...draft, tasks: nextTasks });
    const nextSel = new Set(selectedTaskIds);
    nextSel.add(snapshot.id);
    onSelectedTaskIdsChange(nextSel);
  };

  const addBlankTask = () => {
    const id = createId();
    const blank: DistillTrialTask = {
      id,
      styleId: styleId ?? null,
      title: tWork(zh, "tasks.newTaskDefaultTitle", { n: draftTasks.length + 1 }),
      mode: "free",
      prompt: "",
      material: "",
      focus: "",
      revision: 0,
      deleted: false,
      builtIn: false,
    };
    onChange({ ...draft, tasks: [...draftTasks, blank] });
    const nextSel = new Set(selectedTaskIds);
    nextSel.add(id);
    onSelectedTaskIdsChange(nextSel);
    setEditingTaskId(id);
  };

  const updateTask = (taskId: string, patch: Partial<DistillTrialTask>) => {
    onChange({
      ...draft,
      tasks: draftTasks.map((t) => (t.id === taskId ? { ...t, ...patch } : t)),
    });
  };

  const removeTask = (taskId: string) => {
    onChange({
      ...draft,
      tasks: draftTasks.filter((t) => t.id !== taskId),
    });
    if (selectedTaskIds.has(taskId)) {
      const nextSel = new Set(selectedTaskIds);
      nextSel.delete(taskId);
      onSelectedTaskIdsChange(nextSel);
    }
    if (editingTaskId === taskId) setEditingTaskId(null);
  };

  const saveTaskToLibrary = async (task: DistillTrialTask, scope: "public" | "style") => {
    if (!task.prompt.trim()) {
      toast.error(tWork(zh, "tasks.emptyPromptError"));
      return;
    }
    setSavingTaskId(task.id);
    try {
      const payload: DistillTrialTask = {
        ...task,
        id: task.builtIn ? createId() : task.id,
        styleId: scope === "style" && styleId ? styleId : null,
        builtIn: false,
        deleted: false,
      };
      const saved = await distillTrialApi.saveTask(payload);
      toast.success(
        scope === "style"
          ? tWork(zh, "tasks.savedStyleToast", { title: saved.title })
          : tWork(zh, "tasks.savedPublicToast", { title: saved.title }),
      );
    } catch {
      toast.error(tWork(zh, "tasks.saveFailedToast"));
    } finally {
      setSavingTaskId(null);
    }
  };

  const toggleAll = () => {
    if (selectedTaskIds.size === draftTasks.length && draftTasks.length > 0) {
      onSelectedTaskIdsChange(new Set());
    } else {
      onSelectedTaskIdsChange(new Set(draftTasks.map((t) => t.id)));
    }
  };

  return (
    <div
      ref={panelRef}
      className={cn(
        "space-y-2.5 rounded-lg transition-colors",
        missingHighlighted && "bg-primary/[0.06] ring-1 ring-primary/40 px-2 py-1.5 -mx-2",
      )}
    >
      <SectionHeader
        title={title ?? tWork(zh, "tasks.title")}
        hint={
          draftTasks.length > 0
            ? tWork(zh, "tasks.selectedCount", {
                selected: selectedTaskIds.size,
                total: draftTasks.length,
              })
            : undefined
        }
        action={
          <div className="flex flex-wrap items-center gap-2 text-[13px]">
            {draftTasks.length > 0 ? (
              <button
                type="button"
                onClick={toggleAll}
                className="text-muted-foreground hover:text-foreground"
              >
                {selectedTaskIds.size === draftTasks.length
                  ? tWork(zh, "common.clearAll")
                  : tWork(zh, "common.selectAll")}
              </button>
            ) : null}
            <button
              type="button"
              onClick={() => setLibraryOpen((v) => !v)}
              className="font-medium text-primary hover:underline"
            >
              {tWork(zh, "tasks.fromLibrary")}
            </button>
            <button
              type="button"
              disabled={busy}
              onClick={addBlankTask}
              className="font-medium text-primary hover:underline disabled:opacity-50"
            >
              {tWork(zh, "tasks.newTask")}
            </button>
          </div>
        }
      />

      {/* Writing identity / assistant selector */}
      {showIdentityPicker ? (
        <div className="border-t border-border/70">
          <button
            type="button"
            aria-expanded={identityOpen}
            onClick={() => setIdentityOpen((v) => !v)}
            className="flex min-h-[40px] w-full items-center justify-between gap-2 text-[13px]"
          >
            <span className="text-foreground">{tWork(zh, "tasks.identityRow")}</span>
            <span className="flex items-center gap-1 text-muted-foreground">
              <span className="max-w-[200px] truncate">{identitySummary}</span>
              {identityOpen ? (
                <ChevronUp className="size-3.5" />
              ) : (
                <ChevronDown className="size-3.5" />
              )}
            </span>
          </button>

          {identityOpen ? (
            <div className="space-y-2 pb-2.5 pt-1">
              <SegmentSwitch
                value={identityMode}
                onChange={(nextMode) => {
                  if (nextMode === "assistant") {
                    const fallbackId = draft.assistantId || assistants[0]?.id || "";
                    onChange({ ...draft, assistantId: fallbackId || null });
                  } else {
                    onChange({ ...draft, assistantId: null });
                  }
                }}
                options={[
                  { value: "temp", label: tWork(zh, "tasks.identityTemp") },
                  { value: "assistant", label: tWork(zh, "tasks.identityAssistant") },
                ]}
              />

              {identityMode === "temp" ? (
                <div className="space-y-1.5">
                  <Textarea
                    rows={2}
                    disabled={busy}
                    value={draft.identity ?? ""}
                    onChange={(e) => onChange({ ...draft, identity: e.target.value })}
                    placeholder={tWork(zh, "tasks.identityPlaceholder")}
                    className="bg-muted/50 text-xs leading-relaxed"
                  />
                  {draft.identity !== DEFAULT_FORGE_IDENTITY ? (
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() =>
                        onChange({ ...draft, identity: DEFAULT_FORGE_IDENTITY })
                      }
                      className="text-xs text-primary hover:underline"
                    >
                      {tWork(zh, "tasks.identityReset")}
                    </button>
                  ) : null}
                </div>
              ) : assistants.length === 0 ? (
                <p className="text-xs text-muted-foreground">
                  {tWork(zh, "tasks.noAssistants")}
                </p>
              ) : (
                <div className="space-y-1">
                  <select
                    aria-label={tWork(zh, "tasks.pickAssistant")}
                    value={draft.assistantId ?? ""}
                    disabled={busy}
                    onChange={(e) =>
                      onChange({ ...draft, assistantId: e.target.value || null })
                    }
                    className="h-9 w-full rounded-lg border border-input bg-background px-2.5 text-sm text-foreground"
                  >
                    <option value="">{tWork(zh, "tasks.pickAssistant")}</option>
                    {assistants.map((assistant) => (
                      <option key={assistant.id} value={assistant.id}>
                        {assistant.name || tWork(zh, "tasks.pickAssistant")}
                      </option>
                    ))}
                  </select>
                  <p className="text-[11px] text-muted-foreground">
                    {tWork(zh, "tasks.assistantHint")}
                  </p>
                </div>
              )}
            </div>
          ) : null}
        </div>
      ) : null}

      {/* Collapsible Task Library */}
      {libraryOpen ? (
        <div className="space-y-3 rounded-lg bg-muted/40 p-3">
          <div className="space-y-2">
            <div className="text-xs font-medium text-muted-foreground">
              {tWork(zh, "tasks.publicLibrary")}
            </div>
            {publicTasksQuery.isError ? (
              <QueryErrorNotice
                zh={zh}
                hasCachedData={publicTasks.length > 0}
                onRetry={() => void publicTasksQuery.refetch()}
              />
            ) : null}
            {publicTasksQuery.isLoading && publicTasks.length === 0 ? (
              <p className="text-xs text-muted-foreground">{tWork(zh, "common.loading")}</p>
            ) : !publicTasksQuery.isError && publicTasks.length === 0 ? (
              <p className="text-xs text-muted-foreground">{tWork(zh, "tasks.emptyPublic")}</p>
            ) : publicTasks.length > 0 ? (
              <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                {publicTasks.map((task) => (
                  <div
                    key={task.id}
                    className="flex items-start justify-between gap-2 rounded-lg bg-background px-2.5 py-2 text-xs"
                  >
                    <div className="min-w-0 flex-1 space-y-0.5">
                      <div className="font-medium text-foreground">{task.title}</div>
                      <p className="line-clamp-2 text-[11px] text-muted-foreground">
                        {task.prompt}
                      </p>
                    </div>
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() => addTaskSnapshot(task)}
                      className="inline-flex h-7 shrink-0 items-center gap-0.5 rounded-md bg-muted px-2 text-[11px] font-medium text-primary hover:bg-primary/15 disabled:opacity-50"
                    >
                      <Plus className="size-3" />
                      {tWork(zh, "tasks.addTask")}
                    </button>
                  </div>
                ))}
              </div>
            ) : null}
          </div>

          {styleId ? (
            <div className="space-y-2 border-t border-border/70 pt-2.5">
              <div className="text-xs font-medium text-muted-foreground">
                {tWork(zh, "tasks.styleLibrary")}
              </div>
              {styleLibraryQuery.isError ? (
                <QueryErrorNotice
                  zh={zh}
                  hasCachedData={styleTasks.length > 0}
                  onRetry={() => void styleLibraryQuery.refetch()}
                />
              ) : null}
              {styleLibraryQuery.isLoading && styleTasks.length === 0 ? (
                <p className="text-xs text-muted-foreground">{tWork(zh, "common.loading")}</p>
              ) : styleTasks.length > 0 ? (
                <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                  {styleTasks.map((task) => (
                    <div
                      key={task.id}
                      className="flex items-start justify-between gap-2 rounded-lg bg-background px-2.5 py-2 text-xs"
                    >
                      <div className="min-w-0 flex-1 space-y-0.5">
                        <div className="font-medium text-foreground">{task.title}</div>
                        <p className="line-clamp-2 text-[11px] text-muted-foreground">
                          {task.prompt}
                        </p>
                      </div>
                      <button
                        type="button"
                        disabled={busy}
                        onClick={() => addTaskSnapshot(task)}
                        className="inline-flex h-7 shrink-0 items-center gap-0.5 rounded-md bg-muted px-2 text-[11px] font-medium text-primary hover:bg-primary/15 disabled:opacity-50"
                      >
                        <Plus className="size-3" />
                        {tWork(zh, "tasks.addTask")}
                      </button>
                    </div>
                  ))}
                </div>
              ) : null}
            </div>
          ) : null}
        </div>
      ) : null}

      {/* Draft task rows */}
      {draftTasks.length === 0 ? (
        <p className="py-1.5 text-xs text-muted-foreground">
          {tWork(zh, "tasks.emptyDraft")}
        </p>
      ) : (
        <div>
          {draftTasks.map((task, idx) => {
            const checked = selectedTaskIds.has(task.id);
            const isEditing = editingTaskId === task.id;
            const modeLabel =
              task.mode === "rewrite"
                ? tWork(zh, "tasks.modeRewrite")
                : task.mode === "continue"
                  ? tWork(zh, "tasks.modeContinue")
                  : tWork(zh, "tasks.modeFree");

            return (
              <div
                key={task.id}
                className={cn(
                  "py-2.5 text-xs",
                  idx > 0 && "border-t border-border/70",
                )}
              >
                <div className="flex items-start justify-between gap-2">
                  <label className="flex min-w-0 flex-1 cursor-pointer items-start gap-2.5">
                    <Checkbox
                      checked={checked}
                      disabled={busy}
                      className="mt-0.5"
                      onCheckedChange={(v) => {
                        const nextSel = new Set(selectedTaskIds);
                        if (v === true) nextSel.add(task.id);
                        else nextSel.delete(task.id);
                        onSelectedTaskIdsChange(nextSel);
                      }}
                    />
                    <div className="min-w-0 flex-1 space-y-0.5">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <span className="text-[14px] font-semibold text-foreground">
                          {task.title || tWork(zh, "tasks.newTaskDefaultTitle", { n: idx + 1 })}
                        </span>
                        <span className="text-[11px] text-muted-foreground">{modeLabel}</span>
                      </div>
                      {!isEditing ? (
                        <>
                          <p className="whitespace-pre-wrap break-words select-text text-[13.5px] leading-relaxed text-muted-foreground">
                            {task.prompt || tWork(zh, "tasks.emptyPrompt")}
                          </p>
                          {task.focus ? (
                            <p className="text-[12px] text-primary">
                              {tWork(zh, "tasks.focusLabel")}
                              {task.focus}
                            </p>
                          ) : null}
                        </>
                      ) : null}
                    </div>
                  </label>

                  <div className="flex shrink-0 items-center gap-1">
                    <button
                      type="button"
                      onClick={() => setEditingTaskId(isEditing ? null : task.id)}
                      className="inline-flex h-7 items-center gap-1 rounded-md px-2 text-xs text-muted-foreground hover:bg-muted hover:text-foreground"
                    >
                      <Pencil className="size-3" />
                      {isEditing ? tWork(zh, "common.done") : tWork(zh, "common.edit")}
                    </button>
                    <button
                      type="button"
                      disabled={busy}
                      aria-label={tWork(zh, "common.remove")}
                      onClick={() => removeTask(task.id)}
                      className="inline-flex size-7 items-center justify-center rounded-md text-muted-foreground hover:bg-muted hover:text-destructive disabled:opacity-50"
                    >
                      <Trash2 className="size-3.5" />
                    </button>
                  </div>
                </div>

                {isEditing ? (
                  <div className="mt-2 space-y-2 pl-6">
                    <div className="grid grid-cols-1 gap-2 sm:grid-cols-3">
                      <Input
                        value={task.title}
                        disabled={busy}
                        onChange={(e) => updateTask(task.id, { title: e.target.value })}
                        placeholder={tWork(zh, "tasks.titlePlaceholder")}
                        className="h-8 text-xs sm:col-span-2"
                      />
                      <select
                        value={task.mode || "free"}
                        disabled={busy}
                        onChange={(e) => updateTask(task.id, { mode: e.target.value })}
                        className="h-8 rounded-md border border-input bg-background px-2 text-xs text-foreground"
                      >
                        <option value="free">{tWork(zh, "tasks.modeFree")}</option>
                        <option value="rewrite">{tWork(zh, "tasks.modeRewrite")}</option>
                        <option value="continue">{tWork(zh, "tasks.modeContinue")}</option>
                      </select>
                    </div>
                    <Textarea
                      rows={3}
                      disabled={busy}
                      value={task.prompt}
                      onChange={(e) => updateTask(task.id, { prompt: e.target.value })}
                      placeholder={tWork(zh, "tasks.promptPlaceholder")}
                      className="bg-muted/50 text-xs leading-relaxed"
                    />
                    {task.mode === "rewrite" || task.mode === "continue" ? (
                      <Textarea
                        rows={3}
                        disabled={busy}
                        value={task.material}
                        onChange={(e) => updateTask(task.id, { material: e.target.value })}
                        placeholder={
                          task.mode === "rewrite"
                            ? tWork(zh, "tasks.materialRewritePlaceholder")
                            : tWork(zh, "tasks.materialContinuePlaceholder")
                        }
                        className="bg-muted/50 font-serif text-xs leading-relaxed"
                      />
                    ) : null}
                    <Input
                      value={task.focus}
                      disabled={busy}
                      onChange={(e) => updateTask(task.id, { focus: e.target.value })}
                      placeholder={tWork(zh, "tasks.focusPlaceholder")}
                      className="h-8 text-xs"
                    />
                    <div className="flex flex-wrap items-center justify-end gap-2">
                      <Button
                        type="button"
                        variant="ghost"
                        size="sm"
                        disabled={savingTaskId === task.id || !task.prompt.trim()}
                        className="h-7 px-2 text-xs"
                        onClick={() => void saveTaskToLibrary(task, "public")}
                      >
                        <Save className="size-3" />
                        {tWork(zh, "tasks.savePublic")}
                      </Button>
                      {styleId ? (
                        <Button
                          type="button"
                          variant="ghost"
                          size="sm"
                          disabled={savingTaskId === task.id || !task.prompt.trim()}
                          className="h-7 px-2 text-xs"
                          onClick={() => void saveTaskToLibrary(task, "style")}
                        >
                          <Save className="size-3" />
                          {tWork(zh, "tasks.saveStyle")}
                        </Button>
                      ) : null}
                    </div>
                  </div>
                ) : null}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}
