/**
 * 助手记忆面板：路径与大小校验和服务端一致；范围标签、草稿切换全局记忆时的提示；做梦状态文案。
 *
 * 运行：
 *   node --import tsx --import ./tests/helpers/register-css-stub.mjs \
 *     --test tests/assistant-memory-panel.test.ts
 */
import test from "node:test";
import assert from "node:assert/strict";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";

import {
  AssistantMemoryPanel,
  GlobalMemoryPanel,
  MEMORY_FILE_MAX_BYTES,
  MigrationChangedNotice,
  type MemoryMigrationPreview,
  changedMigrationPreview,
  dreamSummary,
  memoryContentError,
  memoryDirectoryOf,
  migrationRequest,
  normalizeMemoryPath,
} from "../app/overlay/components/settings/assistant-memory-panel";
import { ApiError } from "../app/services/api";
import en from "../app/overlay/locales/en-US/settings.json";
import zh from "../app/overlay/locales/zh-CN/settings.json";

await i18next.use(initReactI18next).init({
  lng: "en-US",
  resources: { "en-US": { settings: en } },
  interpolation: { escapeValue: false },
});
const t = i18next.getFixedT("en-US", "settings");

test("paths follow the server rule: absolute .md paths without empty or hidden segments", () => {
  assert.equal(normalizeMemoryPath("topics/food.md"), "/topics/food.md");
  assert.equal(normalizeMemoryPath("  /profile.md "), "/profile.md");
  for (const bad of ["", "/notes.txt", "/a//b.md", "/.hidden.md", "/../x.md", "/a\\b.md", `/${"x".repeat(130)}.md`]) {
    assert.equal(normalizeMemoryPath(bad), null, bad);
  }
});

test("the size limit counts bytes, not characters", () => {
  assert.equal(MEMORY_FILE_MAX_BYTES, 48 * 1024);
  assert.equal(memoryContentError("x".repeat(MEMORY_FILE_MAX_BYTES)), null);
  assert.equal(memoryContentError("x".repeat(MEMORY_FILE_MAX_BYTES + 1)), "too_large");
  // 一个汉字 3 字节
  assert.equal(memoryContentError("记".repeat(MEMORY_FILE_MAX_BYTES / 3 + 1)), "too_large");
  assert.equal(memoryContentError("abcd", 3), "too_large");
});

test("files are grouped by their directory", () => {
  assert.equal(memoryDirectoryOf("/profile.md"), "/");
  assert.equal(memoryDirectoryOf("/topics/food.md"), "/topics");
  assert.equal(memoryDirectoryOf("/people/team/lin.md"), "/people/team");
});

test("the dream line says what is going on", () => {
  const base = { enabled: true, automatic: true, running: false, pendingTurns: 0 };
  assert.equal(dreamSummary({ ...base, running: true }, t), "Consolidating memory…");
  assert.equal(dreamSummary({ ...base, lastError: "boom" }, t), "Memory consolidation failed · boom");
  assert.equal(dreamSummary(base, t), "Automatically consolidate memory when the conversation pauses.");
  assert.equal(dreamSummary({ ...base, automatic: false }, t), "Automatic memory consolidation is off. Use Consolidate now to run it manually.");
  assert.equal(
    dreamSummary({ ...base, pendingTurns: 2, lastFinishedAt: 1, lastChangedPaths: ["/a.md"], lastDeletedPaths: ["/b.md"] }, t),
    "New turns waiting: 2 · Last consolidation changed 2 files",
  );
  assert.equal(dreamSummary({ ...base, lastFinishedAt: 1 }, t), "Last consolidation found nothing new");
});

function render(savedUseGlobal: boolean, draftUseGlobal: boolean): string {
  return renderToStaticMarkup(
    createElement(AssistantMemoryPanel, { assistantId: "a1", savedUseGlobal, draftUseGlobal }),
  );
}

test("scope label follows the saved setting", () => {
  assert.match(render(false, false), /Private memory/);
  assert.match(render(true, true), /Global/);
  assert.doesNotMatch(render(false, false), /After saving/);
});

