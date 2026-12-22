import * as React from "react";
import { useBlocker, UNSAFE_DataRouterContext } from "react-router";
import { useTranslation } from "react-i18next";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription, DialogFooter } from "~/components/ui/dialog";
import { toast } from "sonner";
import { copyTextToClipboard } from "~/lib/clipboard";
import { Textarea } from "~/components/ui/textarea";
import { saveBlobAs } from "@overlay/lib/workspace";
import { WorkspaceEditorSession, validFileRevision, type EditorRead, type EditorWriter } from "@overlay/lib/workspace-editor-session";

type LeaveRequest = { action: () => void; cancel?: () => void };
type LeaveHandler = (action: () => void, cancel?: () => void) => void;
const exitHandlers = new Set<LeaveHandler>();
/** Parents use this before hiding/unmounting editor-bearing panels. */
export function requestWorkspaceEditorLeave(action: () => void) {
  const handlers = [...exitHandlers];
  const next = (index: number) => index === handlers.length ? action() : handlers[index](() => next(index + 1));
  next(0);
}
export type WorkspaceEditorGuardEntry = { session: WorkspaceEditorSession; requestLeave: LeaveHandler };
/**
 * Blocks in-app navigation while any of [entries] has unsaved/saving text, asking each in turn.
 * A router supports one blocker at a time: several editors on one page (the two panes) share one guard.
 */
export function WorkspaceEditorRouterGuard({ entries }: { entries: WorkspaceEditorGuardEntry[] }) {
  return React.useContext(UNSAFE_DataRouterContext) ? <RouterGuardInner entries={entries} /> : null;
}
function RouterGuardInner({ entries }: { entries: WorkspaceEditorGuardEntry[] }) {
  const busy = (entry: WorkspaceEditorGuardEntry) => entry.session.dirty || entry.session.status === "saving";
  const entriesRef = React.useRef(entries);
  entriesRef.current = entries;
  const blocker = useBlocker(() => entriesRef.current.some(busy));
  const blocked = blocker.state === "blocked";
  const blockerRef = React.useRef(blocker);
  blockerRef.current = blocker;
  React.useEffect(() => {
    if (!blocked) return;
    const list = entriesRef.current;
    const proceed = () => { const current = blockerRef.current; if (current.state === "blocked") current.proceed(); };
    const reset = () => { const current = blockerRef.current; if (current.state === "blocked") current.reset(); };
    const next = (index: number) => index === list.length ? proceed() : list[index].requestLeave(() => next(index + 1), reset);
    next(0);
  }, [blocked]);
  return null;
}
function RouterGuard({ session, requestLeave }: WorkspaceEditorGuardEntry) {
  return <RouterGuardInner entries={[{ session, requestLeave }]} />;
}

function editorNoticeText(
  session: WorkspaceEditorSession,
  t: (key: string) => string,
  autoSave = false,
): string | null {
  if (session.status === "idle" || (autoSave && session.canSave && session.status !== "error")) return null;
  return t(session.status === "error" && session.errorKey ? session.errorKey : `editor_state.${session.status}`);
}

function isErrorNotice(session: WorkspaceEditorSession): boolean {
  return !session.canSave || session.status === "error";
}

function hasDraftRecovery(session: WorkspaceEditorSession): boolean {
  return ["error", "unknown", "conflict"].includes(session.status);
}

