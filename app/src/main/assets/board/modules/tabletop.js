(function () {
  "use strict";

  var MAX_RADAR_AXES = 8;
  var MIN_RADAR_AXES = 3;

  function isHiddenRow(item) {
    if (!item || typeof item !== "object") return false;
    return item.hiddenEntity === true ||
      item.hiddenItem === true ||
      item.hiddenOnly === true ||
      item.hidden === true;
  }

  function formatNumber(n) {
    if (!isFinite(n)) return "0";
    if (Math.abs(n - Math.round(n)) < 1e-6) return String(Math.round(n));
    return String(Math.round(n * 10) / 10);
  }

  function truncateText(text, maxChars) {
    var s = String(text || "").trim();
    if (s.length <= maxChars) return s;
    return s.slice(0, maxChars - 1) + "\u2026";
  }

  function renderAvatarOrIcon(avatarSrc, iconRef, fallbackName, colorCss, api) {
    var box = api.el("span", "rk-init-avatar");
    if (colorCss) box.style.borderColor = colorCss;
    var resolvedImg = avatarSrc ? api.imageSrc(avatarSrc) : null;
    if (resolvedImg) {
      var img = api.el("img");
      img.src = resolvedImg;
      img.alt = fallbackName || "";
      box.appendChild(img);
      return box;
    }
    if (iconRef) {
      var icoSvg = api.renderIcon(iconRef, { size: 18, color: colorCss || undefined });
      if (icoSvg) {
        box.appendChild(icoSvg);
        return box;
      }
      var rawIco = String(iconRef).trim();
      if (rawIco && rawIco.indexOf(":") < 0 && rawIco.length <= 4) {
        box.appendChild(api.el("span", "rk-init-glyph", rawIco));
        return box;
      }
    }
    var initial = String(fallbackName || "?").trim().charAt(0).toUpperCase() || "?";
    box.appendChild(api.el("span", "rk-init-initial", initial));
    return box;
  }

  // ==================== 1. RADAR ====================

  function resolveRadarAxes(node, ctx, api) {
    var raw = null;
    if (node.axesBind != null) {
      raw = api.scope(ctx, node.axesBind);
    } else if (node.bind != null) {
      raw = api.scope(ctx, node.bind);
    }
    if (raw == null && node.axes != null) {
      raw = node.axes;
    }

    var hasExplicitMax = (node.maxBind != null && api.scope(ctx, node.maxBind) != null) || (node.max != null && node.max !== "");
    var defaultMax = hasExplicitMax
      ? api.num(node.maxBind != null ? api.scope(ctx, node.maxBind) : node.max, 100)
      : 0;
    if (hasExplicitMax && defaultMax <= 0) defaultMax = 100;

    var revealHidden = api.isRevealHidden();
    var cap = Math.max(MIN_RADAR_AXES, Math.min(MAX_RADAR_AXES, Math.floor(api.num(node.maxAxes, MAX_RADAR_AXES))));
    var staged = [];

    if (Array.isArray(raw)) {
      for (var i = 0; i < raw.length && staged.length < cap; i++) {
        var entry = raw[i];
        if (!entry || typeof entry !== "object") continue;
        if (!revealHidden && isHiddenRow(entry)) continue;
        var rawLabel = entry.label != null ? entry.label : (entry.name != null ? entry.name : entry.key);
        var labelText = rawLabel != null ? api.interp(String(rawLabel), ctx).trim() : "";
        if (!labelText) continue;
        var rawVal = entry.value != null ? entry.value : entry.val;
        var val = api.num(typeof rawVal === "string" ? api.interp(rawVal, ctx) : rawVal, 0);
        var entryMax = entry.max != null ? api.num(entry.max, 0) : 0;
        staged.push({ label: labelText, value: val, max: entryMax > 0 ? entryMax : 0 });
      }
    } else if (raw && typeof raw === "object") {
      var keys = Object.keys(raw);
      for (var k = 0; k < keys.length && staged.length < cap; k++) {
        var key = keys[k];
        if (!key || key.charAt(0) === "_") continue;
        if (!revealHidden && (key === "hidden" || key === "hiddenOnly" || key === "secret")) continue;
        var v = raw[key];
        if (v == null || typeof v === "boolean") continue;
        if (typeof v === "object" && !Array.isArray(v)) {
          if (!revealHidden && isHiddenRow(v)) continue;
          var objLabel = v.label != null ? String(v.label).trim() : key;
          var objVal = api.num(v.value != null ? v.value : v.val, 0);
          var objMax = v.max != null ? api.num(v.max, 0) : 0;
          staged.push({ label: objLabel || key, value: objVal, max: objMax > 0 ? objMax : 0 });
        } else {
          var numVal = api.num(v, NaN);
          if (!isFinite(numVal)) continue;
          staged.push({ label: key, value: numVal, max: 0 });
        }
      }
    }

    if (!hasExplicitMax) {
      var highest = 0;
      for (var h = 0; h < staged.length; h++) {
        if (staged[h].value > highest) highest = staged[h].value;
      }
      defaultMax = (highest > 0 && highest <= 20) ? 20 : 100;
    }

    var out = [];
    for (var o = 0; o < staged.length; o++) {
      var axMax = staged[o].max > 0 ? staged[o].max : defaultMax;
      out.push({
        label: staged[o].label,
        value: staged[o].value,
        max: axMax,
        ratio: Math.max(0, Math.min(1, staged[o].value / axMax))
      });
    }
    return out;
  }

  function polygonPoints(cx, cy, n, radiusForIndex) {
    var pts = [];
    for (var i = 0; i < n; i++) {
      var angle = -Math.PI / 2 + (2 * Math.PI * i) / n;
      var r = radiusForIndex(i);
      var x = cx + Math.cos(angle) * r;
      var y = cy + Math.sin(angle) * r;
      pts.push(x.toFixed(1) + "," + y.toFixed(1));
    }
    return pts.join(" ");
  }

  function renderRadar(node, ctx, path, api) {
    var wrap = api.el("div", "rk-mod-tabletop rk-radar");
    var titleRaw = node.title != null ? node.title : node.label;
    var titleText = titleRaw != null ? api.interp(String(titleRaw), ctx).trim() : "";
    if (titleText) {
      wrap.appendChild(api.el("div", "rk-radar-title", titleText));
    }

    var axes = resolveRadarAxes(node, ctx, api);
    if (axes.length === 0) {
      wrap.appendChild(api.el("div", "rk-radar-empty", api.label("empty", "No data")));
      return wrap;
    }

    var accent = api.safeCss(node.color ? api.interp(String(node.color), ctx) : "") || "var(--rk-accent)";
    var showMax = !!node.showMax;

    // Fallback compact strip if fewer than 3 axes (polygon needs >= 3 vertices)
    if (axes.length < MIN_RADAR_AXES) {
      var mini = api.el("div", "rk-radar-fallback");
      for (var m = 0; m < axes.length; m++) {
        var row = api.el("div", "rk-radar-fallback-item");
        row.appendChild(api.el("span", "rk-radar-fallback-k", axes[m].label));
        var valStr = showMax ? (formatNumber(axes[m].value) + "/" + formatNumber(axes[m].max)) : formatNumber(axes[m].value);
        row.appendChild(api.el("span", "rk-radar-fallback-v rk-num", valStr));
        mini.appendChild(row);
      }
      wrap.appendChild(mini);
      return wrap;
    }

    var n = axes.length;
    var cx = 140;
    var cy = 115;
    var radius = 60;
    var svg = api.svgEl("svg", {
      "class": "rk-radar-svg",
      viewBox: "0 0 280 230",
      preserveAspectRatio: "xMidYMid meet",
      role: "img",
      "aria-label": titleText || "Stat radar"
    });

    // 4 concentric polygon guides
    var gridGroup = api.svgEl("g", { "class": "rk-radar-grids" });
    var levels = [0.25, 0.5, 0.75, 1.0];
    for (var l = 0; l < levels.length; l++) {
      var lvlRadius = radius * levels[l];
      gridGroup.appendChild(api.svgEl("polygon", {
        "class": l === levels.length - 1 ? "rk-radar-grid rk-radar-grid-outer" : "rk-radar-grid",
        points: polygonPoints(cx, cy, n, function () { return lvlRadius; })
      }));
    }
    svg.appendChild(gridGroup);

    // Axis spokes
    var spokesGroup = api.svgEl("g", { "class": "rk-radar-spokes" });
    for (var s = 0; s < n; s++) {
      var sAngle = -Math.PI / 2 + (2 * Math.PI * s) / n;
      spokesGroup.appendChild(api.svgEl("line", {
        "class": "rk-radar-spoke",
        x1: cx,
        y1: cy,
        x2: (cx + Math.cos(sAngle) * radius).toFixed(1),
        y2: (cy + Math.sin(sAngle) * radius).toFixed(1)
      }));
    }
    svg.appendChild(spokesGroup);

    // Data polygon
    var dataPoly = api.svgEl("polygon", {
      "class": "rk-radar-area",
      points: polygonPoints(cx, cy, n, function (idx) { return Math.max(2, axes[idx].ratio * radius); }),
      fill: accent,
      "fill-opacity": "0.24",
      stroke: accent,
      "stroke-width": "2",
      "stroke-linejoin": "round"
    });
    svg.appendChild(dataPoly);

    // Vertex dots & carefully padded outer labels
    var dotsGroup = api.svgEl("g", { "class": "rk-radar-dots" });
    var labelsGroup = api.svgEl("g", { "class": "rk-radar-labels" });

    for (var i = 0; i < n; i++) {
      var ax = axes[i];
      var angle = -Math.PI / 2 + (2 * Math.PI * i) / n;
      var cosA = Math.cos(angle);
      var sinA = Math.sin(angle);
      var pr = Math.max(2, ax.ratio * radius);
      var vx = cx + cosA * pr;
      var vy = cy + sinA * pr;

      dotsGroup.appendChild(api.svgEl("circle", {
        "class": "rk-radar-dot",
        cx: vx.toFixed(1),
        cy: vy.toFixed(1),
        r: "3.2",
        fill: accent
      }));

      var sx = cx + cosA * radius;
      var sy = cy + sinA * radius;
      var anchor = "middle";
      var lx = cx;
      var ly = cy;

      if (Math.abs(cosA) < 0.22) {
        anchor = "middle";
        lx = cx;
        ly = sinA < 0 ? (cy - radius - 26) : (cy + radius + 20);
      } else if (cosA > 0) {
        anchor = "start";
        lx = sx + 8;
        ly = sy + (sinA * 6) - 2;
      } else {
        anchor = "end";
        lx = sx - 8;
        ly = sy + (sinA * 6) - 2;
      }

      lx = Math.max(6, Math.min(274, lx));
      ly = Math.max(18, Math.min(208, ly));

      var txtEl = api.svgEl("text", {
        "class": "rk-radar-label",
        x: lx.toFixed(1),
        y: ly.toFixed(1),
        "text-anchor": anchor
      });
      var nameSpan = api.svgEl("tspan", { x: lx.toFixed(1), dy: "0" });
      nameSpan.textContent = truncateText(ax.label, 9);
      txtEl.appendChild(nameSpan);

      var valSpan = api.svgEl("tspan", {
        "class": "rk-radar-val",
        x: lx.toFixed(1),
        dy: "12"
      });
      valSpan.textContent = showMax ? (formatNumber(ax.value) + "/" + formatNumber(ax.max)) : formatNumber(ax.value);
      txtEl.appendChild(valSpan);
      labelsGroup.appendChild(txtEl);
    }

    svg.appendChild(dotsGroup);
    svg.appendChild(labelsGroup);
    wrap.appendChild(svg);
    return wrap;
  }

  function extractRadarDock(node, ctx, domEl, api) {
    var axes = resolveRadarAxes(node, ctx, api);
    var accent = api.safeCss(node.color ? api.interp(String(node.color), ctx) : "") || "var(--rk-accent)";
    if (axes.length > 0) {
      var ranked = axes.slice().sort(function (a, b) {
        if (b.ratio !== a.ratio) return b.ratio - a.ratio;
        return b.value - a.value;
      });
      var topParts = [];
      for (var i = 0; i < ranked.length && i < 2; i++) {
        topParts.push(truncateText(ranked[i].label, 8) + " " + formatNumber(ranked[i].value));
      }
      return {
        kind: "chip",
        text: topParts.join(" \u00b7 "),
        color: accent
      };
    }
    var fallbackTitle = node.title != null ? node.title : node.label;
    var text = fallbackTitle != null ? api.interp(String(fallbackTitle), ctx).trim() : "";
    return text ? { kind: "chip", text: text, color: accent } : null;
  }

  function radarDiffPaths(node) {
    var paths = [];
    if (node.axesBind) paths.push(node.axesBind);
    if (node.bind) paths.push(node.bind);
    if (node.maxBind) paths.push(node.maxBind);
    return paths;
  }

  // ==================== 2. INITIATIVE ====================

  function resolveInitiativeState(node, ctx, api) {
    var rawList = null;
    if (node.entriesBind != null) {
      rawList = api.scope(ctx, node.entriesBind);
    } else if (node.bind != null) {
      rawList = api.scope(ctx, node.bind);
    }
    if (!Array.isArray(rawList) && Array.isArray(node.entries)) {
      rawList = node.entries;
    }
    var arr = Array.isArray(rawList) ? rawList : [];
    var revealHidden = api.isRevealHidden();
    var visible = [];

    for (var i = 0; i < arr.length; i++) {
      var raw = arr[i];
      if (!raw || typeof raw !== "object") continue;
      var hidden = isHiddenRow(raw);
      if (!revealHidden && hidden) continue;

      var entityId = raw.entityId != null ? String(raw.entityId).trim() : "";
      var ent = entityId ? api.getEntity(entityId) : null;
      if (!entityId && raw.id != null && String(raw.id).trim() !== "") {
        var matchedEnt = api.getEntity(String(raw.id).trim());
        if (matchedEnt) {
          entityId = String(raw.id).trim();
          ent = matchedEnt;
        }
      }
      var name = raw.name != null ? String(raw.name).trim()
        : (ent && ent.name != null ? String(ent.name).trim()
        : (raw.id != null ? String(raw.id).trim() : ("#" + (i + 1))));
      var scoreRaw = raw.score != null ? raw.score
        : (raw.init != null ? raw.init : raw.initiative);
      var status = raw.status != null ? String(raw.status).trim()
        : (ent && ent.status != null ? String(ent.status).trim() : "");
      var hpText = "";
      if (raw.hp != null && raw.maxHp != null) {
        hpText = formatNumber(api.num(raw.hp, 0)) + "/" + formatNumber(api.num(raw.maxHp, 0));
      } else if (raw.hp != null) {
        hpText = "HP " + formatNumber(api.num(raw.hp, 0));
      }

      visible.push({
        rawIdx: i,
        id: raw.id != null ? String(raw.id) : null,
        name: name || ("#" + (i + 1)),
        score: scoreRaw != null && String(scoreRaw).trim() !== "" ? String(scoreRaw) : "",
        entityId: entityId,
        icon: raw.icon != null ? String(raw.icon) : (ent && ent.icon != null ? String(ent.icon) : ""),
        avatar: raw.avatar || raw.image || (ent && (ent.avatar || ent.image)) || "",
        color: api.safeCss(raw.color || (ent && ent.color) || "") || "",
        status: status,
        hpText: hpText,
        hidden: hidden
      });
    }

    var activeRaw = node.activeBind != null ? api.scope(ctx, node.activeBind) : node.active;
    var activeVisIdx = -1;
    if (visible.length > 0) {
      if (typeof activeRaw === "string" && activeRaw.trim() !== "") {
        var wantedId = activeRaw.trim();
        for (var j = 0; j < visible.length; j++) {
          if ((visible[j].id != null && visible[j].id === wantedId) || String(visible[j].rawIdx) === wantedId) {
            activeVisIdx = j;
            break;
          }
        }
      } else if (activeRaw != null && activeRaw !== "") {
        var wantedNum = Math.floor(api.num(activeRaw, 0));
        for (var m = 0; m < visible.length; m++) {
          if (visible[m].rawIdx === wantedNum) {
            activeVisIdx = m;
            break;
          }
        }
      } else {
        activeVisIdx = 0;
      }
    }

    var roundRaw = node.roundBind != null ? api.scope(ctx, node.roundBind) : node.round;
    var roundText = (roundRaw != null && String(roundRaw).trim() !== "") ? String(roundRaw).trim() : "";

    return {
      entries: visible,
      activeVisIdx: activeVisIdx,
      activeEntry: activeVisIdx >= 0 ? visible[activeVisIdx] : null,
      roundText: roundText
    };
  }

  function renderInitiative(node, ctx, path, api) {
    var wrap = api.el("div", "rk-mod-tabletop rk-init");
    var data = resolveInitiativeState(node, ctx, api);

    var titleRaw = node.title != null ? node.title : node.label;
    var titleText = titleRaw != null ? api.interp(String(titleRaw), ctx).trim() : "";
    var canAdvance = !!(node.entriesBind && node.activeBind &&
      data.entries.length > 0 &&
      node.interactive !== false &&
      api.getMode() !== "background" &&
      api.getMode() !== "dock");

    if (titleText || data.roundText || canAdvance) {
      var head = api.el("div", "rk-init-head");
      var headLeft = api.el("div", "rk-init-head-left");
      if (titleText) {
        headLeft.appendChild(api.el("span", "rk-init-title", titleText));
      }
      if (data.roundText) {
        var roundBadge = api.el("span", "rk-init-round rk-num", api.label("round", "Round") + " " + data.roundText);
        headLeft.appendChild(roundBadge);
      }
      head.appendChild(headLeft);

      if (canAdvance) {
        var nextBtn = api.el("button", "rk-init-next rk-mod-tt-next", api.label("nextTurn", "Next") + " \u2192");
        nextBtn.type = "button";
        nextBtn.setAttribute("data-rk-nodrag", "1");
        nextBtn.addEventListener("click", function (ev) {
          ev.stopPropagation();
          var resolvedEntries = api.resolveStatePath(ctx, node.entriesBind) || node.entriesBind;
          var resolvedActive = api.resolveStatePath(ctx, node.activeBind) || node.activeBind;
          var resolvedRound = node.roundBind ? (api.resolveStatePath(ctx, node.roundBind) || node.roundBind) : null;
          api.advanceTurn({
            entriesPath: resolvedEntries,
            activePath: resolvedActive,
            roundPath: resolvedRound,
            delta: 1
          });
        });
        head.appendChild(nextBtn);
      }
      wrap.appendChild(head);
    }

    if (data.entries.length === 0) {
      var emptyMsg = node.emptyText != null ? api.interp(String(node.emptyText), ctx).trim() : "";
      wrap.appendChild(api.el("div", "rk-init-empty", emptyMsg || api.label("empty", "No actors")));
      return wrap;
    }

    var strip = api.el("div", "rk-init-strip");
    for (var i = 0; i < data.entries.length; i++) {
      (function (item, isActive) {
        var clickable = !!item.entityId;
        var cls = "rk-init-card rk-mod-tt-entry" +
          (isActive ? " active" : "") +
          (clickable ? " clickable" : "") +
          (item.hidden ? " gm-hidden" : "");
        var card = api.el(clickable ? "button" : "div", cls);
        if (clickable) {
          card.type = "button";
          card.setAttribute("data-rk-nodrag", "1");
          card.addEventListener("click", function (ev) {
            ev.stopPropagation();
            api.openEntityCard(item.entityId);
          });
        }
        if (isActive && item.color) {
          card.style.borderColor = item.color;
        }

        var top = api.el("div", "rk-init-card-top");
        if (item.score) {
          top.appendChild(api.el("span", "rk-init-score rk-num", item.score));
        } else {
          top.appendChild(api.el("span", "rk-init-score rk-num", "#" + (item.rawIdx + 1)));
        }
        if (isActive) {
          top.appendChild(api.el("span", "rk-init-active-dot"));
        }
        card.appendChild(top);

        card.appendChild(renderAvatarOrIcon(item.avatar, item.icon, item.name, item.color || (isActive ? "var(--rk-accent)" : ""), api));
        card.appendChild(api.el("div", "rk-init-name rk-ellipsis", item.name));

        var subText = item.hpText && item.status ? (item.hpText + " \u00b7 " + item.status)
          : (item.hpText || item.status);
        if (subText) {
          card.appendChild(api.el("div", "rk-init-sub rk-ellipsis rk-num", subText));
        }

        strip.appendChild(card);
      })(data.entries[i], i === data.activeVisIdx);
    }

    wrap.appendChild(strip);
    return wrap;
  }

  function extractInitiativeDock(node, ctx, domEl, api) {
    var data = resolveInitiativeState(node, ctx, api);
    if (!data.activeEntry) {
      if (data.roundText) {
        return { kind: "chip", text: api.label("round", "Round") + " " + data.roundText };
      }
      return null;
    }
    var parts = [];
    if (data.roundText) parts.push(api.label("round", "Round") + " " + data.roundText);
    parts.push(truncateText(data.activeEntry.name, 14));
    return {
      kind: "chip",
      text: parts.join(" \u00b7 "),
      color: data.activeEntry.color || "var(--rk-accent)"
    };
  }

  function initiativeDiffPaths(node) {
    var paths = [];
    if (node.entriesBind) paths.push(node.entriesBind);
    if (node.activeBind) paths.push(node.activeBind);
    if (node.roundBind) paths.push(node.roundBind);
    return paths;
  }

  // ==================== 3. DICE LOG ====================

  function classifyDiceTone(labelText, explicitTone) {
    if (explicitTone === "ok" || explicitTone === "warn" || explicitTone === "danger" || explicitTone === "neutral") {
      return explicitTone;
    }
    var s = String(labelText || "").trim().toLowerCase();
    if (!s) return "neutral";
    var dangerKeys = ["\u5927\u5931\u8d25", "\u60e8\u8d25", "\u81f4\u547d\u5931\u8d25", "\u5931\u8d25", "fumble", "botch", "fail", "miss"];
    for (var d = 0; d < dangerKeys.length; d++) {
      if (s.indexOf(dangerKeys[d]) >= 0) return "danger";
    }
    var warnKeys = ["\u56f0\u96be", "\u6781\u96be", "\u90e8\u5206", "\u52c9\u5f3a", "\u5e73\u5c40", "\u9669\u80dc", "\u6df7\u5408", "\u4ee3\u4ef7", "partial", "mixed", "tie", "draw", "graze", "complication", "warn"];
    for (var w = 0; w < warnKeys.length; w++) {
      if (s.indexOf(warnKeys[w]) >= 0) return "warn";
    }
    var okKeys = ["\u5927\u6210\u529f", "\u6210\u529f", "critical", "crit", "success", "pass", "hit"];
    for (var o = 0; o < okKeys.length; o++) {
      if (s.indexOf(okKeys[o]) >= 0) return "ok";
    }
    return "neutral";
  }

  function toneColorVar(tone) {
    if (tone === "ok") return "var(--rk-ok)";
    if (tone === "warn") return "var(--rk-warn)";
    if (tone === "danger") return "var(--rk-danger)";
    return "var(--rk-accent)";
  }

  function normalizeDiceEntry(raw) {
    if (!raw || typeof raw !== "object") return null;
    var name = raw.name != null ? String(raw.name).trim()
      : (raw.tag != null ? String(raw.tag).trim() : (raw.roll != null ? String(raw.roll).trim() : ""));
    var roll = raw.roll != null ? String(raw.roll).trim()
      : (raw.expr != null ? String(raw.expr).trim() : "");
    var value = raw.value != null ? raw.value : raw.result;
    var faces = Array.isArray(raw.faces) ? raw.faces : [];
    var labelText = raw.label != null ? String(raw.label).trim()
      : (raw.outcome != null ? String(raw.outcome).trim() : "");
    var key = raw.entryId != null ? String(raw.entryId)
      : (raw.id != null ? String(raw.id) : (name + "|" + roll + "|" + String(value) + "|" + String(raw.turn || "")));
    return {
      key: key,
      name: name || roll || "Dice",
      roll: roll,
      value: value,
      faces: faces,
      label: labelText,
      tone: classifyDiceTone(labelText, raw.tone),
      turn: raw.turn
    };
  }

  function resolveDiceEntries(node, ctx, api) {
    var source = node.source != null ? String(node.source).trim().toLowerCase() : "conversation";
    var convRaw = api.getDiceRolls();
    var convList = [];
    if (Array.isArray(convRaw)) {
      for (var c = 0; c < convRaw.length; c++) {
        var ce = normalizeDiceEntry(convRaw[c]);
        if (ce) convList.push(ce);
      }
    }

    var stateRaw = null;
    if (node.entriesBind != null) {
      stateRaw = api.scope(ctx, node.entriesBind);
    } else if (node.bind != null) {
      stateRaw = api.scope(ctx, node.bind);
    }
    if (!Array.isArray(stateRaw) && Array.isArray(node.entries)) {
      stateRaw = node.entries;
    }

    var revealHidden = api.isRevealHidden();
    var stateList = [];
    if (Array.isArray(stateRaw)) {
      for (var s = 0; s < stateRaw.length; s++) {
        if (!revealHidden && isHiddenRow(stateRaw[s])) continue;
        var se = normalizeDiceEntry(stateRaw[s]);
        if (se) stateList.push(se);
      }
    }

    var combined;
    if (source === "state") {
      combined = stateList;
    } else if (source === "both") {
      var seen = Object.create(null);
      combined = [];
      for (var i = 0; i < convList.length; i++) {
        if (!seen[convList[i].key]) {
          seen[convList[i].key] = true;
          combined.push(convList[i]);
        }
      }
      for (var j = 0; j < stateList.length; j++) {
        if (!seen[stateList[j].key]) {
          seen[stateList[j].key] = true;
          combined.push(stateList[j]);
        }
      }
    } else {
      combined = convList.length > 0 ? convList : stateList;
    }

    var limit = Math.max(1, Math.min(32, Math.floor(api.num(node.limit, 8))));
    return combined.slice(0, limit);
  }

  function renderDiceLog(node, ctx, path, api) {
    var wrap = api.el("div", "rk-mod-tabletop rk-dice");
    var titleRaw = node.title != null ? node.title : node.label;
    var titleText = titleRaw != null ? api.interp(String(titleRaw), ctx).trim() : "";
    if (titleText) {
      wrap.appendChild(api.el("div", "rk-dice-title", titleText));
    }

    var entries = resolveDiceEntries(node, ctx, api);
    if (entries.length === 0) {
      wrap.appendChild(api.el("div", "rk-dice-empty", api.label("noDice", "No dice rolls yet")));
      return wrap;
    }

    var list = api.el("div", "rk-dice-list");
    for (var i = 0; i < entries.length; i++) {
      var item = entries[i];
      var row = api.el("div", "rk-dice-row");

      var main = api.el("div", "rk-dice-main");
      if (item.turn != null && String(item.turn).trim() !== "") {
        main.appendChild(api.el("span", "rk-dice-turn rk-num", "T" + String(item.turn).trim()));
      }
      main.appendChild(api.el("span", "rk-dice-name rk-ellipsis", item.name));
      if (item.roll && item.roll !== item.name) {
        main.appendChild(api.el("span", "rk-dice-expr rk-num", item.roll));
      }
      row.appendChild(main);

      var res = api.el("div", "rk-dice-res");
      if (item.value != null && String(item.value).trim() !== "") {
        res.appendChild(api.el("span", "rk-dice-val rk-num", String(item.value)));
      }
      if (item.faces.length > 1) {
        res.appendChild(api.el("span", "rk-dice-faces rk-num", "[" + item.faces.join(",") + "]"));
      }
      if (item.label) {
        res.appendChild(api.el("span", "rk-dice-badge tone-" + item.tone, item.label));
      }
      row.appendChild(res);
      list.appendChild(row);
    }

    wrap.appendChild(list);
    return wrap;
  }

  function extractDiceLogDock(node, ctx, domEl, api) {
    var entries = resolveDiceEntries(node, ctx, api);
    if (entries.length === 0) return null;
    var latest = entries[0];
    var valPart = latest.value != null && String(latest.value).trim() !== "" ? (" = " + latest.value) : "";
    return {
      kind: "chip",
      text: truncateText(latest.name, 10) + valPart,
      color: toneColorVar(latest.tone)
    };
  }

  function diceLogDiffPaths(node) {
    var paths = [];
    if (node.entriesBind) paths.push(node.entriesBind);
    if (node.bind) paths.push(node.bind);
    return paths;
  }

  if (window.rkBoardModules && typeof window.rkBoardModules.register === "function") {
    window.rkBoardModules.register({
      id: "tabletop",
      apiVersion: 1,
      interactiveSelectors: [".rk-mod-tt-next", ".rk-mod-tt-entry", ".rk-init-card", ".rk-init-next", ".rk-dice-row"],
      types: {
        radar: {
          render: renderRadar,
          extractDock: extractRadarDock,
          diffPaths: radarDiffPaths
        },
        initiative: {
          isWide: function () { return true; },
          render: renderInitiative,
          extractDock: extractInitiativeDock,
          diffPaths: initiativeDiffPaths
        },
        dice_log: {
          render: renderDiceLog,
          extractDock: extractDiceLogDock,
          diffPaths: diceLogDiffPaths
        }
      }
    });
  }
})();
