import * as React from "react";

import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";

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
import { Progress } from "~/components/ui/progress";
import { Spinner } from "~/components/ui/spinner";
import { ApiError } from "~/services/api";
import { reportSettingsError } from "@overlay/components/settings/settings-ui";
import {
  conversionSpaceNeeded,
  formatWorkspaceBytes,
  groupPushbackItems,
  transferProgressPercent,
  workspaceApi,
} from "@overlay/lib/workspace";
import type {
  ConversionPreflight,
  PushbackMode,
  PushbackPreview,
  WorkspaceTransferState,
} from "@overlay/types/workspace";

type TFunction = (key: string, options?: Record<string, unknown>) => string;

export const workspaceRemoteStatusKey = (workspaceId: string) => ["workspaces", workspaceId, "remote-status"] as const;

/** `GET /workspaces/{id}/remote`: binding plus the convert-to-local flags (`converted`, `localFiles`). */
export function useWorkspaceRemoteStatus(workspaceId: string) {
  return useQuery({
    queryKey: workspaceRemoteStatusKey(workspaceId),
    queryFn: () => workspaceApi.getWorkspaceRemote(workspaceId),
  });
}

/** The conversion or sync-back task of a workspace, followed over both event streams (App and Web share it). */
function useLocalTransferState(workspaceId: string) {
  const [convert, setConvert] = React.useState<WorkspaceTransferState | null>(null);
  const [pushback, setPushback] = React.useState<WorkspaceTransferState | null>(null);
  React.useEffect(() => {
    const controller = new AbortController();
    void workspaceApi.localTransferEvents(workspaceId, "convert-local", setConvert, controller.signal);
    void workspaceApi.localTransferEvents(workspaceId, "pushback", setPushback, controller.signal);
    return () => controller.abort();
  }, [workspaceId]);
  return convert ?? pushback;
}

function transferErrorText(state: WorkspaceTransferState, t: TFunction): string {
  switch (state.error) {
    case "cancelled":
    case "connection_lost":
    case "remote_root_missing":
    case "config_changed":
      return t(`local_transfer.error_${state.error}`);
    case "no_space":
      return t("local_transfer.error_no_space", { size: formatWorkspaceBytes(state.requiredBytes ?? 0) });
    default:
      return state.error ?? "";
  }
}

/**
 * The "Connect to PC" card's convert / sync back / reconnect actions and the running task's progress, with the
 * preflight, reconnect, preview and result dialogs (mirrors the App's WorkspaceLocalTransfer).
 */
