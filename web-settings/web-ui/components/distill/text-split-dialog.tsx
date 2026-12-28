import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import {
  AlertTriangle,
  ChevronDown,
  ChevronUp,
  Loader2,
  Merge,
  Plus,
  Scissors,
  Sparkles,
  Square,
  Trash2,
} from "lucide-react";
import { useTranslation } from "react-i18next";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Textarea } from "~/components/ui/textarea";
import { chatChoice } from "~/lib/cli-models";
import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import { createDistillOperationId, distillApi } from "@overlay/lib/distill";
import {
  BlockedActionButton,
  DistillSegmented,
  DistillSideSheet,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import {
  buildTrialModelSelection,
  describeTrialModel,
  isTrialSelectionSiwc,
  isTrialSiwcModel,
  trialModelSelectionToChoice,
} from "@overlay/lib/distill-trial";
import type { FurnaceInputPart } from "@overlay/lib/distill-furnace";
import type { DistillModelSelection } from "@overlay/lib/distill-types";
import {
  assemble,
  buildDefaultSplitTargets,
  DISTILL_SPLIT_NS,
  distillSplitApi,
  extractApiErrorCode,
  mergeAdjacentSegments,
  segments as computeSegments,
  snapSplitOffset,
  splitErrorMessageKey,
  splitSegmentAt,
  type SplitBlock,
  type SplitMode,
  type SplitSegment,
  type SplitState,
  type SplitTarget,
} from "@overlay/lib/distill-split";

export interface TextSplitDialogProps {
  text: string;
  onDone: (parts: FurnaceInputPart[]) => void;
  onDismiss: () => void;
  targets?: SplitTarget[];
  initialModel?: DistillModelSelection | null;
}

const POLL_INTERVAL_MS = 1_000;

export function TextSplitDialog({
  text,
  onDone,
  onDismiss,
  targets: targetsProp,
  initialModel = null,
}: TextSplitDialogProps) {
  const { t } = useTranslation(DISTILL_SPLIT_NS);
  const settings = useSettingsStore((s) => s.settings);

  const { data: config } = useQuery({
    queryKey: DISTILL_QUERY_KEYS.config(),
    queryFn: ({ signal }) => distillApi.getConfig({ signal }),
    staleTime: 60_000,
  });
  const { data: templates } = useQuery({
    queryKey: DISTILL_QUERY_KEYS.templates(),
    queryFn: ({ signal }) => distillApi.listTemplates({ signal }),
    enabled: !targetsProp || targetsProp.length === 0,
    staleTime: 60_000,
  });

  const targets = React.useMemo<SplitTarget[]>(() => {
    if (targetsProp && targetsProp.length > 0) return targetsProp;
    return buildDefaultSplitTargets(templates, config?.defaultTemplateId);
  }, [targetsProp, templates, config?.defaultTemplateId]);

  const [mode, setMode] = React.useState<SplitMode>("classify");
  const [modelOverride, setModelOverride] = React.useState<DistillModelSelection | null>(initialModel);
  const [showModelPicker, setShowModelPicker] = React.useState(false);

  const [operationId, setOperationId] = React.useState<string | null>(null);
  const [splitState, setSplitState] = React.useState<SplitState | null>(null);
  const [requestError, setRequestError] = React.useState<string | null>(null);
  const [submitting, setSubmitting] = React.useState(false);

  // Local editable state for CLASSIFY mode
  const [localSegments, setLocalSegments] = React.useState<SplitSegment[]>(() =>
    computeSegments(text).map((range) => ({
      start: range.start,
      end: range.end,
      target: null,
      conflicted: false,
    })),
  );
  const [classifyTab, setClassifyTab] = React.useState<"segments" | "preview">("segments");
  const [splittingIndex, setSplittingIndex] = React.useState<number | null>(null);
  const [splitCursor, setSplitCursor] = React.useState<number>(0);

  // Local editable state for REWRITE mode
  const [rewriteBlocks, setRewriteBlocks] = React.useState<SplitBlock[]>([]);
  const [showOriginalCompare, setShowOriginalCompare] = React.useState(true);

  const [unconfirmedAccepted, setUnconfirmedAccepted] = React.useState(false);
  const [showRawOutput, setShowRawOutput] = React.useState(false);

  // Keep segments synchronized if `text` prop changes before any run starts
  React.useEffect(() => {
    setLocalSegments(
      computeSegments(text).map((range) => ({
        start: range.start,
        end: range.end,
        target: null,
        conflicted: false,
      })),
    );
    setSplittingIndex(null);
  }, [text]);

  const inheritedChoice = React.useMemo(() => {
    const cfgModel = config?.defaultModel;
    if (cfgModel?.modelId) return trialModelSelectionToChoice(cfgModel);
    return chatChoice(settings);
  }, [config?.defaultModel, settings]);

  const effectiveSelection = modelOverride ?? config?.defaultModel ?? null;
  const effectiveModelId = effectiveSelection?.modelId ?? inheritedChoice.modelId ?? null;
  const hasModel = Boolean(effectiveModelId);
  const isSiwc = isTrialSelectionSiwc(settings, effectiveSelection);

  const activeChoice = modelOverride
    ? trialModelSelectionToChoice(modelOverride)
    : { modelId: null, cliEffort: null };

  const modelLabel = React.useMemo(() => {
    if (effectiveSelection?.modelId) {
      return describeTrialModel(effectiveSelection, settings, effectiveSelection.modelId);
    }
    if (inheritedChoice.modelId) {
      const built = buildTrialModelSelection(settings, inheritedChoice);
      return describeTrialModel(built, settings, inheritedChoice.modelId);
    }
    return t("distill_split_model_change");
  }, [effectiveSelection, inheritedChoice, settings, t]);

  const isRunning = splitState?.status === "running" || submitting;

  // Poll GET /api/distill/splits/{id} every 1s while running (never auto-resends POST)
  React.useEffect(() => {
    if (!operationId || splitState?.status !== "running") return;
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | null = null;

    const poll = async () => {
      try {
        const next = await distillSplitApi.get(operationId);
        if (cancelled) return;
        setSplitState(next);
        if (next.status !== "running") {
          if (next.mode === "classify" && next.segments.length > 0) {
            setLocalSegments(next.segments);
            setSplittingIndex(null);
          } else if (next.mode === "rewrite") {
            setRewriteBlocks(next.blocks);
          }
          setUnconfirmedAccepted(false);
          return;
        }
      } catch {
        // Keep polling on transient disconnect; never re-POST
      }
      if (!cancelled) {
        timer = setTimeout(() => void poll(), POLL_INTERVAL_MS);
      }
    };

    timer = setTimeout(() => void poll(), POLL_INTERVAL_MS);
    return () => {
      cancelled = true;
      if (timer) clearTimeout(timer);
    };
  }, [operationId, splitState?.status]);

  const startSplit = async () => {
    if (isRunning || text.trim().length === 0 || targets.length === 0) return;
    if (!hasModel || isSiwc) {
      setShowModelPicker(true);
      setRequestError(
        t(isSiwc ? "distill_split_err_siwc" : "distill_split_err_no_model"),
      );
      return;
    }

    const nextOpId = createDistillOperationId();
    setSubmitting(true);
    setRequestError(null);
    setUnconfirmedAccepted(false);
    setShowRawOutput(false);
    setSplittingIndex(null);

    try {
      const initial = await distillSplitApi.start({
        operationId: nextOpId,
        mode,
        text,
        targets,
        model: modelOverride,
      });
      setOperationId(nextOpId);
      setSplitState(initial);
      if (initial.status !== "running") {
        if (initial.mode === "classify" && initial.segments.length > 0) {
          setLocalSegments(initial.segments);
        } else if (initial.mode === "rewrite") {
          setRewriteBlocks(initial.blocks);
        }
      }
    } catch (error) {
      const code = extractApiErrorCode(error);
      if (
        code === "no_model" ||
        code === "model_unavailable" ||
        code === "provider_unavailable" ||
        code === "siwc_phone_chat_only" ||
        code === "cli_env_unbound"
      ) {
        setShowModelPicker(true);
      }
      setRequestError(t(splitErrorMessageKey(code)));
    } finally {
      setSubmitting(false);
    }
  };

  const stopSplit = async () => {
    if (!operationId || splitState?.status !== "running") return;
    try {
      const stopped = await distillSplitApi.stop(operationId);
      setSplitState(stopped);
    } catch {
      // Polling will reconcile if server already reached terminal state
    }
  };

  const assembledClassifyBlocks = React.useMemo(
    () => assemble(text, localSegments),
    [text, localSegments],
  );

  const segmentStats = React.useMemo(() => {
    let assigned = 0;
    let unassigned = 0;
    let conflicted = 0;
    for (const seg of localSegments) {
      if (seg.conflicted) conflicted++;
      if (seg.target !== null && seg.target >= 0 && seg.target < targets.length) {
        assigned++;
      } else {
        unassigned++;
      }
    }
    return { total: localSegments.length, assigned, unassigned, conflicted };
  }, [localSegments, targets.length]);

  const isTruncated =
    splitState?.status === "unconfirmed" &&
    splitState.errorCode === "output_truncated";
  const isUnconfirmed = splitState?.status === "unconfirmed";
  const needsExplicitConfirm =
    isUnconfirmed && splitState?.mode === mode;

  const hasAdoptableContent = React.useMemo(() => {
    if (mode === "classify") {
      return assembledClassifyBlocks.some((b) => b.text.length > 0);
    }
    return rewriteBlocks.some((b) => b.text.trim().length > 0);
  }, [mode, assembledClassifyBlocks, rewriteBlocks]);

  const canAdopt =
    !isRunning &&
    hasAdoptableContent &&
    (!needsExplicitConfirm || unconfirmedAccepted);

  const handleAdopt = () => {
    const blocks = mode === "classify" ? assembledClassifyBlocks : rewriteBlocks;
    const parts: FurnaceInputPart[] = blocks
      .filter((block) => (mode === "classify" ? block.text.length > 0 : block.text.trim().length > 0))
      .map((block) => {
        const target =
          block.target !== null && block.target >= 0 && block.target < targets.length
            ? targets[block.target]
            : null;
        return {
          title: target ? target.title : "",
          key: target ? target.key : null,
          text: block.text,
        };
      });
    if (parts.length === 0) return;
    onDone(parts);
  };

  const openSplitForSegment = (index: number) => {
    if (splittingIndex === index) {
      setSplittingIndex(null);
      return;
    }
    const seg = localSegments[index];
    if (!seg) return;
    const mid = Math.floor((seg.start + seg.end) / 2);
    const snapped = snapSplitOffset(text, seg.start, seg.end, mid);
    setSplittingIndex(index);
    setSplitCursor(snapped);
  };

  const confirmSplitAtIndex = (index: number) => {
    if (splitCursor < 0) return;
    setLocalSegments((prev) => splitSegmentAt(text, prev, index, splitCursor));
    setSplittingIndex(null);
  };

  return (
    <DistillSideSheet
      open
      onOpenChange={(open) => {
        if (!open && !isRunning) onDismiss();
      }}
      size="xl"
      dismissDisabled={isRunning}
      title={
        <>
          <Sparkles className="size-4 text-primary" />
          <span>{t("distill_split_title")}</span>
        </>
      }
      footer={
        <>
          <Button
            type="button"
            variant="outline"
            disabled={isRunning}
            className={TOUCH_BTN_CLASS}
            onClick={onDismiss}
          >
            {t("distill_split_cancel")}
          </Button>
          <BlockedActionButton
            type="button"
            busy={isRunning}
            blockedReason={
              !canAdopt
                ? needsExplicitConfirm && !unconfirmedAccepted
                  ? t("distill_split_confirm_unconfirmed")
                  : t("distill_split_empty_result")
                : null
            }
            onClick={handleAdopt}
          >
            {t(mode === "classify" ? "distill_split_adopt" : "distill_split_adopt_rewrite")}
          </BlockedActionButton>
        </>
      }
    >
        <div className="flex flex-col gap-3">
          {/* Mode selector + model entry */}
          <div className="flex flex-wrap items-center justify-between gap-2">
            <DistillSegmented
              value={mode}
              onChange={(next) => {
                if (isRunning) return;
                setMode(next as SplitMode);
                setUnconfirmedAccepted(false);
              }}
              options={[
                { value: "classify", label: t("distill_split_mode_classify") },
                { value: "rewrite", label: t("distill_split_mode_rewrite") },
              ]}
            />
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={isRunning}
              onClick={() => setShowModelPicker((v) => !v)}
            >
              <span className="max-w-48 truncate">{modelLabel}</span>
              {showModelPicker ? (
                <ChevronUp className="ml-1 size-3.5" />
              ) : (
                <ChevronDown className="ml-1 size-3.5" />
              )}
            </Button>
          </div>

          <p className="text-xs text-muted-foreground">
            {t(
              mode === "classify"
                ? "distill_split_mode_classify_hint"
                : "distill_split_mode_rewrite_hint",
            )}
          </p>

          {/* Inline model selector when missing, SIWC, or toggled open */}
          {(!hasModel || isSiwc || showModelPicker) && (
            <div className="rounded-md border bg-muted/30 p-3 space-y-2">
              {(!hasModel || isSiwc) && (
                <p className="text-xs text-destructive">
                  {t(isSiwc ? "distill_split_err_siwc" : "distill_split_model_missing")}
                </p>
              )}
              <ModelField
                label={t("distill_split_model_label")}
                choice={activeChoice}
                inherited={inheritedChoice}
                follow={t("distill_split_model_change")}
                allow={(model) => !isTrialSiwcModel(settings, model)}
                disabled={isRunning}
                onChange={(choice) => {
                  setRequestError(null);
                  setModelOverride(
                    choice.modelId ? buildTrialModelSelection(settings, choice) : null,
                  );
                }}
              />
            </div>
          )}

          {/* Action bar: Start / Stop */}
          <div className="flex flex-wrap items-center gap-2">
            {isRunning ? (
              <>
                <Button type="button" variant="destructive" size="sm" onClick={() => void stopSplit()}>
                  <Square className="mr-1.5 size-3.5" />
                  {t("distill_split_stop")}
                </Button>
                <span className="inline-flex items-center gap-1.5 text-xs text-muted-foreground">
                  <Loader2 className="size-3.5 animate-spin" />
                  {t("distill_split_running")}
                </span>
              </>
            ) : (
              <BlockedActionButton
                type="button"
                variant="secondary"
                size="sm"
                blockedReason={
                  text.trim().length === 0 || targets.length === 0
                    ? t("distill_split_empty_result")
                    : null
                }
                onClick={() => void startSplit()}
              >
                <Sparkles className="mr-1.5 size-3.5" />
                {t(splitState ? "distill_split_restart" : "distill_split_start")}
              </BlockedActionButton>
            )}
          </div>

          {/* Request error */}
          {requestError && (
            <div
              role="alert"
              className="flex items-start gap-2 rounded-md border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive"
            >
              <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
              <span>{requestError}</span>
            </div>
          )}

          {/* Terminal status notice */}
          {splitState && splitState.status !== "running" && splitState.mode === mode && (
            <div
              className={`rounded-md border px-3 py-2 text-xs space-y-2 ${
                splitState.status === "completed"
                  ? "border-border bg-muted/30 text-foreground"
                  : splitState.status === "failed"
                    ? "border-destructive/40 bg-destructive/10 text-destructive"
                    : "border-amber-500/40 bg-amber-500/10 text-foreground"
              }`}
            >
              <p>
                {splitState.status === "completed" && t("distill_split_status_completed")}
                {splitState.status === "stopped" && t("distill_split_status_stopped")}
                {splitState.status === "failed" &&
                  `${t("distill_split_status_failed")} ${t(splitErrorMessageKey(splitState.errorCode))}`}
                {isTruncated && t("distill_split_status_truncated")}
                {isUnconfirmed && !isTruncated && t("distill_split_status_unconfirmed")}
              </p>
              {needsExplicitConfirm && hasAdoptableContent && (
                <label className="flex items-center gap-2 cursor-pointer select-none font-medium">
                  <Checkbox
                    checked={unconfirmedAccepted}
                    onCheckedChange={(checked) => setUnconfirmedAccepted(checked === true)}
                  />
                  <span>{t("distill_split_confirm_unconfirmed")}</span>
                </label>
              )}
              {splitState.rawText.trim().length > 0 && (
                <div>
                  <button
                    type="button"
                    className="underline text-muted-foreground hover:text-foreground"
                    onClick={() => setShowRawOutput((v) => !v)}
                  >
                    {t("distill_split_raw_output")}
                  </button>
                  {showRawOutput && (
                    <pre className="mt-1.5 max-h-40 overflow-auto rounded bg-background/80 p-2 text-xs whitespace-pre-wrap break-words border">
                      {splitState.rawText}
                    </pre>
                  )}
                </div>
              )}
            </div>
          )}

          {/* CLASSIFY workspace: local segment editing + assembled block preview */}
          {mode === "classify" && (
            <div className="space-y-2.5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-xs text-muted-foreground">
                  {t("distill_split_summary", {
                    total: segmentStats.total,
                    assigned: segmentStats.assigned,
                    unassigned: segmentStats.unassigned,
                  })}
                  {segmentStats.conflicted > 0
                    ? t("distill_split_summary_conflict", { conflict: segmentStats.conflicted })
                    : ""}
                </span>
                <DistillSegmented
                  value={classifyTab}
                  onChange={(v) => setClassifyTab(v as "segments" | "preview")}
                  options={[
                    { value: "segments", label: t("distill_split_tab_segments") },
                    { value: "preview", label: t("distill_split_tab_preview") },
                  ]}
                />
              </div>

              {classifyTab === "segments" ? (
                <div className="space-y-2">
                  {localSegments.map((seg, index) => {
                    const slice = text.slice(seg.start, seg.end);
                    const canSplit = snapSplitOffset(text, seg.start, seg.end, Math.floor((seg.start + seg.end) / 2)) >= 0;
                    const isSplitting = splittingIndex === index;
                    const canMergeNext = index + 1 < localSegments.length && seg.end === localSegments[index + 1].start;
                    return (
                      <div
                        key={`${seg.start}-${seg.end}-${index}`}
                        className={`rounded-md border p-2.5 space-y-2 text-sm ${
                          seg.conflicted
                            ? "border-amber-500/60 bg-amber-500/5"
                            : seg.target === null
                              ? "border-dashed border-muted-foreground/40 bg-muted/20"
                              : "border-border bg-background"
                        }`}
                      >
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="text-xs font-medium text-muted-foreground">
                            {t("distill_split_segment_index", { index: index + 1 })}
                          </span>
                          {seg.conflicted && (
                            <Badge variant="outline" className="text-amber-600 border-amber-500/50 text-[11px]">
                              {t("distill_split_conflict_badge")}
                            </Badge>
                          )}
                          <select
                            aria-label={t("distill_split_target_label")}
                            className="h-7 rounded border bg-background px-2 text-xs"
                            value={seg.target === null ? "" : String(seg.target)}
                            onChange={(event) => {
                              const raw = event.target.value;
                              const nextTarget = raw === "" ? null : Number(raw);
                              setLocalSegments((prev) =>
                                prev.map((item, i) =>
                                  i === index
                                    ? { ...item, target: nextTarget, conflicted: false }
                                    : item,
                                ),
                              );
                            }}
                          >
                            <option value="">{t("distill_split_unassigned")}</option>
                            {targets.map((target, tIdx) => (
                              <option key={`${target.key ?? "c"}-${tIdx}`} value={String(tIdx)}>
                                {target.title}
                              </option>
                            ))}
                          </select>
                          <div className="ml-auto flex items-center gap-1">
                            <Button
                              type="button"
                              variant="ghost"
                              size="sm"
                              className="h-7 px-2 text-xs"
                              disabled={!canSplit}
                              onClick={() => openSplitForSegment(index)}
                            >
                              <Scissors className="mr-1 size-3" />
                              {t("distill_split_split_action")}
                            </Button>
                            {canMergeNext && (
                              <Button
                                type="button"
                                variant="ghost"
                                size="sm"
                                className="h-7 px-2 text-xs"
                                onClick={() => {
                                  setLocalSegments((prev) => mergeAdjacentSegments(prev, index));
                                  setSplittingIndex(null);
                                }}
                              >
                                <Merge className="mr-1 size-3" />
                                {t("distill_split_merge_next")}
                              </Button>
                            )}
                          </div>
                        </div>

                        <pre className="font-sans text-xs whitespace-pre-wrap break-words bg-muted/20 rounded px-2 py-1.5">
                          {slice}
                        </pre>

                        {isSplitting && (
                          <div className="rounded border bg-muted/30 p-2 space-y-2 text-xs">
                            {splitCursor < 0 ? (
                              <p className="text-muted-foreground">{t("distill_split_split_unavailable")}</p>
                            ) : (
                              <>
                                <div className="flex items-center justify-between gap-2">
                                  <span>
                                    {t("distill_split_split_pos", {
                                      pos: splitCursor - seg.start,
                                      total: seg.end - seg.start,
                                    })}
                                  </span>
                                  <div className="flex items-center gap-1">
                                    <Button
                                      type="button"
                                      size="sm"
                                      variant="outline"
                                      className="h-6 px-2 text-xs"
                                      onClick={() => setSplittingIndex(null)}
                                    >
                                      {t("distill_split_cancel")}
                                    </Button>
                                    <Button
                                      type="button"
                                      size="sm"
                                      className="h-6 px-2 text-xs"
                                      onClick={() => confirmSplitAtIndex(index)}
                                    >
                                      {t("distill_split_split_confirm")}
                                    </Button>
                                  </div>
                                </div>
                                <input
                                  type="range"
                                  className="w-full"
                                  min={seg.start + 1}
                                  max={seg.end - 1}
                                  value={splitCursor}
                                  onChange={(event) => {
                                    const snapped = snapSplitOffset(
                                      text,
                                      seg.start,
                                      seg.end,
                                      Number(event.target.value),
                                    );
                                    if (snapped >= 0) setSplitCursor(snapped);
                                  }}
                                />
                                <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                                  <div className="rounded border bg-background p-1.5">
                                    <div className="text-[11px] text-muted-foreground mb-1">
                                      {t("distill_split_split_first")}
                                    </div>
                                    <pre className="font-sans whitespace-pre-wrap break-words max-h-24 overflow-auto">
                                      {text.slice(seg.start, splitCursor)}
                                    </pre>
                                  </div>
                                  <div className="rounded border bg-background p-1.5">
                                    <div className="text-[11px] text-muted-foreground mb-1">
                                      {t("distill_split_split_second")}
                                    </div>
                                    <pre className="font-sans whitespace-pre-wrap break-words max-h-24 overflow-auto">
                                      {text.slice(splitCursor, seg.end)}
                                    </pre>
                                  </div>
                                </div>
                              </>
                            )}
                          </div>
                        )}
                      </div>
                    );
                  })}
                </div>
              ) : (
                <div className="space-y-2.5">
                  {assembledClassifyBlocks.map((block, index) => {
                    const target =
                      block.target !== null && block.target >= 0 && block.target < targets.length
                        ? targets[block.target]
                        : null;
                    return (
                      <div
                        key={`${block.target ?? "unassigned"}-${index}`}
                        className={`rounded-md border p-2.5 space-y-1 ${
                          target === null ? "border-dashed bg-muted/20" : "bg-background"
                        }`}
                      >
                        <div className="text-xs font-medium">
                          {target ? target.title : t("distill_split_unassigned")}
                        </div>
                        <pre className="font-sans text-xs whitespace-pre-wrap break-words">
                          {block.text}
                        </pre>
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          )}

          {/* REWRITE workspace: editable blocks alongside original draft comparison */}
          {mode === "rewrite" && (
            <div className="space-y-2.5">
              <div className="flex items-center justify-between gap-2">
                <span className="text-xs font-medium">{t("distill_split_rewritten_heading")}</span>
                <div className="flex items-center gap-1.5">
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    className="h-7 px-2 text-xs"
                    onClick={() => setShowOriginalCompare((v) => !v)}
                  >
                    {t("distill_split_tab_compare")}
                  </Button>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    className="h-7 px-2 text-xs"
                    onClick={() =>
                      setRewriteBlocks((prev) => [...prev, { target: null, text: "" }])
                    }
                  >
                    <Plus className="mr-1 size-3" />
                    {t("distill_split_add_block")}
                  </Button>
                </div>
              </div>

              <div className={showOriginalCompare ? "grid grid-cols-1 md:grid-cols-2 gap-3" : "space-y-2.5"}>
                <div className="space-y-2.5">
                  {rewriteBlocks.length === 0 ? (
                    <p className="text-xs text-muted-foreground rounded-md border border-dashed p-3">
                      {t("distill_split_empty_result")}
                    </p>
                  ) : (
                    rewriteBlocks.map((block, index) => (
                      <div key={index} className="rounded-md border p-2.5 space-y-2">
                        <div className="flex items-center justify-between gap-2">
                          <select
                            aria-label={t("distill_split_target_label")}
                            className="h-7 rounded border bg-background px-2 text-xs"
                            value={block.target === null ? "" : String(block.target)}
                            onChange={(event) => {
                              const raw = event.target.value;
                              const nextTarget = raw === "" ? null : Number(raw);
                              setRewriteBlocks((prev) =>
                                prev.map((item, i) =>
                                  i === index ? { ...item, target: nextTarget } : item,
                                ),
                              );
                            }}
                          >
                            <option value="">{t("distill_split_unassigned")}</option>
                            {targets.map((target, tIdx) => (
                              <option key={`${target.key ?? "c"}-${tIdx}`} value={String(tIdx)}>
                                {target.title}
                              </option>
                            ))}
                          </select>
                          <Button
                            type="button"
                            variant="ghost"
                            size="sm"
                            className="h-7 px-2 text-xs text-muted-foreground hover:text-destructive"
                            onClick={() =>
                              setRewriteBlocks((prev) => prev.filter((_, i) => i !== index))
                            }
                          >
                            <Trash2 className="size-3.5" />
                          </Button>
                        </div>
                        <Textarea
                          className="min-h-24 text-xs"
                          value={block.text}
                          onChange={(event) => {
                            const nextText = event.target.value;
                            setRewriteBlocks((prev) =>
                              prev.map((item, i) =>
                                i === index ? { ...item, text: nextText } : item,
                              ),
                            );
                          }}
                        />
                      </div>
                    ))
                  )}
                </div>

                {showOriginalCompare && (
                  <div className="rounded-md border bg-muted/20 p-2.5 space-y-1.5">
                    <div className="text-xs font-medium text-muted-foreground">
                      {t("distill_split_original_heading")}
                    </div>
                    <pre className="font-sans text-xs whitespace-pre-wrap break-words max-h-96 overflow-auto">
                      {text}
                    </pre>
                  </div>
                )}
              </div>
            </div>
          )}
        </div>
    </DistillSideSheet>
  );
}
