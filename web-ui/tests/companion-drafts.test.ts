import assert from "node:assert/strict";
import { register } from "node:module";
import test from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";
import page from "../app/locales/zh-CN/page.json";
import input from "../app/locales/zh-CN/input.json";
import type { CompanionDraft } from "../app/components/companion-composer";
import type { CompanionController, CompanionSnapshot } from "../app/hooks/use-companion";

register("./helpers/svg-stub-loader.mjs", import.meta.url);
const { CompanionComposer, emptyDraft, finishCompanionSend, recoverCompanionDraft, restoreCompanionDrafts } =
  await import("../app/components/companion-composer");
await i18next.use(initReactI18next).init({ lng: "zh-CN", resources: { "zh-CN": { page, input } } });

const owner = "chat/2/main/TRINE/researcher";
const recipient = { identity: owner, role: "资料研究员" };
const sent: CompanionDraft = {
  ...emptyDraft, material: true, text: "旧稿", instructions: "保留原句", operationId: "first", recipient,
  selection: [0, 1], instructionsSelection: [2, 4], scrollTop: 40,
  documents: [{ name: "chapter.md", size: 300, block: "chapter.md\n正文" }],
};
const current: CompanionDraft = {
  ...emptyDraft, material: true, text: "新稿", instructions: "查末段", recipient, operationId: "second",
  selection: [1, 2], instructionsSelection: [0, 1], scrollTop: 33,
};

test("waiting for delivery leaves chat and both private material fields writable but prevents a duplicate submit", () => {
  const data = { identity: "route", draftOwner: owner, model: "model", acceptsImages: true } as CompanionSnapshot;
  for (const material of [false, true]) {
    const c = { data, busy: true, role: recipient.role } as CompanionController;
    const html = renderToStaticMarkup(createElement(CompanionComposer, {
      c, data, draft: { ...current, material, sending: { ...sent, material } }, update() {}, onSent() {},
    }));
    const inputs = html.match(/<textarea[^>]*>/g) ?? [];
    assert.equal(inputs.length, material ? 2 : 1);
    assert.ok(inputs.every(field => !field.includes("disabled")));
    assert.match(html, /<button(?=[^>]*type="submit")(?=[^>]*disabled)[^>]*>/);
  }
});

test("an old success or cancellation cannot clear new text, instructions or their selections", () => {
  const pending = { ...current, sending: sent };
  assert.deepEqual(finishCompanionSend(pending, sent), current);
  const failed = finishCompanionSend(pending, sent, sent);
  assert.deepEqual(failed, { ...current, saved: [sent] });
  assert.deepEqual(recoverCompanionDraft(failed, 0), { ...sent, saved: [current] });
  const retry = { ...current, sending: { ...sent } };
  assert.equal(finishCompanionSend(retry, sent), retry);
  const rejected = { ...emptyDraft, material: true, rejected: [{ name: "bad", reason: "missing" }] };
  assert.deepEqual(finishCompanionSend(pending, sent, rejected), { ...current, saved: [rejected] });
  const restored = finishCompanionSend({ ...emptyDraft, material: true, sending: sent }, sent, sent);
  assert.equal(restored.operationId, "first");
  assert.deepEqual(restored.documents, sent.documents);
});

test("reload separates the prior submission, old material key, current editor, chat and same-named partner", () => {
  const other = owner.replace("TRINE", "FUSION");
  const second = { ...current, recipient: { ...recipient, identity: other } };
  const chat = { ...emptyDraft, text: "直聊", recipient };
  const legacy = { ...sent, operationId: "legacy" };
  const inFlight = { ...current, sending: sent };
  const restored = restoreCompanionDrafts({
    chat: legacy, [owner]: chat, [owner + "/material"]: inFlight, [other]: second,
  }, {});
  assert.equal(restored[owner].text, "直聊");
  assert.equal(restored[other + "/material"].text, "新稿");
  const material = restored[owner + "/material"];
  assert.equal(material.sending, undefined);
  assert.equal(material.operationId, "second");
  assert.deepEqual(material.saved?.map(batch => batch.operationId), ["first", "legacy"]);
  assert.equal(finishCompanionSend(material, sent), material);
  assert.equal(recoverCompanionDraft(material, 0).documents[0]?.block, sent.documents[0].block);
  const racing = restoreCompanionDrafts({ [owner]: legacy }, { [owner + "/material"]: current });
  assert.equal(racing[owner + "/material"].saved?.[0].operationId, "legacy");
});
