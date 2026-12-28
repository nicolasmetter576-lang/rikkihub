import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import {
  AlertTriangle,
  ArrowRight,
  Ban,
  BookOpen,
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  Copy,
  Eye,
  ExternalLink,
  History,
  Layers,
  Loader2,
  Pause,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  SlidersHorizontal,
  Sparkles,
  Square,
  Star,
  Trash2,
  XCircle,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import i18n from "~/i18n";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Progress } from "~/components/ui/progress";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "~/components/ui/select";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { copyTextToClipboard } from "~/lib/clipboard";
import { isCliModel } from "~/lib/cli-models";
import { getModelDisplayName } from "~/lib/display";
import { isDistillAvailable } from "~/lib/runtime-capabilities";
import { cn } from "~/lib/utils";
import { WEB_SESSION_CHANGED_EVENT } from "~/services/api";
import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import { SettingsField } from "@overlay/components/settings/settings-ui";
import { DistillSegmented } from "./library-surface";
import {
  createDistillOperationId,
  distillApi,
  extractDistillErrorInfo,
  extractDistillSelectionConflict,
  isDistillSelectionActive,
} from "@overlay/lib/distill";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import type {
  DistillJobUsage,
  DistillMaterial,
  DistillModelSelection,
  DistillSelectionCandidate,
  DistillSelectionCandidateAdjustment,
  DistillSelectionHandoffItem,
  DistillSelectionManualAdd,
  DistillSelectionPreview,
  DistillSelectionReviewAction,
  DistillSelectionReviewMode,
  DistillSelectionReuseReport,
  DistillSelectionStartRequest,
  DistillSelectionState,
  DistillSelectionStatus,
  DistillSelectionTextSlice,
  DistillTemplateBlock,
  DistillTextRange,
} from "@overlay/lib/distill-types";
import zhCN from "@overlay/locales/zh-CN/distill-selection.json";
import enUS from "@overlay/locales/en-US/distill-selection.json";
import type { ModelChoice, ProviderModel, Settings as AppSettings } from "@overlay/types/settings";
import { formatCharCount, formatTokenCount, sectionDisplayTitle } from "./book-contents-dialog";
import type {
  DistillAiSelectionDialogProps,
  DistillAiSelectionStartContext,
  DistillAiSelectionStatusBannerProps,
} from "./distill-extension-contracts";
import {
  computeAllowedRanges,
  getMaterialSampling,
  intersectRanges,
  sumRangeChars,
} from "./distill-ranges";
import { resolveDistillErrorMessage } from "./job-banner";

const NS = "distillSelection";

if (!i18n.hasResourceBundle("zh-CN", NS)) {
  i18n.addResourceBundle("zh-CN", NS, zhCN, true, true);
}
if (!i18n.hasResourceBundle("en-US", NS)) {
  i18n.addResourceBundle("en-US", NS, enUS, true, true);
}

const POLL_BASE_MS = 1_500;
const POLL_MAX_BACKOFF_MS = 8_000;
const GENERAL_BLOCK_SENTINEL = "__general__";
const ALL_MATERIALS_SENTINEL = "__all__";
const KNOWN_SELECTION_ERROR_CODES = new Set([
  "selection_work_not_found",
  "selection_already_active",
  "selection_empty_query",
  "selection_invalid_material_mode",
  "selection_seq_conflict",
  "selection_invalid_state",
  "selection_candidate_not_found",
  "selection_range_outside_allowed",
  "selection_invalid_selector_response",
  "selection_invalid_distill_response",
  "selection_no_usable_text",
  "selection_unconfirmed_step_pending",
  "selection_handoff_failed",
]);

function isDocumentVisible(): boolean {
  return typeof document === "undefined" || document.visibilityState === "visible";
}

function isBrowserOnline(): boolean {
  return typeof navigator === "undefined" || navigator.onLine !== false;
}

function isSelectionNeedsAttention(status: DistillSelectionStatus): boolean {
  return (
    isDistillSelectionActive(status) ||
    status === "paused" ||
    status === "awaiting_review" ||
    status === "needs_verification" ||
    status === "needs_input" ||
    status === "ready"
  );
}

function isSelectionTerminal(status: DistillSelectionStatus): boolean {
  return status === "handed_off" || status === "stopped" || status === "failed";
}

function acceptMonotonicSelectionState(
  current: DistillSelectionState | null | undefined,
  incoming: DistillSelectionState,
): DistillSelectionState {
  if (!current || current.workId !== incoming.workId) return incoming;
  if (incoming.seq < current.seq) return current;
  if (incoming.seq === current.seq) {
    if (isSelectionTerminal(current.status) && isDistillSelectionActive(incoming.status)) {
      return current;
    }
    if (incoming.updatedAt < current.updatedAt) {
      return current;
    }
  }
  return incoming;
}

function upsertWorkIntoList(
  list: readonly DistillSelectionState[] | undefined,
  incoming: DistillSelectionState,
): DistillSelectionState[] {
  const existing = list ?? [];
  const idx = existing.findIndex((item) => item.workId === incoming.workId);
  if (idx === -1) {
    return [incoming, ...existing];
  }
  const merged = acceptMonotonicSelectionState(existing[idx], incoming);
  if (merged === existing[idx]) return [...existing];
  const next = [...existing];
  next[idx] = merged;
  return next;
}

function pickPrimarySelectionWork(
  works: readonly DistillSelectionState[],
): DistillSelectionState | null {
  if (works.length === 0) return null;
  const sorted = [...works].sort((a, b) => b.updatedAt - a.updatedAt);
  const attention = sorted.find((w) => isSelectionNeedsAttention(w.status));
  return attention ?? sorted[0] ?? null;
}

function findProviderAndModel(
  settings: AppSettings | null,
  modelId: string | null | undefined,
) {
  if (!settings || !modelId) return { provider: undefined, model: undefined };
  const provider = settings.providers.find((p) => p.models.some((m) => m.id === modelId));
  const model = provider?.models.find((m) => m.id === modelId);
  return { provider, model };
}

function isSiwcModel(settings: AppSettings | null, model: ProviderModel): boolean {
  if (!settings) return false;
  const overwriteType = (model.providerOverwrite as { type?: unknown } | null | undefined)?.type;
  if (overwriteType === "siwc") return true;
  const provider = settings.providers.find((p) => p.models.some((m) => m.id === model.id));
  return provider?.type === "siwc";
}

function buildModelSelection(
  settings: AppSettings | null,
  choice: ModelChoice,
  streamOverride?: boolean | null,
): DistillModelSelection | null {
  if (!choice.modelId && streamOverride == null) return null;
  const { provider, model } = findProviderAndModel(settings, choice.modelId);
  const effectiveType =
    (model?.providerOverwrite as { type?: string } | null | undefined)?.type ??
    provider?.type ??
    null;
  return {
    providerId: provider?.id ?? null,
    providerType: effectiveType,
    providerName: provider?.name ?? null,
    modelId: choice.modelId ?? null,
    modelName: model ? getModelDisplayName(model.displayName, model.modelId) : null,
    thinkingEffort: choice.cliEffort ?? null,
    streamOverride: effectiveType === "antigravity_cli" ? null : (streamOverride ?? null),
  };
}

function formatModelLabel(
  selection: DistillModelSelection | null | undefined,
  settings: AppSettings | null,
  fallback: string,
): string {
  if (!selection?.modelId && !selection?.modelName) return fallback;
  const { provider, model } = findProviderAndModel(settings, selection.modelId);
  const modelName =
    model
      ? getModelDisplayName(model.displayName, model.modelId)
      : selection.modelName?.trim() || selection.modelId?.trim() || fallback;
  const providerName = provider?.name?.trim() || selection.providerName?.trim() || "";
  const base = providerName ? `${providerName} · ${modelName}` : modelName;
  return selection.thinkingEffort ? `${base} (${selection.thinkingEffort})` : base;
}

function formatSelectionError(
  errorCode: string | null | undefined,
  httpStatus: number | null | undefined,
  tSel: TFunction<typeof NS>,
  tDistill: TFunction<"distill">,
  isZh: boolean,
): string {
  const code = errorCode?.trim() ?? "";
  if (code && KNOWN_SELECTION_ERROR_CODES.has(code)) {
    const base = tSel(`errors.${code}`);
    const suffix =
      typeof httpStatus === "number" && httpStatus > 0 ? `${code} · HTTP ${httpStatus}` : code;
    return tDistill("job.errorWithCode", { message: base, code: suffix });
  }
  return resolveDistillErrorMessage(tDistill, code || null, httpStatus, "job.errorGeneric", isZh);
}

function formatSelectionApiError(
  error: unknown,
  tSel: TFunction<typeof NS>,
  tDistill: TFunction<"distill">,
  isZh: boolean,
): string {
  const { errorCode, httpStatus } = extractDistillErrorInfo(error);
  if (!errorCode && !httpStatus) {
    return tSel("errors.generic");
  }
  return formatSelectionError(errorCode, httpStatus, tSel, tDistill, isZh);
}

function hasUsablePassages(state: DistillSelectionState): boolean {
  if (state.progress.finalChars > 0 || state.finalRanges.length > 0) return true;
  if (state.progress.approvedCount > 0 || state.progress.verifiedReadChars > 0) return true;
  return state.candidates.some((c) => c.status === "approved" || (c.isFocus && c.status !== "excluded"));
}

function statusBadgeVariant(
  status: DistillSelectionStatus,
): "default" | "secondary" | "destructive" | "outline" {
  switch (status) {
    case "failed":
      return "destructive";
    case "running":
    case "pausing":
    case "stopping":
    case "handing_off":
    case "ready":
    case "handed_off":
      return "default";
    case "awaiting_review":
    case "needs_verification":
    case "needs_input":
      return "outline";
    default:
      return "secondary";
  }
}

function statusBadgeClassName(status: DistillSelectionStatus): string {
  switch (status) {
    case "awaiting_review":
    case "needs_verification":
    case "needs_input":
      return "border-amber-500/50 bg-amber-500/10 text-amber-700 dark:text-amber-300";
    case "ready":
    case "handed_off":
      return "border-emerald-500/40 bg-emerald-600 text-white dark:bg-emerald-600";
    default:
      return "";
  }
}

function formatUsageNumbers(usage: DistillJobUsage, isZh: boolean): {
  prompt: string;
  completion: string;
  cached: string;
  total: string;
} {
  const fmt = (n: number | null | undefined) =>
    typeof n === "number" && Number.isFinite(n) ? formatTokenCount(n, isZh) : "—";
  return {
    prompt: fmt(usage.promptTokens),
    completion: fmt(usage.completionTokens),
    cached: fmt(usage.cachedTokens),
    total: fmt(usage.totalTokens),
  };
}

function formatRelativeTime(timestamp: number, isZh: boolean): string {
  if (!timestamp) return "";
  try {
    return new Intl.DateTimeFormat(isZh ? "zh-CN" : "en-US", {
      month: "2-digit",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
    }).format(new Date(timestamp));
  } catch {
    return "";
  }
}

// ---- Polling hook for a single selection work (GET only, monotonic seq, never auto-resends POST) ----

interface UseSelectionPollingOptions {
  enabled: boolean;
  styleId: string | null;
  workId: string | null;
  initialState?: DistillSelectionState | null;
  onState?: (state: DistillSelectionState) => void;
}

function useSelectionWorkPolling({
  enabled,
  styleId,
  workId,
  initialState = null,
  onState,
}: UseSelectionPollingOptions) {
  const queryClient = useQueryClient();
  const settingsStatus = useSettingsStore((s) => s.settingsStatus);

  const [state, setState] = React.useState<DistillSelectionState | null>(() =>
    initialState && (!workId || initialState.workId === workId) ? initialState : null,
  );
  const [isPolling, setIsPolling] = React.useState(false);
  const [reconnecting, setReconnecting] = React.useState(false);

  const workIdRef = React.useRef<string | null>(workId);
  workIdRef.current = workId;
  const stateRef = React.useRef<DistillSelectionState | null>(state);
  stateRef.current = state;
  const onStateRef = React.useRef(onState);
  onStateRef.current = onState;
  const refreshControllerRef = React.useRef<AbortController | null>(null);

  const applySnapshot = React.useCallback(
    (incoming: DistillSelectionState): DistillSelectionState => {
      const cached = queryClient.getQueryData<DistillSelectionState>(
        DISTILL_QUERY_KEYS.selectionWork(incoming.workId),
      );
      const cacheMerged = acceptMonotonicSelectionState(cached, incoming);
      if (cacheMerged !== cached) {
        queryClient.setQueryData(DISTILL_QUERY_KEYS.selectionWork(cacheMerged.workId), cacheMerged);
      }
      if (styleId) {
        queryClient.setQueryData<DistillSelectionState[]>(
          DISTILL_QUERY_KEYS.selectionList(styleId),
          (prev) => upsertWorkIntoList(prev, cacheMerged),
        );
      }

      if (workIdRef.current !== cacheMerged.workId) {
        return cacheMerged;
      }
      const prev =
        stateRef.current && stateRef.current.workId === cacheMerged.workId
          ? stateRef.current
          : null;
      const merged = acceptMonotonicSelectionState(prev, cacheMerged);
      if (merged !== prev) {
        stateRef.current = merged;
        setState(merged);
        onStateRef.current?.(merged);
      }
      return merged;
    },
    [queryClient, styleId],
  );

  React.useEffect(() => {
    refreshControllerRef.current?.abort();
    refreshControllerRef.current = null;
    if (!workId) {
      stateRef.current = null;
      setState(null);
      setIsPolling(false);
      return;
    }
    const cached =
      queryClient.getQueryData<DistillSelectionState>(DISTILL_QUERY_KEYS.selectionWork(workId)) ??
      null;
    const candidate =
      initialState && initialState.workId === workId
        ? acceptMonotonicSelectionState(cached, initialState)
        : cached;
    if (stateRef.current && stateRef.current.workId !== workId) {
      stateRef.current = candidate;
      setState(candidate);
    } else if (candidate) {
      applySnapshot(candidate);
    }
  }, [applySnapshot, initialState, queryClient, workId]);

  const refreshNow = React.useCallback(async (): Promise<DistillSelectionState | null> => {
    const targetId = workIdRef.current;
    if (!enabled || !targetId) return null;
    refreshControllerRef.current?.abort();
    const controller = new AbortController();
    refreshControllerRef.current = controller;
    try {
      const fetched = await distillApi.getSelectionWork(targetId, { signal: controller.signal });
      if (controller.signal.aborted || workIdRef.current !== targetId) return null;
      setReconnecting(false);
      return applySnapshot(fetched);
    } catch (err) {
      if (
        controller.signal.aborted ||
        workIdRef.current !== targetId ||
        (err instanceof Error && err.name === "AbortError")
      ) {
        return null;
      }
      setReconnecting(false);
      return null;
    } finally {
      if (refreshControllerRef.current === controller) {
        refreshControllerRef.current = null;
      }
    }
  }, [applySnapshot, enabled]);

  React.useEffect(() => {
    return () => {
      refreshControllerRef.current?.abort();
      refreshControllerRef.current = null;
    };
  }, []);

  const triggerReconnectRefresh = React.useCallback(() => {
    if (!enabled || !workIdRef.current || !isDocumentVisible() || !isBrowserOnline()) return;
    setReconnecting(true);
    void refreshNow();
  }, [enabled, refreshNow]);

  React.useEffect(() => {
    if (!enabled || !workId) return;
    let wasHidden = !isDocumentVisible();
    const onVisibility = () => {
      const visible = isDocumentVisible();
      if (!visible) {
        wasHidden = true;
        return;
      }
      if (wasHidden) {
        wasHidden = false;
        triggerReconnectRefresh();
      }
    };
    const onResume = () => triggerReconnectRefresh();
    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", onVisibility);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", onResume);
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, onResume);
    }
    return () => {
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", onVisibility);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", onResume);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, onResume);
      }
    };
  }, [enabled, triggerReconnectRefresh, workId]);

  const prevSettingsStatusRef = React.useRef(settingsStatus);
  React.useEffect(() => {
    const prev = prevSettingsStatusRef.current;
    prevSettingsStatusRef.current = settingsStatus;
    if (enabled && workId && prev === "interrupted" && settingsStatus === "ready") {
      triggerReconnectRefresh();
    }
  }, [enabled, settingsStatus, triggerReconnectRefresh, workId]);

  const scopedState = workId && state && state.workId === workId ? state : null;
  const knownStatus = scopedState?.status ?? null;
  const needsInitialHydration = Boolean(enabled && workId && scopedState === null);

  React.useEffect(() => {
    if (!enabled || !workId) {
      setIsPolling(false);
      return;
    }
    if (!needsInitialHydration && knownStatus !== null && !isDistillSelectionActive(knownStatus)) {
      setIsPolling(false);
      return;
    }

    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | null = null;
    let controller: AbortController | null = null;
    let consecutiveFailures = 0;

    const clearTimer = () => {
      if (timer !== null) {
        clearTimeout(timer);
        timer = null;
      }
    };

    const scheduleNext = (delayMs: number) => {
      clearTimer();
      if (cancelled || !isDocumentVisible() || !isBrowserOnline()) {
        setIsPolling(false);
        return;
      }
      timer = setTimeout(() => {
        void pollOnce();
      }, delayMs);
    };

    const pollOnce = async () => {
      if (cancelled || !isDocumentVisible() || !isBrowserOnline()) {
        setIsPolling(false);
        return;
      }
      const cur = stateRef.current;
      if (cur && cur.workId === workId && !isDistillSelectionActive(cur.status)) {
        setIsPolling(false);
        return;
      }
      const activeExpected = knownStatus === null || isDistillSelectionActive(knownStatus);
      if (activeExpected) setIsPolling(true);
      controller?.abort();
      controller = new AbortController();
      try {
        const fetched = await distillApi.getSelectionWork(workId, { signal: controller.signal });
        if (cancelled || workIdRef.current !== workId) return;
        consecutiveFailures = 0;
        setReconnecting(false);
        const latest = applySnapshot(fetched);
        if (isDistillSelectionActive(latest.status)) {
          setIsPolling(true);
          scheduleNext(POLL_BASE_MS);
        } else {
          setIsPolling(false);
        }
      } catch (err) {
        if (cancelled || (err instanceof Error && err.name === "AbortError")) return;
        consecutiveFailures += 1;
        if (!activeExpected) {
          setIsPolling(false);
          return;
        }
        const delay = Math.min(
          POLL_MAX_BACKOFF_MS,
          POLL_BASE_MS * 2 ** Math.min(consecutiveFailures, 3),
        );
        scheduleNext(delay);
      }
    };

    const onWake = () => {
      if (cancelled || !isDocumentVisible() || !isBrowserOnline()) {
        clearTimer();
        controller?.abort();
        setIsPolling(false);
        return;
      }
      clearTimer();
      void pollOnce();
    };
    const onOffline = () => {
      clearTimer();
      controller?.abort();
      setIsPolling(false);
    };

    if (isDocumentVisible() && isBrowserOnline()) {
      void pollOnce();
    }
    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", onWake);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", onWake);
      window.addEventListener("offline", onOffline);
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, onWake);
    }
    return () => {
      cancelled = true;
      clearTimer();
      controller?.abort();
      setIsPolling(false);
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", onWake);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", onWake);
        window.removeEventListener("offline", onOffline);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, onWake);
      }
    };
  }, [applySnapshot, enabled, knownStatus, needsInitialHydration, workId]);

  return {
    state: scopedState,
    isPolling,
    reconnecting,
    applySnapshot,
    refreshNow,
  };
}

