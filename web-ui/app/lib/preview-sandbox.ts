/**
 * Workbench preview of model-written HTML / SVG.
 *
 * The page runs in a sandboxed iframe WITHOUT `allow-same-origin`: it gets an opaque
 * origin, so its requests are cross-site to this app (the SameSite=Strict session
 * cookie is never attached and the server rejects the `null` Origin). Everything a
 * demo page needs still works: CDN scripts and styles, web fonts, remote images,
 * fetch, forms, alert/confirm, links opening a new tab, downloads.
 *
 * The host hydrates each preview before user scripts run. It controls the storage
 * key and accepts updates only from the corresponding opaque frame.
 */
export const PREVIEW_IFRAME_SANDBOX =
  "allow-scripts allow-forms allow-modals allow-popups allow-popups-to-escape-sandbox allow-downloads";

const DOCTYPE_PATTERN = /^\s*<!doctype\b[^>]*>/i;

const storageNames = ["localStorage", "sessionStorage"] as const;
type PreviewStorage = Partial<Record<(typeof storageNames)[number], [string, string][]>>;

function storageScript(initial: PreviewStorage) {
  const data = JSON.stringify(initial).replace(/</g, "\\u003c");
  return `<script>
try { window.localStorage; } catch (_) {
  const initial = ${data};
  for (const name of ["localStorage", "sessionStorage"]) {
    const items = new Map(initial[name]);
    const save = () => window.parent?.postMessage({ type: "preview-storage", name, entries: [...items] }, "*");
    const storage = {
      get length() { return items.size; },
      key: (index) => [...items.keys()][index] ?? null,
      getItem: (key) => items.get(String(key)) ?? null,
      setItem(key, value) { items.set(String(key), String(value)); save(); },
      removeItem(key) { if (items.delete(String(key))) save(); },
      clear() { items.clear(); save(); },
    };
    Object.defineProperty(window, name, { value: storage, configurable: true });
  }
}
</script>`;
}

export function mountCodePreview(frame: HTMLIFrameElement, language: string, code: string, storageId: string) {
  const key = `rikkihub:preview:${storageId}`;
  const initial: PreviewStorage = {};
  if (storageId) {
    for (const name of storageNames) {
      try {
        initial[name] = JSON.parse(window[name].getItem(key) ?? "[]");
      } catch {
        // Storage may be unavailable in a private browsing session.
      }
    }
  }
  function save(event: MessageEvent) {
    if (event.source !== frame.contentWindow || event.origin !== "null" || event.data?.type !== "preview-storage") return;
    const { name, entries } = event.data;
    if (name !== "localStorage" && name !== "sessionStorage") return;
    if (!Array.isArray(entries) || !entries.every(entry => Array.isArray(entry) &&
      entry.length === 2 && typeof entry[0] === "string" && typeof entry[1] === "string")) return;
    try {
      const storage = name === "localStorage" ? window.localStorage : window.sessionStorage;
      if (entries.length) storage.setItem(key, JSON.stringify(entries));
      else storage.removeItem(key);
    } catch {
      // The frame keeps its live state when the browser quota is exhausted.
    }
  }
  if (storageId) window.addEventListener("message", save);
  frame.srcdoc = buildCodePreviewSrcDoc(language, code, initial) ?? "";
  return () => window.removeEventListener("message", save);
}

const SVG_PREVIEW_STYLE = `<style>
  html, body { margin: 0; padding: 0; background: #ffffff; }
  body { display: flex; align-items: flex-start; justify-content: center; padding: 16px; box-sizing: border-box; min-height: 100vh; }
  svg { max-width: 100%; height: auto; }
</style>`;

/** Preview document: our prelude first, then the user's markup exactly as written (minus its doctype). */
export function buildPreviewDoc(content: string, headExtras = "", initial: PreviewStorage = {}): string {
  return `<!doctype html><head>${storageScript(initial)}${headExtras}</head>${content.replace(DOCTYPE_PATTERN, "")}`;
}

/**
 * iframe `srcDoc` for a code block, or null when the language has no preview.
 * Mermaid is rendered by `mermaid-renderer` (it bundles its own runtime).
 */
export function buildCodePreviewSrcDoc(normalizedLanguage: string, code: string, initial: PreviewStorage = {}): string | null {
  switch (normalizedLanguage) {
    case "html":
      return buildPreviewDoc(code, "", initial);
    case "svg":
      return buildPreviewDoc(code, SVG_PREVIEW_STYLE, initial);
    default:
      return null;
  }
}
