import assert from "node:assert/strict";
import test from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { MemoryRouter } from "react-router";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";

import {
  CONVERSATION_SIDEBAR_STYLE,
  CONVERSATION_SIDEBAR_WIDTH,
  ConversationSidebar,
  SIDEBAR_FOOTER_BUTTONS,
  type ConversationSidebarProps,
} from "../app/components/conversation-sidebar";
import { ChatInput, shouldSubmitChatInputOnKeyDown } from "../app/components/input/chat-input";
import { SidebarProvider } from "../app/components/ui/sidebar";
import {
  hasOpenModal,
  hasShortcutFocusConflict,
  isImeComposingEnter,
  resolveDesktopShortcut,
} from "../app/lib/desktop-shortcuts";
import {
  DESKTOP_SUPPORTED_PROVIDER_TYPES,
  hasCapability,
  hasEnabledChatModel,
  hasLoadedCapability,
  isDesktopHost,
  supportedProviderTypes,
  usesServerDraftStorage,
} from "../app/lib/runtime-capabilities";
import { getVisibleSettingsNavGroups } from "../app/overlay/routes/settings";
import {
  readMainSystemPrompt,
  writeMainSystemPrompt,
} from "../app/overlay/routes/settings.assistants.$id";
import { useSettingsStore } from "../app/stores";
import type { Settings } from "../app/types";

import enCommon from "../app/locales/en-US/common.json";
import zhCommon from "../app/locales/zh-CN/common.json";
import enInput from "../app/locales/en-US/input.json";
import zhInput from "../app/locales/zh-CN/input.json";
import enPage from "../app/locales/en-US/page.json";
import zhPage from "../app/locales/zh-CN/page.json";
import enFileManager from "../app/overlay/locales/en-US/fileManager.json";
import enSettings from "../app/overlay/locales/en-US/settings.json";
import zhSettings from "../app/overlay/locales/zh-CN/settings.json";
import enTavern from "../app/overlay/locales/en-US/tavern.json";

await i18next.use(initReactI18next).init({
  lng: "en-US",
  defaultNS: "common",
  resources: {
    "en-US": {
      common: enCommon,
      input: enInput,
      page: enPage,
      settings: enSettings,
      tavern: enTavern,
      fileManager: enFileManager,
    },
    "zh-CN": {
      common: zhCommon,
      input: zhInput,
      page: zhPage,
      settings: zhSettings,
    },
  },
  interpolation: { escapeValue: false },
});

const ASSISTANT_ID = "11111111-1111-4111-8111-111111111111";

const DESKTOP_STAGE1_CAPABILITIES = [
  "chat",
  "providers",
  "models",
  "assistants",
  "folders",
  "search",
  "attachments",
  "desktopDrafts",
];

function makeSettings(overrides: Partial<Settings> = {}): Settings {
  return {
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
    chatModelId: "m1",
    assistantId: ASSISTANT_ID,
    providers: [
      {
        id: "p1",
        type: "openai",
        enabled: true,
        name: "Local",
        baseUrl: "http://127.0.0.1:11434/v1",
        models: [
          {
            id: "m1",
            modelId: "qwen2.5",
            displayName: "Qwen 2.5",
            type: "CHAT",
          },
        ],
      },
    ],
    assistants: [{ id: ASSISTANT_ID, name: "Assistant", tags: [] }],
    assistantTags: [],
    mcpServers: [],
    searchServices: [],
    searchServiceSelected: 0,
    ...overrides,
  };
}

function setStoreSettings(settings: Settings | null) {
  useSettingsStore.setState({ settings });
  Object.assign(useSettingsStore.getInitialState(), { settings });
}

const baseSidebarProps: ConversationSidebarProps = {
  conversations: [],
  activeId: null,
  loading: false,
  error: null,
  hasMore: false,
  loadMore: () => {},
  userName: "User",
  assistants: [{ id: ASSISTANT_ID, name: "Assistant", tags: [] }],
  assistantTags: [],
  currentAssistantId: ASSISTANT_ID,
  onSelect: () => {},
  onAssistantChange: async () => {},
  onStartCharacterChat: () => {},
};

