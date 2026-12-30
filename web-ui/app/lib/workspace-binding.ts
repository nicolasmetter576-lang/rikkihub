import { v4 as uuidv4 } from "uuid";
import { create } from "zustand";

import api, { ApiError, webLoginGeneration } from "~/services/api";
import { workspaceBindingCommitted } from "~/services/events";
import { useSettingsStore } from "~/stores/app-store";
import { selectedBranch } from "~/stores/slices/chat-input-slice";
import type { AssistantProfile, ConversationDto, Settings, WorkspaceTarget } from "~/types";

export function distinctIds(ids: readonly (string | null | undefined)[]): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const id of ids) {
    if (!id || seen.has(id)) continue;
    seen.add(id);
    out.push(id);
  }
  return out;
}

export function sameIdList(a: readonly string[] | undefined, b: readonly string[] | undefined): boolean {
  const left = a ?? [];
  const right = b ?? [];
  if (left.length !== right.length) return false;
  for (let i = 0; i < left.length; i += 1) {
    if (left[i] !== right[i]) return false;
  }
  return true;
}

export function assistantWorkspaceIds(assistant: AssistantProfile | null | undefined): string[] {
  if (!assistant) return [];
  return distinctIds([assistant.workspaceId, ...(assistant.extraWorkspaceIds ?? [])]);
}

export function targetWorkspaceIds(target: WorkspaceTarget | null | undefined): string[] {
  if (!target) return [];
  return distinctIds([target.workspaceId, ...(target.extraWorkspaceIds ?? [])]);
}

export function normalizeWorkspaceIds(
  ids: readonly string[],
  workspaces: readonly { id: string; remoteEnabled?: boolean }[],
): string[] {
  const unique = distinctIds(ids);
  if (unique.length === 0) return [];
  const byId = new Map(workspaces.map(w => [w.id, w]));
  let firstLocal: string | null = null;
  const others: string[] = [];
  for (const id of unique) {
    const ws = byId.get(id);
    if (!ws || ws.remoteEnabled) {
      others.push(id);
    } else if (firstLocal === null) {
      firstLocal = id;
    }
  }
  return firstLocal !== null ? [firstLocal, ...others] : others;
}

export function workspaceExpectation(assistant: AssistantProfile) {
  if (assistant.workspaceBindingId === undefined) return undefined;
  return {
    expectedWorkspaceId: assistant.workspaceId ?? null,
    expectedExtraWorkspaceIds: assistant.extraWorkspaceIds ?? [],
    expectedWorkspaceBindingId: assistant.workspaceBindingId,
  };
}

type Expectation = NonNullable<ReturnType<typeof workspaceExpectation>>;
export type BindingFields = Expectation & { bindingOperation: string };

export interface AssistantBinding {
  scope: "assistant";
  assistantId: string;
  workspaceId: string | null;
  workspaceIds: string[];
  operation: string;
  session: number;
  result: Promise<AssistantProfile>;
}

export interface ConversationBinding {
  scope: "conversation";
  conversationId: string;
  assistantId: string;
  locked: boolean;
  workspaceId: string | null;
  workspaceIds: string[];
  operation: string;
  session: number;
  result: Promise<ConversationDto>;
}

export type WorkspaceBinding = AssistantBinding | ConversationBinding;

const assistantBindings = create<Record<string, AssistantBinding | undefined>>(() => ({}));
const conversationBindings = create<Record<string, ConversationBinding | undefined>>(() => ({}));

export function useAssistantWorkspaceBinding(assistantId?: string | null) {
  return assistantBindings(state => (assistantId ? state[assistantId] : undefined));
}

export function useConversationWorkspaceBinding(conversationId?: string | null) {
  return conversationBindings(state => (conversationId ? state[conversationId] : undefined));
}