export function WorkspaceLocalTransfer({
  workspaceId,
  workspaceName,
  remoteEnabled,
  showLinuxHint,
  onChanged,
  onOpenLanSync,
}: {
  workspaceId: string;
  workspaceName: string;
  remoteEnabled: boolean;
  showLinuxHint: boolean;
  /** The workspace switched between bound and local: refresh what depends on it. */
  onChanged: () => Promise<void> | void;
  onOpenLanSync: () => void;
}) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const statusQuery = useWorkspaceRemoteStatus(workspaceId);
  const converted = !remoteEnabled && statusQuery.data?.converted === true;
  const transfer = useLocalTransferState(workspaceId);
  const [stop, setStop] = React.useState<"idle" | "requesting" | "sent" | "unknown">("idle");
  const [preflightOpen, setPreflightOpen] = React.useState(false);
  const [reconnectOpen, setReconnectOpen] = React.useState(false);
  const [previewMode, setPreviewMode] = React.useState<PushbackMode | null>(null);

  const refresh = React.useCallback(async () => {
    await queryClient.invalidateQueries({ queryKey: workspaceRemoteStatusKey(workspaceId) });
    await onChanged();
  }, [onChanged, queryClient, workspaceId]);

  const lastStatus = React.useRef(transfer?.status);
  const stopRequest = React.useRef(0);
  const stoppingRef = React.useRef(false);
  React.useEffect(() => {
    ++stopRequest.current;
    stoppingRef.current = false;
    setStop("idle");
  }, [transfer?.kind, transfer?.status]);
  React.useEffect(() => {
    if (lastStatus.current === "RUNNING" && transfer?.status === "DONE") void refresh();
    lastStatus.current = transfer?.status;
  }, [refresh, transfer?.status]);

  const active = transfer && transfer.status !== "DONE" ? transfer : null;
  const isConvert = active?.kind === "CONVERT";
  const percent = active ? transferProgressPercent(active) : null;
  const requestStop = async () => {
    if (stoppingRef.current) return;
    stoppingRef.current = true;
    const seq = ++stopRequest.current;
    setStop("requesting");
    try {
      if (isConvert) await workspaceApi.cancelConvertLocal(workspaceId);
      else await workspaceApi.cancelPushback(workspaceId);
      if (seq === stopRequest.current) setStop("sent");
    } catch (error) {
      if (seq !== stopRequest.current) return;
      setStop("unknown");
      reportSettingsError(error, t("local_transfer.stop_unknown"));
    } finally {
      if (seq === stopRequest.current) stoppingRef.current = false;
    }
  };
  const dismiss = () => workspaceApi.dismissLocalTransfer(workspaceId).catch((error) => reportSettingsError(error, t("local_transfer.load_failed")));

  return (
    <div className="space-y-2" data-testid="workspace-local-transfer">
      {active ? (
        <div className="space-y-1 rounded-lg bg-muted/40 p-2" data-testid="workspace-local-transfer-progress">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="text-xs font-medium">
              {active.status === "STOPPED"
                ? t(active.error === "cancelled" ? "local_transfer.stop_confirmed" : "local_transfer.stopped")
                : isConvert
                  ? t("local_transfer.converting")
                  : t("local_transfer.pushing")}
            </span>
            <div className="flex items-center gap-2">
              {active.status === "RUNNING" ? (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={stop === "requesting"}
                  onClick={() => void requestStop()}
                >
                  {t(stop === "requesting" ? "local_transfer.stop_requested"
                    : stop === "unknown" || stop === "sent" ? "local_transfer.retry_stop" : "local_transfer.cancel")}
                </Button>
              ) : (
                <>
                  <Button
                    type="button"
                    size="sm"
                    onClick={() => (isConvert ? setPreflightOpen(true) : setPreviewMode("SYNC_ONLY"))}
                  >
                    {t("local_transfer.resume")}
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    onClick={() =>
                      void (isConvert
                        ? workspaceApi
                            .abandonConvertLocal(workspaceId)
                            .catch((error) => reportSettingsError(error, t("local_transfer.load_failed")))
                        : dismiss())
                    }
                  >
                    {isConvert ? t("local_transfer.abandon") : t("local_transfer.close")}
                  </Button>
                </>
              )}
            </div>
          </div>
          {active.status === "RUNNING" ? (
            <>
              {stop === "sent" && <p className="text-xs" role="status">{t("local_transfer.stop_sent")}</p>}
              {stop === "unknown" && <p className="text-xs text-destructive" role="alert">{t("local_transfer.stop_unknown")}</p>}
              {percent != null ? (
                <Progress value={percent} />
              ) : (
                <div className="h-2 w-full overflow-hidden rounded-full bg-primary/20">
                  <div className="h-full w-1/3 animate-pulse rounded-full bg-primary" />
                </div>
              )}
              <p className="text-xs text-muted-foreground">
                {percent != null
                  ? t("local_transfer.progress", {
                      done: active.doneFiles ?? 0,
                      total: active.totalFiles ?? 0,
                      doneBytes: formatWorkspaceBytes(active.doneBytes ?? 0),
                      totalBytes: formatWorkspaceBytes(active.totalBytes ?? 0),
                    })
                  : t("local_transfer.scanning")}
              </p>
              {active.currentPath ? <p className="select-all break-all text-xs text-muted-foreground">{active.currentPath}</p> : null}
            </>
          ) : (
            <p className="text-xs text-destructive" role="alert">
              {transferErrorText(active, t)}
            </p>
          )}
        </div>
      ) : remoteEnabled ? (
        <div className="flex flex-wrap items-center gap-2">
          <Button type="button" size="sm" variant="outline" onClick={() => setPreflightOpen(true)} data-testid="workspace-convert-local-btn">
            {t("local_transfer.convert_btn")}
          </Button>
        </div>
      ) : converted ? (
        <div className="space-y-2">
          <p className="text-xs text-muted-foreground">{t("local_transfer.converted_desc")}</p>
          <div className="flex flex-wrap gap-2">
            <Button type="button" size="sm" onClick={() => setPreviewMode("SYNC_ONLY")} data-testid="workspace-pushback-btn">
              {t("local_transfer.pushback_btn")}
            </Button>
            <Button type="button" size="sm" variant="outline" onClick={() => setReconnectOpen(true)} data-testid="workspace-reconnect-btn">
              {t("local_transfer.reconnect_btn")}
            </Button>
          </div>
        </div>
      ) : null}

      {preflightOpen ? (
        <ConvertPreflightDialog
          workspaceId={workspaceId}
          workspaceName={workspaceName}
          onClose={() => setPreflightOpen(false)}
        />
      ) : null}
      {reconnectOpen ? (
        <ReconnectDialog
          workspaceId={workspaceId}
          onSyncFirst={() => {
            setReconnectOpen(false);
            setPreviewMode("SYNC_AND_RECONNECT");
          }}
          onDone={() => {
            setReconnectOpen(false);
            void refresh();
          }}
          onClose={() => setReconnectOpen(false)}
        />
      ) : null}
      {previewMode ? (
        <PushbackPreviewDialog workspaceId={workspaceId} mode={previewMode} onClose={() => setPreviewMode(null)} />
      ) : null}
      {transfer?.status === "DONE" ? (
        <TransferResultDialog
          state={transfer}
          showLinuxHint={showLinuxHint}
          onClose={() => void dismiss()}
          onOpenLanSync={async () => {
            try {
              await workspaceApi.dismissLocalTransfer(workspaceId);
              if (remoteEnabled) await refresh();
              onOpenLanSync();
            } catch (error) {
              reportSettingsError(error, t("local_transfer.load_failed"));
            }
          }}
        />
      ) : null}
    </div>
  );
}

