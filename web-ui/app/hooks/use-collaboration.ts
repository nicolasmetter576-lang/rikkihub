import { useQuery } from "@tanstack/react-query";
import { hasLoadedCapability } from "~/lib/runtime-capabilities";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";

export type CollaborationScope = "assistants" | "conversations";
export type CollaborationMode = "SOLO" | "FUSION" | "TRINE";

export interface CollaborationConfig {
  mode: CollaborationMode;
  fusionSpecialistId: string | null;
  stewardModelId: string | null;
  stewardCliEffort?: string | null;
  mainAware: boolean;
  autoFollow: boolean;
  autoWake: boolean;
  activeWake: boolean;
  peerMessaging: boolean;
  allowRedispatch: boolean;
  companionSubagents: boolean;
  autoContinue: boolean;
  enabledSpecialistIds: string[] | null;
  instructions: string;
  overrideFields?: string[] | null;
}

export interface CollaborationState {
  config: CollaborationConfig | null;
  effective: CollaborationConfig;
  inherited: CollaborationConfig;
  boardId: string | null;
  assistantId: string;
  generation: number;
  problems: Record<string, string>;
  defaultFusionId: string;
  legacyBoard?: boolean;
  boardLocked?: boolean;
  previewKey?: string | null;
}

interface SpecialistPreview {
  key: string;
  available: string[];
  roleTools?: Record<string, string[]>;
  count: number;
  unavailable: Record<string, string>;
  problems: Record<string, string>;
  tools: string[];
  model: string | null;
  defaultModel?: string | null;
}

export function useSpecialistPreview(
  id: string,
  key: string | undefined,
  versions: Record<string, number>,
  settingsKey: string,
  includeUnselected = false,
) {
  const collaborationEnabled = useSettingsStore((state) =>
    hasLoadedCapability(state.settings, "collaboration"),
  );
  return useQuery({
    queryKey: ["specialist-preview", id, key, versions, settingsKey, includeUnselected],
    queryFn: async ({ signal }) => {
      const result = await api.post<SpecialistPreview>(`conversations/${id}/companion/preview`,
        { key, versions, includeUnselected }, { signal, retry: 0 });
      if (result.key !== key) throw new ApiError("Collaboration settings changed", 409);
      return result;
    },
    enabled: collaborationEnabled && !!key,
    retry: false,
    gcTime: 0,
    staleTime: Infinity,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });
}

export function useCollaboration(scope: CollaborationScope, id: string | undefined) {
  const collaborationEnabled = useSettingsStore((state) =>
    hasLoadedCapability(state.settings, "collaboration"),
  );
  return useQuery({
    queryKey: ["collaboration", scope, id],
    queryFn: () => api.get<CollaborationState>(`${scope}/${id}/collaboration`),
    enabled: collaborationEnabled && !!id,
    refetchInterval: 15_000,
  });
}

interface GenericSubagentDefaults {
  cliEffort?: string | null;
  modelId: string | null;
  allowContext: boolean;
  requireApproval: boolean;
  webSearch: boolean;
  webRead: boolean;
  externalRead: boolean;
  memoryRead: boolean;
  memoryWrite: boolean;
}

export interface SubagentState {
  sources?: {
    id: string;
    name: string;
    available: boolean;
    tools: string[];
    recipients: { id: string; key: string; name: string; selected: boolean; override?: boolean | null }[];
  }[];
  defaults?: GenericSubagentDefaults;
  specialistsEnabled?: boolean;
  revision: string;
  enabled: boolean;
  overrideEnabled: boolean | null;
  generic: boolean;
  overrideGeneric: boolean | null;
  legacyWorkspace: boolean;
}

export type SubagentEdit =
  | { action: "source"; source: string; recipient: string; value: boolean | null }
  | { action: "defaults"; defaults: GenericSubagentDefaults }
  | { action: "enabled" | "generic"; value: boolean | null };

export interface WebSubagents {
  state: SubagentState;
  generating: boolean;
}

export function useSubagents(scope: CollaborationScope, id: string) {
  const collaborationEnabled = useSettingsStore((state) =>
    hasLoadedCapability(state.settings, "collaboration"),
  );
  return useQuery({
    queryKey: ["collaboration", scope, id, "subagents"],
    queryFn: ({ signal }) => api.get<WebSubagents>(`${scope}/${id}/collaboration/subagents`, { signal, retry: 0 }),
    enabled: collaborationEnabled && !!id,
    refetchInterval: (query) => query.state.data?.generating ? 2000 : 15_000,
    gcTime: 0,
    retry: false,
  });
}
