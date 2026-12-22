import * as React from "react";
import { panelSession, usePanelDraft } from "~/hooks/use-panel-draft";

export function useSettingsDraft<T>(key: string, initial: T): [T, (action: React.SetStateAction<T>, destination?: string) => void] {
  const [saved, set] = usePanelDraft<T>("settings:" + key);
  const fallback = React.useRef(initial);
  fallback.current = initial;
  const update = React.useCallback((action: React.SetStateAction<T>, destination?: string) => {
    set(previous => {
      const before = previous === undefined ? fallback.current : previous;
      const after = typeof action === "function" ? (action as (value: T) => T)(before) : action;
      return Object.is(after, fallback.current) ? undefined : after;
    }, destination === undefined ? undefined : "settings:" + destination);
  }, [set]);
  return [saved === undefined ? initial : saved, update];
}

const pending = new Map<string, Promise<unknown>>();

export async function queueSetting<T>(key: string, save: () => Promise<T>): Promise<T> {
  const session = panelSession();
  const scope = JSON.stringify([session, key]);
  const run = () => {
    if (panelSession() !== session) throw new DOMException("Session changed", "AbortError");
    return save();
  };
  const next = (pending.get(scope) ?? Promise.resolve()).then(run, run);
  pending.set(scope, next);
  try {
    return await next;
  } finally {
    if (pending.get(scope) === next) pending.delete(scope);
  }
}
