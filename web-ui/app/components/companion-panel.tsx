import * as React from "react";
import { WorkContactContext } from "~/hooks/use-work";
import {
  Check, Clipboard, FileText, FolderKanban, FolderPlus, LoaderCircle,
  MessagesSquare, Settings2, Square, X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { CollaborationSettingsDialog } from "~/components/collaboration-settings";
import { CompressReviewDialog } from "~/components/compress-dialog";
import { ContextManager, type ContextTarget } from "~/components/context-manager";
import { CompanionComposer, emptyDraft, hasDraftBody, restoreCompanionDrafts,
  type CompanionDraft, type UpdateCompanionDraft } from "~/components/companion-composer";
import { ReadingSurface } from "~/components/reading-surface";
import Markdown from "~/components/markdown/markdown";
import { SubagentPreview } from "~/components/message/parts/tool-part";
import { SpecialistMemoryReviews } from "~/components/specialist-memory-reviews";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Sheet, SheetContent, SheetTitle } from "~/components/ui/sheet";
import { companionHistoryRows, type CompanionController, type CompanionReport, type CompanionSnapshot } from "~/hooks/use-companion";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import type { AgyContextPreviewDto } from "~/lib/cli";
import { copyTextToClipboard } from "~/lib/clipboard";
import { stripTitleFromParts } from "~/lib/message-title";
import { panelPosition, restorePanelPosition } from "~/lib/panel-position";
import { cn } from "~/lib/utils";
import api, { ApiError } from "~/services/api";
import type { MessageDto, MessageNodeDto } from "~/types";

const Context = React.createContext<CompanionController | null>(null);
type Message = CompanionSnapshot["messages"][number];

export function AgySpecialistPreview({ preview }: { preview: AgyContextPreviewDto }) {
  const { t } = useTranslation("page");
  if (preview.effectiveMode === "freehand") return null;
  const specialists = preview.controlledSpecialists ?? [];
  const issues = Object.entries(preview.specialistUnavailable ?? {});
  const mode = preview.companionMode;
  if (!mode && !preview.canRequest && !specialists.length && !issues.length) return null;
  const label = mode === "FUSION" ? `Fusion · ${preview.companionName || t("companion.assistant")}`
    : mode === "TRINE" ? `Trine · ${t("companion.steward")}` : mode === "SOLO" ? "Solo" : null;
  const status = preview.canRequest ? t("companion.previewRequest")
    : specialists.map((item) => item.name).join(" · ") ||
      t(mode === "SOLO" ? "companion.previewOff" : "companion.previewNoRequest");
  return (
    <details className="rounded-md border bg-background px-2 py-1 text-xs">
      <summary className="cursor-pointer break-words font-medium">
        {[t("companion.previewTitle"), label, status].filter(Boolean).join(" · ")}
      </summary>
      <div className="max-h-64 space-y-2 overflow-y-auto overscroll-contain break-words pt-2">
        {preview.canRequest && <p>{t("companion.previewSync")}</p>}
        {!preview.canRequest && !specialists.length && !issues.length && <p>{status}</p>}
        {specialists.map((item) => (
          <div key={item.key} className="space-y-0.5">
            <strong>{item.name} ({item.key}) · {item.model}</strong>
            {item.description && <p>{item.description}</p>}
            <p className="text-muted-foreground">{t(item.acceptsContext ? "companion.contextOn" : "companion.contextOff")}</p>
            <p className="break-all font-mono">{item.tools.join(", ") || t("companion.previewText")}</p>
          </div>
        ))}
        {!!issues.length && <strong>{t("companion.state.UNAVAILABLE")}</strong>}
        {issues.map(([key, reason]) => <p key={key}>{key !== "*" && `${key} · `}{reason}</p>)}
      </div>
    </details>
  );
}

export function CompanionToggle({ controller: c }: { controller: CompanionController }) {
  const { t } = useTranslation("page");
  if (!c.id) return null;
  const count = (c.data?.inbox.length ?? 0) + (c.data?.reports.filter((item) => item.current).length ?? 0);
  const label = c.open ? t("companion.back") : c.panelTitle;
  const Icon = c.data?.mode !== "SOLO" ? MessagesSquare : c.data.board ? FolderKanban : FolderPlus;
  return (
    <Button variant={c.open ? "secondary" : "ghost"} size="sm"
      className="relative h-8 max-w-36 shrink-0 gap-1 px-2"
      title={label} aria-label={label} aria-expanded={c.open} onClick={() => c.setOpen(!c.open)}>
      {c.data?.running ? <LoaderCircle className="size-4 animate-spin" /> : <Icon className="size-4" />}
      <span className="hidden truncate sm:inline">{label}</span>
      {!!count && <span className="rounded-full bg-primary px-1.5 text-xs text-primary-foreground">{count}</span>}
      {!count && (c.error || c.data?.problem) &&
        <span className="absolute top-0 right-1 size-2 rounded-full bg-destructive" />}
    </Button>
  );
}

type CompanionDrafts = Record<string, CompanionDraft>;
const DraftContext = React.createContext<[
  CompanionDrafts, React.Dispatch<React.SetStateAction<CompanionDrafts>>,
] | null>(null);

export function CompanionDraftProvider({ children }: React.PropsWithChildren) {
  const state = React.useState<CompanionDrafts>({});
  const [drafts, setDrafts] = state;
  const { t } = useTranslation("page");
  const [storage, setStorage] = React.useState<IDBDatabase>();
  const saved = React.useRef<CompanionDrafts>({});
  const failure = React.useRef(t("companion.storageFailed"));
  failure.current = t("companion.storageFailed");
  React.useEffect(() => {
    if (typeof indexedDB === "undefined") return;
    let active = true;
    let db: IDBDatabase | undefined;
    const open = indexedDB.open("rikkihub-companion-drafts", 1);
    open.onupgradeneeded = () => open.result.createObjectStore("drafts");
    open.onerror = () => toast.error(failure.current);
    open.onsuccess = () => {
      db = open.result;
      if (!active) { db.close(); return; }
      const store = db.transaction("drafts").objectStore("drafts");
      const restored: CompanionDrafts = {};
      const request = store.openCursor();
      request.onerror = () => toast.error(failure.current);
      request.onsuccess = () => {
        const cursor = request.result;
        if (cursor) {
          restored[String(cursor.key)] = { ...cursor.value, reading: false };
          cursor.continue();
        } else if (active) {
          saved.current = restored;
          setDrafts(current => restoreCompanionDrafts(restored, current));
          setStorage(db);
        }
      };
    };
    return () => { active = false; db?.close(); };
  }, [setDrafts]);
  React.useEffect(() => {
    if (!storage) return;
    const changed = Object.entries(drafts).filter(([key, draft]) => saved.current[key] !== draft);
    if (!changed.length) return;
    const transaction = storage.transaction("drafts", "readwrite");
    const store = transaction.objectStore("drafts");
    for (const [key, draft] of changed) {
      if (hasDraftBody(draft) || draft.sending || draft.saved?.length) store.put(draft, key);
      else store.delete(key);
    }
    transaction.onabort = () => { saved.current = {}; toast.error(t("companion.storageFailed")); };
    saved.current = drafts;
  }, [drafts, storage, t]);
  return <DraftContext.Provider value={state}>{children}</DraftContext.Provider>;
}

