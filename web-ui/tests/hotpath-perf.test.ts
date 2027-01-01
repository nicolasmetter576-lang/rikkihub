/**
 * W1-4 hot-path performance regression tests:
 * - connectDraftStorage IndexedDB 300ms debounce, lifecycle flush, immediate delete/critical flush
 * - DraftLeases attachment-ref change detection (no rescan on pure text edits)
 * - Forge empty-delta polling throttle, methodStatus idle frequency, debounced local draft persistence
 * - Distill local draft debounced persistence, deduplication & immediate flush
 * - ChatMessage memoization with stable getTimelineNodes & Markdown React.memo
 *
 * Run:
 *   node --import tsx --import ./tests/helpers/register-css-stub.mjs --test tests/hotpath-perf.test.ts
 */
import assert from "node:assert/strict";
import fs from "node:fs";
import { register } from "node:module";
import test from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";

import enCommon from "../app/locales/en-US/common.json";
import enMessage from "../app/locales/en-US/message.json";
import enPage from "../app/locales/en-US/page.json";
import type { MessageDto, MessageNodeDto, Settings } from "../app/types";

register("./helpers/svg-stub-loader.mjs", import.meta.url);

const {
  connectDraftStorage,
  DRAFT_STORAGE_DEBOUNCE_MS,
  draftWrite,
  useAppStore,
  useSettingsStore,
} = await import("../app/stores/app-store");
const { collectDraftLocalAttachmentUrls, haveDraftAttachmentPartsChanged } = await import(
  "../app/root"
);
const { ChatMessage } = await import("../app/components/message/chat-message");
const { default: Markdown } = await import("../app/components/markdown/markdown");
const {
  bindForgeClientScope,
  cancelPendingLocalForgeDrafts,
  clearAllForgeLocalCopies,
  createEmptyForgeDraft,
  flushLocalForgeDraft,
  FORGE_EMPTY_POLL_HEARTBEAT_EVERY,
  FORGE_METHOD_STATUS_ACTIVE_POLL_MS,
  FORGE_METHOD_STATUS_IDLE_POLL_MS,
  readLocalForgeDraft,
  resolveForgeMethodStatusPollInterval,
  scheduleLocalForgeDraft,
  shouldRefreshForgeSessionOnEmptyDelta,
  writeLocalForgeDraft,
} = await import("../app/overlay/lib/distill-session");
const {
  clearAllDistillLocalDrafts,
  clearDistillLocalDraft,
  flushDistillLocalDraft,
  readDistillLocalDraft,
  scheduleDistillLocalDraft,
} = await import("../app/overlay/lib/distill-state");

await i18next.use(initReactI18next).init({
  lng: "en-US",
  fallbackLng: "en-US",
  resources: {
    "en-US": {
      common: enCommon,
      message: enMessage,
      page: enPage,
    },
  },
  interpolation: { escapeValue: false },
});

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

class MemoryStorage implements Storage {
  private map = new Map<string, string>();
  public setCalls = 0;
  public removeCalls = 0;

  get length(): number {
    return this.map.size;
  }

  clear(): void {
    this.map.clear();
  }

  getItem(key: string): string | null {
    return this.map.get(key) ?? null;
  }

  key(index: number): string | null {
    return Array.from(this.map.keys())[index] ?? null;
  }

  removeItem(key: string): void {
    this.removeCalls += 1;
    this.map.delete(key);
  }

  setItem(key: string, value: string): void {
    this.setCalls += 1;
    this.map.set(key, String(value));
  }
}

interface FakeIdbEnv {
  stores: Map<string, Map<string, unknown>>;
  readwriteTxCount: number;
  lastTxOps: Array<{ store: string; op: "put" | "delete"; key: string; value?: unknown }>;
  indexedDB: {
    open: (name: string, version?: number) => Record<string, unknown>;
  };
}

