/**
 * mermaid 预览文档构造与运行时加载（web-ui/app/lib/mermaid-renderer.ts）：
 * 图源只作为转义后的 JS 字符串字面量进入文档，本地运行时脚本经单次安全转义缓存后先于 bootstrap。
 */
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import {
  buildMermaidPreviewDoc,
  escapeClosingScriptTag,
  escapeInlineScriptSource,
  getCachedMermaidRuntime,
  loadMermaidRuntime,
  resetMermaidRuntimeCacheForTests,
} from "../app/lib/mermaid-renderer";

const RUNTIME_STUB = "/* mermaid runtime stub */";
const TEST_DIR = path.dirname(fileURLToPath(import.meta.url));
const ANDROID_MERMAID_ASSET_PATH = path.resolve(
  TEST_DIR,
  "../../app/src/main/assets/html/mermaid.min.js",
);

/**
 * 按 WHATWG HTML5 §13.2.5（Script data / Script data escaped / Script data double-escaped）
 * 状态机扫描完整 HTML 文本中的 `<script>...</script>` 块，返回实际闭合提取出的每个脚本体。
 * 若发生提前闭合或双重转义吞掉外层 `</script>`，返回的块数与内容会直接暴露异常。
 */
function extractHtml5InlineScripts(html: string): string[] {
  const scripts: string[] = [];
  let cursor = 0;

  while (cursor < html.length) {
    const openIdx = html.indexOf("<script>", cursor);
    if (openIdx < 0) {
      break;
    }
    const bodyStart = openIdx + "<script>".length;
    let state: "data" | "escaped" | "double-escaped" = "data";
    let i = bodyStart;
    let closedAt = -1;

    while (i < html.length) {
      if (state === "data") {
        if (html.startsWith("<!--", i)) {
          state = "escaped";
          i += 4;
          continue;
        }
        if (/^<\/script[\t\n\f />]/i.test(html.slice(i, i + 10))) {
          closedAt = i;
          break;
        }
        i += 1;
      } else if (state === "escaped") {
        if (html.startsWith("-->", i)) {
          state = "data";
          i += 3;
          continue;
        }
        if (/^<script[\t\n\f />]/i.test(html.slice(i, i + 9))) {
          state = "double-escaped";
          i += 7;
          continue;
        }
        if (/^<\/script[\t\n\f />]/i.test(html.slice(i, i + 10))) {
          closedAt = i;
          break;
        }
        i += 1;
      } else {
        if (html.startsWith("-->", i)) {
          state = "data";
          i += 3;
          continue;
        }
        if (/^<\/script[\t\n\f />]/i.test(html.slice(i, i + 10))) {
          state = "escaped";
          i += 8;
          continue;
        }
        i += 1;
      }
    }

    assert.notEqual(closedAt, -1, "unclosed <script> block (possible HTML5 double-escape swallow)");
    scripts.push(html.slice(bodyStart, closedAt));
    const closeEnd = html.indexOf(">", closedAt);
    assert.notEqual(closeEnd, -1, "missing '>' on </script>");
    cursor = closeEnd + 1;
  }

  return scripts;
}

test("escapeInlineScriptSource neutralizes script-breaking sequences", () => {
  const hostile = `</script><script>alert(1)</script><!-- -->\u2028\u2029`;
  const literal = escapeInlineScriptSource(hostile);
  assert.ok(literal.startsWith('"') && literal.endsWith('"'));
  assert.ok(!literal.includes("<"), literal);
  assert.ok(!literal.includes(">"), literal);
  assert.ok(!literal.includes("\u2028") && !literal.includes("\u2029"));
  // eslint-disable-next-line no-eval
  assert.equal(eval(literal), hostile);
});

test("escapeClosingScriptTag neutralizes closing tags and HTML5 double-escape without breaking /.../u regexes", () => {
  const trickyRuntime = [
    `const closingVariants = ["</script>", "</SCRIPT >", "</script/foo>"];`,
    `const unicodeRegex = /<!--/u;`,
    `const unclosedCommentOpen = "<!-- <script> nested";`,
    `return { closingVariants, matched: unicodeRegex.test("<!--"), unclosedCommentOpen };`,
  ].join("\n");

  const escaped = escapeClosingScriptTag(trickyRuntime);
  assert.ok(!/<\/script/i.test(escaped), "escaped runtime must not contain raw </script");

  const evaluated = new Function(escaped)() as {
    closingVariants: string[];
    matched: boolean;
    unclosedCommentOpen: string;
  };
  assert.deepEqual(evaluated.closingVariants, ["</script>", "</SCRIPT >", "</script/foo>"]);
  assert.equal(evaluated.matched, true);
  assert.equal(evaluated.unclosedCommentOpen, "<!-- <script> nested");

  const doc = buildMermaidPreviewDoc("graph TD\nA-->B", "err:", escaped);
  const scripts = extractHtml5InlineScripts(doc);
  assert.equal(scripts.length, 2, "HTML5 parser must see exact 2 <script> blocks");
  assert.equal(scripts[0], escaped);
  assert.ok(scripts[1].includes("mermaid.render('mermaid-preview'"));
});

