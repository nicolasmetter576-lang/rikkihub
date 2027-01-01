import test, { type TestContext } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import ts from "typescript";
import {
  ApiError,
  fetchSettingsSnapshot,
  type ConditionalJsonResponse,
  type SSECallbacks,
  webLoginGeneration,
} from "../app/services/api";
import {
  createEventsManager,
  EVENT_SETTINGS,
  EVENT_WORK_CHANGED,
  EVENTS_BC_HEARTBEAT_MS,
  EVENTS_BC_LEASE_MS,
  EVENTS_HIDDEN_RELEASE_MS,
  type BroadcastChannelLike,
  type EventsBroadcastMessage,
} from "../app/services/events";
import { createConversationStream } from "../app/lib/conversation-stream";
import { displayScriptsSignature } from "../app/overlay/lib/tavern";
import { conversation, snapshot } from "./helpers/conversation-fixtures";

class FakeBroadcastBus {
  private channels = new Set<FakeChannel>();
  readonly messages: EventsBroadcastMessage[] = [];

  create(name: string, opts?: { throwOnPost?: boolean }): BroadcastChannelLike {
    const ch = new FakeChannel(this, name, Boolean(opts?.throwOnPost));
    this.channels.add(ch);
    return ch;
  }

  broadcast(sender: FakeChannel, message: EventsBroadcastMessage) {
    this.messages.push(message);
    for (const peer of Array.from(this.channels)) {
      if (peer === sender || peer.closed || peer.name !== sender.name) continue;
      peer.onmessage?.({ data: message });
    }
  }

  remove(channel: FakeChannel) {
    this.channels.delete(channel);
  }
}

class FakeChannel implements BroadcastChannelLike {
  onmessage: ((event: { data: unknown }) => void) | null = null;
  onmessageerror: ((event: unknown) => void) | null = null;
  closed = false;

  constructor(
    private readonly bus: FakeBroadcastBus,
    readonly name: string,
    private readonly throwOnPost: boolean,
  ) {}

  postMessage(message: EventsBroadcastMessage): void {
    if (this.closed || this.throwOnPost) {
      throw new Error("BroadcastChannel postMessage failed");
    }
    this.bus.broadcast(this, message);
  }

  close(): void {
    this.closed = true;
    this.bus.remove(this);
  }
}

