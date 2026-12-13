#!/usr/bin/env node
// Comprehensive offline verification for RikkiHub Board Phase 4B (E6 offline runtime & inlineAssets):
// - `node --check` on board.js + board.html asset order verification (8 CSS + 11 JS)
// - `assetUrl(name)` / `imageSrc("asset:...")`: resolves inlineAssets data URI first, returns ""
//   (never https://rikkihub.local/...) when offline & missing, falls back to ASSET_BASE when online
// - FREE iframe `frameDoc`: rewrites literal `asset:` via inlineAssets, omits https://rikkihub.local
//   from CSP when offline, embeds PANEL_SHIM whose `window.board.asset(name)` resolves inlineAssets,
//   returns "" when offline & missing, and rejects prototype keys
// - `payload.paused === true` pauses immediately on `rkBoard.render(payload)` (main frame + iframe)
// Node 22, zero dependencies, offline.
//   node scripts/check-board-phase4b.mjs
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const boardDir = join(root, "app/src/main/assets/board");

const failures = [];
let checks = 0;
function expect(ok, msg) {
  checks++;
  if (!ok) failures.push(msg);
}

// ---------- 0. Static checks ----------

const iconsPath = join(boardDir, "board-icons.js");
const boardPath = join(boardDir, "board.js");
const htmlPath = join(boardDir, "board.html");
const iconsSrc = readFileSync(iconsPath, "utf8");
const boardSrc = readFileSync(boardPath, "utf8");
const htmlSrc = readFileSync(htmlPath, "utf8");