function createFakeIdb(): FakeIdbEnv {
  const stores = new Map<string, Map<string, unknown>>();
  const env: FakeIdbEnv = {
    stores,
    readwriteTxCount: 0,
    lastTxOps: [],
    indexedDB: {
      open() {
        const req: Record<string, unknown> = {};
        const db = {
          createObjectStore(name: string) {
            if (!stores.has(name)) stores.set(name, new Map());
          },
          close() {},
          transaction(names: string[], mode = "readonly") {
            const ops: FakeIdbEnv["lastTxOps"] = [];
            if (mode === "readwrite") {
              env.readwriteTxCount += 1;
              env.lastTxOps = ops;
            }
            const tx: Record<string, unknown> = {
              objectStore(name: string) {
                if (!stores.has(name)) stores.set(name, new Map());
                const bucket = stores.get(name)!;
                return {
                  openCursor() {
                    const cursorReq: Record<string, unknown> = {};
                    const entries = Array.from(bucket.entries());
                    let idx = 0;
                    const step = () => {
                      queueMicrotask(() => {
                        if (idx < entries.length) {
                          const [key, value] = entries[idx++];
                          cursorReq.result = { key, value, continue: step };
                        } else {
                          cursorReq.result = null;
                        }
                        if (typeof cursorReq.onsuccess === "function") {
                          (cursorReq.onsuccess as () => void)();
                        }
                      });
                    };
                    step();
                    return cursorReq;
                  },
                  put(value: unknown, key: string) {
                    bucket.set(String(key), value);
                    ops.push({ store: name, op: "put", key: String(key), value });
                  },
                  delete(key: string) {
                    bucket.delete(String(key));
                    ops.push({ store: name, op: "delete", key: String(key) });
                  },
                };
              },
            };
            queueMicrotask(() => {
              queueMicrotask(() => {
                if (typeof tx.oncomplete === "function") {
                  (tx.oncomplete as () => void)();
                }
              });
            });
            return tx;
          },
        };
        req.result = db;
        queueMicrotask(() => {
          if (typeof req.onupgradeneeded === "function") {
            (req.onupgradeneeded as () => void)();
          }
          if (typeof req.onsuccess === "function") {
            (req.onsuccess as () => void)();
          }
        });
        return req;
      },
    },
  };
  return env;
}

class FakeEventTarget {
  private listeners = new Map<string, Set<(...args: unknown[]) => void>>();

  addEventListener(type: string, fn: (...args: unknown[]) => void): void {
    if (!this.listeners.has(type)) this.listeners.set(type, new Set());
    this.listeners.get(type)!.add(fn);
  }

  removeEventListener(type: string, fn: (...args: unknown[]) => void): void {
    this.listeners.get(type)?.delete(fn);
  }

  dispatch(type: string, event?: unknown): void {
    for (const fn of [...(this.listeners.get(type) ?? [])]) {
      fn(event);
    }
  }

  listenerCount(type: string): number {
    return this.listeners.get(type)?.size ?? 0;
  }
}

function resetChatDraftStore() {
  useAppStore.setState({
    drafts: {},
    editors: {},
    homeDraftKeys: {},
    firstSends: {},
    draftPositions: {},
    draftsReady: false,
    draftStorageError: null,
  });
}