function createVisibilityController(initial: "visible" | "hidden" = "visible") {
  let state: "visible" | "hidden" = initial;
  const listeners = new Set<() => void>();
  return {
    getVisibilityState: () => state,
    addVisibilityListener: (listener: () => void) => {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
    set(next: "visible" | "hidden") {
      state = next;
      for (const listener of Array.from(listeners)) listener();
    },
  };
}

function flushMicrotasks(): Promise<void> {
  return new Promise((resolve) => setImmediate(resolve));
}

test("fetchSettingsSnapshot attaches If-None-Match on matching generation, reuses 304, and retries unconditionally if missing body", async () => {
  const requests: Array<{ url: string; ifNoneMatch?: string | null }> = [];
  const sample = { theme: "dark", revision: 1 };

  const fetcher200 = async <T>(
    url: string,
    options?: { ifNoneMatch?: string | null },
  ): Promise<ConditionalJsonResponse<T>> => {
    requests.push({ url, ifNoneMatch: options?.ifNoneMatch ?? null });
    return {
      status: 200,
      notModified: false,
      etag: '"sha256-v1"',
      data: sample as unknown as T,
      loginGeneration: webLoginGeneration,
    };
  };

  const initial = await fetchSettingsSnapshot(null, undefined, fetcher200);
  assert.equal(initial.fromCache, false);
  assert.equal(initial.etag, '"sha256-v1"');
  assert.deepEqual(initial.data, sample);
  assert.equal(requests[0].ifNoneMatch, null);

  // Matching generation + ETag -> sends If-None-Match, reuses local snapshot on 304
  const fetcher304 = async <T>(
    url: string,
    options?: { ifNoneMatch?: string | null },
  ): Promise<ConditionalJsonResponse<T>> => {
    requests.push({ url, ifNoneMatch: options?.ifNoneMatch ?? null });
    return {
      status: 304,
      notModified: true,
      etag: '"sha256-v1"',
      data: null,
      loginGeneration: webLoginGeneration,
    };
  };

  const cachedHit = await fetchSettingsSnapshot(
    {
      data: initial.data,
      etag: initial.etag,
      loginGeneration: initial.loginGeneration,
    },
    undefined,
    fetcher304,
  );
  assert.equal(cachedHit.fromCache, true);
  assert.strictEqual(cachedHit.data, sample);
  assert.equal(cachedHit.etag, '"sha256-v1"');
  assert.equal(requests[1].ifNoneMatch, '"sha256-v1"');

  // Stale loginGeneration -> must NOT send If-None-Match
  const staleGenRes = await fetchSettingsSnapshot(
    {
      data: sample,
      etag: '"sha256-v1"',
      loginGeneration: webLoginGeneration + 99,
    },
    undefined,
    fetcher200,
  );
  assert.equal(staleGenRes.fromCache, false);
  assert.equal(requests[2].ifNoneMatch, null);

  // Unexpected 304 without reusable cached entity -> performs one unconditional re-fetch without If-None-Match
  let calls = 0;
  const unexpected304Then200 = async <T>(
    url: string,
    options?: { ifNoneMatch?: string | null },
  ): Promise<ConditionalJsonResponse<T>> => {
    calls += 1;
    requests.push({ url, ifNoneMatch: options?.ifNoneMatch ?? null });
    if (calls === 1) {
      return {
        status: 304,
        notModified: true,
        etag: null,
        data: null,
        loginGeneration: webLoginGeneration,
      };
    }
    return {
      status: 200,
      notModified: false,
      etag: null,
      data: { theme: "desktop-plain" } as unknown as T,
      loginGeneration: webLoginGeneration,
    };
  };

  const recovered = await fetchSettingsSnapshot(null, undefined, unexpected304Then200);
  assert.equal(calls, 2);
  assert.equal(recovered.fromCache, false);
  assert.equal(recovered.etag, null);
  assert.deepEqual(recovered.data, { theme: "desktop-plain" });
});

test("events manager releases /api/events after 20s hidden, reconnects on visible, and revalidates settings snapshot via ETag", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval", "Date"] });
  const visibility = createVisibilityController("visible");
  const sseConnections: Array<{ callbacks: SSECallbacks<unknown>; signal: AbortSignal }> = [];
  const snapshotCalls: Array<{ cachedEtag: string | null }> = [];
  const receivedSettings: unknown[] = [];

  const manager = createEventsManager({
    tabId: "tab-solo",
    createBroadcastChannel: () => null, // direct single-tab mode
    getVisibilityState: visibility.getVisibilityState,
    addVisibilityListener: visibility.addVisibilityListener,
    addPageHideListener: () => () => {},
    onAuthRequired: () => () => {},
    onSessionChanged: () => () => {},
    connectSse: (callbacks, signal) => {
      sseConnections.push({ callbacks, signal });
      callbacks.onOpen?.();
    },
    loadSettingsSnapshot: async (cached) => {
      snapshotCalls.push({ cachedEtag: cached?.etag ?? null });
      if (cached?.etag === '"etag-1"') {
        return {
          data: cached.data,
          etag: '"etag-1"',
          fromCache: true,
          loginGeneration: 0,
        };
      }
      return {
        data: { revision: 1 },
        etag: '"etag-1"',
        fromCache: false,
        loginGeneration: 0,
      };
    },
  });
  t.after(() => manager.dispose());

  const unsub = manager.subscribeToEvent(EVENT_SETTINGS, (data) => receivedSettings.push(data));
  assert.equal(sseConnections.length, 1);
  assert.equal(manager.getState().role, "direct");
  assert.equal(sseConnections[0].signal.aborted, false);

  // Server pushes settings_changed -> loads initial snapshot and stores ETag
  sseConnections[0].callbacks.onMessage({ event: "settings_changed", data: {} });
  await flushMicrotasks();
  assert.equal(snapshotCalls.length, 1);
  assert.equal(snapshotCalls[0].cachedEtag, null);
  assert.deepEqual(receivedSettings, [{ revision: 1 }]);

  // Hide briefly (< 20s) and return visible -> must NOT disconnect
  visibility.set("hidden");
  t.mock.timers.tick(EVENTS_HIDDEN_RELEASE_MS - 1_000);
  assert.equal(sseConnections[0].signal.aborted, false);
  visibility.set("visible");
  t.mock.timers.tick(5_000);
  assert.equal(sseConnections[0].signal.aborted, false);
  assert.equal(sseConnections.length, 1);

  // Hide >= 20s -> aborts SSE connection and marks pausedByHidden
  visibility.set("hidden");
  t.mock.timers.tick(EVENTS_HIDDEN_RELEASE_MS);
  assert.equal(sseConnections[0].signal.aborted, true);
  assert.equal(manager.getState().pausedByHidden, true);

  // Return visible -> reconnects immediately and revalidates settings snapshot using cached ETag
  visibility.set("visible");
  await flushMicrotasks();
  assert.equal(sseConnections.length, 2);
  assert.equal(sseConnections[1].signal.aborted, false);
  assert.equal(snapshotCalls.length, 2);
  assert.equal(snapshotCalls[1].cachedEtag, '"etag-1"');

  // Verify no 12s forced rotation exists: stay visible for 60s -> still same single connection
  t.mock.timers.tick(60_000);
  assert.equal(sseConnections.length, 2);
  assert.equal(sseConnections[1].signal.aborted, false);

  unsub();
});

