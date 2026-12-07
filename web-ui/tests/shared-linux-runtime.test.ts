import test from "node:test";
import assert from "node:assert/strict";

import api, { ApiError } from "../app/services/api";
import {
  SHARED_CLI_HOST_ID,
  clearWorkspaceAgyGuardLogs,
  fetchWorkspaceAgyGuard,
  fetchWorkspaceAgyGuardLogs,
  runWorkspaceAgyGuardSelfTest,
  updateWorkspaceAgyGuard,
} from "../app/lib/cli";
import {
  invalidateSharedRuntimeQueriesEvent,
  isWorkspaceFilesReady,
  isWorkspaceSharedRuntime,
  isWorkspaceShellReady,
  parseSharedRuntimeReplaceConflict,
  workspaceApi,
  workspaceFileBrowserKey,
  workspaceLinuxBrowserKey,
  workspaceQueryKeys,
} from "../app/overlay/lib/workspace";
import enWorkspace from "../app/overlay/locales/en-US/workspace.json";
import zhWorkspace from "../app/overlay/locales/zh-CN/workspace.json";

async function captureApi(
  method: "get" | "post" | "put" | "delete",
  run: () => Promise<unknown>,
) {
  const calls: Array<{ url: string; body: unknown }> = [];
  const real = api[method];
  (api as unknown as Record<string, unknown>)[method] = async (url: string, body?: unknown) => {
    calls.push({ url, body });
    return {};
  };
  try {
    await run();
  } finally {
    (api as unknown as Record<string, unknown>)[method] = real;
  }
  return calls;
}

test("readiness helpers distinguish filesReady vs shellReady and shared vs isolated", () => {
  const lightShared = {
    id: "w1",
    shellStatus: "DISABLED" as const,
    linuxRuntimeId: "shared",
    remoteEnabled: false,
    filesReady: true,
    shellReady: false,
  };
  assert.equal(isWorkspaceFilesReady(lightShared), true);
  assert.equal(isWorkspaceShellReady(lightShared), false);
  assert.equal(isWorkspaceSharedRuntime(lightShared), true);

  const broken = {
    id: "w2",
    shellStatus: "BROKEN" as const,
    linuxRuntimeId: null,
    remoteEnabled: false,
  };
  assert.equal(isWorkspaceFilesReady(broken), false);
  assert.equal(isWorkspaceShellReady(broken), false);
  assert.equal(isWorkspaceSharedRuntime(broken), false);

  const remote = {
    id: "w3",
    shellStatus: "DISABLED" as const,
    linuxRuntimeId: "shared",
    remoteEnabled: true,
  };
  assert.equal(isWorkspaceFilesReady(remote), true);
  assert.equal(isWorkspaceShellReady(remote), true);
  assert.equal(isWorkspaceSharedRuntime(remote), false);
});

test("workspaceFileBrowserKey stays stable across runtime-mode changes while workspaceLinuxBrowserKey changes", () => {
  const base = {
    id: "w1",
    remoteEnabled: false,
    bookMode: false,
    remote: null,
    linuxRuntimeId: "shared" as string | null,
    shellReady: true,
    shellStatus: "READY" as const,
  };
  const kFilesBefore = workspaceFileBrowserKey(base);
  const kLinuxBefore = workspaceLinuxBrowserKey(base);

  const isolated = { ...base, linuxRuntimeId: null, shellReady: false, shellStatus: "DISABLED" as const };
  assert.equal(workspaceFileBrowserKey(isolated), kFilesBefore);
  assert.notEqual(workspaceLinuxBrowserKey(isolated), kLinuxBefore);
});

test("parseSharedRuntimeReplaceConflict extracts 409 SHARED_RUNTIME_CONFIRM_REQUIRED", () => {
  const err = new ApiError("conflict", 409, "SHARED_RUNTIME_CONFIRM_REQUIRED", {
    sharedWorkspaceIds: ["w1", "w2"],
    hasSharedCliState: true,
  });
  const parsed = parseSharedRuntimeReplaceConflict(err);
  assert.ok(parsed);
  assert.deepEqual(parsed.sharedWorkspaceIds, ["w1", "w2"]);
  assert.equal(parsed.hasSharedCliState, true);

  assert.equal(parseSharedRuntimeReplaceConflict(new ApiError("bad", 400)), null);
});

