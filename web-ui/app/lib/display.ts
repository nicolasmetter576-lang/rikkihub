import i18n from "i18next";
import { isDefaultAssistant } from "@overlay/lib/settings";
import type { AssistantProfile } from "~/types";

export function getDisplayName(value: string | null | undefined, fallback: string): string {
  const normalized = value?.trim() ?? "";
  return normalized.length > 0 ? normalized : fallback;
}

export function getAssistantDisplayName(assistant: Pick<AssistantProfile, "id" | "name"> | null): string {
  return assistant?.name?.trim() || i18n.t(assistant && isDefaultAssistant(assistant.id)
    ? "common:default_assistant" : "common:unnamed_assistant");
}

export function getModelDisplayName(
  displayName: string | null | undefined,
  modelId: string | null | undefined,
): string {
  const normalizedDisplayName = displayName?.trim() ?? "";
  if (normalizedDisplayName.length > 0) {
    return normalizedDisplayName;
  }

  return modelId?.trim() || i18n.t("common:unnamed_model");
}