export function CompanionFrame({ controller: c, assistantId, onOpenBoard, children, progress }: React.PropsWithChildren<{
  progress?: React.ReactNode;
  controller: CompanionController; assistantId?: string; onOpenBoard?: () => void;
}>) {
  const frame = React.useRef<HTMLDivElement>(null);
  const [width, setWidth] = React.useState(0);
  const [drafts, setDrafts] = React.useContext(DraftContext)!;
  React.useEffect(() => {
    const el = frame.current;
    if (!el) return;
    const observer = new ResizeObserver(([entry]) => setWidth(entry.contentRect.width));
    observer.observe(el);
    return () => observer.disconnect();
  }, []);
  const narrow = width < 620;
  const drawer = width >= 620 && width < 940;
  const id = c.id;
  const [settingsChat, setSettingsChat] = React.useState<string>();
  React.useEffect(() => {
    if (!c.open) setSettingsChat(undefined);
  }, [c.open]);
  const handleOpenBoard = onOpenBoard
    ? () => {
        if (narrow || drawer) c.setOpen(false);
        onOpenBoard();
      }
    : undefined;
  const draftKey = c.data?.draftOwner ?? id;
  const [materialViews, setMaterialViews] = React.useState<Record<string, boolean>>({});
  const inMaterial = !!draftKey && (c.materialTarget === c.data?.identity && !!c.materialTarget ||
    (materialViews[draftKey] ?? (!drafts[draftKey]?.text && !!drafts[draftKey + "/material"]?.material)));
  const storageKey = inMaterial ? draftKey + "/material" : draftKey;
  const activeDraft = React.useMemo(() => storageKey && drafts[storageKey] || (inMaterial ? { ...emptyDraft, material: true } : emptyDraft),
    [storageKey, drafts, inMaterial]);
  const content = c.open && id && draftKey ? (<>
    <CompanionPanel progress={narrow || drawer ? progress : undefined} key={draftKey} c={c} assistantId={assistantId} onOpenBoard={handleOpenBoard} draft={activeDraft}
      chatDraft={drafts[draftKey]} onSettings={() => setSettingsChat(id)}
      switchDraft={material => {
        c.setMaterialTarget(undefined);
        setMaterialViews(current => ({ ...current, [draftKey]: material }));
      }}
      update={(value, expected = activeDraft) => {
        if (!storageKey) return;
        if (typeof value === "function") {
          setDrafts(all => {
            const current = all[storageKey];
            if (!current) return all;
            const next = value(current);
            return next === current ? all : { ...all, [storageKey]: next };
          });
          return;
        }
        const key = value.material ? draftKey + "/material" : draftKey;
        if (key !== storageKey) setMaterialViews(current => ({ ...current, [draftKey]: value.material }));
        setDrafts((all) => {
          if ((all[storageKey] ?? activeDraft) !== expected) return all;
          if (key === storageKey) return { ...all, [key]: value };
          const direct = all[key] ?? emptyDraft;
          return { ...all, [storageKey]: { ...expected, reading: false },
            [key]: { ...direct, material: value.material, operationId: value.operationId, recipient: direct.recipient ?? value.recipient,
              rejected: [...direct.rejected ?? [], ...value.rejected ?? []],
              images: [...direct.images, ...value.images], documents: [...direct.documents, ...value.documents] } };
        });
      }} />
    <CollaborationSettingsDialog id={id} scope="conversations" onMaterials={c.openMaterials}
      open={settingsChat === id} onOpenChange={open => setSettingsChat(open ? id : undefined)} />
  </>) : null;
  return (
    <Context.Provider value={c}>
      <div ref={frame} className="flex min-h-0 flex-1 overflow-hidden">
        <div className={cn("flex min-h-0 min-w-0 flex-1 flex-col", narrow && content && "hidden")}>{children}</div>
        {drawer ? (
          <Sheet open={c.open} onOpenChange={c.setOpen}>
            <SheetContent side="right" showCloseButton={false} className="w-[min(480px,94vw)] gap-0 p-0 sm:max-w-none">
              <SheetTitle className="sr-only">{c.panelTitle}</SheetTitle>
              {content}
            </SheetContent>
          </Sheet>
        ) : content ? (
          <aside className={cn("flex min-h-0 min-w-0 flex-col", narrow ? "flex-1" : "w-[40%] max-w-[560px] border-l")}>
            {content}
          </aside>
        ) : null}
      </div>
    </Context.Provider>
  );
}

function revisionText(message: MessageDto, streaming = false) {
  return stripTitleFromParts(message.parts, message.role, streaming)
    .flatMap((part) => part.type === "text" ? [part.text] : []).join("\n\n");
}

