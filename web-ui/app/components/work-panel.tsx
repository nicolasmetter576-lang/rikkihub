import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { ArrowLeft, ArrowUpRight, BookOpen, ChevronRight, Clipboard, Download, FileText, ListTree, RefreshCw, Square, Undo2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { v4 as uuid } from "uuid";
import { ContextManager } from "~/components/context-manager";
import { SpecialistMemoryReviews } from "~/components/specialist-memory-reviews";
import type { CompanionController } from "~/hooks/use-companion";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import { SubagentToolCall } from "~/components/message/parts/tool-part";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Sheet, SheetContent, SheetHeader, SheetTitle } from "~/components/ui/sheet";
import { ReadingSurface } from "~/components/reading-surface";
import { Textarea } from "~/components/ui/textarea";
import { failedStage, readWorkVersion, retryLabel, taskRows, useStopPress, type WorkController, type WorkDeliveryItem, type WorkDetail, type WorkSupplementTarget, type WorkTab, type WorkTask, type WorkVersion, type WorkReview, type Resolution } from "~/hooks/use-work";
import { copyTextToClipboard } from "~/lib/clipboard";
import { extractMissingRanges, extractMissingSuffix, insertAtCursor, trackManualEdit, undoLastInsert, type DraftInsertUndo } from "~/lib/draft-insertion";
import { getAssistantDisplayName } from "~/lib/display";
import { panelPosition, restorePanelPosition } from "~/lib/panel-position";
import { cn } from "~/lib/utils";
import { attemptRecords, readWorkContext, readWorkEntry, readWorkLog } from "~/lib/work-records";
import { useSettingsStore } from "~/stores/settings";
import api, { ApiError } from "~/services/api";

type Chat = { id: string; title: string };
type RecipientChat = Chat & { recipient: { assistantId: string; generation: number; revision: number } };
const recipientKey = ({ id, recipient }: RecipientChat) =>
  [id, recipient.assistantId, recipient.generation, recipient.revision].join("/");
type MainDraftInsertMeta = { taskId: string; taskAttempt: number };
type PanelProps = {
  work: WorkController;
  onLocate?: (conversationId: string, nodeId: string, messageId: string) => void;
  chats: Chat[];
  companion?: CompanionController;
  onInsertMainDraft?: (conversationId: string, text: string, meta?: MainDraftInsertMeta) => boolean;
  onUndoMainDraft?: (conversationId: string) => boolean;
};
const selectClass = "h-8 min-w-0 max-w-full truncate rounded-md border bg-background px-2 text-sm";
const date = (time: number) => new Date(time).toLocaleString();
const short = (id: string) => id.slice(0, 8);

function useLabels(tasks: WorkTask[]) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const byId = new Map(tasks.map(task => [task.id, task]));
  const label = (task: WorkTask) => task.label || (task.role === "main" || task.role === "companion"
    ? t(task.role) : task.role);
  const name = (id: string) => {
    const task = byId.get(id);
    return task ? label(task) + " · " + short(id) : short(id);
  };
  return { t, label, name };
}

function TaskStatus({ task }: { task: WorkTask }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const problem = ["UNKNOWN", "FAILED", "INTERRUPTED"].includes(task.status);
  return <span className={cn("shrink-0 text-xs", problem ? "text-destructive" : "text-muted-foreground")}>
    {task.error === "WAITING_TOOL" || task.status === "PAUSED" && task.error === "AWAITING_APPROVAL"
      ? t("awaitingApproval") : task.pauseRequested ? t("pausing") : t(`status.${task.status}`)}
  </span>;
}

export function WorkToggle({ work }: { work: WorkController }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  if (!work.available) return null;
  return <Button type="button" variant="ghost" size="icon-sm" className="relative shrink-0"
    title={t("title")} aria-label={t("title")} aria-expanded={!!work.tab}
    onClick={() => work.open(work.conversationId ? "current" : work.live.length || work.activeError || work.offline ? "active" : "documents")}>
    <ListTree className="size-4" />
    {work.activeError || work.offline ? <span className="absolute top-0 right-0 text-xs text-destructive">!</span>
      : work.live.some(task => !task.deferred) && <span className="absolute top-0 right-0 size-2 rounded-full bg-primary" />}
  </Button>;
}

function WorkProblem({ error, message, retry, dismiss }: {
  error: unknown; message?: string; retry?: () => void; dismiss?: () => void;
}) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  return <div className="space-y-1 break-words text-xs text-destructive">
    <span role="alert">{message ?? t("readFailed")}</span>
    {retry && <Button size="xs" variant="link" onClick={retry}>{t("retryRead")}</Button>}
    {dismiss && <Button size="xs" variant="link" onClick={dismiss}>{t("dismiss")}</Button>}
    {error instanceof Error && <details className="select-text text-muted-foreground">
      <summary className="cursor-pointer">{t("reconnect.details")}</summary>
      <p className="whitespace-pre-wrap [overflow-wrap:anywhere]">
        {error instanceof ApiError ? [error.code, error.errorCode, error.message].filter(Boolean).join(" · ") : error.message}
      </p>
    </details>}
  </div>;
}

function StopButton({ task, work }: { task: WorkTask; work: WorkController }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const press = useStopPress(`${task.id}/${task.attempt}`, () => void work.control(task, "STOP"),
    task.actions.includes("STOP_TREE") ? () => void work.inspectTree(task) : undefined);
  const target = task.label || (task.role === "main" ? t("main") : t("companion"));
  return <Button type="button" size="sm" variant="ghost" disabled={work.pending} {...press}
    aria-label={t("actions.STOP") + " · " + target} className="max-w-[42%] text-destructive">
    <Square className="size-3" /><span className="truncate">{t("stopNamed", { name: target })}</span>
  </Button>;
}

export function WorkProgress({ work, composerStop }: { work: WorkController; composerStop?: boolean }) {
  const { label, t } = useLabels(work.here);
  const items = work.here.filter(task => task.role !== "main" || task.status !== "RUNNING" ||
    task.pauseRequested || task.error === "WAITING_TOOL" || task.questionId);
  if (!items.length) return null;
  const questions = items.filter(item => item.questionId);
  const task = questions[0] ?? items.find(item => item.error === "WAITING_TOOL" || item.error === "AWAITING_APPROVAL")
    ?? items.find(item => item.role === "main" && item.status === "SLEEPING") ?? items[0];
  const recipient = work.live.find(other => other.id === (task.questionTarget ?? task.parentId) && other.status !== "STOPPING");
  return <div className="mx-auto flex w-full max-w-3xl shrink-0 flex-wrap items-center gap-1 bg-background px-2 pb-1 text-xs">
    <button type="button" className="flex min-h-8 min-w-[min(11rem,100%)] flex-1 items-center gap-1 text-left"
      onClick={() => { if (questions.length > 1) work.open("questions"); else work.inspect(task); }}>
      <ListTree className="size-4 shrink-0" />
      {questions.length > 0 ? <span className="line-clamp-2">
        {questions.length > 1 ? t("openQuestions", { count: questions.length }) :
          label(task) + " · " + (recipient ? t("waitingOn", { name: label(recipient) }) : t("parentStopped"))}
      </span> : <><span className="min-w-0 truncate">{label(task)}</span><TaskStatus task={task} /></>}
      {work.here.length > 1 && <span className="shrink-0">{t("count", { count: work.here.length })}</span>}
      <ChevronRight className="size-3 shrink-0" />
    </button>
    {task.actions.includes("WAKE") && !task.questionId && <Button size="xs" variant="outline" disabled={work.pending}
      onClick={() => void work.control(task, "WAKE")}>{t("actions.WAKE")}</Button>}
    {task.actions.includes("STOP") && !(composerStop && task === work.main) && <StopButton key={task.id} work={work} task={task} />}
  </div>;
}

function TaskBrief({ task, work }: { task: WorkTask; work: WorkController }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const { data } = useQuery({
    queryKey: ["work", "brief", task.id, task.revision, task.questionId, task.recoveryEvidence],
    queryFn: ({ signal }) => api.get<{
      evidence?: string; request?: string; question?: string; saved: string[]; issues: number; draftBytes?: number;
    }>("work/tasks/" + task.id + "/brief", { signal, cache: "no-store" }),
    retry: false, gcTime: 0, refetchOnWindowFocus: false,
  });
  React.useLayoutEffect(() => {
    if (data?.evidence) work.observed.current.set(task.id, data.evidence);
  }, [task.id, work.observed, data?.evidence]);
  if (!data) return null;
  return <>
    {(data.question || data.request) && <span className="line-clamp-2 break-words text-sm">{data.question || data.request}</span>}
    {data.draftBytes != null && <span className="block text-xs">{t("draft")}</span>}
    {data.issues > 0 && <span className="block text-xs">{t("reviewPending", { count: data.issues })}</span>}
    {data.saved.map((label, index) => <span key={index} className="block truncate text-xs text-primary">{t("saved")} · {label}</span>)}
  </>;
}

