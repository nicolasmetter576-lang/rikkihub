import assert from "node:assert/strict";
import test from "node:test";
import { createStore } from "zustand/vanilla";

import {
  connectDesktopDraftStorage,
  DESKTOP_DRAFT_SCOPES,
  type DesktopDraftBatchRequest,
  type DesktopDraftScope,
  type DesktopDraftSyncStore,
} from "../app/lib/desktop-draft-sync";
import {
  attachReadingPosition,
  isReadingScrollKeyIntent,
  type ReadingAnchor,
  type ReadingPositionElement,
  type ReadingPositionStickState,
  type ReadingPositionViewport,
} from "../app/lib/reading-position";
import type { Draft, EditingSession } from "../app/stores/slices/types";

type SyncState = {
  drafts: Record<string, Draft>;
  editors: Record<string, EditingSession>;
  homeDraftKeys: Record<string, string>;
  firstSends: Record<string, { assistantId: string; draft: Draft }>;
  draftPositions: Record<string, { start: number; end: number; offset: number }>;
  readingPositions: Record<string, ReadingAnchor>;
  jump: { id: string } | null;
  draftsReady: boolean;
  draftStorageError: "full" | "failed" | null;
};

function createTestStore(initial: Partial<SyncState> = {}) {
  return createStore<SyncState>()(() => ({
    drafts: {},
    editors: {},
    homeDraftKeys: {},
    firstSends: {},
    draftPositions: {},
    readingPositions: {},
    jump: null,
    draftsReady: false,
    draftStorageError: null,
    ...initial,
  }));
}

interface MockServer {
  db: Record<DesktopDraftScope, Record<string, unknown>>;
  requests: Array<{ method: string; url: string; keepalive?: boolean; headers?: HeadersInit; body?: DesktopDraftBatchRequest }>;
  fetch: typeof fetch;
  failNextGet: boolean;
  failNextPut: boolean;
}

