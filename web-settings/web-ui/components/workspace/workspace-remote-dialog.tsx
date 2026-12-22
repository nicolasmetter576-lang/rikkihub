import * as React from "react";

import {
  ArrowUp,
  Folder,
  FolderSearch,
  LoaderCircle,
  PlugZap,
  ShieldAlert,
  ShieldCheck,
  Unlink,
  Upload,
} from "lucide-react";
import { useTranslation } from "react-i18next";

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
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { extractErrorMessage } from "~/lib/error";
import {
  ConfirmDeleteDialog,
  SettingsField,
  SettingsSegmented,
} from "@overlay/components/settings/settings-ui";
import { parseRemoteHostKeyConflict, workspaceApi } from "@overlay/lib/workspace";
import type {
  WorkspaceRemoteAuthType,
  WorkspaceRemoteDto,
  WorkspaceRemoteHostKeyConflict,
  WorkspaceRemoteProbePayload,
  WorkspaceRemoteProbeResponse,
  WorkspaceRemoteUpsertPayload,
} from "@overlay/types/workspace";

interface EndpointHostKeyPin {
  endpointKey: string;
  fingerprint: string;
  keyType: string | null;
}

function normalizeEndpointKey(host: string, port: number | null): string | null {
  const h = host.trim().toLowerCase();
  if (!h || port == null || !Number.isInteger(port) || port < 1 || port > 65535) return null;
  return `${h}:${port}`;
}

function isAbsoluteRemotePath(raw: string): boolean {
  const normalized = raw.replace(/\\/g, "/").trim();
  if (!normalized || normalized.includes("\0")) return false;
  if (normalized === "~" || normalized.startsWith("~/")) return false;
  if (/^\/?[A-Za-z]:[^/]/.test(normalized)) return false;
  if (normalized.split("/").some((seg) => seg === "..")) return false;
  return normalized.startsWith("/") || /^\/?[A-Za-z]:\//.test(normalized);
}

interface TofuPromptState {
  conflict: WorkspaceRemoteHostKeyConflict;
  onConfirm: () => void;
}