function TaskList({ work, chats }: PanelProps) {
  const rows = work.tab === "questions" ? work.here.filter(task => task.questionId)
    : work.tab === "recovery" ? work.recovery : work.tab === "active" ? work.live : work.tasks;
  const { label, name, t } = useLabels(rows);
  const key = `work-list/${work.conversationId}/${work.tab}`;
  const [role = "", setRole] = usePanelDraft<string>(key);
  const [saved, savePosition] = usePanelDraft<ReturnType<typeof panelPosition>>(`${key}/${role}`);
  const position = React.useRef(saved);
  const list = React.useRef<HTMLDivElement>(null);
  const roles = new Map(rows.map(task => [task.role, label(task)]));
  const visible = taskRows(rows.filter(task => !role || role === task.role));
  const recovery = work.tab === "recovery";
  React.useLayoutEffect(() => {
    const body = list.current!;
    const viewport = body.parentElement!;
    position.current = saved;
    if (!saved) viewport.scrollTop = 0;
    const remember = () => {
      if (body.querySelector("[data-panel-row]")) position.current = panelPosition(viewport);
    };
    const resize = new ResizeObserver(() => {
      if (position.current) restorePanelPosition(viewport, position.current);
    });
    resize.observe(body);
    viewport.addEventListener("scroll", remember);
    return () => {
      resize.disconnect();
      viewport.removeEventListener("scroll", remember);
      if (position.current !== saved) savePosition(position.current);
    };
  }, [saved, savePosition]);
  React.useLayoutEffect(() => {
    if (!visible.length) return;
    const viewport = list.current!.parentElement!;
    if (position.current) restorePanelPosition(viewport, position.current);
    else position.current = panelPosition(viewport);
  }, [rows, role, visible.length]);
  return <div ref={list} className="space-y-2">
    {recovery && <p className="text-sm text-muted-foreground">{t("recoveryHint")}</p>}
    {(roles.size > 1 || role) && <select aria-label={t("filter")} className={selectClass} value={role}
      onChange={e => setRole(e.target.value || undefined)}>
      <option value="">{t("allRoles")}</option>
      {role && !roles.has(role) && <option value={role}>{role}</option>}
      {Array.from(roles, ([key, value]) => <option key={key} value={key}>{value} · {key}</option>)}
    </select>}
    <div className="divide-y">
      {visible.map(({ task, depth }) => <div key={task.id} data-panel-row={task.id} className="flex min-w-0 items-center gap-2 py-2"
        style={{ paddingInlineStart: Math.min(depth, 3) * 12 }}>
        <button type="button" className="min-w-0 flex-1 space-y-1 text-left hover:text-primary"
          onClick={() => {
            position.current = panelPosition(list.current!.parentElement!);
            work.setSelected(task);
          }}>
          <span className="flex items-center gap-2">
            <span className="flex-1 truncate text-sm font-medium">{label(task)}</span>
            <TaskStatus task={task} />
            <ChevronRight className="size-3 shrink-0" />
          </span>
          {!recovery && !task.questionId && <span className="block truncate text-xs text-muted-foreground">
            {task.parentId ? name(task.parentId) + " → " : ""}{short(task.id)} · {date(task.updatedAt)}
          </span>}
          {recovery && <time className="block text-xs text-muted-foreground">{date(task.updatedAt)}</time>}
          {task.conversationId !== work.conversationId && chats.find(chat => chat.id === task.conversationId)?.title && (
            <span className="block truncate text-xs">{chats.find(chat => chat.id === task.conversationId)?.title}</span>
          )}
          {!!task.waitIds.length && <span className="block break-words text-xs">
            {t(task.waitAny ? "waitAny" : "waitAll")} · {task.waitIds.map(name).join(", ")}
          </span>}
          {task.questionId && <span className="block text-xs">{t("answerNeeded")}</span>}
          {(recovery || task.questionId) && <TaskBrief task={task} work={work} />}
          {task.resultId && <span className="block text-xs text-primary">{t("saved")}</span>}
          {task.draftId && !recovery && !task.questionId && <span className="block text-xs">{t("draft")}</span>}
          {!recovery && task.error && !["AWAITING_APPROVAL", "WAITING_TOOL"].includes(task.error) && <span className="line-clamp-2 break-words text-xs text-destructive">{task.error}</span>}
        </button>
        {recovery && task.actions.includes("RESUME") && <label className="flex shrink-0 items-center gap-2 py-2 text-xs">
          <input type="checkbox" disabled={work.pending} checked={work.chosen.some(item => item.id === task.id)}
            onChange={event => work.setChosen(event.target.checked
              ? [...work.chosen, task] : work.chosen.filter(item => item.id !== task.id))} />
          {t("actions.RESUME")}
        </label>}
      </div>)}
      {!visible.length && !(work.tab === "current" ? work.error : work.activeError || work.offline) &&
        <p className="py-4 text-sm text-muted-foreground" role="status">
        {t(work.tab === "current" && work.loading ? "loading" : role ? "emptyRole" : "empty")}
      </p>}
    </div>
    {recovery && <div className="sticky bottom-0 flex flex-wrap gap-2 bg-background py-2">
      <Button variant="outline" size="sm" disabled={work.pending} onClick={work.close}>{t("later")}</Button>
      {visible.some(({ task }) => task.actions.includes("RESUME")) &&
        <Button size="sm" disabled={work.pending || !work.chosen.length}
          onClick={() => void work.resumeSelected()}>{t("resumeSelected", { n: work.chosen.length })}</Button>}
    </div>}
  </div>;
}

const recordQuery = { retry: false, gcTime: 0, refetchOnWindowFocus: false, refetchOnReconnect: false };

function RecordedTool({ conversationId, entry }: {
  conversationId: string; entry: Awaited<ReturnType<typeof readWorkContext>>[number];
}) {
  const { t } = useTranslation("page");
  const [open, setOpen] = React.useState(false);
  const body = useQuery({
    ...recordQuery,
    queryKey: ["work-entry", conversationId, entry.sequence, entry.digest],
    enabled: open,
    queryFn: ({ signal }) => readWorkEntry(conversationId, entry, signal),
  });
  const title = entry.kind === "tool" ? (entry.source === "tools/call" ? "MCP" : "CLI") : entry.title;
  return <details className="space-y-1" onToggle={event => setOpen(event.currentTarget.open)}>
    <summary className="cursor-pointer py-1">{t(`context.kinds.${entry.kind}`)} · {title}</summary>
    {open && (body.isSuccess && !body.isFetching && body.data ? <SubagentToolCall {...body.data} defaultOpen /> :
      <p role="status">{t(body.isPending || body.isFetching ? "work.loading" : "work.recordUnavailable")}</p>)}
  </details>;
}

function ContextTools({ task, id }: { task: WorkTask; id: string }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const query = useQuery({
    ...recordQuery,
    queryKey: ["work-context", task.conversationId, task.role, id],
    queryFn: ({ signal }) => readWorkContext(task, id, signal),
  });
  if (!query.isSuccess || !query.data.length) {
    return <p role="status">{t(query.isPending ? "loading" : "recordUnavailable")}</p>;
  }
  return query.data.map(entry => <RecordedTool key={entry.sequence} conversationId={task.conversationId} entry={entry} />);
}

function WorkerLog({ id }: { id: string }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const query = useQuery({
    ...recordQuery,
    queryKey: ["work-log", id],
    queryFn: ({ signal }) => readWorkLog(id, signal),
  });
  if (!query.isSuccess || !query.data.length) {
    return <p role="status">{t(query.isPending ? "loading" : "recordUnavailable")}</p>;
  }
  return query.data.map((item, i) => "text" in item
    ? <p key={i} className="whitespace-pre-wrap [overflow-wrap:anywhere]">{item.text}</p>
    : <SubagentToolCall key={i} {...item} />);
}

function AttemptHistory({ task, attempt, all }: {
  task: WorkTask; attempt: WorkDetail["attempts"][number]; all: WorkDetail["operations"];
}) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const { operations, records } = attemptRecords(all, attempt.attempt);
  const [selected, setSelected] = React.useState<string>();
  return <>
    {operations.map((op, i) => <div key={i}>
      {date(op.createdAt)} · {op.name} · {t(`stage.${op.stage}`)}
      {op.error && <p className="text-destructive">{op.error}</p>}
    </div>)}
    {records.map(({ name, scope }, index) => {
      const key = `${name}/${scope}`;
      const expanded = key === selected;
      return <div key={key} className="space-y-1">
        <button type="button" className="flex min-h-8 items-center gap-1 text-primary hover:underline"
          aria-expanded={expanded} onClick={() => setSelected(expanded ? undefined : key)}>
          <ChevronRight className={cn("size-3", expanded && "rotate-90")} />
          {t(name === "CONTEXT" ? "contextTools" : "workerLog")}{records.length > 1 && ` · ${index + 1}`}
        </button>
        {expanded && <div key={attempt.finishedAt ?? "live"} className="space-y-2 rounded-md border p-2">
          {name === "CONTEXT" ? <ContextTools task={task} id={scope} /> : <WorkerLog id={scope} />}
        </div>}
      </div>;
    })}
    {!operations.length && !records.length && <p className="text-muted-foreground">{t("noOperations")}</p>}
  </>;
}

