import * as React from "react";
import { useQueryClient } from "@tanstack/react-query";
import { getPanelDraft, panelSession, setPanelDraft } from "~/hooks/use-panel-draft";
import {
  WEB_LOGOUT_EVENT,
  WEB_SESSION_CHANGED_EVENT,
  onWebAuthRequired,
} from "~/services/api";
import { useSettingsStore } from "~/stores";
import {
  acceptMonotonicJobSnapshot,
  distillApi,
  isDistillJobActive,
} from "./distill";
import type { DistillJob, DistillJobBrief } from "./distill-types";

export const DISTILL_QUERY_KEYS = {
  all: ["distill"] as const,
  styles: () => ["distill", "styles"] as const,
  style: (id: string) => ["distill", "style", id] as const,
  materials: (id: string) => ["distill", "materials", id] as const,
  capacity: (id: string, modelId: string | null, revision: number | null) =>
    ["distill", "capacity", id, modelId ?? "", revision ?? 0] as const,
  versions: (id: string) => ["distill", "versions", id] as const,
  candidates: (id: string) => ["distill", "candidates", id] as const,
  templates: () => ["distill", "templates"] as const,
  config: () => ["distill", "config"] as const,
  habitReference: () => ["distill", "habitReference"] as const,
  job: (id: string) => ["distill", "job", id] as const,
  ocrModel: () => ["distill", "ocr", "model"] as const,
  pdfState: (materialId: string) => ["distill", "pdf", materialId] as const,
  pdfPage: (materialId: string, pageNumber: number) =>
    ["distill", "pdf", materialId, "page", pageNumber] as const,
  selectionList: (styleId: string) => ["distill", "selection", "list", styleId] as const,
  selectionWork: (workId: string) => ["distill", "selection", "work", workId] as const,
  selectionReuse: (workId: string) => ["distill", "selection", "reuse", workId] as const,
  refineList: (styleId: string, materialId?: string | null) =>
    ["distill", "refine", "list", styleId, materialId ?? ""] as const,
  refineWork: (workId: string) => ["distill", "refine", "work", workId] as const,
};

const DRAFT_STYLE_KEY_PREFIX = "distill:draft-style:";
const LOCAL_DRAFT_PREFIX = "rikkihub:distill-local-draft:";
const LOGIN_MARKER_KEY = "rikkihub:panel-draft-login";
export const DISTILL_LOCAL_DRAFT_DEBOUNCE_MS = 350;

interface DistillLocalDraftEnvelope<T> {
  login: string;
  updatedAt: number;
  value: T;
}

interface PendingDistillLocalDraft {
  value: unknown;
  timer: ReturnType<typeof setTimeout> | null;
}

const inMemoryFallbackDrafts = new Map<string, unknown>();
const pendingDistillLocalDrafts = new Map<string, PendingDistillLocalDraft>();
const lastPersistedLocalDraftPayload = new Map<string, string>();
const lastPersistedLocalDraftRef = new Map<string, unknown>();

function clearPendingDistillLocalDraft(key: string): void {
  const existing = pendingDistillLocalDrafts.get(key);
  if (!existing) return;
  if (existing.timer !== null) clearTimeout(existing.timer);
  pendingDistillLocalDrafts.delete(key);
}

function cancelAllPendingDistillLocalDrafts(): void {
  for (const entry of pendingDistillLocalDrafts.values()) {
    if (entry.timer !== null) clearTimeout(entry.timer);
  }
  pendingDistillLocalDrafts.clear();
}

function currentLoginMarker(): string {
  if (typeof window === "undefined") return "";
  try {
    return window.localStorage.getItem(LOGIN_MARKER_KEY) ?? "";
  } catch {
    return "";
  }
}

export function clearAllDistillLocalDrafts(): void {
  cancelAllPendingDistillLocalDrafts();
  lastPersistedLocalDraftPayload.clear();
  lastPersistedLocalDraftRef.clear();
  inMemoryFallbackDrafts.clear();
  if (typeof window === "undefined") return;
  for (const name of ["localStorage", "sessionStorage"] as const) {
    try {
      const store = window[name];
      for (let idx = store.length - 1; idx >= 0; idx -= 1) {
        const k = store.key(idx);
        if (k?.startsWith(LOCAL_DRAFT_PREFIX)) {
          store.removeItem(k);
        }
      }
    } catch {
      /* Storage unavailable. */
    }
  }
}

