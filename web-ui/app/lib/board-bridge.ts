import type { BoardSkinDto } from "./board-theme";

export type BoardMode = "focus" | "tray" | "dock" | "float" | "background";
export type BoardPaneMode = "focus" | "tray" | "dock";
export type BoardBackgroundMode = "HIDDEN" | "AMBIENT";

export interface BoardPanelDto {
  id: string;
  title: string;
  type: "COMPONENT" | "FREE" | string;
  content: string;
  dock: string | null;
  pinned: boolean;
  collapsed: boolean;
  background: boolean;
  bare: boolean;
  dockOnly: boolean;
  tray: boolean;
  presetId: string | null;
  userLocked: boolean;
}

export interface BoardPayloadDto {
  mode: BoardMode;
  boardId: string;
  panelId: string | null;
  revisionId: string | null;
  parentRevisionId: string | null;
  revisionSource: string | null;
  trayView: string;
  revealHidden: boolean;
  ambientEnabled: boolean;
  dice: unknown[];
  panels: BoardPanelDto[];
  state: Record<string, unknown>;
  theme: Record<string, unknown>;
  vars: Record<string, string>;
  labels: Record<string, string>;
  local: Record<string, Record<string, unknown>>;
}

export interface WebBoardSettingsDto {
  revealHidden: boolean;
  allowSend: boolean;
  dockEnabled: boolean;
  dockMaxLines: number;
  dockMaxHeightDp: number;
  dockStyle: "card" | "pill" | "glass" | "bare" | string;
  backgroundMode: BoardBackgroundMode;
  backgroundOpacity: number;
  ambientEnabled: boolean;
  reportInteractions: boolean;
}

export interface WebBoardLayoutDto {
  dockCollapsed: boolean;
  trayView: string | null;
}

export interface WebBoardStatusDto {
  canMaintain: boolean;
  maintaining: boolean;
  stale: boolean;
}

export interface BoardMapTarget {
  panelId: string | null;
  layerId: string;
}

export interface WebBoardEntityMapActionsDto {
  showLocate: boolean;
  childMapTarget: BoardMapTarget | null;
  childMapLayerId?: string | null;
  childMapPanelExplicit?: boolean;
}

export interface WebBoardSnapshotDto {
  id: string;
  name: string;
  kind: string;
  inherited: boolean;
  locked: boolean;
  revisionId: string | null;
  parentRevisionId: string | null;
  revisionSource: string | null;
  updatedAt: number;
  updatedElsewhere: boolean;
  pathFingerprint: string;
  iconRevision: number;
  settings: WebBoardSettingsDto;
  layout: WebBoardLayoutDto;
  status: WebBoardStatusDto;
  payload: BoardPayloadDto;
  skin: BoardSkinDto | null;
  freeAssetNames: string[];
  entityMapActions: Record<string, WebBoardEntityMapActionsDto>;
  mapPanelLayers: Record<string, string[]>;
}

export interface WebBoardEnvelope {
  board: WebBoardSnapshotDto | null;
}

export interface WebBoardIconsResponse {
  revision: number;
  packs: Record<string, unknown>;
}

export interface WebBoardActionResponse {
  status: string;
  revisionId?: string | null;
  message?: string | null;
  requestId?: string | null;
}

export interface BoardLightboxRequest {
  src: string;
  caption: string;
  meta: string;
  entityId: string;
}

export interface BoardMapEditTarget {
  panelId: string;
  nodePath: string;
  layerId: string;
}

