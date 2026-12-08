import test from "node:test";
import assert from "node:assert/strict";

import api from "../app/services/api";
import {
  LAN_SYNC_INTERVALS,
  conflictOriginal,
  intervalParts,
  lanSyncApi,
  looksLikeDeviceId,
  parseAddresses,
} from "../app/overlay/lib/lansync";
import { workspaceApi } from "../app/overlay/lib/workspace";
import enSettings from "../app/overlay/locales/en-US/settings.json";
import zhSettings from "../app/overlay/locales/zh-CN/settings.json";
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

test("conflictOriginal: strips Syncthing conflict suffix and rejects non-conflict paths", () => {
  assert.equal(
    conflictOriginal("notes/a.sync-conflict-20261208-120803-MFRGGZD.txt"),
    "notes/a.txt",
  );
  assert.equal(
    conflictOriginal("README.sync-conflict-20261208-000000-234567A"),
    "README",
  );
  assert.equal(conflictOriginal("notes/a.txt"), null);
  assert.equal(conflictOriginal("notes/a.sync-conflict-bad-id.txt"), null);
});

test("intervalParts and LAN_SYNC_INTERVALS match the App choices", () => {
  assert.deepEqual([...LAN_SYNC_INTERVALS], [15, 30, 60, 180, 720, 1440]);
  assert.deepEqual(intervalParts(15), { value: 15, unit: "minutes" });
  assert.deepEqual(intervalParts(30), { value: 30, unit: "minutes" });
  assert.deepEqual(intervalParts(60), { value: 1, unit: "hours" });
  assert.deepEqual(intervalParts(1440), { value: 24, unit: "hours" });
});

test("looksLikeDeviceId and parseAddresses handle spacing, dashes and blanks", () => {
  const valid = "AAAAAAA-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-2222222";
  assert.equal(looksLikeDeviceId(valid), true);
  assert.equal(looksLikeDeviceId(valid.toLowerCase().replace(/-/g, " ")), true);
  assert.equal(looksLikeDeviceId("SHORT-ID"), false);
  assert.equal(looksLikeDeviceId(valid.replace("A", "1")), false);

  assert.deepEqual(parseAddresses("  \n\n "), ["dynamic"]);
  assert.deepEqual(
    parseAddresses(" dynamic \n\n tcp://192.168.1.10:22000 \n"),
    ["dynamic", "tcp://192.168.1.10:22000"],
  );
});

test("lanSyncApi and workspaceApi.moveFile call the expected endpoints and options", async () => {
  const id = "AAAAAAA-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-2222222";
  const folder = { deviceId: id, deviceName: "PC", folderId: "abcde-12345", label: "Notes" };

  const getCalls = await captureApi("get", async () => {
    await lanSyncApi.getState();
    await lanSyncApi.getWorkspace("ws-1");
    await lanSyncApi.conflicts("ws-1");
    await lanSyncApi.versions("ws-1");
  });
  assert.deepEqual(
    getCalls.map((call) => call.url),
    [
      "lansync/settings",
      "workspaces/ws-1/lansync",
      "workspaces/ws-1/lansync/conflicts",
      "workspaces/ws-1/lansync/versions",
    ],
  );

  const putCalls = await captureApi("put", async () => {
    await lanSyncApi.updateSettings({ enabled: true, deviceName: "Phone" });
    await lanSyncApi.updateFolder("ws-1", { syncMode: "scheduled", syncIntervalMinutes: 60 });
  });
  assert.deepEqual(
    putCalls.map((call) => [call.url, call.body]),
    [
      ["lansync/settings", { enabled: true, deviceName: "Phone" }],
      ["workspaces/ws-1/lansync", { syncMode: "scheduled", syncIntervalMinutes: 60 }],
    ],
  );
  assert.deepEqual(putCalls[1].options, { retry: 0 });

  const postCalls = await captureApi("post", async () => {
    await lanSyncApi.saveDevice(id, { name: "PC", addresses: ["dynamic"] });
    await lanSyncApi.acceptDevice(id);
    await lanSyncApi.ignoreDevice(id);
    await lanSyncApi.acceptFolder(folder, "ws-1");
    await lanSyncApi.ignoreFolder(folder);
    await lanSyncApi.share("ws-1");
    await lanSyncApi.syncNow("ws-1");
    await lanSyncApi.restoreVersion("ws-1", "a~20261208-120000.txt");
    await workspaceApi.moveFile("ws-1", "a.copy.txt", "a.txt");
    await workspaceApi.moveFile("ws-1", "a.copy.txt", "a.txt", true);
  });
  assert.deepEqual(
    postCalls.map((call) => [call.url, call.body]),
    [
      [`lansync/devices/${encodeURIComponent(id)}`, { name: "PC", addresses: ["dynamic"] }],
      [`lansync/pending/devices/${encodeURIComponent(id)}/accept`, undefined],
      [`lansync/pending/devices/${encodeURIComponent(id)}/ignore`, undefined],
      [
        "lansync/pending/folders/abcde-12345/accept",
        { deviceId: id, workspaceId: "ws-1", label: "Notes" },
      ],
      ["lansync/pending/folders/abcde-12345/ignore", { deviceId: id }],
      ["workspaces/ws-1/lansync", undefined],
      ["workspaces/ws-1/lansync/sync-now", undefined],
      ["workspaces/ws-1/lansync/versions/restore", { name: "a~20261208-120000.txt" }],
      ["workspaces/ws-1/files/move?area=FILES", { source: "a.copy.txt", target: "a.txt", overwrite: false }],
      ["workspaces/ws-1/files/move?area=FILES", { source: "a.copy.txt", target: "a.txt", overwrite: true }],
    ],
  );
  assert.deepEqual(postCalls[6].options, { retry: 0, timeout: false });

  const deleteCalls = await captureApi("delete", async () => {
    await lanSyncApi.removeDevice(id);
    await lanSyncApi.unshare("ws-1");
  });
  assert.deepEqual(
    deleteCalls.map((call) => call.url),
    [`lansync/devices/${encodeURIComponent(id)}`, "workspaces/ws-1/lansync"],
  );
});

test("LAN sync locale keys match in zh-CN and en-US and cover all sync-now outcomes", () => {
  assert.ok(zhSettings.nav.lan_sync);
  assert.ok(enSettings.nav.lan_sync);
  assert.deepEqual(Object.keys(zhSettings.lan_sync).sort(), Object.keys(enSettings.lan_sync).sort());
  assert.deepEqual(Object.keys(zhWorkspace.lansync).sort(), Object.keys(enWorkspace.lansync).sort());
  for (const result of ["complete", "scanned", "no_peer", "timeout", "disabled", "busy"]) {
    assert.ok((zhWorkspace.lansync as Record<string, string>)[`result_${result}`], result);
    assert.ok((enWorkspace.lansync as Record<string, string>)[`result_${result}`], result);
  }
});
