import test from "node:test";
import assert from "node:assert/strict";
import { register } from "node:module";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";
import type { UIMessagePart } from "../app/types/parts";
import {
  extractStreamingThinkingTitle,
  isCompactSummarySegment,
  normalizeReasoningSegment,
} from "../app/lib/utils";
import { convertMessageToMarkdown } from "../app/lib/export-markdown";
import en from "../app/locales/en-US/message.json";
import zh from "../app/locales/zh-CN/message.json";

register("./helpers/svg-stub-loader.mjs", import.meta.url);
const { MessageParts, groupMessageParts } = await import("../app/components/message/message-part");

await i18next.use(initReactI18next).init({
  lng: "zh-CN",
  resources: { "en-US": { message: en }, "zh-CN": { message: zh } },
  interpolation: { escapeValue: false },
});

test("consecutive Codex reasoning parts merge into one compact bullet step and eliminate outer nesting", () => {
  const parts: UIMessagePart[] = [
    {
      type: "reasoning",
      reasoning: "Exploring a time-themed premise",
      createdAt: "2026-12-15T05:00:00.000Z",
      finishedAt: "2026-12-15T05:00:01.300Z",
    },
    {
      type: "reasoning",
      reasoning: "我构思守候人设定",
      createdAt: "2026-12-15T05:00:01.350Z",
      finishedAt: "2026-12-15T05:00:01.350Z",
    },
    {
      type: "reasoning",
      reasoning: "",
      createdAt: "2026-12-15T05:00:01.400Z",
      finishedAt: "2026-12-15T05:00:01.400Z",
    },
    {
      type: "reasoning",
      reasoning: "Refining the whale story",
      createdAt: "2026-12-15T05:00:01.450Z",
      finishedAt: "2026-12-15T05:00:03.400Z",
    },
    { type: "text", text: "最终正文" },
  ];

  const grouped = groupMessageParts(parts);
  assert.equal(grouped.length, 2);
  assert.equal(grouped[0].type, "thinking");
  if (grouped[0].type !== "thinking") throw new Error("expected thinking block");
  assert.equal(grouped[0].steps.length, 1);

  const step = grouped[0].steps[0];
  assert.equal(step.type, "reasoning");
  if (step.type !== "reasoning") throw new Error("expected reasoning step");
  assert.deepEqual(step.segments, [
    "Exploring a time-themed premise",
    "我构思守候人设定",
    "Refining the whale story",
  ]);
  assert.equal(step.isCompactSummaryList, true);
  assert.equal(step.partIndex, 0);
  assert.equal(step.reasoning.createdAt, "2026-12-15T05:00:00.000Z");
  assert.equal(step.reasoning.finishedAt, "2026-12-15T05:00:03.400Z");

  const html = renderToStaticMarkup(createElement(MessageParts, { parts }));
  assert.ok(html.includes("思考了 3.4 秒"));
  assert.ok(!html.includes("0.0 秒"));
  assert.ok(!html.includes("展开"));

  // While streaming (last part still open), adaptive collapse is disabled and the compact bullet list renders.
  const streamingParts: UIMessagePart[] = [
    ...parts.slice(0, 3),
    {
      type: "reasoning",
      reasoning: "Refining the whale story",
      createdAt: "2026-12-15T05:00:01.450Z",
      finishedAt: null,
    },
  ];
  const streamingHtml = renderToStaticMarkup(
    createElement(MessageParts, { parts: streamingParts, loading: true }),
  );
  const streamingText = streamingHtml.replace(/<[^>]+>/g, "");
  assert.ok(streamingHtml.includes('data-reasoning-list="compact"'));
  assert.ok(streamingText.includes("Exploring a time-themed premise"));
  assert.ok(streamingText.includes("我构思守候人设定"));
  assert.ok(streamingText.includes("Refining the whale story"));
});

test("all-empty encrypted reasoning renders a non-expandable single-line hint in both locales", async () => {
  const parts: UIMessagePart[] = [
    {
      type: "reasoning",
      reasoning: "",
      createdAt: "2026-12-15T05:00:00.000Z",
      finishedAt: "2026-12-15T05:00:00.000Z",
    },
    {
      type: "reasoning",
      reasoning: "<!-- -->",
      createdAt: "2026-12-15T05:00:00.000Z",
      finishedAt: "2026-12-15T05:00:02.100Z",
    },
    { type: "text", text: "answer" },
  ];

  for (const [lng, expectedHint] of [
    ["zh-CN", "深度思考（无可见摘要）"],
    ["en-US", "Deep thinking (no visible summary)"],
  ] as const) {
    await i18next.changeLanguage(lng);
    const html = renderToStaticMarkup(createElement(MessageParts, { parts }));
    assert.ok(html.includes(expectedHint), `expected ${expectedHint} for ${lng}`);
    assert.ok(html.includes("2.1s"), `expected envelope duration for ${lng}`);
    assert.doesNotMatch(html, /<button\b/, "empty-only reasoning step must not be expandable");
  }
});

test("placeholder scrubbing, compact detection, live title fallback, and markdown export", () => {
  assert.equal(normalizeReasoningSegment("<!-- -->"), null);
  assert.equal(normalizeReasoningSegment("**Header**\n\n<!-- -->"), "**Header**");
  assert.equal(normalizeReasoningSegment("**Plan**\n\nUse `<!-- -->` in JSX."), "**Plan**\n\nUse `<!-- -->` in JSX.");
  assert.equal(isCompactSummarySegment("Exploring a time-themed premise"), true);
  assert.equal(isCompactSummarySegment("- already bullet"), false);
  assert.equal(isCompactSummarySegment("line 1\nline 2"), false);
  assert.equal(
    extractStreamingThinkingTitle(["Exploring a time-themed premise", "构思鲸鱼故事结尾"], "Exploring a time-themed premise\n\n构思鲸鱼故事结尾"),
    "构思鲸鱼故事结尾",
  );

  const md = convertMessageToMarkdown(
    {
      id: "m1",
      role: "ASSISTANT",
      createdAt: "2026-12-15T05:00:00.000Z",
      parts: [
        { type: "reasoning", reasoning: "<!-- -->" },
        { type: "reasoning", reasoning: "Exploring a premise" },
        { type: "text", text: "Hello" },
      ],
    },
    true,
  );
  assert.ok(md.includes("> Exploring a premise"));
  assert.ok(!md.includes("<!-- -->"));
});

test("approval positions survive merged reasoning, repeated provider IDs and questions with empty IDs", () => {
  const parts: UIMessagePart[] = [
    { type: "reasoning", reasoning: "reading", createdAt: "2026-12-15T05:00:00Z" },
    { type: "reasoning", reasoning: "checking", createdAt: "2026-12-15T05:00:01Z" },
  ];
  for (const id of ["same", ""]) {
    for (const label of ["first", "second"]) {
      parts.push({
        type: "tool", toolCallId: id, toolName: id ? "offline_action" : "ask_user",
        input: JSON.stringify({ questions: [{ id: "item", question: label }] }),
        output: [], approvalState: { type: "pending" },
      });
    }
  }
  const [group] = groupMessageParts(parts);
  assert.equal(group.type, "thinking");
  if (group.type !== "thinking") throw new Error("missing tool group");
  assert.deepEqual(group.steps.filter(step => step.type === "tool").map(step =>
    [step.tool.toolCallId, step.partIndex, JSON.parse(step.tool.input).questions[0].question]), [
    ["same", 2, "first"], ["same", 3, "second"], ["", 4, "first"], ["", 5, "second"],
  ]);
});
