#!/usr/bin/env node
// Comprehensive offline verification for RikkiHub Board Phase 3B:
// - Syntax-checks board-icons.js, board-map.js, board-map-editor.js, board.js
// - Verifies board-map.js against shared map-geometry-golden.json (all Phase 2 + Phase 3 inversePoints + freeCases)
// - Verifies hitTestEdge, hitTestVector, fog pure functions, meetMetrics/clientToWorld, maxViewportHeight
// - Smoke-tests free canvas rendering, player/GM fog (grid + free <mask>), literal null rule erase,
//   free proximity fan-out, smooth paths, ruler, childMap & breadcrumbs, terrainCache revealHidden key
// - Unit-tests board-map-editor.js state machine, undo/redo 50-step & 2 MiB caps, handleBack priority,
//   onSaveResult (ok/conflict+forceOverwrite/rejected), fogged-map edit guard & GM-downgrade invalidation,
//   tray-mode edit handoff, 2-finger pinch cancellation, and board-icons.js listPacks/listIcons privacy.
// Node 22, no dependencies, offline.
//   node scripts/check-board-map.mjs
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const iconsSrc = readFileSync(join(root, "app/src/main/assets/board/board-icons.js"), "utf8");
const mapSrc = readFileSync(join(root, "app/src/main/assets/board/board-map.js"), "utf8");
const editorSrc = readFileSync(join(root, "app/src/main/assets/board/board-map-editor.js"), "utf8");
const boardSrc = readFileSync(join(root, "app/src/main/assets/board/board.js"), "utf8");
const cssSrc = readFileSync(join(root, "app/src/main/assets/board/board.css"), "utf8");
const golden = JSON.parse(readFileSync(join(root, "app/src/test/resources/board/map-geometry-golden.json"), "utf8"));

const failures = [];
let checks = 0;
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
function expect(ok, msg) {
  checks++;
  if (!ok) failures.push(msg);
}

// ---------- 0. Syntax & security invariants ----------
for (const [name, src] of [
  ["board-icons.js", iconsSrc],
  ["board-map.js", mapSrc],
  ["board-map-editor.js", editorSrc],
  ["board.js", boardSrc],
]) {
  let ok = true;
  try { new vm.Script(src, { filename: name }); } catch (e) { ok = false; failures.push(`${name} syntax: ${e.message}`); }
  expect(ok, `${name} parses cleanly`);
}
expect(!/\.innerHTML\s*=|\.outerHTML\s*=/.test(iconsSrc + mapSrc + editorSrc), "zero innerHTML/outerHTML in map/icons/editor");
expect(!/backdrop-filter\s*:/.test(cssSrc), "zero backdrop-filter in board.css");
{
  // Verify board.js FREE iframe message switch never forwards privileged map editor/export messages
  const msgBlockMatch = boardSrc.match(/window\.addEventListener\("message",[\s\S]*?^\s*\}\);/m);
  const msgBlock = msgBlockMatch ? msgBlockMatch[0] : "";
  expect(msgBlock.length > 100, "located board.js iframe message listener");
  for (const forbidden of ["mapEditSave", "exportMap", "mapEditorState", "openFocusEdit", "enableGm", "commitOps"]) {
    expect(!msgBlock.includes(`"${forbidden}"`), `FREE iframe message switch never forwards ${forbidden}`);
  }
}

// ---------- tiny fake DOM ----------
class FakeNode {
  constructor(tag, ns) {
    this.tagName = String(tag).toUpperCase();
    this.rawTag = tag;
    this.ns = ns || null;
    this.attrs = {};
    this.children = [];
    this.parentNode = null;
    this.listeners = {};
    this.dataset = {};
    this.className = "";
    this.textContent = "";
    this.value = "";
    this.disabled = false;
    const styleProps = {};
    this.style = { setProperty: (k, v) => { styleProps[k] = v; }, props: styleProps };
    const self = this;
    this.classList = {
      add: (c) => { if (!self.classList.contains(c)) self.className = (self.className + " " + c).trim(); },
      remove: (c) => { self.className = self.className.split(/\s+/).filter((x) => x && x !== c).join(" "); },
      toggle: (c, on) => (on ? self.classList.add(c) : self.classList.remove(c)),
      contains: (c) => self.className.split(/\s+/).includes(c),
    };
    this.clientWidth = 300;
    this.clientHeight = 150;
  }
  get firstChild() { return this.children[0] || null; }
  setAttribute(k, v) { this.attrs[k] = String(v); if (k === "class") this.className = String(v); }
  getAttribute(k) { return this.attrs[k] ?? null; }
  hasAttribute(k) { return k in this.attrs; }
  appendChild(c) { c.parentNode = this; this.children.push(c); return c; }
  insertBefore(c, ref) {
    c.parentNode = this;
    const idx = ref ? this.children.indexOf(ref) : -1;
    if (idx >= 0) this.children.splice(idx, 0, c);
    else this.children.push(c);
    return c;
  }
  replaceChild(next, old) {
    const idx = this.children.indexOf(old);
    if (idx >= 0) { next.parentNode = this; old.parentNode = null; this.children[idx] = next; }
    return old;
  }
  removeChild(c) {
    const idx = this.children.indexOf(c);
    if (idx >= 0) { c.parentNode = null; this.children.splice(idx, 1); }
    return c;
  }
  replaceChildren(...nodes) {
    this.children.forEach((c) => { c.parentNode = null; });
    this.children = [];
    nodes.forEach((n) => this.appendChild(n));
  }
  addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); }
  removeEventListener(type, fn) {
    if (!this.listeners[type]) return;
    this.listeners[type] = this.listeners[type].filter((f) => f !== fn);
  }
  getBoundingClientRect() { return { left: 0, top: 0, width: this.clientWidth, height: this.clientHeight }; }
  closest(sel) {
    const parts = sel.split(",").map((s) => s.trim());
    let cur = this;
    while (cur) {
      for (const p of parts) {
        if (p.startsWith(".") && cur.classList && cur.classList.contains(p.slice(1))) return cur;
      }
      cur = cur.parentNode;
    }
    return null;
  }
  cloneNode() {
    const copy = new FakeNode(this.rawTag, this.ns);
    copy.attrs = { ...this.attrs };
    copy.className = this.className;
    copy.textContent = this.textContent;
    copy.dataset = { ...this.dataset };
    copy.children = this.children.map((c) => { const ch = c.cloneNode(true); ch.parentNode = copy; return ch; });
    return copy;
  }
  all(pred, out = []) {
    if (pred(this)) out.push(this);
    for (const c of this.children) c.all(pred, out);
    return out;
  }
  click() { for (const fn of this.listeners.click || []) fn({ stopPropagation() {}, target: this }); }
  dispatch(type, ev) {
    const e = Object.assign({ stopPropagation() {}, preventDefault() {}, cancelable: true, target: this }, ev || {});
    for (const fn of this.listeners[type] || []) fn(e);
  }
}

const bodyNode = new FakeNode("body");
const docListeners = {};
const document = {
  body: bodyNode,
  documentElement: bodyNode,
  activeElement: null,
  hidden: false,
  getElementById: (id) => bodyNode.all((n) => n.attrs.id === id)[0] || null,
  querySelectorAll: (sel) => {
    if (sel.includes(".rk-map2")) return bodyNode.all((n) => n.classList.contains("rk-map2"));
    return [];
  },
  querySelector: (sel) => document.querySelectorAll(sel)[0] || null,
  createElement: (tag) => new FakeNode(tag),
  createElementNS: (ns, tag) => new FakeNode(tag, ns),
  addEventListener: (t, fn) => { (docListeners[t] ||= []).push(fn); },
  removeEventListener: (t, fn) => { if (docListeners[t]) docListeners[t] = docListeners[t].filter((f) => f !== fn); },
};

const winListeners = {};
const winObj = {
  innerHeight: 640,
  addEventListener: (t, fn) => { (winListeners[t] ||= []).push(fn); },
  removeEventListener: (t, fn) => { if (winListeners[t]) winListeners[t] = winListeners[t].filter((f) => f !== fn); },
};

const pendingTimers = [];
const sandbox = {
  window: winObj,
  document,
  Math, Object, Number, String, Array, JSON, isFinite, Date, RegExp, parseInt, parseFloat,
  setTimeout: (fn, ms) => { pendingTimers.push({ fn, ms }); return pendingTimers.length; },
  clearTimeout: () => {},
};
vm.createContext(sandbox);
vm.runInContext(iconsSrc, sandbox, { filename: "board-icons.js" });
vm.runInContext(mapSrc, sandbox, { filename: "board-map.js" });
const geo = sandbox.window.rkBoardMap.geo;
const render = sandbox.window.rkBoardMap.render;
const icons = sandbox.window.rkBoardIcons;

// ---------- 1. board-icons.js listPacks / listIcons privacy (10-20) ----------
{
  icons.loadPacks({
    "core-map-v1": {
      name: "Core Pack",
      viewBox: "0 0 24 24",
      defaultStrokeWidth: 1.75,
      icons: {
        unit_self: { category: "unit", labelZh: "主角", labelEn: "Self", color: "var(--rk-accent)", badge: "circle", shapes: [{ tag: "circle", cx: 12, cy: 12, r: 5 }] },
        place_clinic: { category: "place", labelZh: "诊所", labelEn: "Clinic", color: "var(--rk-info)", badge: "square", shapes: [{ tag: "rect", x: 4, y: 4, width: 16, height: 16 }] },
      },
    },
    "custom-pack": {
      name: "Custom Pack",
      icons: {
        sig_beacon: { category: "signal", labelZh: "信标", labelEn: "Beacon", color: "var(--rk-warn)", shapes: [{ tag: "circle", cx: 12, cy: 12, r: 3 }] },
      },
    },
  });
  const packs = icons.listPacks();
  expect(packs.length === 2 && packs[0].name === "Core Pack" && packs[0].count === 2, `listPacks returns metadata: ${JSON.stringify(packs)}`);
  packs[0].name = "MUTATED";
  expect(icons.listPacks()[0].name === "Core Pack", "listPacks returns shallow copies");
  const allIcons = icons.listIcons();
  expect(allIcons.length === 3, `listIcons() returns all icons (${allIcons.length})`);
  expect(allIcons.every((ic) => !("shapes" in ic)), "listIcons never leaks private shapes");
  const places = icons.listIcons("core-map-v1", "place");
  expect(places.length === 1 && places[0].ref === "core-map-v1/place_clinic" && places[0].labelZh === "诊所", "listIcons filters by packId and category");
  expect(icons.hasIcon("hero") && icons.renderSvg("core-map-v1/unit_self") !== null, "existing resolveRef/renderSvg/hasIcon preserved");
}

