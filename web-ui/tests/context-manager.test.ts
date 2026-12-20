import assert from "node:assert/strict";
import { register } from "node:module";
import test from "node:test";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import i18next from "i18next";
import { cloneElement, createElement, type ReactElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { initReactI18next } from "react-i18next";
import { MemoryRouter } from "react-router";

import enPage from "../app/locales/en-US/page.json";
import zhPage from "../app/locales/zh-CN/page.json";
import type { ContextPreview, ContextSection } from "../app/components/context-manager";

register("./helpers/css-stub-loader.mjs", import.meta.url);
register("./helpers/svg-stub-loader.mjs", import.meta.url);

const {
  ContextManager,
  ContextSectionBody,
  defaultMainPromptForPreview,
  resolveContextOriginUrl,
} = await import("../app/components/context-manager");

await i18next.use(initReactI18next).init({
  lng: "zh-CN",
  resources: {
    "zh-CN": { page: zhPage },
    "en-US": { page: enPage },
  },
  interpolation: { escapeValue: false },
});

function render(element: ReactElement, client = new QueryClient()) {
  return renderToStaticMarkup(createElement(QueryClientProvider, { client }, createElement(MemoryRouter, {}, element)));
}

function renderManager(
  preview: ContextPreview,
  options: {
    tab?: "preview" | "records" | "adjust";
    role?: string;
    busy?: boolean;
    freehandAgy?: boolean;
    onCompress?: () => void;
  } = {},
) {
  const client = new QueryClient();
  client.setQueryDefaults(["context-preview"], { initialData: preview });
  client.setQueryDefaults(["context-roles"], { initialData: { main: "", companion: "协作者" } });
  function InlineManager() {
    const dialog = ContextManager({
      conversationId: "chat-1",
      target: { tab: options.tab ?? "preview", role: options.role ?? preview.role },
      draft: [],
      busy: options.busy ?? false,
      freehandAgy: options.freehandAgy,
      onCompress: options.onCompress,
      close: () => {},
    });
    return cloneElement(dialog, {}, dialog.props.children.props.children);
  }
  return render(createElement(InlineManager), client);
}

function collectKeyPaths(obj: unknown, prefix = ""): string[] {
  if (typeof obj !== "object" || obj === null || Array.isArray(obj)) return [prefix];
  return Object.entries(obj as Record<string, unknown>)
    .flatMap(([key, value]) => collectKeyPaths(value, prefix ? `${prefix}.${key}` : key))
    .sort();
}

test("resolveContextOriginUrl strictly enforces honest reachable routes", () => {
  assert.equal(resolveContextOriginUrl("assistant/a-1"), "/settings/assistants/a-1");
  assert.equal(resolveContextOriginUrl("memory/a-1"), "/settings/assistants/a-1");
  assert.equal(resolveContextOriginUrl("generic_subagent/a-1"), "/settings/assistants/a-1");
  assert.equal(resolveContextOriginUrl("workspace/ws 1"), "/workspaces/ws%201");
  assert.equal(resolveContextOriginUrl("book/b-1"), "/settings/lorebooks/b-1");
  assert.equal(resolveContextOriginUrl("character/c-1"), "/settings/characters/c-1");
  assert.equal(resolveContextOriginUrl("subagent/preset-1"), "/settings/subagent-presets");
  assert.equal(resolveContextOriginUrl("skills"), "/settings/skills");
  assert.equal(resolveContextOriginUrl("tools"), "/settings/tool-execution");
  assert.equal(resolveContextOriginUrl("library"), "/settings/extensions");
  assert.equal(resolveContextOriginUrl("dice"), "/settings/extensions");

  // Unreachable on Web or invalid: must never become fake blue links
  assert.equal(resolveContextOriginUrl("cli"), undefined);
  assert.equal(resolveContextOriginUrl("conversation"), undefined);
  assert.equal(resolveContextOriginUrl("role/main"), undefined);
  assert.equal(resolveContextOriginUrl("workspace/"), undefined);
  assert.equal(resolveContextOriginUrl("assistant/"), undefined);
  assert.equal(resolveContextOriginUrl(null), undefined);
  assert.equal(resolveContextOriginUrl(undefined), undefined);
});

test("ContextSectionBody renders multi-segment merged view with dashed dividers, select-none labels, and honest links", () => {
  const section: ContextSection = {
    kind: "prompt",
    title: "SYSTEM",
    text: "你是严谨的工程助手\n\n<workspace>\nDebian 12 · /workspace\n</workspace>\n\n<workspace_instructions>\nAGENTS rule\n</workspace_instructions>",
    source: "RikkiHub",
    messageId: null,
    tokens: 320,
    omitted: null,
    delivery: null,
    origin: "assistant/a1",
    segments: [
      { kind: "assistant_prompt", label: "main", text: "你是严谨的工程助手", origin: "assistant/a1" },
      { kind: "workspace_reminder", label: "Notes", text: "<workspace>\nDebian 12 · /workspace\n</workspace>", origin: "workspace/ws-1" },
      { kind: "workspace_instructions", label: "AGENTS.md", text: "<workspace_instructions>\nAGENTS rule\n</workspace_instructions>", origin: "workspace/ws-1" },
      { kind: "history_guide", label: "", text: "Follow prior trace", origin: "cli" },
    ],
  };

  const html = render(createElement(ContextSectionBody, { section }));
  assert.match(html, /data-testid="context-merged-segments"/);
  assert.match(html, /select-text/);
  assert.equal((html.match(/data-testid="context-segment-header"/g) ?? []).length, 1);
  assert.equal((html.match(/data-testid="context-segment-divider"/g) ?? []).length, 3);
  assert.match(html, /border-t border-dashed/);
  assert.match(html, /select-none/);
  assert.match(html, /href="\/settings\/assistants\/a1"[^>]*>.*助手提示词/);
  assert.match(html, /href="\/workspaces\/ws-1"[^>]*>.*工作区与环境提示 · Notes/);
  assert.match(html, /href="\/workspaces\/ws-1"[^>]*>.*工作区 AGENTS\.md/);
  assert.match(html, /&lt;workspace&gt;[\s\S]*Debian 12 · \/workspace[\s\S]*&lt;\/workspace&gt;/);
  // "cli" origin has no Web route -> rendered as plain label, never a link
  assert.match(html, /data-testid="context-segment-label"[^>]*>历史引导/);
  assert.doesNotMatch(html, /href="[^"]*cli"/);
});

test("preview shows localized roles, collapsed segment path summary, three-state meter, freehand reason, and unified compress label", () => {
  const basePreview: ContextPreview = {
    role: "main",
    cli: false,
    meter: { used: 12345, window: 128000, threshold: 96000, basis: "auto", estimated: false, model: "deepseek-chat" },
    tools: ["bash", "read_file"],
    sections: [
      {
        kind: "prompt",
        title: "SYSTEM",
        text: "主提示词\n\n<workspace>env</workspace>",
        source: "RikkiHub",
        messageId: null,
        tokens: 1840,
        omitted: null,
        delivery: null,
        origin: "assistant/a1",
        segments: [
          { kind: "assistant_prompt", label: "", text: "主提示词", origin: "assistant/a1" },
          { kind: "memory", label: "", text: "<memory/>", origin: "memory/a1" },
          { kind: "workspace_reminder", label: "", text: "<workspace>env</workspace>", origin: "workspace/w1" },
          { kind: "workspace_instructions", label: "AGENTS.md", text: "<workspace_instructions/>", origin: "workspace/w1" },
        ],
      },
      {
        kind: "history",
        title: "USER",
        text: "被略去的消息",
        source: "history",
        messageId: "m-old",
        tokens: 20,
        omitted: "freehand",
        delivery: null,
        origin: null,
      },
      {
        kind: "history",
        title: "ASSISTANT",
        text: "超出预算的历史",
        source: "history",
        messageId: "m-budget",
        tokens: 30,
        omitted: "budget",
        delivery: null,
        origin: null,
      },
      {
        kind: "world_info",
        title: "条目 A",
        text: "超出世界书预算",
        source: "book",
        messageId: null,
        tokens: 40,
        omitted: "budget",
        delivery: null,
        origin: null,
      },
    ],
  };

  const measuredHtml = renderManager(basePreview, { onCompress: () => {} });
  assert.match(measuredHtml, /12,345 \/ 128,000 tokens/);
  assert.match(measuredHtml, /9\.6%/);
  assert.match(measuredHtml, /上次回复实测/);
  assert.match(measuredHtml, /deepseek-chat/);
  assert.match(measuredHtml, /data-testid="context-section-segment-summary"[^>]*>助手提示词 · 记忆 · 工作区与环境提示 · 工作区 AGENTS\.md/);
  assert.match(measuredHtml, />系统</);
  assert.match(measuredHtml, />你</);
  assert.match(measuredHtml, />助手</);
  assert.match(measuredHtml, /Freehand 工作稿已略去/);
  assert.match(measuredHtml, /上下文预算不足/);
  assert.match(measuredHtml, /世界书 token 预算不足/);
  assert.match(measuredHtml, />压缩历史</);

  const estimatedHtml = renderManager({
    ...basePreview,
    meter: { used: 2140, window: 128000, threshold: 96000, basis: "auto", estimated: true, model: "deepseek-chat" },
  });
  assert.match(estimatedHtml, /≈ 2,140 \/ 128,000 tokens/);
  assert.match(estimatedHtml, /下一轮估算/);
  assert.doesNotMatch(estimatedHtml, /上次回复实测/);

  const pendingHtml = renderManager({
    ...basePreview,
    meter: { used: null, window: 128000, threshold: null, basis: "unknown", estimated: false, model: "deepseek-chat" },
  });
  assert.match(pendingHtml, /用量待更新 \/ 128,000 tokens/);
  assert.doesNotMatch(pendingHtml, /上次回复实测|下一轮估算/);

  const expertHtml = renderManager({
    ...basePreview,
    role: "expert:00000000-0000-0000-0000-000000000000",
  });
  assert.doesNotMatch(expertHtml, /data-testid="context-meter"/);
});

test("adjustments tab uses positive tool checkboxes, prefills real prompt, hides meter, and shows honest notices", () => {
  const preview: ContextPreview = {
    role: "main",
    cli: false,
    meter: { used: 5000, window: 128000, basis: "auto", estimated: false, model: "m" },
    tools: ["bash", "read_file"],
    policy: {
      prompt: null,
      variables: {},
      disabledTools: ["bash"],
      excluded: [],
      corrections: {},
      invalidated: [],
      compressionHint: null,
      temporary: { "role/prompt": { replacement: "override" } },
    },
    freehand: {
      active: true,
      pending: false,
      canUndo: true,
      omittedTurnCount: 1,
      customBlockCount: 1,
      attachedImageCount: 0,
      messages: [],
    },
    sections: [
      {
        kind: "prompt",
        title: "SYSTEM",
        text: "真实助手主提示词\n\n<workspace>env</workspace>",
        source: "RikkiHub",
        messageId: null,
        tokens: 100,
        omitted: null,
        delivery: null,
        origin: "assistant/a1",
        segments: [
          { kind: "assistant_prompt", label: "", text: "真实助手主提示词", origin: "assistant/a1" },
          { kind: "workspace_reminder", label: "", text: "<workspace>env</workspace>", origin: "workspace/w1" },
        ],
      },
    ],
  };

  assert.equal(defaultMainPromptForPreview(preview), "真实助手主提示词");

  const html = renderManager(preview, { tab: "adjust" });
  assert.doesNotMatch(html, /data-testid="context-meter"/);
  assert.match(html, /可用工具 · 已启用 1\/2/);
  assert.match(html, /取消勾选仅在本角色禁用/);
  // Positive semantics: disabled "bash" is unchecked, enabled "read_file" is checked
  assert.match(html, /<input type="checkbox"\/>bash/);
  assert.match(html, /<input type="checkbox" checked=""\/>read_file/);
  assert.match(html, /data-testid="context-edit-clears-freehand"/);
  assert.match(html, /data-testid="context-reset-keeps-rules"/);
  // Save button uses aria-disabled when no unsaved changes
  assert.match(html, /aria-disabled="true"[^>]*>保存并预览/);

  const expertHtml = renderManager({ ...preview, role: "expert:11111111-1111-1111-1111-111111111111" }, { tab: "adjust" });
  assert.doesNotMatch(expertHtml, /压缩参考值（tokens）/);
  assert.doesNotMatch(expertHtml, /type="number"/);
  assert.doesNotMatch(expertHtml, /data-testid="context-edit-clears-freehand"/);

  const defaultPolicyHtml = renderManager(
    { ...preview, policy: { prompt: null, variables: {}, disabledTools: [], excluded: [], corrections: {}, invalidated: [], compressionHint: null } },
    { tab: "adjust" },
  );
  assert.match(defaultPolicyHtml, /aria-disabled="true"[^>]*>恢复默认/);
  assert.match(defaultPolicyHtml, /aria-disabled="true"[^>]*>保存并预览/);
  assert.doesNotMatch(defaultPolicyHtml, /data-testid="context-reset-keeps-rules"/);
});

test("zh-CN and en-US context locale keys stay 100% symmetric", () => {
  assert.deepEqual(collectKeyPaths(zhPage.context), collectKeyPaths(enPage.context));
  assert.deepEqual(
    collectKeyPaths(zhPage.conversations.context_usage),
    collectKeyPaths(enPage.conversations.context_usage),
  );
  assert.equal(zhPage.conversations.context_usage.open_compress, "压缩历史");
  assert.equal(enPage.conversations.context_usage.open_compress, "Compress history");
});
