/**
 * Mermaid preview: the diagram source never runs in the app's origin. The local
 * mermaid bundle (fetched once from the same-origin Ktor asset route and cached in
 * memory) and the source (as an escaped JS string literal) go into the same
 * opaque-origin preview iframe as HTML previews, so rendering works offline and any
 * markup a diagram smuggles in stays inside the sandbox.
 */

const MERMAID_RUNTIME_ENDPOINT = "/api/vendor/mermaid.min.js";
const DOCTYPE_PATTERN = /^\s*<!doctype\b[^>]*>/i;

let runtimeTextCache: string | null = null;
let runtimeFetchPromise: Promise<string> | null = null;

/**
 * 把任意图源编成安全内联 JS 字符串字面量：JSON.stringify 之外额外转义
 * < >（防 </script>/<! 之类终结序列）与 U+2028/U+2029。图源从不被当成
 * HTML/脚本解析，只作为 mermaid.render 的文本参数。
 */
export function escapeInlineScriptSource(source: string): string {
  return JSON.stringify(source)
    .replace(/</g, "\\u003c")
    .replace(/>/g, "\\u003e")
    .replace(/\u2028/g, "\\u2028")
    .replace(/\u2029/g, "\\u2029");
}

/**
 * 将运行时脚本源码安全转义以直接内联进 `<script>...</script>`：
 * 1. 将任何 `</script` 闭合前缀转义为等价 JS `<\/script`，杜绝 HTML5 提前闭合脚本块；
 * 2. 若源码含 `<!--`，在末尾追加换行注释 `\n//-->`，确保即便存在未配对 `<!-- ... <script`
 *    触发 HTML5 Script data double-escaped 状态，也会在外层 `</script>` 前重置回正常状态，
 *    同时完全不触碰脚本内部的任何字符串或 `/.../u` 正则字面量。
 */
export function escapeClosingScriptTag(scriptContent: string): string {
  const escaped = scriptContent.replace(/<\/(script)/gi, "<\\/$1");
  return escaped.includes("<!--") ? `${escaped}\n//-->` : escaped;
}

export function getCachedMermaidRuntime(): string | null {
  return runtimeTextCache;
}

export function resetMermaidRuntimeCacheForTests(): void {
  runtimeTextCache = null;
  runtimeFetchPromise = null;
}

export function loadMermaidRuntime(fetcher: typeof fetch = fetch): Promise<string> {
  if (runtimeTextCache !== null) {
    return Promise.resolve(runtimeTextCache);
  }
  if (runtimeFetchPromise !== null) {
    return runtimeFetchPromise;
  }

  runtimeFetchPromise = fetcher(MERMAID_RUNTIME_ENDPOINT, {
    credentials: "same-origin",
  })
    .then(async (response) => {
      if (!response.ok) {
        throw new Error(`Failed to load Mermaid runtime (${response.status})`);
      }
      const contentType = response.headers.get("content-type") ?? "";
      if (!/javascript/i.test(contentType)) {
        throw new Error(`Unexpected Mermaid runtime content-type: ${contentType || "empty"}`);
      }
      const rawRuntime = await response.text();
      const escapedRuntime = escapeClosingScriptTag(rawRuntime);
      runtimeTextCache = escapedRuntime;
      runtimeFetchPromise = null;
      return escapedRuntime;
    })
    .catch((error) => {
      runtimeFetchPromise = null;
      throw error;
    });

  return runtimeFetchPromise;
}

/**
 * 构造 mermaid 预览 iframe 的完整 srcDoc。
 * 文档结构（全部可信节点，图源仅是字符串字面量）：
 *   <!doctype html><head><style>…</style></head>
 *   <body><div id=diagram></div><pre id=error></pre>
 *   <script>已转义的本地 mermaid standalone bundle</script>
 *   <script>bootstrap: initialize(strict) + render(source)</script>
 * errorText 用父侧已本地化的文案前缀，渲染失败时在 frame 内显示。
 */
export function buildMermaidPreviewDoc(
  source: string,
  errorText: string,
  escapedMermaidRuntime: string,
): string {
  const sourceLiteral = escapeInlineScriptSource(source.replace(DOCTYPE_PATTERN, ""));
  const errorLiteral = escapeInlineScriptSource(errorText);
  const bootstrap = `(async () => {
  const el = document.getElementById('diagram');
  const err = document.getElementById('error');
  try {
    mermaid.initialize({
      startOnLoad: false,
      securityLevel: 'strict',
      suppressErrorRendering: true,
    });
    const out = await mermaid.render('mermaid-preview', ${sourceLiteral});
    el.innerHTML = out.svg;
  } catch (e) {
    err.style.display = 'block';
    err.textContent = ${errorLiteral} + '\\n' + (e && e.message ? e.message : String(e));
  }
})();`;
  return (
    `<!doctype html><head>` +
    `<style>` +
    `html,body{margin:0;padding:0;background:#fff}` +
    `body{display:flex;align-items:flex-start;justify-content:center;padding:16px;box-sizing:border-box;min-height:100vh}` +
    `#diagram svg{max-width:100%;height:auto}` +
    `#error{display:none;white-space:pre-wrap;color:#b91c1c;font:12px/1.5 monospace}` +
    `</style></head>` +
    `<body><div id="diagram"></div><pre id="error"></pre>` +
    `<script>${escapedMermaidRuntime}</script>` +
    `<script>${bootstrap}</script>` +
    `</body>`
  );
}
