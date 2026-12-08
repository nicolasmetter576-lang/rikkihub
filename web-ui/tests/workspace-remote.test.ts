import test from "node:test";
import assert from "node:assert/strict";

import api, { ApiError } from "../app/services/api";
import { bookApi } from "../app/overlay/lib/book";
import {
  conversionSpaceNeeded,
  groupPushbackItems,
  parseRemoteHostKeyConflict,
  remoteHostBadgeText,
  transferProgressPercent,
  workspaceApi,
  workspaceFileBrowserKey,
  workspaceToolNeedsApproval,
} from "../app/overlay/lib/workspace";
import type { PushbackItem, WorkspaceTransferState } from "../app/overlay/types/workspace";
import enWorkspace from "../app/overlay/locales/en-US/workspace.json";
import zhWorkspace from "../app/overlay/locales/zh-CN/workspace.json";

async function captureApi<T>(
  method: "get" | "post" | "put" | "delete",
  run: () => Promise<T>,
) {
  const calls: Array<{ url: string; body: unknown; options: unknown }> = [];
  const real = api[method];
  (api as unknown as Record<string, unknown>)[method] = async (
    url: string,
    body?: unknown,
    options?: unknown,
  ) => {
    calls.push({ url, body, options });
    return {};
  };
  try {
    await run();
  } finally {
    (api as unknown as Record<string, unknown>)[method] = real;
  }
  return calls;
}

test("workspaceToolNeedsApproval: remote workspace defaults shell and subagent tools to true", () => {
  assert.equal(workspaceToolNeedsApproval("workspace_shell", undefined, false), false);
  assert.equal(workspaceToolNeedsApproval("bash", undefined, false), false);
  assert.equal(workspaceToolNeedsApproval("subagent", undefined, false), false);
  assert.equal(workspaceToolNeedsApproval("workspace_shell", undefined, true), true);
  assert.equal(workspaceToolNeedsApproval("bash", undefined, true), true);
  assert.equal(workspaceToolNeedsApproval("subagent", undefined, true), true);
  assert.equal(workspaceToolNeedsApproval("workspace_read_file", undefined, true), false);
  assert.equal(workspaceToolNeedsApproval("book_read", undefined, true), false);
});

test("workspaceToolNeedsApproval: explicit overrides take precedence over remote defaults", () => {
  assert.equal(workspaceToolNeedsApproval("workspace_shell", { workspace_shell: false }, true), false);
  assert.equal(workspaceToolNeedsApproval("bash", { bash: false }, true), false);
  assert.equal(workspaceToolNeedsApproval("subagent", { subagent: false }, true), false);
  assert.equal(workspaceToolNeedsApproval("workspace_write_file", { workspace_write_file: true }, false), true);
});

test("parseRemoteHostKeyConflict: parses 409 untrusted and changed conflicts", () => {
  const untrusted = new ApiError("Untrusted", 409, "SSH_HOST_KEY_UNTRUSTED", {
    errorCode: "SSH_HOST_KEY_UNTRUSTED",
    fingerprint: "SHA256:abc123",
    keyType: "ssh-ed25519",
  });
  assert.deepEqual(parseRemoteHostKeyConflict(untrusted), {
    error: "Untrusted",
    code: 409,
    errorCode: "SSH_HOST_KEY_UNTRUSTED",
    fingerprint: "SHA256:abc123",
    keyType: "ssh-ed25519",
    expectedFingerprint: null,
  });

  const changed = new ApiError("Changed", 409, "SSH_HOST_KEY_CHANGED", {
    errorCode: "SSH_HOST_KEY_CHANGED",
    fingerprint: "SHA256:newKey",
    expectedFingerprint: "SHA256:oldKey",
    keyType: "ssh-ed25519",
  });
  assert.deepEqual(parseRemoteHostKeyConflict(changed), {
    error: "Changed",
    code: 409,
    errorCode: "SSH_HOST_KEY_CHANGED",
    fingerprint: "SHA256:newKey",
    expectedFingerprint: "SHA256:oldKey",
    keyType: "ssh-ed25519",
  });

  const bookUninit = new ApiError("Uninitialized", 409, "BOOK_UNINITIALIZED", {
    errorCode: "BOOK_UNINITIALIZED",
  });
  assert.equal(parseRemoteHostKeyConflict(bookUninit), null);
  assert.equal(parseRemoteHostKeyConflict(new Error("boom")), null);
});

test("remoteHostBadgeText: formats badge only when remoteEnabled", () => {
  assert.equal(remoteHostBadgeText({ remoteEnabled: false, remote: null }), null);
  assert.equal(
    remoteHostBadgeText({
      remoteEnabled: true,
      remote: {
        host: "192.168.1.9",
        port: 22,
        username: "alice",
        authType: "PASSWORD",
        remotePath: "/work",
        hasSecret: true,
      },
    }),
    "SSH · 192.168.1.9",
  );
  assert.equal(remoteHostBadgeText({ remoteEnabled: true, remote: null }), "SSH");
});

