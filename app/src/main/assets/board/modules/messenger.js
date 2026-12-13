/*
 * Messenger module (Phase 4A Module D): multi-channel communicator supporting
 * "chat" (modern bubbles), "terminal" (monospace console), and "radio" (freq/signal transcript).
 * Strict ES5, pure DOM construction, offline-only, fill-only reply boundary,
 * anti-spoiler hidden filtering, and per-channel draft persistence (Ruling P1-6).
 */
(function () {
  "use strict";

  if (!window.rkBoardModules || typeof window.rkBoardModules.register !== "function") return;

  var MAX_CHANNELS = 16;
  var MAX_MESSAGES = 60;
  var MAX_QUICK_REPLIES = 12;

  function normalizeStyle(raw) {
    var s = raw != null ? String(raw).trim().toLowerCase() : "";
    if (s === "terminal" || s === "radio" || s === "chat") return s;
    return "chat";
  }

  function normalizeLevel(raw) {
    var s = raw != null ? String(raw).trim().toLowerCase() : "";
    if (s === "error" || s === "err" || s === "danger" || s === "crit" || s === "critical") return "error";
    if (s === "warn" || s === "warning" || s === "alert") return "warn";
    if (s === "ok" || s === "success" || s === "pass") return "ok";
    return "info";
  }

  function isHiddenItem(obj) {
    return !!(obj && typeof obj === "object" && (obj.hiddenOnly === true || obj.hidden === true));
  }

  function isChineseUi(api) {
    var lbl = api.label("fillReply", "") + api.label("replyPlaceholder", "");
    return /[\u4e00-\u9fff]/.test(lbl);
  }

  function defaultReplyTemplate(api) {
    return isChineseUi(api) ? "回复[{{channel}}]：{{text}}" : "Reply [{{channel}}]: {{text}}";
  }

  function defaultEmptyText(style, api) {
    var zh = isChineseUi(api);
    if (style === "terminal") return zh ? "> 空闲 — 暂无终端日志" : "> IDLE — NO LOG ENTRIES";
    if (style === "radio") return zh ? "— 静默 · 暂无通联记录 —" : "— STATIC · NO TRANSMISSIONS —";
    return zh ? "暂无消息记录。" : "No messages yet.";
  }

  function defaultChannelName(style, api) {
    if (style === "terminal") return "tty0";
    if (style === "radio") return "CH-01";
    return isChineseUi(api) ? "主频道" : "General";
  }

  function truncate(str, maxLen) {
    var s = str != null ? String(str).replace(/\s+/g, " ").trim() : "";
    if (s.length <= maxLen) return s;
    return s.slice(0, Math.max(1, maxLen - 1)) + "…";
  }

  function initialsOf(name) {
    var s = name != null ? String(name).trim() : "";
    if (!s) return "•";
    if (/^[\x20-\x7e]+$/.test(s)) {
      var parts = s.split(/[\s_-]+/).filter(Boolean);
      if (parts.length >= 2) return (parts[0].charAt(0) + parts[1].charAt(0)).toUpperCase();
      return s.slice(0, 2).toUpperCase();
    }
    return s.slice(0, 1);
  }

  function formatReply(template, channel, text, ctx, api) {
    var tpl = template ? String(template) : defaultReplyTemplate(api);
    var chName = channel ? (channel.name || channel.id || "") : "";
    var chId = channel ? (channel.id || "") : "";
    var chFreq = channel ? (channel.freq || "") : "";
    return tpl.replace(/\{\{\s*([\w.$:-]+)\s*\}\}/g, function (_, key) {
      if (key === "channel") return chName;
      if (key === "channelId") return chId;
      if (key === "freq") return chFreq;
      if (key === "text") return text;
      var v = api.scope(ctx, key);
      if (v == null) return "";
      return typeof v === "object" ? JSON.stringify(v) : String(v);
    });
  }

  function resolveStyle(node, ctx, api) {
    var raw = node.variant != null ? node.variant : node.style;
    var resolved = typeof raw === "string" ? api.interp(raw, ctx) : raw;
    return normalizeStyle(resolved);
  }

  function isChannelUnread(ch, api) {
    if (!ch || !(ch.unread > 0)) return false;
    var seenCount = api.uiGet("seen:" + ch.id, -1);
    if (typeof seenCount === "number" && seenCount >= 0 && ch.messages.length <= seenCount) {
      return false;
    }
    return true;
  }

  function normalizeMessages(rawList, node, ctx, api, reveal) {
    if (!Array.isArray(rawList)) return [];
    var out = [];
    for (var i = 0; i < rawList.length; i++) {
      var m = rawList[i];
      if (m == null) continue;
      if (typeof m !== "object") {
        var plainText = String(m).trim();
        if (plainText) {
          out.push({
            from: "",
            side: "in",
            self: false,
            system: false,
            text: plainText,
            time: "",
            level: "info",
            explicitLevel: false,
            read: undefined,
            avatar: "",
            icon: "",
            color: "",
            entityId: "",
            hidden: false
          });
        }
        continue;
      }
      if (!reveal && isHiddenItem(m)) continue;
      var entityId = m.entityId != null ? String(m.entityId).trim() : "";
      var ent = entityId ? api.getEntity(entityId) : null;
      var fromRaw = m.from != null ? m.from
        : (m.sender != null ? m.sender
        : (m.callsign != null ? m.callsign
        : (m.author != null ? m.author : (ent && ent.name ? ent.name : ""))));
      var textRaw = m.text != null ? m.text
        : (m.body != null ? m.body
        : (m.content != null ? m.content
        : (m.message != null ? m.message : "")));
      var sideRaw = m.side != null ? String(m.side).trim().toLowerCase() : "";
      var isSelf = m.self === true || sideRaw === "out" || sideRaw === "right" || sideRaw === "self";
      var isSys = m.system === true || sideRaw === "system" || sideRaw === "sys";
      var rawLvl = m.level != null ? m.level : m.severity;
      out.push({
        from: fromRaw != null ? String(fromRaw) : "",
        side: isSys ? "system" : (isSelf ? "out" : "in"),
        self: isSelf,
        system: isSys,
        text: textRaw != null ? String(textRaw) : "",
        time: m.time != null ? String(m.time) : (m.ts != null ? String(m.ts) : ""),
        level: normalizeLevel(rawLvl),
        explicitLevel: rawLvl != null && String(rawLvl).trim() !== "",
        read: typeof m.read === "boolean" ? m.read : undefined,
        avatar: m.avatar != null ? String(m.avatar) : (ent && ent.avatar ? String(ent.avatar) : ""),
        icon: m.icon != null ? String(m.icon) : (ent && ent.icon ? String(ent.icon) : ""),
        color: m.color != null ? String(m.color) : (ent && ent.color ? String(ent.color) : ""),
        entityId: entityId,
        hidden: isHiddenItem(m)
      });
    }
    var limit = Math.max(1, Math.min(MAX_MESSAGES, Math.floor(api.num(node.maxMessages, 40))));
    if (out.length > limit) out = out.slice(out.length - limit);
    return out;
  }

  function normalizeQuickReplies(rawList, ctx, api) {
    if (!Array.isArray(rawList)) return [];
    var out = [];
    for (var i = 0; i < rawList.length && out.length < MAX_QUICK_REPLIES; i++) {
      var qr = rawList[i];
      if (qr == null) continue;
      if (typeof qr === "string") {
        var s = qr.trim();
        if (s) out.push({ label: s, text: s, directFill: "" });
      } else if (typeof qr === "object") {
        var lbl = qr.label != null ? String(qr.label).trim() : (qr.text != null ? String(qr.text).trim() : "");
        var txt = qr.text != null ? String(qr.text).trim() : lbl;
        var direct = qr.fill != null ? api.interp(String(qr.fill), ctx).trim() : "";
        if (!lbl && direct) lbl = direct;
        if (lbl && (txt || direct)) {
          out.push({ label: lbl, text: txt, directFill: direct });
        }
      }
    }
    return out;
  }

  function resolveChannels(node, ctx, api, style) {
    var reveal = api.isRevealHidden();
    var hasChannelsSource = node.channelsBind != null || Array.isArray(node.channels);
    var rawChannels = node.channelsBind != null ? api.scope(ctx, node.channelsBind) : node.channels;
    var rawNodeQrs = node.quickRepliesBind != null ? api.scope(ctx, node.quickRepliesBind) : node.quickReplies;
    var nodeQrs = Array.isArray(rawNodeQrs) ? rawNodeQrs : [];
    var channels = [];

    if (Array.isArray(rawChannels) && rawChannels.length > 0) {
      for (var i = 0; i < rawChannels.length && channels.length < MAX_CHANNELS; i++) {
        var ch = rawChannels[i];
        if (!ch || typeof ch !== "object") continue;
        if (!reveal && isHiddenItem(ch)) continue;
        var chId = ch.id != null && String(ch.id).trim() ? String(ch.id).trim() : ("ch-" + i);
        var chName = ch.name != null ? String(ch.name)
          : (ch.title != null ? String(ch.title)
          : (ch.label != null ? String(ch.label) : chId));
        var rawMsgs = Array.isArray(ch.messages) ? ch.messages : (Array.isArray(ch.logs) ? ch.logs : []);
        var rawQrs = Array.isArray(ch.quickReplies) ? ch.quickReplies : nodeQrs;
        channels.push({
          id: chId,
          name: chName,
          freq: ch.freq != null ? String(ch.freq) : (ch.frequency != null ? String(ch.frequency) : ""),
          status: ch.status != null ? String(ch.status) : "",
          signal: ch.signal != null ? api.num(ch.signal, 3) : (node.signal != null ? api.num(node.signal, 3) : 3),
          unread: Math.max(0, Math.floor(api.num(ch.unread, 0))),
          hidden: isHiddenItem(ch),
          messages: normalizeMessages(rawMsgs, node, ctx, api, reveal),
          quickReplies: normalizeQuickReplies(rawQrs, ctx, api),
          replyTemplate: ch.replyTemplate != null ? String(ch.replyTemplate) : (node.replyTemplate != null ? String(node.replyTemplate) : ""),
          synthetic: false
        });
      }
      return channels;
    }

    var hasMessagesSource = node.messagesBind != null || Array.isArray(node.messages);
    if (hasMessagesSource || !hasChannelsSource) {
      var rawSingle = node.messagesBind != null ? api.scope(ctx, node.messagesBind) : node.messages;
      var msgs = normalizeMessages(Array.isArray(rawSingle) ? rawSingle : [], node, ctx, api, reveal);
      var qrs = normalizeQuickReplies(nodeQrs, ctx, api);
      if (msgs.length > 0 || qrs.length > 0 || node.freq || node.channelName || node.title || hasMessagesSource) {
        channels.push({
          id: node.channelId != null && String(node.channelId).trim() ? String(node.channelId).trim() : "default",
          name: node.channelName ? api.interp(node.channelName, ctx)
            : (node.title ? api.interp(node.title, ctx) : defaultChannelName(style, api)),
          freq: node.freq ? api.interp(node.freq, ctx) : "",
          status: node.status ? api.interp(node.status, ctx) : "",
          signal: node.signal != null ? api.num(node.signal, 3) : 3,
          unread: Math.max(0, Math.floor(api.num(node.unread, 0))),
          hidden: false,
          messages: msgs,
          quickReplies: qrs,
          replyTemplate: node.replyTemplate != null ? String(node.replyTemplate) : "",
          synthetic: true
        });
      }
    }

    return channels;
  }

  function pickActiveChannel(channels, api) {
    if (!channels.length) return null;
    var savedId = api.uiGet("channel", null);
    if (savedId != null) {
      for (var i = 0; i < channels.length; i++) {
        if (channels[i].id === savedId) return channels[i];
      }
    }
    return channels[0];
  }

  function renderSignalSvg(strength, api) {
    var clamped = Math.max(0, Math.min(4, Math.round(api.num(strength, 3))));
    var activeColor = clamped <= 1 ? "var(--rk-danger)"
      : (clamped === 2 ? "var(--rk-warn)" : "var(--rk-ok)");
    var svg = api.svgEl("svg", {
      "class": "rk-msg-signal-svg",
      viewBox: "0 0 20 14",
      width: 20,
      height: 14,
      role: "img",
      "aria-label": "Signal " + clamped + "/4"
    });
    var heights = [4, 7, 10, 13];
    for (var i = 0; i < 4; i++) {
      var h = heights[i];
      svg.appendChild(api.svgEl("rect", {
        x: 1 + i * 5,
        y: 14 - h,
        width: 3,
        height: h,
        rx: 1,
        fill: i < clamped ? activeColor : "var(--rk-surface-highest)"
      }));
    }
    return svg;
  }

  function clearNode(node) {
    if (typeof node.replaceChildren === "function") {
      node.replaceChildren();
    } else {
      while (node.firstChild) node.removeChild(node.firstChild);
      node.textContent = "";
    }
  }

  function renderAvatar(msg, api) {
    var safeColor = api.safeCss(msg.color);
    var box = api.el("span", "rk-msg-avatar");
    if (safeColor) box.style.borderColor = safeColor;

    function fillFallback(shouldClear) {
      if (shouldClear) clearNode(box);
      if (msg.icon && msg.icon.indexOf("/") >= 0) {
        var svg = api.renderIcon(msg.icon, { size: 14, color: safeColor });
        if (svg) {
          box.appendChild(svg);
          return;
        }
      }
      if (msg.icon) {
        box.textContent = msg.icon.slice(0, 2);
        return;
      }
      box.textContent = initialsOf(msg.from);
      if (safeColor) box.style.color = safeColor;
    }

    var imgUrl = msg.avatar ? api.imageSrc(msg.avatar, null) : null;
    if (imgUrl) {
      var img = api.el("img");
      img.src = imgUrl;
      img.alt = "";
      img.onerror = function () { fillFallback(true); };
      box.appendChild(img);
    } else {
      fillFallback(false);
    }

    if (msg.entityId) {
      box.classList.add("clickable");
      box.setAttribute("data-rk-nodrag", "1");
      box.addEventListener("click", function (ev) {
        ev.stopPropagation();
        api.openEntityCard(msg.entityId);
      });
    }
    return box;
  }

  function renderChatStream(listEl, ch, api) {
    for (var i = 0; i < ch.messages.length; i++) {
      var msg = ch.messages[i];
      if (msg.system) {
        var sys = api.el("div", "rk-msg-sys" + (msg.hidden ? " rk-msg-hidden-item" : ""), msg.text);
        listEl.appendChild(sys);
        continue;
      }
      var isOut = msg.side === "out";
      var row = api.el("div", "rk-msg-row " + (isOut ? "out" : "in") + (msg.hidden ? " rk-msg-hidden-item" : ""));
      if (!isOut) row.appendChild(renderAvatar(msg, api));

      var col = api.el("div", "rk-msg-col");
      if (!isOut && msg.from) {
        var sender = api.el("div", "rk-msg-sender", msg.from);
        if (msg.entityId) {
          sender.classList.add("clickable");
          sender.setAttribute("data-rk-nodrag", "1");
          (function (eid) {
            sender.addEventListener("click", function (ev) {
              ev.stopPropagation();
              api.openEntityCard(eid);
            });
          })(msg.entityId);
        }
        col.appendChild(sender);
      }

      var bubble = api.el("div", "rk-msg-bubble");
      bubble.appendChild(api.el("div", "rk-msg-text", msg.text));
      if (msg.time || isOut) {
        var meta = api.el("div", "rk-msg-meta");
        if (msg.time) meta.appendChild(api.el("span", "rk-msg-time rk-num", msg.time));
        if (isOut) {
          var isRead = msg.read !== false;
          meta.appendChild(api.el("span", "rk-msg-ticks" + (isRead ? " read" : " sent"), isRead ? "✓✓" : "✓"));
        }
        bubble.appendChild(meta);
      }
      col.appendChild(bubble);
      row.appendChild(col);
      listEl.appendChild(row);
    }
  }

  function renderTerminalStream(listEl, ch, api) {
    for (var i = 0; i < ch.messages.length; i++) {
      var msg = ch.messages[i];
      var line = api.el("div", "rk-msg-term-line rk-msg-lvl-" + msg.level + (msg.side === "out" ? " out" : "") + (msg.hidden ? " rk-msg-hidden-item" : ""));
      line.appendChild(api.el("span", "rk-msg-prompt", ">"));
      if (msg.time) line.appendChild(api.el("span", "rk-msg-term-time rk-num", "[" + msg.time + "]"));
      if (msg.explicitLevel && msg.level !== "info") {
        line.appendChild(api.el("span", "rk-msg-term-lvl", "[" + msg.level.toUpperCase() + "]"));
      }
      if (msg.from) line.appendChild(api.el("span", "rk-msg-term-from", msg.from + ":"));
      line.appendChild(api.el("span", "rk-msg-term-text", msg.text));
      listEl.appendChild(line);
    }
  }

  function renderRadioStream(listEl, ch, api) {
    for (var i = 0; i < ch.messages.length; i++) {
      var msg = ch.messages[i];
      var line = api.el("div", "rk-msg-radio-line" + (msg.side === "out" ? " out" : "") + (msg.explicitLevel ? " rk-msg-lvl-" + msg.level : "") + (msg.hidden ? " rk-msg-hidden-item" : ""));
      var head = api.el("div", "rk-msg-radio-meta");
      var csText = msg.from ? ("[" + msg.from + "]") : (msg.side === "out" ? "[TX]" : "[RX]");
      var cs = api.el("span", "rk-msg-callsign", csText);
      var safeColor = api.safeCss(msg.color);
      if (safeColor) cs.style.color = safeColor;
      head.appendChild(cs);
      if (msg.time) head.appendChild(api.el("span", "rk-msg-radio-time rk-num", msg.time));
      line.appendChild(head);
      line.appendChild(api.el("div", "rk-msg-radio-text", msg.text));
      listEl.appendChild(line);
    }
  }

  function renderStyleHeader(style, ch, api) {
    if (style === "terminal") {
      var th = api.el("div", "rk-msg-term-head");
      var dots = api.el("span", "rk-msg-term-dots");
      dots.appendChild(api.el("span", "rk-msg-term-dot red"));
      dots.appendChild(api.el("span", "rk-msg-term-dot amber"));
      var statusLower = (ch.status || "").toLowerCase();
      var liveDotCls = "rk-msg-term-dot";
      if (statusLower.indexOf("err") >= 0 || statusLower.indexOf("off") >= 0 || statusLower.indexOf("fail") >= 0) liveDotCls += " red";
      else if (statusLower.indexOf("warn") >= 0 || statusLower.indexOf("busy") >= 0 || statusLower.indexOf("idle") >= 0) liveDotCls += " amber";
      else liveDotCls += " green";
      dots.appendChild(api.el("span", liveDotCls));
      th.appendChild(dots);
      th.appendChild(api.el("span", "rk-msg-term-title rk-ellipsis", ch.name || "tty0"));
      var rightMeta = ch.status || ch.freq || "LIVE";
      th.appendChild(api.el("span", "rk-msg-term-meta", rightMeta));
      return th;
    }

    if (style === "radio") {
      var rh = api.el("div", "rk-msg-radio-head");
      var ident = api.el("div", "rk-msg-radio-ident");
      var freqText = ch.freq && ch.name && ch.freq.indexOf(ch.name) < 0
        ? (ch.name + " · " + ch.freq)
        : (ch.freq || ch.name || "CH-01");
      ident.appendChild(api.el("span", "rk-msg-radio-freq rk-ellipsis", freqText));
      if (ch.status) ident.appendChild(api.el("span", "rk-msg-radio-status", ch.status));
      rh.appendChild(ident);
      var sigWrap = api.el("span", "rk-msg-signal");
      sigWrap.appendChild(renderSignalSvg(ch.signal, api));
      rh.appendChild(sigWrap);
      return rh;
    }

    return null;
  }

  function renderMessenger(node, ctx, path, api) {
    var style = resolveStyle(node, ctx, api);

    // Fast lightweight placeholder during dock extraction; extractDock computes the summary chip.
    if (api.isExtractingDock()) {
      return api.el("div", "rk-mod-messenger rk-msg rk-msg-" + style);
    }

    var mode = api.getMode();
    var interactiveMode = mode !== "dock" && mode !== "background";
    var channels = resolveChannels(node, ctx, api, style);
    var activeCh = pickActiveChannel(channels, api);

    var root = api.el(
      "div",
      "rk-mod-messenger rk-msg rk-msg-" + style +
        (mode === "tray" ? " rk-msg-tray" : "") +
        (node.compact ? " rk-msg-compact" : "")
    );

    // Channel selector strip (multi-channel or explicit channel entries)
    var showTabs = channels.length > 1 || (channels.length === 1 && !channels[0].synthetic);
    if (showTabs) {
      var tabs = api.el("div", "rk-msg-tabs");
      tabs.setAttribute("data-rk-nodrag", "1");
      for (var i = 0; i < channels.length; i++) {
        (function (ch) {
          var isOn = activeCh && ch.id === activeCh.id;
          var unread = isChannelUnread(ch, api);
          var tab = api.el("button", "rk-msg-tab rk-mod-msg-ch" + (isOn ? " on" : "") + (unread ? " has-unread" : "") + (ch.hidden ? " rk-msg-hidden-item" : ""));
          tab.type = "button";
          tab.setAttribute("data-rk-nodrag", "1");
          tab.appendChild(api.el("span", "rk-msg-tab-name", ch.name));
          if (unread) {
            tab.appendChild(api.el("span", "rk-msg-unread rk-num", ch.unread > 99 ? "99+" : String(ch.unread)));
          }
          tab.addEventListener("click", function (ev) {
            ev.stopPropagation();
            api.uiSet("seen:" + ch.id, ch.messages.length, false);
            api.uiSet("channel", ch.id, true);
          });
          tabs.appendChild(tab);
        })(channels[i]);
      }
      root.appendChild(tabs);
    }

    var emptyTxt = node.emptyText ? api.interp(node.emptyText, ctx) : defaultEmptyText(style, api);
    if (!activeCh) {
      root.appendChild(api.el("div", "rk-msg-empty", emptyTxt));
      return root;
    }

    var frame = api.el("div", "rk-msg-frame");
    var header = renderStyleHeader(style, activeCh, api);
    if (header) frame.appendChild(header);

    var listEl = api.el("div", "rk-msg-list");
    if (!activeCh.messages.length) {
      listEl.appendChild(api.el("div", "rk-msg-empty", emptyTxt));
    } else if (style === "terminal") {
      renderTerminalStream(listEl, activeCh, api);
    } else if (style === "radio") {
      renderRadioStream(listEl, activeCh, api);
    } else {
      renderChatStream(listEl, activeCh, api);
    }
    frame.appendChild(listEl);
    root.appendChild(frame);

    var replyTpl = activeCh.replyTemplate || (node.replyTemplate != null ? String(node.replyTemplate) : "");

    // Quick reply chips (strictly fill-only)
    if (interactiveMode && activeCh.quickReplies.length > 0) {
      var qrs = api.el("div", "rk-msg-qrs");
      qrs.setAttribute("data-rk-nodrag", "1");
      for (var q = 0; q < activeCh.quickReplies.length; q++) {
        (function (qr) {
          var chip = api.el("button", "rk-msg-qr rk-mod-msg-qr", qr.label);
          chip.type = "button";
          chip.setAttribute("data-rk-nodrag", "1");
          chip.addEventListener("click", function (ev) {
            ev.stopPropagation();
            var filled = qr.directFill
              ? qr.directFill
              : formatReply(replyTpl, activeCh, qr.text, ctx, api);
            api.fillText(filled);
          });
          qrs.appendChild(chip);
        })(activeCh.quickReplies[q]);
      }
      root.appendChild(qrs);
    }

    // Compact reply input bar with draft persistence across re-renders (Ruling P1-6)
    if (interactiveMode && node.allowInput !== false) {
      var draftKey = "draft:" + activeCh.id;
      var bar = api.el("div", "rk-msg-input-bar");
      bar.setAttribute("data-rk-nodrag", "1");

      var input = api.el("input", "rk-msg-input rk-mod-msg-input");
      input.type = "text";
      input.setAttribute("data-rk-nodrag", "1");
      input.placeholder = (node.placeholder ? api.interp(node.placeholder, ctx) : "") || api.label("replyPlaceholder", "Type a reply…");
      var savedDraft = api.uiGet(draftKey, "");
      if (savedDraft) input.value = String(savedDraft);

      function submitDraft() {
        var raw = (input.value || "").trim();
        if (!raw) return;
        var formatted = formatReply(replyTpl, activeCh, raw, ctx, api);
        api.fillText(formatted);
        input.value = "";
        api.uiSet(draftKey, "", false);
        if (isChannelUnread(activeCh, api)) {
          api.uiSet("seen:" + activeCh.id, activeCh.messages.length, true);
        }
      }

      input.addEventListener("input", function () {
        api.uiSet(draftKey, input.value, false);
      });
      input.addEventListener("click", function (ev) {
        ev.stopPropagation();
      });
      input.addEventListener("keydown", function (ev) {
        if (ev.key === "Enter" || ev.keyCode === 13) {
          ev.preventDefault();
          ev.stopPropagation();
          submitDraft();
        }
      });

      var sendBtn = api.el("button", "rk-msg-send rk-mod-msg-send", api.label("fillReply", "Fill"));
      sendBtn.type = "button";
      sendBtn.setAttribute("data-rk-nodrag", "1");
      sendBtn.addEventListener("click", function (ev) {
        ev.stopPropagation();
        submitDraft();
      });

      bar.appendChild(input);
      bar.appendChild(sendBtn);
      root.appendChild(bar);
    }

    return root;
  }

  function extractDock(node, ctx, elNode, api) {
    var style = resolveStyle(node, ctx, api);
    var channels = resolveChannels(node, ctx, api, style);
    if (!channels.length) return null;

    var unreadChannels = [];
    for (var i = 0; i < channels.length; i++) {
      if (isChannelUnread(channels[i], api)) unreadChannels.push(channels[i]);
    }
    var hasUnread = unreadChannels.length > 0;

    var featured = null;
    if (hasUnread) {
      // Pick the latest unread channel (last unread with messages, else last unread)
      for (var u = unreadChannels.length - 1; u >= 0; u--) {
        if (unreadChannels[u].messages.length > 0) { featured = unreadChannels[u]; break; }
      }
      if (!featured) featured = unreadChannels[unreadChannels.length - 1];
    } else {
      featured = pickActiveChannel(channels, api) || channels[0];
    }

    var lastMsg = featured.messages.length ? featured.messages[featured.messages.length - 1] : null;
    var prefix = !featured.synthetic && featured.name
      ? featured.name
      : ((lastMsg && lastMsg.from) ? lastMsg.from : (featured.name || featured.freq || ""));
    var snippet = lastMsg ? truncate(lastMsg.text, 24) : (featured.freq || featured.name || "");
    var chipText = (lastMsg && prefix && snippet)
      ? truncate(prefix + ": " + snippet, 36)
      : truncate(snippet || prefix, 36);

    if (!chipText) return null;
    return {
      kind: "chip",
      text: chipText,
      dot: hasUnread,
      color: hasUnread ? "var(--rk-danger)" : undefined
    };
  }

  function diffPaths(node, ctx, api) {
    var out = [];
    if (!node || typeof node !== "object") return out;
    if (node.channelsBind) {
      out.push(node.channelsBind);
      var raw = api.scope(ctx, node.channelsBind);
      if (Array.isArray(raw)) {
        var lim = Math.min(raw.length, MAX_CHANNELS);
        for (var i = 0; i < lim; i++) {
          out.push(node.channelsBind + "." + i + ".messages");
          out.push(node.channelsBind + "." + i + ".unread");
        }
      }
    }
    if (node.messagesBind) out.push(node.messagesBind);
    if (node.quickRepliesBind) out.push(node.quickRepliesBind);
    return out;
  }

  window.rkBoardModules.register({
    id: "messenger",
    apiVersion: 1,
    interactiveSelectors: [
      ".rk-mod-msg-ch",
      ".rk-mod-msg-qr",
      ".rk-mod-msg-input",
      ".rk-mod-msg-send",
      ".rk-msg-tab",
      ".rk-msg-qr",
      ".rk-msg-input",
      ".rk-msg-send"
    ],
    types: {
      messenger: {
        render: renderMessenger,
        extractDock: extractDock,
        isWide: function (n) { return !!(n && n.wide); },
        diffPaths: diffPaths
      }
    }
  });
})();
