/*
 * 360dp visual map editor for RikkiHub v2 maps (`square`, `hex`, and `free`).
 * Strict ES5, zero innerHTML, zero backdrop-filter, zero long-press.
 * Coordinates with board-map.js (single unified gesture controller + live <g class="rk-map2-preview">)
 * and board.js (DOM freeze while editing, host MapEditSave / ExportMap / MapEditorState bridge).
 */
(function () {
  "use strict";

  var MAX_UNDO = 50;
  var MAX_UNDO_BYTES = 2 * 1024 * 1024;
  var MAX_VECTORS = 160;
  var MAX_VECTOR_POINTS = 64;
  var MAX_FOG_SHAPES = 120;
  var MAX_ZONES = 48;

  var FILL_LIST = [
    ["surface-low", "浅底", "Light"], ["surface-2", "次底", "Surface"], ["accent-soft", "主题", "Accent"],
    ["info-soft", "水域", "Water"], ["ok-soft", "植被", "Flora"], ["warn-soft", "沙/警", "Sand/Warn"],
    ["danger-soft", "禁区", "Danger"], ["muted-soft", "灰影", "Muted"]
  ];
  var PATTERN_LIST = [
    ["solid", "纯色", "Solid"], ["tile", "瓷砖", "Tile"], ["wood", "木板", "Wood"], ["water", "水纹", "Water"],
    ["foliage", "树叶", "Foliage"], ["dots", "点阵", "Dots"], ["hatch", "斜纹", "Hatch"], ["crosshatch", "网格", "Cross"],
    ["stairs", "阶梯", "Stairs"], ["shadow", "阴影", "Shadow"]
  ];
  var EDGE_LIST = [
    ["wall_thick", "粗墙", "Thick"], ["wall", "墙", "Wall"], ["wall_half", "矮墙", "Half wall"],
    ["door_open", "开门", "Open door"], ["door_closed", "关门", "Door"], ["door_locked", "锁门", "Locked"],
    ["glass", "玻璃", "Glass"], ["fence", "栅栏", "Fence"], ["river_bank", "河岸", "Bank"],
    ["dashed", "虚线", "Dashed"], ["dotted", "点线", "Dotted"], ["hidden", "隐边", "Hidden"]
  ];
  var FREE_BORDER_LIST = [
    ["", "无边", "No border"], ["wall", "墙", "Wall"], ["wall_thick", "粗墙", "Thick"], ["wall_half", "矮墙", "Half wall"],
    ["river_bank", "河岸", "Bank"], ["fence", "栅栏", "Fence"], ["dashed", "虚线", "Dashed"], ["dotted", "点线", "Dotted"]
  ];
  var FREE_LINE_PRESETS = [
    ["wall", "墙", "Wall"], ["wall_thick", "粗墙", "Thick"], ["river_bank", "河道", "River"],
    ["fence", "栅栏", "Fence"], ["dashed", "虚线", "Dashed"], ["dotted", "点线", "Dotted"],
    ["door_open", "开门", "Open door"], ["door_closed", "关门", "Door"], ["door_locked", "锁门", "Locked"]
  ];
  var FOG_RADII = [["小", 28, "S"], ["中", 56, "M"], ["大", 96, "L"]];
  var ICON_CATS = [["all", "全部", "All"], ["unit", "人物", "People"], ["place", "地点", "Place"], ["object", "物品", "Item"], ["signal", "信号", "Signal"]];

  var sessions = Object.create(null); // "panelId/nodePath" -> session
  var pageId = Math.random().toString(36).slice(2);
  var seq = 0;

  function geo() { return window.rkBoardMap && window.rkBoardMap.geo; }
  function isZh(api) {
    var done = api && typeof api.label === "function" ? api.label("done", "完成") : "完成";
    return /[\u4e00-\u9fff]/.test(String(done || ""));
  }
  function tr(api, zh, en) { return isZh(api) ? zh : en; }
  function clamp(v, lo, hi) { return Math.max(lo, Math.min(hi, v)); }
  function numOr(v, fb) { var n = Number(v); return isFinite(n) ? n : fb; }
  function fixed(n) { return Math.round(n * 100) / 100; }
  function own(o, k) {
    return !!(o && typeof o === "object" && k !== "__proto__" && k !== "constructor" && k !== "prototype" &&
      Object.prototype.hasOwnProperty.call(o, k));
  }
  function clone(v) {
    if (v == null || typeof v !== "object") return v;
    try { return JSON.parse(JSON.stringify(v)); } catch (e) { return v; }
  }
  function sessionKey(panelId, nodePath) { return String(panelId) + "/" + String(nodePath); }

  function utf8Bytes(str) {
    var s = String(str || ""), bytes = 0;
    for (var i = 0; i < s.length; i++) {
      var c = s.charCodeAt(i);
      if (c < 0x80) bytes += 1;
      else if (c < 0x800) bytes += 2;
      else if (c >= 0xd800 && c <= 0xdbff) { bytes += 4; i++; }
      else bytes += 3;
    }
    return bytes;
  }

  function stripFogObj(layer) {
    var copy = clone(layer || {});
    delete copy.fog;
    return copy;
  }

  function sanitizeId(prefix) {
    return prefix + "_" + Date.now().toString(36).slice(-4) + "_" + (++seq);
  }

  function createDraft(opts) {
    var baseLayer = clone(opts.layer || {});
    var grid = geo().parseGrid(baseLayer);
    var baseUnits = opts.units || { markers: [], paths: [], current: null };
    return {
      active: true,
      sessionId: "ed_" + pageId + "_" + Date.now().toString(36) + "_" + (++seq),
      boardId: opts.api && typeof opts.api.getBoardId === "function" ? opts.api.getBoardId() : (opts.boardId || ""),
      baseRevisionId: opts.api && typeof opts.api.getRevisionId === "function" ? opts.api.getRevisionId() : (opts.baseRevisionId || null),
      panelId: opts.panelId,
      nodePath: opts.nodePath,
      layerId: opts.layerId,
      baseLayer: clone(baseLayer),
      draftLayer: clone(baseLayer),
      conversionGrid: null,
      conversionPrompt: null,
      baseTerrainLocked: !!(opts.node && opts.node.terrainLocked === true),
      terrainLocked: !!(opts.node && opts.node.terrainLocked === true),
      baseCurrent: baseUnits.current != null ? String(baseUnits.current) : null,
      current: undefined, // undefined = unchanged; "" = clear; string = id or tempId
      unitPatches: Object.create(null), // id -> { field: val }
      unitCreates: [],                  // [{ tempId, layer, ... }]
      unitRemoves: Object.create(null), // id -> true
      tool: grid.free ? "shape" : "paint",
      sub: {
        paintMode: "cell",       // cell | rect | erase
        fill: "accent-soft",
        pattern: "solid",
        edgeMode: "preset",      // preset | erase
        edgePreset: "wall",
        diagonalMode: false,
        markerMode: "drag",      // drag | place
        zoneMode: grid.free ? "rect" : "rect", // rect | poly | delete | fog_reveal | fog_cover
        shapeMode: "rect",       // poly | rect | circle | delete
        shapeBorder: "wall",
        lineMode: "bezier",      // bezier | polyline | erase
        linePreset: "wall",
        fogRadius: 56
      },
      selectedMarkerId: null,
      pendingPoly: [],
      undo: [],
      redo: [],
      dirty: false,
      saving: false,
      pendingSaveRequestId: null,
      confirmCancel: false,
      conflict: null,
      errorMsg: "",
      infoMsg: "",
      gridPopover: false,
      scaleInput: null,
      markerDialog: null,
      iconPickerOpen: false,
      iconPackId: "all",
      iconCat: "all",
      zonePrompt: null,
      _rulesCache: null
    };
  }

  function snapshotSlice(draft, convertedFrom) {
    var json = JSON.stringify({
      draftLayer: draft.draftLayer,
      conversionGrid: draft.conversionGrid,
      terrainLocked: draft.terrainLocked,
      unitPatches: draft.unitPatches,
      unitCreates: draft.unitCreates,
      unitRemoves: draft.unitRemoves,
      current: draft.current === undefined ? null : { v: draft.current },
      selectedMarkerId: draft.selectedMarkerId
    });
    return { json: json, bytes: utf8Bytes(json), convertedFrom: convertedFrom };
  }

  function restoreSlice(draft, snap) {
    var obj = JSON.parse(snap.json);
    draft.draftLayer = obj.draftLayer;
    draft.conversionGrid = obj.conversionGrid;
    draft.conversionPrompt = null;
    draft.infoMsg = "";
    draft.errorMsg = "";
    draft.scaleInput = null;
    draft.terrainLocked = !!obj.terrainLocked;
    draft.unitPatches = Object.assign(Object.create(null), obj.unitPatches || {});
    draft.unitCreates = Array.isArray(obj.unitCreates) ? obj.unitCreates : [];
    draft.unitRemoves = Object.assign(Object.create(null), obj.unitRemoves || {});
    draft.current = obj.current && typeof obj.current === "object" ? obj.current.v : undefined;
    draft.selectedMarkerId = obj.selectedMarkerId || null;
    draft._rulesCache = null;
    var g = geo().parseGrid(draft.draftLayer);
    if (g.free && (draft.tool === "paint" || draft.tool === "edge")) draft.tool = "shape";
    if (!g.free && (draft.tool === "shape" || draft.tool === "line")) draft.tool = "paint";
  }

  function totalStackBytes(list) {
    var sum = 0;
    for (var i = 0; i < list.length; i++) sum += list[i].bytes || 0;
    return sum;
  }

  function enforceUndoCap(draft) {
    while (draft.undo.length > MAX_UNDO) draft.undo.shift();
    while ((draft.undo.length > 0 || draft.redo.length > 0) && (totalStackBytes(draft.undo) + totalStackBytes(draft.redo)) > MAX_UNDO_BYTES) {
      if (draft.redo.length > 0) draft.redo.shift();
      else draft.undo.shift();
    }
  }

  function pushUndo(draft, convertedFrom) {
    draft.undo.push(snapshotSlice(draft, convertedFrom));
    draft.redo = [];
    enforceUndoCap(draft);
  }

  function undo(draft) {
    if (draft.scaleInput) {
      draft.scaleInput = null;
      return true;
    }
    if (!draft.undo.length) return false;
    var snap = draft.undo.pop();
    draft.redo.push(snapshotSlice(draft, snap.convertedFrom));
    restoreSlice(draft, snap);
    draft.pendingPoly = [];
    draft.zonePrompt = null;
    draft.markerDialog = null;
    draft.confirmCancel = false;
    computeDirtyFlags(draft);
    enforceUndoCap(draft);
    return true;
  }

  function redo(draft) {
    if (!draft.redo.length) return false;
    var snap = draft.redo.pop();
    draft.undo.push(snapshotSlice(draft, snap.convertedFrom));
    restoreSlice(draft, snap);
    draft.pendingPoly = [];
    draft.zonePrompt = null;
    draft.markerDialog = null;
    draft.confirmCancel = false;
    computeDirtyFlags(draft);
    enforceUndoCap(draft);
    return true;
  }

  function computeDirtyFlags(draft) {
    var terrainChanged = JSON.stringify(stripFogObj(draft.draftLayer)) !== JSON.stringify(stripFogObj(draft.baseLayer));
    var fogChanged = JSON.stringify(draft.draftLayer.fog || null) !== JSON.stringify(draft.baseLayer.fog || null);
    var terrainLockedChanged = draft.terrainLocked !== draft.baseTerrainLocked;
    var patchIds = Object.keys(draft.unitPatches).filter(function (id) {
      return !draft.unitRemoves[id] && Object.keys(draft.unitPatches[id] || {}).length > 0;
    });
    var removeIds = Object.keys(draft.unitRemoves).filter(function (id) { return !!draft.unitRemoves[id]; });
    var unitsChanged = patchIds.length > 0 || draft.unitCreates.length > 0 || removeIds.length > 0;
    var currentChanged = draft.current !== undefined && (draft.current || "") !== (draft.baseCurrent || "");
    draft.dirty = terrainChanged || fogChanged || terrainLockedChanged || unitsChanged || currentChanged;
    return {
      terrainChanged: terrainChanged,
      fogChanged: fogChanged,
      terrainLockedChanged: terrainLockedChanged,
      unitsChanged: unitsChanged,
      currentChanged: currentChanged,
      dirty: draft.dirty
    };
  }

  function rulesOnlyRaster(draft, grid) {
    var rules = Array.isArray(draft.draftLayer.rules) ? draft.draftLayer.rules : [];
    var sig = grid.cols + "x" + grid.rows + "|" + (grid.hex ? "h" : "s") + "|" + JSON.stringify(rules);
    if (draft._rulesCache && draft._rulesCache.sig === sig) return draft._rulesCache.raster;
    var r = geo().rasterize(grid, { cols: draft.draftLayer.cols, rows: draft.draftLayer.rows, grid: draft.draftLayer.grid, rules: rules });
    draft._rulesCache = { sig: sig, raster: r };
    return r;
  }

  function applyPaintCell(draft, grid, c, r, fill, pattern) {
    if (c < 0 || c >= grid.cols || r < 0 || r >= grid.rows) return;
    if (!draft.draftLayer.cells || typeof draft.draftLayer.cells !== "object") draft.draftLayer.cells = {};
    var ck = c + "," + r;
    var prev = draft.draftLayer.cells[ck];
    var next = (prev && typeof prev === "object" && !Array.isArray(prev)) ? Object.assign({}, prev) : {};
    if (fill) next.fill = fill;
    if (pattern) next.pattern = pattern;
    draft.draftLayer.cells[ck] = next;
  }

  /** Smart sparse erase (10-20 ③): literal `null` if painted by rules, else delete key. */
  function applyEraseCell(draft, grid, c, r) {
    if (c < 0 || c >= grid.cols || r < 0 || r >= grid.rows) return;
    if (!draft.draftLayer.cells || typeof draft.draftLayer.cells !== "object") draft.draftLayer.cells = {};
    var ck = c + "," + r;
    var base = rulesOnlyRaster(draft, grid);
    if (own(base.cells, ck)) draft.draftLayer.cells[ck] = null;
    else delete draft.draftLayer.cells[ck];
  }

  function applyPaintEdge(draft, grid, edgeKey, preset) {
    var nk = geo().normalizeEdgeKey(grid, edgeKey);
    if (!nk) return;
    if (!draft.draftLayer.edges || typeof draft.draftLayer.edges !== "object") draft.draftLayer.edges = {};
    draft.draftLayer.edges[nk] = { preset: preset };
  }

  /** Smart sparse edge erase (10-20 ③): literal `null` if drawn by rules, else delete key. */
  function applyEraseEdge(draft, grid, edgeKey) {
    var nk = geo().normalizeEdgeKey(grid, edgeKey);
    if (!nk) return;
    if (!draft.draftLayer.edges || typeof draft.draftLayer.edges !== "object") draft.draftLayer.edges = {};
    var base = rulesOnlyRaster(draft, grid);
    if (own(base.edges, nk)) draft.draftLayer.edges[nk] = null;
    else delete draft.draftLayer.edges[nk];
  }

  function mergeMarkersForDraft(draft, baseMarkers) {
    var out = [];
    var list = Array.isArray(baseMarkers) ? baseMarkers : [];
    for (var i = 0; i < list.length; i++) {
      var m = list[i];
      if (!m || m.id == null) continue;
      var id = String(m.id);
      if (draft.unitRemoves[id]) continue;
      var patch = draft.unitPatches[id];
      if (patch && typeof patch === "object") {
        var merged = clone(m);
        Object.keys(patch).forEach(function (k) {
          if (patch[k] === null) delete merged[k];
          else merged[k] = clone(patch[k]);
        });
        out.push(merged);
      } else {
        out.push(m);
      }
    }
    for (var j = 0; j < draft.unitCreates.length; j++) {
      var c = draft.unitCreates[j];
      out.push(Object.assign({}, clone(c), { id: c.tempId }));
    }
    return out;
  }

  function findCreateIndex(draft, tempId) {
    for (var i = 0; i < draft.unitCreates.length; i++) {
      if (draft.unitCreates[i].tempId === tempId) return i;
    }
    return -1;
  }

  function applyMarkerCreate(draft, markerFields) {
    var tempId = markerFields.tempId || sanitizeId("tmp");
    var entry = Object.assign({ tempId: tempId, layer: draft.layerId }, clone(markerFields));
    entry.tempId = tempId;
    entry.layer = entry.layer || draft.layerId;
    delete entry.id;
    draft.unitCreates.push(entry);
    return tempId;
  }

  function applyMarkerPatch(draft, id, fields) {
    var ci = findCreateIndex(draft, id);
    if (ci >= 0) {
      var target = draft.unitCreates[ci];
      Object.keys(fields).forEach(function (k) {
        if (k === "id" || k === "tempId") return;
        if (fields[k] === null) delete target[k];
        else target[k] = clone(fields[k]);
      });
      return;
    }
    if (!draft.unitPatches[id]) draft.unitPatches[id] = {};
    Object.keys(fields).forEach(function (k) {
      if (k === "id") return;
      draft.unitPatches[id][k] = clone(fields[k]);
    });
  }

  function applyMarkerRemove(draft, id) {
    var ci = findCreateIndex(draft, id);
    if (ci >= 0) {
      draft.unitCreates.splice(ci, 1);
    } else {
      draft.unitRemoves[id] = true;
      delete draft.unitPatches[id];
    }
    if (draft.current === id) draft.current = "";
    if (draft.selectedMarkerId === id) draft.selectedMarkerId = null;
  }

  function applyGridFogStroke(draft, grid, cellsMap, revealMode) {
    var fog = (draft.draftLayer.fog && typeof draft.draftLayer.fog === "object")
      ? clone(draft.draftLayer.fog)
      : { enabled: true, defaultHidden: true, revealedRects: [], revealedCells: [] };
    fog.enabled = true;
    var defHide = fog.defaultHidden !== false;
    var exceptions = Object.create(null);
    for (var r = 0; r < grid.rows; r++) {
      for (var c = 0; c < grid.cols; c++) {
        var ck = c + "," + r;
        var curRev = geo().isCellRevealed(grid, fog, c, r);
        var nextRev = cellsMap[ck] ? !!revealMode : curRev;
        if (defHide ? nextRev : !nextRev) exceptions[ck] = true;
      }
    }
    draft.draftLayer.fog = geo().packGridFog(grid, exceptions, defHide, true);
  }

  function mapText(api, key, zh, en) {
    var fallback = tr(api, zh, en);
    return api ? api.label(key, fallback) : fallback;
  }

  function gridContentSize(grid) {
    var size = geo().canvasSize(grid);
    var w = size[0] - grid.pad[0] - grid.pad[2], h = size[1] - grid.pad[1] - grid.pad[3];
    var scale = Math.min(1, 2400 / Math.max(w, h));
    return { width: Math.max(120, fixed(w * scale)), height: Math.max(120, fixed(h * scale)), scale: scale };
  }

  function fitGridToWorld(layer, world) {
    var g = geo().parseGrid(layer), size = gridContentSize(g);
    if (size.width === world.worldWidth && size.height === world.worldHeight) return size.scale;
    var pitch = g.cellSize + g.gap, radius = pitch / Math.sqrt(3);
    var cols = (world.worldWidth + g.gap) / pitch;
    var rows = (world.worldHeight + g.gap) / (g.cellHeight + g.gap);
    if (g.hex) {
      cols = g.pointy ? world.worldWidth / pitch - 0.5 : (world.worldWidth / radius - 0.5) / 1.5;
      rows = g.pointy ? (world.worldHeight / radius - 0.5) / 1.5 : world.worldHeight / pitch - 0.5;
    }
    layer.cols = size.scale === 1 && size.width === world.worldWidth ? g.cols : Math.max(Math.round(cols), 2);
    layer.rows = size.scale === 1 && size.height === world.worldHeight ? g.rows : Math.max(Math.round(rows), 2);
    if (layer.cols > 80 || layer.rows > 80 || layer.cols * layer.rows > 3600) return null;
    return 1;
  }

  function cellFits(g, cell) {
    return cell && cell[0] >= 0 && cell[0] < g.cols && cell[1] >= 0 && cell[1] < g.rows &&
      cell[0] % 1 === 0 && cell[1] % 1 === 0;
  }

  function worldCenter(g, cell, scale) {
    var p = geo().cellCenter(g, cell[0], cell[1]);
    return [fixed((p[0] - g.pad[0]) * scale), fixed((p[1] - g.pad[1]) * scale)];
  }

  function convertZone(z, grid, toFree, scale, changes) {
    if (!z || typeof z !== "object") return null;
    var cells, rect, polygon, circle;
    if (toFree) {
      cells = geo().selectCells(grid, z);
      if (!cells || !cells.length) return null;
      if (Array.isArray(z.cells)) {
        if (!z.cells.every(function (c) { return cellFits(grid, geo().parsePoint(c)); })) return null;
      } else if (z.from || z.to) {
        if (!cellFits(grid, geo().parsePoint(z.from)) || !cellFits(grid, geo().parsePoint(z.to))) return null;
      }
    } else {
      polygon = z.polygon || z.points;
      circle = geo().parseCircle(z);
      rect = geo().parseRectBounds(z);
      if (polygon) {
        if (!Array.isArray(polygon) || polygon.length < 3 || polygon.length > MAX_VECTOR_POINTS) return null;
        var pts = geo().parsePoints(polygon);
        if (pts.length !== polygon.length) return null;
      } else if (!circle && !rect) return null;
      cells = [];
      for (var r = 0; r < grid.rows; r++) {
        for (var c = 0; c < grid.cols; c++) {
          var pt = worldCenter(grid, [c, r], scale);
          if (polygon ? geo().pointInPolygon(pts, pt[0], pt[1]) : geo().pointInFreeZone(z, pt[0], pt[1])) {
            cells.push([c, r]);
          }
        }
      }
      if (!cells.length) { changes.noCenter = true; return null; }
    }

    var x0 = grid.cols, x1 = -1, y0 = grid.rows, y1 = -1;
    var left = Infinity, top = Infinity, right = -Infinity, bottom = -Infinity;
    var halfW = grid.hex && !grid.pointy ? grid.cellSize / Math.sqrt(3) : grid.cellSize / 2;
    var halfH = grid.hex && grid.pointy ? grid.cellSize / Math.sqrt(3) : grid.cellHeight / 2;
    cells.forEach(function (cell) {
      x0 = Math.min(x0, cell[0]); x1 = Math.max(x1, cell[0]);
      y0 = Math.min(y0, cell[1]); y1 = Math.max(y1, cell[1]);
      var ctr = geo().cellCenter(grid, cell[0], cell[1]);
      var x = ctr[0] - grid.pad[0], y = ctr[1] - grid.pad[1];
      left = Math.min(left, x - halfW); right = Math.max(right, x + halfW);
      top = Math.min(top, y - halfH); bottom = Math.max(bottom, y + halfH);
    });
    var bounds = [left, top, right, bottom].map(function (v) { return fixed(v * scale); });
    var dense = cells.length === (x1 - x0 + 1) * (y1 - y0 + 1);
    var out = Object.assign({}, z);
    delete out.cells; delete out.disk; delete out.rect;
    delete out.polygon; delete out.points; delete out.circle;
    if (circle) { delete out.center; delete out.radius; delete out.r; }
    delete out.from; delete out.to;
    if (toFree) {
      if (!dense || grid.hex) changes.box = true;
      out.x = bounds[0]; out.y = bounds[1];
      out.width = fixed(bounds[2] - bounds[0]); out.height = fixed(bounds[3] - bounds[1]);
    } else {
      if (grid.hex || polygon || circle || !dense || rect.some(function (v, i) { return fixed(v) !== bounds[i]; })) {
        changes.centers = true;
      }
      delete out.x; delete out.y; delete out.width; delete out.height;
      if (dense) { out.from = [x0, y0]; out.to = [x1, y1]; }
      else out.cells = cells;
    }
    return out;
  }

  // Derive the preview from the latest visible paths. The host converts the full store at commit time.
  function previewPaths(draft, units, firstLayerId, changes) {
    if (!draft.conversionGrid) return units.paths;
    var grid = geo().parseGrid(draft.conversionGrid), target = geo().parseGrid(draft.draftLayer);
    var source = geo().parseGrid(draft.baseLayer), scale = draft.conversionGrid.worldScale;
    var onLayer = Object.create(null);
    units.markers.forEach(function (m) {
      if ((m.layer != null ? m.layer : firstLayerId) === draft.layerId) onLayer[m.id] = true;
    });
    var result = [];
    for (var i = 0; i < units.paths.length; i++) {
      var path = units.paths[i];
      if (!path || draft.unitRemoves[path.from] || draft.unitRemoves[path.to]) continue;
      if (!onLayer[path.from] || !Array.isArray(path.via)) { result.push(path); continue; }
      if (path.via.length > MAX_VECTOR_POINTS) return null;
      var via = [];
      for (var j = 0; j < path.via.length; j++) {
        var p = geo().parsePoint(path.via[j]);
        if (!p) return null;
        var cell = p;
        if (!target.free) {
          if (p[0] < 0 || p[1] < 0 || p[0] > source.worldWidth || p[1] > source.worldHeight) return null;
          cell = geo().pointToCell(grid, p[0] / scale + grid.pad[0], p[1] / scale + grid.pad[1]);
          cell[0] = clamp(cell[0], 0, grid.cols - 1);
          cell[1] = clamp(cell[1], 0, grid.rows - 1);
        }
        if (!cellFits(grid, cell)) return null;
        var world = worldCenter(grid, cell, scale);
        if (target.free) {
          if (world[0] > target.worldWidth || world[1] > target.worldHeight) return null;
          via.push(world);
        } else {
          if (!cellFits(target, cell)) return null;
          if (changes && (fixed(p[0]) !== world[0] || fixed(p[1]) !== world[1])) changes.snap = true;
          via.push(cell);
        }
      }
      result.push(Object.assign({}, path, { via: via }));
    }
    return result;
  }

  function convertGridMode(draft, targetType, baseMarkers, firstLayerId, api, context) {
    var oldGrid = geo().parseGrid(draft.draftLayer);
    var curType = oldGrid.free ? "free" : (oldGrid.hex ? "hex" : "square");
    if (curType === targetType) return false;
    var previous = draft.undo[draft.undo.length - 1];
    if (previous && previous.convertedFrom === targetType) {
      var pendingScale = draft.scaleInput;
      pushUndo(draft, curType);
      restoreSlice(draft, previous);
      draft.scaleInput = pendingScale;
      draft.pendingPoly = [];
      return true;
    }
    var layer = clone(draft.draftLayer);
    layer.grid = Object.assign({}, layer.grid, { type: targetType });
    var toFree = targetType === "free", basis = draft.conversionGrid, patches = [];
    if (oldGrid.free !== toFree) {
      var changes = {}, scale;
      var fog = layer.fog;
      if (fog && ["revealedRects", "hiddenRects", "revealedCells", "hiddenCells", "revealedPolygons", "revealedCircles", "shapes"]
          .some(function (key) { return fog[key] && fog[key].length; })) {
        draft.errorMsg = mapText(api, "mapConvertFog", "无法保留现有迷雾范围，地图未变。", "Cannot preserve fog coverage. Map unchanged.");
        return false;
      }
      if (toFree) {
        var size = gridContentSize(oldGrid);
        scale = size.scale;
        layer.worldBounds = { width: size.width, height: size.height };
        if (!Array.isArray(layer.vectors)) layer.vectors = [];
        if (layer.grid.snapSubdiv == null) layer.grid.snapSubdiv = 2;
      } else {
        scale = fitGridToWorld(layer, oldGrid);
        if (!scale) {
          draft.errorMsg = mapText(api, "mapConvertGridLimit", "网格超过 80 行、80 列或 3600 格，请增大格距后再试。", "Grid exceeds 80 rows, 80 columns or 3600 cells. Increase grid spacing.");
          return false;
        }
      }
      var newGrid = geo().parseGrid(layer), g = toFree ? oldGrid : newGrid;
      var zones = layer.zones || [];
      for (var i = 0; i < zones.length; i++) {
        var z = convertZone(zones[i], g, toFree, scale, changes);
        if (!z) {
          var name = zones[i] && (zones[i].label || zones[i].id) || String(i + 1);
          draft.errorMsg = name + " · " + (changes.noCenter
            ? mapText(api, "mapConvertNoCenter", "区域内没有格心，请减小格距后再试。", "No cell center falls inside this zone. Reduce grid spacing.")
            : mapText(api, "mapConvertZoneError", "区域坐标无效或超限，地图未变。", "Invalid or excessive zone coordinates. Map unchanged."));
          return false;
        }
        zones[i] = z;
      }

      var merged = mergeMarkersForDraft(draft, baseMarkers);
      for (var j = 0; j < merged.length; j++) {
        var m = merged[j];
        if ((m.layer != null ? m.layer : firstLayerId) !== draft.layerId) continue;
        var pt = geo().markerPoint(oldGrid, m);
        var x = pt[0] - oldGrid.pad[0], y = pt[1] - oldGrid.pad[1];
        var fields = null;
        if (toFree) {
          x *= scale; y *= scale;
          if (fixed(x) >= 0 && fixed(x) <= newGrid.worldWidth && fixed(y) >= 0 && fixed(y) <= newGrid.worldHeight) {
            fields = { x: fixed(x), y: fixed(y), col: null, row: null, offsetX: null, offsetY: null };
          }
        } else {
          var gx = x / scale, gy = y / scale;
          var cell = geo().pointToCell(g, gx + g.pad[0], gy + g.pad[1]);
          cell[0] = clamp(cell[0], 0, g.cols - 1);
          cell[1] = clamp(cell[1], 0, g.rows - 1);
          var center = geo().cellCenter(g, cell[0], cell[1]);
          var ox = (gx + g.pad[0] - center[0]) / (g.hex ? g.cellSize + g.gap : g.cellSize);
          var oy = (gy + g.pad[1] - center[1]) / (g.hex ? g.cellSize + g.gap : g.cellHeight);
          if (x >= 0 && x <= oldGrid.worldWidth && y >= 0 && y <= oldGrid.worldHeight) {
            // Keep the editor's cell snap for positions outside the supported offset range.
            var snap = Math.abs(ox) > 0.45 || Math.abs(oy) > 0.45;
            fields = { col: cell[0], row: cell[1], x: null, y: null,
              offsetX: snap || fixed((center[0] - g.pad[0]) * scale) === fixed(x) ? null : ox,
              offsetY: snap || fixed((center[1] - g.pad[1]) * scale) === fixed(y) ? null : oy };
          }
        }
        if (!fields) {
          draft.errorMsg = mapText(api, "mapConvertMarkerError", "标注超出地图范围，地图未变。", "Marker outside map bounds. Map unchanged.");
          return false;
        }
        patches.push({ id: m.id, fields: fields });
      }
      basis = geo().parseGrid(draft.baseLayer).free === toFree ? null : {
        cols: g.cols, rows: g.rows, worldScale: scale, grid: {
          type: g.hex ? "hex" : "square", cellSize: g.cellSize, cellHeight: g.cellHeight, cellGap: g.gap,
          hexOrientation: g.pointy ? "pointy" : "flat", hexOffset: (g.odd ? "odd-" : "even-") + (g.pointy ? "r" : "q")
        }
      };
      var candidate = Object.assign({}, draft, { draftLayer: layer, conversionGrid: basis });
      if (!previewPaths(candidate, { markers: baseMarkers, paths: context ? context.units.paths : [] }, firstLayerId, changes)) {
        draft.errorMsg = mapText(api, "mapConvertRouteError", "路线折点无效或超限，地图未变。", "Invalid or excessive route waypoints. Map unchanged.");
        return false;
      }
      var panel = context ? Object.assign({}, context.node, { layers: context.node.layers.map(function (l) {
        return l.id === draft.layerId ? layer : l;
      }) }) : layer;
      if (zones.length > MAX_ZONES || utf8Bytes(JSON.stringify(panel)) > 64 * 1024) {
        draft.errorMsg = mapText(api, "mapConvertLimit", "转换后超过 48 个区域或 64 KB 的面板上限，地图未变。", "Conversion exceeds 48 zones or the 64 KB panel limit. Map unchanged.");
        return false;
      }
      var notices = [];
      if (scale < 1 && toFree) notices.push(mapText(api, "mapConvertResize", "地图将等比缩小，最长边为 2400。", "The map will scale down proportionally to a maximum side of 2400."));
      if (changes.box) notices.push(mapText(api, "mapConvertBounds", "不规则区域将扩展为外接矩形。", "Irregular zones will expand to their bounding rectangles."));
      if (changes.centers) notices.push(mapText(api, "mapConvertCenters", "区域将按格心是否在范围内取格，轮廓会改变。", "Zones will include cells whose centers fall inside them. Outlines will change."));
      if (changes.snap) notices.push(mapText(api, "mapConvertSnap", "路线折点将吸附到格心。", "Route waypoints will snap to cell centers."));
      if (notices.length && (!context || context.confirmed !== notices.join(" "))) {
        draft.conversionPrompt = { targetType: targetType, message: notices.join(" ") };
        return false;
      }
      if (changes.snap) basis.snapWaypoints = true;
    }
    pushUndo(draft, curType);
    draft.draftLayer = layer;
    draft.conversionGrid = basis;
    patches.forEach(function (p) { applyMarkerPatch(draft, p.id, p.fields); });
    draft.tool = toFree ? "shape" : "paint";
    draft.errorMsg = "";
    draft.infoMsg = toFree ? mapText(api, "mapConvertFree", "已切换至自由画布，可撤回以恢复网格墙体与填色。", "Switched to free canvas. Undo to restore grid walls and fills.") : "";
    draft.pendingPoly = [];
    draft._rulesCache = null;
    return true;
  }

  function buildSaveRequest(draft, forceOverwrite) {
    var flags = computeDirtyFlags(draft);
    var grid = geo().parseGrid(draft.draftLayer);
    var layerOut = null;
    if (flags.terrainChanged || flags.fogChanged) {
      layerOut = clone(draft.draftLayer);
      if (!grid.free && flags.fogChanged && layerOut.fog && layerOut.fog.enabled === true) {
        var defHide = layerOut.fog.defaultHidden !== false;
        var exc = Object.create(null);
        for (var r = 0; r < grid.rows; r++) {
          for (var c = 0; c < grid.cols; c++) {
            var rev = geo().isCellRevealed(grid, layerOut.fog, c, r);
            if (defHide ? rev : !rev) exc[c + "," + r] = true;
          }
        }
        layerOut.fog = geo().packGridFog(grid, exc, defHide, true);
      }
    }
    var patches = [];
    Object.keys(draft.unitPatches).forEach(function (uid) {
      if (draft.unitRemoves[uid]) return;
      var p = draft.unitPatches[uid];
      if (p && Object.keys(p).length > 0) patches.push(Object.assign({ id: uid }, clone(p)));
    });
    var creates = draft.unitCreates.map(function (c) { return clone(c); });
    var removes = Object.keys(draft.unitRemoves).filter(function (id) { return !!draft.unitRemoves[id]; });
    var reqId = "save_" + pageId + "_" + Date.now() + "_" + (++seq);
    return {
      requestId: reqId,
      editorSessionId: draft.sessionId,
      boardId: draft.boardId,
      baseRevisionId: draft.baseRevisionId,
      panelId: draft.panelId,
      nodePath: draft.nodePath,
      layerId: draft.layerId,
      terrainChanged: flags.terrainChanged,
      fogChanged: flags.fogChanged,
      terrainLockedChanged: flags.terrainLockedChanged,
      unitsChanged: flags.unitsChanged,
      forceOverwrite: !!forceOverwrite,
      terrainLocked: draft.terrainLocked,
      layer: layerOut,
      conversionGrid: draft.conversionGrid || undefined,
      unitPatches: patches,
      unitCreates: creates,
      unitRemoves: removes,
      currentChanged: flags.currentChanged,
      current: flags.currentChanged ? (draft.current || "") : null
    };
  }

  // ---------- Session lifecycle & external API ----------
  function notifyEditorState(sess, opening) {
    if (sess && sess.api && typeof sess.api.mapEditorState === "function") {
      var d = sess.draft;
      return sess.api.mapEditorState(!!d.active, !!(d.dirty || d.scaleInput || d.zonePrompt || d.markerDialog && d.markerDialog.changed),
        d.sessionId, d.pendingSaveRequestId || "", !!opening);
    }
  }

  function closeSession(key, rerender) {
    var sess = sessions[key];
    if (!sess) return;
    sess.draft.active = false;
    delete sessions[key];
    if (sess.api) {
      sess.api.uiSet("editor", null, false);
      notifyEditorState(sess);
      if (rerender !== false) {
        var view = sess.api.uiGet("view", {});
        Object.assign(view, sess.browsePosition);
        sess.api.uiSet("view", view, true);
        if (typeof window.scrollTo === "function") window.scrollTo(0, sess.scrollTop);
      }
    }
  }

  function beginSession(opts) {
    var k = sessionKey(opts.panelId, opts.nodePath);
    if (sessions[k] && sessions[k].draft.active) return sessions[k].draft;
    var draft = createDraft(opts);
    var view = opts.api.uiGet("view", {});
    var sess = {
      key: k,
      scrollTop: window.scrollY || 0,
      browsePosition: { zoom: view.zoom, tx: view.tx, ty: view.ty, width: view.width, height: view.height },
      draft: draft,
      node: clone(opts.node || {}),
      units: clone(opts.units || { markers: [], paths: [], current: null }),
      api: opts.api,
      ctx: opts.ctx,
      live: null,
      mounted: false,
      refreshChrome: null
    };
    sessions[k] = sess;
    if (opts.api) {
      opts.api.uiSet("editor", draft, false);
      if (notifyEditorState(sess, true) === false) closeSession(k, false);
    }
    return draft;
  }

  function getRenderState(panelId, nodePath, node, units) {
    var sess = sessions[sessionKey(panelId, nodePath)];
    if (!sess || !sess.draft || !sess.draft.active) return null;
    if (units) sess.units = units;
    var merged = mergeMarkersForDraft(sess.draft, sess.units.markers);
    var cur = sess.draft.current !== undefined ? (sess.draft.current || null) : sess.units.current;
    return {
      layerId: sess.draft.layerId,
      draftLayer: sess.draft.draftLayer,
      previewPlayer: sess.draft.previewPlayer,
      markers: merged,
      paths: previewPaths(sess.draft, sess.units, node.layers[0].id) || [],
      current: cur,
      selectedMarkerId: sess.draft.selectedMarkerId
    };
  }

  function isEditing(panelId, nodePath) {
    if (nodePath != null) {
      var s = sessions[sessionKey(panelId, nodePath)];
      return !!(s && s.draft && s.draft.active);
    }
    var keys = Object.keys(sessions);
    for (var i = 0; i < keys.length; i++) {
      var sess = sessions[keys[i]];
      if (sess && sess.draft && sess.draft.active && sess.draft.panelId === panelId) return true;
    }
    return false;
  }

  function isAnyEditing() {
    var keys = Object.keys(sessions);
    for (var i = 0; i < keys.length; i++) {
      if (sessions[keys[i]] && sessions[keys[i]].draft && sessions[keys[i]].draft.active) return true;
    }
    return false;
  }

  function firstActiveSession() {
    var keys = Object.keys(sessions);
    for (var i = 0; i < keys.length; i++) {
      if (sessions[keys[i]] && sessions[keys[i]].draft && sessions[keys[i]].draft.active) return sessions[keys[i]];
    }
    return null;
  }

  function startEdit(panelId, nodePath, layerId) {
    if (typeof document === "undefined" || typeof document.querySelectorAll !== "function") return false;
    var maps = document.querySelectorAll(".rk-map2[data-panel-id]");
    var target = null;
    for (var i = 0; i < maps.length; i++) {
      var m = maps[i];
      if (panelId && m.dataset.panelId !== panelId) continue;
      if (nodePath && m.dataset.nodePath !== nodePath) continue;
      target = m;
      break;
    }
    if (!target && panelId) {
      for (var j = 0; j < maps.length; j++) {
        if (maps[j].dataset.panelId === panelId) { target = maps[j]; break; }
      }
    }
    if (!target || typeof target._startEdit !== "function") return false;
    return !!target._startEdit(layerId || "");
  }

  function handleBack() {
    var sess = firstActiveSession();
    if (!sess) return false;
    var d = sess.draft;
    if (d.saving) return true;
    if (d.previewPlayer) {
      d.previewPlayer = false;
      sess.refreshAll();
      return true;
    }
    if (d.conversionPrompt) {
      d.conversionPrompt = null;
      if (sess.refreshChrome) sess.refreshChrome();
      return true;
    }
    if (d.iconPickerOpen) { d.iconPickerOpen = false; if (sess.refreshChrome) sess.refreshChrome(); return true; }
    if (d.gridPopover || d.markerDialog || d.zonePrompt) {
      if ((d.markerDialog || d.zonePrompt) && !sess.commitProperties()) return true;
      d.gridPopover = false;
      if (sess.refreshChrome) sess.refreshChrome();
      return true;
    }
    if (d.pendingPoly && d.pendingPoly.length > 0) {
      d.pendingPoly = [];
      if (sess.clearPreview) sess.clearPreview();
      if (sess.refreshChrome) sess.refreshChrome();
      return true;
    }
    if (d.conflict || d.errorMsg) {
      d.conflict = null; d.errorMsg = "";
      if (sess.refreshChrome) sess.refreshChrome();
      return true;
    }
    if (d.dirty || d.scaleInput) {
      d.confirmCancel = true;
      if (sess.refreshChrome) sess.refreshChrome();
      return true;
    }
    closeSession(sess.key, true);
    return true;
  }

  // An evaluateJavascript callback can be lost after applying the result. Re-delivery must
  // acknowledge the original editor without dismissing a newer draft or repeating a write.
  var receivedResults = [];
  function onSaveResult(res) {
    if (!res || !res.requestId || !res.editorSessionId) return false;
    var receipt = JSON.stringify([res.editorSessionId, res.requestId]);
    if (receivedResults.indexOf(receipt) >= 0) return true;
    var keys = Object.keys(sessions), sess = null;
    for (var i = 0; i < keys.length; i++) {
      var s = sessions[keys[i]];
      if (s.draft.active && s.draft.saving && s.draft.pendingSaveRequestId === res.requestId &&
          s.draft.sessionId === res.editorSessionId) { sess = s; break; }
    }
    if (!sess) return false;
    receivedResults.push(receipt);
    if (receivedResults.length > 32) receivedResults.shift();
    var d = sess.draft;
    d.saving = false;
    d.pendingSaveRequestId = null;
    if (res.status === "ok") {
      closeSession(sess.key, true);
    } else if (res.status === "confirmGridSnap" && d.conversionGrid) {
      d.conversionPrompt = { save: true, message: sess.api.label("mapConvertSaveSnap",
        tr(sess.api, "有些坐标需要吸附到格心。继续保存？", "Some coordinates must snap to cell centers. Save changes?")) };
      if (sess.refreshChrome) sess.refreshChrome();
    } else if (res.status === "conflict") {
      d.conflict = { message: res.message || tr(sess.api, "该地图已被其他修订修改，是否强制覆盖？", "Map changed in another revision. Overwrite?") };
      d.errorMsg = "";
      if (sess.refreshChrome) sess.refreshChrome();
    } else {
      d.errorMsg = res.message || tr(sess.api, "保存失败", "Save failed");
      d.conflict = null;
      if (sess.refreshChrome) sess.refreshChrome();
    }
    if (d.active) notifyEditorState(sess);
    return true;
  }

  function invalidateFogDrafts() {
    // Editors retain a snapshot of every layer, and the panel DOM is reused while any of its
    // maps is being edited. Retire affected panels together before rebuilding their contents.
    var panels = Object.create(null);
    function fogged(layer) { return !!(layer && layer.fog && layer.fog.enabled === true); }
    Object.keys(sessions).forEach(function (key) {
      var sess = sessions[key], d = sess.draft;
      var panel = panels[d.panelId] || (panels[d.panelId] = { keys: [], api: sess.api, fog: false });
      panel.keys.push(key);
      if (fogged(d.draftLayer) || fogged(d.baseLayer) ||
          (Array.isArray(sess.node.layers) && sess.node.layers.some(fogged))) panel.fog = true;
    });
    Object.keys(panels).forEach(function (id) {
      var panel = panels[id];
      if (panel.fog) panel.keys.forEach(function (key) { closeSession(key, false); });
      // Rebuild unedited siblings from the newly filtered payload, retaining unrelated drafts.
      if (panel.api) panel.api.uiSet("view", panel.api.uiGet("view", {}), true);
    });
  }

  function resetAll() {
    var keys = Object.keys(sessions).slice();
    for (var i = 0; i < keys.length; i++) closeSession(keys[i], false);
  }

  function syncHostContext(panelId, state, revisionId) {
    var keys = Object.keys(sessions);
    for (var i = 0; i < keys.length; i++) {
      var sess = sessions[keys[i]];
      if (!sess || !sess.draft || !sess.draft.active || sess.draft.panelId !== panelId) continue;
      if (sess.ctx) sess.ctx.state = state || {};
      var store = state && state._map_units && own(state._map_units, panelId) ? state._map_units[panelId] : null;
      function pickBound(bindKey, key) {
        if (sess.node && sess.node[bindKey] && sess.api) return sess.api.scope(sess.ctx, sess.node[bindKey]);
        return store && typeof store === "object" ? store[key] : undefined;
      }
      var markers = pickBound("markersBind", "markers"), paths = pickBound("pathsBind", "paths");
      sess.units = {
        markers: Array.isArray(markers) ? markers.filter(function (m) { return m && typeof m === "object" && m.id != null; }) : [],
        paths: Array.isArray(paths) ? paths : [],
        layer: pickBound("layerBind", "layer"),
        current: pickBound("currentBind", "current")
      };
      // Refresh canvas only when no text input is focused inside the popover to keep IME undisturbed (10-14).
      var activeEl = typeof document !== "undefined" ? document.activeElement : null;
      var inputFocused = activeEl && (activeEl.tagName === "INPUT" || activeEl.tagName === "TEXTAREA" || activeEl.tagName === "SELECT");
      if (sess.live && typeof sess.live.refreshCanvas === "function" && !inputFocused) {
        var merged = mergeMarkersForDraft(sess.draft, sess.units.markers);
        var cur = sess.draft.current !== undefined ? (sess.draft.current || null) : sess.units.current;
        sess.live.refreshCanvas(sess.draft.draftLayer, merged, cur, sess.draft.selectedMarkerId,
          previewPaths(sess.draft, sess.units, sess.node.layers[0].id) || [], sess.draft.previewPlayer);
      }
    }
  }

  // ---------- SVG micro-icons ----------
  function iconSvg(api, d, size) {
    var s = api.svgEl("svg", { viewBox: "0 0 24 24", fill: "none", stroke: "currentColor", "stroke-width": 1.9, "stroke-linecap": "round", "stroke-linejoin": "round", width: size || 15, height: size || 15 });
    s.appendChild(api.svgEl("path", { d: d }));
    return s;
  }

  // ---------- Editor DOM mount & interaction controller ----------
  function mount(root, mountCtx) {
    var k = sessionKey(mountCtx.panelId, mountCtx.nodePath);
    var sess = sessions[k];
    if (!sess) return null;
    var firstMount = !sess.mounted;
    sess.mounted = true;
    sess.api = mountCtx.api;
    sess.ctx = mountCtx.ctx;
    sess.live = mountCtx.live;
    sess.node = clone(mountCtx.node || sess.node);

    var api = mountCtx.api;
    var draft = sess.draft;
    var layers = mountCtx.layers || [];
    var firstLayerId = layers[0] ? layers[0].id : draft.layerId;

    var dragMode = false;
    var topWrap = api.el("div", "rk-map2-ed-top");
    var popWrap = api.el("div", "rk-map2-ed-popwrap");
    var dockWrap = api.el("div", "rk-map2-ed-dock");
    var undoButton, redoButton, scaleNumber, scaleUnit;

    root.insertBefore(topWrap, mountCtx.live.vp);
    root.insertBefore(popWrap, mountCtx.live.vp);
    root.appendChild(dockWrap);

    function currentGrid() { return geo().parseGrid(draft.draftLayer); }
    function currentMarkers() { return mergeMarkersForDraft(draft, sess.units.markers); }
    function currentFocusId() { return draft.current !== undefined ? (draft.current || null) : sess.units.current; }

    function clearPreview() {
      var pg = mountCtx.live.previewG;
      if (pg && pg.replaceChildren) pg.replaceChildren();
      else if (pg) while (pg.firstChild) pg.removeChild(pg.firstChild);
    }
    sess.clearPreview = clearPreview;

    function refreshAll() {
      computeDirtyFlags(draft);
      notifyEditorState(sess);
      mountCtx.live.refreshCanvas(draft.draftLayer, currentMarkers(), currentFocusId(), draft.selectedMarkerId,
        previewPaths(draft, sess.units, firstLayerId) || [], draft.previewPlayer);
      renderChrome();
    }
    sess.refreshAll = refreshAll;

    function commitScale(required) {
      var input = draft.scaleInput;
      if (!input) return true;
      var pv = Number(input.perCell), uv = input.unit.trim();
      var clear = !input.badNumber && !input.perCell && !uv;
      var validNumber = !input.badNumber && isFinite(pv) && pv > 0;
      if (!clear && (!validNumber || !uv)) {
        if (required) {
          draft.gridPopover = true;
          input.showError = true;
          renderChrome();
          var target = validNumber ? scaleUnit : scaleNumber;
          if (target && target.focus) target.focus();
        }
        return false;
      }
      var prev = draft.draftLayer.scale;
      if (clear ? !!prev : !prev || Number(prev.perCell) !== pv || prev.unit !== uv) {
        pushUndo(draft);
        if (clear) delete draft.draftLayer.scale;
        else draft.draftLayer.scale = Object.assign({}, prev, { perCell: pv, unit: uv });
        computeDirtyFlags(draft);
      }
      draft.scaleInput = null;
      undoButton.disabled = !draft.undo.length;
      redoButton.disabled = !draft.redo.length;
      notifyEditorState(sess);
      return true;
    }

    function commitProperties() {
      var zone = draft.zonePrompt, dlg = draft.markerDialog;
      if (zone) {
        var list = draft.draftLayer.zones || [];
        if (list.length >= MAX_ZONES) {
          draft.errorMsg = tr(api, "区域已达 48 个，请先删除一个区域。", "Remove a zone first. The limit is 48.");
          renderChrome();
          return false;
        }
        var name = String(zone.name).trim() || tr(api, "区域", "Zone");
        if (name.length > 24) {
          draft.errorMsg = tr(api, "区域名称最多 24 个字符，请缩短后再保存。", "Shorten the zone name to 24 characters.");
          renderChrome();
          return false;
        }
        pushUndo(draft);
        var item = { id: sanitizeId("z"), label: name };
        if (zone.kind === "grid_rect") { item.from = zone.from; item.to = zone.to; }
        else if (zone.kind === "free_rect") { item.x = zone.x; item.y = zone.y; item.width = zone.width; item.height = zone.height; }
        else if (zone.kind === "poly") item.polygon = zone.points;
        list.push(item);
        draft.draftLayer.zones = list;
        draft.zonePrompt = null;
      } else if (dlg) {
        if (dlg.changed) {
          var patch = {};
          ["label", "kind", "icon", "entityId"].forEach(function (key) {
            if (dlg[key] !== dlg.original[key]) patch[key] = (key === "label" ? dlg.label.trim() : dlg[key]) || null;
          });
          if (dlg.childMap !== dlg.originalChild) patch.childMap = dlg.childMap ? dlg.childMap.slice(6) : null;
          if (Object.keys(patch).length) {
            pushUndo(draft);
            applyMarkerPatch(draft, dlg.id, patch);
          }
        }
        draft.markerDialog = null;
        draft.iconPickerOpen = false;
      } else return true;
      refreshAll();
      return true;
    }
    sess.commitProperties = commitProperties;

    function sendSave(forceOverwrite) {
      if (!draft.active || draft.saving || draft.conversionPrompt || stroke || !commitProperties() || !commitScale(true)) return;
      if (draft.pendingPoly.length) {
        draft.errorMsg = tr(api, "请先完成或取消正在绘制的线条或区域。", "Finish or cancel the open line or area before saving.");
        renderChrome();
        return;
      }
      var req = buildSaveRequest(draft, forceOverwrite);
      if (!req.terrainChanged && !req.fogChanged && !req.terrainLockedChanged &&
          !req.unitsChanged && !req.currentChanged) {
        closeSession(sess.key, true);
        return;
      }
      draft.saving = true;
      draft.pendingSaveRequestId = req.requestId;
      notifyEditorState(sess);
      draft.confirmCancel = false;
      draft.conflict = null;
      draft.errorMsg = "";
      renderChrome();
      if (typeof api.mapEditSave !== "function" || api.mapEditSave(req) === false) {
        onSaveResult({ requestId: req.requestId, editorSessionId: req.editorSessionId, status: "rejected",
          message: tr(api, "保存请求未送达，请检查地图大小后重试。", "Save request failed. Check map size and try again.") });
      }
    }

    function triggerExport() {
      if (!draft.active || !commitProperties() || !commitScale(true)) return;
      // Export terrain-only map preset JSON (zero state/units, Ruling 10-17).
      var exportNode = clone(sess.node);
      exportNode.terrainLocked = draft.terrainLocked;
      exportNode.layers = (Array.isArray(exportNode.layers) ? exportNode.layers : []).map(function (l) {
        return l && l.id === draft.layerId ? clone(draft.draftLayer) : l;
      });
      if (typeof api.exportMap === "function") {
        api.exportMap({
          editorSessionId: draft.sessionId,
          panelId: draft.panelId,
          nodePath: draft.nodePath,
          title: String(draft.draftLayer.label || draft.layerId),
          content: JSON.stringify(exportNode)
        });
      }
    }

    function renderPendingPolyPreview() {
      clearPreview();
      var pts = draft.pendingPoly;
      if (!pts || !pts.length) return;
      var g = currentGrid();
      var canvasPts = pts.map(function (p) { return [g.pad[0] + p[0], g.pad[1] + p[1]]; });
      var pg = mountCtx.live.previewG;
      if (canvasPts.length >= 2) {
        var useCurve = draft.tool === "line" && draft.sub.lineMode === "bezier";
        if (useCurve) {
          pg.appendChild(api.svgEl("path", {
            d: geo().catmullRomPathD(canvasPts, false),
            fill: "none", stroke: "var(--rk-accent)", "stroke-width": 2.2, "stroke-dasharray": "5 3"
          }));
        } else {
          pg.appendChild(api.svgEl("polyline", {
            points: canvasPts.map(function (q) { return fixed(q[0]) + "," + fixed(q[1]); }).join(" "),
            fill: "none", stroke: "var(--rk-accent)", "stroke-width": 2, "stroke-dasharray": "5 3"
          }));
        }
      }
      canvasPts.forEach(function (q, idx) {
        pg.appendChild(api.svgEl("circle", {
          cx: fixed(q[0]), cy: fixed(q[1]), r: idx === 0 ? 4.5 : 3.2,
          fill: idx === 0 ? "var(--rk-ok)" : "var(--rk-accent)", stroke: "var(--rk-bg)", "stroke-width": 1.2
        }));
      });
    }

    function finishPendingPoly() {
      var pts = draft.pendingPoly;
      if (!pts || pts.length < 2) return;
      if ((draft.tool === "shape" && draft.sub.shapeMode === "poly") || (draft.tool === "zone" && draft.sub.zoneMode === "poly")) {
        if (pts.length < 3) return;
        if (draft.tool === "zone") {
          draft.zonePrompt = { kind: "poly", points: clone(pts), name: "" };
          draft.pendingPoly = [];
          clearPreview();
          renderChrome();
          return;
        }
        if (!Array.isArray(draft.draftLayer.vectors)) draft.draftLayer.vectors = [];
        if (draft.draftLayer.vectors.length >= MAX_VECTORS) { draft.errorMsg = tr(api, "图元已达 160 上限", "Max 160 shapes reached"); renderChrome(); return; }
        pushUndo(draft);
        var vec = { id: sanitizeId("v"), kind: "polygon", points: clone(pts), fill: draft.sub.fill, zIndex: draft.draftLayer.vectors.length + 1 };
        if (draft.sub.pattern && draft.sub.pattern !== "solid") vec.pattern = draft.sub.pattern;
        if (draft.sub.shapeBorder) vec.borderPreset = draft.sub.shapeBorder;
        draft.draftLayer.vectors.push(vec);
        draft.pendingPoly = [];
        clearPreview();
        refreshAll();
        return;
      }
      if (draft.tool === "line") {
        if (!Array.isArray(draft.draftLayer.vectors)) draft.draftLayer.vectors = [];
        if (draft.draftLayer.vectors.length >= MAX_VECTORS) { draft.errorMsg = tr(api, "图元已达 160 上限", "Max 160 shapes reached"); renderChrome(); return; }
        pushUndo(draft);
        var isBz = draft.sub.lineMode === "bezier";
        var lVec = {
          id: sanitizeId("v"),
          kind: isBz ? "bezier" : "polyline",
          points: clone(pts),
          closed: false,
          borderPreset: draft.sub.linePreset,
          zIndex: draft.draftLayer.vectors.length + 1
        };
        if (draft.sub.linePreset === "river_bank") {
          lVec.strokeWidth = 10;
          lVec.pattern = "water";
          lVec.stroke = "var(--rk-info)";
        }
        draft.draftLayer.vectors.push(lVec);
        draft.pendingPoly = [];
        clearPreview();
        refreshAll();
      }
    }

    function renderTopBar() {
      topWrap.replaceChildren ? topWrap.replaceChildren() : (topWrap.children = []);
      if (draft.conversionPrompt) {
        var prompt = draft.conversionPrompt;
        var box = api.el("div", "rk-map2-ed-pop");
        box.setAttribute("role", "alert");
        box.appendChild(api.el("span", null, prompt.message));
        var actions = api.el("div", "rk-map2-ed-row");
        var cancel = api.el("button", "rk-btn ghost", api.label("cancel", tr(api, "取消", "Cancel")));
        cancel.type = "button";
        cancel.addEventListener("click", function (ev) {
          ev.stopPropagation();
          draft.conversionPrompt = null;
          renderChrome();
        });
        var confirm = api.el("button", "rk-btn", prompt.save ? api.label("done", "完成") :
          api.label("mapConvertConfirm", tr(api, "确认转换", "Convert")));
        confirm.type = "button";
        confirm.addEventListener("click", function (ev) {
          ev.stopPropagation();
          draft.conversionPrompt = null;
          if (prompt.save) {
            draft.conversionGrid.snapWaypoints = true;
            sendSave(false);
          } else {
            switchGrid(prompt.targetType, prompt.message);
          }
        });
        actions.appendChild(api.el("span", "rk-spacer"));
        actions.appendChild(cancel);
        actions.appendChild(confirm);
        box.appendChild(actions);
        topWrap.appendChild(box);
        return;
      }
      var bar = api.el("div", "rk-map2-ed-bar");
      if (draft.previewPlayer) {
        bar.appendChild(api.el("strong", "rk-grow", tr(api, "玩家所见", "Player preview")));
        var leave = api.el("button", "rk-map2-ed-done", tr(api, "回到编辑", "Back to editing"));
        leave.type = "button";
        leave.addEventListener("click", function (ev) { ev.stopPropagation(); handleBack(); });
        bar.appendChild(leave);
        topWrap.appendChild(bar);
        return;
      }

      function microBtn(title, d, onClick, opts) {
        var b = api.el("button", "rk-map2-ed-btn" + (opts && opts.on ? " on" : ""));
        b.type = "button";
        b.setAttribute("aria-label", title);
        b.title = title;
        if (draft.saving || (opts && opts.disabled)) b.disabled = true;
        b.appendChild(iconSvg(api, d, 15));
        if (opts.caption) b.appendChild(api.el("span", null, opts.caption));
        b.addEventListener("click", function (ev) { ev.stopPropagation(); if (!draft.saving) onClick(); });
        return b;
      }

      undoButton = microBtn(api.label("mapUndo", tr(api, "撤回", "Undo")), "M3 7v6h6M21 17a9 9 0 0 0-15-6.7L3 13", function () {
        if (commitProperties() && undo(draft)) refreshAll();
      }, { disabled: !draft.scaleInput && !draft.undo.length });
      bar.appendChild(undoButton);

      redoButton = microBtn(api.label("mapRedo", tr(api, "重做", "Redo")), "M21 7v6h-6M3 17a9 9 0 0 1 15-6.7L21 13", function () {
        if (commitProperties() && redo(draft)) refreshAll();
      }, { disabled: !!draft.scaleInput || !draft.redo.length });
      bar.appendChild(redoButton);

      bar.appendChild(microBtn(api.label("mapGridSettings", tr(api, "网格设置", "Grid settings")), "M4 6h16M4 12h16M4 18h16M9 4v4M15 10v4M11 16v4", function () {
        if (!commitProperties()) return;
        draft.gridPopover = !draft.gridPopover;
        renderChrome();
      }, { on: draft.gridPopover }));

      bar.appendChild(microBtn(api.label("mapTerrainLock", tr(api, "地形锁", "Terrain lock")),
        draft.terrainLocked
          ? "M7 11V7a5 5 0 0 1 10 0v4M5 11h14v10H5z"
          : "M7 11V7a5 5 0 0 1 9.9-1M5 11h14v10H5z",
        function () {
          pushUndo(draft);
          draft.terrainLocked = !draft.terrainLocked;
          refreshAll();
        }, { on: draft.terrainLocked, caption: tr(api, "地形", "Lock") }));

      bar.appendChild(microBtn(api.label("mapExport", tr(api, "导出", "Export")), "M12 3v12M7 8l5-5 5 5M5 17v2a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-2", triggerExport, { caption: tr(api, "导出", "Export") }));

      bar.appendChild(api.el("span", "rk-spacer"));

      var cancelBtn = api.el("button", "rk-map2-ed-cancel", api.label("cancel", tr(api, "取消", "Cancel")));
      cancelBtn.type = "button";
      cancelBtn.disabled = draft.saving;
      cancelBtn.addEventListener("click", function (ev) {
        ev.stopPropagation();
        handleBack();
      });

      var doneBtn = api.el("button", "rk-map2-ed-done", draft.saving ? api.label("saving", tr(api, "保存中…", "Saving…")) : api.label("done", "完成"));
      doneBtn.type = "button";
      if (draft.saving) doneBtn.disabled = true;
      doneBtn.addEventListener("click", function (ev) { ev.stopPropagation(); sendSave(false); });

      bar.appendChild(cancelBtn);
      bar.appendChild(doneBtn);
      topWrap.appendChild(bar);

      if (!draft.saving && draft.draftLayer.fog && draft.draftLayer.fog.enabled && !draft.confirmCancel) {
        var fogHint = api.el("div", "rk-map2-ed-fog");
        fogHint.appendChild(api.el("span", "rk-grow", tr(api, "编辑预览 · 斜纹是迷雾", "Editing · stripes show fog")));
        var preview = api.el("button", "rk-map2-ed-pill", tr(api, "玩家所见", "Player preview"));
        preview.type = "button";
        preview.addEventListener("click", function (ev) {
          ev.stopPropagation();
          if (!commitProperties()) return;
          draft.previewPlayer = true;
          clearPreview();
          refreshAll();
        });
        fogHint.appendChild(preview);
        topWrap.appendChild(fogHint);
      }
      if (draft.confirmCancel) {
        var cf = api.el("div", "rk-map2-ed-confirm");
        cf.appendChild(api.el("span", "rk-grow", api.label("mapDiscardConfirm", tr(api, "放弃修改？", "Discard changes?"))));
        var keepB = api.el("button", "rk-btn ghost", api.label("mapContinueEdit", tr(api, "继续", "Keep editing")));
        keepB.type = "button";
        keepB.addEventListener("click", function (ev) { ev.stopPropagation(); draft.confirmCancel = false; renderChrome(); });
        var saveB = api.el("button", "rk-btn", api.label("done", tr(api, "保存", "Save")));
        saveB.type = "button";
        saveB.addEventListener("click", function (ev) { ev.stopPropagation(); sendSave(false); });
        var dropB = api.el("button", "rk-btn danger", api.label("mapDiscard", tr(api, "放弃", "Discard")));
        dropB.type = "button";
        dropB.addEventListener("click", function (ev) { ev.stopPropagation(); if (!draft.saving) closeSession(sess.key, true); });
        cf.appendChild(dropB);
        cf.appendChild(keepB);
        cf.appendChild(saveB);
        topWrap.appendChild(cf);
      }

      if (draft.conflict) {
        var cfBar = api.el("div", "rk-map2-ed-conflict");
        cfBar.appendChild(api.el("span", "rk-grow", draft.conflict.message));
        var owB = api.el("button", "rk-btn danger", api.label("mapForceOverwrite", tr(api, "强制覆盖", "Overwrite")));
        owB.type = "button";
        owB.addEventListener("click", function (ev) { ev.stopPropagation(); sendSave(true); });
        var dismissB = api.el("button", "rk-btn ghost", api.label("cancel", tr(api, "取消", "Cancel")));
        dismissB.type = "button";
        dismissB.addEventListener("click", function (ev) { ev.stopPropagation(); draft.conflict = null; renderChrome(); });
        cfBar.appendChild(owB);
        cfBar.appendChild(dismissB);
        topWrap.appendChild(cfBar);
      }

      if (draft.errorMsg) {
        var er = api.el("div", "rk-map2-ed-notice err");
        er.appendChild(api.el("span", "rk-grow", draft.errorMsg));
        var xB = api.el("button", "rk-btn ghost", "×");
        xB.type = "button";
        xB.addEventListener("click", function (ev) { ev.stopPropagation(); draft.errorMsg = ""; renderChrome(); });
        er.appendChild(xB);
        topWrap.appendChild(er);
      } else if (draft.infoMsg) {
        var inf = api.el("div", "rk-map2-ed-notice");
        inf.appendChild(api.el("span", "rk-grow", draft.infoMsg));
        var xI = api.el("button", "rk-btn ghost", "×");
        xI.type = "button";
        xI.addEventListener("click", function (ev) { ev.stopPropagation(); draft.infoMsg = ""; renderChrome(); });
        inf.appendChild(xI);
        topWrap.appendChild(inf);
      }
    }

    function renderPopovers() {
      popWrap.replaceChildren ? popWrap.replaceChildren() : (popWrap.children = []);
      if (draft.saving || draft.conversionPrompt || draft.previewPlayer) return;
      if (draft.zonePrompt) {
        notifyEditorState(sess);
        var zp = api.el("div", "rk-map2-ed-pop");
        var row = api.el("div", "rk-map2-ed-row");
        var inp = document.createElement("input");
        inp.type = "text";
        inp.className = "rk-map2-ed-input rk-grow";
        inp.placeholder = api.label("mapZoneName", tr(api, "区域名称", "Zone name"));
        inp.value = draft.zonePrompt.name || "";
        inp.addEventListener("input", function () { if (draft.zonePrompt) draft.zonePrompt.name = inp.value; });
        var okB = api.el("button", "rk-btn", api.label("confirm", tr(api, "确定", "Confirm")));
        okB.type = "button";
        okB.addEventListener("click", function (ev) {
          ev.stopPropagation();
          commitProperties();
        });
        var noB = api.el("button", "rk-btn ghost", api.label("cancel", tr(api, "取消", "Cancel")));
        noB.type = "button";
        noB.addEventListener("click", function (ev) { ev.stopPropagation(); draft.zonePrompt = null; draft.errorMsg = ""; notifyEditorState(sess); renderChrome(); });
        row.appendChild(inp);
        row.appendChild(okB);
        row.appendChild(noB);
        zp.appendChild(row);
        popWrap.appendChild(zp);
        return;
      }

      if (draft.gridPopover) {
        popWrap.appendChild(buildGridPopover());
        return;
      }

      if (draft.markerDialog) {
        popWrap.appendChild(buildMarkerPopover());
      }
    }

    function switchGrid(targetType, confirmed) {
      if (convertGridMode(draft, targetType, sess.units.markers, firstLayerId, api,
          { units: sess.units, node: sess.node, confirmed: confirmed })) refreshAll();
      else renderChrome();
    }

    function buildGridPopover() {
      var g = currentGrid();
      var gObj = draft.draftLayer.grid || {};
      function changeGrid(fields) {
        pushUndo(draft);
        draft.draftLayer.grid = Object.assign({}, gObj, fields);
        refreshAll();
      }
      var pop = api.el("div", "rk-map2-ed-pop");
      var curType = g.free ? "free" : (g.hex ? "hex" : "square");

      // Mode switcher: square / hex / free
      var seg = api.el("div", "rk-map2-ed-seg");
      [["square", "方格", "Square"], ["hex", "六边形", "Hex"], ["free", "自由", "Free"]].forEach(function (pair) {
        var b = api.el("button", "rk-map2-ed-pill" + (curType === pair[0] ? " on" : ""), tr(api, pair[1], pair[2]));
        b.type = "button";
        b.addEventListener("click", function (ev) {
          ev.stopPropagation();
          if (curType === pair[0]) return;
          switchGrid(pair[0]);
        });
        seg.appendChild(b);
      });
      var closeP = api.el("button", "rk-map2-ed-pill", "×");
      closeP.type = "button";
      closeP.addEventListener("click", function (ev) { ev.stopPropagation(); draft.gridPopover = false; renderChrome(); });
      seg.appendChild(api.el("span", "rk-spacer"));
      seg.appendChild(closeP);
      pop.appendChild(seg);

      function stepper(labelTxt, val, step, minV, maxV, onChange) {
        var wrap = api.el("div", "rk-map2-ed-field");
        wrap.appendChild(api.el("span", "rk-map2-ed-lbl", labelTxt));
        var minus = api.el("button", "rk-map2-ed-step", "−");
        minus.type = "button";
        minus.addEventListener("click", function (ev) { ev.stopPropagation(); onChange(clamp(val - step, minV, maxV)); });
        var num = api.el("span", "rk-map2-ed-val rk-num", String(Math.round(val)));
        var plus = api.el("button", "rk-map2-ed-step", "+");
        plus.type = "button";
        plus.addEventListener("click", function (ev) { ev.stopPropagation(); onChange(clamp(val + step, minV, maxV)); });
        wrap.appendChild(minus); wrap.appendChild(num); wrap.appendChild(plus);
        return wrap;
      }

      function slider(labelTxt, val, minV, maxV, onChange) {
        var wrap = api.el("div", "rk-map2-ed-field");
        wrap.appendChild(api.el("span", "rk-map2-ed-lbl", labelTxt + " " + Math.round(val)));
        var rng = document.createElement("input");
        rng.type = "range";
        rng.min = String(minV);
        rng.max = String(maxV);
        rng.value = String(clamp(Math.round(val), minV, maxV));
        rng.className = "rk-map2-ed-range";
        rng.addEventListener("change", function () { onChange(Number(rng.value)); });
        wrap.appendChild(rng);
        return wrap;
      }

      function togglePill(labelTxt, isOn, onClick) {
        var b = api.el("button", "rk-map2-ed-pill" + (isOn ? " on" : ""), labelTxt);
        b.type = "button";
        b.addEventListener("click", function (ev) { ev.stopPropagation(); onClick(); });
        return b;
      }

      if (!g.free) {
        var r1 = api.el("div", "rk-map2-ed-row");
        r1.appendChild(stepper(tr(api, "列", "Cols"), g.cols, 1, 2, 80, function (nv) { pushUndo(draft); draft.draftLayer.cols = nv; refreshAll(); }));
        r1.appendChild(stepper(tr(api, "行", "Rows"), g.rows, 1, 2, 80, function (nv) { pushUndo(draft); draft.draftLayer.rows = nv; refreshAll(); }));
        pop.appendChild(r1);

        var r2 = api.el("div", "rk-map2-ed-row");
        r2.appendChild(slider(tr(api, "每格大小", "Cell size"), g.cellSize, 8, 96, function (nv) { changeGrid({ cellSize: nv }); }));
        r2.appendChild(slider(tr(api, "间距", "Gap"), g.gap, 0, 16, function (nv) { changeGrid({ cellGap: nv }); }));
        pop.appendChild(r2);

        var r3 = api.el("div", "rk-map2-ed-row");
        if (g.hex) {
          r3.appendChild(togglePill(tr(api, "尖顶", "Pointy"), g.pointy, function () { changeGrid({ hexOrientation: "pointy", hexOffset: "odd-r" }); }));
          r3.appendChild(togglePill(tr(api, "平顶", "Flat"), !g.pointy, function () { changeGrid({ hexOrientation: "flat", hexOffset: "odd-q" }); }));
        }
        r3.appendChild(togglePill(tr(api, "网格线", "Grid"), gObj.visible !== false, function () { changeGrid({ visible: gObj.visible === false }); }));
        r3.appendChild(togglePill(tr(api, "坐标", "Coords"), g.coordLabels, function () { changeGrid({ coordLabels: !g.coordLabels }); }));
        pop.appendChild(r3);

        // Quick presets
        var rPre = api.el("div", "rk-map2-ed-row");
        [
          ["室内 12×8", "Room 12×8", 12, 8, 32, 0],
          ["微格 32×24", "Micro 32×24", 32, 24, 12, 0],
          ["瓦片 10×8", "Tile 10×8", 10, 8, 40, 4]
        ].forEach(function (pr) {
          rPre.appendChild(togglePill(tr(api, pr[0], pr[1]), false, function () {
            pushUndo(draft);
            draft.draftLayer.cols = pr[2]; draft.draftLayer.rows = pr[3];
            draft.draftLayer.grid = Object.assign({}, gObj, { cellSize: pr[4], cellGap: pr[5] });
            refreshAll();
          }));
        });
        pop.appendChild(rPre);
      } else {
        var fr1 = api.el("div", "rk-map2-ed-row");
        fr1.appendChild(stepper(tr(api, "宽", "Width"), g.worldWidth, 40, 120, 2400, function (nv) {
          pushUndo(draft);
          draft.draftLayer.worldBounds = { width: nv, height: g.worldHeight };
          refreshAll();
        }));
        fr1.appendChild(stepper(tr(api, "高", "Height"), g.worldHeight, 40, 120, 2400, function (nv) {
          pushUndo(draft);
          draft.draftLayer.worldBounds = { width: g.worldWidth, height: nv };
          refreshAll();
        }));
        pop.appendChild(fr1);

        var fr2 = api.el("div", "rk-map2-ed-row");
        fr2.appendChild(slider(tr(api, "格距", "Step"), g.cellSize, 12, 64, function (nv) { changeGrid({ cellSize: nv }); }));
        fr2.appendChild(togglePill(tr(api, "参考格", "Ref grid"), gObj.visible !== false, function () { changeGrid({ visible: gObj.visible === false }); }));
        fr2.appendChild(togglePill(tr(api, "吸附", "Snap"), g.snap, function () { changeGrid({ snap: !g.snap }); }));
        fr2.appendChild(togglePill(tr(api, "坐标", "Coords"), g.coordLabels, function () { changeGrid({ coordLabels: !g.coordLabels }); }));
        pop.appendChild(fr2);
      }

      // Scale inputs
      var sc = draft.scaleInput || draft.draftLayer.scale || {};
      var rSc = api.el("div", "rk-map2-ed-row");
      rSc.appendChild(api.el("span", "rk-map2-ed-lbl", tr(api, "比例尺", "Scale")));
      var perIn = document.createElement("input");
      perIn.type = "number";
      perIn.step = "any";
      perIn.className = "rk-map2-ed-input small";
      perIn.value = sc.perCell != null ? String(sc.perCell) : "";
      perIn.placeholder = tr(api, "每格", "Per cell");
      var unitIn = document.createElement("input");
      unitIn.type = "text";
      unitIn.className = "rk-map2-ed-input small";
      unitIn.value = sc.unit != null ? String(sc.unit) : "";
      unitIn.placeholder = tr(api, "单位(米)", "Unit (m)");
      scaleNumber = perIn;
      scaleUnit = unitIn;
      var error;
      function readScale(ev) {
        var pending = draft.scaleInput;
        var bad = ev.target === perIn ? !!(perIn.validity && perIn.validity.badInput) : !!(pending && pending.badNumber);
        draft.scaleInput = { perCell: perIn.value, unit: unitIn.value, badNumber: bad };
        if (error) error.style.display = "none";
        if (!pending) notifyEditorState(sess);
        undoButton.disabled = false;
        redoButton.disabled = true;
      }
      [perIn, unitIn].forEach(function (field) {
        field.addEventListener("input", readScale);
        field.addEventListener("change", function (ev) { readScale(ev); commitScale(false); });
      });
      rSc.appendChild(perIn);
      rSc.appendChild(unitIn);
      pop.appendChild(rSc);
      if (draft.scaleInput && draft.scaleInput.showError) {
        error = api.el("div", "rk-map2-ed-notice err", tr(api,
          "每格请输入大于 0 的数字，并填写单位。清空两栏可移除比例尺。",
          "Enter a positive distance and a unit. Clear both fields to remove the scale."));
        pop.appendChild(error);
      }

      return pop;
    }

    function buildMarkerPopover() {
      var dlg = draft.markerDialog;
      function changeMarker(key, value) {
        dlg[key] = value;
        if (!dlg.changed) {
          dlg.changed = true;
          notifyEditorState(sess);
        }
      }
      var pop = api.el("div", "rk-map2-ed-pop");
      var head = api.el("div", "rk-map2-ed-row");
      head.appendChild(api.el("strong", "rk-map2-ed-title rk-grow", api.label("mapMarkerProps", tr(api, "标注属性", "Marker"))));
      var closeB = api.el("button", "rk-map2-ed-pill", "×");
      closeB.type = "button";
      closeB.setAttribute("aria-label", tr(api, "收起标注属性", "Close marker properties"));
      closeB.addEventListener("click", function (ev) { ev.stopPropagation(); commitProperties(); });
      head.appendChild(closeB);
      pop.appendChild(head);

      var r1 = api.el("div", "rk-map2-ed-row");
      var nameIn = document.createElement("input");
      nameIn.type = "text";
      nameIn.className = "rk-map2-ed-input rk-grow";
      nameIn.placeholder = tr(api, "名称", "Name");
      nameIn.value = dlg.label || "";
      nameIn.addEventListener("input", function () { changeMarker("label", nameIn.value); });

      var kindSel = document.createElement("select");
      kindSel.className = "rk-map2-ed-select";
      [["actor", "人物", "Actor"], ["place", "地点", "Place"], ["item", "物品", "Item"], ["event", "事件", "Event"]].forEach(function (kp) {
        var o = document.createElement("option");
        o.value = kp[0]; o.textContent = tr(api, kp[1], kp[2]);
        if ((dlg.kind || "actor") === kp[0]) o.selected = true;
        kindSel.appendChild(o);
      });
      kindSel.addEventListener("change", function () { changeMarker("kind", kindSel.value); });
      r1.appendChild(nameIn);
      r1.appendChild(kindSel);
      pop.appendChild(r1);

      var r2 = api.el("div", "rk-map2-ed-row");
      var iconBtn = api.el("button", "rk-map2-ed-pill" + (draft.iconPickerOpen ? " on" : ""));
      iconBtn.type = "button";
      var curSvg = dlg.icon ? api.renderIcon(dlg.icon, { size: 14 }) : null;
      if (curSvg) iconBtn.appendChild(curSvg);
      iconBtn.appendChild(api.el("span", null, tr(api, dlg.icon ? "换图标" : "选图标", "Icon")));
      iconBtn.addEventListener("click", function (ev) { ev.stopPropagation(); draft.iconPickerOpen = !draft.iconPickerOpen; renderChrome(); });
      r2.appendChild(iconBtn);

      var entSel = document.createElement("select");
      entSel.className = "rk-map2-ed-select rk-grow";
      var entNone = document.createElement("option");
      entNone.value = ""; entNone.textContent = tr(api, "绑定实体：无", "Entity: None");
      entSel.appendChild(entNone);
      var ents = typeof api.listEntities === "function" ? api.listEntities() : [];
      ents.forEach(function (e) {
        var o = document.createElement("option");
        o.value = e.id; o.textContent = e.name || e.id;
        if (dlg.entityId === e.id) o.selected = true;
        entSel.appendChild(o);
      });
      entSel.addEventListener("change", function () { changeMarker("entityId", entSel.value); });
      r2.appendChild(entSel);
      pop.appendChild(r2);

      var r3 = api.el("div", "rk-map2-ed-row");
      var cmSel = document.createElement("select");
      cmSel.className = "rk-map2-ed-select rk-grow";
      function childOption(value, label) {
        var o = document.createElement("option");
        o.value = value;
        o.textContent = label;
        o.selected = dlg.childMap === value;
        cmSel.appendChild(o);
      }
      childOption("", tr(api, "子地图：无", "Child map: None"));
      if (dlg.originalChild === "keep") {
        childOption("keep", tr(api, "保留原关联", "Keep link") + " (" + dlg.childLabel + ")");
      }
      layers.forEach(function (l) {
        if (l.id === draft.layerId) return;
        childOption("layer:" + l.id, tr(api, "子图: ", "Child: ") + (l.label || l.id));
      });
      cmSel.addEventListener("change", function () { changeMarker("childMap", cmSel.value); });
      r3.appendChild(cmSel);

      var isCur = currentFocusId() === dlg.id;
      var curBtn = api.el("button", "rk-map2-ed-pill" + (isCur ? " on" : ""), isCur ? tr(api, "当前焦点 ✓", "Current ✓") : tr(api, "设为焦点", "Set focus"));
      curBtn.type = "button";
      curBtn.addEventListener("click", function (ev) {
        ev.stopPropagation();
        pushUndo(draft);
        draft.current = isCur ? "" : dlg.id;
        refreshAll();
      });
      r3.appendChild(curBtn);

      var applyB = api.el("button", "rk-btn", api.label("confirm", tr(api, "应用", "Apply")));
      applyB.type = "button";
      applyB.addEventListener("click", function (ev) {
        ev.stopPropagation();
        commitProperties();
      });
      r3.appendChild(applyB);
      pop.appendChild(r3);

      // Inline Icon Picker using rkBoardIcons.listPacks / listIcons (10-20)
      if (draft.iconPickerOpen && window.rkBoardIcons && typeof window.rkBoardIcons.listIcons === "function") {
        var pkWrap = api.el("div", "rk-map2-ed-icon-picker");
        var packs = typeof window.rkBoardIcons.listPacks === "function" ? window.rkBoardIcons.listPacks() : [];
        if (packs.length > 1) {
          var pBar = api.el("div", "rk-scroll-x");
          var allP = api.el("button", "rk-map2-ed-pill" + (draft.iconPackId === "all" ? " on" : ""), tr(api, "全部包", "All packs"));
          allP.type = "button";
          allP.addEventListener("click", function (ev) { ev.stopPropagation(); draft.iconPackId = "all"; renderChrome(); });
          pBar.appendChild(allP);
          packs.forEach(function (pk) {
            var pb = api.el("button", "rk-map2-ed-pill" + (draft.iconPackId === pk.id ? " on" : ""), pk.name);
            pb.type = "button";
            pb.addEventListener("click", function (ev) { ev.stopPropagation(); draft.iconPackId = pk.id; renderChrome(); });
            pBar.appendChild(pb);
          });
          pkWrap.appendChild(pBar);
        }
        var catBar = api.el("div", "rk-scroll-x");
        ICON_CATS.forEach(function (cp) {
          var cb = api.el("button", "rk-map2-ed-pill" + (draft.iconCat === cp[0] ? " on" : ""), tr(api, cp[1], cp[2]));
          cb.type = "button";
          cb.addEventListener("click", function (ev) { ev.stopPropagation(); draft.iconCat = cp[0]; renderChrome(); });
          catBar.appendChild(cb);
        });
        var clrIco = api.el("button", "rk-map2-ed-pill", tr(api, "无图标", "None"));
        clrIco.type = "button";
        clrIco.addEventListener("click", function (ev) { ev.stopPropagation(); changeMarker("icon", ""); draft.iconPickerOpen = false; renderChrome(); });
        catBar.appendChild(clrIco);
        pkWrap.appendChild(catBar);

        var gridEl = api.el("div", "rk-map2-ed-icon-grid");
        var iconList = window.rkBoardIcons.listIcons(draft.iconPackId, draft.iconCat);
        iconList.forEach(function (item) {
          var cell = api.el("button", "rk-map2-ed-icon-cell" + (dlg.icon === item.ref ? " on" : ""));
          cell.type = "button";
          cell.title = isZh(api) ? (item.labelZh || item.labelEn || item.id) : (item.labelEn || item.labelZh || item.id);
          cell.setAttribute("aria-label", cell.title);
          cell.setAttribute("aria-pressed", String(dlg.icon === item.ref));
          var svg = api.renderIcon(item.ref, { size: 18 });
          if (svg) cell.appendChild(svg);
          cell.addEventListener("click", function (ev) {
            ev.stopPropagation();
            changeMarker("icon", item.ref);
            draft.iconPickerOpen = false;
            renderChrome();
          });
          gridEl.appendChild(cell);
        });
        pkWrap.appendChild(gridEl);
        pop.appendChild(pkWrap);
      }

      return pop;
    }

    var previousTool, previousOptions;
    function renderDock() {
      var previousOffset = previousOptions && previousTool === draft.tool ? previousOptions.scrollLeft : 0;
      dockWrap.replaceChildren ? dockWrap.replaceChildren() : (dockWrap.children = []);
      if (draft.conversionPrompt || draft.previewPlayer) return;
      var g = currentGrid();
      var sub = api.el("div", "rk-map2-ed-sub rk-scroll-x");
      var tools = api.el("div", "rk-map2-ed-options");
      var pan = api.el("button", "rk-map2-ed-pill" + (dragMode ? " on" : ""), tr(api, dragMode ? "回到绘制" : "移动地图", dragMode ? "Draw" : "Pan map"));
      pan.type = "button";
      pan.setAttribute("aria-pressed", String(dragMode));
      pan.addEventListener("click", function (ev) {
        ev.stopPropagation();
        dragMode = !dragMode;
        renderDock();
      });
      tools.appendChild(pan);
      var fit = api.el("button", "rk-map2-ed-pill", tr(api, "全图", "Fit"));
      fit.type = "button";
      fit.addEventListener("click", function (ev) { ev.stopPropagation(); mountCtx.live.fit(); });
      tools.appendChild(fit);
      var palette = null;

      function pill(txt, on, onClick, clsExtra) {
        var b = api.el("button", "rk-map2-ed-pill" + (on ? " on" : "") + (clsExtra ? " " + clsExtra : ""), txt);
        b.type = "button";
        b.disabled = draft.saving;
        b.addEventListener("click", function (ev) { ev.stopPropagation(); if (!draft.saving) onClick(); });
        sub.appendChild(b);
      }

      function swatches(curFill, onPick) {
        palette = api.el("div", "rk-map2-ed-palette");
        FILL_LIST.forEach(function (fp) {
          var sw = api.el("button", "rk-map2-ed-swatch" + (curFill === fp[0] ? " on" : ""));
          sw.type = "button";
          sw.disabled = draft.saving;
          var fl = tr(api, fp[1], fp[2]);
          sw.title = fl;
          sw.setAttribute("aria-label", fl);
          sw.setAttribute("aria-pressed", String(curFill === fp[0]));
          sw.style.background = geo().FILL_TOKENS[fp[0]] || "var(--rk-accent)";
          sw.addEventListener("click", function (ev) { ev.stopPropagation(); if (!draft.saving) onPick(fp[0]); });
          palette.appendChild(sw);
        });
      }

      function patterns(curPat, onPick) {
        PATTERN_LIST.forEach(function (pp) {
          pill(tr(api, pp[1], pp[2]), curPat === pp[0], function () { onPick(pp[0]); });
        });
      }

      if (!g.free && draft.tool === "paint") {
        pill(tr(api, "单格", "Cell"), draft.sub.paintMode === "cell", function () { draft.sub.paintMode = "cell"; renderChrome(); });
        pill(tr(api, "框选", "Box"), draft.sub.paintMode === "rect", function () { draft.sub.paintMode = "rect"; renderChrome(); });
        pill(tr(api, "橡皮", "Erase"), draft.sub.paintMode === "erase", function () { draft.sub.paintMode = "erase"; renderChrome(); });
        swatches(draft.sub.fill, function (f) { draft.sub.fill = f; if (draft.sub.paintMode === "erase") draft.sub.paintMode = "cell"; renderChrome(); });
        patterns(draft.sub.pattern, function (p) { draft.sub.pattern = p; if (draft.sub.paintMode === "erase") draft.sub.paintMode = "cell"; renderChrome(); });
      } else if (!g.free && draft.tool === "edge") {
        pill(tr(api, "还原", "Erase"), draft.sub.edgeMode === "erase", function () { draft.sub.edgeMode = "erase"; renderChrome(); });
        if (!g.hex) {
          pill(tr(api, "斜墙", "Diag"), draft.sub.diagonalMode, function () { draft.sub.diagonalMode = !draft.sub.diagonalMode; renderChrome(); });
        }
        EDGE_LIST.forEach(function (ep) {
          pill(tr(api, ep[1], ep[2]), draft.sub.edgeMode === "preset" && draft.sub.edgePreset === ep[0], function () {
            draft.sub.edgeMode = "preset"; draft.sub.edgePreset = ep[0]; renderChrome();
          });
        });
      } else if (draft.tool === "marker") {
        pill(tr(api, "拖动", "Move"), draft.sub.markerMode === "drag", function () { draft.sub.markerMode = "drag"; renderChrome(); });
        pill(tr(api, "+放置", "+Place"), draft.sub.markerMode === "place", function () { draft.sub.markerMode = "place"; renderChrome(); });
        if (draft.selectedMarkerId) {
          var selM = currentMarkers().filter(function (m) { return m.id === draft.selectedMarkerId; })[0];
          if (selM) {
            pill(tr(api, "属性", "Edit"), !!draft.markerDialog, function () {
              if (draft.markerDialog) { commitProperties(); return; }
              var child = selM.childMap;
              var panel = String((child && child.panelId) || "").trim();
              var layer = String(typeof child === "string" ? child : (child && child.layerId) || "").trim();
              var local = (!panel || panel === draft.panelId) && layer !== draft.layerId &&
                layers.some(function (l) { return l.id === layer; });
              var cm = local ? "layer:" + layer : (panel || layer ? "keep" : "");
              draft.markerDialog = {
                id: selM.id,
                label: selM.label || "",
                kind: selM.kind || "actor",
                icon: selM.icon || "",
                entityId: selM.entityId || "",
                childMap: cm,
                originalChild: cm,
                childLabel: [panel, layer].filter(Boolean).join(" / ")
              };
              draft.markerDialog.original = clone(draft.markerDialog);
              draft.gridPopover = false;
              draft.iconPickerOpen = false;
              renderChrome();
            });
            pill(tr(api, "删除", "Delete"), false, function () {
              if (!commitProperties()) return;
              pushUndo(draft);
              applyMarkerRemove(draft, selM.id);
              refreshAll();
            }, "danger");
          }
        }
      } else if (!g.free && draft.tool === "zone") {
        var fogOn = !!(draft.draftLayer.fog && draft.draftLayer.fog.enabled === true);
        pill(tr(api, "框选区", "Box"), draft.sub.zoneMode === "rect", function () { draft.sub.zoneMode = "rect"; renderChrome(); });
        pill(tr(api, "删区", "Delete"), draft.sub.zoneMode === "delete", function () { draft.sub.zoneMode = "delete"; renderChrome(); });
        pill(fogOn ? tr(api, "迷雾:开", "Fog: On") : tr(api, "迷雾:关", "Fog: Off"), fogOn, function () {
          pushUndo(draft);
          if (!draft.draftLayer.fog || typeof draft.draftLayer.fog !== "object") {
            draft.draftLayer.fog = { enabled: true, defaultHidden: true, revealedRects: [], revealedCells: [] };
          } else {
            draft.draftLayer.fog.enabled = !fogOn;
          }
          refreshAll();
        });
        pill(tr(api, "揭开", "Reveal"), draft.sub.zoneMode === "fog_reveal", function () { draft.sub.zoneMode = "fog_reveal"; renderChrome(); });
        pill(tr(api, "遮盖", "Cover"), draft.sub.zoneMode === "fog_cover", function () { draft.sub.zoneMode = "fog_cover"; renderChrome(); });
      } else if (g.free && draft.tool === "shape") {
        if (draft.pendingPoly.length > 0) {
          pill(tr(api, "撤销点", "Undo pt"), false, function () { draft.pendingPoly.pop(); renderPendingPolyPreview(); renderChrome(); });
          if (draft.pendingPoly.length >= 3) pill(tr(api, "闭合 ✓", "Close ✓"), true, finishPendingPoly);
          pill(tr(api, "取消", "Cancel"), false, function () { draft.pendingPoly = []; clearPreview(); renderChrome(); });
        }
        pill(tr(api, "多边形", "Polygon"), draft.sub.shapeMode === "poly", function () { draft.sub.shapeMode = "poly"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        pill(tr(api, "矩形", "Rect"), draft.sub.shapeMode === "rect", function () { draft.sub.shapeMode = "rect"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        pill(tr(api, "圆形", "Circle"), draft.sub.shapeMode === "circle", function () { draft.sub.shapeMode = "circle"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        pill(tr(api, "删图元", "Delete"), draft.sub.shapeMode === "delete", function () { draft.sub.shapeMode = "delete"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        swatches(draft.sub.fill, function (f) { draft.sub.fill = f; renderChrome(); });
        patterns(draft.sub.pattern, function (p) { draft.sub.pattern = p; renderChrome(); });
        FREE_BORDER_LIST.forEach(function (bp) {
          pill(tr(api, bp[1], bp[2]), draft.sub.shapeBorder === bp[0], function () { draft.sub.shapeBorder = bp[0]; renderChrome(); });
        });
      } else if (g.free && draft.tool === "line") {
        if (draft.pendingPoly.length > 0) {
          pill(tr(api, "撤销点", "Undo pt"), false, function () { draft.pendingPoly.pop(); renderPendingPolyPreview(); renderChrome(); });
          if (draft.pendingPoly.length >= 2) pill(tr(api, "完成 ✓", "Finish ✓"), true, finishPendingPoly);
          pill(tr(api, "取消", "Cancel"), false, function () { draft.pendingPoly = []; clearPreview(); renderChrome(); });
        }
        pill(tr(api, "曲线", "Curve"), draft.sub.lineMode === "bezier", function () { draft.sub.lineMode = "bezier"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        pill(tr(api, "折线墙", "Polyline"), draft.sub.lineMode === "polyline", function () { draft.sub.lineMode = "polyline"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        pill(tr(api, "橡皮", "Erase"), draft.sub.lineMode === "erase", function () { draft.sub.lineMode = "erase"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        FREE_LINE_PRESETS.forEach(function (lp) {
          pill(tr(api, lp[1], lp[2]), draft.sub.linePreset === lp[0], function () { draft.sub.linePreset = lp[0]; renderChrome(); });
        });
      } else if (g.free && draft.tool === "zone") {
        var fFogOn = !!(draft.draftLayer.fog && draft.draftLayer.fog.enabled === true);
        if (draft.pendingPoly.length > 0) {
          pill(tr(api, "撤销点", "Undo pt"), false, function () { draft.pendingPoly.pop(); renderPendingPolyPreview(); renderChrome(); });
          if (draft.pendingPoly.length >= 3) pill(tr(api, "闭合 ✓", "Close ✓"), true, finishPendingPoly);
          pill(tr(api, "取消", "Cancel"), false, function () { draft.pendingPoly = []; clearPreview(); renderChrome(); });
        }
        pill(tr(api, "多边形区", "Polygon"), draft.sub.zoneMode === "poly", function () { draft.sub.zoneMode = "poly"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        pill(tr(api, "矩形区", "Rect"), draft.sub.zoneMode === "rect", function () { draft.sub.zoneMode = "rect"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        pill(tr(api, "删区", "Delete"), draft.sub.zoneMode === "delete", function () { draft.sub.zoneMode = "delete"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        pill(fFogOn ? tr(api, "迷雾:开", "Fog: On") : tr(api, "迷雾:关", "Fog: Off"), fFogOn, function () {
          pushUndo(draft);
          if (!draft.draftLayer.fog || typeof draft.draftLayer.fog !== "object") {
            draft.draftLayer.fog = { enabled: true, defaultHidden: true, shapes: [] };
          } else {
            draft.draftLayer.fog.enabled = !fFogOn;
          }
          refreshAll();
        });
        pill(tr(api, "揭开笔", "Reveal"), draft.sub.zoneMode === "fog_reveal", function () { draft.sub.zoneMode = "fog_reveal"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        pill(tr(api, "遮盖笔", "Cover"), draft.sub.zoneMode === "fog_cover", function () { draft.sub.zoneMode = "fog_cover"; draft.pendingPoly = []; clearPreview(); renderChrome(); });
        if (draft.sub.zoneMode === "fog_reveal" || draft.sub.zoneMode === "fog_cover") {
          FOG_RADII.forEach(function (fr) {
            pill(tr(api, fr[0], fr[2]), draft.sub.fogRadius === fr[1], function () { draft.sub.fogRadius = fr[1]; renderChrome(); });
          });
        }
      }

      if (palette) tools.appendChild(palette);
      else {
        var hint = dragMode ? tr(api, "拖动地图可调整位置", "Drag to move the map") : tr(api, "双指缩放或移动", "Pinch or pan with two fingers");
        tools.appendChild(api.el("span", "rk-grow rk-ellipsis", hint));
      }
      dockWrap.appendChild(tools);
      dockWrap.appendChild(sub);
      previousTool = draft.tool;
      previousOptions = sub;
      sub.scrollLeft = previousOffset;

      // Four equal-width main tools
      var row2 = api.el("div", "rk-map2-ed-tools");
      var toolDefs = g.free
        ? [
          ["shape", tr(api, "绘图", "Shape"), "M4 6l8-3 8 5-4 11H6z"],
          ["line", tr(api, "线条", "Line"), "M4 18C8 6 16 18 20 6"],
          ["marker", tr(api, "标注", "Marker"), "M12 21s-6-5.5-6-10a6 6 0 1 1 12 0c0 4.5-6 10-6 10z"],
          ["zone", tr(api, "区域", "Zone"), "M4 4h16v16H4zM8 12h8"]
        ]
        : [
          ["paint", tr(api, "填色", "Paint"), "M19 11l-8-8-8.5 8.5a2.1 2.1 0 0 0 0 3l5 5a2.1 2.1 0 0 0 3 0L19 11z"],
          ["edge", tr(api, "边线", "Edge"), "M4 20L20 4M4 4h7M13 20h7"],
          ["marker", tr(api, "标注", "Marker"), "M12 21s-6-5.5-6-10a6 6 0 1 1 12 0c0 4.5-6 10-6 10z"],
          ["zone", tr(api, "区域", "Zone"), "M4 4h16v16H4zM4 12h16"]
        ];
      toolDefs.forEach(function (td) {
        var b = api.el("button", "rk-map2-ed-tool" + (draft.tool === td[0] ? " on" : ""));
        b.type = "button";
        b.disabled = draft.saving;
        b.appendChild(iconSvg(api, td[2], 14));
        b.appendChild(api.el("span", null, td[1]));
        b.addEventListener("click", function (ev) {
          ev.stopPropagation();
          if (draft.saving) return;
          if (draft.tool !== td[0] && !commitProperties()) return;
          dragMode = false;
          draft.tool = td[0];
          draft.pendingPoly = [];
          clearPreview();
          renderChrome();
        });
        row2.appendChild(b);
      });
      dockWrap.appendChild(row2);
    }

    function renderChrome() {
      renderTopBar();
      renderPopovers();
      renderDock();
    }
    sess.refreshChrome = renderChrome;
    renderChrome();
    if (firstMount && typeof setTimeout === "function") {
      setTimeout(function () {
        if (sess.draft.active && root && typeof root.scrollIntoView === "function") {
          root.scrollIntoView({ behavior: "smooth", block: "nearest" });
        }
      }, 60);
    }

    // ---------- Single-finger stroke state machine (fed by board-map.js unified gestures) ----------
    var stroke = null;

    function snapFreeWorld(g, canvasPt) {
      var wx = clamp(canvasPt[0] - g.pad[0], 0, g.worldWidth);
      var wy = clamp(canvasPt[1] - g.pad[1], 0, g.worldHeight);
      if (g.snap) {
        var step = g.cellSize / g.snapSubdiv;
        wx = clamp(Math.round(wx / step) * step, 0, g.worldWidth);
        wy = clamp(Math.round(wy / step) * step, 0, g.worldHeight);
      }
      return [fixed(wx), fixed(wy)];
    }

    function hitMarkerAt(g, canvasPt, ev) {
      if (ev && ev.target && ev.target.closest) {
        var uEl = ev.target.closest(".rk-map2-unit");
        if (uEl && uEl.dataset && uEl.dataset.markerId) {
          var hitByDom = currentMarkers().filter(function (m) { return m.id === uEl.dataset.markerId; })[0];
          if (hitByDom) return hitByDom;
        }
      }
      var onL = currentMarkers().filter(function (m) { return (m.layer != null ? m.layer : firstLayerId) === draft.layerId; });
      var tol = 18 / Math.max(0.5, numOr(mountCtx.live.v.zoom, 1));
      var best = null, bestD = tol;
      for (var i = 0; i < onL.length; i++) {
        var mp = geo().markerPoint(g, onL[i]);
        var d = Math.hypot(mp[0] - canvasPt[0], mp[1] - canvasPt[1]);
        if (d <= bestD) { bestD = d; best = onL[i]; }
      }
      return best;
    }

    function drawCellPreview(g, cellsMap, color) {
      clearPreview();
      var pg = mountCtx.live.previewG;
      Object.keys(cellsMap).forEach(function (ck) {
        var p = ck.split(","), c = Number(p[0]), r = Number(p[1]);
        var ctr = geo().cellCenter(g, c, r);
        pg.appendChild(api.svgEl("circle", {
          cx: fixed(ctr[0]), cy: fixed(ctr[1]), r: fixed(Math.min(g.cellSize, g.cellHeight) * 0.32),
          fill: color || "var(--rk-accent)", opacity: 0.45
        }));
      });
    }

    function drawEdgePreview(g, edgeList, color) {
      clearPreview();
      var pg = mountCtx.live.previewG, d = "";
      edgeList.forEach(function (ek) {
        var s = geo().edgeSegment(g, ek);
        if (s) d += "M" + fixed(s[0]) + " " + fixed(s[1]) + "L" + fixed(s[2]) + " " + fixed(s[3]);
      });
      if (d) {
        pg.appendChild(api.svgEl("path", {
          d: d, fill: "none", stroke: color || "var(--rk-accent)",
          "stroke-width": 3.5, "stroke-linecap": "round", opacity: 0.8
        }));
      }
    }

    function onPointerDown(wp, ev) {
      if (!draft.active || draft.saving) return;
      if (draft.conversionPrompt || draft.gridPopover || draft.markerDialog || draft.zonePrompt || draft.confirmCancel || draft.previewPlayer) return;
      if (wp[0] < 0 || wp[1] < 0 || wp[0] > mountCtx.live.W || wp[1] > mountCtx.live.H) return;
      var g = currentGrid();
      stroke = { tool: draft.tool, grid: g, startWp: wp, curWp: wp, moved: false };

      if (draft.tool === "marker") {
        if (draft.sub.markerMode === "drag") {
          var hit = hitMarkerAt(g, wp, ev);
          stroke.marker = hit;
          if (hit) {
            draft.selectedMarkerId = hit.id;
            renderChrome();
          } else if (draft.selectedMarkerId) {
            draft.selectedMarkerId = null;
            refreshAll();
          }
        }
        return;
      }

      if (!g.free && draft.tool === "paint") {
        var c0 = geo().pointToCell(g, wp[0], wp[1]);
        stroke.startCell = c0;
        stroke.curCell = c0;
        stroke.cells = Object.create(null);
        if (draft.sub.paintMode !== "rect" && c0[0] >= 0 && c0[0] < g.cols && c0[1] >= 0 && c0[1] < g.rows) {
          stroke.cells[c0[0] + "," + c0[1]] = true;
          drawCellPreview(g, stroke.cells, draft.sub.paintMode === "erase" ? "var(--rk-danger)" : "var(--rk-accent)");
        }
      } else if (!g.free && draft.tool === "edge") {
        stroke.edges = [];
        stroke.edgeSet = Object.create(null);
        stroke.axisHint = null;
        stroke.lastAxis = null;
        var ek = geo().hitTestEdge(g, wp[0], wp[1], mountCtx.live.v.zoom, draft.sub.diagonalMode, null);
        if (ek) {
          stroke.edgeSet[ek] = true;
          stroke.edges.push(ek);
          stroke.lastAxis = ek.indexOf("h:") === 0 ? "h:" + ek.split(":")[1] : (ek.indexOf("v:") === 0 ? "v:" + ek.split(":")[2] : null);
          drawEdgePreview(g, stroke.edges, draft.sub.edgeMode === "erase" ? "var(--rk-danger)" : "var(--rk-accent)");
        }
      } else if (!g.free && draft.tool === "zone") {
        var zc0 = geo().pointToCell(g, wp[0], wp[1]);
        stroke.startCell = zc0;
        stroke.curCell = zc0;
        stroke.cells = Object.create(null);
        if ((draft.sub.zoneMode === "fog_reveal" || draft.sub.zoneMode === "fog_cover") &&
            zc0[0] >= 0 && zc0[0] < g.cols && zc0[1] >= 0 && zc0[1] < g.rows) {
          stroke.cells[zc0[0] + "," + zc0[1]] = true;
          drawCellPreview(g, stroke.cells, draft.sub.zoneMode === "fog_reveal" ? "var(--rk-ok)" : "var(--rk-warn)");
        }
      } else if (g.free) {
        var wpt = snapFreeWorld(g, wp);
        stroke.startWorld = wpt;
        stroke.curWorld = wpt;
        if (draft.tool === "zone" && (draft.sub.zoneMode === "fog_reveal" || draft.sub.zoneMode === "fog_cover")) {
          stroke.fogPts = [wpt];
          clearPreview();
          mountCtx.live.previewG.appendChild(api.svgEl("circle", {
            cx: fixed(g.pad[0] + wpt[0]), cy: fixed(g.pad[1] + wpt[1]), r: draft.sub.fogRadius,
            fill: draft.sub.zoneMode === "fog_reveal" ? "var(--rk-ok)" : "var(--rk-warn)", opacity: 0.25,
            stroke: draft.sub.zoneMode === "fog_reveal" ? "var(--rk-ok)" : "var(--rk-warn)", "stroke-width": 1.5
          }));
        }
      }
    }

    function onPointerMove(wp) {
      if (!draft.active || draft.saving) return cancelStroke();
      if (!stroke) return;
      var g = stroke.grid;
      if (Math.hypot(wp[0] - stroke.startWp[0], wp[1] - stroke.startWp[1]) > 4) stroke.moved = true;
      stroke.curWp = wp;

      if (stroke.tool === "marker" && stroke.marker && stroke.moved) {
        clearPreview();
        var px, py;
        if (g.free) {
          var sw = snapFreeWorld(g, wp);
          px = g.pad[0] + sw[0]; py = g.pad[1] + sw[1];
        } else {
          var mc = geo().pointToCell(g, wp[0], wp[1]);
          var ctr = geo().cellCenter(g, clamp(mc[0], 0, g.cols - 1), clamp(mc[1], 0, g.rows - 1));
          px = ctr[0]; py = ctr[1];
        }
        mountCtx.live.previewG.appendChild(api.svgEl("circle", {
          cx: fixed(px), cy: fixed(py), r: 10,
          fill: "color-mix(in srgb, var(--rk-accent) 26%, transparent)", stroke: "var(--rk-accent)", "stroke-width": 2
        }));
        return;
      }

      if (!g.free && stroke.tool === "paint") {
        var cc = geo().pointToCell(g, wp[0], wp[1]);
        stroke.curCell = cc;
        if (draft.sub.paintMode === "rect") {
          var c0 = clamp(Math.min(stroke.startCell[0], cc[0]), 0, g.cols - 1);
          var c1 = clamp(Math.max(stroke.startCell[0], cc[0]), 0, g.cols - 1);
          var r0 = clamp(Math.min(stroke.startCell[1], cc[1]), 0, g.rows - 1);
          var r1 = clamp(Math.max(stroke.startCell[1], cc[1]), 0, g.rows - 1);
          var p0 = geo().cellCenter(g, c0, r0), p1 = geo().cellCenter(g, c1, r1);
          clearPreview();
          mountCtx.live.previewG.appendChild(api.svgEl("rect", {
            x: fixed(p0[0] - g.cellSize / 2), y: fixed(p0[1] - g.cellHeight / 2),
            width: fixed(p1[0] - p0[0] + g.cellSize), height: fixed(p1[1] - p0[1] + g.cellHeight),
            fill: "color-mix(in srgb, var(--rk-accent) 18%, transparent)", stroke: "var(--rk-accent)", "stroke-width": 1.6, "stroke-dasharray": "4 3"
          }));
        } else if (cc[0] >= 0 && cc[0] < g.cols && cc[1] >= 0 && cc[1] < g.rows) {
          stroke.cells[cc[0] + "," + cc[1]] = true;
          drawCellPreview(g, stroke.cells, draft.sub.paintMode === "erase" ? "var(--rk-danger)" : "var(--rk-accent)");
        }
      } else if (!g.free && stroke.tool === "edge") {
        var ek = geo().hitTestEdge(g, wp[0], wp[1], mountCtx.live.v.zoom, draft.sub.diagonalMode, stroke.axisHint);
        if (ek && !stroke.edgeSet[ek]) {
          stroke.edgeSet[ek] = true;
          stroke.edges.push(ek);
          var ax = ek.indexOf("h:") === 0 ? "h:" + ek.split(":")[1] : (ek.indexOf("v:") === 0 ? "v:" + ek.split(":")[2] : null);
          if (ax && ax === stroke.lastAxis) stroke.axisHint = ax;
          stroke.lastAxis = ax;
          drawEdgePreview(g, stroke.edges, draft.sub.edgeMode === "erase" ? "var(--rk-danger)" : "var(--rk-accent)");
        }
      } else if (!g.free && stroke.tool === "zone") {
        var zc = geo().pointToCell(g, wp[0], wp[1]);
        stroke.curCell = zc;
        if (draft.sub.zoneMode === "rect") {
          var zc0 = clamp(Math.min(stroke.startCell[0], zc[0]), 0, g.cols - 1);
          var zc1 = clamp(Math.max(stroke.startCell[0], zc[0]), 0, g.cols - 1);
          var zr0 = clamp(Math.min(stroke.startCell[1], zc[1]), 0, g.rows - 1);
          var zr1 = clamp(Math.max(stroke.startCell[1], zc[1]), 0, g.rows - 1);
          var zp0 = geo().cellCenter(g, zc0, zr0), zp1 = geo().cellCenter(g, zc1, zr1);
          clearPreview();
          mountCtx.live.previewG.appendChild(api.svgEl("rect", {
            x: fixed(zp0[0] - g.cellSize / 2), y: fixed(zp0[1] - g.cellHeight / 2),
            width: fixed(zp1[0] - zp0[0] + g.cellSize), height: fixed(zp1[1] - zp0[1] + g.cellHeight),
            fill: "color-mix(in srgb, var(--rk-info) 16%, transparent)", stroke: "var(--rk-info)", "stroke-width": 1.6, "stroke-dasharray": "4 3"
          }));
        } else if ((draft.sub.zoneMode === "fog_reveal" || draft.sub.zoneMode === "fog_cover") &&
            zc[0] >= 0 && zc[0] < g.cols && zc[1] >= 0 && zc[1] < g.rows) {
          stroke.cells[zc[0] + "," + zc[1]] = true;
          drawCellPreview(g, stroke.cells, draft.sub.zoneMode === "fog_reveal" ? "var(--rk-ok)" : "var(--rk-warn)");
        }
      } else if (g.free) {
        var wpt = snapFreeWorld(g, wp);
        stroke.curWorld = wpt;
        if ((stroke.tool === "shape" && draft.sub.shapeMode === "rect") || (stroke.tool === "zone" && draft.sub.zoneMode === "rect")) {
          var rx0 = Math.min(stroke.startWorld[0], wpt[0]), ry0 = Math.min(stroke.startWorld[1], wpt[1]);
          var rw = Math.abs(wpt[0] - stroke.startWorld[0]), rh = Math.abs(wpt[1] - stroke.startWorld[1]);
          clearPreview();
          mountCtx.live.previewG.appendChild(api.svgEl("rect", {
            x: fixed(g.pad[0] + rx0), y: fixed(g.pad[1] + ry0), width: fixed(rw), height: fixed(rh),
            fill: "color-mix(in srgb, var(--rk-accent) 18%, transparent)", stroke: "var(--rk-accent)", "stroke-width": 1.8, "stroke-dasharray": "4 3"
          }));
        } else if (stroke.tool === "shape" && draft.sub.shapeMode === "circle") {
          var rad = Math.hypot(wpt[0] - stroke.startWorld[0], wpt[1] - stroke.startWorld[1]);
          clearPreview();
          mountCtx.live.previewG.appendChild(api.svgEl("circle", {
            cx: fixed(g.pad[0] + stroke.startWorld[0]), cy: fixed(g.pad[1] + stroke.startWorld[1]), r: fixed(rad),
            fill: "color-mix(in srgb, var(--rk-accent) 18%, transparent)", stroke: "var(--rk-accent)", "stroke-width": 1.8, "stroke-dasharray": "4 3"
          }));
        } else if (stroke.tool === "zone" && (draft.sub.zoneMode === "fog_reveal" || draft.sub.zoneMode === "fog_cover")) {
          var lastF = stroke.fogPts[stroke.fogPts.length - 1];
          if (Math.hypot(wpt[0] - lastF[0], wpt[1] - lastF[1]) >= draft.sub.fogRadius * 0.45 && stroke.fogPts.length < 16) {
            stroke.fogPts.push(wpt);
            mountCtx.live.previewG.appendChild(api.svgEl("circle", {
              cx: fixed(g.pad[0] + wpt[0]), cy: fixed(g.pad[1] + wpt[1]), r: draft.sub.fogRadius,
              fill: draft.sub.zoneMode === "fog_reveal" ? "var(--rk-ok)" : "var(--rk-warn)", opacity: 0.22
            }));
          }
        }
      }
    }

    function onPointerUp(wp) {
      if (!draft.active || draft.saving) return cancelStroke();
      if (!stroke) return;
      var s = stroke;
      stroke = null;
      var g = s.grid;
      clearPreview();

      if (s.tool === "marker") {
        if (draft.sub.markerMode === "place") {
          pushUndo(draft);
          var count = currentMarkers().length + 1;
          var fields = { label: tr(api, "标注 ", "Marker ") + count, kind: "actor", layer: draft.layerId };
          if (g.free) {
            var pFree = snapFreeWorld(g, wp);
            fields.x = pFree[0]; fields.y = pFree[1];
          } else {
            var pCell = geo().pointToCell(g, wp[0], wp[1]);
            fields.col = clamp(pCell[0], 0, g.cols - 1);
            fields.row = clamp(pCell[1], 0, g.rows - 1);
          }
          draft.selectedMarkerId = applyMarkerCreate(draft, fields);
          refreshAll();
          return;
        }
        if (s.marker && s.moved) {
          pushUndo(draft);
          if (g.free) {
            var np = snapFreeWorld(g, wp);
            applyMarkerPatch(draft, s.marker.id, { layer: draft.layerId, x: np[0], y: np[1], col: null, row: null });
          } else {
            var nc = geo().pointToCell(g, wp[0], wp[1]);
            applyMarkerPatch(draft, s.marker.id, {
              layer: draft.layerId,
              col: clamp(nc[0], 0, g.cols - 1),
              row: clamp(nc[1], 0, g.rows - 1),
              x: null, y: null
            });
          }
          refreshAll();
        }
        return;
      }

      if (!g.free && s.tool === "paint") {
        if (draft.sub.paintMode === "rect") {
          var c0 = clamp(Math.min(s.startCell[0], s.curCell[0]), 0, g.cols - 1);
          var c1 = clamp(Math.max(s.startCell[0], s.curCell[0]), 0, g.cols - 1);
          var r0 = clamp(Math.min(s.startCell[1], s.curCell[1]), 0, g.rows - 1);
          var r1 = clamp(Math.max(s.startCell[1], s.curCell[1]), 0, g.rows - 1);
          pushUndo(draft);
          for (var rr = r0; rr <= r1; rr++) {
            for (var cc = c0; cc <= c1; cc++) applyPaintCell(draft, g, cc, rr, draft.sub.fill, draft.sub.pattern);
          }
          refreshAll();
        } else {
          var cKeys = Object.keys(s.cells || {});
          if (!cKeys.length) return;
          pushUndo(draft);
          cKeys.forEach(function (ck) {
            var pr = ck.split(",");
            if (draft.sub.paintMode === "erase") applyEraseCell(draft, g, Number(pr[0]), Number(pr[1]));
            else applyPaintCell(draft, g, Number(pr[0]), Number(pr[1]), draft.sub.fill, draft.sub.pattern);
          });
          refreshAll();
        }
      } else if (!g.free && s.tool === "edge") {
        if (!s.edges || !s.edges.length) return;
        pushUndo(draft);
        s.edges.forEach(function (ek) {
          if (draft.sub.edgeMode === "erase") applyEraseEdge(draft, g, ek);
          else applyPaintEdge(draft, g, ek, draft.sub.edgePreset);
        });
        refreshAll();
      } else if (!g.free && s.tool === "zone") {
        if (draft.sub.zoneMode === "rect") {
          var zc0 = clamp(Math.min(s.startCell[0], s.curCell[0]), 0, g.cols - 1);
          var zc1 = clamp(Math.max(s.startCell[0], s.curCell[0]), 0, g.cols - 1);
          var zr0 = clamp(Math.min(s.startCell[1], s.curCell[1]), 0, g.rows - 1);
          var zr1 = clamp(Math.max(s.startCell[1], s.curCell[1]), 0, g.rows - 1);
          draft.zonePrompt = { kind: "grid_rect", from: [zc0, zr0], to: [zc1, zr1], name: "" };
          renderChrome();
        } else if (draft.sub.zoneMode === "delete") {
          var dc = geo().pointToCell(g, wp[0], wp[1]);
          var zList = Array.isArray(draft.draftLayer.zones) ? draft.draftLayer.zones : [];
          for (var zi = zList.length - 1; zi >= 0; zi--) {
            var cells = geo().selectCells(g, zList[zi]) || [];
            var found = cells.some(function (x) { return x[0] === dc[0] && x[1] === dc[1]; });
            if (found) { pushUndo(draft); draft.draftLayer.zones.splice(zi, 1); refreshAll(); break; }
          }
        } else if (draft.sub.zoneMode === "fog_reveal" || draft.sub.zoneMode === "fog_cover") {
          if (!Object.keys(s.cells || {}).length) return;
          pushUndo(draft);
          applyGridFogStroke(draft, g, s.cells, draft.sub.zoneMode === "fog_reveal");
          refreshAll();
        }
      } else if (g.free) {
        var endW = snapFreeWorld(g, wp);
        if ((s.tool === "shape" && draft.sub.shapeMode === "poly") ||
            (s.tool === "line" && (draft.sub.lineMode === "bezier" || draft.sub.lineMode === "polyline")) ||
            (s.tool === "zone" && draft.sub.zoneMode === "poly")) {
          if (draft.pendingPoly.length < MAX_VECTOR_POINTS) {
            draft.pendingPoly.push(endW);
            renderPendingPolyPreview();
            renderChrome();
          }
          return;
        }
        if (s.tool === "shape" && draft.sub.shapeMode === "rect") {
          var rx0 = Math.min(s.startWorld[0], endW[0]), ry0 = Math.min(s.startWorld[1], endW[1]);
          var rw = Math.abs(endW[0] - s.startWorld[0]), rh = Math.abs(endW[1] - s.startWorld[1]);
          if (rw < 4 || rh < 4) return;
          if (!Array.isArray(draft.draftLayer.vectors)) draft.draftLayer.vectors = [];
          if (draft.draftLayer.vectors.length >= MAX_VECTORS) { draft.errorMsg = tr(api, "图元已达 160 上限", "Max 160 shapes reached"); renderChrome(); return; }
          pushUndo(draft);
          var rv = { id: sanitizeId("v"), kind: "rect", x: fixed(rx0), y: fixed(ry0), width: fixed(rw), height: fixed(rh), fill: draft.sub.fill, zIndex: draft.draftLayer.vectors.length + 1 };
          if (draft.sub.pattern && draft.sub.pattern !== "solid") rv.pattern = draft.sub.pattern;
          if (draft.sub.shapeBorder) rv.borderPreset = draft.sub.shapeBorder;
          draft.draftLayer.vectors.push(rv);
          refreshAll();
        } else if (s.tool === "shape" && draft.sub.shapeMode === "circle") {
          var rad = Math.hypot(endW[0] - s.startWorld[0], endW[1] - s.startWorld[1]);
          if (rad < 4) return;
          if (!Array.isArray(draft.draftLayer.vectors)) draft.draftLayer.vectors = [];
          if (draft.draftLayer.vectors.length >= MAX_VECTORS) { draft.errorMsg = tr(api, "图元已达 160 上限", "Max 160 shapes reached"); renderChrome(); return; }
          pushUndo(draft);
          var evc = { id: sanitizeId("v"), kind: "ellipse", center: s.startWorld, rx: fixed(rad), ry: fixed(rad), fill: draft.sub.fill, zIndex: draft.draftLayer.vectors.length + 1 };
          if (draft.sub.pattern && draft.sub.pattern !== "solid") evc.pattern = draft.sub.pattern;
          if (draft.sub.shapeBorder) evc.borderPreset = draft.sub.shapeBorder;
          draft.draftLayer.vectors.push(evc);
          refreshAll();
        } else if ((s.tool === "shape" && draft.sub.shapeMode === "delete") || (s.tool === "line" && draft.sub.lineMode === "erase")) {
          var hitV = geo().hitTestVector(draft.draftLayer, endW[0], endW[1], 10 / Math.max(0.5, numOr(mountCtx.live.v.zoom, 1)));
          if (hitV && Array.isArray(draft.draftLayer.vectors)) {
            var vIdx = draft.draftLayer.vectors.indexOf(hitV);
            if (vIdx >= 0) { pushUndo(draft); draft.draftLayer.vectors.splice(vIdx, 1); refreshAll(); }
          }
        } else if (s.tool === "zone" && draft.sub.zoneMode === "rect") {
          var zx0 = Math.min(s.startWorld[0], endW[0]), zy0 = Math.min(s.startWorld[1], endW[1]);
          var zw = Math.abs(endW[0] - s.startWorld[0]), zh = Math.abs(endW[1] - s.startWorld[1]);
          if (zw < 8 || zh < 8) return;
          draft.zonePrompt = { kind: "free_rect", x: fixed(zx0), y: fixed(zy0), width: fixed(zw), height: fixed(zh), name: "" };
          renderChrome();
        } else if (s.tool === "zone" && draft.sub.zoneMode === "delete") {
          var fZones = Array.isArray(draft.draftLayer.zones) ? draft.draftLayer.zones : [];
          for (var fzi = fZones.length - 1; fzi >= 0; fzi--) {
            if (geo().pointInFreeZone(fZones[fzi], endW[0], endW[1])) {
              pushUndo(draft); draft.draftLayer.zones.splice(fzi, 1); refreshAll(); break;
            }
          }
        } else if (s.tool === "zone" && (draft.sub.zoneMode === "fog_reveal" || draft.sub.zoneMode === "fog_cover")) {
          var ptsF = s.fogPts && s.fogPts.length ? s.fogPts : [endW];
          var curFog = (draft.draftLayer.fog && typeof draft.draftLayer.fog === "object")
            ? draft.draftLayer.fog
            : { enabled: true, defaultHidden: true, shapes: [] };
          var curShapes = Array.isArray(curFog.shapes) ? curFog.shapes : [];
          if (curShapes.length + ptsF.length > MAX_FOG_SHAPES) {
            draft.errorMsg = tr(api, "自由画布迷雾形状已达 120 上限", "Max 120 fog shapes reached");
            renderChrome();
            return;
          }
          pushUndo(draft);
          if (!draft.draftLayer.fog || typeof draft.draftLayer.fog !== "object") {
            draft.draftLayer.fog = { enabled: true, defaultHidden: true, shapes: [] };
          }
          draft.draftLayer.fog.enabled = true;
          if (!Array.isArray(draft.draftLayer.fog.shapes)) draft.draftLayer.fog.shapes = [];
          var opName = draft.sub.zoneMode === "fog_reveal" ? "reveal" : "cover";
          ptsF.forEach(function (fp) {
            draft.draftLayer.fog.shapes.push({ op: opName, kind: "circle", center: fp, radius: draft.sub.fogRadius });
          });
          refreshAll();
        }
      }
    }

    function cancelStroke() {
      stroke = null;
      if (draft.pendingPoly && draft.pendingPoly.length > 0) renderPendingPolyPreview();
      else clearPreview();
    }

    return {
      panning: function () { return dragMode || !!draft.previewPlayer; },
      onPointerDown: onPointerDown,
      onPointerMove: onPointerMove,
      onPointerUp: onPointerUp,
      cancelStroke: cancelStroke
    };
  }

  window.rkBoardMapEditor = Object.freeze({
    mount: mount,
    beginSession: beginSession,
    getRenderState: getRenderState,
    isEditing: isEditing,
    isAnyEditing: isAnyEditing,
    startEdit: startEdit,
    handleBack: handleBack,
    onSaveResult: onSaveResult,
    invalidateFogDrafts: invalidateFogDrafts,
    resetAll: resetAll,
    syncHostContext: syncHostContext,
    _test: Object.freeze({
      createDraft: createDraft,
      pushUndo: pushUndo,
      undo: undo,
      redo: redo,
      computeDirtyFlags: computeDirtyFlags,
      applyPaintCell: applyPaintCell,
      applyEraseCell: applyEraseCell,
      applyPaintEdge: applyPaintEdge,
      applyEraseEdge: applyEraseEdge,
      applyMarkerCreate: applyMarkerCreate,
      applyMarkerPatch: applyMarkerPatch,
      applyMarkerRemove: applyMarkerRemove,
      applyGridFogStroke: applyGridFogStroke,
      convertGridMode: convertGridMode,
      buildSaveRequest: buildSaveRequest,
      mergeMarkersForDraft: mergeMarkersForDraft
    })
  });
})();