if (typeof window !== "undefined") {
  let observedMarker = currentLoginMarker();
  onWebAuthRequired(() => clearAllDistillLocalDrafts());
  window.addEventListener(WEB_LOGOUT_EVENT, () => clearAllDistillLocalDrafts());
  window.addEventListener(WEB_SESSION_CHANGED_EVENT, () => clearAllDistillLocalDrafts());
  window.addEventListener("pagehide", () => flushDistillLocalDraft());
  window.addEventListener("beforeunload", () => flushDistillLocalDraft());
  if (typeof document !== "undefined") {
    document.addEventListener("visibilitychange", () => {
      if (document.visibilityState === "hidden") flushDistillLocalDraft();
    });
  }
  window.addEventListener("storage", (event) => {
    if (event.key === LOGIN_MARKER_KEY) {
      const next = currentLoginMarker();
      if (next !== observedMarker) {
        observedMarker = next;
        clearAllDistillLocalDrafts();
      }
    }
  });
}

export function readDistillLocalDraft<T>(key: string): T | undefined {
  if (!key) return undefined;
  if (inMemoryFallbackDrafts.has(key)) return inMemoryFallbackDrafts.get(key) as T;
  if (typeof window === "undefined") return undefined;
  try {
    const raw = window.sessionStorage.getItem(LOCAL_DRAFT_PREFIX + key);
    if (!raw) return undefined;
    const parsed = JSON.parse(raw) as Partial<DistillLocalDraftEnvelope<T>>;
    return parsed.login === currentLoginMarker() ? parsed.value : undefined;
  } catch {
    return undefined;
  }
}

function persistDistillLocalDraftNow(
  key: string,
  value: unknown,
  dedupe: boolean,
): void {
  if (typeof window === "undefined") return;
  try {
    const storageKey = LOCAL_DRAFT_PREFIX + key;
    if (value === undefined) {
      lastPersistedLocalDraftPayload.delete(key);
      lastPersistedLocalDraftRef.delete(key);
      window.sessionStorage.removeItem(storageKey);
      return;
    }
    const login = currentLoginMarker();
    const serializedValue = JSON.stringify(value);
    const payloadSignature = `${login}\0${serializedValue}`;
    if (dedupe && lastPersistedLocalDraftPayload.get(key) === payloadSignature) {
      lastPersistedLocalDraftRef.set(key, value);
      return;
    }
    window.sessionStorage.setItem(
      storageKey,
      JSON.stringify({
        login,
        updatedAt: Date.now(),
        value,
      } satisfies DistillLocalDraftEnvelope<unknown>),
    );
    lastPersistedLocalDraftPayload.set(key, payloadSignature);
    lastPersistedLocalDraftRef.set(key, value);
  } catch {
    // Keep the last successful copy and the latest in-memory value.
  }
}

// These panels may contain a complete manuscript or recipe. Only scoped Forge records
// have a cross-window recovery protocol, so other work stays in the signed-in tab.
export function writeDistillLocalDraft<T>(key: string, value: T | undefined): void {
  if (!key) return;
  clearPendingDistillLocalDraft(key);
  if (value === undefined) inMemoryFallbackDrafts.delete(key);
  else inMemoryFallbackDrafts.set(key, value);
  persistDistillLocalDraftNow(key, value, false);
}

export function scheduleDistillLocalDraft<T>(
  key: string,
  value: T | undefined,
  delayMs = DISTILL_LOCAL_DRAFT_DEBOUNCE_MS,
): void {
  if (!key) return;
  if (value === undefined) {
    writeDistillLocalDraft(key, undefined);
    return;
  }
  inMemoryFallbackDrafts.set(key, value);
  if (
    !pendingDistillLocalDrafts.has(key) &&
    lastPersistedLocalDraftRef.has(key) &&
    Object.is(lastPersistedLocalDraftRef.get(key), value)
  ) {
    return;
  }
  clearPendingDistillLocalDraft(key);
  const timer = setTimeout(() => {
    flushDistillLocalDraft(key);
  }, delayMs);
  pendingDistillLocalDrafts.set(key, { value, timer });
}