// ---------- 2. Shared geometry golden fixture (Phase 2 + Phase 3 inversePoints + freeCases) ----------
for (const c of golden.cases) {
  const grid = geo.parseGrid(c.layer);
  for (const [col, row, q, r] of c.axial ?? []) {
    expect(same(geo.toAxial(grid, col, row), [q, r]), `${c.name} axial(${col},${row}) = ${geo.toAxial(grid, col, row)}, want ${q},${r}`);
    expect(same(geo.fromAxial(grid, q, r), [col, row]), `${c.name} fromAxial(${q},${r})`);
  }
  for (const [col, row, x, y] of c.centers) {
    const [gx, gy] = geo.cellCenter(grid, col, row);
    expect(Math.abs(gx - x) < 1e-3 && Math.abs(gy - y) < 1e-3, `${c.name} center(${col},${row}) = ${gx},${gy}, want ${x},${y}`);
  }
  for (const [col, row, want] of c.neighbors) {
    expect(same(geo.neighbors(grid, col, row), want), `${c.name} neighbors(${col},${row})`);
  }
  for (const [a, b, want] of c.edgeKeys) {
    const got = geo.edgeKey(grid, a, b);
    expect(got === want, `${c.name} edgeKey(${a},${b}) = ${got}, want ${want}`);
    if (got) {
      expect(geo.normalizeEdgeKey(grid, got) === got, `${c.name} normalize(${got})`);
      const seg = geo.edgeSegment(grid, got);
      expect(Array.isArray(seg) && seg.every(Number.isFinite), `${c.name} edgeSegment(${got})`);
    }
  }
  for (const region of c.regions) {
    const got = geo.regionBorder(grid, region.cells, region.outerOnly);
    expect(same(got, region.expected), `${c.name} regionBorder(${JSON.stringify(region.cells)}, outer=${region.outerOnly}) = ${JSON.stringify(got)}`);
  }
  for (const [wx, wy, wc, wr] of c.inversePoints ?? []) {
    const got = geo.pointToCell(grid, wx, wy);
    expect(same(got, [wc, wr]), `${c.name} pointToCell(${wx},${wy}) = ${JSON.stringify(got)}, want [${wc},${wr}]`);
  }
}

// Shared hex edges must be the same segment seen from either cell.
for (const c of golden.cases.filter((x) => x.layer.grid.type === "hex")) {
  const grid = geo.parseGrid(c.layer);
  for (let col = 0; col < grid.cols; col++) {
    for (let row = 0; row < grid.rows; row++) {
      for (const n of geo.neighbors(grid, col, row)) {
        const key = geo.edgeKey(grid, [col, row], n);
        const seg = key && geo.edgeSegment(grid, key);
        if (!seg) continue;
        const ca = geo.cellCenter(grid, col, row);
        const mid = [(seg[0] + seg[2]) / 2, (seg[1] + seg[3]) / 2];
        const pitch = grid.cellSize + grid.gap;
        const d = Math.hypot(mid[0] - ca[0], mid[1] - ca[1]);
        expect(Math.abs(d - pitch / 2) < 1e-6, `${c.name} edge ${key} midpoint is ${d} from (${col},${row}), want ${pitch / 2}`);
      }
    }
  }
}

// Free canvas golden cases
{
  const fc = golden.freeCases;
  for (const c of fc.pointInPolygon) {
    for (const [x, y, want] of c.queries) {
      const got = geo.pointInPolygon(c.polygon, x, y);
      expect(got === want, `free.${c.name} pointInPolygon(${x},${y}) = ${got}, want ${want}`);
    }
  }
  for (const c of fc.catmullRom) {
    const flat = geo.catmullRomFlatten(c.points, c.closed, c.stepsPerSpan);
    expect(flat.length === c.expectedCount, `free.${c.name} catmullRom count=${flat.length}, want ${c.expectedCount}`);
    for (const [idx, [wx, wy]] of c.sampleIndices) {
      const [gx, gy] = flat[idx];
      expect(Math.abs(gx - wx) < 1e-3 && Math.abs(gy - wy) < 1e-3, `free.${c.name} flat[${idx}]=(${gx},${gy}), want (${wx},${wy})`);
    }
    const pathD = geo.catmullRomPathD(c.points, c.closed);
    expect(pathD.startsWith("M") && pathD.includes("C") && (c.closed ? pathD.endsWith("Z") : !pathD.endsWith("Z")), `free.${c.name} catmullRomPathD valid`);
  }
  for (const c of fc.segmentIntersectsVector) {
    for (const [[ax, ay], [bx, by], want] of c.segments) {
      const got = geo.segmentIntersectsVector(ax, ay, bx, by, c.vector);
      expect(got === want, `free.${c.name} segment([${ax},${ay}]->[${bx},${by}]) = ${got}, want ${want}`);
    }
  }
  const freeGrid = geo.parseGrid({ grid: { type: "free" }, worldBounds: { width: 400, height: 400 } });
  for (const c of fc.zoneInteriorPoints) {
    const pt = geo.zoneInteriorPoint(c.zone, freeGrid);
    expect(pt && geo.pointInFreeZone(c.zone, pt[0], pt[1]), `free.${c.name} zoneInteriorPoint=${JSON.stringify(pt)} strictly inside zone`);
  }
}

// ---------- 3. hitTestEdge, hitTestVector, Fog pure functions, meetMetrics, maxViewportHeight ----------
{
  // Square hitTestEdge: orthogonal + diagonalMode + vertex dead-zone + outer perimeter + axisHint hysteresis
  const sq = geo.parseGrid({ cols: 6, rows: 4, grid: { type: "square", cellSize: 32, coordLabels: true } });
  const hSeg = geo.edgeSegment(sq, "h:2:3");
  expect(geo.hitTestEdge(sq, (hSeg[0] + hSeg[2]) / 2, hSeg[1] + 1, 1, false, null) === "h:2:3", "square hitTestEdge midpoint hits h:2:3");
  expect(geo.hitTestEdge(sq, hSeg[0], hSeg[1], 1, false, null) === null, "square hitTestEdge excludes exact vertex dead-zone");
  const outerLeft = geo.edgeSegment(sq, "v:1:0");
  expect(geo.hitTestEdge(sq, outerLeft[0] - 2, (outerLeft[1] + outerLeft[3]) / 2, 1, false, null) === "v:1:0", "square outer border hit from 1-cell outside");
  const d1Seg = geo.edgeSegment(sq, "d1:1:1");
  const d1Pt = [d1Seg[0] + (d1Seg[2] - d1Seg[0]) * 0.45, d1Seg[1] + (d1Seg[3] - d1Seg[1]) * 0.45];
  expect(geo.hitTestEdge(sq, d1Pt[0], d1Pt[1], 1, false, null) === null, "square diagonal ignored when diagonalMode=false");
  expect(geo.hitTestEdge(sq, d1Pt[0], d1Pt[1], 1, true, null) === "d1:1:1", "square diagonal d1 hit when diagonalMode=true");
  // Hysteresis test near corner of (2,2) where h:2:2 and v:2:2 are equidistant: axisHint="h:2" must pick h:2:2
  const vx = hSeg[0] - 32, vy = hSeg[1]; // vertex V(2,2)
  const nearCorner = [vx + 8, vy + 8.5]; // slightly closer to v:2:2 (dx=8) than h:2:2 (dy=8.5), but 0.75*8.5 = 6.375 < 8
  expect(geo.hitTestEdge(sq, nearCorner[0], nearCorner[1], 1, false, "h:2") === "h:2:2", "square axisHint applies 0.75x hysteresis");

  // All 4 hex offsets hitTestEdge
  for (const cfg of [
    { hexOrientation: "pointy", hexOffset: "odd-r" },
    { hexOrientation: "pointy", hexOffset: "even-r" },
    { hexOrientation: "flat", hexOffset: "odd-q" },
    { hexOrientation: "flat", hexOffset: "even-q" },
  ]) {
    const hg = geo.parseGrid({ cols: 5, rows: 5, grid: { type: "hex", cellSize: 32, ...cfg } });
    const nb = geo.neighbors(hg, 2, 2)[0];
    const ek = geo.edgeKey(hg, [2, 2], nb);
    const seg = geo.edgeSegment(hg, ek);
    expect(geo.hitTestEdge(hg, (seg[0] + seg[2]) / 2, (seg[1] + seg[3]) / 2, 1, false, null) === ek, `hex ${cfg.hexOffset} midpoint hits ${ek}`);
    expect(geo.hitTestEdge(hg, seg[0], seg[1], 1, false, null) === null, `hex ${cfg.hexOffset} excludes vertex dead-zone`);
    // Outer perimeter hit from just outside (0,0)
    const outNb = geo.neighbors(hg, 0, 0).find((p) => p[0] < 0 || p[1] < 0);
    const outKey = geo.edgeKey(hg, [0, 0], outNb);
    const outSeg = geo.edgeSegment(hg, outKey);
    expect(geo.hitTestEdge(hg, (outSeg[0] + outSeg[2]) / 2, (outSeg[1] + outSeg[3]) / 2, 1, false, null) === outKey, `hex ${cfg.hexOffset} hits outer edge ${outKey}`);
  }

  // hitTestVector reverse zIndex + all 5 vector kinds
  const vecLayer = {
    vectors: [
      { id: "v_low", kind: "rect", x: 10, y: 10, width: 100, height: 100, zIndex: 1 },
      { id: "v_high", kind: "polygon", points: [[20, 20], [80, 20], [80, 80], [20, 80]], zIndex: 5 },
      { id: "v_el", kind: "ellipse", center: [200, 100], rx: 30, ry: 20, zIndex: 2 },
      { id: "v_pl", kind: "polyline", points: [[260, 20], [260, 120]], strokeWidth: 4, zIndex: 2 },
      { id: "v_bz", kind: "bezier", points: [[300, 20], [340, 60], [380, 20]], strokeWidth: 10, zIndex: 2 },
    ],
  };
  expect(geo.hitTestVector(vecLayer, 50, 50, 6)?.id === "v_high", "hitTestVector picks highest zIndex first");
  expect(geo.hitTestVector(vecLayer, 14, 14, 6)?.id === "v_low", "hitTestVector hits underlying rect outside top polygon");
  expect(geo.hitTestVector(vecLayer, 200, 100, 6)?.id === "v_el", "hitTestVector hits ellipse");
  expect(geo.hitTestVector(vecLayer, 261, 70, 6)?.id === "v_pl", "hitTestVector hits polyline");
  expect(geo.hitTestVector(vecLayer, 340, 62, 6)?.id === "v_bz", "hitTestVector hits bezier");

  // Fog pure functions (defaultHidden true & false, packGridFog compression, isPointRevealed order)
  const fg = geo.parseGrid({ cols: 6, rows: 4, grid: { type: "square", cellSize: 32 } });
  const revSet = [[0, 0], [1, 0], [2, 0], [0, 1], [1, 1], [2, 1], [5, 3]];
  const packed = geo.packGridFog(fg, revSet, true, true);
  expect(packed.revealedRects.length === 1 && packed.revealedCells.length === 1, `packGridFog compresses 2x3 rect + 1 single: ${JSON.stringify(packed)}`);
  for (let r = 0; r < 4; r++) for (let c = 0; c < 6; c++) {
    const want = revSet.some((p) => p[0] === c && p[1] === r);
    expect(geo.isCellRevealed(fg, packed, c, r) === want, `packGridFog equivalence (${c},${r})`);
  }
  const packedInv = geo.packGridFog(fg, [[2, 2], [3, 2]], false, true);
  expect(geo.isCellRevealed(fg, packedInv, 0, 0) === true && geo.isCellRevealed(fg, packedInv, 2, 2) === false, "grid fog supports defaultHidden=false");

  const freeFog = {
    enabled: true,
    defaultHidden: true,
    revealedCircles: [{ center: [100, 100], radius: 50 }],
    shapes: [
      { op: "cover", kind: "rect", x: 90, y: 90, width: 30, height: 30 },
      { op: "reveal", kind: "circle", center: [105, 105], radius: 5 },
    ],
  };
  expect(geo.isPointRevealed(freeFog, 70, 100) === true, "free fog legacy revealedCircles reveals point");
  expect(geo.isPointRevealed(freeFog, 95, 95) === false, "free fog ordered cover shape overrides legacy reveal");
  expect(geo.isPointRevealed(freeFog, 105, 105) === true, "free fog subsequent reveal shape overrides cover");
  expect(geo.isPointRevealed(freeFog, 300, 300) === false, "free fog defaultHidden hides untouched point");

  // meetMetrics & clientToWorld round-trip under pan/zoom/letterboxing
  const vpMock = { clientWidth: 400, clientHeight: 300, getBoundingClientRect: () => ({ left: 20, top: 40, width: 400, height: 300 }) };
  const viewMock = { zoom: 2, tx: -50, ty: -30 };
  const m = geo.meetMetrics(400, 300, 200, 100); // scale=2, ox=0, oy=50
  expect(m.scale === 2 && m.ox === 0 && m.oy === 50, `meetMetrics letterbox exact: ${JSON.stringify(m)}`);
  const pct = geo.worldToStagePct(100, 50, 200, 100, 400, 300);
  expect(Math.abs(pct[0] - 50) < 1e-6 && Math.abs(pct[1] - 50) < 1e-6, "worldToStagePct center maps to 50%,50%");
  // Client point corresponding to world (100, 50): stage (200, 150) -> viewport (200*2-50=350, 150*2-30=270) -> client (370, 310)
  const backW = geo.clientToWorld(vpMock, viewMock, 200, 100, 370, 310);
  expect(Math.abs(backW[0] - 100) < 1e-6 && Math.abs(backW[1] - 50) < 1e-6, `clientToWorld round-trips exact: ${JSON.stringify(backW)}`);

  // maxViewportHeight short-screen / IME fix (10-14)
  winObj.innerHeight = 0;
  expect(geo.maxViewportHeight(false) === 560, "maxViewportHeight falls back to 560 when ih=0");
  winObj.innerHeight = 200;
  expect(geo.maxViewportHeight(false) === 130, `maxViewportHeight handles IME short screen ih=200: ${geo.maxViewportHeight(false)}`);
  expect(geo.maxViewportHeight(true) === 120, "maxViewportHeight clamps >= 120 while editing under IME");
  winObj.innerHeight = 640;
  expect(geo.maxViewportHeight(true) === Math.round(640 * 0.72) - 112, "maxViewportHeight subtracts 112px toolbar when editing");
}

