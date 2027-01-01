/**
 * W3-2 tests for:
 * - Synchronous i18n init (zero FOUC), synchronous addResourceBundle compatibility (11 Distill modules),
 *   and zero-FOUC PageTitle resolution across all 13 top-level routes + settings sub-routes
 * - Heavy non-first-screen i18n namespaces lazy loading: Promise deduplication, failure retry,
 *   Chinese fallback for missing English keys, and generation-ordered race-safe zh-CN <-> en-US switching
 * - Vite manualChunks resolution, @overlay symlink normalization, P4 Mermaid anti-regression guard,
 *   and bundle graph checks (zero cycles, zero vendor->app reverse imports, single React runtime)
 * - Real build/client output verification (vendor-react/icons/i18n/query, no second Mermaid runtime,
 *   no duplicate React, zero chunk cycles, and workspace terminal non-unmount wiring)
 *
 * Run:
 *   node --import tsx --import ./tests/helpers/register-css-stub.mjs --test tests/i18n-lazy-and-bundle.test.ts
 */
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import i18next from "i18next";

import i18n, {
  CORE_I18N_NAMESPACES,
  HEAVY_I18N_NAMESPACES,
  createI18nLoaderController,
  ensureI18nNamespaces,
  switchI18nLanguage,
  type I18nLoaderTable,
} from "../app/i18n";
import { pageTitles, resolvePageTitleKey } from "../app/root";
import {
  analyzeBundleGraph,
  extractNodeModulesPackageName,
  findForbiddenMermaidModules,
  normalizeModuleId,
  resolveManualChunk,
} from "../vite.config";

const TEST_DIR = path.dirname(fileURLToPath(import.meta.url));
const WEB_UI_DIR = path.resolve(TEST_DIR, "..");

