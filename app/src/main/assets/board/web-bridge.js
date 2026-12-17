/*
 * Web host bridge for RikkiHub board runtime.
 * Loaded ONLY by /api/board/runtime/ before board.js (never by Android WebView or offline exports).
 * Installs window.RkBoardHost and dispatches strictly same-origin, instance-scoped parent commands.
 */
(function () {
  "use strict";

  var BRIDGE_KEY = "__rkBoardBridge";
  var targetOrigin = (window.location && window.location.origin && window.location.origin !== "null")
    ? window.location.origin
    : "";
  var hash = String((window.location && window.location.hash) || "");
  var match = /instance=([A-Za-z0-9_-]{1,80})/.exec(hash);
  var instanceId = match ? match[1] : "";

  function postToParent(payload) {
    if (!window.parent || window.parent === window || !targetOrigin || !instanceId) return false;
    try {
      window.parent.postMessage(payload, targetOrigin);
      return true;
    } catch (e) {
      return false;
    }
  }

  window.RkBoardHost = Object.freeze({
    web: true,
    post: function (token, json) {
      if (typeof token !== "string" || !token || typeof json !== "string") return false;
      if (json.length > 160 * 1024 || (json.length * 3 > 160 * 1024 && new TextEncoder().encode(json).length > 160 * 1024)) {
        return false;
      }
      return postToParent({
        __rkBoardBridge: "event",
        instanceId: instanceId,
        token: token,
        json: json
      });
    }
  });

  window.addEventListener("message", function (e) {
    if (!targetOrigin || !instanceId) return;
    if (e.source !== window.parent || e.origin !== targetOrigin) return;
    var d = e.data;
    if (!d || typeof d !== "object" || d[BRIDGE_KEY] !== "cmd" || d.instanceId !== instanceId) return;
    try {
      switch (d.op) {
        case "loadIcons":
          if (window.rkBoardIcons && typeof window.rkBoardIcons.loadPacks === "function" && d.packs && typeof d.packs === "object") {
            window.rkBoardIcons.loadPacks(d.packs);
          }
          break;
        case "render":
          if (window.rkBoard && typeof window.rkBoard.render === "function" && d.payload && typeof d.payload === "object") {
            window.rkBoard.render(d.payload);
          }
          break;
        case "setPaused":
          if (window.rkBoard && typeof window.rkBoard.setPaused === "function") {
            window.rkBoard.setPaused(!!d.value);
          }
          break;
        case "setUpdating":
          if (window.rkBoard && typeof window.rkBoard.setUpdating === "function") {
            window.rkBoard.setUpdating(!!d.value);
          }
          break;
        case "focusEntity":
          if (window.rkBoard && typeof window.rkBoard.focusEntity === "function" && typeof d.entityId === "string") {
            window.rkBoard.focusEntity(d.entityId);
          }
          break;
        case "openMapTarget":
          if (window.rkBoard && typeof window.rkBoard.openMapTarget === "function") {
            window.rkBoard.openMapTarget(
              typeof d.panelId === "string" ? d.panelId : "",
              typeof d.layerId === "string" ? d.layerId : ""
            );
          }
          break;
        case "startMapEdit":
          if (window.rkBoard && typeof d.panelId === "string" && typeof d.nodePath === "string" && typeof d.layerId === "string") {
            window.rkBoard.startMapEdit(d.panelId, d.nodePath, d.layerId);
          }
          break;
        case "handleMapEditorBack":
          if (window.rkBoard) window.rkBoard.handleMapEditorBack();
          break;
        case "onMapSaveResult":
          if (window.rkBoard && d.result && typeof d.result === "object") {
            window.rkBoard.onMapSaveResult(d.result);
          }
          break;
        case "showPanel":
          if (window.rkBoard && typeof window.rkBoard.showPanel === "function" && typeof d.panelId === "string") {
            window.rkBoard.showPanel(d.panelId);
          }
          break;
        default:
          break;
      }
    } catch (err) {
      // Isolate runtime command errors so bridge remains alive
    }
  });

  window.addEventListener("keydown", function (e) {
    if (e.key === "Escape" && !e.defaultPrevented && window.rkBoard && window.rkBoard.handleMapEditorBack()) {
      e.preventDefault();
    }
  });

  var bootedSent = false;
  function notifyBooted() {
    if (bootedSent) return;
    bootedSent = true;
    postToParent({
      __rkBoardBridge: "booted",
      instanceId: instanceId
    });
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", notifyBooted);
  } else {
    notifyBooted();
  }
  window.addEventListener("load", notifyBooted);
})();