function ReviewSteps({ task, work, review, view }: {
  task: WorkTask; work: WorkController; review: WorkReview; view: (id: string) => void;
}) {
  const { t, label } = useLabels(work.tasks);
  const targets = Object.entries(review.recipients);
  const onlyMain = review.newTask && task.role === "main" && targets.length === 1 && targets[0][0].startsWith("main/")
    ? targets[0][0] : undefined;
  const [choices, setChoices] = React.useState<Record<string, Resolution>>({});
  const [version, setVersion] = React.useState(onlyMain && review.saved.length === 1 ? review.saved[0].id : undefined);
  const [picked, setRecipient] = React.useState<string>();
  const recipient = onlyMain ?? (picked && picked in review.recipients ? picked : undefined);
  const id = React.useRef(uuid());
  const canResolve = review.recordOnly || !task.questionId && task.resumeStatus !== "PAUSED" && task.resumeStatus !== "STOPPING" &&
    (task.status === "UNKNOWN" || !!review.saved.length || review.newTask || !!review.issues.length);
  const change = () => { id.current = uuid(); };
  const summaries = review.issues.map(issue => {
    const sender = issue.target || t("user");
    if (issue.kind === "RESULT") return t(issue.received ? "reconnect.resultProcessing" : "reconnect.resultPending",
      { sender, recipient: label(task) });
    if (issue.kind) return sender + " → " + label(task) + " · " + t("kind." + issue.kind);
    const contact = issue.contact && ["ask", "reply", "wake", "wait", "message", "status"].includes(issue.name);
    const action = issue.stableId && (["workspace_edit_file", "edit_file"].includes(issue.stableId)
      ? t("reconnect.edit") : ["workspace_write_file", "write_file"].includes(issue.stableId)
      ? t("reconnect.write") : ["workspace_shell", "bash", "run_command"].includes(issue.stableId)
      ? t("reconnect.command") : null);
    return [action, issue.target, contact ? t("contact." + issue.name) : null,
      issue.contact ? t("contactUnknown") : t("diagnosis.factText.UNCONFIRMED")].filter(Boolean).join(" · ");
  });
  return <section className="space-y-2 text-sm">
    {!review.recordOnly && <button type="button" className="w-full py-1 text-left" onClick={() => view(task.inputId)}>
      <strong className="text-xs text-primary">{t("input")}</strong>
      <span className="line-clamp-3 whitespace-pre-wrap">{review.request}</span>
    </button>}
    {review.saved.map(item => <div key={item.id} className="flex min-w-0 items-center gap-2">
      <button type="button" className="min-w-0 flex-1 py-1 text-left" onClick={() => view(item.id)}>
        <strong className="text-xs text-primary">{t("reconnect.resultBy", { sender: item.label })}</strong>
        <span className="line-clamp-3 whitespace-pre-wrap">{review.excerpts?.[item.id]}</span>
      </button>
      {canResolve && <Button size="sm" variant={version === item.id ? "default" : "outline"}
        aria-pressed={version === item.id} onClick={() => { change(); setVersion(version === item.id ? undefined : item.id); }}>
        {t("useResult")}
      </Button>}
    </div>)}
    {review.recordOnly && <p>{t("contact.hold_notice")}</p>}
    {summaries.length > 0 && <p>{summaries[0]}</p>}
    {summaries.length > 1 && <p className="text-xs text-muted-foreground">{t("reviewPending", { count: summaries.length })}</p>}
    {review.reason && <p>{t("reconnect.reason." + review.reason)}</p>}
    {canResolve && <>
      {review.newTask && !onlyMain && !!targets.length && <label className="block space-y-1">
        <span className="block">{t("continueNew")}</span>
        <select className={selectClass} value={recipient ?? ""} onChange={event => {
          change(); setRecipient(event.target.value);
        }}>
          <option value="" disabled>{t("chooseRecipient")}</option>
          {targets.map(([key, name]) => {
            const role = key.startsWith("main/") ? t("main") : t("companion");
            return <option key={key} value={key}>{role === name ? name : role + " · " + name}</option>;
          })}
        </select>
      </label>}
      {!!review.issues.length && <details open={review.recordOnly || undefined} className="space-y-2">
        <summary className="cursor-pointer text-primary">{t("reconnect.options")}</summary>
        {review.issues.map((issue, index) => <label key={issue.id} className="flex flex-wrap items-center gap-2">
          <span className="min-w-0 flex-1">{summaries[index]}
            {issue.preview && <span className="block whitespace-pre-wrap">{issue.preview}</span>}
            {issue.missingRequest && <span className="block text-xs text-destructive">{t("requestMissing")}</span>}
          </span>
          <select className={selectClass} value={choices[issue.id] ?? "HOLD"} onChange={event => {
            change(); setChoices({ ...choices, [issue.id]: event.target.value as Resolution });
          }}>
            <option value="HOLD">{t("holdStep")}</option>
            <option value="SKIP">{t("skipStep")}</option>
            <option value="ALREADY_DONE">{t("markStep")}</option>
            {issue.canRepeat && <option value="REPEAT">{t("repeatStep")}</option>}
          </select>
        </label>)}
      </details>}
      {onlyMain && review.recipients[onlyMain] !== t("main") && <p className="text-xs">{t("main")} · {review.recipients[onlyMain]}</p>}
      {(!review.newTask || !!recipient) && (!review.requireVersion || !!version) &&
        <Button key={recipient} size="sm" className="h-auto max-w-full whitespace-normal" disabled={work.pending ||
          (review.recordOnly && !Object.values(choices).some(choice => choice !== "HOLD"))}
          onClick={() => void work.resolve(task, review, choices, id.current, version, recipient)}>
          {t(review.recordOnly ? "recordReview" : onlyMain ? (version ? "reconnect.sendResult" : "reconnect.sendRequest") :
            version ? "continueResult" : "continueReviewed")}
        </Button>}
    </>}
  </section>;
}

interface ReplyDraft {
  text: string;
  question: string | null;
  id: string;
  start: number;
  end: number;
  insertUndos?: DraftInsertUndo[];
}

interface ReplyFormHandle {
  insertAtCursor: (entry: string) => boolean;
}

const ReplyForm = React.forwardRef<ReplyFormHandle, {
  work: WorkController; task: WorkTask; data?: WorkDetail; possible: boolean;
}>(function ReplyForm({ work, task, data, possible }, ref) {
  const { t, name } = useLabels(work.tasks);
  const key = "rikkihub/work/reply/" + task.id;
  const [draft, setDraft] = React.useState<ReplyDraft | null>(() => {
    try { return JSON.parse(localStorage.getItem(key) ?? "null"); } catch { return null; }
  });
  const field = React.useRef<HTMLTextAreaElement>(null);
  const restored = React.useRef(false);
  const pendingSelection = React.useRef<{ start: number; end: number } | null>(null);
  const original = draft ? draft.question : task.questionId;
  const question = data?.deliveries.find(event => event.id === original);
  const obsolete = !!draft && draft.question !== task.questionId;
  const body = useQuery({
    queryKey: ["work-question", question?.versionId], enabled: !!question?.versionId,
    queryFn: ({ signal }) => readWorkVersion(question!.versionId!, signal), retry: false, gcTime: 0, staleTime: Infinity,
  });
  const latest = useQuery({
    queryKey: ["work", "next-question", task.id, task.questionId],
    enabled: obsolete && !!task.questionId,
    queryFn: ({ signal }) => api.get<{ question: string }>("work/tasks/" + task.id + "/brief", { signal, cache: "no-store" }),
    retry: false, gcTime: 0,
  });
  React.useImperativeHandle(ref, () => ({
    insertAtCursor(entry: string) {
      if (!possible || obsolete || !entry) return false;
      const el = field.current;
      const currentText = draft?.text ?? "";
      const start = el ? el.selectionStart : (draft?.start ?? currentText.length);
      const end = el ? el.selectionEnd : (draft?.end ?? currentText.length);
      const direction = (el?.selectionDirection as "forward" | "backward" | "none" | undefined) ?? "none";
      const result = insertAtCursor(currentText, start, end, entry, draft?.insertUndos, direction);
      pendingSelection.current = { start: result.caret, end: result.caret };
      setDraft({
        text: result.text,
        question: draft ? draft.question : task.questionId,
        id: uuid(),
        start: result.caret,
        end: result.caret,
        insertUndos: result.undos,
      });
      toast.info(t("draftInsertedUnsent"));
      return true;
    },
  }), [draft, obsolete, possible, t, task.questionId]);
  React.useEffect(() => {
    try {
      if (draft) localStorage.setItem(key, JSON.stringify(draft));
      else localStorage.removeItem(key);
    } catch { toast.error(t("draftUnsaved")); }
    if (pendingSelection.current && field.current) {
      const { start, end } = pendingSelection.current;
      pendingSelection.current = null;
      field.current.focus();
      field.current.setSelectionRange(start, end);
      return;
    }
    if (!restored.current && field.current) {
      restored.current = true;
      if (draft) field.current.setSelectionRange(draft.start, draft.end);
    }
  }, [draft, key, t]);
  const waiting = work.tasks.filter(item => data?.deliveries.some(event =>
    event.id === item.questionId && event.targetId === task.id));
  if (!possible && !draft && !question && !waiting.length) return null;
  const canUndoInsert = Boolean(draft?.insertUndos?.length);
  const handleUndoInsert = () => {
    if (!draft?.insertUndos?.length) return;
    const caret = field.current ? field.current.selectionEnd : draft.end;
    const result = undoLastInsert(draft.text, caret, draft.insertUndos);
    if (!result) return;
    pendingSelection.current = { start: result.start, end: result.end };
    setDraft(result.text || result.undos.length ? {
      text: result.text,
      question: draft.question,
      id: uuid(),
      start: result.start,
      end: result.end,
      insertUndos: result.undos.length ? result.undos : undefined,
    } : null);
    toast.info(t("draftInsertUndone"));
  };
  return <form className="space-y-1" onSubmit={async e => {
    e.preventDefault();
    if (!draft || !possible || obsolete || !draft.text.trim()) return;
    if (await work.instruct(task, draft.text, draft.question, draft.id)) {
      setDraft(current => current?.id === draft.id ? null : current);
    }
  }}>
    {waiting.map(source => <Button type="button" key={source.id} variant="outline" size="sm" onClick={() => work.setSelected(source)}>
      {name(source.id)} · {t("answerNeeded")}
    </Button>)}
    {question && <div className="max-h-[28dvh] overflow-y-auto whitespace-pre-wrap text-sm">
      <div className="text-xs text-muted-foreground">
        {name(question.targetId)} · {t(`stage.${question.stage}`)}
      </div>
      {body.data?.text ?? t(body.isError ? "readFailed" : "loading")}
    </div>}
    {obsolete && <p className="text-xs text-destructive">{t("draftStale")}</p>}
    {canUndoInsert && <div className="flex justify-end">
      <Button type="button" size="xs" variant="ghost" data-testid="work-note-undo-insert" onClick={handleUndoInsert}>
        <Undo2 className="size-3" />{t("undoInsert")}
      </Button>
    </div>}
    {(possible || draft) && <div className="flex items-center gap-1">
      <Textarea ref={field} aria-label={t(original ? "answer" : "instruction")} className="min-h-14 max-h-28 min-w-0 flex-1"
      value={draft?.text ?? ""}
      placeholder={t("instructionHint")} onChange={e => {
        const el = e.currentTarget;
        const nextText = el.value;
        const nextUndos = draft ? trackManualEdit(draft.text, nextText, draft.insertUndos) : undefined;
        setDraft(nextText ? { text: nextText, question: draft ? draft.question : task.questionId,
          id: uuid(), start: el.selectionStart, end: el.selectionEnd, insertUndos: nextUndos } : null);
      }}
      onSelect={e => {
        const { selectionStart: start, selectionEnd: end } = e.currentTarget;
        setDraft(current => current && (current.start !== start || current.end !== end) ? { ...current, start, end } : current);
      }} />
      {possible && !obsolete && <Button size="sm" className="h-auto max-w-[42%] whitespace-normal"
        disabled={work.pending || !draft?.text.trim()}>
        {t(task.questionId ? "answer" : "instruction")}
      </Button>}
    </div>}
    {obsolete && latest.data?.question && <p className="line-clamp-3 break-words text-xs">{latest.data.question}</p>}
    {obsolete && draft && possible && <Button type="button" variant="outline" size="sm"
      disabled={!!task.questionId && !latest.data?.question}
      onClick={() => setDraft({ ...draft, question: task.questionId, id: uuid() })}>
      {t(task.questionId ? "useForQuestion" : "useForNote")}
    </Button>}
  </form>;
});

