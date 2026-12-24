import { useAppStore } from "~/stores/app-store";
import type { AppStoreState } from "~/stores/slices/types";

export const DESKTOP_DRAFT_SCOPES = [
  "drafts",
  "editors",
  "homeDraftKeys",
  "firstSends",
  "draftPositions",
  "readingPositions",
] as const;

export type DesktopDraftScope = (typeof DESKTOP_DRAFT_SCOPES)[number];

export interface DesktopDraftUpsert {
  scope: DesktopDraftScope;
  key: string;
  payload: unknown;
}

export interface DesktopDraftDelete {
  scope: DesktopDraftScope;
  key: string;
}

export interface DesktopDraftBatchRequest {
  upserts: DesktopDraftUpsert[];
  deletes: DesktopDraftDelete[];
}

export type DesktopDraftsSnapshot = Record<DesktopDraftScope, Record<string, unknown>>;

export interface DesktopDraftSyncStore {
  getState: () => Pick<AppStoreState, DesktopDraftScope | "draftsReady" | "draftStorageError">;
  setState: (
    partial:
      | Partial<Pick<AppStoreState, DesktopDraftScope | "draftsReady" | "draftStorageError">>
      | ((
          state: Pick<AppStoreState, DesktopDraftScope | "draftsReady" | "draftStorageError">,
        ) => Partial<Pick<AppStoreState, DesktopDraftScope | "draftsReady" | "draftStorageError">>),
  ) => void;
  subscribe: (
    listener: (
      state: Pick<AppStoreState, DesktopDraftScope | "draftsReady" | "draftStorageError">,
      previous: Pick<AppStoreState, DesktopDraftScope | "draftsReady" | "draftStorageError">,
    ) => void,
  ) => () => void;
}

export interface DesktopDraftSyncOptions {
  endpoint?: string;
  debounceMs?: number;
  fetchImpl?: typeof fetch;
  store?: DesktopDraftSyncStore;
  windowTarget?: Pick<EventTarget, "addEventListener" | "removeEventListener"> | null;
  documentTarget?:
    | (Pick<EventTarget, "addEventListener" | "removeEventListener"> & {
        readonly visibilityState?: DocumentVisibilityState;
      })
    | null;
}

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  return Boolean(value) && typeof value === "object" && !Array.isArray(value);
}

export function parseDesktopDraftsSnapshot(raw: unknown): DesktopDraftsSnapshot {
  const source =
    isPlainRecord(raw) && isPlainRecord(raw.scopes) ? raw.scopes : isPlainRecord(raw) ? raw : {};
  const result = {} as DesktopDraftsSnapshot;
  for (const scope of DESKTOP_DRAFT_SCOPES) {
    const entries = source[scope];
    result[scope] = isPlainRecord(entries) ? { ...entries } : {};
  }
  return result;
}

const DEFAULT_DEBOUNCE_MS = 250;
const DEFAULT_ENDPOINT = "/api/desktop/drafts";