function deferred<T>() {
  let resolve!: (value: T | PromiseLike<T>) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function createSyntheticI18nEnv(overrides?: Partial<{
  loadEnUsCore: () => Promise<Record<(typeof CORE_I18N_NAMESPACES)[number], Record<string, unknown>>>;
  heavyLoader: (lng: "zh-CN" | "en-US", ns: (typeof HEAVY_I18N_NAMESPACES)[number]) => Promise<Record<string, unknown>>;
}>) {
  const instance = i18next.createInstance();
  void instance.init({
    initImmediate: false,
    lng: "zh-CN",
    fallbackLng: "zh-CN",
    supportedLngs: ["zh-CN", "en-US"],
    load: "currentOnly",
    defaultNS: "common",
    ns: [...CORE_I18N_NAMESPACES],
    resources: {
      "zh-CN": {
        common: { hello: "你好", only_zh_core: "仅中文核心" },
        page: { title: "聊天" },
        input: { send: "发送" },
        message: { copy: "复制" },
        markdown: { code: "代码" },
        cli: { title: "CLI" },
        reading: { mode: "阅读" },
      },
    },
    interpolation: { escapeValue: false },
  });

  const callCounts = new Map<string, number>();
  const bump = (key: string) => callCounts.set(key, (callCounts.get(key) ?? 0) + 1);

  const defaultEnCore = async () => ({
    common: { hello: "Hello" },
    page: { title: "Chat" },
    input: { send: "Send" },
    message: { copy: "Copy" },
    markdown: { code: "Code" },
    cli: { title: "CLI" },
    reading: { mode: "Reading" },
  });

  const heavyForLang = (lng: "zh-CN" | "en-US") =>
    Object.fromEntries(
      HEAVY_I18N_NAMESPACES.map((ns) => [
        ns,
        async () => {
          bump(`${lng}:${ns}`);
          if (overrides?.heavyLoader) {
            return overrides.heavyLoader(lng, ns);
          }
          if (lng === "zh-CN") {
            return { title: `中文-${ns}`, zh_only: `仅中文-${ns}` };
          }
          return { title: `English-${ns}` };
        },
      ]),
    ) as I18nLoaderTable["heavy"][typeof lng];

  const loaders: I18nLoaderTable = {
    loadEnUsCore: async () => {
      bump("en-US:__core__");
      return overrides?.loadEnUsCore ? overrides.loadEnUsCore() : defaultEnCore();
    },
    heavy: {
      "zh-CN": heavyForLang("zh-CN"),
      "en-US": heavyForLang("en-US"),
    },
  };

  const controller = createI18nLoaderController(
    instance,
    loaders,
    instance.changeLanguage.bind(instance),
  );
  return { instance, controller, callCounts };
}

test("default i18n initializes synchronously, supports sync addResourceBundle, and defers heavy namespaces", () => {
  assert.equal(i18n.isInitialized, true, "i18n must be synchronously initialized on module load");
  assert.equal(i18n.language, "zh-CN");

  // Core namespaces must be synchronously available in zh-CN
  for (const ns of CORE_I18N_NAMESPACES) {
    assert.equal(i18n.hasResourceBundle("zh-CN", ns), true, `core namespace ${ns} must be preloaded`);
  }

  // Heavy non-first-screen namespaces and secondary en-US core must NOT be preloaded on initial zh-CN boot
  assert.equal(i18n.hasResourceBundle("en-US", "common"), false, "en-US core must be deferred");
  for (const ns of HEAVY_I18N_NAMESPACES) {
    assert.equal(i18n.hasResourceBundle("zh-CN", ns), false, `heavy namespace ${ns} must be deferred`);
    assert.equal(i18n.hasResourceBundle("en-US", ns), false, `heavy en-US namespace ${ns} must be deferred`);
  }

  // Synchronous addResourceBundle (used by all 11 overlay Distill modules at module top-level)
  i18n.addResourceBundle("zh-CN", "distillTestSync", { label: "同步注入成功" }, true, true);
  assert.equal(i18n.t("distillTestSync:label"), "同步注入成功");
  i18n.removeResourceBundle("zh-CN", "distillTestSync");
});

test("PageTitle resolves all 13 top-level routes and settings sub-routes synchronously without raw keys", async () => {
  const topLevelRoutes = Object.keys(pageTitles);
  assert.equal(topLevelRoutes.length, 13, "all 13 top-level route title entries must be registered");

  const settingsSubRoutes = [
    "routes/settings.assistants",
    "routes/settings.characters",
    "routes/settings.persona",
    "routes/settings.models",
    "routes/settings.providers",
    "routes/settings.extensions",
    "routes/settings.skills",
    "routes/settings.subagent-presets",
    "routes/settings.cache-keep-alive",
    "routes/settings.tool-execution",
    "routes/settings.prompt-templates",
    "routes/settings.tuiqiao",
    "routes/settings.zaizao",
    "routes/settings.qubagu",
    "routes/settings.distill",
    "routes/settings.prompt-polish",
    "routes/settings.global-memory",
    "routes/settings.compression",
    "routes/settings.stats",
    "routes/settings.lan-sync",
  ];

  const allRoutes = [...topLevelRoutes, ...settingsSubRoutes];

  // Check synchronously in zh-CN BEFORE loading any heavy namespace
  for (const routeId of allRoutes) {
    const key = resolvePageTitleKey(routeId);
    assert.ok(key, `missing PageTitle key for ${routeId}`);
    assert.equal(key.includes(":"), false, `PageTitle key ${key} must live in core common namespace`);
    const resolved = i18n.t(key);
    assert.ok(resolved.length > 0, `empty PageTitle for ${routeId}`);
    assert.notEqual(resolved, key, `PageTitle for ${routeId} echoed raw key ${key}`);
  }

  // Also verify after switching to en-US (all titles translate cleanly without raw keys)
  await switchI18nLanguage("en-US");
  try {
    for (const routeId of allRoutes) {
      const key = resolvePageTitleKey(routeId)!;
      const resolved = i18n.t(key);
      assert.ok(resolved.length > 0);
      assert.notEqual(resolved, key, `en-US PageTitle for ${routeId} echoed raw key ${key}`);
    }
    assert.equal(i18n.t(resolvePageTitleKey("routes/distill")!), "Forge");
    assert.equal(i18n.t(resolvePageTitleKey("routes/workspaces.index")!), "Workspaces");
    assert.equal(i18n.t(resolvePageTitleKey("routes/files")!), "File manager");
  } finally {
    await switchI18nLanguage("zh-CN");
  }
});

test("heavy namespaces deduplicate concurrent loads, retry after failure, and keep zh-CN fallback for en-US", async () => {
  const gate = deferred<Record<string, unknown>>();
  let workspaceAttempts = 0;
  let failSettingsOnce = true;

  const { instance, controller, callCounts } = createSyntheticI18nEnv({
    heavyLoader: async (lng, ns) => {
      if (lng === "zh-CN" && ns === "workspace") {
        workspaceAttempts += 1;
        return gate.promise;
      }
      if (lng === "zh-CN" && ns === "settings" && failSettingsOnce) {
        failSettingsOnce = false;
        throw new Error("network timeout");
      }
      return lng === "zh-CN"
        ? { title: `中文-${ns}`, zh_only: `中文兜底-${ns}` }
        : { title: `English-${ns}` };
    },
  });

  // 1. Concurrent deduplication: 5 parallel calls trigger exactly 1 loader invocation
  const pending = Promise.all([
    controller.ensureNamespaces(["workspace"]),
    controller.ensureNamespaces(["workspace"]),
    controller.ensureNamespaces(["workspace"]),
    controller.ensureNamespaces(["workspace"]),
    controller.ensureNamespaces(["workspace"]),
  ]);
  assert.equal(workspaceAttempts, 1, "concurrent loads must share a single in-flight Promise");
  gate.resolve({ title: "工作区", zh_only: "工作区中文兜底" });
  await pending;
  assert.equal(instance.t("workspace:title"), "工作区");

  // Subsequent load is a zero-cost cache hit
  await controller.ensureNamespaces(["workspace"]);
  assert.equal(callCounts.get("zh-CN:workspace"), 1);

  // 2. Failure retry: first attempt rejects and clears in-flight map; second attempt succeeds
  await assert.rejects(controller.ensureNamespaces(["settings"]), /network timeout/);
  assert.equal(instance.hasResourceBundle("zh-CN", "settings"), false);
  await controller.ensureNamespaces(["settings"]);
  assert.equal(instance.t("settings:title"), "中文-settings");
  assert.equal(callCounts.get("zh-CN:settings"), 2);

  // 3. Switching to en-US preloads en-US core + already-requested heavy namespaces AND retains zh-CN fallback
  const committed = await controller.switchLanguage("en-US");
  assert.equal(committed, true);
  assert.equal(instance.language, "en-US");
  assert.equal(instance.t("hello"), "Hello");
  assert.equal(instance.t("only_zh_core"), "仅中文核心", "missing en-US core key falls back to zh-CN");
  assert.equal(instance.t("workspace:title"), "English-workspace");
  assert.equal(instance.t("workspace:zh_only"), "工作区中文兜底", "missing en-US heavy key falls back to zh-CN");

  // Loading a new heavy namespace while in en-US loads BOTH en-US and zh-CN fallback in parallel
  await controller.ensureNamespaces(["tavern"]);
  assert.equal(instance.t("tavern:title"), "English-tavern");
  assert.equal(instance.t("tavern:zh_only"), "中文兜底-tavern");
});

test("language switching commits strictly by generation so stale slow switches never overwrite newer selections", async () => {
  const slowEnCore = deferred<Record<(typeof CORE_I18N_NAMESPACES)[number], Record<string, unknown>>>();
  const slowZhDistill = deferred<Record<string, unknown>>();
  let enCoreCalls = 0;

  const { instance, controller } = createSyntheticI18nEnv({
    loadEnUsCore: async () => {
      enCoreCalls += 1;
      if (enCoreCalls === 1) return slowEnCore.promise;
      return {
        common: { hello: "Hello" },
        page: { title: "Chat" },
        input: { send: "Send" },
        message: { copy: "Copy" },
        markdown: { code: "Code" },
        cli: { title: "CLI" },
        reading: { mode: "Reading" },
      };
    },
    heavyLoader: async (lng, ns) => {
      if (lng === "zh-CN" && ns === "distill") return slowZhDistill.promise;
      return { title: `${lng}-${ns}` };
    },
  });

  // Start slow switch to en-US (gen 1), then immediately switch back to zh-CN (gen 2)
  const switchToEn = controller.switchLanguage("en-US");
  const switchBackToZh = controller.switchLanguage("zh-CN");

  assert.equal(await switchBackToZh, true, "latest generation must commit");
  assert.equal(instance.language, "zh-CN");

  // Now the stale slow en-US switch finishes — it MUST NOT overwrite zh-CN
  slowEnCore.resolve({
    common: { hello: "Hello" },
    page: { title: "Chat" },
    input: { send: "Send" },
    message: { copy: "Copy" },
    markdown: { code: "Code" },
    cli: { title: "CLI" },
    reading: { mode: "Reading" },
  });
  assert.equal(await switchToEn, false, "stale switch must not commit");
  assert.equal(instance.language, "zh-CN", "stale en-US resolution must never clobber zh-CN");

  // Reverse race: load distill in en-US, then start slow zh-CN switch, then switch back to en-US
  assert.equal(await controller.switchLanguage("en-US"), true);
  assert.equal(instance.language, "en-US");
  const slowZhSwitch = controller.switchLanguage("zh-CN");
  const finalEnSwitch = controller.switchLanguage("en-US");
  assert.equal(await finalEnSwitch, true);
  slowZhDistill.resolve({ title: "中文-distill" });
  assert.equal(await slowZhSwitch, false);
  assert.equal(instance.language, "en-US");
});

test("real i18n singleton loads real heavy namespace bundles cleanly in both languages", async () => {
  await ensureI18nNamespaces(["workspace", "settings", "distill", "tavern", "board", "boardManagement"]);
  assert.equal(i18n.t("workspace:nav.title"), "工作区");
  assert.equal(i18n.t("settings:nav.title"), "设置");
  assert.equal(i18n.t("distill:nav.title"), "炼丹炉");
  assert.equal(i18n.t("tavern:worldinfo.globalSettings"), "世界书全局设置");
  assert.ok(i18n.t("board:title").length > 0 && i18n.t("board:title") !== "title");

  await switchI18nLanguage("en-US");
  try {
    assert.equal(i18n.t("workspace:nav.title"), "Workspaces");
    assert.equal(i18n.t("settings:nav.title"), "Settings");
    assert.equal(i18n.t("distill:nav.title"), "Forge");
  } finally {
    await switchI18nLanguage("zh-CN");
  }
});

test("Vite manualChunks normalizes paths, symlinks, query strings, and excludes virtual/CSS/unused Trans modules", () => {
  assert.equal(
    resolveManualChunk("/repo/web-ui/node_modules/.pnpm/react@19.2.6/node_modules/react/index.js?commonjs-es-import"),
    "vendor-react",
  );
  assert.equal(
    resolveManualChunk("C:\\repo\\web-ui\\node_modules\\.pnpm\\react-dom@19.2.6\\node_modules\\react-dom\\client.js"),
    "vendor-react",
  );
  assert.equal(
    resolveManualChunk("/repo/web-ui/node_modules/.pnpm/scheduler@0.27.0/node_modules/scheduler/cjs/scheduler.production.js"),
    "vendor-react",
  );
  assert.equal(
    resolveManualChunk("/repo/web-ui/node_modules/.pnpm/lucide-react@0.564.0/node_modules/lucide-react/dist/esm/icons/check.js"),
    "vendor-icons",
  );
  assert.equal(
    resolveManualChunk("/repo/web-ui/node_modules/.pnpm/i18next@25.10.10/node_modules/i18next/dist/esm/i18next.js"),
    "vendor-i18n",
  );
  assert.equal(
    resolveManualChunk("/repo/web-ui/node_modules/.pnpm/react-i18next@16.6.6/node_modules/react-i18next/dist/es/useTranslation.js"),
    "vendor-i18n",
  );
  assert.equal(
    resolveManualChunk("/repo/web-ui/node_modules/.pnpm/react-i18next@16.6.6/node_modules/react-i18next/dist/es/TransWithoutContext.js"),
    undefined,
    "unused react-i18next <Trans> modules must remain tree-shakeable",
  );
  assert.equal(
    resolveManualChunk("/repo/web-ui/node_modules/.pnpm/@tanstack+react-query@5.100.10/node_modules/@tanstack/react-query/build/modern/useQuery.js"),
    "vendor-query",
  );
  assert.equal(
    resolveManualChunk("/repo/web-ui/node_modules/.pnpm/@tanstack+query-core@5.100.10/node_modules/@tanstack/query-core/build/modern/query.js"),
    "vendor-query",
  );

  // Virtual modules, CSS, Shiki grammars, and app/overlay code must NOT be forced into vendor chunks
  assert.equal(resolveManualChunk("\0commonjsHelpers.js"), undefined);
  assert.equal(resolveManualChunk("\0vite/preload-helper.js"), undefined);
  assert.equal(resolveManualChunk("/repo/web-ui/node_modules/katex/dist/katex.min.css"), undefined);
  assert.equal(resolveManualChunk("/repo/web-ui/node_modules/@shikijs/langs/dist/mermaid.mjs"), undefined);
  assert.equal(resolveManualChunk("/repo/web-ui/app/routes/conversations.tsx"), undefined);

  // @overlay symlink canonicalization matches realpath under ../web-settings/web-ui
  const aliasPath = path.join(WEB_UI_DIR, "app/overlay/routes/distill.tsx");
  const realPath = path.resolve(WEB_UI_DIR, "../web-settings/web-ui/routes/distill.tsx");
  assert.equal(normalizeModuleId(aliasPath), normalizeModuleId(realPath));
  assert.equal(
    extractNodeModulesPackageName("/repo/node_modules/.pnpm/@mermaid-js+parser@1.1.1/node_modules/@mermaid-js/parser/dist/index.js"),
    "@mermaid-js/parser",
  );
});

test("P4 Mermaid guard allows streamdown/shiki/iframe-loader and blocks any real Mermaid runtime", () => {
  const allowed = findForbiddenMermaidModules([
    {
      fileName: "assets/mermaid-GHXKKRXX-abc.js",
      moduleIds: [
        "/repo/web-ui/node_modules/.pnpm/streamdown@2.2.0/node_modules/streamdown/dist/mermaid-GHXKKRXX.js",
        "/repo/web-ui/app/lib/mermaid-renderer.ts",
      ],
    },
    {
      fileName: "assets/mermaid-mWjccvbQ.js",
      moduleIds: [
        "/repo/web-ui/node_modules/.pnpm/@shikijs+langs@3.22.0/node_modules/@shikijs/langs/dist/mermaid.mjs",
      ],
    },
  ]);
  assert.deepEqual(allowed, [], "streamdown shared chunk, shiki grammar, and iframe loader must be allowed");

  const forbidden = findForbiddenMermaidModules([
    {
      fileName: "assets/leak-1234.js",
      moduleIds: [
        "/repo/web-ui/node_modules/.pnpm/mermaid@11.15.0/node_modules/mermaid/dist/mermaid.core.mjs",
        "/repo/web-ui/node_modules/.pnpm/@mermaid-js+parser@1.1.1/node_modules/@mermaid-js/parser/dist/index.js",
      ],
    },
  ]);
  assert.equal(forbidden.length, 2);
  assert.deepEqual(
    forbidden.map((f) => f.pkg),
    ["mermaid", "@mermaid-js/parser"],
  );

  // Bundle graph analyzer detects cycles, vendor->app imports, and duplicate React paths
  const badGraph = analyzeBundleGraph([
    {
      fileName: "assets/vendor-react-aaa.js",
      imports: ["assets/route-a-bbb.js"],
      moduleIds: ["/repo/web-ui/node_modules/react/index.js"],
    },
    {
      fileName: "assets/route-a-bbb.js",
      imports: ["assets/vendor-react-aaa.js"],
      moduleIds: [
        "/repo/web-ui/app/routes/home.tsx",
        "/repo/other/node_modules/react/index.js",
      ],
    },
  ]);
  assert.equal(badGraph.cycles.length, 1);
  assert.equal(badGraph.vendorToAppImports.length, 1);
  assert.equal(badGraph.reactRuntimeChunks.length, 2);
  assert.equal(badGraph.duplicateReactEntries.length, 1);
});

test("workspaces.$id.tsx preserves mounted WorkspaceTerminal across tab switches", () => {
  const src = fs.readFileSync(
    path.resolve(WEB_UI_DIR, "../web-settings/web-ui/routes/workspaces.$id.tsx"),
    "utf8",
  );
  assert.match(src, /const WorkspaceTerminal = React\.lazy\(/);
  assert.match(src, /tab === "terminal" \|\| \(terminalKey && terminalKey === connectedKey\)/);
  assert.match(src, /hidden=\{tab !== "terminal"\}/);
  assert.match(src, /<WorkspaceTerminal[\s\S]*key=\{terminalKey\}/);
});

test("build/client artifacts contain stable vendor chunks, zero second Mermaid runtime, single React, and zero chunk cycles", (t) => {
  const candidates = [
    path.join(WEB_UI_DIR, "build/client/assets"),
    path.resolve(WEB_UI_DIR, "../web/src/main/resources/static/assets"),
  ];
  const assetsDir = candidates.find((dir) => fs.existsSync(dir));
  if (!assetsDir) {
    t.skip("build/client assets not generated yet (run pnpm run build to verify built chunks)");
    return;
  }

  const jsFiles = fs.readdirSync(assetsDir).filter((file) => file.endsWith(".js"));
  assert.ok(jsFiles.length > 0, "expected JS bundles in built assets");

  // 1. All 4 stable vendor chunks must exist independently
  for (const prefix of ["vendor-react-", "vendor-icons-", "vendor-i18n-", "vendor-query-"]) {
    const match = jsFiles.find((file) => file.startsWith(prefix));
    assert.ok(match, `expected dedicated ${prefix}*.js chunk in ${assetsDir}`);
    assert.ok(fs.statSync(path.join(assetsDir, match)).size > 1024, `${match} should be non-empty`);
  }

  // 2. Scan emitted JS chunks for static import graph, Mermaid runtime signatures, and React duplication
  const importMap = new Map<string, string[]>();
  const reactDomHostChunks: string[] = [];
  const mermaidRuntimeLeaks: string[] = [];

  const MERMAID_RUNTIME_SIGNATURES = [
    "registerExternalDiagrams",
    "flowchart-v2",
    "mermaidAPI",
    'globalThis["mermaid"]=',
  ];

  for (const file of jsFiles) {
    const code = fs.readFileSync(path.join(assetsDir, file), "utf8");
    const imports = new Set<string>();
    const re = /(?:from|import)\s*["']\.\/([^"']+\.js)["']/g;
    let m: RegExpExecArray | null;
    while ((m = re.exec(code)) !== null) {
      imports.add(m[1]);
    }
    importMap.set(file, [...imports]);

    for (const sig of MERMAID_RUNTIME_SIGNATURES) {
      if (code.includes(sig)) {
        mermaidRuntimeLeaks.push(`${file} (matched ${sig})`);
      }
    }

    if (code.includes("createRoot") && code.includes("hydrateRoot") && code.includes("REACT_ELEMENT_TYPE")) {
      reactDomHostChunks.push(file);
    }
  }

  assert.deepEqual(
    mermaidRuntimeLeaks,
    [],
    `production client JS must not bundle a second Mermaid runtime: ${mermaidRuntimeLeaks.join(", ")}`,
  );
  assert.ok(
    reactDomHostChunks.length <= 1,
    `React DOM runtime must not be duplicated across chunks: ${reactDomHostChunks.join(", ")}`,
  );
  if (reactDomHostChunks.length === 1) {
    assert.ok(
      reactDomHostChunks[0].startsWith("vendor-react-"),
      `React runtime should reside in vendor-react chunk, found ${reactDomHostChunks[0]}`,
    );
  }

  // 3. Zero circular dependencies across all emitted client JS chunks
  const graph = analyzeBundleGraph(
    jsFiles.map((file) => ({
      fileName: file,
      imports: importMap.get(file) ?? [],
      moduleIds: [],
    })),
  );
  assert.deepEqual(graph.cycles, [], `unexpected JS chunk cycles: ${JSON.stringify(graph.cycles)}`);

  // 4. Vendor chunks must not import route chunks
  const routeChunkPattern = /^(?:home|c\._id|distill|settings|workspaces|translator|storage|files)\b/;
  for (const file of jsFiles) {
    if (!file.startsWith("vendor-")) continue;
    for (const target of importMap.get(file) ?? []) {
      assert.equal(
        routeChunkPattern.test(target),
        false,
        `vendor chunk ${file} must not import route chunk ${target}`,
      );
    }
  }
});

test("homepage chat components never eagerly mount heavy i18n namespaces or cross-namespace raw keys", () => {
  const heavyNs = "(?:board|boardManagement|distill|fileManager|settings|storage|tavern|translator|workspace)";
  const eagerUseTranslation = new RegExp(`useTranslation\\(\\s*["']${heavyNs}["']\\s*\\)`);
  const crossNsCall = new RegExp(`(?:i18n\\.)?\\bt\\(\\s*["']${heavyNs}:`);
  const homepageFiles = [
    "app/routes/conversations.tsx",
    "app/components/board/board-toggle.tsx",
    "app/hooks/use-board.ts",
    "app/components/input/chat-input.tsx",
    "app/components/cli-picker.tsx",
    "app/components/conversation-settings-menu.tsx",
    "app/components/settings-pending.tsx",
    "app/components/input/extension-picker.tsx",
    "app/components/workspace-send.tsx",
  ];
  for (const rel of homepageFiles) {
    const src = fs.readFileSync(path.join(WEB_UI_DIR, rel), "utf8");
    assert.equal(
      eagerUseTranslation.test(src),
      false,
      `${rel} must not eagerly call useTranslation(heavyNs) on homepage`,
    );
    assert.equal(
      crossNsCall.test(src),
      false,
      `${rel} must not call cross-namespace t("heavyNs:...") without I18nRouteGate`,
    );
  }
});
