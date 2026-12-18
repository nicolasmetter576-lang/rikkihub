import { requestWorkspaceEditorLeave } from "@overlay/components/workspace/use-workspace-editor-session";
import * as React from "react";

import { Link, useParams, useSearchParams } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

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
  SettingsSelectField,
  SettingsSwitchRow,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { WorkspaceBook } from "@overlay/components/workspace/workspace-book";
import { WorkspaceDevicePanel } from "@overlay/components/workspace/workspace-device-panel";
import { WorkspaceRemoteDialog } from "@overlay/components/workspace/workspace-remote-dialog";
import {
  WorkspaceLocalTransfer,
  useWorkspaceRemoteStatus,
  workspaceRemoteStatusKey,
} from "@overlay/components/workspace/workspace-local-transfer";
import { WorkspaceLanSync } from "@overlay/components/workspace/workspace-lansync";
import { WorkspaceSubagentPresets } from "@overlay/components/workspace/workspace-subagent-presets";
import { WorkspaceSubagentLibrary } from "@overlay/components/workspace/workspace-subagent-library";
import { WorkspaceFileBrowser } from "@overlay/components/workspace/workspace-file-browser";
import { WorkspaceTerminal } from "@overlay/components/workspace/workspace-terminal";
import { WorkspaceRootfsInstall } from "@overlay/components/workspace/workspace-rootfs-install";
import {
  WorkspaceEnvSetupPanel,
  WorkspaceRuntimeModeCard,
} from "@overlay/components/workspace/workspace-shared-runtime";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "~/components/ui/select";