test("BroadcastChannel shares single /api/events SSE across tabs with 3s heartbeat, 10s lease failover, and AUTH_INVALID independent verification", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval", "Date"] });
  const bus = new FakeBroadcastBus();
  const visA = createVisibilityController("visible");
  const visB = createVisibilityController("visible");

  const sseA: Array<{ callbacks: SSECallbacks<unknown>; signal: AbortSignal }> = [];
  const sseB: Array<{ callbacks: SSECallbacks<unknown>; signal: AbortSignal }> = [];
  const eventsA: unknown[] = [];
  const eventsB: unknown[] = [];
  let verifyBCalls = 0;
  let verifyBBehavior: "ok" | "401" = "ok";

  const tabA = createEventsManager({
    tabId: "tab-a",
    createBroadcastChannel: (name) => bus.create(name),
    getVisibilityState: visA.getVisibilityState,
    addVisibilityListener: visA.addVisibilityListener,
    addPageHideListener: () => () => {},
    onAuthRequired: () => () => {},
    onSessionChanged: () => () => {},
    electionWaitMs: () => 100,
    now: () => Date.now(),
    connectSse: (callbacks, signal) => {
      sseA.push({ callbacks, signal });
      callbacks.onOpen?.();
    },
    loadSettingsSnapshot: async () => ({
      data: { rev: 1 },
      etag: '"e1"',
      fromCache: false,
      loginGeneration: 0,
    }),
  });

  const tabB = createEventsManager({
    tabId: "tab-b",
    createBroadcastChannel: (name) => bus.create(name),
    getVisibilityState: visB.getVisibilityState,
    addVisibilityListener: visB.addVisibilityListener,
    addPageHideListener: () => () => {},
    onAuthRequired: () => () => {},
    onSessionChanged: () => () => {},
    electionWaitMs: () => 100,
    now: () => Date.now(),
    connectSse: (callbacks, signal) => {
      sseB.push({ callbacks, signal });
      callbacks.onOpen?.();
    },
    loadSettingsSnapshot: async () => ({
      data: { rev: 1 },
      etag: '"e1"',
      fromCache: false,
      loginGeneration: 0,
    }),
    verifyAuth: async () => {
      verifyBCalls += 1;
      if (verifyBBehavior === "401") {
        throw new ApiError("Unauthorized", 401);
      }
    },
  });
  t.after(() => {
    tabA.dispose();
    tabB.dispose();
  });

  // Tab A starts first and wins election -> opens SSE
  tabA.subscribeToEvent(EVENT_WORK_CHANGED, (data) => eventsA.push(data));
  t.mock.timers.tick(100);
  assert.equal(tabA.getState().role, "leader");
  assert.equal(tabA.getState().leaderTerm, 1);
  assert.equal(sseA.length, 1);

  // Tab B joins -> sees Tab A's HEARTBEAT reply to HELLO -> becomes follower with 0 SSE connections
  tabB.subscribeToEvent(EVENT_WORK_CHANGED, (data) => eventsB.push(data));
  t.mock.timers.tick(150);
  assert.equal(tabB.getState().role, "follower");
  assert.equal(tabB.getState().currentLeaderId, "tab-a");
  assert.equal(tabB.getState().currentLeaderTerm, 1);
  assert.equal(sseB.length, 0);

  // Leader relays SSE event to follower
  sseA[0].callbacks.onMessage({ event: EVENT_WORK_CHANGED, data: { id: "w-1" } });
  assert.deepEqual(eventsA, [{ id: "w-1" }]);
  assert.deepEqual(eventsB, [{ id: "w-1" }]);

  // Leader emits periodic 3s HEARTBEAT keeping follower lease alive
  const heartbeatsBefore = bus.messages.filter((m) => m.type === "HEARTBEAT").length;
  t.mock.timers.tick(EVENTS_BC_HEARTBEAT_MS);
  const heartbeatsAfter = bus.messages.filter((m) => m.type === "HEARTBEAT").length;
  assert.ok(heartbeatsAfter > heartbeatsBefore, "leader should emit 3s heartbeat");
  assert.equal(sseB.length, 0, "follower must keep 0 SSE connections while leader is healthy");

  // Leader goes hidden > 20s -> resigns & closes SSE -> follower immediately promotes to leader with term 2
  visA.set("hidden");
  t.mock.timers.tick(EVENTS_HIDDEN_RELEASE_MS);
  assert.equal(sseA[0].signal.aborted, true);
  t.mock.timers.tick(100);
  assert.equal(tabB.getState().role, "leader");
  assert.equal(tabB.getState().leaderTerm, 2);
  assert.equal(sseB.length, 1);

  // Tab A returns visible -> becomes follower of Tab B (term 2)
  visA.set("visible");
  t.mock.timers.tick(150);
  assert.equal(tabA.getState().role, "follower");
  assert.equal(tabA.getState().currentLeaderId, "tab-b");
  assert.equal(tabA.getState().currentLeaderTerm, 2);

  // Now simulate Tab A sending a spoofed/stale AUTH_INVALID while Tab B is follower,
  // or leader hitting 401: verify follower independently verifies before locking.
  // First make Tab A leader again by hiding Tab B for 20s.
  visB.set("hidden");
  t.mock.timers.tick(EVENTS_HIDDEN_RELEASE_MS);
  t.mock.timers.tick(100);
  assert.equal(tabA.getState().role, "leader");
  visB.set("visible");
  t.mock.timers.tick(150);
  assert.equal(tabB.getState().role, "follower");

  // Case 1: Tab A receives 401 and broadcasts AUTH_INVALID, but Tab B's independent verifyAuth SUCCEEDS -> Tab B stays unlocked!
  verifyBBehavior = "ok";
  sseA[sseA.length - 1].callbacks.onError?.(new ApiError("Unauthorized", 401));
  await flushMicrotasks();
  assert.equal(tabA.getState().authFailed, true);
  assert.equal(verifyBCalls, 1);
  assert.equal(tabB.getState().authFailed, false, "follower must NOT lock if independent verify succeeds");
  t.mock.timers.tick(100);
  assert.equal(tabB.getState().role, "leader", "unlocked follower takes over as leader");

  // Case 2: Simulate another tab broadcasting AUTH_INVALID when verifyAuth returns 401 -> Tab B locks
  const peerChannel = bus.create("rikkihub:events:v1");
  verifyBBehavior = "401";
  peerChannel.postMessage({ type: "AUTH_INVALID", tabId: "tab-c", leaderTerm: 99 });
  await flushMicrotasks();
  assert.equal(verifyBCalls, 2);
  assert.equal(tabB.getState().authFailed, true, "follower locks after independent 401 verification");
  peerChannel.close();
});