test("connectDraftStorage debounces typing writes, flushes on lifecycle events, and flushes immediately on delete or critical writes", async () => {
  const prevIdb = (globalThis as Record<string, unknown>).indexedDB;
  const prevWindow = (globalThis as Record<string, unknown>).window;
  const prevDocument = (globalThis as Record<string, unknown>).document;

  const fakeIdb = createFakeIdb();
  const fakeWindow = new FakeEventTarget();
  const fakeDocument = Object.assign(new FakeEventTarget(), { visibilityState: "visible" });
  (globalThis as Record<string, unknown>).indexedDB = fakeIdb.indexedDB;
  (globalThis as Record<string, unknown>).window = fakeWindow;
  (globalThis as Record<string, unknown>).document = fakeDocument;

  resetChatDraftStore();
  let errorCalls = 0;
  const disconnect = connectDraftStorage(() => {
    errorCalls += 1;
  });

  try {
    // Wait for initial open + restore microtasks
    await sleep(20);
    assert.equal(useAppStore.getState().draftsReady, true);
    assert.equal(fakeIdb.readwriteTxCount, 0);

    // 1. Rapid keystrokes coalesce into a single debounced readwrite transaction.
    for (const text of ["h", "he", "hel", "hell", "hello"]) {
      useAppStore.getState().setText("chat-1", text);
    }
    assert.equal(fakeIdb.readwriteTxCount, 0, "typing must not open synchronous IDB transactions");

    await sleep(DRAFT_STORAGE_DEBOUNCE_MS + 60);
    assert.equal(fakeIdb.readwriteTxCount, 1, "debounced typing should open exactly 1 readwrite tx");
    assert.equal((fakeIdb.stores.get("drafts")?.get("chat-1") as { text: string })?.text, "hello");

    // 2. visibilitychange(hidden) flushes pending edits immediately; duplicate pagehide/beforeunload does not rewrite.
    useAppStore.getState().setText("chat-1", "hello world");
    assert.equal(fakeIdb.readwriteTxCount, 1);
    fakeDocument.visibilityState = "hidden";
    fakeDocument.dispatch("visibilitychange");
    assert.equal(fakeIdb.readwriteTxCount, 2, "visibilitychange(hidden) flushes synchronously");
    assert.equal(
      (fakeIdb.stores.get("drafts")?.get("chat-1") as { text: string })?.text,
      "hello world",
    );
    fakeWindow.dispatch("pagehide");
    fakeWindow.dispatch("beforeunload");
    assert.equal(fakeIdb.readwriteTxCount, 2, "no redundant tx when nothing changed since flush");
    fakeDocument.visibilityState = "visible";

    // 3. pagehide flushes pending debounced edit immediately.
    useAppStore.getState().setText("chat-1", "unsaved before hide");
    assert.equal(fakeIdb.readwriteTxCount, 2);
    fakeWindow.dispatch("pagehide");
    assert.equal(fakeIdb.readwriteTxCount, 3);
    assert.equal(
      (fakeIdb.stores.get("drafts")?.get("chat-1") as { text: string })?.text,
      "unsaved before hide",
    );

    // 4. Clearing a draft (send/delete) flushes immediately without waiting 300ms.
    useAppStore.getState().clearDraft("chat-1");
    assert.equal(fakeIdb.readwriteTxCount, 4, "clearDraft must flush immediately");
    assert.equal(fakeIdb.stores.get("drafts")?.has("chat-1"), false);

    // 5. Critical durability writes (recovery / pendingBindingSend) flush immediately and satisfy draftWrite().
    useAppStore.getState().keepPrevious(
      "chat-2",
      "op-1",
      { text: "queued", parts: [] },
      "withdrawn",
    );
    assert.equal(fakeIdb.readwriteTxCount, 5, "recovery draft must flush immediately");
    const writeOk = await draftWrite("previous:op-1");
    assert.equal(writeOk, true, "draftWrite must resolve true for immediately flushed recovery draft");

    // 6. Disconnect flushes any trailing debounced edit and unregisters listeners.
    useAppStore.getState().setText("chat-3", "before unmount");
    assert.equal(fakeIdb.readwriteTxCount, 5);
    disconnect?.();
    assert.equal(fakeIdb.readwriteTxCount, 6, "cleanup flushes pending edits");
    assert.equal(fakeWindow.listenerCount("pagehide"), 0);
    assert.equal(fakeWindow.listenerCount("beforeunload"), 0);
    assert.equal(fakeDocument.listenerCount("visibilitychange"), 0);
    assert.equal(errorCalls, 0);
  } finally {
    disconnect?.();
    resetChatDraftStore();
    if (prevIdb === undefined) delete (globalThis as Record<string, unknown>).indexedDB;
    else (globalThis as Record<string, unknown>).indexedDB = prevIdb;
    if (prevWindow === undefined) delete (globalThis as Record<string, unknown>).window;
    else (globalThis as Record<string, unknown>).window = prevWindow;
    if (prevDocument === undefined) delete (globalThis as Record<string, unknown>).document;
    else (globalThis as Record<string, unknown>).document = prevDocument;
  }
});