function useLoad<T>(load: () => Promise<T>) {
  const [data, setData] = React.useState<T | null>(null);
  const [error, setError] = React.useState<string | null>(null);
  React.useEffect(() => {
    let alive = true;
    load().then(
      (value) => alive && setData(value),
      (err: unknown) => alive && setError(err instanceof Error ? err.message : String(err)),
    );
    return () => {
      alive = false;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- load once per dialog
  }, []);
  return { data, error };
}

function LoadingBody({ error }: { error: string | null }) {
  return error ? (
    <p className="text-sm text-destructive" role="alert">
      {error}
    </p>
  ) : (
    <div className="flex justify-center py-4">
      <Spinner />
    </div>
  );
}

function ConvertPreflightDialog({
  workspaceId,
  workspaceName,
  onClose,
}: {
  workspaceId: string;
  workspaceName: string;
  onClose: () => void;
}) {
  const { t } = useTranslation("workspace");
  const { data: preflight, error } = useLoad<ConversionPreflight>(() => workspaceApi.convertLocalPreflight(workspaceId));
  const [excludeNodeModules, setExcludeNodeModules] = React.useState(true);
  const [starting, setStarting] = React.useState(false);
  const startingRef = React.useRef(false);
  const needed = preflight ? conversionSpaceNeeded(preflight.totalBytes) : 0;
  const enoughSpace = preflight != null && preflight.freeBytes >= needed;
  const topLevel = preflight
    ? Object.entries(preflight.topLevelBytes)
        .sort((a, b) => b[1] - a[1])
        .slice(0, 5)
    : [];

  const start = async () => {
    if (!enoughSpace || startingRef.current) return;
    startingRef.current = true;
    setStarting(true);
    try {
      await workspaceApi.startConvertLocal(workspaceId, excludeNodeModules);
      onClose();
    } catch (err) {
      reportSettingsError(err, t("local_transfer.start_failed"));
      startingRef.current = false;
      setStarting(false);
    }
  };

  return (
    <Dialog open onOpenChange={(open) => !open && !starting && onClose()}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{t("local_transfer.convert_btn")}</DialogTitle>
        </DialogHeader>
        {preflight ? (
          <div className="space-y-2 text-sm" data-testid="workspace-convert-preflight">
            <p>
              {t("local_transfer.preflight_summary", {
                count: preflight.fileCount,
                size: formatWorkspaceBytes(preflight.totalBytes),
              })}
            </p>
            {topLevel.map(([name, bytes]) => (
              <p key={name} className="truncate text-xs text-muted-foreground">
                · {name} {formatWorkspaceBytes(bytes)}
              </p>
            ))}
            {preflight.nodeModulesDirs.length > 0 ? (
              <label className="flex items-center gap-2">
                <Checkbox checked={excludeNodeModules} onCheckedChange={(checked) => setExcludeNodeModules(checked === true)} />
                {t("local_transfer.exclude_node_modules", { count: preflight.nodeModulesDirs.length })}
              </label>
            ) : null}
            {preflight.skippedCount > 0 ? <p>{t("local_transfer.preflight_skipped", { count: preflight.skippedCount })}</p> : null}
            <p className={enoughSpace ? "text-muted-foreground" : "text-destructive"}>
              {enoughSpace
                ? t("local_transfer.preflight_free", { size: formatWorkspaceBytes(preflight.freeBytes) })
                : t("local_transfer.preflight_no_space", { size: formatWorkspaceBytes(needed) })}
            </p>
            {preflight.existingLocalFiles > 0 ? (
              <p>
                {t("local_transfer.preflight_existing", {
                  count: preflight.existingLocalFiles,
                  name: t("local_transfer.aside_name", { name: workspaceName }),
                })}
              </p>
            ) : null}
            {preflight.resumable ? <p>{t("local_transfer.preflight_resume")}</p> : null}
          </div>
        ) : (
          <LoadingBody error={error} />
        )}
        <DialogFooter>
          <Button type="button" variant="outline" disabled={starting} onClick={onClose}>
            {t("local_transfer.cancel")}
          </Button>
          <Button type="button" disabled={!enoughSpace || starting} onClick={() => void start()}>
            {t("local_transfer.start")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function ReconnectDialog({
  workspaceId,
  onSyncFirst,
  onDone,
  onClose,
}: {
  workspaceId: string;
  onSyncFirst: () => void;
  onDone: () => void;
  onClose: () => void;
}) {
  const { t } = useTranslation("workspace");
  const [phase, setPhase] = React.useState<"checking" | "changed" | "busy" | "failed">("checking");
  const lastAttempt = React.useRef<boolean | null>(null);
  const reconnectRef = React.useRef(false);
  const [error, setError] = React.useState<string | null>(null);

  const reconnect = React.useCallback(
    async (skipPushback: boolean) => {
      if (reconnectRef.current) return;
      reconnectRef.current = true;
      lastAttempt.current = skipPushback;
      setPhase("busy");
      setError(null);
      try {
        await workspaceApi.reconnectWorkspaceRemote(workspaceId, skipPushback);
        onDone();
      } catch (err) {
        reconnectRef.current = false;
        if (err instanceof ApiError && err.code === 409 && err.errorCode === "LOCAL_CHANGES") {
          setPhase("changed");
          return;
        }
        setError(err instanceof Error ? err.message : String(err));
        setPhase("failed");
      }
    },
    [onDone, workspaceId],
  );

  // Without phone changes the server reconnects right away; with changes it answers LOCAL_CHANGES.
  React.useEffect(() => {
    if (lastAttempt.current === null) void reconnect(false);
    // eslint-disable-next-line react-hooks/exhaustive-deps -- once per dialog
  }, []);

  return (
    <Dialog open onOpenChange={(open) => !open && phase !== "busy" && onClose()}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{t("local_transfer.reconnect_btn")}</DialogTitle>
          {phase === "changed" ? <DialogDescription>{t("local_transfer.reconnect_changed")}</DialogDescription> : null}
        </DialogHeader>
        {phase === "changed" ? (
          <div className="space-y-2">
            <Button type="button" className="w-full" onClick={onSyncFirst}>
              {t("local_transfer.reconnect_sync_first")}
            </Button>
            <Button type="button" variant="outline" className="w-full" onClick={() => void reconnect(true)}>
              {t("local_transfer.reconnect_skip")}
            </Button>
            <p className="text-xs text-muted-foreground">{t("local_transfer.reconnect_skip_hint")}</p>
          </div>
        ) : phase === "failed" ? (
          <Button variant="outline" onClick={() => void reconnect(lastAttempt.current!)}>{t("chat_panel.retry")}</Button>
        ) : (
          <div className="flex items-center gap-3 py-2 text-sm">
            <Spinner />
            {t("local_transfer.reconnecting")}
          </div>
        )}
        {error ? (
          <p className="text-sm text-destructive" role="alert">
            {error}
          </p>
        ) : null}
        <DialogFooter>
          <Button type="button" variant="outline" disabled={phase === "busy"} onClick={onClose}>
            {t("local_transfer.cancel")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function PushbackPreviewDialog({
  workspaceId,
  mode,
  onClose,
}: {
  workspaceId: string;
  mode: PushbackMode;
  onClose: () => void;
}) {
  const { t } = useTranslation("workspace");
  const { data: preview, error } = useLoad<PushbackPreview>(() => workspaceApi.pushbackPreview(workspaceId, mode));
  const [unchecked, setUnchecked] = React.useState<Set<string>>(new Set());
  const [starting, setStarting] = React.useState(false);
  const startingRef = React.useRef(false);
  const toggle = (id: string, checked: boolean) =>
    setUnchecked((current) => {
      const next = new Set(current);
      if (checked) next.delete(id);
      else next.add(id);
      return next;
    });
  // Reconnecting goes ahead even with nothing to send (content already equal) or everything unchecked.
  const checkedCount = (preview?.items.length ?? 0) - unchecked.size;
  const canStart = preview != null && (mode === "SYNC_AND_RECONNECT" || checkedCount > 0);

  const start = async () => {
    if (!preview || !canStart || startingRef.current) return;
    startingRef.current = true;
    setStarting(true);
    try {
      await workspaceApi.startPushback(workspaceId, preview.previewId, [...unchecked]);
      onClose();
    } catch (err) {
      reportSettingsError(err, t("local_transfer.start_failed"));
      startingRef.current = false;
      setStarting(false);
    }
  };

  return (
    <Dialog open onOpenChange={(open) => !open && !starting && onClose()}>
      <DialogContent className="max-h-[85vh] overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{t("local_transfer.preview_title")}</DialogTitle>
        </DialogHeader>
        {preview ? (
          preview.items.length === 0 ? (
            <p className="text-sm">{t("local_transfer.preview_nothing")}</p>
          ) : (
            <div className="space-y-3" data-testid="workspace-pushback-preview">
              <div className="flex flex-wrap items-center justify-between gap-2 text-sm">
                <span>{t("selection.selected", { count: checkedCount })}</span>
                <Button size="sm" variant="ghost" disabled={starting} onClick={() => setUnchecked(
                  checkedCount > 0 ? new Set(preview.items.map((item) => item.id)) : new Set(),
                )}>{t(checkedCount > 0 ? "selection.clear" : "selection.select_all")}</Button>
              </div>
              {groupPushbackItems(preview.items).map(({ group, items }) => (
                <div key={group} className="space-y-1">
                  <p className={group === "delete" ? "text-xs font-medium text-destructive" : "text-xs font-medium text-primary"}>
                    {group === "upload"
                      ? t("local_transfer.group_upload", {
                          size: formatWorkspaceBytes(items.reduce((sum, item) => unchecked.has(item.id) ? sum : sum + (item.localSize ?? 0), 0)),
                        })
                      : t(`local_transfer.group_${group}`)} · {items.filter((item) => !unchecked.has(item.id)).length}/{items.length}
                  </p>
                  {items.map((item) => {
                    const isDir = item.action.endsWith("_DIR");
                    const size = isDir ? null : (item.localSize ?? item.remoteSize);
                    return (
                      <div key={item.id} className="flex items-start gap-2 text-sm">
                        <Checkbox disabled={starting} id={item.id} aria-label={item.path}
                          checked={!unchecked.has(item.id)} onCheckedChange={(checked) => toggle(item.id, checked === true)} />
                        <div className="min-w-0 flex-1">
                          <label className="block cursor-pointer break-all" htmlFor={item.id}>{item.path.split("/").pop()}{isDir && "/"}</label>
                          {item.path.includes("/") && <details className="text-xs text-muted-foreground">
                            <summary className="cursor-pointer truncate">{item.path}</summary>
                            <p className="select-all break-all">{item.path}</p>
                          </details>}
                        </div>
                        {size != null ? <span className="text-xs text-muted-foreground">{formatWorkspaceBytes(size)}</span> : null}
                      </div>
                    );
                  })}
                </div>
              ))}
            </div>
          )
        ) : (
          <LoadingBody error={error} />
        )}
        <DialogFooter>
          <Button type="button" variant="outline" disabled={starting} onClick={onClose}>
            {t("local_transfer.cancel")}
          </Button>
          <Button type="button" disabled={!canStart || starting} onClick={() => void start()}>
            {mode === "SYNC_AND_RECONNECT"
              ? t(preview && checkedCount === 0 ? "local_transfer.reconnect_skip" : "local_transfer.reconnect_sync_first")
              : t("local_transfer.pushback_start")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function TransferResultDialog({
  state,
  showLinuxHint,
  onClose,
  onOpenLanSync,
}: {
  state: WorkspaceTransferState;
  showLinuxHint: boolean;
  onClose: () => void;
  onOpenLanSync: () => void;
}) {
  const { t } = useTranslation("workspace");
  const conversion = state.conversion;
  const pushback = state.pushback;
  const count = (status: string) => pushback?.outcomes.filter((outcome) => outcome.status === status).length ?? 0;
  const skipped: Array<[string, string]> = conversion
    ? [
        ...Object.entries(conversion.skipped).map(([path, reason]): [string, string] => [path, t(`local_transfer.skip_${reason}`)]),
        ...conversion.vanished.map((path): [string, string] => [path, t("local_transfer.skip_vanished")]),
        ...conversion.stillChanging.map((path): [string, string] => [path, t("local_transfer.skip_still_changing")]),
        ...Object.entries(conversion.failed).map(([path, why]): [string, string] => [path, `${t("local_transfer.skip_failed")}: ${why}`]),
      ]
    : [];
  const failures = pushback?.outcomes.filter((outcome) => outcome.status === "FAILED" || outcome.status === "LOCKED") ?? [];
  const failureReason = (outcome: (typeof failures)[number]) =>
    outcome.status === "LOCKED"
      ? t("local_transfer.reason_locked")
      : outcome.reason === "local_changed" || outcome.reason === "remote_changed"
        ? t(`local_transfer.reason_${outcome.reason}`)
        : (outcome.reason ?? "");

  return (
    <Dialog open onOpenChange={(open) => !open && onClose()}>
      <DialogContent className="max-h-[85vh] overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{conversion ? t("local_transfer.converted_title") : t("local_transfer.pushback_result_title")}</DialogTitle>
        </DialogHeader>
        <div className="space-y-2 text-sm" data-testid="workspace-local-transfer-result">
          {conversion ? (
            <>
              <p>{t("local_transfer.result_downloaded", { count: conversion.downloadedFiles })}</p>
              {conversion.savedAsideName ? <p>{t("local_transfer.result_aside", { name: conversion.savedAsideName })}</p> : null}
              {skipped.length > 0 ? (
                <details>
                  <summary className="cursor-pointer font-medium">{t("local_transfer.result_skipped")} · {skipped.length}</summary>
                  {skipped.map(([path, why]) => (
                    <p key={path} className="break-all text-xs text-muted-foreground">
                      · <span className="select-all">{path}</span> — {why}
                    </p>
                  ))}
                </details>
              ) : null}
              {conversion.detachedDuplicateLocalBindings && conversion.detachedDuplicateLocalBindings > 0 ? (
                <p className="text-muted-foreground">
                  {t("local_transfer.result_detached_bindings", { count: conversion.detachedDuplicateLocalBindings })}
                </p>
              ) : null}
              {showLinuxHint ? <p className="text-muted-foreground">{t("local_transfer.result_no_linux")}</p> : null}
            </>
          ) : pushback ? (
            <>
              <p>
                {t("local_transfer.result_counts", {
                  done: count("DONE") + count("KEPT_REMOTE"),
                  conflicts: count("CONFLICT_COPY"),
                  failed: pushback.failedCount,
                  unchecked: pushback.uncheckedCount,
                })}
              </p>
              {pushback.mode === "SYNC_AND_RECONNECT" ? (
                <p>{pushback.reconnected ? t("local_transfer.result_reconnected") : t("local_transfer.result_not_reconnected")}</p>
              ) : null}
              {pushback.reconnected && pushback.uncheckedCount > 0 ? (
                <p>{t("local_transfer.result_unchecked_kept", { count: pushback.uncheckedCount })}</p>
              ) : null}
              {(count("CONFLICT_COPY") > 0 || failures.length > 0) && <details>
              <summary className="cursor-pointer font-medium">{t("local_transfer.review_issues")}</summary>
              {pushback.outcomes
                .filter((outcome) => outcome.status === "CONFLICT_COPY")
                .map((outcome) => (
                  <p key={outcome.path} className="break-all text-xs text-muted-foreground">
                    · <span className="select-all">{outcome.path}</span> → <span className="select-all">{outcome.conflictCopy}</span>
                  </p>
                ))}
              {failures.map((outcome) => (
                <p key={outcome.path} className="break-all text-xs text-destructive">
                  · <span className="select-all">{outcome.path}</span> — {failureReason(outcome)}
                </p>
              ))}
              </details>}
            </>
          ) : null}
        </div>
        <DialogFooter>
          {conversion && (
            <Button type="button" variant="outline" onClick={onOpenLanSync}>{t("local_transfer.configure_sync")}</Button>
          )}
          <Button type="button" onClick={onClose}>
            {t("local_transfer.close")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
