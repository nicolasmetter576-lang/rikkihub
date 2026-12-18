import * as React from "react";

import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Lock, MoreHorizontal } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuTrigger } from "~/components/ui/dropdown-menu";
import type { MessageNodeDto } from "~/types";
import { BookNoticeActions, WorkspaceBookHistory } from "@overlay/components/workspace/workspace-book-history";
import { WorkspaceBookReview } from "@overlay/components/workspace/workspace-book-review";
import {
  bookApi,
  bookLocksQueryKey,
  bookTurnsQueryKey,
  dismissedNotices,
  turnCards,
  type BookTurnSummary,
  type LockNotice,
  type TurnCard,
} from "@overlay/lib/book";

/** 比较页能直接“放回”的提醒（只提醒、没自动放回的）。 */
const COMPARE_KINDS = new Set(["changed", "not_restored"]);

export function useConversationLockCards(
  workspaceId: string | null | undefined,
  conversationId: string | null,
  nodes: readonly MessageNodeDto[],
  generating: boolean,
) {
  const queryClient = useQueryClient();
  const replies = React.useMemo(() => {
    const ids = new Set<string>();
    if (workspaceId && conversationId) {
      for (const node of nodes) {
        const message = node.messages[node.selectIndex] ?? node.messages[0];
        if (message?.role === "ASSISTANT") ids.add(message.id);
      }
    }
    return ids;
  }, [workspaceId, conversationId, nodes]);
  const enabled = replies.size > 0;
  const { data: locks, refetch: refetchLocks } = useQuery({
    queryKey: bookLocksQueryKey(workspaceId ?? ""),
    queryFn: ({ queryKey: [, workspace] }) => bookApi.locks(workspace),
    enabled,
    retry: false,
  });
  const { data: turns, refetch: refetchTurns } = useQuery({
    queryKey: bookTurnsQueryKey(workspaceId ?? "", workspaceId && conversationId ? conversationId : ""),
    queryFn: ({ queryKey: [, workspace, , , chat] }) => bookApi.turns(workspace, chat),
    enabled,
    retry: false,
  });
  const previous = React.useRef({ workspaceId, conversationId, replies, generating });
  const timer = React.useRef<number | undefined>(undefined);
  React.useEffect(() => () => window.clearTimeout(timer.current), [workspaceId, conversationId, enabled, generating]);
  React.useEffect(() => {
    const last = previous.current;
    previous.current = { workspaceId, conversationId, replies, generating };
    if (!workspaceId || !conversationId || !replies.size || !last.replies.size || last.workspaceId !== workspaceId) return;
    if (last.conversationId !== conversationId) {
      void refetchLocks({ cancelRefetch: false });
      return;
    }
    if (last.generating && !generating) {
      // 生成结束后收尾是异步的。每个对话立即取一次，两秒后再取一次。
      const refresh = () => {
        void queryClient.invalidateQueries({ queryKey: bookTurnsQueryKey(workspaceId, conversationId) });
        void queryClient.invalidateQueries({ queryKey: bookLocksQueryKey(workspaceId) });
      };
      refresh();
      timer.current = window.setTimeout(refresh, 2000);
      return;
    }
    // 原来新回复或另一分支的卡片挂载时会重新取数，已有请求仍可共用。
    for (const id of replies) {
      if (last.replies.has(id)) continue;
      void refetchTurns({ cancelRefetch: false });
      void refetchLocks({ cancelRefetch: false });
      break;
    }
  }, [workspaceId, conversationId, generating, replies, queryClient, refetchLocks, refetchTurns]);
  const cards = React.useMemo(
    () => turnCards(turns?.turns ?? [], turns?.muted ?? false, nodes),
    [turns, nodes],
  );
  const notices = React.useMemo(() => {
    const groups = new Map<string, LockNotice[]>();
    for (const notice of locks?.notices ?? []) {
      if (notice.conversationId !== conversationId || notice.messageId == null) continue;
      const group = groups.get(notice.messageId);
      if (group) group.push(notice);
      else groups.set(notice.messageId, [notice]);
    }
    return groups;
  }, [locks?.notices, conversationId]);
  return { cards, notices };
}

/**
 * 对话内卡片：这条回复改了锁定的章节（放回了或没放回），以及这一轮改了哪些文件（逐处审阅）。两者合成一张卡：
 * 锁提醒在上，审阅行在下。按提醒和审阅记录渲染，不改消息内容，也不进分享和导出。
 */
