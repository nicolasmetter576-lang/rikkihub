import test from "node:test";
import assert from "node:assert/strict";

import api, { ApiError } from "../app/services/api";
import {
  extractCodemodeCode,
  isCodemodeToolPart,
  parseCodemodeMetadata,
  splitCodemodeConsoleOutput,
} from "../app/lib/codemode-log";
import {
  parseModeChangeConflict,
  workspaceApi,
  workspaceApiMode,
  workspaceCodemodeApproval,
  workspaceCodemodeMode,
  workspaceFileBrowserKey,
} from "../app/overlay/lib/workspace";
import enWorkspace from "../app/overlay/locales/en-US/workspace.json";
import zhWorkspace from "../app/overlay/locales/zh-CN/workspace.json";
import enMessage from "../app/locales/en-US/message.json";
import zhMessage from "../app/locales/zh-CN/message.json";

test("isCodemodeToolPart recognizes wire name and metadata-shape fallback", () => {
  assert.equal(isCodemodeToolPart({ toolName: "codemode", metadata: undefined }), true);
  assert.equal(
    isCodemodeToolPart({ toolName: "custom_script_tool", metadata: { codemode_run_id: "r1" } }),
    true,
  );
  assert.equal(
    isCodemodeToolPart({ toolName: "custom_script_tool", metadata: { codemode_status: "pending" } }),
    true,
  );
  assert.equal(isCodemodeToolPart({ toolName: "workspace_read_file", metadata: {} }), false);
});

test("extractCodemodeCode extracts both complete and streaming partial JSON code", () => {
  assert.equal(extractCodemodeCode('{"code":"const x = 1;\\nreturn x;"}', false), "const x = 1;\nreturn x;");
  assert.equal(extractCodemodeCode('{"code":"const a = await tools.read', true), "const a = await tools.read");
  assert.equal(extractCodemodeCode("", true), "");
});

test("parseCodemodeMetadata and splitCodemodeConsoleOutput decode structured fields", () => {
  const meta = parseCodemodeMetadata({
    codemode_run_id: "cm_99",
    codemode_status: "completed",
    codemode_wall_time_ms: 420,
    codemode_total_calls: 2,
    codemode_has_file_writes: true,
    codemode_calls: [
      { id: "1", name: "workspace_write_file", stableId: "workspace_write_file", status: "ok", durationMs: 120 },
    ],
    codemode_pending_snapshot: {
      scriptSha256: "abc123",
      displayedGatedStableIds: ["workspace_shell"],
      displayedSubagentGatedStableIds: ["subagent"],
      displayedDynamicAccess: false,
    },
  });
  assert.ok(meta);
  assert.equal(meta.runId, "cm_99");
  assert.equal(meta.hasFileWrites, true);
  assert.equal(meta.calls.length, 1);
  assert.deepEqual(meta.pendingSnapshot?.displayedGatedStableIds, ["workspace_shell"]);

  const split = splitCodemodeConsoleOutput("hello\n<console_output>\nlog line 1\n</console_output>");
  assert.equal(split.mainText, "hello");
  assert.equal(split.consoleText, "log line 1");
});

test("workspaceApi create/preflight/conflict helpers and stable browser key", async () => {
  const base = {
    id: "ws-cm",
    remoteEnabled: false,
    bookMode: false,
    remote: null,
  };
  // workspaceFileBrowserKey MUST ignore codemodeMode & harnessMinimal
  assert.equal(
    workspaceFileBrowserKey(base),
    workspaceFileBrowserKey({ ...base, harnessMinimal: true, codemodeMode: "only" } as typeof base),
  );
  assert.equal(workspaceApiMode("minimal"), "harness_minimal");
  assert.equal(workspaceCodemodeMode({}), "off");
  assert.equal(workspaceCodemodeMode({ codemodeMode: "hybrid" }), "hybrid");
  assert.equal(workspaceCodemodeApproval({}), "follow_tools");
  assert.equal(workspaceCodemodeApproval({ codemodeApproval: "never" }), "never");

  const conflictErr = new ApiError("Need confirm", 409, "MODE_CHANGE_CONFIRMATION_REQUIRED", {
    preflight: {
      hasActiveModelExecution: true,
      hasActiveCliGeneration: false,
      hasBookLocks: false,
      requiresConfirmation: true,
      reasons: ["active_model_execution"],
    },
  });
  const parsed = parseModeChangeConflict(conflictErr);
  assert.ok(parsed);
  assert.equal(parsed.preflight.hasActiveModelExecution, true);

  const calls: Array<{ url: string; body: unknown }> = [];
  const realPost = api.post;
  (api as unknown as Record<string, unknown>).post = async (url: string, body?: unknown) => {
    calls.push({ url, body });
    return {};
  };
  try {
    await workspaceApi.create("Demo", "minimal", undefined, undefined, "hybrid");
    await workspaceApi.modeChangePreflight("ws-1", { mode: "book" });
  } finally {
    (api as unknown as Record<string, unknown>).post = realPost;
  }
  assert.equal(calls[0]?.url, "workspaces");
  assert.equal((calls[0]?.body as Record<string, unknown>).mode, "harness_minimal");
  assert.equal((calls[0]?.body as Record<string, unknown>).codemodeMode, "hybrid");
  assert.equal(calls[1]?.url, "workspaces/ws-1/mode-change-preflight");
});

test("codemode locale keys stay symmetric between zh-CN and en-US", () => {
  assert.deepEqual(Object.keys(zhWorkspace.codemode).sort(), Object.keys(enWorkspace.codemode).sort());
  const zhCmMsgKeys = Object.keys(zhMessage.tool_part).filter((k) => k.startsWith("codemode_")).sort();
  const enCmMsgKeys = Object.keys(enMessage.tool_part).filter((k) => k.startsWith("codemode_")).sort();
  assert.deepEqual(zhCmMsgKeys, enCmMsgKeys);
});
