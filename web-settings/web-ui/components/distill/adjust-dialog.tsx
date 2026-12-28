import * as React from "react";
import { AlertTriangle, Loader2, Lock, RefreshCw, Sparkles, Square, Unlock, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Textarea } from "~/components/ui/textarea";
import i18n from "~/i18n";
import { extractErrorMessage } from "~/lib/error";
import { createDistillOperationId } from "@overlay/lib/distill";
import {
  distillAdjustApi,
  isAdjustmentWorkActive,
  type DistillAdjustmentBlockSelection,
  type DistillAdjustmentPreview,
  type DistillAdjustmentStartRequest,
  type DistillAdjustmentWork,
} from "@overlay/lib/distill-adjust";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import {
  clearDistillLocalDraft,
  readDistillLocalDraft,
  useBeforeUnloadGuard,
  writeDistillLocalDraft,
} from "@overlay/lib/distill-state";
import type {
  DistillCandidate,
  DistillCandidateScopeMode,
  DistillCandidateSourceMode,
  DistillStyleDetail,
} from "@overlay/lib/distill-types";
import zhCN from "@overlay/locales/zh-CN/distill-adjust.json";
import enUS from "@overlay/locales/en-US/distill-adjust.json";
import {
  BlockedActionButton,
  DistillSegmented,
  DistillSideSheet,
  TOUCH_BTN_CLASS,
} from "./library-surface";

if (!i18n.hasResourceBundle("zh-CN", "distillAdjust")) {
  i18n.addResourceBundle("zh-CN", "distillAdjust", zhCN, true, true);
}
if (!i18n.hasResourceBundle("en-US", "distillAdjust")) {
  i18n.addResourceBundle("en-US", "distillAdjust", enUS, true, true);
}

export interface DistillAdjustDialogProps {
  open: boolean;
  style: DistillStyleDetail;
  initialScopeMode: DistillCandidateScopeMode;
  initialSelection?: DistillAdjustmentBlockSelection | null;
  initialTargetBlockIds?: readonly string[];
  sourceCandidate?: DistillCandidate | null;
  onOpenChange: (open: boolean) => void;
  onOpenSourceTab: () => void;
  onWorkStarted: (work: DistillAdjustmentWork) => void;
}