export function ConversationLockCard({
  workspaceId,
  conversationId,
  card,
  reminders,
}: {
  workspaceId: string;
  conversationId: string;
  card?: TurnCard;
  reminders?: LockNotice[];
}) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const [history, setHistory] = React.useState<{ path: string; noticeId?: string } | null>(null);
  const [reviewing, setReviewing] = React.useState<BookTurnSummary | null>(null);
  const dismissed = reminders?.length ? dismissedNotices.read() : null;
  const notices = reminders?.filter((notice) => !dismissed?.has(notice.id)) ?? [];
  if (notices.length === 0 && !card) return null;
  const refreshTurns = () => void queryClient.invalidateQueries({ queryKey: bookTurnsQueryKey(workspaceId, conversationId) });
  const view = (notice: LockNotice) => setHistory({ path: notice.path, noticeId: COMPARE_KINDS.has(notice.kind) ? notice.id : undefined });
  const counts = (summary: BookTurnSummary) =>
    summary.deleted > 0 ? ` · ${t("book.turn.deleted_count", { count: summary.deleted })}` : "";
  return (
    <>
      {notices.length > 0 || card?.full ? (
        <div className="mt-1 space-y-1 rounded-xl border bg-muted/40 px-3 py-2 text-xs" data-testid="conversation-lock-card">
          {notices.map((notice) => (
            <div key={notice.id} className="flex flex-wrap items-center gap-2">
              <Lock className="size-3.5 text-primary" />
              <span className="min-w-0 flex-1">
                {t(`book.lock.notice_${notice.kind}`, { name: notice.path.split("/").pop() ?? notice.path })}
              </span>
              <BookNoticeActions workspaceId={workspaceId} notice={notice} />
              {notice.kind !== "deleted" ? (
                <Button size="sm" variant="ghost" className="h-6 px-2 text-xs" onClick={() => view(notice)}>
                  {t("book.lock.view")}
                </Button>
              ) : null}
            </div>
          ))}
          {notices.length > 0 ? <p className="text-muted-foreground">{t("book.lock.card_hint")}</p> : null}
          {card?.full ? (
            <div data-testid="book-turn-row">
              <div className="flex items-center gap-2">
                <span className="min-w-0 flex-1 text-sm">
                  {t("book.turn.card", { count: card.summary.files })}
                  {counts(card.summary)}
                </span>
                <Button size="sm" variant="ghost" className="h-7 px-2" onClick={() => setReviewing(card.summary)}>
                  {t("book.turn.review")}
                </Button>
                <DropdownMenu>
                  <DropdownMenuTrigger asChild>
                    <Button size="icon" variant="ghost" className="size-7" aria-label={t("book.turn.more")}>
                      <MoreHorizontal className="size-4" />
                    </Button>
                  </DropdownMenuTrigger>
                  <DropdownMenuContent align="end">
                    <DropdownMenuItem onSelect={() => void bookApi.muteTurns(workspaceId, conversationId, true).then(refreshTurns)}>
                      {t("book.turn.mute")}
                    </DropdownMenuItem>
                  </DropdownMenuContent>
                </DropdownMenu>
              </div>
              {card.summary.unattributed ? <p className="text-muted-foreground">{t(`book.turn.unattributed_${card.summary.unattributed}`)}</p> : null}
            </div>
          ) : null}
        </div>
      ) : null}
      {card && !card.full ? (
        <button
          type="button"
          className="mt-1 block px-3 py-1 text-left text-xs text-muted-foreground hover:underline"
          onClick={() => setReviewing(card.summary)}
          data-testid="book-turn-line"
        >
          {card.summary.status === "REVIEWED"
            ? t("book.turn.reviewed_summary", { count: card.summary.reverted })
            : `${t("book.turn.review_small")}${counts(card.summary)}`}
        </button>
      ) : null}
      {card?.sibling ? (
        <button
          type="button"
          className="mt-1 block px-3 py-1 text-left text-xs text-primary hover:underline"
          onClick={() => setReviewing(card.sibling)}
        >
          {t("book.turn.sibling")}
        </button>
      ) : null}
      {history ? (
        <WorkspaceBookHistory
          workspaceId={workspaceId}
          path={history.path}
          noticeId={history.noticeId}
          onClose={() => setHistory(null)}
          onChanged={() => void queryClient.invalidateQueries({ queryKey: bookLocksQueryKey(workspaceId) })}
        />
      ) : null}
      {reviewing ? (
        <WorkspaceBookReview
          workspaceId={workspaceId}
          conversationId={reviewing.conversationId}
          messageId={reviewing.messageId}
          onClose={() => {
            setReviewing(null);
            refreshTurns();
          }}
          onChanged={refreshTurns}
        />
      ) : null}
    </>
  );
}
