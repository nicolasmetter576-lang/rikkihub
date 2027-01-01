import * as React from "react";

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Download, HardDrive, RefreshCw, Settings2, Terminal, Trash2, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { ApiError } from "~/services/api";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Progress } from "~/components/ui/progress";
import { Switch } from "~/components/ui/switch";
import {
  ConfirmDeleteDialog,
  SettingsSegmented,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import {
  rootfsProgressPercent,
  rootfsProgressText,
} from "@overlay/components/workspace/workspace-rootfs-install";
import { LazyBoundary, LazyLoadingFallback } from "~/components/lazy-boundary";

const WorkspaceTerminal = React.lazy(() =>
  import("@overlay/components/workspace/workspace-terminal").then((m) => ({
    default: m.WorkspaceTerminal,
  })),
);
import {
  formatWorkspaceBytes,
  invalidateSharedRuntimeQueriesEvent,
  isWorkspaceSharedRuntime,
  isWorkspaceShellReady,
  workspaceApi,
  workspaceQueryKeys,
} from "@overlay/lib/workspace";
import type {
  RuntimeModeAction,
  SharedRuntimeDto,
  Workspace,
} from "@overlay/types/workspace";

const DEFAULT_ENV_COMPONENTS = ["base", "python", "node", "docs", "fonts"] as const;

const ENV_COMPONENT_LABELS: Record<string, string> = {
  base: "Base CLI (curl/git/rg/zip)",
  python: "Python 3",
  node: "Node.js & npm",
  docs: "Docs (pandoc/poppler)",
  fonts: "CJK Fonts",
  media: "Media (ffmpeg/imagemagick)",
  build: "Build Tools (gcc/make)",
  tools: "Tools (sqlite3/ssh)",
  agy: "Antigravity CLI (agy)",
  droid: "Factory Droid CLI (droid)",
};

function envComponentLabel(id: string): string {
  return ENV_COMPONENT_LABELS[id] ?? id;
}

export function WorkspaceEnvSetupPanel({
  mode,
  workspaceId,
  ready,
  mirror,
}: {
  mode: "shared" | "workspace";
  workspaceId?: string;
  ready: boolean;
  mirror?: string;
}) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const queryKey =
    mode === "shared"
      ? workspaceQueryKeys.sharedEnvSetup
      : workspaceQueryKeys.envSetup(workspaceId ?? "");

  const [selected, setSelected] = React.useState<string[]>([...DEFAULT_ENV_COMPONENTS]);
  const [checking, setChecking] = React.useState(false);

  const statusQuery = useQuery({
    queryKey,
    queryFn: () =>
      mode === "shared"
        ? workspaceApi.getSharedEnvSetup(false)
        : workspaceApi.getEnvSetup(workspaceId!, false),
    enabled: mode === "shared" || Boolean(workspaceId),
    refetchInterval: (query) => (query.state.data?.active ? 1500 : false),
  });

  const status = statusQuery.data;

  const refreshCheck = async () => {
    if (!ready) return;
    setChecking(true);
    try {
      const next =
        mode === "shared"
          ? await workspaceApi.getSharedEnvSetup(true)
          : await workspaceApi.getEnvSetup(workspaceId!, true);
      queryClient.setQueryData(queryKey, next);
    } catch (error) {
      reportSettingsError(error, t("env_setup.failed"));
    } finally {
      setChecking(false);
    }
  };

  const startMutation = useMutation({
    mutationFn: () =>
      mode === "shared"
        ? workspaceApi.startSharedEnvSetup({
            components: selected,
            mirror,
            installSharedIfNeeded: !ready,
          })
        : workspaceApi.startEnvSetup(workspaceId!, {
            components: selected,
            mirror,
            installSharedIfNeeded: !ready,
          }),
    onSuccess: (next) => {
      queryClient.setQueryData(queryKey, next);
      toast.success(t("env_setup.started"));
    },
    onError: (error) => reportSettingsError(error, t("env_setup.failed")),
  });

  const cancelMutation = useMutation({
    mutationFn: () =>
      mode === "shared"
        ? workspaceApi.cancelSharedEnvSetup()
        : workspaceApi.cancelEnvSetup(workspaceId!),
    onSuccess: (next) => {
      queryClient.setQueryData(queryKey, next);
      toast.success(t("env_setup.cancelled"));
    },
    onError: (error) => reportSettingsError(error, t("env_setup.failed")),
  });

  const toggle = (id: string) => {
    setSelected((prev) =>
      prev.includes(id) ? prev.filter((item) => item !== id) : [...prev, id],
    );
  };

  const components = status?.components ?? [];

  return (
    <div className="space-y-3 rounded-xl border p-3" data-testid="workspace-env-setup-panel">
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="space-y-0.5">
          <h3 className="text-sm font-medium">{t("env_setup.title")}</h3>
          <p className="text-xs text-muted-foreground">{t("env_setup.desc")}</p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          {ready ? (
            <Button
              type="button"
              size="sm"
              variant="ghost"
              disabled={checking || status?.active}
              onClick={() => void refreshCheck()}
            >
              <RefreshCw className="size-3.5" />
              {t("env_setup.refresh_check")}
            </Button>
          ) : null}
          {status?.active ? (
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={cancelMutation.isPending}
              onClick={() => cancelMutation.mutate()}
            >
              <X className="size-3.5" />
              {t("env_setup.cancel")}
            </Button>
          ) : (
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={selected.length === 0 || startMutation.isPending}
              onClick={() => startMutation.mutate()}
            >
              <Download className="size-3.5" />
              {t("env_setup.start")}
            </Button>
          )}
        </div>
      </div>

      {status?.active ? (
        <p className="text-xs text-primary">
          {t("env_setup.running", { stage: status.stage ?? "..." })}
        </p>
      ) : null}
      {status?.error ? (
        <p className="text-xs text-destructive" role="alert">
          {status.error}
        </p>
      ) : null}

      {components.length > 0 ? (
        <div className="grid grid-cols-1 gap-1.5 sm:grid-cols-2">
          {components.map((item) => {
            const checked = selected.includes(item.id);
            return (
              <label
                key={item.id}
                className="flex cursor-pointer items-center justify-between gap-2 rounded-lg border px-2.5 py-1.5 text-xs hover:bg-muted/40"
              >
                <span className="flex min-w-0 items-center gap-2">
                  <Checkbox
                    checked={checked}
                    disabled={status?.active}
                    onCheckedChange={() => toggle(item.id)}
                  />
                  <span className="truncate">{envComponentLabel(item.id)}</span>
                </span>
                {item.installed ? (
                  <Badge variant="secondary" className="shrink-0 text-[10px]">
                    {t("env_setup.installed")}
                  </Badge>
                ) : null}
              </label>
            );
          })}
        </div>
      ) : null}

      {status?.log ? (
        <pre className="max-h-36 overflow-auto rounded-lg bg-zinc-950 p-2 font-mono text-[11px] text-zinc-200">
          {status.log}
        </pre>
      ) : null}
    </div>
  );
}