function deriveLegacyDeliveryItems(task: WorkTask, data: WorkDetail): WorkDeliveryItem[] {
  return data.deliveries
    .filter((event): event is typeof event & { versionId: string } => Boolean(event.versionId))
    .map((event) => {
      const submitted = event.stage === "DISCARDED" ? "discarded"
        : event.stage === "PENDING" || event.stage === "CLAIMED" ? "pending"
        : event.stage === "FAILED" && event.sentAt == null ? "failed"
        : event.coverage === "REFERENCE" ? "reference"
        : "submitted";
      // Never promote legacy FULL without structured evidence into verified model delivery.
      const delivered = event.coverage === "REFERENCE" ? "reference"
        : event.coverage === "UNAVAILABLE" ? "missing"
        : event.coverage === "PARTIAL" ? (event.sentBytes === 0 ? "missing" : "partial")
        : "unknown";
      const isAgy = task.backend.startsWith("AGY");
      const executed = event.stage === "PROCESSED" ? (isAgy ? "unknown" : "processed")
        : event.stage === "AWAKE" ? "running"
        : event.stage === "RECEIVED" ? "received"
        : event.stage === "SENT" ? "sent"
        : event.stage === "PENDING" || event.stage === "CLAIMED" ? "pending"
        : event.stage === "FAILED" ? "failed"
        : event.stage === "DISCARDED" ? "discarded"
        : "unknown";
      return {
        key: `legacy:${event.id}:${event.attempt ?? task.attempt}:${event.versionId}`,
        eventId: event.id,
        versionId: event.versionId,
        label: event.kind,
        attempt: event.attempt ?? task.attempt,
        kind: event.kind.toLowerCase(),
        incoming: event.targetId === task.id,
        senderId: event.senderId,
        targetId: event.targetId,
        submitted,
        delivered,
        executed,
        retainedBytes: delivered === "partial" ? event.sentBytes : delivered === "missing" ? 0 : null,
        totalBytes: event.sentBytes ?? 0,
        missingStartBytes: delivered === "missing" ? 0 : null,
        missingRanges: [],
        hasEvidence: false,
        discarded: event.stage === "DISCARDED",
      };
    });
}

function WorkDeliveryBreakdown({
  task,
  work,
  items,
  supplement,
  chats,
  view,
  onInsertTaskDraft,
  onInsertMainDraft,
  onUndoMainDraft,
}: {
  task: WorkTask;
  work: WorkController;
  items: WorkDeliveryItem[];
  supplement?: WorkSupplementTarget | null;
  chats: Chat[];
  view: (id: string) => void;
  onInsertTaskDraft: (entry: string) => boolean;
  onInsertMainDraft?: (conversationId: string, text: string, meta?: MainDraftInsertMeta) => boolean;
  onUndoMainDraft?: (conversationId: string) => boolean;
}) {
  const { t, name } = useLabels(work.tasks);
  const { t: common } = useTranslation("common");
  const active = React.useMemo(() => items.filter((item) => !item.discarded), [items]);
  const partialCount = active.filter((item) => item.delivered === "partial").length;
  const missingCount = active.filter((item) => item.delivered === "missing").length;
  const fullCount = active.filter((item) => item.delivered === "full").length;
  const unknownCount = active.filter((item) => item.delivered === "unknown").length;
  const hasGaps = partialCount > 0 || missingCount > 0;
  const supplementItems = React.useMemo(
    () => items.filter((item) => item.incoming && !item.discarded && (item.delivered === "partial" || item.delivered === "missing")),
    [items],
  );

  const [expanded, setExpanded] = React.useState(hasGaps);
  const [showBatchMissing, setShowBatchMissing] = React.useState(false);
  const [batchText, setBatchText] = React.useState<string | null>(null);
  const [batchLoading, setBatchLoading] = React.useState(false);
  const [openKey, setOpenKey] = React.useState<string | null>(null);
  const [itemTexts, setItemTexts] = React.useState<Record<string, string>>({});
  const [loadingKey, setLoadingKey] = React.useState<string | null>(null);
  const [mainUndoChatId, setMainUndoChatId] = React.useState<string | null>(null);

  React.useEffect(() => {
    setExpanded(hasGaps);
    setShowBatchMissing(false);
    setBatchText(null);
    setOpenKey(null);
  }, [task.id, task.attempt, hasGaps]);

  React.useEffect(() => {
    if (supplement?.mode !== "main_chat_draft") setMainUndoChatId(null);
  }, [supplement?.mode, supplement?.conversationId]);

  const loadItemMissing = React.useCallback(async (item: WorkDeliveryItem): Promise<string> => {
    const controller = new AbortController();
    const loaded = await readWorkVersion(item.versionId, controller.signal);
    if (item.delivered !== "partial") return loaded.text;
    if (item.totalBytes > 0 && new TextEncoder().encode(loaded.text).length !== item.totalBytes) {
      return loaded.text;
    }
    if (item.missingRanges && item.missingRanges.length > 0) {
      return extractMissingRanges(loaded.text, item.missingRanges);
    }
    if (item.missingStartBytes != null) {
      return extractMissingSuffix(loaded.text, item.missingStartBytes);
    }
    return loaded.text;
  }, []);

  const loadCombinedMissing = React.useCallback(async (): Promise<string> => {
    if (supplementItems.length === 1) return loadItemMissing(supplementItems[0]);
    const parts: string[] = [];
    for (const item of supplementItems) {
      const part = await loadItemMissing(item);
      if (part) parts.push(`${item.label}\n${part}`);
    }
    return parts.join("\n\n");
  }, [loadItemMissing, supplementItems]);

  const summaryText =
    partialCount > 0 && missingCount > 0
      ? t("deliverySummaryPartialMissing", { partial: partialCount, missing: missingCount })
      : partialCount > 0
        ? t("deliverySummaryPartial", { partial: partialCount })
        : missingCount > 0
          ? t("deliverySummaryMissing", { missing: missingCount })
          : unknownCount > 0 && fullCount === 0
            ? t("deliverySummaryUnverified", { count: active.length })
            : t("deliverySummaryItems", { count: active.length });

  const destinationChatTitle =
    supplement?.conversationTitle?.trim() ||
    chats.find((chat) => chat.id === (supplement?.conversationId ?? task.conversationId))?.title?.trim() ||
    common("conversation_sidebar.unnamed_conversation");

  const handleInsertMain = async (text: string) => {
    if (!supplement?.conversationId || !onInsertMainDraft) return;
    let verifiedTargetId = supplement.conversationId;
    try {
      const fresh = await api.get<WorkDetail>(`work/tasks/${task.id}`, { cache: "no-store", retry: 0 });
      const freshSupp = fresh.supplement;
      if (freshSupp) {
        if (freshSupp.mode !== "main_chat_draft" || !freshSupp.conversationId) {
          const msgKey =
            freshSupp.mode === "blocked_redirected" ? "supplementRedirected"
              : freshSupp.mode === "blocked_revoked" ? "supplementRevoked"
                : freshSupp.mode === "blocked_target_missing" ? "supplementTargetMissing"
                  : freshSupp.mode === "blocked_unconfirmed" ? "supplementUnconfirmed"
                    : "supplementUnavailable";
          toast.error(t(msgKey));
          return;
        }
        verifiedTargetId = freshSupp.conversationId;
      }
    } catch {
      toast.error(t("supplementUnavailable"));
      return;
    }
    if (onInsertMainDraft(verifiedTargetId, text, { taskId: task.id, taskAttempt: task.attempt })) {
      if (verifiedTargetId === work.conversationId) {
        setMainUndoChatId(verifiedTargetId);
      }
      toast.info(t("draftInsertedUnsent"));
    } else {
      toast.error(t("supplementUnavailable"));
    }
  };

  const submittedLabel = (value: string) => t(`submittedState.${value}`, { defaultValue: t("unknown") });
  const deliveredLabel = (item: WorkDeliveryItem) => {
    const base = t(`deliveredState.${item.delivered}`, { defaultValue: t("unknown") });
    if (item.delivered === "partial" && item.retainedBytes != null && item.totalBytes > 0) {
      return `${base} · ${item.retainedBytes.toLocaleString()} / ${item.totalBytes.toLocaleString()} B`;
    }
    if (!item.hasEvidence && item.delivered === "unknown") {
      return `${base} · ${t("legacyTag")}`;
    }
    return base;
  };
  const executedLabel = (value: string) => t(`executedState.${value}`, { defaultValue: t("unknown") });

  return (
    <section data-testid="work-delivery-breakdown" className="space-y-2 text-xs">
      <button
        type="button"
        aria-expanded={expanded}
        onClick={() => setExpanded((prev) => !prev)}
        className={cn(
          "flex w-full items-center justify-between gap-2 py-1 text-left text-sm font-medium",
          hasGaps ? "text-amber-700 dark:text-amber-300" : "text-primary",
        )}
      >
        <span className="min-w-0 flex-1 break-words">{summaryText}</span>
        <ChevronRight className={cn("size-3.5 shrink-0 transition-transform", expanded && "rotate-90")} />
      </button>

      {expanded && (
        <div className="space-y-2.5 border-y border-border/70 py-2">
          {items.map((item, index) => {
            const isOpen = openKey === item.key;
            const clip = itemTexts[item.key];
            const needsSupplement =
              item.incoming && !item.discarded && (item.delivered === "partial" || item.delivered === "missing");
            const direction = !item.incoming ? ` → ${name(item.targetId)}` : "";
            const dLabel = deliveredLabel(item);
            return (
              <div key={item.key} className="space-y-1">
                <div className="flex items-center justify-between gap-2">
                  <span className="min-w-0 flex-1 break-words text-sm font-medium">
                    {index + 1}  {item.label}{direction}
                  </span>
                  <span
                    className={cn(
                      "shrink-0 tabular-nums",
                      item.delivered === "full"
                        ? "text-emerald-700 dark:text-emerald-300"
                        : item.delivered === "partial" || item.delivered === "missing"
                          ? "text-amber-700 dark:text-amber-300"
                          : "text-muted-foreground",
                    )}
                  >
                    {dLabel}
                  </span>
                </div>
                <p className="text-muted-foreground">
                  {[
                    t("colSubmitted", { value: submittedLabel(item.submitted) }),
                    t("colDelivered", { value: dLabel }),
                    t("colExecuted", { value: executedLabel(item.executed) }),
                  ].join(" · ")}
                </p>
                <div className="flex flex-wrap items-center gap-1">
                  <Button
                    type="button"
                    size="xs"
                    variant="ghost"
                    onClick={async () => {
                      if (isOpen) {
                        setOpenKey(null);
                        return;
                      }
                      setOpenKey(item.key);
                      if (itemTexts[item.key] != null) return;
                      setLoadingKey(item.key);
                      try {
                        const text = await loadItemMissing(item);
                        setItemTexts((prev) => ({ ...prev, [item.key]: text }));
                      } catch {
                        toast.error(t("readFailed"));
                      } finally {
                        setLoadingKey((cur) => (cur === item.key ? null : cur));
                      }
                    }}
                  >
                    {t(
                      isOpen
                        ? "hideOriginal"
                        : item.delivered === "partial" &&
                            ((item.missingRanges && item.missingRanges.length > 0) || item.missingStartBytes != null)
                          ? "viewMissing"
                          : "body",
                    )}
                  </Button>
                  <Button type="button" size="xs" variant="ghost" onClick={() => view(item.versionId)}>
                    {t("openFullVersion")}
                  </Button>
                  {needsSupplement && supplement?.mode === "task_draft" && (
                    <Button
                      type="button"
                      size="xs"
                      variant="outline"
                      onClick={async () => {
                        try {
                          const text = itemTexts[item.key] ?? (await loadItemMissing(item));
                          if (text) onInsertTaskDraft(text);
                        } catch {
                          toast.error(t("readFailed"));
                        }
                      }}
                    >
                      {t("insertTaskDraft")}
                    </Button>
                  )}
                  {needsSupplement && supplement?.mode === "main_chat_draft" && onInsertMainDraft && (
                    <Button
                      type="button"
                      size="xs"
                      variant="outline"
                      onClick={async () => {
                        try {
                          const text = itemTexts[item.key] ?? (await loadItemMissing(item));
                          if (text) await handleInsertMain(text);
                        } catch {
                          toast.error(t("readFailed"));
                        }
                      }}
                    >
                      {t("insertMainDraft")}
                    </Button>
                  )}
                </div>
                {isOpen && (
                  loadingKey === item.key && clip == null ? (
                    <p role="status" className="text-muted-foreground">{t("loading")}</p>
                  ) : clip ? (
                    <div className="space-y-1">
                      <pre
                        tabIndex={0}
                        className="max-h-32 select-text overflow-auto rounded-md bg-muted/60 px-2.5 py-2 font-mono text-xs leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]"
                      >
                        {clip}
                      </pre>
                      <Button
                        type="button"
                        size="xs"
                        variant="ghost"
                        onClick={() =>
                          void copyTextToClipboard(clip).then(
                            () => toast.success(t("copied")),
                            () => toast.error(t("failed")),
                          )
                        }
                      >
                        <Clipboard className="size-3" />{t("copy")}
                      </Button>
                    </div>
                  ) : null
                )}
              </div>
            );
          })}

          {supplementItems.length > 0 && (
            <div className="space-y-1.5 pt-1">
              <div className="flex flex-wrap items-center gap-1.5">
                <Button
                  type="button"
                  size="xs"
                  variant="outline"
                  data-testid="work-view-missing"
                  onClick={async () => {
                    if (showBatchMissing) {
                      setShowBatchMissing(false);
                      return;
                    }
                    setShowBatchMissing(true);
                    if (batchText != null) return;
                    setBatchLoading(true);
                    try {
                      setBatchText(await loadCombinedMissing());
                    } catch {
                      toast.error(t("readFailed"));
                    } finally {
                      setBatchLoading(false);
                    }
                  }}
                >
                  {t(
                    showBatchMissing
                      ? "hideOriginal"
                      : supplementItems.every(
                            (item) =>
                              item.delivered === "missing" ||
                              (item.missingRanges && item.missingRanges.length > 0) ||
                              item.missingStartBytes != null,
                          )
                        ? "viewMissing"
                        : "body",
                  )}
                </Button>

                {supplement?.mode === "task_draft" && (
                  <Button
                    type="button"
                    size="xs"
                    variant="secondary"
                    data-testid="work-insert-missing"
                    onClick={async () => {
                      try {
                        const text = batchText ?? (await loadCombinedMissing());
                        setBatchText(text);
                        if (text) onInsertTaskDraft(text);
                      } catch {
                        toast.error(t("readFailed"));
                      }
                    }}
                  >
                    {t("insertTaskDraft")}
                  </Button>
                )}

                {supplement?.mode === "main_chat_draft" && onInsertMainDraft && (
                  <>
                    <Button
                      type="button"
                      size="xs"
                      variant="secondary"
                      data-testid="work-insert-missing"
                      onClick={async () => {
                        try {
                          const text = batchText ?? (await loadCombinedMissing());
                          setBatchText(text);
                          if (text) await handleInsertMain(text);
                        } catch {
                          toast.error(t("readFailed"));
                        }
                      }}
                    >
                      {t("insertMainDraft")}
                    </Button>
                    {mainUndoChatId && mainUndoChatId === supplement.conversationId && onUndoMainDraft && (
                      <Button
                        type="button"
                        size="xs"
                        variant="ghost"
                        data-testid="work-undo-main-insert"
                        onClick={() => {
                          if (onUndoMainDraft(mainUndoChatId)) {
                            setMainUndoChatId(null);
                            toast.info(t("draftInsertUndone"));
                          }
                        }}
                      >
                        <Undo2 className="size-3" />{t("undoInsert")}
                      </Button>
                    )}
                  </>
                )}
              </div>

              {showBatchMissing && (
                batchLoading && batchText == null ? (
                  <p role="status" className="text-muted-foreground">{t("loading")}</p>
                ) : batchText ? (
                  <div className="space-y-1">
                    <pre
                      tabIndex={0}
                      data-testid="work-missing-clip"
                      className="max-h-36 select-text overflow-auto rounded-md bg-muted/60 px-2.5 py-2 font-mono text-xs leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]"
                    >
                      {batchText}
                    </pre>
                    <Button
                      type="button"
                      size="xs"
                      variant="ghost"
                      onClick={() =>
                        void copyTextToClipboard(batchText).then(
                          () => toast.success(t("copied")),
                          () => toast.error(t("failed")),
                        )
                      }
                    >
                      <Clipboard className="size-3" />{t("copy")}
                    </Button>
                  </div>
                ) : null
              )}

              {supplement?.mode === "task_draft" && (
                <p className="text-muted-foreground">{t("supplementTaskHint")}</p>
              )}
              {supplement?.mode === "main_chat_draft" && (
                <p className="text-muted-foreground">{t("supplementMainHint", { title: destinationChatTitle })}</p>
              )}
              {supplement?.mode === "blocked_redirected" && (
                <p className="text-destructive">{t("supplementRedirected")}</p>
              )}
              {supplement?.mode === "blocked_revoked" && (
                <p className="text-destructive">{t("supplementRevoked")}</p>
              )}
              {supplement?.mode === "blocked_target_missing" && (
                <p className="text-destructive">{t("supplementTargetMissing")}</p>
              )}
              {supplement?.mode === "blocked_unconfirmed" && (
                <p className="text-destructive">{t("supplementUnconfirmed")}</p>
              )}
            </div>
          )}
        </div>
      )}
    </section>
  );
}