export function CompanionRevisionLabel({ node, generatingId, busy, pending, onSelect }: {
  node: MessageNodeDto;
  generatingId?: string | null;
  busy: boolean;
  pending: boolean;
  onSelect: (nodeId: string, index: number, expected: { expectedCurrentId: string; expectedTargetId: string }) => Promise<void>;
}) {
  const { t } = useTranslation("page");
  const c = React.useContext(Context);
  const [selected, setSelected] = React.useState<string>();
  const [switching, setSwitching] = React.useState(false);
  const current = node.messages[node.selectIndex];
  const pairs = React.useMemo(() => node.messages.flatMap((result, index) => {
    const sourceId = result.companionRevision?.originalId;
    if (!sourceId || sourceId === result.id || result.role !== "ASSISTANT") return [];
    const sources = node.messages.filter((item) => item.id === sourceId);
    if (sources.length !== 1 || sources[0].role !== "ASSISTANT" ||
      node.messages.filter((item) => item.id === result.id).length !== 1 ||
      !revisionText(sources[0]).trim()) return [];
    return [{ source: sources[0], result, number: index + 1 }];
  }).reverse(), [node.messages]);
  if (!current) return null;
  const waiting = (message: MessageDto) => message.parts.some((part) =>
    part.type === "tool" && part.approvalState?.type === "pending" && !part.output?.length);
  const label = (message: MessageDto) => {
    const info = message.companionRevision;
    if (!info) return "";
    const title = info.automatic ? t("companion.automatic", { round: info.round, limit: info.limit })
      : t("companion.manual");
    if (info.complete !== false) return title;
    const status = waiting(message) ? t("companion.revisionPending")
      : t(message.id === generatingId ? "companion.revisionRunning" : "companion.revisionIncomplete");
    return `${title} · ${status}`;
  };
  const latest = pairs.find((pair) => pair.source.id === current.id);
  const primary = latest?.result.companionRevision?.complete === false
    ? latest : pairs.find((pair) => pair.result.id === current.id) ?? latest;
  if (!primary) return current.companionRevision ? (
    <p className="my-1 text-xs font-medium text-primary">{label(current)}</p>
  ) : null;
  const pair = pairs.find((item) => item.result.id === selected);
  const blocked = pending || !!c?.data?.approvals?.length || (pair && (waiting(pair.source) || waiting(pair.result)));
  const choose = async (target: MessageDto) => {
    if (target.id === current.id || busy || blocked || switching) return;
    setSwitching(true);
    try {
      await onSelect(node.id, node.messages.findIndex((item) => item.id === target.id), {
        expectedCurrentId: current.id, expectedTargetId: target.id,
      });
      setSelected(undefined);
    } catch (error) {
      toast.error(t(error instanceof ApiError && error.code === 409 ? "companion.changed" : "companion.failed"));
    } finally {
      setSwitching(false);
    }
  };
  return (
    <>
      <button type="button" aria-haspopup="dialog" onClick={() => setSelected(primary.result.id)}
        className="my-2 flex w-full items-center gap-2 rounded-lg bg-primary/5 px-3 py-2 text-left text-xs hover:bg-primary/10">
        <span className="min-w-0 flex-1">
          <strong>{label(primary.result)}</strong>
          <span className="text-muted-foreground"> · {t(primary.result.id === current.id
            ? "companion.preserved" : "companion.viewingOriginal")}</span>
        </span>
        <span className="shrink-0 font-medium text-primary">{t("companion.compare")}</span>
      </button>
      {pair && <Dialog open onOpenChange={(open) => { if (!open) setSelected(undefined); }}>
        <DialogContent className="flex h-[86dvh] flex-col gap-3 overflow-hidden p-4 sm:max-w-5xl">
          <DialogHeader className="pr-6">
            <DialogTitle>{t("companion.compare")}</DialogTitle>
            <DialogDescription>{blocked ? t("companion.revisionPending")
              : t(busy ? "companion.revisionBusy" : "companion.revisionPreview")}</DialogDescription>
          </DialogHeader>
          {pairs.length > 1 ? (
            <select aria-label={t("companion.versions")} value={pair.result.id} disabled={switching}
              className="w-full rounded-md border bg-background px-2 py-1 text-sm"
              onChange={(event) => setSelected(event.target.value)}>
              {pairs.map((choice) => (
                <option key={choice.result.id} value={choice.result.id}>{choice.number} · {label(choice.result)}</option>
              ))}
            </select>
          ) : <p className="text-sm font-medium">{label(pair.result)}</p>}
          <div className="flex min-h-0 flex-1 flex-col gap-3 md:flex-row">
            {[pair.source, pair.result].map((message) => {
              const streaming = generatingId === message.id;
              const text = revisionText(message, streaming);
              return (
                <section key={message.id} className="flex min-h-0 min-w-0 flex-1 flex-col rounded-lg border">
                  <div className="flex min-h-11 items-center justify-between gap-2 border-b bg-muted/40 px-3 text-sm">
                    <strong>{t(message.id === pair.source.id ? "companion.original" : "companion.revised")}</strong>
                    {message.id === current.id ? (
                      <span className="text-xs text-muted-foreground">{t("companion.currentVersion")}</span>
                    ) : (
                      <Button type="button" size="sm" disabled={!!blocked || busy || switching || !text.trim()}
                        onClick={() => void choose(message)}>{t("companion.useVersion")}</Button>
                    )}
                  </div>
                  <div className="min-h-0 flex-1 select-text overflow-auto overscroll-contain p-3 text-sm">
                    {text.trim() ? <Markdown content={text} isAnimating={streaming} allowRawHtml={false} allowCodePreview={false} />
                      : <span className="text-muted-foreground">{t("companion.revisionEmpty")}</span>}
                  </div>
                </section>
              );
            })}
          </div>
        </DialogContent>
      </Dialog>}
    </>
  );
}

export function CompanionReports({ messageId, generating }: { messageId: string; generating: boolean }) {
  const c = React.useContext(Context);
  if (!c?.data) return null;
  return (
    <>
      {!c.open && !c.data.activity?.state.taskId && c.data.activity?.state.anchor === messageId && <CompanionProgress c={c} activity={c.data.activity} />}
      {c.reportsByAnchor.get(messageId)?.map((report) => (
        <ReportCard key={report.id} report={report} c={c} generating={generating} />
      ))}
    </>
  );
}

function CompanionProgress({ c, activity }: {
  c: CompanionController;
  activity: NonNullable<CompanionSnapshot["activity"]>;
}) {
  const { t } = useTranslation("page");
  const [now, setNow] = React.useState(Date.now);
  React.useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, []);
  const { state } = activity;
  const elapsed = Math.floor((activity.elapsedMs + Math.max(0, now - c.updatedAt)) / 1000);
  const role = state.name || c.role;
  const label = state.background ? t("companion.runningInBackground", { role })
    : activity.waiting ? t("companion.waiting", { role })
    : state.active?.length ? t("companion.delegating", { role, names: state.active.join(" · ") })
    : t("companion.working", { role });
  const count = state.queued ?? 0;
  const task = { startedAt: state.startedAt, anchor: state.anchor ?? undefined, taskId: state.taskId ?? undefined };
  return (
    <div className="my-1 flex min-h-10 shrink-0 flex-wrap items-center gap-x-2 rounded-lg bg-primary/5 px-2 py-1 text-xs">
      <LoaderCircle className="size-4 shrink-0 animate-spin text-primary" />
      <span role="status" className="min-w-20 flex-1 break-words">
        {label}{state.background && !!state.active?.length && ` · ${state.active.join(" · ")}`}
        {count > 0 && ` · ${t("companion.queuedCount", { count })}`}
      </span>
      <span className="tabular-nums text-muted-foreground">{elapsed}s</span>
      <Button type="button" variant="ghost" size="sm" disabled={c.busy} className="h-7 shrink-0 px-2"
        key={[state.taskId, state.startedAt, state.anchor].join("/")}
        onClick={() => void c.submit({ action: "stop", ...task, synchronous: state.synchronous })}>
        <Square className="size-3" />{t("companion.stop")}
      </Button>
    </div>
  );
}

function usableFinding(finding: CompanionReport["findings"][number]) {
  return !finding.runStatus || finding.runStatus === "ok";
}

