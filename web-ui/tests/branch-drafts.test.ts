import assert from "node:assert/strict";
import test from "node:test";
import { useChatInputStore as store } from "../app/stores/app-store";
import { conversationDraftKey } from "../app/stores/slices/chat-input-slice";
import type { ConversationDto } from "../app/types";

const chat = {
  id: "chat", assistantId: "author", generation: 9,
  messages: [{ id: "turn", selectIndex: 0, messages: [{ id: "old" }, { id: "other" }] }],
} as ConversationDto;

test("streaming or a later answer keeps a draft, changing branch or assistant isolates it", () => {
  const original = conversationDraftKey(chat);
  const branch = conversationDraftKey({ ...chat, messages: [{ ...chat.messages[0], selectIndex: 1 }] });
  store.getState().setText(original, "草稿甲");
  store.getState().setText(branch, "草稿乙");
  const received = { ...chat, messages: [...chat.messages, { ...chat.messages[0], id: "next" }] };
  assert.equal(store.getState().drafts[conversationDraftKey(received)].text, "草稿甲");
  assert.equal(store.getState().drafts[branch].text, "草稿乙");
  assert.notEqual(conversationDraftKey({ ...chat, generation: 10 }), original);
  assert.notEqual(conversationDraftKey({ ...chat, assistantId: "other" }), original);
});

test("settling an earlier send leaves new text, attachment and cursor in the correct draft", () => {
  const key = "ongoing";
  const original = { type: "image" as const, url: "first" };
  const extra = { type: "image" as const, url: "second" };
  store.getState().setText(key, "先发");
  store.getState().addParts(key, [original]);
  const sending = store.getState().drafts[key];
  store.getState().setText(key, "先发下一段");
  store.getState().addParts(key, [extra]);
  store.setState({ draftPositions: { [key]: { start: 3, end: 4, offset: 20 } } });
  store.getState().finishDraftSubmission(key, key, sending);
  assert.equal(store.getState().drafts[key].text, "下一段");
  assert.deepEqual(store.getState().drafts[key].parts, [extra]);
  assert.deepEqual(store.getState().draftPositions[key], { start: 1, end: 2, offset: 20 });
});

test("an edit receipt transfers the prior main draft only to its own newly selected answer", () => {
  const before = "before-edit";
  const after = "after-edit";
  const editor = { key: "editing", conversationId: "chat", messageId: "answer", sourceParts: [], textPartIndex: 0 };
  store.getState().setText(before, "不能被抹掉的主稿");
  store.setState({ editors: { [before]: editor }, draftPositions: { [before]: { start: 2, end: 4, offset: 11 } } });
  store.getState().moveDraft(before, after, { ...editor, key: "earlier" });
  assert.equal(store.getState().drafts[after], undefined);
  store.getState().setText(after, "另一处正在写");
  store.getState().moveDraft(before, after, editor);
  assert.equal(store.getState().drafts[after].text, "另一处正在写");
  store.getState().clearDraft(after);
  store.getState().moveDraft(before, after, editor);
  assert.equal(store.getState().drafts[before], undefined);
  assert.equal(store.getState().drafts[after].text, "不能被抹掉的主稿");
  assert.equal(store.getState().draftPositions[after].end, 4);
});