function TaskDetail({ work, task, chats, view, onInsertMainDraft, onUndoMainDraft }: {
  work: WorkController;
  task: WorkTask;
  chats: Chat[];
  view: (id: string) => void;
  onInsertMainDraft?: (conversationId: string, text: string, meta?: MainDraftInsertMeta) => boolean;
  onUndoMainDraft?: (conversationId: string) => boolean;
}) {
  const { t, name, label } = useLabels(work.tasks);
  const [context, setContext] = React.useState(false);
  const replyFormRef = React.useRef<ReplyFormHandle>(null);
  const detail = useQuery({
    queryKey: ["work", "detail", task.id],
    queryFn: ({ signal }) => api.get<WorkDetail>(`work/tasks/${task.id}`, { signal, cache: "no-store" }),
    retry: false, gcTime: 0,
  });
  const data = detail.isSuccess ? detail.data : undefined;
  const possible = task.actions.includes("STOP") && (!!task.questionId || !["INTERRUPTED", "UNKNOWN"].includes(task.status));
  const role = task.role === "main" || task.role === "companion" || task.role.startsWith("expert:") ? task.role : null;
  const diagnosis = data?.diagnosis?.attempt === task.attempt && data.diagnosis.revision === task.revision
    ? data.diagnosis : undefined;
  const retry = retryLabel(task, diagnosis);
  const [redirect, setRedirect] = React.useState<WorkTask>();
  const [joining, setJoining] = React.useState(false);
  const [offset, setOffset] = React.useState(0);
  const continuation = data?.operations.filter(item => item.name === "CONTINUATION" && item.scope).at(-1);
  const fragmentId = continuation ? (continuation.attempt === task.attempt ? continuation.scope : undefined)
    : data?.files.filter(file => file.label === "未合并的续写片段").at(-1)?.id;
  const draftId = task.draftId;
  const canJoin = !!draftId && !!fragmentId && task.role === "main" && task.backend.startsWith("AGY") &&
    ["FAILED", "INTERRUPTED", "STOPPED", "UNKNOWN"].includes(task.status);
  const pieces = useQuery({
    queryKey: ["work-join", draftId, fragmentId], enabled: canJoin && joining,
    queryFn: ({ signal }) => Promise.all([readWorkVersion(draftId!, signal), readWorkVersion(fragmentId!, signal)]),
    retry: false, gcTime: 0,
  });
  React.useEffect(() => { setJoining(false); setOffset(0); }, [task.id, task.attempt, draftId, fragmentId]);
  const backend = useSettingsStore(store => store.settings?.providers
    .flatMap(provider => provider.models).find(model => model.id === task.backend));
  const related = (id: string) => {
    const member = work.tasks.find(item => item.id === id);
    return <Button key={id} size="xs" variant="link" disabled={!member} className="max-w-full truncate px-1"
      onClick={() => work.setSelected(member)}>{name(id)}</Button>;
  };
  const deliveryItems = React.useMemo(() => {
    if (!data) return [];
    if (data.deliveryItems && data.deliveryItems.length > 0) return data.deliveryItems;
    return deriveLegacyDeliveryItems(task, data);
  }, [data, task]);
  const supplement = React.useMemo<WorkSupplementTarget | null>(() => {
    if (data?.supplement) return data.supplement;
    if (!data) return null;
    if (data.operations.some((op) => op.name === "REDIRECT" && op.stage === "PROCESSED") || data.review?.newTask) {
      return { mode: "blocked_redirected" };
    }
    if (diagnosis?.cause === "ACCESS" || data.review?.reason === "GRANT") {
      return { mode: "blocked_revoked" };
    }
    if (possible) return { mode: "task_draft" };
    if (["COMPLETED", "STOPPED", "FAILED", "STOPPING"].includes(task.status)) {
      return {
        mode: "main_chat_draft",
        conversationId: task.conversationId,
        conversationTitle: chats.find((chat) => chat.id === task.conversationId)?.title ?? "",
      };
    }
    return { mode: "blocked_unconfirmed" };
  }, [chats, data, diagnosis?.cause, possible, task.conversationId, task.status]);
  return <div className="space-y-3 break-words text-sm">
    <div className="flex items-center gap-2"><strong className="min-w-0 flex-1">{label(task)}</strong><TaskStatus task={task} /></div>
    <ReplyForm ref={replyFormRef} key={task.id} work={work} task={task} data={data} possible={possible} />
    {deliveryItems.length > 0 && (
      <WorkDeliveryBreakdown
        task={task}
        work={work}
        items={deliveryItems}
        supplement={supplement}
        chats={chats}
        view={view}
        onInsertTaskDraft={(entry) => replyFormRef.current?.insertAtCursor(entry) ?? false}
        onInsertMainDraft={onInsertMainDraft}
        onUndoMainDraft={onUndoMainDraft}
      />
    )}
    {data?.review && <ReviewSteps key={data.review.key + Object.keys(data.review.recipients).join()} task={task}
      work={work} review={data.review} view={view} />}
    <details className="space-y-1">
      <summary className="cursor-pointer text-xs text-muted-foreground">{t("reconnect.details")}</summary>
      <div className="select-text break-all text-xs text-muted-foreground">{task.role} · {task.id}</div>
      {data?.review?.draftBytes != null && <p className="select-text break-all text-xs">
        {t("draft")} · {data.review.draftBytes} B · {task.draftId}
      </p>}
      {data?.review?.issues.map(issue => <p key={issue.id} className="select-text break-all text-xs">
        #{issue.attempt} · {issue.name} · {issue.id} · {date(issue.at)} {issue.code}
        {issue.preview && <span className="block whitespace-pre-wrap">{issue.preview}</span>}
      </p>)}
      {data?.review?.saved.map(item => <p key={item.id} className="select-text break-all text-xs">
        {item.label} · v{item.version} · {item.bytes} B · {item.id}
      </p>)}
      <div className="break-all text-xs">{backend?.displayName || backend?.modelId || task.backend || t("unknown")} · {t("attempt", { n: task.attempt })}</div>
      <div className="text-xs text-muted-foreground">{date(task.createdAt)} → {date(task.updatedAt)}</div>
      {task.parentId && <p>{t("from")} {related(task.parentId)}
        {!task.controlParentId && <span className="text-xs">{t("detached")}</span>}</p>}
      {task.independent && <p>{t("independent")}</p>}
      {task.waitIds.length > 0 && <div>{t(task.waitAny ? "waitAny" : "waitAll")} {task.waitIds.map(related)}</div>}
      {task.questionId && <p>{t("answerNeeded")}</p>}
      {!task.autoWake && <p className="text-xs">{t("manualWake")}</p>}
      {diagnosis && <details className="space-y-1 text-xs">
        <summary className="cursor-pointer text-destructive">
          {t(`diagnosis.factText.${diagnosis.fact}`)} · {t("diagnosis.title")}
        </summary>
        <p className="text-muted-foreground">
          {date(diagnosis.evidenceAt)}{diagnosis.code ? ` · ${diagnosis.code}` : ""}
        </p>
        <strong>{t("diagnosis.cause")}</strong>
        <p>{t(`diagnosis.causeText.${diagnosis.cause}`)}</p>
        <strong>{t("diagnosis.next")}</strong>
        <p>{t(`diagnosis.nextText.${diagnosis.next}`)}</p>
      </details>}
    </details>
    <div className="flex flex-wrap gap-1.5">
      {(!data?.review || data.review.recordOnly) && <Button size="sm" variant="secondary" onClick={() => view(task.inputId)}>{t("input")}</Button>}
      {canJoin && <Button size="sm" variant="outline" onClick={() => setJoining(true)}>{t("joinFragment")}</Button>}
      {canJoin && joining && <Dialog open onOpenChange={setJoining}>
        <DialogContent className="max-h-[85dvh] overflow-y-auto">
          <DialogHeader>
            <DialogTitle>{t("joinFragment")}</DialogTitle>
            <DialogDescription>{t("joinPoint")}</DialogDescription>
          </DialogHeader>
          {pieces.isError && <WorkProblem error={pieces.error} retry={() => void pieces.refetch()} />}
          {work.failure && <WorkProblem {...work.failure} dismiss={work.clearFailure} />}
          {pieces.data && <>
            <Textarea className="min-h-44" readOnly value={pieces.data[1].text} aria-label={t("joinFragment")}
              onSelect={event => setOffset(event.currentTarget.selectionStart)} />
            <p className="whitespace-pre-wrap break-words">{pieces.data[0].text.slice(-160)}
              <strong>{pieces.data[1].text.slice(offset, offset + 160)}</strong></p>
          </>}
          <DialogFooter>
            <Button variant="outline" onClick={() => setJoining(false)}>{t("cancel")}</Button>
            <Button disabled={!pieces.data || work.pending} onClick={() => void work.execute(async () => {
              await api.post(`work/tasks/${task.id}/continue-text`, {
                operationId: uuid(), attempt: task.attempt, revision: task.revision, draftId, fragmentId, offset,
              }, { retry: 0, timeout: false });
              setJoining(false);
            })}>{t("joinContinue")}</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>}
      {diagnosis?.next === "REDIRECT" && <Button size="sm" variant="outline" onClick={() => setRedirect(task)}>{t("forward")}</Button>}
      {redirect && <VersionDialog work={work} id={redirect.draftId ?? redirect.inputId} redirect={redirect}
        view={() => setRedirect(undefined)} />}
      {task.draftId && <Button size="sm" variant="secondary" onClick={() => view(task.draftId!)}>{t("draft")}</Button>}
      {task.resultId && <Button size="sm" onClick={() => view(task.resultId!)}><FileText />{t("result")}</Button>}
      {role && <Button size="sm" variant="outline" onClick={() => setContext(true)}><BookOpen />{t("context")}</Button>}
    </div>
    {!!task.actions.length && <div className="space-y-1.5">
      <div className="flex flex-wrap gap-1.5">
        {task.actions.filter(action => action !== "RETRY" || retry).map(action => action === "STOP" ? <StopButton key={action} work={work} task={task} />
          : <Button key={action} variant="outline" size="sm" disabled={work.pending}
          className={action.startsWith("STOP") ? "text-destructive" : undefined}
          onClick={() => void work.control(task, action, undefined, diagnosis)}>
            {action === "RETRY" && retry ? t(retry) : t(`actions.${action}`)}
          </Button>)}
      </div>
      {task.actions.includes("PAUSE") && <p className="text-xs text-muted-foreground">{t("safePause")}</p>}
    </div>}
    {detail.isError && <WorkProblem error={detail.error} retry={() => void detail.refetch()} />}
    {detail.isPending && <p role="status">{t("loading")}</p>}
    {data && <details open={data.review ? undefined : true} className="space-y-3 text-xs select-text">
      <summary className="cursor-pointer font-medium">{t("communication")} · {t("timeline")}</summary>
      {!!data.files?.length && <section className="space-y-1">
        <strong>{t("fileVersions")}</strong>
        <p className="text-muted-foreground">{t("fileHint")}</p>
        {data.files.map(file => <button className="flex w-full min-w-0 items-center gap-2 py-1 text-left hover:text-primary"
          type="button" key={file.id} onClick={() => view(file.id)}>
          <FileText className="size-3.5 shrink-0" />
          <span className="min-w-0 flex-1 break-all">{file.label} · v{file.version}</span>
          <span className="shrink-0 text-muted-foreground">{file.bytes} B · {short(file.sha256)}</span>
        </button>)}
      </section>}
      {!!data.deliveries.length && <section className="space-y-2">
        <strong>{t("communication")}</strong>
        {data.deliveries.map(event => {
          const hasProof = deliveryItems.some(item => item.eventId === event.id && item.hasEvidence);
          const coverageText = !hasProof && event.coverage === "FULL"
            ? t("legacySubmittedOnly")
            : event.coverage === "PARTIAL" && event.sentBytes === 0
              ? t("coverage.UNAVAILABLE")
              : t(`coverage.${event.coverage}`);
          return <div key={event.id} className="space-y-1 border-l-2 pl-2">
          <p>{event.senderId ? name(event.senderId) : t("user")} → {name(event.targetId)} · {t(`kind.${event.kind}`)}</p>
          <p>{date(event.createdAt)} · {t(`stage.${event.stage}`)} · {t(event.wake ? "wakeRequested" : "quiet")}</p>
          {event.versionId && <div className="flex flex-wrap items-center gap-1">
            <Button size="xs" variant="secondary" onClick={() => view(event.versionId!)}>{t("body")}</Button>
            {coverageText}{(hasProof || event.coverage === "PARTIAL") && event.sentBytes != null && ` · ${event.sentBytes} B`}
          </div>}
          {failedStage(event) && <p className="text-destructive">{t(failedStage(event)!)}</p>}
          {event.error && <p className="text-destructive">{event.error}</p>}
          <details>
            <summary className="cursor-pointer text-muted-foreground">{t("evidence")}</summary>
            <p className="break-all">{event.id}</p>
            {event.questionId && <p>{t("question")} · {event.questionId}</p>}
            {(["sentAt", "receivedAt", "awakenedAt", "processedAt"] as const).map(field => <p key={field}>
              {t(field)} · {event[field] == null ? t("unknown") : date(event[field])}
            </p>)}
          </details>
        </div>;
        })}
      </section>}
      <section className="space-y-2">
        <strong>{t("timeline")}</strong>
        <p className="text-muted-foreground">{t("usageHint")}</p>
        {data.attempts.map(attempt => <div key={attempt.attempt} className="space-y-1 border-l-2 pl-2">
          <p>{t("attempt", { n: attempt.attempt })} · {t(`status.${attempt.status}`)}</p>
          <p>{date(attempt.startedAt)} {attempt.finishedAt && ` → ${date(attempt.finishedAt)} · ${((attempt.finishedAt - attempt.startedAt) / 1000).toFixed(1)}s`}</p>
          {(attempt.tokens != null || attempt.cost != null) && <p>
            {[attempt.tokens != null && `${attempt.tokens.toLocaleString()} tokens`,
              attempt.cost != null && `${attempt.cost} USD`].filter(Boolean).join(" · ")}
          </p>}
          {attempt.steps > 0 && <p>{t("steps", { n: attempt.steps })}</p>}
          {!!attempt.waitIds.length && <p>{t("depends")} · {attempt.waitIds.map(name).join(", ")}</p>}
          {attempt.error && <p className="text-destructive">{attempt.error}</p>}
          <AttemptHistory task={task} attempt={attempt} all={data.operations} />
        </div>)}
        {!data.attempts.length && <p className="text-muted-foreground">{t("noOperations")}</p>}
      </section>
    </details>}
    {context && role && <ContextManager conversationId={task.conversationId} target={{ tab: "records", anchor: task.anchor, role }}
      draft={[]} busy={work.live.some(other => other.conversationId === task.conversationId && other.status === "RUNNING")}
      close={() => setContext(false)} />}
  </div>;
}

