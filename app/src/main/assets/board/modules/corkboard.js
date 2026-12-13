(function () {
  "use strict";

  var MAX_NOTES = 24;
  var MAX_LINKS = 40;
  var DRAG_THRESHOLD_PX = 5;
  var MIN_POS = 6;
  var MAX_POS = 94;

  var TONE_COLORS = {
    red: "var(--rk-danger)",
    blue: "var(--rk-accent)",
    yellow: "var(--rk-warn)"
  };

  function clamp(val, min, max) {
    if (val < min) return min;
    if (val > max) return max;
    return val;
  }

  function round1(val) {
    return Math.round(val * 10) / 10;
  }

  function isHiddenItem(item) {
    if (!item || typeof item !== "object") return false;
    return item.hiddenOnly === true ||
      item.hidden === true ||
      item.hiddenEntity === true ||
      item.hiddenItem === true;
  }

  function truncate(text, maxChars) {
    var s = String(text || "").trim();
    if (s.length <= maxChars) return s;
    return s.slice(0, maxChars - 1) + "\u2026";
  }

  function posStorageKey(path, noteId) {
    return "cb:" + String(path || "0") + ":" + String(noteId);
  }

  function computeGridPos(idx, total) {
    var cols = total <= 1 ? 1 : (total <= 2 ? 2 : (total <= 12 ? 3 : 4));
    var rows = Math.max(1, Math.ceil(total / cols));
    var row = Math.floor(idx / cols);
    var col = idx % cols;
    var itemsInRow = row === rows - 1 ? (total - row * cols) : cols;

    var baseX;
    if (itemsInRow <= 1) {
      baseX = 50;
    } else {
      var marginX = itemsInRow >= 4 ? 14 : (itemsInRow === 3 ? 18 : 26);
      var spanX = 100 - marginX * 2;
      baseX = marginX + (spanX * col) / (itemsInRow - 1);
    }

    var staggerX = 0;
    if (rows > 1 && itemsInRow >= 2) {
      staggerX = (row % 2 === 1 ? 3.5 : -3.5);
    }

    var baseY;
    if (rows <= 1) {
      baseY = 50;
    } else {
      var marginY = rows >= 4 ? 13 : 18;
      var spanY = 100 - marginY * 2;
      baseY = marginY + (spanY * row) / (rows - 1);
    }

    var staggerY = (col % 2 === 1 && rows >= 2) ? 2.5 : -1.5;

    return {
      x: round1(clamp(baseX + staggerX, 12, 88)),
      y: round1(clamp(baseY + staggerY, 12, 88))
    };
  }

  function resolveLinkColor(link, ctx, api) {
    if (link.color != null) {
      var custom = api.safeCss(api.interp(String(link.color), ctx));
      if (custom) return custom;
    }
    var tone = link.tone != null ? String(link.tone).trim().toLowerCase() : "red";
    return TONE_COLORS[tone] || TONE_COLORS.red;
  }

  function resolveCorkboardData(node, ctx, path, api) {
    var rawNotes = null;
    if (node.notesBind != null) {
      rawNotes = api.scope(ctx, node.notesBind);
    } else if (node.bind != null) {
      rawNotes = api.scope(ctx, node.bind);
    }
    if (!Array.isArray(rawNotes) && Array.isArray(node.notes)) {
      rawNotes = node.notes;
    }
    var noteArr = Array.isArray(rawNotes) ? rawNotes : [];
    var revealHidden = api.isRevealHidden();

    var filteredRaw = [];
    for (var i = 0; i < noteArr.length && filteredRaw.length < MAX_NOTES; i++) {
      var rn = noteArr[i];
      if (!rn || typeof rn !== "object") continue;
      if (!revealHidden && isHiddenItem(rn)) continue;
      filteredRaw.push({ raw: rn, origIdx: i });
    }

    var notes = [];
    var noteById = Object.create(null);
    var total = filteredRaw.length;
    var hasLocalOverrides = false;

    for (var nIdx = 0; nIdx < total; nIdx++) {
      var item = filteredRaw[nIdx].raw;
      var origIdx = filteredRaw[nIdx].origIdx;
      var baseId = item.id != null && String(item.id).trim() !== ""
        ? String(item.id).trim()
        : ("note-" + origIdx);
      var noteId = baseId;
      var suffix = 1;
      while (noteById[noteId]) {
        noteId = baseId + "-" + (++suffix);
      }

      var entityId = item.entityId != null && String(item.entityId).trim() !== ""
        ? String(item.entityId).trim()
        : "";
      var ent = entityId ? api.getEntity(entityId) : null;
      if (!entityId && item.id != null && String(item.id).trim() !== "") {
        var candidateEnt = api.getEntity(String(item.id).trim());
        if (candidateEnt) {
          entityId = String(item.id).trim();
          ent = candidateEnt;
        }
      }

      var titleRaw = item.title != null ? item.title : (item.label != null ? item.label : (ent && ent.name != null ? ent.name : noteId));
      var title = api.interp(String(titleRaw || noteId), ctx).trim() || noteId;

      var textRaw = item.text != null ? item.text
        : (item.summary != null ? item.summary
        : (item.desc != null ? item.desc
        : (ent && ent.summary != null ? ent.summary : "")));
      var text = textRaw != null ? api.interp(String(textRaw), ctx).trim() : "";

      var kind = item.kind != null ? api.interp(String(item.kind), ctx).trim()
        : (ent && ent.kind != null ? String(ent.kind).trim() : "");

      var color = item.color != null ? (api.safeCss(api.interp(String(item.color), ctx)) || "") : "";
      var rawImage = item.image != null ? api.interp(String(item.image), ctx).trim()
        : (ent && (ent.image || ent.avatar) ? String(ent.image || ent.avatar).trim() : "");

      var gridPos = computeGridPos(nIdx, total);
      var baseX = (item.x != null && isFinite(Number(item.x))) ? round1(clamp(Number(item.x), MIN_POS, MAX_POS)) : gridPos.x;
      var baseY = (item.y != null && isFinite(Number(item.y))) ? round1(clamp(Number(item.y), MIN_POS, MAX_POS)) : gridPos.y;

      var x = baseX;
      var y = baseY;
      var saved = api.localGet(posStorageKey(path, noteId), null);
      if (saved && typeof saved === "object" && isFinite(Number(saved.x)) && isFinite(Number(saved.y))) {
        x = round1(clamp(Number(saved.x), MIN_POS, MAX_POS));
        y = round1(clamp(Number(saved.y), MIN_POS, MAX_POS));
        hasLocalOverrides = true;
      }

      var noteObj = {
        id: noteId,
        title: title,
        text: text,
        kind: kind,
        color: color,
        rawImage: rawImage,
        entityId: entityId,
        x: x,
        y: y,
        baseX: baseX,
        baseY: baseY,
        hidden: isHiddenItem(item)
      };
      notes.push(noteObj);
      noteById[noteId] = noteObj;
    }

    var rawLinks = null;
    if (node.linksBind != null) {
      rawLinks = api.scope(ctx, node.linksBind);
    }
    if (!Array.isArray(rawLinks) && Array.isArray(node.links)) {
      rawLinks = node.links;
    }
    var linkArr = Array.isArray(rawLinks) ? rawLinks : [];
    var links = [];

    for (var l = 0; l < linkArr.length && links.length < MAX_LINKS; l++) {
      var rl = linkArr[l];
      if (!rl || typeof rl !== "object") continue;
      if (!revealHidden && isHiddenItem(rl)) continue;
      var fromId = rl.from != null ? String(rl.from).trim() : "";
      var toId = rl.to != null ? String(rl.to).trim() : "";
      if (!fromId || !toId || fromId === toId) continue;
      if (!noteById[fromId] || !noteById[toId]) continue;

      var toneRaw = rl.tone != null ? String(rl.tone).trim().toLowerCase() : "red";
      var tone = (toneRaw === "red" || toneRaw === "blue" || toneRaw === "yellow") ? toneRaw : "red";
      var label = rl.label != null ? api.interp(String(rl.label), ctx).trim() : "";
      var noteText = rl.note != null ? api.interp(String(rl.note), ctx).trim()
        : (rl.reason != null ? api.interp(String(rl.reason), ctx).trim() : "");

      links.push({
        id: rl.id != null && String(rl.id).trim() !== "" ? String(rl.id).trim() : ("link-" + l),
        from: fromId,
        to: toId,
        tone: tone,
        color: resolveLinkColor(rl, ctx, api),
        label: label,
        note: noteText
      });
    }

    return {
      notes: notes,
      noteById: noteById,
      links: links,
      hasLocalOverrides: hasLocalOverrides
    };
  }

  function catenaryGeometry(a, b) {
    var dx = b.x - a.x;
    var dy = b.y - a.y;
    var dist = Math.sqrt(dx * dx + dy * dy);
    var droop = clamp(dist * 0.16, 3.5, 14);
    var cx = (a.x + b.x) / 2;
    var cy = clamp((a.y + b.y) / 2 + droop, 2, 98);
    // Exact quadratic Bezier midpoint at t = 0.5
    var mx = 0.25 * a.x + 0.5 * cx + 0.25 * b.x;
    var my = 0.25 * a.y + 0.5 * cy + 0.25 * b.y;
    var d = "M " + a.x.toFixed(2) + " " + a.y.toFixed(2) +
      " Q " + cx.toFixed(2) + " " + cy.toFixed(2) +
      " " + b.x.toFixed(2) + " " + b.y.toFixed(2);
    return { d: d, mx: mx, my: my };
  }

  function stageHeightForCount(count) {
    if (count <= 3) return 220;
    if (count <= 6) return 280;
    if (count <= 9) return 340;
    if (count <= 12) return 400;
    return 450;
  }

  function isChineseUi(api) {
    var lbl = api.label("details", "") + api.label("resetLayout", "");
    return /[\u4e00-\u9fff]/.test(lbl);
  }

  function renderDetailPanel(sel, data, ctx, api) {
    if (!sel || typeof sel !== "object") return null;

    if (sel.type === "note") {
      var note = data.noteById[sel.id];
      if (!note) return null;

      var panel = api.el("div", "rk-mod-cb-detail rk-cb-bar");
      var top = api.el("div", "rk-mod-cb-detail-head");
      var left = api.el("div", "rk-mod-cb-detail-title-wrap");
      var pinDot = api.el("span", "rk-mod-cb-detail-dot");
      if (note.color) pinDot.style.background = note.color;
      left.appendChild(pinDot);
      left.appendChild(api.el("span", "rk-mod-cb-detail-title", note.title));
      if (note.kind) {
        left.appendChild(api.el("span", "rk-mod-cb-detail-tag", note.kind));
      }
      top.appendChild(left);

      var closeBtn = api.el("button", "rk-mod-cb-detail-close", "\u00d7");
      closeBtn.type = "button";
      closeBtn.setAttribute("data-rk-nodrag", "1");
      closeBtn.setAttribute("aria-label", "Close");
      closeBtn.addEventListener("click", function (ev) {
        ev.stopPropagation();
        api.uiSet("sel", null);
      });
      top.appendChild(closeBtn);
      panel.appendChild(top);

      if (note.text) {
        panel.appendChild(api.el("div", "rk-mod-cb-detail-body", note.text));
      }

      var resolvedImg = note.rawImage ? api.imageSrc(note.rawImage) : null;
      if (resolvedImg) {
        var imgBtn = api.el("button", "rk-mod-cb-detail-img-btn");
        imgBtn.type = "button";
        imgBtn.setAttribute("data-rk-nodrag", "1");
        var imgEl = api.el("img", "rk-mod-cb-detail-img");
        imgEl.src = resolvedImg;
        imgEl.alt = note.title;
        imgBtn.appendChild(imgEl);
        imgBtn.addEventListener("click", function (ev) {
          ev.stopPropagation();
          // Preserve raw asset:<name> or raster data:image/* per Phase 4A P1-8
          api.openLightbox({
            src: note.rawImage,
            caption: note.title,
            meta: note.kind || "",
            entityId: note.entityId || ""
          });
        });
        panel.appendChild(imgBtn);
      }

      var hasEntitiesMap = !!(ctx && ctx.state && ctx.state._entities != null && typeof ctx.state._entities === "object");
      var linkedEnt = note.entityId ? api.getEntity(note.entityId) : null;
      var canOpenEntity = !!(note.entityId && (!hasEntitiesMap || linkedEnt));
      if (canOpenEntity) {
        var actions = api.el("div", "rk-mod-cb-detail-actions");
        var entBtn = api.el("button", "rk-btn ghost rk-mod-cb-entity-btn", api.label("details", "Details"));
        entBtn.type = "button";
        entBtn.setAttribute("data-rk-nodrag", "1");
        entBtn.addEventListener("click", function (ev) {
          ev.stopPropagation();
          api.openEntityCard(note.entityId);
        });
        actions.appendChild(entBtn);
        if (linkedEnt) {
          var locBtn = api.el("button", "rk-btn ghost rk-mod-cb-entity-btn", api.label("locate", "Locate"));
          locBtn.type = "button";
          locBtn.setAttribute("data-rk-nodrag", "1");
          locBtn.addEventListener("click", function (ev) {
            ev.stopPropagation();
            api.focusMapEntity(note.entityId);
          });
          actions.appendChild(locBtn);
        }
        panel.appendChild(actions);
      }

      return panel;
    }

    if (sel.type === "link") {
      var matched = null;
      for (var i = 0; i < data.links.length; i++) {
        if (data.links[i].id === sel.id) {
          matched = data.links[i];
          break;
        }
      }
      if (!matched) return null;
      var fromNote = data.noteById[matched.from];
      var toNote = data.noteById[matched.to];
      if (!fromNote || !toNote) return null;

      var lPanel = api.el("div", "rk-mod-cb-detail rk-mod-cb-detail-link rk-cb-bar");
      lPanel.style.borderLeftColor = matched.color;

      var lTop = api.el("div", "rk-mod-cb-detail-head");
      var lLeft = api.el("div", "rk-mod-cb-detail-title-wrap");
      var lDot = api.el("span", "rk-mod-cb-detail-dot");
      lDot.style.background = matched.color;
      lLeft.appendChild(lDot);
      lLeft.appendChild(api.el("span", "rk-mod-cb-detail-title", fromNote.title + " \u2192 " + toNote.title));
      if (matched.label) {
        var lTag = api.el("span", "rk-mod-cb-detail-tag", matched.label);
        lTag.style.color = matched.color;
        lLeft.appendChild(lTag);
      }
      lTop.appendChild(lLeft);

      var lClose = api.el("button", "rk-mod-cb-detail-close", "\u00d7");
      lClose.type = "button";
      lClose.setAttribute("data-rk-nodrag", "1");
      lClose.setAttribute("aria-label", "Close");
      lClose.addEventListener("click", function (ev) {
        ev.stopPropagation();
        api.uiSet("sel", null);
      });
      lTop.appendChild(lClose);
      lPanel.appendChild(lTop);

      if (matched.note) {
        lPanel.appendChild(api.el("div", "rk-mod-cb-detail-body", matched.note));
      } else if (!matched.label) {
        lPanel.appendChild(api.el("div", "rk-mod-cb-detail-body rk-mod-cb-muted", fromNote.title + " \u2194 " + toNote.title));
      }

      return lPanel;
    }

    return null;
  }

  function renderCorkboard(node, ctx, path, api) {
    var wrap = api.el("div", "rk-mod-corkboard rk-corkboard");
    if (api.isExtractingDock && api.isExtractingDock()) {
      return wrap;
    }
    var data = resolveCorkboardData(node, ctx, path, api);
    var mode = api.getMode();
    var interactive = mode !== "background" && mode !== "dock";

    var titleRaw = node.title != null ? node.title : node.label;
    var titleText = titleRaw != null ? api.interp(String(titleRaw), ctx).trim() : "";

    // Header bar stays OUTSIDE data-rk-nodrag="1" so pull-down handoff works cleanly (P1-6)
    var header = api.el("div", "rk-mod-cb-head");
    var headLeft = api.el("div", "rk-mod-cb-head-left");
    if (titleText) {
      headLeft.appendChild(api.el("span", "rk-mod-cb-title rk-ellipsis", titleText));
    }
    var countText = String(data.notes.length) + (data.links.length > 0 ? (" / " + data.links.length) : "");
    headLeft.appendChild(api.el("span", "rk-mod-cb-count rk-num", countText));
    header.appendChild(headLeft);

    var resetBtn = null;
    if (interactive && data.notes.length > 0) {
      resetBtn = api.el("button", "rk-mod-cb-reset rk-cb-reset", api.label("resetLayout", "Reset layout"));
      resetBtn.type = "button";
      resetBtn.setAttribute("data-rk-nodrag", "1");
      header.appendChild(resetBtn);
    }
    wrap.appendChild(header);

    if (data.notes.length === 0) {
      var emptyMsg = node.emptyText != null ? api.interp(String(node.emptyText), ctx).trim() : "";
      wrap.appendChild(api.el("div", "rk-mod-cb-empty", emptyMsg || api.label("empty", "No clues yet")));
      return wrap;
    }

    var sel = api.uiGet("sel", null);
    var stageH = stageHeightForCount(data.notes.length);
    var stage = api.el("div", "rk-mod-cb-stage");
    stage.setAttribute("data-rk-nodrag", "1");
    stage.style.height = stageH + "px";

    // Live position map for smooth 60fps dragging without full re-renders
    var posById = Object.create(null);
    for (var p = 0; p < data.notes.length; p++) {
      posById[data.notes[p].id] = { x: data.notes[p].x, y: data.notes[p].y };
    }

    // SVG catenary strings layer
    var svg = api.svgEl("svg", {
      "class": "rk-mod-cb-links-svg",
      viewBox: "0 0 100 100",
      preserveAspectRatio: "none"
    });
    var linkBindings = [];
    var linkHitsLayer = api.el("div", "rk-mod-cb-link-hits");

    for (var l = 0; l < data.links.length; l++) {
      (function (link) {
        var fromPos = posById[link.from];
        var toPos = posById[link.to];
        var geom = catenaryGeometry(fromPos, toPos);
        var isSelLink = !!(sel && sel.type === "link" && sel.id === link.id);

        var pathEl = api.svgEl("path", {
          "class": "rk-mod-cb-link-line" + (isSelLink ? " selected" : ""),
          d: geom.d,
          fill: "none",
          stroke: link.color,
          "stroke-width": isSelLink ? "2.6" : "1.8",
          "stroke-linecap": "round",
          "vector-effect": "non-scaling-stroke"
        });
        svg.appendChild(pathEl);

        var hitBtn = api.el("button", "rk-mod-cb-link-hit rk-cb-link-hit tone-" + link.tone + (isSelLink ? " selected" : ""));
        hitBtn.type = "button";
        hitBtn.setAttribute("data-rk-nodrag", "1");
        hitBtn.style.left = geom.mx.toFixed(2) + "%";
        hitBtn.style.top = geom.my.toFixed(2) + "%";
        hitBtn.style.borderColor = link.color;
        hitBtn.style.color = link.color;

        var dotSpan = api.el("span", "rk-mod-cb-link-dot");
        dotSpan.style.background = link.color;
        hitBtn.appendChild(dotSpan);
        if (link.label) {
          hitBtn.appendChild(api.el("span", "rk-mod-cb-link-lbl", truncate(link.label, 8)));
        }

        if (interactive) {
          hitBtn.addEventListener("click", function (ev) {
            ev.stopPropagation();
            var nextSel = (sel && sel.type === "link" && sel.id === link.id) ? null : { type: "link", id: link.id };
            api.uiSet("sel", nextSel);
          });
        }
        linkHitsLayer.appendChild(hitBtn);

        linkBindings.push({
          link: link,
          pathEl: pathEl,
          hitBtn: hitBtn
        });
      })(data.links[l]);
    }

    function updateLinksFor(noteId) {
      for (var i = 0; i < linkBindings.length; i++) {
        var b = linkBindings[i];
        if (b.link.from !== noteId && b.link.to !== noteId) continue;
        var g = catenaryGeometry(posById[b.link.from], posById[b.link.to]);
        b.pathEl.setAttribute("d", g.d);
        b.hitBtn.style.left = g.mx.toFixed(2) + "%";
        b.hitBtn.style.top = g.my.toFixed(2) + "%";
      }
    }

    stage.appendChild(svg);
    stage.appendChild(linkHitsLayer);

    // Clue note cards layer
    var cardsLayer = api.el("div", "rk-mod-cb-cards");
    var cardDomById = Object.create(null);
    var cancelDragFns = [];

    for (var c = 0; c < data.notes.length; c++) {
      (function (note) {
        var isSelNote = !!(sel && sel.type === "note" && sel.id === note.id);
        var cardCls = "rk-mod-cb-card rk-cb-card" +
          (isSelNote ? " selected" : "") +
          (note.hidden ? " gm-hidden" : "");
        var card = api.el("div", cardCls);
        card.setAttribute("role", "button");
        card.setAttribute("tabindex", "0");
        card.setAttribute("data-rk-nodrag", "1");
        card.setAttribute("data-note-id", note.id);
        card.style.left = note.x + "%";
        card.style.top = note.y + "%";
        if (note.color) {
          card.style.borderTopColor = note.color;
        }
        cardDomById[note.id] = card;

        var pin = api.el("span", "rk-mod-cb-pin");
        if (note.color) pin.style.background = note.color;
        card.appendChild(pin);

        var thumbUrl = note.rawImage ? api.imageSrc(note.rawImage) : null;
        if (thumbUrl) {
          var thumb = api.el("img", "rk-mod-cb-thumb");
          thumb.src = thumbUrl;
          thumb.alt = note.title;
          thumb.draggable = false;
          card.appendChild(thumb);
        }

        card.appendChild(api.el("div", "rk-mod-cb-card-title rk-ellipsis", note.title));
        if (note.text) {
          card.appendChild(api.el("div", "rk-mod-cb-card-text rk-clamp-2", note.text));
        } else if (note.kind) {
          card.appendChild(api.el("div", "rk-mod-cb-card-kind rk-ellipsis", note.kind));
        }

        if (interactive) {
          var drag = null;

          function revertDrag() {
            if (!drag) return;
            var d = drag;
            drag = null;
            if (card.releasePointerCapture && d.id != null) {
              try { card.releasePointerCapture(d.id); } catch (err) { /* ignore */ }
            }
            posById[note.id] = { x: d.origX, y: d.origY };
            card.style.left = d.origX + "%";
            card.style.top = d.origY + "%";
            updateLinksFor(note.id);
            card.classList.remove("dragging");
          }
          cancelDragFns.push(revertDrag);

          card.addEventListener("pointerdown", function (e) {
            if (e.isPrimary === false) return;
            if (e.pointerType === "mouse" && e.button !== 0) return;
            e.stopPropagation();
            var rect = stage.getBoundingClientRect ? stage.getBoundingClientRect() : null;
            var cur = posById[note.id];
            drag = {
              id: e.pointerId != null ? e.pointerId : null,
              startX: e.clientX || 0,
              startY: e.clientY || 0,
              origX: cur.x,
              origY: cur.y,
              moved: false,
              rect: rect
            };
            if (card.setPointerCapture && e.pointerId != null) {
              try { card.setPointerCapture(e.pointerId); } catch (err) { /* ignore */ }
            }
          });

          card.addEventListener("pointermove", function (e) {
            if (!drag || (drag.id != null && e.pointerId != null && e.pointerId !== drag.id)) return;
            var dx = (e.clientX || 0) - drag.startX;
            var dy = (e.clientY || 0) - drag.startY;
            var dist = Math.sqrt(dx * dx + dy * dy);
            if (!drag.moved && dist > DRAG_THRESHOLD_PX) {
              drag.moved = true;
              card.classList.add("dragging");
            }
            if (drag.moved) {
              if (e.preventDefault) e.preventDefault();
              if (e.stopPropagation) e.stopPropagation();
              var w = (drag.rect && drag.rect.width > 10) ? drag.rect.width : 320;
              var h = (drag.rect && drag.rect.height > 10) ? drag.rect.height : stageH;
              var nx = clamp(drag.origX + (dx / w) * 100, MIN_POS, MAX_POS);
              var ny = clamp(drag.origY + (dy / h) * 100, MIN_POS, MAX_POS);
              posById[note.id] = { x: nx, y: ny };
              card.style.left = nx.toFixed(2) + "%";
              card.style.top = ny.toFixed(2) + "%";
              updateLinksFor(note.id);
            }
          });

          card.addEventListener("pointerup", function (e) {
            if (!drag || (drag.id != null && e.pointerId != null && e.pointerId !== drag.id)) return;
            if (e.stopPropagation) e.stopPropagation();
            if (card.releasePointerCapture && e.pointerId != null) {
              try { card.releasePointerCapture(e.pointerId); } catch (err) { /* ignore */ }
            }
            var wasMoved = drag.moved;
            drag = null;
            card.classList.remove("dragging");

            if (wasMoved) {
              var finalPos = posById[note.id];
              var nx = round1(clamp(finalPos.x, MIN_POS, MAX_POS));
              var ny = round1(clamp(finalPos.y, MIN_POS, MAX_POS));
              posById[note.id] = { x: nx, y: ny };
              card.style.left = nx + "%";
              card.style.top = ny + "%";
              updateLinksFor(note.id);
              // P1-7 namespaced per-card persistence
              api.localSet(posStorageKey(path, note.id), { x: nx, y: ny });
            } else {
              var nextSel = (sel && sel.type === "note" && sel.id === note.id) ? null : { type: "note", id: note.id };
              api.uiSet("sel", nextSel);
            }
          });

          // P1-6: restore original position on pointercancel without persisting
          card.addEventListener("pointercancel", function (e) {
            if (!drag || (drag.id != null && e.pointerId != null && e.pointerId !== drag.id)) return;
            revertDrag();
          });

          card.addEventListener("keydown", function (e) {
            if (e.key === "Enter" || e.key === " ") {
              e.preventDefault();
              e.stopPropagation();
              var nextSel = (sel && sel.type === "note" && sel.id === note.id) ? null : { type: "note", id: note.id };
              api.uiSet("sel", nextSel);
            }
          });
        }

        cardsLayer.appendChild(card);
      })(data.notes[c]);
    }

    if (resetBtn) {
      resetBtn.addEventListener("click", function (ev) {
        ev.stopPropagation();
        for (var ci = 0; ci < cancelDragFns.length; ci++) cancelDragFns[ci]();
        for (var r = 0; r < data.notes.length; r++) {
          var rn = data.notes[r];
          posById[rn.id] = { x: rn.baseX, y: rn.baseY };
          var cDom = cardDomById[rn.id];
          if (cDom) {
            cDom.style.left = rn.baseX + "%";
            cDom.style.top = rn.baseY + "%";
          }
          api.localSet(posStorageKey(path, rn.id), null);
        }
        for (var u = 0; u < data.notes.length; u++) updateLinksFor(data.notes[u].id);
        api.uiSet("resetTick", (api.uiGet("resetTick", 0) || 0) + 1);
      });
    }

    wrap._cbCleanup = function () {
      for (var ci = 0; ci < cancelDragFns.length; ci++) cancelDragFns[ci]();
    };

    stage.appendChild(cardsLayer);
    wrap.appendChild(stage);

    var detail = renderDetailPanel(sel, data, ctx, api);
    if (detail) {
      wrap.appendChild(detail);
    }

    return wrap;
  }

  function extractCorkboardDock(node, ctx, domEl, api) {
    var data = resolveCorkboardData(node, ctx, "dock", api);
    var fallbackPrefix = isChineseUi(api) ? "\u63a8\u7406\u677f" : "Corkboard";
    var prefix = node.title ? api.interp(String(node.title), ctx).trim() : fallbackPrefix;
    return {
      kind: "chip",
      text: (prefix || fallbackPrefix) + " \u00b7 " + data.notes.length
    };
  }

  function corkboardDiffPaths(node, ctx, api) {
    var paths = [];
    if (node.notesBind) {
      var np = api && api.resolveStatePath ? api.resolveStatePath(ctx, node.notesBind) : node.notesBind;
      if (np) paths.push(np);
    }
    if (node.bind) {
      var bp = api && api.resolveStatePath ? api.resolveStatePath(ctx, node.bind) : node.bind;
      if (bp) paths.push(bp);
    }
    if (node.linksBind) {
      var lp = api && api.resolveStatePath ? api.resolveStatePath(ctx, node.linksBind) : node.linksBind;
      if (lp) paths.push(lp);
    }
    return paths;
  }

  function onCorkboardUnmount(rootEl) {
    if (rootEl && typeof rootEl._cbCleanup === "function") {
      try { rootEl._cbCleanup(); } catch (err) { /* isolate */ }
      rootEl._cbCleanup = null;
    }
  }

  if (window.rkBoardModules && typeof window.rkBoardModules.register === "function") {
    window.rkBoardModules.register({
      id: "corkboard",
      apiVersion: 1,
      interactiveSelectors: [
        ".rk-mod-cb-stage",
        ".rk-mod-cb-card",
        ".rk-mod-cb-link-hit",
        ".rk-mod-cb-reset",
        ".rk-mod-cb-detail button",
        ".rk-cb-card",
        ".rk-cb-link-hit",
        ".rk-cb-bar button",
        ".rk-cb-reset"
      ],
      types: {
        corkboard: {
          isWide: function () { return true; },
          render: renderCorkboard,
          extractDock: extractCorkboardDock,
          diffPaths: corkboardDiffPaths,
          onUnmount: onCorkboardUnmount
        }
      }
    });
  }
})();