function renderSidebarWithSettings(settings: Settings | null): string {
  setStoreSettings(settings);
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  try {
    return renderToStaticMarkup(
      createElement(
        QueryClientProvider,
        { client },
        createElement(
          MemoryRouter,
          null,
          createElement(
            SidebarProvider,
            { open: true, onOpenChange: () => {} },
            createElement(ConversationSidebar, baseSidebarProps),
          ),
        ),
      ),
    );
  } finally {
    setStoreSettings(null);
  }
}

test("missing runtime preserves 100% Android backward compatibility", () => {
  const androidSettings = makeSettings();
  assert.equal(isDesktopHost(null), false);
  assert.equal(isDesktopHost(undefined), false);
  assert.equal(isDesktopHost(androidSettings), false);
  assert.equal(usesServerDraftStorage(androidSettings), false);

  for (const cap of ["work", "board", "companion", "collaboration", "skills", "tavern", "workspaces", "qubagu"]) {
    assert.equal(hasCapability(null, cap), true, `null allows ${cap}`);
    assert.equal(hasCapability(androidSettings, cap), true, `android allows ${cap}`);
    assert.equal(hasLoadedCapability(null, cap), false, `null defers query for ${cap}`);
    assert.equal(hasLoadedCapability(androidSettings, cap), true, `loaded android allows query for ${cap}`);
  }
  assert.equal(hasEnabledChatModel(androidSettings), true);
});

test("desktop stage 1 runtime exposes only declared capabilities and server draft storage", () => {
  const desktopSettings = makeSettings({
    runtime: {
      host: "desktop",
      capabilities: DESKTOP_STAGE1_CAPABILITIES,
      draftStorage: "server",
    },
  });

  assert.equal(isDesktopHost(desktopSettings), true);
  assert.equal(usesServerDraftStorage(desktopSettings), true);
  assert.deepEqual(supportedProviderTypes(desktopSettings), DESKTOP_SUPPORTED_PROVIDER_TYPES);

  for (const cap of DESKTOP_STAGE1_CAPABILITIES) {
    assert.equal(hasCapability(desktopSettings, cap), true, `desktop has ${cap}`);
    assert.equal(hasLoadedCapability(desktopSettings, cap), true, `desktop loaded has ${cap}`);
  }
  for (const cap of [
    "work",
    "board",
    "companion",
    "collaboration",
    "skills",
    "configurationResults",
    "workspaces",
    "translator",
    "storage",
    "fileManager",
    "favorites",
    "fork",
    "tavern",
    "webSearch",
    "mcp",
    "extensions",
    "quickMessages",
    "promptPolish",
    "cacheKeepAlive",
    "qubagu",
    "compression",
    "context",
    "memory",
    "localTools",
    "spendLimit",
    "modelsDev",
  ]) {
    assert.equal(hasCapability(desktopSettings, cap), false, `desktop hides ${cap}`);
    assert.equal(hasLoadedCapability(desktopSettings, cap), false, `desktop query disabled for ${cap}`);
  }
});

test("settings navigation filters out unavailable items and hides empty groups on desktop", () => {
  const androidGroups = getVisibleSettingsNavGroups(makeSettings());
  assert.equal(androidGroups.length, 4);
  assert.equal(androidGroups.find((g) => g.title === "nav.tavern")?.showGlobalScripts, true);

  const desktopGroups = getVisibleSettingsNavGroups(
    makeSettings({
      runtime: { host: "desktop", capabilities: DESKTOP_STAGE1_CAPABILITIES, draftStorage: "server" },
    }),
  );
  assert.deepEqual(
    desktopGroups.map((g) => ({
      title: g.title,
      paths: g.items.map((item) => item.to),
      showGlobalScripts: g.showGlobalScripts,
    })),
    [
      { title: "nav.conversation", paths: ["/settings/assistants"], showGlobalScripts: false },
      { title: "nav.services", paths: ["/settings/models", "/settings/providers"], showGlobalScripts: false },
    ],
  );
  assert.ok(desktopGroups.every((g) => g.items.length > 0), "no empty groups remain");
});