test("BroadcastChannel silent leader crash triggers 10s lease expiry failover, and postMessage error degrades smoothly to direct SSE", (t) => {
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval", "Date"] });
  const bus = new FakeBroadcastBus();
  const sseB: Array<{ callbacks: SSECallbacks<unknown>; signal: AbortSignal }> = [];

  // Silent leader channel that sends one heartbeat then disappears without RESIGN
  const ghostLeader = bus.create("rikkihub:events:v1");

  const tabB = createEventsManager({
    tabId: "tab-follower",
    createBroadcastChannel: (name) => bus.create(name),
    getVisibilityState: () => "visible",
    addVisibilityListener: () => () => {},
    addPageHideListener: () => () => {},
    onAuthRequired: () => () => {},
    onSessionChanged: () => () => {},
    electionWaitMs: () => 50,
    now: () => Date.now(),
    connectSse: (callbacks, signal) => {
      sseB.push({ callbacks, signal });
      callbacks.onOpen?.();
    },
  });
  t.after(() => {
    tabB.dispose();
    ghostLeader.close();
  });

  ghostLeader.onmessage = ({ data }) => {
    const msg = data as EventsBroadcastMessage;
    if (msg.type === "HELLO") {
      ghostLeader.postMessage({ type: "HEARTBEAT", tabId: "ghost-leader", leaderTerm: 5 });
      // Crash immediately: stop responding forever
      ghostLeader.onmessage = null;
    }
  };

  tabB.subscribeToEvent(EVENT_WORK_CHANGED, () => {});
  assert.equal(tabB.getState().role, "follower");
  assert.equal(sseB.length, 0);

  // Before 10s lease expires, still follower
  t.mock.timers.tick(EVENTS_BC_LEASE_MS - EVENTS_BC_HEARTBEAT_MS);
  assert.equal(tabB.getState().role, "follower");
  assert.equal(sseB.length, 0);

  // After >= 10s lease expiry + watch tick + election wait, promotes to leader
  t.mock.timers.tick(EVENTS_BC_HEARTBEAT_MS * 2);
  t.mock.timers.tick(60);
  assert.equal(tabB.getState().role, "leader");
  assert.equal(tabB.getState().leaderTerm, 6);
  assert.equal(sseB.length, 1);

  // Now verify broken BroadcastChannel (postMessage throws) degrades smoothly to direct SSE
  const sseDegraded: Array<{ callbacks: SSECallbacks<unknown>; signal: AbortSignal }> = [];
  const degraded = createEventsManager({
    tabId: "tab-broken-bc",
    createBroadcastChannel: (name) => bus.create(name, { throwOnPost: true }),
    getVisibilityState: () => "visible",
    addVisibilityListener: () => () => {},
    addPageHideListener: () => () => {},
    onAuthRequired: () => () => {},
    onSessionChanged: () => () => {},
    connectSse: (callbacks, signal) => {
      sseDegraded.push({ callbacks, signal });
      callbacks.onOpen?.();
    },
  });
  t.after(() => degraded.dispose());

  degraded.subscribeToEvent(EVENT_WORK_CHANGED, () => {});
  assert.equal(degraded.getState().bcDegraded, true);
  assert.equal(degraded.getState().role, "direct");
  assert.equal(sseDegraded.length, 1);
});