test("invalidateSharedRuntimeQueriesEvent invalidates shared runtime, env setup, and workspaces", () => {
  const invalidated: Array<readonly string[]> = [];
  invalidateSharedRuntimeQueriesEvent({
    invalidateQueries({ queryKey }) {
      invalidated.push(queryKey);
    },
  });
  assert.deepEqual(invalidated, [
    workspaceQueryKeys.sharedRuntime,
    workspaceQueryKeys.sharedEnvSetup,
    workspaceQueryKeys.all,
  ]);
});

test("AgyGuard API dispatches __shared_runtime__ to /workspace-runtimes/shared/agy-guard*", async () => {
  const getCalls = await captureApi("get", () => fetchWorkspaceAgyGuard(SHARED_CLI_HOST_ID));
  assert.equal(getCalls[0]?.url, "workspace-runtimes/shared/agy-guard");

  const putCalls = await captureApi("put", () =>
    updateWorkspaceAgyGuard(SHARED_CLI_HOST_ID, {
      enabled: true,
      defaultMode: "workspace_agent",
      logDenied: true,
      allowAskQuestion: false,
      allowUpdateSteps: false,
      blockPlatformResources: true,
      blockWebSearchOverride: false,
      customAllowedTools: [],
      allowBoundaries: {
        externalArtifacts: false,
        outsideWorkspaceWrite: false,
        builtinSkillPluginRead: false,
      },
      enforceBookLocksInHook: false,
      enableSessionStartOverride: false,
      customPostOverrideText: "",
      subagentWhitelistEnabled: false,
      allowedWorkspaceSubagents: [],
      customAllowedSubagents: [],
      protectedDirs: [],
      excludedSkills: [],
      excludedPlugins: [],
    }),
  );
  assert.equal(putCalls[0]?.url, "workspace-runtimes/shared/agy-guard");

  const postCalls = await captureApi("post", () => runWorkspaceAgyGuardSelfTest(SHARED_CLI_HOST_ID));
  assert.equal(postCalls[0]?.url, "workspace-runtimes/shared/agy-guard/selftest");

  const logCalls = await captureApi("get", () => fetchWorkspaceAgyGuardLogs(SHARED_CLI_HOST_ID));
  assert.equal(logCalls[0]?.url, "workspace-runtimes/shared/agy-guard/logs");

  const delCalls = await captureApi("delete", () => clearWorkspaceAgyGuardLogs(SHARED_CLI_HOST_ID));
  assert.equal(delCalls[0]?.url, "workspace-runtimes/shared/agy-guard/logs");

  const normalCalls = await captureApi("get", () => fetchWorkspaceAgyGuard("ws-123"));
  assert.equal(normalCalls[0]?.url, "workspaces/ws-123/agy-guard");
});

test("workspaceApi shared runtime & runtime-mode endpoints hit exact backend paths", async () => {
  const getShared = await captureApi("get", () => workspaceApi.getSharedRuntime());
  assert.equal(getShared[0]?.url, "workspace-runtimes/shared");

  const switchCalls = await captureApi("post", () =>
    workspaceApi.switchRuntimeMode("w1", "isolated_clone", true),
  );
  assert.equal(switchCalls[0]?.url, "workspaces/w1/runtime-mode");
  assert.deepEqual(switchCalls[0]?.body, { mode: "isolated_clone", confirm: true });

  const cleanCalls = await captureApi("post", () =>
    workspaceApi.cleanSharedCache("download_cache"),
  );
  assert.equal(cleanCalls[0]?.url, "workspace-runtimes/shared/clean-cache");
  assert.deepEqual(cleanCalls[0]?.body, { scope: "download_cache" });
});

test("shared_runtime, runtime_mode, and env_setup i18n keys exist in both zh-CN and en-US", () => {
  for (const section of ["shared_runtime", "runtime_mode", "env_setup"] as const) {
    const enKeys = Object.keys((enWorkspace as Record<string, Record<string, unknown>>)[section] ?? {}).sort();
    const zhKeys = Object.keys((zhWorkspace as Record<string, Record<string, unknown>>)[section] ?? {}).sort();
    assert.ok(enKeys.length > 0, `missing en-US ${section}`);
    assert.deepEqual(zhKeys, enKeys, `key mismatch in ${section}`);
  }
});
