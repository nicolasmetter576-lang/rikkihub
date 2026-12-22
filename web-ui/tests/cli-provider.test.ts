import assert from "node:assert/strict";
import { register } from "node:module";
import test from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import i18n from "../app/i18n";
import zh from "../app/locales/zh-CN/cli.json";
import en from "../app/locales/en-US/cli.json";
import { chatChoice, choiceDetails, cliIssue, cliNeedsCatalog, modelSections } from "../app/lib/cli-models";
import { recoveryActions, recoveryBody, sendRecovery } from "../app/lib/cli-recovery";
import { RefineStatus, skipRefine } from "../app/components/cli-feedback";
import { CliCatalog, Efforts, saveModelSlot } from "../app/components/input/cli-catalog";
import api from "../app/services/api";
import { buildTranslatorRequest, newTask, streamTranslate, type LongProgress } from "../app/overlay/lib/translator";
import { streamTuiqiao, type TuiqiaoRequest } from "../app/overlay/lib/tuiqiao";
import { TuiqiaoCache } from "../app/overlay/lib/tuiqiao-cache";
import { ZaizaoCache, zaizaoUsable } from "../app/overlay/lib/zaizao-cache";
import type { ZaizaoRequest } from "../app/overlay/lib/zaizao";
import type { CliProvider, ProviderModel, Settings } from "../app/overlay/types/settings";

register("./helpers/preset-overlay-loader.mjs", import.meta.url);
const { LongProgressView } = await import("../app/overlay/components/workspace/long-progress");
await i18n.changeLanguage("zh-CN");

const model: ProviderModel = { id: "local", modelId: "neon", displayName: "Neon", type: "CHAT" };
const provider: CliProvider = {
  type: "antigravity_cli", id: "phone", hostId: "shared", enabled: true, name: "Antigravity CLI",
  models: [model], needsBinding: false, catalog: {
    neon: { efforts: [{ id: "hi", label: "高" }], vision: "UNKNOWN", toolHandoff: false },
  },
};
const settings = { providers: [provider], chatModelId: "local", chatCliEffort: "hi", assistants: [] } as unknown as Settings;
const progress: LongProgress = {
  taskId: "task", stage: "翻译", current: 7, total: 8, completedText: "段落一\n段落六", failedSegment: 7,
};
const frame = (event: string, data: unknown) => "event: " + event + "\ndata: " + JSON.stringify(data) + "\n\n";

test("CLI empty group survives filtering, wakes only when it can and keeps an inline phone action", () => {
  const empty = { ...provider, models: [], catalog: {}, hostId: null };
  assert.deepEqual(modelSections([empty, { ...empty, type: "google" }], () => true, "").map(s => s.provider.id), ["phone"]);
  assert.equal(cliNeedsCatalog(empty), true);
  assert.equal(cliNeedsCatalog({ ...empty, refreshError: "请登录" }), true);
  const query = new QueryClient();
  query.setQueryData(["providers/antigravity-cli", "status"], { hosts: [], refreshing: false });
  const html = renderToStaticMarkup(createElement(QueryClientProvider, { client: query },
    createElement(CliCatalog, { provider: empty })));
  assert.match(html, /请在手机端完成/);
  assert.match(html, /手机已处理，重新检查/);
  assert.doesNotMatch(html, /alertdialog/);
  query.clear();
});

test("cached native effort IDs drive inline badges and trigger labels without blocking on stale cache", () => {
  assert.equal(choiceDetails(settings, chatChoice(settings), String).label, "Neon · 高");
  assert.equal(choiceDetails(settings, { modelId: model.id, cliEffort: "gone" }, String).label, "Neon");
  assert.equal(cliIssue(provider, model, null, "vision"), null);
  assert.equal(cliIssue(provider, model, null, "tools"), null);
  assert.equal(cliIssue({ ...provider, catalog: { neon: { ...provider.catalog.neon, vision: "UNSUPPORTED" } } }, model, null, "vision"), null);
  assert.equal(cliIssue({ ...provider, hostId: null, needsBinding: true }, model, null, "tools"), "bind");
  const html = renderToStaticMarkup(createElement(Efforts, { provider, nativeId: "neon", value: "hi", onChange() {} }));
  assert.match(html, /默认/);
  assert.match(html, /aria-pressed="true"[^>]*>高/);
  assert.equal(choiceDetails({ ...settings, providers: [{ ...provider, enabled: false }] }, chatChoice(settings), String).label, "Neon · 高");
});

