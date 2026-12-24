import * as React from "react";
import { Eye, EyeOff, LoaderCircle, RefreshCw, Sparkles } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router";

import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { extractErrorMessage } from "~/lib/error";
import { hasEnabledChatModel, isDesktopHost } from "~/lib/runtime-capabilities";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { ProviderModel, ProviderProfile, Settings } from "~/types";

export type OnboardingProviderType = "openai" | "claude" | "google";

export interface ProbedModelOption {
  modelId: string;
  displayName: string;
}

export interface DesktopOnboardingFormState {
  type: OnboardingProviderType;
  name: string;
  baseUrl: string;
  apiKey: string;
  modelId: string;
}

interface ProbeModelsResponse {
  models?: Array<string | { modelId?: string; id?: string; displayName?: string }>;
  error?: string | null;
}

interface OnboardingSetupResponse {
  provider?: ProviderProfile;
  model?: ProviderModel;
  settings?: Settings;
}

const DEFAULT_BASE_URLS: Record<OnboardingProviderType, string> = {
  openai: "https://api.openai.com/v1",
  claude: "https://api.anthropic.com",
  google: "https://generativelanguage.googleapis.com",
};

const DEFAULT_NAMES: Record<OnboardingProviderType, string> = {
  openai: "OpenAI",
  claude: "Claude",
  google: "Google",
};

export function defaultBaseUrlForProviderType(type: OnboardingProviderType): string {
  return DEFAULT_BASE_URLS[type];
}

export function shouldShowDesktopOnboarding(
  settings: Pick<Settings, "runtime" | "providers"> | null | undefined,
): boolean {
  return isDesktopHost(settings) && !hasEnabledChatModel(settings);
}

export function normalizeProbedModels(response: ProbeModelsResponse | null | undefined): ProbedModelOption[] {
  const raw = response?.models;
  if (!Array.isArray(raw)) return [];
  const seen = new Set<string>();
  const out: ProbedModelOption[] = [];
  for (const item of raw) {
    const modelId =
      typeof item === "string"
        ? item.trim()
        : (item?.modelId ?? item?.id ?? "").trim();
    if (!modelId || seen.has(modelId)) continue;
    seen.add(modelId);
    const displayName =
      typeof item === "string"
        ? modelId
        : (item?.displayName?.trim() || modelId);
    out.push({ modelId, displayName });
  }
  return out;
}

export function buildOnboardingSetupPayload(form: DesktopOnboardingFormState) {
  const baseUrl = form.baseUrl.trim();
  const modelId = form.modelId.trim();
  const name = form.name.trim() || DEFAULT_NAMES[form.type];
  return {
    type: form.type,
    name,
    baseUrl,
    apiKey: form.apiKey,
    modelId,
    displayName: modelId,
  };
}

export interface DesktopOnboardingCardProps {
  onComplete?: () => void;
}