for (const [label, filePath] of [
  ["board-icons.js", iconsPath],
  ["board.js", boardPath],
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

const cssLinks = [...htmlSrc.matchAll(/<link\b[^>]*rel=["']stylesheet["'][^>]*href=["']([^"']+)["'][^>]*>/gi)].map((m) => m[1]);
const jsScripts = [...htmlSrc.matchAll(/<script\b[^>]*src=["']([^"']+)["'][^>]*>/gi)].map((m) => m[1]);
expect(cssLinks.length === 8, `board.html declares 8 stylesheets (got ${cssLinks.length})`);
expect(jsScripts.length === 11, `board.html declares 11 scripts (got ${jsScripts.length})`);
expect(cssLinks[0] === "board.css", "board.css is the first stylesheet in board.html");
expect(jsScripts[0] === "board-icons.js" && jsScripts[1] === "board.js", "board-icons.js and board.js load first in board.html");

// ---------- 1. Minimal DOM / VM harness ----------

function matchesSimple(node, sel) {
  if (!node || node.nodeType !== 1) return false;
  let s = sel.trim();
  if (!s) return false;
  if (s.startsWith(":scope >")) s = s.slice(8).trim();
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
      if (!(k in node.attrs)) return false;
    } else if (node.attrs[k] !== v) {
      return false;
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
    this.src = "";
    this.alt = "";
    this.srcdoc = "";
    this.contentWindow = { posted: [], postMessage(m) { this.posted.push(m); } };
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
    if (k === "src") this.src = String(v);
    if (k === "id") this.id = String(v);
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
  removeChild(c) {
    const i1 = this.childNodes.indexOf(c);
    if (i1 >= 0) this.childNodes.splice(i1, 1);
    const i2 = this.children.indexOf(c);
    if (i2 >= 0) this.children.splice(i2, 1);
    c.parentNode = null;
    return c;
  }
  replaceWith(n) {
    if (!this.parentNode) return;
    this.parentNode.insertBefore(n, this);
    this.parentNode.removeChild(this);
  }
  remove() { if (this.parentNode) this.parentNode.removeChild(this); }
  contains(other) {
    let cur = other;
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
  querySelectorAll(sel) {
    const out = [];
    const direct = sel.trim().startsWith(":scope >");
    const walk = (n) => {
      for (const ch of n.children) {
        if (matchesSimple(ch, sel)) out.push(ch);
        if (!direct) walk(ch);
      }
    };
    walk(this);
    return out;
  }
  querySelector(sel) { return this.querySelectorAll(sel)[0] || null; }
  closest(sel) {
    let cur = this;
    while (cur && cur.nodeType === 1) {
      if (matchesSimple(cur, sel)) return cur;
      cur = cur.parentNode;
    }
    return null;
  }
  getBoundingClientRect() { return { left: 0, top: 0, width: 320, height: 120, right: 320, bottom: 120 }; }
}

function createHarness() {
  const docEl = new FakeNode("html");
  const head = new FakeNode("head");
  const body = new FakeNode("body");
  docEl.appendChild(head);
  docEl.appendChild(body);
  const docListeners = {};
  const winListeners = {};
  const hostPosts = [];
  const document = {
    documentElement: docEl,
    head,
    body,
    createElement: (tag) => new FakeNode(tag),
    createElementNS: (ns, tag) => new FakeNode(tag, ns),
    createTextNode: (text) => new FakeTextNode(text),
    getElementById: (id) => {
      const walk = (n) => {
        if (n.id === id || n.attrs.id === id) return n;
        for (const ch of n.children) {
          const hit = walk(ch);
          if (hit) return hit;
        }
        return null;
      };
      return walk(docEl);
    },
    querySelector: (s) => docEl.querySelector(s),
    querySelectorAll: (s) => docEl.querySelectorAll(s),
    addEventListener: (t, fn) => { (docListeners[t] ||= []).push(fn); },
    removeEventListener: () => {},
  };
  const ctx = {
    console,
    Math,
    Date,
    Number,
    String,
    Boolean,
    Array,
    Object,
    RegExp,
    JSON,
    Error,
    TypeError,
    WeakMap,
    Map,
    Set,
    Promise,
    isFinite,
    isNaN,
    parseInt,
    parseFloat,
    encodeURIComponent,
    decodeURIComponent,
    setTimeout: (fn) => { return 1; },
    clearTimeout: () => {},
    requestAnimationFrame: (fn) => { fn(16); return 1; },
    cancelAnimationFrame: () => {},
    document,
    Node: { ELEMENT_NODE: 1, TEXT_NODE: 3 },
    RkBoardHost: { post: (tok, raw) => hostPosts.push({ token: tok, msg: JSON.parse(raw) }) },
    addEventListener: (t, fn) => { (winListeners[t] ||= []).push(fn); },
    removeEventListener: () => {},
    getSelection: () => null,
    matchMedia: () => ({ matches: false, addEventListener: () => {} }),
  };
  ctx.window = ctx;
  ctx.self = ctx;
  ctx.globalThis = ctx;
  vm.createContext(ctx);
  vm.runInContext(iconsSrc, ctx, { filename: "board-icons.js" });
  vm.runInContext(boardSrc, ctx, { filename: "board.js" });
  return { ctx, document, body, hostPosts };
}

// Helper: execute the PANEL_SHIM script embedded inside an iframe's srcdoc in a separate VM context.
function runIframeShim(srcdoc) {
  const match = srcdoc.match(/<script>([\s\S]*?)<\/script>/i);
  if (!match) return null;
  const shimScript = match[1];
  const docEl = new FakeNode("html");
  const body = new FakeNode("body");
  docEl.appendChild(body);
  const postedToParent = [];
  const iframeCtx = {
    console,
    Math,
    Date,
    Number,
    String,
    Boolean,
    Array,
    Object,
    RegExp,
    JSON,
    isFinite,
    encodeURIComponent,
    document: {
      documentElement: docEl,
      body,
      addEventListener: () => {},
    },
    parent: {
      postMessage: (m, target) => postedToParent.push({ m, target }),
    },
    addEventListener: () => {},
    ResizeObserver: undefined,
  };
  iframeCtx.window = iframeCtx;
  vm.createContext(iframeCtx);
  vm.runInContext(shimScript, iframeCtx, { filename: "iframe-panel-shim.js" });
  return { iframeCtx, docEl, postedToParent };
}

// ---------- 2. Test assetUrl(name) & imageSrc in offline + online modes ----------

const HERO_DATA_URI = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8b8AAAAASUVORK5CYII=";
const PORTRAIT_DATA_URI = "data:image/webp;base64,UklGRh4AAABXRUJQVlA4TBEAAAAvAAAAAAfQ//73v/+BiOh/AAA=";

{
  const { ctx, body } = createHarness();
  let capturedApi = null;
  const registered = ctx.window.rkBoardModules.register({
    id: "phase4b_probe",
    apiVersion: 1,
    types: {
      probe_img: {
        render: function (node, ctxObj, path, api) {
          capturedApi = api;
          var box = ctx.document.createElement("div");
          box.className = "rk-probe";
          return box;
        },
      },
    },
  });
  expect(registered === true, "test probe module registered cleanly with rkBoardModules");

  // 2a. Offline payload with inlineAssets + paused: true
  ctx.window.rkBoard.render({
    mode: "focus",
    boardId: "board-offline-1",
    offline: true,
    paused: true,
    ambientEnabled: false,
    inlineAssets: {
      "hero.png": HERO_DATA_URI,
      "portrait.webp": PORTRAIT_DATA_URI,
    },
    panels: [
      {
        id: "p_imgs",
        title: "Images",
        type: "COMPONENT",
        content: JSON.stringify({
          type: "column",
          children: [
            { type: "probe_img" },
            { type: "image", src: "asset:hero.png", alt: "Hero" },
            { type: "image", src: "asset:missing.png", alt: "Missing" },
          ],
        }),
      },
      {
        id: "p_free",
        title: "Free Panel",
        type: "FREE",
        content:
          '<div class="card"><img src="asset:hero.png"><img src="asset:missing.png">' +
          "<script>var u = window.board.asset('portrait.webp');</script></div>",
      },
    ],
    state: {},
    theme: {},
    vars: { "--rk-fg": "#111111", "--rk-bg": "#ffffff" },
    labels: {},
    local: {},
  });

  // Check paused immediately on render
  expect(body.classList.contains("paused"), "payload.paused === true adds 'paused' class immediately on render");
  expect(body.classList.contains("ambient-off"), "payload.paused === true adds 'ambient-off' class immediately on render");
  expect(capturedApi !== null && capturedApi.isPaused() === true, "module api.isPaused() is true immediately on render with payload.paused=true");

  // Check assetUrl / imageSrc via module API & rendered <img>
  expect(capturedApi.imageSrc("asset:hero.png") === HERO_DATA_URI, "offline imageSrc resolves present inlineAssets entry to data URI");
  expect(capturedApi.imageSrc("asset:portrait.webp") === PORTRAIT_DATA_URI, "offline imageSrc resolves second inlineAssets entry to data URI");
  const missingResolved = capturedApi.imageSrc("asset:missing.png");
  expect(missingResolved === null, `offline imageSrc returns null (from empty assetUrl) when missing (got ${String(missingResolved)})`);
  expect(String(missingResolved || "").indexOf("rikkihub.local") === -1, "offline missing asset never falls back to https://rikkihub.local/...");
  expect(capturedApi.imageSrc("asset:__proto__") === null, "offline imageSrc rejects __proto__ key");
  expect(capturedApi.imageSrc("asset:constructor") === null, "offline imageSrc rejects constructor key");

  const imgs = body.querySelectorAll("img");
  expect(imgs.length === 1, `only the present inline image renders an <img> tag when missing resolves to empty (got ${imgs.length})`);
  expect(imgs[0] && imgs[0].src === HERO_DATA_URI, "rendered component <img> uses inlineAssets data URI");
  expect(imgs.every((img) => !String(img.src || "").includes("rikkihub.local")), "no rendered <img> references https://rikkihub.local in offline mode");

  // Check FREE iframe srcdoc in offline mode
  const iframes = body.querySelectorAll("iframe");
  expect(iframes.length === 1, `FREE panel renders 1 sandboxed iframe (got ${iframes.length})`);
  const srcdoc = iframes[0]?.srcdoc || "";
  expect(srcdoc.includes(`src="${HERO_DATA_URI}"`), "FREE iframe srcdoc rewrites literal asset:hero.png via inlineAssets");
  expect(srcdoc.includes('src=""'), "FREE iframe srcdoc rewrites missing literal asset:missing.png to empty string");
  expect(!srcdoc.includes("https://rikkihub.local"), "FREE iframe srcdoc omits https://rikkihub.local completely when offline");
  expect(
    srcdoc.includes("default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; media-src data:; font-src data:"),
    "FREE iframe srcdoc embeds strict offline CSP without rikkihub.local"
  );

  // Execute embedded PANEL_SHIM in isolated VM to test window.board.asset(name) & initial paused state
  const shim = runIframeShim(srcdoc);
  expect(shim !== null && typeof shim.iframeCtx.window.board === "object", "FREE iframe PANEL_SHIM executes cleanly and exposes window.board");
  const iframeBoard = shim.iframeCtx.window.board;
  expect(iframeBoard.paused === true, "FREE iframe window.board.paused inherits true from payload.paused");
  expect(shim.docEl.classList.contains("rk-paused"), "FREE iframe html element receives rk-paused class immediately when payload.paused=true");
  expect(iframeBoard.asset("hero.png") === HERO_DATA_URI, "FREE iframe window.board.asset('hero.png') resolves inlineAssets data URI");
  expect(iframeBoard.asset("portrait.webp") === PORTRAIT_DATA_URI, "FREE iframe window.board.asset('portrait.webp') resolves inlineAssets data URI");
  const iframeMissing = iframeBoard.asset("does-not-exist.png");
  expect(iframeMissing === "", `FREE iframe window.board.asset(missing) returns '' when offline (got ${JSON.stringify(iframeMissing)})`);
  expect(!iframeMissing.includes("rikkihub.local"), "FREE iframe window.board.asset(missing) never returns rikkihub.local");
  expect(iframeBoard.asset("__proto__") === "", "FREE iframe window.board.asset('__proto__') returns '' when offline");
  expect(iframeBoard.asset("constructor") === "", "FREE iframe window.board.asset('constructor') returns '' when offline");
  expect(iframeBoard.asset("prototype") === "", "FREE iframe window.board.asset('prototype') returns '' when offline");

  // 2b. Online payload (offline: false, paused: false) with partial inlineAssets verifies fallback behavior
  ctx.window.rkBoard.render({
    mode: "focus",
    boardId: "board-online-2",
    offline: false,
    paused: false,
    ambientEnabled: true,
    inlineAssets: {
      "hero.png": HERO_DATA_URI,
    },
    panels: [
      {
        id: "p_online",
        title: "Online",
        type: "COMPONENT",
        content: JSON.stringify({
          type: "column",
          children: [
            { type: "probe_img" },
            { type: "image", src: "asset:hero.png" },
            { type: "image", src: "asset:remote.png" },
          ],
        }),
      },
      {
        id: "p_free_online",
        title: "Online Free",
        type: "FREE",
        content: '<img src="asset:hero.png"><img src="asset:remote.png">',
      },
    ],
    state: {},
    theme: {},
    vars: {},
    labels: {},
    local: {},
  });

  expect(!body.classList.contains("paused"), "payload.paused === false clears 'paused' class on render");
  expect(capturedApi.isPaused() === false, "module api.isPaused() is false when payload.paused === false");
  expect(capturedApi.imageSrc("asset:hero.png") === HERO_DATA_URI, "online mode still prefers inlineAssets when present");
  expect(
    capturedApi.imageSrc("asset:remote.png") === "https://rikkihub.local/board-asset/board-online-2/remote.png",
    "online mode falls back to ASSET_BASE for non-inlined asset"
  );

  const onlineIframes = body.querySelectorAll("iframe");
  expect(onlineIframes.length === 1, "online FREE panel renders 1 iframe");
  const onlineSrcdoc = onlineIframes[0]?.srcdoc || "";
  expect(onlineSrcdoc.includes("https://rikkihub.local"), "online FREE iframe CSP allows https://rikkihub.local");
  expect(onlineSrcdoc.includes(`src="${HERO_DATA_URI}"`), "online FREE iframe rewrites inlineAssets hit to data URI");
  expect(
    onlineSrcdoc.includes('src="https://rikkihub.local/board-asset/board-online-2/remote.png"'),
    "online FREE iframe rewrites non-inlined asset to ASSET_BASE"
  );
  const onlineShim = runIframeShim(onlineSrcdoc);
  expect(onlineShim.iframeCtx.window.board.paused === false, "online FREE iframe window.board.paused is false");
  expect(
    onlineShim.iframeCtx.window.board.asset("hero.png") === HERO_DATA_URI,
    "online FREE iframe window.board.asset prefers inlineAssets"
  );
  expect(
    onlineShim.iframeCtx.window.board.asset("remote.png") === "https://rikkihub.local/board-asset/board-online-2/remote.png",
    "online FREE iframe window.board.asset falls back to assetBase when online"
  );
}

// ---------- Summary ----------

if (failures.length > 0) {
  console.error(`FAIL: ${failures.length} of ${checks} Phase 4B checks failed:`);
  for (const f of failures) console.error("  - " + f);
  process.exit(1);
}
console.log(`PASS: ${checks} Phase 4B offline runtime & inlineAssets checks passed.`);
