import api, { ApiError, sse } from "~/services/api";

/**
 * Multiplexed SSE client for `/api/events`.
 *
 * A single shared connection carries several event types (settings, conversation list
 * invalidation, ...). Consumers subscribe by event name; the connection is opened on the
 * first subscriber, reused by all, reconnected on drop, and closed when nobody listens.
 *
 * @see app/src/main/java/me/rerere/rikkihub/web/routes/EventsRoutes.kt
 */

export const EVENT_WORK_CHANGED = "work_changed";
export const EVENT_SETTINGS = "settings";
export const EVENT_CONVERSATION_LIST_INVALIDATE = "conversation_list_invalidate";
export const EVENT_FOLDERS = "folders";
export const EVENT_WORKSPACE_UPDATE = "workspace_update";
export const EVENT_SHARED_RUNTIME_UPDATE = "shared_runtime_update";
export interface SharedRuntimeUpdateEvent {
  status: string;
  ready: boolean;
  installing: boolean;
  runtimeGeneration?: string;
  revision?: number;
  timestamp: number;
}
export const EVENT_SUBAGENT_PRESETS_UPDATE = "subagent_presets_update";
export interface SubagentPresetsUpdateEvent { timestamp: number; }
export const EVENT_CONFIGURATION_RESULTS = "configuration_results";
export const EVENT_BOARD_CHANGED = "board_changed";
export interface BoardChangedEvent { revision: number; }

type EventListener = (data: unknown) => void;

const RECONNECT_DELAY_MIN_MS = 1_000;
const RECONNECT_DELAY_MAX_MS = 30_000;

const listeners = new Map<string, Set<EventListener>>();
let abortController: AbortController | null = null;
let running = false;
let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
let reconnectAttempts = 0;
let authFailed = false;
let visibilityListenerInstalled = false;
let settingsSubscribed: (() => void) | undefined;

function hasListeners(): boolean {
  for (const set of listeners.values()) {
    if (set.size > 0) return true;
  }
  return false;
}

function dispatch(event: string, data: unknown) {
  const set = listeners.get(event);
  if (!set) return;
  for (const listener of set) {
    try {
      listener(data);
    } catch (error) {
      console.error(`Events listener for "${event}" failed:`, error);
    }
  }
}

function handleVisibilityChange() {
  if (document.visibilityState === "visible" && hasListeners() && !running && !authFailed) {
    // Reconnect immediately instead of waiting out a pending backoff timer.
    if (reconnectTimer !== null) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    startConnection();
  }
}

function ensureVisibilityListener() {
  if (visibilityListenerInstalled || typeof document === "undefined") return;
  document.addEventListener("visibilitychange", handleVisibilityChange);
  visibilityListenerInstalled = true;
}

function removeVisibilityListener() {
  if (!visibilityListenerInstalled || typeof document === "undefined") return;
  document.removeEventListener("visibilitychange", handleVisibilityChange);
  visibilityListenerInstalled = false;
}

function isDocumentHidden(): boolean {
  return typeof document !== "undefined" && document.visibilityState === "hidden";
}

function scheduleReconnect() {
  if (reconnectTimer !== null || authFailed) return;
  if (isDocumentHidden()) {
    // Defer until the page becomes visible again; handleVisibilityChange restarts it.
    ensureVisibilityListener();
    return;
  }
  const delay = Math.min(RECONNECT_DELAY_MAX_MS, RECONNECT_DELAY_MIN_MS * 2 ** reconnectAttempts);
  reconnectAttempts += 1;
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    startConnection();
  }, delay);
}

function startConnection() {
  if (running || !hasListeners() || authFailed || isDocumentHidden()) {
    if (!running && hasListeners() && isDocumentHidden()) {
      ensureVisibilityListener();
    }
    return;
  }
  running = true;
  ensureVisibilityListener();

  const controller = new AbortController();
  abortController = controller;

  const current = () => abortController === controller && !controller.signal.aborted && !authFailed;
  let reading = false;
  let changed = false;
  let snapshotTimer: ReturnType<typeof setTimeout> | undefined;
  let failures = 0;
  let announced = false;

  // Serialize reads so a slow earlier fetch cannot overtake a later one.
  // Changes during a fetch require one more read, never a discarded first load.
  async function readSettings() {
    if (!current() || !listeners.get(EVENT_SETTINGS)?.size) return;
    changed = true;
    if (reading || snapshotTimer !== undefined) return;
    reading = true;
    try {
      while (current() && changed) {
        changed = false;
        const subscribers = listeners.get(EVENT_SETTINGS);
        if (!subscribers?.size) return;
        const snapshot = await api.get("settings/snapshot", {
          signal: controller.signal,
          timeout: false,
          retry: 0,
          cache: "no-store",
        });
        if (!current()) return;
        failures = 0;
        if (listeners.get(EVENT_SETTINGS) === subscribers) dispatch(EVENT_SETTINGS, snapshot);
      }
    } catch (error) {
      if (!current()) return;
      if (error instanceof ApiError && error.code === 401) {
        authFailed = true;
        controller.abort();
        return;
      }
      const wait = Math.min(RECONNECT_DELAY_MAX_MS, RECONNECT_DELAY_MIN_MS * 2 ** failures++);
      snapshotTimer = setTimeout(() => {
        snapshotTimer = undefined;
        void readSettings();
      }, wait);
    } finally {
      reading = false;
    }
  }
  settingsSubscribed = () => { if (announced) void readSettings(); };
  controller.signal.addEventListener("abort", () => clearTimeout(snapshotTimer), { once: true });

  void sse<unknown>(
    "events",
    {
      onMessage: ({ event, data }) => {
        if (!current()) return;
        if (event === "settings_changed") {
          announced = true;
          void readSettings();
        } else dispatch(event, data);
      },
      onOpen: () => {
        if (current()) reconnectAttempts = 0;
      },
      onError: (error) => {
        if (!current()) return;
        // 401 is terminal for this page session: the token was cleared and the
        // auth gate will reload once the user re-authenticates.
        if (error instanceof ApiError && error.code === 401) {
          authFailed = true;
        }
        console.error("Events SSE error:", error);
      },
      onClose: () => {
        if (abortController !== controller) return;
        const reconnect = current() && hasListeners();
        running = false;
        abortController = null;
        settingsSubscribed = undefined;
        controller.abort();
        if (reconnect) {
          scheduleReconnect();
        }
      },
    },
    { signal: controller.signal, searchParams: { settings: "stream" } },
  );
}

function stopIfIdle() {
  if (hasListeners()) return;
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  abortController?.abort();
  abortController = null;
  settingsSubscribed = undefined;
  running = false;
  authFailed = false;
  reconnectAttempts = 0;
  removeVisibilityListener();
}

/**
 * Subscribe to a single event type on the shared `/api/events` connection.
 * Returns an unsubscribe function.
 */
export function subscribeToEvent<T>(eventType: string, listener: (data: T) => void): () => void {
  let set = listeners.get(eventType);
  if (!set) {
    set = new Set();
    listeners.set(eventType, set);
  }
  const wrapped = listener as EventListener;
  const resumeSettings = eventType === EVENT_SETTINGS && !set.size && running;
  set.add(wrapped);
  startConnection();
  if (resumeSettings) settingsSubscribed?.();

  return () => {
    set.delete(wrapped);
    if (!set.size && listeners.get(eventType) === set) listeners.delete(eventType);
    stopIfIdle();
  };
}