test("a slot update writes model and effort together, including an explicit default for the same model", async t => {
  const calls: unknown[][] = [];
  t.mock.method(api, "put", async (...args: unknown[]) => { calls.push(args); });
  await saveModelSlot("assistant", { modelId: "local", cliEffort: "hi" }, "abc");
  await saveModelSlot("title", { modelId: "local" });
  assert.deepEqual(calls, [
    ["providers/antigravity-cli/slots/assistant?id=abc", { modelId: "local", cliEffort: "hi" }],
    ["providers/antigravity-cli/slots/title", { modelId: "local", cliEffort: null }],
  ]);
  assert.deepEqual(buildTranslatorRequest("x", "en", "local", "local", null),
    { text: "x", language: "en", modelId: "local", cliEffort: null });
  assert.deepEqual(buildTranslatorRequest("x", "en", "local", "local"), { text: "x", language: "en" });
});

test("disconnect reconnects the same POST with its taskId, never duplicates candidate replay", async () => {
  const first = frame("prepared", { mode: "PARAGRAPH", start: 0, end: 1 }) + frame("candidate", { text: "甲" });
  const bodies: unknown[] = [];
  const events: string[] = [];
  const parts: LongProgress[] = [];
  await streamTuiqiao({ fileName: "a.md", source: "原", start: 0, end: 1, taskId: "task" }, e => events.push(e.type), {
    fetchImpl: async (_url, init) => {
      bodies.push(init?.body);
      return new Response(bodies.length === 1 ? first : first + frame("progress", progress) + frame("candidate", { text: "乙" }) + frame("done", {}));
    },
    onProgress: p => parts.push(p),
  });
  assert.equal(bodies.length, 2);
  assert.equal(bodies[0], bodies[1]);
  assert.deepEqual(events, ["prepared", "candidate", "candidate", "done"]);
  assert.deepEqual(parts, [progress]);
});

test("logical failures never reconnect, completed segments remain selectable and have a dedicated copy action", async () => {
  let attempts = 0;
  let saved: LongProgress | undefined;
  await streamTranslate({ text: "长文", language: "en", taskId: "task" }, {
    onEvent: event => assert.equal(event.type, "error"),
  }, {
    fetchImpl: async () => {
      attempts++;
      return new Response(frame("progress", progress) + frame("error", { message: "quota" }));
    },
    onProgress: next => { saved = next; },
  });
  assert.equal(attempts, 1);
  const html = renderToStaticMarkup(createElement(LongProgressView, { progress: saved, retry() {} }));
  assert.match(html, /翻译 7\/8/);
  assert.match(html, /第 7 段失败/);
  assert.ok(html.includes(progress.completedText));
  assert.match(html, /select-text/);
  assert.match(html, /复制已完成部分/);
  assert.match(html, /从这里重试/);
});

test("aborting during reconnect cancels the retry and closes the translation exactly once", async () => {
  let attempts = 0;
  let closed = 0;
  const controller = new AbortController();
  await streamTranslate({ text: "x", language: "en", ...newTask("translate") }, {
    onEvent: () => assert.fail(), onError: () => assert.fail(), onClose: () => { closed++; },
  }, {
    signal: controller.signal,
    fetchImpl: async () => { attempts++; throw new TypeError("offline"); },
    onConnecting: connecting => { if (connecting) controller.abort(); },
  });
  assert.equal(attempts, 1);
  assert.equal(closed, 1);
});

test("a failed local rewrite keeps its partial result out of Apply and resumes from the exact failed task", () => {
  const calls: ZaizaoRequest[] = [];
  const cache = new ZaizaoCache(async (request, emit, options) => {
    calls.push(request);
    options?.onProgress?.({ ...progress, taskId: request.taskId! });
    emit({ type: "update", reasoning: "", plan: "", result: "partial" });
    emit({ type: "error", code: "MODEL_ERROR", message: "quota" });
  });
  const entry = cache.create("file", { source: "x", start: 0, end: 1, fileName: "a.md", type: "MODIFY", includeAfter: false });
  entry.cli = true;
  entry.choice = { modelId: "local", cliEffort: "hi" };
  entry.send("rewrite");
  assert.equal(zaizaoUsable(entry.state.drafts[0]), false);
  assert.equal(entry.state.drafts[0].progress?.completedText, progress.completedText);
  entry.retry(0);
  assert.ok(calls[0].taskId);
  assert.equal(calls[1].resumeFromTaskId, calls[0].taskId);
  assert.equal(calls[1].cliEffort, "hi");
  assert.notEqual(calls[1].taskId, calls[0].taskId);
});

