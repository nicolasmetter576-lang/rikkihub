import assert from "node:assert/strict";
import test from "node:test";
import { createHash } from "node:crypto";
import { attemptRecords, readWorkContext, readWorkEntry, readWorkLog } from "../app/lib/work-records";
import api from "../app/services/api";
import type { WorkDetail } from "../app/hooks/use-work";
import en from "../app/locales/en-US/page.json";
import zh from "../app/locales/zh-CN/page.json";

const cid = "f283fec5-cca7-47cc-877e-a472d70a03a9";
const run = "fb6d7199-3dcb-4031-b58d-badeeb6a3806";
const task = { conversationId: cid, role: "main" };
const signal = new AbortController().signal;
const link: WorkDetail["operations"][number] = {
  name: "CONTEXT", scope: run, attempt: 2, stage: "PROCESSED", createdAt: 50, updatedAt: 60, error: null,
};

test("task records only expose settled UUID references once per type and execution segment", () => {
  const plain = { ...link, name: "workspace_write_file" };
  const log = { ...link, name: "SUBAGENT_LOG" };
  const { operations, records } = attemptRecords([
    plain, link, log, { ...link }, { ...log, scope: "../bad" }, { ...log, scope: cid, stage: "SENT" },
    { ...log, scope: cid, attempt: 1 }, { ...link, scope: cid, stage: "FAILED" },
  ], 2);
  assert.deepEqual(operations, [plain]);
  assert.deepEqual(records.map(({ name, scope }) => [name, scope]), [["CONTEXT", run], ["SUBAGENT_LOG", run]]);
  for (const locale of [en.work, zh.work]) {
    assert.ok(locale.recordUnavailable && locale.contextTools && locale.workerLog);
    assert.notEqual(locale.contextTools, locale.workerLog);
  }
});

const metadata = {
  sequence: 10, kind: "tool_input", title: "read_file", source: "request · private", bytes: 2, digest: "", failed: false,
};

test("expansion fetches only the linked run index and ignores other roles, definitions and private frames", async t => {
  const entry = { ...metadata, sequence: 11, kind: "tool", source: "tools/call" };
  const page = {
    preferences: { enabled: true, optedOut: false },
    records: [{ id: run, role: "main", entries: [
      metadata, entry, { ...entry }, { ...entry, sequence: 13, source: "tools/list" },
      { ...metadata, sequence: 14, kind: "request" }, { ...metadata, sequence: 15, kind: "archive" },
      { ...metadata, sequence: 16, kind: "tool", source: "RikkiHub" },
      { ...metadata, sequence: 17, failed: true }, { ...metadata, sequence: 18, title: "internal_task_event" },
    ] }],
  };
  const post = t.mock.method(api, "post", async () => page);
  const get = t.mock.method(api, "get");
  const entries = await readWorkContext(task, run, signal);
  assert.deepEqual(entries.map(item => item.sequence), [10, 11]);
  assert.deepEqual(post.mock.calls[0].arguments.slice(0, 2), [`conversations/${cid}/context/records`, { runId: run }]);
  assert.equal(post.mock.calls[0].arguments[2]?.signal, signal);
  assert.equal(post.mock.calls[0].arguments[2]?.retry, 0);
  assert.equal(get.mock.callCount(), 0);
  page.preferences.enabled = false;
  assert.deepEqual(await readWorkContext(task, run, signal), []);
  page.preferences = { enabled: true, optedOut: true };
  assert.deepEqual(await readWorkContext(task, run, signal), []);
  page.preferences.optedOut = false;
  page.records[0].role = "companion";
  assert.deepEqual(await readWorkContext(task, run, signal), []);
  page.records[0].role = "expert:00000000-0000-0000-0000-000000000000";
  assert.equal((await readWorkContext({ ...task, role: "subagent" }, run, signal)).length, 2);
  page.records[0].id = cid;
  assert.deepEqual(await readWorkContext({ ...task, role: "subagent" }, run, signal), []);
});

