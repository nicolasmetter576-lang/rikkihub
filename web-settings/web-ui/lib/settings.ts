import { createId } from "./id";
import type {
  BuiltInTool,
  LocalToolOption,
  LocalToolType,
  ClaudeProviderProfile,
  GoogleProviderProfile,
  McpHeaderPair,
  McpServerConfig,
  ModelAbility,
  ModelCapabilities,
  ModelModality,
  ModelType,
  OpenAIProviderProfile,
  ProviderModel,
  ProviderProfile,
  ProviderType,
  QuickMessage,
  ReasoningLevel,
  Settings,
} from "@overlay/types/settings";

export type { ProviderType };

export const DEFAULT_ASSISTANT_ID = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e";

export const DEFAULT_ASSISTANTS_IDS = [
  DEFAULT_ASSISTANT_ID,
  "3d47790c-c415-4b90-9388-751128adb0a0",
] as const;

export const BUILTIN_PROVIDER_IDS = [
  "85a25e1e-8035-49fb-a51d-23bc9ecbcac0",
  "1eeea727-9ee5-4cae-93e6-6fb01a4d051e",
  "1bb82342-e351-4b1d-8b14-ff36b5a5db54",
  "7ce7e322-b995-4b0c-9d48-42e08dcfcdda",
  "19cdb024-3cd6-49d5-bcaf-c48dc48431b4",
  "3f9b2c71-6d4e-4a8b-9c15-7e2d0a6b8f43",
  "6ab18148-c138-4394-a46f-1cd8c8ceaa6d",
  "56a94d29-c88b-41c5-8e09-38a7612d6cf8",
  "f099ad5b-ef03-446d-8e78-7e36787f780b",
  "d6c4d8c6-3f62-4ca9-a6f3-7ade6b15ecc3",
  "d5734028-d39b-4d41-9841-fd648d65440e",
  "386e0f29-8228-4512-affe-8fd8add82d88",
  "da020a90-f7b3-4c29-b90e-c511a0630630",
  "f76cae46-069a-4334-ab8e-224e4979e58c",
  "3dfd6f9b-f9d9-417f-80c1-ff8d77184191",
  "3bc40dc1-b11a-46fa-863b-6306971223be",
  "f4f8870e-82d3-495b-9b64-d58e508b3b2c",
  "da93779f-3956-48cc-82ef-67bb482eaaf7",
  "ef5d149b-8e34-404b-818c-6ec242e5c3c5",
  "ff3cde7e-0f65-43d7-8fb2-6475c99f5990",
  "b4deabea-20fb-4101-a74c-65679c7e4754",
  "a2bafe83-eaf8-47bf-a8c7-3dd82d89f637",
] as const;

const BUILTIN_PROVIDER_ID_SET = new Set<string>(BUILTIN_PROVIDER_IDS);
const DEFAULT_ASSISTANT_ID_SET = new Set<string>(DEFAULT_ASSISTANTS_IDS);

export const REASONING_LEVELS: ReasoningLevel[] = [
  "off",
  "auto",
  "low",
  "medium",
  "high",
  "xhigh",
  "max",
];

export const MODEL_TYPES: ModelType[] = ["CHAT", "IMAGE", "EMBEDDING"];
export const MODEL_MODALITIES: ModelModality[] = ["TEXT", "IMAGE"];
export const MODEL_ABILITIES: ModelAbility[] = ["TOOL", "REASONING"];
export const BUILTIN_TOOL_TYPES = ["search", "url_context", "image_generation"] as const;

/** Order mirrors LocalToolOption in LocalToolOption.kt; wire format is { type }. */
export const LOCAL_TOOL_TYPES: LocalToolType[] = [
  "javascript_engine",
  "manage_context",
  "time_info",
  "clipboard",
  "tts",
  "ask_user",
  "screen_time",
  "calendar",
  "chart_display",
  "pseudo_io",
];

export function normalizeLocalTools(tools: unknown): LocalToolOption[] | undefined {
  if (!Array.isArray(tools)) {
    return undefined;
  }
  const seen = new Set<string>();
  const normalized: LocalToolOption[] = [];
  for (const item of tools) {
    if (!item || typeof item !== "object") continue;
    const type = (item as { type?: unknown }).type;
    if (typeof type !== "string" || type.length === 0 || seen.has(type)) continue;
    seen.add(type);
    normalized.push({ type });
  }
  return normalized;
}

