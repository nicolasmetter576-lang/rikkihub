import test from "node:test";
import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { Children, createElement, isValidElement, type ComponentProps, type ReactNode } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";
import { register } from "node:module";
import en from "../app/overlay/locales/en-US/tavern.json";
import zh from "../app/overlay/locales/zh-CN/tavern.json";

register("./helpers/preset-overlay-loader.mjs", import.meta.url);
const { PromptLayoutEditor, PromptPreview, SeamlessMergedEditor } = await import("../app/overlay/components/tavern/prompt-layout-editor");
const { PromptEntryFields } = await import("../app/overlay/components/tavern/prompt-entry-fields");
const { WorldInfoEntryEditor } = await import("../app/overlay/components/tavern/world-info-entry-editor");
const { reorderScripts } = await import("../app/overlay/components/tavern/regex-script-list");
import {
  mergedSheetEntries,
  needsPromptPreview,
  newLibraryEntry,
  newPromptTextEntry,
  newRegexScript,
  visibleLayoutEntries,
  withEntryAdded,
  withEntryEnabled,
  withEntryMovedTo,
} from "../app/overlay/lib/tavern";
import type { PromptEntry, PromptPreset, WorldInfoEntry } from "../app/overlay/types/tavern";

await i18next.use(initReactI18next).init({
  lng: "en-US",
  resources: { "en-US": { tavern: en }, "zh-CN": { tavern: zh } },
  ns: ["tavern"],
  defaultNS: "tavern",
  interpolation: { escapeValue: false },
});

const preset = (): PromptPreset => ({
  prompts: [
    { identifier: "worldInfoBefore", name: "World Info (before)", marker: true, system_prompt: true },
    { identifier: "main", name: "Main Prompt", role: "system", content: "MAIN_TEXT", system_prompt: true, marker: false },
    { identifier: "style", name: "Style", role: "user", content: "STYLE_TEXT", system_prompt: false, marker: false },
    { identifier: "late", name: "Late", role: "system", content: "", system_prompt: false, marker: false, injection_position: 1, injection_depth: 2, injection_order: 7 },
    { identifier: "chatHistory", name: "Chat History", marker: true, system_prompt: true },
  ],
  prompt_order: [{
    character_id: 100001,
    order: [
      { identifier: "worldInfoBefore", enabled: true }, { identifier: "main", enabled: true }, { identifier: "style", enabled: false },
      { identifier: "late", enabled: true }, { identifier: "chatHistory", enabled: true },
    ],
  }],
});

const render = (element: ReturnType<typeof createElement>) => renderToStaticMarkup(element);

function orderedPreset(...prompts: PromptEntry[]): PromptPreset {
  return {
    prompts,
    prompt_order: [{ character_id: 100001, order: prompts.map(({ identifier }) => ({ identifier, enabled: true })) }],
  };
}

test("the merged sheet follows the visible order, cutting at history only in SillyTavern mode", () => {
  const layout = withEntryAdded(withEntryAdded(preset(), { identifier: "jailbreak" }), { identifier: "after" });
  const ids = (entries: ReturnType<typeof mergedSheetEntries>) => entries.map(({ entry }) => entry.identifier);
  assert.deepEqual(ids(visibleLayoutEntries(layout, false)), ["main", "style", "late", "after"]);
  assert.deepEqual(ids(visibleLayoutEntries(layout, true)), ["worldInfoBefore", "main", "style", "late", "chatHistory", "jailbreak", "after"]);
  assert.deepEqual(ids(mergedSheetEntries(layout, false)), ["main", "after"]);
  assert.deepEqual(ids(mergedSheetEntries(layout, true)), ["main"]);
  const reordered = withEntryMovedTo(withEntryEnabled(layout, "style", true), "style", "main");
  assert.deepEqual(ids(mergedSheetEntries(reordered, false)), ["style", "main", "after"]);
  assert.deepEqual(ids(mergedSheetEntries(withEntryEnabled(reordered, "chatHistory", false), true)), ["style", "main"]);
  const noHistory = orderedPreset({ identifier: "jailbreak" }, { identifier: "nsfw" }, { identifier: "enhanceDefinitions" }, { identifier: "tail" });
  assert.deepEqual(ids(mergedSheetEntries(noHistory, true)), ["tail"]);
  assert.deepEqual(ids(mergedSheetEntries(withEntryEnabled(layout, "main", false), true)), []);
});