test("tool bodies use only one selected entry and remove private MCP and ACP fields", async t => {
  let text = "";
  const get = t.mock.method(api, "get", async () => ({ text }));
  async function read(kind: string, source: string, body: unknown) {
    text = typeof body === "string" ? body : JSON.stringify(body);
    return readWorkEntry(cid, { ...metadata, kind, source, bytes: Buffer.byteLength(text),
      digest: createHash("sha256").update(text).digest("hex") }, signal);
  }
  const request = await read("tool", "tools/call", {
    id: "private", name: "rk__coordinate", arguments: { action: "wait", _rk_op: "private", _meta: { auth: "private" } },
  });
  assert.equal(request?.name, "rk__coordinate");
  assert.deepEqual(JSON.parse(request!.input!), { action: "wait" });
  assert.equal(get.mock.calls[0].arguments[0], `conversations/${cid}/context/entries/10`);
  const result = await read("tool", "tools/call", {
    id: "private", result: { content: [{ type: "text", text: "visible" }, { type: "image", data: "private" }], _meta: "private" },
  });
  assert.equal(result?.output, "visible");
  assert.ok(!JSON.stringify(result).includes("private"));
  const update = await read("tool", "tool_call_update", {
    toolCallId: "private", rawOutput: { stdout: "visible", _meta: "private" },
  });
  assert.equal(update?.output, "visible");
  assert.equal(await read("tool", "tools/call", { _meta: "private" }), null);
  assert.equal((await read("tool_input", "", { path: "notes.md" }))?.name, "read_file");
  assert.equal((await read("tool_result", "", "full result\n"))?.output, "full result\n");
  assert.equal(await read("tool_result", "", '{"accepted":true,"task_id":"private"}'), null);
  assert.equal(await read("tool_input", "", '{"api_key":"private"}'), null);
  assert.equal(await read("tool", "tool_call", { name: "call_mcp_tool", rawInput: { ServerName: "private" } }), null);
  assert.equal(get.mock.callCount(), 9);
  await assert.rejects(readWorkEntry(cid, metadata, signal));
});

test("the task viewer reuses only public assistant text and tool fields from the linked log", async t => {
  const log = {
    run_id: run, worker_system_prompt: "private", prompt: "private", version: 3,
    messages: [
      { role: "USER", parts: [{ type: "text", text: "private" }] },
      { role: "ASSISTANT", parts: [
        { type: "reasoning", reasoning: "private" }, { type: "text", text: "usable" },
        { type: "text", text: "private internal_task_event" },
        { type: "tool", toolName: "search", metadata: { secret: "private" }, input: '{"q":42,"_rk_op":"private"}',
          output: [{ type: "text", text: "answer" }, { type: "image", url: "https://private.invalid/" }] },
      ] },
    ],
  };
  const get = t.mock.method(api, "get", async () => log);
  const items = await readWorkLog(run, signal);
  assert.equal(get.mock.callCount(), 1);
  assert.equal(get.mock.calls[0].arguments[0], `files/path/subagent_runs/${run}.json`);
  assert.equal(get.mock.calls[0].arguments[1]?.cache, "no-store");
  assert.equal(get.mock.calls[0].arguments[1]?.retry, 0);
  assert.ok(!JSON.stringify(items).includes("private"));
  assert.match(JSON.stringify(items), /usable.*search.*answer/);
  log.run_id = cid;
  assert.deepEqual(await readWorkLog(run, signal), []);
  await assert.rejects(readWorkLog("../bad", signal));
  assert.equal(get.mock.callCount(), 2);
});

test("neither an unavailable log nor revoked context access triggers retries or a fallback lookup", async t => {
  const get = t.mock.method(api, "get", async () => { throw new Error("gone"); });
  const post = t.mock.method(api, "post", async () => { throw new Error("forbidden"); });
  await assert.rejects(readWorkLog(run, signal));
  await assert.rejects(readWorkContext(task, run, signal));
  assert.equal(get.mock.callCount(), 1);
  assert.equal(post.mock.callCount(), 1);
});
