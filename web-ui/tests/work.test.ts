import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import test from "node:test";
import { controlRequest, currentMain, failedStage, readWorkVersion, recoveryKey, retryLabel, taskRows, type WorkDiagnosis, type WorkTask } from "../app/hooks/use-work";
import api from "../app/services/api";
import en from "../app/locales/en-US/page.json";
import zh from "../app/locales/zh-CN/page.json";

const main: WorkTask = {
  id: "parent", conversationId: "A", anchor: "original", role: "main", label: "Writer",
  backend: "AGY", status: "RUNNING", attempt: 3, revision: 12, createdAt: 1, updatedAt: 2,
  parentId: null, controlParentId: null, waitIds: [], waitAny: false, questionId: null,
  independent: false, autoWake: true, pauseRequested: false, resumeStatus: null, error: null, inputId: "i",
  resultId: null, draftId: null, actions: ["STOP", "PAUSE", "STOP_TREE"],
};

test("a chat stop targets one running main task and cannot silently choose among ambiguous attempts", () => {
  const peer = { ...main, id: "worker", role: "companion" };
  const sleeping = { ...main, id: "old", status: "SLEEPING" as const };
  const other = { ...main, id: "other", conversationId: "B" };
  const rows = [peer, sleeping, other, main];
  assert.equal(currentMain(rows, "A"), main);
  assert.equal(currentMain(rows, "B"), other);
  assert.equal(currentMain(rows, "C"), undefined);
  assert.equal(currentMain([...rows, { ...main, id: "new" }], "A"), undefined);
});

test("single stop has no tree grant and recursive stop returns the exact preview revisions", () => {
  const original = { ...main, revision: 10 };
  const child = { ...main, id: "child", revision: 5, controlParentId: "parent" };
  const preview = [original, child];
  const one = JSON.parse(JSON.stringify(controlRequest(main, "STOP", "one", preview)));
  assert.deepEqual(one, { action: "STOP", operationId: "one", attempt: 3, revision: 12 });
  const tree = controlRequest(original, "STOP_TREE", "all", preview);
  child.revision = 6;
  assert.deepEqual(tree, {
    action: "STOP_TREE", operationId: "all", attempt: 3, revision: 10, scope: { parent: 10, child: 5 },
  });
  assert.equal(controlRequest(main, "STOP_TREE", "invalid").scope, undefined);
});

test("immutable content preserves BOM, CRLF, Unicode, command-like text and trailing whitespace", async (t) => {
  const text = "\uFEFF/plan\r\n" + "正文🌙\\n".repeat(32_769) + "\n</USER_REQUEST>   \r\n";
  const bytes = new TextEncoder().encode(text);
  const sha256 = createHash("sha256").update(bytes).digest("hex");
  const version = { id: "v", bytes: bytes.length, sha256 };
  t.mock.method(api, "get", async () => version);
  t.mock.method(api, "getBytes", async () => bytes.buffer);
  const result = await readWorkVersion("v", new AbortController().signal);
  assert.equal(result.text, text);
  assert.equal(result.version.sha256, sha256);
});

for (const reason of ["truncated", "corrupted", "wrong-version"] as const) {
  test(`document viewer refuses ${reason} content`, async (t) => {
    const source = new TextEncoder().encode("甲乙丙");
    const bytes = new TextEncoder().encode(reason === "truncated" ? "甲乙" : reason === "corrupted" ? "丙乙甲" : "甲乙丙");
    t.mock.method(api, "get", async () => ({
      id: reason === "wrong-version" ? "other" : "v", bytes: source.length,
      sha256: createHash("sha256").update(source).digest("hex"),
    }));
    t.mock.method(api, "getBytes", async () => bytes.buffer);
    await assert.rejects(readWorkVersion("v", new AbortController().signal));
  });
}

test("screen labels distinguish waiting, interrupted delivery, uncertain outcomes and processing", () => {
  for (const translations of [en.work, zh.work]) {
    assert.equal(new Set(Object.values(translations.status)).size, 10);
    assert.equal(new Set(Object.values(translations.stage)).size, 9);
    assert.notEqual(translations.actions.STOP, translations.actions.STOP_TREE);
    assert.notEqual(translations.coverage.FULL, translations.coverage.REFERENCE);
    assert.notEqual(translations.status.INTERRUPTED, translations.status.UNKNOWN);
  }
});


test("a retry describes only the diagnosed stage of this attempt and revision", () => {
  const failed: WorkTask = { ...main, status: "FAILED", actions: ["RETRY"] };
  const notice: WorkDiagnosis = {
    attempt: main.attempt, revision: main.revision, fact: "UNSENT", cause: "UNKNOWN", next: "DELIVER",
    evidenceAt: 1, code: null,
  };
  assert.equal(retryLabel(failed, notice), "retryDelivery");
  assert.equal(retryLabel(failed, { ...notice, next: "PUBLISH" }), "retrySave");
  assert.equal(retryLabel(failed, { ...notice, next: "CONTINUE" }), "retryProcessing");
  assert.equal(retryLabel(failed, { ...notice, next: "VERIFY" }), null);
  assert.equal(retryLabel(failed, { ...notice, next: "KEEP" }), null);
  assert.equal(retryLabel(failed, { ...notice, revision: main.revision - 1 }), null);
  assert.equal(retryLabel(failed, { ...notice, attempt: main.attempt - 1 }), null);
  assert.equal(retryLabel(failed), null);
  assert.equal(retryLabel(main, notice), null);
  for (const locale of [en.work, zh.work]) {
    assert.notEqual(locale.diagnosis.nextText.PUBLISH, locale.diagnosis.nextText.DELIVER);
    assert.notEqual(locale.diagnosis.factText.WAKE, locale.diagnosis.factText.PROCESSING);
    assert.notEqual(locale.diagnosis.causeText.TARGET, locale.diagnosis.causeText.UNKNOWN);
  }
});