// ---- conversations.tsx useConversationDetail hidden pause test ----

function extractExecutable(path: string, name: string, bindings: Record<string, unknown>) {
  const source = ts.createSourceFile(
    path,
    readFileSync(new URL(`../app/${path}`, import.meta.url), "utf8"),
    ts.ScriptTarget.Latest,
    true,
    ts.ScriptKind.TSX,
  );
  const matches: ts.Node[] = [];
  const visit = (node: ts.Node) => {
    if (ts.isFunctionDeclaration(node) && node.name?.text === name) matches.push(node);
    ts.forEachChild(node, visit);
  };
  visit(source);
  assert.equal(matches.length, 1, `${path}: unique executable ${name}`);
  const compiled = ts.transpileModule(`${matches[0].getText(source)}\nreturn ${name};`, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.None },
  }).outputText;
  return new Function(...Object.keys(bindings), compiled)(...Object.values(bindings));
}

function createConversationHookHarness(t: TestContext) {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const slots: Array<{ value?: any; deps?: unknown[]; cleanup?: () => void }> = [];
  let cursor = 0;
  let effects: Array<() => void> = [];
  const changed = (old: unknown[] | undefined, deps: unknown[]) =>
    !old || old.length !== deps.length || deps.some((value, i) => !Object.is(value, old[i]));

  const React = {
    useRef: (value: unknown) => {
      const index = cursor++;
      slots[index] ??= { value: { current: value } };
      return slots[index].value;
    },
    useMemo: (fn: () => unknown, deps: unknown[]) => {
      const index = cursor++;
      if (changed(slots[index]?.deps, deps)) slots[index] = { value: fn(), deps };
      return slots[index].value;
    },
    useCallback: (fn: unknown) => fn,
    useSyncExternalStore: (_subscribe: unknown, getSnapshot: () => unknown) => getSnapshot(),
    useEffect: (fn: () => (() => void) | void, deps: unknown[]) => {
      const index = cursor++;
      const previous = slots[index];
      if (!changed(previous?.deps, deps)) return;
      slots[index] = { deps, cleanup: previous?.cleanup };
      effects.push(() => {
        previous?.cleanup?.();
        slots[index].cleanup = fn() || undefined;
      });
    },
  };

  let visibilityState: "visible" | "hidden" = "visible";
  const docListeners = new Set<() => void>();
  const fakeDocument = {
    get visibilityState() {
      return visibilityState;
    },
    addEventListener(type: string, listener: () => void) {
      if (type === "visibilitychange") docListeners.add(listener);
    },
    removeEventListener(type: string, listener: () => void) {
      if (type === "visibilitychange") docListeners.delete(listener);
    },
  };

  const connections: Array<{ url: string; callbacks: SSECallbacks<unknown>; signal: AbortSignal }> = [];
  const settings = { tavern: { regexScripts: [] }, assistants: [] };
  const hook = extractExecutable("routes/conversations.tsx", "useConversationDetail", {
    React,
    document: fakeDocument,
    createConversationStream,
    displayScriptsSignature,
    useTranslation: () => ({ t: (k: string) => k }),
    useSettingsStore: (select: (s: unknown) => unknown) => select({ settings }),
    useAppStore: { getState: () => ({ setClockOffset: () => {}, firstSends: {} }) },
    toConversationSummaryUpdate: (d: unknown) => d,
    sse: (url: string, callbacks: SSECallbacks<unknown>, { signal }: { signal: AbortSignal }) => {
      connections.push({ url, callbacks, signal });
      return Promise.resolve();
    },
  });

  const render = (id: string | null = "A") => {
    cursor = 0;
    const result = hook(id, () => {});
    const pending = effects;
    effects = [];
    pending.forEach((fn) => fn());
    return result;
  };
  const setVisibility = (next: "visible" | "hidden") => {
    visibilityState = next;
    for (const listener of Array.from(docListeners)) listener();
  };
  const emit = <T extends { type: string }>(data: T, index = connections.length - 1) =>
    connections[index].callbacks.onMessage({ event: data.type, data });

  t.after(() => slots.forEach((slot) => slot.cleanup?.()));
  return { connections, render, setVisibility, emit };
}