export function DistillAdjustDialog({
  open,
  style,
  initialScopeMode,
  initialSelection = null,
  initialTargetBlockIds,
  sourceCandidate = null,
  onOpenChange,
  onOpenSourceTab,
  onWorkStarted,
}: DistillAdjustDialogProps) {
  const { t } = useTranslation("distillAdjust");
  const { t: td } = useTranslation("distill");

  const hasSelection = Boolean(
    initialSelection &&
      (initialSelection.anchor.blockId !== initialSelection.focus.blockId ||
        initialSelection.anchor.offset !== initialSelection.focus.offset),
  );

  const draftKey = `adjust:${style.id}:${sourceCandidate?.id ?? "style"}`;
  const instructionRef = React.useRef<HTMLTextAreaElement | null>(null);
  const [scopeMode, setScopeMode] = React.useState<DistillCandidateScopeMode>(initialScopeMode);
  const [sourceMode, setSourceMode] = React.useState<DistillCandidateSourceMode>("auto");
  const [instruction, setInstruction] = React.useState("");
  const [selectedBlockIds, setSelectedBlockIds] = React.useState<string[]>([]);
  const [lockedBlockIds, setLockedBlockIds] = React.useState<string[]>([]);
  const [preview, setPreview] = React.useState<DistillAdjustmentPreview | null>(null);
  const [previewLoading, setPreviewLoading] = React.useState(false);
  const [previewStale, setPreviewStale] = React.useState(false);
  const [previewError, setPreviewError] = React.useState<string | null>(null);
  const [previewRetryTick, setPreviewRetryTick] = React.useState(0);
  const [submitting, setSubmitting] = React.useState(false);

  React.useEffect(() => {
    if (!open) return;
    setScopeMode(initialScopeMode);
    setSourceMode("auto");
    setInstruction(readDistillLocalDraft<string>(draftKey) ?? "");
    setSelectedBlockIds(
      initialTargetBlockIds && initialTargetBlockIds.length > 0
        ? initialTargetBlockIds.slice()
        : style.blocks.filter((b) => b.enabled).map((b) => b.id),
    );
    setLockedBlockIds(sourceCandidate?.adjustmentMeta?.lockedBlockIds?.slice() ?? []);
    setPreviewError(null);
  }, [draftKey, open, initialScopeMode, initialTargetBlockIds, sourceCandidate, style.blocks]);

  useBeforeUnloadGuard(open && instruction.trim().length > 0);

  const buildRequest = React.useCallback(
    (operationId: string): DistillAdjustmentStartRequest => {
      const expectedBlockRevisions: Record<string, number> = {};
      if (!sourceCandidate) {
        for (const block of style.blocks) {
          expectedBlockRevisions[block.id] = block.revision;
        }
      }
      return {
        operationId,
        styleId: style.id,
        baseStyleRevision: style.revision,
        scopeMode,
        targetBlockIds: scopeMode === "selection" ? [] : selectedBlockIds,
        selection: scopeMode === "selection" ? initialSelection : null,
        lockedBlockIds,
        instruction: instruction.trim(),
        sourceMode,
        sourceCandidateId: sourceCandidate?.id ?? null,
        expectedSourceCandidateRevision: sourceCandidate?.revision ?? null,
        expectedBlockRevisions,
      };
    },
    [
      initialSelection,
      instruction,
      lockedBlockIds,
      scopeMode,
      selectedBlockIds,
      sourceCandidate,
      sourceMode,
      style.blocks,
      style.id,
      style.revision,
    ],
  );

  const request = React.useMemo(
    () => (open ? buildRequest(createDistillOperationId()) : null),
    [open, buildRequest],
  );
  React.useEffect(() => {
    if (!request) return;
    // Keep previous preview visible while debouncing/fetching so typing does not flicker the panel.
    setPreviewStale(true);
    setPreviewError(null);
    let cancelled = false;
    const timer = setTimeout(() => {
      setPreviewLoading(true);
      void distillAdjustApi
        .previewAdjustment(style.id, request)
        .then((res) => {
          if (!cancelled) {
            setPreview(res);
            setPreviewStale(false);
            setPreviewError(null);
          }
        })
        .catch((err) => {
          if (!cancelled) {
            setPreviewStale(false);
            setPreviewError(extractErrorMessage(err, td("common.loadFailed")));
          }
        })
        .finally(() => {
          if (!cancelled) setPreviewLoading(false);
        });
    }, 180);
    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [previewRetryTick, request, style.id, td]);

  const toggleBlockSelected = (blockId: string) => {
    setSelectedBlockIds((prev) =>
      prev.includes(blockId) ? prev.filter((id) => id !== blockId) : [...prev, blockId],
    );
  };

  const toggleBlockLocked = (blockId: string) => {
    setLockedBlockIds((prev) =>
      prev.includes(blockId) ? prev.filter((id) => id !== blockId) : [...prev, blockId],
    );
  };

  const resolveIssueText = (code: string | null | undefined): string => {
    switch (code) {
      case "boundary_only_selection":
        return t("boundaryOnly");
      case "all_targets_locked":
        return t("allLocked");
      case "source_needs_review":
      case "ranges_need_review":
        return t("sourceNeedsReview");
      case "source_text_unavailable":
      case "text_unavailable":
        return t("sourceTextUnavailable");
      case "source_deleted":
      case "deleted":
        return t("sourceDeleted");
      case "no_reliable_source_scope":
      case "no_reliable_scope":
        return t("sourceNoScope");
      default:
        return t("failed");
    }
  };

  const handleStart = async () => {
    if (!instruction.trim()) {
      toast.info(t("emptyInstruction"));
      instructionRef.current?.focus();
      return;
    }
    if (!request || submitting) return;
    setSubmitting(true);
    try {
      const res = await distillAdjustApi.startAdjustment(style.id, request);
      clearDistillLocalDraft(draftKey);
      setInstruction("");
      onWorkStarted(res.work);
      onOpenChange(false);
      toast.info(t("running"));
    } catch (error) {
      toast.error(extractErrorMessage(error, t("failed")));
    } finally {
      setSubmitting(false);
    }
  };

  const scopeOptions: { value: DistillCandidateScopeMode; label: string }[] = hasSelection
    ? [
        { value: "selection", label: t("scopeSelection") },
        { value: "block", label: t("scopeBlock") },
        { value: "full", label: t("scopeFull") },
      ]
    : [
        { value: "block", label: t("scopeBlock") },
        { value: "full", label: t("scopeFull") },
      ];

  const startBlockedReason =
    instruction.trim().length === 0
      ? t("emptyInstruction")
      : previewLoading || previewStale
        ? t("updatingPreview")
        : previewError
          ? previewError
          : preview?.blockingErrorCode
            ? resolveIssueText(preview.blockingErrorCode)
            : (preview?.targets.length ?? 0) === 0
              ? t("allLocked")
              : null;

  return (
    <DistillSideSheet
      open={open}
      onOpenChange={onOpenChange}
      size="md"
      dismissDisabled={submitting}
      title={
        <>
          <Sparkles className="size-4 text-primary" />
          <span>{t("title")}</span>
          {sourceCandidate && <Badge variant="secondary">{t("fromCandidateBadge")}</Badge>}
        </>
      }
      description={t("instructionHint")}
      footer={
        <>
          <Button
            type="button"
            variant="outline"
            className={TOUCH_BTN_CLASS}
            onClick={() => onOpenChange(false)}
          >
            {td("common.cancel")}
          </Button>
          <BlockedActionButton
            type="button"
            busy={submitting}
            blockedReason={startBlockedReason}
            onBlocked={
              instruction.trim().length === 0
                ? () => instructionRef.current?.focus()
                : undefined
            }
            onClick={() => void handleStart()}
          >
            {submitting && <Loader2 className="size-4 motion-safe:animate-spin" />}
            <span>{t("start")}</span>
          </BlockedActionButton>
        </>
      }
    >
        <div className="space-y-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <DistillSegmented
              value={scopeMode}
              onChange={(val) => setScopeMode(val as DistillCandidateScopeMode)}
              options={scopeOptions}
            />
            <div className="flex items-center gap-2 text-xs text-muted-foreground">
              {(previewLoading || previewStale) && (
                <span className="inline-flex items-center gap-1">
                  <Loader2 className="size-3 motion-safe:animate-spin" />
                  <span>{t("updatingPreview")}</span>
                </span>
              )}
              {preview?.modelSelection?.modelName && (
                <span>{t("modelLabel", { model: preview.modelSelection.modelName })}</span>
              )}
            </div>
          </div>

          <div className="space-y-1.5">
            <label className="text-xs font-medium">{t("instructionLabel")}</label>
            <Textarea
              ref={instructionRef}
              rows={3}
              value={instruction}
              disabled={submitting}
              onChange={(event) => {
                const next = event.target.value;
                setInstruction(next);
                writeDistillLocalDraft(draftKey, next.trim().length > 0 ? next : undefined);
              }}
              placeholder={t("instructionHint")}
            />
          </div>

          {scopeMode === "selection" ? (
            <div className="space-y-1.5">
              {preview && preview.targets.length > 0 && (
                <>
                  <div className="text-xs font-medium text-muted-foreground">
                    {t("targetsCount", { count: preview.targets.length })}
                  </div>
                  <div className="max-h-40 space-y-1.5 overflow-y-auto">
                    {preview.targets.map((seg) => (
                      <div
                        key={seg.itemId}
                        className="rounded-md border bg-muted/30 px-2.5 py-1.5 text-xs"
                      >
                        <div className="font-semibold text-primary">
                          #{seg.part} · {seg.blockTitle}
                        </div>
                        <div className="line-clamp-3 whitespace-pre-wrap text-foreground/90">
                          {seg.editableText}
                        </div>
                      </div>
                    ))}
                  </div>
                </>
              )}
            </div>
          ) : (
            <div className="space-y-1.5">
              <div className="text-xs font-medium text-muted-foreground">{t("lockedBlocks")}</div>
              <div className="max-h-44 space-y-1 overflow-y-auto rounded-md border p-2">
                {style.blocks.map((block) => {
                  const locked = lockedBlockIds.includes(block.id);
                  const checked =
                    scopeMode === "block"
                      ? selectedBlockIds.includes(block.id) && !locked
                      : block.enabled && !locked;
                  return (
                    <div
                      key={block.id}
                      className="flex items-center justify-between gap-2 rounded px-1.5 py-1 text-xs hover:bg-muted/40"
                    >
                      <label className="flex min-w-0 flex-1 items-center gap-2">
                        {scopeMode === "block" && (
                          <Checkbox
                            checked={checked}
                            disabled={locked}
                            onCheckedChange={() => toggleBlockSelected(block.id)}
                          />
                        )}
                        <span className="truncate">{resolveBlockDisplayTitle(block, td)}</span>
                      </label>
                      <Button
                        type="button"
                        variant={locked ? "secondary" : "ghost"}
                        size="xs"
                        className="h-6 px-2 text-[11px]"
                        onClick={() => toggleBlockLocked(block.id)}
                      >
                        {locked ? <Lock className="size-3" /> : <Unlock className="size-3" />}
                        <span>{locked ? t("locked") : t("lock")}</span>
                      </Button>
                    </div>
                  );
                })}
              </div>
            </div>
          )}

          <div className="space-y-1.5">
            <div className="text-xs font-medium">{t("sourceModeLabel")}</div>
            <DistillSegmented
              value={sourceMode}
              onChange={(val) => setSourceMode(val as DistillCandidateSourceMode)}
              options={[
                { value: "auto", label: t("sourceAuto") },
                { value: "prompt_only", label: t("sourcePromptOnly") },
                { value: "with_source", label: t("sourceWithSource") },
              ]}
            />
            <p className="text-[11px] text-muted-foreground">
              {sourceMode === "auto"
                ? t("sourceAutoHint")
                : sourceMode === "prompt_only"
                  ? t("sourcePromptOnlyHint")
                  : t("sourceWithSourceHint")}
            </p>
          </div>

          {preview && preview.sources.length > 0 && (
            <div className="space-y-1.5">
              {preview.sources.map((src, idx) => {
                const isIssue = src.status !== "ready";
                return (
                  <div
                    key={`${src.materialId ?? "pasted"}-${idx}`}
                    className={
                      isIssue
                        ? "flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-2.5 py-1.5 text-xs text-destructive"
                        : "rounded-md border bg-muted/25 px-2.5 py-1.5 text-xs"
                    }
                  >
                    <span>
                      {src.title} · {isIssue ? resolveIssueText(src.status) : src.rangeSummary}
                    </span>
                    {isIssue && (
                      <div className="flex items-center gap-1.5">
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          onClick={() => {
                            onOpenChange(false);
                            onOpenSourceTab();
                          }}
                        >
                          {t("openSource")}
                        </Button>
                        <Button
                          type="button"
                          variant="secondary"
                          size="xs"
                          onClick={() => setSourceMode("prompt_only")}
                        >
                          {t("switchPromptOnly")}
                        </Button>
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          )}

          {previewError && (
            <div
              role="alert"
              className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
            >
              <span>{previewError}</span>
              <Button
                type="button"
                variant="outline"
                size="xs"
                onClick={() => setPreviewRetryTick((n) => n + 1)}
              >
                <RefreshCw className="size-3" />
                <span>{td("common.retry")}</span>
              </Button>
            </div>
          )}

          {preview?.blockingErrorCode && (
            <div
              role="alert"
              className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
            >
              <div className="flex items-center gap-1.5">
                <AlertTriangle className="size-4 shrink-0" />
                <span>{resolveIssueText(preview.blockingErrorCode)}</span>
              </div>
              {preview.canFallbackPromptOnly && (
                <Button
                  type="button"
                  variant="outline"
                  size="xs"
                  onClick={() => setSourceMode("prompt_only")}
                >
                  {t("switchPromptOnly")}
                </Button>
              )}
            </div>
          )}
        </div>
    </DistillSideSheet>
  );
}

export interface DistillAdjustBannerProps {
  work: DistillAdjustmentWork;
  onOpenCandidate: (candidateId: string) => void;
  onStop: (workId: string) => void;
  onRetry: (workId: string, nonStream?: boolean) => void;
  onDismiss: () => void;
}

export function DistillAdjustBanner({
  work,
  onOpenCandidate,
  onStop,
  onRetry,
  onDismiss,
}: DistillAdjustBannerProps) {
  const { t } = useTranslation("distillAdjust");
  const active = isAdjustmentWorkActive(work.status);
  const isError = work.status === "failed" || work.status === "needs_verification";
  const canRetry =
    work.status === "failed" || work.status === "stopped" || work.status === "needs_verification";

  const label = active
    ? t("running")
    : work.status === "completed"
      ? t("doneOpen")
      : work.status === "stopped"
        ? t("stopped")
        : work.status === "needs_verification"
          ? t("unverified")
          : t("failed");

  return (
    <div
      data-testid="distill-adjust-banner"
      className={
        isError
          ? "flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
          : "flex flex-wrap items-center justify-between gap-2 rounded-lg border border-primary/40 bg-primary/5 px-3 py-2 text-xs"
      }
    >
      <div className="flex items-center gap-2">
        {active ? (
          <Loader2 className="size-3.5 motion-safe:animate-spin text-primary" />
        ) : isError ? (
          <AlertTriangle className="size-3.5 shrink-0" />
        ) : (
          <Sparkles className="size-3.5 shrink-0 text-primary" />
        )}
        <span className="font-medium">{label}</span>
      </div>
      <div className="flex items-center gap-1.5">
        {active && (
          <Button type="button" variant="outline" size="xs" onClick={() => onStop(work.workId)}>
            <Square className="size-3" />
            <span>{t("stop")}</span>
          </Button>
        )}
        {work.status === "completed" && work.candidateId && (
          <Button
            type="button"
            size="xs"
            onClick={() => onOpenCandidate(work.candidateId!)}
          >
            <span>{t("doneOpen")}</span>
          </Button>
        )}
        {canRetry && (
          <>
            {work.canRetryNonStream && (
              <Button
                type="button"
                variant="outline"
                size="xs"
                onClick={() => onRetry(work.workId, true)}
              >
                <span>{t("retryNonStream")}</span>
              </Button>
            )}
            <Button
              type="button"
              variant="outline"
              size="xs"
              onClick={() => onRetry(work.workId, false)}
            >
              <RefreshCw className="size-3" />
              <span>{t("retry")}</span>
            </Button>
          </>
        )}
        {!active && (
          <Button type="button" variant="ghost" size="icon-sm" className="size-6" onClick={onDismiss}>
            <X className="size-3.5" />
          </Button>
        )}
      </div>
    </div>
  );
}