test("real Android mermaid.min.js asset compiles cleanly and passes HTML5 script boundary check", () => {
  assert.ok(fs.existsSync(ANDROID_MERMAID_ASSET_PATH), "Android mermaid.min.js asset must exist");
  const rawBundle = fs.readFileSync(ANDROID_MERMAID_ASSET_PATH, "utf8");
  assert.ok(rawBundle.length > 1_000_000, "mermaid.min.js should be full standalone bundle");

  const escaped = escapeClosingScriptTag(rawBundle);
  // 语法级编译校验（不执行 DOM 初始化，仅由 V8 解析整份 3.3MB JS 语法）
  assert.doesNotThrow(() => new Function(escaped));

  const doc = buildMermaidPreviewDoc("graph TD\nA-->B", "err:", escaped);
  const scripts = extractHtml5InlineScripts(doc);
  assert.equal(scripts.length, 2, "real mermaid bundle must produce exact 2 <script> blocks");
  assert.equal(scripts[0], escaped);
  assert.ok(scripts[1].includes("securityLevel: 'strict'"));
});

test("loadMermaidRuntime deduplicates concurrent fetches, caches escaped text, and retries after error", async () => {
  resetMermaidRuntimeCacheForTests();
  assert.equal(getCachedMermaidRuntime(), null);

  let calls = 0;
  const badContentTypeFetcher: typeof fetch = async () => {
    calls += 1;
    return new Response("<!doctype html><title>SPA fallback</title>", {
      status: 200,
      headers: { "content-type": "text/html; charset=utf-8" },
    });
  };

  await assert.rejects(
    () => loadMermaidRuntime(badContentTypeFetcher),
    /content-type/i,
  );
  assert.equal(calls, 1);
  assert.equal(getCachedMermaidRuntime(), null);

  let okCalls = 0;
  let seenCredentials: RequestCredentials | undefined;
  const validFetcher: typeof fetch = async (_input, init) => {
    okCalls += 1;
    seenCredentials = init?.credentials;
    await new Promise((resolve) => setTimeout(resolve, 10));
    return new Response('globalThis.mermaid = "</script><!-- <script>";', {
      status: 200,
      headers: { "content-type": "text/javascript; charset=utf-8" },
    });
  };

  const [first, second] = await Promise.all([
    loadMermaidRuntime(validFetcher),
    loadMermaidRuntime(validFetcher),
  ]);
  assert.equal(okCalls, 1, "concurrent calls must share a single fetch");
  assert.equal(seenCredentials, "same-origin");
  assert.equal(first, second);
  assert.ok(!/<\/script/i.test(first));
  assert.equal(getCachedMermaidRuntime(), first);

  const third = await loadMermaidRuntime(async () => {
    throw new Error("should not be called when cache is warm");
  });
  assert.equal(third, first);

  resetMermaidRuntimeCacheForTests();
});

test("mermaid doc: runtime precedes bootstrap", () => {
  const doc = buildMermaidPreviewDoc("graph TD\nA-->B", "err:", RUNTIME_STUB);
  assert.ok(doc.startsWith("<!doctype html><head>"));
  const runtimeIndex = doc.indexOf("<script>");
  const bootstrapIndex = doc.lastIndexOf("<script>");
  assert.ok(runtimeIndex >= 0 && runtimeIndex < bootstrapIndex, "bootstrap must come after runtime");
});

test("mermaid source never appears as parseable HTML/JS, only escaped literal", () => {
  const source = 'graph TD\nA["</script><img src=x onerror=alert(1)>"]';
  const doc = buildMermaidPreviewDoc(source, "err:", RUNTIME_STUB);
  assert.ok(!doc.includes("</script><img"), "raw script-terminating payload leaked");
  assert.ok(doc.includes("\\u003c/script\\u003e"));
  const literal = escapeInlineScriptSource(source);
  assert.ok(doc.includes(`mermaid.render('mermaid-preview', ${literal})`));
});

test("mermaid doc enforces strict + no user-controlled script nodes", () => {
  const doc = buildMermaidPreviewDoc(
    '%%{init: {"securityLevel": "loose"}}%%\ngraph TD\nA-->B',
    "err:",
    RUNTIME_STUB,
  );
  assert.ok(doc.includes("securityLevel: 'strict'"), "initialize must pin strict");
  assert.ok(doc.includes("suppressErrorRendering: true"));
  const scriptCount = (doc.match(/<script>/g) ?? []).length;
  assert.equal(scriptCount, 2, `expected exactly 2 script tags: ${scriptCount}`);
});

test("user doctype in mermaid source is stripped before escaping", () => {
  const doc = buildMermaidPreviewDoc("<!doctype html>graph TD\nA-->B", "err:", RUNTIME_STUB);
  assert.equal(doc.toLowerCase().split("<!doctype").length - 1, 1);
});

test("error text is escaped literal too", () => {
  const doc = buildMermaidPreviewDoc("graph TD\nA-->B", "</script><x>", RUNTIME_STUB);
  assert.ok(!doc.includes("err:</script><x>"));
  assert.ok(doc.includes(escapeInlineScriptSource("</script><x>")));
});