// ---------- 4. Rasterize + literal null sparse rule erase (10-20) ----------
{
  const layer = {
    cols: 6, rows: 4,
    rules: [
      { op: "rect_fill", from: [0, 0], to: [5, 3], fill: "surface-low" },
      { op: "cells_fill", cells: [[1, 1]], fill: "warn-soft" },
      { op: "region_border", from: [0, 0], to: [2, 3], preset: "wall", openings: [{ between: [[2, 1], [3, 1]], preset: "door_open" }] },
      { op: "edge_line", from: [4, 0], to: [4, 4], preset: "fence" },
    ],
    cells: { "1,1": { pattern: "dots" }, "0,0": null },
    edges: { "v:2:4": { preset: "door_locked" }, "v:0:4": null },
  };
  const grid = geo.parseGrid(layer);
  const raster = geo.rasterize(grid, layer);
  expect(raster.cells["1,1"].fill === "warn-soft" && raster.cells["1,1"].pattern === "dots", "sparse cells merge over rules");
  expect(raster.cells["0,0"] === undefined && raster.cells["2,0"].fill === "surface-low", "literal null erases rule-painted cell");
  expect(raster.edges["v:1:3"]?.preset === "door_open", "region_border opening works");
  expect(raster.edges["v:0:3"]?.preset === "wall", "region_border keeps wall elsewhere");
  expect(raster.edges["v:2:4"]?.preset === "door_locked" && raster.edges["v:1:4"]?.preset === "fence", "sparse edges override edge_line");
  expect(raster.edges["v:0:4"] === undefined, "literal null erases rule-drawn edge");
  const bad = geo.rasterize(grid, { rules: [{ op: "rect_fill", from: [0, 0] }, { op: "teleport" }, { op: "cells_fill", cells: [[0, 0]], fill: "ok-soft" }] });
  expect(Object.keys(bad.cells).join() === "0,0", "bad rules skipped safely");
}

