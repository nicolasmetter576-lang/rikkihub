import assert from "node:assert/strict";
import { register } from "node:module";
import test from "node:test";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import i18next from "i18next";
import { cloneElement, createElement, type ReactElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { initReactI18next } from "react-i18next";
import { MemoryRouter } from "react-router";

import {
  buildContextDisplayRows,
  buildVisiblePartsForCopy,
  contextCollapsedPartKey,
  contextPartKey,
  getEffectiveContextDisplay,
  groupContextDisplayBlocks,
  hasContextDisplayChanges,
  planContextDisplayReveal,
  resolveContextScrollTarget,
  segmentMessageParts,
} from "../app/lib/context-display";
import { attachReadingPosition, type ReadingAnchor, type ReadingPositionElement } from "../app/lib/reading-position";
import type { ContextDisplay, MessageDto, MessageNodeDto, UIMessagePart } from "../app/types";
import enMessage from "../app/locales/en-US/message.json";
import zhMessage from "../app/locales/zh-CN/message.json";
import enPage from "../app/locales/en-US/page.json";
import zhPage from "../app/locales/zh-CN/page.json";
import enSettings from "../app/overlay/locales/en-US/settings.json";
import zhSettings from "../app/overlay/locales/zh-CN/settings.json";

register("./helpers/css-stub-loader.mjs", import.meta.url);
register("./helpers/svg-stub-loader.mjs", import.meta.url);

const { ChatMessage } = await import("../app/components/message/chat-message");
const { ContextCollapsedMessages, ContextCollapsedParts, ContextNoteCard } = await import(
  "../app/components/message/context-display-blocks"
);
const { ContextDisplayToggleContext, ToolPart } = await import(
  "../app/components/message/parts/tool-part"
);
const { ContextManager } = await import("../app/components/context-manager");
const { isPinnableMessage } = await import("../app/components/conversation-pin");

await i18next.use(initReactI18next).init({
  lng: "zh-CN",
  resources: {
    "zh-CN": { message: zhMessage, page: zhPage, settings: zhSettings },
    "en-US": { message: enMessage, page: enPage, settings: enSettings },
  },
  interpolation: { escapeValue: false },
});

function makeMessage(id: string, role: MessageDto["role"], parts: UIMessagePart[]): MessageDto {
  return {
    id,
    role,
    parts,
    createdAt: "2027-01-01T00:00:00Z",
  };
}

function makeEntry(message: MessageDto): { node: MessageNodeDto; message: MessageDto } {
  return {
    node: { id: `node-${message.id}`, messages: [message], selectIndex: 0 },
    message,
  };
}

function makeTool(name: string, outputText: string, callId = "call-1"): Extract<UIMessagePart, { type: "tool" }> {
  return {
    type: "tool",
    toolName: name,
    toolCallId: callId,
    input: '{"path":"logs/sync.log"}',
    output: [{ type: "text", text: outputText }],
    approvalState: { type: "auto" },
  };
}

function render(element: ReactElement, client = new QueryClient()) {
  return renderToStaticMarkup(
    createElement(QueryClientProvider, { client }, createElement(MemoryRouter, {}, element)),
  );
}

test("documented wire-format JSON example projects collapsed row, shortened user text, partial assistant parts, and note in exact order", () => {
  const wireDisplay: ContextDisplay = JSON.parse(`{
    "collapsed": [
      "00000000-0000-0000-0000-000000000001",
      "00000000-0000-0000-0000-000000000002"
    ],
    "parts": {
      "00000000-0000-0000-0000-000000000003": [
        { "kind": "TEXT", "text": "需求要点" }
      ],
      "00000000-0000-0000-0000-000000000004": [
        { "kind": "COLLAPSE", "text": null },
        { "kind": "COLLAPSE", "text": null },
        { "kind": "KEEP", "text": null },
        { "kind": "TOOL_OUTPUT", "text": "共 3 处" },
        { "kind": "KEEP", "text": null }
      ]
    },
    "notes": [
      {
        "id": "00000000-0000-0000-0000-000000000009",
        "after": "00000000-0000-0000-0000-000000000004",
        "text": "已确认用方案 B"
      }
    ]
  }`);

  const m1 = makeMessage("00000000-0000-0000-0000-000000000001", "USER", [{ type: "text", text: "第一句" }]);
  const m2 = makeMessage("00000000-0000-0000-0000-000000000002", "ASSISTANT", [{ type: "text", text: "第一答" }]);
  const m3 = makeMessage("00000000-0000-0000-0000-000000000003", "USER", [
    { type: "text", text: "很长的原始需求全文，包含多条背景说明" },
  ]);
  const m4 = makeMessage("00000000-0000-0000-0000-000000000004", "ASSISTANT", [
    { type: "reasoning", reasoning: "先思考排查方向", createdAt: "2027-01-01T00:00:01Z", finishedAt: "2027-01-01T00:00:02Z" },
    makeTool("workspace_list_files", "a.ts\nb.ts", "c1"),
    { type: "text", text: "先列出文件，再搜关键字。" },
    makeTool("workspace_search", "line 1\nline 2\nline 3\nvery long original search output", "c2"),
    { type: "text", text: "已经定位到问题所在。" },
  ]);
  const m5 = makeMessage("00000000-0000-0000-0000-000000000005", "USER", [{ type: "text", text: "当前任务" }]);

  const entries = [m1, m2, m3, m4, m5].map(makeEntry);
  assert.equal(hasContextDisplayChanges(wireDisplay), true);
  assert.equal(getEffectiveContextDisplay(wireDisplay, true), null);

  const rows = buildContextDisplayRows(entries, wireDisplay);
  assert.equal(rows.length, 5);
  assert.equal(rows[0].kind, "collapsed");
  if (rows[0].kind === "collapsed") {
    assert.deepEqual(rows[0].messageIds, [m1.id, m2.id]);
  }
  assert.equal(rows[1].kind, "message");
  if (rows[1].kind === "message") assert.equal(rows[1].entry.message.id, m3.id);
  assert.equal(rows[2].kind, "message");
  if (rows[2].kind === "message") assert.equal(rows[2].entry.message.id, m4.id);
  assert.equal(rows[3].kind, "note");
  if (rows[3].kind === "note") {
    assert.equal(rows[3].note.id, "00000000-0000-0000-0000-000000000009");
    assert.equal(rows[3].note.text, "已确认用方案 B");
  }
  assert.equal(rows[4].kind, "message");
  if (rows[4].kind === "message") assert.equal(rows[4].entry.message.id, m5.id);

  // Verify message 4 part segmentation: [COLLAPSE(reasoning), COLLAPSE(tool)] -> 1 step, then 3 visible parts
  const segments = segmentMessageParts(m4.parts, wireDisplay.parts[m4.id]);
  assert.equal(segments.length, 2);
  assert.equal(segments[0].kind, "collapsed");
  if (segments[0].kind === "collapsed") {
    assert.equal(segments[0].toolCount, 1);
    assert.deepEqual(
      segments[0].items.map((item) => item.index),
      [0, 1],
    );
  }
  assert.equal(segments[1].kind, "visible");
  if (segments[1].kind === "visible") {
    assert.deepEqual(
      segments[1].items.map((item) => [item.index, item.mark?.kind, item.mark?.text]),
      [
        [2, "KEEP", null],
        [3, "TOOL_OUTPUT", "共 3 处"],
        [4, "KEEP", null],
      ],
    );
  }

  // Verify rendered HTML of message 3 (user shortened), message 4 (partial), and note card
  const m3Entry = makeEntry(m3);
  const m3ShortHtml = render(
    createElement(ChatMessage, {
      node: m3Entry.node,
      message: m3,
      contextMarks: wireDisplay.parts[m3.id],
      onToggleOriginalPart: () => {},
    }),
  );
  assert.match(m3ShortHtml, /需求要点/);
  assert.doesNotMatch(m3ShortHtml, /很长的原始需求全文/);
  assert.match(m3ShortHtml, /data-context-shortened="true"/);
  assert.match(m3ShortHtml, /已精简 · 看原文/);

  const m3OrigHtml = render(
    createElement(ChatMessage, {
      node: m3Entry.node,
      message: m3,
      contextMarks: wireDisplay.parts[m3.id],
      originalPartKeys: new Set([contextPartKey(m3.id, 0)]),
      onToggleOriginalPart: () => {},
    }),
  );
  assert.match(m3OrigHtml, /很长的原始需求全文/);
  assert.doesNotMatch(m3OrigHtml, /data-context-shortened="true"/);
  assert.match(m3OrigHtml, /原文 · 看精简后/);

  const m4Entry = makeEntry(m4);
  const m4Html = render(
    createElement(ChatMessage, {
      node: m4Entry.node,
      message: m4,
      contextMarks: wireDisplay.parts[m4.id],
      onToggleCollapsedPartGroup: () => {},
      onToggleOriginalPart: () => {},
    }),
  );
  assert.match(m4Html, /已收起 1 步/);
  assert.match(m4Html, /先列出文件，再搜关键字/);
  assert.match(m4Html, /共 3 处/);
  assert.match(m4Html, /已经定位到问题所在/);
  assert.doesNotMatch(m4Html, /very long original search output/);

  const noteHtml = render(createElement(ContextNoteCard, { note: wireDisplay.notes[0] }));
  assert.match(noteHtml, /助手的整理笔记/);
  assert.match(noteHtml, /已确认用方案 B/);
  assert.match(noteHtml, /data-testid="context-note-copy"/);
});

test("collapsed row merging follows message list order, keeps leading notes first, and puts notes after collapsed runs", () => {
  const m1 = makeMessage("m1", "USER", [{ type: "text", text: "u1" }]);
  const m2 = makeMessage("m2", "ASSISTANT", [{ type: "text", text: "a1" }]);
  const notice = makeMessage("n0", "USER", [{ type: "notice", title: "info", text: "notice" }]);
  const m3 = makeMessage("m3", "USER", [{ type: "text", text: "u2" }]);
  const m4 = makeMessage("m4", "ASSISTANT", [{ type: "text", text: "a2" }]);
  const m5 = makeMessage("m5", "USER", [{ type: "text", text: "u3" }]);

  const display: ContextDisplay = {
    // Deliberately reverse order in collapsed set
    collapsed: ["m3", "m1", "m2"],
    parts: {},
    notes: [
      { id: "note-head", after: null, text: "顶部笔记" },
      { id: "note-a", after: "m2", text: "收起条后笔记 1" },
      { id: "note-b", after: "m2", text: "收起条后笔记 2" },
      { id: "note-c", after: "m4", text: "普通消息后笔记" },
    ],
  };

  const entries = [m1, m2, notice, m3, m4, m5].map(makeEntry);
  const rows = buildContextDisplayRows(entries, display);
  assert.deepEqual(
    rows.map((row) =>
      row.kind === "collapsed"
        ? `collapsed:${row.messageIds.join(",")}`
        : row.kind === "note"
          ? `note:${row.note.id}`
          : `msg:${row.entry.message.id}`,
    ),
    [
      "note:note-head",
      "collapsed:m1,m2,m3",
      "note:note-a",
      "note:note-b",
      "msg:m4",
      "note:note-c",
      "msg:m5",
    ],
  );

  const blocks = groupContextDisplayBlocks(rows, isPinnableMessage);
  assert.deepEqual(
    blocks.map((block) => block.kind),
    ["note", "collapsed", "note", "note", "leading", "note", "turn"],
  );
});

test("part segmentation handles tool-less collapsed parts, out-of-bounds marks, and visible-content copy", () => {
  const parts: UIMessagePart[] = [
    { type: "reasoning", reasoning: "内部推理", createdAt: "2027-01-01T00:00:00Z", finishedAt: "2027-01-01T00:00:01Z" },
    { type: "text", text: "中间废话" },
    { type: "text", text: "很长的原始正文" },
    { type: "text", text: "尾巴" },
  ];
  // Only 3 marks provided for 4 parts: 4th part safely falls back to KEEP
  const marks = [
    { kind: "COLLAPSE", text: null },
    { kind: "COLLAPSE", text: null },
    { kind: "TEXT", text: "精简正文" },
  ] as const;

  const segments = segmentMessageParts(parts, marks);
  assert.equal(segments.length, 2);
  assert.equal(segments[0].kind, "collapsed");
  if (segments[0].kind === "collapsed") {
    assert.equal(segments[0].toolCount, 0);
  }

  // Verify tool-less collapsed parts render "已收起" instead of "已收起 0 步"
  const msg = makeMessage("msg-no-tool", "ASSISTANT", parts);
  const entry = makeEntry(msg);
  const html = render(
    createElement(ChatMessage, {
      node: entry.node,
      message: msg,
      contextMarks: marks,
      onToggleCollapsedPartGroup: () => {},
      onToggleOriginalPart: () => {},
    }),
  );
  assert.match(html, />已收起</);
  assert.doesNotMatch(html, /0 步/);

  // Copy uses currently visible content: collapsed hidden, TEXT shortened
  const copyCollapsed = buildVisiblePartsForCopy(parts, marks, new Set(), new Set(), msg.id);
  assert.deepEqual(
    copyCollapsed.map((p) => (p.type === "text" ? p.text : p.type)),
    ["精简正文", "尾巴"],
  );

  // When collapsed segment expanded and TEXT toggled to original, copy includes full original
  const copyExpandedOrig = buildVisiblePartsForCopy(
    parts,
    marks,
    new Set([contextCollapsedPartKey(msg.id, "collapse-0")]),
    new Set([contextPartKey(msg.id, 2)]),
    msg.id,
  );
  assert.deepEqual(
    copyExpandedOrig.map((p) => (p.type === "text" ? p.text : p.type)),
    ["reasoning", "中间废话", "很长的原始正文", "尾巴"],
  );
});

test("jump reveal planning expands collapsed message rows, collapsed parts, and shortened text/tool parts", () => {
  const m1 = makeMessage("m1", "USER", [{ type: "text", text: "old1" }]);
  const m2 = makeMessage("m2", "ASSISTANT", [{ type: "text", text: "old2" }]);
  const m3 = makeMessage("m3", "ASSISTANT", [
    { type: "reasoning", reasoning: "r" },
    makeTool("workspace_read_file", "full file", "c1"),
    { type: "text", text: "original text" },
    makeTool("workspace_search", "full search", "c2"),
  ]);

  const display: ContextDisplay = {
    collapsed: ["m1", "m2"],
    parts: {
      m3: [
        { kind: "COLLAPSE", text: null },
        { kind: "COLLAPSE", text: null },
        { kind: "TEXT", text: "short" },
        { kind: "TOOL_OUTPUT", text: "short tool" },
      ],
    },
    notes: [],
  };
  const rows = buildContextDisplayRows([m1, m2, m3].map(makeEntry), display);

  const planCollapsed = planContextDisplayReveal(rows, display, "m2");
  assert.equal(planCollapsed.collapsedGroupKey, "m1");
  assert.deepEqual(planCollapsed.collapsedPartKeys, []);
  assert.deepEqual(planCollapsed.originalPartKeys, []);

  const planPartial = planContextDisplayReveal(rows, display, "m3", { parts: m3.parts });
  assert.equal(planPartial.collapsedGroupKey, null);
  assert.deepEqual(planPartial.collapsedPartKeys, ["m3:collapse-0"]);
  assert.deepEqual(planPartial.originalPartKeys, ["m3:2", "m3:3"]);
});

test("scroll anchor resolution keeps bottom, keeps visible message, lands on collapsed bar when viewed message collapses, and restores first message on uncollapse", () => {
  const m1 = makeMessage("m1", "USER", [{ type: "text", text: "1" }]);
  const m2 = makeMessage("m2", "ASSISTANT", [{ type: "text", text: "2" }]);
  const m3 = makeMessage("m3", "USER", [{ type: "text", text: "3" }]);
  const entries = [m1, m2, m3].map(makeEntry);

  const collapsedDisplay: ContextDisplay = {
    collapsed: ["m1", "m2"],
    parts: {},
    notes: [{ id: "n1", after: "m2", text: "note" }],
  };
  const collapsedRows = buildContextDisplayRows(entries, collapsedDisplay);
  const originalRows = buildContextDisplayRows(entries, null);

  // At bottom stays at bottom
  assert.deepEqual(
    resolveContextScrollTarget({ kind: "bottom" }, collapsedRows, new Set()),
    { kind: "bottom", offset: 0 },
  );

  // Viewed message still visible stays at exact offset
  assert.deepEqual(
    resolveContextScrollTarget({ kind: "message", messageId: "m3", offset: 42 }, collapsedRows, new Set()),
    { kind: "message", id: "m3", offset: 42 },
  );

  // Viewed message just collapsed -> lands on its collapsed row (negative offset clamped into view)
  assert.deepEqual(
    resolveContextScrollTarget({ kind: "message", messageId: "m2", offset: -180 }, collapsedRows, new Set()),
    { kind: "collapsed", id: "m1", offset: 8 },
  );

  // Viewed collapsed row uncollapsed -> lands on its first message
  assert.deepEqual(
    resolveContextScrollTarget(
      { kind: "collapsed", groupKey: "m1", messageIds: ["m1", "m2"], offset: 24 },
      originalRows,
      new Set(),
    ),
    { kind: "message", id: "m1", offset: 24 },
  );

  // Viewed note disappears -> falls back to its `after` message
  assert.deepEqual(
    resolveContextScrollTarget(
      { kind: "note", noteId: "n1", after: "m2", offset: 16 },
      originalRows,
      new Set(),
    ),
    { kind: "message", id: "m2", offset: 16 },
  );

  // Empty projected rows (original view with EMPTY_CONTEXT_ROWS) still resolves directly
  assert.deepEqual(
    resolveContextScrollTarget({ kind: "message", messageId: "m3", offset: 33 }, [], new Set()),
    { kind: "message", id: "m3", offset: 33 },
  );
  assert.deepEqual(
    resolveContextScrollTarget(
      { kind: "collapsed", groupKey: "m1", messageIds: ["m1", "m2"], offset: 18 },
      [],
      new Set(),
    ),
    { kind: "message", id: "m1", offset: 18 },
  );
  assert.deepEqual(
    resolveContextScrollTarget(
      { kind: "note", noteId: "n1", after: "m2", offset: 12 },
      [],
      new Set(),
    ),
    { kind: "message", id: "m2", offset: 12 },
  );
});

test("shortened assistant text strips trailing <rk-title> and English plurals render singular/plural", async () => {
  const assistantMsg = makeMessage("m-titled", "ASSISTANT", [{ type: "text", text: "raw original" }]);
  const entry = makeEntry(assistantMsg);
  const html = render(
    createElement(ChatMessage, {
      node: entry.node,
      message: assistantMsg,
      contextMarks: [{ kind: "TEXT", text: "精简回复\n<rk-title>内部标题</rk-title>" }],
      onToggleOriginalPart: () => {},
    }),
  );
  assert.match(html, /精简回复/);
  assert.doesNotMatch(html, /rk-title/);
  assert.doesNotMatch(html, /内部标题/);

  await i18next.changeLanguage("en-US");
  try {
    const oneCollapsed = render(
      createElement(ContextCollapsedMessages, {
        groupKey: "g1",
        messageIds: ["m1"],
        count: 1,
        expanded: false,
        onToggle: () => {},
      }),
    );
    assert.match(oneCollapsed, /Collapsed 1 message</);
    const twoCollapsed = render(
      createElement(ContextCollapsedMessages, {
        groupKey: "g1",
        messageIds: ["m1", "m2"],
        count: 2,
        expanded: false,
        onToggle: () => {},
      }),
    );
    assert.match(twoCollapsed, /Collapsed 2 messages</);
    const oneExpanded = render(
      createElement(ContextCollapsedMessages, {
        groupKey: "g1",
        messageIds: ["m1"],
        count: 1,
        expanded: true,
        onToggle: () => {},
      }),
    );
    assert.match(oneExpanded, /Collapse this message</);
    const oneStep = render(
      createElement(ContextCollapsedParts, {
        toolCount: 1,
        expanded: false,
        onToggle: () => {},
      }),
    );
    assert.match(oneStep, /Collapsed 1 step</);
    const twoSteps = render(
      createElement(ContextCollapsedParts, {
        toolCount: 2,
        expanded: false,
        onToggle: () => {},
      }),
    );
    assert.match(twoSteps, /Collapsed 2 steps</);
  } finally {
    await i18next.changeLanguage("zh-CN");
  }
});

test("reading position falls back to collapsed row with zero offset when saved message is collapsed", () => {
  const collapsedRow: ReadingPositionElement = {
    id: "",
    getAttribute: () => null,
    getBoundingClientRect: () => ({ top: 420, bottom: 464 }),
  };
  let scrollTop = 0;
  const viewport = {
    get scrollTop() {
      return scrollTop;
    },
    set scrollTop(value: number) {
      scrollTop = value;
    },
    scrollHeight: 2000,
    clientHeight: 600,
    contains: (node: unknown) => node === collapsedRow,
    getBoundingClientRect: () => ({ top: 100, bottom: 700 }),
    querySelector: () => null,
    querySelectorAll: () => [],
    addEventListener: () => {},
    removeEventListener: () => {},
  };
  const savedAnchor: ReadingAnchor = {
    anchorId: "message-anchor-m2",
    nodeId: "node-m2",
    offset: -250,
  };
  const state = {
    draftsReady: true,
    jump: null,
    readingPositions: { "chat-1/main": savedAnchor } as Record<string, ReadingAnchor>,
  };
  const frames: Array<() => void> = [];
  const controller = attachReadingPosition({
    id: "chat-1",
    branch: "chat-1/main",
    viewport,
    stickState: { isAtBottom: false, scrollTop: 0, calculatedTargetScrollTop: 0 },
    stopScroll: () => {},
    canFollow: () => true,
    resolveCollapsedAnchor: (saved) => (saved.anchorId === "message-anchor-m2" ? collapsedRow : null),
    store: {
      getState: () => state,
      setState: (updater) => {
        state.readingPositions = updater({ readingPositions: state.readingPositions }).readingPositions;
      },
    },
    previous: { current: null },
    windowTarget: null,
    documentTarget: {
      getElementById: () => null,
      addEventListener: () => {},
      removeEventListener: () => {},
    },
    observeResize: () => () => {},
    scheduleFrame: (cb) => {
      frames.push(cb);
      return frames.length;
    },
    cancelFrame: () => {},
  });
  // Flush first frame (initial restore)
  frames.shift()?.();
  // Collapsed fallback lands with offset 0: 420 - 100 - 0 = 320 (ignores stale -250 offset)
  assert.equal(scrollTop, 320);
  controller.destroy();
});

test("manage_context card and FreehandMemoryCard expose shared toggle and retainedDisplay restore path", () => {
  const manageContextTool: Extract<UIMessagePart, { type: "tool" }> = {
    type: "tool",
    toolName: "manage_context",
    toolCallId: "mc-1",
    input: "{}",
    output: [
      {
        type: "text",
        text: JSON.stringify({
          status: "loaded",
          messages_before: 18,
          messages_after: 6,
          estimated_tokens_before: 18240,
          estimated_tokens_after: 2310,
        }),
      },
    ],
    approvalState: { type: "auto" },
  };

  const followingHtml = render(
    createElement(
      ContextDisplayToggleContext.Provider,
      { value: { hasChanges: true, showOriginal: false, toggleShowOriginal: () => {} } },
      createElement(ToolPart, { tool: manageContextTool }),
    ),
  );
  assert.match(followingHtml, /整理了上下文 18 → 6 条/);
  assert.match(followingHtml, /显示原文/);
  assert.doesNotMatch(followingHtml, /仅影响后续发送/);

  const showingOrigHtml = render(
    createElement(
      ContextDisplayToggleContext.Provider,
      { value: { hasChanges: true, showOriginal: true, toggleShowOriginal: () => {} } },
      createElement(ToolPart, { tool: manageContextTool }),
    ),
  );
  assert.match(showingOrigHtml, /显示整理后/);

  const disabledHtml = render(
    createElement(
      ContextDisplayToggleContext.Provider,
      { value: { hasChanges: false, showOriginal: false, toggleShowOriginal: () => {} } },
      createElement(ToolPart, { tool: manageContextTool }),
    ),
  );
  assert.doesNotMatch(disabledHtml, /context-edit-toggle-original/);
  assert.match(disabledHtml, /仅影响后续发送/);

  // FreehandMemoryCard with only retainedDisplay=true (post-compression retained collapsed view)
  const client = new QueryClient();
  client.setQueryDefaults(["context-preview"], {
    initialData: {
      role: "main",
      cli: false,
      meter: {},
      tools: [],
      sections: [],
      freehand: {
        active: false,
        pending: false,
        canUndo: false,
        retainedDisplay: true,
        omittedTurnCount: 0,
        customBlockCount: 0,
        attachedImageCount: 0,
        messages: [],
      },
    },
  });
  function InlineManager() {
    const dialog = ContextManager({
      conversationId: "chat-1",
      target: { tab: "preview" },
      draft: [],
      busy: false,
      close: () => {},
      contextDisplayToggle: {
        hasChanges: true,
        showOriginal: false,
        toggleShowOriginal: () => {},
      },
    });
    return cloneElement(dialog, {}, dialog.props.children.props.children);
  }
  const managerHtml = render(createElement(InlineManager), client);
  assert.match(managerHtml, /data-testid="freehand-memory"/);
  assert.match(managerHtml, /保留整理显示/);
  assert.match(managerHtml, /data-testid="freehand-toggle-original"[^>]*>显示原文/);
  // Restore button must NOT be aria-disabled when retainedDisplay is true
  assert.doesNotMatch(managerHtml, /aria-disabled="true"[^>]*>恢复原文参与发送/);

  // Active working copy uses following scope in ordinary chat, original scope in Freehand workspace
  const activeClient = new QueryClient();
  activeClient.setQueryDefaults(["context-preview"], {
    initialData: {
      role: "main",
      cli: false,
      meter: {},
      tools: [],
      sections: [],
      freehand: {
        active: true,
        pending: false,
        canUndo: true,
        omittedTurnCount: 3,
        customBlockCount: 1,
        attachedImageCount: 0,
        messages: [],
      },
    },
  });
  function InlineActiveManager(following: boolean) {
    return function Component() {
      const dialog = ContextManager({
        conversationId: "chat-2",
        target: { tab: "preview" },
        draft: [],
        busy: false,
        close: () => {},
        contextDisplayToggle: {
          following,
          hasChanges: following,
          showOriginal: false,
          toggleShowOriginal: () => {},
        },
      });
      return cloneElement(dialog, {}, dialog.props.children.props.children);
    };
  }
  const followingCardHtml = render(createElement(InlineActiveManager(true)), activeClient);
  assert.match(followingCardHtml, /聊天页也按它显示/);
  assert.doesNotMatch(followingCardHtml, /仅用于后续发送/);

  const freehandCardHtml = render(createElement(InlineActiveManager(false)), activeClient);
  assert.match(freehandCardHtml, /仅用于后续发送/);
});

test("new context display and settings locale keys match between zh-CN and en-US", () => {
  assert.deepEqual(
    Object.keys(zhMessage.context_display).sort(),
    Object.keys(enMessage.context_display).sort(),
  );
  assert.equal(typeof zhMessage.tool_part.context_edit_tokens_following, "string");
  assert.equal(typeof enMessage.tool_part.context_edit_tokens_following, "string");
  assert.deepEqual(
    Object.keys(zhPage.context.freehand).sort(),
    Object.keys(enPage.context.freehand).sort(),
  );
  assert.deepEqual(
    Object.keys(zhSettings.assistants.local_tools.follow_context_edits).sort(),
    Object.keys(enSettings.assistants.local_tools.follow_context_edits).sort(),
  );
});

test("shortened text renders display-only regex from contextPartDisplay while copy keeps raw shortened text", () => {
  const assistantMsg = makeMessage("m-regex", "ASSISTANT", [
    { type: "text", text: "original long cat text" },
  ]);
  const entry = makeEntry(assistantMsg);
  const marks = [{ kind: "TEXT" as const, text: "short cat text" }];

  // Rendered message uses contextPartDisplay (regex-transformed) instead of raw mark.text
  const html = render(
    createElement(ChatMessage, {
      node: entry.node,
      message: assistantMsg,
      contextMarks: marks,
      contextPartDisplay: { "0": "short dog text\n<rk-title>Hidden</rk-title>" },
      onToggleOriginalPart: () => {},
    }),
  );
  assert.match(html, /short dog text/);
  assert.doesNotMatch(html, /short cat text/);
  assert.doesNotMatch(html, /rk-title/);

  // Single-message copy uses raw shortened text from marks, not display-only regex output
  const copiedParts = buildVisiblePartsForCopy(
    assistantMsg.parts,
    marks,
    new Set(),
    new Set(),
    assistantMsg.id,
  );
  assert.equal(copiedParts.length, 1);
  assert.equal(copiedParts[0].type, "text");
  assert.equal((copiedParts[0] as Extract<UIMessagePart, { type: "text" }>).text, "short cat text");
});

test("switching greeting version keeps leading block firstNodeId stable so sibling leading messages do not remount", () => {
  const greetingV1 = makeMessage("greet-v1", "ASSISTANT", [{ type: "text", text: "Hello v1" }]);
  const greetingV2 = makeMessage("greet-v2", "ASSISTANT", [{ type: "text", text: "Hello v2" }]);
  const secondLeading = makeMessage("intro-2", "ASSISTANT", [{ type: "text", text: "Second intro" }]);
  const firstUser = makeMessage("u1", "USER", [{ type: "text", text: "Hi" }]);

  const greetingNodeV1 = { id: "node-greeting", messages: [greetingV1, greetingV2], selectIndex: 0 };
  const greetingNodeV2 = { id: "node-greeting", messages: [greetingV1, greetingV2], selectIndex: 1 };
  const secondNode = { id: "node-intro-2", messages: [secondLeading], selectIndex: 0 };
  const userNode = { id: "node-u1", messages: [firstUser], selectIndex: 0 };

  const entriesV1 = [
    { node: greetingNodeV1, message: greetingV1 },
    { node: secondNode, message: secondLeading },
    { node: userNode, message: firstUser },
  ];
  const entriesV2 = [
    { node: greetingNodeV2, message: greetingV2 },
    { node: secondNode, message: secondLeading },
    { node: userNode, message: firstUser },
  ];

  const isPinnable = (msg: MessageDto) => msg.role === "USER";
  const blocksV1 = groupContextDisplayBlocks(buildContextDisplayRows(entriesV1, null), isPinnable);
  const blocksV2 = groupContextDisplayBlocks(buildContextDisplayRows(entriesV2, null), isPinnable);

  assert.equal(blocksV1[0].kind, "leading");
  assert.equal(blocksV2[0].kind, "leading");
  if (blocksV1[0].kind === "leading" && blocksV2[0].kind === "leading") {
    assert.equal(blocksV1[0].firstNodeId, "node-greeting");
    assert.equal(blocksV2[0].firstNodeId, "node-greeting");
    assert.equal(blocksV1[0].firstNodeId, blocksV2[0].firstNodeId);
    assert.equal(blocksV1[0].items.length, 2);
    assert.equal(blocksV2[0].items.length, 2);
  }
});
