import * as React from "react";
import {
  AlertTriangle,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  Copy,
  Eye,
  Info,
  Loader2,
  Pause,
  RefreshCw,
  RotateCcw,
  Square,
  XCircle,
} from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { copyTextToClipboard } from "~/lib/clipboard";
import { isCliModel } from "~/lib/cli-models";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import {
  distillApi,
  extractDistillErrorInfo,
  isDistillJobActive,
} from "@overlay/lib/distill";
import type {
  DistillJob,
  DistillJobBannerProps,
  DistillJobStatus,
  DistillJobUsage,
  DistillReceiptStatus,
} from "@overlay/lib/distill-types";

interface AgyNoticePayload {
  compacted?: boolean;
  currentSummary?: boolean;
  historySummary?: boolean;
  budgetError?: boolean;
  noAnswerRequest?: boolean;
}

type ExtendedJobFields = DistillJob & {
  agyNotices?: AgyNoticePayload | null;
  notices?: AgyNoticePayload | null;
};

const LIFECYCLE_ONLY_ERROR_CODES = new Set([
  "stopped_by_user",
  "paused_by_user",
  "process_interrupted",
  "restore_generation_changed",
]);

function l(t: TFunction<"distill">, key: string, zh: string, en: string, isZh: boolean): string {
  return t(key, { defaultValue: isZh ? zh : en });
}

/**
 * Normalize status values (accepting both canonical A statuses and web aliases) into `DistillJobStatus`.
 */
export function normalizeJobStatus(status: string | null | undefined): DistillJobStatus {
  switch ((status ?? "").toLowerCase()) {
    case "queued":
      return "queued";
    case "running":
      return "running";
    case "pausing":
      return "pausing";
    case "paused":
      return "paused";
    case "stopping":
      return "stopping";
    case "stopped":
    case "cancelled":
    case "canceled":
      return "stopped";
    case "completed":
      return "completed";
    case "partial":
      return "partial";
    case "truncated":
      return "truncated";
    case "failed":
      return "failed";
    case "needs_verification":
    case "unconfirmed":
      return "needs_verification";
    default:
      return "needs_verification";
  }
}

export function isJobActiveLike(status: string | null | undefined): boolean {
  return isDistillJobActive(normalizeJobStatus(status));
}

function normalizeReceiptStatus(
  status: string | null | undefined,
): DistillReceiptStatus | null {
  if (!status) return null;
  switch (status.toLowerCase()) {
    case "not_applicable":
      return "not_applicable";
    case "verified_full":
      return "verified_full";
    case "partial":
    case "verified_partial":
      return "partial";
    case "zero":
    case "verified_zero":
      return "zero";
    case "unverified":
      return "unverified";
    default:
      return "unverified";
  }
}

export function isStreamIncompatibleError(
  errorCode: string | null | undefined,
): boolean {
  const code = (errorCode ?? "").trim().toLowerCase();
  return (
    code === "stream_incompatible" ||
    code === "streaming_not_supported" ||
    code === "stream_not_supported" ||
    code === "sse_not_supported"
  );
}

/**
 * Map a distill reason code (+ optional HTTP status) to a localized message.
 * Covers all finite reason codes from C (`DistillErrorCodes`).
 * Never surfaces raw upstream response bodies, headers, URLs, or raw exception messages.
 */
