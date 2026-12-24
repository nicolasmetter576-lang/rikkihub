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
  const failed = (error?: unknown) => {
    if (!active) return;
    const hadError = useAppStore.getState().draftStorageError !== null;
    useAppStore.setState({ draftsReady: true, draftStorageError: storageErrorKind(error) });
    if (!hadError) onError();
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
      unsubscribe = useAppStore.subscribe((state, previous) => {
        const changed = draftStores.filter(name => previous[name] !== state[name]);
        if (!changed.length) return;
        let finish: ((success: boolean) => void) | undefined;
        let writing: Promise<boolean> | undefined;
        try {
          const tx = db!.transaction(changed, "readwrite");
          tx.onabort = () => { finish?.(false); failed(tx.error); };
          tx.oncomplete = () => {
            finish?.(true);
            if (active && useAppStore.getState().draftStorageError !== null) {
              useAppStore.setState({ draftStorageError: null });
            }
          };
          for (const name of changed) {
            const store = tx.objectStore(name);
            const before = previous[name];
            const current = state[name];
            for (const id in before) if (!(id in current)) store.delete(id);
            for (const [id, value] of Object.entries(current)) {
              if (before[id] === value) continue;
              if (name === "drafts") {
                const draft = state.drafts[id];
                if (draft.pendingBindingSend || draft.recovery) {
                  writing ??= new Promise(resolve => { finish = resolve; });
                  writes.set(draft, writing);
                }
              }
              store.put(value, id);
            }
          }
        } catch (error) { finish?.(false); failed(error); }
      });
    };
  };
  return () => { active = false; unsubscribe?.(); db?.close(); };
}