const plain = orderedPreset({ identifier: "main", content: "Plain" });
const macro = orderedPreset(...plain.prompts, { identifier: "extra", content: "{{date}}" });
const previewCases: [string, Partial<Parameters<typeof needsPromptPreview>[0]>, boolean][] = [
  ["plain system", {}, false],
  ["default template with padding", { messageTemplate: "  {{ message }}\n" }, false],
  ["missing template", { messageTemplate: null, hasPresetMessages: false }, false],
  ["disabled macro", { preset: withEntryEnabled(macro, "extra", false) }, false],
  ["disabled role and depth", { preset: withEntryEnabled(preset(), "late", false) }, false],
  ["hidden auxiliary and marker", { preset: orderedPreset({ identifier: "nsfw", role: "user" }, { identifier: "chatHistory", marker: true, content: "{{date}}" }) }, false],
  ["incomplete or multiline variable", { preset: orderedPreset({ identifier: "main", content: "{{}} {{a\nb}} {{a\rb}} {{date" }) }, false],
  ["SillyTavern", { tavernMode: true }, true],
  ["user", { preset: orderedPreset({ identifier: "main", role: "user" }) }, true],
  ["assistant", { preset: orderedPreset({ identifier: "main", role: "assistant" }) }, true],
  ["in chat", { preset: preset() }, true],
  ["enabled macro", { preset: macro }, true],
  ["custom message template", { messageTemplate: "Question: {{ message }}" }, true],
  ["blank message template", { messageTemplate: "" }, true],
  ["preset conversation", { hasPresetMessages: true }, true],
];

for (const [name, overrides, expected] of previewCases) {
  test(`prompt preview availability: ${name}`, () => {
    const options = { preset: plain, tavernMode: false, ...overrides };
    assert.equal(needsPromptPreview(options), expected);
    const html = render(createElement(PromptLayoutEditor, { ...options, onChange: () => {} }));
    assert.equal(html.includes(`>${en.layout.tabPreview}<`), expected);
  });
}

test("the layout editor lists entries in layout order with translated built-in names", () => {
  const html = render(createElement(PromptLayoutEditor, { preset: preset(), onChange: () => {} }));
  const order = ["Lorebook (before)", "Main prompt", "Style", "Late", "Conversation history"].map((title) => html.indexOf(`>${title}<`));
  assert.ok(order.every((index) => index >= 0), JSON.stringify(order));
  assert.deepEqual([...order].sort((a, b) => a - b), order);
  assert.equal(html.match(/data-layout-entry=/g)?.length, 5);
  // markers read "Filled in automatically", text entries show where they go and a preview of their text
  assert.ok(html.includes(en.layout.marker));
  assert.ok(html.includes("User · STYLE_TEXT"));
  assert.ok(html.includes("System · Depth 2"));
  assert.ok(html.includes("9 chars"));
  // one switch per entry; the disabled one is off
  assert.equal(html.match(/role="switch"/g)?.length, 5);
  assert.equal(html.match(/aria-checked="false"/g)?.length, 1);
  assert.ok(html.includes(en.layout.add));
  assert.ok(html.includes(en.layout.optionsTitle));
});

test("with SillyTavern mode off the editor lists only the main prompt and the user's entries, without options", () => {
  const withJailbreak: PromptPreset = {
    ...preset(),
    prompts: [...preset().prompts, { identifier: "jailbreak", name: "Post-History Instructions", role: "system", content: "PHI", system_prompt: true, marker: false }],
    prompt_order: [{ character_id: 100001, order: [...preset().prompt_order[0].order, { identifier: "jailbreak", enabled: true }] }],
  };
  const html = render(createElement(PromptLayoutEditor, { preset: withJailbreak, onChange: () => {}, tavernMode: false }));
  assert.equal(html.match(/data-layout-entry=/g)?.length, 3);
  for (const hidden of ["Lorebook (before)", "Conversation history", "Post-history instructions"]) assert.ok(!html.includes(`>${hidden}<`), hidden);
  assert.ok(!html.includes(en.layout.hintPlain));
  assert.ok(!html.includes(en.layout.optionsTitle));
  // in SillyTavern mode the same preset shows everything
  const full = render(createElement(PromptLayoutEditor, { preset: withJailbreak, onChange: () => {}, tavernMode: true }));
  assert.equal(full.match(/data-layout-entry=/g)?.length, 6);
  assert.ok(full.includes(en.layout.optionsTitle));
});

