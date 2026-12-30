/**
 * Web UI Phase A: CLI session safe degradation, local command guard, ACP tool & diff rendering,
 * header badge, character picker fallback notice, and bilingual key parity.
 *
 * Run:
 *   node --import tsx --import ./tests/helpers/register-css-stub.mjs --test tests/cli-phase-a.test.ts
 */
import test from "node:test";
import { ApiError } from "../app/services/api";
import { affectedCheckpointsForMessage } from "../../web-settings/web-ui/lib/compression";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { register } from "node:module";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { MemoryRouter, Route, Routes } from "react-router";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";
import ts from "typescript";

import {
  extractAcpDiffs,
  formatCliSessionSummary,
  generateUnifiedDiff,
  getAcpToolTitle,
  isAcpToolPart,
  agyEditableBody,
  isAgyLocalCommand,
  isUnsupportedWebCliInput,
  normalizeCliPermissionMode,
  parseAcpMetadata,
  parseCliInput,
  resolveCliAgentName,
} from "../app/lib/cli";
import type {
  AssistantProfile,
  ConversationCliSession,
  ConversationDto,
  MessageDto,
  MessageNodeDto,
  Settings,
  ToolPart as UIToolPart,
} from "../app/types";
import enCommon from "../app/locales/en-US/common.json";
import zhCommon from "../app/locales/zh-CN/common.json";
import enInput from "../app/locales/en-US/input.json";
import zhInput from "../app/locales/zh-CN/input.json";
import enMessage from "../app/locales/en-US/message.json";
import zhMessage from "../app/locales/zh-CN/message.json";
import enPage from "../app/locales/en-US/page.json";
import zhPage from "../app/locales/zh-CN/page.json";
import enTavern from "../app/overlay/locales/en-US/tavern.json";
import enSettings from "../app/overlay/locales/en-US/settings.json";

register("./helpers/svg-stub-loader.mjs", import.meta.url);

const { compressErrorKey } = await import("../app/components/compress-dialog");
const { ConversationNotices } = await import("../app/components/conversation-notices");
const { CharacterPickerCliNotice } = await import("../app/components/character-picker");
const { ChatInput } = await import("../app/components/input/chat-input");
const { MessageParts } = await import("../app/components/message/message-part");
const { ChatMessage } = await import("../app/components/message/chat-message");
const { ToolPart } = await import("../app/components/message/parts/tool-part");
const { CliSessionBadge } = await import("../app/routes/conversations");
const { workspaceQueryKeys } = await import("../app/overlay/lib/workspace");
const { useSettingsStore } = await import("../app/stores");

await i18next.use(initReactI18next).init({
  lng: "en-US",
  defaultNS: "common",
  resources: {
    "en-US": {
      common: enCommon,
      input: enInput,
      message: enMessage,
      page: enPage,
      tavern: enTavern,
      settings: enSettings,
    },
    "zh-CN": {
      common: zhCommon,
      input: zhInput,
      message: zhMessage,
      page: zhPage,
      tavern: enTavern,
      settings: enSettings,
    },
  },
  interpolation: { escapeValue: false },
});

const assistantId = "11111111-1111-4111-8111-111111111111";

function installTestSettings(overrides: Partial<Settings> = {}) {
  const assistant: AssistantProfile = {
    id: assistantId,
    name: "Workspace Assistant",
    workspaceId: "w1",
    chatModelId: "m1",
    tags: [],
    defaultCliAgentId: "builtin:agy",
  };
  const nextSettings = {
    assistantId,
    chatModelId: "m1",
    dynamicColor: false,
    themeId: "default",
    developerMode: false,
    favoriteModels: [],
    assistantTags: [],
    displaySetting: {
      userNickname: "User",
      showUserAvatar: false,
      showModelIcon: false,
      showModelName: false,
      showTokenUsage: false,
      showThinkingContent: true,
      autoCloseThinking: true,
      codeBlockAutoWrap: false,
      codeBlockAutoCollapse: false,
      showLineNumbers: false,
      sendOnEnter: true,
      enableAutoScroll: true,
      fontSizeRatio: 1,
      pasteLongTextAsFile: false,
      pasteLongTextThreshold: 1000,
    },
    assistants: [assistant],
    providers: [
      {
        id: "p1",
        type: "claude",
        enabled: true,
        name: "Anthropic",
        models: [
          {
            id: "m1",
            modelId: "claude-opus-5-5",
            displayName: "Claude Opus 5.5",
            type: "CHAT",
            abilities: ["TOOL", "REASONING"],
          },
        ],
      },
    ],
    quickMessages: [],
    promptLibrary: [],
    lorebooks: [],
    mcpServers: [],
    searchServices: [],
    searchServiceSelected: 0,
    customCliAgents: [
      { id: "custom-1", name: "Codex CLI", executable: "codex" },
      { id: "custom-unnamed", name: "  ", executable: "opencode" },
    ],
    ...overrides,
  } as unknown as Settings;

  useSettingsStore.setState({ settings: nextSettings });
  Object.assign(useSettingsStore.getInitialState(), { settings: nextSettings });
}

installTestSettings();

function makeCliConversation(cliSession?: ConversationCliSession | null): ConversationDto {
  return {
    id: "conv-1",
    assistantId,
    title: "CLI Session",
    messages: [],
    chatSuggestions: [],
    isPinned: false,
    cliSession: cliSession ?? null,
    createAt: 0,
    updateAt: 0,
    isGenerating: false,
  };
}

// --------------------------------------------------------------------------- 1. Types & Agent Name

test("resolveCliAgentName handles built-ins, custom agents, executable fallback, and unknown ids", () => {
  const customAgents = [
    { id: "c1", name: "Codex", executable: "codex" },
    { id: "c2", name: "", executable: "opencode" },
  ];
  assert.equal(resolveCliAgentName("builtin:agy", customAgents), "Antigravity");
  assert.equal(resolveCliAgentName("builtin:droid", customAgents), "Droid");
  assert.equal(resolveCliAgentName("c1", customAgents), "Codex");
  assert.equal(resolveCliAgentName("c2", customAgents), "opencode");
  assert.equal(resolveCliAgentName("unknown-agent", customAgents), "unknown-agent");
});

