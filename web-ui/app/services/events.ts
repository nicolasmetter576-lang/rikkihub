import {
  ApiError,
  type CachedSettingsSnapshot,
  fetchSettingsSnapshot,
  onWebAuthRequired,
  sse,
  type SSECallbacks,
  WEB_SESSION_CHANGED_EVENT,
  webLoginGeneration,
} from "~/services/api";

/**
 * Multiplexed SSE client for `/api/events`.
 *
 * A single shared connection carries several event types (settings, conversation list
 * invalidation, ...). Consumers subscribe by event name; the connection is opened on the
 * first subscriber, reused by all, reconnected on drop, and closed when nobody listens.
 *
 * Lightweight HTTP/1.1 connection offloading:
 * - Releases `/api/events` after a tab has been hidden for 20s and immediately reconnects
 *   + revalidates `/api/settings/snapshot` (via ETag/304) upon returning visible.
 * - When same-origin `BroadcastChannel` is available, elects a single leader tab with a
 *   relaxed 3s heartbeat / 10s lease (`leaderTerm`-tagged) to share `/api/events` across
 *   same-origin tabs. On `AUTH_INVALID` broadcast, follower tabs independently verify auth
 *   before locking. Any BroadcastChannel absence or failure degrades smoothly to direct
 *   single-tab SSE (never 12s forced rotation).
 *
 * @see app/src/main/java/me/rerere/rikkihub/web/routes/EventsRoutes.kt
 */

export const EVENT_WORK_CHANGED = "work_changed";
export const EVENT_SETTINGS = "settings";
export const EVENT_SETTINGS_STATUS = "settings_status";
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
export interface SubagentPresetsUpdateEvent {
  timestamp: number;
}
export const EVENT_CONFIGURATION_RESULTS = "configuration_results";
export const EVENT_BOARD_CHANGED = "board_changed";
export interface BoardChangedEvent {
  revision: number;
}
export const EVENT_DRAFT_HANDOFFS = "draft_handoffs";
export const EVENT_BACKGROUND_TASKS = "background_tasks";
export const EVENT_BACKGROUND_TASKS_SYNC = "background_tasks_sync";
export const EVENT_BACKGROUND_KEEP_ALIVE = "background_keep_alive";

type EventListener = (data: unknown) => void;

export const EVENTS_HIDDEN_RELEASE_MS = 20_000;
export const EVENTS_BC_HEARTBEAT_MS = 3_000;
export const EVENTS_BC_LEASE_MS = 10_000;
const EVENTS_BC_ELECTION_BASE_MS = 120;
const EVENTS_BC_ELECTION_JITTER_MS = 100;
const EVENTS_BC_CHANNEL_NAME = "rikkihub:events:v1";

const RECONNECT_DELAY_MIN_MS = 1_000;
const RECONNECT_DELAY_MAX_MS = 30_000;

/** Lightweight stateful events replayed by leader to newly attached followers. */
const REPLAYABLE_STATEFUL_EVENTS = new Set([
  EVENT_FOLDERS,
  EVENT_SHARED_RUNTIME_UPDATE,
  EVENT_BACKGROUND_KEEP_ALIVE,
  "cli_runtime",
]);

export interface EventsBroadcastMessage {
  type: "HELLO" | "HEARTBEAT" | "EVENT" | "RESIGN" | "AUTH_INVALID";
  tabId: string;
  leaderTerm: number;
  visible?: boolean;
  event?: string;
  data?: unknown;
}

export interface BroadcastChannelLike {
  postMessage: (message: EventsBroadcastMessage) => void;
  close: () => void;
  onmessage: ((event: { data: unknown }) => void) | null;
  onmessageerror?: ((event: unknown) => void) | null;
}

