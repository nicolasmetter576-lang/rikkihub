import * as React from "react";

import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Copy, RefreshCw } from "lucide-react";
import { Link } from "react-router";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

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
import { Textarea } from "~/components/ui/textarea";
import { ApiError } from "~/services/api";
import {
  ConfirmDeleteDialog,
  SettingsSegmented,
  SettingsSwitchRow,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import {
  LAN_SYNC_INTERVALS,
  conflictOriginal,
  intervalParts,
  lanSyncApi,
  type LanSyncFolder,
  type LanSyncFolderPatch,
  type LanSyncFolderStatus,
  type LanSyncFolderType,
  type LanSyncMode,
  type LanSyncVersion,
} from "@overlay/lib/lansync";
import { formatWorkspaceBytes, workspaceApi } from "@overlay/lib/workspace";

const IGNORE_FILE = ".stignore";

export const workspaceLanSyncKey = (workspaceId: string) =>
  ["workspaces", workspaceId, "lansync"] as const;
const lanSyncStateKey = ["lansync", "state"] as const;

async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    // Fall through for plain HTTP LAN origins.
  }
  try {
    const area = document.createElement("textarea");
    area.value = text;
    area.style.position = "fixed";
    area.style.opacity = "0";
    document.body.appendChild(area);
    area.select();
    const ok = document.execCommand("copy");
    document.body.removeChild(area);
    return ok;
  } catch {
    return false;
  }
}

function formatTimestamp(ms: number): string {
  try {
    return new Date(ms).toLocaleString();
  } catch {
    return String(ms);
  }
}