export function SharedRuntimeBanner({
  workspaces,
}: {
  workspaces: Workspace[];
}) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const [manageOpen, setManageOpen] = React.useState(false);
  const [installOpen, setInstallOpen] = React.useState(false);
  const [terminalOpen, setTerminalOpen] = React.useState(false);
  const [promoteOpen, setPromoteOpen] = React.useState(false);
  const [uninstallOpen, setUninstallOpen] = React.useState(false);
  const [reinstallConfirmOpen, setReinstallConfirmOpen] = React.useState(false);
  const [customUrl, setCustomUrl] = React.useState("");
  const [mirrorChoice, setMirrorChoice] = React.useState<"CHINA" | "OFFICIAL">("CHINA");

  const sharedQuery = useQuery({
    queryKey: workspaceQueryKeys.sharedRuntime,
    queryFn: () => workspaceApi.getSharedRuntime(),
    retry: false,
    refetchInterval: (query) => (query.state.data?.installing ? 1500 : false),
  });

  const shared: SharedRuntimeDto | undefined = sharedQuery.data;

  const invalidateAll = React.useCallback(() => {
    void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.sharedRuntime });
    void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.all });
  }, [queryClient]);

  const installMutation = useMutation({
    mutationFn: (vars: { url?: string | null; mirror?: string; confirmReplace?: boolean }) =>
      workspaceApi.installSharedRuntime(vars),
    onSuccess: (next) => {
      queryClient.setQueryData(workspaceQueryKeys.sharedRuntime, next);
      setInstallOpen(false);
      setReinstallConfirmOpen(false);
      invalidateAll();
    },
    onError: (error) => reportSettingsError(error, t("rootfs.start_failed")),
  });

  const cancelInstallMutation = useMutation({
    mutationFn: () => workspaceApi.cancelSharedRuntimeInstall(),
    onSuccess: (next) => {
      queryClient.setQueryData(workspaceQueryKeys.sharedRuntime, next);
      invalidateAll();
    },
    onError: (error) => reportSettingsError(error, t("rootfs.cancel_failed")),
  });

  const uninstallMutation = useMutation({
    mutationFn: () => workspaceApi.uninstallSharedRuntime(),
    onSuccess: (next) => {
      queryClient.setQueryData(workspaceQueryKeys.sharedRuntime, next);
      setUninstallOpen(false);
      setManageOpen(false);
      invalidateAll();
    },
    onError: (error) => reportSettingsError(error, t("detail.save_failed")),
  });

  const settingsMutation = useMutation({
    mutationFn: (patch: { shellCompatibilityMode?: boolean; mirror?: string }) =>
      workspaceApi.updateSharedRuntimeSettings(patch),
    onSuccess: (next) => {
      queryClient.setQueryData(workspaceQueryKeys.sharedRuntime, next);
    },
    onError: (error) => reportSettingsError(error, t("detail.save_failed")),
  });

  const cleanCacheMutation = useMutation({
    mutationFn: (scope: "download_cache" | "download_and_system_cache") =>
      workspaceApi.cleanSharedCache(scope),
    onSuccess: (res) => {
      toast.success(t("shared_runtime.clean_done", { size: formatWorkspaceBytes(res.freedBytes) }));
      invalidateAll();
    },
    onError: (error) => reportSettingsError(error, t("detail.save_failed")),
  });

  const promoteMutation = useMutation({
    mutationFn: (workspaceId: string) => workspaceApi.promoteWorkspaceToShared(workspaceId),
    onSuccess: (next) => {
      queryClient.setQueryData(workspaceQueryKeys.sharedRuntime, next);
      toast.success(t("shared_runtime.promote_done"));
      setPromoteOpen(false);
      invalidateAll();
    },
    onError: (error) => reportSettingsError(error, t("runtime_mode.switch_failed")),
  });

  const loadError = sharedQuery.isError && (
    <p role="alert" className="flex flex-wrap items-center gap-2 text-sm text-destructive">
      {t("shared_runtime.title")} · {t(shared ? "detail.refresh_failed" : "lansync.unavailable")}
      <Button size="sm" variant="outline" onClick={() => void sharedQuery.refetch()}>{t("chat_panel.retry")}</Button>
    </p>
  );
  if (!shared) return loadError || <p className="text-xs text-muted-foreground">{t("shared_runtime.title")} · {t("lansync.loading")}</p>;

  const isolatedCandidates = workspaces.filter(
    (w) => !w.remoteEnabled && !isWorkspaceSharedRuntime(w) && isWorkspaceShellReady(w),
  );
  const installState = shared.installState ?? null;
  const compact = workspaces.length > 0 && !shared.ready && !shared.installing && !installState;
  const percent = installState?.status === "installing" ? rootfsProgressPercent(installState) : null;
  const openInstallDialog = () => {
    const preferred = shared.mirror === "CHINA" ? "CHINA" : "OFFICIAL";
    setMirrorChoice(preferred);
    setCustomUrl("");
    setInstallOpen(true);
  };

  return (
    <div className="space-y-2 rounded-xl border bg-card p-3.5" data-testid="shared-runtime-banner">
      {loadError}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="min-w-0 flex-1 space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <h2 className="text-sm font-semibold">{t("shared_runtime.title")}</h2>
            {!compact && <Badge variant={shared.ready ? "default" : "secondary"}>
              {shared.installing
                ? t("status.INSTALLING")
                : shared.ready
                  ? t("status.READY")
                  : t("status.DISABLED")}
            </Badge>}
            {shared.ready && shared.sharedWorkspaceIds.length > 0 ? (
              <Badge variant="outline">
                {t("shared_runtime.users_count", { count: shared.sharedWorkspaceIds.length })}
              </Badge>
            ) : null}
            {shared.sharedSizeBytes != null && shared.sharedSizeBytes > 0 ? (
              <span className="text-xs text-muted-foreground">
                {formatWorkspaceBytes(shared.sharedSizeBytes)}
              </span>
            ) : null}
          </div>
          {!compact && <p className="text-xs text-muted-foreground">
            {shared.installing
              ? t("shared_runtime.installing_desc")
              : shared.ready
                ? t("shared_runtime.ready_desc")
                : t("shared_runtime.not_installed_desc")}
          </p>}
        </div>

        <div className="flex shrink-0 flex-wrap items-center gap-2">
          {shared.installing ? (
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={cancelInstallMutation.isPending}
              onClick={() => cancelInstallMutation.mutate()}
            >
              <X className="size-4" />
              {t("rootfs.cancel")}
            </Button>
          ) : shared.ready ? (
            <>
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => setTerminalOpen(true)}
                data-testid="shared-runtime-terminal-btn"
              >
                <Terminal className="size-4" />
                {t("shared_runtime.open_terminal")}
              </Button>
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => setManageOpen(true)}
                data-testid="shared-runtime-manage-btn"
              >
                <Settings2 className="size-4" />
                {t("shared_runtime.manage")}
              </Button>
            </>
          ) : (
            <>
              <Button
                type="button"
                size="sm"
                variant={compact ? "outline" : "default"}
                onClick={openInstallDialog}
                data-testid="shared-runtime-install-btn"
              >
                <Download className="size-4" />
                {t("shared_runtime.install")}
              </Button>
              {isolatedCandidates.length > 0 ? (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={() => setPromoteOpen(true)}
                >
                  {t("shared_runtime.promote_from_isolated")}
                </Button>
              ) : null}
            </>
          )}
        </div>
      </div>

      {installState?.status === "installing" ? (
        <div className="space-y-1">
          {percent != null ? (
            <Progress value={percent} />
          ) : (
            <div className="h-2 w-full overflow-hidden rounded-full bg-primary/20">
              <div className="h-full w-1/3 animate-pulse rounded-full bg-primary" />
            </div>
          )}
          <p className="text-xs text-muted-foreground">{rootfsProgressText(installState, t)}</p>
        </div>
      ) : installState?.status === "failed" ? (
        <p className="text-xs text-destructive" role="alert">
          {t("rootfs.failed", { error: installState.error ?? "" })}
        </p>
      ) : null}

      {shared.orphanIsolatedWorkspaceIds.length > 0 ? (
        <p className="text-xs text-amber-600 dark:text-amber-400">
          {t("shared_runtime.orphan_notice", { count: shared.orphanIsolatedWorkspaceIds.length })}
        </p>
      ) : null}

      <Dialog open={installOpen} onOpenChange={(open) => !installMutation.isPending && setInstallOpen(open)}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>
              {shared.ready ? t("shared_runtime.reinstall") : t("shared_runtime.install")}
            </DialogTitle>
            <DialogDescription>{t("shared_runtime.not_installed_desc")}</DialogDescription>
          </DialogHeader>
          <form
            className="space-y-3"
            onSubmit={(event) => {
              event.preventDefault();
              if (shared.ready) {
                setInstallOpen(false);
                setReinstallConfirmOpen(true);
                return;
              }
              installMutation.mutate({
                url: customUrl.trim() || null,
                mirror: mirrorChoice,
              });
            }}
          >
            <div className="space-y-1.5">
              <p className="text-sm font-medium">{t("shared_runtime.mirror")}</p>
              <SettingsSegmented
                value={mirrorChoice}
                onChange={(next) => setMirrorChoice(next as "CHINA" | "OFFICIAL")}
                options={[
                  { value: "CHINA", label: t("shared_runtime.mirror_china") },
                  { value: "OFFICIAL", label: t("shared_runtime.mirror_official") },
                ]}
              />
            </div>
            <div className="space-y-1.5">
              <label className="text-sm font-medium" htmlFor="shared-rootfs-url">
                {t("rootfs.url")}
              </label>
              <Input
                id="shared-rootfs-url"
                value={customUrl}
                placeholder={
                  mirrorChoice === "CHINA" ? shared.builtinChinaUrl : shared.builtinOfficialUrl
                }
                onChange={(event) => setCustomUrl(event.target.value)}
                disabled={installMutation.isPending}
                className="font-mono text-xs"
              />
              <p className="text-xs text-muted-foreground">{t("rootfs.url_hint")}</p>
            </div>
            <DialogFooter>
              <Button
                type="button"
                variant="outline"
                disabled={installMutation.isPending}
                onClick={() => setInstallOpen(false)}
              >
                {t("files.cancel")}
              </Button>
              <Button type="submit" disabled={installMutation.isPending}>
                {t("rootfs.start")}
              </Button>
            </DialogFooter>
          </form>
        </DialogContent>
      </Dialog>

      <Dialog open={reinstallConfirmOpen} onOpenChange={setReinstallConfirmOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("shared_runtime.reinstall_confirm_title")}</DialogTitle>
            <DialogDescription>
              {t("shared_runtime.reinstall_confirm_desc", {
                count: shared.sharedWorkspaceIds.length,
              })}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => setReinstallConfirmOpen(false)}>
              {t("files.cancel")}
            </Button>
            <Button
              type="button"
              variant="destructive"
              disabled={installMutation.isPending}
              onClick={() =>
                installMutation.mutate({
                  url: customUrl.trim() || null,
                  mirror: mirrorChoice,
                  confirmReplace: true,
                })
              }
            >
              {t("files.confirm")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog open={terminalOpen} onOpenChange={setTerminalOpen}>
        <DialogContent className="max-w-4xl">
          <DialogHeader>
            <DialogTitle>{t("shared_runtime.open_terminal")}</DialogTitle>
          </DialogHeader>
          {terminalOpen ? (
            <LazyBoundary fallback={<LazyLoadingFallback />}>
              <WorkspaceTerminal mode="shared" ready={shared.ready} />
            </LazyBoundary>
          ) : null}
        </DialogContent>
      </Dialog>

      <Dialog open={promoteOpen} onOpenChange={setPromoteOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("shared_runtime.promote_select_title")}</DialogTitle>
            <DialogDescription>{t("shared_runtime.promote_select_desc")}</DialogDescription>
          </DialogHeader>
          <div className="divide-y rounded-lg border">
            {isolatedCandidates.map((ws) => (
              <div key={ws.id} className="flex items-center justify-between gap-2 px-3 py-2 text-sm">
                <span className="truncate">{ws.name}</span>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={promoteMutation.isPending}
                  onClick={() => promoteMutation.mutate(ws.id)}
                >
                  {t("runtime_mode.promote_btn")}
                </Button>
              </div>
            ))}
          </div>
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => setPromoteOpen(false)}>
              {t("files.cancel")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog open={manageOpen} onOpenChange={setManageOpen}>
        <DialogContent className="max-h-[85svh] max-w-2xl overflow-y-auto">
          <DialogHeader>
            <DialogTitle>{t("shared_runtime.title")}</DialogTitle>
            <DialogDescription>{t("shared_runtime.ready_desc")}</DialogDescription>
          </DialogHeader>

          <div className="space-y-4">
            <div className="flex items-center justify-between gap-3 rounded-xl border px-3 py-2.5">
              <div className="min-w-0 space-y-0.5">
                <p className="text-sm font-medium">{t("detail.compatibility_mode")}</p>
                <p className="text-xs text-muted-foreground">{t("detail.compatibility_mode_desc")}</p>
              </div>
              <Switch
                aria-label={t("detail.compatibility_mode")}
                checked={shared.shellCompatibilityMode}
                disabled={settingsMutation.isPending}
                onCheckedChange={(checked) =>
                  settingsMutation.mutate({ shellCompatibilityMode: checked })
                }
              />
            </div>

            <div className="flex flex-col gap-2 rounded-xl border px-3 py-2.5 sm:flex-row sm:items-center sm:justify-between">
              <p className="text-sm font-medium">{t("shared_runtime.mirror")}</p>
              <SettingsSegmented
                value={shared.mirror === "CHINA" ? "CHINA" : "OFFICIAL"}
                onChange={(next) => settingsMutation.mutate({ mirror: next })}
                options={[
                  { value: "CHINA", label: t("shared_runtime.mirror_china") },
                  { value: "OFFICIAL", label: t("shared_runtime.mirror_official") },
                ]}
              />
            </div>

            <WorkspaceEnvSetupPanel mode="shared" ready={shared.ready} mirror={shared.mirror} />

            <div className="space-y-2 rounded-xl border p-3">
              <div className="flex items-center gap-2 text-sm font-medium">
                <HardDrive className="size-4 text-muted-foreground" />
                {t("shared_runtime.cache_section")}
              </div>
              <div className="flex flex-wrap items-center gap-2">
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={cleanCacheMutation.isPending}
                  onClick={() => cleanCacheMutation.mutate("download_cache")}
                >
                  {t("shared_runtime.clean_download_cache")}
                  {shared.rootfsCacheBytes != null && shared.rootfsCacheBytes > 0
                    ? ` (${formatWorkspaceBytes(shared.rootfsCacheBytes)})`
                    : ""}
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={cleanCacheMutation.isPending}
                  onClick={() => cleanCacheMutation.mutate("download_and_system_cache")}
                >
                  {t("shared_runtime.clean_all_cache")}
                  {(shared.rootfsCacheBytes ?? 0) + (shared.systemCacheBytes ?? 0) > 0
                    ? ` (${formatWorkspaceBytes((shared.rootfsCacheBytes ?? 0) + (shared.systemCacheBytes ?? 0))})`
                    : ""}
                </Button>
              </div>
            </div>

            <div className="flex flex-wrap items-center justify-between gap-2 border-t pt-3">
              <Button type="button" size="sm" variant="outline" onClick={openInstallDialog}>
                <Download className="size-4" />
                {t("shared_runtime.reinstall")}
              </Button>
              <Button
                type="button"
                size="sm"
                variant="destructive"
                onClick={() => setUninstallOpen(true)}
              >
                <Trash2 className="size-4" />
                {t("shared_runtime.uninstall")}
              </Button>
            </div>
          </div>
        </DialogContent>
      </Dialog>

      <ConfirmDeleteDialog
        open={uninstallOpen}
        onOpenChange={setUninstallOpen}
        title={t("shared_runtime.uninstall_confirm_title")}
        description={t("shared_runtime.uninstall_confirm_desc")}
        loading={uninstallMutation.isPending}
        onConfirm={async () => {
          await uninstallMutation.mutateAsync();
        }}
      />
    </div>
  );
}