export function useWorkspaceBinding(
  assistantId?: string | null,
  conversationId?: string | null,
  locked = false,
): WorkspaceBinding | undefined {
  const conv = conversationBindings(state => (conversationId ? state[conversationId] : undefined));
  const asst = assistantBindings(state => (assistantId ? state[assistantId] : undefined));
  if (conv) return conv;
  return locked ? undefined : asst;
}

function changed() {
  return new ApiError("Workspace changed", 409, "WORKSPACE_CHANGED");
}

function committed(profile: AssistantProfile | undefined, binding: AssistantBinding) {
  return (
    profile?.id === binding.assistantId &&
    profile.workspaceBindingOperation === binding.operation &&
    profile.workspaceBindingId !== undefined &&
    sameIdList(assistantWorkspaceIds(profile), binding.workspaceIds)
  );
}

// The picker and the settings editor share one chain per assistant, including across navigation.
export function commitWorkspace(
  assistant: AssistantProfile,
  workspaceIdsOrId: string | null | readonly string[],
  submit: (fields?: BindingFields) => Promise<AssistantProfile>,
  editedFrom?: Expectation | null,
) {
  const assistantId = assistant.id;
  const workspaceIds: string[] = workspaceIdsOrId === null
    ? []
    : typeof workspaceIdsOrId === "string"
      ? (workspaceIdsOrId ? [workspaceIdsOrId] : [])
      : distinctIds(workspaceIdsOrId);
  const workspaceId = workspaceIds[0] ?? null;
  const previous = assistantBindings.getState()[assistantId];
  if (editedFrom === undefined && previous && sameIdList(previous.workspaceIds, workspaceIds)) {
    return previous.result;
  }
  const operation = uuidv4();
  const session = webLoginGeneration;
  const run = async (): Promise<AssistantProfile> => {
    const prior = await previous?.result.catch(() => undefined);
    if (session !== webLoginGeneration) throw changed();
    const base = prior ?? assistant;
    const expected = editedFrom === undefined ? workspaceExpectation(base) : editedFrom;
    const fields = expected ? { ...expected, bindingOperation: operation } : undefined;
    let saved: AssistantProfile;
    try {
      saved = await submit(fields);
    } catch (error) {
      if (!fields || session !== webLoginGeneration || (error instanceof ApiError && error.code < 500)) throw error;
      const observed = useSettingsStore.getState().settings?.assistants.find(item => item.id === assistantId);
      const current = committed(observed, binding)
        ? observed
        : (await api.get<Settings>("settings/snapshot", { cache: "no-store", retry: 0 }))
            .assistants.find(item => item.id === assistantId);
      if (!current || !committed(current, binding)) throw error;
      saved = current;
    }
    if (session !== webLoginGeneration || saved.id !== assistantId || !sameIdList(assistantWorkspaceIds(saved), workspaceIds)) {
      throw changed();
    }
    // Never replace a more recent settings event with a delayed mutation response.
    workspaceBindingCommitted();
    useSettingsStore.setState(state => {
      const settings = state.settings;
      const current = settings?.assistants.find(item => item.id === assistantId);
      if (!settings || !current) return state;
      if (current !== base) {
        if (
          !fields ||
          current.workspaceBindingId !== fields.expectedWorkspaceBindingId ||
          (current.workspaceId ?? null) !== fields.expectedWorkspaceId ||
          !sameIdList(current.extraWorkspaceIds, fields.expectedExtraWorkspaceIds)
        ) {
          return state;
        }
        // An unrelated settings event changed this profile while the request was running.
        saved = {
          ...current,
          workspaceId: saved.workspaceId,
          extraWorkspaceIds: saved.extraWorkspaceIds,
          workspaceBindingId: saved.workspaceBindingId,
          workspaceBindingOperation: saved.workspaceBindingOperation,
          defaultCliAgentId: saved.defaultCliAgentId,
          defaultCliPermissionMode: saved.defaultCliPermissionMode,
        };
      }
      return { settings: { ...settings, assistants: settings.assistants.map(item => (item === current ? saved : item)) } };
    });
    const current = useSettingsStore.getState().settings?.assistants.find(item => item.id === assistantId);
    if (fields && (!current || current.workspaceBindingId !== saved.workspaceBindingId)) throw changed();
    return saved;
  };
  const binding: AssistantBinding = {
    scope: "assistant",
    assistantId,
    workspaceId,
    workspaceIds,
    operation,
    session,
    result: run().finally(() => {
      if (assistantBindings.getState()[assistantId] === binding) {
        assistantBindings.setState({ [assistantId]: undefined });
      }
    }),
  };
  assistantBindings.setState({ [assistantId]: binding });
  return binding.result;
}

