import * as React from "react";
import { useBlocker, useNavigate } from "react-router";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ArrowLeft,
  BookOpen,
  ChevronDown,
  ChevronRight,
  Copy,
  Eye,
  History,
  Loader2,
  MoreHorizontal,
  Plus,
  RefreshCw,
  RotateCcw,
  Save,
  Settings,
  Square,
  Trash2,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { SettingsSyncNotice } from "~/components/settings-pending";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import { WEB_SESSION_CHANGED_EVENT } from "~/services/api";
import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import { SettingsSegmented } from "@overlay/components/settings/settings-ui";
import {
  createDistillOperationId,
  distillApi,
  isDistillJobActive,
  isDistillJobAttention,
} from "@overlay/lib/distill";
import {
  buildTrialModelSelection,
  describeTrialModel,
  isTrialSelectionSiwc,
  trialModelSelectionToChoice,
} from "@overlay/lib/distill-trial";
import type {
  DistillConfig,
  DistillJobBrief,
  DistillMergeSourceSpec,
  DistillMergeTargetContext,
  DistillStyleSummary,
  DistillWorkspaceTab,
} from "@overlay/lib/distill-types";
import {
  acceptMonotonicForgeSession,
  acknowledgeForgeLocalStorageNotice,
  assessForgeStep,
  bindForgeClientScope,
  clearAllForgeLocalCopies,
  createEmptyForgeAnchor,
  createEmptyForgeDraft,
  createEmptyForgeWorkCopy,
  deleteForgeLocalCopy,
  FORGE_EMPTY_POLL_HEARTBEAT_EVERY,
  FORGE_QUERY_KEYS,
  flushLocalForgeDraft,
  forgeApi,
  formatForgeError,
  formatForgeErrorCode,
  getBoundForgeInstanceId,
  getForgeStorageStatus,
  getForgeWriteEpoch,
  hasAcknowledgedForgeLocalStorageNotice,
  hasMeaningfulForgeDraft,
  isForgeCapabilityUnsupportedError,
  isForgeInstanceChangedError,
  isForgeLiveEndedError,
  isForgeMethod,
  isForgeProjectionChangedError,
  isForgeRestoreGenerationError,
  isForgeRevisionConflictError,
  isForgeSessionNotFoundError,
  isForgeSessionRunning,
  isForgeStepActive,
  isForgeUnconfirmedError,
  isForgeUnsupportedError,
  isNetworkTransportError,
  isStepContentLoaded,
  listForgeLocalCopies,
  mergeForgeStepsMonotonic,
  migrateLegacyForgeDraft,
  onForgeAuthReset,
  onForgePeerCopyChange,
  onForgeStorageStatusChange,
  readLocalForgeDraft,
  readLocalForgeLostOp,
  resolveForgeActions,
  resolveForgeErrorPresentation,
  resolveForgeMethodStatusPollInterval,
  scheduleLocalForgeDraft,
  shouldRefreshForgeSessionOnEmptyDelta,
  writeLastDistillSurface,
  writeLocalForgeDraft,
  writeLocalForgeLostOp,
  type ForgeAction,
  type ForgeAnchor,
  type ForgeClientContext,
  type ForgeCommand,
  type ForgeDictionary,
  type ForgeDraft,
  type ForgeErrorText,
  type ForgeFreshness,
  type ForgeLiveTail,
  type ForgeLocalCopyEntry,
  type ForgeMethod,
  type ForgeMethodStatus,
  type ForgeMissingTarget,
  type ForgePreview,
  type ForgeProjection,
  type ForgeReceipt,
  type ForgeSession,
  type ForgeStep,
  type ForgeStorageStatus,
  type ForgeSummary,
  type ForgeWorkBindings,
  type ForgeWorkCopy,
  type PersistedForgeDraftOp,
  type PersistedForgeLostOp,
} from "@overlay/lib/distill-session";
import {
  DistillForgeGrid,
  DistillForgeMethodRow,
  forgeMethodName,
} from "@overlay/routes/DistillForgeGrid";
import { ForgeWorkbench } from "./forge-workbench";

const POLL_BASE_MS = 1_500;
const POLL_MAX_BACKOFF_MS = 8_000;
const DRAFT_AUTOSAVE_MS = 650;
const FRESHNESS_DEBOUNCE_MS = 450;
const PRIMARY_BTN_CLASS = "bg-primary text-[var(--primary-foreground)]! hover:bg-primary/90";
const TOUCH_BTN_CLASS = "min-h-10 sm:min-h-8";
const TOUCH_ICON_CLASS = "min-h-10 min-w-10 sm:min-h-8 sm:min-w-8";
const EMPTY_STRING_LIST: readonly string[] = [];

type StreamChoice = "follow" | "on" | "off";
type RecordScope = "all" | "method" | "trash";
type RightPaneKind =
  | "preview"
  | "models"
  | "history"
  | "process"
  | "conflict"
  | "unconfirmed"
  | "localCopies"
  | "liveTail"
  | null;

interface ConflictState {
  localDraft: ForgeDraft;
  baseRevision: number;
  remoteSession: ForgeSession;
}

interface PreviewPaneState {
  preview: ForgePreview;
  sourceAction: ForgeAction;
}

interface FlushResult {
  ok: boolean;
  sessionId: string | null;
  revision: number;
  restoreGeneration: string | null;
  reason?: "empty" | "conflict" | "restore_generation" | "instance_changed" | "error";
}

function isDocumentVisible(): boolean {
  return typeof document === "undefined" || document.visibilityState === "visible";
}

function isBrowserOnline(): boolean {
  return typeof navigator === "undefined" || navigator.onLine !== false;
}

function formatRelativeOrShortTime(ts: number, isZh: boolean, justNowLabel: string): string {
  if (!ts) return "";
  const diffSec = Math.floor((Date.now() - ts) / 1000);
  if (diffSec >= 0 && diffSec < 60) return justNowLabel;
  if (diffSec >= 60 && diffSec < 3600) {
    const mins = Math.floor(diffSec / 60);
    return isZh ? `${mins} 分钟前` : `${mins}m ago`;
  }
  try {
    return new Intl.DateTimeFormat(isZh ? "zh-CN" : "en-US", {
      month: "numeric",
      day: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    }).format(new Date(ts));
  } catch {
    return "";
  }
}

function useMediaQuery(query: string): boolean {
  const [matches, setMatches] = React.useState(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") return false;
    return window.matchMedia(query).matches;
  });

  React.useEffect(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") return;
    const mql = window.matchMedia(query);
    setMatches(mql.matches);
    const handler = (event: MediaQueryListEvent) => setMatches(event.matches);
    mql.addEventListener("change", handler);
    return () => mql.removeEventListener("change", handler);
  }, [query]);

  return matches;
}

/** Tracks mobile virtual-keyboard viewport height so the fixed action bar stays reachable. */
function useVisualViewportHeight(): number | null {
  const [height, setHeight] = React.useState<number | null>(null);
  React.useEffect(() => {
    if (typeof window === "undefined" || !window.visualViewport) return;
    const vv = window.visualViewport;
    const update = () => {
      // Only pin explicit height when visualViewport is noticeably smaller than layout viewport (keyboard open).
      if (window.innerHeight - vv.height > 80) {
        setHeight(Math.round(vv.height));
      } else {
        setHeight(null);
      }
    };
    update();
    vv.addEventListener("resize", update);
    vv.addEventListener("scroll", update);
    return () => {
      vv.removeEventListener("resize", update);
      vv.removeEventListener("scroll", update);
    };
  }, []);
  return height;
}

function selectStepsToHydrate(
  method: ForgeMethod,
  draft: ForgeDraft,
  steps: readonly ForgeStep[],
  selectedStepId: string | null,
): string[] {
  const wanted = new Set<string>();
  const maybeAdd = (step: ForgeStep | undefined) => {
    if (step && !isStepContentLoaded(step) && !isForgeStepActive(step.status)) {
      wanted.add(step.id);
    }
  };

  if (draft.resultId) maybeAdd(steps.find((s) => s.id === draft.resultId));
  if (draft.analysisId) maybeAdd(steps.find((s) => s.id === draft.analysisId));
  if (selectedStepId) maybeAdd(steps.find((s) => s.id === selectedStepId));

  if (method === "blend") {
    const analyses = steps.filter((s) => s.kind === "analyze_blend" && (s.output || s.id === draft.analysisId));
    const runs = new Set(analyses.map((s) => s.runId));
    const prose = steps.filter((s) => s.kind === "extract_prose");
    const latest = prose.at(-1);
    if (latest) runs.add(latest.runId);
    const referenced = new Set(analyses.flatMap((s) => s.proseStepIds ?? []));
    for (const step of prose) {
      if (runs.has(step.runId)) step.proseStepIds?.forEach((id) => referenced.add(id));
    }
    for (const step of prose) {
      if ((runs.has(step.runId) || referenced.has(step.id)) && ["done", "partial"].includes(step.status)) {
        maybeAdd(step);
      }
    }
  }

  if (method === "heart") {
    for (const step of steps) {
      if (
        step.kind === "explore" ||
        step.kind === "compose" ||
        step.kind === "edit" ||
        step.kind === "apply"
      ) {
        maybeAdd(step);
      }
    }
  }

  const recentRunIds: string[] = [];
  for (let i = steps.length - 1; i >= 0 && recentRunIds.length < 2; i -= 1) {
    const rid = steps[i].runId;
    if (rid && !recentRunIds.includes(rid)) recentRunIds.push(rid);
  }

  let count = 0;
  for (let i = steps.length - 1; i >= 0 && count < 16; i -= 1) {
    const step = steps[i];
    if (recentRunIds.includes(step.runId) || step.kind === "edit" || step.kind === "apply") {
      maybeAdd(step);
      count += 1;
    }
  }
  return Array.from(wanted);
}

function sanitizeSuggestedName(raw: string | null | undefined, originalSourceName: string): string | null {
  if (!raw) return null;
  const singleLine = raw.replace(/[\r\n]+/g, " ").trim();
  if (!singleLine) return null;
  const chars = Array.from(singleLine);
  const clipped = chars.slice(0, 12).join("").trim();
  if (!clipped) return null;
  if (originalSourceName && clipped === originalSourceName.trim()) return null;
  return clipped;
}

function computeDefaultSaveName(
  method: ForgeMethod,
  draft: ForgeDraft,
  step: ForgeStep | null,
  work: ForgeWorkCopy,
  isZh: boolean,
): string {
  // User-entered name always takes priority and is never truncated.
  if (work.saveName && work.saveName.trim()) {
    return work.saveName.trim();
  }
  const sourceName = draft.sources[0]?.name?.trim() || step?.original?.name?.trim() || "";
  const suggested = sanitizeSuggestedName(step?.output?.suggestedName, sourceName);
  if (suggested) return suggested;
  const methodLabel = forgeMethodName(method, isZh);
  if (sourceName) return `${sourceName} · ${methodLabel}`;
  return isZh ? `新文风 · ${methodLabel}` : `New Style · ${methodLabel}`;
}