// ---------- 5. Rendering smoke tests (Phase 2 compatibility + Phase 3 features) ----------
function makeApi({ mode = "focus", reveal = false, entities = {}, boardId = "b1", revisionId = "rev1", labels = null } = {}) {
  const ui = {};
  const calls = {
    rerender: 0, entity: [], saveReqs: [], exportReqs: [], editorStates: [],
    focusEdits: [], enableGm: 0, openTargets: [],
  };
  const api = {
    el(tag, cls, text) { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; },
    svgEl(tag, attrs) { const e = document.createElementNS("svg", tag); for (const [k, v] of Object.entries(attrs || {})) if (v != null) e.setAttribute(k, String(v)); return e; },
    safeCss: (v) => (typeof v === "string" && /^[#a-z0-9(),.%\s-]+$/i.test(v) ? v : null),
    interp: (t) => String(t),
    scope: (ctx, p) => p.split(".").reduce((o, k) => (o == null ? undefined : o[k]), ctx.state),
    uiGet: (k, f) => (k in ui ? ui[k] : f),
    uiSet: (k, v, rerender) => { ui[k] = v; if (rerender !== false) calls.rerender++; },
    getMode: () => mode,
    isRevealHidden: () => reveal,
    setRevealHidden: (r) => { reveal = r; },
    label: (k, f) => (labels && k in labels ? labels[k] : f),
    getEntity: (id) => entities[id] || null,
    listEntities: () => Object.keys(entities).map((k) => ({ id: k, name: entities[k].name || k, kind: entities[k].kind || "" })),
    getBoardId: () => boardId,
    getRevisionId: () => revisionId,
    renderIcon: (ref, opts) => {
      const s = document.createElementNS("svg", "svg");
      s.setAttribute("data-icon", String(ref));
      if (opts && opts.size) s.setAttribute("data-size", String(opts.size));
      return s;
    },
    imageSrc: (ref) => "https://rikkihub.local/" + ref,
    hasAction: (a) => !!(a && a.fill),
    act: () => {},
    openEntityCard: (id) => calls.entity.push(id),
    mapEditSave: (req) => calls.saveReqs.push(req),
    exportMap: (req) => calls.exportReqs.push(req),
    mapEditorState: (ed, dirty, sessionId, requestId, opening) => calls.editorStates.push({ editing: ed, dirty, sessionId, requestId, opening }),
    requestEditInFocus: (t) => calls.focusEdits.push(t),
    requestEnableGm: () => { calls.enableGm++; },
    openMapTarget: (pid, lid, crumb) => { calls.openTargets.push({ pid, lid, crumb }); return true; },
  };
  return { api, calls, ui };
}

const hall = {
  type: "map", version: 2,
  layers: [
    {
      id: "1F", label: "一层", cols: 8, rows: 4, scale: { perCell: 2, unit: "米" },
      rules: [
        { op: "rect_fill", from: [0, 0], to: [7, 3], fill: "surface-low", pattern: "tile" },
        { op: "rect_border", from: [0, 0], to: [7, 3], preset: "wall_thick" },
        { op: "edge_line", from: [4, 0], to: [4, 4], preset: "wall" },
      ],
      edges: { "v:1:4": { preset: "door_open" }, "v:3:4": { preset: "door_locked" } },
      zones: [{ id: "hall", label: "大厅", from: [0, 0], to: [3, 3] }, { id: "office", label: "办公室", from: [4, 0], to: [7, 3] }],
    },
    { id: "2F", label: "二层", parent: "1F", cols: 5, rows: 5, grid: { type: "hex", hexOrientation: "flat", hexOffset: "even-q" } },
  ],
};
const state = {
  _entities: {},
  _map_units: {
    map: {
      current: "lin",
      markers: [
        { id: "lin", entityId: "lin", layer: "1F", col: 1, row: 1, label: "林深" },
        { id: "su", layer: "1F", col: 6, row: 1, label: "苏婉" },
        { id: "stairs", layer: "1F", col: 6, row: 1, label: "楼梯间", kind: "place", childMap: "2F" },
        { id: "spy", layer: "1F", col: 6, row: 3, label: "内鬼", hidden: true },
        { id: "cat", layer: "2F", col: 2, row: 2, label: "猫" },
      ],
      paths: [{ id: "p", from: "lin", to: "su", via: [[3, 1], [4, 1]] }],
    },
  },
};
const ctx = { panelId: "map", state };
const units = (r) => r.all((n) => n.classList.contains("rk-map2-unit"));
const names = (r) => units(r).map((u) => u.children.find((c) => c.className === "name")?.textContent);

// Phase 2 regression + Ruler + childMap + location present chips + parent breadcrumb
{
  const { api, calls } = makeApi({ entities: { lin: { name: "Lin", kind: "character" } } });
  const rootEl = render(hall, ctx, "r", api);
  expect(rootEl.classList.contains("rk-map") && rootEl.dataset.panelId === "map" && rootEl.dataset.nodePath === "r", "focus root has .rk-map, panelId, and nodePath");
  const vp = rootEl.all((n) => n.className === "rk-map2-vp")[0];
  expect(vp && !vp.style.width.includes("vh") && vp.style.width.includes("px"), `viewport avoids vh collapse: ${vp?.style.width}`);
  const terrain = rootEl.all((n) => n.className === "rk-map2-terrain")[0];
  const paths = terrain.all((n) => n.rawTag === "path");
  expect(paths.length > 0 && paths.length <= 16, `terrain draws in grouped paths, got ${paths.length}`);
  expect(terrain.all((n) => n.rawTag === "pattern").length === 1, "one pattern per pattern name");
  expect(terrain.all((n) => n.className === "rk-map2-zone").map((t) => t.textContent).join() === "大厅,办公室", "zone labels");
  expect(same(names(rootEl), ["林深", "苏婉", "楼梯间"]), `visible units rendered: ${names(rootEl)}`);
  expect(units(rootEl)[0].classList.contains("current"), "current unit is marked");
  expect(units(rootEl)[2].all((n) => n.className === "child-badge").length === 1, "childMap unit renders corner ↗ badge");
  expect(rootEl.all((n) => n.rawTag === "polyline")[0]?.getAttribute("points").split(" ").length === 4, "path goes through via cells");
  expect(rootEl.all((n) => n.className === "rk-tabs-bar rk-scroll-x").length === 1, "layer tabs in focus mode");
  // Without board-map-editor loaded: 3 browse tools (grid, recenter, measure) -> container + 3 buttons = 4
  expect(rootEl.all((n) => n.className.startsWith("rk-map2-tool")).length === 4, "grid, recenter, and measure tools present");

  // Select location unit `stairs`: verify card shows `进入地图 ↗` + `在场：苏婉`, and drilling opens 2F with breadcrumb!
  units(rootEl)[2].click();
  const selRoot = render(hall, ctx, "r", api);
  const pop = selRoot.all((n) => n.className === "rk-map2-pop")[0];
  expect(pop && pop.all((n) => n.className === "rk-map2-present-chip").some((c) => c.textContent === "苏婉"), "location card lists present unit chip");
  const enterBtn = pop.all((n) => n.rawTag === "button" && n.textContent.includes("进入地图"))[0];
  expect(!!enterBtn, "childMap card shows 进入地图 ↗ button");
  enterBtn.click();
  const drilled = render(hall, ctx, "r", api);
  expect(same(names(drilled), ["猫"]), "drilling childMap switches to 2F");
  expect(drilled.all((n) => n.className === "rk-map2-crumb").map((c) => c.textContent).join() === "一层", "drilling populates breadcrumb trail");

  // Ruler mode: toggle measure button, tap two units, verify ruler overlay & bar
  const measBtn = drilled.all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "测距")[0];
  measBtn.click();
  const mRoot1 = render(hall, ctx, "r", api);
  expect(mRoot1.all((n) => n.className === "rk-map2-ruler-bar").length === 1, "ruler bar appears when measuring");
  units(mRoot1)[0].click(); // adds point 1 at cat
  const mRoot2 = render(hall, ctx, "r", api);
  expect(mRoot2.all((n) => n.className === "rk-map2-ruler").length === 1, "ruler SVG overlay renders after waypoint");
  // Click viewport at another coordinate to add 2nd point
  const mVp = mRoot2.all((n) => n.className === "rk-map2-vp")[0];
  mVp.dispatch("click", { clientX: 200, clientY: 100 });
  const mRoot3 = render(hall, ctx, "r", api);
  const rPill = mRoot3.all((n) => n.className === "rk-map2-ruler-pill")[0];
  expect(rPill && rPill.textContent.includes("格"), `ruler pill shows distance & grid steps: ${rPill?.textContent}`);

  // Focus entity
  expect(typeof selRoot._focusEntity === "function" && selRoot._focusEntity("lin") === true, "_focusEntity works");
  expect(selRoot._focusEntity("nobody") === false, "_focusEntity ignores unknown");
}

// Dock & background modes
{
  const { api } = makeApi({ mode: "dock" });
  const r = render(hall, ctx, "r", api);
  expect(r.className === "rk-text" && r.textContent === "林深 · 大厅", "dock mode renders focus line");
}
{
  const { api } = makeApi({ mode: "background" });
  const r = render(hall, ctx, "r", api);
  expect(r.classList.contains("rk-map2-static"), "background map is static");
}

// Grid Fog of War: player vs GM & terrainCache revealHidden invalidation (10-1, 10-11)
{
  const fogMap = {
    type: "map", version: 2,
    layers: [{
      id: "F1", label: "迷雾区", cols: 4, rows: 4, bgImage: "asset:bg1",
      rules: [
        { op: "rect_fill", from: [0, 0], to: [3, 3], fill: "ok-soft" },
        { op: "rect_border", from: [0, 0], to: [3, 3], preset: "wall" },
        { op: "edge_line", from: [2, 0], to: [2, 4], preset: "wall" },
      ],
      zones: [
        { id: "vis", label: "明区", from: [0, 0], to: [1, 1] },
        { id: "dark", label: "暗室", from: [2, 2], to: [3, 3] },
      ],
      fog: { enabled: true, defaultHidden: true, revealedRects: [{ from: [0, 0], to: [1, 1] }] },
    }],
  };
  const fogState = {
    _map_units: {
      fogp: {
        markers: [
          { id: "m_vis", layer: "F1", col: 0, row: 0, label: "可见人" },
          { id: "m_dark", layer: "F1", col: 3, row: 3, label: "暗影人" },
        ],
      },
    },
  };
  const fogCtx = { panelId: "fogp", state: fogState };

  // Player view (revealHidden = false)
  const pApi = makeApi({ reveal: false }).api;
  const pRoot = render(fogMap, fogCtx, "r", pApi);
  const pTerrain = pRoot.all((n) => n.classList.contains("rk-map2-terrain"))[0];
  const pFog = pTerrain.all((n) => n.classList.contains("rk-map2-fog"))[0];
  expect(pFog && pFog.getAttribute("fill") === "var(--rk-bg)", "player grid fog uses guaranteed opaque var(--rk-bg)");
  const pBgImg = pTerrain.all((n) => n.rawTag === "image")[0];
  expect(pBgImg && pBgImg.getAttribute("mask")?.startsWith("url(#"), "player grid bgImage is masked strictly to revealed cells");
  const pZones = pTerrain.all((n) => n.className === "rk-map2-zone").map((z) => z.textContent);
  expect(same(pZones, ["明区"]), `player grid fog hides 0%-revealed zone: ${JSON.stringify(pZones)}`);
  expect(same(names(pRoot), ["可见人"]), `player grid fog hides fogged units: ${names(pRoot)}`);
  // Frontier edge drawn AFTER player fog in DOM order
  const fogIdx = pTerrain.children.indexOf(pFog);
  const hasEdgeAfterFog = pTerrain.children.slice(fogIdx + 1).some((ch) => ch.rawTag === "path" && ch.getAttribute("stroke"));
  expect(hasEdgeAfterFog, "player grid fog draws frontier & revealed edges on top of fog");

  // GM view (revealHidden = true) with SAME panelId/path/layer JSON -> must NOT hit stale player terrainCache!
  const gApi = makeApi({ reveal: true }).api;
  const gRoot = render(fogMap, fogCtx, "r", gApi);
  const gTerrain = gRoot.all((n) => n.classList.contains("rk-map2-terrain"))[0];
  const gFog = gTerrain.all((n) => n.classList.contains("rk-map2-fog"))[0];
  expect(gFog && gFog.classList.contains("gm"), "GM grid fog invalidates terrainCache and renders translucent .gm fog");
  const gZones = gTerrain.all((n) => n.className === "rk-map2-zone").map((z) => z.textContent);
  expect(same(gZones, ["明区", "暗室"]), "GM view reveals all zones");
  const gDarkUnit = units(gRoot).find((u) => u.dataset.markerId === "m_dark");
  expect(gDarkUnit && gDarkUnit.classList.contains("ghost"), "GM view marks fogged unit as .ghost");
}

// Free canvas rendering + free fog <mask> + free proximity fan-out + smooth paths (10-11, 10-20)
{
  const freeMap = {
    type: "map", version: 2,
    layers: [{
      id: "coast", label: "海岸", worldBounds: { width: 480, height: 320 },
      grid: { type: "free", cellSize: 24, visible: true, coordLabels: false },
      vectors: [
        { id: "v_riv", kind: "bezier", points: [[0, 100], [160, 80], [320, 180], [480, 150]], strokeWidth: 12, pattern: "water", stroke: "var(--rk-info)", zIndex: 1 },
        { id: "v_hall", kind: "polygon", points: [[40, 40], [180, 40], [180, 140], [40, 140]], fill: "surface-2", pattern: "tile", borderPreset: "wall", label: "中庭", zIndex: 2 },
        { id: "v_box", kind: "rect", x: 240, y: 30, width: 90, height: 50, rx: 6, fill: "ok-soft", borderPreset: "dashed", zIndex: 2 },
        { id: "v_pond", kind: "ellipse", center: [360, 240], rx: 40, ry: 25, fill: "info-soft", borderPreset: "river_bank", zIndex: 2 },
        { id: "v_wall", kind: "polyline", points: [[180, 40], [240, 80]], borderPreset: "wall_thick", zIndex: 3 },
      ],
      zones: [
        { id: "z1", label: "明港", x: 20, y: 20, width: 180, height: 150 },
        { id: "z2", label: "暗礁", center: [400, 260], radius: 40 },
      ],
      fog: {
        enabled: true, defaultHidden: true,
        shapes: [{ op: "reveal", kind: "circle", center: [100, 100], radius: 110 }],
      },
    }],
  };
  const freeState = {
    _map_units: {
      freep: {
        markers: [
          { id: "f1", layer: "coast", x: 80, y: 80, label: "甲" },
          { id: "f2", layer: "coast", x: 86, y: 84, label: "乙" }, // < 16px -> fans out!
          { id: "f3", layer: "coast", x: 160, y: 100, label: "丙" }, // > 16px -> separate!
          { id: "f4", layer: "coast", x: 400, y: 260, label: "暗影" }, // inside fog!
        ],
        paths: [{ id: "fp", from: "f1", to: "f3", via: [[120, 60]], smooth: true }],
      },
    },
  };
  const fApi = makeApi({ reveal: false }).api;
  const fRoot = render(freeMap, { panelId: "freep", state: freeState }, "r", fApi);
  expect(!fRoot.all((n) => n.textContent.includes("newer version")).length, "free canvas removes Phase 2 unsupported banner");
  const fTerrain = fRoot.all((n) => n.classList.contains("rk-map2-free"))[0];
  expect(!!fTerrain, "free canvas renders .rk-map2-free SVG");
  const fDefs = fTerrain.all((n) => n.rawTag === "defs")[0];
  const fClip = fDefs && fDefs.all((n) => n.rawTag === "clipPath")[0];
  const fClipRect = fClip && fClip.all((n) => n.rawTag === "rect")[0];
  const fWorldG = fTerrain.all((n) => n.classList.contains("rk-map2-world"))[0];
  expect(
    !!(fClip && fClipRect && fClipRect.getAttribute("x") === "0" && fClipRect.getAttribute("y") === "0" &&
      fClipRect.getAttribute("width") === "480" && fClipRect.getAttribute("height") === "320" &&
      fWorldG && fWorldG.getAttribute("clip-path") === `url(#${fClip.getAttribute("id")})`),
    "free canvas emits <clipPath> matching worldWidth x worldHeight and clips worldG"
  );
  const fMask = fTerrain.all((n) => n.rawTag === "mask")[0];
  expect(fMask && fMask.getAttribute("maskUnits") === "userSpaceOnUse" && fMask.getAttribute("maskContentUnits") === "userSpaceOnUse", "free fog uses userSpaceOnUse SVG <mask>");
  expect(fTerrain.all((n) => n.className === "rk-map2-zone").map((z) => z.textContent).join() === "明港", "free player fog omits unrevealed zone label");
  expect(same(names(fRoot), ["甲", "乙", "丙"]), `free player fog hides fogged marker: ${names(fRoot)}`);
  const uList = units(fRoot);
  expect(!!uList[0].style.props["--rk-fan-x"] && !!uList[1].style.props["--rk-fan-x"], "close free markers (<16px) fan out visually");
  expect(!uList[2].style.props["--rk-fan-x"], "distant free marker (>16px) does not cluster at 0,0");
  const smoothPath = fRoot.all((n) => n.classList.contains("rk-map2-paths"))[0]?.all((n) => n.rawTag === "path")[0];
  expect(smoothPath && smoothPath.getAttribute("d").includes("C"), "smooth path renders Catmull-Rom cubic <path>");

  const fgmRoot = render(freeMap, { panelId: "freep", state: freeState }, "r", makeApi({ reveal: true }).api);
  expect(units(fgmRoot).find((u) => u.dataset.markerId === "f4")?.classList.contains("ghost"), "free GM view marks fogged unit .ghost");
}

// ---------- 6. Load board-map-editor.js & test full editor state machine ----------
vm.runInContext(editorSrc, sandbox, { filename: "board-map-editor.js" });
const editor = sandbox.window.rkBoardMapEditor;
const edTest = editor._test;

// Verify browse mode now renders 4 tool buttons (grid, recenter, measure, edit -> container + 4 = 5)
{
  const { api } = makeApi();
  const r = render(hall, ctx, "r", api);
  expect(r.all((n) => n.className.startsWith("rk-map2-tool")).length === 5, "with editor loaded, 4 browse tools render");
}

// Pure editor operations: paint, smart null erase, edges, field-level unit patch/create/remove, MapEditSaveRequest
{
  const baseLayer = hall.layers[0];
  const baseUnits = state._map_units.map;
  const draft = edTest.createDraft({
    panelId: "map", nodePath: "r", layerId: "1F",
    node: hall, layer: baseLayer, units: baseUnits, boardId: "b1", baseRevisionId: "rev42",
  });
  const grid = geo.parseGrid(draft.draftLayer);

  // Paint cell & erase rule cell vs override-only cell
  edTest.pushUndo(draft);
  edTest.applyPaintCell(draft, grid, 2, 2, "warn-soft", "dots");
  expect(draft.draftLayer.cells["2,2"].fill === "warn-soft", "editor paints cell");
  edTest.applyEraseCell(draft, grid, 0, 0); // rule-painted by rect_fill!
  expect(draft.draftLayer.cells["0,0"] === null, "erasing rule-painted cell writes literal null");
  const rastAfterErase = geo.rasterize(grid, draft.draftLayer);
  expect(rastAfterErase.cells["0,0"] === undefined, "rasterize honors literal null cell erase");

  // Override-only cell on a layer with no rules -> deletes key without garbage null
  const blankDraft = edTest.createDraft({ panelId: "m2", nodePath: "r", layerId: "L", node: {}, layer: { id: "L", cols: 4, rows: 4 }, units: { markers: [] } });
  const bg = geo.parseGrid(blankDraft.draftLayer);
  edTest.applyPaintCell(blankDraft, bg, 1, 1, "ok-soft", "solid");
  edTest.applyEraseCell(blankDraft, bg, 1, 1);
  expect(!("1,1" in blankDraft.draftLayer.cells), "erasing override-only cell deletes key cleanly");

  // Edge paint + rule edge erase (literal null) + override edge erase (delete)
  edTest.applyPaintEdge(draft, grid, "h:2:2", "door_closed");
  expect(draft.draftLayer.edges["h:2:2"].preset === "door_closed", "editor paints edge");
  edTest.applyEraseEdge(draft, grid, "v:0:4"); // drawn by edge_line rule!
  expect(draft.draftLayer.edges["v:0:4"] === null, "erasing rule-drawn edge writes literal null");
  edTest.applyEraseEdge(draft, grid, "h:2:2"); // override only!
  expect(!("h:2:2" in draft.draftLayer.edges), "erasing override-only edge deletes key");

  // Marker create, field-level patch, remove, current = tempId
  const tmpId = edTest.applyMarkerCreate(draft, { col: 3, row: 2, label: "新线索", kind: "item", icon: "core-map-v1/obj_key" });
  edTest.applyMarkerPatch(draft, "su", { col: 5, row: 2 });
  edTest.applyMarkerRemove(draft, "stairs");
  draft.current = tmpId;
  draft.terrainLocked = true;

  const req = edTest.buildSaveRequest(draft, false);
  expect(req.boardId === "b1" && req.baseRevisionId === "rev42" && req.panelId === "map" && req.nodePath === "r" && req.layerId === "1F", "MapEditSaveRequest carries identity & baseRevisionId");
  expect(req.terrainChanged === true && req.terrainLockedChanged === true && req.terrainLocked === true, "MapEditSaveRequest sets terrain & lock dirty flags");
  expect(req.unitsChanged === true && req.currentChanged === true && req.current === tmpId, "MapEditSaveRequest sets unit & current dirty flags");
  expect(req.unitPatches.length === 1 && req.unitPatches[0].id === "su" && req.unitPatches[0].col === 5 && !("label" in req.unitPatches[0]), "unitPatches is strictly field-level");
  expect(req.unitCreates.length === 1 && req.unitCreates[0].tempId === tmpId && !("id" in req.unitCreates[0]), "unitCreates uses tempId");
  expect(same(req.unitRemoves, ["stairs"]), "unitRemoves lists only removed ids (hidden unit spy untouched)");

  // Undo restores clean state
  expect(edTest.undo(draft) === true, "undo succeeds");
  expect(draft.dirty === false && draft.terrainLocked === false && draft.unitCreates.length === 0, "undo restores clean base state");
  expect(edTest.redo(draft) === true && draft.dirty === true, "redo reapplies state");

  // 50-step undo cap
  const capDraft = edTest.createDraft({ panelId: "c", nodePath: "r", layerId: "L", node: {}, layer: { id: "L", cols: 4, rows: 4 }, units: { markers: [] } });
  for (let i = 0; i < 65; i++) {
    edTest.pushUndo(capDraft);
    capDraft.draftLayer.label = "step-" + i;
  }
  expect(capDraft.undo.length === 50, `undo stack capped at 50 steps, got ${capDraft.undo.length}`);

  // 2 MiB byte cap
  const bigDraft = edTest.createDraft({ panelId: "b", nodePath: "r", layerId: "L", node: {}, layer: { id: "L", cols: 4, rows: 4, pad: "x".repeat(300_000) }, units: { markers: [] } });
  for (let i = 0; i < 12; i++) {
    edTest.pushUndo(bigDraft);
    bigDraft.draftLayer.label = "big-" + i;
  }
  const totalBytes = bigDraft.undo.reduce((acc, s) => acc + s.bytes, 0);
  expect(totalBytes <= 2 * 1024 * 1024 && bigDraft.undo.length < 12, `undo stack respects 2 MiB byte cap (${totalBytes} bytes, ${bigDraft.undo.length} entries)`);

  // Grid mode conversion square -> free converts markers & clears col/row
  const convDraft = edTest.createDraft({ panelId: "map", nodePath: "r", layerId: "1F", node: hall, layer: hall.layers[0], units: state._map_units.map });
  edTest.pushUndo(convDraft);
  edTest.convertGridMode(convDraft, "free", state._map_units.map.markers, "1F");
  expect(geo.parseGrid(convDraft.draftLayer).free === true, "convertGridMode switches to free");
  expect(convDraft.unitPatches.lin && typeof convDraft.unitPatches.lin.x === "number" && convDraft.unitPatches.lin.col === null, "convertGridMode converts markers to (x,y) and clears col/row");
  edTest.undo(convDraft);
  expect(geo.parseGrid(convDraft.draftLayer).free === false, "convertGridMode is 1-tap undoable");
}

// Interactive session lifecycle: handleBack priority, onSaveResult (ok/conflict+forceOverwrite/rejected),
// fogged-map edit guard + GM downgrade invalidation, tray handoff, 2-finger pinch cancellation
{
  // Tray mode tapping Edit calls requestEditInFocus (10-14)
  const trayEnv = makeApi({ mode: "tray" });
  const trayRoot = render(hall, ctx, "r", trayEnv.api);
  const trayEditBtn = trayRoot.all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "编辑")[0];
  trayEditBtn.click();
  expect(trayEnv.calls.focusEdits.length === 1 && trayEnv.calls.focusEdits[0].panelId === "map" && trayEnv.calls.focusEdits[0].layerId === "1F", "tray mode Edit button requests focus edit handoff");

  // Fogged map in player view blocks direct edit & shows inline GM button (10-1)
  const fogOnlyMap = {
    type: "map", version: 2,
    layers: [{ id: "F1", label: "雾", cols: 4, rows: 4, fog: { enabled: true, defaultHidden: true, revealedRects: [] } }],
  };
  const fogPlayerEnv = makeApi({ mode: "focus", reveal: false });
  const fRoot1 = render(fogOnlyMap, { panelId: "fp", state: {} }, "r", fogPlayerEnv.api);
  const fEditBtn = fRoot1.all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "编辑")[0];
  fEditBtn.click();
  expect(editor.isEditing("fp", "r") === false, "fogged map under revealHidden=false does not enter edit directly");
  const fRoot2 = render(fogOnlyMap, { panelId: "fp", state: {} }, "r", fogPlayerEnv.api);
  const guardEl = fRoot2.all((n) => n.className === "rk-map2-ed-guard")[0];
  expect(!!guardEl, "fogged map displays inline GM prompt");
  guardEl.all((n) => n.rawTag === "button" && n.textContent.includes("GM"))[0].click();
  expect(fogPlayerEnv.calls.enableGm === 1, "tapping GM prompt triggers requestEnableGm");

  // GM view CAN edit fogged map, and GM downgrade invalidateFogDrafts() closes it (10-1)
  const fogGmEnv = makeApi({ mode: "focus", reveal: true });
  const fgmRoot1 = render(fogOnlyMap, { panelId: "fp_gm", state: {} }, "r", fogGmEnv.api);
  fgmRoot1.all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "编辑")[0].click();
  expect(editor.isEditing("fp_gm", "r") === true, "GM view allows editing fogged map");
  editor.invalidateFogDrafts();
  expect(editor.isEditing("fp_gm", "r") === false, "invalidateFogDrafts closes active fogged draft on GM downgrade");

  // A draft contains the entire map, including layers that are not currently selected.
  function editMap(node, panelId, path) {
    const env = makeApi({ reveal: true });
    const context = { panelId, state: {} };
    const browse = render(node, context, path, env.api);
    browse.all(n => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "编辑")[0].click();
    const root = render(node, context, path, env.api);
    env.exportButton = root.all(n => n.classList.contains("rk-map2-ed-btn") && n.getAttribute("aria-label") === "导出")[0];
    return env;
  }
  const ground = { id: "ground", label: "Ground", cols: 4, rows: 4 };
  const clearMap = { type: "map", version: 2, layers: [ground] };
  const hiddenLayer = { ...fogOnlyMap.layers[0], bgImage: "asset:private-floor.png" };
  const layered = editMap({ ...clearMap, layers: [ground, hiddenLayer] }, "shared", "r.0");
  const sibling = editMap(clearMap, "shared", "r.1");
  const other = editMap(clearMap, "other", "r");
  expect(layered.ui.editor.layerId === "ground", "the editor is on a clear layer, not the hidden floor");
  layered.exportButton.click();
  expect(layered.calls.exportReqs[0].content.includes("private-floor.png"), "the original GM export includes the other floor");
  const kept = other.ui.editor;
  edTest.pushUndo(kept);
  kept.draftLayer.label = "Pending edit";
  kept.dirty = true;
  const before = other.calls.rerender;
  for (const env of [layered, sibling, other]) env.api.setRevealHidden(false);
  editor.invalidateFogDrafts();
  expect(!editor.isEditing("shared", "r.0") && !layered.ui.editor,
    "revoking GM access retires the entire map, including its non-fog editor");
  expect(!editor.isEditing("shared", "r.1") && !sibling.ui.editor,
    "another map editor sharing a fogged panel must not retain the previous view");
  layered.exportButton.click();
  expect(layered.calls.exportReqs.length === 1, "a detached export button cannot publish a prior GM snapshot");
  expect(other.ui.editor === kept && kept.active && kept.dirty && kept.undo.length === 1,
    "an independent clear map keeps the draft and undo history");
  expect(other.calls.rerender === before + 1,
    "even a clear editor refreshes its panel to replace any unedited GM-only sibling DOM");
  editor.resetAll();

  const expired = makeApi({ mode: "focus", reveal: true });
  expired.api.mapEditorState = (_ed, _dirty, _sessionId, _requestId, opening) => !opening;
  const oldButton = render(hall, ctx, "r", expired.api)
    .all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "编辑")[0];
  oldButton.click();
  expect(!editor.isAnyEditing() && !expired.ui.editor, "a retired bridge cannot open an orphaned editor");

  // Full focus edit session: mount, 2-finger pinch cancels stroke, handleBack priority, conflict -> forceOverwrite -> ok
  const edEnv = makeApi({ mode: "focus", reveal: true });
  const browseRoot = render(hall, ctx, "r", edEnv.api);
  browseRoot.all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "编辑")[0].click();
  expect(editor.isEditing("map", "r") === true && editor.isAnyEditing() === true, "entered focus map editor");
  const editRoot = render(hall, ctx, "r", edEnv.api);
  const edVp = editRoot.all((n) => n.className === "rk-map2-vp")[0];
  expect(edVp.style.touchAction === "none", "editing locks vp touch-action to none");

  // 2-finger pinch interrupts single-finger paint stroke & prevents commit until all fingers lift (10-15)
  edVp.dispatch("touchstart", { touches: [{ clientX: 60, clientY: 60 }] });
  edVp.dispatch("touchstart", { touches: [{ clientX: 60, clientY: 60 }, { clientX: 120, clientY: 60 }] });
  edVp.dispatch("touchend", { touches: [{ clientX: 60, clientY: 60 }], changedTouches: [{ clientX: 120, clientY: 60 }] });
  // Single finger move while waitAllUp is active must NOT paint!
  edVp.dispatch("touchmove", { touches: [{ clientX: 80, clientY: 80 }] });
  edVp.dispatch("touchend", { touches: [], changedTouches: [{ clientX: 80, clientY: 80 }] });
  expect(edEnv.ui.editor.dirty === false, "2nd finger cancels active edit stroke and ignores strokes until all fingers lift");

  // Single-finger paint stroke commits 1 dirty edit
  edVp.dispatch("touchstart", { touches: [{ clientX: 60, clientY: 60 }] });
  edVp.dispatch("touchend", { touches: [], changedTouches: [{ clientX: 60, clientY: 60 }] });
  expect(edEnv.ui.editor.dirty === true, "clean single-finger stroke paints cell and marks dirty");

  // handleBack priority order (10-14): popover -> pendingPoly -> conflict -> confirmCancel -> exit
  edEnv.ui.editor.gridPopover = true;
  edEnv.ui.editor.pendingPoly = [[10, 10]];
  edEnv.ui.editor.conflict = { message: "冲突" };
  expect(editor.handleBack() === true && edEnv.ui.editor.gridPopover === false && edEnv.ui.editor.pendingPoly.length === 1, "handleBack step 1 closes popover first");
  expect(editor.handleBack() === true && edEnv.ui.editor.pendingPoly.length === 0 && edEnv.ui.editor.conflict !== null, "handleBack step 2 cancels pendingPoly");
  expect(editor.handleBack() === true && edEnv.ui.editor.conflict === null && edEnv.ui.editor.confirmCancel === false, "handleBack step 3 clears conflict banner");
  expect(editor.handleBack() === true && edEnv.ui.editor.confirmCancel === true && editor.isEditing("map", "r") === true, "handleBack step 4 shows dirty confirm bar");
  expect(editor.handleBack(true) && editor.isEditing("map", "r") && edEnv.ui.editor.confirmCancel,
    "another attempt to leave a tablet pane cannot silently discard the draft");
  edEnv.ui.editor.confirmCancel = false;

  // Fogged unit is NOT snapped by ruler in player view (10-10)
  const fogMeasEnv = makeApi({ reveal: false });
  const freeWithHidden = {
    type: "map", version: 2,
    layers: [{ id: "L", label: "L", worldBounds: { width: 300, height: 200 }, grid: { type: "free", cellSize: 24 } }],
  };
  const fmCtx = { panelId: "fm", state: { _map_units: { fm: { markers: [{ id: "h", layer: "L", x: 100, y: 100, hidden: true }] } } } };
  const fm1 = render(freeWithHidden, fmCtx, "r", fogMeasEnv.api);
  fm1.all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "测距")[0].click();
  const fm2 = render(freeWithHidden, fmCtx, "r", fogMeasEnv.api);
  const fmVp = fm2.all((n) => n.className === "rk-map2-vp")[0];
  fmVp.clientWidth = 300; fmVp.clientHeight = 200;
  // Click at (105, 105) within 14px of hidden unit at (100, 100): must NOT snap to (100, 100)!
  fmVp.dispatch("click", { clientX: 105, clientY: 105 });
  const mPtsH = fogMeasEnv.ui.view.measure.pts;
  expect(mPtsH.length === 1 && mPtsH[0][0] === 105 && mPtsH[0][1] === 105, `ruler never snaps to hidden unit: ${JSON.stringify(mPtsH)}`);

  // Breadcrumb cycle-popping & max depth 8 & boardId pruning (10-18)
  const deepLayers = Array.from({ length: 8 }, (_, i) => ({ id: "L" + i, label: "层" + i, cols: 4, rows: 4 }));
  const deepMap = { type: "map", version: 2, layers: deepLayers };
  let curBoard = "bA";
  const bEnv = makeApi({ boardId: curBoard });
  bEnv.api.getBoardId = () => curBoard;
  let dr = render(deepMap, { panelId: "dm", state: {} }, "r", bEnv.api);
  for (let i = 1; i <= 10; i++) {
    dr._openLayer("L" + (i % 8), { panelId: "ext_" + i, layerId: "E" + i, label: "外" + i });
    dr = render(deepMap, { panelId: "dm", state: {} }, "r", bEnv.api);
  }
  expect(bEnv.ui.view.crumbs.length === 8, `breadcrumb stack capped at 8, got ${bEnv.ui.view.crumbs.length}`);
  // Same-panel drill & cycle-pop back to L2
  bEnv.ui.view.crumbs = [];
  dr._openLayer("L2", { panelId: "dm", layerId: "L0", label: "层0" });
  dr._openLayer("L5", { panelId: "dm", layerId: "L2", label: "层2" });
  dr._openLayer("L2", { panelId: "dm", layerId: "L5", label: "层5" });
  expect(bEnv.ui.view.crumbs.length === 1 && bEnv.ui.view.crumbs[0].layerId === "L0", `breadcrumb cycle-pops cleanly: ${JSON.stringify(bEnv.ui.view.crumbs)}`);
  // Changing boardId prunes stale breadcrumbs
  curBoard = "bB";
  render(deepMap, { panelId: "dm", state: {} }, "r", bEnv.api);
  expect(bEnv.ui.view.crumbs.length === 0, "boardId switch prunes breadcrumbs");

  // Save flow: exportMap (terrain-only), rejected -> conflict -> forceOverwrite -> ok (10-4, 10-16, 10-17)
  const expBtn = editRoot.all((n) => n.classList.contains("rk-map2-ed-btn") && n.getAttribute("aria-label") === "导出")[0];
  expBtn.click();
  expect(edEnv.calls.exportReqs.length === 1 && !edEnv.calls.exportReqs[0].content.includes("_map_units"), "exportMap emits terrain-only JSON without units");
  const doneBtn = editRoot.all((n) => n.className === "rk-map2-ed-done")[0];
  doneBtn.click();
  expect(edEnv.calls.saveReqs.length === 1 && edEnv.calls.saveReqs[0].forceOverwrite === false, "Done sends MapEditSaveRequest");
  const req1 = edEnv.calls.saveReqs[0];
  const state = edEnv.calls.editorStates.at(-1);
  expect(edEnv.calls.editorStates.filter((s) => s.opening).length === 1 && !state.opening,
    "only the first registration can establish the write target");
  expect(state.dirty && state.requestId === req1.requestId && state.sessionId === req1.editorSessionId,
    "the host knows the saving session and request before receiving a map write");
  expect(editor.handleBack() && edEnv.ui.editor.saving, "back while saving preserves the editor");
  expect(!editor.onSaveResult({ requestId: req1.requestId, editorSessionId: "another-page", status: "ok" }) &&
    edEnv.ui.editor.saving, "a receipt from another editor cannot dismiss the active draft");
  expect(!editor.onSaveResult({ requestId: req1.requestId, status: "ok" }) && edEnv.ui.editor.saving,
    "a receipt without the editor identity cannot acknowledge a write");
  const rejected = { requestId: req1.requestId, editorSessionId: req1.editorSessionId, status: "rejected", message: "超限" };
  expect(editor.onSaveResult(rejected) && editor.onSaveResult(rejected), "duplicate rejection receipts are idempotent");
  expect(!edEnv.calls.editorStates.at(-1).requestId && edEnv.calls.editorStates.at(-1).dirty,
    "a rejected write returns from saving to dirty");
  expect(editor.isEditing("map", "r") === true && edEnv.ui.editor.errorMsg === "超限", "rejected save keeps draft open and shows error");

  editRoot.all((n) => n.className === "rk-map2-ed-done")[0].click();
  const req2 = edEnv.calls.saveReqs[1];
  editor.onSaveResult({ requestId: req2.requestId, editorSessionId: req2.editorSessionId, status: "conflict", message: "并发修改" });
  expect(editor.isEditing("map", "r") === true && edEnv.ui.editor.conflict?.message === "并发修改", "conflict keeps draft open and displays conflict bar");
  const owBtn = editRoot.all((n) => n.rawTag === "button" && n.textContent.includes("强制覆盖"))[0];
  expect(!!owBtn, "conflict bar renders 强制覆盖 button");
  owBtn.click();
  expect(edEnv.calls.saveReqs.length === 3 && edEnv.calls.saveReqs[2].forceOverwrite === true, "强制覆盖 resends with forceOverwrite=true");
  const req3 = edEnv.calls.saveReqs[2];
  const accepted = { requestId: req3.requestId, editorSessionId: req3.editorSessionId, status: "ok", createdIds: {} };
  expect(editor.onSaveResult(rejected) && edEnv.ui.editor.saving && edEnv.ui.editor.pendingSaveRequestId === req3.requestId,
    "delayed earlier receipts do not cancel a later save");
  expect(editor.onSaveResult(accepted) && editor.onSaveResult(accepted) && edEnv.calls.saveReqs.length === 3,
    "a lost callback can be acknowledged after the editor closes without a second write");
  expect(editor.isEditing("map", "r") === false && editor.isAnyEditing() === false, "ok save result exits editor and clears draft");

  // Locale-aware editor chrome (English vs Chinese dock tabs & zero mixed CJK in English chrome) + first-mount auto-scroll
  const dockTabLabels = (r) => r.all((n) => n.classList.contains("rk-map2-ed-tool")).map((b) => b.all((c) => c.rawTag === "span")[0]?.textContent);
  const hasCjkInChrome = (r) => {
    const chromeNodes = [
      ...r.all((n) => n.className === "rk-map2-ed-top"),
      ...r.all((n) => n.className === "rk-map2-ed-popwrap"),
      ...r.all((n) => n.className === "rk-map2-ed-dock"),
    ];
    const texts = [];
    for (const rootCh of chromeNodes) {
      for (const n of rootCh.all(() => true)) {
        if (n.textContent) texts.push(n.textContent);
        if (n.title) texts.push(n.title);
        if (n.placeholder) texts.push(n.placeholder);
        if (n.attrs["aria-label"]) texts.push(n.attrs["aria-label"]);
      }
    }
    return texts.filter((t) => /[\u4e00-\u9fff]/.test(t));
  };

  // Grid map: English vs Chinese
  {
    const enGridMap = {
      type: "map", version: 2,
      layers: [
        { id: "1F", label: "Floor 1", cols: 4, rows: 4 },
        { id: "2F", label: "Floor 2", cols: 4, rows: 4 },
      ],
    };
    const enGridEnv = makeApi({ mode: "focus", reveal: true, labels: { done: "Done" } });
    const gBrowse = render(enGridMap, { panelId: "loc_g_en", state: {} }, "r", enGridEnv.api);
    gBrowse.all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "编辑")[0].click();
    pendingTimers.length = 0;
    const gEd = render(enGridMap, { panelId: "loc_g_en", state: {} }, "r", enGridEnv.api);
    let scrollCount = 0, lastScrollOpts = null;
    gEd.scrollIntoView = (opts) => { scrollCount++; lastScrollOpts = opts; };
    while (pendingTimers.length) pendingTimers.shift().fn();
    expect(scrollCount === 1 && lastScrollOpts?.behavior === "smooth" && lastScrollOpts?.block === "nearest", "first editor mount scrolls map cleanly into view");
    // Re-mounting during same session must NOT scroll again
    const gEd2 = render(enGridMap, { panelId: "loc_g_en", state: {} }, "r", enGridEnv.api);
    let scrollCount2 = 0;
    gEd2.scrollIntoView = () => { scrollCount2++; };
    while (pendingTimers.length) pendingTimers.shift().fn();
    expect(scrollCount2 === 0, "re-mount during same edit session does not re-scroll");

    expect(same(dockTabLabels(gEd2), ["Paint", "Edge", "Marker", "Zone"]), `English grid dock tabs: ${JSON.stringify(dockTabLabels(gEd2))}`);
    // Check every tab + grid settings popover + marker popover + icon picker for zero CJK bleed in English mode
    gEd2.all((n) => n.classList.contains("rk-map2-ed-btn"))[2].click(); // open Grid settings popover
    expect(hasCjkInChrome(gEd2).length === 0, `English grid popover has zero CJK: ${JSON.stringify(hasCjkInChrome(gEd2))}`);
    for (let ti = 0; ti < 4; ti++) {
      gEd2.all((n) => n.classList.contains("rk-map2-ed-tool"))[ti].click();
      expect(hasCjkInChrome(gEd2).length === 0, `English grid tab ${ti} has zero CJK: ${JSON.stringify(hasCjkInChrome(gEd2))}`);
    }
    enGridEnv.ui.editor.gridPopover = false;
    enGridEnv.ui.editor.markerDialog = { id: "m1", label: "Hero", kind: "actor", icon: "", entityId: "", childMap: "" };
    enGridEnv.ui.editor.iconPickerOpen = true;
    gEd2.all((n) => n.classList.contains("rk-map2-ed-tool"))[2].click(); // re-render chrome with marker popover + icon picker open
    expect(hasCjkInChrome(gEd2).length === 0, `English marker popover + icon picker has zero CJK: ${JSON.stringify(hasCjkInChrome(gEd2))}`);
    editor.resetAll();

    const zhGridEnv = makeApi({ mode: "focus", reveal: true, labels: { done: "完成" } });
    const gBrowseZh = render(hall, { panelId: "loc_g_zh", state: {} }, "r", zhGridEnv.api);
    gBrowseZh.all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "编辑")[0].click();
    const gEdZh = render(hall, { panelId: "loc_g_zh", state: {} }, "r", zhGridEnv.api);
    expect(same(dockTabLabels(gEdZh), ["填色", "边线", "标注", "区域"]), `Chinese grid dock tabs: ${JSON.stringify(dockTabLabels(gEdZh))}`);
    editor.resetAll();
  }

  // Free canvas map: English vs Chinese
  {
    const freeSimple = {
      type: "map", version: 2,
      layers: [{ id: "F", label: "Canvas", worldBounds: { width: 320, height: 240 }, grid: { type: "free", cellSize: 24 } }],
    };
    const enFreeEnv = makeApi({ mode: "focus", reveal: true, labels: { done: "Done" } });
    const fBrowse = render(freeSimple, { panelId: "loc_f_en", state: {} }, "r", enFreeEnv.api);
    fBrowse.all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "编辑")[0].click();
    const fEd = render(freeSimple, { panelId: "loc_f_en", state: {} }, "r", enFreeEnv.api);
    expect(same(dockTabLabels(fEd), ["Shape", "Line", "Marker", "Zone"]), `English free dock tabs: ${JSON.stringify(dockTabLabels(fEd))}`);
    fEd.all((n) => n.classList.contains("rk-map2-ed-btn"))[2].click(); // open Free grid settings popover
    expect(hasCjkInChrome(fEd).length === 0, `English free popover has zero CJK: ${JSON.stringify(hasCjkInChrome(fEd))}`);
    for (let ti = 0; ti < 4; ti++) {
      fEd.all((n) => n.classList.contains("rk-map2-ed-tool"))[ti].click();
      expect(hasCjkInChrome(fEd).length === 0, `English free tab ${ti} has zero CJK: ${JSON.stringify(hasCjkInChrome(fEd))}`);
    }
    const revealPill = fEd.all((n) => n.classList.contains("rk-map2-ed-pill") && n.textContent === "Reveal")[0];
    if (revealPill) revealPill.click();
    const radiusLabels = fEd.all((n) => n.classList.contains("rk-map2-ed-pill")).map((p) => p.textContent);
    expect(radiusLabels.includes("S") && radiusLabels.includes("M") && radiusLabels.includes("L") && hasCjkInChrome(fEd).length === 0, "English free fog radii render S/M/L without CJK");
    editor.resetAll();

    const zhFreeEnv = makeApi({ mode: "focus", reveal: true, labels: { done: "完成" } });
    const fBrowseZh = render(freeSimple, { panelId: "loc_f_zh", state: {} }, "r", zhFreeEnv.api);
    fBrowseZh.all((n) => n.classList.contains("rk-map2-tool") && n.getAttribute("aria-label") === "编辑")[0].click();
    const fEdZh = render(freeSimple, { panelId: "loc_f_zh", state: {} }, "r", zhFreeEnv.api);
    expect(same(dockTabLabels(fEdZh), ["绘图", "线条", "标注", "区域"]), `Chinese free dock tabs: ${JSON.stringify(dockTabLabels(fEdZh))}`);
    editor.resetAll();
  }
}