function ReportCard({ report, c, generating }: {
  report: CompanionReport; c: CompanionController; generating: boolean;
}) {
  const { t } = useTranslation("page");
  const [chosen, setChosen] = React.useState(() => {
    const available = report.findings.map((_, i) => i).filter((i) => usableFinding(report.findings[i]));
    const actionable = available.filter((i) => report.findings[i].severity !== "INFO");
    return actionable.length ? actionable : available;
  });
  const [expanded, setExpanded] = React.useState(false);
  const incomplete = report.findings.some((finding) => !usableFinding(finding));
  const critical = report.findings.some((finding) => finding.severity === "CRITICAL");
  const disabled = c.busy || chosen.length === 0;
  return (
    <section className={cn("my-3 overflow-hidden rounded-xl border bg-card text-sm",
      critical ? "border-amber-500/50" : "border-primary/25")}>
      <button type="button" aria-expanded={expanded} onClick={() => setExpanded(!expanded)}
        className="flex w-full items-center gap-2 px-3 py-2 text-left hover:bg-muted/50">
        <FileText className={cn("size-4 shrink-0", critical || incomplete ? "text-amber-600" : "text-primary")} />
        <span className="min-w-0 flex-1 truncate font-medium">
          {t("companion.report", { role: report.specialist || t("companion.steward"), count: report.findings.length })}
          {incomplete && <span className="ml-2 text-amber-700 dark:text-amber-400">{t("companion.incomplete")}</span>}
        </span>
        <span className="text-xs text-muted-foreground">
          {report.current ? t(expanded ? "companion.collapse" : "companion.expand") : t("companion.earlier")}
        </span>
      </button>
      {report.autoReference && (
        <p className="px-3 pb-2 text-xs text-amber-700 dark:text-amber-400">
          {t(report.autoReference === "SUMMARIES" ? "companion.autoSummaries" : "companion.autoFull")}
        </p>
      )}
      {expanded && (
        <div className="space-y-2 border-t p-3">
          {report.findings.map((finding, index) => (
            <div key={index}>
              <label className={cn("flex items-start gap-2", usableFinding(finding) && "cursor-pointer")}>
                {usableFinding(finding) && <input type="checkbox" className="mt-1 accent-primary" checked={chosen.includes(index)}
                  disabled={c.busy} onChange={(event) => setChosen(event.target.checked
                    ? [...chosen, index] : chosen.filter((item) => item !== index))} />}
                <span className="min-w-0 break-words">
                  <span className={cn("mr-2 text-xs font-medium", finding.severity === "CRITICAL" || !usableFinding(finding)
                    ? "text-amber-600 dark:text-amber-400" : "text-muted-foreground")}>
                    {finding.runStatus
                      ? t(`companion.state.${finding.runStatus.toUpperCase()}`, { defaultValue: t("companion.incomplete") })
                      : t(`companion.severity.${finding.severity}`)}
                    {finding.specialist && finding.specialist !== finding.summary && ` · ${finding.specialist}`}
                  </span>
                  {finding.summary}
                  {finding.detail && <span className="mt-1 block whitespace-pre-wrap text-xs text-muted-foreground">{finding.detail}</span>}
                </span>
              </label>
              {finding.runId && <RunDetails id={finding.runId} />}
            </div>
          ))}
          {incomplete && <p className="text-xs text-muted-foreground">{t("companion.incompleteHint")}</p>}
          <div className="flex flex-wrap gap-1 pt-1">
            <Button size="sm" disabled={disabled || !report.current || generating || !!c.data?.running}
              onClick={() => void c.submit({ action: "revise", itemId: report.id, selected: chosen })}>
              {t("companion.revise")}
            </Button>
            <Button size="sm" variant="outline" disabled={disabled || !report.canReference}
              onClick={() => void c.submit({ action: "reference", itemId: report.id, selected: chosen })}>
              {t("companion.reference")}
            </Button>
            <Button size="sm" variant="ghost" disabled={c.busy}
              onClick={() => void c.submit({ action: "ignore", itemId: report.id })}>{t("companion.ignore")}</Button>
          </div>
        </div>
      )}
    </section>
  );
}

function RunDetails({ id, running = false }: { id: string; running?: boolean }) {
  const { t } = useTranslation("page");
  const [copied, setCopied] = React.useState(false);
  const [open, setOpen] = React.useState(false);
  return (
    <div className="mt-1 flex flex-wrap items-center gap-3 text-xs">
      <button type="button" className="min-h-8 font-medium text-primary hover:underline" onClick={() => setOpen(true)}>
        {t("companion.runLog")}
      </button>
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent className="max-h-[85dvh] overflow-y-auto overscroll-contain break-words sm:max-w-2xl">
          <DialogHeader>
            <DialogTitle>{t("companion.runLog")}</DialogTitle>
            <DialogDescription className="break-all font-mono text-xs">{id}</DialogDescription>
          </DialogHeader>
          <SubagentPreview args={null} open={open} running={running} outputContent={null}
            meta={{ logPath: `/subagent_runs/${id}.json`, toolsUsed: [], editedPaths: [] }} />
        </DialogContent>
      </Dialog>
      <button type="button" title={id} className="flex min-h-8 items-center gap-1 text-muted-foreground hover:text-foreground"
      onClick={async () => {
        try {
          await navigator.clipboard.writeText(id);
          setCopied(true);
        } catch {
          window.prompt(t("companion.copy"), id);
        }
      }}>
      {copied ? <Check className="size-3" /> : <Clipboard className="size-3" />}
        {t(copied ? "companion.copied" : "companion.copy")} · {id.slice(0, 8)}
      </button>
    </div>
  );
}

function Contact({ contact, path }: {
  contact: NonNullable<Message["contacts"]>[number]; path: string;
}) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const work = React.useContext(WorkContactContext);
  const sender = work?.live.find(task => !!task.questionId && task.questionId === contact.event && task.conversationId === work.conversationId);
  const [raw, setRaw] = React.useState<{ input: string; output: string }>();
  const [open, setOpen] = React.useState(false);
  return <div className="space-y-1 border-l-2 py-1 pl-2">
    <strong className="text-sm">{t("contact." + contact.action)}</strong>
    {contact.text && <p className="whitespace-pre-wrap select-text">{contact.text}</p>}
    {contact.error && <p className="text-destructive select-text">{contact.error}</p>}
    {sender && <Button variant="outline" size="xs" onClick={() => work?.inspect(sender)}>{t("replyWaiting")}</Button>}
    <Button variant="ghost" size="xs" onClick={async () => {
      if (open) return setOpen(false);
      try {
        if (!raw) setRaw(await api.get<{ input: string; output: string }>(path, { cache: "no-store" }));
        setOpen(true);
      } catch { toast.error(t("readFailed")); }
    }}>{t("contact.raw")}</Button>
    {open && raw && <pre className="max-h-64 overflow-auto whitespace-pre-wrap break-all text-xs select-text">
      {raw.input + "\n\n" + raw.output}
    </pre>}
  </div>;
}

