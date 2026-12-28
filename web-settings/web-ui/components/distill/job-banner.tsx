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
import { Progress } from "~/components/ui/progress";
import { copyTextToClipboard } from "~/lib/clipboard";
import { isCliModel } from "~/lib/cli-models";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import {
  distillApi,
  extractDistillErrorInfo,
  isDistillJobActive,
} from "@overlay/lib/distill";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import {
  DistillSideSheet,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import type {
  DistillBatch,
  DistillBatchStatus,
  DistillJob,
  DistillJobBannerProps,
  DistillJobRetryActionOptions,
  DistillJobSourceCoverage,
  DistillJobStatus,
  DistillJobUsage,
  DistillReceiptStatus,
} from "@overlay/lib/distill-types";
import { formatCharCount } from "./book-contents-dialog";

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
        "模型未返回可见正文，草稿已保留，可更换模型或换种方式重试。",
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
    case "source_unavailable":
      base = t("book.textUnavailable");
      break;
    case "material_conflict":
      base = t("book.conflictRefreshed");
      break;
    case "book_unsupported":
      base = t("book.errorUnsupported");
      break;
    case "book_encrypted":
      base = t("book.errorEncrypted");
      break;
    case "book_too_large":
      base = t("book.errorTooLarge");
      break;
    case "book_damaged":
      base = t("book.errorDamaged");
      break;
    case "book_empty":
      base = t("book.errorEmpty");
      break;
    case "job_already_active":
      base = t("job.running");
      break;
    case "batch_unconfirmed":
      base = t("job.errorBatchUnconfirmed");
      break;
    case "ranges_need_review":
      base = t("job.errorRangesNeedReview");
      break;
    case "selection_work_invalid":
      base = t("job.errorSelectionWorkInvalid");
      break;
    case "invalid_material_mode":
      base = t("job.errorInvalidMaterialMode");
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

  if (typeof httpStatus === "number" && httpStatus > 0) {
    return t("job.errorWithCode", { message: base, code: `HTTP ${httpStatus}` });
  }
  return base;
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

const BATCH_ROW_HEIGHT = 54;
const BATCH_OVERSCAN = 6;
const NO_BATCHES: readonly DistillBatch[] = [];
const NO_SOURCES: readonly DistillJobSourceCoverage[] = [];
const SYNTHESIS_LEVEL = 1000;
const CONSOLIDATION_LEVEL = SYNTHESIS_LEVEL + 1;

function batchStatusLabel(t: TFunction<"distill">, status: DistillBatchStatus): string {
  switch (status) {
    case "pending":
      return t("job.batchStatusPending");
    case "running":
      return t("job.batchStatusRunning");
    case "done":
      return t("job.batchStatusDone");
    case "failed":
      return t("job.batchStatusFailed");
    case "unconfirmed":
      return t("job.batchStatusUnconfirmed");
  }
}

function batchStatusToneClass(status: DistillBatchStatus): string {
  switch (status) {
    case "done":
      return "border-emerald-500/40 text-emerald-700 dark:text-emerald-300";
    case "running":
      return "border-primary/40 text-primary";
    case "failed":
      return "border-destructive/40 text-destructive";
    case "unconfirmed":
      return "border-amber-500/40 text-amber-700 dark:text-amber-300";
    default:
      return "text-muted-foreground";
  }
}

function formatBatchTitleRange(
  batch: DistillBatch,
  index: number,
  t: TFunction<"distill">,
): string {
  const first = batch.firstTitle.trim();
  const last = batch.lastTitle.trim();
  if (!first && !last) return t("job.batchNumber", { index: index + 1 });
  if (!last || first === last) return first || last;
  if (!first) return last;
  return t("job.batchRange", { first, last });
}

function VirtualizedBatchList({
  batches,
  showMaterialTitle,
  isZh,
}: {
  batches: readonly DistillBatch[];
  showMaterialTitle: boolean;
  isZh: boolean;
}) {
  const { t } = useTranslation("distill");
  const scrollRef = React.useRef<HTMLDivElement>(null);
  const [scrollTop, setScrollTop] = React.useState(0);
  const [viewportHeight, setViewportHeight] = React.useState(260);

  React.useLayoutEffect(() => {
    const el = scrollRef.current;
    if (!el) return;
    const update = () => {
      if (el.clientHeight > 0) setViewportHeight(el.clientHeight);
    };
    update();
    if (typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(update);
    observer.observe(el);
    return () => observer.disconnect();
  }, []);

  const totalHeight = batches.length * BATCH_ROW_HEIGHT;
  const startIndex = Math.max(0, Math.floor(scrollTop / BATCH_ROW_HEIGHT) - BATCH_OVERSCAN);
  const endIndex = Math.min(
    batches.length,
    Math.ceil((scrollTop + viewportHeight) / BATCH_ROW_HEIGHT) + BATCH_OVERSCAN,
  );
  const visible = batches.slice(startIndex, endIndex);

  return (
    <div
      ref={scrollRef}
      onScroll={(event) => setScrollTop(event.currentTarget.scrollTop)}
      className="max-h-64 overflow-y-auto border-t border-border/60"
    >
      <div style={{ height: totalHeight, position: "relative" }}>
        {visible.map((batch, offset) => {
          const index = startIndex + offset;
          const baseRange = batch.level === CONSOLIDATION_LEVEL
            ? (isZh ? "统稿" : "Consolidate sections")
            : formatBatchTitleRange(batch, index, t);
          const titleRange =
            showMaterialTitle && batch.materialTitle?.trim()
              ? `${batch.materialTitle.trim()} · ${baseRange}`
              : baseRange;
          const usage = formatUsageSegments(t, batch.usage);
          const errorText = batch.errorCode
            ? resolveDistillErrorMessage(t, batch.errorCode, null, "job.errorGeneric", isZh)
            : null;

          return (
            <div
              key={batch.id}
              style={{
                position: "absolute",
                top: index * BATCH_ROW_HEIGHT,
                left: 0,
                right: 0,
                height: BATCH_ROW_HEIGHT,
              }}
              className="flex flex-col justify-center gap-0.5 border-b border-border/40 px-2.5 py-1.5 last:border-b-0"
            >
              <div className="flex items-center justify-between gap-2">
                <div className="flex min-w-0 flex-1 items-center gap-1.5">
                  {batch.level >= SYNTHESIS_LEVEL ? (
                    <Badge variant="secondary" className="shrink-0 px-1.5 py-0 text-[10px]">
                      {t("job.batchSynthesisBadge")}
                    </Badge>
                  ) : batch.level > 0 ? (
                    <Badge variant="secondary" className="shrink-0 px-1.5 py-0 text-[10px]">
                      {t("job.batchCondenseBadge")}
                    </Badge>
                  ) : null}
                  <span className="truncate font-medium text-foreground" title={titleRange}>
                    {titleRange}
                  </span>
                </div>
                <Badge
                  variant="outline"
                  className={cn(
                    "shrink-0 px-1.5 py-0 text-[10px] font-normal",
                    batchStatusToneClass(batch.status),
                  )}
                >
                  {batch.status === "running" && (
                    <Loader2 className="mr-0.5 size-2.5 motion-safe:animate-spin" />
                  )}
                  <span>{batchStatusLabel(t, batch.status)}</span>
                </Badge>
              </div>
              <div className="flex min-w-0 items-center gap-2 text-[11px] text-muted-foreground">
                <span className="shrink-0 tabular-nums">
                  {formatCharCount(batch.charLength, isZh)}
                </span>
                {usage.hasNumeric && (
                  <span className="truncate tabular-nums">· {usage.segments.join(" · ")}</span>
                )}
                {errorText && (
                  <span
                    className={cn(
                      "min-w-0 flex-1 truncate",
                      batch.status === "unconfirmed"
                        ? "text-amber-700 dark:text-amber-300"
                        : "text-destructive",
                    )}
                    title={errorText}
                  >
                    · {errorText}
                  </span>
                )}
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
}

export function DistillJobBanner({
  job,
  jobBrief,
  isPolling,
  reconnecting,
  bookChaptersChanged = false,
  sourceChanged = false,
  styleBlocks = null,
  onJobChanged,
  onOpenCandidate,
  onRetryNonStream,
  onRetryManual,
  onUseFinishedBatches,
  onRefreshStyle,
}: DistillJobBannerProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");
  const settings = useSettingsStore((state) => state.settings);
  const [busyAction, setBusyAction] = React.useState<"pause" | "stop" | "refresh" | null>(null);
  const [outputExpanded, setOutputExpanded] = React.useState(false);
  const [batchesExpanded, setBatchesExpanded] = React.useState(false);
  const [sourcesExpanded, setSourcesExpanded] = React.useState(false);
  const [unconfirmedDialogMode, setUnconfirmedDialogMode] = React.useState<
    "manual" | "non_stream" | null
  >(null);
  const [unconfirmedDialogCount, setUnconfirmedDialogCount] = React.useState(0);
  const [unconfirmedDialogIsSingleOrFinal, setUnconfirmedDialogIsSingleOrFinal] =
    React.useState(false);
  const [submittingRetry, setSubmittingRetry] = React.useState(false);

  const [dismissed, setDismissed] = React.useState<string | null>(null);
  const jobId = job?.id ?? jobBrief?.jobId ?? null;
  const rawStatus = job?.status ?? jobBrief?.status ?? null;

  React.useEffect(() => {
    setUnconfirmedDialogMode(null);
  }, [jobId]);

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

  const batches = job?.batches && job.batches.length > 0 ? job.batches : NO_BATCHES;
  const sources = job?.sources && job.sources.length > 0 ? job.sources : NO_SOURCES;
  const uncoveredBlockIds = job?.uncoveredBlockIds ?? [];
  const isBatched = batches.length > 0;
  const professional = job?.templateSnapshot?.tier === "professional";
  const progressBatches = professional ? batches : batches.filter((b) => b.level === 0);
  const higherLevelBatches = isBatched ? batches.filter((b) => b.level > 0) : NO_BATCHES;
  const progressTotal = progressBatches.length;
  const progressDone = progressBatches.reduce((sum, b) => sum + (b.status === "done" ? 1 : 0), 0);
  const allBatchesDone = progressTotal > 0 && progressDone === progressTotal;
  const runningBatchIndex = progressBatches.findIndex((b) => b.status === "running");
  const runningHigher = higherLevelBatches.some((b) => b.status === "running");
  const anyBatchRunning = batches.some((b) => b.status === "running");
  const unconfirmedCount = batches.reduce(
    (sum, b) => sum + (b.status === "unconfirmed" || (!active && b.status === "running") ? 1 : 0),
    0,
  );
  const isFinalOrSingleUnconfirmed = needsConfirm && (!isBatched || unconfirmedCount === 0);
  const batchProgressPercent = progressTotal > 0 ? Math.round((progressDone / progressTotal) * 100) : 0;

  const receiptStatus = normalizeReceiptStatus(
    job?.inputReceiptStatus ?? jobBrief?.inputReceiptStatus,
  );
  // Strictly respect server-computed `fullTextCompleted` so sampled/excerpted/gapped/unverified runs never claim full completion.
  const showFullProcessed = status === "completed" && job?.fullTextCompleted === true;

  const uncoveredBlockNames = React.useMemo(() => {
    if (uncoveredBlockIds.length === 0) return [];
    const byId = new Map<string, { key?: string | null; title: string }>();
    for (const block of styleBlocks ?? []) {
      byId.set(block.id, { key: block.key, title: block.title });
    }
    for (const expected of job?.expectedBlocks ?? []) {
      if (!byId.has(expected.blockId)) {
        byId.set(expected.blockId, { key: expected.key, title: expected.title });
      }
    }
    return uncoveredBlockIds.map((id) => {
      const matched = byId.get(id);
      return matched ? resolveBlockDisplayTitle(matched, t) : id;
    });
  }, [job?.expectedBlocks, styleBlocks, t, uncoveredBlockIds]);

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

  const showUseFinishedButton =
    Boolean(onUseFinishedBatches) &&
    isBatched &&
    !active &&
    status !== "completed" &&
    status !== "partial" &&
    progressDone > 0 &&
    progressDone < progressTotal;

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
      toast.info(isBatched ? t("job.batchPausingNote") : t("job.pauseNote"));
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

  const handleTriggerRetry = async (
    mode: "manual" | "non_stream",
    options?: DistillJobRetryActionOptions,
  ) => {
    const handler = mode === "non_stream" ? onRetryNonStream : onRetryManual;
    if (!handler || submittingRetry) return;
    const needsBatchUnconfirmedDialog = isBatched && unconfirmedCount > 0;
    const needsSingleUnconfirmedDialog = isFinalOrSingleUnconfirmed;
    if (
      !options?.resendUnconfirmed &&
      !options?.useFinishedBatches &&
      (needsBatchUnconfirmedDialog || needsSingleUnconfirmedDialog)
    ) {
      setUnconfirmedDialogCount(needsBatchUnconfirmedDialog ? unconfirmedCount : 1);
      setUnconfirmedDialogIsSingleOrFinal(!needsBatchUnconfirmedDialog);
      setUnconfirmedDialogMode(mode);
      return;
    }
    setSubmittingRetry(true);
    try {
      const outcome = await handler(options);
      if (outcome === "batch_unconfirmed") {
        const hasBatchUnconfirmed = isBatched && unconfirmedCount > 0;
        setUnconfirmedDialogCount(hasBatchUnconfirmed ? unconfirmedCount : 1);
        setUnconfirmedDialogIsSingleOrFinal(!hasBatchUnconfirmed);
        setUnconfirmedDialogMode(mode);
      } else {
        setUnconfirmedDialogMode(null);
      }
    } finally {
      setSubmittingRetry(false);
    }
  };

  const handleTriggerUseFinished = async () => {
    if (!onUseFinishedBatches || submittingRetry) return;
    setSubmittingRetry(true);
    try {
      await onUseFinishedBatches();
      setUnconfirmedDialogMode(null);
    } finally {
      setSubmittingRetry(false);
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

  let primaryLabel: string;
  if (reconnecting) {
    primaryLabel = t("job.reconnecting");
  } else if (isBatched && active && status !== "queued" && status !== "stopping") {
    if (batches.some((b) => b.level === CONSOLIDATION_LEVEL && b.status === "running")) {
      primaryLabel = isZh ? "正在统稿" : "Consolidating sections";
    } else if (professional) {
      primaryLabel = isZh ? `请求已完成 ${progressDone} / ${progressTotal}` : `Requests completed · ${progressDone} of ${progressTotal}`;
    } else if (runningHigher) {
      primaryLabel = t("job.batchCondensing");
    } else if (allBatchesDone && !anyBatchRunning) {
      primaryLabel = t("job.batchWritingFinal");
    } else if (job?.hasStreamingPreview && !anyBatchRunning) {
      primaryLabel = t("job.batchWritingFinal");
    } else if (runningBatchIndex >= 0 || !allBatchesDone) {
      primaryLabel = t("job.batchReading", {
        current: Math.min(progressTotal, progressDone + 1),
        total: progressTotal,
      });
    } else if (higherLevelBatches.some((b) => b.status === "pending")) {
      primaryLabel = t("job.batchCondensing");
    } else {
      primaryLabel = t("job.batchWritingFinal");
    }
  } else if (isBatched && status === "paused" && progressTotal > 0) {
    primaryLabel = t("job.batchPausedProgress", { done: progressDone, total: progressTotal });
  } else if (isBatched && status === "partial" && progressTotal > 0) {
    primaryLabel = t("job.batchPartialProgress", { done: progressDone, total: progressTotal });
  } else if (showFullProcessed) {
    primaryLabel = t("job.batchFullCompleted");
  } else if (needsConfirm) {
    primaryLabel = t("job.needsConfirmTitle");
  } else {
    primaryLabel = t(`job.${status}`, { defaultValue: status });
  }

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

  const showBatchPausingNote = isBatched && active && (pauseRequested || status === "pausing");
  const showSinglePauseNote =
    !isBatched && (pauseRequested || status === "pausing" || status === "paused");
  const showBatchFinishedNoResendNote =
    isBatched &&
    !active &&
    progressDone > 0 &&
    (status === "failed" ||
      status === "stopped" ||
      status === "needs_verification" ||
      status === "truncated");
  const showFrozenRetryNote =
    !active && (bookChaptersChanged || sourceChanged) && showManualRetry;
  const dialogUnconfirmedCount =
    unconfirmedCount > 0 ? unconfirmedCount : Math.max(1, unconfirmedDialogCount);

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
            <Button
              type="button"
              variant="outline"
              size="xs"
              disabled={submittingRetry}
              onClick={() => void handleTriggerRetry("non_stream")}
            >
              <RotateCcw className="size-3" />
              <span>{t("job.retryNonStream")}</span>
            </Button>
          )}

          {showUseFinishedButton && (
            <Button
              type="button"
              variant="outline"
              size="xs"
              disabled={submittingRetry}
              onClick={() => void handleTriggerUseFinished()}
            >
              <span>{t("job.batchUseFinished")}</span>
            </Button>
          )}

          {showManualRetry && onRetryManual && (
            <Button
              type="button"
              variant="outline"
              size="xs"
              disabled={submittingRetry}
              onClick={() => void handleTriggerRetry("manual")}
            >
              <RotateCcw className="size-3" />
              <span>{isBatched ? t("job.batchContinue") : t("job.retry")}</span>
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

      {/* Batch progress bar while running */}
      {isBatched && active && progressTotal > 0 && (
        <Progress value={batchProgressPercent} className="h-1.5" />
      )}

      {/* Independent Slot A: Needs-verification recovery notice (never auto-resends) */}
      {needsConfirm && (
        <p className="text-amber-700 dark:text-amber-300">{t("job.needsConfirmDesc")}</p>
      )}

      {/* Independent Slot B: Pause intent note */}
      {showBatchPausingNote && (
        <p className="text-muted-foreground">{t("job.batchPausingNote")}</p>
      )}
      {showSinglePauseNote && (
        <p className="text-muted-foreground">{t("job.pauseNote")}</p>
      )}

      {/* Batch resume & frozen-snapshot hints */}
      {showBatchFinishedNoResendNote && (
        <p className="text-muted-foreground">
          {t("job.batchFinishedNoResend", { count: progressDone })}
        </p>
      )}
      {showFrozenRetryNote && (
        <p className="text-muted-foreground">{t("job.frozenRetryHint")}</p>
      )}

      {/* Uncovered target blocks notice (assigned mode / AI selection) */}
      {uncoveredBlockNames.length > 0 && (
        <div
          role="status"
          className="flex items-start gap-1.5 rounded-md border border-amber-500/40 bg-amber-500/10 px-2.5 py-1.5 text-amber-800 dark:text-amber-200"
        >
          <Info className="mt-0.5 size-3.5 shrink-0" />
          <p className="min-w-0 flex-1">
            {t("job.uncoveredBlocksNotice", { blocks: uncoveredBlockNames.join("、") })}
          </p>
        </div>
      )}

      {/* Per-book source coverage summary */}
      {sources.length > 0 && (
        <div className="rounded-md border border-border/70 bg-background/60">
          <button
            type="button"
            aria-expanded={sourcesExpanded}
            onClick={() => setSourcesExpanded((prev) => !prev)}
            className="flex w-full items-center justify-between gap-2 px-2.5 py-1.5 text-left font-medium text-foreground transition-colors hover:bg-accent/40"
          >
            <span className="flex min-w-0 flex-wrap items-center gap-1.5">
              <span>{t("job.sourceCoverageTitle")}</span>
              <span className="font-normal tabular-nums text-muted-foreground">
                ({sources.filter((s) => s.fullBookCovered).length} / {sources.length})
              </span>
            </span>
            {sourcesExpanded ? (
              <ChevronUp className="size-3.5 shrink-0 text-muted-foreground" />
            ) : (
              <ChevronDown className="size-3.5 shrink-0 text-muted-foreground" />
            )}
          </button>
          {sourcesExpanded && (
            <ul className="divide-y divide-border/40 border-t border-border/60">
              {sources.map((src) => (
                <li
                  key={src.materialId}
                  className="flex flex-col gap-1 px-2.5 py-1.5"
                >
                  <div className="flex flex-wrap items-center justify-between gap-1.5">
                    <span className="min-w-0 flex-1 truncate font-medium text-foreground">
                      {src.title || src.materialId}
                    </span>
                    <div className="flex shrink-0 flex-wrap items-center gap-1">
                      {src.fullBookCovered ? (
                        <Badge
                          variant="outline"
                          className="border-emerald-500/40 px-1.5 py-0 text-[10px] font-normal text-emerald-700 dark:text-emerald-300"
                        >
                          {t("job.sourceCoverageFullBadge")}
                        </Badge>
                      ) : src.isExcerpt || src.samplingMode !== "full" ? (
                        <Badge variant="outline" className="px-1.5 py-0 text-[10px] font-normal">
                          {t("job.sourceCoverageSampledBadge")}
                        </Badge>
                      ) : null}
                      {src.hasParseGaps && (
                        <Badge
                          variant="outline"
                          className="border-amber-500/50 px-1.5 py-0 text-[10px] font-normal text-amber-700 dark:text-amber-300"
                        >
                          {t("job.sourceCoverageParseGapBadge")}
                        </Badge>
                      )}
                      {src.pendingScanPages > 0 && (
                        <Badge
                          variant="outline"
                          className="border-amber-500/50 px-1.5 py-0 text-[10px] font-normal text-amber-700 dark:text-amber-300"
                        >
                          {t("job.sourceCoveragePendingOcrBadge", { count: src.pendingScanPages })}
                        </Badge>
                      )}
                    </div>
                  </div>
                  <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-[11px] tabular-nums text-muted-foreground">
                    <span>
                      {t("job.sourceCoverageReadPlanned", {
                        read: formatCharCount(src.readChars, isZh),
                        planned: formatCharCount(src.plannedChars, isZh),
                      })}
                    </span>
                    {src.totalBodyChars > 0 && (
                      <span>
                        ·{" "}
                        {t("job.sourceCoverageBody", {
                          total: formatCharCount(src.totalBodyChars, isZh),
                        })}
                      </span>
                    )}
                  </div>
                </li>
              ))}
            </ul>
          )}
        </div>
      )}

      {/* Expandable virtualized batch list */}
      {isBatched && (
        <div className="rounded-md border border-border/70 bg-background/60">
          <button
            type="button"
            aria-expanded={batchesExpanded}
            onClick={() => setBatchesExpanded((prev) => !prev)}
            className="flex w-full items-center justify-between gap-2 px-2.5 py-1.5 text-left font-medium text-foreground transition-colors hover:bg-accent/40"
          >
            <span className="flex items-center gap-1.5">
              <span>{t("job.batchViewList")}</span>
              {progressTotal > 0 && (
                <span className="font-normal tabular-nums text-muted-foreground">
                  ({progressDone} / {progressTotal})
                </span>
              )}
            </span>
            {batchesExpanded ? (
              <ChevronUp className="size-3.5 shrink-0 text-muted-foreground" />
            ) : (
              <ChevronDown className="size-3.5 shrink-0 text-muted-foreground" />
            )}
          </button>
          {batchesExpanded && (
            <VirtualizedBatchList
              batches={batches}
              showMaterialTitle={sources.length > 1}
              isZh={isZh}
            />
          )}
        </div>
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

      <DistillSideSheet
        open={unconfirmedDialogMode !== null}
        onOpenChange={(open) => {
          if (!open && !submittingRetry) setUnconfirmedDialogMode(null);
        }}
        size="sm"
        dismissDisabled={submittingRetry}
        title={t("job.batchUnconfirmedTitle")}
        description={
          unconfirmedDialogIsSingleOrFinal
            ? t("job.unconfirmedResendBody")
            : t("job.batchUnconfirmedBody", { count: dialogUnconfirmedCount })
        }
        footer={
          <>
            <Button
              type="button"
              variant="outline"
              className={TOUCH_BTN_CLASS}
              disabled={submittingRetry}
              onClick={() => setUnconfirmedDialogMode(null)}
            >
              {t("common.cancel")}
            </Button>
            {isBatched && progressDone > 0 && progressDone < progressTotal && onUseFinishedBatches && (
              <Button
                type="button"
                variant="secondary"
                className={TOUCH_BTN_CLASS}
                disabled={submittingRetry}
                onClick={() => void handleTriggerUseFinished()}
              >
                {t("job.batchUseFinished")}
              </Button>
            )}
            <Button
              type="button"
              className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
              disabled={submittingRetry}
              onClick={() => {
                if (unconfirmedDialogMode) {
                  void handleTriggerRetry(unconfirmedDialogMode, { resendUnconfirmed: true });
                }
              }}
            >
              {t("job.batchUnconfirmedResend")}
            </Button>
          </>
        }
      >
        <p className="text-xs leading-relaxed text-muted-foreground">
          {unconfirmedDialogIsSingleOrFinal
            ? t("job.unconfirmedResendBody")
            : t("job.batchUnconfirmedBody", { count: dialogUnconfirmedCount })}
        </p>
      </DistillSideSheet>
    </section>
  );
}

export default DistillJobBanner;