export function flushDistillLocalDraft(key?: string): boolean {
  if (key !== undefined) {
    const entry = pendingDistillLocalDrafts.get(key);
    if (!entry) return false;
    clearPendingDistillLocalDraft(key);
    persistDistillLocalDraftNow(key, entry.value, true);
    return true;
  }
  if (pendingDistillLocalDrafts.size === 0) return false;
  const entries = Array.from(pendingDistillLocalDrafts.entries());
  cancelAllPendingDistillLocalDrafts();
  for (const [entryKey, entry] of entries) {
    persistDistillLocalDraftNow(entryKey, entry.value, true);
  }
  return true;
}

export function clearDistillLocalDraft(key: string): void {
  writeDistillLocalDraft(key, undefined);
}

/**
 * Registers a `beforeunload` warning whenever `active` is true so unsaved edits
 * are not silently discarded when closing or reloading a browser tab.
 */
export function useBeforeUnloadGuard(active: boolean): void {
  React.useEffect(() => {
    if (!active || typeof window === "undefined") return;
    const onBeforeUnload = (event: BeforeUnloadEvent) => {
      event.preventDefault();
      event.returnValue = "";
    };
    window.addEventListener("beforeunload", onBeforeUnload);
    return () => window.removeEventListener("beforeunload", onBeforeUnload);
  }, [active]);
}

export function useDistillMediaQuery(query: string): boolean {
  const [matches, setMatches] = React.useState(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") {
      return false;
    }
    return window.matchMedia(query).matches;
  });

  React.useEffect(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") return;
    const media = window.matchMedia(query);
    const update = () => setMatches(media.matches);
    update();
    if (typeof media.addEventListener === "function") {
      media.addEventListener("change", update);
      return () => media.removeEventListener("change", update);
    }
    media.addListener(update);
    return () => media.removeListener(update);
  }, [query]);

  return matches;
}

export function getCreatedStyleIdForDraft(draftId: string | null | undefined): string | null {
  if (!draftId) return null;
  const saved = getPanelDraft<string>(DRAFT_STYLE_KEY_PREFIX + draftId, { persist: true });
  return typeof saved === "string" && saved.length > 0 ? saved : null;
}

export function rememberCreatedStyleForDraft(draftId: string | null | undefined, styleId: string): void {
  if (!draftId || !styleId) return;
  setPanelDraft<string>(DRAFT_STYLE_KEY_PREFIX + draftId, styleId, {
    persist: true,
    expectedSession: panelSession(),
  });
}

const POLL_BASE_MS = 1_500;
const POLL_MAX_BACKOFF_MS = 8_000;

function isDocumentVisible(): boolean {
  return typeof document === "undefined" || document.visibilityState === "visible";
}

function isBrowserOnline(): boolean {
  return typeof navigator === "undefined" || navigator.onLine !== false;
}

export interface UseDistillJobPollingOptions {
  /** Must be `isDistillAvailable(settings)` so legacy/desktop hosts never poll. */
  enabled: boolean;
  jobId: string | null | undefined;
  initialJob?: DistillJob | null;
  initialBrief?: DistillJobBrief | null;
  onJobSnapshot?: (job: DistillJob) => void;
  onTerminal?: (job: DistillJob) => void;
  /** Called on reconnect / visibility return / session change so caller re-reads draftId & jobId via GET. */
  onReconnect?: () => void;
}

export interface UseDistillJobPollingResult {
  job: DistillJob | null;
  isPolling: boolean;
  reconnecting: boolean;
  pollError: unknown;
  applyJobSnapshot: (incoming: DistillJob) => DistillJob;
  refreshNow: () => Promise<DistillJob | null>;
}

/**
 * Active-job polling & reconnect hook (H1 shared contract for H2/H3/library):
 * - Polls `GET /api/distill/jobs/{id}` ONLY while `enabled`, `document.visibilityState === "visible"`,
 *   online, and the job is active (`queued` / `running` / `pausing` / `stopping`).
 * - Stops immediately once a non-active state arrives (`completed`, `partial`, `truncated`,
 *   `failed`, `stopped`, `paused`, `needs_verification`).
 * - Rejects lower `(attempt, seq)` snapshots and ignores stale in-flight responses after `jobId` changes.
 * - On visibility restore (hidden -> visible), network reconnect, web session change, or settings
 *   SSE recovery, re-reads snapshots via GET even when idle and NEVER auto-resends POST.
 */
