/**
 * 聊天里模型写的 Markdown/HTML 图片引用工作区文件：`![图](/workspace/out.png)`、`/tmp/plot.png`、
 * `out.png`（相对工作目录）。App 端同一套规则（WorkspaceImageRefs.kt）；这里把它们换成
 * `GET /api/workspaces/{id}/rootfs-file`，由后端按模型看到的路径与「仅此目录」取图。
 * 会话 cookie 随同源 <img> 请求携带，URL 里不放凭据。
 */

export type WorkspaceImageContext = {
  workspaceId: string;
  /** 会话被限定在 FILES 下的这个目录（相对路径）；null = 没限定。 */
  scope: string | null;
  /** 相对引用的基准目录（guest 路径）。 */
  cwd: string;
};

const WORKSPACE_ROOT = "/workspace";

const ALLOWED_SCHEMELESS_GUEST_PREFIXES = [
  "/workspace/",
  "/skills/",
  "/builtin_skills/",
  "/upload/",
  "/tool_outputs/",
  "/subagent_runs/",
  "/device/",
  "/tmp/",
  "/var/tmp/",
] as const;

const ROOT_MOUNT_DIRECTORIES: ReadonlySet<string> = new Set([
  "/workspace",
  "/skills",
  "/builtin_skills",
  "/upload",
  "/tool_outputs",
  "/subagent_runs",
  "/device",
  "/tmp",
  "/var/tmp",
]);

const RESERVED_GUEST_PATHS = ["/.rikkihub-url-open", "/.rikkihub-ws", "/.rikkihub-agy"] as const;

const WORKSPACE_LINK_HASH_PREFIX = "#rikkihub-file:";

/** 相对引用必须像图片：`![](notes)` 更可能是笔误而不是文件。 */
export const RELATIVE_IMAGE_EXTENSIONS: ReadonlySet<string> = new Set([
  "png",
  "jpg",
  "jpeg",
  "gif",
  "webp",
  "bmp",
  "avif",
  "heic",
  "heif",
  "svg",
]);

const SCHEME = /^[A-Za-z][A-Za-z0-9+.-]*:/;
const FRAGMENT_LINE_REGEX = /^[Ll]?([0-9]+)(?:[Cc][0-9]+)?(?:-[Ll]?([0-9]+)(?:[Cc][0-9]+)?)?$/;
const QUERY_LINE_REGEX = /(?:^|&)line=([0-9]+)(?:&|$)/;
const COLON_LINE_REGEX = /^(.+?):([0-9]+)(?::[0-9]+)?(?:-[Ll]?([0-9]+)(?::[0-9]+)?)?$/;

export type WorkspaceLinkRef = {
  guestPath: string;
  fallbackPath?: string;
  startLine?: number;
  endLine?: number;
};

function hasControlOrBackslash(value: string): boolean {
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code < 0x20 || code === 0x5c) return true;
  }
  return false;
}

export function unwrapLinkTarget(raw: string): string {
  const trimmed = raw.trim();
  if (trimmed.startsWith("<") && trimmed.endsWith(">") && trimmed.length >= 2) {
    return trimmed.slice(1, -1).trim();
  }
  return trimmed;
}