test("desktop sidebar hides unavailable links, favorites and characters without narrowing width", () => {
  const desktopSettings = makeSettings({
    runtime: { host: "desktop", capabilities: DESKTOP_STAGE1_CAPABILITIES, draftStorage: "server" },
  });
  const html = renderSidebarWithSettings(desktopSettings);

  const footerStart = html.indexOf('data-testid="sidebar-footer-actions"');
  assert.ok(footerStart >= 0);
  const footerEnd = html.indexOf('data-sidebar="rail"', footerStart);
  const footer = html.slice(footerStart, footerEnd < 0 ? undefined : footerEnd);

  assert.deepEqual(
    [...footer.matchAll(/href="([^"]*)"/g)].map((m) => m[1]),
    ["/settings"],
  );
  assert.doesNotMatch(html, /aria-label="Favorites"/);
  assert.doesNotMatch(html, new RegExp(`aria-label="${enTavern.characters.title}"`));
  assert.match(html, /data-desktop-search-trigger/);

  assert.equal(SIDEBAR_FOOTER_BUTTONS, 7);
  assert.equal(
    CONVERSATION_SIDEBAR_WIDTH,
    `calc(7 * 2rem + 7 * 0.25rem + 1rem + 1px)`,
  );
  assert.equal(
    (CONVERSATION_SIDEBAR_STYLE as Record<string, string>)["--sidebar-width"],
    CONVERSATION_SIDEBAR_WIDTH,
  );
});

test("desktop ChatInput hides unsupported toolbar entries and avoids cache keep-alive placeholder", () => {
  const desktopSettings = makeSettings({
    runtime: { host: "desktop", capabilities: DESKTOP_STAGE1_CAPABILITIES, draftStorage: "server" },
  });
  setStoreSettings(desktopSettings);
  const client = new QueryClient();
  try {
    const html = renderToStaticMarkup(
      createElement(
        QueryClientProvider,
        { client },
        createElement(
          MemoryRouter,
          null,
          createElement(ChatInput, {
            value: "",
            attachments: [],
            adaptiveToolbar: true,
            onValueChange: () => {},
            onAddParts: () => {},
            onRemovePart: () => {},
            onSend: () => {},
          }),
        ),
      ),
    );
    assert.doesNotMatch(html, /data-testid="chat-polish-button"/);
    assert.doesNotMatch(html, /data-testid="chat-workspace-terminal"/);
    assert.doesNotMatch(html, /data-testid="workspace-picker"/);
    assert.doesNotMatch(html, /data-testid="quick-message-button"/);
    assert.match(html, /data-desktop-composer="true"/);
    assert.match(html, new RegExp(`placeholder="${enInput.chat.placeholder_ready}"`));
    assert.doesNotMatch(html, new RegExp(enInput.chat.cache_warm_inactive));
  } finally {
    setStoreSettings(null);
  }
});

test("main system prompt helper updates main entry while preserving all other preset data", () => {
  const original = {
    prompts: [
      { identifier: "main", name: "Main", role: "system" as const, content: "old", system_prompt: true, customFlag: 42 },
      { identifier: "extra", name: "Extra", role: "system" as const, content: "keep me", marker: false },
    ],
    prompt_order: [{ character_id: 100001, order: [{ identifier: "main", enabled: true }, { identifier: "extra", enabled: false }] }],
    extensions: { custom_ext: { untouched: true } },
    unknownTopLevel: "preserve-me",
  };
  assert.equal(readMainSystemPrompt(original), "old");

  const updated = writeMainSystemPrompt(original, "new prompt");
  assert.equal(readMainSystemPrompt(updated), "new prompt");
  assert.equal(updated.prompts.length, 2);
  assert.equal((updated.prompts[0] as Record<string, unknown>).customFlag, 42);
  assert.equal(updated.prompts[1].content, "keep me");
  assert.deepEqual(updated.extensions, { custom_ext: { untouched: true } });
  assert.equal(updated.unknownTopLevel, "preserve-me");

  const created = writeMainSystemPrompt(undefined, "hello desktop");
  assert.equal(readMainSystemPrompt(created), "hello desktop");
  assert.equal(created.prompts[0].identifier, "main");
  assert.equal(created.prompt_order[0].order[0].identifier, "main");
  assert.equal(created.prompt_order[0].order[0].enabled, true);
});

