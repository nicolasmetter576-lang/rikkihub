import assert from "node:assert/strict";
import test from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { MemoryRouter } from "react-router";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";

import {
  buildOnboardingSetupPayload,
  defaultBaseUrlForProviderType,
  DesktopOnboardingCard,
  normalizeProbedModels,
  shouldShowDesktopOnboarding,
} from "../app/components/desktop-onboarding-card";
import { useSettingsStore } from "../app/stores";
import type { Settings } from "../app/types";
import enPage from "../app/locales/en-US/page.json";

await i18next.use(initReactI18next).init({
  lng: "en-US",
  defaultNS: "page",
  resources: { "en-US": { page: enPage } },
  interpolation: { escapeValue: false },
});

function desktopSettings(providers: Settings["providers"]): Settings {
  return {
    runtime: {
      host: "desktop",
      capabilities: ["chat", "providers", "models", "assistants", "folders", "search", "attachments", "desktopDrafts"],
      draftStorage: "server",
    },
    dynamicColor: false,
    themeId: "default",
    developerMode: false,
    displaySetting: {
      userNickname: "User",
      showUserAvatar: false,
      showModelName: true,
      showTokenUsage: false,
      showThinkingContent: true,
      autoCloseThinking: false,
      codeBlockAutoWrap: false,
      codeBlockAutoCollapse: false,
      showLineNumbers: false,
      sendOnEnter: true,
      enableAutoScroll: true,
      fontSizeRatio: 1,
      pasteLongTextAsFile: false,
      pasteLongTextThreshold: 1000,
    },
    favoriteModels: [],
    chatModelId: "",
    assistantId: "a1",
    providers,
    assistants: [{ id: "a1", name: "Default", tags: [] }],
    assistantTags: [],
    mcpServers: [],
    searchServices: [],
    searchServiceSelected: 0,
  };
}

function setStoreSettings(settings: Settings | null) {
  useSettingsStore.setState({ settings });
  Object.assign(useSettingsStore.getInitialState(), { settings });
}

test("onboarding visibility triggers only on desktop without an enabled CHAT model", () => {
  assert.equal(shouldShowDesktopOnboarding(null), false);
  assert.equal(shouldShowDesktopOnboarding({ providers: [] }), false);

  // Desktop with no providers -> show
  assert.equal(shouldShowDesktopOnboarding(desktopSettings([])), true);

  // Desktop with only disabled provider -> show
  assert.equal(
    shouldShowDesktopOnboarding(
      desktopSettings([
        {
          id: "p1",
          type: "openai",
          enabled: false,
          name: "Disabled",
          models: [{ id: "m1", modelId: "gpt-4o", displayName: "GPT-4o", type: "CHAT" }],
        },
      ]),
    ),
    true,
  );

  // Desktop with enabled provider containing only EMBEDDING model -> show
  assert.equal(
    shouldShowDesktopOnboarding(
      desktopSettings([
        {
          id: "p1",
          type: "openai",
          enabled: true,
          name: "Embed Only",
          models: [{ id: "m1", modelId: "text-embedding-3-small", displayName: "Embed", type: "EMBEDDING" }],
        },
      ]),
    ),
    true,
  );

  // Desktop with enabled CHAT model -> hide immediately
  assert.equal(
    shouldShowDesktopOnboarding(
      desktopSettings([
        {
          id: "p1",
          type: "openai",
          enabled: true,
          name: "Ready",
          models: [{ id: "m1", modelId: "gpt-4o-mini", displayName: "GPT-4o mini", type: "CHAT" }],
        },
      ]),
    ),
    false,
  );
});