test("normalizeCliPermissionMode and formatCliSessionSummary accept both Kotlin wire case and uppercase", () => {
  assert.equal(normalizeCliPermissionMode("ask"), "ASK");
  assert.equal(normalizeCliPermissionMode("ASK"), "ASK");
  assert.equal(normalizeCliPermissionMode("auto"), "AUTO");
  assert.equal(normalizeCliPermissionMode("AUTO"), "AUTO");

  assert.equal(
    formatCliSessionSummary({
      agentId: "builtin:agy",
      permissionMode: "ASK",
      modelId: "gemini-2.5-pro",
    }),
    "Antigravity · gemini-2.5-pro · ASK",
  );
  assert.equal(
    formatCliSessionSummary({
      agentId: "builtin:droid",
      permissionMode: "auto",
      modelId: null,
    }),
    "Droid · AUTO",
  );
});

// --------------------------------------------------------------------------- 2. CLI Input Parsing

test("parseCliInput mirrors App CliInput.parse and never intercepts /compact", () => {
  assert.deepEqual(parseCliInput("!ls -la"), { kind: "shell", command: "ls -la" });
  assert.deepEqual(parseCliInput("  !git status  "), { kind: "shell", command: "git status" });
  assert.equal(isUnsupportedWebCliInput("!pwd"), false);
  assert.equal(isUnsupportedWebCliInput("/restart"), false);
  assert.deepEqual(parseCliInput("/restart"), { kind: "local", command: "/restart" });

  for (const cmd of ["/model", "/mode", "/effort", "/thinking", "/status", "/login"]) {
    assert.deepEqual(parseCliInput(cmd), { kind: "local", command: cmd });
    assert.deepEqual(parseCliInput(`  ${cmd}  `), { kind: "local", command: cmd });
    assert.equal(isUnsupportedWebCliInput(cmd), true);
  }

  // Must NEVER block /compact or regular prompts
  assert.deepEqual(parseCliInput("/compact"), { kind: "prompt" });
  assert.deepEqual(parseCliInput("  /compact  "), { kind: "prompt" });
  assert.deepEqual(parseCliInput("/compact focus on tests"), { kind: "prompt" });
  assert.equal(isUnsupportedWebCliInput("/compact"), false);

  // Bare `!`, whitespace, non-exact local commands, and normal text pass through
  for (const text of ["", "   ", "!", "  !  ", "/model gemini", "/MODEL", "hello !world", "/help"]) {
    assert.deepEqual(parseCliInput(text), { kind: "prompt" }, `unexpected intercept for ${JSON.stringify(text)}`);
    assert.equal(isUnsupportedWebCliInput(text), false);
  }
});

// --------------------------------------------------------------------------- 3. ChatInput Degradation & Guard

function renderChatInput(conversation: ConversationDto | null, extraProps: Record<string, unknown> = {}): string {
  installTestSettings();
  const client = new QueryClient();
  client.setQueryData(workspaceQueryKeys.list, [
    { id: "w1", name: "Project", root: "r", shellStatus: "READY", createdAt: 0, updatedAt: 0 },
  ]);
  return renderToStaticMarkup(
    createElement(
      QueryClientProvider,
      { client },
      createElement(
        MemoryRouter,
        {},
        createElement(ChatInput, {
          value: "",
          attachments: [],
          conversation,
          onValueChange: () => {},
          onAddParts: () => {},
          onRemovePart: () => {},
          onSend: () => {},
          onSendNoAnswer: () => {},
          ...extraProps,
        }),
      ),
    ),
  );
}

test("ChatInput exposes search/MCP/tavern/polish controls in CLI sessions while hiding HTTP model selector and cache keep-alive", () => {
  const cliConv = makeCliConversation({
    agentId: "builtin:agy",
    permissionMode: "ASK",
    modelId: "gemini-2.5-pro",
  });
  const cliHtml = renderChatInput(cliConv);
  assert.match(cliHtml, /aria-label="Web search"/);
  assert.match(cliHtml, /aria-label="MCP"/);
  assert.match(cliHtml, /data-tavern-picker/);
  assert.match(cliHtml, /data-testid="chat-polish-button"/);
  assert.doesNotMatch(cliHtml, /title="Claude Opus 5\.5"/);
  assert.doesNotMatch(cliHtml, /Cache keep-alive inactive/);
  assert.match(cliHtml, /aria-label="Extensions"/);
  assert.match(cliHtml, /data-testid="workspace-picker"/);
  assert.match(cliHtml, /data-testid="chat-workspace-terminal"/);
  const uploadButton = /<button[^>]*data-testid="chat-more"[^>]*>/;
  assert.match(renderChatInput(cliConv, { isEditing: true }).match(uploadButton)?.[0] ?? "", / disabled=""/);
  assert.doesNotMatch(renderChatInput(makeCliConversation(null), { isEditing: true }).match(uploadButton)?.[0] ?? "", / disabled=""/);

  const httpHtml = renderChatInput(makeCliConversation(null));
  assert.match(httpHtml, /aria-label="Web search"/);
  assert.match(httpHtml, /aria-label="MCP"/);
  assert.match(httpHtml, /data-tavern-picker/);
  assert.match(httpHtml, /data-testid="chat-polish-button"/);
  assert.match(httpHtml, /title="Claude Opus 5\.5"/);
});