test("an unsaved global-memory toggle explains that the list switches after saving", () => {
  assert.match(render(false, true), /After saving, this assistant uses the global memory library\./);
  assert.match(render(true, false), /After saving, this list switches to this assistant/);
});

test("memory strings exist in both languages", () => {
  assert.deepEqual(Object.keys(zh.assistants.memory).sort(), Object.keys(en.assistants.memory).sort());
  assert.ok(en.assistants.fields.auto_consolidate_memory);
  assert.ok(zh.assistants.fields.auto_consolidate_memory);
  assert.ok(en.nav.global_memory);
  assert.ok(zh.nav.global_memory);
});

test("global memory panel renders global scope header", () => {
  const html = renderToStaticMarkup(createElement(GlobalMemoryPanel));
  assert.match(html, /Global Memory/);
  assert.match(html, /Global/);
});

function migrationPreview(overrides: Partial<MemoryMigrationPreview> = {}): MemoryMigrationPreview {
  return { sourceCount: 1, newPaths: [], identicalPaths: [], conflicts: [], ...overrides };
}

function conflict(path: string) {
  return { path, title: path, sourceBytes: 1, targetBytes: 1, mergedBytes: 2, mergeExceedsLimit: false };
}

test("confirming a migration sends back the versions the user reviewed", () => {
  const body = (seen?: Record<string, string>) =>
    JSON.stringify(migrationRequest(migrationPreview({ seen }), "overwrite", false));
  assert.equal(body({ "/a.md": "s1:t1" }), '{"strategy":"overwrite","syncMarks":false,"seen":{"/a.md":"s1:t1"}}');
});

test("an empty version list is still sent, so files that appeared since are noticed", () => {
  assert.equal(
    JSON.stringify(migrationRequest(migrationPreview({ seen: {} }), "merge", true)),
    '{"strategy":"merge","syncMarks":true,"seen":{}}',
  );
});

test("an app without version checks gets the request it already knows", () => {
  assert.equal(
    JSON.stringify(migrationRequest(migrationPreview(), "skip", true)),
    '{"strategy":"skip","syncMarks":true}',
  );
});

test("only a held-back migration yields a new preview", () => {
  const preview = migrationPreview({ conflicts: [conflict("/a.md")], seen: { "/a.md": "s:t" }, changedPaths: ["/a.md"] });
  assert.deepEqual(changedMigrationPreview(new ApiError("changed", 409, "MEMORY_MIGRATION_CHANGED", { preview })), preview);
  assert.equal(changedMigrationPreview(new ApiError("dreaming", 409, "MEMORY_DREAM_RUNNING", { preview })), null);
  assert.equal(changedMigrationPreview(new ApiError("changed", 409, "MEMORY_MIGRATION_CHANGED")), null);
  assert.equal(changedMigrationPreview(new ApiError("changed", 409, "MEMORY_MIGRATION_CHANGED", { preview: { newPaths: [] } })), null);
  assert.equal(changedMigrationPreview(new Error("offline")), null);
});

test("the change notice lists every path, deleted ones apart", () => {
  const conflicts = [1, 2, 3, 4, 5, 6, 7].map((n) => `/topics/conflict-${n}.md`);
  const html = renderToStaticMarkup(createElement(MigrationChangedNotice, {
    preview: migrationPreview({
      newPaths: ["/deleted.md", "/brand-new.md"],
      conflicts: conflicts.map(conflict),
      changedPaths: [...conflicts, "/deleted.md"],
    }),
  }));
  assert.match(html, /role="alert"/);
  const [changed, deleted] = html.split("Deleted from Global memory.");
  for (const path of conflicts) assert.ok(changed.includes(path), path);
  assert.ok(!changed.includes("/deleted.md"));
  assert.ok(deleted.includes("/deleted.md"));
  assert.ok(!html.includes("/brand-new.md"));
});

test("a first preview has no change notice", () => {
  const preview = migrationPreview({ conflicts: [conflict("/a.md")] });
  assert.equal(renderToStaticMarkup(createElement(MigrationChangedNotice, { preview })), "");
  assert.equal(renderToStaticMarkup(createElement(MigrationChangedNotice, { preview: { ...preview, changedPaths: [] } })), "");
});