test("the persistent list keeps drag and advanced controls, with only the merged sheet editing content", () => {
  const html = render(createElement(PromptLayoutEditor, { preset: preset(), onChange: () => {} }));
  const list = html.slice(html.indexOf("<ul"), html.indexOf("</ul>"));
  assert.ok(html.includes(en.layout.tabEntries) && html.includes(en.layout.tabMerged));
  assert.ok(!html.includes(en.layout.hint) && !html.includes(en.layout.gestureHint));
  assert.equal(list.match(/draggable="true"/g)?.length, 5);
  assert.equal(html.match(new RegExp(`aria-label="${en.layout.advanced}"`, "g"))?.length, 5);
  assert.ok(!list.includes("aria-expanded") && !list.includes("<textarea"));
  assert.equal(html.match(/<textarea/g)?.length, 1);
  assert.match(html, /<textarea[^>]*>MAIN_TEXT<\/textarea>/);
});

const sheetPreset = orderedPreset(
  { identifier: "main", name: "Main Prompt", content: "First\nline" },
  { identifier: "style", name: "Style", content: "  Keep spaces  ", injection_order: 17 },
  { identifier: "example", name: "Example", role: "user", content: "Question?" },
);

test("merged fields contain only literal entry text and only later segments have unselectable labels", () => {
  const html = render(createElement(SeamlessMergedEditor, {
    entries: mergedSheetEntries(sheetPreset, false), preset: sheetPreset, onChange: () => {},
  }));
  assert.deepEqual([...html.matchAll(/<textarea[^>]*>(.*?)<\/textarea>/gs)].map((match) => match[1]),
    ["First\nline", "  Keep spaces  ", "Question?"]);
  assert.equal(html.match(/border-dashed/g)?.length, 2);
  assert.equal(html.match(/pointer-events-none/g)?.length, 2);
  assert.equal(html.match(/select-none/g)?.length, 2);
  assert.ok(html.includes(">Style<") && html.includes(">Example · User<"));
  assert.doesNotMatch(html, /===|[()（）]|>Main prompt<|Style · System/);
});

test("Chinese preview and role labels appear only when needed", async () => {
  await i18next.changeLanguage("zh-CN");
  try {
    const simple = render(createElement(PromptLayoutEditor, { preset: plain, tavernMode: false, onChange: () => {} }));
    assert.ok(simple.includes(">整篇合并<") && simple.includes(">5 字<"));
    assert.doesNotMatch(simple, /预览|Preview|aria-pressed/);
    const mixed = render(createElement(PromptLayoutEditor, { preset: sheetPreset, tavernMode: false, onChange: () => {} }));
    assert.ok(mixed.includes(">预览<") && mixed.includes(">Example · 用户<"));
    assert.doesNotMatch(mixed, /Style · 系统|===|[（）]/);
  } finally {
    await i18next.changeLanguage("en-US");
  }
});

test("one empty segment shows only its placeholder and no seam, zero segments show the empty state", () => {
  const single = orderedPreset({ identifier: "main", name: "Main Prompt", content: "" });
  const html = render(createElement(SeamlessMergedEditor, {
    entries: mergedSheetEntries(single, true), preset: single, onChange: () => {},
  }));
  assert.match(html, /<textarea[^>]*placeholder="Main prompt"[^>]*><\/textarea>/);
  assert.doesNotMatch(html, /border-dashed|>Main prompt<|===|[()（）]/);
  const empty = render(createElement(SeamlessMergedEditor, { entries: [], preset: single, onChange: () => {} }));
  assert.ok(empty.includes(en.layout.mergedEmpty));
  assert.doesNotMatch(empty, /<textarea/);
});