export interface EventsManagerDependencies {
  tabId?: string;
  connectSse?: (
    callbacks: SSECallbacks<unknown>,
    signal: AbortSignal,
  ) => void | Promise<void>;
  loadSettingsSnapshot?: (
    cached: CachedSettingsSnapshot | null,
    signal: AbortSignal,
  ) => Promise<{
    data: unknown;
    etag: string | null;
    fromCache: boolean;
    loginGeneration: number;
  }>;
  verifyAuth?: (signal: AbortSignal) => Promise<void>;
  createBroadcastChannel?: (name: string) => BroadcastChannelLike | null;
  getVisibilityState?: () => "visible" | "hidden";
  addVisibilityListener?: (listener: () => void) => () => void;
  addPageHideListener?: (listener: () => void) => () => void;
  onAuthRequired?: (listener: () => void) => () => void;
  onSessionChanged?: (listener: () => void) => () => void;
  getLoginGeneration?: () => number;
  electionWaitMs?: () => number;
  now?: () => number;
}

function defaultTabId(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  return `tab-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
}

function defaultCreateBroadcastChannel(name: string): BroadcastChannelLike | null {
  if (typeof BroadcastChannel === "undefined") return null;
  try {
    return new BroadcastChannel(name) as unknown as BroadcastChannelLike;
  } catch {
    return null;
  }
}

function isBroadcastMessage(value: unknown): value is EventsBroadcastMessage {
  if (!value || typeof value !== "object") return false;
  const candidate = value as Partial<EventsBroadcastMessage>;
  return (
    typeof candidate.type === "string" &&
    typeof candidate.tabId === "string" &&
    typeof candidate.leaderTerm === "number" &&
    Number.isFinite(candidate.leaderTerm)
  );
}

export function createEventsManager(deps: EventsManagerDependencies = {}) {
  const tabId = deps.tabId ?? defaultTabId();
  const connectSse =
    deps.connectSse ??
    ((callbacks, signal) =>
      sse<unknown>("events", callbacks, { signal, searchParams: { settings: "stream" } }));
  const loadSettingsSnapshot =
    deps.loadSettingsSnapshot ??
    ((cached, signal) => fetchSettingsSnapshot(cached, { signal }));
  const verifyAuth =
    deps.verifyAuth ??
    (async (signal) => {
      await loadSettingsSnapshot(null, signal);
    });
  const createChannel = deps.createBroadcastChannel ?? defaultCreateBroadcastChannel;
  const getVisibilityState =
    deps.getVisibilityState ??
    (() =>
      typeof document !== "undefined" && document.visibilityState === "hidden"
        ? "hidden"
        : "visible");
  const addVisibilityListener =
    deps.addVisibilityListener ??
    ((listener) => {
      if (typeof document === "undefined") return () => {};
      document.addEventListener("visibilitychange", listener);
      return () => document.removeEventListener("visibilitychange", listener);
    });
  const addPageHideListener =
    deps.addPageHideListener ??
    ((listener) => {
      if (typeof window === "undefined") return () => {};
      window.addEventListener("pagehide", listener);
      return () => window.removeEventListener("pagehide", listener);
    });
  const subscribeAuthRequired =
    deps.onAuthRequired ??
    ((listener) => (typeof window !== "undefined" ? onWebAuthRequired(listener) : () => {}));
  const subscribeSessionChanged =
    deps.onSessionChanged ??
    ((listener) => {
      if (typeof window === "undefined") return () => {};
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, listener);
      return () => window.removeEventListener(WEB_SESSION_CHANGED_EVENT, listener);
    });
  const getLoginGeneration = deps.getLoginGeneration ?? (() => webLoginGeneration);
  const electionWaitMs =
    deps.electionWaitMs ??
    (() => EVENTS_BC_ELECTION_BASE_MS + Math.floor(Math.random() * EVENTS_BC_ELECTION_JITTER_MS));
  const now = deps.now ?? Date.now;

  const listeners = new Map<string, Set<EventListener>>();
  const lastStatefulEvents = new Map<string, unknown>();

  type Role = "idle" | "electing" | "leader" | "follower" | "direct";
  let role: Role = "idle";
  let running = false;
  let authFailed = false;
  let pausedByHidden = false;
  let bindingRevision = 0;
  let cachedSettings: CachedSettingsSnapshot | null = null;

  let channel: BroadcastChannelLike | null = null;
  let bcDegraded = false;
  let leaderTerm = 0;
  let currentLeaderId: string | null = null;
  let currentLeaderTerm = 0;
  let lastLeaderSeenAt = 0;

  let abortController: AbortController | null = null;
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  let reconnectAttempts = 0;
  let hiddenReleaseTimer: ReturnType<typeof setTimeout> | null = null;
  let electionTimer: ReturnType<typeof setTimeout> | null = null;
  let heartbeatTimer: ReturnType<typeof setInterval> | null = null;
  let leaseWatchTimer: ReturnType<typeof setInterval> | null = null;
  let snapshotTimer: ReturnType<typeof setTimeout> | null = null;
  let verifyAbortController: AbortController | null = null;

  let snapshotAbortController: AbortController | null = null;
  let readingSettings = false;
  let settingsChangedQueued = false;
  let snapshotFailures = 0;
  let announcedSettings = false;

  let removeVisibilityListener: (() => void) | null = null;
  let removePageHideListener: (() => void) | null = null;
  let disposed = false;

  function hasListeners(): boolean {
    for (const set of listeners.values()) {
      if (set.size > 0) return true;
    }
    return false;
  }

  function isHidden(): boolean {
    return getVisibilityState() === "hidden";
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

  function clearTimer(timer: ReturnType<typeof setTimeout> | null): null {
    if (timer !== null) clearTimeout(timer);
    return null;
  }

  function clearIntervalTimer(timer: ReturnType<typeof setInterval> | null): null {
    if (timer !== null) clearInterval(timer);
    return null;
  }

  function clearSnapshotRetry() {
    snapshotTimer = clearTimer(snapshotTimer);
  }

  function cancelSnapshotReads() {
    clearSnapshotRetry();
    snapshotAbortController?.abort();
    snapshotAbortController = null;
    readingSettings = false;
    settingsChangedQueued = false;
  }

  function closeChannel() {
    if (!channel) return;
    try {
      channel.onmessage = null;
      if ("onmessageerror" in channel) channel.onmessageerror = null;
      channel.close();
    } catch {
      // Ignore close failures
    }
    channel = null;
  }

  function degradeBroadcastToDirect() {
    bcDegraded = true;
    electionTimer = clearTimer(electionTimer);
    heartbeatTimer = clearIntervalTimer(heartbeatTimer);
    leaseWatchTimer = clearIntervalTimer(leaseWatchTimer);
    currentLeaderId = null;
    currentLeaderTerm = 0;
    closeChannel();
    if (!authFailed && !pausedByHidden && hasListeners() && !running) {
      role = "direct";
      startSseStream();
    } else if (running && role === "leader") {
      role = "direct";
    }
  }

  function postBc(msg: EventsBroadcastMessage): boolean {
    if (!channel || bcDegraded) return false;
    try {
      channel.postMessage(msg);
      return true;
    } catch {
      degradeBroadcastToDirect();
      return false;
    }
  }

  function ensureChannel(): BroadcastChannelLike | null {
    if (bcDegraded) return null;
    if (channel) return channel;
    const created = createChannel(EVENTS_BC_CHANNEL_NAME);
    if (!created) {
      bcDegraded = true;
      return null;
    }
    created.onmessage = (event) => {
      handleBroadcastMessage(event.data);
    };
    created.onmessageerror = () => {
      degradeBroadcastToDirect();
    };
    channel = created;
    return channel;
  }

  async function readSettings(forceUnconditional = false) {
    if (disposed || authFailed || pausedByHidden || !listeners.get(EVENT_SETTINGS)?.size) return;
    settingsChangedQueued = true;
    if (readingSettings || snapshotTimer !== null) return;
    readingSettings = true;

    const controller = new AbortController();
    snapshotAbortController = controller;
    if (!cachedSettings || cachedSettings.loginGeneration !== getLoginGeneration()) {
      dispatch(EVENT_SETTINGS_STATUS, "loading");
    }

    try {
      while (
        !disposed &&
        !authFailed &&
        !pausedByHidden &&
        snapshotAbortController === controller &&
        !controller.signal.aborted &&
        settingsChangedQueued
      ) {
        settingsChangedQueued = false;
        const subscribers = listeners.get(EVENT_SETTINGS);
        if (!subscribers?.size) return;
        const revision = bindingRevision;
        const currentCache =
          !forceUnconditional &&
          cachedSettings !== null &&
          cachedSettings.loginGeneration === getLoginGeneration()
            ? cachedSettings
            : null;
        forceUnconditional = false;

        const result = await loadSettingsSnapshot(currentCache, controller.signal);
        if (
          disposed ||
          authFailed ||
          pausedByHidden ||
          snapshotAbortController !== controller ||
          controller.signal.aborted
        ) {
          return;
        }
        if (revision !== bindingRevision) {
          settingsChangedQueued = true;
          continue;
        }
        snapshotFailures = 0;
        cachedSettings = {
          data: result.data,
          etag: result.etag,
          loginGeneration: result.loginGeneration,
        };
        if (listeners.get(EVENT_SETTINGS) === subscribers) {
          dispatch(EVENT_SETTINGS, result.data);
          if (!settingsChangedQueued) dispatch(EVENT_SETTINGS_STATUS, "ready");
        }
      }
    } catch (error) {
      if (
        disposed ||
        authFailed ||
        pausedByHidden ||
        snapshotAbortController !== controller ||
        controller.signal.aborted
      ) {
        return;
      }
      if (error instanceof ApiError && error.code === 401) {
        handleLocalAuthInvalid();
        return;
      }
      const wait = Math.min(
        RECONNECT_DELAY_MAX_MS,
        RECONNECT_DELAY_MIN_MS * 2 ** snapshotFailures++,
      );
      snapshotTimer = setTimeout(() => {
        snapshotTimer = null;
        void readSettings();
      }, wait);
      dispatch(EVENT_SETTINGS_STATUS, "interrupted");
    } finally {
      if (snapshotAbortController === controller) {
        snapshotAbortController = null;
      }
      readingSettings = false;
    }
  }

  function handleLocalAuthInvalid(broadcast = true) {
    if (authFailed) return;
    authFailed = true;
    cachedSettings = null;
    const termToBroadcast = role === "leader" ? leaderTerm : currentLeaderTerm;
    if (broadcast) {
      postBc({ type: "AUTH_INVALID", tabId, leaderTerm: termToBroadcast });
    }
    stopAllConnections(false);
  }

  function scheduleReconnect() {
    if (reconnectTimer !== null || authFailed || pausedByHidden || disposed) return;
    if (isHidden()) {
      ensureLifecycleListeners();
      return;
    }
    const delay = Math.min(
      RECONNECT_DELAY_MAX_MS,
      RECONNECT_DELAY_MIN_MS * 2 ** reconnectAttempts,
    );
    reconnectAttempts += 1;
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null;
      if (role === "leader" || role === "direct") {
        startSseStream();
      } else {
        startTransport();
      }
    }, delay);
  }

  function startSseStream() {
    if (running || !hasListeners() || authFailed || pausedByHidden || disposed) return;
    reconnectTimer = clearTimer(reconnectTimer);
    running = true;
    if (!cachedSettings || cachedSettings.loginGeneration !== getLoginGeneration()) {
      dispatch(EVENT_SETTINGS_STATUS, "loading");
    }

    const controller = new AbortController();
    abortController = controller;
    const isCurrent = () =>
      abortController === controller &&
      !controller.signal.aborted &&
      !authFailed &&
      !pausedByHidden &&
      !disposed;

    void connectSse(
      {
        onMessage: ({ event, data }) => {
          if (!isCurrent()) return;
          if (event === "settings_changed") {
            announcedSettings = true;
            void readSettings();
            if (role === "leader") {
              postBc({
                type: "EVENT",
                tabId,
                leaderTerm,
                event: "settings_changed",
                data: {},
              });
            }
          } else {
            if (REPLAYABLE_STATEFUL_EVENTS.has(event)) {
              lastStatefulEvents.set(event, data);
            }
            dispatch(event, data);
            if (event === EVENT_SETTINGS) {
              cachedSettings = {
                data,
                etag: null,
                loginGeneration: getLoginGeneration(),
              };
              dispatch(EVENT_SETTINGS_STATUS, "ready");
            }
            if (role === "leader") {
              postBc({
                type: "EVENT",
                tabId,
                leaderTerm,
                event,
                data,
              });
            }
          }
        },
        onOpen: () => {
          if (isCurrent()) reconnectAttempts = 0;
        },
        onError: (error) => {
          if (!isCurrent()) return;
          if (error instanceof ApiError && error.code === 401) {
            handleLocalAuthInvalid();
            return;
          }
          console.error("Events SSE error:", error);
        },
        onClose: () => {
          if (abortController !== controller) return;
          const shouldReconnect =
            isCurrent() && hasListeners() && (role === "leader" || role === "direct");
          running = false;
          abortController = null;
          controller.abort();
          if (shouldReconnect) {
            dispatch(EVENT_SETTINGS_STATUS, "interrupted");
            scheduleReconnect();
          }
        },
      },
      controller.signal,
    );
  }

  function stopSseStream() {
    reconnectTimer = clearTimer(reconnectTimer);
    abortController?.abort();
    abortController = null;
    running = false;
    reconnectAttempts = 0;
  }

  function becomeLeader() {
    if (disposed || authFailed || pausedByHidden || !hasListeners()) return;
    electionTimer = clearTimer(electionTimer);
    leaseWatchTimer = clearIntervalTimer(leaseWatchTimer);
    role = "leader";
    leaderTerm = Math.max(leaderTerm, currentLeaderTerm) + 1;
    currentLeaderId = tabId;
    currentLeaderTerm = leaderTerm;
    lastLeaderSeenAt = now();

    postBc({
      type: "HEARTBEAT",
      tabId,
      leaderTerm,
      visible: !isHidden(),
    });
    heartbeatTimer = clearIntervalTimer(heartbeatTimer);
    heartbeatTimer = setInterval(() => {
      if (role !== "leader" || disposed || authFailed || pausedByHidden) {
        heartbeatTimer = clearIntervalTimer(heartbeatTimer);
        return;
      }
      postBc({
        type: "HEARTBEAT",
        tabId,
        leaderTerm,
        visible: !isHidden(),
      });
    }, EVENTS_BC_HEARTBEAT_MS);

    startSseStream();
  }

  function becomeFollower(leaderId: string, term: number) {
    if (disposed || authFailed || pausedByHidden || !hasListeners()) return;
    const switchedLeader = role !== "follower" || currentLeaderId !== leaderId || currentLeaderTerm !== term;
    electionTimer = clearTimer(electionTimer);
    heartbeatTimer = clearIntervalTimer(heartbeatTimer);
    if (running) {
      stopSseStream();
    }
    role = "follower";
    currentLeaderId = leaderId;
    currentLeaderTerm = term;
    leaderTerm = Math.max(leaderTerm, term);
    lastLeaderSeenAt = now();

    if (leaseWatchTimer === null) {
      leaseWatchTimer = setInterval(() => {
        if (role !== "follower" || disposed || authFailed || pausedByHidden) {
          leaseWatchTimer = clearIntervalTimer(leaseWatchTimer);
          return;
        }
        if (now() - lastLeaderSeenAt >= EVENTS_BC_LEASE_MS) {
          currentLeaderId = null;
          currentLeaderTerm = 0;
          role = "idle";
          leaseWatchTimer = clearIntervalTimer(leaseWatchTimer);
          if (!isHidden() && hasListeners()) {
            startElection();
          }
        }
      }, EVENTS_BC_HEARTBEAT_MS);
    }

    if (switchedLeader && listeners.get(EVENT_SETTINGS)?.size && !readingSettings && snapshotTimer === null) {
      announcedSettings = true;
      void readSettings();
    }
  }

  function startElection() {
    if (disposed || authFailed || pausedByHidden || !hasListeners()) return;
    if (bcDegraded || !ensureChannel()) {
      role = "direct";
      startSseStream();
      return;
    }
    if (role === "leader" || role === "electing") return;

    role = "electing";
    postBc({
      type: "HELLO",
      tabId,
      leaderTerm,
      visible: !isHidden(),
    });
    electionTimer = clearTimer(electionTimer);
    electionTimer = setTimeout(() => {
      electionTimer = null;
      if (role !== "electing" || disposed || authFailed || pausedByHidden || !hasListeners()) return;
      becomeLeader();
    }, electionWaitMs());
  }

  function handleBroadcastMessage(raw: unknown) {
    if (disposed || bcDegraded || !isBroadcastMessage(raw)) return;
    if (raw.tabId === tabId) return;
    if (authFailed || pausedByHidden || !hasListeners()) return;

    switch (raw.type) {
      case "HELLO": {
        if (role === "leader") {
          postBc({
            type: "HEARTBEAT",
            tabId,
            leaderTerm,
            visible: !isHidden(),
          });
          for (const [event, data] of lastStatefulEvents.entries()) {
            postBc({
              type: "EVENT",
              tabId,
              leaderTerm,
              event,
              data,
            });
          }
        }
        break;
      }

      case "HEARTBEAT": {
        if (role === "electing") {
          becomeFollower(raw.tabId, raw.leaderTerm);
        } else if (role === "follower") {
          if (raw.leaderTerm > currentLeaderTerm || raw.tabId === currentLeaderId) {
            becomeFollower(raw.tabId, raw.leaderTerm);
          }
        } else if (role === "leader") {
          // Deterministic tie-breaker: higher term wins; on equal term, lexicographically smaller tabId wins.
          const remoteWins =
            raw.leaderTerm > leaderTerm ||
            (raw.leaderTerm === leaderTerm && raw.tabId < tabId);
          if (remoteWins) {
            becomeFollower(raw.tabId, raw.leaderTerm);
          }
        }
        break;
      }

      case "EVENT": {
        if (role === "electing") {
          becomeFollower(raw.tabId, raw.leaderTerm);
        }
        if (role !== "follower") return;
        if (raw.tabId !== currentLeaderId || raw.leaderTerm !== currentLeaderTerm) return;
        lastLeaderSeenAt = now();
        if (!raw.event) return;
        if (raw.event === "settings_changed") {
          announcedSettings = true;
          void readSettings();
        } else {
          dispatch(raw.event, raw.data);
          if (raw.event === EVENT_SETTINGS) {
            cachedSettings = {
              data: raw.data,
              etag: null,
              loginGeneration: getLoginGeneration(),
            };
            dispatch(EVENT_SETTINGS_STATUS, "ready");
          }
        }
        break;
      }

      case "RESIGN": {
        if (
          role === "follower" &&
          raw.tabId === currentLeaderId &&
          raw.leaderTerm >= currentLeaderTerm
        ) {
          currentLeaderId = null;
          currentLeaderTerm = 0;
          role = "idle";
          leaseWatchTimer = clearIntervalTimer(leaseWatchTimer);
          if (!isHidden() && hasListeners()) {
            startElection();
          }
        }
        break;
      }

      case "AUTH_INVALID": {
        // Stop accepting forwarded traffic immediately, then independently verify auth
        // with our own server request before locking this tab.
        if (role === "follower") {
          currentLeaderId = null;
          currentLeaderTerm = 0;
          leaseWatchTimer = clearIntervalTimer(leaseWatchTimer);
          role = "idle";
        }
        if (verifyAbortController !== null) break;
        const verifyController = new AbortController();
        verifyAbortController = verifyController;
        void verifyAuth(verifyController.signal)
          .then(() => {
            if (verifyAbortController === verifyController) {
              verifyAbortController = null;
            }
            if (
              disposed ||
              authFailed ||
              pausedByHidden ||
              verifyController.signal.aborted
            ) {
              return;
            }
            // Auth is still valid for this tab; resume normal transport.
            if (role === "idle" && hasListeners()) {
              startTransport();
            }
          })
          .catch((error) => {
            if (verifyAbortController === verifyController) {
              verifyAbortController = null;
            }
            if (disposed || verifyController.signal.aborted) return;
            if (error instanceof ApiError && error.code === 401) {
              handleLocalAuthInvalid(false);
              return;
            }
            // If verifyAuth got 401/disabled, api.ts triggers onWebAuthRequired -> authFailed = true.
            // If it failed due to a transient network issue, resume normal reconnect if not authFailed.
            if (
              !authFailed &&
              !pausedByHidden &&
              role === "idle" &&
              hasListeners()
            ) {
              startTransport();
            }
          });
        break;
      }
    }
  }

  function resignAndPauseForHidden() {
    if (pausedByHidden || disposed) return;
    pausedByHidden = true;
    const wasLeader = role === "leader";
    const resignTerm = leaderTerm;
    stopAllConnections(false);
    if (wasLeader) {
      postBc({ type: "RESIGN", tabId, leaderTerm: resignTerm });
    }
  }

  function scheduleHiddenRelease() {
    hiddenReleaseTimer = clearTimer(hiddenReleaseTimer);
    if (!isHidden() || pausedByHidden || authFailed || !hasListeners() || disposed) return;
    hiddenReleaseTimer = setTimeout(() => {
      hiddenReleaseTimer = null;
      if (isHidden() && hasListeners() && !authFailed && !disposed) {
        resignAndPauseForHidden();
      }
    }, EVENTS_HIDDEN_RELEASE_MS);
  }

  function handleVisibilityChange() {
    if (disposed || authFailed || !hasListeners()) return;
    if (isHidden()) {
      scheduleHiddenRelease();
      return;
    }
    hiddenReleaseTimer = clearTimer(hiddenReleaseTimer);
    if (pausedByHidden) {
      pausedByHidden = false;
      startTransport();
      if (listeners.get(EVENT_SETTINGS)?.size && !readingSettings) {
        announcedSettings = true;
        void readSettings();
      }
    } else if (
      role === "idle" ||
      ((role === "leader" || role === "direct") && !running && reconnectTimer === null)
    ) {
      startTransport();
      if (listeners.get(EVENT_SETTINGS)?.size && !readingSettings) {
        announcedSettings = true;
        void readSettings();
      }
    }
  }

  function handlePageHide() {
    if (role === "leader") {
      postBc({ type: "RESIGN", tabId, leaderTerm });
    }
    stopAllConnections(true);
  }

  function ensureLifecycleListeners() {
    if (!removeVisibilityListener) {
      removeVisibilityListener = addVisibilityListener(handleVisibilityChange);
    }
    if (!removePageHideListener) {
      removePageHideListener = addPageHideListener(handlePageHide);
    }
  }

  function teardownLifecycleListeners() {
    removeVisibilityListener?.();
    removeVisibilityListener = null;
    removePageHideListener?.();
    removePageHideListener = null;
  }

  function startTransport() {
    if (disposed || authFailed || !hasListeners()) return;
    ensureLifecycleListeners();
    if (isHidden()) {
      if (!pausedByHidden && role === "idle") {
        // Already hidden when first subscriber attaches: defer opening until visible.
        pausedByHidden = true;
      }
      return;
    }
    pausedByHidden = false;
    hiddenReleaseTimer = clearTimer(hiddenReleaseTimer);
    if (role === "leader" || role === "direct") {
      if (!running) startSseStream();
      return;
    }
    if (role === "follower" || role === "electing") return;
    startElection();
  }

  function stopAllConnections(teardownChannelAndLifecycle: boolean) {
    hiddenReleaseTimer = clearTimer(hiddenReleaseTimer);
    electionTimer = clearTimer(electionTimer);
    heartbeatTimer = clearIntervalTimer(heartbeatTimer);
    leaseWatchTimer = clearIntervalTimer(leaseWatchTimer);
    verifyAbortController?.abort();
    verifyAbortController = null;
    cancelSnapshotReads();
    stopSseStream();
    currentLeaderId = null;
    currentLeaderTerm = 0;
    role = "idle";
    if (teardownChannelAndLifecycle) {
      closeChannel();
      teardownLifecycleListeners();
    }
  }

  const unsubAuth = subscribeAuthRequired(() => {
    handleLocalAuthInvalid();
  });

  const unsubSession = subscribeSessionChanged(() => {
    const wasLeader = role === "leader";
    const oldTerm = leaderTerm;
    stopAllConnections(false);
    if (wasLeader) {
      postBc({ type: "RESIGN", tabId, leaderTerm: oldTerm });
    }
    cachedSettings = null;
    authFailed = false;
    pausedByHidden = false;
    if (hasListeners()) {
      startTransport();
    }
  });

  return {
    subscribeToEvent<T>(eventType: string, listener: (data: T) => void): () => void {
      let set = listeners.get(eventType);
      if (!set) {
        set = new Set();
        listeners.set(eventType, set);
      }
      const wrapped = listener as EventListener;
      const resumeSettings = eventType === EVENT_SETTINGS && !set.size && (running || role === "follower");
      set.add(wrapped);
      startTransport();
      if (resumeSettings && (announcedSettings || role === "follower")) {
        void readSettings();
      }

      return () => {
        set.delete(wrapped);
        if (!set.size && listeners.get(eventType) === set) listeners.delete(eventType);
        if (!hasListeners()) {
          if (role === "leader") {
            postBc({ type: "RESIGN", tabId, leaderTerm });
          }
          pausedByHidden = false;
          stopAllConnections(true);
        }
      };
    },
    retrySettings() {
      clearSnapshotRetry();
      if (running || role === "follower") {
        void readSettings();
      } else {
        startTransport();
      }
    },
    workspaceBindingCommitted() {
      bindingRevision++;
    },
    getState() {
      return {
        role,
        running,
        pausedByHidden,
        authFailed,
        bcDegraded,
        leaderTerm,
        currentLeaderId,
        currentLeaderTerm,
        cachedSettings,
      };
    },
    dispose() {
      disposed = true;
      if (role === "leader") {
        postBc({ type: "RESIGN", tabId, leaderTerm });
      }
      stopAllConnections(true);
      unsubAuth();
      unsubSession();
      listeners.clear();
      lastStatefulEvents.clear();
    },
  };
}

const defaultManager = createEventsManager();

// A settings read started before a local commit can still be returning its old binding.
export function workspaceBindingCommitted() {
  defaultManager.workspaceBindingCommitted();
}

export function retrySettings() {
  defaultManager.retrySettings();
}

/**
 * Subscribe to a single event type on the shared `/api/events` connection.
 * Returns an unsubscribe function.
 */
export function subscribeToEvent<T>(eventType: string, listener: (data: T) => void): () => void {
  return defaultManager.subscribeToEvent(eventType, listener);
}
