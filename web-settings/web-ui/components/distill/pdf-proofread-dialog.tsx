import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  CheckCircle2,
  ChevronLeft,
  ChevronRight,
  Copy,
  Download,
  Eye,
  EyeOff,
  FileScan,
  FileWarning,
  Loader2,
  Pause,
  Play,
  RefreshCw,
  RotateCcw,
  Save,
  ShieldCheck,
  SkipForward,
  Smartphone,
  Square,
  Upload,
  XCircle,
  ZoomIn,
  ZoomOut,
} from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import i18n from "~/i18n";
import zhCN from "@overlay/locales/zh-CN/distill-pdf.json";
import enUS from "@overlay/locales/en-US/distill-pdf.json";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Progress } from "~/components/ui/progress";
import { Textarea } from "~/components/ui/textarea";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import api, { WEB_SESSION_CHANGED_EVENT } from "~/services/api";
import {
  DistillSegmented,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import {
  createDistillOperationId,
  distillApi,
  distillPdfPageImageUrl,
  extractDistillErrorInfo,
  extractDistillPdfError,
  isDistillPdfRunActive,
} from "@overlay/lib/distill";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import type {
  DistillMaterial,
  DistillMaterialPage,
  DistillMaterialPageStatus,
  DistillPdfLineBox,
  DistillPdfOcrModelStatus,
  DistillPdfPageDetail,
  DistillPdfPageSummary,
  DistillPdfState,
} from "@overlay/lib/distill-types";
import type { DistillPdfProofreadDialogProps } from "./distill-extension-contracts";
import { formatCharCount } from "./book-contents-dialog";

if (!i18n.hasResourceBundle("zh-CN", "distillPdf")) {
  i18n.addResourceBundle("zh-CN", "distillPdf", zhCN, true, true);
}
if (!i18n.hasResourceBundle("en-US", "distillPdf")) {
  i18n.addResourceBundle("en-US", "distillPdf", enUS, true, true);
}

const POLL_BASE_MS = 1_500;
const POLL_MAX_BACKOFF_MS = 8_000;
const IMAGE_MAX_WIDTH = 1080;
const IMAGE_MAX_HEIGHT = 1600;
const IMAGE_QUALITY = 82;
const ZOOM_STEPS = [100, 125, 150, 175, 200] as const;

type PageFilter = "all" | "pending" | "low_confidence" | "corrected" | "failed";
type MobilePaneMode = "split" | "image" | "text";

type PendingNavigation =
  | { kind: "page"; pageNumber: number }
  | { kind: "close" }
  | null;

interface ProofreadConflictState {
  errorCode: string;
  currentMaterial: DistillMaterial | null;
  currentPage: DistillMaterialPage | null;
  latestMaterialRevision: number;
  latestPageRevision: number | null;
  pendingStatus: "corrected" | "skipped";
}

interface PendingProofreadReceipt {
  operationId: string;
  pageNumber: number;
  text: string;
  status: "corrected" | "skipped";
  baseRevision: number;
  basePageRevision: number | null;
}

interface LowConfidenceEntry {
  lineIndex: number;
  confidence: number | null;
  boxes: DistillPdfLineBox[];
}

const KNOWN_PDF_ERROR_CODES = new Set([
  "material_not_found",
  "not_pdf_material",
  "page_not_found",
  "original_missing",
  "original_invalid",
  "pdf_encrypted",
  "pdf_damaged",
  "ocr_model_not_installed",
  "ocr_model_downloading",
  "ocr_already_running",
  "ocr_not_running",
  "material_conflict",
  "page_conflict",
  "protected_by_manual_correction",
  "text_unavailable",
  "invalid_status",
  "page_render_failed",
  "ocr_failed",
]);

function isDocumentVisible(): boolean {
  return typeof document === "undefined" || document.visibilityState === "visible";
}

function isBrowserOnline(): boolean {
  return typeof navigator === "undefined" || navigator.onLine !== false;
}

function clamp01(value: number): number {
  if (!Number.isFinite(value)) return 0;
  return Math.max(0, Math.min(1, value));
}

function countLines(text: string): number {
  if (!text) return 0;
  return text.split("\n").length;
}

function formatByteSize(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return "0 B";
  const mb = 1024 * 1024;
  if (bytes >= mb) {
    return `${(bytes / mb).toFixed(1)} MB`;
  }
  const kb = 1024;
  if (bytes >= kb) {
    return `${Math.round(bytes / kb)} KB`;
  }
  return `${Math.round(bytes)} B`;
}

function resolvePdfErrorMessage(
  t: TFunction<"distillPdf">,
  errorCode: string | null | undefined,
  httpStatus?: number | null,
): string {
  const normalized = (errorCode ?? "").trim().toLowerCase();
  const base = KNOWN_PDF_ERROR_CODES.has(normalized)
    ? t(`errors.${normalized}`)
    : t("errors.generic");

  const meta: string[] = [];
  if (normalized) meta.push(normalized);
  if (typeof httpStatus === "number" && httpStatus > 0) meta.push(`HTTP ${httpStatus}`);
  if (meta.length === 0) return base;
  return t("errors.withCode", { message: base, code: meta.join(" · ") });
}

function formatPdfApiError(t: TFunction<"distillPdf">, error: unknown): string {
  const pdfInfo = extractDistillPdfError(error);
  if (pdfInfo && (pdfInfo.errorCode || pdfInfo.httpStatus)) {
    return resolvePdfErrorMessage(t, pdfInfo.errorCode, pdfInfo.httpStatus);
  }
  const genericInfo = extractDistillErrorInfo(error);
  return resolvePdfErrorMessage(t, genericInfo.errorCode, genericInfo.httpStatus);
}

function resolveModelErrorMessage(
  t: TFunction<"distillPdf">,
  reason: string | null | undefined,
): string {
  switch ((reason ?? "").trim().toLowerCase()) {
    case "network":
      return t("model.errorNetwork");
    case "checksum_mismatch":
      return t("model.errorChecksum");
    case "storage":
      return t("model.errorStorage");
    case "cancelled":
      return t("model.errorCancelled");
    default:
      return t("model.errorUnknown");
  }
}

function pageStatusLabel(
  t: TFunction<"distillPdf">,
  status: DistillMaterialPageStatus | string,
): string {
  switch (status) {
    case "pending":
      return t("pages.status.pending");
    case "recognizing":
      return t("pages.status.recognizing");
    case "recognized":
      return t("pages.status.recognized");
    case "corrected":
      return t("pages.status.corrected");
    case "failed":
      return t("pages.status.failed");
    case "skipped":
      return t("pages.status.skipped");
    default:
      return t("pages.status.pending");
  }
}

function pageStatusBadgeClass(status: DistillMaterialPageStatus | string): string {
  switch (status) {
    case "recognizing":
      return "border-primary/40 bg-primary/10 text-primary";
    case "recognized":
      return "border-sky-500/40 bg-sky-500/10 text-sky-700 dark:text-sky-300";
    case "corrected":
      return "border-emerald-500/40 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300";
    case "failed":
      return "border-destructive/40 bg-destructive/10 text-destructive";
    case "skipped":
      return "border-border bg-muted/60 text-muted-foreground";
    default:
      return "border-amber-500/40 bg-amber-500/10 text-amber-800 dark:text-amber-200";
  }
}

function pickInitialPageNumber(
  pages: readonly DistillPdfPageSummary[],
  preferredPage: number | null | undefined,
  currentRunPage: number | null | undefined,
): number | null {
  if (pages.length === 0) return null;
  if (preferredPage != null && pages.some((p) => p.pageNumber === preferredPage)) {
    return preferredPage;
  }
  if (currentRunPage != null && pages.some((p) => p.pageNumber === currentRunPage)) {
    return currentRunPage;
  }
  const failed = pages.find((p) => p.status === "failed");
  if (failed) return failed.pageNumber;
  const lowConf = pages.find((p) => p.lowConfidenceCount > 0);
  if (lowConf) return lowConf.pageNumber;
  const pending = pages.find((p) => p.status === "pending" || p.status === "recognizing");
  if (pending) return pending.pageNumber;
  return pages[0].pageNumber;
}

function findLineOffsetRange(
  text: string,
  lineIndex: number,
): { start: number; end: number; clampedLine: number } {
  if (!text) return { start: 0, end: 0, clampedLine: 0 };
  const lines = text.split("\n");
  const clampedLine = Math.max(0, Math.min(lines.length - 1, lineIndex));
  let start = 0;
  for (let i = 0; i < clampedLine; i += 1) {
    start += lines[i].length + 1;
  }
  const end = start + lines[clampedLine].length;
  return { start, end, clampedLine };
}

function buildLowConfidenceEntries(detail: DistillPdfPageDetail | null): LowConfidenceEntry[] {
  if (!detail) return [];
  const boxesByLine = new Map<number, DistillPdfLineBox[]>();
  for (const box of detail.lowConfidenceBoxes) {
    const existing = boxesByLine.get(box.lineIndex);
    if (existing) {
      existing.push(box);
    } else {
      boxesByLine.set(box.lineIndex, [box]);
    }
  }
  const lineSet = new Set<number>(detail.page.lowConfidenceLines);
  for (const lineIdx of boxesByLine.keys()) {
    lineSet.add(lineIdx);
  }
  const sortedLines = Array.from(lineSet)
    .filter((idx) => Number.isInteger(idx) && idx >= 0)
    .sort((a, b) => a - b);

  return sortedLines.map((lineIndex) => {
    const boxes = boxesByLine.get(lineIndex) ?? [];
    const minConfidence =
      boxes.length > 0
        ? boxes.reduce((min, item) => Math.min(min, item.confidence), boxes[0].confidence)
        : null;
    return {
      lineIndex,
      confidence: minConfidence,
      boxes,
    };
  });
}

function isModelBusy(model: DistillPdfOcrModelStatus | null | undefined): boolean {
  return model?.state === "downloading" || model?.state === "verifying";
}

export function DistillPdfProofreadDialog({
  open,
  material,
  initialPage = null,
  onOpenChange,
  onMaterialUpdated,
}: DistillPdfProofreadDialogProps) {
  const { t, i18n: i18nInst } = useTranslation("distillPdf");
  const isZh = i18nInst.language.startsWith("zh");
  const queryClient = useQueryClient();

  const isActive = open && material !== null;
  const materialId = isActive ? material.id : null;

  const [selectedPage, setSelectedPage] = React.useState<number | null>(null);
  const [pageFilter, setPageFilter] = React.useState<PageFilter>("all");
  const [mobilePane, setMobilePane] = React.useState<MobilePaneMode>("split");
  const [zoomPercent, setZoomPercent] = React.useState<number | null>(null);
  const [showBoxes, setShowBoxes] = React.useState(true);
  const [focusedLowConfLine, setFocusedLowConfLine] = React.useState<number | null>(null);

  const [draftText, setDraftText] = React.useState("");
  const [baselineText, setBaselineText] = React.useState("");
  const [baselineLineCount, setBaselineLineCount] = React.useState(0);
  const [baselineMaterialRevision, setBaselineMaterialRevision] = React.useState(0);
  const [baselinePageRevision, setBaselinePageRevision] = React.useState<number | null>(null);
  const [baselinePageNumber, setBaselinePageNumber] = React.useState<number | null>(null);
  const [remotePageChanged, setRemotePageChanged] = React.useState(false);
  const [conflictState, setConflictState] = React.useState<ProofreadConflictState | null>(null);

  const [busyAction, setBusyAction] = React.useState<
    | "model_download"
    | "model_cancel"
    | "start"
    | "pause"
    | "stop"
    | "save"
    | "rebuild"
    | "attach"
    | "refresh"
    | null
  >(null);
  const [reconnecting, setReconnecting] = React.useState(false);

  // Inner confirmation dialogs (Esc closes only the innermost layer).
  const [downloadConfirmOpen, setDownloadConfirmOpen] = React.useState(false);
  const [reOcrConfirmPage, setReOcrConfirmPage] = React.useState<number | null>(null);
  const [skipConfirmOpen, setSkipConfirmOpen] = React.useState(false);
  const [pendingNavigation, setPendingNavigation] = React.useState<PendingNavigation>(null);

  // On-demand original page image state (loaded via authenticated blob fetch).
  const [imageObjectUrl, setImageObjectUrl] = React.useState<string | null>(null);
  const [imageLoading, setImageLoading] = React.useState(false);
  const [imageError, setImageError] = React.useState<string | null>(null);
  const [imageMissingOriginal, setImageMissingOriginal] = React.useState(false);
  const [imageReloadNonce, setImageReloadNonce] = React.useState(0);

  const textareaRef = React.useRef<HTMLTextAreaElement>(null);
  const originalFileInputRef = React.useRef<HTMLInputElement>(null);
  const pendingReceiptRef = React.useRef<PendingProofreadReceipt | null>(null);
  const mountedRef = React.useRef(true);
  const initializedForSessionRef = React.useRef<string | null>(null);
  const lastSyncedMaterialRevisionRef = React.useRef<number>(material?.revision ?? 0);
  const syncingMaterialRevRef = React.useRef<number | null>(null);
  const prevModelStateRef = React.useRef<DistillPdfOcrModelStatus["state"] | null>(null);
  const onMaterialUpdatedRef = React.useRef(onMaterialUpdated);
  onMaterialUpdatedRef.current = onMaterialUpdated;

  React.useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  React.useEffect(() => {
    if (material && material.revision > lastSyncedMaterialRevisionRef.current) {
      lastSyncedMaterialRevisionRef.current = material.revision;
    }
  }, [material]);

  // Reset transient state when dialog closes or target material changes.
  React.useEffect(() => {
    if (!isActive || !materialId) {
      initializedForSessionRef.current = null;
      setDownloadConfirmOpen(false);
      setReOcrConfirmPage(null);
      setSkipConfirmOpen(false);
      setPendingNavigation(null);
      setConflictState(null);
      setRemotePageChanged(false);
      setFocusedLowConfLine(null);
      setReconnecting(false);
      pendingReceiptRef.current = null;
      return;
    }
    lastSyncedMaterialRevisionRef.current = material?.revision ?? 0;
    syncingMaterialRevRef.current = null;
    prevModelStateRef.current = null;
    setSelectedPage(null);
    setPageFilter("all");
    setZoomPercent(null);
    setFocusedLowConfLine(null);
    setDraftText("");
    setBaselineText("");
    setBaselineLineCount(0);
    setBaselineMaterialRevision(material?.revision ?? 0);
    setBaselinePageRevision(null);
    setBaselinePageNumber(null);
    setRemotePageChanged(false);
    setConflictState(null);
    setDownloadConfirmOpen(false);
    setReOcrConfirmPage(null);
    setSkipConfirmOpen(false);
    setPendingNavigation(null);
    setImageMissingOriginal(false);
    pendingReceiptRef.current = null;
  }, [isActive, materialId]);

  const pdfStateQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.pdfState(materialId ?? ""),
    queryFn: ({ signal }) => distillApi.getPdfState(materialId!, { signal }),
    enabled: isActive && Boolean(materialId),
    retry: false,
    staleTime: 0,
  });

  const pdfState: DistillPdfState | null =
    isActive && pdfStateQuery.data && pdfStateQuery.data.materialId === materialId
      ? pdfStateQuery.data
      : null;

  const isDirty =
    selectedPage !== null &&
    baselinePageNumber === selectedPage &&
    draftText !== baselineText;

  const isDirtyRef = React.useRef(isDirty);
  isDirtyRef.current = isDirty;

  // Sync updated DistillMaterial back to host whenever background OCR on the phone rebuilds `.text`
  // and increments `materialRevision` (GET-only reconciliation).
  const syncLatestMaterialToHost = React.useCallback(
    async (state: DistillPdfState) => {
      if (state.materialRevision <= lastSyncedMaterialRevisionRef.current) return;
      if (syncingMaterialRevRef.current === state.materialRevision) return;
      syncingMaterialRevRef.current = state.materialRevision;
      try {
        const list = await distillApi.listMaterials(state.styleId);
        if (!mountedRef.current) return;
        const fresh = list.find((item) => item.id === state.materialId);
        if (fresh) {
          lastSyncedMaterialRevisionRef.current = Math.max(
            lastSyncedMaterialRevisionRef.current,
            fresh.revision,
          );
          onMaterialUpdatedRef.current(fresh);
        }
      } catch {
        // Ignore transient background sync error; next state refresh will reconcile.
      } finally {
        if (syncingMaterialRevRef.current === state.materialRevision) {
          syncingMaterialRevRef.current = null;
        }
      }
    },
    [],
  );

  const applyPdfState = React.useCallback(
    (nextState: DistillPdfState) => {
      if (!materialId || nextState.materialId !== materialId) return;
      const prevModelState = prevModelStateRef.current;
      prevModelStateRef.current = nextState.model.state;
      if (
        (prevModelState === "downloading" || prevModelState === "verifying") &&
        nextState.model.state === "ready"
      ) {
        toast.success(t("model.downloadedReadyToast"));
      }
      queryClient.setQueryData(DISTILL_QUERY_KEYS.pdfState(materialId), nextState);
      queryClient.setQueryData(DISTILL_QUERY_KEYS.ocrModel(), nextState.model);
      if (nextState.originalAvailable) {
        setImageMissingOriginal(false);
      }
      if (nextState.materialRevision > lastSyncedMaterialRevisionRef.current) {
        void syncLatestMaterialToHost(nextState);
      }
    },
    [materialId, queryClient, syncLatestMaterialToHost, t],
  );

  // Track model readiness & host material sync when initial query resolves.
  React.useEffect(() => {
    if (!pdfState) return;
    if (prevModelStateRef.current === null) {
      prevModelStateRef.current = pdfState.model.state;
    }
    if (pdfState.materialRevision > lastSyncedMaterialRevisionRef.current) {
      void syncLatestMaterialToHost(pdfState);
    }
  }, [pdfState, syncLatestMaterialToHost]);

  // Select initial page when dialog opens or `initialPage` changes.
  React.useEffect(() => {
    if (!isActive || !materialId || !pdfState) return;
    const sessionKey = `${materialId}:${initialPage ?? "auto"}`;
    if (initializedForSessionRef.current === sessionKey) {
      if (
        selectedPage !== null &&
        pdfState.pages.length > 0 &&
        !pdfState.pages.some((p) => p.pageNumber === selectedPage)
      ) {
        setSelectedPage(pdfState.pages[0].pageNumber);
      }
      return;
    }
    initializedForSessionRef.current = sessionKey;
    const picked = pickInitialPageNumber(pdfState.pages, initialPage, pdfState.run.currentPage);
    setSelectedPage(picked);
  }, [initialPage, isActive, materialId, pdfState, selectedPage]);

  // Active polling ONLY while dialog is open, tab visible, online, and OCR or model download is active.
  const runActive = isDistillPdfRunActive(pdfState?.run.status);
  const modelBusy = isModelBusy(pdfState?.model);
  const shouldPoll = isActive && Boolean(materialId) && (runActive || modelBusy);

  React.useEffect(() => {
    if (!shouldPoll || !materialId) return;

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
        const next = await distillApi.getPdfState(materialId, { signal: controller.signal });
        if (cancelled) return;
        consecutiveFailures = 0;
        setReconnecting(false);
        applyPdfState(next);
        if (isDistillPdfRunActive(next.run.status) || isModelBusy(next.model)) {
          scheduleNext(POLL_BASE_MS);
        }
      } catch (err) {
        if (cancelled || (err instanceof Error && err.name === "AbortError")) return;
        consecutiveFailures += 1;
        const delay = Math.min(
          POLL_MAX_BACKOFF_MS,
          POLL_BASE_MS * 2 ** Math.min(consecutiveFailures, 3),
        );
        scheduleNext(delay);
      }
    };

    const handleWake = () => {
      if (cancelled) return;
      if (!isDocumentVisible() || !isBrowserOnline()) {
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
  }, [applyPdfState, materialId, shouldPoll]);

  // Re-read GET state on visibility return / online / web session change even when idle (never auto-POST).
  React.useEffect(() => {
    if (!isActive || !materialId) return;
    let wasHidden = !isDocumentVisible();

    const triggerRefresh = async () => {
      if (!isDocumentVisible() || !isBrowserOnline()) return;
      setReconnecting(true);
      try {
        const next = await distillApi.getPdfState(materialId);
        if (!mountedRef.current) return;
        applyPdfState(next);
        if (!isDirtyRef.current && selectedPage !== null) {
          void queryClient.invalidateQueries({
            queryKey: DISTILL_QUERY_KEYS.pdfPage(materialId, selectedPage),
          });
        }
      } catch {
        // Handled quietly on reconnect; user can manually refresh.
      } finally {
        if (mountedRef.current) setReconnecting(false);
      }
    };

    const handleVisibility = () => {
      const visible = isDocumentVisible();
      if (!visible) {
        wasHidden = true;
        return;
      }
      if (wasHidden) {
        wasHidden = false;
        void triggerRefresh();
      }
    };

    const handleResume = () => {
      void triggerRefresh();
    };

    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", handleVisibility);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", handleResume);
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, handleResume);
    }

    return () => {
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", handleVisibility);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", handleResume);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, handleResume);
      }
    };
  }, [applyPdfState, isActive, materialId, queryClient, selectedPage]);

  // On-demand single-page detail fetch.
  const pageDetailQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.pdfPage(materialId ?? "", selectedPage ?? 0),
    queryFn: ({ signal }) => distillApi.getPdfPage(materialId!, selectedPage!, { signal }),
    enabled: isActive && Boolean(materialId) && selectedPage !== null,
    retry: false,
    staleTime: 0,
  });

  const pageDetail: DistillPdfPageDetail | null =
    isActive &&
    pageDetailQuery.data &&
    pageDetailQuery.data.materialId === materialId &&
    pageDetailQuery.data.page.pageNumber === selectedPage
      ? pageDetailQuery.data
      : null;

  const selectedPageSummary = React.useMemo(
    () =>
      selectedPage !== null && pdfState
        ? (pdfState.pages.find((p) => p.pageNumber === selectedPage) ?? null)
        : null,
    [pdfState, selectedPage],
  );

  // Keep draft synchronized with server page detail without EVER overwriting unsaved edits.
  React.useEffect(() => {
    if (!pageDetail || selectedPage === null) return;
    if (pageDetail.page.pageNumber !== selectedPage) return;

    const switchedPage = baselinePageNumber !== pageDetail.page.pageNumber;
    if (switchedPage) {
      setDraftText(pageDetail.page.text);
      setBaselineText(pageDetail.page.text);
      setBaselineLineCount(countLines(pageDetail.page.text));
      setBaselineMaterialRevision(pageDetail.materialRevision);
      setBaselinePageRevision(pageDetail.page.revision);
      setBaselinePageNumber(pageDetail.page.pageNumber);
      setRemotePageChanged(false);
      setConflictState(null);
      setFocusedLowConfLine(null);
      pendingReceiptRef.current = null;
      return;
    }

    if (!isDirtyRef.current) {
      if (
        pageDetail.page.revision !== baselinePageRevision ||
        pageDetail.materialRevision !== baselineMaterialRevision ||
        pageDetail.page.text !== baselineText
      ) {
        setDraftText(pageDetail.page.text);
        setBaselineText(pageDetail.page.text);
        setBaselineLineCount(countLines(pageDetail.page.text));
        setBaselineMaterialRevision(pageDetail.materialRevision);
        setBaselinePageRevision(pageDetail.page.revision);
        setRemotePageChanged(false);
      }
    } else if (
      baselinePageRevision !== null &&
      pageDetail.page.revision !== baselinePageRevision
    ) {
      setRemotePageChanged(true);
    }
  }, [
    baselineMaterialRevision,
    baselinePageNumber,
    baselinePageRevision,
    baselineText,
    pageDetail,
    selectedPage,
  ]);

  // When background polling updates the selected page's summary revision/status, refresh page detail
  // if clean, or show non-destructive notice if dirty.
  React.useEffect(() => {
    if (!isActive || !materialId || selectedPage === null || !selectedPageSummary || !pageDetail) {
      return;
    }
    const changed =
      selectedPageSummary.revision !== pageDetail.page.revision ||
      selectedPageSummary.status !== pageDetail.page.status;
    if (!changed) return;

    if (isDirtyRef.current) {
      setRemotePageChanged(true);
    } else {
      void queryClient.invalidateQueries({
        queryKey: DISTILL_QUERY_KEYS.pdfPage(materialId, selectedPage),
      });
    }
  }, [isActive, materialId, pageDetail, queryClient, selectedPage, selectedPageSummary]);

  const effectiveOriginalAvailable = Boolean(
    (pdfState?.originalAvailable ?? material?.originalAvailable ?? false) && !imageMissingOriginal,
  );

  // On-demand original page image fetch (authenticated via ~/services/api, cancelled on page switch).
  React.useEffect(() => {
    if (!isActive || !materialId || selectedPage === null || !effectiveOriginalAvailable) {
      setImageObjectUrl(null);
      setImageLoading(false);
      setImageError(null);
      return;
    }

    let cancelled = false;
    const controller = new AbortController();
    let createdUrl: string | null = null;
    setImageObjectUrl(null);
    setImageLoading(true);
    setImageError(null);

    const apiPath = distillPdfPageImageUrl(materialId, selectedPage, {
      maxWidth: IMAGE_MAX_WIDTH,
      maxHeight: IMAGE_MAX_HEIGHT,
      format: "jpeg",
      quality: IMAGE_QUALITY,
    }).replace(/^\/api\//, "");

    void api
      .getBlob(apiPath, { cache: "no-store", retry: 0, signal: controller.signal })
      .then((blob) => {
        if (cancelled) return;
        createdUrl = URL.createObjectURL(blob);
        setImageObjectUrl(createdUrl);
      })
      .catch((err) => {
        if (cancelled || (err instanceof Error && err.name === "AbortError")) return;
        const info = extractDistillErrorInfo(err);
        if (info.errorCode === "original_missing") {
          setImageMissingOriginal(true);
          void queryClient.invalidateQueries({
            queryKey: DISTILL_QUERY_KEYS.pdfState(materialId),
          });
          return;
        }
        setImageError(formatPdfApiError(t, err));
      })
      .finally(() => {
        if (!cancelled) setImageLoading(false);
      });

    return () => {
      cancelled = true;
      controller.abort();
      if (createdUrl) {
        URL.revokeObjectURL(createdUrl);
      }
    };
  }, [
    effectiveOriginalAvailable,
    imageReloadNonce,
    isActive,
    materialId,
    queryClient,
    selectedPage,
    t,
  ]);

  const lowConfidenceEntries = React.useMemo(
    () => buildLowConfidenceEntries(pageDetail),
    [pageDetail],
  );

  const filteredPages = React.useMemo(() => {
    const pages = pdfState?.pages ?? [];
    switch (pageFilter) {
      case "pending":
        return pages.filter(
          (p) => p.status === "pending" || p.status === "recognizing" || p.status === "failed",
        );
      case "low_confidence":
        return pages.filter((p) => p.lowConfidenceCount > 0);
      case "corrected":
        return pages.filter((p) => p.status === "corrected");
      case "failed":
        return pages.filter((p) => p.status === "failed");
      default:
        return pages;
    }
  }, [pageFilter, pdfState?.pages]);

  const allPages = pdfState?.pages ?? [];
  const currentPageIndex =
    selectedPage !== null ? allPages.findIndex((p) => p.pageNumber === selectedPage) : -1;
  const prevPageNumber =
    currentPageIndex > 0 ? allPages[currentPageIndex - 1].pageNumber : null;
  const nextPageNumber =
    currentPageIndex >= 0 && currentPageIndex < allPages.length - 1
      ? allPages[currentPageIndex + 1].pageNumber
      : null;

  const latestMaterialRevision =
    pdfState?.materialRevision ?? pageDetail?.materialRevision ?? material?.revision ?? 0;
  const currentPageStatus: DistillMaterialPageStatus =
    selectedPageSummary?.status ?? pageDetail?.page.status ?? "pending";
  const isCurrentPageRecognizing = currentPageStatus === "recognizing";
  const effectiveRangesNeedReview = Boolean(
    pdfState?.rangesNeedReview || material?.rangesNeedReview,
  );
  const remainingOcrCount = (pdfState?.pendingCount ?? 0) + (pdfState?.failedCount ?? 0);
  const hasPriorProgress =
    (pdfState?.recognizedCount ?? 0) +
      (pdfState?.correctedCount ?? 0) +
      (pdfState?.skippedCount ?? 0) >
      0 ||
    pdfState?.run.status === "paused" ||
    pdfState?.run.status === "stopped";

  const focusLowConfidenceLine = React.useCallback(
    (lineIndex: number) => {
      setFocusedLowConfLine(lineIndex);
      const textarea = textareaRef.current;
      if (!textarea) return;
      const { start, end, clampedLine } = findLineOffsetRange(draftText, lineIndex);
      textarea.focus();
      textarea.setSelectionRange(start, end);
      const totalLines = Math.max(1, countLines(draftText));
      const approxScrollTop = Math.max(
        0,
        (clampedLine / totalLines) * textarea.scrollHeight - textarea.clientHeight / 3,
      );
      textarea.scrollTop = approxScrollTop;
    },
    [draftText],
  );

  const jumpToNextLowConfidenceLine = React.useCallback(() => {
    if (lowConfidenceEntries.length === 0) return;
    if (focusedLowConfLine === null) {
      focusLowConfidenceLine(lowConfidenceEntries[0].lineIndex);
      return;
    }
    const idx = lowConfidenceEntries.findIndex((entry) => entry.lineIndex === focusedLowConfLine);
    const nextEntry = lowConfidenceEntries[(idx + 1) % lowConfidenceEntries.length];
    focusLowConfidenceLine(nextEntry.lineIndex);
  }, [focusLowConfidenceLine, focusedLowConfLine, lowConfidenceEntries]);

  // ---- Navigation guards ----

  const navigateImmediately = React.useCallback(
    (target: Exclude<PendingNavigation, null>) => {
      setPendingNavigation(null);
      setConflictState(null);
      setRemotePageChanged(false);
      pendingReceiptRef.current = null;
      if (target.kind === "close") {
        onOpenChange(false);
      } else {
        setSelectedPage(target.pageNumber);
      }
    },
    [onOpenChange],
  );

  const requestPageChange = React.useCallback(
    (pageNumber: number) => {
      if (pageNumber === selectedPage) return;
      if (isDirty) {
        setPendingNavigation({ kind: "page", pageNumber });
        return;
      }
      setConflictState(null);
      setRemotePageChanged(false);
      setSelectedPage(pageNumber);
    },
    [isDirty, selectedPage],
  );

  const handleDialogOpenChange = React.useCallback(
    (nextOpen: boolean) => {
      if (nextOpen) {
        onOpenChange(true);
        return;
      }
      if (isDirty) {
        setPendingNavigation({ kind: "close" });
        return;
      }
      onOpenChange(false);
    },
    [isDirty, onOpenChange],
  );

  // ---- Model download & OCR run actions ----

  const handleConfirmModelDownload = async () => {
    setBusyAction("model_download");
    try {
      const status = await distillApi.startOcrModelDownload();
      if (!mountedRef.current) return;
      setDownloadConfirmOpen(false);
      prevModelStateRef.current = status.state;
      queryClient.setQueryData(DISTILL_QUERY_KEYS.ocrModel(), status);
      if (materialId) {
        queryClient.setQueryData<DistillPdfState | undefined>(
          DISTILL_QUERY_KEYS.pdfState(materialId),
          (prev) => (prev ? { ...prev, model: status } : prev),
        );
      }
      toast.success(
        status.state === "ready"
          ? t("model.downloadedReadyToast")
          : t("model.downloadStartedToast"),
      );
    } catch (err) {
      toast.error(formatPdfApiError(t, err));
    } finally {
      if (mountedRef.current) setBusyAction(null);
    }
  };

  const handleCancelModelDownload = async () => {
    setBusyAction("model_cancel");
    try {
      const status = await distillApi.cancelOcrModelDownload();
      if (!mountedRef.current) return;
      prevModelStateRef.current = status.state;
      queryClient.setQueryData(DISTILL_QUERY_KEYS.ocrModel(), status);
      if (materialId) {
        queryClient.setQueryData<DistillPdfState | undefined>(
          DISTILL_QUERY_KEYS.pdfState(materialId),
          (prev) => (prev ? { ...prev, model: status } : prev),
        );
      }
      toast.info(t("model.downloadCancelledToast"));
    } catch (err) {
      toast.error(formatPdfApiError(t, err));
    } finally {
      if (mountedRef.current) setBusyAction(null);
    }
  };

  const handleStartOcr = async (options?: {
    pageNumbers?: number[];
    retryFailedOnly?: boolean;
    includeRecognized?: boolean;
    includeCorrected?: boolean;
  }) => {
    if (!materialId) return;
    if (!effectiveOriginalAvailable) {
      toast.error(t("errors.original_missing"));
      return;
    }
    const modelState = pdfState?.model.state;
    if (modelState === "not_installed" || modelState === "error") {
      setDownloadConfirmOpen(true);
      return;
    }
    if (modelState === "downloading" || modelState === "verifying") {
      toast.info(t("errors.ocr_model_downloading"));
      return;
    }

    setBusyAction("start");
    try {
      const res = await distillApi.startPdfOcr(materialId, {
        operationId: createDistillOperationId(),
        pageNumbers: options?.pageNumbers,
        retryFailedOnly: options?.retryFailedOnly,
        includeRecognized: options?.includeRecognized,
        includeCorrected: options?.includeCorrected,
      });
      if (!mountedRef.current) return;
      applyPdfState(res.state);
      if (options?.pageNumbers && options.pageNumbers.length === 1) {
        toast.success(t("editor.reOcrStartedToast", { page: options.pageNumbers[0] }));
      } else if (res.started) {
        toast.success(t("run.startedToast"));
      } else {
        toast.info(t("run.nothingToRecognizeToast"));
      }
    } catch (err) {
      const info = extractDistillPdfError(err);
      if (info?.state) {
        applyPdfState(info.state);
      } else if (info?.model && materialId) {
        queryClient.setQueryData<DistillPdfState | undefined>(
          DISTILL_QUERY_KEYS.pdfState(materialId),
          (prev) => (prev ? { ...prev, model: info.model! } : prev),
        );
      }
      if (info?.errorCode === "ocr_model_not_installed") {
        setDownloadConfirmOpen(true);
        return;
      }
      toast.error(formatPdfApiError(t, err));
    } finally {
      if (mountedRef.current) setBusyAction(null);
    }
  };

  const handlePauseOcr = async () => {
    if (!materialId) return;
    setBusyAction("pause");
    try {
      const next = await distillApi.pausePdfOcr(materialId, {
        operationId: createDistillOperationId(),
        expectedSeq: pdfState?.run.seq ?? null,
      });
      if (!mountedRef.current) return;
      applyPdfState(next);
      toast.info(t("run.pauseRequestedToast"));
    } catch (err) {
      const info = extractDistillPdfError(err);
      if (info?.state) applyPdfState(info.state);
      toast.error(formatPdfApiError(t, err));
    } finally {
      if (mountedRef.current) setBusyAction(null);
    }
  };

  const handleStopOcr = async () => {
    if (!materialId) return;
    setBusyAction("stop");
    try {
      const next = await distillApi.stopPdfOcr(materialId, {
        operationId: createDistillOperationId(),
        expectedSeq: pdfState?.run.seq ?? null,
      });
      if (!mountedRef.current) return;
      applyPdfState(next);
      toast.info(t("run.stopRequestedToast"));
    } catch (err) {
      const info = extractDistillPdfError(err);
      if (info?.state) applyPdfState(info.state);
      toast.error(formatPdfApiError(t, err));
    } finally {
      if (mountedRef.current) setBusyAction(null);
    }
  };

  const handleRebuildMaterialText = async () => {
    if (!materialId) return;
    setBusyAction("rebuild");
    try {
      const res = await distillApi.rebuildPdfMaterialText(materialId, {
        operationId: createDistillOperationId(),
        baseRevision: latestMaterialRevision,
      });
      if (!mountedRef.current) return;
      lastSyncedMaterialRevisionRef.current = Math.max(
        lastSyncedMaterialRevisionRef.current,
        res.material.revision,
      );
      applyPdfState(res.state);
      onMaterialUpdated(res.material);
      if (res.changed) {
        toast.success(t("sync.rebuiltToast", { count: res.appliedPages }));
      } else {
        toast.info(t("sync.rebuiltNoChangeToast"));
      }
    } catch (err) {
      const info = extractDistillPdfError(err);
      if (info?.currentMaterial) {
        lastSyncedMaterialRevisionRef.current = Math.max(
          lastSyncedMaterialRevisionRef.current,
          info.currentMaterial.revision,
        );
        onMaterialUpdated(info.currentMaterial);
      }
      if (info?.state) applyPdfState(info.state);
      toast.error(formatPdfApiError(t, err));
    } finally {
      if (mountedRef.current) setBusyAction(null);
    }
  };

  // ---- Proofreading save & conflict resolution ----

  const executeSaveProofread = async (params: {
    status: "corrected" | "skipped";
    overrideBaseRevision?: number;
    overrideBasePageRevision?: number | null;
    forceNewOperationId?: boolean;
  }): Promise<boolean> => {
    if (!materialId || selectedPage === null) return false;

    const baseRev =
      params.overrideBaseRevision ??
      (baselinePageNumber === selectedPage ? baselineMaterialRevision : latestMaterialRevision);
    const basePageRev =
      params.overrideBasePageRevision !== undefined
        ? params.overrideBasePageRevision
        : baselinePageNumber === selectedPage
          ? baselinePageRevision
          : (pageDetail?.page.revision ?? null);

    // Reuse operationId on identical retry after network drop; mint fresh on content/base change.
    const existingReceipt = pendingReceiptRef.current;
    const canReuseReceipt =
      !params.forceNewOperationId &&
      existingReceipt !== null &&
      existingReceipt.pageNumber === selectedPage &&
      existingReceipt.text === draftText &&
      existingReceipt.status === params.status &&
      existingReceipt.baseRevision === baseRev &&
      existingReceipt.basePageRevision === basePageRev;

    const operationId = canReuseReceipt
      ? existingReceipt.operationId
      : createDistillOperationId();

    pendingReceiptRef.current = {
      operationId,
      pageNumber: selectedPage,
      text: draftText,
      status: params.status,
      baseRevision: baseRev,
      basePageRevision: basePageRev,
    };

    setBusyAction("save");
    try {
      const res = await distillApi.savePdfPageProofread(materialId, selectedPage, {
        operationId,
        baseRevision: baseRev,
        basePageRevision: basePageRev,
        text: draftText,
        status: params.status,
      });
      if (!mountedRef.current) return false;

      pendingReceiptRef.current = null;
      lastSyncedMaterialRevisionRef.current = Math.max(
        lastSyncedMaterialRevisionRef.current,
        res.material.revision,
      );
      applyPdfState(res.state);
      onMaterialUpdated(res.material);

      setDraftText(res.page.text);
      setBaselineText(res.page.text);
      setBaselineLineCount(countLines(res.page.text));
      setBaselineMaterialRevision(res.material.revision);
      setBaselinePageRevision(res.page.revision);
      setBaselinePageNumber(res.page.pageNumber);
      setRemotePageChanged(false);
      setConflictState(null);
      setSkipConfirmOpen(false);

      queryClient.setQueryData<DistillPdfPageDetail | undefined>(
        DISTILL_QUERY_KEYS.pdfPage(materialId, selectedPage),
        (prev) => ({
          materialId,
          materialRevision: res.material.revision,
          originalAvailable: res.state.originalAvailable,
          page: res.page,
          lowConfidenceBoxes: res.page.lowConfidenceLines.length === 0 ? [] : (prev?.lowConfidenceBoxes ?? []),
          needsTextSync: false,
          run: res.state.run,
        }),
      );

      toast.success(
        params.status === "skipped"
          ? t("editor.skippedToast", { page: selectedPage })
          : t("editor.savedToast", { page: selectedPage }),
      );
      return true;
    } catch (err) {
      const info = extractDistillPdfError(err);
      if (info?.currentMaterial) {
        lastSyncedMaterialRevisionRef.current = Math.max(
          lastSyncedMaterialRevisionRef.current,
          info.currentMaterial.revision,
        );
        onMaterialUpdated(info.currentMaterial);
      }
      if (info?.state) {
        applyPdfState(info.state);
      }
      if (
        info?.httpStatus === 409 &&
        (info.errorCode === "material_conflict" ||
          info.errorCode === "page_conflict" ||
          info.errorCode === "protected_by_manual_correction")
      ) {
        pendingReceiptRef.current = null;
        setConflictState({
          errorCode: info.errorCode,
          currentMaterial: info.currentMaterial ?? null,
          currentPage: info.currentPage ?? null,
          latestMaterialRevision:
            info.currentMaterial?.revision ?? info.state?.materialRevision ?? baseRev,
          latestPageRevision: info.currentPage?.revision ?? null,
          pendingStatus: params.status,
        });
        toast.warning(resolvePdfErrorMessage(t, info.errorCode, info.httpStatus));
        return false;
      }
      toast.error(formatPdfApiError(t, err));
      return false;
    } finally {
      if (mountedRef.current) setBusyAction(null);
    }
  };

  const handleAdoptConflictServer = () => {
    if (!conflictState || !materialId || selectedPage === null) return;
    const serverText = conflictState.currentPage?.text ?? baselineText;
    setDraftText(serverText);
    setBaselineText(serverText);
    setBaselineLineCount(countLines(serverText));
    setBaselineMaterialRevision(conflictState.latestMaterialRevision);
    if (conflictState.latestPageRevision !== null) {
      setBaselinePageRevision(conflictState.latestPageRevision);
    }
    setConflictState(null);
    setRemotePageChanged(false);
    pendingReceiptRef.current = null;
    void queryClient.invalidateQueries({
      queryKey: DISTILL_QUERY_KEYS.pdfPage(materialId, selectedPage),
    });
    toast.info(t("conflict.adoptedToast"));
  };

  const handleOverwriteConflictWithMine = async () => {
    if (!conflictState) return;
    await executeSaveProofread({
      status: conflictState.pendingStatus,
      overrideBaseRevision: conflictState.latestMaterialRevision,
      overrideBasePageRevision: conflictState.latestPageRevision,
      forceNewOperationId: true,
    });
  };

  const handleRequestReOcrCurrentPage = () => {
    if (selectedPage === null) return;
    if (!effectiveOriginalAvailable) {
      openAttachOriginalPicker();
      return;
    }
    const modelState = pdfState?.model.state;
    if (modelState === "not_installed" || modelState === "error") {
      setDownloadConfirmOpen(true);
      return;
    }
    if (modelState === "downloading" || modelState === "verifying") {
      toast.info(t("errors.ocr_model_downloading"));
      return;
    }
    if (currentPageStatus === "corrected") {
      setReOcrConfirmPage(selectedPage);
      return;
    }
    void handleStartOcr({
      pageNumbers: [selectedPage],
      includeRecognized: currentPageStatus === "recognized" || currentPageStatus === "skipped",
      includeCorrected: false,
    });
  };

  const handleConfirmReOcrCorrectedPage = async () => {
    if (reOcrConfirmPage === null) return;
    const pageNum = reOcrConfirmPage;
    setReOcrConfirmPage(null);
    await handleStartOcr({
      pageNumbers: [pageNum],
      includeRecognized: true,
      includeCorrected: true,
    });
  };

  const handleMarkSkippedClick = () => {
    if (draftText.trim().length > 0 && currentPageStatus !== "skipped") {
      setSkipConfirmOpen(true);
      return;
    }
    void executeSaveProofread({ status: "skipped" });
  };

  const handleResetDraft = () => {
    setDraftText(baselineText);
    setConflictState(null);
    pendingReceiptRef.current = null;
    if (remotePageChanged && materialId && selectedPage !== null) {
      setRemotePageChanged(false);
      void queryClient.invalidateQueries({
        queryKey: DISTILL_QUERY_KEYS.pdfPage(materialId, selectedPage),
      });
    }
  };

  const handleCopyPageText = async () => {
    try {
      await copyTextToClipboard(draftText);
      toast.success(t("editor.copiedToast"));
    } catch {
      toast.error(t("editor.copyFailedToast"));
    }
  };

  // ---- Attach missing original PDF ----

  const openAttachOriginalPicker = () => {
    const input = originalFileInputRef.current;
    if (!input) return;
    input.value = "";
    input.click();
  };

  const handleOriginalFileSelected = async (event: React.ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    if (!file || !materialId) return;

    setBusyAction("attach");
    try {
      const res = await distillApi.attachPdfOriginal(materialId, latestMaterialRevision, file);
      if (!mountedRef.current) return;
      lastSyncedMaterialRevisionRef.current = Math.max(
        lastSyncedMaterialRevisionRef.current,
        res.material.revision,
      );
      setImageMissingOriginal(false);
      applyPdfState(res.state);
      onMaterialUpdated(res.material);
      setImageReloadNonce((n) => n + 1);
      if (selectedPage !== null) {
        void queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.pdfPage(materialId, selectedPage),
        });
      }
      toast.success(t("original.attachedToast"));
    } catch (err) {
      const info = extractDistillPdfError(err);
      if (info?.currentMaterial) {
        lastSyncedMaterialRevisionRef.current = Math.max(
          lastSyncedMaterialRevisionRef.current,
          info.currentMaterial.revision,
        );
        onMaterialUpdated(info.currentMaterial);
      }
      if (info?.state) {
        applyPdfState(info.state);
      } else if (info?.errorCode === "material_conflict" && materialId) {
        void queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.pdfState(materialId),
        });
      }
      toast.error(formatPdfApiError(t, err));
    } finally {
      if (mountedRef.current) setBusyAction(null);
    }
  };

  const handleManualRefresh = async () => {
    if (!materialId) return;
    setBusyAction("refresh");
    try {
      const next = await distillApi.getPdfState(materialId);
      if (!mountedRef.current) return;
      applyPdfState(next);
      if (!isDirty && selectedPage !== null) {
        await queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.pdfPage(materialId, selectedPage),
        });
      }
    } catch (err) {
      toast.error(formatPdfApiError(t, err));
    } finally {
      if (mountedRef.current) setBusyAction(null);
    }
  };

  // ---- Zoom controls ----

  const handleZoomIn = () => {
    setZoomPercent((curr) => {
      if (curr === null) return 125;
      const next = ZOOM_STEPS.find((step) => step > curr);
      return next ?? ZOOM_STEPS[ZOOM_STEPS.length - 1];
    });
  };

  const handleZoomOut = () => {
    setZoomPercent((curr) => {
      if (curr === null) return null;
      const lower = [...ZOOM_STEPS].reverse().find((step) => step < curr);
      return lower ?? null;
    });
  };

  const hasInnerModalOpen =
    downloadConfirmOpen ||
    reOcrConfirmPage !== null ||
    skipConfirmOpen ||
    pendingNavigation !== null;

  if (!isActive || !material) {
    return null;
  }

  const displayTitle = pdfState?.materialTitle || material.title || material.fileName;
  const modelStatus = pdfState?.model ?? null;
  const expectedModelSize = formatByteSize(modelStatus?.expectedDownloadBytes ?? 23_090_547);
  const runState = pdfState?.run ?? null;
  const runTotal = runState?.totalInRun ?? 0;
  const runDone =
    (runState?.completedInRun ?? 0) +
    (runState?.failedInRun ?? 0) +
    (runState?.skippedInRun ?? 0);
  const runPercent = runTotal > 0 ? Math.min(100, Math.round((runDone / runTotal) * 100)) : 0;

  const currentLineCount = countLines(draftText);
  const lineCountShifted =
    baselineLineCount > 0 && currentLineCount !== baselineLineCount && lowConfidenceEntries.length > 0;

  const isBusy = busyAction !== null;

  return (
    <>
      <input
        ref={originalFileInputRef}
        type="file"
        accept=".pdf,application/pdf"
        onChange={(event) => void handleOriginalFileSelected(event)}
        className="hidden"
        aria-hidden="true"
        tabIndex={-1}
      />

      <Dialog open={open} onOpenChange={handleDialogOpenChange}>
        <DialogContent
          className="flex h-[90dvh] max-h-[90dvh] w-full max-w-[calc(100%-1rem)] flex-col gap-0 overflow-hidden p-0 sm:max-w-5xl lg:max-w-6xl"
          onEscapeKeyDown={(event) => {
            if (hasInnerModalOpen) {
              event.preventDefault();
              return;
            }
            if (isDirty) {
              event.preventDefault();
              setPendingNavigation({ kind: "close" });
            }
          }}
        >
          {/* Header */}
          <DialogHeader className="shrink-0 border-b px-4 py-3 pr-11 text-left">
            <div className="flex flex-wrap items-start justify-between gap-2">
              <div className="min-w-0 flex-1 space-y-1">
                <div className="flex flex-wrap items-center gap-2">
                  <DialogTitle className="flex min-w-0 items-center gap-1.5 text-base">
                    <FileScan className="size-4 shrink-0 text-primary" />
                    <span className="truncate">{displayTitle}</span>
                  </DialogTitle>
                  <Badge variant="secondary" className="gap-1 text-[11px] font-normal">
                    <Smartphone className="size-3" />
                    <span>{t("phoneOnlyBadge")}</span>
                  </Badge>
                </div>
                <DialogDescription className="text-xs">
                  {pdfState ? (
                    <span className="flex flex-wrap items-center gap-x-2.5 gap-y-0.5 tabular-nums">
                      <span>
                        {pdfState.totalPdfPages != null
                          ? t("stats.summary", {
                              scan: pdfState.scanPageCount,
                              total: pdfState.totalPdfPages,
                            })
                          : t("stats.summaryScanOnly", { scan: pdfState.scanPageCount })}
                      </span>
                      {pdfState.pendingCount > 0 && (
                        <span>{t("stats.pending", { count: pdfState.pendingCount })}</span>
                      )}
                      {pdfState.recognizedCount > 0 && (
                        <span>{t("stats.recognized", { count: pdfState.recognizedCount })}</span>
                      )}
                      {pdfState.correctedCount > 0 && (
                        <span className="text-emerald-700 dark:text-emerald-300">
                          {t("stats.corrected", { count: pdfState.correctedCount })}
                        </span>
                      )}
                      {pdfState.failedCount > 0 && (
                        <span className="text-destructive">
                          {t("stats.failed", { count: pdfState.failedCount })}
                        </span>
                      )}
                      {pdfState.lowConfidencePageCount > 0 && (
                        <span className="text-amber-700 dark:text-amber-300">
                          {t("stats.lowConfidence", { count: pdfState.lowConfidencePageCount })}
                        </span>
                      )}
                    </span>
                  ) : (
                    t("subtitle")
                  )}
                </DialogDescription>
              </div>

              {/* Top-right controls */}
              <div className="flex flex-wrap items-center gap-1.5">
                {pdfState && !runActive && (
                  <>
                    {!effectiveOriginalAvailable ? (
                      <Button
                        type="button"
                        variant="outline"
                        size="xs"
                        disabled={isBusy}
                        onClick={openAttachOriginalPicker}
                      >
                        {busyAction === "attach" ? (
                          <Loader2 className="size-3.5 motion-safe:animate-spin" />
                        ) : (
                          <Upload className="size-3.5" />
                        )}
                        <span>
                          {busyAction === "attach"
                            ? t("original.attaching")
                            : t("original.attachButton")}
                        </span>
                      </Button>
                    ) : modelStatus &&
                      (modelStatus.state === "not_installed" || modelStatus.state === "error") ? (
                      <Button
                        type="button"
                        variant="default"
                        size="xs"
                        disabled={isBusy}
                        onClick={() => setDownloadConfirmOpen(true)}
                      >
                        <Download className="size-3.5" />
                        <span>
                          {modelStatus.state === "error"
                            ? t("model.retryDownloadButton", { size: expectedModelSize })
                            : t("model.downloadButton", { size: expectedModelSize })}
                        </span>
                      </Button>
                    ) : (
                      pdfState.scanPageCount > 0 &&
                      remainingOcrCount > 0 && (
                        <Button
                          type="button"
                          variant="default"
                          size="xs"
                          disabled={isBusy || modelBusy}
                          onClick={() => void handleStartOcr()}
                        >
                          {busyAction === "start" ? (
                            <Loader2 className="size-3.5 motion-safe:animate-spin" />
                          ) : (
                            <Play className="size-3.5" />
                          )}
                          <span>
                            {hasPriorProgress || pdfState.canResume
                              ? t("run.resumeOcr", { count: remainingOcrCount })
                              : t("run.startOcr")}
                          </span>
                        </Button>
                      )
                    )}

                    {effectiveOriginalAvailable &&
                      modelStatus?.state === "ready" &&
                      pdfState.failedCount > 0 && (
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          disabled={isBusy}
                          onClick={() => void handleStartOcr({ retryFailedOnly: true })}
                        >
                          <RotateCcw className="size-3.5" />
                          <span>{t("run.retryFailed", { count: pdfState.failedCount })}</span>
                        </Button>
                      )}
                  </>
                )}

                {pdfState && runActive && (
                  <>
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      disabled={isBusy || runState?.pauseRequested || runState?.stopRequested}
                      onClick={() => void handlePauseOcr()}
                    >
                      {busyAction === "pause" ? (
                        <Loader2 className="size-3.5 motion-safe:animate-spin" />
                      ) : (
                        <Pause className="size-3.5" />
                      )}
                      <span>{t("run.pause")}</span>
                    </Button>
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      disabled={isBusy || runState?.stopRequested}
                      onClick={() => void handleStopOcr()}
                    >
                      {busyAction === "stop" ? (
                        <Loader2 className="size-3.5 motion-safe:animate-spin" />
                      ) : (
                        <Square className="size-3.5" />
                      )}
                      <span>{t("run.stop")}</span>
                    </Button>
                  </>
                )}

                <Button
                  type="button"
                  variant="ghost"
                  size="icon-sm"
                  className="size-7"
                  disabled={busyAction === "refresh"}
                  aria-label={t("common.refresh")}
                  title={t("common.refresh")}
                  onClick={() => void handleManualRefresh()}
                >
                  <RefreshCw
                    className={cn(
                      "size-3.5",
                      busyAction === "refresh" && "motion-safe:animate-spin",
                    )}
                  />
                </Button>
              </div>
            </div>
          </DialogHeader>

          {/* Status banners area + inline confirmation bars (zero nested dialogs) */}
          <div className="shrink-0 space-y-1.5 border-b bg-muted/20 px-4 py-2 empty:hidden empty:border-b-0 empty:p-0">
            {downloadConfirmOpen && (
              <div
                role="alert"
                className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-primary/40 bg-primary/5 px-3 py-2 text-xs"
              >
                <div className="min-w-0 flex-1 space-y-0.5">
                  <p className="font-semibold text-foreground">{t("model.confirmDialogTitle")}</p>
                  <p className="text-muted-foreground">
                    {t("model.confirmDialogDesc", {
                      size: expectedModelSize,
                      version: modelStatus?.packVersion ?? "PP-OCRv6",
                    })}
                  </p>
                </div>
                <div className="flex flex-wrap items-center gap-1.5">
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    disabled={busyAction === "model_download"}
                    onClick={() => setDownloadConfirmOpen(false)}
                  >
                    {t("common.cancel")}
                  </Button>
                  <Button
                    type="button"
                    size="xs"
                    className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                    disabled={busyAction === "model_download"}
                    onClick={() => void handleConfirmModelDownload()}
                  >
                    {busyAction === "model_download" ? (
                      <Loader2 className="size-3.5 motion-safe:animate-spin" />
                    ) : (
                      <Download className="size-3.5" />
                    )}
                    <span>{t("model.confirmDownloadAction", { size: expectedModelSize })}</span>
                  </Button>
                </div>
              </div>
            )}

            {reOcrConfirmPage !== null && (
              <div
                role="alert"
                className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs"
              >
                <div className="min-w-0 flex-1 space-y-0.5">
                  <p className="font-semibold text-destructive">{t("confirm.reOcrCorrectedTitle")}</p>
                  <p className="text-muted-foreground">
                    {t("confirm.reOcrCorrectedDesc", { page: reOcrConfirmPage ?? 0 })}
                  </p>
                </div>
                <div className="flex flex-wrap items-center gap-1.5">
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    onClick={() => setReOcrConfirmPage(null)}
                  >
                    {t("common.cancel")}
                  </Button>
                  <Button
                    type="button"
                    variant="destructive"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    disabled={busyAction === "start"}
                    onClick={() => void handleConfirmReOcrCorrectedPage()}
                  >
                    {t("confirm.reOcrCorrectedConfirm")}
                  </Button>
                </div>
              </div>
            )}

            {skipConfirmOpen && (
              <div
                role="alert"
                className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs"
              >
                <div className="min-w-0 flex-1 space-y-0.5">
                  <p className="font-semibold text-destructive">
                    {t("confirm.skipNonEmptyTitle", { page: selectedPage ?? 0 })}
                  </p>
                  <p className="text-muted-foreground">{t("confirm.skipNonEmptyDesc")}</p>
                </div>
                <div className="flex flex-wrap items-center gap-1.5">
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    disabled={busyAction === "save"}
                    onClick={() => setSkipConfirmOpen(false)}
                  >
                    {t("common.cancel")}
                  </Button>
                  <Button
                    type="button"
                    variant="destructive"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    disabled={busyAction === "save"}
                    onClick={() => void executeSaveProofread({ status: "skipped" })}
                  >
                    {busyAction === "save" && <Loader2 className="size-3.5 motion-safe:animate-spin" />}
                    <span>{t("confirm.confirmSkip")}</span>
                  </Button>
                </div>
              </div>
            )}

            {pendingNavigation !== null && (
              <div
                role="alert"
                className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-amber-500/50 bg-amber-500/10 px-3 py-2 text-xs"
              >
                <div className="min-w-0 flex-1 space-y-0.5">
                  <p className="font-semibold text-amber-900 dark:text-amber-200">
                    {t("confirm.unsavedTitle")}
                  </p>
                  <p className="text-amber-900/90 dark:text-amber-200/90">
                    {t("confirm.unsavedDesc", { page: selectedPage ?? 0 })}
                  </p>
                </div>
                <div className="flex flex-wrap items-center gap-1.5">
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    disabled={busyAction === "save"}
                    onClick={() => setPendingNavigation(null)}
                  >
                    {t("common.cancel")}
                  </Button>
                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    disabled={busyAction === "save"}
                    onClick={() => {
                      if (!pendingNavigation) return;
                      setDraftText(baselineText);
                      navigateImmediately(pendingNavigation);
                    }}
                  >
                    {t("confirm.discardAndContinue")}
                  </Button>
                  <Button
                    type="button"
                    size="xs"
                    className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                    disabled={busyAction === "save"}
                    onClick={async () => {
                      if (!pendingNavigation) return;
                      const target = pendingNavigation;
                      const ok = await executeSaveProofread({ status: "corrected" });
                      if (ok) {
                        navigateImmediately(target);
                      } else {
                        setPendingNavigation(null);
                      }
                    }}
                  >
                    {busyAction === "save" && <Loader2 className="size-3.5 motion-safe:animate-spin" />}
                    <span>{t("confirm.saveAndContinue")}</span>
                  </Button>
                </div>
              </div>
            )}

            {reconnecting && (
              <div
                role="status"
                className="flex items-center gap-2 rounded-md border bg-background px-2.5 py-1.5 text-xs text-muted-foreground"
              >
                <Loader2 className="size-3.5 shrink-0 motion-safe:animate-spin" />
                <span>{t("run.reconnecting")}</span>
              </div>
            )}

            {/* Model status banner when not ready */}
            {modelStatus && modelStatus.state !== "ready" && (
              <div
                role={modelStatus.state === "error" ? "alert" : "status"}
                className={cn(
                  "space-y-1.5 rounded-md border px-3 py-2 text-xs",
                  modelStatus.state === "error"
                    ? "border-destructive/40 bg-destructive/5 text-destructive"
                    : "border-primary/30 bg-primary/5 text-foreground",
                )}
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="min-w-0 flex-1 space-y-0.5">
                    <p className="font-medium">
                      {modelStatus.state === "downloading"
                        ? t("model.downloadingTitle")
                        : modelStatus.state === "verifying"
                          ? t("model.verifyingTitle")
                          : modelStatus.state === "error"
                            ? t("model.errorTitle")
                            : t("model.notInstalledTitle")}
                    </p>
                    <p className="text-[11px] opacity-90">
                      {modelStatus.state === "downloading" || modelStatus.state === "verifying"
                        ? modelStatus.totalFiles > 0
                          ? t("model.downloadProgress", {
                              percent: Math.min(100, Math.round(modelStatus.progress * 100)),
                              downloaded: formatByteSize(modelStatus.downloadedBytes),
                              total: formatByteSize(
                                modelStatus.totalBytes || modelStatus.expectedDownloadBytes,
                              ),
                              current: Math.min(
                                modelStatus.totalFiles,
                                Math.max(1, modelStatus.currentFileIndex + 1),
                              ),
                              files: modelStatus.totalFiles,
                            })
                          : t("model.downloadProgressSimple", {
                              percent: Math.min(100, Math.round(modelStatus.progress * 100)),
                              downloaded: formatByteSize(modelStatus.downloadedBytes),
                              total: formatByteSize(
                                modelStatus.totalBytes || modelStatus.expectedDownloadBytes,
                              ),
                            })
                        : modelStatus.state === "error"
                          ? resolveModelErrorMessage(t, modelStatus.errorReason)
                          : t("model.notInstalledDesc", {
                              size: expectedModelSize,
                              version: modelStatus.packVersion,
                            })}
                    </p>
                  </div>

                  {(modelStatus.state === "downloading" || modelStatus.state === "verifying") && (
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      disabled={busyAction === "model_cancel"}
                      onClick={() => void handleCancelModelDownload()}
                    >
                      {busyAction === "model_cancel" && (
                        <Loader2 className="size-3 motion-safe:animate-spin" />
                      )}
                      <span>{t("model.cancelDownloadButton")}</span>
                    </Button>
                  )}

                  {(modelStatus.state === "not_installed" || modelStatus.state === "error") && (
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      disabled={isBusy}
                      onClick={() => setDownloadConfirmOpen(true)}
                    >
                      <Download className="size-3" />
                      <span>
                        {modelStatus.state === "error"
                          ? t("model.retryDownloadButton", { size: expectedModelSize })
                          : t("model.downloadButton", { size: expectedModelSize })}
                      </span>
                    </Button>
                  )}
                </div>

                {(modelStatus.state === "downloading" || modelStatus.state === "verifying") && (
                  <Progress value={Math.min(100, Math.round(modelStatus.progress * 100))} />
                )}
              </div>
            )}

            {/* Active / paused / failed OCR run status */}
            {runState && runState.status !== "idle" && (
              <div
                role={runState.status === "failed" ? "alert" : "status"}
                aria-live="polite"
                className={cn(
                  "space-y-1.5 rounded-md border px-3 py-2 text-xs",
                  runState.status === "failed"
                    ? "border-destructive/40 bg-destructive/5 text-destructive"
                    : runActive
                      ? "border-primary/35 bg-primary/5 text-foreground"
                      : runState.status === "completed"
                        ? "border-emerald-500/35 bg-emerald-500/5 text-emerald-800 dark:text-emerald-200"
                        : "border-amber-500/35 bg-amber-500/5 text-amber-900 dark:text-amber-100",
                )}
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex min-w-0 items-center gap-1.5 font-medium">
                    {runActive ? (
                      <Loader2 className="size-3.5 shrink-0 text-primary motion-safe:animate-spin" />
                    ) : runState.status === "completed" ? (
                      <CheckCircle2 className="size-3.5 shrink-0" />
                    ) : runState.status === "failed" ? (
                      <XCircle className="size-3.5 shrink-0" />
                    ) : (
                      <AlertTriangle className="size-3.5 shrink-0" />
                    )}
                    <span>
                      {runState.status === "pausing"
                        ? t("run.pausing")
                        : runState.status === "stopping"
                          ? t("run.stopping")
                          : runState.status === "running"
                            ? runState.currentPage != null
                              ? t("run.running", {
                                  page: runState.currentPage,
                                  done: runDone,
                                  total: runTotal,
                                })
                              : t("run.runningGeneric", { done: runDone, total: runTotal })
                            : runState.status === "paused"
                              ? t("run.paused")
                              : runState.status === "stopped"
                                ? t("run.stopped")
                                : runState.status === "completed"
                                  ? t("run.completed")
                                  : runState.errorCode
                                    ? resolvePdfErrorMessage(t, runState.errorCode)
                                    : t("run.failed")}
                    </span>
                  </div>
                  {runActive && runTotal > 0 && (
                    <span className="shrink-0 tabular-nums text-[11px] text-muted-foreground">
                      {runPercent}%
                    </span>
                  )}
                </div>
                {runActive && (
                  <>
                    <Progress value={runPercent} />
                    <p className="text-[11px] text-muted-foreground">{t("run.backgroundNote")}</p>
                  </>
                )}
              </div>
            )}

            {/* Unsynced pages banner (reconciled after phone crash/interruption) */}
            {pdfState && !runActive && pdfState.unsyncedPageCount > 0 && (
              <div
                role="status"
                className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-900 dark:text-amber-100"
              >
                <div className="flex min-w-0 items-center gap-1.5">
                  <AlertTriangle className="size-3.5 shrink-0" />
                  <span>{t("sync.unsyncedBanner", { count: pdfState.unsyncedPageCount })}</span>
                </div>
                <Button
                  type="button"
                  variant="outline"
                  size="xs"
                  disabled={isBusy}
                  onClick={() => void handleRebuildMaterialText()}
                >
                  {busyAction === "rebuild" && (
                    <Loader2 className="size-3 motion-safe:animate-spin" />
                  )}
                  <span>
                    {busyAction === "rebuild" ? t("sync.rebuilding") : t("sync.rebuildAction")}
                  </span>
                </Button>
              </div>
            )}

            {/* Missing original PDF banner */}
            {pdfState && !effectiveOriginalAvailable && (
              <div
                role="alert"
                className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-900 dark:text-amber-100"
              >
                <div className="flex min-w-0 flex-1 items-start gap-1.5">
                  <FileWarning className="mt-0.5 size-3.5 shrink-0" />
                  <span>{t("original.missingBanner")}</span>
                </div>
                <Button
                  type="button"
                  variant="outline"
                  size="xs"
                  disabled={isBusy}
                  onClick={openAttachOriginalPicker}
                >
                  {busyAction === "attach" ? (
                    <Loader2 className="size-3 motion-safe:animate-spin" />
                  ) : (
                    <Upload className="size-3" />
                  )}
                  <span>
                    {busyAction === "attach"
                      ? t("original.attaching")
                      : t("original.attachButton")}
                  </span>
                </Button>
              </div>
            )}

            {/* Persistent rangesNeedReview reminder (never silently clears excluded ranges) */}
            {effectiveRangesNeedReview && (
              <div
                role="alert"
                className="flex items-start gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-1.5 text-xs text-amber-900 dark:text-amber-100"
              >
                <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
                <span>{t("sync.rangesNeedReview")}</span>
              </div>
            )}
          </div>

          {/* Main Workspace Body */}
          <div className="flex min-h-0 flex-1 flex-col overflow-hidden lg:flex-row">
            {pdfStateQuery.isLoading && !pdfState ? (
              <div className="flex flex-1 flex-col items-center justify-center gap-2 p-6 text-sm text-muted-foreground">
                <Loader2 className="size-5 motion-safe:animate-spin" />
                <span>{t("common.loading")}</span>
              </div>
            ) : pdfStateQuery.isError && !pdfState ? (
              <div className="flex flex-1 flex-col items-center justify-center gap-3 p-6 text-center">
                <AlertTriangle className="size-6 text-destructive" />
                <div className="space-y-1">
                  <p className="text-sm font-medium">{t("common.loadFailed")}</p>
                  <p className="text-xs text-muted-foreground">
                    {formatPdfApiError(t, pdfStateQuery.error)}
                  </p>
                </div>
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  onClick={() => void pdfStateQuery.refetch()}
                >
                  <RefreshCw className="size-3.5" />
                  <span>{t("common.retry")}</span>
                </Button>
              </div>
            ) : pdfState && pdfState.pages.length === 0 ? (
              <div className="flex flex-1 flex-col items-center justify-center gap-2 p-8 text-center">
                <CheckCircle2 className="size-8 text-emerald-600 dark:text-emerald-400" />
                <p className="text-sm font-medium">{t("pages.noScanPagesTitle")}</p>
                <p className="max-w-md text-xs text-muted-foreground">
                  {t("pages.noScanPagesDesc")}
                </p>
              </div>
            ) : pdfState ? (
              <>
                {/* Left Page Rail (desktop sidebar + compact mobile top bar) */}
                <aside className="flex shrink-0 flex-col border-b bg-muted/15 lg:w-56 lg:border-r lg:border-b-0">
                  {/* Filter pills */}
                  <div className="flex flex-wrap gap-1 border-b px-2.5 py-2">
                    {(
                      [
                        {
                          key: "all" as const,
                          label: t("pages.filterAll", { count: allPages.length }),
                          show: true,
                        },
                        {
                          key: "pending" as const,
                          label: t("pages.filterPending", {
                            count: pdfState.pendingCount + pdfState.failedCount,
                          }),
                          show: pdfState.pendingCount + pdfState.failedCount > 0,
                        },
                        {
                          key: "low_confidence" as const,
                          label: t("pages.filterLowConfidence", {
                            count: pdfState.lowConfidencePageCount,
                          }),
                          show: pdfState.lowConfidencePageCount > 0,
                        },
                        {
                          key: "corrected" as const,
                          label: t("pages.filterCorrected", { count: pdfState.correctedCount }),
                          show: pdfState.correctedCount > 0,
                        },
                        {
                          key: "failed" as const,
                          label: t("pages.filterFailed", { count: pdfState.failedCount }),
                          show: pdfState.failedCount > 0,
                        },
                      ] as const
                    )
                      .filter((item) => item.show)
                      .map((item) => (
                        <button
                          key={item.key}
                          type="button"
                          onClick={() => setPageFilter(item.key)}
                          className={cn(
                            "rounded-full border px-2 py-0.5 text-[11px] transition-colors focus-visible:outline-2 focus-visible:outline-ring",
                            pageFilter === item.key
                              ? "border-primary bg-primary text-primary-foreground"
                              : "border-border bg-background text-muted-foreground hover:text-foreground",
                          )}
                        >
                          {item.label}
                        </button>
                      ))}
                  </div>

                  {/* Mobile horizontal page strip + prev/next */}
                  <div className="flex items-center gap-1.5 overflow-x-auto px-2.5 py-1.5 lg:hidden">
                    <Button
                      type="button"
                      variant="outline"
                      size="icon-sm"
                      className="size-7 shrink-0"
                      disabled={prevPageNumber === null}
                      aria-label={t("pages.prevPage")}
                      onClick={() => prevPageNumber !== null && requestPageChange(prevPageNumber)}
                    >
                      <ChevronLeft className="size-3.5" />
                    </Button>
                    <div className="flex min-w-0 flex-1 items-center gap-1 overflow-x-auto">
                      {filteredPages.map((item) => {
                        const active = item.pageNumber === selectedPage;
                        return (
                          <button
                            key={item.pageNumber}
                            type="button"
                            aria-current={active ? "page" : undefined}
                            aria-label={t("pages.selectPageAria", { page: item.pageNumber })}
                            onClick={() => requestPageChange(item.pageNumber)}
                            className={cn(
                              "flex shrink-0 items-center gap-1 rounded-md border px-2 py-1 text-xs tabular-nums transition-colors",
                              active
                                ? "border-primary bg-primary/10 font-medium text-primary"
                                : "border-border bg-background text-muted-foreground hover:text-foreground",
                            )}
                          >
                            <span>{t("pages.pageShort", { page: item.pageNumber })}</span>
                            {item.lowConfidenceCount > 0 && (
                              <span
                                className="size-1.5 rounded-full bg-amber-500"
                                aria-hidden="true"
                              />
                            )}
                            {item.status === "failed" && (
                              <span
                                className="size-1.5 rounded-full bg-destructive"
                                aria-hidden="true"
                              />
                            )}
                          </button>
                        );
                      })}
                    </div>
                    <Button
                      type="button"
                      variant="outline"
                      size="icon-sm"
                      className="size-7 shrink-0"
                      disabled={nextPageNumber === null}
                      aria-label={t("pages.nextPage")}
                      onClick={() => nextPageNumber !== null && requestPageChange(nextPageNumber)}
                    >
                      <ChevronRight className="size-3.5" />
                    </Button>
                  </div>

                  {/* Desktop vertical page list */}
                  <div className="hidden min-h-0 flex-1 overflow-y-auto lg:block">
                    {filteredPages.length === 0 ? (
                      <div className="flex flex-col items-center justify-center gap-2 px-3 py-8 text-center text-xs text-muted-foreground">
                        <span>{t("pages.emptyFilter")}</span>
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          onClick={() => setPageFilter("all")}
                        >
                          {t("pages.showAllPages")}
                        </Button>
                      </div>
                    ) : (
                      <ul className="divide-y divide-border/50">
                        {filteredPages.map((item) => {
                          const active = item.pageNumber === selectedPage;
                          return (
                            <li key={item.pageNumber}>
                              <button
                                type="button"
                                aria-current={active ? "page" : undefined}
                                aria-label={t("pages.selectPageAria", { page: item.pageNumber })}
                                onClick={() => requestPageChange(item.pageNumber)}
                                className={cn(
                                  "flex w-full flex-col gap-1 px-3 py-2 text-left transition-colors focus-visible:outline-2 focus-visible:outline-ring",
                                  active
                                    ? "bg-primary/10 text-foreground"
                                    : "hover:bg-muted/50 text-foreground/90",
                                )}
                              >
                                <div className="flex items-center justify-between gap-1.5">
                                  <span className="text-xs font-medium tabular-nums">
                                    {t("pages.pageLabel", { page: item.pageNumber })}
                                  </span>
                                  <Badge
                                    variant="outline"
                                    className={cn(
                                      "px-1.5 py-0 text-[10px] font-normal",
                                      pageStatusBadgeClass(item.status),
                                    )}
                                  >
                                    {item.status === "recognizing" && (
                                      <Loader2 className="mr-0.5 size-2.5 motion-safe:animate-spin" />
                                    )}
                                    <span>{pageStatusLabel(t, item.status)}</span>
                                  </Badge>
                                </div>
                                <p className="line-clamp-1 text-[11px] text-muted-foreground">
                                  {item.status === "skipped"
                                    ? t("pages.skippedPreview")
                                    : item.preview.trim() || t("pages.emptyPreview")}
                                </p>
                                {(item.lowConfidenceCount > 0 || item.needsTextSync) && (
                                  <div className="flex flex-wrap items-center gap-1">
                                    {item.lowConfidenceCount > 0 && (
                                      <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-medium text-amber-800 dark:text-amber-200">
                                        {t("pages.lowConfCountBadge", {
                                          count: item.lowConfidenceCount,
                                        })}
                                      </span>
                                    )}
                                    {item.needsTextSync && (
                                      <span className="rounded bg-sky-500/15 px-1.5 py-0.5 text-[10px] text-sky-700 dark:text-sky-300">
                                        {t("pages.unsyncedBadge")}
                                      </span>
                                    )}
                                  </div>
                                )}
                              </button>
                            </li>
                          );
                        })}
                      </ul>
                    )}
                  </div>
                </aside>

                {/* Right side-by-side workspace */}
                <div className="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden">
                  {/* Page toolbar */}
                  <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b bg-background px-3 py-2">
                    <div className="flex items-center gap-1.5">
                      <Button
                        type="button"
                        variant="outline"
                        size="icon-sm"
                        className="hidden size-7 lg:inline-flex"
                        disabled={prevPageNumber === null}
                        aria-label={t("pages.prevPage")}
                        title={t("pages.prevPage")}
                        onClick={() => prevPageNumber !== null && requestPageChange(prevPageNumber)}
                      >
                        <ChevronLeft className="size-3.5" />
                      </Button>
                      <span className="text-sm font-medium tabular-nums">
                        {selectedPage !== null
                          ? t("pages.pageLabel", { page: selectedPage })
                          : ""}
                      </span>
                      {selectedPage !== null && (
                        <Badge
                          variant="outline"
                          className={cn(
                            "px-1.5 py-0 text-[11px] font-normal",
                            pageStatusBadgeClass(currentPageStatus),
                          )}
                        >
                          {pageStatusLabel(t, currentPageStatus)}
                        </Badge>
                      )}
                      {currentPageStatus === "corrected" && (
                        <Badge
                          variant="outline"
                          className="hidden gap-1 border-emerald-500/40 bg-emerald-500/10 px-1.5 py-0 text-[11px] font-normal text-emerald-700 sm:inline-flex dark:text-emerald-300"
                        >
                          <ShieldCheck className="size-3" />
                          <span>{t("editor.protectedManualBadge")}</span>
                        </Badge>
                      )}
                      <Button
                        type="button"
                        variant="outline"
                        size="icon-sm"
                        className="hidden size-7 lg:inline-flex"
                        disabled={nextPageNumber === null}
                        aria-label={t("pages.nextPage")}
                        title={t("pages.nextPage")}
                        onClick={() => nextPageNumber !== null && requestPageChange(nextPageNumber)}
                      >
                        <ChevronRight className="size-3.5" />
                      </Button>
                    </div>

                    {/* Mobile view switcher */}
                    <div className="lg:hidden">
                      <DistillSegmented<MobilePaneMode>
                        value={mobilePane}
                        onChange={setMobilePane}
                        options={[
                          { value: "split", label: t("viewer.mobileTabSplit") },
                          { value: "image", label: t("viewer.mobileTabImage") },
                          { value: "text", label: t("viewer.mobileTabText") },
                        ]}
                      />
                    </div>

                    {/* Single-page quick actions */}
                    <div className="flex flex-wrap items-center gap-1.5">
                      {selectedPage !== null && (
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          disabled={isBusy || runActive || modelBusy}
                          onClick={handleRequestReOcrCurrentPage}
                        >
                          <FileScan className="size-3.5" />
                          <span>{t("editor.reOcrPage")}</span>
                        </Button>
                      )}
                      <Button
                        type="button"
                        variant="ghost"
                        size="xs"
                        disabled={!draftText}
                        onClick={() => void handleCopyPageText()}
                      >
                        <Copy className="size-3.5" />
                        <span className="hidden sm:inline">{t("editor.copyPageText")}</span>
                      </Button>
                    </div>
                  </div>

                  {/* Side-by-side split pane: Original Page Image + Proofreading Text Editor */}
                  <div className="grid min-h-0 flex-1 grid-cols-1 divide-y overflow-hidden lg:grid-cols-2 lg:divide-x lg:divide-y-0">
                    {/* Original Page Image Pane */}
                    <section
                      aria-label={t("viewer.originalPaneTitle")}
                      className={cn(
                        "flex min-h-0 flex-col overflow-hidden bg-muted/25",
                        mobilePane === "text" && "hidden lg:flex",
                      )}
                    >
                      <div className="flex shrink-0 items-center justify-between gap-2 border-b bg-background/70 px-3 py-1.5 text-xs">
                        <span className="font-medium text-muted-foreground">
                          {t("viewer.originalPaneTitle")}
                        </span>
                        {effectiveOriginalAvailable && (
                          <div className="flex items-center gap-1">
                            {lowConfidenceEntries.some((e) => e.boxes.length > 0) && (
                              <Button
                                type="button"
                                variant="ghost"
                                size="xs"
                                className="h-6 px-1.5 text-[11px]"
                                onClick={() => setShowBoxes((prev) => !prev)}
                              >
                                {showBoxes ? (
                                  <EyeOff className="size-3" />
                                ) : (
                                  <Eye className="size-3" />
                                )}
                                <span className="hidden sm:inline">
                                  {showBoxes
                                    ? t("viewer.toggleBoxesHide")
                                    : t("viewer.toggleBoxesShow")}
                                </span>
                              </Button>
                            )}
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              className="size-6"
                              disabled={zoomPercent === null}
                              aria-label={t("viewer.zoomOut")}
                              title={t("viewer.zoomOut")}
                              onClick={handleZoomOut}
                            >
                              <ZoomOut className="size-3.5" />
                            </Button>
                            <button
                              type="button"
                              aria-label={t("viewer.zoomReset")}
                              title={t("viewer.zoomReset")}
                              onClick={() => setZoomPercent(null)}
                              className="min-w-[3rem] rounded px-1 py-0.5 text-center text-[11px] tabular-nums text-muted-foreground hover:bg-muted hover:text-foreground"
                            >
                              {zoomPercent === null ? t("viewer.zoomFit") : `${zoomPercent}%`}
                            </button>
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              className="size-6"
                              disabled={zoomPercent === ZOOM_STEPS[ZOOM_STEPS.length - 1]}
                              aria-label={t("viewer.zoomIn")}
                              title={t("viewer.zoomIn")}
                              onClick={handleZoomIn}
                            >
                              <ZoomIn className="size-3.5" />
                            </Button>
                          </div>
                        )}
                      </div>

                      <div className="flex min-h-0 flex-1 items-start justify-center overflow-auto p-3">
                        {!effectiveOriginalAvailable ? (
                          <div className="my-auto flex max-w-sm flex-col items-center gap-3 rounded-lg border border-dashed bg-background/80 p-6 text-center">
                            <FileWarning className="size-8 text-amber-600 dark:text-amber-400" />
                            <div className="space-y-1">
                              <p className="text-sm font-medium">
                                {t("original.missingImageTitle")}
                              </p>
                              <p className="text-xs text-muted-foreground">
                                {t("original.missingImageDesc")}
                              </p>
                            </div>
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              disabled={isBusy}
                              onClick={openAttachOriginalPicker}
                            >
                              {busyAction === "attach" ? (
                                <Loader2 className="size-4 motion-safe:animate-spin" />
                              ) : (
                                <Upload className="size-4" />
                              )}
                              <span>
                                {busyAction === "attach"
                                  ? t("original.attaching")
                                  : t("original.attachButton")}
                              </span>
                            </Button>
                          </div>
                        ) : imageLoading ? (
                          <div className="my-auto flex flex-col items-center gap-2 text-xs text-muted-foreground">
                            <Loader2 className="size-5 motion-safe:animate-spin" />
                            <span>{t("viewer.loadingImage")}</span>
                          </div>
                        ) : imageError ? (
                          <div className="my-auto flex max-w-sm flex-col items-center gap-2.5 text-center">
                            <AlertTriangle className="size-6 text-destructive" />
                            <p className="text-xs font-medium">{t("viewer.imageLoadFailed")}</p>
                            <p className="text-[11px] text-muted-foreground">{imageError}</p>
                            <Button
                              type="button"
                              variant="outline"
                              size="xs"
                              onClick={() => setImageReloadNonce((n) => n + 1)}
                            >
                              <RefreshCw className="size-3" />
                              <span>{t("viewer.retryImage")}</span>
                            </Button>
                          </div>
                        ) : imageObjectUrl && selectedPage !== null ? (
                          <div
                            className="relative inline-block overflow-hidden rounded border bg-white shadow-sm"
                            style={
                              zoomPercent === null
                                ? { width: "100%" }
                                : { width: `${zoomPercent}%`, maxWidth: "none" }
                            }
                          >
                            <img
                              src={imageObjectUrl}
                              alt={t("viewer.imageAlt", { page: selectedPage })}
                              className="block h-auto w-full select-none"
                              draggable={false}
                            />
                            {showBoxes &&
                              lowConfidenceEntries.flatMap((entry) =>
                                entry.boxes.map((box, boxIdx) => {
                                  const left = clamp01(box.left) * 100;
                                  const top = clamp01(box.top) * 100;
                                  const width = Math.max(
                                    1,
                                    (clamp01(box.right) - clamp01(box.left)) * 100,
                                  );
                                  const height = Math.max(
                                    1,
                                    (clamp01(box.bottom) - clamp01(box.top)) * 100,
                                  );
                                  const isFocused = focusedLowConfLine === box.lineIndex;
                                  const percent = Math.round(clamp01(box.confidence) * 100);
                                  return (
                                    <button
                                      key={`${box.lineIndex}-${boxIdx}`}
                                      type="button"
                                      aria-label={t("viewer.boxAria", {
                                        line: box.lineIndex + 1,
                                        percent,
                                      })}
                                      title={t("viewer.boxAria", {
                                        line: box.lineIndex + 1,
                                        percent,
                                      })}
                                      onClick={() => focusLowConfidenceLine(box.lineIndex)}
                                      style={{
                                        left: `${left}%`,
                                        top: `${top}%`,
                                        width: `${width}%`,
                                        height: `${height}%`,
                                      }}
                                      className={cn(
                                        "absolute rounded-[2px] border transition-colors focus-visible:outline-2 focus-visible:outline-amber-600",
                                        isFocused
                                          ? "border-2 border-amber-600 bg-amber-400/35 ring-2 ring-amber-500/60"
                                          : "border-amber-500/90 bg-amber-400/20 hover:bg-amber-400/30",
                                      )}
                                    />
                                  );
                                }),
                              )}
                          </div>
                        ) : null}
                      </div>
                    </section>

                    {/* Right Proofreading Text Pane */}
                    <section
                      aria-label={t("viewer.textPaneTitle")}
                      className={cn(
                        "flex min-h-0 flex-col overflow-hidden bg-background",
                        mobilePane === "image" && "hidden lg:flex",
                      )}
                    >
                      <div className="flex shrink-0 items-center justify-between gap-2 border-b bg-background/70 px-3 py-1.5 text-xs">
                        <div className="flex items-center gap-2">
                          <span className="font-medium text-muted-foreground">
                            {t("viewer.textPaneTitle")}
                          </span>
                          {isDirty && (
                            <Badge
                              variant="outline"
                              className="border-amber-500/40 bg-amber-500/10 px-1.5 py-0 text-[10px] font-normal text-amber-800 dark:text-amber-200"
                            >
                              {t("editor.unsavedBadge")}
                            </Badge>
                          )}
                        </div>
                        <span className="tabular-nums text-[11px] text-muted-foreground">
                          {formatCharCount(draftText.length, isZh)} ·{" "}
                          {t("editor.lineCount", { count: currentLineCount })}
                        </span>
                      </div>

                      {pageDetailQuery.isLoading && !pageDetail ? (
                        <div className="flex flex-1 flex-col items-center justify-center gap-2 p-6 text-xs text-muted-foreground">
                          <Loader2 className="size-5 motion-safe:animate-spin" />
                          <span>{t("editor.loadingPage")}</span>
                        </div>
                      ) : pageDetailQuery.isError && !pageDetail ? (
                        <div className="flex flex-1 flex-col items-center justify-center gap-2.5 p-6 text-center">
                          <AlertTriangle className="size-5 text-destructive" />
                          <p className="text-xs font-medium">{t("editor.loadPageFailed")}</p>
                          <p className="text-[11px] text-muted-foreground">
                            {formatPdfApiError(t, pageDetailQuery.error)}
                          </p>
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            onClick={() => void pageDetailQuery.refetch()}
                          >
                            <RefreshCw className="size-3" />
                            <span>{t("common.retry")}</span>
                          </Button>
                        </div>
                      ) : (
                        <div className="flex min-h-0 flex-1 flex-col gap-2 overflow-y-auto p-3">
                          {/* Page state notices */}
                          {isCurrentPageRecognizing && (
                            <div
                              role="status"
                              className="flex items-center gap-2 rounded-md border border-primary/35 bg-primary/5 px-2.5 py-2 text-xs text-primary"
                            >
                              <Loader2 className="size-3.5 shrink-0 motion-safe:animate-spin" />
                              <span>{t("editor.recognizingNotice")}</span>
                            </div>
                          )}

                          {currentPageStatus === "failed" && (
                            <div
                              role="alert"
                              className="flex items-start gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-2.5 py-2 text-xs text-destructive"
                            >
                              <XCircle className="mt-0.5 size-3.5 shrink-0" />
                              <span>{t("editor.failedNotice")}</span>
                            </div>
                          )}

                          {currentPageStatus === "skipped" && (
                            <div
                              role="status"
                              className="flex items-start gap-2 rounded-md border bg-muted/40 px-2.5 py-2 text-xs text-muted-foreground"
                            >
                              <SkipForward className="mt-0.5 size-3.5 shrink-0" />
                              <span>{t("editor.skippedNotice")}</span>
                            </div>
                          )}

                          {/* Remote update warning while user has unsaved local edits */}
                          {remotePageChanged && !conflictState && (
                            <div
                              role="alert"
                              className="space-y-1 rounded-md border border-amber-500/45 bg-amber-500/10 px-2.5 py-2 text-xs text-amber-900 dark:text-amber-100"
                            >
                              <p className="font-medium">
                                {t("conflict.remoteChangedWhileEditingTitle")}
                              </p>
                              <p className="text-[11px] opacity-90">
                                {t("conflict.remoteChangedWhileEditingDesc")}
                              </p>
                            </div>
                          )}

                          {/* Explicit 409 Concurrency Conflict Resolution Panel */}
                          {conflictState && (
                            <div
                              role="alert"
                              className="space-y-2.5 rounded-lg border border-destructive/45 bg-destructive/5 p-3 text-xs"
                            >
                              <div className="space-y-1">
                                <p className="flex items-center gap-1.5 font-medium text-destructive">
                                  <AlertTriangle className="size-4 shrink-0" />
                                  <span>{t("conflict.panelTitle")}</span>
                                </p>
                                <p className="text-foreground/90">
                                  {conflictState.currentPage && selectedPage !== null
                                    ? t("conflict.panelPageDesc", {
                                        page: selectedPage,
                                        pageRev: conflictState.currentPage.revision,
                                        matRev: conflictState.latestMaterialRevision,
                                      })
                                    : t("conflict.panelMaterialDesc", {
                                        matRev: conflictState.latestMaterialRevision,
                                      })}
                                </p>
                              </div>

                              {conflictState.currentPage && (
                                <div className="grid gap-2 sm:grid-cols-2">
                                  <div className="space-y-1">
                                    <p className="text-[11px] font-medium text-muted-foreground">
                                      {t("conflict.serverLatestLabel", {
                                        status: pageStatusLabel(
                                          t,
                                          conflictState.currentPage.status,
                                        ),
                                      })}
                                    </p>
                                    <pre className="max-h-28 overflow-auto whitespace-pre-wrap break-words rounded border bg-background p-2 font-sans text-[11px]">
                                      {conflictState.currentPage.text || t("conflict.emptyText")}
                                    </pre>
                                  </div>
                                  <div className="space-y-1">
                                    <p className="text-[11px] font-medium text-muted-foreground">
                                      {t("conflict.localDraftLabel")}
                                    </p>
                                    <pre className="max-h-28 overflow-auto whitespace-pre-wrap break-words rounded border bg-background p-2 font-sans text-[11px]">
                                      {draftText || t("conflict.emptyText")}
                                    </pre>
                                  </div>
                                </div>
                              )}

                              <div className="flex flex-wrap items-center gap-2">
                                <Button
                                  type="button"
                                  variant="outline"
                                  size="xs"
                                  disabled={isBusy}
                                  onClick={handleAdoptConflictServer}
                                >
                                  {t("conflict.adoptServer")}
                                </Button>
                                <Button
                                  type="button"
                                  variant="default"
                                  size="xs"
                                  disabled={isBusy}
                                  onClick={() => void handleOverwriteConflictWithMine()}
                                >
                                  {busyAction === "save" && (
                                    <Loader2 className="size-3 motion-safe:animate-spin" />
                                  )}
                                  <span>{t("conflict.overwriteWithMine")}</span>
                                </Button>
                              </div>
                            </div>
                          )}

                          {/* Low-confidence lines navigator */}
                          {lowConfidenceEntries.length > 0 && (
                            <div className="space-y-1.5 rounded-md border border-amber-500/40 bg-amber-500/10 px-2.5 py-2 text-xs">
                              <div className="flex flex-wrap items-center justify-between gap-2">
                                <div className="space-y-0.5">
                                  <p className="font-medium text-amber-900 dark:text-amber-100">
                                    {t("editor.lowConfTitle", {
                                      count: lowConfidenceEntries.length,
                                    })}
                                  </p>
                                  <p className="text-[11px] text-amber-800/90 dark:text-amber-200/90">
                                    {lineCountShifted
                                      ? t("editor.lineCountShiftedNote")
                                      : t("editor.lowConfHint")}
                                  </p>
                                </div>
                                <Button
                                  type="button"
                                  variant="outline"
                                  size="xs"
                                  onClick={jumpToNextLowConfidenceLine}
                                >
                                  {t("editor.nextLowConf")}
                                </Button>
                              </div>

                              <div className="flex flex-wrap gap-1">
                                {lowConfidenceEntries.map((entry) => {
                                  const active = focusedLowConfLine === entry.lineIndex;
                                  const label =
                                    entry.confidence !== null
                                      ? t("editor.lowConfLineChipPercent", {
                                          line: entry.lineIndex + 1,
                                          percent: Math.round(clamp01(entry.confidence) * 100),
                                        })
                                      : t("editor.lowConfLineChip", {
                                          line: entry.lineIndex + 1,
                                        });
                                  return (
                                    <button
                                      key={entry.lineIndex}
                                      type="button"
                                      onClick={() => focusLowConfidenceLine(entry.lineIndex)}
                                      className={cn(
                                        "rounded border px-1.5 py-0.5 text-[11px] tabular-nums transition-colors focus-visible:outline-2 focus-visible:outline-ring",
                                        active
                                          ? "border-amber-600 bg-amber-500 text-white dark:bg-amber-500 dark:text-amber-950"
                                          : "border-amber-500/40 bg-background text-amber-900 hover:bg-amber-500/20 dark:text-amber-100",
                                      )}
                                    >
                                      {label}
                                    </button>
                                  );
                                })}
                              </div>
                            </div>
                          )}

                          {/* Proofreading Textarea */}
                          <Textarea
                            ref={textareaRef}
                            value={draftText}
                            disabled={isCurrentPageRecognizing || busyAction === "save"}
                            aria-label={t("editor.textareaLabel", { page: selectedPage ?? 0 })}
                            placeholder={t("editor.textareaPlaceholder")}
                            onChange={(event) => {
                              setDraftText(event.target.value);
                              pendingReceiptRef.current = null;
                            }}
                            onKeyDown={(event) => {
                              if (
                                (event.ctrlKey || event.metaKey) &&
                                event.key.toLowerCase() === "s"
                              ) {
                                event.preventDefault();
                                if (!isBusy && !isCurrentPageRecognizing && selectedPage !== null) {
                                  void executeSaveProofread({ status: "corrected" });
                                }
                              }
                            }}
                            className="min-h-[220px] flex-1 resize-none font-sans text-sm leading-relaxed"
                          />

                          {/* Editor footer actions */}
                          <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 pt-1">
                            <div className="flex flex-wrap items-center gap-1.5">
                              {isDirty && (
                                <Button
                                  type="button"
                                  variant="ghost"
                                  size="xs"
                                  disabled={isBusy}
                                  onClick={handleResetDraft}
                                >
                                  <RotateCcw className="size-3.5" />
                                  <span>{t("editor.resetDraft")}</span>
                                </Button>
                              )}
                              <Button
                                type="button"
                                variant="outline"
                                size="xs"
                                disabled={isBusy || isCurrentPageRecognizing || selectedPage === null}
                                onClick={handleMarkSkippedClick}
                              >
                                <SkipForward className="size-3.5" />
                                <span>{t("editor.markSkipped")}</span>
                              </Button>
                            </div>

                            <Button
                              type="button"
                              variant="default"
                              size="sm"
                              disabled={
                                isBusy ||
                                isCurrentPageRecognizing ||
                                selectedPage === null ||
                                (!isDirty && currentPageStatus === "corrected" && !conflictState)
                              }
                              onClick={() => void executeSaveProofread({ status: "corrected" })}
                            >
                              {busyAction === "save" ? (
                                <Loader2 className="size-4 motion-safe:animate-spin" />
                              ) : (
                                <Save className="size-4" />
                              )}
                              <span>
                                {busyAction === "save"
                                  ? t("editor.saving")
                                  : t("editor.saveProofread")}
                              </span>
                            </Button>
                          </div>
                        </div>
                      )}
                    </section>
                  </div>
                </div>
              </>
            ) : null}
          </div>
        </DialogContent>
      </Dialog>
    </>
  );
}

export default DistillPdfProofreadDialog;
