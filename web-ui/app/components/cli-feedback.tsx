import * as React from "react";
import { useMutation, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { useStickToBottomContext } from "use-stick-to-bottom";
import { ModelPicker } from "./input/model-list";
import { saveModelSlot } from "./input/cli-catalog";
import { recoveryActions, recoveryBody, type CliFailure, type RecoveryAction, type RefineProgress } from "~/lib/cli-recovery";
import { cliPath, setCliTitleFailures, type CliStatus } from "~/lib/cli-models";
import api, { ApiError, sse } from "~/services/api";
import type { ModelChoice } from "@overlay/types/settings";

interface Feedback {
  id: string | null;
  errors: CliFailure[];
  progress: RefineProgress | null;
}

export function useCliFeedback(id: string | null) {
  const [state, setState] = React.useState<Feedback>({ id: null, errors: [], progress: null });
  React.useEffect(() => {
    setState({ id, errors: [], progress: null });
    if (!id) return;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    let delay = 1000;
    let denied = false;
    function connect() {
      void sse<CliFailure[] | RefineProgress | string[] | null>(`conversations/${id}/cli/stream`, {
        onMessage: ({ event, data }) => {
          if (controller.signal.aborted) return;
          delay = 1000;
          if (event === "cli_errors" && Array.isArray(data)) setState(s => ({ ...s, errors: data as CliFailure[] }));
          if (event === "cli_title_failures" && Array.isArray(data)) setCliTitleFailures(data as string[]);
          if (event === "qubagu_progress" && !Array.isArray(data)) setState(s => ({ ...s, progress: data }));
        },
        onError: e => { denied = e instanceof ApiError && [401, 403, 404].includes(e.code); },
        onClose: () => {
          if (controller.signal.aborted || denied) return;
          timer = setTimeout(connect, delay);
          delay = Math.min(delay * 2, 15_000);
        },
      }, { signal: controller.signal });
    }
    connect();
    return () => { controller.abort(); clearTimeout(timer); };
  }, [id]);
  return state.id === id ? state : { id, errors: [], progress: null };
}

export function CliQueue({ id }: { id: string }) {
  const { t } = useTranslation("cli");
  const { data, refetch } = useQuery({
    queryKey: [cliPath, "queue", id],
    queryFn: ({ signal }) => api.get<CliStatus>(cliPath + "/status", { signal, retry: 0 }),
    refetchInterval: 1000,
    retry: false,
    gcTime: 0,
  });
  const queue = data?.queue;
  const task = queue?.find(item => item.owner === id && !item.background && item.stage !== "RUNNING");
  const [visible, setVisible] = React.useState<string>();
  const key = task && task.id + task.stage;
  React.useEffect(() => {
    if (!key) { setVisible(undefined); return; }
    const timer = setTimeout(() => setVisible(key), 1000);
    return () => clearTimeout(timer);
  }, [key]);
  const preempt = useMutation({
    mutationFn: (taskId: string) => api.post(cliPath + "/preempt/" + taskId),
    onSuccess: () => void refetch(),
    onError: error => toast.error(error.message),
  });
  if (!task || key !== visible) return null;
  return <div className="mx-auto flex max-w-3xl items-center gap-2 px-4 py-1 text-xs text-muted-foreground" role="status">
    {t(task.stage === "WAITING" ? "waiting" : "waking")}
    {task.stage === "WAITING" && queue?.some(q => q.background && q.stage !== "WAITING") &&
      <button type="button" className="text-primary" disabled={preempt.isPending} onClick={() => preempt.mutate(task.id)}>{t("preempt")}</button>}
  </div>;
}

export async function skipRefine(id: string) {
  await api.post(`conversations/${id}/cli/skip-qubagu-refine`);
}

export function RefineStatus({ id, progress }: { id: string; progress: RefineProgress }) {
  const { t } = useTranslation("cli");
  const active = progress.active !== false;
  const action = useMutation({
    mutationFn: () => active ? skipRefine(id) :
      api.post("qubagu/messages", { action: "refine", messageId: progress.messageId, conversationId: id }, { timeout: false }),
    onError: error => toast.error(error.message),
  });
  if (!active && !progress.notice) return null;
  return <div role="status" className="flex flex-wrap items-center gap-2 py-1 text-xs text-muted-foreground">
    {active ? t("refining", { ...progress }) : progress.notice && t(progress.notice, { defaultValue: progress.notice })}
    <button type="button" className="text-primary" disabled={action.isPending} onClick={() => action.mutate()}>
      {t(active ? "skip" : "continueRefine")}</button>
  </div>;
}

// Text replacements can move paragraphs inside a long response. Preserve the first visible paragraph while reading.
export function RefineAnchor({ messageId, version }: { messageId: string; version: unknown }) {
  const { scrollRef, stopScroll } = useStickToBottomContext();
  const anchor = React.useRef<{ index: number; top: number } | null>(null);
  React.useLayoutEffect(() => {
    const viewport = scrollRef.current;
    const message = document.getElementById(messageId);
    if (!viewport || !message) return;
    const paragraphs = message.querySelectorAll("p, pre, li, blockquote");
    const saved = anchor.current;
    if (saved && paragraphs[saved.index]) {
      stopScroll();
      viewport.scrollTop += paragraphs[saved.index].getBoundingClientRect().top - saved.top;
    }
    const remember = () => {
      anchor.current = null;
      if (viewport.scrollHeight - viewport.clientHeight - viewport.scrollTop < 4) return;
      const top = viewport.getBoundingClientRect().top;
      for (let i = 0; i < paragraphs.length; i++) {
        const rect = paragraphs[i].getBoundingClientRect();
        if (rect.bottom > top) {
          if (rect.top < viewport.getBoundingClientRect().bottom) anchor.current = { index: i, top: rect.top };
          break;
        }
      }
    };
    remember();
    viewport.addEventListener("scroll", remember, { passive: true });
    return () => viewport.removeEventListener("scroll", remember);
  }, [messageId, version, scrollRef, stopScroll]);
  return null;
}

export function CliRecovery({ id, messageId, error, assistantId, choice, pure, onPure, onDismiss, busy }: {
  id: string; messageId: string; error: CliFailure; assistantId: string; choice: ModelChoice;
  pure: boolean; onPure: () => void; onDismiss: () => void; busy: boolean;
}) {
  const { t } = useTranslation("cli");
  const retry = useMutation({
    mutationFn: async ({ action, selected }: { action: RecoveryAction; selected?: ModelChoice }) => {
      if (action === "summarize") return api.post(`conversations/${id}/compress/retry`);
      if (action === "switch" && selected) await saveModelSlot("assistant", selected, assistantId);
      await api.post(`conversations/${id}/cli/regenerate`,
        recoveryBody(messageId, action === "switch" ? "retry" : action, action !== "switch" && pure, selected));
      if (action === "pure") onPure();
    },
    onError: e => toast.error(e.message),
  });
  const disabled = busy || retry.isPending;
  return <div role="alert" className="mx-auto mb-1 max-w-3xl space-y-1 rounded-md bg-muted px-3 py-2 text-sm">
    <div className="flex gap-2"><span className="flex-1">
      {t(error.code, { count: error.toolCount ?? 0, actual: Math.ceil((error.actualBytes ?? 0) / 1024),
        limit: Math.floor((error.limitBytes ?? 0) / 1024) })}
      {error.code === "CLI_OCR_FAILED" && " · " + error.message}
    </span>
      <button type="button" onClick={onDismiss} aria-label={t("dismiss")}>×</button>
    </div>
    {error.message && error.code !== "CLI_OCR_FAILED" && <details className="break-words text-xs text-muted-foreground">
      <summary className="cursor-pointer">{t("details")}</summary>{error.message}
    </details>}
    <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-primary">
      {recoveryActions(error).map(action => action === "switch" || action === "vision"
        ? <ModelPicker key={action} disabled={disabled} choice={action === "vision" ? {} : choice}
            need={action === "vision" ? "vision" : undefined} trigger={t(action === "vision" ? "ocrSwitch" : action)} className="px-0 text-xs text-primary"
            onChange={selected => retry.mutate({ action, selected })} />
        : <button key={action} type="button" disabled={disabled} className="py-1.5 disabled:opacity-50"
            onClick={() => retry.mutate({ action })}>{t(action)}</button>)}
    </div>
  </div>;
}