function DocumentList({ work, view }: { work: WorkController; view: (id: string) => void }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const [limit, setLimit] = React.useState(!!work.conversationId);
  const id = limit ? work.conversationId : undefined;
  const query = useQuery({
    queryKey: ["work", "documents", id],
    queryFn: ({ signal }) => api.get<WorkVersion[]>(id ? `work/documents?conversationId=${id}` : "work/documents",
      { signal, cache: "no-store" }),
    retry: false, gcTime: 0,
  });
  return <div className="space-y-2">
    <div className="flex flex-wrap items-center justify-between gap-2 text-sm">
      {work.conversationId && <label className="flex items-center gap-2">
        <input type="checkbox" checked={limit} onChange={e => setLimit(e.target.checked)} />{t("onlyHere")}
      </label>}
      <Button variant="outline" size="sm" onClick={() => view("")}>{t("newDocument")}</Button>
    </div>
    <div className="divide-y">
      {query.isSuccess && query.data.map(version => <button key={version.id}
        className="block w-full space-y-1 py-2 text-left hover:text-primary" onClick={() => view(version.id)}>
        <span className="flex items-center gap-1 text-sm">
          <span className="min-w-0 flex-1 truncate">{version.label || short(version.id)}</span>
          <span className="shrink-0">v{version.version}</span><ChevronRight className="size-3" />
        </span>
        <span className="block text-xs text-muted-foreground">{date(version.createdAt)} · {version.bytes} B · {short(version.sha256)}</span>
      </button>)}
      {query.isError ? <WorkProblem error={query.error} retry={() => void query.refetch()} />
        : !query.data?.length && <p role="status" className="py-3 text-sm">
        {t(query.isPending ? "loading" : "empty")}
      </p>}
    </div>
  </div>;
}

