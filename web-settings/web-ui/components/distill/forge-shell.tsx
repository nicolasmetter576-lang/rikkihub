import * as React from "react";
import { Link } from "react-router";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ArrowLeft,
  ArrowUp,
  BookOpen,
  ChevronDown,
  ChevronRight,
  Clock,
  Cpu,
  Eye,
  Flame,
  History,
  LayoutGrid,
  Loader2,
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
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { cn } from "~/lib/utils";
import { WEB_SESSION_CHANGED_EVENT } from "~/services/api";
import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import { SettingsSegmented } from "@overlay/components/settings/settings-ui";
import { createDistillOperationId } from "@overlay/lib/distill";
import {
  buildTrialModelSelection,
  describeTrialModel,
  isTrialSelectionSiwc,
  trialModelSelectionToChoice,
} from "@overlay/lib/distill-trial";
import type {
  DistillConfig,
  DistillMergeTargetContext,
  DistillStyleSummary,
  DistillWorkspaceTab,
} from "@overlay/lib/distill-types";
import {
  acceptMonotonicForgeSession,
  createEmptyForgeDraft,
  FORGE_QUERY_KEYS,
  forgeApi,
  formatForgeError,
  formatForgeErrorCode,
  hasMeaningfulForgeDraft,
  isForgeMethod,
  isForgeRestoreGenerationError,
  isForgeRevisionConflictError,
  isForgeSessionNotFoundError,
  isForgeSessionRunning,
  isForgeStepActive,
  isForgeStepRetryable,
  isForgeUnconfirmedError,
  isForgeUnsupportedError,
  isNetworkTransportError,
  isStepContentLoaded,
  mergeForgeStepsMonotonic,
  readGridCollapsed,
  readLocalForgeDraft,
  readLocalForgeLostOp,
  writeGridCollapsed,
  writeLastDistillSurface,
  writeLocalForgeDraft,
  writeLocalForgeLostOp,
  type ForgeCommand,
  type ForgeDraft,
  type ForgeMethod,
  type ForgePreview,
  type ForgeReceipt,
  type ForgeSession,
  type ForgeStep,
  type ForgeSummary,
  type PersistedForgeDraftOp,
  type PersistedForgeLostOp,
} from "@overlay/lib/distill-session";
import { DistillForgeGrid, forgeMethodName } from "@overlay/routes/DistillForgeGrid";
import { ForgeWorkbench } from "./forge-workbench";

const POLL_BASE_MS = 1_500;
const POLL_MAX_BACKOFF_MS = 8_000;
const DRAFT_AUTOSAVE_MS = 650;

type StreamChoice = "follow" | "on" | "off";

interface ConflictState {
  localDraft: ForgeDraft;
  baseRevision: number;
  remoteSession: ForgeSession;
}

interface PreviewModalState {
  preview: ForgePreview;
  sourceCmd: Partial<ForgeCommand>;
}

interface FlushResult {
  ok: boolean;
  sessionId: string | null;
  revision: number;
  restoreGeneration: string | null;
  reason?: "empty" | "conflict" | "restore_generation" | "error";
}

function isDocumentVisible(): boolean {
  return typeof document === "undefined" || document.visibilityState === "visible";
}

function isBrowserOnline(): boolean {
  return typeof navigator === "undefined" || navigator.onLine !== false;
}

