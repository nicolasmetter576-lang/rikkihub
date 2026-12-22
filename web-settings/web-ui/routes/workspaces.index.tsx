import * as React from "react";

import { useNavigate } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { FolderKanban, Plus } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { ApiError } from "~/services/api";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Switch } from "~/components/ui/switch";
import {
  ConfirmDeleteDialog,
  CreateNameDialog,
  SettingsList,
  SettingsListCard,
  SettingsPageHeader,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { WorkspaceRemoteDialog } from "@overlay/components/workspace/workspace-remote-dialog";
import { SharedRuntimeBanner } from "@overlay/components/workspace/workspace-shared-runtime";
import {
  WORKSPACE_MODES,
  isWorkspaceSharedRuntime,
  remoteHostBadgeText,
  workspaceApi,
  workspaceCodemodeMode,
  workspaceMode,
  workspaceQueryKeys,
} from "@overlay/lib/workspace";
import type { CodemodeMode, Workspace, WorkspaceMode } from "@overlay/types/workspace";

const STORAGE_SOURCES = ["local", "remote"] as const;
type WorkspaceStorageSource = (typeof STORAGE_SOURCES)[number];

export default function WorkspacesIndexPage() {
  const { t } = useTranslation("workspace");
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [createName, setCreateName] = React.useState("");
  const [createOpen, setCreateOpen] = React.useState(false);
  const [creating, setCreating] = React.useState(false);
  const [mode, setMode] = React.useState<WorkspaceMode>("normal");
  const [storageSource, setStorageSource] = React.useState<WorkspaceStorageSource>("local");
  const [codemodeEnabled, setCodemodeEnabled] = React.useState(false);
  const [setupSharedEnv, setSetupSharedEnv] = React.useState(false);
  const [pendingRemoteCreate, setPendingRemoteCreate] = React.useState<{
    name?: string;
    mode: WorkspaceMode;
    codemodeMode: CodemodeMode;
  } | null>(null);
  const [renameTarget, setRenameTarget] = React.useState<Workspace | null>(null);
  const [renaming, setRenaming] = React.useState(false);
  const [deleteTarget, setDeleteTarget] = React.useState<Workspace | null>(null);
  const [deleting, setDeleting] = React.useState(false);

  const invalidateWorkspaces = React.useCallback(
    () => queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list }),
    [queryClient],
  );

  // React Query 承载列表；rootfs 安装中每 2s 静默轮询，装完自动变 READY；
  // workspace_update SSE 事件经 useWorkspaceUpdates 失效这个 key（跨端修改可见）。
  const listQuery = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: () => workspaceApi.list(),
    retry: false,
    refetchInterval: (query) =>
      query.state.data?.some((workspace) => workspace.shellStatus === "INSTALLING")
        ? 2000
        : false,
  });
  const workspaces = listQuery.data ?? [];
  const loading = listQuery.isPending;

  const sharedRuntimeQuery = useQuery({
    queryKey: workspaceQueryKeys.sharedRuntime,
    queryFn: () => workspaceApi.getSharedRuntime(),
    retry: false,
    staleTime: 10_000,
  });
  const sharedReady = sharedRuntimeQuery.data?.ready === true;

  const finishCreation = (workspace: Workspace, requested: WorkspaceMode) => {
    void invalidateWorkspaces();
    if (requested === "freehand" && workspace.mode !== "freehand") {
      toast.error(t("freehand.create_mismatch"));
    } else {
      toast.success(t("list.created"));
    }
    void navigate(`/workspaces/${workspace.id}`);
  };

  const deleteMutation = useMutation({
    mutationFn: (workspaceId: string) => workspaceApi.delete(workspaceId),
  });

  return (
    <div className="space-y-3">
      <SettingsPageHeader
        title={t("list.title")}
        actions={
          <Button type="button" onClick={() => setCreateOpen(true)}>
            <Plus className="size-4" />
            {t("list.new")}
          </Button>
        }
      />

      {listQuery.isError && (
        <p role="alert" className="flex flex-wrap items-center gap-2 text-sm text-destructive">
          {t(listQuery.error instanceof ApiError && listQuery.error.code === 403 ? "editor_state.permission_denied" : listQuery.data ? "detail.refresh_failed" : "list.load_failed")}
          <Button size="sm" variant="outline" onClick={() => void listQuery.refetch()}>{t("chat_panel.retry")}</Button>
        </p>
      )}

      {loading ? (
        <p className="text-sm text-muted-foreground">{t("list.loading")}</p>
      ) : !listQuery.data || (listQuery.isError && !workspaces.length) ? null : workspaces.length === 0 ? (
        <div className="rounded-xl border border-dashed px-4 py-16 text-center">
          <FolderKanban className="mx-auto mb-3 size-8 text-muted-foreground" />
          <p className="text-sm text-muted-foreground">{t("list.empty")}</p>
        </div>
      ) : (
        <SettingsList>
          {workspaces.map((workspace) => {
            const sshBadge = remoteHostBadgeText(workspace);
            const statusText = sshBadge ?? t(`status.${workspace.shellStatus}`);
            const mode = workspaceMode(workspace);
            const badge = workspace.modeConflict || workspace.hasConflictingModeFlags
              ? t("freehand.conflict_badge")
              : !mode ? t("freehand.unknown") : mode === "normal" ? null : t(`list.mode_badge.${mode}`);
            const cmMode = !mode || workspace.modeConflict || workspace.hasConflictingModeFlags ? "off" : workspaceCodemodeMode(workspace);
            return (
              <div key={workspace.id} className="flex flex-wrap items-center justify-between gap-1">
                <div className="min-w-0 flex-[1_1_16rem]">
                  <SettingsListCard
                    href={`/workspaces/${workspace.id}`}
                    title={workspace.name}
                    description={workspace.modeConflict || workspace.hasConflictingModeFlags ? t("freehand.conflict") : undefined}
                    badges={
                      <>
                        <Badge variant={sshBadge || workspace.shellStatus === "READY" ? "default" : "secondary"}>
                          {statusText}
                        </Badge>
                        {!sshBadge && workspace.shellStatus === "READY" ? (
                          <Badge variant="outline">
                            {isWorkspaceSharedRuntime(workspace)
                              ? t("shared_runtime.badge_shared")
                              : t("shared_runtime.badge_isolated")}
                          </Badge>
                        ) : null}
                        {badge && <Badge variant="outline">{badge}</Badge>}
                        {cmMode !== "off" ? (
                          <Badge variant="secondary">{t(`codemode.badge.${cmMode}`)}</Badge>
                        ) : null}
                      </>
                    }
                  />
                </div>
                <div className="ml-auto flex items-center gap-1 pr-2">
                  <Button
                    type="button"
                    size="sm"
                    onClick={() => void navigate(`/workspaces/${workspace.id}`)}
                  >
                    {t("list.open")}
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    onClick={() => setRenameTarget(workspace)}
                  >
                    {t("list.rename")}
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    className="ml-2 text-destructive hover:text-destructive"
                    aria-label={t("list.delete_for", { name: workspace.name })}
                    onClick={() => setDeleteTarget(workspace)}
                  >
                    {t("list.delete")}
                  </Button>
                </div>
              </div>
            );
          })}
        </SettingsList>
      )}

      <SharedRuntimeBanner workspaces={workspaces} />

      <CreateNameDialog
        open={createOpen}
        initialName={createName}
        onOpenChange={(open) => {
          setCreateOpen(open);
          if (!open) {
            setCreateName("");
            setMode("normal");
            setStorageSource("local");
            setCodemodeEnabled(false);
            setSetupSharedEnv(false);
          }
        }}
        title={t("list.new")}
        placeholder={t("list.create_name_placeholder")}
        submitLabel={storageSource === "remote" ? t("list.next_remote_setup") : undefined}
        extra={
          <div className="space-y-3">
            <fieldset className="space-y-1">
              <legend className="text-xs text-muted-foreground">{t("list.storage_source")}</legend>
              <div className="rk-segments grid grid-cols-2 gap-0.5 p-0.5">
                {STORAGE_SOURCES.map(source => (
                  <label key={source} className="cursor-pointer rounded px-2 py-1.5 text-center text-sm has-checked:bg-background has-checked:shadow-sm focus-within:ring-2">
                    <input type="radio" className="sr-only" name="workspace-storage-source"
                      checked={storageSource === source} onChange={() => setStorageSource(source)} />
                    {t(`list.storage_${source}`)}
                  </label>
                ))}
              </div>
              <p className="text-xs text-muted-foreground">{t(`list.storage_${storageSource}_desc`)}</p>
            </fieldset>
            <fieldset className="@container min-w-0 space-y-1">
              <legend className="text-xs text-muted-foreground">{t("list.mode_title")}</legend>
              <div className="rk-segments grid grid-cols-2 @min-[23rem]:grid-cols-4 gap-0.5 p-0.5">
                {WORKSPACE_MODES.map(value => (
                  <label key={value} className="cursor-pointer rounded px-2 py-1.5 text-center text-sm has-checked:bg-background has-checked:shadow-sm focus-within:ring-2">
                    <input type="radio" className="sr-only" name="workspace-mode"
                      aria-describedby="workspace-mode-description" checked={mode === value} onChange={() => setMode(value)} />
                    {t(`list.mode.${value}`)}
                  </label>
                ))}
              </div>
              <p id="workspace-mode-description" aria-live="polite" className="text-xs text-muted-foreground">
                {t(`list.mode_desc.${mode}`)}
                {mode === "freehand" && storageSource === "remote" && <span className="mt-1 block text-foreground">{t("freehand.ssh")}</span>}
              </p>
            </fieldset>
          </div>
        }
        afterName={
          <div className="space-y-2.5">
            {mode !== "freehand" && (
              <div className="flex items-center justify-between gap-3 py-1.5">
                <div className="min-w-0 space-y-0.5">
                  <p className="text-sm font-medium">{t("codemode.create_switch_title")}</p>
                  <p className="text-xs text-muted-foreground">{t("codemode.create_switch_desc")}</p>
                </div>
                <Switch aria-label={t("codemode.create_switch_title")} checked={codemodeEnabled} onCheckedChange={setCodemodeEnabled} />
              </div>
            )}
            {storageSource === "local" ? (
              sharedReady ? (
                <p className="rounded-lg border bg-muted/40 px-3 py-2 text-xs text-muted-foreground">
                  {t("shared_runtime.create_auto_shared_hint")}
                </p>
              ) : (
                <div className="flex items-center justify-between gap-3 py-1.5">
                  <div className="min-w-0 space-y-0.5">
                    <p className="text-sm font-medium">{t("shared_runtime.create_install_shared_title")}</p>
                    <p className="text-xs text-muted-foreground">{t("shared_runtime.create_install_shared_desc")}</p>
                  </div>
                  <Switch aria-label={t("shared_runtime.create_install_shared_title")} checked={setupSharedEnv} onCheckedChange={setSetupSharedEnv} />
                </div>
              )
            ) : null}
          </div>
        }
        loading={creating}
        onSubmit={async (name) => {
          const targetCodemode: CodemodeMode = mode !== "freehand" && codemodeEnabled ? "hybrid" : "off";
          if (storageSource === "remote") {
            setPendingRemoteCreate({
              name: name.trim() || undefined,
              mode,
              codemodeMode: targetCodemode,
            });
            setCreateName(name);
            setCreateOpen(false);
            return;
          }
          setCreating(true);
          try {
            const workspace = await workspaceApi.create(
              name.trim() || undefined,
              mode,
              undefined,
              targetCodemode,
              !sharedReady && setupSharedEnv
                ? { setupSharedEnv: true, mirror: sharedRuntimeQuery.data?.mirror }
                : undefined,
            );
            finishCreation(workspace, mode);
            setCreateOpen(false);
            setCreateName("");
            setMode("normal");
            setStorageSource("local");
            setCodemodeEnabled(false);
            setSetupSharedEnv(false);
          } catch (error) {
            reportSettingsError(error, t("list.create_failed"));
          } finally {
            setCreating(false);
          }
        }}
      />

      <WorkspaceRemoteDialog
        open={pendingRemoteCreate != null}
        onOpenChange={(open) => {
          if (!open) setPendingRemoteCreate(null);
        }}
        onBack={() => { setPendingRemoteCreate(null); setCreateOpen(true); }}
        title={t("remote.dialog_create_title")}
        notice={pendingRemoteCreate?.mode === "freehand" ? t("freehand.ssh") : undefined}
        submitLabel={t("remote.create_btn")}
        onSubmit={async (remotePayload) => {
          if (!pendingRemoteCreate) return;
          const workspace = await workspaceApi.create(
            pendingRemoteCreate.name,
            pendingRemoteCreate.mode,
            remotePayload,
            pendingRemoteCreate.codemodeMode,
          );
          finishCreation(workspace, pendingRemoteCreate.mode);
          setPendingRemoteCreate(null);
        }}
      />

      <CreateNameDialog
        open={renameTarget != null}
        onOpenChange={(open) => {
          if (!open) setRenameTarget(null);
        }}
        title={t("list.rename")}
        placeholder={t("list.create_name_placeholder")}
        initialName={renameTarget?.name}
        submitLabel={t("files.confirm")}
        submittingLabel={t("files.saving")}
        loading={renaming}
        onSubmit={async (name) => {
          if (!renameTarget) return;
          setRenaming(true);
          try {
            await workspaceApi.rename(renameTarget.id, name.trim() || renameTarget.name);
            setRenameTarget(null);
            await invalidateWorkspaces();
          } catch (error) {
            reportSettingsError(error, t("list.rename_failed"));
          } finally {
            setRenaming(false);
          }
        }}
      />

      <ConfirmDeleteDialog
        open={deleteTarget != null}
        onOpenChange={(open) => {
          if (!open) setDeleteTarget(null);
        }}
        title={t("list.delete")}
        description={
          deleteTarget?.remoteEnabled
            ? t("list.delete_remote_confirm", { name: deleteTarget.name })
            : t("list.delete_confirm", { name: deleteTarget?.name ?? "" })
        }
        loading={deleting}
        onConfirm={async () => {
          if (!deleteTarget) return;
          setDeleting(true);
          try {
            await deleteMutation.mutateAsync(deleteTarget.id);
            toast.success(t("files.deleted"));
            setDeleteTarget(null);
            await invalidateWorkspaces();
          } catch (error) {
            reportSettingsError(error, t("files.delete_failed"));
          } finally {
            setDeleting(false);
          }
        }}
      />
    </div>
  );
}
