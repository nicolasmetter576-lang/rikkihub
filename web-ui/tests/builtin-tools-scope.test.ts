import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

import { resolveEffectiveProvider } from "../app/hooks/use-current-model";
import { shouldShowBuiltInSearch, supportsBuiltInSearch } from "../app/components/input/search-picker";
import {
  getBuiltInToolScope,
  resolveEffectiveProviderScope,
} from "../app/overlay/lib/settings";
import type { ProviderModel, ProviderProfile } from "../app/types";
import enInput from "../app/locales/en-US/input.json";
import zhInput from "../app/locales/zh-CN/input.json";
import enSettings from "../app/overlay/locales/en-US/settings.json";
import zhSettings from "../app/overlay/locales/zh-CN/settings.json";

const openaiChat: ProviderProfile = {
  id: "p-oa-chat",
  type: "openai",
  name: "OpenAI Chat",
  enabled: true,
  useResponseApi: false,
  models: [],
};

const openaiResponses: ProviderProfile = {
  id: "p-oa-resp",
  type: "openai",
  name: "OpenAI Responses",
  enabled: true,
  useResponseApi: true,
  models: [],
};

const claudeProvider: ProviderProfile = {
  id: "p-claude",
  type: "claude",
  name: "Claude",
  enabled: true,
  models: [],
};

const googleProvider: ProviderProfile = {
  id: "p-google",
  type: "google",
  name: "Google",
  enabled: true,
  models: [],
};

const codexProvider: ProviderProfile = {
  id: "p-codex",
  type: "codex",
  name: "Codex",
  enabled: true,
  models: [],
};

const antigravityProvider: ProviderProfile = {
  id: "p-ag",
  type: "antigravity",
  name: "Antigravity",
  enabled: true,
  models: [],
};

const antigravityCliProvider: ProviderProfile = {
  id: "p-ag-cli",
  type: "antigravity_cli",
  name: "Antigravity CLI",
  enabled: true,
  needsBinding: false,
  catalog: {},
  models: [],
};

const siwcProvider: ProviderProfile = {
  id: "p-siwc",
  type: "siwc",
  name: "ChatGPT",
  enabled: true,
  models: [],
};

const devinProvider: ProviderProfile = {
  id: "p-devin",
  type: "devin",
  name: "Devin",
  enabled: true,
  models: [],
};

test("resolveEffectiveProvider prefers model.providerOverwrite over parent provider", () => {
  const modelWithOverwrite: ProviderModel = {
    id: "m1",
    modelId: "gemini-2.5-pro",
    displayName: "Gemini",
    type: "CHAT",
    providerOverwrite: openaiChat,
  };
  assert.equal(resolveEffectiveProvider(modelWithOverwrite, googleProvider), openaiChat);

  const modelWithoutOverwrite: ProviderModel = {
    id: "m2",
    modelId: "gpt-4o",
    displayName: "GPT-4o",
    type: "CHAT",
  };
  assert.equal(resolveEffectiveProvider(modelWithoutOverwrite, openaiResponses), openaiResponses);

  // Unknown/opaque overwrite must not silently lie by falling back to parent provider
  const modelWithOpaqueOverwrite: ProviderModel = {
    id: "m3",
    modelId: "custom",
    displayName: "Custom",
    type: "CHAT",
    providerOverwrite: {},
  };
  assert.equal(resolveEffectiveProvider(modelWithOpaqueOverwrite, googleProvider), null);
});

test("search-picker judges built-in search by effective provider protocol, not model name", () => {
  assert.equal(supportsBuiltInSearch(googleProvider), true);
  assert.equal(supportsBuiltInSearch(claudeProvider), true);
  assert.equal(supportsBuiltInSearch(codexProvider), true);
  assert.equal(supportsBuiltInSearch(siwcProvider), true);
  assert.equal(supportsBuiltInSearch(antigravityProvider), true);
  assert.equal(supportsBuiltInSearch(openaiResponses), true);
  assert.equal(supportsBuiltInSearch(openaiChat), false);
  assert.equal(supportsBuiltInSearch(devinProvider), false);
  assert.equal(supportsBuiltInSearch(antigravityCliProvider), false);
  assert.equal(supportsBuiltInSearch(null), false);

  // Gemini alias on OpenAI Chat Completions must NOT get built-in search unless already checked
  const geminiOnOpenAIChat: ProviderModel = {
    id: "m-gem",
    modelId: "gemini-2.5-pro",
    displayName: "Gemini via Proxy",
    type: "CHAT",
    tools: [],
  };
  assert.equal(shouldShowBuiltInSearch(null, geminiOnOpenAIChat, openaiChat), false);

  // Already checked BuiltInTools.Search always stays visible so the user can turn it off
  const orphanedSearchModel: ProviderModel = {
    ...geminiOnOpenAIChat,
    tools: [{ type: "search" }],
  };
  assert.equal(shouldShowBuiltInSearch(null, orphanedSearchModel, openaiChat), true);

  // Non-Gemini model on OpenAI Responses or Claude gets built-in search
  const claudeModel: ProviderModel = {
    id: "m-claude",
    modelId: "claude-sonnet-4",
    displayName: "Claude Sonnet",
    type: "CHAT",
    tools: [],
  };
  assert.equal(shouldShowBuiltInSearch(null, claudeModel, claudeProvider), true);
  assert.equal(shouldShowBuiltInSearch(null, claudeModel, openaiResponses), true);

  // Model with providerOverwrite overriding OpenAI Chat -> OpenAI Responses
  const overriddenModel: ProviderModel = {
    ...claudeModel,
    providerOverwrite: openaiResponses,
  };
  const effective = resolveEffectiveProvider(overriddenModel, openaiChat);
  assert.equal(shouldShowBuiltInSearch(null, overriddenModel, effective), true);

  // Verify obsolete isGeminiModel heuristic is completely removed
  const searchPickerSource = readFileSync(
    new URL("../app/components/input/search-picker.tsx", import.meta.url),
    "utf8",
  );
  assert.doesNotMatch(searchPickerSource, /isGeminiModel/);
});