test("DraftLeases skips rescanning on pure text edits and triggers when attachment part references change", () => {
  resetChatDraftStore();
  useAppStore.getState().setText("chat-a", "hi");
  useAppStore.getState().addParts("chat-a", [{ type: "image", url: "upload/a.png" }]);
  useAppStore
    .getState()
    .addParts("chat-b", [{ type: "document", url: "upload/b.pdf", fileName: "b.pdf", mime: "application/pdf" }]);

  let scanCount = 0;
  let lastUrls = collectDraftLocalAttachmentUrls(
    useAppStore.getState().drafts,
    useAppStore.getState().firstSends,
  );
  assert.deepEqual(lastUrls, ["upload/a.png", "upload/b.pdf"]);

  const unsub = useAppStore.subscribe((state, previous) => {
    if (
      !haveDraftAttachmentPartsChanged(
        previous.drafts,
        state.drafts,
        previous.firstSends,
        state.firstSends,
      )
    ) {
      return;
    }
    scanCount += 1;
    lastUrls = collectDraftLocalAttachmentUrls(state.drafts, state.firstSends);
  });

  try {
    // 10 pure text edits on a draft with attachments + creating & clearing a text-only draft -> 0 rescans!
    for (let i = 0; i < 10; i += 1) {
      useAppStore.getState().setText("chat-a", `typing ${i}`);
    }
    useAppStore.getState().setText("chat-text-only", "no attachments");
    useAppStore.getState().clearDraft("chat-text-only");
    assert.equal(scanCount, 0, "pure text edits must never trigger DraftLeases attachment rescan");

    // Adding a local attachment triggers rescan.
    useAppStore.getState().addParts("chat-a", [{ type: "audio", url: "upload/c.m4a" }]);
    assert.equal(scanCount, 1);
    assert.deepEqual(lastUrls, ["upload/a.png", "upload/c.m4a", "upload/b.pdf"]);

    // Removing a local attachment triggers rescan.
    useAppStore.getState().removePartAt("chat-a", 0);
    assert.equal(scanCount, 2);
    assert.deepEqual(lastUrls, ["upload/c.m4a", "upload/b.pdf"]);

    // Clearing a draft that holds attachments triggers rescan.
    useAppStore.getState().clearDraft("chat-b");
    assert.equal(scanCount, 3);
    assert.deepEqual(lastUrls, ["upload/c.m4a"]);
  } finally {
    unsub();
    resetChatDraftStore();
  }
});

test("Forge empty-delta throttle and methodStatus idle polling cadence", () => {
  for (let count = 1; count < FORGE_EMPTY_POLL_HEARTBEAT_EVERY; count += 1) {
    assert.equal(
      shouldRefreshForgeSessionOnEmptyDelta(count, false),
      false,
      `empty poll #${count} should not trigger full refreshSession`,
    );
  }
  assert.equal(
    shouldRefreshForgeSessionOnEmptyDelta(FORGE_EMPTY_POLL_HEARTBEAT_EVERY, false),
    true,
    "heartbeat threshold should trigger refreshSession",
  );
  assert.equal(
    shouldRefreshForgeSessionOnEmptyDelta(1, true),
    true,
    "reconnecting after failures should immediately trigger refreshSession",
  );

  assert.equal(
    resolveForgeMethodStatusPollInterval({ visible: true, online: true, disabled: false, hasActiveRun: true }),
    FORGE_METHOD_STATUS_ACTIVE_POLL_MS,
  );
  assert.equal(
    resolveForgeMethodStatusPollInterval({ visible: true, online: true, disabled: false, hasActiveRun: false }),
    FORGE_METHOD_STATUS_IDLE_POLL_MS,
  );
  assert.equal(
    resolveForgeMethodStatusPollInterval({ visible: false, online: true, disabled: false, hasActiveRun: true }),
    false,
  );
  assert.equal(
    resolveForgeMethodStatusPollInterval({ visible: true, online: false, disabled: false, hasActiveRun: true }),
    false,
  );
  assert.equal(
    resolveForgeMethodStatusPollInterval({ visible: true, online: true, disabled: true, hasActiveRun: true }),
    false,
  );
});

