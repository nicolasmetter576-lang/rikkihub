/*
 * Board extension module B: clock (upgraded interactive segmented progress clock).
 * Pure ES5, zero DOM HTML parsing, zero external URLs, 100% compatible with dock.countdown_watch (P1-2)
 * and atomic list-item writes via patchItem (P0-3).
 */
(function () {
  "use strict";

  if (!window.rkBoardModules || typeof window.rkBoardModules.register !== "function") return;

  var VALID_SEGMENTS = [4, 6, 8, 12];

  function parseValidSegments(raw, ctx, api) {
    if (raw == null) return null;
    var val = typeof raw === "string" ? api.interp(raw, ctx).trim() : raw;
    if (val === "") return null;
    var n = Math.round(api.num(val, NaN));
    return VALID_SEGMENTS.indexOf(n) >= 0 ? n : null;
  }

  function resolveClockState(n, ctx, api) {
    var segments = parseValidSegments(n.segments, ctx, api);
    if (segments == null) segments = parseValidSegments(n.defaultSegments, ctx, api);
    if (segments == null) segments = 6;

    var rawMax = n.maxBind != null
      ? api.scope(ctx, n.maxBind)
      : (n.max != null ? (typeof n.max === "string" ? api.interp(n.max, ctx) : n.max) : segments);
    var max = api.num(rawMax, segments);
    if (max <= 0) max = segments;

    var v = Math.max(0, Math.min(max, api.num(api.valueOf(n, ctx), 0)));
    var filledSegs = Math.max(0, Math.min(segments, Math.round((v / max) * segments)));

    var explicitColor = n.color != null ? api.safeCss(api.interp(n.color, ctx)) : null;
    var fillColor;
    if (explicitColor) {
      fillColor = explicitColor;
    } else if (n.thresholds && typeof n.thresholds === "object") {
      fillColor = api.thresholdColor(v, max, n.thresholds, "var(--rk-ok)");
    } else {
      var ratio = max > 0 ? v / max : 0;
      if (ratio >= 0.8) fillColor = "var(--rk-danger)";
      else if (ratio >= 0.5) fillColor = "var(--rk-warn)";
      else fillColor = "var(--rk-accent)";
    }

    var labelText = n.label != null ? api.interp(n.label, ctx).trim() : "";

    return {
      segments: segments,
      max: max,
      v: v,
      filledSegs: filledSegs,
      fillColor: fillColor,
      label: labelText
    };
  }

  function commitClockValue(n, ctx, api, nextVal, max, curVal) {
    var bindStr = n.bind != null ? String(n.bind).trim() : "";
    if (!bindStr) return;
    var clamped = Math.max(0, Math.min(max, Math.round(nextVal)));
    if (clamped === curVal) return;

    // P0-3 atomic writes for list rows with stable id (never fall back to whole-array overwrite)
    if (ctx && ctx.arrayBind && bindStr.indexOf("item.") === 0) {
      if (ctx.item && ctx.item.id != null && String(ctx.item.id).trim() !== "") {
        var fieldName = bindStr.slice(5);
        if (fieldName && fieldName.indexOf(".") < 0) {
          api.patchItem(ctx.arrayBind, String(ctx.item.id), fieldName, clamped);
        }
      }
      return;
    }

    var resolvedPath = api.resolveStatePath(ctx, bindStr);
    if (resolvedPath) {
      api.setStatePath(resolvedPath, clamped);
    }
  }

  function buildClockSvg(st, size, interactive, onWedgeClick, api) {
    var svg = api.svgEl("svg", {
      viewBox: "0 0 36 36",
      width: size,
      height: size,
      "class": "rk-clock-svg"
    });
    var cx = 18;
    var cy = 18;
    var r = 15;
    var i;

    for (i = 0; i < st.segments; i++) {
      (function (idx) {
        var a0 = (idx / st.segments) * Math.PI * 2 - Math.PI / 2;
        var a1 = ((idx + 1) / st.segments) * Math.PI * 2 - Math.PI / 2;
        var x0 = cx + r * Math.cos(a0);
        var y0 = cy + r * Math.sin(a0);
        var x1 = cx + r * Math.cos(a1);
        var y1 = cy + r * Math.sin(a1);
        var large = (a1 - a0) > Math.PI ? 1 : 0;
        var d = "M" + cx + " " + cy +
          " L" + x0.toFixed(2) + " " + y0.toFixed(2) +
          " A" + r + " " + r + " 0 " + large + " 1 " + x1.toFixed(2) + " " + y1.toFixed(2) + " Z";
        var filled = idx < st.filledSegs;
        var wedge = api.svgEl("path", {
          d: d,
          fill: filled ? st.fillColor : "var(--rk-surface-highest)",
          stroke: "var(--rk-border)",
          "stroke-width": 1.1,
          "class": (interactive ? "rk-clock-wedge interactive" : "rk-clock-seg") + (filled ? " filled" : "")
        });
        if (interactive && typeof onWedgeClick === "function") {
          wedge.setAttribute("data-rk-nodrag", "1");
          wedge.setAttribute("role", "button");
          wedge.setAttribute("tabindex", "0");
          wedge.setAttribute("aria-label", (idx + 1) + "/" + st.segments);
          wedge.addEventListener("click", function (ev) {
            ev.stopPropagation();
            onWedgeClick(idx);
          });
          wedge.addEventListener("keydown", function (ev) {
            if (ev.key === "Enter" || ev.key === " ") {
              ev.preventDefault();
              ev.stopPropagation();
              onWedgeClick(idx);
            }
          });
        }
        svg.appendChild(wedge);
      })(i);
    }

    return svg;
  }

  function renderClock(n, ctx, path, api) {
    var st = resolveClockState(n, ctx, api);
    var bindStr = n.bind != null ? String(n.bind).trim() : "";
    var mode = api.getMode();
    var interactive = n.interactive === true &&
      bindStr !== "" &&
      mode !== "dock" &&
      mode !== "background" &&
      !api.isExtractingDock();
    var showControls = interactive && n.showControls === true && !n.compact;
    var defaultSize = n.compact ? 24 : (interactive ? 48 : 40);
    var size = Math.max(18, Math.min(88, api.num(n.size, defaultSize)));

    var wrapTag = showControls ? "div" : "span";
    var wrap = api.el(
      wrapTag,
      "rk-clock rk-mod-clock rk-dock-node" +
        (n.compact ? " compact" : "") +
        (interactive ? " interactive" : "") +
        (showControls ? " with-controls" : "")
    );

    var svg = buildClockSvg(
      st,
      size,
      interactive,
      function (idx) {
        // P1-2 proportional scaling when max != segments; tap current top filled wedge to step back
        var targetVal = (idx + 1 === st.filledSegs)
          ? Math.round((idx / st.segments) * st.max)
          : Math.round(((idx + 1) / st.segments) * st.max);
        commitClockValue(n, ctx, api, targetVal, st.max, st.v);
      },
      api
    );
    wrap.appendChild(svg);

    if (showControls) {
      var ctrl = api.el("div", "rk-clock-controls");
      var decBtn = api.el("button", "rk-clock-step", "−");
      decBtn.type = "button";
      decBtn.setAttribute("data-rk-nodrag", "1");
      decBtn.setAttribute("aria-label", "-1");
      if (st.v <= 0) decBtn.disabled = true;
      decBtn.addEventListener("click", function (ev) {
        ev.stopPropagation();
        commitClockValue(n, ctx, api, st.v - 1, st.max, st.v);
      });

      var valSpan = api.el("span", "rk-clock-val rk-num", st.v + "/" + st.max);

      var incBtn = api.el("button", "rk-clock-step", "+");
      incBtn.type = "button";
      incBtn.setAttribute("data-rk-nodrag", "1");
      incBtn.setAttribute("aria-label", "+1");
      if (st.v >= st.max) incBtn.disabled = true;
      incBtn.addEventListener("click", function (ev) {
        ev.stopPropagation();
        commitClockValue(n, ctx, api, st.v + 1, st.max, st.v);
      });

      ctrl.appendChild(decBtn);
      ctrl.appendChild(valSpan);
      ctrl.appendChild(incBtn);
      wrap.appendChild(ctrl);
    }

    if (st.label && !n.compact) {
      wrap.appendChild(api.el("span", "rk-clock-label", st.label));
    }

    return wrap;
  }

  function extractClockDock(n, ctx, elNode, api) {
    var st = resolveClockState(n, ctx, api);
    var mini = api.el("span", "rk-clock rk-clock-dock rk-dock-node");
    mini.appendChild(buildClockSvg(st, 18, false, null, api));
    if (st.label) {
      mini.appendChild(api.el("span", "rk-clock-dock-label rk-ellipsis", st.label));
    }
    mini.appendChild(api.el("span", "rk-clock-dock-val rk-num", st.v + "/" + st.max));
    return { kind: "custom", element: mini };
  }

  function clockDiffPaths(n) {
    var out = [];
    if (n.bind != null && String(n.bind).trim()) out.push(String(n.bind).trim());
    if (n.maxBind != null && String(n.maxBind).trim()) out.push(String(n.maxBind).trim());
    return out;
  }

  window.rkBoardModules.register({
    id: "clock",
    apiVersion: 1,
    interactiveSelectors: [".rk-clock-wedge", ".rk-clock-step"],
    dockContentSelectors: [".rk-clock"],
    types: {
      clock: {
        allowOverrideBuiltin: true,
        render: renderClock,
        extractDock: extractClockDock,
        diffPaths: clockDiffPaths
      }
    }
  });
})();