export function WorkspaceLanSync({ workspaceId, ref }: { workspaceId: string; ref?: React.Ref<HTMLDivElement> }) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const [syncingNow, setSyncingNow] = React.useState(false);
  const [sharingBusy, setSharingBusy] = React.useState(false);
  const [conflictsOpen, setConflictsOpen] = React.useState(false);
  const [ignoreOpen, setIgnoreOpen] = React.useState(false);
  const [versionsOpen, setVersionsOpen] = React.useState(false);
  const [unshareOpen, setUnshareOpen] = React.useState(false);

  const wsQuery = useQuery({
    queryKey: workspaceLanSyncKey(workspaceId),
    queryFn: () => lanSyncApi.getWorkspace(workspaceId),
  });

  const stateQuery = useQuery({
    queryKey: lanSyncStateKey,
    queryFn: () => lanSyncApi.getState(),
  });

  const folder = wsQuery.data?.folder ?? null;
  const status = wsQuery.data?.status ?? null;
  const conflictsCount = wsQuery.data?.conflicts ?? 0;
  const bookMode = wsQuery.data?.bookMode === true;
  const devices = stateQuery.data?.devices ?? [];

  const refresh = React.useCallback(async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: workspaceLanSyncKey(workspaceId) }),
      queryClient.invalidateQueries({ queryKey: lanSyncStateKey }),
    ]);
  }, [queryClient, workspaceId]);

  // Follow live status changes while this workspace is shared.
  React.useEffect(() => {
    if (!folder) return;
    const controller = new AbortController();
    void lanSyncApi.events((next) => {
      queryClient.setQueryData(lanSyncStateKey, next);
      void queryClient.invalidateQueries({ queryKey: workspaceLanSyncKey(workspaceId) });
    }, controller.signal);
    return () => controller.abort();
  }, [folder?.folderId, queryClient, workspaceId]);

  const applyPatch = async (patch: LanSyncFolderPatch) => {
    try {
      const updated = await lanSyncApi.updateFolder(workspaceId, patch);
      queryClient.setQueryData(workspaceLanSyncKey(workspaceId), updated);
    } catch (error) {
      reportSettingsError(error, t("lansync.action_failed"));
    }
  };

  const handleShare = async () => {
    setSharingBusy(true);
    try {
      const updated = await lanSyncApi.share(workspaceId);
      queryClient.setQueryData(workspaceLanSyncKey(workspaceId), updated);
      await queryClient.invalidateQueries({ queryKey: lanSyncStateKey });
    } catch (error) {
      reportSettingsError(error, t("lansync.action_failed"));
    } finally {
      setSharingBusy(false);
    }
  };

  const handleUnshare = async () => {
    setSharingBusy(true);
    try {
      await lanSyncApi.unshare(workspaceId);
      setUnshareOpen(false);
      await refresh();
    } catch (error) {
      reportSettingsError(error, t("lansync.action_failed"));
    } finally {
      setSharingBusy(false);
    }
  };

  const handleSyncNow = async () => {
    setSyncingNow(true);
    try {
      const { result } = await lanSyncApi.syncNow(workspaceId);
      toast.info(t(`lansync.result_${result}`));
      await refresh();
    } catch (error) {
      reportSettingsError(error, t("lansync.action_failed"));
    } finally {
      setSyncingNow(false);
    }
  };

  const handleCopyFolderId = async () => {
    if (!folder) return;
    if (await copyText(folder.folderId)) {
      toast.success(t("lansync.copied"));
    } else {
      toast.error(t("lansync.copy_failed"));
    }
  };

  if (wsQuery.data?.remote) return null;

  return (
    <div ref={ref} className="space-y-3 rounded-xl border p-3" data-testid="workspace-lansync-card">
      <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
        <div className="min-w-0 space-y-0.5">
          <h2 className="text-sm font-medium">{t("lansync.title")}</h2>
          <p className="text-xs text-muted-foreground">
            {folder ? folderStateLabel(folder, status, t) : t("lansync.desc")}
          </p>
        </div>
        {folder ? (
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={syncingNow || status?.syncing === true}
            onClick={() => void handleSyncNow()}
            data-testid="workspace-lansync-sync-now-btn"
          >
            <RefreshCw className={`mr-1.5 size-3.5 ${syncingNow || status?.syncing ? "animate-spin" : ""}`} />
            {syncingNow || status?.syncing ? t("lansync.syncing") : t("lansync.sync_now")}
          </Button>
        ) : (
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={sharingBusy || wsQuery.isLoading}
            onClick={() => void handleShare()}
            data-testid="workspace-lansync-share-btn"
          >
            {t("lansync.share")}
          </Button>
        )}
      </div>

      {!folder ? (
        <p className="text-xs text-muted-foreground">{t("lansync.share_desc")}</p>
      ) : (
        <div className="space-y-3 border-t pt-3">
          <div className="space-y-1 text-xs text-muted-foreground">
            <p>
              {folder.lastSyncedAt != null
                ? t("lansync.last_synced", { time: formatTimestamp(folder.lastSyncedAt) })
                : t("lansync.never_synced")}
            </p>
            {status && Object.keys(status.failed).length > 0 ? (
              <p className="text-destructive">
                {t("lansync.failed_files", { count: Object.keys(status.failed).length })}
              </p>
            ) : null}
            {status && status.deferred > 0 ? (
              <p>{t("lansync.deferred_files", { count: status.deferred })}</p>
            ) : null}
            {status?.watchLimited ? <p>{t("lansync.watch_limited")}</p> : null}
          </div>

          <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border px-3 py-2">
            <div className="min-w-0">
              <p className="text-xs text-muted-foreground">{t("lansync.folder_id")}</p>
              <p className="select-all font-mono text-xs" data-testid="workspace-lansync-folder-id">
                {folder.folderId}
              </p>
            </div>
            <Button type="button" size="sm" variant="ghost" onClick={() => void handleCopyFolderId()}>
              <Copy className="mr-1 size-3.5" />
              {t("lansync.copy")}
            </Button>
          </div>

          <SettingsSwitchRow
            label={t("lansync.pause")}
            checked={folder.paused}
            onCheckedChange={(paused) => void applyPatch({ paused })}
          />

          <div className="space-y-2">
            <div className="flex items-center justify-between gap-2">
              <span className="text-sm font-medium">{t("lansync.share_with")}</span>
              <Link
                to="/settings/lan-sync"
                className="text-xs text-primary underline-offset-4 hover:underline"
              >
                {t("lansync.go_settings")}
              </Link>
            </div>
            {devices.length === 0 ? (
              <p className="rounded-md border px-3 py-2 text-xs text-muted-foreground">
                {t("lansync.no_devices")}
              </p>
            ) : (
              <div className="flex flex-col gap-1 rounded-md border p-2">
                {devices.map((device) => {
                  const checked = folder.devices.includes(device.id);
                  return (
                    <label
                      key={device.id}
                      className="flex items-center justify-between gap-2 rounded-sm px-1 py-1.5 text-sm"
                    >
                      <span className="flex min-w-0 items-center gap-2">
                        <Checkbox
                          checked={checked}
                          onCheckedChange={(next) => {
                            const updated =
                              next === true
                                ? [...folder.devices, device.id]
                                : folder.devices.filter((id) => id !== device.id);
                            void applyPatch({ devices: updated });
                          }}
                        />
                        <span className="truncate">{device.name}</span>
                      </span>
                      <Badge variant={device.online && !device.paused ? "default" : "secondary"}>
                        {device.paused
                          ? t("lansync.paused")
                          : device.online
                            ? t("lansync.online")
                            : t("lansync.offline")}
                      </Badge>
                    </label>
                  );
                })}
              </div>
            )}
          </div>

          <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
            <span className="text-sm font-medium">{t("lansync.folder_type")}</span>
            <SettingsSegmented<LanSyncFolderType>
              value={folder.type}
              onChange={(type) => void applyPatch({ type })}
              options={[
                { value: "send_receive", label: t("lansync.type_send_receive") },
                { value: "send_only", label: t("lansync.type_send_only") },
                { value: "receive_only", label: t("lansync.type_receive_only") },
              ]}
            />
          </div>

          <div className="space-y-2">
            <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
              <span className="text-sm font-medium">{t("lansync.mode")}</span>
              <SettingsSegmented<LanSyncMode>
                value={folder.syncMode}
                onChange={(syncMode) => void applyPatch({ syncMode })}
                options={[
                  { value: "auto", label: t("lansync.mode_auto") },
                  { value: "scheduled", label: t("lansync.mode_scheduled") },
                  { value: "manual", label: t("lansync.mode_manual") },
                ]}
              />
            </div>
            <p className="text-xs text-muted-foreground">
              {folder.syncMode === "auto"
                ? t("lansync.mode_auto_desc")
                : t("lansync.mode_paused_desc")}
            </p>
            {folder.syncMode === "scheduled" ? (
              <div className="flex flex-wrap items-center gap-1.5">
                <span className="mr-1 text-xs text-muted-foreground">{t("lansync.interval")}</span>
                {LAN_SYNC_INTERVALS.map((minutes) => {
                  const parts = intervalParts(minutes);
                  const selected = folder.syncIntervalMinutes === minutes;
                  return (
                    <Button
                      key={minutes}
                      type="button"
                      size="sm"
                      variant={selected ? "default" : "outline"}
                      className="h-7 px-2.5 text-xs"
                      onClick={() => void applyPatch({ syncIntervalMinutes: minutes })}
                    >
                      {t(`lansync.interval_${parts.unit}`, { value: parts.value })}
                    </Button>
                  );
                })}
              </div>
            ) : null}
          </div>

          <div className="flex flex-wrap items-center gap-2 border-t pt-3">
            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={() => setConflictsOpen(true)}
              data-testid="workspace-lansync-conflicts-btn"
            >
              {t("lansync.conflicts")}
              {conflictsCount > 0 ? (
                <Badge variant="destructive" className="ml-1.5">
                  {conflictsCount}
                </Badge>
              ) : null}
            </Button>
            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={() => setIgnoreOpen(true)}
              data-testid="workspace-lansync-ignore-btn"
            >
              {t("lansync.ignore_rules")}
            </Button>
            {!bookMode ? (
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => setVersionsOpen(true)}
                data-testid="workspace-lansync-versions-btn"
              >
                {t("lansync.versions")}
              </Button>
            ) : null}
            <Button
              type="button"
              size="sm"
              variant="ghost"
              className="ml-auto text-destructive hover:text-destructive"
              onClick={() => setUnshareOpen(true)}
              data-testid="workspace-lansync-unshare-btn"
            >
              {t("lansync.unshare")}
            </Button>
          </div>
        </div>
      )}

      {conflictsOpen ? (
        <ConflictsDialog
          workspaceId={workspaceId}
          onClose={() => setConflictsOpen(false)}
          onChanged={() => void refresh()}
        />
      ) : null}

      {ignoreOpen ? (
        <IgnoreRulesDialog workspaceId={workspaceId} onClose={() => setIgnoreOpen(false)} />
      ) : null}

      {versionsOpen ? (
        <VersionsDialog workspaceId={workspaceId} onClose={() => setVersionsOpen(false)} />
      ) : null}

      <ConfirmDeleteDialog
        open={unshareOpen}
        onOpenChange={setUnshareOpen}
        title={t("lansync.unshare")}
        description={t("lansync.unshare_confirm")}
        loading={sharingBusy}
        onConfirm={handleUnshare}
      />
    </div>
  );
}