export interface CommitConversationWorkspaceInput {
  conversationId: string;
  expected: WorkspaceTarget;
  locked: boolean;
  ids?: string[] | null;
  displayIds: string[];
  expectedAssistantId?: string;
  folderId?: string | null;
  initialTitle?: string | null;
}

export function commitConversationWorkspace({
  conversationId,
  expected,
  locked,
  ids,
  displayIds,
  expectedAssistantId,
  folderId,
  initialTitle,
}: CommitConversationWorkspaceInput): Promise<ConversationDto> {
  const previous = conversationBindings.getState()[conversationId];
  const assistantPending = !previous && !expected.locked
    ? assistantBindings.getState()[expected.assistantId]
    : undefined;
  const normalizedDisplay = distinctIds(displayIds);
  const operation = uuidv4();
  const session = webLoginGeneration;

  const run = async (): Promise<ConversationDto> => {
    let baseTarget = expected;
    if (previous) {
      const priorConv = await previous.result.catch(() => undefined);
      if (priorConv?.workspaceTarget) {
        baseTarget = priorConv.workspaceTarget;
      }
    } else if (assistantPending) {
      try {
        baseTarget = await afterBinding(expected, assistantPending);
      } catch {
        // Fall through with original expected target if assistant binding failed.
      }
    }
    if (session !== webLoginGeneration) throw changed();
    const payload: Record<string, unknown> = {
      expectedWorkspace: baseTarget,
      locked,
      operation,
      ...(ids !== undefined && ids !== null ? { ids: distinctIds(ids) } : {}),
      ...(expectedAssistantId ? { expectedAssistantId } : {}),
      ...(folderId ? { folderId } : {}),
      ...(initialTitle ? { initialTitle } : {}),
    };
    const updated = await api.put<ConversationDto>(`conversations/${conversationId}/workspace`, payload, { retry: 0 });
    if (session !== webLoginGeneration) throw changed();
    return updated;
  };

  const binding: ConversationBinding = {
    scope: "conversation",
    conversationId,
    assistantId: expected.assistantId,
    locked,
    workspaceId: normalizedDisplay[0] ?? null,
    workspaceIds: normalizedDisplay,
    operation,
    session,
    result: run().finally(() => {
      if (conversationBindings.getState()[conversationId] === binding) {
        conversationBindings.setState({ [conversationId]: undefined });
      }
    }),
  };
  conversationBindings.setState({ [conversationId]: binding });
  return binding.result;
}