function extractExecutable(relativePath: string, name: string, bindings: Record<string, unknown>) {
  const source = ts.createSourceFile(
    relativePath,
    readFileSync(new URL(`../app/${relativePath}`, import.meta.url), "utf8"),
    ts.ScriptTarget.Latest,
    true,
    ts.ScriptKind.TSX,
  );
  const matches: ts.Node[] = [];
  const visit = (node: ts.Node) => {
    if (ts.isFunctionDeclaration(node) && node.name?.text === name) matches.push(node);
    if (ts.isVariableDeclaration(node) && ts.isIdentifier(node.name) && node.name.text === name) {
      matches.push(node);
    }
    ts.forEachChild(node, visit);
  };
  visit(source);
  assert.equal(matches.length, 1, `${relativePath}: unique ${name}`);
  const node = matches[0];
  const code = ts.isVariableDeclaration(node)
    ? `const ${name} = ${node.initializer!.getText(source)};`
    : node.getText(source);
  const compiled = ts.transpileModule(`${code}\nreturn ${name};`, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.None },
  }).outputText;
  return new Function(...Object.keys(bindings), compiled)(...Object.values(bindings));
}

test("Primary routes CLI actions, while save-only never executes controls", async () => {
  for (const handlerName of ["handlePrimaryAction", "handleSecondaryAction"] as const) {
    let sent = 0;
    let lastError: string | null = null;
    let submitting = false;

    const run = async (value: string, isCliSession: boolean, isEditing = false) => {
      sent = 0;
      lastError = null;
      const fn = extractExecutable("components/input/chat-input.tsx", handlerName, {
        React: { useCallback: (cb: unknown) => cb },
        actionDisabled: false,
        secondaryDisabled: false,
        commitBeforeSend: () => false,
        companion: undefined,
        canStop: false,
        canSend: true,
        isCliSession,
        isEditing,
        value,
        polishing: false,
        setSubmitting: (v: boolean) => {
          submitting = v;
        },
        setError: (e: string | null) => {
          lastError = e;
        },
        onStop: undefined,
        onSend: async () => {
          sent += 1;
        },
        onSendNoAnswer: async () => {
          sent += 1;
        },
        isUnsupportedWebCliInput,
        handleWebCliInput: async () => {
          if (!isCliSession || isEditing) return false;
          if (value.trim().startsWith("!")) return true;
          if (isUnsupportedWebCliInput(value)) {
            lastError = "chat.cli_command_unsupported";
            return true;
          }
          return false;
        },
        t: (key: string) => key,
      });
      await fn();
      assert.equal(submitting, false);
    };

    if (handlerName === "handleSecondaryAction") {
      for (const value of ["!ls", "/restart", "/model", "/compact", "/compact 文本"]) {
        await run(value, true);
        assert.equal(sent, 1, value);
        assert.equal(lastError, null, value);
      }
      continue;
    }

    await run("!ls", true);
    assert.equal(sent, 0);
    assert.equal(lastError, null);

    await run("/model", true);
    assert.equal(sent, 0);
    assert.equal(lastError, "chat.cli_command_unsupported");

    await run("/thinking", true);
    assert.equal(sent, 0);
    assert.equal(lastError, "chat.cli_command_unsupported");

    // Legacy clients and non-agy sessions retain prompt handling.
    await run("/compact", true);
    assert.equal(sent, 1);
    assert.equal(lastError, null);

    // Editing an existing message or normal HTTP conversation is not blocked
    await run("/model", true, true);
    assert.equal(sent, 1);
    assert.equal(lastError, null);

    await run("!ls", false);
    assert.equal(sent, 1);
    assert.equal(lastError, null);
  }
});

// --------------------------------------------------------------------------- 4. Header Badge, Notices, Compress Error

test("CliSessionBadge renders agent name, optional modelId, permissionMode, and read-only hint", async () => {
  await i18next.changeLanguage("zh-CN");
  const withModel = renderToStaticMarkup(
    createElement(CliSessionBadge, {
      cliSession: { agentId: "builtin:agy", modelId: "claude-sonnet-4", permissionMode: "ASK" },
      customCliAgents: [],
    }),
  );
  assert.ok(withModel.includes("Antigravity · claude-sonnet-4 · ASK"));
  assert.ok(withModel.includes(zhPage.conversations.cli.readonly_hint));

  await i18next.changeLanguage("en-US");
  const withoutModel = renderToStaticMarkup(
    createElement(CliSessionBadge, {
      cliSession: { agentId: "custom-1", modelId: null, permissionMode: "auto" },
      customCliAgents: [{ id: "custom-1", name: "Codex CLI", executable: "codex" }],
    }),
  );
  assert.ok(withoutModel.includes("Codex CLI · AUTO"));
  assert.ok(withoutModel.includes(enPage.conversations.cli.readonly_hint));
});

test("compressErrorKey maps CLI_CONVERSATION and ConversationNotices shows oversize warning in CLI sessions", () => {
  assert.equal(compressErrorKey("CLI_CONVERSATION"), "conversations.compress.error_cli");

  const big = { nodeCount: 900, lastAssistantInputTokens: 400_000, showWarning: true };
  const baseProps = {
    compressState: null,
    compressFailure: null,
    sizeInfo: big,
    sizeWarningDismissed: false,
    cancelling: false,
    onCancelCompression: () => {},
    onOpenCompress: () => {},
    onDismissFailure: () => {},
    onDismissSizeWarning: () => {},
    onNewConversation: () => {},
  };
  assert.match(renderToStaticMarkup(createElement(ConversationNotices, { ...baseProps, isCliSession: false })), /very large/);
  assert.match(renderToStaticMarkup(createElement(ConversationNotices, { ...baseProps, isCliSession: true })), /very large/);
});

test("conversations.tsx exposes tavern-off-notice and context usage while routing CLI compress", () => {
  const source = readFileSync(new URL("../app/routes/conversations.tsx", import.meta.url), "utf8");
  assert.match(source, /const isCliSession = Boolean\(detail\?\.cliSession\);/);
  assert.match(source, /activeId && !isNewChat && detail\?\.characterId/);
  assert.match(source, /detail && !isCliSession && detail\.messages\.length >= 2/);
  assert.match(source, /onOpenCompress=\{openContextCompression\}/);
});

// --------------------------------------------------------------------------- 5. MessageParts & ChatMessage

