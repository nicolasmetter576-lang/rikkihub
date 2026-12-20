import { create } from "zustand";

import { createChatInputSlice } from "~/stores/slices/chat-input-slice";
import { createClockSlice } from "~/stores/slices/clock-slice";
import { createSettingsSlice } from "~/stores/slices/settings-slice";
import type { AppStoreState } from "~/stores/slices/types";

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

export function connectDraftStorage(onError: () => void) {
  if (typeof indexedDB === "undefined") return;
  let active = true;
  let db: IDBDatabase | undefined;
  let unsubscribe: (() => void) | undefined;
  const failed = () => {
    if (!active) return;
    useAppStore.setState({ draftsReady: true });
    onError();
  };
  const opening = indexedDB.open("rikkihub-conversation-drafts", 1);
  opening.onupgradeneeded = () => {
    for (const name of draftStores) opening.result.createObjectStore(name);
  };
  opening.onerror = failed;
  opening.onblocked = failed;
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
    transaction.onabort = failed;
    transaction.oncomplete = () => {
      if (!active) return;
      useAppStore.setState(state => ({
        ...Object.fromEntries(draftStores.map(name => [name, { ...restored.get(name), ...state[name] }])),
        draftsReady: true,
      }));
      unsubscribe = useAppStore.subscribe((state, previous) => {
        const changed = draftStores.filter(name => previous[name] !== state[name]);
        if (!changed.length) return;
        try {
          const tx = db!.transaction(changed, "readwrite");
          tx.onabort = failed;
          for (const name of changed) {
            const store = tx.objectStore(name);
            const before = previous[name];
            const current = state[name];
            for (const id in before) if (!(id in current)) store.delete(id);
            for (const [id, value] of Object.entries(current)) if (before[id] !== value) store.put(value, id);
          }
        } catch { failed(); }
      });
    };
  };
  return () => { active = false; unsubscribe?.(); db?.close(); };
}
