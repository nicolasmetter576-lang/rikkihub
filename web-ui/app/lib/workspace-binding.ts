import { v4 as uuidv4 } from "uuid";
import { create } from "zustand";

import api, { ApiError, webLoginGeneration } from "~/services/api";
import { workspaceBindingCommitted } from "~/services/events";
import { useSettingsStore } from "~/stores/app-store";
import { selectedBranch } from "~/stores/slices/chat-input-slice";
import type { AssistantProfile, ConversationDto, Settings, WorkspaceTarget } from "~/types";

export function workspaceExpectation(assistant: AssistantProfile) {
  if (assistant.workspaceBindingId === undefined) return undefined;
  return {
    expectedWorkspaceId: assistant.workspaceId ?? null,
    expectedWorkspaceBindingId: assistant.workspaceBindingId,
  };
}

type Expectation = NonNullable<ReturnType<typeof workspaceExpectation>>;
export type BindingFields = Expectation & { bindingOperation: string };

interface Binding {
  assistantId: string;
  workspaceId: string | null;
  operation: string;
  session: number;
  result: Promise<AssistantProfile>;
}

const bindings = create<Record<string, Binding | undefined>>(() => ({}));

export function useWorkspaceBinding(assistantId?: string | null) {
  return bindings(state => assistantId ? state[assistantId] : undefined);
}

function changed() {
  return new ApiError("Workspace changed", 409, "WORKSPACE_CHANGED");
}

function committed(profile: AssistantProfile | undefined, binding: Binding) {
  return profile?.id === binding.assistantId && profile.workspaceBindingOperation === binding.operation &&
    profile.workspaceBindingId !== undefined && (profile.workspaceId ?? null) === binding.workspaceId;
}

// The picker and the settings editor share one chain per assistant, including across navigation.
export function commitWorkspace(
  assistant: AssistantProfile,
  workspaceId: string | null,
  submit: (fields?: BindingFields) => Promise<AssistantProfile>,
  editedFrom?: Expectation | null,
) {
  const assistantId = assistant.id;
  const previous = bindings.getState()[assistantId];
  if (editedFrom === undefined && previous?.workspaceId === workspaceId) return previous.result;
  const operation = uuidv4();
  const session = webLoginGeneration;
  const run = async (): Promise<AssistantProfile> => {
    const prior = await previous?.result;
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
      const current = committed(observed, binding) ? observed :
        (await api.get<Settings>("settings/snapshot", { cache: "no-store", retry: 0 }))
          .assistants.find(item => item.id === assistantId);
      if (!current || !committed(current, binding)) throw error;
      saved = current;
    }
    if (session !== webLoginGeneration || saved.id !== assistantId || (saved.workspaceId ?? null) !== workspaceId) {
      throw changed();
    }
    // Never replace a more recent settings event with a delayed mutation response.
    workspaceBindingCommitted();
    useSettingsStore.setState(state => {
      const settings = state.settings;
      const current = settings?.assistants.find(item => item.id === assistantId);
      if (!settings || !current) return state;
      if (current !== base) {
        if (!fields || current.workspaceBindingId !== fields.expectedWorkspaceBindingId ||
            (current.workspaceId ?? null) !== fields.expectedWorkspaceId) return state;
        // An unrelated settings event changed this profile while the request was running.
        saved = {
          ...current,
          workspaceId: saved.workspaceId,
          workspaceBindingId: saved.workspaceBindingId,
          workspaceBindingOperation: saved.workspaceBindingOperation,
          defaultCliAgentId: saved.defaultCliAgentId,
          defaultCliPermissionMode: saved.defaultCliPermissionMode,
        };
      }
      return { settings: { ...settings, assistants: settings.assistants.map(item => item === current ? saved : item) } };
    });
    const current = useSettingsStore.getState().settings?.assistants.find(item => item.id === assistantId);
    if (fields && (!current || current.workspaceBindingId !== saved.workspaceBindingId)) throw changed();
    return saved;
  };
  const binding: Binding = { assistantId, workspaceId, operation, session, result: run().finally(() => {
    if (bindings.getState()[assistantId] === binding) bindings.setState({ [assistantId]: undefined });
  }) };
  bindings.setState({ [assistantId]: binding });
  return binding.result;
}

export function workspaceTarget(
  assistant: AssistantProfile | null | undefined,
  conversation: ConversationDto | null | undefined,
  cliAgentId = conversation?.cliSession?.agentId ?? "",
  freehand = conversation?.workspaceTarget?.freehand ?? (conversation?.cliSession?.profileMode === "freehand" ||
    !!conversation?.cliSession?.freehandWorkspaceId),
): WorkspaceTarget | undefined {
  if (!assistant || (conversation && conversation.assistantId !== assistant.id)) {
    return conversation?.workspaceTarget ?? undefined;
  }
  const bindingId = assistant.workspaceBindingId;
  if (bindingId === undefined) return undefined;
  const previous = conversation?.workspaceTarget;
  const reset = previous && previous.bindingId !== bindingId;
  return {
    assistantId: assistant.id,
    workspaceId: assistant.workspaceId ?? null,
    bindingId,
    workspaceCwd: reset ? null : conversation?.workspaceCwd ?? null,
    workspaceCwdScoped: reset || conversation?.workspaceCwdScoped !== false,
    generation: conversation?.generation ?? 0,
    branch: conversation ? selectedBranch(conversation) : "",
    cliAgentId,
    freehand,
  };
}

export function sameTarget(a: WorkspaceTarget, b: WorkspaceTarget) {
  return a.assistantId === b.assistantId && a.workspaceId === b.workspaceId && a.bindingId === b.bindingId &&
    a.workspaceCwd === b.workspaceCwd && a.workspaceCwdScoped === b.workspaceCwdScoped &&
    a.generation === b.generation && a.branch === b.branch && a.cliAgentId === b.cliAgentId && a.freehand === b.freehand;
}

export async function afterBinding(target: WorkspaceTarget, binding: Binding) {
  const saved = await binding.result;
  const current = useSettingsStore.getState().settings?.assistants.find(item => item.id === target.assistantId);
  if (!committed(saved, binding) || binding.assistantId !== target.assistantId ||
      !committed(current, binding) || current?.workspaceBindingId !== saved.workspaceBindingId ||
      binding.session !== webLoginGeneration || bindings.getState()[target.assistantId]) throw changed();
  return {
    ...target,
    workspaceId: binding.workspaceId,
    bindingId: saved.workspaceBindingId!,
    workspaceCwd: null,
    workspaceCwdScoped: true,
  };
}