test("MessageParts applies display regex projection for both HTTP and CLI sessions", () => {
  const parts = [{ type: "text" as const, text: "raw model text" }];
  const display = { "0": "regex replaced text" };

  const httpHtml = renderToStaticMarkup(
    createElement(MessageParts, { parts, display, isCliSession: false }),
  );
  assert.ok(httpHtml.includes("regex replaced text"));
  assert.ok(!httpHtml.includes("raw model text"));

  const cliHtml = renderToStaticMarkup(
    createElement(MessageParts, { parts, display, isCliSession: true }),
  );
  assert.ok(cliHtml.includes("regex replaced text"));
  assert.ok(!cliHtml.includes("raw model text"));
});

test("ChatMessage keeps worldinfo activations, display projection, edit, and qubagu in CLI sessions", () => {
  installTestSettings();
  const message: MessageDto = {
    id: "m1",
    role: "ASSISTANT",
    createdAt: "2026-11-18T00:00:00Z",
    display: { "0": "projected text" },
    parts: [
      {
        type: "text",
        text: "original text",
        metadata: {
          tavernActivations: {
            v: 1,
            more: 0,
            entries: [{ book: "b1", bookName: "Lore", uid: 1, title: "Entry", position: 0, order: 1 }],
          },
          qubagu: { v: 1, h: 0, edits: [] },
        },
      },
    ],
  };
  const node: MessageNodeDto = { id: "n1", selectIndex: 0, messages: [message] };

  const renderMessage = (isCliSession: boolean) =>
    renderToStaticMarkup(
      createElement(
        MemoryRouter,
        { initialEntries: ["/c/conv-1"] },
        createElement(
          Routes,
          {},
          createElement(Route, {
            path: "/c/:id",
            element: createElement(ChatMessage, {
              node,
              message,
              isCliSession,
              onEdit: () => {},
              onDelete: async () => {},
            }),
          }),
        ),
      ),
    );

  const httpHtml = renderMessage(false);
  assert.match(httpHtml, /aria-label="Edit message"/);
  assert.match(httpHtml, /data-qubagu-button/);
  assert.match(httpHtml, /data-activations-button/);
  assert.ok(httpHtml.includes("projected text"));

  const cliHtml = renderMessage(true);
  assert.match(cliHtml, /aria-label="Edit message"/);
  assert.match(cliHtml, /data-qubagu-button/);
  assert.match(cliHtml, /data-activations-button/);
  assert.ok(cliHtml.includes("projected text"));
});

test("AGY history controls require an editable body and keep the rest of the message intact", () => {
  installTestSettings();
  const m: MessageDto = {
    id: "old",
    role: "USER",
    createdAt: "2026-11-18T00:00:00Z",
    parts: [{ type: "text", text: "draft" }],
  };
  function render(message: MessageDto) {
    return renderToStaticMarkup(createElement(
      MemoryRouter,
      {},
      createElement(ChatMessage, {
        node: { id: "node", messages: [message, { ...message, id: "new" }], selectIndex: 0 },
        message,
        isCliSession: true,
        onEdit: () => {},
        onSelectBranch: () => {},
      }),
    ));
  }
  const button = /aria-label="Edit message"/;
  assert.match(render(m), button);
  assert.match(render({ ...m, role: "ASSISTANT" }), button);
  const thought = { type: "reasoning" as const, reasoning: "private thought" };
  assert.match(render({ ...m, role: "ASSISTANT", parts: [thought, ...m.parts] }), button);
  const reply: MessageDto = {
    ...m, role: "ASSISTANT", parts: [
      { type: "text", text: "first\n" }, thought, { type: "text", text: "next 🍋" },
    ],
  };
  assert.equal(agyEditableBody(reply), "first\nnext 🍋");
  assert.match(render(reply), button);
  const image = { type: "image" as const, url: "file:///fixed.png" };
  assert.equal(agyEditableBody({ ...reply, parts: [...reply.parts, image] }), "first\nnext 🍋");
  const attached = { ...m, parts: [...m.parts, image, { type: "text" as const, text: " 📎" }] };
  assert.equal(agyEditableBody(attached), "draft 📎");
  assert.match(render(attached), button);
  assert.equal(agyEditableBody({ ...m, parts: [image] }), "");
  assert.match(render({ ...m, parts: [image] }), button);
  const result: UIToolPart = {
    type: "tool", toolName: "acp_read_file", input: "{}", toolCallId: "one",
    output: [{ type: "text", text: "private output" }], approvalState: { type: "auto" },
  };
  const server = { type: "server_tool" as const, toolCallId: "two", toolName: "search", status: "completed" as const };
  const progress = { type: "text" as const, text: "checking…" };
  const answer = { ...reply, parts: [progress, result, progress, server, ...reply.parts], stopReason: "incomplete" as const };
  assert.equal(agyEditableBody(answer), "first\nnext 🍋");
  assert.equal(agyEditableBody({ ...answer, parts: [progress, result, thought] }), null);
  assert.equal(agyEditableBody({ ...answer, parts: [progress, server] }), null);
  assert.match(render({ ...reply, stopReason: "incomplete" }), button);
  assert.match(render(m), /aria-label="Next version"/);
  const shell = { ...result, metadata: { acp: { local: true } } };
  assert.equal(isAgyLocalCommand({ ...m, parts: [{ type: "text", text: "!ls" }] }, { ...reply, parts: [shell] }), true);
  assert.equal(isAgyLocalCommand({ ...m, literalInput: true, parts: [{ type: "text", text: "!ls" }] }, { ...reply, parts: [shell] }), false);
  assert.equal(isAgyLocalCommand(m, { ...reply, parts: [result] }), false);
  assert.equal(isAgyLocalCommand(m, { ...reply, parts: [] }), false);
  assert.equal(isAgyLocalCommand(m), false);
  for (const altered of [
    { ...m, isContextCheckpoint: true },
    { ...m, isSynthetic: true },
    { ...reply, parts: [thought] },
  ]) assert.doesNotMatch(render(altered), button);
  for (const text of ["!别开门", "  /restart", "/续写", "/compact"]) {
    const literal = { ...m, parts: [{ type: "text" as const, text }] };
    assert.equal(agyEditableBody(literal), text);
    assert.match(render(literal), button);
  }
});