test("an oversized mixed role retries only its slot, preserving other completed candidates", () => {
  const requests: TuiqiaoRequest[] = [];
  const cache = new TuiqiaoCache(async (body, emit) => {
    requests.push(body);
    if (!body.slot) {
      emit({ type: "prepared", mode: "PARAGRAPH", format: "PLAIN", start: 0, end: 4000, original: body.source,
        slots: [{ kind: "role", slot: "r" }, { kind: "default", slot: "default" }] });
      emit({ type: "candidate", slot: "default", text: "keep", tone: "", why: "" });
      emit({ type: "slot_error", slot: "r", code: "SELECTION_TOO_LONG", message: "" });
    } else emit({ type: "candidate", slot: body.slot, text: "role", tone: "", why: "" });
    emit({ type: "done" });
  });
  const request = { fileName: "a", source: "x".repeat(4000), start: 0, end: 4000 };
  const entry = cache.start("file", request);
  cache.retrySlot(entry, { ...request, slotModelId: "local", slotCliEffort: "hi" }, "r");
  assert.equal(requests[1].slot, "r");
  assert.deepEqual(entry.state.items.map(i => i.candidate.text), ["keep", "role"]);
});

test("CLI recovery never drops required tools, leaks pure mode to a native session or persists a recent-only choice", () => {
  const failure = { id: "1", code: "CLI_TOOLS_UNAVAILABLE", message: "" } as const;
  assert.deepEqual(recoveryActions(failure), ["switch"]);
  assert.deepEqual(recoveryActions({ ...failure, canSendWithoutTools: true }), ["pure", "switch"]);
  assert.deepEqual(recoveryBody("m", "pure", false), { messageId: "m", pureTextWithoutTools: true });
  assert.deepEqual(sendRecovery(true, true, undefined, "", false), { pureTextWithoutTools: true });
  assert.equal(sendRecovery(true, true, undefined, "builtin:agy", false), undefined);
  assert.equal(sendRecovery(true, true, "preview", "", false), undefined);
  assert.deepEqual(recoveryActions({ ...failure, code: "CLI_INPUT_TOO_LARGE" }), ["summarize", "recent", "switch"]);
  assert.deepEqual(recoveryBody("m", "recent", false), { messageId: "m", recentOnly: true });
  assert.deepEqual(recoveryBody("m", "retry", false), { messageId: "m" });
});

test("OCR uses effort, not cliEffort, and handoff retry never silently sends text only", () => {
  assert.deepEqual(recoveryBody("m", "vision", false, { modelId: "ocr", cliEffort: "hi" }),
    { messageId: "m", ocrRecovery: { modelId: "ocr", effort: "hi" } });
  assert.deepEqual(recoveryBody("m", "text", false), { messageId: "m", ocrRecovery: "text_only" });
  assert.deepEqual(recoveryBody("m", "offline", false), { messageId: "m", ocrRecovery: "offline" });
  assert.deepEqual(recoveryActions({ id: "a", code: "CLI_HANDOFF_FAILED", message: "" }), ["retry"]);
});

test("a late disconnect cannot restart the 15 second grace window", async t => {
  let attempts = 0;
  let now = 1000;
  t.mock.method(Date, "now", () => now);
  const failures: string[] = [];
  await streamTranslate({ text: "x", language: "en", ...newTask("translate") }, {
    onEvent: () => assert.fail(), onError: error => failures.push(error.message),
  }, { fetchImpl: async () => {
    attempts++;
    if (attempts === 2) now += 15_001;
    throw new TypeError("offline");
  } });
  assert.equal(attempts, 2);
  assert.deepEqual(failures, ["offline"]);
});

test("refinement progress can skip remaining batches without calling generation stop", async t => {
  const client = new QueryClient();
  const html = renderToStaticMarkup(createElement(QueryClientProvider, { client },
    createElement(RefineStatus, { id: "chat", progress: {
      messageId: "reply", batch: 1, batches: 3, sentences: 12, total: 25, hasTools: true,
    } })));
  assert.match(html, /1\/3.*12\/25/);
  assert.match(html, /跳过精修/);
  const calls: string[] = [];
  t.mock.method(api, "post", async (path: string) => { calls.push(path); });
  await skipRefine("chat");
  assert.deepEqual(calls, ["conversations/chat/cli/skip-qubagu-refine"]);
  client.clear();
});

test("CLI translations have matching keys and interpolation parameters", () => {
  assert.deepEqual(Object.keys(zh).sort(), Object.keys(en).sort());
  for (const key of Object.keys(zh) as Array<keyof typeof zh>) {
    assert.deepEqual(zh[key].match(/{{\w+}}/g)?.sort(), en[key].match(/{{\w+}}/g)?.sort(), key);
  }
});
