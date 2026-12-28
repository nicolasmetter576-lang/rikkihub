import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  Archive,
  Check,
  Copy,
  ExternalLink,
  Flame,
  FlaskConical,
  GitMerge,
  Loader2,
  Lock,
  Pencil,
  RefreshCw,
  RotateCcw,
  Save,
  SlidersHorizontal,
  Sparkles,
  Square,
  Trash2,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { copyTextToClipboard } from "~/lib/clipboard";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import { createDistillOperationId, distillApi } from "@overlay/lib/distill";
import {
  acceptMonotonicAdjustmentWork,
  distillAdjustApi,
  isAdjustmentWorkActive,
  type DistillAdjustmentWork,
} from "@overlay/lib/distill-adjust";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import { describeTrialModel } from "@overlay/lib/distill-trial";
import type {
  DistillCandidate,
  DistillCandidateScopeMode,
  DistillMergeSourceSpec,
  DistillStyleDetail,
} from "@overlay/lib/distill-types";
import {
  distillFurnaceApi,
  extractFurnaceErrorCode,
  formatFurnaceError,
  formatFurnaceErrorCode,
  isFurnaceGroupRetryable,
  isFurnaceRunActive,
  type Furnace,
  type FurnaceGroup,
  type FurnaceLockIssue,
  type FurnaceOutput,
  type FurnaceRun,
  type FurnaceRunSummary,
} from "@overlay/lib/distill-furnace";
import { DistillAdjustBanner, DistillAdjustDialog } from "./adjust-dialog";
import { DistillCandidatePanel } from "./candidate-panel";
import {
  BlockedActionButton,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";

const NO_CANDIDATES: readonly DistillCandidate[] = [];

export interface FurnaceRunPanelProps {
  furnace: Furnace;
  selectedRunId: string | null;
  run: FurnaceRun | null;
  runLoading: boolean;
  runError: unknown;
  isPolling: boolean;
  reconnecting: boolean;
  rebrewBusy?: boolean;
  onSelectRun: (runId: string) => void;
  onRunSnapshot: (run: FurnaceRun) => void;
  onRefreshFurnace: () => Promise<void>;
  onOpenTrial: (runId: string, options?: { candidateId?: string | null }) => void;
  onLockOutput: (runId: string, targetId: string) => Promise<boolean>;
  onUnlockOutput?: (runId: string, targetId: string) => void;
  onRebrewSameMaterials: (runId: string) => Promise<void>;
  onLoadRunMaterials: (runId: string) => Promise<void>;
  onOpenFiledStyle: (styleId: string) => void;
  onOpenMerge: (sources: DistillMergeSourceSpec[]) => void;
  onStyleUpdated: (style: DistillStyleDetail) => void;
  onRefreshLibrary: () => Promise<void>;
}

function runStatusVariant(
  status: FurnaceRunSummary["status"],
): "default" | "secondary" | "destructive" | "outline" {
  switch (status) {
    case "completed":
      return "secondary";
    case "failed":
      return "destructive";
    case "queued":
    case "running":
    case "stopping":
      return "default";
    default:
      return "outline";
  }
}

function formatLockIssue(
  issue: FurnaceLockIssue,
  t: ReturnType<typeof useTranslation<"distillFurnace">>["t"],
): string {
  const snippet = issue.text.length > 48 ? `${issue.text.slice(0, 48)}…` : issue.text;
  switch (issue.problem) {
    case "missing":
      return t("run.lockIssueMissing", { marker: issue.marker, text: snippet });
    case "repeated":
      return t("run.lockIssueRepeated", { marker: issue.marker, text: snippet });
    case "unknown":
      return t("run.lockIssueUnknown", { marker: issue.marker });
    case "moved":
      return t("run.lockIssueMoved", { marker: issue.marker, text: snippet });
  }
}

export function FurnaceRunPanel({
  furnace,
  selectedRunId,
  run,
  runLoading,
  runError,
  isPolling,
  reconnecting,
  rebrewBusy = false,
  onSelectRun,
  onRunSnapshot,
  onRefreshFurnace,
  onOpenTrial,
  onLockOutput,
  onUnlockOutput,
  onRebrewSameMaterials,
  onLoadRunMaterials,
  onOpenFiledStyle,
  onOpenMerge,
  onStyleUpdated,
  onRefreshLibrary,
}: FurnaceRunPanelProps) {
  const { t } = useTranslation("distillFurnace");
  const { t: td } = useTranslation("distill");
  const settings = useSettingsStore((state) => state.settings);
  const queryClient = useQueryClient();

  const [stopping, setStopping] = React.useState(false);
  const [retryingKey, setRetryingKey] = React.useState<string | null>(null);
  const [unconfirmedModal, setUnconfirmedModal] = React.useState<{
    groupIds: string[] | null;
    streamOverride?: boolean | null;
  } | null>(null);

  const [editingBlockId, setEditingBlockId] = React.useState<string | null>(null);
  const [editDraft, setEditDraft] = React.useState("");
  const [savingBlockId, setSavingBlockId] = React.useState<string | null>(null);
  const [compareOpenIds, setCompareOpenIds] = React.useState<Set<string>>(() => new Set());
  const [applyDrafts, setApplyDrafts] = React.useState<Record<string, string>>({});
  const [applyingTargetId, setApplyingTargetId] = React.useState<string | null>(null);
  const [conflictBusyTargetId, setConflictBusyTargetId] = React.useState<string | null>(null);
  const [lockingTargetId, setLockingTargetId] = React.useState<string | null>(null);
  const [discardingRun, setDiscardingRun] = React.useState(false);

  const [fileDialogMode, setFileDialogMode] = React.useState<"file" | "merge" | null>(null);
  const [fileNameInput, setFileNameInput] = React.useState("");
  const [filing, setFiling] = React.useState(false);
  const tabRefs = React.useRef<Map<string, HTMLButtonElement>>(new Map());
  const runPanelId = React.useId();

  const openInlineFileForm = (mode: "file" | "merge") => {
    if (!run) return;
    setFileNameInput(
      run.summary.name.trim() || t("run.defaultStyleName", { ordinal: run.summary.ordinal }),
    );
    setFileDialogMode(mode);
  };

  // AI adjustment on the run's style
  const [adjustState, setAdjustState] = React.useState<{
    open: boolean;
    scopeMode: DistillCandidateScopeMode;
    targetBlockIds?: string[];
    sourceCandidate?: DistillCandidate | null;
  }>({ open: false, scopeMode: "full" });
  const [activeAdjustWork, setActiveAdjustWork] = React.useState<DistillAdjustmentWork | null>(null);
  const [dismissedAdjustId, setDismissedAdjustId] = React.useState<string | null>(null);
  const [candidateOpen, setCandidateOpen] = React.useState(false);
  const [focusedCandidateId, setFocusedCandidateId] = React.useState<string | null>(null);

  const runStyleId = run && !run.summary.styleDeleted ? run.summary.styleId : null;

  const runStyleQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.style(runStyleId ?? ""),
    queryFn: ({ signal }) => distillApi.getStyle(runStyleId!, { signal }),
    enabled: Boolean(runStyleId),
    retry: false,
  });
  const runStyle = runStyleId && runStyleQuery.data?.id === runStyleId ? runStyleQuery.data : null;

  const candidatesQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.candidates(runStyleId ?? ""),
    queryFn: ({ signal }) => distillApi.listCandidates(runStyleId!, { signal }),
    enabled: Boolean(
      runStyleId &&
        (candidateOpen || (runStyle?.pendingCandidateCount ?? 0) > 0 || activeAdjustWork !== null),
    ),
    retry: false,
  });
  const pendingCandidates = React.useMemo(
    () =>
      (candidatesQuery.data ?? NO_CANDIDATES).filter(
        (c) => c.status !== "adopted" && c.status !== "discarded",
      ),
    [candidatesQuery.data],
  );

  // Refresh runStyle when run seq progresses or completes
  const lastRunSeqRef = React.useRef<string>("");
  React.useEffect(() => {
    if (!run || !runStyleId) return;
    const key = `${run.summary.runId}:${run.summary.seq}:${run.summary.status}`;
    if (lastRunSeqRef.current && lastRunSeqRef.current !== key) {
      void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.style(runStyleId) });
    }
    lastRunSeqRef.current = key;
  }, [queryClient, run, runStyleId]);

  // Reset per-run UI state on run switch
  React.useEffect(() => {
    setEditingBlockId(null);
    setEditDraft("");
    setCompareOpenIds(new Set());
    setApplyDrafts({});
    setActiveAdjustWork(null);
    setDismissedAdjustId(null);
    setCandidateOpen(false);
  }, [selectedRunId]);

  // Poll active AI adjustment work on this run's style
  React.useEffect(() => {
    if (!runStyleId) return;
    let cancelled = false;
    void distillAdjustApi
      .listAdjustments(runStyleId)
      .then((works) => {
        if (cancelled) return;
        const active = works.find((w) => isAdjustmentWorkActive(w.status)) ?? null;
        if (active) setActiveAdjustWork(active);
      })
      .catch(() => {});
    return () => {
      cancelled = true;
    };
  }, [runStyleId]);

  React.useEffect(() => {
    if (!activeAdjustWork || !isAdjustmentWorkActive(activeAdjustWork.status)) return;
    let cancelled = false;
    const timer = setInterval(() => {
      void distillAdjustApi
        .getWork(activeAdjustWork.workId)
        .then((next) => {
          if (cancelled) return;
          setActiveAdjustWork((prev) => acceptMonotonicAdjustmentWork(prev, next));
          if (next.status === "completed" && runStyleId) {
            void queryClient.invalidateQueries({
              queryKey: DISTILL_QUERY_KEYS.candidates(runStyleId),
            });
          }
        })
        .catch(() => {});
    }, 1500);
    return () => {
      cancelled = true;
      clearInterval(timer);
    };
  }, [activeAdjustWork, queryClient, runStyleId]);

  const liveBlocksById = React.useMemo(() => {
    const map = new Map<string, DistillStyleDetail["blocks"][number]>();
    if (runStyle) {
      for (const b of runStyle.blocks) map.set(b.id, b);
    }
    return map;
  }, [runStyle]);

  const isRunActive = run ? isFurnaceRunActive(run.summary.status) : false;

  const handleStop = async () => {
    if (!run || stopping) return;
    setStopping(true);
    try {
      const updated = await distillFurnaceApi.stopRun(run.summary.runId);
      onRunSnapshot(updated);
      void onRefreshFurnace();
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    } finally {
      setStopping(false);
    }
  };

  const executeRetry = async (
    groupIds: string[] | null,
    confirmResend: boolean,
    streamOverride?: boolean | null,
  ) => {
    if (!run || retryingKey) return;
    const key = groupIds ? groupIds.join(",") : "__all__";
    setRetryingKey(key);
    try {
      const updated = await distillFurnaceApi.retryRun(run.summary.runId, {
        ...(groupIds ? { groupIds } : {}),
        ...(confirmResend ? { confirmResend: true } : {}),
        ...(streamOverride !== undefined ? { streamOverride } : {}),
      });
      setUnconfirmedModal(null);
      onRunSnapshot(updated);
      void onRefreshFurnace();
    } catch (err) {
      if (extractFurnaceErrorCode(err) === "unconfirmed_result") {
        setUnconfirmedModal({ groupIds, streamOverride });
      } else {
        toast.error(formatFurnaceError(err, t));
      }
    } finally {
      setRetryingKey(null);
    }
  };

  const requestRetry = (group: FurnaceGroup | null, streamOverride?: boolean | null) => {
    if (!run) return;
    if (group) {
      if (group.status === "unconfirmed") {
        setUnconfirmedModal({ groupIds: [group.id], streamOverride });
        return;
      }
      void executeRetry([group.id], false, streamOverride);
    } else {
      const hasUnconfirmed = run.groups.some((g) => g.status === "unconfirmed");
      if (hasUnconfirmed) {
        setUnconfirmedModal({ groupIds: null, streamOverride });
        return;
      }
      void executeRetry(null, false, streamOverride);
    }
  };

  const handleResolveConflict = async (
    targetId: string,
    title: string,
    keepLockId: string | null,
    keepAll: boolean,
  ) => {
    if (!run || conflictBusyTargetId) return;
    setConflictBusyTargetId(targetId);
    try {
      const updated = await distillFurnaceApi.resolveConflict(run.summary.runId, {
        targetId,
        keepLockId,
        keepAll,
      });
      onRunSnapshot(updated);
      if (runStyleId) {
        await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.style(runStyleId) });
      }
      void onRefreshFurnace();
      toast.success(t("toast.conflictResolved", { title }));
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    } finally {
      setConflictBusyTargetId(null);
    }
  };

  const handleApplyOutput = async (output: FurnaceOutput) => {
    if (!run || applyingTargetId) return;
    const draftKey = `${run.summary.runId}:${output.targetId}`;
    const text = applyDrafts[draftKey] ?? output.text;
    const expectedCurrent = liveBlocksById.get(output.blockId)?.content ?? "";
    setApplyingTargetId(output.targetId);
    try {
      const updated = await distillFurnaceApi.applyOutput(run.summary.runId, {
        targetId: output.targetId,
        text,
        expectedCurrent,
      });
      onRunSnapshot(updated);
      if (runStyleId) {
        await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.style(runStyleId) });
      }
      void onRefreshFurnace();
      toast.success(t("toast.outputApplied", { title: output.title }));
    } catch (err) {
      if (extractFurnaceErrorCode(err) === "style_revision_conflict" && runStyleId) {
        void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.style(runStyleId) });
      }
      toast.error(formatFurnaceError(err, t));
    } finally {
      setApplyingTargetId(null);
    }
  };

  const handleSaveBlockEdit = async (output: FurnaceOutput) => {
    if (!runStyle || savingBlockId) return;
    const liveBlock = liveBlocksById.get(output.blockId);
    if (!liveBlock) return;
    setSavingBlockId(output.blockId);
    try {
      const result = await distillApi.updateStyle(runStyle.id, {
        operationId: createDistillOperationId(),
        styleId: runStyle.id,
        baseRevision: runStyle.revision,
        blockPatches: [
          {
            blockId: liveBlock.id,
            action: "update",
            content: { base: liveBlock.content, next: editDraft },
          },
        ],
      });
      if (result.type === "applied" || result.type === "partial_conflict") {
        queryClient.setQueryData(DISTILL_QUERY_KEYS.style(result.style.id), result.style);
        onStyleUpdated(result.style);
        if (result.type === "applied") {
          setEditingBlockId(null);
          toast.success(t("toast.blockSaved", { title: output.title }));
        } else {
          toast.error(t("errors.style_revision_conflict"));
        }
      }
    } catch (err) {
      toast.error(extractErrorMessage(err, t("errors.generic")));
    } finally {
      setSavingBlockId(null);
    }
  };

  const handleLockBlock = async (output: FurnaceOutput, alreadyLocked: boolean) => {
    if (!run || lockingTargetId) return;
    if (alreadyLocked && onUnlockOutput) {
      onUnlockOutput(run.summary.runId, output.targetId);
      toast.success(t("run.outputUnlocked", { title: output.title }));
      return;
    }
    setLockingTargetId(output.targetId);
    try {
      if (!(await onLockOutput(run.summary.runId, output.targetId))) return;
      toast.success(t("toast.outputLocked", { title: output.title }));
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    } finally {
      setLockingTargetId(null);
    }
  };

  const handleFileSubmit = async (rawName: string) => {
    if (!run || filing) return;
    const trimmed = rawName.trim() || t("run.defaultStyleName", { ordinal: run.summary.ordinal });
    setFiling(true);
    try {
      const filed = await distillFurnaceApi.fileRun(run.summary.runId, { name: trimmed });
      const mode = fileDialogMode;
      setFileDialogMode(null);
      queryClient.setQueryData(DISTILL_QUERY_KEYS.style(filed.id), filed);
      onStyleUpdated(filed);
      await onRefreshLibrary();
      await onRefreshFurnace();
      const refreshedRun = await distillFurnaceApi.getRun(run.summary.runId).catch(() => null);
      if (refreshedRun) onRunSnapshot(refreshedRun);

      if (mode === "merge") {
        onOpenMerge([{ styleId: filed.id, versionMode: "current", blockIds: null }]);
      } else {
        toast.success(t("toast.filedToLibrary", { name: filed.name || trimmed }), {
          duration: 6000,
          action: {
            label: t("toast.openInLibrary"),
            onClick: () => onOpenFiledStyle(filed.id),
          },
        });
      }
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    } finally {
      setFiling(false);
    }
  };

  const handleMergeClick = () => {
    if (!run || run.summary.styleDeleted) return;
    if (run.summary.filed) {
      onOpenMerge([{ styleId: run.summary.styleId, versionMode: "current", blockIds: null }]);
    } else {
      openInlineFileForm("merge");
    }
  };

  const handleDiscardRun = async () => {
    if (!run || discardingRun) return;
    const discardedId = run.summary.runId;
    const ordinal = run.summary.ordinal;
    setDiscardingRun(true);
    try {
      await distillFurnaceApi.discardRun(discardedId);
      await onRefreshFurnace();
      const remaining = furnace.runs.filter((r) => r.runId !== discardedId);
      if (remaining[0]) {
        onSelectRun(remaining[0].runId);
      }
      toast.success(t("toast.runDiscarded", { ordinal }), {
        duration: 6000,
        action: {
          label: t("toast.undo"),
          onClick: () => {
            void distillFurnaceApi
              .restoreRun(discardedId)
              .then(async (restored) => {
                onRunSnapshot(restored);
                await onRefreshFurnace();
                onSelectRun(restored.summary.runId);
                toast.success(t("toast.runRestored", { ordinal: restored.summary.ordinal }));
              })
              .catch((undoErr) => {
                toast.error(formatFurnaceError(undoErr, t));
              });
          },
        },
      });
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    } finally {
      setDiscardingRun(false);
    }
  };

  // Empty state when furnace has no runs yet
  if (furnace.runs.length === 0 && !run) {
    return (
      <div className="flex flex-col items-center justify-center rounded-xl border border-dashed bg-card/30 px-4 py-12 text-center">
        <Flame className="mb-2 size-7 text-muted-foreground/60" />
        <h3 className="text-sm font-semibold text-foreground">{t("empty.noRunTitle")}</h3>
        <p className="mt-1 max-w-sm text-xs text-muted-foreground">{t("empty.noRunDesc")}</p>
      </div>
    );
  }

  const retryableGroups = run ? run.groups.filter((g) => isFurnaceGroupRetryable(g.status)) : [];
  const isTogether = run?.recipe.method === "together";

  const hasAnyContent = Boolean(
    run &&
      run.groups.some((g) =>
        g.outputs.some((o) => (liveBlocksById.get(o.blockId)?.content ?? o.text).trim().length > 0),
      ),
  );

  const activeTabRunId = run?.summary.runId ?? selectedRunId ?? furnace.runs[0]?.runId ?? null;

  const handleTabKeyDown = (event: React.KeyboardEvent<HTMLButtonElement>, index: number) => {
    const count = furnace.runs.length;
    if (count <= 1) return;
    let nextIndex: number | null = null;
    if (event.key === "ArrowRight") nextIndex = (index + 1) % count;
    else if (event.key === "ArrowLeft") nextIndex = (index - 1 + count) % count;
    else if (event.key === "Home") nextIndex = 0;
    else if (event.key === "End") nextIndex = count - 1;
    if (nextIndex === null) return;
    event.preventDefault();
    const target = furnace.runs[nextIndex];
    if (!target) return;
    onSelectRun(target.runId);
    tabRefs.current.get(target.runId)?.focus();
  };

  return (
    <div className="space-y-3" data-testid="furnace-run-panel">
      {/* Run switcher bar with full keyboard navigation & tabpanel linkage */}
      {furnace.runs.length > 0 && (
        <div
          className="flex items-center gap-1.5 overflow-x-auto pb-1 [scrollbar-width:none]"
          role="tablist"
          aria-label={t("nav.tabRun")}
        >
          {furnace.runs.map((summary, idx) => {
            const active = summary.runId === activeTabRunId;
            return (
              <button
                key={summary.runId}
                ref={(el) => {
                  if (el) tabRefs.current.set(summary.runId, el);
                  else tabRefs.current.delete(summary.runId);
                }}
                id={`${runPanelId}-tab-${summary.runId}`}
                type="button"
                role="tab"
                tabIndex={active ? 0 : -1}
                aria-selected={active}
                aria-controls={runPanelId}
                onKeyDown={(event) => handleTabKeyDown(event, idx)}
                onClick={() => onSelectRun(summary.runId)}
                className={cn(
                  "inline-flex min-h-10 shrink-0 items-center gap-1.5 rounded-lg border px-2.5 py-1 text-xs font-medium transition-colors sm:min-h-8",
                  active
                    ? "border-primary bg-primary/15 text-primary"
                    : "bg-card text-muted-foreground hover:bg-accent hover:text-foreground",
                )}
              >
                {isFurnaceRunActive(summary.status) && (
                  <Loader2 className="size-3 motion-safe:animate-spin" />
                )}
                <span>{t("run.ordinal", { ordinal: summary.ordinal })}</span>
                <span className="text-[10px] opacity-80">
                  {t(`run.status.${summary.status}`)}
                </span>
                {summary.filed && (
                  <Badge variant="secondary" className="h-4 px-1 text-[9px] font-normal">
                    {summary.styleDeleted ? t("run.deletedBadge") : t("run.filedBadge")}
                  </Badge>
                )}
              </button>
            );
          })}
        </div>
      )}

      {/* Inline unconfirmed-resend confirmation bar (no stacked modal) */}
      {unconfirmedModal !== null && (
        <div
          role="alert"
          className="space-y-2 rounded-lg border border-amber-500/60 bg-amber-500/10 p-3 text-xs"
        >
          <div className="space-y-1">
            <p className="font-semibold text-amber-900 dark:text-amber-200">
              {t("run.unconfirmedConfirmTitle")}
            </p>
            <p className="text-amber-900/90 dark:text-amber-200/90">
              {t("run.unconfirmedConfirmDesc")}
            </p>
            {isTogether && (
              <p className="text-muted-foreground">{t("run.unconfirmedConfirmTogether")}</p>
            )}
          </div>
          <div className="flex flex-wrap justify-end gap-2">
            <Button
              type="button"
              variant="outline"
              size="sm"
              className={TOUCH_BTN_CLASS}
              disabled={retryingKey !== null}
              onClick={() => setUnconfirmedModal(null)}
            >
              {td("common.cancel")}
            </Button>
            <Button
              type="button"
              variant="destructive"
              size="sm"
              className={TOUCH_BTN_CLASS}
              disabled={retryingKey !== null}
              onClick={() => {
                if (!unconfirmedModal) return;
                void executeRetry(
                  unconfirmedModal.groupIds,
                  true,
                  unconfirmedModal.streamOverride,
                );
              }}
            >
              {retryingKey !== null && <Loader2 className="size-4 motion-safe:animate-spin" />}
              <span>{t("run.unconfirmedConfirmButton")}</span>
            </Button>
          </div>
        </div>
      )}

      {/* Inline file-to-library / file-then-merge naming strip (no centered modal) */}
      {run && fileDialogMode !== null && (
        <form
          onSubmit={(event) => {
            event.preventDefault();
            void handleFileSubmit(fileNameInput);
          }}
          className="space-y-2 rounded-lg border border-primary/35 bg-primary/5 p-3 text-xs"
        >
          <p className="font-semibold text-foreground">
            {fileDialogMode === "merge"
              ? t("run.mergeNeedFileTitle")
              : t("run.fileDialogTitle")}
          </p>
          <p className="text-muted-foreground">
            {fileDialogMode === "merge"
              ? t("run.mergeNeedFileDesc")
              : t("run.fileDialogDesc", { ordinal: run.summary.ordinal })}
          </p>
          <div className="flex flex-wrap items-center gap-2">
            <Input
              value={fileNameInput}
              disabled={filing}
              onChange={(event) => setFileNameInput(event.target.value)}
              placeholder={t("run.fileDialogPlaceholder")}
              className="h-9 min-w-[180px] flex-1 bg-background text-sm"
              autoFocus
            />
            <Button
              type="button"
              variant="outline"
              size="sm"
              className={TOUCH_BTN_CLASS}
              disabled={filing}
              onClick={() => setFileDialogMode(null)}
            >
              {td("common.cancel")}
            </Button>
            <Button
              type="submit"
              size="sm"
              className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
              disabled={filing}
            >
              {filing && <Loader2 className="size-4 motion-safe:animate-spin" />}
              <span>
                {filing
                  ? t("run.fileDialogSaving")
                  : fileDialogMode === "merge"
                    ? t("run.mergeNeedFileSubmit")
                    : t("run.fileDialogSubmit")}
              </span>
            </Button>
          </div>
        </form>
      )}

      <div
        id={runPanelId}
        role="tabpanel"
        aria-labelledby={activeTabRunId ? `${runPanelId}-tab-${activeTabRunId}` : undefined}
        className="space-y-3"
      >

      {Boolean(runError) && (
        <div
          role="alert"
          className="flex flex-wrap items-center gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
        >
          <span>{formatFurnaceError(runError, t)}</span>
        </div>
      )}

      {runLoading && !run ? (
        <p className="flex items-center gap-2 py-10 text-sm text-muted-foreground" role="status">
          <Loader2 className="size-4 motion-safe:animate-spin" />
          <span>{td("common.loading")}</span>
        </p>
      ) : !run ? null : (
        <>
          {/* Run header & live progress */}
          <div className="space-y-2 rounded-lg border bg-card/70 p-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-1.5">
                <h2 className="text-sm font-semibold text-foreground">
                  {t("run.ordinal", { ordinal: run.summary.ordinal })}
                </h2>
                <Badge variant={runStatusVariant(run.summary.status)} className="text-[11px]">
                  {isRunActive && <Loader2 className="mr-1 size-3 motion-safe:animate-spin" />}
                  {t(`run.status.${run.summary.status}`)}
                </Badge>
                {run.summary.groupsTotal > 0 && (
                  <span className="text-xs text-muted-foreground tabular-nums">
                    {t("run.progressGroups", {
                      done: run.summary.groupsDone,
                      total: run.summary.groupsTotal,
                    })}
                  </span>
                )}
                {run.summary.filed && (
                  <Badge variant="outline" className="text-[11px]">
                    {run.summary.styleDeleted ? t("run.deletedBadge") : t("run.filedBadge")}
                  </Badge>
                )}
              </div>

              <div className="flex flex-wrap items-center gap-1.5">
                {isRunActive && (
                  <Button
                    type="button"
                    variant="destructive"
                    size="xs"
                    disabled={stopping || run.summary.status === "stopping"}
                    onClick={() => void handleStop()}
                  >
                    {stopping ? (
                      <Loader2 className="size-3.5 motion-safe:animate-spin" />
                    ) : (
                      <Square className="size-3" />
                    )}
                    <span>{stopping ? t("run.stopping") : t("run.stop")}</span>
                  </Button>
                )}
                {!isRunActive && retryableGroups.length > 1 && (
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    disabled={retryingKey !== null}
                    onClick={() => requestRetry(null)}
                  >
                    <RefreshCw className="size-3.5" />
                    <span>{t("run.retryAllFailed")}</span>
                  </Button>
                )}
              </div>
            </div>

            {reconnecting && isPolling && (
              <p className="flex items-center gap-1.5 text-xs text-primary" role="status">
                <Loader2 className="size-3 motion-safe:animate-spin" />
                <span>{t("run.reconnecting")}</span>
              </p>
            )}

            {run.summary.errorCode && (
              <p role="alert" className="text-xs text-destructive">
                {formatFurnaceErrorCode(run.summary.errorCode, t) ?? t("errors.generic")}
              </p>
            )}

            {run.summary.styleDeleted && (
              <p className="rounded-md bg-muted/60 px-2.5 py-1.5 text-xs text-muted-foreground">
                {t("run.styleDeletedNote")}
              </p>
            )}

            {/* Frozen materials & weights snapshot for this run */}
            <details className="rounded-md border border-border/60 bg-background/70 px-2.5 py-1.5 text-xs">
              <summary className="cursor-pointer font-medium text-foreground">
                {t("run.snapshotToggle", { count: run.recipe.items.length })}
              </summary>
              <div className="mt-2 space-y-2 border-t border-border/50 pt-2">
                <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-muted-foreground">
                  <span>
                    {t("run.snapshotMethod", {
                      method:
                        run.recipe.method === "together"
                          ? t("modes.methodTogether")
                          : t("modes.methodSeparate"),
                      weightMode:
                        run.recipe.weightMode === "per_block"
                          ? t("modes.weightPerBlock")
                          : t("modes.weightOverall"),
                    })}
                  </span>
                  {run.recipe.model && (
                    <span>
                      {t("run.snapshotModel", {
                        model: describeTrialModel(
                          run.recipe.model,
                          settings,
                          t("config.modelDefault"),
                        ),
                      })}
                    </span>
                  )}
                </div>

                {run.recipe.requirement.trim() && (
                  <p className="text-[11px] text-muted-foreground">
                    {t("run.snapshotRequirement", { text: run.recipe.requirement })}
                  </p>
                )}

                <ul className="space-y-1">
                  {run.recipe.items.map((item) => {
                    const shareLabels = run.preview
                      .map((tp) => {
                        const s = tp.shares.find((sh) => sh.itemId === item.id);
                        if (!s) return null;
                        const weightVal =
                          run.recipe.weightMode === "per_block"
                            ? (item.blockWeights[tp.targetId] ?? 1)
                            : item.overallWeight;
                        return s.percent !== null
                          ? `${tp.title} ${weightVal} (${s.percent}%)`
                          : `${tp.title} (${s.role === "reference" ? t("items.roleReference") : t("items.roleUnused")})`;
                      })
                      .filter((v): v is string => Boolean(v));
                    return (
                      <li
                        key={item.id}
                        className="flex flex-wrap items-baseline justify-between gap-2 rounded bg-muted/40 px-2 py-1 text-[11px]"
                      >
                        <span className="font-medium text-foreground">
                          {item.title || item.parts[0]?.title || t(`items.kind${item.kind[0].toUpperCase()}${item.kind.slice(1)}`)}
                        </span>
                        <span className="text-muted-foreground tabular-nums">
                          {shareLabels.length > 0
                            ? shareLabels.join(" · ")
                            : `${t("items.weightLabel")} ${item.overallWeight}`}
                        </span>
                      </li>
                    );
                  })}
                </ul>
              </div>
            </details>
          </div>

          {/* Active AI adjustment banner for this run's style */}
          {activeAdjustWork && activeAdjustWork.workId !== dismissedAdjustId && (
            <DistillAdjustBanner
              work={activeAdjustWork}
              onOpenCandidate={(candId) => {
                setFocusedCandidateId(candId);
                setDismissedAdjustId(activeAdjustWork.workId);
                setCandidateOpen(true);
                if (runStyleId) {
                  void queryClient.invalidateQueries({
                    queryKey: DISTILL_QUERY_KEYS.candidates(runStyleId),
                  });
                }
              }}
              onStop={(wid) => {
                void distillAdjustApi
                  .stopWork(wid)
                  .then((next) =>
                    setActiveAdjustWork((prev) => acceptMonotonicAdjustmentWork(prev, next)),
                  )
                  .catch((err) => toast.error(extractErrorMessage(err, t("errors.generic"))));
              }}
              onRetry={(wid, nonStream) => {
                void distillAdjustApi
                  .retryWork(wid, nonStream ? false : undefined)
                  .then((next) =>
                    setActiveAdjustWork((prev) => acceptMonotonicAdjustmentWork(prev, next)),
                  )
                  .catch((err) => toast.error(extractErrorMessage(err, t("errors.generic"))));
              }}
              onDismiss={() => setDismissedAdjustId(activeAdjustWork.workId)}
            />
          )}

          {/* Pending adjustment candidates banner */}
          {pendingCandidates.length > 0 && runStyle && (
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-primary/40 bg-primary/5 px-3 py-2 text-xs">
              <div className="flex items-center gap-1.5">
                <Sparkles className="size-3.5 text-primary" />
                <span className="font-medium">{td("candidate.title")}</span>
              </div>
              <Button type="button" size="xs" onClick={() => setCandidateOpen(true)}>
                {td("job.viewCandidate")}
              </Button>
            </div>
          )}

          {/* Groups & outputs */}
          <div className="space-y-3">
            {run.groups.map((group) => {
              const streamText = run.streaming[group.id] ?? "";
              const retryable = !isRunActive && isFurnaceGroupRetryable(group.status);
              const groupTargets = group.targetIds
                .map((tid) => run.recipe.targets.find((tg) => tg.id === tid)?.title ?? tid)
                .join(" · ");
              const isRetryingThis = retryingKey === group.id || retryingKey === "__all__";

              return (
                <section
                  key={group.id}
                  className="space-y-2 rounded-lg border bg-card/50 p-2.5"
                >
                  {/* Group status header */}
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex min-w-0 flex-wrap items-center gap-1.5">
                      {groupTargets && (
                        <span className="truncate text-xs font-semibold text-foreground">
                          {groupTargets}
                        </span>
                      )}
                      <Badge
                        variant={
                          group.status === "done"
                            ? "secondary"
                            : group.status === "failed" || group.status === "conflict"
                              ? "destructive"
                              : group.status === "running" || group.status === "queued"
                                ? "default"
                                : "outline"
                        }
                        className="h-5 px-1.5 text-[10px]"
                      >
                        {(group.status === "running" || group.status === "queued") && (
                          <Loader2 className="mr-1 size-2.5 motion-safe:animate-spin" />
                        )}
                        {t(`run.groupStatus.${group.status}`)}
                      </Badge>
                      {(group.usage.promptTokens != null || group.usage.completionTokens != null) && (
                        <span className="text-[11px] text-muted-foreground tabular-nums">
                          {t("run.usageTokens", {
                            prompt: group.usage.promptTokens ?? 0,
                            completion: group.usage.completionTokens ?? 0,
                          })}
                        </span>
                      )}
                      {group.receipt === "partial" && (
                        <Badge variant="outline" className="h-5 border-amber-500/50 text-[10px] text-amber-700 dark:text-amber-300">
                          {t("run.receiptPartial")}
                        </Badge>
                      )}
                      {group.receipt === "zero" && (
                        <Badge variant="outline" className="h-5 border-destructive/50 text-[10px] text-destructive">
                          {t("run.receiptZero")}
                        </Badge>
                      )}
                      {group.receipt === "unverified" && (
                        <Badge variant="outline" className="h-5 border-amber-500/50 text-[10px] text-amber-700 dark:text-amber-300">
                          {t("run.receiptUnverified")}
                        </Badge>
                      )}
                    </div>

                    {retryable && (
                      <div className="flex flex-wrap items-center gap-1.5">
                        <Button
                          type="button"
                          variant={group.status === "unconfirmed" ? "outline" : "secondary"}
                          size="xs"
                          disabled={retryingKey !== null}
                          onClick={() => requestRetry(group)}
                        >
                          {isRetryingThis ? (
                            <Loader2 className="size-3 motion-safe:animate-spin" />
                          ) : (
                            <RefreshCw className="size-3" />
                          )}
                          <span>{isTogether ? t("run.retryWholeGroup") : t("run.retryGroup")}</span>
                        </Button>
                        {group.canRetryNonStream && (
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            disabled={retryingKey !== null}
                            onClick={() => requestRetry(group, false)}
                          >
                            {t("run.retryNonStream")}
                          </Button>
                        )}
                      </div>
                    )}
                  </div>

                  {retryable && isTogether && (
                    <p className="text-[11px] text-muted-foreground">{t("run.togetherRetryNote")}</p>
                  )}

                  {group.status === "unconfirmed" && (
                    <p className="flex items-start gap-1.5 rounded-md border border-amber-500/50 bg-amber-500/10 px-2.5 py-1.5 text-xs text-amber-800 dark:text-amber-200">
                      <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
                      <span>{t("run.unconfirmedWarning")}</span>
                    </p>
                  )}

                  {group.errorCode && (
                    <p className="text-xs text-destructive">
                      {formatFurnaceErrorCode(group.errorCode, t) ?? t("errors.generic")}
                      {group.errorHttpStatus ? ` (HTTP ${group.errorHttpStatus})` : ""}
                    </p>
                  )}

                  {/* Conflict resolution for this group ONLY */}
                  {group.status === "conflict" && (
                    <div className="space-y-2">
                      {group.targetIds.map((targetId) => {
                        const tp = run.preview.find((p) => p.targetId === targetId);
                        const targetObj = run.recipe.targets.find((tg) => tg.id === targetId);
                        const title = tp?.title ?? targetObj?.title ?? targetId;
                        const lockIds = tp?.conflictLockIds ?? [];
                        const candidates: Array<{ id: string; label: string; preview: string }> = [];
                        for (const lockId of lockIds) {
                          const outLock = run.recipe.outputLocks.find((l) => l.id === lockId);
                          if (outLock) {
                            candidates.push({
                              id: outLock.id,
                              label: t("items.outputLocksTitle", { count: 1 }),
                              preview: outLock.text.slice(0, 120),
                            });
                            continue;
                          }
                          for (const item of run.recipe.items) {
                            const part = item.parts.find((p) => p.id === lockId);
                            if (part) {
                              candidates.push({
                                id: part.id,
                                label: item.title || part.title || title,
                                preview: part.text.slice(0, 120),
                              });
                              break;
                            }
                          }
                        }

                        return (
                          <div
                            key={targetId}
                            className="space-y-2 rounded-md border border-amber-500/60 bg-amber-500/10 p-2.5 text-xs"
                          >
                            <div>
                              <p className="font-semibold text-foreground">
                                {t("run.conflictCardTitle", { title })}
                              </p>
                              <p className="text-muted-foreground">{t("run.conflictCardDesc")}</p>
                            </div>
                            <div className="space-y-1.5">
                              {candidates.map((cand) => (
                                <div
                                  key={cand.id}
                                  className="flex flex-wrap items-center justify-between gap-2 rounded border bg-background px-2.5 py-1.5"
                                >
                                  <div className="min-w-0 flex-1">
                                    <p className="truncate font-medium">{cand.label}</p>
                                    <p className="line-clamp-2 text-[11px] text-muted-foreground">
                                      {cand.preview}
                                    </p>
                                  </div>
                                  <Button
                                    type="button"
                                    size="xs"
                                    disabled={conflictBusyTargetId !== null}
                                    onClick={() =>
                                      void handleResolveConflict(targetId, title, cand.id, false)
                                    }
                                  >
                                    {t("items.conflictKeepOne")}
                                  </Button>
                                </div>
                              ))}
                            </div>
                            <Button
                              type="button"
                              variant="outline"
                              size="xs"
                              disabled={conflictBusyTargetId !== null}
                              onClick={() => void handleResolveConflict(targetId, title, null, true)}
                            >
                              {t("items.conflictKeepAll")}
                            </Button>
                          </div>
                        );
                      })}
                    </div>
                  )}

                  {/* Streaming live preview */}
                  {streamText && (
                    <div className="space-y-1 rounded-md border bg-muted/30 p-2.5 text-xs">
                      <p className="font-medium text-primary">{t("run.streamingTitle")}</p>
                      <div className="max-h-48 overflow-y-auto whitespace-pre-wrap leading-relaxed [overflow-wrap:anywhere]">
                        {streamText}
                      </div>
                    </div>
                  )}

                  {/* Output blocks */}
                  {group.outputs.map((output) => {
                    const liveBlock = liveBlocksById.get(output.blockId);
                    const displayText =
                      output.applied && liveBlock ? liveBlock.content : output.text;
                    const isEditing = editingBlockId === output.blockId;
                    const needsManualApply =
                      !output.applied &&
                      !run.summary.styleDeleted &&
                      output.source !== "conflict" &&
                      output.source !== "empty";
                    const draftKey = `${run.summary.runId}:${output.targetId}`;
                    const applyText = applyDrafts[draftKey] ?? output.text;
                    const differsFromOriginal =
                      Boolean(liveBlock) && output.applied && liveBlock!.content !== output.text;
                    const compareOpen = compareOpenIds.has(output.blockId);
                    const alreadyOutputLocked = furnace.recipe.outputLocks.some(
                      (l) => l.targetId === output.targetId && l.runId === run.summary.runId,
                    );

                    return (
                      <article
                        key={`${output.targetId}:${output.blockId}`}
                        className="space-y-2 rounded-md border bg-background p-2.5"
                      >
                        <div className="flex flex-wrap items-center justify-between gap-1.5">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <h3 className="text-xs font-semibold text-foreground">{output.title}</h3>
                            <Badge variant="secondary" className="h-4.5 px-1.5 text-[10px] font-normal">
                              {t(`run.source.${output.source}`)}
                            </Badge>
                            <Badge
                              variant={output.applied ? "outline" : "destructive"}
                              className="h-4.5 px-1.5 text-[10px] font-normal"
                            >
                              {output.applied ? t("run.appliedBadge") : t("run.notAppliedBadge")}
                            </Badge>
                          </div>

                          {!run.summary.styleDeleted && output.source !== "conflict" && output.source !== "empty" && (
                            <div className="flex flex-wrap items-center gap-1">
                              {output.applied && liveBlock && !isEditing && (
                                <Button
                                  type="button"
                                  variant="ghost"
                                  size="xs"
                                  onClick={() => {
                                    setEditingBlockId(liveBlock.id);
                                    setEditDraft(liveBlock.content);
                                  }}
                                >
                                  <Pencil className="size-3" />
                                  <span>{t("run.editBlock")}</span>
                                </Button>
                              )}
                              {runStyle && (
                                <Button
                                  type="button"
                                  variant="ghost"
                                  size="xs"
                                  onClick={() =>
                                    setAdjustState({
                                      open: true,
                                      scopeMode: "block",
                                      targetBlockIds: [output.blockId],
                                    })
                                  }
                                >
                                  <Sparkles className="size-3 text-primary" />
                                  <span>{t("run.adjustBlock")}</span>
                                </Button>
                              )}
                              <BlockedActionButton
                                type="button"
                                variant={alreadyOutputLocked ? "secondary" : "ghost"}
                                size="xs"
                                busy={lockingTargetId !== null}
                                blockedReason={
                                  !displayText.trim() ? t("errors.run_has_no_output") : null
                                }
                                title={
                                  alreadyOutputLocked
                                    ? t("run.unlockOutputBlock")
                                    : t("run.lockOutputBlock")
                                }
                                onClick={() => void handleLockBlock(output, alreadyOutputLocked)}
                              >
                                {lockingTargetId === output.targetId ? (
                                  <Loader2 className="size-3 motion-safe:animate-spin" />
                                ) : (
                                  <Lock className="size-3" />
                                )}
                                <span>
                                  {alreadyOutputLocked
                                    ? t("run.outputAlreadyLocked")
                                    : t("run.lockOutputBlock")}
                                </span>
                              </BlockedActionButton>
                            </div>
                          )}
                        </div>

                        {/* Lock check issues */}
                        {output.issues.length > 0 && (
                          <div
                            role="alert"
                            className="space-y-1 rounded-md border border-amber-500/60 bg-amber-500/10 p-2 text-xs text-amber-900 dark:text-amber-200"
                          >
                            <p className="flex items-center gap-1 font-semibold">
                              <AlertTriangle className="size-3.5 shrink-0" />
                              <span>{t("run.lockIssuesTitle", { count: output.issues.length })}</span>
                            </p>
                            <ul className="list-disc space-y-0.5 pl-4 text-[11px]">
                              {output.issues.map((issue, idx) => (
                                <li key={`${issue.marker}-${idx}`} className="[overflow-wrap:anywhere]">
                                  {formatLockIssue(issue, t)}
                                </li>
                              ))}
                            </ul>
                          </div>
                        )}

                        {/* Unapplied output editor -> applyOutput */}
                        {needsManualApply ? (
                          <div className="space-y-2">
                            <p className="text-[11px] text-muted-foreground">
                              {t("run.editAndApplyHint")}
                            </p>
                            <Textarea
                              rows={Math.min(10, Math.max(4, applyText.split("\n").length + 1))}
                              value={applyText}
                              aria-label={output.title}
                              onChange={(event) =>
                                setApplyDrafts((prev) => ({
                                  ...prev,
                                  [draftKey]: event.target.value,
                                }))
                              }
                              className="text-xs leading-relaxed"
                            />
                            <div className="flex justify-end">
                              <Button
                                type="button"
                                size="xs"
                                disabled={applyingTargetId !== null}
                                onClick={() => void handleApplyOutput(output)}
                              >
                                {applyingTargetId === output.targetId ? (
                                  <Loader2 className="size-3.5 motion-safe:animate-spin" />
                                ) : (
                                  <Check className="size-3.5" />
                                )}
                                <span>
                                  {applyingTargetId === output.targetId
                                    ? t("run.applying")
                                    : t("run.applyOutput")}
                                </span>
                              </Button>
                            </div>
                          </div>
                        ) : isEditing ? (
                          <div className="space-y-2">
                            <Textarea
                              rows={Math.min(12, Math.max(4, editDraft.split("\n").length + 1))}
                              value={editDraft}
                              aria-label={output.title}
                              onChange={(event) => setEditDraft(event.target.value)}
                              className="text-xs leading-relaxed"
                            />
                            <div className="flex justify-end gap-1.5">
                              <Button
                                type="button"
                                variant="outline"
                                size="xs"
                                disabled={savingBlockId !== null}
                                onClick={() => setEditingBlockId(null)}
                              >
                                {t("run.cancelEdit")}
                              </Button>
                              <Button
                                type="button"
                                size="xs"
                                disabled={savingBlockId !== null}
                                onClick={() => void handleSaveBlockEdit(output)}
                              >
                                {savingBlockId === output.blockId ? (
                                  <Loader2 className="size-3.5 motion-safe:animate-spin" />
                                ) : (
                                  <Save className="size-3.5" />
                                )}
                                <span>{t("run.saveBlock")}</span>
                              </Button>
                            </div>
                          </div>
                        ) : (
                          <div className="space-y-1.5">
                            <div className="whitespace-pre-wrap text-xs leading-relaxed text-foreground [overflow-wrap:anywhere]">
                              {displayText}
                            </div>

                            {differsFromOriginal && (
                              <div>
                                <button
                                  type="button"
                                  onClick={() =>
                                    setCompareOpenIds((prev) => {
                                      const next = new Set(prev);
                                      if (next.has(output.blockId)) next.delete(output.blockId);
                                      else next.add(output.blockId);
                                      return next;
                                    })
                                  }
                                  className="text-[11px] font-medium text-primary hover:underline"
                                >
                                  {compareOpen
                                    ? t("run.hideOriginal")
                                    : t("run.compareOriginal")}
                                </button>
                                {compareOpen && (
                                  <div className="mt-1.5 rounded-md border border-dashed bg-muted/35 p-2 text-xs">
                                    <p className="mb-1 text-[11px] font-medium text-muted-foreground">
                                      {t("run.originalOutputLabel")}
                                    </p>
                                    <div className="whitespace-pre-wrap leading-relaxed text-muted-foreground [overflow-wrap:anywhere]">
                                      {output.text}
                                    </div>
                                  </div>
                                )}
                              </div>
                            )}
                          </div>
                        )}
                      </article>
                    );
                  })}

                  {/* Unassigned / interrupted residual output */}
                  {group.unassignedText.trim().length > 0 && (
                    <div className="space-y-1 rounded-md border border-dashed bg-muted/30 p-2.5 text-xs">
                      <div className="flex items-center justify-between gap-2">
                        <span className="font-medium text-muted-foreground">
                          {t("run.unassignedOutputTitle")}
                        </span>
                        <Button
                          type="button"
                          variant="ghost"
                          size="xs"
                          onClick={() => {
                            void copyTextToClipboard(group.unassignedText).then(() =>
                              toast.success(td("library.copiedToast")),
                            );
                          }}
                        >
                          <Copy className="size-3" />
                          <span>{td("reader.copyAll")}</span>
                        </Button>
                      </div>
                      <div className="max-h-48 overflow-y-auto whitespace-pre-wrap leading-relaxed [overflow-wrap:anywhere]">
                        {group.unassignedText}
                      </div>
                    </div>
                  )}
                </section>
              );
            })}
          </div>

          {/* Run-level actions bar */}
          <div className="flex flex-wrap items-center gap-1.5 rounded-lg border bg-card/70 p-2.5">
            {!run.summary.styleDeleted && (
              <BlockedActionButton
                type="button"
                variant="outline"
                size="sm"
                blockedReason={
                  isRunActive
                    ? t("errors.furnace_busy")
                    : !hasAnyContent
                      ? t("errors.run_has_no_output")
                      : null
                }
                onClick={() => onOpenTrial(run.summary.runId)}
              >
                <FlaskConical className="size-3.5" />
                <span>{t("run.actions.trial")}</span>
              </BlockedActionButton>
            )}

            {runStyle && !run.summary.styleDeleted && (
              <BlockedActionButton
                type="button"
                variant="outline"
                size="sm"
                blockedReason={
                  isRunActive
                    ? t("errors.furnace_busy")
                    : !hasAnyContent
                      ? t("errors.run_has_no_output")
                      : null
                }
                onClick={() => setAdjustState({ open: true, scopeMode: "full" })}
              >
                <Sparkles className="size-3.5 text-primary" />
                <span>{t("run.actions.adjust")}</span>
              </BlockedActionButton>
            )}

            <BlockedActionButton
              type="button"
              variant="outline"
              size="sm"
              busy={rebrewBusy}
              blockedReason={isRunActive ? t("errors.furnace_busy") : null}
              onClick={() => void onRebrewSameMaterials(run.summary.runId)}
            >
              {rebrewBusy ? (
                <Loader2 className="size-3.5 motion-safe:animate-spin" />
              ) : (
                <RotateCcw className="size-3.5" />
              )}
              <span>{t("run.actions.rebrewSame")}</span>
            </BlockedActionButton>

            <BlockedActionButton
              type="button"
              variant="outline"
              size="sm"
              blockedReason={isRunActive ? t("errors.furnace_busy") : null}
              onClick={() => void onLoadRunMaterials(run.summary.runId)}
            >
              <SlidersHorizontal className="size-3.5" />
              <span>{t("run.actions.rebrewChange")}</span>
            </BlockedActionButton>

            {!run.summary.styleDeleted &&
              (run.summary.filed ? (
                <Button
                  type="button"
                  variant="secondary"
                  size="sm"
                  className={TOUCH_BTN_CLASS}
                  onClick={() => onOpenFiledStyle(run.summary.styleId)}
                >
                  <ExternalLink className="size-3.5" />
                  <span>{t("run.actions.openFiled")}</span>
                </Button>
              ) : (
                <BlockedActionButton
                  type="button"
                  variant="secondary"
                  size="sm"
                  blockedReason={
                    isRunActive
                      ? t("errors.furnace_busy")
                      : !hasAnyContent
                        ? t("errors.run_has_no_output")
                        : null
                  }
                  onClick={() => openInlineFileForm("file")}
                >
                  <Archive className="size-3.5" />
                  <span>{t("run.actions.fileToLibrary")}</span>
                </BlockedActionButton>
              ))}

            {!run.summary.styleDeleted && (
              <BlockedActionButton
                type="button"
                variant="outline"
                size="sm"
                blockedReason={
                  isRunActive
                    ? t("errors.furnace_busy")
                    : !hasAnyContent
                      ? t("errors.run_has_no_output")
                      : null
                }
                onClick={handleMergeClick}
              >
                <GitMerge className="size-3.5" />
                <span>{t("run.actions.mergeAssistant")}</span>
              </BlockedActionButton>
            )}

            <Button
              type="button"
              variant="ghost"
              size="sm"
              disabled={discardingRun || isRunActive}
              className={cn("ml-auto text-muted-foreground hover:text-destructive", TOUCH_BTN_CLASS)}
              onClick={() => void handleDiscardRun()}
            >
              <Trash2 className="size-3.5" />
              <span>{t("run.actions.discardRun")}</span>
            </Button>
          </div>
        </>
      )}
      </div>

      {/* AI Adjustment dialog for run's style */}
      {runStyle && (
        <DistillAdjustDialog
          open={adjustState.open}
          style={runStyle}
          initialScopeMode={adjustState.scopeMode}
          initialTargetBlockIds={adjustState.targetBlockIds}
          sourceCandidate={adjustState.sourceCandidate ?? null}
          onOpenChange={(open) => setAdjustState((prev) => ({ ...prev, open }))}
          onOpenSourceTab={() => {}}
          onWorkStarted={(work) => {
            setDismissedAdjustId(null);
            setActiveAdjustWork(work);
          }}
        />
      )}

      {/* Candidate review dialog for AI adjustment on run's style */}
      {runStyle && pendingCandidates.length > 0 && (
        <DistillCandidatePanel
          open={candidateOpen}
          style={runStyle}
          candidates={pendingCandidates}
          initialCandidateId={focusedCandidateId}
          currentBlocks={runStyle.blocks}
          baseVersionBlocks={null}
          onOpenChange={setCandidateOpen}
          onBeforeMutate={async () => ({
            status: "confirmed",
            style: runStyle,
            confirmedEditSeq: 0,
            confirmedBlocks: runStyle.blocks,
          })}
          onStyleUpdated={(updated) => {
            queryClient.setQueryData(DISTILL_QUERY_KEYS.style(updated.id), updated);
            onStyleUpdated(updated);
            return true;
          }}
          onStyleCreated={(created) => {
            void onRefreshLibrary();
            onOpenFiledStyle(created.id);
          }}
          onPartialConflict={(result) => {
            queryClient.setQueryData(DISTILL_QUERY_KEYS.style(result.style.id), result.style);
            onStyleUpdated(result.style);
            toast.error(t("errors.style_revision_conflict"));
          }}
          onRevisionConflict={async () => {
            await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.style(runStyle.id) });
            toast.error(t("errors.style_revision_conflict"));
          }}
          onCandidateChanged={() => {
            void queryClient.invalidateQueries({
              queryKey: DISTILL_QUERY_KEYS.candidates(runStyle.id),
            });
          }}
          onCandidateDiscarded={() => {
            void queryClient.invalidateQueries({
              queryKey: DISTILL_QUERY_KEYS.candidates(runStyle.id),
            });
          }}
          onReExtractBlock={() => {}}
          onContinueAdjustCandidate={(cand) => {
            setCandidateOpen(false);
            setAdjustState({ open: true, scopeMode: "full", sourceCandidate: cand });
          }}
          onTrialCandidate={(candId) => {
            setCandidateOpen(false);
            if (run) onOpenTrial(run.summary.runId, { candidateId: candId });
          }}
        />
      )}
    </div>
  );
}