export function OriginalText({ path, excerpt }: { path: string; excerpt: string }) {
  const { t } = useTranslation("page");
  const [full, setFull] = React.useState<string>();
  const [loading, setLoading] = React.useState(false);
  return <div>
    <p className="max-h-64 select-text overflow-y-auto whitespace-pre-wrap break-words">{full ?? excerpt + "…"}</p>
    <Button size="sm" variant="ghost" disabled={loading} onClick={async () => {
      if (full) return setFull(undefined);
      setLoading(true);
      try { setFull((await api.get<{ text: string }>(path, { cache: "no-store" })).text); }
      catch { toast.error(t("companion.readFailed")); }
      finally { setLoading(false); }
    }}>{t(full ? "companion.closePicker" : "companion.full")}</Button>
    {full && <Button size="sm" variant="ghost" onClick={() => void copyTextToClipboard(full)
      .then(() => toast.success(t("companion.copied")), () => toast.error(t("companion.copyFailed")))}>
      {t("companion.copyOriginal")}
    </Button>}
  </div>;
}

function HistoryRow({ message: m, c, inspect }: { message: Message; c: CompanionController; inspect: (anchor: string) => void }) {
  const { t } = useTranslation("page");
  if (m.kind === "FEED" || m.kind === "CHECKPOINT") {
    return (
      <details className="rounded-lg bg-muted/50 px-3 py-2 text-xs text-muted-foreground">
        <summary className="cursor-pointer">{t(m.kind === "FEED" ? "companion.feed" : "companion.checkpoint")}</summary>
        <p className="mt-2 whitespace-pre-wrap break-words">{m.text || t("companion.cleared")}</p>
        {m.kind === "CHECKPOINT" && <Button className="mt-1" size="sm" variant="ghost" disabled={c.busy || c.data?.running}
          onClick={() => void c.submit({ action: "revoke", itemId: m.id })}>{t("companion.revoke")}</Button>}
      </details>
    );
  }
  return (
    <article data-reading-message className={cn("min-w-0 rounded-xl p-3 text-sm", m.kind === "USER" ? "ml-6 bg-muted" : "border bg-card")}>
      <header className="mb-1 flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
        <strong>{m.kind === "USER"
          ? t(`companion.sources.${m.source}`, { defaultValue: t("companion.request") })
          : m.name || t("companion.reply")}</strong>
        <time dateTime={new Date(m.createdAt).toISOString()}>{new Date(m.createdAt).toLocaleString()}</time>
        {m.status && m.status !== "DONE" && <span>{t(`companion.state.${m.status}`, { defaultValue: m.status })}</span>}
        {m.kind === "STEWARD" && <Button size="xs" variant="ghost" onClick={() => inspect(m.id)}>{t("context.records")}</Button>}
      </header>
      {m.hasFullText ? <OriginalText path={`${c.path}/original/${m.id}?seq=${m.seq}`} excerpt={m.text} /> :
        m.text && <p className="rw-body whitespace-pre-wrap break-words">{m.text}</p>}
      {m.contacts?.map(contact => <Contact key={contact.position} contact={contact}
        path={c.path + "/contacts/" + m.seq + "/" + contact.position} />)}
      {!m.text && !m.contacts?.length && !!m.toolCount && !m.tasks.length &&
        <p className="text-muted-foreground">{t("companion.toolCount", { count: m.toolCount })}</p>}
      {m.images > 0 && (
        <div className="mt-2 flex flex-wrap gap-2">
          {Array.from({ length: m.images }, (_, index) => {
            const url = `/api/${c.path}/images/${m.seq}/${index}`;
            return <a key={index} href={url} target="_blank" rel="noreferrer">
              <img loading="lazy" src={url} alt={t("companion.image")} className="size-24 rounded-md object-cover" />
            </a>;
          })}
        </div>
      )}
      {m.tasks.map((task, index) => (
        <details key={index} className="mt-2 rounded-md border p-2 text-xs">
          <summary className="cursor-pointer font-medium">{task.name} · {t(`companion.state.${task.status?.toUpperCase()}`, { defaultValue: task.status ?? "" })}</summary>
          <p className="mt-1 whitespace-pre-wrap break-words">{task.summary}</p>
          {task.runId && <RunDetails id={task.runId} running={m.status === "RUNNING" && task.status === "running"} />}
        </details>
      ))}
    </article>
  );
}

interface BoardTaskDraft {
  title: string;
  task: string;
  keepSolo: boolean;
}

function BoardControl({ c, board, onOpenBoard }: {
  c: CompanionController;
  board: CompanionSnapshot["board"];
  onOpenBoard?: () => void;
}) {
  const { t } = useTranslation("page");
  const { t: tBoard } = useTranslation("board");
  // The companion identity includes the bound board id, even for boards with identical names.
  const key = board ? c.data!.identity : "create";
  const [drafts, setDrafts] = usePanelDraft<Record<string, BoardTaskDraft>>(`board-tasks/${c.id}`);
  const draft = drafts?.[key] ?? { title: board?.name ?? "", task: "", keepSolo: false };
  const { task, title, keepSolo } = draft;
  const [expanded, setExpanded] = React.useState(c.data?.mode === "SOLO");
  const chooseMode = !board && c.data?.automatic;
  const followBoard = !!chooseMode && !keepSolo;
  const previous = Object.entries(drafts ?? {}).filter(([id]) => id !== key || board?.locked);
  const discard = (id: string) => setDrafts(current => {
    if (current?.[id] !== drafts?.[id]) return current;
    const remaining = { ...current };
    delete remaining[id];
    return Object.keys(remaining).length ? remaining : undefined;
  });
  const edit = (patch: Partial<BoardTaskDraft>) => {
    const next = { ...draft, ...patch };
    if (!next.task && (board || !next.title && !next.keepSolo)) discard(key);
    else setDrafts(current => ({ ...current, [key]: next }));
  };
  return (
    <section className="rounded-xl border p-3 text-sm">
      <div className="flex items-center gap-2">
        <button type="button" className="flex min-w-0 flex-1 items-center gap-2 text-left" aria-expanded={expanded}
          onClick={() => setExpanded(!expanded)}>
          {board ? <FolderKanban className="size-4 shrink-0 text-primary" /> : <FolderPlus className="size-4 shrink-0 text-primary" />}
          <span title={board?.name} className="min-w-0 flex-1 truncate font-medium">{board
            ? t("companion.maintainBoard") + " · " + board.name : t("companion.createBoard")}</span>
          <span className="shrink-0 text-xs text-muted-foreground">{t(`companion.boardOwner.${followBoard ? "TRINE" : c.data?.mode}`)}</span>
        </button>
        {board && onOpenBoard ? (
          <Button type="button" variant="outline" size="sm" className="h-7 shrink-0 px-2 text-xs" onClick={onOpenBoard}>
            {tBoard("openBoard")}
          </Button>
        ) : null}
      </div>
      {expanded && (
        <div className="mt-2 space-y-2">
          {board?.panels?.length ? <div className="flex flex-wrap gap-1">{board.panels.map((panel, i) =>
            <span key={i} className="rounded-md bg-muted px-2 py-1 text-xs">{panel}</span>)}</div> : null}
          {board?.lastResult && <p role="status" className="whitespace-pre-wrap text-xs">{board.lastResult}</p>}
          {board?.locked ? <p className="text-muted-foreground">{t("companion.locked")}</p> : (
            <>
              {chooseMode && <label className="flex min-h-10 items-center gap-2 text-xs">
                <input type="checkbox" className="accent-primary" checked={keepSolo}
                  onChange={(event) => edit({ keepSolo: event.target.checked })} />
                <span>{t("companion.keepSolo")}<span className="block text-muted-foreground">{t("companion.autoBoard")}</span></span>
              </label>}
              {!board && <input className="w-full rounded-md border bg-background p-2" aria-label={t("companion.boardName")}
                maxLength={80} placeholder={t("companion.boardName")} value={title}
                onChange={(event) => edit({ title: event.target.value })} />}
              <textarea className="min-h-16 w-full resize-y rounded-md border bg-background p-2" value={task}
                placeholder={t("companion.boardTask")} aria-label={t("companion.boardTask")}
                onChange={(event) => edit({ task: event.target.value })} />
              <Button size="sm" disabled={c.busy || !!c.data?.running || (!board && !title.trim())}
                onClick={async () => {
                  if (await c.submit({
                    action: board ? "board" : "createBoard",
                    boardName: board ? undefined : title.trim(),
                    followBoard,
                    text: task.trim() || t("companion.defaultBoardTask"),
                  })) discard(key);
                }}>
                {t(board ? "companion.updateBoard" : "companion.createAndUpdate")}
              </Button>
            </>
          )}
        </div>
      )}
      {previous.map(([id, saved]) => <details key={id} className="mt-2 text-xs">
        <summary className="cursor-pointer break-words">
          {t("companion.boardDraft")} · {t(id === "create" ? "companion.createBoard" : "companion.maintainBoard")} · {saved.title}
        </summary>
        {id === "create" && saved.keepSolo && <p>{t("companion.keepSolo")}</p>}
        <p className="my-1 select-text whitespace-pre-wrap [overflow-wrap:anywhere]">{saved.task}</p>
        <Button size="xs" variant="outline" onClick={() => void copyTextToClipboard(
          [saved.title, saved.keepSolo && t("companion.keepSolo"), saved.task].filter(Boolean).join("\n"))
          .then(() => toast.success(t("companion.copied")), () => toast.error(t("companion.copyFailed")))}>
          {t("companion.copyText")}
        </Button>
        <Button size="xs" variant="ghost" onClick={() => {
          if (window.confirm(t("companion.discardBoard"))) discard(id);
        }}>{t("companion.clearDraft")}</Button>
      </details>)}
    </section>
  );
}