test("Forge scheduleLocalForgeDraft debounces writes, preserves immediate in-memory reads, and flushes cleanly", async () => {
  const prevWindow = (globalThis as Record<string, unknown>).window;
  const localStorage = new MemoryStorage();
  const sessionStorage = new MemoryStorage();
  (globalThis as Record<string, unknown>).window = { localStorage, sessionStorage };

  try {
    bindForgeClientScope("inst-test", "gen-1");
    clearAllForgeLocalCopies();
    localStorage.setCalls = 0;

    for (let i = 1; i <= 5; i += 1) {
      const draft = createEmptyForgeDraft();
      draft.title = `Draft ${i}`;
      scheduleLocalForgeDraft(
        "temper",
        "sess-1",
        {
          draft,
          baseRevision: 1,
          updatedAt: 1000 + i,
          restoreGeneration: "gen-1",
          pendingOp: null,
          byStep: {},
          dirty: true,
          storageScopeId: "inst-test",
        },
        40,
      );
    }
    assert.equal(localStorage.setCalls, 0, "rapid edits must not synchronously write localStorage");
    assert.equal(
      readLocalForgeDraft("temper", "sess-1")?.draft.title,
      "Draft 5",
      "in-memory draft read stays immediately fresh before debounce fires",
    );

    await sleep(70);
    assert.equal(localStorage.setCalls, 1, "debounced edits flush once after delay");

    // Verify stored envelope preserves cross-tab format
    const storedKeys = Array.from({ length: localStorage.length }, (_, idx) => localStorage.key(idx)!).filter(
      (k) => k.includes("sess-1"),
    );
    assert.equal(storedKeys.length, 1);
    const parsed = JSON.parse(localStorage.getItem(storedKeys[0])!);
    assert.equal(parsed.v, 1);
    assert.equal(parsed.method, "temper");
    assert.equal(parsed.sessionId, "sess-1");
    assert.equal(parsed.record.draft.title, "Draft 5");

    // Immediate flush before timer fires
    const draft6 = createEmptyForgeDraft();
    draft6.title = "Before pagehide";
    scheduleLocalForgeDraft(
      "temper",
      "sess-1",
      {
        draft: draft6,
        baseRevision: 1,
        updatedAt: 2000,
        restoreGeneration: "gen-1",
        pendingOp: null,
        byStep: {},
        dirty: true,
        storageScopeId: "inst-test",
      },
      200,
    );
    assert.equal(localStorage.setCalls, 1);
    flushLocalForgeDraft("temper", "sess-1");
    assert.equal(localStorage.setCalls, 2, "explicit flush writes synchronously");
    flushLocalForgeDraft("temper", "sess-1");
    assert.equal(localStorage.setCalls, 2, "second flush with no pending edit is a no-op");

    // Clearing cancels pending scheduled write so stale text never resurrects
    const draft7 = createEmptyForgeDraft();
    draft7.title = "To be cleared";
    scheduleLocalForgeDraft(
      "temper",
      "sess-1",
      {
        draft: draft7,
        baseRevision: 1,
        updatedAt: 3000,
        restoreGeneration: "gen-1",
        pendingOp: null,
        byStep: {},
        dirty: true,
        storageScopeId: "inst-test",
      },
      40,
    );
    writeLocalForgeDraft("temper", "sess-1", undefined);
    await sleep(70);
    assert.equal(readLocalForgeDraft("temper", "sess-1"), null);
  } finally {
    cancelPendingLocalForgeDrafts();
    clearAllForgeLocalCopies();
    if (prevWindow === undefined) delete (globalThis as Record<string, unknown>).window;
    else (globalThis as Record<string, unknown>).window = prevWindow;
  }
});

test("Distill local draft persister debounces, deduplicates identical payloads, and flushes immediately", async () => {
  const prevWindow = (globalThis as Record<string, unknown>).window;
  const localStorage = new MemoryStorage();
  const sessionStorage = new MemoryStorage();
  (globalThis as Record<string, unknown>).window = { localStorage, sessionStorage };

  try {
    clearAllDistillLocalDrafts();
    sessionStorage.setCalls = 0;

    scheduleDistillLocalDraft("distill:source:s1", { text: "a" }, 40);
    scheduleDistillLocalDraft("distill:source:s1", { text: "ab" }, 40);
    scheduleDistillLocalDraft("distill:source:s1", { text: "abc" }, 40);
    assert.equal(sessionStorage.setCalls, 0, "debounced writes do not serialize synchronously");
    assert.deepEqual(readDistillLocalDraft("distill:source:s1"), { text: "abc" });

    await sleep(70);
    assert.equal(sessionStorage.setCalls, 1, "coalesces into 1 sessionStorage write");

    // Identical content does not write again on flush.
    scheduleDistillLocalDraft("distill:source:s1", { text: "abc" }, 40);
    assert.equal(flushDistillLocalDraft("distill:source:s1"), true);
    assert.equal(sessionStorage.setCalls, 1, "identical payload skips redundant sessionStorage write");
    assert.equal(flushDistillLocalDraft("distill:source:s1"), false);

    // Changed content flushes synchronously when flushDistillLocalDraft is invoked.
    scheduleDistillLocalDraft("distill:source:s1", { text: "abcd" }, 200);
    assert.equal(flushDistillLocalDraft("distill:source:s1"), true);
    assert.equal(sessionStorage.setCalls, 2);

    // Clearing cancels any pending debounced write.
    scheduleDistillLocalDraft("distill:source:s1", { text: "ephemeral" }, 40);
    clearDistillLocalDraft("distill:source:s1");
    await sleep(70);
    assert.equal(readDistillLocalDraft("distill:source:s1"), undefined);
  } finally {
    clearAllDistillLocalDrafts();
    if (prevWindow === undefined) delete (globalThis as Record<string, unknown>).window;
    else (globalThis as Record<string, unknown>).window = prevWindow;
  }
});

