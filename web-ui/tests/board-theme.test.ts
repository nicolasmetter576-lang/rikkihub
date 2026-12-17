import assert from "node:assert/strict";
import { test } from "node:test";
import {
  buildFallbackHostBoardVars,
  isSafeBoardCssKey,
  isSafeBoardCssValue,
  parseHexColor,
  resolveBoardDockHeightPx,
  resolveBoardSurfaceBg,
  resolveBoardThemeVars,
  resolveDockVars,
  type BoardSkinDto,
} from "../app/lib/board-theme";

test("isSafeBoardCssKey and isSafeBoardCssValue enforce BoardSafeCss parity", () => {
  assert.equal(isSafeBoardCssKey("--rk-accent"), true);
  assert.equal(isSafeBoardCssKey("--rk-panel-alpha"), true);
  assert.equal(isSafeBoardCssKey("--rk-is-dark"), false);
  assert.equal(isSafeBoardCssKey("--rk-is-amoled"), false);
  assert.equal(isSafeBoardCssKey("--rk-dock-lines"), false);
  assert.equal(isSafeBoardCssKey("--rk-dock-cap"), false);
  assert.equal(isSafeBoardCssKey("--rk-dock-style"), false);
  assert.equal(isSafeBoardCssKey("--other-var"), false);

  assert.equal(isSafeBoardCssValue("#1A2B3C"), true);
  assert.equal(isSafeBoardCssValue("14px"), true);
  assert.equal(isSafeBoardCssValue("linear-gradient(135deg, #111, #222)"), true);
  assert.equal(isSafeBoardCssValue("url(https://evil.example/x.png)"), false);
  assert.equal(isSafeBoardCssValue("expression(alert(1))"), false);
  assert.equal(isSafeBoardCssValue("oklch(0.5 0.1 200 / 0.5)"), false);
  assert.equal(isSafeBoardCssValue("@import url(foo)"), false);
});

test("resolveBoardThemeVars merges 4 tiers and enforces AMOLED_STRONG guardrails", () => {
  const base = buildFallbackHostBoardVars(true, true);
  const skin: BoardSkinDto = {
    id: "skin.parchment",
    inheritHostColors: false,
    shared: {
      "--rk-radius": "12px",
      "--rk-is-dark": "0", // reserved: must be ignored
      "--rk-surface-pattern": "linear-gradient(90deg, #111, #222)",
    },
    modes: {
      light: { "--rk-bg": "#FAF5E8", "--rk-surface": "#F2EAD5" },
      dark: { "--rk-bg": "#1F1B16", "--rk-surface": "#28231C", "--rk-accent": "#D4A373" },
      amoled: { "--rk-border": "#332C24" },
    },
    amoledStrongOverrides: { "--rk-accent": "#E8C08B" },
  };

  const darkResolved = resolveBoardThemeVars(base, skin, "DARK", {
    accent: "#FF8800",
    radius: 18,
    vars: { "--rk-border": "#444444", "--rk-is-amoled": "99" },
  });
  assert.equal(darkResolved.vars["--rk-bg"], "#1F1B16");
  assert.equal(darkResolved.vars["--rk-accent"], "#FF8800");
  assert.equal(darkResolved.vars["--rk-radius"], "18px");
  assert.equal(darkResolved.vars["--rk-border"], "#444444");
  assert.equal(darkResolved.vars["--rk-is-dark"], "1");
  assert.equal(darkResolved.vars["--rk-is-amoled"], "0");

  const amoledStrong = resolveBoardThemeVars(base, skin, "AMOLED_STRONG", {});
  assert.equal(amoledStrong.vars["--rk-bg"], "#000000");
  assert.equal(amoledStrong.vars["--rk-surface"], "#000000");
  assert.equal(amoledStrong.vars["--rk-panel-alpha"], "100%");
  assert.equal(amoledStrong.vars["--rk-surface-pattern"], "none");
  assert.equal(amoledStrong.vars["--rk-accent"], "#E8C08B");
  assert.equal(amoledStrong.vars["--rk-is-amoled"], "2");
});

test("resolveBoardSurfaceBg respects inheritHostColors and polarity", () => {
  const darkBase = buildFallbackHostBoardVars(true, false);
  const inherited = resolveBoardThemeVars(darkBase, null, "DARK", {});
  assert.equal(resolveBoardSurfaceBg(inherited, "--rk-bg", true), undefined);

  const customSkin: BoardSkinDto = {
    id: "skin.custom",
    inheritHostColors: false,
    shared: {},
    modes: { dark: { "--rk-bg": "#161922", "--rk-surface": "#FAFAFA" } },
    amoledStrongOverrides: {},
  };
  const resolved = resolveBoardThemeVars(darkBase, customSkin, "DARK", {});
  assert.equal(resolveBoardSurfaceBg(resolved, "--rk-bg", true), "#161922");
  // Light surface on dark host is rejected to protect contrast.
  assert.equal(resolveBoardSurfaceBg(resolved, "--rk-surface", true), undefined);
});

test("resolveDockVars and resolveBoardDockHeightPx match BoardDockLayout bounds", () => {
  const base = buildFallbackHostBoardVars(false, false);
  const dockVars = resolveDockVars(
    base,
    { dockMaxLines: 2, dockMaxHeightDp: 160, dockStyle: "glass" },
    900,
  );
  assert.equal(dockVars["--rk-dock-lines"], "2");
  assert.equal(dockVars["--rk-dock-cap"], "160px");
  assert.equal(dockVars["--rk-dock-style"], "glass");

  // Empty dock with zero pending frames falls back to null (handle).
  assert.equal(
    resolveBoardDockHeightPx({
      settings: { dockMaxLines: 2, dockMaxHeightDp: 160, dockStyle: "card" },
      theme: {},
      availableHeightPx: 900,
      measuredHeightPx: 0,
      requestedHeightPx: null,
      hasContent: false,
      pendingFrames: 0,
      hasCustomDockContent: false,
    }),
    null,
  );

  // Clamps to 30% of available viewport height.
  assert.equal(
    resolveBoardDockHeightPx({
      settings: { dockMaxLines: 0, dockMaxHeightDp: 220, dockStyle: "card" },
      theme: { dockHeight: "200dp" },
      availableHeightPx: 400, // 30% = 120
      measuredHeightPx: 180,
      requestedHeightPx: null,
      hasContent: true,
      pendingFrames: 0,
      hasCustomDockContent: true,
    }),
    120,
  );

  assert.deepEqual(parseHexColor("#abc"), { r: 170, g: 187, b: 204, a: 255 });
});