export type BoardBridgeMessage =
  | { type: "fill"; text: string }
  | { type: "send"; text: string }
  | { type: "report"; text: string }
  | { type: "copy"; text: string }
  | { type: "openLink"; url: string }
  | { type: "setState"; patch: Record<string, unknown> }
  | { type: "patchItem"; arrayPath: string; rowId: string; field: string; value: unknown }
  | { type: "advanceTurn"; entriesPath: string; activePath: string; roundPath: string | null; delta: number }
  | {
      type: "requestMediaGen";
      slotId: string;
      aspect: string;
      prompt: string;
      styleHint: string;
      targetStatePath: string;
      entityId: string;
    }
  | { type: "local"; panelId: string; key: string; value: unknown }
  | { type: "panelError"; panelId: string; message: string }
  | { type: "pin"; panelId: string; pinned: boolean }
  | { type: "collapse"; panelId: string; collapsed: boolean }
  | { type: "expand"; panelId: string }
  | { type: "height"; px: number }
  | { type: "dockMetrics"; heightDp: number; hasContent: boolean; pendingFrames: number }
  | { type: "requestHeight"; dp: number }
  | { type: "openEntity"; entityId: string; fromPanelId: string | null }
  | { type: "locateEntity"; entityId: string }
  | { type: "openLightbox"; src: string; caption: string; meta: string; entityId: string }
  | { type: "editField"; label: string }
  | ({ type: "openFocusEdit" } & BoardMapEditTarget)
  | {
      type: "mapEditorState";
      panelId: string;
      editorSessionId: string;
      editing: boolean;
      dirty: boolean;
      opening: boolean;
      requestId: string | null;
    }
  | {
      type: "mapEditSave";
      panelId: string;
      editorSessionId: string;
      requestId: string;
      event: Record<string, unknown>;
    }
  | { type: "exportMap"; panelId: string; editorSessionId: string; event: Record<string, unknown> }
  | { type: "enableGm"; panelId: string }
  | { type: "openFocus" }
  | { type: "openTray" }
  | { type: "closeTray" }
  | { type: "ready" }
  | { type: "close" };

export const MAX_BOARD_BRIDGE_BYTES = 160 * 1024;
export const MAX_BOARD_BRIDGE_DEPTH = 32;

const ALLOWED_ASSET_MIME: Record<string, string> = {
  png: "image/png",
  jpg: "image/jpeg",
  jpeg: "image/jpeg",
  webp: "image/webp",
  gif: "image/gif",
  svg: "image/svg+xml",
};

const VALID_ASSET_NAME_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,119}$/;
const SAFE_RASTER_DATA_URI_RE = /^data:image\/(png|jpeg|jpg|webp|gif);base64,[A-Za-z0-9+/=\r\n]+$/i;

export function dockEligiblePanels(panels: readonly BoardPanelDto[]): BoardPanelDto[] {
  return panels.filter(
    (panel) =>
      panel.pinned &&
      (panel.type === "COMPONENT" ||
        Boolean(panel.dock && panel.dock.trim()) ||
        (panel.dockOnly && Boolean(panel.content && panel.content.trim()))),
  );
}

export function hasCustomDockContent(panels: readonly BoardPanelDto[]): boolean {
  return panels.some((panel) => Boolean(panel.dock && panel.dock.trim()) || panel.dockOnly);
}

export function boardAssetMime(name: string): string | null {
  const dot = name.lastIndexOf(".");
  if (dot <= 0 || dot >= name.length - 1) return null;
  const ext = name.slice(dot + 1).toLowerCase();
  return ALLOWED_ASSET_MIME[ext] ?? null;
}

export function isValidBoardAssetName(name: string): boolean {
  const trimmed = name.trim();
  if (!trimmed || trimmed.includes("..") || trimmed.includes("/") || trimmed.includes("\\")) {
    return false;
  }
  return VALID_ASSET_NAME_RE.test(trimmed) && boardAssetMime(trimmed) !== null;
}

export function buildBoardAssetUrl(conversationId: string, boardId: string, name: string): string {
  return `/api/conversations/${encodeURIComponent(conversationId)}/board/assets/${encodeURIComponent(name)}?boardId=${encodeURIComponent(boardId)}`;
}

export function isSafeExternalUrl(raw: string): string | null {
  const trimmed = raw.trim();
  if (!trimmed) return null;
  try {
    const parsed = new URL(trimmed);
    if (parsed.protocol === "http:" || parsed.protocol === "https:") {
      return parsed.href;
    }
    return null;
  } catch {
    return null;
  }
}

export type SafeLightboxSource =
  | { kind: "asset"; name: string; url: string }
  | { kind: "data" | "remote"; url: string };

/**
 * Validates lightbox & dossier image sources, including HTTP(S) images:
 * - `asset:<name>` (valid board image name) -> authenticated same-origin board asset URL
 * - Already-resolved `/api/conversations/{id}/board/assets/{name}...` belonging to current conversation
 * - Raster `data:image/(png|jpeg|jpg|webp|gif);base64,...` ONLY (`data:image/svg+xml` strictly rejected)
 */