export function connectDesktopDraftStorage(
  onError: () => void,
  options: DesktopDraftSyncOptions = {},
): () => void {
  const endpoint = options.endpoint ?? DEFAULT_ENDPOINT;
  const debounceMs = options.debounceMs ?? DEFAULT_DEBOUNCE_MS;
  const fetchImpl = options.fetchImpl ?? (typeof fetch !== "undefined" ? fetch.bind(globalThis) : undefined);
  const store: DesktopDraftSyncStore = options.store ?? useAppStore;
  const win = options.windowTarget !== undefined ? options.windowTarget : typeof window !== "undefined" ? window : null;
  const doc = options.documentTarget !== undefined ? options.documentTarget : typeof document !== "undefined" ? document : null;

  if (!fetchImpl) {
    store.setState({ draftsReady: true, draftStorageError: null });
    return () => {};
  }

  let active = true;
  let hydrated = false;
  let isHiding = false;
  let debounceTimer: ReturnType<typeof setTimeout> | null = null;
  let inFlightWrite: Promise<void> = Promise.resolve();
  let unsubscribe: (() => void) | undefined;
  const abortController = new AbortController();

  const pendingUpserts = new Map<string, DesktopDraftUpsert>();
  const pendingDeletes = new Map<string, DesktopDraftDelete>();

  const entryId = (scope: DesktopDraftScope, key: string) => `${scope}\0${key}`;

  const reportError = () => {
    if (!active) return;
    const hadError = store.getState().draftStorageError !== null;
    store.setState({ draftsReady: true, draftStorageError: "failed" });
    if (!hadError) onError();
  };

  const clearTimer = () => {
    if (debounceTimer !== null) {
      clearTimeout(debounceTimer);
      debounceTimer = null;
    }
  };

  const takePendingBatch = (): DesktopDraftBatchRequest | null => {
    if (pendingUpserts.size === 0 && pendingDeletes.size === 0) return null;
    const batch: DesktopDraftBatchRequest = {
      upserts: Array.from(pendingUpserts.values()),
      deletes: Array.from(pendingDeletes.values()),
    };
    pendingUpserts.clear();
    pendingDeletes.clear();
    return batch;
  };

  const requeueFailedBatch = (batch: DesktopDraftBatchRequest) => {
    for (const item of batch.upserts) {
      const id = entryId(item.scope, item.key);
      if (!pendingUpserts.has(id) && !pendingDeletes.has(id)) {
        pendingUpserts.set(id, item);
      }
    }
    for (const item of batch.deletes) {
      const id = entryId(item.scope, item.key);
      if (!pendingUpserts.has(id) && !pendingDeletes.has(id)) {
        pendingDeletes.set(id, item);
      }
    }
  };

  const flushKeepalive = () => {
    clearTimer();
    const batch = takePendingBatch();
    if (!batch) return;
    const body = JSON.stringify(batch);
    try {
      const result = fetchImpl(endpoint, {
        method: "PUT",
        keepalive: true,
        credentials: "same-origin",
        headers: { "Content-Type": "application/json" },
        body,
      });
      void Promise.resolve(result)
        .then((response) => {
          if (!response.ok && active) {
            requeueFailedBatch(batch);
          }
        })
        .catch(() => {
          if (active) requeueFailedBatch(batch);
        });
    } catch {
      if (active) requeueFailedBatch(batch);
    }
  };

  const flushDebounced = () => {
    clearTimer();
    const batch = takePendingBatch();
    if (!batch) return;
    inFlightWrite = inFlightWrite.then(async () => {
      if (!active) return;
      try {
        const response = await fetchImpl(endpoint, {
          method: "PUT",
          credentials: "same-origin",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(batch),
        });
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        if (active && store.getState().draftStorageError !== null) {
          store.setState({ draftStorageError: null });
        }
      } catch {
        if (!active) return;
        requeueFailedBatch(batch);
        reportError();
      }
    });
  };

  const scheduleFlush = () => {
    clearTimer();
    debounceTimer = setTimeout(flushDebounced, debounceMs);
  };

  const collectDiff = (
    state: Pick<AppStoreState, DesktopDraftScope>,
    previous: Pick<AppStoreState, DesktopDraftScope>,
  ): boolean => {
    let changed = false;
    for (const scope of DESKTOP_DRAFT_SCOPES) {
      const before = previous[scope] as Record<string, unknown>;
      const current = state[scope] as Record<string, unknown>;
      if (before === current) continue;
      for (const key in before) {
        if (!(key in current)) {
          const id = entryId(scope, key);
          pendingUpserts.delete(id);
          pendingDeletes.set(id, { scope, key });
          changed = true;
        }
      }
      for (const [key, value] of Object.entries(current)) {
        if (before[key] === value) continue;
        const id = entryId(scope, key);
        pendingDeletes.delete(id);
        pendingUpserts.set(id, { scope, key, payload: value });
        changed = true;
      }
    }
    return changed;
  };

  const onPageHide = () => {
    isHiding = true;
    flushKeepalive();
  };
  const onPageShow = () => {
    isHiding = false;
  };
  const onVisibilityChange = () => {
    if (doc?.visibilityState === "hidden") {
      isHiding = true;
      flushKeepalive();
    } else {
      isHiding = false;
    }
  };

  win?.addEventListener("pagehide", onPageHide);
  win?.addEventListener("pageshow", onPageShow);
  doc?.addEventListener("visibilitychange", onVisibilityChange);

  const attachSubscriber = () => {
    unsubscribe = store.subscribe((state, previous) => {
      if (!active || !hydrated) return;
      if (!collectDiff(state, previous)) return;
      if (isHiding || doc?.visibilityState === "hidden") {
        flushKeepalive();
      } else {
        scheduleFlush();
      }
    });
  };

  void (async () => {
    try {
      const response = await fetchImpl(endpoint, {
        method: "GET",
        cache: "no-store",
        credentials: "same-origin",
        signal: abortController.signal,
      });
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      const payload: unknown = await response.json();
      if (!active) return;
      const restored = parseDesktopDraftsSnapshot(payload);
      let preHydrationDiff = false;
      store.setState((state) => {
        const merged = {} as Record<DesktopDraftScope, Record<string, unknown>>;
        for (const scope of DESKTOP_DRAFT_SCOPES) {
          const localEntries = state[scope] as Record<string, unknown>;
          for (const [key, value] of Object.entries(localEntries)) {
            if (restored[scope][key] !== value) {
              const id = entryId(scope, key);
              pendingDeletes.delete(id);
              pendingUpserts.set(id, { scope, key, payload: value });
              preHydrationDiff = true;
            }
          }
          merged[scope] = { ...restored[scope], ...localEntries };
        }
        return {
          ...(merged as Pick<AppStoreState, DesktopDraftScope>),
          draftsReady: true,
          draftStorageError: null,
        };
      });
      hydrated = true;
      attachSubscriber();
      if (preHydrationDiff) {
        if (isHiding || doc?.visibilityState === "hidden") flushKeepalive();
        else scheduleFlush();
      }
    } catch {
      if (!active || abortController.signal.aborted) return;
      hydrated = true;
      attachSubscriber();
      reportError();
    }
  })();

  return () => {
    active = false;
    clearTimer();
    abortController.abort();
    unsubscribe?.();
    win?.removeEventListener("pagehide", onPageHide);
    win?.removeEventListener("pageshow", onPageShow);
    doc?.removeEventListener("visibilitychange", onVisibilityChange);
  };
}
