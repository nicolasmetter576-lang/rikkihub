import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { stripKatexLegacyFontSrc } from "../vite.config";

const TEST_DIR = path.dirname(fileURLToPath(import.meta.url));
const KATEX_DIST_DIR = path.resolve(TEST_DIR, "../node_modules/katex/dist");
const KATEX_FONTS_DIR = path.join(KATEX_DIST_DIR, "fonts");

test("stripKatexLegacyFontSrc strips all 40 .woff/.ttf URLs from katex.min.css while keeping all 20 .woff2 and closing braces", () => {
  const rawMinCss = fs.readFileSync(path.join(KATEX_DIST_DIR, "katex.min.css"), "utf8");
  const stripped = stripKatexLegacyFontSrc(rawMinCss, KATEX_FONTS_DIR);

  const fontFaceBlocks = stripped.match(/@font-face\s*\{[^}]*\}/g) ?? [];
  assert.equal(fontFaceBlocks.length, 20, "all 20 @font-face rules must remain intact");

  const woff2Matches = stripped.match(/\.woff2(?=['")\s])/g) ?? [];
  const woffMatches = stripped.match(/\.woff(?=['")\s])/g) ?? [];
  const ttfMatches = stripped.match(/\.ttf(?=['")\s])/g) ?? [];

  assert.equal(woff2Matches.length, 20, "all 20 .woff2 declarations must be preserved");
  assert.equal(woffMatches.length, 0, "zero legacy .woff declarations may remain");
  assert.equal(ttfMatches.length, 0, "zero legacy .ttf declarations may remain");

  // Verify brace balance was not corrupted on no-semicolon `src:...}` blocks
  const openBraces = (rawMinCss.match(/\{/g) ?? []).length;
  const closeBraces = (rawMinCss.match(/\}/g) ?? []).length;
  assert.equal((stripped.match(/\{/g) ?? []).length, openBraces);
  assert.equal((stripped.match(/\}/g) ?? []).length, closeBraces);
});

test("stripKatexLegacyFontSrc preserves semicolon terminators in unminified katex.css", () => {
  const rawCss = fs.readFileSync(path.join(KATEX_DIST_DIR, "katex.css"), "utf8");
  const stripped = stripKatexLegacyFontSrc(rawCss, KATEX_FONTS_DIR);

  assert.equal((stripped.match(/\.woff2(?=['")\s])/g) ?? []).length, 20);
  assert.equal((stripped.match(/\.woff(?=['")\s])/g) ?? []).length, 0);
  assert.equal((stripped.match(/\.ttf(?=['")\s])/g) ?? []).length, 0);
  assert.equal((stripped.match(/format\("woff2"\);/g) ?? []).length, 20);
});

test("stripKatexLegacyFontSrc keeps .woff and .ttf fallbacks when .woff2 file is missing on disk", () => {
  const syntheticCss = [
    `@font-face{font-family:KaTeX_Missing;src:url(fonts/KaTeX_Missing-Regular.woff2) format("woff2"),url(fonts/KaTeX_Missing-Regular.woff) format("woff"),url(fonts/KaTeX_Missing-Regular.ttf) format("truetype")}`,
    `@font-face{font-family:KaTeX_AMS;src:url(fonts/KaTeX_AMS-Regular.woff2) format("woff2"),url(fonts/KaTeX_AMS-Regular.woff) format("woff"),url(fonts/KaTeX_AMS-Regular.ttf) format("truetype")}`,
  ].join("\n");

  const stripped = stripKatexLegacyFontSrc(syntheticCss, KATEX_FONTS_DIR);

  assert.ok(
    stripped.includes('url(fonts/KaTeX_Missing-Regular.woff) format("woff")'),
    "missing woff2 rule must keep .woff fallback",
  );
  assert.ok(
    stripped.includes('url(fonts/KaTeX_Missing-Regular.ttf) format("truetype")}'),
    "missing woff2 rule must keep .ttf fallback and closing brace",
  );
  assert.ok(
    !stripped.includes("KaTeX_AMS-Regular.woff)"),
    "existing woff2 rule must strip .woff",
  );
  assert.ok(
    !stripped.includes("KaTeX_AMS-Regular.ttf)"),
    "existing woff2 rule must strip .ttf",
  );
  assert.ok(
    stripped.includes('src:url(fonts/KaTeX_AMS-Regular.woff2) format("woff2")}'),
    "existing woff2 rule must preserve closing brace right after woff2 entry",
  );
});