/** [routerGuard] false = the caller renders one [WorkspaceEditorRouterGuard] for several sessions. */
export function useWorkspaceEditorSession(writer: EditorWriter, autoSave = false, routerGuard = true) {
  const { t } = useTranslation("workspace");
  const [session] = React.useState(() => new WorkspaceEditorSession(writer));
  session.writer = writer;
  const [, render] = React.useReducer(n => n + 1, 0);
  React.useEffect(() => session.subscribe(render), [session]);
  const dataRouter = React.useContext(UNSAFE_DataRouterContext);
  const [leave, setLeave] = React.useState<LeaveRequest | null>(null);
  const requestLeave = React.useCallback((action: () => void, cancel?: () => void) => {
    if (session.dirty || session.status === "saving") setLeave({ action, cancel });
    else action();
  }, [session]);
  React.useEffect(() => { exitHandlers.add(requestLeave); return () => { exitHandlers.delete(requestLeave); }; }, [requestLeave]);
  React.useEffect(() => {
    if (!autoSave || !session.dirty || !session.canAutoSave || leave) return;
    const timer = setTimeout(() => void session.save(), 800);
    return () => clearTimeout(timer);
  }, [autoSave, session, session.source, session.status, leave]);
  React.useEffect(() => {
    const beforeUnload = (event: BeforeUnloadEvent) => {
      if (session.dirty || session.status === "saving") { event.preventDefault(); event.returnValue = ""; }
    };
    // No unmount flush. Only pagehide may make a best-effort CAS write; keep dirty until
    // a known response arrives. Never retry conflict/unknown/rejected background writes.
    const pagehide = () => { if (autoSave && session.dirty && session.canAutoSave) void session.save(true); };
    window.addEventListener("beforeunload", beforeUnload);
    window.addEventListener("pagehide", pagehide);
    return () => { window.removeEventListener("beforeunload", beforeUnload); window.removeEventListener("pagehide", pagehide); };
  }, [session, autoSave]);
  const finishLeave = () => { const action = leave?.action; setLeave(null); action?.(); };
  const cancelLeave = () => { leave?.cancel?.(); setLeave(null); };
  const noticeText = editorNoticeText(session, t, autoSave);
  const notice = noticeText ? (
    <p role="status" className={isErrorNotice(session) ? "shrink-0 px-3 py-1 text-xs text-destructive" : "shrink-0 px-3 py-1 text-xs text-muted-foreground"}>
      {noticeText}
    </p>
  ) : null;
  const guard = <>
    {dataRouter && routerGuard ? <RouterGuard session={session} requestLeave={requestLeave} /> : null}
    <Dialog open={leave !== null} onOpenChange={open => { if (!open) cancelLeave(); }}>
      <DialogContent>
        <DialogHeader><DialogTitle>{t("editor_state.leave_title")}</DialogTitle><DialogDescription>{t("editor_state.leave_desc")}</DialogDescription></DialogHeader>
        <DialogFooter>
          <Button variant="outline" onClick={cancelLeave}>{t("files.cancel")}</Button>
          <Button variant="destructive" disabled={session.status === "saving"} onClick={() => { session.discard(); finishLeave(); }}>{t("editor_state.discard")}</Button>
          <Button disabled={!session.canSave || session.status === "saving"} onClick={async () => { if (await session.save()) finishLeave(); }}>{t("files.save")}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  </>;
  return { session, requestLeave, notice, guard };
}
export function useEditorDialogViewport(open: boolean) {
  const [style, setStyle] = React.useState<React.CSSProperties>();
  React.useLayoutEffect(() => {
    const viewport = window.visualViewport;
    if (!open || !viewport) return;
    const measure = () => setStyle({ maxHeight: viewport.height - 12, top: viewport.offsetTop + viewport.height / 2 });
    measure();
    viewport.addEventListener("resize", measure);
    viewport.addEventListener("scroll", measure);
    return () => {
      viewport.removeEventListener("resize", measure);
      viewport.removeEventListener("scroll", measure);
    };
  }, [open]);
  return style;
}

