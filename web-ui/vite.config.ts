import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { reactRouter } from "@react-router/dev/vite";
import tailwindcss from "@tailwindcss/vite";
import { defineConfig, type Plugin } from "vite";
import tsconfigPaths from "vite-tsconfig-paths";
import svgr from "vite-plugin-svgr";

const projectRoot = path.dirname(fileURLToPath(import.meta.url));
const overlayDir = path.resolve(projectRoot, "../web-settings/web-ui");
const overlayAliasDir = path.resolve(projectRoot, "app/overlay");
const androidMermaidAssetPath = path.resolve(
  projectRoot,
  "../app/src/main/assets/html/mermaid.min.js",
);

const KATEX_CSS_ID_PATTERN = /\/node_modules\/(?:.*\/)?katex\/dist\/katex(?:\.min)?\.css$/;
const FONT_FACE_BLOCK_PATTERN = /@font-face\s*\{[^}]*\}/g;
const FONT_SRC_DECL_PATTERN = /(\bsrc\s*:\s*)([^;}]+)/g;
const WOFF2_URL_PATTERN = /url\(\s*(['"]?)([^'")]+?\.woff2)\1\s*\)/i;
const LEGACY_FONT_URL_PATTERN = /url\(\s*(['"]?)[^'")]+?\.(?:woff|ttf)\1\s*\)/i;
const STYLESHEET_ID_PATTERN = /\.(?:css|scss|sass|less|styl)$/i;

const VENDOR_CHUNK_BY_PACKAGE: Readonly<Record<string, string>> = {
  react: "vendor-react",
  "react-dom": "vendor-react",
  scheduler: "vendor-react",
  "lucide-react": "vendor-icons",
  i18next: "vendor-i18n",
  "react-i18next": "vendor-i18n",
  "@tanstack/react-query": "vendor-query",
  "@tanstack/query-core": "vendor-query",
};

const FORBIDDEN_MERMAID_RUNTIME_PACKAGES = new Set([
  "mermaid",
  "cytoscape",
  "dagre-d3-es",
]);

export function normalizeModuleId(id: string): string {
  if (id.startsWith("\0")) {
    return id;
  }
  const cleanId = id.split(/[?#]/, 1)[0].replaceAll("\\", "/");
  const normalizedOverlayAlias = overlayAliasDir.replaceAll("\\", "/");
  if (cleanId.startsWith(`${normalizedOverlayAlias}/`)) {
    const normalizedOverlayReal = overlayDir.replaceAll("\\", "/");
    return `${normalizedOverlayReal}${cleanId.slice(normalizedOverlayAlias.length)}`;
  }
  return cleanId;
}

export function extractNodeModulesPackageName(id: string): string | null {
  if (id.startsWith("\0")) {
    return null;
  }
  const cleanId = normalizeModuleId(id);
  const marker = "/node_modules/";
  const idx = cleanId.lastIndexOf(marker);
  if (idx === -1) {
    return null;
  }
  const rest = cleanId.slice(idx + marker.length);
  if (!rest) {
    return null;
  }
  const parts = rest.split("/");
  if (parts[0].startsWith("@")) {
    return parts.length >= 2 ? `${parts[0]}/${parts[1]}` : null;
  }
  return parts[0] || null;
}

export function resolveManualChunk(id: string): string | undefined {
  if (id.startsWith("\0")) {
    return undefined;
  }
  const cleanId = normalizeModuleId(id);
  if (STYLESHEET_ID_PATTERN.test(cleanId)) {
    return undefined;
  }
  const pkg = extractNodeModulesPackageName(cleanId);
  if (!pkg) {
    return undefined;
  }
  // Keep react-i18next's side-effect-free barrel and unused <Trans> modules out of
  // explicit manualChunks so Rollup continues tree-shaking html-parse-stringify / void-elements.
  if (
    pkg === "react-i18next" &&
    /(?:\/index\.js|\/(?:Icu)?Trans(?:WithoutContext|Utils)?(?:\.js|\/))/.test(cleanId)
  ) {
    return undefined;
  }
  return VENDOR_CHUNK_BY_PACKAGE[pkg];
}

export interface BundleChunkDescriptor {
  fileName: string;
  imports: readonly string[];
  moduleIds: readonly string[];
}

export interface ForbiddenMermaidFinding {
  chunk: string;
  moduleId: string;
  pkg: string;
}

export function isForbiddenMermaidRuntimePackage(pkg: string): boolean {
  if (pkg === "streamdown" || pkg.startsWith("@streamdown/")) {
    return false;
  }
  if (pkg === "shiki" || pkg.startsWith("@shikijs/")) {
    return false;
  }
  return FORBIDDEN_MERMAID_RUNTIME_PACKAGES.has(pkg) || pkg.startsWith("@mermaid-js/");
}

export function findForbiddenMermaidModules(
  chunks: ReadonlyArray<Pick<BundleChunkDescriptor, "fileName" | "moduleIds">>,
): ForbiddenMermaidFinding[] {
  const findings: ForbiddenMermaidFinding[] = [];
  for (const chunk of chunks) {
    for (const moduleId of chunk.moduleIds) {
      const pkg = extractNodeModulesPackageName(moduleId);
      if (!pkg) continue;
      if (isForbiddenMermaidRuntimePackage(pkg)) {
        findings.push({ chunk: chunk.fileName, moduleId, pkg });
      }
    }
  }
  return findings;
}

export interface BundleGraphAnalysis {
  cycles: string[][];
  vendorToAppImports: Array<{ vendor: string; target: string }>;
  reactRuntimeChunks: string[];
  duplicateReactEntries: string[];
}

function isVendorChunkFile(fileName: string): boolean {
  return /(?:^|\/)vendor-(?:react|icons|i18n|query)-[^/]+\.js$/.test(fileName);
}

function chunkContainsAppCode(chunk: BundleChunkDescriptor): boolean {
  return chunk.moduleIds.some((id) => {
    if (id.startsWith("\0")) return false;
    const normalized = normalizeModuleId(id);
    if (normalized.includes("/node_modules/")) return false;
    return (
      normalized.includes("/web-ui/app/") ||
      normalized.includes("/web-settings/web-ui/")
    );
  });
}

export function analyzeBundleGraph(
  chunks: readonly BundleChunkDescriptor[],
): BundleGraphAnalysis {
  const byFile = new Map<string, BundleChunkDescriptor>();
  for (const chunk of chunks) {
    byFile.set(chunk.fileName, chunk);
  }

  // Tarjan strongly connected components over static JS chunk imports
  let nextIndex = 0;
  const indexMap = new Map<string, number>();
  const lowLinkMap = new Map<string, number>();
  const onStack = new Set<string>();
  const stack: string[] = [];
  const cycles: string[][] = [];

  const strongConnect = (fileName: string) => {
    indexMap.set(fileName, nextIndex);
    lowLinkMap.set(fileName, nextIndex);
    nextIndex += 1;
    stack.push(fileName);
    onStack.add(fileName);

    const chunk = byFile.get(fileName);
    for (const target of chunk?.imports ?? []) {
      if (!byFile.has(target)) continue;
      if (!indexMap.has(target)) {
        strongConnect(target);
        lowLinkMap.set(
          fileName,
          Math.min(lowLinkMap.get(fileName)!, lowLinkMap.get(target)!),
        );
      } else if (onStack.has(target)) {
        lowLinkMap.set(
          fileName,
          Math.min(lowLinkMap.get(fileName)!, indexMap.get(target)!),
        );
      }
    }

    if (lowLinkMap.get(fileName) === indexMap.get(fileName)) {
      const component: string[] = [];
      while (true) {
        const w = stack.pop()!;
        onStack.delete(w);
        component.push(w);
        if (w === fileName) break;
      }
      if (component.length > 1) {
        cycles.push(component.sort());
      }
    }
  };

  for (const fileName of byFile.keys()) {
    if (!indexMap.has(fileName)) {
      strongConnect(fileName);
    }
  }

  // Vendor chunks must never statically import application/route chunks
  const vendorToAppImports: Array<{ vendor: string; target: string }> = [];
  for (const chunk of chunks) {
    if (!isVendorChunkFile(chunk.fileName)) continue;
    for (const targetFile of chunk.imports) {
      const targetChunk = byFile.get(targetFile);
      if (targetChunk && chunkContainsAppCode(targetChunk)) {
        vendorToAppImports.push({ vendor: chunk.fileName, target: targetFile });
      }
    }
  }

  // Verify React runtime is not split across multiple chunks or duplicated by symlink/realpath
  const reactRuntimeChunks = new Set<string>();
  const reactCoreFiles = new Map<string, Set<string>>();
  for (const chunk of chunks) {
    for (const moduleId of chunk.moduleIds) {
      const pkg = extractNodeModulesPackageName(moduleId);
      if (pkg !== "react" && pkg !== "react-dom") continue;
      reactRuntimeChunks.add(chunk.fileName);
      const clean = normalizeModuleId(moduleId);
      const marker = `/node_modules/${pkg}/`;
      const pos = clean.lastIndexOf(marker);
      if (pos !== -1) {
        const subPath = `${pkg}/${clean.slice(pos + marker.length)}`;
        const seen = reactCoreFiles.get(subPath) ?? new Set<string>();
        seen.add(clean);
        reactCoreFiles.set(subPath, seen);
      }
    }
  }
  const duplicateReactEntries: string[] = [];
  for (const [subPath, paths] of reactCoreFiles.entries()) {
    if (paths.size > 1) {
      duplicateReactEntries.push(`${subPath} (${[...paths].join(", ")})`);
    }
  }

  return {
    cycles,
    vendorToAppImports,
    reactRuntimeChunks: [...reactRuntimeChunks].sort(),
    duplicateReactEntries,
  };
}

function hasKatexWoff2Asset(fontsDir: string, woff2Url: string): boolean {
  const cleanRel = woff2Url.split(/[?#]/, 1)[0];
  const strippedFontsPrefix = cleanRel.replace(/^(?:\.\/)?fonts\//, "");
  return (
    fs.existsSync(path.resolve(fontsDir, strippedFontsPrefix)) ||
    fs.existsSync(path.resolve(fontsDir, cleanRel))
  );
}

export function stripKatexLegacyFontSrc(css: string, fontsDir: string): string {
  return css.replace(FONT_FACE_BLOCK_PATTERN, (block) =>
    block.replace(FONT_SRC_DECL_PATTERN, (fullDecl, prefix: string, srcValue: string) => {
      const entries = srcValue
        .split(",")
        .map((item) => item.trim())
        .filter(Boolean);
      let woff2Url: string | null = null;
      for (const entry of entries) {
        const match = entry.match(WOFF2_URL_PATTERN);
        if (match) {
          woff2Url = match[2];
          break;
        }
      }
      if (!woff2Url || !hasKatexWoff2Asset(fontsDir, woff2Url)) {
        return fullDecl;
      }
      const filtered = entries.filter((entry) => !LEGACY_FONT_URL_PATTERN.test(entry));
      return filtered.length > 0 ? `${prefix}${filtered.join(",")}` : fullDecl;
    }),
  );
}

function stripKatexLegacyFonts(): Plugin {
  return {
    name: "strip-katex-legacy-fonts",
    enforce: "pre",
    load(id) {
      const cleanId = id.split("?", 1)[0].replaceAll("\\", "/");
      if (!KATEX_CSS_ID_PATTERN.test(cleanId) || !fs.existsSync(cleanId)) {
        return null;
      }
      const rawCss = fs.readFileSync(cleanId, "utf8");
      return stripKatexLegacyFontSrc(rawCss, path.join(path.dirname(cleanId), "fonts"));
    },
  };
}

function serveAndroidMermaidAsset(): Plugin {
  return {
    name: "serve-android-mermaid-asset",
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        const reqPath = req.url?.split("?", 1)[0];
        if (
          reqPath !== "/api/vendor/mermaid.min.js" ||
          (req.method !== "GET" && req.method !== "HEAD")
        ) {
          next();
          return;
        }
        if (!fs.existsSync(androidMermaidAssetPath)) {
          next();
          return;
        }
        res.setHeader("Content-Type", "text/javascript; charset=utf-8");
        res.setHeader("Cache-Control", "no-cache");
        if (req.method === "HEAD") {
          res.end();
          return;
        }
        fs.createReadStream(androidMermaidAssetPath).pipe(res);
      });
    },
  };
}

function overlayBareModuleResolve(): Plugin {
  return {
    name: "overlay-bare-module-resolve",
    enforce: "pre",
    async resolveId(id, importer, options) {
      if (!importer) return null;
      const normalizedImporter = importer.replaceAll("\\", "/");
      if (!normalizedImporter.includes("/web-settings/web-ui/")) {
        return null;
      }
      if (id.startsWith(".") || id.startsWith("/") || id.startsWith("@overlay")) {
        return null;
      }
      return this.resolve(id, path.join(projectRoot, "app/root.tsx"), {
        ...options,
        skipSelf: true,
      });
    },
  };
}

function bundleQualityAndMermaidGuard(): Plugin {
  let isSsr = false;
  return {
    name: "bundle-quality-and-mermaid-guard",
    apply: "build",
    configResolved(config) {
      isSsr = Boolean(config.build.ssr);
    },
    generateBundle(_options, bundle) {
      const envName = (this as { environment?: { name?: string } }).environment?.name;
      if (isSsr || envName === "ssr") {
        return;
      }

      const jsChunks: BundleChunkDescriptor[] = [];
      for (const output of Object.values(bundle)) {
        if (output.type !== "chunk" || !output.fileName.endsWith(".js")) {
          continue;
        }
        jsChunks.push({
          fileName: output.fileName,
          imports: output.imports,
          moduleIds: output.moduleIds,
        });
      }

      // P4 anti-regression guard: reject any second Mermaid runtime bundled into client JS.
      const forbiddenMermaid = findForbiddenMermaidModules(jsChunks);
      if (forbiddenMermaid.length > 0) {
        const preview = forbiddenMermaid
          .slice(0, 8)
          .map((item) => `${item.chunk} <- [${item.pkg}] ${item.moduleId}`)
          .join("\n  ");
        this.error(
          `[mermaid-guard] Forbidden Mermaid runtime modules detected in production client bundle (${forbiddenMermaid.length}):\n  ${preview}\n` +
            `Web UI must reuse /api/vendor/mermaid.min.js via app/lib/mermaid-renderer.ts instead of bundling a second Mermaid runtime.`,
        );
      }

      // Static graph checks: zero chunk cycles, zero vendor -> app reverse imports, single React runtime.
      const graph = analyzeBundleGraph(jsChunks);
      if (graph.duplicateReactEntries.length > 0) {
        this.error(
          `[bundle-guard] Duplicate React runtime paths detected:\n  ${graph.duplicateReactEntries.join("\n  ")}`,
        );
      }
      if (graph.reactRuntimeChunks.length > 1) {
        this.error(
          `[bundle-guard] React runtime split across multiple chunks: ${graph.reactRuntimeChunks.join(", ")}`,
        );
      }
      if (graph.vendorToAppImports.length > 0) {
        const preview = graph.vendorToAppImports
          .map((edge) => `${edge.vendor} -> ${edge.target}`)
          .join(", ");
        this.error(`[bundle-guard] Vendor chunk imports application chunk: ${preview}`);
      }
      if (graph.cycles.length > 0) {
        const preview = graph.cycles.map((cycle) => cycle.join(" <-> ")).join("\n  ");
        this.error(`[bundle-guard] Circular JS chunk dependencies detected:\n  ${preview}`);
      }
    },
  };
}

export default defineConfig(({ isSsrBuild }) => ({
  build: {
    license: { fileName: "web-licenses.json" },
    rollupOptions: isSsrBuild
      ? undefined
      : {
          output: {
            manualChunks(id, meta) {
              if (meta.getModuleInfo(id)?.isExternal) {
                return undefined;
              }
              return resolveManualChunk(id);
            },
          },
        },
  },
  plugins: [
    stripKatexLegacyFonts(),
    serveAndroidMermaidAsset(),
    overlayBareModuleResolve(),
    bundleQualityAndMermaidGuard(),
    tailwindcss(),
    reactRouter(),
    tsconfigPaths(),
    svgr(),
  ],
  resolve: {
    alias: {
      "@overlay": overlayAliasDir,
    },
    dedupe: [
      "react",
      "react-dom",
      "i18next",
      "react-i18next",
      "@tanstack/react-query",
    ],
  },
  server: {
    fs: {
      allow: [projectRoot, overlayDir, path.resolve(projectRoot, "../app/src/main/res/drawable-nodpi")],
    },
    proxy: {
      // Dev-only /api proxy (pnpm dev → local Ktor). The app web server
      // enforces Origin==Host for browser calls; changeOrigin only rewrites
      // Host, so without an explicit Origin rewrite every dev request with an
      // Origin header would hit the production cross-origin deny. This is a
      // DEV-ONLY allowance — production is same-origin deployed and untouched.
      "/api": {
        target: "http://localhost:8080",
        changeOrigin: true,
        ws: true,
        configure: (proxy) => {
          proxy.on("proxyReq", (proxyReq) => {
            if (proxyReq.getHeader("origin")) {
              proxyReq.setHeader("origin", "http://localhost:8080");
            }
          });
          proxy.on("proxyReqWs", (proxyReq) => {
            if (proxyReq.getHeader("origin")) {
              proxyReq.setHeader("origin", "http://localhost:8080");
            }
          });
        },
      },
    },
  },
}));
