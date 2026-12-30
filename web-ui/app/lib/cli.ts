import type { WorkspaceApiMode } from "@overlay/types/workspace";
import api, { ApiError } from "~/services/api";
import type {
  AgyProfileMode,
  CliPermissionMode,
  CompressStateDto,
  CliRuntimeEvent,
  ConversationCliSession,
  CustomCliAgentConfig,
  MessageDto,
  ToolPart,
  WorkspaceTarget,
} from "~/types";

export const EVENT_CLI_RUNTIME = "cli_runtime";

export const CLI_LOCAL_COMMANDS = [
  "/model",
  "/mode",
  "/effort",
  "/thinking",
  "/status",
  "/restart",
  "/login",
] as const;

export type CliLocalCommand = (typeof CLI_LOCAL_COMMANDS)[number];

export type CliParsedInput =
  | { kind: "local"; command: CliLocalCommand }
  | { kind: "shell"; command: string }
  | { kind: "prompt" };

/**
 * Mirrors the App's `CliInput.parse`: detects local `/commands` (exact trimmed match)
 * and `!shell` commands, while passing `/compact` and all other text through as prompts.
 */
export function parseCliInput(text: string): CliParsedInput {
  const trimmed = text.trim();
  if (trimmed.startsWith("!") && trimmed.length > 1) {
    return { kind: "shell", command: trimmed.slice(1).trim() };
  }
  if ((CLI_LOCAL_COMMANDS as readonly string[]).includes(trimmed)) {
    return { kind: "local", command: trimmed as CliLocalCommand };
  }
  return { kind: "prompt" };
}

/**
 * True when a CLI chat input should be blocked on Web instead of sent to the agent.
 * `!cmd` and `/restart` are supported via Web CLI control endpoints; `/compact` is sent as a prompt.
 */
export function isUnsupportedWebCliInput(text: string): boolean {
  const parsed = parseCliInput(text);
  return parsed.kind === "local" && parsed.command !== "/restart";
}

export function isAgyLocalCommand(message: MessageDto & { literalInput?: boolean }, next?: MessageDto): boolean {
  if (message.cliHistoryStatus === "action" || (message.parts.length > 0 && message.parts.every(p =>
    p.type === "tool" && Boolean(parseAcpMetadata(p)?.local)
  ))) return true;
  if (message.role !== "USER" || message.literalInput) return false;
  if (message.parts.length > 0 && message.parts.every(p =>
    p.type === "text" && Boolean(parseAcpMetadata(p)?.localPair)
  )) return true;
  if (next?.parts.length !== 1) return false;
  const card = next.parts[0];
  const acp = card.type === "tool" ? parseAcpMetadata(card) : null;
  const text = message.parts.filter(p => p.type === "text").map(p => p.text).join("");
  return !!(acp?.local && !acp.localPair && text.startsWith("!") && (!acp.title || acp.title === text.slice(1)));
}

export function agyEditableBody(message: MessageDto): string | null {
  if (message.isContextCheckpoint || message.isSynthetic || message.companionRevision?.complete === false ||
      (message.role !== "USER" && message.role !== "ASSISTANT")) return null;
  if (message.editableTextSlots) {
    if (message.editableTextSlots.length) return message.editableTextSlots.map(index => {
      const part = message.parts[index];
      return part.type === "text" ? part.text : "";
    }).join("");
    return message.role === "USER" && message.parts.some(part =>
      part.type === "image" || part.type === "video" || part.type === "audio" || part.type === "document"
    ) ? "" : null;
  }
  let body = "";
  let hasAttachment = false;
  for (const part of message.parts) {
    if (part.type === "text") body += part.text;
    else if (message.role === "USER" && (part.type === "image" || part.type === "video" || part.type === "audio" || part.type === "document")) {
      hasAttachment = true;
    }
    // Tool progress and output stay with the original operation. Only the final answer is editable.
    if (message.role === "ASSISTANT" && (part.type === "tool" || part.type === "server_tool")) {
      body = "";
    }
  }
  return body.trim() ? body : hasAttachment ? "" : null;
}

export type CliPanelSection = "status" | "model" | "mode" | "effort";