test("workspaceApi remote endpoints and bookApi initialize endpoints call expected routes", async () => {
  const probePayload = {
    host: "10.0.2.2",
    port: 2222,
    username: "dev",
    authType: "PASSWORD" as const,
    remotePath: "/novel",
    password: "secret",
  };
  const upsertPayload = {
    ...probePayload,
    trustedFingerprint: "SHA256:test",
    trustedKeyType: "ssh-ed25519",
  };

  const postCalls = await captureApi("post", async () => {
    await workspaceApi.create("RemoteNovel", "book", "zh", upsertPayload);
    await workspaceApi.testRemote(probePayload);
    await workspaceApi.browseRemote({ ...probePayload, browsePath: "/novel/ch" });
    await workspaceApi.testWorkspaceRemote("ws-1", probePayload);
    await workspaceApi.browseWorkspaceRemote("ws-1", { ...probePayload, browsePath: "/novel" });
    await bookApi.initialize("ws-1");
    await bookApi.initializeMissing("ws-1");
  });

  assert.deepEqual(
    postCalls.map((call) => call.url),
    [
      "workspaces",
      "workspaces/remote/test",
      "workspaces/remote/browse",
      "workspaces/ws-1/remote/test",
      "workspaces/ws-1/remote/browse",
      "workspaces/ws-1/book/initialize",
      "workspaces/ws-1/book/initialize-missing",
    ],
  );
  assert.deepEqual((postCalls[0].body as Record<string, unknown>).remote, upsertPayload);

  const getCalls = await captureApi("get", async () => {
    await workspaceApi.getWorkspaceRemote("ws-1");
  });
  assert.deepEqual(getCalls.map((call) => call.url), ["workspaces/ws-1/remote"]);

  const putCalls = await captureApi("put", async () => {
    await workspaceApi.saveWorkspaceRemote("ws-1", upsertPayload);
  });
  assert.deepEqual(putCalls.map((call) => call.url), ["workspaces/ws-1/remote"]);

  const deleteCalls = await captureApi("delete", async () => {
    await workspaceApi.deleteWorkspaceRemote("ws-1");
    await workspaceApi.deleteWorkspaceRemote("ws-1", false);
  });
  assert.deepEqual(
    deleteCalls.map((call) => call.url),
    ["workspaces/ws-1/remote?clear=true", "workspaces/ws-1/remote?clear=false"],
  );
});

test("workspaceFileBrowserKey: changes on remoteEnabled, bookMode, or remote endpoint changes and stays stable otherwise", () => {
  const base = {
    id: "ws-1",
    remoteEnabled: true,
    bookMode: false,
    remote: {
      host: "192.168.1.9",
      port: 22,
      username: "alice",
      authType: "PASSWORD" as const,
      remotePath: "/work",
      hasSecret: true,
    },
  };
  const k0 = workspaceFileBrowserKey(base);
  assert.equal(k0, workspaceFileBrowserKey({ ...base, remote: { ...base.remote, host: " 192.168.1.9 " } }));
  assert.notEqual(k0, workspaceFileBrowserKey({ ...base, bookMode: true }));
  assert.notEqual(k0, workspaceFileBrowserKey({ ...base, remoteEnabled: false }));
  assert.notEqual(k0, workspaceFileBrowserKey({ ...base, remote: { ...base.remote, remotePath: "/other" } }));
  assert.notEqual(k0, workspaceFileBrowserKey({ ...base, remote: { ...base.remote, port: 2222 } }));
  assert.notEqual(k0, workspaceFileBrowserKey({ ...base, remote: { ...base.remote, username: "bob" } }));
});

test("workspace remote and book init locale keys exist in both zh-CN and en-US", () => {
  assert.deepEqual(Object.keys(zhWorkspace.remote).sort(), Object.keys(enWorkspace.remote).sort());
  assert.ok(zhWorkspace.files.topology_changed_readonly);
  assert.ok(enWorkspace.files.topology_changed_readonly);
  assert.deepEqual(
    ["uninitialized_title", "uninitialized_desc", "initialize_btn", "missing_files_banner", "initialize_missing_btn"]
      .filter((key) => key in zhWorkspace.book && key in enWorkspace.book),
    ["uninitialized_title", "uninitialized_desc", "initialize_btn", "missing_files_banner", "initialize_missing_btn"],
  );
});

