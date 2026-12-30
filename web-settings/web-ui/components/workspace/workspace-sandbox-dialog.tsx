import * as React from "react";

import { Eye, EyeOff, LoaderCircle, PlugZap, ShieldAlert, ShieldCheck } from "lucide-react";
import { useTranslation } from "react-i18next";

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
import { Switch } from "~/components/ui/switch";
import { extractErrorMessage } from "~/lib/error";
import {
  SettingsField,
  SettingsSegmented,
} from "@overlay/components/settings/settings-ui";
import { workspaceApi } from "@overlay/lib/workspace";
import type {
  SandboxServicePreset,
  WorkspaceSandboxDto,
  WorkspaceSandboxUpsertPayload,
} from "@overlay/types/workspace";

const PRESETS: Record<
  SandboxServicePreset,
  { apiUrl: string; domain: string; template: string; minIdle: number; defaultIdle: number }
> = {
  e2b: {
    apiUrl: "https://api.e2b.app",
    domain: "e2b.app",
    template: "base",
    minIdle: 2,
    defaultIdle: 5,
  },
  qwen: {
    apiUrl: "https://cn-beijing.maas.qianwenaiapi.com/api/v1/agentstudio/sandbox",
    domain: "",
    template: "base",
    minIdle: 5,
    defaultIdle: 5,
  },
  custom: {
    apiUrl: "",
    domain: "",
    template: "base",
    minIdle: 2,
    defaultIdle: 5,
  },
};

const IDLE_MINUTE_OPTIONS = [2, 5, 10, 20] as const;

function normalizePreset(raw: string | undefined): SandboxServicePreset {
  const lower = raw?.trim().toLowerCase();
  if (lower === "qwen" || lower === "custom") return lower;
  return "e2b";
}

function normalizeUrlForCompare(raw: string): string {
  return raw.trim().replace(/\/+$/, "").toLowerCase();
}

function normalizeDomainForCompare(raw: string): string {
  return raw.trim().replace(/^\.+|\.+$/g, "").toLowerCase();
}

function dialectOf(preset: SandboxServicePreset): "e2b" | "qwen" {
  return preset === "qwen" ? "qwen" : "e2b";
}