export function cliPanelSection(command: CliLocalCommand): CliPanelSection | null {
  switch (command) {
    case "/model": return "model";
    case "/mode": return "mode";
    case "/status": return "status";
    case "/thinking":
    case "/effort": return "effort";
    case "/restart":
    case "/login": return null;
  }
}

interface CliChoice {
  id: string;
  name: string;
  description?: string | null;
}

interface CliOption {
  id: string;
  name: string;
  category?: string | null;
  currentValue: string;
  options: CliChoice[];
}

interface CliCommand {
  name: string;
  description: string;
  inputHint?: string | null;
}

interface CliRuntimeInfo {
  configOptions: CliOption[];
  models: CliChoice[];
  currentModelId?: string | null;
  modes: CliChoice[];
  currentModeId?: string | null;
  commandsReady?: boolean;
  commands: CliCommand[];
}

export interface CliRuntimeSnapshot {
  active: boolean;
  conversationId: string;
  agentId?: string | null;
  busy: boolean;
  runtime?: CliRuntimeInfo | null;
  catalog?: CliRuntimeInfo | null;
  selected?: Pick<ConversationCliSession, "modelId" | "modeId" | "configValues"> | null;
  revision?: number;
  effectiveProfileMode?: AgyProfileMode | null;
  compactSupported?: boolean;
  canEditAgyHistory?: boolean;
  agyHistoryCheckAvailable?: boolean;
  optionControl?: boolean;
}

export interface CliOptionGroup extends CliOption {
  kind: "config" | "model" | "mode";
  section: CliPanelSection | null;
  savedValue?: string;
  appliedValue?: string;
}

export function cliOptionGroups(snapshot: CliRuntimeSnapshot): CliOptionGroup[] {
  const info = snapshot.catalog ?? snapshot.runtime;
  const selected = snapshot.agentId === "builtin:agy" ? snapshot.selected : undefined;
  const active = snapshot.active ? snapshot.runtime : null;
  const options = [...(info?.configOptions ?? [])];
  for (const id of Object.keys(selected?.configValues ?? {})) {
    if (!options.some(option => option.id === id)) options.push({ id, name: id, currentValue: "", options: [] });
  }
  const groups: CliOptionGroup[] = options.map((option) => {
    const key = option.category ?? option.id;
    const section = key === "model" || key === "mode" ? key
      : ["thought_level", "effort", "thinking", "reasoning_effort"].includes(key) ? "effort" : null;
    const savedValue = selected?.configValues?.[option.id] ??
      (section === "model" ? selected?.modelId : section === "mode" ? selected?.modeId : undefined) ?? undefined;
    const appliedValue = active?.configOptions.find(item => item.id === option.id)?.currentValue || undefined;
    return { ...option, section, kind: "config", savedValue, appliedValue,
      currentValue: selected ? savedValue ?? appliedValue ?? "" : option.currentValue };
  });
  for (const key of ["model", "mode"] as const) {
    const choices = (key === "model" ? info?.models : info?.modes) ?? [];
    const currentValue = key === "model" ? info?.currentModelId : info?.currentModeId;
    const savedValue = (key === "model" ? selected?.modelId : selected?.modeId) ?? undefined;
    const appliedValue = (key === "model" ? active?.currentModelId : active?.currentModeId) || undefined;
    if ((choices.length || savedValue) && !groups.some((item) => item.section === key)) {
      groups.push({ kind: key, section: key, id: key, options: choices, name: "", savedValue, appliedValue,
        currentValue: selected ? savedValue ?? appliedValue ?? "" : currentValue ?? "" });
    }
  }
  return groups;
}