// Capture the real field handlers during the server render, before React strips events from the markup.
function renderFields(onChange: (preset: PromptPreset) => void) {
  const fields: ComponentProps<"textarea">[] = [];
  function collect(children: ReactNode) {
    Children.forEach(children, (node) => {
      if (!isValidElement<ComponentProps<"textarea">>(node)) return;
      if (node.type === "textarea") fields.push(node.props);
      else collect(node.props.children);
    });
  }
  function Sheet() {
    const sheet = SeamlessMergedEditor({ entries: mergedSheetEntries(sheetPreset, false), preset: sheetPreset, onChange });
    collect(sheet);
    return sheet;
  }
  render(createElement(Sheet));
  return fields;
}

test("typing updates only the selected entry verbatim and immediately refreshes its summary and total", () => {
  const original = structuredClone(sheetPreset);
  let updated = sheetPreset;
  const fields = renderFields((next) => { updated = next; });
  const content = "  中文输入\n{{date}} === raw ===  \n";
  fields[1].onChange!({ currentTarget: { value: content } } as React.ChangeEvent<HTMLTextAreaElement>);
  assert.deepEqual(updated, {
    ...original,
    prompts: [original.prompts[0], { ...original.prompts[1], content }, original.prompts[2]],
  });
  assert.deepEqual(sheetPreset, original);
  const html = render(createElement(PromptLayoutEditor, { preset: updated, tavernMode: false, onChange: () => {} }));
  assert.ok(html.includes("System · 中文输入 {{date}} === raw ==="));
  assert.ok(html.includes(`>${content.length}<`));
  assert.ok(html.includes(`>${content.length + "First\nline".length + "Question?".length} chars<`));
});

test("up and down cross only collapsed segment boundaries and leave composition and selections alone", () => {
  const fields = renderFields(() => {});
  const actions: unknown[] = [];
  const areas = fields.map(({ value }, index) => ({
    value: String(value),
    focus: () => actions.push(index),
    setSelectionRange: (start: number, end: number) => actions.push([start, end]),
    scrollIntoView: () => {},
  }));
  function press(index: number, key: string, start: number, end = start, isComposing = false) {
    fields[index].onKeyDown!({
      key,
      nativeEvent: { isComposing },
      currentTarget: { ...areas[index], selectionStart: start, selectionEnd: end, parentElement: { querySelectorAll: () => areas } },
      preventDefault: () => actions.push("handled"),
    } as unknown as React.KeyboardEvent<HTMLTextAreaElement>);
  }
  const end = areas[1].value.length;
  press(1, "ArrowUp", 0, 0, true);
  press(1, "ArrowDown", end, end, true);
  press(1, "ArrowUp", 0, 2);
  press(1, "ArrowDown", 1, end);
  press(1, "ArrowDown", end - 1);
  press(1, "ArrowUp", 1);
  press(0, "ArrowUp", 0);
  press(2, "ArrowDown", areas[2].value.length);
  assert.deepEqual(actions, []);
  press(1, "ArrowUp", 0);
  press(1, "ArrowDown", end);
  assert.deepEqual(actions, ["handled", 0, [areas[0].value.length, areas[0].value.length], "handled", 2, [0, 0]]);
});

