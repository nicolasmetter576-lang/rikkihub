#!/usr/bin/env node
// Comprehensive offline verification for RikkiHub Board Phase 4A:
// - `node --check` + strict ES5 + zero innerHTML/outerHTML/backdrop-filter/external URLs on all 7 modules/*.js & modules/*.css
// - Full end-to-end rendering and interaction tests of all 7 modules loaded alongside board-icons.js and board.js:
//   artifact, clock, graph, messenger, corkboard, tabletop (radar/initiative/dice_log), ambient.
// - Button actions (top-level or `action` object) and every preset list button bound to item data
//   ({label, fill}, {label, send}, {label, action:{fill|send}}).
// Node 22, zero dependencies, offline.
//   node scripts/check-board-phase4a.mjs
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const boardDir = join(root, "app/src/main/assets/board");
const modDir = join(boardDir, "modules");

const MODULE_IDS = ["artifact", "clock", "graph", "messenger", "corkboard", "tabletop", "ambient"];

const failures = [];
let checks = 0;
function expect(ok, msg) {
  checks++;
  if (!ok) failures.push(msg);
}

// ---------- 0. Static checks: node --check, strict ES5, security invariants ----------

function stripCommentsAndStrings(src) {
  // Replace comments and string literals with whitespace while preserving line structure
  let out = "";
  let i = 0;
  const n = src.length;
  while (i < n) {
    const ch = src[i];
    const next = src[i + 1];
    // Line comment
    if (ch === "/" && next === "/") {
      i += 2;
      while (i < n && src[i] !== "\n") i++;
      continue;
    }
    // Block comment
    if (ch === "/" && next === "*") {
      i += 2;
      while (i < n && !(src[i] === "*" && src[i + 1] === "/")) i++;
      i += 2;
      continue;
    }
    // Single or double quoted string
    if (ch === '"' || ch === "'") {
      const q = ch;
      out += " ";
      i++;
      while (i < n && src[i] !== q) {
        if (src[i] === "\\") i += 2;
        else i++;
      }
      i++;
      continue;
    }
    // Regex literal heuristic: after operator/keyword/punctuation
    if (ch === "/") {
      const prev = out.trimEnd();
      const lastChar = prev[prev.length - 1] || "";
      if (!prev || "([{:;,=!?&|+-*~%^<>".includes(lastChar) || /\b(?:return|case|throw|typeof|void|in)$/.test(prev)) {
        out += " ";
        i++;
        let inClass = false;
        while (i < n && (inClass || src[i] !== "/")) {
          if (src[i] === "\\") { i += 2; continue; }
          if (src[i] === "[") inClass = true;
          else if (src[i] === "]") inClass = false;
          i++;
        }
        i++;
        while (i < n && /[a-z]/i.test(src[i])) i++;
        continue;
      }
    }
    out += ch;
    i++;
  }
  return out;
}

const iconsPath = join(boardDir, "board-icons.js");
const boardPath = join(boardDir, "board.js");
const iconsSrc = readFileSync(iconsPath, "utf8");
const boardSrc = readFileSync(boardPath, "utf8");

for (const [label, filePath] of [
  ["board-icons.js", iconsPath],
  ["board.js", boardPath],
  ...MODULE_IDS.map((id) => [`modules/${id}.js`, join(modDir, `${id}.js`)]),
]) {
  let ok = true;
  try {
    execFileSync(process.execPath, ["--check", filePath], { stdio: "pipe" });
  } catch (e) {
    ok = false;
    failures.push(`node --check failed on ${label}: ${e.stderr?.toString() || e.message}`);
  }
  expect(ok, `node --check passes on ${label}`);
}