test("AGY history edits keep the draft across stale identity, upload and commit failure", async () => {
  const calls: unknown[][] = [];
  let cleared = false;
  const editor = {
    key: "editing", conversationId: "c", messageId: "m",
    history: { nodeId: "n", assistantId: "a", generation: 2, sessionId: null },
  };
  const savingHistory = { current: new Set<string>() };
  let draft = { text: "new" };
  const isAttachmentPart = (part: { type: string }) =>
    part.type === "image" || part.type === "video" || part.type === "audio" || part.type === "document";
  const editableBoundary = (parts: Array<{ type: string }>) =>
    parts.reduce((start, part, index) => (part.type === "tool" || part.type === "server_tool" ? index + 1 : start), 0);
  const commit = (overrides: Record<string, unknown> = {}) => extractExecutable(
    "routes/conversations.tsx", "commitEditedMessage", {
      React: { useCallback: (fn: unknown) => fn },
      activeId: "c", editingSession: editor,
      setEditingSession: () => assert.fail("ordinary editor used"),
      savingHistory,
      protectSubmittedUploads: () => {},
      isAttachmentPart,
      editableBoundary,
      useChatInputStore: { getState: () => ({ drafts: { editing: draft } }) },
      detail: {
        id: "c", assistantId: "a", generation: 2, cliSession: { agentId: "builtin:agy", acpSessionId: "sid" },
        messages: [{ id: "n", messages: [{ id: "m", role: "USER", parts: [{ type: "text", text: "old" }] }], selectIndex: 0 }],
      },
      closeHistoryEditor: () => { cleared = true; },
      agyEditableBody, t: (key: string) => key,
      api: { post: async (...args: unknown[]) => { calls.push(args); } },
      ...overrides,
    },
  );
  const parts = [{ type: "text", text: "revised", metadata: { supplied: 1 } }];
  for (const changed of [
    { activeId: "other" }, { detail: null },
    { editingSession: { ...editor, messageId: "other" } },
    ...[{ assistantId: "b" }, { generation: 3 }, { nodeId: "other" }].map(change =>
      ({ editingSession: { ...editor, history: { ...editor.history, ...change } } })),
  ]) await assert.rejects(commit(changed)("m", parts), /picker_changed/);
  await assert.rejects(commit()("m", [{ type: "text", text: " " }]), /edit_failed/);
  assert.deepEqual(calls, []);
  await assert.rejects(commit({ api: { post: async () => { throw new Error("conflict"); } } })("m", parts), /edit_failed/);
  assert.equal(cleared, false);
  assert.equal(savingHistory.current.size, 0);
  const save = commit();
  const pending = save("m", parts, true);
  const concurrent = save("m", parts, true);
  draft = { text: "typed while saving" };
  await Promise.all([pending, concurrent]);
  assert.equal(calls.length, 1);
  assert.equal(cleared, false);
  await save("m", parts, true);
  assert.equal(cleared, true);
  assert.deepEqual(calls[1], ["conversations/c/messages/m/edit", {
    parts: [{ type: "text", text: "revised" }], revokeAffectedCheckpoints: true, expectedNodeId: "n",
  }, { retry: 0 }]);
  await save("m", [...parts, { type: "image", url: "test" }]);
  assert.deepEqual(calls.at(-1), ["conversations/c/messages/m/edit", {
    parts: [{ type: "text", text: "revised" }, { type: "image", url: "test" }], revokeAffectedCheckpoints: false, expectedNodeId: "n",
  }, { retry: 0 }]);
  for (const text of ["!别开门", "/restart", "   /compact", "/续写"]) {
    await save("m", [{ type: "text", text, metadata: { command: "unsafe" } }]);
    assert.deepEqual(calls.at(-1), ["conversations/c/messages/m/edit", {
      parts: [{ type: "text", text }], revokeAffectedCheckpoints: false, expectedNodeId: "n",
    }, { retry: 0 }]);
  }
});

test("AGY without a native session edits local text only and rejects a session acquired meanwhile", async () => {
  const calls: unknown[][] = [];
  const message = { id: "m", role: "USER", parts: [
    { type: "document", fileName: "draft.txt", mime: "text/plain", url: "file:///fixed" },
    { type: "text", text: "body" },
  ] };
  const detail = { id: "c", assistantId: "a", generation: 4, cliSession: { agentId: "builtin:agy" },
    messages: [{ id: "n", messages: [message], selectIndex: 0 }] };
  const isAttachmentPart = (part: { type: string }) =>
    part.type === "image" || part.type === "video" || part.type === "audio" || part.type === "document";
  const editableBoundary = (parts: Array<{ type: string }>) =>
    parts.reduce((start, part, index) => (part.type === "tool" || part.type === "server_tool" ? index + 1 : start), 0);
  const shared = {
    React: { useCallback: (fn: unknown) => fn }, activeId: "c",
    detail, agyEditableBody, isAttachmentPart, editableBoundary,
    protectSubmittedUploads: () => {}, t: (s: string) => s,
    api: { post: async (...args: unknown[]) => { calls.push(args); } },
  };
  let editor: unknown;
  await extractExecutable("routes/conversations.tsx", "handleStartEdit", {
    ...shared, retained: null,
    uuidv4: () => "local", useChatInputStore: { getState: () => ({
      setText: (key: string, text: string) => assert.deepEqual([key, text], ["edit-local", "body"]),
    }) },
    setEditingSession: (session: unknown) => { editor = session; },
  })(message);
  assert.ok(editor);
  assert.deepEqual(calls, []);
  const commit = (current: unknown) => extractExecutable("routes/conversations.tsx", "commitEditedMessage", {
    ...shared, detail: current, editingSession: editor, savingHistory: { current: new Set() },
    setEditingSession: () => assert.fail("ordinary editor used"),
    useChatInputStore: { getState: () => ({ drafts: {} }) }, closeHistoryEditor: () => {},
  });
  const replacement = [{ type: "text", text: "/restart" }];
  await commit({ ...detail, cliSession: { agentId: "builtin:agy", acpSessionId: "new" } })("m", replacement);
  await commit(detail)("m", replacement);
  assert.deepEqual(calls, [
    ["conversations/c/messages/m/edit", { parts: replacement, revokeAffectedCheckpoints: false, expectedNodeId: "n" }, { retry: 0 }],
    ["conversations/c/messages/m/edit", { parts: replacement, revokeAffectedCheckpoints: false, expectedNodeId: "n" }, { retry: 0 }],
  ]);
});

