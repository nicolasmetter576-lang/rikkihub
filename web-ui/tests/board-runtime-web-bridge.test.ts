import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { test } from "node:test";

const WEB_BRIDGE_PATH = path.resolve(
  "../app/src/main/assets/board/web-bridge.js",
);

function bootBridge(options: { origin: string; hash: string }) {
  const postedToParent: Array<{ payload: unknown; targetOrigin: string }> = [];
  const listeners = new Map<string, Array<(event: unknown) => void>>();
  const docListeners = new Map<string, Array<() => void>>();

  const parentWin = {
    postMessage(payload: unknown, targetOrigin: string) {
      postedToParent.push({ payload, targetOrigin });
    },
  };

  const calls: Array<{ op: string; args: unknown[] }> = [];
  const win: Record<string, unknown> = {
    location: { origin: options.origin, hash: options.hash },
    parent: parentWin,
    addEventListener(type: string, fn: (event: unknown) => void) {
      const list = listeners.get(type) ?? [];
      list.push(fn);
      listeners.set(type, list);
    },
    rkBoardIcons: {
      loadPacks(packs: unknown) {
        calls.push({ op: "loadIcons", args: [packs] });
      },
    },
    rkBoard: {
      render(payload: unknown) {
        calls.push({ op: "render", args: [payload] });
      },
      setPaused(v: boolean) {
        calls.push({ op: "setPaused", args: [v] });
      },
      setUpdating(v: boolean) {
        calls.push({ op: "setUpdating", args: [v] });
      },
      focusEntity(id: string) {
        calls.push({ op: "focusEntity", args: [id] });
      },
      openMapTarget(panelId: string, layerId: string) {
        calls.push({ op: "openMapTarget", args: [panelId, layerId] });
      },
      showPanel(panelId: string) {
        calls.push({ op: "showPanel", args: [panelId] });
      },
    },
  };
  win.window = win;

  const doc = {
    readyState: "complete",
    addEventListener(type: string, fn: () => void) {
      const list = docListeners.get(type) ?? [];
      list.push(fn);
      docListeners.set(type, list);
    },
  };

  const src = fs.readFileSync(WEB_BRIDGE_PATH, "utf8");
  vm.runInNewContext(src, { window: win, document: doc });

  const dispatchMessage = (event: { source: unknown; origin: string; data: unknown }) => {
    for (const fn of listeners.get("message") ?? []) {
      fn(event);
    }
  };

  return { win, parentWin, postedToParent, calls, dispatchMessage };
}

test("web-bridge.js sends booted handshake and enforces same-origin, parent source, and instanceId", () => {
  const { win, parentWin, postedToParent, calls, dispatchMessage } = bootBridge({
    origin: "http://127.0.0.1:8080",
    hash: "#instance=inst-123",
  });

  assert.equal(postedToParent.length, 1);
  assert.deepEqual(JSON.parse(JSON.stringify(postedToParent[0])), {
    payload: { __rkBoardBridge: "booted", instanceId: "inst-123" },
    targetOrigin: "http://127.0.0.1:8080",
  });

  // Wrong origin rejected.
  dispatchMessage({
    source: parentWin,
    origin: "https://evil.example",
    data: { __rkBoardBridge: "cmd", instanceId: "inst-123", op: "setPaused", value: true },
  });
  // Wrong source rejected.
  dispatchMessage({
    source: {},
    origin: "http://127.0.0.1:8080",
    data: { __rkBoardBridge: "cmd", instanceId: "inst-123", op: "setPaused", value: true },
  });
  // Wrong instanceId rejected.
  dispatchMessage({
    source: parentWin,
    origin: "http://127.0.0.1:8080",
    data: { __rkBoardBridge: "cmd", instanceId: "inst-other", op: "setPaused", value: true },
  });
  assert.equal(calls.length, 0);

  // Valid commands forwarded in order.
  dispatchMessage({
    source: parentWin,
    origin: "http://127.0.0.1:8080",
    data: { __rkBoardBridge: "cmd", instanceId: "inst-123", op: "loadIcons", packs: { core: {} } },
  });
  dispatchMessage({
    source: parentWin,
    origin: "http://127.0.0.1:8080",
    data: { __rkBoardBridge: "cmd", instanceId: "inst-123", op: "render", payload: { mode: "focus" } },
  });
  dispatchMessage({
    source: parentWin,
    origin: "http://127.0.0.1:8080",
    data: { __rkBoardBridge: "cmd", instanceId: "inst-123", op: "focusEntity", entityId: "npc_1" },
  });
  dispatchMessage({
    source: parentWin,
    origin: "http://127.0.0.1:8080",
    data: { __rkBoardBridge: "cmd", instanceId: "inst-123", op: "openMapTarget", panelId: "m1", layerId: "L2" },
  });
  assert.deepEqual(
    calls.map((c) => c.op),
    ["loadIcons", "render", "focusEntity", "openMapTarget"],
  );

  // RkBoardHost.post is frozen and forwards token + json with exact targetOrigin.
  const host = win.RkBoardHost as { post: (token: string, json: string) => boolean };
  assert.equal(Object.isFrozen(host), true);
  assert.equal(host.post("", '{"type":"ready"}'), false);
  assert.equal(host.post("tok-9", '{"type":"ready"}'), true);
  assert.deepEqual(JSON.parse(JSON.stringify(postedToParent[1])), {
    payload: {
      __rkBoardBridge: "event",
      instanceId: "inst-123",
      token: "tok-9",
      json: '{"type":"ready"}',
    },
    targetOrigin: "http://127.0.0.1:8080",
  });
});

test("board.js webHost mode resolves same-origin assets and keeps FREE panel CSP offline", () => {
  const boardJsPath = path.resolve("../app/src/main/assets/board/board.js");
  const src = fs.readFileSync(boardJsPath, "utf8");
  assert.match(src, /current && typeof current\.assetBase === "string" && current\.assetBase/);
  assert.match(src, /var isWebHost = !!\(current && current\.webHost\);/);
  assert.match(src, /current\.canEditField !== false/);
  assert.match(src, /if \(init\.offline \|\| !init\.assetBase\) return "";/);
  assert.match(src, /function inlineAssetsSig\(\)/);
});