test("preview squashes adjacent system text across extracted depth entries, places depth around history, and never rewrites macros", () => {
  const source = withEntryEnabled(orderedPreset(
    { identifier: "main", content: "A" },
    { identifier: "skip", content: "DISABLED" },
    { identifier: "empty", content: "" },
    { identifier: "second", content: "B" },
    { identifier: "question", role: "user", content: "{{ User }}" },
    { identifier: "reply", role: "assistant", content: "{{char}}" },
    { identifier: "relative", content: "C" },
    { identifier: "depthZero", injection_position: 1, injection_depth: 0, content: "Z0" },
    { identifier: "depth", injection_position: 1, injection_depth: 2, content: "D2" },
    { identifier: "clock", content: "{{date}} {{time}} {{unknown}}" },
    { identifier: "chatHistory", marker: true },
    { identifier: "after", content: "E" },
    { identifier: "jailbreak", name: "Post-History Instructions", content: "F" },
  ), "skip", false);
  const original = structuredClone(source);
  const layout = visibleLayoutEntries(source, true);
  const html = render(createElement(PromptPreview, { layout, squash: true, messageTemplate: "[{{ role }}] {{ message }}" }));
  assert.match(html, />A\nB</);
  assert.match(html, />User<.*>Assistant<.*>C\n\d{4}-\d\d-\d\d \d\d:\d\d {{unknown}}<.*depth 2.*>D2<.*Conversation history.*Filled in automatically.*depth 0.*>Z0<.*>E<.*System · Post-history instructions.*>F<.*\[{{ role }}] {{ message }}/s);
  assert.doesNotMatch(html, /DISABLED|{{date}}|{{time}}|{{ User }}|{{char}}/);
  const separate = render(createElement(PromptPreview, { layout, squash: false }));
  assert.match(separate, />A<.*>B</);
  assert.deepEqual(source, original);
});

test("the advanced dialog fields leave the content out, and keep-original only in SillyTavern mode", () => {
  const noop = () => {};
  const main = preset().prompts[1];
  const advanced = render(createElement(PromptEntryFields, { entry: main, scope: "layout", onChange: noop, showContent: false }));
  assert.ok(advanced.includes(en.layout.entryName) && advanced.includes(en.layout.position) && advanced.includes(en.layout.triggers));
  assert.ok(advanced.includes(en.layout.forbidOverrides));
  assert.ok(!advanced.includes(en.layout.entryContent));
  const plain = render(createElement(PromptEntryFields, { entry: main, scope: "layout", onChange: noop, showContent: false, showForbidOverrides: false }));
  assert.ok(!plain.includes(en.layout.forbidOverrides));
});

test("adding an entry through the editor's rule puts it before the memory marker", () => {
  const next = withEntryAdded(
    { ...preset(), prompts: [...preset().prompts, { identifier: "rikkihubContext", marker: true }], prompt_order: [{ character_id: 100001, order: [{ identifier: "main", enabled: true }, { identifier: "rikkihubContext", enabled: true }] }] },
    newPromptTextEntry("x"),
  );
  assert.deepEqual(next.prompt_order[0].order.map((item) => item.identifier).slice(-2), [next.prompts.at(-1)!.identifier, "rikkihubContext"]);
});

test("entry fields: in chat shows depth and order, library entries show the anchor and priority", () => {
  const noop = () => {};
  const relative = render(createElement(PromptEntryFields, { entry: newLibraryEntry("n"), scope: "library", onChange: noop }));
  assert.ok(relative.includes(en.layout.anchor));
  assert.ok(relative.includes(en.layout.priority));
  assert.ok(!relative.includes(en.layout.depthHint));

  const inChat = render(createElement(PromptEntryFields, {
    entry: { ...newLibraryEntry("n"), injection_position: 1, injection_depth: 9, injection_order: 3 }, scope: "library", onChange: noop,
  }));
  assert.ok(inChat.includes(en.layout.depthHint));
  assert.ok(inChat.includes('value="9"'));
  assert.ok(!inChat.includes(en.layout.anchor));

  // "Keep this text" only for built-in (system prompt) entries in a layout
  const builtin = { identifier: "main", name: "Main Prompt", system_prompt: true, marker: false };
  assert.ok(render(createElement(PromptEntryFields, { entry: builtin, scope: "layout", onChange: noop })).includes(en.layout.forbidOverrides));
  assert.ok(!render(createElement(PromptEntryFields, { entry: builtin, scope: "library", onChange: noop })).includes(en.layout.forbidOverrides));
  assert.ok(!render(createElement(PromptEntryFields, { entry: { ...builtin, system_prompt: false }, scope: "layout", onChange: noop })).includes(en.layout.forbidOverrides));
});

