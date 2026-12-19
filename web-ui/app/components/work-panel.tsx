import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { ArrowLeft, ArrowUpRight, BookOpen, ChevronRight, Clipboard, Download, FileText, ListTree, RefreshCw, Square } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { v4 as uuid } from "uuid";
import { ContextManager } from "~/components/context-manager";
import { SubagentToolCall } from "~/components/message/parts/tool-part";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Sheet, SheetContent, SheetHeader, SheetTitle } from "~/components/ui/sheet";
import { ReadingSurface } from "~/components/reading-surface";
import { Textarea } from "~/components/ui/textarea";
import { failedStage, readWorkVersion, retryLabel, taskRows, useStopPress, type WorkController, type WorkDetail, type WorkTab, type WorkTask, type WorkVersion } from "~/hooks/use-work";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import { isCreatorConversation } from "~/lib/creator-proposals";
import { attemptRecords, readWorkContext, readWorkEntry, readWorkLog } from "~/lib/work-records";
import { useSettingsStore } from "~/stores/settings";
import api from "~/services/api";

type Chat = { id: string; title: string };
type RecipientChat = Chat & { recipient: { assistantId: string; generation: number; revision: number } };
const recipientKey = ({ id, recipient }: RecipientChat) =>
  [id, recipient.assistantId, recipient.generation, recipient.revision].join("/");
type PanelProps = { work: WorkController; chats: Chat[] };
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
    {task.status === "PAUSED" && task.error === "AWAITING_APPROVAL"
      ? t("awaitingApproval") : task.pauseRequested ? t("pausing") : t(`status.${task.status}`)}
  </span>;
}

export function WorkToggle({ work }: { work: WorkController }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  if (!work.allowed) return null;
  return <Button type="button" variant="ghost" size="icon-sm" className="relative shrink-0"
    title={t("title")} aria-label={t("title")} aria-expanded={!!work.tab}
    onClick={() => work.open(work.conversationId ? "current" : work.live.length ? "active" : "documents")}>
    <ListTree className="size-4" />
    {!!work.live.length && <span className="absolute top-0 right-0 size-2 rounded-full bg-primary" />}
  </Button>;
}

function StopButton({ task, work }: { task: WorkTask; work: WorkController }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const press = useStopPress(`${task.id}/${task.attempt}`, () => void work.control(task, "STOP"),
    task.actions.includes("STOP_TREE") ? () => void work.inspectTree(task) : undefined);
  return <Button type="button" size="sm" variant="ghost" disabled={work.pending} {...press}
    className="text-destructive"><Square className="size-3" />{t("actions.STOP")}</Button>;
}

export function WorkProgress({ work, composerStop }: { work: WorkController; composerStop?: boolean }) {
  const { label, t } = useLabels(work.here);
  const items = work.here.filter(task => task.role !== "main" || task.status !== "RUNNING" || task.pauseRequested);
  if (!items.length) return null;
  const task = items.find(item => item.status === "SLEEPING") ?? items[0];
  return <div className="mx-auto flex w-full max-w-3xl items-center gap-2 px-2 pb-1 text-xs">
    <button type="button" className="flex min-h-8 min-w-0 flex-1 items-center gap-2 text-left"
      onClick={() => work.open("current")}>
      <ListTree className="size-4 shrink-0" />
      <span className="min-w-0 truncate">{label(task)}</span><TaskStatus task={task} />
      {items.length > 1 && <span>{t("count", { count: items.length })}</span>}
      <ChevronRight className="size-3 shrink-0" />
    </button>
    {task.status === "SLEEPING" && <Button size="xs" variant="outline" disabled={work.pending}
      onClick={() => void work.control(task, "WAKE")}>{t("actions.WAKE")}</Button>}
    {task.actions.includes("STOP") && !(composerStop && task === work.main) && <StopButton work={work} task={task} />}
  </div>;
}