test("workspaceApi convert-local, pushback and reconnect call the expected routes and bodies", async () => {
  const postCalls = await captureApi("post", async () => {
    await workspaceApi.convertLocalPreflight("ws-1");
    await workspaceApi.startConvertLocal("ws-1", false);
    await workspaceApi.cancelConvertLocal("ws-1");
    await workspaceApi.pushbackPreview("ws-1", "SYNC_AND_RECONNECT");
    await workspaceApi.startPushback("ws-1", "p-1", ["UPLOAD_NEW:a.md"]);
    await workspaceApi.cancelPushback("ws-1");
    await workspaceApi.reconnectWorkspaceRemote("ws-1", true);
  });
  assert.deepEqual(
    postCalls.map((call) => [call.url, call.body]),
    [
      ["workspaces/ws-1/convert-local/preflight", undefined],
      ["workspaces/ws-1/convert-local/start", { excludeNodeModules: false }],
      ["workspaces/ws-1/convert-local/cancel", undefined],
      ["workspaces/ws-1/pushback/preview", { mode: "sync_and_reconnect" }],
      ["workspaces/ws-1/pushback/start", { previewId: "p-1", unchecked: ["UPLOAD_NEW:a.md"] }],
      ["workspaces/ws-1/pushback/cancel", undefined],
      ["workspaces/ws-1/remote/reconnect", { skipPushback: true }],
    ],
  );
  // Starting a task or a preview must never be retried behind the user's back.
  for (const call of postCalls) assert.deepEqual(call.options, { retry: 0 });

  const deleteCalls = await captureApi("delete", async () => {
    await workspaceApi.abandonConvertLocal("ws-1");
    await workspaceApi.dismissLocalTransfer("ws-1");
  });
  assert.deepEqual(deleteCalls.map((call) => call.url), ["workspaces/ws-1/convert-local", "workspaces/ws-1/pushback"]);
});

test("groupPushbackItems: fixed group order, empty groups dropped, items keep their order", () => {
  const item = (action: PushbackItem["action"], path: string): PushbackItem => ({ id: `${action}:${path}`, path, action });
  const grouped = groupPushbackItems([
    item("PULL", "z.md"),
    item("DELETE_REMOTE_DIR", "old"),
    item("UPLOAD_NEW", "b.md"),
    item("CREATE_REMOTE_DIR", "new"),
    item("DELETE_LOCAL", "gone.md"),
    item("UPLOAD_MODIFIED", "a.md"),
  ]);
  assert.deepEqual(
    grouped.map(({ group, items }) => [group, items.map((entry) => entry.path)]),
    [
      ["upload", ["b.md", "new", "a.md"]],
      ["delete", ["old"]],
      ["pull", ["z.md", "gone.md"]],
    ],
  );
  assert.deepEqual(groupPushbackItems([]), []);
});

test("conversionSpaceNeeded and transferProgressPercent match the server's rules", () => {
  const mib = 1024 * 1024;
  assert.equal(conversionSpaceNeeded(0), 200 * mib);
  assert.equal(conversionSpaceNeeded(1000 * mib), 1000 * mib + 100 * mib + 200 * mib);
  assert.equal(conversionSpaceNeeded(15), 15 + 1 + 200 * mib);

  const running = (extra: Partial<WorkspaceTransferState>): WorkspaceTransferState => ({
    workspaceId: "ws-1",
    kind: "CONVERT",
    status: "RUNNING",
    ...extra,
  });
  assert.equal(transferProgressPercent(running({ phase: "SCANNING", doneFiles: 1, totalFiles: 2 })), null);
  assert.equal(transferProgressPercent(running({ phase: "DOWNLOADING", doneFiles: 0, totalFiles: 0 })), null);
  assert.equal(transferProgressPercent(running({ phase: "DOWNLOADING", doneFiles: 1, totalFiles: 3 })), 33);
  assert.equal(transferProgressPercent(running({ phase: "APPLYING", doneFiles: 5, totalFiles: 3 })), 100);
  assert.equal(transferProgressPercent(running({ status: "STOPPED", doneFiles: 1, totalFiles: 2 })), null);
});

test("local transfer locale keys match in zh-CN and en-US and cover every skip reason", () => {
  assert.deepEqual(Object.keys(zhWorkspace.local_transfer).sort(), Object.keys(enWorkspace.local_transfer).sort());
  for (const reason of ["SYMLINK", "SPECIAL_FILE", "NAME_TOO_LONG", "PERMISSION_DENIED"]) {
    assert.ok((enWorkspace.local_transfer as Record<string, string>)[`skip_${reason}`], reason);
  }
  for (const error of ["cancelled", "connection_lost", "no_space", "remote_root_missing", "config_changed"]) {
    assert.ok((enWorkspace.local_transfer as Record<string, string>)[`error_${error}`], error);
  }
});
