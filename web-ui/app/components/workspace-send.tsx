import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { workspaceApi, workspaceQueryKeys } from "@overlay/lib/workspace";
import { useChatInputStore } from "~/stores";
import { cancelPendingSend, checkPendingSend } from "~/lib/workspace-send";
import type { ConversationDto, MessageQueueDto, WorkspaceTarget } from "~/types";
import { Button } from "./ui/button";

export function continueWorkspaceKey(before?: WorkspaceTarget | null, target?: WorkspaceTarget) {
  if (target?.workspaceId === null) return "input:workspace.continue_unbound";
  return before && target && before.workspaceId !== target.workspaceId
    ? "input:workspace.continue_here" : "input:workspace.continue_confirm";
}

export function WorkspaceDestination({ before, target }: {
  before?: WorkspaceTarget | null;
  target: WorkspaceTarget;
}) {
  const { t } = useTranslation("input");
  const { data } = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: workspaceApi.list,
    staleTime: 30_000,
    retry: false,
    enabled: !!target.workspaceId || !!before?.workspaceId,
  });
  function label(value: WorkspaceTarget) {
    if (!value.workspaceId) {
      return value.locked ? t("workspace.chat_unbound") : t("workspace.unbound");
    }
    const baseName = data?.find(item => item.id === value.workspaceId)?.name ?? value.workspaceId;
    const extraCount = value.extraWorkspaceIds?.length ?? 0;
    const name = extraCount > 0 ? `${baseName} +${extraCount}` : baseName;
    return [name, value.workspaceCwd ?? "/workspace", value.workspaceCwd && value.workspaceCwdScoped
      ? t("workspace.scoped") : t("workspace.all_folders")].join(" · ");
  }
  return (
    <span className="min-w-0 text-xs leading-relaxed wrap-anywhere">
      {before !== undefined
        ? t("workspace.redirect", { before: before ? label(before) : t("workspace.unknown_origin"), now: label(target) })
        : target.workspaceId ? t("workspace.destination", { name: label(target) }) : t("workspace.no_workspace")}
    </span>
  );
}

export function WorkspaceSends({ owner, target, status, onReview, retryFork, wait }: {
  owner: string;
  target?: WorkspaceTarget;
  status?: ConversationDto["historyStatus"];
  onReview: () => void;
  retryFork?: () => Promise<unknown>;
  wait?: MessageQueueDto["wait"];
}) {
  const { t } = useTranslation("input");
  const drafts = useChatInputStore(state => state.drafts);
  const history = drafts[owner]?.history;
  const [reconnecting, setReconnecting] = React.useState(false);
  const notice = drafts[owner]?.workspaceNotice;
  const pending = Object.entries(drafts).filter(([, draft]) => draft.pendingBindingSend?.owner === owner);
  const { data } = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: workspaceApi.list,
    staleTime: 30_000,
    retry: false,
    enabled: !!notice?.requested || pending.some(([, draft]) => !!draft.pendingBindingSend?.workspaceId),
  });
  const needsReview = status && status !== "CONNECTED";
  const previous = React.useRef({ owner, status });
  React.useEffect(() => {
    if (previous.current.owner === owner && previous.current.status !== "CONNECTED" && status === "CONNECTED") {
      toast.info(t("workspace.history.CONNECTED"));
    }
    previous.current = { owner, status };
  }, [owner, status, t]);
  if (!pending.length && !needsReview && !history && !notice) return null;
  return (
    <div className="mx-auto max-h-[30dvh] w-full max-w-3xl overflow-y-auto px-4 text-xs" aria-live="polite">
      {notice && <div className="flex flex-wrap items-center gap-1 py-1">
        <span className="min-w-36 flex-1">
          {t(notice.changed ? "workspace.redirected" : notice.requested ? "workspace.failed_wait" : "workspace.failed_unbind", {
            name: data?.find(item => item.id === notice.requested)?.name ?? notice.requested ?? t("workspace.unbound"),
          })} {target && <WorkspaceDestination target={target} />}
        </span>
        <Button size="sm" variant="outline" onClick={() => useChatInputStore.setState(({ drafts }) => ({
          drafts: { ...drafts, [owner]: { ...drafts[owner], workspaceNotice: undefined } },
        }))}>{t("workspace.edit")}</Button>
      </div>}
      {pending.map(([id, draft]) => {
        const { phase, workspaceId, bindingOperation, answer } = draft.pendingBindingSend!;
        const name = data?.find(item => item.id === workspaceId)?.name ?? workspaceId;
        return (
          <div key={id} className="flex flex-wrap items-center gap-x-2 gap-y-1 py-1">
            <details className="min-w-36 flex-1">
              <summary className="cursor-pointer truncate">
                {!answer && <span className="block font-medium">{t("workspace.send_only")}</span>}
                {phase === "waiting" && bindingOperation
                  ? t(name ? "workspace.wait_binding" : "workspace.wait_unbind", { name })
                  : t(`workspace.send_${phase}`)}
                {" · "}{draft.text.slice(0, 70) || t("workspace.files", { count: draft.parts.length })}
              </summary>
              <p className="my-1 select-text whitespace-pre-wrap wrap-anywhere">{draft.text}</p>
              {draft.parts.map((part, index) => <div key={index}>{part.type === "document" ? part.fileName :
                t("common:chat_core.tavern_scripts_recover_part", { number: index + 1 })}</div>)}
            </details>
            {(phase === "unknown" || phase === "cancel_unknown") && (
              <Button size="sm" variant="outline" onClick={() => void checkPendingSend(id)}>
                {t("workspace.check_receipt")}
              </Button>
            )}
            <Button size="sm" variant="outline" disabled={phase === "cancelling"}
              onClick={() => void cancelPendingSend(id, wait?.operationId && wait.operationId === draft.webAttempt?.operation
                ? wait.runId ?? undefined : undefined)}>
              {t("workspace.cancel")}
            </Button>
          </div>
        );
      })}
      {(history || needsReview) && (
        <div className="flex flex-wrap items-center gap-x-2 gap-y-1 py-1">
          <span className="min-w-36 flex-1">
            {history ? t(history.review ? history.choice ? "workspace.review" : "workspace.history.NEEDS_CHOICE"
              : history.choice?.mode === "SELECTED"
              ? "workspace.next_selected" : "workspace.next_current") : t(`workspace.history.${status}`)}
          </span>
          {retryFork && <Button size="sm" variant="outline" disabled={reconnecting} onClick={async () => {
            setReconnecting(true);
            try { await retryFork(); }
            catch { toast.error(t("workspace.fork_retry_failed")); }
            finally { setReconnecting(false); }
          }}>{t("workspace.fork_retry")}</Button>}
          {target && (retryFork || status !== "WAITING_SOURCE") && (
            <Button size="sm" variant="outline" onClick={onReview}>{t(retryFork ? "workspace.fork_local" : "workspace.reconnect")}</Button>
          )}
          {history && (
            <Button size="sm" variant="outline" onClick={() => useChatInputStore.setState(({ drafts }) => ({
              drafts: { ...drafts, [owner]: { ...drafts[owner], history: undefined } },
            }))}>{t("workspace.remove")}</Button>
          )}
        </div>
      )}
    </div>
  );
}
