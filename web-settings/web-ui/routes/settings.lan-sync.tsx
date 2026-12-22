import { useQuery } from "@tanstack/react-query";
import { useSettingsDraft, queueSetting } from "@overlay/hooks/use-settings-draft";
import { useSettingsRead } from "@overlay/hooks/use-settings-read";
import * as React from "react";

import { Copy, Laptop, Plus } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import {
  ConfirmDeleteDialog,
  SettingsField,
  SettingsList,
  SettingsListCard,
  SettingsDialogContent,
  SettingsPageHeader,
  SettingsReadStatus,
  SettingsSwitchRow,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import {
  lanSyncApi,
  looksLikeDeviceId,
  parseAddresses,
  type LanSyncDevice,
  type LanSyncPendingFolder,
} from "@overlay/lib/lansync";
import { workspaceApi, workspaceQueryKeys } from "@overlay/lib/workspace";

type DeviceDraft = {
  id: string;
  name: string;
  addresses: string;
  paused: boolean;
  isNew: boolean;
};

async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    // Fall through to execCommand fallback for non-HTTPS LAN origins.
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

export default function SettingsLanSyncPage() {
  const { t } = useTranslation("settings");
  const { config: state, setConfig: setState, error, retry } = useSettingsRead("lan-sync", lanSyncApi.getState);
  const workspaceList = useQuery({ queryKey: workspaceQueryKeys.list, queryFn: workspaceApi.list, retry: false });
  const workspaces = workspaceList.data ?? [];
  const [nameDraft, setDeviceName] = useSettingsDraft<string | undefined>("lan-device-name", undefined);
  const [editing, setEditing] = React.useState<DeviceDraft | null>(null);
  const [removing, setRemoving] = React.useState<LanSyncDevice | null>(null);
  const [accepting, setAccepting] = React.useState<LanSyncPendingFolder | null>(null);
  const [busy, setBusy] = React.useState(false);

  const reload = () => retry();
  React.useEffect(() => {
    const controller = new AbortController();
    void lanSyncApi.events(next => {
      if (!controller.signal.aborted) setState(next);
    }, controller.signal);
    return () => controller.abort();
  }, [setState]);

  const updateSettings = async (
    patch: Partial<{ enabled: boolean; keepAlive: boolean; deviceName: string }>,
  ) => {
    try {
      const next = await queueSetting("lan-sync", () => lanSyncApi.updateSettings(patch));
      setState(next);
      if (patch.deviceName !== undefined) setDeviceName(current => current === nameDraft ? undefined : current);
    } catch (error) {
      reportSettingsError(error, t("common.save_failed"));
    }
  };

  const handleCopyId = async () => {
    const id = state?.settings.deviceId;
    if (!id) return;
    if (await copyText(id)) {
      toast.success(t("lan_sync.copied"));
    } else {
      toast.error(t("lan_sync.copy_failed"));
    }
  };

  if (!state) {
    return (
      <div className="space-y-6">
        <SettingsPageHeader title={t("lan_sync.title")} description={t("lan_sync.description")} />
        <SettingsReadStatus error={error} retry={retry} />
      </div>
    );
  }

  const { settings } = state;
  const deviceName = nameDraft ?? settings.deviceName;
  const onlineCount = state.devices.filter((device) => device.online).length;
  const statusText = !settings.enabled
    ? t("lan_sync.status_off")
    : settings.missingPermission
      ? t("lan_sync.status_missing_permission")
      : settings.listenError
        ? t("lan_sync.port_busy", { error: settings.listenError })
        : settings.running
          ? t("lan_sync.status_running", { count: onlineCount })
          : t("lan_sync.status_idle");

  const sharedIds = new Set(state.sharedWorkspaceIds ?? []);
  const freeWorkspaces = workspaces.filter((ws) => !ws.remoteEnabled && !sharedIds.has(ws.id));

  return (
    <div className="space-y-6" data-testid="settings-lan-sync-page">
      <SettingsPageHeader title={t("lan_sync.title")} description={t("lan_sync.description")} />

      <SettingsReadStatus error={error} retry={retry} stale />
      <section className="space-y-3 rounded-xl border p-3">
        <SettingsSwitchRow
          label={t("lan_sync.enable")}
          checked={settings.enabled}
          onCheckedChange={(enabled) => void updateSettings({ enabled })}
        />
        <p
          className={
            settings.missingPermission || settings.listenError
              ? "px-1 text-xs text-destructive"
              : "px-1 text-xs text-muted-foreground"
          }
          data-testid="lan-sync-status-text"
        >
          {statusText}
        </p>

        <SettingsSwitchRow
          label={t("lan_sync.keep_alive")}
          checked={settings.keepAlive}
          disabled={!settings.enabled}
          onCheckedChange={(keepAlive) => void updateSettings({ keepAlive })}
        />
        <p className="px-1 text-xs text-muted-foreground">{t("lan_sync.keep_alive_desc")}</p>

        <SettingsField label={t("lan_sync.device_name")}>
          <Input
            value={deviceName}
            aria-invalid={nameDraft !== undefined && !deviceName.trim()}
            onChange={(event) => setDeviceName(event.target.value)}
            onBlur={() => {
              if (nameDraft === undefined) return;
              const trimmed = deviceName.trim();
              if (trimmed === settings.deviceName) setDeviceName(undefined);
              else if (trimmed) {
                void updateSettings({ deviceName: trimmed });
              }
            }}
            onKeyDown={event => {
              if (event.key === "Enter" && !event.nativeEvent.isComposing) event.currentTarget.blur();
              if (event.key === "Escape") setDeviceName(undefined);
            }}
            data-testid="lan-sync-device-name-input"
          />
          {nameDraft !== undefined && !deviceName.trim() && <span role="alert" className="text-xs text-destructive">{t("lan_sync.empty_name")}</span>}
        </SettingsField>
      </section>

      <section className="space-y-2 rounded-xl border p-3" data-testid="lan-sync-my-id-card">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <h2 className="text-sm font-medium">{t("lan_sync.my_device_id")} · {settings.deviceName}</h2>
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={!settings.deviceId}
            onClick={() => void handleCopyId()}
            data-testid="lan-sync-copy-id-btn"
          >
            <Copy className="mr-1.5 size-3.5" />
            {t("lan_sync.copy")}
          </Button>
        </div>
        <p
          className="select-all break-all rounded-md bg-muted/50 px-2.5 py-2 font-mono text-xs"
          data-testid="lan-sync-device-id-text"
        >
          {settings.deviceId ?? "—"}
        </p>
        <p className="text-xs text-muted-foreground">{t("lan_sync.my_device_id_desc")}</p>
      </section>

      {state.pendingDevices.length > 0 || state.pendingFolders.length > 0 ? (
        <section className="space-y-2" data-testid="lan-sync-pending-section">
          <h2 className="text-sm font-medium">{t("lan_sync.pending")}</h2>
          <SettingsList>
            {state.pendingDevices.map((device) => (
              <SettingsListCard
                key={device.id}
                title={t("lan_sync.pending_device", { name: device.name || device.id.slice(0, 7) })}
                description={device.id}
                actions={
                  <>
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      onClick={() =>
                        void lanSyncApi
                          .ignoreDevice(device.id)
                          .then(reload)
                          .catch((error) => reportSettingsError(error, t("common.save_failed")))
                      }
                    >
                      {t("lan_sync.ignore")}
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      onClick={() =>
                        void lanSyncApi
                          .acceptDevice(device.id)
                          .then(reload)
                          .catch((error) => reportSettingsError(error, t("common.save_failed")))
                      }
                    >
                      {t("lan_sync.accept")}
                    </Button>
                  </>
                }
              />
            ))}
            {state.pendingFolders.map((folder) => (
              <SettingsListCard
                key={`${folder.deviceId}/${folder.folderId}`}
                title={t("lan_sync.pending_folder", {
                  device: folder.deviceName || folder.deviceId.slice(0, 7),
                  folder: folder.label || folder.folderId,
                })}
                description={folder.folderId}
                actions={
                  <>
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      onClick={() =>
                        void lanSyncApi
                          .ignoreFolder(folder)
                          .then(reload)
                          .catch((error) => reportSettingsError(error, t("common.save_failed")))
                      }
                    >
                      {t("lan_sync.ignore")}
                    </Button>
                    <Button type="button" size="sm" onClick={() => setAccepting(folder)}>
                      {t("lan_sync.accept")}
                    </Button>
                  </>
                }
              />
            ))}
          </SettingsList>
        </section>
      ) : null}

      <section className="space-y-2" data-testid="lan-sync-devices-section">
        <div className="flex items-center justify-between gap-2">
          <h2 className="text-sm font-medium">{t("lan_sync.devices")}</h2>
          <Button
            type="button"
            size="sm"
            variant="outline"
            onClick={() =>
              setEditing({ id: "", name: "", addresses: "dynamic", paused: false, isNew: true })
            }
            data-testid="lan-sync-add-device-btn"
          >
            <Plus className="mr-1.5 size-3.5" />
            {t("lan_sync.add_device")}
          </Button>
        </div>

        {state.devices.length === 0 ? (
          <div className="rounded-xl border px-3 py-4 text-sm text-muted-foreground">
            {t("lan_sync.no_devices")}
          </div>
        ) : (
          <SettingsList>
            {state.devices.map((device) => (
              <SettingsListCard
                key={device.id}
                title={device.name}
                description={`${device.id.slice(0, 7)} · ${device.addresses.join(", ")}`}
                badges={
                  <Badge variant={device.online && !device.paused ? "default" : "secondary"}>
                    <Laptop className="mr-1 size-3" />
                    {device.paused
                      ? t("lan_sync.paused")
                      : device.online
                        ? t("lan_sync.online")
                        : t("lan_sync.offline")}
                  </Badge>
                }
                actions={
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    onClick={() =>
                      setEditing({
                        id: device.id,
                        name: device.name,
                        addresses: device.addresses.join("\n"),
                        paused: device.paused,
                        isNew: false,
                      })
                    }
                  >
                    {t("lan_sync.edit_device")}
                  </Button>
                }
              />
            ))}
          </SettingsList>
        )}
      </section>

      {editing ? (
        <DeviceDialog
          draft={editing}
          busy={busy}
          onClose={() => setEditing(null)}
          onSave={async (saved) => {
            setBusy(true);
            try {
              await lanSyncApi.saveDevice(saved.id.trim(), {
                name: saved.name.trim(),
                addresses: parseAddresses(saved.addresses),
                ...(saved.isNew ? {} : { paused: saved.paused }),
              });
              setEditing(null);
              await reload();
              toast.success(t("common.saved"));
            } catch (error) {
              reportSettingsError(error, t("common.save_failed"));
            } finally {
              setBusy(false);
            }
          }}
          onRemove={
            editing.isNew
              ? undefined
              : () => {
                  const target = state.devices.find((d) => d.id === editing.id) ?? null;
                  setEditing(null);
                  setRemoving(target);
                }
          }
        />
      ) : null}

      <ConfirmDeleteDialog
        open={removing != null}
        onOpenChange={(open) => {
          if (!open) setRemoving(null);
        }}
        title={t("lan_sync.remove_device")}
        description={t("lan_sync.remove_device_confirm", { name: removing?.name ?? "" })}
        loading={busy}
        onConfirm={async () => {
          if (!removing) return;
          setBusy(true);
          try {
            await lanSyncApi.removeDevice(removing.id);
            setRemoving(null);
            await reload();
          } catch (error) {
            reportSettingsError(error, t("common.delete_failed"));
          } finally {
            setBusy(false);
          }
        }}
      />

      {accepting ? (
        <Dialog
          open
          onOpenChange={(open) => {
            if (!open) setAccepting(null);
          }}
        >
          <SettingsDialogContent>
            <DialogHeader>
              <DialogTitle>{t("lan_sync.choose_workspace")}</DialogTitle>
              <DialogDescription>{t("lan_sync.choose_workspace_desc")}</DialogDescription>
            </DialogHeader>
            <SettingsReadStatus error={workspaceList.error} stale={!!workspaceList.data} retry={() => void workspaceList.refetch()} />
            {!workspaceList.data ? null : freeWorkspaces.length === 0 ? (
              <p className="text-sm text-muted-foreground">{t(workspaces.length ? "lan_sync.all_shared" : "lan_sync.no_free_workspace")}</p>
            ) : (
              <div className="flex max-h-72 flex-col gap-1 overflow-y-auto">
                {freeWorkspaces.map((workspace) => (
                  <Button
                    key={workspace.id}
                    type="button"
                    variant="outline"
                    className="justify-start"
                    disabled={busy}
                    onClick={async () => {
                      setBusy(true);
                      try {
                        await lanSyncApi.acceptFolder(accepting, workspace.id);
                        setAccepting(null);
                        await reload();
                        toast.success(t("common.saved"));
                      } catch (error) {
                        reportSettingsError(error, t("common.save_failed"));
                      } finally {
                        setBusy(false);
                      }
                    }}
                  >
                    {workspace.name}
                  </Button>
                ))}
              </div>
            )}
            <DialogFooter>
              <Button type="button" variant="outline" onClick={() => setAccepting(null)}>
                {t("common.cancel")}
              </Button>
            </DialogFooter>
          </SettingsDialogContent>
        </Dialog>
      ) : null}
    </div>
  );
}

function DeviceDialog({
  draft,
  busy,
  onClose,
  onSave,
  onRemove,
}: {
  draft: DeviceDraft;
  busy: boolean;
  onClose: () => void;
  onSave: (draft: DeviceDraft) => Promise<void>;
  onRemove?: () => void;
}) {
  const { t } = useTranslation("settings");
  const [value, setValue] = React.useState<DeviceDraft>(draft);
  const idValid = !value.isNew || looksLikeDeviceId(value.id);
  const showIdError = value.isNew && value.id.trim().length > 0 && !idValid;

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <SettingsDialogContent>
        <DialogHeader>
          <DialogTitle>
            {draft.isNew ? t("lan_sync.add_device") : t("lan_sync.edit_device")}
          </DialogTitle>
        </DialogHeader>
        <div className="min-h-0 space-y-3 overflow-y-auto px-1">
          <SettingsField label={t("lan_sync.device_id")}>
            <Input
              value={value.id}
              disabled={!value.isNew}
              placeholder={t("lan_sync.device_id_placeholder")}
              className="font-mono text-xs"
              aria-invalid={showIdError}
              onChange={(event) => setValue((prev) => ({ ...prev, id: event.target.value }))}
              data-testid="lan-sync-dialog-device-id"
            />
            {showIdError ? (
              <span className="text-xs text-destructive">{t("lan_sync.invalid_device_id")}</span>
            ) : null}
          </SettingsField>

          <SettingsField label={t("lan_sync.peer_name")}>
            <Input
              value={value.name}
              onChange={(event) => setValue((prev) => ({ ...prev, name: event.target.value }))}
              data-testid="lan-sync-dialog-device-name"
            />
          </SettingsField>

          <SettingsField label={t("lan_sync.addresses")} hint={t("lan_sync.addresses_desc")}>
            <Textarea
              rows={3}
              value={value.addresses}
              className="font-mono text-xs"
              onChange={(event) => setValue((prev) => ({ ...prev, addresses: event.target.value }))}
              data-testid="lan-sync-dialog-addresses"
            />
          </SettingsField>

          {!value.isNew ? (
            <SettingsSwitchRow
              label={t("lan_sync.pause_device")}
              checked={value.paused}
              onCheckedChange={(paused) => setValue((prev) => ({ ...prev, paused }))}
            />
          ) : null}
        </div>
        <DialogFooter className="flex shrink-0 flex-row flex-wrap items-center gap-2">
          {onRemove ? (
            <Button
              type="button"
              variant="ghost"
              className="mr-auto text-destructive hover:text-destructive"
              onClick={onRemove}
            >
              {t("lan_sync.remove_device")}
            </Button>
          ) : null}
          <Button type="button" variant="outline" onClick={onClose}>
            {t("common.cancel")}
          </Button>
          <Button
            type="button"
            disabled={busy || !idValid || value.id.trim().length === 0}
            onClick={() => void onSave(value)}
            data-testid="lan-sync-dialog-save-btn"
          >
            {busy ? t("common.saving") : t("common.save")}
          </Button>
        </DialogFooter>
      </SettingsDialogContent>
    </Dialog>
  );
}