export interface RedirectAnchorState {
  anchor: string;
  missingAnchor: boolean;
  canSubmit: boolean;
}

export function resolveRedirectAnchor({
  redirect,
  hasDestination,
  pending,
  pickedAnchor,
  questions,
}: {
  redirect: boolean;
  hasDestination: boolean;
  pending: boolean;
  pickedAnchor: string | undefined;
  questions: Record<string, string> | undefined;
}): RedirectAnchorState {
  const firstQuestion = questions ? Object.keys(questions)[0] : undefined;
  const anchor = pickedAnchor ?? firstQuestion ?? "";
  const missingAnchor = redirect && !!anchor && !!questions && !Object.hasOwn(questions, anchor);
  return {
    anchor,
    missingAnchor,
    canSubmit: hasDestination && !pending && !missingAnchor,
  };
}

export function VersionDialog({ id, work, view, redirect }: { work: WorkController; id: string; view: (id?: string) => void; redirect?: WorkTask }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const { t: common } = useTranslation("common");
  const chatLabel = (chat: Chat) => (chat.title.trim() || common("conversation_sidebar.unnamed_conversation")) + " · " + short(chat.id);
  const query = useQuery({
    queryKey: ["work-content", id], enabled: !!id,
    queryFn: ({ signal }) => readWorkVersion(id, signal),
    retry: false, staleTime: Infinity, gcTime: 0,
  });
  const data = query.isSuccess ? query.data : undefined;
  const version = data?.version;
  const document = version?.kind === "DOCUMENT";
  const settings = useSettingsStore(store => store.settings);
  const [forward, setForward] = React.useState(!!redirect);
  const assistants = settings?.assistants.filter(item => item.enabled !== false) ?? [];
  const [assistant, setAssistant] = React.useState(settings?.assistantId ?? "");
  const [filter, setFilter] = React.useState("");
  const [target, setTarget] = React.useState("");
  const [pickedAnchor, setAnchor] = React.useState<string>();
  const selectTarget = (key: string) => {
    setTarget(key);
    setAnchor(undefined);
  };
  const targets = useQuery({
    queryKey: ["work-targets", assistant],
    queryFn: ({ signal }) => api.get<RecipientChat[]>(`work/targets?assistantId=${assistant}`, { signal, cache: "no-store", retry: 0 }),
    enabled: forward && !!assistant,
    retry: false, gcTime: 0,
  });
  const choices = (targets.isSuccess ? targets.data : []).filter(item =>
    (item.title + item.id).toLowerCase().includes(filter.trim().toLowerCase()));
  const destination = choices.find(item => recipientKey(item) === target);
  const destinationId = destination?.id;
  const anchors = useQuery({
    queryKey: ["work-questions", target], enabled: !!redirect && !!destinationId,
    queryFn: ({ signal }) => api.get<Record<string, string>>(`work/targets/${destinationId}/questions`, { signal, cache: "no-store", retry: 0 }),
    retry: false, gcTime: 0,
  });
  const questions = Object.entries(anchors.data ?? {});
  const firstQuestion = questions[0]?.[0];
  const { anchor, missingAnchor, canSubmit } = resolveRedirectAnchor({
    redirect: !!redirect,
    hasDestination: !!destination,
    pending: work.pending,
    pickedAnchor,
    questions: anchors.data,
  });
  React.useEffect(() => {
    if (firstQuestion && pickedAnchor === undefined) setAnchor(firstQuestion);
  }, [firstQuestion, pickedAnchor]);
  const questionLabel = (id: string) => [anchors.data?.[id], short(id)].filter(Boolean).join(" · ");
  const [draft, setDraft] = React.useState<{ label: string; text: string; previousId?: string } | null>(
    id ? null : { label: "", text: "" });
  const save = () => {
    if (!draft) return;
    void work.execute(async () => {
      const saved = await api.post<WorkVersion>("work/documents", {
        ...draft,
        conversationId: draft.previousId ? version?.conversationId : work.conversationId ?? "",
      }, { retry: 0, timeout: false });
      toast.success(t("saved"));
      view(saved.id);
    });
  };
  const submission = React.useRef<{ target: string; companion: boolean; anchor: string; action: string; id: string } | null>(null);
  const send = (action: "reference" | "transfer", companion = false) => {
    if (!canSubmit || !destination || !version || (!document && !redirect)) return;
    const confirm = t("confirmSend", {
      label: chatLabel(destination), role: t(companion ? "companion" : "main"), version: version.version,
    }) + (redirect ? "\n" + t("anchor") + " · " + (anchor ? questionLabel(anchor) : t("latestQuestion")) : "");
    if (action === "transfer" && !window.confirm(confirm)) return;
    void work.execute(async () => {
      if (submission.current?.target !== target || submission.current.companion !== companion ||
        submission.current.anchor !== anchor || submission.current.action !== action) {
        submission.current = { target, companion, anchor, action, id: uuid() };
      }
      const operationId = submission.current.id;
      const receiver = { conversationId: destination.id, recipient: destination.recipient, companion, operationId };
      if (redirect) {
        try {
          await api.post(`work/tasks/${redirect.id}/control`, {
            action: "RETRY", operationId, attempt: redirect.attempt, revision: redirect.revision, redirect: true,
            destination: { ...receiver, ...(anchor ? { anchor } : {}) },
          }, { retry: 0, timeout: false });
        } catch (error) {
          if (error instanceof ApiError && error.code === 409) {
            void anchors.refetch();
            void targets.refetch();
          }
          throw error;
        }
        view();
      } else await api.post(`work/versions/${id}/${action}`, receiver, { retry: 0, timeout: false });
      submission.current = null;
      toast.success(t(action === "reference" ? "referenced" : "forwarded"));
    });
  };
  return <Dialog open onOpenChange={open => {
    if (!open && !work.pending && (!draft || window.confirm(t("discard")))) view();
  }}>
    <DialogContent className="flex h-[85dvh] min-w-0 flex-col gap-3 overflow-y-auto sm:max-w-3xl">
      <DialogHeader className="min-w-0 pr-6">
        <DialogTitle className="truncate">{draft ? t(draft.previousId ? "edit" : "newDocument")
          : version?.label || t("body")}</DialogTitle>
        <DialogDescription className="break-all text-xs">
          {version ? <>{t(`versionKind.${version.kind}`)} · v{version.version} · {date(version.createdAt)} · {version.bytes} B
            <br />SHA-256 · {version.sha256}</> : t(id ? query.isError ? "readFailed" : "loading" : "newHint")}
        </DialogDescription>
      </DialogHeader>
      {work.failure && <WorkProblem {...work.failure} dismiss={work.clearFailure} />}
      {query.isError && <Button size="sm" variant="outline" onClick={() => void query.refetch()}>{t("retryRead")}</Button>}
      {draft ? <>
        <Input aria-label={t("name")} placeholder={t("name")} value={draft.label}
          onChange={e => setDraft({ ...draft, label: e.target.value })} disabled={work.pending} />
        <ReadingSurface scene="edit" className="flex min-h-0 flex-1 rounded-md">
          <Textarea className="rw-body min-h-0 flex-1 resize-none field-sizing-fixed" aria-label={t("body")} value={draft.text}
            onChange={e => setDraft({ ...draft, text: e.target.value })} disabled={work.pending} />
        </ReadingSurface>
        <DialogFooter>
          <Button variant="outline" onClick={() => id ? setDraft(null) : view()} disabled={work.pending}>{t("cancel")}</Button>
          <Button disabled={work.pending || !draft.label.trim()} onClick={save}>{t(draft.previousId ? "saveVersion" : "saveAs")}</Button>
        </DialogFooter>
      </> : data && version ? <>
        <ReadingSurface scene="preview" className="flex min-h-0 flex-1 rounded-md">
          <pre className="rw-body min-h-0 flex-1 overflow-y-auto overscroll-contain break-words whitespace-pre-wrap font-sans text-sm leading-relaxed">{data.text}</pre>
        </ReadingSurface>
        <div className="flex flex-wrap gap-1.5">
          <Button size="sm" variant="outline" onClick={() => void copyTextToClipboard(data.text)
            .then(() => toast.success(t("copied")), () => toast.error(t("failed")))}><Clipboard />{t("copy")}</Button>
          <Button asChild size="sm" variant="outline">
            <a href={`/api/work/versions/${id}/content?download=true`} download><Download />{t("export")}</a>
          </Button>
          {document && <Button size="sm" variant="outline" onClick={() => setDraft({
            label: version.label, text: data.text, previousId: id,
          })}>{t("edit")}</Button>}
          <Button size="sm" variant="outline" onClick={() => setDraft({ label: version.label, text: data.text })}>{t("saveAs")}</Button>
          {version.previousId && <Button size="sm" variant="ghost" onClick={() => view(version.previousId!)}>{t("previous")}</Button>}
        </div>
        {(document || redirect) && <details open={forward} className="shrink-0 text-sm" onToggle={event => setForward(event.currentTarget.open)}>
          <summary className="cursor-pointer font-medium">{t("forward")}</summary>
          <div className="mt-2 flex flex-wrap items-center gap-1.5">
            {assistants.length > 1 && <select className={cn(selectClass, "flex-1 basis-40")} value={assistant}
              aria-label={t("assistant")} onChange={event => {
                setAssistant(event.target.value); selectTarget(""); setFilter("");
              }}>
              {assistants.map(owner => <option key={owner.id} value={owner.id}>
                {getAssistantDisplayName(owner)}{!owner.name?.trim() && " · " + short(owner.id)}
              </option>)}
            </select>}
            <Input className="h-8 min-w-0 flex-1 basis-40" aria-label={t("search")} placeholder={t("search")}
              value={filter} onChange={event => { setFilter(event.target.value); selectTarget(""); }} />
            {(targets.isError || targets.isPaused) && <WorkProblem error={targets.error} retry={() => void targets.refetch()} />}
            {target && !destination && targets.isSuccess && <p role="alert" className="text-xs text-destructive">{t("targetChanged")}</p>}
            <select className={cn(selectClass, "flex-1 basis-48")} value={destination ? target : ""}
              aria-label={t("target")} onChange={e => selectTarget(e.target.value)}>
              <option value="">{t("target")}</option>
              {choices.map(chat => <option key={chat.id} value={recipientKey(chat)}>{chatLabel(chat)}</option>)}
            </select>
            {redirect && destination && <>
              <div className="flex w-full items-center gap-1">
                <select className={cn(selectClass, "flex-1")} aria-label={t("anchor")}
                  aria-invalid={missingAnchor || undefined}
                  value={anchor} onChange={event => setAnchor(event.target.value)}>
                  <option value="">{t("latestQuestion")}</option>
                  {missingAnchor && <option value={anchor} disabled>{t("missingQuestion")} · {short(anchor)}</option>}
                  {questions.map(([id]) => <option key={id} value={id}>{t("anchor")} · {questionLabel(id)}</option>)}
                </select>
                <Button size="icon-sm" variant="ghost" aria-label={t("refreshQuestions")} onClick={() => void anchors.refetch()}>
                  <RefreshCw className="size-3.5" />
                </Button>
              </div>
              {anchors.isFetching && <p className="w-full text-xs" role="status">{t("loadingQuestions")}</p>}
              {(anchors.isError || anchors.isPaused) && <WorkProblem message={t("questionsFailed")}
                error={anchors.error} retry={() => void anchors.refetch()} />}
              {missingAnchor && <div className="flex w-full flex-wrap items-center gap-x-2 gap-y-1 text-xs text-destructive">
                <span role="alert">{t("missingQuestion")}</span>
                <Button type="button" size="xs" variant="link" className="h-auto px-0" onClick={() => setAnchor("")}>
                  {t("useLatestQuestion")}
                </Button>
                <Button type="button" size="xs" variant="link" className="h-auto px-0" onClick={() => void anchors.refetch()}>
                  {t("retryRead")}
                </Button>
              </div>}
            </>}
            {!redirect && <Button size="sm" variant="outline" disabled={!canSubmit} onClick={() => send("reference")}>{t("reference")}</Button>}
            <Button size="sm" disabled={!canSubmit} onClick={() => send("transfer")}><ArrowUpRight />{t("main")}</Button>
            <Button size="sm" disabled={!canSubmit} onClick={() => send("transfer", true)}>{t("companion")}</Button>
          </div>
        </details>}
      </> : null}
    </DialogContent>
  </Dialog>;
}