test("Ctrl/Cmd+Enter always submits while Enter/Shift+Enter respect sendOnEnter and IME blocks submit", () => {
  const base = { key: "Enter", ctrlKey: false, metaKey: false, altKey: false, shiftKey: false };

  // sendOnEnter = true
  assert.equal(shouldSubmitChatInputOnKeyDown(base, true), true);
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, shiftKey: true }, true), false);
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, ctrlKey: true }, true), true);
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, metaKey: true }, true), true);

  // sendOnEnter = false
  assert.equal(shouldSubmitChatInputOnKeyDown(base, false), false);
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, shiftKey: true }, false), true);
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, ctrlKey: true }, false), true);
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, metaKey: true }, false), true);

  // sendOnEnter = null (touch default)
  assert.equal(shouldSubmitChatInputOnKeyDown(base, null), false);
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, ctrlKey: true }, null), true);
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, metaKey: true }, null), true);

  // Alt+Ctrl+Enter does not trigger send
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, ctrlKey: true, altKey: true }, false), false);

  // IME composing blocks all submits
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, isComposing: true }, true), false);
  assert.equal(shouldSubmitChatInputOnKeyDown({ ...base, ctrlKey: true, keyCode: 229 }, true), false);
});

test("ChatTitle IME Enter guard blocks composing Enter and allows committed Enter", () => {
  assert.equal(isImeComposingEnter({ key: "Enter", isComposing: true }), true);
  assert.equal(isImeComposingEnter({ key: "Enter", isComposing: false, keyCode: 229 }), true);
  assert.equal(isImeComposingEnter({ key: "Enter", isComposing: false, keyCode: 13 }), false);
  assert.equal(isImeComposingEnter({ key: "Escape", isComposing: true }), false);
});

test("desktop shortcuts resolve Ctrl/Cmd+K and Ctrl/Cmd+N and yield on modal, focus conflict, or IME", () => {
  const key = (k: string, overrides = {}) => ({
    key: k,
    ctrlKey: true,
    metaKey: false,
    altKey: false,
    shiftKey: false,
    ...overrides,
  });

  assert.equal(resolveDesktopShortcut(key("k")), "search");
  assert.equal(resolveDesktopShortcut(key("K", { ctrlKey: false, metaKey: true })), "search");
  assert.equal(resolveDesktopShortcut(key("n")), "new-conversation");
  assert.equal(resolveDesktopShortcut(key("N", { ctrlKey: false, metaKey: true })), "new-conversation");

  // Yield cases
  assert.equal(resolveDesktopShortcut(key("k"), { modalOpen: true }), null);
  assert.equal(resolveDesktopShortcut(key("n"), { focusConflict: true }), null);
  assert.equal(resolveDesktopShortcut(key("k", { isComposing: true })), null);
  assert.equal(resolveDesktopShortcut(key("n", { keyCode: 229 })), null);
  assert.equal(resolveDesktopShortcut(key("k", { defaultPrevented: true })), null);
  assert.equal(resolveDesktopShortcut(key("k", { repeat: true })), null);
  assert.equal(resolveDesktopShortcut(key("k", { shiftKey: true })), null);
  assert.equal(resolveDesktopShortcut(key("n", { altKey: true })), null);
  assert.equal(resolveDesktopShortcut(key("k", { ctrlKey: false, metaKey: false })), null);
});

