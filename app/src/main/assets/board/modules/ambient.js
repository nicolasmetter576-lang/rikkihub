(function () {
  "use strict";

  var PARTICLE_EFFECTS = {
    rain: 32,
    snow: 28,
    embers: 24,
    dust: 26
  };
  var CSS_EFFECTS = {
    scanline: true,
    vignette: true
  };
  var MAX_PARTICLES = 32;
  var FRAME_INTERVAL_MS = 42; // <= 24 fps
  var MAX_DPR = 1.5;

  var globalPaused = false;
  var activeStage = null;
  var activeControllers = [];
  var sharedListenersAttached = false;
  var sharedMotionMql = null;

  function isParticleEffect(effect) {
    return Object.prototype.hasOwnProperty.call(PARTICLE_EFFECTS, effect);
  }

  function isSupportedEffect(effect) {
    return isParticleEffect(effect) || Object.prototype.hasOwnProperty.call(CSS_EFFECTS, effect);
  }

  function clamp(v, lo, hi) {
    var n = Number(v);
    if (!isFinite(n)) return lo;
    return n < lo ? lo : (n > hi ? hi : n);
  }

  function isDocumentHidden() {
    return typeof document !== "undefined" && !!document.hidden;
  }

  function hasBodyClass(cls) {
    return typeof document !== "undefined" &&
      document.body &&
      document.body.classList &&
      document.body.classList.contains(cls);
  }

  function isReducedMotion() {
    try {
      if (typeof window !== "undefined" && typeof window.matchMedia === "function") {
        var mql = window.matchMedia("(prefers-reduced-motion: reduce)");
        return !!(mql && mql.matches);
      }
    } catch (e) { /* fallback */ }
    return false;
  }

  function isDarkTheme() {
    try {
      if (typeof window.getComputedStyle === "function" && document.documentElement) {
        var v = window.getComputedStyle(document.documentElement).getPropertyValue("--rk-is-dark").trim();
        if (v === "0") return false;
        if (v === "1") return true;
      }
    } catch (e) { /* fallback */ }
    return true;
  }

  function resolveCanvasColor(safeColor, effect) {
    var dark = isDarkTheme();
    if (safeColor) {
      var varMatch = /^var\(\s*(--[\w-]+)\s*(?:,\s*([^)]+))?\)$/.exec(safeColor);
      if (varMatch) {
        try {
          if (typeof window.getComputedStyle === "function" && document.documentElement) {
            var resolved = window.getComputedStyle(document.documentElement).getPropertyValue(varMatch[1]).trim();
            if (resolved) return resolved;
          }
        } catch (e) { /* fallback */ }
        if (varMatch[2]) return varMatch[2].trim();
      } else {
        return safeColor;
      }
    }
    if (effect === "rain") return dark ? "#93c5fd" : "#4a6fa5";
    if (effect === "snow") return dark ? "#e8f1ff" : "#94a3b8";
    if (effect === "embers") return dark ? "#fb923c" : "#ea580c";
    return dark ? "#cbd5e1" : "#64748b";
  }

  // ---------- shared document/window listeners (single listener across all controllers) ----------

  function onSharedVisibility() {
    for (var i = 0; i < activeControllers.length; i++) {
      activeControllers[i].sync();
    }
  }

  function onSharedResize() {
    for (var i = 0; i < activeControllers.length; i++) {
      if (activeControllers[i].resize) activeControllers[i].resize();
    }
  }

  function onSharedReducedMotion() {
    for (var i = 0; i < activeControllers.length; i++) {
      activeControllers[i].sync();
    }
  }

  function attachSharedListeners() {
    if (sharedListenersAttached) return;
    sharedListenersAttached = true;
    if (typeof document !== "undefined" && typeof document.addEventListener === "function") {
      document.addEventListener("visibilitychange", onSharedVisibility, false);
    }
    if (typeof window !== "undefined" && typeof window.addEventListener === "function") {
      window.addEventListener("resize", onSharedResize, false);
    }
    try {
      if (typeof window !== "undefined" && typeof window.matchMedia === "function") {
        sharedMotionMql = window.matchMedia("(prefers-reduced-motion: reduce)");
        if (sharedMotionMql) {
          if (typeof sharedMotionMql.addEventListener === "function") {
            sharedMotionMql.addEventListener("change", onSharedReducedMotion);
          } else if (typeof sharedMotionMql.addListener === "function") {
            sharedMotionMql.addListener(onSharedReducedMotion);
          }
        }
      }
    } catch (e) {
      sharedMotionMql = null;
    }
  }

  function detachSharedListeners() {
    if (!sharedListenersAttached) return;
    sharedListenersAttached = false;
    if (typeof document !== "undefined" && typeof document.removeEventListener === "function") {
      document.removeEventListener("visibilitychange", onSharedVisibility, false);
    }
    if (typeof window !== "undefined" && typeof window.removeEventListener === "function") {
      window.removeEventListener("resize", onSharedResize, false);
    }
    if (sharedMotionMql) {
      try {
        if (typeof sharedMotionMql.removeEventListener === "function") {
          sharedMotionMql.removeEventListener("change", onSharedReducedMotion);
        } else if (typeof sharedMotionMql.removeListener === "function") {
          sharedMotionMql.removeListener(onSharedReducedMotion);
        }
      } catch (e) { /* isolate */ }
      sharedMotionMql = null;
    }
  }

  function registerController(ctrl) {
    if (activeControllers.indexOf(ctrl) < 0) {
      activeControllers.push(ctrl);
      if (activeControllers.length === 1) attachSharedListeners();
    }
  }

  function unregisterController(ctrl) {
    var idx = activeControllers.indexOf(ctrl);
    if (idx >= 0) {
      activeControllers.splice(idx, 1);
      if (activeControllers.length === 0) detachSharedListeners();
    }
  }

  // ---------- particle factories ----------

  function makeParticle(effect, w, h, scatterY) {
    var x = Math.random() * w;
    var y = scatterY ? Math.random() * h : (effect === "embers" ? (h + Math.random() * 16) : (-Math.random() * 20));
    if (effect === "rain") {
      return {
        x: x,
        y: y,
        len: 10 + Math.random() * 14,
        vy: 260 + Math.random() * 180,
        vx: -46 - Math.random() * 24,
        alpha: 0.18 + Math.random() * 0.24,
        width: 1 + Math.random() * 0.45
      };
    }
    if (effect === "snow") {
      return {
        x: x,
        y: y,
        r: 1.2 + Math.random() * 1.8,
        vy: 20 + Math.random() * 28,
        phase: Math.random() * Math.PI * 2,
        swayFreq: 0.7 + Math.random() * 1.1,
        swayAmp: 10 + Math.random() * 16,
        alpha: 0.26 + Math.random() * 0.34
      };
    }
    if (effect === "embers") {
      return {
        x: x,
        y: y,
        r: 1.1 + Math.random() * 1.5,
        vy: -(22 + Math.random() * 38),
        phase: Math.random() * Math.PI * 2,
        swayFreq: 1.1 + Math.random() * 1.4,
        swayAmp: 10 + Math.random() * 14,
        alpha: 0.34 + Math.random() * 0.44
      };
    }
    // dust
    return {
      x: x,
      y: Math.random() * h,
      r: 1.0 + Math.random() * 1.4,
      vx: (Math.random() - 0.5) * 14,
      vy: (Math.random() - 0.5) * 10,
      phase: Math.random() * Math.PI * 2,
      twinkle: 0.6 + Math.random() * 0.9,
      alpha: 0.14 + Math.random() * 0.24
    };
  }

  // ---------- effect controller ----------

  function mountEffect(layerEl, observeEl, cfg, opts) {
    var effect = cfg.effect;
    var rawIntensity = clamp(cfg.intensity != null ? cfg.intensity : 0.55, 0, 1);
    var scaledIntensity = rawIntensity <= 0 ? 0 : clamp(rawIntensity, 0.15, 1.0);
    var safeColor = cfg.color ? opts.safeCss(String(cfg.color)) : null;

    layerEl.style.setProperty("--rk-ambient-intensity", String(scaledIntensity));
    if (safeColor) {
      layerEl.style.setProperty("--rk-ambient-color", safeColor);
    }

    var state = {
      disposed: false,
      paused: !!opts.paused,
      ambientEnabled: opts.ambientEnabled !== false,
      intersecting: true
    };

    function isPausedNow() {
      return !!(state.paused || globalPaused || (opts.isPaused && opts.isPaused()) || hasBodyClass("paused"));
    }

    function isAmbientAllowedNow() {
      if (!state.ambientEnabled) return false;
      if (opts.isAmbientEnabled && !opts.isAmbientEnabled()) return false;
      if (hasBodyClass("ambient-off")) return false;
      return true;
    }

    function updateHostClasses() {
      if (!layerEl || !layerEl.classList) return;
      layerEl.classList.toggle("rk-ambient-paused", isPausedNow());
      layerEl.classList.toggle("rk-ambient-disabled", !state.ambientEnabled || (opts.isAmbientEnabled && !opts.isAmbientEnabled()));
      layerEl.classList.toggle("rk-ambient-reduced", isReducedMotion());
    }

    // Pure CSS effects (scanline, vignette): zero canvas, zero rAF
    if (!isParticleEffect(effect)) {
      var cssCtrl = {
        sync: function () {
          if (state.disposed) return;
          updateHostClasses();
        },
        setPaused: function (p) {
          state.paused = !!p;
          if (!state.disposed) updateHostClasses();
        },
        dispose: function () {
          if (state.disposed) return;
          state.disposed = true;
          unregisterController(cssCtrl);
        }
      };
      updateHostClasses();
      registerController(cssCtrl);
      return cssCtrl;
    }

    // Particle canvas effects (rain, snow, embers, dust)
    var canvas = opts.el("canvas", "rk-ambient-canvas");
    canvas.setAttribute("aria-hidden", "true");
    layerEl.appendChild(canvas);

    var ctx2d = null;
    try {
      ctx2d = typeof canvas.getContext === "function" ? canvas.getContext("2d") : null;
    } catch (e) {
      ctx2d = null;
    }

    var cssW = 320;
    var cssH = opts.isStage ? 560 : 96;
    var dpr = Math.min(Number(window.devicePixelRatio) || 1, MAX_DPR);
    var maxForEffect = PARTICLE_EFFECTS[effect] || 24;
    var targetCount = scaledIntensity <= 0 ? 0 : Math.max(4, Math.min(MAX_PARTICLES, Math.round(maxForEffect * scaledIntensity)));
    var particles = [];
    var rafId = null;
    var lastFrameTs = 0;
    var elapsed = 0;
    var io = null;
    var ro = null;
    var sizeTarget = observeEl || layerEl;

    function measureAndResize() {
      if (state.disposed) return;
      var w = opts.isStage
        ? (window.innerWidth || layerEl.clientWidth || 360)
        : (sizeTarget.clientWidth || layerEl.clientWidth || 320);
      var h = opts.isStage
        ? (window.innerHeight || layerEl.clientHeight || 640)
        : (sizeTarget.clientHeight || layerEl.clientHeight || 96);
      if (w < 1) w = 320;
      if (h < 1) h = opts.isStage ? 560 : 96;
      cssW = w;
      cssH = h;
      dpr = Math.min(Number(window.devicePixelRatio) || 1, MAX_DPR);
      canvas.width = Math.max(1, Math.round(cssW * dpr));
      canvas.height = Math.max(1, Math.round(cssH * dpr));
      if (particles.length !== targetCount && targetCount > 0) {
        particles = [];
        for (var i = 0; i < targetCount; i++) {
          particles.push(makeParticle(effect, cssW, cssH, true));
        }
      }
    }

    function clearCanvas() {
      if (!ctx2d) return;
      try {
        ctx2d.setTransform(1, 0, 0, 1, 0, 0);
        ctx2d.clearRect(0, 0, canvas.width, canvas.height);
      } catch (e) { /* isolate */ }
    }

    function canRun() {
      return !state.disposed &&
        !isPausedNow() &&
        isAmbientAllowedNow() &&
        !isDocumentHidden() &&
        !isReducedMotion() &&
        state.intersecting &&
        targetCount > 0 &&
        typeof window.requestAnimationFrame === "function";
    }

    function stopLoop() {
      if (rafId !== null) {
        if (typeof window.cancelAnimationFrame === "function") {
          window.cancelAnimationFrame(rafId);
        }
        rafId = null;
      }
      if (!isAmbientAllowedNow()) {
        clearCanvas();
      }
    }

    function stepAndDraw(dt) {
      if (!ctx2d || particles.length === 0) return;
      elapsed += dt;
      var color = resolveCanvasColor(safeColor, effect);
      var alphaScale = 0.45 + 0.55 * scaledIntensity;

      ctx2d.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx2d.clearRect(0, 0, cssW, cssH);

      if (effect === "rain") {
        ctx2d.strokeStyle = color;
        ctx2d.lineCap = "round";
        for (var r = 0; r < particles.length; r++) {
          var p = particles[r];
          p.x += p.vx * dt;
          p.y += p.vy * dt;
          if (p.y - p.len > cssH || p.x < -20) {
            p.x = Math.random() * (cssW + 40);
            p.y = -p.len - Math.random() * 24;
          }
          ctx2d.globalAlpha = Math.min(0.7, p.alpha * alphaScale);
          ctx2d.lineWidth = p.width;
          ctx2d.beginPath();
          ctx2d.moveTo(p.x, p.y);
          ctx2d.lineTo(p.x - p.len * 0.18, p.y + p.len);
          ctx2d.stroke();
        }
      } else if (effect === "snow") {
        ctx2d.fillStyle = color;
        for (var s = 0; s < particles.length; s++) {
          var sp = particles[s];
          sp.y += sp.vy * dt;
          sp.x += Math.sin(elapsed * sp.swayFreq + sp.phase) * sp.swayAmp * dt;
          if (sp.y - sp.r > cssH) {
            sp.y = -sp.r - Math.random() * 14;
            sp.x = Math.random() * cssW;
          } else if (sp.x < -8) {
            sp.x = cssW + 6;
          } else if (sp.x > cssW + 8) {
            sp.x = -6;
          }
          ctx2d.globalAlpha = Math.min(0.8, sp.alpha * alphaScale);
          ctx2d.beginPath();
          ctx2d.arc(sp.x, sp.y, sp.r, 0, Math.PI * 2);
          ctx2d.fill();
        }
      } else if (effect === "embers") {
        ctx2d.fillStyle = color;
        for (var eIdx = 0; eIdx < particles.length; eIdx++) {
          var ep = particles[eIdx];
          ep.y += ep.vy * dt;
          ep.x += Math.sin(elapsed * ep.swayFreq + ep.phase) * ep.swayAmp * dt;
          if (ep.y < -8) {
            ep.y = cssH + Math.random() * 16;
            ep.x = Math.random() * cssW;
          }
          var heightRatio = Math.max(0, Math.min(1, ep.y / cssH));
          var fade = Math.sin(heightRatio * Math.PI);
          ctx2d.globalAlpha = Math.min(0.85, ep.alpha * alphaScale * (0.25 + 0.75 * fade));
          ctx2d.beginPath();
          ctx2d.arc(ep.x, ep.y, ep.r, 0, Math.PI * 2);
          ctx2d.fill();
        }
      } else {
        // dust
        ctx2d.fillStyle = color;
        for (var dIdx = 0; dIdx < particles.length; dIdx++) {
          var dp = particles[dIdx];
          dp.x += dp.vx * dt;
          dp.y += dp.vy * dt;
          if (dp.x < -6) dp.x = cssW + 6;
          else if (dp.x > cssW + 6) dp.x = -6;
          if (dp.y < -6) dp.y = cssH + 6;
          else if (dp.y > cssH + 6) dp.y = -6;
          var pulse = 0.55 + 0.45 * Math.sin(elapsed * dp.twinkle + dp.phase);
          ctx2d.globalAlpha = Math.min(0.65, dp.alpha * alphaScale * pulse);
          ctx2d.beginPath();
          ctx2d.arc(dp.x, dp.y, dp.r, 0, Math.PI * 2);
          ctx2d.fill();
        }
      }
      ctx2d.globalAlpha = 1;
    }

    function tick(ts) {
      rafId = null;
      if (!canRun()) return;
      if (lastFrameTs && (ts - lastFrameTs) < FRAME_INTERVAL_MS) {
        rafId = window.requestAnimationFrame(tick);
        return;
      }
      var dt = lastFrameTs ? Math.min(0.1, (ts - lastFrameTs) / 1000) : (FRAME_INTERVAL_MS / 1000);
      lastFrameTs = ts;
      stepAndDraw(dt);
      if (canRun()) {
        rafId = window.requestAnimationFrame(tick);
      }
    }

    function syncRunState() {
      if (state.disposed) return;
      updateHostClasses();
      if (canRun()) {
        if (rafId === null) {
          lastFrameTs = 0;
          rafId = window.requestAnimationFrame(tick);
        }
      } else {
        stopLoop();
      }
    }

    if (!opts.isStage && typeof window.IntersectionObserver === "function") {
      try {
        io = new window.IntersectionObserver(function (entries) {
          if (!entries || !entries.length) return;
          state.intersecting = !!entries[entries.length - 1].isIntersecting;
          syncRunState();
        }, { threshold: 0.01 });
        io.observe(sizeTarget);
      } catch (e) {
        io = null;
      }
    }

    if (!opts.isStage && typeof window.ResizeObserver === "function") {
      try {
        ro = new window.ResizeObserver(function () {
          measureAndResize();
        });
        ro.observe(sizeTarget);
      } catch (e) {
        ro = null;
      }
    }

    var ctrl = {
      sync: syncRunState,
      resize: measureAndResize,
      setPaused: function (p) {
        state.paused = !!p;
        syncRunState();
      },
      dispose: function () {
        if (state.disposed) return;
        state.disposed = true;
        stopLoop();
        unregisterController(ctrl);
        if (io) {
          try { io.disconnect(); } catch (e) { /* isolate */ }
          io = null;
        }
        if (ro) {
          try { ro.disconnect(); } catch (e) { /* isolate */ }
          ro = null;
        }
        clearCanvas();
        particles = [];
      }
    };

    registerController(ctrl);
    measureAndResize();
    syncRunState();
    return ctrl;
  }

  function parseAmbientConfig(raw) {
    if (raw == null) return null;
    if (typeof raw === "string") {
      var ef = raw.trim().toLowerCase();
      if (!ef || ef === "none" || !isSupportedEffect(ef)) return null;
      return { effect: ef, intensity: 0.55, color: null };
    }
    if (typeof raw === "object") {
      var effectName = raw.effect != null ? String(raw.effect).trim().toLowerCase() : "";
      if (!effectName || effectName === "none" || !isSupportedEffect(effectName)) return null;
      return {
        effect: effectName,
        intensity: raw.intensity != null ? raw.intensity : 0.55,
        color: raw.color != null ? String(raw.color).trim() : null
      };
    }
    return null;
  }

  function removeStaleStageNodes(stageContainer) {
    if (!stageContainer || typeof stageContainer.querySelectorAll !== "function") return;
    var stale = stageContainer.querySelectorAll(".rk-mod-ambient-stage, .rk-ambient-stage");
    for (var i = 0; i < stale.length; i++) {
      if (stale[i].parentNode) stale[i].parentNode.removeChild(stale[i]);
    }
  }

  function disposeActiveStage() {
    if (!activeStage) return;
    var prev = activeStage;
    activeStage = null;
    try { prev.ctrl.dispose(); } catch (e) { /* isolate */ }
    if (prev.host && prev.host.parentNode) {
      prev.host.parentNode.removeChild(prev.host);
    }
  }

  // ==================== INLINE COMPONENT ====================

  function renderInlineAmbient(node, ctx, path, api) {
    // Ruling P1-5: skip ALL allocation during dock extraction or dock mode
    if (api.isExtractingDock() || api.getMode() === "dock") return null;

    var effectRaw = node.effect != null ? api.interp(String(node.effect), ctx).trim().toLowerCase() : "";
    var validEffect = !!effectRaw && effectRaw !== "none" && isSupportedEffect(effectRaw);
    var hasChildren = Array.isArray(node.children) && node.children.length > 0;

    if (!validEffect && !hasChildren) return null;

    var colorRaw = node.color != null ? api.interp(String(node.color), ctx).trim() : null;
    var intensityRaw = node.intensity != null ? api.num(node.intensity, 0.55) : 0.55;

    if (hasChildren) {
      var box = api.el("div", "rk-mod-ambient-box");
      var content = api.el("div", "rk-mod-ambient-content");
      for (var i = 0; i < node.children.length; i++) {
        var rendered = api.renderNode(node.children[i], ctx, "c." + i);
        if (rendered) content.appendChild(rendered);
      }
      box.appendChild(content);

      if (validEffect) {
        var layer = api.el("div", "rk-mod-ambient rk-ambient rk-mod-ambient-layer rk-ambient-" + effectRaw);
        layer.setAttribute("aria-hidden", "true");
        layer.setAttribute("data-rk-ambient-effect", effectRaw);
        box.appendChild(layer);

        var wrapCtrl = mountEffect(layer, box, {
          effect: effectRaw,
          intensity: intensityRaw,
          color: colorRaw
        }, {
          isStage: false,
          paused: !!(api.isPaused() || globalPaused),
          isPaused: api.isPaused,
          ambientEnabled: api.isAmbientEnabled(),
          isAmbientEnabled: api.isAmbientEnabled,
          safeCss: api.safeCss,
          el: api.el
        });
        box._rkAmbientCtrl = wrapCtrl;
      }
      return box;
    }

    var cls = "rk-mod-ambient-box rk-mod-ambient rk-ambient rk-ambient-inline rk-ambient-" + effectRaw +
      (node.overlay ? " rk-ambient-overlay" : "");
    var host = api.el("div", cls);
    host.setAttribute("aria-hidden", "true");
    host.setAttribute("data-rk-ambient-effect", effectRaw);

    if (node.height != null && !node.overlay) {
      var h = Math.max(36, Math.min(480, Math.round(api.num(node.height, 96))));
      host.style.height = h + "px";
    }

    var ctrl = mountEffect(host, host, {
      effect: effectRaw,
      intensity: intensityRaw,
      color: colorRaw
    }, {
      isStage: !!node.overlay,
      paused: !!(api.isPaused() || globalPaused),
      isPaused: api.isPaused,
      ambientEnabled: api.isAmbientEnabled(),
      isAmbientEnabled: api.isAmbientEnabled,
      safeCss: api.safeCss,
      el: api.el
    });

    host._rkAmbientCtrl = ctrl;
    return host;
  }

  function handleNodePause(isPaused, domNode) {
    if (domNode && domNode._rkAmbientCtrl) {
      domNode._rkAmbientCtrl.setPaused(!!isPaused);
    }
  }

  function handleNodeUnmount(domNode) {
    if (domNode && domNode._rkAmbientCtrl) {
      try { domNode._rkAmbientCtrl.dispose(); } catch (e) { /* isolate */ }
      domNode._rkAmbientCtrl = null;
    }
  }

  // ==================== STAGE HOOK & GLOBAL PAUSE ====================

  function handleStageRender(stageInfo, stageContainer, stageApi) {
    disposeActiveStage();
    removeStaleStageNodes(stageContainer);

    if (!stageInfo || !stageContainer || stageInfo.mode === "dock" || stageInfo.mode === "background") {
      return null;
    }

    var theme = stageInfo.theme || {};
    var cfg = parseAmbientConfig(theme.ambient);
    if (!cfg) {
      return null;
    }

    var host = stageApi.el("div", "rk-mod-ambient-stage rk-ambient-stage rk-mod-ambient rk-ambient rk-ambient-" + cfg.effect);
    host.setAttribute("aria-hidden", "true");
    host.setAttribute("data-rk-ambient-effect", cfg.effect);
    stageContainer.appendChild(host);

    var ctrl = mountEffect(host, host, cfg, {
      isStage: true,
      paused: !!(stageInfo.paused || globalPaused || (stageApi.isPaused && stageApi.isPaused())),
      isPaused: stageApi.isPaused,
      ambientEnabled: stageInfo.ambientEnabled !== false,
      safeCss: stageApi.safeCss,
      el: stageApi.el
    });

    var entry = { ctrl: ctrl, host: host };
    activeStage = entry;

    var disposed = false;
    return function dispose() {
      if (disposed) return;
      disposed = true;
      try { ctrl.dispose(); } catch (e) { /* isolate */ }
      if (host.parentNode) host.parentNode.removeChild(host);
      if (activeStage === entry) activeStage = null;
    };
  }

  function handleGlobalPause(isPaused) {
    globalPaused = !!isPaused;
    for (var i = 0; i < activeControllers.length; i++) {
      activeControllers[i].setPaused(globalPaused);
    }
  }

  if (window.rkBoardModules && typeof window.rkBoardModules.register === "function") {
    window.rkBoardModules.register({
      id: "ambient",
      apiVersion: 1,
      onGlobalPause: handleGlobalPause,
      onStageRender: handleStageRender,
      types: {
        ambient: {
          render: renderInlineAmbient,
          onPause: handleNodePause,
          onUnmount: handleNodeUnmount
        }
      }
    });
  }
})();