export function hasLocalTool(tools: LocalToolOption[] | undefined, type: string): boolean {
  return (tools ?? []).some((tool) => tool.type === type);
}

export function toggleLocalToolOption(
  tools: LocalToolOption[] | undefined,
  type: string,
  enabled: boolean,
): LocalToolOption[] {
  const current = tools ?? [];
  if (!enabled) {
    return current.filter((tool) => tool.type !== type);
  }
  if (hasLocalTool(current, type)) {
    return current;
  }
  return [...current, { type }];
}
export const PROVIDER_TYPES: ProviderType[] = ["openai", "google", "claude"];

export function isDefaultAssistant(id: string): boolean {
  return DEFAULT_ASSISTANT_ID_SET.has(id);
}

export function isBuiltInProvider(id: string): boolean {
  return BUILTIN_PROVIDER_ID_SET.has(id);
}

export function getProviderType(provider: { type?: string } | null | undefined): ProviderType {
  switch (provider?.type) {
    case "google":
    case "claude":
    case "siwc":
    case "codex":
    case "devin":
    case "antigravity_cli":
    case "antigravity":
      return provider.type;
    default:
      return "openai";
  }
}

export function isOpenAIProvider(provider: ProviderProfile): provider is OpenAIProviderProfile {
  return getProviderType(provider) === "openai";
}

export function isGoogleProvider(provider: ProviderProfile): provider is GoogleProviderProfile {
  return getProviderType(provider) === "google";
}

export function isClaudeProvider(provider: ProviderProfile): provider is ClaudeProviderProfile {
  return getProviderType(provider) === "claude";
}

export function parseMcpHeaders(headers: unknown): McpHeaderPair[] {
  if (!Array.isArray(headers)) {
    return [];
  }

  return headers.flatMap((item): McpHeaderPair[] => {
    if (Array.isArray(item) && typeof item[0] === "string") {
      return [{ first: item[0], second: String(item[1] ?? "") }];
    }
    if (item && typeof item === "object") {
      const record = item as { first?: unknown; second?: unknown; valueConfigured?: unknown };
      if (typeof record.first === "string") {
        const valueConfigured = record.valueConfigured === true;
        // Masked projection echo: ""+configured → preserve marker (null second).
        if (valueConfigured && (record.second === "" || record.second == null)) {
          return [{ first: record.first, second: null, valueConfigured: true }];
        }
        return [{ first: record.first, second: String(record.second ?? "") }];
      }
    }
    return [];
  });
}

export function serializeMcpHeaders<T extends McpHeaderPair>(headers: T[]): T[] {
  return headers.filter((header) => header.first.trim().length > 0);
}

export function listChatModels(settings: Settings | null | undefined): Array<{
  provider: ProviderProfile;
  model: ProviderModel;
}> {
  if (!settings) {
    return [];
  }
  return settings.providers
    .filter((provider) => provider.enabled)
    .flatMap((provider) =>
      provider.models
        .filter((model) => model.type === "CHAT")
        .map((model) => ({ provider, model })),
    );
}

export function newQuickMessage(): QuickMessage {
  return {
    id: createId(),
    title: "",
    content: "",
  };
}

export function newMcpServer(type: "sse" | "streamable_http"): McpServerConfig {
  return {
    id: createId(),
    type,
    url: "",
    commonOptions: {
      enable: true,
      name: "",
      headers: [],
      tools: [],
    },
  };
}

export function newProviderModel(): ProviderModel {
  return {
    id: createId(),
    modelId: "",
    displayName: "",
    type: "CHAT",
    inputModalities: ["TEXT"],
    outputModalities: ["TEXT"],
    abilities: [],
    tools: [],
  };
}

/** Same bounds as the app (Model.kt). */
const DETECTED_CONTEXT_MIN = 1;
const DETECTED_CONTEXT_MAX = 100_000_000;

