export type SubagentPresetModelSelection = "workspace_default" | "parent" | "fixed";
export const specialistCategories = ["WRITING", "ROLEPLAY_BOARD", "ENGINEERING_RESEARCH", "CUSTOM"] as const;
export type SpecialistCategory = (typeof specialistCategories)[number];
export const workspaceLevels = ["WORKSPACE_READ", "WORKSPACE_WRITE", "WORKSPACE_SHELL"] as const;
export const otherCapabilities = ["MEMORY_READ", "MEMORY_WRITE", "BOARD", "WEB_AND_EXTERNAL"] as const;
export type SpecialistCapability = (typeof workspaceLevels)[number] | (typeof otherCapabilities)[number];
export type SubagentPresetReasoningLevel = "off" | "auto" | "low" | "medium" | "high" | "xhigh" | "max";
export interface SubagentPresetGenerationConfig {
  temperature: number | null;
  topP: number | null;
  maxTokens: number | null;
  reasoningLevel: SubagentPresetReasoningLevel;
}
export interface SpecialistPromptSection {
  title: string;
  content: string;
  enabled: boolean;
}

export interface WorkspaceSubagentPreset {
  id: string;
  key: string;
  name: string;
  description: string;
  systemPrompt: string;
  promptSections?: SpecialistPromptSection[];
  enabled: boolean;
  modelSelection: SubagentPresetModelSelection;
  modelId: string | null;
  cliEffort?: string | null;
  generationConfig: SubagentPresetGenerationConfig;
  acceptContext: boolean;
  maxSteps: number;
  sortOrder: number;
  version: number;
  executionRevision: number;
  category: SpecialistCategory;
  capabilities: SpecialistCapability[];
  legacyWorkspaceAccess: boolean;
  builtinKind: "BOARD_MAINTAINER" | null;
  /** Server-owned link. Missing/null means an independent local or canonical definition. */
  libraryPresetId?: string | null;
}
export type SubagentPresetDraft = Omit<WorkspaceSubagentPreset, "id" | "version" | "executionRevision" | "sortOrder" | "libraryPresetId" | "legacyWorkspaceAccess" | "builtinKind"> & {
  copyFrom?: { id: string; version: number; workspaceId?: string };
};
export interface LibrarySubagentPreset extends WorkspaceSubagentPreset {
  workspaceIds: string[];
  builtIn: boolean;
}
export interface SubagentPresetLibraryResponse {
  presets: LibrarySubagentPreset[] | null;
  missingBuiltIns: Pick<WorkspaceSubagentPreset, "id" | "key" | "name">[];
  corrupt: boolean;
}
export interface SubagentPresetsUpdateEvent { timestamp: number; }
export interface SubagentPresetsResponse {
  presets: WorkspaceSubagentPreset[] | null;
  corrupt: boolean;
}