function Inbox({ c }: { c: CompanionController }) {
  const { t } = useTranslation("page");
  const inbox = c.data?.inbox;
  const rows = React.useRef(new Map<string, HTMLDivElement>());
  const { inboxFocus, setInboxFocus } = c;
  React.useEffect(() => {
    if (!inboxFocus || inboxFocus.chat !== c.id) return;
    const row = rows.current.get(inboxFocus.item);
    if (!row) return;
    row.focus({ preventScroll: true });
    row.scrollIntoView({ block: "center" });
    setInboxFocus(undefined);
  }, [c.id, inbox, inboxFocus, setInboxFocus]);
  if (!inbox?.length) return null;
  const recipient = [c.role, c.data?.model].filter(Boolean).join(" · ");
  return (
    <section className="space-y-1 rounded-xl border bg-muted/40 p-3 text-sm">
      <h3 className="font-medium">{t("companion.inbox")} · {inbox.length}</h3>
      {inbox.map((item) => (
        <div key={item.id} tabIndex={-1} ref={(row) => {
          if (row) rows.current.set(item.id, row);
          else rows.current.delete(item.id);
        }} className="border-t py-2 focus:outline-2 focus:outline-offset-2 focus:outline-primary">
          <div className="text-xs text-muted-foreground">
            {t(item.materialBudget?.held ? "companion.held" : item.blockedBy ? "companion.inboxWaiting"
              : item.blocking ? "companion.overLimit" : item.paused ? "companion.paused" : "companion.queued")}
            {item.images > 0 && ` · ${item.images} ${t("companion.image")}`}
          </div>
          {item.blocking && item.materialBudget && (
            <p className="my-1 text-xs text-amber-700 dark:text-amber-400">
              {t("companion.inboxBudget", {
                required: item.materialBudget.required.toLocaleString(),
                available: item.materialBudget.available.toLocaleString(),
              })}
            </p>
          )}
          {item.hasFullText ? <OriginalText path={`${c.path}/original/${item.id}`} excerpt={item.text} /> :
            <p className="max-h-28 overflow-y-auto whitespace-pre-wrap break-words">{item.text}</p>}
          <div className="mt-1 flex flex-wrap gap-2">
            {item.blocking && <Button size="sm" disabled={c.busy}
              onClick={() => void c.submit({ action: "hold", itemId: item.id, revision: item.revision })}>
              {t("companion.hold")}
            </Button>}
            {item.blockedBy ? <Button variant="outline" size="sm"
              onClick={() => item.blockedBy && c.locateInboxItem(item.blockedBy)}>
              {t("companion.locateBlocker")}
            </Button> : <Button variant="outline" size="sm" disabled={c.busy || c.data?.running || item.canRetry === false}
              onClick={() => {
                if (window.confirm(t("companion.retarget", { role: recipient }))) {
                  void c.submit({ action: "retry", itemId: item.id, revision: item.revision });
                }
              }}>{t("companion.retry")}</Button>}
            {item.text && !item.hasFullText && <Button variant="ghost" size="sm" onClick={async () => {
              try {
                await copyTextToClipboard(item.text);
                toast.success(t("companion.copied"));
              } catch {
                toast.error(t("companion.copyFailed"));
              }
            }}>{t("companion.copyText")}</Button>}
            <Button variant="ghost" size="sm" disabled={c.busy}
              onClick={() => {
                if (window.confirm(t(item.blocking ? "companion.removeContinue" : "companion.removeConfirm"))) {
                  void c.submit({ action: "dismiss", itemId: item.id, revision: item.revision });
                }
              }}>{t("companion.remove")}</Button>
          </div>
        </div>
      ))}
    </section>
  );
}

type CompanionPage = Pick<CompanionSnapshot, "identity" | "messages" | "hasOlder" | "checkpoints">;

