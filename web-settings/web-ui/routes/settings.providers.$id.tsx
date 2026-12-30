import * as React from "react";
import { hashKey, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";

import { CodexAccounts } from "@overlay/components/settings/codex-accounts";
import { CliProviderPage } from "@overlay/components/settings/cli-provider";
import { ProviderModelCatalog } from "@overlay/components/settings/provider-model-catalog";
import { SettingsPending } from "~/components/settings-pending";
import { panelSession } from "~/hooks/use-panel-draft";
import { useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import { ProviderSpendLimit } from "@overlay/components/settings/provider-spend-limit";
import { useLocation, useNavigate, useParams } from "react-router";
import { ChevronRight, Plus, RefreshCw, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { AIIcon } from "~/components/ui/ai-icon";
import { Button } from "~/components/ui/button";
import { AIAvatarEditor, submitPendingModelAvatar, type PendingAvatarSelection } from "@overlay/components/settings/ai-avatar-editor";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import {
  ConfirmDeleteDialog,
  SettingsField,
  SettingsPageHeader,
  SettingsSelectField,
  SettingsSwitchRow,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { ProviderHeadersEditor } from "@overlay/components/settings/provider-headers-editor";
import {
  ApiKeysPoolEditor,
  VertexServiceAccountsEditor,
} from "@overlay/components/settings/provider-credentials-editor";
import { ModelPricingFields } from "@overlay/components/settings/model-pricing-fields";
import {
  type ApiKeyDraftItem,
  type VertexServiceAccountDraftItem,
  buildApiKeysPayload,
  buildServiceAccountsPayload,
  toApiKeyDraftItems,
  toServiceAccountDraftItems,
  vertexSaInteractionsStatus,
} from "@overlay/lib/provider-credentials";
import { parseProviderHeaders, providerHeadersDraft, providerHeadersPayload } from "@overlay/lib/provider-headers";
import { getDisplayName, getModelDisplayName } from "~/lib/display";
import { hasCapability, hasLoadedCapability } from "~/lib/runtime-capabilities";
import {
  applyModelCapabilities,
  BUILTIN_TOOL_TYPES,
  type BuiltInToolScope,
  type BuiltInToolType,
  type EffectiveProviderScope,
  getBuiltInToolScope,
  getProviderType,
  hasBuiltInTool,
  isBuiltInProvider,
  MODEL_ABILITIES,
  MODEL_MODALITIES,
  MODEL_TYPES,
  newProviderModel,
  shouldDetectCapabilities,
  toggleBuiltInTool,
  toggleListValue,
} from "@overlay/lib/settings";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";

// Same default and bound as the app (Model.kt: DEFAULT_MODEL_CONTEXT_LENGTH / MAX_MODEL_CONTEXT_LENGTH).
const DEFAULT_MODEL_CONTEXT_LENGTH = 1_000_000;
const MAX_MODEL_CONTEXT_LENGTH = 100_000_000;
import type {
  ApiKeyEntry,
  ClaudePromptCacheTtl,
  CredentialRotationStrategy,
  ModelAbility,
  ModelCapabilities,
  ModelsDevStatus,
  ModelType,
  ProviderModel,
  ProviderProfile,
  VertexServiceAccount,
} from "@overlay/types/settings";

const modelsDevKey = ["providers", "models-dev"] as const;
const modelsDevPath = "providers/models-dev";

type ProviderDraft = {
  providerHeadersJson: string;
  id: string;
  enabled: boolean;
  name: string;
  models: ProviderModel[];
  apiKey: string;
  apiKeys: ApiKeyDraftItem[];
  rotationStrategy: CredentialRotationStrategy;
  baseUrl: string;
  type: ProviderProfile["type"];
  chatCompletionsPath: string;
  responsesPath: string;
  useResponseApi: boolean;
  includeHistoryReasoning: boolean;
  promptCaching: boolean;
  promptCacheTtl: ClaudePromptCacheTtl;
  vertexAI: boolean;
  useInteractionsApi: boolean;
  streamFunctionCallArguments: boolean;
  useServiceAccount: boolean;
  privateKey: string;
  serviceAccounts: VertexServiceAccountDraftItem[];
  serviceAccountEmail: string;
  location: string;
  projectId: string;
  clientVersion: string;
};

function readField(provider: ProviderProfile, key: string): unknown {
  return (provider as unknown as Record<string, unknown>)[key];
}

export function connectionDraft(provider: ProviderProfile): ProviderDraft {
  return {
    providerHeadersJson: providerHeadersDraft(provider),
    id: provider.id,
    enabled: provider.enabled,
    name: provider.name,
    models: provider.models,
    apiKey: String(readField(provider, "apiKey") ?? ""),
    apiKeys: toApiKeyDraftItems(readField(provider, "apiKeys") as ApiKeyEntry[] | undefined),
    rotationStrategy: readField(provider, "rotationStrategy") === "failover" ? "failover" : "round_robin",
    baseUrl: String(readField(provider, "baseUrl") ?? ""),
    type: getProviderType(provider),
    chatCompletionsPath: String(readField(provider, "chatCompletionsPath") ?? "/chat/completions"),
    responsesPath: String(readField(provider, "responsesPath") ?? "/responses"),
    useResponseApi: readField(provider, "useResponseApi") === true,
    includeHistoryReasoning: readField(provider, "includeHistoryReasoning") !== false,
    promptCaching: readField(provider, "promptCaching") === true,
    promptCacheTtl: (readField(provider, "promptCacheTtl") as ClaudePromptCacheTtl | undefined) ?? "5m",
    vertexAI: readField(provider, "vertexAI") === true,
    useInteractionsApi: readField(provider, "useInteractionsApi") === true,
    streamFunctionCallArguments: readField(provider, "streamFunctionCallArguments") !== false,
    useServiceAccount: readField(provider, "useServiceAccount") === true,
    privateKey: String(readField(provider, "privateKey") ?? ""),
    serviceAccounts: toServiceAccountDraftItems(
      readField(provider, "serviceAccounts") as VertexServiceAccount[] | undefined,
    ),
    serviceAccountEmail: String(readField(provider, "serviceAccountEmail") ?? ""),
    location: String(readField(provider, "location") ?? "us-central1"),
    projectId: String(readField(provider, "projectId") ?? ""),
    clientVersion: String(readField(provider, "clientVersion") ?? ""),
  };
}

const connectionLabels = {
  name: "fields.name",
  enabled: "fields.enabled",
  baseUrl: "fields.base_url",
  chatCompletionsPath: "fields.chat_completions_path",
  responsesPath: "fields.responses_path",
  useResponseApi: "fields.use_response_api",
  includeHistoryReasoning: "fields.include_history_reasoning",
  promptCaching: "fields.prompt_caching",
  promptCacheTtl: "fields.prompt_cache_ttl",
  vertexAI: "fields.vertex_ai",
  useInteractionsApi: "fields.use_interactions_api",
  streamFunctionCallArguments: "fields.stream_function_call_arguments",
  useServiceAccount: "fields.use_service_account",
  location: "fields.location",
  clientVersion: "fields.client_version",
  rotationStrategy: "credentials.rotation_strategy",
  providerHeadersJson: "headers.title",
  apiKeys: "fields.api_key",
  serviceAccounts: "fields.use_service_account",
} as const;
type ConnectionField = keyof typeof connectionLabels;
type ConnectionChanges = Partial<Pick<ProviderDraft, ConnectionField>>;
type ConnectionEdit = {
  changes: ConnectionChanges;
  before: Record<string, unknown>;
};

function connectionFields(changes: ConnectionChanges) {
  const fields = new Set(Object.keys(changes));
  if (fields.delete("providerHeadersJson")) fields.add("customHeaders");
  // A replacement credential belongs to the target the user saw when entering it.
  if (fields.has("apiKeys") || fields.has("serviceAccounts") || fields.has("customHeaders")) {
    for (const field of ["baseUrl", "customHeaders", "vertexAI", "useServiceAccount", "location"]) fields.add(field);
  }
  return fields;
}

export function connectionEditFor(provider: ProviderProfile, changes: ConnectionChanges, previous?: ConnectionEdit | null) {
  const fields = connectionFields(changes);
  if (!fields.size) return null;
  const before = Object.fromEntries(Array.from(fields, field => [
    field, previous && Object.hasOwn(previous.before, field) ? previous.before[field] : readField(provider, field),
  ]));
  return { changes, before };
}

function sameConnection(left: ProviderDraft | ProviderProfile, right: ProviderDraft | ProviderProfile) {
  return hashKey([{ ...left, models: undefined, avatar: undefined }]) === hashKey([{ ...right, models: undefined, avatar: undefined }]);
}

export function buildProviderConnectionRequest(
  draft: ProviderDraft & { apiKeysTouched: boolean; serviceAccountsTouched: boolean },
  headersChanged: boolean,
  editBase?: Record<string, unknown>,
) {
  const { type, enabled } = draft;
  const payload =
    type === "codex" || type === "siwc"
      ? { type, enabled, name: draft.name }
      : type === "devin"
        ? { type: "devin", enabled, name: draft.name, clientVersion: draft.clientVersion }
        : type === "antigravity"
          ? { type: "antigravity", enabled, name: draft.name, clientVersion: draft.clientVersion }
          : type === "google"
            ? {
                type: "google",
                enabled,
                name: draft.name,
                rotationStrategy: draft.rotationStrategy,
                baseUrl: draft.baseUrl,
                vertexAI: draft.vertexAI,
                useInteractionsApi: draft.useInteractionsApi === true,
                streamFunctionCallArguments: draft.streamFunctionCallArguments,
                useServiceAccount: draft.useServiceAccount,
                location: draft.location,
              }
            : type === "claude"
              ? {
                  type: "claude",
                  enabled,
                  name: draft.name,
                  rotationStrategy: draft.rotationStrategy,
                  baseUrl: draft.baseUrl,
                  promptCaching: draft.promptCaching,
                  promptCacheTtl: draft.promptCacheTtl,
                }
              : {
                  type: "openai",
                  enabled,
                  name: draft.name,
                  rotationStrategy: draft.rotationStrategy,
                  baseUrl: draft.baseUrl,
                  chatCompletionsPath: draft.chatCompletionsPath,
                  responsesPath: draft.responsesPath,
                  useResponseApi: draft.useResponseApi,
                  includeHistoryReasoning: draft.includeHistoryReasoning,
                };
  return {
    ...payload,
    id: draft.id,
    webProviderEditBase: editBase ?? {},
    ...(draft.apiKeysTouched ? {
      apiKeys: buildApiKeysPayload(draft.apiKeys),
      ...(draft.apiKeys.length === 0 ? { apiKey: "" } : {}),
    } : {}),
    ...(draft.serviceAccountsTouched ? {
      serviceAccounts: buildServiceAccountsPayload(draft.serviceAccounts),
      ...(draft.serviceAccounts.length === 0 ? { privateKey: "", serviceAccountEmail: "", projectId: "" } : {}),
    } : {}),
    ...(headersChanged ? { ...providerHeadersPayload(draft.providerHeadersJson) } : {}),
  };
}

async function putProviderConnection(
  providerId: string,
  request: ReturnType<typeof buildProviderConnectionRequest>,
) {
  const saved = await api.put<ProviderProfile>(`providers/${providerId}`, request, { retry: 0 });
  return saved;
}

type ModelEdit = {
  model: ProviderModel;
  headers: string;
  bodies: string;
  capabilitiesEdited: boolean;
  changed: boolean;
  saving?: symbol;
  pendingAvatar?: PendingAvatarSelection | null;
};

type ModelEditors = {
  active: string | null;
  rows: ReadonlyMap<string, ModelEdit>;
};

const emptyEditors: ModelEditors = { active: null, rows: new Map() };
const addRow = "new";
const pendingConnections = new Map<string, Promise<{ provider: ProviderProfile; revision: number } | undefined>>();

export default function SettingsProviderDetailPage() {
  const { id } = useParams();
  return <ProviderDetail key={id} id={id} />;
}

function ProviderDetail({ id }: { id?: string }) {
  const { t, i18n } = useTranslation("settings");
  const modelOption = (value: string) => t(`providers.model_options.${value}`, { defaultValue: value });
  const location = useLocation();
  const navigate = useNavigate();
  const settings = useSettingsStore((state) => state.settings);
  const hasSpendLimit = hasCapability(settings, "spendLimit");
  const hasModelsDev = hasCapability(settings, "modelsDev");
  const modelsDevEnabled = hasLoadedCapability(settings, "modelsDev");
  const storeProvider = settings?.providers.find((item) => item.id === id);
  const locationProvider = (location.state as { provider?: ProviderProfile } | null)?.provider;
  const provider = storeProvider ?? (locationProvider?.id === id ? locationProvider : undefined);
  const [savedConfig, setDraft] = React.useState<ProviderDraft | null>(null);
  const [connectionEdit, setConnectionEdit] = useSettingsDraft<ConnectionEdit | null>(`provider:${id}:connection`, null);
  const [saving, setSaving] = useSettingsDraft(`provider:${id}:saving`, false);
  const [deleting, setDeleting] = React.useState(false);
  const [deleteOpen, setDeleteOpen] = React.useState(false);
  const [editors, setEditors] = useSettingsDraft(`provider:${id}:models`, emptyEditors);
  const opener = React.useRef<{ button: HTMLButtonElement; top: number } | null>(null);
  React.useLayoutEffect(() => {
    if (editors.active || !opener.current) return;
    const { button, top } = opener.current;
    opener.current = null;
    if (button.isConnected) {
      button.focus({ preventScroll: true });
      window.scrollBy(0, button.getBoundingClientRect().top - top);
    }
  }, [editors.active]);
  const queryClient = useQueryClient();
  const updateModelsDev = useMutation({
    mutationFn: () => api.post<ModelsDevStatus>(modelsDevPath, {}, { timeout: 90_000, retry: 0 }),
    onMutate: () => queryClient.cancelQueries({ queryKey: modelsDevKey }),
    onSuccess: (status) => {
      queryClient.setQueryData(modelsDevKey, status);
    },
    onError: () => toast.error(t("providers.models_dev.update_failed")),
  });
  const modelsDev = useQuery({
    queryKey: modelsDevKey,
    queryFn: ({ signal }) => api.get<ModelsDevStatus>(modelsDevPath, { signal, retry: 0 }),
    enabled: modelsDevEnabled && !!provider && provider.type !== "antigravity_cli" && !updateModelsDev.isPending,
    retry: false,
    staleTime: 5_000,
    refetchOnWindowFocus: "always",
    refetchInterval: (query) => (query.state.data?.refreshing ? 3_000 : editors.active ? 15_000 : 60_000),
    refetchIntervalInBackground: false,
  });
  const updatedAt = modelsDev.data?.updatedAt ?? 0;
  const refreshing = updateModelsDev.isPending || (modelsDev.data?.refreshing && !modelsDev.isError);
  const [modelDeleteId, setModelDeleteId] = React.useState<string | null>(null);
  const [modelDeleting, setModelDeleting] = React.useState(false);
  const [revision, setRevision] = useSettingsDraft(`provider:${id}:credentials`, 0);
  const loadedIdRef = React.useRef<string | null>(null);

  React.useEffect(() => {
    if (!provider || provider.type === "antigravity_cli") {
      return;
    }
    if (loadedIdRef.current !== provider.id) {
      loadedIdRef.current = provider.id;
      setDraft(connectionDraft(provider));
      return;
    }
    const latest = connectionDraft(provider);
    setDraft(current => {
      if (current && !sameConnection(current, latest)) return latest;
      return current ? { ...current, models: provider.models } : current;
    });
  }, [provider]);

  if (provider?.type === "antigravity_cli") return <CliProviderPage provider={provider} />;
  if (!id || !provider) return <SettingsPending />;
  if (!savedConfig) return <p data-settings-pending="" role="status" className="text-sm text-muted-foreground">{t("common.loading")}</p>;

  const changes = connectionEdit?.changes ?? {};
  const draft = {
    ...savedConfig,
    ...changes,
    apiKeysTouched: changes.apiKeys !== undefined,
    serviceAccountsTouched: changes.serviceAccounts !== undefined,
  };
  const changedElsewhere = new Set(Object.entries(connectionEdit?.before ?? {}).flatMap(([field, before]) => {
    const current = readField(provider, field);
    const matchesDraft = Object.hasOwn(changes, field) && current === changes[field as ConnectionField];
    return matchesDraft || hashKey([before]) === hashKey([current]) ? [] : [field];
  }));
  const conflicts = (Object.keys(changes) as ConnectionField[]).filter(key =>
    Array.from(connectionFields({ [key]: changes[key] })).some(field => changedElsewhere.has(field)),
  );
  const type = draft.type;
  const dirty = connectionEdit !== null;
  const headerSummary = parseProviderHeaders(draft.providerHeadersJson);
  const enabled = draft.enabled;
  const matchesTarget = (value: ProviderDraft) =>
    value.type === draft.type && value.baseUrl === draft.baseUrl && value.providerHeadersJson === draft.providerHeadersJson &&
    value.vertexAI === draft.vertexAI && value.useServiceAccount === draft.useServiceAccount && value.location === draft.location;
  const credentialConflict = conflicts.includes("apiKeys") || conflicts.includes("serviceAccounts");
  const expectedTarget = !credentialConflict && matchesTarget(savedConfig) && matchesTarget(connectionDraft(provider))
    ? {
        type: provider.type,
        baseUrl: provider.baseUrl,
        customHeaders: provider.customHeaders,
        ...(provider.type === "google" ? {
          vertexAI: provider.vertexAI, useServiceAccount: provider.useServiceAccount, location: provider.location,
        } : {}),
      }
    : null;
  const builtinLocked = isBuiltInProvider(provider.id);
  const modelsDevPanel = hasModelsDev ? (
    <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-muted/50 px-3 py-2">
      <div className="space-y-1 text-xs text-muted-foreground" role="status">
        <p className="font-medium text-foreground">{t("providers.models_dev.title")}</p>
        {modelsDev.data ? (
          <p>
            {updatedAt
              ? t("providers.models_dev.updated", {
                  time: new Date(updatedAt).toLocaleString(i18n.language),
                  total: modelsDev.data.count.toLocaleString(i18n.language),
                })
              : t("providers.models_dev.builtin", { total: modelsDev.data.count.toLocaleString(i18n.language) })}
          </p>
        ) : null}
        {!refreshing && (modelsDev.isError || modelsDev.data?.failed) ? (
          <p className="text-destructive">
            {t(modelsDev.isError ? "providers.models_dev.status_failed" : "providers.models_dev.update_failed")}
          </p>
        ) : null}
      </div>
      <Button
        type="button"
        size="sm"
        variant="outline"
        disabled={refreshing}
        onClick={() => updateModelsDev.mutate()}
      >
        <RefreshCw className={refreshing ? "size-4 animate-spin" : "size-4"} />
        {t(refreshing ? "providers.models_dev.updating" : "providers.models_dev.check")}
      </Button>
    </div>
  ) : null;

  const updateDraft = (patch: ConnectionChanges) => {
    setConnectionEdit(current => {
      const next = { ...current?.changes, ...patch };
      for (const key of Object.keys(patch) as ConnectionField[]) {
        if (hashKey([next[key]]) === hashKey([savedConfig[key]])) delete next[key];
      }
      return connectionEditFor(provider, next, current);
    });
  };

  const session = panelSession();
  const acceptConnection = (saved: ProviderProfile) => {
    const current = useSettingsStore.getState().settings?.providers.find(item => item.id === saved.id);
    // A newer snapshot can arrive between the server commit and its acknowledgement.
    if (current && !sameConnection(current, provider)) return current;
    const next = connectionDraft(saved);
    setDraft(current => current && { ...next, models: current.models });
    useSettingsStore.setState(({ settings }) => settings ? {
      settings: { ...settings, providers: settings.providers.map(item =>
        item.id === saved.id ? { ...saved, models: item.models } : item,
      ) },
    } : {});
    return saved;
  };

  const saveConnection = async () => {
    if (conflicts.length) {
      toast.error(t("providers.connection_conflict"));
      return;
    }
    const headers = parseProviderHeaders(draft.providerHeadersJson);
    const headersChanged = changes.providerHeadersJson !== undefined;
    if (headersChanged && !headers.ok) {
      toast.error(t(`providers.headers.errors.${headers.error}`));
      return;
    }
    setSaving(true);
    try {
      const request = buildProviderConnectionRequest(draft, headersChanged, connectionEdit?.before);
      const saved = await putProviderConnection(provider.id, request);
      if (session !== panelSession() || loadedIdRef.current !== saved.id) return;
      const active = acceptConnection(saved);
      setConnectionEdit(current => {
        if (!current || current === connectionEdit) return null;
        const remaining = { ...current.changes };
        for (const key of Object.keys(changes) as ConnectionField[]) {
          if (remaining[key] === changes[key]) delete remaining[key];
        }
        return connectionEditFor(saved, remaining);
      });
      // Replacing a secret can leave the same masked projection.
      const nextRevision = draft.apiKeysTouched || draft.serviceAccountsTouched || headersChanged ? revision + 1 : revision;
      setRevision(nextRevision);
      toast.success(t("common.saved"));
      return { provider: active, revision: nextRevision };
    } catch (error) {
      if (session !== panelSession()) return;
      if (error instanceof ApiError && error.errorCode === "PROVIDER_CHANGED" && error.details?.provider) {
        acceptConnection(error.details.provider as ProviderProfile);
        toast.error(t("providers.connection_conflict"));
      } else {
        reportSettingsError(error, t("common.save_failed"));
      }
    } finally {
      setSaving(false);
    }
  };

  const saveConfig = () => {
    const key = hashKey([session, id]);
    const pending = pendingConnections.get(key);
    if (pending) return pending;
    const request = saveConnection().finally(() => pendingConnections.delete(key));
    pendingConnections.set(key, request);
    return request;
  };

  const updateModels = (update: (models: ProviderModel[]) => ProviderModel[]) => {
    if (session !== panelSession()) return;
    setDraft(current => current && { ...current, models: update(current.models) });
    useSettingsStore.setState(({ settings }) => settings ? {
      settings: { ...settings, providers: settings.providers.map(item =>
        item.id === provider.id ? { ...item, models: update(item.models) } : item,
      ) },
    } : {});
  };

  const addModel = (saved: ProviderModel) => {
    updateModels(models => models.some(model => model.id === saved.id) ? models : [...models, saved]);
  };

  const openModelEditor = (button: HTMLButtonElement, model?: ProviderModel) => {
    const row = model?.id ?? addRow;
    opener.current = { button, top: button.getBoundingClientRect().top };
    const rows = new Map(editors.rows);
    if (editors.active && !rows.get(editors.active)?.changed) rows.delete(editors.active);
    if (editors.active === row) {
      setEditors({ active: null, rows });
      return;
    }
    if (!rows.has(row)) {
      rows.set(row, {
        model: model ?? newProviderModel(),
        headers: JSON.stringify(model?.customHeaders ?? [], null, 2),
        bodies: JSON.stringify(model?.customBodies ?? [], null, 2),
        capabilitiesEdited: false,
        changed: false,
      });
    }
    setEditors({ active: row, rows });
  };

  const closeModelEditor = (row: string) => {
    setEditors(current => {
      const prev = current.rows.get(row);
      if (prev?.pendingAvatar?.kind === "image") {
        URL.revokeObjectURL(prev.pendingAvatar.previewUrl);
      }
      const rows = new Map(current.rows);
      rows.delete(row);
      return { active: current.active === row ? null : current.active, rows };
    });
  };

  const modelEditor = (row: string, model?: ProviderModel) => {
    const edit = editors.rows.get(row);
    if (!edit) return null;
    return (
      <ProviderModelEditor
        codex={type === "codex"}
        providerId={provider.id}
        providerAvatar={provider.avatar}
        providerScope={{ type: draft.type, useResponseApi: draft.useResponseApi }}
        row={row}
        model={model ?? edit.model}
        edit={edit}
        active={editors.active === row}
        setEditors={setEditors}
        onCancel={() => closeModelEditor(row)}
        modelsDevPanel={modelsDevPanel}
        updatedAt={updatedAt}
        onSave={async (customHeaders, customBodies) => {
          const submitted = { ...edit, saving: Symbol(), changed: true };
          setEditors(current => ({ ...current, rows: new Map(current.rows).set(row, submitted) }));
          try {
            const { avatar: _omitAvatar, ...modelFields } = edit.model;
            const payload = {
              ...(type === "codex" && row === addRow ? { codexManualContext: false } : {}),
              ...modelFields, customHeaders, customBodies,
            };
            const path = `providers/${provider.id}/models`;
            let saved = row === addRow
              ? await api.post<ProviderModel>(path, payload)
              : await api.put<ProviderModel>(`${path}/${row}`, payload);
            if (row === addRow && edit.pendingAvatar) {
              try {
                saved = await submitPendingModelAvatar(provider.id, saved.id, edit.pendingAvatar);
              } catch (avatarError) {
                reportSettingsError(avatarError, t("providers.avatar.save_failed"));
              } finally {
                if (edit.pendingAvatar.kind === "image") {
                  URL.revokeObjectURL(edit.pendingAvatar.previewUrl);
                }
              }
            }
            if (session !== panelSession()) return;
            if (row === addRow) addModel(saved);
            else updateModels(models => models.map(item => item.id === row ? saved : item));
            setEditors(current => {
              const latest = current.rows.get(row);
              if (!latest || latest.saving !== submitted.saving) return current;
              const rows = new Map(current.rows);
              rows.delete(row);
              // A POST assigns a new id. Further edits now belong to that saved model.
              if (latest !== submitted) {
                rows.set(saved.id, {
                  ...latest, saving: undefined, pendingAvatar: null, model: { ...latest.model, id: saved.id, avatar: saved.avatar },
                  headers: latest.headers === submitted.headers ? JSON.stringify(saved.customHeaders ?? [], null, 2) : latest.headers,
                  bodies: latest.bodies === submitted.bodies ? JSON.stringify(saved.customBodies ?? [], null, 2) : latest.bodies,
                });
              }
              const active = current.active !== row ? current.active : latest === submitted ? null : saved.id;
              return { rows, active };
            });
            toast.success(t(row === addRow ? "common.created" : "common.saved"));
          } catch (error) {
            setEditors(current => {
              const latest = current.rows.get(row);
              if (!latest || latest.saving !== submitted.saving) return current;
              return { ...current, rows: new Map(current.rows).set(row, { ...latest, saving: undefined }) };
            });
            reportSettingsError(error, t("common.save_failed"));
          }
        }}
      />
    );
  };

  const vertexSaInteractions = vertexSaInteractionsStatus({
    enabled: type === "google" && draft.vertexAI && draft.useServiceAccount && draft.useInteractionsApi,
    defaultLocation: draft.location ?? "us-central1",
    rotationStrategy: draft.rotationStrategy,
    accounts: draft.serviceAccounts,
  });

  return (
    <div className="space-y-3">
      <ProviderConnectionHeader
        draft={draft} dirty={dirty} saving={saving} builtinLocked={builtinLocked}
        onSave={() => void saveConfig()} onDelete={() => setDeleteOpen(true)}
      />
      <AIAvatarEditor
        name={draft.name || provider.name}
        mode="provider"
        avatar={provider.avatar}
        providerId={provider.id}
      />

      {type === "codex" && <CodexAccounts />}
      {type === "siwc" && <p className="text-sm text-muted-foreground">{t("siwcPlan")}</p>}

      <div className="rk-connection min-w-0 space-y-3">
        {conflicts.length > 0 && !saving && (
          <div role="alert" className="flex flex-wrap items-center gap-2 text-sm">
            <p>{t("providers.connection_conflict")} {conflicts.map(key => t(`providers.${connectionLabels[key]}`)).join(" · ")}</p>
            <Button type="button" size="sm" variant="outline"
              onClick={() => setConnectionEdit(connectionEditFor(provider, changes))}>
              {t("providers.keep_changes")}
            </Button>
            <Button type="button" size="sm" variant="ghost" onClick={() => {
              const next = { ...changes };
              for (const key of conflicts) delete next[key];
              setConnectionEdit(connectionEditFor(provider, next));
            }}>
              {t("providers.restore_conflicts")}
            </Button>
          </div>
        )}
        {!expectedTarget && !credentialConflict && (type === "google" || type === "claude" || type === "openai") && (
          <p role="status" className="text-xs text-muted-foreground">
            {t(matchesTarget(savedConfig) ? "providers.credentials.target_changed" : "providers.credentials.target_unsaved")}
          </p>
        )}
        <div className="grid gap-3 md:grid-cols-2">
          <SettingsField label={t("providers.fields.name")}>
            <Input value={draft.name} onChange={(event) => updateDraft({ name: event.target.value })} />
          </SettingsField>
          {type !== "codex" && type !== "siwc" && type !== "devin" && type !== "antigravity" ? (
            <>
              {type !== "google" || !(draft.vertexAI && draft.useServiceAccount) ? (
                <ApiKeysPoolEditor
                  key={provider.id}
                  providerId={provider.id}
                  items={draft.apiKeys}
                  expectedTarget={expectedTarget}
                  rotationStrategy={draft.rotationStrategy}
                  refreshSignal={revision}
                  onChangeItems={(apiKeys) => updateDraft({ apiKeys })}
                  onChangeStrategy={(rotationStrategy) => updateDraft({ rotationStrategy })}
                />
              ) : null}
              <SettingsField label={t("providers.fields.base_url")} className="md:col-span-2">
                <Input value={draft.baseUrl ?? ""} onChange={(event) => updateDraft({ baseUrl: event.target.value })} />
              </SettingsField>
            </>
          ) : null}
          {type === "devin" || type === "antigravity" ? (
            <SettingsField label={t("providers.fields.client_version")}>
              <Input
                value={draft.clientVersion ?? ""}
                placeholder={type === "antigravity" ? t("providers.fields.client_version_auto") : undefined}
                onChange={(event) => updateDraft({ clientVersion: event.target.value })}
              />
            </SettingsField>
          ) : null}
          {type === "openai" ? (
            <>
              <SettingsField label={t("providers.fields.chat_completions_path")}>
                <Input
                  value={draft.chatCompletionsPath ?? "/chat/completions"}
                  disabled={builtinLocked}
                  onChange={(event) => updateDraft({ chatCompletionsPath: event.target.value })}
                />
              </SettingsField>
              {draft.useResponseApi === true ? (
                <SettingsField label={t("providers.fields.responses_path")}>
                  <Input
                    value={draft.responsesPath ?? "/responses"}
                    onChange={(event) => updateDraft({ responsesPath: event.target.value })}
                  />
                </SettingsField>
              ) : null}
            </>
          ) : null}
        </div>

        <div className="grid items-start gap-x-8 gap-y-1 md:grid-cols-2">
          <SettingsSwitchRow
            label={t("providers.fields.enabled")}
            checked={enabled}
            onCheckedChange={(checked) => updateDraft({ enabled: checked })}
          />
          {type === "openai" ? (
            <>
              <SettingsSwitchRow
                label={t("providers.fields.use_response_api")}
                checked={draft.useResponseApi === true}
                onCheckedChange={(checked) => updateDraft({ useResponseApi: checked })}
              />
              <SettingsSwitchRow
                label={t("providers.fields.include_history_reasoning")}
                checked={draft.includeHistoryReasoning !== false}
                onCheckedChange={(checked) => updateDraft({ includeHistoryReasoning: checked })}
              />
            </>
          ) : null}
          {type === "claude" ? (
            <>
              <SettingsSwitchRow
                label={t("providers.fields.prompt_caching")}
                checked={draft.promptCaching === true}
                onCheckedChange={(checked) => updateDraft({ promptCaching: checked })}
              />
              <SettingsSelectField
                label={t("providers.fields.prompt_cache_ttl")}
                value={draft.promptCacheTtl ?? "5m"}
                onValueChange={(value) => updateDraft({ promptCacheTtl: value as ClaudePromptCacheTtl })}
                options={[
                  { value: "5m", label: t("cache_ttl.5m") },
                  { value: "1h", label: t("cache_ttl.1h") },
                ]}
              />
            </>
          ) : null}
          {type === "google" ? (
            <>
              <SettingsSwitchRow
                label={t("providers.fields.vertex_ai")}
                checked={draft.vertexAI === true}
                onCheckedChange={(checked) => updateDraft({ vertexAI: checked })}
              />
              <div>
                <SettingsSwitchRow
                  label={t("providers.fields.use_interactions_api")}
                  checked={draft.useInteractionsApi}
                  disabled={(draft.vertexAI && !draft.useServiceAccount) || saving}
                  onCheckedChange={(checked) => updateDraft({ useInteractionsApi: checked })}
                />
                <p className="px-2 text-xs text-muted-foreground">
                  {!draft.vertexAI
                    ? t("providers.interactions_hint")
                    : !draft.useServiceAccount
                      ? t("providers.interactions_vertex_hint")
                      : draft.useInteractionsApi && vertexSaInteractions.active && vertexSaInteractions.unsupportedEnabledCount > 0
                        ? t("providers.interactions_vertex_sa_skipped_hint", {
                            count: vertexSaInteractions.unsupportedEnabledCount,
                          })
                        : draft.useInteractionsApi && !vertexSaInteractions.active && vertexSaInteractions.supportedEnabledCount > 0
                          ? t("providers.interactions_vertex_sa_mixed_fallback_hint")
                          : t("providers.interactions_vertex_sa_hint")}
                </p>
              </div>
              {draft.vertexAI ? (
                <div>
                  <SettingsSwitchRow
                    label={t("providers.fields.stream_function_call_arguments")}
                    checked={draft.streamFunctionCallArguments}
                    onCheckedChange={(checked) => updateDraft({ streamFunctionCallArguments: checked })}
                  />
                  <p className="px-2 text-xs text-muted-foreground">{t("providers.stream_function_call_arguments_hint")}</p>
                </div>
              ) : null}
              <SettingsSwitchRow
                label={t("providers.fields.use_service_account")}
                checked={draft.useServiceAccount === true}
                onCheckedChange={(checked) => updateDraft({ useServiceAccount: checked })}
              />
            </>
          ) : null}
        </div>

        {type === "google" && draft.vertexAI ? (
          <div className="grid gap-4 md:grid-cols-2">
            <SettingsField
              label={t("providers.fields.location")}
              hint={t("providers.credentials.default_location_hint")}
              className="md:col-span-2"
            >
              <Input
                value={draft.location ?? ""}
                onChange={(event) => updateDraft({ location: event.target.value })}
              />
            </SettingsField>
            {draft.useServiceAccount ? (
              <VertexServiceAccountsEditor
                key={provider.id}
                providerId={provider.id}
                defaultLocation={draft.location ?? "us-central1"}
                items={draft.serviceAccounts}
                expectedTarget={expectedTarget}
                rotationStrategy={draft.rotationStrategy}
                interactionsActive={vertexSaInteractions.active}
                refreshSignal={revision}
                onChangeItems={(serviceAccounts) => updateDraft({ serviceAccounts })}
                onChangeStrategy={(rotationStrategy) => updateDraft({ rotationStrategy })}
              />
            ) : null}
          </div>
        ) : null}

        {type !== "siwc" && <details className="space-y-2 text-sm">
          <summary className="cursor-pointer py-1 font-medium">
            <ChevronRight aria-hidden className="rk-disclosure size-3.5 shrink-0" />
            {t("providers.headers.title")}
            <span className="ml-2 text-xs text-muted-foreground">
              {headerSummary.ok
                ? headerSummary.customHeaders.length > 0 && t("providers.headers.count", { count: headerSummary.customHeaders.length })
                : t(`providers.headers.errors.${headerSummary.error}`)}
            </span>
          </summary>
          <ProviderHeadersEditor
            value={draft.providerHeadersJson}
            onChange={(providerHeadersJson) => updateDraft({ providerHeadersJson })}
            disabled={false}
          />
        </details>}
      </div>
      {hasSpendLimit ? <ProviderSpendLimit key={provider.id} providerId={provider.id} /> : null}

      <ProviderModelCatalog
        provider={provider} models={draft.models} dirty={dirty} revision={revision}
        saveConfig={saveConfig} onImported={addModel}
      >
        {type !== "siwc" && (
          <Button type="button" variant="outline" aria-expanded={editors.active === addRow}
            onClick={event => openModelEditor(event.currentTarget)}>
            <Plus className="size-4" />
            {t("providers.add_model")}
            {editors.rows.get(addRow)?.changed && <span className="text-xs">{t("common.unsaved")}</span>}
          </Button>
        )}
      </ProviderModelCatalog>

      {!editors.active && modelsDevPanel}
      {modelEditor(addRow)}
      <div className="rk-group">
        {draft.models.map(model => {
          const name = getModelDisplayName(model.displayName, model.modelId);
          const edit = editors.rows.get(model.id);
          return (
            <div key={model.id}>
              <div className="flex min-h-12 items-center justify-between gap-3 px-3 py-2">
                <button
                  type="button"
                  className="flex min-w-0 flex-1 items-center gap-2.5 text-left"
                  aria-expanded={editors.active === model.id}
                  onClick={event => openModelEditor(event.currentTarget, model)}
                >
                  <AIIcon name={model.modelId} avatar={model.avatar} providerAvatar={provider.avatar} size={28} />
                  <div className="min-w-0 flex-1">
                    <p className="truncate font-medium">{name}</p>
                    <p className="truncate text-xs text-muted-foreground">
                      {model.modelId} · {modelOption(model.type)}
                    </p>
                  </div>
                </button>
                {edit?.changed && <span className="text-xs text-muted-foreground">
                  {t(edit.saving ? "common.saving" : "common.unsaved")}
                </span>}
                <Button type="button" size="icon-sm" variant="ghost" className="text-destructive"
                  aria-label={t("providers.delete_model", { name: name === model.modelId ? name : `${name} · ${model.modelId}` })}
                  onClick={() => setModelDeleteId(model.id)}>
                  <Trash2 className="size-4" />
                </Button>
              </div>
              {modelEditor(model.id, model)}
            </div>
          );
        })}
      </div>

      <ConfirmDeleteDialog
        open={deleteOpen}
        onOpenChange={setDeleteOpen}
        title={t("common.delete")}
        description={t("providers.delete_confirm", { name: getDisplayName(draft.name, t("common.unnamed")) })}
        loading={deleting}
        onConfirm={async () => {
          if (builtinLocked) {
            toast.error(t("providers.cannot_delete_builtin"));
            return;
          }
          setDeleting(true);
          try {
            await api.delete(`providers/${provider.id}`);
            toast.success(t("common.deleted"));
            setDeleteOpen(false);
            setConnectionEdit(null);
            setEditors(emptyEditors);
            void navigate("/settings/providers");
          } catch (error) {
            reportSettingsError(error, t("common.delete_failed"));
          } finally {
            setDeleting(false);
          }
        }}
      />

      <ConfirmDeleteDialog
        open={modelDeleteId !== null}
        onOpenChange={(open) => {
          if (!open) setModelDeleteId(null);
        }}
        title={t("common.delete")}
        description={t("providers.delete_model_confirm", {
          name: getModelDisplayName(
            draft.models.find((item) => item.id === modelDeleteId)?.displayName,
            draft.models.find((item) => item.id === modelDeleteId)?.modelId,
          ),
        })}
        loading={modelDeleting}
        onConfirm={async () => {
          if (!modelDeleteId) return;
          setModelDeleting(true);
          try {
            await api.delete(`providers/${provider.id}/models/${modelDeleteId}`);
            toast.success(t("common.deleted"));
            setModelDeleteId(null);
            updateModels(models => models.filter(item => item.id !== modelDeleteId));
            closeModelEditor(modelDeleteId);
          } catch (error) {
            reportSettingsError(error, t("common.delete_failed"));
          } finally {
            setModelDeleting(false);
          }
        }}
      />
    </div>
  );
}

function ProviderConnectionHeader({ draft, dirty, saving, builtinLocked, onSave, onDelete }: {
  draft: ProviderDraft;
  dirty: boolean;
  saving: boolean;
  builtinLocked: boolean;
  onSave: () => void;
  onDelete: () => void;
}) {
  const { t } = useTranslation("settings");
  const name = getDisplayName(draft.name, t("common.unnamed"));
  return (
    <div className="rk-provider-header sticky top-12 z-10 py-2">
      <SettingsPageHeader
        title={<span className="line-clamp-2">{name}</span>}
        description={t(`provider_types.${draft.type}`)}
        actions={
          <>
            {dirty && (
              <>
                <Button type="button" onClick={onSave} disabled={saving}>
                  {t(saving ? "common.saving" : "providers.save_config")}
                </Button>
                <span className="text-xs text-muted-foreground">{t("providers.unsaved")}</span>
              </>
            )}
            {builtinLocked ? <Badge variant="secondary">{t("providers.builtin_badge")}</Badge> : (
              <Button type="button" size="icon-sm" variant="ghost"
                aria-label={t("providers.delete_provider", { name })}
                className="text-destructive" disabled={saving} onClick={onDelete}>
                <Trash2 />
              </Button>
            )}
            {!draft.enabled && <Badge variant="outline">{t("common.disabled")}</Badge>}
          </>
        }
      />
    </div>
  );
}

function parseJsonList(text: string) {
  try {
    const parsed: unknown = text.trim() === "" ? [] : JSON.parse(text);
    return Array.isArray(parsed) ? { items: parsed as unknown[] } : { error: "model_json_array" };
  } catch {
    return { error: "model_json_invalid" };
  }
}

function ProviderModelEditor({
  codex, providerId, providerAvatar, providerScope, row, model, edit, active, setEditors, onCancel, modelsDevPanel, updatedAt, onSave,
}: {
  codex: boolean;
  providerId: string;
  providerAvatar?: import("@overlay/types/settings").AIAvatar | null;
  providerScope: EffectiveProviderScope;
  row: string;
  model: ProviderModel;
  edit: ModelEdit;
  active: boolean;
  setEditors: React.Dispatch<React.SetStateAction<ModelEditors>>;
  onCancel: () => void;
  modelsDevPanel: React.ReactNode;
  updatedAt: number;
  onSave: (headers: unknown[], bodies: unknown[]) => Promise<void>;
}) {
  const { t, i18n } = useTranslation("settings");
  const modelOption = (value: string) => t(`providers.model_options.${value}`, { defaultValue: value });
  const firstInput = React.useRef<HTMLInputElement>(null);
  const headerInput = React.useRef<HTMLTextAreaElement>(null);
  const bodyInput = React.useRef<HTMLTextAreaElement>(null);
  const errorId = React.useId();
  const { model: modelDraft, headers: modelHeadersJson, bodies: modelBodiesJson, capabilitiesEdited } = edit;
  const draftIsNew = row === addRow;
  const update = React.useCallback((change: Partial<ModelEdit>) => {
    setEditors(current => {
      const previous = current.rows.get(row);
      if (!previous) return current;
      const next = { ...previous, ...change, changed: true };
      return { ...current, rows: new Map(current.rows).set(row, next) };
    });
  }, [row, setEditors]);
  const setModelDraft = (model: ProviderModel) => update({ model });
  const setModelHeadersJson = (headers: string) => update({ headers });
  const setModelBodiesJson = (bodies: string) => update({ bodies });

  React.useLayoutEffect(() => {
    if (!active) return;
    firstInput.current?.focus({ preventScroll: true });
    firstInput.current?.scrollIntoView({ block: "center" });
  }, [active]);

  const [reference, setReference] = React.useState<{
    modelId: string;
    updatedAt: number;
    capabilities: ModelCapabilities;
  } | null>(null);
  const [modelPricingValid, setModelPricingValid] = React.useState(true);
  const pricingValidity = React.useCallback((valid: boolean) => {
    setModelPricingValid(valid);
    if (!valid) update({ changed: true });
  }, [update]);
  // 新建模型时按型号自动识别能力；用户手动改过模态、能力或上下文长度后就不再覆盖
  const [detectedVersion, setDetectedVersion] = React.useState(0);
  const draftModelId = modelDraft.modelId.trim();
  const capabilities =
    reference?.modelId === draftModelId && reference.updatedAt === updatedAt ? reference.capabilities : null;
  React.useEffect(() => {
    if (!active || !draftModelId) return;
    const controller = new AbortController();
    const timer = window.setTimeout(() => {
      api
        .get<ModelCapabilities>(`providers/model-capabilities?modelId=${encodeURIComponent(draftModelId)}`, {
          signal: controller.signal,
        })
        .then((capabilities) => {
          if (controller.signal.aborted) return;
          setReference({ modelId: draftModelId, updatedAt, capabilities });
        })
        .catch(() => {
          // 识别只是帮忙预填；失败就保持手动填写
        });
    }, 400);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [active, draftModelId, updatedAt]);
  React.useEffect(() => {
    if (!active || !capabilities || !shouldDetectCapabilities(draftIsNew, draftModelId, capabilitiesEdited)) return;
    setEditors(current => {
      const latest = current.rows.get(row);
      if (!latest || latest.saving || latest.capabilitiesEdited || latest.model.modelId.trim() !== draftModelId) return current;
      const model = applyModelCapabilities(latest.model, capabilities);
      return { ...current, rows: new Map(current.rows).set(row, { ...latest, model }) };
    });
    setDetectedVersion((version) => version + 1);
  }, [active, draftIsNew, draftModelId, capabilitiesEdited, capabilities, row, setEditors]);

  const headers = parseJsonList(modelHeadersJson);
  const bodies = parseJsonList(modelBodiesJson);
  const saveModel = () => {
    if (!headers.items || !bodies.items) {
      const input = !headers.items ? headerInput : bodyInput;
      input.current?.focus({ preventScroll: true });
      input.current?.scrollIntoView({ block: "center" });
      return;
    }
    void onSave(headers.items, bodies.items);
  };

  return (
    <div hidden={!active} className="space-y-3 rounded-lg border p-3">
      <AIAvatarEditor
        name={modelDraft.modelId || modelDraft.displayName}
        mode="model"
        avatar={model.avatar}
        providerAvatar={providerAvatar}
        providerId={providerId}
        modelId={draftIsNew ? undefined : row}
        pending={edit.pendingAvatar}
        onPendingChange={(pendingAvatar) => update({ pendingAvatar })}
      />
      <div className="grid gap-4 md:grid-cols-2">
        <SettingsField label={t("providers.fields.model_id")}>
          <Input
            id={`provider-model-${row}-id`}
            value={modelDraft.modelId}
            ref={draftIsNew ? firstInput : undefined}
            disabled={!draftIsNew}
            onChange={(event) => setModelDraft({ ...modelDraft, modelId: event.target.value })}
          />
        </SettingsField>
        <SettingsField label={t("providers.fields.display_name")}>
          <Input
            id={`provider-model-${row}-name`}
            ref={draftIsNew ? undefined : firstInput}
            value={modelDraft.displayName}
            onChange={(event) => setModelDraft({ ...modelDraft, displayName: event.target.value })}
          />
        </SettingsField>
        <SettingsSelectField
          label={t("providers.fields.type")}
          value={modelDraft.type}
          onValueChange={(value) => setModelDraft({ ...modelDraft, type: value as ModelType })}
          options={MODEL_TYPES.map((item) => ({ value: item, label: modelOption(item) }))}
        />
      </div>
      {modelsDevPanel}
      {capabilities?.recognized && (!draftIsNew || capabilitiesEdited) ? (
        <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-muted-foreground">
          <span>
            {t("providers.hints.detected_capabilities", {
              input: capabilities.inputModalities.map(modelOption).join(", "),
              output: capabilities.outputModalities.map(modelOption).join(", "),
              abilities: capabilities.abilities.map(modelOption).join(", ") || "—",
            })}
            {capabilities.contextLength != null
              ? ` · ${t("providers.fields.context_length")} ${capabilities.contextLength.toLocaleString(i18n.language)}`
              : null}
          </span>
          <Button
            type="button"
            size="sm"
            variant="outline"
            onClick={() => {
              update({ capabilitiesEdited: true });
              setModelDraft(applyModelCapabilities(modelDraft, capabilities));
              if (capabilities.contextLength != null) setDetectedVersion((version) => version + 1);
            }}
          >
            {t("providers.actions.fill_capabilities")}
          </Button>
        </div>
      ) : null}
      <div className="grid gap-4 md:grid-cols-2">
        <div role="group" aria-label={t("providers.fields.input_modalities")} className="flex flex-wrap gap-3">
          <p className="basis-full text-sm font-medium">{t("providers.fields.input_modalities")}</p>
          {MODEL_MODALITIES.map((item) => (
            <label key={item} className="flex items-center gap-2 text-sm">
              <Checkbox
                checked={(modelDraft.inputModalities ?? []).includes(item)}
                onCheckedChange={() => {
                  update({ capabilitiesEdited: true });
                  setModelDraft({
                    ...modelDraft,
                    inputModalities: toggleListValue(modelDraft.inputModalities ?? [], item),
                  });
                }}
              />
              {modelOption(item)}
            </label>
          ))}
        </div>
        <div role="group" aria-label={t("providers.fields.output_modalities")} className="flex flex-wrap gap-3">
          <p className="basis-full text-sm font-medium">{t("providers.fields.output_modalities")}</p>
          {MODEL_MODALITIES.map((item) => (
            <label key={item} className="flex items-center gap-2 text-sm">
              <Checkbox
                checked={(modelDraft.outputModalities ?? []).includes(item)}
                onCheckedChange={() => {
                  update({ capabilitiesEdited: true });
                  setModelDraft({
                    ...modelDraft,
                    outputModalities: toggleListValue(modelDraft.outputModalities ?? [], item),
                  });
                }}
              />
              {modelOption(item)}
            </label>
          ))}
        </div>
      </div>
      <div role="group" aria-label={t("providers.fields.abilities")} className="flex flex-wrap gap-3">
        <p className="basis-full text-sm font-medium">{t("providers.fields.abilities")}</p>
        {MODEL_ABILITIES.map((item) => (
          <label key={item} className="flex items-center gap-2 text-sm">
            <Checkbox
              checked={(modelDraft.abilities ?? []).includes(item)}
              onCheckedChange={() => {
                update({ capabilitiesEdited: true });
                setModelDraft({
                  ...modelDraft,
                  abilities: toggleListValue(modelDraft.abilities ?? [], item) as ModelAbility[],
                });
              }}
            />
            {modelOption(item)}
          </label>
        ))}
      </div>
      {modelDraft.type === "CHAT" ? (
        <SettingsField
          className="flex-row flex-wrap items-center gap-x-2 [&>span:last-child]:basis-full"
          label={t("providers.fields.context_length")}
          hint={t("providers.hints.context_length")}
        >
          {codex && (
            <label className="flex items-center gap-2">
              <input type="checkbox" checked={modelDraft.codexManualContext !== true}
                onChange={(event) => setModelDraft({ ...modelDraft, codexManualContext: !event.target.checked })} />
              {t("codex.followWindow")}
            </label>
          )}
          {/* Uncontrolled so the field can be cleared while typing; only valid values reach the draft. */}
          <Input
            key={`${modelDraft.id}:${detectedVersion}`}
            type="number"
            className="w-36"
            min={1}
            max={MAX_MODEL_CONTEXT_LENGTH}
            defaultValue={modelDraft.contextLength ?? DEFAULT_MODEL_CONTEXT_LENGTH}
            onChange={(event) => {
              update({ capabilitiesEdited: true });
              const value = Math.trunc(Number(event.target.value));
              if (Number.isFinite(value) && value >= 1 && value <= MAX_MODEL_CONTEXT_LENGTH) {
                setModelDraft({ ...modelDraft, contextLength: value, ...(codex ? { codexManualContext: true } : {}) });
              }
            }}
          />
        </SettingsField>
      ) : null}
      {modelDraft.type === "CHAT" ? (
        <ModelPricingFields
          key={modelDraft.id}
          modelKey={modelDraft.id}
          pricing={modelDraft.pricing}
          referencePrice={capabilities?.referencePrice}
          onChange={(pricing) => setModelDraft({ ...modelDraft, pricing })}
          onValidityChange={pricingValidity}
        />
      ) : null}
      <div role="group" aria-label={t("providers.fields.builtin_tools")} className="space-y-2">
        <div className="space-y-0.5">
          <p className="text-sm font-medium">{t("providers.fields.builtin_tools")}</p>
          <p className="text-xs text-muted-foreground">{t("providers.builtin_tools.desc")}</p>
        </div>
        <div className="grid gap-2 sm:grid-cols-3">
          {BUILTIN_TOOL_TYPES.map((item: BuiltInToolType) => {
            const scope: BuiltInToolScope = getBuiltInToolScope(item, modelDraft, providerScope);
            const hintKey =
              scope === "ignored"
                ? "providers.builtin_tools.ignored"
                : scope === "google_image"
                  ? "providers.builtin_tools.google_image"
                  : scope === "antigravity"
                    ? "providers.builtin_tools.antigravity"
                    : `providers.builtin_tools.${item}_desc`;
            return (
              <label
                key={item}
                className="flex items-start gap-2 rounded-md border border-border/60 p-2.5 text-sm"
                data-builtin-tool={item}
                data-builtin-scope={scope}
              >
                <Checkbox
                  className="mt-0.5"
                  checked={hasBuiltInTool(modelDraft.tools, item)}
                  onCheckedChange={() =>
                    setModelDraft({
                      ...modelDraft,
                      tools: toggleBuiltInTool(modelDraft.tools, item),
                    })
                  }
                />
                <span className="min-w-0 space-y-0.5">
                  <span className="block font-medium leading-tight">{t(`tools.${item}`)}</span>
                  <span className="block text-xs text-muted-foreground leading-snug">
                    {t(hintKey)}
                  </span>
                </span>
              </label>
            );
          })}
        </div>
      </div>
      <div className="grid gap-4 md:grid-cols-2">
        <div>
          <SettingsField label={t("providers.fields.custom_headers")} hint={t("providers.hints.custom_headers")}>
            <Textarea ref={headerInput} id={`provider-model-${row}-headers`} rows={4} className="font-mono text-xs" value={modelHeadersJson}
              autoComplete="off" spellCheck={false} aria-invalid={!!headers.error}
              aria-describedby={headers.error ? `${errorId}-headers` : undefined}
              onChange={event => setModelHeadersJson(event.target.value)} />
          </SettingsField>
          {headers.error && (
            <div className="flex flex-wrap items-center gap-2">
              <p id={`${errorId}-headers`} role="alert" className="text-xs text-destructive">
                {t(`providers.${headers.error}`, { field: t("providers.fields.custom_headers") })}
              </p>
              <Button size="xs" variant="ghost" onClick={() => setModelHeadersJson(JSON.stringify(model.customHeaders ?? [], null, 2))}>
                {t("providers.restore_headers")}
              </Button>
            </div>
          )}
        </div>
        <div>
          <SettingsField label={t("providers.fields.custom_bodies")} hint={t("providers.hints.custom_bodies")}>
            <Textarea ref={bodyInput} id={`provider-model-${row}-bodies`} rows={4} className="font-mono text-xs" value={modelBodiesJson}
              autoComplete="off" spellCheck={false} aria-invalid={!!bodies.error}
              aria-describedby={bodies.error ? `${errorId}-bodies` : undefined}
              onChange={event => setModelBodiesJson(event.target.value)} />
          </SettingsField>
          {bodies.error && (
            <div className="flex flex-wrap items-center gap-2">
              <p id={`${errorId}-bodies`} role="alert" className="text-xs text-destructive">
                {t(`providers.${bodies.error}`, { field: t("providers.fields.custom_bodies") })}
              </p>
              <Button size="xs" variant="ghost" onClick={() => setModelBodiesJson(JSON.stringify(model.customBodies ?? [], null, 2))}>
                {t("providers.restore_bodies")}
              </Button>
            </div>
          )}
        </div>
      </div>
      <div className="rk-provider-header sticky bottom-0 flex flex-wrap gap-2 py-2">
        <Button type="button" onClick={saveModel} disabled={!!edit.saving || (modelDraft.type === "CHAT" && !modelPricingValid)}>
          {t(edit.saving ? "common.saving" : "providers.save_model")}
        </Button>
        <Button type="button" variant="outline" onClick={onCancel}>{t("common.cancel")}</Button>
      </div>
    </div>
  );
}