const moduleSources = {};
for (const id of MODULE_IDS) {
  const jsSrc = readFileSync(join(modDir, `${id}.js`), "utf8");
  const cssSrc = readFileSync(join(modDir, `${id}.css`), "utf8");
  moduleSources[id] = { js: jsSrc, css: cssSrc };

  // Strict ES5 check
  const stripped = stripCommentsAndStrings(jsSrc);
  const es6Checks = [
    ["let declaration", /\blet\s+[\w$[{]/],
    ["const declaration", /\bconst\s+[\w$[{]/],
    ["arrow function", /=>/],
    ["class syntax", /\bclass\s+[A-Za-z_$]/],
    ["template literal", /`/],
    ["async function", /\basync\s+function\b/],
    ["await operator", /\bawait\b/],
    ["spread/rest operator", /\.\.\./],
    ["for-of loop", /\bfor\s*\([^;)]*\bof\b/],
    ["import/export", /\b(?:import|export)\b/],
  ];
  for (const [desc, rx] of es6Checks) {
    expect(!rx.test(stripped), `modules/${id}.js is strict ES5 (no ${desc})`);
  }

  // Zero innerHTML / outerHTML / insertAdjacentHTML
  expect(!/\.(?:innerHTML|outerHTML)\s*=|insertAdjacentHTML/.test(jsSrc), `modules/${id}.js has zero innerHTML/outerHTML`);
  // Zero backdrop-filter
  expect(!/backdrop-filter\s*:/i.test(cssSrc) && !/backdrop-filter/i.test(jsSrc), `modules/${id} has zero backdrop-filter`);
  // Zero external URLs
  expect(!/https?:\/\//i.test(jsSrc) && !/https?:\/\//i.test(cssSrc), `modules/${id} has zero http(s) external URLs`);
  expect(!/url\(\s*['"]?\/\//i.test(cssSrc), `modules/${id}.css has zero protocol-relative URLs`);
}

// Verify board.html registers all 7 CSS and JS files
const htmlSrc = readFileSync(join(boardDir, "board.html"), "utf8");
for (const id of MODULE_IDS) {
  expect(htmlSrc.includes(`modules/${id}.css`), `board.html links modules/${id}.css`);
  expect(htmlSrc.includes(`modules/${id}.js`), `board.html loads modules/${id}.js`);
}

// ---------- 1. Fake DOM + VM harness ----------

function matchSimpleSelector(node, sel) {
  if (!node || !node.rawTag) return false;
  let s = sel.trim();
  if (!s) return false;

  // Handle descendant selector "a b" (rightmost must match node, ancestor must match left)
  if (s.includes(" ") && !s.startsWith(":scope")) {
    const parts = s.split(/\s+/).filter(Boolean);
    if (parts.length >= 2) {
      if (!matchSimpleSelector(node, parts[parts.length - 1])) return false;
      const ancSel = parts.slice(0, -1).join(" ");
      let cur = node.parentNode;
      while (cur) {
        if (matchSimpleSelector(cur, ancSel)) return true;
        cur = cur.parentNode;
      }
      return false;
    }
  }

  // Parse compound selector: tag, .class, [attr], [attr="val"]
  const attrMatches = [];
  s = s.replace(/\[([^\]=]+)(?:=['"]?([^'"\]]*)['"]?)?\]/g, (_, name, val) => {
    attrMatches.push([name.trim(), val]);
    return "";
  });

  const classes = [];
  s = s.replace(/\.([A-Za-z0-9_-]+)/g, (_, cls) => {
    classes.push(cls);
    return "";
  });

  const tag = s.trim();
  if (tag && tag !== "*" && node.rawTag.toLowerCase() !== tag.toLowerCase()) return false;
  for (const c of classes) {
    if (!node.classList.contains(c)) return false;
  }
  for (const [k, v] of attrMatches) {
    if (v === undefined) {
      if (!(k in node.attrs) && !(k === "data-key" && node.dataset.key != null)) return false;
    } else {
      const actual = k === "data-key" && node.dataset.key != null ? String(node.dataset.key) : node.attrs[k];
      if (actual !== v) return false;
    }
  }
  return true;
}

class FakeTextNode {
  constructor(text) {
    this.nodeType = 3;
    this.textContent = String(text);
    this.parentNode = null;
    this.children = [];
  }
}

class FakeCanvasContext2D {
  constructor() {
    this.draws = 0;
    this.clears = 0;
    this.transforms = [];
    this.globalAlpha = 1;
    this.strokeStyle = "";
    this.fillStyle = "";
    this.lineWidth = 1;
    this.lineCap = "butt";
  }
  setTransform(a, b, c, d, e, f) { this.transforms.push([a, b, c, d, e, f]); }
  clearRect() { this.clears++; }
  beginPath() {}
  moveTo() {}
  lineTo() {}
  arc() {}
  stroke() { this.draws++; }
  fill() { this.draws++; }
}

class FakeNode {
  constructor(tag, ns) {
    this.nodeType = 1;
    this.tagName = String(tag).toUpperCase();
    this.rawTag = String(tag);
    this.ns = ns || null;
    this.attrs = {};
    this.children = [];
    this.childNodes = [];
    this.parentNode = null;
    this.listeners = {};
    this.dataset = {};
    this.className = "";
    this._text = "";
    this.value = "";
    this.disabled = false;
    this.type = "";
    this.src = "";
    this.alt = "";
    this.draggable = true;
    this.width = 0;
    this.height = 0;
    this.clientWidth = 320;
    this.clientHeight = 200;
    this.scrollTop = 0;
    this.scrollHeight = 200;
    this._ctx2d = null;
    const styleProps = {};
    this.style = {
      setProperty: (k, v) => { styleProps[k] = String(v); },
      getPropertyValue: (k) => styleProps[k] || "",
      props: styleProps,
    };
    const self = this;
    this.classList = {
      add: (...cs) => {
        for (const c of cs) {
          if (c && !self.classList.contains(c)) self.className = (self.className + " " + c).trim();
        }
      },
      remove: (...cs) => {
        const drop = new Set(cs);
        self.className = self.className.split(/\s+/).filter((x) => x && !drop.has(x)).join(" ");
      },
      toggle: (c, on) => {
        const want = on === undefined ? !self.classList.contains(c) : !!on;
        if (want) self.classList.add(c);
        else self.classList.remove(c);
        return want;
      },
      contains: (c) => self.className.split(/\s+/).includes(c),
    };
  }
  get textContent() {
    if (this.childNodes.length === 0) return this._text;
    return this.childNodes.map((c) => c.textContent || "").join("");
  }
  set textContent(v) {
    this.childNodes.forEach((c) => { c.parentNode = null; });
    this.children = [];
    this.childNodes = [];
    this._text = v == null ? "" : String(v);
  }
  get parentElement() { return this.parentNode; }
  get firstChild() { return this.children[0] || null; }
  get lastElementChild() { return this.children[this.children.length - 1] || null; }
  get nextSibling() {
    if (!this.parentNode) return null;
    const idx = this.parentNode.children.indexOf(this);
    return idx >= 0 ? (this.parentNode.children[idx + 1] || null) : null;
  }
  setAttribute(k, v) {
    this.attrs[k] = String(v);
    if (k === "class") this.className = String(v);
    if (k.startsWith("data-")) {
      const camel = k.slice(5).replace(/-([a-z])/g, (_, ch) => ch.toUpperCase());
      this.dataset[camel] = String(v);
    }
  }
  getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; }
  hasAttribute(k) { return k in this.attrs; }
  removeAttribute(k) { delete this.attrs[k]; }
  appendChild(c) {
    if (c.parentNode) c.parentNode.removeChild(c);
    c.parentNode = this;
    this.childNodes.push(c);
    if (c.nodeType === 1) this.children.push(c);
    return c;
  }
  insertBefore(c, ref) {
    if (c.parentNode) c.parentNode.removeChild(c);
    c.parentNode = this;
    const idxAll = ref ? this.childNodes.indexOf(ref) : -1;
    if (idxAll >= 0) this.childNodes.splice(idxAll, 0, c);
    else this.childNodes.push(c);
    if (c.nodeType === 1) {
      const idxEl = ref ? this.children.indexOf(ref) : -1;
      if (idxEl >= 0) this.children.splice(idxEl, 0, c);
      else this.children.push(c);
    }
    return c;
  }
  replaceChild(next, old) {
    if (next.parentNode) next.parentNode.removeChild(next);
    const idxAll = this.childNodes.indexOf(old);
    if (idxAll >= 0) { next.parentNode = this; old.parentNode = null; this.childNodes[idxAll] = next; }
    const idxEl = this.children.indexOf(old);
    if (idxEl >= 0) {
      if (next.nodeType === 1) this.children[idxEl] = next;
      else this.children.splice(idxEl, 1);
    }
    return old;
  }
  removeChild(c) {
    const idxAll = this.childNodes.indexOf(c);
    if (idxAll >= 0) this.childNodes.splice(idxAll, 1);
    const idxEl = this.children.indexOf(c);
    if (idxEl >= 0) this.children.splice(idxEl, 1);
    c.parentNode = null;
    return c;
  }
  replaceChildren(...nodes) {
    this.childNodes.forEach((c) => { c.parentNode = null; });
    this.children = [];
    this.childNodes = [];
    this._text = "";
    for (const n of nodes) this.appendChild(n);
  }
  replaceWith(next) {
    if (this.parentNode) this.parentNode.replaceChild(next, this);
  }
  remove() {
    if (this.parentNode) this.parentNode.removeChild(this);
  }
  contains(target) {
    let cur = target;
    while (cur) {
      if (cur === this) return true;
      cur = cur.parentNode;
    }
    return false;
  }
  addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); }
  removeEventListener(type, fn) {
    if (!this.listeners[type]) return;
    this.listeners[type] = this.listeners[type].filter((f) => f !== fn);
  }
  setPointerCapture() {}
  releasePointerCapture() {}
  getBoundingClientRect() {
    const h = this.style.height ? parseFloat(this.style.height) : this.clientHeight;
    return { left: 0, top: 0, width: this.clientWidth || 320, height: h || 200 };
  }
  getContext(kind) {
    if (kind !== "2d") return null;
    if (!this._ctx2d) this._ctx2d = new FakeCanvasContext2D();
    return this._ctx2d;
  }
  querySelectorAll(selector) {
    const parts = selector.split(",").map((s) => s.trim()).filter(Boolean);
    const out = [];
    const seen = new Set();
    for (const p of parts) {
      if (p.startsWith(":scope >")) {
        const sub = p.slice(":scope >".length).trim();
        for (const ch of this.children) {
          if (matchSimpleSelector(ch, sub) && !seen.has(ch)) { seen.add(ch); out.push(ch); }
        }
      } else {
        this.all((n) => n !== this && matchSimpleSelector(n, p)).forEach((n) => {
          if (!seen.has(n)) { seen.add(n); out.push(n); }
        });
      }
    }
    return out;
  }
  querySelector(selector) { return this.querySelectorAll(selector)[0] || null; }
  closest(selector) {
    const parts = selector.split(",").map((s) => s.trim()).filter(Boolean);
    let cur = this;
    while (cur) {
      for (const p of parts) {
        if (matchSimpleSelector(cur, p)) return cur;
      }
      cur = cur.parentNode;
    }
    return null;
  }
  all(pred, out = []) {
    if (pred(this)) out.push(this);
    for (const c of this.children) c.all(pred, out);
    return out;
  }
  click() {
    this.dispatch("click", {});
  }
  dispatch(type, ev) {
    let stopped = false;
    const e = Object.assign({
      type,
      target: this,
      currentTarget: this,
      defaultPrevented: false,
      stopPropagation() { stopped = true; },
      preventDefault() { this.defaultPrevented = true; },
    }, ev || {});
    let cur = this;
    while (cur && !stopped) {
      e.currentTarget = cur;
      for (const fn of (cur.listeners[type] || []).slice()) fn(e);
      cur = cur.parentNode;
    }
    return e;
  }
}

function createHarness() {
  const htmlRoot = new FakeNode("html");
  const bodyNode = new FakeNode("body");
  htmlRoot.appendChild(bodyNode);
  const docListeners = {};
  const winListeners = {};
  const posted = [];

  // Controlled rAF scheduler
  let rafSeq = 1;
  const rafQueue = new Map();
  let totalRafScheduled = 0;

  // Controlled reduced-motion & IntersectionObserver & ResizeObserver
  let reducedMotion = false;
  const mqlListeners = [];
  const ioInstances = [];
  const roInstances = [];

  const document = {
    body: bodyNode,
    documentElement: htmlRoot,
    scrollingElement: htmlRoot,
    activeElement: null,
    hidden: false,
    getElementById: (id) => htmlRoot.all((n) => n.attrs.id === id)[0] || null,
    querySelectorAll: (sel) => bodyNode.querySelectorAll(sel),
    querySelector: (sel) => bodyNode.querySelector(sel),
    createElement: (tag) => new FakeNode(tag),
    createElementNS: (ns, tag) => new FakeNode(tag, ns),
    createTextNode: (txt) => new FakeTextNode(txt),
    addEventListener: (t, fn) => { (docListeners[t] ||= []).push(fn); },
    removeEventListener: (t, fn) => { if (docListeners[t]) docListeners[t] = docListeners[t].filter((f) => f !== fn); },
    dispatchEvent: (t) => { for (const fn of (docListeners[t] || []).slice()) fn({ type: t }); },
  };

  class FakeIntersectionObserver {
    constructor(cb) {
      this.cb = cb;
      this.targets = new Set();
      this.disconnected = false;
      ioInstances.push(this);
    }
    observe(el) { this.targets.add(el); }
    unobserve(el) { this.targets.delete(el); }
    disconnect() { this.targets.clear(); this.disconnected = true; }
    emit(el, isIntersecting) {
      if (!this.disconnected && this.targets.has(el)) {
        this.cb([{ target: el, isIntersecting }]);
      }
    }
  }

  class FakeResizeObserver {
    constructor(cb) {
      this.cb = cb;
      this.targets = new Set();
      this.disconnected = false;
      roInstances.push(this);
    }
    observe(el) { this.targets.add(el); }
    disconnect() { this.targets.clear(); this.disconnected = true; }
  }

  const winObj = {
    innerWidth: 360,
    innerHeight: 640,
    devicePixelRatio: 3, // Intentionally > 1.5 to verify MAX_DPR clamp
    scrollY: 0,
    RkBoardHost: {
      post(tok, jsonStr) {
        posted.push({ token: tok, msg: JSON.parse(jsonStr) });
      },
    },
    requestAnimationFrame(cb) {
      const id = rafSeq++;
      totalRafScheduled++;
      rafQueue.set(id, cb);
      return id;
    },
    cancelAnimationFrame(id) {
      rafQueue.delete(id);
    },
    matchMedia(query) {
      if (String(query).includes("prefers-reduced-motion")) {
        return {
          get matches() { return reducedMotion; },
          addEventListener(t, fn) { if (t === "change") mqlListeners.push(fn); },
          removeEventListener(t, fn) {
            const idx = mqlListeners.indexOf(fn);
            if (idx >= 0) mqlListeners.splice(idx, 1);
          },
        };
      }
      return { matches: false, addEventListener() {}, removeEventListener() {} };
    },
    getComputedStyle(el) {
      return {
        paddingTop: "0px",
        paddingBottom: "0px",
        overflowY: "visible",
        getPropertyValue(prop) {
          if (prop === "--rk-is-dark") return "1";
          return (el && el.style && el.style.getPropertyValue(prop)) || "";
        },
      };
    },
    getSelection() { return ""; },
    IntersectionObserver: FakeIntersectionObserver,
    ResizeObserver: FakeResizeObserver,
    addEventListener: (t, fn) => { (winListeners[t] ||= []).push(fn); },
    removeEventListener: (t, fn) => { if (winListeners[t]) winListeners[t] = winListeners[t].filter((f) => f !== fn); },
  };

  const sandbox = {
    window: winObj,
    document,
    HTMLElement: FakeNode,
    CSS: { escape: (s) => String(s) },
    Math, Object, Number, String, Boolean, Array, JSON, Date, RegExp,
    WeakMap, Set, Map, isFinite, isNaN, parseInt, parseFloat,
    setTimeout: (fn) => { fn(); return 1; },
    clearTimeout: () => {},
    console,
  };
  vm.createContext(sandbox);
  vm.runInContext(iconsSrc, sandbox, { filename: "board-icons.js" });
  vm.runInContext(boardSrc, sandbox, { filename: "board.js" });
  for (const id of MODULE_IDS) {
    vm.runInContext(moduleSources[id].js, sandbox, { filename: `modules/${id}.js` });
  }

  // Load sample icons into rkBoardIcons
  sandbox.window.rkBoardIcons.loadPacks({
    "core-map-v1": {
      name: "Core",
      viewBox: "0 0 24 24",
      icons: {
        unit_self: { category: "unit", shapes: [{ tag: "circle", cx: 12, cy: 12, r: 5 }] },
        obj_key: { category: "object", shapes: [{ tag: "rect", x: 4, y: 10, width: 16, height: 4 }] },
      },
    },
  });

  function renderPayload(overrides) {
    const base = {
      token: "tok_secret_never_leak",
      mode: "focus",
      boardId: "b1",
      revisionId: "rev1",
      parentRevisionId: null,
      revisionSource: "USER",
      revealHidden: false,
      ambientEnabled: true,
      vars: { "--rk-is-dark": "1", "--rk-accent": "#7C9CFF" },
      labels: {
        flip: "翻面", front: "正面", details: "查看资料", locate: "地图定位",
        redacted: "[机密已涂黑]", secretLabel: "GM 机密", fillReply: "填入",
        replyPlaceholder: "输入回复…", resetLayout: "重置布局", nextTurn: "下一位",
        round: "回合", noDice: "本对话暂无掷骰记录", empty: "暂无数据",
      },
      theme: {},
      state: {},
      local: {},
      dice: [],
      panels: [],
    };
    const payload = Object.assign({}, base, overrides);
    sandbox.window.rkBoard.render(payload);
    return bodyNode;
  }

  function stepRaf(ts) {
    const entries = Array.from(rafQueue.entries());
    rafQueue.clear();
    for (const [, fn] of entries) fn(ts);
  }

  function clearPosted() { posted.length = 0; }

  return {
    sandbox,
    window: sandbox.window,
    document,
    body: bodyNode,
    posted,
    clearPosted,
    fromFrame(source, data) {
      for (const handler of winListeners.message) handler({ source, data });
    },
    renderPayload,
    stepRaf,
    activeRafCount: () => rafQueue.size,
    totalRafScheduled: () => totalRafScheduled,
    resetRafCount: () => { totalRafScheduled = 0; },
    setReducedMotion: (v) => {
      reducedMotion = !!v;
      for (const fn of mqlListeners.slice()) fn({ matches: reducedMotion });
    },
    setDocumentHidden: (v) => {
      document.hidden = !!v;
      document.dispatchEvent("visibilitychange");
    },
    ioInstances,
    roInstances,
  };
}

function panelOf(id, tree, extra = {}) {
  return Object.assign({
    id,
    title: id,
    type: "COMPONENT",
    content: JSON.stringify(tree),
    dock: null,
    pinned: true,
    collapsed: false,
    background: false,
    bare: false,
    dockOnly: false,
    tray: false,
  }, extra);
}

// ---------- 2. Module A: artifact ----------
{
  const h = createHarness();
  expect(h.window.rkBoardModules.hasType("artifact"), "artifact module registered in rkBoardModules");

  const variants = ["ticket", "polaroid", "dossier", "clipping", "letter", "evidence_bag"];
  const body = h.renderPayload({
    state: {
      _entities: {
        "item:badge": { name: "警徽", summary: "编号 042" },
      },
      doc: {
        title: "机密档案 #7",
        subtitle: "特别行动组",
        serial: "CASE-007",
        stamp: "TOP SECRET",
        date: "2026-12-10",
        body: ["目击者指出港口的黑衣人持有银色钥匙。"],
        highlights: ["银色钥匙"],
        _redacted: true,
        hidden: "TOP_SECRET_LEAK_XYZ",
        records: [{ time: "22:10", note: "物证入库", by: "法医" }],
      },
    },
    panels: [
      panelOf("p_art", {
        type: "column",
        children: [
          { type: "artifact", variant: "ticket", title: "夜车车票", serial: "T-88", backNote: "背面铅笔字：午夜三点见" },
          { type: "artifact", variant: "polaroid", title: "码头抓拍", image: "asset:dock_photo.webp", entityId: "item:badge", backNote: "背面写着日期" },
          { type: "artifact", variant: "dossier", bind: "doc" },
          { type: "artifact", variant: "clipping", title: "晚报剪报", body: "昨夜港口失火，银色钥匙失踪。", highlights: ["银色钥匙"] },
          { type: "artifact", variant: "letter", title: "密信", salutation: "致侦探：", body: "小心雾中来客。", seal: "红蜡", signature: "W", backNote: "隐藏暗语" },
          { type: "artifact", variant: "evidence_bag", title: "证物袋 #3", serial: "EV-03", records: [{ time: "01:00", note: "提取指纹" }] },
        ],
      }),
    ],
  });

  for (const v of variants) {
    expect(body.querySelectorAll(`.rk-artifact-${v}`).length === 1, `artifact renders variant ${v}`);
  }
  expect(body.querySelectorAll("mark.rk-artifact-hl").length >= 2, "artifact clipping/dossier highlights matched keywords");

  // P0-1: player view renders visual redacted bars with ZERO secret text in DOM
  expect(body.querySelectorAll(".rk-artifact-redacted").length === 1, "artifact player view renders visual redacted block");
  expect(!body.textContent.includes("TOP_SECRET_LEAK_XYZ"), "P0-1: player view DOM never leaks hidden secret text");

  // Flip toggle on ticket
  const ticketEl = body.querySelector(".rk-artifact-ticket");
  const flipBtn = ticketEl.querySelector(".rk-artifact-flip");
  expect(!!flipBtn, "ticket with backNote renders flip button");
  flipBtn.click();
  const flippedTicket = body.querySelector(".rk-artifact-ticket");
  expect(flippedTicket.classList.contains("is-flipped") && flippedTicket.textContent.includes("背面铅笔字"), "artifact flip shows backNote");
  flippedTicket.querySelector(".rk-artifact-flip").click();
  expect(!body.querySelector(".rk-artifact-ticket").classList.contains("is-flipped"), "artifact flip toggles back to front");

  // Lightbox preserves raw asset: src (P1-8) while <img> uses resolved URL
  const polaroidImg = body.querySelector(".rk-artifact-polaroid img");
  expect(polaroidImg && polaroidImg.src.startsWith("https://rikkihub.local/board-asset/"), "polaroid <img> uses resolved asset URL");
  h.clearPosted();
  body.querySelector(".rk-artifact-photo.clickable").click();
  const lbMsg = h.posted.find((p) => p.msg.type === "openLightbox");
  expect(lbMsg && lbMsg.msg.src === "asset:dock_photo.webp" && lbMsg.msg.entityId === "item:badge", `P1-8: openLightbox sends raw asset: src, got ${JSON.stringify(lbMsg)}`);

  // GM view reveals hidden note
  h.renderPayload({
    revealHidden: true,
    state: {
      doc: { title: "机密档案 #7", _redacted: true, hidden: "TOP_SECRET_LEAK_XYZ" },
    },
    panels: [panelOf("p_art", { type: "artifact", variant: "dossier", bind: "doc" })],
  });
  expect(body.querySelectorAll(".rk-artifact-secret").length === 1 && body.textContent.includes("TOP_SECRET_LEAK_XYZ"), "GM view reveals artifact hidden text");
}

// ---------- 3. Module B: clock ----------
{
  const h = createHarness();
  expect(h.window.rkBoardModules.hasType("clock"), "clock module overrides builtin clock");

  // Tension auto-coloring & dock.countdown_watch thresholds compat
  const body = h.renderPayload({
    state: { low: 1, mid: 3, high: 5, watch: 4, scaled: 0, clocks: [{ id: "clk_a", label: "警报", value: 1, max: 6 }] },
    panels: [
      panelOf("p_clk", {
        type: "column",
        children: [
          { type: "clock", bind: "low", segments: 6, label: "低张力" },
          { type: "clock", bind: "mid", segments: 6, label: "中张力" },
          { type: "clock", bind: "high", segments: 6, label: "高张力" },
          { type: "clock", bind: "watch", segments: 6, thresholds: { warn: 0.5, danger: 0.8 }, label: "倒计时兼容" },
          { type: "clock", bind: "scaled", segments: 4, max: 100, interactive: true, showControls: true, label: "比例时钟" },
          {
            type: "list",
            bind: "clocks",
            item: { type: "clock", bind: "item.value", maxBind: "item.max", segments: 6, interactive: true, label: "{{item.label}}" },
          },
        ],
      }),
    ],
  });

  const clocks = body.querySelectorAll(".rk-mod-clock");
  expect(clocks.length === 6, `rendered 6 clocks, got ${clocks.length}`);
  expect(clocks[0].querySelector("path.filled")?.getAttribute("fill") === "var(--rk-accent)", "clock <50% auto-colors var(--rk-accent)");
  expect(clocks[1].querySelector("path.filled")?.getAttribute("fill") === "var(--rk-warn)", "clock 50..79% auto-colors var(--rk-warn)");
  expect(clocks[2].querySelector("path.filled")?.getAttribute("fill") === "var(--rk-danger)", "clock >=80% auto-colors var(--rk-danger)");
  expect(clocks[3].querySelector("path.filled")?.getAttribute("fill") === "var(--rk-warn)", "dock.countdown_watch thresholds compat uses var(--rk-warn)");
  expect(clocks[3].querySelectorAll(".rk-clock-wedge.interactive").length === 0, "readonly clock has no interactive wedges");

  // P1-2 proportional wedge scaling on scalar clock (segments=4, max=100, v=0 -> tap wedge #1 -> 50)
  h.clearPosted();
  const scaledWedges = clocks[4].querySelectorAll(".rk-clock-wedge");
  expect(scaledWedges.length === 4, "scaled clock has 4 interactive wedges");
  scaledWedges[1].click();
  expect(
    h.posted.length === 1 && h.posted[0].msg.type === "setState" && h.posted[0].msg.patch.scaled === 50,
    `P1-2: wedge[1] of 4/100 commits setState scaled=50, got ${JSON.stringify(h.posted)}`
  );

  // Re-render at scaled=50 (filledSegs=2) and tap wedge #1 again -> steps back to 25
  h.renderPayload({
    state: { scaled: 50, clocks: [{ id: "clk_a", label: "警报", value: 1, max: 6 }] },
    panels: [
      panelOf("p_clk", {
        type: "column",
        children: [
          { type: "clock", bind: "scaled", segments: 4, max: 100, interactive: true, showControls: true },
          { type: "list", bind: "clocks", item: { type: "clock", bind: "item.value", maxBind: "item.max", segments: 6, interactive: true } },
        ],
      }),
    ],
  });
  h.clearPosted();
  const clks2 = body.querySelectorAll(".rk-mod-clock");
  clks2[0].querySelectorAll(".rk-clock-wedge")[1].click();
  expect(
    h.posted.length === 1 && h.posted[0].msg.type === "setState" && h.posted[0].msg.patch.scaled === 25,
    `P1-2: tapping highest filled wedge steps back to 25, got ${JSON.stringify(h.posted)}`
  );

  // P0-3: clock inside list posts patchItem instead of whole-array setState!
  h.clearPosted();
  clks2[1].querySelectorAll(".rk-clock-wedge")[2].click();
  expect(
    h.posted.length === 1 &&
      h.posted[0].msg.type === "patchItem" &&
      h.posted[0].msg.arrayPath === "clocks" &&
      h.posted[0].msg.rowId === "clk_a" &&
      h.posted[0].msg.field === "value" &&
      h.posted[0].msg.value === 3,
    `P0-3: list clock posts atomic patchItem, got ${JSON.stringify(h.posted)}`
  );

  // diffPaths: AGENT revision changing scaled adds .rk-changed
  h.renderPayload({
    revisionId: "rev2",
    parentRevisionId: "rev1",
    revisionSource: "AGENT",
    state: { scaled: 75 },
    panels: [panelOf("p_clk", { type: "clock", bind: "scaled", segments: 4, max: 100 })],
  });
  expect(body.querySelector(".rk-mod-clock")?.classList.contains("rk-changed"), "clock diffPaths triggers .rk-changed on AGENT update");

  // extractDock produces 18x18 mini SVG with .rk-dock-node
  h.renderPayload({
    mode: "dock",
    state: { alarm: 3 },
    panels: [panelOf("p_clk", { type: "clock", bind: "alarm", segments: 6, label: "警戒" })],
  });
  const dockClk = body.querySelector(".rk-clock-dock.rk-dock-node");
  const dockSvg = dockClk?.querySelector("svg");
  expect(
    !!dockClk && dockSvg?.getAttribute("width") === "18" && dockSvg?.getAttribute("height") === "18" && dockClk.textContent.includes("3/6"),
    "clock extractDock renders 18x18 mini SVG with label and v/max"
  );
}

// ---------- 4. Module C: graph ----------
{
  const h = createHarness();
  expect(h.window.rkBoardModules.hasType("graph"), "graph module registered");

  // Ring & faction layouts + P0-2 hidden & maxNodes endpoint filtering
  const graphState = {
    _entities: {
      "npc:aria": { name: "艾莉亚", kind: "actor", group: "守夜人", status: "警戒" },
      "npc:bram": { name: "布拉姆", kind: "actor", group: "商会", status: "中立" },
      "npc:cora": { name: "科拉", kind: "actor", group: "守夜人", status: "友好" },
      "npc:spy": { name: "潜伏者", kind: "actor", group: "暗影", hiddenEntity: true },
    },
    _relations: [
      { id: "r_ab", from: "npc:aria", to: "npc:bram", label: "合作", note: "约定在码头会合" },
      { id: "r_ac", from: "npc:aria", to: "npc:cora", label: "同盟", bidirectional: true },
      { id: "r_spy", from: "npc:aria", to: "npc:spy", label: "暗中监视" },
      { id: "r_hid", from: "npc:bram", to: "npc:cora", label: "秘密交易", hidden: true },
    ],
  };

  // Faction layout with maxNodes=3 (all 3 visible entities kept; spy + hidden edge stripped)
  const body = h.renderPayload({
    state: graphState,
    panels: [panelOf("p_g", { type: "graph", title: "人物关系", layout: "faction", maxNodes: 3 })],
  });
  expect(body.querySelectorAll(".rk-graph-node").length === 3, "graph filters hidden entity (3 visible nodes)");
  expect(body.querySelectorAll(".rk-graph-edge").length === 2, "P0-2: graph filters edges to hidden node & hidden edges (2 visible edges)");
  expect(body.querySelectorAll(".rk-graph-group-arc").length === 2, "faction layout renders sector arcs for 2 factions");
  expect(body.querySelector(".rk-graph-meta")?.textContent === "3 / 2", "graph meta count reflects post-filter visible counts");

  // Tap node -> detail bar with openEntity & locateEntity
  body.querySelector('[data-node-id="npc:aria"]').click();
  const nodeBar = body.querySelector(".rk-graph-bar");
  expect(!!nodeBar && nodeBar.textContent.includes("艾莉亚"), "tapping graph node opens detail bar");
  const btns = nodeBar.querySelectorAll(".rk-graph-act-btn");
  h.clearPosted();
  btns[0].click(); // openEntity
  btns[1].click(); // locateEntity (no map panel mounted -> posts locateEntity)
  expect(
    h.posted.some((p) => p.msg.type === "openEntity" && p.msg.entityId === "npc:aria"),
    "graph node Details posts openEntity with canonical _entities key"
  );
  expect(
    h.posted.some((p) => p.msg.type === "locateEntity" && p.msg.entityId === "npc:aria"),
    "graph node Locate posts locateEntity with canonical _entities key"
  );

  // Tap edge -> detail bar with relation note
  body.querySelector('[data-edge-id="r_ab"]').click();
  const edgeBar = body.querySelector(".rk-graph-bar");
  expect(!!edgeBar && edgeBar.textContent.includes("约定在码头会合"), "tapping graph edge opens edge summary bar");

  // Ring layout + maxNodes=2 truncation strips edges whose endpoint (npc:cora) was truncated (P0-2)
  h.renderPayload({
    state: graphState,
    panels: [panelOf("p_g2", { type: "graph", title: "环形图", layout: "ring", maxNodes: 2 })],
  });
  expect(body.querySelectorAll(".rk-graph-node").length === 2, "ring layout obeys maxNodes=2");
  expect(body.querySelectorAll(".rk-graph-edge").length === 1, "P0-2: edge to maxNodes-truncated npc:cora is stripped");
  expect(body.querySelectorAll(".rk-graph-group-arc").length === 0, "ring layout renders no faction arcs");
}

// ---------- 5. Module D: messenger ----------
{
  const h = createHarness();
  expect(h.window.rkBoardModules.hasType("messenger"), "messenger module registered");

  const commState = {
    channels: [
      {
        id: "ch1",
        name: "总部",
        unread: 0,
        messages: [
          { from: "联络员", side: "in", text: "目标已抵达码头", time: "21:05" },
          { from: "我", side: "out", text: "收到", time: "21:06", read: true },
        ],
        quickReplies: [{ label: "正在前往", text: "我正赶往码头" }],
      },
      {
        id: "ch2",
        name: "加密频道",
        unread: 2,
        messages: [{ from: "线人", side: "in", text: "小心3号仓库", time: "21:07" }],
      },
    ],
    termLogs: [
      { from: "sys", text: "BOOT OK", level: "ok", time: "00:01" },
      { from: "auth", text: "INTRUSION", level: "error", time: "00:02" },
    ],
    radioMsgs: [
      { from: "ALPHA-1", text: "雾气渐浓，请求支援", time: "23:15" },
    ],
  };

  const body = h.renderPayload({
    state: commState,
    panels: [
      panelOf("p_msg", {
        type: "column",
        children: [
          { type: "messenger", style: "chat", channelsBind: "channels", allowInput: true },
          { type: "messenger", style: "terminal", messagesBind: "termLogs", channelName: "ttyS0", allowInput: false },
          { type: "messenger", style: "radio", messagesBind: "radioMsgs", freq: "144.8 MHz", signal: 4, allowInput: false },
        ],
      }),
    ],
  });

  expect(!!body.querySelector(".rk-msg-chat") && body.querySelectorAll(".rk-msg-bubble").length === 2, "messenger chat style renders bubbles");
  expect(!!body.querySelector(".rk-msg-terminal .rk-msg-term-head") && body.querySelectorAll(".rk-msg-lvl-error").length === 1, "messenger terminal style renders header & error line");
  expect(!!body.querySelector(".rk-msg-radio .rk-msg-signal-svg") && body.querySelector(".rk-msg-radio-freq")?.textContent.includes("144.8 MHz"), "messenger radio style renders freq & signal SVG");

  // Quick reply posts fill
  h.clearPosted();
  body.querySelector(".rk-msg-qr").click();
  const fillQr = h.posted.find((p) => p.msg.type === "fill");
  expect(fillQr && fillQr.msg.text.includes("总部") && fillQr.msg.text.includes("我正赶往码头"), `messenger quick reply posts fill, got ${JSON.stringify(fillQr)}`);

  // P1-6: Input draft persists across re-render (same tree, updated state/revision)
  const inputEl = body.querySelector(".rk-msg-input");
  inputEl.value = "草稿未发内容";
  inputEl.dispatch("input");
  const msgPanelTree = {
    type: "column",
    children: [
      { type: "messenger", style: "chat", channelsBind: "channels", allowInput: true },
      { type: "messenger", style: "terminal", messagesBind: "termLogs", channelName: "ttyS0", allowInput: false },
      { type: "messenger", style: "radio", messagesBind: "radioMsgs", freq: "144.8 MHz", signal: 4, allowInput: false },
    ],
  };
  h.renderPayload({
    revisionId: "rev2",
    state: commState,
    panels: [panelOf("p_msg", msgPanelTree)],
  });
  expect(body.querySelector(".rk-msg-input")?.value === "草稿未发内容", "P1-6: messenger input draft survives re-render");
  h.clearPosted();
  body.querySelector(".rk-msg-send").click();
  const fillDraft = h.posted.find((p) => p.msg.type === "fill");
  expect(fillDraft && fillDraft.msg.text.includes("草稿未发内容") && body.querySelector(".rk-msg-input")?.value === "", "messenger Fill button posts fill and clears draft");

  // Multi-channel switch clears unread dot locally without mutating AI state
  expect(body.querySelectorAll(".rk-msg-tab.has-unread").length === 1, "unread channel shows unread dot initially");
  h.clearPosted();
  body.querySelectorAll(".rk-msg-tab")[1].click();
  expect(body.querySelectorAll(".rk-msg-tab.has-unread").length === 0, "clicking unread channel clears unread dot locally");
  expect(h.posted.filter((p) => p.msg.type === "setState").length === 0, "clearing unread dot never mutates AI state");
}

// ---------- 6. Module E: corkboard ----------
{
  const h = createHarness();
  expect(h.window.rkBoardModules.hasType("corkboard"), "corkboard module registered");

  const cbState = {
    _entities: {
      "clue:key": { name: "银钥匙" },
    },
    clues: [
      { id: "n1", title: "银钥匙", text: "在码头发现", image: "asset:key.png", entityId: "clue:key" },
      { id: "n2", title: "撕碎的船票", text: "时间是22:00" },
      { id: "n_hid", title: "凶手日记", text: "绝密", hidden: true },
    ],
    links: [
      { id: "l1", from: "n1", to: "n2", tone: "red", label: "时间矛盾", note: "钥匙比船票早出现" },
      { id: "l_hid", from: "n1", to: "n_hid", tone: "blue", label: "剧透连线" },
    ],
  };

  const body = h.renderPayload({
    state: cbState,
    panels: [panelOf("p_cb", { type: "corkboard", title: "案件推理板", notesBind: "clues", linksBind: "links" })],
  });

  const cards = body.querySelectorAll(".rk-mod-cb-card");
  expect(cards.length === 2, "corkboard filters hidden note (2 visible cards)");
  expect(body.querySelectorAll(".rk-mod-cb-link-line").length === 1, "corkboard filters link to hidden endpoint");
  expect(cards[0].style.left !== cards[1].style.left, "corkboard auto-grid assigns distinct positions");

  const origLeft = cards[0].style.left;
  const origTop = cards[0].style.top;

  // P1-6: pointercancel rolls back position and posts ZERO local messages
  h.clearPosted();
  cards[0].dispatch("pointerdown", { isPrimary: true, pointerId: 1, clientX: 50, clientY: 50 });
  cards[0].dispatch("pointermove", { isPrimary: true, pointerId: 1, clientX: 110, clientY: 90 });
  expect(cards[0].classList.contains("dragging"), "dragging class added after moving > 5px");
  cards[0].dispatch("pointercancel", { isPrimary: true, pointerId: 1 });
  expect(cards[0].style.left === origLeft && cards[0].style.top === origTop && !cards[0].classList.contains("dragging"), "P1-6: pointercancel reverts position");
  expect(h.posted.filter((p) => p.msg.type === "local").length === 0, "P1-6: pointercancel persists nothing");

  // Pointer drag > 5px persists namespaced key cb:r:n1 (P1-7)
  h.clearPosted();
  cards[0].dispatch("pointerdown", { isPrimary: true, pointerId: 2, clientX: 50, clientY: 50 });
  cards[0].dispatch("pointermove", { isPrimary: true, pointerId: 2, clientX: 130, clientY: 110 });
  cards[0].dispatch("pointerup", { isPrimary: true, pointerId: 2, clientX: 130, clientY: 110 });
  const localMsg = h.posted.find((p) => p.msg.type === "local");
  expect(
    localMsg && localMsg.msg.key === "cb:r:n1" && typeof localMsg.msg.value?.x === "number" && typeof localMsg.msg.value?.y === "number",
    `P1-7: drag persists cb:r:n1 {x,y}, got ${JSON.stringify(localMsg)}`
  );

  // Tap card (move <= 5px) opens detail panel -> image opens lightbox with raw asset: src
  cards[0].dispatch("pointerdown", { isPrimary: true, pointerId: 3, clientX: 60, clientY: 60 });
  cards[0].dispatch("pointerup", { isPrimary: true, pointerId: 3, clientX: 61, clientY: 61 });
  const detail = body.querySelector(".rk-mod-cb-detail");
  expect(!!detail && detail.textContent.includes("在码头发现"), "tapping corkboard card opens detail bar");
  h.clearPosted();
  detail.querySelector(".rk-mod-cb-detail-img-btn").click();
  expect(h.posted.some((p) => p.msg.type === "openLightbox" && p.msg.src === "asset:key.png"), "corkboard detail image opens lightbox with raw asset: src");

  // Reset layout clears persisted keys
  h.clearPosted();
  body.querySelector(".rk-mod-cb-reset").click();
  expect(
    h.posted.some((p) => p.msg.type === "local" && p.msg.key === "cb:r:n1" && p.msg.value === null),
    "Reset Layout clears cb:r:n1 via local null"
  );
}

// ---------- 7. Module F: tabletop (radar / initiative / dice_log) ----------
{
  const h = createHarness();
  expect(h.window.rkBoardModules.hasType("radar") && h.window.rkBoardModules.hasType("initiative") && h.window.rkBoardModules.hasType("dice_log"), "tabletop registers radar, initiative, dice_log");

  const body = h.renderPayload({
    dice: [
      { entryId: "m1:d1", id: "d1", name: "侦查", roll: "1d100", value: 15, faces: [15], label: "大成功", turn: 3 },
      { entryId: "m1:d2", id: "d2", name: "伤害", roll: "2d6+3", value: 12, faces: [4, 5], label: "部分命中", turn: 3 },
      { entryId: "m0:d1", id: "d1", name: "潜行", roll: "1d100", value: 98, faces: [98], label: "大失败", turn: 2 },
    ],
    state: {
      statsSmall: [
        { label: "力量", value: 14 },
        { label: "敏捷", value: 18 },
        { label: "体质", value: 12 },
        { label: "智力", value: 16 },
        { label: "感知", value: 10 },
      ],
      combat: {
        order: [
          { id: "hero", entityId: "npc:hero", name: "主角", score: 18, hp: 20, maxHp: 24 },
          { id: "ambush", name: "伏兵", score: 15, hidden: true },
          { id: "orc", name: "兽人", score: 11, hp: 15 },
        ],
        active: "hero",
        round: 2,
      },
    },
    panels: [
      panelOf("p_tt", {
        type: "column",
        children: [
          { type: "radar", title: "五维属性", axesBind: "statsSmall", showMax: true },
          { type: "initiative", title: "先攻顺位", entriesBind: "combat.order", activeBind: "combat.active", roundBind: "combat.round" },
          { type: "dice_log", title: "掷骰记录", limit: 6 },
        ],
      }),
    ],
  });

  // radar: 5 axes, 4 grid polygons, auto max=20 because all values <= 20
  expect(body.querySelectorAll(".rk-radar-grid").length === 4, "radar draws 4 concentric grid polygons");
  expect(body.querySelectorAll(".rk-radar-dot").length === 5, "radar draws 5 vertex dots");
  expect(body.querySelector(".rk-radar")?.textContent.includes("18/20"), "radar auto-scales max to 20 when highest <= 20");

  // initiative: hidden entry skipped, active marked, Next posts advanceTurn
  const initCards = body.querySelectorAll(".rk-init-card");
  expect(initCards.length === 2, "initiative skips hidden row in player view");
  expect(initCards[0].classList.contains("active"), "initiative highlights active entry");
  h.clearPosted();
  body.querySelector(".rk-init-next").click();
  const advMsg = h.posted.find((p) => p.msg.type === "advanceTurn");
  expect(
    advMsg && advMsg.msg.entriesPath === "combat.order" && advMsg.msg.activePath === "combat.active" && advMsg.msg.roundPath === "combat.round" && advMsg.msg.delta === 1,
    `initiative Next posts atomic advanceTurn, got ${JSON.stringify(advMsg)}`
  );

  // dice_log: reads payload.dice, renders tones & multi-die faces
  const diceRows = body.querySelectorAll(".rk-dice-row");
  expect(diceRows.length === 3, "dice_log renders 3 frozen rolls from payload.dice");
  expect(body.querySelectorAll(".rk-dice-badge.tone-ok").length === 1, "dice_log classifies 大成功 as tone-ok");
  expect(body.querySelectorAll(".rk-dice-badge.tone-warn").length === 1, "dice_log classifies 部分命中 as tone-warn");
  expect(body.querySelectorAll(".rk-dice-badge.tone-danger").length === 1, "dice_log classifies 大失败 as tone-danger");
  expect(body.querySelector(".rk-dice-faces")?.textContent === "[4,5]", "dice_log displays multi-die faces [4,5]");

  // dice_log empty state
  h.renderPayload({ dice: [], panels: [panelOf("p_empty_dice", { type: "dice_log" })] });
  expect(!!body.querySelector(".rk-dice-empty"), "dice_log renders empty state when no rolls exist");
}

// ---------- 8. Module G: ambient ----------
{
  const h = createHarness();
  expect(h.window.rkBoardModules.hasType("ambient"), "ambient module registered");

  // CSS effects (scanline, vignette): 0 canvas, 0 rAF
  h.resetRafCount();
  const body = h.renderPayload({
    panels: [
      panelOf("p_amb_css", {
        type: "column",
        children: [
          { type: "ambient", effect: "scanline", intensity: 0.5 },
          { type: "ambient", effect: "vignette", intensity: 0.7 },
        ],
      }),
    ],
  });
  expect(body.querySelectorAll(".rk-ambient-scanline").length === 1 && body.querySelectorAll(".rk-ambient-vignette").length === 1, "ambient mounts CSS scanline & vignette");
  expect(body.querySelectorAll("canvas.rk-ambient-canvas").length === 0, "CSS ambient effects allocate 0 canvas");
  expect(h.activeRafCount() === 0 && h.totalRafScheduled() === 0, "CSS ambient effects schedule 0 rAF");

  // Particle effects (rain, snow, embers, dust): canvas with dpr<=1.5, <=32 particles, <=24fps throttle
  for (const eff of ["rain", "snow", "embers", "dust"]) {
    h.resetRafCount();
    h.renderPayload({
      panels: [panelOf("p_amb_p", { type: "ambient", effect: eff, intensity: 1.0 })],
    });
    const canvas = body.querySelector("canvas.rk-ambient-canvas");
    expect(!!canvas, `ambient ${eff} creates canvas`);
    // dpr was 3 -> clamped to 1.5, width 320 * 1.5 = 480
    expect(canvas.width === 480, `ambient ${eff} clamps dpr <= 1.5 (width=${canvas.width})`);
    expect(h.activeRafCount() === 1, `ambient ${eff} starts 1 rAF loop`);

    // Frame 1 at ts=100 -> draws <= 32 particles
    h.stepRaf(100);
    const ctx2d = canvas.getContext("2d");
    const drawsAfterFirst = ctx2d.draws;
    expect(drawsAfterFirst >= 4 && drawsAfterFirst <= 32, `ambient ${eff} draws <= 32 particles (${drawsAfterFirst})`);

    // Frame 2 at ts=116 (+16ms < 42ms) -> throttled (0 new draws!)
    h.stepRaf(116);
    expect(ctx2d.draws === drawsAfterFirst, `ambient ${eff} throttles <= 24fps (16ms skipped)`);

    // Frame 3 at ts=150 (+50ms >= 42ms) -> draws next frame
    h.stepRaf(150);
    expect(ctx2d.draws > drawsAfterFirst && ctx2d.draws <= drawsAfterFirst + 32, `ambient ${eff} advances after >= 42ms`);
  }

  // Guardrail 1: paused=true -> 0 rAF
  h.window.rkBoard.setPaused(true);
  expect(h.activeRafCount() === 0, "ambient freezes to 0 rAF when paused=true");
  h.window.rkBoard.setPaused(false);
  expect(h.activeRafCount() === 1, "ambient resumes when paused=false");

  // Guardrail 2: document.hidden=true -> 0 rAF
  h.setDocumentHidden(true);
  expect(h.activeRafCount() === 0, "ambient freezes to 0 rAF when document.hidden=true");
  h.setDocumentHidden(false);
  expect(h.activeRafCount() === 1, "ambient resumes when document visible");

  // Guardrail 3: prefers-reduced-motion -> 0 rAF
  h.setReducedMotion(true);
  expect(h.activeRafCount() === 0, "ambient freezes to 0 rAF when prefers-reduced-motion=reduce");
  h.setReducedMotion(false);
  expect(h.activeRafCount() === 1, "ambient resumes when reduced-motion off");

  // Guardrail 4: off-screen inline ambient (IntersectionObserver) -> 0 rAF
  const inlineHost = body.querySelector(".rk-mod-ambient");
  const lastIo = h.ioInstances[h.ioInstances.length - 1];
  lastIo.emit(inlineHost, false);
  expect(h.activeRafCount() === 0, "ambient freezes to 0 rAF when off-screen via IntersectionObserver");
  lastIo.emit(inlineHost, true);
  expect(h.activeRafCount() === 1, "ambient resumes when back on-screen");

  // Guardrail 5: ambientEnabled=false -> 0 rAF & body.ambient-off
  h.renderPayload({
    ambientEnabled: false,
    panels: [panelOf("p_amb_p", { type: "ambient", effect: "rain", intensity: 0.8 })],
  });
  expect(h.activeRafCount() === 0 && body.classList.contains("ambient-off"), "ambient freezes to 0 rAF when ambientEnabled=false");

  // Guardrail 6: dock mode / isExtractingDock() -> 0 canvas, 0 rAF
  h.resetRafCount();
  h.renderPayload({
    mode: "dock",
    ambientEnabled: true,
    panels: [panelOf("p_amb_dock", { type: "ambient", effect: "rain" })],
  });
  // Flush the dock metrics rAF if scheduled by board.js
  h.stepRaf(200);
  expect(body.querySelectorAll("canvas.rk-ambient-canvas").length === 0, "ambient allocates 0 canvas in dock / isExtractingDock");
  expect(h.activeRafCount() === 0, "ambient runs 0 rAF in dock mode");

  // onStageRender theme.ambient mount & dispose() cleanup
  h.renderPayload({
    mode: "focus",
    ambientEnabled: true,
    theme: { ambient: { effect: "embers", intensity: 0.6 } },
    panels: [panelOf("p_txt", { type: "text", text: "Stage test" })],
  });
  expect(body.querySelectorAll(".rk-mod-ambient-stage.rk-ambient-embers").length === 1, "onStageRender mounts theme.ambient stage layer");
  expect(h.activeRafCount() === 1, "stage ambient runs 1 rAF loop");

  // Removing theme.ambient invokes dispose() and cleans up DOM + rAF
  h.renderPayload({
    mode: "focus",
    ambientEnabled: true,
    theme: {},
    panels: [panelOf("p_txt", { type: "text", text: "Stage cleared" })],
  });
  expect(body.querySelectorAll(".rk-mod-ambient-stage").length === 0, "stage ambient dispose() removes stage element");
  expect(h.activeRafCount() === 0, "stage ambient dispose() stops all rAF");
}

// The same persistent board may outlive the selected input. A timer from an old FREE frame
// cannot be allowed to address whichever recipient is visible when its message arrives.
{
  const h = createHarness();
  const panels = [
    panelOf("script", null, { type: "FREE", content: "<button>Fill</button>" }),
    panelOf("quick", { type: "button", label: "Send", send: "reply" }),
  ];
  const body = h.renderPayload({ panels, token: "main-first" });
  const oldFrame = body.querySelector("iframe");
  const oldButton = body.querySelector(".rk-btn");
  const firstWindow = oldFrame.contentWindow = { postMessage() {} };
  expect(!oldFrame.srcdoc.includes("main-first"), "the native interaction token stays in the main frame");
  h.fromFrame(firstWindow, { type: "send", text: "valid" });
  expect(h.posted.length === 1 && h.posted[0].token === "main-first", "the current FREE frame can send normally");
  h.renderPayload({ panels, token: "main-first", revisionId: "new-state" });
  expect(oldFrame === body.querySelector("iframe"), "ordinary board updates retain the sandbox and its local state");
  h.renderPayload({ panels, token: "companion" });
  const secondary = body.querySelector("iframe");
  const secondWindow = secondary.contentWindow = { postMessage() {} };
  expect(secondary !== oldFrame, "changing recipients retires the old frame even when the panel and board are identical");
  h.clearPosted();
  oldButton.click();
  h.fromFrame(firstWindow, { type: "fill", text: "late main" });
  h.fromFrame(firstWindow, { type: "send", text: "late main" });
  expect(h.posted.length === 0, "delayed main actions cannot be forwarded to the companion");
  h.renderPayload({ panels, token: "main-return" });
  const finalWindow = body.querySelector("iframe").contentWindow = { postMessage() {} };
  h.fromFrame(firstWindow, { type: "fill", text: "late main" });
  h.fromFrame(secondWindow, { type: "fill", text: "late companion" });
  h.fromFrame(finalWindow, { type: "fill", text: "valid" });
  expect(h.posted.length === 1 && h.posted[0].token === "main-return" && h.posted[0].msg.text === "valid",
    "returning to main does not re-enable either stale channel");
}

// A send may cause a busy transition, an append and finally another foreground render.
// Exercise the real sandbox shim, including a queued message that crosses each transition.
for (const mode of ["focus", "dock"]) {
  const h = createHarness();
  const source = "<script>board.fill('first'); board.send('second')</script>";
  const panels = mode === "focus"
    ? [panelOf("script", null, { type: "FREE", content: source })]
    : [panelOf("script", { type: "text", text: "Normal" }, { dock: source })];
  const render = (token, revisionId = "one", frameOwner = "same", state = {}) =>
    h.renderPayload({ panels, mode, token, revisionId, frameOwner, state }).querySelector("iframe");
  const frame = render("ready");
  const outbound = [];
  const parent = { postMessage: msg => outbound.push(msg) };
  const events = {};
  const child = frame.contentWindow = {
    addEventListener(type, callback) { events[type] = callback; },
    postMessage(msg) { events.message({ source: parent, data: msg }); },
  };
  const document = { addEventListener() {}, documentElement: new FakeNode("html") };
  const shim = frame.srcdoc.match(/<script>([\s\S]+?)<\/script>/)[1];
  vm.runInNewContext(shim, { window: child, document, parent });
  child.board.fill("first");
  child.board.send("second");
  for (const msg of outbound.splice(0)) h.fromFrame(child, msg);
  expect(h.posted.map(x => x.msg.type).join() === "fill,send", mode + ": current startup API can fill and send");
  let stateChanges = 0;
  child.board.onState(() => { stateChanges++; });
  h.clearPosted();
  for (const token of ["busy", "append", "blur", "resume", "idle"]) {
    child.board.send("queued during preceding interaction");
    expect(render(token) === frame, mode + ": keep the sandbox on " + token);
    h.fromFrame(child, outbound.shift());
    expect(!h.posted.length, mode + ": drop a queued message across " + token);
  }
  expect(!stateChanges, mode + ": channel changes do not replay the onState handler");
  child.board.send("old revision");
  expect(render("idle", "two", "same", { turns: 1 }) === frame, mode + ": keep the sandbox on state change");
  h.fromFrame(child, outbound.shift());
  expect(!h.posted.length && stateChanges === 1, mode + ": a new revision publishes its state, not queued actions");
  child.board.send("live");
  h.fromFrame(child, outbound.shift());
  expect(h.posted.length === 1 && h.posted[0].msg.text === "live" && h.posted[0].token === "idle",
    mode + ": new actions from the still-mounted frame use the fresh channel");
  expect(render("other-token", "three", "sibling") !== frame, mode + ": branch change permanently retires the frame");
  child.board.send("stale");
  h.fromFrame(child, outbound.shift());
  expect(h.posted.length === 1, mode + ": old frame cannot address a sibling branch");
}

// The DOM which produced a queued action must still belong to the current revision.
{
  const h = createHarness();
  let moduleApi;
  h.window.rkBoardModules.register({
    id: "channel_test", apiVersion: 1,
    types: { channel_test: { render(_node, _ctx, _path, api) { moduleApi = api; return api.el("div"); } } },
  });
  const panels = [
    panelOf("test", { type: "channel_test" }),
    panelOf("action", { type: "button", send: "old", label: "Old" }),
  ];
  const body = h.renderPayload({ panels, frameOwner: "main", revisionId: "old" });
  const oldModule = moduleApi;
  const oldButton = body.querySelector(".rk-btn");
  const oldPin = body.querySelector(".pin");
  h.renderPayload({ panels, frameOwner: "main", revisionId: "new" });
  h.clearPosted();
  oldButton.click();
  oldPin.click();
  oldModule.fillText("old");
  oldModule.openLightbox({ src: "asset:secret.png" });
  oldModule.requestEditInFocus({});
  oldModule.requestEnableGm();
  oldModule.setStatePath("value", 12);
  oldModule.patchItem("rows", "id", "name", "other");
  oldModule.advanceTurn({ entriesPath: "turns", activePath: "active" });
  oldModule.commitOps([]);
  expect(oldModule.mapEditorState(true, false, "old-session", "", true) === false && !h.posted.length,
    "old module timers and detached panel controls cannot act on a newer revision");
  moduleApi.fillText("current");
  expect(h.posted.length === 1 && h.posted[0].msg.text === "current", "current module remains interactive");
}

// ---------- 9. Core: button actions and preset list buttons ----------
{
  const h = createHarness();
  // The host drops blank fill/send texts (BoardMessage.parse), so only non-blank ones reach the chat input.
  const effective = () => h.posted.map((p) => p.msg).filter((m) => !((m.type === "fill" || m.type === "send") && !String(m.text).trim()));

  const body = h.renderPayload({
    panels: [panelOf("p_btn", {
      type: "column",
      children: [
        { type: "button", label: "top", send: "top-send" },
        { type: "button", label: "nested-send", action: { send: "nested-send" } },
        { type: "button", label: "nested-fill", action: { fill: "nested-fill" } },
      ],
    })],
  });
  const btns = body.querySelectorAll(".rk-btn");
  expect(btns.length === 3, `renders 3 buttons, got ${btns.length}`);
  for (const [i, type, text] of [[0, "send", "top-send"], [1, "send", "nested-send"], [2, "fill", "nested-fill"]]) {
    h.clearPosted();
    btns[i].click();
    const msgs = effective();
    expect(
      msgs.length === 1 && msgs[0].type === type && msgs[0].text === text,
      `button #${i} posts ${type} "${text}", got ${JSON.stringify(h.posted)}`
    );
  }

  // Every preset list button bound to item data accepts {label, fill}, {label, send} and {label, action:{fill|send}}.
  const presetDir = join(boardDir, "presets");
  const presetFiles = execFileSync("find", [presetDir, "-name", "*.json"], { encoding: "utf8" }).trim().split("\n");
  const itemNodes = [];
  const walk = (n, file) => {
    if (Array.isArray(n)) { n.forEach((c) => walk(c, file)); return; }
    if (!n || typeof n !== "object") return;
    if ((n.type === "button" || n.type === "chip") && JSON.stringify(n).includes("{{item.") && /"(fill|send)"/.test(JSON.stringify(n))) {
      itemNodes.push({ file, node: n });
    }
    Object.values(n).forEach((c) => walk(c, file));
  };
  for (const f of presetFiles) {
    for (const p of JSON.parse(readFileSync(f, "utf8")).presets || []) walk([p.template, p.dockFallback], f.slice(presetDir.length + 1));
  }
  expect(itemNodes.length >= 9, `found preset list buttons bound to item actions, got ${itemNodes.length}`);

  const shapes = [
    [{ label: "a", fill: "F1" }, "fill", "F1"],
    [{ label: "b", send: "S1" }, "send", "S1"],
    [{ label: "c", action: { fill: "F2" } }, "fill", "F2"],
    [{ label: "d", action: { send: "S2" } }, "send", "S2"],
  ];
  for (const { file, node } of itemNodes) {
    for (const [item, type, text] of shapes) {
      const b = h.renderPayload({
        state: { acts: [item] },
        panels: [panelOf("p_list", { type: "list", bind: "acts", item: node })],
      });
      const el = b.querySelector(node.type === "chip" ? ".rk-chip-act" : ".rk-btn");
      if (!el) {
        // card.context_overview shows its related-object button only for items that carry an action object.
        expect(node.if === "item.action" && !item.action, `${file}: ${node.type} renders for ${JSON.stringify(item)}`);
        continue;
      }
      h.clearPosted();
      el.click();
      const msgs = effective();
      expect(
        msgs.length === 1 && msgs[0].type === type && msgs[0].text === text,
        `${file}: ${node.type} for ${JSON.stringify(item)} posts ${type} "${text}", got ${JSON.stringify(h.posted.map((p) => p.msg))}`
      );
    }
  }
}

// ---------- Summary ----------
if (failures.length) {
  console.error(`FAIL (${failures.length} of ${checks} checks failed):`);
  for (const f of failures) console.error("  -", f);
  process.exit(1);
} else {
  console.log(`PASS (${checks} checks passed)`);
}