test("branch arrows send both IDs, reject invalid indices and report a stale selection", async () => {
  const events: unknown[] = [];
  const action = extractExecutable("components/message/chat-message.tsx", "handleSwitchBranch", {
    React: { useCallback: (fn: unknown) => fn },
    message: { id: "a" }, node: { id: "n", messages: [{ id: "a" }, { id: "b" }], selectIndex: 0 },
    setSwitchingBranch: (value: unknown) => events.push(value),
    onSelectBranch: (...args: unknown[]) => { events.push(args); throw new Error("stale"); },
    t: (key: string) => key, toast: { error: (msg: string) => events.push(msg) },
  });
  for (const i of [-1, 0, 2]) await action(i);
  assert.deepEqual(events, []);
  await action(1);
  assert.deepEqual(events, [
    true, ["n", 1, { expectedCurrentId: "a", expectedTargetId: "b" }], "chat_message.branch_changed", false,
  ]);
});

test("a revised AGY chat saves without requesting a reply and retains a rejected draft", async () => {
  const output: boolean[] = [];
  const submit = (active: boolean, errorCode?: string) => extractExecutable("routes/conversations.tsx", "handleSendNoAnswer", {
    React: { useCallback: (fn: unknown) => fn },
    editingSession: null, agyRevisionActive: active, t: (key: string) => key, ApiError,
    handleSubmit: async (answer: boolean) => {
      if (errorCode) throw new ApiError("conflict", 409, errorCode);
      output.push(answer);
    },
  });
  await submit(true)();
  await assert.rejects(submit(false, "AGY_REVISION_NEEDS_REPLY")(), /needs_reply/);
  assert.deepEqual(output, [false]);
  await submit(false)();
  assert.deepEqual(output, [false, false]);
});

test("deleting a message and deleting a version keep distinct intents in a revised conversation", async () => {
  const events: string[] = [];
  const ask = { id: "q", role: "USER" };
  const reply = { id: "a", role: "ASSISTANT" };
  const remove = (revised: boolean, nodes: unknown[], seeded = false, serverRejected = false) => extractExecutable(
    "routes/conversations.tsx", "handleDeleteMessage", {
      React: { useCallback: (fn: unknown) => fn },
      activeId: "c", deleteBlocked: false, deletableNodes: nodes, showDeleteUndo: () => {},
      detail: { cliSession: { agentId: revised ? "builtin:agy" : "other", needsHistorySeed: seeded } }, ApiError,
      t: (s: string) => s, toast: { error: (msg: string) => events.push(msg) },
      affectedCheckpointsForMessage: () => [],
      api: { delete: async (path: string) => {
        if (serverRejected) throw new ApiError("changed", 409, "AGY_LAST_VERSION");
        events.push(path);
      } },
    },
  );
  const pair = [{ messages: [ask], selectIndex: 0 }, { messages: [reply], selectIndex: 0 }];
  await remove(true, pair)("a");
  await remove(true, pair)("q");
  await remove(true, [pair[0]], true)("q");
  await remove(false, pair)("a");
  await remove(true, [pair[0]])("q");
  await remove(true, [{ messages: [reply, { id: "other", role: "ASSISTANT" }], selectIndex: 0 }])("a");
  await remove(true, [pair[0]], false, true)("q");
  assert.deepEqual(events, [
    "conversations/c/messages/a?intent=message&selected=a",
    "conversations/c/messages/q?intent=message&selected=q",
    "conversations/c/messages/q?intent=message&selected=q",
    "conversations/c/messages/a?intent=message&selected=a",
    "conversations/c/messages/q?intent=message&selected=q",
    "conversations/c/messages/a?intent=version&selected=a",
    "conversations.cli.delete_failed",
  ]);
});

test("history support is checked only when editing an unresolved local session, with no message or credential in the probe", async () => {
  const events: unknown[] = [];
  const message = { id: "m", role: "ASSISTANT", parts: [{ type: "text", text: "visible reply" }] };
  const editableBoundary = (parts: Array<{ type: string }>) =>
    parts.reduce((start, part, index) => (part.type === "tool" || part.type === "server_tool" ? index + 1 : start), 0);
  const open = extractExecutable("routes/conversations.tsx", "handleStartEdit", {
    React: { useCallback: (fn: unknown) => fn }, activeId: "c",
    detail: {
      id: "c", assistantId: "a", generation: 1, cliSession: { agentId: "builtin:agy", acpSessionId: "sid" },
      messages: [{ id: "n", messages: [message], selectIndex: 0 }],
    },
    retained: null, agyEditableBody, editableBoundary, toEditAttachments: () => [],
    t: (s: string) => s, toast: { error: (msg: string) => events.push(msg) },
    uuidv4: () => "trial",
    useChatInputStore: { getState: () => ({ setText: (key: string) => events.push(key), addParts: () => {} }) },
    setEditingSession: () => { events.push("edit"); },
    api: { post: () => assert.fail("history-check probe must not run") },
  });
  await open(message);
  assert.deepEqual(events, ["edit-trial", "edit"]);
});