export function isSafeLightboxSrc(
  rawSrc: string,
  conversationId: string,
  boardId: string,
): SafeLightboxSource | null {
  const src = rawSrc.trim();
  if (!src) return null;
  if (src.startsWith("asset:")) {
    const name = src.slice("asset:".length).trim();
    if (!isValidBoardAssetName(name)) return null;
    return { kind: "asset", name, url: buildBoardAssetUrl(conversationId, boardId, name) };
  }
  const assetPrefix = `/api/conversations/${encodeURIComponent(conversationId)}/board/assets/`;
  if (src.startsWith(assetPrefix)) {
    const rest = src.slice(assetPrefix.length);
    const [encodedName] = rest.split("?");
    let decodedName = "";
    try {
      decodedName = decodeURIComponent(encodedName);
    } catch {
      return null;
    }
    if (!isValidBoardAssetName(decodedName)) return null;
    return { kind: "asset", name: decodedName, url: buildBoardAssetUrl(conversationId, boardId, decodedName) };
  }
  if (SAFE_RASTER_DATA_URI_RE.test(src)) {
    return { kind: "data", url: src };
  }
  const url = isSafeExternalUrl(src);
  return url ? { kind: "remote", url } : null;
}

export function resolveBoardImageUrl(
  rawSrc: string,
  conversationId: string,
  boardId: string,
): string | null {
  return isSafeLightboxSrc(rawSrc, conversationId, boardId)?.url ?? null;
}

function exceedsJsonDepth(value: unknown, maxDepth: number, depth = 0): boolean {
  if (depth > maxDepth) return true;
  if (value === null || typeof value !== "object") return false;
  if (Array.isArray(value)) {
    for (const item of value) {
      if (exceedsJsonDepth(item, maxDepth, depth + 1)) return true;
    }
    return false;
  }
  for (const v of Object.values(value as Record<string, unknown>)) {
    if (exceedsJsonDepth(v, maxDepth, depth + 1)) return true;
  }
  return false;
}

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

/**
 * Validates and parses a JSON string emitted by `board.js` -> `web-bridge.js`.
 * Enforces the same 160 KB raw UTF-8 byte ceiling and 32 nesting-depth ceiling as Android's `BoardMessage.parse`.
 */