export function resolveDistillErrorMessage(
  t: TFunction<"distill">,
  errorCode: string | null | undefined,
  httpStatus?: number | null,
  fallbackKey = "job.errorGeneric",
  isZh = true,
): string {
  const normalized = (errorCode ?? "").trim().toLowerCase();
  let base: string;
  switch (normalized) {
    case "no_model":
      base = t("source.modelUnavailable");
      break;
    case "model_unavailable":
    case "model_missing":
    case "provider_unavailable":
    case "provider_disabled":
      base = t("job.errorModelUnavailable");
      break;
    case "siwc_blocked":
    case "siwc_phone_chat_only":
    case "phone_chat_only":
      base = t("job.errorSiwcBlocked");
      break;
    case "empty_source":
      base = t("source.emptyInputHint");
      break;
    case "empty_selection":
      base = t("source.selectionEmpty");
      break;
    case "no_target_blocks":
      base = l(
        t,
        "source.selectBlocksEmpty",
        "局部提炼请至少勾选一个类块。",
        "Select at least one block for partial distillation.",
        isZh,
      );
      break;
    case "spend_limit_reached":
      base = l(
        t,
        "job.errorSpendLimit",
        "已达到提供商消费上限，未发起或已完成停止。",
        "Provider spending limit reached.",
        isZh,
      );
      break;
    case "input_too_large":
    case "context_budget_exceeded":
      base = l(
        t,
        "job.errorContextBudget",
        "本次材料超出模型上下文容量，请改选更小选区或更换更大上下文模型后重试。",
        "Input exceeds the model context window. Select a smaller excerpt or switch models and retry.",
        isZh,
      );
      break;
    case "network":
    case "network_error":
    case "network_timeout":
    case "connection_lost":
    case "timeout":
    case "connect_timeout":
    case "read_timeout":
      base = t("job.errorNetwork");
      break;
    case "stream_incompatible":
    case "streaming_not_supported":
    case "stream_not_supported":
    case "sse_not_supported":
      base = t("job.errorStreamIncompatible");
      break;
    case "truncated":
    case "max_tokens":
    case "output_truncated":
    case "model_context_window_exceeded":
      base = t("job.errorTruncated");
      break;
    case "content_filter":
    case "content_filtered":
      base = t("job.finishContentFilter");
      break;
    case "step_limit_reached":
      base = t("job.finishStepLimit");
      break;
    case "output_incomplete":
      base = t("job.finishIncomplete");
      break;
    case "unconfirmed_result":
      base = t("job.finishUnconfirmed");
      break;
    case "empty_output":
      base = l(
        t,
        "job.errorEmptyOutput",
        "模型未返回可见正文，草稿已保留，可更换模型或改用非流式重试。",
        "The model returned no visible text. Your draft is kept; retry or switch modes.",
        isZh,
      );
      break;
    case "input_partial":
      base = l(
        t,
        "job.errorInputPartial",
        "原文仅部分送达模型，请核对已获结果后决定是否重试。",
        "Only part of the source text reached the model.",
        isZh,
      );
      break;
    case "input_zero":
      base = l(
        t,
        "job.errorInputZero",
        "未检测到原文送达模型，草稿已保留。",
        "No source text delivery was detected.",
        isZh,
      );
      break;
    case "cli_env_unbound":
      base = l(
        t,
        "job.errorCliUnbound",
        "Antigravity CLI 尚未绑定运行环境，请先在提供商设置中检查。",
        "Antigravity CLI environment is not bound. Check provider settings.",
        isZh,
      );
      break;
    case "cli_auth_required":
      base = l(
        t,
        "job.errorCliAuth",
        "Antigravity CLI 需要登录授权，请先在手机端完成登录后重试。",
        "Antigravity CLI sign-in is required before running.",
        isZh,
      );
      break;
    case "cli_choice_unconfirmed":
    case "cli_failed":
      base = l(
        t,
        "job.errorCliFailed",
        "Antigravity CLI 执行未完成，草稿与已获内容已保留。",
        "Antigravity CLI did not finish. Draft and received text are kept.",
        isZh,
      );
      break;
    case "rate_limited":
      base = l(
        t,
        "job.errorRateLimited",
        "请求触发提供商限流，未自动重发，请稍后手动重试。",
        "Rate limited by the provider. No automatic retry was sent; retry manually later.",
        isZh,
      );
      break;
    case "auth_error":
    case "auth_failed":
      base = l(
        t,
        "job.errorAuthFailed",
        "提供商认证失败，请检查密钥或账号配置后重试。",
        "Provider authentication failed. Check credentials and retry.",
        isZh,
      );
      break;
    case "style_revision_conflict":
    case "source_mismatch":
    case "config_conflict":
      base = t("editor.conflictTitle");
      break;
    case "job_already_active":
      base = t("job.running");
      break;
    case "http_error":
      base = l(
        t,
        "job.errorHttp",
        "模型网关返回错误状态，草稿与已获内容已保留。",
        "Model gateway returned an error status. Draft and received text are kept.",
        isZh,
      );
      break;
    case "stopped_by_user":
      base = t("job.stopped");
      break;
    case "paused_by_user":
      base = t("job.paused");
      break;
    case "process_interrupted":
    case "restore_generation_changed":
      base = t("job.needsConfirmDesc");
      break;
    default:
      base = t(fallbackKey);
      break;
  }

  const parts: string[] = [];
  if (errorCode && errorCode.trim().length > 0) {
    parts.push(errorCode.trim());
  }
  if (typeof httpStatus === "number" && httpStatus > 0) {
    parts.push(`HTTP ${httpStatus}`);
  }
  if (parts.length === 0) return base;
  return t("job.errorWithCode", { message: base, code: parts.join(" · ") });
}