test("branch selection during AGY editing explains how to finish without reporting stale history", async () => {
  const notices: string[] = [];
  const select = extractExecutable("routes/conversations.tsx", "handleSelectBranch", {
    React: { useCallback: (fn: unknown) => fn }, activeId: "c", historyEditor: { key: "draft" },
    detail: {},
    t: (s: string) => s, toast: { info: (msg: string) => notices.push(msg) },
    api: { post: () => assert.fail("must finish editing first") },
  });
  await select("n", 1, { expectedCurrentId: "old", expectedTargetId: "new" });
  assert.deepEqual(notices, ["conversations.cli.edit_finish_first"]);
});

test("only changing a version behind a later checkpoint requires confirmation and its exact IDs", async () => {
  const calls: unknown[][] = [];
  const dialogs: number[] = [];
  const earlier = { id: "before", messages: [{ id: "earlier", isContextCheckpoint: true }], selectIndex: 0 };
  const later = { id: "after", messages: [
    { id: "unused", isContextCheckpoint: true }, { id: "later", isContextCheckpoint: true },
  ], selectIndex: 1 };
  const reset = { id: "reset", messages: [{ id: "clear", isContextCheckpoint: true, checkpointMeta: { kind: "clear" } }], selectIndex: 0 };
  const node = { id: "n", messages: [{ id: "old" }, { id: "new" }], selectIndex: 0 };
  const identity = { expectedCurrentId: "old", expectedTargetId: "new" };
  const click = (messages: unknown[], confirm: boolean) =>
    extractExecutable("routes/conversations.tsx", "handleSelectBranch", {
      React: { useCallback: (fn: unknown) => fn }, activeId: "c", historyEditor: null,
      detail: { id: "c", cliSession: { agentId: "builtin:agy", acpSessionId: "sid" }, messages },
      affectedCheckpointsForMessage,
      t: (_: string, { count }: { count: number }) => count,
      setSummaryChoice: (choice: { count: number; choose: (value: boolean | null) => void } | null) => {
        if (choice) { dialogs.push(choice.count); choice.choose(confirm ? true : null); }
      },
      api: { post: async (...args: unknown[]) => { calls.push(args); } },
    })("n", 1, identity);
  await click([earlier, node], false);
  await click([earlier, node, later, reset], false);
  await click([earlier, node, later, reset], true);
  assert.deepEqual(dialogs, [1, 1]);
  assert.deepEqual(calls, [
    ["conversations/c/nodes/n/select", { selectIndex: 1, ...identity }, { retry: 0 }],
    ["conversations/c/nodes/n/select", {
      selectIndex: 1, ...identity, revokeAffectedCheckpoints: true, expectedAffectedCheckpoints: ["later"],
    }, { retry: 0 }],
  ]);
});

test("plain API edit, branch and regeneration stay independent of AGY checks", async () => {
  const calls: unknown[][] = [];
  const pinRequests: Array<[string, string]> = [];
  const confirmedPins: unknown[] = [];
  const cancelledPins: unknown[] = [];
  const editor = { conversationId: "c", messageId: "m", key: "k" };
  const base = {
    React: { useCallback: (cb: unknown) => cb }, activeId: "c", editingSession: editor,
    detail: {}, isCliSession: false, canEditAgyHistory: false, historyEditor: null, compressRunning: false, pureText: false,
    isDesktop: false,
    mayCheckAgyHistory: false, checkAgyHistory: null,
    uuidv4: () => "op-regen",
    beginPendingRegeneratePin: (messageId: string, operationId: string) => {
      pinRequests.push([messageId, operationId]);
      return { seq: 1, visitToken: 1 };
    },
    confirmPendingRegeneratePin: (token: unknown) => { confirmedPins.push(token); },
    handleCancelPinToken: (token: unknown) => { cancelledPins.push(token); },
    protectSubmittedUploads: () => {}, closeHistoryEditor: () => assert.fail("history editor used"),
    setEditingSession: (f: (e: unknown) => unknown) => assert.equal(f(editor), null),
    t: (s: string) => s, api: { post: async (...args: unknown[]) => { calls.push(args); return { status: "accepted" }; } },
  };
  const run = (key: string) => extractExecutable("routes/conversations.tsx", key, base);
  const parts = [{ type: "text", text: "ordinary" }];
  await run("commitEditedMessage")("m", parts);
  await run("handleSelectBranch")("n", 1, { expectedCurrentId: "m", expectedTargetId: "m2" });
  await run("handleRegenerate")("m2");
  assert.deepEqual(calls, [
    ["conversations/c/messages/m/edit", { parts, revokeAffectedCheckpoints: false }],
    ["conversations/c/nodes/n/select", { selectIndex: 1, expectedCurrentId: "m", expectedTargetId: "m2" }, { retry: 0 }],
    ["conversations/c/regenerate", { messageId: "m2", operationId: "op-regen" }],
  ]);
  assert.deepEqual(pinRequests, [["m2", "op-regen"]]);
  assert.deepEqual(confirmedPins, [{ seq: 1, visitToken: 1 }]);
  assert.deepEqual(cancelledPins, []);
});

// --------------------------------------------------------------------------- 6. ACP Tools & Diffs

test("generateUnifiedDiff and extractAcpDiffs handle creations, deletions, edits, and large inputs", () => {
  assert.equal(generateUnifiedDiff("same", "same", "a.ts"), null);
  assert.equal(generateUnifiedDiff("a\r\nb", "a\nb", "a.ts"), null);

  const created = generateUnifiedDiff("", "line1\nline2", "new.txt");
  assert.ok(created);
  assert.match(created, /^--- a\/new\.txt\n\+\+\+ b\/new\.txt\n@@ -0,0 \+1,2 @@\n\+line1\n\+line2$/);

  const deleted = generateUnifiedDiff("gone", "", "old.txt");
  assert.ok(deleted);
  assert.match(deleted, /@@ -1,1 \+0,0 @@\n-gone/);

  const edited = generateUnifiedDiff("a\nb\nc\nd\ne\nf", "a\nb\nC\nd\ne\nf", "src/app.ts");
  assert.ok(edited);
  assert.match(edited, /--- a\/src\/app\.ts/);
  assert.match(edited, /\+\+\+ b\/src\/app\.ts/);
  assert.match(edited, /-c\n\+C/);

  const extracted = extractAcpDiffs({
    kind: "edit",
    content: [
      { type: "text", text: "ignored" },
      { type: "diff", path: "src/foo.ts", oldText: "old", newText: "new" },
    ],
  });
  assert.equal(extracted.length, 1);
  assert.equal(extracted[0].path, "src/foo.ts");
  assert.match(extracted[0].diff, /-old\n\+new/);
});