// ---------- 12. P2-1 board.js content-top pull-down handoff (canPullDownAt) ----------
{
  class MiniPullNode {
    constructor(tag, opts = {}) {
      this.tagName = String(tag).toUpperCase();
      this.className = opts.className || "";
      this.attrs = Object.assign({}, opts.attrs || {});
      this.dataset = {};
      this.children = [];
      this.parentElement = null;
      this.parentNode = null;
      this.scrollTop = opts.scrollTop || 0;
      this.scrollHeight = opts.scrollHeight || 100;
      this.clientHeight = opts.clientHeight || 100;
      this.overflowY = opts.overflowY || "visible";
      this.textContent = "";
      this.classList = {
        toggle: () => {},
        add: (c) => { if (!this.className.split(/\s+/).includes(c)) this.className = (this.className + " " + c).trim(); },
        remove: (c) => { this.className = this.className.split(/\s+/).filter((x) => x && x !== c).join(" "); },
      };
      this.style = { setProperty: () => {} };
    }
    get firstChild() { return this.children[0] || null; }
    appendChild(c) { c.parentElement = this; c.parentNode = this; this.children.push(c); return c; }
    insertBefore(c) { return this.appendChild(c); }
    remove() {}
    replaceWith() {}
    replaceChildren(...nodes) { this.children = []; nodes.forEach((n) => this.appendChild(n)); }
    contains() { return true; }
    setAttribute(k, v) { this.attrs[k] = String(v); if (k === "class") this.className = String(v); }
    getAttribute(k) { return this.attrs[k] ?? null; }
    hasAttribute(k) { return k in this.attrs; }
    querySelector() { return null; }
    querySelectorAll() { return []; }
    matches(sel) {
      return sel.split(",").map((s) => s.trim()).filter(Boolean).some((part) => {
        if (part.startsWith(".")) {
          const classes = part.slice(1).split(".");
          const own = this.className.split(/\s+/);
          return classes.every((c) => own.includes(c));
        }
        if (part.startsWith("[") && part.endsWith("]")) {
          return this.hasAttribute(part.slice(1, -1));
        }
        return this.tagName === part.toUpperCase();
      });
    }
    closest(sel) {
      let cur = this;
      while (cur) {
        if (cur.matches(sel)) return cur;
        cur = cur.parentElement;
      }
      return null;
    }
  }

  let hitTarget = null;
  let hasEditingClass = false;
  let selectionText = "";
  let editorEditingFlag = false;
  const pullBody = new MiniPullNode("body");
  const pullDocEl = new MiniPullNode("html");
  pullDocEl.appendChild(pullBody);

  const pullDoc = {
    body: pullBody,
    documentElement: pullDocEl,
    scrollingElement: pullDocEl,
    createElement: (t) => new MiniPullNode(t),
    createElementNS: (_ns, t) => new MiniPullNode(t),
    getElementById: () => null,
    querySelector: (sel) => (sel === ".rk-map2.editing" && hasEditingClass ? new MiniPullNode("div", { className: "rk-map2 editing" }) : null),
    querySelectorAll: () => [],
    elementFromPoint: (x, y) => (x >= 0 && y >= 0 ? hitTarget : null),
    addEventListener: () => {},
  };
  const pullWin = {
    document: pullDoc,
    scrollY: 0,
    innerHeight: 800,
    requestAnimationFrame: (fn) => fn(),
    addEventListener: () => {},
    getSelection: () => selectionText,
    getComputedStyle: (node) => ({ overflowY: node.overflowY || "visible" }),
    rkBoardMapEditor: { isAnyEditing: () => editorEditingFlag },
    RkBoardHost: { post: () => {} },
  };
  const pullCtx = vm.createContext({ window: pullWin, document: pullDoc, console, Math, Date, Number, String, Boolean, Array, Object, Set, WeakMap, JSON, isFinite, parseFloat, parseInt, RegExp });
  vm.runInContext(boardSrc, pullCtx);

  const renderMode = (mode) => pullWin.rkBoard.render({
    token: "t", mode, boardId: "b1", revisionId: "r1", panels: [], state: {}, theme: {}, vars: {}, labels: {}, local: {},
  });

  const plainDiv = new MiniPullNode("div", { className: "rk-card" });
  pullBody.appendChild(plainDiv);
  hitTarget = plainDiv;

  renderMode("tray");
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === true, "canPullDownAt allows tray at scroll top on plain card");
  renderMode("focus");
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === true, "canPullDownAt allows focus at scroll top on plain card");
  renderMode("dock");
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === false, "canPullDownAt rejects dock mode");
  renderMode("float");
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === false, "canPullDownAt rejects float mode");
  renderMode("focus");

  pullDocEl.scrollTop = 12;
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === false, "canPullDownAt rejects when document is scrolled");
  pullDocEl.scrollTop = 0;
  pullWin.scrollY = 4;
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === false, "canPullDownAt rejects when window.scrollY > 1");
  pullWin.scrollY = 0;

  // Inner scrollable container checks
  const scrollWrap = new MiniPullNode("div", { scrollTop: 0, scrollHeight: 400, clientHeight: 150, overflowY: "auto" });
  const innerLeaf = new MiniPullNode("span");
  scrollWrap.appendChild(innerLeaf);
  pullBody.appendChild(scrollWrap);
  hitTarget = innerLeaf;
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === true, "canPullDownAt allows inner scroller at top");
  scrollWrap.scrollTop = 20;
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === false, "canPullDownAt rejects inner scroller when scrolled down");
  scrollWrap.scrollTop = 0;

  // Blocked element selectors
  for (const [desc, node] of [
    ["canvas", new MiniPullNode("canvas")],
    ["iframe", new MiniPullNode("iframe")],
    ["input", new MiniPullNode("input")],
    ["textarea", new MiniPullNode("textarea")],
    ["select", new MiniPullNode("select")],
    ["contenteditable", new MiniPullNode("div", { attrs: { contenteditable: "true" } })],
    [".rk-map", new MiniPullNode("div", { className: "rk-map" })],
    [".rk-map2", new MiniPullNode("div", { className: "rk-map2" })],
    ["data-rk-nodrag", new MiniPullNode("div", { attrs: { "data-rk-nodrag": "1" } })],
  ]) {
    const child = new MiniPullNode("span");
    node.appendChild(child);
    pullBody.appendChild(node);
    hitTarget = child;
    expect(pullWin.rkBoard.canPullDownAt(50, 50) === false, `canPullDownAt rejects touches inside ${desc}`);
  }

  // Editor & selection & null target protections
  hitTarget = plainDiv;
  editorEditingFlag = true;
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === false, "canPullDownAt rejects when rkBoardMapEditor.isAnyEditing()");
  editorEditingFlag = false;
  hasEditingClass = true;
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === false, "canPullDownAt rejects when .rk-map2.editing exists");
  hasEditingClass = false;
  selectionText = "selected text";
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === false, "canPullDownAt rejects active text selection");
  selectionText = "";
  expect(pullWin.rkBoard.canPullDownAt(-1, 50) === false, "canPullDownAt rejects null hit target");
  expect(pullWin.rkBoard.canPullDownAt(NaN, 50) === false, "canPullDownAt rejects non-finite coordinates");
  expect(pullWin.rkBoard.canPullDownAt(50, 50) === true, "canPullDownAt recovers cleanly once blockers clear");
}

if (failures.length) {
  console.error(`FAIL ${failures.length}/${checks}`);
  for (const f of failures.slice(0, 40)) console.error("  " + f);
  process.exit(1);
}
console.log(`OK ${checks} checks`);
