import { create } from "zustand";

import { createChatInputSlice } from "~/stores/slices/chat-input-slice";
import { createClockSlice } from "~/stores/slices/clock-slice";
import { createSettingsSlice } from "~/stores/slices/settings-slice";
import type { AppStoreState, Draft } from "~/stores/slices/types";

export const useAppStore = create<AppStoreState>()((...args) => ({
  ...createSettingsSlice(...args),
  ...createChatInputSlice(...args),
  ...createClockSlice(...args),
}));

export const useSettingsStore = useAppStore;
export const useChatInputStore = useAppStore;
export const useClockStore = useAppStore;

export type { AppStoreState, ChatInputSlice, ClockSlice, Draft, SettingsSlice } from "~/stores/slices/types";

const draftStores = ["drafts", "editors", "homeDraftKeys", "firstSends", "draftPositions"] as const;
type DraftStoreName = (typeof draftStores)[number];
type DraftStoreSnapshot = Pick<AppStoreState, DraftStoreName>;
export const DRAFT_STORAGE_DEBOUNCE_MS = 300;

function snapshotDraftStores(state: AppStoreState): DraftStoreSnapshot {
  return {
    drafts: state.drafts,
    editors: state.editors,
    homeDraftKeys: state.homeDraftKeys,
    firstSends: state.firstSends,
    draftPositions: state.draftPositions,
  };
}

function hasDeletedKey(before: Record<string, unknown>, after: Record<string, unknown>): boolean {
  for (const id in before) {
    if (!(id in after)) return true;
  }
  return false;
}

function shouldFlushDraftStorageImmediately(state: AppStoreState, previous: AppStoreState): boolean {
  if (previous.firstSends !== state.firstSends) return true;
  if (previous.drafts !== state.drafts) {
    if (hasDeletedKey(previous.drafts, state.drafts)) return true;
    for (const [id, draft] of Object.entries(state.drafts)) {
      if (previous.drafts[id] !== draft && (draft.pendingBindingSend || draft.recovery)) {
        return true;
      }
    }
  }
  if (previous.editors !== state.editors && hasDeletedKey(previous.editors, state.editors)) {
    return true;
  }
  if (
    previous.homeDraftKeys !== state.homeDraftKeys &&
    hasDeletedKey(previous.homeDraftKeys, state.homeDraftKeys)
  ) {
    return true;
  }
  return false;
}

// A send or withdrawal must wait for its own original, even if a newer edit is already writing.
const writes = new WeakMap<Draft, Promise<boolean>>();
export function draftWrite(id: string) {
  return writes.get(useAppStore.getState().drafts[id]) ?? Promise.resolve(typeof indexedDB === "undefined");
}

function storageErrorKind(error: unknown): "full" | "failed" {
  if (error && typeof error === "object") {
    const name = (error as { name?: unknown }).name;
    if (name === "QuotaExceededError") return "full";
    const message = (error as { message?: unknown }).message;
    if (typeof message === "string" && /quota|ENOSPC|storage.*full/i.test(message)) return "full";
  }
  return "failed";
}

