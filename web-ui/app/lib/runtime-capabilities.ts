import { PROVIDER_TYPES } from "@overlay/lib/settings";
import type { DesktopRuntimeInfo, ProviderType, Settings } from "~/types/settings";

export type { DesktopRuntimeInfo };

type SettingsRuntimeLike = Pick<Settings, "runtime"> | null | undefined;
type SettingsProvidersLike = Pick<Settings, "providers"> | null | undefined;

export const DESKTOP_SUPPORTED_PROVIDER_TYPES: readonly ProviderType[] = [
  "openai",
  "claude",
  "google",
];

export function isDesktopHost(settings: SettingsRuntimeLike): boolean {
  return settings?.runtime?.host === "desktop";
}

/**
 * Capability gate driven by `settings.runtime.capabilities`.
 * When `settings` or `settings.runtime` is absent (Android / legacy servers),
 * always returns `true` for 100% backward compatibility.
 */
export function hasCapability(settings: SettingsRuntimeLike, capability: string): boolean {
  const runtime = settings?.runtime;
  if (!runtime) return true;
  return Array.isArray(runtime.capabilities) && runtime.capabilities.includes(capability);
}

/**
 * Network-query gate for optional capabilities: stays `false` while `settings` is still `null`
 * so desktop mode never fires speculative 404 requests before `/api/settings/snapshot` arrives.
 */
export function hasLoadedCapability(settings: SettingsRuntimeLike, capability: string): boolean {
  return settings != null && hasCapability(settings, capability);
}

/**
 * Distill routes exist only on Android hosts that explicitly project `distillAvailable: true`.
 * Missing/false on legacy Android hosts and standalone desktop hides entries and prevents requests.
 */
export function isDistillAvailable(
  settings: Pick<Settings, "distillAvailable"> | null | undefined,
): boolean {
  return settings?.distillAvailable === true;
}

export function usesServerDraftStorage(settings: SettingsRuntimeLike): boolean {
  return settings?.runtime?.draftStorage === "server";
}

export function hasEnabledChatModel(settings: SettingsProvidersLike): boolean {
  if (!settings || !Array.isArray(settings.providers)) return false;
  return settings.providers.some(
    (provider) =>
      provider.enabled &&
      Array.isArray(provider.models) &&
      provider.models.some((model) => model.type === "CHAT"),
  );
}

export function supportedProviderTypes(settings: SettingsRuntimeLike): readonly ProviderType[] {
  return isDesktopHost(settings) ? DESKTOP_SUPPORTED_PROVIDER_TYPES : PROVIDER_TYPES;
}