export function WorkspaceDraftRecovery({
  session, read, onSaved, className = "flex shrink-0 flex-wrap gap-1 px-2 pb-1",
}: {
  session: WorkspaceEditorSession;
  read?: () => Promise<EditorRead>;
  onSaved?: () => void;
  className?: string;
}) {
  const { t } = useTranslation("workspace");
  const [open, setOpen] = React.useState(false);
  const [current, setCurrent] = React.useState<EditorRead | null>(null);
  const [error, setError] = React.useState(false);
  const loadSeqRef = React.useRef(0);
  React.useEffect(() => () => { ++loadSeqRef.current; }, []);
  const handleOpenChange = (next: boolean) => {
    if (!next) ++loadSeqRef.current;
    setOpen(next);
  };
  const load = async () => {
    const seq = ++loadSeqRef.current;
    setOpen(true);
    setError(false);
    setCurrent(null);
    try {
      const next = await read!();
      if (seq === loadSeqRef.current) setCurrent(next);
    } catch {
      if (seq === loadSeqRef.current) setError(true);
    }
  };
  if (!hasDraftRecovery(session)) return null;
  return (
    <div className={className}>
      <Button size="sm" variant="ghost" className="h-7 px-2 text-xs" onClick={async () => {
        try {
          await copyTextToClipboard(session.source);
          toast.success(t("lansync.copied"));
        } catch { toast.error(t("files.copy_failed")); }
      }}>{t("editor_state.copy_draft")}</Button>
      <Button size="sm" variant="ghost" className="h-7 px-2 text-xs" onClick={() =>
        saveBlobAs(new Blob([session.source], { type: "text/plain;charset=utf-8" }), session.path.split("/").pop()!)
      }>{t("editor_state.save_copy")}</Button>
      {read && <Button variant="outline" size="sm" className="h-7 px-2 text-xs" onClick={() => void load()}>{t("editor_state.compare")}</Button>}
      <Dialog open={open} onOpenChange={handleOpenChange}>
        <DialogContent className="flex max-h-[90dvh] flex-col overflow-y-auto sm:max-w-3xl">
          <DialogHeader>
            <DialogTitle className="break-all pr-6 text-sm">{session.path}</DialogTitle>
            <DialogDescription>{t("editor_state.merge")}</DialogDescription>
          </DialogHeader>
          {error ? <p role="alert" className="text-destructive">{t("files.load_failed")}</p>
            : !current ? <p role="status">{t("list.loading")}</p>
            : <div className="grid gap-3 sm:grid-cols-2">
              <label className="text-sm">{t("lansync.current")}
                <Textarea readOnly className="h-[30dvh] field-sizing-fixed" value={current.content} />
              </label>
              <label className="text-sm">{t("editor_state.draft")}
                <Textarea className="h-[30dvh] field-sizing-fixed" value={session.source} onChange={(event) => session.change(event.target.value)} />
              </label>
            </div>}
          <DialogFooter className="flex-row flex-wrap">
            <Button variant="outline" onClick={() => handleOpenChange(false)}>{t("lansync.close")}</Button>
            {error && <Button variant="outline" onClick={() => void load()}>{t("chat_panel.retry")}</Button>}
            {current?.editable && validFileRevision(current.revision) && <Button onClick={async () => {
              handleOpenChange(false);
              const draft = session.source;
              session.discard();
              session.load(current);
              session.change(draft);
              if (await session.save()) {
                toast.success(t("files.saved"));
                onSaved?.();
              }
            }}>{t("lansync.save_merged")}</Button>}
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}

export function WorkspaceEditorDialogFooter({
  session,
  read,
  recoveryKey,
  extraNotice,
  onSaved,
  children,
}: {
  session: WorkspaceEditorSession;
  read?: () => Promise<EditorRead>;
  recoveryKey?: string;
  extraNotice?: React.ReactNode;
  onSaved?: () => void;
  children: React.ReactNode;
}) {
  const { t } = useTranslation("workspace");
  const text = editorNoticeText(session, t);
  const recovery = hasDraftRecovery(session);
  const hasStatus = Boolean(text || extraNotice || recovery);
  return (
    <DialogFooter className="shrink-0 flex-row flex-wrap items-center justify-end gap-x-2 gap-y-1.5 bg-background">
      {hasStatus ? (
        <div className="mr-auto flex min-w-0 max-w-full flex-wrap items-center gap-x-2 gap-y-1 sm:flex-1">
          {extraNotice}
          {text ? (
            <p
              role="status"
              className={
                isErrorNotice(session)
                  ? "min-w-0 text-xs leading-snug text-destructive"
                  : "min-w-0 text-xs leading-snug text-muted-foreground"
              }
            >
              {text}
            </p>
          ) : null}
          {recovery ? (
            <WorkspaceDraftRecovery
              key={recoveryKey ?? session.path}
              session={session}
              read={read}
              onSaved={onSaved}
              className="flex flex-wrap items-center gap-1"
            />
          ) : null}
        </div>
      ) : null}
      <div className="ml-auto flex shrink-0 flex-wrap items-center justify-end gap-2">
        {children}
      </div>
    </DialogFooter>
  );
}