const worldEntry = (patch: Partial<WorldInfoEntry> = {}): WorldInfoEntry => ({
  uid: 1, key: ["dragon", "wyrm"], keysecondary: [], comment: "Dragons", content: "BODY", constant: false, vectorized: false, selective: false,
  selectiveLogic: 0, addMemo: false, order: 100, position: 0, disable: false, ignoreBudget: false, excludeRecursion: false, preventRecursion: false,
  matchPersonaDescription: false, matchCharacterDescription: false, matchCharacterPersonality: false, matchCharacterDepthPrompt: false,
  matchScenario: false, matchCreatorNotes: false, delayUntilRecursion: 0, probability: 100, useProbability: true, depth: 4, outletName: "",
  group: "", groupOverride: false, groupWeight: 100, scanDepth: null, caseSensitive: null, matchWholeWords: null, useGroupScoring: null,
  automationId: "", role: 0, sticky: null, cooldown: null, delay: null, triggers: [], ...patch,
});

test("world info entry editor: seven groups, conditional fields appear with their values", () => {
  const noop = () => {};
  const base = render(createElement(WorldInfoEntryEditor, { entry: worldEntry(), onChange: noop }));
  for (const key of ["sectionBasic", "sectionTrigger", "sectionPosition", "sectionRecursion", "sectionGroup", "sectionTiming", "sectionFilter"] as const) {
    assert.ok(base.includes(en.worldinfo[key]), key);
  }
  // only the first group is open: its fields are there, the others' are folded away
  assert.ok(base.includes('value="dragon, wyrm"') || base.includes(">dragon, wyrm<"));
  assert.ok(base.includes("BODY"));
  assert.ok(!base.includes(en.worldinfo.logic));
  assert.ok(!base.includes(en.worldinfo.probability));
  // the secondary rule only matters once there are secondary keywords
  assert.ok(render(createElement(WorldInfoEntryEditor, { entry: worldEntry({ keysecondary: ["cave"] }), onChange: noop })).includes(en.worldinfo.logic));
});

test("regex scripts reorder by taking the target's place", () => {
  const [a, b, c] = ["a", "b", "c"].map((name) => ({ ...newRegexScript(name), id: name }));
  assert.deepEqual(reorderScripts([a, b, c], "c", "a").map((s) => s.id), ["c", "a", "b"]);
  assert.deepEqual(reorderScripts([a, b, c], "a", "c").map((s) => s.id), ["b", "c", "a"]);
  const same = [a, b, c];
  assert.equal(reorderScripts(same, "a", "a"), same);
  assert.equal(reorderScripts(same, "a", "zzz"), same);
});

function flatten(tree: unknown, prefix = ""): string[] {
  if (typeof tree !== "object" || tree === null) return [prefix];
  return Object.entries(tree).flatMap(([key, value]) => flatten(value, prefix ? `${prefix}.${key}` : key));
}

test("both locales carry the same tavern keys", () => {
  assert.deepEqual(flatten(zh).sort(), flatten(en).sort());
});

test("every tavern key a component asks for exists", () => {
  const roots = ["../../web-settings/web-ui/components/tavern", "../../web-settings/web-ui/routes", "../app/components"];
  const have = new Set(flatten(en));
  const missing: string[] = [];
  const walk = (dir: URL) => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const url = new URL(entry.name + (entry.isDirectory() ? "/" : ""), dir);
      if (entry.isDirectory()) { walk(url); continue; }
      if (!entry.name.endsWith(".tsx")) continue;
      const source = readFileSync(url, "utf8");
      // Files that also read another namespace (the extensions page) are checked by their own keys
      if (!source.includes('useTranslation("tavern")') || source.includes('useTranslation("settings")')) continue;
      for (const match of source.matchAll(/\bt\(\s*["`]([A-Za-z0-9_.]+)["`]/g)) {
        if (!have.has(match[1])) missing.push(`${entry.name}: ${match[1]}`);
      }
    }
  };
  for (const root of roots) walk(new URL(root + "/", import.meta.url));
  assert.deepEqual(missing, []);
});

test("literal macro examples in the texts survive interpolation", () => {
  assert.ok(i18next.t("regex.replaceHint").includes("{{macros}}"));
  assert.ok(i18next.t("worldinfo.outletHint").includes("{{outlet::name}}"));
});
