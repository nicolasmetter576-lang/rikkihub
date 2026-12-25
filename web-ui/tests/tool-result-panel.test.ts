import assert from "node:assert/strict";
import test from "node:test";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";
import message from "../app/locales/zh-CN/message.json";
import page from "../app/locales/zh-CN/page.json";
import { ToolResultPanel } from "../app/components/message/parts/tool-result-panel";
import api from "../app/services/api";
import { mountHooks } from "./helpers/hook-harness";

await i18next.use(initReactI18next).init({ lng: "zh-CN", resources: { "zh-CN": { message, page } } });
const words = message.tool_result;

/** Three 10-byte pages per stream. "hit" sits on page two, and again on page three. */
const STREAM = "aaaaaaaaaabbhitbbbbbcccccchitc";

function open(t: test.TestContext) {
  const sent: Record<string, unknown>[] = [];
  const outage = { on: false };
  const real = globalThis.document;
  globalThis.document = new EventTarget() as Document;
  t.after(() => { globalThis.document = real; });
  t.mock.method(api, "post", async (_: string, body: any) => {
    sent.push(body);
    if (outage.on) throw new Error("offline");
    if (body.action === "inspect") return { status: "full", available: true, streams: ["stdout", "stderr"] };
    const match = body.action === "find" ? STREAM.indexOf(body.needle, body.offset) : null;
    if (match === -1) return { status: "full", available: true, reason: "not_found" };
    const start = match == null ? body.offset ?? 0 : match - match % 10;
    const endExclusive = start + 10;
    return {
      status: "full", available: true, start, endExclusive, total: 30, match,
      nextOffset: endExclusive < 30 ? endExclusive : null, text: STREAM.slice(start, endExclusive),
    };
  });
  const panel = mountHooks(() => ToolResultPanel({
    conversationId: "c", messageId: "m", partIndex: 0, toolCallId: "call", receiptId: "r",
    expectedWorkspace: { workspaceId: "w" } as never, kind: "command", verified: true,
  }));
  const press = async (label: string) => {
    assert.ok(!panel.button(label).disabled, label + " is disabled");
    panel.button(label).onClick();
    await panel.settle();
  };
  return {
    ...panel, sent, outage, press,
    range: () => panel.text().match(/(\d+–\d+) \/ 30 B/)?.[1],
    error: () => panel.find(({ props }) => props.role === "alert")?.props.children,
    async search(needle: string) {
      panel.find(({ props }) => props["aria-label"] === words.find)!.props.onChange({ target: { value: needle } });
      panel.find(({ type }) => type === "form")!.props.onSubmit({ preventDefault() {} });
      await panel.settle();
    },
  };
}

for (const turns of [0, 1, 2]) {
  test(`a search with no match on page ${turns + 1} keeps that page and its way back`, async t => {
    const panel = open(t);
    await panel.settle();
    for (let i = 0; i < turns; i++) await panel.press(words.next);
    const here = panel.range();
    assert.equal(here, `${turns * 10}–${turns * 10 + 10}`);
    await panel.search("absent");
    assert.equal(panel.error(), words.not_found);
    assert.equal(panel.range(), here);
    for (let i = turns - 1; i >= 0; i--) {
      await panel.press(words.previous);
      assert.equal(panel.range(), `${i * 10}–${i * 10 + 10}`);
    }
    assert.ok(panel.button(words.first).disabled);
  });
}

test("a match starts a new path, and running out of matches afterwards keeps the last one", async t => {
  const panel = open(t);
  await panel.settle();
  await panel.press(words.next);
  await panel.press(words.next);
  await panel.search("hit");
  assert.equal(panel.range(), "10–20");
  assert.ok(panel.button(words.first), "the old third-page path must not survive a jump");
  await panel.search("hit");
  assert.equal(panel.range(), "20–30");
  await panel.search("hit");
  assert.equal(panel.error(), words.not_found);
  assert.equal(panel.range(), "20–30");
  await panel.press(words.first);
  assert.equal(panel.range(), "0–10");
});

test("switching streams starts over even after a search with no match", async t => {
  const panel = open(t);
  await panel.settle();
  await panel.press(words.next);
  await panel.press(words.next);
  await panel.search("absent");
  await panel.press(words.stderr);
  assert.equal(panel.range(), "0–10");
  assert.equal(panel.error(), undefined);
  assert.ok(panel.button(words.first).disabled);
});

test("retrying a search that lost its connection still returns to the page it left", async t => {
  const panel = open(t);
  await panel.settle();
  await panel.press(words.next);
  await panel.press(words.next);
  panel.outage.on = true;
  await panel.search("absent");
  assert.equal(panel.range(), undefined);
  panel.outage.on = false;
  await panel.press(words.retry);
  assert.equal(panel.error(), words.not_found);
  assert.equal(panel.range(), "20–30");
  await panel.press(words.previous);
  assert.equal(panel.range(), "10–20");
});

test("a match found on retry still starts a new path", async t => {
  const panel = open(t);
  await panel.settle();
  await panel.press(words.next);
  await panel.press(words.next);
  panel.outage.on = true;
  await panel.search("hit");
  panel.outage.on = false;
  await panel.press(words.retry);
  assert.equal(panel.range(), "10–20");
  assert.ok(panel.button(words.first));
});
