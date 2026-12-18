import assert from "node:assert/strict";
import { test } from "node:test";
import {
  BoardFrameOwnerTracker,
  BoardInlineAssetCache,
  MAX_BOARD_BRIDGE_BYTES,
  isSafeExternalUrl,
  isSafeLightboxSrc,
  parseBoardBridgeMessage,
  resolveEntityChildMapTarget,
  sanitizeDownloadFilename,
} from "../app/lib/board-bridge";

test("parseBoardBridgeMessage enforces size, depth, and action contracts", () => {
  assert.deepEqual(
    parseBoardBridgeMessage(JSON.stringify({ type: "fill", text: "Attack goblin" })),
    { type: "fill", text: "Attack goblin" },
  );
  // Blank fill/send is rejected to avoid wiping user drafts.
  assert.equal(parseBoardBridgeMessage(JSON.stringify({ type: "fill", text: "   " })), null);
  assert.equal(parseBoardBridgeMessage(JSON.stringify({ type: "send", text: "" })), null);

  assert.deepEqual(
    parseBoardBridgeMessage(
      JSON.stringify({
        type: "patchItem",
        arrayPath: "party",
        rowId: "hero-1",
        field: "hp",
        value: 18,
      }),
    ),
    { type: "patchItem", arrayPath: "party", rowId: "hero-1", field: "hp", value: 18 },
  );

  assert.deepEqual(
    parseBoardBridgeMessage(
      JSON.stringify({
        type: "advanceTurn",
        entriesPath: "combat.order",
        activePath: "combat.active",
        roundPath: "combat.round",
        delta: -5,
      }),
    ),
    {
      type: "advanceTurn",
      entriesPath: "combat.order",
      activePath: "combat.active",
      roundPath: "combat.round",
      delta: -1,
    },
  );

  assert.deepEqual(
    parseBoardBridgeMessage(
      JSON.stringify({ type: "openEntity", entityId: "npc_aria", fromPanelId: "map_main" }),
    ),
    { type: "openEntity", entityId: "npc_aria", fromPanelId: "map_main" },
  );
  // FREE panels pass panelId instead of fromPanelId.
  assert.deepEqual(
    parseBoardBridgeMessage(
      JSON.stringify({ type: "openEntity", entityId: "npc_aria", panelId: "free_panel" }),
    ),
    { type: "openEntity", entityId: "npc_aria", fromPanelId: "free_panel" },
  );

  // Exact wire names from board.js for dockMetrics / height / requestHeight.
  assert.deepEqual(
    parseBoardBridgeMessage(
      JSON.stringify({ type: "dockMetrics", height: 48.4, hasContent: true, pendingFrames: 1 }),
    ),
    { type: "dockMetrics", heightDp: 48, hasContent: true, pendingFrames: 1 },
  );
  assert.deepEqual(
    parseBoardBridgeMessage(JSON.stringify({ type: "requestHeight", height: 96 })),
    { type: "requestHeight", dp: 96 },
  );
  assert.equal(parseBoardBridgeMessage(JSON.stringify({ type: "requestHeight", height: 0 })), null);
  assert.deepEqual(
    parseBoardBridgeMessage(JSON.stringify({ type: "height", height: 64 })),
    { type: "height", px: 64 },
  );
  assert.equal(
    parseBoardBridgeMessage(
      JSON.stringify({ type: "advanceTurn", entriesPath: "a", activePath: "b", delta: 0 }),
    ),
    null,
  );

  // Oversized message (> 160 KB) is rejected.
  const huge = JSON.stringify({ type: "copy", text: "a".repeat(MAX_BOARD_BRIDGE_BYTES + 16) });
  assert.equal(parseBoardBridgeMessage(huge), null);

  // Deeply nested message (> 32 levels) is rejected.
  let nested: Record<string, unknown> = { leaf: 1 };
  for (let i = 0; i < 36; i += 1) {
    nested = { next: nested };
  }
  assert.equal(parseBoardBridgeMessage(JSON.stringify({ type: "setState", patch: nested })), null);
});

