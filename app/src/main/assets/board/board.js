/*
 * Board runtime: renders a board snapshot for one display mode and relays panel actions to the
 * host. The host calls window.rkBoard.render(payload) / setPaused(bool) / setUpdating(bool) /
 * focusEntity(entityId) through evaluateJavascript (main frame only) and receives messages via
 * RkBoardHost.post(token, json). The token arrives with the first payload and is never passed
 * to panel frames or extension modules.
 */
(function () {
  "use strict";

  var ASSET_BASE = "https://rikkihub.local/board-asset/";
  var BAR_PALETTE = ["var(--rk-accent)", "var(--rk-accent-2)", "var(--rk-accent-3)"];
  var BASE_INTERACTIVE_SELECTOR = "button, a[href], input, textarea, select, label, summary, [role='button'], [tabindex], [contenteditable], .rk-panel-head, .rk-map, .rk-chip-act, .rk-interactive, iframe";
  var BASE_DOCK_CONTENT_SELECTORS = [
    ".rk-dbar", ".rk-chip", ".rk-dkv", ".rk-dtext", ".rk-dtag", ".rk-dimg",
    ".rk-btn", ".rk-bar", ".rk-gauge", ".rk-kv", ".rk-text", ".rk-tag",
    ".rk-card", ".rk-image", ".rk-panel-error", ".rk-dock-node"
  ];
  var RESERVED_KEYS = { __proto__: 1, constructor: 1, prototype: 1 };
  var KIND_ALIASES = { character: "actor", npc: "actor", person: "actor", place: "location", scene: "location", clue: "item", object: "item", prop: "item", faction: "group" };

  var token = null;
  var interaction = 0;
  var frameGeneration = 0;
  var frameState = null;
  var current = null;
  var frames = {};      // key -> {iframe, panelId, loaded, hasContent, height, mode}
  var ui = {};          // component UI state that survives re-renders: "panel/path" -> value
  var paused = false;
  var updating = false;
  var buildCounter = 0;

  // Baseline tracking for AI-revision diff highlights and panel enter animations.
  var prevBoardId = null;
  var prevMode = null;
  var prevRevisionId = null;
  var prevState = null;
  var prevPanelIds = {};
  var changedPaths = null; // null when no highlight should play on this render

  // Dock metrics coalescing state.
  var dockMetricsScheduled = false;
  var lastDockMetricsSig = null;
  var trayReadySentForKey = null;

  // Pluggable extension module registry.
  var registeredModules = Object.create(null);     // moduleId -> spec
  var moduleTypes = Object.create(null);           // componentType -> { moduleId, def }
  var extraInteractiveSelectors = [];
  var extraDockContentSelectors = [];
  var globalPauseHooks = [];
  var stageRenderHooks = [];
  var stageDisposers = Object.create(null); // moduleId -> cleanup fn
  var mountedModInstances = typeof WeakMap === "function" ? new WeakMap() : null;
  var activeModNodes = new Set();

  // Shared scoped utility classes injected into sandboxed free/dock/tray iframes.
  var IFRAME_KIT_CSS =
    ".rk-num{font-variant-numeric:tabular-nums;font-feature-settings:'tnum' 1}" +
    ".rk-muted{color:var(--rk-muted)}" +
    ".rk-col{display:flex;flex-direction:column;gap:var(--gap,8px)}" +
    ".rk-row{display:flex;flex-direction:row;align-items:center;gap:var(--gap,8px);flex-wrap:wrap}" +
    ".rk-row>*{min-width:0}" +
    ".rk-grid{display:grid;grid-template-columns:repeat(var(--cols,2),minmax(0,1fr));gap:var(--gap,8px)}" +
    ".rk-scroll-x{display:flex;flex-wrap:nowrap;align-items:center;gap:6px;overflow-x:auto;scrollbar-width:none;max-width:100%}" +
    ".rk-scroll-x::-webkit-scrollbar{display:none}" +
    ".rk-card{background:var(--rk-surface-2);border:1px solid color-mix(in srgb,var(--rk-fg) 8%,transparent);border-radius:var(--rk-card-radius,calc(var(--rk-radius,14px) - 3px));padding:10px 12px}" +
    ".rk-pill,.rk-tag{display:inline-flex;align-items:center;gap:5px;border-radius:var(--rk-chip-radius,999px);padding:2px 9px;font-size:11.5px;background:var(--rk-surface-2);border:1px solid color-mix(in srgb,var(--rk-fg) 8%,transparent);color:var(--rk-fg);white-space:nowrap}" +
    ".rk-bar-track{height:6px;border-radius:999px;background:var(--rk-surface-highest,var(--rk-surface-2));overflow:hidden}" +
    ".rk-bar-fill{height:100%;border-radius:999px;background:var(--rk-accent);transition:width .3s ease}" +
    ".rk-kv{display:grid;grid-template-columns:auto 1fr;gap:4px 10px;font-size:12.5px}" +
    ".rk-kv .k{color:var(--rk-muted)}" +
    ".rk-btn{border:none;border-radius:var(--rk-btn-radius,10px);padding:6px 12px;font-size:12px;font-weight:600;background:var(--rk-accent);color:var(--rk-on-accent,#fff);cursor:pointer}" +
    ".rk-btn.ghost{background:color-mix(in srgb,var(--rk-accent) 10%,transparent);color:var(--rk-accent);border:1px solid color-mix(in srgb,var(--rk-accent) 36%,transparent)}" +
    ".rk-divider{height:1px;background:color-mix(in srgb,var(--rk-fg) 8%,transparent);margin:2px 0}" +
    ".rk-stat{display:flex;flex-direction:column;gap:2px}" +
    ".rk-stat .k{font-size:11px;color:var(--rk-muted)}" +
    ".rk-stat .v{font-size:15px;font-weight:700;font-variant-numeric:tabular-nums}" +
    ".rk-reset p,.rk-reset h1,.rk-reset h2,.rk-reset h3,.rk-reset h4,.rk-reset ul,.rk-reset ol,.rk-reset figure{margin:0}";

  // ---------- host bridge ----------
  function post(msg) {
    if (!token || !window.RkBoardHost) return false;
    try { return window.RkBoardHost.post(token, JSON.stringify(msg)) !== false; } catch (e) { return false; }
  }

  function hasOwn(obj, key) {
    return !!(obj && typeof obj === "object" && !RESERVED_KEYS[key] && Object.prototype.hasOwnProperty.call(obj, key));
  }

  // ---------- helpers ----------
  function get(obj, path) {
    if (obj == null || path == null || path === "") return undefined;
    var parts = String(path).split(".");
    var cur = obj;
    for (var i = 0; i < parts.length; i++) {
      if (cur == null || typeof cur !== "object") return undefined;
      var key = parts[i];
      if (RESERVED_KEYS[key]) return undefined;
      if (Array.isArray(cur)) {
        if (!/^\d+$/.test(key)) return undefined;
        cur = cur[Number(key)];
        continue;
      }
      if (hasOwn(cur, key)) {
        cur = cur[key];
        continue;
      }
      // Longest-prefix key match for keys containing dots (e.g. _entities["actor.1"])
      var matched = false;
      for (var end = parts.length; end > i + 1; end--) {
        var joined = parts.slice(i, end).join(".");
        if (hasOwn(cur, joined)) {
          cur = cur[joined];
          i = end - 1;
          matched = true;
          break;
        }
      }
      if (!matched) return undefined;
    }
    return cur;
  }

  function scope(ctx, path) {
    if (path == null || path === "") return undefined;
    var s = String(path);
    var head = s.split(".")[0];
    if (head === "item" || head === "index") return get(ctx, s);
    return get(ctx.state, s);
  }

  function resolveStatePath(ctx, path) {
    if (!path) return null;
    var s = String(path);
    if (s === "item" || s.indexOf("item.") === 0) {
      if (!ctx.itemBasePath) return null;
      return s === "item" ? ctx.itemBasePath : ctx.itemBasePath + s.slice(4);
    }
    if (s === "index") return null;
    return s;
  }

  function isPathChanged(ctx, path) {
    if (!changedPaths || !path) return false;
    var resolved = resolveStatePath(ctx, path);
    return !!(resolved && changedPaths[resolved]);
  }

  /** Matches `{{path}}` including colon-namespaced entity ids (`_entities.actor:primary.name`). */
  function hasChangedTemplate(text, ctx) {
    if (!changedPaths || text == null) return false;
    var hit = false;
    String(text).replace(/\{\{\s*([\w.$:-]+)\s*\}\}/g, function (_, p) {
      if (isPathChanged(ctx, p)) hit = true;
      return "";
    });
    return hit;
  }

  function collectChangedPaths(oldVal, newVal, prefix, out) {
    if (oldVal === newVal) return;
    if (oldVal == null || newVal == null || typeof oldVal !== "object" || typeof newVal !== "object") {
      if (prefix) out[prefix] = true;
      return;
    }
    if (Array.isArray(oldVal) !== Array.isArray(newVal)) {
      if (prefix) out[prefix] = true;
      return;
    }
    if (Array.isArray(newVal)) {
      if (prefix && oldVal.length !== newVal.length) out[prefix] = true;
      var maxLen = Math.max(oldVal.length, newVal.length);
      for (var i = 0; i < maxLen; i++) {
        collectChangedPaths(oldVal[i], newVal[i], prefix ? prefix + "." + i : String(i), out);
      }
      return;
    }
    var keys = {};
    Object.keys(oldVal).forEach(function (k) { keys[k] = true; });
    Object.keys(newVal).forEach(function (k) { keys[k] = true; });
    Object.keys(keys).forEach(function (k) {
      collectChangedPaths(oldVal[k], newVal[k], prefix ? prefix + "." + k : k, out);
    });
  }

  /** "{{hp}} / {{_entities.actor:primary.name}}" -> values from state (or the current list item). */
  function interp(text, ctx) {
    if (text == null) return "";
    return String(text).replace(/\{\{\s*([\w.$:-]+)\s*\}\}/g, function (_, p) {
      var v = scope(ctx, p);
      if (v == null) return "";
      return typeof v === "object" ? JSON.stringify(v) : String(v);
    });
  }

  function valueOf(node, ctx, key, bindKey) {
    if (node[bindKey || "bind"] != null) return scope(ctx, node[bindKey || "bind"]);
    var v = node[key || "value"];
    return typeof v === "string" ? interp(v, ctx) : v;
  }

  function textWithFallback(node, ctx, textKey, bindKey) {
    var v = valueOf(node, ctx, textKey || "text", bindKey || "bind");
    var s = v == null ? "" : (typeof v === "object" ? JSON.stringify(v) : String(v));
    if (!s.trim() && node.fallback != null) {
      s = interp(node.fallback, ctx);
    }
    return s;
  }

  function num(v, fallback) {
    var n = Number(v);
    return isFinite(n) ? n : fallback;
  }

  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = text;
    return e;
  }

  function svgEl(tag, attrs) {
    var ns = "http://www.w3.org/2000/svg";
    var e = document.createElementNS(ns, tag);
    if (attrs && typeof attrs === "object") {
      Object.keys(attrs).forEach(function (k) {
        if (attrs[k] != null) e.setAttribute(k, String(attrs[k]));
      });
    }
    return e;
  }

  function svgIcon(paths, filled) {
    var ns = "http://www.w3.org/2000/svg";
    var s = document.createElementNS(ns, "svg");
    s.setAttribute("viewBox", "0 0 24 24");
    s.setAttribute("fill", filled ? "currentColor" : "none");
    s.setAttribute("stroke", "currentColor");
    s.setAttribute("stroke-width", "1.8");
    s.setAttribute("stroke-linecap", "round");
    s.setAttribute("stroke-linejoin", "round");
    paths.forEach(function (d) {
      var p = document.createElementNS(ns, "path");
      p.setAttribute("d", d);
      s.appendChild(p);
    });
    return s;
  }

  function safeCss(v, key) {
    if (v == null) return null;
    var s = String(v).trim();
    if (key === "--rk-surface-pattern" && !(current && current.offline) &&
        /^url\(\s*(["']?)https?:\/\/[^\s"'()<>\\{};]+\1\s*\)$/i.test(s)) return s;
    if (!s || s.length > 512) return null;
    if (!/^[#A-Za-z0-9_\s.,%()+-]+$/.test(s)) return null;
    var norm = s.toLowerCase().replace(/\s+/g, "");
    if (norm.indexOf("url(") >= 0 || norm.indexOf("expression(") >= 0 ||
        norm.indexOf("image-set(") >= 0 || norm.indexOf("cross-fade(") >= 0 ||
        norm.indexOf("backdrop-filter") >= 0) return null;
    return s;
  }

  function assetUrl(name) {
    var key = String(name == null ? "" : name);
    if (current && current.inlineAssets && hasOwn(current.inlineAssets, key)) {
      return current.inlineAssets[key];
    }
    if (current && current.offline) return "";
    if (current && typeof current.assetBase === "string" && current.assetBase) {
      var q = typeof current.assetQuery === "string" ? current.assetQuery : "";
      return current.assetBase + encodeURIComponent(key) + q;
    }
    return ASSET_BASE + encodeURIComponent((current && current.boardId) || "") + "/" + encodeURIComponent(key);
  }

  /** Image sources are rendered as images, never inserted as markup. */
  function imageSrc(src, svg) {
    if (svg) return "data:image/svg+xml;charset=utf-8," + encodeURIComponent(svg);
    if (!src) return null;
    var s = String(src).trim();
    if (s.indexOf("asset:") === 0) return assetUrl(s.slice(6)) || null;
    if (/^data:image\//i.test(s)) return s;
    if (!(current && current.offline) && /^https?:\/\//i.test(s)) return s;
    return null;
  }

  function renderIconSvg(iconRef, opts) {
    if (!iconRef || !window.rkBoardIcons) return null;
    return window.rkBoardIcons.renderSvg(String(iconRef), opts);
  }

  function getEntity(entityId, stateObj) {
    if (!entityId) return null;
    var st = stateObj || (current && current.state) || {};
    var ents = st._entities;
    if (!ents || typeof ents !== "object") return null;
    var key = String(entityId);
    return hasOwn(ents, key) ? ents[key] : null;
  }

  function deepClone(val) {
    if (val == null || typeof val !== "object") return val;
    try { return JSON.parse(JSON.stringify(val)); } catch (e) { return val; }
  }

  /**
   * Builds an RFC 7386 `state.merge` patch that safely updates [dottedPath] to [nextValue].
   * When [dottedPath] crosses any Array (e.g. `goals.0.steps.1.done`), clones the highest ancestor array,
   * updates the nested element inside the clone, and emits the patch at the parent object key holding
   * that array so `StateMerge` never turns an Array into a JsonObject (P0-2).
   */
  function buildStatePatchForPath(state, dottedPath, nextValue) {
    if (!dottedPath || typeof dottedPath !== "string") return null;
    var root = state && typeof state === "object" ? state : {};
    var parts = dottedPath.split(".");
    var steps = []; // resolved keys (may combine dotted keys like _entities["actor.1"])
    var cur = root;
    var firstArrayIdx = -1;

    for (var i = 0; i < parts.length; i++) {
      var seg = parts[i];
      if (RESERVED_KEYS[seg]) return null;
      if (Array.isArray(cur)) {
        if (!/^\d+$/.test(seg)) return null;
        if (firstArrayIdx < 0) firstArrayIdx = steps.length - 1;
        var idx = Number(seg);
        steps.push(idx);
        cur = cur[idx];
      } else if (cur && typeof cur === "object") {
        if (hasOwn(cur, seg)) {
          steps.push(seg);
          cur = cur[seg];
        } else {
          var matched = false;
          for (var end = parts.length; end > i + 1; end--) {
            var joined = parts.slice(i, end).join(".");
            if (hasOwn(cur, joined)) {
              steps.push(joined);
              cur = cur[joined];
              i = end - 1;
              matched = true;
              break;
            }
          }
          if (!matched) {
            steps.push(seg);
            cur = undefined;
          }
        }
      } else {
        steps.push(seg);
        cur = undefined;
      }
    }
    if (!steps.length || typeof steps[0] !== "string") return null;

    if (firstArrayIdx >= 0) {
      // Clone the array held at steps[0..firstArrayIdx] and mutate inside the clone
      var arrHolder = root;
      for (var k = 0; k < firstArrayIdx; k++) {
        arrHolder = arrHolder[steps[k]];
      }
      var arrKey = steps[firstArrayIdx];
      var clonedArr = deepClone(arrHolder[arrKey]);
      if (!Array.isArray(clonedArr)) return null;
      var target = clonedArr;
      for (var j = firstArrayIdx + 1; j < steps.length - 1; j++) {
        var stepKey = steps[j];
        if (target[stepKey] == null || typeof target[stepKey] !== "object") {
          target[stepKey] = typeof steps[j + 1] === "number" ? [] : {};
        }
        target = target[stepKey];
      }
      target[steps[steps.length - 1]] = nextValue;
      // Wrap clonedArr into object path steps[0..firstArrayIdx]
      var patch = {};
      var cursor = patch;
      for (var p = 0; p < firstArrayIdx; p++) {
        cursor[steps[p]] = {};
        cursor = cursor[steps[p]];
      }
      cursor[arrKey] = clonedArr;
      return patch;
    }

    // Pure object path
    var out = {};
    var node = out;
    for (var m = 0; m < steps.length - 1; m++) {
      node[steps[m]] = {};
      node = node[steps[m]];
    }
    node[steps[steps.length - 1]] = nextValue;
    return out;
  }

  function applySafeSetStatePatch(rawPatch, ctx) {
    if (!rawPatch || typeof rawPatch !== "object" || Array.isArray(rawPatch)) return;
    if (typeof rawPatch.$toggle === "string") {
      var targetPath = resolveStatePath(ctx, interp(rawPatch.$toggle, ctx));
      if (!targetPath) return;
      var curVal = get((current && current.state) || {}, targetPath);
      var patch = buildStatePatchForPath((current && current.state) || {}, targetPath, !curVal);
      if (patch) post({ type: "setState", patch: patch });
      return;
    }
    post({ type: "setState", patch: rawPatch });
  }

  function focusEntityInMap(entityId) {
    if (!entityId) return false;
    var maps = document.querySelectorAll(".rk-map[data-panel-id]");
    for (var i = 0; i < maps.length; i++) {
      var mEl = maps[i];
      if (mEl._focusEntity && mEl._focusEntity(String(entityId))) {
        // _focusEntity re-renders the panel, so scroll the fresh map rather than the detached one.
        var fresh = document.querySelector('.rk-map[data-panel-id="' + CSS.escape(mEl.dataset.panelId) + '"]') || mEl;
        fresh.scrollIntoView({ behavior: "smooth", block: "center" });
        return true;
      }
    }
    return false;
  }

  function act(node, ctx) {
    if (!node || typeof node !== "object" || (ctx && ctx.interaction != null && ctx.interaction !== interaction)) return;
    if (node.fill != null) post({ type: "fill", text: interp(node.fill, ctx) });
    if (node.send != null) post({ type: "send", text: interp(node.send, ctx) });
    if (node.report != null) post({ type: "report", text: interp(node.report, ctx) });
    if (node.copy != null) post({ type: "copy", text: interp(node.copy, ctx) });
    if (node.openLink != null) post({ type: "openLink", url: interp(node.openLink, ctx) });
    if (node.setState && typeof node.setState === "object") applySafeSetStatePatch(node.setState, ctx);
    if (node.openEntity != null) {
      var eid = interp(node.openEntity, ctx).trim();
      if (eid) { post({ type: "openEntity", entityId: eid, fromPanelId: ctx && ctx.panelId ? String(ctx.panelId) : undefined }); return; }
    }
    if (node.locateEntity != null) {
      var lid = interp(node.locateEntity, ctx).trim();
      if (lid) {
        if (!focusEntityInMap(lid)) post({ type: "locateEntity", entityId: lid });
        return;
      }
    }
    if (node.openLightbox && typeof node.openLightbox === "object") {
      var lb = node.openLightbox;
      var lbSrc = interp(lb.src, ctx).trim();
      if (lbSrc) {
        post({
          type: "openLightbox",
          src: lbSrc,
          caption: lb.caption != null ? interp(lb.caption, ctx) : "",
          meta: lb.meta != null ? interp(lb.meta, ctx) : "",
          entityId: lb.entityId != null ? interp(lb.entityId, ctx) : ""
        });
        return;
      }
    }
    if (node.requestMediaGen && typeof node.requestMediaGen === "object") {
      var rg = node.requestMediaGen;
      post({
        type: "requestMediaGen",
        slotId: interp(rg.slotId || "", ctx),
        aspect: interp(rg.aspect || "16:9", ctx),
        prompt: interp(rg.prompt || "", ctx) || interp(rg.fallbackPrompt || "", ctx),
        styleHint: interp(rg.styleHint || "", ctx),
        targetStatePath: interp(rg.targetStatePath || "", ctx),
        entityId: interp(rg.entityId || "", ctx)
      });
      return;
    }
    if (node.nav === "openTray" || node.nav === "closeTray" || node.nav === "openFocus") {
      post({ type: node.nav });
    }
  }

  function hasAction(node) {
    return !!(node && typeof node === "object" && (
      node.fill != null || node.send != null || node.report != null || node.setState ||
      node.copy != null || node.openLink != null || node.nav != null ||
      node.openEntity != null || node.locateEntity != null ||
      node.openLightbox != null || node.requestMediaGen != null
    ));
  }

  function nextBarColor(ctx, explicit) {
    var c = safeCss(explicit);
    if (c) return c;
    var idx = ctx.barCounter || 0;
    ctx.barCounter = idx + 1;
    return BAR_PALETTE[idx % BAR_PALETTE.length];
  }

  function thresholdColor(val, max, thresholds, fallback) {
    var ratio = max > 0 ? val / max : 0;
    var warnAt = thresholds && isFinite(Number(thresholds.warn)) ? Number(thresholds.warn) : 0.5;
    var dangerAt = thresholds && isFinite(Number(thresholds.danger)) ? Number(thresholds.danger) : 0.8;
    if (ratio >= dangerAt) return "var(--rk-danger)";
    if (ratio >= warnAt) return "var(--rk-warn)";
    return fallback || "var(--rk-ok)";
  }

  function normalizeKind(kind) {
    if (!kind) return "";
    var s = String(kind).trim().toLowerCase();
    return KIND_ALIASES[s] || s;
  }

  function applyCommonLayout(elNode, n) {
    if (n.grow) elNode.classList.add("rk-grow");
    if (n.minWidth && num(n.minWidth, 0) > 0) elNode.style.minWidth = num(n.minWidth, 0) + "px";
    if (n.maxWidth && num(n.maxWidth, 0) > 0) elNode.style.maxWidth = num(n.maxWidth, 0) + "px";
  }

  // ---------- BoardModuleRegistry ----------
  function makeModuleApi(panelId, path, extractingDock) {
    var created = interaction;
    return Object.freeze({
      el: el,
      svgEl: svgEl,
      safeCss: safeCss,
      interp: interp,
      scope: scope,
      valueOf: valueOf,
      num: num,
      thresholdColor: thresholdColor,
      resolveStatePath: resolveStatePath,
      isPathChanged: isPathChanged,
      hasChangedTemplate: hasChangedTemplate,
      uiGet: function (subKey, fallback) {
        var k = panelId + "/" + path + "/" + String(subKey);
        return hasOwn(ui, k) ? ui[k] : fallback;
      },
      uiSet: function (subKey, val, rerender) {
        ui[panelId + "/" + path + "/" + String(subKey)] = val;
        if (rerender !== false) rerenderPanel(panelId);
      },
      localGet: function (key, fallback) {
        var locals = (current && current.local && current.local[panelId]) || {};
        return hasOwn(locals, key) ? locals[key] : fallback;
      },
      localSet: function (key, val) {
        if (created !== interaction) return false;
        var k = String(key);
        if (current) {
          if (!current.local || typeof current.local !== "object") current.local = {};
          if (!current.local[panelId] || typeof current.local[panelId] !== "object") current.local[panelId] = {};
          if (val === null || val === undefined) delete current.local[panelId][k];
          else current.local[panelId][k] = deepClone(val);
        }
        post({ type: "local", panelId: panelId, key: k, value: val });
      },
      renderNode: function (childNode, childCtx, subPath) {
        return renderNode(childNode, childCtx, path + "." + String(subPath || "0"));
      },
      renderIcon: function (iconRef, opts) { return renderIconSvg(iconRef, opts); },
      imageSrc: imageSrc,
      openLightbox: function (opts) {
        if (created !== interaction) return false;
        if (!opts || typeof opts !== "object") return;
        var rawSrc = opts.src != null ? String(opts.src).trim() : "";
        if (!rawSrc) return;
        // Preserve raw asset:<name> or supported raster data:image/* for native dialog decoder (Phase 4A P1-8)
        var validNative = rawSrc.indexOf("asset:") === 0 || /^data:image\/(png|jpeg|jpg|webp|gif);base64,/i.test(rawSrc);
        if (!validNative) return;
        post({
          type: "openLightbox",
          src: rawSrc,
          caption: opts.caption != null ? String(opts.caption) : "",
          meta: opts.meta != null ? String(opts.meta) : "",
          entityId: opts.entityId != null ? String(opts.entityId) : ""
        });
      },
      fillText: function (text) {
        var t = text != null ? String(text) : "";
        if (created === interaction && t.trim()) post({ type: "fill", text: t });
      },
      setStatePath: function (statePath, val) {
        if (created !== interaction) return false;
        var targetPath = statePath ? String(statePath).trim() : "";
        if (!targetPath) return false;
        var patch = buildStatePatchForPath((current && current.state) || {}, targetPath, val);
        if (!patch) return false;
        post({ type: "setState", patch: patch });
        return true;
      },
      patchItem: function (arrayPath, rowId, field, val) {
        if (created !== interaction) return false;
        if (!arrayPath || !rowId || !field) return false;
        post({ type: "patchItem", arrayPath: String(arrayPath), rowId: String(rowId), field: String(field), value: val });
        return true;
      },
      advanceTurn: function (opts) {
        if (created !== interaction) return false;
        if (!opts || !opts.entriesPath || !opts.activePath) return false;
        post({
          type: "advanceTurn",
          entriesPath: String(opts.entriesPath),
          activePath: String(opts.activePath),
          roundPath: opts.roundPath ? String(opts.roundPath) : null,
          delta: opts.delta === -1 ? -1 : 1
        });
        return true;
      },
      act: function (node, ctx) { if (created === interaction) act(node, ctx); },
      hasAction: hasAction,
      commitOps: function (ops) {
        if (created !== interaction) return false;
        if (Array.isArray(ops)) post({ type: "commitOps", ops: ops, panelId: panelId });
      },
      mapEditSave: function (req) {
        return !!req && typeof req === "object" && post(Object.assign({}, req, { type: "mapEditSave" }));
      },
      exportMap: function (req) {
        if (req && typeof req === "object") post(Object.assign({}, req, { type: "exportMap", panelId: panelId }));
      },
      mapEditorState: function (editing, dirty, sessionId, requestId, opening) {
        if (opening && created !== interaction) return false;
        if (!token || !window.RkBoardHost) return;
        return post({ type: "mapEditorState", editing: !!editing, dirty: !!dirty, panelId: panelId,
          editorSessionId: sessionId, requestId: requestId, opening: !!opening });
      },
      requestEditInFocus: function (target) {
        if (created !== interaction) return false;
        if (target && typeof target === "object") {
          post({
            type: "openFocusEdit",
            panelId: String(target.panelId || panelId),
            nodePath: String(target.nodePath || path),
            layerId: String(target.layerId || "")
          });
        }
      },
      requestEnableGm: function () {
        if (created !== interaction) return false;
        post({ type: "enableGm", panelId: panelId });
      },
      openMapTarget: function (targetPanelId, layerId, returnCrumb) {
        if (created !== interaction) return false;
        return openMapTarget(targetPanelId, layerId, returnCrumb);
      },
      listEntities: function () {
        var ents = (current && current.state && current.state._entities) || {};
        return Object.keys(ents).map(function (k) {
          var e = ents[k];
          return e && typeof e === "object"
            ? { id: k, name: e.name != null ? String(e.name) : k, kind: e.kind != null ? String(e.kind) : "", icon: e.icon != null ? String(e.icon) : "" }
            : null;
        }).filter(Boolean);
      },
      getBoardId: function () { return (current && current.boardId) || ""; },
      getRevisionId: function () { return (current && current.revisionId) || null; },
      openEntityCard: function (entityId) {
        if (created !== interaction) return false;
        if (entityId) post({ type: "openEntity", entityId: String(entityId), fromPanelId: panelId });
      },
      focusMapEntity: function (entityId) {
        if (created !== interaction) return false;
        if (!entityId) return;
        if (!focusEntityInMap(entityId)) post({ type: "locateEntity", entityId: String(entityId) });
      },
      emit: function (eventName, payload) {
        if (created !== interaction) return false;
        activeModNodes.forEach(function (node) {
          var inst = mountedModInstances && mountedModInstances.get(node);
          if (inst && inst.def && typeof inst.def.onEvent === "function" && document.body.contains(node)) {
            try { inst.def.onEvent(String(eventName), payload, node, inst.api); } catch (err) {
              post({ type: "panelError", panelId: inst.panelId, message: String(err && err.message || err).slice(0, 300) });
            }
          }
        });
      },
      getMode: function () { return (current && current.mode) || "focus"; },
      isPreview: function () { return !!(current && current.preview); },
      isPaused: function () { return paused; },
      isRevealHidden: function () { return !!(current && current.revealHidden); },
      isAmbientEnabled: function () { return !!(current && current.ambientEnabled !== false); },
      isExtractingDock: function () { return !!extractingDock; },
      getDiceRolls: function () { return deepClone((current && Array.isArray(current.dice) && current.dice) || []); },
      listRelations: function () { return deepClone((current && current.state && Array.isArray(current.state._relations) && current.state._relations) || []); },
      label: label,
      getEntity: function (entityId) { return deepClone(getEntity(entityId)); }
    });
  }

  function unmountSubtree(rootEl) {
    if (!rootEl) return;
    if (rootEl.querySelectorAll) {
      Array.prototype.forEach.call(rootEl.querySelectorAll(".rk-map2-vp"), function (vp) {
        if (typeof vp._cleanupGestures === "function") {
          try { vp._cleanupGestures(); } catch (e) { /* isolate */ }
        }
      });
    }
    if (!mountedModInstances) return;
    function visit(node) {
      if (mountedModInstances.has(node)) {
        var inst = mountedModInstances.get(node);
        mountedModInstances.delete(node);
        activeModNodes.delete(node);
        if (inst && inst.def && typeof inst.def.onUnmount === "function") {
          try { inst.def.onUnmount(node); } catch (e) { /* isolate */ }
        }
      }
    }
    visit(rootEl);
    if (rootEl.querySelectorAll) {
      Array.prototype.forEach.call(rootEl.querySelectorAll("[data-rk-mod-type]"), visit);
    }
  }

  function registerModule(spec) {
    if (!spec || typeof spec !== "object") return false;
    if (typeof spec.id !== "string" || !/^[a-z][a-z0-9_-]{1,31}$/.test(spec.id)) return false;
    if (spec.apiVersion !== 1) return false;
    registeredModules[spec.id] = spec;
    if (spec.types && typeof spec.types === "object") {
      Object.keys(spec.types).forEach(function (typeName) {
        var def = spec.types[typeName];
        if (!def || typeof def.render !== "function") return;
        if (hasOwn(COMPONENTS, typeName) && !def.allowOverrideBuiltin) return;
        moduleTypes[typeName] = { moduleId: spec.id, def: def };
      });
    }
    if (Array.isArray(spec.interactiveSelectors)) {
      spec.interactiveSelectors.forEach(function (sel) {
        if (typeof sel === "string" && sel.trim() && extraInteractiveSelectors.indexOf(sel.trim()) < 0) {
          extraInteractiveSelectors.push(sel.trim());
        }
      });
    }
    if (Array.isArray(spec.dockContentSelectors)) {
      spec.dockContentSelectors.forEach(function (sel) {
        if (typeof sel === "string" && sel.trim() && extraDockContentSelectors.indexOf(sel.trim()) < 0) {
          extraDockContentSelectors.push(sel.trim());
        }
      });
    }
    if (typeof spec.onGlobalPause === "function") {
      globalPauseHooks.push(spec.onGlobalPause);
    }
    if (typeof spec.onStageRender === "function") {
      stageRenderHooks.push({ id: spec.id, fn: spec.onStageRender });
    }
    return true;
  }

  window.rkBoardModules = Object.freeze({
    register: registerModule,
    hasType: function (t) { return hasOwn(moduleTypes, t) || hasOwn(COMPONENTS, t); }
  });

  // ---------- entities & relations source resolution ----------
  function resolveEntityItems(node, ctx) {
    var ents = (ctx.state && ctx.state._entities) || {};
    var list = [];
    var ids = null;
    if (node.idsBind != null) {
      var bound = scope(ctx, node.idsBind);
      if (Array.isArray(bound)) ids = bound;
    } else if (Array.isArray(node.ids)) {
      ids = node.ids;
    }
    if (ids) {
      ids.forEach(function (id) {
        var e = getEntity(id, ctx.state);
        if (e) list.push(Object.assign({ id: String(id) }, e));
      });
    } else {
      Object.keys(ents).forEach(function (k) {
        var e = ents[k];
        if (e && typeof e === "object") list.push(Object.assign({ id: k }, e));
      });
    }
    return applyFilter(list, node.filter, true);
  }

  function resolveRelationItems(node, ctx) {
    var rels = (ctx.state && Array.isArray(ctx.state._relations)) ? ctx.state._relations : [];
    var ents = (ctx.state && ctx.state._entities) || {};
    var out = [];
    rels.forEach(function (r) {
      if (!r || typeof r !== "object") return;
      var fromEnt = getEntity(r.from, ctx.state);
      var toEnt = getEntity(r.to, ctx.state);
      if (!fromEnt || !toEnt) return;
      var enriched = Object.assign({}, r, {
        _from: Object.assign({ id: String(r.from) }, fromEnt),
        _to: Object.assign({ id: String(r.to) }, toEnt),
        _arrow: r.bidirectional ? "↔" : "→"
      });
      out.push(enriched);
    });
    return applyFilter(out, node.filter, false);
  }

  function applyFilter(list, filter, isEntity) {
    if (!filter || typeof filter !== "object") return list;
    return list.filter(function (item) {
      if (!item || typeof item !== "object") return false;
      if (filter.kind && filter.kind !== "all") {
        var wantKind = normalizeKind(filter.kind);
        var itemKind = normalizeKind(item.kind);
        if (itemKind !== wantKind) return false;
      }
      if (filter.category && item.category !== filter.category) return false;
      if (filter.status && item.status !== filter.status) return false;
      if (filter.statusNot && item.status === filter.statusNot) return false;
      if (filter.involvesEntityId) {
        var eid = String(filter.involvesEntityId);
        if (item.from !== eid && item.to !== eid) return false;
      }
      return true;
    });
  }

  function listOf(node, ctx) {
    if (node.source === "entities") return resolveEntityItems(node, ctx);
    if (node.source === "relations") return resolveRelationItems(node, ctx);
    var v = node.bind != null ? scope(ctx, node.bind) : node.items;
    var arr = Array.isArray(v) ? v.slice() : [];
    if (node.filter) arr = applyFilter(arr, node.filter, false);
    if (node.reverse) arr.reverse();
    if (node.limit != null && num(node.limit, 0) >= 0) arr = arr.slice(0, num(node.limit, arr.length));
    return arr;
  }

  // ---------- component panels ----------
  function renderNode(node, ctx, path) {
    if (node == null) return null;
    if (typeof node === "string") return el("div", "rk-text", interp(node, ctx));
    if (Array.isArray(node)) return renderChildren({ type: "column", children: node }, ctx, path);
    if (node["if"] != null) {
      var cond = node["if"];
      var truthy = typeof cond === "boolean" ? cond : scope(ctx, cond);
      if (!truthy) return null;
    }
    if (node.unless != null) {
      var ucond = node.unless;
      var ut = typeof ucond === "boolean" ? ucond : scope(ctx, ucond);
      if (ut) return null;
    }
    var typeName = node.type || "column";
    // Check registered extension module first (overrides allowed only when allowOverrideBuiltin=true)
    if (hasOwn(moduleTypes, typeName)) {
      var modEntry = moduleTypes[typeName];
      var api = makeModuleApi(ctx.panelId, path, !!ctx.extractingDock);
      try {
        var modOut = modEntry.def.render(node, ctx, path, api);
        if (modOut) {
          modOut.setAttribute("data-rk-mod-type", typeName);
          if (typeof modEntry.def.extractDock === "function") {
            modOut._dockExtractor = function () { return modEntry.def.extractDock(node, ctx, modOut, api); };
          }
          if (typeof modEntry.def.diffPaths === "function") {
            var paths = modEntry.def.diffPaths(node, ctx, api);
            if (Array.isArray(paths) && paths.some(function (dp) { return isPathChanged(ctx, dp); })) {
              modOut.classList.add("rk-changed");
            }
          }
          if (mountedModInstances && (typeof modEntry.def.onPause === "function" || typeof modEntry.def.onUnmount === "function" || typeof modEntry.def.onEvent === "function")) {
            mountedModInstances.set(modOut, { def: modEntry.def, api: api, panelId: ctx.panelId });
            activeModNodes.add(modOut);
          }
          applyCommonLayout(modOut, node);
        }
        return modOut;
      } catch (err) {
        var msg = String(err && err.message || err).slice(0, 300);
        post({ type: "panelError", panelId: ctx.panelId, message: typeName + ": " + msg });
        return el("div", "rk-panel-error", typeName + ": " + msg);
      }
    }

    var fn = COMPONENTS[typeName];
    if (!fn) return el("div", "rk-text muted small", "[" + typeName + "]");
    var out = fn(node, ctx, path);
    if (out) {
      applyCommonLayout(out, node);
      if (node.color && safeCss(node.color) && typeName === "text") out.style.color = safeCss(node.color);
    }
    return out;
  }

  function renderChildren(node, ctx, path, cls) {
    var box = el("div", cls || "rk-col");
    if (node.gap != null) box.style.setProperty("--gap", num(node.gap, 8) + "px");
    if (node.scroll === "x") box.classList.add("rk-scroll-x");
    if (node.wrap === false) box.classList.add("nowrap");
    if (node.align === "start") box.style.alignItems = "flex-start";
    else if (node.align === "end") box.style.alignItems = "flex-end";
    else if (node.align === "stretch") box.style.alignItems = "stretch";
    else if (node.align === "center") box.style.alignItems = "center";
    if (node.justify === "between") box.style.justifyContent = "space-between";
    else if (node.justify === "end") box.style.justifyContent = "flex-end";
    else if (node.justify === "center") box.style.justifyContent = "center";
    else if (node.justify === "around") box.style.justifyContent = "space-around";
    (node.children || []).forEach(function (child, i) {
      var c = renderNode(child, ctx, path + "." + i);
      if (c) box.appendChild(c);
    });
    return box;
  }

  function buildResponsiveGridClass(columns) {
    if (columns && typeof columns === "object") return "rk-grid-resp";
    return "rk-grid";
  }

  function applyGridColumns(elNode, columns) {
    if (columns && typeof columns === "object") {
      elNode.style.setProperty("--cols-narrow", Math.max(1, Math.min(8, num(columns.narrow, 1))));
      elNode.style.setProperty("--cols-wide", Math.max(1, Math.min(8, num(columns.wide, 2))));
    } else {
      elNode.style.setProperty("--cols", Math.max(1, Math.min(8, num(columns, 2))));
    }
  }

  var COMPONENTS = {
    column: function (n, ctx, p) { return renderChildren(n, ctx, p, "rk-col"); },
    row: function (n, ctx, p) { return renderChildren(n, ctx, p, "rk-row"); },
    grid: function (n, ctx, p) {
      var g = renderChildren(n, ctx, p, buildResponsiveGridClass(n.columns));
      applyGridColumns(g, n.columns);
      return g;
    },
    card: function (n, ctx, p) {
      var action = n.action || (hasAction(n) ? n : null);
      var clickable = hasAction(action);
      var variant = typeof n.variant === "string" && /^(note|quote|record|redacted)$/.test(n.variant) ? " variant-" + n.variant : "";
      var c = el("div", "rk-card" + (n.compact ? " compact" : "") + (clickable ? " clickable rk-interactive" : "") + variant);
      if (clickable) {
        c.setAttribute("role", "button");
        c.addEventListener("click", function (ev) { ev.stopPropagation(); act(action, ctx); });
      }
      if (n.title) c.appendChild(el("div", "rk-card-title", interp(n.title, ctx)));
      c.appendChild(renderChildren(n, ctx, p));
      return c;
    },
    list: function (n, ctx, p) {
      var items = listOf(n, ctx);
      if (n.source === "entities" || n.source === "relations") {
        if (n.reverse) items.reverse();
        if (n.limit != null && num(n.limit, 0) >= 0) items = items.slice(0, num(n.limit, items.length));
      }
      if (!items.length && n.emptyText) {
        return el("div", "rk-empty-inline", interp(n.emptyText, ctx));
      }
      var cls = n.timelineStyle ? "rk-timeline"
        : n.scroll === "x" ? "rk-scroll-x"
        : n.layout === "grid" ? buildResponsiveGridClass(n.columns)
        : (n.direction === "row" || n.layout === "row") ? "rk-row"
        : "rk-col";
      var box = el("div", cls);
      if (n.gap != null) box.style.setProperty("--gap", num(n.gap, 8) + "px");
      if (n.layout === "grid") applyGridColumns(box, n.columns);
      var baseBind = n.bind != null ? resolveStatePath(ctx, n.bind) : null;
      var rawArr = (!n.source && n.bind != null && Array.isArray(scope(ctx, n.bind))) ? scope(ctx, n.bind) : null;
      items.forEach(function (item, i) {
        var itemPath = null;
        if (n.source === "entities" && item && item.id != null) {
          itemPath = "_entities." + String(item.id);
        } else if (baseBind) {
          var origIdx = rawArr ? rawArr.indexOf(item) : i;
          itemPath = baseBind + "." + (origIdx >= 0 ? origIdx : i);
        }
        var childCtx = {
          interaction: interaction,
          state: ctx.state,
          panelId: ctx.panelId,
          item: item,
          index: i,
          itemBasePath: itemPath,
          arrayBind: baseBind || null,
          extractingDock: !!ctx.extractingDock,
          barCounter: ctx.barCounter || 0
        };
        var c = renderNode(n.item || "{{item}}", childCtx, p + "." + i);
        ctx.barCounter = childCtx.barCounter;
        if (c) box.appendChild(c);
      });
      return box;
    },
    text: function (n, ctx) {
      var cls = "rk-text";
      if (n.style) cls += " " + String(n.style).split(/\s+/).filter(function (s) { return /^(title|muted|small|mono)$/.test(s); }).join(" ");
      if (n.ellipsis) cls += " rk-ellipsis";
      if (n.maxLines === 2) cls += " rk-clamp-2";
      else if (n.maxLines === 3) cls += " rk-clamp-3";

      var outText = "";
      var changed = false;
      if (Array.isArray(n.joinBinds)) {
        var sep = n.separator != null ? String(n.separator) : " · ";
        var parts = [];
        n.joinBinds.forEach(function (bp) {
          var v = scope(ctx, bp);
          if (isPathChanged(ctx, bp)) changed = true;
          if (v != null && String(v).trim()) parts.push(String(v).trim());
        });
        outText = parts.join(sep);
        if (!outText && n.fallback != null) outText = interp(n.fallback, ctx);
        if (!outText) return null;
      } else {
        changed = (n.bind != null && isPathChanged(ctx, n.bind)) || hasChangedTemplate(n.text, ctx);
        outText = textWithFallback(n, ctx, "text", "bind");
      }
      if (changed) cls += " rk-changed";
      return el("div", cls, outText);
    },
    divider: function () { return el("div", "rk-divider"); },
    bar: function (n, ctx) {
      var v = num(valueOf(n, ctx), 0);
      var max = num(n.maxBind != null ? scope(ctx, n.maxBind) : n.max, 100);
      var explicitColor = typeof n.color === "string" ? interp(n.color, ctx) : n.color;
      var color = nextBarColor(ctx, explicitColor);
      var changed = (n.bind != null && isPathChanged(ctx, n.bind)) || (n.maxBind != null && isPathChanged(ctx, n.maxBind)) || hasChangedTemplate(n.value, ctx);
      var fieldLabel = interp(n.label, ctx);
      var editable = n.editField === true && current.mode === "focus" && !current.preview && current.canEditField !== false && !!token && fieldLabel.trim();
      var box = el(editable ? "button" : "div", "rk-bar" + (n.compact ? " compact" : "") + (changed ? " rk-changed" : ""));
      if (editable) {
        box.type = "button";
        box.addEventListener("click", function (event) {
          event.stopPropagation();
          if (ctx.interaction === interaction) post({ type: "editField", label: fieldLabel });
        });
      }
      var fmt = n.format != null ? String(n.format) : "{value} / {max}";
      var valText = interp(fmt.replace(/\{value\}/g, v).replace(/\{max\}/g, max), ctx);
      if (!n.hideHead) {
        var head = el("div", "rk-bar-head");
        if (!n.hideLabel) head.appendChild(el("span", "rk-ellipsis", fieldLabel));
        head.appendChild(el("span", "v", valText));
        box.appendChild(head);
      }
      var track = el("div", "rk-bar-track");
      var fill = el("div", "rk-bar-fill");
      fill.style.width = Math.max(0, Math.min(100, max > 0 ? (v / max) * 100 : 0)) + "%";
      fill.style.background = color;
      track.appendChild(fill);
      box.appendChild(track);
      box._dock = { label: fieldLabel, value: v, max: max, color: color, text: valText, changed: changed };
      return box;
    },
    gauge: function (n, ctx) {
      var v = num(valueOf(n, ctx), 0);
      var max = num(n.maxBind != null ? scope(ctx, n.maxBind) : n.max, 100);
      var ratio = Math.max(0, Math.min(1, max > 0 ? v / max : 0));
      var explicitColor = typeof n.color === "string" ? interp(n.color, ctx) : n.color;
      var color = nextBarColor(ctx, explicitColor);
      var changed = (n.bind != null && isPathChanged(ctx, n.bind)) || (n.maxBind != null && isPathChanged(ctx, n.maxBind));
      var box = el("div", "rk-gauge" + (changed ? " rk-changed" : ""));
      var svg = svgEl("svg", { viewBox: "0 0 36 36" });
      var bg = svgEl("circle", { cx: 18, cy: 18, r: 15, fill: "none", stroke: "var(--rk-surface-highest)", "stroke-width": 3.8 });
      var fg = bg.cloneNode();
      fg.setAttribute("stroke", color);
      fg.setAttribute("stroke-dasharray", (ratio * 94.25).toFixed(2) + " 94.25");
      fg.setAttribute("transform", "rotate(-90 18 18)");
      fg.setAttribute("stroke-linecap", "round");
      var t = svgEl("text", { x: 18, y: 21, "text-anchor": "middle", "font-size": 9, fill: "var(--rk-fg)" });
      var fmt = n.format != null ? interp(String(n.format), ctx) : "";
      t.textContent = fmt ? fmt.replace(/\{value\}/g, v).replace(/\{max\}/g, max) : String(v);
      svg.appendChild(bg); svg.appendChild(fg); svg.appendChild(t);
      box.appendChild(svg);
      if (n.label) box.appendChild(el("div", null, interp(n.label, ctx)));
      box._dock = { label: interp(n.label, ctx), value: v, max: max, color: color, text: t.textContent, changed: changed };
      return box;
    },
    chip: function (n, ctx) {
      var boundEntity = n.entityBind != null ? getEntity(scope(ctx, n.entityBind), ctx.state) : null;
      var action = n.action || (hasAction(n) ? n : null);
      var interactive = hasAction(action);
      var changed = (n.bind != null && isPathChanged(ctx, n.bind)) || hasChangedTemplate(n.text, ctx);
      var c = el(interactive ? "button" : "span", "rk-chip" + (interactive ? " rk-chip-act" : "") + (changed ? " rk-changed" : ""));
      if (interactive) {
        c.type = "button";
        c.addEventListener("click", function (ev) { ev.stopPropagation(); act(action, ctx); });
      }
      var chipColor = null;
      if (n.thresholdBind != null) {
        var tv = num(scope(ctx, n.thresholdBind), 0);
        var tmax = num(n.thresholdMaxBind != null ? scope(ctx, n.thresholdMaxBind) : 100, 100);
        chipColor = thresholdColor(tv, tmax, n.thresholds, "var(--rk-ok)");
      } else if (boundEntity && boundEntity.color) {
        chipColor = safeCss(boundEntity.color);
      } else if (n.color) {
        chipColor = safeCss(interp(n.color, ctx));
      }
      if (n.dot !== false) {
        var d = el("span", "dot");
        if (chipColor) d.style.background = chipColor;
        c.appendChild(d);
      }
      var iconRef = (boundEntity && boundEntity.icon) || (n.iconRef ? interp(n.iconRef, ctx) : null);
      if (iconRef) {
        var ico = renderIconSvg(iconRef, { size: 13, color: chipColor, inheritColor: !chipColor });
        if (ico) c.appendChild(ico);
      } else if (n.icon) {
        c.appendChild(el("span", null, String(n.icon)));
      }
      var labelText = boundEntity && boundEntity.name ? String(boundEntity.name) : textWithFallback(n, ctx, "text", "bind");
      var span = el("span", n.ellipsis ? "rk-ellipsis" : null, labelText);
      if (n.thresholdBind != null && chipColor) span.style.color = chipColor;
      c.appendChild(span);
      c._dock = { chip: true };
      return c;
    },
    icon: function (n, ctx) {
      var size = Math.max(14, Math.min(72, num(n.size, 22)));
      var frame = n.frame === "circle" ? " circle" : n.frame === "rounded" ? " rounded" : "";
      var color = safeCss(interp(n.color, ctx));
      var box = el("span", "rk-icon-box rk-dock-node" + frame);
      box.style.width = size + "px";
      box.style.height = size + "px";
      if (color) box.style.borderColor = color;
      var imgUrl = imageSrc(interp(n.src, ctx), null);
      function renderFallbackVector() {
        box.replaceChildren();
        var ref = interp(n.iconRef, ctx) || interp(n.fallbackIcon, ctx);
        var svg = renderIconSvg(ref, { size: Math.round(size * 0.62), color: color });
        if (svg) {
          box.appendChild(svg);
        } else {
          box.textContent = (interp(n.fallbackText || "", ctx).trim().slice(0, 1) || "•");
          box.style.fontSize = Math.max(10, Math.round(size * 0.45)) + "px";
        }
      }
      if (imgUrl) {
        var img = document.createElement("img");
        img.src = imgUrl;
        img.alt = "";
        img.onerror = renderFallbackVector;
        box.appendChild(img);
      } else {
        renderFallbackVector();
      }
      return box;
    },
    clock: function (n, ctx) {
      var segments = [4, 6, 8, 12].indexOf(num(n.segments, 6)) >= 0 ? num(n.segments, 6) : 6;
      var max = num(n.maxBind != null ? scope(ctx, n.maxBind) : (n.max != null ? n.max : segments), segments);
      if (max <= 0) max = segments;
      var v = Math.max(0, Math.min(max, num(valueOf(n, ctx), 0)));
      var filledSegs = Math.round((v / max) * segments);
      var size = Math.max(18, Math.min(72, num(n.size, n.compact ? 24 : 40)));
      var fillColor = safeCss(interp(n.color, ctx)) || thresholdColor(v, max, n.thresholds, "var(--rk-ok)");
      var changed = (n.bind != null && isPathChanged(ctx, n.bind)) || (n.maxBind != null && isPathChanged(ctx, n.maxBind));
      var wrap = el("span", "rk-clock rk-dock-node" + (n.compact ? " compact" : "") + (changed ? " rk-changed" : ""));
      var svg = svgEl("svg", { viewBox: "0 0 36 36", width: size, height: size });
      var cx = 18, cy = 18, r = 15;
      for (var i = 0; i < segments; i++) {
        var a0 = (i / segments) * Math.PI * 2 - Math.PI / 2;
        var a1 = ((i + 1) / segments) * Math.PI * 2 - Math.PI / 2;
        var x0 = cx + r * Math.cos(a0), y0 = cy + r * Math.sin(a0);
        var x1 = cx + r * Math.cos(a1), y1 = cy + r * Math.sin(a1);
        var large = (a1 - a0) > Math.PI ? 1 : 0;
        var d = "M" + cx + " " + cy + " L" + x0.toFixed(2) + " " + y0.toFixed(2) +
          " A" + r + " " + r + " 0 " + large + " 1 " + x1.toFixed(2) + " " + y1.toFixed(2) + " Z";
        svg.appendChild(svgEl("path", {
          d: d,
          fill: i < filledSegs ? fillColor : "var(--rk-surface-highest)",
          stroke: "var(--rk-border)",
          "stroke-width": 1.1
        }));
      }
      wrap.appendChild(svg);
      if (n.label && !n.compact) wrap.appendChild(el("span", "rk-clock-label", interp(n.label, ctx)));
      return wrap;
    },
    slots: function (n, ctx) {
      var max = Math.max(1, Math.min(10, Math.round(num(n.maxBind != null ? scope(ctx, n.maxBind) : n.max, 4))));
      var v = Math.max(0, Math.min(max, Math.round(num(valueOf(n, ctx), 0))));
      var shape = n.shape === "pill" ? " pill" : n.shape === "square" ? " square" : "";
      var interactive = !!n.interactive && n.bind != null;
      var changed = (n.bind != null && isPathChanged(ctx, n.bind));
      var wrap = el("span", "rk-slots rk-dock-node" + (changed ? " rk-changed" : ""));
      if (n.label) wrap.appendChild(el("span", "rk-slots-label", interp(n.label, ctx)));
      var row = el("span", "rk-slots-row");
      for (var i = 0; i < max; i++) {
        (function (idx) {
          var filled = idx < v;
          var slot = el(interactive ? "button" : "span", "rk-slot" + shape + (filled ? " filled" : "") + (interactive ? " interactive" : ""));
          if (interactive) {
            slot.type = "button";
            slot.addEventListener("click", function (ev) {
              ev.stopPropagation();
              if (ctx.interaction !== interaction) return;
              var nextVal = (idx + 1 === v) ? idx : (idx + 1);
              var targetPath = resolveStatePath(ctx, n.bind);
              var patch = targetPath ? buildStatePatchForPath((current && current.state) || {}, targetPath, nextVal) : null;
              if (patch) post({ type: "setState", patch: patch });
            });
          }
          row.appendChild(slot);
        })(i);
      }
      wrap.appendChild(row);
      return wrap;
    },
    stat: function (n, ctx) {
      var changed = (n.bind != null && isPathChanged(ctx, n.bind)) || (n.deltaBind != null && isPathChanged(ctx, n.deltaBind));
      var card = el("div", "rk-stat-card" + (changed ? " rk-changed" : ""));
      if (n.label) card.appendChild(el("div", "rk-stat-label", interp(n.label, ctx)));
      var valRow = el("div", "rk-stat-val-row");
      var v = valueOf(n, ctx, "value", "bind");
      valRow.appendChild(el("span", "rk-stat-val rk-num", v == null ? "—" : String(v)));
      var unit = n.unit ? interp(n.unit, ctx) : "";
      if (unit) valRow.appendChild(el("span", "rk-stat-unit", unit));
      card.appendChild(valRow);
      var delta = n.deltaBind != null ? scope(ctx, n.deltaBind) : (n.delta != null ? interp(n.delta, ctx) : null);
      if (delta != null && String(delta).trim()) {
        var tone = interp(n.tone || "", ctx);
        var toneCls = /^(ok|warn|danger|info)$/.test(tone) ? " " + tone : "";
        card.appendChild(el("div", "rk-stat-delta" + toneCls, String(delta)));
      }
      return card;
    },
    check_item: function (n, ctx) {
      var checked = !!(n.checkedBind != null ? scope(ctx, n.checkedBind) : n.checked);
      var labelTxt = interp(n.label, ctx);
      if (!labelTxt.trim() && n.fallback != null) labelTxt = interp(n.fallback, ctx);
      var togglePath = n.togglePath ? resolveStatePath(ctx, interp(n.togglePath, ctx)) : null;
      var btn = el("button", "rk-check-item" + (checked ? " done" : ""));
      btn.type = "button";
      btn.appendChild(el("span", "rk-check-box", checked ? "✓" : ""));
      btn.appendChild(el("span", "rk-check-text", labelTxt));
      var badge = n.badge ? interp(n.badge, ctx).trim() : "";
      if (badge) btn.appendChild(el("span", "rk-tag", badge));
      if (togglePath) {
        btn.addEventListener("click", function (ev) {
          ev.stopPropagation();
          if (ctx.interaction !== interaction) return;
          var patch = buildStatePatchForPath((current && current.state) || {}, togglePath, !checked);
          if (patch) post({ type: "setState", patch: patch });
        });
      }
      return btn;
    },
    secret_box: function (n, ctx) {
      var reveal = !!(current && current.revealHidden);
      if (!reveal) {
        if (n.maskWhenHidden && n.redactedFlagBind != null && scope(ctx, n.redactedFlagBind)) {
          return el("div", "rk-secret-redacted", label("redacted", "[Restricted · Hidden]"));
        }
        return null;
      }
      var content = valueOf(n, ctx, "text", "bind");
      var text = content == null ? "" : String(content).trim();
      if (!text) return null;
      var box = el("div", "rk-secret-box");
      box.appendChild(el("div", "rk-secret-label", interp(n.label || label("secretLabel", "Hidden Note"), ctx)));
      box.appendChild(el("div", "rk-text small", text));
      return box;
    },
    collapse: function (n, ctx, p) {
      var key = ctx.panelId + "/" + p;
      var open = hasOwn(ui, key) ? !!ui[key] : (n.defaultOpen !== false);
      var box = el("div", "rk-collapse");
      var head = el("button", "rk-collapse-head");
      head.type = "button";
      head.appendChild(el("span", null, interp(n.title || "", ctx)));
      head.appendChild(el("span", null, open ? "▾" : "▸"));
      head.addEventListener("click", function (ev) {
        ev.stopPropagation();
        ui[key] = !open;
        rerenderPanel(ctx.panelId);
      });
      box.appendChild(head);
      if (open) {
        var body = el("div", "rk-collapse-body");
        body.appendChild(renderChildren(n, ctx, p + ".c"));
        box.appendChild(body);
      }
      return box;
    },
    media_frame: function (n, ctx) {
      var rawSrc = n.src != null ? interp(n.src, ctx).trim() : "";
      var resolvedSrc = imageSrc(rawSrc, n.svg);
      var caption = n.caption != null ? interp(n.caption, ctx).trim() : "";
      if (!caption && n.fallbackCaption != null) caption = interp(n.fallbackCaption, ctx).trim();
      var meta = n.meta != null ? interp(n.meta, ctx).trim() : "";
      var entityId = n.entityId != null ? interp(n.entityId, ctx).trim() : "";
      var frameStyle = n.frameStyle || "plain";

      // Pending placeholder slot (image.pending_slot) when image is not ready yet
      if (!resolvedSrc && n.placeholder && typeof n.placeholder === "object") {
        var ph = n.placeholder;
        var box = el("div", "rk-media-placeholder");
        var topRow = el("div", "rk-row");
        topRow.style.justifyContent = "space-between";
        topRow.appendChild(el("span", "rk-text small", interp(ph.title || caption || label("pendingImage", "Image Slot"), ctx)));
        var status = ph.statusBind ? String(scope(ctx, ph.statusBind) || "idle") : "idle";
        topRow.appendChild(el("span", "rk-tag", (n.aspect || "16:9") + " · " + status));
        box.appendChild(topRow);
        var promptTxt = (ph.promptBind ? String(scope(ctx, ph.promptBind) || "") : "").trim() || interp(ph.defaultPrompt || "", ctx).trim();
        if (promptTxt) box.appendChild(el("div", "rk-text muted small rk-clamp-3", promptTxt));
        var actRow = el("div", "rk-row");
        if (ph.generateAction && typeof ph.generateAction === "object") {
          var genBtn = el("button", "rk-btn", status === "generating" ? label("generating", "Generating…") : interp(ph.generateAction.label || "Generate", ctx));
          genBtn.type = "button";
          if (status === "generating") genBtn.disabled = true;
          genBtn.addEventListener("click", function (ev) { ev.stopPropagation(); act(ph.generateAction, ctx); });
          actRow.appendChild(genBtn);
        }
        if (ph.fallbackAction && typeof ph.fallbackAction === "object" && promptTxt) {
          var fbBtn = el("button", "rk-btn ghost", interp(ph.fallbackAction.label || "Fill prompt", ctx));
          fbBtn.type = "button";
          fbBtn.addEventListener("click", function (ev) { ev.stopPropagation(); act(ph.fallbackAction, ctx); });
          actRow.appendChild(fbBtn);
        }
        if (actRow.children.length) box.appendChild(actRow);
        return box;
      }

      var frame = el("div", "rk-media-frame" + (frameStyle === "polaroid" ? " polaroid" : ""));
      var tilt = Math.max(-3, Math.min(3, num(n.tiltDeg, 0)));
      if (tilt !== 0) {
        frame.style.transform = "rotate(" + tilt + "deg)";
        frame.style.margin = "4px";
      }
      var vp = el("div", "rk-media-viewport" + (resolvedSrc && n.lightbox ? " clickable rk-interactive" : ""));
      var asp = String(n.aspect || "16:9").split(":");
      vp.style.aspectRatio = num(asp[0], 16) + " / " + num(asp[1], 9);
      if (n.maxHeight && num(n.maxHeight, 0) > 0) vp.style.maxHeight = num(n.maxHeight, 320) + "px";

      if (resolvedSrc) {
        var tone = typeof n.toneFilter === "string" && /^(mono|muted|warm|cool)$/.test(n.toneFilter) ? " rk-media-tone-" + n.toneFilter : "";
        var img = el("img", "rk-media-img" + tone);
        img.src = resolvedSrc;
        img.alt = caption;
        if (n.fit === "contain") img.style.objectFit = "contain";
        // Focal point accepts both normalized [0..1] and legacy [0..100]
        var fp = n.focalPoint;
        if (typeof fp === "string") fp = scope(ctx, fp.replace(/^\{\{|\}\}$/g, "").trim());
        if (Array.isArray(fp) && fp.length >= 2) {
          var fx = num(fp[0], 0.5);
          var fy = num(fp[1], 0.5);
          var px = (fx > 1 ? fx : fx * 100).toFixed(1) + "%";
          var py = (fy > 1 ? fy : fy * 100).toFixed(1) + "%";
          img.style.objectPosition = px + " " + py;
        }
        vp.appendChild(img);
        if (n.lightbox) {
          vp.addEventListener("click", function (ev) {
            ev.stopPropagation();
            if (ctx.interaction !== interaction) return;
            post({ type: "openLightbox", src: rawSrc, caption: caption, meta: meta, entityId: entityId });
          });
        }
      } else if (n.emptyText && frameStyle !== "banner") {
        var emp = el("div", "rk-empty-inline", interp(n.emptyText, ctx));
        emp.style.padding = "18px 10px";
        emp.style.textAlign = "center";
        vp.appendChild(emp);
      }

      if (typeof n.overlayPattern === "string" && /^(vignette|grid|scanline|grain)$/.test(n.overlayPattern)) {
        vp.appendChild(el("div", "rk-media-overlay rk-media-overlay-" + n.overlayPattern));
      }

      if ((frameStyle === "portrait" || frameStyle === "banner") && (caption || meta)) {
        var bar = el("div", "rk-media-caption-bar");
        var txtBox = el("div", "rk-grow");
        if (caption) txtBox.appendChild(el("div", "rk-media-caption-title rk-ellipsis", caption));
        if (meta) txtBox.appendChild(el("div", "rk-media-caption-meta rk-ellipsis", meta));
        bar.appendChild(txtBox);
        if (entityId) {
          var entBtn = el("button", "rk-btn ghost", label("details", "Profile"));
          entBtn.type = "button";
          entBtn.addEventListener("click", function (ev) { ev.stopPropagation(); if (ctx.interaction === interaction) post({ type: "openEntity", entityId: entityId, fromPanelId: ctx.panelId }); });
          bar.appendChild(entBtn);
        }
        vp.appendChild(bar);
      }
      frame.appendChild(vp);

      if ((frameStyle === "polaroid" || frameStyle === "plain") && (caption || meta)) {
        var foot = el("div", "rk-media-foot");
        if (caption) foot.appendChild(el("span", "rk-text small rk-ellipsis rk-grow", caption));
        if (meta) foot.appendChild(el("span", "rk-text mono small muted", meta));
        frame.appendChild(foot);
      }
      return frame;
    },
    kv: function (n, ctx) {
      var box = el("div", "rk-kv");
      var list = n.bind != null ? (Array.isArray(scope(ctx, n.bind)) ? scope(ctx, n.bind) : []) : (Array.isArray(n.items) ? n.items : []);
      list.forEach(function (it) {
        if (!it || typeof it !== "object") return;
        var val = it.bind != null
          ? String(scope(ctx, it.bind) == null ? "" : scope(ctx, it.bind))
          : (it.value != null ? interp(String(it.value), ctx) : interp(it.text, ctx));
        var changed = (it.bind != null && isPathChanged(ctx, it.bind)) || hasChangedTemplate(it.text, ctx);
        box.appendChild(el("div", "k", interp(it.label, ctx)));
        box.appendChild(el("div", "v" + (changed ? " rk-changed" : ""), val));
      });
      return box;
    },
    tags: function (n, ctx) {
      var box = el("div", "rk-tags");
      listOf(n, ctx).forEach(function (t) {
        box.appendChild(el("span", "rk-tag", typeof t === "object" ? interp(t.text, ctx) : String(t)));
      });
      return box;
    },
    image: function (n, ctx) {
      var src = imageSrc(interp(n.src, ctx), n.svg);
      if (!src) return null;
      var img = el("img", "rk-image");
      img.src = src;
      img.alt = interp(n.alt, ctx);
      if (n.height) img.style.height = num(n.height, 120) + "px";
      return img;
    },
    button: function (n, ctx) {
      if (current.preview && interp((n.action || n).send, ctx).trim()) return null;
      var style = interp(n.style || "", ctx);
      var lbl = interp(n.label, ctx);
      if (!lbl.trim() && n.fallback != null) lbl = interp(n.fallback, ctx);
      var b = el("button", "rk-btn" + (style === "ghost" ? " ghost" : "") + (n.size === "touch" ? " touch" : ""));
      b.type = "button";
      var iconRef = n.iconRef ? interp(n.iconRef, ctx) : null;
      if (iconRef) {
        var ico = renderIconSvg(iconRef, { size: 14, inheritColor: true });
        if (ico) b.appendChild(ico);
      }
      b.appendChild(el("span", "rk-ellipsis", lbl));
      if (current.preview) b.disabled = true;
      else b.addEventListener("click", function (ev) { ev.stopPropagation(); act(n.action || n, ctx); });
      return b;
    },
    timeline: function (n, ctx) {
      var box = el("div", "rk-timeline");
      listOf(n, ctx).forEach(function (e) {
        var row = el("div");
        if (e && typeof e === "object") {
          if (e.time) row.appendChild(el("div", "t", String(e.time)));
          row.appendChild(el("div", "rk-text", String(e.text == null ? "" : e.text)));
        } else {
          row.appendChild(el("div", "rk-text", String(e)));
        }
        box.appendChild(row);
      });
      return box;
    },
    items: function (n, ctx, p) {
      var wrap = el("div");
      var key = ctx.panelId + "/" + p;
      var catKey = key + "#cat";
      var allItems = n.source === "entities" ? resolveEntityItems(n, ctx) : listOf(n, ctx);
      var cats = Array.isArray(n.categories) ? n.categories : [];
      var activeCat = hasOwn(ui, catKey) ? ui[catKey] : 0;
      if (cats.length > 1) {
        var catBar = el("div", "rk-items-cats");
        cats.forEach(function (catLabel, ci) {
          var cb = el("button", "rk-tab" + (ci === activeCat ? " on" : ""), String(catLabel));
          cb.type = "button";
          cb.addEventListener("click", function (ev) {
            ev.stopPropagation();
            ui[catKey] = ci;
            ui[key] = null;
            rerenderPanel(ctx.panelId);
          });
          catBar.appendChild(cb);
        });
        wrap.appendChild(catBar);
      }
      var items = (cats.length > 1 && activeCat > 0)
        ? allItems.filter(function (it) { return it && typeof it === "object" && it.category === cats[activeCat]; })
        : allItems;
      if (!items.length && n.emptyText) {
        wrap.appendChild(el("div", "rk-empty-inline", interp(n.emptyText, ctx)));
        return wrap;
      }
      var grid = el("div", "rk-items");
      items.forEach(function (it, i) {
        it = it && typeof it === "object" ? it : { name: String(it) };
        var cell = el("button", "rk-item" + (ui[key] === i ? " on" : ""));
        cell.type = "button";
        var icoWrap = el("div", "icon");
        var svg = it.icon && String(it.icon).indexOf("/") >= 0 ? renderIconSvg(it.icon, { size: 20 }) : null;
        if (svg) icoWrap.appendChild(svg);
        else icoWrap.textContent = it.icon ? String(it.icon) : "▫";
        cell.appendChild(icoWrap);
        cell.appendChild(el("div", "rk-ellipsis", String(it.name == null ? "" : it.name)));
        if (it.count != null && it.count !== 1) cell.appendChild(el("span", "count", "×" + it.count));
        cell.addEventListener("click", function (ev) {
          ev.stopPropagation();
          ui[key] = ui[key] === i ? null : i;
          rerenderPanel(ctx.panelId);
        });
        grid.appendChild(cell);
      });
      wrap.appendChild(grid);
      var sel = items[ui[key]];
      if (sel && typeof sel === "object") {
        var descTxt = sel.desc != null ? String(sel.desc) : (sel.summary != null ? String(sel.summary) : "");
        if (descTxt) wrap.appendChild(el("div", "rk-item-desc", descTxt));
        if (n.showSecrets && current && current.revealHidden && sel.hidden) {
          var sb = el("div", "rk-secret-box");
          sb.style.marginTop = "6px";
          sb.appendChild(el("div", "rk-secret-label", label("secretLabel", "Hidden Note")));
          sb.appendChild(el("div", "rk-text small", String(sel.hidden)));
          wrap.appendChild(sb);
        }
        var selActions = Array.isArray(sel.actions) ? sel.actions : (sel.action ? [sel.action] : []);
        if (selActions.length) {
          var actRow = el("div", "rk-row");
          actRow.style.marginTop = "6px";
          selActions.slice(0, 3).forEach(function (actObj) {
            if (!hasAction(actObj)) return;
            var b = el("button", "rk-btn ghost", interp(actObj.label || "↵", ctx));
            b.type = "button";
            b.addEventListener("click", function (ev) { ev.stopPropagation(); act(actObj, { interaction: ctx.interaction, state: ctx.state, item: sel }); });
            actRow.appendChild(b);
          });
          if (actRow.children.length) wrap.appendChild(actRow);
        }
      }
      return wrap;
    },
    tabs: function (n, ctx, p) {
      var tabs = [];
      if (n.source === "entities" && n.itemTab) {
        var ents = resolveEntityItems(n, ctx);
        if (n.limit != null && num(n.limit, 0) >= 0) ents = ents.slice(0, num(n.limit, ents.length));
        if (!ents.length && n.emptyText) return el("div", "rk-empty-inline", interp(n.emptyText, ctx));
        tabs = ents.map(function (ent, idx) {
          var tCtx = { state: ctx.state, panelId: ctx.panelId, item: ent, index: idx, itemBasePath: "_entities." + ent.id, extractingDock: !!ctx.extractingDock, barCounter: 0 };
          return {
            id: interp(n.itemTab.id || "{{item.id}}", tCtx),
            label: interp(n.itemTab.label || "{{item.name}}", tCtx),
            children: n.itemTab.children || [],
            _ctx: tCtx
          };
        });
      } else {
        tabs = Array.isArray(n.tabs) ? n.tabs : [];
      }
      var key = ctx.panelId + "/" + p;
      var selected = ui[key];
      if (selected == null) {
        var bound = n.bind != null ? scope(ctx, n.bind) : null;
        selected = 0;
        tabs.forEach(function (t, i) { if (bound != null && (t.id === bound || t.label === bound)) selected = i; });
      }
      selected = Math.min(selected, Math.max(0, tabs.length - 1));
      var box = el("div");
      var bar = el("div", "rk-tabs-bar" + (n.scroll === "x" ? " rk-scroll-x" : ""));
      tabs.forEach(function (t, i) {
        var b = el("button", "rk-tab" + (i === selected ? " on" : ""), t._ctx ? t.label : interp(t.label, ctx));
        b.type = "button";
        b.addEventListener("click", function (ev) { ev.stopPropagation(); ui[key] = i; rerenderPanel(ctx.panelId); });
        bar.appendChild(b);
      });
      box.appendChild(bar);
      if (tabs[selected]) {
        box.appendChild(renderChildren(tabs[selected], tabs[selected]._ctx || ctx, p + ".t" + selected));
      }
      return box;
    },
    html: function (n, ctx, p) {
      return makeFrame(ctx.panelId + "#" + p, String(n.html || ""), ctx.panelId, { height: n.height, mode: current ? current.mode : "focus" });
    },
    map: function (n, ctx, p) { return num(n.version, 1) >= 2 ? renderGridMap(n, ctx, p) : renderMap(n, ctx, p); }
  };

  /** Version 2 grid maps live in board-map.js; older maps keep renderMap below even if that file fails to load. */
  function renderGridMap(n, ctx, p) {
    if (!window.rkBoardMap || typeof window.rkBoardMap.render !== "function") return el("div", "rk-text muted small", "[map]");
    var out = window.rkBoardMap.render(n, ctx, p, makeModuleApi(ctx.panelId, p));
    if (out && gridMapUnitsChanged(n, ctx)) out.classList.add("rk-changed");
    return out;
  }

  /** Changed paths are leaves, so look for any change under this map's unit store or its bound paths. */
  function gridMapUnitsChanged(n, ctx) {
    if (!changedPaths) return false;
    var roots = [];
    ["markersBind", "pathsBind", "layerBind", "currentBind"].forEach(function (k) {
      if (n[k] == null || n[k] === "") roots.push("_map_units." + ctx.panelId);
      else roots.push(resolveStatePath(ctx, n[k]));
    });
    return Object.keys(changedPaths).some(function (key) {
      return roots.some(function (r) { return r && (key === r || key.indexOf(r + ".") === 0 || r.indexOf(key + ".") === 0); });
    });
  }

  function renderMap(n, ctx, p) {
    var layers = Array.isArray(n.layers) ? n.layers : [];
    var key = ctx.panelId + "/" + p;
    var state = ui[key] || (ui[key] = {});
    if (state.layer == null) {
      var bound = n.layerBind != null ? scope(ctx, n.layerBind) : null;
      state.layer = 0;
      layers.forEach(function (l, i) { if (bound != null && l.id === bound) state.layer = i; });
    }
    var layer = layers[Math.min(state.layer, Math.max(0, layers.length - 1))] || {};
    var box = el("div", "rk-map-layout");
    var interactive = window.rkBoardMap && (current.mode === "focus" || current.mode === "tray" || current.mode === "float");
    var bar = el("div", "rk-tabs-bar rk-scroll-x");
    if (layers.length > 1) {
      layers.forEach(function (l, i) {
        var b = el("button", "rk-tab" + (l === layer ? " on" : ""), interp(l.label || l.id, ctx));
        b.type = "button";
        b.addEventListener("click", function (ev) { ev.stopPropagation(); state.layer = i; state.selected = null; state.view = null; rerenderPanel(ctx.panelId); });
        bar.appendChild(b);
      });
    }
    var map = el("div", interactive ? "rk-map rk-map2-vp" : "rk-map");
    map.dataset.panelId = ctx.panelId;
    var aspect = String(n.aspect || "4:3").split(":");
    map.style.aspectRatio = num(aspect[0], 4) + " / " + num(aspect[1], 3);
    var stage = map, focusMarker;
    if (interactive) {
      stage = el("div", "rk-map2-stage");
      map.appendChild(stage);
      if (!state.view) state.view = { zoom: 1, tx: 0, ty: 0 };
      focusMarker = window.rkBoardMap.attachLegacy(map, stage, state.view, makeModuleApi(ctx.panelId, p, false));
      var reset = el("button", "rk-tab rk-map-recenter", label("mapRecenter", "Recenter"));
      reset.type = "button";
      reset.addEventListener("click", function (ev) {
        ev.stopPropagation();
        state.view = null; state.selected = null;
        rerenderPanel(ctx.panelId);
      });
      bar.appendChild(reset);
    }
    if (bar.children.length) box.appendChild(bar);
    var bgSrc = imageSrc(interp(layer.image, ctx), layer.svg);
    if (bgSrc) {
      var img = el("img", "bg");
      img.alt = "";
      img.draggable = false;
      img.src = bgSrc;
      stage.appendChild(img);
    }
    var allBoundMarkers = n.markersBind != null ? (scope(ctx, n.markersBind) || []) : [];
    var markers = (Array.isArray(layer.markers) ? layer.markers : []).concat(
      allBoundMarkers.filter(function (m) { return m && (m.layer == null || m.layer === layer.id); })
    );
    var byId = Object.create(null);
    markers.forEach(function (m) { if (m && m.id != null && !RESERVED_KEYS[m.id]) byId[m.id] = m; });
    var paths = (Array.isArray(layer.paths) ? layer.paths : []).concat(
      n.pathsBind != null ? (scope(ctx, n.pathsBind) || []) : []
    );
    if (paths.length) {
      var svg = svgEl("svg", { "class": "paths", viewBox: "0 0 100 100", preserveAspectRatio: "none" });
      paths.forEach(function (path) {
        var a = path && byId[path.from], b = path && byId[path.to];
        if (!a || !b) return;
        var line = svgEl("line", {
          x1: num(a.x, 0), y1: num(a.y, 0), x2: num(b.x, 0), y2: num(b.y, 0),
          stroke: safeCss(path.color) || "var(--rk-muted)",
          "stroke-width": 0.5,
          "vector-effect": "non-scaling-stroke"
        });
        line.style.strokeWidth = "1.5px";
        if (path.style !== "solid") line.setAttribute("stroke-dasharray", "2 1.5");
        svg.appendChild(line);
      });
      stage.appendChild(svg);
    }
    var currentId = n.currentBind != null ? scope(ctx, n.currentBind) : null;
    markers.forEach(function (m) {
      if (!m) return;
      var ent = m.entityId ? getEntity(m.entityId, ctx.state) : null;
      var b = el("button", "rk-marker" + (m.id === currentId ? " current" : "") + (m.id === state.selected ? " selected" : ""));
      b.type = "button";
      b.style.left = Math.max(0, Math.min(100, num(m.x, 50))) + "%";
      b.style.top = Math.max(0, Math.min(100, num(m.y, 50))) + "%";
      var iconRef = m.icon || (ent && ent.icon);
      var iconSvg = iconRef && String(iconRef).indexOf("/") >= 0 ? renderIconSvg(iconRef, { size: 16 }) : null;
      if (iconSvg) b.appendChild(iconSvg);
      else if (m.icon) b.appendChild(el("span", "icon", String(m.icon)));
      else b.appendChild(el("span", "pin"));
      var lbl = m.label || (ent && ent.name);
      if (lbl) b.appendChild(el("span", null, interp(lbl, ctx)));
      b.addEventListener("click", function (ev) {
        ev.stopPropagation();
        state.selected = state.selected === m.id ? null : m.id;
        if (focusMarker && state.selected != null) focusMarker(m);
        rerenderPanel(ctx.panelId);
      });
      stage.appendChild(b);
    });
    box.appendChild(map);
    var sel = state.selected ? byId[state.selected] : null;
    if (sel) {
      var pop = el("div", "rk-map-pop");
      var txt = el("div", "txt");
      txt.appendChild(el("div", "name", interp(sel.label || sel.id, ctx)));
      if (sel.desc) txt.appendChild(el("div", "desc", interp(sel.desc, ctx)));
      pop.appendChild(txt);
      if (sel.entityId && !current.preview) {
        var prof = el("button", "rk-btn ghost", label("details", "Profile"));
        prof.type = "button";
        prof.addEventListener("click", function (ev) {
          ev.stopPropagation();
          post({ type: "openEntity", entityId: String(sel.entityId), fromPanelId: ctx.panelId });
        });
        pop.appendChild(prof);
      }
      var action = sel.action || (n.action ? { fill: n.action.fill, label: n.action.label } : null);
      if (action && hasAction(action) && !current.preview) {
        var go = el("button", "rk-btn", interp(action.label || "↵", { state: ctx.state, item: sel }));
        go.type = "button";
        go.addEventListener("click", function (ev) {
          ev.stopPropagation();
          act(action, { state: ctx.state, item: sel });
        });
        pop.appendChild(go);
      }
      box.appendChild(pop);
    }
    map._focusEntity = function (entityId) {
      for (var i = 0; i < markers.length; i++) {
        if (markers[i].entityId === entityId || markers[i].id === entityId) {
          state.selected = markers[i].id;
          if (focusMarker) focusMarker(markers[i]);
          rerenderPanel(ctx.panelId);
          return true;
        }
      }
      // Search across other layers
      for (var li = 0; li < layers.length; li++) {
        var lMarkers = (Array.isArray(layers[li].markers) ? layers[li].markers : []).concat(
          allBoundMarkers.filter(function (m) { return m && m.layer === layers[li].id; })
        );
        for (var j = 0; j < lMarkers.length; j++) {
          if (lMarkers[j].entityId === entityId || lMarkers[j].id === entityId) {
            state.layer = li;
            state.selected = lMarkers[j].id;
            if (focusMarker) focusMarker(lMarkers[j]);
            rerenderPanel(ctx.panelId);
            return true;
          }
        }
      }
      return false;
    };
    map.addEventListener("click", function () {
      if (state.selected != null) { state.selected = null; rerenderPanel(ctx.panelId); }
    });
    return box;
  }

  function parseComponent(panel) {
    if (panel._tree !== undefined) return panel._tree;
    try { panel._tree = JSON.parse(panel.content); } catch (e) { panel._tree = null; panel._error = "layout JSON: " + e.message; }
    return panel._tree;
  }

  /** Generalized wide-node check. */
  function hasWideNode(tree) {
    if (!tree || typeof tree !== "object") return false;
    if (Array.isArray(tree)) return tree.some(hasWideNode);
    if (tree.wide === true || tree.type === "map") return true;
    if (tree.type && hasOwn(moduleTypes, tree.type)) {
      var def = moduleTypes[tree.type].def;
      if (typeof def.isWide === "function") {
        try { if (def.isWide(tree)) return true; } catch (e) { /* ignore */ }
      }
    }
    if (Array.isArray(tree.children) && tree.children.some(hasWideNode)) return true;
    if (Array.isArray(tree.tabs) && tree.tabs.some(function (t) { return t && Array.isArray(t.children) && t.children.some(hasWideNode); })) return true;
    return false;
  }

  // ---------- free panels & sandboxed iframes ----------
  function isDockInteractive() {
    var theme = (current && current.theme) || {};
    return theme.dockInteractive !== false;
  }

  function frameDoc(content, panelId, mode) {
    var effectiveMode = mode || (current && current.mode) || "focus";
    var isOffline = !!(current && current.offline);
    var rawVars = (current && current.vars) || {};
    var cleanVars = {};
    Object.keys(rawVars).forEach(function (k) {
      if (/^--[\w-]+$/.test(k) && safeCss(rawVars[k], k)) cleanVars[k] = safeCss(rawVars[k], k);
    });
    var frameInlineAssets = null;
    if (current && current.inlineAssets && typeof current.inlineAssets === "object") {
      frameInlineAssets = {};
      Object.keys(current.inlineAssets).forEach(function (k) {
        if (hasOwn(current.inlineAssets, k) && typeof current.inlineAssets[k] === "string") {
          frameInlineAssets[k] = current.inlineAssets[k];
        }
      });
    }
    var isWebHost = !!(current && current.webHost);
    var inlineOnly = isOffline || isWebHost;
    var init = {
      action: interaction,
      state: (current && current.state) || {},
      local: ((current && current.local) || {})[panelId] || {},
      paused: paused,
      vars: cleanVars,
      theme: (current && current.theme) || {},
      mode: effectiveMode,
      focus: effectiveMode === "focus",
      revealHidden: !!(current && current.revealHidden),
      dockInteractive: isDockInteractive(),
      offline: isOffline,
      webHost: isWebHost,
      inlineAssets: frameInlineAssets,
      assetBase: inlineOnly ? "" : (ASSET_BASE + encodeURIComponent((current && current.boardId) || "") + "/")
    };
    var vars = Object.keys(cleanVars).map(function (k) { return k + ":" + cleanVars[k]; }).join(";");
    var body = String(content).replace(/(["'(])asset:([\w.\-]+)/g, function (_, q, name) {
      var resolved = inlineOnly
        ? ((frameInlineAssets && hasOwn(frameInlineAssets, name)) ? frameInlineAssets[name] : "")
        : assetUrl(name);
      return q + (resolved || "");
    });
    var dockReset = effectiveMode === "dock" ? "p,h1,h2,h3,h4,h5,h6,ul,ol,figure{margin:0}" : "";
    var frameCsp = isOffline
      ? "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; media-src data:; font-src data:"
      : "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob: http: https:; media-src data: blob: http: https:; font-src data: http: https:";
    return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
      "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
      "<meta http-equiv=\"Content-Security-Policy\" content=\"" + frameCsp + "\">" +
      "<style>:root{" + vars + "}*{box-sizing:border-box}html,body{margin:0;padding:0;background:transparent;color:var(--rk-fg);font:13px/1.5 system-ui,-apple-system,Roboto,'Noto Sans SC',sans-serif}body{display:flow-root}" +
      dockReset + IFRAME_KIT_CSS +
      "html.rk-paused *,html.rk-paused *::before,html.rk-paused *::after{animation-play-state:paused!important;transition:none!important}</style>" +
      "<script>(" + PANEL_SHIM.toString() + ")(" + JSON.stringify(init).replace(/</g, "\\u003c") + ");<\/script>" +
      "</head><body>" + body + "</body></html>";
  }

  /* Runs inside each sandboxed panel frame. Talks only to its parent through postMessage. */
  function PANEL_SHIM(init) {
    var stateFns = [], pauseFns = [];
    var board = {
      state: init.state,
      local: init.local,
      paused: init.paused,
      theme: init.theme,
      mode: init.mode,
      revealHidden: init.revealHidden,
      onState: function (fn) { stateFns.push(fn); },
      onPause: function (fn) { pauseFns.push(fn); },
      fill: function (t) { send({ type: "fill", text: String(t) }); },
      send: function (t) { send({ type: "send", text: String(t) }); },
      report: function (t) { send({ type: "report", text: String(t) }); },
      setState: function (patch) { send({ type: "setState", patch: patch }); },
      copy: function (t) { send({ type: "copy", text: String(t) }); },
      open: function (u) { send({ type: "openLink", url: String(u) }); },
      openEntity: function (id) { send({ type: "openEntity", entityId: String(id) }); },
      requestHeight: function (px) {
        var n = Number(px);
        if (isFinite(n) && n > 0) send({ type: "requestHeight", height: Math.ceil(n) });
      },
      openTray: function () { send({ type: "openTray" }); },
      closeTray: function () { send({ type: "closeTray" }); },
      openFocus: function () { send({ type: "openFocus" }); },
      getLocal: function (k) { return board.local[k]; },
      setLocal: function (k, v) { board.local[k] = v; send({ type: "local", key: String(k), value: v }); },
      asset: function (name) {
        var key = String(name == null ? "" : name);
        if (init.inlineAssets && key !== "__proto__" && key !== "constructor" && key !== "prototype" &&
            Object.prototype.hasOwnProperty.call(init.inlineAssets, key)) {
          return init.inlineAssets[key];
        }
        if (init.offline || !init.assetBase) return "";
        return init.assetBase + encodeURIComponent(key);
      }
    };
    function send(m) { m.action = init.action; parent.postMessage(m, "*"); }
    window.board = board;
    if (init.paused) document.documentElement.classList.add("rk-paused");
    window.addEventListener("message", function (e) {
      if (e.source !== parent || !e.data) return;
      var d = e.data;
      if (d.type === "channel") {
        init.action = d.action;
      } else if (d.type === "state") {
        board.state = d.state;
        stateFns.forEach(function (f) { try { f(d.state); } catch (err) { console.error(err); } });
      } else if (d.type === "pause") {
        board.paused = d.paused;
        document.documentElement.classList.toggle("rk-paused", d.paused);
        pauseFns.forEach(function (f) { try { f(d.paused); } catch (err) { console.error(err); } });
      }
    });
    window.addEventListener("error", function (e) { send({ type: "error", message: String(e.message || e) }); });

    var lastH = -1, lastVis = null, docLoaded = false;
    function hasVisualContent(h) {
      if (!document.body) return false;
      var txt = (document.body.innerText || "").trim();
      if (txt.length > 0) return true;
      if (document.body.querySelector("svg, canvas, img, video, button, input, progress, meter")) return true;
      return h > 2 && document.body.children.length > 0;
    }
    function report() {
      var h = Math.ceil(document.body ? document.body.scrollHeight : 0);
      var vis = hasVisualContent(h);
      if (h !== lastH || vis !== lastVis || !docLoaded) {
        lastH = h;
        lastVis = vis;
        send({ type: "height", height: h, hasContent: vis, loaded: docLoaded });
      }
    }
    window.addEventListener("load", function () { docLoaded = true; report(); });
    document.addEventListener("DOMContentLoaded", function () {
      report();
      if (window.ResizeObserver && document.body) new ResizeObserver(report).observe(document.body);
    });
    document.addEventListener("click", function (e) {
      var a = e.target && e.target.closest ? e.target.closest("a[href]") : null;
      if (a) { e.preventDefault(); board.open(a.getAttribute("href")); }
    }, true);

    var INTERACTIVE = "button, a[href], input, textarea, select, label, summary, [role='button'], [tabindex], [contenteditable], .rk-interactive, [onclick]";
    function hasSelection() {
      var s = window.getSelection && window.getSelection();
      return !!(s && String(s).trim().length > 0);
    }
    function hasPointerCursor(el) {
      var cur = el;
      while (cur && cur !== document.documentElement) {
        var cs = window.getComputedStyle && window.getComputedStyle(cur);
        if (cs && cs.cursor === "pointer") return true;
        cur = cur.parentElement;
      }
      return false;
    }
    function isFocusBlankSurface(t) {
      if (!t || hasSelection()) return false;
      if (t.closest && t.closest(INTERACTIVE)) return false;
      var isRoot = (t === document.documentElement || t === document.body);
      var isExplicit = t.closest && !!t.closest("[data-rk-blank]");
      if (!isRoot && !isExplicit) return false;
      return !hasPointerCursor(t);
    }
    function isDockBlankSurface(t) {
      if (!t || hasSelection()) return false;
      if (t.closest && t.closest(INTERACTIVE)) return false;
      if (t.closest && t.closest("canvas") && !(t.closest("[data-rk-blank]"))) return false;
      return !hasPointerCursor(t);
    }

    function watchBlankDoubleTap(isBlank, maxMove, message) {
      var tapDown = null, lastBlankTap = null;
      document.addEventListener("pointerdown", function (e) {
        if (!e.isPrimary || e.defaultPrevented || !isBlank(e.target)) { tapDown = null; lastBlankTap = null; return; }
        tapDown = { id: e.pointerId, x: e.clientX, y: e.clientY, t: Date.now() };
      }, false);
      document.addEventListener("pointercancel", function () { tapDown = null; lastBlankTap = null; }, false);
      document.addEventListener("pointerup", function (e) {
        if (!tapDown || e.pointerId !== tapDown.id) return;
        var d = tapDown; tapDown = null;
        if (e.defaultPrevented || !isBlank(e.target)) { lastBlankTap = null; return; }
        var now = Date.now();
        if (now - d.t > 450 || Math.hypot(e.clientX - d.x, e.clientY - d.y) > maxMove) { lastBlankTap = null; return; }
        if (lastBlankTap && (now - lastBlankTap.t) <= 320 && Math.hypot(e.clientX - lastBlankTap.x, e.clientY - lastBlankTap.y) <= 48) {
          lastBlankTap = null;
          send({ type: message });
        } else {
          lastBlankTap = { x: e.clientX, y: e.clientY, t: now };
        }
      }, false);
    }
    if (init.focus) watchBlankDoubleTap(isFocusBlankSurface, 14, "close");
    else if (init.mode === "tray") watchBlankDoubleTap(isFocusBlankSurface, 14, "closeTray");
    else if (init.mode === "dock") watchBlankDoubleTap(function (t) { return !init.dockInteractive || isDockBlankSurface(t); }, 10, "openFocus");
  }

  function makeFrame(key, content, panelId, opts) {
    var mode = (opts && opts.mode) || (current && current.mode) || "focus";
    var f = document.createElement("iframe");
    f.className = "rk-frame";
    f.setAttribute("sandbox", "allow-scripts");
    f.setAttribute("referrerpolicy", "no-referrer");
    if (opts && opts.height) f.style.height = num(opts.height, 120) + "px";
    if (current && current.webHost) {
      f._boardDocument = frameDoc(content, panelId, mode);
      f.src = "panel.html";
    } else {
      f.srcdoc = frameDoc(content, panelId, mode);
    }
    f._panelId = panelId;
    f._mode = mode;
    f._fixedHeight = !!(opts && opts.height);
    f._interaction = interaction;
    f._state = f._initialState = frameState || (frameState = JSON.stringify(current.state || {}));
    frames[key] = { iframe: f, generation: frameGeneration, panelId: panelId, loaded: false, hasContent: true, height: 0, mode: mode };
    return f;
  }

  function syncFrame(f) {
    var target = f.contentWindow;
    if (!target) return;
    if (f._interaction !== interaction) {
      f._interaction = interaction;
      target.postMessage({ type: "channel", action: interaction }, "*");
    }
    var state = frameState || (frameState = JSON.stringify(current.state || {}));
    if (state !== f._state) {
      f._state = state;
      target.postMessage({ type: "state", state: current.state || {} }, "*");
    }
  }

  window.addEventListener("message", function (e) {
    var entry = null;
    Object.keys(frames).forEach(function (k) {
      if (frames[k].iframe.contentWindow === e.source) entry = frames[k];
    });
    if (!entry || !e.source || entry.generation !== frameGeneration || !e.data || typeof e.data !== "object") return;
    var frame = entry.iframe;
    var d = e.data, panelId = frame._panelId;
    if (d.type === "boardDocumentReady" && frame._boardDocument) {
      e.source.postMessage({ boardDocument: frame._boardDocument }, "*");
      frame._boardDocument = null;
      return;
    }
    if (current.frameOwner && d.action !== interaction) {
      // An update can race the first load of srcdoc. Resend the channel, never the action.
      if (d.type !== "height") return;
      frame._interaction = d.action;
      if (d.loaded && !entry.loaded) frame._state = frame._initialState;
      syncFrame(frame);
    }
    switch (d.type) {
      case "height": {
        var h = num(d.height, 0);
        entry.height = h;
        if (d.loaded) { entry.loaded = true; frame._initialState = null; }
        if (typeof d.hasContent === "boolean") entry.hasContent = d.hasContent;
        if (!frame._fixedHeight && current && current.mode !== "background") {
          var minH = current.mode === "dock" ? 0 : 24;
          frame.style.height = Math.max(minH, Math.min(4000, h)) + "px";
        }
        scheduleDockMetrics();
        break;
      }
      case "requestHeight": {
        var reqH = Math.ceil(num(d.height, 0));
        if (reqH > 0 && current && current.mode === "dock") {
          post({ type: "requestHeight", height: Math.min(400, reqH), panelId: panelId });
        }
        break;
      }
      case "fill": case "send": case "report": case "copy": case "openLink":
        post({ type: d.type, text: d.text != null ? String(d.text).slice(0, 8000) : undefined, url: d.url != null ? String(d.url) : undefined, panelId: panelId });
        break;
      case "openEntity":
        if (d.entityId) post({ type: "openEntity", entityId: String(d.entityId).slice(0, 128), panelId: panelId });
        break;
      case "setState":
        if (d.patch && typeof d.patch === "object" && !Array.isArray(d.patch)) post({ type: "setState", patch: d.patch, panelId: panelId });
        break;
      case "local":
        post({ type: "local", panelId: panelId, key: String(d.key), value: d.value });
        break;
      case "error":
        post({ type: "panelError", panelId: panelId, message: String(d.message).slice(0, 500) });
        break;
      case "openFocus":
        if (current && (current.mode === "dock" || current.mode === "tray")) post({ type: "openFocus" });
        break;
      case "openTray":
        if (current && current.mode === "dock") post({ type: "openTray" });
        break;
      case "closeTray":
        if (current && current.mode === "tray") post({ type: "closeTray" });
        break;
      case "close":
        if (current && current.mode === "focus") post({ type: "close" });
        break;
    }
  });

  // ---------- layout & chrome ----------
  function label(key, fallback) { return (current && current.labels && current.labels[key]) || fallback; }

  var panelObserver = window.ResizeObserver && new window.ResizeObserver(layoutFocusPanels);

  function layoutFocusPanels() {
    if (!panelObserver || !current || current.mode !== "focus") return;
    var root = document.querySelector(".rk-panels");
    var style = window.getComputedStyle(root);
    if (style.display !== "grid") return;

    // Share one grid row so offsets keep the natural scroll height without moving live iframes.
    var gap = parseFloat(style.rowGap);
    var panels = Array.prototype.slice.call(root.children);
    var heights = panels.map(function (panel) { return panel.getBoundingClientRect().height; });
    var next = [0, 0];
    panels.forEach(function (panel, i) {
      var wide = panel.classList.contains("wide");
      var column = wide || next[0] <= next[1] ? 0 : 1;
      var top = wide ? Math.max(next[0], next[1]) : next[column];
      panel.style.setProperty("--rk-panel-cell", "1 / " + (column + 1));
      panel.style.setProperty("--rk-panel-offset", top + "px");
      next[column] = top + heights[i] + gap;
      if (wide) next[1] = next[0];
    });
  }

  function observeFocusPanels(root) {
    if (!panelObserver) return;
    panelObserver.disconnect();
    if (current.mode !== "focus") return;
    // The host can restore a scroll offset or locate a map before the first resize notification.
    layoutFocusPanels();
    Array.prototype.forEach.call(root.children, function (panel) {
      panelObserver.observe(panel, { box: "border-box" });
    });
  }

  window.addEventListener("resize", layoutFocusPanels);

  function panelBody(panel, mode) {
    var body = el("div", "rk-panel-body");
    if (panel.type === "FREE") {
      body.appendChild(makeFrame(panel.id, panel.content, panel.id, { mode: mode || (current && current.mode) }));
    } else {
      var tree = parseComponent(panel);
      if (tree != null) {
        var node = renderNode(tree, { interaction: interaction, state: current.state || {}, panelId: panel.id, barCounter: 0 }, "r");
        if (node) body.appendChild(node);
      }
    }
    return body;
  }

  function panelHead(panel) {
    var created = interaction;
    var head = el("div", "rk-panel-head");
    var caret = el("span", "rk-caret");
    caret.appendChild(svgIcon(["M6 9l6 6 6-6"], false));
    head.appendChild(caret);
    head.appendChild(el("span", "rk-panel-title", panel.title || panel.id));
    head.appendChild(el("span", "rk-spacer"));

    if (current.preview) {
      caret.remove();
      return head;
    }

    var pin = el("button", "rk-act pin" + (panel.pinned ? " on" : ""));
    pin.type = "button";
    pin.title = label("pin", "Pin");
    pin.setAttribute("aria-label", pin.title);
    pin.appendChild(svgIcon(["M12 17v5", "M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V17h14v-1.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V6a1 1 0 0 1 1-1h.5a.5.5 0 0 0 0-1h-9a.5.5 0 0 0 0 1H8a1 1 0 0 1 1 1z"], !!panel.pinned));
    pin.addEventListener("click", function (e) { e.stopPropagation(); if (created === interaction) post({ type: "pin", panelId: panel.id, pinned: !panel.pinned }); });

    var expand = el("button", "rk-act");
    expand.type = "button";
    expand.title = label("expand", "Expand");
    expand.setAttribute("aria-label", expand.title);
    expand.appendChild(svgIcon(["M13 3H4a1 1 0 0 0-1 1v10a1 1 0 0 0 1 1h2", "M10 9h10a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H10a1 1 0 0 1-1-1V10a1 1 0 0 1 1-1", "M9 13h12"], false));
    expand.addEventListener("click", function (e) { e.stopPropagation(); if (created === interaction) post({ type: "expand", panelId: panel.id }); });

    head.appendChild(pin);
    head.appendChild(expand);
    head.addEventListener("click", function () { if (created === interaction) post({ type: "collapse", panelId: panel.id, collapsed: !panel.collapsed }); });
    return head;
  }

  function decoratePanel(box, panel, opts) {
    var tree = panel.type === "COMPONENT" ? parseComponent(panel) : null;
    var isWide = !!(panel.bare || (tree && hasWideNode(tree)));
    var entering = opts && opts.entering ? " entering" : "";
    box.className = "rk-panel" + (panel.bare ? " bare" : "") + (panel.collapsed ? " collapsed" : "") + (isWide ? " wide" : "") + entering;
    var oldHead = box.querySelector(":scope > .rk-panel-head");
    if (!panel.bare) {
      var head = panelHead(panel);
      if (oldHead) oldHead.replaceWith(head); else box.insertBefore(head, box.firstChild);
    } else if (oldHead) {
      oldHead.remove();
    }
    var oldErr = box.querySelector(":scope > .rk-panel-error");
    if (oldErr) oldErr.remove();
    if (panel._error) box.appendChild(el("div", "rk-panel-error", panel._error));
  }

  function panelEl(panel, opts) {
    var box = el("div");
    box.dataset.id = panel.id;
    var collapse = el("div", "rk-panel-collapse");
    collapse.appendChild(panelBody(panel));
    box.appendChild(collapse);
    decoratePanel(box, panel, opts);
    return box;
  }

  function inlineAssetsSig() {
    var map = current && current.inlineAssets;
    if (!map || typeof map !== "object") return "";
    var keys = Object.keys(map).sort();
    var parts = [];
    for (var i = 0; i < keys.length; i++) {
      var k = keys[i];
      if (!hasOwn(map, k)) continue;
      var v = map[k];
      parts.push(k + ":" + (typeof v === "string" ? v.length + ":" + v.slice(-16) : "0"));
    }
    return parts.join("|");
  }

  /** Free panels keep their frame while doc, vars, revealHidden, inlineAssets, and interaction mode are unchanged (P0-4). */
  function frameSig(content, panel, mode) {
    return "f" + frameGeneration + "\u0000" + (mode || "") + "\u0000" + content + "\u0000" +
      JSON.stringify(current.vars || {}) + "\u0000" + panel.bare + "\u0000" +
      isDockInteractive() + "\u0000" + !!(current && current.revealHidden) + "\u0000" +
      inlineAssetsSig();
  }

  function reconcile(container, items) {
    var existing = Object.create(null);
    Array.prototype.forEach.call(container.children, function (n) { if (n.dataset.key) existing[n.dataset.key] = n; });
    // A new revision can remove a map, replace it with a script or move it to the dock.
    // Keep its mounted draft (including the exit controls) until the editor closes.
    var editor = window.rkBoardMapEditor;
    if (editor && editor.isAnyEditing()) {
      Object.keys(existing).forEach(function (id) {
        var node = existing[id];
        if (!editor.isEditing(id) || !node.querySelector(".rk-map2.editing")) return;
        var index = items.findIndex(function (it) { return it.key === id; });
        if (index >= 0 && items[index].sig === node.dataset.sig) return;
        var held = { key: id, sig: node.dataset.sig };
        if (index < 0) items.push(held);
        else items[index] = held;
        node._heldForEditor = true;
      });
    }
    var prev = null;
    items.forEach(function (it) {
      var node = existing[it.key];
      delete existing[it.key];
      if (node && node.dataset.sig === it.sig) {
        if (it.update) it.update(node);
      } else {
        var fresh = it.build();
        fresh.dataset.key = it.key;
        fresh.dataset.sig = it.sig;
        if (node) {
          unmountSubtree(node);
          node.replaceWith(fresh);
        }
        node = fresh;
      }
      var expected = prev ? prev.nextSibling : container.firstChild;
      if (node !== expected) container.insertBefore(node, expected);
      prev = node;
    });
    Object.keys(existing).forEach(function (k) { unmountSubtree(existing[k]); existing[k].remove(); });
    while (prev && prev.nextSibling) { unmountSubtree(prev.nextSibling); prev.nextSibling.remove(); }
    if (!prev) {
      Array.prototype.slice.call(container.children).forEach(unmountSubtree);
      container.replaceChildren();
    }
  }

  var behindEditor = [];
  function isolateMapEditor() {
    while (behindEditor.length) behindEditor.pop().removeAttribute("inert");
    if (!window.rkBoardMapEditor || !window.rkBoardMapEditor.isAnyEditing()) return;
    var node = document.querySelector(".rk-map2.editing");
    while (node && node !== document.body && node.parentElement) {
      Array.prototype.forEach.call(node.parentElement.children, function (sibling) {
        if (sibling !== node && !sibling.hasAttribute("inert")) {
          sibling.setAttribute("inert", "");
          behindEditor.push(sibling);
        }
      });
      node = node.parentElement;
    }
  }

  // ---------- dock item rendering (custom dock + module extractDock + smart fallback) ----------
  function appendSmartDockFallback(w, root) {
    if (!root) return;
    var count = 0;
    function walk(n) {
      if (!n || count >= 6) return;
      if (n.classList && n.classList.contains("rk-kv")) {
        var ch = n.children;
        for (var i = 0; i + 1 < ch.length && count < 6; i += 2) {
          var k = (ch[i].textContent || "").trim();
          var v = (ch[i + 1].textContent || "").trim();
          if (!k && !v) continue;
          var pair = el("span", "rk-dkv");
          if (k) pair.appendChild(el("span", "k", k));
          if (v) pair.appendChild(el("span", "v", v));
          w.appendChild(pair);
          count++;
        }
        return;
      }
      if (n.classList && n.classList.contains("rk-text")) {
        var txt = (n.textContent || "").trim();
        if (txt) { w.appendChild(el("span", "rk-dtext", txt)); count++; }
        return;
      }
      if (n.classList && n.classList.contains("rk-tag")) {
        var tagTxt = (n.textContent || "").trim();
        if (tagTxt) { w.appendChild(el("span", "rk-dtag", tagTxt)); count++; }
        return;
      }
      if (n.classList && n.classList.contains("rk-timeline")) {
        var lastRow = n.lastElementChild;
        if (lastRow) {
          var tTxt = (lastRow.textContent || "").trim();
          if (tTxt) { w.appendChild(el("span", "rk-dtext", tTxt)); count++; }
        }
        return;
      }
      if (n.classList && n.classList.contains("rk-btn")) { w.appendChild(n); count++; return; }
      if (n.classList && n.classList.contains("rk-image") && n.src) {
        var thumb = el("img", "rk-dimg");
        thumb.src = n.src;
        thumb.alt = n.alt || "";
        w.appendChild(thumb);
        count++;
        return;
      }
      Array.prototype.slice.call(n.children || []).forEach(walk);
    }
    walk(root);
  }

  function appendDockDescriptor(w, desc) {
    if (!desc) return;
    if (desc instanceof HTMLElement) { w.appendChild(desc); return; }
    if (desc.kind === "custom" && desc.element instanceof HTMLElement) {
      desc.element.classList.add("rk-dock-node");
      w.appendChild(desc.element);
      return;
    }
    if (desc.kind === "bar") {
      var row = el("div", "rk-dbar" + (desc.changed ? " rk-changed" : ""));
      row.appendChild(el("span", null, desc.label || ""));
      var track = el("div", "rk-bar-track");
      var fill = el("div", "rk-bar-fill");
      fill.style.width = Math.max(0, Math.min(100, desc.max ? (desc.value / desc.max) * 100 : 0)) + "%";
      if (safeCss(desc.color)) fill.style.background = safeCss(desc.color);
      track.appendChild(fill);
      row.appendChild(track);
      row.appendChild(el("span", "v", desc.text || ""));
      w.appendChild(row);
      return;
    }
    if (desc.kind === "chip") {
      var chip = el("span", "rk-chip" + (desc.changed ? " rk-changed" : ""));
      if (desc.dot !== false) {
        var dot = el("span", "dot");
        if (safeCss(desc.color)) dot.style.background = safeCss(desc.color);
        chip.appendChild(dot);
      }
      chip.appendChild(el("span", null, String(desc.text || "")));
      w.appendChild(chip);
    }
  }

  function dockItem(panel) {
    if (panel.type === "FREE") {
      var freeHtml = (panel.dock && panel.dock.trim()) ? panel.dock : (panel.dockOnly && panel.content && panel.content.trim() ? panel.content : null);
      if (!freeHtml) return null;
      return {
        key: panel.id,
        sig: frameSig(freeHtml, panel, "dock"),
        build: function () {
          var w = el("div", "rk-dock-free");
          w.appendChild(makeFrame(panel.id + "#dock", freeHtml, panel.id, { mode: "dock" }));
          return w;
        }
      };
    }

    var customRaw = (panel.dock && panel.dock.trim()) ? panel.dock.trim() : null;
    if (customRaw && customRaw.charAt(0) !== "{" && customRaw.charAt(0) !== "[") {
      return {
        key: panel.id,
        sig: frameSig(customRaw, panel, "dock"),
        build: function () {
          var w = el("div", "rk-dock-free");
          w.appendChild(makeFrame(panel.id + "#dock", customRaw, panel.id, { mode: "dock" }));
          return w;
        }
      };
    }

    if (customRaw || panel.dockOnly) {
      return {
        key: panel.id,
        sig: "cd" + (++buildCounter),
        build: function () {
          var w = el("div", "rk-dock-custom");
          var tree = null;
          try {
            tree = JSON.parse(customRaw || panel.content);
          } catch (e) {
            w.appendChild(el("div", "rk-panel-error", "dock JSON: " + e.message));
            return w;
          }
          var rendered = renderNode(tree, { interaction: interaction, state: current.state || {}, panelId: panel.id, barCounter: 0 }, "d");
          if (rendered) w.appendChild(rendered);
          return w;
        }
      };
    }

    return {
      key: panel.id,
      sig: "c" + (++buildCounter),
      build: function () {
        var w = el("div", "rk-dock-auto");
        w.style.display = "contents";
        var tree = parseComponent(panel);
        if (tree == null) return w;
        var full = renderNode(tree, { interaction: interaction, state: current.state || {}, panelId: panel.id, barCounter: 0, extractingDock: true }, "r");
        (function walk(n) {
          if (!n) return;
          if (typeof n._dockExtractor === "function") {
            try { appendDockDescriptor(w, n._dockExtractor()); } catch (e) { /* isolate */ }
            return;
          }
          if (n._dock) {
            if (n._dock.chip) { w.appendChild(n); return; }
            appendDockDescriptor(w, Object.assign({ kind: "bar" }, n._dock));
            return;
          }
          Array.prototype.slice.call(n.children || []).forEach(walk);
        })(full);
        if (w.children.length === 0) appendSmartDockFallback(w, full);
        if (full && !w.contains(full)) unmountSubtree(full);
        return w;
      }
    };
  }

  function bodyItem(panel, opts) {
    var p = opts && opts.bare ? Object.assign({}, panel, { bare: true }) : panel;
    var mode = current ? current.mode : "focus";
    if (p.type === "FREE") {
      return {
        key: p.id,
        sig: frameSig(p.content, p, mode) + (opts && opts.chrome ? "" : "#b"),
        build: function () { return opts && opts.chrome ? panelEl(p, opts) : panelBody(p, mode); },
        update: function (node) { if (opts && opts.chrome) decoratePanel(node, p); }
      };
    }
    if (window.rkBoardMapEditor && typeof window.rkBoardMapEditor.isEditing === "function" && window.rkBoardMapEditor.isEditing(p.id)) {
      return {
        key: p.id,
        sig: "editing:" + p.id + ":" + mode,
        build: function () { return opts && opts.chrome ? panelEl(p, opts) : panelBody(p, mode); },
        update: function () {
          if (typeof window.rkBoardMapEditor.syncHostContext === "function") {
            window.rkBoardMapEditor.syncHostContext(p.id, current.state || {}, current.revisionId || null, parseComponent(p));
          }
        }
      };
    }
    return {
      key: p.id,
      sig: "c" + (++buildCounter),
      build: function () { return opts && opts.chrome ? panelEl(p, opts) : panelBody(p, mode); }
    };
  }

  function isDockPanelVisible(p) {
    return !!(p.pinned && (p.type === "COMPONENT" || (p.dock && p.dock.trim()) || (p.dockOnly && p.content && p.content.trim())));
  }

  function computeDockMetrics() {
    var flow = document.querySelector(".rk-dock-flow");
    if (!flow) return { height: 0, hasContent: false, pendingFrames: 0 };

    var pendingFrames = 0;
    var hasFrameContent = false;
    Object.keys(frames).forEach(function (k) {
      var entry = frames[k];
      if (!document.body.contains(entry.iframe)) return;
      if (!entry.loaded) pendingFrames++;
      if (entry.hasContent) hasFrameContent = true;
    });

    var hasComponentContent = false;
    var selector = BASE_DOCK_CONTENT_SELECTORS.concat(extraDockContentSelectors).join(", ");
    var nodes = flow.querySelectorAll(selector);
    for (var i = 0; i < nodes.length; i++) {
      var node = nodes[i];
      if (node.tagName === "IMG" || node.classList.contains("rk-dock-node") ||
          node.querySelector("svg, canvas, img") || (node.textContent || "").trim().length > 0) {
        hasComponentContent = true;
        break;
      }
    }

    var cs = window.getComputedStyle(document.body);
    var padV = (parseFloat(cs.paddingTop) || 0) + (parseFloat(cs.paddingBottom) || 0);
    var flowH = Math.ceil(flow.getBoundingClientRect().height);
    var totalH = flowH > 0 ? Math.ceil(flowH + padV) : 0;
    var hasContent = hasComponentContent || hasFrameContent || pendingFrames > 0;
    return { height: totalH, hasContent: hasContent, pendingFrames: pendingFrames };
  }

  function scheduleDockMetrics() {
    if (!current || current.mode !== "dock" || dockMetricsScheduled) return;
    dockMetricsScheduled = true;
    window.requestAnimationFrame(function () {
      dockMetricsScheduled = false;
      if (!current || current.mode !== "dock") return;
      var m = computeDockMetrics();
      var flow = document.querySelector(".rk-dock-flow");
      if (flow) {
        var available = window.innerHeight - flow.getBoundingClientRect().top;
        flow.style.setProperty("--rk-fade-end", available + "px");
        flow.style.setProperty("--rk-fade-start", Math.max(0, available - 9) + "px");
        flow.classList.toggle("clipped", !current.scrollDock && available > 0 && flow.scrollHeight > available + 1);
        flow.classList.toggle("clipped-x", flow.scrollWidth > flow.clientWidth + 1);
      }
      var sig = m.height + "|" + m.hasContent + "|" + m.pendingFrames;
      if (sig === lastDockMetricsSig) return;
      lastDockMetricsSig = sig;
      post({ type: "dockMetrics", height: m.height, hasContent: m.hasContent, pendingFrames: m.pendingFrames });
    });
  }

  window.addEventListener("resize", scheduleDockMetrics);

  function rerenderPanel(id) {
    if (!current) return;
    var panel = (current.panels || []).filter(function (p) { return p.id === id; })[0];
    var node = document.querySelector('[data-key="' + CSS.escape(id) + '"]');
    if (node && node._heldForEditor) {
      if (!window.rkBoardMapEditor.isEditing(id)) render(current);
      return;
    }
    if (!panel || !node) return;
    var fresh = null;
    if (current.mode === "dock") {
      var item = dockItem(panel);
      if (!item) return;
      fresh = item.build();
      fresh.dataset.key = id;
      fresh.dataset.sig = item.sig;
      unmountSubtree(node);
      node.replaceWith(fresh);
      scheduleDockMetrics();
      return;
    }
    if (current.mode === "focus") {
      fresh = panelEl(panel);
    } else if (current.mode === "tray") {
      var useBare = panel.bare || (current.trayView === "tray" && (current.panels || []).filter(function (p) { return p.tray; }).length === 1);
      fresh = useBare ? panelBody(Object.assign({}, panel, { bare: true }), "tray") : panelEl(panel);
    } else {
      fresh = panelBody(Object.assign({}, panel, { bare: true }), current.mode);
    }
    fresh.dataset.key = id;
    var isMapEditing = !!(window.rkBoardMapEditor && typeof window.rkBoardMapEditor.isEditing === "function" && window.rkBoardMapEditor.isEditing(id));
    fresh.dataset.sig = isMapEditing ? ("editing:" + id + ":" + current.mode) : ("c" + (++buildCounter));
    unmountSubtree(node);
    node.replaceWith(fresh);
    observeFocusPanels(fresh.parentElement);
    isolateMapEditor();
  }

  function applyVars() {
    var root = document.documentElement;
    var vars = (current && current.vars) || {};
    Object.keys(vars).forEach(function (k) {
      if (/^--[\w-]+$/.test(k) && safeCss(vars[k], k)) root.style.setProperty(k, safeCss(vars[k], k));
    });
    var theme = (current && current.theme) || {};
    if (safeCss(theme.accent)) root.style.setProperty("--rk-accent", safeCss(theme.accent));
    if (theme.radius != null) root.style.setProperty("--rk-radius", num(theme.radius, 14) + "px");
  }

  function ensureUpdatingBar() {
    var bar = document.body.querySelector(":scope > .rk-updating-bar");
    if (!bar) {
      bar = el("div", "rk-updating-bar");
      document.body.insertBefore(bar, document.body.firstChild);
    }
  }

  function buildSceneHeader(theme, state) {
    if (!theme || !theme.header || typeof theme.header !== "object") return null;
    var h = theme.header;
    var ctx = { state: state || {} };
    var titleRaw = h.title ? (String(h.title).indexOf("{{") >= 0 ? interp(h.title, ctx) : scope(ctx, h.title)) : "";
    var title = titleRaw == null ? "" : String(titleRaw).trim();
    var subs = [];
    if (Array.isArray(h.subtitle)) {
      h.subtitle.forEach(function (s) {
        var v = String(s).indexOf("{{") >= 0 ? interp(s, ctx) : scope(ctx, s);
        if (v != null && String(v).trim()) subs.push(String(v).trim());
      });
    } else if (typeof h.subtitle === "string" && h.subtitle.trim()) {
      var sv = h.subtitle.indexOf("{{") >= 0 ? interp(h.subtitle, ctx) : scope(ctx, h.subtitle);
      if (sv != null && String(sv).trim()) subs.push(String(sv).trim());
    }
    if (!title && !subs.length) return null;
    var box = el("div", "rk-scene-header");
    if (title) box.appendChild(el("div", "rk-scene-title", title));
    if (subs.length) {
      var row = el("div", "rk-scene-sub");
      subs.forEach(function (s, i) {
        if (i > 0) row.appendChild(el("span", "rk-scene-sep", "·"));
        row.appendChild(el("span", null, s));
      });
      box.appendChild(row);
    }
    return box;
  }

  function disposeStageHooks() {
    Object.keys(stageDisposers).forEach(function (id) {
      var fn = stageDisposers[id];
      delete stageDisposers[id];
      if (typeof fn === "function") {
        try { fn(); } catch (e) { /* isolate */ }
      }
    });
  }

  function runStageHooks() {
    disposeStageHooks();
    if (!current || current.mode === "dock" || !stageRenderHooks.length) return;
    var stageInfo = Object.freeze({
      mode: current.mode,
      theme: deepClone(current.theme || {}),
      ambientEnabled: current.ambientEnabled !== false,
      paused: paused
    });
    var stageApi = Object.freeze({ el: el, svgEl: svgEl, safeCss: safeCss, isPaused: function () { return paused; } });
    stageRenderHooks.forEach(function (entry) {
      try {
        var disposer = entry.fn(stageInfo, document.body, stageApi);
        if (typeof disposer === "function") stageDisposers[entry.id] = disposer;
      } catch (e) { /* isolate */ }
    });
  }

  function render(payload) {
    var channelChanged = payload.token && payload.token !== token;
    var ownerChanged = !current || current.boardId !== payload.boardId ||
      (payload.frameOwner ? payload.frameOwner !== current.frameOwner : channelChanged);
    // Only a change of owner retires the sandbox. Focus, busy state and new turns rotate
    // just the action channel, so a panel's startup script is never replayed for these.
    if (ownerChanged) frameGeneration++;
    if (channelChanged || ownerChanged || prevRevisionId !== payload.revisionId) {
      if (payload.token) token = payload.token;
      interaction++;
      lastFocusBlankTap = null;
      tapDown = null;
    }
    if (typeof payload.paused === "boolean") paused = payload.paused;
    var previousMode = current && current.mode;
    var previousRevealHidden = !!(current && current.revealHidden);

    changedPaths = null;
    var sameSession = prevBoardId === payload.boardId && prevMode === payload.mode;
    var isMaintainerUpdate = payload.revisionSource === "FORK" || payload.revisionSource === "AGENT";
    if (sameSession && prevRevisionId != null && payload.revisionId != null &&
        payload.revisionId !== prevRevisionId && payload.parentRevisionId === prevRevisionId &&
        isMaintainerUpdate && prevState) {
      var diff = {};
      collectChangedPaths(prevState, payload.state || {}, "", diff);
      if (Object.keys(diff).length > 0) changedPaths = diff;
    }

    if (payload.paused && !payload.token && !payload.inlineAssets) payload.preview = true;
    current = payload;
    frameState = null;
    if (prevBoardId != null && prevBoardId !== current.boardId &&
        window.rkBoardMapEditor && typeof window.rkBoardMapEditor.resetAll === "function") {
      window.rkBoardMapEditor.resetAll();
    } else if (previousRevealHidden && !current.revealHidden &&
        window.rkBoardMapEditor && typeof window.rkBoardMapEditor.invalidateFogDrafts === "function") {
      window.rkBoardMapEditor.invalidateFogDrafts();
    }
    applyVars();

    var dockStyle = (payload.vars && payload.vars["--rk-dock-style"]) || "";
    var ambientOff = paused || current.ambientEnabled === false;
    document.body.className = "mode-" + current.mode +
      (dockStyle === "bare" ? " dock-bare" : "") +
      (current.preview ? " preview" : "") +
      (current.scrollDock ? " dock-pane" : "") +
      (paused ? " paused" : "") +
      (ambientOff ? " ambient-off" : "") +
      (updating ? " updating" : "");
    if (previousMode !== current.mode) {
      disposeStageHooks();
      var defsRoot = document.getElementById("rk-icon-defs");
      Array.prototype.slice.call(document.body.children).forEach(function (ch) {
        if (ch !== defsRoot) { unmountSubtree(ch); ch.remove(); }
      });
      lastDockMetricsSig = null;
      trayReadySentForKey = null;
    }
    ensureUpdatingBar();

    var panels = current.panels || [];
    var items = [];
    var container = document.body;

    if (current.mode === "background") {
      var bg = panels.filter(function (p) { return p.background; })[0];
      items = bg ? [bodyItem(bg, { bare: true })] : [];
      var bgRoot = document.body.querySelector(":scope > .rk-stage");
      if (!bgRoot) { bgRoot = el("div", "rk-stage"); document.body.appendChild(bgRoot); }
      container = bgRoot;
    } else if (current.mode === "dock") {
      var dockWrap = document.body.querySelector(":scope > .rk-dock");
      if (!dockWrap) {
        dockWrap = el("div", "rk-dock");
        dockWrap.appendChild(el("div", "rk-dock-flow"));
        document.body.appendChild(dockWrap);
      }
      container = dockWrap.firstChild;
      items = panels.filter(isDockPanelVisible).map(dockItem).filter(Boolean);
    } else if (current.mode === "float") {
      var flRoot = document.body.querySelector(":scope > .rk-stage");
      if (!flRoot) { flRoot = el("div", "rk-stage"); document.body.appendChild(flRoot); }
      container = flRoot;
      var only = panels.filter(function (p) { return p.id === current.panelId; })[0];
      items = only ? [bodyItem(only, { bare: true })] : [];
    } else if (current.mode === "tray") {
      var trayRoot = document.body.querySelector(":scope > .rk-panels");
      if (!trayRoot) { trayRoot = el("div", "rk-panels"); document.body.appendChild(trayRoot); }
      container = trayRoot;
      var dedicated = panels.filter(function (p) { return p.tray; });
      var wantDedicated = dedicated.length > 0 && current.trayView !== "all";
      if (wantDedicated) {
        var singleBare = dedicated.length === 1;
        items = dedicated.map(function (p) {
          return bodyItem(p, { chrome: !singleBare && !p.bare, bare: singleBare || p.bare });
        });
      } else {
        var normal = panels.filter(function (p) { return !p.dockOnly; });
        if (!normal.length) normal = panels;
        var pinnedFirst = normal.filter(function (p) { return p.pinned; }).concat(normal.filter(function (p) { return !p.pinned; }));
        items = pinnedFirst.map(function (p) {
          return bodyItem(p, { chrome: !p.bare, bare: p.bare });
        });
        if (!items.length) {
          items = [{ key: "#empty", sig: "e" + label("empty", ""), build: function () { return el("div", "rk-empty", label("empty", "")); } }];
        }
      }
    } else {
      var oldHeader = document.body.querySelector(":scope > .rk-scene-header");
      var newHeader = buildSceneHeader(current.theme, current.state);
      var focusRoot = document.body.querySelector(":scope > .rk-panels");
      if (!focusRoot) { focusRoot = el("div", "rk-panels"); document.body.appendChild(focusRoot); }
      if (newHeader) {
        if (oldHeader) oldHeader.replaceWith(newHeader); else document.body.insertBefore(newHeader, focusRoot);
      } else if (oldHeader) {
        oldHeader.remove();
      }
      container = focusRoot;
      var visible = panels.filter(function (p) { return !p.dockOnly || p.tray; });
      if (!visible.length) visible = panels;
      items = visible.map(function (p) {
        var isNew = sameSession && prevRevisionId != null && !prevPanelIds[p.id];
        return bodyItem(p, { chrome: true, entering: isNew });
      });
      if (!items.length) {
        items = [{ key: "#empty", sig: "e" + label("empty", ""), build: function () { return el("div", "rk-empty", label("empty", "")); } }];
      }
    }

    reconcile(container, items);
    observeFocusPanels(container);
    Object.keys(frames).forEach(function (k) {
      if (!document.body.contains(frames[k].iframe)) delete frames[k];
      else syncFrame(frames[k].iframe);
    });

    prevBoardId = payload.boardId;
    prevMode = payload.mode;
    prevRevisionId = payload.revisionId;
    prevState = payload.state || {};
    var nextIds = {};
    panels.forEach(function (p) { nextIds[p.id] = true; });
    prevPanelIds = nextIds;
    runStageHooks();
    isolateMapEditor();

    if (current.mode === "dock") {
      scheduleDockMetrics();
    } else if (current.mode === "tray") {
      var readyKey = payload.boardId + "|" + (payload.trayView || "auto");
      if (trayReadySentForKey !== readyKey) {
        trayReadySentForKey = readyKey;
        window.requestAnimationFrame(function () { post({ type: "ready" }); });
      }
    }
  }

  function setPaused(value) {
    paused = !!value;
    document.body.classList.toggle("paused", paused);
    document.body.classList.toggle("ambient-off", paused || (current && current.ambientEnabled === false));
    Object.keys(frames).forEach(function (k) {
      var w = frames[k].iframe.contentWindow;
      if (w) w.postMessage({ type: "pause", paused: paused }, "*");
    });
    activeModNodes.forEach(function (node) {
      var inst = mountedModInstances && mountedModInstances.get(node);
      if (inst && inst.def && typeof inst.def.onPause === "function" && document.body.contains(node)) {
        try { inst.def.onPause(paused, node); } catch (e) { /* isolate */ }
      }
    });
    globalPauseHooks.forEach(function (fn) { try { fn(paused); } catch (e) { /* isolate */ } });
  }

  function setUpdating(value) {
    updating = !!value;
    document.body.classList.toggle("updating", updating);
  }

  function findMapRouteInTree(tree, panelId, wantedNodePath, wantedLayerId) {
    var result = null;
    function matchesMap(node, nodePath) {
      if (!node || typeof node !== "object" || node.type !== "map" || num(node.version, 1) < 2) return false;
      if (wantedNodePath && nodePath !== wantedNodePath) return false;
      if (wantedLayerId) {
        var ls = Array.isArray(node.layers) ? node.layers : [];
        return ls.some(function (l) { return l && l.id === wantedLayerId; });
      }
      return true;
    }
    function walk(node, nodePath, uiActions) {
      if (result || !node || typeof node !== "object") return;
      if (Array.isArray(node)) {
        for (var ai = 0; ai < node.length; ai++) walk(node[ai], nodePath + "." + ai, uiActions);
        return;
      }
      if (matchesMap(node, nodePath)) {
        result = { nodePath: nodePath, uiActions: uiActions };
        return;
      }
      if (node.type === "collapse" && Array.isArray(node.children)) {
        var nextAct = uiActions.concat([[panelId + "/" + nodePath, true]]);
        for (var ci = 0; ci < node.children.length; ci++) walk(node.children[ci], nodePath + ".c." + ci, nextAct);
        return;
      }
      if (Array.isArray(node.tabs)) {
        for (var ti = 0; ti < node.tabs.length; ti++) {
          var tab = node.tabs[ti];
          if (!tab || typeof tab !== "object") continue;
          var tabAct = uiActions.concat([[panelId + "/" + nodePath, ti]]);
          var tabPath = nodePath + ".t" + ti;
          if (matchesMap(tab, tabPath)) { result = { nodePath: tabPath, uiActions: tabAct }; return; }
          if (Array.isArray(tab.children)) {
            for (var tci = 0; tci < tab.children.length; tci++) walk(tab.children[tci], tabPath + "." + tci, tabAct);
          }
          if (tab.content) walk(tab.content, tabPath + ".content", tabAct);
          if (result) return;
        }
      }
      if (Array.isArray(node.children)) {
        for (var i = 0; i < node.children.length; i++) walk(node.children[i], nodePath + "." + i, uiActions);
      }
    }
    walk(tree, "r", []);
    return result;
  }

  function cssEsc(id) {
    return typeof CSS !== "undefined" && CSS.escape ? CSS.escape(id) : String(id).replace(/"/g, '\\"');
  }

  function prepareMapPanelForTarget(panelId, nodePath, layerId) {
    if (!current || !Array.isArray(current.panels)) return null;
    var panel = null, route = null;
    if (panelId) {
      panel = current.panels.filter(function (p) { return p.id === panelId && p.type === "COMPONENT"; })[0] || null;
      if (panel) {
        var treeP = parseComponent(panel);
        if (treeP) route = findMapRouteInTree(treeP, panel.id, nodePath, layerId) || findMapRouteInTree(treeP, panel.id, nodePath, "");
      }
    } else {
      for (var i = 0; i < current.panels.length; i++) {
        var cand = current.panels[i];
        if (cand.type !== "COMPONENT") continue;
        var treeC = parseComponent(cand);
        if (!treeC) continue;
        var r = findMapRouteInTree(treeC, cand.id, nodePath, layerId);
        if (r) { panel = cand; route = r; break; }
      }
    }
    if (!panel) return null;
    if (panel.collapsed) {
      panel.collapsed = false;
      var panelDom = document.querySelector('[data-key="' + cssEsc(panel.id) + '"]');
      if (panelDom) panelDom.classList.remove("collapsed");
      post({ type: "collapse", panelId: panel.id, collapsed: false });
    }
    if (route && route.uiActions.length) {
      var uiChanged = false;
      route.uiActions.forEach(function (pair) {
        if (ui[pair[0]] !== pair[1]) { ui[pair[0]] = pair[1]; uiChanged = true; }
      });
      if (uiChanged) rerenderPanel(panel.id);
    }
    return { panel: panel, route: route };
  }

  function openMapTarget(panelId, layerId, returnCrumb) {
    var prep = prepareMapPanelForTarget(panelId || "", "", layerId || "");
    if (!prep || !window.rkBoardMap || typeof window.rkBoardMap.openTarget !== "function") return false;
    return window.rkBoardMap.openTarget(prep.panel.id, layerId || "", returnCrumb || null);
  }

  function startMapEdit(panelId, nodePath, layerId) {
    var prep = prepareMapPanelForTarget(panelId || "", nodePath || "", layerId || "");
    if (!prep || !window.rkBoardMapEditor || typeof window.rkBoardMapEditor.startEdit !== "function") return false;
    var targetPath = nodePath || (prep.route && prep.route.nodePath) || "";
    var panelDom = document.querySelector('[data-key="' + cssEsc(prep.panel.id) + '"]');
    if (panelDom && typeof panelDom.scrollIntoView === "function") panelDom.scrollIntoView({ behavior: "smooth", block: "center" });
    return window.rkBoardMapEditor.startEdit(prep.panel.id, targetPath, layerId || "");
  }

  var PULL_BLOCK_SELECTOR = "canvas, iframe, input, textarea, select, [contenteditable], .rk-map, .rk-map2, [data-rk-nodrag]";

  function canPullDownAt(clientX, clientY) {
    if (!current || (current.mode !== "tray" && current.mode !== "focus")) return false;
    if (window.rkBoardMapEditor && typeof window.rkBoardMapEditor.isAnyEditing === "function" && window.rkBoardMapEditor.isAnyEditing()) {
      return false;
    }
    if (document.querySelector && document.querySelector(".rk-map2.editing")) return false;
    if (hasActiveSelection()) return false;
    var rootScrollTop = (document.scrollingElement && document.scrollingElement.scrollTop) ||
      (document.documentElement && document.documentElement.scrollTop) ||
      (document.body && document.body.scrollTop) || 0;
    if (rootScrollTop > 1 || (window.scrollY || 0) > 1) return false;
    if (typeof document.elementFromPoint !== "function") return false;
    var x = Number(clientX);
    var y = Number(clientY);
    if (!isFinite(x) || !isFinite(y)) return false;
    var target = document.elementFromPoint(x, y);
    if (!target) return false;
    if (target.closest && target.closest(PULL_BLOCK_SELECTOR)) return false;
    var cur = target;
    while (cur && cur !== document.body && cur !== document.documentElement) {
      if (cur.scrollTop > 1 && cur.scrollHeight > cur.clientHeight + 1) {
        var oy = "";
        if (typeof window.getComputedStyle === "function") {
          try { oy = window.getComputedStyle(cur).overflowY || ""; } catch (e) { oy = ""; }
        }
        if (!oy || oy === "auto" || oy === "scroll" || oy === "overlay") return false;
      }
      cur = cur.parentElement;
    }
    return true;
  }

  window.rkBoard = {
    render: render,
    setPaused: setPaused,
    setUpdating: setUpdating,
    focusEntity: focusEntityInMap,
    openMapTarget: openMapTarget,
    startMapEdit: startMapEdit,
    canPullDownAt: canPullDownAt,
    showPanel: function (panelId) {
      var node = document.querySelector('[data-key="' + CSS.escape(panelId) + '"]');
      if (node && node.classList.contains("rk-dock-auto")) node = node.firstElementChild;
      if (!node || !node.getClientRects().length || document.querySelector(".rk-map2.editing")) return false;
      node.scrollIntoView({ block: current.mode === "dock" ? "nearest" : "start", inline: "nearest" });
      return true;
    },
    handleMapEditorBack: function () {
      return !!(window.rkBoardMapEditor && window.rkBoardMapEditor.handleBack());
    },
    onMapSaveResult: function (res) {
      if (window.rkBoardMapEditor && typeof window.rkBoardMapEditor.onSaveResult === "function") {
        return window.rkBoardMapEditor.onSaveResult(res);
      }
      return false;
    },
    // Exposed strictly for pure Node/JS unit tests (never contains token or host refs)
    _testHelpers: Object.freeze({
      get: get,
      interp: interp,
      safeCss: safeCss,
      buildStatePatchForPath: buildStatePatchForPath,
      hasWideNode: hasWideNode,
      canPullDownAt: canPullDownAt
    })
  };

  document.addEventListener("click", function (e) {
    var a = e.target && e.target.closest ? e.target.closest("a[href]") : null;
    if (a) { e.preventDefault(); post({ type: "openLink", url: a.getAttribute("href") }); }
  }, true);

  // ---------- main-frame blank double tap (dock -> openFocus, focus -> close, tray -> closeTray) ----------
  var tapDown = null;
  var lastFocusBlankTap = null;
  function hasActiveSelection() {
    var s = window.getSelection && window.getSelection();
    return !!(s && String(s).trim().length > 0);
  }
  function isInteractiveTarget(t) {
    if (!t || !t.closest) return false;
    var sel = extraInteractiveSelectors.length
      ? BASE_INTERACTIVE_SELECTOR + ", " + extraInteractiveSelectors.join(", ")
      : BASE_INTERACTIVE_SELECTOR;
    return !!t.closest(sel);
  }
  document.addEventListener("pointerdown", function (e) {
    if (!current || !e.isPrimary) { tapDown = null; lastFocusBlankTap = null; return; }
    if (current.mode === "focus" || current.mode === "tray") {
      if (isInteractiveTarget(e.target) || hasActiveSelection()) { tapDown = null; lastFocusBlankTap = null; return; }
      tapDown = { mode: current.mode, id: e.pointerId, x: e.clientX, y: e.clientY, t: Date.now() };
    } else if (current.mode === "dock") {
      if (isDockInteractive() && (isInteractiveTarget(e.target) || hasActiveSelection())) { tapDown = null; lastFocusBlankTap = null; return; }
      tapDown = { mode: "dock", id: e.pointerId, x: e.clientX, y: e.clientY, t: Date.now() };
    } else {
      tapDown = null;
    }
  }, false);
  document.addEventListener("pointercancel", function () { tapDown = null; lastFocusBlankTap = null; }, false);
  document.addEventListener("pointerup", function (e) {
    if (!tapDown || e.pointerId !== tapDown.id) return;
    var d = tapDown;
    tapDown = null;
    if (!current || current.mode !== d.mode) { lastFocusBlankTap = null; return; }
    var now = Date.now();
    var dock = d.mode === "dock";
    if (dock ? isDockInteractive() && (isInteractiveTarget(e.target) || hasActiveSelection()) : isInteractiveTarget(e.target) || hasActiveSelection()) { lastFocusBlankTap = null; return; }
    if (now - d.t > 450 || Math.hypot(e.clientX - d.x, e.clientY - d.y) > (dock ? 10 : 14)) { lastFocusBlankTap = null; return; }
    if (lastFocusBlankTap && (now - lastFocusBlankTap.t) <= 320 && Math.hypot(e.clientX - lastFocusBlankTap.x, e.clientY - lastFocusBlankTap.y) <= 48) {
      lastFocusBlankTap = null;
      post({ type: dock ? "openFocus" : d.mode === "tray" ? "closeTray" : "close" });
    } else {
      lastFocusBlankTap = { x: e.clientX, y: e.clientY, t: now };
    }
  }, false);
})();