test("ChatMessage and Markdown memoization and stable getTimelineNodes contract", () => {
  const memoSymbol = Symbol.for("react.memo");
  assert.equal((ChatMessage as unknown as { $$typeof?: symbol }).$$typeof, memoSymbol);
  assert.equal((Markdown as unknown as { $$typeof?: symbol }).$$typeof, memoSymbol);

  useSettingsStore.setState({
    settings: {
      displaySetting: {
        showModelIcon: false,
        showModelName: false,
        showTokenUsage: false,
        showUserAvatar: false,
        userNickname: "User",
        userAvatar: null,
      },
    } as unknown as Settings,
  });

  const userMsg: MessageDto = {
    id: "u1",
    role: "USER",
    parts: [{ type: "text", text: "Question" }],
    annotations: [],
    createdAt: "2026-11-18T08:00:00Z",
    finishedAt: "2026-11-18T08:00:00Z",
  };
  const historyMsg: MessageDto = {
    id: "a1",
    role: "ASSISTANT",
    parts: [{ type: "text", text: "Earlier answer" }],
    annotations: [],
    createdAt: "2026-11-18T08:00:01Z",
    finishedAt: "2026-11-18T08:00:02Z",
    cliHistoryStatus: "compressed",
  };
  const userNode: MessageNodeDto = { id: "n-u1", messages: [userMsg], selectIndex: 0 };
  const historyNode: MessageNodeDto = { id: "n-a1", messages: [historyMsg], selectIndex: 0 };

  let timeline: readonly MessageNodeDto[] = [userNode, historyNode];
  const getTimelineNodes = () => timeline;

  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const html = renderToStaticMarkup(
    createElement(
      QueryClientProvider,
      { client: queryClient },
      createElement(ChatMessage, {
        conversationId: "conv-1",
        node: historyNode,
        message: historyMsg,
        getTimelineNodes,
        loading: false,
      }),
    ),
  );
  assert.ok(html.includes('data-cli-history="compressed"'), "CliDeliveryStatus works with getTimelineNodes");

  // Simulate a streaming message appended and mutated at 33Hz:
  // history item props (including stable getTimelineNodes) remain reference-equal.
  const streamingMsg1: MessageDto = { ...historyMsg, id: "a2", parts: [{ type: "text", text: "tok1" }] };
  const streamingMsg2: MessageDto = { ...historyMsg, id: "a2", parts: [{ type: "text", text: "tok1 tok2" }] };
  timeline = [userNode, historyNode, { id: "n-a2", messages: [streamingMsg1], selectIndex: 0 }];
  const propsTick1 = { node: historyNode, message: historyMsg, getTimelineNodes, loading: false, isLastMessage: false };
  timeline = [userNode, historyNode, { id: "n-a2", messages: [streamingMsg2], selectIndex: 0 }];
  const propsTick2 = { node: historyNode, message: historyMsg, getTimelineNodes, loading: false, isLastMessage: false };
  for (const key of Object.keys(propsTick1) as Array<keyof typeof propsTick1>) {
    assert.equal(Object.is(propsTick1[key], propsTick2[key]), true, `history prop ${key} must stay stable across stream ticks`);
  }

  // Static verification of hot-path wiring in conversations.tsx, forge-shell.tsx, and source-panel.tsx
  const conversationsSrc = fs.readFileSync(new URL("../app/routes/conversations.tsx", import.meta.url), "utf8");
  assert.equal(conversationsSrc.includes("timelineNodes={timelineNodes}"), false);
  assert.ok(conversationsSrc.includes("getTimelineNodes={getTimelineNodes}"));
  assert.ok(conversationsSrc.includes("ambientBackground={ambientBackground}"));

  const forgeShellSrc = fs.readFileSync(
    new URL("../../web-settings/web-ui/components/distill/forge-shell.tsx", import.meta.url),
    "utf8",
  );
  assert.ok(forgeShellSrc.includes("const ForgeElapsedTimer = React.memo("));
  assert.equal(forgeShellSrc.includes("const [runElapsedSec, setRunElapsedSec]"), false);

  const sourcePanelSrc = fs.readFileSync(
    new URL("../../web-settings/web-ui/components/distill/source-panel.tsx", import.meta.url),
    "utf8",
  );
  assert.equal(
    /usePanelDraft<PersistedSourceDraft>\(\s*draftKey,\s*\{\s*persist:\s*true\s*\}\s*\)/.test(sourcePanelSrc),
    false,
    "source-panel must not double-persist to sessionStorage via usePanelDraft persist:true",
  );
});
