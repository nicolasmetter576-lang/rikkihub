import { createId } from "@overlay/lib/id";
import * as React from "react";
import { create } from "zustand";
import { WEB_LOGOUT_EVENT, WEB_SESSION_CHANGED_EVENT, onWebAuthRequired } from "~/services/api";

const STORAGE_PREFIX = "rikkihub:panel-draft:";
const LOGIN_KEY = "rikkihub:panel-draft-login";

interface PersistedEnvelope {
  login?: string;
  value?: unknown;
}

function loginMarker(): string {
  if (typeof window === "undefined") return "";
  try {
    return window.localStorage.getItem(LOGIN_KEY) ?? "";
  } catch {
    return "";
  }
}

function rotateLoginMarker(): string {
  if (typeof window === "undefined") return "";
  const next = createId();
  try {
    window.localStorage.setItem(LOGIN_KEY, next);
    return window.localStorage.getItem(LOGIN_KEY) ?? next;
  } catch {
    return next;
  }
}

function clearPersistedStorage() {
  if (typeof window === "undefined") return;
  try {
    const storage = window.sessionStorage;
    for (let index = storage.length - 1; index >= 0; index -= 1) {
      const storageKey = storage.key(index);
      if (storageKey?.startsWith(STORAGE_PREFIX)) {
        storage.removeItem(storageKey);
      }
    }
  } catch {
    /* Storage is unavailable. */
  }
}

function readPersistedValue<T>(key: string): T | undefined {
  if (typeof window === "undefined") return undefined;
  try {
    const raw = window.sessionStorage.getItem(STORAGE_PREFIX + key);
    if (!raw) return undefined;
    const parsed = JSON.parse(raw) as PersistedEnvelope;
    if ((parsed.login ?? "") !== loginMarker()) {
      window.sessionStorage.removeItem(STORAGE_PREFIX + key);
      return undefined;
    }
    return parsed.value as T | undefined;
  } catch {
    try {
      window.sessionStorage.removeItem(STORAGE_PREFIX + key);
    } catch {
      /* Storage is unavailable. */
    }
    return undefined;
  }
}

function writePersistedValue<T>(key: string, value: T | undefined) {
  if (typeof window === "undefined") return;
  try {
    window.sessionStorage.removeItem(STORAGE_PREFIX + key);
    if (value !== undefined) {
      window.sessionStorage.setItem(
        STORAGE_PREFIX + key,
        JSON.stringify({ login: loginMarker(), value }),
      );
    }
  } catch {
    /* The draft stays in memory if storage is unavailable or full. */
  }
}

function hydrateInitialDrafts(): Map<string, unknown> {
  const initial = new Map<string, unknown>();
  if (typeof window === "undefined") return initial;
  const currentLogin = loginMarker();
  try {
    const storage = window.sessionStorage;
    const staleKeys: string[] = [];
    for (let index = 0; index < storage.length; index += 1) {
      const storageKey = storage.key(index);
      if (!storageKey?.startsWith(STORAGE_PREFIX)) continue;
      const draftKey = storageKey.slice(STORAGE_PREFIX.length);
      try {
        const parsed = JSON.parse(storage.getItem(storageKey) ?? "") as PersistedEnvelope;
        if ((parsed.login ?? "") === currentLogin && parsed.value !== undefined) {
          initial.set(draftKey, parsed.value);
        } else {
          staleKeys.push(storageKey);
        }
      } catch {
        staleKeys.push(storageKey);
      }
    }
    for (const staleKey of staleKeys) {
      storage.removeItem(staleKey);
    }
  } catch {
    /* Storage is unavailable. */
  }
  return initial;
}

const useDrafts = create<Map<string, unknown>>(() => hydrateInitialDrafts());
let session = 0;
let observedLogin = loginMarker();

function clearPanelDrafts(rotateLogin: boolean) {
  session++;
  useDrafts.setState(new Map(), true);
  clearPersistedStorage();
  if (rotateLogin) {
    observedLogin = rotateLoginMarker();
  } else {
    observedLogin = loginMarker();
  }
}

function syncPanelDraftLogin() {
  const currentLogin = loginMarker();
  if (currentLogin !== observedLogin) {
    clearPanelDrafts(false);
  }
}

if (typeof window !== "undefined") {
  onWebAuthRequired(() => clearPanelDrafts(true));
  window.addEventListener(WEB_LOGOUT_EVENT, () => clearPanelDrafts(true));
  window.addEventListener(WEB_SESSION_CHANGED_EVENT, () => clearPanelDrafts(true));
  window.addEventListener("storage", (event) => {
    if (event.key === LOGIN_KEY) syncPanelDraftLogin();
  });
  window.addEventListener("pageshow", syncPanelDraftLogin);
}

export function panelSession() {
  return session;
}

export function getPanelDraft<T>(key: string, options?: { persist?: boolean }): T | undefined {
  const state = useDrafts.getState();
  if (state.has(key)) {
    if (options?.persist && typeof window !== "undefined" && loginMarker() !== observedLogin) {
      clearPanelDrafts(false);
      return undefined;
    }
    return state.get(key) as T | undefined;
  }
  if (options?.persist && typeof window !== "undefined") {
    return readPersistedValue<T>(key);
  }
  return undefined;
}

export function setPanelDraft<T>(
  key: string,
  action: React.SetStateAction<T | undefined>,
  options: { persist?: boolean; destination?: string; expectedSession: number },
) {
  if (options.expectedSession !== session) return;
  const persist = options?.persist === true;
  if (persist && typeof window !== "undefined" && loginMarker() !== observedLogin) {
    clearPanelDrafts(false);
    return;
  }
  const destination = options?.destination ?? key;
  const currentMap = useDrafts.getState();
  const previous = (
    currentMap.has(key)
      ? currentMap.get(key)
      : persist
        ? readPersistedValue<T>(key)
        : undefined
  ) as T | undefined;
  const next = typeof action === "function"
    ? (action as (previous: T | undefined) => T | undefined)(previous)
    : action;
  const drafts = new Map(currentMap);
  drafts.delete(key);
  if (next !== undefined) drafts.set(destination, next);
  useDrafts.setState(drafts, true);
  if (persist) {
    writePersistedValue(key, undefined);
    if (next !== undefined) writePersistedValue(destination, next);
  }
}

// Unsaved panel edits survive route changes within this signed-in tab.
// Opt-in `persist: true` also survives page reloads in the same login session
// and clears on logout, 401, or session changes.
export function usePanelDraft<T>(key: string, options?: { persist?: boolean }) {
  const persist = options?.persist === true;
  const stored = useDrafts(state => state.get(key)) as T | undefined;
  const fallback = React.useMemo(
    () => (persist && stored === undefined ? readPersistedValue<T>(key) : undefined),
    [key, persist, stored],
  );
  const value = stored !== undefined ? stored : fallback;
  const current = session;
  const set = React.useCallback((action: React.SetStateAction<T | undefined>, destination = key) => {
    setPanelDraft(key, action, { persist, destination, expectedSession: current });
  }, [key, current, persist]);
  const isCurrent = () => {
    if (current !== session) return false;
    const live = useDrafts.getState();
    return live.has(key) ? live.get(key) === value : fallback === value;
  };
  return [value, set, isCurrent] as const;
}