function TaskList({ work, chats }: PanelProps) {
  const rows = work.tab === "recovery" ? work.recovery : work.tab === "active" ? work.live : work.tasks;
  const { label, name, t } = useLabels(rows);
  const [role, setRole] = React.useState("");
  const roles = new Map(rows.map(task => [task.role, label(task)]));
  const visible = taskRows(rows.filter(task => !roles.has(role) || role === task.role));
  const recovery = work.tab === "recovery";
  return <div className="space-y-2">
    {recovery && <p className="text-sm text-muted-foreground">{t("recoveryHint")}</p>}
    {roles.size > 1 && <select aria-label={t("filter")} className={selectClass} value={roles.has(role) ? role : ""}
      onChange={e => setRole(e.target.value)}>
      <option value="">{t("allRoles")}</option>
      {Array.from(roles, ([key, value]) => <option key={key} value={key}>{value} · {key}</option>)}
    </select>}
    <div className="divide-y">
      {visible.map(({ task, depth }) => <div key={task.id} className="flex min-w-0 items-center gap-2 py-2"
        style={{ paddingInlineStart: Math.min(depth, 3) * 12 }}>
        <button type="button" className="min-w-0 flex-1 space-y-1 text-left hover:text-primary"
          onClick={() => work.setSelected(task)}>
          <span className="flex items-center gap-2">
            <span className="flex-1 truncate text-sm font-medium">{label(task)}</span>
            <TaskStatus task={task} />
            <ChevronRight className="size-3 shrink-0" />
          </span>
          <span className="block truncate text-xs text-muted-foreground">
            {task.parentId ? name(task.parentId) + " → " : ""}{short(task.id)} · {date(task.updatedAt)}
          </span>
          {task.conversationId !== work.conversationId && <span className="block truncate text-xs">
            {chats.find(chat => chat.id === task.conversationId)?.title || short(task.conversationId)}
          </span>}
          {!!task.waitIds.length && <span className="block break-words text-xs">
            {t(task.waitAny ? "waitAny" : "waitAll")} · {task.waitIds.map(name).join(", ")}
          </span>}
          {task.questionId && <span className="block text-xs">{t("answerNeeded")}</span>}
          {task.resultId && <span className="block text-xs text-primary">{t("saved")}</span>}
          {task.draftId && <span className="block text-xs">{t("draft")}</span>}
          {task.error && task.error !== "AWAITING_APPROVAL" && <span className="line-clamp-2 break-words text-xs text-destructive">{task.error}</span>}
        </button>
        {recovery && task.actions.includes("RESUME") && <label className="flex shrink-0 items-center gap-2 py-2 text-xs">
          <input type="checkbox" disabled={work.pending} checked={work.chosen.some(item => item.id === task.id)}
            onChange={event => work.setChosen(event.target.checked
              ? [...work.chosen, task] : work.chosen.filter(item => item.id !== task.id))} />
          {t("actions.RESUME")}
        </label>}
      </div>)}
      {!visible.length && <p className="py-4 text-sm text-muted-foreground" role="status">
        {t(work.tab === "current" && work.loading ? "loading" : work.tab === "current" && work.error ? "readFailed" : "empty")}
      </p>}
    </div>
    {recovery && <div className="sticky bottom-0 flex flex-wrap gap-2 bg-background py-2">
      <Button variant="outline" size="sm" disabled={work.pending} onClick={work.close}>{t("later")}</Button>
      <Button size="sm" disabled={work.pending || !work.chosen.length}
        onClick={() => void work.resumeSelected()}>{t("resumeSelected", { n: work.chosen.length })}</Button>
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

function TaskDetail({ work, task, view }: {
  work: WorkController; task: WorkTask; view: (id: string) => void;
}) {
  const { t, name, label } = useLabels(work.tasks);
  const [text, setText] = React.useState("");
  const [context, setContext] = React.useState(false);
  const detail = useQuery({
    queryKey: ["work", "detail", task.id],
    queryFn: ({ signal }) => api.get<WorkDetail>(`work/tasks/${task.id}`, { signal, cache: "no-store" }),
    retry: false, gcTime: 0,
  });
  const data = detail.isSuccess ? detail.data : undefined;
  const possible = task.actions.includes("STOP") && !["INTERRUPTED", "UNKNOWN"].includes(task.status);
  const role = task.role === "main" || task.role === "companion" || task.role.startsWith("expert:") ? task.role : null;
  const diagnosis = data?.diagnosis?.attempt === task.attempt && data.diagnosis.revision === task.revision
    ? data.diagnosis : undefined;
  const retry = retryLabel(task, diagnosis);
  const [redirect, setRedirect] = React.useState<WorkTask>();
  const [joining, setJoining] = React.useState(false);
  const [offset, setOffset] = React.useState(0);
  const continuation = data?.operations.filter(item => item.name === "CONTINUATION").at(-1);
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
  return <div className="space-y-3 break-words text-sm">
    <div className="space-y-1">
      <div className="flex items-center gap-2"><strong className="min-w-0 flex-1">{label(task)}</strong><TaskStatus task={task} /></div>
      <div className="break-all text-xs text-muted-foreground">{task.role} · {task.id}</div>
      <div className="break-all text-xs">{backend?.displayName || backend?.modelId || task.backend || t("unknown")} · {t("attempt", { n: task.attempt })}</div>
      <div className="text-xs text-muted-foreground">{date(task.createdAt)} → {date(task.updatedAt)}</div>
      {task.parentId && <p>{t("from")} {related(task.parentId)}
        {!task.controlParentId && <span className="text-xs">{t("detached")}</span>}</p>}
      {task.independent && <p>{t("independent")}</p>}
      {task.waitIds.length > 0 && <div>{t(task.waitAny ? "waitAny" : "waitAll")} {task.waitIds.map(related)}</div>}
      {task.questionId && <p>{t("answerNeeded")} · {short(task.questionId)}</p>}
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
    </div>
    <div className="flex flex-wrap gap-1.5">
      <Button size="sm" variant="secondary" onClick={() => view(task.inputId)}>{t("input")}</Button>
      {canJoin && <Button size="sm" variant="outline" onClick={() => setJoining(true)}>{t("joinFragment")}</Button>}
      {canJoin && joining && <Dialog open onOpenChange={setJoining}>
        <DialogContent className="max-h-[85dvh] overflow-y-auto">
          <DialogHeader>
            <DialogTitle>{t("joinFragment")}</DialogTitle>
            <DialogDescription>{t("joinPoint")}</DialogDescription>
          </DialogHeader>
          {pieces.isError && <p role="alert">{t("readFailed")}</p>}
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
    {possible && <form className="space-y-1" onSubmit={async e => {
      e.preventDefault();
      if (text.trim() && await work.instruct(task, text)) setText("");
    }}>
      <Textarea aria-label={t("instruction")} className="min-h-16" value={text} disabled={work.pending}
        placeholder={t("instructionHint")} onChange={e => setText(e.target.value)} />
      <Button size="sm" disabled={work.pending || !text.trim()}>{t(task.questionId ? "answer" : "instruction")}</Button>
    </form>}
    {detail.isError && <p role="alert">{t("readFailed")}</p>}
    {detail.isPending && <p role="status">{t("loading")}</p>}
    {data && <div className="space-y-3 text-xs">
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
        {data.deliveries.map(event => <div key={event.id} className="space-y-1 border-l-2 pl-2">
          <p>{event.senderId ? name(event.senderId) : t("user")} → {name(event.targetId)} · {t(`kind.${event.kind}`)}</p>
          <p>{date(event.createdAt)} · {t(`stage.${event.stage}`)} · {t(event.wake ? "wakeRequested" : "quiet")}</p>
          {event.versionId && <div className="flex flex-wrap items-center gap-1">
            <Button size="xs" variant="secondary" onClick={() => view(event.versionId!)}>{t("body")}</Button>
            {t(`coverage.${event.coverage}`)} {event.sentBytes != null && ` · ${event.sentBytes} B`}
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
        </div>)}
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
    </div>}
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
      {(!query.data?.length || query.isError) && <p role="status" className="py-3 text-sm">
        {t(query.isPending ? "loading" : query.isError ? "readFailed" : "empty")}
      </p>}
    </div>
  </div>;
}

function VersionDialog({ id, work, view, redirect }: { work: WorkController; id: string; view: (id?: string) => void; redirect?: WorkTask }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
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
  const assistants = settings?.assistants.filter(item => item.enabled !== false && !isCreatorConversation(item.id)) ?? [];
  const [assistant, setAssistant] = React.useState(settings?.assistantId ?? "");
  const [filter, setFilter] = React.useState("");
  const [target, setTarget] = React.useState("");
  const targets = useQuery({
    queryKey: ["work-targets", assistant],
    queryFn: ({ signal }) => api.get<RecipientChat[]>(`work/targets?assistantId=${assistant}`, { signal, cache: "no-store" }),
    enabled: forward && !!assistant,
    retry: false, gcTime: 0,
  });
  const choices = (targets.isSuccess ? targets.data : []).filter(item =>
    (item.title + item.id).toLowerCase().includes(filter.trim().toLowerCase()));
  const destinationId = choices.find(item => recipientKey(item) === target)?.id;
  const anchors = useQuery({
    queryKey: ["work-questions", target], enabled: !!redirect && !!destinationId,
    queryFn: ({ signal }) => api.get<Record<string, string>>(`work/targets/${destinationId}/questions`, { signal, cache: "no-store" }),
    retry: false, gcTime: 0,
  });
  const [anchor, setAnchor] = React.useState("");
  React.useEffect(() => { setAnchor(""); }, [target]);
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
  const submission = React.useRef<{ target: string; companion: boolean; anchor: string; id: string } | null>(null);
  const send = (action: "reference" | "transfer", companion = false) => {
    const destination = choices.find(chat => recipientKey(chat) === target);
    if (!destination || !version || (!document && !redirect)) return;
    if (action === "transfer" && !window.confirm(t("confirmSend", {
      label: destination.title || short(target), role: t(companion ? "companion" : "main"), version: version.version,
    }))) return;
    void work.execute(async () => {
      if (submission.current?.target !== target || submission.current.companion !== companion || submission.current.anchor !== anchor) {
        submission.current = { target, companion, anchor, id: uuid() };
      }
      const operationId = submission.current.id;
      const receiver = { conversationId: destination.id, recipient: destination.recipient, companion, operationId };
      if (redirect) {
        await api.post(`work/tasks/${redirect.id}/control`, {
          action: "RETRY", operationId, attempt: redirect.attempt, revision: redirect.revision, redirect: true,
          destination: { ...receiver, ...(anchor ? { anchor } : {}) },
        }, { retry: 0, timeout: false });
        view();
      } else await api.post(`work/versions/${id}/${action}`, receiver, { retry: 0, timeout: false });
      submission.current = null;
      toast.success(t(action === "reference" ? "referenced" : "forwarded"));
    });
  };
  return <Dialog open onOpenChange={open => {
    if (!open && !work.pending && (!draft || window.confirm(t("discard")))) view();
  }}>
    <DialogContent className="flex h-[85dvh] min-w-0 flex-col gap-3 overflow-hidden sm:max-w-3xl">
      <DialogHeader className="min-w-0 pr-6">
        <DialogTitle className="truncate">{draft ? t(draft.previousId ? "edit" : "newDocument")
          : version?.label || t("body")}</DialogTitle>
        <DialogDescription className="break-all text-xs">
          {version ? <>{t(`versionKind.${version.kind}`)} · v{version.version} · {date(version.createdAt)} · {version.bytes} B
            <br />SHA-256 · {version.sha256}</> : t(id ? query.isError ? "readFailed" : "loading" : "newHint")}
        </DialogDescription>
      </DialogHeader>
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
                setAssistant(event.target.value); setTarget(""); setFilter("");
              }}>
              {assistants.map(owner => <option key={owner.id} value={owner.id}>{owner.name || short(owner.id)}</option>)}
            </select>}
            <Input className="h-8 min-w-0 flex-1 basis-40" aria-label={t("search")} placeholder={t("search")}
              value={filter} onChange={event => { setFilter(event.target.value); setTarget(""); }} />
            {targets.isError && <p role="alert">{t("readFailed")}</p>}
            <select className={cn(selectClass, "flex-1 basis-48")} value={target}
              aria-label={t("target")} onChange={e => setTarget(e.target.value)}>
              <option value="">{t("target")}</option>
              {choices.map(chat => <option key={chat.id} value={recipientKey(chat)}>{chat.title || short(chat.id)} · {short(chat.id)}</option>)}
            </select>
            {redirect && anchors.data && Object.keys(anchors.data).length > 1 &&
              <select className={cn(selectClass, "w-full")} aria-label={t("anchor")}
                value={anchor || Object.keys(anchors.data)[0]} onChange={event => setAnchor(event.target.value)}>
                {Object.entries(anchors.data).map(([id, text]) =>
                  <option key={id} value={id}>{t("anchor")} · {text || short(id)}</option>)}
              </select>}
            {!redirect && <Button size="sm" variant="outline" disabled={!target || work.pending} onClick={() => send("reference")}>{t("reference")}</Button>}
            <Button size="sm" disabled={!target || work.pending} onClick={() => send("transfer")}><ArrowUpRight />{t("main")}</Button>
            <Button size="sm" disabled={!target || work.pending} onClick={() => send("transfer", true)}>{t("companion")}</Button>
          </div>
        </details>}
      </> : null}
    </DialogContent>
  </Dialog>;
}