export function stripLocalFileScheme(raw: string): string | null {
  if (!/^file:\/\//i.test(raw)) return null;
  const after = raw.slice("file://".length);
  if (after.startsWith("/")) return after;
  if (/^localhost\//i.test(after)) return after.slice("localhost".length);
  return null;
}

function isReservedGuestPath(normalized: string): boolean {
  if (normalized === "/.freehand" || normalized.startsWith("/.freehand/")) return true;
  return RESERVED_GUEST_PATHS.some(
    (reserved) => normalized === reserved || normalized.startsWith(`${reserved}/`),
  );
}

/** 与 WorkspaceFilesScope.normalize 同规则：返回相对 FILES 的目录，根目录为 null，非法返回 undefined。 */
function normalizeScope(raw: string | null | undefined): string | null | undefined {
  if (raw == null) return null;
  if (raw.includes("\u0000") || raw.includes("\\")) return undefined;
  let value = raw.trim();
  if (value.startsWith("/")) {
    if (value !== WORKSPACE_ROOT && !value.startsWith(`${WORKSPACE_ROOT}/`)) return undefined;
    value = value.slice(WORKSPACE_ROOT.length);
  }
  const segments = value.split("/").filter((segment) => segment !== "" && segment !== ".");
  if (segments.includes("..")) return undefined;
  return segments.length > 0 ? segments.join("/") : null;
}

/**
 * 当前会话里图片引用的解析环境；助手没绑工作区或工作目录不可用时为 null
 * （不可用时不放宽，和模型自己的文件工具一样）。
 */
export function workspaceImageContext(
  workspaceId: string | null | undefined,
  workspaceCwd: string | null | undefined,
  scoped: boolean,
): WorkspaceImageContext | null {
  if (!workspaceId) return null;
  const directory = normalizeScope(workspaceCwd);
  if (directory === undefined) return null;
  return {
    workspaceId,
    scope: scoped ? directory : null,
    cwd: directory ? `${WORKSPACE_ROOT}/${directory}` : WORKSPACE_ROOT,
  };
}

/** UTF-8 百分号解码：连续的合法转义一起解，格式坏的保持原样；`+` 不是空格。 */
export function percentDecode(value: string): string {
  if (!value.includes("%")) return value;
  return value.replace(/(?:%[0-9A-Fa-f]{2})+/g, (run) => {
    try {
      return decodeURIComponent(run);
    } catch {
      return run;
    }
  });
}

/** 把消息里的图片地址换成模型文件工具认得的绝对 guest 路径；不是工作区文件引用则返回 null。 */
export function workspaceImageGuestPath(reference: string, cwd: string): string | null {
  let value = unwrapLinkTarget(reference);
  if (value === "" || hasControlOrBackslash(value)) {
    return null;
  }
  const localFile = stripLocalFileScheme(value);
  if (localFile !== null) {
    value = localFile;
  } else if (value.startsWith("//") || value.startsWith("#") || SCHEME.test(value)) {
    return null;
  }

  const cut = value.search(/[?#]/);
  if (cut >= 0) value = value.slice(0, cut);
  value = percentDecode(value);
  if (value === "" || hasControlOrBackslash(value)) return null;

  const absolute = value.startsWith("/");
  if (!absolute) {
    const dot = value.lastIndexOf(".");
    const extension = dot >= 0 ? value.slice(dot + 1).toLowerCase() : "";
    if (!RELATIVE_IMAGE_EXTENSIONS.has(extension)) return null;
  }
  const segments = (absolute ? value : `${cwd}/${value}`)
    .split("/")
    .filter((segment) => segment !== "" && segment !== ".");
  if (segments.length === 0 || segments.includes("..")) return null;
  const normalized = `/${segments.join("/")}`;
  if (isReservedGuestPath(normalized)) return null;
  return normalized;
}

export function workspaceImageUrl(context: WorkspaceImageContext, guestPath: string): string {
  const params = new URLSearchParams({ path: guestPath });
  if (context.scope) params.set("scope", context.scope);
  return `/api/workspaces/${encodeURIComponent(context.workspaceId)}/rootfs-file?${params.toString()}`;
}

/** 图片 src 的改写：只动 <img>，解析不出工作区引用的原样放过（远程图、data: 图、站内路径）。 */
export function workspaceImageSrc(context: WorkspaceImageContext, src: string): string {
  // 站内接口（附件、其它工作区预览）自己就是完整地址
  if (src.startsWith("/api/")) return src;
  const guestPath = workspaceImageGuestPath(src, context.cwd);
  if (guestPath) return workspaceImageUrl(context, guestPath);
  if (/^file:/i.test(unwrapLinkTarget(src))) return "";
  return src;
}

function parsePositiveLineInt(raw: string | undefined): number | null {
  if (!raw) return null;
  const num = Number(raw);
  if (!Number.isSafeInteger(num) || num < 1 || num > 1_000_000_000) return null;
  return num;
}

function parseLinePair(startRaw: string | undefined, endRaw?: string): { startLine: number; endLine: number } | null {
  const start = parsePositiveLineInt(startRaw);
  if (start === null) return null;
  if (endRaw !== undefined && endRaw !== "") {
    const end = parsePositiveLineInt(endRaw);
    if (end === null) return null;
    return { startLine: start, endLine: Math.max(start, end) };
  }
  return { startLine: start, endLine: start };
}

function normalizeGuestFilePath(path: string, cwd: string): string | null {
  let combined: string;
  if (path.startsWith("/")) {
    combined = path;
  } else if (path.startsWith("./")) {
    combined = `${cwd}/${path.slice(2)}`;
  } else {
    return null;
  }
  const rawSegments = combined.split("/");
  if (rawSegments.includes("..")) return null;
  const segments = rawSegments.filter((s) => s !== "" && s !== ".");
  if (segments.length === 0) return null;
  const normalized = `/${segments.join("/")}`;
  if (ROOT_MOUNT_DIRECTORIES.has(normalized) || isReservedGuestPath(normalized)) return null;
  return normalized;
}

export function extractFreehandExchangePath(raw: string): string | null {
  let value = unwrapLinkTarget(raw);
  if (value === "" || hasControlOrBackslash(value)) return null;
  if (/^file:/i.test(value)) {
    const stripped = stripLocalFileScheme(value);
    if (stripped === null) return null;
    value = stripped;
  } else if (SCHEME.test(value)) {
    return null;
  }
  const cut = value.search(/[?#]/);
  if (cut >= 0) value = value.slice(0, cut);
  const decoded = percentDecode(value);
  if (hasControlOrBackslash(decoded)) return null;
  const rawSegments = decoded.split("/");
  if (rawSegments.includes("..")) return null;
  const segments = rawSegments.filter((s) => s !== "" && s !== ".");
  if (segments.length === 0) return null;
  const normalized = `/${segments.join("/")}`;
  return normalized === "/.freehand" || normalized.startsWith("/.freehand/") ? normalized : null;
}

export function looksLikeWorkspacePath(raw: string): boolean {
  let value = unwrapLinkTarget(raw);
  if (value === "" || hasControlOrBackslash(value)) return false;
  if (/^file:/i.test(value)) {
    const stripped = stripLocalFileScheme(value);
    if (stripped === null) return false;
    value = stripped;
  } else if (SCHEME.test(value)) {
    return false;
  }
  const cut = value.search(/[?#]/);
  if (cut >= 0) value = value.slice(0, cut);
  const decoded = percentDecode(value);
  if (decoded === "" || hasControlOrBackslash(decoded)) return false;
  return (
    decoded === WORKSPACE_ROOT ||
    decoded.startsWith("./") ||
    ALLOWED_SCHEMELESS_GUEST_PREFIXES.some((prefix) => decoded.startsWith(prefix))
  );
}

export function parseWorkspaceLinkRef(reference: string, cwd: string): WorkspaceLinkRef | null {
  let value = unwrapLinkTarget(reference);
  if (value === "" || value.startsWith("//") || value.startsWith("#") || hasControlOrBackslash(value)) {
    return null;
  }
  const isFileScheme = /^file:/i.test(value);
  if (isFileScheme) {
    const stripped = stripLocalFileScheme(value);
    if (stripped === null) return null;
    value = stripped;
  } else if (SCHEME.test(value)) {
    return null;
  }

  const hashIdx = value.indexOf("#");
  const fragment = hashIdx >= 0 ? value.slice(hashIdx + 1) : null;
  if (hashIdx >= 0) value = value.slice(0, hashIdx);

  const queryIdx = value.indexOf("?");
  const query = queryIdx >= 0 ? value.slice(queryIdx + 1) : null;
  if (queryIdx >= 0) value = value.slice(0, queryIdx);

  let anchorLines: { startLine: number; endLine: number } | null = null;
  if (fragment && fragment.trim() !== "") {
    const match = FRAGMENT_LINE_REGEX.exec(fragment.trim());
    if (match) anchorLines = parseLinePair(match[1], match[2]);
  }
  if (!anchorLines && query) {
    const qMatch = QUERY_LINE_REGEX.exec(query);
    if (qMatch) anchorLines = parseLinePair(qMatch[1]);
  }

  const decoded = percentDecode(value);
  if (decoded === "" || hasControlOrBackslash(decoded)) return null;

  if (!isFileScheme) {
    const allowed =
      decoded.startsWith("./") ||
      ALLOWED_SCHEMELESS_GUEST_PREFIXES.some((prefix) => decoded.startsWith(prefix));
    if (!allowed) return null;
  }

  if (!anchorLines) {
    const colonMatch = COLON_LINE_REGEX.exec(decoded);
    if (colonMatch) {
      const colonLines = parseLinePair(colonMatch[2], colonMatch[3]);
      if (colonLines) {
        const primary = normalizeGuestFilePath(colonMatch[1]!, cwd);
        if (primary) {
          const literal = normalizeGuestFilePath(decoded, cwd);
          return {
            guestPath: primary,
            ...(literal && literal !== primary ? { fallbackPath: literal } : {}),
            startLine: colonLines.startLine,
            endLine: colonLines.endLine,
          };
        }
      }
    }
  }

  const normalized = normalizeGuestFilePath(decoded, cwd);
  if (!normalized) return null;
  return {
    guestPath: normalized,
    ...(anchorLines ? { startLine: anchorLines.startLine, endLine: anchorLines.endLine } : {}),
  };
}

export function encodeWorkspaceLinkHash(rawHref: string): string {
  return `${WORKSPACE_LINK_HASH_PREFIX}${encodeURIComponent(rawHref)}`;
}

export function decodeWorkspaceLinkHash(href: string | undefined): string | null {
  if (!href || !href.startsWith(WORKSPACE_LINK_HASH_PREFIX)) return null;
  const payload = href.slice(WORKSPACE_LINK_HASH_PREFIX.length);
  try {
    return decodeURIComponent(payload);
  } catch {
    return null;
  }
}

export function workspacePreviewApiUrl(
  context: { workspaceId: string; scope: string | null },
  guestPath: string,
  options?: { fallbackPath?: string | null; raw?: boolean },
): string {
  const params = new URLSearchParams({ path: guestPath });
  if (options?.fallbackPath) params.set("fallbackPath", options.fallbackPath);
  if (context.scope) params.set("scope", context.scope);
  if (options?.raw) params.set("raw", "1");
  return `/api/workspaces/${encodeURIComponent(context.workspaceId)}/rootfs-preview?${params.toString()}`;
}

export function parentGuestDirectory(guestPath: string): string {
  const idx = guestPath.lastIndexOf("/");
  return idx > 0 ? guestPath.slice(0, idx) : WORKSPACE_ROOT;
}