function CompanionHistory({ c, data, visible, scroller, follow, inspect }: {
  c: CompanionController;
  data: CompanionSnapshot;
  inspect: (anchor: string) => void;
  visible: boolean;
  scroller: React.RefObject<HTMLDivElement | null>;
  follow: { current: boolean };
}) {
  const { t } = useTranslation("page");
  const { messages, checkpoints, hasOlder, identity } = data;
  const [page, setPage] = React.useState({ rows: messages, hasOlder });
  const [requested, setRequested] = React.useState<number>();
  const [failed, setFailed] = React.useState<number>();
  const [saved, savePosition] = usePanelDraft<ReturnType<typeof panelPosition>>(`companion-position/${c.id}/${identity}`);
  const expanded = React.useRef(!!saved);
  const anchor = React.useRef(saved);
  const [resumeSeq, setResumeSeq] = React.useState(() => saved?.id ? Number(saved.id.split(":")[0]) : undefined);
  const latest = React.useRef<CompanionPage>(data);
  const first = messages[0]?.seq;
  let tail = page.rows.at(-1)?.seq;
  // Revoking trailing checkpoints can free their sequence numbers for new messages.
  for (let i = page.rows.length - 1; i >= 0; i--) {
    const row = page.rows[i];
    if (first == null || row.seq >= first || (row.status !== "RUNNING" &&
      (row.kind !== "CHECKPOINT" || !checkpoints || checkpoints.includes(row.seq)))) break;
    tail = row.seq - 1;
  }
  const gap = hasOlder && tail != null && first != null && first > tail + 1;
  const restoring = hasOlder && first != null && resumeSeq != null && resumeSeq < first;
  const before = gap || restoring ? first : hasOlder ? requested : undefined;
  const after = restoring ? resumeSeq - 1 : gap ? tail : undefined;
  const retry = c.retry;

  React.useLayoutEffect(() => {
    follow.current = !saved;
    return () => {
      const position = follow.current ? undefined : anchor.current;
      if (position !== saved) savePosition(position);
    };
  }, [saved, savePosition, follow]);

  React.useEffect(() => {
    const el = scroller.current;
    if (!el || !visible) return;
    const remember = () => {
      follow.current = el.scrollHeight - el.scrollTop - el.clientHeight < 70;
      anchor.current = follow.current ? undefined : panelPosition(el);
      if (resumeSeq != null) setResumeSeq(undefined);
    };
    el.addEventListener("scroll", remember);
    return () => el.removeEventListener("scroll", remember);
  }, [scroller, follow, visible, resumeSeq]);

  // Polls replace the tail, including rows whose seq was reused after revoking a checkpoint.
  // Keep the previous prefix when the 60-row window advances.
  React.useLayoutEffect(() => {
    latest.current = { identity, messages, checkpoints, hasOlder };
    if (!hasOlder) setRequested(undefined);
    if (!visible) return;
    if (!expanded.current && follow.current) {
      setPage({ rows: messages, hasOlder });
      return;
    }
    if (gap || restoring) return;
    setPage((current) => {
      const live = checkpoints && new Set(checkpoints);
      const prefix = hasOlder && first != null ? current.rows.filter((row) => row.seq < first &&
        (row.kind !== "CHECKPOINT" || !live || live.has(row.seq))) : [];
      return { rows: [...prefix, ...messages], hasOlder: prefix.length ? current.hasOlder : hasOlder };
    });
  }, [identity, messages, checkpoints, first, hasOlder, gap, restoring, visible, follow]);

  React.useLayoutEffect(() => {
    const el = scroller.current;
    if (!el || !visible || restoring) return;
    if (follow.current) el.scrollTop = el.scrollHeight;
    else if (anchor.current) restorePanelPosition(el, anchor.current);
  }, [page, visible, restoring, scroller, follow]);

  // A long disconnect can leave no overlap at all. Walk backwards until the last
  // known row is reached. Ordinary "load older" requests fetch only a single page.
  React.useEffect(() => {
    if (before == null || before === failed || !visible || (!expanded.current && follow.current)) return;
    const controller = new AbortController();
    const { signal } = controller;
    async function load(start: number) {
      let cursor = start;
      const collected = new Map<number, Message>();
      let olderCheckpoints: number[] | undefined;
      let more = false;
      do {
        const result = await api.get<CompanionPage>(`${c.path}?before=${cursor}&limit=100&previews=true`, { signal });
        if (signal.aborted) return;
        if (result.identity !== identity) {
          void retry();
          throw new Error("Companion changed");
        }
        for (const row of result.messages) collected.set(row.seq, row);
        olderCheckpoints = result.checkpoints;
        const next = result.messages[0]?.seq;
        more = result.hasOlder;
        if (!more) break;
        if (next == null || next >= cursor) throw new Error("History cursor did not advance");
        cursor = next;
      } while (after != null && cursor > after + 1);

      const head = latest.current;
      if (signal.aborted || head.identity !== identity || !head.hasOlder ||
        (after != null && head.messages[0]?.seq !== start)) return;
      const live = head.checkpoints && new Set(head.checkpoints);
      const previous = olderCheckpoints && new Set(olderCheckpoints);
      if (after == null && scroller.current) {
        follow.current = false;
        anchor.current = panelPosition(scroller.current);
      }
      setPage((current) => {
        const rows = new Map(current.rows.map((row) => [row.seq, row]));
        for (const [seq, row] of collected) {
          if (restoring || (after != null ? seq > after : !rows.has(seq))) rows.set(seq, row);
        }
        if (after != null) for (const row of head.messages) rows.set(row.seq, row);
        return {
          rows: [...rows.values()].filter((row) => row.kind !== "CHECKPOINT" ||
            ((!live || live.has(row.seq)) && (row.seq >= start || !previous || previous.has(row.seq))))
            .sort((a, b) => a.seq - b.seq),
          hasOlder: after == null ? more : current.hasOlder && more,
        };
      });
      if (restoring) setResumeSeq(undefined);
      if (after == null) setRequested(undefined);
    }
    void load(before).catch(() => {
      if (!signal.aborted) {
        setFailed(before);
        toast.error(t("companion.failed"));
      }
    });
    return () => controller.abort();
  }, [before, after, failed, visible, identity, c.path, follow, scroller, restoring, retry, t]);

  if (!visible) return null;
  const loading = before != null && failed !== before;
  const showRow = (message: Message) => (
    <div key={`${message.seq}:${message.id}`} data-history-seq={message.seq} data-panel-row={`${message.seq}:${message.id}`}>
      <HistoryRow message={message} c={c} inspect={inspect} />
    </div>
  );
  return <>
    {page.hasOlder && <Button size="sm" variant="ghost" disabled={loading || gap} onClick={() => {
      expanded.current = true;
      setFailed(undefined);
      if (!restoring) setRequested(page.rows[0]?.seq);
    }}>{loading && !gap && <LoaderCircle className="size-4 animate-spin" />}{t("companion.older")}</Button>}
    {!page.rows.length && <p className="rounded-lg border border-dashed p-4 text-sm text-muted-foreground">
      {t("companion.empty", { role: c.role })}
    </p>}
    {companionHistoryRows(page.rows).map((row) => gap && row.kind === "CHECKPOINT" && checkpoints && !checkpoints.includes(row.seq)
      ? null : showRow(row))}
    {gap && <Button size="sm" variant="ghost" disabled={loading} onClick={() => setFailed(undefined)}>
      {loading && <LoaderCircle className="size-4 animate-spin" />}{t("companion.reload")}
    </Button>}
    {gap && companionHistoryRows(messages).map(showRow)}
  </>;
}