export function formatDistillApiError(
  t: TFunction<"distill">,
  error: unknown,
  fallbackKey = "job.errorGeneric",
  isZh = true,
): string {
  const { errorCode, httpStatus } = extractDistillErrorInfo(error);
  return resolveDistillErrorMessage(t, errorCode, httpStatus, fallbackKey, isZh);
}

type FinishReasonCategory =
  | "stop"
  | "max_tokens"
  | "content_filter"
  | "step_limit"
  | "incomplete"
  | "unconfirmed"
  | null;

/**
 * Classify known finishReason strings matching `ai/ui/Message.kt#classifyProviderFinishReason`.
 * Unknown gateway finish values return null so they are never misclassified as truncation.
 */
function classifyFinishReason(raw: string | null | undefined): FinishReasonCategory {
  if (!raw) return null;
  const normalized = raw.trim().toLowerCase();
  if (!normalized) return null;
  switch (normalized) {
    case "stop":
    case "end_turn":
    case "normal":
    case "finished":
      return "stop";
    case "length":
    case "max_tokens":
    case "max_output_tokens":
    case "incomplete:max_output_tokens":
    case "model_context_window_exceeded":
    case "truncated":
    case "cli_output_truncated":
      return "max_tokens";
    case "content_filter":
    case "safety":
    case "recitation":
    case "blocklist":
    case "prohibited_content":
      return "content_filter";
    case "step_limit":
    case "max_steps":
      return "step_limit";
    case "incomplete":
      return "incomplete";
    case "unconfirmed":
    case "unknown":
      return "unconfirmed";
    default:
      if (normalized.includes("max_output_tokens") || normalized.includes("context_window")) {
        return "max_tokens";
      }
      return null;
  }
}

function finishReasonLabel(
  t: TFunction<"distill">,
  category: Exclude<FinishReasonCategory, null>,
): string {
  switch (category) {
    case "stop":
      return t("job.finishStop");
    case "max_tokens":
      return t("job.finishMaxTokens");
    case "content_filter":
      return t("job.finishContentFilter");
    case "step_limit":
      return t("job.finishStepLimit");
    case "incomplete":
      return t("job.finishIncomplete");
    case "unconfirmed":
      return t("job.finishUnconfirmed");
  }
}

function formatUsageSegments(
  t: TFunction<"distill">,
  usage: DistillJobUsage | null | undefined,
): { segments: string[]; hasNumeric: boolean; isPartial: boolean } {
  if (!usage) return { segments: [], hasNumeric: false, isPartial: false };
  const segments: string[] = [];
  if (typeof usage.promptTokens === "number") {
    segments.push(t("job.usageInput", { count: usage.promptTokens }));
  }
  if (typeof usage.completionTokens === "number") {
    segments.push(t("job.usageOutput", { count: usage.completionTokens }));
  }
  if (typeof usage.cachedTokens === "number") {
    segments.push(t("job.usageCached", { count: usage.cachedTokens }));
  }
  if (typeof usage.totalTokens === "number") {
    segments.push(t("job.usageTotal", { count: usage.totalTokens }));
  }
  return {
    segments,
    hasNumeric: segments.length > 0,
    isPartial: usage.state === "partial",
  };
}

