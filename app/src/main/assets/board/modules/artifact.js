/*
 * Board extension module A: artifact (skeuomorphic prop & evidence showcase).
 * Pure ES5, zero DOM HTML parsing, zero external URLs, anti-spoiler P0-1 compliant.
 */
(function () {
  "use strict";

  if (!window.rkBoardModules || typeof window.rkBoardModules.register !== "function") return;

  var RESERVED = { __proto__: 1, constructor: 1, prototype: 1 };
  var VALID_VARIANTS = {
    ticket: 1,
    polaroid: 1,
    dossier: 1,
    clipping: 1,
    letter: 1,
    evidence_bag: 1
  };
  var FLIPPABLE_VARIANTS = { ticket: 1, polaroid: 1, letter: 1 };
  var DIFF_SUBFIELDS = [
    "title", "subtitle", "serial", "stamp", "date", "body", "backNote",
    "image", "icon", "tags", "highlights", "records", "declassified",
    "seal", "salutation", "signature", "_redacted"
  ];

  function hasOwn(obj, key) {
    return !!(obj && typeof obj === "object" && !RESERVED[key] && Object.prototype.hasOwnProperty.call(obj, key));
  }

  function trimStr(val) {
    return val == null ? "" : String(val).trim();
  }

  function isPlainObject(val) {
    return !!(val && typeof val === "object" && !Array.isArray(val));
  }

  function isNativeLightboxSrc(raw) {
    if (!raw) return false;
    return raw.indexOf("asset:") === 0 || /^data:image\/(png|jpeg|jpg|webp|gif);base64,/i.test(raw);
  }

  function normalizeVariant(raw) {
    var s = trimStr(raw).toLowerCase();
    return hasOwn(VALID_VARIANTS, s) ? s : "dossier";
  }

  function pickText(n, bound, entity, nodeKey, boundKeys, entityKeys, ctx, api) {
    var i, k, v;
    if (n && hasOwn(n, nodeKey) && n[nodeKey] != null) {
      v = typeof n[nodeKey] === "string" ? api.interp(n[nodeKey], ctx) : String(n[nodeKey]);
      if (trimStr(v)) return trimStr(v);
    }
    if (bound && boundKeys) {
      for (i = 0; i < boundKeys.length; i++) {
        k = boundKeys[i];
        if (hasOwn(bound, k) && bound[k] != null && typeof bound[k] !== "object") {
          v = trimStr(bound[k]);
          if (v) return v;
        }
      }
    }
    if (entity && entityKeys) {
      for (i = 0; i < entityKeys.length; i++) {
        k = entityKeys[i];
        if (hasOwn(entity, k) && entity[k] != null && typeof entity[k] !== "object") {
          v = trimStr(entity[k]);
          if (v) return v;
        }
      }
    }
    return "";
  }

  function toParagraphs(val, shouldInterp, ctx, api) {
    var out = [];
    var i, s, parts;
    if (val == null || typeof val === "boolean") return out;
    if (Array.isArray(val)) {
      for (i = 0; i < val.length; i++) {
        if (val[i] == null || typeof val[i] === "boolean") continue;
        s = shouldInterp && typeof val[i] === "string" ? api.interp(val[i], ctx) : String(val[i]);
        s = s.trim();
        if (s) out.push(s);
      }
      return out;
    }
    if (typeof val === "object") return out;
    s = shouldInterp && typeof val === "string" ? api.interp(val, ctx) : String(val);
    s = s.trim();
    if (!s) return out;
    parts = s.split(/\r?\n\s*\r?\n/);
    for (i = 0; i < parts.length; i++) {
      var p = parts[i].trim();
      if (p) out.push(p);
    }
    return out;
  }

  function toLines(val, shouldInterp, ctx, api) {
    var out = [];
    var i, j, k, s, parts, keys;
    if (val == null || typeof val === "boolean") return out;
    if (Array.isArray(val)) {
      for (i = 0; i < val.length; i++) {
        var sub = toLines(val[i], shouldInterp, ctx, api);
        for (j = 0; j < sub.length; j++) out.push(sub[j]);
      }
      return out;
    }
    if (isPlainObject(val)) {
      if (hasOwn(val, "text") || hasOwn(val, "note") || hasOwn(val, "body")) {
        var primary = hasOwn(val, "text") ? val.text : (hasOwn(val, "note") ? val.note : val.body);
        return toLines(primary, shouldInterp, ctx, api);
      }
      keys = Object.keys(val);
      for (i = 0; i < keys.length; i++) {
        k = keys[i];
        if (RESERVED[k]) continue;
        var entryLines = toLines(val[k], shouldInterp, ctx, api);
        for (j = 0; j < entryLines.length; j++) {
          out.push(k + ": " + entryLines[j]);
        }
      }
      return out;
    }
    s = shouldInterp && typeof val === "string" ? api.interp(val, ctx) : String(val);
    parts = s.split(/\r?\n+/);
    for (j = 0; j < parts.length; j++) {
      var line = parts[j].trim();
      if (line) out.push(line);
    }
    return out;
  }

  function toStringArray(val, shouldInterp, ctx, api) {
    var out = [];
    var i, item, s;
    if (val == null) return out;
    if (Array.isArray(val)) {
      for (i = 0; i < val.length; i++) {
        item = val[i];
        if (item == null) continue;
        if (isPlainObject(item)) {
          s = item.text != null ? item.text : (item.label != null ? item.label : "");
        } else {
          s = String(item);
        }
        if (shouldInterp) s = api.interp(s, ctx);
        s = s.trim();
        if (s) out.push(s);
      }
      return out;
    }
    if (typeof val === "string") {
      s = shouldInterp ? api.interp(val, ctx) : val;
      s = s.trim();
      if (s) out.push(s);
    }
    return out;
  }

  function toRecords(val, shouldInterp, ctx, api) {
    var out = [];
    var i, rec, time, note, by;
    if (!Array.isArray(val)) return out;
    for (i = 0; i < val.length; i++) {
      rec = val[i];
      if (rec == null) continue;
      if (isPlainObject(rec)) {
        time = rec.time != null ? String(rec.time) : (rec.date != null ? String(rec.date) : "");
        note = rec.note != null ? String(rec.note) : (rec.text != null ? String(rec.text) : "");
        by = rec.by != null ? String(rec.by) : (rec.actor != null ? String(rec.actor) : "");
        if (shouldInterp) {
          time = api.interp(time, ctx);
          note = api.interp(note, ctx);
          by = api.interp(by, ctx);
        }
        time = time.trim();
        note = note.trim();
        by = by.trim();
        if (time || note || by) out.push({ time: time, note: note, by: by });
      } else {
        note = shouldInterp ? api.interp(String(rec), ctx) : String(rec);
        note = note.trim();
        if (note) out.push({ time: "", note: note, by: "" });
      }
    }
    return out;
  }

  function resolveArtifactData(n, ctx, api) {
    var rawBound = n.bind != null && trimStr(n.bind) ? api.scope(ctx, n.bind) : null;
    var bound = isPlainObject(rawBound) ? rawBound : null;

    var entityId = "";
    if (n.entityIdBind != null) {
      entityId = trimStr(api.scope(ctx, n.entityIdBind));
    }
    if (!entityId && n.entityBind != null) {
      entityId = trimStr(api.scope(ctx, n.entityBind));
    }
    if (!entityId && n.entityId != null) {
      entityId = trimStr(api.interp(n.entityId, ctx));
    }
    if (!entityId && bound && hasOwn(bound, "entityId")) {
      entityId = trimStr(bound.entityId);
    }
    var entity = entityId ? api.getEntity(entityId) : null;

    var rawVariant = pickText(n, bound, null, "variant", ["variant"], null, ctx, api);
    var variant = normalizeVariant(rawVariant);

    var title = pickText(n, bound, entity, "title", ["title", "name"], ["name"], ctx, api);
    var subtitle = pickText(n, bound, entity, "subtitle", ["subtitle", "role", "group"], ["subtitle", "role", "group"], ctx, api);
    var serial = pickText(n, bound, null, "serial", ["serial", "code", "caseNo"], null, ctx, api);
    var stamp = pickText(n, bound, null, "stamp", ["stamp", "status"], null, ctx, api);
    var date = pickText(n, bound, null, "date", ["date", "time"], null, ctx, api);
    var seal = pickText(n, bound, null, "seal", ["seal"], null, ctx, api);
    var salutation = pickText(n, bound, null, "salutation", ["salutation"], null, ctx, api);
    var signature = pickText(n, bound, null, "signature", ["signature", "from", "author"], null, ctx, api);
    var rawImage = pickText(n, bound, entity, "image", ["image", "avatar"], ["avatar", "image"], ctx, api);
    var icon = pickText(n, bound, entity, "icon", ["icon"], ["icon"], ctx, api);

    var body = [];
    if (hasOwn(n, "body")) body = toParagraphs(n.body, true, ctx, api);
    if (!body.length && bound) {
      if (hasOwn(bound, "body")) body = toParagraphs(bound.body, false, ctx, api);
      else if (hasOwn(bound, "text")) body = toParagraphs(bound.text, false, ctx, api);
      else if (hasOwn(bound, "desc")) body = toParagraphs(bound.desc, false, ctx, api);
      else if (hasOwn(bound, "summary")) body = toParagraphs(bound.summary, false, ctx, api);
    }
    if (!body.length && entity) {
      if (hasOwn(entity, "summary")) body = toParagraphs(entity.summary, false, ctx, api);
      else if (hasOwn(entity, "desc")) body = toParagraphs(entity.desc, false, ctx, api);
    }

    var backNote = [];
    if (hasOwn(n, "backNote")) backNote = toParagraphs(n.backNote, true, ctx, api);
    if (!backNote.length && bound && hasOwn(bound, "backNote")) {
      backNote = toParagraphs(bound.backNote, false, ctx, api);
    }

    var tags = [];
    if (hasOwn(n, "tags")) tags = toStringArray(n.tags, true, ctx, api);
    if (!tags.length && bound && hasOwn(bound, "tags")) tags = toStringArray(bound.tags, false, ctx, api);
    if (!tags.length && entity && hasOwn(entity, "tags")) tags = toStringArray(entity.tags, false, ctx, api);

    var highlights = [];
    if (hasOwn(n, "highlights")) highlights = toStringArray(n.highlights, true, ctx, api);
    if (!highlights.length && bound && hasOwn(bound, "highlights")) {
      highlights = toStringArray(bound.highlights, false, ctx, api);
    }

    var records = [];
    if (hasOwn(n, "records")) records = toRecords(n.records, true, ctx, api);
    if (!records.length && bound && hasOwn(bound, "records")) {
      records = toRecords(bound.records, false, ctx, api);
    }

    var declassified = [];
    if (hasOwn(n, "declassified")) declassified = toLines(n.declassified, true, ctx, api);
    if (!declassified.length && bound && hasOwn(bound, "declassified")) {
      declassified = toLines(bound.declassified, false, ctx, api);
    }

    // Ruling P0-1: Never read any unfiltered redacted field.
    // Player view only checks _redacted flag; hidden text is read exclusively when revealHidden is true.
    var isRedacted = !!(
      n._redacted === true ||
      (n.redactedFlagBind != null && api.scope(ctx, n.redactedFlagBind) === true) ||
      (bound && bound._redacted === true) ||
      (entity && entity._redacted === true)
    );
    var hiddenLines = [];
    if (api.isRevealHidden()) {
      if (hasOwn(n, "hidden")) hiddenLines = toLines(n.hidden, true, ctx, api);
      if (!hiddenLines.length && bound && hasOwn(bound, "hidden")) {
        hiddenLines = toLines(bound.hidden, false, ctx, api);
      }
      if (!hiddenLines.length && entity && hasOwn(entity, "hidden")) {
        hiddenLines = toLines(entity.hidden, false, ctx, api);
      }
    }

    return {
      variant: variant,
      title: title,
      subtitle: subtitle,
      serial: serial,
      stamp: stamp,
      date: date,
      seal: seal,
      salutation: salutation,
      signature: signature,
      rawImage: rawImage,
      icon: icon,
      body: body,
      backNote: backNote,
      tags: tags,
      highlights: highlights,
      records: records,
      declassified: declassified,
      isRedacted: isRedacted,
      hiddenLines: hiddenLines,
      entityId: entityId,
      hasEntity: !!entity
    };
  }

  function renderIconEl(icon, api, size) {
    if (!icon) return null;
    if (icon.indexOf("/") >= 0) {
      var svg = api.renderIcon(icon, { size: size || 16 });
      if (svg) {
        var wrap = api.el("span", "rk-artifact-icon");
        wrap.appendChild(svg);
        return wrap;
      }
    }
    return api.el("span", "rk-artifact-icon rk-artifact-emoji", icon);
  }

  function renderFlipBtn(flipped, api) {
    var btn = api.el("button", "rk-artifact-btn rk-artifact-flip rk-mod-artifact-flip", flipped ? api.label("front", "Front") : api.label("flip", "Flip"));
    btn.type = "button";
    btn.setAttribute("data-rk-nodrag", "1");
    btn.addEventListener("click", function (ev) {
      ev.stopPropagation();
      api.uiSet("flipped", !flipped);
    });
    return btn;
  }

  function renderEntityBtn(data, api) {
    if (!data.entityId || !data.hasEntity) return null;
    var btn = api.el("button", "rk-artifact-btn rk-artifact-entity-btn", api.label("details", "Profile"));
    btn.type = "button";
    btn.setAttribute("data-rk-nodrag", "1");
    btn.addEventListener("click", function (ev) {
      ev.stopPropagation();
      api.openEntityCard(data.entityId);
    });
    return btn;
  }

  function renderPhoto(data, api, variantCls, requirePlaceholder) {
    var resolved = api.imageSrc(data.rawImage, null);
    if (!resolved && !requirePlaceholder) return null;

    var canLightbox = !!(resolved && isNativeLightboxSrc(data.rawImage));
    var box = api.el("div", "rk-artifact-photo" + (variantCls ? " " + variantCls : "") + (canLightbox ? " clickable" : ""));
    if (canLightbox) {
      box.setAttribute("role", "button");
      box.setAttribute("tabindex", "0");
      box.setAttribute("data-rk-nodrag", "1");
      var openHandler = function (ev) {
        ev.stopPropagation();
        api.openLightbox({
          src: data.rawImage,
          caption: data.title || "",
          meta: data.subtitle || data.date || data.serial || "",
          entityId: data.entityId || ""
        });
      };
      box.addEventListener("click", openHandler);
      box.addEventListener("keydown", function (ev) {
        if (ev.key === "Enter" || ev.key === " ") {
          ev.preventDefault();
          openHandler(ev);
        }
      });
    }

    function appendFallback() {
      box.replaceChildren();
      var ph = api.el("div", "rk-artifact-photo-empty");
      var ico = renderIconEl(data.icon, api, 22);
      if (ico) ph.appendChild(ico);
      ph.appendChild(api.el("span", "rk-artifact-photo-empty-text", data.title || data.serial || "—"));
      box.appendChild(ph);
    }

    if (resolved) {
      var img = api.el("img", "rk-artifact-img rk-mod-artifact-img");
      img.src = resolved;
      img.alt = data.title || "";
      if (canLightbox) img.setAttribute("data-rk-nodrag", "1");
      img.onerror = appendFallback;
      box.appendChild(img);
    } else {
      appendFallback();
    }
    return box;
  }

  function appendHighlightedParagraph(container, text, highlights, api, matchedMap) {
    var p = api.el("p", "rk-artifact-p");
    if (!highlights || !highlights.length) {
      p.textContent = text;
      container.appendChild(p);
      return;
    }

    var terms = [];
    var seen = Object.create(null);
    var i, lowerTerm;
    for (i = 0; i < highlights.length && terms.length < 16; i++) {
      lowerTerm = highlights[i].toLowerCase();
      if (lowerTerm && !seen[lowerTerm]) {
        seen[lowerTerm] = 1;
        terms.push({ raw: highlights[i], lower: lowerTerm });
      }
    }
    terms.sort(function (a, b) { return b.lower.length - a.lower.length; });

    var lowerText = text.toLowerCase();
    var cursor = 0;
    while (cursor < text.length) {
      var bestIdx = -1;
      var bestTerm = null;
      for (i = 0; i < terms.length; i++) {
        var idx = lowerText.indexOf(terms[i].lower, cursor);
        if (idx >= 0 && (bestIdx < 0 || idx < bestIdx)) {
          bestIdx = idx;
          bestTerm = terms[i];
          if (idx === cursor) break;
        }
      }
      if (bestIdx < 0 || !bestTerm) {
        p.appendChild(document.createTextNode(text.slice(cursor)));
        break;
      }
      if (bestIdx > cursor) {
        p.appendChild(document.createTextNode(text.slice(cursor, bestIdx)));
      }
      var matchSlice = text.slice(bestIdx, bestIdx + bestTerm.lower.length);
      p.appendChild(api.el("mark", "rk-artifact-hl", matchSlice));
      if (matchedMap) matchedMap[bestTerm.lower] = 1;
      cursor = bestIdx + bestTerm.lower.length;
    }
    container.appendChild(p);
  }

  function renderBodyBlock(body, highlights, api) {
    if (!body.length && (!highlights || !highlights.length)) return null;
    var wrap = api.el("div", "rk-artifact-body");
    var matchedMap = Object.create(null);
    var i;
    for (i = 0; i < body.length; i++) {
      appendHighlightedParagraph(wrap, body[i], highlights, api, matchedMap);
    }
    if (highlights && highlights.length) {
      var unmatched = [];
      for (i = 0; i < highlights.length; i++) {
        if (!matchedMap[highlights[i].toLowerCase()]) unmatched.push(highlights[i]);
      }
      if (unmatched.length) {
        var hlRow = api.el("div", "rk-artifact-hl-list");
        for (i = 0; i < unmatched.length; i++) {
          hlRow.appendChild(api.el("span", "rk-artifact-hl-chip", unmatched[i]));
        }
        wrap.appendChild(hlRow);
      }
    }
    return wrap;
  }

  function renderDeclassifiedBlock(data, api) {
    if (!data.declassified.length) return null;
    var box = api.el("div", "rk-artifact-declassified");
    box.appendChild(api.el("div", "rk-artifact-declassified-tag", api.label("declassified", "Declassified")));
    for (var i = 0; i < data.declassified.length; i++) {
      box.appendChild(api.el("div", "rk-artifact-declassified-line", data.declassified[i]));
    }
    return box;
  }

  function renderSecretOrRedactedBlock(data, api) {
    if (!api.isRevealHidden()) {
      if (!data.isRedacted) return null;
      var redactedText = api.label("redacted", "[Restricted · Hidden]");
      var box = api.el("div", "rk-artifact-redacted");
      box.appendChild(api.el("div", "rk-artifact-redacted-tag", redactedText));
      var bars = api.el("div", "rk-artifact-redact-bars");
      bars.setAttribute("role", "img");
      bars.setAttribute("aria-label", redactedText);
      bars.appendChild(api.el("span", "rk-artifact-redact-bar w-1"));
      bars.appendChild(api.el("span", "rk-artifact-redact-bar w-2"));
      bars.appendChild(api.el("span", "rk-artifact-redact-bar w-3"));
      box.appendChild(bars);
      return box;
    }
    if (!data.hiddenLines.length) return null;
    var sec = api.el("div", "rk-artifact-secret");
    sec.appendChild(api.el("div", "rk-artifact-secret-tag", api.label("secretLabel", "Hidden Note")));
    for (var i = 0; i < data.hiddenLines.length; i++) {
      sec.appendChild(api.el("div", "rk-artifact-secret-line", data.hiddenLines[i]));
    }
    return sec;
  }

  function renderRecordsBlock(records, api) {
    if (!records.length) return null;
    var box = api.el("div", "rk-artifact-records");
    for (var i = 0; i < records.length; i++) {
      var rec = records[i];
      var row = api.el("div", "rk-artifact-record-row");
      if (rec.time) row.appendChild(api.el("span", "rk-artifact-record-time", rec.time));
      var txt = api.el("span", "rk-artifact-record-note", rec.note || "");
      row.appendChild(txt);
      if (rec.by) row.appendChild(api.el("span", "rk-artifact-record-by", rec.by));
      box.appendChild(row);
    }
    return box;
  }

  function renderFooterRow(data, api, includeFlip, flipped) {
    var hasTags = data.tags.length > 0;
    var entBtn = renderEntityBtn(data, api);
    if (!hasTags && !entBtn && !includeFlip) return null;
    var foot = api.el("div", "rk-artifact-foot");
    var tagsWrap = api.el("div", "rk-artifact-tags");
    for (var i = 0; i < data.tags.length; i++) {
      tagsWrap.appendChild(api.el("span", "rk-artifact-tag", data.tags[i]));
    }
    if (hasTags) foot.appendChild(tagsWrap);
    var actions = api.el("div", "rk-artifact-actions");
    if (entBtn) actions.appendChild(entBtn);
    if (includeFlip) actions.appendChild(renderFlipBtn(flipped, api));
    if (actions.children.length) foot.appendChild(actions);
    return foot;
  }

  function appendMetaSections(root, data, api) {
    var dec = renderDeclassifiedBlock(data, api);
    if (dec) root.appendChild(dec);
    var sec = renderSecretOrRedactedBlock(data, api);
    if (sec) root.appendChild(sec);
    var recs = renderRecordsBlock(data.records, api);
    if (recs) root.appendChild(recs);
  }

  function renderBackFace(root, data, api) {
    var head = api.el("div", "rk-artifact-back-head");
    var meta = api.el("div", "rk-artifact-back-meta");
    if (data.title) meta.appendChild(api.el("span", "rk-artifact-back-title", data.title));
    if (data.serial) meta.appendChild(api.el("span", "rk-artifact-serial", data.serial));
    if (data.date) meta.appendChild(api.el("span", "rk-artifact-date", data.date));
    head.appendChild(meta);
    head.appendChild(renderFlipBtn(true, api));
    root.appendChild(head);

    var backBody = api.el("div", "rk-artifact-back-body");
    for (var i = 0; i < data.backNote.length; i++) {
      backBody.appendChild(api.el("p", "rk-artifact-p", data.backNote[i]));
    }
    root.appendChild(backBody);

    if (data.signature || data.seal) {
      var sigRow = api.el("div", "rk-artifact-sig-row");
      if (data.seal) sigRow.appendChild(api.el("span", "rk-artifact-seal", data.seal));
      if (data.signature) sigRow.appendChild(api.el("span", "rk-artifact-sig", data.signature));
      root.appendChild(sigRow);
    }
  }

  function renderTicket(root, data, api, canFlip) {
    var top = api.el("div", "rk-artifact-ticket-main");
    var head = api.el("div", "rk-artifact-head");
    var titleWrap = api.el("div", "rk-artifact-title-wrap");
    var ico = renderIconEl(data.icon, api, 16);
    if (ico) titleWrap.appendChild(ico);
    if (data.title) titleWrap.appendChild(api.el("div", "rk-artifact-title", data.title));
    head.appendChild(titleWrap);
    if (data.stamp) head.appendChild(api.el("span", "rk-artifact-stamp", data.stamp));
    top.appendChild(head);
    if (data.subtitle) top.appendChild(api.el("div", "rk-artifact-subtitle", data.subtitle));
    var bodyEl = renderBodyBlock(data.body, null, api);
    if (bodyEl) top.appendChild(bodyEl);
    root.appendChild(top);

    var perf = api.el("div", "rk-artifact-ticket-perf");
    perf.setAttribute("aria-hidden", "true");
    root.appendChild(perf);

    var stub = api.el("div", "rk-artifact-ticket-stub");
    if (data.serial) stub.appendChild(api.el("span", "rk-artifact-serial", data.serial));
    if (data.date) stub.appendChild(api.el("span", "rk-artifact-date", data.date));
    if (data.seal) stub.appendChild(api.el("span", "rk-artifact-seal", data.seal));
    if (stub.children.length) root.appendChild(stub);

    appendMetaSections(root, data, api);
    var foot = renderFooterRow(data, api, canFlip, false);
    if (foot) root.appendChild(foot);
  }

  function renderPolaroid(root, data, api, canFlip) {
    var photo = renderPhoto(data, api, "rk-artifact-photo-polaroid", true);
    if (photo) root.appendChild(photo);

    var chin = api.el("div", "rk-artifact-polaroid-chin");
    var head = api.el("div", "rk-artifact-head");
    if (data.title) head.appendChild(api.el("div", "rk-artifact-title", data.title));
    if (data.stamp) head.appendChild(api.el("span", "rk-artifact-stamp", data.stamp));
    if (head.children.length) chin.appendChild(head);

    if (data.subtitle || data.date || data.serial) {
      var meta = api.el("div", "rk-artifact-meta-row");
      if (data.subtitle) meta.appendChild(api.el("span", "rk-artifact-subtitle", data.subtitle));
      if (data.date) meta.appendChild(api.el("span", "rk-artifact-date", data.date));
      if (data.serial) meta.appendChild(api.el("span", "rk-artifact-serial", data.serial));
      chin.appendChild(meta);
    }

    var bodyEl = renderBodyBlock(data.body, null, api);
    if (bodyEl) chin.appendChild(bodyEl);
    root.appendChild(chin);

    appendMetaSections(root, data, api);
    var foot = renderFooterRow(data, api, canFlip, false);
    if (foot) root.appendChild(foot);
  }

  function renderDossier(root, data, api, canFlip) {
    var tabBar = api.el("div", "rk-artifact-dossier-bar");
    var tab = api.el("span", "rk-artifact-dossier-tab", data.serial || "FILE");
    tabBar.appendChild(tab);
    var rightMeta = api.el("div", "rk-artifact-dossier-right");
    if (data.date) rightMeta.appendChild(api.el("span", "rk-artifact-date", data.date));
    if (data.stamp) rightMeta.appendChild(api.el("span", "rk-artifact-stamp rk-artifact-stamp-alert", data.stamp));
    tabBar.appendChild(rightMeta);
    root.appendChild(tabBar);

    var head = api.el("div", "rk-artifact-head");
    var titleWrap = api.el("div", "rk-artifact-title-wrap");
    var ico = renderIconEl(data.icon, api, 16);
    if (ico) titleWrap.appendChild(ico);
    if (data.title) titleWrap.appendChild(api.el("div", "rk-artifact-title", data.title));
    head.appendChild(titleWrap);
    if (data.seal) head.appendChild(api.el("span", "rk-artifact-seal", data.seal));
    if (head.children.length) root.appendChild(head);

    if (data.subtitle) root.appendChild(api.el("div", "rk-artifact-subtitle", data.subtitle));

    var photo = renderPhoto(data, api, "rk-artifact-photo-inline", false);
    if (photo) root.appendChild(photo);

    var bodyEl = renderBodyBlock(data.body, data.highlights, api);
    if (bodyEl) root.appendChild(bodyEl);

    appendMetaSections(root, data, api);

    if (data.signature) {
      var sigRow = api.el("div", "rk-artifact-sig-row");
      sigRow.appendChild(api.el("span", "rk-artifact-sig", data.signature));
      root.appendChild(sigRow);
    }

    var foot = renderFooterRow(data, api, canFlip, false);
    if (foot) root.appendChild(foot);
  }

  function renderClipping(root, data, api, canFlip) {
    if (data.subtitle || data.date || data.serial) {
      var mast = api.el("div", "rk-artifact-clipping-mast");
      if (data.subtitle) mast.appendChild(api.el("span", "rk-artifact-clipping-pub", data.subtitle));
      var meta = api.el("span", "rk-artifact-clipping-meta");
      if (data.date) meta.appendChild(api.el("span", "rk-artifact-date", data.date));
      if (data.serial) meta.appendChild(api.el("span", "rk-artifact-serial", data.serial));
      if (meta.children.length) mast.appendChild(meta);
      root.appendChild(mast);
    }

    var head = api.el("div", "rk-artifact-head");
    if (data.title) head.appendChild(api.el("div", "rk-artifact-title rk-artifact-headline", data.title));
    if (data.stamp) head.appendChild(api.el("span", "rk-artifact-stamp", data.stamp));
    if (head.children.length) root.appendChild(head);

    if (data.signature) root.appendChild(api.el("div", "rk-artifact-byline", data.signature));

    var photo = renderPhoto(data, api, "rk-artifact-photo-inline", false);
    if (photo) root.appendChild(photo);

    var bodyEl = renderBodyBlock(data.body, data.highlights, api);
    if (bodyEl) root.appendChild(bodyEl);

    appendMetaSections(root, data, api);
    var foot = renderFooterRow(data, api, canFlip, false);
    if (foot) root.appendChild(foot);
  }

  function renderLetter(root, data, api, canFlip) {
    var top = api.el("div", "rk-artifact-letter-top");
    var left = api.el("div", "rk-artifact-letter-heading");
    if (data.title) left.appendChild(api.el("div", "rk-artifact-title", data.title));
    if (data.subtitle) left.appendChild(api.el("div", "rk-artifact-subtitle", data.subtitle));
    top.appendChild(left);

    var right = api.el("div", "rk-artifact-letter-right");
    if (data.seal) right.appendChild(api.el("span", "rk-artifact-wax-seal", data.seal));
    if (data.date) right.appendChild(api.el("span", "rk-artifact-date", data.date));
    if (data.stamp) right.appendChild(api.el("span", "rk-artifact-stamp", data.stamp));
    if (right.children.length) top.appendChild(right);
    if (left.children.length || right.children.length) root.appendChild(top);

    if (data.salutation) root.appendChild(api.el("div", "rk-artifact-salutation", data.salutation));

    var bodyEl = renderBodyBlock(data.body, data.highlights, api);
    if (bodyEl) root.appendChild(bodyEl);

    if (data.signature || data.serial) {
      var sigRow = api.el("div", "rk-artifact-sig-row");
      if (data.serial) sigRow.appendChild(api.el("span", "rk-artifact-serial", data.serial));
      if (data.signature) sigRow.appendChild(api.el("span", "rk-artifact-sig", data.signature));
      root.appendChild(sigRow);
    }

    appendMetaSections(root, data, api);
    var foot = renderFooterRow(data, api, canFlip, false);
    if (foot) root.appendChild(foot);
  }

  function renderEvidenceBag(root, data, api, canFlip) {
    var zip = api.el("div", "rk-artifact-bag-seal");
    zip.appendChild(api.el("span", "rk-artifact-bag-code", data.serial || "EVIDENCE"));
    if (data.stamp || data.seal) {
      zip.appendChild(api.el("span", "rk-artifact-stamp", data.stamp || data.seal));
    }
    root.appendChild(zip);

    var bagBody = api.el("div", "rk-artifact-bag-inner");
    var head = api.el("div", "rk-artifact-head");
    var titleWrap = api.el("div", "rk-artifact-title-wrap");
    var ico = renderIconEl(data.icon, api, 16);
    if (ico) titleWrap.appendChild(ico);
    if (data.title) titleWrap.appendChild(api.el("div", "rk-artifact-title", data.title));
    head.appendChild(titleWrap);
    if (data.date) head.appendChild(api.el("span", "rk-artifact-date", data.date));
    if (head.children.length) bagBody.appendChild(head);

    if (data.subtitle) bagBody.appendChild(api.el("div", "rk-artifact-subtitle", data.subtitle));

    var photo = renderPhoto(data, api, "rk-artifact-photo-evidence", false);
    if (photo) bagBody.appendChild(photo);

    var bodyEl = renderBodyBlock(data.body, data.highlights, api);
    if (bodyEl) bagBody.appendChild(bodyEl);

    appendMetaSections(bagBody, data, api);
    var foot = renderFooterRow(data, api, canFlip, false);
    if (foot) bagBody.appendChild(foot);

    root.appendChild(bagBody);
  }

  function renderArtifact(n, ctx, path, api) {
    var data = resolveArtifactData(n, ctx, api);
    var canFlip = !!(data.backNote.length > 0 && hasOwn(FLIPPABLE_VARIANTS, data.variant));
    var flipped = canFlip && !!api.uiGet("flipped", false);
    var root = api.el(
      "div",
      "rk-mod-artifact rk-artifact rk-artifact-" + data.variant + (flipped ? " is-flipped" : "")
    );
    root.setAttribute("data-variant", data.variant);

    if (flipped) {
      renderBackFace(root, data, api);
      return root;
    }

    switch (data.variant) {
      case "ticket":
        renderTicket(root, data, api, canFlip);
        break;
      case "polaroid":
        renderPolaroid(root, data, api, canFlip);
        break;
      case "clipping":
        renderClipping(root, data, api, canFlip);
        break;
      case "letter":
        renderLetter(root, data, api, canFlip);
        break;
      case "evidence_bag":
        renderEvidenceBag(root, data, api, canFlip);
        break;
      default:
        renderDossier(root, data, api, canFlip);
        break;
    }
    return root;
  }

  function extractArtifactDock(n, ctx, elNode, api) {
    var data = resolveArtifactData(n, ctx, api);
    var text = data.title || data.serial || data.stamp;
    if (!text) return null;
    var desc = { kind: "chip", text: text };
    if (data.icon) desc.icon = data.icon;
    return desc;
  }

  function artifactDiffPaths(n, ctx, api) {
    var paths = [];
    var i;
    if (n.bind != null && trimStr(n.bind)) {
      var base = trimStr(n.bind);
      paths.push(base);
      for (i = 0; i < DIFF_SUBFIELDS.length; i++) {
        paths.push(base + "." + DIFF_SUBFIELDS[i]);
      }
      if (api.isRevealHidden()) paths.push(base + ".hidden");
    }
    if (n.entityIdBind != null && trimStr(n.entityIdBind)) {
      paths.push(trimStr(n.entityIdBind));
    }
    if (n.entityBind != null && trimStr(n.entityBind)) {
      paths.push(trimStr(n.entityBind));
    }
    return paths;
  }

  window.rkBoardModules.register({
    id: "artifact",
    apiVersion: 1,
    interactiveSelectors: [".rk-mod-artifact-flip", ".rk-mod-artifact-img", ".rk-artifact-btn", ".rk-artifact-photo"],
    types: {
      artifact: {
        render: renderArtifact,
        extractDock: extractArtifactDock,
        diffPaths: artifactDiffPaths
      }
    }
  });
})();