function createMockDraftServer(
  initial: Partial<Record<DesktopDraftScope, Record<string, unknown>>> = {},
): MockServer {
  const db = {} as Record<DesktopDraftScope, Record<string, unknown>>;
  for (const scope of DESKTOP_DRAFT_SCOPES) {
    db[scope] = { ...(initial[scope] ?? {}) };
  }
  const server: MockServer = {
    db,
    requests: [],
    failNextGet: false,
    failNextPut: false,
    fetch: (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      const body =
        typeof init?.body === "string"
          ? (JSON.parse(init.body) as DesktopDraftBatchRequest)
          : undefined;
      server.requests.push({
        method,
        url,
        keepalive: init?.keepalive,
        headers: init?.headers,
        body,
      });
      if (method === "GET") {
        if (server.failNextGet) {
          server.failNextGet = false;
          return new Response("error", { status: 500 });
        }
        return new Response(JSON.stringify(server.db), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      }
      if (method === "PUT") {
        if (server.failNextPut) {
          server.failNextPut = false;
          return new Response("error", { status: 500 });
        }
        if (body) {
          for (const item of body.deletes ?? []) {
            delete server.db[item.scope][item.key];
          }
          for (const item of body.upserts ?? []) {
            server.db[item.scope][item.key] = item.payload;
          }
        }
        return new Response(JSON.stringify({ status: "ok" }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      }
      return new Response("method not allowed", { status: 405 });
    }) as typeof fetch,
  };
  return server;
}

class FakeDocument extends EventTarget {
  visibilityState: DocumentVisibilityState = "visible";
}

const flushMicrotasks = () => new Promise<void>((resolve) => setTimeout(resolve, 0));

test("hydrates all 6 namespaces before setting draftsReady and sends no redundant PUT", async () => {
  const draft: Draft = { text: "unsent draft", parts: [{ type: "image", url: "/api/files/id/1" }] };
  const editor: EditingSession = {
    conversationId: "c1",
    key: "edit:1",
    messageId: "m1",
    sourceParts: [{ type: "text", text: "orig" }],
    textPartIndex: 0,
  };
  const server = createMockDraftServer({
    drafts: { "c1/a1/0/": draft },
    editors: { "c1/a1/0/": editor },
    homeDraftKeys: { a1: "home-xyz" },
    firstSends: { c2: { assistantId: "a1", draft: { text: "first", parts: [] } } },
    draftPositions: { "c1/a1/0/": { start: 3, end: 6, offset: 12 } },
    readingPositions: { "c1/a1/0/": { anchorId: "message-anchor-m5", nodeId: "n5", offset: 24 } },
  });
  const store = createTestStore();
  let errors = 0;

  assert.equal(store.getState().draftsReady, false);
  const disconnect = connectDesktopDraftStorage(() => { errors++; }, {
    fetchImpl: server.fetch,
    store,
    debounceMs: 20,
    windowTarget: new EventTarget(),
    documentTarget: new FakeDocument(),
  });

  await flushMicrotasks();

  assert.equal(errors, 0);
  assert.equal(store.getState().draftsReady, true);
  assert.equal(store.getState().draftStorageError, null);
  assert.deepEqual(store.getState().drafts["c1/a1/0/"], draft);
  assert.deepEqual(store.getState().editors["c1/a1/0/"], editor);
  assert.equal(store.getState().homeDraftKeys.a1, "home-xyz");
  assert.equal(store.getState().firstSends.c2.assistantId, "a1");
  assert.deepEqual(store.getState().draftPositions["c1/a1/0/"], { start: 3, end: 6, offset: 12 });
  assert.deepEqual(store.getState().readingPositions["c1/a1/0/"], {
    anchorId: "message-anchor-m5",
    nodeId: "n5",
    offset: 24,
  });

  await new Promise((r) => setTimeout(r, 40));
  assert.equal(server.requests.filter((req) => req.method === "PUT").length, 0);
  disconnect();
});

test("debounces rapid edits and batches upserts and deletes into one PUT", async () => {
  const server = createMockDraftServer({
    drafts: { old: { text: "remove me", parts: [] } },
  });
  const store = createTestStore();
  const disconnect = connectDesktopDraftStorage(() => {}, {
    fetchImpl: server.fetch,
    store,
    debounceMs: 30,
    windowTarget: new EventTarget(),
    documentTarget: new FakeDocument(),
  });
  await flushMicrotasks();

  store.setState({ drafts: { "k1": { text: "v1", parts: [] } } });
  store.setState({ drafts: { "k1": { text: "v2", parts: [] } } });
  store.setState({
    readingPositions: { "c1/a1/0/": { anchorId: "message-anchor-m9", nodeId: "n9", offset: 10 } },
  });

  // Still inside debounce window: no PUT yet.
  assert.equal(server.requests.filter((r) => r.method === "PUT").length, 0);

  await new Promise((r) => setTimeout(r, 60));

  const puts = server.requests.filter((r) => r.method === "PUT");
  assert.equal(puts.length, 1);
  assert.deepEqual(puts[0].body?.deletes, [{ scope: "drafts", key: "old" }]);
  assert.deepEqual(puts[0].body?.upserts, [
    { scope: "drafts", key: "k1", payload: { text: "v2", parts: [] } },
    {
      scope: "readingPositions",
      key: "c1/a1/0/",
      payload: { anchorId: "message-anchor-m9", nodeId: "n9", offset: 10 },
    },
  ]);
  disconnect();
});

test("pagehide and visibilitychange(hidden) synchronously flush via keepalive without waiting for debounce", async () => {
  const server = createMockDraftServer();
  const store = createTestStore();
  const win = new EventTarget();
  const doc = new FakeDocument();

  const disconnect = connectDesktopDraftStorage(() => {}, {
    fetchImpl: server.fetch,
    store,
    debounceMs: 10_000,
    windowTarget: win,
    documentTarget: doc,
  });
  await flushMicrotasks();

  // Edit draft with huge debounce window, then trigger pagehide.
  store.setState({ drafts: { "home-1": { text: "before close", parts: [] } } });
  assert.equal(server.requests.filter((r) => r.method === "PUT").length, 0);

  win.dispatchEvent(new Event("pagehide"));

  // Synchronously dispatched before any timer!
  const putsAfterHide = server.requests.filter((r) => r.method === "PUT");
  assert.equal(putsAfterHide.length, 1);
  assert.equal(putsAfterHide[0].keepalive, true);
  assert.equal(
    (putsAfterHide[0].headers as Record<string, string>)["Content-Type"],
    "application/json",
  );
  assert.deepEqual(putsAfterHide[0].body?.upserts, [
    { scope: "drafts", key: "home-1", payload: { text: "before close", parts: [] } },
  ]);

  // A readingPosition captured during pagehide (even after our listener ran) also flushes immediately!
  store.setState({
    readingPositions: { "c1/a1/0/": { anchorId: "message-anchor-m4", nodeId: "n4", offset: 8 } },
  });
  assert.equal(server.requests.filter((r) => r.method === "PUT").length, 2);
  assert.equal(server.requests.filter((r) => r.method === "PUT")[1].keepalive, true);

  // Returning to visible resumes normal debouncing; hiding again flushes via keepalive.
  win.dispatchEvent(new Event("pageshow"));
  store.setState({ drafts: { "home-1": { text: "tab switch", parts: [] } } });
  assert.equal(server.requests.filter((r) => r.method === "PUT").length, 2);

  doc.visibilityState = "hidden";
  doc.dispatchEvent(new Event("visibilitychange"));
  const putsAfterHidden = server.requests.filter((r) => r.method === "PUT");
  assert.equal(putsAfterHidden.length, 3);
  assert.equal(putsAfterHidden[2].keepalive, true);
  disconnect();
});

test("simulating port-change restart restores drafts, editors, and readingPositions from server", async () => {
  const server = createMockDraftServer();
  const win1 = new EventTarget();
  const doc1 = new FakeDocument();

  // Session 1 on port 18765
  const storePort1 = createTestStore();
  const disconnect1 = connectDesktopDraftStorage(() => {}, {
    fetchImpl: server.fetch,
    store: storePort1,
    debounceMs: 5_000,
    windowTarget: win1,
    documentTarget: doc1,
  });
  await flushMicrotasks();

  storePort1.setState({
    drafts: {
      "conv-9/a1/0/": {
        text: "half typed across port restart",
        parts: [{ type: "image", url: "/api/files/id/42" }],
      },
    },
    editors: {
      "conv-9/a1/0/": {
        conversationId: "conv-9",
        key: "edit:m2",
        messageId: "m2",
        sourceParts: [{ type: "text", text: "original" }],
        textPartIndex: 0,
      },
    },
    readingPositions: {
      "conv-9/a1/0/": { anchorId: "message-anchor-m7", nodeId: "n7", offset: -14 },
    },
  });
  win1.dispatchEvent(new Event("pagehide"));
  disconnect1();
  await flushMicrotasks();

  // Session 2 on port 18766 with brand-new empty store (no IndexedDB shared across ports!)
  const storePort2 = createTestStore();
  const disconnect2 = connectDesktopDraftStorage(() => {}, {
    fetchImpl: server.fetch,
    store: storePort2,
    debounceMs: 50,
    windowTarget: new EventTarget(),
    documentTarget: new FakeDocument(),
  });
  await flushMicrotasks();

  assert.equal(storePort2.getState().draftsReady, true);
  assert.equal(storePort2.getState().drafts["conv-9/a1/0/"]?.text, "half typed across port restart");
  assert.equal(storePort2.getState().drafts["conv-9/a1/0/"]?.parts.length, 1);
  assert.equal(storePort2.getState().editors["conv-9/a1/0/"]?.messageId, "m2");
  assert.deepEqual(storePort2.getState().readingPositions["conv-9/a1/0/"], {
    anchorId: "message-anchor-m7",
    nodeId: "n7",
    offset: -14,
  });
  disconnect2();
});

test("reports storage errors once, re-queues failed batch, and clears error after recovery", async () => {
  const server = createMockDraftServer();
  const store = createTestStore();
  let errorCount = 0;

  const disconnect = connectDesktopDraftStorage(() => { errorCount++; }, {
    fetchImpl: server.fetch,
    store,
    debounceMs: 20,
    windowTarget: new EventTarget(),
    documentTarget: new FakeDocument(),
  });
  await flushMicrotasks();

  server.failNextPut = true;
  store.setState({ drafts: { d1: { text: "must survive retry", parts: [] } } });
  await new Promise((r) => setTimeout(r, 50));

  assert.equal(errorCount, 1);
  assert.equal(store.getState().draftStorageError, "failed");
  assert.equal(server.db.drafts.d1, undefined);

  // Subsequent edit flushes both the re-queued d1 and new d2 and clears the error flag.
  store.setState({
    drafts: {
      d1: { text: "must survive retry", parts: [] },
      d2: { text: "second", parts: [] },
    },
  });
  await new Promise((r) => setTimeout(r, 50));

  assert.equal(errorCount, 1);
  assert.equal(store.getState().draftStorageError, null);
  assert.deepEqual(server.db.drafts.d1, { text: "must survive retry", parts: [] });
  assert.deepEqual(server.db.drafts.d2, { text: "second", parts: [] });
  disconnect();
});

class FakeViewport extends EventTarget implements ReadingPositionViewport {
  scrollTop = 0;
  scrollHeight: number;
  clientHeight: number;
  readonly anchors: Array<{ id: string; nodeId: string; top: number; height: number }>;
  readonly elements: ReadingPositionElement[];

  constructor(options: { messageCount: number; messageHeight: number; clientHeight: number }) {
    super();
    this.clientHeight = options.clientHeight;
    this.scrollHeight = options.messageCount * options.messageHeight;
    this.anchors = Array.from({ length: options.messageCount }, (_, idx) => ({
      id: `message-anchor-m${idx + 1}`,
      nodeId: `n${idx + 1}`,
      top: idx * options.messageHeight,
      height: options.messageHeight,
    }));
    this.elements = this.anchors.map((anchor) => ({
      id: anchor.id,
      getAttribute: (name: string) => (name === "data-chat-node" ? anchor.nodeId : null),
      getBoundingClientRect: () => ({
        top: anchor.top - this.scrollTop,
        bottom: anchor.top + anchor.height - this.scrollTop,
      }),
    }));
  }

  contains(node: unknown): boolean {
    return this.elements.includes(node as ReadingPositionElement);
  }

  getBoundingClientRect() {
    return { top: 0, bottom: this.clientHeight };
  }

  getElementById(id: string): ReadingPositionElement | null {
    return this.elements.find((el) => el.id === id) ?? null;
  }

  querySelector(selector: string): ReadingPositionElement | null {
    const match = /^\[data-chat-node="([^"]+)"\]$/.exec(selector);
    if (!match) return null;
    return this.elements.find((el) => el.getAttribute("data-chat-node") === match[1]) ?? null;
  }

  querySelectorAll(selector: string): Iterable<ReadingPositionElement> {
    if (selector === '[id^="message-anchor-"]') return this.elements;
    return [];
  }

  scrollTo(nextScrollTop: number) {
    const max = Math.max(0, this.scrollHeight - this.clientHeight);
    this.scrollTop = Math.max(0, Math.min(nextScrollTop, max));
    this.dispatchEvent(new Event("scroll"));
  }
}

function createManualFrames() {
  let nextId = 1;
  const queue = new Map<number, () => void>();
  return {
    scheduleFrame: (cb: () => void) => {
      const id = nextId++;
      queue.set(id, cb);
      return id;
    },
    cancelFrame: (id: number) => {
      queue.delete(id);
    },
    flushNext: () => {
      const entries = Array.from(queue.entries());
      queue.clear();
      for (const [, cb] of entries) cb();
    },
    flushAll: (limit = 10) => {
      for (let i = 0; i < limit && queue.size > 0; i++) {
        const entries = Array.from(queue.entries());
        queue.clear();
        for (const [, cb] of entries) cb();
      }
    },
  };
}

function createFakeStickState(viewport: FakeViewport): {
  stickState: ReadingPositionStickState;
  stopScroll: () => void;
  stopCalls: () => number;
} {
  let stopCount = 0;
  const stickState: ReadingPositionStickState = {
    isAtBottom: true,
    ignoreScrollToTop: undefined,
    get scrollTop() {
      return viewport.scrollTop;
    },
    set scrollTop(value: number) {
      const max = Math.max(0, viewport.scrollHeight - viewport.clientHeight);
      viewport.scrollTop = Math.max(0, Math.min(value, max));
      stickState.ignoreScrollToTop = viewport.scrollTop;
    },
    get calculatedTargetScrollTop() {
      return Math.max(0, viewport.scrollHeight - 1 - viewport.clientHeight);
    },
  };
  return {
    stickState,
    stopScroll: () => {
      stopCount += 1;
      stickState.isAtBottom = false;
    },
    stopCalls: () => stopCount,
  };
}

test("E8 race: late draftsReady after SSE + stick-to-bottom intermediate scroll + attachment resize restores saved anchor without deleting SQLite", async () => {
  const branch = "conv-long/a1/0/";
  // 26 messages * 282px = 7332px; clientHeight = 727 -> maxScrollTop = 6605.
  // Message m11 starts at 10 * 282 = 2820; offset = -152 -> scrollTop = 2972px.
  const savedAnchor: ReadingAnchor = {
    anchorId: "message-anchor-m11",
    nodeId: "n11",
    offset: -152,
  };
  const savedDraft: Draft = {
    text: "draft with attachment",
    parts: [{ type: "image", url: "/api/files/id/7" }],
  };

  let releaseDraftsGet!: () => void;
  const draftsGetGate = new Promise<void>((resolve) => {
    releaseDraftsGet = resolve;
  });

  const server = createMockDraftServer({
    drafts: { [branch]: savedDraft },
    readingPositions: { [branch]: savedAnchor },
  });
  const delayedFetch: typeof fetch = async (input, init) => {
    if ((init?.method ?? "GET").toUpperCase() === "GET") {
      await draftsGetGate;
    }
    return server.fetch(input, init);
  };

  const store = createTestStore();
  const win = new EventTarget();
  const doc = new FakeDocument();
  const viewport = new FakeViewport({ messageCount: 26, messageHeight: 282, clientHeight: 727 });
  const frames = createManualFrames();
  const { stickState, stopScroll, stopCalls } = createFakeStickState(viewport);
  let triggerResize: () => void = () => {};
  const previous = { current: null as { id: string; anchor: ReadingAnchor } | null };

  const disconnectSync = connectDesktopDraftStorage(() => {}, {
    fetchImpl: delayedFetch,
    store: store as DesktopDraftSyncStore,
    debounceMs: 25,
    windowTarget: win,
    documentTarget: doc,
  });

  const controller = attachReadingPosition({
    id: "conv-long",
    branch,
    viewport,
    stickState,
    stopScroll,
    canFollow: () => true,
    store,
    previous,
    debounceMs: 25,
    windowTarget: win,
    documentTarget: Object.assign(doc, {
      getElementById: (id: string) => viewport.getElementById(id),
    }),
    observeResize: (_vp, cb) => {
      triggerResize = cb;
      return () => {
        triggerResize = () => {};
      };
    },
    scheduleFrame: frames.scheduleFrame,
    cancelFrame: frames.cancelFrame,
  });

  // Initial mount frame completes while draftsReady === false.
  frames.flushNext();
  assert.equal(store.getState().draftsReady, false);

  // t=496ms: use-stick-to-bottom intermediate frame scrolls to 6532 / 6605 (!nowAtBottom).
  viewport.scrollTo(6532);
  // t=512ms: stick-to-bottom settles at bottom 6604 / 6605 (nowAtBottom === true).
  viewport.scrollTo(6604);

  // Wait past scroll capture debounce: must NOT schedule capture or wipe server anchor before hydration.
  await new Promise((r) => setTimeout(r, 60));
  assert.equal(store.getState().readingPositions[branch], undefined);
  assert.equal(server.requests.filter((req) => req.method === "PUT").length, 0);

  // t=1187ms: delayed GET /api/desktop/drafts resolves and hydrates store.
  releaseDraftsGet();
  await flushMicrotasks();
  assert.equal(store.getState().draftsReady, true);
  assert.deepEqual(store.getState().readingPositions[branch], savedAnchor);

  // React layout effect notifies controller of draftsReady transition.
  controller.onDraftsReady();
  assert.ok(stopCalls() >= 1, "stopScroll must be invoked when restoring anchor");
  assert.equal(stickState.isAtBottom, false);
  assert.equal(viewport.scrollTop, 2972, "viewport must restore to saved middle reading anchor");

  // Browser dispatches async scroll event for programmatic jump while programmaticScroll is guarded.
  viewport.dispatchEvent(new Event("scroll"));
  frames.flushAll();

  // t=1219ms: restored draft + image attachment grows composer, shrinking viewport.clientHeight.
  viewport.clientHeight = 647;
  triggerResize();
  // Even if the browser emits a resize-induced scroll event, it must not pull to bottom or clear anchor.
  viewport.dispatchEvent(new Event("scroll"));
  frames.flushAll();

  // Wait past both scroll capture debounce and desktop draft sync debounce.
  await new Promise((r) => setTimeout(r, 90));

  assert.equal(viewport.scrollTop, 2972, "composer attachment resize must not pull viewport back to bottom");
  assert.deepEqual(store.getState().readingPositions[branch], savedAnchor);
  assert.deepEqual(server.db.readingPositions[branch], savedAnchor);
  assert.equal(
    server.requests.filter((req) => req.method === "PUT").length,
    0,
    "must not emit PUT deleting or overwriting saved readingPositions",
  );

  // Genuine user wheel scroll to bottom AFTER restore DOES clear the anchor as expected.
  viewport.dispatchEvent(new Event("wheel"));
  viewport.scrollTo(viewport.scrollHeight - viewport.clientHeight);
  await new Promise((r) => setTimeout(r, 90));

  assert.equal(store.getState().readingPositions[branch], undefined);
  const puts = server.requests.filter((req) => req.method === "PUT");
  assert.equal(puts.length, 1);
  assert.deepEqual(puts[0].body?.deletes, [{ scope: "readingPositions", key: branch }]);

  controller.destroy();
  disconnectSync();
});

test("E8 race: pre-hydration ResizeObserver + bottom scroll before onDraftsReady still restores anchor without deleting SQLite", async () => {
  const branch = "conv-resize-order/a1/0/";
  const savedAnchor: ReadingAnchor = {
    anchorId: "message-anchor-m8",
    nodeId: "n8",
    offset: -20,
  };
  const store = createTestStore();
  const win = new EventTarget();
  const doc = new FakeDocument();
  const viewport = new FakeViewport({ messageCount: 20, messageHeight: 300, clientHeight: 700 });
  const frames = createManualFrames();
  const { stickState, stopScroll } = createFakeStickState(viewport);
  let triggerResize: () => void = () => {};

  const controller = attachReadingPosition({
    id: "conv-resize-order",
    branch,
    viewport,
    stickState,
    stopScroll,
    canFollow: () => true,
    store,
    previous: { current: null },
    debounceMs: 20,
    windowTarget: win,
    documentTarget: Object.assign(doc, {
      getElementById: (id: string) => viewport.getElementById(id),
    }),
    observeResize: (_vp, cb) => {
      triggerResize = cb;
      return () => {
        triggerResize = () => {};
      };
    },
    scheduleFrame: frames.scheduleFrame,
    cancelFrame: frames.cancelFrame,
  });

  frames.flushNext();
  viewport.scrollTo(viewport.scrollHeight - viewport.clientHeight);

  // Store flips draftsReady = true and hydrates readingPositions BEFORE React calls onDraftsReady().
  store.setState({
    draftsReady: true,
    readingPositions: { [branch]: savedAnchor },
  });
  // Composer resize + bottom scroll occurs before onDraftsReady() runs.
  viewport.clientHeight = 620;
  triggerResize();
  viewport.dispatchEvent(new Event("scroll"));

  // Now React commits onDraftsReady(): must still restore m8 (7 * 300 + 20 = 2120) and preserve store.
  controller.onDraftsReady();
  frames.flushAll();
  await new Promise((r) => setTimeout(r, 50));

  assert.equal(viewport.scrollTop, 2120);
  assert.deepEqual(store.getState().readingPositions[branch], savedAnchor);

  controller.destroy();
});

test("E8 user intent: wheel/touchmove/pointerdown/scroll-keys mark user scroll while editable keys do not", async () => {
  const makeTarget = (
    tagName: string,
    attrs: Record<string, string> = {},
    closestMatch = false,
  ) => ({
    tagName,
    getAttribute: (name: string) => attrs[name] ?? null,
    closest: () => (closestMatch ? {} : null),
  });
  const keyEvent = (
    key: string,
    overrides: Partial<Parameters<typeof isReadingScrollKeyIntent>[0]> = {},
  ) => ({
    key,
    code: key === " " ? "Space" : key,
    altKey: false,
    ctrlKey: false,
    metaKey: false,
    defaultPrevented: false,
    isComposing: false,
    target: makeTarget("BODY") as unknown as EventTarget,
    ...overrides,
  });

  for (const scrollKey of ["PageUp", "PageDown", "ArrowUp", "ArrowDown", "Home", "End", " "]) {
    assert.equal(isReadingScrollKeyIntent(keyEvent(scrollKey)), true, `${scrollKey} on BODY counts as scroll intent`);
    assert.equal(
      isReadingScrollKeyIntent(keyEvent(scrollKey, { target: makeTarget("TEXTAREA") as unknown as EventTarget })),
      false,
      `${scrollKey} inside TEXTAREA must not count as scroll intent`,
    );
    assert.equal(
      isReadingScrollKeyIntent(keyEvent(scrollKey, { target: makeTarget("INPUT") as unknown as EventTarget })),
      false,
      `${scrollKey} inside INPUT must not count as scroll intent`,
    );
    assert.equal(
      isReadingScrollKeyIntent(
        keyEvent(scrollKey, {
          target: makeTarget("DIV", { contenteditable: "true" }) as unknown as EventTarget,
        }),
      ),
      false,
      `${scrollKey} inside contenteditable must not count as scroll intent`,
    );
  }
  assert.equal(isReadingScrollKeyIntent(keyEvent("a")), false);
  assert.equal(isReadingScrollKeyIntent(keyEvent(" ", { ctrlKey: true })), false);
  assert.equal(
    isReadingScrollKeyIntent(keyEvent("ArrowDown", { target: makeTarget("DIV", {}, true) as unknown as EventTarget })),
    false,
  );

  const dispatchKeyDown = (
    targetWin: EventTarget,
    props: { key: string; code: string; target: unknown; ctrlKey?: boolean; metaKey?: boolean; altKey?: boolean },
  ) => {
    const ev = new Event("keydown");
    Object.assign(ev, {
      key: props.key,
      code: props.code,
      altKey: props.altKey ?? false,
      ctrlKey: props.ctrlKey ?? false,
      metaKey: props.metaKey ?? false,
      isComposing: false,
    });
    Object.defineProperty(ev, "target", { value: props.target });
    targetWin.dispatchEvent(ev);
  };

  // Subcase A: typing Space / ArrowUp inside composer textarea before draftsReady must NOT block restore.
  {
    const branch = "conv-composer-keys/a1/0/";
    const savedAnchor: ReadingAnchor = { anchorId: "message-anchor-m15", nodeId: "n15", offset: 0 };
    const store = createTestStore();
    const win = new EventTarget();
    const doc = new FakeDocument();
    const viewport = new FakeViewport({ messageCount: 20, messageHeight: 300, clientHeight: 700 });
    const frames = createManualFrames();
    const { stickState, stopScroll } = createFakeStickState(viewport);

    const controller = attachReadingPosition({
      id: "conv-composer-keys",
      branch,
      viewport,
      stickState,
      stopScroll,
      canFollow: () => true,
      store,
      previous: { current: null },
      debounceMs: 20,
      windowTarget: win,
      documentTarget: Object.assign(doc, {
        activeElement: makeTarget("TEXTAREA") as unknown as Element,
        getElementById: (id: string) => viewport.getElementById(id),
      }),
      observeResize: () => () => {},
      scheduleFrame: frames.scheduleFrame,
      cancelFrame: frames.cancelFrame,
    });

    frames.flushNext();
    viewport.scrollTo(5300);

    dispatchKeyDown(win, { key: " ", code: "Space", target: makeTarget("TEXTAREA") });
    dispatchKeyDown(win, { key: "ArrowUp", code: "ArrowUp", target: makeTarget("TEXTAREA") });

    store.setState({ draftsReady: true, readingPositions: { [branch]: savedAnchor } });
    controller.onDraftsReady();
    frames.flushAll();

    assert.equal(viewport.scrollTop, 4200, "composer editable keys must not cancel late anchor restore");
    assert.deepEqual(store.getState().readingPositions[branch], savedAnchor);
    controller.destroy();
  }

  // Subcase B: genuine user PageUp/touchmove/pointerdown before draftsReady prevents late restore override.
  for (const intent of ["PageUp", "touchmove", "pointerdown"] as const) {
    const branch = `conv-user-scroll-${intent}/a1/0/`;
    const store = createTestStore();
    const win = new EventTarget();
    const doc = new FakeDocument();
    const viewport = new FakeViewport({ messageCount: 20, messageHeight: 300, clientHeight: 700 });
    const frames = createManualFrames();
    const { stickState, stopScroll } = createFakeStickState(viewport);

    const controller = attachReadingPosition({
      id: `conv-user-scroll-${intent}`,
      branch,
      viewport,
      stickState,
      stopScroll,
      canFollow: () => true,
      store,
      previous: { current: null },
      debounceMs: 20,
      windowTarget: win,
      documentTarget: Object.assign(doc, {
        activeElement: makeTarget("BODY") as unknown as Element,
        getElementById: (id: string) => viewport.getElementById(id),
      }),
      observeResize: () => () => {},
      scheduleFrame: frames.scheduleFrame,
      cancelFrame: frames.cancelFrame,
    });

    frames.flushNext();
    viewport.scrollTo(5300);

    if (intent === "PageUp") {
      dispatchKeyDown(win, { key: "PageUp", code: "PageUp", target: makeTarget("BODY") });
    } else {
      viewport.dispatchEvent(new Event(intent));
    }
    viewport.scrollTo(1200);
    await new Promise((r) => setTimeout(r, 40));

    store.setState((state) => ({
      draftsReady: true,
      readingPositions: {
        [branch]:
          state.readingPositions[branch] ?? {
            anchorId: "message-anchor-m15",
            nodeId: "n15",
            offset: 0,
          },
      },
    }));
    controller.onDraftsReady();
    frames.flushAll();

    assert.equal(viewport.scrollTop, 1200, `genuine user ${intent} must not be overridden by late draftsReady`);
    assert.equal(store.getState().readingPositions[branch]?.anchorId, "message-anchor-m5");

    controller.destroy();
  }
});

test("near-bottom within 70px threshold does not persist stale top anchor on hide/destroy", async () => {
  const branch = "conv-near-bottom/a1/0/";
  // 20 messages * 300px = 6000px; clientHeight = 700 -> targetScrollTop = 6000 - 1 - 700 = 5299.
  {
    const store = createTestStore({ draftsReady: true });
    const win = new EventTarget();
    const doc = new FakeDocument();
    const viewport = new FakeViewport({ messageCount: 20, messageHeight: 300, clientHeight: 700 });
    const frames = createManualFrames();
    const { stickState, stopScroll } = createFakeStickState(viewport);

    viewport.scrollTop = 5255; // 44px above calculatedTargetScrollTop (5299), within 70px threshold.
    const controller = attachReadingPosition({
      id: "conv-near-bottom",
      branch,
      viewport,
      stickState,
      stopScroll,
      canFollow: () => true,
      store,
      previous: { current: null },
      debounceMs: 20,
      windowTarget: win,
      documentTarget: Object.assign(doc, {
        getElementById: (id: string) => viewport.getElementById(id),
      }),
      observeResize: () => () => {},
      scheduleFrame: frames.scheduleFrame,
      cancelFrame: frames.cancelFrame,
    });
    frames.flushAll();

    doc.visibilityState = "hidden";
    doc.dispatchEvent(new Event("visibilitychange"));
    assert.equal(
      store.getState().readingPositions[branch],
      undefined,
      "44px from bottom (within 70px threshold) must not persist a stale top anchor on visibilitychange(hidden)",
    );

    controller.destroy();
    assert.equal(
      store.getState().readingPositions[branch],
      undefined,
      "44px from bottom (within 70px threshold) must not persist a stale top anchor on destroy()",
    );
  }

  // 71px from bottom (scrollTop = 5228, target = 5299) is outside the 70px threshold and MUST persist.
  {
    const store = createTestStore({ draftsReady: true });
    const win = new EventTarget();
    const doc = new FakeDocument();
    const viewport = new FakeViewport({ messageCount: 20, messageHeight: 300, clientHeight: 700 });
    const frames = createManualFrames();
    const { stickState, stopScroll } = createFakeStickState(viewport);

    viewport.scrollTop = 5228; // 71px above target (5299)
    const controller = attachReadingPosition({
      id: "conv-near-bottom",
      branch,
      viewport,
      stickState,
      stopScroll,
      canFollow: () => true,
      store,
      previous: { current: null },
      debounceMs: 20,
      windowTarget: win,
      documentTarget: Object.assign(doc, {
        getElementById: (id: string) => viewport.getElementById(id),
      }),
      observeResize: () => () => {},
      scheduleFrame: frames.scheduleFrame,
      cancelFrame: frames.cancelFrame,
    });
    frames.flushAll();

    doc.visibilityState = "hidden";
    doc.dispatchEvent(new Event("visibilitychange"));
    assert.ok(
      store.getState().readingPositions[branch]?.anchorId,
      "71px from bottom (outside 70px threshold) must persist mid-thread reading anchor",
    );
    controller.destroy();
  }

  // Micro wheel-up by 30px from bottom (stickState.isAtBottom = false): viewport shrink must NOT pull back to bottom.
  {
    const store = createTestStore({ draftsReady: true });
    const win = new EventTarget();
    const doc = new FakeDocument();
    const viewport = new FakeViewport({ messageCount: 20, messageHeight: 300, clientHeight: 700 });
    const frames = createManualFrames();
    const { stickState, stopScroll } = createFakeStickState(viewport);
    let triggerResize: () => void = () => {};

    viewport.scrollTop = 5299;
    const controller = attachReadingPosition({
      id: "conv-near-bottom",
      branch,
      viewport,
      stickState,
      stopScroll,
      canFollow: () => true,
      store,
      previous: { current: null },
      debounceMs: 20,
      windowTarget: win,
      documentTarget: Object.assign(doc, {
        getElementById: (id: string) => viewport.getElementById(id),
      }),
      observeResize: (_vp, cb) => {
        triggerResize = cb;
        return () => {
          triggerResize = () => {};
        };
      },
      scheduleFrame: frames.scheduleFrame,
      cancelFrame: frames.cancelFrame,
    });
    frames.flushAll();

    viewport.dispatchEvent(new Event("wheel"));
    stickState.isAtBottom = false;
    viewport.scrollTo(5269); // micro scroll up 30px
    frames.flushAll();

    viewport.clientHeight = 664;
    triggerResize();
    frames.flushAll();

    assert.equal(
      viewport.scrollTop,
      5269,
      "viewport shrink after user micro-scroll-up must not yank back to bottom",
    );
    controller.destroy();
  }
});

test("SSE reconnect syncing with displaySyncNotice viewport shrink keeps bottom pinned", async () => {
  const branch = "conv-sse-syncing/a1/0/";
  // Case A: pinned at bottom, syncing notice shrinks clientHeight by 36px then disappears.
  {
    const store = createTestStore({ draftsReady: true });
    const win = new EventTarget();
    const doc = new FakeDocument();
    const viewport = new FakeViewport({ messageCount: 20, messageHeight: 300, clientHeight: 700 });
    const frames = createManualFrames();
    const { stickState, stopScroll } = createFakeStickState(viewport);
    let triggerResize: () => void = () => {};

    const isGenerating = false;
    const compressRunning = false;
    // Production contract: canFollow ignores SSE `syncing` and only checks active mutation flags.
    const canFollow = () => !(isGenerating || compressRunning);

    viewport.scrollTop = stickState.calculatedTargetScrollTop; // 5299
    const controller = attachReadingPosition({
      id: "conv-sse-syncing",
      branch,
      viewport,
      stickState,
      stopScroll,
      canFollow,
      store,
      previous: { current: null },
      debounceMs: 20,
      windowTarget: win,
      documentTarget: Object.assign(doc, {
        getElementById: (id: string) => viewport.getElementById(id),
      }),
      observeResize: (_vp, cb) => {
        triggerResize = cb;
        return () => {
          triggerResize = () => {};
        };
      },
      scheduleFrame: frames.scheduleFrame,
      cancelFrame: frames.cancelFrame,
    });
    frames.flushAll();

    // SSE disconnects -> displaySyncNotice banner shrinks viewport by 36px while canFollow stays true.
    viewport.clientHeight = 664;
    triggerResize();
    viewport.dispatchEvent(new Event("scroll"));
    frames.flushAll();
    assert.equal(
      viewport.scrollTop,
      stickState.calculatedTargetScrollTop,
      "viewport shrink from displaySyncNotice must keep scrollTop pinned to calculatedTargetScrollTop",
    );
    assert.equal(store.getState().readingPositions[branch], undefined);

    // SSE reconnects -> snapshot arrives (adds a message while userScrolled was true earlier) and notice disappears.
    viewport.dispatchEvent(new Event("wheel"));
    viewport.scrollTo(stickState.calculatedTargetScrollTop);
    frames.flushAll();

    viewport.scrollHeight += 300;
    viewport.clientHeight = 700;
    stickState.scrollTop = stickState.calculatedTargetScrollTop;
    triggerResize();
    viewport.dispatchEvent(new Event("scroll"));
    frames.flushAll();
    await new Promise((r) => setTimeout(r, 40));

    assert.equal(viewport.scrollTop, stickState.calculatedTargetScrollTop);
    assert.equal(
      store.getState().readingPositions[branch],
      undefined,
      "receiving snapshot at bottom after syncing must not persist a mid-thread anchor",
    );
    controller.destroy();
  }

  // Case B: mid-thread reader (userScrolled = true) receives SSE snapshot; stays mid-thread.
  {
    const store = createTestStore({ draftsReady: true });
    const win = new EventTarget();
    const doc = new FakeDocument();
    const viewport = new FakeViewport({ messageCount: 20, messageHeight: 300, clientHeight: 700 });
    const frames = createManualFrames();
    const { stickState, stopScroll } = createFakeStickState(viewport);
    let triggerResize: () => void = () => {};

    viewport.scrollTop = stickState.calculatedTargetScrollTop;
    const controller = attachReadingPosition({
      id: "conv-sse-syncing",
      branch,
      viewport,
      stickState,
      stopScroll,
      canFollow: () => true,
      store,
      previous: { current: null },
      debounceMs: 20,
      windowTarget: win,
      documentTarget: Object.assign(doc, {
        getElementById: (id: string) => viewport.getElementById(id),
      }),
      observeResize: (_vp, cb) => {
        triggerResize = cb;
        return () => {
          triggerResize = () => {};
        };
      },
      scheduleFrame: frames.scheduleFrame,
      cancelFrame: frames.cancelFrame,
    });
    frames.flushAll();

    viewport.dispatchEvent(new Event("wheel"));
    stickState.isAtBottom = false;
    viewport.scrollTo(1800);
    await new Promise((r) => setTimeout(r, 40));
    assert.equal(store.getState().readingPositions[branch]?.anchorId, "message-anchor-m7");

    // SSE syncing notice shrinks and restores viewport + snapshot appends new content at bottom.
    viewport.clientHeight = 664;
    triggerResize();
    viewport.scrollHeight += 300;
    viewport.clientHeight = 700;
    triggerResize();
    frames.flushAll();
    await new Promise((r) => setTimeout(r, 40));

    assert.equal(viewport.scrollTop, 1800, "mid-thread reader must stay at mid-thread across SSE reconnect & snapshot");
    assert.equal(store.getState().readingPositions[branch]?.anchorId, "message-anchor-m7");
    controller.destroy();
  }
});