test("BoardFrameOwnerTracker keeps owner on append-only turns and rotates on branch/board change", () => {
  const tracker = new BoardFrameOwnerTracker();
  const owner1 = tracker.resolve("board-a", ["m1", "m2"]);
  const owner2 = tracker.resolve("board-a", ["m1", "m2", "m3"]);
  assert.equal(owner2, owner1);

  // Branch switch at m2 rotates owner.
  const owner3 = tracker.resolve("board-a", ["m1", "m2b"]);
  assert.notEqual(owner3, owner2);

  // Truncation rotates owner.
  const owner4 = tracker.resolve("board-a", ["m1"]);
  assert.notEqual(owner4, owner3);

  // Switching board rotates owner.
  const owner5 = tracker.resolve("board-b", ["m1"]);
  assert.notEqual(owner5, owner4);
});

test("BoardInlineAssetCache enforces LRU bounds and per-board GM->Player eviction", () => {
  const cache = new BoardInlineAssetCache(2, 100);
  assert.equal(cache.set("b1", "a.png", "data:image/png;base64,AAAA"), true);
  assert.equal(cache.set("b1", "b.png", "data:image/png;base64,BBBB"), true);
  // Touch a.png so b.png becomes least recently used.
  assert.equal(cache.get("b1", "a.png"), "data:image/png;base64,AAAA");
  assert.equal(cache.set("b2", "c.png", "data:image/png;base64,CCCC"), true);

  assert.equal(cache.get("b1", "b.png"), undefined);
  assert.equal(cache.get("b1", "a.png"), "data:image/png;base64,AAAA");
  assert.equal(cache.get("b2", "c.png"), "data:image/png;base64,CCCC");

  cache.evictBoard("b1");
  assert.equal(cache.get("b1", "a.png"), undefined);
  assert.equal(cache.get("b2", "c.png"), "data:image/png;base64,CCCC");
});

test("isSafeLightboxSrc and isSafeExternalUrl block SVG data URIs and non-http protocols", () => {
  const assetRes = isSafeLightboxSrc("asset:portrait.webp", "conv-1", "board-1");
  assert.deepEqual(assetRes, {
    kind: "asset",
    name: "portrait.webp",
    url: "/api/conversations/conv-1/board/assets/portrait.webp?boardId=board-1",
  });

  // Path traversal rejected.
  assert.equal(isSafeLightboxSrc("asset:../secret.png", "conv-1", "board-1"), null);

  // Raster base64 accepted; SVG base64 strictly rejected.
  assert.equal(
    isSafeLightboxSrc("data:image/png;base64,iVBORw0KGgo=", "conv-1", "board-1")?.kind,
    "data",
  );
  assert.equal(
    isSafeLightboxSrc("data:image/svg+xml;base64,PHN2Zz48c2NyaXB0Lz48L3N2Zz4=", "conv-1", "board-1"),
    null,
  );
  assert.equal(isSafeLightboxSrc("https://cdn.example/img.png", "conv-1", "board-1")?.kind, "remote");

  assert.equal(isSafeExternalUrl("https://example.com/path?q=1"), "https://example.com/path?q=1");
  assert.equal(isSafeExternalUrl("http://localhost:8080"), "http://localhost:8080/");
  assert.equal(isSafeExternalUrl("javascript:alert(1)"), null);
  assert.equal(isSafeExternalUrl("file:///etc/passwd"), null);
});

test("resolveEntityChildMapTarget applies fromPanelId disambiguation when panelId is omitted", () => {
  const mapPanelLayers = {
    map_left: ["world", "dungeon_a"],
    map_right: ["dungeon_a", "tavern"],
  };
  const implicitActions = {
    showLocate: true,
    childMapTarget: { panelId: "map_left", layerId: "dungeon_a" },
    childMapLayerId: "dungeon_a",
    childMapPanelExplicit: false,
  };
  assert.deepEqual(resolveEntityChildMapTarget(implicitActions, mapPanelLayers, "map_right"), {
    panelId: "map_right",
    layerId: "dungeon_a",
  });

  const explicitActions = {
    showLocate: true,
    childMapTarget: { panelId: "map_left", layerId: "dungeon_a" },
    childMapLayerId: "dungeon_a",
    childMapPanelExplicit: true,
  };
  assert.deepEqual(resolveEntityChildMapTarget(explicitActions, mapPanelLayers, "map_right"), {
    panelId: "map_left",
    layerId: "dungeon_a",
  });

  assert.equal(sanitizeDownloadFilename("Aria / Hero Portrait!", "webp"), "Aria_Hero_Portrait.webp");
});