function folderStateLabel(
  folder: LanSyncFolder,
  status: LanSyncFolderStatus | null,
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  if (folder.paused || (status?.state === "paused" && folder.syncMode === "auto")) {
    return t("lansync.paused");
  }
  if (!status || status.state === "not_running") {
    return status?.syncing ? t("lansync.syncing") : t("lansync.state_not_running");
  }
  if (status.error) {
    return t("lansync.state_error", { error: status.error });
  }
  if (status.state === "scanning") {
    return t("lansync.state_scanning");
  }
  if (status.state === "syncing" || status.needFiles > 0) {
    return t("lansync.state_syncing", { count: status.needFiles });
  }
  return t("lansync.state_idle");
}

function ConflictsDialog({
  workspaceId,
  onClose,
  onChanged,
}: {
  workspaceId: string;
  onClose: () => void;
  onChanged: () => void;
}) {
  const { t } = useTranslation("workspace");
  const [items, setItems] = React.useState<string[] | null>(null);
  const [busyPath, setBusyPath] = React.useState<string | null>(null);

  const load = React.useCallback(async () => {
    try {
      setItems(await lanSyncApi.conflicts(workspaceId));
    } catch (error) {
      reportSettingsError(error, t("lansync.action_failed"));
      setItems([]);
    }
  }, [t, workspaceId]);

  React.useEffect(() => {
    void load();
  }, [load]);

  const keepOriginal = async (copy: string) => {
    setBusyPath(copy);
    try {
      await workspaceApi.deleteFile(workspaceId, "FILES", copy, false);
      await load();
      onChanged();
    } catch (error) {
      reportSettingsError(error, t("lansync.action_failed"));
    } finally {
      setBusyPath(null);
    }
  };

  const useCopy = async (copy: string) => {
    const original = conflictOriginal(copy);
    if (!original) return;
    setBusyPath(copy);
    try {
      await workspaceApi.moveFile(workspaceId, copy, original, true);
      await load();
      onChanged();
    } catch (error) {
      reportSettingsError(error, t("lansync.action_failed"));
    } finally {
      setBusyPath(null);
    }
  };

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="flex max-h-[85vh] flex-col">
        <DialogHeader>
          <DialogTitle>{t("lansync.conflicts")}</DialogTitle>
          <DialogDescription>
            {items && items.length > 0
              ? t("lansync.conflicts_count", { count: items.length })
              : t("lansync.no_conflicts")}
          </DialogDescription>
        </DialogHeader>
        <div className="min-h-0 flex-1 space-y-2 overflow-y-auto">
          {items == null ? (
            <p className="text-sm text-muted-foreground">{t("lansync.loading")}</p>
          ) : items.length === 0 ? (
            <p className="text-sm text-muted-foreground">{t("lansync.no_conflicts")}</p>
          ) : (
            items.map((copy) => {
              const original = conflictOriginal(copy);
              const busy = busyPath === copy;
              return (
                <div key={copy} className="space-y-1.5 rounded-md border p-2.5">
                  <p className="break-all font-mono text-xs">{copy}</p>
                  <div className="flex flex-wrap gap-2">
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={busy}
                      onClick={() => void keepOriginal(copy)}
                    >
                      {t("lansync.conflict_keep_original")}
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      disabled={busy || !original}
                      onClick={() => void useCopy(copy)}
                    >
                      {t("lansync.conflict_use_copy")}
                    </Button>
                  </div>
                </div>
              );
            })
          )}
        </div>
        <DialogFooter>
          <Button type="button" variant="outline" onClick={onClose}>
            {t("lansync.close")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function IgnoreRulesDialog({
  workspaceId,
  onClose,
}: {
  workspaceId: string;
  onClose: () => void;
}) {
  const { t } = useTranslation("workspace");
  const [content, setContent] = React.useState("");
  const [loading, setLoading] = React.useState(true);
  const [saving, setSaving] = React.useState(false);

  React.useEffect(() => {
    let active = true;
    workspaceApi
      .readFile(workspaceId, "FILES", IGNORE_FILE)
      .then((file) => {
        if (active) setContent(file.content);
      })
      .catch((error) => {
        if (!active) return;
        if (error instanceof ApiError && error.code === 404) {
          setContent("");
        } else {
          reportSettingsError(error, t("lansync.action_failed"));
        }
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => {
      active = false;
    };
  }, [t, workspaceId]);

  const handleSave = async () => {
    setSaving(true);
    try {
      await workspaceApi.writeFile(workspaceId, IGNORE_FILE, content);
      toast.success(t("lansync.saved"));
      onClose();
    } catch (error) {
      reportSettingsError(error, t("lansync.action_failed"));
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{t("lansync.ignore_rules")}</DialogTitle>
          <DialogDescription>{t("lansync.ignore_rules_desc")}</DialogDescription>
        </DialogHeader>
        {loading ? (
          <p className="text-sm text-muted-foreground">{t("lansync.loading")}</p>
        ) : (
          <Textarea
            rows={8}
            value={content}
            placeholder={t("lansync.ignore_rules_placeholder")}
            className="font-mono text-xs"
            onChange={(event) => setContent(event.target.value)}
            data-testid="workspace-lansync-ignore-textarea"
          />
        )}
        <DialogFooter>
          <Button type="button" variant="outline" onClick={onClose}>
            {t("lansync.cancel")}
          </Button>
          <Button type="button" disabled={loading || saving} onClick={() => void handleSave()}>
            {t("lansync.save")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function VersionsDialog({
  workspaceId,
  onClose,
}: {
  workspaceId: string;
  onClose: () => void;
}) {
  const { t } = useTranslation("workspace");
  const [versions, setVersions] = React.useState<LanSyncVersion[] | null>(null);
  const [restoring, setRestoring] = React.useState<string | null>(null);

  React.useEffect(() => {
    let active = true;
    lanSyncApi
      .versions(workspaceId)
      .then((list) => {
        if (active) setVersions(list);
      })
      .catch((error) => {
        if (active) {
          reportSettingsError(error, t("lansync.action_failed"));
          setVersions([]);
        }
      });
    return () => {
      active = false;
    };
  }, [t, workspaceId]);

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="flex max-h-[85vh] flex-col">
        <DialogHeader>
          <DialogTitle>{t("lansync.versions")}</DialogTitle>
          <DialogDescription>{t("lansync.versions_desc")}</DialogDescription>
        </DialogHeader>
        <div className="min-h-0 flex-1 space-y-2 overflow-y-auto">
          {versions == null ? (
            <p className="text-sm text-muted-foreground">{t("lansync.loading")}</p>
          ) : versions.length === 0 ? (
            <p className="text-sm text-muted-foreground">{t("lansync.no_versions")}</p>
          ) : (
            versions.map((version) => (
              <div
                key={version.name}
                className="flex items-center justify-between gap-2 rounded-md border px-3 py-2"
              >
                <div className="min-w-0">
                  <p className="truncate text-sm font-medium">{version.path}</p>
                  <p className="text-xs text-muted-foreground">
                    {formatTimestamp(version.savedAt)} · {formatWorkspaceBytes(version.size)}
                  </p>
                </div>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={restoring === version.name}
                  onClick={async () => {
                    setRestoring(version.name);
                    try {
                      await lanSyncApi.restoreVersion(workspaceId, version.name);
                      toast.success(t("lansync.restored"));
                    } catch (error) {
                      reportSettingsError(error, t("lansync.action_failed"));
                    } finally {
                      setRestoring(null);
                    }
                  }}
                >
                  {t("lansync.restore")}
                </Button>
              </div>
            ))
          )}
        </div>
        <DialogFooter>
          <Button type="button" variant="outline" onClick={onClose}>
            {t("lansync.close")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
