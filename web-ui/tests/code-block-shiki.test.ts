import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import {
  createRawTokens,
  highlightCode,
  resolveShikiLanguage,
  type SupportedShikiLanguage,
  type TokenizedCode,
} from "../app/components/markdown/code-block";

const TEST_DIR = path.dirname(fileURLToPath(import.meta.url));
const SHIKI_LANGS_DIST_DIR = path.resolve(TEST_DIR, "../node_modules/shiki/dist/langs");

const EXPECTED_CANONICAL_LANGUAGES: readonly SupportedShikiLanguage[] = [
  "javascript",
  "typescript",
  "jsx",
  "tsx",
  "html",
  "css",
  "scss",
  "vue",
  "svelte",
  "graphql",
  "json",
  "jsonc",
  "jsonl",
  "yaml",
  "toml",
  "xml",
  "ini",
  "dotenv",
  "csv",
  "markdown",
  "latex",
  "mermaid",
  "shellscript",
  "powershell",
  "bat",
  "docker",
  "make",
  "nginx",
  "python",
  "kotlin",
  "java",
  "groovy",
  "c",
  "cpp",
  "csharp",
  "go",
  "rust",
  "swift",
  "dart",
  "php",
  "ruby",
  "lua",
  "sql",
  "proto",
  "diff",
  "zig",
  "wgsl",
  "gdscript",
  "nix",
];

function highlightAsync(code: string, language: SupportedShikiLanguage): Promise<TokenizedCode> {
  return new Promise((resolve) => {
    const syncResult = highlightCode(code, language, (asyncResult) => {
      resolve(asyncResult);
    });
    if (syncResult) {
      resolve(syncResult);
    }
  });
}

test("every supported Shiki canonical language exists as .mjs in node_modules and resolves cleanly", () => {
  for (const lang of EXPECTED_CANONICAL_LANGUAGES) {
    assert.ok(
      fs.existsSync(path.join(SHIKI_LANGS_DIST_DIR, `${lang}.mjs`)),
      `missing shiki/dist/langs/${lang}.mjs`,
    );
    assert.equal(resolveShikiLanguage(lang), lang);
    assert.equal(resolveShikiLanguage(`  ${lang.toUpperCase()} \n`), lang);
  }
});

test("resolveShikiLanguage maps common LLM fence aliases to canonical grammar IDs", () => {
  const aliasPairs: Array<[string, SupportedShikiLanguage]> = [
    ["js", "javascript"],
    ["cjs", "javascript"],
    ["mjs", "javascript"],
    ["ts", "typescript"],
    ["cts", "typescript"],
    ["mts", "typescript"],
    ["htm", "html"],
    ["xhtml", "html"],
    ["svg", "xml"],
    ["plist", "xml"],
    ["xaml", "xml"],
    ["yml", "yaml"],
    ["ndjson", "jsonl"],
    ["properties", "ini"],
    ["conf", "ini"],
    ["cfg", "ini"],
    ["env", "dotenv"],
    ["md", "markdown"],
    ["tex", "latex"],
    ["mmd", "mermaid"],
    ["bash", "shellscript"],
    ["sh", "shellscript"],
    ["shell", "shellscript"],
    ["zsh", "shellscript"],
    ["console", "shellscript"],
    ["ps", "powershell"],
    ["ps1", "powershell"],
    ["pwsh", "powershell"],
    ["batch", "bat"],
    ["cmd", "bat"],
    ["dockerfile", "docker"],
    ["makefile", "make"],
    ["gradle", "groovy"],
    ["py", "python"],
    ["python3", "python"],
    ["kt", "kotlin"],
    ["kts", "kotlin"],
    ["h", "c"],
    ["c++", "cpp"],
    ["cc", "cpp"],
    ["cxx", "cpp"],
    ["hpp", "cpp"],
    ["c#", "csharp"],
    ["cs", "csharp"],
    ["golang", "go"],
    ["rs", "rust"],
    ["rb", "ruby"],
    ["gql", "graphql"],
    ["mysql", "sql"],
    ["postgres", "sql"],
    ["postgresql", "sql"],
    ["sqlite", "sql"],
    ["protobuf", "proto"],
    ["patch", "diff"],
    ["gd", "gdscript"],
  ];

  for (const [alias, expected] of aliasPairs) {
    assert.equal(resolveShikiLanguage(alias), expected, `alias ${alias} -> ${expected}`);
  }
});

test("resolveShikiLanguage returns null for unknown, plaintext, and prototype-polluting names", () => {
  for (const unsupported of [
    "",
    "   ",
    "plaintext",
    "text",
    "txt",
    "cobol",
    "abap",
    "wenyan",
    "__proto__",
    "constructor",
    "toString",
  ]) {
    assert.equal(resolveShikiLanguage(unsupported), null, `expected null for '${unsupported}'`);
  }

  const raw = createRawTokens("first line\n\nthird line");
  assert.equal(raw.bg, "transparent");
  assert.equal(raw.fg, "inherit");
  assert.equal(raw.tokens.length, 3);
  assert.equal(raw.tokens[0][0]?.content, "first line");
  assert.deepEqual(raw.tokens[1], []);
  assert.equal(raw.tokens[2][0]?.content, "third line");
});

test("pure JS Shiki engine highlights canonical, aliased, and newly added languages without WASM", async () => {
  const samples: Array<[string, string]> = [
    ["kotlin", "suspend fun greet(name: String): Int = name.length"],
    ["ts", "export const sum = (a: number, b: number): number => a + b;"],
    ["sh", 'if [ -f "$FILE" ]; then echo "ok"; fi'],
    ["c++", "#include <vector>\nint main() { return 0; }"],
    ["zig", 'const std = @import("std");\npub fn main() void {}'],
    ["wgsl", "@vertex fn vs_main(@builtin(vertex_index) idx: u32) -> @builtin(position) vec4f {}"],
    ["gdscript", "extends Node2D\nfunc _ready() -> void:\n\tpass"],
    ["nix", "{ pkgs ? import <nixpkgs> {} }: pkgs.mkShell {}"],
  ];

  for (const [fenceLang, snippet] of samples) {
    const resolved = resolveShikiLanguage(fenceLang);
    assert.ok(resolved, `expected ${fenceLang} to resolve`);

    const tokenized = await highlightAsync(snippet, resolved);
    assert.notEqual(tokenized.bg, "transparent", `${fenceLang} should receive theme background`);
    const flatTokens = tokenized.tokens.flat();
    assert.ok(flatTokens.length > 1, `${fenceLang} should split into multiple syntax tokens`);
    assert.equal(
      tokenized.tokens.map((line) => line.map((t) => t.content).join("")).join("\n"),
      snippet,
    );

    // Warm cache path returns synchronously on second call
    const cached = highlightCode(snippet, resolved);
    assert.equal(cached, tokenized);
  }
});