test("ToolPart renders acp_* cards, collapsed titles, !shell local badge, diffs, approvals, and cancelled acp_ask_question", () => {
  const renderTool = (tool: UIToolPart, loading = false) =>
    renderToStaticMarkup(
      createElement(ToolPart, {
        tool,
        loading,
        onToolApproval: async () => {},
      }),
    );

  // Local !shell command
  const localShell: UIToolPart = {
    type: "tool",
    toolCallId: "shell-1",
    toolName: "acp_shell",
    input: JSON.stringify({ command: "git status" }),
    output: [{ type: "text", text: "On branch main\nnothing to commit" }],
    approvalState: { type: "auto" },
    metadata: {
      acp: { kind: "execute", title: "git\nstatus", status: "completed", local: true },
    },
  };
  assert.equal(isAcpToolPart(localShell), true);
  assert.equal(getAcpToolTitle(localShell, parseAcpMetadata(localShell)), "git status");
  const shellHtml = renderTool(localShell);
  assert.match(shellHtml, /data-acp-local/);
  assert.ok(shellHtml.includes("!shell"));
  assert.ok(shellHtml.includes("git status"));
  assert.ok(shellHtml.includes("On branch main"));

  // Diff rendering + line truncation (> 8 lines)
  const longOld = Array.from({ length: 12 }, (_, i) => `old ${i + 1}`).join("\n");
  const longNew = Array.from({ length: 12 }, (_, i) => `new ${i + 1}`).join("\n");
  const editTool: UIToolPart = {
    type: "tool",
    toolCallId: "edit-1",
    toolName: "acp_edit",
    input: "{}",
    output: [{ type: "text", text: "[completed]" }],
    approvalState: { type: "auto" },
    metadata: {
      acp: {
        kind: "edit",
        title: "Edit src/index.ts",
        content: [{ type: "diff", path: "src/index.ts", oldText: longOld, newText: longNew }],
      },
    },
  };
  const editHtml = renderTool(editTool);
  assert.match(editHtml, /data-acp-diff/);
  assert.ok(editHtml.includes("--- a/src/index.ts"));
  assert.ok(editHtml.includes("+++ b/src/index.ts"));
  assert.match(editHtml, /more line\(s\)/);

  // Tool without acp_ prefix but with metadata.acp
  const customAcp: UIToolPart = {
    type: "tool",
    toolCallId: "c-1",
    toolName: "custom_runner",
    input: "{}",
    output: [{ type: "text", text: "ok" }],
    approvalState: { type: "auto" },
    metadata: { acp: { kind: "read", title: "Read package.json" } },
  };
  assert.equal(isAcpToolPart(customAcp), true);
  assert.ok(renderTool(customAcp).includes("Read package.json"));

  // acp_ask_question cancelled / completed with empty text output renders safely without <pre>
  const askQuestion: UIToolPart = {
    type: "tool",
    toolCallId: "q-1",
    toolName: "acp_ask_question",
    input: "{}",
    output: [{ type: "text", text: "" }],
    approvalState: { type: "auto" },
    metadata: { acp: { kind: "other", title: "Pick a color", status: "completed" } },
  };
  const askHtml = renderTool(askQuestion);
  assert.ok(askHtml.includes("Pick a color"));
  assert.doesNotMatch(askHtml, /data-acp-output/);

  // Pending approval on acp_* tool preserves approve/deny buttons
  const pendingAcp: UIToolPart = {
    type: "tool",
    toolCallId: "p-1",
    toolName: "acp_run_command",
    input: JSON.stringify({ CommandLine: "rm -rf build" }),
    output: [],
    approvalState: { type: "pending" },
    metadata: { acp: { kind: "execute", title: "rm -rf build", status: "pending" } },
  };
  const pendingHtml = renderTool(pendingAcp, true);
  assert.equal((pendingHtml.match(/<button/g) ?? []).length >= 2, true);
});

// --------------------------------------------------------------------------- 7. CharacterPicker Notice

test("CharacterPickerCliNotice stays empty now that character chats support CLI", () => {
  assert.equal(renderToStaticMarkup(createElement(CharacterPickerCliNotice, { defaultCliAgentId: null })), "");
  assert.equal(renderToStaticMarkup(createElement(CharacterPickerCliNotice, { defaultCliAgentId: undefined })), "");
  assert.equal(
    renderToStaticMarkup(createElement(CharacterPickerCliNotice, { defaultCliAgentId: "builtin:agy" })),
    "",
  );
});

// --------------------------------------------------------------------------- 8. Bilingual Locale Key Alignment

function flattenKeys(value: unknown, prefix = ""): string[] {
  if (!value || typeof value !== "object" || Array.isArray(value)) return [prefix];
  return Object.entries(value).flatMap(([key, child]) =>
    flattenKeys(child, prefix ? `${prefix}.${key}` : key),
  );
}

test("en-US and zh-CN locale keys are strictly aligned across common, input, message, and page", () => {
  for (const [name, enObj, zhObj] of [
    ["common", enCommon, zhCommon],
    ["input", enInput, zhInput],
    ["message", enMessage, zhMessage],
    ["page", enPage, zhPage],
  ] as const) {
    assert.deepEqual(
      flattenKeys(zhObj).sort(),
      flattenKeys(enObj).sort(),
      `${name}.json keys mismatch between en-US and zh-CN`,
    );
  }
});