// ---- Shared Traceability & Usage Summary (used by Banner expandable view & Dialog Trace tab) ----

function SelectionTraceSummary({
  state,
  resolveBlockTitle,
  compact = false,
}: {
  state: DistillSelectionState;
  resolveBlockTitle: (blockId: string | null | undefined) => string;
  compact?: boolean;
}) {
  const { t, i18n: i18nInst } = useTranslation(NS);
  const isZh = i18nInst.language.startsWith("zh");

  const sourceTitleMap = React.useMemo(() => {
    const map = new Map<string, string>();
    for (const src of state.sources) {
      map.set(src.materialId, src.title);
    }
    return map;
  }, [state.sources]);

  const selectorUsageFmt = formatUsageNumbers(state.selectorUsage, isZh);
  const distillUsageFmt = formatUsageNumbers(state.distillUsage, isZh);
  const totalUsageFmt = formatUsageNumbers(state.totalUsage, isZh);

  return (
    <div className={cn("space-y-3 text-xs", compact ? "pt-2" : "")}>
      {/* Usage & verification */}
      <div className="grid gap-2 sm:grid-cols-2">
        <div className="space-y-1.5 rounded-lg border bg-muted/20 p-2.5">
          <div className="font-medium text-foreground">{t("trace.usageTitle")}</div>
          <div className="space-y-1 text-muted-foreground">
            <div className="flex items-center justify-between gap-2">
              <span>{t("trace.selectorUsage")}</span>
              <Badge variant="outline" className="text-[10px]">
                {t(`usageState.${state.selectorUsage.state}`)}
              </Badge>
            </div>
            <div className="tabular-nums text-foreground/90">
              {t("trace.tokensDetail", selectorUsageFmt)}
            </div>
            <div className="flex items-center justify-between gap-2 pt-1">
              <span>{t("trace.distillUsage")}</span>
              <Badge variant="outline" className="text-[10px]">
                {t(`usageState.${state.distillUsage.state}`)}
              </Badge>
            </div>
            <div className="tabular-nums text-foreground/90">
              {t("trace.tokensDetail", distillUsageFmt)}
            </div>
            <div className="flex items-center justify-between gap-2 border-t pt-1 font-medium text-foreground">
              <span>{t("trace.totalUsage")}</span>
              <span className="tabular-nums">{totalUsageFmt.total}</span>
            </div>
          </div>
        </div>

        <div className="space-y-1.5 rounded-lg border bg-muted/20 p-2.5">
          <div className="font-medium text-foreground">{t("trace.verificationTitle")}</div>
          <div className="space-y-1">
            <div className="flex items-center justify-between gap-2">
              <span className="text-muted-foreground">{t("trace.verifiedRead")}</span>
              <span className="font-medium tabular-nums text-emerald-700 dark:text-emerald-400">
                {formatCharCount(state.progress.verifiedReadChars, isZh)}
              </span>
            </div>
            <div className="flex items-center justify-between gap-2">
              <span className="text-muted-foreground">{t("trace.unverifiedRead")}</span>
              <span
                className={cn(
                  "font-medium tabular-nums",
                  state.progress.unverifiedReadChars > 0
                    ? "text-amber-700 dark:text-amber-300"
                    : "text-muted-foreground",
                )}
              >
                {formatCharCount(state.progress.unverifiedReadChars, isZh)}
              </span>
            </div>
            {state.progress.unverifiedReadChars > 0 && (
              <p className="text-[11px] text-amber-700 dark:text-amber-300">
                {t("trace.unverifiedNote")}
              </p>
            )}
            <div className="flex items-center justify-between gap-2 border-t pt-1">
              <span className="font-medium text-foreground">{t("trace.finalUsed")}</span>
              <span className="font-medium tabular-nums text-foreground">
                {formatCharCount(state.progress.finalChars, isZh)}
              </span>
            </div>
          </div>
        </div>
      </div>

      {/* Insufficient blocks */}
      {state.insufficientBlockIds.length > 0 && (
        <div
          role="alert"
          className="rounded-lg border border-amber-500/40 bg-amber-500/10 p-2.5 text-amber-800 dark:text-amber-200"
        >
          <div className="mb-1 flex items-center gap-1.5 font-medium">
            <AlertTriangle className="size-3.5 shrink-0" />
            <span>{t("trace.insufficientTitle")}</span>
          </div>
          <div className="flex flex-wrap gap-1.5">
            {state.insufficientBlockIds.map((blockId) => (
              <Badge key={blockId} variant="outline" className="border-amber-500/50 text-[11px]">
                {resolveBlockTitle(blockId)}
              </Badge>
            ))}
          </div>
        </div>
      )}

      {/* Per-source summary */}
      <div className="space-y-1.5">
        <div className="font-medium text-foreground">
          {t("trace.sourcesTitle", { count: state.sources.length })}
        </div>
        {state.sources.length === 0 ? (
          <div className="text-muted-foreground">{t("trace.emptySection")}</div>
        ) : (
          <div className="space-y-1.5">
            {state.sources.map((src) => (
              <div
                key={src.materialId}
                className="rounded-md border bg-background/60 px-2.5 py-2 space-y-1"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="font-medium text-foreground">
                    {src.title} <span className="text-muted-foreground">r{src.revision}</span>
                  </span>
                  <span className="tabular-nums text-muted-foreground">
                    {t("banner.finalRange", { chars: formatCharCount(src.finalChars, isZh) })}
                  </span>
                </div>
                <div className="flex flex-wrap gap-x-3 gap-y-0.5 text-[11px] text-muted-foreground tabular-nums">
                  <span>
                    {t("setup.sourceMeta", {
                      allowed: formatCharCount(src.allowedChars, isZh),
                      excluded: src.excludedCount,
                    })}
                  </span>
                  <span>
                    {t("candidates.filterApproved", { count: src.approvedCount })} /{" "}
                    {src.candidateCount}
                  </span>
                  <span>
                    {t("banner.readVerified", {
                      chars: formatCharCount(src.verifiedReadChars, isZh),
                    })}
                  </span>
                  {src.unverifiedReadChars > 0 && (
                    <span className="text-amber-700 dark:text-amber-300">
                      {t("banner.readUnverified", {
                        chars: formatCharCount(src.unverifiedReadChars, isZh),
                      })}
                    </span>
                  )}
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Search rounds */}
      <div className="space-y-1.5">
        <div className="font-medium text-foreground">
          {t("trace.roundsTitle", { count: state.searchRounds.length })}
        </div>
        {state.searchRounds.length === 0 ? (
          <div className="text-muted-foreground">{t("trace.emptySection")}</div>
        ) : (
          <div className="space-y-1.5">
            {state.searchRounds.map((round) => (
              <div
                key={`${round.roundIndex}-${round.blockId ?? "gen"}`}
                className="rounded-md border bg-background/60 px-2.5 py-1.5 space-y-1"
              >
                <div className="flex flex-wrap items-center gap-1.5">
                  <Badge variant="secondary" className="text-[10px]">
                    {t("candidates.roundBadge", { round: round.roundIndex })}
                  </Badge>
                  <Badge variant="outline" className="text-[10px]">
                    {t(`candidateOrigin.${round.origin}`)}
                  </Badge>
                  <Badge variant="outline" className="text-[10px]">
                    {resolveBlockTitle(round.blockId)}
                  </Badge>
                  <span className="ml-auto text-[11px] tabular-nums text-muted-foreground">
                    {t("trace.roundMeta", {
                      done: round.completedBatches,
                      total: round.totalBatches,
                      failed: round.failedBatches,
                      unconfirmed: round.unconfirmedBatches,
                      hits: round.hitCount,
                      newHits: round.newHitCount,
                    })}
                  </span>
                </div>
                {round.query && (
                  <p className="line-clamp-2 text-[11px] text-muted-foreground">{round.query}</p>
                )}
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Exclusions & Final Ranges */}
      <div className="grid gap-2 sm:grid-cols-2">
        <div className="space-y-1.5">
          <div className="font-medium text-foreground">
            {t("trace.exclusionsTitle", { count: state.exclusions.length })}
          </div>
          {state.exclusions.length === 0 ? (
            <div className="text-muted-foreground">{t("trace.emptySection")}</div>
          ) : (
            <div className="max-h-40 space-y-1 overflow-y-auto pr-1">
              {state.exclusions.map((ex, idx) => (
                <div
                  key={`${ex.materialId}:${ex.range.start}:${ex.range.end}:${idx}`}
                  className="flex items-center justify-between gap-2 rounded border bg-background/60 px-2 py-1 text-[11px]"
                >
                  <span className="truncate text-foreground">
                    {sourceTitleMap.get(ex.materialId) ?? ex.materialId}
                  </span>
                  <span className="shrink-0 tabular-nums text-muted-foreground">
                    {ex.range.start}–{ex.range.end} (
                    {formatCharCount(Math.max(0, ex.range.end - ex.range.start), isZh)})
                  </span>
                  <Badge variant="outline" className="shrink-0 text-[10px]">
                    {t(`exclusionOrigin.${ex.origin}`)}
                  </Badge>
                </div>
              ))}
            </div>
          )}
        </div>

        <div className="space-y-1.5">
          <div className="font-medium text-foreground">
            {t("trace.finalRangesTitle", { count: state.finalRanges.length })}
          </div>
          {state.finalRanges.length === 0 ? (
            <div className="text-muted-foreground">{t("trace.emptySection")}</div>
          ) : (
            <div className="max-h-40 space-y-1 overflow-y-auto pr-1">
              {state.finalRanges.map((fr, idx) => (
                <div
                  key={`${fr.materialId}:${fr.blockId ?? "gen"}:${idx}`}
                  className="flex items-center justify-between gap-2 rounded border bg-background/60 px-2 py-1 text-[11px]"
                >
                  <span className="truncate text-foreground">
                    {sourceTitleMap.get(fr.materialId) ?? fr.materialId} ·{" "}
                    {resolveBlockTitle(fr.blockId)}
                  </span>
                  <span className="shrink-0 tabular-nums text-muted-foreground">
                    {fr.ranges.length} · {formatCharCount(fr.charLength, isZh)}
                  </span>
                </div>
              ))}
            </div>
          )}
        </div>
      </div>

      {/* Read records */}
      {!compact && (
        <div className="space-y-1.5">
          <div className="font-medium text-foreground">
            {t("trace.readRecordsTitle", { count: state.readRecords.length })}
          </div>
          {state.readRecords.length === 0 ? (
            <div className="text-muted-foreground">{t("trace.emptySection")}</div>
          ) : (
            <div className="max-h-48 space-y-1 overflow-y-auto pr-1">
              {state.readRecords.map((rec, idx) => (
                <div
                  key={`${rec.turnIndex}:${rec.materialId}:${idx}`}
                  className="flex flex-wrap items-center justify-between gap-2 rounded border bg-background/60 px-2 py-1.5 text-[11px]"
                >
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Badge variant="secondary" className="text-[10px]">
                      {t("trace.turnLabel", { turn: rec.turnIndex })}
                    </Badge>
                    <span className="font-medium text-foreground">
                      {sourceTitleMap.get(rec.materialId) ?? rec.materialId}
                    </span>
                    <Badge variant="outline" className="text-[10px]">
                      {resolveBlockTitle(rec.blockId)}
                    </Badge>
                    {rec.candidateIds.length > 0 && (
                      <span className="font-mono text-[10px] text-muted-foreground">
                        {rec.candidateIds.join(", ")}
                      </span>
                    )}
                  </div>
                  <div className="flex items-center gap-1.5 tabular-nums">
                    <span>{formatCharCount(rec.charLength, isZh)}</span>
                    <Badge
                      variant="outline"
                      className={cn(
                        "text-[10px]",
                        rec.verification === "unverified"
                          ? "border-amber-500/50 text-amber-700 dark:text-amber-300"
                          : rec.verification === "verified"
                            ? "border-emerald-500/40 text-emerald-700 dark:text-emerald-400"
                            : "",
                      )}
                    >
                      {t(`verification.${rec.verification}`)}
                    </Badge>
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      )}
    </div>
  );
}

// ---- Text Slice Preview (handles exclusion gaps cleanly) ----

function SelectionTextSliceView({
  slice,
  onCopy,
}: {
  slice: DistillSelectionTextSlice;
  onCopy?: (text: string) => void;
}) {
  const { t } = useTranslation(NS);
  const fullText = React.useMemo(
    () => slice.segments.map((s) => s.text).join("\n\n---\n\n"),
    [slice.segments],
  );

  if (slice.segments.length === 0) {
    return (
      <div className="rounded-md border border-dashed px-3 py-2 text-xs text-muted-foreground">
        {t("errors.selection_range_outside_allowed")}
      </div>
    );
  }

  return (
    <div className="space-y-2 rounded-lg border bg-background p-2.5 text-xs">
      <div className="flex flex-wrap items-center justify-between gap-2">
        {slice.hasGaps || slice.segments.length > 1 ? (
          <div className="flex items-center gap-1 text-[11px] text-amber-700 dark:text-amber-300">
            <AlertTriangle className="size-3.5 shrink-0" />
            <span>{t("candidates.gapNotice")}</span>
          </div>
        ) : (
          <span className="text-[11px] text-muted-foreground">
            {t("candidates.segmentRange", {
              start: slice.segments[0].range.start,
              end: slice.segments[0].range.end,
            })}
          </span>
        )}
        {onCopy && (
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="h-6 px-2 text-[11px]"
            onClick={() => onCopy(fullText)}
          >
            <Copy className="size-3" />
            <span>{t("candidates.copyText")}</span>
          </Button>
        )}
      </div>

      <div className="max-h-64 space-y-2 overflow-y-auto pr-1">
        {slice.segments.map((seg, idx) => (
          <React.Fragment key={`${seg.range.start}-${seg.range.end}-${idx}`}>
            {idx > 0 && (
              <div className="flex items-center gap-2 text-[10px] text-amber-700 dark:text-amber-300">
                <span className="h-px flex-1 bg-amber-500/30" />
                <span>{t("candidates.gapNotice")}</span>
                <span className="h-px flex-1 bg-amber-500/30" />
              </div>
            )}
            <div className="space-y-1">
              {(seg.sectionTitle || slice.segments.length > 1) && (
                <div className="flex items-center justify-between text-[10px] text-muted-foreground">
                  <span className="truncate">{seg.sectionTitle}</span>
                  <span className="tabular-nums">
                    {t("candidates.segmentRange", { start: seg.range.start, end: seg.range.end })}
                  </span>
                </div>
              )}
              <pre className="whitespace-pre-wrap break-words font-sans text-xs leading-relaxed text-foreground">
                {seg.text}
              </pre>
            </div>
          </React.Fragment>
        ))}
      </div>
    </div>
  );
}

// ---- Candidate Card (on-demand text read, approve/exclude, focus, boundary adjust) ----

interface CandidateCardProps {
  workId: string;
  candidate: DistillSelectionCandidate;
  sourceCharLength: number;
  editable: boolean;
  stagedDecision?: "approve" | "exclude";
  stagedFocus?: boolean;
  stagedAdjustment?: DistillTextRange;
  blockTitle: string;
  onDecisionChange: (candidateId: string, next: "approve" | "exclude") => void;
  onFocusToggle: (candidateId: string, nextFocus: boolean) => void;
  onAdjustmentChange: (candidateId: string, nextRange: DistillTextRange | null) => void;
}

function CandidateCard({
  workId,
  candidate,
  sourceCharLength,
  editable,
  stagedDecision,
  stagedFocus,
  stagedAdjustment,
  blockTitle,
  onDecisionChange,
  onFocusToggle,
  onAdjustmentChange,
}: CandidateCardProps) {
  const { t, i18n: i18nInst } = useTranslation(NS);
  const { t: tDistill } = useTranslation("distill");
  const isZh = i18nInst.language.startsWith("zh");

  const [textOpen, setTextOpen] = React.useState(false);
  const [contextChars, setContextChars] = React.useState(0);
  const [textSlice, setTextSlice] = React.useState<DistillSelectionTextSlice | null>(null);
  const [loadingText, setLoadingText] = React.useState(false);
  const [textError, setTextError] = React.useState<string | null>(null);

  const [adjustOpen, setAdjustOpen] = React.useState(false);
  const [adjPreviewSlice, setAdjPreviewSlice] = React.useState<DistillSelectionTextSlice | null>(
    null,
  );
  const [loadingAdjPreview, setLoadingAdjPreview] = React.useState(false);

  const effectiveStatus =
    stagedDecision === "approve"
      ? "approved"
      : stagedDecision === "exclude"
        ? "excluded"
        : candidate.status;
  const effectiveFocus = stagedFocus ?? candidate.isFocus;
  const effectiveRange = stagedAdjustment ?? candidate.range;
  const maxOffset = Math.max(sourceCharLength, candidate.range.end);

  const isShrunk =
    stagedAdjustment != null &&
    (stagedAdjustment.start > candidate.range.start || stagedAdjustment.end < candidate.range.end);

  const loadCandidateText = React.useCallback(
    async (ctxChars: number) => {
      setLoadingText(true);
      setTextError(null);
      try {
        const slice = await distillApi.readSelectionCandidateText(workId, candidate.id, ctxChars);
        setTextSlice(slice);
      } catch (err) {
        setTextError(formatSelectionApiError(err, t, tDistill, isZh));
      } finally {
        setLoadingText(false);
      }
    },
    [candidate.id, isZh, t, tDistill, workId],
  );

  const handleToggleText = () => {
    if (textOpen) {
      setTextOpen(false);
      return;
    }
    setTextOpen(true);
    void loadCandidateText(contextChars);
  };

  const handleContextChange = (nextCtx: number) => {
    setContextChars(nextCtx);
    if (textOpen) {
      void loadCandidateText(nextCtx);
    }
  };

  const handleCopyText = async (text: string) => {
    try {
      await copyTextToClipboard(text);
      toast.success(t("candidates.copiedText"));
    } catch {
      toast.error(tDistill("library.copyFailed"));
    }
  };

  const updateAdjustedRange = (nextStart: number, nextEnd: number) => {
    const clampedStart = Math.max(0, Math.min(maxOffset - 1, Math.trunc(nextStart)));
    const clampedEnd = Math.max(clampedStart + 1, Math.min(maxOffset, Math.trunc(nextEnd)));
    if (clampedStart === candidate.range.start && clampedEnd === candidate.range.end) {
      onAdjustmentChange(candidate.id, null);
    } else {
      onAdjustmentChange(candidate.id, { start: clampedStart, end: clampedEnd });
    }
    setAdjPreviewSlice(null);
  };

  const handlePreviewAdjusted = async () => {
    if (effectiveRange.end <= effectiveRange.start) return;
    setLoadingAdjPreview(true);
    setTextError(null);
    try {
      const slice = await distillApi.readSelectionAllowedText(
        workId,
        candidate.materialId,
        effectiveRange.start,
        effectiveRange.end,
      );
      setAdjPreviewSlice(slice);
    } catch (err) {
      setTextError(formatSelectionApiError(err, t, tDistill, isZh));
    } finally {
      setLoadingAdjPreview(false);
    }
  };

  return (
    <div
      className={cn(
        "rounded-xl border p-3 transition-colors space-y-2",
        effectiveStatus === "excluded"
          ? "border-muted bg-muted/20 opacity-80"
          : effectiveStatus === "pending_review"
            ? "border-amber-500/40 bg-amber-500/5"
            : "bg-card",
      )}
    >
      {/* Header metadata */}
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="min-w-0 space-y-1">
          <div className="flex flex-wrap items-center gap-1.5">
            <Badge variant="outline" className="font-mono text-[10px]">
              {candidate.id}
            </Badge>
            <Badge
              variant={
                effectiveStatus === "approved"
                  ? "default"
                  : effectiveStatus === "excluded"
                    ? "secondary"
                    : "outline"
              }
              className={cn(
                "text-[10px]",
                effectiveStatus === "pending_review" &&
                  "border-amber-500/50 bg-amber-500/10 text-amber-700 dark:text-amber-300",
                effectiveStatus === "approved" && "bg-emerald-600 text-white",
              )}
            >
              {t(`candidateStatus.${effectiveStatus}`)}
            </Badge>
            {effectiveFocus && (
              <Badge
                variant="outline"
                className="gap-1 border-amber-500/50 bg-amber-500/10 text-[10px] text-amber-700 dark:text-amber-300"
              >
                <Star className="size-2.5 fill-current" />
                {t("candidates.focusBadge")}
              </Badge>
            )}
            <Badge variant="outline" className="text-[10px]">
              {blockTitle}
            </Badge>
            <Badge variant="secondary" className="text-[10px]">
              {t(`candidateOrigin.${candidate.origin}`)}
            </Badge>
            {candidate.readVerification !== "unread" && (
              <Badge
                variant="outline"
                className={cn(
                  "text-[10px]",
                  candidate.readVerification === "unverified"
                    ? "border-amber-500/50 text-amber-700 dark:text-amber-300"
                    : "border-emerald-500/40 text-emerald-700 dark:text-emerald-400",
                )}
              >
                {t(`verification.${candidate.readVerification}`)}
              </Badge>
            )}
            {stagedAdjustment && (
              <Badge variant="outline" className="border-primary/40 text-[10px] text-primary">
                {t("candidates.adjustedBadge", {
                  start: stagedAdjustment.start,
                  end: stagedAdjustment.end,
                })}
              </Badge>
            )}
          </div>

          <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-muted-foreground">
            <span className="font-medium text-foreground">{candidate.materialTitle}</span>
            {candidate.sectionTitle && (
              <>
                <span>·</span>
                <span className="truncate">{candidate.sectionTitle}</span>
              </>
            )}
            <span>·</span>
            <span className="tabular-nums">
              {t("candidates.position", {
                start: effectiveRange.start,
                end: effectiveRange.end,
                chars: formatCharCount(Math.max(0, effectiveRange.end - effectiveRange.start), isZh),
              })}
            </span>
          </div>
        </div>

        {/* Actions */}
        <div className="flex flex-wrap items-center gap-1">
          <Button
            type="button"
            variant="outline"
            size="sm"
            className="h-7 gap-1 px-2 text-xs"
            onClick={handleToggleText}
          >
            <Eye className="size-3.5" />
            <span>{textOpen ? t("candidates.hideText") : t("candidates.readText")}</span>
          </Button>
          {editable && (
            <>
              <Button
                type="button"
                variant={effectiveStatus === "approved" ? "default" : "outline"}
                size="sm"
                className="h-7 gap-1 px-2 text-xs"
                onClick={() => onDecisionChange(candidate.id, "approve")}
              >
                <Check className="size-3.5" />
                <span>{t("candidates.approve")}</span>
              </Button>
              <Button
                type="button"
                variant={effectiveStatus === "excluded" ? "destructive" : "outline"}
                size="sm"
                className="h-7 gap-1 px-2 text-xs"
                onClick={() => onDecisionChange(candidate.id, "exclude")}
              >
                <Ban className="size-3.5" />
                <span>{t("candidates.exclude")}</span>
              </Button>
              <Button
                type="button"
                variant={effectiveFocus ? "secondary" : "ghost"}
                size="sm"
                className="h-7 gap-1 px-2 text-xs"
                aria-label={
                  effectiveFocus ? t("candidates.unmarkFocus") : t("candidates.markFocus")
                }
                onClick={() => onFocusToggle(candidate.id, !effectiveFocus)}
              >
                <Star className={cn("size-3.5", effectiveFocus && "fill-amber-500 text-amber-500")} />
                <span className="hidden sm:inline">
                  {effectiveFocus ? t("candidates.unmarkFocus") : t("candidates.markFocus")}
                </span>
              </Button>
              {effectiveStatus !== "excluded" && (
                <Button
                  type="button"
                  variant={adjustOpen ? "secondary" : "ghost"}
                  size="sm"
                  className="h-7 gap-1 px-2 text-xs"
                  onClick={() => setAdjustOpen((v) => !v)}
                >
                  <SlidersHorizontal className="size-3.5" />
                  <span>
                    {adjustOpen ? t("candidates.closeAdjust") : t("candidates.adjustBoundary")}
                  </span>
                </Button>
              )}
            </>
          )}
        </div>
      </div>

      {/* Description & Reasons */}
      {(candidate.description || candidate.reasons.length > 0) && (
        <div className="space-y-1 text-xs">
          {candidate.description && <p className="text-foreground">{candidate.description}</p>}
          {candidate.reasons.length > 0 && (
            <div className="flex flex-wrap items-center gap-1 text-[11px] text-muted-foreground">
              <span className="font-medium">{t("candidates.reasonsLabel")}:</span>
              {candidate.reasons.map((reason, idx) => (
                <span key={idx} className="rounded bg-muted px-1.5 py-0.5 text-foreground/90">
                  {reason}
                </span>
              ))}
            </div>
          )}
        </div>
      )}

      {/* Boundary adjustment editor */}
      {editable && adjustOpen && effectiveStatus !== "excluded" && (
        <div className="space-y-2 rounded-lg border bg-muted/20 p-2.5 text-xs">
          <div className="flex flex-wrap items-end gap-2">
            <label className="space-y-1">
              <span className="text-[11px] text-muted-foreground">{t("candidates.startOffset")}</span>
              <Input
                type="number"
                min={0}
                max={Math.max(0, effectiveRange.end - 1)}
                value={effectiveRange.start}
                onChange={(e) => {
                  const val = Number.parseInt(e.target.value, 10);
                  if (Number.isFinite(val)) updateAdjustedRange(val, effectiveRange.end);
                }}
                className="h-8 w-28 tabular-nums text-xs"
              />
            </label>
            <label className="space-y-1">
              <span className="text-[11px] text-muted-foreground">{t("candidates.endOffset")}</span>
              <Input
                type="number"
                min={effectiveRange.start + 1}
                max={maxOffset}
                value={effectiveRange.end}
                onChange={(e) => {
                  const val = Number.parseInt(e.target.value, 10);
                  if (Number.isFinite(val)) updateAdjustedRange(effectiveRange.start, val);
                }}
                className="h-8 w-28 tabular-nums text-xs"
              />
            </label>
            <div className="flex flex-wrap gap-1">
              <Button
                type="button"
                variant="outline"
                size="sm"
                className="h-7 px-2 text-[11px]"
                onClick={() => updateAdjustedRange(effectiveRange.start - 300, effectiveRange.end)}
              >
                {t("candidates.expandBefore", { n: 300 })}
              </Button>
              <Button
                type="button"
                variant="outline"
                size="sm"
                className="h-7 px-2 text-[11px]"
                onClick={() => updateAdjustedRange(effectiveRange.start + 300, effectiveRange.end)}
              >
                {t("candidates.shrinkBefore", { n: 300 })}
              </Button>
              <Button
                type="button"
                variant="outline"
                size="sm"
                className="h-7 px-2 text-[11px]"
                onClick={() => updateAdjustedRange(effectiveRange.start, effectiveRange.end - 300)}
              >
                {t("candidates.shrinkAfter", { n: 300 })}
              </Button>
              <Button
                type="button"
                variant="outline"
                size="sm"
                className="h-7 px-2 text-[11px]"
                onClick={() => updateAdjustedRange(effectiveRange.start, effectiveRange.end + 300)}
              >
                {t("candidates.expandAfter", { n: 300 })}
              </Button>
              {stagedAdjustment && (
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-7 px-2 text-[11px]"
                  onClick={() => {
                    onAdjustmentChange(candidate.id, null);
                    setAdjPreviewSlice(null);
                  }}
                >
                  {t("candidates.resetBoundary")}
                </Button>
              )}
            </div>
          </div>

          {isShrunk && (
            <div className="flex items-center gap-1.5 text-[11px] text-amber-700 dark:text-amber-300">
              <AlertTriangle className="size-3.5 shrink-0" />
              <span>{t("candidates.shrinkWarning")}</span>
            </div>
          )}

          <div className="flex items-center gap-2">
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-7 gap-1 px-2.5 text-xs"
              disabled={loadingAdjPreview}
              onClick={() => void handlePreviewAdjusted()}
            >
              {loadingAdjPreview ? (
                <Loader2 className="size-3.5 motion-safe:animate-spin" />
              ) : (
                <Eye className="size-3.5" />
              )}
              <span>{t("candidates.previewAdjusted")}</span>
            </Button>
          </div>

          {adjPreviewSlice && (
            <SelectionTextSliceView slice={adjPreviewSlice} onCopy={(txt) => void handleCopyText(txt)} />
          )}
        </div>
      )}

      {/* On-demand candidate text reader */}
      {textOpen && (
        <div className="space-y-2 pt-1">
          <div className="flex flex-wrap items-center justify-between gap-2 text-[11px]">
            <span className="text-muted-foreground">{t("candidates.contextLabel")}</span>
            <div className="flex items-center gap-1">
              {[
                { value: 0, label: t("candidates.contextNone") },
                { value: 300, label: t("candidates.contextSmall") },
                { value: 1000, label: t("candidates.contextLarge") },
              ].map((opt) => (
                <Button
                  key={opt.value}
                  type="button"
                  variant={contextChars === opt.value ? "secondary" : "ghost"}
                  size="sm"
                  className="h-6 px-2 text-[11px]"
                  onClick={() => handleContextChange(opt.value)}
                >
                  {opt.label}
                </Button>
              ))}
            </div>
          </div>

          {loadingText ? (
            <div className="flex items-center gap-2 rounded-md border bg-muted/20 px-3 py-3 text-xs text-muted-foreground">
              <Loader2 className="size-3.5 motion-safe:animate-spin" />
              <span>{t("candidates.loadingText")}</span>
            </div>
          ) : textError ? (
            <div role="alert" className="rounded-md border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive">
              {textError}
            </div>
          ) : textSlice ? (
            <SelectionTextSliceView slice={textSlice} onCopy={(txt) => void handleCopyText(txt)} />
          ) : null}
        </div>
      )}
    </div>
  );
}

// ---- Manual Passage Picker (allowed range reader + add to stage or direct submit) ----

interface ManualPassagePickerProps {
  workId: string;
  state: DistillSelectionState;
  materials: DistillMaterial[];
  targetBlocks: DistillTemplateBlock[];
  mode: "stage" | "direct";
  busy?: boolean;
  onAdd: (addition: DistillSelectionManualAdd) => Promise<void> | void;
}

function ManualPassagePicker({
  workId,
  state,
  materials,
  targetBlocks,
  mode,
  busy = false,
  onAdd,
}: ManualPassagePickerProps) {
  const { t, i18n: i18nInst } = useTranslation(NS);
  const { t: tDistill } = useTranslation("distill");
  const isZh = i18nInst.language.startsWith("zh");

  const [materialId, setMaterialId] = React.useState<string>(
    () => state.sources[0]?.materialId ?? "",
  );
  const [startInput, setStartInput] = React.useState("0");
  const [endInput, setEndInput] = React.useState("1500");
  const [blockId, setBlockId] = React.useState<string>(GENERAL_BLOCK_SENTINEL);
  const [isFocus, setIsFocus] = React.useState(true);
  const [note, setNote] = React.useState("");
  const [previewSlice, setPreviewSlice] = React.useState<DistillSelectionTextSlice | null>(null);
  const [loadingPreview, setLoadingPreview] = React.useState(false);
  const [errorMsg, setErrorMsg] = React.useState<string | null>(null);

  React.useEffect(() => {
    if (!state.sources.some((s) => s.materialId === materialId)) {
      setMaterialId(state.sources[0]?.materialId ?? "");
    }
  }, [materialId, state.sources]);

  const activeSource = state.sources.find((s) => s.materialId === materialId) ?? null;
  const liveMaterial = materials.find((m) => m.id === materialId) ?? null;

  const startNum = Number.parseInt(startInput, 10);
  const endNum = Number.parseInt(endInput, 10);
  const maxLen = activeSource?.charLength ?? liveMaterial?.charLength ?? 0;
  const rangeValid =
    Boolean(materialId) &&
    Number.isFinite(startNum) &&
    Number.isFinite(endNum) &&
    startNum >= 0 &&
    endNum > startNum &&
    (maxLen <= 0 || endNum <= maxLen);

  const handlePreview = async () => {
    if (!rangeValid) {
      setErrorMsg(t("candidates.invalidRange"));
      return;
    }
    setLoadingPreview(true);
    setErrorMsg(null);
    try {
      const slice = await distillApi.readSelectionAllowedText(workId, materialId, startNum, endNum);
      setPreviewSlice(slice);
    } catch (err) {
      setErrorMsg(formatSelectionApiError(err, t, tDistill, isZh));
    } finally {
      setLoadingPreview(false);
    }
  };

  const handleSubmit = async () => {
    if (!rangeValid || busy) {
      setErrorMsg(t("candidates.invalidRange"));
      return;
    }
    setErrorMsg(null);
    await onAdd({
      materialId,
      start: startNum,
      end: endNum,
      blockId: blockId === GENERAL_BLOCK_SENTINEL ? null : blockId,
      isFocus,
      note: note.trim(),
    });
    setNote("");
    setPreviewSlice(null);
  };

  if (state.sources.length === 0) return null;

  return (
    <div className="space-y-3 rounded-xl border bg-muted/20 p-3 text-xs">
      <div>
        <div className="font-medium text-foreground">{t("manualAdd.title")}</div>
        <p className="text-muted-foreground">{t("manualAdd.desc")}</p>
      </div>

      <div className="grid gap-2.5 sm:grid-cols-2">
        <div className="space-y-1">
          <span className="text-[11px] font-medium text-foreground">
            {t("manualAdd.materialLabel")}
          </span>
          <Select
            value={materialId}
            onValueChange={(next) => {
              setMaterialId(next);
              setPreviewSlice(null);
              const nextSrc = state.sources.find((s) => s.materialId === next);
              if (nextSrc) {
                setStartInput("0");
                setEndInput(String(Math.min(1500, Math.max(1, nextSrc.charLength))));
              }
            }}
          >
            <SelectTrigger className="h-8 text-xs">
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              {state.sources.map((src) => (
                <SelectItem key={src.materialId} value={src.materialId}>
                  {src.title} ({formatCharCount(src.allowedChars, isZh)})
                </SelectItem>
              ))}
            </SelectContent>
          </Select>
        </div>

        <div className="space-y-1">
          <span className="text-[11px] font-medium text-foreground">{t("manualAdd.blockLabel")}</span>
          <Select value={blockId} onValueChange={setBlockId}>
            <SelectTrigger className="h-8 text-xs">
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value={GENERAL_BLOCK_SENTINEL}>
                {t("candidates.generalPurpose")}
              </SelectItem>
              {targetBlocks.map((blk) => (
                <SelectItem key={blk.id} value={blk.id}>
                  {resolveBlockDisplayTitle(blk, tDistill)}
                </SelectItem>
              ))}
            </SelectContent>
          </Select>
        </div>
      </div>

      {liveMaterial && liveMaterial.sections.length > 0 && (
        <div className="space-y-1">
          <span className="text-[11px] font-medium text-foreground">
            {t("manualAdd.chapterJumpLabel")}
          </span>
          <Select
            value=""
            onValueChange={(idxStr) => {
              const idx = Number.parseInt(idxStr, 10);
              const sec = liveMaterial.sections[idx];
              if (sec && sec.end > sec.start) {
                setStartInput(String(sec.start));
                setEndInput(String(Math.min(sec.end, sec.start + 3000)));
                setPreviewSlice(null);
              }
            }}
          >
            <SelectTrigger className="h-8 text-xs">
              <SelectValue placeholder={t("manualAdd.chapterPlaceholder")} />
            </SelectTrigger>
            <SelectContent>
              {liveMaterial.sections.map((sec, idx) =>
                sec.selected && sec.end > sec.start ? (
                  <SelectItem key={idx} value={String(idx)}>
                    {sectionDisplayTitle(sec, idx, tDistill)} ({sec.start}–{sec.end})
                  </SelectItem>
                ) : null,
              )}
            </SelectContent>
          </Select>
        </div>
      )}

      <div className="grid gap-2.5 sm:grid-cols-3">
        <label className="space-y-1">
          <span className="text-[11px] font-medium text-foreground">
            {t("candidates.startOffset")}
          </span>
          <Input
            type="number"
            min={0}
            max={maxLen > 0 ? maxLen - 1 : undefined}
            value={startInput}
            onChange={(e) => {
              setStartInput(e.target.value);
              setPreviewSlice(null);
            }}
            className="h-8 tabular-nums text-xs"
          />
        </label>
        <label className="space-y-1">
          <span className="text-[11px] font-medium text-foreground">
            {t("candidates.endOffset")}
          </span>
          <Input
            type="number"
            min={1}
            max={maxLen > 0 ? maxLen : undefined}
            value={endInput}
            onChange={(e) => {
              setEndInput(e.target.value);
              setPreviewSlice(null);
            }}
            className="h-8 tabular-nums text-xs"
          />
        </label>
        <label className="space-y-1">
          <span className="text-[11px] font-medium text-foreground">{t("manualAdd.noteLabel")}</span>
          <Input
            value={note}
            onChange={(e) => setNote(e.target.value)}
            placeholder={t("manualAdd.notePlaceholder")}
            className="h-8 text-xs"
          />
        </label>
      </div>

      <label className="flex cursor-pointer items-center gap-2 text-xs">
        <Checkbox
          checked={isFocus}
          onCheckedChange={(checked) => setIsFocus(checked === true)}
        />
        <span>{t("manualAdd.asFocusLabel")}</span>
      </label>

      {errorMsg && (
        <div role="alert" className="text-xs text-destructive">
          {errorMsg}
        </div>
      )}

      <div className="flex flex-wrap items-center gap-2">
        <Button
          type="button"
          variant="outline"
          size="sm"
          className="h-7 gap-1 px-2.5 text-xs"
          disabled={!rangeValid || loadingPreview}
          onClick={() => void handlePreview()}
        >
          {loadingPreview ? (
            <Loader2 className="size-3.5 motion-safe:animate-spin" />
          ) : (
            <Eye className="size-3.5" />
          )}
          <span>{t("manualAdd.previewButton")}</span>
        </Button>
        <Button
          type="button"
          size="sm"
          className="h-7 gap-1 px-2.5 text-xs"
          disabled={!rangeValid || busy}
          onClick={() => void handleSubmit()}
        >
          {busy ? (
            <Loader2 className="size-3.5 motion-safe:animate-spin" />
          ) : (
            <Plus className="size-3.5" />
          )}
          <span>
            {mode === "stage"
              ? t("manualAdd.addToStageButton")
              : t("manualAdd.submitDirectButton")}
          </span>
        </Button>
      </div>

      {previewSlice && <SelectionTextSliceView slice={previewSlice} />}
    </div>
  );
}

// ---- Export 1: Status Banner (mounted by DistillSourcePanel below DistillJobBanner) ----

export function DistillAiSelectionStatusBanner({
  styleId,
  onOpenSelection,
  onStartExtractionWithWork,
  onDownstreamJobStarted,
}: DistillAiSelectionStatusBannerProps) {
  const { t, i18n: i18nInst } = useTranslation(NS);
  const { t: tDistill } = useTranslation("distill");
  const isZh = i18nInst.language.startsWith("zh");
  const settings = useSettingsStore((s) => s.settings);
  const canDistill = isDistillAvailable(settings);
  const queryClient = useQueryClient();

  const [traceExpanded, setTraceExpanded] = React.useState(false);
  const [busyAction, setBusyAction] = React.useState(false);
  const busyRef = React.useRef(false);

  const observedActiveRef = React.useRef<Set<string>>(new Set());
  const notifiedDownstreamRef = React.useRef<Set<string>>(new Set());

  const listQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.selectionList(styleId),
    queryFn: ({ signal }) => distillApi.listSelectionWorks(styleId, { signal }),
    enabled: canDistill && Boolean(styleId),
    retry: false,
    staleTime: 10_000,
  });

  const works = listQuery.data ?? [];
  const primaryFromList = React.useMemo(() => pickPrimarySelectionWork(works), [works]);

  const pollEnabled =
    canDistill &&
    Boolean(styleId) &&
    Boolean(primaryFromList) &&
    isDistillSelectionActive(primaryFromList?.status);

  const { state: polledState } = useSelectionWorkPolling({
    enabled: pollEnabled,
    styleId,
    workId: primaryFromList?.workId ?? null,
    initialState: primaryFromList,
  });

  const work =
    polledState && primaryFromList && polledState.workId === primaryFromList.workId
      ? acceptMonotonicSelectionState(primaryFromList, polledState)
      : primaryFromList;

  // Re-fetch list via GET on visibility/online reconnect (never resends POST).
  React.useEffect(() => {
    if (!canDistill || !styleId) return;
    let wasHidden = !isDocumentVisible();
    const refetchOnReconnect = () => {
      if (!isDocumentVisible() || !isBrowserOnline()) return;
      void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.selectionList(styleId) });
    };
    const onVis = () => {
      if (!isDocumentVisible()) {
        wasHidden = true;
        return;
      }
      if (wasHidden) {
        wasHidden = false;
        refetchOnReconnect();
      }
    };
    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", onVis);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", refetchOnReconnect);
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, refetchOnReconnect);
    }
    return () => {
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", onVis);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", refetchOnReconnect);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, refetchOnReconnect);
      }
    };
  }, [canDistill, queryClient, styleId]);

  // Auto-notify host once when an active selection finishes handing off a single downstream job.
  React.useEffect(() => {
    if (!work) return;
    if (isDistillSelectionActive(work.status)) {
      observedActiveRef.current.add(work.workId);
      return;
    }
    if (
      work.status === "handed_off" &&
      observedActiveRef.current.has(work.workId) &&
      onDownstreamJobStarted
    ) {
      const succeeded = work.downstreamJobs.filter((j) => j.jobId && j.styleId && !j.errorCode);
      const hasFailed = work.downstreamJobs.some((j) => Boolean(j.errorCode));
      if (succeeded.length === 1 && !hasFailed) {
        const item = succeeded[0];
        const key = `${work.workId}:${work.downstreamOperationId ?? ""}:${item.jobId}:${item.styleId}`;
        if (!notifiedDownstreamRef.current.has(key)) {
          notifiedDownstreamRef.current.add(key);
          onDownstreamJobStarted(item.jobId!, item.styleId!);
        }
      }
    }
  }, [onDownstreamJobStarted, work]);

  const resolveBlockTitle = React.useCallback(
    (blockId: string | null | undefined) => {
      if (!blockId) return t("candidates.generalPurpose");
      return resolveBlockDisplayTitle({ key: blockId, title: blockId }, tDistill);
    },
    [t, tDistill],
  );

  // Zero-height when unavailable or no selection works exist for this style.
  if (!canDistill || !styleId || !work) {
    return null;
  }

  const isActive = isDistillSelectionActive(work.status);
  const progressPercent =
    work.progress.totalSearchBatches > 0
      ? Math.min(
          100,
          Math.round(
            (work.progress.completedSearchBatches / work.progress.totalSearchBatches) * 100,
          ),
        )
      : work.status === "ready" || work.status === "handed_off"
        ? 100
        : 0;

  const succeededJobs = work.downstreamJobs.filter((j) => j.jobId && j.styleId && !j.errorCode);

  const runQuickControl = async (kind: "pause" | "stop" | "resume") => {
    if (busyRef.current) return;
    busyRef.current = true;
    setBusyAction(true);
    try {
      const opId = createDistillOperationId();
      const resp =
        kind === "pause"
          ? await distillApi.pauseSelection(work.workId, {
              operationId: opId,
              expectedSeq: work.seq,
            })
          : kind === "stop"
            ? await distillApi.stopSelection(work.workId, {
                operationId: opId,
                expectedSeq: work.seq,
              })
            : await distillApi.resumeSelection(work.workId, {
                operationId: opId,
                expectedSeq: work.seq,
              });
      queryClient.setQueryData(DISTILL_QUERY_KEYS.selectionWork(resp.state.workId), resp.state);
      queryClient.setQueryData<DistillSelectionState[]>(
        DISTILL_QUERY_KEYS.selectionList(styleId),
        (prev) => upsertWorkIntoList(prev, resp.state),
      );
      toast.success(
        kind === "pause"
          ? t("toast.paused")
          : kind === "stop"
            ? t("toast.stopped")
            : t("toast.resumed"),
      );
    } catch (err) {
      const conflict = extractDistillSelectionConflict(err);
      if (conflict?.current) {
        queryClient.setQueryData(
          DISTILL_QUERY_KEYS.selectionWork(conflict.current.workId),
          conflict.current,
        );
        queryClient.setQueryData<DistillSelectionState[]>(
          DISTILL_QUERY_KEYS.selectionList(styleId),
          (prev) => upsertWorkIntoList(prev, conflict.current!),
        );
        toast.info(t("toast.conflictRefreshed"));
      } else {
        toast.error(formatSelectionApiError(err, t, tDistill, isZh));
      }
    } finally {
      busyRef.current = false;
      setBusyAction(false);
    }
  };

  const primaryOpenLabel =
    work.status === "awaiting_review"
      ? t("banner.reviewAction", { count: work.progress.pendingReviewCount })
      : work.status === "needs_verification"
        ? t("banner.verifyAction")
        : work.status === "needs_input"
          ? t("banner.inputAction")
          : t("banner.openAction");

  return (
    <section
      aria-live="polite"
      className={cn(
        "rounded-xl border p-3.5 text-sm space-y-2.5",
        work.status === "awaiting_review" ||
          work.status === "needs_verification" ||
          work.status === "needs_input"
          ? "border-amber-500/40 bg-amber-500/5"
          : work.status === "failed"
            ? "border-destructive/40 bg-destructive/5"
            : "bg-card",
      )}
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2 min-w-0">
          {isActive ? (
            <Loader2 className="size-4 shrink-0 text-primary motion-safe:animate-spin" />
          ) : work.status === "ready" || work.status === "handed_off" ? (
            <CheckCircle2 className="size-4 shrink-0 text-emerald-600 dark:text-emerald-400" />
          ) : work.status === "failed" ? (
            <XCircle className="size-4 shrink-0 text-destructive" />
          ) : work.status === "awaiting_review" ||
            work.status === "needs_verification" ||
            work.status === "needs_input" ? (
            <AlertTriangle className="size-4 shrink-0 text-amber-600 dark:text-amber-400" />
          ) : (
            <Sparkles className="size-4 shrink-0 text-muted-foreground" />
          )}
          <span className="font-medium text-foreground">{t("banner.title")}</span>
          <Badge
            variant={statusBadgeVariant(work.status)}
            className={cn("text-xs", statusBadgeClassName(work.status))}
          >
            {t(`status.${work.status}`)}
          </Badge>
          {work.phase !== "done" && (
            <span className="text-xs text-muted-foreground">{t(`phase.${work.phase}`)}</span>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          {work.status === "running" && (
            <>
              <Button
                type="button"
                variant="outline"
                size="sm"
                className="h-7 gap-1 px-2 text-xs"
                disabled={busyAction}
                onClick={() => void runQuickControl("pause")}
              >
                <Pause className="size-3.5" />
                <span>{t("work.pause")}</span>
              </Button>
              <Button
                type="button"
                variant="ghost"
                size="sm"
                className="h-7 gap-1 px-2 text-xs text-destructive hover:text-destructive"
                disabled={busyAction}
                onClick={() => void runQuickControl("stop")}
              >
                <Square className="size-3.5" />
                <span>{t("work.stop")}</span>
              </Button>
            </>
          )}
          {work.status === "paused" && (
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-7 gap-1 px-2 text-xs"
              disabled={busyAction}
              onClick={() => void runQuickControl("resume")}
            >
              <Play className="size-3.5" />
              <span>{t("work.resume")}</span>
            </Button>
          )}
          {work.status === "ready" &&
            work.finalRanges.length > 0 &&
            work.downstreamJobs.length === 0 && (
              <Button
                type="button"
                size="sm"
                className="h-7 gap-1 px-2.5 text-xs"
                onClick={() => onStartExtractionWithWork(work.workId)}
              >
                <ArrowRight className="size-3.5" />
                <span>{t("banner.proceedAction")}</span>
              </Button>
            )}
          {work.status === "handed_off" &&
            onDownstreamJobStarted &&
            succeededJobs.slice(0, 2).map((item) => {
              const title =
                work.sources.find((s) => s.materialId === item.materialId)?.title ??
                item.materialId;
              return (
                <Button
                  key={`${item.materialId}:${item.jobId}`}
                  type="button"
                  variant="outline"
                  size="sm"
                  className="h-7 gap-1 px-2 text-xs"
                  onClick={() => onDownstreamJobStarted(item.jobId!, item.styleId!)}
                >
                  <ExternalLink className="size-3.5" />
                  <span>
                    {item.styleId !== styleId
                      ? t("banner.openChildStyle", { title })
                      : t("banner.openDownstream")}
                  </span>
                </Button>
              );
            })}
          <Button
            type="button"
            variant={
              work.status === "awaiting_review" ||
              work.status === "needs_verification" ||
              work.status === "needs_input"
                ? "default"
                : "outline"
            }
            size="sm"
            className="h-7 px-2.5 text-xs"
            onClick={() => onOpenSelection(work.workId)}
          >
            {primaryOpenLabel}
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="h-7 gap-1 px-2 text-xs"
            aria-expanded={traceExpanded}
            onClick={() => setTraceExpanded((v) => !v)}
          >
            {traceExpanded ? (
              <ChevronUp className="size-3.5" />
            ) : (
              <ChevronDown className="size-3.5" />
            )}
            <span>{traceExpanded ? t("banner.collapseTrace") : t("banner.expandTrace")}</span>
          </Button>
        </div>
      </div>

      {/* Progress & key metrics */}
      {isActive && work.progress.totalSearchBatches > 0 && (
        <Progress value={progressPercent} className="h-1.5" />
      )}

      <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground tabular-nums">
        <span>
          {t("banner.summaryLine", {
            sources: work.sources.length,
            approved: work.progress.approvedCount,
            candidates: work.progress.candidateCount,
          })}
        </span>
        {work.progress.verifiedReadChars > 0 && (
          <span>
            {t("banner.readVerified", {
              chars: formatCharCount(work.progress.verifiedReadChars, isZh),
            })}
          </span>
        )}
        {work.progress.unverifiedReadChars > 0 && (
          <span className="font-medium text-amber-700 dark:text-amber-300">
            {t("banner.readUnverified", {
              chars: formatCharCount(work.progress.unverifiedReadChars, isZh),
            })}
          </span>
        )}
        {work.progress.finalChars > 0 && (
          <span className="font-medium text-foreground">
            {t("banner.finalRange", {
              chars: formatCharCount(work.progress.finalChars, isZh),
            })}
          </span>
        )}
        {work.totalUsage.totalTokens != null && (
          <span>
            {t("trace.totalUsage")}: {formatTokenCount(work.totalUsage.totalTokens, isZh)}
          </span>
        )}
      </div>

      {work.status === "awaiting_review" && work.progress.pendingReviewCount > 0 && (
        <div className="text-xs text-amber-700 dark:text-amber-300">
          {t("banner.pendingReviewHint", { count: work.progress.pendingReviewCount })}
        </div>
      )}
      {work.status === "needs_verification" && (
        <div role="alert" className="text-xs text-amber-700 dark:text-amber-300">
          {t("banner.unconfirmedBannerHint")}
        </div>
      )}
      {work.insufficientBlockIds.length > 0 && (
        <div className="text-xs text-amber-700 dark:text-amber-300">
          {t("banner.insufficientBannerHint", { count: work.insufficientBlockIds.length })}
        </div>
      )}
      {work.errorCode && work.status === "failed" && (
        <div role="alert" className="text-xs text-destructive">
          {formatSelectionError(work.errorCode, work.errorHttpStatus, t, tDistill, isZh)}
        </div>
      )}

      {/* Expandable traceability summary + history */}
      {traceExpanded && (
        <div className="border-t pt-2 space-y-3">
          <SelectionTraceSummary
            state={work}
            resolveBlockTitle={resolveBlockTitle}
            compact
          />
          {works.length > 1 && (
            <div className="space-y-1.5 border-t pt-2">
              <div className="flex items-center gap-1.5 text-xs font-medium text-foreground">
                <History className="size-3.5" />
                <span>{t("banner.historyCount", { count: works.length })}</span>
              </div>
              <div className="flex flex-wrap gap-1.5">
                {works.map((item) => (
                  <Button
                    key={item.workId}
                    type="button"
                    variant={item.workId === work.workId ? "secondary" : "outline"}
                    size="sm"
                    className="h-7 gap-1.5 px-2 text-[11px]"
                    onClick={() => onOpenSelection(item.workId)}
                  >
                    <span>{t(`status.${item.status}`)}</span>
                    <span className="text-muted-foreground">
                      {formatRelativeTime(item.updatedAt, isZh)}
                    </span>
                  </Button>
                ))}
              </div>
            </div>
          )}
        </div>
      )}
    </section>
  );
}

// ---- Export 2: Full AI Selection Setup, Review, Checkpoint & Trace Dialog ----

type WorkTab = "review" | "query" | "trace" | "reuse";
type CandidateFilter = "all" | "pending_review" | "approved" | "excluded" | "focus";

export function DistillAiSelectionDialog({
  open,
  styleId,
  materials,
  materialMode,
  targetBlocks,
  extractionModel,
  initialWorkId = null,
  onOpenChange,
  onFlushBeforeStart,
  onStartExtractionWithWork,
  onDownstreamJobStarted,
}: DistillAiSelectionDialogProps) {
  const { t, i18n: i18nInst } = useTranslation(NS);
  const { t: tDistill } = useTranslation("distill");
  const isZh = i18nInst.language.startsWith("zh");
  const settings = useSettingsStore((s) => s.settings);
  const canDistill = isDistillAvailable(settings);
  const queryClient = useQueryClient();

  const canOperate = open && canDistill && Boolean(styleId);

  // Active work ID being inspected/managed; null => Setup view for launching new work.
  const [activeWorkId, setActiveWorkId] = React.useState<string | null>(initialWorkId ?? null);

  // Sync initialWorkId whenever dialog opens.
  React.useEffect(() => {
    if (open) {
      setActiveWorkId(initialWorkId ?? null);
    }
  }, [initialWorkId, open]);

  // Existing works list for this style (only fetched when dialog is open & allowed).
  const listQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.selectionList(styleId ?? ""),
    queryFn: ({ signal }) => distillApi.listSelectionWorks(styleId!, { signal }),
    enabled: canOperate,
    retry: false,
    staleTime: 10_000,
  });

  const works = listQuery.data ?? [];
  const initialWorkFromList = React.useMemo(
    () => (activeWorkId ? works.find((w) => w.workId === activeWorkId) ?? null : null),
    [activeWorkId, works],
  );

  const {
    state: workState,
    isPolling,
    reconnecting,
    applySnapshot,
    refreshNow,
  } = useSelectionWorkPolling({
    enabled: canOperate && Boolean(activeWorkId),
    styleId,
    workId: activeWorkId,
    initialState: initialWorkFromList,
  });

  const blockTitleMap = React.useMemo(() => {
    const map = new Map<string, string>();
    for (const blk of targetBlocks) {
      map.set(blk.id, resolveBlockDisplayTitle(blk, tDistill));
    }
    return map;
  }, [targetBlocks, tDistill]);

  const resolveBlockTitle = React.useCallback(
    (blockId: string | null | undefined) => {
      if (!blockId) return t("candidates.generalPurpose");
      return (
        blockTitleMap.get(blockId) ??
        resolveBlockDisplayTitle({ key: blockId, title: blockId }, tDistill)
      );
    },
    [blockTitleMap, t, tDistill],
  );

  // ---- Setup form state ----
  const [selectorModel, setSelectorModel] = React.useState<DistillModelSelection | null>(null);
  const [generalQuery, setGeneralQuery] = React.useState("");
  const [blockQueries, setBlockQueries] = React.useState<Record<string, string>>({});
  const [blockQueriesOpen, setBlockQueriesOpen] = React.useState(false);
  const [reviewEnabled, setReviewEnabled] = React.useState(false);
  const [reviewCadence, setReviewCadence] = React.useState<"first_only" | "every_time">(
    "first_only",
  );
  const [includeManualFocus, setIncludeManualFocus] = React.useState(true);
  const [autoHandoff, setAutoHandoff] = React.useState(true);
  const [previewData, setPreviewData] = React.useState<DistillSelectionPreview | null>(null);
  const [previewLoading, setPreviewLoading] = React.useState(false);
  const [previewError, setPreviewError] = React.useState<string | null>(null);

  // Idempotent operationId for start/reuse attempts to prevent accidental duplicates.
  const startOpIdRef = React.useRef<string>(createDistillOperationId());
  const actionBusyRef = React.useRef(false);
  const [busyLabel, setBusyLabel] = React.useState<string | null>(null);

  // Track active/handed-off transitions inside dialog to trigger onDownstreamJobStarted once.
  const observedActiveRef = React.useRef<Set<string>>(new Set());
  const notifiedDownstreamRef = React.useRef<Set<string>>(new Set());

  React.useEffect(() => {
    if (!workState) return;
    if (isDistillSelectionActive(workState.status)) {
      observedActiveRef.current.add(workState.workId);
      return;
    }
    if (workState.status === "handed_off" && observedActiveRef.current.has(workState.workId)) {
      const succeeded = workState.downstreamJobs.filter((j) => j.jobId && j.styleId && !j.errorCode);
      const hasFailed = workState.downstreamJobs.some((j) => Boolean(j.errorCode));
      if (succeeded.length === 1 && !hasFailed) {
        const item = succeeded[0];
        const key = `${workState.workId}:${workState.downstreamOperationId ?? ""}:${item.jobId}:${item.styleId}`;
        if (!notifiedDownstreamRef.current.has(key)) {
          notifiedDownstreamRef.current.add(key);
          onDownstreamJobStarted(item.jobId!, item.styleId!);
        }
      }
    }
  }, [onDownstreamJobStarted, workState]);

  const effectiveReviewMode: DistillSelectionReviewMode = reviewEnabled ? reviewCadence : "auto";

  // Active materials with valid manual sampling focus ranges.
  const manualFocusSummary = React.useMemo(() => {
    let books = 0;
    let rangeCount = 0;
    let chars = 0;
    const focusMap: Record<string, DistillTextRange[]> = {};
    for (const mat of materials) {
      if (!mat.active) continue;
      const sampling = getMaterialSampling(mat);
      if (sampling.mode === "manual" && sampling.ranges.length > 0) {
        const effective = intersectRanges(sampling.ranges, computeAllowedRanges(mat));
        if (effective.length > 0) {
          books += 1;
          rangeCount += effective.length;
          chars += sumRangeChars(effective);
          focusMap[mat.id] = effective;
        }
      }
    }
    return { books, rangeCount, chars, focusMap };
  }, [materials]);

  const activeMaterials = React.useMemo(
    () => materials.filter((m) => m.active),
    [materials],
  );

  const normalizedBlockQueries = React.useMemo(() => {
    const out: Record<string, string> = {};
    for (const [k, v] of Object.entries(blockQueries)) {
      const trimmed = v.trim();
      if (trimmed) out[k] = trimmed;
    }
    return out;
  }, [blockQueries]);

  const hasAnyQueryOrFocus =
    generalQuery.trim().length > 0 ||
    Object.keys(normalizedBlockQueries).length > 0 ||
    (includeManualFocus && manualFocusSummary.rangeCount > 0);

  // Reset startOpId whenever setup parameters change.
  React.useEffect(() => {
    startOpIdRef.current = createDistillOperationId();
  }, [
    autoHandoff,
    effectiveReviewMode,
    generalQuery,
    includeManualFocus,
    materialMode,
    normalizedBlockQueries,
    selectorModel,
    styleId,
  ]);

  // Debounced server preview while in setup mode.
  const buildPreviewRequest = React.useCallback((): DistillSelectionStartRequest | null => {
    if (!styleId || activeMaterials.length === 0) return null;
    return {
      styleId,
      materials: activeMaterials.map((m) => ({ id: m.id, revision: m.revision })),
      materialMode,
      generalQuery: generalQuery.trim(),
      blockQueries: normalizedBlockQueries,
      selectorModel: selectorModel ?? extractionModel ?? null,
      distillModel: extractionModel ?? null,
      reviewMode: effectiveReviewMode,
      focusRanges: includeManualFocus ? manualFocusSummary.focusMap : {},
      includeManualSamplingAsFocus: includeManualFocus && manualFocusSummary.rangeCount > 0,
      selectedBlockIds: targetBlocks.map((b) => b.id),
      autoHandoff,
    };
  }, [
    activeMaterials,
    autoHandoff,
    effectiveReviewMode,
    extractionModel,
    generalQuery,
    includeManualFocus,
    manualFocusSummary.focusMap,
    manualFocusSummary.rangeCount,
    materialMode,
    normalizedBlockQueries,
    selectorModel,
    styleId,
    targetBlocks,
  ]);

  const runPreview = React.useCallback(
    async (signal?: AbortSignal) => {
      const req = buildPreviewRequest();
      if (!req) {
        setPreviewData(null);
        setPreviewError(null);
        return;
      }
      setPreviewLoading(true);
      setPreviewError(null);
      try {
        const res = await distillApi.previewSelection(req, { signal });
        if (signal?.aborted) return;
        setPreviewData(res);
      } catch (err) {
        if (signal?.aborted || (err instanceof Error && err.name === "AbortError")) return;
        setPreviewError(formatSelectionApiError(err, t, tDistill, isZh));
      } finally {
        if (!signal?.aborted) setPreviewLoading(false);
      }
    },
    [buildPreviewRequest, isZh, t, tDistill],
  );

  React.useEffect(() => {
    if (!canOperate || activeWorkId !== null) return;
    if (activeMaterials.length === 0) {
      setPreviewData(null);
      return;
    }
    const controller = new AbortController();
    const timer = setTimeout(() => {
      void runPreview(controller.signal);
    }, 350);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [activeMaterials.length, activeWorkId, canOperate, runPreview]);

  // ---- Work view tabs & staged review state ----
  const [workTab, setWorkTab] = React.useState<WorkTab>("review");
  const [candidateFilter, setCandidateFilter] = React.useState<CandidateFilter>("all");
  const [materialFilter, setMaterialFilter] = React.useState<string>(ALL_MATERIALS_SENTINEL);
  const [manualPickerOpen, setManualPickerOpen] = React.useState(false);

  const [stagedDecisions, setStagedDecisions] = React.useState<
    Record<string, "approve" | "exclude">
  >({});
  const [stagedFocus, setStagedFocus] = React.useState<Record<string, boolean>>({});
  const [stagedAdjustments, setStagedAdjustments] = React.useState<
    Record<string, DistillTextRange>
  >({});
  const [stagedManualAdditions, setStagedManualAdditions] = React.useState<
    DistillSelectionManualAdd[]
  >([]);
  const [switchToAuto, setSwitchToAuto] = React.useState(false);

  // Follow-up query editor state (synced from active work)
  const [followupGeneralQuery, setFollowupGeneralQuery] = React.useState("");
  const [followupBlockQueries, setFollowupBlockQueries] = React.useState<Record<string, string>>(
    {},
  );

  // Model recovery override state (for failed / paused / needs_verification)
  const [recoverySelectorOverride, setRecoverySelectorOverride] =
    React.useState<DistillModelSelection | null>(null);
  const [recoveryDistillOverride, setRecoveryDistillOverride] =
    React.useState<DistillModelSelection | null>(null);
  const [recoveryNonStream, setRecoveryNonStream] = React.useState(false);

  // Reuse inspection state
  const [reuseReport, setReuseReport] = React.useState<DistillSelectionReuseReport | null>(null);
  const [reuseLoading, setReuseLoading] = React.useState(false);
  const [reuseError, setReuseError] = React.useState<string | null>(null);

  // Reset staged review edits whenever workId or seq changes (prevents applying stale edits).
  const lastSeqKeyRef = React.useRef<string>("");
  React.useEffect(() => {
    const key = workState ? `${workState.workId}:${workState.seq}` : "";
    if (key === lastSeqKeyRef.current) return;
    lastSeqKeyRef.current = key;
    setStagedDecisions({});
    setStagedFocus({});
    setStagedAdjustments({});
    setStagedManualAdditions([]);
    setSwitchToAuto(false);
    setRecoveryNonStream(false);
    if (workState) {
      setFollowupGeneralQuery(workState.generalQuery);
      setFollowupBlockQueries(workState.blockQueries);
      if (workState.status === "awaiting_review" && workState.progress.pendingReviewCount > 0) {
        setCandidateFilter("pending_review");
        setWorkTab("review");
      } else if (workState.status === "needs_input") {
        setWorkTab("query");
      }
    }
  }, [workState]);

  // Reset reuse report when switching work.
  React.useEffect(() => {
    setReuseReport(null);
    setReuseError(null);
    setRecoverySelectorOverride(null);
    setRecoveryDistillOverride(null);
  }, [activeWorkId]);

  // ---- Atomic action runner (prevents duplicate POSTs, handles 409 seq conflicts) ----
  const runExclusiveAction = React.useCallback(
    async <T,>(label: string, fn: () => Promise<T>): Promise<T | null> => {
      if (actionBusyRef.current) return null;
      actionBusyRef.current = true;
      setBusyLabel(label);
      try {
        return await fn();
      } catch (err) {
        const conflict = extractDistillSelectionConflict(err);
        if (conflict?.current) {
          applySnapshot(conflict.current);
          toast.info(t("toast.conflictRefreshed"));
        } else if (
          conflict?.errorCode === "selection_already_active" &&
          conflict.activeWorkId
        ) {
          toast.info(formatSelectionError(conflict.errorCode, conflict.httpStatus, t, tDistill, isZh));
          setActiveWorkId(conflict.activeWorkId);
        } else {
          toast.error(formatSelectionApiError(err, t, tDistill, isZh));
        }
        return null;
      } finally {
        actionBusyRef.current = false;
        setBusyLabel(null);
      }
    },
    [applySnapshot, isZh, t, tDistill],
  );

  // ---- Start new selection (flushes host drafts first!) ----
  const handleStartSelection = async () => {
    if (!styleId || !hasAnyQueryOrFocus) return;
    await runExclusiveAction("start", async () => {
      const ctx: DistillAiSelectionStartContext | null = await onFlushBeforeStart();
      if (!ctx) return;

      const focusMap: Record<string, DistillTextRange[]> = {};
      if (includeManualFocus) {
        for (const mat of ctx.materials) {
          const sampling = getMaterialSampling(mat);
          if (sampling.mode === "manual" && sampling.ranges.length > 0) {
            const eff = intersectRanges(sampling.ranges, computeAllowedRanges(mat));
            if (eff.length > 0) focusMap[mat.id] = eff;
          }
        }
      }

      const resolvedDistillModel = ctx.startJobRequest.modelConfig ?? extractionModel ?? null;
      const request: DistillSelectionStartRequest = {
        operationId: startOpIdRef.current,
        styleId: ctx.styleId,
        baseStyleRevision: ctx.styleRevision,
        materials: ctx.materialRefs,
        materialMode: ctx.materialMode,
        generalQuery: generalQuery.trim(),
        blockQueries: normalizedBlockQueries,
        selectorModel: selectorModel ?? resolvedDistillModel,
        distillModel: resolvedDistillModel,
        reviewMode: effectiveReviewMode,
        focusRanges: focusMap,
        includeManualSamplingAsFocus: includeManualFocus && Object.keys(focusMap).length > 0,
        targetMode: ctx.startJobRequest.extractTargetMode ?? null,
        selectedBlockIds:
          ctx.startJobRequest.selectedBlockIds ?? ctx.targetBlocks.map((b) => b.id),
        templateIdOverride: ctx.startJobRequest.templateId ?? null,
        templateOverride: ctx.startJobRequest.templateSnapshot ?? null,
        outputFormatOverride: ctx.startJobRequest.outputFormatOverride ?? null,
        blockOverrides: ctx.startJobRequest.blockOverrides,
        supplementOverride: ctx.startJobRequest.supplementText ?? null,
        batchOptions: ctx.startJobRequest.batchOptions,
        autoHandoff,
      };

      const created = await distillApi.startSelection(request);
      startOpIdRef.current = createDistillOperationId();
      observedActiveRef.current.add(created.workId);
      applySnapshot(created);
      setActiveWorkId(created.workId);
      setWorkTab("review");
      toast.success(t("toast.started"));
    });
  };

  // ---- Review submission ----
  const handleSubmitReview = async (confirmAndContinue: boolean) => {
    if (!workState) return;
    await runExclusiveAction("review", async () => {
      const approveIds: string[] = [];
      const excludeIds: string[] = [];
      for (const [id, decision] of Object.entries(stagedDecisions)) {
        if (decision === "approve") approveIds.push(id);
        else if (decision === "exclude") excludeIds.push(id);
      }
      const focusIds: string[] = [];
      const unfocusIds: string[] = [];
      for (const [id, nextFocus] of Object.entries(stagedFocus)) {
        if (nextFocus) focusIds.push(id);
        else unfocusIds.push(id);
      }
      const adjustments: DistillSelectionCandidateAdjustment[] = Object.entries(
        stagedAdjustments,
      ).map(([candidateId, r]) => ({
        candidateId,
        start: r.start,
        end: r.end,
      }));

      const action: DistillSelectionReviewAction = {
        operationId: createDistillOperationId(),
        expectedSeq: workState.seq,
        // Null approveIds on confirmAndContinue tells backend to approve all remaining non-excluded pending items.
        approveIds: confirmAndContinue ? null : approveIds,
        excludeIds,
        adjustments,
        focusIds,
        unfocusIds,
        manualAdditions: stagedManualAdditions,
        switchToAuto,
        confirmAndContinue,
      };

      const resp = await distillApi.reviewSelection(workState.workId, action);
      if (isDistillSelectionActive(resp.state.status)) {
        observedActiveRef.current.add(resp.state.workId);
      }
      applySnapshot(resp.state);
      toast.success(confirmAndContinue ? t("toast.reviewContinued") : t("toast.reviewSaved"));
    });
  };

  // ---- Control actions (pause / stop / resume / proceed / followup search / reuse) ----
  const handlePause = () => {
    if (!workState) return;
    void runExclusiveAction("pause", async () => {
      const resp = await distillApi.pauseSelection(workState.workId, {
        operationId: createDistillOperationId(),
        expectedSeq: workState.seq,
      });
      applySnapshot(resp.state);
      toast.success(t("toast.paused"));
    });
  };

  const handleStop = () => {
    if (!workState) return;
    void runExclusiveAction("stop", async () => {
      const resp = await distillApi.stopSelection(workState.workId, {
        operationId: createDistillOperationId(),
        expectedSeq: workState.seq,
      });
      applySnapshot(resp.state);
      toast.success(t("toast.stopped"));
    });
  };

  const handleResume = (options?: {
    resendUnconfirmed?: boolean;
    skipUnconfirmed?: boolean;
    useRecoveryOverrides?: boolean;
  }) => {
    if (!workState) return;
    void runExclusiveAction("resume", async () => {
      let selectorOverride = options?.useRecoveryOverrides ? recoverySelectorOverride : null;
      let distillOverride = options?.useRecoveryOverrides ? recoveryDistillOverride : null;
      if (options?.useRecoveryOverrides && recoveryNonStream) {
        const baseSel = selectorOverride ?? workState.selectorModel;
        const baseDis = distillOverride ?? workState.distillModel;
        if (!isCliModel(settings, baseSel.modelId)) {
          selectorOverride = { ...baseSel, streamOverride: false };
        }
        if (!isCliModel(settings, baseDis.modelId)) {
          distillOverride = { ...baseDis, streamOverride: false };
        }
      }
      const resp = await distillApi.resumeSelection(workState.workId, {
        operationId: createDistillOperationId(),
        expectedSeq: workState.seq,
        resendUnconfirmed: options?.resendUnconfirmed ?? false,
        skipUnconfirmed: options?.skipUnconfirmed ?? false,
        selectorModelOverride: selectorOverride,
        distillModelOverride: distillOverride,
      });
      observedActiveRef.current.add(resp.state.workId);
      applySnapshot(resp.state);
      toast.success(t("toast.resumed"));
    });
  };

  const handleProceedWithCurrent = () => {
    if (!workState) return;
    void runExclusiveAction("proceed", async () => {
      const resp = await distillApi.proceedSelection(workState.workId, {
        operationId: createDistillOperationId(),
        expectedSeq: workState.seq,
        autoHandoff: true,
      });
      observedActiveRef.current.add(resp.state.workId);
      applySnapshot(resp.state);
      toast.success(t("toast.proceeded"));
    });
  };

  const handleFollowupSearch = async (extraManualAdditions: DistillSelectionManualAdd[] = []) => {
    if (!workState) return;
    await runExclusiveAction("search", async () => {
      const cleanedBlocks: Record<string, string> = {};
      for (const [k, v] of Object.entries(followupBlockQueries)) {
        const trimmed = v.trim();
        if (trimmed) cleanedBlocks[k] = trimmed;
      }
      const resp = await distillApi.updateSelectionQuery(workState.workId, {
        operationId: createDistillOperationId(),
        expectedSeq: workState.seq,
        generalQuery: followupGeneralQuery.trim(),
        blockQueries: cleanedBlocks,
        manualAdditions: extraManualAdditions,
      });
      observedActiveRef.current.add(resp.state.workId);
      applySnapshot(resp.state);
      setWorkTab("review");
      toast.success(t("toast.queryUpdated"));
    });
  };

  const handleInspectReuse = async () => {
    if (!workState) return;
    setReuseLoading(true);
    setReuseError(null);
    try {
      const report = await distillApi.inspectSelectionReuse(workState.workId);
      setReuseReport(report);
      queryClient.setQueryData(DISTILL_QUERY_KEYS.selectionReuse(workState.workId), report);
    } catch (err) {
      setReuseError(formatSelectionApiError(err, t, tDistill, isZh));
    } finally {
      setReuseLoading(false);
    }
  };

  const handleApplyReuse = async () => {
    if (!workState) return;
    await runExclusiveAction("reuse", async () => {
      const ctx = await onFlushBeforeStart();
      if (!ctx) return;
      const created = await distillApi.reuseSelection(workState.workId, {
        operationId: createDistillOperationId(),
        sourceWorkId: workState.workId,
        baseStyleRevision: ctx.styleRevision,
        materials: ctx.materialRefs,
        selectorModel: selectorModel ?? workState.selectorModel,
        distillModel: ctx.startJobRequest.modelConfig ?? workState.distillModel,
        reviewMode: workState.reviewMode,
        autoHandoff: workState.autoHandoff,
      });
      observedActiveRef.current.add(created.workId);
      applySnapshot(created);
      setActiveWorkId(created.workId);
      setWorkTab("review");
      toast.success(t("toast.reused"));
    });
  };

  // ---- Filtered candidates ----
  const filteredCandidates = React.useMemo(() => {
    if (!workState) return [];
    return workState.candidates.filter((c) => {
      if (materialFilter !== ALL_MATERIALS_SENTINEL && c.materialId !== materialFilter) {
        return false;
      }
      const effStatus =
        stagedDecisions[c.id] === "approve"
          ? "approved"
          : stagedDecisions[c.id] === "exclude"
            ? "excluded"
            : c.status;
      const effFocus = stagedFocus[c.id] ?? c.isFocus;
      switch (candidateFilter) {
        case "pending_review":
          return c.status === "pending_review";
        case "approved":
          return effStatus === "approved";
        case "excluded":
          return effStatus === "excluded";
        case "focus":
          return effFocus;
        default:
          return true;
      }
    });
  }, [candidateFilter, materialFilter, stagedDecisions, stagedFocus, workState]);

  const stagedChangeCount =
    Object.keys(stagedDecisions).length +
    Object.keys(stagedFocus).length +
    Object.keys(stagedAdjustments).length +
    stagedManualAdditions.length +
    (switchToAuto ? 1 : 0);

  const attentionWork = React.useMemo(
    () => works.find((w) => isSelectionNeedsAttention(w.status)) ?? null,
    [works],
  );

  const previewBlockingError =
    (previewData?.validationErrorCode &&
    previewData.validationErrorCode !== "selection_empty_query"
      ? previewData.validationErrorCode
      : null) ??
    (!previewData?.selectorModelReady ? previewData?.selectorErrorCode : null) ??
    (!previewData?.distillModelReady ? previewData?.distillErrorCode : null) ??
    null;

  const canFollowupSearch =
    workState != null &&
    (workState.status === "needs_input" ||
      workState.status === "paused" ||
      workState.status === "stopped" ||
      workState.status === "awaiting_review");

  const canInspectReuse =
    workState != null &&
    !isDistillSelectionActive(workState.status) &&
    workState.status !== "needs_verification";

  const sourceCharLengthMap = React.useMemo(() => {
    const map = new Map<string, number>();
    if (workState) {
      for (const s of workState.sources) map.set(s.materialId, s.charLength);
    }
    return map;
  }, [workState]);

  const inheritedDistillChoice: ModelChoice = React.useMemo(
    () => ({
      modelId: extractionModel?.modelId ?? null,
      cliEffort: extractionModel?.thinkingEffort ?? null,
    }),
    [extractionModel?.modelId, extractionModel?.thinkingEffort],
  );

  const filledBlockQueryCount = Object.keys(normalizedBlockQueries).length;

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="flex max-h-[90vh] flex-col gap-0 overflow-hidden p-0 sm:max-w-4xl">
        {/* Top Header */}
        <DialogHeader className="shrink-0 border-b px-5 py-4">
          <div className="flex flex-wrap items-center justify-between gap-2 pr-6">
            <div className="min-w-0">
              <DialogTitle className="flex items-center gap-2">
                <Sparkles className="size-4 text-primary" />
                <span>{t("title")}</span>
              </DialogTitle>
              <DialogDescription className="mt-0.5">{t("subtitle")}</DialogDescription>
            </div>

            {/* Switch between Setup and existing/history works */}
            <div className="flex flex-wrap items-center gap-1.5">
              {works.length > 0 && (
                <Select
                  value={activeWorkId ?? "__new__"}
                  onValueChange={(val) => {
                    setActiveWorkId(val === "__new__" ? null : val);
                  }}
                >
                  <SelectTrigger
                    aria-label={t("setup.switchWork")}
                    className="h-8 w-44 text-xs"
                  >
                    <SelectValue />
                  </SelectTrigger>
                  <SelectContent>
                    <SelectItem value="__new__">+ {t("setup.newWork")}</SelectItem>
                    {works.map((w) => (
                      <SelectItem key={w.workId} value={w.workId}>
                        {t(`status.${w.status}`)} · {formatRelativeTime(w.updatedAt, isZh)}
                      </SelectItem>
                    ))}
                  </SelectContent>
                </Select>
              )}
              {activeWorkId !== null && !attentionWork && (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  className="h-8 gap-1 px-2.5 text-xs"
                  onClick={() => setActiveWorkId(null)}
                >
                  <Plus className="size-3.5" />
                  <span>{t("setup.newWork")}</span>
                </Button>
              )}
            </div>
          </div>
        </DialogHeader>

        {/* Scrollable Body */}
        <div className="min-h-0 flex-1 overflow-y-auto px-5 py-4 space-y-4">
          {!styleId || !canDistill ? (
            <div className="rounded-lg border border-dashed p-6 text-center text-sm text-muted-foreground">
              {tDistill("nav.unavailableDesc")}
            </div>
          ) : activeWorkId === null ? (
            /* ================= SETUP VIEW ================= */
            <div className="space-y-4">
              {attentionWork && (
                <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3.5 py-2.5 text-xs">
                  <div className="flex items-center gap-2 text-amber-800 dark:text-amber-200">
                    <AlertTriangle className="size-4 shrink-0" />
                    <span>{t("setup.activeWorkNotice")}</span>
                  </div>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    className="h-7 px-2.5 text-xs"
                    onClick={() => setActiveWorkId(attentionWork.workId)}
                  >
                    {t("setup.openExisting")}
                  </Button>
                </div>
              )}

              {activeMaterials.length === 0 ? (
                <div className="rounded-xl border border-dashed p-6 text-center text-sm text-muted-foreground">
                  {t("setup.noMaterials")}
                </div>
              ) : (
                <>
                  {/* Two-stage destination disclosure */}
                  <section className="rounded-xl border bg-muted/20 p-3.5 space-y-3">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div>
                        <h3 className="text-sm font-medium text-foreground">
                          {t("setup.disclosureTitle")}
                        </h3>
                        <p className="text-xs text-muted-foreground">{t("setup.disclosureDesc")}</p>
                      </div>
                      <div className="flex items-center gap-2">
                        <Badge variant="outline" className="text-xs">
                          {t(`materialMode.${materialMode}`)}
                        </Badge>
                        <Button
                          type="button"
                          variant="ghost"
                          size="sm"
                          className="h-7 gap-1 px-2 text-xs"
                          disabled={previewLoading}
                          onClick={() => void runPreview()}
                        >
                          <RefreshCw
                            className={cn("size-3.5", previewLoading && "motion-safe:animate-spin")}
                          />
                          <span>{t("setup.previewRefresh")}</span>
                        </Button>
                      </div>
                    </div>

                    <div className="grid gap-2.5 sm:grid-cols-2 text-xs">
                      <div className="rounded-lg border bg-background p-2.5 space-y-1">
                        <div className="flex items-center justify-between gap-2">
                          <span className="font-medium text-foreground">
                            {t("setup.stage1Title")}
                          </span>
                          {previewData && (
                            <Badge
                              variant={previewData.selectorModelReady ? "secondary" : "destructive"}
                              className="text-[10px]"
                            >
                              {previewData.selectorModelReady
                                ? t("setup.modelReady")
                                : t("setup.modelIssue")}
                            </Badge>
                          )}
                        </div>
                        <div className="font-medium text-primary">
                          {formatModelLabel(
                            previewData?.selectorModel ?? selectorModel ?? extractionModel,
                            settings,
                            t("setup.modelUnset"),
                          )}
                        </div>
                        <p className="text-[11px] text-muted-foreground">
                          {t("setup.stage1Detail")}
                        </p>
                      </div>

                      <div className="rounded-lg border bg-background p-2.5 space-y-1">
                        <div className="flex items-center justify-between gap-2">
                          <span className="font-medium text-foreground">
                            {t("setup.stage2Title")}
                          </span>
                          {previewData && (
                            <Badge
                              variant={previewData.distillModelReady ? "secondary" : "destructive"}
                              className="text-[10px]"
                            >
                              {previewData.distillModelReady
                                ? t("setup.modelReady")
                                : t("setup.modelIssue")}
                            </Badge>
                          )}
                        </div>
                        <div className="font-medium text-primary">
                          {formatModelLabel(
                            previewData?.distillModel ?? extractionModel,
                            settings,
                            t("setup.modelUnset"),
                          )}
                        </div>
                        <p className="text-[11px] text-muted-foreground">
                          {t("setup.stage2Detail")}
                        </p>
                      </div>
                    </div>

                    {/* Sources included in search */}
                    <div className="space-y-1.5 text-xs">
                      <div className="font-medium text-foreground">
                        {t("setup.sourcesTitle", {
                          count: previewData?.sources.length ?? activeMaterials.length,
                        })}
                      </div>
                      <div className="flex flex-wrap gap-1.5">
                        {previewData
                          ? previewData.sources.map((src) => (
                              <div
                                key={src.materialId}
                                className="flex items-center gap-1.5 rounded-md border bg-background px-2 py-1 text-[11px]"
                              >
                                <BookOpen className="size-3 text-muted-foreground" />
                                <span className="font-medium text-foreground">{src.title}</span>
                                <span className="text-muted-foreground tabular-nums">
                                  {t("setup.sourceMeta", {
                                    allowed: formatCharCount(src.allowedChars, isZh),
                                    excluded: src.excludedRangeCount,
                                  })}
                                </span>
                                {src.focusChars > 0 && (
                                  <Badge variant="outline" className="text-[10px]">
                                    {t("setup.sourceFocus", {
                                      chars: formatCharCount(src.focusChars, isZh),
                                    })}
                                  </Badge>
                                )}
                                {!src.textAvailable && (
                                  <Badge variant="destructive" className="text-[10px]">
                                    {t("setup.sourceUnavailable")}
                                  </Badge>
                                )}
                              </div>
                            ))
                          : activeMaterials.map((mat) => {
                              const allowedChars = sumRangeChars(computeAllowedRanges(mat));
                              return (
                                <div
                                  key={mat.id}
                                  className="flex items-center gap-1.5 rounded-md border bg-background px-2 py-1 text-[11px]"
                                >
                                  <BookOpen className="size-3 text-muted-foreground" />
                                  <span className="font-medium text-foreground">{mat.title}</span>
                                  <span className="text-muted-foreground tabular-nums">
                                    {t("setup.sourceMeta", {
                                      allowed: formatCharCount(allowedChars, isZh),
                                      excluded: mat.excluded?.length ?? 0,
                                    })}
                                  </span>
                                </div>
                              );
                            })}
                      </div>
                    </div>

                    {previewData && previewData.uncoveredBlockIds.length > 0 && (
                      <div className="rounded-md border border-amber-500/40 bg-amber-500/10 p-2 text-xs text-amber-800 dark:text-amber-200">
                        <div className="mb-1 font-medium">{t("setup.uncoveredBlocksTitle")}</div>
                        <div className="flex flex-wrap gap-1">
                          {previewData.uncoveredBlockIds.map((bid) => (
                            <Badge key={bid} variant="outline" className="text-[11px]">
                              {resolveBlockTitle(bid)}
                            </Badge>
                          ))}
                        </div>
                      </div>
                    )}

                    {(previewError || previewBlockingError) && (
                      <div
                        role="alert"
                        className="rounded-md border border-destructive/40 bg-destructive/10 px-2.5 py-2 text-xs text-destructive"
                      >
                        {previewError ??
                          formatSelectionError(previewBlockingError, null, t, tDistill, isZh)}
                      </div>
                    )}
                  </section>

                  {/* Selector Model */}
                  <section className="rounded-xl border p-3.5 space-y-2">
                    <ModelField
                      label={t("setup.selectorModelLabel")}
                      choice={{
                        modelId: selectorModel?.modelId ?? null,
                        cliEffort: selectorModel?.thinkingEffort ?? null,
                      }}
                      inherited={inheritedDistillChoice}
                      follow={t("setup.followDistillModel")}
                      allow={(model) => !isSiwcModel(settings, model)}
                      onChange={(choice) => {
                        setSelectorModel(buildModelSelection(settings, choice, null));
                      }}
                    />
                    <p className="text-xs text-muted-foreground">{t("setup.selectorModelHint")}</p>
                  </section>

                  {/* Search Requirements: General + Per-block */}
                  <section className="rounded-xl border p-3.5 space-y-3">
                    <SettingsField
                      label={t("setup.generalQueryLabel")}
                      hint={t("setup.generalQueryHint")}
                    >
                      <Textarea
                        rows={3}
                        value={generalQuery}
                        onChange={(e) => setGeneralQuery(e.target.value)}
                        placeholder={t("setup.generalQueryPlaceholder")}
                      />
                    </SettingsField>

                    {targetBlocks.length > 0 && (
                      <div className="space-y-2 border-t pt-2.5">
                        <Button
                          type="button"
                          variant="ghost"
                          size="sm"
                          className="h-7 gap-1.5 px-2 text-xs"
                          aria-expanded={blockQueriesOpen}
                          onClick={() => setBlockQueriesOpen((v) => !v)}
                        >
                          {blockQueriesOpen ? (
                            <ChevronUp className="size-3.5" />
                          ) : (
                            <ChevronDown className="size-3.5" />
                          )}
                          <span>
                            {blockQueriesOpen
                              ? t("setup.blockQueriesCollapse")
                              : t("setup.blockQueriesToggle", { count: filledBlockQueryCount })}
                          </span>
                        </Button>

                        {blockQueriesOpen && (
                          <div className="grid gap-2.5 sm:grid-cols-2 pt-1">
                            {targetBlocks.map((blk) => {
                              const title = resolveBlockDisplayTitle(blk, tDistill);
                              return (
                                <label key={blk.id} className="space-y-1 text-xs">
                                  <span className="font-medium text-foreground">{title}</span>
                                  <Textarea
                                    rows={2}
                                    value={blockQueries[blk.id] ?? ""}
                                    onChange={(e) =>
                                      setBlockQueries((prev) => ({
                                        ...prev,
                                        [blk.id]: e.target.value,
                                      }))
                                    }
                                    placeholder={t("setup.blockQueryPlaceholder", { block: title })}
                                    className="text-xs"
                                  />
                                </label>
                              );
                            })}
                          </div>
                        )}
                      </div>
                    )}
                  </section>

                  {/* Three Review Modes + Focus + Auto-handoff */}
                  <section className="rounded-xl border p-3.5 space-y-3.5">
                    <div className="flex items-start justify-between gap-3">
                      <div className="space-y-0.5">
                        <div className="text-sm font-medium text-foreground">
                          {t("setup.reviewToggleLabel")}
                        </div>
                        <p className="text-xs text-muted-foreground">
                          {t("setup.reviewToggleDesc")}
                        </p>
                      </div>
                      <Switch
                        aria-label={t("setup.reviewToggleLabel")}
                        checked={reviewEnabled}
                        onCheckedChange={setReviewEnabled}
                      />
                    </div>

                    {reviewEnabled ? (
                      <div className="space-y-2 rounded-lg border bg-muted/20 p-2.5">
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <span className="text-xs font-medium text-foreground">
                            {t("setup.reviewPolicyLabel")}
                          </span>
                          <DistillSegmented
                            value={reviewCadence}
                            onChange={setReviewCadence}
                            options={[
                              { value: "first_only", label: t("reviewMode.first_only") },
                              { value: "every_time", label: t("reviewMode.every_time") },
                            ]}
                          />
                        </div>
                        <p className="text-xs text-muted-foreground">
                          {reviewCadence === "first_only"
                            ? t("setup.reviewFirstOnlyHint")
                            : t("setup.reviewEveryTimeHint")}
                        </p>
                      </div>
                    ) : (
                      <p className="text-xs text-muted-foreground">{t("setup.reviewAutoHint")}</p>
                    )}

                    {/* Manual focus ranges */}
                    {manualFocusSummary.rangeCount > 0 && (
                      <div className="space-y-1.5 border-t pt-3">
                        <div className="flex items-start justify-between gap-3">
                          <div className="space-y-0.5">
                            <div className="text-sm font-medium text-foreground">
                              {t("setup.focusIncludeLabel")}
                            </div>
                            <p className="text-xs text-muted-foreground">
                              {t("setup.focusSummary", {
                                books: manualFocusSummary.books,
                                ranges: manualFocusSummary.rangeCount,
                                chars: formatCharCount(manualFocusSummary.chars, isZh),
                              })}
                            </p>
                          </div>
                          <Switch
                            aria-label={t("setup.focusIncludeLabel")}
                            checked={includeManualFocus}
                            onCheckedChange={setIncludeManualFocus}
                          />
                        </div>
                      </div>
                    )}

                    {/* Auto handoff */}
                    <div className="flex items-start justify-between gap-3 border-t pt-3">
                      <div className="space-y-0.5">
                        <div className="text-sm font-medium text-foreground">
                          {t("setup.autoHandoffLabel")}
                        </div>
                        <p className="text-xs text-muted-foreground">
                          {t("setup.autoHandoffDesc")}
                        </p>
                      </div>
                      <Switch
                        aria-label={t("setup.autoHandoffLabel")}
                        checked={autoHandoff}
                        onCheckedChange={setAutoHandoff}
                      />
                    </div>
                  </section>

                  {!hasAnyQueryOrFocus && (
                    <p className="text-xs text-amber-700 dark:text-amber-300">
                      {t("setup.queryRequired")}
                    </p>
                  )}
                </>
              )}
            </div>
          ) : !workState ? (
            <div className="flex items-center justify-center gap-2 py-12 text-sm text-muted-foreground">
              <Loader2 className="size-4 motion-safe:animate-spin" />
              <span>{t("work.reconnecting")}</span>
            </div>
          ) : (
            /* ================= WORK MONITOR / REVIEW / CHECKPOINT / TRACE VIEW ================= */
            <div className="space-y-4">
              {/* Status & live controls header */}
              <section className="rounded-xl border bg-muted/20 p-3.5 space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-2">
                    {isDistillSelectionActive(workState.status) && (
                      <Loader2 className="size-4 text-primary motion-safe:animate-spin" />
                    )}
                    <Badge
                      variant={statusBadgeVariant(workState.status)}
                      className={cn("text-xs", statusBadgeClassName(workState.status))}
                    >
                      {t(`status.${workState.status}`)}
                    </Badge>
                    <Badge variant="outline" className="text-xs">
                      {t(`phase.${workState.phase}`)}
                    </Badge>
                    <Badge variant="outline" className="text-xs">
                      {t(`reviewMode.${workState.reviewMode}`)}
                    </Badge>
                    <Badge variant="outline" className="text-xs">
                      {t(`materialMode.${workState.materialMode}`)}
                    </Badge>
                    <span className="text-[11px] tabular-nums text-muted-foreground">
                      {t("work.seqLabel", { seq: workState.seq })}
                    </span>
                    {(reconnecting || isPolling) && (
                      <span className="text-[11px] text-muted-foreground">
                        {reconnecting ? t("work.reconnecting") : ""}
                      </span>
                    )}
                  </div>

                  <div className="flex flex-wrap items-center gap-1.5">
                    <Button
                      type="button"
                      variant="ghost"
                      size="sm"
                      className="h-7 gap-1 px-2 text-xs"
                      onClick={() => void refreshNow()}
                    >
                      <RefreshCw className="size-3.5" />
                      <span>{t("work.refresh")}</span>
                    </Button>
                    {workState.status === "running" && (
                      <>
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          className="h-7 gap-1 px-2 text-xs"
                          disabled={busyLabel !== null}
                          onClick={handlePause}
                        >
                          <Pause className="size-3.5" />
                          <span>{t("work.pause")}</span>
                        </Button>
                        <Button
                          type="button"
                          variant="ghost"
                          size="sm"
                          className="h-7 gap-1 px-2 text-xs text-destructive hover:text-destructive"
                          disabled={busyLabel !== null}
                          onClick={handleStop}
                        >
                          <Square className="size-3.5" />
                          <span>{t("work.stop")}</span>
                        </Button>
                      </>
                    )}
                    {workState.status === "paused" && (
                      <>
                        <Button
                          type="button"
                          size="sm"
                          className="h-7 gap-1 px-2.5 text-xs"
                          disabled={busyLabel !== null}
                          onClick={() => handleResume()}
                        >
                          <Play className="size-3.5" />
                          <span>{t("work.resume")}</span>
                        </Button>
                        <Button
                          type="button"
                          variant="ghost"
                          size="sm"
                          className="h-7 gap-1 px-2 text-xs text-destructive hover:text-destructive"
                          disabled={busyLabel !== null}
                          onClick={handleStop}
                        >
                          <Square className="size-3.5" />
                          <span>{t("work.stop")}</span>
                        </Button>
                      </>
                    )}
                    {hasUsablePassages(workState) &&
                      workState.status !== "handed_off" &&
                      workState.status !== "handing_off" &&
                      workState.status !== "ready" && (
                        <Button
                          type="button"
                          variant="secondary"
                          size="sm"
                          className="h-7 gap-1 px-2.5 text-xs"
                          disabled={busyLabel !== null}
                          onClick={handleProceedWithCurrent}
                        >
                          <ArrowRight className="size-3.5" />
                          <span>{t("work.proceed")}</span>
                        </Button>
                      )}
                  </div>
                </div>

                {/* Progress bar & counters */}
                {workState.progress.totalSearchBatches > 0 && (
                  <Progress
                    value={Math.min(
                      100,
                      Math.round(
                        (workState.progress.completedSearchBatches /
                          workState.progress.totalSearchBatches) *
                          100,
                      ),
                    )}
                    className="h-1.5"
                  />
                )}
                <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground tabular-nums">
                  <span>
                    {t("work.progressBatches", {
                      done: workState.progress.completedSearchBatches,
                      total: workState.progress.totalSearchBatches,
                    })}
                  </span>
                  {workState.progress.totalChapters > 0 && (
                    <span>
                      {t("work.progressChapters", {
                        done: workState.progress.searchedChapters,
                        total: workState.progress.totalChapters,
                      })}
                    </span>
                  )}
                  <span>
                    {t("work.progressTurns", {
                      turns: workState.progress.readTurnsCompleted,
                      followups: workState.progress.followupSearchRounds,
                    })}
                  </span>
                  <span>
                    {t("banner.readVerified", {
                      chars: formatCharCount(workState.progress.verifiedReadChars, isZh),
                    })}
                  </span>
                  {workState.progress.unverifiedReadChars > 0 && (
                    <span className="font-medium text-amber-700 dark:text-amber-300">
                      {t("banner.readUnverified", {
                        chars: formatCharCount(workState.progress.unverifiedReadChars, isZh),
                      })}
                    </span>
                  )}
                </div>

                {workState.pauseRequested && workState.status === "pausing" && (
                  <p className="text-xs text-muted-foreground">{t("work.pauseRequested")}</p>
                )}
                {workState.stopRequested && workState.status === "stopping" && (
                  <p className="text-xs text-muted-foreground">{t("work.stopRequested")}</p>
                )}
                {!workState.inCurrentProcess &&
                  (workState.status === "paused" ||
                    workState.status === "needs_verification" ||
                    workState.status === "ready") && (
                    <p className="text-xs text-muted-foreground">{t("work.notInCurrentProcess")}</p>
                  )}
              </section>

              {/* UNCONFIRMED CHECKPOINT PANEL (never auto-resends!) */}
              {workState.status === "needs_verification" && (
                <section
                  role="alert"
                  className="rounded-xl border border-amber-500/50 bg-amber-500/10 p-3.5 space-y-2.5 text-xs"
                >
                  <div className="flex items-start gap-2">
                    <AlertTriangle className="mt-0.5 size-4 shrink-0 text-amber-600 dark:text-amber-400" />
                    <div className="space-y-1">
                      <div className="font-medium text-foreground">
                        {t("checkpoint.unconfirmedTitle")}
                      </div>
                      <p className="text-muted-foreground">{t("checkpoint.unconfirmedDesc")}</p>
                    </div>
                  </div>

                  {workState.unconfirmedStep && (
                    <div className="rounded-lg border bg-background/80 p-2.5 space-y-1">
                      <div className="font-medium text-foreground">
                        {t("checkpoint.stepLabel", {
                          kind: t(`unconfirmedKind.${workState.unconfirmedStep.kind}`),
                          label: workState.unconfirmedStep.label || workState.unconfirmedStep.stepId,
                        })}
                      </div>
                      {workState.unconfirmedStep.materialTitle && (
                        <div className="text-muted-foreground">
                          {t("checkpoint.stepMaterial", {
                            title: workState.unconfirmedStep.materialTitle,
                          })}
                          {workState.unconfirmedStep.blockId
                            ? ` · ${resolveBlockTitle(workState.unconfirmedStep.blockId)}`
                            : ""}
                        </div>
                      )}
                      {workState.unconfirmedStep.errorCode && (
                        <div className="text-destructive">
                          {formatSelectionError(
                            workState.unconfirmedStep.errorCode,
                            workState.errorHttpStatus,
                            t,
                            tDistill,
                            isZh,
                          )}
                        </div>
                      )}
                    </div>
                  )}

                  <div className="flex flex-wrap items-center gap-2 pt-1">
                    <Button
                      type="button"
                      size="sm"
                      variant="default"
                      className="h-8 gap-1.5 text-xs"
                      disabled={busyLabel !== null}
                      onClick={() =>
                        handleResume({ resendUnconfirmed: true, useRecoveryOverrides: true })
                      }
                    >
                      <RotateCcw className="size-3.5" />
                      <span>{t("checkpoint.resendButton")}</span>
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      className="h-8 text-xs"
                      disabled={busyLabel !== null}
                      onClick={() =>
                        handleResume({ skipUnconfirmed: true, useRecoveryOverrides: true })
                      }
                    >
                      {t("checkpoint.skipButton")}
                    </Button>
                    {hasUsablePassages(workState) && (
                      <Button
                        type="button"
                        size="sm"
                        variant="secondary"
                        className="h-8 text-xs"
                        disabled={busyLabel !== null}
                        onClick={handleProceedWithCurrent}
                      >
                        {t("work.proceed")}
                      </Button>
                    )}
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      className="h-8 text-xs text-destructive hover:text-destructive"
                      disabled={busyLabel !== null}
                      onClick={handleStop}
                    >
                      {t("work.stop")}
                    </Button>
                  </div>
                </section>
              )}

              {/* FAILED / IN-PLACE MODEL RECOVERY PANEL */}
              {(workState.status === "failed" ||
                (workState.errorCode &&
                  (workState.status === "paused" || workState.status === "needs_verification"))) && (
                <section className="rounded-xl border border-destructive/40 bg-destructive/5 p-3.5 space-y-3 text-xs">
                  <div className="space-y-1">
                    <div className="flex items-center gap-1.5 font-medium text-destructive">
                      <XCircle className="size-4 shrink-0" />
                      <span>{t("checkpoint.failedTitle")}</span>
                    </div>
                    {workState.errorCode && (
                      <p className="text-foreground">
                        {formatSelectionError(
                          workState.errorCode,
                          workState.errorHttpStatus,
                          t,
                          tDistill,
                          isZh,
                        )}
                      </p>
                    )}
                  </div>

                  <div className="space-y-2.5 rounded-lg border bg-background p-3">
                    <div>
                      <div className="font-medium text-foreground">
                        {t("checkpoint.modelRecoveryTitle")}
                      </div>
                      <p className="text-muted-foreground">{t("checkpoint.modelRecoveryDesc")}</p>
                    </div>
                    <div className="grid gap-3 sm:grid-cols-2">
                      <ModelField
                        label={t("checkpoint.replaceSelectorLabel")}
                        choice={{
                          modelId: recoverySelectorOverride?.modelId ?? null,
                          cliEffort: recoverySelectorOverride?.thinkingEffort ?? null,
                        }}
                        inherited={{
                          modelId: workState.selectorModel.modelId ?? null,
                          cliEffort: workState.selectorModel.thinkingEffort ?? null,
                        }}
                        follow={t("checkpoint.keepCurrentModel")}
                        allow={(model) => !isSiwcModel(settings, model)}
                        onChange={(choice) =>
                          setRecoverySelectorOverride(buildModelSelection(settings, choice, null))
                        }
                      />
                      <ModelField
                        label={t("checkpoint.replaceDistillLabel")}
                        choice={{
                          modelId: recoveryDistillOverride?.modelId ?? null,
                          cliEffort: recoveryDistillOverride?.thinkingEffort ?? null,
                        }}
                        inherited={{
                          modelId: workState.distillModel.modelId ?? null,
                          cliEffort: workState.distillModel.thinkingEffort ?? null,
                        }}
                        follow={t("checkpoint.keepCurrentModel")}
                        allow={(model) => !isSiwcModel(settings, model)}
                        onChange={(choice) =>
                          setRecoveryDistillOverride(buildModelSelection(settings, choice, null))
                        }
                      />
                    </div>
                    {workState.canRetryNonStream && (
                      <label className="flex cursor-pointer items-center gap-2">
                        <Checkbox
                          checked={recoveryNonStream}
                          onCheckedChange={(v) => setRecoveryNonStream(v === true)}
                        />
                        <span>{t("checkpoint.nonStreamLabel")}</span>
                      </label>
                    )}
                    <div className="flex flex-wrap items-center gap-2">
                      <Button
                        type="button"
                        size="sm"
                        className="h-8 text-xs"
                        disabled={
                          busyLabel !== null || workState.status === "needs_verification"
                        }
                        onClick={() => handleResume({ useRecoveryOverrides: true })}
                      >
                        {t("checkpoint.resumeWithOverrides")}
                      </Button>
                    </div>
                  </div>
                </section>
              )}

              {/* NEEDS INPUT PANEL (no usable text — stay on result page, never generate empty style) */}
              {workState.status === "needs_input" && (
                <section
                  role="alert"
                  className="rounded-xl border border-amber-500/40 bg-amber-500/10 p-3.5 space-y-2 text-xs"
                >
                  <div className="flex items-start gap-2">
                    <AlertTriangle className="mt-0.5 size-4 shrink-0 text-amber-600 dark:text-amber-400" />
                    <div className="space-y-1">
                      <div className="font-medium text-foreground">
                        {t("checkpoint.needsInputTitle")}
                      </div>
                      <p className="text-muted-foreground">{t("checkpoint.needsInputDesc")}</p>
                    </div>
                  </div>
                </section>
              )}

              {/* DOWNSTREAM HANDOFF / READY RESULTS PANEL */}
              {(workState.status === "ready" ||
                workState.status === "handing_off" ||
                workState.status === "handed_off" ||
                workState.downstreamJobs.length > 0) && (
                <section className="rounded-xl border border-emerald-500/40 bg-emerald-500/5 p-3.5 space-y-2.5 text-xs">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex items-center gap-2 font-medium text-foreground">
                      <CheckCircle2 className="size-4 text-emerald-600 dark:text-emerald-400" />
                      <span>{t("downstream.title")}</span>
                    </div>
                    <div className="flex flex-wrap items-center gap-2">
                      {workState.status === "ready" &&
                        workState.finalRanges.length > 0 &&
                        workState.downstreamJobs.length === 0 && (
                          <Button
                            type="button"
                            size="sm"
                            className="h-8 gap-1.5 text-xs"
                            onClick={() => {
                              onStartExtractionWithWork(workState.workId);
                              onOpenChange(false);
                            }}
                          >
                            <ArrowRight className="size-3.5" />
                            <span>{t("work.startWithWork")}</span>
                          </Button>
                        )}
                      {(workState.downstreamJobs.some((j) => Boolean(j.errorCode)) ||
                        workState.errorCode === "selection_handoff_failed") && (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          className="h-8 gap-1.5 text-xs"
                          disabled={busyLabel !== null}
                          onClick={handleProceedWithCurrent}
                        >
                          <RefreshCw className="size-3.5" />
                          <span>{t("downstream.retryFailed")}</span>
                        </Button>
                      )}
                    </div>
                  </div>

                  <p className="text-muted-foreground">
                    {workState.downstreamJobs.some((j) => Boolean(j.errorCode))
                      ? t("downstream.partialFailedDesc")
                      : workState.status === "handed_off"
                        ? t("downstream.handedOffDesc")
                        : t("downstream.readyDesc", {
                            chars: formatCharCount(workState.progress.finalChars, isZh),
                            ranges: workState.finalRanges.length,
                          })}
                  </p>

                  {workState.downstreamJobs.length > 0 && (
                    <div className="space-y-1.5">
                      {workState.downstreamJobs.map((item: DistillSelectionHandoffItem) => {
                        const srcTitle =
                          workState.sources.find((s) => s.materialId === item.materialId)?.title ??
                          item.materialId;
                        const succeeded = Boolean(item.jobId && item.styleId && !item.errorCode);
                        return (
                          <div
                            key={`${item.materialId}:${item.jobId ?? item.errorCode ?? "item"}`}
                            className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-background px-2.5 py-2"
                          >
                            <div className="flex flex-wrap items-center gap-1.5">
                              <span className="font-medium text-foreground">{srcTitle}</span>
                              {item.reusedExisting && (
                                <Badge variant="secondary" className="text-[10px]">
                                  {t("downstream.reusedBadge")}
                                </Badge>
                              )}
                              {item.errorCode && (
                                <Badge variant="destructive" className="text-[10px]">
                                  {t("downstream.failedBadge")}
                                </Badge>
                              )}
                            </div>
                            {succeeded ? (
                              <Button
                                type="button"
                                size="sm"
                                variant="outline"
                                className="h-7 gap-1 px-2 text-xs"
                                onClick={() => {
                                  onDownstreamJobStarted(item.jobId!, item.styleId!);
                                  onOpenChange(false);
                                }}
                              >
                                <ExternalLink className="size-3.5" />
                                <span>
                                  {item.styleId !== styleId
                                    ? t("downstream.openSubStyle")
                                    : t("downstream.openJob")}
                                </span>
                              </Button>
                            ) : (
                              item.errorCode && (
                                <span className="text-destructive">
                                  {formatSelectionError(item.errorCode, null, t, tDistill, isZh)}
                                </span>
                              )
                            )}
                          </div>
                        );
                      })}
                    </div>
                  )}
                </section>
              )}

              {/* Navigation Tabs for Work View */}
              <div className="flex flex-wrap items-center justify-between gap-2 border-b pb-2">
                <DistillSegmented
                  value={workTab}
                  onChange={setWorkTab}
                  options={[
                    {
                      value: "review",
                      label: `${t("work.tabReview")} (${workState.candidates.length})`,
                    },
                    { value: "query", label: t("work.tabQuery") },
                    { value: "trace", label: t("work.tabTrace") },
                    { value: "reuse", label: t("work.tabReuse") },
                  ]}
                />
              </div>

              {/* TAB 1: CANDIDATES & REVIEW */}
              {workTab === "review" && (
                <div className="space-y-3">
                  {workState.status === "awaiting_review" && (
                    <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 p-2.5 text-xs space-y-1 text-amber-800 dark:text-amber-200">
                      <p>
                        {workState.reviewMode === "every_time"
                          ? t("candidates.reviewNoticeEveryTime")
                          : t("candidates.reviewNoticeFirstOnly")}
                      </p>
                      <p className="text-[11px] opacity-90">{t("candidates.reviewExclusionHint")}</p>
                    </div>
                  )}

                  {/* Filter Bar */}
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-1">
                      {(
                        [
                          { id: "all", label: t("candidates.filterAll", { count: workState.candidates.length }) },
                          {
                            id: "pending_review",
                            label: t("candidates.filterPending", {
                              count: workState.progress.pendingReviewCount,
                            }),
                          },
                          {
                            id: "approved",
                            label: t("candidates.filterApproved", {
                              count: workState.progress.approvedCount,
                            }),
                          },
                          {
                            id: "excluded",
                            label: t("candidates.filterExcluded", {
                              count: workState.progress.excludedCount,
                            }),
                          },
                          {
                            id: "focus",
                            label: t("candidates.filterFocus", {
                              count: workState.candidates.filter((c) => c.isFocus).length,
                            }),
                          },
                        ] as Array<{ id: CandidateFilter; label: string }>
                      ).map((tab) => (
                        <Button
                          key={tab.id}
                          type="button"
                          size="sm"
                          variant={candidateFilter === tab.id ? "secondary" : "ghost"}
                          className="h-7 px-2 text-xs"
                          onClick={() => setCandidateFilter(tab.id)}
                        >
                          {tab.label}
                        </Button>
                      ))}
                    </div>

                    <div className="flex items-center gap-1.5">
                      {workState.sources.length > 1 && (
                        <Select value={materialFilter} onValueChange={setMaterialFilter}>
                          <SelectTrigger className="h-7 w-40 text-xs">
                            <SelectValue />
                          </SelectTrigger>
                          <SelectContent>
                            <SelectItem value={ALL_MATERIALS_SENTINEL}>
                              {t("candidates.allMaterials")}
                            </SelectItem>
                            {workState.sources.map((src) => (
                              <SelectItem key={src.materialId} value={src.materialId}>
                                {src.title}
                              </SelectItem>
                            ))}
                          </SelectContent>
                        </Select>
                      )}
                      {workState.status === "awaiting_review" && (
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          className="h-7 gap-1 px-2 text-xs"
                          onClick={() => setManualPickerOpen((v) => !v)}
                        >
                          <Plus className="size-3.5" />
                          <span>
                            {manualPickerOpen
                              ? t("manualAdd.toggleClose")
                              : t("manualAdd.toggleOpen")}
                          </span>
                        </Button>
                      )}
                    </div>
                  </div>

                  {/* Manual passage picker (staged during review) */}
                  {workState.status === "awaiting_review" && manualPickerOpen && (
                    <ManualPassagePicker
                      workId={workState.workId}
                      state={workState}
                      materials={materials}
                      targetBlocks={targetBlocks}
                      mode="stage"
                      onAdd={(item) => {
                        setStagedManualAdditions((prev) => [...prev, item]);
                        setManualPickerOpen(false);
                      }}
                    />
                  )}

                  {/* Staged manual additions preview */}
                  {stagedManualAdditions.length > 0 && (
                    <div className="space-y-1.5 rounded-lg border bg-primary/5 p-2.5 text-xs">
                      <div className="font-medium text-foreground">
                        {t("manualAdd.stagedListTitle", { count: stagedManualAdditions.length })}
                      </div>
                      {stagedManualAdditions.map((item, idx) => {
                        const title =
                          workState.sources.find((s) => s.materialId === item.materialId)?.title ??
                          item.materialId;
                        return (
                          <div
                            key={`${item.materialId}:${item.start}:${item.end}:${idx}`}
                            className="flex items-center justify-between gap-2 rounded border bg-background px-2 py-1"
                          >
                            <span className="truncate">
                              {title} · {item.start}–{item.end} · {resolveBlockTitle(item.blockId)}
                              {item.note ? ` · ${item.note}` : ""}
                            </span>
                            <Button
                              type="button"
                              variant="ghost"
                              size="sm"
                              className="h-6 px-1.5 text-destructive"
                              aria-label={t("manualAdd.removeStaged")}
                              onClick={() =>
                                setStagedManualAdditions((prev) => prev.filter((_, i) => i !== idx))
                              }
                            >
                              <Trash2 className="size-3.5" />
                            </Button>
                          </div>
                        );
                      })}
                    </div>
                  )}

                  {/* Candidate cards */}
                  {filteredCandidates.length === 0 ? (
                    <div className="rounded-lg border border-dashed py-8 text-center text-xs text-muted-foreground">
                      {t("candidates.empty")}
                    </div>
                  ) : (
                    <div className="space-y-2.5">
                      {filteredCandidates.map((candidate) => (
                        <CandidateCard
                          key={candidate.id}
                          workId={workState.workId}
                          candidate={candidate}
                          sourceCharLength={
                            sourceCharLengthMap.get(candidate.materialId) ?? candidate.range.end
                          }
                          editable={workState.status === "awaiting_review"}
                          stagedDecision={stagedDecisions[candidate.id]}
                          stagedFocus={stagedFocus[candidate.id]}
                          stagedAdjustment={stagedAdjustments[candidate.id]}
                          blockTitle={resolveBlockTitle(candidate.blockId)}
                          onDecisionChange={(id, next) =>
                            setStagedDecisions((prev) => ({ ...prev, [id]: next }))
                          }
                          onFocusToggle={(id, nextFocus) =>
                            setStagedFocus((prev) => ({ ...prev, [id]: nextFocus }))
                          }
                          onAdjustmentChange={(id, nextRange) =>
                            setStagedAdjustments((prev) => {
                              const next = { ...prev };
                              if (!nextRange) delete next[id];
                              else next[id] = nextRange;
                              return next;
                            })
                          }
                        />
                      ))}
                    </div>
                  )}
                </div>
              )}

              {/* TAB 2: FOLLOW-UP SEARCH & MANUAL ADD */}
              {workTab === "query" && (
                <div className="space-y-4">
                  <section className="rounded-xl border p-3.5 space-y-3">
                    <div>
                      <h3 className="text-sm font-medium text-foreground">{t("followup.title")}</h3>
                      <p className="text-xs text-muted-foreground">{t("followup.desc")}</p>
                    </div>

                    {!canFollowupSearch && (
                      <p className="text-xs text-amber-700 dark:text-amber-300">
                        {t("followup.unavailableHint")}
                      </p>
                    )}

                    <SettingsField label={t("setup.generalQueryLabel")}>
                      <Textarea
                        rows={3}
                        disabled={!canFollowupSearch || busyLabel !== null}
                        value={followupGeneralQuery}
                        onChange={(e) => setFollowupGeneralQuery(e.target.value)}
                        placeholder={t("setup.generalQueryPlaceholder")}
                      />
                    </SettingsField>

                    {targetBlocks.length > 0 && (
                      <div className="grid gap-2.5 sm:grid-cols-2">
                        {targetBlocks.map((blk) => {
                          const title = resolveBlockDisplayTitle(blk, tDistill);
                          return (
                            <label key={blk.id} className="space-y-1 text-xs">
                              <span className="font-medium text-foreground">{title}</span>
                              <Textarea
                                rows={2}
                                disabled={!canFollowupSearch || busyLabel !== null}
                                value={followupBlockQueries[blk.id] ?? ""}
                                onChange={(e) =>
                                  setFollowupBlockQueries((prev) => ({
                                    ...prev,
                                    [blk.id]: e.target.value,
                                  }))
                                }
                                placeholder={t("setup.blockQueryPlaceholder", { block: title })}
                                className="text-xs"
                              />
                            </label>
                          );
                        })}
                      </div>
                    )}

                    <div className="flex flex-wrap items-center gap-2">
                      <Button
                        type="button"
                        size="sm"
                        className="gap-1.5"
                        disabled={!canFollowupSearch || busyLabel !== null}
                        onClick={() => void handleFollowupSearch()}
                      >
                        {busyLabel === "search" ? (
                          <Loader2 className="size-3.5 motion-safe:animate-spin" />
                        ) : (
                          <Search className="size-3.5" />
                        )}
                        <span>{t("followup.submitButton")}</span>
                      </Button>
                    </div>
                  </section>

                  {canFollowupSearch && (
                    <ManualPassagePicker
                      workId={workState.workId}
                      state={workState}
                      materials={materials}
                      targetBlocks={targetBlocks}
                      mode="direct"
                      busy={busyLabel !== null}
                      onAdd={(item) => handleFollowupSearch([item])}
                    />
                  )}
                </div>
              )}

              {/* TAB 3: USAGE & TRACEABILITY */}
              {workTab === "trace" && (
                <SelectionTraceSummary state={workState} resolveBlockTitle={resolveBlockTitle} />
              )}

              {/* TAB 4: REUSE ELIGIBILITY CHECK */}
              {workTab === "reuse" && (
                <section className="rounded-xl border p-3.5 space-y-3 text-xs">
                  <div>
                    <h3 className="text-sm font-medium text-foreground">{t("reuse.title")}</h3>
                    <p className="text-muted-foreground">{t("reuse.desc")}</p>
                  </div>

                  <div className="flex flex-wrap items-center gap-2">
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      className="gap-1.5"
                      disabled={!canInspectReuse || reuseLoading}
                      onClick={() => void handleInspectReuse()}
                    >
                      {reuseLoading ? (
                        <Loader2 className="size-3.5 motion-safe:animate-spin" />
                      ) : (
                        <Layers className="size-3.5" />
                      )}
                      <span>
                        {reuseLoading ? t("reuse.inspecting") : t("reuse.inspectButton")}
                      </span>
                    </Button>
                  </div>

                  {reuseError && (
                    <div role="alert" className="text-destructive">
                      {reuseError}
                    </div>
                  )}

                  {reuseReport && (
                    <div className="space-y-3 rounded-lg border bg-muted/20 p-3">
                      <div className="font-medium text-foreground">
                        {reuseReport.staleSources.length === 0
                          ? t("reuse.reusableYes")
                          : t("reuse.reusablePartial")}
                      </div>
                      <div className="flex flex-wrap gap-3 text-muted-foreground tabular-nums">
                        <span>
                          {t("reuse.validCount", { count: reuseReport.validMaterialIds.length })}
                        </span>
                        <span>
                          {t("reuse.staleCount", { count: reuseReport.staleSources.length })}
                        </span>
                      </div>

                      {reuseReport.staleSources.length > 0 && (
                        <div className="space-y-1.5">
                          {reuseReport.staleSources.map((stale) => (
                            <div
                              key={stale.materialId}
                              className="rounded-md border bg-background p-2 space-y-1"
                            >
                              <div className="flex flex-wrap items-center justify-between gap-2">
                                <span className="font-medium text-foreground">{stale.title}</span>
                                <span className="tabular-nums text-muted-foreground">
                                  {stale.currentRevision != null
                                    ? t("reuse.revisionDiff", {
                                        frozen: stale.frozenRevision,
                                        current: `r${stale.currentRevision}`,
                                      })
                                    : t("reuse.revisionMissing", {
                                        frozen: stale.frozenRevision,
                                      })}
                                </span>
                              </div>
                              <div className="flex flex-wrap gap-1">
                                {stale.reasons.map((reason) => (
                                  <Badge key={reason} variant="outline" className="text-[10px]">
                                    {t(`staleReason.${reason}`)}
                                  </Badge>
                                ))}
                              </div>
                            </div>
                          ))}
                        </div>
                      )}

                      <Button
                        type="button"
                        size="sm"
                        className="gap-1.5"
                        disabled={
                          busyLabel !== null ||
                          activeMaterials.length === 0 ||
                          !reuseReport.reusable
                        }
                        onClick={() => void handleApplyReuse()}
                      >
                        {busyLabel === "reuse" ? (
                          <Loader2 className="size-3.5 motion-safe:animate-spin" />
                        ) : (
                          <Sparkles className="size-3.5" />
                        )}
                        <span>
                          {busyLabel === "reuse" ? t("reuse.reusing") : t("reuse.applyReuseButton")}
                        </span>
                      </Button>
                    </div>
                  )}
                </section>
              )}
            </div>
          )}
        </div>

        {/* Sticky Footer */}
        <DialogFooter className="shrink-0 border-t px-5 py-3">
          {activeWorkId === null ? (
            <div className="flex w-full flex-wrap items-center justify-between gap-2">
              <span className="text-xs text-muted-foreground">
                {previewLoading ? t("setup.previewLoading") : ""}
              </span>
              <div className="flex items-center gap-2">
                <Button type="button" variant="outline" onClick={() => onOpenChange(false)}>
                  {tDistill("common.cancel")}
                </Button>
                <Button
                  type="button"
                  disabled={
                    !canOperate ||
                    activeMaterials.length === 0 ||
                    !hasAnyQueryOrFocus ||
                    Boolean(previewBlockingError) ||
                    busyLabel !== null
                  }
                  onClick={() => void handleStartSelection()}
                >
                  {busyLabel === "start" && <Loader2 className="size-4 motion-safe:animate-spin" />}
                  <span>
                    {busyLabel === "start" ? t("setup.startingButton") : t("setup.startButton")}
                  </span>
                </Button>
              </div>
            </div>
          ) : workState?.status === "awaiting_review" ? (
            <div className="flex w-full flex-col gap-2.5">
              <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                <label className="flex cursor-pointer items-center gap-2">
                  <Checkbox
                    checked={switchToAuto}
                    onCheckedChange={(v) => setSwitchToAuto(v === true)}
                  />
                  <span>{t("candidates.switchToAutoLabel")}</span>
                </label>
                <span className="text-muted-foreground">
                  {stagedChangeCount > 0
                    ? t("candidates.stagedSummary", {
                        approve: Object.values(stagedDecisions).filter((d) => d === "approve")
                          .length,
                        exclude: Object.values(stagedDecisions).filter((d) => d === "exclude")
                          .length,
                        adjust: Object.keys(stagedAdjustments).length,
                        manual: stagedManualAdditions.length,
                      })
                    : t("candidates.noPendingChanges")}
                </span>
              </div>
              <div className="flex flex-wrap items-center justify-end gap-2">
                <Button type="button" variant="outline" onClick={() => onOpenChange(false)}>
                  {tDistill("common.close")}
                </Button>
                {stagedChangeCount > 0 && (
                  <Button
                    type="button"
                    variant="outline"
                    disabled={busyLabel !== null}
                    onClick={() => void handleSubmitReview(false)}
                  >
                    {t("candidates.saveOnly")}
                  </Button>
                )}
                <Button
                  type="button"
                  disabled={busyLabel !== null}
                  onClick={() => void handleSubmitReview(true)}
                >
                  {busyLabel === "review" && (
                    <Loader2 className="size-4 motion-safe:animate-spin" />
                  )}
                  <span>{t("candidates.confirmAndContinue")}</span>
                </Button>
              </div>
            </div>
          ) : (
            <div className="flex w-full items-center justify-end gap-2">
              <Button type="button" variant="outline" onClick={() => onOpenChange(false)}>
                {tDistill("common.close")}
              </Button>
            </div>
          )}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
