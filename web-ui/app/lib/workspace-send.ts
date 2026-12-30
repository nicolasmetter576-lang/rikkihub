import i18n from "i18next";
import { toast } from "sonner";
import api, { ApiError, webLoginGeneration } from "~/services/api";
import { draftWrite, useChatInputStore, type Draft } from "~/stores/app-store";
import type { WorkspaceTarget } from "~/types";
import { afterBinding, type useWorkspaceBinding } from "./workspace-binding";

type Pending = NonNullable<Draft["pendingBindingSend"]>;
type Binding = ReturnType<typeof useWorkspaceBinding>;
type Attempt = NonNullable<Draft["webAttempt"]>;

const live = new Set<string>();
const sends = new Map<string, Promise<void>>();

function setPhase(id: string, phase: Pending["phase"], target?: WorkspaceTarget) {
  useChatInputStore.setState(({ drafts }) => {
    const draft = drafts[id];
    const pending = draft.pendingBindingSend!;
    return { drafts: { ...drafts, [id]: {
      ...draft, pendingBindingSend: { ...pending, phase, target: target ?? pending.target },
    } } };
  });
}

function restore(id: string, reason?: string) {
  const { drafts, keepPrevious } = useChatInputStore.getState();
  if (!drafts[id]) return;
  const { pendingBindingSend, webAttempt, history, ...original } = drafts[id];
  const { owner, target, workspaceId, bindingOperation, phase, answer } = pendingBindingSend!;
  const attempt = webAttempt!;
  const current = drafts[owner];
  const review = reason === "HISTORY_CHOICE" || (reason === "CONTEXT_CHANGED" && !!history);
  const changed = reason === "WORKSPACE_CHANGED" || reason === "WORKSPACE_CWD_CHANGED";
  const restored: Draft = {
    ...original,
    ...(reason && history && { history }),
    ...(review && { history: { ...history, target, operation: attempt.operation, review: true } }),
    workspaceNotice: changed || (reason && bindingOperation && phase === "waiting") ? { requested: workspaceId, changed } : undefined,
  };
  if (current && (current.text || current.parts.length || current.title || (answer && current.history))) {
    keepPrevious(owner, attempt.operation, { ...restored, pendingBindingSend, webAttempt }, reason ? "missing" : "withdrawn");
    return;
  }
  if (!answer && current?.history) restored.history = current.history;
  useChatInputStore.setState(state => {
    const next = { ...state.drafts, [owner]: restored };
    delete next[id];
    return {
      drafts: next,
      ...(attempt.position && { draftPositions: { ...state.draftPositions, [owner]: attempt.position } }),
      ...(pendingBindingSend?.anchor && !(owner in state.readingPositions) &&
        { readingPositions: { ...state.readingPositions, [owner]: pendingBindingSend.anchor } }),
    };
  });
}

function receiptPath(attempt: Attempt) {
  return `conversations/${attempt.conversation}/send-receipt/${attempt.operation}`;
}

export async function checkPendingSend(
  id: string,
  onAccepted?: (messageId?: string, queueRunId?: string, phase?: string) => void,
) {
  const draft = useChatInputStore.getState().drafts[id];
  if (!draft?.pendingBindingSend) return;
  const result = await api.get<{ accepted: boolean; phase?: string; messageId?: string }>(receiptPath(draft.webAttempt!),
    { cache: "no-store", retry: 0 }).catch(() => undefined);
  if (useChatInputStore.getState().drafts[id]?.pendingBindingSend?.phase !== draft.pendingBindingSend.phase) return;
  if (result?.phase === "CANCELLED") {
    restore(id);
    return "cancelled";
  }
  const cancelling = draft.pendingBindingSend.phase === "cancelling" || draft.pendingBindingSend.phase === "cancel_unknown";
  if (cancelling && result?.phase !== "APPLIED" && result?.phase !== "UNCONFIRMED") {
    // Admission alone cannot settle a withdrawal while a worker is preparing the request.
    setPhase(id, "cancel_unknown");
    return "unknown";
  }
  if (result?.accepted) {
    useChatInputStore.getState().clearDraft(id);
    onAccepted?.(result.messageId, undefined, result.phase);
    toast.info(i18n.t(cancelling ? "input:workspace.cancel_unconfirmed" : "tavern:scripts.alreadyReceived"));
    return "accepted";
  }
  setPhase(id, cancelling ? "cancel_unknown" : "unknown");
  return "unknown";
}