function CompanionPanel({ c, assistantId, onOpenBoard, draft, chatDraft, update, switchDraft, progress, onSettings }: {
  chatDraft?: CompanionDraft;
  onSettings: () => void;
  switchDraft: (material: boolean) => void;
  progress?: React.ReactNode;
  assistantId?: string;
  onOpenBoard?: () => void;
  c: CompanionController; draft: CompanionDraft; update: UpdateCompanionDraft;
}) {
  const { t } = useTranslation("page");
  const scroller = React.useRef<HTMLDivElement>(null);
  const follow = React.useRef(true);
  const data = c.data;
  const active = !!(data?.running || data?.compressing);
  const [closedReview, setClosedReview] = React.useState<string>();
  const operation = data?.compression?.cliOperationId ?? undefined;
  const reviewing = data?.compression?.status === "awaiting_review";
  const companion = data?.mode !== "SOLO";
  const latest = data?.messages.at(-1);
  const [history, setHistory] = usePanelDraft<boolean>(`companion-history/${c.id}/${data?.identity}`);
  const [context, setContext] = React.useState<ContextTarget>();
  const showHistory = history ?? companion;

  return (
    <div className="flex min-h-0 flex-1 flex-col bg-background">
      <div className="flex min-h-13 flex-wrap items-center gap-1 border-b px-3 py-2">
        <div className="min-w-0 flex-1">
          <h2 className="truncate text-sm font-medium">{c.panelTitle}</h2>
          {data?.model && <p className="truncate text-xs text-muted-foreground">{data.model}</p>}
        </div>
        {active && !data?.activity && <LoaderCircle aria-label={t("companion.state.RUNNING")} className="size-4 animate-spin text-primary" />}
        {data?.compressing && operation && (
          reviewing ? <Button variant="outline" size="sm" onClick={() => setClosedReview(undefined)}>
            {t("conversations.compress.review_open")}
          </Button> : <Button variant="outline" size="sm" onClick={() =>
            void c.reviewCompact(null).catch((error: Error) => toast.error(error.message))}>
            <Square className="size-3"/>{t("companion.stop")}
          </Button>
        )}
        {operation && reviewing && data?.compression?.reviewSummary && c.id && (
          <CompressReviewDialog key={operation} conversationId={c.id} summary={data.compression.reviewSummary}
            compressState={data.compression} onResolve={c.reviewCompact} open={closedReview !== operation}
            onOpenChange={(next) => setClosedReview(next ? undefined : operation)} />
        )}
        {data?.running && !data.activity && <Button variant="outline" size="sm" onClick={() => void c.submit({ action: "stop" })}>
          <Square className="size-3" />{t("companion.stop")}
        </Button>}
        <Button variant="ghost" size="icon-sm" aria-label={t("companion.settings")} onClick={onSettings}>
          <Settings2 className="size-4" />
        </Button>
        <Button variant="ghost" size="icon-sm" aria-label={t("companion.back")} onClick={() => c.setOpen(false)}>
          <X className="size-4" />
        </Button>
      </div>
      {data?.activity && <CompanionProgress c={c} activity={data.activity} />}
      <ReadingSurface scene={data && showHistory ? "chat" : undefined} className="rw-companion flex min-h-0 flex-1 flex-col">
      <div ref={scroller} className="min-h-0 flex-1 space-y-3 overflow-y-auto overscroll-contain p-3">
        {c.error && <Button variant="outline" onClick={() => void c.retry()}>{t("companion.reload")}</Button>}
        {!c.error && !data && <LoaderCircle aria-label={t("companion.state.RUNNING")} className="mx-auto size-5 animate-spin text-primary" />}
        {data && <>
          <BoardControl c={c} board={data.board} onOpenBoard={onOpenBoard} />
          <Inbox c={c} />
          {(data.problem || data.warning) && (
            <p role="status" className="rounded-md border border-amber-500/40 bg-amber-500/10 p-2 text-sm">
              {data.problem || data.warning}
            </p>
          )}
          {(companion || data.messages.length > 0) && (
            <div className="flex flex-wrap items-center gap-1 text-xs text-muted-foreground">
              <button type="button" className="mr-auto p-1" aria-expanded={showHistory} onClick={() => setHistory(!showHistory)}>
                {t(showHistory ? "companion.hideHistory" : "companion.history")}
              </button>
              {companion && <Button variant="ghost" size="sm"
                onClick={() => setContext({ role: "companion", tab: "preview" })}>{t("context.title")}</Button>}
              {companion && data.messages.length > 0 && <>
                {data.canCompress && <Button variant="ghost" size="sm" disabled={active || c.busy}
                  onClick={() => void c.submit({ action: "compress" })}>{t("companion.compress")}</Button>}
                <Button variant="ghost" size="sm" disabled={active || c.busy} onClick={() => {
                  if (window.confirm(t("companion.clearConfirm"))) void c.submit({ action: "clear" });
                }}>{t("companion.clear")}</Button>
              </>}
            </div>
          )}
          <CompanionHistory key={data.identity} c={c} data={data} visible={showHistory}
            inspect={anchor => setContext({ role: "companion", tab: "records", anchor })}
            scroller={scroller} follow={follow} />
          {showHistory && <>
            {companion && latest?.kind === "STEWARD" && ["FAILED", "STOPPED", "INTERRUPTED"].includes(latest.status ?? "") &&
              !active && data.inbox.every((item) => item.materialBudget?.held) && !c.error && (
                <Button type="button" size="sm" variant="outline" disabled={c.busy} onClick={() => {
                  if (window.confirm(t("companion.continueConfirm", { role: c.role }))) {
                    void c.submit({ action: "continue", seq: latest.seq });
                  }
                }}>{t("companion.continue")}</Button>
              )}
          </>}
        </>}
      </div>
      </ReadingSurface>
      {progress}
      <SpecialistMemoryReviews c={c} />
      {context && c.id && data && <ContextManager key={data.identity} conversationId={c.id}
        target={context} busy={active || c.busy} close={() => setContext(undefined)}
        draft={!draft.material && draft.text.trim() && draft.recipient?.identity === (data.draftOwner ?? data.identity)
          ? [{ type: "text", text: draft.text }] : []}
        onCompress={data.canCompress ? () => { setContext(undefined); void c.submit({ action: "compress" }); } : undefined} />}
      {data && companion && <CompanionComposer key={JSON.stringify([draft.material, data.workspaceId, data.workspaceRoot])}
        c={c} assistantId={assistantId} data={data} draft={draft} chatDraft={chatDraft} update={update} switchDraft={switchDraft}
        onSent={() => { follow.current = true; }} />}
    </div>
  );
}
