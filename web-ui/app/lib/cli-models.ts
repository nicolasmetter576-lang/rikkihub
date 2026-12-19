import * as React from "react";
import type { CliProvider, ModelChoice, ProviderModel, ProviderProfile, Settings } from "@overlay/types/settings";
import { getModelDisplayName } from "./display";

export const cliPath = "providers/antigravity-cli";

const emptyTitleFailures: readonly string[] = [];
let currentTitleFailures: readonly string[] = emptyTitleFailures;
const titleFailureListeners = new Set<() => void>();
export function setCliTitleFailures(ids: readonly string[] | undefined) {
  const next = ids?.length ? [...ids] : emptyTitleFailures;
  if (next.length === currentTitleFailures.length && next.every((id, i) => id === currentTitleFailures[i])) return;
  currentTitleFailures = next;
  titleFailureListeners.forEach(fn => fn());
}
export function useCliTitleFailures() {
  return React.useSyncExternalStore(fn => { titleFailureListeners.add(fn); return () => titleFailureListeners.delete(fn); },
    () => currentTitleFailures, () => emptyTitleFailures);
}

export interface CliStatus extends Pick<CliProvider, "hostId" | "needsBinding" | "catalog" | "refreshError" | "models" | "sourceRevision"> {
  hosts: { id: string; name: string; isShared: boolean; ready: boolean; installed: boolean; hasLogin: boolean }[];
  hasGeminiApiKeyOverride: boolean;
  refreshing: boolean;
  queue: { id: string; owner: string | null; stage: "WAITING" | "STARTING" | "RUNNING"; background: boolean }[];
  titleFailures?: string[];
}

export function cliProvider(settings: Settings | null | undefined) {
  return settings?.providers.find(p => p.type === "antigravity_cli");
}

export function isCliModel(settings: Settings | null | undefined, id: string | null | undefined) {
  return !!id && !!cliProvider(settings)?.models.some(m => m.id === id);
}

export function chatChoice(settings: Settings | null, assistant = settings?.assistants.find(a => a.id === settings.assistantId)): ModelChoice {
  const source = assistant?.chatModelId ? assistant : settings;
  return { modelId: source?.chatModelId, cliEffort: source?.chatCliEffort };
}

export function cliNeedsCatalog(provider: CliProvider) {
  return !provider.refreshError && (!provider.models.length || provider.needsBinding || !provider.hostId);
}

export function modelSections(
  providers: ProviderProfile[], accept: (m: ProviderModel, provider: ProviderProfile) => boolean, query: string,
) {
  return providers.flatMap(provider => {
    const models = provider.models.filter(m => m.type === "CHAT" && accept(m, provider));
    const emptyCli = provider.type === "antigravity_cli" && !provider.models.length &&
      (!query.trim() || provider.name.toLowerCase().includes(query.trim().toLowerCase()));
    return models.length || emptyCli ? [{ provider, models }] : [];
  });
}

export type Capability = "vision" | "tools";
export function cliIssue(provider: CliProvider, model: ProviderModel, effort?: string | null, need?: Capability) {
  const info = provider.catalog[model.modelId];
  if (provider.refreshError) return provider.refreshError;
  if (!provider.hostId || provider.needsBinding) return "bind";
  if (!info) return "recheck";
  if (info.unavailableReason) return info.unavailableReason;
  if (need === "vision" && info.vision === "UNSUPPORTED") return "textOnly";
  if (need === "tools" && !info.toolHandoff) return "noHooks";
  if (effort && !info.efforts.some(e => e.id === effort)) return "effortMissing";
  return null;
}

export function choiceDetails(settings: Settings | null, choice: ModelChoice, translate: (key: string) => string, need?: Capability) {
  const provider = settings?.providers.find(p => p.models.some(m => m.id === choice.modelId));
  const model = provider?.models.find(m => m.id === choice.modelId);
  const cli = provider?.type === "antigravity_cli" ? provider : undefined;
  const issue = cli && model ? cliIssue(cli, model, choice.cliEffort, need) : null;
  const info = model && cli?.catalog[model.modelId];
  const suffix = issue ? translate(issue) : info?.efforts.find(e => e.id === choice.cliEffort)?.label;
  const name = model ? getModelDisplayName(model.displayName, model.modelId) : choice.modelId ? translate("missing") : "";
  return { model, provider, cli, info, issue, suffix, label: suffix ? name + " · " + suffix : name };
}