export function DesktopOnboardingCard({ onComplete }: DesktopOnboardingCardProps) {
  const { t } = useTranslation("page");
  const settings = useSettingsStore((state) => state.settings);

  const [type, setType] = React.useState<OnboardingProviderType>("openai");
  const [name, setName] = React.useState("");
  const [baseUrl, setBaseUrl] = React.useState(DEFAULT_BASE_URLS.openai);
  const [apiKey, setApiKey] = React.useState("");
  const [showKey, setShowKey] = React.useState(false);
  const [modelId, setModelId] = React.useState("");
  const [probing, setProbing] = React.useState(false);
  const [submitting, setSubmitting] = React.useState(false);
  const [probedModels, setProbedModels] = React.useState<ProbedModelOption[]>([]);
  const [probeEmpty, setProbeEmpty] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  const listId = React.useId();

  if (!shouldShowDesktopOnboarding(settings)) return null;

  const handleTypeChange = (nextType: OnboardingProviderType) => {
    setType(nextType);
    setBaseUrl((current) => {
      const trimmed = current.trim();
      const isDefault = Object.values(DEFAULT_BASE_URLS).includes(trimmed);
      return !trimmed || isDefault ? DEFAULT_BASE_URLS[nextType] : current;
    });
    setProbedModels([]);
    setProbeEmpty(false);
    setError(null);
  };

  const handleProbeModels = async () => {
    const trimmedUrl = baseUrl.trim();
    if (!trimmedUrl) {
      setError(t("conversations.desktop.onboarding.base_url_required"));
      return;
    }
    setProbing(true);
    setProbeEmpty(false);
    setError(null);
    try {
      const response = await api.post<ProbeModelsResponse>(
        "desktop/providers/probe-models",
        {
          type,
          baseUrl: trimmedUrl,
          apiKey,
          customHeaders: [],
        },
        { timeout: 60_000, retry: 0 },
      );
      if (response.error) {
        setProbedModels([]);
        setError(response.error);
        return;
      }
      const models = normalizeProbedModels(response);
      setProbedModels(models);
      setProbeEmpty(models.length === 0);
      if (models.length > 0 && !modelId.trim()) {
        setModelId(models[0].modelId);
      }
    } catch (probeError) {
      setProbedModels([]);
      setError(extractErrorMessage(probeError, t("conversations.desktop.onboarding.probe_failed")));
    } finally {
      setProbing(false);
    }
  };

  const handleSubmit = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (submitting) return;
    if (!baseUrl.trim()) {
      setError(t("conversations.desktop.onboarding.base_url_required"));
      return;
    }
    if (!modelId.trim()) {
      setError(t("conversations.desktop.onboarding.model_id_required"));
      return;
    }
    setSubmitting(true);
    setError(null);
    try {
      const response = await api.post<OnboardingSetupResponse>(
        "desktop/onboarding/setup",
        buildOnboardingSetupPayload({ type, name, baseUrl, apiKey, modelId }),
        { retry: 0 },
      );
      if (response?.settings) {
        useSettingsStore.getState().setSettings(response.settings);
      }
      onComplete?.();
    } catch (submitError) {
      setError(extractErrorMessage(submitError, t("conversations.desktop.onboarding.setup_failed")));
    } finally {
      setSubmitting(false);
    }
  };

  const busy = probing || submitting;
  const providerTypes: OnboardingProviderType[] = ["openai", "claude", "google"];

  return (
    <section
      data-testid="desktop-onboarding-card"
      aria-label={t("conversations.desktop.onboarding.title")}
      className="mx-auto mb-4 w-full max-w-2xl px-4"
    >
      <form
        onSubmit={(event) => void handleSubmit(event)}
        className="space-y-3 rounded-2xl border bg-card/95 p-4 text-left shadow-sm"
      >
        <div className="flex flex-wrap items-start justify-between gap-2">
          <div className="space-y-0.5">
            <h2 className="flex items-center gap-1.5 text-sm font-semibold text-foreground">
              <Sparkles className="size-4 text-primary" aria-hidden />
              {t("conversations.desktop.onboarding.title")}
            </h2>
            <p className="text-xs text-muted-foreground">
              {t("conversations.desktop.onboarding.description")}
            </p>
          </div>
          <div
            role="group"
            aria-label={t("conversations.desktop.onboarding.provider_type")}
            className="inline-flex rounded-lg border bg-muted/40 p-0.5"
          >
            {providerTypes.map((item) => (
              <Button
                key={item}
                type="button"
                size="xs"
                variant={type === item ? "secondary" : "ghost"}
                disabled={busy}
                aria-pressed={type === item}
                onClick={() => handleTypeChange(item)}
                className="h-7 px-2 text-xs"
              >
                {t(`conversations.desktop.onboarding.type_${item}`)}
              </Button>
            ))}
          </div>
        </div>

        <div className="grid gap-3 sm:grid-cols-2">
          <label className="space-y-1 text-xs">
            <span className="font-medium text-foreground">
              {t("conversations.desktop.onboarding.name")}
            </span>
            <Input
              data-testid="desktop-onboarding-name"
              value={name}
              disabled={busy}
              placeholder={t("conversations.desktop.onboarding.name_placeholder")}
              onChange={(event) => setName(event.target.value)}
            />
          </label>
          <label className="space-y-1 text-xs">
            <span className="font-medium text-foreground">
              {t("conversations.desktop.onboarding.api_key")}
            </span>
            <div className="relative">
              <Input
                data-testid="desktop-onboarding-api-key"
                type={showKey ? "text" : "password"}
                value={apiKey}
                disabled={busy}
                autoComplete="off"
                spellCheck={false}
                placeholder={t("conversations.desktop.onboarding.api_key_placeholder")}
                className="pr-9"
                onChange={(event) => setApiKey(event.target.value)}
              />
              <button
                type="button"
                aria-label={t(
                  showKey
                    ? "conversations.desktop.onboarding.hide_key"
                    : "conversations.desktop.onboarding.show_key",
                )}
                className="absolute top-1/2 right-2 -translate-y-1/2 rounded p-1 text-muted-foreground hover:text-foreground"
                onClick={() => setShowKey((prev) => !prev)}
              >
                {showKey ? <EyeOff className="size-3.5" /> : <Eye className="size-3.5" />}
              </button>
            </div>
          </label>

          <label className="space-y-1 text-xs sm:col-span-2">
            <span className="font-medium text-foreground">
              {t("conversations.desktop.onboarding.base_url")}
            </span>
            <Input
              data-testid="desktop-onboarding-base-url"
              value={baseUrl}
              disabled={busy}
              autoComplete="off"
              spellCheck={false}
              placeholder={t("conversations.desktop.onboarding.base_url_placeholder")}
              onChange={(event) => {
                setBaseUrl(event.target.value);
                if (error) setError(null);
              }}
            />
          </label>

          <div className="space-y-1 text-xs sm:col-span-2">
            <span className="block font-medium text-foreground">
              {t("conversations.desktop.onboarding.model_id")}
            </span>
            <div className="flex flex-wrap gap-2">
              <Input
                data-testid="desktop-onboarding-model-id"
                list={probedModels.length > 0 ? listId : undefined}
                value={modelId}
                disabled={busy}
                autoComplete="off"
                spellCheck={false}
                placeholder={t("conversations.desktop.onboarding.model_id_placeholder")}
                className="min-w-44 flex-1"
                onChange={(event) => {
                  setModelId(event.target.value);
                  if (error) setError(null);
                }}
              />
              {probedModels.length > 0 && (
                <datalist id={listId}>
                  {probedModels.map((item) => (
                    <option key={item.modelId} value={item.modelId}>
                      {item.displayName}
                    </option>
                  ))}
                </datalist>
              )}
              <Button
                type="button"
                variant="outline"
                size="sm"
                data-testid="desktop-onboarding-probe"
                disabled={busy || !baseUrl.trim()}
                onClick={() => void handleProbeModels()}
                className="h-9 shrink-0 gap-1.5"
              >
                <RefreshCw className={cn("size-3.5", probing && "animate-spin")} />
                {t(
                  probing
                    ? "conversations.desktop.onboarding.probing"
                    : "conversations.desktop.onboarding.probe_models",
                )}
              </Button>
            </div>
          </div>
        </div>

        {probedModels.length > 0 && (
          <div className="space-y-1.5">
            <p className="text-xs text-muted-foreground">
              {t("conversations.desktop.onboarding.probed_count", { count: probedModels.length })}
            </p>
            <div className="flex max-h-28 flex-wrap gap-1.5 overflow-y-auto">
              {probedModels.slice(0, 50).map((item) => {
                const selected = modelId.trim() === item.modelId;
                return (
                  <button
                    key={item.modelId}
                    type="button"
                    disabled={busy}
                    aria-pressed={selected}
                    onClick={() => setModelId(item.modelId)}
                    className={cn(
                      "rounded-full border px-2.5 py-0.5 text-xs transition",
                      selected
                        ? "border-primary bg-primary/10 font-medium text-primary"
                        : "bg-muted/50 text-foreground hover:bg-muted",
                    )}
                  >
                    {item.displayName}
                  </button>
                );
              })}
            </div>
          </div>
        )}

        {probeEmpty && (
          <p role="status" className="text-xs text-muted-foreground">
            {t("conversations.desktop.onboarding.probe_empty")}
          </p>
        )}

        {error && (
          <p
            role="alert"
            data-testid="desktop-onboarding-error"
            className="rounded-md border border-destructive/30 bg-destructive/10 px-2.5 py-1.5 text-xs text-destructive"
          >
            {error}
          </p>
        )}

        <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
          <Link
            to="/settings/providers"
            className="text-xs text-muted-foreground underline-offset-2 hover:text-foreground hover:underline"
          >
            {t("conversations.desktop.onboarding.advanced_settings")}
          </Link>
          <Button
            type="submit"
            size="sm"
            data-testid="desktop-onboarding-submit"
            disabled={busy || !baseUrl.trim() || !modelId.trim()}
            className="gap-1.5"
          >
            {submitting && <LoaderCircle className="size-3.5 animate-spin" />}
            {t(
              submitting
                ? "conversations.desktop.onboarding.submitting"
                : "conversations.desktop.onboarding.submit",
            )}
          </Button>
        </div>
      </form>
    </section>
  );
}
