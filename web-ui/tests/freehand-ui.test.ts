import assert from "node:assert/strict";
import { register } from "node:module";
import test from "node:test";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import i18next from "i18next";
import { cloneElement, createElement, type ReactElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { initReactI18next } from "react-i18next";
import { MemoryRouter } from "react-router";

import { cliExpectations, cliSuggestions, formatCliSessionSummary, isFreehandAgy, selectsFreehand, type CliChoices } from "../app/lib/cli";
import api, { ApiError } from "../app/services/api";
import type { ToolPart as Tool, UIMessagePart } from "../app/types";
import common from "../app/locales/zh-CN/common.json";
import input from "../app/locales/zh-CN/input.json";
import message from "../app/locales/zh-CN/message.json";
import page from "../app/locales/zh-CN/page.json";
import workspace from "../app/overlay/locales/zh-CN/workspace.json";
import workspaceEn from "../app/overlay/locales/en-US/workspace.json";

register("./helpers/css-stub-loader.mjs", import.meta.url);
register("./helpers/svg-stub-loader.mjs", import.meta.url);
const { ChatInput } = await import("../app/components/input/chat-input");
const { ToolPart } = await import("../app/components/message/parts/tool-part");
const { CliPicker } = await import("../app/components/cli-picker");
const { ContextManager } = await import("../app/components/context-manager");
const { useSettingsStore } = await import("../app/stores");
const {
  WORKSPACE_MODES, workspaceApiMode, workspaceMode, workspaceToolEnablementIds,
  freehandCommandPolicy, workspaceApi, workspaceQueryKeys, workspaceModeExpectations, workspaceCodemodeMode, parseModeChangeConflict,
} = await import("../app/overlay/lib/workspace");

await i18next.use(initReactI18next).init({
  lng: "zh-CN", resources: { "zh-CN": { common, input, message, page, workspace } },
  interpolation: { escapeValue: false },
});

const assistantId = "assistant";
const agy = "builtin:agy";
Object.assign(useSettingsStore.getInitialState(), {
  settings: {
    assistantId, displaySetting: { sendOnEnter: true }, assistants: [{ id: assistantId, workspaceId: "w" }],
    providers: [], quickMessages: [], modeInjections: [], lorebooks: [], mcpServers: [], searchServices: [],
  },
});

function render(element: ReactElement, client = new QueryClient()) {
  return renderToStaticMarkup(createElement(QueryClientProvider, { client }, createElement(MemoryRouter, {}, element)));
}

test("workspace modes round-trip, including legacy flags and an unknown future mode", () => {
  assert.deepEqual(WORKSPACE_MODES.map(mode => workspace.list.mode[mode]), ["标准", "Freehand"]);
  assert.deepEqual(WORKSPACE_MODES.map(mode => workspaceEn.list.mode[mode]), ["Standard", "Freehand"]);
  for (const mode of WORKSPACE_MODES) assert.equal(workspaceMode({ mode: workspaceApiMode(mode) }), mode);
  assert.equal(workspaceMode({ freehand: true }), "freehand");
  assert.equal(workspaceMode({ harnessMinimal: true, freehand: true }), "freehand");
  assert.equal(workspaceMode({ mode: "future" as never }), null);
  assert.deepEqual(workspaceToolEnablementIds("freehand"), ["bash"]);
  assert.equal(workspaceCodemodeMode({ mode: "freehand", codemodeMode: "only" }), "off");
  assert.equal(workspaceCodemodeMode({ mode: "normal", codemodeMode: "only" }), "only");
});

test("a stale page cannot authorize a Freehand switch with a newer preflight or missing capability", () => {
  const initial = { mode: "freehand", updatedAt: 44, policyEpoch: 7 } as const;
  const response = {
    hasActiveModelExecution: false, hasActiveCliGeneration: false,
    requiresConfirmation: false, reasons: [],
  };
  const current = { ...response, currentMode: initial.mode, currentUpdatedAt: 44, currentPolicyEpoch: 7 };
  assert.deepEqual(workspaceModeExpectations(initial, current, "normal"), {
    expectedMode: "freehand", expectedUpdatedAt: 44, expectedPolicyEpoch: 7,
  });
  assert.equal(workspaceModeExpectations(initial, response, "normal"), "unsupported");
  assert.equal(workspaceModeExpectations({ mode: "normal", updatedAt: 44 }, response, "freehand"), "unsupported");
  assert.equal(workspaceModeExpectations(initial, { ...current, currentMode: "normal" }, "normal"), "stale");
  assert.equal(workspaceModeExpectations(initial, { ...current, currentUpdatedAt: 45 }, "normal"), "stale");
  assert.equal(workspaceModeExpectations(initial, { ...current, currentPolicyEpoch: 8 }, "normal"), "stale");
  const conflict = parseModeChangeConflict(new ApiError("activity", 409, "MODE_CHANGE_CONFIRMATION_REQUIRED", {
    preflight: { ...current, requiresConfirmation: true, hasActiveCliGeneration: true },
  }));
  assert.equal(conflict?.preflight.currentPolicyEpoch, 7);
  assert.equal(conflict?.preflight.hasActiveCliGeneration, true);
  for (const code of ["WORKSPACE_STATE_CONFLICT", "WORKSPACE_MODE_STALE_OR_UNCONFIRMED"]) {
    assert.equal(parseModeChangeConflict(new ApiError("stale", 409, code, { preflight: current })), null);
  }
});

test("command permissions merge both names, respect damaged data and retain SSH defaults", () => {
  assert.equal(freehandCommandPolicy({ toolEnablement: {}, remoteEnabled: true }).needsApproval, true);
  assert.equal(freehandCommandPolicy({ toolEnablement: {}, toolEnablementCorrupt: true }).enabled, false);
  for (const key of ["bash", "workspace_shell"]) {
    const policy = freehandCommandPolicy({
      toolEnablement: { [key]: false }, toolApprovals: { bash: false, workspace_shell: false, [key]: true },
    });
    assert.deepEqual(policy, { enabled: false, needsApproval: true });
  }
  assert.equal(freehandCommandPolicy({ remoteEnabled: true, toolApprovals: { bash: false } }).needsApproval, false);
});

test("Freehand creation never submits a previously selected script mode", async t => {
  const request = t.mock.method(api, "post", async () => ({ mode: "normal" }));
  const response = await workspaceApi.create("Notes", "freehand", undefined, "hybrid");
  assert.equal(response.mode, "normal");
  assert.deepEqual(request.mock.calls[0].arguments[1], {
    name: "Notes", mode: "freehand", freehand: true,
  });
});

const choices: CliChoices = {
  agents: [{ id: agy, name: "Antigravity", builtIn: true }], available: true, shared: false,
  workspaceId: "w", workspaceMode: "freehand", runtimeGeneration: "runtime",
  effectiveAgentId: agy, effectiveFreehand: false, currentIdentityLabel: "raw_agy",
  hasHistory: true, canOpenFreehandNewChat: true, generation: 3, revision: 7,
};

test("same agent ID can select a different profile while pinning the original session and host", () => {
  assert.equal(selectsFreehand(choices, agy), true);
  assert.equal(selectsFreehand(choices, null), false);
  assert.equal(selectsFreehand({ ...choices, available: false, reason: "remote" }, agy), false);
  assert.equal(selectsFreehand({ ...choices, shared: true }, agy), false);
  assert.deepEqual(cliExpectations(choices), {
    expectedFreehand: false, expectedWorkspaceId: "w", expectedWorkspaceMode: "freehand",
    expectedRuntimeGeneration: "runtime", expectedGeneration: 3, expectedRevision: 7,
  });
  const session = { agentId: agy, permissionMode: "ask", freehandWorkspaceId: "w" } as const;
  assert.ok(isFreehandAgy(session));
  assert.match(formatCliSessionSummary(session), /Antigravity · Freehand/);
  assert.ok(!isFreehandAgy({ ...session, agentId: "custom" }));
});

function picker(overrides: Partial<CliChoices>) {
  const client = new QueryClient();
  const data = { ...choices, ...overrides };
  client.setQueryDefaults(["cli-choices"], { initialData: data });
  client.setQueryData(workspaceQueryKeys.list, [{
    id: "w", name: "Notes", mode: "freehand", remoteEnabled: data.reason === "remote", remote: { host: "desk" },
  }]);
  return render(createElement(CliPicker, {
    assistantId, conversationId: "chat", agentId: data.effectiveAgentId ?? null, hasHistory: data.hasHistory,
    freehand: !!data.effectiveFreehand, disabled: false, onSelect: async () => {}, onConflict: () => {},
  }), client);
}

test("old Antigravity stays identifiable and can open a new Freehand chat", () => {
  const markup = picker({});
  assert.match(markup, /原版 Antigravity/);
  assert.match(markup, /用 Freehand 新开/);
  assert.match(markup, /历史和草稿留在原处/);
  assert.match(markup, /Freehand · 手机 Linux/);
  assert.doesNotMatch(markup, /cli-choice-builtin:agy"[^>]* disabled=""/);
  assert.match(picker({ currentIdentityLabel: "workspace_agent" }), /工作区代理/);
  const current = picker({ currentIdentityLabel: "freehand", effectiveFreehand: true, defaultFreehand: true, canOpenFreehandNewChat: false });
  assert.doesNotMatch(current, /用 Freehand 新开/);
  assert.match(current, /此助手在此工作区的新对话默认使用此 CLI/);
  assert.match(current, /aria-checked="true"/);
});

test("SSH and unbound chats explain the limit without hiding ordinary chat or blocking shared CLI", () => {
  const ssh = picker({ reason: "remote", available: false, effectiveAgentId: null, currentIdentityLabel: null });
  assert.match(ssh, /SSH · desk/);
  assert.match(ssh, /电脑直连工作区不能启动手机上的 Antigravity/);
  assert.match(ssh, /cli-choice-builtin:agy"[^>]* disabled=""/);
  assert.match(ssh, /普通对话/);
  const shared = picker({ workspaceId: null, workspaceMode: null, shared: true, unavailableReason: "使用 Freehand 需要绑定本机工作区。", effectiveAgentId: null });
  assert.match(shared, /使用 Freehand 需要绑定手机上的工作区/);
  assert.doesNotMatch(shared, /cli-choice-builtin:agy"[^>]* disabled=""/);
});

test("an advertised but unaligned compact command is not suggested for Freehand", () => {
  const session = { agentId: agy, permissionMode: "ask", profileMode: "freehand" } as const;
  const snapshot = { agentId: agy, active: true, busy: false, conversationId: "chat", compactSupported: false,
    runtime: { commandsReady: true, commands: [{ name: "compact", description: "" }], configOptions: [], models: [], modes: [] } };
  assert.deepEqual(cliSuggestions("/comp", session, snapshot), []);
  assert.equal(cliSuggestions("/comp", session, { ...snapshot, compactSupported: true })[0].source, "app");
});

function composer(value: string, attachments: UIMessagePart[], generating = true) {
  const client = new QueryClient();
  client.setQueryData(workspaceQueryKeys.list, [{ id: "w", name: "Notes", mode: "freehand", shellStatus: "READY" }]);
  return render(createElement(ChatInput, {
    value, attachments, isGenerating: generating, onStop: () => {}, onSend: () => {},
    onValueChange: () => {}, onAddParts: () => {}, onRemovePart: () => {},
  }), client);
}

test("the draft stop bar coexists with queueing for both text and attachment-only input", () => {
  const text = composer("保留这段草稿", []);
  assert.match(text, /chat-stop-current-turn/);
  assert.match(text, /保留这段草稿/);
  assert.match(text, /Freehand · 手机 Linux/);
  assert.match(text, new RegExp(input.chat.send));
  assert.match(composer(" ", [{ type: "document", url: "/file", mime: "text/plain", fileName: "notes.txt" }]), /chat-stop-current-turn/);
  assert.doesNotMatch(composer("  ", []), /chat-stop-current-turn/);
  assert.doesNotMatch(composer("draft", [], false), /chat-stop-current-turn/);
});

function command(overrides: Partial<Tool>) {
  return renderToStaticMarkup(createElement(ToolPart, { tool: {
    type: "tool", toolName: "acp_run_command", toolCallId: "c", input: '{"CommandLine":"pwd"}',
    output: [], approvalState: { type: "auto" }, ...overrides,
  } }));
}

test("background commands keep their task ID and preview notice until a real exit arrives", () => {
  const html = command({ metadata: { acp: { status: "background", backgroundTaskId: "task-62", previewOnly: true } } });
  assert.match(html, /已转入后台.*task-62/);
  assert.match(html, /仅收到输出预览/);
  assert.doesNotMatch(html, /失败|未执行/);
  const finished = command({ metadata: { acp: { status: "completed", backgroundTaskId: "task-62", exitCode: 0 } } });
  assert.doesNotMatch(finished, /已转入后台/);
  assert.match(finished, /退出码 0/);
});

test("unknown exit and explicit denial have distinct receipts for Antigravity and renamed Bash", () => {
  for (const status of ["interrupted_unconfirmed", "outcome_unknown"]) {
    const html = command({ metadata: { acp: { status } } });
    assert.match(html, /回复已停，命令是否结束未确认/);
    assert.doesNotMatch(html, /失败|未执行/);
  }
  const bash = command({
    toolName: "renamed", localBinding: {
      identity: { implementationId: "freehand_bash", mode: "freehand", stableId: "bash", workspaceId: "w" },
      originalWireName: "renamed", conversationId: "chat", messageId: "m", toolCallId: "c", issuedAt: 1, signature: "",
    },
    output: [{ type: "text", text: '{"status":"outcome_unknown"}' }],
  });
  assert.match(bash, /回复已停，命令是否结束未确认/);
  assert.match(command({ approvalState: { type: "denied", reason: "" } }), /已拒绝，命令未执行/);
});

function context(managed: boolean, active: boolean, canUndo: boolean, busy = false, pending = false) {
  const client = new QueryClient();
  client.setQueryDefaults(["context-preview"], { initialData: {
    role: "main", cli: managed, meter: {}, tools: [],
    sections: [{
      kind: "history", title: "USER", text: "outbound <text>", source: "history",
      messageId: "m1", tokens: 5, omitted: null, delivery: null, origin: null,
    }],
    freehand: { active, pending, canUndo, omittedTurnCount: 2, customBlockCount: 3, attachedImageCount: 1,
      messages: [{ role: "user", text: "outbound <text>" }] },
  } });
  // Render the dialog body inline because a portal has no target during SSR.
  function InlineManager() {
    const dialog = ContextManager({
      conversationId: "chat", target: { tab: "preview" }, draft: [], busy, close: () => {},
      freehandAgy: managed, compactSupported: false, onAppSummary: async () => {},
    });
    return cloneElement(dialog, {}, dialog.props.children.props.children);
  }
  return render(createElement(InlineManager), client);
}

test("working copy hides when inactive, shows pending/active badges, escapes content, and uses clickable aria-disabled gates", () => {
  const html = context(false, true, false);
  assert.match(html, />工作稿</);
  assert.match(html, /工作稿生效中/);
  assert.match(html, /略去 2 轮 · 新增 3 段 · 附图 1 张/);
  assert.match(html, /由模型整理，仅用于后续发送/);
  assert.match(html, /outbound &lt;text&gt;/);
  assert.doesNotMatch(html, /预览发送内容/);
  assert.match(html, /aria-disabled="true"[^>]*>撤销本次整理/);
  assert.doesNotMatch(html, /aria-disabled="true"[^>]*>恢复原文参与发送/);

  const pendingHtml = context(false, false, false, false, true);
  assert.match(pendingHtml, /data-testid="freehand-memory"/);
  assert.match(pendingHtml, /待下轮生效/);
  assert.match(pendingHtml, /aria-disabled="true"[^>]*>撤销本次整理/);
  assert.doesNotMatch(pendingHtml, /aria-disabled="true"[^>]*>恢复原文参与发送/);

  const inactive = context(false, false, false, false, false);
  assert.doesNotMatch(inactive, /data-testid="freehand-memory"/);
  assert.doesNotMatch(inactive, />工作稿</);

  const busyHtml = context(false, true, true, true);
  assert.match(busyHtml, /aria-disabled="true"[^>]*>撤销本次整理/);
  assert.match(busyHtml, /aria-disabled="true"[^>]*>恢复原文参与发送/);
});

test("Antigravity explains the missing native command and keeps app summary independent", () => {
  const html = context(true, true, true);
  assert.match(html, /由 Antigravity 管理上下文/);
  assert.match(html, /当前会话未提供原生压缩命令，仍可使用 RikkiHub 摘要/);
  assert.match(html, /disabled=""[^>]*>Antigravity 原生压缩/);
  assert.match(html, /生成 RikkiHub 摘要/);
  assert.doesNotMatch(html, /disabled=""[^>]*>生成 RikkiHub 摘要|撤销本次整理/);
});