function formatShortTime(ts: number, isZh: boolean): string {
  if (!ts) return "";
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

  if (draft.resultId) {
    maybeAdd(steps.find((s) => s.id === draft.resultId));
  }
  if (draft.analysisId) {
    maybeAdd(steps.find((s) => s.id === draft.analysisId));
  }
  if (selectedStepId) {
    maybeAdd(steps.find((s) => s.id === selectedStepId));
  }

  // Heart needs all explore rounds loaded for cross-round selection.
  if (method === "heart") {
    for (const step of steps) {
      if (step.kind === "explore" || step.kind === "compose" || step.kind === "edit" || step.kind === "apply") {
        maybeAdd(step);
      }
    }
  }

  // Always hydrate the latest 2 runs' completed/partial/failed steps (capped at 16 steps).
  const recentRunIds: string[] = [];
  for (let i = steps.length - 1; i >= 0 && recentRunIds.length < 2; i -= 1) {
    const rid = steps[i].runId;
    if (rid && !recentRunIds.includes(rid)) {
      recentRunIds.push(rid);
    }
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
  onRefreshStyles: () => Promise<void>;
  onUnsupported?: () => void;
}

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
  onRefreshStyles,
  onUnsupported,
}: ForgeShellProps) {
  const { t, i18n } = useTranslation("distillForge");
  const isZh = (i18n.resolvedLanguage ?? i18n.language ?? "").toLowerCase().startsWith("zh");
  const settings = useSettingsStore((state) => state.settings);
  const settingsStatus = useSettingsStore((state) => state.settingsStatus);
  const queryClient = useQueryClient();
  const isWide = useMediaQuery("(min-width: 651px)");

  const topRef = React.useRef<HTMLDivElement>(null);
  const scrollRef = React.useRef<HTMLDivElement>(null);
  const [showBackToGrid, setShowBackToGrid] = React.useState(false);
  const [gridCollapsed, setGridCollapsed] = React.useState<boolean>(() => readGridCollapsed());
  const [showTrash, setShowTrash] = React.useState(false);
  const [modelsOpen, setModelsOpen] = React.useState(false);
  const [historyOpen, setHistoryOpen] = React.useState(false);
  const [expandedStepIds, setExpandedStepIds] = React.useState<Set<string>>(() => new Set());
  const [loadingStepIds, setLoadingStepIds] = React.useState<Set<string>>(() => new Set());

  const [extraSessions, setExtraSessions] = React.useState<ForgeSummary[]>([]);
  const [nextCursor, setNextCursor] = React.useState<string | null>(null);
  const [loadingMore, setLoadingMore] = React.useState(false);

  // Server session snapshot & hydrated steps
  const [serverSession, setServerSession] = React.useState<ForgeSession | null>(null);
  const [sessionLoading, setSessionLoading] = React.useState(false);
  const [sessionError, setSessionError] = React.useState<unknown>(null);
  const [reconnecting, setReconnecting] = React.useState(false);
  const [restoreGenMismatch, setRestoreGenMismatch] = React.useState(false);
  const [forgeUnsupported, setForgeUnsupported] = React.useState(false);

  // Read initial persisted draft & lost operation once on mount (preserving "" restoreGeneration).
  const initialLocalDraftRef = React.useRef<ReturnType<typeof readLocalForgeDraft> | undefined>(
    undefined,
  );
  if (initialLocalDraftRef.current === undefined) {
    initialLocalDraftRef.current = readLocalForgeDraft(method, sessionId);
  }
  const initialLostOpRef = React.useRef<PersistedForgeLostOp | null | undefined>(undefined);
  if (initialLostOpRef.current === undefined) {
    initialLostOpRef.current = readLocalForgeLostOp(method, sessionId);
  }

  // Local editable draft + dirty/save tracking
  const [draft, setDraft] = React.useState<ForgeDraft>(
    () => initialLocalDraftRef.current?.draft ?? createEmptyForgeDraft(),
  );
  const [isDirty, setIsDirty] = React.useState<boolean>(() =>
    Boolean(initialLocalDraftRef.current),
  );
  const [draftSaveState, setDraftSaveState] = React.useState<"idle" | "dirty" | "saving" | "error">(
    () => (initialLocalDraftRef.current ? "dirty" : "idle"),
  );
  const [draftSaveError, setDraftSaveError] = React.useState<unknown>(null);
  const [conflict, setConflict] = React.useState<ConflictState | null>(null);

  // Command / preview / unconfirmed / lost-operation states
  const [commandBusy, setCommandBusy] = React.useState(false);
  const [previewLoading, setPreviewLoading] = React.useState(false);
  const [previewModal, setPreviewModal] = React.useState<PreviewModalState | null>(null);
  const [lostOperation, setLostOperation] = React.useState<PersistedForgeLostOp | null>(
    () => initialLostOpRef.current ?? null,
  );
  const [unconfirmedModalOpen, setUnconfirmedModalOpen] = React.useState(false);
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
  const isDirtyRef = React.useRef(isDirty);
  isDirtyRef.current = isDirty;
  const draftBaseRevisionRef = React.useRef<number>(
    initialLocalDraftRef.current?.baseRevision ?? 0,
  );
  const draftUpdatedAtRef = React.useRef<number>(initialLocalDraftRef.current?.updatedAt ?? 0);
  const pendingDraftOpRef = React.useRef<PersistedForgeDraftOp | null>(
    initialLocalDraftRef.current?.pendingOp ?? null,
  );
  const conflictRef = React.useRef<ConflictState | null>(conflict);
  conflictRef.current = conflict;
  const lostOperationRef = React.useRef<PersistedForgeLostOp | null>(lostOperation);
  lostOperationRef.current = lostOperation;
  const restoreGenMismatchRef = React.useRef(restoreGenMismatch);
  restoreGenMismatchRef.current = restoreGenMismatch;
  const forgeUnsupportedRef = React.useRef(forgeUnsupported);
  forgeUnsupportedRef.current = forgeUnsupported;
  const draftVersionRef = React.useRef(0);
  const autosaveTimerRef = React.useRef<ReturnType<typeof setTimeout> | null>(null);
  const flushInFlightRef = React.useRef<{ key: string; promise: Promise<FlushResult> } | null>(null);
  const inFlightHydrationsRef = React.useRef<Set<string>>(new Set());
  const promotedSessionRef = React.useRef<{ method: ForgeMethod; sessionId: string } | null>(null);
  const commandBusyCountRef = React.useRef(0);

  // Strict restoreGeneration tracking:
  // null = unknown (not yet observed), "" = valid initial install generation, non-empty = post-restore UUID.
  const boundRestoreGenRef = React.useRef<string | null>(
    initialLocalDraftRef.current?.restoreGeneration ??
      initialLostOpRef.current?.cmd.restoreGeneration ??
      null,
  );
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
    if (mountedRef.current) {
      setRestoreGenMismatch(true);
    }
  }, [clearAutosaveTimer]);

  const markForgeUnsupported = React.useCallback(() => {
    clearAutosaveTimer();
    forgeUnsupportedRef.current = true;
    if (mountedRef.current) {
      setForgeUnsupported(true);
    }
    onUnsupportedRef.current?.();
  }, [clearAutosaveTimer]);

  /**
   * Observes a server-reported restoreGeneration ("" is valid!).
   * Binds once when unknown (null), never silently overwrites on mismatch.
   */
  const observeServerRestoreGeneration = React.useCallback(
    (incomingGen: string): boolean => {
      latestServerRestoreGenRef.current = incomingGen;
      if (boundRestoreGenRef.current === null) {
        boundRestoreGenRef.current = incomingGen;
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

  const persistAndSetLostOp = React.useCallback(
    (targetMethod: ForgeMethod, targetSessionId: string | null, next: PersistedForgeLostOp | null) => {
      writeLocalForgeLostOp(targetMethod, targetSessionId, next ?? undefined);
      if (
        mountedRef.current &&
        methodRef.current === targetMethod &&
        sessionIdRef.current === targetSessionId
      ) {
        lostOperationRef.current = next;
        setLostOperation(next);
      }
    },
    [],
  );

  const libraryQuery = useQuery({
    queryKey: FORGE_QUERY_KEYS.library(method, false),
    queryFn: ({ signal }) => forgeApi.library({ method, deleted: false }, { signal }),
    enabled: !forgeUnsupported,
    retry: false,
  });

  const trashQuery = useQuery({
    queryKey: FORGE_QUERY_KEYS.library(method, true),
    queryFn: ({ signal }) => forgeApi.library({ method, deleted: true }, { signal }),
    enabled: showTrash && !forgeUnsupported,
    retry: false,
  });

  React.useEffect(() => {
    if (libraryQuery.error && isForgeUnsupportedError(libraryQuery.error)) {
      markForgeUnsupported();
    }
  }, [libraryQuery.error, markForgeUnsupported]);

  // Persist last visited surface locally ONLY once Forge endpoints are confirmed supported.
  React.useEffect(() => {
    if (!forgeUnsupported && (libraryQuery.isSuccess || serverSession !== null)) {
      writeLastDistillSurface({ view: "forge", method, sessionId });
    }
  }, [forgeUnsupported, libraryQuery.isSuccess, method, serverSession, sessionId]);

  React.useEffect(() => {
    if (libraryQuery.data) {
      observeServerRestoreGeneration(libraryQuery.data.restoreGeneration);
    }
    setExtraSessions([]);
    setNextCursor(libraryQuery.data?.nextCursor ?? null);
  }, [libraryQuery.data, observeServerRestoreGeneration]);

  React.useEffect(() => {
    if (trashQuery.data) {
      observeServerRestoreGeneration(trashQuery.data.restoreGeneration);
    }
  }, [observeServerRestoreGeneration, trashQuery.data]);

  const sessions = React.useMemo(() => {
    const base = libraryQuery.data?.sessions ?? [];
    if (extraSessions.length === 0) return base;
    const seen = new Set(base.map((item) => item.id));
    return [...base, ...extraSessions.filter((item) => !seen.has(item.id))];
  }, [extraSessions, libraryQuery.data?.sessions]);

  const trashSessions = trashQuery.data?.sessions ?? [];

  // Apply server snapshot without overwriting uncommitted local draft or violating generation lock.
  const applyServerSession = React.useCallback(
    (
      incoming: ForgeSession,
      options?: { forceDraft?: boolean; allowNewGeneration?: boolean },
    ): boolean => {
      if (options?.allowNewGeneration) {
        latestServerRestoreGenRef.current = incoming.restoreGeneration;
        boundRestoreGenRef.current = incoming.restoreGeneration;
        restoreGenMismatchRef.current = false;
        setRestoreGenMismatch(false);
      } else if (!observeServerRestoreGeneration(incoming.restoreGeneration)) {
        return false;
      }

      const prev = serverSessionRef.current;
      const merged = acceptMonotonicForgeSession(prev, incoming);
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
    [observeServerRestoreGeneration, queryClient],
  );

  // Load session when `(method, sessionId)` changes; cleanly reset old subscriptions/state.
  React.useEffect(() => {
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
        .catch(() => {
          // Non-fatal: create receipt already updated local revision.
        });
      return () => {
        cancelled = true;
        controller.abort();
      };
    }

    clearAutosaveTimer();
    inFlightHydrationsRef.current.clear();
    setLoadingStepIds(new Set());
    setExpandedStepIds(new Set());
    conflictRef.current = null;
    setConflict(null);
    setSessionError(null);
    setPreviewModal(null);
    setUnconfirmedModalOpen(false);

    const localBackup = readLocalForgeDraft(method, sessionId);
    const savedLostOp = readLocalForgeLostOp(method, sessionId);
    lostOperationRef.current = savedLostOp;
    setLostOperation(savedLostOp);

    // Strictly bind to any persisted draft or lost operation's generation ("" is valid!).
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
      isDirtyRef.current = Boolean(localBackup);
      setIsDirty(Boolean(localBackup));
      setDraftSaveState(localBackup ? "dirty" : "idle");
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

    if (localBackup) {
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
          onSessionChange({
            method: fetched.summary.method,
            sessionId: fetched.summary.id,
            stepId: stepIdRef.current,
            replace: true,
          });
        }

        if (localBackup && fetched.summary.revision > localBackup.baseRevision) {
          applyServerSession(fetched, { forceDraft: false });
          const nextConflict: ConflictState = {
            localDraft: localBackup.draft,
            baseRevision: localBackup.baseRevision,
            remoteSession: fetched,
          };
          conflictRef.current = nextConflict;
          setConflict(nextConflict);
        } else {
          applyServerSession(fetched, { forceDraft: !localBackup });
        }
      })
      .catch(async (err) => {
        if (cancelled || controller.signal.aborted || sessionIdRef.current !== sessionId) return;
        setSessionLoading(false);
        if (isForgeUnsupportedError(err)) {
          markForgeUnsupported();
          return;
        }
        if (isForgeSessionNotFoundError(err)) {
          const lib = await forgeApi
            .library({ method: methodRef.current, deleted: false })
            .catch(() => null);
          if (cancelled || sessionIdRef.current !== sessionId) return;
          if (lib && !observeServerRestoreGeneration(lib.restoreGeneration)) {
            // Backup restore removed this session; preserve local draft and surface mismatch banner.
            return;
          }
          writeLocalForgeLostOp(method, sessionId, undefined);
          if (localBackup) {
            writeLocalForgeDraft(method, sessionId, undefined);
            writeLocalForgeDraft(method, null, {
              draft: localBackup.draft,
              baseRevision: 0,
              updatedAt: localBackup.updatedAt,
              restoreGeneration: boundRestoreGenRef.current,
              pendingOp: null,
            });
          } else {
            writeLocalForgeDraft(method, sessionId, undefined);
          }
          toast.error(t("session.notFound"));
          onSessionChange({ sessionId: null, stepId: null, replace: true });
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
    markRestoreGenMismatch,
    method,
    observeServerRestoreGeneration,
    onSessionChange,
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
      try {
        const fetched = await forgeApi.get(id);
        if (!mountedRef.current || sessionIdRef.current !== id) return fetched;
        setSessionError(null);
        applyServerSession(fetched, options);
        return fetched;
      } catch (err) {
        if (mountedRef.current && sessionIdRef.current === id) {
          if (isForgeUnsupportedError(err)) {
            markForgeUnsupported();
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
    [applyServerSession, markForgeUnsupported, observeServerRestoreGeneration],
  );

  // Hydrate full step payloads on demand (with UTF-16 pagination)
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
      } catch {
        // Non-fatal: user can click "Load text" again on that step.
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
    [queryClient],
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

  // Incremental step polling ONLY while visible, online, supported, same generation, and active.
  React.useEffect(() => {
    if (!sessionId || !isRunning || restoreGenMismatch || forgeUnsupported) return;

    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | null = null;
    let controller: AbortController | null = null;
    let failures = 0;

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
        const delta = await forgeApi.steps(sessionId, maxSeq, { signal: nextController.signal });
        if (
          cancelled ||
          nextController.signal.aborted ||
          restoreGenMismatchRef.current ||
          sessionIdRef.current !== sessionId
        ) {
          return;
        }
        failures = 0;
        setReconnecting(false);

        if (delta.length > 0) {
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

            // Re-fetch full session index when any unit settles so activeRunId & draft.resultId update.
            const hasSettled = delta.some((s) => !isForgeStepActive(s.status));
            if (hasSettled) {
              const refreshed = await refreshSession(sessionId);
              void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
              if (
                restoreGenMismatchRef.current ||
                (refreshed && !isForgeSessionRunning(refreshed, refreshed.steps))
              ) {
                return;
              }
            }
          }
        } else {
          // Periodic lightweight check on session summary in case activeRunId cleared without new step rows.
          const refreshed = await refreshSession(sessionId);
          if (
            restoreGenMismatchRef.current ||
            (refreshed && !isForgeSessionRunning(refreshed, refreshed.steps))
          ) {
            void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
            return;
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
      if (cancelled || restoreGenMismatchRef.current || forgeUnsupportedRef.current) return;
      if (!isDocumentVisible() || !isBrowserOnline()) return;
      if (timer === null) {
        void pollOnce();
      }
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
  }, [forgeUnsupported, isRunning, markRestoreGenMismatch, method, queryClient, refreshSession, restoreGenMismatch, sessionId]);

  // Read-only reconnect refresh on visibility restore, online, or SSE recovery.
  const triggerReadOnlyRefresh = React.useCallback(() => {
    if (forgeUnsupportedRef.current || !isDocumentVisible() || !isBrowserOnline()) return;
    setReconnecting(true);
    void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(methodRef.current, false) });
    const id = sessionIdRef.current;
    if (id) {
      void refreshSession(id).finally(() => {
        if (mountedRef.current) setReconnecting(false);
      });
    } else {
      setReconnecting(false);
    }
  }, [queryClient, refreshSession]);

  React.useEffect(() => {
    let wasHidden = !isDocumentVisible();
    const onVis = () => {
      const visible = isDocumentVisible();
      if (!visible) {
        wasHidden = true;
        return;
      }
      if (wasHidden) {
        wasHidden = false;
        triggerReadOnlyRefresh();
      }
    };
    const onWake = () => triggerReadOnlyRefresh();
    const onWebSessionChanged = () => {
      clearAutosaveTimer();
      forgeUnsupportedRef.current = false;
      setForgeUnsupported(false);
      boundRestoreGenRef.current = null;
      latestServerRestoreGenRef.current = null;
      restoreGenMismatchRef.current = false;
      setRestoreGenMismatch(false);
      lostOperationRef.current = null;
      setLostOperation(null);
      conflictRef.current = null;
      setConflict(null);
      pendingDraftOpRef.current = null;
      setPreviewModal(null);
      setUnconfirmedModalOpen(false);
      void queryClient.cancelQueries({ queryKey: FORGE_QUERY_KEYS.all });
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.all });
      triggerReadOnlyRefresh();
    };

    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", onVis);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", onWake);
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, onWebSessionChanged);
    }
    return () => {
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", onVis);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", onWake);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, onWebSessionChanged);
      }
    };
  }, [clearAutosaveTimer, queryClient, triggerReadOnlyRefresh]);

  const prevSettingsStatusRef = React.useRef(settingsStatus);
  React.useEffect(() => {
    const prev = prevSettingsStatusRef.current;
    prevSettingsStatusRef.current = settingsStatus;
    if (prev === "interrupted" && settingsStatus === "ready") {
      triggerReadOnlyRefresh();
    }
  }, [settingsStatus, triggerReadOnlyRefresh]);

  // Scroll listener for mobile "Back to 9-grid" button
  React.useEffect(() => {
    const el = scrollRef.current;
    if (!el || isWide) {
      setShowBackToGrid(false);
      return;
    }
    const onScroll = () => {
      setShowBackToGrid(el.scrollTop > 260);
    };
    el.addEventListener("scroll", onScroll, { passive: true });
    return () => el.removeEventListener("scroll", onScroll);
  }, [isWide]);

  // Flush uncommitted local draft atomically by `baseRevision` with strict restoreGeneration binding.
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
          !conflictRef.current &&
          afterKey === expectedAfterKey
        ) {
          return flushDraft(options);
        }
        return first;
      }

      const run = async (): Promise<FlushResult> => {
        const curSessionId = sessionIdRef.current;
        const curMethod = methodRef.current;
        const curDraft = draftRef.current;
        const curSession = serverSessionRef.current;
        let curRevision = curSession?.summary.revision ?? draftBaseRevisionRef.current;

        if (forgeUnsupportedRef.current) {
          return {
            ok: false,
            sessionId: curSessionId,
            revision: curRevision,
            restoreGeneration: boundRestoreGenRef.current,
            reason: "error",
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

        // Resolve bound restoreGeneration strictly ("" is valid, null = unknown).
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
            if (isDirtyRef.current && methodRef.current === curMethod && !sessionIdRef.current) {
              writeLocalForgeDraft(curMethod, null, {
                draft: draftRef.current,
                baseRevision: 0,
                updatedAt: draftUpdatedAtRef.current || Date.now(),
                restoreGeneration: curRestoreGen,
                pendingOp: pendingDraftOpRef.current,
              });
            }
          } catch (err) {
            if (isForgeUnsupportedError(err)) {
              markForgeUnsupported();
            }
            setDraftSaveState("error");
            setDraftSaveError(err);
            return {
              ok: false,
              sessionId: null,
              revision: 0,
              restoreGeneration: null,
              reason: "error",
            };
          }
        }

        if (curRestoreGen === null) {
          return {
            ok: false,
            sessionId: curSessionId,
            revision: curRevision,
            restoreGeneration: null,
            reason: "error",
          };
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
                      writeLocalForgeDraft(curMethod, targetId, undefined);
                      isDirtyRef.current = false;
                      setIsDirty(false);
                      setDraftSaveState("idle");
                    } else {
                      writeLocalForgeDraft(curMethod, targetId, {
                        draft: draftRef.current,
                        baseRevision: effectiveRev,
                        updatedAt: draftUpdatedAtRef.current,
                        restoreGeneration: curRestoreGen,
                        pendingOp: null,
                      });
                    }
                  }
                  void queryClient.invalidateQueries({
                    queryKey: FORGE_QUERY_KEYS.library(curMethod, false),
                  });
                  return {
                    ok: true,
                    sessionId: targetId,
                    revision: effectiveRev,
                    restoreGeneration: curRestoreGen,
                  };
                }
                writeLocalForgeDraft(curMethod, targetId, {
                  draft: draftToCommit,
                  baseRevision: effectiveRev,
                  updatedAt: snapshotUpdatedAt,
                  restoreGeneration: curRestoreGen,
                  pendingOp: null,
                });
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
                return {
                  ok: false,
                  sessionId: targetId,
                  revision: effectiveRev,
                  restoreGeneration: curRestoreGen,
                  reason: "restore_generation",
                };
              }
              setDraftSaveState("error");
              setDraftSaveError(probeErr);
              return {
                ok: false,
                sessionId: targetId,
                revision: effectiveRev,
                restoreGeneration: curRestoreGen,
                reason: "error",
              };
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
            if (mountedRef.current && sessionIdRef.current === targetId) {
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
                writeLocalForgeDraft(curMethod, targetId, undefined);
                isDirtyRef.current = false;
                setIsDirty(false);
                setDraftSaveState("idle");
              } else {
                writeLocalForgeDraft(curMethod, targetId, {
                  draft: draftRef.current,
                  baseRevision: receipt.revision,
                  updatedAt: draftUpdatedAtRef.current,
                  restoreGeneration: curRestoreGen,
                  pendingOp: null,
                });
                setDraftSaveState("dirty");
                if (!restoreGenMismatchRef.current && !conflictRef.current) {
                  autosaveTimerRef.current = setTimeout(() => {
                    autosaveTimerRef.current = null;
                    if (restoreGenMismatchRef.current || conflictRef.current) return;
                    void flushDraft({ allowCreateIfMeaningful: true });
                  }, DRAFT_AUTOSAVE_MS);
                }
              }
            } else {
              const stored = readLocalForgeDraft(curMethod, targetId);
              if (stored && stored.updatedAt === snapshotUpdatedAt) {
                writeLocalForgeDraft(curMethod, targetId, undefined);
              }
            }
            void queryClient.invalidateQueries({
              queryKey: FORGE_QUERY_KEYS.library(curMethod, false),
            });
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
            if (isForgeRestoreGenerationError(err)) {
              markRestoreGenMismatch();
              setDraftSaveState("error");
              setDraftSaveError(err);
              return {
                ok: false,
                sessionId: targetId,
                revision: effectiveRev,
                restoreGeneration: curRestoreGen,
                reason: "restore_generation",
              };
            }
            if (isNetworkTransportError(err)) {
              try {
                const recovered = await forgeApi.operation(opId, curRestoreGen);
                if (recovered) {
                  return finishDraftSuccess(recovered);
                }
              } catch (recoveryErr) {
                if (isForgeRestoreGenerationError(recoveryErr)) {
                  markRestoreGenMismatch();
                  setDraftSaveState("error");
                  setDraftSaveError(recoveryErr);
                  return {
                    ok: false,
                    sessionId: targetId,
                    revision: effectiveRev,
                    restoreGeneration: curRestoreGen,
                    reason: "restore_generation",
                  };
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
              writeLocalForgeDraft(curMethod, targetId, {
                draft: mountedRef.current && sessionIdRef.current === targetId ? draftRef.current : draftToCommit,
                baseRevision: effectiveRev,
                updatedAt:
                  mountedRef.current && sessionIdRef.current === targetId
                    ? draftUpdatedAtRef.current || snapshotUpdatedAt
                    : snapshotUpdatedAt,
                restoreGeneration: curRestoreGen,
                pendingOp: nextPending,
              });
              setDraftSaveState("error");
              setDraftSaveError(err);
              return {
                ok: false,
                sessionId: targetId,
                revision: effectiveRev,
                restoreGeneration: curRestoreGen,
                reason: "error",
              };
            }
            if (isForgeRevisionConflictError(err)) {
              const fresh = await forgeApi.get(targetId).catch(() => null);
              if (fresh && !observeServerRestoreGeneration(fresh.restoreGeneration)) {
                setDraftSaveState("error");
                setDraftSaveError(err);
                return {
                  ok: false,
                  sessionId: targetId,
                  revision: effectiveRev,
                  restoreGeneration: curRestoreGen,
                  reason: "restore_generation",
                };
              }
              if (fresh && mountedRef.current && sessionIdRef.current === targetId) {
                applyServerSession(fresh, { forceDraft: false });
                const nextConflict: ConflictState = {
                  localDraft: draftToCommit,
                  baseRevision: effectiveRev,
                  remoteSession: fresh,
                };
                conflictRef.current = nextConflict;
                setConflict(nextConflict);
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
            return {
              ok: false,
              sessionId: targetId,
              revision: effectiveRev,
              restoreGeneration: curRestoreGen,
              reason: "error",
            };
          }
        };

        if (!curSessionId) {
          const meaningful = hasMeaningfulForgeDraft(curDraft);
          if (!meaningful && !options?.forceCreate) {
            return {
              ok: false,
              sessionId: null,
              revision: 0,
              restoreGeneration: curRestoreGen,
              reason: "empty",
            };
          }
          if (!options?.allowCreateIfMeaningful && !options?.forceCreate) {
            return {
              ok: false,
              sessionId: null,
              revision: 0,
              restoreGeneration: curRestoreGen,
              reason: "empty",
            };
          }

          const snapshotVersion = draftVersionRef.current;
          const snapshotUpdatedAt = draftUpdatedAtRef.current || Date.now();

          const finishCreateSuccess = async (
            receipt: ForgeReceipt,
            createdDraftMatchesSnapshot: boolean,
          ): Promise<FlushResult> => {
            persistAndSetLostOp(curMethod, null, null);
            writeLocalForgeDraft(curMethod, null, undefined);
            const stillOnNew =
              mountedRef.current && methodRef.current === curMethod && !sessionIdRef.current;
            const editedAfterSnapshot =
              !createdDraftMatchesSnapshot || (stillOnNew && draftVersionRef.current !== snapshotVersion);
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
                writeLocalForgeDraft(curMethod, receipt.sessionId, {
                  draft: draftRef.current,
                  baseRevision: receipt.revision,
                  updatedAt: draftUpdatedAtRef.current || Date.now(),
                  restoreGeneration: curRestoreGen,
                  pendingOp: null,
                });
                isDirtyRef.current = true;
                setIsDirty(true);
                setDraftSaveState("dirty");
                if (!restoreGenMismatchRef.current && !conflictRef.current) {
                  autosaveTimerRef.current = setTimeout(() => {
                    autosaveTimerRef.current = null;
                    if (restoreGenMismatchRef.current || conflictRef.current) return;
                    void flushDraft({ allowCreateIfMeaningful: true });
                  }, DRAFT_AUTOSAVE_MS);
                }
              }
              onSessionChange({ sessionId: receipt.sessionId, replace: true });
              void queryClient.invalidateQueries({
                queryKey: FORGE_QUERY_KEYS.library(curMethod, false),
              });
            }
            const refreshed = await forgeApi.get(receipt.sessionId).catch(() => null);
            if (refreshed && mountedRef.current && sessionIdRef.current === receipt.sessionId) {
              applyServerSession(refreshed, { forceDraft: !editedAfterSnapshot });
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

          // Deduplicate against a prior response-lost `create` before generating a new operationId.
          let reuseCreateOpId: string | null = null;
          const priorLostCreate = readLocalForgeLostOp(curMethod, null);
          if (priorLostCreate && priorLostCreate.verb === "create") {
            if (priorLostCreate.cmd.restoreGeneration !== curRestoreGen) {
              markRestoreGenMismatch();
              return {
                ok: false,
                sessionId: null,
                revision: 0,
                restoreGeneration: curRestoreGen,
                reason: "restore_generation",
              };
            }
            try {
              const recovered = await forgeApi.operation(
                priorLostCreate.cmd.operationId,
                priorLostCreate.cmd.restoreGeneration,
              );
              if (recovered) {
                const sameDraft =
                  JSON.stringify(curDraft) === JSON.stringify(priorLostCreate.cmd.draft ?? null);
                return finishCreateSuccess(recovered, sameDraft);
              }
              persistAndSetLostOp(curMethod, null, null);
              if (JSON.stringify(curDraft) === JSON.stringify(priorLostCreate.cmd.draft ?? null)) {
                reuseCreateOpId = priorLostCreate.cmd.operationId;
              }
            } catch (probeErr) {
              if (isForgeRestoreGenerationError(probeErr)) {
                markRestoreGenMismatch();
                setDraftSaveState("error");
                setDraftSaveError(probeErr);
                return {
                  ok: false,
                  sessionId: null,
                  revision: 0,
                  restoreGeneration: curRestoreGen,
                  reason: "restore_generation",
                };
              }
              setDraftSaveState("error");
              setDraftSaveError(probeErr);
              return {
                ok: false,
                sessionId: null,
                revision: 0,
                restoreGeneration: curRestoreGen,
                reason: "error",
              };
            }
          }

          setDraftSaveState("saving");
          setDraftSaveError(null);
          const opId = reuseCreateOpId ?? createDistillOperationId();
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
              return {
                ok: false,
                sessionId: null,
                revision: 0,
                restoreGeneration: curRestoreGen,
                reason: "error",
              };
            }
            if (isForgeRestoreGenerationError(err)) {
              markRestoreGenMismatch();
              setDraftSaveState("error");
              setDraftSaveError(err);
              return {
                ok: false,
                sessionId: null,
                revision: 0,
                restoreGeneration: curRestoreGen,
                reason: "restore_generation",
              };
            }
            if (isNetworkTransportError(err)) {
              try {
                const recovered = await forgeApi.operation(opId, curRestoreGen);
                if (recovered) {
                  return finishCreateSuccess(recovered, true);
                }
              } catch (recoveryErr) {
                if (isForgeRestoreGenerationError(recoveryErr)) {
                  markRestoreGenMismatch();
                  setDraftSaveState("error");
                  setDraftSaveError(recoveryErr);
                  return {
                    ok: false,
                    sessionId: null,
                    revision: 0,
                    restoreGeneration: curRestoreGen,
                    reason: "restore_generation",
                  };
                }
              }
              persistAndSetLostOp(curMethod, null, {
                sessionId: null,
                method: curMethod,
                verb: "create",
                cmd: createCmd,
                runId: null,
                createdAt: Date.now(),
              });
              setDraftSaveState("error");
              setDraftSaveError(err);
              return {
                ok: false,
                sessionId: null,
                revision: 0,
                restoreGeneration: curRestoreGen,
                reason: "error",
              };
            }
            setDraftSaveState("error");
            setDraftSaveError(err);
            return {
              ok: false,
              sessionId: null,
              revision: 0,
              restoreGeneration: curRestoreGen,
              reason: "error",
            };
          }
        }

        // Existing session: atomic draft commit by baseRevision
        return commitExistingDraft(
          curSessionId,
          curRevision,
          curDraft,
          draftVersionRef.current,
          draftUpdatedAtRef.current || Date.now(),
        );
      };

      const entry = { key: flushKey, promise: null as unknown as Promise<FlushResult> };
      entry.promise = run().finally(() => {
        if (flushInFlightRef.current === entry) {
          flushInFlightRef.current = null;
        }
      });
      flushInFlightRef.current = entry;
      return entry.promise;
    },
    [
      applyServerSession,
      clearAutosaveTimer,
      markForgeUnsupported,
      markRestoreGenMismatch,
      observeServerRestoreGeneration,
      onSessionChange,
      persistAndSetLostOp,
      queryClient,
    ],
  );

  // Local immediate draft edit handler (persists locally with bound generation + debounces server commit)
  const handleDraftChange = React.useCallback(
    (nextDraft: ForgeDraft) => {
      draftVersionRef.current += 1;
      const now = Date.now();
      draftUpdatedAtRef.current = now;
      draftRef.current = nextDraft;
      setDraft(nextDraft);
      isDirtyRef.current = true;
      setIsDirty(true);
      setDraftSaveState("dirty");
      setDraftSaveError(null);

      const curSessionId = sessionIdRef.current;
      const curRevision = serverSessionRef.current?.summary.revision ?? draftBaseRevisionRef.current;
      draftBaseRevisionRef.current = curRevision;
      writeLocalForgeDraft(methodRef.current, curSessionId, {
        draft: nextDraft,
        baseRevision: curRevision,
        updatedAt: now,
        restoreGeneration: boundRestoreGenRef.current,
        pendingOp: pendingDraftOpRef.current,
      });

      clearAutosaveTimer();
      if (restoreGenMismatchRef.current || conflictRef.current || forgeUnsupportedRef.current) {
        return;
      }
      autosaveTimerRef.current = setTimeout(() => {
        autosaveTimerRef.current = null;
        if (restoreGenMismatchRef.current || conflictRef.current || forgeUnsupportedRef.current) {
          return;
        }
        void flushDraft({ allowCreateIfMeaningful: true });
      }, DRAFT_AUTOSAVE_MS);
    },
    [clearAutosaveTimer, flushDraft],
  );

  // Persist uncommitted local edits before page unload without clobbering baseRevision/restoreGeneration.
  React.useEffect(() => {
    const onBeforeUnload = () => {
      if (isDirtyRef.current) {
        writeLocalForgeDraft(methodRef.current, sessionIdRef.current, {
          draft: draftRef.current,
          baseRevision: serverSessionRef.current?.summary.revision ?? draftBaseRevisionRef.current,
          updatedAt: draftUpdatedAtRef.current || Date.now(),
          restoreGeneration: boundRestoreGenRef.current,
          pendingOp: pendingDraftOpRef.current,
        });
      }
    };
    if (typeof window !== "undefined") {
      window.addEventListener("beforeunload", onBeforeUnload);
      return () => window.removeEventListener("beforeunload", onBeforeUnload);
    }
  }, []);

  // Reconcile a successful receipt from mutate / operation recovery
  const reconcileReceipt = React.useCallback(
    async (verb: string, cmd: ForgeCommand, receipt: ForgeReceipt) => {
      if (receipt.replayed) {
        toast.info(t("run.replayedNotice"));
      }
      const targetMethod = isForgeMethod(cmd.method) ? cmd.method : methodRef.current;
      void queryClient.invalidateQueries({
        queryKey: FORGE_QUERY_KEYS.library(targetMethod, false),
      });

      if (verb === "create" && receipt.sessionId) {
        writeLocalForgeDraft(targetMethod, null, undefined);
        if (mountedRef.current && methodRef.current === targetMethod && !sessionIdRef.current) {
          promotedSessionRef.current = { method: targetMethod, sessionId: receipt.sessionId };
          sessionIdRef.current = receipt.sessionId;
          draftBaseRevisionRef.current = receipt.revision;
          pendingDraftOpRef.current = null;
          isDirtyRef.current = false;
          setIsDirty(false);
          setDraftSaveState("idle");
          onSessionChange({ sessionId: receipt.sessionId, replace: true });
        }
      } else if (verb === "save-style" && receipt.styleId) {
        void onRefreshStyles();
        const styleId = receipt.styleId;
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

      const refreshTarget = verb === "transfer" ? sessionIdRef.current : receipt.sessionId || sessionIdRef.current;
      if (refreshTarget) {
        const refreshed = await refreshSession(refreshTarget, {
          forceDraft:
            verb === "create" || (verb === "draft" && (cmd.action === "edit" || cmd.action === "apply")),
        });
        if (receipt.stepId && refreshed) {
          void hydrateStep(refreshTarget, receipt.stepId);
        }
      }
    },
    [hydrateStep, onOpenStyle, onRefreshStyles, onSessionChange, queryClient, refreshSession, t],
  );

  // Resolve target runId for stop / retry
  const resolveRunIdForAction = React.useCallback(
    (partialCmd: Partial<ForgeCommand>): string | null => {
      if (serverSessionRef.current?.summary.activeRunId) {
        return serverSessionRef.current.summary.activeRunId;
      }
      const allSteps = serverSessionRef.current?.steps ?? [];
      if (partialCmd.stepIds && partialCmd.stepIds.length > 0) {
        const matched = allSteps.find((s) => partialCmd.stepIds!.includes(s.id));
        if (matched?.runId) return matched.runId;
      }
      for (let i = allSteps.length - 1; i >= 0; i -= 1) {
        if (allSteps[i].runId) return allSteps[i].runId;
      }
      return null;
    },
    [],
  );

  // Core command dispatcher handed to ForgeWorkbench and shell controls
  const executeCommand = React.useCallback(
    async (
      verb: string,
      partialCmd: Partial<ForgeCommand>,
      options?: { explicitRunId?: string | null; reuseOperationId?: string },
    ) => {
      if (forgeUnsupportedRef.current) return;
      if (restoreGenMismatchRef.current) {
        toast.error(t("errors.restore_generation_changed"));
        return;
      }

      // Check SIWC model block before sending model requests
      if (verb === "runs" || verb === "retry") {
        const activeModels = [draftRef.current.model, draftRef.current.writer, draftRef.current.reviewer];
        if (activeModels.some((m) => isTrialSelectionSiwc(settings, m))) {
          toast.error(t("models.siwcBlocked"));
          setModelsOpen(true);
          return;
        }
      }

      const capturedMethod = methodRef.current;
      let targetSessionId = sessionIdRef.current;
      let baseRevision = serverSessionRef.current?.summary.revision ?? draftBaseRevisionRef.current;
      let restoreGen: string | null = boundRestoreGenRef.current;

      // Flush local draft first (creating the session if needed)
      const needsSession = verb !== "create";
      if (needsSession && (isDirtyRef.current || !targetSessionId)) {
        const flushed = await flushDraft({
          allowCreateIfMeaningful: true,
          forceCreate: Boolean(partialCmd.draft),
        });
        if (!flushed.ok) {
          if (flushed.reason === "empty") {
            toast.error(t("errors.empty_draft"));
          } else if (flushed.reason === "conflict") {
            toast.error(t("errors.revision_conflict"));
          } else if (flushed.reason === "restore_generation") {
            toast.error(t("errors.restore_generation_changed"));
          } else {
            toast.error(formatForgeError(draftSaveError, t));
          }
          return;
        }
        targetSessionId = flushed.sessionId;
        baseRevision = flushed.revision;
        restoreGen = flushed.restoreGeneration;
      }

      // Abort if user switched method/session while draft flush was in flight.
      if (
        !mountedRef.current ||
        methodRef.current !== capturedMethod ||
        (targetSessionId && sessionIdRef.current !== targetSessionId)
      ) {
        return;
      }

      if (restoreGenMismatchRef.current) {
        toast.error(t("errors.restore_generation_changed"));
        return;
      }

      if (needsSession && !targetSessionId) {
        toast.error(t("errors.empty_draft"));
        return;
      }

      if (restoreGen === null) {
        toast.error(t("errors.generic"));
        return;
      }

      persistAndSetLostOp(capturedMethod, targetSessionId, null);

      const opId = options?.reuseOperationId || partialCmd.operationId || createDistillOperationId();
      const fullCmd: ForgeCommand = {
        ...partialCmd,
        operationId: opId,
        restoreGeneration: restoreGen,
        baseRevision: partialCmd.baseRevision ?? baseRevision,
        method: partialCmd.method || capturedMethod,
      };

      if (verb === "preview") {
        setPreviewLoading(true);
        try {
          const preview = await forgeApi.preview(targetSessionId!, fullCmd);
          if (
            !mountedRef.current ||
            methodRef.current !== capturedMethod ||
            sessionIdRef.current !== targetSessionId
          ) {
            return;
          }
          setPreviewModal({ preview, sourceCmd: partialCmd });
        } catch (err) {
          if (isForgeRestoreGenerationError(err)) {
            markRestoreGenMismatch();
          }
          if (mountedRef.current && methodRef.current === capturedMethod && sessionIdRef.current === targetSessionId) {
            toast.error(formatForgeError(err, t));
          }
        } finally {
          if (mountedRef.current) setPreviewLoading(false);
        }
        return;
      }

      const runId =
        verb === "stop" || verb === "retry"
          ? (options?.explicitRunId ?? resolveRunIdForAction(partialCmd))
          : null;

      beginCommandBusy();
      try {
        const receipt = await forgeApi.mutate(targetSessionId, verb, fullCmd, runId);
        if (!mountedRef.current) return;
        await reconcileReceipt(verb, fullCmd, receipt);
      } catch (err) {
        if (!mountedRef.current) return;

        if (isNetworkTransportError(err)) {
          // Response may have been lost after server accepted it — check operation receipt before prompting.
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
            // Still offline or unreachable; surface explicit same-operationId recovery banner.
          }
          persistAndSetLostOp(capturedMethod, targetSessionId, {
            sessionId: targetSessionId,
            method: capturedMethod,
            verb,
            cmd: fullCmd,
            runId,
            createdAt: Date.now(),
          });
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
            } else {
              applyServerSession(fresh, { forceDraft: true });
            }
          }
          toast.error(formatForgeError(err, t));
          return;
        }

        if (isForgeUnconfirmedError(err)) {
          if (
            targetSessionId &&
            methodRef.current === capturedMethod &&
            sessionIdRef.current === targetSessionId
          ) {
            const refreshed = await refreshSession(targetSessionId);
            if (
              mountedRef.current &&
              methodRef.current === capturedMethod &&
              sessionIdRef.current === targetSessionId &&
              !restoreGenMismatchRef.current
            ) {
              const unconf = (refreshed?.steps ?? serverSessionRef.current?.steps ?? []).filter(
                (s) => s.status === "unconfirmed",
              );
              setUnconfirmedSelected(new Set(unconf.map((s) => s.id)));
              setUnconfirmedNonStream(Boolean(partialCmd.nonStream));
              setUnconfirmedModalOpen(true);
            }
          }
          toast.error(formatForgeError(err, t));
          return;
        }

        toast.error(formatForgeError(err, t));
      } finally {
        endCommandBusy();
      }
    },
    [
      applyServerSession,
      beginCommandBusy,
      draftSaveError,
      endCommandBusy,
      flushDraft,
      markRestoreGenMismatch,
      observeServerRestoreGeneration,
      persistAndSetLostOp,
      reconcileReceipt,
      refreshSession,
      resolveRunIdForAction,
      settings,
      t,
    ],
  );

  const handleWorkbenchCommand = React.useCallback(
    (verb: string, cmd: Partial<ForgeCommand>) => {
      void executeCommand(verb, cmd);
    },
    [executeCommand],
  );

  // Switch method: flush current session draft if possible; never create empty sessions or send model requests.
  const handleMethodSelect = React.useCallback(
    async (nextMethodRaw: string) => {
      if (!isForgeMethod(nextMethodRaw) || nextMethodRaw === method) return;
      clearAutosaveTimer();
      if (
        sessionIdRef.current &&
        isDirtyRef.current &&
        !restoreGenMismatchRef.current &&
        !forgeUnsupportedRef.current
      ) {
        const res = await flushDraft({ allowCreateIfMeaningful: false });
        if (res.reason === "conflict") {
          toast.error(t("errors.revision_conflict"));
          return;
        }
      }
      onSelectMethod(nextMethodRaw);
    },
    [clearAutosaveTimer, flushDraft, method, onSelectMethod, t],
  );

  // Switch to another session within the same method
  const handleSwitchSession = React.useCallback(
    async (targetId: string | null) => {
      if (targetId === sessionIdRef.current) return;
      clearAutosaveTimer();
      if (
        sessionIdRef.current &&
        isDirtyRef.current &&
        !restoreGenMismatchRef.current &&
        !forgeUnsupportedRef.current
      ) {
        const res = await flushDraft({ allowCreateIfMeaningful: false });
        if (res.reason === "conflict") {
          toast.error(t("errors.revision_conflict"));
          return;
        }
      }
      onSessionChange({ sessionId: targetId, stepId: null, replace: false });
    },
    [clearAutosaveTimer, flushDraft, onSessionChange, t],
  );

  // Discard current session (with Undo -> restore strictly bound to original generation)
  const handleDiscardSession = React.useCallback(async () => {
    const id = sessionIdRef.current;
    if (!id) {
      clearAutosaveTimer();
      writeLocalForgeDraft(method, null, undefined);
      persistAndSetLostOp(method, null, null);
      const empty = createEmptyForgeDraft();
      draftRef.current = empty;
      setDraft(empty);
      draftBaseRevisionRef.current = 0;
      draftUpdatedAtRef.current = 0;
      pendingDraftOpRef.current = null;
      isDirtyRef.current = false;
      setIsDirty(false);
      setDraftSaveState("idle");
      return;
    }
    if (restoreGenMismatchRef.current) {
      toast.error(t("errors.restore_generation_changed"));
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
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, true) });
      onSessionChange({ sessionId: null, stepId: null, replace: true });
      toast.success(t("session.discardedToast"), {
        duration: 6000,
        action: {
          label: t("session.undo"),
          onClick: () => {
            if (restoreGenMismatchRef.current) {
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
                void queryClient.invalidateQueries({
                  queryKey: FORGE_QUERY_KEYS.library(method, false),
                });
                void queryClient.invalidateQueries({
                  queryKey: FORGE_QUERY_KEYS.library(method, true),
                });
                onSessionChange({ sessionId: id, stepId: null, replace: false });
                toast.success(t("session.restoredToast"));
              })
              .catch((err) => {
                if (isForgeRestoreGenerationError(err)) {
                  markRestoreGenMismatch();
                }
                toast.error(formatForgeError(err, t));
              });
          },
        },
      });
    } catch (err) {
      if (isForgeRestoreGenerationError(err)) {
        markRestoreGenMismatch();
      }
      toast.error(formatForgeError(err, t));
    } finally {
      endCommandBusy();
    }
  }, [
    beginCommandBusy,
    clearAutosaveTimer,
    endCommandBusy,
    markRestoreGenMismatch,
    method,
    onSessionChange,
    persistAndSetLostOp,
    queryClient,
    t,
  ]);

  const handleRestoreFromTrash = React.useCallback(
    async (item: ForgeSummary) => {
      if (restoreGenMismatchRef.current) {
        toast.error(t("errors.restore_generation_changed"));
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
        void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
        void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, true) });
        toast.success(t("session.restoredToast"));
        setShowTrash(false);
        onSessionChange({ sessionId: item.id, stepId: null, replace: false });
      } catch (err) {
        if (isForgeRestoreGenerationError(err)) {
          markRestoreGenMismatch();
        }
        toast.error(formatForgeError(err, t));
      } finally {
        endCommandBusy();
      }
    },
    [beginCommandBusy, endCommandBusy, markRestoreGenMismatch, method, onSessionChange, queryClient, t],
  );

  // Conflict resolution handlers (strictly bound to open generation; never silently swap generation)
  const handleResolveKeepLocal = React.useCallback(async () => {
    if (!conflict || !sessionIdRef.current) return;
    if (restoreGenMismatchRef.current) {
      toast.error(t("errors.restore_generation_changed"));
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
      writeLocalForgeDraft(method, id, undefined);
      conflictRef.current = null;
      setConflict(null);
      pendingDraftOpRef.current = null;
      isDirtyRef.current = false;
      setIsDirty(false);
      setDraftSaveState("idle");
      await refreshSession(id, { forceDraft: true });
      if (receipt.revision) {
        void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
      }
    } catch (err) {
      if (isForgeRestoreGenerationError(err)) {
        markRestoreGenMismatch();
      }
      toast.error(formatForgeError(err, t));
    } finally {
      endCommandBusy();
    }
  }, [beginCommandBusy, conflict, endCommandBusy, markRestoreGenMismatch, method, queryClient, refreshSession, t]);

  const handleResolveUseRemote = React.useCallback(() => {
    if (!conflict) return;
    if (sessionIdRef.current) {
      writeLocalForgeDraft(method, sessionIdRef.current, undefined);
    }
    const remote = conflict.remoteSession;
    conflictRef.current = null;
    setConflict(null);
    pendingDraftOpRef.current = null;
    applyServerSession(remote, { forceDraft: true });
  }, [applyServerSession, conflict, method]);

  const handleResolveForkLocal = React.useCallback(async () => {
    if (!conflict) return;
    if (restoreGenMismatchRef.current) {
      toast.error(t("errors.restore_generation_changed"));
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
      void queryClient.invalidateQueries({ queryKey: FORGE_QUERY_KEYS.library(method, false) });
      toast.success(t("conflict.forkSuccess"));
      onSessionChange({ sessionId: receipt.sessionId, stepId: null, replace: false });
    } catch (err) {
      if (isForgeRestoreGenerationError(err)) {
        markRestoreGenMismatch();
      }
      toast.error(formatForgeError(err, t));
    } finally {
      endCommandBusy();
    }
  }, [beginCommandBusy, conflict, endCommandBusy, markRestoreGenMismatch, method, onSessionChange, queryClient, t]);

  // Lost operation recovery actions (strictly use the frozen operationId + restoreGeneration)
  const handleCheckLostOperation = React.useCallback(async () => {
    if (!lostOperation) return;
    const snap = lostOperation;
    beginCommandBusy();
    try {
      const receipt = await forgeApi.operation(
        snap.cmd.operationId,
        snap.cmd.restoreGeneration,
      );
      if (receipt) {
        persistAndSetLostOp(snap.method, snap.sessionId, null);
        toast.success(t("run.opFoundToast"));
        await reconcileReceipt(snap.verb, snap.cmd, receipt);
      } else {
        toast.info(t("run.opNotFoundToast"));
      }
    } catch (err) {
      if (isForgeRestoreGenerationError(err)) {
        persistAndSetLostOp(snap.method, snap.sessionId, null);
        markRestoreGenMismatch();
      }
      toast.error(formatForgeError(err, t));
    } finally {
      endCommandBusy();
    }
  }, [beginCommandBusy, endCommandBusy, lostOperation, markRestoreGenMismatch, persistAndSetLostOp, reconcileReceipt, t]);

  const handleRetryLostOperation = React.useCallback(async () => {
    if (!lostOperation) return;
    const snap = lostOperation;
    if (
      restoreGenMismatchRef.current ||
      (boundRestoreGenRef.current !== null &&
        snap.cmd.restoreGeneration !== boundRestoreGenRef.current)
    ) {
      markRestoreGenMismatch();
      toast.error(t("errors.restore_generation_changed"));
      return;
    }

    beginCommandBusy();
    try {
      // Replay the exact frozen command verbatim — never overwrite restoreGeneration/baseRevision or re-flush.
      const receipt = await forgeApi.mutate(snap.sessionId, snap.verb, snap.cmd, snap.runId);
      persistAndSetLostOp(snap.method, snap.sessionId, null);
      if (!mountedRef.current) return;
      await reconcileReceipt(snap.verb, snap.cmd, receipt);
    } catch (err) {
      if (!mountedRef.current) return;
      if (isNetworkTransportError(err)) {
        try {
          const recovered = await forgeApi.operation(
            snap.cmd.operationId,
            snap.cmd.restoreGeneration,
          );
          if (recovered) {
            persistAndSetLostOp(snap.method, snap.sessionId, null);
            toast.success(t("run.opFoundToast"));
            await reconcileReceipt(snap.verb, snap.cmd, recovered);
            return;
          }
        } catch (recoveryErr) {
          if (isForgeRestoreGenerationError(recoveryErr)) {
            persistAndSetLostOp(snap.method, snap.sessionId, null);
            markRestoreGenMismatch();
            toast.error(t("errors.restore_generation_changed"));
            return;
          }
        }
        persistAndSetLostOp(snap.method, snap.sessionId, snap);
        toast.error(t("run.opLostTitle"));
        return;
      }

      if (isForgeRestoreGenerationError(err)) {
        persistAndSetLostOp(snap.method, snap.sessionId, null);
        markRestoreGenMismatch();
        toast.error(t("errors.restore_generation_changed"));
        return;
      }

      // Server gave a definitive non-transport rejection: clear the lost-receipt prompt and handle error.
      persistAndSetLostOp(snap.method, snap.sessionId, null);

      if (isForgeRevisionConflictError(err)) {
        const fresh = snap.sessionId ? await forgeApi.get(snap.sessionId).catch(() => null) : null;
        if (fresh && !observeServerRestoreGeneration(fresh.restoreGeneration)) {
          toast.error(t("errors.restore_generation_changed"));
          return;
        }
        if (fresh && mountedRef.current && sessionIdRef.current === snap.sessionId) {
          if (isDirtyRef.current) {
            const nextConflict: ConflictState = {
              localDraft: draftRef.current,
              baseRevision: snap.cmd.baseRevision ?? draftBaseRevisionRef.current,
              remoteSession: fresh,
            };
            conflictRef.current = nextConflict;
            setConflict(nextConflict);
          } else {
            applyServerSession(fresh, { forceDraft: true });
          }
        }
        toast.error(formatForgeError(err, t));
        return;
      }

      if (isForgeUnconfirmedError(err)) {
        if (
          snap.sessionId &&
          methodRef.current === snap.method &&
          sessionIdRef.current === snap.sessionId
        ) {
          const refreshed = await refreshSession(snap.sessionId);
          if (mountedRef.current && sessionIdRef.current === snap.sessionId && !restoreGenMismatchRef.current) {
            const unconf = (refreshed?.steps ?? serverSessionRef.current?.steps ?? []).filter(
              (s) => s.status === "unconfirmed",
            );
            setUnconfirmedSelected(new Set(unconf.map((s) => s.id)));
            setUnconfirmedNonStream(Boolean(snap.cmd.nonStream));
            setUnconfirmedModalOpen(true);
          }
        }
        toast.error(formatForgeError(err, t));
        return;
      }

      toast.error(formatForgeError(err, t));
    } finally {
      endCommandBusy();
    }
  }, [
    applyServerSession,
    beginCommandBusy,
    endCommandBusy,
    lostOperation,
    markRestoreGenMismatch,
    observeServerRestoreGeneration,
    persistAndSetLostOp,
    reconcileReceipt,
    refreshSession,
    t,
  ]);

  // Explicit reload after backup restore: adopts new generation while preserving any uncommitted local draft.
  const handleReloadAfterRestoreGen = React.useCallback(async () => {
    const curMethod = methodRef.current;
    const curSessionId = sessionIdRef.current;
    beginCommandBusy();
    try {
      const lib = await forgeApi.library({ method: curMethod, deleted: false });
      const newGen = lib.restoreGeneration;
      persistAndSetLostOp(curMethod, curSessionId, null);
      pendingDraftOpRef.current = null;
      latestServerRestoreGenRef.current = newGen;
      boundRestoreGenRef.current = newGen;
      restoreGenMismatchRef.current = false;
      setRestoreGenMismatch(false);

      void queryClient.invalidateQueries({
        queryKey: FORGE_QUERY_KEYS.library(curMethod, false),
      });

      if (curSessionId) {
        try {
          const fetched = await forgeApi.get(curSessionId);
          if (!mountedRef.current || sessionIdRef.current !== curSessionId) return;
          if (isDirtyRef.current) {
            applyServerSession(fetched, { forceDraft: false, allowNewGeneration: true });
            writeLocalForgeDraft(curMethod, curSessionId, {
              draft: draftRef.current,
              baseRevision: draftBaseRevisionRef.current,
              updatedAt: draftUpdatedAtRef.current || Date.now(),
              restoreGeneration: fetched.restoreGeneration,
              pendingOp: null,
            });
            const nextConflict: ConflictState = {
              localDraft: draftRef.current,
              baseRevision: draftBaseRevisionRef.current,
              remoteSession: fetched,
            };
            conflictRef.current = nextConflict;
            setConflict(nextConflict);
          } else {
            applyServerSession(fetched, { forceDraft: true, allowNewGeneration: true });
          }
        } catch (err) {
          if (!mountedRef.current || sessionIdRef.current !== curSessionId) return;
          if (isForgeSessionNotFoundError(err)) {
            if (isDirtyRef.current) {
              writeLocalForgeDraft(curMethod, curSessionId, undefined);
              writeLocalForgeDraft(curMethod, null, {
                draft: draftRef.current,
                baseRevision: 0,
                updatedAt: draftUpdatedAtRef.current || Date.now(),
                restoreGeneration: newGen,
                pendingOp: null,
              });
            } else {
              writeLocalForgeDraft(curMethod, curSessionId, undefined);
            }
            toast.error(t("session.notFound"));
            onSessionChange({ sessionId: null, stepId: null, replace: true });
          } else {
            setSessionError(err);
            toast.error(formatForgeError(err, t));
          }
        }
      } else if (isDirtyRef.current) {
        writeLocalForgeDraft(curMethod, null, {
          draft: draftRef.current,
          baseRevision: 0,
          updatedAt: draftUpdatedAtRef.current || Date.now(),
          restoreGeneration: newGen,
          pendingOp: null,
        });
      }
    } catch (err) {
      toast.error(formatForgeError(err, t));
    } finally {
      endCommandBusy();
    }
  }, [
    applyServerSession,
    beginCommandBusy,
    endCommandBusy,
    onSessionChange,
    persistAndSetLostOp,
    queryClient,
    t,
  ]);

  // Explicit save-as-new after backup restore: creates a fresh session in the new generation from local draft.
  const handleSaveDraftAsNewAfterRestoreGen = React.useCallback(async () => {
    const curMethod = methodRef.current;
    const curSessionId = sessionIdRef.current;
    const localDraft = draftRef.current;
    if (!hasMeaningfulForgeDraft(localDraft)) {
      toast.error(t("errors.empty_draft"));
      return;
    }
    let pendingCreateCmd: ForgeCommand | null = null;
    const completeSaveAsNew = async (receipt: ForgeReceipt, newGen: string) => {
      writeLocalForgeDraft(curMethod, curSessionId, undefined);
      writeLocalForgeDraft(curMethod, null, undefined);
      persistAndSetLostOp(curMethod, curSessionId, null);
      persistAndSetLostOp(curMethod, null, null);
      latestServerRestoreGenRef.current = newGen;
      boundRestoreGenRef.current = newGen;
      restoreGenMismatchRef.current = false;
      setRestoreGenMismatch(false);
      conflictRef.current = null;
      setConflict(null);
      pendingDraftOpRef.current = null;
      isDirtyRef.current = false;
      setIsDirty(false);
      setDraftSaveState("idle");
      setDraftSaveError(null);
      promotedSessionRef.current = { method: curMethod, sessionId: receipt.sessionId };
      sessionIdRef.current = receipt.sessionId;
      draftBaseRevisionRef.current = receipt.revision;
      onSessionChange({ sessionId: receipt.sessionId, stepId: null, replace: false });
      void queryClient.invalidateQueries({
        queryKey: FORGE_QUERY_KEYS.library(curMethod, false),
      });
      const fetched = await forgeApi.get(receipt.sessionId).catch(() => null);
      if (fetched && mountedRef.current && sessionIdRef.current === receipt.sessionId) {
        applyServerSession(fetched, { forceDraft: true, allowNewGeneration: true });
      }
      toast.success(t("run.savedAsNewToast"));
    };
    beginCommandBusy();
    try {
      const lib = await forgeApi.library({ method: curMethod, deleted: false });
      const newGen = lib.restoreGeneration;
      pendingCreateCmd = {
        operationId: createDistillOperationId(),
        restoreGeneration: newGen,
        method: curMethod,
        draft: localDraft,
      };
      const receipt = await forgeApi.create(pendingCreateCmd);
      await completeSaveAsNew(receipt, newGen);
    } catch (err) {
      if (isNetworkTransportError(err) && pendingCreateCmd) {
        try {
          const recovered = await forgeApi.operation(
            pendingCreateCmd.operationId,
            pendingCreateCmd.restoreGeneration,
          );
          if (recovered) {
            await completeSaveAsNew(recovered, pendingCreateCmd.restoreGeneration);
            return;
          }
        } catch {
          // Still unreachable; keep local draft intact and stay in read-only guard.
        }
        toast.error(t("run.opLostTitle"));
        return;
      }
      if (isForgeRestoreGenerationError(err)) {
        markRestoreGenMismatch();
      }
      toast.error(formatForgeError(err, t));
    } finally {
      endCommandBusy();
    }
  }, [
    applyServerSession,
    beginCommandBusy,
    endCommandBusy,
    markRestoreGenMismatch,
    onSessionChange,
    persistAndSetLostOp,
    queryClient,
    t,
  ]);

  // Active / latest run summary calculation (never masks completed units behind a single "failed")
  const latestRunState = React.useMemo(() => {
    if (steps.length === 0) return null;
    const activeRunId = serverSession?.summary.activeRunId ?? null;
    let targetRunId = activeRunId;
    if (!targetRunId) {
      for (let i = steps.length - 1; i >= 0; i -= 1) {
        if (steps[i].runId) {
          targetRunId = steps[i].runId;
          break;
        }
      }
    }
    if (!targetRunId) return null;

    // Keep latest attempt per unitKey within targetRunId
    const latestByUnit = new Map<string, ForgeStep>();
    for (const step of steps) {
      if (step.runId !== targetRunId) continue;
      const prev = latestByUnit.get(step.unitKey);
      if (!prev || step.attempt >= prev.attempt) {
        latestByUnit.set(step.unitKey, step);
      }
    }
    const units = Array.from(latestByUnit.values());
    if (units.length === 0) return null;

    const done = units.filter((u) => u.status === "done");
    const active = units.filter((u) => isForgeStepActive(u.status));
    const partial = units.filter((u) => u.status === "partial");
    const failed = units.filter((u) => u.status === "failed");
    const stopped = units.filter((u) => u.status === "stopped");
    const unconfirmed = units.filter((u) => u.status === "unconfirmed");
    const retryableDirect = units.filter(
      (u) => isForgeStepRetryable(u.status) && u.status !== "unconfirmed",
    );

    const needsAttention =
      active.length > 0 ||
      partial.length > 0 ||
      failed.length > 0 ||
      stopped.length > 0 ||
      unconfirmed.length > 0;

    return {
      runId: targetRunId,
      units,
      done,
      active,
      partial,
      failed,
      stopped,
      unconfirmed,
      retryableDirect,
      needsAttention,
    };
  }, [serverSession?.summary.activeRunId, steps]);

  const inheritedModelChoice = React.useMemo(
    () => trialModelSelectionToChoice(config?.defaultModel ?? null),
    [config?.defaultModel],
  );
  const analysisChoice = React.useMemo(() => trialModelSelectionToChoice(draft.model), [draft.model]);
  const writerChoice = React.useMemo(() => trialModelSelectionToChoice(draft.writer), [draft.writer]);
  const reviewerChoice = React.useMemo(
    () => trialModelSelectionToChoice(draft.reviewer),
    [draft.reviewer],
  );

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

  const toggleGrid = () => {
    setGridCollapsed((prev) => {
      const next = !prev;
      writeGridCollapsed(next);
      return next;
    });
  };

  const scrollToGrid = () => {
    if (gridCollapsed) {
      setGridCollapsed(false);
      writeGridCollapsed(false);
    }
    topRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
  };

  const loadMoreSessions = async () => {
    if (!nextCursor || loadingMore || forgeUnsupportedRef.current) return;
    setLoadingMore(true);
    try {
      const page = await forgeApi.library({ method, cursor: nextCursor, deleted: false });
      observeServerRestoreGeneration(page.restoreGeneration);
      setExtraSessions((prev) => [...prev, ...page.sessions]);
      setNextCursor(page.nextCursor ?? null);
    } catch (err) {
      if (isForgeUnsupportedError(err)) {
        markForgeUnsupported();
        return;
      }
      toast.error(formatForgeError(err, t));
    } finally {
      if (mountedRef.current) setLoadingMore(false);
    }
  };

  const sessionTitle =
    draft.title.trim() ||
    serverSession?.summary.title.trim() ||
    (sessionId ? t("session.untitled") : t("session.newLabel"));

  const renderSessionListItems = () => (
    <div className="space-y-1">
      <div className="flex items-center justify-between gap-2 px-1 py-0.5">
        <span className="text-xs font-medium text-muted-foreground">
          {showTrash ? t("session.trashToggle") : t("session.switcherLabel")}
        </span>
        <div className="flex items-center gap-1">
          <Button
            type="button"
            variant={showTrash ? "secondary" : "ghost"}
            size="xs"
            onClick={() => setShowTrash((v) => !v)}
          >
            <Trash2 className="size-3" />
            <span>{t("session.trashToggle")}</span>
          </Button>
          <Button
            type="button"
            variant="outline"
            size="xs"
            onClick={() => {
              setShowTrash(false);
              void handleSwitchSession(null);
            }}
          >
            <Plus className="size-3" />
            <span>{t("session.newAction")}</span>
          </Button>
        </div>
      </div>

      {showTrash ? (
        trashQuery.isLoading ? (
          <p className="flex items-center gap-1.5 px-2 py-3 text-xs text-muted-foreground">
            <Loader2 className="size-3.5 animate-spin" />
            <span>{t("history.loadingContent")}</span>
          </p>
        ) : trashSessions.length === 0 ? (
          <p className="px-2 py-3 text-xs text-muted-foreground">{t("session.trashEmpty")}</p>
        ) : (
          <div className="max-h-56 space-y-1 overflow-y-auto pr-0.5">
            {trashSessions.map((item) => (
              <div
                key={item.id}
                className="flex items-center justify-between gap-2 rounded-lg border bg-card/60 px-2.5 py-1.5 text-xs"
              >
                <div className="min-w-0 flex-1">
                  <div className="truncate font-medium">
                    {item.title.trim() || t("session.untitled")}
                  </div>
                  <div className="text-[11px] text-muted-foreground">
                    {formatShortTime(item.updatedAt, isZh)}
                  </div>
                </div>
                <Button
                  type="button"
                  variant="outline"
                  size="xs"
                  disabled={commandBusy || restoreGenMismatch || forgeUnsupported}
                  onClick={() => void handleRestoreFromTrash(item)}
                >
                  <RotateCcw className="size-3" />
                  <span>{t("session.restoreAction")}</span>
                </Button>
              </div>
            ))}
          </div>
        )
      ) : libraryQuery.isLoading ? (
        <p className="flex items-center gap-1.5 px-2 py-3 text-xs text-muted-foreground">
          <Loader2 className="size-3.5 animate-spin" />
          <span>{t("history.loadingContent")}</span>
        </p>
      ) : sessions.length === 0 ? (
        <p className="px-2 py-2.5 text-xs text-muted-foreground">{t("session.emptyList")}</p>
      ) : (
        <div className="max-h-60 space-y-1 overflow-y-auto pr-0.5">
          {sessions.map((item) => {
            const selected = item.id === sessionId;
            return (
              <button
                key={item.id}
                type="button"
                onClick={() => void handleSwitchSession(item.id)}
                className={cn(
                  "flex w-full items-center justify-between gap-2 rounded-lg border px-2.5 py-1.5 text-left text-xs transition-colors",
                  selected
                    ? "border-teal-700/50 bg-teal-900/10 text-foreground dark:border-teal-400/40 dark:bg-teal-400/10"
                    : "border-transparent bg-card/50 text-foreground/85 hover:bg-accent/60",
                )}
              >
                <div className="min-w-0 flex-1">
                  <div className="flex items-center gap-1.5">
                    <span className="truncate font-medium">
                      {item.title.trim() || t("session.untitled")}
                    </span>
                    {item.activeRunId ? (
                      <Badge variant="secondary" className="h-4 px-1 text-[10px]">
                        {t("session.activeBadge")}
                      </Badge>
                    ) : null}
                  </div>
                  <div className="mt-0.5 flex items-center gap-2 text-[11px] text-muted-foreground">
                    <span>{t("session.revisionBadge", { revision: item.revision })}</span>
                    {item.updatedAt ? <span>{formatShortTime(item.updatedAt, isZh)}</span> : null}
                  </div>
                </div>
              </button>
            );
          })}
          {nextCursor ? (
            <Button
              type="button"
              variant="ghost"
              size="xs"
              className="w-full"
              disabled={loadingMore}
              onClick={() => void loadMoreSessions()}
            >
              {loadingMore ? <Loader2 className="size-3 animate-spin" /> : null}
              <span>{t("session.loadMore")}</span>
            </Button>
          ) : null}
        </div>
      )}
    </div>
  );

  return (
    <div className="rk-management flex h-dvh flex-col overflow-hidden">
      {/* Top navigation bar */}
      <header className="rk-tool-bar shrink-0 border-b">
        <div className="mx-auto flex min-h-12 w-full max-w-[1160px] flex-wrap items-center gap-1.5 px-3 py-1 sm:px-4">
          <Button variant="ghost" size="sm" asChild>
            <Link to={mergeTarget?.returnTo || chatPath}>
              <ArrowLeft className="size-4" />
              <span className="hidden sm:inline">{t("nav.backToChat")}</span>
            </Link>
          </Button>

          <div className="mr-auto flex min-w-0 items-center gap-2">
            <h1 className="truncate font-serif text-base font-bold tracking-wider">
              {t("nav.title")}
            </h1>
            <Badge variant="outline" className="shrink-0 font-serif text-xs">
              {forgeMethodName(method, isZh)}
            </Badge>
          </div>

          {!isWide && (
            <Button
              type="button"
              variant="ghost"
              size="sm"
              onClick={toggleGrid}
              aria-expanded={!gridCollapsed}
            >
              <LayoutGrid className="size-4" />
              <span>{gridCollapsed ? t("nav.expandGrid") : t("nav.collapseGrid")}</span>
            </Button>
          )}

          {furnaceItemCount > 0 && (
            <Button type="button" variant="ghost" size="sm" onClick={onOpenFreeBlend}>
              <Flame className="size-4 text-primary" />
              <span className="hidden sm:inline">{t("nav.freeBlend")}</span>
              <span className="text-xs text-muted-foreground">{furnaceItemCount}</span>
            </Button>
          )}

          <Button type="button" variant="outline" size="sm" onClick={onOpenLibrary}>
            <BookOpen className="size-4" />
            <span>{t("nav.library")}</span>
          </Button>

          <Button variant="ghost" size="icon-sm" asChild title={t("nav.settings")}>
            <Link to="/settings/distill" aria-label={t("nav.settings")}>
              <Settings className="size-4" />
            </Link>
          </Button>
        </div>
      </header>

      {mergeTarget?.assistantId && (
        <div className="shrink-0 border-b bg-primary/10 px-3 py-1.5 text-xs text-primary sm:px-4">
          <div className="mx-auto flex max-w-[1160px] items-center justify-between gap-2">
            <span className="truncate font-medium">
              {mergeTarget.assistantName || mergeTarget.assistantId}
            </span>
            {onClearMergeTarget ? (
              <Button type="button" variant="ghost" size="xs" onClick={onClearMergeTarget}>
                <X className="size-3.5" />
              </Button>
            ) : null}
          </div>
        </div>
      )}

      {/* Main scrollable area */}
      <div ref={scrollRef} className="min-h-0 flex-1 overflow-y-auto">
        <div ref={topRef} className="mx-auto w-full max-w-[1160px] px-3 py-3 sm:px-4 sm:py-4">
          <SettingsSyncNotice />

          <div
            className={cn(
              isWide
                ? "grid grid-cols-[minmax(280px,360px)_minmax(0,1fr)] items-start gap-6"
                : "flex flex-col gap-3",
            )}
          >
            {/* Left / Top 9-Grid navigation */}
            {(isWide || !gridCollapsed) && (
              <aside className={cn("min-w-0 space-y-3", isWide && "sticky top-3")}>
                <DistillForgeGrid selected={method} onSelect={(m) => void handleMethodSelect(m)} wide={isWide} />
                {isWide && (
                  <div className="rounded-xl border bg-card/70 p-2.5">{renderSessionListItems()}</div>
                )}
              </aside>
            )}

            {/* Right / Main workbench column */}
            <section className="min-w-0 space-y-3 pb-10">
              {/* Compact session toolbar & draft status */}
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border bg-card/70 px-3 py-2">
                <div className="flex min-w-0 flex-wrap items-center gap-2">
                  {!isWide ? (
                    <DropdownMenu>
                      <DropdownMenuTrigger asChild>
                        <Button type="button" variant="outline" size="sm" className="max-w-[220px]">
                          <span className="truncate">{sessionTitle}</span>
                          <ChevronDown className="size-3.5 shrink-0" />
                        </Button>
                      </DropdownMenuTrigger>
                      <DropdownMenuContent align="start" className="w-72 p-2">
                        {renderSessionListItems()}
                      </DropdownMenuContent>
                    </DropdownMenu>
                  ) : (
                    <div className="flex min-w-0 items-center gap-2">
                      <span className="truncate text-sm font-semibold">{sessionTitle}</span>
                      {serverSession ? (
                        <Badge variant="secondary" className="text-[11px]">
                          {t("session.revisionBadge", { revision: serverSession.summary.revision })}
                        </Badge>
                      ) : null}
                    </div>
                  )}

                  {/* Draft sync indicator */}
                  <span className="text-xs text-muted-foreground">
                    {draftSaveState === "saving" ? (
                      <span className="inline-flex items-center gap-1">
                        <Loader2 className="size-3 animate-spin" />
                        {t("draft.saving")}
                      </span>
                    ) : draftSaveState === "error" ? (
                      <span className="inline-flex items-center gap-1 text-destructive">
                        <AlertTriangle className="size-3" />
                        {t("draft.saveFailed")}
                      </span>
                    ) : isDirty ? (
                      t("draft.dirty")
                    ) : !sessionId ? (
                      t("draft.localOnly")
                    ) : (
                      t("draft.saved")
                    )}
                  </span>

                  {reconnecting ? (
                    <span className="inline-flex items-center gap-1 text-xs text-muted-foreground">
                      <Loader2 className="size-3 animate-spin" />
                      {t("session.reconnecting")}
                    </span>
                  ) : null}
                </div>

                <div className="flex flex-wrap items-center gap-1.5">
                  {(isDirty || draftSaveState === "error") && (
                    <Button
                      type="button"
                      variant={draftSaveState === "error" ? "destructive" : "outline"}
                      size="xs"
                      disabled={draftSaveState === "saving" || restoreGenMismatch || forgeUnsupported}
                      onClick={() => void flushDraft({ allowCreateIfMeaningful: true })}
                    >
                      <Save className="size-3" />
                      <span>{draftSaveState === "error" ? t("draft.retrySave") : t("draft.saveNow")}</span>
                    </Button>
                  )}

                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    onClick={() => setModelsOpen((v) => !v)}
                    aria-expanded={modelsOpen}
                  >
                    <Cpu className="size-3.5" />
                    <span className="max-w-[140px] truncate">
                      {describeTrialModel(effectiveAnalysisSelection, settings, t("models.summaryDefault"))}
                    </span>
                  </Button>

                  {sessionId && (
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon-xs"
                      title={t("session.refresh")}
                      aria-label={t("session.refresh")}
                      onClick={() => void refreshSession(sessionId)}
                    >
                      <RefreshCw className="size-3.5" />
                    </Button>
                  )}

                  {(sessionId || isDirty) && (
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon-xs"
                      title={t("session.discardAction")}
                      aria-label={t("session.discardAction")}
                      disabled={commandBusy || (Boolean(sessionId) && restoreGenMismatch)}
                      onClick={() => void handleDiscardSession()}
                    >
                      <Trash2 className="size-3.5" />
                    </Button>
                  )}
                </div>
              </div>

              {/* Legacy phone host fallback (never blocks old Distill capabilities) */}
              {forgeUnsupported && (
                <div
                  role="alert"
                  className="space-y-2.5 rounded-xl border border-amber-500/40 bg-amber-500/10 px-4 py-3 text-xs text-amber-950 dark:text-amber-100"
                >
                  <div className="font-semibold">{t("nav.unsupportedTitle")}</div>
                  <p className="leading-relaxed text-amber-900/90 dark:text-amber-200/90">
                    {t("nav.unsupportedDesc")}
                  </p>
                  <div className="flex flex-wrap items-center gap-2">
                    <Button type="button" size="sm" onClick={onOpenLibrary}>
                      <BookOpen className="size-3.5" />
                      <span>{t("nav.library")}</span>
                    </Button>
                    <Button type="button" size="sm" variant="outline" onClick={onOpenExtract}>
                      <span>{forgeMethodName("extract", isZh)}</span>
                    </Button>
                    <Button type="button" size="sm" variant="outline" onClick={onOpenFreeBlend}>
                      <Flame className="size-3.5" />
                      <span>{t("nav.freeBlend")}</span>
                    </Button>
                  </div>
                </div>
              )}

              {/* Restore generation read-only guard */}
              {restoreGenMismatch && !forgeUnsupported && (
                <div
                  role="alert"
                  className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-950 dark:text-amber-100"
                >
                  <div className="min-w-0 flex-1 space-y-0.5">
                    <div className="font-semibold">{t("run.restoreGenTitle")}</div>
                    <p className="text-amber-900/90 dark:text-amber-200/90">{t("run.restoreGenDesc")}</p>
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5">
                    {hasMeaningfulForgeDraft(draft) && (
                      <Button
                        type="button"
                        variant="default"
                        size="sm"
                        disabled={commandBusy}
                        onClick={() => void handleSaveDraftAsNewAfterRestoreGen()}
                      >
                        <Save className="size-3.5" />
                        <span>{t("run.saveDraftAsNew")}</span>
                      </Button>
                    )}
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      disabled={commandBusy}
                      onClick={() => void handleReloadAfterRestoreGen()}
                    >
                      <RefreshCw className="size-3.5" />
                      <span>{t("run.reloadSession")}</span>
                    </Button>
                  </div>
                </div>
              )}

              {/* Lost operation receipt recovery banner */}
              {lostOperation && !forgeUnsupported && (
                <div
                  role="alert"
                  className="space-y-2 rounded-xl border border-amber-500/45 bg-amber-500/10 px-3.5 py-3 text-xs text-amber-950 dark:text-amber-100"
                >
                  <div className="flex items-start gap-2">
                    <AlertTriangle className="mt-0.5 size-4 shrink-0" />
                    <div className="min-w-0 flex-1 space-y-1">
                      <div className="font-semibold">{t("run.opLostTitle")}</div>
                      <p className="leading-relaxed">
                        {t("run.opLostDesc", { opId: lostOperation.cmd.operationId.slice(0, 12) })}
                      </p>
                    </div>
                  </div>
                  <div className="flex flex-wrap items-center gap-2">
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
                      disabled={commandBusy || restoreGenMismatch}
                      onClick={() => void handleRetryLostOperation()}
                    >
                      <span>{t("run.opRetrySame")}</span>
                    </Button>
                    <Button
                      type="button"
                      size="xs"
                      variant="ghost"
                      onClick={() =>
                        persistAndSetLostOp(lostOperation.method, lostOperation.sessionId, null)
                      }
                    >
                      <span>{t("run.opDismiss")}</span>
                    </Button>
                  </div>
                </div>
              )}

              {/* Cross-device conflict banner & side-by-side resolution */}
              {conflict && (
                <div
                  role="alert"
                  className="space-y-3 rounded-xl border border-destructive/45 bg-destructive/5 p-3.5 text-xs"
                >
                  <div className="space-y-1">
                    <div className="flex items-center gap-1.5 text-sm font-semibold text-destructive">
                      <AlertTriangle className="size-4" />
                      <span>{t("conflict.title")}</span>
                    </div>
                    <p className="leading-relaxed text-muted-foreground">
                      {t("conflict.desc", {
                        remoteRevision: conflict.remoteSession.summary.revision,
                        baseRevision: conflict.baseRevision,
                      })}
                    </p>
                  </div>

                  <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
                    <DraftConflictCard
                      heading={t("conflict.localHeading")}
                      draft={conflict.localDraft}
                      t={t}
                    />
                    <DraftConflictCard
                      heading={t("conflict.remoteHeading", {
                        revision: conflict.remoteSession.summary.revision,
                      })}
                      draft={conflict.remoteSession.draft}
                      t={t}
                    />
                  </div>

                  <div className="flex flex-wrap items-center gap-2">
                    <Button
                      type="button"
                      size="sm"
                      disabled={commandBusy || restoreGenMismatch || forgeUnsupported}
                      onClick={() => void handleResolveKeepLocal()}
                    >
                      {t("conflict.keepLocal")}
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={commandBusy}
                      onClick={handleResolveUseRemote}
                    >
                      {t("conflict.useRemote")}
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant="secondary"
                      disabled={commandBusy || restoreGenMismatch || forgeUnsupported}
                      onClick={() => void handleResolveForkLocal()}
                    >
                      {t("conflict.forkLocal")}
                    </Button>
                  </div>
                </div>
              )}

              {/* Collapsible Model Configuration Panel */}
              {modelsOpen && (
                <div className="space-y-3 rounded-xl border bg-card p-3.5 text-sm">
                  <div className="flex items-center justify-between gap-2">
                    <span className="font-semibold">{t("models.panelTitle")}</span>
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon-xs"
                      onClick={() => setModelsOpen(false)}
                    >
                      <X className="size-3.5" />
                    </Button>
                  </div>

                  <div className="grid grid-cols-1 gap-3 md:grid-cols-3">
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
                  </div>

                  {effectiveAnalysisSelection?.providerType !== "antigravity_cli" && (
                    <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                      <span className="font-medium text-muted-foreground">
                        {t("models.streamLabel")}
                      </span>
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
              )}

              {/* Session load error */}
              {Boolean(sessionError) && (
                <div
                  role="alert"
                  className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
                >
                  <span>{formatForgeError(sessionError, t)}</span>
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    onClick={() => void refreshSession(sessionId)}
                  >
                    <RefreshCw className="size-3" />
                    <span>{t("session.refresh")}</span>
                  </Button>
                </div>
              )}

              {/* Active / Partial / Failed / Unconfirmed Run Status & Controls */}
              {latestRunState?.needsAttention && (
                <div className="space-y-2 rounded-xl border bg-muted/40 px-3.5 py-2.5 text-xs">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-1.5">
                      {latestRunState.active.length > 0 ? (
                        <span className="inline-flex items-center gap-1.5 font-medium text-foreground">
                          <Loader2 className="size-3.5 animate-spin text-teal-700 dark:text-teal-300" />
                          {t("run.activeBanner")}
                        </span>
                      ) : null}
                      {latestRunState.done.length > 0 && (
                        <Badge variant="secondary">
                          {t("run.summaryDone", { count: latestRunState.done.length })}
                        </Badge>
                      )}
                      {latestRunState.active.length > 0 && (
                        <Badge variant="outline">
                          {t("run.summaryActive", { count: latestRunState.active.length })}
                        </Badge>
                      )}
                      {latestRunState.partial.length > 0 && (
                        <Badge variant="outline" className="border-amber-500/50 text-amber-800 dark:text-amber-200">
                          {t("run.summaryPartial", { count: latestRunState.partial.length })}
                        </Badge>
                      )}
                      {latestRunState.failed.length > 0 && (
                        <Badge variant="destructive">
                          {t("run.summaryFailed", { count: latestRunState.failed.length })}
                        </Badge>
                      )}
                      {latestRunState.stopped.length > 0 && (
                        <Badge variant="outline">
                          {t("run.summaryStopped", { count: latestRunState.stopped.length })}
                        </Badge>
                      )}
                      {latestRunState.unconfirmed.length > 0 && (
                        <Badge variant="outline" className="border-amber-600/60 bg-amber-500/15 text-amber-900 dark:text-amber-100">
                          {t("run.summaryUnconfirmed", { count: latestRunState.unconfirmed.length })}
                        </Badge>
                      )}
                    </div>

                    <div className="flex flex-wrap items-center gap-1.5">
                      {latestRunState.active.length > 0 && (
                        <Button
                          type="button"
                          variant="destructive"
                          size="xs"
                          disabled={commandBusy || restoreGenMismatch || forgeUnsupported}
                          onClick={() =>
                            void executeCommand(
                              "stop",
                              {},
                              { explicitRunId: latestRunState.runId },
                            )
                          }
                        >
                          <Square className="size-3" />
                          <span>{commandBusy ? t("run.stopping") : t("run.stop")}</span>
                        </Button>
                      )}

                      {latestRunState.active.length === 0 &&
                        latestRunState.retryableDirect.length > 0 && (
                          <>
                            <Button
                              type="button"
                              variant="outline"
                              size="xs"
                              disabled={commandBusy || restoreGenMismatch || forgeUnsupported}
                              onClick={() =>
                                void executeCommand(
                                  "retry",
                                  {
                                    stepIds: latestRunState.retryableDirect.map((s) => s.id),
                                    nonStream: false,
                                  },
                                  { explicitRunId: latestRunState.runId },
                                )
                              }
                            >
                              <RefreshCw className="size-3" />
                              <span>{t("run.retryFailed")}</span>
                            </Button>
                            <Button
                              type="button"
                              variant="ghost"
                              size="xs"
                              disabled={commandBusy || restoreGenMismatch || forgeUnsupported}
                              onClick={() =>
                                void executeCommand(
                                  "retry",
                                  {
                                    stepIds: latestRunState.retryableDirect.map((s) => s.id),
                                    nonStream: true,
                                  },
                                  { explicitRunId: latestRunState.runId },
                                )
                              }
                            >
                              <span>{t("run.retryNonStream")}</span>
                            </Button>
                          </>
                        )}

                      {latestRunState.active.length === 0 &&
                        latestRunState.unconfirmed.length > 0 && (
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            className="border-amber-500/60"
                            disabled={commandBusy || restoreGenMismatch || forgeUnsupported}
                            onClick={() => {
                              setUnconfirmedSelected(
                                new Set(latestRunState.unconfirmed.map((s) => s.id)),
                              );
                              setUnconfirmedNonStream(false);
                              setUnconfirmedModalOpen(true);
                            }}
                          >
                            <AlertTriangle className="size-3 text-amber-600" />
                            <span>
                              {t("run.confirmUnconfirmed", {
                                count: latestRunState.unconfirmed.length,
                              })}
                            </span>
                          </Button>
                        )}
                    </div>
                  </div>
                </div>
              )}

              {/* Content Workbench */}
              {sessionLoading && !serverSession ? (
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
                  onExtract={onOpenExtract}
                  onFreeBlend={onOpenFreeBlend}
                  onTrial={(styleId) => onOpenStyle(styleId, "trial")}
                  zh={isZh}
                />
              )}

              {/* Collapsible Generic Step History Panel */}
              {steps.length > 0 && (
                <div className="rounded-xl border bg-card/70">
                  <button
                    type="button"
                    onClick={() => setHistoryOpen((v) => !v)}
                    aria-expanded={historyOpen}
                    className="flex w-full items-center justify-between gap-2 px-3.5 py-2.5 text-left text-xs font-semibold text-foreground hover:bg-accent/40"
                  >
                    <span className="inline-flex items-center gap-1.5">
                      <History className="size-3.5 text-muted-foreground" />
                      <span>{t("history.title")}</span>
                      <Badge variant="secondary" className="text-[11px]">
                        {t("history.count", { count: steps.length })}
                      </Badge>
                    </span>
                    {historyOpen ? (
                      <ChevronDown className="size-4 text-muted-foreground" />
                    ) : (
                      <ChevronRight className="size-4 text-muted-foreground" />
                    )}
                  </button>

                  {historyOpen && (
                    <div className="divide-y border-t">
                      {[...steps].reverse().map((step) => {
                        const expanded = expandedStepIds.has(step.id);
                        const loaded = isStepContentLoaded(step);
                        const loadingThis = loadingStepIds.has(step.id);
                        const kindLabel = t(`history.kind.${step.kind}`, {
                          defaultValue: step.kind,
                        });
                        const statusLabel = t(`history.status.${step.status}`, {
                          defaultValue: step.status,
                        });
                        const receiptStatus = step.output?.receipt?.status ?? "not_applicable";
                        const receiptLabel = t(`history.receipt.${receiptStatus}`, {
                          defaultValue: receiptStatus,
                        });
                        const errLabel = step.errorCode
                          ? formatForgeErrorCode(step.errorCode, t)
                          : null;

                        return (
                          <div key={step.id} className="space-y-2 px-3.5 py-2.5 text-xs">
                            <div className="flex flex-wrap items-center justify-between gap-2">
                              <div className="flex flex-wrap items-center gap-1.5">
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
                                {step.taskId && (
                                  <span className="text-muted-foreground">#{step.taskId}</span>
                                )}
                                <span className="inline-flex items-center gap-0.5 text-[11px] text-muted-foreground">
                                  <Clock className="size-3" />
                                  seq {step.seq}
                                </span>
                              </div>

                              <div className="flex items-center gap-1">
                                {!loaded && sessionId && !isForgeStepActive(step.status) && (
                                  <Button
                                    type="button"
                                    variant="outline"
                                    size="xs"
                                    disabled={loadingThis}
                                    onClick={() => void hydrateStep(sessionId, step.id)}
                                  >
                                    {loadingThis ? (
                                      <Loader2 className="size-3 animate-spin" />
                                    ) : null}
                                    <span>
                                      {loadingThis
                                        ? t("history.loadingContent")
                                        : t("history.loadContent")}
                                    </span>
                                  </Button>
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
                                  <span>
                                    {expanded ? t("history.hideDetail") : t("history.viewDetail")}
                                  </span>
                                </Button>
                              </div>
                            </div>

                            {errLabel && (
                              <p className="break-words text-destructive">{errLabel}</p>
                            )}

                            {expanded && (
                              <div className="space-y-2 rounded-lg border bg-background/70 p-2.5">
                                <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-muted-foreground">
                                  {step.model && (
                                    <span>
                                      {describeTrialModel(step.model, settings, "")}
                                    </span>
                                  )}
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
                                  {receiptStatus !== "not_applicable" && (
                                    <span>{receiptLabel}</span>
                                  )}
                                </div>

                                {step.output?.text ? (
                                  <div className="space-y-1">
                                    <div className="font-medium text-muted-foreground">
                                      {t("history.rawOutput")}
                                    </div>
                                    <pre className="max-h-64 overflow-auto whitespace-pre-wrap break-words rounded-md border bg-muted/30 p-2 font-mono text-[11px] leading-relaxed select-text">
                                      {step.output.text}
                                    </pre>
                                  </div>
                                ) : loadingThis ? (
                                  <p className="flex items-center gap-1.5 text-muted-foreground">
                                    <Loader2 className="size-3 animate-spin" />
                                    <span>{t("history.loadingContent")}</span>
                                  </p>
                                ) : null}
                              </div>
                            )}
                          </div>
                        );
                      })}
                    </div>
                  )}
                </div>
              )}

              {/* Narrow-screen quick return to 9-grid */}
              {!isWide && showBackToGrid && (
                <div className="sticky bottom-3 flex justify-end pointer-events-none">
                  <Button
                    type="button"
                    size="sm"
                    variant="secondary"
                    className="pointer-events-auto shadow-md"
                    onClick={scrollToGrid}
                  >
                    <ArrowUp className="size-3.5" />
                    <span>{t("nav.backToGrid")}</span>
                  </Button>
                </div>
              )}
            </section>
          </div>
        </div>
      </div>

      {/* Pre-Run Preview Dialog (request count, target models, actual inputs) */}
      <Dialog
        open={previewModal !== null}
        onOpenChange={(open) => {
          if (!open) setPreviewModal(null);
        }}
      >
        <DialogContent className="flex max-h-[85dvh] max-w-2xl flex-col overflow-hidden">
          <DialogHeader>
            <DialogTitle>{t("preview.title")}</DialogTitle>
            <DialogDescription>
              {previewModal ? (
                <span className="flex flex-wrap items-center gap-2 pt-1">
                  <Badge variant="secondary">
                    {t("preview.requestCount", { count: previewModal.preview.count })}
                  </Badge>
                  {previewModal.preview.reusable > 0 && (
                    <Badge variant="outline">
                      {t("preview.reusableCount", { count: previewModal.preview.reusable })}
                    </Badge>
                  )}
                </span>
              ) : null}
            </DialogDescription>
          </DialogHeader>

          {previewModal && (
            <div className="min-h-0 flex-1 space-y-3 overflow-y-auto pr-1 text-xs">
              {previewModal.preview.count > previewModal.preview.requests.length && (
                <p className="text-muted-foreground">{t("preview.followUp")}</p>
              )}
              {previewModal.preview.models.length > 0 && (
                <div className="space-y-1">
                  <div className="font-semibold text-muted-foreground">
                    {t("preview.targetModels")}
                  </div>
                  <div className="flex flex-wrap gap-1.5">
                    {previewModal.preview.models.map((m, idx) => (
                      <Badge key={idx} variant="outline">
                        {describeTrialModel(m, settings, t("models.summaryDefault"))}
                      </Badge>
                    ))}
                  </div>
                </div>
              )}

              {previewModal.preview.pending.length > 0 && (
                <div
                  role="alert"
                  className="space-y-1 rounded-lg border border-amber-500/45 bg-amber-500/10 p-3 text-amber-950 dark:text-amber-100"
                >
                  <div className="font-semibold">{t("preview.pendingTitle")}</div>
                  <ul className="list-disc space-y-0.5 pl-4">
                    {previewModal.preview.pending.map((item, idx) => (
                      <li key={idx} className="break-words">
                        {formatForgeErrorCode(item, t) ?? item}
                      </li>
                    ))}
                  </ul>
                </div>
              )}

              {previewModal.preview.requests.length === 0 ? (
                <p className="rounded-lg border bg-muted/30 p-3 text-muted-foreground">
                  {t("preview.emptyInputs")}
                </p>
              ) : (
                <div className="space-y-2">
                  <div className="font-semibold text-muted-foreground">
                    {t("preview.inputsTitle", { count: previewModal.preview.requests.length })}
                  </div>
                  {previewModal.preview.requests.map((req, idx) => (
                    <details
                      key={`${req.questionId}-${idx}`}
                      open={idx === 0}
                      className="rounded-lg border bg-card/70"
                    >
                      <summary className="cursor-pointer px-3 py-2 font-medium">
                        {t("preview.inputIndex", { index: idx + 1 })}
                        {req.questionId ? ` · ${t("preview.questionLabel", { id: req.questionId })}` : ""}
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
                  ))}
                </div>
              )}
            </div>
          )}

          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => setPreviewModal(null)}>
              {t("preview.close")}
            </Button>
            {previewModal && previewModal.preview.pending.length === 0 && (
              <Button
                type="button"
                disabled={commandBusy}
                onClick={() => {
                  const modal = previewModal;
                  setPreviewModal(null);
                  void executeCommand("runs", {
                    ...modal.sourceCmd,
                    previewHash: modal.preview.previewHash,
                  });
                }}
              >
                {t("preview.startWithPreview")}
              </Button>
            )}
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Unconfirmed Units Explicit Resend Confirmation Dialog */}
      <Dialog open={unconfirmedModalOpen} onOpenChange={setUnconfirmedModalOpen}>
        <DialogContent className="max-w-lg">
          <DialogHeader>
            <DialogTitle>{t("run.unconfirmedTitle")}</DialogTitle>
            <DialogDescription>{t("run.unconfirmedDesc")}</DialogDescription>
          </DialogHeader>

          <div className="max-h-64 space-y-2 overflow-y-auto py-1 text-xs">
            {(latestRunState?.unconfirmed ?? []).map((step) => {
              const checked = unconfirmedSelected.has(step.id);
              const kindLabel = t(`history.kind.${step.kind}`, { defaultValue: step.kind });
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
                    <div className="flex flex-wrap items-center gap-1.5 font-medium">
                      <span>{kindLabel}</span>
                      {step.taskId ? <span className="text-muted-foreground">#{step.taskId}</span> : null}
                      <span className="text-muted-foreground">
                        {t("history.attempt", { attempt: step.attempt })}
                      </span>
                    </div>
                    {step.errorCode ? (
                      <div className="text-muted-foreground">
                        {formatForgeErrorCode(step.errorCode, t)}
                      </div>
                    ) : null}
                  </div>
                </label>
              );
            })}

            <label className="flex cursor-pointer items-center gap-2 pt-1">
              <Checkbox
                checked={unconfirmedNonStream}
                onCheckedChange={(val) => setUnconfirmedNonStream(val === true)}
              />
              <span>{t("run.unconfirmedNonStream")}</span>
            </label>
          </div>

          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              onClick={() => setUnconfirmedModalOpen(false)}
            >
              {t("run.cancel")}
            </Button>
            <Button
              type="button"
              variant="destructive"
              disabled={commandBusy || unconfirmedSelected.size === 0 || !latestRunState}
              onClick={() => {
                if (!latestRunState) return;
                const ids = Array.from(unconfirmedSelected);
                setUnconfirmedModalOpen(false);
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
          </DialogFooter>
        </DialogContent>
      </Dialog>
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
    <div className="space-y-1.5 rounded-lg border bg-background p-2.5">
      <div className="font-semibold text-foreground">{heading}</div>
      <dl className="space-y-1">
        {rows.map(([label, value]) => (
          <div key={label} className="grid grid-cols-[72px_minmax(0,1fr)] gap-2">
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