export function workspaceTarget(
  assistant: AssistantProfile | null | undefined,
  conversation: ConversationDto | null | undefined,
  cliAgentId = conversation?.cliSession?.agentId ?? "",
  freehand = conversation?.workspaceTarget?.freehand ?? (conversation?.cliSession?.profileMode === "freehand" ||
    !!conversation?.cliSession?.freehandWorkspaceId),
): WorkspaceTarget | undefined {
  const existing = conversation?.workspaceTarget ?? undefined;
  // Locked or corrupted conversations must strictly follow server conversation workspaceTarget, never assistant overrides.
  if (existing && (existing.locked || existing.corrupted)) {
    return {
      ...existing,
      extraWorkspaceIds: existing.extraWorkspaceIds ?? [],
      locked: Boolean(existing.locked),
      corrupted: Boolean(existing.corrupted),
      cliAgentId,
      freehand,
      branch: conversation ? selectedBranch(conversation) : existing.branch,
    };
  }
  if (!assistant || (conversation && conversation.assistantId !== assistant.id)) {
    return existing;
  }
  const assistantBindingId = assistant.workspaceBindingId;
  if (assistantBindingId === undefined) return existing;
  const resolvedBindingId = existing?.bindingId.startsWith("unlock:")
    ? `${existing.bindingId.slice(0, existing.bindingId.lastIndexOf(":"))}:${assistantBindingId}`
    : assistantBindingId;
  const nextPrimary = assistant.workspaceId ?? null;
  const nextExtras = distinctIds((assistant.extraWorkspaceIds ?? []).filter(id => id !== nextPrimary));
  const primaryChanged = existing != null && existing.bindingId !== resolvedBindingId && existing.workspaceId !== nextPrimary;
  return {
    assistantId: assistant.id,
    workspaceId: nextPrimary,
    extraWorkspaceIds: nextExtras,
    locked: false,
    corrupted: false,
    bindingId: resolvedBindingId,
    workspaceCwd: primaryChanged ? null : conversation?.workspaceCwd ?? existing?.workspaceCwd ?? null,
    workspaceCwdScoped: primaryChanged || (conversation?.workspaceCwdScoped ?? existing?.workspaceCwdScoped) !== false,
    generation: conversation?.generation ?? 0,
    branch: conversation ? selectedBranch(conversation) : "",
    cliAgentId,
    freehand,
  };
}

export function sameTarget(a: WorkspaceTarget, b: WorkspaceTarget) {
  return (
    a.assistantId === b.assistantId &&
    a.workspaceId === b.workspaceId &&
    sameIdList(a.extraWorkspaceIds, b.extraWorkspaceIds) &&
    Boolean(a.locked) === Boolean(b.locked) &&
    Boolean(a.corrupted) === Boolean(b.corrupted) &&
    a.bindingId === b.bindingId &&
    a.workspaceCwd === b.workspaceCwd &&
    a.workspaceCwdScoped === b.workspaceCwdScoped &&
    a.generation === b.generation &&
    a.branch === b.branch &&
    a.cliAgentId === b.cliAgentId &&
    a.freehand === b.freehand
  );
}

export async function afterBinding(target: WorkspaceTarget, binding: WorkspaceBinding): Promise<WorkspaceTarget> {
  if (binding.scope === "conversation") {
    const updated = await binding.result;
    const next = updated.workspaceTarget;
    if (
      !next ||
      next.assistantId !== target.assistantId ||
      binding.session !== webLoginGeneration ||
      conversationBindings.getState()[binding.conversationId]
    ) {
      throw changed();
    }
    return next;
  }
  const saved = await binding.result;
  const current = useSettingsStore.getState().settings?.assistants.find(item => item.id === target.assistantId);
  if (
    !committed(saved, binding) ||
    binding.assistantId !== target.assistantId ||
    !committed(current, binding) ||
    current?.workspaceBindingId !== saved.workspaceBindingId ||
    binding.session !== webLoginGeneration ||
    assistantBindings.getState()[target.assistantId]
  ) {
    throw changed();
  }
  const nextIds = assistantWorkspaceIds(saved);
  const nextPrimary = nextIds[0] ?? null;
  const nextExtras = nextIds.slice(1);
  const primaryChanged = target.workspaceId !== nextPrimary;
  const resolvedBindingId = target.bindingId.startsWith("unlock:")
    ? `${target.bindingId.slice(0, target.bindingId.lastIndexOf(":"))}:${saved.workspaceBindingId!}`
    : saved.workspaceBindingId!;
  return {
    ...target,
    workspaceId: nextPrimary,
    extraWorkspaceIds: nextExtras,
    bindingId: resolvedBindingId,
    workspaceCwd: primaryChanged ? null : target.workspaceCwd,
    workspaceCwdScoped: primaryChanged ? true : target.workspaceCwdScoped,
  };
}
