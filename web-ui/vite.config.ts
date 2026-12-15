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

export default defineConfig({
  build: { license: { fileName: "web-licenses.json" } },
  plugins: [
    stripKatexLegacyFonts(),
    serveAndroidMermaidAsset(),
    overlayBareModuleResolve(),
    tailwindcss(),
    reactRouter(),
    tsconfigPaths(),
    svgr(),
  ],
  resolve: {
    alias: {
      "@overlay": overlayAliasDir,
    },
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
});
