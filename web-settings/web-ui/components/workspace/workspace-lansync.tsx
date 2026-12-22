import { formatEpochMillis } from "@overlay/lib/storage-utils";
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
import { panelSession, usePanelDraft } from "~/hooks/use-panel-draft";
import api, { ApiError } from "~/services/api";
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
  type LanSyncWorkspace,
} from "@overlay/lib/lansync";
import { validFileRevision } from "@overlay/lib/workspace-editor-session";
import { workspaceEditorErrorKey } from "@overlay/lib/workspace-editor-errors";
import { detectWorkspaceFileKind, formatWorkspaceBytes, joinWorkspacePath, parentWorkspacePath, workspaceApi, workspaceFileUrl } from "@overlay/lib/workspace";

const IGNORE_FILE = ".stignore";

export const workspaceLanSyncKey = (workspaceId: string) =>
  ["workspaces", workspaceId, "lansync"] as const;
const lanSyncStateKey = ["lansync", "state"] as const;

async function copyText(text: string, source?: HTMLTextAreaElement | null): Promise<boolean> {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    // Fall through for plain HTTP LAN origins.
  }
  try {
    if (source) {
      const { selectionStart, selectionEnd, scrollTop } = source;
      source.focus({ preventScroll: true });
      source.select();
      try {
        return document.execCommand("copy");
      } finally {
        source.setSelectionRange(selectionStart, selectionEnd);
        source.scrollTop = scrollTop;
      }
    }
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

type FolderChanges = {
  values: Omit<LanSyncFolderPatch, "devices">;
  devices: Record<string, boolean>;
  failed?: boolean;
};

function applyDeviceChoices(devices: string[], choices: Record<string, boolean>) {
  const selected = new Set(devices);
  for (const [id, share] of Object.entries(choices)) {
    if (share) selected.add(id);
    else selected.delete(id);
  }
  return [...selected];
}

function unconfirmedChanges(edits: FolderChanges, folder: LanSyncFolder): FolderChanges | undefined {
  const values = Object.fromEntries(Object.entries(edits.values).filter(([key, value]) =>
    folder[key as keyof FolderChanges["values"]] !== value));
  const devices = Object.fromEntries(Object.entries(edits.devices).filter(([id, share]) =>
    folder.devices.includes(id) !== share));
  if (Object.keys(values).length + Object.keys(devices).length === 0) return undefined;
  return { ...edits, values, devices };
}

export function WorkspaceLanSync({ workspaceId, ref }: { workspaceId: string; ref?: React.Ref<HTMLDivElement> }) {
  const { t, i18n } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const [syncingNow, setSyncingNow] = React.useState(false);
  const [sharingBusy, setSharingBusy] = React.useState(false);
  const [conflictsOpen, setConflictsOpen] = React.useState(false);
  const [ignoreOpen, setIgnoreOpen] = React.useState(false);
  const [ignoreDraft, setIgnoreDraft] = React.useState<string | null>(null);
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

  const confirmed = wsQuery.data?.folder;
  const folderId = confirmed?.folderId;
  const [edits, setEdits] = usePanelDraft<FolderChanges>(JSON.stringify(["lan-sync", workspaceId, folderId]));
  const savingChanges = !!edits && !edits.failed;
  const folder = confirmed && edits ? {
    ...confirmed,
    ...edits.values,
    devices: applyDeviceChoices(confirmed.devices, edits.devices),
  } : confirmed;
  const status = wsQuery.data?.status ?? null;
  const conflictsCount = wsQuery.data?.conflicts ?? 0;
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

  // This queue lives in the signed-in tab. A second view edits the same pending
  // choices, even while the first view's PUT is still waiting for its reply.
  const applyPatch = async (patch: FolderChanges["values"], device?: { id: string; share: boolean }) => {
    const job: { next?: FolderChanges } = {};
    const session = panelSession();
    const key = workspaceLanSyncKey(workspaceId);
    setEdits((previous) => {
      const next = {
        values: { ...previous?.values, ...patch },
        devices: device ? { ...previous?.devices, [device.id]: device.share } : previous?.devices ?? {},
      };
      if (!previous || previous.failed) job.next = next;
      return next;
    });
    while (job.next) {
      const submitted = job.next;
      job.next = undefined;
      const current = queryClient.getQueryData<LanSyncWorkspace>(key)?.folder;
      if (session !== panelSession()) return;
      if (!current || current.folderId !== folderId) {
        setEdits((latest) => latest && { ...latest, failed: true });
        return;
      }
      let result: LanSyncFolder | null = null;
      try {
        const updated = await lanSyncApi.updateFolder(workspaceId, {
          ...submitted.values,
          ...(Object.keys(submitted.devices).length ? { devices: applyDeviceChoices(current.devices, submitted.devices) } : {}),
        });
        if (session !== panelSession()) return;
        const active = queryClient.getQueryData<LanSyncWorkspace>(key);
        if (active && active.folder?.folderId !== folderId) {
          setEdits((latest) => latest && { ...latest, failed: true });
          return;
        }
        await queryClient.cancelQueries({ queryKey: key });
        if (session !== panelSession()) return;
        if (updated.folder?.folderId === folderId) {
          result = updated.folder;
          queryClient.setQueryData(key, updated);
        }
      } catch (error) {
        if (session !== panelSession()) return;
        reportSettingsError(error, t("lansync.action_failed"));
      }
      setEdits((latest) => {
        if (!latest) return undefined;
        const remaining = result ? unconfirmedChanges(latest, result) : latest;
        if (!remaining) return undefined;
        if (latest === submitted) return { ...remaining, failed: true };
        job.next = remaining;
        return remaining;
      });
    }
  };

  const checkChanges = async () => {
    const next = await wsQuery.refetch();
    const readBack = next.data?.folder;
    if (next.isSuccess && readBack?.folderId === folderId && readBack) {
      setEdits((latest) => latest && latest === edits ? unconfirmedChanges(latest, readBack) : latest);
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
      setEdits(undefined);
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
  const queryStatus = (query: typeof wsQuery | typeof stateQuery) => query.isError ? (
    <p role="alert" className="flex items-center gap-2 text-sm text-destructive">
      {t("lansync.unavailable")}
      <Button size="sm" variant="outline" onClick={() => void query.refetch()}>{t("chat_panel.retry")}</Button>
    </p>
  ) : query.isPending ? <p role="status" className="text-sm">{t("lansync.loading")}</p> : null;
  const changedDevices = Object.keys(edits?.devices ?? {}).map((id) =>
    devices.find((device) => device.id === id)?.name || id);
  if (!wsQuery.data || (!folder && wsQuery.isError)) return (
    <div ref={ref} className="space-y-2 p-3">
      <h2 className="text-sm font-medium">{t("lansync.title")}</h2>
      {queryStatus(wsQuery)}
    </div>
  );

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

      {queryStatus(wsQuery)}
      {!folder ? (
        <p className="text-xs text-muted-foreground">{t("lansync.share_desc")}</p>
      ) : (
        <div className="space-y-3 border-t pt-3">
          <div className="space-y-1 text-xs text-muted-foreground">
            <p>
              {folder.lastSyncedAt != null
                ? t("lansync.last_synced", { time: formatEpochMillis(folder.lastSyncedAt, i18n.language) })
                : t("lansync.never_synced")}
            </p>
            {status && Object.keys(status.failed).length > 0 ? (
              <details className="text-destructive">
                <summary className="cursor-pointer">{t("lansync.failed_files", { count: Object.keys(status.failed).length })}</summary>
                {Object.entries(status.failed).map(([file, reason]) => <p key={file} className="break-all">{file} · {reason}</p>)}
                <Button size="sm" variant="outline" disabled={syncingNow} onClick={() => void handleSyncNow()}>{t("chat_panel.retry")}</Button>
              </details>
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
            {queryStatus(stateQuery)}
            {savingChanges ? <p role="status" className="text-xs">{t("files.saving")}</p> : null}
            {edits?.failed ? (
              <div role="alert" className="flex flex-wrap items-center gap-2 text-xs text-destructive">
                {t("lansync.unconfirmed")} {changedDevices.join(", ")}
                <Button size="sm" variant="outline" onClick={() => void applyPatch({})}>{t("chat_panel.retry")}</Button>
                <Button size="sm" variant="ghost" onClick={() => void checkChanges()}>{t("lansync.read_current")}</Button>
                <Button size="sm" variant="ghost" onClick={() => setEdits(undefined)}>{t("editor_state.discard")}</Button>
              </div>
            ) : null}
            {!stateQuery.data || (!devices.length && stateQuery.isError) ? null : devices.length === 0 ? (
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
                          onCheckedChange={(next) => void applyPatch({}, { id: device.id, share: next === true })}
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
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => setVersionsOpen(true)}
                data-testid="workspace-lansync-versions-btn"
              >
                {t("lansync.versions")}
              </Button>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              className="ml-auto text-destructive hover:text-destructive"
              disabled={savingChanges}
              onClick={() => setUnshareOpen(true)}
              data-testid="workspace-lansync-unshare-btn"
            >
              {t("lansync.unshare")}
            </Button>
          </div>
        </div>
      )}

      {conflictsOpen ? (
        <SyncFilesDialog
          kind="conflicts"
          supportsResolve={wsQuery.data.supportsResolve}
          workspaceId={workspaceId}
          onClose={() => setConflictsOpen(false)}
          onChanged={() => void refresh()}
        />
      ) : null}

      {ignoreOpen ? (
        <IgnoreRulesDialog workspaceId={workspaceId} draft={ignoreDraft} setDraft={setIgnoreDraft}
          onClose={() => setIgnoreOpen(false)} />
      ) : null}

      {versionsOpen ? (
        <SyncFilesDialog
          kind="versions"
          supportsResolve={wsQuery.data.supportsResolve}
          workspaceId={workspaceId}
          onClose={() => setVersionsOpen(false)}
          onChanged={() => void refresh()}
        />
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

function IgnoreRulesDialog({
  workspaceId,
  draft,
  setDraft,
  onClose,
}: {
  workspaceId: string;
  draft: string | null;
  setDraft: React.Dispatch<React.SetStateAction<string | null>>;
  onClose: () => void;
}) {
  const { t } = useTranslation("workspace");
  const [base, setBase] = React.useState<{ content: string; revision?: string } | null>();
  const draftRef = React.useRef(draft);
  draftRef.current = draft;
  const [error, setError] = React.useState<string | null>(null);
  const [loading, setLoading] = React.useState(true);
  const [saving, setSaving] = React.useState(false);
  const [compare, setCompare] = React.useState(false);
  const [previous, setPrevious] = usePanelDraft<string>(JSON.stringify(["lan-sync-rules-previous", workspaceId]));
  const [legacyWrite, setLegacyWrite] = React.useState(false);
  const textarea = React.useRef<HTMLTextAreaElement>(null);
  const readSequence = React.useRef(0);
  const writeInFlight = React.useRef(false);
  const mounted = React.useRef(true);

  const read = React.useCallback(async () => {
    const seq = ++readSequence.current;
    setLegacyWrite(false);
    setLoading(true);
    setError(null);
    try {
      const file = await workspaceApi.readFile(workspaceId, "FILES", IGNORE_FILE);
      if (seq !== readSequence.current) return;
      setBase(file);
      setCompare(draftRef.current !== null && draftRef.current !== file.content);
    } catch (error) {
      if (seq !== readSequence.current) return;
      if (error instanceof ApiError && error.code === 404) {
        let missing = error.errorCode === "FILE_NOT_FOUND";
        if (!error.errorCode) {
          // A legacy 404 may refer to the workspace. Confirm its root before offering exclusive creation.
          const root = await workspaceApi.listFiles(workspaceId, "FILES", "").catch(() => null);
          if (seq !== readSequence.current) return;
          missing = !!root && !root.entries.some((entry) => entry.path === IGNORE_FILE);
        }
        if (missing) {
          setBase(null);
          setCompare(false);
          return;
        }
      }
      setError(workspaceEditorErrorKey(error, "lansync.unavailable"));
    } finally {
      if (seq === readSequence.current) setLoading(false);
    }
  }, [workspaceId]);
  React.useEffect(() => {
    mounted.current = true;
    if (!writeInFlight.current) void read();
    return () => { mounted.current = false; ++readSequence.current; };
  }, [read]);

  const content = draft ?? base?.content ?? "";
  const handleSave = async () => {
    if (base === undefined || loading || writeInFlight.current || error) return;
    writeInFlight.current = true;
    setSaving(true);
    const legacy = base !== null && !validFileRevision(base.revision);
    let calculated = false;
    try {
      let revision = base?.revision;
      if (legacy) {
        const latest = await workspaceApi.readFile(workspaceId, "FILES", IGNORE_FILE);
        if (!mounted.current) return;
        if (latest.content !== base.content) {
          setDraft((text) => text ?? content);
          setBase(latest);
          setLegacyWrite(false);
          setCompare(true);
          return;
        }
        revision = validFileRevision(latest.revision) ? latest.revision : undefined;
        if (!revision && !legacyWrite) {
          if (globalThis.crypto?.subtle) {
            const url = workspaceFileUrl(workspaceId, "FILES", IGNORE_FILE).slice("/api/".length);
            const raw = await api.getBytes(url, { cache: "no-store", retry: 0 }).catch(() => null);
            if (!mounted.current) return;
            if (raw) {
              const normalized = new TextDecoder("utf-8", { fatal: true }).decode(raw).replace(/\r\n?/g, "\n");
              if (normalized !== latest.content) {
                setError("editor_state.conflict");
                return;
              }
              const digest = await crypto.subtle.digest("SHA-256", raw);
              revision = Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, "0")).join("");
              calculated = true;
            }
          }
          if (!revision) {
            setLegacyWrite(true);
            return;
          }
        }
        if (!mounted.current) return;
        setPrevious(latest.content);
      }
      const saved = base === null
        ? await workspaceApi.createFile(workspaceId, IGNORE_FILE, content)
        : await workspaceApi.writeFile(workspaceId, IGNORE_FILE, content, revision);
      if (!mounted.current) return;
      if (draftRef.current === draft || draftRef.current === content) {
        toast.success(t("lansync.saved"));
        if (legacy) {
          setLegacyWrite(false);
          setBase({ revision: saved.revision, content });
          setCompare(false);
        } else {
          setDraft(null);
          onClose();
        }
      } else {
        setBase({ revision: saved.revision, content });
        setCompare(false);
        toast.info(t("lansync.saved_earlier"));
        if (!validFileRevision(saved.revision)) await read();
      }
    } catch (error) {
      if (!mounted.current) return;
      if (calculated && error instanceof ApiError && error.code === 400 && (!error.errorCode || error.errorCode === "FILE_INVALID_REQUEST")) {
        setLegacyWrite(true);
        return;
      }
      setError(workspaceEditorErrorKey(error, "lansync.unconfirmed"));
      reportSettingsError(error, t("lansync.action_failed"));
    } finally {
      writeInFlight.current = false;
      setSaving(false);
    }
  };

  return (
    <Dialog open onOpenChange={(open) => { if (!open) onClose(); }}>
      <DialogContent className="max-h-[92dvh] overflow-y-auto sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>{t("lansync.ignore_rules")}</DialogTitle>
          <DialogDescription>{t("lansync.ignore_rules_desc")}</DialogDescription>
        </DialogHeader>
        {loading ? <p role="status">{t("lansync.loading")}</p> : error ? (
          <p role="alert" className="text-sm text-destructive">{t(error)}</p>
        ) : base === null ? <p className="text-sm">{t("lansync.new_rules")}</p> : null}
        {legacyWrite && <p role="alert" className="text-sm">{t("lansync.legacy_rules")}</p>}
        {previous !== undefined && (
          <details className="text-sm">
            <summary className="cursor-pointer">{t("lansync.previous")}</summary>
            <Textarea readOnly className="max-h-40 font-mono text-xs" value={previous} />
          </details>
        )}
        {compare && base ? (
          <label className="space-y-1 text-sm">{t("lansync.merge_rules")}
            <Textarea readOnly value={base.content} className="max-h-44 font-mono text-xs" />
          </label>
        ) : null}
        <Textarea
          ref={textarea}
          rows={8}
          aria-label={t("lansync.ignore_rules")}
          value={content}
          placeholder={t("lansync.ignore_rules_placeholder")}
          className="max-h-[45dvh] min-h-36 font-mono text-xs"
          onChange={(event) => setDraft(event.target.value)}
          data-testid="workspace-lansync-ignore-textarea"
        />
        <DialogFooter className="flex-row flex-wrap">
          <Button variant="outline" onClick={() => { setDraft(null); onClose(); }}>{t("lansync.cancel")}</Button>
          <Button variant="outline" onClick={async () => {
            if (await copyText(content, textarea.current)) toast.success(t("lansync.copied"));
            else toast.error(t("lansync.copy_failed"));
          }}>{t("editor_state.copy_draft")}</Button>
          <Button variant="outline" disabled={loading || saving} onClick={() => void read()}>{t("lansync.read_current")}</Button>
          <Button disabled={base === undefined || !!error || loading || saving} onClick={() => void handleSave()}>
            {saving ? t("files.saving") : legacyWrite ? t("lansync.legacy_save") : compare ? t("lansync.save_merged") : t("lansync.save")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

type SyncFile = { path: string; name: string; version?: LanSyncVersion };
type SyncPreview = { text?: string; image?: Blob; revision?: string; missing?: boolean; unavailable?: boolean };

function SyncImage({ image, path }: { image: Blob; path: string }) {
  const { t } = useTranslation("workspace");
  const [url, setUrl] = React.useState<string>();
  React.useLayoutEffect(() => {
    const objectUrl = URL.createObjectURL(image);
    setUrl(objectUrl);
    return () => URL.revokeObjectURL(objectUrl);
  }, [image]);
  return (
    <>
      <img key={url} className="max-h-56 max-w-full object-contain" src={url} alt={path} />
      <a className="text-xs text-primary underline" href={url} download={path.split("/").pop()}>{t("files.download")}</a>
    </>
  );
}

// Older HTTP hosts may have neither a revision header nor Web Crypto.
async function samePreview(shown: SyncPreview, latest: SyncPreview): Promise<boolean> {
  if (shown.revision) return shown.revision === latest.revision;
  if (shown.missing) return !!latest.missing;
  if (shown.text !== undefined) return shown.text === latest.text;
  if (!shown.image) return true;
  if (!latest.image || shown.image.size !== latest.image.size) return false;
  const before = new Uint8Array(await shown.image.arrayBuffer());
  const after = new Uint8Array(await latest.image.arrayBuffer());
  return before.every((byte, index) => byte === after[index]);
}

function SyncFilesDialog({
  workspaceId,
  kind,
  supportsResolve,
  onClose,
  onChanged,
}: {
  workspaceId: string;
  kind: "conflicts" | "versions";
  supportsResolve?: boolean;
  onClose: () => void;
  onChanged: () => void;
}) {
  const { t, i18n } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const [comparing, setComparing] = React.useState<SyncFile | null>(null);
  const [busy, setBusy] = React.useState(false);
  const [undo, setUndo] = React.useState<{ path: string; backupName: string; revision: string; legacy?: boolean } | null>(null);
  const [problem, setProblem] = React.useState<string | null>(null);
  const list = useQuery({
    queryKey: ["lan-sync-files", workspaceId, kind],
    queryFn: async (): Promise<SyncFile[]> => kind === "versions"
      ? (await lanSyncApi.versions(workspaceId)).map((version) => ({ name: version.name, path: version.path, version }))
      : (await lanSyncApi.conflicts(workspaceId)).map((name) => ({ name, path: conflictOriginal(name) ?? "" })),
    retry: false,
  });

  const read = async (path: string, version?: LanSyncVersion, signal?: AbortSignal): Promise<SyncPreview> => {
    try {
      const fileKind = detectWorkspaceFileKind(path);
      if (version || fileKind === "image") {
        if (fileKind === "other") return {};
        const url = version ? lanSyncApi.versionUrl(workspaceId, version.name) : workspaceFileUrl(workspaceId, "FILES", path);
        const options = { cache: "no-store", signal } as const;
        let response = await fetch(version ? url : url + "&withRevision=true", options);
        if (!version && !supportsResolve && [400, 404].includes(response.status)) {
          response = await fetch(url, options);
        }
        if (!response.ok) {
          if (response.status === 404 && (!version || supportsResolve)) return { missing: true };
          return { unavailable: true };
        }
        let revision = response.headers.get("X-File-Revision") ?? undefined;
        if (fileKind === "text") return { text: await response.text(), revision };
        const image = await response.blob();
        if (!revision && globalThis.crypto?.subtle) {
          const digest = await crypto.subtle.digest("SHA-256", await image.arrayBuffer());
          revision = Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, "0")).join("");
        }
        return { image, revision };
      }
      const file = await workspaceApi.readFile(workspaceId, "FILES", path);
      return { text: file.content, revision: file.revision };
    } catch (error) {
      if (error instanceof ApiError && error.code === 404) return { missing: true };
      return { unavailable: true };
    }
  };
  const comparison = useQuery({
    queryKey: ["lan-sync-comparison", workspaceId, kind, comparing],
    enabled: !!comparing?.path,
    queryFn: ({ signal }) => Promise.all([
      read(comparing!.path, undefined, signal),
      read(comparing!.version ? comparing!.path : comparing!.name, comparing!.version, signal),
    ]),
    refetchOnWindowFocus: false,
    gcTime: 0,
  });

  const renderFile = (file: SyncPreview, path: string, version?: LanSyncVersion) => {
    const url = version ? lanSyncApi.versionUrl(workspaceId, version.name) : workspaceFileUrl(workspaceId, "FILES", path);
    return (
      <div className="min-w-0 space-y-1">
        <p className="select-all break-all font-mono text-xs">{version?.name ?? path}</p>
        {file.missing ? <p>{t("lansync.file_missing")}</p> : file.image ? (
          <SyncImage image={file.image} path={path} />
        ) : (
          <>
            {file.unavailable && detectWorkspaceFileKind(path) !== "other" ? (
              <p role="alert" className="text-muted-foreground">{t("lansync.unavailable")}</p>
            ) : file.text !== undefined ? (
              <pre className="max-h-[34dvh] overflow-auto whitespace-pre-wrap break-all rounded bg-muted/50 p-2 text-xs">
                {file.text || t("lansync.file_empty")}
              </pre>
            ) : <p className="text-muted-foreground">{t("chat_panel.unsupported")}</p>}
            <a className="text-xs text-primary underline" href={url} download>{t("files.download")}</a>
          </>
        )}
      </div>
    );
  };

  const refresh = () => {
    setComparing(null);
    void list.refetch();
    void queryClient.invalidateQueries({ queryKey: ["workspace-directory", workspaceId] });
    onChanged();
  };

  const sparePath = (path: string) => joinWorkspacePath(
    parentWorkspacePath(path),
    `${t("lansync.spare")} ${Date.now()} - ${path.slice(path.lastIndexOf("/") + 1)}`,
  );

  const resolve = async (action: "keep" | "replace" | "restore" | "both") => {
    if (!comparing || !comparison.data) return;
    const { name, path } = comparing;
    const [current, incoming] = comparison.data;
    setBusy(true);
    setProblem(null);
    try {
      if (action === "both") {
        if (incoming.image && !await samePreview(incoming, await read(name))) {
          setProblem("lansync.changed");
          return;
        }
        const copyPath = sparePath(path);
        await workspaceApi.moveFile(workspaceId, name, copyPath);
        toast.success(t("lansync.kept_copy", { path: copyPath }));
      } else {
        if (supportsResolve && detectWorkspaceFileKind(path) === "image") {
          if (current.unavailable || incoming.unavailable) {
            setProblem("lansync.unavailable");
            return;
          }
          if ((current.image && !current.revision && !await samePreview(current, await read(path))) ||
              (incoming.image && !incoming.revision && !await samePreview(incoming, await read(
                comparing.version ? path : name, comparing.version,
              )))) {
            setProblem("lansync.changed");
            return;
          }
        }
        try {
          const result = await lanSyncApi.resolve(workspaceId, {
            action, name,
            expectedRevision: current.missing ? "missing" : current.revision,
            sourceRevision: incoming.revision,
          });
          setUndo(result.backupName ? {
            path: action === "keep" ? name : path,
            backupName: result.backupName,
            revision: action === "keep" ? "missing" : result.revision,
          } : null);
        } catch (error) {
          if (supportsResolve || !(error instanceof ApiError && [404, 405].includes(error.code) && !error.errorCode)) throw error;
          const capability = await lanSyncApi.getWorkspace(workspaceId);
          if (capability.supportsResolve || capability.remote) throw error;
          const present = action === "restore"
            ? (await lanSyncApi.versions(workspaceId)).some((item) => item.name === name)
            : (await lanSyncApi.conflicts(workspaceId)).includes(name);
          if (!present) throw error;
          const directory = await workspaceApi.listFiles(workspaceId, "FILES", parentWorkspacePath(path));
          const exists = directory.entries.some((entry) => entry.path === path && !entry.isDirectory);
          if ((!exists && action === "keep") || exists === Boolean(current.missing)) {
            setProblem("lansync.changed");
            return;
          }
          const latest = await read(path);
          const latestCopy = action !== "restore" ? await read(name) :
            incoming.image ? await read(path, comparing.version) : null;
          if (!await samePreview(current, latest) || (latestCopy && !await samePreview(incoming, latestCopy))) {
            setProblem("lansync.changed");
            return;
          }
          // Older hosts have no resolve endpoint. Move aside without clobbering an existing file.
          const target = action === "keep" ? name : path;
          if (!current.missing || action === "keep") {
            const backupName = sparePath(path);
            await workspaceApi.moveFile(workspaceId, target, backupName);
            setUndo({ path: target, backupName, legacy: true, revision: "" });
            toast.info(t("lansync.kept_copy", { path: backupName }));
          }
          if (action === "replace") await workspaceApi.moveFile(workspaceId, name, path);
          if (action === "restore") await lanSyncApi.restoreVersion(workspaceId, name);
        }
        toast.success(t(action === "restore" ? "lansync.restored" : "lansync.resolved"));
      }
      refresh();
    } catch (error) {
      setProblem(error instanceof ApiError && error.code === 409 ? "lansync.changed" : "lansync.action_failed");
      reportSettingsError(error, t("lansync.action_failed"));
    } finally {
      setBusy(false);
    }
  };

  const restorePrevious = async () => {
    if (!undo) return;
    setBusy(true);
    setProblem(null);
    try {
      if (undo.legacy) {
        const current = await read(undo.path);
        if (!current.missing) {
          const copyPath = sparePath(undo.path);
          await workspaceApi.moveFile(workspaceId, undo.path, copyPath);
          toast.info(t("lansync.kept_copy", { path: copyPath }));
        }
        await workspaceApi.moveFile(workspaceId, undo.backupName, undo.path);
      } else {
        await lanSyncApi.resolve(workspaceId, { action: "restore", name: undo.backupName, expectedRevision: undo.revision });
      }
      setUndo(null);
      toast.success(t("lansync.restored"));
      refresh();
    } catch (error) {
      setProblem(error instanceof ApiError && error.code === 409 ? "lansync.changed" : "lansync.action_failed");
      reportSettingsError(error, t("lansync.action_failed"));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Dialog open onOpenChange={(open) => { if (!open) onClose(); }}>
      <DialogContent className="flex max-h-[90dvh] flex-col sm:max-w-3xl">
        <DialogHeader>
          <DialogTitle>{t(`lansync.${kind}`)}</DialogTitle>
          <DialogDescription>{t("lansync.versions_desc")}</DialogDescription>
        </DialogHeader>
        <div className="min-h-0 space-y-3 overflow-y-auto text-sm">
          {undo && (
            <div className="flex flex-wrap items-center gap-2">
              <span className="break-all text-xs">{t("lansync.kept_copy", { path: undo.backupName })}</span>
              <Button size="sm" variant="outline" disabled={busy} onClick={() => void restorePrevious()}>{t("lansync.undo")}</Button>
            </div>
          )}
          {problem && <p role="alert" className="text-destructive">{t(problem)}</p>}
          {comparing ? (
            <>
              {comparison.isFetching ? <p role="status">{t("lansync.loading")}</p> : comparison.data ? (
                <>
                  <div className="grid gap-3 sm:grid-cols-2">
                    <section className="min-w-0">
                      <h3 className="font-medium">{t("lansync.current")}</h3>
                      {renderFile(comparison.data[0], comparing.path)}
                    </section>
                    <section className="min-w-0">
                      <h3 className="font-medium">{t(kind === "versions" ? "lansync.versions" : "lansync.conflicts")}</h3>
                      {renderFile(comparison.data[1], comparing.version ? comparing.path : comparing.name, comparing.version)}
                    </section>
                  </div>
                  <div className="flex flex-wrap gap-2">
                    <Button size="sm" variant="outline" disabled={busy} onClick={() => { setProblem(null); void comparison.refetch(); }}>
                      {t("lansync.read_current")}
                    </Button>
                    {kind === "conflicts" && !comparison.data[1].missing ? (
                      <>
                        <Button size="sm" variant="outline" disabled={busy} onClick={() => void resolve("both")}>{t("lansync.keep_both")}</Button>
                        {!comparison.data[0].missing && (
                          <Button size="sm" variant="outline" className="text-destructive" disabled={busy} onClick={() => void resolve("keep")}>
                            {t("lansync.conflict_keep_original")}
                          </Button>
                        )}
                      </>
                    ) : null}
                    {!comparison.data[1].missing && (
                      <Button size="sm" disabled={busy} onClick={() => void resolve(kind === "versions" ? "restore" : "replace")}>
                        {t(comparison.data[0].missing ? "lansync.restore" : "lansync.conflict_use_copy")}
                      </Button>
                    )}
                  </div>
                </>
              ) : <p role="alert">{t("lansync.unavailable")}</p>}
            </>
          ) : (
            <>
              {list.isPending && <p role="status">{t("lansync.loading")}</p>}
              {list.isError && (
                <p role="alert">{t("lansync.unavailable")} <Button variant="outline" size="sm" onClick={() => void list.refetch()}>{t("chat_panel.retry")}</Button></p>
              )}
              {list.isSuccess && list.data.length === 0 && <p>{t(`lansync.no_${kind}`)}</p>}
              {list.data?.map((item) => (
                <div key={item.name} className="flex flex-wrap items-center justify-between gap-2 border-b py-2">
                  <div className="min-w-0 flex-1">
                    <p className="break-all">{item.version ? item.path : item.name}</p>
                    {item.version && <p className="text-xs text-muted-foreground">{formatEpochMillis(item.version.savedAt, i18n.language)} · {formatWorkspaceBytes(item.version.size)}</p>}
                  </div>
                  {item.path ? (
                    <Button size="sm" variant="outline" disabled={busy} onClick={() => { setProblem(null); setComparing(item); }}>
                      {t("lansync.compare")}
                    </Button>
                  ) : <a href={workspaceFileUrl(workspaceId, "FILES", item.name)} download>{t("files.download")}</a>}
                </div>
              ))}
            </>
          )}
        </div>
        <DialogFooter>
          {comparing && <Button variant="outline" disabled={busy} onClick={() => { setComparing(null); setProblem(null); }}>{t("chat_panel.back_to_list")}</Button>}
          <Button variant="outline" onClick={onClose}>{t("lansync.close")}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
