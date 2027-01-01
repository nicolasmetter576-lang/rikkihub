import { ModelField } from "@overlay/components/settings/model-field";
import { requestWorkspaceEditorLeave } from "@overlay/components/workspace/use-workspace-editor-session";
import * as React from "react";

import { Link, useParams, useSearchParams } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { LazyBoundary, LazyLoadingFallback } from "~/components/lazy-boundary";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Switch } from "~/components/ui/switch";
import {
  ConfirmDeleteDialog,
  SettingsSegmented,
  SettingsSwitchRow,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { queueSetting } from "@overlay/hooks/use-settings-draft";
import { updateToolExecution } from "@overlay/lib/tool-execution";
import { WorkspaceSandboxCard } from "@overlay/components/workspace/workspace-sandbox-card";
import {
  WorkspaceLocalTransfer,
  useWorkspaceRemoteStatus,
  workspaceRemoteStatusKey,
} from "@overlay/components/workspace/workspace-local-transfer";
import { WorkspaceLanSync } from "@overlay/components/workspace/workspace-lansync";
import { WorkspaceRootfsInstall } from "@overlay/components/workspace/workspace-rootfs-install";
import {
  WorkspaceEnvSetupPanel,
  WorkspaceRuntimeModeCard,
} from "@overlay/components/workspace/workspace-shared-runtime";

const WorkspaceDevicePanel = React.lazy(() =>
  import("@overlay/components/workspace/workspace-device-panel").then((m) => ({
    default: m.WorkspaceDevicePanel,
  })),
);
const WorkspaceRemoteDialog = React.lazy(() =>
  import("@overlay/components/workspace/workspace-remote-dialog").then((m) => ({
    default: m.WorkspaceRemoteDialog,
  })),
);
const WorkspaceSandboxDialog = React.lazy(() =>
  import("@overlay/components/workspace/workspace-sandbox-dialog").then((m) => ({
    default: m.WorkspaceSandboxDialog,
  })),
);
const WorkspaceSubagentPresets = React.lazy(() =>
  import("@overlay/components/workspace/workspace-subagent-presets").then((m) => ({
    default: m.WorkspaceSubagentPresets,
  })),
);
const WorkspaceSubagentLibrary = React.lazy(() =>
  import("@overlay/components/workspace/workspace-subagent-library").then((m) => ({
    default: m.WorkspaceSubagentLibrary,
  })),
);
const WorkspaceFileBrowser = React.lazy(() =>
  import("@overlay/components/workspace/workspace-file-browser").then((m) => ({
    default: m.WorkspaceFileBrowser,
  })),
);
const WorkspaceTerminal = React.lazy(() =>
  import("@overlay/components/workspace/workspace-terminal").then((m) => ({
    default: m.WorkspaceTerminal,
  })),
);
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "~/components/ui/select";

import {
  WORKSPACE_MODES,
  WORKSPACE_TOOL_ENABLEMENT_UI_ENABLED,
  freehandCommandPolicy,
  invalidateWorkspaceDetail,
  isWorkspaceSandbox,
  isWorkspaceSharedRuntime,
  isWorkspaceShellReady,
  isWorkspaceSsh,
  isWorkspaceTerminalSupported,
  parseModeChangeConflict,
  remoteHostBadgeText,
  resolveWorkspaceToolWireName,
  sandboxPresetKey,
  workspaceApi,
  workspaceApiMode,
  workspaceCodemodeApproval,
  workspaceCodemodeMode,
  workspaceFileBrowserKey,
  workspaceLinuxBrowserKey,
  workspaceMode,
  workspaceModeExpectations,
  workspaceQueryKeys,
  workspaceToolEnablementIds,
  workspaceToolNeedsApproval,
} from "@overlay/lib/workspace";
import type {
  CodemodeApprovalPolicy,
  CodemodeMode,
  Workspace,
  WorkspaceMode,
  WorkspaceModeChangePreflightResponse,
} from "@overlay/types/workspace";
import { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores/settings";

/** 首条消息文件列表层数选项（服务端范围 1..10，WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH）。 */
const WORKSPACE_SNAPSHOT_DEPTHS = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10];

// 对照 App WorkspaceExposedMountsCard: field -> rootfs 挂载目标
const EXPOSED_MOUNT_ROWS = [
  {
    field: "exposeUpload",
    target: "/upload",
    toPatch: (checked: boolean) => ({ exposeUpload: checked }),
  },
  {
    field: "exposeSkills",
    target: "/skills",
    toPatch: (checked: boolean) => ({ exposeSkills: checked }),
  },
  {
    field: "exposeToolOutputs",
    target: "/tool_outputs",
    toPatch: (checked: boolean) => ({ exposeToolOutputs: checked }),
  },
] as const;

export default function WorkspaceDetailPage() {
  const { id = "" } = useParams();
  return <WorkspaceDetail key={id} id={id} />;
}

function WorkspaceDetail({ id }: { id: string }) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const [searchParams, setSearchParams] = useSearchParams();
  const mountedRef = React.useRef(true);
  React.useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, [id]);
  const requestedTab = searchParams.get("tab");
  React.useEffect(() => {
    if (requestedTab !== "book") return;
    toast.info(t("detail.retired_files"), { id: `retired-workspace-${id}` });
    setSearchParams(current => {
      current.set("tab", "files");
      return current;
    }, { replace: true });
  }, [requestedTab, id, setSearchParams, t]);
  const [resetEnablementOpen, setResetEnablementOpen] = React.useState(false);
  const [remoteDialogOpen, setRemoteDialogOpen] = React.useState(false);
  const [sandboxDialogOpen, setSandboxDialogOpen] = React.useState(false);
  const [sandboxWakeConfirmed, setSandboxWakeConfirmed] = React.useState(false);
  const [unbindRemoteOpen, setUnbindRemoteOpen] = React.useState(false);
  const [unbindingRemote, setUnbindingRemote] = React.useState(false);
  const remoteStatus = useWorkspaceRemoteStatus(id);
  const [codemodeApprovalOpen, setCodemodeApprovalOpen] = React.useState(false);
  const [pendingModeConfirm, setPendingModeConfirm] = React.useState<{
    patch: Parameters<typeof workspaceApi.update>[1];
    preflight: WorkspaceModeChangePreflightResponse;
    clearDeepLink: boolean;
  } | null>(null);
  const [modeNotice, setModeNotice] = React.useState("");
  const [modePreflighting, setModePreflighting] = React.useState(false);
  const toolOverrides = useSettingsStore((state) => state.settings?.toolOverrides);
  const contextUsage = useSettingsStore((state) => state.settings?.toolExecution?.freehandContextUsage !== false);
  const contextEditing = useSettingsStore((state) => state.settings?.toolExecution?.freehandContextEditing !== false);
  const providers = useSettingsStore((state) => state.settings?.providers);
  const toolModels = React.useMemo(() => {
    const models: Array<{ value: string; label: string }> = [];
    for (const provider of providers ?? []) {
      if (!provider.enabled) continue;
      for (const model of provider.models ?? []) {
        if (model.type !== "CHAT") continue;
        if (!(model.abilities ?? []).includes("TOOL")) continue;
        models.push({
          value: model.id,
          label: `${provider.name} / ${model.displayName || model.modelId}`,
        });
      }
    }
    return models;
  }, [providers]);

  // React Query 承载 detail；workspace_update 事件触发 invalidate，跨 App/Web 修改自动可见。
  // rootfs 安装中每 2s 轮询，装完自动变 READY（终端即可用）。
  // 透传 AbortSignal：离页时取消无观察者的详情 GET，防止迟到旧响应污染缓存。
  const workspaceQuery = useQuery({
    queryKey: workspaceQueryKeys.detail(id),
    queryFn: ({ signal }) => workspaceApi.get(id, signal),
    enabled: id.length > 0,
    retry: false,
    refetchInterval: (query) =>
      query.state.data?.shellStatus === "INSTALLING" ? 2000 : false,
  });
  const workspace = workspaceQuery.data ?? null;
  const isSandbox = workspace ? isWorkspaceSandbox(workspace) : false;
  const isSsh = workspace ? isWorkspaceSsh(workspace) : false;
  const remoteEnabled = workspace?.remoteEnabled === true;
  const defaultTab = isSandbox ? "settings" : "files";
  const tab =
    requestedTab === "files" ||
    (requestedTab === "terminal" && !isSandbox) ||
    requestedTab === "settings" ||
    (requestedTab === "device" && !remoteEnabled)
      ? requestedTab
      : defaultTab;

  React.useEffect(() => {
    setSandboxWakeConfirmed(false);
  }, [workspace?.sandbox?.sandboxId, workspace?.sandbox?.status]);

  const settingsPaneRef = React.useRef<HTMLDivElement | null>(null);
  const filesPaneRef = React.useRef<HTMLDivElement | null>(null);
  const devicePaneRef = React.useRef<HTMLDivElement | null>(null);
  const terminalPaneRef = React.useRef<HTMLDivElement | null>(null);
  const paneRefFor = (target: string) =>
    target === "files"
      ? filesPaneRef
      : target === "device"
        ? devicePaneRef
        : target === "settings"
          ? settingsPaneRef
          : terminalPaneRef;
  const tabOffsets = React.useRef(new Map<string, number>());
  const locationKey = workspace ? tab + workspaceFileBrowserKey(workspace) : null;
  const recordPaneScroll = (targetTab: string, node: HTMLDivElement | null) => {
    if (!workspace || !node || node.clientHeight === 0 || tab !== targetTab) return;
    tabOffsets.current.set(targetTab + workspaceFileBrowserKey(workspace), node.scrollTop);
  };
  React.useLayoutEffect(() => {
    if (!locationKey) return;
    const node = paneRefFor(tab).current;
    if (!node) return;
    const top = tabOffsets.current.get(locationKey);
    if (top !== undefined) node.scrollTop = top;
  }, [locationKey, tab]);

  const terminalKey = workspace && isWorkspaceTerminalSupported(workspace)
    ? workspaceLinuxBrowserKey(workspace) + (isSsh ? workspaceFileBrowserKey(workspace) : "")
    : null;
  const [filesVisited, setFilesVisited] = React.useState(false);
  const [deviceVisited, setDeviceVisited] = React.useState(false);
  const [settingsVisited, setSettingsVisited] = React.useState(false);
  const [syncTarget, setSyncTarget] = React.useState<string | null>(null);
  const [connectedKey, setConnectedKey] = React.useState<string | null>(null);
  React.useEffect(() => {
    if (tab === "settings") setSettingsVisited(true);
    if (tab === "files") setFilesVisited(true);
    if (tab === "device") setDeviceVisited(true);
    if (tab === "terminal") setConnectedKey(terminalKey);
    else if (connectedKey !== terminalKey) setConnectedKey(null);
  }, [tab, terminalKey, connectedKey]);

  const refreshConflict = () => {
    setPendingModeConfirm(null);
    setModeNotice(t("freehand.stale"));
    void workspaceQuery.refetch();
    void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
  };

  const updateMutation = useMutation({
    mutationFn: (patch: Parameters<typeof workspaceApi.update>[1]) =>
      workspaceApi.update(id, patch),
    onSuccess: (next) => {
      if (mountedRef.current) setModeNotice("");
      // 云沙箱工作区保留缓存中可能更新的运行态 sandbox 字段并触发详情失效，避免迟到 PUT 覆盖 SSE 状态。
      if (isWorkspaceSandbox(next)) {
        queryClient.setQueryData<Workspace>(
          workspaceQueryKeys.detail(next.id),
          (prev) => (prev ? { ...next, sandbox: prev.sandbox } : next),
        );
        void invalidateWorkspaceDetail(queryClient, next.id);
      } else {
        queryClient.setQueryData(workspaceQueryKeys.detail(next.id), next);
      }
      void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
    },
    onError: (caught) => {
      if (!mountedRef.current) return;
      if (caught instanceof ApiError && caught.code === 409) return refreshConflict();
      reportSettingsError(caught, t("detail.save_failed"));
    },
  });

  const applyPatch = (patch: Parameters<typeof workspaceApi.update>[1]) => {
    updateMutation.mutate({
      ...patch,
      expectedMode: workspace?.mode,
      expectedUpdatedAt: workspace?.updatedAt,
      expectedPolicyEpoch: workspace?.policyEpoch,
    });
  };

  if (workspaceQuery.isError && !workspace) {
    return (
      <div className="space-y-4">
        <p role="alert" className="text-sm text-destructive">
          {t(workspaceQuery.error instanceof ApiError && workspaceQuery.error.code === 404 ? "detail.not_found"
            : workspaceQuery.error instanceof ApiError && workspaceQuery.error.code === 403 ? "editor_state.permission_denied" : "detail.load_failed")}
        </p>
        <Button variant="outline" onClick={() => void workspaceQuery.refetch()}>{t("chat_panel.retry")}</Button>
        <Button asChild variant="outline">
          <Link to="/workspaces">{t("nav.title")}</Link>
        </Button>
      </div>
    );
  }

  if (!workspace) {
    return <p className="text-sm text-muted-foreground">{t("list.loading")}</p>;
  }

  // 损坏配置 fail-closed：服务端视为全部禁用，UI 显式受限 + 显式重置入口
  const enablementCorrupt =
    workspace.toolEnablementCorrupt === true || workspace.toolEnablement == null;
  const sshBadge = remoteHostBadgeText(workspace);
  const sandboxBadge = isSandbox
    ? t("sandbox.badge", { service: t(`sandbox.preset_${sandboxPresetKey(workspace)}`) })
    : null;
  const exposedMountRows = remoteEnabled
    ? EXPOSED_MOUNT_ROWS.filter((row) => row.target === "/tool_outputs")
    : EXPOSED_MOUNT_ROWS;

  const clearDeepLinkFile = () => {
    if (searchParams.has("file")) {
      setSearchParams((current) => {
        current.delete("file");
        return current;
      }, { replace: true });
    }
  };

  const invalidateSandboxWorkspace = async (targetId: string) => {
    await invalidateWorkspaceDetail(queryClient, targetId);
    await queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
  };

  const refreshAfterRemoteChange = async () => {
    clearDeepLinkFile();
    await invalidateWorkspaceDetail(queryClient, id);
    await queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
    await queryClient.invalidateQueries({ queryKey: workspaceRemoteStatusKey(id) });
  };

  const handleUnbindRemote = async () => {
    setUnbindingRemote(true);
    try {
      await workspaceApi.deleteWorkspaceRemote(workspace.id);
      toast.success(t("remote.unbind_done"));
      setUnbindRemoteOpen(false);
      await refreshAfterRemoteChange();
    } catch (error) {
      reportSettingsError(error, t("remote.unbind_failed"));
    } finally {
      setUnbindingRemote(false);
    }
  };

  const currentMode = workspaceMode(workspace);
  const modeConflict = workspace.modeConflict || workspace.hasConflictingModeFlags;
  const freehand = currentMode === "freehand";
  const command = freehandCommandPolicy(workspace);
  const tools = currentMode ? workspaceToolEnablementIds(currentMode).filter(id => id !== "subagent") : [];
  const paused = freehand || modeConflict || !currentMode;
  const currentCodemode = paused ? "off" : workspaceCodemodeMode(workspace);
  const currentCodemodeApproval = workspaceCodemodeApproval(workspace);

  const commitModePatch = async (
    patch: Parameters<typeof workspaceApi.update>[1],
    clearDeepLink: boolean,
  ) => {
    const targetId = workspace.id;
    try {
      const next = await workspaceApi.update(targetId, patch);
      if ((freehand || patch.mode === "freehand") && patch.mode && next.mode !== patch.mode) {
        if (mountedRef.current) {
          refreshConflict();
          setModeNotice(t("freehand.unsupported"));
        }
        return;
      }
      if (clearDeepLink && mountedRef.current) clearDeepLinkFile();
      if (isWorkspaceSandbox(next)) {
        queryClient.setQueryData<Workspace>(
          workspaceQueryKeys.detail(targetId),
          (prev) => (prev ? { ...next, sandbox: prev.sandbox } : next),
        );
        void invalidateWorkspaceDetail(queryClient, targetId);
      } else {
        queryClient.setQueryData(workspaceQueryKeys.detail(targetId), next);
      }
      void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
      if (mountedRef.current) setPendingModeConfirm(null);
    } catch (error) {
      if (!mountedRef.current) return;
      const conflict = parseModeChangeConflict(error);
      if (error instanceof ApiError && error.code === 409) {
        if (!conflict?.preflight.requiresConfirmation || patch.confirmModeChange) return refreshConflict();
        const latest = workspaceModeExpectations(workspace, conflict.preflight, patch.mode);
        if (typeof latest === "string" || latest.expectedPolicyEpoch !== patch.expectedPolicyEpoch) {
          return refreshConflict();
        }
        void workspaceQuery.refetch();
        setPendingModeConfirm({
          patch: { ...patch, confirmModeChange: true },
          preflight: conflict.preflight,
          clearDeepLink,
        });
        return;
      }
      setPendingModeConfirm(null);
      reportSettingsError(error, t("detail.save_failed"));
    }
  };

  const runModePreflightAndSubmit = async (
    patch: Parameters<typeof workspaceApi.modeChangePreflight>[1],
    clearDeepLink: boolean,
  ) => {
    setModePreflighting(true);
    setModeNotice("");
    try {
      const preflight = await workspaceApi.modeChangePreflight(workspace.id, patch);
      const expectations = workspaceModeExpectations(workspace, preflight, patch.mode);
      if (expectations === "stale") return refreshConflict();
      if (expectations === "unsupported") {
        setModeNotice(t("freehand.unsupported"));
        return;
      }
      const checkedPatch = { ...patch, ...expectations };
      if (preflight.requiresConfirmation) {
        setPendingModeConfirm({
          patch: { ...checkedPatch, confirmModeChange: true },
          preflight,
          clearDeepLink,
        });
        return;
      }
      await commitModePatch({ ...checkedPatch, confirmModeChange: false }, clearDeepLink);
    } catch (error) {
      if (error instanceof ApiError && error.code === 409) return refreshConflict();
      if (patch.mode === "freehand" && error instanceof ApiError && error.code === 400) {
        setModeNotice(t("freehand.unsupported"));
        return;
      }
      reportSettingsError(error, t("detail.save_failed"));
    } finally {
      setModePreflighting(false);
    }
  };

  const handleWorkspaceModeSelect = (nextMode: WorkspaceMode) => {
    if ((!modeConflict && nextMode === currentMode) || modePreflighting) return;
    requestWorkspaceEditorLeave(() => {
      void runModePreflightAndSubmit({ mode: workspaceApiMode(nextMode) }, true);
    });
  };

  const handleCodemodeSelect = (nextCodemode: CodemodeMode) => {
    if (nextCodemode === currentCodemode || modePreflighting) return;
    void runModePreflightAndSubmit({ codemodeMode: nextCodemode }, false);
  };

  const modeSelector = (
    <div className="@container space-y-2" aria-busy={modePreflighting}>
      <h2 className="text-sm font-medium">{t("detail.workspace_mode")}</h2>
      {modeConflict && <p role="alert" className="text-sm text-destructive">{t("freehand.repair")}</p>}
      {currentMode ? (
        <div role="group" aria-label={t("detail.workspace_mode")}
          className="rk-segments grid grid-cols-2 gap-0.5 p-0.5 @min-[23rem]:grid-cols-4">
          {WORKSPACE_MODES.map(mode => (
            <button key={mode} type="button" aria-pressed={!modeConflict && mode === currentMode}
              aria-describedby={mode === "freehand" && remoteEnabled ? "freehand-ssh" : undefined}
              className="min-h-9 rounded px-1 py-1.5 text-sm text-muted-foreground aria-pressed:bg-background aria-pressed:text-foreground aria-pressed:shadow-sm focus-visible:ring-2 focus-visible:ring-ring"
              disabled={modePreflighting || updateMutation.isPending}
              onClick={() => handleWorkspaceModeSelect(mode)}>
              {t(`detail.mode_short.${mode}`)}
            </button>
          ))}
        </div>
      ) : <p role="alert" className="text-sm text-destructive">{t("freehand.unknown")}</p>}
      {currentMode && !modeConflict && <p className="text-xs text-muted-foreground" aria-live="polite">{t(`list.mode_desc.${currentMode}`)}</p>}
      {remoteEnabled && <p id="freehand-ssh" className="text-xs">{t("freehand.ssh")}</p>}
      {currentMode && <p className="text-xs text-muted-foreground">{t("freehand.terminal")}</p>}
      {modeNotice && <p role="alert" className="text-sm text-destructive">{modeNotice}</p>}
    </div>
  );

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-3">
      {(workspaceQuery.isRefetchError || workspaceQuery.isPaused) && (
        <div role="alert" className="flex shrink-0 items-center gap-2 text-sm text-destructive">
          <span>{t("detail.refresh_failed")}</span>
          <Button type="button" variant="outline" size="sm" disabled={workspaceQuery.isFetching && !workspaceQuery.isPaused}
            onClick={() => void workspaceQuery.refetch()}>
            {t("detail.refresh")}
          </Button>
        </div>
      )}
      <div className="flex shrink-0 flex-wrap items-center justify-between gap-2">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <h1 className="text-lg font-semibold [overflow-wrap:anywhere]">{workspace.name}</h1>
            <Badge variant={sandboxBadge || sshBadge || workspace.shellStatus === "READY" ? "default" : "secondary"}>
              {sandboxBadge ?? sshBadge ?? t(`status.${workspace.shellStatus}`)}
            </Badge>
            {isSandbox && workspace.sandbox?.needsConfiguration ? (
              <Badge variant="destructive">{t("sandbox.badge_needs_config")}</Badge>
            ) : null}
            {!currentMode || modeConflict || currentMode === "normal" ? null : (
              <Badge variant="outline">{t(`list.mode_badge.${currentMode}`)}</Badge>
            )}
            {currentCodemode !== "off" ? (
              <Badge variant="secondary">{t(`codemode.badge.${currentCodemode}`)}</Badge>
            ) : null}
          </div>
        </div>
        <SettingsSegmented
          value={tab}
          onChange={next => next !== tab && requestWorkspaceEditorLeave(() => {
            recordPaneScroll(tab, paneRefFor(tab).current);
            setSearchParams(current => {
              current.set("tab", next);
              current.delete("file");
              return current;
            }, { replace: true });
          })}
          options={[
            { value: "files", label: t("detail.files") },
            ...(isSandbox ? [] : [{ value: "terminal" as const, label: t("detail.terminal") }]),
            ...(remoteEnabled ? [] : [{ value: "device" as const, label: t("detail.device") }]),
            { value: "settings", label: t("detail.settings") },
          ]}
        />
      </div>

      {(modeConflict || !currentMode) && <div className="shrink-0">{modeSelector}</div>}
      {/* Preserve unsaved role drafts while suspending the hidden settings panels' subscriptions. */}
      {(tab === "settings" || settingsVisited) && (
        <React.Activity mode={tab === "settings" ? "visible" : "hidden"}>
          <div
            ref={settingsPaneRef}
            data-workspace-tab-pane="settings"
            onScroll={(e) => recordPaneScroll("settings", e.currentTarget)}
            className="rk-workspace-config min-h-0 flex-1 space-y-3 overflow-y-auto"
          >
            <p className="font-mono text-xs text-muted-foreground">{workspace.id}</p>
            {isSandbox ? (
              <WorkspaceSandboxCard
                workspaceId={workspace.id}
                sandbox={workspace.sandbox}
                onEdit={() => setSandboxDialogOpen(true)}
                onChanged={invalidateSandboxWorkspace}
              />
            ) : null}
            {remoteEnabled ? null : <WorkspaceRootfsInstall workspace={workspace} />}
            {isSandbox ? null : <WorkspaceRuntimeModeCard workspace={workspace} />}

            {remoteEnabled ? null : (
              <WorkspaceEnvSetupPanel
                mode={isWorkspaceSharedRuntime(workspace) ? "shared" : "workspace"}
                workspaceId={workspace.id}
                ready={isWorkspaceShellReady(workspace)}
              />
            )}

            {isSandbox ? null : (
              <div className="space-y-3 rounded-xl border p-3" data-testid="workspace-remote-card">
                <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
                  <div className="min-w-0 space-y-1">
                    <h2 className="text-sm font-medium">{t("remote.card_title")}</h2>
                    <p className="break-all text-xs text-muted-foreground">
                      {isSsh && workspace.remote
                        ? t("remote.card_desc_connected", {
                            username: workspace.remote.username,
                            host: workspace.remote.host,
                            port: workspace.remote.port,
                            path: workspace.remote.remotePath,
                          })
                        : t("remote.card_desc_unconnected")}
                    </p>
                  </div>
                  <div className="flex shrink-0 flex-wrap items-center gap-2">
                    <Button
                      type="button"
                      size="sm"
                      variant={isSsh ? "outline" : "default"}
                      onClick={() => setRemoteDialogOpen(true)}
                      data-testid="workspace-remote-edit-btn"
                    >
                      {isSsh ? t("remote.edit_btn") : t("remote.connect_btn")}
                    </Button>
                    {isSsh ? (
                      <Button
                        type="button"
                        size="sm"
                        variant="ghost"
                        onClick={() => setUnbindRemoteOpen(true)}
                        data-testid="workspace-remote-unbind-btn"
                      >
                        {t("remote.unbind_btn")}
                      </Button>
                    ) : null}
                  </div>
                </div>
                <WorkspaceLocalTransfer
                  workspaceId={workspace.id}
                  workspaceName={workspace.name}
                  remoteEnabled={isSsh}
                  showLinuxHint={!isWorkspaceShellReady(workspace)}
                  onChanged={refreshAfterRemoteChange}
                  onOpenLanSync={() => setSyncTarget(workspace.id)}
                />
              </div>
            )}

            {!remoteEnabled ? (
              <WorkspaceLanSync
                workspaceId={workspace.id}
                ref={syncTarget === workspace.id ? node => {
                  if (node) {
                    node.scrollIntoView({ block: "center" });
                    setSyncTarget(null);
                  }
                } : undefined}
              />
            ) : null}

            <div className="space-y-4 rounded-xl border p-3" data-testid="workspace-mode-card">
              {!isSandbox && !modeConflict && currentMode && modeSelector}
              {freehand && !modeConflict && (
                <div className="space-y-1 border-t pt-2">
                  <p className="text-sm font-medium wrap-anywhere">
                    {sshBadge ?? t("freehand.phone")}
                  </p>
                  {!isWorkspaceShellReady(workspace) && !remoteEnabled &&
                    <p className="text-xs">{t("freehand.needs_linux")}</p>}
                  {enablementCorrupt ? (
                    <div className="space-y-2">
                      <p className="text-xs text-destructive">{t("detail.tool_enablement_corrupt")}</p>
                      <Button type="button" variant="outline" size="sm" onClick={() => setResetEnablementOpen(true)}>
                        {t("detail.tool_enablement_reset")}
                      </Button>
                    </div>
                  ) : (
                    <SettingsSwitchRow label={t("freehand.command")} checked={command.enabled}
                      disabled={updateMutation.isPending || modePreflighting}
                      onCheckedChange={checked => applyPatch({ toolEnablement: { bash: checked, workspace_shell: checked } })} />
                  )}
                  <SettingsSwitchRow label={t("freehand.ask")} checked={command.needsApproval}
                    disabled={updateMutation.isPending || modePreflighting}
                    onCheckedChange={checked => applyPatch({ toolApprovals: { bash: checked, workspace_shell: checked } })} />
                  <p className="text-xs text-muted-foreground">{t("freehand.shared")}</p>
                  <SettingsSwitchRow label={t("freehand.context_editing")} checked={contextEditing}
                    onCheckedChange={checked => {
                      void queueSetting("tool-execution", () => updateToolExecution({ freehandContextEditing: checked }))
                        .catch(error => reportSettingsError(error, t("detail.save_failed")));
                    }} />
                  <p className="text-xs text-muted-foreground">{t("freehand.context_editing_hint")}</p>
                  <SettingsSwitchRow label={t("freehand.context_usage")} checked={contextUsage}
                    onCheckedChange={checked => {
                      void queueSetting("tool-execution", () => updateToolExecution({ freehandContextUsage: checked }))
                        .catch(error => reportSettingsError(error, t("detail.save_failed")));
                    }} />
                  <p className="text-xs text-muted-foreground">{t("freehand.context_usage_hint")}</p>
                  <p className="text-xs text-muted-foreground">{t("freehand.paused")}</p>
                </div>
              )}


              {!paused && (
                <div className="space-y-3 border-t pt-3" data-testid="workspace-codemode-section">
                  <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
                    <div className="space-y-0.5">
                      <h2 className="text-sm font-medium">{t("codemode.title")}</h2>
                      <p className="text-xs text-muted-foreground">{t(`codemode.mode_desc.${currentCodemode}`)}</p>
                    </div>
                    <SettingsSegmented
                      value={currentCodemode}
                      onChange={(next) => handleCodemodeSelect(next as CodemodeMode)}
                      options={[
                        { value: "off", label: t("codemode.mode_short.off") },
                        { value: "hybrid", label: t("codemode.mode_short.hybrid") },
                        { value: "only", label: t("codemode.mode_short.only") },
                      ]}
                    />
                  </div>


                  {currentCodemode !== "off" ? (
                    <button
                      type="button"
                      onClick={() => setCodemodeApprovalOpen(true)}
                      data-testid="codemode-approval-row"
                      className="flex w-full items-center justify-between gap-3 rounded-lg border px-3 py-2 text-left transition-colors hover:bg-muted/40"
                    >
                      <div className="min-w-0 space-y-0.5">
                        <p className="text-sm font-medium">{t("codemode.approval_title")}</p>
                        <p className="text-xs text-muted-foreground">
                          {t(`codemode.approval_desc.${currentCodemodeApproval}`)}
                        </p>
                      </div>
                      <Badge variant="outline" className="shrink-0">
                        {t(`codemode.approval_label.${currentCodemodeApproval}`)}
                      </Badge>
                    </button>
                  ) : null}
                </div>
              )}
            </div>

            {!paused && (
              <div className="space-y-3 rounded-xl border p-3">
                <div className="flex items-center justify-between gap-3">
                  <div className="space-y-1">
                    <h2 className="text-sm font-medium">{t("detail.first_message_snapshot")}</h2>
                    <p className="text-xs text-muted-foreground">{t("detail.first_message_snapshot_desc")}</p>
                  </div>
                  <Switch
                    aria-label={t("detail.first_message_snapshot")}
                    checked={workspace.firstMessageFileSnapshot === true}
                    onCheckedChange={(checked) => {
                      applyPatch({ firstMessageFileSnapshot: checked });
                    }}
                  />
                </div>
                {workspace.firstMessageFileSnapshot === true ? (
                  <div className="flex items-center justify-between gap-3" data-testid="snapshot-depth">
                    <div className="space-y-1">
                      <h3 className="text-sm">{t("detail.first_message_snapshot_depth")}</h3>
                      <p className="text-xs text-muted-foreground">{t("detail.first_message_snapshot_depth_desc")}</p>
                    </div>
                    <Select
                      value={String(workspace.firstMessageFileSnapshotDepth ?? 1)}
                      onValueChange={(value) => {
                        applyPatch({ firstMessageFileSnapshotDepth: Number(value) });
                      }}
                    >
                      <SelectTrigger className="w-28 shrink-0" aria-label={t("detail.first_message_snapshot_depth")}>
                        <SelectValue />
                      </SelectTrigger>
                      <SelectContent>
                        {WORKSPACE_SNAPSHOT_DEPTHS.map((depth) => (
                          <SelectItem key={depth} value={String(depth)}>
                            {t("detail.first_message_snapshot_depth_value", { count: depth })}
                          </SelectItem>
                        ))}
                      </SelectContent>
                    </Select>
                  </div>
                ) : null}
              </div>
            )}
            {remoteEnabled ? null : (
              <div className="space-y-3 rounded-xl border p-3">
                <div className="flex items-center justify-between gap-3">
                  <div className="space-y-1">
                    <h2 className="text-sm font-medium">{t("detail.compatibility_mode")}</h2>
                    <p className="text-xs text-muted-foreground">{t("detail.compatibility_mode_desc")}</p>
                  </div>
                  <Switch
                    aria-label={t("detail.compatibility_mode")}
                    checked={workspace.shellCompatibilityMode === true}
                    onCheckedChange={(checked) => {
                      applyPatch({ shellCompatibilityMode: checked });
                    }}
                  />
                </div>
              </div>
            )}

            <React.Activity mode={paused ? "hidden" : "visible"}>
              <details className="space-y-3 rounded-xl border p-3">
                <summary className="cursor-pointer text-sm font-medium">{t("detail.subagent")}</summary>
                <p className="text-xs text-muted-foreground">{t("detail.subagent_desc")}</p>
                <Button asChild variant="outline" size="sm">
                  <Link to="/settings/assistants">{t("dispatch.manage")}</Link>
                </Button>
                <div className="space-y-3">
                  <div className="space-y-3 rounded-xl border p-3">
                    {WORKSPACE_TOOL_ENABLEMENT_UI_ENABLED && !enablementCorrupt ?
                      <SettingsSwitchRow label={t("detail.tool_names.subagent")}
                        checked={workspace.toolEnablement?.subagent !== false}
                        onCheckedChange={(checked) => {
                          if (!checked || window.confirm(t("dispatch.shared_resource_confirm"))) {
                            applyPatch({ toolEnablement: { subagent: checked } });
                          }
                        }}
                      /> : null}
                    <SettingsSwitchRow label={t("dispatch.resource_approval")}
                      checked={workspaceToolNeedsApproval("subagent", workspace.toolApprovals, remoteEnabled)}
                      onCheckedChange={(checked) => {
                        if (checked || window.confirm(t("dispatch.approval_confirm"))) {
                          applyPatch({ toolApprovals: { subagent: checked } });
                        }
                      }}
                    />
                    <ModelField label={t("detail.subagent_model")} choice={{ modelId: workspace.subagentModelId }}
                      follow={t("detail.subagent_parent_model")} modelOnly need="tools" allow={m => toolModels.some(o => o.value === m.id)}
                      onChange={({ modelId }) => { applyPatch({ subagentModelId: modelId }); }} />
                    <p className="text-xs text-muted-foreground">{t("detail.subagent_model_desc")}</p>
                    <SettingsSwitchRow
                      label={t("detail.subagent_allow_context")}
                      checked={workspace.subagentAllowContext === true}
                      onCheckedChange={(checked) => {
                        applyPatch({ subagentAllowContext: checked });
                      }}
                    />
                    <p className="text-xs text-muted-foreground">{t("detail.subagent_allow_context_desc")}</p>
                  </div>

                  <LazyBoundary fallback={<LazyLoadingFallback />}>
                    <WorkspaceSubagentLibrary key={`library-${workspace.id}`} workspaceId={workspace.id} />
                    <WorkspaceSubagentPresets
                      key={workspace.id}
                      workspaceId={workspace.id}
                      workspaceAllowsContext={workspace.subagentAllowContext === true}
                      workspaceModelId={workspace.subagentModelId}
                    />
                  </LazyBoundary>
                </div>
              </details>

              <div className="space-y-3 rounded-xl border p-3">
                <div>
                  <h2 className="text-sm font-medium">{t("detail.mounts")}</h2>
                  <p className="text-xs text-muted-foreground">{t("detail.mounts_desc")}</p>
                </div>
                <div className="divide-y overflow-hidden rounded-xl border">
                  {exposedMountRows.map(({ field, target, toPatch }) => (
                    <div
                      key={target}
                      className="flex items-center justify-between gap-3 px-3 py-2"
                    >
                      <div className="min-w-0 space-y-0.5">
                        <p className="font-mono text-sm">{target}</p>
                        <p className="text-xs text-muted-foreground">{t(`detail.mount_desc.${field}`)}</p>
                      </div>
                      <Switch
                        aria-label={target}
                        checked={workspace[field] === true}
                        onCheckedChange={(checked) => {
                          applyPatch(toPatch(checked));
                        }}
                      />
                    </div>
                  ))}
                </div>
              </div>

              {WORKSPACE_TOOL_ENABLEMENT_UI_ENABLED ? (
                <div className="space-y-3 rounded-xl border p-3">
                  <div>
                    <h2 className="text-sm font-medium">{t("detail.tool_enablement")}</h2>
                    <p className="text-xs text-muted-foreground">{t("detail.tool_enablement_desc")}</p>
                  </div>
                  {enablementCorrupt ? (
                    <div className="space-y-3">
                      <p className="text-xs text-destructive">
                        {t("detail.tool_enablement_corrupt")}
                      </p>
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        onClick={() => setResetEnablementOpen(true)}
                      >
                        {t("detail.tool_enablement_reset")}
                      </Button>
                    </div>
                  ) : (
                    <div className="divide-y overflow-hidden rounded-xl border">
                      {tools.map((toolId) => {
                        const enabled = workspace.toolEnablement?.[toolId] ?? true;
                        // 显示 Override 后的当前 wire 名（未 Override 时 = 稳定 ID 本身）
                        const wireName = resolveWorkspaceToolWireName(toolId, toolOverrides);
                        return (
                          <div
                            key={toolId}
                            className="flex items-center justify-between gap-3 px-3 py-2"
                          >
                            <div className="min-w-0 space-y-0.5">
                              <p className="text-sm">{t(`detail.tool_names.${toolId}`)}</p>
                              <p className="truncate font-mono text-xs text-muted-foreground">
                                {wireName}
                              </p>
                            </div>
                            <Switch
                              aria-label={t(`detail.tool_names.${toolId}`)}
                              checked={enabled}
                              onCheckedChange={(next) => {
                                applyPatch({ toolEnablement: { [toolId]: next } });
                              }}
                            />
                          </div>
                        );
                      })}
                    </div>
                  )}
                </div>
              ) : null}

              <div className="space-y-3 rounded-xl border p-3">
                <div>
                  <h2 className="text-sm font-medium">{t("detail.tool_approval")}</h2>
                  <p className="text-xs text-muted-foreground">{t("detail.tool_approval_desc")}</p>
                  {isSandbox ? (
                    <p className="mt-1 text-xs text-muted-foreground">{t("sandbox.approval_hint")}</p>
                  ) : remoteEnabled ? (
                    <p className="mt-1 text-xs text-muted-foreground">{t("remote.shell_approval_hint")}</p>
                  ) : null}
                </div>
                {currentCodemode !== "off" ? (
                  <button
                    type="button"
                    onClick={() => setCodemodeApprovalOpen(true)}
                    data-testid="codemode-approval-banner"
                    className="flex w-full items-center justify-between gap-2 rounded-lg border bg-muted/40 px-3 py-2 text-left text-xs transition-colors hover:bg-muted/70"
                  >
                    <span className="text-muted-foreground">
                      {t(`codemode.approval_banner.${currentCodemodeApproval}`)}
                    </span>
                    <span className="shrink-0 font-medium text-primary">
                      {t("codemode.approval_configure")}
                    </span>
                  </button>
                ) : null}
                <div className="divide-y overflow-hidden rounded-xl border">
                  {tools.map((toolName) => {
                    const checked = workspaceToolNeedsApproval(toolName, workspace.toolApprovals, remoteEnabled);
                    return (
                      <div
                        key={toolName}
                        className="flex items-center justify-between gap-3 px-3 py-2"
                      >
                        <div className="min-w-0 space-y-0.5">
                          <p className="text-sm">{t(`detail.tool_names.${toolName}`)}</p>
                          <p className="truncate font-mono text-xs text-muted-foreground">{toolName}</p>
                        </div>
                        <Switch
                          aria-label={t(`detail.tool_names.${toolName}`)}
                          checked={checked}
                          onCheckedChange={(next) => {
                            applyPatch({ toolApprovals: { [toolName]: next } });
                          }}
                        />
                      </div>
                    );
                  })}
                </div>
              </div>
            </React.Activity>
          </div>
        </React.Activity>
      )}

      {(tab === "files" || filesVisited) && (
        <React.Activity mode={tab === "files" ? "visible" : "hidden"}>
          <div
            ref={filesPaneRef}
            data-workspace-tab-pane="files"
            onScroll={(e) => recordPaneScroll("files", e.currentTarget)}
            className="min-h-0 flex-1 overflow-y-auto"
          >
            {isSandbox && workspace.sandbox?.needsConfiguration ? (
              <div className="flex flex-col items-center justify-center gap-3 rounded-xl border border-dashed px-4 py-12 text-center">
                <p className="max-w-md text-sm text-destructive">{t("sandbox.needs_config_notice")}</p>
                <Button type="button" size="sm" onClick={() => setSandboxDialogOpen(true)}>
                  {t("sandbox.edit_btn")}
                </Button>
              </div>
            ) : isSandbox && workspace.sandbox?.status === "LOST" ? (
              <div className="flex flex-col items-center justify-center gap-3 rounded-xl border border-dashed px-4 py-12 text-center">
                <p className="max-w-md text-sm text-destructive">{t("sandbox.lost_files_notice")}</p>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={() =>
                    setSearchParams((current) => {
                      current.set("tab", "settings");
                      return current;
                    }, { replace: true })
                  }
                >
                  {t("detail.settings")}
                </Button>
              </div>
            ) : isSandbox && workspace.sandbox?.status === "PAUSED" && !sandboxWakeConfirmed ? (
              <div className="flex flex-col items-center justify-center gap-3 rounded-xl border border-dashed px-4 py-12 text-center">
                <p className="max-w-md text-sm text-muted-foreground">{t("sandbox.paused_files_notice")}</p>
                <Button type="button" size="sm" onClick={() => setSandboxWakeConfirmed(true)}>
                  {t("sandbox.paused_wake_action")}
                </Button>
              </div>
            ) : (
              <LazyBoundary resetKey={`files:${workspace.id}`} fallback={<LazyLoadingFallback />}>
                <WorkspaceFileBrowser
                  workspaceId={workspace.id}
                  remoteEnabled={remoteEnabled}
                  isSandbox={isSandbox}
                  sandboxWakeAllowed={sandboxWakeConfirmed}
                  onRequestSandboxWake={() => setSandboxWakeConfirmed(true)}
                  onOpenSandboxSettings={() =>
                    setSearchParams((current) => {
                      current.set("tab", "settings");
                      return current;
                    }, { replace: true })
                  }
                  topologyKey={workspaceFileBrowserKey(workspace)}
                  linuxTopologyKey={workspaceLinuxBrowserKey(workspace)}
                  shellReady={isWorkspaceShellReady(workspace)}
                  isSharedRuntime={isWorkspaceSharedRuntime(workspace)}
                  initialFile={searchParams.get("file")}
                  scrollContainerRef={filesPaneRef}
                  onInitialFileClosed={() =>
                    setSearchParams((current) => {
                      current.delete("tab");
                      current.delete("file");
                      return current;
                    })
                  }
                />
              </LazyBoundary>
            )}
          </div>
        </React.Activity>
      )}
      {!remoteEnabled && (tab === "device" || deviceVisited) && (
        <React.Activity mode={tab === "device" ? "visible" : "hidden"}>
          <div
            ref={devicePaneRef}
            data-workspace-tab-pane="device"
            onScroll={(e) => recordPaneScroll("device", e.currentTarget)}
            className="min-h-0 flex-1 overflow-y-auto"
          >
            <LazyBoundary resetKey={`device:${workspace.id}`} fallback={<LazyLoadingFallback />}>
              <WorkspaceDevicePanel workspaceId={workspace.id} scrollContainerRef={devicePaneRef} />
            </LazyBoundary>
          </div>
        </React.Activity>
      )}

      {!isSandbox && (tab === "terminal" || (terminalKey && terminalKey === connectedKey)) && (
        <div
          ref={terminalPaneRef}
          data-workspace-tab-pane="terminal"
          hidden={tab !== "terminal"}
          onScroll={(e) => recordPaneScroll("terminal", e.currentTarget)}
          className="min-h-0 flex-1 overflow-y-auto"
        >
          <LazyBoundary resetKey={terminalKey ?? undefined} fallback={<LazyLoadingFallback />}>
            <WorkspaceTerminal
              key={terminalKey}
              workspaceId={workspace.id}
              ready={isWorkspaceTerminalSupported(workspace)}
              notReadyAction={remoteEnabled ? undefined : <WorkspaceRootfsInstall workspace={workspace} className="text-left" />}
            />
          </LazyBoundary>
        </div>
      )}

      <Dialog open={resetEnablementOpen} onOpenChange={setResetEnablementOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("detail.tool_enablement_reset")}</DialogTitle>
            <DialogDescription>
              {t("detail.tool_enablement_reset_confirm")}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              onClick={() => setResetEnablementOpen(false)}
            >
              {t("files.cancel")}
            </Button>
            <Button
              type="button"
              disabled={updateMutation.isPending}
              onClick={() => {
                updateMutation.mutate(
                  { resetToolEnablement: true },
                  {
                    onSuccess: () => setResetEnablementOpen(false),
                  },
                );
              }}
            >
              {t("files.confirm")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
      {isSandbox ? (
        sandboxDialogOpen ? (
          <LazyBoundary>
            <WorkspaceSandboxDialog
              open={sandboxDialogOpen}
              onOpenChange={setSandboxDialogOpen}
              workspaceId={workspace.id}
              initialSandbox={workspace.sandbox}
              onSubmit={async (payload) => {
                const targetId = workspace.id;
                await workspaceApi.saveWorkspaceSandbox(targetId, payload);
                await invalidateSandboxWorkspace(targetId);
                if (mountedRef.current) {
                  clearDeepLinkFile();
                  toast.success(t("sandbox.saved"));
                }
              }}
            />
          </LazyBoundary>
        ) : null
      ) : remoteDialogOpen ? (
        <LazyBoundary>
          <WorkspaceRemoteDialog
            open={remoteDialogOpen}
            onOpenChange={setRemoteDialogOpen}
            workspaceId={workspace.id}
            initialRemote={workspace.remote}
            remoteEnabled={isSsh}
            notice={[
              !isSsh && remoteStatus.data?.localFiles && t("local_transfer.local_files_notice"),
              freehand && t("freehand.ssh"),
            ].filter(Boolean).join(" ")}
            onSubmit={async (payload) => {
              await workspaceApi.saveWorkspaceRemote(workspace.id, payload);
              toast.success(t("remote.saved"));
              await refreshAfterRemoteChange();
            }}
            onUnbind={handleUnbindRemote}
          />
        </LazyBoundary>
      ) : null}

      <Dialog open={codemodeApprovalOpen && !paused} onOpenChange={setCodemodeApprovalOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("codemode.approval_title")}</DialogTitle>
            <DialogDescription>{t("codemode.approval_dialog_desc")}</DialogDescription>
          </DialogHeader>
          <div className="divide-y rounded-lg border" role="radiogroup">
            {(["follow_tools", "always", "never"] as const).map((policy: CodemodeApprovalPolicy) => (
              <label
                key={policy}
                className="flex cursor-pointer items-start gap-3 px-3 py-2.5 text-sm hover:bg-muted/40"
              >
                <input
                  type="radio"
                  name="codemode-approval-policy"
                  className="mt-1"
                  checked={currentCodemodeApproval === policy}
                  onChange={() => {
                    applyPatch({ codemodeApproval: policy });
                    setCodemodeApprovalOpen(false);
                  }}
                />
                <span>
                  <span className="block font-medium">{t(`codemode.approval_label.${policy}`)}</span>
                  <span className="mt-0.5 block text-xs text-muted-foreground">
                    {t(`codemode.approval_desc.${policy}`)}
                  </span>
                </span>
              </label>
            ))}
          </div>
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => setCodemodeApprovalOpen(false)}>
              {t("files.cancel")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog
        open={pendingModeConfirm != null}
        onOpenChange={(open) => {
          if (!open) setPendingModeConfirm(null);
        }}
      >
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("codemode.mode_confirm_title")}</DialogTitle>
            <DialogDescription>
              <span className="block space-y-1">
                {pendingModeConfirm?.patch.mode && (
                  <span className="block">{t("freehand.terminal")}</span>
                )}
                {pendingModeConfirm?.patch.mode === "freehand" && remoteEnabled && (
                  <span className="block">{t("freehand.ssh")}</span>
                )}
                {pendingModeConfirm?.preflight.hasActiveModelExecution ? (
                  <span className="block">{t("codemode.mode_confirm_active_model")}</span>
                ) : null}
                {pendingModeConfirm?.preflight.hasActiveCliGeneration ? (
                  <span className="block">{t("codemode.mode_confirm_active_cli")}</span>
                ) : null}
              </span>
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => setPendingModeConfirm(null)}>
              {t("freehand.keep")}
            </Button>
            <Button
              type="button"
              disabled={modePreflighting}
              onClick={() => {
                if (!pendingModeConfirm) return;
                setModePreflighting(true);
                void commitModePatch(pendingModeConfirm.patch, pendingModeConfirm.clearDeepLink)
                  .finally(() => setModePreflighting(false));
              }}
            >
              {t(pendingModeConfirm?.preflight.hasActiveModelExecution || pendingModeConfirm?.preflight.hasActiveCliGeneration
                ? "freehand.stop_switch" : "freehand.switch")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <ConfirmDeleteDialog
        open={unbindRemoteOpen}
        onOpenChange={setUnbindRemoteOpen}
        title={t("remote.unbind_title")}
        description={t("remote.unbind_desc")}
        loading={unbindingRemote}
        onConfirm={handleUnbindRemote}
      />
    </div>
  );
}
