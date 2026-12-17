import * as React from "react";
import { useInfiniteQuery, useQuery } from "@tanstack/react-query";
import { ArrowUp, History, Keyboard, LoaderCircle, Plus, SlidersHorizontal, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link, useNavigate } from "react-router";
import { toast } from "sonner";

import { createId } from "@overlay/lib/id";
import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { useIsMobile } from "~/hooks/use-mobile";
import {
  CreatorQuoteContext, CreatorSkillContext, useCreatorAction, useCreatorSkillStatus,
  type CreatorDraft, type CreatorLaunch, type CreatorProposal, type CreatorRecord, type CreatorSkillStatus,
} from "~/hooks/use-creator-skill";
import { CREATOR_ASSISTANT_ID, isCreatorConversation } from "~/lib/creator-proposals";
import { getAssistantDisplayName, getModelDisplayName } from "~/lib/display";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import api, { ApiError, WEB_LOGOUT_EVENT } from "~/services/api";
import type { ConversationDto, ConversationListDto, PagedResult } from "~/types";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Sheet, SheetContent, SheetTitle } from "~/components/ui/sheet";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";

type Entry = { id: string; draft?: CreatorDraft; base?: number };
const active = new Set(["draft", "running", "permission", "review", "stopped", "error", "recovery"]);

function SkillSwitch() {
  const { t } = useTranslation();
  const skill = React.useContext(CreatorSkillContext)!;
  return <Switch
    aria-label={t("creator_skill.switch")}
    checked={!!skill.status?.enabled}
    disabled={!skill.status?.access || skill.toggling}
    onCheckedChange={skill.toggle}
  />;
}

export function CreatorSkillRow({ onOpen }: { onOpen?: () => void }) {
  const skill = React.useContext(CreatorSkillContext);
  const { t } = useTranslation();
  if (!skill) return null;
  const launch = (mode?: CreatorLaunch["mode"]) => {
    onOpen?.();
    skill.open({ mode });
  };
  const subtitle = !skill.status ? t("creator_skill.loading") :
    !skill.status.access ? t("creator_skill.access") :
    !skill.status.enabled ? t("creator_skill.disabled") :
    skill.activity ? t(`creator_skill.state.${skill.activity}`) : t("creator_skill.summary");
  return (
    <div className="flex items-center gap-1 rounded-lg bg-primary/5 px-2 py-1" data-creator-skill>
      <button type="button" className="flex min-h-12 min-w-0 flex-1 items-center gap-2 text-left" onClick={() => launch()}>
        <SlidersHorizontal className="size-4 shrink-0 text-primary" />
        <span className="min-w-0">
          <span className="block text-sm font-medium">{t("creator_skill.name")}</span>
          <span className="block text-xs text-muted-foreground">{subtitle}</span>
        </span>
      </button>
      {skill.activity && skill.status?.enabled && (
        <Button variant="ghost" size="icon-sm" aria-label={t("creator_skill.new")} onClick={() => launch("new")}>
          <Plus />
        </Button>
      )}
      <Button variant="ghost" size="sm" className="px-1.5" onClick={() => launch("history")}>{t("creator_skill.history")}</Button>
      <SkillSwitch />
    </div>
  );
}