test("E7: closing Radix dialog exit-animation nodes do not block Ctrl+N/Ctrl+K while open modals still yield", () => {
  class MockElement {
    tagName: string;
    attrs: Record<string, string>;
    classNames: Set<string>;
    parentElement: MockElement | null;

    constructor(
      tagName: string,
      attrs: Record<string, string> = {},
      parentElement: MockElement | null = null,
      classes: string[] = [],
    ) {
      this.tagName = tagName;
      this.attrs = attrs;
      this.parentElement = parentElement;
      this.classNames = new Set(classes);
    }

    getAttribute(name: string): string | null {
      return name in this.attrs ? this.attrs[name] : null;
    }

    matches(selectorList: string): boolean {
      const matchSimple = (compound: string): boolean => {
        let rest = compound.trim();
        while (rest.length > 0) {
          if (rest.startsWith(":not(")) {
            const close = rest.indexOf(")");
            const inner = rest.slice(5, close);
            if (matchSimple(inner)) return false;
            rest = rest.slice(close + 1);
            continue;
          }
          if (rest.startsWith("[")) {
            const close = rest.indexOf("]");
            const inside = rest.slice(1, close);
            const eq = inside.indexOf("=");
            if (eq === -1) {
              if (this.getAttribute(inside) === null) return false;
            } else {
              const attr = inside.slice(0, eq);
              const expected = inside.slice(eq + 1).replace(/^["']|["']$/g, "");
              if (this.getAttribute(attr) !== expected) return false;
            }
            rest = rest.slice(close + 1);
            continue;
          }
          if (rest.startsWith(".")) {
            const m = /^\.([a-zA-Z0-9_-]+)/.exec(rest);
            if (!m || !this.classNames.has(m[1])) return false;
            rest = rest.slice(m[0].length);
            continue;
          }
          return false;
        }
        return true;
      };
      return selectorList.split(",").some((part) => matchSimple(part));
    }

    closest(selectorList: string): MockElement | null {
      let node: MockElement | null = this;
      while (node) {
        if (node.matches(selectorList)) return node;
        node = node.parentElement;
      }
      return null;
    }
  }

  const makeDoc = (nodes: MockElement[]) => ({
    querySelector: (selector: string) =>
      (nodes.find((node) => node.matches(selector)) ?? null) as unknown as Element | null,
  });

  const closedSearchDialog = new MockElement("DIV", {
    role: "dialog",
    "data-state": "closed",
    "data-slot": "dialog-content",
  });
  const closedAlertDialog = new MockElement("DIV", {
    role: "alertdialog",
    "data-state": "closed",
    "data-slot": "alert-dialog-content",
  });
  const closedSheet = new MockElement("DIV", {
    role: "dialog",
    "data-state": "closed",
    "data-slot": "sheet-content",
  });
  const closedDrawer = new MockElement("DIV", {
    role: "dialog",
    "data-state": "closed",
    "data-slot": "drawer-content",
  });

  const openDialog = new MockElement("DIV", {
    role: "dialog",
    "data-state": "open",
    "data-slot": "dialog-content",
  });
  const openAlertDialog = new MockElement("DIV", {
    role: "alertdialog",
    "data-state": "open",
  });
  const bareDialog = new MockElement("DIV", {
    role: "dialog",
  });
  const openSheet = new MockElement("DIV", {
    role: "dialog",
    "data-state": "open",
    "data-slot": "sheet-content",
  });

  // Closing Radix exit-animation nodes must NOT be treated as open modals.
  assert.equal(hasOpenModal(makeDoc([closedSearchDialog])), false);
  assert.equal(hasOpenModal(makeDoc([closedAlertDialog, closedSheet, closedDrawer])), false);

  // Open modals and bare role="dialog" nodes MUST still yield shortcuts.
  assert.equal(hasOpenModal(makeDoc([openDialog])), true);
  assert.equal(hasOpenModal(makeDoc([openAlertDialog])), true);
  assert.equal(hasOpenModal(makeDoc([bareDialog])), true);
  assert.equal(hasOpenModal(makeDoc([openSheet])), true);
  assert.equal(hasOpenModal(makeDoc([closedSearchDialog, openDialog])), true);

  // Verify focus conflict + end-to-end resolution during dialog exit animation vs open dialog.
  const prevElement = globalThis.Element;
  (globalThis as unknown as Record<string, unknown>).Element = MockElement;
  try {
    const closingResultButton = new MockElement("BUTTON", {}, closedSearchDialog);
    const closingSearchInput = new MockElement("INPUT", {}, closedSearchDialog);
    const openDialogButton = new MockElement("BUTTON", {}, openDialog);
    const desktopComposer = new MockElement("TEXTAREA", { "data-desktop-composer": "true" });
    const inlineEditor = new MockElement("TEXTAREA", {});

    assert.equal(hasShortcutFocusConflict(closingResultButton as unknown as EventTarget), false);
    assert.equal(hasShortcutFocusConflict(closingSearchInput as unknown as EventTarget), false);
    assert.equal(hasShortcutFocusConflict(openDialogButton as unknown as EventTarget), true);
    assert.equal(hasShortcutFocusConflict(desktopComposer as unknown as EventTarget), false);
    assert.equal(hasShortcutFocusConflict(inlineEditor as unknown as EventTarget), true);

    const ctrlN = { key: "n", ctrlKey: true, metaKey: false, altKey: false, shiftKey: false };
    const ctrlK = { key: "k", ctrlKey: true, metaKey: false, altKey: false, shiftKey: false };

    const closingDoc = makeDoc([closedSearchDialog]);
    assert.equal(
      resolveDesktopShortcut(ctrlN, {
        modalOpen: hasOpenModal(closingDoc),
        focusConflict: hasShortcutFocusConflict(closingResultButton as unknown as EventTarget),
      }),
      "new-conversation",
    );
    assert.equal(
      resolveDesktopShortcut(ctrlK, {
        modalOpen: hasOpenModal(closingDoc),
        focusConflict: hasShortcutFocusConflict(closingResultButton as unknown as EventTarget),
      }),
      "search",
    );

    const openDoc = makeDoc([openDialog]);
    assert.equal(
      resolveDesktopShortcut(ctrlN, {
        modalOpen: hasOpenModal(openDoc),
        focusConflict: hasShortcutFocusConflict(openDialogButton as unknown as EventTarget),
      }),
      null,
    );
    assert.equal(
      resolveDesktopShortcut(ctrlK, {
        modalOpen: hasOpenModal(openDoc),
        focusConflict: hasShortcutFocusConflict(openDialogButton as unknown as EventTarget),
      }),
      null,
    );
  } finally {
    if (prevElement === undefined) {
      delete (globalThis as unknown as Record<string, unknown>).Element;
    } else {
      globalThis.Element = prevElement;
    }
  }
});

test("desktop locale keys match between zh-CN and en-US and never mention phone", () => {
  const keys = (obj: unknown, prefix = ""): string[] =>
    Object.entries(obj as Record<string, unknown>).flatMap(([k, v]) =>
      v && typeof v === "object" ? keys(v, `${prefix}${k}.`) : [`${prefix}${k}`],
    );

  assert.deepEqual(
    keys(zhPage.conversations.desktop).sort(),
    keys(enPage.conversations.desktop).sort(),
  );
  assert.equal(zhPage.conversations.meta.desktop_title, "RikkiHub");
  assert.equal(enPage.conversations.meta.desktop_title, "RikkiHub");
  assert.ok(zhInput.model_list.configure_providers);
  assert.ok(enInput.model_list.configure_providers);
  assert.ok(zhSettings.assistants.fields.system_prompt);
  assert.ok(enSettings.assistants.fields.system_prompt);

  const zhDesktopJson = JSON.stringify(zhPage.conversations.desktop);
  const enDesktopJson = JSON.stringify(enPage.conversations.desktop);
  assert.doesNotMatch(zhDesktopJson, /手机/);
  assert.doesNotMatch(enDesktopJson, /\bphone\b/i);
});