test("DesktopOnboardingCard renders on zero-model desktop and disappears with zero DOM once configured", () => {
  setStoreSettings(desktopSettings([]));
  try {
    const emptyHtml = renderToStaticMarkup(
      createElement(MemoryRouter, null, createElement(DesktopOnboardingCard)),
    );
    assert.match(emptyHtml, /data-testid="desktop-onboarding-card"/);
    assert.match(emptyHtml, /data-testid="desktop-onboarding-base-url"/);
    assert.match(emptyHtml, /data-testid="desktop-onboarding-api-key"/);
    assert.match(emptyHtml, /data-testid="desktop-onboarding-model-id"/);
    assert.match(emptyHtml, /data-testid="desktop-onboarding-probe"/);
    assert.match(emptyHtml, /data-testid="desktop-onboarding-submit"/);
    assert.match(emptyHtml, /href="\/settings\/providers"/);
  } finally {
    setStoreSettings(null);
  }

  // Once a chat model exists -> zero placeholder DOM
  setStoreSettings(
    desktopSettings([
      {
        id: "p1",
        type: "openai",
        enabled: true,
        name: "Local",
        models: [{ id: "m1", modelId: "llama3", displayName: "Llama 3", type: "CHAT" }],
      },
    ]),
  );
  try {
    const configuredHtml = renderToStaticMarkup(
      createElement(MemoryRouter, null, createElement(DesktopOnboardingCard)),
    );
    assert.equal(configuredHtml, "");
  } finally {
    setStoreSettings(null);
  }

  // Android without runtime -> zero placeholder DOM
  setStoreSettings({ ...desktopSettings([]), runtime: undefined });
  try {
    const androidHtml = renderToStaticMarkup(
      createElement(MemoryRouter, null, createElement(DesktopOnboardingCard)),
    );
    assert.equal(androidHtml, "");
  } finally {
    setStoreSettings(null);
  }
});

test("buildOnboardingSetupPayload allows loopback, LAN URLs, custom paths, and empty API key", () => {
  assert.deepEqual(
    buildOnboardingSetupPayload({
      type: "openai",
      name: "",
      baseUrl: "  http://127.0.0.1:11434/v1  ",
      apiKey: "",
      modelId: "  qwen2.5:7b  ",
    }),
    {
      type: "openai",
      name: "OpenAI",
      baseUrl: "http://127.0.0.1:11434/v1",
      apiKey: "",
      modelId: "qwen2.5:7b",
      displayName: "qwen2.5:7b",
    },
  );

  assert.deepEqual(
    buildOnboardingSetupPayload({
      type: "claude",
      name: "LAN Proxy",
      baseUrl: "http://192.168.1.50:8080/gateway/anthropic",
      apiKey: "sk-ant-test",
      modelId: "claude-sonnet-4-5",
    }),
    {
      type: "claude",
      name: "LAN Proxy",
      baseUrl: "http://192.168.1.50:8080/gateway/anthropic",
      apiKey: "sk-ant-test",
      modelId: "claude-sonnet-4-5",
      displayName: "claude-sonnet-4-5",
    },
  );

  assert.equal(defaultBaseUrlForProviderType("openai"), "https://api.openai.com/v1");
  assert.equal(defaultBaseUrlForProviderType("claude"), "https://api.anthropic.com");
  assert.equal(defaultBaseUrlForProviderType("google"), "https://generativelanguage.googleapis.com");
});

test("normalizeProbedModels handles string and object responses and deduplicates ids", () => {
  assert.deepEqual(
    normalizeProbedModels({
      models: [
        "gpt-4o-mini",
        { modelId: "gpt-4o-mini", displayName: "Duplicate" },
        { modelId: "deepseek-chat", displayName: "DeepSeek Chat" },
        { id: "qwen3-32b" },
        "   ",
      ],
    }),
    [
      { modelId: "gpt-4o-mini", displayName: "gpt-4o-mini" },
      { modelId: "deepseek-chat", displayName: "DeepSeek Chat" },
      { modelId: "qwen3-32b", displayName: "qwen3-32b" },
    ],
  );
  assert.deepEqual(normalizeProbedModels(null), []);
});
