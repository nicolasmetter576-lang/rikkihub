/*
 * Offline vector icon symbol table engine (`core-map-v1` + user-imported packs).
 * Receives validated stripped pack JSON from the host via window.rkBoardIcons.loadPacks(packs),
 * enforces a client-side geometry whitelist (defense-in-depth), and builds <symbol> nodes strictly
 * with createElementNS + setAttribute (zero innerHTML).
 */
(function () {
  "use strict";

  var SVG_NS = "http://www.w3.org/2000/svg";
  var DEFAULT_PACK = "core-map-v1";
  var ALLOWED_TAGS = { path: 1, circle: 1, rect: 1, line: 1, polyline: 1, polygon: 1, ellipse: 1 };
  var GEOM_ATTRS = {
    path: { d: 1 },
    circle: { cx: 1, cy: 1, r: 1 },
    ellipse: { cx: 1, cy: 1, rx: 1, ry: 1 },
    rect: { x: 1, y: 1, width: 1, height: 1, rx: 1, ry: 1 },
    line: { x1: 1, y1: 1, x2: 1, y2: 1 },
    polyline: { points: 1 },
    polygon: { points: 1 }
  };
  var STYLE_ATTR_MAP = {
    fill: "fill",
    stroke: "stroke",
    strokeWidth: "stroke-width",
    opacity: "opacity",
    fillOpacity: "fill-opacity",
    strokeOpacity: "stroke-opacity",
    strokeDasharray: "stroke-dasharray",
    strokeLinecap: "stroke-linecap",
    strokeLinejoin: "stroke-linejoin",
    fillRule: "fill-rule"
  };
  var PATH_D_RE = /^[MmLlHhVvCcSsQqTtAaZz0-9.,\s+-]+$/;
  var POINTS_RE = /^\s*-?\d+(?:\.\d+)?(?:[\s,]+-?\d+(?:\.\d+)?){3,255}\s*$/;
  var COLOR_RE = /^(?:none|currentColor|var\(--rk-[a-z0-9-]+\)|#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8}))$/;
  var DASH_RE = /^\d+(?:\.\d+)?(?:[\s,]+\d+(?:\.\d+)?){0,7}$/;

  var ALIASES = {
    hero: "unit_self", player: "unit_self", self: "unit_self",
    ally: "unit_ally", partner: "unit_ally",
    npc: "unit_person", person: "unit_person", char: "unit_person", character: "unit_person",
    npc_medic: "unit_medic", medic: "unit_medic", doctor: "unit_medic",
    npc_guard: "unit_guard", guard: "unit_guard", police: "unit_guard",
    npc_merchant: "unit_vendor", merchant: "unit_vendor", vendor: "unit_vendor",
    npc_scholar: "unit_scholar", scholar: "unit_scholar", analyst: "unit_scholar",
    enemy: "unit_rival", hostile: "unit_rival", boss: "unit_rival", rival: "unit_rival",
    mystery: "unit_unknown", unknown: "unit_unknown",
    house: "place_building", home: "place_building", room: "place_building", building: "place_building",
    town: "place_settlement", city: "place_settlement", village: "place_settlement",
    hospital: "place_clinic", clinic: "place_clinic",
    shop: "place_store", store: "place_store", market: "place_store",
    stairs_up: "place_stairs_up", up: "place_stairs_up",
    stairs_down: "place_stairs_down", down: "place_stairs_down",
    door: "place_door", exit: "place_door", entrance: "place_door",
    forest: "place_woods", park: "place_woods", tree: "place_woods",
    mountain: "place_terrain", hill: "place_terrain",
    water: "place_water", river: "place_water", lake: "place_water",
    chest: "obj_box", crate: "obj_box", box: "obj_box",
    bag: "obj_bag", key: "obj_key", card: "obj_key", pass: "obj_key",
    clue_doc: "obj_document", doc: "obj_document", document: "obj_document", letter: "obj_document",
    book: "obj_book", clue_magnify: "obj_magnifier", clue: "obj_magnifier", search: "obj_magnifier",
    potion: "obj_medkit", medkit: "obj_medkit", heal: "obj_medkit",
    phone: "obj_device", terminal: "obj_device", radio: "obj_device", camera: "obj_camera",
    quest: "sig_star", star: "sig_star", goal: "sig_star", target: "sig_target",
    alert: "sig_alert", warn: "sig_alert", danger: "sig_danger", hazard: "sig_danger", skull: "sig_danger",
    fire: "sig_heat", flame: "sig_heat", portal: "sig_link", warp: "sig_link", link: "sig_link",
    clock: "sig_clock", timer: "sig_clock", lock: "sig_lock"
  };

  var packs = Object.create(null);
  var mountedSymbols = Object.create(null);

  function hasOwn(obj, key) {
    return !!(obj && Object.prototype.hasOwnProperty.call(obj, key));
  }

  function symbolIdOf(packId, iconId) {
    return "rk-ico-" + packId.length + "-" + packId + "-" + iconId;
  }

  function ensureDefsRoot() {
    var root = document.getElementById("rk-icon-defs");
    if (!root) {
      root = document.createElementNS(SVG_NS, "svg");
      root.setAttribute("id", "rk-icon-defs");
      root.setAttribute("aria-hidden", "true");
      root.style.display = "none";
      var defs = document.createElementNS(SVG_NS, "defs");
      root.appendChild(defs);
      (document.body || document.documentElement).appendChild(root);
    }
    return root.firstChild;
  }

  function loadPacks(rawPacks) {
    if (!rawPacks || typeof rawPacks !== "object") return;
    packs = Object.create(null);
    mountedSymbols = Object.create(null);
    var oldRoot = typeof document !== "undefined" && document.getElementById ? document.getElementById("rk-icon-defs") : null;
    if (oldRoot && oldRoot.firstChild && oldRoot.firstChild.replaceChildren) oldRoot.firstChild.replaceChildren();
    Object.keys(rawPacks).forEach(function (packId) {
      if (!/^[a-z0-9][a-z0-9_-]{1,39}$/.test(packId)) return;
      var p = rawPacks[packId];
      if (!p || typeof p !== "object" || !p.icons || typeof p.icons !== "object") return;
      var cleanIcons = Object.create(null);
      var iconIds = Object.keys(p.icons);
      for (var i = 0; i < iconIds.length; i++) {
        var iid = iconIds[i];
        if (!hasOwn(p.icons, iid)) continue;
        var raw = p.icons[iid];
        if (!raw || typeof raw !== "object") continue;
        cleanIcons[iid] = {
          category: typeof raw.category === "string" ? raw.category : "",
          labelZh: typeof raw.labelZh === "string" ? raw.labelZh : "",
          labelEn: typeof raw.labelEn === "string" ? raw.labelEn : "",
          badge: typeof raw.badge === "string" ? raw.badge : "",
          color: typeof raw.color === "string" ? raw.color : "",
          shapes: Array.isArray(raw.shapes) ? raw.shapes : []
        };
      }
      packs[packId] = {
        id: packId,
        name: typeof p.name === "string" && p.name.trim() ? p.name.trim() : packId,
        viewBox: typeof p.viewBox === "string" ? p.viewBox : "0 0 24 24",
        defaultStrokeWidth: isFinite(Number(p.defaultStrokeWidth)) ? Number(p.defaultStrokeWidth) : 1.75,
        icons: cleanIcons
      };
    });
  }

  function resolveRef(ref, defaultPack) {
    if (!ref || typeof ref !== "string") return null;
    var s = ref.trim();
    if (!s) return null;
    var slash = s.indexOf("/");
    var packId = slash > 0 ? s.slice(0, slash) : (defaultPack || DEFAULT_PACK);
    var iconId = slash > 0 ? s.slice(slash + 1) : s;
    if (hasOwn(packs, packId) && hasOwn(packs[packId].icons, iconId)) {
      return { packId: packId, iconId: iconId, pack: packs[packId], icon: packs[packId].icons[iconId] };
    }
    var mapped = ALIASES[iconId.toLowerCase()];
    if (mapped && hasOwn(packs, DEFAULT_PACK) && hasOwn(packs[DEFAULT_PACK].icons, mapped)) {
      return { packId: DEFAULT_PACK, iconId: mapped, pack: packs[DEFAULT_PACK], icon: packs[DEFAULT_PACK].icons[mapped] };
    }
    return null;
  }

  function buildShapeEl(shape, defaultStrokeWidth) {
    if (!shape || typeof shape !== "object") return null;
    var tag = typeof shape.tag === "string" ? shape.tag.toLowerCase() : "";
    if (!hasOwn(ALLOWED_TAGS, tag)) return null;
    var el = document.createElementNS(SVG_NS, tag);
    var allowedGeom = GEOM_ATTRS[tag];
    var keys = Object.keys(shape);
    for (var i = 0; i < keys.length; i++) {
      var k = keys[i];
      if (k === "tag") continue;
      var v = shape[k];
      if (hasOwn(allowedGeom, k)) {
        if (k === "d") {
          if (typeof v !== "string" || !v.length || v.length > 4096 || !PATH_D_RE.test(v)) return null;
          el.setAttribute("d", v);
        } else if (k === "points") {
          if (typeof v !== "string" || !POINTS_RE.test(v)) return null;
          el.setAttribute("points", v);
        } else {
          var n = Number(v);
          if (!isFinite(n) || n < -512 || n > 768) return null;
          el.setAttribute(k, String(n));
        }
      } else if (hasOwn(STYLE_ATTR_MAP, k)) {
        var svgAttr = STYLE_ATTR_MAP[k];
        if (k === "fill" || k === "stroke") {
          if (typeof v !== "string" || !COLOR_RE.test(v.trim())) return null;
          el.setAttribute(svgAttr, v.trim());
        } else if (k === "strokeDasharray") {
          if (typeof v !== "string" || !DASH_RE.test(v.trim())) return null;
          el.setAttribute(svgAttr, v.trim());
        } else if (k === "strokeLinecap" || k === "strokeLinejoin" || k === "fillRule") {
          if (typeof v !== "string" || !/^(?:round|butt|square|miter|bevel|nonzero|evenodd)$/.test(v)) return null;
          el.setAttribute(svgAttr, v);
        } else {
          var sn = Number(v);
          if (!isFinite(sn) || sn < 0 || sn > 8) return null;
          el.setAttribute(svgAttr, String(sn));
        }
      }
    }
    if (!el.hasAttribute("fill")) el.setAttribute("fill", "none");
    if (!el.hasAttribute("stroke")) el.setAttribute("stroke", "currentColor");
    if (!el.hasAttribute("stroke-width") && el.getAttribute("stroke") !== "none") {
      el.setAttribute("stroke-width", String(defaultStrokeWidth));
    }
    if (!el.hasAttribute("stroke-linecap")) el.setAttribute("stroke-linecap", "round");
    if (!el.hasAttribute("stroke-linejoin")) el.setAttribute("stroke-linejoin", "round");
    return el;
  }

  function ensureSymbol(resolved) {
    var sid = symbolIdOf(resolved.packId, resolved.iconId);
    if (mountedSymbols[sid]) return sid;
    var defs = ensureDefsRoot();
    if (!defs) return null;
    var sym = document.createElementNS(SVG_NS, "symbol");
    sym.setAttribute("id", sid);
    sym.setAttribute("viewBox", resolved.pack.viewBox);
    var shapes = Array.isArray(resolved.icon.shapes) ? resolved.icon.shapes : [];
    for (var i = 0; i < shapes.length && i < 32; i++) {
      var child = buildShapeEl(shapes[i], resolved.pack.defaultStrokeWidth);
      if (child) sym.appendChild(child);
    }
    defs.appendChild(sym);
    mountedSymbols[sid] = true;
    return sid;
  }

  function renderSvg(ref, opts) {
    var resolved = resolveRef(ref, opts && opts.defaultPack);
    if (!resolved) return null;
    var sid = ensureSymbol(resolved);
    if (!sid) return null;
    var svg = document.createElementNS(SVG_NS, "svg");
    svg.setAttribute("class", "rk-ico" + (opts && opts.className ? " " + opts.className : ""));
    svg.setAttribute("viewBox", resolved.pack.viewBox);
    svg.setAttribute("aria-hidden", "true");
    if (opts && opts.size) {
      svg.style.width = opts.size + "px";
      svg.style.height = opts.size + "px";
    }
    if (opts && opts.color) {
      svg.style.color = opts.color;
    } else if (resolved.icon.color && !(opts && opts.inheritColor)) {
      svg.style.color = resolved.icon.color;
    }
    var use = document.createElementNS(SVG_NS, "use");
    use.setAttribute("href", "#" + sid);
    svg.appendChild(use);
    return svg;
  }

  function hasIcon(ref, defaultPack) {
    return !!resolveRef(ref, defaultPack);
  }

  function listPacks() {
    var ids = Object.keys(packs);
    var out = [];
    for (var i = 0; i < ids.length; i++) {
      var pid = ids[i];
      var p = packs[pid];
      if (!p) continue;
      out.push({
        id: p.id,
        name: p.name,
        count: Object.keys(p.icons).length
      });
    }
    return out;
  }

  function listIcons(packId, category) {
    var pids;
    if (packId && packId !== "all") {
      pids = hasOwn(packs, packId) ? [String(packId)] : [];
    } else {
      pids = Object.keys(packs);
    }
    var wantCat = category && category !== "all" ? String(category).toLowerCase() : "";
    var out = [];
    for (var i = 0; i < pids.length; i++) {
      var pid = pids[i];
      var p = packs[pid];
      if (!p || !p.icons) continue;
      var iconIds = Object.keys(p.icons);
      for (var j = 0; j < iconIds.length; j++) {
        var iid = iconIds[j];
        var ico = p.icons[iid];
        if (!ico) continue;
        if (wantCat && String(ico.category || "").toLowerCase() !== wantCat) continue;
        out.push({
          packId: pid,
          id: iid,
          ref: pid + "/" + iid,
          category: ico.category,
          labelZh: ico.labelZh,
          labelEn: ico.labelEn,
          color: ico.color
        });
      }
    }
    return out;
  }

  window.rkBoardIcons = Object.freeze({
    loadPacks: loadPacks,
    resolveRef: resolveRef,
    renderSvg: renderSvg,
    hasIcon: hasIcon,
    listPacks: listPacks,
    listIcons: listIcons
  });
})();
