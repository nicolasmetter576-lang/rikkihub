/*
 * Map module: renders `{"type":"map","version":2}` nodes (`square`, `hex`, and `free` vector canvas).
 * Supports Fog of War (player opaque + GM hatch), Ruler / Measure mode, `childMap` drill-down & breadcrumbs,
 * unified single-controller touch gestures (BROWSE / MEASURE / EDIT), and editor host integration.
 * Geometry mirrors data/board/BoardMap.kt; both are verified against test/resources/board/map-geometry-golden.json.
 * Parity always uses `n & 1`, never `n % 2`, since border neighbours may have negative coordinates.
 */
(function () {
  "use strict";

  var SQRT3 = Math.sqrt(3);
  var AXIAL_DIRS = [[1, 0], [0, 1], [-1, 1], [-1, 0], [0, -1], [1, -1]];
  var SQUARE_DIRS = [[0, -1], [1, 0], [0, 1], [-1, 0]];
  var MAX_SIDE = 80, MIN_SIDE = 2, MAX_GRID_CELLS = 3600;
  var MIN_WORLD = 120, MAX_WORLD = 2400;
  var MAX_RULES = 120, MAX_CELL_ENTRIES = 800, MAX_EDGE_ENTRIES = 800, MAX_ZONES = 48;
  var MAX_VECTORS = 160, MAX_VECTOR_POINTS = 64, MAX_FOG_SHAPES = 120;
  var MAX_CRUMBS = 8;

  function clamp(v, lo, hi) { return Math.max(lo, Math.min(hi, v)); }
  function numOr(v, fallback) { var n = Number(v); return isFinite(n) ? n : fallback; }
  function trunc(n) { return n < 0 ? Math.ceil(n) : Math.floor(n); }
  function fixed(n) { return Math.round(n * 100) / 100; }
  function own(obj, key) {
    return !!(obj && typeof obj === "object" && key !== "__proto__" && key !== "constructor" && key !== "prototype" &&
      Object.prototype.hasOwnProperty.call(obj, key));
  }

  // ---------- grid & world geometry ----------
  function parseGrid(layer) {
    var g = (layer && typeof layer.grid === "object" && layer.grid) || {};
    var cols = clamp(trunc(numOr(layer && layer.cols, 12)), MIN_SIDE, MAX_SIDE);
    var rows = clamp(trunc(numOr(layer && layer.rows, 8)), MIN_SIDE, MAX_SIDE);
    if (cols * rows > MAX_GRID_CELLS) rows = Math.max(MIN_SIDE, Math.floor(MAX_GRID_CELLS / cols));
    if (cols * rows > MAX_GRID_CELLS) cols = Math.max(MIN_SIDE, Math.floor(MAX_GRID_CELLS / rows));
    var free = g.type === "free";
    var hex = g.type === "hex";
    var size = clamp(numOr(g.cellSize, 32), 8, 96);
    var height = (hex || free) ? size : clamp(numOr(g.cellHeight, size), 8, 96);
    var pointy = g.hexOrientation !== "flat";
    var odd = pointy ? g.hexOffset !== "even-r" : g.hexOffset !== "even-q";
    var gap = free ? 0 : clamp(numOr(g.cellGap, 0), 0, 16);
    var coordLabels = typeof g.coordLabels === "boolean" ? g.coordLabels : !free;
    var wb = layer && typeof layer.worldBounds === "object" && layer.worldBounds ? layer.worldBounds : null;
    var defaultW = clamp(cols * size, MIN_WORLD, MAX_WORLD);
    var defaultH = clamp(rows * height, MIN_WORLD, MAX_WORLD);
    var worldWidth = wb && wb.width != null ? clamp(numOr(wb.width, defaultW), MIN_WORLD, MAX_WORLD) : defaultW;
    var worldHeight = wb && wb.height != null ? clamp(numOr(wb.height, defaultH), MIN_WORLD, MAX_WORLD) : defaultH;
    var pad = free
      ? (coordLabels ? [20, 18, 10, 10] : [0, 0, 0, 0])
      : (coordLabels ? [20, 18, 10, 10] : (function () { var p = Math.max(8, Math.ceil(gap / 2) + 4); return [p, p, p, p]; })());
    return {
      free: free, hex: hex, cols: cols, rows: rows, cellSize: size, cellHeight: height, gap: gap,
      pointy: pointy, odd: odd, coordLabels: coordLabels, pad: pad,
      worldWidth: worldWidth, worldHeight: worldHeight,
      snap: g.snap === true,
      snapSubdiv: clamp(trunc(numOr(g.snapSubdiv, 1)), 1, 4),
      radius: g.cellRadius != null ? clamp(numOr(g.cellRadius, 0), 0, 12) : (gap === 0 ? 0 : Math.min(6, gap * 0.6 + 2))
    };
  }

  function inBounds(grid, c, r) { return c >= 0 && c < grid.cols && r >= 0 && r < grid.rows; }
  function halfFloor(n) { return (n - (n & 1)) / 2; }
  function halfCeil(n) { return (n + (n & 1)) / 2; }
  function jsRound(x) { return Math.floor(x + 0.5); }

  function toAxial(grid, c, r) {
    if (grid.pointy) return [c - (grid.odd ? halfFloor(r) : halfCeil(r)), r];
    return [c, r - (grid.odd ? halfFloor(c) : halfCeil(c))];
  }

  function fromAxial(grid, q, r) {
    if (grid.pointy) return [q + (grid.odd ? halfFloor(r) : halfCeil(r)), r];
    return [q, r + (grid.odd ? halfFloor(q) : halfCeil(q))];
  }

  function cubeRound(qf, rf) {
    var sf = -qf - rf;
    var qi = jsRound(qf), ri = jsRound(rf), si = jsRound(sf);
    var dq = Math.abs(qi - qf), dr = Math.abs(ri - rf), ds = Math.abs(si - sf);
    if (dq > dr && dq > ds) qi = -ri - si;
    else if (dr > ds) ri = -qi - si;
    return [qi, ri];
  }

  function neighbors(grid, c, r) {
    if (!grid.hex) return SQUARE_DIRS.map(function (d) { return [c + d[0], r + d[1]]; });
    var a = toAxial(grid, c, r);
    return AXIAL_DIRS.map(function (d) { return fromAxial(grid, a[0] + d[0], a[1] + d[1]); });
  }

  function sides(grid) {
    if (!grid.hex) return ["N", "E", "S", "W"];
    return grid.pointy ? ["E", "SE", "SW", "W", "NW", "NE"] : ["SE", "S", "SW", "NW", "N", "NE"];
  }

  function distance(grid, a, b) {
    if (!grid.hex) return Math.max(Math.abs(a[0] - b[0]), Math.abs(a[1] - b[1]));
    var p = toAxial(grid, a[0], a[1]), q = toAxial(grid, b[0], b[1]);
    return (Math.abs(p[0] - q[0]) + Math.abs(p[1] - q[1]) + Math.abs(p[0] + p[1] - q[0] - q[1])) / 2;
  }

  /** Pixel centre of an integer cell (canvas coordinates, padding included). */
  function cellCenter(grid, c, r) {
    var padL = grid.pad[0], padT = grid.pad[1];
    if (!grid.hex) {
      return [padL + c * (grid.cellSize + grid.gap) + grid.cellSize / 2, padT + r * (grid.cellHeight + grid.gap) + grid.cellHeight / 2];
    }
    var p = grid.cellSize + grid.gap, rg = p / SQRT3, a = toAxial(grid, c, r);
    if (grid.pointy) {
      var ox = padL + (grid.odd ? 0.5 : 1.0) * p, oy = padT + rg;
      return [ox + p * (a[0] + 0.5 * a[1]), oy + 1.5 * rg * a[1]];
    }
    var fx = padL + rg, fy = padT + (grid.odd ? 0.5 : 1.0) * p;
    return [fx + 1.5 * rg * a[0], fy + p * (a[1] + 0.5 * a[0])];
  }

  /** Inverse grid mapping: canvas coordinates (wx, wy) -> [col, row] (may be out of bounds). */
  function pointToCell(grid, wx, wy) {
    if (grid.free) {
      return [Math.floor(wx / grid.cellSize), Math.floor(wy / grid.cellHeight)];
    }
    var padL = grid.pad[0], padT = grid.pad[1];
    if (!grid.hex) {
      var dx = grid.cellSize + grid.gap, dy = grid.cellHeight + grid.gap;
      return [Math.floor((wx - padL + grid.gap / 2) / dx), Math.floor((wy - padT + grid.gap / 2) / dy)];
    }
    var p = grid.cellSize + grid.gap, rg = p / SQRT3, qr;
    if (grid.pointy) {
      var ox = padL + (grid.odd ? 0.5 : 1.0) * p, oy = padT + rg;
      var rf = (wy - oy) / (1.5 * rg);
      var qf = (wx - ox) / p - 0.5 * rf;
      qr = cubeRound(qf, rf);
    } else {
      var fx = padL + rg, fy = padT + (grid.odd ? 0.5 : 1.0) * p;
      var qf2 = (wx - fx) / (1.5 * rg);
      var rf2 = (wy - fy) / p - 0.5 * qf2;
      qr = cubeRound(qf2, rf2);
    }
    return fromAxial(grid, qr[0], qr[1]);
  }

  /** Canvas size [W, H]. */
  function canvasSize(grid) {
    var pl = grid.pad[0], pt = grid.pad[1], pr = grid.pad[2], pb = grid.pad[3];
    if (grid.free) return [pl + pr + grid.worldWidth, pt + pb + grid.worldHeight];
    if (!grid.hex) {
      return [pl + pr + grid.cols * grid.cellSize + Math.max(0, grid.cols - 1) * grid.gap,
        pt + pb + grid.rows * grid.cellHeight + Math.max(0, grid.rows - 1) * grid.gap];
    }
    var p = grid.cellSize + grid.gap, rg = p / SQRT3;
    if (grid.pointy) {
      var extra = grid.odd ? (grid.rows > 1 ? 0.5 : 0) : 0.5;
      return [pl + pr + p * (grid.cols + extra), pt + pb + rg * (1.5 * grid.rows + 0.5)];
    }
    var extraQ = grid.odd ? (grid.cols > 1 ? 0.5 : 0) : 0.5;
    return [pl + pr + rg * (1.5 * grid.cols + 0.5), pt + pb + p * (grid.rows + extraQ)];
  }

  /** Hex vertex k of the cell centred at (cx, cy) with circumradius R. */
  function hexVertex(grid, cx, cy, R, k) {
    var deg = grid.pointy ? 60 * k - 30 : 60 * k;
    var rad = deg * Math.PI / 180;
    return [cx + R * Math.cos(rad), cy + R * Math.sin(rad)];
  }

  /** Square lattice vertex (edge end points sit on the gap's centre line). */
  function squareVertex(grid, c, r) {
    return [grid.pad[0] + c * (grid.cellSize + grid.gap) - grid.gap / 2, grid.pad[1] + r * (grid.cellHeight + grid.gap) - grid.gap / 2];
  }

  function edgeKey(grid, a, b) {
    if (grid.free) return null;
    if (!inBounds(grid, a[0], a[1]) && !inBounds(grid, b[0], b[1])) return null;
    if (!grid.hex) {
      if (a[0] === b[0] && Math.abs(a[1] - b[1]) === 1) return "h:" + Math.max(a[1], b[1]) + ":" + a[0];
      if (a[1] === b[1] && Math.abs(a[0] - b[0]) === 1) return "v:" + a[1] + ":" + Math.max(a[0], b[0]);
      return null;
    }
    if (distance(grid, a, b) !== 1) return null;
    var lo = a, hi = b;
    if (b[0] < a[0] || (b[0] === a[0] && b[1] < a[1])) { lo = b; hi = a; }
    return "he:" + lo[0] + "," + lo[1] + "|" + hi[0] + "," + hi[1];
  }

  var SQUARE_KEY = /^(h|v|d1|d2):(-?\d+):(-?\d+)$/;
  var HEX_KEY = /^he:(-?\d+),(-?\d+)\|(-?\d+),(-?\d+)$/;

  function normalizeEdgeKey(grid, key) {
    if (grid.free) return null;
    var m;
    if (!grid.hex) {
      m = SQUARE_KEY.exec(String(key));
      if (!m) return null;
      var r = Number(m[2]), c = Number(m[3]);
      if (!isFinite(r) || !isFinite(c)) return null;
      var ok = m[1] === "h" ? (r >= 0 && r <= grid.rows && c >= 0 && c < grid.cols)
        : m[1] === "v" ? (r >= 0 && r < grid.rows && c >= 0 && c <= grid.cols)
          : inBounds(grid, c, r);
      return ok ? m[1] + ":" + r + ":" + c : null;
    }
    m = HEX_KEY.exec(String(key));
    if (!m) return null;
    return edgeKey(grid, [Number(m[1]), Number(m[2])], [Number(m[3]), Number(m[4])]);
  }

  function edgeCells(grid, key) {
    if (grid.free) return null;
    var m;
    if (!grid.hex) {
      m = SQUARE_KEY.exec(String(key));
      if (!m) return null;
      var r = Number(m[2]), c = Number(m[3]);
      if (m[1] === "h") return [[c, r - 1], [c, r]];
      if (m[1] === "v") return [[c - 1, r], [c, r]];
      return null;
    }
    m = HEX_KEY.exec(String(key));
    if (!m) return null;
    return [[Number(m[1]), Number(m[2])], [Number(m[3]), Number(m[4])]];
  }

  function diagonalEdgeCell(key) {
    var m = SQUARE_KEY.exec(String(key));
    if (!m || (m[1] !== "d1" && m[1] !== "d2")) return null;
    return [Number(m[3]), Number(m[2])];
  }

  /** Line segment [x1, y1, x2, y2] of a canonical edge key. */
  function edgeSegment(grid, key) {
    if (grid.free) return null;
    var m = SQUARE_KEY.exec(key);
    if (m && !grid.hex) {
      var r = Number(m[2]), c = Number(m[3]), a, b;
      if (m[1] === "h") { a = squareVertex(grid, c, r); b = squareVertex(grid, c + 1, r); }
      else if (m[1] === "v") { a = squareVertex(grid, c, r); b = squareVertex(grid, c, r + 1); }
      else if (m[1] === "d1") { a = squareVertex(grid, c, r); b = squareVertex(grid, c + 1, r + 1); }
      else { a = squareVertex(grid, c, r + 1); b = squareVertex(grid, c + 1, r); }
      return [a[0], a[1], b[0], b[1]];
    }
    m = HEX_KEY.exec(key);
    if (!m || !grid.hex) return null;
    var u = [Number(m[1]), Number(m[2])], v = [Number(m[3]), Number(m[4])];
    var nb = neighbors(grid, u[0], u[1]);
    for (var d = 0; d < 6; d++) {
      if (nb[d][0] === v[0] && nb[d][1] === v[1]) {
        var ctr = cellCenter(grid, u[0], u[1]), rg = (grid.cellSize + grid.gap) / SQRT3;
        var p1 = hexVertex(grid, ctr[0], ctr[1], rg, d), p2 = hexVertex(grid, ctr[0], ctr[1], rg, (d + 1) % 6);
        return [p1[0], p1[1], p2[0], p2[1]];
      }
    }
    return null;
  }

  function regionBorder(grid, cellList, outerOnly) {
    var region = Object.create(null), list = [];
    cellList.forEach(function (c) {
      if (!inBounds(grid, c[0], c[1])) return;
      var k = c[0] + "," + c[1];
      if (!region[k]) { region[k] = true; list.push(c); }
    });
    if (!list.length) return [];
    var outside = null;
    if (outerOnly) {
      outside = Object.create(null);
      var stack = [];
      for (var oc = -1; oc <= grid.cols; oc++) {
        for (var orr = -1; orr <= grid.rows; orr++) {
          if (!inBounds(grid, oc, orr)) { outside[oc + "," + orr] = true; stack.push([oc, orr]); }
        }
      }
      while (stack.length) {
        var u = stack.pop();
        neighbors(grid, u[0], u[1]).forEach(function (v) {
          var vk = v[0] + "," + v[1];
          if (v[0] < -1 || v[0] > grid.cols || v[1] < -1 || v[1] > grid.rows || region[vk] || outside[vk]) return;
          outside[vk] = true;
          stack.push(v);
        });
      }
    }
    var out = Object.create(null);
    list.forEach(function (u) {
      neighbors(grid, u[0], u[1]).forEach(function (v) {
        var vk = v[0] + "," + v[1];
        if (region[vk] || (outside && !outside[vk])) return;
        var k = edgeKey(grid, u, v);
        if (k) out[k] = true;
      });
    });
    return Object.keys(out).sort();
  }

  // ---------- free canvas canonical geometry (mirrors BoardMap.kt) ----------
  function parsePoint(v) {
    if (!Array.isArray(v) || v.length !== 2) return null;
    var x = Number(v[0]), y = Number(v[1]);
    return isFinite(x) && isFinite(y) ? [x, y] : null;
  }

  function parsePoints(arr, maxPoints) {
    if (!Array.isArray(arr)) return [];
    var lim = maxPoints || MAX_VECTOR_POINTS;
    var out = [];
    for (var i = 0; i < arr.length && i < lim; i++) {
      var p = parsePoint(arr[i]);
      if (p) out.push(p);
    }
    return out;
  }

  function parseRectBounds(obj) {
    if (!obj || typeof obj !== "object") return null;
    var src = (obj.rect && typeof obj.rect === "object") ? obj.rect : obj;
    var x = Number(src.x), y = Number(src.y), w = Number(src.width), h = Number(src.height);
    if (isFinite(x) && isFinite(y) && isFinite(w) && isFinite(h) && w > 0 && h > 0) {
      return [x, y, x + w, y + h];
    }
    var from = parsePoint(src.from), to = parsePoint(src.to);
    if (from && to) {
      var x0 = Math.min(from[0], to[0]), y0 = Math.min(from[1], to[1]);
      var x1 = Math.max(from[0], to[0]), y1 = Math.max(from[1], to[1]);
      if (x1 > x0 && y1 > y0) return [x0, y0, x1, y1];
    }
    return null;
  }

  function parseCircle(obj) {
    if (!obj || typeof obj !== "object") return null;
    var src = (obj.circle && typeof obj.circle === "object") ? obj.circle : obj;
    var c = parsePoint(src.center);
    var r = Number(src.radius != null ? src.radius : src.r);
    if (!c || !isFinite(r) || r <= 0) return null;
    return [c[0], c[1], r];
  }

  function pointToSegmentDist(px, py, ax, ay, bx, by) {
    var dx = bx - ax, dy = by - ay;
    var lenSq = dx * dx + dy * dy;
    if (lenSq <= 1e-12) return Math.hypot(px - ax, py - ay);
    var t = clamp(((px - ax) * dx + (py - ay) * dy) / lenSq, 0, 1);
    return Math.hypot(px - (ax + t * dx), py - (ay + t * dy));
  }

  function cross2(ox, oy, ax, ay, bx, by) {
    return (ax - ox) * (by - oy) - (ay - oy) * (bx - ox);
  }

  function segmentsIntersect(ax, ay, bx, by, cx, cy, dx, dy) {
    var eps = 1e-9;
    if (Math.max(ax, bx) < Math.min(cx, dx) - eps || Math.max(cx, dx) < Math.min(ax, bx) - eps ||
        Math.max(ay, by) < Math.min(cy, dy) - eps || Math.max(cy, dy) < Math.min(ay, by) - eps) {
      return false;
    }
    var d1 = cross2(cx, cy, dx, dy, ax, ay);
    var d2 = cross2(cx, cy, dx, dy, bx, by);
    var d3 = cross2(ax, ay, bx, by, cx, cy);
    var d4 = cross2(ax, ay, bx, by, dx, dy);
    if (((d1 > eps && d2 < -eps) || (d1 < -eps && d2 > eps)) &&
        ((d3 > eps && d4 < -eps) || (d3 < -eps && d4 > eps))) {
      return true;
    }
    return pointToSegmentDist(ax, ay, cx, cy, dx, dy) <= 1e-6 ||
      pointToSegmentDist(bx, by, cx, cy, dx, dy) <= 1e-6 ||
      pointToSegmentDist(cx, cy, ax, ay, bx, by) <= 1e-6 ||
      pointToSegmentDist(dx, dy, ax, ay, bx, by) <= 1e-6;
  }

  function segmentToSegmentDist(ax, ay, bx, by, cx, cy, dx, dy) {
    if (segmentsIntersect(ax, ay, bx, by, cx, cy, dx, dy)) return 0;
    return Math.min(
      pointToSegmentDist(ax, ay, cx, cy, dx, dy),
      pointToSegmentDist(bx, by, cx, cy, dx, dy),
      pointToSegmentDist(cx, cy, ax, ay, bx, by),
      pointToSegmentDist(dx, dy, ax, ay, bx, by)
    );
  }

  function pointInPolygon(pts, x, y) {
    if (!Array.isArray(pts) || pts.length < 3) return false;
    var i, j, n = pts.length;
    for (i = 0; i < n; i++) {
      var a = pts[i], b = pts[(i + 1) % n];
      if (pointToSegmentDist(x, y, a[0], a[1], b[0], b[1]) <= 1e-6) return true;
    }
    var inside = false;
    j = n - 1;
    for (i = 0; i < n; i++) {
      var xi = pts[i][0], yi = pts[i][1], xj = pts[j][0], yj = pts[j][1];
      if ((yi > y) !== (yj > y)) {
        var xIntersect = xi + (y - yi) * (xj - xi) / (yj - yi);
        if (x < xIntersect) inside = !inside;
      }
      j = i;
    }
    return inside;
  }

  function catmullRomFlatten(pts, closed, stepsPerSpan) {
    if (!Array.isArray(pts) || pts.length < 2) return Array.isArray(pts) ? pts.slice() : [];
    var isClosed = !!closed;
    var n = pts.length;
    var steps = Math.max(1, trunc(numOr(stepsPerSpan, 16)));
    var spans = isClosed ? n : n - 1;
    function ptAt(idx) {
      return isClosed ? pts[((idx % n) + n) % n] : pts[clamp(idx, 0, n - 1)];
    }
    var out = [[pts[0][0], pts[0][1]]];
    for (var i = 0; i < spans; i++) {
      var p0 = ptAt(i - 1), p1 = ptAt(i), p2 = ptAt(i + 1), p3 = ptAt(i + 2);
      var c1x = p1[0] + (p2[0] - p0[0]) / 6;
      var c1y = p1[1] + (p2[1] - p0[1]) / 6;
      var c2x = p2[0] - (p3[0] - p1[0]) / 6;
      var c2y = p2[1] - (p3[1] - p1[1]) / 6;
      for (var s = 1; s <= steps; s++) {
        var t = s / steps, mt = 1 - t;
        var x = mt * mt * mt * p1[0] + 3 * mt * mt * t * c1x + 3 * mt * t * t * c2x + t * t * t * p2[0];
        var y = mt * mt * mt * p1[1] + 3 * mt * mt * t * c1y + 3 * mt * t * t * c2y + t * t * t * p2[1];
        out.push([x, y]);
      }
    }
    return out;
  }

  function catmullRomPathD(pts, closed) {
    if (!Array.isArray(pts) || pts.length < 2) return "";
    var isClosed = !!closed;
    var n = pts.length;
    var spans = isClosed ? n : n - 1;
    function ptAt(idx) {
      return isClosed ? pts[((idx % n) + n) % n] : pts[clamp(idx, 0, n - 1)];
    }
    var d = "M" + fixed(pts[0][0]) + " " + fixed(pts[0][1]);
    for (var i = 0; i < spans; i++) {
      var p0 = ptAt(i - 1), p1 = ptAt(i), p2 = ptAt(i + 1), p3 = ptAt(i + 2);
      var c1x = p1[0] + (p2[0] - p0[0]) / 6;
      var c1y = p1[1] + (p2[1] - p0[1]) / 6;
      var c2x = p2[0] - (p3[0] - p1[0]) / 6;
      var c2y = p2[1] - (p3[1] - p1[1]) / 6;
      d += "C" + fixed(c1x) + " " + fixed(c1y) + "," + fixed(c2x) + " " + fixed(c2y) + "," + fixed(p2[0]) + " " + fixed(p2[1]);
    }
    if (isClosed) d += "Z";
    return d;
  }

  function vectorStrokeWidth(vec) {
    if (!vec || typeof vec !== "object") return 2;
    var kind = vec.kind;
    var explicit = vec.strokeWidth != null ? Number(vec.strokeWidth)
      : ((kind === "bezier" || kind === "polyline") && vec.width != null ? Number(vec.width) : NaN);
    if (isFinite(explicit)) return clamp(explicit, 0.5, 64);
    switch (vec.borderPreset) {
      case "wall_thick": return 4.5;
      case "wall":
      case "door_open":
      case "door_closed":
      case "door_locked": return 3.0;
      case "wall_half": return 2.5;
      case "river_bank": return 3.2;
      case "glass": return 2.6;
      case "dashed":
      case "fence": return 1.8;
      case "dotted": return 1.5;
      case "hidden": return 0.0;
      default: return 2.0;
    }
  }

  function segmentIntersectsVector(ax, ay, bx, by, vec) {
    if (!vec || typeof vec !== "object") return false;
    var kind = vec.kind, pts, closed, flat, halfW, i, p, q, r;
    if (kind === "polyline") {
      pts = parsePoints(vec.points);
      if (pts.length < 2) return false;
      closed = vec.closed === true;
      if (closed && pts.length >= 3) {
        if (pointInPolygon(pts, ax, ay) || pointInPolygon(pts, bx, by)) return true;
        for (i = 0; i < pts.length; i++) {
          p = pts[i]; q = pts[(i + 1) % pts.length];
          if (segmentsIntersect(ax, ay, bx, by, p[0], p[1], q[0], q[1])) return true;
        }
        return false;
      }
      halfW = vectorStrokeWidth(vec) / 2;
      for (i = 0; i < pts.length - 1; i++) {
        p = pts[i]; q = pts[i + 1];
        if (segmentToSegmentDist(ax, ay, bx, by, p[0], p[1], q[0], q[1]) <= halfW + 1e-6) return true;
      }
      return false;
    }
    if (kind === "bezier") {
      pts = parsePoints(vec.points);
      if (pts.length < 2) return false;
      closed = vec.closed === true;
      flat = catmullRomFlatten(pts, closed, 16);
      if (closed && flat.length >= 3) {
        if (pointInPolygon(flat, ax, ay) || pointInPolygon(flat, bx, by)) return true;
        for (i = 0; i < flat.length; i++) {
          p = flat[i]; q = flat[(i + 1) % flat.length];
          if (segmentsIntersect(ax, ay, bx, by, p[0], p[1], q[0], q[1])) return true;
        }
        return false;
      }
      halfW = vectorStrokeWidth(vec) / 2;
      for (i = 0; i < flat.length - 1; i++) {
        p = flat[i]; q = flat[i + 1];
        if (segmentToSegmentDist(ax, ay, bx, by, p[0], p[1], q[0], q[1]) <= halfW + 1e-6) return true;
      }
      return false;
    }
    if (kind === "polygon") {
      pts = parsePoints(vec.points);
      if (pts.length < 3) return false;
      if (pointInPolygon(pts, ax, ay) || pointInPolygon(pts, bx, by)) return true;
      for (i = 0; i < pts.length; i++) {
        p = pts[i]; q = pts[(i + 1) % pts.length];
        if (segmentsIntersect(ax, ay, bx, by, p[0], p[1], q[0], q[1])) return true;
      }
      return false;
    }
    if (kind === "rect") {
      r = parseRectBounds(vec);
      if (!r) return false;
      var poly = [[r[0], r[1]], [r[2], r[1]], [r[2], r[3]], [r[0], r[3]]];
      if (pointInPolygon(poly, ax, ay) || pointInPolygon(poly, bx, by)) return true;
      for (i = 0; i < 4; i++) {
        p = poly[i]; q = poly[(i + 1) % 4];
        if (segmentsIntersect(ax, ay, bx, by, p[0], p[1], q[0], q[1])) return true;
      }
      return false;
    }
    if (kind === "ellipse" || kind === "circle") {
      var center = parsePoint(vec.center);
      var rx = Number(vec.rx != null ? vec.rx : (vec.radius != null ? vec.radius : vec.r));
      var ry = Number(vec.ry != null ? vec.ry : (vec.radius != null ? vec.radius : vec.r));
      if (!center || !isFinite(rx) || !isFinite(ry) || rx <= 0 || ry <= 0) return false;
      var u0 = (ax - center[0]) / rx, v0 = (ay - center[1]) / ry;
      var u1 = (bx - center[0]) / rx, v1 = (by - center[1]) / ry;
      return pointToSegmentDist(0, 0, u0, v0, u1, v1) <= 1 + 1e-6;
    }
    return false;
  }

  function pointInFreeZone(zone, x, y) {
    if (!zone || typeof zone !== "object") return false;
    var poly = parsePoints(zone.polygon || zone.points);
    if (poly.length >= 3) return pointInPolygon(poly, x, y);
    var c = parseCircle(zone);
    if (c) return Math.hypot(x - c[0], y - c[1]) <= c[2] + 1e-6;
    var r = parseRectBounds(zone);
    if (r) return x >= r[0] - 1e-6 && x <= r[2] + 1e-6 && y >= r[1] - 1e-6 && y <= r[3] + 1e-6;
    return false;
  }

  function polygonInteriorPoint(pts) {
    var area2 = 0, cx = 0, cy = 0, i, n = pts.length;
    for (i = 0; i < n; i++) {
      var x0 = pts[i][0], y0 = pts[i][1], x1 = pts[(i + 1) % n][0], y1 = pts[(i + 1) % n][1];
      var cr = x0 * y1 - x1 * y0;
      area2 += cr;
      cx += (x0 + x1) * cr;
      cy += (y0 + y1) * cr;
    }
    var centroid;
    if (Math.abs(area2) > 1e-6) {
      centroid = [cx / (3 * area2), cy / (3 * area2)];
    } else {
      var sx = 0, sy = 0;
      for (i = 0; i < n; i++) { sx += pts[i][0]; sy += pts[i][1]; }
      centroid = [sx / n, sy / n];
    }
    if (pointInPolygon(pts, centroid[0], centroid[1])) return centroid;
    // Scanline longest interior horizontal chord midpoint fallback.
    var ySeen = Object.create(null), ys = [];
    var minX = Infinity, maxX = -Infinity;
    for (i = 0; i < n; i++) {
      if (pts[i][0] < minX) minX = pts[i][0];
      if (pts[i][0] > maxX) maxX = pts[i][0];
      var yk = String(pts[i][1]);
      if (!ySeen[yk]) { ySeen[yk] = true; ys.push(pts[i][1]); }
    }
    ys.sort(function (a, b) { return a - b; });
    var minY = ys[0], maxY = ys[ys.length - 1];
    var midBoxX = (minX + maxX) / 2, midBoxY = (minY + maxY) / 2;
    var scanYs = [];
    for (i = 0; i < ys.length - 1; i++) {
      var mid = (ys[i] + ys[i + 1]) / 2;
      if (mid > ys[i] + 1e-9 && mid < ys[i + 1] - 1e-9) scanYs.push(mid);
    }
    if (maxY > minY + 1e-9) {
      for (var k = 1; k <= 31; k++) scanYs.push(minY + (maxY - minY) * k / 32);
    }
    var bestPt = null, bestLen = -1, bestCenterDist = Infinity;
    for (var si = 0; si < scanYs.length; si++) {
      var syVal = scanYs[si], xs = [];
      for (i = 0; i < n; i++) {
        var a = pts[i], b = pts[(i + 1) % n];
        if ((a[1] > syVal) !== (b[1] > syVal)) {
          xs.push(a[0] + (syVal - a[1]) * (b[0] - a[0]) / (b[1] - a[1]));
        }
      }
      if (xs.length < 2) continue;
      xs.sort(function (a, b) { return a - b; });
      for (var ki = 0; ki + 1 < xs.length; ki += 2) {
        var len = xs[ki + 1] - xs[ki];
        if (len > 1e-9) {
          var mx = (xs[ki] + xs[ki + 1]) / 2;
          var distC = Math.hypot(mx - midBoxX, syVal - midBoxY);
          if (len > bestLen + 1e-6 || (Math.abs(len - bestLen) <= 1e-6 && distC < bestCenterDist)) {
            bestLen = len;
            bestCenterDist = distC;
            bestPt = [mx, syVal];
          }
        }
      }
    }
    return bestPt || [pts[0][0], pts[0][1]];
  }

  function zoneInteriorPoint(zone, grid) {
    if (!zone || typeof zone !== "object") return null;
    if (!grid.free) {
      var cells = selectCells(grid, zone);
      if (!cells || !cells.length) return null;
      var sx = 0, sy = 0, i;
      for (i = 0; i < cells.length; i++) {
        var p = cellCenter(grid, cells[i][0], cells[i][1]);
        sx += p[0]; sy += p[1];
      }
      var cx = sx / cells.length, cy = sy / cells.length;
      var best = cells[0], bestD = Infinity;
      for (i = 0; i < cells.length; i++) {
        var q = cellCenter(grid, cells[i][0], cells[i][1]);
        var d = Math.hypot(q[0] - cx, q[1] - cy);
        if (d < bestD) { bestD = d; best = cells[i]; }
      }
      return cellCenter(grid, best[0], best[1]);
    }
    var poly = parsePoints(zone.polygon || zone.points);
    if (poly.length >= 3) {
      var pt = polygonInteriorPoint(poly);
      return [clamp(pt[0], 0, grid.worldWidth), clamp(pt[1], 0, grid.worldHeight)];
    }
    var cir = parseCircle(zone);
    if (cir) return [clamp(cir[0], 0, grid.worldWidth), clamp(cir[1], 0, grid.worldHeight)];
    var r = parseRectBounds(zone);
    if (r) return [clamp((r[0] + r[2]) / 2, 0, grid.worldWidth), clamp((r[1] + r[3]) / 2, 0, grid.worldHeight)];
    return null;
  }

  // ---------- hit testing and free vectors ----------
  function edgeAxisOf(key) {
    var m = SQUARE_KEY.exec(String(key));
    if (!m) return null;
    if (m[1] === "h") return "h:" + m[2];
    if (m[1] === "v") return "v:" + m[3];
    return null;
  }

  function hitTestEdge(grid, wx, wy, zoomScale, diagonalMode, axisHint) {
    if (!grid || grid.free) return null;
    var z = Math.max(0.25, numOr(zoomScale, 1));
    var sMin = grid.hex ? grid.cellSize : Math.min(grid.cellSize, grid.cellHeight);
    var tol = clamp(12 / z, 0.16 * sMin, 0.36 * sMin);
    var cell = pointToCell(grid, wx, wy);
    var c = cell[0], r = cell[1];
    var candSet = Object.create(null), cands = [];
    function addCand(raw) {
      var nk = normalizeEdgeKey(grid, raw);
      if (nk && !candSet[nk]) { candSet[nk] = true; cands.push(nk); }
    }
    if (!grid.hex) {
      if (c >= -1 && c <= grid.cols && r >= -1 && r <= grid.rows) {
        addCand("h:" + r + ":" + c);
        addCand("h:" + (r + 1) + ":" + c);
        addCand("v:" + r + ":" + c);
        addCand("v:" + r + ":" + (c + 1));
        if (diagonalMode && inBounds(grid, c, r)) {
          addCand("d1:" + r + ":" + c);
          addCand("d2:" + r + ":" + c);
        }
      }
    } else {
      var nb = neighbors(grid, c, r);
      var inside = inBounds(grid, c, r);
      for (var d = 0; d < 6; d++) {
        if (inside || inBounds(grid, nb[d][0], nb[d][1])) {
          var hk = edgeKey(grid, [c, r], nb[d]);
          if (hk && !candSet[hk]) { candSet[hk] = true; cands.push(hk); }
        }
      }
    }
    var bestKey = null, bestScore = Infinity;
    for (var i = 0; i < cands.length; i++) {
      var key = cands[i];
      var s = edgeSegment(grid, key);
      if (!s) continue;
      var ax = s[0], ay = s[1], bx = s[2], by = s[3];
      var dx = bx - ax, dy = by - ay, lenSq = dx * dx + dy * dy;
      if (lenSq <= 1e-9) continue;
      var len = Math.sqrt(lenSq);
      var tRaw = ((wx - ax) * dx + (wy - ay) * dy) / lenSq;
      var eps = Math.min(0.18, tol * 0.45 / len);
      if (tRaw < eps || tRaw > 1 - eps) continue;
      var dist = Math.hypot(wx - (ax + tRaw * dx), wy - (ay + tRaw * dy));
      if (dist > tol) continue;
      var score = dist;
      if (axisHint && !grid.hex) {
        var axKey = edgeAxisOf(key);
        if (axKey && (axisHint === axKey || axisHint === axKey.charAt(0))) score *= 0.75;
      }
      if (score < bestScore) { bestScore = score; bestKey = key; }
    }
    return bestKey;
  }

  function sortedVectors(layer) {
    var raw = layer && Array.isArray(layer.vectors) ? layer.vectors.slice(0, MAX_VECTORS) : [];
    var indexed = [];
    for (var i = 0; i < raw.length; i++) {
      if (raw[i] && typeof raw[i] === "object") indexed.push({ v: raw[i], idx: i, z: numOr(raw[i].zIndex, 0) });
    }
    indexed.sort(function (a, b) { return a.z !== b.z ? a.z - b.z : a.idx - b.idx; });
    return indexed.map(function (it) { return it.v; });
  }

  function hitTestVector(layer, wx, wy, tol) {
    var t = Math.max(4, numOr(tol, 8));
    var vecs = sortedVectors(layer);
    for (var i = vecs.length - 1; i >= 0; i--) {
      var v = vecs[i], kind = v.kind, pts, closed, flat, j, p, q, hitTol;
      if (kind === "polygon") {
        pts = parsePoints(v.points);
        if (pts.length < 3) continue;
        if (pointInPolygon(pts, wx, wy)) return v;
        for (j = 0; j < pts.length; j++) {
          p = pts[j]; q = pts[(j + 1) % pts.length];
          if (pointToSegmentDist(wx, wy, p[0], p[1], q[0], q[1]) <= t) return v;
        }
      } else if (kind === "rect") {
        var r = parseRectBounds(v);
        if (!r) continue;
        if (wx >= r[0] - t && wx <= r[2] + t && wy >= r[1] - t && wy <= r[3] + t) return v;
      } else if (kind === "ellipse" || kind === "circle") {
        var c = parsePoint(v.center);
        var rx = Number(v.rx != null ? v.rx : (v.radius != null ? v.radius : v.r));
        var ry = Number(v.ry != null ? v.ry : (v.radius != null ? v.radius : v.r));
        if (!c || !isFinite(rx) || !isFinite(ry) || rx <= 0 || ry <= 0) continue;
        var nx = (wx - c[0]) / (rx + t), ny = (wy - c[1]) / (ry + t);
        if (nx * nx + ny * ny <= 1) return v;
      } else if (kind === "polyline") {
        pts = parsePoints(v.points);
        if (pts.length < 2) continue;
        closed = v.closed === true;
        if (closed && pts.length >= 3 && pointInPolygon(pts, wx, wy)) return v;
        hitTol = Math.max(t, vectorStrokeWidth(v) / 2 + 2);
        var pCount = closed ? pts.length : pts.length - 1;
        for (j = 0; j < pCount; j++) {
          p = pts[j]; q = pts[(j + 1) % pts.length];
          if (pointToSegmentDist(wx, wy, p[0], p[1], q[0], q[1]) <= hitTol) return v;
        }
      } else if (kind === "bezier") {
        pts = parsePoints(v.points);
        if (pts.length < 2) continue;
        closed = v.closed === true;
        flat = catmullRomFlatten(pts, closed, 16);
        if (closed && flat.length >= 3 && pointInPolygon(flat, wx, wy)) return v;
        hitTol = Math.max(t, vectorStrokeWidth(v) / 2 + 2);
        for (j = 0; j < flat.length - 1; j++) {
          p = flat[j]; q = flat[j + 1];
          if (pointToSegmentDist(wx, wy, p[0], p[1], q[0], q[1]) <= hitTol) return v;
        }
      }
    }
    return null;
  }

  // ---------- Fog of War pure functions (mirrors BoardMap.kt) ----------
  function isCellRevealed(grid, fog, c, r) {
    if (!fog || typeof fog !== "object" || fog.enabled !== true) return true;
    var defaultHidden = fog.defaultHidden !== false;
    var rectKey = defaultHidden ? "revealedRects" : "hiddenRects";
    var cellKey = defaultHidden ? "revealedCells" : "hiddenCells";
    var inException = false;
    var rects = Array.isArray(fog[rectKey]) ? fog[rectKey] : [];
    for (var i = 0; i < rects.length; i++) {
      var rect = rects[i];
      if (!rect || typeof rect !== "object") continue;
      var from = parseCell(rect.from), to = parseCell(rect.to);
      if (!from || !to) continue;
      var c0 = Math.min(from[0], to[0]), c1 = Math.max(from[0], to[0]);
      var r0 = Math.min(from[1], to[1]), r1 = Math.max(from[1], to[1]);
      if (c >= c0 && c <= c1 && r >= r0 && r <= r1) { inException = true; break; }
    }
    if (!inException) {
      var cells = Array.isArray(fog[cellKey]) ? fog[cellKey] : [];
      for (var j = 0; j < cells.length; j++) {
        var cc = parseCell(cells[j]);
        if (cc && cc[0] === c && cc[1] === r) { inException = true; break; }
      }
    }
    return defaultHidden ? inException : !inException;
  }

  function packGridFog(grid, exceptionCells, defaultHidden, enabled) {
    var defHide = defaultHidden !== false;
    var isOn = enabled !== false;
    var byRow = Object.create(null);
    function addCell(c, r) {
      if (!inBounds(grid, c, r)) return;
      if (!byRow[r]) byRow[r] = [];
      byRow[r].push(c);
    }
    if (Array.isArray(exceptionCells)) {
      for (var i = 0; i < exceptionCells.length; i++) {
        var p = parseCell(exceptionCells[i]);
        if (p) addCell(p[0], p[1]);
      }
    } else if (exceptionCells && typeof exceptionCells === "object") {
      Object.keys(exceptionCells).forEach(function (k) {
        if (!exceptionCells[k]) return;
        var parts = k.split(",");
        if (parts.length === 2) addCell(parseInt(parts[0], 10), parseInt(parts[1], 10));
      });
    }
    var rowKeys = Object.keys(byRow).map(Number).sort(function (a, b) { return a - b; });
    var finished = [], active = Object.create(null), activeKeys = [], prevRow = -999999;
    for (var ri = 0; ri < rowKeys.length; ri++) {
      var r = rowKeys[ri];
      if (r !== prevRow + 1 && activeKeys.length) {
        for (var ai = 0; ai < activeKeys.length; ai++) finished.push(active[activeKeys[ai]]);
        active = Object.create(null); activeKeys = [];
      }
      var colsRaw = byRow[r].sort(function (a, b) { return a - b; });
      var runs = [], idx = 0;
      while (idx < colsRaw.length) {
        var start = colsRaw[idx], end = start;
        while (idx + 1 < colsRaw.length && colsRaw[idx + 1] <= end + 1) {
          idx++;
          if (colsRaw[idx] > end) end = colsRaw[idx];
        }
        runs.push([start, end]);
        idx++;
      }
      var nextActive = Object.create(null), nextKeys = [];
      for (var ru = 0; ru < runs.length; ru++) {
        var rk = runs[ru][0] + ":" + runs[ru][1];
        if (active[rk]) {
          active[rk].r1 = r;
          nextActive[rk] = active[rk];
          delete active[rk];
        } else {
          nextActive[rk] = { c0: runs[ru][0], c1: runs[ru][1], r0: r, r1: r };
        }
        nextKeys.push(rk);
      }
      for (var ak = 0; ak < activeKeys.length; ak++) {
        if (active[activeKeys[ak]]) finished.push(active[activeKeys[ak]]);
      }
      active = nextActive; activeKeys = nextKeys; prevRow = r;
    }
    for (var fi = 0; fi < activeKeys.length; fi++) finished.push(active[activeKeys[fi]]);
    finished.sort(function (a, b) {
      return a.r0 !== b.r0 ? a.r0 - b.r0 : a.c0 !== b.c0 ? a.c0 - b.c0 : a.r1 !== b.r1 ? a.r1 - b.r1 : a.c1 - b.c1;
    });
    var rects = [], singles = [];
    for (var s = 0; s < finished.length; s++) {
      var rc = finished[s];
      if (rc.c0 === rc.c1 && rc.r0 === rc.r1) singles.push([rc.c0, rc.r0]);
      else rects.push({ from: [rc.c0, rc.r0], to: [rc.c1, rc.r1] });
    }
    var out = { enabled: isOn, defaultHidden: defHide };
    out[defHide ? "revealedRects" : "hiddenRects"] = rects;
    out[defHide ? "revealedCells" : "hiddenCells"] = singles;
    return out;
  }

  function pointInFogShape(shape, x, y) {
    if (!shape || typeof shape !== "object") return false;
    var kind = shape.kind;
    if (kind === "circle") {
      var c = parseCircle(shape);
      return !!(c && Math.hypot(x - c[0], y - c[1]) <= c[2] + 1e-6);
    }
    if (kind === "rect") {
      var r = parseRectBounds(shape);
      return !!(r && x >= r[0] - 1e-6 && x <= r[2] + 1e-6 && y >= r[1] - 1e-6 && y <= r[3] + 1e-6);
    }
    if (kind === "polygon") {
      var pts = parsePoints(shape.points || shape.polygon);
      return pts.length >= 3 && pointInPolygon(pts, x, y);
    }
    return pointInFreeZone(shape, x, y);
  }

  function isPointRevealed(fog, x, y) {
    if (!fog || typeof fog !== "object" || fog.enabled !== true) return true;
    var defaultHidden = fog.defaultHidden !== false;
    var revealed = !defaultHidden;
    var i, r, pts, c;
    if (Array.isArray(fog.revealedRects)) {
      for (i = 0; i < fog.revealedRects.length; i++) {
        r = parseRectBounds(fog.revealedRects[i]);
        if (r && x >= r[0] - 1e-6 && x <= r[2] + 1e-6 && y >= r[1] - 1e-6 && y <= r[3] + 1e-6) revealed = true;
      }
    }
    if (Array.isArray(fog.revealedPolygons)) {
      for (i = 0; i < fog.revealedPolygons.length; i++) {
        var elP = fog.revealedPolygons[i];
        pts = Array.isArray(elP) ? parsePoints(elP) : (elP && typeof elP === "object" ? parsePoints(elP.points || elP.polygon) : []);
        if (pts.length >= 3 && pointInPolygon(pts, x, y)) revealed = true;
      }
    }
    if (Array.isArray(fog.revealedCircles)) {
      for (i = 0; i < fog.revealedCircles.length; i++) {
        c = parseCircle(fog.revealedCircles[i]);
        if (c && Math.hypot(x - c[0], y - c[1]) <= c[2] + 1e-6) revealed = true;
      }
    }
    if (Array.isArray(fog.shapes)) {
      var lim = Math.min(fog.shapes.length, MAX_FOG_SHAPES);
      for (i = 0; i < lim; i++) {
        var sh = fog.shapes[i];
        if (sh && typeof sh === "object" && pointInFogShape(sh, x, y)) {
          revealed = sh.op !== "cover";
        }
      }
    }
    return revealed;
  }

  // ---------- preserveAspectRatio="xMidYMid meet" exact transforms (10-15) ----------
  function meetMetrics(vpW, vpH, W, H) {
    var w = W > 0 ? W : 1, h = H > 0 ? H : 1;
    var vw = vpW > 0 ? vpW : w, vh = vpH > 0 ? vpH : h;
    var scale = Math.min(vw / w, vh / h);
    var ox = (vw - w * scale) / 2;
    var oy = (vh - h * scale) / 2;
    return { scale: scale, ox: ox, oy: oy, vpW: vw, vpH: vh };
  }

  function clientToWorld(vp, v, W, H, clientX, clientY) {
    var rect = vp && typeof vp.getBoundingClientRect === "function"
      ? vp.getBoundingClientRect()
      : { left: 0, top: 0, width: (vp && vp.clientWidth) || W, height: (vp && vp.clientHeight) || H };
    var vpW = (vp && vp.clientWidth) || rect.width || W;
    var vpH = (vp && vp.clientHeight) || rect.height || H;
    var m = meetMetrics(vpW, vpH, W, H);
    var zoom = v && v.zoom > 0 ? v.zoom : 1;
    var tx = v ? numOr(v.tx, 0) : 0;
    var ty = v ? numOr(v.ty, 0) : 0;
    var sx = (clientX - rect.left - tx) / zoom;
    var sy = (clientY - rect.top - ty) / zoom;
    return [(sx - m.ox) / m.scale, (sy - m.oy) / m.scale];
  }

  function worldToStagePct(wx, wy, W, H, vpW, vpH) {
    if (vpW > 0 && vpH > 0) {
      var m = meetMetrics(vpW, vpH, W, H);
      return [(m.ox + wx * m.scale) / vpW * 100, (m.oy + wy * m.scale) / vpH * 100];
    }
    return [wx / (W || 1) * 100, wy / (H || 1) * 100];
  }

  // ---------- selections & rasterization (mirrors BoardMap.rasterize) ----------
  function parseCell(v) {
    if (!Array.isArray(v) || v.length !== 2) return null;
    var c = Number(v[0]), r = Number(v[1]);
    return isFinite(c) && isFinite(r) ? [trunc(c), trunc(r)] : null;
  }

  function rectCells(grid, a, b) {
    var out = [];
    var c0 = Math.max(0, Math.min(a[0], b[0])), c1 = Math.min(grid.cols - 1, Math.max(a[0], b[0]));
    var r0 = Math.max(0, Math.min(a[1], b[1])), r1 = Math.min(grid.rows - 1, Math.max(a[1], b[1]));
    for (var r = r0; r <= r1; r++) for (var c = c0; c <= c1; c++) out.push([c, r]);
    return out;
  }

  /** Cells named by `cells`, `from`/`to` or `disk`, clipped to the grid; null when none is given. */
  function selectCells(grid, obj) {
    if (!obj || typeof obj !== "object") return null;
    if (Array.isArray(obj.cells)) {
      var seen = Object.create(null);
      return obj.cells.map(parseCell).filter(function (c) {
        if (!c || !inBounds(grid, c[0], c[1]) || seen[c[0] + "," + c[1]]) return false;
        seen[c[0] + "," + c[1]] = true;
        return true;
      });
    }
    var from = parseCell(obj.from), to = parseCell(obj.to);
    if (from && to) return rectCells(grid, from, to);
    if (obj.disk && typeof obj.disk === "object") {
      var center = parseCell(obj.disk.center);
      if (!center) return [];
      var radius = clamp(trunc(numOr(obj.disk.radius, 0)), 0, MAX_SIDE), out = [];
      for (var c = Math.max(0, center[0] - radius - 1); c <= Math.min(grid.cols - 1, center[0] + radius + 1); c++) {
        for (var r = Math.max(0, center[1] - radius - 1); r <= Math.min(grid.rows - 1, center[1] + radius + 1); r++) {
          if (distance(grid, center, [c, r]) <= radius) out.push([c, r]);
        }
      }
      return out;
    }
    return null;
  }

  var EDGE_STYLE_KEYS = ["preset", "width", "dash", "color", "opacity", "double", "passable"];
  var CELL_STYLE_KEYS = ["fill", "pattern", "patternRotate"];

  function pick(obj, keys) {
    var out = {};
    keys.forEach(function (k) { if (obj[k] != null) out[k] = obj[k]; });
    return out;
  }

  function resolveEdgeRef(grid, ref) {
    if (typeof ref === "string") return normalizeEdgeKey(grid, ref.trim());
    if (!ref || typeof ref !== "object") return null;
    if (ref.key != null) return resolveEdgeRef(grid, ref.key);
    if (Array.isArray(ref.between)) {
      var a = parseCell(ref.between[0]), b = parseCell(ref.between[1]);
      return a && b ? edgeKey(grid, a, b) : null;
    }
    if (ref.cell_edge && typeof ref.cell_edge === "object") {
      var cell = parseCell(ref.cell_edge.cell);
      var idx = sides(grid).indexOf(String(ref.cell_edge.side || "").trim().toUpperCase());
      if (!cell || idx < 0 || !inBounds(grid, cell[0], cell[1])) return null;
      return edgeKey(grid, cell, neighbors(grid, cell[0], cell[1])[idx]);
    }
    return null;
  }

  /** Returns { cells: {"c,r": style}, edges: {key: style} } after rules, then sparse cells / edges (literal null erases). */
  function rasterize(grid, layer) {
    var cells = Object.create(null), edges = Object.create(null);
    if (grid.free) return { cells: cells, edges: edges };
    var rules = Array.isArray(layer && layer.rules) ? layer.rules.slice(0, MAX_RULES) : [];
    rules.forEach(function (rule) {
      if (!rule || typeof rule !== "object") return;
      var sel, style;
      switch (rule.op) {
        case "rect_fill":
        case "cells_fill":
          sel = selectCells(grid, rule);
          if (!sel) return;
          style = pick(rule, CELL_STYLE_KEYS);
          sel.forEach(function (c) { cells[c[0] + "," + c[1]] = style; });
          return;
        case "cells_clear":
          (selectCells(grid, rule) || []).forEach(function (c) { delete cells[c[0] + "," + c[1]]; });
          return;
        case "rect_border":
        case "region_border":
          sel = selectCells(grid, rule);
          if (!sel) return;
          style = pick(rule, EDGE_STYLE_KEYS);
          regionBorder(grid, sel, rule.op === "rect_border" || rule.outerOnly === true).forEach(function (k) { edges[k] = style; });
          if (Array.isArray(rule.openings)) {
            rule.openings.forEach(function (o) {
              var k = o && typeof o === "object" ? resolveEdgeRef(grid, o) : null;
              if (k) edges[k] = pick(o, EDGE_STYLE_KEYS);
            });
          }
          return;
        case "edge_line":
          if (grid.hex) return;
          var a = parseCell(rule.from), b = parseCell(rule.to);
          if (!a || !b || (a[0] !== b[0] && a[1] !== b[1])) return;
          style = pick(rule, EDGE_STYLE_KEYS);
          var k, i;
          if (a[1] === b[1]) {
            if (a[1] >= 0 && a[1] <= grid.rows) {
              var cStart = Math.max(0, Math.min(a[0], b[0])), cEnd = Math.min(grid.cols, Math.max(a[0], b[0]));
              for (i = cStart; i < cEnd; i++) { k = normalizeEdgeKey(grid, "h:" + a[1] + ":" + i); if (k) edges[k] = style; }
            }
          } else {
            if (a[0] >= 0 && a[0] <= grid.cols) {
              var rStart = Math.max(0, Math.min(a[1], b[1])), rEnd = Math.min(grid.rows, Math.max(a[1], b[1]));
              for (i = rStart; i < rEnd; i++) { k = normalizeEdgeKey(grid, "v:" + i + ":" + a[0]); if (k) edges[k] = style; }
            }
          }
          return;
        case "edge_clear_rect":
          sel = selectCells(grid, rule);
          if (!sel) return;
          var inSel = Object.create(null);
          sel.forEach(function (c) { inSel[c[0] + "," + c[1]] = true; });
          sel.forEach(function (u) {
            neighbors(grid, u[0], u[1]).forEach(function (v) {
              if (!inSel[v[0] + "," + v[1]]) return;
              var ek = edgeKey(grid, u, v);
              if (ek) edges[ek] = { preset: "hidden" };
            });
          });
          return;
        default:
          return;
      }
    });
    if (layer && layer.cells && typeof layer.cells === "object") {
      Object.keys(layer.cells).slice(0, MAX_CELL_ENTRIES).forEach(function (key) {
        if (!own(layer.cells, key)) return;
        var parts = key.split(",");
        if (parts.length !== 2) return;
        var c = parseInt(parts[0], 10), r = parseInt(parts[1], 10);
        if (!isFinite(c) || !isFinite(r) || !inBounds(grid, c, r)) return;
        var v = layer.cells[key], ck = c + "," + r;
        if (v && typeof v === "object" && !Array.isArray(v)) cells[ck] = Object.assign({}, cells[ck] || {}, v);
        else delete cells[ck];
      });
    }
    if (layer && layer.edges && typeof layer.edges === "object") {
      Object.keys(layer.edges).slice(0, MAX_EDGE_ENTRIES).forEach(function (key) {
        if (!own(layer.edges, key)) return;
        var nk = normalizeEdgeKey(grid, key);
        if (!nk) return;
        var v = layer.edges[key];
        if (v && typeof v === "object" && !Array.isArray(v)) edges[nk] = v;
        else delete edges[nk];
      });
    }
    return { cells: cells, edges: edges };
  }

  // ---------- terrain drawing ----------
  var FILL_TOKENS = {
    "surface-low": "var(--rk-surface-low)",
    "surface-2": "var(--rk-surface-2)",
    "accent-soft": "color-mix(in srgb, var(--rk-accent) 16%, transparent)",
    "info-soft": "color-mix(in srgb, var(--rk-info) 18%, transparent)",
    "ok-soft": "color-mix(in srgb, var(--rk-ok) 16%, transparent)",
    "warn-soft": "color-mix(in srgb, var(--rk-warn) 18%, transparent)",
    "danger-soft": "color-mix(in srgb, var(--rk-danger) 18%, transparent)",
    "muted-soft": "color-mix(in srgb, var(--rk-fg) 10%, transparent)"
  };
  var FG = "var(--rk-fg)";
  function mixFg(pct) { return "color-mix(in srgb, var(--rk-fg) " + pct + "%, transparent)"; }

  var PATTERNS = {
    hatch: [8, 8, [["path", { d: "M-2,2 l4,-4 M0,8 l8,-8 M6,10 l4,-4", stroke: mixFg(22), "stroke-width": 1 }]]],
    crosshatch: [8, 8, [["path", { d: "M0,8 l8,-8 M-2,2 l4,-4 M6,10 l4,-4 M0,0 l8,8 M-2,6 l4,4 M6,-2 l4,4", stroke: mixFg(24), "stroke-width": 0.9 }]]],
    dots: [8, 8, [["circle", { cx: 2, cy: 2, r: 0.9, fill: mixFg(24) }], ["circle", { cx: 6, cy: 6, r: 0.9, fill: mixFg(18) }]]],
    water: [16, 10, [["path", { d: "M0,3 Q4,1 8,3 T16,3 M0,8 Q4,6 8,8 T16,8", fill: "none", stroke: "color-mix(in srgb, var(--rk-info) 42%, transparent)", "stroke-width": 1, "stroke-linecap": "round" }]]],
    wood: [16, 8, [["path", { d: "M0,4 H16 M0,8 H16 M6,0 V4 M13,4 V8", fill: "none", stroke: mixFg(16), "stroke-width": 0.85 }]]],
    tile: [12, 12, [["path", { d: "M12,0 H0 V12", fill: "none", stroke: mixFg(13), "stroke-width": 0.75 }]]],
    foliage: [14, 14, [
      ["circle", { cx: 4, cy: 5, r: 2.2, fill: "none", stroke: "color-mix(in srgb, var(--rk-ok) 38%, transparent)", "stroke-width": 0.9 }],
      ["circle", { cx: 10.5, cy: 10, r: 1.8, fill: "none", stroke: "color-mix(in srgb, var(--rk-ok) 32%, transparent)", "stroke-width": 0.9 }],
      ["circle", { cx: 10, cy: 3.5, r: 0.9, fill: "color-mix(in srgb, var(--rk-ok) 34%, transparent)" }]]],
    stairs: [8, 8, [["path", { d: "M0,2 H8 M0,5 H8 M0,8 H8", fill: "none", stroke: mixFg(30), "stroke-width": 1 }]]],
    shadow: [6, 6, [["rect", { width: 6, height: 6, fill: "color-mix(in srgb, var(--rk-bg) 32%, transparent)" }], ["path", { d: "M0,6 L6,0", stroke: "color-mix(in srgb, var(--rk-bg) 42%, transparent)", "stroke-width": 1.2 }]]]
  };

  var EDGE_PRESET_LIST = [
    "wall_thick", "wall", "wall_half", "door_open", "door_closed", "door_locked",
    "glass", "fence", "river_bank", "dashed", "dotted", "hidden"
  ];

  var patternCounter = 0;

  /**
   * Computes max map viewport height in px from window.innerHeight (Ruling 10-14):
   * - Falls back to 560 only when innerHeight <= 0 (Android WebView initial 0px layout);
   * - When IME / short screen makes 0 < ih <= 240, uses max(120, round(ih * 0.65));
   * - When editing, subtracts 112px for compact top bar + bottom dock so the whole editor stays on screen.
   */
  function maxViewportHeight(isEditing) {
    var ih = typeof window !== "undefined" ? numOr(window.innerHeight, 0) : 0;
    var base;
    if (ih <= 0) base = 560;
    else if (ih <= 240) base = Math.max(120, Math.round(ih * 0.65));
    else base = Math.min(560, Math.max(180, Math.round(ih * 0.72)));
    return isEditing ? Math.max(120, base - 112) : base;
  }

  function applyViewportSize(vp, isEditing) {
    var ratio = numOr(vp && vp.dataset && vp.dataset.ratio, 0);
    var ed = typeof isEditing === "boolean" ? isEditing : (vp && vp.dataset && vp.dataset.editing === "1");
    if (ratio > 0) vp.style.width = "min(100%, " + fixed(maxViewportHeight(ed) * ratio) + "px)";
  }

  if (typeof window !== "undefined" && typeof window.addEventListener === "function") {
    window.addEventListener("resize", function () {
      if (typeof document === "undefined" || typeof document.querySelectorAll !== "function") return;
      var list = document.querySelectorAll(".rk-map2-vp");
      for (var i = 0; i < list.length; i++) applyViewportSize(list[i]);
    });
  }

  /** Outline of one cell as path data (tiles shrink by the gap; square tiles may be rounded). */
  function cellPath(grid, c, r) {
    var ctr = cellCenter(grid, c, r);
    if (grid.hex) {
      var R = grid.cellSize / SQRT3, d = "";
      for (var k = 0; k < 6; k++) {
        var v = hexVertex(grid, ctr[0], ctr[1], R, k);
        d += (k ? "L" : "M") + fixed(v[0]) + " " + fixed(v[1]);
      }
      return d + "Z";
    }
    var w = grid.cellSize, h = grid.cellHeight, x = ctr[0] - w / 2, y = ctr[1] - h / 2;
    var rad = Math.min(grid.radius, w / 2, h / 2);
    if (!rad) return "M" + fixed(x) + " " + fixed(y) + "h" + fixed(w) + "v" + fixed(h) + "h" + fixed(-w) + "Z";
    return "M" + fixed(x + rad) + " " + fixed(y) + "h" + fixed(w - 2 * rad) + "a" + rad + " " + rad + " 0 0 1 " + rad + " " + rad +
      "v" + fixed(h - 2 * rad) + "a" + rad + " " + rad + " 0 0 1 " + (-rad) + " " + rad + "h" + fixed(2 * rad - w) +
      "a" + rad + " " + rad + " 0 0 1 " + (-rad) + " " + (-rad) + "v" + fixed(2 * rad - h) + "a" + rad + " " + rad + " 0 0 1 " + rad + " " + (-rad) + "Z";
  }

  /** Seamless lattice cell polygon for Fog of War (no inter-tile gaps). */
  function latticeCellPath(grid, c, r) {
    if (grid.hex) {
      var ctr = cellCenter(grid, c, r), rg = (grid.cellSize + grid.gap) / SQRT3, d = "";
      for (var k = 0; k < 6; k++) {
        var v = hexVertex(grid, ctr[0], ctr[1], rg, k);
        d += (k ? "L" : "M") + fixed(v[0]) + " " + fixed(v[1]);
      }
      return d + "Z";
    }
    var a = squareVertex(grid, c, r), b = squareVertex(grid, c + 1, r + 1);
    return "M" + fixed(a[0]) + " " + fixed(a[1]) + "H" + fixed(b[0]) + "V" + fixed(b[1]) + "H" + fixed(a[0]) + "Z";
  }

  function makeEdgePenCollector() {
    var pens = Object.create(null), order = [];
    return {
      pen: function (attrs, d) {
        var sig = JSON.stringify(attrs);
        if (!pens[sig]) { pens[sig] = { attrs: attrs, d: [] }; order.push(sig); }
        pens[sig].d.push(d);
      },
      finish: function () { return order.map(function (sig) { return pens[sig]; }); }
    };
  }

  function emitEdgeSegment(collector, api, A, B, style) {
    function seg(a, b) { return "M" + fixed(a[0]) + " " + fixed(a[1]) + "L" + fixed(b[0]) + " " + fixed(b[1]); }
    function dot(p, r) { return "M" + fixed(p[0] - r) + " " + fixed(p[1]) + "a" + r + " " + r + " 0 1 0 " + 2 * r + " 0a" + r + " " + r + " 0 1 0 " + (-2 * r) + " 0"; }
    function stroke(color, width, extra) {
      var a = { fill: "none", stroke: color, "stroke-width": width, "stroke-linecap": "round", "stroke-linejoin": "round" };
      if (extra) Object.keys(extra).forEach(function (k) { a[k] = extra[k]; });
      return a;
    }
    var L = Math.hypot(B[0] - A[0], B[1] - A[1]) || 1;
    var T = [(B[0] - A[0]) / L, (B[1] - A[1]) / L], N = [-T[1], T[0]];
    function at(t, n) { return [A[0] + T[0] * L * t + N[0] * (n || 0), A[1] + T[1] * L * t + N[1] * (n || 0)]; }
    var custom = api.safeCss(style.color || style.stroke);
    switch (style.preset) {
      case "hidden": return;
      case "wall_thick": collector.pen(stroke(custom || FG, 4.5), seg(A, B)); return;
      case "wall": collector.pen(stroke(custom || FG, 3), seg(A, B)); return;
      case "wall_half":
        collector.pen(stroke(custom || "color-mix(in srgb, var(--rk-fg) 68%, var(--rk-bg))", 2.5), seg(A, B));
        collector.pen(stroke("var(--rk-surface-2)", 0.8), seg(A, B));
        return;
      case "dashed": collector.pen(stroke(custom || mixFg(55), 1.8, { "stroke-dasharray": "5 4" }), seg(A, B)); return;
      case "dotted": collector.pen(stroke(custom || mixFg(48), 1.5, { "stroke-dasharray": "1.5 3.5" }), seg(A, B)); return;
      case "glass":
        collector.pen(stroke("color-mix(in srgb, var(--rk-info) 18%, transparent)", 2.6, { "stroke-linecap": "butt" }), seg(A, B));
        collector.pen(stroke(custom || "var(--rk-info)", 1.1), seg(at(0, 1.3), at(1, 1.3)) + seg(at(0, -1.3), at(1, -1.3)));
        return;
      case "door_open":
      case "door_closed":
      case "door_locked":
        collector.pen(stroke(FG, 3), seg(A, at(0.18)) + seg(at(0.82), B));
        if (style.preset === "door_open") {
          var hinge = at(0.18), ang = 55 * Math.PI / 180;
          var dir = [T[0] * Math.cos(ang) + N[0] * Math.sin(ang), T[1] * Math.cos(ang) + N[1] * Math.sin(ang)];
          collector.pen(stroke(custom || "var(--rk-accent)", 1.6), seg(hinge, [hinge[0] + dir[0] * 0.58 * L, hinge[1] + dir[1] * 0.58 * L]));
        } else {
          var lockColor = custom || (style.preset === "door_locked" ? "var(--rk-danger)" : "var(--rk-accent)");
          collector.pen(stroke(lockColor, 2.8, { "stroke-linecap": "butt" }), seg(at(0.2), at(0.8)));
          if (style.preset === "door_locked") collector.pen({ fill: lockColor, stroke: "var(--rk-bg)", "stroke-width": 1 }, dot(at(0.5), 2.8));
        }
        return;
      case "fence":
        var fc = custom || "color-mix(in srgb, var(--rk-fg) 72%, var(--rk-muted))";
        collector.pen(stroke(fc, 1.5), seg(A, B) + [0.25, 0.5, 0.75].map(function (t) { return seg(at(t, -1.75), at(t, 1.75)); }).join(""));
        collector.pen({ fill: fc }, [0.25, 0.5, 0.75].map(function (t) { return dot(at(t), 1.8); }).join(""));
        return;
      case "river_bank":
        collector.pen(stroke(custom || "var(--rk-info)", 3.2, { opacity: 0.85 }), seg(A, B));
        collector.pen(stroke(custom || "var(--rk-info)", 1, { opacity: 0.45, "stroke-dasharray": "4 3" }), seg(at(0, 1.8), at(1, 1.8)));
        return;
      default:
        var w = clamp(numOr(style.strokeWidth != null ? style.strokeWidth : style.width, 2), 0.5, 64);
        var extra = {};
        if (style.dash && style.dash !== "solid") extra["stroke-dasharray"] = style.dash === "dashed" ? "5 4" : style.dash === "dotted" ? "1.5 3.5" : String(style.dash).replace(/[^0-9.\s]/g, "");
        if (style.opacity != null) extra.opacity = clamp(numOr(style.opacity, 1), 0.1, 1);
        var color = custom || FG;
        if (style.double === true) collector.pen(stroke(color, w * 0.45, extra), seg(at(0, w * 0.6), at(1, w * 0.6)) + seg(at(0, -w * 0.6), at(1, -w * 0.6)));
        else collector.pen(stroke(color, w, extra), seg(A, B));
    }
  }

  function edgeStrokes(api, edges, grid) {
    var collector = makeEdgePenCollector();
    Object.keys(edges).forEach(function (key) {
      var style = edges[key] || {};
      var s = edgeSegment(grid, key);
      if (!s) return;
      emitEdgeSegment(collector, api, [s[0], s[1]], [s[2], s[3]], style);
    });
    return collector.finish();
  }

  function presetStrokeAttrs(api, v) {
    var preset = v.borderPreset;
    var custom = api.safeCss(v.stroke || v.color);
    var sw = vectorStrokeWidth(v);
    if (preset === "hidden") return null;
    var color = custom || FG, dash = null, opacity = v.opacity != null ? clamp(numOr(v.opacity, 1), 0.05, 1) : null;
    switch (preset) {
      case "wall_thick": color = custom || FG; break;
      case "wall": color = custom || FG; break;
      case "wall_half": color = custom || "color-mix(in srgb, var(--rk-fg) 68%, var(--rk-bg))"; break;
      case "dashed": color = custom || mixFg(55); dash = "5 4"; break;
      case "dotted": color = custom || mixFg(48); dash = "1.5 3.5"; break;
      case "glass": color = custom || "var(--rk-info)"; break;
      case "door_open":
      case "door_closed": color = custom || "var(--rk-accent)"; break;
      case "door_locked": color = custom || "var(--rk-danger)"; break;
      case "fence": color = custom || "color-mix(in srgb, var(--rk-fg) 72%, var(--rk-muted))"; dash = "3 2.5"; break;
      case "river_bank": color = custom || "var(--rk-info)"; if (opacity == null) opacity = 0.85; break;
      default:
        if (!preset && !custom && v.strokeWidth == null && v.width == null) return null;
    }
    if (!dash && v.dash && v.dash !== "solid") {
      dash = v.dash === "dashed" ? "5 4" : v.dash === "dotted" ? "1.5 3.5" : String(v.dash).replace(/[^0-9.\s]/g, "");
    }
    var a = { fill: "none", stroke: color, "stroke-width": sw, "stroke-linecap": "round", "stroke-linejoin": "round" };
    if (dash) a["stroke-dasharray"] = dash;
    if (opacity != null) a.opacity = opacity;
    return a;
  }

  function appendFogPatterns(api, defs, prefix) {
    var dotId = prefix + "fog-dots";
    var p1 = api.svgEl("pattern", { id: dotId, patternUnits: "userSpaceOnUse", width: 12, height: 12 });
    p1.appendChild(api.svgEl("circle", { cx: 3, cy: 3, r: 0.95, fill: mixFg(11) }));
    p1.appendChild(api.svgEl("circle", { cx: 9, cy: 9, r: 0.95, fill: mixFg(8) }));
    defs.appendChild(p1);

    var gmId = prefix + "fog-gm";
    var p2 = api.svgEl("pattern", { id: gmId, patternUnits: "userSpaceOnUse", width: 10, height: 10 });
    p2.appendChild(api.svgEl("path", {
      d: "M-2,2 l4,-4 M0,10 l10,-10 M8,12 l4,-4",
      fill: "none", stroke: mixFg(24), "stroke-width": 1.1, "stroke-dasharray": "3 2.5"
    }));
    defs.appendChild(p2);
    return { dotRef: "url(#" + dotId + ")", gmRef: "url(#" + gmId + ")" };
  }

  function makePatternRefHelper(api, defs, prefix) {
    var made = Object.create(null);
    return function patternRef(name, rot) {
      if (!own(PATTERNS, name)) return null;
      var id = prefix + name + (rot ? "-" + rot : "");
      if (!made[id]) {
        var spec = PATTERNS[name];
        var pat = api.svgEl("pattern", { id: id, patternUnits: "userSpaceOnUse", width: spec[0], height: spec[1] });
        if (rot) pat.setAttribute("patternTransform", "rotate(" + rot + ")");
        spec[2].forEach(function (part) { pat.appendChild(api.svgEl(part[0], part[1])); });
        defs.appendChild(pat);
        made[id] = true;
      }
      return "url(#" + id + ")";
    };
  }

  function resolveFillCss(api, fill) {
    if (fill == null) return null;
    return own(FILL_TOKENS, fill) ? FILL_TOKENS[fill] : api.safeCss(fill);
  }

  /** Builds static terrain <svg> for a `free` canvas layer. */
  function buildFreeTerrain(api, layer, grid, gridVisible, revealHidden) {
    var size = canvasSize(grid), W = size[0], H = size[1];
    var ww = grid.worldWidth, wh = grid.worldHeight;
    var svg = api.svgEl("svg", { "class": "rk-map2-terrain rk-map2-free", viewBox: "0 0 " + fixed(W) + " " + fixed(H), preserveAspectRatio: "xMidYMid meet" });
    var defs = api.svgEl("defs");
    svg.appendChild(defs);
    var prefix = "rkmp" + (++patternCounter) + "-";
    var patternRef = makePatternRefHelper(api, defs, prefix);
    var clipId = prefix + "clip";
    var clipEl = api.svgEl("clipPath", { id: clipId });
    clipEl.appendChild(api.svgEl("rect", { x: 0, y: 0, width: fixed(ww), height: fixed(wh) }));
    defs.appendChild(clipEl);

    var worldAttrs = { "class": "rk-map2-world", "clip-path": "url(#" + clipId + ")" };
    if (grid.pad[0] || grid.pad[1]) worldAttrs.transform = "translate(" + fixed(grid.pad[0]) + "," + fixed(grid.pad[1]) + ")";
    var worldG = api.svgEl("g", worldAttrs);
    svg.appendChild(worldG);

    var bgSrc = typeof layer.bgImage === "string" && layer.bgImage.indexOf("asset:") === 0 ? api.imageSrc(layer.bgImage) : null;
    worldG.appendChild(api.svgEl("rect", { x: 0, y: 0, width: fixed(ww), height: fixed(wh), fill: "var(--rk-surface-low)", "class": "rk-map2-base" }));
    if (bgSrc) {
      worldG.appendChild(api.svgEl("image", { href: bgSrc, x: 0, y: 0, width: fixed(ww), height: fixed(wh), preserveAspectRatio: "xMidYMid slice" }));
    }

    if (gridVisible) {
      var gs = (layer.grid && typeof layer.grid === "object") ? layer.grid : {};
      var step = Math.max(8, grid.cellSize), gd = "", x, y;
      for (x = step; x < ww; x += step) gd += "M" + fixed(x) + " 0V" + fixed(wh);
      for (y = step; y < wh; y += step) gd += "M0 " + fixed(y) + "H" + fixed(ww);
      if (gd) {
        var dash = gs.dash === "dashed" ? "4 3" : gs.dash === "dotted" ? "1 2.5" : null;
        worldG.appendChild(api.svgEl("path", {
          d: gd, fill: "none", "class": "rk-map2-grid",
          stroke: api.safeCss(gs.color) || "var(--rk-hairline)",
          "stroke-width": clamp(numOr(gs.width, 1), 0.5, 3),
          opacity: clamp(numOr(gs.opacity, 0.22), 0.05, 0.85),
          "stroke-dasharray": dash
        }));
      }
    }

    var vecs = sortedVectors(layer);
    var labelFont = clamp(grid.cellSize * 0.38, 8, 13);
    for (var i = 0; i < vecs.length; i++) {
      var v = vecs[i], kind = v.kind;
      var fill = resolveFillCss(api, v.fill);
      var patName = typeof v.pattern === "string" && v.pattern !== "solid" ? v.pattern : null;
      var rot = [90, 180, 270].indexOf(Number(v.patternRotate)) >= 0 ? Number(v.patternRotate) : 0;
      var patRef = patName ? patternRef(patName, rot) : null;
      var labelPt = null;

      if (kind === "polygon") {
        var polyPts = parsePoints(v.points);
        if (polyPts.length < 3) continue;
        var polyD = polyPts.map(function (q, idx) { return (idx ? "L" : "M") + fixed(q[0]) + " " + fixed(q[1]); }).join("") + "Z";
        if (fill) worldG.appendChild(api.svgEl("path", { d: polyD, fill: fill, "class": "rk-map2-vec" }));
        if (patRef) worldG.appendChild(api.svgEl("path", { d: polyD, fill: patRef, "class": "rk-map2-vec-pat" }));
        if (v.borderPreset && v.borderPreset !== "hidden") {
          var polyCol = makeEdgePenCollector();
          var pStyle = { preset: v.borderPreset, color: v.stroke || v.color, strokeWidth: v.strokeWidth, width: v.width, dash: v.dash, opacity: v.opacity };
          for (var pi = 0; pi < polyPts.length; pi++) {
            emitEdgeSegment(polyCol, api, polyPts[pi], polyPts[(pi + 1) % polyPts.length], pStyle);
          }
          polyCol.finish().forEach(function (pen) {
            worldG.appendChild(api.svgEl("path", Object.assign({ d: pen.d.join(""), "class": "rk-map2-vec-edge" }, pen.attrs)));
          });
        } else {
          var pStroke = presetStrokeAttrs(api, v);
          if (pStroke) worldG.appendChild(api.svgEl("path", Object.assign({ d: polyD, "class": "rk-map2-vec-edge" }, pStroke)));
        }
        if (v.label) labelPt = polygonInteriorPoint(polyPts);
      } else if (kind === "rect") {
        var rb = parseRectBounds(v);
        if (!rb) continue;
        var rw = rb[2] - rb[0], rh = rb[3] - rb[1];
        var rx = clamp(numOr(v.rx, 0), 0, Math.min(rw, rh) / 2);
        var rectBase = { x: fixed(rb[0]), y: fixed(rb[1]), width: fixed(rw), height: fixed(rh) };
        if (rx > 0) { rectBase.rx = fixed(rx); rectBase.ry = fixed(rx); }
        if (fill) worldG.appendChild(api.svgEl("rect", Object.assign({ fill: fill, "class": "rk-map2-vec" }, rectBase)));
        if (patRef) worldG.appendChild(api.svgEl("rect", Object.assign({ fill: patRef, "class": "rk-map2-vec-pat" }, rectBase)));
        if (v.borderPreset && v.borderPreset !== "hidden") {
          if (rx > 0 && /^(wall_thick|wall|wall_half|dashed|dotted|river_bank)$/.test(v.borderPreset)) {
            var rStroke = presetStrokeAttrs(api, v);
            if (rStroke) worldG.appendChild(api.svgEl("rect", Object.assign({ "class": "rk-map2-vec-edge" }, rectBase, rStroke)));
          } else {
            var rCol = makeEdgePenCollector();
            var rStyle = { preset: v.borderPreset, color: v.stroke || v.color, strokeWidth: v.strokeWidth, width: v.width, dash: v.dash, opacity: v.opacity };
            var corners = [[rb[0], rb[1]], [rb[2], rb[1]], [rb[2], rb[3]], [rb[0], rb[3]]];
            for (var ri = 0; ri < 4; ri++) emitEdgeSegment(rCol, api, corners[ri], corners[(ri + 1) % 4], rStyle);
            rCol.finish().forEach(function (pen) {
              worldG.appendChild(api.svgEl("path", Object.assign({ d: pen.d.join(""), "class": "rk-map2-vec-edge" }, pen.attrs)));
            });
          }
        } else {
          var rCustom = presetStrokeAttrs(api, v);
          if (rCustom) worldG.appendChild(api.svgEl("rect", Object.assign({ "class": "rk-map2-vec-edge" }, rectBase, rCustom)));
        }
        if (v.label) labelPt = [(rb[0] + rb[2]) / 2, (rb[1] + rb[3]) / 2];
      } else if (kind === "ellipse" || kind === "circle") {
        var ec = parsePoint(v.center);
        var erx = Number(v.rx != null ? v.rx : (v.radius != null ? v.radius : v.r));
        var ery = Number(v.ry != null ? v.ry : (v.radius != null ? v.radius : v.r));
        if (!ec || !isFinite(erx) || !isFinite(ery) || erx <= 0 || ery <= 0) continue;
        var elBase = { cx: fixed(ec[0]), cy: fixed(ec[1]), rx: fixed(erx), ry: fixed(ery) };
        if (fill) worldG.appendChild(api.svgEl("ellipse", Object.assign({ fill: fill, "class": "rk-map2-vec" }, elBase)));
        if (patRef) worldG.appendChild(api.svgEl("ellipse", Object.assign({ fill: patRef, "class": "rk-map2-vec-pat" }, elBase)));
        var eStroke = presetStrokeAttrs(api, v);
        if (eStroke) worldG.appendChild(api.svgEl("ellipse", Object.assign({ "class": "rk-map2-vec-edge" }, elBase, eStroke)));
        if (v.label) labelPt = ec;
      } else if (kind === "polyline") {
        var plPts = parsePoints(v.points);
        if (plPts.length < 2) continue;
        var plClosed = v.closed === true;
        var plD = plPts.map(function (q, idx) { return (idx ? "L" : "M") + fixed(q[0]) + " " + fixed(q[1]); }).join("") + (plClosed ? "Z" : "");
        if (plClosed && plPts.length >= 3) {
          if (fill) worldG.appendChild(api.svgEl("path", { d: plD, fill: fill, "class": "rk-map2-vec" }));
          if (patRef) worldG.appendChild(api.svgEl("path", { d: plD, fill: patRef, "class": "rk-map2-vec-pat" }));
        } else if (patRef) {
          var swPl = vectorStrokeWidth(v);
          worldG.appendChild(api.svgEl("path", { d: plD, fill: "none", stroke: api.safeCss(v.stroke || v.color) || "var(--rk-info)", "stroke-width": swPl, "stroke-linecap": "round", "stroke-linejoin": "round", opacity: 0.28 }));
          worldG.appendChild(api.svgEl("path", { d: plD, fill: "none", stroke: patRef, "stroke-width": swPl, "stroke-linecap": "round", "stroke-linejoin": "round" }));
        }
        if (v.borderPreset && v.borderPreset !== "hidden") {
          var plCol = makeEdgePenCollector();
          var plStyle = { preset: v.borderPreset, color: v.stroke || v.color, strokeWidth: v.strokeWidth, width: v.width, dash: v.dash, opacity: v.opacity };
          var plCount = plClosed ? plPts.length : plPts.length - 1;
          for (var li = 0; li < plCount; li++) emitEdgeSegment(plCol, api, plPts[li], plPts[(li + 1) % plPts.length], plStyle);
          plCol.finish().forEach(function (pen) {
            worldG.appendChild(api.svgEl("path", Object.assign({ d: pen.d.join(""), "class": "rk-map2-vec-edge" }, pen.attrs)));
          });
        } else {
          var plAttrs = presetStrokeAttrs(api, v) || { fill: "none", stroke: api.safeCss(v.stroke || v.color) || FG, "stroke-width": vectorStrokeWidth(v), "stroke-linecap": "round", "stroke-linejoin": "round" };
          worldG.appendChild(api.svgEl("path", Object.assign({ d: plD, "class": "rk-map2-vec-edge" }, plAttrs)));
        }
        if (v.label) labelPt = plClosed && plPts.length >= 3 ? polygonInteriorPoint(plPts) : plPts[Math.floor(plPts.length / 2)];
      } else if (kind === "bezier") {
        var bzPts = parsePoints(v.points);
        if (bzPts.length < 2) continue;
        var bzClosed = v.closed === true;
        var bzD = catmullRomPathD(bzPts, bzClosed);
        if (bzClosed && bzPts.length >= 3) {
          if (fill) worldG.appendChild(api.svgEl("path", { d: bzD, fill: fill, "class": "rk-map2-vec" }));
          if (patRef) worldG.appendChild(api.svgEl("path", { d: bzD, fill: patRef, "class": "rk-map2-vec-pat" }));
        }
        var bzSw = vectorStrokeWidth(v);
        if (!bzClosed && patRef) {
          worldG.appendChild(api.svgEl("path", {
            d: bzD, fill: "none", "class": "rk-map2-vec",
            stroke: api.safeCss(v.stroke || v.color) || "var(--rk-info)",
            "stroke-width": bzSw, "stroke-linecap": "round", "stroke-linejoin": "round", opacity: 0.3
          }));
          worldG.appendChild(api.svgEl("path", {
            d: bzD, fill: "none", "class": "rk-map2-vec-pat",
            stroke: patRef, "stroke-width": bzSw, "stroke-linecap": "round", "stroke-linejoin": "round"
          }));
        } else {
          var bzAttrs = presetStrokeAttrs(api, v) || { fill: "none", stroke: api.safeCss(v.stroke || v.color) || FG, "stroke-width": bzSw, "stroke-linecap": "round", "stroke-linejoin": "round" };
          worldG.appendChild(api.svgEl("path", Object.assign({ d: bzD, "class": "rk-map2-vec-edge" }, bzAttrs)));
        }
        if (v.label) {
          var flatMid = catmullRomFlatten(bzPts, bzClosed, 4);
          labelPt = bzClosed && flatMid.length >= 3 ? polygonInteriorPoint(flatMid) : flatMid[Math.floor(flatMid.length / 2)];
        }
      }

      if (v.label && labelPt) {
        var vt = api.svgEl("text", { x: fixed(labelPt[0]), y: fixed(labelPt[1]), "class": "rk-map2-tag", "font-size": fixed(labelFont) });
        vt.textContent = String(v.label).slice(0, 24);
        worldG.appendChild(vt);
      }
    }

    var fog = layer && layer.fog && typeof layer.fog === "object" && layer.fog.enabled === true ? layer.fog : null;
    var zones = Array.isArray(layer.zones) ? layer.zones.slice(0, MAX_ZONES) : [];
    for (var zi = 0; zi < zones.length; zi++) {
      var z = zones[zi];
      if (!z || typeof z !== "object" || !z.label) continue;
      var zpt = zoneInteriorPoint(z, grid);
      if (!zpt) continue;
      if (fog && !revealHidden && !isPointRevealed(fog, zpt[0], zpt[1])) continue;
      var tz = api.svgEl("text", { x: fixed(zpt[0]), y: fixed(zpt[1]), "class": "rk-map2-zone", "font-size": fixed(labelFont * 1.1) });
      tz.textContent = String(z.label).slice(0, 24);
      worldG.appendChild(tz);
    }

    // Free canvas Fog of War using SVG <mask> (Ruling 10-11)
    if (fog) {
      var fogPats = appendFogPatterns(api, defs, prefix);
      var maskId = "rk-fog-mask-" + (++patternCounter);
      var mask = api.svgEl("mask", {
        id: maskId,
        maskUnits: "userSpaceOnUse",
        maskContentUnits: "userSpaceOnUse",
        x: 0, y: 0, width: fixed(ww), height: fixed(wh)
      });
      var defHidden = fog.defaultHidden !== false;
      mask.appendChild(api.svgEl("rect", { x: 0, y: 0, width: fixed(ww), height: fixed(wh), fill: defHidden ? "white" : "black" }));
      var fi, rFog, pFog, cFog;
      if (Array.isArray(fog.revealedRects)) {
        for (fi = 0; fi < fog.revealedRects.length; fi++) {
          rFog = parseRectBounds(fog.revealedRects[fi]);
          if (rFog) mask.appendChild(api.svgEl("rect", { x: fixed(rFog[0]), y: fixed(rFog[1]), width: fixed(rFog[2] - rFog[0]), height: fixed(rFog[3] - rFog[1]), fill: "black" }));
        }
      }
      if (Array.isArray(fog.revealedPolygons)) {
        for (fi = 0; fi < fog.revealedPolygons.length; fi++) {
          var rawP = fog.revealedPolygons[fi];
          pFog = Array.isArray(rawP) ? parsePoints(rawP) : (rawP && typeof rawP === "object" ? parsePoints(rawP.points || rawP.polygon) : []);
          if (pFog.length >= 3) {
            mask.appendChild(api.svgEl("polygon", {
              points: pFog.map(function (q) { return fixed(q[0]) + "," + fixed(q[1]); }).join(" "),
              fill: "black", "fill-rule": "evenodd"
            }));
          }
        }
      }
      if (Array.isArray(fog.revealedCircles)) {
        for (fi = 0; fi < fog.revealedCircles.length; fi++) {
          cFog = parseCircle(fog.revealedCircles[fi]);
          if (cFog) mask.appendChild(api.svgEl("circle", { cx: fixed(cFog[0]), cy: fixed(cFog[1]), r: fixed(cFog[2]), fill: "black" }));
        }
      }
      if (Array.isArray(fog.shapes)) {
        var sLim = Math.min(fog.shapes.length, MAX_FOG_SHAPES);
        for (fi = 0; fi < sLim; fi++) {
          var sh = fog.shapes[fi];
          if (!sh || typeof sh !== "object") continue;
          var shFill = sh.op === "cover" ? "white" : "black";
          if (sh.kind === "circle") {
            cFog = parseCircle(sh);
            if (cFog) mask.appendChild(api.svgEl("circle", { cx: fixed(cFog[0]), cy: fixed(cFog[1]), r: fixed(cFog[2]), fill: shFill }));
          } else if (sh.kind === "rect") {
            rFog = parseRectBounds(sh);
            if (rFog) mask.appendChild(api.svgEl("rect", { x: fixed(rFog[0]), y: fixed(rFog[1]), width: fixed(rFog[2] - rFog[0]), height: fixed(rFog[3] - rFog[1]), fill: shFill }));
          } else if (sh.kind === "polygon") {
            pFog = parsePoints(sh.points || sh.polygon);
            if (pFog.length >= 3) {
              mask.appendChild(api.svgEl("polygon", {
                points: pFog.map(function (q) { return fixed(q[0]) + "," + fixed(q[1]); }).join(" "),
                fill: shFill, "fill-rule": "evenodd"
              }));
            }
          }
        }
      }
      defs.appendChild(mask);
      var maskUrl = "url(#" + maskId + ")";
      if (!revealHidden) {
        worldG.appendChild(api.svgEl("rect", {
          x: 0, y: 0, width: fixed(ww), height: fixed(wh),
          fill: "var(--rk-bg)", mask: maskUrl, "class": "rk-map2-fog", "pointer-events": "none"
        }));
        worldG.appendChild(api.svgEl("rect", {
          x: 0, y: 0, width: fixed(ww), height: fixed(wh),
          fill: fogPats.dotRef, mask: maskUrl, "class": "rk-map2-fog-pat", "pointer-events": "none"
        }));
      } else {
        worldG.appendChild(api.svgEl("rect", {
          x: 0, y: 0, width: fixed(ww), height: fixed(wh),
          fill: "color-mix(in srgb, var(--rk-bg) 42%, transparent)", mask: maskUrl, "class": "rk-map2-fog gm", "pointer-events": "none"
        }));
        worldG.appendChild(api.svgEl("rect", {
          x: 0, y: 0, width: fixed(ww), height: fixed(wh),
          fill: fogPats.gmRef, mask: maskUrl, "class": "rk-map2-fog-hatch", "pointer-events": "none"
        }));
      }
    }

    if (grid.coordLabels) {
      var lab = api.svgEl("g", { "class": "rk-map2-coord", "font-size": 8 });
      var tick = Math.max(grid.cellSize * 2, 48);
      for (var tx = 0; tx <= ww; tx += tick) {
        var t1 = api.svgEl("text", { x: fixed(grid.pad[0] + tx), y: 11 });
        t1.textContent = String(Math.round(tx));
        lab.appendChild(t1);
      }
      for (var ty = 0; ty <= wh; ty += tick) {
        var t2 = api.svgEl("text", { x: 10, y: fixed(grid.pad[1] + ty + 3) });
        t2.textContent = String(Math.round(ty));
        lab.appendChild(t2);
      }
      svg.appendChild(lab);
    }

    return { svg: svg, raster: { cells: Object.create(null), edges: Object.create(null) }, W: W, H: H };
  }

  /** Builds the static terrain <svg> for one layer (`square`, `hex`, or `free`). */
  function buildTerrain(api, layer, grid, gridVisible, revealHidden) {
    if (grid.free) return buildFreeTerrain(api, layer, grid, gridVisible, revealHidden);
    var size = canvasSize(grid), W = size[0], H = size[1];
    var svg = api.svgEl("svg", { "class": "rk-map2-terrain", viewBox: "0 0 " + fixed(W) + " " + fixed(H), preserveAspectRatio: "xMidYMid meet" });
    var defs = api.svgEl("defs");
    svg.appendChild(defs);
    var raster = rasterize(grid, layer);
    var prefix = "rkmp" + (++patternCounter) + "-";
    var patternRef = makePatternRefHelper(api, defs, prefix);

    var fog = layer && layer.fog && typeof layer.fog === "object" && layer.fog.enabled === true ? layer.fog : null;
    var playerFog = !!(fog && !revealHidden);
    var gmFog = !!(fog && revealHidden);
    var revealedMap = null, revealedLatticeD = "", unrevealedLatticeD = "", anyRevealed = true;
    var c, r;
    if (fog) {
      revealedMap = Object.create(null);
      anyRevealed = false;
      for (r = 0; r < grid.rows; r++) {
        for (c = 0; c < grid.cols; c++) {
          var rev = isCellRevealed(grid, fog, c, r);
          revealedMap[c + "," + r] = rev;
          if (rev) {
            anyRevealed = true;
            revealedLatticeD += latticeCellPath(grid, c, r);
          } else {
            unrevealedLatticeD += latticeCellPath(grid, c, r);
          }
        }
      }
    }

    var bgSrc = typeof layer.bgImage === "string" && layer.bgImage.indexOf("asset:") === 0 ? api.imageSrc(layer.bgImage) : null;
    if (bgSrc && (!playerFog || anyRevealed)) {
      var imgAttrs = { href: bgSrc, x: 0, y: 0, width: fixed(W), height: fixed(H), preserveAspectRatio: "xMidYMid slice" };
      if (playerFog) {
        // Mask bgImage strictly to revealed lattice cells so bgImage NEVER peeks through unrevealed gaps or padding (10-11).
        var bgMaskId = "rk-fog-bg-" + (++patternCounter);
        var bgMask = api.svgEl("mask", { id: bgMaskId, maskUnits: "userSpaceOnUse", maskContentUnits: "userSpaceOnUse", x: 0, y: 0, width: fixed(W), height: fixed(H) });
        bgMask.appendChild(api.svgEl("rect", { x: 0, y: 0, width: fixed(W), height: fixed(H), fill: "black" }));
        if (revealedLatticeD) {
          bgMask.appendChild(api.svgEl("path", { d: revealedLatticeD, fill: "white", stroke: "white", "stroke-width": 0.8 }));
        }
        defs.appendChild(bgMask);
        imgAttrs.mask = "url(#" + bgMaskId + ")";
      }
      svg.appendChild(api.svgEl("image", imgAttrs));
    }

    var base = "";
    if (grid.gap > 0 || grid.hex || playerFog) {
      for (r = 0; r < grid.rows; r++) {
        for (c = 0; c < grid.cols; c++) {
          if (playerFog && !revealedMap[c + "," + r]) continue;
          base += cellPath(grid, c, r);
        }
      }
      if (base) svg.appendChild(api.svgEl("path", { d: base, fill: bgSrc ? "none" : "var(--rk-surface-low)", "class": "rk-map2-base" }));
    } else if (!bgSrc) {
      var p0 = squareVertex(grid, 0, 0), p1 = squareVertex(grid, grid.cols, grid.rows);
      svg.appendChild(api.svgEl("rect", { x: fixed(p0[0]), y: fixed(p0[1]), width: fixed(p1[0] - p0[0]), height: fixed(p1[1] - p0[1]), fill: "var(--rk-surface-low)" }));
    }

    // Fills grouped by (fill, pattern, rotation).
    var groups = Object.create(null), gorder = [], tags = [];
    Object.keys(raster.cells).forEach(function (key) {
      if (playerFog && !revealedMap[key]) return;
      var st = raster.cells[key] || {}, parts = key.split(","), cc = Number(parts[0]), rr = Number(parts[1]);
      if (st.tag != null && String(st.tag).trim()) tags.push([cc, rr, String(st.tag).slice(0, 6)]);
      var fill = resolveFillCss(api, st.fill);
      var pattern = typeof st.pattern === "string" && st.pattern !== "solid" ? st.pattern : null;
      if (!fill && !pattern) return;
      var rot = [90, 180, 270].indexOf(Number(st.patternRotate)) >= 0 ? Number(st.patternRotate) : 0;
      var sig = (fill || "") + "|" + (pattern || "") + "|" + rot;
      if (!groups[sig]) { groups[sig] = { fill: fill, pattern: pattern, rot: rot, d: "" }; gorder.push(sig); }
      groups[sig].d += cellPath(grid, cc, rr);
    });
    gorder.forEach(function (sig) {
      var g = groups[sig];
      if (g.fill) svg.appendChild(api.svgEl("path", { d: g.d, fill: g.fill }));
      var ref = g.pattern ? patternRef(g.pattern, g.rot) : null;
      if (ref) svg.appendChild(api.svgEl("path", { d: g.d, fill: ref }));
    });

    function edgeVisibleUnderPlayerFog(key) {
      if (!playerFog) return true;
      var pair = edgeCells(grid, key);
      if (pair) {
        return (inBounds(grid, pair[0][0], pair[0][1]) && revealedMap[pair[0][0] + "," + pair[0][1]]) ||
          (inBounds(grid, pair[1][0], pair[1][1]) && revealedMap[pair[1][0] + "," + pair[1][1]]);
      }
      var diag = diagonalEdgeCell(key);
      return !!(diag && inBounds(grid, diag[0], diag[1]) && revealedMap[diag[0] + "," + diag[1]]);
    }

    // Helper grid: one path, skipping styled edges and (under player fog) fully unrevealed edges.
    if (gridVisible) {
      var gs = (layer.grid && typeof layer.grid === "object") ? layer.grid : {};
      var seen = Object.create(null), gd = "";
      for (r = 0; r < grid.rows; r++) {
        for (c = 0; c < grid.cols; c++) {
          if (playerFog && !revealedMap[c + "," + r]) continue;
          neighbors(grid, c, r).forEach(function (nb) {
            var k = edgeKey(grid, [c, r], nb);
            if (!k || seen[k] || raster.edges[k]) return;
            seen[k] = true;
            var s = edgeSegment(grid, k);
            if (s) gd += "M" + fixed(s[0]) + " " + fixed(s[1]) + "L" + fixed(s[2]) + " " + fixed(s[3]);
          });
        }
      }
      if (gd) {
        var dash = gs.dash === "dashed" ? "4 3" : gs.dash === "dotted" ? "1 2.5" : null;
        svg.appendChild(api.svgEl("path", {
          d: gd, fill: "none", "class": "rk-map2-grid",
          stroke: api.safeCss(gs.color) || "var(--rk-hairline)",
          "stroke-width": clamp(numOr(gs.width, 1), 0.5, 3),
          opacity: clamp(numOr(gs.opacity, 0.35), 0.05, 0.85),
          "stroke-dasharray": dash
        }));
      }
    }

    // Player L2 Fog drawn BEFORE frontier & revealed edges so walls/doors stay crisp on top (10-11).
    var fogPats = fog ? appendFogPatterns(api, defs, prefix) : null;
    if (playerFog && unrevealedLatticeD) {
      svg.appendChild(api.svgEl("path", {
        d: unrevealedLatticeD,
        fill: "var(--rk-bg)",
        stroke: "var(--rk-bg)",
        "stroke-width": 0.8,
        "class": "rk-map2-fog",
        "pointer-events": "none"
      }));
      svg.appendChild(api.svgEl("path", {
        d: unrevealedLatticeD,
        fill: fogPats.dotRef,
        "class": "rk-map2-fog-pat",
        "pointer-events": "none"
      }));
    }

    var edgesToDraw = raster.edges;
    if (playerFog) {
      edgesToDraw = Object.create(null);
      Object.keys(raster.edges).forEach(function (k) {
        if (edgeVisibleUnderPlayerFog(k)) edgesToDraw[k] = raster.edges[k];
      });
    }
    edgeStrokes(api, edgesToDraw, grid).forEach(function (p) {
      var attrs = Object.assign({ d: p.d.join("") }, p.attrs);
      svg.appendChild(api.svgEl("path", attrs));
    });

    var fontSize = clamp(Math.min(grid.cellSize, grid.cellHeight) * 0.32, 6, 13);
    tags.forEach(function (t) {
      var ctr = cellCenter(grid, t[0], t[1]);
      var tx = api.svgEl("text", { x: fixed(ctr[0]), y: fixed(ctr[1] + fontSize * 0.35), "class": "rk-map2-tag", "font-size": fixed(fontSize * 0.85) });
      tx.textContent = t[2];
      svg.appendChild(tx);
    });
    zonesOf(grid, layer).forEach(function (z) {
      if (!z.label) return;
      var zCells = playerFog ? z.cells.filter(function (cell) { return revealedMap[cell[0] + "," + cell[1]]; }) : z.cells;
      if (!zCells.length) return;
      var sx = 0, sy = 0;
      zCells.forEach(function (cell) { var p = cellCenter(grid, cell[0], cell[1]); sx += p[0]; sy += p[1]; });
      var tz = api.svgEl("text", { x: fixed(sx / zCells.length), y: fixed(sy / zCells.length), "class": "rk-map2-zone", "font-size": fixed(fontSize * (zCells.length > 6 ? 1.15 : 0.95)) });
      tz.textContent = String(z.label).slice(0, 24);
      svg.appendChild(tz);
    });

    // GM Fog overlay drawn ON TOP of all terrain/edges/zones with translucent hatch (pointer-events: none).
    if (gmFog && unrevealedLatticeD) {
      svg.appendChild(api.svgEl("path", {
        d: unrevealedLatticeD,
        fill: "color-mix(in srgb, var(--rk-bg) 42%, transparent)",
        "class": "rk-map2-fog gm",
        "pointer-events": "none"
      }));
      svg.appendChild(api.svgEl("path", {
        d: unrevealedLatticeD,
        fill: fogPats.gmRef,
        "class": "rk-map2-fog-hatch",
        "pointer-events": "none"
      }));
    }

    if (grid.coordLabels) {
      var lab = api.svgEl("g", { "class": "rk-map2-coord", "font-size": 8 });
      for (c = 0; c < grid.cols; c++) {
        var top = cellCenter(grid, c, 0), t1 = api.svgEl("text", { x: fixed(top[0]), y: 11 });
        t1.textContent = colName(c);
        lab.appendChild(t1);
      }
      for (r = 0; r < grid.rows; r++) {
        var left = cellCenter(grid, 0, r), t2 = api.svgEl("text", { x: 10, y: fixed(left[1] + 3) });
        t2.textContent = String(r + 1);
        lab.appendChild(t2);
      }
      svg.appendChild(lab);
    }
    return { svg: svg, raster: raster, W: W, H: H };
  }

  function colName(c) {
    var s = "";
    do { s = String.fromCharCode(65 + c % 26) + s; c = Math.floor(c / 26) - 1; } while (c >= 0);
    return s;
  }

  function zonesOf(grid, layer) {
    var zones = Array.isArray(layer && layer.zones) ? layer.zones.slice(0, MAX_ZONES) : [];
    if (grid.free) {
      return zones.map(function (z) {
        if (!z || typeof z !== "object" || z.id == null) return null;
        return { id: String(z.id), label: z.label != null ? String(z.label) : String(z.id), raw: z, free: true };
      }).filter(Boolean);
    }
    return zones.map(function (z) {
      if (!z || typeof z !== "object" || z.id == null) return null;
      var cells = selectCells(grid, z);
      return cells && cells.length ? { id: String(z.id), label: z.label != null ? String(z.label) : String(z.id), cells: cells } : null;
    }).filter(Boolean);
  }

  function zoneAt(zones, c, r, grid, wx, wy) {
    for (var i = 0; i < zones.length; i++) {
      var z = zones[i];
      if (z.free) {
        if (wx != null && wy != null && pointInFreeZone(z.raw, wx, wy)) return z;
      } else {
        for (var j = 0; j < z.cells.length; j++) if (z.cells[j][0] === c && z.cells[j][1] === r) return z;
      }
    }
    return null;
  }

  // ---------- units, childMap & ruler helpers ----------
  var ARROWS = ["↑", "↗", "→", "↘", "↓", "↙", "←", "↖"];
  var KIND_CLASS = { actor: "actor", character: "actor", npc: "actor", person: "actor", location: "place", place: "place", scene: "place", item: "item", clue: "item", object: "item", event: "event" };

  function unitStore(n, ctx, api) {
    var store = ctx.state && ctx.state._map_units, own_ = own(store, ctx.panelId) ? store[ctx.panelId] : null;
    function pickField(bindKey, key) {
      if (n[bindKey] != null && n[bindKey] !== "") return api.scope(ctx, n[bindKey]);
      return own_ && typeof own_ === "object" ? own_[key] : undefined;
    }
    var markers = pickField("markersBind", "markers"), paths = pickField("pathsBind", "paths");
    return {
      markers: Array.isArray(markers) ? markers.filter(function (m) { return m && typeof m === "object" && m.id != null; }) : [],
      paths: Array.isArray(paths) ? paths : [],
      layer: pickField("layerBind", "layer"),
      current: pickField("currentBind", "current")
    };
  }

  /** Canvas position [cx, cy] of a marker (includes pad on free layers when coordLabels == true). */
  function markerPoint(grid, m) {
    if (grid.free) {
      var mx = Number(m.x), my = Number(m.y);
      if (isFinite(mx) && isFinite(my)) return [grid.pad[0] + mx, grid.pad[1] + my];
      var fc = numOr(m.col, 0), fr = numOr(m.row, 0);
      var fox = clamp(numOr(m.offsetX, 0), -0.45, 0.45), foy = clamp(numOr(m.offsetY, 0), -0.45, 0.45);
      return [grid.pad[0] + (fc + 0.5 + fox) * grid.cellSize, grid.pad[1] + (fr + 0.5 + foy) * grid.cellHeight];
    }
    var c = trunc(numOr(m.col, 0)), r = trunc(numOr(m.row, 0));
    var p = cellCenter(grid, c, r);
    var ox = clamp(numOr(m.offsetX, 0), -0.45, 0.45), oy = clamp(numOr(m.offsetY, 0), -0.45, 0.45);
    var sx = grid.hex ? grid.cellSize + grid.gap : grid.cellSize, sy = grid.hex ? grid.cellSize + grid.gap : grid.cellHeight;
    return [p[0] + ox * sx, p[1] + oy * sy];
  }

  function isMarkerFogged(grid, layer, m) {
    var fog = layer && layer.fog && typeof layer.fog === "object" && layer.fog.enabled === true ? layer.fog : null;
    if (!fog) return false;
    if (grid.free) {
      var pt = markerPoint(grid, m);
      return !isPointRevealed(fog, pt[0] - grid.pad[0], pt[1] - grid.pad[1]);
    }
    return !isCellRevealed(grid, fog, trunc(numOr(m.col, 0)), trunc(numOr(m.row, 0)));
  }

  function compassArrow(dx, dy) {
    if (Math.hypot(dx, dy) < 1e-3) return "";
    var deg = ((Math.atan2(dy, dx) * 180 / Math.PI) + 450) % 360;
    return ARROWS[Math.floor((deg + 22.5) / 45) % 8];
  }

  function formatMeasureSummary(grid, layer, pts) {
    if (!pts || pts.length < 2) return "";
    var totalPx = 0;
    for (var i = 1; i < pts.length; i++) {
      totalPx += Math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1]);
    }
    var step = grid.free ? grid.cellSize : (grid.cellSize + grid.gap);
    var cells = step > 0 ? totalPx / step : 0;
    var scale = layer.scale && typeof layer.scale === "object" ? layer.scale : null;
    var per = scale ? Number(scale.perCell) : NaN, unit = scale && scale.unit != null ? String(scale.unit).trim() : "";
    var lastDx = pts[pts.length - 1][0] - pts[pts.length - 2][0];
    var lastDy = pts[pts.length - 1][1] - pts[pts.length - 2][1];
    var arrow = compassArrow(lastDx, lastDy);
    var parts = [];
    if (isFinite(per) && unit) parts.push((Math.round(cells * per * 10) / 10) + " " + unit);
    if (!grid.free) parts.push((Math.round(cells * 10) / 10) + " 格");
    else if (!parts.length) parts.push(Math.round(totalPx) + " px");
    return (arrow ? arrow + " " : "") + parts.join(" · ");
  }

  function relationText(api, grid, layer, from, to) {
    var dx = to[0] - from[0], dy = to[1] - from[1];
    var step = grid.free ? grid.cellSize : (grid.cellSize + grid.gap);
    var cells = Math.hypot(dx, dy) / step;
    var arrow = cells < 0.05 ? "·" : compassArrow(dx, dy);
    var scale = layer.scale && typeof layer.scale === "object" ? layer.scale : null;
    var per = scale ? Number(scale.perCell) : NaN, unit = scale && scale.unit != null ? String(scale.unit) : "";
    var dist = isFinite(per) && unit ? (Math.round(cells * per * 10) / 10) + " " + unit : (Math.round(cells * 10) / 10) + " ▢";
    return arrow + " " + dist;
  }

  function entityOf(api, m) { return m.entityId != null ? api.getEntity(String(m.entityId)) : null; }

  function unitLabel(api, m) {
    var ent = entityOf(api, m);
    return String(m.label != null && String(m.label).trim() ? m.label : (ent && ent.name) || m.id);
  }

  function resolveChildMap(m, ent, currentPanelId, layers) {
    var raw = m && m.childMap != null ? m.childMap : (ent && ent.childMap != null ? ent.childMap : null);
    if (raw == null) return null;
    var target = null;
    if (typeof raw === "string") {
      var s = raw.trim();
      if (!s) return null;
      target = { panelId: currentPanelId, layerId: s };
    } else if (raw && typeof raw === "object") {
      var pid = typeof raw.panelId === "string" && raw.panelId.trim() ? raw.panelId.trim() : currentPanelId;
      var lid = typeof raw.layerId === "string" && raw.layerId.trim() ? raw.layerId.trim() : "";
      if (!pid && !lid) return null;
      target = { panelId: pid, layerId: lid };
    }
    if (!target) return null;
    if (target.panelId === currentPanelId && target.layerId) {
      var exists = false;
      for (var i = 0; i < layers.length; i++) {
        if (layers[i].id === target.layerId) { exists = true; break; }
      }
      if (!exists) return null;
    }
    return target;
  }

  function buildEffectiveCrumbs(v, panelId, layers, currentLayer, boardId) {
    if (v.crumbBoardId !== boardId) {
      v.crumbBoardId = boardId;
      v.crumbs = [];
    }
    var layerById = Object.create(null);
    for (var i = 0; i < layers.length; i++) layerById[layers[i].id] = layers[i];
    // Prune stale same-panel crumbs whose layers no longer exist.
    var raw = Array.isArray(v.crumbs) ? v.crumbs.filter(function (c) {
      if (!c || typeof c !== "object") return false;
      if (c.panelId === panelId && c.layerId && !layerById[c.layerId]) return false;
      return true;
    }) : [];
    v.crumbs = raw.slice(-MAX_CRUMBS);
    if (v.crumbs.length > 0) return v.crumbs;
    // Fallback to declared layer.parent chain (cycle-safe, max 6 levels).
    var chain = [], seen = Object.create(null);
    seen[currentLayer.id] = true;
    var cur = currentLayer;
    while (cur && typeof cur.parent === "string" && cur.parent.trim() && chain.length < 6) {
      var pid = cur.parent.trim();
      if (seen[pid] || !layerById[pid]) break;
      seen[pid] = true;
      var parentLayer = layerById[pid];
      chain.unshift({ panelId: panelId, layerId: parentLayer.id, label: parentLayer.label || parentLayer.id, fromParent: true });
      cur = parentLayer;
    }
    return chain;
  }

  // ---------- render ----------
  // Built terrain per layer JSON + gridVisible + revealHidden (10-1).
  var terrainCache = Object.create(null), terrainKeys = [];

  function getCachedTerrain(api, panelId, path, layer, grid, gridVisible, reveal, skipCache) {
    if (skipCache) return buildTerrain(api, layer, grid, gridVisible, reveal);
    var cacheKey = panelId + "|" + path + "|" + (gridVisible ? 1 : 0) + "|" + (reveal ? 1 : 0) + "|" + JSON.stringify(layer);
    var built = terrainCache[cacheKey];
    if (!built) {
      built = buildTerrain(api, layer, grid, gridVisible, reveal);
      terrainCache[cacheKey] = built;
      terrainKeys.push(cacheKey);
      if (terrainKeys.length > 8) delete terrainCache[terrainKeys.shift()];
    }
    return built;
  }

  function buildPathsSvg(api, grid, W, H, onLayer, paths) {
    var byId = Object.create(null);
    onLayer.forEach(function (m) { byId[m.id] = m; });
    var pathSvg = null;
    paths.forEach(function (p) {
      if (!p || !byId[p.from] || !byId[p.to]) return;
      var pts = [markerPoint(grid, byId[p.from])];
      if (Array.isArray(p.via)) {
        p.via.slice(0, 64).forEach(function (wp) {
          if (grid.free) {
            var fp = parsePoint(wp);
            if (fp) pts.push([grid.pad[0] + fp[0], grid.pad[1] + fp[1]]);
          } else {
            var cc = parseCell(wp);
            if (cc && inBounds(grid, cc[0], cc[1])) pts.push(cellCenter(grid, cc[0], cc[1]));
          }
        });
      }
      pts.push(markerPoint(grid, byId[p.to]));
      if (!pathSvg) pathSvg = api.svgEl("svg", { "class": "rk-map2-paths", viewBox: "0 0 " + fixed(W) + " " + fixed(H), preserveAspectRatio: "xMidYMid meet" });
      var dash = p.style === "solid" ? null : p.style === "dotted" ? "1.5 3.5" : "5 4";
      var strokeAttrs = {
        fill: "none", stroke: api.safeCss(p.color) || "var(--rk-accent)",
        "stroke-width": 1.8, "stroke-linecap": "round", "stroke-linejoin": "round",
        "stroke-dasharray": dash, opacity: 0.65
      };
      if (p.smooth === true && pts.length >= 3) {
        pathSvg.appendChild(api.svgEl("path", Object.assign({ d: catmullRomPathD(pts, false) }, strokeAttrs)));
      } else {
        pathSvg.appendChild(api.svgEl("polyline", Object.assign({
          points: pts.map(function (q) { return fixed(q[0]) + "," + fixed(q[1]); }).join(" ")
        }, strokeAttrs)));
      }
    });
    return pathSvg;
  }

  function playerMarkers(grid, layer, markers) {
    return markers.filter(function (m) { return m.hidden !== true && !isMarkerFogged(grid, layer, m); });
  }

  function buildUnitsLayer(api, ctx, n, grid, layer, layers, onLayer, currentMarker, W, H, v, reveal, opts) {
    var layerUnits = api.el("div", "rk-map2-units");
    var visible = [];
    onLayer.forEach(function (m) {
      if (m.hidden === true && !reveal) return;
      if (!reveal && !opts.previewFog && isMarkerFogged(grid, layer, m)) return;
      visible.push(m);
    });

    var clusters = [];
    if (grid.free) {
      // Free marker proximity fan-out (< 16 world px), purely visual (10-20).
      visible.forEach(function (m) {
        var p = markerPoint(grid, m);
        var hit = null;
        for (var ci = 0; ci < clusters.length; ci++) {
          if (Math.hypot(p[0] - clusters[ci].anchor[0], p[1] - clusters[ci].anchor[1]) < 16) {
            hit = clusters[ci]; break;
          }
        }
        if (hit) hit.list.push(m);
        else clusters.push({ key: "free:" + m.id, anchor: p, list: [m] });
      });
    } else {
      var byCell = Object.create(null);
      visible.forEach(function (m) {
        var k = trunc(numOr(m.col, 0)) + "," + trunc(numOr(m.row, 0));
        if (!byCell[k]) { byCell[k] = { key: k, list: [] }; clusters.push(byCell[k]); }
        byCell[k].list.push(m);
      });
    }

    clusters.forEach(function (cl) {
      var list = cl.list, k = cl.key;
      var open = (opts && opts.editing) ? true : (v.fan === k);
      var shown = list.length >= 5 && !open ? list.slice(0, 1) : list;
      var fanRadius = shown.length <= 1 ? 0 : open ? Math.max(28, shown.length * 4.8) : (shown.length === 2 ? 18 : shown.length === 3 ? 25 : 27);
      shown.forEach(function (m, i) {
        var p = markerPoint(grid, m);
        var fanX = 0, fanY = 0;
        if (fanRadius > 0) {
          var a = -Math.PI / 2 + i * 2 * Math.PI / shown.length;
          fanX = fixed(Math.cos(a) * fanRadius);
          fanY = fixed(Math.sin(a) * fanRadius);
        }
        var fogged = (reveal || opts.previewFog) && isMarkerFogged(grid, layer, m);
        layerUnits.appendChild(unitButton(api, ctx, n, m, p, W, H, v, list.length >= 5 && !open ? list.length - 1 : 0, k, m === currentMarker, fanX, fanY, fogged, layers, opts));
      });
    });
    return { el: layerUnits, visible: visible };
  }

  function render(n, ctx, path, api) {
    var mode = api.getMode();
    var layers = Array.isArray(n.layers) ? n.layers.filter(function (l) { return l && typeof l === "object"; }).slice(0, 8) : [];
    var units = unitStore(n, ctx, api);
    var v = api.uiGet("view", null);
    if (!v) { v = { layer: null, seen: undefined, zoom: 1, tx: 0, ty: 0, selected: null, fan: null, gridOff: false, measure: null, crumbs: [], crumbBoardId: "", fogGuard: false }; api.uiSet("view", v, false); }
    if (v.seen !== units.layer) { v.seen = units.layer; v.layer = units.layer; }

    var editorMod = (typeof window !== "undefined" && window.rkBoardMapEditor) || null;
    var editing = !!(editorMod && typeof editorMod.isEditing === "function" && editorMod.isEditing(ctx.panelId, path));
    var edState = editing && typeof editorMod.getRenderState === "function" ? editorMod.getRenderState(ctx.panelId, path, n, units) : null;
    if (edState && edState.layerId) v.layer = edState.layerId;

    var layer = null;
    layers.forEach(function (l) { if (!layer && l.id === v.layer) layer = l; });
    layer = layer || layers[0];
    var root = document.createElement("div");
    root.className = "rk-map rk-map2" + (editing ? " editing" : "");
    root.dataset.panelId = ctx.panelId;
    root.dataset.nodePath = path;
    if (!layer) { root.appendChild(api.el("div", "rk-text muted small", "[map]")); return root; }

    var activeLayer = (edState && edState.draftLayer) || layer;
    var layerId = layer.id;
    var firstId = layers[0].id;
    var grid = parseGrid(activeLayer);
    var allMarkers = (edState && edState.markers) || units.markers;
    var activeCurrentId = edState && edState.current !== undefined ? edState.current : units.current;
    var onLayer = allMarkers.filter(function (m) { return (m.layer != null ? m.layer : firstId) === layerId; });
    var current = activeCurrentId != null ? onLayer.filter(function (m) { return m.id === activeCurrentId; })[0] : null;
    var reveal = api.isRevealHidden();

    if (mode === "dock") {
      var zonesD = zonesOf(grid, activeLayer), focusText = "";
      if (current) {
        var cPt = grid.free ? markerPoint(grid, current) : null;
        var zd = zoneAt(zonesD, trunc(numOr(current.col, -1)), trunc(numOr(current.row, -1)), grid, cPt ? cPt[0] - grid.pad[0] : null, cPt ? cPt[1] - grid.pad[1] : null);
        focusText = unitLabel(api, current) + (zd ? " · " + zd.label : "");
      }
      root.className = "rk-text";
      root.textContent = focusText || String(activeLayer.label || activeLayer.id || "");
      return root;
    }

    var interactive = mode === "focus" || mode === "tray" || mode === "float";
    if (api.isPreview && api.isPreview()) editorMod = null;
    var boardId = typeof api.getBoardId === "function" ? api.getBoardId() : "";

    function openLayerById(targetLayerId, returnCrumb) {
      var target = null;
      if (!targetLayerId) target = layers[0];
      else layers.forEach(function (l) { if (!target && l.id === targetLayerId) target = l; });
      if (!target) return false;
      if (returnCrumb && returnCrumb.layerId) {
        var trail = Array.isArray(v.crumbs) ? v.crumbs.slice() : [];
        var hitIdx = -1;
        for (var ci = 0; ci < trail.length; ci++) {
          if (trail[ci].panelId === ctx.panelId && trail[ci].layerId === target.id) { hitIdx = ci; break; }
        }
        if (hitIdx >= 0) trail = trail.slice(0, hitIdx);
        else {
          var last = trail[trail.length - 1];
          if (!last || last.panelId !== returnCrumb.panelId || last.layerId !== returnCrumb.layerId) {
            trail.push({ panelId: returnCrumb.panelId, layerId: returnCrumb.layerId, label: returnCrumb.label });
          }
          if (trail.length > MAX_CRUMBS) trail = trail.slice(-MAX_CRUMBS);
        }
        v.crumbBoardId = boardId;
        v.crumbs = trail;
      }
      v.layer = target.id; v.selected = null; v.fan = null; v.measure = null; v.fogGuard = false;
      v.zoom = 1; v.tx = 0; v.ty = 0;
      api.uiSet("view", v, true);
      return true;
    }

    function drillInto(target) {
      if (!target) return;
      var crumb = { panelId: ctx.panelId, layerId: layer.id, label: String(layer.label || layer.id) };
      if (!target.panelId || target.panelId === ctx.panelId) {
        openLayerById(target.layerId, crumb);
      } else if (typeof api.openMapTarget === "function") {
        api.openMapTarget(target.panelId, target.layerId, crumb);
      }
    }

    var webEditor = typeof window !== "undefined" && !!(window.RkBoardHost && window.RkBoardHost.web);
    function beginEditForLayer(targetLayerId) {
      if (!editorMod || n.editable === false) return false;
      var tgt = layer;
      if (targetLayerId) {
        layers.forEach(function (l) { if (l.id === targetLayerId) tgt = l; });
      }
      if ((mode === "tray" || (mode === "float" && webEditor)) && typeof api.requestEditInFocus === "function") {
        api.requestEditInFocus({ panelId: ctx.panelId, nodePath: path, layerId: tgt.id });
        return true;
      }
      if (!api.isRevealHidden() && (webEditor || (tgt.fog && tgt.fog.enabled === true))) {
        v.fogGuard = true;
        api.uiSet("view", v, true);
        return false;
      }
      v.measure = null; v.selected = null; v.fan = null; v.fogGuard = false;
      v.layer = tgt.id;
      api.uiSet("view", v, false);
      if (typeof editorMod.beginSession === "function") {
        editorMod.beginSession({
          panelId: ctx.panelId,
          nodePath: path,
          node: n,
          layerId: tgt.id,
          layer: tgt,
          units: units,
          api: api,
          ctx: ctx
        });
        api.uiSet("view", v, true);
        return true;
      }
      return false;
    }

    // Breadcrumbs bar (browse mode only)
    if (!editing && interactive) {
      var crumbs = buildEffectiveCrumbs(v, ctx.panelId, layers, layer, boardId);
      if (crumbs.length > 0) {
        var cBar = api.el("div", "rk-map2-crumbs rk-scroll-x");
        crumbs.forEach(function (cr, idx) {
          if (idx > 0) cBar.appendChild(api.el("span", "rk-map2-crumb-sep", "›"));
          var cb = api.el("button", "rk-map2-crumb", String(cr.label || cr.layerId));
          cb.type = "button";
          cb.addEventListener("click", function (ev) {
            ev.stopPropagation();
            if (cr.fromParent) {
              v.crumbs = [];
              openLayerById(cr.layerId, null);
            } else {
              v.crumbs = crumbs.slice(0, idx);
              if (cr.panelId === ctx.panelId) {
                openLayerById(cr.layerId, null);
              } else if (typeof api.openMapTarget === "function") {
                api.uiSet("view", v, false);
                api.openMapTarget(cr.panelId, cr.layerId);
              }
            }
          });
          cBar.appendChild(cb);
        });
        cBar.appendChild(api.el("span", "rk-map2-crumb-sep", "›"));
        cBar.appendChild(api.el("span", "rk-map2-crumb-cur", api.interp(layer.label || layer.id, ctx)));
        root.appendChild(cBar);
      }
    }

    if (!editing && layers.length > 1 && interactive) {
      var bar = api.el("div", "rk-tabs-bar rk-scroll-x");
      layers.forEach(function (l) {
        var b = api.el("button", "rk-tab" + (l === layer ? " on" : ""), api.interp(l.label || l.id, ctx));
        b.type = "button";
        b.addEventListener("click", function (ev) {
          ev.stopPropagation();
          v.layer = l.id; v.selected = null; v.fan = null; v.measure = null; v.fogGuard = false; v.crumbs = [];
          v.zoom = 1; v.tx = 0; v.ty = 0;
          api.uiSet("view", v, true);
        });
        bar.appendChild(b);
      });
    }

    var gridVisible = !v.gridOff && !(activeLayer.grid && activeLayer.grid.visible === false);
    // Only the terrain already available to this editor may show through a newly painted fog layer.
    var previewPlayer = !!(edState && edState.previewPlayer);
    var built = getCachedTerrain(api, ctx.panelId, path, activeLayer, grid, gridVisible, editing ? !previewPlayer : reveal, editing);
    var W = built.W, H = built.H;

    var vp = api.el("div", "rk-map2-vp");
    vp.dataset.ratio = String(fixed(W / H));
    vp.dataset.editing = editing ? "1" : "0";
    vp.style.aspectRatio = fixed(W) + " / " + fixed(H);
    applyViewportSize(vp, editing);
    var stage = api.el("div", "rk-map2-stage");
    var terrainEl = editing ? built.svg : built.svg.cloneNode(true);
    stage.appendChild(terrainEl);

    var pathSvg = buildPathsSvg(api, grid, W, H, previewPlayer ? playerMarkers(grid, activeLayer, onLayer) : onLayer, edState ? edState.paths : units.paths);
    if (pathSvg) stage.appendChild(pathSvg);

    var previewSvg = null, previewG = null;
    if (editing) {
      previewSvg = api.svgEl("svg", { "class": "rk-map2-preview-svg", viewBox: "0 0 " + fixed(W) + " " + fixed(H), preserveAspectRatio: "xMidYMid meet" });
      previewG = api.svgEl("g", { "class": "rk-map2-preview" });
      previewSvg.appendChild(previewG);
      stage.appendChild(previewSvg);
    }

    var builtUnits = buildUnitsLayer(api, ctx, n, grid, activeLayer, layers, onLayer, current, W, H, v, reveal && !previewPlayer, {
      editing: editing,
      previewFog: editing && !previewPlayer,
      selectedId: edState && edState.selectedMarkerId
    });
    var unitsWrap = builtUnits.el;
    var visibleUnits = builtUnits.visible;
    stage.appendChild(unitsWrap);

    // Ruler / Measure overlay (browse mode)
    var measureActive = !editing && !!(v.measure && v.measure.on);
    if (measureActive && Array.isArray(v.measure.pts) && v.measure.pts.length > 0) {
      var mPts = v.measure.pts;
      var rSvg = api.svgEl("svg", { "class": "rk-map2-ruler", viewBox: "0 0 " + fixed(W) + " " + fixed(H), preserveAspectRatio: "xMidYMid meet" });
      if (mPts.length >= 2) {
        rSvg.appendChild(api.svgEl("polyline", {
          points: mPts.map(function (q) { return fixed(q[0]) + "," + fixed(q[1]); }).join(" "),
          fill: "none", stroke: "var(--rk-accent)", "stroke-width": 2, "stroke-dasharray": "5 3",
          "stroke-linecap": "round", "stroke-linejoin": "round"
        }));
      }
      mPts.forEach(function (q, idx) {
        rSvg.appendChild(api.svgEl("circle", {
          cx: fixed(q[0]), cy: fixed(q[1]), r: idx === mPts.length - 1 ? 4 : 3,
          fill: "var(--rk-accent)", stroke: "var(--rk-bg)", "stroke-width": 1.4
        }));
      });
      stage.appendChild(rSvg);
      if (mPts.length >= 2) {
        var lastA = mPts[mPts.length - 2], lastB = mPts[mPts.length - 1];
        var midPct = worldToStagePct((lastA[0] + lastB[0]) / 2, (lastA[1] + lastB[1]) / 2, W, H);
        var pill = api.el("div", "rk-map2-ruler-pill", formatMeasureSummary(grid, activeLayer, mPts));
        pill.style.left = fixed(midPct[0]) + "%";
        pill.style.top = fixed(midPct[1]) + "%";
        stage.appendChild(pill);
      }
    }

    vp.appendChild(stage);
    root.appendChild(vp);

    if (interactive) {
      var gestureOpts = {
        W: W,
        H: H,
        isEditing: function () { return editing; },
        isMeasuring: function () { return !editing && !!(v.measure && v.measure.on); },
        onMeasureTap: function (canvasPt) {
          if (!v.measure || !v.measure.on) return;
          var snapped = snapMeasurePoint(grid, visibleUnits, canvasPt, v.zoom);
          if (!Array.isArray(v.measure.pts)) v.measure.pts = [];
          if (v.measure.pts.length < 32) v.measure.pts.push(snapped);
          api.uiSet("view", v, true);
        },
        editor: null
      };

      if (editing && editorMod && typeof editorMod.mount === "function") {
        var liveStage = {
          root: root,
          vp: vp,
          stage: stage,
          v: v,
          W: W,
          H: H,
          terrainEl: terrainEl,
          pathSvg: pathSvg,
          previewSvg: previewSvg,
          previewG: previewG,
          unitsWrap: unitsWrap,
          fit: function () {
            v.zoom = 1; v.tx = 0; v.ty = 0;
            applyView(vp, stage, v, true);
          },
          refreshCanvas: function (nextDraftLayer, nextMarkers, nextCurrentId, nextSelectedId, paths, player) {
            var nextGrid = parseGrid(nextDraftLayer);
            var nextGV = !v.gridOff && !(nextDraftLayer.grid && nextDraftLayer.grid.visible === false);
            var nextBuilt = buildTerrain(api, nextDraftLayer, nextGrid, nextGV, !player);
            var nW = nextBuilt.W, nH = nextBuilt.H;
            if (nW !== liveStage.W || nH !== liveStage.H) {
              liveStage.W = nW; liveStage.H = nH;
              gestureOpts.W = nW; gestureOpts.H = nH;
              vp.dataset.ratio = String(fixed(nW / nH));
              vp.style.aspectRatio = fixed(nW) + " / " + fixed(nH);
              applyViewportSize(vp, true);
              liveStage.previewSvg.setAttribute("viewBox", "0 0 " + fixed(nW) + " " + fixed(nH));
            }
            if (liveStage.terrainEl && liveStage.terrainEl.parentNode === stage) {
              stage.replaceChild(nextBuilt.svg, liveStage.terrainEl);
            } else {
              stage.insertBefore(nextBuilt.svg, stage.firstChild);
            }
            liveStage.terrainEl = nextBuilt.svg;
            var nextOnLayer = (nextMarkers || []).filter(function (m) { return (m.layer != null ? m.layer : firstId) === layerId; });
            var nextCur = nextCurrentId != null ? nextOnLayer.filter(function (m) { return m.id === nextCurrentId; })[0] : null;
            var nextPaths = buildPathsSvg(api, nextGrid, nW, nH, player ? playerMarkers(nextGrid, nextDraftLayer, nextOnLayer) : nextOnLayer, paths);
            if (liveStage.pathSvg && liveStage.pathSvg.parentNode === stage) stage.removeChild(liveStage.pathSvg);
            liveStage.pathSvg = nextPaths;
            if (nextPaths) stage.insertBefore(nextPaths, liveStage.previewSvg);
            var nextUnits = buildUnitsLayer(api, ctx, n, nextGrid, nextDraftLayer, layers, nextOnLayer, nextCur, nW, nH, v, api.isRevealHidden() && !player, {
              editing: true,
              previewFog: !player,
              selectedId: nextSelectedId
            });
            if (liveStage.unitsWrap && liveStage.unitsWrap.parentNode === stage) {
              stage.replaceChild(nextUnits.el, liveStage.unitsWrap);
            } else {
              stage.appendChild(nextUnits.el);
            }
            liveStage.unitsWrap = nextUnits.el;
            alignUnits();
            return { grid: nextGrid, W: nW, H: nH };
          }
        };
        function alignUnits() {
          var m = meetMetrics(vp.clientWidth, vp.clientHeight, liveStage.W, liveStage.H);
          var style = liveStage.unitsWrap.style;
          style.left = style.right = fixed(m.ox) + "px";
          style.top = style.bottom = fixed(m.oy) + "px";
        }
        gestureOpts.onResize = alignUnits;
        gestureOpts.editor = editorMod.mount(root, {
          panelId: ctx.panelId,
          nodePath: path,
          node: n,
          layerId: layerId,
          layers: layers,
          api: api,
          ctx: ctx,
          live: liveStage
        });
      } else {
        if (v.fogGuard && !reveal && (webEditor || (layer.fog && layer.fog.enabled === true))) {
          var guard = api.el("div", "rk-map2-ed-guard");
          guard.appendChild(api.el("span", "rk-grow", api.label("mapFogEditGuard", "迷雾地图需开启 GM 视角后编辑")));
          var gmBtn = api.el("button", "rk-btn", api.label("mapEnableGm", "开启 GM 视角"));
          gmBtn.type = "button";
          gmBtn.addEventListener("click", function (ev) {
            ev.stopPropagation();
            v.fogGuard = false;
            api.uiSet("view", v, false);
            if (typeof api.requestEnableGm === "function") api.requestEnableGm();
          });
          var closeG = api.el("button", "rk-btn ghost", "×");
          closeG.type = "button";
          closeG.addEventListener("click", function (ev) {
            ev.stopPropagation();
            v.fogGuard = false;
            api.uiSet("view", v, true);
          });
          guard.appendChild(gmBtn);
          guard.appendChild(closeG);
          root.appendChild(guard);
        }

        if (measureActive) {
          root.appendChild(buildRulerBar(api, grid, activeLayer, v));
        }

        var sel = !measureActive && v.selected != null ? visibleUnits.filter(function (m) { return m.id === v.selected; })[0] : null;
        if (sel) root.appendChild(unitCard(api, ctx, n, sel, current, grid, activeLayer, layers, visibleUnits, v, drillInto));

        var header = api.el("div", "rk-map2-header");
        if (bar) header.appendChild(bar);
        header.appendChild(mapTools(api, v, vp, stage, n, editorMod, beginEditForLayer));
        root.insertBefore(header, vp);
      }

      attachGestures(vp, stage, v, api, gestureOpts);

      root._hasLayer = function (lid) {
        if (!lid) return layers.length > 0;
        for (var li = 0; li < layers.length; li++) if (layers[li].id === lid) return true;
        return false;
      };
      root._openLayer = openLayerById;
      root._startEdit = beginEditForLayer;
      root._focusEntity = function (entityId) {
        var hit = null;
        units.markers.forEach(function (m) { if (!hit && (m.entityId === entityId || m.id === entityId)) hit = m; });
        if (!hit) return false;
        var target = null;
        layers.forEach(function (l) { if (!target && l.id === (hit.layer != null ? hit.layer : firstId)) target = l; });
        target = target || layer;
        var g = parseGrid(target), sz = canvasSize(g), q = markerPoint(g, hit);
        if (!reveal && (hit.hidden === true || isMarkerFogged(g, target, hit))) return false;
        v.layer = target.id; v.selected = hit.id; v.fan = null; v.measure = null;
        focusPoint(vp, v, q[0] / sz[0], q[1] / sz[1]);
        v.pulse = hit.id; v.pulseAt = Date.now();
        api.uiSet("view", v, true);
        return true;
      };
      root.addEventListener("click", function (ev) {
        if (editing) return;
        if (vp._gestured) { vp._gestured = false; return; }
        if (measureActive) return;
        if ((v.selected != null || v.fan != null) && (!ev.target || !ev.target.closest || !ev.target.closest(".rk-map2-unit, .rk-map2-pop, .rk-map2-tools, .rk-tabs-bar, .rk-map2-crumbs, .rk-map2-ruler-bar, .rk-map2-ed-guard"))) {
          v.selected = null; v.fan = null;
          api.uiSet("view", v, true);
        }
      });
    } else {
      root.classList.add("rk-map2-static");
    }
    applyView(vp, stage, v, editing);
    return root;
  }

  function snapMeasurePoint(grid, visibleUnits, canvasPt, zoom) {
    var snapTol = 14 / Math.max(0.5, numOr(zoom, 1));
    var best = null, bestD = snapTol;
    for (var i = 0; i < visibleUnits.length; i++) {
      var up = markerPoint(grid, visibleUnits[i]);
      var d = Math.hypot(up[0] - canvasPt[0], up[1] - canvasPt[1]);
      if (d <= bestD) { bestD = d; best = up; }
    }
    if (best) return [fixed(best[0]), fixed(best[1])];
    if (!grid.free) {
      var cell = pointToCell(grid, canvasPt[0], canvasPt[1]);
      var c = clamp(cell[0], 0, grid.cols - 1), r = clamp(cell[1], 0, grid.rows - 1);
      var ctr = cellCenter(grid, c, r);
      return [fixed(ctr[0]), fixed(ctr[1])];
    }
    var wx = clamp(canvasPt[0] - grid.pad[0], 0, grid.worldWidth);
    var wy = clamp(canvasPt[1] - grid.pad[1], 0, grid.worldHeight);
    if (grid.snap) {
      var step = grid.cellSize / grid.snapSubdiv;
      wx = clamp(Math.round(wx / step) * step, 0, grid.worldWidth);
      wy = clamp(Math.round(wy / step) * step, 0, grid.worldHeight);
    }
    return [fixed(grid.pad[0] + wx), fixed(grid.pad[1] + wy)];
  }

  function buildRulerBar(api, grid, layer, v) {
    var bar = api.el("div", "rk-map2-ruler-bar");
    var pts = (v.measure && v.measure.pts) || [];
    var text = pts.length >= 2
      ? formatMeasureSummary(grid, layer, pts)
      : (pts.length === 1 ? api.label("mapMeasureNext", "点击下一点测距") : api.label("mapMeasureHint", "点击地图添加测距点"));
    bar.appendChild(api.el("span", "rk-map2-ruler-text rk-ellipsis rk-grow", text));
    var undoBtn = api.el("button", "rk-btn ghost", api.label("mapMeasureUndo", "撤销一点"));
    undoBtn.type = "button";
    if (!pts.length) undoBtn.disabled = true;
    undoBtn.addEventListener("click", function (ev) {
      ev.stopPropagation();
      if (v.measure && v.measure.pts && v.measure.pts.length) { v.measure.pts.pop(); api.uiSet("view", v, true); }
    });
    var clearBtn = api.el("button", "rk-btn ghost", api.label("mapMeasureClear", "清除"));
    clearBtn.type = "button";
    if (!pts.length) clearBtn.disabled = true;
    clearBtn.addEventListener("click", function (ev) {
      ev.stopPropagation();
      if (v.measure) { v.measure.pts = []; api.uiSet("view", v, true); }
    });
    var exitBtn = api.el("button", "rk-btn", api.label("mapMeasureExit", "退出"));
    exitBtn.type = "button";
    exitBtn.addEventListener("click", function (ev) {
      ev.stopPropagation();
      v.measure = null;
      api.uiSet("view", v, true);
    });
    bar.appendChild(undoBtn);
    bar.appendChild(clearBtn);
    bar.appendChild(exitBtn);
    return bar;
  }

  function unitButton(api, ctx, n, m, p, W, H, v, extra, cellKey, isCurrent, fanX, fanY, fogged, layers, opts) {
    var ent = entityOf(api, m);
    var kind = String(m.kind || (ent && ent.kind) || "actor").toLowerCase();
    var b = api.el("button", "rk-map2-unit k-" + (KIND_CLASS[kind] || "actor"));
    b.type = "button";
    b.dataset.markerId = String(m.id);
    if (isCurrent) b.classList.add("current");
    if (opts && opts.editing ? (m.id === opts.selectedId) : (m.id === v.selected)) b.classList.add("selected");
    if (m.hidden === true || fogged) b.classList.add("ghost");
    if (v.pulse === m.id && Date.now() - (v.pulseAt || 0) < 2000) b.classList.add("pulse");
    var pct = worldToStagePct(p[0], p[1], W, H);
    b.style.left = fixed(pct[0]) + "%";
    b.style.top = fixed(pct[1]) + "%";
    if (fanX || fanY) {
      b.style.setProperty("--rk-fan-x", fanX + "px");
      b.style.setProperty("--rk-fan-y", fanY + "px");
    }
    var ring = api.safeCss(m.color) || api.safeCss(ent && ent.color);
    if (ring) b.style.setProperty("--rk-unit-ring", ring);
    var token = api.el("span", "tok");
    var avatar = ent && typeof ent.avatar === "string" && ent.avatar.indexOf("asset:") === 0 ? api.imageSrc(ent.avatar) : null;
    if (avatar) {
      b.classList.add("has-avatar");
      var img = api.el("img");
      img.src = avatar;
      img.alt = "";
      token.appendChild(img);
    } else {
      var icon = m.icon || (ent && ent.icon);
      var svg = icon ? api.renderIcon(icon, ring ? { size: 18, color: ring } : { size: 18 }) : null;
      if (svg) {
        b.classList.add("has-icon");
        token.appendChild(svg);
      } else {
        b.classList.add("has-pin");
        token.appendChild(api.el("span", "pin"));
      }
    }
    b.appendChild(token);
    if (resolveChildMap(m, ent, ctx.panelId, layers)) {
      var cb = api.el("span", "child-badge", "↗");
      cb.setAttribute("aria-hidden", "true");
      b.appendChild(cb);
    }
    if (extra > 0) b.appendChild(api.el("span", "more", "+" + extra));
    var name = unitLabel(api, m);
    b.appendChild(api.el("span", "name", name));
    b.setAttribute("aria-label", name);
    if (!(opts && opts.editing)) {
      b.addEventListener("click", function (ev) {
        ev.stopPropagation();
        if (v.measure && v.measure.on) {
          if (!Array.isArray(v.measure.pts)) v.measure.pts = [];
          if (v.measure.pts.length < 32) v.measure.pts.push([fixed(p[0]), fixed(p[1])]);
          api.uiSet("view", v, true);
          return;
        }
        if (extra > 0) { v.fan = cellKey; v.selected = null; }
        else v.selected = v.selected === m.id ? null : m.id;
        if (extra > 0 || v.selected != null) focusPoint(b.closest(".rk-map2-vp"), v, p[0] / W, p[1] / H);
        api.uiSet("view", v, true);
      });
    }
    return b;
  }

  function unitCard(api, ctx, n, m, current, grid, layer, layers, visibleUnits, v, drillInto) {
    var ent = entityOf(api, m);
    var pop = api.el("div", "rk-map2-pop");
    var main = api.el("div", "rk-map2-pop-main");
    var txt = api.el("div", "txt");
    txt.appendChild(api.el("div", "name", unitLabel(api, m)));
    var zones = zonesOf(grid, layer);
    var mPt = markerPoint(grid, m);
    var z = zoneAt(zones, trunc(numOr(m.col, -1)), trunc(numOr(m.row, -1)), grid, mPt[0] - grid.pad[0], mPt[1] - grid.pad[1]);
    var sub = [];
    if (z) sub.push(z.label);
    if (current && current.id !== m.id) {
      sub.push(api.label("mapFrom", "From %1$s: %2$s").replace("%1$s", unitLabel(api, current)).replace("%2$s", relationText(api, grid, layer, markerPoint(grid, current), mPt)));
    }
    if (m.desc) sub.push(api.interp(m.desc, ctx));
    if (sub.length) txt.appendChild(api.el("div", "desc", sub.join(" · ")));
    main.appendChild(txt);

    var acts = api.el("div", "rk-map2-pop-acts");
    var childTarget = resolveChildMap(m, ent, ctx.panelId, layers);
    if (childTarget) {
      var enterBtn = api.el("button", "rk-btn", api.label("mapEnterChild", "进入地图 ↗"));
      enterBtn.type = "button";
      enterBtn.addEventListener("click", function (ev) { ev.stopPropagation(); drillInto(childTarget); });
      acts.appendChild(enterBtn);
    }
    if (m.entityId != null && !(api.isPreview && api.isPreview())) {
      var prof = api.el("button", "rk-btn ghost", api.label("details", "Profile"));
      prof.type = "button";
      prof.addEventListener("click", function (ev) { ev.stopPropagation(); api.openEntityCard(String(m.entityId)); });
      acts.appendChild(prof);
    }
    var action = m.action || (n.action ? { fill: n.action.fill, label: n.action.label } : null);
    if (action && api.hasAction(action) && !(api.isPreview && api.isPreview())) {
      var actx = { state: ctx.state, item: Object.assign({}, m, { label: unitLabel(api, m) }) };
      var go = api.el("button", "rk-btn", api.interp(action.label || "↵", actx));
      go.type = "button";
      go.addEventListener("click", function (ev) { ev.stopPropagation(); api.act(action, actx); });
      acts.appendChild(go);
    }
    if (acts.children.length) main.appendChild(acts);
    pop.appendChild(main);

    // Location marker: aggregate up to 5 other visible markers in the same cell/zone (10-18).
    var kind = String(m.kind || (ent && ent.kind) || "actor").toLowerCase();
    if ((KIND_CLASS[kind] || "actor") === "place") {
      var others = [];
      for (var i = 0; i < visibleUnits.length && others.length < 5; i++) {
        var o = visibleUnits[i];
        if (o.id === m.id) continue;
        var sameSpot = false;
        if (grid.free) {
          var oPt = markerPoint(grid, o);
          if (z && pointInFreeZone(z.raw, oPt[0] - grid.pad[0], oPt[1] - grid.pad[1])) sameSpot = true;
          else if (Math.hypot(oPt[0] - mPt[0], oPt[1] - mPt[1]) <= 36) sameSpot = true;
        } else {
          var oc = trunc(numOr(o.col, -99)), orr = trunc(numOr(o.row, -99));
          var mc = trunc(numOr(m.col, -98)), mr = trunc(numOr(m.row, -98));
          if (oc === mc && orr === mr) sameSpot = true;
          else if (z && zoneAt([z], oc, orr)) sameSpot = true;
        }
        if (sameSpot) others.push(o);
      }
      if (others.length) {
        var pres = api.el("div", "rk-map2-present rk-scroll-x");
        pres.appendChild(api.el("span", "rk-map2-present-lbl", api.label("mapPresent", "在场：")));
        others.forEach(function (o) {
          var chip = api.el("button", "rk-map2-present-chip", unitLabel(api, o));
          chip.type = "button";
          chip.addEventListener("click", function (ev) {
            ev.stopPropagation();
            v.selected = o.id;
            var pt = markerPoint(grid, o), size = canvasSize(grid);
            focusPoint(pop.parentNode.querySelector(".rk-map2-vp"), v, pt[0] / size[0], pt[1] / size[1]);
            api.uiSet("view", v, true);
          });
          pres.appendChild(chip);
        });
        pop.appendChild(pres);
      }
    }
    return pop;
  }

  function toolIcon(api, d) {
    var s = api.svgEl("svg", { viewBox: "0 0 24 24", fill: "none", stroke: "currentColor", "stroke-width": 1.8, "stroke-linecap": "round", "stroke-linejoin": "round", width: 16, height: 16 });
    s.appendChild(api.svgEl("path", { d: d }));
    return s;
  }

  function mapTools(api, v, vp, stage, n, editorMod, onStartEdit) {
    var box = api.el("div", "rk-map2-tools");
    var gridBtn = api.el("button", "rk-map2-tool" + (v.gridOff ? "" : " on"));
    gridBtn.type = "button";
    gridBtn.setAttribute("aria-label", api.label("mapGrid", "Grid"));
    gridBtn.appendChild(toolIcon(api, "M4 4h16v16H4zM4 9.3h16M4 14.7h16M9.3 4v16M14.7 4v16"));
    gridBtn.addEventListener("click", function (ev) { ev.stopPropagation(); v.gridOff = !v.gridOff; api.uiSet("view", v, true); });

    var homeBtn = api.el("button", "rk-map2-tool");
    homeBtn.type = "button";
    homeBtn.setAttribute("aria-label", api.label("mapRecenter", "Recenter"));
    homeBtn.appendChild(toolIcon(api, "M12 3v3M12 18v3M3 12h3M18 12h3M12 8a4 4 0 1 0 0 8a4 4 0 1 0 0-8z"));
    homeBtn.addEventListener("click", function (ev) {
      ev.stopPropagation();
      v.zoom = 1; v.tx = 0; v.ty = 0;
      applyView(vp, stage, v, false);
      api.uiSet("view", v, false);
    });

    var measOn = !!(v.measure && v.measure.on);
    var measBtn = api.el("button", "rk-map2-tool" + (measOn ? " on" : ""));
    measBtn.type = "button";
    measBtn.setAttribute("aria-label", api.label("mapMeasure", "测距"));
    measBtn.appendChild(toolIcon(api, "M3 17L17 3l4 4L7 21H3v-4zM13 7l2 2M10 10l1.5 1.5M7 13l2 2"));
    measBtn.appendChild(api.el("span", null, api.label("mapMeasure", "测距")));
    measBtn.addEventListener("click", function (ev) {
      ev.stopPropagation();
      if (v.measure && v.measure.on) v.measure = null;
      else { v.measure = { on: true, pts: [] }; v.selected = null; v.fan = null; }
      api.uiSet("view", v, true);
    });

    box.appendChild(gridBtn);
    box.appendChild(homeBtn);
    box.appendChild(measBtn);

    if (n.editable !== false && editorMod) {
      var editBtn = api.el("button", "rk-map2-tool");
      editBtn.type = "button";
      editBtn.setAttribute("aria-label", api.label("mapEdit", "编辑"));
      editBtn.appendChild(toolIcon(api, "M12 20h9M16.5 3.5a2.12 2.12 0 1 1 3 3L7 19l-4 1 1-4z"));
      editBtn.appendChild(api.el("span", null, api.label("mapEdit", "编辑")));
      editBtn.addEventListener("click", function (ev) {
        ev.stopPropagation();
        onStartEdit();
      });
      box.appendChild(editBtn);
    }
    return box;
  }

  // ---------- zoom, pan & unified gesture state machine (10-15) ----------
  var MIN_ZOOM = 0.6, MAX_ZOOM = 3.5;

  function focusPoint(vp, v, x, y) {
    var w = vp.clientWidth, h = vp.clientHeight;
    v.zoom = Math.max(v.zoom, 1.8);
    v.tx = w * (0.5 - v.zoom * clamp(x, 0, 1));
    v.ty = h * (0.5 - v.zoom * clamp(y, 0, 1));
    v.width = w; v.height = h;
  }

  function clampView(v, w, h) {
    if (v.zoom <= 1) {
      v.tx = (w - w * v.zoom) / 2;
      v.ty = (h - h * v.zoom) / 2;
      return;
    }
    // Even an edge marker can sit under the centre of the viewport.
    v.tx = clamp(v.tx, w * (0.5 - v.zoom), w / 2);
    v.ty = clamp(v.ty, h * (0.5 - v.zoom), h / 2);
  }

  function applyView(vp, stage, v, isEditing) {
    stage.style.transform = "translate(" + fixed(v.tx) + "px," + fixed(v.ty) + "px) scale(" + fixed(v.zoom) + ")";
    stage.style.setProperty("--rk-map-uz", String(fixed(1 / Math.sqrt(v.zoom))));
    vp.style.touchAction = (isEditing || v.zoom > 1.02) ? "none" : "pan-y";
    vp.classList.toggle("zoomed", v.zoom > 1.02);
    vp.classList.toggle("far", v.zoom < 0.9);
  }

  /**
   * Single unified touch/mouse state machine owning BROWSE, MEASURE, and EDIT modes (Ruling 10-15).
   * - Never restores pan-y while editing;
   * - In EDIT, 2nd finger immediately cancels active single-finger stroke, enters pinch/2-finger pan,
   *   and ignores new single-finger strokes until ALL fingers lift (touches.length === 0);
   * - Rolls back active stroke on touchcancel / window.blur / visibilitychange and suppresses trailing click;
   * - Zero long-press timers anywhere.
   */
  function attachGestures(vp, stage, v, api, opts) {
    opts = opts || {};
    var g = null;
    var waitAllUp = false;
    var lastTouchAt = 0;
    var observer;
    if (typeof ResizeObserver !== "undefined") {
      observer = new ResizeObserver(function () {
        var w = vp.clientWidth, h = vp.clientHeight;
        if (!w || !h) return;
        if (v.width && v.height) {
          v.tx *= w / v.width; v.ty *= h / v.height;
        }
        v.width = w; v.height = h;
        clampView(v, w, h);
        if (opts.onResize) opts.onResize();
        applyView(vp, stage, v, editingNow());
      });
      observer.observe(vp);
    }

    function editingNow() { return !!(opts.isEditing && opts.isEditing()); }
    function measuringNow() { return !!(opts.isMeasuring && opts.isMeasuring()); }
    function pt(t) {
      var r = vp.getBoundingClientRect ? vp.getBoundingClientRect() : { left: 0, top: 0 };
      return [t.clientX - r.left, t.clientY - r.top];
    }
    function ignoreTarget(target) {
      if (!target || !target.closest) return false;
      return !!target.closest(".rk-map2-tools, .rk-map2-ed-pop, .rk-map2-ed-bar, .rk-map2-ed-dock, .rk-map2-ed-confirm, .rk-map2-ed-guard");
    }
    function markGestured() {
      vp._gestured = true;
      // The next physical press clears this, without swallowing a quick deliberate tap.
    }
    function abortActive() {
      if (g && g.mode === "edit" && opts.editor && typeof opts.editor.cancelStroke === "function") {
        opts.editor.cancelStroke();
      }
      g = null;
      waitAllUp = false;
      stage.classList.remove("moving");
      applyView(vp, stage, v, editingNow());
      markGestured();
    }
    function startPinch(e) {
      if (g && g.mode === "edit" && opts.editor && typeof opts.editor.cancelStroke === "function") {
        opts.editor.cancelStroke();
      }
      waitAllUp = true;
      if (!editingNow() && e.cancelable === false) { g = null; return; }
      var a = pt(e.touches[0]), b = pt(e.touches[1]);
      g = {
        mode: "pinch",
        d0: Math.hypot(a[0] - b[0], a[1] - b[1]) || 1,
        m0: [(a[0] + b[0]) / 2, (a[1] + b[1]) / 2],
        z0: v.zoom, tx0: v.tx, ty0: v.ty,
        w: vp.clientWidth || opts.W || 300, h: vp.clientHeight || opts.H || 200,
        moved: true
      };
      if (e.cancelable) e.preventDefault();
      stage.classList.add("moving");
    }

    vp.addEventListener("touchstart", function (e) {
      lastTouchAt = Date.now();
      vp._gestured = false;
      if (ignoreTarget(e.target)) return;
      if (e.touches.length >= 2) {
        startPinch(e);
        return;
      }
      if (e.touches.length !== 1) return;
      if (waitAllUp) return;
      var t = e.touches[0];
      if (editingNow() && opts.editor && !opts.editor.panning()) {
        if (e.cancelable) e.preventDefault();
        var wp = clientToWorld(vp, v, opts.W, opts.H, t.clientX, t.clientY);
        g = { mode: "edit", p0: pt(t), lastWp: wp, moved: false };
        if (typeof opts.editor.onPointerDown === "function") opts.editor.onPointerDown(wp, e);
      } else if (v.zoom > 1.02 || !measuringNow()) {
        g = { mode: "pan", p0: pt(t), z0: v.zoom, tx0: v.tx, ty0: v.ty, w: vp.clientWidth, h: vp.clientHeight, moved: false, clientX: t.clientX, clientY: t.clientY };
      } else if (measuringNow()) {
        g = { mode: "tap", p0: pt(t), moved: false, clientX: t.clientX, clientY: t.clientY };
      } else {
        g = null;
      }
    }, { passive: false });

    function panTo(p, e) {
      var dx = p[0] - g.p0[0], dy = p[1] - g.p0[1];
      if (!g.moved && Math.hypot(dx, dy) < 6) return;
      if (!g.moved && v.zoom <= 1.02) {
        if (!editingNow() && Math.abs(dx) < Math.abs(dy)) { g = null; return; }
        v.zoom = 1.25;
        g.tx0 = g.p0[0] - (g.p0[0] - g.tx0) * v.zoom / g.z0;
        g.ty0 = g.p0[1] - (g.p0[1] - g.ty0) * v.zoom / g.z0;
      }
      g.moved = true;
      v.tx = g.tx0 + dx; v.ty = g.ty0 + dy;
      stage.classList.add("moving");
      if (e.cancelable) e.preventDefault();
      clampView(v, g.w, g.h);
      applyView(vp, stage, v, editingNow());
    }

    vp.addEventListener("touchmove", function (e) {
      lastTouchAt = Date.now();
      if (e.touches.length >= 2) {
        if (!g || g.mode !== "pinch") { startPinch(e); return; }
        var a = pt(e.touches[0]), b = pt(e.touches[1]);
        var d = Math.hypot(a[0] - b[0], a[1] - b[1]), m = [(a[0] + b[0]) / 2, (a[1] + b[1]) / 2];
        var z = clamp(g.z0 * d / g.d0, MIN_ZOOM, MAX_ZOOM);
        var px = (g.m0[0] - g.tx0) / g.z0, py = (g.m0[1] - g.ty0) / g.z0;
        v.zoom = z; v.tx = m[0] - px * z; v.ty = m[1] - py * z;
        if (e.cancelable) e.preventDefault();
        clampView(v, g.w, g.h);
        applyView(vp, stage, v, editingNow());
        return;
      }
      if (!g || e.touches.length !== 1) return;
      var t = e.touches[0];
      if (g.mode === "edit" && !waitAllUp && opts.editor) {
        if (e.cancelable) e.preventDefault();
        var wp = clientToWorld(vp, v, opts.W, opts.H, t.clientX, t.clientY);
        g.moved = true; g.lastWp = wp;
        if (typeof opts.editor.onPointerMove === "function") opts.editor.onPointerMove(wp, e);
      } else if (g.mode === "pan") {
        panTo(pt(t), e);
      } else if (g.mode === "tap") {
        var tp = pt(t);
        if (Math.hypot(tp[0] - g.p0[0], tp[1] - g.p0[1]) > 10) g.moved = true;
      }
    }, { passive: false });

    vp.addEventListener("touchend", function (e) {
      lastTouchAt = Date.now();
      if (!g) {
        if (e.touches.length === 0) waitAllUp = false;
        return;
      }
      if (g.mode === "edit") {
        if (e.touches.length > 0) return;
        var lastWp = g.lastWp;
        if (!waitAllUp && opts.editor && typeof opts.editor.onPointerUp === "function") {
          var ct = e.changedTouches && e.changedTouches[0];
          var upWp = ct ? clientToWorld(vp, v, opts.W, opts.H, ct.clientX, ct.clientY) : lastWp;
          opts.editor.onPointerUp(upWp, e);
        }
        g = null; waitAllUp = false;
        markGestured();
        return;
      }
      if (g.mode === "pinch") {
        if (e.touches.length > 0) return;
        g = null; waitAllUp = false;
        stage.classList.remove("moving");
        applyView(vp, stage, v, editingNow());
        api.uiSet("view", v, false);
        markGestured();
        return;
      }
      if (g.mode === "pan") {
        var wasPanMoved = g.moved, panCx = g.clientX, panCy = g.clientY;
        g = null;
        if (e.touches.length === 0) waitAllUp = false;
        stage.classList.remove("moving");
        applyView(vp, stage, v, editingNow());
        api.uiSet("view", v, false);
        if (wasPanMoved) {
          markGestured();
        } else if (measuringNow() && opts.onMeasureTap && (!e.target || !e.target.closest || !e.target.closest(".rk-map2-unit"))) {
          markGestured();
          opts.onMeasureTap(clientToWorld(vp, v, opts.W, opts.H, panCx, panCy), e);
        }
        return;
      }
      if (g.mode === "tap") {
        var tapMoved = g.moved, tapCx = g.clientX, tapCy = g.clientY;
        g = null;
        if (e.touches.length === 0) waitAllUp = false;
        if (!tapMoved && !vp._gestured && measuringNow() && opts.onMeasureTap && (!e.target || !e.target.closest || !e.target.closest(".rk-map2-unit"))) {
          markGestured();
          opts.onMeasureTap(clientToWorld(vp, v, opts.W, opts.H, tapCx, tapCy), e);
        }
      }
    });

    vp.addEventListener("touchcancel", abortActive);

    // Mouse / CDP desktop pointer support (strictly skipped right after touch events)
    var mouseDown = false;
    var onMouseMove = function (e) {
      if (!mouseDown || !g) return;
      if (!e.buttons) { mouseDown = false; abortActive(); return; }
      if (g.mode === "pan") {
        panTo(pt(e), e);
        return;
      }
      if (g.mode !== "edit" || !opts.editor) return;
      var wp = clientToWorld(vp, v, opts.W, opts.H, e.clientX, e.clientY);
      g.moved = true; g.lastWp = wp;
      if (typeof opts.editor.onPointerMove === "function") opts.editor.onPointerMove(wp, e);
    };
    var onMouseUp = function (e) {
      if (!mouseDown) return;
      mouseDown = false;
      if (g && g.mode === "pan") {
        var dragged = g.moved;
        g = null;
        stage.classList.remove("moving");
        if (dragged) markGestured();
        return;
      }
      if (g && g.mode === "edit" && opts.editor && typeof opts.editor.onPointerUp === "function") {
        opts.editor.onPointerUp(clientToWorld(vp, v, opts.W, opts.H, e.clientX, e.clientY), e);
      }
      g = null;
      markGestured();
    };
    vp.addEventListener("mousedown", function (e) {
      if (Date.now() - lastTouchAt < 500 || e.button !== 0 || ignoreTarget(e.target)) return;
      vp._gestured = false;
      if (editingNow() && opts.editor && !opts.editor.panning()) {
        mouseDown = true;
        var wp = clientToWorld(vp, v, opts.W, opts.H, e.clientX, e.clientY);
        g = { mode: "edit", lastWp: wp, moved: false };
        if (typeof opts.editor.onPointerDown === "function") opts.editor.onPointerDown(wp, e);
      } else if (v.zoom > 1.02 || editingNow() || !measuringNow()) {
        mouseDown = true;
        g = { mode: "pan", p0: pt(e), tx0: v.tx, ty0: v.ty, z0: v.zoom, w: vp.clientWidth, h: vp.clientHeight };
      }
    });
    vp.addEventListener("wheel", function (e) {
      if (!e.ctrlKey && !e.metaKey) return;
      e.preventDefault();
      var point = pt(e);
      var factor = e.deltaY < 0 ? 1.15 : (1 / 1.15);
      var prevZoom = v.zoom || 1;
      var nextZoom = clamp(prevZoom * factor, MIN_ZOOM, MAX_ZOOM);
      if (Math.abs(nextZoom - prevZoom) < 0.001) return;
      var wx = (point[0] - v.tx) / prevZoom;
      var wy = (point[1] - v.ty) / prevZoom;
      v.zoom = nextZoom;
      v.tx = point[0] - wx * nextZoom;
      v.ty = point[1] - wy * nextZoom;
      clampView(v, vp.clientWidth, vp.clientHeight);
      applyView(vp, stage, v, editingNow());
      api.uiSet("view", v, false);
    }, { passive: false });
    if (typeof window !== "undefined" && typeof window.addEventListener === "function") {
      window.addEventListener("mousemove", onMouseMove);
      window.addEventListener("mouseup", onMouseUp);
    } else {
      vp.addEventListener("mousemove", onMouseMove);
      vp.addEventListener("mouseup", onMouseUp);
    }
    vp.addEventListener("click", function (e) {
      if (vp._gestured && e.detail) { e.preventDefault(); e.stopPropagation(); return; }
      if (editingNow() || ignoreTarget(e.target) || e.target.closest("button, .rk-map-pop")) return;
      if (measuringNow() && opts.onMeasureTap) {
        opts.onMeasureTap(clientToWorld(vp, v, opts.W, opts.H, e.clientX, e.clientY), e);
      } else if (!measuringNow()) {
        var point = pt(e);
        focusPoint(vp, v, (point[0] - v.tx) / (v.zoom * vp.clientWidth), (point[1] - v.ty) / (v.zoom * vp.clientHeight));
        applyView(vp, stage, v, false);
        api.uiSet("view", v, false);
      }
    }, true);

    if (typeof window !== "undefined" && typeof window.addEventListener === "function") {
      var onVis = function () { if (typeof document === "undefined" || document.hidden) abortActive(); };
      window.addEventListener("blur", abortActive);
      if (typeof document !== "undefined" && typeof document.addEventListener === "function") {
        document.addEventListener("visibilitychange", onVis);
      }
      vp._cleanupGestures = function () {
        if (observer) observer.disconnect();
        window.removeEventListener("mousemove", onMouseMove);
        window.removeEventListener("mouseup", onMouseUp);
        window.removeEventListener("blur", abortActive);
        if (typeof document !== "undefined" && typeof document.removeEventListener === "function") {
          document.removeEventListener("visibilitychange", onVis);
        }
      };
    }
  }

  function attachLegacy(vp, stage, v, api) {
    attachGestures(vp, stage, v, api, {});
    applyView(vp, stage, v, false);
    return function (marker) {
      focusPoint(vp, v, numOr(marker.x, 50) / 100, numOr(marker.y, 50) / 100);
    };
  }

  function openTarget(panelId, layerId, returnCrumb) {
    if (typeof document === "undefined" || typeof document.querySelectorAll !== "function") return false;
    var maps = document.querySelectorAll(".rk-map2[data-panel-id]");
    var chosen = null;
    for (var i = 0; i < maps.length; i++) {
      var m = maps[i];
      if (panelId && m.dataset.panelId !== panelId) continue;
      if (layerId && m._hasLayer && !m._hasLayer(layerId)) continue;
      chosen = m;
      break;
    }
    if (!chosen && panelId) {
      for (var j = 0; j < maps.length; j++) {
        if (maps[j].dataset.panelId === panelId) { chosen = maps[j]; break; }
      }
    }
    if (!chosen || typeof chosen._openLayer !== "function") return false;
    var ok = chosen._openLayer(layerId || "", returnCrumb || null);
    if (ok) {
      var fresh = document.querySelector('.rk-map2[data-panel-id="' + (typeof CSS !== "undefined" && CSS.escape ? CSS.escape(chosen.dataset.panelId) : chosen.dataset.panelId) + '"]') || chosen;
      if (fresh && typeof fresh.scrollIntoView === "function") fresh.scrollIntoView({ behavior: "smooth", block: "center" });
    }
    return ok;
  }

  // Exposed pure geometry, fog, hit-testing & coordinate helpers (read-only).
  var geo = Object.freeze({
    parseGrid: parseGrid, toAxial: toAxial, fromAxial: fromAxial, cubeRound: cubeRound,
    neighbors: neighbors, sides: sides, distance: distance, cellCenter: cellCenter,
    pointToCell: pointToCell, canvasSize: canvasSize, edgeKey: edgeKey, edgeCells: edgeCells,
    normalizeEdgeKey: normalizeEdgeKey, edgeSegment: edgeSegment, regionBorder: regionBorder,
    selectCells: selectCells, resolveEdgeRef: resolveEdgeRef, rasterize: rasterize,
    parsePoint: parsePoint, parsePoints: parsePoints, parseRectBounds: parseRectBounds, parseCircle: parseCircle,
    pointToSegmentDist: pointToSegmentDist, segmentsIntersect: segmentsIntersect, segmentToSegmentDist: segmentToSegmentDist,
    pointInPolygon: pointInPolygon, catmullRomFlatten: catmullRomFlatten, catmullRomPathD: catmullRomPathD,
    vectorStrokeWidth: vectorStrokeWidth, segmentIntersectsVector: segmentIntersectsVector,
    pointInFreeZone: pointInFreeZone, polygonInteriorPoint: polygonInteriorPoint, zoneInteriorPoint: zoneInteriorPoint,
    hitTestEdge: hitTestEdge, hitTestVector: hitTestVector,
    isCellRevealed: isCellRevealed, packGridFog: packGridFog, isPointRevealed: isPointRevealed,
    meetMetrics: meetMetrics, clientToWorld: clientToWorld, worldToStagePct: worldToStagePct,
    markerPoint: markerPoint, maxViewportHeight: maxViewportHeight,
    FILL_TOKENS: Object.freeze(Object.assign({}, FILL_TOKENS)),
    PATTERN_NAMES: Object.freeze(["solid"].concat(Object.keys(PATTERNS))),
    EDGE_PRESETS: Object.freeze(EDGE_PRESET_LIST.slice())
  });

  window.rkBoardMap = Object.freeze({
    geo: geo,
    render: render,
    attachLegacy: attachLegacy,
    openTarget: openTarget
  });
})();