export function WorkPanel({ work, chats, companion, onInsertMainDraft, onUndoMainDraft, onLocate }: PanelProps) {
  const { label, t } = useLabels(work.tasks);
  const [version, view] = React.useState<string>();
  const [viewport, setViewport] = React.useState<React.CSSProperties>();
  React.useLayoutEffect(() => {
    const visual = window.visualViewport;
    if (!visual || !work.tab) return;
    const resize = () => {
      setViewport({ height: visual.height, top: visual.offsetTop });
    };
    resize();
    visual.addEventListener("resize", resize);
    visual.addEventListener("scroll", resize);
    return () => {
      visual.removeEventListener("resize", resize);
      visual.removeEventListener("scroll", resize);
    };
  }, [work.tab]);
  if (!work.available) return null;
  const tabs: WorkTab[] = work.conversationId ? ["current", "active", "documents"] : ["active", "documents"];
  if (work.recovery.length || work.tab === "recovery") tabs.push("recovery");
  if (work.here.some(task => task.questionId) || work.tab === "questions") tabs.push("questions");
  const tree = work.preview;
  const affected = tree?.filter(task => task.actions.includes("STOP")) ?? [];
  return <>
    <Sheet open={!!work.tab} onOpenChange={open => { if (!open) work.close(); }}>
      <SheetContent aria-describedby={undefined} style={viewport} className="w-full gap-0 sm:max-w-lg">
        <SheetHeader className="gap-2 pb-2">
          <SheetTitle className="flex h-7 items-center gap-2 pr-7">
            {work.selected && <Button aria-label={t("back")} size="icon-sm" variant="ghost"
              onClick={() => work.setSelected(undefined)}><ArrowLeft /></Button>}
            {t(work.selected ? "detail" : "title")}
            {work.focused?.anchor && onLocate && <Button size="xs" variant="ghost" onClick={() => {
              const { conversationId, anchor } = work.focused!;
              work.close();
              onLocate(conversationId, anchor, anchor);
            }}>{t("locateQuestion")}</Button>}
            <Button size="icon-sm" className="ml-auto" variant="ghost" aria-label={t("refresh")}
              onClick={work.refresh}><RefreshCw className="size-3.5" /></Button>
          </SheetTitle>
          {!work.selected && <div className="flex flex-wrap gap-1">
            {tabs.map(tab => <Button key={tab} size="sm" className="px-2"
              variant={work.tab === tab ? "secondary" : "ghost"} aria-pressed={work.tab === tab}
              onClick={() => work.open(tab)}>{t(`tabs.${tab}`)}{tab === "recovery" ? ` (${work.recovery.length})` : ""}</Button>)}
          </div>}
        </SheetHeader>
        <div className="max-h-[28dvh] shrink-0 overflow-y-auto px-4">
          {(work.activeError || work.offline) && <WorkProblem message={t("tasksFailed")} error={work.activeError} retry={work.refresh} />}
          {work.error && (work.tab === "current" || !!work.selected) &&
            <WorkProblem error={work.error} retry={work.refresh} />}
          {work.failure && <WorkProblem {...work.failure} dismiss={work.clearFailure} />}
        </div>
        <div key={work.selected?.id ?? `${work.conversationId}/${work.tab}`} className="min-h-0 flex-1 overflow-y-auto overscroll-contain px-4 pb-6">
          {work.selected ? (work.focused
            ? <>
              {companion?.id === work.focused.conversationId && <SpecialistMemoryReviews c={companion} taskId={work.focused.id} />}
              <TaskDetail task={work.focused} work={work} chats={chats} view={view}
                onInsertMainDraft={onInsertMainDraft} onUndoMainDraft={onUndoMainDraft} />
            </>
            : !work.error && <p role="status">{t(work.loading ? "loading" : "readFailed")}</p>)
            : work.tab === "documents" ? <DocumentList work={work} view={view} />
              : <TaskList work={work} chats={chats} />}
        </div>
      </SheetContent>
    </Sheet>
    {version != null && <VersionDialog key={version} id={version} view={view} work={work} />}
    {tree && <Dialog open onOpenChange={open => { if (!open) work.setPreview(undefined); }}>
      <DialogContent className="max-h-[85dvh] gap-3 overflow-y-auto sm:max-w-md">
        <DialogHeader>
          <DialogTitle>{t("treeTitle", { count: affected.length })}</DialogTitle>
          <DialogDescription>{label(tree[0])} · {short(tree[0].id)}<br />{t("treeHint")}</DialogDescription>
        </DialogHeader>
        {work.failure && <WorkProblem {...work.failure} dismiss={work.clearFailure} />}
        <ul className="space-y-2 text-sm">
          {affected.map(task => <li key={task.id} className="flex items-center justify-between gap-2">
            <span className="min-w-0 break-words">{label(task)} · {short(task.id)}</span><TaskStatus task={task} />
          </li>)}
        </ul>
        <DialogFooter>
          <Button variant="outline" onClick={() => work.setPreview(undefined)}>{t("cancel")}</Button>
          <Button variant="destructive" disabled={work.pending}
            onClick={() => void work.control(tree[0], "STOP_TREE", tree)}>{t("confirmTree")}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>}
  </>;
}