export function WorkPanel({ work, chats }: PanelProps) {
  const { label, t } = useLabels(work.tasks);
  const [version, view] = React.useState<string>();
  if (!work.allowed) return null;
  const tabs: WorkTab[] = work.conversationId ? ["current", "active", "documents"] : ["active", "documents"];
  if (work.recovery.length || work.tab === "recovery") tabs.push("recovery");
  const tree = work.preview;
  const affected = tree?.filter(task => task.actions.includes("STOP")) ?? [];
  return <>
    <Sheet open={!!work.tab} onOpenChange={open => { if (!open) work.close(); }}>
      <SheetContent aria-describedby={undefined} className="w-full gap-0 sm:max-w-lg">
        <SheetHeader className="gap-2 pb-2">
          <SheetTitle className="flex h-7 items-center gap-2 pr-7">
            {work.selected && <Button aria-label={t("back")} size="icon-sm" variant="ghost"
              onClick={() => work.setSelected(undefined)}><ArrowLeft /></Button>}
            {t(work.selected ? "detail" : "title")}
            <Button size="icon-sm" className="ml-auto" variant="ghost" aria-label={t("refresh")}
              onClick={work.refresh}><RefreshCw className="size-3.5" /></Button>
          </SheetTitle>
          {!work.selected && <div className="flex flex-wrap gap-1">
            {tabs.map(tab => <Button key={tab} size="sm" className="px-2"
              variant={work.tab === tab ? "secondary" : "ghost"} aria-pressed={work.tab === tab}
              onClick={() => work.open(tab)}>{t(`tabs.${tab}`)}{tab === "recovery" ? ` (${work.recovery.length})` : ""}</Button>)}
          </div>}
        </SheetHeader>
        <div key={work.selected?.id ?? work.tab} className="min-h-0 flex-1 overflow-y-auto overscroll-contain px-4 pb-6">
          {work.selected ? (work.focused
            ? <TaskDetail task={work.focused} work={work} view={view} />
            : <p role="status">{t(work.loading ? "loading" : "readFailed")}</p>)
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