export function parseBoardBridgeMessage(raw: string): BoardBridgeMessage | null {
  if (typeof raw !== "string" || !raw) return null;
  if (new TextEncoder().encode(raw).byteLength > MAX_BOARD_BRIDGE_BYTES) return null;
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return null;
  }
  if (!isPlainRecord(parsed) || exceedsJsonDepth(parsed, MAX_BOARD_BRIDGE_DEPTH)) return null;
  const str = (key: string): string | null =>
    typeof parsed[key] === "string" ? (parsed[key] as string) : null;
  const bool = (key: string): boolean | null =>
    typeof parsed[key] === "boolean" ? (parsed[key] as boolean) : null;
  const num = (key: string): number | null =>
    typeof parsed[key] === "number" && Number.isFinite(parsed[key] as number)
      ? (parsed[key] as number)
      : null;

  const panelId = str("panelId") ?? "";
  switch (str("type")) {
    case "fill": {
      const text = str("text");
      return text && text.trim() ? { type: "fill", text } : null;
    }
    case "send": {
      const text = str("text");
      return text && text.trim() ? { type: "send", text } : null;
    }
    case "report": {
      const text = str("text");
      return text !== null ? { type: "report", text } : null;
    }
    case "copy": {
      const text = str("text");
      return text !== null ? { type: "copy", text } : null;
    }
    case "openLink": {
      const url = str("url");
      return url !== null ? { type: "openLink", url } : null;
    }
    case "setState": {
      const patch = parsed.patch;
      return isPlainRecord(patch) ? { type: "setState", patch } : null;
    }
    case "patchItem": {
      const arrayPath = str("arrayPath")?.trim();
      const rowId = str("rowId")?.trim();
      const field = str("field")?.trim();
      if (!arrayPath || !rowId || !field || !("value" in parsed)) return null;
      return { type: "patchItem", arrayPath, rowId, field, value: parsed.value };
    }
    case "advanceTurn": {
      const entriesPath = str("entriesPath")?.trim();
      const activePath = str("activePath")?.trim();
      if (!entriesPath || !activePath) return null;
      const roundPath = str("roundPath")?.trim() || null;
      const rawDelta = Math.trunc(num("delta") ?? 1);
      if (rawDelta === 0) return null;
      const delta = rawDelta < 0 ? -1 : 1;
      return { type: "advanceTurn", entriesPath, activePath, roundPath, delta };
    }
    case "requestMediaGen": {
      return {
        type: "requestMediaGen",
        slotId: str("slotId")?.trim() ?? "",
        aspect: str("aspect")?.trim() || "16:9",
        prompt: str("prompt")?.trim() ?? "",
        styleHint: str("styleHint")?.trim() ?? "",
        targetStatePath: str("targetStatePath")?.trim() ?? "",
        entityId: str("entityId")?.trim() ?? "",
      };
    }
    case "local": {
      const key = str("key");
      return key ? { type: "local", panelId, key, value: parsed.value ?? null } : null;
    }
    case "panelError": {
      return { type: "panelError", panelId, message: str("message") ?? "" };
    }
    case "pin": {
      const pinned = bool("pinned");
      return panelId && pinned !== null ? { type: "pin", panelId, pinned } : null;
    }
    case "collapse": {
      const collapsed = bool("collapsed");
      return panelId && collapsed !== null ? { type: "collapse", panelId, collapsed } : null;
    }
    case "expand": {
      return panelId ? { type: "expand", panelId } : null;
    }
    case "height": {
      const h = num("height");
      return h !== null ? { type: "height", px: Math.round(h) } : null;
    }
    case "dockMetrics": {
      const heightDp = Math.max(0, Math.round(num("height") ?? 0));
      const hasContent = bool("hasContent") ?? true;
      const pendingFrames = Math.max(0, Math.round(num("pendingFrames") ?? 0));
      return { type: "dockMetrics", heightDp, hasContent, pendingFrames };
    }
    case "requestHeight": {
      const h = num("height");
      return h !== null && h > 0 ? { type: "requestHeight", dp: Math.round(h) } : null;
    }
    case "openEntity": {
      const entityId = str("entityId")?.trim();
      const fromPanelId = str("fromPanelId")?.trim() || str("panelId")?.trim() || null;
      return entityId ? { type: "openEntity", entityId, fromPanelId } : null;
    }
    case "locateEntity": {
      const entityId = str("entityId")?.trim();
      return entityId ? { type: "locateEntity", entityId } : null;
    }
    case "openLightbox": {
      const src = str("src")?.trim();
      if (!src) return null;
      return {
        type: "openLightbox",
        src,
        caption: str("caption")?.trim() ?? "",
        meta: str("meta")?.trim() ?? "",
        entityId: str("entityId")?.trim() ?? "",
      };
    }
    case "editField": {
      const label = str("label")?.trim();
      return label ? { type: "editField", label } : null;
    }
    case "openFocusEdit":
      return panelId ? { type: "openFocusEdit", panelId, nodePath: str("nodePath") ?? "", layerId: str("layerId") ?? "" } : null;
    case "mapEditorState": {
      const editorSessionId = str("editorSessionId");
      const editing = bool("editing");
      if (!panelId || !editorSessionId || editing === null) return null;
      return {
        type: "mapEditorState", panelId, editorSessionId, editing,
        dirty: bool("dirty") ?? false, opening: bool("opening") ?? false,
        requestId: str("requestId") || null,
      };
    }
    case "mapEditSave": {
      const requestId = str("requestId");
      const editorSessionId = str("editorSessionId");
      if (!panelId || !editorSessionId || !requestId) return null;
      return { type: "mapEditSave", panelId, editorSessionId, requestId, event: parsed };
    }
    case "exportMap": {
      const editorSessionId = str("editorSessionId");
      return panelId && editorSessionId && str("content")
        ? { type: "exportMap", panelId, editorSessionId, event: parsed } : null;
    }
    case "enableGm": {
      return { type: "enableGm", panelId };
    }
    case "openFocus":
      return { type: "openFocus" };
    case "openTray":
      return { type: "openTray" };
    case "closeTray":
      return { type: "closeTray" };
    case "ready":
      return { type: "ready" };
    case "close":
      return { type: "close" };
    default:
      return null;
  }
}

/**
 * Mirrors Android's `BoardWebView.kt` frame-owner lifecycle:
 * Keeps the same `frameOwner` across normal appended turns (so FREE panel iframes keep runtime
 * state), and rotates only when switching boards or when the message branch truncates/diverges.
 */
export class BoardFrameOwnerTracker {
  private lastBoardId: string | null = null;
  private lastPathIds: string[] = [];
  private counter = 0;
  private currentOwner = "owner-0";

  resolve(boardId: string, pathIds: readonly string[]): string {
    const boardChanged = this.lastBoardId !== boardId;
    const isPrefixContinuation =
      !boardChanged &&
      pathIds.length >= this.lastPathIds.length &&
      this.lastPathIds.every((id, idx) => pathIds[idx] === id);
    if (boardChanged || !isPrefixContinuation) {
      this.counter += 1;
      this.currentOwner = `${boardId}:${this.counter}`;
    }
    this.lastBoardId = boardId;
    this.lastPathIds = [...pathIds];
    return this.currentOwner;
  }
}

