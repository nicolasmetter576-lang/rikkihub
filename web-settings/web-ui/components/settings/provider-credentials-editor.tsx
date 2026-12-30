import * as React from "react";
import { Copy, FlaskConical, FolderUp, Plus, RotateCcw, Trash2 } from "lucide-react";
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
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import {
  SettingsField,
  SettingsSelectField,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import {
  type ApiKeyDraftItem,
  type VertexServiceAccountDraftItem,
  isVertexInteractionsLocation,
  makeCredentialId,
  maskApiKeyPreview,
  mergeImportedServiceAccounts,
  parseBatchApiKeys,
  parseVertexServiceAccountJsons,
  resolvedVertexSaLocation,
} from "@overlay/lib/provider-credentials";
import api from "~/services/api";
import type {
  CredentialRotationStrategy,
  CredentialRuntimeStatus,
  CredentialStatusResponse,
  GoogleProviderProfile,
  ProviderProfile,
  TestCredentialResponse,
} from "@overlay/types/settings";

function useCredentialStatuses(providerId: string, refreshSignal: number) {
  const { t } = useTranslation("settings");
  const [statuses, setStatuses] = React.useState<Record<string, CredentialRuntimeStatus>>({});
  const [nowMs, setNowMs] = React.useState(() => Date.now());
  const [resetting, setResetting] = React.useState(false);

  const fetchStatuses = React.useCallback(async () => {
    try {
      const response = await api.get<CredentialStatusResponse>(`providers/${providerId}/credential-status`);
      setStatuses(response.statuses ?? {});
      setNowMs(Date.now());
    } catch {
      // Best-effort status fetch; do not block settings form.
    }
  }, [providerId]);

  React.useEffect(() => {
    void fetchStatuses();
  }, [fetchStatuses, refreshSignal]);

  const anyActiveCooldown = React.useMemo(
    () =>
      Object.values(statuses).some(
        (item) => item.status !== "healthy" && item.cooldownUntil > nowMs,
      ),
    [statuses, nowMs],
  );

  React.useEffect(() => {
    if (!anyActiveCooldown) return;
    const timer = window.setInterval(() => {
      const nextNow = Date.now();
      setNowMs(nextNow);
      if (
        Object.values(statuses).some(
          (item) => item.status !== "healthy" && item.cooldownUntil <= nextNow,
        )
      ) {
        void fetchStatuses();
      }
    }, 1000);
    return () => window.clearInterval(timer);
  }, [anyActiveCooldown, statuses, fetchStatuses]);

  const resetAll = async () => {
    setResetting(true);
    try {
      const response = await api.post<CredentialStatusResponse>(`providers/${providerId}/credentials/reset`, {});
      setStatuses(response.statuses ?? {});
      setNowMs(Date.now());
      toast.success(t("providers.credentials.reset_done"));
    } catch (error) {
      reportSettingsError(error, t("common.save_failed"));
    } finally {
      setResetting(false);
    }
  };

  return { statuses, nowMs, anyActiveCooldown, resetting, resetAll, refresh: fetchStatuses };
}

type CredentialTarget = Pick<ProviderProfile, "type" | "baseUrl" | "customHeaders"> &
  Pick<GoogleProviderProfile, "vertexAI" | "useServiceAccount" | "location">;

function useCredentialTest(
  providerId: string,
  items: (ApiKeyDraftItem | VertexServiceAccountDraftItem)[],
  expectedTarget: CredentialTarget | null,
  refresh: () => Promise<void>,
) {
  const { t } = useTranslation("settings");
  const [testingId, setTestingId] = React.useState<string | null>(null);
  const [testResult, setTestResult] = React.useState<{ item: typeof items[number]; ok: boolean } | null>(null);
  const request = React.useRef<AbortController | null>(null);
  const targetKey = JSON.stringify(expectedTarget);
  React.useLayoutEffect(() => {
    setTestResult(null);
    setTestingId(null);
    return () => {
      request.current?.abort();
      request.current = null;
    };
  }, [providerId, items, targetKey]);

  const test = async (item: typeof items[number]) => {
    if (!expectedTarget || request.current) return;
    const controller = new AbortController();
    request.current = controller;
    setTestingId(item.id);
    setTestResult(null);
    try {
      const credential = "key" in item
        ? { type: "api_key", ...(item.keyTouched ? { key: item.key } : {}) }
        : {
            type: "service_account",
            projectId: item.projectId,
            serviceAccountEmail: item.serviceAccountEmail,
            location: item.location,
            ...(item.privateKeyTouched ? { privateKey: item.privateKey } : {}),
          };
      const res = await api.post<TestCredentialResponse>(`providers/${providerId}/credentials/test`, {
        ...credential,
        credentialId: item.id,
        expectedTarget,
      }, { signal: controller.signal });
      if (controller.signal.aborted) return;
      if (res.error === "TARGET_CHANGED") {
        toast.warning(t("providers.credentials.target_changed"));
        return;
      }
      if (res.ok && expectedTarget.type === "google" && res.modelCount === 0) {
        toast.warning(t("providers.credentials.test_inconclusive"));
        return;
      }
      setTestResult({ item, ok: res.ok });
      if (res.ok) {
        toast.success(t("providers.credentials.test_ok"));
        await refresh();
      } else {
        toast.error(t("providers.credentials.test_failed", { error: res.error ?? "Unknown error" }));
      }
    } catch (error) {
      if (!controller.signal.aborted) reportSettingsError(error, t("common.save_failed"));
    } finally {
      if (request.current === controller) {
        request.current = null;
        setTestingId(null);
      }
    }
  };
  return { testingId, testResult, test };
}

function StatusBadge({
  enabled,
  configured,
  tested,
  status,
  nowMs,
}: {
  enabled: boolean;
  configured: boolean;
  tested?: boolean;
  status?: CredentialRuntimeStatus;
  nowMs: number;
}) {
  const { t } = useTranslation("settings");
  if (!configured) return <Badge variant="outline">{t("providers.credentials.status_empty")}</Badge>;
  if (!enabled) {
    return <Badge variant="outline">{t("common.disabled")}</Badge>;
  }
  if (status && status.status !== "healthy" && status.cooldownUntil > nowMs) {
    const seconds = Math.max(1, Math.ceil((status.cooldownUntil - nowMs) / 1000));
    return (
      <Badge variant={status.status === "auth_error" ? "destructive" : "secondary"}>
        {status.status === "auth_error"
          ? t("providers.credentials.status_auth_error", { seconds })
          : t("providers.credentials.status_cooling", { seconds })}
      </Badge>
    );
  }
  if (tested === false) return <Badge variant="destructive">{t("providers.credentials.status_error")}</Badge>;
  return <Badge variant="secondary">{t(tested ? "providers.credentials.status_verified" : "providers.credentials.status_unverified")}</Badge>;
}

export function RotationStrategyField({
  value,
  disabled,
  onChange,
}: {
  value: CredentialRotationStrategy;
  disabled?: boolean;
  onChange: (value: CredentialRotationStrategy) => void;
}) {
  const { t } = useTranslation("settings");
  return (
    <div className={disabled ? "pointer-events-none opacity-60" : ""}>
      <SettingsSelectField
        label={t("providers.credentials.rotation_strategy")}
        value={value}
        onValueChange={(next) => onChange(next === "failover" ? "failover" : "round_robin")}
        options={[
          { value: "round_robin", label: t("providers.credentials.rotation_round_robin") },
          { value: "failover", label: t("providers.credentials.rotation_failover") },
        ]}
      />
      <p className="mt-1 text-xs text-muted-foreground">{t("providers.credentials.rotation_hint")}</p>
    </div>
  );
}

function hasKey(item: ApiKeyDraftItem): boolean {
  return item.key.trim().length > 0 || (!item.keyTouched && item.keyConfigured);
}

function newApiKey(): ApiKeyDraftItem {
  return { id: makeCredentialId(), label: "", enabled: true, key: "", keyConfigured: false, keyPreview: "", keyTouched: true };
}

export function ApiKeysPoolEditor({
  providerId,
  items,
  expectedTarget,
  rotationStrategy,
  refreshSignal,
  disabled,
  onChangeItems,
  onChangeStrategy,
}: {
  providerId: string;
  items: ApiKeyDraftItem[];
  expectedTarget: CredentialTarget | null;
  rotationStrategy: CredentialRotationStrategy;
  refreshSignal: number;
  disabled?: boolean;
  onChangeItems: (next: ApiKeyDraftItem[]) => void;
  onChangeStrategy: (next: CredentialRotationStrategy) => void;
}) {
  const { t } = useTranslation("settings");
  const { statuses, nowMs, anyActiveCooldown, resetting, resetAll, refresh } =
    useCredentialStatuses(providerId, refreshSignal);
  const [batchOpen, setBatchOpen] = React.useState(false);
  const [batchText, setBatchText] = React.useState("");
  const { testingId, testResult, test } = useCredentialTest(providerId, items, expectedTarget, refresh);

  const [emptyKey, setEmptyKey] = React.useState(newApiKey);
  const enabledCount = items.filter(item => item.enabled && hasKey(item)).length;
  const multiple = items.length > 1;

  const updateItem = (id: string, patch: Partial<ApiKeyDraftItem>) => {
    onChangeItems(items.map((item) => (item.id === id ? { ...item, ...patch } : item)));
  };

  const handleBatchImport = () => {
    const incoming = parseBatchApiKeys(batchText);
    const existingKeys = new Set(items.map((item) => item.key.trim()).filter(Boolean));
    const added: ApiKeyDraftItem[] = incoming
      .filter((k) => !existingKeys.has(k))
      .map((k) => ({
        id: makeCredentialId(),
        label: "",
        enabled: true,
        key: k,
        keyConfigured: true,
        keyPreview: maskApiKeyPreview(k),
        keyTouched: true,
      }));
    if (added.length > 0) {
      onChangeItems([...items, ...added]);
    }
    toast.success(t("providers.credentials.imported_keys", { count: added.length }));
    setBatchText("");
    setBatchOpen(false);
  };

  return (
    <div className={multiple ? "space-y-2 md:col-span-2" : "min-w-0 space-y-1.5"}>
      <div className="flex flex-wrap items-center gap-1">
        <span className="mr-auto text-sm font-medium">
          {multiple
            ? t("providers.credentials.api_key_pool_title", { enabled: enabledCount, total: items.length })
            : t("providers.fields.api_key")}
        </span>
        {anyActiveCooldown && (
          <Button type="button" size="xs" variant="outline" disabled={resetting || disabled} onClick={() => void resetAll()}>
            <RotateCcw />{t("providers.credentials.reset_cooldown")}
          </Button>
        )}
        <Button type="button" size="icon-xs" variant="ghost" aria-label={t("providers.credentials.batch_paste")}
          title={t("providers.credentials.batch_paste")} disabled={disabled} onClick={() => setBatchOpen(true)}>
          <Copy />
        </Button>
        <Button type="button" size="icon-xs" variant="ghost" aria-label={t("providers.credentials.add_key")}
          title={t("providers.credentials.add_key")} disabled={disabled} onClick={() => onChangeItems([...items, newApiKey()])}>
          <Plus />
        </Button>
      </div>
      {multiple && (
        <RotationStrategyField value={rotationStrategy} disabled={disabled} onChange={onChangeStrategy} />
      )}
      {(items.length ? items : [emptyKey]).map((item, index) => {
        const name = `${t("providers.fields.api_key")} ${index + 1}`;
        return (
          <div key={multiple ? item.id : "single"} className={multiple ? "flex flex-wrap items-center gap-2 border-t py-2" : "space-y-1"}>
            <div className="flex min-w-0 flex-1 items-center gap-2">
              {multiple && <span className="text-xs tabular-nums text-muted-foreground">#{index + 1}</span>}
              <Input
                className="min-w-0 flex-1"
                type="password"
                autoComplete="off"
                aria-label={name}
                placeholder={item.keyConfigured && !item.keyTouched ? item.keyPreview || "••••••••" : t("providers.fields.api_key")}
                value={item.key}
                disabled={disabled}
                onChange={event => {
                  const key = event.target.value;
                  const next = { key, keyTouched: true, keyPreview: maskApiKeyPreview(key) };
                  if (items.length) updateItem(item.id, next);
                  else {
                    onChangeItems([{ ...emptyKey, ...next }]);
                    setEmptyKey(newApiKey());
                  }
                }}
              />
              {multiple && (
                <Input className="w-1/3" placeholder={t("providers.credentials.label_placeholder")} value={item.label}
                  aria-label={`${name} · ${t("providers.credentials.label_placeholder")}`}
                  disabled={disabled} onChange={event => updateItem(item.id, { label: event.target.value })} />
              )}
            </div>
            {items.length > 0 && (
              <div className="flex flex-wrap items-center gap-2">
                <StatusBadge enabled={item.enabled} configured={hasKey(item)}
                  tested={testResult?.item === item ? testResult.ok : undefined}
                  status={item.keyTouched ? undefined : statuses[item.id]} nowMs={nowMs} />
                {!multiple && (
                  <Input className="h-7 min-w-16 flex-1 border-0 bg-transparent px-1 text-xs shadow-none"
                    aria-label={`${name} · ${t("providers.credentials.label_placeholder")}`}
                    placeholder={t("providers.credentials.label_placeholder")} value={item.label} disabled={disabled}
                    onChange={event => updateItem(item.id, { label: event.target.value })} />
                )}
                <Button type="button" size="xs" variant="ghost" disabled={disabled || !expectedTarget || testingId !== null || !hasKey(item)}
                  aria-label={`${t("providers.credentials.test")} · ${name}`} aria-busy={testingId === item.id}
                  onClick={() => void test(item)}>
                  <FlaskConical />{testingId === item.id ? "…" : t("providers.credentials.test")}
                </Button>
                <Switch checked={item.enabled} disabled={disabled} aria-label={`${t("common.enabled")} · ${name}`}
                  onCheckedChange={enabled => updateItem(item.id, { enabled })} />
                <Button type="button" size="icon-xs" variant="ghost" disabled={disabled}
                  className="text-destructive" aria-label={`${t("common.delete")} · ${name}`}
                  onClick={() => onChangeItems(items.filter(entry => entry.id !== item.id))}>
                  <Trash2 />
                </Button>
              </div>
            )}
          </div>
        );
      })}

      <Dialog open={batchOpen} onOpenChange={setBatchOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("providers.credentials.batch_paste")}</DialogTitle>
            <DialogDescription>{t("providers.credentials.batch_paste_hint")}</DialogDescription>
          </DialogHeader>
          <Textarea
            rows={6}
            aria-label={`${t("providers.credentials.batch_paste")} · ${t("providers.fields.api_key")}`}
            autoComplete="off"
            spellCheck={false}
            className="font-mono text-xs"
            value={batchText}
            onChange={(event) => setBatchText(event.target.value)}
            placeholder="sk-..."
          />
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => setBatchOpen(false)}>
              {t("common.cancel")}
            </Button>
            <Button type="button" disabled={!batchText.trim()} onClick={handleBatchImport}>
              {t("providers.credentials.import")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}

export function VertexServiceAccountsEditor({
  providerId,
  defaultLocation,
  items,
  expectedTarget,
  rotationStrategy,
  interactionsActive = false,
  refreshSignal,
  disabled,
  onChangeItems,
  onChangeStrategy,
}: {
  providerId: string;
  defaultLocation: string;
  items: VertexServiceAccountDraftItem[];
  expectedTarget: CredentialTarget | null;
  rotationStrategy: CredentialRotationStrategy;
  interactionsActive?: boolean;
  refreshSignal: number;
  disabled?: boolean;
  onChangeItems: (next: VertexServiceAccountDraftItem[]) => void;
  onChangeStrategy: (next: CredentialRotationStrategy) => void;
}) {
  const { t } = useTranslation("settings");
  const { statuses, nowMs, anyActiveCooldown, resetting, resetAll, refresh } =
    useCredentialStatuses(providerId, refreshSignal);
  const fileInputRef = React.useRef<HTMLInputElement | null>(null);
  const [pasteOpen, setPasteOpen] = React.useState(false);
  const [pasteText, setPasteText] = React.useState("");
  const [editing, setEditing] = React.useState<{
    item: VertexServiceAccountDraftItem;
    isNew: boolean;
  } | null>(null);
  const { testingId, testResult, test } = useCredentialTest(providerId, items, expectedTarget, refresh);

  const enabledCount = items.filter(
    (item) =>
      item.enabled &&
      item.projectId.trim().length > 0 &&
      item.serviceAccountEmail.trim().length > 0 &&
      ((!item.privateKeyTouched && item.privateKeyConfigured) || item.privateKey.trim().length > 0),
  ).length;

  const applyImported = (imported: VertexServiceAccountDraftItem[], skippedCount: number) => {
    const { merged, addedCount } = mergeImportedServiceAccounts(items, imported);
    onChangeItems(merged);
    toast.success(
      skippedCount > 0
        ? t("providers.credentials.imported_sa_skipped", { count: addedCount, skipped: skippedCount })
        : t("providers.credentials.imported_sa", { count: addedCount }),
    );
  };

  const handleFilesSelected = async (files: FileList | null) => {
    if (!files || files.length === 0) return;
    const allAccounts: VertexServiceAccountDraftItem[] = [];
    let skipped = 0;
    for (const file of Array.from(files)) {
      try {
        const text = await file.text();
        const res = parseVertexServiceAccountJsons(text);
        allAccounts.push(...res.accounts);
        skipped += res.skippedCount;
      } catch {
        skipped++;
      }
    }
    applyImported(allAccounts, skipped);
  };

  return (
    <div className="space-y-3 rounded-xl border p-3 md:col-span-2">
      <input
        ref={fileInputRef}
        type="file"
        multiple
        accept="application/json,.json"
        className="hidden"
        onChange={(event) => {
          void handleFilesSelected(event.target.files);
          event.target.value = "";
        }}
      />

      <div className="flex flex-wrap items-center justify-between gap-2">
        <div>
          <p className="text-sm font-medium">
            {t("providers.credentials.sa_pool_title", { enabled: enabledCount, total: items.length })}
          </p>
          <p className="text-xs text-muted-foreground">{t("providers.credentials.save_required_hint")}</p>
        </div>
        <div className="flex flex-wrap gap-2">
          {anyActiveCooldown ? (
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={resetting || disabled}
              onClick={() => void resetAll()}
            >
              <RotateCcw className="size-3.5" />
              {t("providers.credentials.reset_cooldown")}
            </Button>
          ) : null}
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={disabled}
            onClick={() => fileInputRef.current?.click()}
          >
            <FolderUp className="size-3.5" />
            {t("providers.credentials.import_sa_files")}
          </Button>
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={disabled}
            onClick={() => setPasteOpen(true)}
          >
            <Copy className="size-3.5" />
            {t("providers.credentials.paste_sa_json")}
          </Button>
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={disabled}
            onClick={() =>
              setEditing({
                isNew: true,
                item: {
                  id: makeCredentialId(),
                  label: "",
                  projectId: "",
                  serviceAccountEmail: "",
                  location: "",
                  enabled: true,
                  privateKey: "",
                  privateKeyConfigured: false,
                  privateKeyTouched: true,
                },
              })
            }
          >
            <Plus className="size-3.5" />
            {t("providers.credentials.add_sa")}
          </Button>
        </div>
      </div>

      {items.length > 1 ? (
        <RotationStrategyField
          value={rotationStrategy}
          disabled={disabled}
          onChange={onChangeStrategy}
        />
      ) : null}

      {items.length === 0 ? (
        <p className="text-xs text-muted-foreground">{t("providers.credentials.empty_sas")}</p>
      ) : (
        <div className="space-y-2">
          {items.map((item, index) => {
            const effectiveLocation = resolvedVertexSaLocation(item.location, defaultLocation);
            const skippedByInteractions =
              interactionsActive && item.enabled && !isVertexInteractionsLocation(effectiveLocation);
            const name = t("providers.credentials.sa_item", { index: index + 1 });
            return (
              <div key={item.id} className="space-y-2 rounded-lg border p-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="min-w-0 flex-1 space-y-0.5">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="truncate text-sm font-medium">
                        {item.label.trim() || item.projectId.trim() || `SA #${index + 1}`}
                      </span>
                      <StatusBadge enabled={item.enabled} configured={Boolean(item.projectId.trim() && item.serviceAccountEmail.trim() &&
                        (item.privateKey.trim() || (!item.privateKeyTouched && item.privateKeyConfigured)))}
                        tested={testResult?.item === item ? testResult.ok : undefined}
                        status={item.privateKeyTouched ? undefined : statuses[item.id]} nowMs={nowMs} />
                      {skippedByInteractions ? (
                        <Badge variant="outline">{t("providers.credentials.interactions_skipped")}</Badge>
                      ) : null}
                    </div>
                    <p className="truncate font-mono text-xs text-muted-foreground">
                      {item.projectId || "-"} · {effectiveLocation}
                      {!item.location.trim() ? ` (${t("providers.credentials.inherited_location")})` : ""}
                    </p>
                    {item.serviceAccountEmail ? (
                      <p className="truncate text-xs text-muted-foreground">{item.serviceAccountEmail}</p>
                    ) : null}
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      aria-label={`${t("providers.credentials.test")} · ${name}`} aria-busy={testingId === item.id}
                      disabled={
                        disabled ||
                        !expectedTarget || testingId !== null ||
                        !item.serviceAccountEmail.trim() ||
                        ((!item.privateKeyConfigured || item.privateKeyTouched) && !item.privateKey.trim())
                      }
                      onClick={() => void test(item)}
                    >
                      <FlaskConical className="size-3.5" />
                      {testingId === item.id ? "..." : t("providers.credentials.test")}
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      aria-label={`${t("providers.credentials.duplicate")} · ${name}`}
                      disabled={disabled}
                      onClick={() =>
                        setEditing({
                          isNew: true,
                          item: {
                            ...item,
                            id: makeCredentialId(),
                            location: "",
                          },
                        })
                      }
                    >
                      {t("providers.credentials.duplicate")}
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      aria-label={`${t("common.edit")} · ${name}`}
                      disabled={disabled}
                      onClick={() => setEditing({ isNew: false, item })}
                    >
                      {t("common.edit")}
                    </Button>
                    <Switch
                      checked={item.enabled}
                      aria-label={`${t("common.enabled")} · ${name}`}
                      disabled={disabled}
                      onCheckedChange={(enabled) =>
                        onChangeItems(
                          items.map((entry) => (entry.id === item.id ? { ...entry, enabled } : entry)),
                        )
                      }
                    />
                    <Button
                      type="button"
                      size="icon-sm"
                      variant="ghost"
                      className="text-destructive"
                      aria-label={`${t("common.delete")} · ${name}`}
                      disabled={disabled}
                      onClick={() => onChangeItems(items.filter((entry) => entry.id !== item.id))}
                    >
                      <Trash2 className="size-4" />
                    </Button>
                  </div>
                </div>
              </div>
            );
          })}
        </div>
      )}

      <Dialog open={pasteOpen} onOpenChange={setPasteOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("providers.credentials.paste_sa_json")}</DialogTitle>
            <DialogDescription>{t("providers.credentials.paste_sa_json_hint")}</DialogDescription>
          </DialogHeader>
          <Textarea
            rows={7}
            aria-label={t("providers.credentials.paste_sa_json")}
            autoComplete="off"
            spellCheck={false}
            className="font-mono text-xs"
            value={pasteText}
            onChange={(event) => setPasteText(event.target.value)}
            placeholder='{"type":"service_account","project_id":"...","client_email":"...","private_key":"..."}'
          />
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => setPasteOpen(false)}>
              {t("common.cancel")}
            </Button>
            <Button
              type="button"
              disabled={!pasteText.trim()}
              onClick={() => {
                const res = parseVertexServiceAccountJsons(pasteText);
                applyImported(res.accounts, res.skippedCount);
                setPasteText("");
                setPasteOpen(false);
              }}
            >
              {t("providers.credentials.import")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog open={editing !== null} onOpenChange={(open) => !open && setEditing(null)}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("providers.fields.use_service_account")}</DialogTitle>
          </DialogHeader>
          {editing ? (
            <div className="space-y-3">
              <SettingsField label={t("providers.credentials.label_placeholder")}>
                <Input
                  value={editing.item.label}
                  onChange={(event) =>
                    setEditing({ ...editing, item: { ...editing.item, label: event.target.value } })
                  }
                />
              </SettingsField>
              <SettingsField label={t("providers.fields.project_id")}>
                <Input
                  value={editing.item.projectId}
                  onChange={(event) =>
                    setEditing({ ...editing, item: { ...editing.item, projectId: event.target.value } })
                  }
                />
              </SettingsField>
              <SettingsField label={t("providers.fields.service_account_email")}>
                <Input
                  value={editing.item.serviceAccountEmail}
                  onChange={(event) =>
                    setEditing({
                      ...editing,
                      item: { ...editing.item, serviceAccountEmail: event.target.value },
                    })
                  }
                />
              </SettingsField>
              <SettingsField label={t("providers.credentials.sa_location_optional")}>
                <Input
                  value={editing.item.location}
                  placeholder={defaultLocation || "us-central1"}
                  onChange={(event) =>
                    setEditing({ ...editing, item: { ...editing.item, location: event.target.value } })
                  }
                />
              </SettingsField>
              <SettingsField label={t("providers.fields.private_key")}>
                <Textarea
                  rows={4}
                  autoComplete="off"
                  spellCheck={false}
                  className="font-mono text-xs"
                  value={editing.item.privateKey}
                  placeholder={
                    editing.item.privateKeyConfigured && !editing.item.privateKeyTouched
                      ? "••••••••"
                      : "-----BEGIN PRIVATE KEY-----"
                  }
                  onChange={(event) =>
                    setEditing({
                      ...editing,
                      item: {
                        ...editing.item,
                        privateKey: event.target.value,
                        privateKeyTouched: true,
                      },
                    })
                  }
                />
                {editing.item.privateKeyConfigured && !editing.item.privateKeyTouched ? (
                  <p className="text-xs text-muted-foreground">{t("providers.fields.private_key_hint")}</p>
                ) : null}
              </SettingsField>
            </div>
          ) : null}
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => setEditing(null)}>
              {t("common.cancel")}
            </Button>
            <Button
              type="button"
              disabled={
                !editing ||
                !editing.item.projectId.trim() ||
                !editing.item.serviceAccountEmail.trim() ||
                (!editing.item.privateKeyConfigured && !editing.item.privateKey.trim())
              }
              onClick={() => {
                if (!editing) return;
                if (editing.isNew) {
                  onChangeItems([...items, editing.item]);
                } else {
                  onChangeItems(
                    items.map((entry) => (entry.id === editing.item.id ? editing.item : entry)),
                  );
                }
                setEditing(null);
              }}
            >
              {t("common.save")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
