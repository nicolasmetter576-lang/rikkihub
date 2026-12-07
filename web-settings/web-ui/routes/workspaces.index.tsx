import * as React from "react";

import { useNavigate } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { FolderKanban, Plus } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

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
  isWorkspaceSharedRuntime,
  remoteHostBadgeText,
  workspaceApi,
  workspaceCodemodeMode,
  workspaceMode,
  workspaceQueryKeys,
} from "@overlay/lib/workspace";
import type { CodemodeMode, Workspace, WorkspaceMode } from "@overlay/types/workspace";

const MODES: readonly WorkspaceMode[] = ["normal", "book", "minimal"];
const STORAGE_SOURCES = ["local", "remote"] as const;
type WorkspaceStorageSource = (typeof STORAGE_SOURCES)[number];

export default function WorkspacesIndexPage() {
  const { t, i18n } = useTranslation("workspace");
  const navigate = useNavigate();
  const queryClient = useQueryClient();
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
    staleTime: 10_000,
  });
  const sharedReady = sharedRuntimeQuery.data?.ready === true;

  React.useEffect(() => {
    if (listQuery.isError) {
      reportSettingsError(listQuery.error, t("files.load_failed"));
    }
  }, [listQuery.isError, listQuery.error, t]);

  const deleteMutation = useMutation({
    mutationFn: (workspaceId: string) => workspaceApi.delete(workspaceId),
  });

  return (
    <div className="space-y-6">
      <SettingsPageHeader
        title={t("list.title")}
        description={t("list.description")}
        actions={
          <Button type="button" onClick={() => setCreateOpen(true)}>
            <Plus className="size-4" />
            {t("list.new")}
          </Button>
        }
      />

      <SharedRuntimeBanner workspaces={workspaces} />

      {loading ? (
        <p className="text-sm text-muted-foreground">{t("list.loading")}</p>
      ) : workspaces.length === 0 ? (
        <div className="rounded-xl border border-dashed px-4 py-16 text-center">
          <FolderKanban className="mx-auto mb-3 size-8 text-muted-foreground" />
          <p className="text-sm text-muted-foreground">{t("list.empty")}</p>
        </div>
      ) : (
        <SettingsList>
          {workspaces.map((workspace) => {
            const sshBadge = remoteHostBadgeText(workspace);
            const statusText = sshBadge ?? t(`status.${workspace.shellStatus}`);
            const cmMode = workspaceCodemodeMode(workspace);
            return (
              <SettingsListCard
                key={workspace.id}
                title={workspace.name}
                description={
                  workspaceMode(workspace) === "normal"
                    ? statusText
                    : `${statusText} · ${t(`list.mode_badge.${workspaceMode(workspace)}`)}`
                }
                badges={
                  <>
                    <Badge variant={sshBadge || workspace.shellStatus === "READY" ? "default" : "secondary"}>
                      {statusText}
                    </Badge>
                    {!sshBadge ? (
                      <Badge variant="outline">
                        {isWorkspaceSharedRuntime(workspace)
                          ? t("shared_runtime.badge_shared")
                          : t("shared_runtime.badge_isolated")}
                      </Badge>
                    ) : null}
                    {workspaceMode(workspace) === "normal" ? null : (
                      <Badge variant="outline">{t(`list.mode_badge.${workspaceMode(workspace)}`)}</Badge>
                    )}
                    {cmMode !== "off" ? (
                      <Badge variant="secondary">{t(`codemode.badge.${cmMode}`)}</Badge>
                    ) : null}
                  </>
                }
              actions={
                <>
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
                    onClick={() => setDeleteTarget(workspace)}
                  >
                    {t("list.delete")}
                  </Button>
                </>
              }
              />
            );
          })}
        </SettingsList>
      )}

      <CreateNameDialog
        open={createOpen}
        onOpenChange={(open) => {
          setCreateOpen(open);
          if (!open) {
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
            <div className="space-y-1.5">
              <p className="text-xs font-medium text-muted-foreground">{t("list.storage_source")}</p>
              <div className="divide-y rounded-lg border" role="radiogroup">
                {STORAGE_SOURCES.map((source) => (
                  <label key={source} className="flex items-start gap-3 px-3 py-2 text-sm">
                    <input
                      type="radio"
                      name="workspace-storage-source"
                      className="mt-1"
                      checked={storageSource === source}
                      onChange={() => setStorageSource(source)}
                    />
                    <span>
                      <span className="block font-medium">{t(`list.storage_${source}`)}</span>
                      <span className="mt-0.5 block text-xs text-muted-foreground">
                        {t(`list.storage_${source}_desc`)}
                      </span>
                    </span>
                  </label>
                ))}
              </div>
            </div>
            <div className="divide-y rounded-lg border" role="radiogroup">
              {MODES.map((value) => (
                <label key={value} className="flex items-start gap-3 px-3 py-2 text-sm">
                  <input
                    type="radio"
                    name="workspace-mode"
                    className="mt-1"
                    checked={mode === value}
                    onChange={() => setMode(value)}
                  />
                  <span>
                    <span className="block font-medium">{t(`list.mode.${value}`)}</span>
                    <span className="mt-1 block text-muted-foreground">{t(`list.mode_desc.${value}`)}</span>
                  </span>
                </label>
              ))}
            </div>
          </div>
        }
        afterName={
          <div className="space-y-2.5">
            <div className="flex items-center justify-between gap-3 rounded-lg border px-3 py-2.5">
              <div className="min-w-0 space-y-0.5">
                <p className="text-sm font-medium">{t("codemode.create_switch_title")}</p>
                <p className="text-xs text-muted-foreground">{t("codemode.create_switch_desc")}</p>
              </div>
              <Switch checked={codemodeEnabled} onCheckedChange={setCodemodeEnabled} />
            </div>
            {storageSource === "local" && mode !== "book" ? (
              sharedReady ? (
                <p className="rounded-lg border bg-muted/40 px-3 py-2 text-xs text-muted-foreground">
                  {t("shared_runtime.create_auto_shared_hint")}
                </p>
              ) : (
                <div className="flex items-center justify-between gap-3 rounded-lg border px-3 py-2.5">
                  <div className="min-w-0 space-y-0.5">
                    <p className="text-sm font-medium">{t("shared_runtime.create_install_shared_title")}</p>
                    <p className="text-xs text-muted-foreground">{t("shared_runtime.create_install_shared_desc")}</p>
                  </div>
                  <Switch checked={setupSharedEnv} onCheckedChange={setSetupSharedEnv} />
                </div>
              )
            ) : null}
          </div>
        }
        loading={creating}
        onSubmit={async (name) => {
          const targetCodemode: CodemodeMode = codemodeEnabled ? "hybrid" : "off";
          if (storageSource === "remote") {
            setPendingRemoteCreate({
              name: name.trim() || undefined,
              mode,
              codemodeMode: targetCodemode,
            });
            setCreateOpen(false);
            setMode("normal");
            setStorageSource("local");
            setCodemodeEnabled(false);
            return;
          }
          setCreating(true);
          try {
            const workspace = await workspaceApi.create(
              name.trim() || undefined,
              mode,
              i18n.language.startsWith("zh") ? "zh" : "en",
              undefined,
              targetCodemode,
              mode !== "book" && !sharedReady && setupSharedEnv
                ? { setupSharedEnv: true, mirror: sharedRuntimeQuery.data?.mirror }
                : undefined,
            );
            toast.success(t("list.created"));
            setCreateOpen(false);
            setMode("normal");
            setStorageSource("local");
            setCodemodeEnabled(false);
            setSetupSharedEnv(false);
            void navigate(`/workspaces/${workspace.id}`);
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
        title={t("remote.dialog_create_title")}
        submitLabel={t("remote.create_btn")}
        onSubmit={async (remotePayload) => {
          if (!pendingRemoteCreate) return;
          const workspace = await workspaceApi.create(
            pendingRemoteCreate.name,
            pendingRemoteCreate.mode,
            i18n.language.startsWith("zh") ? "zh" : "en",
            remotePayload,
            pendingRemoteCreate.codemodeMode,
          );
          toast.success(t("list.created"));
          setPendingRemoteCreate(null);
          await invalidateWorkspaces();
          void navigate(`/workspaces/${workspace.id}`);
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
