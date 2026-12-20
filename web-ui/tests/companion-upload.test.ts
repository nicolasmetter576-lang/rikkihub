import assert from "node:assert/strict";
import { createHash, randomUUID } from "node:crypto";
import test from "node:test";
import { companionHistoryRows, stageCompanionUpload, type CompanionSnapshot } from "../app/hooks/use-companion";
import api from "../app/services/api";

test("a paged private original keeps the tail's images and preserves intervening replies and separate requests", () => {
  const first = { seq: 3, id: "first", createdAt: 1, kind: "USER", turnSeq: 2, status: null,
    source: "DIRECT_ROUTE", images: 0, text: "开头", tasks: [] } satisfies CompanionSnapshot["messages"][number];
  const reply = { ...first, seq: 4, id: "reply", kind: "STEWARD" as const, text: "收到" };
  const end = { ...first, seq: 5, id: "end", text: "🎯末段", images: 9, continued: true, hasFullText: true };
  const next = { ...first, seq: 6, id: "next", text: "另一份材料" };
  const later = { ...end, seq: 7, id: "later", turnSeq: 7 };
  const different = { ...end, seq: 8, id: "different", source: "STEWARD_VIEW", turnSeq: 7 };
  const rows = [first, reply, end, next, later, different];
  assert.deepEqual(companionHistoryRows([end]), [end]);
  assert.deepEqual(companionHistoryRows(rows), [{ ...end, text: first.text }, reply, next, later, different]);
  assert.deepEqual(rows.map(row => row.seq), [3, 4, 5, 6, 7, 8]);
});

test("resume a private draft with a split emoji, a repeated block and a picture after interruption", async t => {
  const width = 256 * 1024;
  const source = "a".repeat(width - 1) + "🎯末稿";
  const file = new Blob([source]);
  const image = new Blob([new Uint8Array(width * 2).fill(85), "end"]);
  const inputs = [file, image];
  const received = new Map<string, { id: string; bytes: number; sha256: string }>();
  const blocks = new Map<string, Buffer>();
  const request = randomUUID();
  let calls = 0;
  const transfer = () => ({ recipient: "reader", done: 0, total: file.size + image.size, controller: new AbortController() });
  t.mock.method(api, "get", async () => ({ received: false, blocks: [...received.values()] }));
  t.mock.method(api, "putBinary", async (url: string, chunk: Blob) => {
    const id = url.split("/").at(-1)!;
    assert.ok(url.includes(request));
    assert.ok(!received.has(id));
    const bytes = Buffer.from(await chunk.arrayBuffer());
    const result = { id, bytes: bytes.length, sha256: createHash("sha256").update(bytes).digest("hex") };
    blocks.set(id, bytes);
    received.set(id, result);
    calls++;
    return result;
  });
  const initial = transfer();
  await assert.rejects(stageCompanionUpload("companion", request, inputs, initial, last => {
    if (last.done >= width) initial.controller.abort();
  }), { name: "AbortError" });
  assert.equal(calls, 1);
  let done = 0;
  const resumed = await stageCompanionUpload("companion", request, inputs, transfer(), next => { done = next.done; });
  assert.ok(resumed);
  assert.equal(calls, 4);
  assert.equal(done, file.size + image.size);
  assert.equal(Buffer.concat(resumed.text.map(b => blocks.get(b.id)!)).toString(), source);
  assert.deepEqual(Buffer.concat(resumed.images[0].map(b => blocks.get(b.id)!)), Buffer.from(await image.arrayBuffer()));
});

test("a missing reply after claim needs no second upload", async t => {
  t.mock.method(api, "get", async () => ({ received: true, blocks: [] }));
  const put = t.mock.method(api, "putBinary");
  const result = await stageCompanionUpload("companion", randomUUID(), [new Blob(["已收件"])], {
    recipient: "reader", done: 0, total: 9, controller: new AbortController(),
  }, () => assert.fail("already received"));
  assert.equal(result, null);
  assert.equal(put.mock.callCount(), 0);
});