export function WorkspaceSandboxDialog({
  open,
  onOpenChange,
  onBack,
  workspaceId,
  initialSandbox,
  title,
  submitLabel,
  onSubmit,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onBack?: () => void;
  workspaceId?: string;
  initialSandbox?: WorkspaceSandboxDto | null;
  title?: string;
  submitLabel?: string;
  onSubmit: (payload: WorkspaceSandboxUpsertPayload) => Promise<void>;
}) {
  const { t } = useTranslation("workspace");
  const [service, setService] = React.useState<SandboxServicePreset>("e2b");
  const [apiUrl, setApiUrl] = React.useState(PRESETS.e2b.apiUrl);
  const [domain, setDomain] = React.useState(PRESETS.e2b.domain);
  const [apiKey, setApiKey] = React.useState("");
  const [apiKeyVisible, setApiKeyVisible] = React.useState(false);
  const [template, setTemplate] = React.useState(PRESETS.e2b.template);
  const [workspaceDir, setWorkspaceDir] = React.useState("/home/user");
  const [idleMinutes, setIdleMinutes] = React.useState(5);
  const [autoPause, setAutoPause] = React.useState(true);
  const [publicAccess, setPublicAccess] = React.useState(false);

  const [busyAction, setBusyAction] = React.useState<"test" | "save" | null>(null);
  const [testPassed, setTestPassed] = React.useState(false);
  const [testFailed, setTestFailed] = React.useState(false);
  const [statusMessage, setStatusMessage] = React.useState<string | null>(null);
  const [errorMessage, setErrorMessage] = React.useState<string | null>(null);
  const [resetConfirmSandboxId, setResetConfirmSandboxId] = React.useState<string | null>(null);
  const [resetKillFailedSandboxId, setResetKillFailedSandboxId] = React.useState<string | null>(null);
  const [forceClearConfirmSandboxId, setForceClearConfirmSandboxId] = React.useState<string | null>(null);

  const mountedRef = React.useRef(true);
  const probeRef = React.useRef<AbortController | null>(null);
  const initializedRef = React.useRef(false);
  const returningRef = React.useRef(false);

  const hasExistingKey = Boolean(workspaceId && initialSandbox?.hasApiKey);
  const activeSandboxId = initialSandbox?.sandboxId?.trim() || null;

  React.useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      probeRef.current?.abort();
    };
  }, []);

  React.useEffect(() => {
    if (resetConfirmSandboxId && resetConfirmSandboxId !== activeSandboxId) {
      setResetConfirmSandboxId(null);
    }
    if (resetKillFailedSandboxId && resetKillFailedSandboxId !== activeSandboxId) {
      setResetKillFailedSandboxId(null);
    }
    if (forceClearConfirmSandboxId && forceClearConfirmSandboxId !== activeSandboxId) {
      setForceClearConfirmSandboxId(null);
    }
  }, [activeSandboxId, resetConfirmSandboxId, resetKillFailedSandboxId, forceClearConfirmSandboxId]);
  React.useEffect(() => {
    if (!open) {
      initializedRef.current = false;
      probeRef.current?.abort();
      setApiKey("");
      setApiKeyVisible(false);
      return;
    }
    if (initializedRef.current) return;
    initializedRef.current = true;
    const preset = normalizePreset(initialSandbox?.service);
    if (!returningRef.current) {
      setService(preset);
      setApiUrl(initialSandbox?.apiUrl ?? PRESETS[preset].apiUrl);
      setDomain(initialSandbox?.domain ?? PRESETS[preset].domain);
      setTemplate(initialSandbox?.template ?? PRESETS[preset].template);
      setWorkspaceDir(initialSandbox?.workspaceDir ?? "/home/user");
      setIdleMinutes(
        Math.max(PRESETS[preset].minIdle, initialSandbox?.idleMinutes ?? PRESETS[preset].defaultIdle),
      );
      setAutoPause(initialSandbox?.autoPause ?? true);
      setPublicAccess(initialSandbox?.publicAccess ?? false);
    }
    returningRef.current = false;
    setApiKey("");
    setApiKeyVisible(false);
    setBusyAction(null);
    setTestPassed(false);
    setTestFailed(false);
    setStatusMessage(null);
    setErrorMessage(null);
    setResetConfirmSandboxId(null);
    setResetKillFailedSandboxId(null);
    setForceClearConfirmSandboxId(null);
  }, [open, initialSandbox]);

  const busy = busyAction !== null;

  const markEdited = () => {
    probeRef.current?.abort();
    probeRef.current = null;
    setBusyAction((cur) => (cur === "test" ? null : cur));
    setTestPassed(false);
    setStatusMessage(null);
    setErrorMessage(null);
    setResetKillFailedSandboxId(null);
  };

  const handleSelectPreset = (next: SandboxServicePreset) => {
    if (next === service) return;
    const prev = PRESETS[service];
    const target = PRESETS[next];
    setService(next);
    if (!apiUrl.trim() || apiUrl.trim() === prev.apiUrl) {
      setApiUrl(target.apiUrl);
    }
    if (!domain.trim() || domain.trim() === prev.domain) {
      setDomain(target.domain);
    }
    if (!template.trim() || template.trim() === prev.template) {
      setTemplate(target.template);
    }
    setIdleMinutes((cur) => Math.max(target.minIdle, cur));
    markEdited();
  };

  const resolvedApiUrl = apiUrl.trim() || PRESETS[service].apiUrl;
  const resolvedDomain = domain.trim() || (service === "e2b" ? PRESETS.e2b.domain : "");
  const resolvedTemplate = template.trim() || PRESETS[service].template;
  const resolvedDir = workspaceDir.trim() || "/home/user";
  const resolvedIdle = Math.max(PRESETS[service].minIdle, idleMinutes);

  const initialPreset = normalizePreset(initialSandbox?.service);
  const endpointChanged = Boolean(
    workspaceId &&
      initialSandbox &&
      (dialectOf(service) !== dialectOf(initialPreset) ||
        normalizeUrlForCompare(resolvedApiUrl) !== normalizeUrlForCompare(initialSandbox.apiUrl) ||
        normalizeDomainForCompare(resolvedDomain) !== normalizeDomainForCompare(initialSandbox.domain)),
  );

  const creationChanged = Boolean(
    activeSandboxId &&
      initialSandbox &&
      (endpointChanged ||
        resolvedTemplate !== (initialSandbox.template || PRESETS[initialPreset].template) ||
        autoPause !== initialSandbox.autoPause ||
        publicAccess !== initialSandbox.publicAccess),
  );

  const needsExplicitKey = !hasExistingKey || endpointChanged;

  const validate = (): string | null => {
    if (!resolvedApiUrl || !/^https?:\/\//i.test(resolvedApiUrl)) {
      return t("sandbox.validation_url");
    }
    if (!resolvedDir.startsWith("/")) {
      return t("sandbox.validation_dir");
    }
    if (needsExplicitKey && !apiKey.trim()) {
      return endpointChanged && hasExistingKey
        ? t("sandbox.api_key_endpoint_changed")
        : t("sandbox.validation_key");
    }
    return null;
  };

  const buildPayload = (
    resetActiveSandbox = false,
    forceClearLocalWithoutKill = false,
  ): WorkspaceSandboxUpsertPayload => ({
    service,
    apiUrl: resolvedApiUrl,
    domain: resolvedDomain,
    ...(apiKey.trim() ? { apiKey: apiKey.trim() } : {}),
    template: resolvedTemplate,
    workspaceDir: resolvedDir,
    idleMinutes: resolvedIdle,
    autoPause,
    publicAccess,
    resetActiveSandbox,
    ...(forceClearLocalWithoutKill ? { forceClearLocalWithoutKill: true } : {}),
  });

  const handleTest = async () => {
    const err = validate();
    if (err) {
      setErrorMessage(err);
      return;
    }
    probeRef.current?.abort();
    const controller = new AbortController();
    probeRef.current = controller;
    setBusyAction("test");
    setErrorMessage(null);
    setStatusMessage(null);
    setTestPassed(false);
    setTestFailed(false);
    try {
      const payload = buildPayload(false);
      if (workspaceId) {
        await workspaceApi.testWorkspaceSandbox(workspaceId, payload, controller.signal);
      } else {
        await workspaceApi.testSandbox(payload, controller.signal);
      }
      if (probeRef.current !== controller) return;
      setTestPassed(true);
      setTestFailed(false);
      setStatusMessage(t("sandbox.test_ok"));
    } catch (caught) {
      if (controller.signal.aborted) return;
      setTestPassed(false);
      setTestFailed(true);
      setErrorMessage(extractErrorMessage(caught, t("sandbox.test_failed")));
    } finally {
      if (probeRef.current === controller) {
        probeRef.current = null;
        setBusyAction(null);
      }
    }
  };

  const commitSave = async (resetActiveSandbox: boolean, forceClearLocalWithoutKill = false) => {
    const err = validate();
    if (err) {
      setErrorMessage(err);
      return;
    }
    const originSandboxId = activeSandboxId;
    setBusyAction("save");
    setErrorMessage(null);
    setStatusMessage(null);
    try {
      await onSubmit(buildPayload(resetActiveSandbox, forceClearLocalWithoutKill));
      if (!mountedRef.current) return;
      setResetConfirmSandboxId(null);
      setForceClearConfirmSandboxId(null);
      setResetKillFailedSandboxId(null);
      onOpenChange(false);
    } catch (caught) {
      if (!mountedRef.current) return;
      setErrorMessage(extractErrorMessage(caught, t("sandbox.save_failed")));
      if (resetActiveSandbox && originSandboxId && !forceClearLocalWithoutKill) {
        setResetConfirmSandboxId(null);
        setResetKillFailedSandboxId(originSandboxId);
      }
    } finally {
      if (mountedRef.current) setBusyAction(null);
    }
  };

  const handleExit = () => {
    if (busy) return;
    if (onBack) {
      returningRef.current = true;
      onBack();
    } else {
      onOpenChange(false);
    }
  };

  const idleOptions = IDLE_MINUTE_OPTIONS.filter((m) => m >= PRESETS[service].minIdle);

  return (
    <>
      <Dialog open={open} onOpenChange={(next) => (!next ? handleExit() : onOpenChange(true))}>
        <DialogContent className="max-h-[90vh] overflow-y-auto sm:max-w-lg">
          <DialogHeader>
            <DialogTitle>{title ?? t("sandbox.dialog_edit_title")}</DialogTitle>
            <DialogDescription>
              {activeSandboxId
                ? t("sandbox.plan_a_locked_hint", { id: activeSandboxId.slice(0, 16) })
                : t("sandbox.lazy_billing_hint")}
            </DialogDescription>
          </DialogHeader>

          <div className="space-y-3">
            <SettingsField label={t("sandbox.service")}>
              <SettingsSegmented
                value={service}
                onChange={(next) => handleSelectPreset(next as SandboxServicePreset)}
                options={[
                  { value: "e2b", label: t("sandbox.preset_e2b") },
                  { value: "qwen", label: t("sandbox.preset_qwen") },
                  { value: "custom", label: t("sandbox.preset_custom") },
                ]}
              />
            </SettingsField>

            <SettingsField
              label={t("sandbox.api_key")}
              hint={
                hasExistingKey && endpointChanged && !apiKey.trim()
                  ? t("sandbox.api_key_endpoint_changed")
                  : hasExistingKey
                    ? t("sandbox.api_key_saved_hint")
                    : undefined
              }
            >
              <div className="relative">
                <Input
                  type={apiKeyVisible ? "text" : "password"}
                  autoComplete="off"
                  value={apiKey}
                  disabled={busy}
                  placeholder={hasExistingKey && !endpointChanged ? t("sandbox.api_key_saved_placeholder") : "e2b_..."}
                  onChange={(e) => {
                    setApiKey(e.target.value);
                    markEdited();
                  }}
                  className="pr-9 font-mono"
                />
                <button
                  type="button"
                  className="absolute right-2 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground"
                  aria-label={apiKeyVisible ? t("sandbox.hide_key") : t("sandbox.show_key")}
                  onClick={() => setApiKeyVisible((v) => !v)}
                >
                  {apiKeyVisible ? <EyeOff className="size-4" /> : <Eye className="size-4" />}
                </button>
              </div>
            </SettingsField>

            {(service === "custom" || apiUrl.trim() !== PRESETS[service].apiUrl) && (
              <SettingsField label={t("sandbox.api_url")}>
                <Input
                  type="url"
                  value={apiUrl}
                  disabled={busy}
                  placeholder="https://api.e2b.app"
                  onChange={(e) => {
                    setApiUrl(e.target.value);
                    markEdited();
                  }}
                  className="font-mono"
                />
              </SettingsField>
            )}

            {(service !== "qwen" || domain.trim().length > 0) && (
              <SettingsField label={t("sandbox.domain")}>
                <Input
                  value={domain}
                  disabled={busy}
                  placeholder={t("sandbox.domain_placeholder")}
                  onChange={(e) => {
                    setDomain(e.target.value);
                    markEdited();
                  }}
                  className="font-mono"
                />
              </SettingsField>
            )}

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <SettingsField label={t("sandbox.template")}>
                <Input
                  value={template}
                  disabled={busy}
                  placeholder="base"
                  onChange={(e) => {
                    setTemplate(e.target.value);
                    markEdited();
                  }}
                  className="font-mono"
                />
              </SettingsField>
              <SettingsField label={t("sandbox.working_dir")}>
                <Input
                  value={workspaceDir}
                  disabled={busy}
                  placeholder="/home/user"
                  onChange={(e) => {
                    setWorkspaceDir(e.target.value);
                    markEdited();
                  }}
                  className="font-mono"
                />
              </SettingsField>
            </div>

            <SettingsField
              label={t("sandbox.idle")}
              hint={service === "qwen" ? t("sandbox.qwen_min_idle_hint") : t("sandbox.idle_desc")}
            >
              <div className="flex flex-wrap gap-1.5">
                {idleOptions.map((minutes) => (
                  <Button
                    key={minutes}
                    type="button"
                    size="sm"
                    variant={resolvedIdle === minutes ? "default" : "outline"}
                    disabled={busy}
                    onClick={() => {
                      setIdleMinutes(minutes);
                      markEdited();
                    }}
                  >
                    {t("sandbox.minutes", { count: minutes })}
                  </Button>
                ))}
              </div>
            </SettingsField>

            <div className="flex items-center justify-between gap-3 rounded-lg border px-3 py-2">
              <div className="min-w-0 space-y-0.5">
                <p className="text-sm font-medium">{t("sandbox.auto_pause")}</p>
                <p className="text-xs text-muted-foreground">
                  {autoPause ? t("sandbox.auto_pause_on_desc") : t("sandbox.auto_pause_off_desc")}
                </p>
              </div>
              <Switch
                aria-label={t("sandbox.auto_pause")}
                checked={autoPause}
                disabled={busy}
                onCheckedChange={(checked) => {
                  setAutoPause(checked);
                  markEdited();
                }}
              />
            </div>

            <div className="flex items-center justify-between gap-3 rounded-lg border px-3 py-2">
              <div className="min-w-0 space-y-0.5">
                <p className="text-sm font-medium">{t("sandbox.public_access")}</p>
                <p className="text-xs text-muted-foreground">{t("sandbox.public_access_desc")}</p>
              </div>
              <Switch
                aria-label={t("sandbox.public_access")}
                checked={publicAccess}
                disabled={busy}
                onCheckedChange={(checked) => {
                  setPublicAccess(checked);
                  markEdited();
                }}
              />
            </div>

            <Button
              type="button"
              variant="secondary"
              size="sm"
              className="w-full"
              disabled={busy}
              onClick={() => void handleTest()}
            >
              {busyAction === "test" ? (
                <LoaderCircle className="size-4 animate-spin" />
              ) : testPassed ? (
                <ShieldCheck className="size-4" />
              ) : (
                <PlugZap className="size-4" />
              )}
              {busyAction === "test" ? t("sandbox.testing") : t("sandbox.test")}
            </Button>

            {statusMessage ? (
              <p className="flex items-center gap-1.5 text-xs text-emerald-600 dark:text-emerald-400">
                <ShieldCheck className="size-3.5 shrink-0" />
                <span>{statusMessage}</span>
              </p>
            ) : null}

            {errorMessage ? (
              <div className="space-y-1.5">
                <p role="alert" className="flex items-start gap-1.5 text-xs text-destructive">
                  <ShieldAlert className="mt-0.5 size-3.5 shrink-0" />
                  <span>{errorMessage}</span>
                </p>
                {resetKillFailedSandboxId != null && resetKillFailedSandboxId === activeSandboxId ? (
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    className="h-auto px-2 py-1 text-xs text-destructive hover:text-destructive"
                    disabled={busy}
                    onClick={() => setForceClearConfirmSandboxId(resetKillFailedSandboxId)}
                  >
                    {t("sandbox.clear_local_record")}
                  </Button>
                ) : null}
              </div>
            ) : null}
          </div>

          <DialogFooter className="gap-2 sm:justify-end">
            <Button type="button" variant="outline" disabled={busy} onClick={handleExit}>
              {onBack ? t("files.back") : t("files.cancel")}
            </Button>
            <Button
              type="button"
              disabled={busy}
              onClick={() => {
                if (creationChanged) {
                  const err = validate();
                  if (err) {
                    setErrorMessage(err);
                  } else if (activeSandboxId) {
                    setResetConfirmSandboxId(activeSandboxId);
                  }
                } else {
                  void commitSave(false);
                }
              }}
            >
              {busyAction === "save" ? <LoaderCircle className="size-4 animate-spin" /> : null}
              {creationChanged
                ? t("sandbox.save_and_reset")
                : testFailed
                  ? t("sandbox.save_anyway")
                  : (submitLabel ?? t("files.save"))}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog
        open={resetConfirmSandboxId != null && resetConfirmSandboxId === activeSandboxId}
        onOpenChange={(nextOpen) => {
          if (!nextOpen) setResetConfirmSandboxId(null);
        }}
      >
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("sandbox.save_and_reset_title")}</DialogTitle>
            <DialogDescription>
              {t("sandbox.save_and_reset_confirm", { id: resetConfirmSandboxId ?? "" })}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              disabled={busyAction === "save"}
              onClick={() => setResetConfirmSandboxId(null)}
            >
              {t("files.cancel")}
            </Button>
            <Button
              type="button"
              variant="destructive"
              disabled={busyAction === "save"}
              onClick={() => void commitSave(true, false)}
            >
              {busyAction === "save" ? <LoaderCircle className="size-4 animate-spin" /> : null}
              {t("sandbox.save_and_reset")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog
        open={forceClearConfirmSandboxId != null && forceClearConfirmSandboxId === activeSandboxId}
        onOpenChange={(nextOpen) => {
          if (!nextOpen) setForceClearConfirmSandboxId(null);
        }}
      >
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("sandbox.clear_local_record")}</DialogTitle>
            <DialogDescription>
              {t("sandbox.clear_local_record_confirm", { id: forceClearConfirmSandboxId ?? "" })}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              disabled={busyAction === "save"}
              onClick={() => setForceClearConfirmSandboxId(null)}
            >
              {t("files.cancel")}
            </Button>
            <Button
              type="button"
              variant="destructive"
              disabled={busyAction === "save"}
              onClick={() => void commitSave(true, true)}
            >
              {busyAction === "save" ? <LoaderCircle className="size-4 animate-spin" /> : null}
              {t("sandbox.clear_local_record")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}