export function cliSuggestions(value: string, session: ConversationCliSession, snapshot?: CliRuntimeSnapshot | null) {
  if (!/^\/[^\s/]*$/u.test(value)) return [];
  const search = value.slice(1).toLowerCase();
  const items = new Map<string, { name: string; source: "app" | "agent" | "pending"; detail?: string }>();
  for (const command of CLI_LOCAL_COMMANDS) {
    if (command === "/login" || (command === "/thinking" && !search.startsWith("th"))) continue;
    items.set(command.slice(1), { name: command.slice(1), source: "app" });
  }
  const agy = session.agentId === "builtin:agy";
  const live = snapshot?.active && snapshot.agentId === session.agentId ? snapshot.runtime : null;
  if (agy && snapshot?.compactSupported) items.set("compact", { name: "compact", source: "app" });
  if (live?.commandsReady) {
    for (const cmd of live.commands) {
      const name = cmd.name.replace(/^\//u, "");
      if (name === "compact" && (snapshot?.effectiveProfileMode ?? session.profileMode) === "freehand" && !snapshot?.compactSupported) continue;
      if (!name || /[\s/\p{Cc}]/u.test(name) || items.has(name)) continue;
      items.set(name, { name, source: "agent", detail: cmd.inputHint || cmd.description.split("\n")[0].slice(0, 90) });
    }
  } else if (agy) {
    for (const name of ["plan", "learn"]) items.set(name, { name, source: "pending" });
  }
  return [...items.values()].filter((item) => item.name.toLowerCase().startsWith(search));
}

export function cliCompactInput(value: string): string | null {
  const text = value.trimStart();
  return /^\/compact(?:\s|$)/u.test(text) ? text.slice("/compact".length).trimStart() : null;
}

export function fetchCliRuntime(id: string, signal?: AbortSignal) {
  return api.get<CliRuntimeSnapshot>(`conversations/${id}/cli/runtime`, { signal, retry: 0, cache: "no-store" });
}

export interface CliChoices {
  agents: Array<{ id: string; name: string; builtIn: boolean; installed?: boolean | null }>;
  available: boolean;
  reason?: "remote" | "missing" | "locked_empty" | null;
  shared: boolean;
  defaultAgentId?: string | null;
  effectiveAgentId?: string | null;
  permissionMode?: CliPermissionMode | null;
  revision?: number | null;
  generation?: number | null;
  hasHistory: boolean;
  workspaceMode?: WorkspaceApiMode | null;
  workspaceId?: string | null;
  runtimeGeneration?: string | null;
  effectiveFreehand?: boolean;
  defaultFreehand?: boolean;
  currentIdentityLabel?: AgyProfileMode | null;
  canOpenFreehandNewChat?: boolean;
  unavailableReason?: string | null;
}

export function cliExpectations(choices: CliChoices) {
  return {
    expectedRevision: choices.revision,
    expectedGeneration: choices.generation,
    expectedFreehand: choices.effectiveFreehand ?? false,
    expectedWorkspaceId: choices.workspaceId,
    expectedWorkspaceMode: choices.workspaceMode,
    expectedRuntimeGeneration: choices.runtimeGeneration,
  };
}

export function isFreehandAgy(session?: ConversationCliSession | null) {
  return session?.agentId === "builtin:agy" && (session.profileMode === "freehand" || !!session.freehandWorkspaceId);
}

export function selectsFreehand(choices: CliChoices, agentId: string | null) {
  return agentId === "builtin:agy" && choices.workspaceMode === "freehand" && choices.available && !choices.shared;
}

export function fetchCliChoices(
  assistantId: string,
  conversationId?: string,
  probe = false,
  signal?: AbortSignal,
) {
  const searchParams = new URLSearchParams({ assistantId });
  if (conversationId) searchParams.set("conversationId", conversationId);
  if (probe) searchParams.set("probe", "true");
  return api.get<CliChoices>("conversations/cli/choices", { searchParams, signal, retry: 0, cache: "no-store" });
}

export interface CliCompactRequest {
  operationId: string;
  expectedRevision: number;
  expectedWorkspace?: WorkspaceTarget;
  useAppSummary: boolean;
  followUp: string;
  fileIds: number[];
  review: boolean;
  confirmMultiple?: boolean;
}

export async function requestCliCompact(
  id: string, request: CliCompactRequest, confirm: (code: string, message: string) => boolean,
): Promise<CompressStateDto | null> {
  const payload = { target: "main", ...request };
  for (;;) {
    try {
      const response = await api.post<{ state: CompressStateDto }>(`conversations/${id}/cli/compact`, payload, { retry: 0 });
      return response.state;
    } catch (err) {
      if (!(err instanceof ApiError) || err.code !== 409) throw err;
      if (err.errorCode === "CLI_APP_SUMMARY_REQUIRED" && !payload.useAppSummary) {
        if (!confirm(err.errorCode, err.message)) return null;
        payload.useAppSummary = true;
      } else if (err.errorCode === "CLI_MULTIPLE_REQUESTS" && !payload.confirmMultiple) {
        if (!confirm(err.errorCode, err.message)) return null;
        payload.confirmMultiple = true;
      } else throw err;
    }
  }
}

export interface UpdateConversationCliRequest {
  expectedFreehand?: boolean;
  agentId?: string | null;
  expectedRevision?: number;
  permissionMode?: "ask" | "auto";
  modelId?: string | null;
  modeId?: string | null;
  profileMode?: AgyProfileMode | null;
  workspaceAgentName?: string | null;
  replaceWorkspaceAgentBody?: boolean;
}

export interface AgyContextSectionDto {
  key: string;
  label: string;
  layer: string;
  delivery: string;
  chars: number;
  content?: string;
  note?: string;
}

export interface AgyRuntimeAlignmentDto {
  acpSessionId?: string | null;
  processAlive?: boolean;
  processBusy?: boolean;
  activeSessionId?: string | null;
  diskProfileStatus?: string;
  configSyncStatus?: string;
  rebuildReasons?: string[];
  workspaceAgentBodyUnverified?: boolean;
  worldInfoDedupCandidateCount?: number;
  worldInfoDedupSkippedCount?: number;
}

export interface AgyContextPreviewDto {
  effectiveMode: AgyProfileMode;
  resolvedAgentName?: string | null;
  systemPromptText: string;
  systemPromptChars: number;
  postOverrideText: string;
  postOverrideChars: number;
  sessionStartText: string;
  estimatedBaselineChars: number;
  estimatedRawBaselineChars: number;
  allowedBuiltinTools: string[];
  nativeSkills?: string[];
  platformDeclarations?: string[];
  bridgedMcpTools: string[];
  strippedBuiltinTools: string[];
  allowedSubagents: string[];
  workspaceMainAgents: string[];
  workspaceSubagents: string[];
  projectedSubagentPresets?: string[];
  companionMode?: "SOLO" | "FUSION" | "TRINE" | null;
  companionName?: string | null;
  canRequest?: boolean;
  controlledSpecialists?: {
    key: string;
    name: string;
    description: string;
    model: string;
    tools: string[];
    acceptsContext: boolean;
  }[];
  specialistUnavailable?: Record<string, string>;
  agentProfileHash: string;
  generatedAgentFrontmatter?: string;
  stableSections?: AgyContextSectionDto[];
  dynamicSections?: AgyContextSectionDto[];
  runtimeAlignment?: AgyRuntimeAlignmentDto;
}

export interface AgyTokenSnapshotDto {
  inputTokens?: number | null;
  cacheReadTokens?: number | null;
  outputTokens?: number | null;
  accountingMode?: string;
  cacheHitPercent?: number | null;
}

export interface AgyTranscriptToolCallDto {
  name: string;
  argsSummary?: string;
}

export interface AgyTranscriptEntryDto {
  index: number;
  sourceStepIndex?: number | null;
  type: string;
  source?: string | null;
  status?: string | null;
  timestamp?: string | null;
  model?: string | null;
  contentPreview?: string;
  thinkingPreview?: string;
  toolCalls?: AgyTranscriptToolCallDto[];
  inputTokens?: number | null;
  cacheReadTokens?: number | null;
  outputTokens?: number | null;
  hasTruncatedFields?: boolean;
  isRikkihubSessionStart?: boolean;
  isError?: boolean;
}

export interface AgyTranscriptStepDto {
  index: number;
  type: string;
  timestamp?: string | null;
  model?: string | null;
  textPreview: string;
  toolCalls: string[];
  inputTokens?: number | null;
  cacheReadTokens?: number | null;
  outputTokens?: number | null;
}

export interface AgyTranscriptTraceDto {
  sessionId?: string | null;
  available: boolean;
  totalSteps: number;
  latestModel?: string | null;
  latestInputTokens?: number | null;
  latestCacheReadTokens?: number | null;
  latestOutputTokens?: number | null;
  cacheHitPercent?: number | null;
  steps: AgyTranscriptStepDto[];
  diagnosticCode?: string;
  rawLineCount?: number;
  scannedBytes?: number;
  partialScan?: boolean;
  skippedOversizedLines?: number;
  latestStepTokens?: AgyTokenSnapshotDto | null;
  timeline?: AgyTranscriptEntryDto[];
}

export interface ConversationCliPreviewResponse {
  conversationId: string;
  preview: AgyContextPreviewDto;
  trace: AgyTranscriptTraceDto;
}

export interface AgyGuardConfigDto {
  enabled: boolean;
  defaultMode: AgyProfileMode;
  logDenied: boolean;
  allowAskQuestion: boolean;
  allowUpdateSteps: boolean;
  blockPlatformResources: boolean;
  blockWebSearchOverride: boolean;
  customAllowedTools: string[];
  allowBoundaries: {
    externalArtifacts: boolean;
    outsideWorkspaceWrite: boolean;
    builtinSkillPluginRead: boolean;
  };
  enableSessionStartOverride: boolean;
  customPostOverrideText: string;
  subagentWhitelistEnabled: boolean;
  allowedWorkspaceSubagents: string[];
  customAllowedSubagents: string[];
  protectedDirs: string[];
  excludedSkills: string[];
  excludedPlugins: string[];
}

export interface AgyGuardLogEntryDto {
  timestamp: number;
  toolName: string;
  reason: string;
  summary?: string;
}

export interface AgySelfTestItemDto {
  id: string;
  name: string;
  passed: boolean;
  expected: string;
  actual: string;
  detail?: string;
}

export interface AgySelfTestReportDto {
  passed: number;
  total: number;
  items: AgySelfTestItemDto[];
}

export interface WorkspaceAgyGuardResponse {
  workspaceId: string;
  config: AgyGuardConfigDto;
  curlAvailable: boolean;
  workspaceAgents: Array<{
    name: string;
    description?: string;
    mainAgent: boolean;
    subagent: boolean;
    model?: string;
    tools?: string[];
  }>;
  deniedCount: number;
}

export async function updateConversationCli(
  conversationId: string,
  payload: UpdateConversationCliRequest,
): Promise<void> {
  await api.post(`conversations/${conversationId}/cli`, payload);
}

export async function updateSharedCliWorkspace(workspaceId: string | null): Promise<void> {
  await api.post("settings/shared-cli-workspace", { workspaceId });
}

export async function fetchConversationCliPreview(
  conversationId: string,
): Promise<ConversationCliPreviewResponse> {
  return api.get<ConversationCliPreviewResponse>(`conversations/${conversationId}/cli/preview`, { cache: "no-store" });
}

export const SHARED_CLI_HOST_ID = "__shared_runtime__";

function agyGuardBasePath(workspaceId: string): string {
  return workspaceId === SHARED_CLI_HOST_ID
    ? "workspace-runtimes/shared/agy-guard"
    : `workspaces/${workspaceId}/agy-guard`;
}

export async function fetchWorkspaceAgyGuard(
  workspaceId: string,
): Promise<WorkspaceAgyGuardResponse> {
  return api.get<WorkspaceAgyGuardResponse>(agyGuardBasePath(workspaceId));
}

export async function updateWorkspaceAgyGuard(
  workspaceId: string,
  config: AgyGuardConfigDto,
): Promise<WorkspaceAgyGuardResponse> {
  return api.put<WorkspaceAgyGuardResponse>(agyGuardBasePath(workspaceId), config);
}

export async function runWorkspaceAgyGuardSelfTest(
  workspaceId: string,
): Promise<AgySelfTestReportDto> {
  return api.post<AgySelfTestReportDto>(`${agyGuardBasePath(workspaceId)}/selftest`);
}

export async function fetchWorkspaceAgyGuardLogs(
  workspaceId: string,
): Promise<AgyGuardLogEntryDto[]> {
  return api.get<AgyGuardLogEntryDto[]>(`${agyGuardBasePath(workspaceId)}/logs`);
}

export async function clearWorkspaceAgyGuardLogs(workspaceId: string): Promise<void> {
  await api.delete(`${agyGuardBasePath(workspaceId)}/logs`);
}

export async function restartConversationCli(conversationId: string): Promise<void> {
  await api.post(`conversations/${conversationId}/cli/restart`);
}

export async function runConversationCliShell(
  conversationId: string,
  command: string,
  expectedWorkspace?: WorkspaceTarget,
): Promise<void> {
  await api.post(`conversations/${conversationId}/cli/shell`, {
    command, ...(expectedWorkspace && { expectedWorkspace }),
  }, { retry: 0 });
}

export interface CliSessionDisplayState {
  session: ConversationCliSession;
  busy: boolean;
  usedTokens: number | null;
  contextTokens: number | null;
  title: string | null;
}

/**
 * Merges persisted `ConversationCliSession` with live `cli_runtime` SSE updates
 * when the runtime event is active for `conversationId`.
 */
export function resolveCliSessionDisplay(
  cliSession: ConversationCliSession,
  runtime: CliRuntimeEvent | null | undefined,
  conversationId?: string | null,
): CliSessionDisplayState {
  const matchesActive =
    Boolean(runtime?.active) &&
    Boolean(conversationId) &&
    (!runtime?.agentId || runtime.agentId === cliSession.agentId) &&
    runtime?.conversationId === conversationId;
  if (!matchesActive || !runtime) {
    return {
      session: cliSession,
      busy: false,
      usedTokens: null,
      contextTokens: null,
      title: null,
    };
  }
  return {
    session: {
      ...cliSession,
      modelId: runtime.currentModelId ?? cliSession.modelId,
      modeId: runtime.currentModeId ?? cliSession.modeId,
    },
    busy: Boolean(runtime.busy),
    usedTokens: runtime.usedTokens ?? null,
    contextTokens: runtime.contextTokens ?? null,
    title: runtime.title ?? null,
  };
}

export const BUILTIN_CLI_AGENTS: Record<string, string> = {
  "builtin:agy": "Antigravity",
  "builtin:droid": "Droid",
};

export function resolveCliAgentName(
  agentId: string,
  customCliAgents?: ReadonlyArray<CustomCliAgentConfig> | null,
): string {
  const builtIn = BUILTIN_CLI_AGENTS[agentId];
  if (builtIn) return builtIn;
  const custom = customCliAgents?.find((agent) => agent.id === agentId);
  if (custom) {
    const name = custom.name?.trim();
    if (name) return name;
    const executable = custom.executable?.trim();
    if (executable) return executable;
  }
  return agentId;
}

export function normalizeCliPermissionMode(mode: CliPermissionMode | string | null | undefined): "ASK" | "AUTO" {
  return String(mode ?? "ask").toLowerCase() === "auto" ? "AUTO" : "ASK";
}

export function formatCliSessionSummary(
  cliSession: ConversationCliSession,
  customCliAgents?: ReadonlyArray<CustomCliAgentConfig> | null,
): string {
  const agentName = resolveCliAgentName(cliSession.agentId, customCliAgents);
  const modelId = cliSession.modelId?.trim() || cliSession.configValues?.model?.trim() || null;
  const permissionMode = normalizeCliPermissionMode(cliSession.permissionMode);
  if (isFreehandAgy(cliSession)) return [agentName, "Freehand", modelId].filter(Boolean).join(" · ");
  return [agentName, modelId, permissionMode].filter(Boolean).join(" · ");
}

export interface AcpDiffContent {
  type: "diff";
  path: string;
  oldText?: string | null;
  newText?: string | null;
  diff?: string | null;
}

export interface AcpToolMetadata {
  exitCode?: number;
  backgroundTaskId?: string;
  taskId?: string;
  previewOnly?: boolean;
  name?: string;
  kind?: string;
  title?: string;
  status?: string;
  local?: boolean;
  localPair?: string;
  locations?: unknown[];
  content?: unknown[];
}

export interface ParsedAcpDiff {
  path: string;
  diff: string;
}

const ACP_TOOL_PREFIX = "acp_";

export function parseAcpMetadata(part: Pick<ToolPart, "metadata">): AcpToolMetadata | null {
  const meta = part.metadata;
  if (!meta || typeof meta !== "object" || Array.isArray(meta)) return null;
  const raw = (meta as Record<string, unknown>).acp;
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  return raw as AcpToolMetadata;
}

export function isAcpToolPart(part: Pick<ToolPart, "toolName" | "metadata">): boolean {
  return part.toolName.startsWith(ACP_TOOL_PREFIX) || parseAcpMetadata(part) !== null;
}

/** Collapses line breaks in `acp.title`; falls back to a readable tool name when absent. */
export function getAcpToolTitle(
  part: Pick<ToolPart, "toolName" | "metadata">,
  acp: AcpToolMetadata | null = parseAcpMetadata(part),
): string {
  const rawTitle = typeof acp?.title === "string" ? acp.title.replace(/[\r\n]+/g, " ").trim() : "";
  if (rawTitle.length > 0) return rawTitle;
  const stripped = part.toolName.startsWith(ACP_TOOL_PREFIX)
    ? part.toolName.slice(ACP_TOOL_PREFIX.length)
    : part.toolName;
  const normalized = stripped.replace(/_/g, " ").trim();
  return normalized || part.toolName;
}

function splitLines(text: string): string[] {
  if (text.length === 0) return [];
  return text.replace(/\r\n/g, "\n").split("\n");
}

interface DiffOp {
  type: "eq" | "del" | "add";
  line: string;
  oldPos: number;
  newPos: number;
}

const MAX_LCS_CELLS = 250_000;

function computeLineOps(oldLines: string[], newLines: string[]): DiffOp[] {
  let prefix = 0;
  const minLen = Math.min(oldLines.length, newLines.length);
  while (prefix < minLen && oldLines[prefix] === newLines[prefix]) {
    prefix += 1;
  }

  let suffix = 0;
  while (
    suffix < oldLines.length - prefix &&
    suffix < newLines.length - prefix &&
    oldLines[oldLines.length - 1 - suffix] === newLines[newLines.length - 1 - suffix]
  ) {
    suffix += 1;
  }

  const ops: DiffOp[] = [];
  for (let i = 0; i < prefix; i += 1) {
    ops.push({ type: "eq", line: oldLines[i], oldPos: i, newPos: i });
  }

  const midOld = oldLines.slice(prefix, oldLines.length - suffix);
  const midNew = newLines.slice(prefix, newLines.length - suffix);
  const m = midOld.length;
  const n = midNew.length;

  if (m === 0 && n === 0) {
    return ops;
  }

  if (m === 0) {
    for (let j = 0; j < n; j += 1) {
      ops.push({ type: "add", line: midNew[j], oldPos: prefix, newPos: prefix + j });
    }
  } else if (n === 0) {
    for (let i = 0; i < m; i += 1) {
      ops.push({ type: "del", line: midOld[i], oldPos: prefix + i, newPos: prefix });
    }
  } else if (m * n <= MAX_LCS_CELLS) {
    const stride = n + 1;
    const dp = new Int32Array((m + 1) * stride);
    for (let i = m - 1; i >= 0; i -= 1) {
      const rowOffset = i * stride;
      const nextRowOffset = (i + 1) * stride;
      for (let j = n - 1; j >= 0; j -= 1) {
        if (midOld[i] === midNew[j]) {
          dp[rowOffset + j] = dp[nextRowOffset + j + 1] + 1;
        } else {
          const down = dp[nextRowOffset + j];
          const right = dp[rowOffset + j + 1];
          dp[rowOffset + j] = down >= right ? down : right;
        }
      }
    }

    let i = 0;
    let j = 0;
    while (i < m && j < n) {
      if (midOld[i] === midNew[j]) {
        ops.push({ type: "eq", line: midOld[i], oldPos: prefix + i, newPos: prefix + j });
        i += 1;
        j += 1;
      } else if (dp[(i + 1) * stride + j] >= dp[i * stride + j + 1]) {
        ops.push({ type: "del", line: midOld[i], oldPos: prefix + i, newPos: prefix + j });
        i += 1;
      } else {
        ops.push({ type: "add", line: midNew[j], oldPos: prefix + i, newPos: prefix + j });
        j += 1;
      }
    }
    while (i < m) {
      ops.push({ type: "del", line: midOld[i], oldPos: prefix + i, newPos: prefix + j });
      i += 1;
    }
    while (j < n) {
      ops.push({ type: "add", line: midNew[j], oldPos: prefix + i, newPos: prefix + j });
      j += 1;
    }
  } else {
    for (let i = 0; i < m; i += 1) {
      ops.push({ type: "del", line: midOld[i], oldPos: prefix + i, newPos: prefix });
    }
    for (let j = 0; j < n; j += 1) {
      ops.push({ type: "add", line: midNew[j], oldPos: prefix + m, newPos: prefix + j });
    }
  }

  const tailOldStart = oldLines.length - suffix;
  const tailNewStart = newLines.length - suffix;
  for (let k = 0; k < suffix; k += 1) {
    ops.push({
      type: "eq",
      line: oldLines[tailOldStart + k],
      oldPos: tailOldStart + k,
      newPos: tailNewStart + k,
    });
  }
  return ops;
}

/**
 * Generates a unified diff between `oldText` and `newText` for `path`, or `null` if identical.
 */
export function generateUnifiedDiff(
  oldText: string,
  newText: string,
  path: string,
  contextLines = 3,
): string | null {
  if (oldText === newText) return null;
  const oldLines = splitLines(oldText);
  const newLines = splitLines(newText);
  const ops = computeLineOps(oldLines, newLines);

  const changeIndices: number[] = [];
  for (let idx = 0; idx < ops.length; idx += 1) {
    if (ops[idx].type !== "eq") changeIndices.push(idx);
  }
  if (changeIndices.length === 0) return null;

  const hunks: Array<{ start: number; end: number }> = [];
  for (const idx of changeIndices) {
    const start = Math.max(0, idx - contextLines);
    const end = Math.min(ops.length - 1, idx + contextLines);
    const prev = hunks[hunks.length - 1];
    if (prev && start <= prev.end + 1) {
      prev.end = end;
    } else {
      hunks.push({ start, end });
    }
  }

  const out = [`--- a/${path}`, `+++ b/${path}`];
  for (const hunk of hunks) {
    let oldCount = 0;
    let newCount = 0;
    const body: string[] = [];
    for (let idx = hunk.start; idx <= hunk.end; idx += 1) {
      const op = ops[idx];
      if (op.type === "eq") {
        oldCount += 1;
        newCount += 1;
        body.push(` ${op.line}`);
      } else if (op.type === "del") {
        oldCount += 1;
        body.push(`-${op.line}`);
      } else {
        newCount += 1;
        body.push(`+${op.line}`);
      }
    }
    const first = ops[hunk.start];
    const oldStart = oldCount === 0 ? first.oldPos : first.oldPos + 1;
    const newStart = newCount === 0 ? first.newPos : first.newPos + 1;
    out.push(`@@ -${oldStart},${oldCount} +${newStart},${newCount} @@`);
    out.push(...body);
  }
  return out.join("\n");
}

/** Extracts unified diffs from `acp.content` items with `type === "diff"`. */
export function extractAcpDiffs(acp: AcpToolMetadata | null): ParsedAcpDiff[] {
  if (!acp || !Array.isArray(acp.content)) return [];
  const diffs: ParsedAcpDiff[] = [];
  for (const item of acp.content) {
    if (!item || typeof item !== "object" || Array.isArray(item)) continue;
    const record = item as Record<string, unknown>;
    if (record.type !== "diff") continue;
    const path = typeof record.path === "string" ? record.path : "";
    if (!path) continue;
    if (typeof record.diff === "string" && record.diff.trim().length > 0) {
      diffs.push({ path, diff: record.diff });
      continue;
    }
    const oldText = typeof record.oldText === "string" ? record.oldText : "";
    const newText = typeof record.newText === "string" ? record.newText : "";
    const generated = generateUnifiedDiff(oldText, newText, path);
    if (generated) {
      diffs.push({ path, diff: generated });
    }
  }
  return diffs;
}
