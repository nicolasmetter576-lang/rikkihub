import * as React from "react";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import type { ProviderModel, ProviderProfile } from "~/types";

export interface UseCurrentModelResult {
  currentModelId: string | null;
  currentModel: ProviderModel | null;
  currentProvider: ProviderProfile | null;
  effectiveProvider: ProviderProfile | null;
}

export function resolveEffectiveProvider(
  model: ProviderModel | null | undefined,
  provider: ProviderProfile | null | undefined,
): ProviderProfile | null {
  const overwrite = model?.providerOverwrite;
  if (overwrite !== undefined && overwrite !== null) {
    if (
      typeof overwrite === "object" &&
      "type" in overwrite &&
      typeof overwrite.type === "string" &&
      overwrite.type.trim().length > 0
    ) {
      return overwrite as ProviderProfile;
    }
    return null;
  }
  return provider ?? null;
}

export function useCurrentModel(): UseCurrentModelResult {
  const { settings, currentAssistant } = useCurrentAssistant();

  const currentModelId = currentAssistant?.chatModelId ?? settings?.chatModelId ?? null;

  const { currentModel, currentProvider, effectiveProvider } = React.useMemo(() => {
    if (!settings || !currentModelId) {
      return {
        currentModel: null,
        currentProvider: null,
        effectiveProvider: null,
      };
    }

    for (const provider of settings.providers) {
      const model = provider.models.find((item) => item.id === currentModelId);
      if (model) {
        return {
          currentModel: model,
          currentProvider: provider,
          effectiveProvider: resolveEffectiveProvider(model, provider),
        };
      }
    }

    return {
      currentModel: null,
      currentProvider: null,
      effectiveProvider: null,
    };
  }, [currentModelId, settings]);

  return {
    currentModelId,
    currentModel,
    currentProvider,
    effectiveProvider,
  };
}