import { bookQueryKey } from "@overlay/lib/book";
import {
  WORKSPACE_TOOL_ENABLEMENT_UI_ENABLED,
  isWorkspaceSharedRuntime,
  isWorkspaceShellReady,
  parseModeChangeConflict,
  remoteHostBadgeText,
  resolveWorkspaceToolWireName,
  workspaceApi,
  workspaceApiMode,
  workspaceCodemodeApproval,
  workspaceCodemodeMode,
  workspaceFileBrowserKey,
  workspaceLinuxBrowserKey,
  workspaceMode,
  workspaceQueryKeys,
  workspaceToolEnablementIds,
  workspaceToolNeedsApproval,
} from "@overlay/lib/workspace";
import type {
  CodemodeApprovalPolicy,
  CodemodeMode,
  WorkspaceMode,
  WorkspaceModeChangePreflightResponse,
} from "@overlay/types/workspace";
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
  const requestedTab = searchParams.get("tab");
  const [resetEnablementOpen, setResetEnablementOpen] = React.useState(false);
  const [remoteDialogOpen, setRemoteDialogOpen] = React.useState(false);
  const [unbindRemoteOpen, setUnbindRemoteOpen] = React.useState(false);
  const [unbindingRemote, setUnbindingRemote] = React.useState(false);
  const remoteStatus = useWorkspaceRemoteStatus(id);
  const [codemodeApprovalOpen, setCodemodeApprovalOpen] = React.useState(false);
  const [pendingModeConfirm, setPendingModeConfirm] = React.useState<{
    patch: Parameters<typeof workspaceApi.update>[1];
    preflight: WorkspaceModeChangePreflightResponse;
    clearDeepLink: boolean;
  } | null>(null);
  const [modePreflighting, setModePreflighting] = React.useState(false);
  const toolOverrides = useSettingsStore((state) => state.settings?.toolOverrides);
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
  const workspaceQuery = useQuery({
    queryKey: workspaceQueryKeys.detail(id),
    queryFn: () => workspaceApi.get(id),
    enabled: id.length > 0,
    refetchInterval: (query) =>
      query.state.data?.shellStatus === "INSTALLING" ? 2000 : false,
  });
  const workspace = workspaceQuery.data ?? null;
  const remoteEnabled = workspace?.remoteEnabled === true;
  const defaultTab = workspace?.bookMode && !searchParams.has("file") ? "book" : "files";
  const tab =
    (requestedTab === "book" && workspace?.bookMode) ||
    requestedTab === "files" ||
    requestedTab === "terminal" ||
    requestedTab === "settings" ||
    (requestedTab === "device" && !remoteEnabled)
      ? requestedTab
      : defaultTab;

  const terminalKey = workspace && isWorkspaceShellReady(workspace)
    ? workspaceLinuxBrowserKey(workspace) + (remoteEnabled ? workspaceFileBrowserKey(workspace) : "")
    : null;
  const [settingsVisited, setSettingsVisited] = React.useState(false);
  const [syncTarget, setSyncTarget] = React.useState<string | null>(null);
  const [connectedKey, setConnectedKey] = React.useState<string | null>(null);
  React.useEffect(() => {
    if (tab === "settings") setSettingsVisited(true);
    if (tab === "terminal") setConnectedKey(terminalKey);
    else if (connectedKey !== terminalKey) setConnectedKey(null);
  }, [tab, terminalKey, connectedKey]);

  const updateMutation = useMutation({
    mutationFn: (patch: Parameters<typeof workspaceApi.update>[1]) =>
      workspaceApi.update(id, patch),
    onSuccess: (next) => {
      // 响应即最新实体：直接回填 detail 缓存，并失效列表（名称/状态可能变化）
      queryClient.setQueryData(workspaceQueryKeys.detail(id), next);
      void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
    },
    onError: (caught) => {
      reportSettingsError(caught, t("detail.save_failed"));
    },
  });

  const applyPatch = (patch: Parameters<typeof workspaceApi.update>[1]) => {
    updateMutation.mutate(patch);
  };

  if (workspaceQuery.isError && !workspace) {
    return (
      <div className="space-y-4">
        <p className="text-sm text-muted-foreground">{t("detail.not_found")}</p>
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

  const refreshAfterRemoteChange = async () => {
    clearDeepLinkFile();
    await queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.detail(id) });
    await queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
    await queryClient.invalidateQueries({ queryKey: bookQueryKey(id) });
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
  const currentCodemode = workspaceCodemodeMode(workspace);
  const currentCodemodeApproval = workspaceCodemodeApproval(workspace);

  const commitModePatch = async (
    patch: Parameters<typeof workspaceApi.update>[1],
    clearDeepLink: boolean,
  ) => {
    try {
      const next = await workspaceApi.update(workspace.id, patch);
      if (clearDeepLink) clearDeepLinkFile();
      queryClient.setQueryData(workspaceQueryKeys.detail(id), next);
      void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
      setPendingModeConfirm(null);
    } catch (error) {
      const conflict = parseModeChangeConflict(error);
      if (conflict) {
        setPendingModeConfirm({
          patch: { ...patch, confirmModeChange: true },
          preflight: conflict.preflight,
          clearDeepLink,
        });
        return;
      }
      reportSettingsError(error, t("detail.save_failed"));
    }
  };

  const runModePreflightAndSubmit = async (
    preflightPayload: Parameters<typeof workspaceApi.modeChangePreflight>[1],
    patch: Parameters<typeof workspaceApi.update>[1],
    clearDeepLink: boolean,
  ) => {
    setModePreflighting(true);
    try {
      const preflight = await workspaceApi.modeChangePreflight(workspace.id, preflightPayload);
      if (preflight.requiresConfirmation) {
        setPendingModeConfirm({
          patch: { ...patch, confirmModeChange: true },
          preflight,
          clearDeepLink,
        });
        return;
      }
      await commitModePatch({ ...patch, confirmModeChange: false }, clearDeepLink);
    } catch (error) {
      reportSettingsError(error, t("detail.save_failed"));
    } finally {
      setModePreflighting(false);
    }
  };

  const handleWorkspaceModeSelect = (nextMode: WorkspaceMode) => {
    if (nextMode === currentMode || modePreflighting) return;
    const apiMode = workspaceApiMode(nextMode);
    const execute = () => {
      void runModePreflightAndSubmit(
        { mode: apiMode },
        { mode: apiMode },
        true,
      );
    };
    requestWorkspaceEditorLeave(execute);
  };

  const handleCodemodeSelect = (nextCodemode: CodemodeMode) => {
    if (nextCodemode === currentCodemode || modePreflighting) return;
    void runModePreflightAndSubmit(
      { codemodeMode: nextCodemode },
      { codemodeMode: nextCodemode },
      false,
    );
  };

  return (
    <div className="space-y-3">
      {workspaceQuery.isRefetchError && (
        <div role="alert" className="flex items-center gap-2 text-sm text-destructive">
          <span>{t("detail.refresh_failed")}</span>
          <Button type="button" variant="outline" size="sm" disabled={workspaceQuery.isFetching}
            onClick={() => void workspaceQuery.refetch()}>
            {t("detail.refresh")}
          </Button>
        </div>
      )}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <h1 className="text-lg font-semibold [overflow-wrap:anywhere]">{workspace.name}</h1>
            <Badge variant={sshBadge || workspace.shellStatus === "READY" ? "default" : "secondary"}>
              {sshBadge ?? t(`status.${workspace.shellStatus}`)}
            </Badge>
            {currentMode === "normal" ? null : (
              <Badge variant="outline">{t(`list.mode_badge.${currentMode}`)}</Badge>
            )}
            {currentCodemode !== "off" ? (
              <Badge variant="secondary">{t(`codemode.badge.${currentCodemode}`)}</Badge>
            ) : null}
          </div>
        </div>
        <SettingsSegmented
          value={tab}
          onChange={next => next !== tab && requestWorkspaceEditorLeave(() => setSearchParams(current => {
            current.set("tab", next);
            current.delete("file");
            return current;
          }, { replace: true }))}
          options={[
            ...(workspace.bookMode ? [{ value: "book" as const, label: t("book.tab") }] : []),
            { value: "files", label: t("detail.files") },
            { value: "terminal", label: t("detail.terminal") },
            ...(remoteEnabled ? [] : [{ value: "device" as const, label: t("detail.device") }]),
            { value: "settings", label: t("detail.settings") },
          ]}
        />
      </div>

      {tab === "book" ? (
        <WorkspaceBook
          workspaceId={workspace.id}
          onOpenFile={(path) =>
            setSearchParams((current) => {
              current.set("tab", "files");
              current.set("file", path);
              return current;
            })
          }
        />
      ) : null}

      {/* Preserve unsaved role drafts while suspending the hidden settings panels' subscriptions. */}
      {(tab === "settings" || settingsVisited) && (
        <React.Activity mode={tab === "settings" ? "visible" : "hidden"}>
          <div className="rk-workspace-config space-y-3">
            <p className="font-mono text-xs text-muted-foreground">{workspace.id}</p>
            {remoteEnabled ? null : <WorkspaceRootfsInstall workspace={workspace} />}
            <WorkspaceRuntimeModeCard workspace={workspace} />

            {remoteEnabled ? null : (
              <WorkspaceEnvSetupPanel
                mode={isWorkspaceSharedRuntime(workspace) ? "shared" : "workspace"}
                workspaceId={workspace.id}
                ready={isWorkspaceShellReady(workspace)}
              />
            )}

            <div className="space-y-3 rounded-xl border p-3" data-testid="workspace-remote-card">
              <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
                <div className="min-w-0 space-y-1">
                  <h2 className="text-sm font-medium">{t("remote.card_title")}</h2>
                  <p className="break-all text-xs text-muted-foreground">
                    {remoteEnabled && workspace.remote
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
                    variant={remoteEnabled ? "outline" : "default"}
                    onClick={() => setRemoteDialogOpen(true)}
                    data-testid="workspace-remote-edit-btn"
                  >
                    {remoteEnabled ? t("remote.edit_btn") : t("remote.connect_btn")}
                  </Button>
                  {remoteEnabled ? (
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
                remoteEnabled={remoteEnabled}
                showLinuxHint={!workspace.bookMode && !isWorkspaceShellReady(workspace)}
                onChanged={refreshAfterRemoteChange}
                onOpenLanSync={() => setSyncTarget(workspace.id)}
              />
            </div>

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
              <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
                <div className="space-y-0.5">
                  <h2 className="text-sm font-medium">{t("detail.workspace_mode")}</h2>
                  <p className="text-xs text-muted-foreground">{t(`list.mode_desc.${currentMode}`)}</p>
                </div>
                <SettingsSegmented
                  value={currentMode}
                  onChange={(next) => handleWorkspaceModeSelect(next as WorkspaceMode)}
                  options={[
                    { value: "normal", label: t("detail.mode_short.normal") },
                    { value: "book", label: t("detail.mode_short.book") },
                    { value: "minimal", label: t("detail.mode_short.minimal") },
                  ]}
                />
              </div>

              {workspace.bookMode ? (
                <div className="flex items-center justify-between gap-3 border-t pt-3" data-testid="book-mode">
                  <div className="space-y-0.5">
                    <h3 className="text-sm">{t("book.prompts")}</h3>
                    <p className="text-xs text-muted-foreground">{t("book.prompts_desc")}</p>
                  </div>
                  <SettingsSegmented
                    value={workspace.bookPromptLanguage ?? "zh"}
                    onChange={(language) => applyPatch({ bookPromptLanguage: language })}
                    options={[
                      { value: "zh", label: t("book.prompts_zh") },
                      { value: "en", label: t("book.prompts_en") },
                    ]}
                  />
                </div>
              ) : null}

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

                {workspace.bookMode && currentCodemode === "only" ? (
                  <p className="rounded-lg bg-muted/50 px-3 py-2 text-xs text-muted-foreground">
                    {t("codemode.book_only_tip")}
                  </p>
                ) : null}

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
            </div>

            <div className="space-y-3 rounded-xl border p-3">
              <div className="flex items-center justify-between gap-3">
                <div className="space-y-1">
                  <h2 className="text-sm font-medium">{t("detail.first_message_snapshot")}</h2>
                  <p className="text-xs text-muted-foreground">{t("detail.first_message_snapshot_desc")}</p>
                </div>
                <Switch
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

            {remoteEnabled ? null : (
              <div className="space-y-3 rounded-xl border p-3">
                <div className="flex items-center justify-between gap-3">
                  <div className="space-y-1">
                    <h2 className="text-sm font-medium">{t("detail.compatibility_mode")}</h2>
                    <p className="text-xs text-muted-foreground">{t("detail.compatibility_mode_desc")}</p>
                  </div>
                  <Switch
                    checked={workspace.shellCompatibilityMode === true}
                    onCheckedChange={(checked) => {
                      applyPatch({ shellCompatibilityMode: checked });
                    }}
                  />
                </div>
              </div>
            )}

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
                  <SettingsSelectField
                    label={t("detail.subagent_model")}
                    value={workspace.subagentModelId ?? "parent"}
                    onValueChange={(value) => {
                      applyPatch({
                        subagentModelId: value === "parent" ? null : value,
                      });
                    }}
                    options={[
                      { value: "parent", label: t("detail.subagent_parent_model") },
                      ...toolModels,
                    ]}
                  />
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

                <WorkspaceSubagentLibrary key={`library-${workspace.id}`} workspaceId={workspace.id} />
                <WorkspaceSubagentPresets
                  key={workspace.id}
                  workspaceId={workspace.id}
                  workspaceAllowsContext={workspace.subagentAllowContext === true}
                  workspaceModelId={workspace.subagentModelId}
                />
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
                    {workspaceToolEnablementIds(workspaceMode(workspace)).filter((id) => id !== "subagent").map((toolId) => {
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
                {remoteEnabled ? (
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
                {workspaceToolEnablementIds(currentMode).filter((id) => id !== "subagent").map((toolName) => {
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
          </div>
        </React.Activity>
      )}

      {tab === "files" ? (
        <WorkspaceFileBrowser
          workspaceId={workspace.id}
          remoteEnabled={remoteEnabled}
          topologyKey={workspaceFileBrowserKey(workspace)}
          linuxTopologyKey={workspaceLinuxBrowserKey(workspace)}
          shellReady={isWorkspaceShellReady(workspace)}
          isSharedRuntime={isWorkspaceSharedRuntime(workspace)}
          initialFile={searchParams.get("file")}
          onInitialFileClosed={() =>
            setSearchParams((current) => {
              current.delete("tab");
              current.delete("file");
              return current;
            })
          }
        />
      ) : tab === "device" ? (
        <WorkspaceDevicePanel workspaceId={workspace.id} />
      ) : null}

      {(tab === "terminal" || (terminalKey && terminalKey === connectedKey)) && (
        <div hidden={tab !== "terminal"}>
          <WorkspaceTerminal
            key={terminalKey}
            workspaceId={workspace.id}
            ready={isWorkspaceShellReady(workspace)}
            notReadyAction={remoteEnabled ? undefined : <WorkspaceRootfsInstall workspace={workspace} className="text-left" />}
          />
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
      <WorkspaceRemoteDialog
        open={remoteDialogOpen}
        onOpenChange={setRemoteDialogOpen}
        workspaceId={workspace.id}
        initialRemote={workspace.remote}
        remoteEnabled={remoteEnabled}
        notice={!remoteEnabled && remoteStatus.data?.localFiles ? t("local_transfer.local_files_notice") : undefined}
        onSubmit={async (payload) => {
          await workspaceApi.saveWorkspaceRemote(workspace.id, payload);
          toast.success(t("remote.saved"));
          await refreshAfterRemoteChange();
        }}
        onUnbind={handleUnbindRemote}
      />

      <Dialog open={codemodeApprovalOpen} onOpenChange={setCodemodeApprovalOpen}>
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
                {pendingModeConfirm?.preflight.hasActiveModelExecution ? (
                  <span className="block">{t("codemode.mode_confirm_active_model")}</span>
                ) : null}
                {pendingModeConfirm?.preflight.hasActiveCliGeneration ? (
                  <span className="block">{t("codemode.mode_confirm_active_cli")}</span>
                ) : null}
                {pendingModeConfirm?.preflight.hasBookLocks ? (
                  <span className="block">{t("codemode.mode_confirm_book_locks")}</span>
                ) : null}
              </span>
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => setPendingModeConfirm(null)}>
              {t("files.cancel")}
            </Button>
            <Button
              type="button"
              onClick={() => {
                if (!pendingModeConfirm) return;
                void commitModePatch(pendingModeConfirm.patch, pendingModeConfirm.clearDeepLink);
              }}
            >
              {t("files.confirm")}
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