export function arrayBufferToBase64(buffer: ArrayBuffer): string {
  const bytes = new Uint8Array(buffer);
  if (typeof Buffer !== "undefined") {
    return Buffer.from(bytes).toString("base64");
  }
  const CHUNK = 0x8000;
  let binary = "";
  for (let i = 0; i < bytes.length; i += CHUNK) {
    binary += String.fromCharCode(...bytes.subarray(i, i + CHUNK));
  }
  return btoa(binary);
}

/**
 * Bounded LRU cache holding `data:<mime>;base64,...` strings for `FREE` panels' `inlineAssets`.
 * Sandboxed `FREE` panels (`sandbox="allow-scripts"`) have an opaque `null` origin and cannot send
 * `SameSite=Strict` session cookies, so the React host fetches `freeAssetNames` and injects them here.
 */
export class BoardInlineAssetCache {
  private readonly maxEntries: number;
  private readonly maxBytes: number;
  private totalBytes = 0;
  private readonly entries = new Map<string, { dataUri: string; bytes: number }>();

  constructor(maxEntries = 32, maxBytes = 8 * 1024 * 1024) {
    this.maxEntries = maxEntries;
    this.maxBytes = maxBytes;
  }

  private key(boardId: string, name: string): string {
    return `${boardId}\0${name}`;
  }

  get(boardId: string, name: string): string | undefined {
    const k = this.key(boardId, name);
    const entry = this.entries.get(k);
    if (!entry) return undefined;
    // Refresh LRU order.
    this.entries.delete(k);
    this.entries.set(k, entry);
    return entry.dataUri;
  }

  set(boardId: string, name: string, dataUri: string): boolean {
    const bytes = dataUri.length;
    if (bytes > this.maxBytes) return false;
    const k = this.key(boardId, name);
    const existing = this.entries.get(k);
    if (existing) {
      this.totalBytes -= existing.bytes;
      this.entries.delete(k);
    }
    this.entries.set(k, { dataUri, bytes });
    this.totalBytes += bytes;
    while (this.entries.size > this.maxEntries || this.totalBytes > this.maxBytes) {
      const oldestKey = this.entries.keys().next().value;
      if (oldestKey === undefined) break;
      const oldest = this.entries.get(oldestKey);
      if (oldest) this.totalBytes -= oldest.bytes;
      this.entries.delete(oldestKey);
    }
    return true;
  }

  evictBoard(boardId: string): void {
    const prefix = `${boardId}\0`;
    for (const [k, v] of this.entries.entries()) {
      if (k.startsWith(prefix)) {
        this.totalBytes -= v.bytes;
        this.entries.delete(k);
      }
    }
  }

  clear(): void {
    this.entries.clear();
    this.totalBytes = 0;
  }

  get size(): number {
    return this.entries.size;
  }

  get byteLength(): number {
    return this.totalBytes;
  }
}

/**
 * Resolves the child-map navigation target for an entity dossier, applying `fromPanelId`
 * disambiguation when the entity's `childMap` omitted an explicit `panelId` (mirroring Android's
 * `resolveEntityMapActions(..., fromPanelId)`).
 */
export function resolveEntityChildMapTarget(
  actions: WebBoardEntityMapActionsDto | undefined,
  mapPanelLayers: Record<string, string[]>,
  fromPanelId: string | null,
): BoardMapTarget | null {
  if (!actions) return null;
  const base = actions.childMapTarget;
  if (!base) return null;
  if (actions.childMapPanelExplicit || !fromPanelId) return base;
  const layerId = actions.childMapLayerId || base.layerId;
  const layersInSource = mapPanelLayers[fromPanelId];
  if (layersInSource && layersInSource.includes(layerId)) {
    return { panelId: fromPanelId, layerId };
  }
  return base;
}

export function sanitizeDownloadFilename(rawName: string, ext = "png"): string {
  const cleaned = rawName
    .trim()
    .replace(/[^a-zA-Z0-9._\-\u4E00-\u9FFF]+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, 48);
  const safeExt = ext.replace(/[^a-zA-Z0-9]/g, "").toLowerCase() || "png";
  return `${cleaned || "board-image"}.${safeExt}`;
}