test("useConversationDetail pauses idle /stream after 20s hidden, stays open while generating, and reconnects on visible", (t) => {
  const h = createConversationHookHarness(t);
  h.render("A");
  assert.equal(h.connections.length, 1);

  // Idle conversation (isGenerating = false)
  h.emit(snapshot(1, { ...conversation("A", 10), isGenerating: false }));
  h.render("A");

  // Hide < 20s -> still open
  h.setVisibility("hidden");
  t.mock.timers.tick(19_000);
  assert.equal(h.connections[0].signal.aborted, false);

  // Reach 20s -> stream aborted to free HTTP/1.1 connection slot
  t.mock.timers.tick(1_000);
  assert.equal(h.connections[0].signal.aborted, true);

  // Return visible -> reconnects immediately
  h.setVisibility("visible");
  assert.equal(h.connections.length, 2);
  assert.equal(h.connections[1].signal.aborted, false);

  // Now conversation IS generating -> hiding > 20s MUST NOT disconnect!
  const generatingConv = { ...conversation("A", 20), isGenerating: true };
  h.emit(snapshot(2, generatingConv));
  h.render("A");
  h.setVisibility("hidden");
  t.mock.timers.tick(60_000);
  assert.equal(
    h.connections[1].signal.aborted,
    false,
    "generating conversation stream must remain open while hidden",
  );

  // Generation finishes while still hidden -> pauses 20s after completion
  const settledConv = { ...conversation("A", 30), isGenerating: false };
  h.emit(snapshot(3, settledConv));
  t.mock.timers.tick(19_000);
  assert.equal(h.connections[1].signal.aborted, false);
  t.mock.timers.tick(1_000);
  assert.equal(h.connections[1].signal.aborted, true);

  // Return visible -> immediately reconnects
  h.setVisibility("visible");
  assert.equal(h.connections.length, 3);
  assert.equal(h.connections[2].signal.aborted, false);

  // Terminal 404 stream must NOT restart on hide/show cycle
  h.connections[2].callbacks.onError?.(Object.assign(new Error("not found"), { code: 404 }));
  h.setVisibility("hidden");
  t.mock.timers.tick(30_000);
  h.setVisibility("visible");
  assert.equal(h.connections.length, 3);
});
