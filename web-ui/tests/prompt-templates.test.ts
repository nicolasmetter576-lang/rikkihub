import test from "node:test";
import assert from "node:assert/strict";

import {
  importMode,
  isCustom,
  promptTemplateFileName,
  summarizeIssues,
} from "../../web-settings/web-ui/lib/prompt-templates";
import type { PromptTemplateImportResult } from "../../web-settings/web-ui/types/settings";

const base: PromptTemplateImportResult = {
  ok: true,
  entries: 3,
  dropped: [],
  warnings: [],
  exists: false,
  affected: 0,
  applied: false,
};

test("promptTemplateFileName marks the full reference", () => {
  assert.equal(promptTemplateFileName("mine", false), "prompt-template-mine.json");
  assert.equal(promptTemplateFileName("mine", true), "prompt-template-mine-full.json");
});

test("importMode: add only when parsing passed and the id is free", () => {
  assert.equal(importMode(base), "add");
  assert.equal(importMode({ ...base, exists: true }), null);
  assert.equal(importMode({ ...base, ok: false }), null);
});

test("summarizeIssues keeps the first few and counts the rest", () => {
  const issues = Array.from({ length: 9 }, (_, i) => i);
  assert.deepEqual(summarizeIssues(issues), { shown: [0, 1, 2, 3, 4, 5], more: 3 });
  assert.deepEqual(summarizeIssues([1, 2]), { shown: [1, 2], more: 0 });
});

test("isCustom is the opposite of builtin", () => {
  assert.equal(isCustom({ id: "a", name: "a", builtin: true, entries: 0, usedBy: 0 }), false);
  assert.equal(isCustom({ id: "b", name: "b", builtin: false, entries: 1, usedBy: 0 }), true);
});