// On reload there is no live binding callback. Never replay a possibly accepted request.
export function recoverPendingSends() {
  for (const [id, draft] of Object.entries(useChatInputStore.getState().drafts)) {
    if (!draft.pendingBindingSend || live.has(id)) continue;
    if (draft.pendingBindingSend.phase === "waiting") restore(id, "reopened");
    else void checkPendingSend(id);
  }
}

export async function cancelWaitingSend(conversation: string, operation: string, runId?: string) {
  const result = await api.delete<{ cancelled: boolean }>(`conversations/${conversation}/send-receipt/${operation}`, {
    retry: 0, searchParams: runId ? { expectedRunId: runId } : undefined,
  });
  return result.cancelled;
}

export async function cancelPendingSend(id: string, runId?: string) {
  const draft = useChatInputStore.getState().drafts[id];
  const pending = draft?.pendingBindingSend;
  if (!pending || pending.phase === "cancelling") return;
  if (pending.phase === "waiting") {
    restore(id);
    return;
  }
  setPhase(id, "cancelling");
  const { conversation, operation } = draft.webAttempt!;
  const cancelled = await cancelWaitingSend(conversation, operation, runId).catch(() => undefined);
  if (cancelled) restore(id);
  else await checkPendingSend(id);
}

export function submitWorkspaceSend(
  owner: string,
  submitted: Draft,
  target: WorkspaceTarget,
  binding: Binding,
  answer: boolean,
  post: (target: WorkspaceTarget) => Promise<{ status: string; messageId?: string; queueRunId?: string }>,
  onAccepted?: (messageId?: string, queueRunId?: string, phase?: string) => void,
) {
  const attempt = submitted.webAttempt!;
  const id = "pending:" + attempt.operation;
  const session = webLoginGeneration;
  const previous = sends.get(attempt.conversation);
  const pending = () => useChatInputStore.getState().drafts[id]?.pendingBindingSend;
  live.add(id);
  // Transfer ownership in one IndexedDB transaction. A second identical sentence is a new draft.
  useChatInputStore.setState(state => {
    const drafts: Record<string, Draft> = { ...state.drafts, [id]: {
      ...submitted,
      history: answer ? submitted.history : undefined,
      pendingBindingSend: {
        owner, bindingOperation: binding?.operation, workspaceId: binding ? binding.workspaceId : target.workspaceId,
        target, answer, phase: "waiting" as const, anchor: state.readingPositions[owner],
      },
    } };
    // Send-only material is not the question the user selected earlier messages for.
    if (!answer && submitted.history) drafts[owner] = { text: "", parts: [], history: submitted.history };
    else delete drafts[owner];
    const draftPositions = { ...state.draftPositions };
    delete draftPositions[owner];
    return { drafts, draftPositions };
  });
  const stored = draftWrite(id);
  const run = async () => {
    try {
      if (!await stored) throw new Error(i18n.t("page:companion.storageFailed"));
      await previous;
      if (!pending()) return false;
      const destination = binding ? await afterBinding(target, binding) : target;
      if (!pending()) return false;
      if (session !== webLoginGeneration) throw new Error(i18n.t("input:workspace.changed"));
      setPhase(id, "submitting", destination);
      if (!await draftWrite(id)) throw new Error(i18n.t("page:companion.storageFailed"));
      if (pending()?.phase !== "submitting") return false;
      if (session !== webLoginGeneration) throw new Error(i18n.t("input:workspace.changed"));
      let acceptedMessageId: string | undefined;
      let acceptedQueueRunId: string | undefined;
      try {
        const receipt = await post(destination);
        if (receipt.status === "cancelled") {
          restore(id);
          return false;
        }
        acceptedMessageId = receipt.messageId;
        acceptedQueueRunId = receipt.queueRunId;
      } catch (error) {
        if (pending()?.phase !== "submitting") return false;
        if (error instanceof ApiError && error.code > 0 && error.code < 500) throw error;
        return await checkPendingSend(id, onAccepted) === "accepted";
      }
      if (pending()?.phase !== "submitting") return false;
      useChatInputStore.getState().finishDraftSubmission(id, id, useChatInputStore.getState().drafts[id]);
      onAccepted?.(acceptedMessageId, acceptedQueueRunId);
      return true;
    } catch (error) {
      if (!pending()) return false;
      restore(id, error instanceof ApiError ? error.errorCode ?? "failed" : "failed");
      throw error;
    } finally {
      live.delete(id);
    }
  };
  const result = run();
  const done = result.then(() => {}, () => {});
  sends.set(attempt.conversation, done);
  void done.then(() => {
    if (sends.get(attempt.conversation) === done) sends.delete(attempt.conversation);
  });
  return result;
}