export function connectDraftStorage(onError: () => void) {
  if (typeof indexedDB === "undefined") return;
  let active = true;
  let db: IDBDatabase | undefined;
  let unsubscribe: (() => void) | undefined;
  let flushTimer: ReturnType<typeof setTimeout> | null = null;
  let persisted: DraftStoreSnapshot | undefined;
  let removeLifecycleListeners: (() => void) | undefined;

  const cancelFlushTimer = () => {
    if (flushTimer !== null) {
      clearTimeout(flushTimer);
      flushTimer = null;
    }
  };

  const failed = (error?: unknown) => {
    if (!active) return;
    const hadError = useAppStore.getState().draftStorageError !== null;
    useAppStore.setState({ draftsReady: true, draftStorageError: storageErrorKind(error) });
    if (!hadError) onError();
  };

  const flushNow = () => {
    cancelFlushTimer();
    if (!active || !db || !persisted) return;
    const state = useAppStore.getState();
    const changed = draftStores.filter((name) => persisted![name] !== state[name]);
    if (!changed.length) return;
    const baseline = persisted;
    persisted = snapshotDraftStores(state);
    let finish: ((success: boolean) => void) | undefined;
    let writing: Promise<boolean> | undefined;
    try {
      const tx = db.transaction(changed, "readwrite");
      tx.onabort = () => {
        finish?.(false);
        failed(tx.error);
      };
      tx.oncomplete = () => {
        finish?.(true);
        if (active && useAppStore.getState().draftStorageError !== null) {
          useAppStore.setState({ draftStorageError: null });
        }
      };
      for (const name of changed) {
        const store = tx.objectStore(name);
        const before = baseline[name];
        const current = state[name];
        for (const id in before) if (!(id in current)) store.delete(id);
        for (const [id, value] of Object.entries(current)) {
          if (before[id] === value) continue;
          if (name === "drafts") {
            const draft = state.drafts[id];
            if (draft.pendingBindingSend || draft.recovery) {
              writing ??= new Promise((resolve) => {
                finish = resolve;
              });
              writes.set(draft, writing);
            }
          }
          store.put(value, id);
        }
      }
    } catch (error) {
      persisted = baseline;
      finish?.(false);
      failed(error);
    }
  };

  const opening = indexedDB.open("rikkihub-conversation-drafts", 1);
  opening.onupgradeneeded = () => {
    for (const name of draftStores) opening.result.createObjectStore(name);
  };
  opening.onerror = () => failed(opening.error);
  opening.onblocked = () => failed();
  opening.onsuccess = () => {
    db = opening.result;
    if (!active) { db.close(); return; }
    const transaction = db.transaction([...draftStores]);
    const restored = new Map<string, Record<string, unknown>>();
    for (const name of draftStores) {
      const entries: Record<string, unknown> = {};
      restored.set(name, entries);
      const query = transaction.objectStore(name).openCursor();
      query.onsuccess = () => {
        const cursor = query.result;
        if (!cursor) return;
        entries[String(cursor.key)] = cursor.value;
        cursor.continue();
      };
    }
    transaction.onabort = () => failed(transaction.error);
    transaction.oncomplete = () => {
      if (!active) return;
      useAppStore.setState(state => ({
        ...Object.fromEntries(draftStores.map(name => [name, { ...restored.get(name), ...state[name] }])),
        draftsReady: true,
        draftStorageError: null,
      }));
      persisted = snapshotDraftStores(useAppStore.getState());
      const onVisibilityChange = () => {
        if (typeof document !== "undefined" && document.visibilityState === "hidden") {
          flushNow();
        }
      };
      const onPageFlush = () => flushNow();
      if (typeof document !== "undefined") {
        document.addEventListener("visibilitychange", onVisibilityChange);
      }
      if (typeof window !== "undefined") {
        window.addEventListener("pagehide", onPageFlush);
        window.addEventListener("beforeunload", onPageFlush);
      }
      removeLifecycleListeners = () => {
        if (typeof document !== "undefined") {
          document.removeEventListener("visibilitychange", onVisibilityChange);
        }
        if (typeof window !== "undefined") {
          window.removeEventListener("pagehide", onPageFlush);
          window.removeEventListener("beforeunload", onPageFlush);
        }
      };
      unsubscribe = useAppStore.subscribe((state, previous) => {
        const changed = draftStores.filter(name => previous[name] !== state[name]);
        if (!changed.length) return;
        if (shouldFlushDraftStorageImmediately(state, previous)) {
          flushNow();
          return;
        }
        cancelFlushTimer();
        flushTimer = setTimeout(flushNow, DRAFT_STORAGE_DEBOUNCE_MS);
      });
    };
  };
  return () => {
    flushNow();
    cancelFlushTimer();
    removeLifecycleListeners?.();
    active = false;
    unsubscribe?.();
    db?.close();
  };
}