test("web-settings built-in tool scope matrix matches Section 2.1/2.2 truth table", () => {
  const chatModel: ProviderModel = {
    id: "m-chat",
    modelId: "gemini-alias",
    displayName: "Model",
    type: "CHAT",
  };

  // Google (non-CLI)
  assert.equal(getBuiltInToolScope("search", chatModel, { type: "google" }), "supported");
  assert.equal(getBuiltInToolScope("url_context", chatModel, { type: "google" }), "supported");
  assert.equal(getBuiltInToolScope("image_generation", chatModel, { type: "google" }), "google_image");

  // OpenAI Responses vs Chat Completions
  assert.equal(getBuiltInToolScope("search", chatModel, { type: "openai", useResponseApi: true }), "supported");
  assert.equal(getBuiltInToolScope("url_context", chatModel, { type: "openai", useResponseApi: true }), "ignored");
  assert.equal(getBuiltInToolScope("image_generation", chatModel, { type: "openai", useResponseApi: true }), "supported");

  assert.equal(getBuiltInToolScope("search", chatModel, { type: "openai", useResponseApi: false }), "ignored");
  assert.equal(getBuiltInToolScope("url_context", chatModel, { type: "openai", useResponseApi: false }), "ignored");
  assert.equal(getBuiltInToolScope("image_generation", chatModel, { type: "openai", useResponseApi: false }), "ignored");

  // Codex
  assert.equal(getBuiltInToolScope("search", chatModel, { type: "codex" }), "supported");
  assert.equal(getBuiltInToolScope("url_context", chatModel, { type: "codex" }), "ignored");
  assert.equal(getBuiltInToolScope("image_generation", chatModel, { type: "codex" }), "supported");

  // SIWC & Claude
  for (const type of ["siwc", "claude"] as const) {
    assert.equal(getBuiltInToolScope("search", chatModel, { type }), "supported");
    assert.equal(getBuiltInToolScope("url_context", chatModel, { type }), "ignored");
    assert.equal(getBuiltInToolScope("image_generation", chatModel, { type }), "ignored");
  }

  // Account-based Antigravity vs CLI
  assert.equal(getBuiltInToolScope("search", chatModel, { type: "antigravity" }), "antigravity");
  assert.equal(getBuiltInToolScope("url_context", chatModel, { type: "antigravity" }), "antigravity");
  assert.equal(getBuiltInToolScope("image_generation", chatModel, { type: "antigravity" }), "ignored");

  for (const type of ["devin", "antigravity_cli"] as const) {
    assert.equal(getBuiltInToolScope("search", chatModel, { type }), "ignored");
    assert.equal(getBuiltInToolScope("url_context", chatModel, { type }), "ignored");
    assert.equal(getBuiltInToolScope("image_generation", chatModel, { type }), "ignored");
  }

  // providerOverwrite wins over parent provider
  const overriddenToCodex: ProviderModel = {
    ...chatModel,
    providerOverwrite: { type: "codex" },
  };
  assert.equal(getBuiltInToolScope("image_generation", overriddenToCodex, { type: "google" }), "supported");

  // Unrecognized/opaque providerOverwrite falls back to neutral (never guesses from model name)
  const opaqueOverwrite: ProviderModel = {
    ...chatModel,
    providerOverwrite: { custom: true },
  };
  assert.equal(resolveEffectiveProviderScope(opaqueOverwrite, { type: "google" }), null);
  assert.equal(getBuiltInToolScope("search", opaqueOverwrite, { type: "google" }), "neutral");
  assert.equal(getBuiltInToolScope("url_context", opaqueOverwrite, { type: "google" }), "neutral");
  assert.equal(getBuiltInToolScope("image_generation", opaqueOverwrite, { type: "google" }), "neutral");

  // Non-CHAT models mark built-in tools ignored
  const imageModel: ProviderModel = { ...chatModel, type: "IMAGE" };
  assert.equal(getBuiltInToolScope("image_generation", imageModel, { type: "codex" }), "ignored");
});

test("web-settings provider detail keeps checkboxes unlocked and locales complete", () => {
  const source = readFileSync(
    new URL("../app/overlay/routes/settings.providers.$id.tsx", import.meta.url),
    "utf8",
  );
  const block = source.slice(
    source.indexOf('aria-label={t("providers.fields.builtin_tools")}'),
    source.indexOf('label={t("providers.fields.custom_headers")}'),
  );
  assert.ok(block.includes("getBuiltInToolScope(item, modelDraft, providerScope)"));
  assert.doesNotMatch(block, /disabled=/, "ignored built-in tool checkboxes must stay toggleable");

  assert.deepEqual(
    Object.keys(enSettings.providers.builtin_tools).sort(),
    Object.keys(zhSettings.providers.builtin_tools).sort(),
  );
  assert.ok(enInput.search.builtin_unsupported_hint);
  assert.ok(zhInput.search.builtin_unsupported_hint);
});