export function WorkspaceRuntimeModeCard({
  workspace,
}: {
  workspace: Workspace;
}) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const [confirmMergeOpen, setConfirmMergeOpen] = React.useState(false);

  const sharedQuery = useQuery({
    queryKey: workspaceQueryKeys.sharedRuntime,
    queryFn: () => workspaceApi.getSharedRuntime(),
    retry: false,
    enabled: !workspace.remoteEnabled,
  });

  const switchMutation = useMutation({
    mutationFn: (vars: { mode: RuntimeModeAction; confirm?: boolean }) =>
      workspaceApi.switchRuntimeMode(workspace.id, vars.mode, vars.confirm ?? false),
    onSuccess: (next, vars) => {
      queryClient.setQueryData(workspaceQueryKeys.detail(workspace.id), next);
      void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
      void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.sharedRuntime });
      setConfirmMergeOpen(false);
      toast.success(
        vars.mode === "clean_orphan"
          ? t("runtime_mode.cleaned_orphan")
          : t("runtime_mode.switched"),
      );
    },
    onError: (error) => {
      if (
        error instanceof ApiError &&
        error.code === 409 &&
        error.errorCode === "ORPHAN_ISOLATED_DIR_EXISTS"
      ) {
        invalidateSharedRuntimeQueriesEvent(queryClient);
      }
      reportSettingsError(error, t("runtime_mode.switch_failed"));
    },
  });

  if (workspace.remoteEnabled) return null;

  const isShared = isWorkspaceSharedRuntime(workspace);
  const shellReady = isWorkspaceShellReady(workspace);
  const sharedReady = sharedQuery.data?.ready === true;

  return (
    <div className="space-y-3 rounded-xl border p-3" data-testid="workspace-runtime-mode-card">
      <div className="flex flex-col gap-2 sm:flex-row sm:items-start sm:justify-between">
        <div className="min-w-0 space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <h2 className="text-sm font-medium">{t("runtime_mode.card_title")}</h2>
            <Badge variant={isShared ? "secondary" : "outline"}>
              {isShared ? t("shared_runtime.badge_shared") : t("shared_runtime.badge_isolated")}
            </Badge>
            {workspace.isolatedLinuxBytes != null && workspace.isolatedLinuxBytes > 0 ? (
              <span className="text-xs text-muted-foreground">
                {formatWorkspaceBytes(workspace.isolatedLinuxBytes)}
              </span>
            ) : null}
          </div>
          <p className="text-xs text-muted-foreground">
            {!shellReady
              ? t("runtime_mode.light_desc")
              : isShared
                ? t("runtime_mode.shared_desc")
                : t("runtime_mode.isolated_desc")}
          </p>
        </div>

        <div className="flex shrink-0 flex-wrap items-center gap-2">
          {!isShared && shellReady && !sharedReady ? (
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={switchMutation.isPending}
              onClick={() => switchMutation.mutate({ mode: "promote_to_shared", confirm: true })}
            >
              {t("runtime_mode.promote_btn")}
            </Button>
          ) : null}
          {!isShared && sharedReady ? (
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={switchMutation.isPending}
              onClick={() =>
                shellReady
                  ? setConfirmMergeOpen(true)
                  : switchMutation.mutate({ mode: "merge_to_shared", confirm: true })
              }
            >
              {t("runtime_mode.merge_shared_btn")}
            </Button>
          ) : null}
          {isShared && shellReady ? (
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={switchMutation.isPending}
              onClick={() => switchMutation.mutate({ mode: "isolated_clone", confirm: true })}
            >
              {t("runtime_mode.clone_isolated_btn")}
            </Button>
          ) : null}
          {isShared ? (
            <Button
              type="button"
              size="sm"
              variant="ghost"
              disabled={switchMutation.isPending}
              onClick={() => switchMutation.mutate({ mode: "isolated_fresh", confirm: true })}
            >
              {t("runtime_mode.fresh_isolated_btn")}
            </Button>
          ) : null}
        </div>
      </div>

      {workspace.hasOrphanIsolatedDir ? (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-amber-500/10 px-3 py-2 text-xs">
          <span className="text-amber-700 dark:text-amber-300">{t("runtime_mode.orphan_desc")}</span>
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={switchMutation.isPending}
            onClick={() => switchMutation.mutate({ mode: "clean_orphan", confirm: true })}
          >
            {t("runtime_mode.clean_orphan_btn")}
          </Button>
        </div>
      ) : null}

      <Dialog open={confirmMergeOpen} onOpenChange={setConfirmMergeOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("runtime_mode.merge_confirm_title")}</DialogTitle>
            <DialogDescription>{t("runtime_mode.merge_confirm_desc")}</DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => setConfirmMergeOpen(false)}>
              {t("files.cancel")}
            </Button>
            <Button
              type="button"
              disabled={switchMutation.isPending}
              onClick={() => switchMutation.mutate({ mode: "merge_to_shared", confirm: true })}
            >
              {t("files.confirm")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