export function WorkspaceRemoteDialog({
  open,
  onOpenChange,
  onBack,
  workspaceId,
  initialRemote,
  remoteEnabled = false,
  title,
  submitLabel,
  onSubmit,
  onUnbind,
  notice,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onBack?: () => void;
  workspaceId?: string;
  initialRemote?: WorkspaceRemoteDto | null;
  remoteEnabled?: boolean;
  title?: string;
  submitLabel?: string;
  onSubmit: (payload: WorkspaceRemoteUpsertPayload) => Promise<void>;
  onUnbind?: () => Promise<void>;
  /** A line above the error, e.g. that binding hides the phone's own files. */
  notice?: string;
}) {
  const { t } = useTranslation("workspace");
  const keyFileInputRef = React.useRef<HTMLInputElement>(null);

  const [host, setHost] = React.useState("");
  const [portText, setPortText] = React.useState("22");
  const [username, setUsername] = React.useState("");
  const [authType, setAuthType] = React.useState<WorkspaceRemoteAuthType>("PASSWORD");
  const [password, setPassword] = React.useState("");
  const [privateKey, setPrivateKey] = React.useState("");
  const [passphrase, setPassphrase] = React.useState("");
  const [remotePath, setRemotePath] = React.useState("~");
  const [verifiedPin, setVerifiedPin] = React.useState<EndpointHostKeyPin | null>(null);

  const [busyAction, setBusyAction] = React.useState<"test" | "browse" | "save" | "unbind" | null>(null);
  const [statusMessage, setStatusMessage] = React.useState<string | null>(null);
  const [errorMessage, setErrorMessage] = React.useState<string | null>(null);
  const [browseState, setBrowseState] = React.useState<WorkspaceRemoteProbeResponse | null>(null);
  const [tofuPrompt, setTofuPrompt] = React.useState<TofuPromptState | null>(null);
  const [unbindOpen, setUnbindOpen] = React.useState(false);
  const [browseTarget, setBrowseTarget] = React.useState<string | null>(null);
  const [changed, setChanged] = React.useState(false);
  const probe = React.useRef<AbortController | null>(null);
  const writingRef = React.useRef(false);
  const initialized = React.useRef(false);
  const returning = React.useRef(false);

  const hasExistingSecret = Boolean(workspaceId && initialRemote?.hasSecret);
  const canKeepExistingSecret = hasExistingSecret && initialRemote?.authType === authType;

  const initialPin = React.useMemo<EndpointHostKeyPin | null>(() => {
    const fp = initialRemote?.trustedFingerprint?.trim();
    const key = initialRemote ? normalizeEndpointKey(initialRemote.host, initialRemote.port) : null;
    if (!fp || !key) return null;
    return { endpointKey: key, fingerprint: fp, keyType: initialRemote?.trustedKeyType?.trim() || null };
  }, [initialRemote]);

  React.useEffect(() => () => probe.current?.abort(), []);
  React.useEffect(() => {
    if (!open) {
      initialized.current = false;
      probe.current?.abort();
      setPassword("");
      setPrivateKey("");
      setPassphrase("");
      return;
    }
    if (initialized.current) return;
    initialized.current = true;
    const initHost = initialRemote?.host ?? "";
    const initPort = initialRemote?.port ?? 22;
    if (!returning.current) {
      setHost(initHost);
      setPortText(String(initPort));
      setUsername(initialRemote?.username ?? "");
      setAuthType(initialRemote?.authType === "PRIVATE_KEY" ? "PRIVATE_KEY" : "PASSWORD");
      setRemotePath(initialRemote?.remotePath || "~");
    }
    returning.current = false;
    setChanged(false);
    setBrowseTarget(null);
    setPassword("");
    setPrivateKey("");
    setPassphrase("");
    setVerifiedPin(initialPin);
    setBusyAction(null);
    setStatusMessage(null);
    setErrorMessage(null);
    setBrowseState(null);
    setTofuPrompt(null);
    setUnbindOpen(false);
  }, [open, initialRemote, initialPin]);

  const busy = busyAction !== null;
  const writing = busyAction === "save" || busyAction === "unbind";
  const abortProbe = () => {
    probe.current?.abort();
    probe.current = null;
    setBusyAction((current) => (current === "test" || current === "browse" ? null : current));
    setBrowseTarget(null);
  };
  const cancelProbe = () => {
    abortProbe();
    setBrowseState(null);
    setErrorMessage(null);
    setTofuPrompt(null);
  };
  const exit = () => {
    cancelProbe();
    if (onBack) {
      returning.current = true;
      onBack();
    } else onOpenChange(false);
  };
  const markChanged = () => {
    abortProbe();
    if (statusMessage) setChanged(true);
    setStatusMessage(null);
    setErrorMessage(null);
  };

  const parsePort = (raw: string = portText): number | null => {
    const trimmed = raw.trim();
    if (!/^\d+$/.test(trimmed)) return null;
    const num = Number(trimmed);
    if (!Number.isInteger(num) || num < 1 || num > 65535) return null;
    return num;
  };

  const currentEndpointKey = normalizeEndpointKey(host, parsePort());
  const effectivePin: EndpointHostKeyPin | null = React.useMemo(() => {
    if (!currentEndpointKey) return null;
    if (verifiedPin && verifiedPin.endpointKey === currentEndpointKey) return verifiedPin;
    if (initialPin && initialPin.endpointKey === currentEndpointKey) return initialPin;
    return null;
  }, [currentEndpointKey, verifiedPin, initialPin]);

  const validateInputs = (): string | null => {
    if (!host.trim()) return t("remote.validation_host");
    if (parsePort() == null) return t("remote.validation_port");
    if (!username.trim()) return t("remote.validation_username");
    const hasSecretInput = authType === "PASSWORD" ? password.length > 0 : privateKey.trim().length > 0;
    if (!hasSecretInput && !canKeepExistingSecret) return t("remote.validation_secret");
    if (!remotePath.trim()) return t("remote.validation_path");
    return null;
  };

  const buildProbePayload = (options?: {
    browsePath?: string | null;
    acceptChangedFingerprint?: string | null;
  }): WorkspaceRemoteProbePayload => {
    const port = parsePort() ?? 22;
    const fp = effectivePin?.fingerprint ?? null;
    const kt = effectivePin?.keyType ?? null;
    return {
      host: host.trim(),
      port,
      username: username.trim(),
      authType,
      remotePath: remotePath.trim() || "~",
      ...(authType === "PASSWORD" && password.length > 0 ? { password } : {}),
      ...(authType === "PRIVATE_KEY" && privateKey.trim().length > 0
        ? { privateKey: privateKey.trim(), ...(passphrase.length > 0 ? { passphrase } : {}) }
        : {}),
      ...(fp ? { trustedFingerprint: fp } : {}),
      ...(kt ? { trustedKeyType: kt } : {}),
      ...(options?.browsePath ? { browsePath: options.browsePath } : {}),
      ...(options?.acceptChangedFingerprint ? { acceptChangedFingerprint: options.acceptChangedFingerprint } : {}),
    };
  };

  const invokeProbe = (kind: "test" | "browse", payload: WorkspaceRemoteProbePayload, signal?: AbortSignal) => {
    if (workspaceId) {
      return kind === "browse"
        ? workspaceApi.browseWorkspaceRemote(workspaceId, payload, signal)
        : workspaceApi.testWorkspaceRemote(workspaceId, payload, signal);
    }
    return kind === "browse"
      ? workspaceApi.browseRemote(payload, signal)
      : workspaceApi.testRemote(payload, signal);
  };

  const runProbe = async (
    kind: "test" | "browse",
    browsePath?: string | null,
    acceptChangedFingerprint?: string | null,
    payloadSnapshot?: WorkspaceRemoteProbePayload,
  ) => {
    if (writingRef.current) return;
    let payload: WorkspaceRemoteProbePayload;
    if (payloadSnapshot) {
      payload = {
        ...payloadSnapshot,
        ...(acceptChangedFingerprint ? { acceptChangedFingerprint } : {}),
      };
    } else {
      const validationError = validateInputs();
      if (validationError) {
        setErrorMessage(validationError);
        return;
      }
      payload = buildProbePayload({
        browsePath,
        acceptChangedFingerprint,
      });
    }
    const endpointKey = normalizeEndpointKey(payload.host, payload.port);
    probe.current?.abort();
    const controller = new AbortController();
    probe.current = controller;
    setBusyAction(kind);
    setErrorMessage(null);
    setBrowseTarget(kind === "browse" ? payload.browsePath ?? payload.remotePath ?? "~" : null);
    if (kind === "test") {
      setStatusMessage(null);
      setChanged(false);
    }
    try {
      const result = await invokeProbe(kind, payload, controller.signal);
      if (controller.signal.aborted) return;
      if (endpointKey) {
        setVerifiedPin({
          endpointKey,
          fingerprint: result.fingerprint,
          keyType: result.keyType || null,
        });
      }
      if (kind === "test") {
        if (result.resolvedPath) setRemotePath(result.resolvedPath);
        setStatusMessage(t("remote.test_success", { path: result.resolvedPath || payload.remotePath }));
      } else {
        setBrowseState(result);
        setBrowseTarget(null);
      }
    } catch (error) {
      if (controller.signal.aborted) return;
      const conflict = parseRemoteHostKeyConflict(error);
      if (conflict) {
        setTofuPrompt({
          conflict,
          onConfirm: () => {
            setTofuPrompt(null);
            // Pin the exact inspected fingerprint on retry for both UNTRUSTED and CHANGED.
            void runProbe(kind, browsePath, conflict.fingerprint, payload);
          },
        });
      } else {
        setErrorMessage(extractErrorMessage(error, t("remote.test_failed")));
      }
    } finally {
      if (probe.current === controller) {
        probe.current = null;
        setBusyAction(null);
      }
    }
  };

  const performSave = async (
    acceptChangedFingerprint?: string | null,
    snapshot?: {
      probePayload: WorkspaceRemoteProbePayload;
      endpointKey: string;
    },
  ) => {
    if (writingRef.current) return;
    let probePayload: WorkspaceRemoteProbePayload;
    let endpointKey: string;
    if (snapshot) {
      probePayload = {
        ...snapshot.probePayload,
        ...(acceptChangedFingerprint ? { acceptChangedFingerprint } : {}),
      };
      endpointKey = snapshot.endpointKey;
    } else {
      const validationError = validateInputs();
      if (validationError) {
        setErrorMessage(validationError);
        return;
      }
      const port = parsePort()!;
      endpointKey = normalizeEndpointKey(host, port)!;
      probePayload = buildProbePayload({
        browsePath: remotePath.trim(),
        acceptChangedFingerprint,
      });
    }
    probe.current?.abort();
    probe.current = null;
    setBrowseTarget(null);
    writingRef.current = true;
    setBusyAction("save");
    setErrorMessage(null);
    try {
      let pinnedFingerprint = probePayload.trustedFingerprint ?? null;
      let pinnedKeyType = probePayload.trustedKeyType ?? null;
      let finalRemotePath = probePayload.remotePath || "~";

      const needsProbe =
        !pinnedFingerprint ||
        acceptChangedFingerprint != null ||
        verifiedPin?.endpointKey !== endpointKey ||
        !isAbsoluteRemotePath(finalRemotePath);

      if (needsProbe) {
        const probeResult = await invokeProbe("test", probePayload);
        pinnedFingerprint = probeResult.fingerprint;
        pinnedKeyType = probeResult.keyType;
        if (probeResult.resolvedPath) {
          finalRemotePath = probeResult.resolvedPath;
          setRemotePath(probeResult.resolvedPath);
        }
        setVerifiedPin({
          endpointKey,
          fingerprint: pinnedFingerprint,
          keyType: pinnedKeyType || null,
        });
      }

      const upsertPayload: WorkspaceRemoteUpsertPayload = {
        host: probePayload.host,
        port: probePayload.port,
        username: probePayload.username,
        authType: probePayload.authType,
        remotePath: finalRemotePath,
        ...(probePayload.password ? { password: probePayload.password } : {}),
        ...(probePayload.privateKey
          ? { privateKey: probePayload.privateKey, ...(probePayload.passphrase ? { passphrase: probePayload.passphrase } : {}) }
          : {}),
        trustedFingerprint: pinnedFingerprint,
        trustedKeyType: pinnedKeyType,
      };
      await onSubmit(upsertPayload);
      onOpenChange(false);
    } catch (error) {
      const conflict = parseRemoteHostKeyConflict(error);
      if (conflict) {
        setTofuPrompt({
          conflict,
          onConfirm: () => {
            setTofuPrompt(null);
            void performSave(conflict.fingerprint, { probePayload, endpointKey });
          },
        });
      } else {
        setErrorMessage(extractErrorMessage(error, t("remote.save_failed")));
      }
    } finally {
      writingRef.current = false;
      setBusyAction(null);
    }
  };

  const handleKeyFileSelected = async (event: React.ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    event.target.value = "";
    if (!file) return;
    try {
      const text = await file.text();
      if (text.trim() && initialized.current) {
        markChanged();
        setPrivateKey(text.trim());
        setErrorMessage(null);
      }
    } catch (error) {
      setErrorMessage(extractErrorMessage(error, t("remote.save_failed")));
    }
  };

  const isFingerprintPinnedForCurrent = Boolean(effectivePin);

  return (
    <>
      <Dialog
        open={open}
        onOpenChange={(next) => {
          if (!next && !writing) exit();
        }}
      >
        <DialogContent className="max-h-[88svh] overflow-y-auto sm:max-w-lg">
          <DialogHeader>
            <DialogTitle>
              {title ?? (workspaceId ? t("remote.dialog_edit_title") : t("remote.dialog_create_title"))}
            </DialogTitle>
            <DialogDescription>{t("remote.card_desc_unconnected")}</DialogDescription>
          </DialogHeader>

          <div className="space-y-4" onInputCapture={markChanged}>
            <div className="grid grid-cols-[minmax(0,1fr)_6rem] gap-3 sm:grid-cols-3">
              <SettingsField label={t("remote.host")} className="sm:col-span-2">
                <Input
                  value={host}
                  onChange={(event) => {
                    const next = event.target.value;
                    if (normalizeEndpointKey(next, parsePort()) !== currentEndpointKey) {
                      setStatusMessage(null);
                      setBrowseState(null);
                      setTofuPrompt(null);
                    }
                    setHost(next);
                  }}
                  placeholder={t("remote.host_placeholder")}
                  data-testid="remote-host-input"
                />
              </SettingsField>
              <SettingsField label={t("remote.port")}>
                <Input
                  value={portText}
                  onChange={(event) => {
                    const next = event.target.value.replace(/\D/g, "").slice(0, 5);
                    if (normalizeEndpointKey(host, parsePort(next)) !== currentEndpointKey) {
                      setStatusMessage(null);
                      setBrowseState(null);
                      setTofuPrompt(null);
                    }
                    setPortText(next);
                  }}
                  inputMode="numeric"
                  data-testid="remote-port-input"
                />
              </SettingsField>
            </div>

            <SettingsField label={t("remote.username")}>
              <Input
                value={username}
                onChange={(event) => setUsername(event.target.value)}
                placeholder={t("remote.username_placeholder")}
                data-testid="remote-username-input"
              />
            </SettingsField>

            <div className="space-y-1.5">
              <span className="text-sm font-medium">{t("remote.auth_type")}</span>
              <SettingsSegmented
                value={authType}
                onChange={(next) => {
                  markChanged();
                  setAuthType(next);
                  setErrorMessage(null);
                }}
                options={[
                  { value: "PASSWORD", label: t("remote.auth_password") },
                  { value: "PRIVATE_KEY", label: t("remote.auth_private_key") },
                ]}
              />
            </div>

            {authType === "PASSWORD" ? (
              <SettingsField
                label={t("remote.password")}
                hint={canKeepExistingSecret ? t("remote.password_keep_hint") : undefined}
              >
                <Input
                  type="password"
                  value={password}
                  onChange={(event) => setPassword(event.target.value)}
                  placeholder={t("remote.password_placeholder")}
                  data-testid="remote-password-input"
                />
              </SettingsField>
            ) : (
              <div className="space-y-3">
                <SettingsField
                  label={t("remote.private_key")}
                  hint={canKeepExistingSecret ? t("remote.private_key_keep_hint") : undefined}
                >
                  <Textarea
                    value={privateKey}
                    onChange={(event) => setPrivateKey(event.target.value)}
                    placeholder={t("remote.private_key_placeholder")}
                    rows={4}
                    className="font-mono text-xs"
                    data-testid="remote-key-textarea"
                  />
                </SettingsField>
                <div className="flex items-center gap-2">
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => keyFileInputRef.current?.click()}
                  >
                    <Upload className="size-4" />
                    {t("remote.import_key_file")}
                  </Button>
                  <input
                    ref={keyFileInputRef}
                    type="file"
                    accept=".pem,.key,.ppk,text/plain,*/*"
                    className="hidden"
                    onChange={(event) => void handleKeyFileSelected(event)}
                  />
                </div>
                <SettingsField label={t("remote.passphrase")}>
                  <Input
                    type="password"
                    value={passphrase}
                    onChange={(event) => setPassphrase(event.target.value)}
                    placeholder={t("remote.passphrase_placeholder")}
                  />
                </SettingsField>
              </div>
            )}

            <SettingsField label={t("remote.remote_path")}>
              <Input
                value={remotePath}
                onChange={(event) => setRemotePath(event.target.value)}
                placeholder={t("remote.remote_path_placeholder")}
                className="font-mono text-sm"
                data-testid="remote-path-input"
              />
            </SettingsField>

            <div className="flex flex-wrap items-center gap-2">
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={writing || busyAction === "test"}
                onClick={() => void runProbe("test", null)}
                data-testid="remote-test-btn"
              >
                {busyAction === "test" ? (
                  <LoaderCircle className="size-4 animate-spin" />
                ) : (
                  <PlugZap className="size-4" />
                )}
                {busyAction === "test" ? t("remote.testing") : t("remote.test_btn")}
              </Button>
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={writing || busyAction === "browse"}
                onClick={() => void runProbe("browse", remotePath.trim() || "~")}
                data-testid="remote-browse-btn"
              >
                {busyAction === "browse" ? (
                  <LoaderCircle className="size-4 animate-spin" />
                ) : (
                  <FolderSearch className="size-4" />
                )}
                {busyAction === "browse" ? t("remote.browsing") : t("remote.browse_btn")}
              </Button>
              {isFingerprintPinnedForCurrent ? (
                <Badge variant="secondary" className="gap-1 font-normal">
                  <ShieldCheck className="size-3.5" />
                  {t("remote.trusted_badge")}
                </Badge>
              ) : null}
            </div>

            {changed && <p role="status" className="text-xs text-muted-foreground">{t("remote.changed")}</p>}
            {statusMessage ? (
              <p className="rounded-lg border border-primary/30 bg-primary/5 px-3 py-2 text-xs text-primary">
                {statusMessage}
              </p>
            ) : null}

            {notice ? <p className="text-xs text-muted-foreground">{notice}</p> : null}
            {errorMessage ? (
              <p className="rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive">
                {errorMessage}
              </p>
            ) : null}
          </div>

          <DialogFooter className="flex-wrap gap-2 sm:justify-between">
            <div>
              {workspaceId && remoteEnabled && onUnbind ? (
                <Button
                  type="button"
                  size="sm"
                  variant="destructive"
                  disabled={writing}
                  onClick={() => {
                    abortProbe();
                    setUnbindOpen(true);
                  }}
                >
                  <Unlink className="size-4" />
                  {t("remote.unbind_btn")}
                </Button>
              ) : null}
            </div>
            <div className="flex items-center gap-2">
              <Button
                type="button"
                variant="outline"
                disabled={writing}
                onClick={exit}
              >
                {t(onBack ? "remote.previous" : "remote.cancel")}
              </Button>
              <Button
                type="button"
                disabled={writing}
                onClick={() => void performSave()}
                data-testid="remote-save-btn"
              >
                {busyAction === "save" ? (
                  <LoaderCircle className="size-4 animate-spin" />
                ) : null}
                {busyAction === "save"
                  ? (workspaceId ? t("remote.saving") : t("remote.creating"))
                  : (submitLabel ?? (workspaceId ? t("remote.save_btn") : t("remote.create_btn")))}
              </Button>
            </div>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog
        open={browseState != null}
        onOpenChange={(next) => {
          if (!next) cancelProbe();
        }}
      >
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>{t("remote.browse_title")}</DialogTitle>
            <DialogDescription className="break-all font-mono text-xs">
              {browseState?.resolvedPath}
            </DialogDescription>
          </DialogHeader>
          <div className="space-y-2">
            <div className="flex items-center justify-between gap-2">
              <Button
                type="button"
                size="sm"
                variant="ghost"
                disabled={busy || !browseState?.parentPath}
                onClick={() => {
                  if (browseState?.parentPath) {
                    void runProbe("browse", browseState.parentPath);
                  }
                }}
              >
                <ArrowUp className="size-4" />
                {t("remote.browse_up")}
              </Button>
              {busyAction === "browse" ? (
                <LoaderCircle className="size-4 animate-spin text-muted-foreground" />
              ) : null}
            </div>
            {browseTarget && (
              <div role={errorMessage ? "alert" : "status"} className="space-y-1 break-all text-sm">
                <p>{t(errorMessage ? "remote.browse_failed" : "remote.browse_loading", { path: browseTarget })}</p>
                {errorMessage && <>
                  <p className="text-destructive">{errorMessage}</p>
                  <Button size="sm" variant="outline" onClick={() => void runProbe("browse", browseTarget)}>{t("chat_panel.retry")}</Button>
                  <Button size="sm" variant="ghost" onClick={() => { setBrowseTarget(null); setErrorMessage(null); }}>{t("remote.stay_here")}</Button>
                </>}
              </div>
            )}
            <div className="max-h-64 divide-y overflow-y-auto rounded-lg border">
              {browseState?.directories.length ? (
                browseState.directories.map((dir) => (
                  <button
                    key={dir.path}
                    type="button"
                    disabled={busy}
                    className="flex w-full items-center gap-2 px-3 py-2 text-left text-sm transition hover:bg-muted disabled:opacity-60"
                    onClick={() => void runProbe("browse", dir.path)}
                  >
                    <Folder className="size-4 shrink-0 text-primary" />
                    <span className="break-all">{dir.name}</span>
                  </button>
                ))
              ) : (
                <p className="px-3 py-8 text-center text-xs text-muted-foreground">
                  {t("remote.browse_empty")}
                </p>
              )}
            </div>
          </div>
          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              onClick={cancelProbe}
            >
              {t("remote.cancel")}
            </Button>
            <Button
              type="button"
              disabled={!!browseTarget}
              onClick={() => {
                if (browseState?.resolvedPath) {
                  if (remotePath !== browseState.resolvedPath) markChanged();
                  setRemotePath(browseState.resolvedPath);
                }
                cancelProbe();
              }}
            >
              {t("remote.browse_use_current")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog
        open={tofuPrompt != null}
        onOpenChange={(next) => {
          if (!next) { setTofuPrompt(null); setBrowseTarget(null); }
        }}
      >
        <DialogContent className="sm:max-w-md" data-testid="remote-tofu-dialog">
          <DialogHeader>
            <DialogTitle className="flex items-center gap-2">
              {tofuPrompt?.conflict.errorCode === "SSH_HOST_KEY_CHANGED" ? (
                <ShieldAlert className="size-5 text-destructive" />
              ) : (
                <ShieldCheck className="size-5 text-primary" />
              )}
              {tofuPrompt?.conflict.errorCode === "SSH_HOST_KEY_CHANGED"
                ? t("remote.tofu_changed_title")
                : t("remote.tofu_untrusted_title")}
            </DialogTitle>
            <DialogDescription>
              {tofuPrompt?.conflict.errorCode === "SSH_HOST_KEY_CHANGED"
                ? t("remote.tofu_changed_desc")
                : t("remote.tofu_untrusted_desc")}
            </DialogDescription>
          </DialogHeader>
          {tofuPrompt ? (
            <div className="space-y-2 rounded-lg border bg-muted/40 p-3 text-xs">
              {tofuPrompt.conflict.keyType ? (
                <div>
                  <p className="text-muted-foreground">{t("remote.tofu_key_type")}</p>
                  <p className="font-mono">{tofuPrompt.conflict.keyType}</p>
                </div>
              ) : null}
              {tofuPrompt.conflict.expectedFingerprint ? (
                <div>
                  <p className="text-muted-foreground">{t("remote.tofu_expected_fingerprint")}</p>
                  <p className="break-all font-mono">{tofuPrompt.conflict.expectedFingerprint}</p>
                </div>
              ) : null}
              <div>
                <p className="text-muted-foreground">{t("remote.tofu_fingerprint")}</p>
                <p className="break-all font-mono font-medium">{tofuPrompt.conflict.fingerprint}</p>
              </div>
            </div>
          ) : null}
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => { setTofuPrompt(null); setBrowseTarget(null); }}>
              {t("remote.cancel")}
            </Button>
            <Button
              type="button"
              variant={tofuPrompt?.conflict.errorCode === "SSH_HOST_KEY_CHANGED" ? "destructive" : "default"}
              onClick={() => tofuPrompt?.onConfirm()}
              data-testid="remote-tofu-confirm"
            >
              {tofuPrompt?.conflict.errorCode === "SSH_HOST_KEY_CHANGED"
                ? t("remote.tofu_accept_changed")
                : t("remote.tofu_trust_continue")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <ConfirmDeleteDialog
        open={unbindOpen}
        onOpenChange={setUnbindOpen}
        title={t("remote.unbind_title")}
        description={t("remote.unbind_desc")}
        loading={busyAction === "unbind"}
        onConfirm={async () => {
          if (!onUnbind || writingRef.current) return;
          probe.current?.abort();
          probe.current = null;
          setBrowseTarget(null);
          writingRef.current = true;
          setBusyAction("unbind");
          try {
            await onUnbind();
            setUnbindOpen(false);
            onOpenChange(false);
          } catch (error) {
            setErrorMessage(extractErrorMessage(error, t("remote.unbind_failed")));
            setUnbindOpen(false);
          } finally {
            writingRef.current = false;
            setBusyAction(null);
          }
        }}
      />
    </>
  );
}