export function DistillJobBanner({
  job,
  jobBrief,
  isPolling,
  reconnecting,
  onJobChanged,
  onOpenCandidate,
  onRetryNonStream,
  onRetryManual,
  onRefreshStyle,
}: DistillJobBannerProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");
  const settings = useSettingsStore((state) => state.settings);
  const [busyAction, setBusyAction] = React.useState<"pause" | "stop" | "refresh" | null>(null);
  const [outputExpanded, setOutputExpanded] = React.useState(false);

  const [dismissed, setDismissed] = React.useState<string | null>(null);
  const jobId = job?.id ?? jobBrief?.jobId ?? null;
  const rawStatus = job?.status ?? jobBrief?.status ?? null;
  if (!jobId || !rawStatus) return null;

  const extJob = (job ?? null) as ExtendedJobFields | null;
  const status = normalizeJobStatus(rawStatus);
  const active = isDistillJobActive(status);
  const dismissKey = jobId + "/" + (job?.attempt ?? jobBrief?.attempt) + "/" + status;
  if (!active && dismissed === dismissKey) return null;
  const needsConfirm = status === "needs_verification";
  const pauseRequested = Boolean(job?.pauseRequested ?? jobBrief?.pauseRequested);
  const stopRequested = Boolean(job?.stopRequested ?? jobBrief?.stopRequested);
  const errorCode = job?.errorCode ?? jobBrief?.errorCode ?? null;
  const errorHttpStatus = job?.errorHttpStatus ?? null;
  const outputConfirmed = job?.outputConfirmed ?? jobBrief?.outputConfirmed;

  const receiptStatus = normalizeReceiptStatus(
    job?.inputReceiptStatus ?? jobBrief?.inputReceiptStatus,
  );
  const rawFinishCategory = classifyFinishReason(job?.stopReason ?? job?.finishReasonRaw);
  const finishCategory: FinishReasonCategory =
    rawFinishCategory ??
    (status === "truncated"
      ? "max_tokens"
      : !active &&
          outputConfirmed === false &&
          status !== "stopped" &&
          status !== "failed" &&
          status !== "paused" &&
          !needsConfirm
        ? "unconfirmed"
        : null);

  const usageInfo = formatUsageSegments(t, job?.usage);
  const agyNotices = extJob?.agyNotices ?? extJob?.notices ?? null;
  const hasAgyCompactionNotice = Boolean(
    agyNotices && (agyNotices.compacted || agyNotices.currentSummary || agyNotices.historySummary),
  );
  const hasAgyBudgetNotice = Boolean(
    agyNotices && (agyNotices.budgetError || agyNotices.noAnswerRequest),
  );

  // Live preview clears immediately if backend stream Reset clears `streamingPreviewText` / `hasStreamingPreview`.
  const liveText = active
    ? job?.hasStreamingPreview
      ? (job.streamingPreviewText ?? "")
      : ""
    : (job?.outputText && job.outputText.length > 0
        ? job.outputText
        : (job?.streamingPreviewText ?? ""));
  const hasPartialText = liveText.length > 0;

  const hasCandidateAction =
    Boolean(onOpenCandidate) &&
    !active &&
    (Boolean(job?.candidateId) ||
      Boolean(job?.appliedToStyle) ||
      status === "completed" ||
      status === "partial" ||
      status === "truncated" ||
      hasPartialText);

  const modelConfig = job?.modelConfig;
  const isAgyJob =
    modelConfig?.providerType === "antigravity_cli" ||
    isCliModel(settings, modelConfig?.modelId);
  const normalizedErrCode = (errorCode ?? "").trim().toLowerCase();
  const showNonStreamRetry =
    Boolean(onRetryNonStream) &&
    !active &&
    !isAgyJob &&
    (job?.canRetryNonStream === true ||
      isStreamIncompatibleError(errorCode) ||
      (status === "failed" &&
        (modelConfig?.streamOverride === true ||
          (normalizedErrCode === "empty_output" && modelConfig?.streamOverride !== false))));

  const showManualRetry =
    Boolean(onRetryManual) &&
    !active &&
    (needsConfirm ||
      status === "failed" ||
      status === "truncated" ||
      status === "partial" ||
      status === "stopped" ||
      status === "paused");

  const handleStop = async () => {
    if (busyAction !== null || stopRequested) return;
    setBusyAction("stop");
    try {
      const next = await distillApi.stopJob(jobId);
      onJobChanged(next);
      void onRefreshStyle();
    } catch (error) {
      toast.error(formatDistillApiError(t, error, "job.errorGeneric", isZh));
    } finally {
      setBusyAction(null);
    }
  };

  const handlePause = async () => {
    if (busyAction !== null || pauseRequested) return;
    setBusyAction("pause");
    try {
      const next = await distillApi.pauseJob(jobId);
      onJobChanged(next);
      toast.info(t("job.pauseNote"));
    } catch (error) {
      toast.error(formatDistillApiError(t, error, "job.errorGeneric", isZh));
    } finally {
      setBusyAction(null);
    }
  };

  const handleRefresh = async () => {
    if (busyAction !== null) return;
    setBusyAction("refresh");
    try {
      const latest = await distillApi.getJob(jobId);
      onJobChanged(latest);
      await onRefreshStyle();
    } catch (error) {
      toast.error(formatDistillApiError(t, error, "job.errorNetwork", isZh));
    } finally {
      setBusyAction(null);
    }
  };

  const handleCopyPartial = async () => {
    if (!hasPartialText) return;
    try {
      await copyTextToClipboard(liveText);
      toast.success(t("library.copiedToast"));
    } catch {
      toast.error(t("library.copyFailed"));
    }
  };

  const statusToneClass =
    status === "failed"
      ? "border-destructive/40 bg-destructive/5"
      : status === "truncated" || status === "partial" || status === "paused" || needsConfirm
        ? "border-amber-500/40 bg-amber-500/5"
        : status === "completed"
          ? "border-emerald-500/35 bg-emerald-500/5"
          : "border-border bg-card/80";

  const statusIcon =
    active || isPolling || reconnecting ? (
      <Loader2 className="size-3.5 shrink-0 text-primary motion-safe:animate-spin" />
    ) : status === "completed" ? (
      <CheckCircle2 className="size-3.5 shrink-0 text-emerald-600 dark:text-emerald-400" />
    ) : status === "failed" ? (
      <XCircle className="size-3.5 shrink-0 text-destructive" />
    ) : status === "truncated" || status === "partial" || status === "paused" || needsConfirm ? (
      <AlertTriangle className="size-3.5 shrink-0 text-amber-600 dark:text-amber-400" />
    ) : (
      <Info className="size-3.5 shrink-0 text-muted-foreground" />
    );

  const primaryLabel = reconnecting
    ? t("job.reconnecting")
    : needsConfirm
      ? t("job.needsConfirmTitle")
      : t(`job.${status}`, { defaultValue: status });

  const executionMeta = [
    modelConfig?.providerName?.trim(),
    modelConfig?.modelName?.trim(),
    modelConfig?.thinkingEffort?.trim(),
    !isAgyJob && modelConfig?.streamOverride === true
      ? t("source.streamOn")
      : !isAgyJob && modelConfig?.streamOverride === false
        ? t("source.streamOff")
        : null,
  ].filter((part): part is string => Boolean(part));

  const hasExactReceiptBytes =
    typeof job?.inputRetainedBytes === "number" && typeof job?.inputTotalBytes === "number";

  const showErrorRow =
    (Boolean(errorCode) && !LIFECYCLE_ONLY_ERROR_CODES.has(normalizedErrCode)) ||
    (typeof errorHttpStatus === "number" && errorHttpStatus > 0) ||
    status === "failed";

  return (
    <section
      aria-live="polite"
      className={cn("space-y-2 rounded-lg border px-3 py-2 text-xs", statusToneClass)}
    >
      {/* Row 1: Primary status, execution target & user actions */}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex min-w-0 flex-wrap items-center gap-1.5">
          {statusIcon}
          <span className="font-medium text-foreground">{primaryLabel}</span>
          {isPolling && !reconnecting && (
            <span className="text-[11px] text-muted-foreground">{t("job.polling")}</span>
          )}
          {executionMeta.length > 0 && (
            <span className="text-[11px] text-muted-foreground">
              · {executionMeta.join(" / ")}
            </span>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          {!active && (
            <Button type="button" variant="ghost" size="xs" onClick={() => setDismissed(dismissKey)}>
              {t("common.close")}
            </Button>
          )}
          {active && (
            <>
              <Button
                type="button"
                variant="outline"
                size="xs"
                disabled={busyAction !== null || pauseRequested || status === "stopping"}
                onClick={() => void handlePause()}
              >
                <Pause className="size-3" />
                <span>{t("job.pause")}</span>
              </Button>
              <Button
                type="button"
                variant="destructive"
                size="xs"
                disabled={busyAction !== null || stopRequested || status === "stopping"}
                onClick={() => void handleStop()}
              >
                <Square className="size-3" />
                <span>{t("job.stop")}</span>
              </Button>
            </>
          )}

          {needsConfirm && (
            <Button
              type="button"
              variant="outline"
              size="xs"
              disabled={busyAction !== null}
              onClick={() => void handleRefresh()}
            >
              <RefreshCw
                className={cn("size-3", busyAction === "refresh" && "motion-safe:animate-spin")}
              />
              <span>{t("common.refresh")}</span>
            </Button>
          )}

          {showNonStreamRetry && onRetryNonStream && (
            <Button type="button" variant="outline" size="xs" onClick={onRetryNonStream}>
              <RotateCcw className="size-3" />
              <span>{t("job.retryNonStream")}</span>
            </Button>
          )}

          {showManualRetry && onRetryManual && (
            <Button type="button" variant="outline" size="xs" onClick={onRetryManual}>
              <RotateCcw className="size-3" />
              <span>{t("job.retry")}</span>
            </Button>
          )}

          {hasCandidateAction && onOpenCandidate && (
            <Button type="button" variant="default" size="xs" onClick={onOpenCandidate}>
              <Eye className="size-3" />
              <span>{job?.candidateId ? t("job.viewCandidate") : t("tabs.style")}</span>
            </Button>
          )}
        </div>
      </div>

      {/* Independent Slot A: Needs-verification recovery notice (never auto-resends) */}
      {needsConfirm && (
        <p className="text-amber-700 dark:text-amber-300">{t("job.needsConfirmDesc")}</p>
      )}

      {/* Independent Slot B: Single-batch pause intent note */}
      {(pauseRequested || status === "pausing" || status === "paused") && (
        <p className="text-muted-foreground">{t("job.pauseNote")}</p>
      )}

      {/* Independent Slot C: Localized structured error reason + optional HTTP status */}
      {showErrorRow && (
        <p role="alert" className="text-destructive">
          {resolveDistillErrorMessage(t, errorCode, errorHttpStatus, "job.errorGeneric", isZh)}
        </p>
      )}

      {/* Independent Slot C2: AGY compaction / budget transient notices (coexist with receipt & finish) */}
      {(hasAgyCompactionNotice || hasAgyBudgetNotice) && (
        <div className="space-y-1 rounded-md border border-amber-500/40 bg-amber-500/5 px-2 py-1.5 text-amber-800 dark:text-amber-200">
          {hasAgyCompactionNotice && (
            <p>
              {l(
                t,
                "job.agyCompactedNotice",
                "Antigravity 在本次处理中触发了上下文压缩或摘要提示，请对照核查已获结果。",
                "Antigravity reported context compaction or summary notices during this run.",
                isZh,
              )}
            </p>
          )}
          {hasAgyBudgetNotice && (
            <p>
              {l(
                t,
                "job.agyBudgetNotice",
                "Antigravity 报告了输入预算或回答请求受限，请缩小选区或调整模型后手动重试。",
                "Antigravity reported an input budget or response-request limit.",
                isZh,
              )}
            </p>
          )}
        </div>
      )}

      {/* Independent Slot D: Finish reason (coexists with receipt, notices & error) */}
      {finishCategory && !(status === "completed" && finishCategory === "stop") && (
        <div className="flex flex-wrap items-center gap-1.5 text-muted-foreground">
          <span className="font-medium text-foreground">{t("job.finishReasonLabel")}:</span>
          <Badge
            variant={
              finishCategory === "max_tokens" ||
              finishCategory === "content_filter" ||
              finishCategory === "incomplete" ||
              finishCategory === "unconfirmed"
                ? "outline"
                : "secondary"
            }
            className="text-[11px] font-normal"
          >
            {finishReasonLabel(t, finishCategory)}
          </Badge>
        </div>
      )}

      {/* Independent Slot E: AGY / source delivery receipt (NEVER masks other notices; unverified never blocks adoption) */}
      {receiptStatus && receiptStatus !== "not_applicable" && (
        <div className="flex flex-wrap items-start gap-1.5 rounded-md border border-border/70 bg-background/60 px-2 py-1.5">
          <span className="shrink-0 font-medium text-foreground">{t("job.receiptLabel")}:</span>
          {receiptStatus === "verified_full" && hasExactReceiptBytes ? (
            <span className="text-emerald-700 dark:text-emerald-300">
              {t("job.receiptVerifiedFull", {
                retained: job?.inputRetainedBytes,
                total: job?.inputTotalBytes,
              })}
            </span>
          ) : receiptStatus === "partial" ? (
            <span className="text-amber-700 dark:text-amber-300">
              {t("job.receiptVerifiedPartial", {
                retained: job?.inputRetainedBytes ?? 0,
                total: job?.inputTotalBytes ?? 0,
              })}
            </span>
          ) : receiptStatus === "zero" ? (
            <span className="text-amber-700 dark:text-amber-300">
              {t("job.receiptVerifiedZero", { total: job?.inputTotalBytes ?? 0 })}
            </span>
          ) : (
            <div className="min-w-0 flex-1 space-y-0.5">
              <div className="font-medium text-foreground">{t("job.receiptUnverified")}</div>
              <p className="text-[11px] text-muted-foreground">{t("job.receiptUnverifiedHint")}</p>
            </div>
          )}
        </div>
      )}

      {/* Independent Slot F: Usage (distinguishes explicit 0 vs partial vs unknown) */}
      {job && (usageInfo.hasNumeric || (!active && status !== "queued")) && (
        <div className="flex flex-wrap items-center gap-1.5 text-[11px] text-muted-foreground">
          <span className="font-medium text-foreground">{t("job.usageLabel")}:</span>
          {usageInfo.hasNumeric ? (
            <>
              <span>{usageInfo.segments.join(" · ")}</span>
              {usageInfo.isPartial && (
                <Badge variant="outline" className="text-[10px] font-normal">
                  {t("job.usagePartial")}
                </Badge>
              )}
            </>
          ) : (
            <span>{t("job.usageUnknown")}</span>
          )}
        </div>
      )}

      {/* Independent Slot G: Retained / streaming plain text preview + Copy (clears immediately on Reset) */}
      {hasPartialText && (
        <div className="space-y-1.5 rounded-md border bg-background/70 p-2">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="text-[11px] text-muted-foreground">
              {!active && status !== "completed"
                ? t("job.partialKeptHint")
                : t("common.chars", { count: liveText.length })}
            </span>
            <div className="flex items-center gap-1">
              <Button
                type="button"
                variant="ghost"
                size="xs"
                onClick={() => void handleCopyPartial()}
              >
                <Copy className="size-3" />
                <span>{t("common.copy")}</span>
              </Button>
              {liveText.length > 260 && (
                <Button
                  type="button"
                  variant="ghost"
                  size="xs"
                  onClick={() => setOutputExpanded((prev) => !prev)}
                >
                  {outputExpanded ? (
                    <ChevronUp className="size-3" />
                  ) : (
                    <ChevronDown className="size-3" />
                  )}
                  <span>
                    {outputExpanded ? t("library.collapseCard") : t("library.expandCard")}
                  </span>
                </Button>
              )}
            </div>
          </div>
          <pre
            className={cn(
              "overflow-x-auto whitespace-pre-wrap break-words font-sans text-xs leading-relaxed text-foreground",
              outputExpanded ? "max-h-96 overflow-y-auto" : "max-h-28 overflow-y-auto",
            )}
          >
            {liveText}
          </pre>
        </div>
      )}
    </section>
  );
}

export default DistillJobBanner;
