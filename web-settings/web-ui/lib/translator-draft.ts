import { create } from "zustand";
import { onWebAuthRequired, WEB_LOGOUT_EVENT, WEB_SESSION_CHANGED_EVENT } from "~/services/api";
import type { ModelChoice } from "@overlay/types/settings";
import { createId } from "./id";
import type { LongInputDelivery, LongProgress } from "./translator";

const DRAFT_KEY = "rikkihub:translator-draft";
const LOGIN_KEY = "rikkihub:translator-login";

export type TranslationResult = {
  sourceText: string;
  targetLanguage: string;
  modelId?: string;
  cliEffort?: string | null;
  text: string;
  partial: boolean;
  previous?: boolean;
  inputDelivery?: LongInputDelivery | null;
};

export type TranslationDraft = {
  sourceText: string;
  languageChoice: string;
  customLanguage: string;
  modelChoice: ModelChoice;
  result?: TranslationResult;
  interrupted?: "cancelled" | "left";
  progress?: LongProgress;
  taskId?: string;
  undo?: { action: "clear" | "restore" | "recover"; draft: TranslationDraft };
};

// Tabs share the HttpOnly cookie but not their drafts. Only a local, non-secret
// marker crosses tabs. An absent marker also matches drafts saved before it existed.
function loginMarker() {
  try { return localStorage.getItem(LOGIN_KEY) ?? ""; } catch { return ""; }
}

export const useTranslatorLogin = create<string | null>(() => loginMarker());

function clearStoredDraft() {
  try { sessionStorage.removeItem(DRAFT_KEY); } catch { /* Storage is unavailable. */ }
}

export function readTranslatorDraft(login: string) {
  try {
    const stored = sessionStorage.getItem(DRAFT_KEY);
    if (!stored) return;
    const { login: owner = "", ...draft } = JSON.parse(stored) as TranslationDraft & { login?: string };
    if (owner === login) return draft;
    clearStoredDraft();
  } catch { /* The in-memory draft is still available on route changes. */ }
}

export function saveTranslatorDraft(login: string, draft: TranslationDraft) {
  if (login !== useTranslatorLogin.getState() || login !== loginMarker()) return;
  try {
    sessionStorage.removeItem(DRAFT_KEY);
    sessionStorage.setItem(DRAFT_KEY, JSON.stringify({ ...draft, login }));
  } catch { /* The draft stays in memory if storage is full. */ }
}

export function connectTranslatorDraft() {
  const unlisten = onWebAuthRequired(() => {
    clearStoredDraft();
    useTranslatorLogin.setState(null);
  });
  const changeLogin = () => {
    clearStoredDraft();
    try { localStorage.setItem(LOGIN_KEY, createId()); } catch { /* This tab still clears its own draft. */ }
    useTranslatorLogin.setState(loginMarker());
  };
  const sync = () => {
    const previous = useTranslatorLogin.getState();
    const login = loginMarker();
    if (previous === null || login === previous) return;
    // A cached page may return after this tab has already saved a newer draft.
    readTranslatorDraft(login);
    useTranslatorLogin.setState(login);
  };
  const storage = (event: StorageEvent) => {
    if (event.key === LOGIN_KEY) sync();
  };
  window.addEventListener(WEB_LOGOUT_EVENT, clearStoredDraft);
  window.addEventListener(WEB_SESSION_CHANGED_EVENT, changeLogin);
  window.addEventListener("storage", storage);
  window.addEventListener("pageshow", sync);
  return () => {
    unlisten();
    window.removeEventListener(WEB_LOGOUT_EVENT, clearStoredDraft);
    window.removeEventListener(WEB_SESSION_CHANGED_EVENT, changeLogin);
    window.removeEventListener("storage", storage);
    window.removeEventListener("pageshow", sync);
  };
}