/** Model with the capabilities recognised for its id; an unknown context window leaves the current one. */
export function applyModelCapabilities(model: ProviderModel, capabilities: ModelCapabilities): ProviderModel {
  const window = capabilities.contextLength;
  const knownWindow =
    typeof window === "number" && Number.isInteger(window) && window >= DETECTED_CONTEXT_MIN && window <= DETECTED_CONTEXT_MAX;
  return {
    ...model,
    inputModalities: capabilities.inputModalities,
    outputModalities: capabilities.outputModalities,
    abilities: capabilities.abilities,
    ...(knownWindow && !model.codexManualContext ? { contextLength: window } : {}),
  };
}

/**
 * Whether typing a model id should look up its capabilities: only for a model being created, with an id,
 * and until the user has set modalities, abilities or the window by hand.
 */
export function shouldDetectCapabilities(isNew: boolean, modelId: string, editedByHand: boolean): boolean {
  return isNew && !editedByHand && modelId.trim().length > 0;
}

export function toggleListValue<T>(list: T[], value: T): T[] {
  return list.includes(value) ? list.filter((item) => item !== value) : [...list, value];
}

export function toggleBuiltInTool(tools: BuiltInTool[] | undefined, type: string): BuiltInTool[] {
  const current = tools ?? [];
  const exists = current.some((tool) => tool.type === type);
  if (exists) {
    return current.filter((tool) => tool.type !== type);
  }
  return [...current, { type }];
}

export function hasBuiltInTool(tools: BuiltInTool[] | undefined, type: string): boolean {
  return (tools ?? []).some((tool) => tool.type === type);
}

export type BuiltInToolType = (typeof BUILTIN_TOOL_TYPES)[number];
export type BuiltInToolScope = "supported" | "ignored" | "google_image" | "antigravity" | "neutral";

export interface EffectiveProviderScope {
  type: ProviderType;
  useResponseApi?: boolean;
}

const KNOWN_PROVIDER_TYPES = new Set<string>([
  "openai",
  "google",
  "claude",
  "codex",
  "siwc",
  "devin",
  "antigravity",
  "antigravity_cli",
]);

/**
 * Resolve the effective provider protocol for a model.
 * Returns `null` when `providerOverwrite` is present without recognizable protocol details,
 * so callers show neutral guidance instead of guessing from model names.
 */
export function resolveEffectiveProviderScope(
  model: Pick<ProviderModel, "providerOverwrite"> | null | undefined,
  parentProvider: EffectiveProviderScope | null | undefined,
): EffectiveProviderScope | null {
  const overwrite = model?.providerOverwrite;
  if (overwrite !== undefined && overwrite !== null) {
    if (typeof overwrite !== "object") {
      return null;
    }
    const rawType = (overwrite as { type?: unknown }).type;
    if (typeof rawType !== "string" || !KNOWN_PROVIDER_TYPES.has(rawType)) {
      return null;
    }
    return {
      type: rawType as ProviderType,
      useResponseApi: (overwrite as { useResponseApi?: unknown }).useResponseApi === true,
    };
  }
  if (!parentProvider || !KNOWN_PROVIDER_TYPES.has(parentProvider.type)) {
    return null;
  }
  return parentProvider;
}

export function getBuiltInToolScope(
  tool: BuiltInToolType,
  model: Pick<ProviderModel, "type" | "providerOverwrite">,
  parentProvider: EffectiveProviderScope | null | undefined,
): BuiltInToolScope {
  if (model.type !== "CHAT") {
    return "ignored";
  }
  const effective = resolveEffectiveProviderScope(model, parentProvider);
  if (!effective) {
    return "neutral";
  }
  switch (effective.type) {
    case "google":
      return tool === "image_generation" ? "google_image" : "supported";
    case "openai":
      if (effective.useResponseApi !== true) {
        return "ignored";
      }
      return tool === "url_context" ? "ignored" : "supported";
    case "codex":
      return tool === "url_context" ? "ignored" : "supported";
    case "siwc":
    case "claude":
      return tool === "search" ? "supported" : "ignored";
    case "antigravity":
      return tool === "image_generation" ? "ignored" : "antigravity";
    case "devin":
    case "antigravity_cli":
      return "ignored";
  }
}

export function parseOptionalNumber(value: string): number | null {
  const trimmed = value.trim();
  if (trimmed.length === 0) {
    return null;
  }
  const parsed = Number(trimmed);
  return Number.isFinite(parsed) ? parsed : null;
}