export function CreatorSkillProvider({ children, conversation, onLegacy }: {
  children: React.ReactNode;
  conversation?: ConversationDto | null;
  onLegacy?: (assistantId: string) => Promise<void>;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { settings, assistants, currentAssistant } = useCurrentAssistant();
  const { data: status, isError, refetch } = useCreatorSkillStatus();
  const act = useCreatorAction();
  const mobile = useIsMobile();
  const [toggling, setToggling] = React.useState(false);
  const [entry, setEntry] = React.useState<Entry | null>(null);
  const [history, setHistory] = React.useState(false);
  const [visible, setVisible] = React.useState(false);
  const [waiting, setWaiting] = React.useState<string>();
  const [unsaved, setUnsaved] = React.useState<Map<string, Entry>>(() => new Map());
  const assistant = conversation ? assistants.find(item => item.id === conversation.assistantId) : currentAssistant;
  const target = isCreatorConversation(assistant?.id) ?
    assistants.find(item => item.enabled !== false && !isCreatorConversation(item.id)) : assistant;
  const assistantId = assistant?.id ?? "";
  const targetId = target?.id ?? "";
  const conversationId = conversation?.id ?? "";
  const last = conversation?.messages.at(-1);
  const branch = conversation ? `${conversation.generation ?? 0}:${last?.id ?? ""}:${last?.messages[last.selectIndex]?.id ?? ""}` : "";
  const modelId = assistant?.chatModelId ?? settings?.chatModelId ?? "";
  const records = React.useMemo(() => [...(status?.records ?? [])].sort((a,b) => b.updatedAt - a.updatedAt), [status]);
  const belongs = (item: CreatorDraft | CreatorSkillStatus["records"][number]) =>
    item.conversationId === conversationId && item.branch === branch && item.assistantId === assistantId;
  const local = [...unsaved.values()].reverse().find(item => item.draft && belongs(item.draft));
  const recent = records.find(item => belongs(item) && (active.has(item.status) || item.id === waiting));
  const close = () => {
    setWaiting(records.some(item => item.id === entry?.id && item.status === "running") ? entry?.id : undefined);
    setVisible(false);
  };
  const remember = React.useCallback((id: string, draft?: CreatorDraft, base?: number) => {
    setUnsaved(current => {
      if (!draft && !current.has(id)) return current;
      const next = new Map(current);
      if (draft) next.set(id, { id, draft, base });
      else next.delete(id);
      return next;
    });
  }, []);
  const open = React.useCallback((launch: CreatorLaunch = {}) => {
    if (!status || isError) void refetch();
    setHistory(launch.mode === "history");
    if (launch.mode !== "history") {
      if (!launch.quote && launch.mode !== "new" && (local || recent)) {
        setEntry(local ?? { id: recent!.id });
      } else {
        const id = createId();
        setEntry({ id, draft: {
          id, assistantId, conversationId, branch, targetId, modelId,
          prompt: "", quote: launch.quote ?? "",
        } });
      }
    }
    setVisible(true);
  }, [status, isError, recent, local, refetch, assistantId, targetId, conversationId, branch, modelId]);

  const openRef = React.useRef(open);
  React.useLayoutEffect(() => { openRef.current = open; }, [open]);
  const quote = React.useCallback((text: string) => openRef.current({ quote: text }), []);

  const toggle = React.useCallback(async () => {
    if (!status?.access || toggling) return;
    setToggling(true);
    try {
      await act({ action: status.enabled ? "disable" : "enable" });
    } catch (error) {
      toast.error(extractErrorMessage(error, t("creator_skill.failed")));
      void refetch();
    } finally {
      setToggling(false);
    }
  }, [act, status, toggling, t, refetch]);

  React.useEffect(() => {
    const reset = () => { setVisible(false); setEntry(null); setHistory(false); setUnsaved(new Map()); };
    window.addEventListener(WEB_LOGOUT_EVENT, reset);
    return () => window.removeEventListener(WEB_LOGOUT_EVENT, reset);
  }, []);
  React.useEffect(() => {
    if (status && !status.access) {
      setEntry(null);
      setUnsaved(new Map());
    }
  }, [status]);

  const legacy = async () => {
    try {
      if (onLegacy) await onLegacy(CREATOR_ASSISTANT_ID);
      else {
        await api.post("settings/assistant", { assistantId: CREATOR_ASSISTANT_ID });
        void navigate("/");
      }
      setVisible(false);
    } catch (error) {
      toast.error(extractErrorMessage(error, t("creator_skill.failed")));
    }
  };

  const value = React.useMemo(() => ({ status, activity: local ? "draft" : recent?.status, open, toggle, toggling }),
    [status, local, recent?.status, open, toggle, toggling]);
  return (
    <CreatorSkillContext.Provider value={value}>
      <CreatorQuoteContext.Provider value={status?.access ? quote : null}>{children}</CreatorQuoteContext.Provider>
      <Sheet open={visible} onOpenChange={open => { if (!open) close(); }} modal={false}>
        <SheetContent
          side={mobile ? "bottom" : "right"}
          showCloseButton={false}
          aria-describedby={undefined}
          onOpenAutoFocus={event => event.preventDefault()}
          onFocusOutside={event => event.preventDefault()}
          className={cn("gap-2 duration-100! px-3 py-2 text-sm",
            mobile ? "max-h-[92dvh] rounded-t-xl pb-[max(0.75rem,env(safe-area-inset-bottom))]" : "w-[min(100vw,30rem)] sm:max-w-none")}
        >
          <header className="flex shrink-0 items-center gap-1">
            <SheetTitle className="min-w-0 flex-1 text-base">{t("creator_skill.name")}</SheetTitle>
            <SkillSwitch />
            {status?.access && (
              <Button size="sm" variant="ghost" className="gap-1 px-1.5"
                onClick={() => history ? open({ mode: "new" }) : setHistory(true)}>
                {history ? <Plus /> : <History />}{t(history ? "creator_skill.new" : "creator_skill.history")}
              </Button>
            )}
            <Button variant="ghost" size="sm" className="px-1.5" onClick={close}>{t("creator_skill.hide")}</Button>
          </header>
          {isError && !status ? (
            <div role="alert">{t("creator_skill.loadError")} <Button variant="outline" size="sm" onClick={() => void refetch()}>{t("creator_skill.retry")}</Button></div>
          ) : !status ? <p>{t("creator_skill.loading")}</p> : !status.access ? <p>{t("creator_skill.access")}</p> :
          history ? (
            <RecordList status={status} records={records} onLegacy={legacy} unsaved={unsaved}
              onLeave={() => setVisible(false)}
              onSelect={id => { setEntry(unsaved.get(id) ?? { id }); setHistory(false); }} />
          ) : !status.enabled && entry?.draft && !records.some(item => item.id === entry.id) ? (
            <>
              <p>{t("creator_skill.disabled")}</p>
              <Button disabled={toggling} onClick={() => void toggle()}>{t("creator_skill.enable")}</Button>
            </>
          ) : entry && (
            <Session key={entry.id} entry={entry} enabled={status.enabled} remember={remember}
              latest={records.find(item => item.id === entry.id)?.revision}
              onHistory={() => setHistory(true)}
              onNew={draft => setEntry({ id: draft.id, draft })}
              onRefresh={() => void refetch()} />
          )}
        </SheetContent>
      </Sheet>
    </CreatorSkillContext.Provider>
  );
}

function RecordList({ status, records, unsaved, onLegacy, onSelect, onLeave }: {
  status: CreatorSkillStatus;
  records: CreatorSkillStatus["records"];
  unsaved: Map<string, Entry>;
  onLegacy: () => Promise<void>;
  onSelect: (id: string) => void;
  onLeave: () => void;
}) {
  const { t } = useTranslation();
  const { assistants } = useCurrentAssistant();
  const original = assistants.find(a => isCreatorConversation(a.id));
  const titles = useQuery({
    queryKey: ["creator-history", status.revision],
    queryFn: ({ signal }) => api.get<Record<string, string>>("creator/skill/history", { signal }),
    enabled: records.length > 0,
    retry: false,
    gcTime: 0,
  });
  const legacy = useInfiniteQuery({
    queryKey: ["creator-legacy"],
    queryFn: ({ signal, pageParam }) => api.get<PagedResult<ConversationListDto>>("creator/skill/legacy", {
      signal, searchParams: { offset: pageParam },
    }),
    initialPageParam: 0,
    getNextPageParam: page => page.nextOffset ?? undefined,
    enabled: status.legacyVisible,
    retry: false,
    gcTime: 0,
  });
  return (
    <div className="min-h-0 space-y-1 overflow-y-auto">
      <p className="text-xs text-muted-foreground">{t("creator_skill.local")}</p>
      {records.length === 0 && !unsaved.size && <p className="py-2">{t("creator_skill.empty")}</p>}
      {[...unsaved.values()].map(item => (
        <button type="button" key={item.id} className="block w-full truncate border-b py-2 text-left hover:bg-muted" onClick={() => onSelect(item.id)}>
          {t("creator_skill.unsaved")} {item.draft?.prompt || item.draft?.quote}
        </button>
      ))}
      {records.filter(item => !unsaved.has(item.id)).map(item => (
        <button type="button" key={item.id} className="flex w-full items-center justify-between gap-2 border-b py-2 text-left hover:bg-muted"
          onClick={() => onSelect(item.id)}>
          <span className="min-w-0">
            <span className="block truncate">{titles.data?.[item.id] || t("creator_skill.state.draft")}</span>
            <span className="block truncate text-xs text-muted-foreground">
              {getAssistantDisplayName(assistants.find(a => a.id === item.assistantId)?.name)} · {new Date(item.updatedAt).toLocaleString()}
            </span>
          </span>
          <span className="shrink-0 text-primary">{t(`creator_skill.state.${item.status}`)}</span>
        </button>
      ))}
      {status.legacyVisible && (
        <>
          <div className="flex flex-wrap items-center justify-between gap-1 py-2">
            <b>{t("creator_skill.legacy")}</b>
            {original?.enabled !== false && <Button variant="outline" size="sm" onClick={() => void onLegacy()}>{t("creator_skill.useLegacy")}</Button>}
            <Link className="text-primary" to={`/settings/assistants/${CREATOR_ASSISTANT_ID}`}>{t("creator_skill.settings")}</Link>
          </div>
          {legacy.data?.pages.flatMap(page => page.items).map(row => (
            <Link key={row.id} className="block border-b py-2 text-left hover:bg-muted" onClick={onLeave} to={`/c/${row.id}`}>
              {row.title || t("creator_skill.legacy")}
              <span className="block text-xs text-muted-foreground">{new Date(row.updateAt).toLocaleString()}</span>
            </Link>
          ))}
          {legacy.isError && <Button variant="outline" onClick={() => void legacy.refetch()}>{t("creator_skill.retry")}</Button>}
          {legacy.hasNextPage && <Button variant="outline" disabled={legacy.isFetching} onClick={() => void legacy.fetchNextPage()}>{t("creator_skill.more")}</Button>}
        </>
      )}
    </div>
  );
}
function editFields(record: CreatorRecord): CreatorDraft {
  const { id, assistantId, conversationId, branch, targetId, modelId, prompt, quote } = record;
  return { id, assistantId, conversationId, branch, targetId, modelId, prompt, quote };
}

function Session({ entry, enabled, latest, remember, onHistory, onNew, onRefresh }: {
  entry: Entry;
  enabled: boolean;
  latest?: number;
  remember: (id: string, draft?: CreatorDraft, base?: number) => void;
  onHistory: () => void;
  onNew: (draft: CreatorDraft) => void;
  onRefresh: () => void;
}) {
  const { t } = useTranslation();
  const { settings, assistants } = useCurrentAssistant();
  const act = useCreatorAction();
  const [record, setRecord] = React.useState<CreatorRecord | null>(null);
  const [draft, setDraft] = React.useState(entry.draft);
  const [busy, setBusy] = React.useState("");
  const [error, setError] = React.useState("");
  const [confirmDelete, setConfirmDelete] = React.useState(false);
  const [saved, setSaved] = React.useState(false);
  const pending = React.useRef<CreatorDraft | null>(entry.draft && (entry.draft.quote || entry.draft.prompt) ? entry.draft : null);
  const saving = React.useRef<Promise<void> | null>(null);
  const version = React.useRef(0);
  const editVersion = React.useRef(entry.base ?? 0);
  const closed = React.useRef(false);
  const timer = React.useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const input = React.useRef<HTMLTextAreaElement>(null);
  const modelOptions = (settings?.providers ?? []).filter(p => p.enabled && p.type !== "siwc").flatMap(p =>
    p.models.flatMap(m => {
      const provider = (m.providerOverwrite as typeof p | null) ?? p;
      if (provider.type === "siwc" || !provider.enabled || m.type !== "CHAT" || !m.abilities?.includes("TOOL")) return [];
      return [{ id: m.id, label: `${provider.name} · ${getModelDisplayName(m.displayName, m.modelId)}` }];
    }));
  const canSendModel = modelOptions.some(m => m.id === draft?.modelId);
  const targets = assistants.filter(a => !isCreatorConversation(a.id));
  const labelFor = (id: string) => {
    const item = targets.find(a => a.id === id);
    if (!item) return t("creator_skill.targetMissing");
    const name = getAssistantDisplayName(item.name);
    const group = settings?.assistantTags?.find(tag => item.tags.includes(tag.id))?.name || item.cardNote;
    const duplicate = targets.some(other => other.id !== id && getAssistantDisplayName(other.name) === name);
    return [name, group, duplicate ? id.slice(0, 6) : ""].filter(Boolean).join(" · ");
  };

  function showRecord(next: CreatorRecord) {
    version.current = next.revision;
    editVersion.current = next.revision;
    setRecord(next);
    setDraft(next.status === "draft" ? editFields(next) : undefined);
    setSaved(next.status === "draft");
  }

  React.useEffect(() => {
    if (busy || saving.current || pending.current || (entry.draft && !latest) || latest === version.current) return;
    const controller = new AbortController();
    api.get<CreatorRecord>(`creator/skill/${entry.id}`, { signal: controller.signal, retry: 0 }).then(next => {
      if (controller.signal.aborted || saving.current || pending.current || next.revision < version.current) return;
      showRecord(next);
      setError("");
    }).catch(failure => {
      if (!controller.signal.aborted) setError(extractErrorMessage(failure, t("creator_skill.loadError")));
    });
    return () => controller.abort();
  }, [entry.id, latest, busy, t]);

  // Serialise edits on this draft. Only this tab's own write advances its base revision.
  function save() {
    clearTimeout(timer.current);
    if (!pending.current || saving.current) return;
    const fields = pending.current;
    saving.current = act({ action: "save", ...fields, revision: editVersion.current }).then(next => {
      if (!next) return;
      version.current = editVersion.current = next.revision;
      setRecord(next);
      if (pending.current === fields) {
        pending.current = null;
        remember(entry.id);
        setSaved(true);
      }
      setError("");
    }).catch(failure => {
      const text = extractErrorMessage(failure, t("creator_skill.unsaved"));
      setError(text);
      if (pending.current === fields) remember(entry.id, fields, editVersion.current);
      if (closed.current) toast.error(text);
    }).finally(() => {
      saving.current = null;
      if (pending.current && pending.current !== fields) save();
    });
  }

  React.useEffect(() => {
    closed.current = false;
    if (pending.current) save();
    const flush = () => { if (document.hidden) save(); };
    document.addEventListener("visibilitychange", flush);
    return () => {
      document.removeEventListener("visibilitychange", flush);
      closed.current = true;
      save();
    };
  }, []);

  function edit(value: CreatorDraft) {
    setDraft(value);
    setSaved(false);
    setError("");
    pending.current = value;
    clearTimeout(timer.current);
    if (record?.status === "review") save();
    else timer.current = setTimeout(save, 450);
  }

  async function run(action: string, proposals: CreatorProposal[] = []) {
    if (busy) return;
    clearTimeout(timer.current);
    setBusy(action);
    setConfirmDelete(false);
    setError("");
    try {
      if (action === "send" && pending.current) save();
      while (saving.current) await saving.current;
      const selected = Object.fromEntries(proposals.map(p => [p.id, p.digest]));
      const next = await act({
        action, id: entry.id, revision: action === "send" ? editVersion.current : version.current, selected,
        ...(action === "send" ? draft : {}),
      });
      if (action === "refresh" && pending.current && (!next ||
        next.prompt !== pending.current.prompt || next.quote !== pending.current.quote ||
        next.modelId !== pending.current.modelId || next.targetId !== pending.current.targetId)) {
        onRefresh();
        setError(t("creator_skill.unsaved"));
        return;
      }
      pending.current = null;
      remember(entry.id);
      if (closed.current) return;
      if (next) showRecord(next);
      else onHistory();
    } catch (failure) {
      const text = failure instanceof ApiError
        ? extractErrorMessage(failure, t("creator_skill.failed")) : t("creator_skill.checkResult");
      setError(text);
      if (closed.current) toast.error(text);
      onRefresh();
    } finally {
      setBusy("");
    }
  }

  const runnable = enabled && !!draft?.prompt.trim() && canSendModel && targets.some(item => item.id === draft.targetId);
  const pendingDecision = record?.status === "permission";
  const working = record?.status === "running" || pendingDecision;
  const revisable = record && !working && record.status !== "recovery";
  const conflicts = record?.proposals.some(p => ["conflict", "expired"].includes(p.status));
  const editExisting = () => {
    if (!record) return;
    editVersion.current = record.revision;
    edit(editFields(record));
  };
  return (
    <>
      <div className="min-h-0 space-y-2 overflow-y-auto overscroll-contain [overflow-wrap:anywhere]">
        {!enabled && <p className="text-muted-foreground">{t("creator_skill.disabled")}</p>}
        {!record && !draft && !error && <p role="status">{t("creator_skill.loading")}</p>}
        {record && !draft && (
          <>
            <div className="flex flex-wrap items-center justify-between gap-1">
              <b role="status" className="flex items-center gap-1 text-primary">
                {record.status === "running" && <LoaderCircle className="size-4 animate-spin" />}
                {t(`creator_skill.state.${record.status}`)}
              </b>
              <Button variant="ghost" size="sm" disabled={!!busy} onClick={() => void run("refresh")}>{t("creator_proposals.refresh")}</Button>
            </div>
            <p className="text-xs text-muted-foreground">
              {labelFor(record.targetId)} · {modelOptions.find(m => m.id === record.modelId)?.label ?? t("creator_skill.modelMissing")}
            </p>
            <p className="max-h-28 overflow-auto whitespace-pre-wrap">{record.prompt}</p>
            {!!record.quote && <details><summary className="cursor-pointer text-muted-foreground">{t("creator_skill.quote", { count: [...record.quote].length })}</summary>
              <p className="max-h-44 overflow-auto whitespace-pre-wrap">{record.quote}</p></details>}
            {!!record.progress && <p aria-live="polite" className="text-muted-foreground">{record.progress}</p>}
            {!!record.reply && <p className="whitespace-pre-wrap">{record.reply}</p>}
            {!!record.error && <p role="alert" className="text-destructive">{record.error}</p>}
            {pendingDecision && <p className="whitespace-pre-wrap rounded-md bg-muted p-2">{record.permission}</p>}
            {record.proposals.length > 0 && (
              <Review key={record.revision} record={record} run={run} busy={!!busy || !!working} />
            )}
            {record.status === "recovery" && <p>{t("creator_skill.recovery")}</p>}
          </>
        )}
        {draft && record?.canRestore && <p className="text-sm text-muted-foreground">{t("creator_skill.paused")}</p>}
        {error && (
          <div role="alert" className="space-y-1 text-destructive">
            <p>{error}</p>
            {draft && !saved && <p>{t("creator_skill.unsaved")}</p>}
            <div className="flex flex-wrap gap-2">
              {draft && <Button size="sm" variant="outline" onClick={() => onNew({ ...draft, id: createId() })}>{t("creator_skill.copyDraft")}</Button>}
              {record && <Button size="sm" variant="outline" disabled={!!busy} onClick={() => void run("refresh")}>{t("creator_skill.verify")}</Button>}
              {!record && !draft && <Button variant="outline" size="sm" onClick={onHistory}>{t("creator_skill.history")}</Button>}
              <Link className="self-center text-sm text-primary" to="/settings/providers">{t("creator_skill.providers")}</Link>
            </div>
          </div>
        )}
        {draft?.quote && (
          <div className="space-y-1">
            <div className="flex items-center justify-between">
              <span className="text-xs text-muted-foreground">{t("creator_skill.quote", { count: [...draft.quote].length })}</span>
              <Button size="sm" variant="ghost" disabled={!!busy} onClick={() => edit({ ...draft, quote: "" })}><X />{t("creator_skill.remove")}</Button>
            </div>
            <Textarea aria-label={t("creator_skill.source")} className="max-h-28 min-h-10" value={draft.quote}
              onChange={event => edit({ ...draft, quote: event.target.value })} disabled={!!busy} />
          </div>
        )}
        {revisable && !record.proposals.some(p => p.status === "pending_approval") && (
          <div className="flex flex-wrap items-center gap-1">
            {confirmDelete && <span>{t("creator_skill.deleteInfo")}</span>}
            <Button size="sm" variant="ghost" disabled={!!busy} onClick={() => setConfirmDelete(!confirmDelete)}>
              {t(confirmDelete ? "creator_skill.keep" : "creator_skill.clear")}
            </Button>
            {confirmDelete && <Button variant="destructive" size="sm" disabled={!!busy} onClick={() => void run("delete")}>{t("creator_skill.clear")}</Button>}
          </div>
        )}
      </div>
      {draft ? (
        <div className="shrink-0 space-y-2">
          <div className="grid grid-cols-2 gap-2">
            <select className="h-9 min-w-0 truncate rounded-md border bg-background px-1"
              aria-label={t("creator_skill.target")} value={draft.targetId}
              disabled={!!busy} onChange={event => edit({ ...draft, targetId: event.target.value })}>
              {!targets.some(a => a.id === draft.targetId) && <option value={draft.targetId} disabled>{t("creator_skill.targetMissing")}</option>}
              {targets.map(a => <option key={a.id} value={a.id}>{labelFor(a.id)}</option>)}
            </select>
            <select className="h-9 min-w-0 truncate rounded-md border bg-background px-1"
              aria-label={t("creator_skill.recipient")} value={draft.modelId} disabled={!!busy}
              onChange={event => edit({ ...draft, modelId: event.target.value })}>
              {!canSendModel && <option value={draft.modelId} disabled>{t("creator_skill.modelMissing")}</option>}
              {modelOptions.map(m => <option key={m.id} value={m.id}>{m.label}</option>)}
            </select>
          </div>
          {!canSendModel && <p className="text-xs text-muted-foreground">{t("creator_skill.needTools")} <Link className="text-primary" to="/settings/providers">{t("creator_skill.providers")}</Link></p>}
          <Textarea ref={input} autoFocus={!saved} aria-label={t("creator_skill.prompt")} placeholder={t("creator_skill.example")}
            className="max-h-[23dvh] min-h-16" value={draft.prompt} disabled={!!busy || !enabled}
            onChange={event => edit({ ...draft, prompt: event.target.value })}
            onKeyDown={event => {
              if ((event.ctrlKey || event.metaKey) && event.key === "Enter" && !event.nativeEvent.isComposing && runnable) {
                event.preventDefault();
                void run("send");
              }
            }} />
          <div className="flex items-center gap-1">
            <Button size="icon-sm" variant="ghost" aria-label={t("creator_skill.keyboard")} onClick={() => input.current?.blur()}><Keyboard /></Button>
            <span role="status" className="flex-1 text-xs text-muted-foreground">{saved ? t("creator_skill.saved") : ""}</span>
            {record?.canRestore && <Button variant="ghost" size="sm" disabled={!!busy} onClick={() => void run("restore")}>{t("creator_skill.restore")}</Button>}
            <Button disabled={!!busy || !runnable} onClick={() => void run("send")}>
              {busy === "send" ? <LoaderCircle className="animate-spin" /> : <ArrowUp />}{t("creator_skill.send")}
            </Button>
          </div>
        </div>
      ) : record && (
        <div className="flex shrink-0 flex-wrap items-center justify-end gap-2 border-t pt-2">
          {working && <Button variant="outline" disabled={!!busy} onClick={() => void run("stop")}>{t("creator_skill.stop")}</Button>}
          {pendingDecision && <>
            <Button variant="outline" disabled={!!busy} onClick={() => void run("deny")}>{t("creator_skill.deny")}</Button>
            <Button disabled={!!busy || !enabled} onClick={() => void run("allow")}>{t("creator_skill.allow")}</Button>
          </>}
          {revisable && record.canRestore && <Button variant="outline" disabled={!!busy} onClick={() => void run("restore")}>{t("creator_skill.restore")}</Button>}
          {revisable && enabled && <Button variant="outline" disabled={!!busy} onClick={editExisting}>{t("creator_skill.edit")}</Button>}
          {revisable && enabled && conflicts && <Button disabled={!!busy} onClick={() => void run("send")}>{t("creator_skill.compare")}</Button>}
        </div>
      )}
    </>
  );
}
function Review({ record, run, busy }: {
  record: CreatorRecord;
  run: (action: string, proposals: CreatorProposal[]) => Promise<void>;
  busy: boolean;
}) {
  const { t } = useTranslation();
  const [selected, setSelected] = React.useState<string[]>([]);
  const [shown, setShown] = React.useState<Record<string, number>>({});
  const [now, setNow] = React.useState(Date.now);
  React.useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 10_000);
    return () => window.clearInterval(timer);
  }, []);
  const proposals = record.proposals;
  const eligible = proposals.filter(p => p.canApply && !p.individual && p.status === "pending_approval" && p.expiresAt > now);
  const batch = eligible.filter(p => selected.includes(p.id));
  return (
    <section className="divide-y border-y">
      {proposals.map(p => {
        const pending = p.status === "pending_approval";
        const expired = pending && p.expiresAt <= now;
        const available = !busy && pending && !expired && p.canApply;
        const limit = shown[p.id] ?? 32;
        const more = p.diff.length > limit;
        const undoExists = proposals.some(item => item.undoOf === p.id && ["applied", "pending_approval"].includes(item.status));
        return (
          <div key={p.id} className="space-y-2 py-2">
            <div className="flex flex-wrap items-center gap-1.5">
              {eligible.length > 1 && eligible.includes(p) && !more &&
                <Checkbox aria-label={p.title} checked={selected.includes(p.id)} disabled={busy}
                  onCheckedChange={checked => setSelected(old => checked ? [...old, p.id] : old.filter(id => id !== p.id))} />}
              <b className="min-w-0 flex-1">{p.title}</b>
              <span className="text-sm text-primary">
                {t(`creator_proposals.status.${expired ? "expired" : p.status}`, { defaultValue: p.status })}
              </span>
            </div>
            <div className="flex flex-wrap gap-x-2 text-xs text-muted-foreground">
              <span>{t(`creator_proposals.risk.${p.risk}`)}</span>
              {p.individual && pending && <span>{t("creator_skill.individual")}</span>}
              {pending && <span>{t("creator_proposals.expires", { time: new Date(p.expiresAt).toLocaleString() })}</span>}
            </div>
            {p.diff.slice(0, limit).map((line, i) =>
              <div key={i} className="space-y-1">
                <div className="text-xs font-medium text-muted-foreground">{line.path}</div>
                {line.secret ? <span>{t("creator_proposals.secret_hidden")}</span> : <>
                  {line.before != null && <div className="whitespace-pre-wrap text-muted-foreground"><b>{t("creator_skill.before")}　</b>{line.before || t("creator_proposals.empty_value")}</div>}
                  {line.after != null && <div className="whitespace-pre-wrap text-primary"><b>{t("creator_skill.after")}　</b>{line.after || t("creator_proposals.empty_value")}</div>}
                </>}
              </div>)}
            {more && <Button variant="outline" size="sm" onClick={() => setShown({ ...shown, [p.id]: limit + 32 })}>
              {t("creator_skill.moreDiff", { count: p.diff.length - limit })}
            </Button>}
            {p.reason && <p className="text-sm text-muted-foreground">{p.reason}</p>}
            {pending && !expired && (
              <div className="flex flex-wrap items-center justify-end gap-1">
                <Button size="sm" variant="ghost" disabled={busy} onClick={() => void run("cancel", [p])}>{t("creator_proposals.cancel")}</Button>
                <Button size="sm" variant="outline" disabled={busy} onClick={() => void run("reject", [p])}>{t("creator_proposals.reject")}</Button>
                <Button size="sm" disabled={!available || more} onClick={() => void run("approve", [p])}>
                  {p.undoOf ? t("creator_skill.undoConfirm") : t("creator_skill.apply", { count: p.count })}
                </Button>
              </div>
            )}
            {p.status === "applied" && !p.undoOf && !undoExists &&
              <Button size="sm" variant="outline" disabled={busy || record.canRestore} onClick={() => void run("undo", [p])}>
                {t("creator_skill.undo")}
              </Button>}
          </div>
        );
      })}
      {eligible.length > 1 && (
        <div className="space-y-2 pt-2">
          <p className="text-xs text-muted-foreground">{t("creator_skill.batchHint")}</p>
          <Button disabled={busy || !batch.length} onClick={() => void run("approve", batch)}>
            {t("creator_skill.batch", { count: batch.length })}
          </Button>
        </div>
      )}
    </section>
  );
}
