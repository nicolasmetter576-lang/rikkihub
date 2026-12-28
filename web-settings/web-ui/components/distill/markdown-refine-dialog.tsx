import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ArrowLeft,
  Check,
  CheckCheck,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  Copy,
  Download,
  FileText,
  History,
  Info,
  Loader2,
  Pause,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  ShieldAlert,
  Sparkles,
  Square,
  Undo2,
  X,
  XCircle,
} from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import i18n from "~/i18n";
import { CliParameters } from "~/components/input/cli-catalog";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Progress } from "~/components/ui/progress";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "~/components/ui/select";
import { copyTextToClipboard } from "~/lib/clipboard";
import { isCliModel } from "~/lib/cli-models";
import { getModelDisplayName } from "~/lib/display";
import { isDistillAvailable } from "~/lib/runtime-capabilities";
import { cn } from "~/lib/utils";
import { WEB_SESSION_CHANGED_EVENT } from "~/services/api";
import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import {
  DistillSegmented,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import {
  createDistillOperationId,
  distillApi,
  triggerBlobDownload,
  extractDistillErrorInfo,
  extractDistillRefineConflict,
  hasDistillAgyNotices,
  isDistillRefineActive,
} from "@overlay/lib/distill";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import type {
  DistillBatchStatus,
  DistillMarkdownScope,
  DistillModelSelection,
  DistillRefineBatch,
  DistillRefineCategory,
  DistillRefineItem,
  DistillRefineItemDecision,
  DistillRefineMode,
  DistillRefineScope,
  DistillRefineStatus,
  DistillRefineWork,
} from "@overlay/lib/distill-types";
import type {
  ModelChoice,
  ProviderModel,
  ReasoningLevel,
  Settings as AppSettings,
} from "@overlay/types/settings";
import zhCN from "@overlay/locales/zh-CN/distill-refine.json";
import enUS from "@overlay/locales/en-US/distill-refine.json";
import { formatCharCount, formatTokenCount } from "./book-contents-dialog";
import type {
  DistillMarkdownRefineDialogProps,
  DistillMarkdownRefineMode,
} from "./distill-extension-contracts";
import { isStreamIncompatibleError, resolveDistillErrorMessage } from "./job-banner";

if (!i18n.hasResourceBundle("zh-CN", "distillRefine")) {
  i18n.addResourceBundle("zh-CN", "distillRefine", zhCN, true, true);
}
if (!i18n.hasResourceBundle("en-US", "distillRefine")) {
  i18n.addResourceBundle("en-US", "distillRefine", enUS, true, true);
}

const POLL_BASE_MS = 1_500;
const POLL_MAX_BACKOFF_MS = 8_000;
const MAX_FILENAME_STEM = 80;
const ILLEGAL_FILENAME_CHARS = /[\\/:*?"<>|]/g;
const REASONING_LEVELS: readonly ReasoningLevel[] = ["low", "medium", "high"];

const REFINE_LOCAL_ERROR_CODES = new Set([
  "material_not_found",
  "work_not_found",
  "item_not_found",
  "seq_conflict",
  "material_revision_conflict",
  "subsequent_edits_conflict",
  "nothing_to_refine",
  "nothing_to_restore",
  "invalid_response",
  "work_already_completed",
  "work_active",
  "operation_conflict",
]);

const MODEL_RELATED_ERROR_CODES = new Set([
  "no_model",
  "model_unavailable",
  "model_missing",
  "provider_unavailable",
  "provider_disabled",
  "siwc_blocked",
  "siwc_phone_chat_only",
  "phone_chat_only",
  "spend_limit_reached",
  "auth_error",
  "auth_failed",
  "rate_limited",
  "cli_env_unbound",
  "cli_auth_required",
  "input_too_large",
  "context_budget_exceeded",
]);

type ItemFilter = "all" | "pending" | "accepted" | "ignored" | "mark_only";

interface ConflictBannerState {
  kind: "subsequent_edits" | "material_revision" | "seq";
  message: string;
}

interface RestoreConflictState {
  workId: string;
  appliedRevision: number | null;
  currentRevision: number;
  expectedSeq: number;
}

interface UnconfirmedResendDialogState {
  streamOverride?: boolean | null;
  modelOverride?: DistillModelSelection | null;
}

function isDocumentVisible(): boolean {
  return typeof document === "undefined" || document.visibilityState === "visible";
}

function isBrowserOnline(): boolean {
  return typeof navigator === "undefined" || navigator.onLine !== false;
}

function isAbortError(error: unknown): boolean {
  return error instanceof Error && error.name === "AbortError";
}

function buildExportFileName(
  title: string,
  scope: DistillMarkdownScope,
  isPartialSelection: boolean,
): string {
  let stem = title.trim();
  if (stem.toLowerCase().endsWith(".markdown")) {
    stem = stem.slice(0, -".markdown".length);
  } else if (stem.toLowerCase().endsWith(".md")) {
    stem = stem.slice(0, -".md".length);
  }
  stem = Array.from(stem, (ch) => (ch.charCodeAt(0) < 0x20 ? "_" : ch))
    .join("")
    .replace(ILLEGAL_FILENAME_CHARS, "_")
    .replace(/\s+/g, " ")
    .replace(/^[ ._]+|[ ._]+$/g, "")
    .slice(0, MAX_FILENAME_STEM)
    .replace(/[ ._]+$/g, "");
  if (!stem) stem = "book";
  const suffix = scope === "selected" && isPartialSelection ? "-selected" : "";
  return `${stem}${suffix}.md`;
}

function findProviderAndModel(settings: AppSettings | null, modelId: string | null | undefined) {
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

function describeModelSelection(
  selection: DistillModelSelection | null | undefined,
  settings: AppSettings | null,
  fallback: string,
): string {
  if (!selection) return fallback;
  const fromSettings = findProviderAndModel(settings, selection.modelId);
  const modelLabel =
    selection.modelName?.trim() ||
    (fromSettings.model
      ? getModelDisplayName(fromSettings.model.displayName, fromSettings.model.modelId)
      : "") ||
    selection.modelId?.trim() ||
    "";
  const providerLabel =
    selection.providerName?.trim() || fromSettings.provider?.name?.trim() || "";
  if (providerLabel && modelLabel) return `${providerLabel} / ${modelLabel}`;
  if (modelLabel) return modelLabel;
  return fallback;
}

function isModelErrorCode(errorCode: string | null | undefined): boolean {
  const code = (errorCode ?? "").trim().toLowerCase();
  return code.length > 0 && MODEL_RELATED_ERROR_CODES.has(code);
}

function canResumeRefineWork(status: DistillRefineStatus): boolean {
  return (
    status === "paused" ||
    status === "stopped" ||
    status === "failed" ||
    status === "needs_verification"
  );
}

function acceptMonotonicRefineWork(
  current: DistillRefineWork | null,
  incoming: DistillRefineWork,
): DistillRefineWork {
  if (!current || current.id !== incoming.id) return incoming;
  if (incoming.seq < current.seq) return current;
  if (incoming.seq === current.seq) {
    if (incoming.items.length === 0 && current.items.length > 0) {
      return { ...incoming, items: current.items };
    }
    if (incoming.updatedAt < current.updatedAt) {
      return current;
    }
  }
  return incoming;
}

function formatRefineError(
  tRefine: TFunction<"distillRefine">,
  tDistill: TFunction<"distill">,
  errorCode: string | null | undefined,
  httpStatus: number | null | undefined,
  fallbackKey: string,
  isZh: boolean,
): string {
  const normalized = (errorCode ?? "").trim().toLowerCase();
  if (normalized && REFINE_LOCAL_ERROR_CODES.has(normalized)) {
    const message = tRefine(`refine.errors.${normalized}` as never, {
      defaultValue: tRefine(fallbackKey as never),
    }) as string;
    const parts = [normalized];
    if (typeof httpStatus === "number" && httpStatus > 0) {
      parts.push(`HTTP ${httpStatus}`);
    }
    return tDistill("job.errorWithCode", { message, code: parts.join(" · ") });
  }
  if (!normalized && !httpStatus) {
    return tRefine(fallbackKey as never) as string;
  }
  return resolveDistillErrorMessage(tDistill, errorCode, httpStatus, "job.errorGeneric", isZh);
}

function formatRefineApiError(
  tRefine: TFunction<"distillRefine">,
  tDistill: TFunction<"distill">,
  error: unknown,
  fallbackKey = "refine.errors.generic",
  isZh = true,
): string {
  const { errorCode, httpStatus } = extractDistillErrorInfo(error);
  return formatRefineError(tRefine, tDistill, errorCode, httpStatus, fallbackKey, isZh);
}

function visualizeWhitespace(text: string): string {
  return text
    .replace(/\r\n/g, "↵\n")
    .replace(/\n/g, "↵\n")
    .replace(/\t/g, "⇥")
    .replace(/ /g, "·")
    .replace(/\u3000/g, "□");
}

function statusBadgeVariant(
  status: DistillRefineStatus,
): "default" | "secondary" | "destructive" | "outline" {
  switch (status) {
    case "completed":
      return "default";
    case "failed":
      return "destructive";
    case "needs_verification":
      return "destructive";
    case "queued":
    case "running":
    case "pausing":
    case "stopping":
      return "secondary";
    case "paused":
    case "stopped":
      return "outline";
  }
}

function batchBadgeClass(status: DistillBatchStatus): string {
  switch (status) {
    case "done":
      return "border-emerald-500/40 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300";
    case "running":
      return "border-primary/40 bg-primary/10 text-primary";
    case "failed":
      return "border-destructive/40 bg-destructive/10 text-destructive";
    case "unconfirmed":
      return "border-amber-500/50 bg-amber-500/15 text-amber-800 dark:text-amber-300";
    case "pending":
      return "border-border bg-muted/50 text-muted-foreground";
  }
}

function categoryBadgeClass(category: DistillRefineCategory): string {
  switch (category) {
    case "garbled_mark":
      return "border-amber-500/50 bg-amber-500/15 text-amber-800 dark:text-amber-300";
    case "whitespace_line_wrap":
      return "border-sky-500/40 bg-sky-500/10 text-sky-700 dark:text-sky-300";
    case "page_artifact":
      return "border-violet-500/40 bg-violet-500/10 text-violet-700 dark:text-violet-300";
    case "residual_tag":
      return "border-orange-500/40 bg-orange-500/10 text-orange-700 dark:text-orange-300";
    case "image_placeholder":
      return "border-teal-500/40 bg-teal-500/10 text-teal-700 dark:text-teal-300";
  }
}

function formatNumber(n: number, isZh: boolean): string {
  return n.toLocaleString(isZh ? "zh-CN" : "en-US");
}

function pickInitialWork(works: readonly DistillRefineWork[]): DistillRefineWork | null {
  if (works.length === 0) return null;
  const active = works.find((w) => isDistillRefineActive(w.status));
  if (active) return active;
  return [...works].sort((a, b) => b.updatedAt - a.updatedAt)[0] ?? null;
}

export function DistillMarkdownRefineDialog({
  open,
  styleId,
  material,
  selectedSectionIndices,
  initialMode,
  defaultModel,
  onOpenChange,
  onMaterialUpdated,
}: DistillMarkdownRefineDialogProps) {
  const { t, i18n: i18nInstance } = useTranslation("distillRefine");
  const { t: tDistill } = useTranslation("distill");
  const isZh = (i18nInstance.resolvedLanguage ?? i18nInstance.language ?? "zh").startsWith("zh");
  const settings = useSettingsStore((state) => state.settings);
  const queryClient = useQueryClient();

  const canDistill = isDistillAvailable(settings);
  const dialogActive = open && canDistill && material !== null && Boolean(styleId);

  // Active tab inside dialog ("export" | "refine")
  const [activeTab, setActiveTab] = React.useState<DistillMarkdownRefineMode>(initialMode);

  // ---- Export tab state ----
  const [exportScope, setExportScope] = React.useState<DistillMarkdownScope>("all");
  const [downloading, setDownloading] = React.useState(false);
  const [exportError, setExportError] = React.useState<string | null>(null);
  const downloadAbortRef = React.useRef<AbortController | null>(null);

  // ---- Refine setup state ----
  const [refineView, setRefineView] = React.useState<"auto" | "setup" | "task">("auto");
  const [refineMode, setRefineMode] = React.useState<DistillRefineMode>("suspects");
  const [fullModeConfirmed, setFullModeConfirmed] = React.useState(false);
  const [refineScope, setRefineScope] = React.useState<DistillRefineScope>("all");
  const [modelOverride, setModelOverride] = React.useState<DistillModelSelection | null>(null);
  const [startingRefine, setStartingRefine] = React.useState(false);
  const [startError, setStartError] = React.useState<string | null>(null);

  // ---- Refine active/existing task state ----
  const [selectedWorkId, setSelectedWorkId] = React.useState<string | null>(null);
  const [trackedWork, setTrackedWork] = React.useState<DistillRefineWork | null>(null);
  const [loadingItems, setLoadingItems] = React.useState(false);
  const [refreshingWork, setRefreshingWork] = React.useState(false);
  const [controlBusy, setControlBusy] = React.useState<
    "pause" | "stop" | "resume" | "non_stream" | "restore" | "bulk" | null
  >(null);
  const [busyItemId, setBusyItemId] = React.useState<string | null>(null);
  const [itemFilter, setItemFilter] = React.useState<ItemFilter>("all");
  const [showWhitespace, setShowWhitespace] = React.useState(false);
  const [batchesExpanded, setBatchesExpanded] = React.useState(false);
  const [rejectedExpanded, setRejectedExpanded] = React.useState(false);
  const [resumeModelPickerOpen, setResumeModelPickerOpen] = React.useState(false);
  const [resumeModelOverride, setResumeModelOverride] =
    React.useState<DistillModelSelection | null>(null);
  const [conflictBanner, setConflictBanner] = React.useState<ConflictBannerState | null>(null);
  const [rangesNeedReviewBanner, setRangesNeedReviewBanner] = React.useState(false);

  // Inner confirmation dialogs (nested Radix Dialogs so Esc only closes the innermost layer)
  const [unconfirmedDialog, setUnconfirmedDialog] =
    React.useState<UnconfirmedResendDialogState | null>(null);
  const [restoreConflict, setRestoreConflict] = React.useState<RestoreConflictState | null>(null);

  const trackedWorkRef = React.useRef<DistillRefineWork | null>(trackedWork);
  trackedWorkRef.current = trackedWork;
  const selectedWorkIdRef = React.useRef<string | null>(selectedWorkId);
  selectedWorkIdRef.current = selectedWorkId;
  const hydratedKeyRef = React.useRef<string | null>(null);
  const prevOpenRef = React.useRef(false);
  const prevMaterialIdRef = React.useRef<string | null>(null);

  // Sync tab & reset transient states when dialog opens or switches material
  React.useEffect(() => {
    const justOpened = open && !prevOpenRef.current;
    const materialChanged = material?.id !== prevMaterialIdRef.current;
    prevOpenRef.current = open;
    prevMaterialIdRef.current = material?.id ?? null;

    if (!open) {
      downloadAbortRef.current?.abort();
      downloadAbortRef.current = null;
      setDownloading(false);
      setUnconfirmedDialog(null);
      setRestoreConflict(null);
      return;
    }

    if (justOpened) {
      setActiveTab(initialMode);
      setExportError(null);
      setStartError(null);
      setConflictBanner(null);
      setUnconfirmedDialog(null);
      setRestoreConflict(null);
      setRefineView("auto");
      hydratedKeyRef.current = null;
      if (styleId && material?.id) {
        void queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.refineList(styleId, material.id),
        });
      }
    }

    if (materialChanged) {
      setExportScope("all");
      setExportError(null);
      setRefineMode("suspects");
      setFullModeConfirmed(false);
      setRefineScope("all");
      setModelOverride(null);
      setStartError(null);
      setSelectedWorkId(null);
      setTrackedWork(null);
      setItemFilter("all");
      setBatchesExpanded(false);
      setRejectedExpanded(false);
      setResumeModelPickerOpen(false);
      setResumeModelOverride(null);
      setConflictBanner(null);
      setRangesNeedReviewBanner(Boolean(material?.rangesNeedReview));
      setUnconfirmedDialog(null);
      setRestoreConflict(null);
      setRefineView("auto");
      hydratedKeyRef.current = null;
    }
  }, [initialMode, material?.id, material?.rangesNeedReview, open, queryClient, styleId]);

  // Reset full-mode confirmation whenever user switches mode or scope
  React.useEffect(() => {
    if (refineMode !== "full") {
      setFullModeConfirmed(false);
    }
  }, [refineMode, refineScope]);

  // Cleanup any in-flight download on unmount
  React.useEffect(() => {
    return () => {
      downloadAbortRef.current?.abort();
      downloadAbortRef.current = null;
    };
  }, []);

  // Compute section selection stats strictly from flushed selectedSectionIndices + material.sections
  const sectionStats = React.useMemo(() => {
    if (!material) {
      return {
        totalSections: 0,
        selectedCount: 0,
        selectedChars: 0,
        totalChars: 0,
        isPartial: false,
      };
    }
    const sections = material.sections;
    if (sections.length === 0) {
      return {
        totalSections: 0,
        selectedCount: 0,
        selectedChars: 0,
        totalChars: material.charLength,
        isPartial: false,
      };
    }
    const uniqueIndices = new Set<number>();
    for (const idx of selectedSectionIndices) {
      if (Number.isInteger(idx) && idx >= 0 && idx < sections.length) {
        uniqueIndices.add(idx);
      }
    }
    let selectedChars = 0;
    let totalSectionChars = 0;
    for (let i = 0; i < sections.length; i += 1) {
      const len = Math.max(0, sections[i].end - sections[i].start);
      totalSectionChars += len;
      if (uniqueIndices.has(i)) {
        selectedChars += len;
      }
    }
    return {
      totalSections: sections.length,
      selectedCount: uniqueIndices.size,
      selectedChars,
      totalChars: material.charLength || totalSectionChars,
      isPartial: uniqueIndices.size < sections.length,
    };
  }, [material, selectedSectionIndices]);

  const exportFileName = React.useMemo(() => {
    if (!material) return "book.md";
    return buildExportFileName(
      material.title || material.fileName || "book",
      exportScope,
      sectionStats.isPartial,
    );
  }, [exportScope, material, sectionStats.isPartial]);

  const canDownloadExport = React.useMemo(() => {
    if (!material || !material.textAvailable) return false;
    if (exportScope === "all") {
      return material.charLength > 0;
    }
    return sectionStats.selectedCount > 0 && sectionStats.selectedChars > 0;
  }, [exportScope, material, sectionStats.selectedChars, sectionStats.selectedCount]);

  // ---- Refine works list query (lightweight: includeItems=false) ----
  const refineListQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.refineList(styleId ?? "", material?.id ?? ""),
    queryFn: ({ signal }) =>
      distillApi.listRefineWorks(styleId!, {
        materialId: material!.id,
        includeItems: false,
        signal,
      }),
    enabled: dialogActive && activeTab === "refine",
    staleTime: 3_000,
    retry: 0,
  });

  const works = refineListQuery.data ?? [];
  const activeWorkInList = React.useMemo(
    () => works.find((w) => isDistillRefineActive(w.status)) ?? null,
    [works],
  );

  // Sync initial selected work when works list loads
  React.useEffect(() => {
    if (!dialogActive || activeTab !== "refine") return;
    if (works.length === 0) {
      if (selectedWorkId !== null && !trackedWork) {
        setSelectedWorkId(null);
      }
      return;
    }
    if (selectedWorkId) {
      const fromList = works.find((w) => w.id === selectedWorkId);
      if (fromList) {
        setTrackedWork((prev) => acceptMonotonicRefineWork(prev, fromList));
      }
      return;
    }
    if (refineView === "auto") {
      const picked = pickInitialWork(works);
      if (picked) {
        setSelectedWorkId(picked.id);
        setTrackedWork((prev) => acceptMonotonicRefineWork(prev, picked));
      }
    }
  }, [activeTab, dialogActive, refineView, selectedWorkId, trackedWork, works]);

  const currentWork: DistillRefineWork | null = React.useMemo(() => {
    if (!selectedWorkId) return null;
    if (trackedWork && trackedWork.id === selectedWorkId) return trackedWork;
    return works.find((w) => w.id === selectedWorkId) ?? null;
  }, [selectedWorkId, trackedWork, works]);

  const showSetupView =
    refineView === "setup" || (refineView === "auto" && !currentWork && !refineListQuery.isLoading);

  const applyWorkSnapshot = React.useCallback(
    (incoming: DistillRefineWork): DistillRefineWork => {
      const cached = queryClient.getQueryData<DistillRefineWork>(
        DISTILL_QUERY_KEYS.refineWork(incoming.id),
      );
      const mergedCache = acceptMonotonicRefineWork(cached ?? null, incoming);
      queryClient.setQueryData(DISTILL_QUERY_KEYS.refineWork(incoming.id), mergedCache);

      if (styleId && material?.id) {
        queryClient.setQueryData<DistillRefineWork[]>(
          DISTILL_QUERY_KEYS.refineList(styleId, material.id),
          (prev) => {
            if (!prev) return [mergedCache];
            const exists = prev.some((w) => w.id === mergedCache.id);
            if (!exists) return [mergedCache, ...prev];
            return prev.map((w) =>
              w.id === mergedCache.id ? acceptMonotonicRefineWork(w, mergedCache) : w,
            );
          },
        );
      }

      if (selectedWorkIdRef.current === incoming.id) {
        setTrackedWork((prev) => acceptMonotonicRefineWork(prev, mergedCache));
      }
      return mergedCache;
    },
    [material?.id, queryClient, styleId],
  );

  // Hydrate full diff items on demand
  const fetchFullWorkItems = React.useCallback(
    async (workId: string, signal?: AbortSignal): Promise<DistillRefineWork | null> => {
      setLoadingItems(true);
      try {
        const full = await distillApi.getRefineWork(workId, {
          includeItems: true,
          signal,
        });
        if (signal?.aborted) return null;
        hydratedKeyRef.current = `${full.id}:${full.seq}`;
        return applyWorkSnapshot(full);
      } catch (err) {
        if (isAbortError(err)) return null;
        toast.error(formatRefineApiError(t, tDistill, err, "refine.errors.generic", isZh));
        return null;
      } finally {
        if (!signal?.aborted) {
          setLoadingItems(false);
        }
      }
    },
    [applyWorkSnapshot, isZh, t, tDistill],
  );

  // Auto-hydrate items when viewing a non-active work whose items are not yet loaded
  React.useEffect(() => {
    if (!dialogActive || activeTab !== "refine" || showSetupView || !currentWork) return;
    if (isDistillRefineActive(currentWork.status)) return;
    const needsItems =
      currentWork.totalItemCount > 0 && currentWork.items.length < currentWork.totalItemCount;
    const key = `${currentWork.id}:${currentWork.seq}`;
    if (!needsItems || hydratedKeyRef.current === key) return;

    const controller = new AbortController();
    hydratedKeyRef.current = key;
    void fetchFullWorkItems(currentWork.id, controller.signal);
    return () => {
      controller.abort();
    };
  }, [activeTab, currentWork, dialogActive, fetchFullWorkItems, showSetupView]);

  // Auto-open in-place model picker when work fails with a model/provider error
  React.useEffect(() => {
    if (!currentWork) return;
    if (canResumeRefineWork(currentWork.status) && isModelErrorCode(currentWork.errorCode)) {
      setResumeModelPickerOpen(true);
    }
  }, [currentWork?.errorCode, currentWork?.id, currentWork?.status]);

  // Lightweight polling while the selected refine work is active (includeItems=false)
  const currentWorkId = currentWork?.id ?? null;
  const currentWorkStatus = currentWork?.status ?? null;
  const shouldPollRefine =
    dialogActive &&
    activeTab === "refine" &&
    !showSetupView &&
    Boolean(currentWorkId) &&
    isDistillRefineActive(currentWorkStatus);

  React.useEffect(() => {
    if (!shouldPollRefine || !currentWorkId) return;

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
      if (cancelled || !isDocumentVisible() || !isBrowserOnline()) return;
      timer = setTimeout(() => {
        void pollOnce();
      }, delayMs);
    };

    const pollOnce = async () => {
      if (cancelled || !isDocumentVisible() || !isBrowserOnline()) return;
      controller?.abort();
      controller = new AbortController();
      try {
        const fetched = await distillApi.getRefineWork(currentWorkId, {
          includeItems: false,
          signal: controller.signal,
        });
        if (cancelled || selectedWorkIdRef.current !== currentWorkId) return;
        consecutiveFailures = 0;
        const merged = applyWorkSnapshot(fetched);
        if (isDistillRefineActive(merged.status)) {
          scheduleNext(POLL_BASE_MS);
        } else if (merged.totalItemCount > 0) {
          // Transitioned to paused/stopped/completed/failed/needs_verification: load full diff items once.
          void fetchFullWorkItems(merged.id);
        }
      } catch (err) {
        if (cancelled || isAbortError(err)) return;
        consecutiveFailures += 1;
        const delay = Math.min(
          POLL_MAX_BACKOFF_MS,
          POLL_BASE_MS * 2 ** Math.min(consecutiveFailures, 3),
        );
        scheduleNext(delay);
      }
    };

    const handleWake = () => {
      if (cancelled || !isDocumentVisible() || !isBrowserOnline()) {
        clearTimer();
        controller?.abort();
        return;
      }
      clearTimer();
      void pollOnce();
    };

    const handleOffline = () => {
      clearTimer();
      controller?.abort();
    };

    scheduleNext(POLL_BASE_MS);

    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", handleWake);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", handleWake);
      window.addEventListener("offline", handleOffline);
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, handleWake);
    }

    return () => {
      cancelled = true;
      clearTimer();
      controller?.abort();
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", handleWake);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", handleWake);
        window.removeEventListener("offline", handleOffline);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, handleWake);
      }
    };
  }, [applyWorkSnapshot, currentWorkId, fetchFullWorkItems, shouldPollRefine]);

  // Re-read GET state on visibility/online/session reconnect when viewing a non-active work (never auto-POST)
  React.useEffect(() => {
    if (!dialogActive || activeTab !== "refine" || showSetupView || !currentWorkId) return;
    if (shouldPollRefine) return;

    let wasHidden = !isDocumentVisible();
    const refreshOnReconnect = () => {
      if (!isDocumentVisible() || !isBrowserOnline()) return;
      void fetchFullWorkItems(currentWorkId);
    };
    const handleVisibility = () => {
      if (!isDocumentVisible()) {
        wasHidden = true;
        return;
      }
      if (wasHidden) {
        wasHidden = false;
        refreshOnReconnect();
      }
    };

    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", handleVisibility);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", refreshOnReconnect);
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, refreshOnReconnect);
    }
    return () => {
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", handleVisibility);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", refreshOnReconnect);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, refreshOnReconnect);
      }
    };
  }, [activeTab, currentWorkId, dialogActive, fetchFullWorkItems, shouldPollRefine, showSetupView]);

  // ---- Effective model selection for setup & estimation ----
  const effectiveSetupModel = modelOverride ?? defaultModel ?? null;
  const setupModelChoice: ModelChoice = React.useMemo(
    () => ({
      modelId: modelOverride?.modelId ?? null,
      cliEffort: modelOverride?.thinkingEffort ?? null,
    }),
    [modelOverride?.modelId, modelOverride?.thinkingEffort],
  );
  const inheritedModelChoice: ModelChoice = React.useMemo(
    () => ({
      modelId: defaultModel?.modelId ?? null,
      cliEffort: defaultModel?.thinkingEffort ?? null,
    }),
    [defaultModel?.modelId, defaultModel?.thinkingEffort],
  );
  const effectiveSetupChoice: ModelChoice = setupModelChoice.modelId
    ? setupModelChoice
    : inheritedModelChoice;
  const effectiveSetupIsCli = isCliModel(settings, effectiveSetupChoice.modelId);
  const { model: effectiveSetupProviderModel } = findProviderAndModel(
    settings,
    effectiveSetupChoice.modelId,
  );
  const effectiveSetupSupportsReasoning = Boolean(
    effectiveSetupProviderModel &&
      !effectiveSetupIsCli &&
      effectiveSetupProviderModel.abilities?.includes("REASONING"),
  );

  const estimateModelKey = React.useMemo(
    () =>
      JSON.stringify({
        providerId: effectiveSetupModel?.providerId ?? null,
        modelId: effectiveSetupModel?.modelId ?? null,
        thinkingEffort: effectiveSetupModel?.thinkingEffort ?? null,
        streamOverride: effectiveSetupModel?.streamOverride ?? null,
      }),
    [effectiveSetupModel],
  );

  const estimateQuery = useQuery({
    queryKey: [
      "distill",
      "refine",
      styleId ?? "",
      material?.id ?? "",
      "estimate",
      material?.revision ?? 0,
      sectionStats.selectedCount,
      refineMode,
      refineScope,
      estimateModelKey,
    ],
    queryFn: ({ signal }) =>
      distillApi.estimateRefine(
        {
          styleId: styleId!,
          materialId: material!.id,
          mode: refineMode,
          scope: refineScope,
          modelOverride: effectiveSetupModel,
        },
        { signal },
      ),
    enabled:
      dialogActive &&
      activeTab === "refine" &&
      showSetupView &&
      Boolean(material?.textAvailable),
    staleTime: 10_000,
    retry: 0,
  });

  // ---- Handlers: Markdown Export ----
  const handleDownloadMarkdown = React.useCallback(async () => {
    if (!material || !canDownloadExport || downloading) return;
    downloadAbortRef.current?.abort();
    const controller = new AbortController();
    downloadAbortRef.current = controller;
    setDownloading(true);
    setExportError(null);
    try {
      const blob = await distillApi.downloadMaterialMarkdown(material.id, exportScope, {
        signal: controller.signal,
      });
      if (controller.signal.aborted) {
        toast.info(t("export.downloadCancelled"));
        return;
      }
      if (!blob || blob.size === 0) {
        const msg = t("export.downloadFailed");
        setExportError(msg);
        toast.error(msg);
        return;
      }
      triggerBlobDownload(blob, exportFileName);
      toast.success(t("export.downloadSuccess", { fileName: exportFileName }));
    } catch (err) {
      if (controller.signal.aborted || isAbortError(err)) {
        toast.info(t("export.downloadCancelled"));
        return;
      }
      const msg = formatRefineApiError(t, tDistill, err, "export.downloadFailed", isZh);
      setExportError(msg);
      toast.error(msg);
    } finally {
      if (downloadAbortRef.current === controller) {
        downloadAbortRef.current = null;
      }
      setDownloading(false);
    }
  }, [canDownloadExport, downloading, exportFileName, exportScope, isZh, material, t, tDistill]);

  const handleCancelDownload = React.useCallback(() => {
    downloadAbortRef.current?.abort();
  }, []);

  // ---- Shared conflict helper for refine mutations ----
  const handleRefineMutationError = React.useCallback(
    (err: unknown, fallbackKey = "refine.errors.generic") => {
      const conflict = extractDistillRefineConflict(err);
      if (conflict?.currentMaterial) {
        onMaterialUpdated(conflict.currentMaterial);
      }
      if (conflict?.activeWork) {
        setSelectedWorkId(conflict.activeWork.id);
        setRefineView("task");
        applyWorkSnapshot(conflict.activeWork);
      } else if (conflict?.work) {
        applyWorkSnapshot(conflict.work);
      }

      const code = (conflict?.errorCode ?? extractDistillErrorInfo(err).errorCode ?? "")
        .trim()
        .toLowerCase();
      if (code === "subsequent_edits_conflict" || conflict?.hasSubsequentEdits) {
        setConflictBanner({
          kind: "subsequent_edits",
          message: t("refine.conflict.subsequentEdits"),
        });
      } else if (code === "material_revision_conflict" || code === "source_mismatch") {
        setConflictBanner({
          kind: "material_revision",
          message: t("refine.conflict.materialRevision"),
        });
      } else if (code === "seq_conflict") {
        setConflictBanner({
          kind: "seq",
          message: t("refine.conflict.seq"),
        });
      }

      const message = formatRefineApiError(t, tDistill, err, fallbackKey, isZh);
      toast.error(message);
      return { conflict, message, code };
    },
    [applyWorkSnapshot, isZh, onMaterialUpdated, t, tDistill],
  );

  // ---- Handlers: Start Refine ----
  const handleStartRefine = React.useCallback(async () => {
    if (!material || !styleId || startingRefine) return;
    if (refineMode === "full" && !fullModeConfirmed) return;
    setStartingRefine(true);
    setStartError(null);
    setConflictBanner(null);
    try {
      const started = await distillApi.startRefine({
        operationId: createDistillOperationId(),
        styleId,
        materialId: material.id,
        baseRevision: material.revision,
        mode: refineMode,
        scope: refineScope,
        modelOverride: effectiveSetupModel,
      });
      setSelectedWorkId(started.id);
      setRefineView("task");
      setItemFilter("all");
      setResumeModelPickerOpen(false);
      setResumeModelOverride(null);
      hydratedKeyRef.current = null;
      applyWorkSnapshot(started);
      void queryClient.invalidateQueries({
        queryKey: DISTILL_QUERY_KEYS.refineList(styleId, material.id),
      });
    } catch (err) {
      const { message } = handleRefineMutationError(err, "refine.errors.generic");
      setStartError(message);
    } finally {
      setStartingRefine(false);
    }
  }, [
    applyWorkSnapshot,
    effectiveSetupModel,
    fullModeConfirmed,
    handleRefineMutationError,
    material,
    queryClient,
    refineMode,
    refineScope,
    startingRefine,
    styleId,
  ]);

  // ---- Handlers: Pause / Stop / Resume / Refresh ----
  const handleRefreshWork = React.useCallback(async () => {
    if (!currentWork || refreshingWork) return;
    setRefreshingWork(true);
    setConflictBanner(null);
    try {
      const includeItems = !isDistillRefineActive(currentWork.status);
      const latest = await distillApi.getRefineWork(currentWork.id, { includeItems });
      if (includeItems) {
        hydratedKeyRef.current = `${latest.id}:${latest.seq}`;
      }
      applyWorkSnapshot(latest);
    } catch (err) {
      toast.error(formatRefineApiError(t, tDistill, err, "refine.errors.generic", isZh));
    } finally {
      setRefreshingWork(false);
    }
  }, [applyWorkSnapshot, currentWork, isZh, refreshingWork, t, tDistill]);

  const handlePauseRefine = React.useCallback(async () => {
    if (!currentWork || controlBusy) return;
    setControlBusy("pause");
    try {
      const res = await distillApi.pauseRefine(currentWork.id, {
        operationId: createDistillOperationId(),
        expectedSeq: currentWork.seq,
      });
      applyWorkSnapshot(res.work);
      if (res.material) onMaterialUpdated(res.material);
    } catch (err) {
      handleRefineMutationError(err);
    } finally {
      setControlBusy(null);
    }
  }, [applyWorkSnapshot, controlBusy, currentWork, handleRefineMutationError, onMaterialUpdated]);

  const handleStopRefine = React.useCallback(async () => {
    if (!currentWork || controlBusy) return;
    setControlBusy("stop");
    try {
      const res = await distillApi.stopRefine(currentWork.id, {
        operationId: createDistillOperationId(),
        expectedSeq: currentWork.seq,
      });
      applyWorkSnapshot(res.work);
      if (res.material) onMaterialUpdated(res.material);
    } catch (err) {
      handleRefineMutationError(err);
    } finally {
      setControlBusy(null);
    }
  }, [applyWorkSnapshot, controlBusy, currentWork, handleRefineMutationError, onMaterialUpdated]);

  const executeResumeRefine = React.useCallback(
    async (options: {
      resendUnconfirmed: boolean;
      streamOverride?: boolean | null;
      modelOverride?: DistillModelSelection | null;
    }) => {
      if (!currentWork || controlBusy) return;
      setControlBusy(options.streamOverride === false ? "non_stream" : "resume");
      setConflictBanner(null);
      try {
        const res = await distillApi.resumeRefine(currentWork.id, {
          operationId: createDistillOperationId(),
          expectedSeq: currentWork.seq,
          modelOverride: options.modelOverride ?? undefined,
          streamOverride: options.streamOverride ?? undefined,
          resendUnconfirmed: options.resendUnconfirmed,
        });
        applyWorkSnapshot(res.work);
        if (res.material) onMaterialUpdated(res.material);
        setUnconfirmedDialog(null);
        setResumeModelPickerOpen(false);
      } catch (err) {
        const { code } = handleRefineMutationError(err);
        if (code === "batch_unconfirmed") {
          setUnconfirmedDialog({
            streamOverride: options.streamOverride,
            modelOverride: options.modelOverride,
          });
        }
      } finally {
        setControlBusy(null);
      }
    },
    [applyWorkSnapshot, controlBusy, currentWork, handleRefineMutationError, onMaterialUpdated],
  );

  const handleRequestResume = React.useCallback(
    (options?: { streamOverride?: boolean | null; modelOverride?: DistillModelSelection | null }) => {
      if (!currentWork) return;
      const chosenModel = options?.modelOverride ?? resumeModelOverride ?? null;
      if (currentWork.hasUnconfirmedBatch) {
        setUnconfirmedDialog({
          streamOverride: options?.streamOverride,
          modelOverride: chosenModel,
        });
        return;
      }
      void executeResumeRefine({
        resendUnconfirmed: false,
        streamOverride: options?.streamOverride,
        modelOverride: chosenModel,
      });
    },
    [currentWork, executeResumeRefine, resumeModelOverride],
  );

  // ---- Handlers: Item & Bulk Decisions ----
  const handleItemDecision = React.useCallback(
    async (item: DistillRefineItem, decision: DistillRefineItemDecision) => {
      if (!currentWork || !material || busyItemId || controlBusy) return;
      setBusyItemId(item.id);
      setConflictBanner(null);
      try {
        const res = await distillApi.applyRefineItem(currentWork.id, {
          operationId: createDistillOperationId(),
          itemId: item.id,
          decision,
          baseRevision: material.revision,
          expectedSeq: currentWork.seq,
        });
        hydratedKeyRef.current = `${res.work.id}:${res.work.seq}`;
        applyWorkSnapshot(res.work);
        if (res.material) {
          onMaterialUpdated(res.material);
          if (res.material.rangesNeedReview) {
            setRangesNeedReviewBanner(true);
          }
        }
        toast.success(t("refine.items.itemUpdatedToast"));
      } catch (err) {
        handleRefineMutationError(err);
      } finally {
        setBusyItemId(null);
      }
    },
    [
      applyWorkSnapshot,
      busyItemId,
      controlBusy,
      currentWork,
      handleRefineMutationError,
      material,
      onMaterialUpdated,
      t,
    ],
  );

  const handleBulkDecision = React.useCallback(
    async (decision: DistillRefineItemDecision) => {
      if (!currentWork || !material || controlBusy || busyItemId) return;
      setControlBusy("bulk");
      setConflictBanner(null);
      try {
        const res = await distillApi.applyRefineBulk(currentWork.id, {
          operationId: createDistillOperationId(),
          decision,
          includeDecided: false,
          baseRevision: material.revision,
          expectedSeq: currentWork.seq,
        });
        hydratedKeyRef.current = `${res.work.id}:${res.work.seq}`;
        applyWorkSnapshot(res.work);
        if (res.material) {
          onMaterialUpdated(res.material);
          if (res.material.rangesNeedReview) {
            setRangesNeedReviewBanner(true);
          }
        }
        toast.success(
          decision === "accepted"
            ? t("refine.items.bulkAcceptedToast")
            : t("refine.items.bulkIgnoredToast"),
        );
      } catch (err) {
        handleRefineMutationError(err);
      } finally {
        setControlBusy(null);
      }
    },
    [
      applyWorkSnapshot,
      busyItemId,
      controlBusy,
      currentWork,
      handleRefineMutationError,
      material,
      onMaterialUpdated,
      t,
    ],
  );

  // ---- Handlers: One-click Restore Original & Conflict Protection ----
  const executeRestoreOriginal = React.useCallback(
    async (opts: {
      workId: string;
      baseRevision: number;
      expectedSeq: number;
      forceOverwrite: boolean;
    }) => {
      if (controlBusy || busyItemId) return;
      setControlBusy("restore");
      setConflictBanner(null);
      try {
        const res = await distillApi.restoreRefineOriginal(opts.workId, {
          operationId: createDistillOperationId(),
          baseRevision: opts.baseRevision,
          expectedSeq: opts.expectedSeq,
          forceOverwrite: opts.forceOverwrite,
        });
        hydratedKeyRef.current = `${res.work.id}:${res.work.seq}`;
        applyWorkSnapshot(res.work);
        setRestoreConflict(null);
        if (res.material) {
          onMaterialUpdated(res.material);
          if (res.material.rangesNeedReview) {
            setRangesNeedReviewBanner(true);
          }
        }
        toast.success(t("refine.restore.successToast"));
      } catch (err) {
        const conflict = extractDistillRefineConflict(err);
        if (conflict?.currentMaterial) {
          onMaterialUpdated(conflict.currentMaterial);
        }
        if (conflict?.work) {
          applyWorkSnapshot(conflict.work);
        }
        const code = (conflict?.errorCode ?? extractDistillErrorInfo(err).errorCode ?? "")
          .trim()
          .toLowerCase();
        if (
          !opts.forceOverwrite &&
          (conflict?.hasSubsequentEdits || code === "subsequent_edits_conflict")
        ) {
          const latestWork = conflict?.work ?? currentWork;
          const latestRev =
            conflict?.currentMaterial?.revision ??
            conflict?.currentMaterialRevision ??
            material?.revision ??
            opts.baseRevision;
          setRestoreConflict({
            workId: opts.workId,
            appliedRevision: latestWork?.appliedRevision ?? currentWork?.appliedRevision ?? null,
            currentRevision: latestRev,
            expectedSeq: latestWork?.seq ?? opts.expectedSeq,
          });
          return;
        }
        handleRefineMutationError(err);
      } finally {
        setControlBusy(null);
      }
    },
    [
      applyWorkSnapshot,
      busyItemId,
      controlBusy,
      currentWork,
      handleRefineMutationError,
      material?.revision,
      onMaterialUpdated,
      t,
    ],
  );

  // ---- Derived counts for diff view ----
  const filteredItems = React.useMemo(() => {
    const items = currentWork?.items ?? [];
    switch (itemFilter) {
      case "pending":
        return items.filter((i) => i.decision === "pending");
      case "accepted":
        return items.filter((i) => i.decision === "accepted");
      case "ignored":
        return items.filter((i) => i.decision === "ignored");
      case "mark_only":
        return items.filter((i) => i.markOnly);
      case "all":
      default:
        return items;
    }
  }, [currentWork?.items, itemFilter]);

  const pendingBreakdown = React.useMemo(() => {
    const items = currentWork?.items ?? [];
    let editable = 0;
    let markOnly = 0;
    for (const item of items) {
      if (item.decision !== "pending") continue;
      if (item.markOnly) markOnly += 1;
      else editable += 1;
    }
    return { editable, markOnly, total: editable + markOnly };
  }, [currentWork?.items]);

  const batchSummary = React.useMemo(() => {
    const batches = currentWork?.batches ?? [];
    const total = batches.length;
    const done = batches.filter((b) => b.status === "done").length;
    const percent =
      total > 0
        ? Math.round((done / total) * 100)
        : currentWork?.status === "completed"
          ? 100
          : 0;
    return { total, done, percent };
  }, [currentWork?.batches, currentWork?.status]);

  const canApplyCurrentItems = Boolean(
    currentWork && !isDistillRefineActive(currentWork.status) && material?.textAvailable,
  );

  const canRetryNonStreamNow = Boolean(
    currentWork &&
      canResumeRefineWork(currentWork.status) &&
      currentWork.transport !== "agy_stream" &&
      (currentWork.canRetryNonStream || isStreamIncompatibleError(currentWork.errorCode)),
  );

  const resumeModelChoice: ModelChoice = React.useMemo(
    () => ({
      modelId: resumeModelOverride?.modelId ?? null,
      cliEffort: resumeModelOverride?.thinkingEffort ?? null,
    }),
    [resumeModelOverride?.modelId, resumeModelOverride?.thinkingEffort],
  );

  const currentWorkModelChoice: ModelChoice = React.useMemo(
    () => ({
      modelId: currentWork?.modelSelection?.modelId ?? null,
      cliEffort: currentWork?.modelSelection?.thinkingEffort ?? null,
    }),
    [currentWork?.modelSelection?.modelId, currentWork?.modelSelection?.thinkingEffort],
  );

  const handleCopyItemSnippet = React.useCallback(
    async (text: string) => {
      try {
        await copyTextToClipboard(text);
        toast.success(t("refine.items.copiedSnippet"));
      } catch {
        toast.error(t("refine.items.copyFailed"));
      }
    },
    [t],
  );

  // Guard: when closed or no material, render nothing without launching requests
  if (!open || !material) {
    return null;
  }

  return (
    <>
      <Dialog open={open} onOpenChange={onOpenChange}>
        <DialogContent
          className="flex h-[88dvh] max-h-[88dvh] w-full max-w-[calc(100%-1rem)] flex-col gap-0 overflow-hidden p-0 sm:max-w-3xl"
          onEscapeKeyDown={(event) => {
            if (unconfirmedDialog || restoreConflict) {
              event.preventDefault();
            }
          }}
        >
          {/* Header */}
          <DialogHeader className="shrink-0 border-b px-4 py-3 pr-10 text-left">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="min-w-0 flex-1">
                <DialogTitle className="truncate text-base">
                  {material.title || material.fileName || t("dialog.title")}
                </DialogTitle>
                <DialogDescription className="mt-0.5 text-xs">
                  {t("dialog.subtitle")}
                </DialogDescription>
              </div>
              <DistillSegmented<DistillMarkdownRefineMode>
                value={activeTab}
                onChange={setActiveTab}
                options={[
                  { value: "export", label: t("dialog.tabExport") },
                  { value: "refine", label: t("dialog.tabRefine") },
                ]}
              />
            </div>
          </DialogHeader>

          {/* Inline confirmation bars (eliminates nested dialogs) */}
          {(unconfirmedDialog !== null || restoreConflict !== null) && (
            <div className="shrink-0 space-y-2 border-b bg-muted/20 px-4 py-2.5 text-xs">
              {unconfirmedDialog !== null && (
                <div
                  role="alert"
                  className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/50 bg-amber-500/10 px-3 py-2"
                >
                  <div className="min-w-0 flex-1 space-y-0.5">
                    <p className="flex items-center gap-1.5 font-semibold text-amber-900 dark:text-amber-200">
                      <AlertTriangle className="size-3.5 shrink-0" />
                      <span>{t("refine.controls.unconfirmedDialogTitle")}</span>
                    </p>
                    <p className="text-amber-900/90 dark:text-amber-200/90">
                      {t("refine.controls.unconfirmedDialogDesc")}
                    </p>
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      className={TOUCH_BTN_CLASS}
                      onClick={() => setUnconfirmedDialog(null)}
                    >
                      {t("refine.controls.unconfirmedDialogCancel")}
                    </Button>
                    <Button
                      type="button"
                      size="xs"
                      className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                      disabled={controlBusy !== null}
                      onClick={() => {
                        if (!unconfirmedDialog) return;
                        void executeResumeRefine({
                          resendUnconfirmed: true,
                          streamOverride: unconfirmedDialog.streamOverride,
                          modelOverride: unconfirmedDialog.modelOverride,
                        });
                      }}
                    >
                      {controlBusy !== null && <Loader2 className="mr-1.5 size-3.5 animate-spin" />}
                      {t("refine.controls.unconfirmedDialogConfirm")}
                    </Button>
                  </div>
                </div>
              )}

              {restoreConflict !== null && (
                <div
                  role="alert"
                  className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2"
                >
                  <div className="min-w-0 flex-1 space-y-0.5">
                    <p className="flex items-center gap-1.5 font-semibold text-destructive">
                      <ShieldAlert className="size-3.5 shrink-0" />
                      <span>{t("refine.restore.conflictDialogTitle")}</span>
                    </p>
                    <p className="text-muted-foreground">
                      {t("refine.restore.conflictDialogDesc", {
                        appliedRev: restoreConflict.appliedRevision ?? "-",
                        currentRev: restoreConflict.currentRevision ?? "-",
                      })}
                    </p>
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      className={TOUCH_BTN_CLASS}
                      onClick={() => setRestoreConflict(null)}
                    >
                      {t("refine.restore.conflictKeepNew")}
                    </Button>
                    <Button
                      type="button"
                      variant="destructive"
                      size="xs"
                      className={TOUCH_BTN_CLASS}
                      disabled={controlBusy !== null}
                      onClick={() => {
                        if (!restoreConflict) return;
                        void executeRestoreOriginal({
                          workId: restoreConflict.workId,
                          baseRevision: restoreConflict.currentRevision,
                          expectedSeq: restoreConflict.expectedSeq,
                          forceOverwrite: true,
                        });
                      }}
                    >
                      {controlBusy === "restore" && (
                        <Loader2 className="mr-1.5 size-3.5 animate-spin" />
                      )}
                      {t("refine.restore.conflictForceOverwrite")}
                    </Button>
                  </div>
                </div>
              )}
            </div>
          )}

          {/* Body */}
          <div className="min-h-0 flex-1 overflow-y-auto px-4 py-4">
            {!canDistill || !styleId ? (
              <div
                role="alert"
                className="flex items-start gap-2.5 rounded-xl border border-amber-500/40 bg-amber-500/10 p-3.5 text-sm text-amber-900 dark:text-amber-200"
              >
                <AlertTriangle className="mt-0.5 size-4 shrink-0" />
                <span>{t("dialog.unavailable")}</span>
              </div>
            ) : activeTab === "export" ? (
              /* ======================== EXPORT MARKDOWN TAB ======================== */
              <div className="space-y-4">
                {!material.textAvailable && (
                  <div
                    role="alert"
                    className="flex items-start gap-2.5 rounded-xl border border-destructive/40 bg-destructive/10 p-3.5 text-sm text-destructive"
                  >
                    <AlertTriangle className="mt-0.5 size-4 shrink-0" />
                    <span>{t("export.textUnavailable")}</span>
                  </div>
                )}

                {/* Scope selector */}
                <section className="space-y-2.5 rounded-xl border p-3.5">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <span className="text-sm font-medium">{t("export.scopeLabel")}</span>
                    <DistillSegmented<DistillMarkdownScope>
                      value={exportScope}
                      onChange={(next) => {
                        setExportScope(next);
                        setExportError(null);
                      }}
                      options={[
                        { value: "all", label: t("export.scopeAll") },
                        { value: "selected", label: t("export.scopeSelected") },
                      ]}
                    />
                  </div>

                  <div className="grid gap-2 sm:grid-cols-2">
                    <button
                      type="button"
                      aria-pressed={exportScope === "all"}
                      onClick={() => {
                        setExportScope("all");
                        setExportError(null);
                      }}
                      className={cn(
                        "rounded-lg border p-3 text-left transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                        exportScope === "all"
                          ? "border-primary bg-primary/5"
                          : "border-border hover:bg-muted/40",
                      )}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-sm font-medium">{t("export.scopeAll")}</span>
                        {exportScope === "all" && <Check className="size-4 text-primary" />}
                      </div>
                      <p className="mt-1 text-xs text-muted-foreground">
                        {sectionStats.totalSections > 0
                          ? t("export.scopeAllDesc", {
                              chapters: sectionStats.totalSections,
                              chars: formatCharCount(sectionStats.totalChars, isZh),
                            })
                          : t("export.scopeAllNoSectionsDesc", {
                              chars: formatCharCount(sectionStats.totalChars, isZh),
                            })}
                      </p>
                    </button>

                    <button
                      type="button"
                      aria-pressed={exportScope === "selected"}
                      onClick={() => {
                        setExportScope("selected");
                        setExportError(null);
                      }}
                      className={cn(
                        "rounded-lg border p-3 text-left transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                        exportScope === "selected"
                          ? "border-primary bg-primary/5"
                          : "border-border hover:bg-muted/40",
                      )}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-sm font-medium">{t("export.scopeSelected")}</span>
                        {exportScope === "selected" && <Check className="size-4 text-primary" />}
                      </div>
                      <p className="mt-1 text-xs text-muted-foreground">
                        {t("export.scopeSelectedDesc", {
                          selected: sectionStats.selectedCount,
                          total: sectionStats.totalSections,
                          chars: formatCharCount(sectionStats.selectedChars, isZh),
                        })}
                      </p>
                    </button>
                  </div>

                  <p className="flex items-start gap-1.5 text-xs text-muted-foreground">
                    <Info className="mt-0.5 size-3.5 shrink-0" />
                    <span>{t("export.scopeNote")}</span>
                  </p>
                </section>

                {/* Empty selection guard */}
                {material.textAvailable && exportScope === "selected" && !canDownloadExport && (
                  <div
                    role="alert"
                    className="flex items-start gap-2.5 rounded-xl border border-amber-500/40 bg-amber-500/10 p-3 text-xs text-amber-900 dark:text-amber-200"
                  >
                    <AlertTriangle className="mt-0.5 size-4 shrink-0" />
                    <span>{t("export.emptySelection")}</span>
                  </div>
                )}

                {/* Planned file & reversible format card */}
                <section className="space-y-3 rounded-xl border p-3.5">
                  <div className="grid gap-2 text-sm sm:grid-cols-2">
                    <div className="space-y-0.5">
                      <div className="text-xs text-muted-foreground">
                        {t("export.fileNameLabel")}
                      </div>
                      <div className="flex items-center gap-1.5 font-mono text-xs break-all">
                        <FileText className="size-3.5 shrink-0 text-muted-foreground" />
                        <span>{exportFileName}</span>
                      </div>
                    </div>
                    <div className="space-y-0.5">
                      <div className="text-xs text-muted-foreground">
                        {t("export.summaryLabel")}
                      </div>
                      <div className="text-xs font-medium">
                        {exportScope === "all" && sectionStats.totalSections === 0
                          ? t("export.summaryNoSections", {
                              chars: formatCharCount(sectionStats.totalChars, isZh),
                            })
                          : t("export.summaryValue", {
                              chapters:
                                exportScope === "all"
                                  ? sectionStats.totalSections
                                  : sectionStats.selectedCount,
                              chars: formatCharCount(
                                exportScope === "all"
                                  ? sectionStats.totalChars
                                  : sectionStats.selectedChars,
                                isZh,
                              ),
                            })}
                      </div>
                    </div>
                  </div>

                  <div className="rounded-lg bg-muted/40 p-3">
                    <div className="text-xs font-medium">{t("export.formatTitle")}</div>
                    <p className="mt-1 text-xs leading-relaxed text-muted-foreground">
                      {t("export.formatDesc")}
                    </p>
                  </div>

                  {exportError && (
                    <div
                      role="alert"
                      className="flex items-start gap-2 rounded-lg border border-destructive/40 bg-destructive/10 p-2.5 text-xs text-destructive"
                    >
                      <XCircle className="mt-0.5 size-4 shrink-0" />
                      <span>{exportError}</span>
                    </div>
                  )}

                  <div className="flex flex-wrap items-center gap-2 pt-1">
                    <Button
                      type="button"
                      disabled={!canDownloadExport || downloading}
                      onClick={() => void handleDownloadMarkdown()}
                    >
                      {downloading ? (
                        <>
                          <Loader2 className="mr-1.5 size-4 animate-spin" />
                          {t("export.downloading")}
                        </>
                      ) : (
                        <>
                          <Download className="mr-1.5 size-4" />
                          {t("export.downloadButton")}
                        </>
                      )}
                    </Button>
                    {downloading && (
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        onClick={handleCancelDownload}
                      >
                        <X className="mr-1 size-3.5" />
                        {t("export.cancelDownload")}
                      </Button>
                    )}
                  </div>
                </section>

                {/* Cross-link to AI Refine */}
                <section className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-dashed p-3.5">
                  <div className="min-w-0 flex-1 space-y-0.5">
                    <div className="flex items-center gap-1.5 text-sm font-medium">
                      <Sparkles className="size-4 text-primary" />
                      <span>{t("export.refineFirstTitle")}</span>
                    </div>
                    <p className="text-xs text-muted-foreground">{t("export.refineFirstDesc")}</p>
                  </div>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    onClick={() => setActiveTab("refine")}
                  >
                    {t("export.refineFirstAction")}
                  </Button>
                </section>
              </div>
            ) : (
              /* ======================== AI REFINE TAB ======================== */
              <div className="space-y-4">
                {/* Top navigation bar when existing refine works exist */}
                {(works.length > 0 || currentWork) && (
                  <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border bg-muted/25 px-3 py-2">
                    <div className="flex flex-wrap items-center gap-2">
                      {showSetupView ? (
                        <Button
                          type="button"
                          variant="ghost"
                          size="sm"
                          onClick={() => {
                            if (!selectedWorkId && works.length > 0) {
                              const picked = pickInitialWork(works);
                              if (picked) {
                                setSelectedWorkId(picked.id);
                                setTrackedWork(picked);
                              }
                            }
                            setRefineView("task");
                          }}
                        >
                          <ArrowLeft className="mr-1 size-3.5" />
                          {t("refine.backToTaskButton")}
                        </Button>
                      ) : (
                        <>
                          {works.length > 1 && (
                            <div className="flex items-center gap-1.5">
                              <History className="size-3.5 text-muted-foreground" />
                              <Select
                                value={selectedWorkId ?? ""}
                                onValueChange={(nextId) => {
                                  setSelectedWorkId(nextId);
                                  const match = works.find((w) => w.id === nextId) ?? null;
                                  setTrackedWork(match);
                                  setConflictBanner(null);
                                  setItemFilter("all");
                                  hydratedKeyRef.current = null;
                                }}
                              >
                                <SelectTrigger
                                  aria-label={t("refine.historyLabel")}
                                  className="h-8 w-auto min-w-[200px] text-xs"
                                >
                                  <SelectValue />
                                </SelectTrigger>
                                <SelectContent>
                                  {works.map((w) => (
                                    <SelectItem key={w.id} value={w.id} className="text-xs">
                                      {t("refine.historyOption", {
                                        mode:
                                          w.mode === "full"
                                            ? t("refine.modeFull")
                                            : t("refine.modeSuspects"),
                                        status: t(`refine.status.${w.status}` as never) as string,
                                        count: w.totalItemCount,
                                      })}
                                    </SelectItem>
                                  ))}
                                </SelectContent>
                              </Select>
                            </div>
                          )}
                          <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            disabled={Boolean(activeWorkInList)}
                            title={activeWorkInList ? t("refine.activeTaskLockHint") : undefined}
                            onClick={() => {
                              setStartError(null);
                              setConflictBanner(null);
                              setRefineView("setup");
                            }}
                          >
                            <Plus className="mr-1 size-3.5" />
                            {t("refine.newTaskButton")}
                          </Button>
                        </>
                      )}
                    </div>

                    {!showSetupView && currentWork && (
                      <Button
                        type="button"
                        variant="ghost"
                        size="sm"
                        disabled={refreshingWork}
                        onClick={() => void handleRefreshWork()}
                      >
                        <RefreshCw
                          className={cn("mr-1 size-3.5", refreshingWork && "animate-spin")}
                        />
                        {t("refine.refreshStatus")}
                      </Button>
                    )}
                  </div>
                )}

                {!material.textAvailable && (
                  <div
                    role="alert"
                    className="flex items-start gap-2.5 rounded-xl border border-destructive/40 bg-destructive/10 p-3.5 text-sm text-destructive"
                  >
                    <AlertTriangle className="mt-0.5 size-4 shrink-0" />
                    <span>{t("refine.textUnavailable")}</span>
                  </div>
                )}

                {rangesNeedReviewBanner && (
                  <div
                    role="status"
                    className="flex items-start justify-between gap-2 rounded-xl border border-amber-500/40 bg-amber-500/10 p-3 text-xs text-amber-900 dark:text-amber-200"
                  >
                    <div className="flex items-start gap-2">
                      <AlertTriangle className="mt-0.5 size-4 shrink-0" />
                      <span>{t("refine.restore.rangesNeedReview")}</span>
                    </div>
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon"
                      className="size-6 shrink-0"
                      aria-label={t("dialog.close")}
                      onClick={() => setRangesNeedReviewBanner(false)}
                    >
                      <X className="size-3.5" />
                    </Button>
                  </div>
                )}

                {conflictBanner && (
                  <div
                    role="alert"
                    className="space-y-2 rounded-xl border border-amber-500/50 bg-amber-500/10 p-3.5 text-xs text-amber-950 dark:text-amber-200"
                  >
                    <div className="flex items-center gap-1.5 font-medium">
                      <ShieldAlert className="size-4 shrink-0" />
                      <span>{t("refine.conflict.title")}</span>
                    </div>
                    <p className="leading-relaxed">{conflictBanner.message}</p>
                    <div className="flex flex-wrap gap-2">
                      {currentWork && (
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          disabled={refreshingWork}
                          onClick={() => void handleRefreshWork()}
                        >
                          <RefreshCw
                            className={cn("mr-1 size-3.5", refreshingWork && "animate-spin")}
                          />
                          {t("refine.conflict.refreshButton")}
                        </Button>
                      )}
                      {conflictBanner.kind === "subsequent_edits" && !activeWorkInList && (
                        <Button
                          type="button"
                          variant="secondary"
                          size="sm"
                          onClick={() => {
                            setConflictBanner(null);
                            setRefineView("setup");
                          }}
                        >
                          <Plus className="mr-1 size-3.5" />
                          {t("refine.conflict.startNewButton")}
                        </Button>
                      )}
                    </div>
                  </div>
                )}

                {showSetupView ? (
                  /* -------------------- REFINE SETUP & ESTIMATE -------------------- */
                  <div className="space-y-4">
                    <p className="flex items-start gap-1.5 text-xs text-muted-foreground">
                      <Info className="mt-0.5 size-3.5 shrink-0" />
                      <span>{t("refine.effectNotice")}</span>
                    </p>

                    {/* Inspection Mode (default: suspects; explicit opt-in: full) */}
                    <section className="space-y-2.5 rounded-xl border p-3.5">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <span className="text-sm font-medium">{t("refine.modeLabel")}</span>
                        <DistillSegmented<DistillRefineMode>
                          value={refineMode}
                          onChange={setRefineMode}
                          options={[
                            { value: "suspects", label: t("refine.modeSuspects") },
                            { value: "full", label: t("refine.modeFull") },
                          ]}
                        />
                      </div>

                      <div className="grid gap-2 sm:grid-cols-2">
                        <button
                          type="button"
                          aria-pressed={refineMode === "suspects"}
                          onClick={() => setRefineMode("suspects")}
                          className={cn(
                            "rounded-lg border p-3 text-left transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                            refineMode === "suspects"
                              ? "border-primary bg-primary/5"
                              : "border-border hover:bg-muted/40",
                          )}
                        >
                          <div className="flex items-center justify-between gap-2">
                            <span className="text-sm font-medium">{t("refine.modeSuspects")}</span>
                            {refineMode === "suspects" && <Check className="size-4 text-primary" />}
                          </div>
                          <p className="mt-1 text-xs leading-relaxed text-muted-foreground">
                            {t("refine.modeSuspectsDesc")}
                          </p>
                        </button>

                        <button
                          type="button"
                          aria-pressed={refineMode === "full"}
                          onClick={() => setRefineMode("full")}
                          className={cn(
                            "rounded-lg border p-3 text-left transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                            refineMode === "full"
                              ? "border-amber-500/70 bg-amber-500/5"
                              : "border-border hover:bg-muted/40",
                          )}
                        >
                          <div className="flex items-center justify-between gap-2">
                            <span className="text-sm font-medium">{t("refine.modeFull")}</span>
                            {refineMode === "full" && (
                              <Check className="size-4 text-amber-600 dark:text-amber-400" />
                            )}
                          </div>
                          <p className="mt-1 text-xs leading-relaxed text-muted-foreground">
                            {t("refine.modeFullDesc")}
                          </p>
                        </button>
                      </div>

                      {refineMode === "full" && (
                        <label className="flex cursor-pointer items-start gap-2.5 rounded-lg border border-amber-500/40 bg-amber-500/10 p-2.5 text-xs text-amber-950 dark:text-amber-200">
                          <Checkbox
                            checked={fullModeConfirmed}
                            onCheckedChange={(checked) => setFullModeConfirmed(checked === true)}
                            className="mt-0.5"
                          />
                          <span className="leading-relaxed">{t("refine.modeFullConfirm")}</span>
                        </label>
                      )}
                    </section>

                    {/* Scope selection (always minus excluded ranges) */}
                    <section className="space-y-2.5 rounded-xl border p-3.5">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <span className="text-sm font-medium">{t("refine.scopeLabel")}</span>
                        <DistillSegmented<DistillRefineScope>
                          value={refineScope}
                          onChange={setRefineScope}
                          options={[
                            { value: "all", label: t("refine.scopeAll") },
                            { value: "selected", label: t("refine.scopeSelected") },
                          ]}
                        />
                      </div>
                      <p className="text-xs text-muted-foreground">
                        {refineScope === "all"
                          ? t("refine.scopeAllDesc")
                          : t("refine.scopeSelectedDesc", {
                              selected: sectionStats.selectedCount,
                              total: sectionStats.totalSections,
                            })}
                      </p>
                    </section>

                    {/* Model selection */}
                    <section className="space-y-3 rounded-xl border p-3.5">
                      <ModelField
                        label={t("refine.modelLabel")}
                        choice={setupModelChoice}
                        inherited={inheritedModelChoice}
                        follow={
                          defaultModel?.modelId
                            ? t("refine.modelFollowDefault")
                            : t("refine.modelDefaultFallback")
                        }
                        allow={(model) => !isSiwcModel(settings, model)}
                        onChange={(choice) => {
                          setModelOverride(
                            buildModelSelection(
                              settings,
                              choice,
                              modelOverride?.streamOverride,
                            ),
                          );
                        }}
                      />

                      {effectiveSetupIsCli && (
                        <CliParameters
                          choice={effectiveSetupChoice}
                          onChange={(choice) => {
                            setModelOverride(buildModelSelection(settings, choice, null));
                          }}
                        />
                      )}

                      {effectiveSetupSupportsReasoning && (
                        <div className="flex flex-wrap items-center gap-2 text-xs">
                          <span className="font-medium text-muted-foreground">
                            {t("refine.effortLabel")}
                          </span>
                          <Select
                            value={effectiveSetupChoice.cliEffort ?? "__follow__"}
                            onValueChange={(next) => {
                              setModelOverride(
                                buildModelSelection(
                                  settings,
                                  {
                                    modelId: effectiveSetupChoice.modelId,
                                    cliEffort: next === "__follow__" ? null : next,
                                  },
                                  modelOverride?.streamOverride,
                                ),
                              );
                            }}
                          >
                            <SelectTrigger className="h-7 w-32 text-xs">
                              <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                              <SelectItem value="__follow__">{t("refine.effortFollow")}</SelectItem>
                              {REASONING_LEVELS.map((level) => (
                                <SelectItem key={level} value={level}>
                                  {level}
                                </SelectItem>
                              ))}
                            </SelectContent>
                          </Select>
                        </div>
                      )}

                      {!effectiveSetupIsCli && (
                        <div className="flex flex-wrap items-center gap-2 text-xs">
                          <span className="font-medium text-muted-foreground">
                            {t("refine.streamOverrideLabel")}
                          </span>
                          <Select
                            value={
                              effectiveSetupModel?.streamOverride === false ? "non_stream" : "auto"
                            }
                            onValueChange={(next) => {
                              const nextStream = next === "non_stream" ? false : null;
                              setModelOverride(
                                buildModelSelection(settings, effectiveSetupChoice, nextStream),
                              );
                            }}
                          >
                            <SelectTrigger className="h-7 w-36 text-xs">
                              <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                              <SelectItem value="auto">{t("refine.streamAuto")}</SelectItem>
                              <SelectItem value="non_stream">
                                {t("refine.streamNonStream")}
                              </SelectItem>
                            </SelectContent>
                          </Select>
                        </div>
                      )}
                    </section>

                    {/* Pre-run Estimate Panel */}
                    <section
                      aria-live="polite"
                      className="space-y-3 rounded-xl border bg-muted/20 p-3.5"
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-sm font-medium">{t("refine.estimate.title")}</span>
                        <Button
                          type="button"
                          variant="ghost"
                          size="sm"
                          className="h-7 px-2 text-xs"
                          disabled={estimateQuery.isFetching}
                          onClick={() => void estimateQuery.refetch()}
                        >
                          <RefreshCw
                            className={cn(
                              "mr-1 size-3",
                              estimateQuery.isFetching && "animate-spin",
                            )}
                          />
                          {t("refine.estimate.retry")}
                        </Button>
                      </div>

                      {estimateQuery.isLoading ? (
                        <div className="flex items-center gap-2 py-2 text-xs text-muted-foreground">
                          <Loader2 className="size-4 animate-spin" />
                          <span>{t("refine.estimate.loading")}</span>
                        </div>
                      ) : estimateQuery.isError ? (
                        <div
                          role="alert"
                          className="flex items-start gap-2 rounded-lg border border-destructive/40 bg-destructive/10 p-2.5 text-xs text-destructive"
                        >
                          <XCircle className="mt-0.5 size-4 shrink-0" />
                          <span>
                            {formatRefineApiError(
                              t,
                              tDistill,
                              estimateQuery.error,
                              "refine.estimate.error",
                              isZh,
                            )}
                          </span>
                        </div>
                      ) : estimateQuery.data ? (
                        (() => {
                          const est = estimateQuery.data;
                          const suspectEntries = Object.entries(est.suspectReasonCounts ?? {}).filter(
                            ([, count]) => count > 0,
                          );
                          return (
                            <div className="space-y-3">
                              {/* Model status */}
                              <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                                <span className="text-muted-foreground">
                                  {t("refine.modelTargetLabel")}
                                </span>
                                <span className="font-medium">
                                  {describeModelSelection(
                                    est.modelSelection ?? effectiveSetupModel,
                                    settings,
                                    t("refine.modelUnavailable"),
                                  )}
                                </span>
                              </div>

                              {est.modelErrorCode && (
                                <div
                                  role="alert"
                                  className="flex items-start gap-2 rounded-lg border border-destructive/40 bg-destructive/10 p-2.5 text-xs text-destructive"
                                >
                                  <AlertTriangle className="mt-0.5 size-4 shrink-0" />
                                  <span>
                                    {formatRefineError(
                                      t,
                                      tDistill,
                                      est.modelErrorCode,
                                      null,
                                      "refine.modelUnavailable",
                                      isZh,
                                    )}
                                  </span>
                                </div>
                              )}

                              {/* Stats grid */}
                              <div className="grid grid-cols-2 gap-2 text-xs sm:grid-cols-3">
                                <div className="rounded-lg border bg-background p-2">
                                  <div className="text-muted-foreground">
                                    {t("refine.estimate.scopedChars")}
                                  </div>
                                  <div className="mt-0.5 font-medium tabular-nums">
                                    {formatCharCount(est.scopedChars, isZh)}
                                  </div>
                                </div>
                                <div className="rounded-lg border bg-background p-2">
                                  <div className="text-muted-foreground">
                                    {t("refine.estimate.excludedChars")}
                                  </div>
                                  <div className="mt-0.5 font-medium tabular-nums">
                                    {formatCharCount(est.excludedChars, isZh)}
                                  </div>
                                </div>
                                <div className="rounded-lg border bg-background p-2">
                                  <div className="text-muted-foreground">
                                    {t("refine.estimate.effectiveRanges")}
                                  </div>
                                  <div className="mt-0.5 font-medium tabular-nums">
                                    {t("refine.estimate.effectiveRangesValue", {
                                      count: est.effectiveRanges.length,
                                    })}
                                  </div>
                                </div>
                                <div className="rounded-lg border bg-background p-2">
                                  <div className="text-muted-foreground">
                                    {t("refine.estimate.suspectCount")}
                                  </div>
                                  <div className="mt-0.5 font-medium tabular-nums">
                                    {t("refine.estimate.suspectCountValue", {
                                      count: est.suspectSegmentCount,
                                    })}
                                  </div>
                                </div>
                                <div className="rounded-lg border bg-background p-2">
                                  <div className="text-muted-foreground">
                                    {t("refine.estimate.batchPlan")}
                                  </div>
                                  <div className="mt-0.5 font-medium tabular-nums">
                                    {t("refine.estimate.batchPlanValue", {
                                      batches: est.plannedBatchCount,
                                      segments: est.plannedSegmentCount,
                                    })}
                                  </div>
                                </div>
                                <div className="rounded-lg border bg-background p-2">
                                  <div className="text-muted-foreground">
                                    {t("refine.estimate.estimatedInput")}
                                  </div>
                                  <div className="mt-0.5 font-medium tabular-nums">
                                    {t("refine.estimate.estimatedInputValue", {
                                      chars: formatCharCount(est.estimatedInputChars, isZh),
                                      tokens: formatTokenCount(est.estimatedInputTokens, isZh),
                                    })}
                                  </div>
                                </div>
                              </div>

                              {est.capacity?.availableTokens != null &&
                                est.capacity.availableTokens > 0 && (
                                  <div className="text-xs text-muted-foreground">
                                    {t("refine.estimate.capacity")}：
                                    {t("refine.estimate.capacityValue", {
                                      tokens: formatTokenCount(est.capacity.availableTokens, isZh),
                                    })}
                                  </div>
                                )}

                              {est.excludedChars > 0 && (
                                <p className="flex items-start gap-1.5 text-xs text-emerald-700 dark:text-emerald-300">
                                  <ShieldAlert className="mt-0.5 size-3.5 shrink-0" />
                                  <span>
                                    {t("refine.excludedProtected", {
                                      chars: formatCharCount(est.excludedChars, isZh),
                                    })}
                                  </span>
                                </p>
                              )}

                              {suspectEntries.length > 0 && (
                                <div className="space-y-1.5">
                                  <div className="text-xs font-medium text-muted-foreground">
                                    {t("refine.estimate.suspectBreakdown")}
                                  </div>
                                  <div className="flex flex-wrap gap-1.5">
                                    {suspectEntries.map(([reason, count]) => (
                                      <Badge
                                        key={reason}
                                        variant="secondary"
                                        className="text-[11px] font-normal"
                                      >
                                        {
                                          t(`refine.suspectReasons.${reason}` as never, {
                                            defaultValue: reason,
                                          }) as string
                                        }
                                        {" · "}
                                        {count}
                                      </Badge>
                                    ))}
                                  </div>
                                </div>
                              )}

                              {est.nothingToCheck && (
                                <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 p-2.5 text-xs text-amber-950 dark:text-amber-200">
                                  <span>
                                    {refineMode === "suspects" && est.scopedChars > 0
                                      ? t("refine.estimate.nothingSuspects")
                                      : t("refine.estimate.nothingEmpty")}
                                  </span>
                                  {refineMode === "suspects" && est.scopedChars > 0 && (
                                    <Button
                                      type="button"
                                      variant="outline"
                                      size="sm"
                                      className="h-7 text-xs"
                                      onClick={() => setRefineMode("full")}
                                    >
                                      {t("refine.estimate.switchToFull")}
                                    </Button>
                                  )}
                                </div>
                              )}
                            </div>
                          );
                        })()
                      ) : null}
                    </section>

                    {startError && (
                      <div
                        role="alert"
                        className="flex items-start gap-2 rounded-xl border border-destructive/40 bg-destructive/10 p-3 text-xs text-destructive"
                      >
                        <XCircle className="mt-0.5 size-4 shrink-0" />
                        <span>{startError}</span>
                      </div>
                    )}

                    {/* Start action */}
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      {refineMode === "full" && !fullModeConfirmed ? (
                        <span className="text-xs text-amber-700 dark:text-amber-300">
                          {t("refine.startConfirmFullHint")}
                        </span>
                      ) : (
                        <span />
                      )}
                      <Button
                        type="button"
                        disabled={
                          !material.textAvailable ||
                          startingRefine ||
                          Boolean(activeWorkInList) ||
                          estimateQuery.isLoading ||
                          Boolean(estimateQuery.data?.nothingToCheck) ||
                          Boolean(estimateQuery.data?.modelErrorCode) ||
                          (refineMode === "full" && !fullModeConfirmed)
                        }
                        onClick={() => void handleStartRefine()}
                      >
                        {startingRefine ? (
                          <>
                            <Loader2 className="mr-1.5 size-4 animate-spin" />
                            {t("refine.starting")}
                          </>
                        ) : (
                          <>
                            <Sparkles className="mr-1.5 size-4" />
                            {t("refine.startButton")}
                          </>
                        )}
                      </Button>
                    </div>
                  </div>
                ) : currentWork ? (
                  /* -------------------- REFINE TASK STATUS & DIFF -------------------- */
                  <div className="space-y-4">
                    {/* Status & progress card */}
                    <section
                      aria-live="polite"
                      className="space-y-3 rounded-xl border p-3.5"
                    >
                      <div className="flex flex-wrap items-start justify-between gap-2">
                        <div className="flex flex-wrap items-center gap-2">
                          <Badge variant={statusBadgeVariant(currentWork.status)}>
                            {isDistillRefineActive(currentWork.status) && (
                              <Loader2 className="mr-1 size-3 animate-spin" />
                            )}
                            {t(`refine.status.${currentWork.status}` as never) as string}
                          </Badge>
                          <Badge variant="outline" className="text-xs font-normal">
                            {currentWork.mode === "full"
                              ? t("refine.modeFull")
                              : t("refine.modeSuspects")}
                          </Badge>
                          <Badge variant="outline" className="text-xs font-normal">
                            {currentWork.scope === "selected"
                              ? t("refine.scopeSelected")
                              : t("refine.scopeAll")}
                          </Badge>
                          {currentWork.restoredOriginal && (
                            <Badge
                              variant="secondary"
                              className="border-emerald-500/40 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300"
                            >
                              <CheckCircle2 className="mr-1 size-3" />
                              {t("refine.restore.restoredBadge")}
                            </Badge>
                          )}
                        </div>

                        <div className="text-xs text-muted-foreground">
                          {describeModelSelection(
                            currentWork.modelSelection,
                            settings,
                            t("refine.modelUnavailable"),
                          )}
                          {currentWork.transport && (
                            <>
                              {" · "}
                              {t(`refine.transport.${currentWork.transport}` as never) as string}
                            </>
                          )}
                        </div>
                      </div>

                      {/* Progress bar */}
                      <div className="space-y-1.5">
                        <Progress
                          value={batchSummary.percent}
                          aria-label={t("refine.progress.batches", {
                            done: batchSummary.done,
                            total: batchSummary.total,
                          })}
                        />
                        <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-muted-foreground tabular-nums">
                          <span>
                            {t("refine.progress.batches", {
                              done: batchSummary.done,
                              total: batchSummary.total,
                            })}
                          </span>
                          <span>
                            {t("refine.progress.scanned", {
                              scanned: formatCharCount(currentWork.scannedChars, isZh),
                              total: formatCharCount(currentWork.totalChars, isZh),
                            })}
                          </span>
                        </div>
                      </div>

                      {/* Usage summary */}
                      {currentWork.usage &&
                        (currentWork.usage.totalTokens != null ||
                          currentWork.usage.promptTokens != null ||
                          currentWork.usage.state !== "zero") && (
                          <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground tabular-nums">
                            {currentWork.usage.state === "unknown" ? (
                              <span>{t("refine.progress.usageUnknown")}</span>
                            ) : (
                              <>
                                <span>
                                  {t("refine.progress.usage", {
                                    total: formatNumber(currentWork.usage.totalTokens ?? 0, isZh),
                                    prompt: formatNumber(currentWork.usage.promptTokens ?? 0, isZh),
                                    completion: formatNumber(
                                      currentWork.usage.completionTokens ?? 0,
                                      isZh,
                                    ),
                                  })}
                                </span>
                                {(currentWork.usage.cachedTokens ?? 0) > 0 && (
                                  <span>
                                    ({t("refine.progress.usageCached", {
                                      cached: formatNumber(
                                        currentWork.usage.cachedTokens ?? 0,
                                        isZh,
                                      ),
                                    })})
                                  </span>
                                )}
                                {currentWork.usage.state === "partial" && (
                                  <Badge variant="outline" className="text-[10px]">
                                    {t("refine.progress.usagePartial")}
                                  </Badge>
                                )}
                              </>
                            )}
                          </div>
                        )}

                      {/* AGY notices */}
                      {hasDistillAgyNotices(currentWork.notices) && (
                        <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 p-2.5 text-xs text-amber-950 dark:text-amber-200">
                          <div className="font-medium">{t("refine.agyNotice.title")}</div>
                          <ul className="mt-1 list-disc space-y-0.5 pl-4">
                            {currentWork.notices.compacted && (
                              <li>{t("refine.agyNotice.compacted")}</li>
                            )}
                            {(currentWork.notices.currentSummary ||
                              currentWork.notices.historySummary) && (
                              <li>{t("refine.agyNotice.summary")}</li>
                            )}
                            {currentWork.notices.budgetError && (
                              <li>{t("refine.agyNotice.budget")}</li>
                            )}
                            {currentWork.notices.noAnswerRequest && (
                              <li>{t("refine.agyNotice.noAnswer")}</li>
                            )}
                          </ul>
                        </div>
                      )}

                      {/* Work error banner */}
                      {currentWork.errorCode &&
                        currentWork.errorCode !== "paused_by_user" &&
                        currentWork.errorCode !== "stopped_by_user" && (
                          <div
                            role="alert"
                            className="flex items-start gap-2 rounded-lg border border-destructive/40 bg-destructive/10 p-2.5 text-xs text-destructive"
                          >
                            <XCircle className="mt-0.5 size-4 shrink-0" />
                            <span>
                              {formatRefineError(
                                t,
                                tDistill,
                                currentWork.errorCode,
                                currentWork.errorHttpStatus,
                                "refine.errors.generic",
                                isZh,
                              )}
                            </span>
                          </div>
                        )}

                      {/* Unconfirmed batch warning */}
                      {(currentWork.hasUnconfirmedBatch ||
                        currentWork.status === "needs_verification") && (
                        <div
                          role="alert"
                          className="space-y-1.5 rounded-lg border border-amber-500/50 bg-amber-500/10 p-3 text-xs text-amber-950 dark:text-amber-200"
                        >
                          <div className="flex items-center gap-1.5 font-medium">
                            <AlertTriangle className="size-4 shrink-0" />
                            <span>{t("refine.controls.unconfirmedTitle")}</span>
                          </div>
                          <p className="leading-relaxed">{t("refine.controls.unconfirmedDesc")}</p>
                        </div>
                      )}

                      {/* Action buttons (pause/stop/resume/non-stream/switch model/restore) */}
                      <div className="flex flex-wrap items-center gap-2 pt-1">
                        {isDistillRefineActive(currentWork.status) ? (
                          <>
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              disabled={
                                controlBusy !== null ||
                                currentWork.pauseRequested ||
                                currentWork.stopRequested ||
                                currentWork.status === "pausing" ||
                                currentWork.status === "stopping"
                              }
                              onClick={() => void handlePauseRefine()}
                            >
                              {controlBusy === "pause" || currentWork.status === "pausing" ? (
                                <Loader2 className="mr-1.5 size-3.5 animate-spin" />
                              ) : (
                                <Pause className="mr-1.5 size-3.5" />
                              )}
                              {currentWork.pauseRequested || currentWork.status === "pausing"
                                ? t("refine.controls.pausing")
                                : t("refine.controls.pause")}
                            </Button>
                            <Button
                              type="button"
                              variant="destructive"
                              size="sm"
                              disabled={
                                controlBusy !== null ||
                                currentWork.stopRequested ||
                                currentWork.status === "stopping"
                              }
                              onClick={() => void handleStopRefine()}
                            >
                              {controlBusy === "stop" || currentWork.status === "stopping" ? (
                                <Loader2 className="mr-1.5 size-3.5 animate-spin" />
                              ) : (
                                <Square className="mr-1.5 size-3.5" />
                              )}
                              {currentWork.stopRequested || currentWork.status === "stopping"
                                ? t("refine.controls.stopping")
                                : t("refine.controls.stop")}
                            </Button>
                          </>
                        ) : (
                          <>
                            {canResumeRefineWork(currentWork.status) && (
                              <>
                                <Button
                                  type="button"
                                  size="sm"
                                  disabled={controlBusy !== null || !material.textAvailable}
                                  onClick={() => handleRequestResume()}
                                >
                                  {controlBusy === "resume" ? (
                                    <Loader2 className="mr-1.5 size-3.5 animate-spin" />
                                  ) : (
                                    <Play className="mr-1.5 size-3.5" />
                                  )}
                                  {currentWork.hasUnconfirmedBatch
                                    ? t("refine.controls.resendUnconfirmed")
                                    : controlBusy === "resume"
                                      ? t("refine.controls.resuming")
                                      : t("refine.controls.resume")}
                                </Button>

                                {canRetryNonStreamNow && (
                                  <Button
                                    type="button"
                                    variant="outline"
                                    size="sm"
                                    disabled={controlBusy !== null || !material.textAvailable}
                                    onClick={() => handleRequestResume({ streamOverride: false })}
                                  >
                                    {controlBusy === "non_stream" ? (
                                      <Loader2 className="mr-1.5 size-3.5 animate-spin" />
                                    ) : (
                                      <RefreshCw className="mr-1.5 size-3.5" />
                                    )}
                                    {t("refine.controls.retryNonStream")}
                                  </Button>
                                )}

                                <Button
                                  type="button"
                                  variant="outline"
                                  size="sm"
                                  onClick={() => setResumeModelPickerOpen((prev) => !prev)}
                                >
                                  {resumeModelPickerOpen
                                    ? t("refine.controls.hideChangeModel")
                                    : t("refine.controls.changeModel")}
                                </Button>
                              </>
                            )}

                            {currentWork.canRestoreOriginal && (
                              <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                disabled={controlBusy !== null || busyItemId !== null}
                                onClick={() =>
                                  void executeRestoreOriginal({
                                    workId: currentWork.id,
                                    baseRevision: material.revision,
                                    expectedSeq: currentWork.seq,
                                    forceOverwrite: false,
                                  })
                                }
                              >
                                {controlBusy === "restore" ? (
                                  <Loader2 className="mr-1.5 size-3.5 animate-spin" />
                                ) : (
                                  <RotateCcw className="mr-1.5 size-3.5" />
                                )}
                                {controlBusy === "restore"
                                  ? t("refine.restore.restoring")
                                  : t("refine.restore.button")}
                              </Button>
                            )}
                          </>
                        )}
                      </div>

                      {/* In-place model switcher for resumable / model-failed tasks */}
                      {canResumeRefineWork(currentWork.status) && resumeModelPickerOpen && (
                        <div className="space-y-2.5 rounded-lg border bg-muted/30 p-3">
                          <p className="text-xs text-muted-foreground">
                            {t("refine.controls.changeModelHint")}
                          </p>
                          <ModelField
                            label={t("refine.modelLabel")}
                            choice={resumeModelChoice}
                            inherited={currentWorkModelChoice}
                            follow={describeModelSelection(
                              currentWork.modelSelection,
                              settings,
                              t("refine.modelDefaultFallback"),
                            )}
                            allow={(model) => !isSiwcModel(settings, model)}
                            onChange={(choice) => {
                              setResumeModelOverride(
                                buildModelSelection(
                                  settings,
                                  choice,
                                  resumeModelOverride?.streamOverride,
                                ),
                              );
                            }}
                          />
                          {isCliModel(
                            settings,
                            resumeModelChoice.modelId ?? currentWorkModelChoice.modelId,
                          ) && (
                            <CliParameters
                              choice={
                                resumeModelChoice.modelId
                                  ? resumeModelChoice
                                  : currentWorkModelChoice
                              }
                              onChange={(choice) => {
                                setResumeModelOverride(buildModelSelection(settings, choice, null));
                              }}
                            />
                          )}
                          <div className="flex justify-end">
                            <Button
                              type="button"
                              size="sm"
                              disabled={
                                controlBusy !== null ||
                                !material.textAvailable ||
                                !resumeModelOverride?.modelId
                              }
                              onClick={() =>
                                handleRequestResume({ modelOverride: resumeModelOverride })
                              }
                            >
                              <Play className="mr-1.5 size-3.5" />
                              {t("refine.controls.applyModelResume")}
                            </Button>
                          </div>
                        </div>
                      )}

                      {/* Collapsible batches breakdown */}
                      {currentWork.batches.length > 0 && (
                        <div className="border-t pt-2">
                          <button
                            type="button"
                            aria-expanded={batchesExpanded}
                            onClick={() => setBatchesExpanded((prev) => !prev)}
                            className="flex w-full items-center justify-between text-xs font-medium text-muted-foreground hover:text-foreground"
                          >
                            <span>
                              {batchesExpanded
                                ? t("refine.progress.hideBatches")
                                : t("refine.progress.showBatches", {
                                    count: currentWork.batches.length,
                                  })}
                            </span>
                            {batchesExpanded ? (
                              <ChevronUp className="size-3.5" />
                            ) : (
                              <ChevronDown className="size-3.5" />
                            )}
                          </button>

                          {batchesExpanded && (
                            <div className="mt-2 max-h-56 space-y-1.5 overflow-y-auto pr-1">
                              {currentWork.batches.map((batch: DistillRefineBatch) => (
                                <div
                                  key={batch.id}
                                  className="rounded-lg border bg-background px-2.5 py-2 text-xs"
                                >
                                  <div className="flex flex-wrap items-center justify-between gap-2">
                                    <span className="min-w-0 truncate font-medium">
                                      #{batch.orderIndex + 1}{" "}
                                      {batch.firstTitle === batch.lastTitle
                                        ? batch.firstTitle || t("refine.items.untitledSection")
                                        : `${batch.firstTitle || t("refine.items.untitledSection")} – ${batch.lastTitle || t("refine.items.untitledSection")}`}
                                    </span>
                                    <span
                                      className={cn(
                                        "inline-flex shrink-0 items-center rounded border px-1.5 py-0.5 text-[11px]",
                                        batchBadgeClass(batch.status),
                                      )}
                                    >
                                      {
                                        t(`refine.batchStatus.${batch.status}` as never) as string
                                      }
                                    </span>
                                  </div>
                                  <div className="mt-1 flex flex-wrap items-center gap-x-2.5 gap-y-0.5 text-[11px] text-muted-foreground">
                                    <span>
                                      {t("refine.progress.batchItemSummary", {
                                        segments: batch.segmentCount,
                                        chars: formatCharCount(batch.charLength, isZh),
                                      })}
                                    </span>
                                    {batch.itemCount > 0 && (
                                      <span>
                                        {t("refine.progress.batchSuggestions", {
                                          count: batch.itemCount,
                                        })}
                                      </span>
                                    )}
                                    {batch.rejectedCount > 0 && (
                                      <span>
                                        {t("refine.progress.batchRejected", {
                                          count: batch.rejectedCount,
                                        })}
                                      </span>
                                    )}
                                    {batch.inputReceiptStatus === "unverified" && (
                                      <span className="text-amber-700 dark:text-amber-300">
                                        {t("refine.progress.receiptUnverified")}
                                      </span>
                                    )}
                                    {batch.inputReceiptStatus === "partial" && (
                                      <span className="text-amber-700 dark:text-amber-300">
                                        {t("refine.progress.receiptPartial")}
                                      </span>
                                    )}
                                    {batch.inputReceiptStatus === "zero" && (
                                      <span className="text-destructive">
                                        {t("refine.progress.receiptZero")}
                                      </span>
                                    )}
                                  </div>
                                  {batch.errorCode && (
                                    <div className="mt-1 text-[11px] text-destructive">
                                      {formatRefineError(
                                        t,
                                        tDistill,
                                        batch.errorCode,
                                        batch.errorHttpStatus,
                                        "refine.errors.generic",
                                        isZh,
                                      )}
                                    </div>
                                  )}
                                </div>
                              ))}
                            </div>
                          )}
                        </div>
                      )}
                    </section>

                    {/* Safety-filtered rejected items breakdown */}
                    {currentWork.rejectedCount > 0 && (
                      <section className="rounded-xl border bg-muted/20 px-3.5 py-2.5 text-xs">
                        <button
                          type="button"
                          aria-expanded={rejectedExpanded}
                          onClick={() => setRejectedExpanded((prev) => !prev)}
                          className="flex w-full items-center justify-between gap-2 font-medium text-muted-foreground hover:text-foreground"
                        >
                          <span className="flex items-center gap-1.5">
                            <ShieldAlert className="size-3.5 shrink-0" />
                            {t("refine.rejected.toggle", { count: currentWork.rejectedCount })}
                          </span>
                          {rejectedExpanded ? (
                            <ChevronUp className="size-3.5" />
                          ) : (
                            <ChevronDown className="size-3.5" />
                          )}
                        </button>
                        {rejectedExpanded && (
                          <div className="mt-2 space-y-2">
                            <p className="leading-relaxed text-muted-foreground">
                              {t("refine.rejected.desc")}
                            </p>
                            <div className="flex flex-wrap gap-1.5">
                              {Object.entries(currentWork.rejectedReasonCounts ?? {})
                                .filter(([, count]) => count > 0)
                                .map(([reason, count]) => (
                                  <Badge
                                    key={reason}
                                    variant="outline"
                                    className="text-[11px] font-normal"
                                  >
                                    {
                                      t(`refine.rejected.reasons.${reason}` as never, {
                                        defaultValue: reason,
                                      }) as string
                                    }
                                    {" · "}
                                    {count}
                                  </Badge>
                                ))}
                            </div>
                          </div>
                        )}
                      </section>
                    )}

                    {/* Diff items section */}
                    <section className="space-y-3">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <h3 className="text-sm font-medium">
                          {t("refine.items.title")} ({currentWork.totalItemCount})
                        </h3>
                        <label className="flex cursor-pointer items-center gap-1.5 text-xs text-muted-foreground">
                          <Checkbox
                            checked={showWhitespace}
                            onCheckedChange={(v) => setShowWhitespace(v === true)}
                          />
                          <span>{t("refine.items.whitespaceToggle")}</span>
                        </label>
                      </div>

                      {/* Filter pills */}
                      {currentWork.totalItemCount > 0 && (
                        <div className="flex flex-wrap items-center gap-1.5">
                          {(
                            [
                              {
                                id: "all",
                                label: t("refine.items.filterAll", {
                                  count: currentWork.totalItemCount,
                                }),
                              },
                              {
                                id: "pending",
                                label: t("refine.items.filterPending", {
                                  count: currentWork.pendingItemCount,
                                }),
                              },
                              {
                                id: "accepted",
                                label: t("refine.items.filterAccepted", {
                                  count: currentWork.acceptedItemCount,
                                }),
                              },
                              {
                                id: "ignored",
                                label: t("refine.items.filterIgnored", {
                                  count: currentWork.ignoredItemCount,
                                }),
                              },
                              ...(currentWork.markOnlyItemCount > 0
                                ? [
                                    {
                                      id: "mark_only" as const,
                                      label: t("refine.items.filterMarkOnly", {
                                        count: currentWork.markOnlyItemCount,
                                      }),
                                    },
                                  ]
                                : []),
                            ] as const
                          ).map((pill) => (
                            <Button
                              key={pill.id}
                              type="button"
                              size="sm"
                              variant={itemFilter === pill.id ? "default" : "outline"}
                              aria-pressed={itemFilter === pill.id}
                              className="h-7 px-2.5 text-xs"
                              onClick={() => setItemFilter(pill.id)}
                            >
                              {pill.label}
                            </Button>
                          ))}
                        </div>
                      )}

                      {/* Bulk actions bar */}
                      {canApplyCurrentItems && currentWork.pendingItemCount > 0 && (
                        <div className="space-y-1.5 rounded-xl border bg-muted/25 p-3">
                          <div className="flex flex-wrap items-center gap-2">
                            <Button
                              type="button"
                              size="sm"
                              disabled={controlBusy !== null || busyItemId !== null || loadingItems}
                              onClick={() => void handleBulkDecision("accepted")}
                            >
                              {controlBusy === "bulk" ? (
                                <Loader2 className="mr-1.5 size-3.5 animate-spin" />
                              ) : (
                                <CheckCheck className="mr-1.5 size-3.5" />
                              )}
                              {t("refine.items.acceptAllPending", {
                                count: currentWork.pendingItemCount,
                              })}
                            </Button>
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              disabled={controlBusy !== null || busyItemId !== null || loadingItems}
                              onClick={() => void handleBulkDecision("ignored")}
                            >
                              <X className="mr-1.5 size-3.5" />
                              {t("refine.items.ignoreAllPending", {
                                count: currentWork.pendingItemCount,
                              })}
                            </Button>
                          </div>
                          {pendingBreakdown.markOnly > 0 && (
                            <p className="text-[11px] text-muted-foreground">
                              {t("refine.items.bulkHintEditable", {
                                editable: pendingBreakdown.editable,
                                markOnly: pendingBreakdown.markOnly,
                              })}
                            </p>
                          )}
                        </div>
                      )}

                      {/* On-demand active load hint or loading spinner */}
                      {isDistillRefineActive(currentWork.status) &&
                      currentWork.totalItemCount > currentWork.items.length ? (
                        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-dashed p-3 text-xs text-muted-foreground">
                          <span>{t("refine.items.activeHint")}</span>
                          <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            disabled={loadingItems}
                            onClick={() => void fetchFullWorkItems(currentWork.id)}
                          >
                            {loadingItems && <Loader2 className="mr-1.5 size-3.5 animate-spin" />}
                            {t("refine.items.loadNow")}
                          </Button>
                        </div>
                      ) : loadingItems && currentWork.items.length === 0 ? (
                        <div className="flex items-center gap-2 py-4 text-xs text-muted-foreground">
                          <Loader2 className="size-4 animate-spin" />
                          <span>{t("refine.items.loading")}</span>
                        </div>
                      ) : currentWork.totalItemCount === 0 ? (
                        <div className="rounded-xl border border-dashed p-5 text-center text-xs text-muted-foreground">
                          {currentWork.status === "completed"
                            ? t("refine.items.emptyCompleted")
                            : t("refine.items.emptyPending")}
                        </div>
                      ) : filteredItems.length === 0 ? (
                        <div className="rounded-xl border border-dashed p-4 text-center text-xs text-muted-foreground">
                          {t("refine.items.emptyFiltered")}
                        </div>
                      ) : (
                        <div className="space-y-2.5">
                          {filteredItems.map((item) => {
                            const isMarkOnly = item.markOnly || item.category === "garbled_mark";
                            const itemBusy = busyItemId === item.id || controlBusy !== null;
                            const revealWs =
                              showWhitespace || item.category === "whitespace_line_wrap";
                            const originalText = revealWs
                              ? visualizeWhitespace(item.original)
                              : item.original;
                            const replacementRaw = item.replacement ?? "";
                            const replacementText = revealWs
                              ? visualizeWhitespace(replacementRaw)
                              : replacementRaw;

                            return (
                              <article
                                key={item.id}
                                className={cn(
                                  "space-y-2.5 rounded-xl border p-3 transition-colors",
                                  item.decision === "accepted" &&
                                    "border-emerald-500/40 bg-emerald-500/[0.03]",
                                  item.decision === "ignored" && "opacity-75 bg-muted/20",
                                )}
                              >
                                {/* Item top meta */}
                                <div className="flex flex-wrap items-center justify-between gap-2">
                                  <div className="flex flex-wrap items-center gap-1.5">
                                    <span
                                      className={cn(
                                        "inline-flex items-center rounded border px-1.5 py-0.5 text-[11px] font-medium",
                                        categoryBadgeClass(item.category),
                                      )}
                                    >
                                      {
                                        t(
                                          `refine.categories.${item.category}` as never,
                                        ) as string
                                      }
                                    </span>
                                    {isMarkOnly && (
                                      <Badge
                                        variant="outline"
                                        className="border-amber-500/50 text-[11px] text-amber-800 dark:text-amber-300"
                                      >
                                        {t("refine.items.markOnlyBadge")}
                                      </Badge>
                                    )}
                                    <Badge
                                      variant={
                                        item.decision === "accepted"
                                          ? "default"
                                          : item.decision === "ignored"
                                            ? "secondary"
                                            : "outline"
                                      }
                                      className="text-[11px]"
                                    >
                                      {item.decision === "accepted" && isMarkOnly
                                        ? t("refine.decisions.reviewed")
                                        : (t(
                                            `refine.decisions.${item.decision}` as never,
                                          ) as string)}
                                    </Badge>
                                  </div>

                                  <div className="flex items-center gap-1.5 text-[11px] text-muted-foreground">
                                    <span className="max-w-[220px] truncate">
                                      {t("refine.items.sectionPrefix")}
                                      {item.sectionTitle || t("refine.items.untitledSection")}
                                    </span>
                                    <Button
                                      type="button"
                                      variant="ghost"
                                      size="icon"
                                      className="size-6"
                                      aria-label={t("refine.items.copySnippet")}
                                      onClick={() => void handleCopyItemSnippet(item.original)}
                                    >
                                      <Copy className="size-3" />
                                    </Button>
                                  </div>
                                </div>

                                {/* Diff or Mark-only preview */}
                                {isMarkOnly ? (
                                  <div className="space-y-1.5">
                                    <div className="rounded-lg border border-amber-500/30 bg-amber-500/5 p-2.5 font-mono text-xs leading-relaxed whitespace-pre-wrap break-all">
                                      <span className="text-muted-foreground">
                                        {item.beforeContext}
                                      </span>
                                      <mark className="rounded-xs bg-amber-300/80 px-0.5 text-foreground dark:bg-amber-500/45">
                                        {item.original}
                                      </mark>
                                      <span className="text-muted-foreground">
                                        {item.afterContext}
                                      </span>
                                    </div>
                                    <p className="text-[11px] text-amber-800 dark:text-amber-300">
                                      {t("refine.items.markOnlyNotice")}
                                    </p>
                                  </div>
                                ) : (
                                  <div className="grid gap-2 sm:grid-cols-2">
                                    <div className="space-y-1 rounded-lg border bg-destructive/[0.03] p-2.5">
                                      <div className="text-[11px] font-medium text-muted-foreground">
                                        {t("refine.items.beforeLabel")}
                                      </div>
                                      <div className="font-mono text-xs leading-relaxed whitespace-pre-wrap break-all">
                                        <span className="text-muted-foreground">
                                          {item.beforeContext}
                                        </span>
                                        <span className="rounded-xs bg-destructive/15 px-0.5 text-destructive line-through decoration-destructive/70">
                                          {originalText}
                                        </span>
                                        <span className="text-muted-foreground">
                                          {item.afterContext}
                                        </span>
                                      </div>
                                    </div>
                                    <div className="space-y-1 rounded-lg border bg-emerald-500/[0.03] p-2.5">
                                      <div className="text-[11px] font-medium text-muted-foreground">
                                        {t("refine.items.afterLabel")}
                                      </div>
                                      <div className="font-mono text-xs leading-relaxed whitespace-pre-wrap break-all">
                                        <span className="text-muted-foreground">
                                          {item.beforeContext}
                                        </span>
                                        {replacementRaw.length === 0 ? (
                                          <span className="mx-0.5 inline-block rounded bg-emerald-500/15 px-1 text-[11px] text-emerald-700 dark:text-emerald-300">
                                            {t("refine.items.deletedNoise")}
                                          </span>
                                        ) : (
                                          <span className="rounded-xs bg-emerald-500/20 px-0.5 text-emerald-800 dark:text-emerald-200">
                                            {replacementText}
                                          </span>
                                        )}
                                        <span className="text-muted-foreground">
                                          {item.afterContext}
                                        </span>
                                      </div>
                                    </div>
                                  </div>
                                )}

                                {item.reason && (
                                  <p className="text-xs text-muted-foreground">
                                    {t("refine.items.reasonPrefix")}
                                    {item.reason}
                                  </p>
                                )}

                                {/* Per-item actions */}
                                {canApplyCurrentItems && (
                                  <div className="flex flex-wrap items-center gap-2 pt-0.5">
                                    {item.decision !== "accepted" ? (
                                      <Button
                                        type="button"
                                        size="sm"
                                        variant={isMarkOnly ? "secondary" : "default"}
                                        className="h-7 px-2.5 text-xs"
                                        disabled={itemBusy}
                                        onClick={() => void handleItemDecision(item, "accepted")}
                                      >
                                        {busyItemId === item.id ? (
                                          <Loader2 className="mr-1 size-3 animate-spin" />
                                        ) : (
                                          <Check className="mr-1 size-3" />
                                        )}
                                        {isMarkOnly
                                          ? t("refine.items.markReviewed")
                                          : t("refine.items.accept")}
                                      </Button>
                                    ) : (
                                      <Button
                                        type="button"
                                        size="sm"
                                        variant="outline"
                                        className="h-7 px-2.5 text-xs"
                                        disabled={itemBusy}
                                        onClick={() => void handleItemDecision(item, "pending")}
                                      >
                                        {busyItemId === item.id ? (
                                          <Loader2 className="mr-1 size-3 animate-spin" />
                                        ) : (
                                          <Undo2 className="mr-1 size-3" />
                                        )}
                                        {isMarkOnly
                                          ? t("refine.items.unmarkReviewed")
                                          : t("refine.items.undoAccept")}
                                      </Button>
                                    )}

                                    {item.decision !== "ignored" ? (
                                      <Button
                                        type="button"
                                        size="sm"
                                        variant="outline"
                                        className="h-7 px-2.5 text-xs"
                                        disabled={itemBusy}
                                        onClick={() => void handleItemDecision(item, "ignored")}
                                      >
                                        <X className="mr-1 size-3" />
                                        {t("refine.items.ignore")}
                                      </Button>
                                    ) : (
                                      <Button
                                        type="button"
                                        size="sm"
                                        variant="ghost"
                                        className="h-7 px-2.5 text-xs"
                                        disabled={itemBusy}
                                        onClick={() => void handleItemDecision(item, "pending")}
                                      >
                                        <Undo2 className="mr-1 size-3" />
                                        {t("refine.items.undoIgnore")}
                                      </Button>
                                    )}
                                  </div>
                                )}
                              </article>
                            );
                          })}
                        </div>
                      )}
                    </section>
                  </div>
                ) : (
                  <div className="flex items-center justify-center py-10 text-xs text-muted-foreground">
                    <Loader2 className="mr-2 size-4 animate-spin" />
                    <span>{t("refine.estimate.loading")}</span>
                  </div>
                )}
              </div>
            )}
          </div>
        </DialogContent>
      </Dialog>
    </>
  );
}
