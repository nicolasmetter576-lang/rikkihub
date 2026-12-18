export type BoardThemeMode = "LIGHT" | "DARK" | "AMOLED" | "AMOLED_STRONG";

export interface BoardSkinModes {
  light?: Record<string, string>;
  dark?: Record<string, string>;
  amoled?: Record<string, string>;
}

export interface BoardSkinDto {
  id: string;
  inheritHostColors: boolean;
  shared: Record<string, string>;
  modes: BoardSkinModes;
  amoledStrongOverrides: Record<string, string>;
}

export interface ResolvedBoardThemeVars {
  vars: Record<string, string>;
  skinId: string;
  inheritHostColors: boolean;
}

export interface BoardDockSettingsInput {
  dockMaxLines: number;
  dockMaxHeightDp: number;
  dockStyle: string;
}

const MAX_CSS_LEN = 512;
const ALLOWED_CSS_CHARS = /^[#A-Za-z0-9_\s.,%()+-]+$/;
const CSS_VAR_KEY = /^--rk-[a-z0-9-]+$/;
const HEX_COLOR = /^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/;
const SURFACE_IMAGE = /^url\(\s*(["']?)https?:\/\/[^\s"'()<>\\{};]+\1\s*\)$/i;
const FORBIDDEN_CSS_TOKENS = [
  "url(",
  "expression(",
  "image-set(",
  "cross-fade(",
  "backdrop-filter",
  "-webkit-backdrop-filter",
  "@import",
];

export const DEFAULT_BOARD_SKIN_ID = "skin.native_modern";

export const RESERVED_BOARD_HOST_VARS = new Set<string>([
  "--rk-is-dark",
  "--rk-is-amoled",
  "--rk-dock-lines",
  "--rk-dock-cap",
  "--rk-dock-style",
]);

export const DOCK_MIN_HEIGHT_PX = 26;
export const DOCK_MAX_HEIGHT_PX = 220;
export const DOCK_MAX_SCREEN_RATIO = 0.3;

export function isSafeBoardCssKey(key: string): boolean {
  return CSS_VAR_KEY.test(key) && !RESERVED_BOARD_HOST_VARS.has(key);
}

export function isSafeBoardCssValue(value: string | null | undefined, key?: string): boolean {
  if (typeof value !== "string") return false;
  const trimmed = value.trim();
  if (key === "--rk-surface-pattern" && SURFACE_IMAGE.test(trimmed)) return true;
  if (!trimmed || trimmed.length > MAX_CSS_LEN) return false;
  if (!ALLOWED_CSS_CHARS.test(trimmed)) return false;
  const normalized = trimmed.toLowerCase().replace(/\s+/g, "");
  return !FORBIDDEN_CSS_TOKENS.some((token) => normalized.includes(token));
}

export function sanitizeBoardCssValue(value: string | null | undefined, key?: string): string | null {
  if (typeof value !== "string") return null;
  const trimmed = value.trim();
  return isSafeBoardCssValue(trimmed, key) ? trimmed : null;
}

export interface RgbaColor {
  r: number;
  g: number;
  b: number;
  a: number;
}

export function parseHexColor(value: string | null | undefined): RgbaColor | null {
  if (typeof value !== "string") return null;
  const s = value.trim();
  if (!HEX_COLOR.test(s)) return null;
  const hex = s.slice(1);
  if (hex.length === 3) {
    return {
      r: parseInt(hex[0], 16) * 17,
      g: parseInt(hex[1], 16) * 17,
      b: parseInt(hex[2], 16) * 17,
      a: 255,
    };
  }
  if (hex.length === 6) {
    return {
      r: parseInt(hex.slice(0, 2), 16),
      g: parseInt(hex.slice(2, 4), 16),
      b: parseInt(hex.slice(4, 6), 16),
      a: 255,
    };
  }
  if (hex.length === 8) {
    return {
      r: parseInt(hex.slice(0, 2), 16),
      g: parseInt(hex.slice(2, 4), 16),
      b: parseInt(hex.slice(4, 6), 16),
      a: parseInt(hex.slice(6, 8), 16),
    };
  }
  return null;
}

export function rgbToHex(r: number, g: number, b: number): string {
  const clamp = (n: number) => Math.max(0, Math.min(255, Math.round(n)));
  return (
    "#" +
    [clamp(r), clamp(g), clamp(b)]
      .map((channel) => channel.toString(16).padStart(2, "0"))
      .join("")
      .toUpperCase()
  );
}

export function hexLuminance(hex: string): number | null {
  const parsed = parseHexColor(hex);
  if (!parsed) return null;
  const toLinear = (v: number) => {
    const s = v / 255;
    return s <= 0.03928 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
  };
  return 0.2126 * toLinear(parsed.r) + 0.7152 * toLinear(parsed.g) + 0.0722 * toLinear(parsed.b);
}

export function blendHexColors(baseHex: string, targetHex: string, weight: number): string {
  const a = parseHexColor(baseHex);
  const b = parseHexColor(targetHex);
  if (!a || !b) return baseHex;
  const t = Math.max(0, Math.min(1, weight));
  return rgbToHex(
    a.r + (b.r - a.r) * t,
    a.g + (b.g - a.g) * t,
    a.b + (b.b - a.b) * t,
  );
}

let probeCanvasCtx: CanvasRenderingContext2D | null | undefined;

function getProbeContext(): CanvasRenderingContext2D | null {
  if (probeCanvasCtx !== undefined) return probeCanvasCtx;
  if (typeof document === "undefined") {
    probeCanvasCtx = null;
    return null;
  }
  try {
    const canvas = document.createElement("canvas");
    canvas.width = 1;
    canvas.height = 1;
    probeCanvasCtx = canvas.getContext("2d", { willReadFrequently: true });
  } catch {
    probeCanvasCtx = null;
  }
  return probeCanvasCtx;
}

/**
 * Resolves any browser-supported CSS color value (including oklch/lab/hsl/var) into `#RRGGBB`
 * so `board.js:safeCss()` (which rejects `/` in modern color notation) always accepts it.
 */
export function resolveCssColorToHex(rawColor: string, fallback: string): string {
  const trimmed = rawColor.trim();
  if (!trimmed) return fallback;
  const direct = parseHexColor(trimmed);
  if (direct) return rgbToHex(direct.r, direct.g, direct.b);
  const ctx = getProbeContext();
  if (!ctx) return fallback;
  try {
    // Sentinel reset detects unparseable color strings because canvas ignores invalid fillStyle assignments.
    ctx.fillStyle = "#010203";
    ctx.clearRect(0, 0, 1, 1);
    ctx.fillStyle = trimmed;
    const assigned = ctx.fillStyle;
    if (assigned === "#010203" && trimmed.toLowerCase() !== "#010203") {
      return fallback;
    }
    ctx.fillRect(0, 0, 1, 1);
    const data = ctx.getImageData(0, 0, 1, 1).data;
    if (data[3] === 0) return fallback;
    return rgbToHex(data[0], data[1], data[2]);
  } catch {
    return fallback;
  }
}

export function buildFallbackHostBoardVars(isDark: boolean, isAmoled: boolean): Record<string, string> {
  if (isDark && isAmoled) {
    return {
      "--rk-bg": "#000000",
      "--rk-surface-low": "#000000",
      "--rk-surface": "#000000",
      "--rk-surface-2": "#0D0D0F",
      "--rk-surface-highest": "#1A1A1E",
      "--rk-fg": "#F4F4F5",
      "--rk-muted": "#A1A1AA",
      "--rk-border": "#27272A",
      "--rk-accent": "#E4E4E7",
      "--rk-accent-2": "#3F3F46",
      "--rk-accent-3": "#60A5FA",
      "--rk-accent-soft": "#27272A",
      "--rk-on-accent": "#18181B",
      "--rk-ok": "#34D399",
      "--rk-warn": "#FBBF24",
      "--rk-info": "#60A5FA",
      "--rk-danger": "#F87171",
      "--rk-is-dark": "1",
    };
  }
  if (isDark) {
    return {
      "--rk-bg": "#18181B",
      "--rk-surface-low": "#1E1E22",
      "--rk-surface": "#242429",
      "--rk-surface-2": "#2C2C33",
      "--rk-surface-highest": "#36363F",
      "--rk-fg": "#FAFAFA",
      "--rk-muted": "#A1A1AA",
      "--rk-border": "#3F3F46",
      "--rk-accent": "#E4E4E7",
      "--rk-accent-2": "#3F3F46",
      "--rk-accent-3": "#60A5FA",
      "--rk-accent-soft": "#2E2E35",
      "--rk-on-accent": "#18181B",
      "--rk-ok": "#34D399",
      "--rk-warn": "#FBBF24",
      "--rk-info": "#60A5FA",
      "--rk-danger": "#F87171",
      "--rk-is-dark": "1",
    };
  }
  return {
    "--rk-bg": "#FFFFFF",
    "--rk-surface-low": "#FAFAFA",
    "--rk-surface": "#F4F4F5",
    "--rk-surface-2": "#EBEBEF",
    "--rk-surface-highest": "#E4E4E7",
    "--rk-fg": "#18181B",
    "--rk-muted": "#71717A",
    "--rk-border": "#E4E4E7",
    "--rk-accent": "#18181B",
    "--rk-accent-2": "#E4E4E7",
    "--rk-accent-3": "#1D4ED8",
    "--rk-accent-soft": "#F4F4F5",
    "--rk-on-accent": "#FAFAFA",
    "--rk-ok": "#15803D",
    "--rk-warn": "#B45309",
    "--rk-info": "#1D4ED8",
    "--rk-danger": "#DC2626",
    "--rk-is-dark": "0",
  };
}

/**
 * Probes live `:root` CSS variables (which use `oklch(...)` in `app.css`) and resolves them into
 * the 18 `#RRGGBB` Material-aligned `--rk-*` base tokens expected by `BoardSkinResolver` & `board.js`.
 */
export function readHostBoardBaseVars(isDark: boolean, isAmoled: boolean): Record<string, string> {
  const fallback = buildFallbackHostBoardVars(isDark, isAmoled);
  if (typeof document === "undefined" || typeof getComputedStyle !== "function") {
    return fallback;
  }
  const styles = getComputedStyle(document.documentElement);
  const read = (cssVar: string, fb: string) =>
    resolveCssColorToHex(styles.getPropertyValue(cssVar), fb);

  const bg = isDark && isAmoled ? "#000000" : read("--background", fallback["--rk-bg"]);
  const card = read("--card", fallback["--rk-surface"]);
  const muted = read("--muted", fallback["--rk-surface-2"]);
  const secondary = read("--secondary", fallback["--rk-surface-highest"]);
  const fg = read("--foreground", fallback["--rk-fg"]);
  const mutedFg = read("--muted-foreground", fallback["--rk-muted"]);
  const border = read("--border", fallback["--rk-border"]);
  const primary = read("--primary", fallback["--rk-accent"]);
  const primaryFg = read("--primary-foreground", fallback["--rk-on-accent"]);
  const accent = read("--accent", fallback["--rk-accent-soft"]);
  const chart2 = read("--chart-2", fallback["--rk-accent-3"]);
  const danger = read("--destructive", fallback["--rk-danger"]);

  // Ensure card/surface elevation layers remain subtly distinguishable even when --card === --background.
  const surfaceLow = isDark && isAmoled ? "#000000" : blendHexColors(bg, card === bg ? muted : card, 0.5);
  const surface = isDark && isAmoled ? "#000000" : card === bg ? blendHexColors(bg, muted, 0.72) : card;
  const surface2 = isDark && isAmoled ? "#0D0D0F" : muted === surface ? blendHexColors(surface, fg, isDark ? 0.07 : 0.04) : muted;
  const surfaceHighest = isDark && isAmoled ? "#1A1A1E" : secondary === surface2 ? blendHexColors(surface2, fg, isDark ? 0.09 : 0.06) : secondary;
  const accentSoft = blendHexColors(surface, primary, isDark ? 0.22 : 0.14);

  return {
    "--rk-bg": bg,
    "--rk-surface-low": surfaceLow,
    "--rk-surface": surface,
    "--rk-surface-2": surface2,
    "--rk-surface-highest": surfaceHighest,
    "--rk-fg": fg,
    "--rk-muted": mutedFg,
    "--rk-border": border,
    "--rk-accent": primary,
    "--rk-accent-2": accent,
    "--rk-accent-3": chart2,
    "--rk-accent-soft": accentSoft,
    "--rk-on-accent": primaryFg,
    "--rk-ok": isDark ? "#34D399" : "#15803D",
    "--rk-warn": isDark ? "#FBBF24" : "#B45309",
    "--rk-info": isDark ? "#60A5FA" : "#1D4ED8",
    "--rk-danger": danger,
    "--rk-is-dark": isDark ? "1" : "0",
  };
}

/**
 * Exact 4-tier port of `BoardSkinResolver.resolve(...)`:
 * 1. Host base vars + default extension vars
 * 2. Skin `shared`
 * 3. Skin `modes[light|dark|amoled]` (+ `amoledStrongOverrides` & pure-black guardrails)
 * 4. Board-level overrides (`theme.vars`, `theme.accent`, `theme.radius`)
 * 5. Re-assert reserved host-managed vars (`--rk-is-dark`, `--rk-is-amoled`, `--rk-dock-*`)
 */
export function resolveBoardThemeVars(
  baseVars: Record<string, string>,
  skin: BoardSkinDto | null | undefined,
  mode: BoardThemeMode,
  theme?: Record<string, unknown> | null,
): ResolvedBoardThemeVars {
  const merged: Record<string, string> = { ...baseVars };

  const putIfAbsent = (k: string, v: string) => {
    if (!(k in merged)) merged[k] = v;
  };
  putIfAbsent("--rk-font-display", "var(--rk-font)");
  putIfAbsent("--rk-card-radius", "calc(var(--rk-radius) - 3px)");
  putIfAbsent("--rk-chip-radius", "999px");
  putIfAbsent("--rk-btn-radius", "10px");
  putIfAbsent("--rk-border-width", "1px");
  putIfAbsent("--rk-panel-alpha", "92%");
  putIfAbsent("--rk-surface-pattern", "none");
  putIfAbsent("--rk-surface-pattern-size", "auto");

  const applySafe = (map?: Record<string, string> | null) => {
    if (!map) return;
    for (const [k, v] of Object.entries(map)) {
      if (isSafeBoardCssKey(k)) {
        const clean = sanitizeBoardCssValue(v, k);
        if (clean !== null) merged[k] = clean;
      }
    }
  };

  if (skin) {
    applySafe(skin.shared);
    if (mode === "LIGHT") {
      applySafe(skin.modes?.light);
    } else if (mode === "DARK") {
      applySafe(skin.modes?.dark);
    } else if (mode === "AMOLED") {
      applySafe(skin.modes?.dark);
      applySafe(skin.modes?.amoled);
    } else if (mode === "AMOLED_STRONG") {
      applySafe(skin.modes?.dark);
      applySafe(skin.modes?.amoled);
      applySafe(skin.amoledStrongOverrides);
      merged["--rk-bg"] = "#000000";
      merged["--rk-surface-low"] = "#000000";
      merged["--rk-surface"] = "#000000";
      merged["--rk-surface-2"] = "#000000";
      merged["--rk-panel-alpha"] = "100%";
      merged["--rk-surface-pattern"] = "none";
    }
  } else if (mode === "AMOLED_STRONG") {
    merged["--rk-panel-alpha"] = "100%";
    merged["--rk-hairline"] = "var(--rk-border)";
    merged["--rk-surface-pattern"] = "none";
  }

  if (theme && typeof theme === "object") {
    const themeVars = theme.vars;
    if (themeVars && typeof themeVars === "object" && !Array.isArray(themeVars)) {
      for (const [k, v] of Object.entries(themeVars as Record<string, unknown>)) {
        if (typeof v === "string" && isSafeBoardCssKey(k)) {
          const clean = sanitizeBoardCssValue(v, k);
          if (clean !== null) merged[k] = clean;
        }
      }
    }
    if (typeof theme.accent === "string") {
      const clean = sanitizeBoardCssValue(theme.accent);
      if (clean !== null) merged["--rk-accent"] = clean;
    }
    if (typeof theme.radius === "number" && Number.isFinite(theme.radius)) {
      const clamped = Math.max(0, Math.min(32, Math.round(theme.radius)));
      merged["--rk-radius"] = `${clamped}px`;
    }
  }

  merged["--rk-is-dark"] = mode === "LIGHT" ? "0" : "1";
  merged["--rk-is-amoled"] =
    mode === "AMOLED_STRONG" ? "2" : mode === "AMOLED" ? "1" : "0";
  if (baseVars["--rk-dock-lines"] !== undefined) merged["--rk-dock-lines"] = baseVars["--rk-dock-lines"];
  if (baseVars["--rk-dock-cap"] !== undefined) merged["--rk-dock-cap"] = baseVars["--rk-dock-cap"];
  if (baseVars["--rk-dock-style"] !== undefined) merged["--rk-dock-style"] = baseVars["--rk-dock-style"];

  return {
    vars: merged,
    skinId: skin?.id ?? DEFAULT_BOARD_SKIN_ID,
    inheritHostColors: skin?.inheritHostColors ?? true,
  };
}

export function resolveDockCapPx(dockMaxHeightDp: number, availableHeightPx: number): number {
  if (!Number.isFinite(availableHeightPx) || availableHeightPx <= 0) return 0;
  const screenCap = Math.floor(availableHeightPx * DOCK_MAX_SCREEN_RATIO);
  const userCap = Math.max(DOCK_MIN_HEIGHT_PX, Math.min(DOCK_MAX_HEIGHT_PX, Math.round(dockMaxHeightDp)));
  return Math.min(userCap, DOCK_MAX_HEIGHT_PX, screenCap);
}

export function resolveDockVars(
  baseVars: Record<string, string>,
  settings: BoardDockSettingsInput,
  availableHeightPx: number,
): Record<string, string> {
  const lines = Math.max(0, Math.min(3, Math.round(settings.dockMaxLines)));
  const cap = Math.max(DOCK_MIN_HEIGHT_PX, resolveDockCapPx(settings.dockMaxHeightDp, availableHeightPx));
  const style = (settings.dockStyle || "card").toLowerCase();
  return {
    ...baseVars,
    "--rk-dock-lines": String(lines),
    "--rk-dock-cap": `${cap}px`,
    "--rk-dock-style": style,
  };
}

type DockHeightSpec =
  | { kind: "default" }
  | { kind: "auto" }
  | { kind: "fixed"; px: number };

function parseDockHeightSpec(theme?: Record<string, unknown> | null): DockHeightSpec {
  const raw = theme?.dockHeight;
  if (typeof raw === "number") {
    return raw > 0 && Number.isFinite(raw) ? { kind: "fixed", px: Math.round(raw) } : { kind: "default" };
  }
  if (typeof raw === "string") {
    const text = raw.trim().toLowerCase();
    if (text === "auto") return { kind: "auto" };
    const cleaned = text.replace(/(dp|px)$/, "").trim();
    const parsed = Number(cleaned);
    if (cleaned !== "" && Number.isFinite(parsed) && parsed > 0) {
      return { kind: "fixed", px: Math.round(parsed) };
    }
  }
  return { kind: "default" };
}

export function resolveBoardDockHeightPx(params: {
  settings: BoardDockSettingsInput;
  theme?: Record<string, unknown> | null;
  availableHeightPx: number;
  measuredHeightPx: number;
  requestedHeightPx: number | null;
  hasContent: boolean;
  pendingFrames: number;
  hasCustomDockContent: boolean;
}): number | null {
  const hardMax = resolveDockCapPx(params.settings.dockMaxHeightDp, params.availableHeightPx);
  if (hardMax < DOCK_MIN_HEIGHT_PX) return null;
  if (!params.hasContent && params.pendingFrames <= 0) return null;

  const clamp = (n: number, max: number) => Math.max(DOCK_MIN_HEIGHT_PX, Math.min(max, Math.round(n)));
  const spec = parseDockHeightSpec(params.theme);
  if (spec.kind === "fixed") {
    return clamp(spec.px, hardMax);
  }
  if (params.requestedHeightPx != null && params.requestedHeightPx > 0) {
    return clamp(params.requestedHeightPx, hardMax);
  }
  if (spec.kind === "auto" || params.hasCustomDockContent || params.settings.dockMaxLines <= 0) {
    const natural = params.measuredHeightPx > 0 ? params.measuredHeightPx : 36;
    return clamp(natural, hardMax);
  }
  const lines = Math.max(1, Math.min(3, Math.round(params.settings.dockMaxLines)));
  const legacyCap = Math.min(lines * 22 + 4, hardMax);
  if (legacyCap < DOCK_MIN_HEIGHT_PX) return null;
  const natural = params.measuredHeightPx > 0 ? params.measuredHeightPx : DOCK_MIN_HEIGHT_PX;
  return clamp(natural, legacyCap);
}

/**
 * Matches `ResolvedBoardThemeVars.nativeSurfaceColor`: adopts skin surface color for container
 * chrome only when `inheritHostColors` is false and the color's light/dark polarity agrees with the host.
 */
export function resolveBoardSurfaceBg(
  resolved: ResolvedBoardThemeVars,
  varKey: string,
  hostIsDark: boolean,
): string | undefined {
  if (resolved.inheritHostColors) return undefined;
  const hex = resolved.vars[varKey];
  if (!hex) return undefined;
  const lum = hexLuminance(hex);
  if (lum === null) return undefined;
  return (lum < 0.5) === hostIsDark ? hex : undefined;
}