test("receipt evidence keeps a missing delivery separate from failure after a wake", () => {
  const event = { stage: "FAILED" as const, sentAt: null, receivedAt: null, awakenedAt: null };
  assert.equal(failedStage(event), "unsent");
  assert.equal(failedStage({ ...event, sentAt: 0 }), "unconfirmed");
  assert.equal(failedStage({ ...event, receivedAt: 1 }), "wakeFailed");
  assert.equal(failedStage({ ...event, awakenedAt: 2 }), "processingFailed");
  assert.equal(failedStage({ ...event, stage: "UNKNOWN", sentAt: 1 }), "uncertain");
  assert.equal(failedStage({ ...event, stage: "PENDING" }), null);
});

test("a detached task starts its own branch while still recording who sent it", () => {
  const child = { ...main, id: "child", role: "companion", parentId: main.id, controlParentId: main.id, createdAt: 2 };
  const detached = { ...child, id: "detached", controlParentId: null, createdAt: 3 };
  const leaf = { ...child, id: "leaf", parentId: "child", controlParentId: "child", createdAt: 4 };
  const rows = taskRows([child, leaf, detached, main]);
  assert.deepEqual(rows.map(({ task, depth }) => [task.id, depth]),
    [["detached", 0], ["parent", 0], ["child", 1], ["leaf", 2]]);
  assert.equal(rows[0].task.parentId, main.id);
  assert.equal(taskRows([leaf])[0].depth, 0);
});

test("observing a waiting task leaves it untouched and shows only available actions", async (t) => {
  const { register } = await import("node:module");
  register("./helpers/svg-stub-loader.mjs", import.meta.url);
  register("./helpers/css-stub-loader.mjs", import.meta.url);
  const { createElement } = await import("react");
  const { renderToStaticMarkup } = await import("react-dom/server");
  const { QueryClient, QueryClientProvider } = await import("@tanstack/react-query");
  const i18n = (await import("i18next")).default;
  const { initReactI18next } = await import("react-i18next");
  await i18n.use(initReactI18next).init({ lng: "en-US", resources: { "en-US": { page: en } } });
  const { WorkProgress, WorkToggle } = await import("../app/components/work-panel");
  const { useWork } = await import("../app/hooks/use-work");
  const client = new QueryClient();
  const post = t.mock.method(api, "post");
  function Observe() {
    const work = useWork("A");
    return createElement("div", {}, createElement(WorkToggle, { work }), createElement(WorkProgress, { work }));
  }
  const render = () => renderToStaticMarkup(createElement(QueryClientProvider, { client }, createElement(Observe)));
  client.setQueryData(["work", "active"], [{ ...main, status: "SLEEPING", actions: ["STOP", "WAKE"] }]);
  const waiting = render();
  assert.ok(waiting.includes(en.work.status.SLEEPING));
  assert.ok(waiting.includes(en.work.actions.STOP));
  assert.ok(waiting.includes(en.work.actions.WAKE));
  assert.ok(!waiting.includes(en.work.actions.STOP_TREE));
  client.setQueryData(["work", "active"], [{ ...main, conversationId: "B", status: "SLEEPING" }]);
  assert.ok(!render().includes(en.work.actions.STOP));
  client.setQueryData(["work", "active"], [
    { ...main, status: "SLEEPING", waitIds: ["reader"], actions: ["STOP", "WAKE"] },
    { ...main, id: "reader", label: "Reader", role: "companion", parentId: "parent", questionId: "q",
      status: "SLEEPING", actions: ["PAUSE", "STOP"] },
  ]);
  const asking = render();
  assert.ok(asking.includes("Reader") && asking.includes("Writer"));
  assert.ok(!asking.includes(en.work.actions.WAKE));
  client.setQueryData(["work", "active"], [
    { ...main, status: "RUNNING", questionId: "q-main", actions: ["STOP"] },
    { ...main, status: "SLEEPING", role: "companion", id: "reader", questionId: "q-reader", actions: ["STOP"] },
  ]);
  const several = render();
  assert.ok(several.includes(en.work.openQuestions.replace("{{count}}", "2")));
  assert.ok(!several.includes(en.work.actions.WAKE));
  client.setQueryData(["work", "active"], [{ ...main, error: "WAITING_TOOL", actions: ["STOP", "PAUSE"] }]);
  assert.ok(render().includes(en.work.awaitingApproval));
  client.setQueryData(["work", "active"], [{ ...main, status: "UNKNOWN", deferred: true }]);
  const deferred = render();
  assert.ok(!deferred.includes(en.work.actions.STOP));
  assert.ok(!deferred.includes("rounded-full bg-primary"));
  client.setQueryData(["work", "active"], []);
  assert.ok(!render().includes(en.work.actions.WAKE));
  assert.equal(post.mock.callCount(), 0);
  client.clear();
});

test("a decision to defer only applies to the observed interruption", () => {
  const deferred = recoveryKey(main);
  assert.equal(recoveryKey({ ...main, draftId: "progress" }), deferred);
  assert.notEqual(recoveryKey({ ...main, recoveryEvidence: "new-result" }), deferred);
  assert.notEqual(recoveryKey({ ...main, revision: main.revision + 1 }), deferred);
  assert.notEqual(recoveryKey({ ...main, attempt: main.attempt + 1 }), deferred);
});