function areStringArraysEqual(a: readonly string[] | null, b: readonly string[] | null): boolean {
  if (a === b) return true;
  if (!a || !b || a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

function areStringRecordsEqual(a: Record<string, string>, b: Record<string, string>): boolean {
  const ak = Object.keys(a);
  const bk = Object.keys(b);
  if (ak.length !== bk.length) return false;
  for (const k of ak) {
    if (a[k] !== b[k]) return false;
  }
  return true;
}

function hasAnyUnsavedWorkEdits(byStep: Record<string, ForgeWorkCopy>): boolean {
  for (const wc of Object.values(byStep)) {
    if (!wc.savedStyleId && (Object.keys(wc.editsByBlock).length > 0 || wc.selectedIds !== null ||
        wc.originalFormat || wc.saveName?.trim())) return true;
    if (wc.approvedIds.length || wc.transferIds.length || wc.retestTaskIds !== null) return true;
    if (wc.pendingComment.trim().length > 0) return true;
  }
  return false;
}

function copyDraftAsPlainText(draft: ForgeDraft, projection: ForgeProjection | null, byStep?: Record<string, ForgeWorkCopy>): string {
  const parts: string[] = [];
  if (projection?.style?.blocks.length) {
    for (const b of projection.style.blocks) {
      if (b.content.trim()) {
        parts.push(b.title ? `${b.title}\n${b.content}` : b.content);
      }
    }
  }
  for (const work of Object.values(byStep ?? {})) {
    parts.push(...Object.values(work.editsByBlock).filter(Boolean));
    if (work.pendingComment.trim()) parts.push(work.pendingComment);
  }
  for (const source of draft.sources) {
    if (source.text?.trim()) parts.push(source.text);
  }
  if (draft.title.trim()) parts.push(draft.title.trim());
  if (draft.intent.trim()) parts.push(draft.intent.trim());
  if (draft.keep.trim()) parts.push(draft.keep.trim());
  if (draft.direction.trim()) parts.push(draft.direction.trim());
  if (draft.feedback.trim()) parts.push(draft.feedback.trim());
  return parts.join("\n\n").trim();
}

export interface ForgeShellProps {
  method: ForgeMethod;
  sessionId: string | null;
  stepId: string | null;
  styles: readonly DistillStyleSummary[];
  config: DistillConfig | null;
  chatPath: string;
  furnaceItemCount: number;
  mergeTarget?: DistillMergeTargetContext | null;
  onClearMergeTarget?: () => void;
  onSelectMethod: (method: ForgeMethod) => void;
  onSessionChange: (next: {
    sessionId: string | null;
    stepId?: string | null;
    method?: ForgeMethod;
    replace?: boolean;
  }) => void;
  onOpenLibrary: () => void;
  onOpenExtract: () => void;
  onOpenFreeBlend: () => void;
  onOpenStyle: (styleId: string, tab?: DistillWorkspaceTab) => void;
  onOpenMerge?: (sources: DistillMergeSourceSpec[]) => void;
  onRefreshStyles: () => Promise<void>;
  onUnsupported?: () => void;
  extractActiveJobs?: readonly DistillJobBrief[];
  renderExtractSource?: () => React.ReactNode;
  renderBlendRatio?: () => React.ReactNode;
  initialSegment?: string | null;
  onSegmentChange?: (segment: string) => void;
  onReturnBack?: () => boolean;
  hasReturnPoint?: boolean;
}

const ForgeElapsedTimer = React.memo(function ForgeElapsedTimer({
  startedAt,
  stepLabel,
  totalChars,
}: {
  startedAt: number | null;
  stepLabel: string;
  totalChars: number;
}) {
  const { t } = useTranslation("distillForge");
  const [elapsedSec, setElapsedSec] = React.useState(0);

  React.useEffect(() => {
    if (startedAt === null) {
      setElapsedSec(0);
      return;
    }
    const tick = () => {
      if (!isDocumentVisible()) return;
      setElapsedSec(Math.max(0, Math.floor((performance.now() - startedAt) / 1000)));
    };
    tick();
    const id = setInterval(tick, 1000);
    return () => clearInterval(id);
  }, [startedAt]);

  return (
    <span className="min-w-0 flex-1 truncate text-foreground">
      {totalChars > 0
        ? t("bar.runningProgress", {
            step: stepLabel,
            chars: totalChars,
            sec: elapsedSec,
          })
        : t("bar.runningWaiting", {
            step: stepLabel,
            sec: elapsedSec,
          })}
    </span>
  );
});

export function ForgeShell({
  method,
  sessionId,
  stepId,
  styles,
  config,
  chatPath,
  furnaceItemCount,
  mergeTarget,
  onClearMergeTarget,
  onSelectMethod,
  onSessionChange,
  onOpenLibrary,
  onOpenExtract,
  onOpenFreeBlend,
  onOpenStyle,
  onOpenMerge,
  onRefreshStyles,
  onUnsupported,
  extractActiveJobs = [],
  renderExtractSource,
  renderBlendRatio,
  initialSegment = null,
  onSegmentChange,
  onReturnBack,
  hasReturnPoint = false,
}: ForgeShellProps) {
  const { t, i18n } = useTranslation("distillForge");
  const navigate = useNavigate();
  const isZh = (i18n.resolvedLanguage ?? i18n.language ?? "").toLowerCase().startsWith("zh");
  const langTag = isZh ? "zh-CN" : "en-US";
  const settings = useSettingsStore((state) => state.settings);
  const settingsStatus = useSettingsStore((state) => state.settingsStatus);
  const queryClient = useQueryClient();

  const isWide = useMediaQuery("(min-width: 768px)");
  const canSideBySideInspector = useMediaQuery("(min-width: 1080px)");
  const visualViewportHeight = useVisualViewportHeight();

  const scrollRef = React.useRef<HTMLDivElement>(null);
  const rightPaneRef = React.useRef<HTMLElement>(null);
  const rightPaneOpenerRef = React.useRef<HTMLElement | null>(null);

  // Narrow-screen 9-grid expanded state (initial empty record expanded; auto-collapses on focus or first result; never fights manual expand).
  const [gridExpanded, setGridExpanded] = React.useState<boolean>(() => !sessionId);
  const manualGridOpenRecordRef = React.useRef<string | null>(null);

  // In-page segment for extract ("source" | "evidence") & blend ("primary" | "ratio")
  const [segment, setSegmentState] = React.useState<string>(() => {
    if (initialSegment) return initialSegment;
    if (method === "extract") return sessionId ? "evidence" : "source";
    if (method === "blend") return "primary";
    return "";
  });

  React.useEffect(() => {
    if (method === "extract") {
      if (sessionId) {
        setSegmentState("evidence");
      } else if (initialSegment === "source" || initialSegment === "evidence") {
        setSegmentState(initialSegment);
      } else {
        setSegmentState("source");
      }
    } else if (method === "blend") {
      if (initialSegment === "primary" || initialSegment === "ratio") {
        setSegmentState(initialSegment);
      } else {
        setSegmentState("primary");
      }
    } else {
      setSegmentState("");
    }
  }, [initialSegment, method, sessionId]);

  const setSegment = React.useCallback(
    (nextSeg: string) => {
      setSegmentState(nextSeg);
      onSegmentChange?.(nextSeg);
    },
    [onSegmentChange],
  );

  // Right inspector pane
  const [rightPane, setRightPaneState] = React.useState<RightPaneKind>(null);
  const [narrowPaneTall, setNarrowPaneTall] = React.useState(false);

  const openRightPane = React.useCallback((pane: RightPaneKind) => {
    if (pane !== null && typeof document !== "undefined" && document.activeElement instanceof HTMLElement) {
      rightPaneOpenerRef.current = document.activeElement;
    }
    setNarrowPaneTall(false);
    setRightPaneState(pane);
  }, []);

  const closeRightPane = React.useCallback(() => {
    setRightPaneState(null);
    setLiveTail(null);
    // closing unconfirmed inspector clears temporary confirmation selections.
    setUnconfirmedSelected(new Set());
    const opener = rightPaneOpenerRef.current;
    rightPaneOpenerRef.current = null;
    if (opener && opener.isConnected) {
      requestAnimationFrame(() => opener.focus({ preventScroll: true }));
    }
  }, []);

  // Esc closes only the active right pane and restores focus.
  React.useEffect(() => {
    if (!rightPane || typeof window === "undefined") return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape" && !event.defaultPrevented) {
        event.preventDefault();
        event.stopPropagation();
        closeRightPane();
      }
    };
    window.addEventListener("keydown", onKeyDown, true);
    return () => window.removeEventListener("keydown", onKeyDown, true);
  }, [closeRightPane, rightPane]);

  // Records list state
  const [recordScope, setRecordScope] = React.useState<RecordScope>("all");
  const [extraByScope, setExtraByScope] = React.useState<Record<RecordScope, ForgeSummary[]>>({
    all: [],
    method: [],
    trash: [],
  });
  const [cursorByScope, setCursorByScope] = React.useState<Record<RecordScope, string | null>>({
    all: null,
    method: null,
    trash: null,
  });
  const [loadingMoreScope, setLoadingMoreScope] = React.useState<RecordScope | null>(null);

  // Step inspection & live tail
  const [expandedStepIds, setExpandedStepIds] = React.useState<Set<string>>(() => new Set());
  const [loadingStepIds, setLoadingStepIds] = React.useState<Set<string>>(() => new Set());
  const [liveTail, setLiveTail] = React.useState<ForgeLiveTail | null>(null);
  const [runStartedAt, setRunStartedAt] = React.useState<number | null>(null);

  // Capability handshake & instance/generation state
  const [clientContext, setClientContext] = React.useState<ForgeClientContext | null>(null);
  const [legacyHostNoCapabilities, setLegacyHostNoCapabilities] = React.useState(false);
  const legacyHostNoCapabilitiesRef = React.useRef(false);
  const [instanceChanged, setInstanceChanged] = React.useState(false);
  const [restoreGenMismatch, setRestoreGenMismatch] = React.useState(false);
  const [forgeUnsupported, setForgeUnsupported] = React.useState(false);
  const [dictionary, setDictionary] = React.useState<ForgeDictionary | null>(null);

  // Storage & multi-tab state
  const [storageStatus, setStorageStatus] = React.useState<ForgeStorageStatus>(() =>
    getForgeStorageStatus(),
  );
  const [showStorageNotice, setShowStorageNotice] = React.useState(false);
  const [peerChangedBanner, setPeerChangedBanner] = React.useState(false);
  const [localCopiesList, setLocalCopiesList] = React.useState<ForgeLocalCopyEntry[]>([]);
  const [strippedSourcesNotice, setStrippedSourcesNotice] = React.useState(false);

  // Server session snapshot & error
  const [serverSession, setServerSession] = React.useState<ForgeSession | null>(null);
  const [sessionLoading, setSessionLoading] = React.useState(false);
  const [sessionError, setSessionError] = React.useState<unknown>(null);
  const [reconnecting, setReconnecting] = React.useState(false);
  const [expandedErrorKey, setExpandedErrorKey] = React.useState<string | null>(null);

  // Local recovery runs after the host identity handshake, including on a cold page load.
  const [draft, setDraft] = React.useState<ForgeDraft>(() => createEmptyForgeDraft());
  const [isDirty, setIsDirty] = React.useState(false);
  const [draftSaveState, setDraftSaveState] = React.useState<"idle" | "dirty" | "saving" | "error">("idle");
  const [draftSaveError, setDraftSaveError] = React.useState<unknown>(null);
  const [conflict, setConflict] = React.useState<ConflictState | null>(null);

  // Per-step WorkCopy, projection, freshness, missingTarget, new-result arrival guard
  const [workByStep, setWorkByStep] = React.useState<Record<string, ForgeWorkCopy>>(
    {},
  );
  const [projection, setProjection] = React.useState<(ForgeProjection & {
    sessionId: string;
    stepId: string;
    revision: number;
  }) | null>(null);
  const [projecting, setProjecting] = React.useState(false);
  const [freshness, setFreshness] = React.useState<ForgeFreshness | null>(null);
  const [missingTarget, setMissingTarget] = React.useState<ForgeMissingTarget | null>(null);
  const [newResultNoticeStepId, setNewResultNoticeStepId] = React.useState<string | null>(null);
  const [editingInputOverride, setEditingInputOverride] = React.useState(false);

  // Command / preview / unconfirmed / lost-operation states
  const [commandBusy, setCommandBusy] = React.useState(false);
  const [previewLoading, setPreviewLoading] = React.useState(false);
  const [previewPane, setPreviewPane] = React.useState<PreviewPaneState | null>(null);
  const [lostOperation, setLostOperation] = React.useState<PersistedForgeLostOp | null>(
    null,
  );
  const [unconfirmedSelected, setUnconfirmedSelected] = React.useState<Set<string>>(() => new Set());
  const [unconfirmedNonStream, setUnconfirmedNonStream] = React.useState(false);

  // Refs for race-safe async operations
  const mountedRef = React.useRef(true);
  React.useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const methodRef = React.useRef(method);
  methodRef.current = method;
  const sessionIdRef = React.useRef(sessionId);
  sessionIdRef.current = sessionId;
  const stepIdRef = React.useRef(stepId);
  stepIdRef.current = stepId;
  const onUnsupportedRef = React.useRef(onUnsupported);
  onUnsupportedRef.current = onUnsupported;
  const serverSessionRef = React.useRef<ForgeSession | null>(serverSession);
  serverSessionRef.current = serverSession;
  const draftRef = React.useRef(draft);
  draftRef.current = draft;
  const workByStepRef = React.useRef(workByStep);
  workByStepRef.current = workByStep;
  const projectionRef = React.useRef(projection);
  projectionRef.current = projection;
  const projectingRef = React.useRef(projecting);
  projectingRef.current = projecting;
  const isDirtyRef = React.useRef(isDirty);
  isDirtyRef.current = isDirty;
  const draftBaseRevisionRef = React.useRef(0);
  const draftUpdatedAtRef = React.useRef(0);
  const pendingDraftOpRef = React.useRef<PersistedForgeDraftOp | null>(null);
  const sessionChangeRef = React.useRef(onSessionChange);
  sessionChangeRef.current = onSessionChange;
  const loginEpoch = React.useRef(getForgeWriteEpoch());
  const conflictRef = React.useRef<ConflictState | null>(conflict);
  conflictRef.current = conflict;
  const lostOperationRef = React.useRef<PersistedForgeLostOp | null>(lostOperation);
  lostOperationRef.current = lostOperation;
  const restoreGenMismatchRef = React.useRef(restoreGenMismatch);
  restoreGenMismatchRef.current = restoreGenMismatch;
  const instanceChangedRef = React.useRef(instanceChanged);
  instanceChangedRef.current = instanceChanged;
  const forgeUnsupportedRef = React.useRef(forgeUnsupported);
  forgeUnsupportedRef.current = forgeUnsupported;
  const storageStatusRef = React.useRef(storageStatus);
  storageStatusRef.current = storageStatus;
  const draftVersionRef = React.useRef(0);
  const autosaveTimerRef = React.useRef<ReturnType<typeof setTimeout> | null>(null);
  const anchorSaveTimerRef = React.useRef<ReturnType<typeof setTimeout> | null>(null);
  const flushInFlightRef = React.useRef<{ key: string; promise: Promise<FlushResult> } | null>(null);
  const inFlightHydrationsRef = React.useRef<Set<string>>(new Set());
  const promotedSessionRef = React.useRef<{ method: ForgeMethod; sessionId: string } | null>(null);
  const commandBusyCountRef = React.useRef(0);
  const lastPresentedStepIdRef = React.useRef<string | null>(null);
  const runBaselineEditSeqRef = React.useRef<number | null>(null);
  const runBaselineDraftVersionRef = React.useRef<number | null>(null);
  const projectionRequest = React.useRef<AbortController | null>(null);
  const resultIdRef = React.useRef<string | undefined>(undefined);
  const rightPaneRefState = React.useRef<RightPaneKind>(rightPane);
  rightPaneRefState.current = rightPane;

  const capabilities = React.useMemo(
    () => new Set(clientContext?.capabilities ?? EMPTY_STRING_LIST),
    [clientContext?.capabilities],
  );
  const capabilitiesRef = React.useRef(capabilities);
  capabilitiesRef.current = capabilities;

  // Strict restoreGeneration tracking ("" is valid initial generation, null = unknown).
  const boundRestoreGenRef = React.useRef<string | null>(null);
  const latestServerRestoreGenRef = React.useRef<string | null>(null);

  const beginCommandBusy = React.useCallback(() => {
    commandBusyCountRef.current += 1;
    setCommandBusy(true);
  }, []);

  const endCommandBusy = React.useCallback(() => {
    commandBusyCountRef.current = Math.max(0, commandBusyCountRef.current - 1);
    if (mountedRef.current) {
      setCommandBusy(commandBusyCountRef.current > 0);
    }
  }, []);

  const clearAutosaveTimer = React.useCallback(() => {
    if (autosaveTimerRef.current !== null) {
      clearTimeout(autosaveTimerRef.current);
      autosaveTimerRef.current = null;
    }
  }, []);

  const markRestoreGenMismatch = React.useCallback(() => {
    clearAutosaveTimer();
    restoreGenMismatchRef.current = true;
    if (mountedRef.current) setRestoreGenMismatch(true);
  }, [clearAutosaveTimer]);

  const markInstanceChanged = React.useCallback(() => {
    clearAutosaveTimer();
    instanceChangedRef.current = true;
    if (mountedRef.current) setInstanceChanged(true);
  }, [clearAutosaveTimer]);

  const markForgeUnsupported = React.useCallback(() => {
    clearAutosaveTimer();
    forgeUnsupportedRef.current = true;
    if (mountedRef.current) setForgeUnsupported(true);
    onUnsupportedRef.current?.();
  }, [clearAutosaveTimer]);

  const observeServerRestoreGeneration = React.useCallback(
    (incomingGen: string): boolean => {
      latestServerRestoreGenRef.current = incomingGen;
      if (boundRestoreGenRef.current === null) {
        boundRestoreGenRef.current = incomingGen;
        bindForgeClientScope(getBoundForgeInstanceId(), incomingGen);
        return true;
      }
      if (boundRestoreGenRef.current !== incomingGen) {
        markRestoreGenMismatch();
        return false;
      }
      return true;
    },
    [markRestoreGenMismatch],
  );

  const persistCurrentRecordLocally = React.useCallback(
    (overrides?: {
      targetMethod?: ForgeMethod;
      targetSessionId?: string | null;
      nextDraft?: ForgeDraft;
      nextByStep?: Record<string, ForgeWorkCopy>;
      dirty?: boolean;
      baseRevision?: number;
      updatedAt?: number;
      immediate?: boolean;
    }) => {
      if (loginEpoch.current !== getForgeWriteEpoch() || instanceChangedRef.current || restoreGenMismatchRef.current) return;
      const m = overrides?.targetMethod ?? methodRef.current;
      const sid = overrides?.targetSessionId !== undefined ? overrides.targetSessionId : sessionIdRef.current;
      const d = overrides?.nextDraft ?? draftRef.current;
      const byStep = overrides?.nextByStep ?? workByStepRef.current;
      const dirty = overrides?.dirty ?? isDirtyRef.current;
      const rev = overrides?.baseRevision ??
        (dirty ? draftBaseRevisionRef.current : serverSessionRef.current?.summary.revision ?? draftBaseRevisionRef.current);
      const ts = overrides?.updatedAt ?? (draftUpdatedAtRef.current || Date.now());
      const hasWork = Object.keys(byStep).length > 0;
      if (!legacyHostNoCapabilitiesRef.current && !getBoundForgeInstanceId()) return;
      if (!dirty && !hasWork) {
        writeLocalForgeDraft(m, sid, undefined);
        return;
      }
      const record = {
        draft: d,
        baseRevision: rev,
        updatedAt: ts,
        restoreGeneration: boundRestoreGenRef.current,
        pendingOp: pendingDraftOpRef.current,
        byStep,
        dirty,
        storageScopeId: getBoundForgeInstanceId(),
      };
      if (overrides?.immediate) {
        writeLocalForgeDraft(m, sid, record);
      } else {
        scheduleLocalForgeDraft(m, sid, record);
      }
      if (
        getBoundForgeInstanceId() !== null &&
        (dirty || hasAnyUnsavedWorkEdits(byStep)) &&
        !hasAcknowledgedForgeLocalStorageNotice()
      ) {
        setShowStorageNotice(true);
      }
    },
    [],
  );

  const flushPendingLocalRecord = React.useCallback(() => {
    if (anchorSaveTimerRef.current !== null) {
      clearTimeout(anchorSaveTimerRef.current);
      anchorSaveTimerRef.current = null;
      persistCurrentRecordLocally({ nextByStep: workByStepRef.current, immediate: true });
    }
    flushLocalForgeDraft();
  }, [persistCurrentRecordLocally]);

  React.useEffect(() => {
    return () => {
      flushPendingLocalRecord();
    };
  }, [flushPendingLocalRecord]);

  const persistAndSetLostOp = React.useCallback(
    (targetMethod: ForgeMethod, targetSessionId: string | null, next: PersistedForgeLostOp | null) => {
      if (loginEpoch.current !== getForgeWriteEpoch()) return;
      writeLocalForgeLostOp(targetMethod, targetSessionId, next ?? undefined);
      if (
        mountedRef.current &&
        methodRef.current === targetMethod &&
        sessionIdRef.current === targetSessionId
      ) {
        const remaining = next ?? readLocalForgeLostOp(targetMethod, targetSessionId);
        lostOperationRef.current = remaining;
        setLostOperation(remaining);
      }
    },
    [],
  );

  // ---- Capability Handshake (`GET /client-context`) ----
  const clientContextQuery = useQuery({
    queryKey: FORGE_QUERY_KEYS.clientContext(),
    queryFn: async ({ signal }) => {
      try {
        return await forgeApi.clientContext({ signal });
      } catch (err) {
        if (isForgeCapabilityUnsupportedError(err, true)) {
          return null;
        }
        throw err;
      }
    },
    enabled: !forgeUnsupported,
    retry: false,
    staleTime: 60_000,
  });

  React.useEffect(() => {
    if (clientContextQuery.isSuccess) {
      const ctx = clientContextQuery.data;
      if (ctx === null) {
        if (getBoundForgeInstanceId()) {
          markInstanceChanged();
          return;
        }
        legacyHostNoCapabilitiesRef.current = true;
        setLegacyHostNoCapabilities(true);
        setClientContext(null);
        return;
      }
      legacyHostNoCapabilitiesRef.current = false;
      setLegacyHostNoCapabilities(false);
      const prevInstance = getBoundForgeInstanceId();
      if (prevInstance && ctx.storageScopeId && prevInstance !== ctx.storageScopeId) {
        markInstanceChanged();
        return;
      }
      if (!observeServerRestoreGeneration(ctx.restoreGeneration)) return;
      bindForgeClientScope(ctx.storageScopeId, ctx.restoreGeneration);
      setClientContext(ctx);
      if (ctx.storageScopeId) {
        migrateLegacyForgeDraft(
          methodRef.current,
          sessionIdRef.current,
          ctx.storageScopeId,
          ctx.restoreGeneration,
        );
      }
      setLocalCopiesList(listForgeLocalCopies({ includeIsolated: true }));
    }
  }, [
    clientContextQuery.data,
    clientContextQuery.isSuccess,
    markInstanceChanged,
    observeServerRestoreGeneration,
  ]);

  // Ensure X-Forge-Instance is bound before sending writes/retries on non-legacy hosts,
  // so an unbound new web page never degrades into legacyRetryAll=true on the server.
  const ensureClientContextBound = React.useCallback(async (): Promise<boolean> => {
    if (instanceChangedRef.current || restoreGenMismatchRef.current) return false;
    if (getForgeWriteEpoch() !== loginEpoch.current) return false;
    if ((getBoundForgeInstanceId() && capabilitiesRef.current.size > 0) || legacyHostNoCapabilitiesRef.current) return true;
    try {
      const ctx = await forgeApi.clientContext();
      if (!mountedRef.current || getForgeWriteEpoch() !== loginEpoch.current) return false;
      legacyHostNoCapabilitiesRef.current = false;
      setLegacyHostNoCapabilities(false);
      const prevInstance = getBoundForgeInstanceId();
      if (prevInstance && ctx.storageScopeId && prevInstance !== ctx.storageScopeId) {
        markInstanceChanged();
        return false;
      }
      if (!observeServerRestoreGeneration(ctx.restoreGeneration)) return false;
      bindForgeClientScope(ctx.storageScopeId, ctx.restoreGeneration);
      setClientContext(ctx);
      if (ctx.storageScopeId) {
        migrateLegacyForgeDraft(
          methodRef.current,
          sessionIdRef.current,
          ctx.storageScopeId,
          ctx.restoreGeneration,
        );
      }
      return Boolean(ctx.storageScopeId);
    } catch (err) {
      if (isForgeCapabilityUnsupportedError(err, true)) {
        legacyHostNoCapabilitiesRef.current = true;
        setLegacyHostNoCapabilities(true);
        return true;
      }
      if (isForgeInstanceChangedError(err)) markInstanceChanged();
      else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
      return false;
    }
  }, [markInstanceChanged, markRestoreGenMismatch, observeServerRestoreGeneration]);

  // ---- Server Presentation Dictionary (`GET /presentation?lang=`) ----
  const hasPresentationCap = capabilities.has("presentation");
  const presentationQuery = useQuery({
    queryKey: FORGE_QUERY_KEYS.presentation(langTag),
    queryFn: async ({ signal }) => {
      try {
        return await forgeApi.presentation(langTag, { signal });
      } catch (err) {
        if (isForgeCapabilityUnsupportedError(err, true)) return null;
        throw err;
      }
    },
    enabled: !forgeUnsupported && hasPresentationCap,
    retry: false,
    staleTime: 5 * 60_000,
  });

  React.useEffect(() => {
    if (presentationQuery.isSuccess) {
      setDictionary(presentationQuery.data ?? null);
    }
  }, [presentationQuery.data, presentationQuery.isSuccess]);

  // ---- Method Status Dots (`GET /method-status`) ----
  const hasExtractActiveJobRef = React.useRef(false);
  hasExtractActiveJobRef.current = extractActiveJobs.some((job) => isDistillJobActive(job.status));
  const hasMethodStatusCap = capabilities.has("methodStatus");
  const methodStatusQuery = useQuery<ForgeMethodStatus | null>({
    queryKey: FORGE_QUERY_KEYS.methodStatus(),
    queryFn: async ({ signal }) => {
      try {
        return await forgeApi.methodStatus({ signal });
      } catch (err) {
        if (isForgeCapabilityUnsupportedError(err, true)) return null;
        throw err;
      }
    },
    enabled: !forgeUnsupported && hasMethodStatusCap,
    retry: false,
    refetchInterval: (query) => {
      const currentSession = serverSessionRef.current;
      const data = query.state.data;
      const hasActiveRun =
        Boolean(currentSession && isForgeSessionRunning(currentSession, currentSession.steps)) ||
        hasExtractActiveJobRef.current ||
        Boolean(data?.runningMethods && data.runningMethods.length > 0) ||
        Boolean(data?.sessionStatus && Object.values(data.sessionStatus).some((s) => s === "running"));
      return resolveForgeMethodStatusPollInterval({
        visible: isDocumentVisible(),
        online: isBrowserOnline(),
        disabled:
          forgeUnsupportedRef.current ||
          restoreGenMismatchRef.current ||
          instanceChangedRef.current,
        hasActiveRun,
      });
    },
  });

  // ---- Records Queries: All, Current Method, Trash ----
  const allLibraryQuery = useQuery({
    queryKey: FORGE_QUERY_KEYS.library(null, false),
    queryFn: ({ signal }) => forgeApi.library({ deleted: false }, { signal }),
    enabled: !forgeUnsupported,
    retry: false,
  });

  const methodLibraryQuery = useQuery({
    queryKey: FORGE_QUERY_KEYS.library(method, false),
    queryFn: ({ signal }) => forgeApi.library({ method, deleted: false }, { signal }),
    enabled: !forgeUnsupported && (recordScope === "method" || !allLibraryQuery.isSuccess),
    retry: false,
  });

  const trashLibraryQuery = useQuery({
    queryKey: FORGE_QUERY_KEYS.library(null, true),
    queryFn: ({ signal }) => forgeApi.library({ deleted: true }, { signal }),
    enabled: !forgeUnsupported && recordScope === "trash",
    retry: false,
  });

  React.useEffect(() => {
    const err =
      allLibraryQuery.error ??
      methodLibraryQuery.error ??
      trashLibraryQuery.error ??
      methodStatusQuery.error;
    if (err && isForgeUnsupportedError(err)) {
      markForgeUnsupported();
    } else if (err && isForgeInstanceChangedError(err)) {
      markInstanceChanged();
    } else if (err && isForgeRestoreGenerationError(err)) {
      markRestoreGenMismatch();
    }
  }, [
    allLibraryQuery.error,
    markForgeUnsupported,
    markInstanceChanged,
    markRestoreGenMismatch,
    methodLibraryQuery.error,
    methodStatusQuery.error,
    trashLibraryQuery.error,
  ]);

  React.useEffect(() => {
    if (!forgeUnsupported && (allLibraryQuery.isSuccess || serverSession !== null)) {
      writeLastDistillSurface({ view: "forge", method, sessionId });
    }
  }, [allLibraryQuery.isSuccess, forgeUnsupported, method, serverSession, sessionId]);

  React.useEffect(() => {
    if (allLibraryQuery.data) {
      observeServerRestoreGeneration(allLibraryQuery.data.restoreGeneration);
      setExtraByScope((prev) => ({ ...prev, all: [] }));
      setCursorByScope((prev) => ({ ...prev, all: allLibraryQuery.data.nextCursor ?? null }));
    }
  }, [allLibraryQuery.data, observeServerRestoreGeneration]);

  React.useEffect(() => {
    if (methodLibraryQuery.data) {
      observeServerRestoreGeneration(methodLibraryQuery.data.restoreGeneration);
      setExtraByScope((prev) => ({ ...prev, method: [] }));
      setCursorByScope((prev) => ({ ...prev, method: methodLibraryQuery.data.nextCursor ?? null }));
    }
  }, [methodLibraryQuery.data, observeServerRestoreGeneration]);

  React.useEffect(() => {
    if (trashLibraryQuery.data) {
      observeServerRestoreGeneration(trashLibraryQuery.data.restoreGeneration);
      setExtraByScope((prev) => ({ ...prev, trash: [] }));
      setCursorByScope((prev) => ({ ...prev, trash: trashLibraryQuery.data.nextCursor ?? null }));
    }
  }, [observeServerRestoreGeneration, trashLibraryQuery.data]);

  const activeRecordsQuery =
    recordScope === "all"
      ? allLibraryQuery
      : recordScope === "method"
        ? methodLibraryQuery
        : trashLibraryQuery;

  const displayedSessions = React.useMemo(() => {
    const base = activeRecordsQuery.data?.sessions ?? [];
    const extra = extraByScope[recordScope];
    if (extra.length === 0) return base;
    const seen = new Set(base.map((item) => item.id));
    return [...base, ...extra.filter((item) => !seen.has(item.id))];
  }, [activeRecordsQuery.data?.sessions, extraByScope, recordScope]);

  // Aggregate running & attention methods
  const { runningMethods, attentionMethods, sessionStatusMap } = React.useMemo(() => {
    const running = new Set<string>(methodStatusQuery.data?.runningMethods ?? EMPTY_STRING_LIST);
    const attention = new Set<string>(methodStatusQuery.data?.attentionMethods ?? EMPTY_STRING_LIST);
    const statusMap: Record<string, string> = {
      ...methodStatusQuery.data?.sessionStatus,
    };

    for (const job of extractActiveJobs) {
      if (isDistillJobAttention(job.status)) attention.add("extract");
      else if (isDistillJobActive(job.status)) running.add("extract");
    }

    // Fallback inference when server lacks methodStatus capability
    if (!methodStatusQuery.data) {
      for (const s of allLibraryQuery.data?.sessions ?? []) {
        if (s.activeRunId) {
          running.add(s.method);
          statusMap[s.id] = "running";
        }
      }
      if (serverSession) {
        const active = isForgeSessionRunning(serverSession, serverSession.steps);
        if (active) {
          running.add(serverSession.summary.method);
          statusMap[serverSession.summary.id] = "running";
        }
      }
    }
    return {
      runningMethods: running,
      attentionMethods: attention,
      sessionStatusMap: statusMap,
    };
  }, [allLibraryQuery.data?.sessions, extractActiveJobs, methodStatusQuery.data, serverSession]);

  // ---- Auth reset, storage status & peer-tab storage listeners ----
  React.useEffect(() => {
    const unsubStorage = onForgeStorageStatusChange((next) => {
      storageStatusRef.current = next;
      if (mountedRef.current) setStorageStatus(next);
    });
    const unsubPeer = onForgePeerCopyChange(() => {
      if (!mountedRef.current) return;
      const copies = listForgeLocalCopies({ includeIsolated: true });
      setLocalCopiesList(copies);
      const hasPeerForCurrent = copies.some(
        (c) =>
          !c.isCurrentWindow &&
          !c.isIsolated &&
          c.method === methodRef.current &&
          c.sessionId === sessionIdRef.current,
      );
      if (hasPeerForCurrent) {
        setPeerChangedBanner(true);
      }
    });
    const unsubAuth = onForgeAuthReset(() => {
      clearAutosaveTimer();
      if (!mountedRef.current) return;
      boundRestoreGenRef.current = null;
      latestServerRestoreGenRef.current = null;
      draftRef.current = createEmptyForgeDraft();
      setDraft(draftRef.current);
      isDirtyRef.current = false;
      setIsDirty(false);
      setDraftSaveState("idle");
      serverSessionRef.current = null;
      setServerSession(null);
      setClientContext(null);
      setLegacyHostNoCapabilities(false);
      legacyHostNoCapabilitiesRef.current = false;
      setLiveTail(null);
      restoreGenMismatchRef.current = false;
      setRestoreGenMismatch(false);
      instanceChangedRef.current = false;
      setInstanceChanged(false);
      lostOperationRef.current = null;
      setLostOperation(null);
      conflictRef.current = null;
      setConflict(null);
      pendingDraftOpRef.current = null;
      setPreviewPane(null);
      setRightPaneState(null);
      setWorkByStep({});
      workByStepRef.current = {};
      setProjection(null);
      projectionRef.current = null;
      setFreshness(null);
      setPeerChangedBanner(false);
      setLocalCopiesList([]);
      queryClient.removeQueries({ queryKey: FORGE_QUERY_KEYS.all });
    });
    return () => {
      unsubStorage();
      unsubPeer();
      unsubAuth();
    };
  }, [clearAutosaveTimer, queryClient]);

  // Apply server snapshot without overwriting uncommitted local draft or violating generation lock.
  const applyServerSession = React.useCallback(
    (
      incoming: ForgeSession,
      options?: { forceDraft?: boolean; allowNewGeneration?: boolean },
    ): boolean => {
      if (options?.allowNewGeneration) {
        latestServerRestoreGenRef.current = incoming.restoreGeneration;
        boundRestoreGenRef.current = incoming.restoreGeneration;
        bindForgeClientScope(getBoundForgeInstanceId(), incoming.restoreGeneration);
        restoreGenMismatchRef.current = false;
        setRestoreGenMismatch(false);
      } else if (!observeServerRestoreGeneration(incoming.restoreGeneration)) {
        return false;
      }

      const prev = serverSessionRef.current;
      const merged = acceptMonotonicForgeSession(prev, incoming);
      if (!options?.forceDraft && isDirtyRef.current && !pendingDraftOpRef.current &&
          merged.summary.revision > draftBaseRevisionRef.current && merged.summary.id === sessionIdRef.current) {
        clearAutosaveTimer();
        const next = { localDraft: draftRef.current, baseRevision: draftBaseRevisionRef.current, remoteSession: merged };
        conflictRef.current = next;
        setConflict(next);
      }
      serverSessionRef.current = merged;
      setServerSession(merged);
      queryClient.setQueryData(FORGE_QUERY_KEYS.session(merged.summary.id), merged);

      if (options?.forceDraft || !isDirtyRef.current) {
        draftRef.current = merged.draft;
        setDraft(merged.draft);
        draftBaseRevisionRef.current = merged.summary.revision;
        pendingDraftOpRef.current = null;
        isDirtyRef.current = false;
        setIsDirty(false);
        setDraftSaveState("idle");
        setDraftSaveError(null);
      }
      return true;
    },
    [clearAutosaveTimer, observeServerRestoreGeneration, queryClient],
  );

  // Load session when `(method, sessionId)` changes; cleanly isolate per-record state.
  const contextReady = (clientContext !== null || legacyHostNoCapabilities) && loginEpoch.current === getForgeWriteEpoch();
  React.useEffect(() => {
    if (!contextReady) return;
    const recordKey = `${method}:${sessionId ?? "new"}`;
    if (
      sessionId &&
      promotedSessionRef.current?.method === method &&
      promotedSessionRef.current?.sessionId === sessionId
    ) {
      promotedSessionRef.current = null;
      if (serverSessionRef.current?.summary.id === sessionId || forgeUnsupportedRef.current) {
        return;
      }
      let cancelled = false;
      const controller = new AbortController();
      void forgeApi
        .get(sessionId, { signal: controller.signal })
        .then((fetched) => {
          if (cancelled || sessionIdRef.current !== sessionId) return;
          applyServerSession(fetched, { forceDraft: !isDirtyRef.current });
        })
        .catch(() => undefined);
      return () => {
        cancelled = true;
        controller.abort();
      };
    }

    clearAutosaveTimer();
    inFlightHydrationsRef.current.clear();
    setLoadingStepIds(new Set());
    setExpandedStepIds(new Set());
    setLiveTail(null);
    conflictRef.current = null;
    setConflict(null);
    setSessionError(null);
    setPreviewPane(null);
    setUnconfirmedSelected(new Set());
    setProjection(null);
    projectionRef.current = null;
    setProjecting(false);
    projectingRef.current = false;
    setFreshness(null);
    setMissingTarget(null);
    setNewResultNoticeStepId(null);
    setEditingInputOverride(false);
    setPeerChangedBanner(false);
    setExpandedErrorKey(null);
    lastPresentedStepIdRef.current = null;
    runBaselineEditSeqRef.current = null;
    runBaselineDraftVersionRef.current = null;

    // Expand 9-grid on narrow screens only for brand-new empty records; collapse when opening existing sessions.
    if (manualGridOpenRecordRef.current !== recordKey) {
      setGridExpanded(!sessionId);
    }

    const localBackup = readLocalForgeDraft(method, sessionId);
    const savedLostOp = readLocalForgeLostOp(method, sessionId);
    lostOperationRef.current = savedLostOp;
    setLostOperation(savedLostOp);
    setStrippedSourcesNotice(Boolean(localBackup?.strippedSourceIndexes?.length));

    const loadedWorkByStep = localBackup?.byStep ?? {};
    workByStepRef.current = loadedWorkByStep;
    setWorkByStep(loadedWorkByStep);

    const storedGenerations = [
      localBackup?.restoreGeneration ?? null,
      savedLostOp?.cmd.restoreGeneration ?? null,
    ].filter((gen): gen is string => gen !== null);
    for (const storedGen of storedGenerations) {
      if (boundRestoreGenRef.current === null) {
        boundRestoreGenRef.current = storedGen;
      } else if (boundRestoreGenRef.current !== storedGen) {
        latestServerRestoreGenRef.current =
          latestServerRestoreGenRef.current ?? boundRestoreGenRef.current;
        boundRestoreGenRef.current = storedGen;
        markRestoreGenMismatch();
      }
    }

    const allCopies = listForgeLocalCopies({ includeIsolated: true });
    setLocalCopiesList(allCopies);
    const matchingCurrentScope = allCopies.filter(
      (c) => !c.isIsolated && c.method === method && c.sessionId === sessionId,
    );
    if (matchingCurrentScope.length > 1) {
      setPeerChangedBanner(true);
    }

    if (!sessionId) {
      serverSessionRef.current = null;
      setServerSession(null);
      setSessionLoading(false);
      const initialDraft = localBackup?.draft ?? createEmptyForgeDraft();
      draftRef.current = initialDraft;
      setDraft(initialDraft);
      draftBaseRevisionRef.current = localBackup?.baseRevision ?? 0;
      draftUpdatedAtRef.current = localBackup?.updatedAt ?? 0;
      pendingDraftOpRef.current = localBackup?.pendingOp ?? null;
      const dirty = Boolean(localBackup && localBackup.dirty !== false && hasMeaningfulForgeDraft(initialDraft));
      isDirtyRef.current = dirty;
      setIsDirty(dirty);
      setDraftSaveState(dirty ? "dirty" : "idle");
      setDraftSaveError(null);
      return;
    }

    const cached = queryClient.getQueryData<ForgeSession>(FORGE_QUERY_KEYS.session(sessionId)) ?? null;
    let usableCached: ForgeSession | null = null;
    if (cached && cached.summary.id === sessionId) {
      if (observeServerRestoreGeneration(cached.restoreGeneration)) {
        usableCached = cached;
      }
    }

    serverSessionRef.current = usableCached;
    setServerSession(usableCached);

    const hasDirtyLocalDraft = Boolean(localBackup && localBackup.dirty !== false);
    if (hasDirtyLocalDraft && localBackup) {
      draftRef.current = localBackup.draft;
      setDraft(localBackup.draft);
      draftBaseRevisionRef.current = localBackup.baseRevision;
      draftUpdatedAtRef.current = localBackup.updatedAt;
      pendingDraftOpRef.current = localBackup.pendingOp ?? null;
      isDirtyRef.current = true;
      setIsDirty(true);
      setDraftSaveState("dirty");
    } else if (usableCached) {
      draftRef.current = usableCached.draft;
      setDraft(usableCached.draft);
      draftBaseRevisionRef.current = usableCached.summary.revision;
      draftUpdatedAtRef.current = 0;
      pendingDraftOpRef.current = null;
      isDirtyRef.current = false;
      setIsDirty(false);
      setDraftSaveState("idle");
    } else {
      const empty = createEmptyForgeDraft();
      draftRef.current = empty;
      setDraft(empty);
      draftBaseRevisionRef.current = 0;
      draftUpdatedAtRef.current = 0;
      pendingDraftOpRef.current = null;
      isDirtyRef.current = false;
      setIsDirty(false);
      setDraftSaveState("idle");
    }
    setDraftSaveError(null);

    if (forgeUnsupportedRef.current) {
      setSessionLoading(false);
      return;
    }

    let cancelled = false;
    const controller = new AbortController();
    setSessionLoading(!usableCached);

    void forgeApi
      .get(sessionId, { signal: controller.signal })
      .then((fetched) => {
        if (cancelled || sessionIdRef.current !== sessionId) return;
        setSessionLoading(false);
        setSessionError(null);

        if (!observeServerRestoreGeneration(fetched.restoreGeneration)) {
          return;
        }

        if (isForgeMethod(fetched.summary.method) && fetched.summary.method !== methodRef.current) {
          sessionChangeRef.current({
            method: fetched.summary.method,
            sessionId: fetched.summary.id,
            stepId: stepIdRef.current,
            replace: true,
          });
        }

        if (hasDirtyLocalDraft && localBackup && fetched.summary.revision > localBackup.baseRevision) {
          applyServerSession(fetched, { forceDraft: false });
          const nextConflict: ConflictState = {
            localDraft: draftRef.current,
            baseRevision: localBackup.baseRevision,
            remoteSession: fetched,
          };
          conflictRef.current = nextConflict;
          setConflict(nextConflict);
          openRightPane("conflict");
        } else {
          applyServerSession(fetched);
        }

        // Restore saved scroll anchor once layout settles.
        const savedAnchor = localBackup?.byStep?.[""]?.anchor ?? localBackup?.anchor;
        if (savedAnchor && savedAnchor.offset > 0) {
          requestAnimationFrame(() => {
            if (scrollRef.current) {
              scrollRef.current.scrollTop = savedAnchor.offset;
            }
          });
        }
      })
      .catch(async (err) => {
        if (cancelled || controller.signal.aborted || sessionIdRef.current !== sessionId) return;
        setSessionLoading(false);
        if (isForgeUnsupportedError(err)) {
          markForgeUnsupported();
          return;
        }
        if (isForgeInstanceChangedError(err)) {
          markInstanceChanged();
          return;
        }
        if (isForgeSessionNotFoundError(err)) {
          const lib = await forgeApi
            .library({ method: methodRef.current, deleted: false })
            .catch(() => null);
          if (cancelled || sessionIdRef.current !== sessionId) return;
          if (lib && !observeServerRestoreGeneration(lib.restoreGeneration)) {
            return;
          }
          writeLocalForgeLostOp(method, sessionId, undefined);
          if (hasDirtyLocalDraft && localBackup) {
            writeLocalForgeDraft(method, sessionId, undefined);
            writeLocalForgeDraft(method, null, {
              ...localBackup,
              baseRevision: 0,
              restoreGeneration: boundRestoreGenRef.current,
              pendingOp: null,
            });
          } else {
            writeLocalForgeDraft(method, sessionId, undefined);
          }
          toast.error(t("session.notFound"));
          sessionChangeRef.current({ sessionId: null, stepId: null, replace: true });
          return;
        }
        setSessionError(err);
      });

    return () => {
      cancelled = true;
      controller.abort();
    };
  }, [
    applyServerSession,
    clearAutosaveTimer,
    markForgeUnsupported,
    markInstanceChanged,
    markRestoreGenMismatch,
    method,
    observeServerRestoreGeneration,
    contextReady,
    openRightPane,
    queryClient,
    sessionId,
    t,
  ]);

  const refreshSession = React.useCallback(
    async (
      targetId?: string | null,
      options?: { forceDraft?: boolean; allowNewGeneration?: boolean },
    ): Promise<ForgeSession | null> => {
      const id = targetId ?? sessionIdRef.current;
      if (!id || forgeUnsupportedRef.current) return null;
      const epoch = getForgeWriteEpoch();
      try {
        const fetched = await forgeApi.get(id);
        if (epoch !== getForgeWriteEpoch()) return null;
        if (!mountedRef.current || sessionIdRef.current !== id) return fetched;
        setSessionError(null);
        applyServerSession(fetched, options);
        return fetched;
      } catch (err) {
        if (mountedRef.current && sessionIdRef.current === id) {
          if (isForgeUnsupportedError(err)) {
            markForgeUnsupported();
          } else if (isForgeInstanceChangedError(err)) {
            markInstanceChanged();
          } else if (isForgeSessionNotFoundError(err)) {
            const lib = await forgeApi
              .library({ method: methodRef.current, deleted: false })
              .catch(() => null);
            if (lib && !observeServerRestoreGeneration(lib.restoreGeneration)) {
              return null;
            }
            setSessionError(err);
          } else {
            setSessionError(err);
          }
        }
        return null;
      }
    },
    [applyServerSession, markForgeUnsupported, markInstanceChanged, observeServerRestoreGeneration],
  );

  // Hydrate full step payloads on demand (with UTF-16 pagination, preserving first page's assessment)
  const hydrateStep = React.useCallback(
    async (targetSessionId: string, targetStepId: string) => {
      const key = `${targetSessionId}:${targetStepId}`;
      if (inFlightHydrationsRef.current.has(key)) return;
      inFlightHydrationsRef.current.add(key);
      setLoadingStepIds((prev) => {
        const next = new Set(prev);
        next.add(targetStepId);
        return next;
      });
      try {
        const loaded = await forgeApi.loadFullStep(targetSessionId, targetStepId);
        if (!mountedRef.current || sessionIdRef.current !== targetSessionId) return;
        const current = serverSessionRef.current;
        if (!current || current.summary.id !== targetSessionId) return;
        const nextSteps = mergeForgeStepsMonotonic(current.steps, [loaded]);
        const updated: ForgeSession = { ...current, steps: nextSteps };
        serverSessionRef.current = updated;
        setServerSession(updated);
        queryClient.setQueryData(FORGE_QUERY_KEYS.session(targetSessionId), updated);
      } catch (err) {
        if (isForgeInstanceChangedError(err)) markInstanceChanged();
        else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
        // Non-fatal: user can explicitly reload this step in Process pane.
      } finally {
        inFlightHydrationsRef.current.delete(key);
        if (mountedRef.current) {
          setLoadingStepIds((prev) => {
            if (!prev.has(targetStepId)) return prev;
            const next = new Set(prev);
            next.delete(targetStepId);
            return next;
          });
        }
      }
    },
    [markInstanceChanged, markRestoreGenMismatch, queryClient],
  );

  const steps = serverSession?.steps ?? [];

  React.useEffect(() => {
    if (!sessionId || !serverSession || serverSession.summary.id !== sessionId) return;
    const toLoad = selectStepsToHydrate(method, draft, serverSession.steps, stepId);
    for (const id of toLoad) {
      void hydrateStep(sessionId, id);
    }
  }, [draft, hydrateStep, method, serverSession, sessionId, stepId]);

  const isRunning = isForgeSessionRunning(serverSession, steps);

  // Track run start timestamp once per run; 1s ticking lives inside `<ForgeElapsedTimer />`.
  React.useEffect(() => {
    if (!isRunning) {
      setRunStartedAt(null);
      return;
    }
    setRunStartedAt(performance.now());
  }, [isRunning, serverSession?.summary.activeRunId]);

  // Incremental step polling + optional liveTail window.
  React.useEffect(() => {
    if (!sessionId || !isRunning || restoreGenMismatch || instanceChanged || forgeUnsupported) {
      setLiveTail(null);
      return;
    }

    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | null = null;
    let controller: AbortController | null = null;
    let failures = 0;
    let emptyPolls = 0;

    const clearTimer = () => {
      if (timer !== null) {
        clearTimeout(timer);
        timer = null;
      }
    };

    const schedule = (ms: number) => {
      clearTimer();
      if (
        cancelled ||
        restoreGenMismatchRef.current ||
        instanceChangedRef.current ||
        forgeUnsupportedRef.current ||
        !isDocumentVisible() ||
        !isBrowserOnline()
      ) {
        return;
      }
      timer = setTimeout(() => {
        timer = null;
        void pollOnce();
      }, ms);
    };

    const pollOnce = async () => {
      if (
        cancelled ||
        restoreGenMismatchRef.current ||
        instanceChangedRef.current ||
        forgeUnsupportedRef.current ||
        sessionIdRef.current !== sessionId
      ) {
        return;
      }
      if (!isDocumentVisible() || !isBrowserOnline()) return;

      const current = serverSessionRef.current;
      if (!current || current.summary.id !== sessionId) return;
      if (!isForgeSessionRunning(current, current.steps)) return;

      let maxSeq = current.summary.seq;
      for (const s of current.steps) {
        if (s.seq > maxSeq) maxSeq = s.seq;
      }

      controller?.abort();
      const nextController = new AbortController();
      controller = nextController;

      try {
        const delta = await forgeApi.steps(
          sessionId,
          maxSeq,
          { signal: nextController.signal },
          capabilitiesRef.current.has("liveTail"),
        );
        if (
          cancelled ||
          nextController.signal.aborted ||
          restoreGenMismatchRef.current ||
          instanceChangedRef.current ||
          sessionIdRef.current !== sessionId
        ) {
          return;
        }
        const reconnected = failures > 0;
        failures = 0;
        setReconnecting(false);

        let activeStepForTail: ForgeStep | null = null;

        if (delta.length > 0) {
          emptyPolls = 0;
          const latestCur = serverSessionRef.current;
          if (latestCur && latestCur.summary.id === sessionId) {
            const mergedSteps = mergeForgeStepsMonotonic(latestCur.steps, delta);
            const highestSeq = delta.reduce((acc, s) => Math.max(acc, s.seq), latestCur.summary.seq);
            const nextSession: ForgeSession = {
              ...latestCur,
              summary: { ...latestCur.summary, seq: highestSeq },
              steps: mergedSteps,
            };
            serverSessionRef.current = nextSession;
            setServerSession(nextSession);
            queryClient.setQueryData(FORGE_QUERY_KEYS.session(sessionId), nextSession);
            activeStepForTail =
              [...mergedSteps].reverse().find((s) => isForgeStepActive(s.status)) ?? null;

            const hasSettled = delta.some((s) => !isForgeStepActive(s.status));
            if (hasSettled) {
              const refreshed = await refreshSession(sessionId);
              void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
              void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
              void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.methodStatus() });
              if (
                restoreGenMismatchRef.current ||
                instanceChangedRef.current ||
                (refreshed && !isForgeSessionRunning(refreshed, refreshed.steps))
              ) {
                setLiveTail(null);
                return;
              }
            }
          }
        } else {
          emptyPolls += 1;
          if (shouldRefreshForgeSessionOnEmptyDelta(emptyPolls, reconnected)) {
            emptyPolls = 0;
            const refreshed = await refreshSession(sessionId);
            if (
              restoreGenMismatchRef.current ||
              instanceChangedRef.current ||
              (refreshed && !isForgeSessionRunning(refreshed, refreshed.steps))
            ) {
              setLiveTail(null);
              void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
              void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
              void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.methodStatus() });
              return;
            }
          }
          const latestCur = serverSessionRef.current;
          activeStepForTail =
            latestCur
              ? ([...latestCur.steps].reverse().find((s) => isForgeStepActive(s.status)) ?? null)
              : null;
        }

        // Only fetch 2048-unit liveTail when user has explicitly opened the live output / process inspector.
        const shouldFetchLiveTail =
          capabilitiesRef.current.has("liveTail") &&
          (rightPaneRefState.current === "liveTail" || rightPaneRefState.current === "process") &&
          activeStepForTail !== null &&
          boundRestoreGenRef.current !== null;

        if (shouldFetchLiveTail && activeStepForTail) {
          const tailRunId =
            activeStepForTail.runId || serverSessionRef.current?.summary.activeRunId || "";
          if (tailRunId) {
            try {
              const tail = await forgeApi.liveTail(
                sessionId,
                tailRunId,
                activeStepForTail.id,
                boundRestoreGenRef.current ?? "",
                { signal: nextController.signal },
              );
              if (
                !cancelled &&
                !nextController.signal.aborted &&
                sessionIdRef.current === sessionId &&
                serverSessionRef.current?.steps.some((step) => step.id === activeStepForTail?.id &&
                  step.runId === tailRunId && step.attempt === activeStepForTail.attempt && isForgeStepActive(step.status)) &&
                (rightPaneRefState.current === "liveTail" ||
                  rightPaneRefState.current === "process")
              ) {
                setLiveTail(tail);
              }
            } catch (tailErr) {
              if (isForgeInstanceChangedError(tailErr)) {
                markInstanceChanged();
              } else if (isForgeRestoreGenerationError(tailErr)) {
                markRestoreGenMismatch();
              } else if (isForgeLiveEndedError(tailErr)) {
                setLiveTail(null);
                emptyPolls = FORGE_EMPTY_POLL_HEARTBEAT_EVERY;
              }
              // Live tail errors never trigger retries or mutations.
            }
          }
        }

        schedule(POLL_BASE_MS);
      } catch (err) {
        if (
          cancelled ||
          nextController.signal.aborted ||
          (err instanceof Error && err.name === "AbortError")
        ) {
          return;
        }
        if (isForgeRestoreGenerationError(err)) {
          markRestoreGenMismatch();
          return;
        }
        if (isForgeInstanceChangedError(err)) {
          markInstanceChanged();
          return;
        }
        if (isForgeSessionNotFoundError(err)) {
          void refreshSession(sessionId);
          return;
        }
        failures += 1;
        const delay = Math.min(POLL_MAX_BACKOFF_MS, POLL_BASE_MS * 2 ** Math.min(failures, 3));
        schedule(delay);
      }
    };

    const resumePolling = () => {
      if (
        cancelled ||
        restoreGenMismatchRef.current ||
        instanceChangedRef.current ||
        forgeUnsupportedRef.current
      ) {
        return;
      }
      if (!isDocumentVisible() || !isBrowserOnline()) return;
      if (timer === null) void pollOnce();
    };

    const onVisibility = () => {
      if (!isDocumentVisible()) {
        clearTimer();
        controller?.abort();
      } else {
        resumePolling();
      }
    };

    const onOffline = () => {
      clearTimer();
      controller?.abort();
    };

    schedule(POLL_BASE_MS);
    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", onVisibility);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", resumePolling);
      window.addEventListener("offline", onOffline);
    }

    return () => {
      cancelled = true;
      clearTimer();
      controller?.abort();
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", onVisibility);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", resumePolling);
        window.removeEventListener("offline", onOffline);
      }
    };
  }, [
    forgeUnsupported,
    instanceChanged,
    isRunning,
    markInstanceChanged,
    markRestoreGenMismatch,
    method,
    queryClient,
    refreshSession,
    restoreGenMismatch,
    sessionId,
  ]);

  // Read-only reconnect refresh on visibility restore, online, or SSE recovery.
  const triggerReadOnlyRefresh = React.useCallback(() => {
    if (forgeUnsupportedRef.current || !isDocumentVisible() || !isBrowserOnline()) return;
    setReconnecting(true);
    void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
    void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(methodRef.current, false) });
    void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.methodStatus() });
    if (!clientContext && !legacyHostNoCapabilities) {
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.clientContext() });
    }
    const id = sessionIdRef.current;
    if (id) {
      void refreshSession(id).finally(() => {
        if (mountedRef.current) setReconnecting(false);
      });
    } else {
      setReconnecting(false);
    }
  }, [clientContext, legacyHostNoCapabilities, queryClient, refreshSession]);

  React.useEffect(() => {
    let wasHidden = !isDocumentVisible();
    const onVis = () => {
      const visible = isDocumentVisible();
      if (!visible) {
        wasHidden = true;
        // Flush any pending debounced local copy immediately on tab hide.
        flushPendingLocalRecord();
        return;
      }
      if (wasHidden) {
        wasHidden = false;
        triggerReadOnlyRefresh();
      }
    };
    const onPageHide = () => {
      flushPendingLocalRecord();
    };
    const onWake = () => triggerReadOnlyRefresh();
    const onWebSessionChanged = () => {
      clearAutosaveTimer();
      forgeUnsupportedRef.current = false;
      setForgeUnsupported(false);
      triggerReadOnlyRefresh();
    };

    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", onVis);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("pagehide", onPageHide);
      window.addEventListener("online", onWake);
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, onWebSessionChanged);
    }
    return () => {
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", onVis);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("pagehide", onPageHide);
        window.removeEventListener("online", onWake);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, onWebSessionChanged);
      }
    };
  }, [clearAutosaveTimer, flushPendingLocalRecord, triggerReadOnlyRefresh]);

  const prevSettingsStatusRef = React.useRef(settingsStatus);
  React.useEffect(() => {
    const prev = prevSettingsStatusRef.current;
    prevSettingsStatusRef.current = settingsStatus;
    if (prev === "interrupted" && settingsStatus === "ready") {
      triggerReadOnlyRefresh();
    }
  }, [settingsStatus, triggerReadOnlyRefresh]);

  // ---- WorkCopy & Projection Management ----
  const workFor = React.useCallback((targetStepId: string | null): ForgeWorkCopy => {
    const key = targetStepId ?? "";
    return workByStepRef.current[key] ?? createEmptyForgeWorkCopy();
  }, []);

  const inputWork = workByStep[""] ?? createEmptyForgeWorkCopy();

  const resolvedActions = React.useMemo(
    () =>
      resolveForgeActions({
        method,
        draft,
        steps,
        activeRunId: serverSession?.summary.activeRunId ?? null,
        work: workByStep[inputWork.selectedStepId ?? draft.resultId ?? stepId ?? ""] ?? inputWork,
        inputWork,
        projection,
        freshness,
        preview: previewPane?.preview ?? null,
        zh: isZh,
        editingInputOverride,
      }),
    [
      draft,
      editingInputOverride,
      freshness,
      inputWork,
      isZh,
      method,
      previewPane?.preview,
      projection,
      serverSession?.summary.activeRunId,
      stepId,
      steps,
      workByStep,
    ],
  );

  const preferAnalysisWork =
    Boolean(resolvedActions.activeAnalysisStep) &&
    (editingInputOverride ||
      !resolvedActions.activeResultStep ||
      ((method === "blend" || method === "temper") &&
        resolvedActions.activeAnalysisStep!.seq > resolvedActions.activeResultStep.seq));
  const activeWorkStepId = preferAnalysisWork
    ? (resolvedActions.activeAnalysisStep?.id ?? stepId ?? null)
    : (resolvedActions.activeResultStep?.id ??
        resolvedActions.activeAnalysisStep?.id ??
        stepId ??
        null);
  const activeWork = activeWorkStepId
    ? (workByStep[activeWorkStepId] ?? createEmptyForgeWorkCopy())
    : inputWork;

  const resultId = resolvedActions.activeResultStep?.id;
  resultIdRef.current = resultId;
  const visibleProjection = projection && projection.sessionId === sessionId &&
    projection.stepId === resultId && projection.revision === serverSession?.summary.revision &&
    projection.editSeq === (workByStep[projection.stepId]?.editSeq ?? 0) ? projection : null;

  // Re-evaluate resolvedActions with the exact activeWork when activeWorkStepId differs from draft.resultId
  const finalActions = React.useMemo(
    () =>
      resolveForgeActions({
        method,
        draft,
        steps,
        activeRunId: serverSession?.summary.activeRunId ?? null,
        work: activeWork,
        inputWork,
        projection: visibleProjection,
        freshness,
        preview: previewPane?.preview ?? null,
        zh: isZh,
        editingInputOverride,
      }),
    [
      activeWork,
      draft,
      editingInputOverride,
      freshness,
      inputWork,
      isZh,
      method,
      previewPane?.preview,
      visibleProjection,
      serverSession?.summary.activeRunId,
      steps,
    ],
  );

  // Auto-scroll to newly arrived result once (unless user edited while running).
  React.useEffect(() => {
    const resultStep = finalActions.activeResultStep;
    if (!resultStep) return;
    if (lastPresentedStepIdRef.current === null) {
      // Initial mount / opening existing record: remember without auto-scrolling.
      lastPresentedStepIdRef.current = resultStep.id;
      return;
    }
    if (resultStep.id === lastPresentedStepIdRef.current) return;

    const editedDuringRun =
      (runBaselineDraftVersionRef.current !== null &&
        draftVersionRef.current !== runBaselineDraftVersionRef.current) ||
      (runBaselineEditSeqRef.current !== null && activeWork.editSeq !== runBaselineEditSeqRef.current);

    lastPresentedStepIdRef.current = resultStep.id;
    runBaselineDraftVersionRef.current = null;
    runBaselineEditSeqRef.current = null;

    if (editedDuringRun) {
      setNewResultNoticeStepId(resultStep.id);
      return;
    }

    setNewResultNoticeStepId(null);
    setEditingInputOverride(false);
    // First result collapses narrow 9-grid once (unless user manually expanded after).
    if (!isWide && manualGridOpenRecordRef.current !== `${method}:${sessionId ?? "new"}`) {
      setGridExpanded(false);
    }
    requestAnimationFrame(() => {
      if (scrollRef.current) {
        scrollRef.current.scrollTo({ top: 0, behavior: "smooth" });
      }
    });
  }, [activeWork.editSeq, finalActions.activeResultStep, isWide, method, sessionId]);

  const requestProjection = React.useCallback(
    async (targetStepId: string, explicitWork?: ForgeWorkCopy): Promise<ForgeProjection | null> => {
      const sid = sessionIdRef.current;
      const curMethod = methodRef.current;
      const curGen = boundRestoreGenRef.current;
      const curRev = serverSessionRef.current?.summary.revision ?? draftBaseRevisionRef.current;
      const wc = explicitWork ?? workByStepRef.current[targetStepId] ?? createEmptyForgeWorkCopy();
      const seq = wc.editSeq;
      const epoch = getForgeWriteEpoch();

      if (!sid || curGen === null || !capabilitiesRef.current.has("projection")) {
        // Legacy server without projection endpoint: clear projection so fallback path runs on save.
        setProjection(null);
        projectionRef.current = null;
        setProjecting(false);
        projectingRef.current = false;
        return null;
      }

      if (targetStepId !== resultIdRef.current) return null;
      projectionRequest.current?.abort();
      const controller = new AbortController();
      projectionRequest.current = controller;
      setProjecting(true);
      projectingRef.current = true;

      try {
        const result = await forgeApi.projectResult(sid, {
          command: {
            operationId: createDistillOperationId(),
            restoreGeneration: curGen,
            baseRevision: curRev,
            method: curMethod,
            stepId: targetStepId,
            edits: wc.editsByBlock,
            originalFormat: wc.originalFormat,
          },
          selectedIds: wc.selectedIds,
          editSeq: seq,
        }, { signal: controller.signal });

        // Strictly discard late responses whose record, stepId, editSeq, or auth epoch changed.
        const latestWc = workByStepRef.current[targetStepId] ?? createEmptyForgeWorkCopy();
        if (
          !mountedRef.current ||
          getForgeWriteEpoch() !== epoch ||
          methodRef.current !== curMethod ||
          sessionIdRef.current !== sid ||
          controller.signal.aborted ||
          resultIdRef.current !== targetStepId ||
          serverSessionRef.current?.summary.revision !== curRev ||
          result.editSeq !== seq || latestWc.editSeq !== seq
        ) {
          return null;
        }

        const owned = { ...result, sessionId: sid, stepId: targetStepId, revision: curRev };
        projectionRef.current = owned;
        setProjection(owned);
        return result;
      } catch (err) {
        if (controller.signal.aborted || !mountedRef.current || sessionIdRef.current !== sid) return null;
        if (isForgeInstanceChangedError(err)) markInstanceChanged();
        else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
        return null;
      } finally {
        if (projectionRequest.current === controller && mountedRef.current) {
          projectionRequest.current = null;
          setProjecting(false);
          projectingRef.current = false;
        }
      }
    },
    [markInstanceChanged, markRestoreGenMismatch],
  );

  const resultReady = Boolean(finalActions.activeResultStep &&
    isStepContentLoaded(finalActions.activeResultStep) && assessForgeStep(finalActions.activeResultStep).canSave);
  const resultEditSeq = resultId ? workByStep[resultId]?.editSeq ?? 0 : 0;
  React.useEffect(() => {
    if (!resultReady || !resultId || !sessionId || !capabilities.has("projection") ||
        restoreGenMismatch || instanceChanged || !contextReady) {
      setProjection(null);
      projectionRef.current = null;
      setProjecting(false);
      projectingRef.current = false;
      return;
    }
    const timer = setTimeout(() => void requestProjection(resultId), resultEditSeq ? 140 : 0);
    return () => {
      clearTimeout(timer);
      projectionRequest.current?.abort();
    };
  }, [capabilities, contextReady, instanceChanged, requestProjection, restoreGenMismatch, resultEditSeq,
    resultId, resultReady, serverSession?.summary.revision, sessionId]);

  const updateWork = React.useCallback(
    (targetStepId: string | null, change: (current: ForgeWorkCopy) => ForgeWorkCopy) => {
      const key = targetStepId ?? "";
      const prev = workByStepRef.current[key] ?? createEmptyForgeWorkCopy();
      const rawNext = change(prev);

      const selectionChanged =
        !areStringArraysEqual(prev.selectedIds, rawNext.selectedIds) ||
        prev.originalFormat !== rawNext.originalFormat;
      const contentChanged =
        !areStringRecordsEqual(prev.editsByBlock, rawNext.editsByBlock) || selectionChanged;

      // When patch selection or format toggle overlaps with hand-edited blocks,
      // preserve the user's edits and flag conflictBlockIds for in-place 3-way resolution.
      let conflictBlockIds = rawNext.conflictBlockIds;
      if (selectionChanged && targetStepId && Object.keys(rawNext.editsByBlock).length > 0) {
        const editedIds = Object.keys(rawNext.editsByBlock);
        const flagged = new Set(conflictBlockIds);
        if (prev.originalFormat !== rawNext.originalFormat) {
          for (const bid of editedIds) flagged.add(bid);
        } else {
          const step = serverSessionRef.current?.steps.find((s) => s.id === targetStepId) ?? null;
          const items = step?.output?.items ?? [];
          const allItemIds = items.map((it) => it.id);
          const prevSet = new Set(prev.selectedIds ?? allItemIds);
          const nextSet = new Set(rawNext.selectedIds ?? allItemIds);
          const affectedBlocks = new Set<string>();
          for (const item of items) {
            if (prevSet.has(item.id) !== nextSet.has(item.id)) {
              for (const tId of item.targets ?? []) affectedBlocks.add(tId);
              for (const p of item.patches ?? []) {
                if (p.blockId) affectedBlocks.add(p.blockId);
              }
            }
          }
          for (const bid of editedIds) {
            if (affectedBlocks.has(bid)) flagged.add(bid);
          }
        }
        conflictBlockIds = Array.from(flagged);
      }

      const next: ForgeWorkCopy = contentChanged
        ? {
            ...rawNext,
            conflictBlockIds,
            editSeq: Math.max(prev.editSeq, rawNext.editSeq) + 1,
            // Content changes clear saved state; anchor/tab changes preserve it.
            savedStyleId: null,
            savedDigest: null,
          }
        : rawNext;

      // If a save was waiting on a prior editSeq, release it immediately so stale view is never saved.
      const nextMap = { ...workByStepRef.current, [key]: next };
      workByStepRef.current = nextMap;
      setWorkByStep(nextMap);
      // Invalidate stale preview when selections/edits change.
      if (contentChanged) {
        setPreviewPane(null);
      }
      persistCurrentRecordLocally({ nextByStep: nextMap });

    },
    [persistCurrentRecordLocally],
  );

  const handleAnchor = React.useCallback(
    (anchor: ForgeAnchor) => {
      const prev = workByStepRef.current[""] ?? createEmptyForgeWorkCopy();
      const next: ForgeWorkCopy = { ...prev, anchor };
      const nextMap = { ...workByStepRef.current, "": next };
      workByStepRef.current = nextMap;
      // Persist anchor on scroll idle, not every frame.
      if (anchorSaveTimerRef.current !== null) clearTimeout(anchorSaveTimerRef.current);
      anchorSaveTimerRef.current = setTimeout(() => {
        anchorSaveTimerRef.current = null;
        persistCurrentRecordLocally({ nextByStep: workByStepRef.current });
      }, 350);
    },
    [persistCurrentRecordLocally],
  );

  const consumeTarget = React.useCallback(() => {
    setMissingTarget(null);
  }, []);

  // ---- Analysis Freshness Polling (runs after draft commits so server checks latest revision) ----
  const analysisStepForFreshness =
    method === "blend" || method === "temper" ? finalActions.activeAnalysisStep : null;
  const committedRevisionForFreshness = serverSession?.summary.revision ?? null;

  React.useEffect(() => {
    if (
      !sessionId ||
      !analysisStepForFreshness ||
      !capabilities.has("freshness") ||
      restoreGenMismatch ||
      instanceChanged ||
      forgeUnsupported
    ) {
      setFreshness(null);
      return;
    }
    // Backend `analysisFreshness` reads the committed draft and enforces `baseRevision == session.revision`.
    // Wait until pending draft edits finish flushing so we never check stale pre-commit state.
    if (isDirty || committedRevisionForFreshness === null) return;
    const curGen = boundRestoreGenRef.current;
    if (curGen === null) return;

    let cancelled = false;
    const controller = new AbortController();
    const timer = setTimeout(() => {
      void forgeApi
        .analysisFreshness(
          sessionId,
          {
            operationId: createDistillOperationId(),
            restoreGeneration: curGen,
            baseRevision: committedRevisionForFreshness,
            method,
            action: method === "blend" ? "compose" : "revise_and_retest",
            stepId: analysisStepForFreshness.id,
          },
          { signal: controller.signal },
        )
        .then((res) => {
          if (!cancelled && sessionIdRef.current === sessionId) {
            setFreshness(res);
          }
        })
        .catch((err) => {
          if (isForgeInstanceChangedError(err)) markInstanceChanged();
          else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
          // Non-fatal: server still verifies freshness at run time.
        });
    }, FRESHNESS_DEBOUNCE_MS);

    return () => {
      cancelled = true;
      clearTimeout(timer);
      controller.abort();
    };
  }, [
    analysisStepForFreshness?.id,
    capabilities,
    committedRevisionForFreshness,
    forgeUnsupported,
    instanceChanged,
    isDirty,
    markInstanceChanged,
    markRestoreGenMismatch,
    method,
    restoreGenMismatch,
    sessionId,
  ]);

  // ---- Flush Draft Atomically ----
  const flushDraft = React.useCallback(
    async (options?: { allowCreateIfMeaningful?: boolean; forceCreate?: boolean }): Promise<FlushResult> => {
      clearAutosaveTimer();

      const flushKey = `${methodRef.current}:${sessionIdRef.current ?? "new"}`;
      if (flushInFlightRef.current && flushInFlightRef.current.key === flushKey) {
        const first = await flushInFlightRef.current.promise;
        if (!first.ok) return first;
        const afterKey = `${methodRef.current}:${sessionIdRef.current ?? "new"}`;
        const expectedAfterKey = `${methodRef.current}:${first.sessionId ?? "new"}`;
        if (
          mountedRef.current &&
          isDirtyRef.current &&
          !restoreGenMismatchRef.current &&
          !instanceChangedRef.current &&
          !conflictRef.current &&
          afterKey === expectedAfterKey
        ) {
          return flushDraft(options);
        }
        return first;
      }

      const run = async (): Promise<FlushResult> => {
        flushPendingLocalRecord();
        const startEpoch = getForgeWriteEpoch();
        const curSessionId = sessionIdRef.current;
        const curMethod = methodRef.current;
        const curDraft = draftRef.current;
        const startVersion = draftVersionRef.current;
        const startUpdatedAt = draftUpdatedAtRef.current || Date.now();
        const curSession = serverSessionRef.current;
        const curRevision = isDirtyRef.current ? draftBaseRevisionRef.current : curSession?.summary.revision ?? draftBaseRevisionRef.current;

        if (forgeUnsupportedRef.current) {
          return {
            ok: false,
            sessionId: curSessionId,
            revision: curRevision,
            restoreGeneration: boundRestoreGenRef.current,
            reason: "error",
          };
        }
        if (instanceChangedRef.current) {
          return {
            ok: false,
            sessionId: curSessionId,
            revision: curRevision,
            restoreGeneration: boundRestoreGenRef.current,
            reason: "instance_changed",
          };
        }
        if (restoreGenMismatchRef.current) {
          return {
            ok: false,
            sessionId: curSessionId,
            revision: curRevision,
            restoreGeneration: boundRestoreGenRef.current,
            reason: "restore_generation",
          };
        }

        if (!(await ensureClientContextBound())) {
          return {
            ok: false,
            sessionId: curSessionId,
            revision: curRevision,
            restoreGeneration: boundRestoreGenRef.current,
            reason: instanceChangedRef.current
              ? "instance_changed"
              : restoreGenMismatchRef.current
                ? "restore_generation"
                : "error",
          };
        }

        let curRestoreGen = boundRestoreGenRef.current;
        if (curRestoreGen === null) {
          if (curSessionId) {
            return {
              ok: false,
              sessionId: curSessionId,
              revision: curRevision,
              restoreGeneration: null,
              reason: "error",
            };
          }
          try {
            const lib = await forgeApi.library({ method: curMethod, deleted: false });
            if (getForgeWriteEpoch() !== startEpoch) {
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: null, reason: "error" };
            }
            if (!observeServerRestoreGeneration(lib.restoreGeneration)) {
              return {
                ok: false,
                sessionId: null,
                revision: 0,
                restoreGeneration: boundRestoreGenRef.current,
                reason: "restore_generation",
              };
            }
            curRestoreGen = boundRestoreGenRef.current;
          } catch (err) {
            if (isForgeUnsupportedError(err)) markForgeUnsupported();
            else if (isForgeInstanceChangedError(err)) {
              markInstanceChanged();
              setDraftSaveState("error");
              setDraftSaveError(err);
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: null, reason: "instance_changed" };
            } else if (isForgeRestoreGenerationError(err)) {
              markRestoreGenMismatch();
              setDraftSaveState("error");
              setDraftSaveError(err);
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: null, reason: "restore_generation" };
            }
            setDraftSaveState("error");
            setDraftSaveError(err);
            return { ok: false, sessionId: null, revision: 0, restoreGeneration: null, reason: "error" };
          }
        }

        if (curRestoreGen === null) {
          return { ok: false, sessionId: curSessionId, revision: curRevision, restoreGeneration: null, reason: "error" };
        }

        if (getForgeWriteEpoch() !== startEpoch || !mountedRef.current ||
            curMethod !== methodRef.current || curSessionId !== sessionIdRef.current || conflictRef.current) {
          return { ok: false, sessionId: curSessionId, revision: curRevision, restoreGeneration: curRestoreGen, reason: "conflict" };
        }
        if (curSessionId && !isDirtyRef.current) {
          return {
            ok: true,
            sessionId: curSessionId,
            revision: curRevision,
            restoreGeneration: curRestoreGen,
          };
        }

        const commitExistingDraft = async (
          targetId: string,
          startRevision: number,
          draftToCommit: ForgeDraft,
          snapshotVersion: number,
          snapshotUpdatedAt: number,
        ): Promise<FlushResult> => {
          let effectiveRev = startRevision;
          let reuseOpId: string | null = null;
          const pendingOp =
            pendingDraftOpRef.current ?? readLocalForgeDraft(curMethod, targetId)?.pendingOp ?? null;

          if (pendingOp) {
            if (pendingOp.restoreGeneration !== curRestoreGen) {
              markRestoreGenMismatch();
              return {
                ok: false,
                sessionId: targetId,
                revision: effectiveRev,
                restoreGeneration: curRestoreGen,
                reason: "restore_generation",
              };
            }
            try {
              const recovered = await forgeApi.operation(
                pendingOp.operationId,
                pendingOp.restoreGeneration,
              );
              if (getForgeWriteEpoch() !== startEpoch) {
                return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "error" };
              }
              if (recovered) {
                pendingDraftOpRef.current = null;
                effectiveRev = Math.max(effectiveRev, recovered.revision);
                draftBaseRevisionRef.current = effectiveRev;
                if (mountedRef.current && sessionIdRef.current === targetId) {
                  const latest = serverSessionRef.current;
                  if (latest && latest.summary.id === targetId) {
                    const updated: ForgeSession = {
                      ...latest,
                      summary: {
                        ...latest.summary,
                        revision: Math.max(latest.summary.revision, recovered.revision),
                        seq: Math.max(latest.summary.seq, recovered.seq),
                      },
                    };
                    serverSessionRef.current = updated;
                    setServerSession(updated);
                    queryClient.setQueryData(FORGE_QUERY_KEYS.session(targetId), updated);
                  }
                }
                if (pendingOp.draftUpdatedAt === snapshotUpdatedAt) {
                  if (mountedRef.current && sessionIdRef.current === targetId) {
                    if (draftVersionRef.current === snapshotVersion) {
                      isDirtyRef.current = false;
                      setIsDirty(false);
                      setDraftSaveState("idle");
                      persistCurrentRecordLocally({
                        targetMethod: curMethod,
                        targetSessionId: targetId,
                        dirty: false,
                        baseRevision: effectiveRev,
                        immediate: true,
                      });
                    } else {
                      persistCurrentRecordLocally({
                        targetMethod: curMethod,
                        targetSessionId: targetId,
                        dirty: true,
                        baseRevision: effectiveRev,
                        immediate: true,
                      });
                    }
                  }
                  void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
                  void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(curMethod, false) });
                  return {
                    ok: true,
                    sessionId: targetId,
                    revision: effectiveRev,
                    restoreGeneration: curRestoreGen,
                  };
                }
              } else {
                pendingDraftOpRef.current = null;
                if (pendingOp.draftUpdatedAt === snapshotUpdatedAt) {
                  reuseOpId = pendingOp.operationId;
                }
              }
            } catch (probeErr) {
              if (isForgeRestoreGenerationError(probeErr)) {
                markRestoreGenMismatch();
                setDraftSaveState("error");
                setDraftSaveError(probeErr);
                return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "restore_generation" };
              }
              if (isForgeInstanceChangedError(probeErr)) {
                markInstanceChanged();
                setDraftSaveState("error");
                setDraftSaveError(probeErr);
                return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "instance_changed" };
              }
              setDraftSaveState("error");
              setDraftSaveError(probeErr);
              return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "error" };
            }
          }

          setDraftSaveState("saving");
          setDraftSaveError(null);
          const opId = reuseOpId ?? createDistillOperationId();
          const draftCmd: ForgeCommand = {
            operationId: opId,
            restoreGeneration: curRestoreGen,
            baseRevision: effectiveRev,
            method: curMethod,
            draft: draftToCommit,
          };

          const finishDraftSuccess = (receipt: ForgeReceipt): FlushResult => {
            pendingDraftOpRef.current = null;
            draftBaseRevisionRef.current = receipt.revision;
            if (mountedRef.current && sessionIdRef.current === targetId && getForgeWriteEpoch() === startEpoch) {
              const latest = serverSessionRef.current;
              if (latest && latest.summary.id === targetId) {
                const updated: ForgeSession = {
                  ...latest,
                  summary: {
                    ...latest.summary,
                    revision: Math.max(latest.summary.revision, receipt.revision),
                    seq: Math.max(latest.summary.seq, receipt.seq),
                    title: draftToCommit.title || latest.summary.title,
                  },
                  draft: draftToCommit,
                };
                serverSessionRef.current = updated;
                setServerSession(updated);
                queryClient.setQueryData(FORGE_QUERY_KEYS.session(targetId), updated);
              }
              if (draftVersionRef.current === snapshotVersion) {
                isDirtyRef.current = false;
                setIsDirty(false);
                setDraftSaveState("idle");
                persistCurrentRecordLocally({
                  targetMethod: curMethod,
                  targetSessionId: targetId,
                  dirty: false,
                  baseRevision: receipt.revision,
                  immediate: true,
                });
              } else {
                persistCurrentRecordLocally({
                  targetMethod: curMethod,
                  targetSessionId: targetId,
                  dirty: true,
                  baseRevision: receipt.revision,
                  immediate: true,
                });
                setDraftSaveState("dirty");
                if (!restoreGenMismatchRef.current && !instanceChangedRef.current && !conflictRef.current) {
                  autosaveTimerRef.current = setTimeout(() => {
                    autosaveTimerRef.current = null;
                    if (restoreGenMismatchRef.current || instanceChangedRef.current || conflictRef.current) return;
                    void flushDraft({ allowCreateIfMeaningful: true });
                  }, DRAFT_AUTOSAVE_MS);
                }
              }
            }
            void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
            void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(curMethod, false) });
            return {
              ok: true,
              sessionId: targetId,
              revision: receipt.revision,
              restoreGeneration: curRestoreGen,
            };
          };

          try {
            const receipt = await forgeApi.mutate(targetId, "draft", draftCmd);
            return finishDraftSuccess(receipt);
          } catch (err) {
            if (isForgeInstanceChangedError(err)) {
              markInstanceChanged();
              setDraftSaveState("error");
              setDraftSaveError(err);
              return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "instance_changed" };
            }
            if (isForgeRestoreGenerationError(err)) {
              markRestoreGenMismatch();
              setDraftSaveState("error");
              setDraftSaveError(err);
              return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "restore_generation" };
            }
            if (isNetworkTransportError(err)) {
              try {
                const recovered = await forgeApi.operation(opId, curRestoreGen);
                if (recovered) return finishDraftSuccess(recovered);
              } catch (recoveryErr) {
                if (isForgeRestoreGenerationError(recoveryErr)) {
                  markRestoreGenMismatch();
                  setDraftSaveState("error");
                  setDraftSaveError(recoveryErr);
                  return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "restore_generation" };
                }
                if (isForgeInstanceChangedError(recoveryErr)) {
                  markInstanceChanged();
                  setDraftSaveState("error");
                  setDraftSaveError(recoveryErr);
                  return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "instance_changed" };
                }
              }
              const nextPending: PersistedForgeDraftOp = {
                operationId: opId,
                restoreGeneration: curRestoreGen,
                baseRevision: effectiveRev,
                draftUpdatedAt: snapshotUpdatedAt,
              };
              if (mountedRef.current && sessionIdRef.current === targetId) {
                pendingDraftOpRef.current = nextPending;
              }
              persistCurrentRecordLocally({
                targetMethod: curMethod,
                targetSessionId: targetId,
                dirty: true,
                baseRevision: effectiveRev,
                immediate: true,
              });
              setDraftSaveState("error");
              setDraftSaveError(err);
              return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "error" };
            }
            if (isForgeRevisionConflictError(err)) {
              const fresh = await forgeApi.get(targetId).catch(() => null);
              if (fresh && !observeServerRestoreGeneration(fresh.restoreGeneration)) {
                setDraftSaveState("error");
                setDraftSaveError(err);
                return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "restore_generation" };
              }
              if (fresh && mountedRef.current && sessionIdRef.current === targetId) {
                applyServerSession(fresh, { forceDraft: false });
                const nextConflict: ConflictState = {
                  localDraft: draftRef.current,
                  baseRevision: effectiveRev,
                  remoteSession: fresh,
                };
                conflictRef.current = nextConflict;
                setConflict(nextConflict);
                openRightPane("conflict");
              }
              setDraftSaveState("error");
              setDraftSaveError(err);
              return {
                ok: false,
                sessionId: targetId,
                revision: fresh?.summary.revision ?? effectiveRev,
                restoreGeneration: curRestoreGen,
                reason: "conflict",
              };
            }
            setDraftSaveState("error");
            setDraftSaveError(err);
            return { ok: false, sessionId: targetId, revision: effectiveRev, restoreGeneration: curRestoreGen, reason: "error" };
          }
        };

        if (!curSessionId) {
          const meaningful = hasMeaningfulForgeDraft(curDraft);
          if ((!meaningful && !options?.forceCreate) || (!options?.allowCreateIfMeaningful && !options?.forceCreate)) {
            return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "empty" };
          }

          const snapshotVersion = startVersion;

          const finishCreateSuccess = async (
            receipt: ForgeReceipt,
            createdDraftMatchesSnapshot: boolean,
          ): Promise<FlushResult> => {
            if (getForgeWriteEpoch() !== startEpoch || !mountedRef.current || methodRef.current !== curMethod || sessionIdRef.current) {
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "error" };
            }
            // Migrate work copy key: write new key FIRST, then remove old key.
            const currentByStep = workByStepRef.current;
            const stillOnNew =
              mountedRef.current &&
              getForgeWriteEpoch() === startEpoch &&
              methodRef.current === curMethod &&
              !sessionIdRef.current;
            const editedAfterSnapshot =
              !createdDraftMatchesSnapshot || (stillOnNew && draftVersionRef.current !== snapshotVersion);

            if (Object.keys(currentByStep).length > 0 || editedAfterSnapshot) {
              writeLocalForgeDraft(curMethod, receipt.sessionId, {
                draft: stillOnNew ? draftRef.current : curDraft,
                baseRevision: receipt.revision,
                updatedAt: draftUpdatedAtRef.current || Date.now(),
                restoreGeneration: curRestoreGen,
                pendingOp: null,
                byStep: currentByStep,
                dirty: editedAfterSnapshot,
                storageScopeId: getBoundForgeInstanceId(),
              });
            }
            if (lostOperationRef.current?.verb === "create") persistAndSetLostOp(curMethod, null, null);
            if (!editedAfterSnapshot || getForgeStorageStatus() === "ok") writeLocalForgeDraft(curMethod, null, undefined);

            if (stillOnNew) {
              promotedSessionRef.current = { method: curMethod, sessionId: receipt.sessionId };
              sessionIdRef.current = receipt.sessionId;
              draftBaseRevisionRef.current = receipt.revision;
              pendingDraftOpRef.current = null;
              if (!editedAfterSnapshot) {
                isDirtyRef.current = false;
                setIsDirty(false);
                setDraftSaveState("idle");
              } else {
                isDirtyRef.current = true;
                setIsDirty(true);
                setDraftSaveState("dirty");
                if (!restoreGenMismatchRef.current && !instanceChangedRef.current && !conflictRef.current) {
                  autosaveTimerRef.current = setTimeout(() => {
                    autosaveTimerRef.current = null;
                    if (restoreGenMismatchRef.current || instanceChangedRef.current || conflictRef.current) return;
                    void flushDraft({ allowCreateIfMeaningful: true });
                  }, DRAFT_AUTOSAVE_MS);
                }
              }
              onSessionChange({ sessionId: receipt.sessionId, replace: true });
              void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
              void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(curMethod, false) });
            }
            const refreshed = await forgeApi.get(receipt.sessionId).catch(() => null);
            if (refreshed && mountedRef.current && sessionIdRef.current === receipt.sessionId) {
              applyServerSession(refreshed);
            }
            if (!createdDraftMatchesSnapshot && stillOnNew) {
              return commitExistingDraft(
                receipt.sessionId,
                refreshed?.summary.revision ?? receipt.revision,
                draftRef.current,
                draftVersionRef.current,
                draftUpdatedAtRef.current || Date.now(),
              );
            }
            return {
              ok: true,
              sessionId: receipt.sessionId,
              revision: refreshed?.summary.revision ?? receipt.revision,
              restoreGeneration: curRestoreGen,
            };
          };

          // Deduplicate against prior response-lost `create`
          const priorLostCreate = readLocalForgeLostOp(curMethod, null);
          if (priorLostCreate && priorLostCreate.verb === "create") {
            if (priorLostCreate.cmd.restoreGeneration !== curRestoreGen) {
              markRestoreGenMismatch();
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "restore_generation" };
            }
            try {
              const recovered = await forgeApi.operation(
                priorLostCreate.cmd.operationId,
                priorLostCreate.cmd.restoreGeneration,
              );
              if (recovered) {
                const sameDraft =
                  !priorLostCreate.indexOnly &&
                  JSON.stringify(curDraft) === JSON.stringify(priorLostCreate.cmd.draft ?? null);
                return finishCreateSuccess(recovered, sameDraft);
              }
              setDraftSaveState("error");
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "error" };
            } catch (probeErr) {
              if (isForgeRestoreGenerationError(probeErr)) {
                markRestoreGenMismatch();
                setDraftSaveState("error");
                setDraftSaveError(probeErr);
                return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "restore_generation" };
              }
              if (isForgeInstanceChangedError(probeErr)) {
                markInstanceChanged();
                setDraftSaveState("error");
                setDraftSaveError(probeErr);
                return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "instance_changed" };
              }
              setDraftSaveState("error");
              setDraftSaveError(probeErr);
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "error" };
            }
          }

          setDraftSaveState("saving");
          setDraftSaveError(null);
          const opId = createDistillOperationId();
          const createCmd: ForgeCommand = {
            operationId: opId,
            restoreGeneration: curRestoreGen,
            method: curMethod,
            draft: curDraft,
          };
          try {
            const receipt = await forgeApi.create(createCmd);
            return finishCreateSuccess(receipt, true);
          } catch (err) {
            if (isForgeUnsupportedError(err)) {
              markForgeUnsupported();
              setDraftSaveState("error");
              setDraftSaveError(err);
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "error" };
            }
            if (isForgeInstanceChangedError(err)) {
              markInstanceChanged();
              setDraftSaveState("error");
              setDraftSaveError(err);
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "instance_changed" };
            }
            if (isForgeRestoreGenerationError(err)) {
              markRestoreGenMismatch();
              setDraftSaveState("error");
              setDraftSaveError(err);
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "restore_generation" };
            }
            if (isNetworkTransportError(err)) {
              try {
                const recovered = await forgeApi.operation(opId, curRestoreGen);
                if (recovered) return finishCreateSuccess(recovered, true);
              } catch (recoveryErr) {
                if (isForgeRestoreGenerationError(recoveryErr)) {
                  markRestoreGenMismatch();
                  setDraftSaveState("error");
                  setDraftSaveError(recoveryErr);
                  return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "restore_generation" };
                }
                if (isForgeInstanceChangedError(recoveryErr)) {
                  markInstanceChanged();
                  setDraftSaveState("error");
                  setDraftSaveError(recoveryErr);
                  return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "instance_changed" };
                }
              }
              persistAndSetLostOp(curMethod, null, {
                sessionId: null,
                method: curMethod,
                verb: "create",
                cmd: createCmd,
                runId: null,
                createdAt: Date.now(),
                storageScopeId: getBoundForgeInstanceId(),
              });
              setDraftSaveState("error");
              setDraftSaveError(err);
              return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "error" };
            }
            setDraftSaveState("error");
            setDraftSaveError(err);
            return { ok: false, sessionId: null, revision: 0, restoreGeneration: curRestoreGen, reason: "error" };
          }
        }

        return commitExistingDraft(
          curSessionId,
          curRevision,
          curDraft,
          startVersion,
          startUpdatedAt,
        );
      };

      const entry = { key: flushKey, promise: null as unknown as Promise<FlushResult> };
      entry.promise = run().finally(() => {
        if (flushInFlightRef.current === entry) flushInFlightRef.current = null;
      });
      flushInFlightRef.current = entry;
      return entry.promise;
    },
    [
      applyServerSession,
      clearAutosaveTimer,
      ensureClientContextBound,
      flushPendingLocalRecord,
      markForgeUnsupported,
      markInstanceChanged,
      markRestoreGenMismatch,
      observeServerRestoreGeneration,
      onSessionChange,
      openRightPane,
      persistAndSetLostOp,
      persistCurrentRecordLocally,
      queryClient,
    ],
  );

  // Local immediate draft edit handler
  const handleDraftChange = React.useCallback(
    (nextDraft: ForgeDraft) => {
      const alreadyDirty = isDirtyRef.current;
      draftVersionRef.current += 1;
      const now = Math.max(Date.now(), draftUpdatedAtRef.current + 1);
      draftUpdatedAtRef.current = now;
      draftRef.current = nextDraft;
      setDraft(nextDraft);
      isDirtyRef.current = true;
      setIsDirty(true);
      setDraftSaveState("dirty");
      setDraftSaveError(null);
      // Invalidate old preview when draft changes.
      setPreviewPane(null);

      const curRevision = alreadyDirty ? draftBaseRevisionRef.current : serverSessionRef.current?.summary.revision ?? draftBaseRevisionRef.current;
      draftBaseRevisionRef.current = curRevision;
      persistCurrentRecordLocally({
        nextDraft,
        dirty: true,
        baseRevision: curRevision,
        updatedAt: now,
      });

      clearAutosaveTimer();
      if (
        restoreGenMismatchRef.current ||
        instanceChangedRef.current ||
        conflictRef.current ||
        forgeUnsupportedRef.current
      ) {
        return;
      }
      autosaveTimerRef.current = setTimeout(() => {
        autosaveTimerRef.current = null;
        if (
          restoreGenMismatchRef.current ||
          instanceChangedRef.current ||
          conflictRef.current ||
          forgeUnsupportedRef.current
        ) {
          return;
        }
        void flushDraft({ allowCreateIfMeaningful: true });
      }, DRAFT_AUTOSAVE_MS);
    },
    [clearAutosaveTimer, flushDraft, persistCurrentRecordLocally],
  );

  // beforeunload only triggers when there is actual unsaved / conflict / storage risk.
  const hasUnsavedLeaveRisk = React.useCallback((): boolean => {
    return (
      isDirtyRef.current ||
      hasAnyUnsavedWorkEdits(workByStepRef.current) ||
      Boolean(lostOperationRef.current) ||
      Boolean(conflictRef.current) ||
      Boolean(pendingDraftOpRef.current)
    );
  }, []);

  React.useEffect(() => {
    const onBeforeUnload = (event: BeforeUnloadEvent) => {
      flushPendingLocalRecord();
      if (hasUnsavedLeaveRisk()) {
        event.preventDefault();
        event.returnValue = "";
      }
    };
    if (typeof window !== "undefined") {
      window.addEventListener("beforeunload", onBeforeUnload);
      return () => window.removeEventListener("beforeunload", onBeforeUnload);
    }
  }, [flushPendingLocalRecord, hasUnsavedLeaveRisk]);

  // Router-level coverage includes browser Back and jumps from nested work panels.
  const leaveBlocker = useBlocker(({ currentLocation, nextLocation }) => {
    if (!hasUnsavedLeaveRisk() || loginEpoch.current !== getForgeWriteEpoch()) return false;
    const next = new URLSearchParams(nextLocation.search);
    return currentLocation.pathname !== nextLocation.pathname || next.get("view") !== "forge" ||
      next.get("method") !== methodRef.current || next.get("session") !== sessionIdRef.current;
  });
  React.useEffect(() => {
    if (leaveBlocker.state !== "blocked") return;
    flushPendingLocalRecord();
    if (!hasUnsavedLeaveRisk()) leaveBlocker.proceed();
    else closeRightPane();
  }, [closeRightPane, flushPendingLocalRecord, hasUnsavedLeaveRisk, leaveBlocker]);

  // Flush before deliberate navigation. The router handles any remaining edits.
  const attemptLeave = React.useCallback(
    async (proceed: () => void) => {
      clearAutosaveTimer();
      flushPendingLocalRecord();
      if (
        isDirtyRef.current &&
        !restoreGenMismatchRef.current &&
        !instanceChangedRef.current &&
        !conflictRef.current &&
        !forgeUnsupportedRef.current
      ) {
        await flushDraft({ allowCreateIfMeaningful: Boolean(sessionIdRef.current) });
      }
      if (mountedRef.current && loginEpoch.current === getForgeWriteEpoch()) proceed();
    },
    [clearAutosaveTimer, flushDraft, flushPendingLocalRecord],
  );

  // Reconcile a successful receipt from mutate / save-visible / operation recovery
  const reconcileReceipt = React.useCallback(
    async (verb: string, cmd: ForgeCommand, receipt: ForgeReceipt, savedDigest?: string | null, savedSeq?: number) => {
      if (!mountedRef.current || loginEpoch.current !== getForgeWriteEpoch() ||
          (verb !== "create" && verb !== "transfer" && receipt.sessionId && receipt.sessionId !== sessionIdRef.current)) return;
      if (receipt.replayed) {
        toast.info(t("run.replayedNotice"));
      }
      const targetMethod = isForgeMethod(cmd.method) ? cmd.method : methodRef.current;
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(targetMethod, false) });
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.methodStatus() });

      if (verb === "create" && receipt.sessionId) {
        const changed = !cmd.draft || JSON.stringify(cmd.draft) !== JSON.stringify(draftRef.current);
        if (changed || Object.keys(workByStepRef.current).length) {
          persistCurrentRecordLocally({ targetMethod, targetSessionId: receipt.sessionId, dirty: changed, baseRevision: receipt.revision, immediate: true });
        }
        if (!changed || getForgeStorageStatus() === "ok") writeLocalForgeDraft(targetMethod, null, undefined);
        if (mountedRef.current && methodRef.current === targetMethod && !sessionIdRef.current) {
          promotedSessionRef.current = { method: targetMethod, sessionId: receipt.sessionId };
          sessionIdRef.current = receipt.sessionId;
          draftBaseRevisionRef.current = receipt.revision;
          pendingDraftOpRef.current = null;
          isDirtyRef.current = changed;
          setIsDirty(changed);
          setDraftSaveState(changed ? "dirty" : "idle");
          onSessionChange({ sessionId: receipt.sessionId, replace: true });
        }
      } else if ((verb === "save-style" || verb === "save-visible") && receipt.styleId) {
        void onRefreshStyles();
        const styleId = receipt.styleId;
        const stepKey = cmd.stepId ?? "";
        if (stepKey && receipt.sessionId === sessionIdRef.current && savedSeq !== undefined) {
          const curWc = workByStepRef.current[stepKey] ?? createEmptyForgeWorkCopy();
          // Only mark as saved if user did not keep editing while save was in-flight.
          const currentDigest = projectionRef.current?.digest ?? null;
          const stillMatches = curWc.editSeq === savedSeq && (!savedDigest ||
            (projectionRef.current?.stepId === stepKey && currentDigest === savedDigest));
          if (stillMatches) {
            const nextWc: ForgeWorkCopy = {
              ...curWc,
              savedStyleId: styleId,
              savedDigest: savedDigest ?? currentDigest,
            };
            const nextMap = { ...workByStepRef.current, [stepKey]: nextWc };
            workByStepRef.current = nextMap;
            setWorkByStep(nextMap);
            persistCurrentRecordLocally({ nextByStep: nextMap, immediate: true });
          }
        }
        toast.success(
          t("session.savedStyleToast", {
            name: cmd.name?.trim() || draftRef.current.title.trim() || t("session.untitled"),
          }),
          {
            duration: 6000,
            action: {
              label: t("session.openStyle"),
              onClick: () => onOpenStyle(styleId, "style"),
            },
          },
        );
      } else if (verb === "transfer" && receipt.sessionId) {
        void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library("blend", false) });
        const targetId = receipt.sessionId;
        toast.success(t("session.transferredToast"), {
          duration: 6000,
          action: {
            label: t("session.openTarget"),
            onClick: () =>
              onSessionChange({ method: "blend", sessionId: targetId, stepId: null, replace: false }),
          },
        });
      } else if (verb === "stop") {
        toast.info(t("run.stoppedToast"));
      } else if ((verb === "runs" || verb === "retry") && !receipt.replayed) {
        toast.success(t("run.acceptedToast"));
      }

      const refreshTarget =
        verb === "transfer" ? sessionIdRef.current : receipt.sessionId || sessionIdRef.current;
      if (refreshTarget) {
        const refreshed = await refreshSession(refreshTarget, {
          forceDraft: false,
        });
        if (receipt.stepId && refreshed) {
          void hydrateStep(refreshTarget, receipt.stepId);
        }
      }
    },
    [
      hydrateStep,
      onOpenStyle,
      onRefreshStyles,
      onSessionChange,
      persistCurrentRecordLocally,
      queryClient,
      refreshSession,
      t,
    ],
  );

  const resolveRunIdForAction = React.useCallback((partialCmd: Partial<ForgeCommand>): string | null => {
    const allSteps = serverSessionRef.current?.steps ?? [];
    // When explicit stepIds are provided (retry), resolve their exact runId first.
    if (partialCmd.stepIds && partialCmd.stepIds.length > 0) {
      const matched = allSteps.find((s) => partialCmd.stepIds!.includes(s.id));
      if (matched?.runId) return matched.runId;
    }
    if (serverSessionRef.current?.summary.activeRunId) {
      return serverSessionRef.current.summary.activeRunId;
    }
    for (let i = allSteps.length - 1; i >= 0; i -= 1) {
      if (allSteps[i].runId) return allSteps[i].runId;
    }
    return null;
  }, []);

  const getLatestStepsByUnitForRun = React.useCallback(
    (allSteps: readonly ForgeStep[], targetRunId: string): Map<string, ForgeStep> => {
      const latestByUnit = new Map<string, ForgeStep>();
      for (const step of allSteps) {
        if (step.runId !== targetRunId) continue;
        const prev = latestByUnit.get(step.unitKey);
        if (!prev || step.attempt >= prev.attempt) {
          latestByUnit.set(step.unitKey, step);
        }
      }
      return latestByUnit;
    },
    [],
  );

  // ---- Save Visible (new server `/save-visible`, legacy sequential fallback) ----
  const handleSaveVisible = React.useCallback(
    async (targetStepId: string) => {
      if (forgeUnsupportedRef.current || commandBusyCountRef.current) return;
      if (lostOperationRef.current) {
        toast.info(t("run.opLostDesc"));
        return;
      }
      const clickedSession = sessionIdRef.current;
      const clickedWork = workByStepRef.current[targetStepId];
      const epoch = getForgeWriteEpoch();
      if (instanceChangedRef.current) {
        toast.error(t("errors.forge_instance_changed"));
        return;
      }
      if (restoreGenMismatchRef.current) {
        toast.error(t("errors.restore_generation_changed"));
        return;
      }

      if (!(await ensureClientContextBound())) {
        toast.error(
          instanceChangedRef.current
            ? t("errors.forge_instance_changed")
            : restoreGenMismatchRef.current
              ? t("errors.restore_generation_changed")
              : t("errors.generic"),
        );
        return;
      }

      const sid = sessionIdRef.current;
      const curMethod = methodRef.current;
      const curGen = boundRestoreGenRef.current;
      if (!sid || curGen === null) {
        toast.error(t("errors.generic"));
        return;
      }

      if (sid !== clickedSession || epoch !== getForgeWriteEpoch() || commandBusyCountRef.current ||
          targetStepId !== resultIdRef.current || clickedWork !== workByStepRef.current[targetStepId]) return;
      const wc = clickedWork ?? createEmptyForgeWorkCopy();
      if (wc.conflictBlockIds.length > 0) {
        setMissingTarget({ sectionId: "result" });
        toast.info(
          isZh ? "请先处理同块手改和取舍的冲突，再存入文风库" : "Resolve conflicting block edits before saving",
        );
        return;
      }
      const targetStep = serverSessionRef.current?.steps.find((s) => s.id === targetStepId) ?? null;
      const saveName = computeDefaultSaveName(curMethod, draftRef.current, targetStep, wc, isZh);
      const curRev = serverSessionRef.current?.summary.revision ?? draftBaseRevisionRef.current;
      const startSeq = wc.editSeq;

      // Fixed operationId for this save attempt
      const saveOpId = createDistillOperationId();

      if (capabilitiesRef.current.has("projection")) {
        const proj = projectionRef.current;
        if (projectingRef.current || !proj?.digest || proj.stepId !== targetStepId ||
            proj.sessionId !== sid || proj.editSeq !== startSeq || proj.revision !== curRev) {
          if (!projectingRef.current) void requestProjection(targetStepId);
          toast.info(t("errors.forge_projection_changed"));
          return;
        }

        const cmd: ForgeCommand = {
          operationId: saveOpId,
          restoreGeneration: curGen,
          baseRevision: curRev,
          method: curMethod,
          stepId: targetStepId,
          edits: wc.editsByBlock,
          originalFormat: wc.originalFormat,
          name: saveName,
        };

        beginCommandBusy();
        try {
          const receipt = await forgeApi.saveVisible(sid, {
            command: cmd,
            selectedIds: wc.selectedIds,
            editSeq: startSeq,
            expectedDigest: proj.digest,
          });
          if (!mountedRef.current) return;
          await reconcileReceipt("save-visible", cmd, receipt, proj.digest, startSeq);
        } catch (err) {
          if (!mountedRef.current) return;
          if (isForgeProjectionChangedError(err)) {
            void requestProjection(targetStepId);
            toast.error(t("errors.forge_projection_changed"));
            return;
          }
          if (isForgeInstanceChangedError(err)) {
            markInstanceChanged();
            toast.error(t("errors.forge_instance_changed"));
            return;
          }
          if (isForgeRestoreGenerationError(err)) {
            markRestoreGenMismatch();
            toast.error(t("errors.restore_generation_changed"));
            return;
          }
          if (isForgeRevisionConflictError(err)) {
            void refreshSession(sid);
            void requestProjection(targetStepId);
            toast.error(formatForgeError(err, t, undefined, dictionary));
            return;
          }
          if (isNetworkTransportError(err)) {
            try {
              const recovered = await forgeApi.operation(saveOpId, curGen);
              if (recovered) {
                toast.success(t("run.opFoundToast"));
                await reconcileReceipt("save-visible", cmd, recovered, proj.digest, startSeq);
                return;
              }
            } catch (recoveryErr) {
              if (isForgeInstanceChangedError(recoveryErr)) {
                markInstanceChanged();
                toast.error(t("errors.forge_instance_changed"));
                return;
              }
              if (isForgeRestoreGenerationError(recoveryErr)) {
                markRestoreGenMismatch();
                toast.error(t("errors.restore_generation_changed"));
                return;
              }
              // Fall through to lost-op banner without switching protocols.
            }
            persistAndSetLostOp(curMethod, sid, {
              sessionId: sid,
              method: curMethod,
              verb: "save-visible",
              cmd,
              runId: null,
              createdAt: Date.now(),
              indexOnly: true,
              storageScopeId: getBoundForgeInstanceId(),
            });
            return;
          }
          toast.error(formatForgeError(err, t, undefined, dictionary));
        } finally {
          endCommandBusy();
        }
        return;
      }

      // Legacy server fallback: apply -> edit -> save-style sequentially with updated revisions.
      beginCommandBusy();
      try {
        let curStepId = targetStepId;
        let rev = curRev;
        if (wc.selectedIds !== null || wc.originalFormat) {
          const applyReceipt = await forgeApi.mutate(sid, "draft", {
            operationId: createDistillOperationId(),
            restoreGeneration: curGen,
            baseRevision: rev,
            method: curMethod,
            action: "apply",
            stepId: curStepId,
            itemIds: wc.selectedIds ?? [],
            originalFormat: wc.originalFormat,
          });
          rev = applyReceipt.revision;
          if (applyReceipt.stepId) curStepId = applyReceipt.stepId;
        }
        if (Object.keys(wc.editsByBlock).length > 0) {
          const editReceipt = await forgeApi.mutate(sid, "draft", {
            operationId: createDistillOperationId(),
            restoreGeneration: curGen,
            baseRevision: rev,
            method: curMethod,
            action: "edit",
            stepId: curStepId,
            edits: wc.editsByBlock,
          });
          rev = editReceipt.revision;
          if (editReceipt.stepId) curStepId = editReceipt.stepId;
        }
        const saveCmd: ForgeCommand = {
          operationId: saveOpId,
          restoreGeneration: curGen,
          baseRevision: rev,
          method: curMethod,
          stepId: curStepId,
          name: saveName,
        };
        const receipt = await forgeApi.mutate(sid, "save-style", saveCmd);
        if (!mountedRef.current) return;
        await reconcileReceipt("save-style", { ...saveCmd, stepId: targetStepId }, receipt, null, startSeq);
      } catch (err) {
        if (!mountedRef.current) return;
        if (isForgeInstanceChangedError(err)) markInstanceChanged();
        else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
        toast.error(formatForgeError(err, t, undefined, dictionary));
      } finally {
        endCommandBusy();
      }
    },
    [
      beginCommandBusy,
      dictionary,
      endCommandBusy,
      ensureClientContextBound,
      isZh,
      markInstanceChanged,
      markRestoreGenMismatch,
      persistAndSetLostOp,
      reconcileReceipt,
      refreshSession,
      requestProjection,
      t,
    ],
  );

  // ---- Copy raw output or create blank style ----
  const handleCopyDraftToStyle = React.useCallback(
    async (targetStepId: string) => {
      const targetStep = serverSessionRef.current?.steps.find((s) => s.id === targetStepId) ?? null;
      const wc = workByStepRef.current[targetStepId] ?? createEmptyForgeWorkCopy();
      const clickedSession = sessionIdRef.current;
      const rawText = (wc.editsByBlock.unclassified ?? targetStep?.output?.text ?? "").trim();
      const name = computeDefaultSaveName(methodRef.current, draftRef.current, targetStep, wc, isZh);

      beginCommandBusy();
      try {
        const created = await distillApi.createStyle({
          operationId: createDistillOperationId(),
          name,
          blocks: rawText
            ? [
                {
                  id: createDistillOperationId(),
                  title: isZh ? "未归类" : "Uncategorized",
                  content: rawText,
                  enabled: true,
                  orderIndex: 0,
                  origin: null,
                  revision: 0,
                  updatedAt: 0,
                },
              ]
            : [],
        });
        void onRefreshStyles();
        if (!mountedRef.current || loginEpoch.current !== getForgeWriteEpoch() || sessionIdRef.current !== clickedSession) return;
        const current = workByStepRef.current[targetStepId] ?? createEmptyForgeWorkCopy();
        if (targetStepId && current.editSeq === wc.editSeq) {
          const nextWc: ForgeWorkCopy = { ...current, savedStyleId: created.id, savedDigest: null };
          const nextMap = { ...workByStepRef.current, [targetStepId]: nextWc };
          workByStepRef.current = nextMap;
          setWorkByStep(nextMap);
          persistCurrentRecordLocally({ nextByStep: nextMap, immediate: true });
        }
        toast.success(t("session.savedStyleToast", { name: created.name || name }), {
          duration: 6000,
          action: {
            label: t("session.openStyle"),
            onClick: () => onOpenStyle(created.id, "style"),
          },
        });
      } catch (err) {
        toast.error(formatForgeError(err, t, undefined, dictionary));
      } finally {
        endCommandBusy();
      }
    },
    [beginCommandBusy, dictionary, endCommandBusy, isZh, onOpenStyle, onRefreshStyles, persistCurrentRecordLocally, t],
  );

  // ---- Core Command Dispatcher ----
  const executeCommand = React.useCallback(
    async (
      verb: string,
      partialCmd: Partial<ForgeCommand>,
      options?: { explicitRunId?: string | null; reuseOperationId?: string; sourceAction?: ForgeAction },
    ) => {
      if (forgeUnsupportedRef.current) return;
      if (instanceChangedRef.current) {
        toast.error(t("errors.forge_instance_changed"));
        return;
      }
      if (restoreGenMismatchRef.current) {
        toast.error(t("errors.restore_generation_changed"));
        return;
      }

      // Local-only verbs never call mutate
      if (verb === "save-visible") {
        const sidStep = partialCmd.stepId ?? finalActions.activeResultStep?.id;
        if (sidStep) void handleSaveVisible(sidStep);
        return;
      }
      if (verb === "copy-draft") {
        const sidStep = partialCmd.stepId ?? finalActions.activeResultStep?.id ?? "";
        void handleCopyDraftToStyle(sidStep);
        return;
      }
      if (verb === "assistant") {
        const styleId = partialCmd.targetId;
        if (styleId) {
          if (onOpenMerge) {
            onOpenMerge([{ styleId, versionMode: "current", blockIds: null }]);
          } else {
            onOpenStyle(styleId, "style");
          }
        }
        return;
      }
      if (verb === "source") {
        setSegment("source");
        return;
      }

      // Check SIWC model block before sending model requests
      if (verb === "runs" || verb === "retry") {
        if (lostOperationRef.current) {
          toast.info(t("run.opLostDesc"));
          return;
        }
        const activeModels = [draftRef.current.model, draftRef.current.writer, draftRef.current.reviewer];
        if (activeModels.some((m) => isTrialSelectionSiwc(settings, m))) {
          toast.error(t("models.siwcBlocked"));
          openRightPane("models");
          return;
        }
      }

      // Ensure X-Forge-Instance is bound before sending mutations/retries on non-legacy hosts,
      // preventing an unbound new web page from degrading into legacyRetryAll=true on the server.
      if (!(await ensureClientContextBound())) {
        toast.error(
          instanceChangedRef.current
            ? t("errors.forge_instance_changed")
            : restoreGenMismatchRef.current
              ? t("errors.restore_generation_changed")
              : t("errors.generic"),
        );
        return;
      }

      const capturedMethod = methodRef.current;
      let targetSessionId = sessionIdRef.current;
      let baseRevision = serverSessionRef.current?.summary.revision ?? draftBaseRevisionRef.current;
      let restoreGen: string | null = boundRestoreGenRef.current;

      // Stop runs immediately without waiting for draft save!
      flushPendingLocalRecord();
      const needsSession = verb !== "create" && verb !== "stop";
      if (needsSession && (isDirtyRef.current || !targetSessionId)) {
        const flushed = await flushDraft({
          allowCreateIfMeaningful: true,
          // `transfer` carries target blend's draft, NOT the compare draft!
          forceCreate: verb !== "transfer" && Boolean(partialCmd.draft),
        });
        if (!flushed.ok) {
          if (flushed.reason === "empty") toast.error(t("errors.empty_draft"));
          else if (flushed.reason === "conflict") toast.error(t("errors.revision_conflict"));
          else if (flushed.reason === "restore_generation") toast.error(t("errors.restore_generation_changed"));
          else if (flushed.reason === "instance_changed") toast.error(t("errors.forge_instance_changed"));
          else toast.error(formatForgeError(draftSaveError, t, undefined, dictionary));
          return;
        }
        targetSessionId = flushed.sessionId;
        baseRevision = flushed.revision;
        restoreGen = flushed.restoreGeneration;
      }

      if (
        !mountedRef.current ||
        methodRef.current !== capturedMethod ||
        (targetSessionId && sessionIdRef.current !== targetSessionId)
      ) {
        return;
      }

      if (restoreGenMismatchRef.current || instanceChangedRef.current) {
        toast.error(
          instanceChangedRef.current
            ? t("errors.forge_instance_changed")
            : t("errors.restore_generation_changed"),
        );
        return;
      }

      if (verb !== "create" && !targetSessionId) {
        toast.error(t("errors.empty_draft"));
        return;
      }
      if (restoreGen === null) {
        toast.error(t("errors.generic"));
        return;
      }

      if (commandBusyCountRef.current > 0 && verb !== "stop") return;
      if (lostOperationRef.current && verb !== "stop" && verb !== "preview") {
        toast.info(t("run.opLostDesc"));
        return;
      }

      const opId = options?.reuseOperationId || partialCmd.operationId || createDistillOperationId();
      const fullCmd: ForgeCommand = {
        ...partialCmd,
        operationId: opId,
        restoreGeneration: restoreGen,
        baseRevision: partialCmd.baseRevision ?? baseRevision,
        method: partialCmd.method || capturedMethod,
      };

      // If transfer was triggered from the bottom bar without an explicit target or draft,
      // default to a new Blend using the first valid style source from Compare (preserving pin/blocks/ranges).
      if (verb === "transfer" && !fullCmd.targetId && !fullCmd.draft) {
        const validStyleIds = new Set(styles.map((s) => s.id));
        const defaultPrimary = draftRef.current.sources.find(
          (s) => (s.kind ?? "style") === "style" && Boolean(s.styleId) && validStyleIds.has(s.styleId!),
        );
        if (!defaultPrimary) {
          toast.error(t("errors.primary_style_required"));
          setMissingTarget({ sectionId: "sources" });
          return;
        }
        fullCmd.draft = createEmptyForgeDraft({
          sources: [{ ...defaultPrimary, kind: "style" }],
        });
      }

      if (verb === "preview") {
        setPreviewLoading(true);
        openRightPane("preview");
        try {
          const preview = await forgeApi.preview(targetSessionId!, fullCmd);
          if (
            !mountedRef.current ||
            methodRef.current !== capturedMethod ||
            sessionIdRef.current !== targetSessionId
          ) {
            return;
          }
          setPreviewPane({
            preview,
            sourceAction: options?.sourceAction ?? {
              label: "",
              verb: "runs",
              command: partialCmd,
            },
          });
        } catch (err) {
          if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
          else if (isForgeInstanceChangedError(err)) markInstanceChanged();
          if (mountedRef.current && methodRef.current === capturedMethod && sessionIdRef.current === targetSessionId) {
            toast.error(formatForgeError(err, t, undefined, dictionary));
          }
        } finally {
          if (mountedRef.current) setPreviewLoading(false);
        }
        return;
      }

      // Track baseline editSeq / draftVersion before starting a run so incoming results do not interrupt edits.
      if (verb === "runs" || verb === "retry") {
        runBaselineDraftVersionRef.current = draftVersionRef.current;
        runBaselineEditSeqRef.current = activeWork.editSeq;
        setNewResultNoticeStepId(null);
      }

      const runId =
        verb === "stop" || verb === "retry"
          ? (options?.explicitRunId ?? resolveRunIdForAction(fullCmd))
          : null;

      // Retry must ALWAYS pass explicit, deduplicated latest-attempt stepIds (never empty list!).
      if (verb === "retry") {
        const dedupedStepIds = Array.from(
          new Set((fullCmd.stepIds ?? []).map((id) => id.trim()).filter(Boolean)),
        );
        if (!runId || dedupedStepIds.length === 0) {
          toast.error(t("errors.forge_run_not_retryable"));
          return;
        }
        const allSteps = serverSessionRef.current?.steps ?? [];
        const latestByUnit = getLatestStepsByUnitForRun(allSteps, runId);
        const byIdInRun = new Map(
          allSteps.filter((s) => s.runId === runId).map((s) => [s.id, s] as const),
        );
        const targets: ForgeStep[] = [];
        for (const reqId of dedupedStepIds) {
          const row = byIdInRun.get(reqId);
          if (!row) {
            toast.error(t("errors.forge_step_not_retryable"));
            if (targetSessionId) void refreshSession(targetSessionId);
            return;
          }
          if (latestByUnit.get(row.unitKey)?.id !== row.id) {
            toast.error(t("errors.forge_step_superseded"));
            if (targetSessionId) void refreshSession(targetSessionId);
            return;
          }
          if (
            row.status !== "failed" &&
            row.status !== "stopped" &&
            row.status !== "partial" &&
            row.status !== "unconfirmed"
          ) {
            toast.error(t("errors.forge_step_not_retryable"));
            return;
          }
          targets.push(row);
        }
        fullCmd.stepIds = dedupedStepIds;

        const unconfirmedTargetIds = targets
          .filter((s) => s.status === "unconfirmed")
          .map((s) => s.id);
        if (unconfirmedTargetIds.length > 0) {
          const confirmedSet = new Set(
            (fullCmd.confirmedIds ?? []).map((id) => id.trim()).filter(Boolean),
          );
          const exactMatch =
            confirmedSet.size === unconfirmedTargetIds.length &&
            unconfirmedTargetIds.every((id) => confirmedSet.has(id));
          if (!exactMatch) {
            setUnconfirmedSelected(new Set());
            setUnconfirmedNonStream(Boolean(fullCmd.nonStream));
            openRightPane("unconfirmed");
            return;
          }
          fullCmd.confirmedIds = unconfirmedTargetIds;
        } else {
          delete fullCmd.confirmedIds;
        }
      }

      beginCommandBusy();
      try {
        const receipt = await forgeApi.mutate(targetSessionId, verb, fullCmd, runId);
        if (!mountedRef.current) return;
        await reconcileReceipt(verb, fullCmd, receipt);
      } catch (err) {
        if (!mountedRef.current) return;

        if (isNetworkTransportError(err)) {
          try {
            const recovered = await forgeApi.operation(opId, restoreGen);
            if (recovered) {
              toast.success(t("run.opFoundToast"));
              await reconcileReceipt(verb, fullCmd, recovered);
              return;
            }
          } catch (recoveryErr) {
            if (isForgeRestoreGenerationError(recoveryErr)) {
              markRestoreGenMismatch();
              toast.error(t("errors.restore_generation_changed"));
              return;
            }
            if (isForgeInstanceChangedError(recoveryErr)) {
              markInstanceChanged();
              toast.error(t("errors.forge_instance_changed"));
              return;
            }
          }
          persistAndSetLostOp(capturedMethod, targetSessionId, {
            sessionId: targetSessionId,
            method: capturedMethod,
            verb,
            cmd: fullCmd,
            runId,
            createdAt: Date.now(),
            storageScopeId: getBoundForgeInstanceId(),
          });
          return;
        }

        if (isForgeInstanceChangedError(err)) {
          markInstanceChanged();
          toast.error(t("errors.forge_instance_changed"));
          return;
        }
        if (isForgeRestoreGenerationError(err)) {
          markRestoreGenMismatch();
          toast.error(t("errors.restore_generation_changed"));
          return;
        }

        if (isForgeRevisionConflictError(err)) {
          const fresh = targetSessionId ? await forgeApi.get(targetSessionId).catch(() => null) : null;
          if (fresh && !observeServerRestoreGeneration(fresh.restoreGeneration)) {
            toast.error(t("errors.restore_generation_changed"));
            return;
          }
          if (fresh && mountedRef.current && sessionIdRef.current === targetSessionId) {
            if (isDirtyRef.current) {
              const nextConflict: ConflictState = {
                localDraft: draftRef.current,
                baseRevision,
                remoteSession: fresh,
              };
              conflictRef.current = nextConflict;
              setConflict(nextConflict);
              openRightPane("conflict");
            } else {
              applyServerSession(fresh, { forceDraft: true });
            }
          }
          toast.error(formatForgeError(err, t, undefined, dictionary));
          return;
        }

        if (isForgeUnconfirmedError(err)) {
          if (
            targetSessionId &&
            methodRef.current === capturedMethod &&
            sessionIdRef.current === targetSessionId
          ) {
            await refreshSession(targetSessionId);
            if (
              mountedRef.current &&
              methodRef.current === capturedMethod &&
              sessionIdRef.current === targetSessionId &&
              !restoreGenMismatchRef.current
            ) {
              setUnconfirmedSelected(new Set());
              setUnconfirmedNonStream(Boolean(partialCmd.nonStream));
              openRightPane("unconfirmed");
            }
          }
          toast.error(formatForgeError(err, t, undefined, dictionary));
          return;
        }

        toast.error(formatForgeError(err, t, undefined, dictionary));
      } finally {
        endCommandBusy();
      }
    },
    [
      activeWork.editSeq,
      applyServerSession,
      beginCommandBusy,
      dictionary,
      draftSaveError,
      endCommandBusy,
      ensureClientContextBound,
      finalActions.activeResultStep?.id,
      flushDraft,
      flushPendingLocalRecord,
      getLatestStepsByUnitForRun,
      handleCopyDraftToStyle,
      handleSaveVisible,
      markInstanceChanged,
      markRestoreGenMismatch,
      observeServerRestoreGeneration,
      onOpenMerge,
      onOpenStyle,
      openRightPane,
      persistAndSetLostOp,
      reconcileReceipt,
      refreshSession,
      resolveRunIdForAction,
      setSegment,
      settings,
      styles,
      t,
    ],
  );

  // Before running trial write/write_original/rewrite on a projected result step,
  // materialize pending selectedIds / originalFormat / block edits via draft/apply + draft/edit
  // to obtain a real persisted stepId.
  const runTrialWithMaterializedStep = React.useCallback(
    (cmd: Partial<ForgeCommand>) => {
      if (commandBusyCountRef.current || lostOperationRef.current) {
        if (lostOperationRef.current) toast.info(t("run.opLostDesc"));
        return;
      }
      const targetStepId = cmd.stepId;
      const wc = targetStepId ? (workByStepRef.current[targetStepId] ?? null) : null;
      const hasProjectedChanges = Boolean(
        wc &&
          (wc.selectedIds !== null ||
            wc.originalFormat ||
            Object.keys(wc.editsByBlock).length > 0),
      );
      if (!targetStepId || !wc || !hasProjectedChanges) {
        void executeCommand("runs", cmd);
        return;
      }
      if (wc.conflictBlockIds.length > 0) {
        setMissingTarget({ sectionId: "result" });
        toast.info(
          isZh ? "请先处理同块手改和取舍的冲突，再继续试写" : "Resolve conflicting block edits before running trial",
        );
        return;
      }

      void (async () => {
        if (!(await ensureClientContextBound())) {
          toast.error(
            instanceChangedRef.current
              ? t("errors.forge_instance_changed")
              : restoreGenMismatchRef.current
                ? t("errors.restore_generation_changed")
                : t("errors.generic"),
          );
          return;
        }
        let sid = sessionIdRef.current;
        let rev = serverSessionRef.current?.summary.revision ?? draftBaseRevisionRef.current;
        let curGen = boundRestoreGenRef.current;
        if (isDirtyRef.current || !sid) {
          const flushed = await flushDraft({ allowCreateIfMeaningful: true });
          if (!flushed.ok) {
            if (flushed.reason === "conflict") toast.error(t("errors.revision_conflict"));
            else if (flushed.reason === "restore_generation") toast.error(t("errors.restore_generation_changed"));
            else if (flushed.reason === "instance_changed") toast.error(t("errors.forge_instance_changed"));
            else toast.error(formatForgeError(draftSaveError, t, undefined, dictionary));
            return;
          }
          sid = flushed.sessionId;
          rev = flushed.revision;
          curGen = flushed.restoreGeneration;
        }
        if (!sid || curGen === null) {
          toast.error(t("errors.generic"));
          return;
        }
        if (commandBusyCountRef.current || sid !== sessionIdRef.current || !mountedRef.current ||
            workByStepRef.current[targetStepId]?.editSeq !== wc.editSeq) return;
        let nextStepId = targetStepId;
        beginCommandBusy();
        try {
          if (wc.selectedIds !== null || wc.originalFormat) {
            const r1 = await forgeApi.mutate(sid, "draft", {
              operationId: createDistillOperationId(),
              restoreGeneration: curGen,
              baseRevision: rev,
              method: methodRef.current,
              action: "apply",
              stepId: nextStepId,
              itemIds: wc.selectedIds ?? [],
              originalFormat: wc.originalFormat,
            });
            rev = r1.revision;
            if (r1.stepId) nextStepId = r1.stepId;
          }
          if (Object.keys(wc.editsByBlock).length > 0) {
            const r2 = await forgeApi.mutate(sid, "draft", {
              operationId: createDistillOperationId(),
              restoreGeneration: curGen,
              baseRevision: rev,
              method: methodRef.current,
              action: "edit",
              stepId: nextStepId,
              edits: wc.editsByBlock,
            });
            rev = r2.revision;
            if (r2.stepId) nextStepId = r2.stepId;
          }
        } catch (err) {
          if (isForgeInstanceChangedError(err)) markInstanceChanged();
          else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
          toast.error(formatForgeError(err, t, undefined, dictionary));
          return;
        } finally {
          endCommandBusy();
        }
        if (!mountedRef.current || sid !== sessionIdRef.current || loginEpoch.current !== getForgeWriteEpoch() ||
            workByStepRef.current[targetStepId]?.editSeq !== wc.editSeq) return;
        void executeCommand("runs", { ...cmd, stepId: nextStepId, baseRevision: rev });
      })();
    },
    [
      beginCommandBusy,
      dictionary,
      draftSaveError,
      endCommandBusy,
      ensureClientContextBound,
      executeCommand,
      flushDraft,
      isZh,
      markInstanceChanged,
      markRestoreGenMismatch,
      t,
    ],
  );

  // Dispatch a ForgeAction from the fixed bottom bar (handles missingTarget, dimmed clicks, local verbs)
  const dispatchAction = React.useCallback(
    (action: ForgeAction) => {
      if (action.missingTarget) {
        setMissingTarget(action.missingTarget);
        if (action.hint) toast.info(action.hint);
        return;
      }
      if (
        action.verb === "runs" &&
        (action.command.action === "write" ||
          action.command.action === "write_original" ||
          action.command.action === "rewrite")
      ) {
        runTrialWithMaterializedStep(action.command);
        return;
      }
      void executeCommand(action.verb, action.command);
    },
    [executeCommand, runTrialWithMaterializedStep],
  );

  const handleWorkbenchCommand = React.useCallback(
    (verb: string, cmd: Partial<ForgeCommand>) => {
      if (
        verb === "runs" &&
        (cmd.action === "write" || cmd.action === "write_original" || cmd.action === "rewrite")
      ) {
        runTrialWithMaterializedStep(cmd);
        return;
      }
      void executeCommand(verb, cmd);
    },
    [executeCommand, runTrialWithMaterializedStep],
  );

  // Switch method
  const handleMethodSelect = React.useCallback(
    async (nextMethodRaw: string) => {
      if (!isForgeMethod(nextMethodRaw)) return;
      if (nextMethodRaw === method) {
        if (!isWide) setGridExpanded(false);
        return;
      }
      clearAutosaveTimer();
      persistCurrentRecordLocally({ immediate: true });
      flushPendingLocalRecord();
      if (
        sessionIdRef.current &&
        isDirtyRef.current &&
        !restoreGenMismatchRef.current &&
        !instanceChangedRef.current &&
        !forgeUnsupportedRef.current
      ) {
        const res = await flushDraft({ allowCreateIfMeaningful: false });
        if (res.reason === "conflict") {
          toast.error(t("errors.revision_conflict"));
          return;
        }
      }
      if (!isWide) setGridExpanded(false);
      onSelectMethod(nextMethodRaw);
    },
    [clearAutosaveTimer, flushDraft, flushPendingLocalRecord, isWide, method, onSelectMethod, persistCurrentRecordLocally, t],
  );

  const handleSwitchSession = React.useCallback(
    async (targetId: string | null, targetMethod?: ForgeMethod) => {
      const nextMethod = targetMethod ?? methodRef.current;
      if (targetId === sessionIdRef.current && nextMethod === methodRef.current) {
        if (!isWide && rightPane === "history") closeRightPane();
        return;
      }
      clearAutosaveTimer();
      persistCurrentRecordLocally({ immediate: true });
      flushPendingLocalRecord();
      if (
        sessionIdRef.current &&
        isDirtyRef.current &&
        !restoreGenMismatchRef.current &&
        !instanceChangedRef.current &&
        !forgeUnsupportedRef.current
      ) {
        const res = await flushDraft({ allowCreateIfMeaningful: false });
        if (res.reason === "conflict") {
          toast.error(t("errors.revision_conflict"));
          return;
        }
      }
      if (!isWide && rightPane === "history") closeRightPane();
      onSessionChange({
        method: nextMethod,
        sessionId: targetId,
        stepId: null,
        replace: false,
      });
    },
    [
      clearAutosaveTimer,
      closeRightPane,
      flushDraft,
      flushPendingLocalRecord,
      isWide,
      onSessionChange,
      persistCurrentRecordLocally,
      rightPane,
      t,
    ],
  );

  const handleStartNewSession = React.useCallback(async () => {
    const hadSession = Boolean(sessionIdRef.current || hasMeaningfulForgeDraft(draftRef.current));
    await handleSwitchSession(null, methodRef.current);
    if (!isWide) setGridExpanded(false);
    if (hadSession) toast.info(t("session.newCreatedToast"));
  }, [handleSwitchSession, isWide, t]);

  // Discard / Restore session
  const handleDiscardSession = React.useCallback(async () => {
    const id = sessionIdRef.current;
    if (!id) {
      clearAutosaveTimer();
      writeLocalForgeDraft(method, null, undefined);
      persistAndSetLostOp(method, null, null);
      const empty = createEmptyForgeDraft();
      draftRef.current = empty;
      setDraft(empty);
      workByStepRef.current = {};
      setWorkByStep({});
      draftBaseRevisionRef.current = 0;
      draftUpdatedAtRef.current = 0;
      pendingDraftOpRef.current = null;
      isDirtyRef.current = false;
      setIsDirty(false);
      setDraftSaveState("idle");
      return;
    }
    if (restoreGenMismatchRef.current || instanceChangedRef.current) {
      toast.error(
        instanceChangedRef.current
          ? t("errors.forge_instance_changed")
          : t("errors.restore_generation_changed"),
      );
      return;
    }
    if (!(await ensureClientContextBound())) {
      toast.error(
        instanceChangedRef.current
          ? t("errors.forge_instance_changed")
          : restoreGenMismatchRef.current
            ? t("errors.restore_generation_changed")
            : t("errors.generic"),
      );
      return;
    }
    const gen = boundRestoreGenRef.current;
    if (gen === null) {
      toast.error(t("errors.generic"));
      return;
    }
    const rev = serverSessionRef.current?.summary.revision ?? draftBaseRevisionRef.current;
    beginCommandBusy();
    try {
      const receipt = await forgeApi.mutate(id, "discard", {
        operationId: createDistillOperationId(),
        restoreGeneration: gen,
        baseRevision: rev,
        method,
      });
      writeLocalForgeDraft(method, id, undefined);
      persistAndSetLostOp(method, id, null);
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, true) });
      onSessionChange({ sessionId: null, stepId: null, replace: true });
      toast.success(t("session.discardedToast"), {
        duration: 6000,
        action: {
          label: t("session.undo"),
          onClick: () => {
            if (restoreGenMismatchRef.current || instanceChangedRef.current) {
              toast.error(t("errors.restore_generation_changed"));
              return;
            }
            void forgeApi
              .mutate(id, "restore", {
                operationId: createDistillOperationId(),
                restoreGeneration: gen,
                baseRevision: receipt.revision,
                method,
              })
              .then(() => {
                void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
                void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
                void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, true) });
                onSessionChange({ sessionId: id, stepId: null, replace: false });
                toast.success(t("session.restoredToast"));
              })
              .catch((err) => {
                if (isForgeInstanceChangedError(err)) markInstanceChanged();
                else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
                toast.error(formatForgeError(err, t, undefined, dictionary));
              });
          },
        },
      });
    } catch (err) {
      if (isForgeInstanceChangedError(err)) markInstanceChanged();
      else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
      toast.error(formatForgeError(err, t, undefined, dictionary));
    } finally {
      endCommandBusy();
    }
  }, [
    beginCommandBusy,
    clearAutosaveTimer,
    dictionary,
    endCommandBusy,
    ensureClientContextBound,
    markInstanceChanged,
    markRestoreGenMismatch,
    method,
    onSessionChange,
    persistAndSetLostOp,
    queryClient,
    t,
  ]);

  const handleRestoreFromTrash = React.useCallback(
    async (item: ForgeSummary) => {
      if (restoreGenMismatchRef.current || instanceChangedRef.current) {
        toast.error(
          instanceChangedRef.current
            ? t("errors.forge_instance_changed")
            : t("errors.restore_generation_changed"),
        );
        return;
      }
      if (!(await ensureClientContextBound())) {
        toast.error(
          instanceChangedRef.current
            ? t("errors.forge_instance_changed")
            : restoreGenMismatchRef.current
              ? t("errors.restore_generation_changed")
              : t("errors.generic"),
        );
        return;
      }
      const gen = boundRestoreGenRef.current;
      if (gen === null) {
        toast.error(t("errors.generic"));
        return;
      }
      beginCommandBusy();
      try {
        await forgeApi.mutate(item.id, "restore", {
          operationId: createDistillOperationId(),
          restoreGeneration: gen,
          baseRevision: item.revision,
          method: item.method,
        });
        void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
        void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(item.method, false) });
        void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, true) });
        toast.success(t("session.restoredToast"));
        setRecordScope("all");
        onSessionChange({
          method: isForgeMethod(item.method) ? item.method : method,
          sessionId: item.id,
          stepId: null,
          replace: false,
        });
      } catch (err) {
        if (isForgeInstanceChangedError(err)) markInstanceChanged();
        else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
        toast.error(formatForgeError(err, t, undefined, dictionary));
      } finally {
        endCommandBusy();
      }
    },
    [beginCommandBusy, dictionary, endCommandBusy, ensureClientContextBound, markInstanceChanged, markRestoreGenMismatch, method, onSessionChange, queryClient, t],
  );

  // Conflict resolution handlers
  const handleResolveKeepLocal = React.useCallback(async () => {
    if (!conflict || !sessionIdRef.current) return;
    if (restoreGenMismatchRef.current || instanceChangedRef.current) {
      toast.error(
        instanceChangedRef.current
          ? t("errors.forge_instance_changed")
          : t("errors.restore_generation_changed"),
      );
      return;
    }
    if (!(await ensureClientContextBound())) {
      toast.error(
        instanceChangedRef.current
          ? t("errors.forge_instance_changed")
          : restoreGenMismatchRef.current
            ? t("errors.restore_generation_changed")
            : t("errors.generic"),
      );
      return;
    }
    const gen = boundRestoreGenRef.current;
    if (gen === null || gen !== conflict.remoteSession.restoreGeneration) {
      markRestoreGenMismatch();
      toast.error(t("errors.restore_generation_changed"));
      return;
    }
    const id = sessionIdRef.current;
    const remote = conflict.remoteSession;
    beginCommandBusy();
    try {
      const receipt = await forgeApi.mutate(id, "draft", {
        operationId: createDistillOperationId(),
        restoreGeneration: gen,
        baseRevision: remote.summary.revision,
        method,
        draft: conflict.localDraft,
      });
      conflictRef.current = null;
      setConflict(null);
      pendingDraftOpRef.current = null;
      isDirtyRef.current = false;
      setIsDirty(false);
      setDraftSaveState("idle");
      persistCurrentRecordLocally({ dirty: false, baseRevision: receipt.revision, immediate: true });
      if (rightPane === "conflict") closeRightPane();
      await refreshSession(id, { forceDraft: true });
      if (receipt.revision) {
        void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
        void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
      }
    } catch (err) {
      if (isForgeInstanceChangedError(err)) markInstanceChanged();
      else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
      toast.error(formatForgeError(err, t, undefined, dictionary));
    } finally {
      endCommandBusy();
    }
  }, [
    beginCommandBusy,
    closeRightPane,
    conflict,
    dictionary,
    endCommandBusy,
    ensureClientContextBound,
    markInstanceChanged,
    markRestoreGenMismatch,
    method,
    persistCurrentRecordLocally,
    queryClient,
    refreshSession,
    rightPane,
    t,
  ]);

  const handleResolveUseRemote = React.useCallback(() => {
    if (!conflict) return;
    const remote = conflict.remoteSession;
    conflictRef.current = null;
    setConflict(null);
    pendingDraftOpRef.current = null;
    applyServerSession(remote, { forceDraft: true });
    persistCurrentRecordLocally({ nextDraft: remote.draft, dirty: false, baseRevision: remote.summary.revision, immediate: true });
    if (rightPane === "conflict") closeRightPane();
  }, [applyServerSession, closeRightPane, conflict, persistCurrentRecordLocally, rightPane]);

  const handleResolveForkLocal = React.useCallback(async () => {
    if (!conflict) return;
    if (restoreGenMismatchRef.current || instanceChangedRef.current) {
      toast.error(
        instanceChangedRef.current
          ? t("errors.forge_instance_changed")
          : t("errors.restore_generation_changed"),
      );
      return;
    }
    if (!(await ensureClientContextBound())) {
      toast.error(
        instanceChangedRef.current
          ? t("errors.forge_instance_changed")
          : restoreGenMismatchRef.current
            ? t("errors.restore_generation_changed")
            : t("errors.generic"),
      );
      return;
    }
    const gen = boundRestoreGenRef.current;
    if (gen === null || gen !== conflict.remoteSession.restoreGeneration) {
      markRestoreGenMismatch();
      toast.error(t("errors.restore_generation_changed"));
      return;
    }
    beginCommandBusy();
    try {
      const receipt = await forgeApi.create({
        operationId: createDistillOperationId(),
        restoreGeneration: gen,
        method,
        draft: conflict.localDraft,
      });
      if (sessionIdRef.current) {
        writeLocalForgeDraft(method, sessionIdRef.current, undefined);
      }
      conflictRef.current = null;
      setConflict(null);
      pendingDraftOpRef.current = null;
      isDirtyRef.current = false;
      setIsDirty(false);
      setDraftSaveState("idle");
      if (rightPane === "conflict") closeRightPane();
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
      toast.success(t("conflict.forkSuccess"));
      onSessionChange({ sessionId: receipt.sessionId, stepId: null, replace: false });
    } catch (err) {
      if (isForgeInstanceChangedError(err)) markInstanceChanged();
      else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
      toast.error(formatForgeError(err, t, undefined, dictionary));
    } finally {
      endCommandBusy();
    }
  }, [
    beginCommandBusy,
    closeRightPane,
    conflict,
    dictionary,
    endCommandBusy,
    ensureClientContextBound,
    markInstanceChanged,
    markRestoreGenMismatch,
    method,
    onSessionChange,
    queryClient,
    rightPane,
    t,
  ]);

  // Lost operation recovery
  const handleCheckLostOperation = React.useCallback(async () => {
    if (!lostOperation || commandBusyCountRef.current || instanceChangedRef.current || restoreGenMismatchRef.current) return;
    const snap = lostOperation;
    beginCommandBusy();
    try {
      const receipt = await forgeApi.operation(snap.cmd.operationId, snap.cmd.restoreGeneration);
      if (!mountedRef.current || snap !== lostOperationRef.current || loginEpoch.current !== getForgeWriteEpoch()) return;
      if (receipt) {
        persistAndSetLostOp(snap.method, snap.sessionId, null);
        toast.success(t("run.opFoundToast"));
        await reconcileReceipt(snap.verb, snap.cmd, receipt);
      } else {
        toast.info(t("run.opNotFoundToast"));
      }
    } catch (err) {
      if (isForgeRestoreGenerationError(err)) {
        markRestoreGenMismatch();
      } else if (isForgeInstanceChangedError(err)) {
        markInstanceChanged();
      }
      toast.error(formatForgeError(err, t, undefined, dictionary));
    } finally {
      endCommandBusy();
    }
  }, [
    beginCommandBusy,
    dictionary,
    endCommandBusy,
    lostOperation,
    markInstanceChanged,
    markRestoreGenMismatch,
    persistAndSetLostOp,
    reconcileReceipt,
    t,
  ]);

  // Reload / save-as-new after restore-generation or instance change
  const handleReloadAfterRestoreGen = React.useCallback(async () => {
    const curMethod = methodRef.current;
    const curSessionId = sessionIdRef.current;
    beginCommandBusy();
    try {
      let ctx: ForgeClientContext | null = null;
      try {
        ctx = await forgeApi.clientContext();
      } catch (ctxErr) {
        if (!isForgeCapabilityUnsupportedError(ctxErr, true)) {
          throw ctxErr;
        }
      }
      // Bind new instance scope BEFORE calling forgeApi.library so the request carries the new X-Forge-Instance.
      if (ctx) {
        legacyHostNoCapabilitiesRef.current = false;
        setLegacyHostNoCapabilities(false);
        setClientContext(ctx);
        bindForgeClientScope(ctx.storageScopeId || null, ctx.restoreGeneration);
      } else {
        legacyHostNoCapabilitiesRef.current = true;
        setLegacyHostNoCapabilities(true);
        setClientContext(null);
        bindForgeClientScope(null, null);
      }
      const lib = await forgeApi.library({ method: curMethod, deleted: false });
      const newGen = ctx?.restoreGeneration ?? lib.restoreGeneration;
      bindForgeClientScope(ctx?.storageScopeId ?? null, newGen);
      instanceChangedRef.current = false;
      setInstanceChanged(false);
      persistAndSetLostOp(curMethod, curSessionId, null);
      pendingDraftOpRef.current = null;
      latestServerRestoreGenRef.current = newGen;
      boundRestoreGenRef.current = newGen;
      restoreGenMismatchRef.current = false;
      setRestoreGenMismatch(false);
      // Clear step-scoped local work/projections from the previous generation before loading the new one.
      setWorkByStep({});
      workByStepRef.current = {};
      setProjection(null);
      projectionRef.current = null;
      setFreshness(null);
      setLiveTail(null);
      setNewResultNoticeStepId(null);

      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(curMethod, false) });

      if (curSessionId) {
        try {
          const fetched = await forgeApi.get(curSessionId);
          if (!mountedRef.current || sessionIdRef.current !== curSessionId) return;
          if (isDirtyRef.current) {
            applyServerSession(fetched, { forceDraft: false, allowNewGeneration: true });
            const nextConflict: ConflictState = {
              localDraft: draftRef.current,
              baseRevision: draftBaseRevisionRef.current,
              remoteSession: fetched,
            };
            conflictRef.current = nextConflict;
            setConflict(nextConflict);
            openRightPane("conflict");
          } else {
            applyServerSession(fetched, { forceDraft: true, allowNewGeneration: true });
          }
        } catch (err) {
          if (isForgeSessionNotFoundError(err)) {
            toast.error(t("session.notFound"));
            onSessionChange({ sessionId: null, stepId: null, replace: true });
          } else {
            setSessionError(err);
            toast.error(formatForgeError(err, t, undefined, dictionary));
          }
        }
      }
      setLocalCopiesList(listForgeLocalCopies({ includeIsolated: true }));
    } catch (err) {
      toast.error(formatForgeError(err, t, undefined, dictionary));
    } finally {
      endCommandBusy();
    }
  }, [
    applyServerSession,
    beginCommandBusy,
    dictionary,
    endCommandBusy,
    onSessionChange,
    openRightPane,
    persistAndSetLostOp,
    queryClient,
    t,
  ]);

  const handleSaveDraftAsNewAfterRestoreGen = React.useCallback(async () => {
    const curMethod = methodRef.current;
    const curSessionId = sessionIdRef.current;
    // Strip stale step pointers, choices, and operation IDs when saving into a new generation.
    const cleanedDraft: ForgeDraft = {
      ...draftRef.current,
      sources: draftRef.current.sources.flatMap((s) => {
        if (!s.stepId) return [s];
        if (s.kind === "step" || (s.kind === "style" && !s.styleId)) return [];
        return [{ ...s, stepId: null }];
      }),
      resultId: null,
      analysisId: null,
      choices: [],
    };
    if (!hasMeaningfulForgeDraft(cleanedDraft)) {
      toast.error(t("errors.empty_draft"));
      return;
    }
    beginCommandBusy();
    try {
      let ctx: ForgeClientContext | null = null;
      try {
        ctx = await forgeApi.clientContext();
      } catch (ctxErr) {
        if (!isForgeCapabilityUnsupportedError(ctxErr, true)) {
          throw ctxErr;
        }
      }
      // Bind new instance scope BEFORE calling forgeApi.library so the request carries the new X-Forge-Instance.
      if (ctx) {
        legacyHostNoCapabilitiesRef.current = false;
        setLegacyHostNoCapabilities(false);
        setClientContext(ctx);
        bindForgeClientScope(ctx.storageScopeId || null, ctx.restoreGeneration);
      } else {
        legacyHostNoCapabilitiesRef.current = true;
        setLegacyHostNoCapabilities(true);
        setClientContext(null);
        bindForgeClientScope(null, null);
      }
      const lib = await forgeApi.library({ method: curMethod, deleted: false });
      const newGen = ctx?.restoreGeneration ?? lib.restoreGeneration;
      bindForgeClientScope(ctx?.storageScopeId ?? null, newGen);
      instanceChangedRef.current = false;
      setInstanceChanged(false);

      const receipt = await forgeApi.create({
        operationId: createDistillOperationId(),
        restoreGeneration: newGen,
        method: curMethod,
        draft: cleanedDraft,
      });
      writeLocalForgeDraft(curMethod, curSessionId, undefined);
      writeLocalForgeDraft(curMethod, null, undefined);
      persistAndSetLostOp(curMethod, curSessionId, null);
      persistAndSetLostOp(curMethod, null, null);
      latestServerRestoreGenRef.current = newGen;
      boundRestoreGenRef.current = newGen;
      restoreGenMismatchRef.current = false;
      setRestoreGenMismatch(false);
      // Clear step-scoped local work/projections from the previous generation before loading the new one.
      setWorkByStep({});
      workByStepRef.current = {};
      setProjection(null);
      projectionRef.current = null;
      setFreshness(null);
      setLiveTail(null);
      setNewResultNoticeStepId(null);
      conflictRef.current = null;
      setConflict(null);
      pendingDraftOpRef.current = null;
      isDirtyRef.current = false;
      setIsDirty(false);
      setDraftSaveState("idle");
      promotedSessionRef.current = { method: curMethod, sessionId: receipt.sessionId };
      sessionIdRef.current = receipt.sessionId;
      draftBaseRevisionRef.current = receipt.revision;
      onSessionChange({ sessionId: receipt.sessionId, stepId: null, replace: false });
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(null, false) });
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(curMethod, false) });
      const fetched = await forgeApi.get(receipt.sessionId).catch(() => null);
      if (fetched && mountedRef.current && sessionIdRef.current === receipt.sessionId) {
        applyServerSession(fetched, { forceDraft: true, allowNewGeneration: true });
      }
      toast.success(t("run.savedAsNewToast"));
    } catch (err) {
      if (isForgeInstanceChangedError(err)) markInstanceChanged();
      else if (isForgeRestoreGenerationError(err)) markRestoreGenMismatch();
      toast.error(formatForgeError(err, t, undefined, dictionary));
    } finally {
      endCommandBusy();
    }
  }, [
    applyServerSession,
    beginCommandBusy,
    dictionary,
    endCommandBusy,
    markInstanceChanged,
    markRestoreGenMismatch,
    onSessionChange,
    persistAndSetLostOp,
    queryClient,
    t,
  ]);

  // Active / latest run summary
  const latestRunState = React.useMemo(() => {
    if (steps.length === 0) return null;
    let targetRunId = serverSession?.summary.activeRunId ?? null;
    if (!targetRunId) {
      for (let i = steps.length - 1; i >= 0; i -= 1) {
        if (steps[i].runId) {
          targetRunId = steps[i].runId;
          break;
        }
      }
    }
    if (!targetRunId) return null;

    const latestByUnit = getLatestStepsByUnitForRun(steps, targetRunId);
    const units = Array.from(latestByUnit.values());
    if (units.length === 0) return null;

    const done = units.filter((u) => u.status === "done");
    const active = units.filter((u) => isForgeStepActive(u.status));
    const partial = units.filter((u) => u.status === "partial");
    const failed = units.filter((u) => u.status === "failed");
    const stopped = units.filter((u) => u.status === "stopped");
    const unconfirmed = units.filter((u) => u.status === "unconfirmed");
    // Batch retry ONLY includes explicitly failed or stopped latest attempts (partial is optional).
    const retryableFailed = units.filter(
      (u) => u.status === "failed" || u.status === "stopped",
    );
    const partialRetryable = partial.filter((u) => {
      const a = assessForgeStep(u);
      return a.incomplete || !a.canSave;
    });
    const canRetryNonStream = retryableFailed.some((u) => u.canRetryNonStream);
    const firstErrorStep = failed[0] ?? unconfirmed[0] ?? stopped[0] ?? partialRetryable[0] ?? null;

    const needsAttention =
      failed.length > 0 ||
      stopped.length > 0 ||
      unconfirmed.length > 0 ||
      partialRetryable.length > 0;

    return {
      runId: targetRunId,
      latestByUnit,
      units,
      done,
      active,
      partial,
      partialRetryable,
      failed,
      stopped,
      unconfirmed,
      retryableFailed,
      canRetryNonStream,
      firstErrorStep,
      needsAttention,
    };
  }, [getLatestStepsByUnitForRun, serverSession?.summary.activeRunId, steps]);

  // Error action handler
  const handleErrorAction = React.useCallback(
    (action: string, errorStep?: ForgeStep | null) => {
      switch (action) {
        case "model":
          openRightPane("models");
          break;
        case "range":
          setMissingTarget({ sectionId: "sources" });
          break;
        case "analyze":
          void executeCommand("runs", {
            action: method === "temper" ? "diagnose" : "analyze_blend",
            stepId: method === "temper" ? analysisStepForFreshness?.parentId : undefined,
          });
          break;
        case "review":
          openRightPane("process");
          break;
        case "conflict":
          openRightPane("conflict");
          break;
        case "reload":
          if (restoreGenMismatch || instanceChanged) {
            void handleReloadAfterRestoreGen();
          } else {
            void refreshSession(sessionId);
          }
          break;
        case "confirm":
          if (latestRunState?.unconfirmed.length) {
            setUnconfirmedSelected(new Set());
            setUnconfirmedNonStream(false);
            openRightPane("unconfirmed");
          }
          break;
        case "retryNonStream":
        case "retry":
        default: {
          const nonStream = action === "retryNonStream";
          if (!nonStream && draftSaveState === "error") {
            void flushDraft({ allowCreateIfMeaningful: true });
            break;
          }
          if (!nonStream && sessionError) {
            void refreshSession(sessionId);
            break;
          }
          if (errorStep && errorStep.runId) {
            const latestInRun = getLatestStepsByUnitForRun(steps, errorStep.runId);
            const latestForUnit = latestInRun.get(errorStep.unitKey);
            if (!latestForUnit || latestForUnit.id !== errorStep.id) {
              toast.error(t("errors.forge_step_superseded"));
              if (sessionId) void refreshSession(sessionId);
              break;
            }
            if (errorStep.status === "unconfirmed") {
              setUnconfirmedSelected(new Set());
              setUnconfirmedNonStream(nonStream);
              openRightPane("unconfirmed");
              break;
            }
            if (
              errorStep.status === "failed" ||
              errorStep.status === "stopped" ||
              errorStep.status === "partial"
            ) {
              void executeCommand(
                "retry",
                { stepIds: [errorStep.id], nonStream },
                { explicitRunId: errorStep.runId },
              );
              break;
            }
          }
          if (latestRunState) {
            const targetSteps = nonStream
              ? latestRunState.retryableFailed.filter((s) => s.canRetryNonStream)
              : latestRunState.retryableFailed;
            const ids = targetSteps.map(
              (s) => s.id,
            );
            if (ids.length > 0) {
              void executeCommand(
                "retry",
                { stepIds: ids, nonStream },
                { explicitRunId: latestRunState.runId },
              );
              break;
            }
          }
          openRightPane("process");
          break;
        }
      }
    },
    [
      draftSaveState,
      executeCommand,
      flushDraft,
      analysisStepForFreshness?.parentId,
      getLatestStepsByUnitForRun,
      handleReloadAfterRestoreGen,
      instanceChanged,
      latestRunState,
      method,
      openRightPane,
      refreshSession,
      restoreGenMismatch,
      sessionError,
      sessionId,
      steps,
      t,
    ],
  );

  // Model selectors
  const inheritedModelChoice = React.useMemo(
    () => trialModelSelectionToChoice(config?.defaultModel ?? null),
    [config?.defaultModel],
  );
  const analysisChoice = React.useMemo(() => trialModelSelectionToChoice(draft.model), [draft.model]);
  const writerChoice = React.useMemo(() => trialModelSelectionToChoice(draft.writer), [draft.writer]);
  const reviewerChoice = React.useMemo(() => trialModelSelectionToChoice(draft.reviewer), [draft.reviewer]);
  const effectiveAnalysisSelection = draft.model ?? config?.defaultModel ?? null;
  const effectiveAnalysisChoice = analysisChoice.modelId ? analysisChoice : inheritedModelChoice;
  const streamChoice: StreamChoice =
    draft.model?.streamOverride === true
      ? "on"
      : draft.model?.streamOverride === false
        ? "off"
        : "follow";
  const hasSiwcModel =
    isTrialSelectionSiwc(settings, draft.model) ||
    isTrialSelectionSiwc(settings, draft.writer) ||
    isTrialSelectionSiwc(settings, draft.reviewer);

  const busy = commandBusy || previewLoading || isRunning;

  // Bindings handed to ForgeWorkbench -> method workspaces
  const workBindings = React.useMemo<ForgeWorkBindings>(
    () => ({
      inspectStep: (id) => {
        setExpandedStepIds((prev) => new Set(prev).add(id));
        openRightPane("process");
      },
      work: activeWork,
      workFor,
      updateWork,
      projection: visibleProjection,
      projecting,
      requestProjection: (sid: string) => {
        void requestProjection(sid);
      },
      missingTarget,
      consumeTarget,
      onAnchor: handleAnchor,
      freshness,
      dictionary,
    }),
    [
      activeWork,
      openRightPane,
      consumeTarget,
      dictionary,
      freshness,
      handleAnchor,
      missingTarget,
      projecting,
      visibleProjection,
      requestProjection,
      updateWork,
      workFor,
    ],
  );

  // Pagination for records
  const loadMoreRecords = React.useCallback(async () => {
    const cursor = cursorByScope[recordScope];
    if (!cursor || loadingMoreScope || forgeUnsupportedRef.current) return;
    setLoadingMoreScope(recordScope);
    try {
      const page = await forgeApi.library({
        method: recordScope === "method" ? method : undefined,
        cursor,
        deleted: recordScope === "trash",
      });
      observeServerRestoreGeneration(page.restoreGeneration);
      setExtraByScope((prev) => ({
        ...prev,
        [recordScope]: [...prev[recordScope], ...page.sessions],
      }));
      setCursorByScope((prev) => ({ ...prev, [recordScope]: page.nextCursor ?? null }));
    } catch (err) {
      if (isForgeUnsupportedError(err)) {
        markForgeUnsupported();
        return;
      }
      if (isForgeInstanceChangedError(err)) {
        markInstanceChanged();
      } else if (isForgeRestoreGenerationError(err)) {
        markRestoreGenMismatch();
      }
      toast.error(formatForgeError(err, t, undefined, dictionary));
    } finally {
      if (mountedRef.current) setLoadingMoreScope(null);
    }
  }, [
    cursorByScope,
    dictionary,
    loadingMoreScope,
    markForgeUnsupported,
    markInstanceChanged,
    markRestoreGenMismatch,
    method,
    observeServerRestoreGeneration,
    recordScope,
    t,
  ]);

  // Embedded modes
  const isEmbeddedExtractSource = method === "extract" && segment === "source" && Boolean(renderExtractSource);
  const isEmbeddedBlendRatio = method === "blend" && segment === "ratio" && Boolean(renderBlendRatio);
  const isEmbeddedMode = isEmbeddedExtractSource || isEmbeddedBlendRatio;

  // Heart liked counter for bottom status line
  const heartLikedCount = React.useMemo(() => {
    if (method !== "heart") return 0;
    const keys = new Set<string>();
    for (const c of draft.choices) {
      if (c.choice === "like") keys.add(`${c.stepId ?? ""}:${c.id}`);
    }
    return keys.size;
  }, [draft.choices, method]);

  // Isolated copies count
  const isolatedCopies = React.useMemo(
    () => localCopiesList.filter((c) => c.isIsolated),
    [localCopiesList],
  );

  // Status label for a record item
  const recordStatusLabel = React.useCallback(
    (item: ForgeSummary): { text: string; isError: boolean } => {
      const st = item.activeRunId ? "running" : sessionStatusMap[item.id] ?? "draft";
      switch (st) {
        case "running":
        case "queued":
          return { text: t("records.statusRunning"), isError: false };
        case "done":
          return { text: t("records.statusDone"), isError: false };
        case "partial":
          return { text: t("records.statusPartial"), isError: false };
        case "failed":
          return { text: t("records.statusFailed"), isError: true };
        case "stopped":
          return { text: t("records.statusStopped"), isError: false };
        case "unconfirmed":
          return { text: t("records.statusUnconfirmed"), isError: true };
        default:
          return { text: t("records.statusDraft"), isError: false };
      }
    },
    [sessionStatusMap, t],
  );

  // Helper: translate pending preview entries
  const formatPendingPreviewItem = React.useCallback(
    (raw: string): string => {
      const matchedTask = draft.tasks.find((task) => raw.includes(task.id));
      if (matchedTask) {
        const title = matchedTask.title?.trim() || matchedTask.prompt?.trim().slice(0, 24);
        if (title) return raw.replace(matchedTask.id, title);
      }
      return formatForgeErrorCode(raw, t, dictionary) ?? t("errors.generic");
    },
    [dictionary, draft.tasks, t],
  );

  // ---- Reusable Inline Records List (Left Rail on Wide, Right/Bottom Sheet on Narrow) ----
  const renderRecordsList = () => {
    const query = activeRecordsQuery;
    const nextCur = cursorByScope[recordScope];
    return (
      <div className="space-y-2">
        <div className="flex items-center gap-1 rounded-lg bg-muted p-0.5 text-xs">
          {(["all", "method", "trash"] as const).map((sc) => {
            const active = recordScope === sc;
            const label =
              sc === "all"
                ? t("records.all")
                : sc === "method"
                  ? forgeMethodName(method, isZh)
                  : t("records.trash");
            return (
              <button
                key={sc}
                type="button"
                aria-pressed={active}
                onClick={() => setRecordScope(sc)}
                className={cn(
                  "flex-1 rounded-md px-2 py-1.5 text-center font-medium transition-colors",
                  active
                    ? "bg-primary/15 text-primary dark:bg-primary/25 dark:text-foreground"
                    : "text-muted-foreground hover:text-foreground",
                )}
              >
                {label}
              </button>
            );
          })}
        </div>

        {/* Explicit loading / error + retry / cached-refresh-error / empty states */}
        {query.isError && displayedSessions.length === 0 ? (
          <div role="alert" className="space-y-2 rounded-lg border border-destructive/40 bg-destructive/5 p-3 text-xs">
            <p className="font-medium text-destructive">{t("records.loadError")}</p>
            <Button
              type="button"
              variant="outline"
              size="xs"
              onClick={() => void query.refetch()}
            >
              <RefreshCw className="size-3" />
              <span>{t("records.retry")}</span>
            </Button>
          </div>
        ) : query.isLoading && displayedSessions.length === 0 ? (
          <p className="flex items-center gap-1.5 px-1 py-4 text-xs text-muted-foreground" role="status">
            <Loader2 className="size-3.5 animate-spin" />
            <span>{t("history.loadingContent")}</span>
          </p>
        ) : displayedSessions.length === 0 ? (
          <p className="px-1 py-4 text-xs text-muted-foreground">
            {recordScope === "trash" ? t("session.trashEmpty") : t("records.empty")}
          </p>
        ) : (
          <div className="divide-y divide-border/70">
            {query.isError && (
              <div className="flex items-center justify-between gap-2 pb-2 text-xs text-destructive">
                <span>{t("records.loadError")}</span>
                <Button type="button" variant="ghost" size="xs" onClick={() => void query.refetch()}>
                  {t("records.retry")}
                </Button>
              </div>
            )}

            {displayedSessions.map((item) => {
              const selected = item.id === sessionId && recordScope !== "trash";
              const st = recordStatusLabel(item);
              const timeStr = formatRelativeOrShortTime(item.updatedAt, isZh, t("records.justNow"));
              const itemMethod = isForgeMethod(item.method) ? item.method : method;
              return (
                <div
                  key={item.id}
                  className={cn(
                    "flex min-h-[52px] items-center justify-between gap-2 py-2 transition-colors",
                    selected && "rounded-md bg-primary/10 px-2 -mx-2",
                  )}
                >
                  <button
                    type="button"
                    disabled={recordScope === "trash"}
                    onClick={() => void handleSwitchSession(item.id, itemMethod)}
                    className="min-w-0 flex-1 text-left"
                  >
                    <div className="truncate text-sm font-medium text-foreground">
                      {item.title.trim() || t("session.untitled")}
                    </div>
                    <div className="mt-0.5 flex flex-wrap items-center gap-x-1.5 text-xs">
                      <span className="text-muted-foreground">{forgeMethodName(item.method, isZh)}</span>
                      {timeStr && (
                        <>
                          <span className="text-muted-foreground">·</span>
                          <span className="text-muted-foreground">{timeStr}</span>
                        </>
                      )}
                      <span className="text-muted-foreground">·</span>
                      <span className={st.isError ? "font-medium text-destructive" : "text-muted-foreground"}>
                        {st.text}
                      </span>
                    </div>
                  </button>

                  {recordScope === "trash" && (
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      disabled={commandBusy || restoreGenMismatch || instanceChanged}
                      onClick={() => void handleRestoreFromTrash(item)}
                    >
                      <RotateCcw className="size-3" />
                      <span>{t("session.restoreAction")}</span>
                    </Button>
                  )}
                </div>
              );
            })}

            {nextCur && (
              <div className="pt-2">
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="w-full text-xs"
                  disabled={loadingMoreScope === recordScope}
                  onClick={() => void loadMoreRecords()}
                >
                  {loadingMoreScope === recordScope && <Loader2 className="size-3 animate-spin" />}
                  <span>{t("session.loadMore")}</span>
                </Button>
              </div>
            )}
          </div>
        )}
      </div>
    );
  };

  // ---- Reusable Error Presentation Card ----
  const renderInlineErrorCard = (
    keyId: string,
    presentation: ForgeErrorText,
    onAction: () => void,
    extraActions?: React.ReactNode,
  ) => {
    const open = expandedErrorKey === keyId;
    return (
      <div role="alert" className="rounded-lg bg-muted/70 px-3 py-2.5 text-xs">
        <div className="flex items-center gap-2">
          <span className="size-2 shrink-0 rounded-full bg-destructive" aria-hidden="true" />
          <button
            type="button"
            aria-expanded={open}
            onClick={() => setExpandedErrorKey(open ? null : keyId)}
            className="flex min-w-0 flex-1 items-center justify-between gap-2 text-left font-medium text-foreground"
          >
            <span className="truncate">{presentation.title}</span>
            <span className="shrink-0 font-medium text-primary">
              {open ? (isZh ? "收起" : "Hide") : isZh ? "怎么办" : "Details"}
            </span>
          </button>
        </div>
        {open && (
          <div className="mt-2 space-y-2 border-t border-border/60 pt-2 text-muted-foreground">
            <p className="leading-relaxed">{presentation.reason}</p>
            <div className="flex flex-wrap items-center gap-2">
              {presentation.actionLabel && (
                <Button type="button" variant="outline" size="xs" onClick={onAction}>
                  {presentation.actionLabel}
                </Button>
              )}
              {extraActions}
            </div>
          </div>
        )}
      </div>
    );
  };

  // ---- Right Inspector Pane Content ----
  const rightPaneTitle =
    rightPane === "preview"
      ? t("rightPane.preview")
      : rightPane === "models"
        ? t("rightPane.models")
        : rightPane === "history"
          ? t("rightPane.history")
          : rightPane === "process"
            ? t("rightPane.process")
            : rightPane === "conflict"
              ? t("rightPane.conflict")
              : rightPane === "unconfirmed"
                ? t("rightPane.unconfirmed")
                : rightPane === "localCopies"
                  ? t("rightPane.localCopies")
                  : rightPane === "liveTail"
                    ? t("rightPane.liveTail")
                    : "";

  const renderRightPaneBody = () => {
    if (rightPane === "history") {
      return (
        <div className="space-y-3">
          <div className="flex items-center justify-between gap-2">
            <Button
              type="button"
              variant="outline"
              size="sm"
              className={TOUCH_BTN_CLASS}
              onClick={() => void handleStartNewSession()}
            >
              <Plus className="size-3.5" />
              <span>{t("session.newAction")}</span>
            </Button>
            {(sessionId || isDirty) && (
              <Button
                type="button"
                variant="ghost"
                size="sm"
                className="text-muted-foreground"
                disabled={commandBusy || (Boolean(sessionId) && (restoreGenMismatch || instanceChanged))}
                onClick={() => void handleDiscardSession()}
              >
                <Trash2 className="size-3.5" />
                <span>{t("session.discardAction")}</span>
              </Button>
            )}
          </div>
          {renderRecordsList()}
        </div>
      );
    }

    if (rightPane === "models") {
      return (
        <div className="space-y-4 text-sm">
          <ModelField
            label={t("models.analysisLabel")}
            follow={t("models.analysisFollow")}
            choice={analysisChoice}
            inherited={inheritedModelChoice}
            onChange={(choice) => {
              const nextModel = buildTrialModelSelection(
                settings,
                choice,
                draft.model?.streamOverride ?? null,
              );
              handleDraftChange({ ...draft, model: nextModel });
            }}
          />

          <ModelField
            label={t("models.writerLabel")}
            follow={t("models.writerFollow")}
            choice={writerChoice}
            inherited={effectiveAnalysisChoice}
            onChange={(choice) => {
              const nextWriter = buildTrialModelSelection(
                settings,
                choice,
                draft.writer?.streamOverride ?? null,
              );
              handleDraftChange({ ...draft, writer: nextWriter });
            }}
          />

          <ModelField
            label={t("models.reviewerLabel")}
            follow={t("models.reviewerFollow")}
            choice={reviewerChoice}
            inherited={effectiveAnalysisChoice}
            onChange={(choice) => {
              const nextReviewer = buildTrialModelSelection(
                settings,
                choice,
                draft.reviewer?.streamOverride ?? null,
              );
              handleDraftChange({ ...draft, reviewer: nextReviewer });
            }}
          />

          {effectiveAnalysisSelection?.providerType !== "antigravity_cli" && (
            <div className="space-y-1.5 text-xs">
              <div className="font-medium text-muted-foreground">{t("models.streamLabel")}</div>
              <SettingsSegmented<StreamChoice>
                value={streamChoice}
                onChange={(nextStream) => {
                  const override = nextStream === "follow" ? null : nextStream === "on";
                  const nextModel = buildTrialModelSelection(
                    settings,
                    trialModelSelectionToChoice(draft.model),
                    override,
                  );
                  handleDraftChange({ ...draft, model: nextModel });
                }}
                options={[
                  { value: "follow", label: t("models.streamFollow") },
                  { value: "on", label: t("models.streamOn") },
                  { value: "off", label: t("models.streamOff") },
                ]}
              />
            </div>
          )}

          {hasSiwcModel && (
            <p role="alert" className="text-xs text-destructive">
              {t("models.siwcBlocked")}
            </p>
          )}

          <p className="text-xs text-muted-foreground">{t("models.neverAutoSwitch")}</p>
        </div>
      );
    }

    if (rightPane === "preview") {
      return (
        <div className="space-y-3 text-xs">
          {/* Multiple sendable actions switch inside preview */}
          {finalActions.previews.length > 1 && (
            <div className="flex flex-wrap gap-1.5">
              {finalActions.previews.map((act, idx) => {
                const active =
                  previewPane?.sourceAction.command.action === act.command.action &&
                  previewPane?.sourceAction.label === act.label;
                return (
                  <button
                    key={`${act.verb}-${act.command.action ?? idx}`}
                    type="button"
                    aria-pressed={active}
                    onClick={() =>
                      void executeCommand("preview", act.command, { sourceAction: act })
                    }
                    className={cn(
                      "rounded-md px-2.5 py-1.5 text-xs font-medium transition-colors",
                      active
                        ? "bg-primary/15 text-primary dark:bg-primary/25 dark:text-foreground"
                        : "bg-muted text-muted-foreground hover:text-foreground",
                    )}
                  >
                    {act.label}
                  </button>
                );
              })}
            </div>
          )}

          {previewLoading ? (
            <div className="flex items-center gap-2 py-8 text-muted-foreground" role="status">
              <Loader2 className="size-4 animate-spin" />
              <span>{t("preview.loading")}</span>
            </div>
          ) : !previewPane ? (
            <div className="space-y-2 py-4 text-muted-foreground">
              <p>{t("preview.emptyInputs")}</p>
            </div>
          ) : (
            <>
              <div className="flex flex-wrap items-center gap-1.5">
                <Badge variant="secondary">
                  {t("preview.requestCount", { count: previewPane.preview.count })}
                </Badge>
                {previewPane.preview.reusable > 0 && (
                  <Badge variant="outline">
                    {t("preview.reusableCount", { count: previewPane.preview.reusable })}
                  </Badge>
                )}
              </div>

              {previewPane.preview.count > previewPane.preview.requests.length && (
                <p className="text-muted-foreground">{t("preview.followUp")}</p>
              )}

              {previewPane.preview.models.length > 0 && (
                <div className="space-y-1">
                  <div className="font-semibold text-muted-foreground">{t("preview.targetModels")}</div>
                  <div className="flex flex-wrap gap-1.5">
                    {previewPane.preview.models.map((m, idx) => (
                      <Badge key={idx} variant="outline">
                        {describeTrialModel(m, settings, t("models.summaryDefault"))}
                      </Badge>
                    ))}
                  </div>
                </div>
              )}

              {previewPane.preview.pending.length > 0 && (
                <div role="alert" className="space-y-1 rounded-lg bg-muted p-3">
                  <div className="font-semibold text-foreground">{t("preview.pendingTitle")}</div>
                  <ul className="list-disc space-y-0.5 pl-4 text-muted-foreground">
                    {previewPane.preview.pending.map((item, idx) => (
                      <li key={idx} className="break-words">
                        {formatPendingPreviewItem(item)}
                      </li>
                    ))}
                  </ul>
                </div>
              )}

              {previewPane.preview.requests.length === 0 ? (
                <p className="rounded-lg bg-muted/40 p-3 text-muted-foreground">
                  {t("preview.emptyInputs")}
                </p>
              ) : (
                <div className="space-y-2">
                  <div className="font-semibold text-muted-foreground">
                    {t("preview.inputsTitle", { count: previewPane.preview.requests.length })}
                  </div>
                  {previewPane.preview.requests.map((req, idx) => {
                    const matchedTask = req.questionId
                      ? draft.tasks.find((task) => task.id === req.questionId)
                      : null;
                    const taskTitle = matchedTask?.title?.trim() || null;
                    return (
                      <details key={`${req.questionId}-${idx}`} open={idx === 0} className="rounded-lg border">
                        <summary className="cursor-pointer px-3 py-2 font-medium">
                          {t("preview.inputIndex", { index: idx + 1 })}
                          {taskTitle ? ` · ${taskTitle}` : ""}
                        </summary>
                        <div className="space-y-2 border-t px-3 py-2.5">
                          {req.system && (
                            <div className="space-y-1">
                              <div className="font-semibold text-muted-foreground">
                                {t("preview.systemPrompt")}
                              </div>
                              <pre className="max-h-48 overflow-auto whitespace-pre-wrap break-words rounded-md bg-muted/40 p-2 font-mono text-[11px] leading-relaxed select-text">
                                {req.system}
                              </pre>
                            </div>
                          )}
                          {req.user && (
                            <div className="space-y-1">
                              <div className="font-semibold text-muted-foreground">
                                {t("preview.userPrompt")}
                              </div>
                              <pre className="max-h-56 overflow-auto whitespace-pre-wrap break-words rounded-md bg-muted/40 p-2 font-mono text-[11px] leading-relaxed select-text">
                                {req.user}
                              </pre>
                            </div>
                          )}
                          {req.messages && req.messages.length > 0 && (
                            <div className="space-y-1">
                              <div className="font-semibold text-muted-foreground">
                                {t("preview.messagesLabel", { count: req.messages.length })}
                              </div>
                              <div className="space-y-1.5">
                                {req.messages.map((msg, mIdx) => (
                                  <div key={mIdx} className="rounded-md bg-muted/40 p-2">
                                    <div className="mb-0.5 font-mono text-[10px] uppercase text-muted-foreground">
                                      {msg.role}
                                    </div>
                                    <pre className="max-h-40 overflow-auto whitespace-pre-wrap break-words font-mono text-[11px] leading-relaxed select-text">
                                      {msg.text}
                                    </pre>
                                  </div>
                                ))}
                              </div>
                            </div>
                          )}
                        </div>
                      </details>
                    );
                  })}
                </div>
              )}

              {previewPane.preview.pending.length === 0 && (
                <div className="pt-2">
                  <Button
                    type="button"
                    disabled={commandBusy}
                    className={cn("w-full", PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                    onClick={() => {
                      const current = previewPane;
                      closeRightPane();
                      void executeCommand("runs", {
                        ...current.sourceAction.command,
                        previewHash: current.preview.previewHash,
                      });
                    }}
                  >
                    {t("preview.startWithPreview")}
                  </Button>
                </div>
              )}
            </>
          )}
        </div>
      );
    }

    if (rightPane === "liveTail") {
      return (
        <div className="space-y-2.5 text-xs">
          {liveTail && liveTail.text ? (
            <>
              <div className="text-muted-foreground">
                {isZh ? `已收到 ${liveTail.total} 字（显示末尾片段）` : `${liveTail.total} chars received (tail)`}
              </div>
              {/* Plain text only, never parse incomplete Markdown or external images. */}
              <pre className="max-h-[65vh] overflow-auto whitespace-pre-wrap break-words rounded-lg bg-muted/40 p-3 font-mono text-xs leading-relaxed select-text">
                {liveTail.text}
              </pre>
            </>
          ) : (
            <p className="flex items-center gap-2 py-4 text-muted-foreground">
              <Loader2 className="size-3.5 animate-spin" />
              <span>{isZh ? "正在等待模型返回文字…" : "Waiting for output…"}</span>
            </p>
          )}
        </div>
      );
    }

    if (rightPane === "process") {
      return (
        <div className="space-y-3 text-xs">
          {liveTail && isRunning && liveTail.text && (
            <div className="space-y-1.5 rounded-lg bg-muted/40 p-2.5">
              <div className="font-medium text-foreground">
                {t("rightPane.liveTail")} ({liveTail.total})
              </div>
              <pre className="max-h-40 overflow-auto whitespace-pre-wrap break-words font-mono text-[11px] leading-relaxed select-text">
                {liveTail.text}
              </pre>
            </div>
          )}

          {steps.length === 0 ? (
            <p className="py-4 text-muted-foreground">{t("history.empty")}</p>
          ) : (
            <div className="divide-y divide-border/70">
              {[...steps].reverse().map((step) => {
                const expanded = expandedStepIds.has(step.id);
                const loaded = isStepContentLoaded(step);
                const loadingThis = loadingStepIds.has(step.id);
                const kindLabel = t(`history.kind.${step.kind}`, { defaultValue: step.kind });
                const statusLabel = t(`history.status.${step.status}`, { defaultValue: step.status });
                const receiptStatus = step.output?.receipt?.status ?? "not_applicable";
                const receiptLabel = t(`history.receipt.${receiptStatus}`, {
                  defaultValue: receiptStatus,
                });
                const errPres = step.errorCode
                  ? resolveForgeErrorPresentation(step.errorCode, t, {
                      dictionary,
                      httpStatus: step.errorHttpStatus,
                      canRetryNonStream: step.canRetryNonStream,
                    })
                  : null;

                const isLatestAttemptInLatestRun = Boolean(
                  latestRunState &&
                    step.runId === latestRunState.runId &&
                    latestRunState.latestByUnit.get(step.unitKey)?.id === step.id,
                );
                const canRetryStep =
                  !isRunning &&
                  isLatestAttemptInLatestRun &&
                  (step.status === "failed" ||
                    step.status === "stopped" ||
                    step.status === "partial" ||
                    step.status === "unconfirmed");

                return (
                  <div key={step.id} className="space-y-2 py-2.5">
                    <div className="flex items-center justify-between gap-2">
                      <div className="flex min-w-0 flex-wrap items-center gap-1.5">
                        <span className="font-medium text-foreground">{kindLabel}</span>
                        <Badge
                          variant={
                            step.status === "failed"
                              ? "destructive"
                              : step.status === "done"
                                ? "secondary"
                                : "outline"
                          }
                          className="text-[11px]"
                        >
                          {statusLabel}
                        </Badge>
                        {step.attempt > 1 && (
                          <span className="text-muted-foreground">
                            {t("history.attempt", { attempt: step.attempt })}
                          </span>
                        )}
                      </div>

                      <div className="flex shrink-0 items-center gap-1">
                        {canRetryStep && (
                          step.status === "unconfirmed" ? (
                            <Button
                              type="button"
                              variant="outline"
                              size="xs"
                              disabled={commandBusy || restoreGenMismatch || instanceChanged}
                              onClick={() => {
                                setUnconfirmedSelected(new Set());
                                setUnconfirmedNonStream(false);
                                openRightPane("unconfirmed");
                              }}
                            >
                              {t("run.confirmUnconfirmed", { count: 1 })}
                            </Button>
                          ) : (
                            <>
                              <Button
                                type="button"
                                variant="outline"
                                size="xs"
                                disabled={commandBusy || restoreGenMismatch || instanceChanged}
                                onClick={() =>
                                  void executeCommand(
                                    "retry",
                                    { stepIds: [step.id], nonStream: false },
                                    { explicitRunId: step.runId },
                                  )
                                }
                              >
                                {t("errorCards.retry.action")}
                              </Button>
                              {step.canRetryNonStream && (
                                <Button
                                  type="button"
                                  variant="ghost"
                                  size="xs"
                                  disabled={commandBusy || restoreGenMismatch || instanceChanged}
                                  onClick={() =>
                                    void executeCommand(
                                      "retry",
                                      { stepIds: [step.id], nonStream: true },
                                      { explicitRunId: step.runId },
                                    )
                                  }
                                >
                                  {t("errorCards.retryNonStream.action")}
                                </Button>
                              )}
                            </>
                          )
                        )}
                        <Button
                          type="button"
                          variant="ghost"
                          size="xs"
                          onClick={() => {
                            setExpandedStepIds((prev) => {
                              const next = new Set(prev);
                              if (next.has(step.id)) next.delete(step.id);
                              else {
                                next.add(step.id);
                                if (sessionId && !loaded && !isForgeStepActive(step.status)) {
                                  void hydrateStep(sessionId, step.id);
                                }
                              }
                              return next;
                            });
                          }}
                        >
                          <Eye className="size-3" />
                          <span>{expanded ? t("history.hideDetail") : t("history.viewDetail")}</span>
                        </Button>
                      </div>
                    </div>

                    {errPres && (
                      <div className="text-destructive">{errPres.title}</div>
                    )}

                    {expanded && (
                      <div className="space-y-2 rounded-lg bg-muted/35 p-2.5">
                        <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-muted-foreground">
                          {step.model && <span>{describeTrialModel(step.model, settings, "")}</span>}
                          {step.output?.usage &&
                            (step.output.usage.promptTokens != null ||
                              step.output.usage.completionTokens != null) && (
                              <span>
                                {t("history.usage", {
                                  prompt: step.output.usage.promptTokens ?? 0,
                                  completion: step.output.usage.completionTokens ?? 0,
                                })}
                              </span>
                            )}
                          {receiptStatus !== "not_applicable" && <span>{receiptLabel}</span>}
                        </div>

                        {step.output?.text ? (
                          <div className="space-y-1">
                            <div className="flex items-center justify-between gap-2">
                              <span className="font-medium text-muted-foreground">
                                {t("history.rawOutput")}
                              </span>
                              <Button
                                type="button"
                                variant="ghost"
                                size="xs"
                                onClick={() => {
                                  void copyTextToClipboard(step.output?.text ?? "").then(() =>
                                    toast.success(t("storage.copiedToast")),
                                  );
                                }}
                              >
                                <Copy className="size-3" />
                                <span>{t("storage.copyDraft")}</span>
                              </Button>
                            </div>
                            <pre className="max-h-60 overflow-auto whitespace-pre-wrap break-words rounded-md bg-background p-2 font-mono text-[11px] leading-relaxed select-text">
                              {step.output.text}
                            </pre>
                          </div>
                        ) : loadingThis ? (
                          <p className="flex items-center gap-1.5 text-muted-foreground">
                            <Loader2 className="size-3 animate-spin" />
                            <span>{t("history.loadingContent")}</span>
                          </p>
                        ) : !loaded && sessionId && !isForgeStepActive(step.status) ? (
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            onClick={() => void hydrateStep(sessionId, step.id)}
                          >
                            {t("history.loadContent")}
                          </Button>
                        ) : null}
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          )}
        </div>
      );
    }

    if (rightPane === "conflict" && conflict) {
      return (
        <div className="space-y-3 text-xs">
          <p className="leading-relaxed text-muted-foreground">{t("conflict.desc")}</p>
          <DraftConflictCard heading={t("conflict.localHeading")} draft={conflict.localDraft} t={t} />
          <DraftConflictCard heading={t("conflict.remoteHeading")} draft={conflict.remoteSession.draft} t={t} />
          <div className="flex flex-col gap-2 pt-1">
            <Button
              type="button"
              className={cn("w-full", PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
              disabled={commandBusy || restoreGenMismatch || instanceChanged}
              onClick={() => void handleResolveKeepLocal()}
            >
              {t("conflict.keepLocal")}
            </Button>
            <Button
              type="button"
              variant="outline"
              className={cn("w-full", TOUCH_BTN_CLASS)}
              disabled={commandBusy}
              onClick={handleResolveUseRemote}
            >
              {t("conflict.useRemote")}
            </Button>
            <Button
              type="button"
              variant="secondary"
              className={cn("w-full", TOUCH_BTN_CLASS)}
              disabled={commandBusy || restoreGenMismatch || instanceChanged}
              onClick={() => void handleResolveForkLocal()}
            >
              {t("conflict.forkLocal")}
            </Button>
          </div>
        </div>
      );
    }

    if (rightPane === "unconfirmed") {
      const list = latestRunState?.unconfirmed ?? [];
      return (
        <div className="space-y-3 text-xs">
          <p className="leading-relaxed text-muted-foreground">{t("run.unconfirmedDesc")}</p>
          <div className="space-y-2">
            {list.map((step) => {
              const checked = unconfirmedSelected.has(step.id);
              const kindLabel = t(`history.kind.${step.kind}`, { defaultValue: step.kind });
              const matchedTask = step.taskId
                ? draft.tasks.find((task) => task.id === step.taskId)
                : null;
              return (
                <label
                  key={step.id}
                  className="flex cursor-pointer items-start gap-2.5 rounded-lg border p-2.5 hover:bg-accent/40"
                >
                  <Checkbox
                    checked={checked}
                    onCheckedChange={(val) => {
                      setUnconfirmedSelected((prev) => {
                        const next = new Set(prev);
                        if (val === true) next.add(step.id);
                        else next.delete(step.id);
                        return next;
                      });
                    }}
                  />
                  <div className="min-w-0 flex-1 space-y-0.5">
                    <div className="flex flex-wrap items-center gap-1.5 font-medium text-foreground">
                      <span>{kindLabel}</span>
                      {matchedTask?.title && (
                        <span className="text-muted-foreground">· {matchedTask.title}</span>
                      )}
                      <span className="text-muted-foreground">
                        {t("history.attempt", { attempt: step.attempt })}
                      </span>
                    </div>
                  </div>
                </label>
              );
            })}
          </div>

          <label className="flex cursor-pointer items-center gap-2 pt-1">
            <Checkbox
              checked={unconfirmedNonStream}
              onCheckedChange={(val) => setUnconfirmedNonStream(val === true)}
            />
            <span>{t("run.unconfirmedNonStream")}</span>
          </label>

          <div className="flex items-center gap-2 pt-2">
            <Button type="button" variant="outline" className="flex-1" onClick={closeRightPane}>
              {t("run.cancel")}
            </Button>
            <Button
              type="button"
              variant="destructive"
              className="flex-1"
              disabled={commandBusy || unconfirmedSelected.size === 0 || !latestRunState}
              onClick={() => {
                if (!latestRunState) return;
                const ids = latestRunState.unconfirmed.filter((step) => unconfirmedSelected.has(step.id)).map((step) => step.id);
                if (!ids.length || ids.length !== unconfirmedSelected.size) {
                  setUnconfirmedSelected(new Set());
                  toast.info(t("errors.forge_step_superseded"));
                  return;
                }
                closeRightPane();
                void executeCommand(
                  "retry",
                  {
                    stepIds: ids,
                    confirmedIds: ids,
                    nonStream: unconfirmedNonStream,
                  },
                  { explicitRunId: latestRunState.runId },
                );
              }}
            >
              {t("run.unconfirmedSubmit", { count: unconfirmedSelected.size })}
            </Button>
          </div>
        </div>
      );
    }

    if (rightPane === "localCopies") {
      return (
        <div className="space-y-3 text-xs">
          <div className="flex items-center justify-between gap-2">
            <p className="text-muted-foreground">{t("storage.firstSaveNotice")}</p>
          </div>

          {localCopiesList.length === 0 ? (
            <p className="py-4 text-muted-foreground">{t("storage.emptyCopies")}</p>
          ) : (
            <div className="divide-y divide-border/70">
              {localCopiesList.map((entry) => (
                <div key={entry.storageKey} className="space-y-2 py-2.5">
                  <div className="flex flex-wrap items-center gap-1.5">
                    <span className="font-medium text-foreground">
                      {entry.title || forgeMethodName(entry.method, isZh)}
                    </span>
                    <Badge variant="outline" className="text-[10px]">
                      {forgeMethodName(entry.method, isZh)}
                    </Badge>
                    <Badge variant={entry.isIsolated ? "destructive" : "secondary"} className="text-[10px]">
                      {entry.isIsolated
                        ? t("storage.isolatedTag")
                        : entry.isCurrentWindow
                          ? t("storage.currentTab")
                          : t("storage.otherTab")}
                    </Badge>
                  </div>
                  <div className="text-[11px] text-muted-foreground">
                    {formatRelativeOrShortTime(entry.updatedAt, isZh, t("records.justNow"))}
                  </div>
                  {Object.values(entry.record.byStep ?? {}).map((work, index) => (
                    <p key={index} className="line-clamp-3 break-words text-xs select-text">
                      {Object.values(work.editsByBlock).join(" ").slice(0, 160) || work.pendingComment}
                    </p>
                  ))}
                  {(entry.record.draft.intent || entry.record.draft.direction || entry.record.draft.feedback) && (
                    <p className="line-clamp-3 rounded bg-muted/40 p-2 text-foreground select-text">
                      {entry.record.draft.intent ||
                        entry.record.draft.direction ||
                        entry.record.draft.feedback}
                    </p>
                  )}
                  <div className="flex flex-wrap items-center gap-2">
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => {
                        if (!entry.isIsolated && entry.method === method && entry.sessionId === sessionId &&
                            !entry.record.strippedSourceIndexes?.length) {
                          const restored = entry.record.byStep ?? {};
                          workByStepRef.current = restored;
                          setWorkByStep(restored);
                          projectionRef.current = null;
                          setProjection(null);
                          pendingDraftOpRef.current = null;
                          if (entry.dirty) {
                            const remote = serverSessionRef.current;
                            draftBaseRevisionRef.current = entry.baseRevision;
                            isDirtyRef.current = true;
                            if (remote && remote.summary.revision !== entry.baseRevision) {
                              const next = { localDraft: entry.record.draft, baseRevision: entry.baseRevision, remoteSession: remote };
                              conflictRef.current = next;
                              setConflict(next);
                              openRightPane("conflict");
                            }
                            handleDraftChange(entry.record.draft);
                          } else {
                            persistCurrentRecordLocally({ nextByStep: restored, immediate: true });
                          }
                          setPeerChangedBanner(false);
                          toast.success(isZh ? "已取回这份副本" : "Copy restored");
                          return;
                        }
                        // Across records or hosts only transfer explicitly chosen text, never old step references.
                        const d = entry.record.draft;
                        handleDraftChange({
                          ...draftRef.current,
                          title: d.title || draftRef.current.title,
                          intent: d.intent || draftRef.current.intent,
                          direction: d.direction || draftRef.current.direction,
                          keep: d.keep || draftRef.current.keep,
                          feedback: d.feedback || draftRef.current.feedback,
                        });
                        setPeerChangedBanner(false);
                        toast.success(isZh ? "已取回文字到当前页面" : "Copied text into current draft");
                      }}
                    >
                      {t("storage.useCopy")}
                    </Button>
                    <Button
                      type="button"
                      variant="ghost"
                      size="xs"
                      onClick={() => {
                        const text = copyDraftAsPlainText(entry.record.draft, null, entry.record.byStep);
                        void copyTextToClipboard(text).then(() => toast.success(t("storage.copiedToast")));
                      }}
                    >
                      <Copy className="size-3" />
                      <span>{t("storage.copyDraft")}</span>
                    </Button>
                    <Button
                      type="button"
                      variant="ghost"
                      size="xs"
                      className="text-destructive"
                      onClick={() => {
                        deleteForgeLocalCopy(entry.storageKey);
                        setLocalCopiesList(listForgeLocalCopies({ includeIsolated: true }));
                      }}
                    >
                      {t("storage.deleteCopy")}
                    </Button>
                  </div>
                </div>
              ))}
            </div>
          )}

          <div className="border-t pt-2">
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="w-full text-destructive"
              onClick={() => {
                clearAllForgeLocalCopies();
                setLocalCopiesList([]);
                setPeerChangedBanner(false);
                toast.success(t("storage.clearedToast"));
              }}
            >
              <Trash2 className="size-3.5" />
              <span>{t("storage.clearAll")}</span>
            </Button>
          </div>
        </div>
      );
    }

    return null;
  };

  // ---- Bottom Action Bar ----
  const renderBottomBar = () => {
    const { primary, secondary, status, previews, savedStyleId } = finalActions;
    const isRunningBar = status.kind === "running";
    const isMissingBar = status.kind === "missing";

    const runningStepLabel = isRunningBar
      ? t(`history.kind.${status.stepKind}`, {
          defaultValue: forgeMethodName(method, isZh),
        })
      : "";

    const primaryIsBlocked = Boolean(primary.missingTarget);
    const primaryDisabled =
      forgeUnsupported ||
      (primary.verb !== "stop" && (commandBusy || restoreGenMismatch || instanceChanged));

    return (
      <div className="shrink-0 border-t border-border/80 bg-background pb-[env(safe-area-inset-bottom)]">
        {/* Progress hairline when running */}
        {isRunningBar && (
          <div className="h-0.5 w-full overflow-hidden bg-muted">
            <div className="h-full w-1/2 animate-pulse bg-primary" />
          </div>
        )}

        <div className="mx-auto w-full max-w-[720px] px-3 sm:px-4">
          {/* Upper status line (28px height target, wraps gracefully at large fonts per D part #1) */}
          <div className="flex min-h-[28px] flex-wrap items-center gap-x-1.5 gap-y-0.5 pt-1 text-xs text-muted-foreground">
            {isRunningBar ? (
              <>
                <ForgeElapsedTimer
                  startedAt={runStartedAt}
                  stepLabel={runningStepLabel}
                  totalChars={status.total}
                />
                <button
                  type="button"
                  onClick={() => openRightPane(capabilities.has("liveTail") ? "liveTail" : "process")}
                  className="shrink-0 font-medium text-primary hover:underline"
                >
                  {capabilities.has("liveTail") ? (isZh ? "看实时" : "Live") : t("bar.processLink")}
                </button>
              </>
            ) : isMissingBar ? (
              <button
                type="button"
                onClick={() => {
                  setMissingTarget(status.target);
                  toast.info(status.hint);
                }}
                className="min-w-0 flex-1 truncate text-left font-medium text-primary hover:underline"
              >
                {status.hint}
              </button>
            ) : projecting ? (
              <span className="inline-flex items-center gap-1.5">
                <Loader2 className="size-3 animate-spin" />
                <span>{t("bar.projecting")}</span>
              </span>
            ) : savedStyleId ? (
              <>
                <span className="text-foreground">{t("bar.savedNotice")}</span>
                <span className="flex-1" />
                {steps.length > 0 && (
                  <button
                    type="button"
                    onClick={() => openRightPane("process")}
                    className="shrink-0 font-medium text-primary hover:underline"
                  >
                    {t("bar.processLink")}
                  </button>
                )}
              </>
            ) : (
              <>
                <button
                  type="button"
                  onClick={() => openRightPane("models")}
                  className="inline-flex max-w-[160px] items-center gap-0.5 truncate font-medium text-primary hover:underline"
                >
                  <span className="truncate">
                    {describeTrialModel(effectiveAnalysisSelection, settings, t("models.summaryDefault"))}
                  </span>
                  <ChevronDown className="size-3 shrink-0" />
                </button>

                {previews.length > 0 && (
                  <>
                    <span aria-hidden="true">·</span>
                    <button
                      type="button"
                      onClick={() => {
                        const targetAct = previews[0];
                        void executeCommand("preview", targetAct.command, { sourceAction: targetAct });
                      }}
                      className="hover:text-foreground hover:underline"
                    >
                      {status.count === null
                        ? t("bar.checkRequestCount")
                        : status.reusable > 0
                          ? t("bar.requestEstimateWithReuse", {
                              count: status.count,
                              reusable: status.reusable,
                            })
                          : t("bar.requestEstimate", { count: status.count })}
                    </button>
                    <span aria-hidden="true">·</span>
                    <button
                      type="button"
                      onClick={() => {
                        const targetAct = previews[0];
                        void executeCommand("preview", targetAct.command, { sourceAction: targetAct });
                      }}
                      className="font-medium text-primary hover:underline"
                    >
                      {t("bar.sendPreview")}
                    </button>
                  </>
                )}

                {method === "heart" && heartLikedCount > 0 && (
                  <>
                    <span aria-hidden="true">·</span>
                    <span className="font-medium text-primary">
                      {isZh ? `已留 ${heartLikedCount} 段` : `${heartLikedCount} kept`}
                    </span>
                  </>
                )}

                <span className="flex-1" />

                {draftSaveState === "error" && (
                  <button
                    type="button"
                    onClick={() => void flushDraft({ allowCreateIfMeaningful: true })}
                    className="shrink-0 font-medium text-destructive hover:underline"
                  >
                    {t("draft.saveFailed")}
                  </button>
                )}
                {steps.length > 0 && draftSaveState !== "error" && (
                  <button
                    type="button"
                    onClick={() => openRightPane("process")}
                    className="shrink-0 font-medium text-primary hover:underline"
                  >
                    {t("bar.processLink")}
                  </button>
                )}
              </>
            )}
          </div>

          {/* Lower action buttons row (40px height) */}
          <div className="flex items-center gap-2 py-2">
            {secondary.map((sec, idx) => {
              const secBlocked = Boolean(sec.missingTarget);
              return (
                <Button
                  key={`${sec.verb}-${sec.command.action ?? idx}`}
                  type="button"
                  variant="secondary"
                  disabled={commandBusy || forgeUnsupported || restoreGenMismatch || instanceChanged}
                  aria-disabled={secBlocked || undefined}
                  onClick={() => dispatchAction(sec)}
                  className={cn("h-10 shrink-0 px-3 text-sm font-medium", secBlocked && "opacity-55")}
                >
                  {sec.label}
                </Button>
              );
            })}

            <Button
              type="button"
              variant={isRunningBar ? "secondary" : "default"}
              disabled={primaryDisabled}
              aria-disabled={primaryIsBlocked || undefined}
              onClick={() => dispatchAction(primary)}
              className={cn(
                "h-10 flex-1 text-sm font-semibold",
                !isRunningBar && PRIMARY_BTN_CLASS,
                primaryIsBlocked && "opacity-50 hover:opacity-60",
              )}
            >
              {isRunningBar && <Square className="mr-1.5 size-3.5" />}
              <span>{primary.label}</span>
            </Button>
          </div>
        </div>
      </div>
    );
  };

  const handleBackNavigation = () => {
    void attemptLeave(() => {
      if (onReturnBack && onReturnBack()) return;
      void navigate(mergeTarget?.returnTo || chatPath);
    });
  };

  return (
    <div
      className="rk-management flex h-[100dvh] flex-col overflow-hidden bg-background text-foreground"
      style={visualViewportHeight ? { height: `${visualViewportHeight}px` } : undefined}
    >
      {/* 1. Top Bar */}
      <header className="rk-tool-bar shrink-0 border-b border-border/80">
        <div className="mx-auto flex min-h-11 w-full max-w-[1440px] items-center gap-1 px-2 sm:px-4">
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className={TOUCH_BTN_CLASS}
            onClick={handleBackNavigation}
          >
            <ArrowLeft className="size-4" />
            <span className="hidden sm:inline">
              {hasReturnPoint ? t("nav.backToOrigin") : t("nav.backToChat")}
            </span>
          </Button>

          <h1
            className="mr-auto truncate text-base font-semibold tracking-wide"
            style={{
              fontFamily:
                '"Noto Serif CJK SC", "Source Han Serif SC", "Songti SC", var(--font-serif), serif',
            }}
          >
            {t("nav.title")}
          </h1>

          {/* Desktop / tablet quick links */}
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="hidden sm:inline-flex"
            onClick={() => void attemptLeave(onOpenLibrary)}
          >
            <BookOpen className="size-4" />
            <span>
              {t("nav.library")}
              {styles.length > 0 ? ` ${styles.length}` : ""}
            </span>
          </Button>

          {!isWide && (
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className={TOUCH_ICON_CLASS}
              aria-label={t("menu.records")}
              title={t("menu.records")}
              onClick={() => openRightPane(rightPane === "history" ? null : "history")}
            >
              <History className="size-4" />
            </Button>
          )}

          {/* New record (+) */}
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            className={TOUCH_ICON_CLASS}
            aria-label={t("menu.newSession")}
            title={t("menu.newSession")}
            onClick={() => void handleStartNewSession()}
          >
            <Plus className="size-4" />
          </Button>

          {/* More menu */}
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button
                type="button"
                variant="ghost"
                size="icon-sm"
                className={TOUCH_ICON_CLASS}
                aria-label={t("menu.more")}
                title={t("menu.more")}
              >
                <MoreHorizontal className="size-4" />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="w-52">
              <DropdownMenuItem
                className="sm:hidden"
                onSelect={() => void attemptLeave(onOpenLibrary)}
              >
                <BookOpen className="mr-2 size-4" />
                <span>
                  {t("nav.library")}
                  {styles.length > 0 ? ` (${styles.length})` : ""}
                </span>
              </DropdownMenuItem>
              <DropdownMenuItem onSelect={() => void attemptLeave(onOpenFreeBlend)}>
                <BookOpen className="mr-2 size-4" />
                <span>
                  {t("nav.freeBlend")}
                  {furnaceItemCount > 0 ? ` (${furnaceItemCount})` : ""}
                </span>
              </DropdownMenuItem>
              <DropdownMenuItem onSelect={() => openRightPane("process")}>
                <History className="mr-2 size-4" />
                <span>{t("menu.process")}</span>
              </DropdownMenuItem>
              <DropdownMenuItem
                onSelect={() => {
                  setLocalCopiesList(listForgeLocalCopies({ includeIsolated: true }));
                  openRightPane("localCopies");
                }}
              >
                <Save className="mr-2 size-4" />
                <span>{t("menu.localCopies")}</span>
              </DropdownMenuItem>
              <DropdownMenuItem onSelect={() => void attemptLeave(() => void navigate("/settings/distill"))}>
                <Settings className="mr-2 size-4" />
                <span>{t("menu.settings")}</span>
              </DropdownMenuItem>
              {(sessionId || isDirty) && (
                <>
                  <DropdownMenuSeparator />
                  <DropdownMenuItem
                    disabled={commandBusy || (Boolean(sessionId) && (restoreGenMismatch || instanceChanged))}
                    onSelect={() => void handleDiscardSession()}
                  >
                    <Trash2 className="mr-2 size-4" />
                    <span>{t("session.discardAction")}</span>
                  </DropdownMenuItem>
                </>
              )}
              <DropdownMenuSeparator />
              <DropdownMenuItem
                className="text-destructive"
                onSelect={() => {
                  clearAllForgeLocalCopies();
                  setLocalCopiesList([]);
                  setPeerChangedBanner(false);
                  toast.success(t("storage.clearedToast"));
                }}
              >
                <Trash2 className="mr-2 size-4" />
                <span>{t("menu.clearLocal")}</span>
              </DropdownMenuItem>
            </DropdownMenuContent>
          </DropdownMenu>
        </div>
      </header>

      {/* Merge target banner when picking for a specific assistant */}
      {mergeTarget?.assistantId && (
        <div className="shrink-0 border-b bg-primary/10 px-3 py-1.5 text-xs text-primary sm:px-4">
          <div className="mx-auto flex max-w-[1440px] items-center justify-between gap-2">
            <span className="truncate font-medium">
              {mergeTarget.assistantName || mergeTarget.assistantId}
            </span>
            {onClearMergeTarget && (
              <Button type="button" variant="ghost" size="xs" onClick={onClearMergeTarget}>
                <X className="size-3.5" />
              </Button>
            )}
          </div>
        </div>
      )}

      {/* Pending in-app leave confirmation */}
      {leaveBlocker.state === "blocked" && (
        <div role="alert" className="shrink-0 border-b bg-muted px-3 py-2 text-xs sm:px-4">
          <div className="mx-auto flex max-w-[1440px] flex-wrap items-center justify-between gap-2">
            <div className="min-w-0 flex-1">
              <span className="font-semibold text-foreground">{t("storage.leaveConfirmTitle")}：</span>
              <span className="text-muted-foreground">{t("storage.leaveConfirmDesc")}</span>
            </div>
            <div className="flex items-center gap-2">
              <Button type="button" size="xs" variant="outline" onClick={() => leaveBlocker.reset()}>
                {t("storage.stayHere")}
              </Button>
              <Button
                type="button"
                size="xs"
                variant="secondary"
                onClick={() => {
                  persistCurrentRecordLocally({ immediate: true });
                  flushPendingLocalRecord();
                  leaveBlocker.proceed();
                }}
              >
                {t("storage.leaveAnyway")}
              </Button>
            </div>
          </div>
        </div>
      )}

      {/* 2. Narrow-screen sticky method row / 9-grid */}
      {!isWide && (
        <div className="shrink-0 border-b border-border/60 bg-background px-3 py-1.5">
          {gridExpanded ? (
            <DistillForgeGrid
              selected={method}
              onSelect={(m) => void handleMethodSelect(m)}
              wide={false}
              runningMethods={runningMethods}
              attentionMethods={attentionMethods}
            />
          ) : (
            <DistillForgeMethodRow
              method={method}
              running={runningMethods.has(method)}
              attention={attentionMethods.has(method)}
              onExpand={() => {
                // Dismiss keyboard when manually opening the 9-grid.
                if (typeof document !== "undefined" && document.activeElement instanceof HTMLElement) {
                  document.activeElement.blur();
                }
                manualGridOpenRecordRef.current = `${method}:${sessionId ?? "new"}`;
                setGridExpanded(true);
              }}
            />
          )}
        </div>
      )}

      {/* 3. Main Body: Wide 2/3-col CSS Grid (Left Nav | Center Work+Bar | Optional Right Pane), Narrow Flex Column */}
      <div
        className={cn(
          "min-h-0 flex-1 overflow-hidden",
          isWide
            ? canSideBySideInspector && rightPane !== null
              ? "grid grid-cols-[276px_minmax(0,1fr)_320px]"
              : "grid grid-cols-[276px_minmax(0,1fr)]"
            : "flex flex-col",
        )}
      >
        {/* Wide Left Navigation Column: Compact 9-Grid + Records List (tour.js web()) */}
        {isWide && (
          <aside className="flex min-h-0 flex-col overflow-y-auto border-r border-border/70 p-3">
            <DistillForgeGrid
              selected={method}
              onSelect={(m) => void handleMethodSelect(m)}
              wide={false}
              runningMethods={runningMethods}
              attentionMethods={attentionMethods}
            />

            <div className="mt-4 flex items-center justify-between gap-2 pb-1.5">
              <span className="text-sm font-semibold text-foreground">{t("session.switcherLabel")}</span>
              <span className="text-xs text-muted-foreground">
                {displayedSessions.length > 0 ? displayedSessions.length : ""}
              </span>
            </div>

            {renderRecordsList()}
          </aside>
        )}

        {/* Center Workbench Column (independently scrollable content + fixed bottom action bar) */}
        <section className="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden">
          {isEmbeddedBlendRatio ? (
            <div className="flex min-h-0 flex-1 flex-col overflow-hidden">
              <div className="shrink-0 border-b border-border/60 px-3 py-2 sm:px-6">
                <div className="mx-auto flex max-w-[720px] rounded-lg bg-muted p-0.5 text-sm">
                  {(
                    [
                      ["primary", t("segments.blendPrimary")],
                      ["ratio", t("segments.blendRatio")],
                    ] as const
                  ).map(([val, label]) => (
                    <button
                      key={val}
                      type="button"
                      aria-pressed={segment === val}
                      onClick={() => setSegment(val)}
                      className={cn(
                        "min-h-9 flex-1 rounded-md py-1 text-center font-medium transition-colors sm:min-h-8",
                        segment === val
                          ? "bg-primary/15 text-primary dark:bg-primary/25 dark:text-foreground"
                          : "text-muted-foreground hover:text-foreground",
                      )}
                    >
                      {label}
                    </button>
                  ))}
                </div>
              </div>
              <div className="min-h-0 flex-1 overflow-hidden [&>.rk-management]:h-full [&>.rk-management>header>div>button:first-child]:hidden">
                {renderBlendRatio?.()}
              </div>
            </div>
          ) : (
            <div
              ref={scrollRef}
              onScroll={(e) => {
                handleAnchor(
                  createEmptyForgeAnchor({
                    sectionId: "scroll",
                    offset: Math.round(e.currentTarget.scrollTop),
                  }),
                );
              }}
              onFocusCapture={(e) => {
                // Focusing an input collapses the narrow 9-grid automatically.
                if (
                  !isWide &&
                  gridExpanded &&
                  (e.target instanceof HTMLInputElement ||
                    e.target instanceof HTMLTextAreaElement ||
                    (e.target instanceof HTMLElement && e.target.isContentEditable))
                ) {
                  setGridExpanded(false);
                }
              }}
              className="min-h-0 flex-1 overflow-y-auto"
            >
              <div className="mx-auto w-full max-w-[720px] space-y-3 px-3 py-3 sm:px-6 sm:py-4">
                <SettingsSyncNotice />

                {/* Embedded Extract Source (non-embedded Extract/Blend render their own SegmentSwitch inside ForgeWorkbench) */}
                {isEmbeddedExtractSource ? (
                  <>
                    <div className="flex rounded-lg bg-muted p-0.5 text-sm">
                      {(
                        [
                          ["source", t("segments.extractSource")],
                          ["evidence", t("segments.extractEvidence")],
                        ] as const
                      ).map(([val, label]) => (
                        <button
                          key={val}
                          type="button"
                          aria-pressed={segment === val}
                          onClick={() => setSegment(val)}
                          className={cn(
                            "min-h-9 flex-1 rounded-md py-1 text-center font-medium transition-colors sm:min-h-8",
                            segment === val
                              ? "bg-primary/15 text-primary dark:bg-primary/25 dark:text-foreground"
                              : "text-muted-foreground hover:text-foreground",
                          )}
                        >
                          {label}
                        </button>
                      ))}
                    </div>
                    <div className="min-w-0">{renderExtractSource?.()}</div>
                  </>
                ) : (
                <>
                  {/* Legacy phone host fallback */}
                  {forgeUnsupported && (
                    <div role="alert" className="space-y-2 rounded-lg bg-muted p-3.5 text-xs">
                      <div className="font-semibold text-foreground">{t("nav.unsupportedTitle")}</div>
                      <p className="leading-relaxed text-muted-foreground">{t("nav.unsupportedDesc")}</p>
                      <div className="flex flex-wrap gap-2">
                        <Button type="button" size="sm" variant="outline" onClick={onOpenLibrary}>
                          {t("nav.library")}
                        </Button>
                        <Button type="button" size="sm" variant="outline" onClick={onOpenExtract}>
                          {forgeMethodName("extract", isZh)}
                        </Button>
                        <Button type="button" size="sm" variant="outline" onClick={onOpenFreeBlend}>
                          {t("nav.freeBlend")}
                        </Button>
                      </div>
                    </div>
                  )}

                  {/* First-save browser localStorage notice */}
                  {showStorageNotice && !forgeUnsupported && (
                    <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-muted/60 px-3 py-2 text-xs text-muted-foreground">
                      <span className="min-w-0 flex-1">{t("storage.firstSaveNotice")}</span>
                      <Button
                        type="button"
                        variant="ghost"
                        size="xs"
                        onClick={() => {
                          acknowledgeForgeLocalStorageNotice();
                          setShowStorageNotice(false);
                        }}
                      >
                        {t("storage.gotIt")}
                      </Button>
                    </div>
                  )}

                  {/* Degraded localStorage warning with Retry + Copy */}
                  {storageStatus !== "ok" && (
                    <div role="alert" className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs">
                      <span className="font-medium text-destructive">
                        {storageStatus === "quota_exceeded"
                          ? t("storage.quotaExceeded")
                          : storageStatus === "session_only"
                            ? t("storage.sessionOnly")
                            : t("storage.memoryOnly")}
                      </span>
                      <div className="flex items-center gap-1.5">
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          onClick={() => persistCurrentRecordLocally({ immediate: true })}
                        >
                          {t("draft.retrySave")}
                        </Button>
                        <Button
                          type="button"
                          variant="ghost"
                          size="xs"
                          onClick={() => {
                            const txt = copyDraftAsPlainText(draft, visibleProjection, workByStep);
                            void copyTextToClipboard(txt).then(() => toast.success(t("storage.copiedToast")));
                          }}
                        >
                          <Copy className="size-3" />
                          <span>{t("storage.copyDraft")}</span>
                        </Button>
                      </div>
                    </div>
                  )}

                  {/* Large book stripped from long-term cache notice */}
                  {strippedSourcesNotice && (
                    <div className="flex items-center justify-between gap-2 rounded-lg bg-muted/60 px-3 py-2 text-xs text-muted-foreground">
                      <span>{t("storage.strippedLargeSources")}</span>
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-xs"
                        onClick={() => setStrippedSourcesNotice(false)}
                      >
                        <X className="size-3.5" />
                      </Button>
                    </div>
                  )}

                  {/* Peer-tab edit / isolated copies notice */}
                  {(peerChangedBanner || isolatedCopies.length > 0) && !forgeUnsupported && (
                    <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-muted/60 px-3 py-2 text-xs">
                      <span className="text-foreground">
                        {peerChangedBanner
                          ? t("storage.peerChanged")
                          : t("storage.isolatedCopies", { count: isolatedCopies.length })}
                      </span>
                      <Button
                        type="button"
                        variant="ghost"
                        size="xs"
                        className="text-primary"
                        onClick={() => {
                          setLocalCopiesList(listForgeLocalCopies({ includeIsolated: true }));
                          openRightPane("localCopies");
                        }}
                      >
                        {t("storage.inspectCopies")}
                      </Button>
                    </div>
                  )}

                  {/* Instance changed or Restore generation read-only guard */}
                  {(instanceChanged || restoreGenMismatch) && !forgeUnsupported && (
                    <div role="alert" className="space-y-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3.5 py-2.5 text-xs">
                      <div className="font-semibold text-foreground">
                        {instanceChanged ? t("run.instanceChangedTitle") : t("run.restoreGenTitle")}
                      </div>
                      <p className="leading-relaxed text-muted-foreground">
                        {instanceChanged ? t("run.instanceChangedDesc") : t("run.restoreGenDesc")}
                      </p>
                      <div className="flex flex-wrap gap-2">
                        {hasMeaningfulForgeDraft(draft) && (
                          <Button
                            type="button"
                            size="xs"
                            variant="outline"
                            disabled={commandBusy}
                            onClick={() => void handleSaveDraftAsNewAfterRestoreGen()}
                          >
                            {t("run.saveDraftAsNew")}
                          </Button>
                        )}
                        <Button
                          type="button"
                          size="xs"
                          variant="outline"
                          disabled={commandBusy}
                          onClick={() => void handleReloadAfterRestoreGen()}
                        >
                          <RefreshCw className="size-3" />
                          <span>{t("run.reloadSession")}</span>
                        </Button>
                      </div>
                    </div>
                  )}

                  {/* Lost operation receipt recovery */}
                  {lostOperation && !forgeUnsupported && (
                    <div role="alert" className="space-y-2 rounded-lg bg-muted px-3.5 py-2.5 text-xs">
                      <div className="flex items-start gap-2">
                        <AlertTriangle className="mt-0.5 size-4 shrink-0 text-destructive" />
                        <div className="min-w-0 flex-1 space-y-0.5">
                          <div className="font-semibold text-foreground">{t("run.opLostTitle")}</div>
                          <p className="leading-relaxed text-muted-foreground">{t("run.opLostDesc")}</p>
                        </div>
                      </div>
                      <div className="flex flex-wrap gap-2">
                        <Button
                          type="button"
                          size="xs"
                          variant="outline"
                          disabled={commandBusy}
                          onClick={() => void handleCheckLostOperation()}
                        >
                          <RefreshCw className="size-3" />
                          <span>{t("run.opCheck")}</span>
                        </Button>
                        <Button
                          type="button"
                          size="xs"
                          variant="ghost"
                          onClick={() =>
                            persistAndSetLostOp(lostOperation.method, lostOperation.sessionId, null)
                          }
                        >
                          {t("run.opDismiss")}
                        </Button>
                      </div>
                    </div>
                  )}

                  {/* Cross-device conflict inline trigger -> opens right pane */}
                  {conflict && rightPane !== "conflict" && (
                    <div role="alert" className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs">
                      <span className="font-medium text-destructive">{t("conflict.title")}</span>
                      <Button
                        type="button"
                        size="xs"
                        variant="outline"
                        onClick={() => openRightPane("conflict")}
                      >
                        {t("errorCards.conflict.action")}
                      </Button>
                    </div>
                  )}

                  {/* Freshness stale banner */}
                  {freshness && !freshness.fresh && (
                    <div role="status" className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-muted px-3 py-2 text-xs">
                      <span className="text-foreground">
                        {t(`freshness.${freshness.reason ?? "generic"}`, {
                          defaultValue: t("freshness.generic"),
                        })}
                      </span>
                      <Button
                        type="button"
                        size="xs"
                        variant="outline"
                        disabled={busy}
                        onClick={() =>
                          void executeCommand("runs", {
                            action: method === "temper" ? "diagnose" : "analyze_blend",
                            stepId: method === "temper" ? analysisStepForFreshness?.parentId : undefined,
                          })
                        }
                      >
                        {t("freshness.reanalyze")}
                      </Button>
                    </div>
                  )}

                  {/* New result arrived while user was editing */}
                  {newResultNoticeStepId && (
                    <div role="status" className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-primary/10 px-3 py-2 text-xs">
                      <span className="font-medium text-primary">{t("bar.newResultReady")}</span>
                      <div className="flex items-center gap-1.5">
                        <Button
                          type="button"
                          size="xs"
                          variant="outline"
                          onClick={() => {
                            const sid = newResultNoticeStepId;
                            setNewResultNoticeStepId(null);
                            setEditingInputOverride(false);
                            updateWork(null, (w) => ({ ...w, selectedStepId: sid }));
                            requestAnimationFrame(() =>
                              scrollRef.current?.scrollTo({ top: 0, behavior: "smooth" }),
                            );
                          }}
                        >
                          {t("bar.viewNewResult")}
                        </Button>
                        <Button
                          type="button"
                          size="xs"
                          variant="ghost"
                          onClick={() => setNewResultNoticeStepId(null)}
                        >
                          {t("bar.keepEditing")}
                        </Button>
                      </div>
                    </div>
                  )}

                  {/* Session load error */}
                  {Boolean(sessionError) &&
                    renderInlineErrorCard(
                      "session-error",
                      resolveForgeErrorPresentation(sessionError, t, { dictionary }),
                      () => handleErrorAction("reload"),
                    )}

                  {/* Latest run attention (failed / unconfirmed / stopped / partial) */}
                  {latestRunState?.needsAttention && !isRunning && (
                    <div className="space-y-2">
                      {latestRunState.firstErrorStep && (() => {
                        const firstErr = latestRunState.firstErrorStep;
                        const errCodeForCard =
                          firstErr.errorCode ??
                          (firstErr.status === "unconfirmed"
                            ? "unconfirmed_result"
                            : firstErr.status === "stopped"
                              ? "stopped_by_user"
                              : "forge_error");
                        const pres = resolveForgeErrorPresentation(errCodeForCard, t, {
                          dictionary,
                          httpStatus: firstErr.errorHttpStatus,
                          canRetryNonStream: latestRunState.canRetryNonStream,
                        });
                        // Pass explicit single step when retrying partial/unconfirmed or a single failed/stopped step;
                        // when multiple failed/stopped steps exist, let handleErrorAction batch-retry all matching latest attempts.
                        const explicitErrorStep =
                          firstErr.status === "partial" ||
                          firstErr.status === "unconfirmed" ||
                          latestRunState.retryableFailed.length <= 1
                            ? firstErr
                            : null;
                        return renderInlineErrorCard(
                          `run-${firstErr.id}`,
                          pres,
                          () => handleErrorAction(pres.action, explicitErrorStep),
                          <>
                            {latestRunState.unconfirmed.length > 0 && (
                              <Button
                                type="button"
                                size="xs"
                                variant="outline"
                                onClick={() => {
                                  setUnconfirmedSelected(new Set());
                                  setUnconfirmedNonStream(false);
                                  openRightPane("unconfirmed");
                                }}
                              >
                                {t("run.confirmUnconfirmed", {
                                  count: latestRunState.unconfirmed.length,
                                })}
                              </Button>
                            )}
                            {latestRunState.retryableFailed.length > 0 && (
                              <Button
                                type="button"
                                size="xs"
                                variant="outline"
                                disabled={commandBusy || restoreGenMismatch || instanceChanged}
                                onClick={() =>
                                  void executeCommand(
                                    "retry",
                                    {
                                      stepIds: latestRunState.retryableFailed.map((s) => s.id),
                                      nonStream: false,
                                    },
                                    { explicitRunId: latestRunState.runId },
                                  )
                                }
                              >
                                {t("run.retryFailed")}
                              </Button>
                            )}
                            {latestRunState.partialRetryable.length > 0 && (
                              <Button
                                type="button"
                                size="xs"
                                variant="ghost"
                                disabled={commandBusy || restoreGenMismatch || instanceChanged}
                                onClick={() =>
                                  void executeCommand(
                                    "retry",
                                    {
                                      stepIds: latestRunState.partialRetryable.map((s) => s.id),
                                      nonStream: false,
                                    },
                                    { explicitRunId: latestRunState.runId },
                                  )
                                }
                              >
                                {isZh
                                  ? `补做不完整部分（${latestRunState.partialRetryable.length}）`
                                  : `Complete partial (${latestRunState.partialRetryable.length})`}
                              </Button>
                            )}
                          </>,
                        );
                      })()}
                    </div>
                  )}

                  {reconnecting && (
                    <div className="flex items-center gap-1.5 text-xs text-muted-foreground" role="status">
                      <Loader2 className="size-3 animate-spin" />
                      <span>{t("session.reconnecting")}</span>
                    </div>
                  )}

                  {/* Content Workbench */}
                  {!contextReady && !forgeUnsupported && !instanceChanged && !restoreGenMismatch ? (
                    <Button variant="outline" onClick={() => void clientContextQuery.refetch()} disabled={clientContextQuery.isFetching}>
                      {clientContextQuery.isError ? t("errors.generic") : t("history.loadingContent")}
                      <RefreshCw className="size-4" />
                    </Button>
                  ) : sessionLoading && !serverSession ? (
                    <div className="flex items-center gap-2 py-12 text-sm text-muted-foreground" role="status">
                      <Loader2 className="size-4 animate-spin" />
                      <span>{t("history.loadingContent")}</span>
                    </div>
                  ) : (
                    <ForgeWorkbench
                      method={method}
                      draft={draft}
                      onChange={handleDraftChange}
                      styles={styles}
                      steps={steps}
                      busy={busy}
                      onCommand={handleWorkbenchCommand}
                      onExtract={renderExtractSource ? () => setSegment("source") : onOpenExtract}
                      onFreeBlend={renderBlendRatio ? () => setSegment("ratio") : onOpenFreeBlend}
                      onTrial={(styleId) => onOpenStyle(styleId, "trial")}
                      zh={isZh}
                      ui={workBindings}
                    />
                  )}
                </>
                )}
              </div>
            </div>
          )}

          {/* 4. Fixed Bottom Action Bar (hidden only when embedded Extract/Source or Blend/Ratio renders its own bar) */}
          {!isEmbeddedMode && renderBottomBar()}

          {/* Narrow / Medium adjustable bottom split inspector */}
          {rightPane !== null && !canSideBySideInspector && (
            <aside
              ref={rightPaneRef}
              role="region"
              aria-label={rightPaneTitle}
              className={cn(
                "flex shrink-0 flex-col border-t border-border bg-background shadow-lg transition-[height] duration-150",
                narrowPaneTall ? "h-[68%]" : "h-[46%]",
              )}
            >
              <div className="flex shrink-0 items-center justify-between gap-2 border-b px-3 py-2">
                <button
                  type="button"
                  onClick={() => setNarrowPaneTall((v) => !v)}
                  className="flex min-w-0 flex-1 items-center gap-1.5 text-left text-sm font-semibold text-foreground"
                >
                  {narrowPaneTall ? (
                    <ChevronDown className="size-4 text-muted-foreground" />
                  ) : (
                    <ChevronRight className="size-4 text-muted-foreground" />
                  )}
                  <span className="truncate">{rightPaneTitle}</span>
                </button>
                <Button
                  type="button"
                  variant="ghost"
                  size="icon-sm"
                  className={TOUCH_ICON_CLASS}
                  aria-label={t("rightPane.close")}
                  onClick={closeRightPane}
                >
                  <X className="size-4" />
                </Button>
              </div>
              <div className="min-h-0 flex-1 overflow-y-auto px-3 py-3">{renderRightPaneBody()}</div>
            </aside>
          )}
        </section>

        {/* Wide Right Inspector Column */}
        {isWide && canSideBySideInspector && rightPane !== null && (
          <aside
            ref={rightPaneRef}
            role="region"
            aria-label={rightPaneTitle}
            className="flex min-h-0 flex-col border-l border-border/70 bg-background"
          >
            <div className="flex shrink-0 items-center justify-between gap-2 border-b px-3.5 py-2.5">
              <span className="truncate text-sm font-semibold text-foreground">{rightPaneTitle}</span>
              <Button
                type="button"
                variant="ghost"
                size="xs"
                className="text-muted-foreground"
                onClick={closeRightPane}
              >
                <span>{t("rightPane.close")}</span>
                <X className="ml-0.5 size-3.5" />
              </Button>
            </div>
            <div className="min-h-0 flex-1 overflow-y-auto px-3.5 py-3">{renderRightPaneBody()}</div>
          </aside>
        )}
      </div>
    </div>
  );
}

function DraftConflictCard({
  heading,
  draft,
  t,
}: {
  heading: string;
  draft: ForgeDraft;
  t: (key: string, opts?: Record<string, unknown>) => string;
}) {
  const rows: Array<[string, string]> = [
    [t("conflict.fieldTitle"), draft.title.trim() || t("conflict.emptyValue")],
    [t("conflict.fieldIntent"), draft.intent.trim() || t("conflict.emptyValue")],
    [t("conflict.fieldDirection"), draft.direction.trim() || t("conflict.emptyValue")],
    [t("conflict.fieldKeep"), draft.keep.trim() || t("conflict.emptyValue")],
    [t("conflict.fieldFeedback"), draft.feedback.trim() || t("conflict.emptyValue")],
    [t("conflict.fieldSources"), String(draft.sources.length)],
    [t("conflict.fieldChoices"), String(draft.choices.length)],
    [t("conflict.fieldMarks"), String(draft.marks.length)],
    [t("conflict.fieldTasks"), String(draft.tasks.length)],
  ];

  return (
    <div className="space-y-1.5 rounded-lg border bg-card p-2.5">
      <div className="font-semibold text-foreground">{heading}</div>
      <dl className="space-y-1">
        {rows.map(([label, value]) => (
          <div key={label} className="grid grid-cols-[68px_minmax(0,1fr)] gap-2">
            <dt className="text-muted-foreground">{label}</dt>
            <dd className="line-clamp-3 whitespace-pre-wrap break-words select-text text-foreground">
              {value}
            </dd>
          </div>
        ))}
      </dl>
    </div>
  );
}
