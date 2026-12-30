import * as React from "react";

import { AlertTriangle, Cloud, Globe, LoaderCircle, Pause, Pencil, RefreshCw, RotateCcw } from "lucide-react";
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
import { extractErrorMessage } from "~/lib/error";
import { reportSettingsError } from "@overlay/components/settings/settings-ui";
import { workspaceApi } from "@overlay/lib/workspace";
import type { SandboxStatus, WorkspaceSandboxDto } from "@overlay/types/workspace";

function statusLabelKey(status: SandboxStatus | null | undefined, hasSandboxId: boolean): string {
  if (!hasSandboxId || status === "NONE") return "sandbox.status_none";
  if (status === "RUNNING") return "sandbox.status_running";
  if (status === "PAUSED") return "sandbox.status_paused";
  if (status === "LOST") return "sandbox.status_lost";
  return "sandbox.status_unknown";
}

function presetLabelKey(service: string | undefined): string {
  const lower = service?.toLowerCase();
  if (lower === "qwen") return "sandbox.preset_qwen";
  if (lower === "custom") return "sandbox.preset_custom";
  return "sandbox.preset_e2b";
}

export function WorkspaceSandboxCard({
  workspaceId,
  sandbox,
  onEdit,
  onChanged,
}: {
  workspaceId: string;
  sandbox: WorkspaceSandboxDto | null | undefined;
  onEdit: () => void;
  onChanged: (targetWorkspaceId: string) => Promise<void> | void;
}) {
  const { t } = useTranslation("workspace");
  const [busy, setBusy] = React.useState<"refresh" | "pause" | "reset" | "clear" | null>(null);
  const [resetDialogSandboxId, setResetDialogSandboxId] = React.useState<string | null>(null);
  const [resetFailure, setResetFailure] = React.useState<{ sandboxId: string; reason: string } | null>(null);
  const [forceClearSandboxId, setForceClearSandboxId] = React.useState<string | null>(null);

  const mountedRef = React.useRef(true);
  const actionSeqRef = React.useRef(0);

  React.useEffect(() => {
    mountedRef.current = true;
    actionSeqRef.current += 1;
    return () => {
      mountedRef.current = false;
      actionSeqRef.current += 1;
    };
  }, [workspaceId]);

  // 单一事实来源：所有状态、实例 ID、主机名、未确认创建与孤儿提示均直接读取详情查询提供的 sandbox。
  const effective = sandbox ?? null;
  const activeSandboxId = effective?.sandboxId?.trim() || null;
  const status = effective?.status ?? (activeSandboxId ? null : "NONE");
  const needsConfig = effective?.needsConfiguration === true;
  const pendingAbandoned = effective?.pendingAbandonedSandboxIds ?? [];

  // 实例已变化（如异端重置/重建）时立即撤销旧实例的二次确认框，防止错套到新实例。
  React.useEffect(() => {
    if (resetDialogSandboxId && resetDialogSandboxId !== activeSandboxId) {
      setResetDialogSandboxId(null);
    }
    if (resetFailure && resetFailure.sandboxId !== activeSandboxId) {
      setResetFailure(null);
    }
    if (forceClearSandboxId && forceClearSandboxId !== activeSandboxId) {
      setForceClearSandboxId(null);
    }
  }, [activeSandboxId, resetDialogSandboxId, resetFailure, forceClearSandboxId]);

  const isCurrentAction = (seq: number) => mountedRef.current && seq === actionSeqRef.current;

  const notifyWorkspaceChanged = async (targetWorkspaceId: string) => {
    try {
      await onChanged(targetWorkspaceId);
    } catch {
      // 详情回读失败由 workspaceQuery.isRefetchError 原位展示重试，绝不混入动作 POST 异常处理。
    }
  };

  const handleRefresh = async () => {
    const targetWorkspaceId = workspaceId;
    const seq = ++actionSeqRef.current;
    setBusy("refresh");
    let succeeded = false;
    try {
      await workspaceApi.getWorkspaceSandbox(targetWorkspaceId, true);
      succeeded = true;
    } catch (caught) {
      if (isCurrentAction(seq)) {
        reportSettingsError(caught, t("sandbox.refresh_failed"));
      }
    }
    if (succeeded) {
      await notifyWorkspaceChanged(targetWorkspaceId);
    }
    if (isCurrentAction(seq)) setBusy(null);
  };

  const handlePause = async () => {
    const targetWorkspaceId = workspaceId;
    const seq = ++actionSeqRef.current;
    setBusy("pause");
    try {
      const next = await workspaceApi.pauseWorkspaceSandbox(targetWorkspaceId);
      if (isCurrentAction(seq) && next.status === "PAUSED") {
        toast.success(t("sandbox.paused_toast"));
      }
    } catch (caught) {
      if (isCurrentAction(seq)) {
        reportSettingsError(caught, t("sandbox.pause_failed"));
      }
    }
    // 无论组件是否仍挂载、结果是否已明确，均对原工作区做一次本地零唤醒回读。
    await notifyWorkspaceChanged(targetWorkspaceId);
    if (isCurrentAction(seq)) setBusy(null);
  };

  const handleReset = async (forceClearLocalWithoutKill = false) => {
    const targetWorkspaceId = workspaceId;
    const originSandboxId = activeSandboxId;
    const seq = ++actionSeqRef.current;
    setBusy("reset");
    try {
      await workspaceApi.resetWorkspaceSandbox(
        targetWorkspaceId,
        forceClearLocalWithoutKill ? { forceClearLocalWithoutKill: true } : undefined,
      );
      if (isCurrentAction(seq)) {
        setResetDialogSandboxId(null);
        setResetFailure(null);
        setForceClearSandboxId(null);
        toast.success(t("sandbox.reset_toast"));
      }
    } catch (caught) {
      if (isCurrentAction(seq)) {
        if (!forceClearLocalWithoutKill && originSandboxId) {
          setResetDialogSandboxId(null);
          setResetFailure({
            sandboxId: originSandboxId,
            reason: extractErrorMessage(caught, t("sandbox.reset_failed")),
          });
        } else {
          reportSettingsError(caught, t("sandbox.reset_failed"));
        }
      }
    }
    await notifyWorkspaceChanged(targetWorkspaceId);
    if (isCurrentAction(seq)) setBusy(null);
  };

  const handleClearUncertain = async () => {
    const targetWorkspaceId = workspaceId;
    const seq = ++actionSeqRef.current;
    setBusy("clear");
    try {
      await workspaceApi.clearWorkspaceSandboxUncertain(targetWorkspaceId);
    } catch (caught) {
      if (isCurrentAction(seq)) {
        reportSettingsError(caught, t("sandbox.save_failed"));
      }
    }
    await notifyWorkspaceChanged(targetWorkspaceId);
    if (isCurrentAction(seq)) setBusy(null);
  };

  const resetDialogOpen = resetDialogSandboxId != null && resetDialogSandboxId === activeSandboxId;
  const resetFailureOpen = resetFailure != null && resetFailure.sandboxId === activeSandboxId;
  const forceClearOpen = forceClearSandboxId != null && forceClearSandboxId === activeSandboxId;

  return (
    <>
      <div className="space-y-3 rounded-xl border p-3" data-testid="workspace-sandbox-card">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <Cloud className="size-4 text-primary" />
            <h2 className="text-sm font-medium">{t("sandbox.card_title")}</h2>
            <Badge
              variant={
                status === "LOST"
                  ? "destructive"
                  : status === "RUNNING"
                    ? "default"
                    : "secondary"
              }
            >
              {t(statusLabelKey(status, activeSandboxId != null))}
            </Badge>
          </div>
          <div className="flex flex-wrap items-center gap-1.5">
            {activeSandboxId ? (
              <Button
                type="button"
                size="sm"
                variant="ghost"
                disabled={busy !== null || needsConfig}
                onClick={() => void handleRefresh()}
                title={t("sandbox.refresh_status")}
              >
                {busy === "refresh" ? (
                  <LoaderCircle className="size-3.5 animate-spin" />
                ) : (
                  <RefreshCw className="size-3.5" />
                )}
                {t("sandbox.refresh_status")}
              </Button>
            ) : null}
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={busy !== null}
              onClick={onEdit}
              data-testid="workspace-sandbox-edit-btn"
            >
              <Pencil className="size-3.5" />
              {t("sandbox.edit_btn")}
            </Button>
          </div>
        </div>

        {needsConfig ? (
          <div
            role="alert"
            className="flex items-start gap-2 rounded-lg border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive"
          >
            <AlertTriangle className="mt-0.5 size-4 shrink-0" />
            <span>{t("sandbox.needs_config_notice")}</span>
          </div>
        ) : null}

        {effective?.uncertainCreate === true || pendingAbandoned.length > 0 ? (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs">
            <div className="min-w-0 flex-1 space-y-1">
              <p>{t("sandbox.uncertain_notice")}</p>
              {pendingAbandoned.length > 0 ? (
                <p className="select-all break-all font-mono text-muted-foreground">
                  {t("sandbox.uncertain_ids_hint", { ids: pendingAbandoned.join(", ") })}
                </p>
              ) : null}
            </div>
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={busy !== null}
              onClick={() => void handleClearUncertain()}
            >
              {t("sandbox.clear_uncertain")}
            </Button>
          </div>
        ) : null}

        {effective ? (
          <dl className="grid grid-cols-1 gap-2 text-xs sm:grid-cols-2">
            <div className="space-y-0.5">
              <dt className="text-muted-foreground">{t("sandbox.service")}</dt>
              <dd className="font-medium">
                {t(presetLabelKey(effective.service))} · <span className="font-mono">{effective.template}</span>
              </dd>
            </div>
            <div className="space-y-0.5">
              <dt className="text-muted-foreground">{t("sandbox.working_dir")}</dt>
              <dd className="break-all font-mono">{effective.workspaceDir}</dd>
            </div>
            <div className="space-y-0.5">
              <dt className="text-muted-foreground">{t("sandbox.idle")}</dt>
              <dd>
                {t("sandbox.minutes", { count: effective.idleMinutes })} ·{" "}
                {effective.autoPause ? t("sandbox.auto_pause_on_desc") : t("sandbox.auto_pause_off_desc")}
              </dd>
            </div>
            <div className="space-y-0.5">
              <dt className="flex items-center gap-1 text-muted-foreground">
                <Globe className="size-3" />
                {t("sandbox.public_access")}
              </dt>
              <dd className="space-y-0.5">
                <p className={status === "LOST" && effective.publicAccess ? "text-destructive" : undefined}>
                  {status === "LOST" && effective.publicAccess
                    ? t("sandbox.public_lost")
                    : activeSandboxId && effective.publicAccess
                      ? t("sandbox.public_on_active")
                      : activeSandboxId && !effective.publicAccess
                        ? t("sandbox.public_off_active")
                        : effective.publicAccess
                          ? t("sandbox.public_on_pending")
                          : t("sandbox.public_off")}
                </p>
                {status !== "LOST" && effective.effectivePublicHost ? (
                  <p className="select-all break-all font-mono text-primary">
                    {t("sandbox.public_host_hint", { host: effective.effectivePublicHost })}
                  </p>
                ) : null}
              </dd>
            </div>
            {activeSandboxId ? (
              <div className="space-y-0.5 sm:col-span-2">
                <dt className="text-muted-foreground">{t("sandbox.instance_id")}</dt>
                <dd className="select-all break-all font-mono text-muted-foreground">{activeSandboxId}</dd>
              </div>
            ) : null}
          </dl>
        ) : null}

        {activeSandboxId ? (
          <div className="flex flex-wrap items-center gap-2 border-t pt-2">
            {status !== "PAUSED" && status !== "LOST" ? (
              <Button
                type="button"
                size="sm"
                variant="secondary"
                disabled={busy !== null || needsConfig}
                onClick={() => void handlePause()}
              >
                {busy === "pause" ? <LoaderCircle className="size-3.5 animate-spin" /> : <Pause className="size-3.5" />}
                {t("sandbox.pause")}
              </Button>
            ) : null}
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={busy !== null}
              onClick={() => setResetDialogSandboxId(activeSandboxId)}
            >
              {busy === "reset" ? <LoaderCircle className="size-3.5 animate-spin" /> : <RotateCcw className="size-3.5" />}
              {t("sandbox.reset")}
            </Button>
            <p className="w-full text-xs text-muted-foreground">
              {t("sandbox.pause_desc")} · {t("sandbox.reset_desc")}
            </p>
          </div>
        ) : null}
      </div>

      <Dialog
        open={resetDialogOpen}
        onOpenChange={(open) => {
          if (!open) setResetDialogSandboxId(null);
        }}
      >
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("sandbox.reset")}</DialogTitle>
            <DialogDescription>{t("sandbox.reset_confirm")}</DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              disabled={busy === "reset"}
              onClick={() => setResetDialogSandboxId(null)}
            >
              {t("files.cancel")}
            </Button>
            <Button
              type="button"
              variant="destructive"
              disabled={busy === "reset"}
              onClick={() => void handleReset(false)}
            >
              {busy === "reset" ? <LoaderCircle className="size-4 animate-spin" /> : null}
              {t("sandbox.reset")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog
        open={resetFailureOpen}
        onOpenChange={(open) => {
          if (!open) setResetFailure(null);
        }}
      >
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("sandbox.reset_failed_title")}</DialogTitle>
            <DialogDescription>
              {t("sandbox.reset_failed_desc", {
                id: resetFailure?.sandboxId ?? "",
                reason: resetFailure?.reason ?? "",
              })}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter className="gap-2 sm:justify-end">
            <Button
              type="button"
              variant="outline"
              disabled={busy === "reset"}
              onClick={() => setResetFailure(null)}
            >
              {t("files.cancel")}
            </Button>
            <Button
              type="button"
              variant="ghost"
              className="text-destructive hover:text-destructive"
              disabled={busy === "reset"}
              onClick={() => {
                const originId = resetFailure?.sandboxId ?? null;
                setResetFailure(null);
                if (originId && originId === activeSandboxId) {
                  setForceClearSandboxId(originId);
                }
              }}
            >
              {t("sandbox.clear_local_record")}
            </Button>
            <Button
              type="button"
              disabled={busy === "reset"}
              onClick={() => void handleReset(false)}
            >
              {busy === "reset" ? <LoaderCircle className="size-4 animate-spin" /> : null}
              {t("sandbox.delete_retry")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog
        open={forceClearOpen}
        onOpenChange={(open) => {
          if (!open) setForceClearSandboxId(null);
        }}
      >
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("sandbox.clear_local_record")}</DialogTitle>
            <DialogDescription>
              {t("sandbox.clear_local_record_confirm", { id: forceClearSandboxId ?? "" })}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              disabled={busy === "reset"}
              onClick={() => setForceClearSandboxId(null)}
            >
              {t("files.cancel")}
            </Button>
            <Button
              type="button"
              variant="destructive"
              disabled={busy === "reset"}
              onClick={() => void handleReset(true)}
            >
              {busy === "reset" ? <LoaderCircle className="size-4 animate-spin" /> : null}
              {t("sandbox.clear_local_record")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}