export function useDistillJobPolling({
  enabled,
  jobId,
  initialJob = null,
  initialBrief = null,
  onJobSnapshot,
  onTerminal,
  onReconnect,
}: UseDistillJobPollingOptions): UseDistillJobPollingResult {
  const settingsStatus = useSettingsStore((state) => state.settingsStatus);
  const queryClient = useQueryClient();

  const [job, setJob] = React.useState<DistillJob | null>(() =>
    initialJob && (!jobId || initialJob.id === jobId) ? initialJob : null,
  );
  const [isPolling, setIsPolling] = React.useState(false);
  const [reconnecting, setReconnecting] = React.useState(false);
  const [pollError, setPollError] = React.useState<unknown>(null);

  const activeJobIdRef = React.useRef<string | null>(jobId ?? null);
  activeJobIdRef.current = jobId ?? null;
  const jobRef = React.useRef<DistillJob | null>(job);
  jobRef.current = job;
  const refreshControllerRef = React.useRef<AbortController | null>(null);
  const onJobSnapshotRef = React.useRef(onJobSnapshot);
  onJobSnapshotRef.current = onJobSnapshot;
  const onTerminalRef = React.useRef(onTerminal);
  onTerminalRef.current = onTerminal;
  const onReconnectRef = React.useRef(onReconnect);
  onReconnectRef.current = onReconnect;

  const applyJobSnapshot = React.useCallback(
    (incoming: DistillJob): DistillJob => {
      const cached = queryClient.getQueryData<DistillJob>(DISTILL_QUERY_KEYS.job(incoming.id));
      const cacheMerged = acceptMonotonicJobSnapshot(cached, incoming);
      if (cacheMerged !== cached) {
        queryClient.setQueryData(DISTILL_QUERY_KEYS.job(cacheMerged.id), cacheMerged);
      }

      if (activeJobIdRef.current !== incoming.id) {
        return cacheMerged;
      }

      const previous = jobRef.current && jobRef.current.id === incoming.id ? jobRef.current : null;
      const merged = acceptMonotonicJobSnapshot(previous, cacheMerged);
      if (merged !== previous) {
        jobRef.current = merged;
        setJob(merged);
        onJobSnapshotRef.current?.(merged);
        if (
          (!previous || isDistillJobActive(previous.status)) &&
          !isDistillJobActive(merged.status)
        ) {
          onTerminalRef.current?.(merged);
        }
      }
      return merged;
    },
    [queryClient],
  );

  React.useEffect(() => {
    refreshControllerRef.current?.abort();
    refreshControllerRef.current = null;

    if (!jobId) {
      jobRef.current = null;
      setJob(null);
      setIsPolling(false);
      setPollError(null);
      return;
    }

    const cached = queryClient.getQueryData<DistillJob>(DISTILL_QUERY_KEYS.job(jobId)) ?? null;
    const candidate =
      initialJob && initialJob.id === jobId
        ? acceptMonotonicJobSnapshot(cached, initialJob)
        : cached;

    if (jobRef.current && jobRef.current.id !== jobId) {
      jobRef.current = candidate;
      setJob(candidate);
      setPollError(null);
    } else if (candidate) {
      applyJobSnapshot(candidate);
    }
  }, [applyJobSnapshot, initialJob, jobId, queryClient]);

  const refreshNow = React.useCallback(async (): Promise<DistillJob | null> => {
    const targetJobId = activeJobIdRef.current;
    if (!enabled || !targetJobId) return null;

    refreshControllerRef.current?.abort();
    const controller = new AbortController();
    refreshControllerRef.current = controller;

    try {
      const fetched = await distillApi.getJob(targetJobId, { signal: controller.signal });
      if (controller.signal.aborted || activeJobIdRef.current !== targetJobId) {
        return null;
      }
      setPollError(null);
      setReconnecting(false);
      return applyJobSnapshot(fetched);
    } catch (error) {
      if (
        controller.signal.aborted ||
        activeJobIdRef.current !== targetJobId ||
        (error instanceof Error && error.name === "AbortError")
      ) {
        return null;
      }
      setPollError(error);
      setReconnecting(false);
      return null;
    } finally {
      if (refreshControllerRef.current === controller) {
        refreshControllerRef.current = null;
      }
    }
  }, [applyJobSnapshot, enabled]);

  React.useEffect(() => {
    return () => {
      refreshControllerRef.current?.abort();
      refreshControllerRef.current = null;
    };
  }, []);

  // Re-read GET snapshots on visibility restore (hidden -> visible), online, session change, or SSE recovery,
  // even when no active job is currently polling. Never auto-resends POST.
  const triggerReconnectRefresh = React.useCallback(() => {
    if (!enabled || !isDocumentVisible() || !isBrowserOnline()) return;
    setReconnecting(true);
    onReconnectRef.current?.();
    if (activeJobIdRef.current) {
      void refreshNow();
    } else {
      setReconnecting(false);
    }
  }, [enabled, refreshNow]);

  React.useEffect(() => {
    if (!enabled) return;
    let wasHidden = !isDocumentVisible();

    const handleVisibilityChange = () => {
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

    const handleResumeEvent = () => {
      triggerReconnectRefresh();
    };

    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", handleVisibilityChange);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", handleResumeEvent);
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, handleResumeEvent);
    }

    return () => {
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", handleVisibilityChange);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", handleResumeEvent);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, handleResumeEvent);
      }
    };
  }, [enabled, triggerReconnectRefresh]);

  const prevSettingsStatusRef = React.useRef(settingsStatus);
  React.useEffect(() => {
    const prev = prevSettingsStatusRef.current;
    prevSettingsStatusRef.current = settingsStatus;
    if (enabled && prev === "interrupted" && settingsStatus === "ready") {
      triggerReconnectRefresh();
    }
  }, [enabled, settingsStatus, triggerReconnectRefresh]);

  // Scoped current job snapshot for the requested jobId only (never leaks another style's job).
  const scopedJob = jobId && job && job.id === jobId ? job : null;

  // Known status from either full job or brief hint; hydrate once if only a brief is known.
  const needsInitialHydration = Boolean(enabled && jobId && scopedJob === null);
  const knownStatus =
    scopedJob !== null
      ? scopedJob.status
      : initialBrief && initialBrief.jobId === jobId
        ? initialBrief.status
        : null;

  React.useEffect(() => {
    if (!enabled || !jobId) {
      setIsPolling(false);
      return;
    }
    if (!needsInitialHydration && knownStatus !== null && !isDistillJobActive(knownStatus)) {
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
      const current = jobRef.current;
      if (current && current.id === jobId && !isDistillJobActive(current.status)) {
        setIsPolling(false);
        return;
      }

      const activeExpected = knownStatus === null || isDistillJobActive(knownStatus);
      if (activeExpected) {
        setIsPolling(true);
      }
      controller?.abort();
      controller = new AbortController();
      try {
        const fetched = await distillApi.getJob(jobId, { signal: controller.signal });
        if (cancelled || activeJobIdRef.current !== jobId) return;
        consecutiveFailures = 0;
        setPollError(null);
        setReconnecting(false);
        const latest = applyJobSnapshot(fetched);
        if (isDistillJobActive(latest.status)) {
          setIsPolling(true);
          scheduleNext(POLL_BASE_MS);
        } else {
          setIsPolling(false);
        }
      } catch (error) {
        if (cancelled || (error instanceof Error && error.name === "AbortError")) return;
        consecutiveFailures += 1;
        setPollError(error);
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

    const handleWake = () => {
      if (cancelled || !isDocumentVisible() || !isBrowserOnline()) {
        clearTimer();
        controller?.abort();
        setIsPolling(false);
        return;
      }
      clearTimer();
      void pollOnce();
    };

    const handleOffline = () => {
      clearTimer();
      controller?.abort();
      setIsPolling(false);
    };

    if (isDocumentVisible() && isBrowserOnline()) {
      void pollOnce();
    }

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
      setIsPolling(false);
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", handleWake);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", handleWake);
        window.removeEventListener("offline", handleOffline);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, handleWake);
      }
    };
  }, [applyJobSnapshot, enabled, jobId, knownStatus, needsInitialHydration]);

  return {
    job: scopedJob,
    isPolling,
    reconnecting,
    pollError,
    applyJobSnapshot,
    refreshNow,
  };
}
