import * as React from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { v4 as uuid } from "uuid";
import { Button } from "~/components/ui/button";
import { extractErrorMessage } from "~/lib/error";
import api, { ApiError } from "~/services/api";
import { getPanelDraft, panelSession, setPanelDraft } from "~/hooks/use-panel-draft";
import type { ConversationDto, HistoryRef } from "~/types";

interface PendingFork {
  conversationId: string;
  messageId: string;
  operationId: string;
  expectedGeneration?: number;
  expectedPath: HistoryRef[];
  expectedPrefix: string;
}
type ForkResult = { conversationId: string };
const pendingKey = "conversation-forks";

export function useConversationFork(
  detail: ConversationDto | null,
  open: (id: string, nodeId?: string, messageId?: string) => void,
  refresh: () => void,
) {
  const { t } = useTranslation("page", { keyPrefix: "conversations.cli" });
  const visit = React.useRef(0);
  const busy = React.useRef(new Set<string>());
  const [problem, setProblem] = React.useState<{ attempt: PendingFork; text: string; retry: boolean } | null>(null);
  React.useLayoutEffect(() => {
    setProblem(null);
    return () => { visit.current++; };
  }, [detail?.id]);

  const resolve = React.useCallback(async (attempt: PendingFork, create: boolean) => {
    const { conversationId, ...request } = attempt;
    const key = request.operationId;
    if (busy.current.has(key)) return;
    busy.current.add(key);
    const from = visit.current;
    const path = `conversations/${conversationId}/fork`;
    const check = () => api.get<ForkResult>(`${path}/${request.operationId}`, { cache: "no-store", retry: 0 });
    const session = panelSession();
    const clear = () => setPanelDraft<PendingFork[]>(pendingKey, previous => {
      const next = previous?.filter(item => item.operationId !== key);
      return next?.length ? next : undefined;
    }, { persist: true, expectedSession: session });
    setProblem(current => current?.attempt.operationId === key ? null : current);
    let checking = !create;
    try {
      let result: ForkResult;
      if (create) {
        try {
          result = await api.post<ForkResult>(path, request, { retry: 0 });
        } catch (error) {
          if (error instanceof ApiError && ((error.code >= 400 && error.code < 500) || error.code === 507)) throw error;
          checking = true;
          result = await check();
        }
      } else result = await check();
      if (session !== panelSession()) return;
      clear();
      refresh();
      if (create && from === visit.current) open(result.conversationId);
      else toast.info(t("fork_saved"), {
        action: { label: t("fork_open"), onClick: () => open(result.conversationId) },
      });
    } catch (error) {
      if (session !== panelSession()) return;
      const code = error instanceof ApiError ? error.code : 0;
      const rejected = code === 409 || code === 410 || code === 400 || code === 507 || (code === 404 && !checking);
      const text = code === 410 ? t("fork_deleted") : code === 409 ? t("fork_changed")
        : code === 404 && !checking ? t("fork_version_gone")
        : rejected ? extractErrorMessage(error, t("fork_failed")) : t("fork_unknown");
      if (rejected) clear();
      if (from === visit.current) setProblem({ attempt, text, retry: !rejected });
      else toast.error(text);
    } finally {
      busy.current.delete(key);
    }
  }, [open, refresh, t]);

  React.useEffect(() => {
    const recover = () => {
      for (const attempt of getPanelDraft<PendingFork[]>(pendingKey, { persist: true }) ?? []) {
        void resolve(attempt, false);
      }
    };
    recover();
    window.addEventListener("online", recover);
    return () => window.removeEventListener("online", recover);
  }, [resolve]);

  const fork = React.useCallback(async (messageId: string) => {
    if (!detail) return;
    const index = detail.messages.findIndex(node => node.messages[node.selectIndex].id === messageId);
    const expectedPrefix = detail.messages[index]?.forkPrefix;
    const conversationId = detail.id;
    if (!expectedPrefix) {
      const from = visit.current;
      try {
        const result = await api.post<ForkResult>(`conversations/${conversationId}/fork`, { messageId }, { retry: 0 });
        refresh();
        if (from === visit.current) open(result.conversationId);
        else toast.info(t("fork_saved"), { action: { label: t("fork_open"), onClick: () => open(result.conversationId) } });
      } catch (error) {
        toast.error(extractErrorMessage(error, t("fork_failed")));
      }
      return;
    }
    const pending = getPanelDraft<PendingFork[]>(pendingKey)?.find(item =>
      item.expectedPrefix === expectedPrefix && item.conversationId === conversationId && item.messageId === messageId);
    if (pending) {
      await resolve(pending, false);
      return;
    }
    const pendingFork = {
      conversationId, messageId, operationId: uuid(), expectedPrefix, expectedGeneration: detail.generation,
      expectedPath: detail.messages.slice(0, index + 1).map(node => ({
        nodeId: node.id, messageId: node.messages[node.selectIndex].id,
      })),
    };
    setPanelDraft<PendingFork[]>(pendingKey, previous => [...(previous ?? []), pendingFork],
      { persist: true, expectedSession: panelSession() });
    await resolve(pendingFork, true);
  }, [detail, open, refresh, resolve, t]);

  const pending = problem?.attempt;
  const notice = problem && pending && pending.conversationId === detail?.id && (
    <div role="alert" className="flex flex-wrap items-center gap-2 px-4 py-1 text-xs">
      <span className="min-w-32 flex-1">{problem.text}</span>
      {problem.retry ? <>
        <Button size="xs" variant="outline" onClick={() => void resolve(pending, false)}>
          {t("input:workspace.check_receipt", { keyPrefix: "" })}
        </Button>
        <Button size="xs" variant="outline" onClick={() => void resolve(pending, true)}>{t("fork_retry")}</Button>
      </> : <Button size="xs" variant="outline" onClick={() => {
        const previous = pending.expectedPath.find((item, index) => {
          const node = detail.messages[index];
          return node?.id !== item.nodeId || node.messages[node.selectIndex].id !== item.messageId;
        }) ?? pending.expectedPath.at(-1)!;
        open(detail.id, previous.nodeId, previous.messageId);
        setProblem(null);
      }}>{t("fork_review")}</Button>}
      <Button size="xs" variant="ghost" onClick={() => setProblem(null)}>{t("common:actions.close", { keyPrefix: "" })}</Button>
    </div>
  );
  return { fork, notice };
}
