/*
 * Phase 4A Module C: graph - declarative narrative relationship graph.
 * Strictly ES5, DOM-only rendering, offline-only, tap-driven interactions.
 * Enforces P0-2 anti-spoiler endpoint validation against the final visible node set.
 */
(function () {
  "use strict";

  var RESERVED_KEYS = { __proto__: 1, constructor: 1, prototype: 1 };
  var KIND_ALIASES = {
    character: "actor",
    npc: "actor",
    person: "actor",
    place: "location",
    scene: "location",
    clue: "item",
    object: "item",
    prop: "item",
    faction: "group"
  };
  var GROUP_PALETTE = [
    "var(--rk-accent)",
    "var(--rk-accent-2)",
    "var(--rk-accent-3)",
    "var(--rk-ok)",
    "var(--rk-warn)"
  ];

  function hasOwn(obj, key) {
    return !!(obj && typeof obj === "object" && !RESERVED_KEYS[key] && Object.prototype.hasOwnProperty.call(obj, key));
  }

  function normalizeKind(kind) {
    if (!kind) return "";
    var s = String(kind).trim().toLowerCase();
    return KIND_ALIASES[s] || s;
  }

  function sanitizeId(raw) {
    return String(raw || "g").replace(/[^A-Za-z0-9_-]/g, "_").slice(0, 40);
  }

  function round1(v) {
    return Math.round(v * 10) / 10;
  }

  function clamp(v, lo, hi) {
    return Math.max(lo, Math.min(hi, v));
  }

  function isHiddenEntry(obj) {
    return !!(obj && typeof obj === "object" && (
      obj.hiddenOnly === true ||
      obj.hidden === true ||
      obj.hiddenEntity === true
    ));
  }

  function truncateVisual(str, maxUnits) {
    var s = String(str || "").trim();
    if (!s) return "";
    var units = 0;
    var out = "";
    for (var i = 0; i < s.length; i++) {
      var code = s.charCodeAt(i);
      var w = code > 0x2e7f ? 1.65 : 1;
      if (units + w > maxUnits) {
        return out + "\u2026";
      }
      units += w;
      out += s.charAt(i);
    }
    return out;
  }

  function nodeMonogram(name) {
    var s = String(name || "").trim();
    if (!s) return "?";
    var firstCode = s.charCodeAt(0);
    if (firstCode > 0x2e7f) return s.slice(0, 1);
    var parts = s.split(/\s+/);
    if (parts.length >= 2 && parts[0] && parts[1]) {
      return (parts[0].charAt(0) + parts[1].charAt(0)).toUpperCase();
    }
    return s.slice(0, 2).toUpperCase();
  }

  function resolveEdgeColor(edge, api) {
    var explicit = api.safeCss(edge.color);
    if (explicit) return explicit;
    var probe = [
      edge.affinity || "",
      edge.tone || "",
      edge.kind || "",
      edge.label || ""
    ].join(" ").toLowerCase();

    if (/(^|[^a-z])(ally|allied|friendly|friend|trust|trusted|bond|partner|love|family|loyal|positive|ok)([^a-z]|$)/.test(probe) ||
        probe.indexOf("\u53cb\u597d") >= 0 || probe.indexOf("\u540c\u76df") >= 0 ||
        probe.indexOf("\u4fe1\u4efb") >= 0 || probe.indexOf("\u4eb2\u5bc6") >= 0 ||
        probe.indexOf("\u4f19\u4f34") >= 0) {
      return "var(--rk-ok)";
    }
    if (/(^|[^a-z])(hostile|rival|enemy|hate|hatred|betray|betrayal|war|danger|conflict|nemesis|negative)([^a-z]|$)/.test(probe) ||
        probe.indexOf("\u654c\u5bf9") >= 0 || probe.indexOf("\u4ec7\u654c") >= 0 ||
        probe.indexOf("\u5bbf\u654c") >= 0 || probe.indexOf("\u80cc\u53db") >= 0 ||
        probe.indexOf("\u51b2\u7a81") >= 0) {
      return "var(--rk-danger)";
    }
    if (/(^|[^a-z])(mystery|mysterious|tense|tension|complex|secret|suspect|suspicious|caution|warn|neutral|uncertain|debt|complicated)([^a-z]|$)/.test(probe) ||
        probe.indexOf("\u795e\u79d8") >= 0 || probe.indexOf("\u7d27\u5f20") >= 0 ||
        probe.indexOf("\u590d\u6742") >= 0 || probe.indexOf("\u6000\u7591") >= 0 ||
        probe.indexOf("\u9690\u79d8") >= 0) {
      return "var(--rk-warn)";
    }
    return "var(--rk-accent)";
  }

  function passesNodeFilter(item, filter) {
    if (!filter || typeof filter !== "object") return true;
    if (filter.kind && filter.kind !== "all") {
      if (normalizeKind(item.kind) !== normalizeKind(filter.kind)) return false;
    }
    if (filter.group && item.group !== String(filter.group)) return false;
    if (filter.faction && item.group !== String(filter.faction)) return false;
    if (filter.status && item.status !== String(filter.status)) return false;
    if (filter.statusNot && item.status === String(filter.statusNot)) return false;
    return true;
  }

  function resolveGraphData(node, ctx, api) {
    var revealHidden = api.isRevealHidden();
    var rawEntities = (ctx && ctx.state && ctx.state._entities && typeof ctx.state._entities === "object")
      ? ctx.state._entities
      : null;
    var maxNodes = clamp(Math.floor(api.num(node.maxNodes, 12)), 2, 18);

    function existingEntityKey(candidate) {
      if (!rawEntities || candidate == null) return null;
      var k = String(candidate);
      if (!k || !hasOwn(rawEntities, k)) return null;
      var ent = rawEntities[k];
      if (!ent || typeof ent !== "object") return null;
      if (!revealHidden && isHiddenEntry(ent)) return null;
      return k;
    }

    var rawList = [];
    var seenIds = Object.create(null);
    var hasCustomNodes = node.nodesBind != null || Array.isArray(node.nodes);

    if (hasCustomNodes) {
      var customNodes = node.nodesBind != null ? api.scope(ctx, node.nodesBind) : node.nodes;
      if (Array.isArray(customNodes)) {
        for (var ci = 0; ci < customNodes.length; ci++) {
          var cn = customNodes[ci];
          if (!cn || typeof cn !== "object") continue;
          if (!revealHidden && isHiddenEntry(cn)) continue;
          var cid = cn.id != null ? String(cn.id) : (cn.entityId != null ? String(cn.entityId) : "");
          if (!cid || seenIds[cid]) continue;
          var entKey = existingEntityKey(cn.entityId != null ? cn.entityId : cid);
          var entObj = entKey ? rawEntities[entKey] : null;
          var normCustom = {
            id: cid,
            entityKey: entKey,
            name: cn.name != null ? String(cn.name) : (entObj && entObj.name != null ? String(entObj.name) : cid),
            kind: cn.kind != null ? String(cn.kind) : (entObj && entObj.kind != null ? String(entObj.kind) : ""),
            group: cn.group != null ? String(cn.group) : (cn.faction != null ? String(cn.faction) : (entObj && (entObj.group || entObj.faction) ? String(entObj.group || entObj.faction) : "")),
            status: cn.status != null ? String(cn.status) : (entObj && entObj.status != null ? String(entObj.status) : ""),
            subtitle: cn.subtitle != null ? String(cn.subtitle) : (cn.role != null ? String(cn.role) : (entObj && (entObj.subtitle || entObj.summary) ? String(entObj.subtitle || entObj.summary) : "")),
            icon: cn.icon != null ? String(cn.icon) : (entObj && entObj.icon != null ? String(entObj.icon) : ""),
            avatar: cn.avatar != null ? String(cn.avatar) : (cn.image != null ? String(cn.image) : (entObj && (entObj.avatar || entObj.image) ? String(entObj.avatar || entObj.image) : "")),
            color: cn.color != null ? String(cn.color) : (entObj && entObj.color != null ? String(entObj.color) : "")
          };
          if (!passesNodeFilter(normCustom, node.filter)) continue;
          seenIds[cid] = true;
          rawList.push(normCustom);
        }
      }
    } else if (rawEntities) {
      var idList = null;
      if (node.idsBind != null) {
        var boundIds = api.scope(ctx, node.idsBind);
        if (Array.isArray(boundIds)) idList = boundIds;
      } else if (Array.isArray(node.ids)) {
        idList = node.ids;
      }
      var keys = idList ? idList : Object.keys(rawEntities);
      for (var ei = 0; ei < keys.length; ei++) {
        var key = String(keys[ei]);
        if (!key || seenIds[key]) continue;
        var verifiedKey = existingEntityKey(key);
        if (!verifiedKey) continue;
        var e = rawEntities[verifiedKey];
        var normEnt = {
          id: verifiedKey,
          entityKey: verifiedKey,
          name: e.name != null ? String(e.name) : verifiedKey,
          kind: e.kind != null ? String(e.kind) : "",
          group: e.group != null ? String(e.group) : (e.faction != null ? String(e.faction) : ""),
          status: e.status != null ? String(e.status) : "",
          subtitle: e.subtitle != null ? String(e.subtitle) : (e.role != null ? String(e.role) : (e.summary != null ? String(e.summary) : "")),
          icon: e.icon != null ? String(e.icon) : "",
          avatar: e.avatar != null ? String(e.avatar) : (e.image != null ? String(e.image) : ""),
          color: e.color != null ? String(e.color) : ""
        };
        if (!passesNodeFilter(normEnt, node.filter)) continue;
        seenIds[verifiedKey] = true;
        rawList.push(normEnt);
      }
    }

    var visibleNodes = rawList.slice(0, maxNodes);
    var nodeMap = Object.create(null);
    for (var vi = 0; vi < visibleNodes.length; vi++) {
      nodeMap[visibleNodes[vi].id] = visibleNodes[vi];
    }

    // P0-2: Always resolve BOTH endpoints against final visible node map after filtering & maxNodes truncation.
    var hasCustomEdges = node.edgesBind != null || Array.isArray(node.edges);
    var rawEdges = hasCustomEdges
      ? (node.edgesBind != null ? api.scope(ctx, node.edgesBind) : node.edges)
      : api.listRelations();

    var visibleEdges = [];
    var edgeMap = Object.create(null);
    if (Array.isArray(rawEdges)) {
      for (var ri = 0; ri < rawEdges.length; ri++) {
        var re = rawEdges[ri];
        if (!re || typeof re !== "object") continue;
        if (!revealHidden && (re.hidden === true || re.hiddenOnly === true)) continue;
        var fromId = re.from != null ? String(re.from) : "";
        var toId = re.to != null ? String(re.to) : "";
        if (!fromId || !toId || fromId === toId) continue;
        if (!hasOwn(nodeMap, fromId) || !hasOwn(nodeMap, toId)) continue;
        var eid = re.id != null ? String(re.id) : (fromId + "->" + toId + "#" + ri);
        if (hasOwn(edgeMap, eid)) eid = eid + "_" + ri;
        var edgeObj = {
          id: eid,
          from: fromId,
          to: toId,
          label: re.label != null ? String(re.label) : (re.relation != null ? String(re.relation) : (re.type != null ? String(re.type) : "")),
          affinity: re.affinity != null ? String(re.affinity) : (re.tone != null ? String(re.tone) : (re.kind != null ? String(re.kind) : "")),
          color: resolveEdgeColor(re, api),
          bidirectional: !!(re.bidirectional || re.mutual),
          value: re.value != null ? re.value : (re.strength != null ? re.strength : null),
          max: re.max != null ? re.max : null,
          note: re.note != null ? String(re.note) : (re.summary != null ? String(re.summary) : (re.desc != null ? String(re.desc) : "")),
          hiddenNote: revealHidden && typeof re.hidden === "string" && re.hidden.trim() ? re.hidden.trim() : ""
        };
        edgeMap[eid] = edgeObj;
        visibleEdges.push(edgeObj);
      }
    }

    return {
      nodes: visibleNodes,
      nodeMap: nodeMap,
      edges: visibleEdges,
      edgeMap: edgeMap
    };
  }

  function computeLayout(nodes, layoutMode) {
    var count = nodes.length;
    var W = 360;
    var H = count <= 4 ? 236 : (count <= 8 ? 276 : (count <= 12 ? 308 : 338));
    var cx = W / 2;
    var cy = H / 2 - 4;
    var rx = 124;
    var ry = Math.min(H / 2 - 46, 118);
    var positions = Object.create(null);
    var groupSectors = [];
    var groupColors = Object.create(null);

    if (count === 0) {
      return { width: W, height: H, positions: positions, groupSectors: groupSectors, groupColors: groupColors };
    }

    if (layoutMode === "faction") {
      var groupOrder = [];
      var buckets = Object.create(null);
      for (var i = 0; i < count; i++) {
        var gName = String(nodes[i].group || "").trim();
        if (!hasOwn(buckets, gName)) {
          buckets[gName] = [];
          groupOrder.push(gName);
        }
        buckets[gName].push(nodes[i]);
      }

      for (var gi = 0; gi < groupOrder.length; gi++) {
        groupColors[groupOrder[gi]] = GROUP_PALETTE[gi % GROUP_PALETTE.length];
      }

      if (groupOrder.length >= 2) {
        var rxF = rx - 14;
        var ryF = ry - 12;
        var totalGap = Math.min(Math.PI * 0.42, groupOrder.length * 0.24);
        var availSpan = Math.PI * 2 - totalGap;
        var gapEach = totalGap / groupOrder.length;
        var totalWeight = 0;
        for (var wi = 0; wi < groupOrder.length; wi++) {
          totalWeight += Math.max(1, buckets[groupOrder[wi]].length);
        }
        var cursor = -Math.PI / 2;
        for (var si = 0; si < groupOrder.length; si++) {
          var gKey = groupOrder[si];
          var members = buckets[gKey];
          var span = (Math.max(1, members.length) / totalWeight) * availSpan;
          var startA = cursor;
          var endA = cursor + span;
          var midA = (startA + endA) / 2;
          var gColor = groupColors[gKey];

          for (var mi = 0; mi < members.length; mi++) {
            var frac = members.length === 1 ? 0.5 : mi / (members.length - 1);
            var inset = members.length === 1 ? 0 : Math.min(0.16, span * 0.14);
            var a = startA + inset + frac * Math.max(0.01, span - inset * 2);
            var radialScale = members.length >= 5 ? (mi % 2 === 0 ? 1.03 : 0.84) : 1;
            positions[members[mi].id] = {
              x: round1(cx + rxF * radialScale * Math.cos(a)),
              y: round1(cy + ryF * radialScale * Math.sin(a))
            };
          }

          if (gKey) {
            groupSectors.push({
              name: gKey,
              color: gColor,
              startA: startA,
              endA: endA,
              midA: midA,
              arcRx: rxF + 21,
              arcRy: ryF + 21,
              cx: cx,
              cy: cy
            });
          }
          cursor = endA + gapEach;
        }
        return { width: W, height: H, positions: positions, groupSectors: groupSectors, groupColors: groupColors };
      }
    }

    // Ring layout (default, or single-group fallback)
    if (count === 1) {
      positions[nodes[0].id] = { x: cx, y: cy };
    } else if (count === 2) {
      positions[nodes[0].id] = { x: cx - 90, y: cy };
      positions[nodes[1].id] = { x: cx + 90, y: cy };
    } else {
      for (var ri = 0; ri < count; ri++) {
        var angle = -Math.PI / 2 + (Math.PI * 2 * ri) / count;
        positions[nodes[ri].id] = {
          x: round1(cx + rx * Math.cos(angle)),
          y: round1(cy + ry * Math.sin(angle))
        };
      }
    }

    return { width: W, height: H, positions: positions, groupSectors: groupSectors, groupColors: groupColors };
  }

  function renderGraph(node, ctx, path, api) {
    var root = api.el("div", "rk-mod-graph rk-graph");
    if (api.isExtractingDock && api.isExtractingDock()) {
      return root;
    }

    var data = resolveGraphData(node, ctx, api);
    var titleText = node.title ? api.interp(node.title, ctx).trim() : "";

    if (titleText) {
      var head = api.el("div", "rk-graph-head");
      head.appendChild(api.el("span", "rk-graph-title", titleText));
      head.appendChild(api.el("span", "rk-graph-meta rk-num", data.nodes.length + " / " + data.edges.length));
      root.appendChild(head);
    }

    if (!data.nodes.length) {
      var emptyMsg = node.emptyText ? api.interp(node.emptyText, ctx) : api.label("empty", "No entities.");
      root.appendChild(api.el("div", "rk-empty-inline", emptyMsg));
      return root;
    }

    var layoutMode = node.layout === "faction" ? "faction" : "ring";
    var geo = computeLayout(data.nodes, layoutMode);
    var nodeR = data.nodes.length > 12 ? 16 : 17;
    var hitR = Math.max(22, nodeR + 6);
    var uid = "rkg_" + sanitizeId(ctx.panelId) + "_" + sanitizeId(path);

    // Validate current selection against final visible sets (P0-2)
    var rawSel = api.uiGet("sel", null);
    var sel = null;
    if (rawSel && typeof rawSel === "object") {
      if (rawSel.type === "node" && hasOwn(data.nodeMap, String(rawSel.id))) {
        sel = { type: "node", id: String(rawSel.id) };
      } else if (rawSel.type === "edge" && hasOwn(data.edgeMap, String(rawSel.id))) {
        sel = { type: "edge", id: String(rawSel.id) };
      }
    }

    var activeNodeIds = Object.create(null);
    var activeEdgeIds = Object.create(null);
    if (sel) {
      if (sel.type === "node") {
        activeNodeIds[sel.id] = true;
        for (var ai = 0; ai < data.edges.length; ai++) {
          var ae = data.edges[ai];
          if (ae.from === sel.id || ae.to === sel.id) {
            activeEdgeIds[ae.id] = true;
            activeNodeIds[ae.from] = true;
            activeNodeIds[ae.to] = true;
          }
        }
      } else if (sel.type === "edge") {
        var se = data.edgeMap[sel.id];
        activeEdgeIds[se.id] = true;
        activeNodeIds[se.from] = true;
        activeNodeIds[se.to] = true;
      }
    }

    var canvasWrap = api.el("div", "rk-graph-canvas");
    canvasWrap.setAttribute("data-rk-nodrag", "1");
    var svg = api.svgEl("svg", {
      "class": "rk-graph-svg",
      viewBox: "0 0 " + geo.width + " " + geo.height,
      role: "img",
      "aria-label": titleText || "Relationship graph"
    });

    svg.addEventListener("click", function () {
      if (sel) api.uiSet("sel", null);
    });

    var defs = api.svgEl("defs");
    var colorMarkers = Object.create(null);
    var markerSeq = 0;

    function ensureMarkers(colorStr) {
      if (hasOwn(colorMarkers, colorStr)) return colorMarkers[colorStr];
      var idx = markerSeq++;
      var endId = uid + "_ae_" + idx;
      var startId = uid + "_as_" + idx;

      var mEnd = api.svgEl("marker", {
        id: endId,
        viewBox: "0 0 10 10",
        refX: "8",
        refY: "5",
        markerWidth: "6",
        markerHeight: "6",
        orient: "auto"
      });
      var pEnd = api.svgEl("path", { d: "M 1 1.5 L 9 5 L 1 8.5 z", fill: colorStr });
      mEnd.appendChild(pEnd);
      defs.appendChild(mEnd);

      var mStart = api.svgEl("marker", {
        id: startId,
        viewBox: "0 0 10 10",
        refX: "2",
        refY: "5",
        markerWidth: "6",
        markerHeight: "6",
        orient: "auto"
      });
      var pStart = api.svgEl("path", { d: "M 9 1.5 L 1 5 L 9 8.5 z", fill: colorStr });
      mStart.appendChild(pStart);
      defs.appendChild(mStart);

      var pair = { endId: endId, startId: startId };
      colorMarkers[colorStr] = pair;
      return pair;
    }

    svg.appendChild(defs);

    // Subtle faction sector arcs & outer labels
    if (geo.groupSectors.length) {
      var groupLayer = api.svgEl("g", { "class": "rk-graph-groups" });
      for (var gi = 0; gi < geo.groupSectors.length; gi++) {
        var sec = geo.groupSectors[gi];
        var arcSpan = Math.max(0.18, sec.endA - sec.startA);
        var x1 = round1(sec.cx + sec.arcRx * Math.cos(sec.startA));
        var y1 = round1(sec.cy + sec.arcRy * Math.sin(sec.startA));
        var x2 = round1(sec.cx + sec.arcRx * Math.cos(sec.endA));
        var y2 = round1(sec.cy + sec.arcRy * Math.sin(sec.endA));
        var largeArc = arcSpan > Math.PI ? 1 : 0;
        var arcPath = api.svgEl("path", {
          "class": "rk-graph-group-arc",
          d: "M " + x1 + " " + y1 + " A " + sec.arcRx + " " + sec.arcRy + " 0 " + largeArc + " 1 " + x2 + " " + y2,
          stroke: sec.color,
          fill: "none"
        });
        groupLayer.appendChild(arcPath);

        var lx = clamp(round1(sec.cx + (sec.arcRx + 11) * Math.cos(sec.midA)), 44, geo.width - 44);
        var ly = clamp(round1(sec.cy + (sec.arcRy + 10) * Math.sin(sec.midA)), 13, geo.height - 8);
        var gLabel = api.svgEl("text", {
          "class": "rk-graph-group-label",
          x: lx,
          y: ly,
          "text-anchor": "middle",
          "dominant-baseline": "middle",
          fill: sec.color
        });
        gLabel.textContent = truncateVisual(sec.name, 10);
        groupLayer.appendChild(gLabel);
      }
      svg.appendChild(groupLayer);
    }

    // Group parallel edges between the same unordered node pair so curves never overlap
    var pairBuckets = Object.create(null);
    for (var pi = 0; pi < data.edges.length; pi++) {
      var pe = data.edges[pi];
      var pairKey = pe.from < pe.to ? pe.from + "\u0000" + pe.to : pe.to + "\u0000" + pe.from;
      if (!hasOwn(pairBuckets, pairKey)) pairBuckets[pairKey] = [];
      pairBuckets[pairKey].push(pe.id);
    }

    // Edges layer
    var edgeLayer = api.svgEl("g", { "class": "rk-graph-edges" });
    for (var ei = 0; ei < data.edges.length; ei++) {
      (function (edge) {
        var pFrom = geo.positions[edge.from];
        var pTo = geo.positions[edge.to];
        if (!pFrom || !pTo) return;

        var dx = pTo.x - pFrom.x;
        var dy = pTo.y - pFrom.y;
        var dist = Math.sqrt(dx * dx + dy * dy) || 1;
        var ux = dx / dist;
        var uy = dy / dist;
        var nx = -uy;
        var ny = ux;

        var trimStart = nodeR + (edge.bidirectional ? 6 : 2);
        var trimEnd = nodeR + 6;
        var sx = dist > trimStart + trimEnd + 8 ? pFrom.x + ux * trimStart : pFrom.x;
        var sy = dist > trimStart + trimEnd + 8 ? pFrom.y + uy * trimStart : pFrom.y;
        var ex = dist > trimStart + trimEnd + 8 ? pTo.x - ux * trimEnd : pTo.x;
        var ey = dist > trimStart + trimEnd + 8 ? pTo.y - uy * trimEnd : pTo.y;

        var pKey = edge.from < edge.to ? edge.from + "\u0000" + edge.to : edge.to + "\u0000" + edge.from;
        var siblings = pairBuckets[pKey] || [edge.id];
        var sibIdx = siblings.indexOf(edge.id);
        var bend;
        if (siblings.length > 1) {
          var dirSign = edge.from < edge.to ? 1 : -1;
          var offsetSlot = sibIdx - (siblings.length - 1) / 2;
          bend = offsetSlot * 24 * dirSign;
        } else {
          bend = clamp(dist * 0.13, 10, 24);
        }

        var cpx = round1((sx + ex) / 2 + nx * bend);
        var cpy = round1((sy + ey) / 2 + ny * bend);
        var pathD = "M " + round1(sx) + " " + round1(sy) + " Q " + cpx + " " + cpy + " " + round1(ex) + " " + round1(ey);
        var mx = round1(0.25 * sx + 0.5 * cpx + 0.25 * ex);
        var my = round1(0.25 * sy + 0.5 * cpy + 0.25 * ey);

        var markers = ensureMarkers(edge.color);
        var isEdgeSelected = !!(sel && sel.type === "edge" && sel.id === edge.id);
        var isEdgeActive = !sel || !!activeEdgeIds[edge.id];
        var edgeCls = "rk-graph-edge" +
          (isEdgeSelected ? " is-selected" : "") +
          (sel && isEdgeActive ? " is-highlight" : "") +
          (sel && !isEdgeActive ? " is-dim" : "");

        var eg = api.svgEl("g", {
          "class": edgeCls,
          "data-rk-nodrag": "1",
          "data-edge-id": edge.id,
          role: "button",
          tabindex: "0"
        });

        var hitPath = api.svgEl("path", {
          "class": "rk-graph-edge-hit rk-mod-graph-edge-hit",
          d: pathD,
          fill: "none",
          stroke: "transparent",
          "stroke-width": "16"
        });
        eg.appendChild(hitPath);

        var lineAttrs = {
          "class": "rk-graph-edge-line",
          d: pathD,
          fill: "none",
          stroke: edge.color,
          "marker-end": "url(#" + markers.endId + ")"
        };
        if (edge.bidirectional) {
          lineAttrs["marker-start"] = "url(#" + markers.startId + ")";
        }
        eg.appendChild(api.svgEl("path", lineAttrs));

        if (edge.label) {
          var shortLbl = truncateVisual(edge.label, 9);
          var estW = clamp(Math.round(shortLbl.length * 7.5 + 14), 28, 86);
          var pillG = api.svgEl("g", { "class": "rk-graph-edge-pill" });
          var pillRect = api.svgEl("rect", {
            x: round1(mx - estW / 2),
            y: round1(my - 8.5),
            width: estW,
            height: 17,
            rx: 8.5,
            stroke: edge.color
          });
          var pillText = api.svgEl("text", {
            x: mx,
            y: round1(my + 0.5),
            "text-anchor": "middle",
            "dominant-baseline": "middle"
          });
          pillText.textContent = shortLbl;
          pillG.appendChild(pillRect);
          pillG.appendChild(pillText);
          eg.appendChild(pillG);
        }

        function onEdgeSelect(ev) {
          ev.stopPropagation();
          var next = isEdgeSelected ? null : { type: "edge", id: edge.id };
          api.uiSet("sel", next);
        }

        eg.addEventListener("click", onEdgeSelect);
        eg.addEventListener("keydown", function (ev) {
          if (ev.key === "Enter" || ev.key === " ") {
            ev.preventDefault();
            onEdgeSelect(ev);
          }
        });
        edgeLayer.appendChild(eg);
      })(data.edges[ei]);
    }
    svg.appendChild(edgeLayer);

    // Nodes layer
    var nodeLayer = api.svgEl("g", { "class": "rk-graph-nodes" });
    for (var ni = 0; ni < data.nodes.length; ni++) {
      (function (item, idx) {
        var pos = geo.positions[item.id];
        if (!pos) return;
        var isNodeSelected = !!(sel && sel.type === "node" && sel.id === item.id);
        var isNodeActive = !sel || !!activeNodeIds[item.id];
        var ringColor = api.safeCss(item.color) ||
          (item.group && geo.groupColors[item.group]) ||
          "var(--rk-accent)";

        var nodeCls = "rk-graph-node rk-mod-graph-node" +
          (isNodeSelected ? " is-selected" : "") +
          (sel && isNodeActive && !isNodeSelected ? " is-highlight" : "") +
          (sel && !isNodeActive ? " is-dim" : "");

        var ng = api.svgEl("g", {
          "class": nodeCls,
          "data-rk-nodrag": "1",
          "data-node-id": item.id,
          role: "button",
          tabindex: "0"
        });

        // Generous transparent hit target (r >= 20)
        ng.appendChild(api.svgEl("circle", {
          "class": "rk-graph-node-hit",
          cx: pos.x,
          cy: pos.y,
          r: hitR,
          fill: "transparent"
        }));

        if (isNodeSelected) {
          ng.appendChild(api.svgEl("circle", {
            "class": "rk-graph-node-halo",
            cx: pos.x,
            cy: pos.y,
            r: nodeR + 5,
            stroke: ringColor,
            fill: "none"
          }));
        }

        ng.appendChild(api.svgEl("circle", {
          "class": "rk-graph-node-bg",
          cx: pos.x,
          cy: pos.y,
          r: nodeR,
          stroke: ringColor
        }));

        var avatarUrl = item.avatar ? api.imageSrc(item.avatar) : null;
        if (avatarUrl) {
          var clipId = uid + "_clip_" + idx;
          var cp = api.svgEl("clipPath", { id: clipId });
          cp.appendChild(api.svgEl("circle", { cx: pos.x, cy: pos.y, r: nodeR - 1.5 }));
          defs.appendChild(cp);
          var imgR = nodeR - 1.5;
          var svgImg = api.svgEl("image", {
            href: avatarUrl,
            x: round1(pos.x - imgR),
            y: round1(pos.y - imgR),
            width: round1(imgR * 2),
            height: round1(imgR * 2),
            preserveAspectRatio: "xMidYMid slice",
            "clip-path": "url(#" + clipId + ")"
          });
          ng.appendChild(svgImg);
        } else {
          var iconSize = nodeR >= 17 ? 17 : 15;
          var iconSvg = item.icon ? api.renderIcon(item.icon, { size: iconSize, color: ringColor }) : null;
          if (iconSvg) {
            iconSvg.setAttribute("x", String(round1(pos.x - iconSize / 2)));
            iconSvg.setAttribute("y", String(round1(pos.y - iconSize / 2)));
            iconSvg.setAttribute("width", String(iconSize));
            iconSvg.setAttribute("height", String(iconSize));
            iconSvg.setAttribute("pointer-events", "none");
            ng.appendChild(iconSvg);
          } else if (item.icon && item.icon.indexOf("/") < 0 && item.icon.length <= 4) {
            var emojiTxt = api.svgEl("text", {
              "class": "rk-graph-node-glyph",
              x: pos.x,
              y: round1(pos.y + 1),
              "text-anchor": "middle",
              "dominant-baseline": "middle"
            });
            emojiTxt.textContent = item.icon;
            ng.appendChild(emojiTxt);
          } else {
            var monoTxt = api.svgEl("text", {
              "class": "rk-graph-node-mono",
              x: pos.x,
              y: round1(pos.y + 0.5),
              "text-anchor": "middle",
              "dominant-baseline": "middle",
              fill: ringColor
            });
            monoTxt.textContent = nodeMonogram(item.name);
            ng.appendChild(monoTxt);
          }
        }

        var nameLbl = api.svgEl("text", {
          "class": "rk-graph-node-label",
          x: pos.x,
          y: round1(pos.y + nodeR + 12),
          "text-anchor": "middle",
          "dominant-baseline": "middle"
        });
        nameLbl.textContent = truncateVisual(item.name, 9.5);
        ng.appendChild(nameLbl);

        function onNodeSelect(ev) {
          ev.stopPropagation();
          var next = isNodeSelected ? null : { type: "node", id: item.id };
          api.uiSet("sel", next);
        }

        ng.addEventListener("click", onNodeSelect);
        ng.addEventListener("keydown", function (ev) {
          if (ev.key === "Enter" || ev.key === " ") {
            ev.preventDefault();
            onNodeSelect(ev);
          }
        });
        nodeLayer.appendChild(ng);
      })(data.nodes[ni], ni);
    }
    svg.appendChild(nodeLayer);

    canvasWrap.appendChild(svg);
    root.appendChild(canvasWrap);

    // Inline detail strip below SVG
    if (sel) {
      var bar = api.el("div", "rk-graph-bar");
      var topRow = api.el("div", "rk-graph-bar-head");

      if (sel.type === "node") {
        var sn = data.nodeMap[sel.id];
        var titleWrap = api.el("div", "rk-graph-bar-title-wrap");
        titleWrap.appendChild(api.el("span", "rk-graph-bar-title", sn.name));
        if (sn.group) {
          titleWrap.appendChild(api.el("span", "rk-graph-pill", sn.group));
        }
        if (sn.status) {
          titleWrap.appendChild(api.el("span", "rk-graph-pill muted", sn.status));
        }
        topRow.appendChild(titleWrap);

        var closeNodeBtn = api.el("button", "rk-graph-close rk-mod-graph-btn", "\u00d7");
        closeNodeBtn.type = "button";
        closeNodeBtn.setAttribute("data-rk-nodrag", "1");
        closeNodeBtn.setAttribute("aria-label", api.label("cancel", "Close"));
        closeNodeBtn.addEventListener("click", function (ev) {
          ev.stopPropagation();
          api.uiSet("sel", null);
        });
        topRow.appendChild(closeNodeBtn);
        bar.appendChild(topRow);

        if (sn.subtitle) {
          bar.appendChild(api.el("div", "rk-graph-bar-sub", sn.subtitle));
        }

        // Only offer entity actions when the node exists in canonical _entities (exact dictionary key)
        if (sn.entityKey) {
          var actions = api.el("div", "rk-graph-bar-actions");
          var detailsBtn = api.el("button", "rk-btn ghost rk-graph-act-btn rk-mod-graph-btn", api.label("details", "Details"));
          detailsBtn.type = "button";
          detailsBtn.setAttribute("data-rk-nodrag", "1");
          detailsBtn.addEventListener("click", function (ev) {
            ev.stopPropagation();
            api.openEntityCard(sn.entityKey);
          });
          actions.appendChild(detailsBtn);

          if (node.showLocate !== false) {
            var locBtn = api.el("button", "rk-btn ghost rk-graph-act-btn rk-mod-graph-btn", api.label("locate", "Locate"));
            locBtn.type = "button";
            locBtn.setAttribute("data-rk-nodrag", "1");
            locBtn.addEventListener("click", function (ev) {
              ev.stopPropagation();
              api.focusMapEntity(sn.entityKey);
            });
            actions.appendChild(locBtn);
          }
          bar.appendChild(actions);
        }
      } else if (sel.type === "edge") {
        var seObj = data.edgeMap[sel.id];
        var fromNode = data.nodeMap[seObj.from];
        var toNode = data.nodeMap[seObj.to];
        var arrow = seObj.bidirectional ? " \u2194 " : " \u2192 ";

        var edgeTitleWrap = api.el("div", "rk-graph-bar-title-wrap");
        edgeTitleWrap.appendChild(api.el("span", "rk-graph-bar-title", (fromNode ? fromNode.name : seObj.from) + arrow + (toNode ? toNode.name : seObj.to)));
        if (seObj.label) {
          var lblPill = api.el("span", "rk-graph-pill");
          lblPill.style.borderColor = seObj.color;
          lblPill.style.color = seObj.color;
          lblPill.textContent = seObj.label;
          edgeTitleWrap.appendChild(lblPill);
        }
        topRow.appendChild(edgeTitleWrap);

        var closeEdgeBtn = api.el("button", "rk-graph-close rk-mod-graph-btn", "\u00d7");
        closeEdgeBtn.type = "button";
        closeEdgeBtn.setAttribute("data-rk-nodrag", "1");
        closeEdgeBtn.setAttribute("aria-label", api.label("cancel", "Close"));
        closeEdgeBtn.addEventListener("click", function (ev) {
          ev.stopPropagation();
          api.uiSet("sel", null);
        });
        topRow.appendChild(closeEdgeBtn);
        bar.appendChild(topRow);

        var metaBits = [];
        if (seObj.affinity && seObj.affinity !== seObj.label) metaBits.push(seObj.affinity);
        if (seObj.value != null) {
          metaBits.push(seObj.max != null ? (String(seObj.value) + " / " + String(seObj.max)) : String(seObj.value));
        }
        if (metaBits.length) {
          bar.appendChild(api.el("div", "rk-graph-bar-meta rk-num", metaBits.join(" \u00b7 ")));
        }

        if (seObj.note) {
          bar.appendChild(api.el("div", "rk-graph-bar-sub", seObj.note));
        }

        if (seObj.hiddenNote) {
          var gmNote = api.el("div", "rk-graph-bar-secret");
          gmNote.appendChild(api.el("span", "rk-graph-secret-tag", api.label("secretLabel", "GM")));
          gmNote.appendChild(api.el("span", null, seObj.hiddenNote));
          bar.appendChild(gmNote);
        }
      }

      root.appendChild(bar);
    }

    return root;
  }

  function isChineseUi(api) {
    var lbl = api.label("details", "") + api.label("locate", "");
    return /[\u4e00-\u9fff]/.test(lbl);
  }

  function extractGraphDock(node, ctx, elNode, api) {
    var data = resolveGraphData(node, ctx, api);
    var title = node.title ? api.interp(node.title, ctx).trim() : "";
    var fallbackTitle = isChineseUi(api) ? "\u5173\u7cfb\u56fe\u8c31" : "Graph";
    return {
      kind: "chip",
      text: (title || fallbackTitle) + " \u00b7 " + data.nodes.length + "/" + data.edges.length
    };
  }

  function graphDiffPaths(node, ctx, api) {
    var paths = [];
    if (node.nodesBind != null) {
      var np = api.resolveStatePath(ctx, node.nodesBind);
      if (np) paths.push(np);
    } else {
      paths.push("_entities");
    }
    if (node.idsBind != null) {
      var ip = api.resolveStatePath(ctx, node.idsBind);
      if (ip) paths.push(ip);
    }
    if (node.edgesBind != null) {
      var ep = api.resolveStatePath(ctx, node.edgesBind);
      if (ep) paths.push(ep);
    } else {
      paths.push("_relations");
    }
    return paths;
  }

  if (window.rkBoardModules && typeof window.rkBoardModules.register === "function") {
    window.rkBoardModules.register({
      id: "graph",
      apiVersion: 1,
      interactiveSelectors: [
        ".rk-mod-graph-node",
        ".rk-mod-graph-edge-hit",
        ".rk-mod-graph-btn",
        ".rk-graph-node",
        ".rk-graph-edge",
        ".rk-graph-bar button"
      ],
      types: {
        graph: {
          render: renderGraph,
          extractDock: extractGraphDock,
          isWide: function () { return true; },
          diffPaths: graphDiffPaths
        }
      }
    });
  }
})();
