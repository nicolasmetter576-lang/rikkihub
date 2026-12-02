import * as React from "react";

import { replaceEqualDeep, useMutation, useQuery, useQueryClient, type QueryClient } from "@tanstack/react-query";
import { Lock, MoreVertical } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuTrigger } from "~/components/ui/dropdown-menu";
import { ConfirmDeleteDialog, CreateNameDialog } from "@overlay/components/settings/settings-ui";
import { DiffLinesView } from "@overlay/components/workspace/workspace-book-history";
import {
  applyLinkedBranchChoice,
  bookApi,
  bookBranchesQueryKey,
  bookLocksQueryKey,
  bookQueryKey,
  branchApiErrorKey,
  branchBlockChoice,
  branchDisplayName,
  branchRemovesLockedPassage,
  canSubmitBranchMerge,
  unresolvedBranchConflicts,
  type BranchChoices,
  type BranchMerge,
  type BranchMergeBlock,
  type BranchMergeChoice,
  type BranchPendingReplace,
  type BranchSummary,
  type BranchWriteResult,
} from "@overlay/lib/book";
import { workspaceApi } from "@overlay/lib/workspace";
import type { WorkspaceEditorSession } from "@overlay/lib/workspace-editor-session";

const branchFileChanges = new EventTarget();

export function useBookBranches(workspaceId: string, enabled = true) {
  return useQuery({
    queryKey: bookBranchesQueryKey(workspaceId),
    queryFn: () => bookApi.branches(workspaceId),
    enabled,
    retry: false,
  });
}

function refreshBook(queryClient: QueryClient, workspaceId: string, ...paths: string[]) {
  void queryClient.invalidateQueries({ queryKey: bookQueryKey(workspaceId), exact: true });
  void queryClient.invalidateQueries({ queryKey: bookBranchesQueryKey(workspaceId), exact: true });
  void queryClient.invalidateQueries({ queryKey: bookLocksQueryKey(workspaceId), exact: true });
  for (const path of paths) {
    branchFileChanges.dispatchEvent(new Event(`${workspaceId}:${path}`));
  }
}

export function useBranchFileRefresh(workspaceId: string, path: string | undefined, session: WorkspaceEditorSession) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  React.useEffect(() => {
    if (!path) return;
    const event = `${workspaceId}:${path}`;
    let request = 0;
    const refresh = async () => {
      if (session.path !== path || session.dirty || session.status === "saving") return;
      const revision = session.revision;
      const current = ++request;
      try {
        const file = await workspaceApi.readFile(workspaceId, "FILES", path);
        if (current === request && session.path === path && session.revision === revision && revision !== file.revision) {
          if (session.load(file)) void queryClient.invalidateQueries({ queryKey: [...bookLocksQueryKey(workspaceId), path], exact: true });
        }
      } catch {
        if (current === request) toast.error(t("files.load_failed"));
      }
    };
    branchFileChanges.addEventListener(event, refresh);
    return () => {
      ++request;
      branchFileChanges.removeEventListener(event, refresh);
    };
  }, [workspaceId, path, session, t, queryClient]);
}

export function WorkspaceBranchEditorBar({
  workspaceId, path, onOpenFile, beforeBranchAction,
}: {
  workspaceId: string;
  path: string;
  onOpenFile?: (path: string) => void;
  beforeBranchAction?: () => Promise<boolean>;
}) {
  const { t } = useTranslation("workspace");
  const query = useBookBranches(workspaceId);
  const branch = query.data?.branches.find(item => item.path === path);
  const [merging, setMerging] = React.useState(false);
  const [preparing, setPreparing] = React.useState(false);
  const prepare = async (action: () => void) => {
    if (!beforeBranchAction || preparing) return;
    setPreparing(true);
    try {
      if (await beforeBranchAction()) action();
      else toast.error(t("book.branch.save_first"));
    } finally {
      setPreparing(false);
    }
  };
  const label = t("book.branch.file_label", { name: branch?.name ?? branchDisplayName(path) });
  return (
    <>
      <div className="flex min-h-7 shrink-0 items-center gap-1 border-b bg-muted/40 px-2 text-xs">
        <span className="min-w-0 flex-1 truncate text-muted-foreground" title={label}>{label}</span>
        {branch && onOpenFile ? <Button size="sm" variant="ghost" className="h-6 px-1.5 text-xs"
          disabled={preparing || !beforeBranchAction} onClick={() => void prepare(() => onOpenFile(branch.chapterPath))}>
          {t("book.branch.back_to_main")}
        </Button> : null}
        {branch ? <Button size="sm" variant="ghost" className="h-6 px-1.5 text-xs"
          disabled={preparing || !beforeBranchAction} onClick={() => void prepare(() => setMerging(true))}>
          {t("book.branch.merge")}
        </Button> : null}
      </div>
      {merging && branch ? (
        <WorkspaceBookBranchMergeDialog workspaceId={workspaceId} branchId={branch.id} onClose={() => setMerging(false)} />
      ) : null}
    </>
  );
}

function useBranchWriteToast(workspaceId: string, branchId: string) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  return ({ beforeSha, writtenRevision }: BranchWriteResult, path: string, message: string) => {
    refreshBook(queryClient, workspaceId, path);
    toast.success(t(message), {
      duration: 8000,
      style: beforeSha && writtenRevision ? { pointerEvents: "auto" } : undefined,
      action: beforeSha && writtenRevision ? {
        label: t("book.branch.undo"),
        onClick: async () => {
          try {
            const result = await bookApi.undoBranchWrite(workspaceId, branchId, beforeSha, writtenRevision);
            if (result.outcome === "ok") {
              refreshBook(queryClient, workspaceId, path);
              toast.success(t("book.branch.undone"));
            } else {
              toast.error(t(`book.branch.${result.outcome}`));
            }
          } catch (error) {
            toast.error(t(branchApiErrorKey(error)));
          }
        },
      } : undefined,
    });
  };
}

export function BranchTableRetry({ workspaceId, onReload }: { workspaceId: string; onReload?: () => void }) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const reload = useMutation({
    mutationFn: () => bookApi.reloadBranches(workspaceId),
    onSuccess: (result) => {
      queryClient.setQueryData(bookBranchesQueryKey(workspaceId), result);
      onReload?.();
    },
    onError: (error) => toast.error(t(branchApiErrorKey(error))),
  });
  return (
    <div role="status" className="flex items-center justify-between gap-2 rounded-lg border border-destructive/40 px-3 py-1 text-xs text-destructive">
      {t("book.branch.broken")}
      <Button size="sm" variant="ghost" disabled={reload.isPending} onClick={() => reload.mutate()}>{t("book.retry")}</Button>
    </div>
  );
}

export function WorkspaceBookBranchesDialog({
  workspaceId,
  chapter,
  onOpenFile,
  onHistory,
  onMerge,
  onClose,
  startWithCreate = false,
}: {
  workspaceId: string;
  chapter: { path: string; title: string };
  onOpenFile: (path: string) => void;
  onHistory: (path: string) => void;
  onMerge: (branch: BranchSummary) => void;
  onClose: () => void;
  startWithCreate?: boolean;
}) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const query = useBookBranches(workspaceId);
  const branches = query.data?.branches.filter(branch => branch.chapterPath === chapter.path) ?? [];
  const [naming, setNaming] = React.useState(startWithCreate);
  const create = useMutation({
    mutationFn: (name: string) => bookApi.createBranch(workspaceId, { path: chapter.path, name }),
    onSuccess: () => {
      refreshBook(queryClient, workspaceId);
      setNaming(false);
    },
    onError: (error) => {
      if (branchApiErrorKey(error) === "book.branch.broken") void query.refetch();
    },
  });
  return (
    <Dialog open onOpenChange={open => { if (!open) onClose(); }}>
      <DialogContent className="flex max-h-[85svh] flex-col gap-3 sm:max-w-xl">
        <DialogHeader>
          <DialogTitle>{t("book.branch.file_label", { name: chapter.title })}</DialogTitle>
        </DialogHeader>
        {query.data?.broken ? <BranchTableRetry workspaceId={workspaceId} /> : null}
        <Button size="sm" variant="outline" className="self-start" disabled={!query.data || query.data.broken} onClick={() => {
          create.reset();
          setNaming(true);
        }}>{t("book.branch.create")}</Button>
        <div className="min-h-0 overflow-auto">
          {query.isError ? (
            <div className="flex items-center justify-between gap-2 text-sm">
              {t(branchApiErrorKey(query.error))}
              <Button size="sm" variant="ghost" onClick={() => void query.refetch()}>{t("book.retry")}</Button>
            </div>
          ) : !query.data ? (
            <p className="text-sm text-muted-foreground">{t("list.loading")}</p>
          ) : branches.length ? (
            <div className="divide-y rounded-xl border">
              {branches.map(branch => (
                <WorkspaceBookBranchRow key={branch.id} workspaceId={workspaceId} branch={branch}
                  onOpenFile={onOpenFile} onMerge={onMerge} onHistory={onHistory} onReplaced={onClose}
                />
              ))}
            </div>
          ) : !query.data.broken ? (
            <p className="text-sm text-muted-foreground">{t("book.branch.empty")}</p>
          ) : null}
        </div>
      </DialogContent>
      <CreateNameDialog
        open={naming}
        onOpenChange={open => { if (!create.isPending) setNaming(open); }}
        title={t("book.branch.create")}
        placeholder={t("book.branch.name")}
        submitLabel={t("book.branch.create")}
        loading={create.isPending}
        onSubmit={name => { if (!create.isPending) create.mutate(name); }}
        extra={create.isError ? <p role="alert" className="text-xs text-destructive">{t(branchApiErrorKey(create.error))}</p> : null}
      />
    </Dialog>
  );
}

export function WorkspaceBookBranchRow({
  workspaceId,
  branch,
  onOpenFile,
  onMerge,
  onHistory,
  onReplaced,
}: {
  workspaceId: string;
  branch: BranchSummary;
  onOpenFile: (path: string) => void;
  onMerge?: (branch: BranchSummary) => void;
  onHistory?: (path: string) => void;
  onReplaced?: () => void;
}) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const [action, setAction] = React.useState<"rename" | "delete" | "replace" | null>(null);
  const rename = useMutation({
    mutationFn: (name: string) => bookApi.renameBranch(workspaceId, branch.id, name),
    onSuccess: () => {
      refreshBook(queryClient, workspaceId);
      setAction(null);
    },
  });
  const change = useMutation({
    mutationFn: async (op: "delete" | "promote") => {
      if (op === "delete") {
        await bookApi.deleteBranch(workspaceId, branch.id);
        return null;
      }
      return bookApi.promoteBranch(workspaceId, branch.id);
    },
    onSuccess: (result) => {
      refreshBook(queryClient, workspaceId);
      setAction(null);
      toast.success(result ? t("book.branch.promoted", { path: result.path }) : t("book.branch.deleted"));
    },
    onError: (error) => toast.error(t(branchApiErrorKey(error))),
  });
  const formatTime = (time: number) => new Date(time).toLocaleString(undefined, { dateStyle: "short", timeStyle: "short" });
  const source = branch.forkedFromHistoryAt != null
    ? t("book.branch.history_source", { time: formatTime(branch.forkedFromHistoryAt) })
    : branch.baseMissing
      ? t("book.branch.external_source")
      : t("book.branch.current_source", { time: formatTime(branch.baseAt) });

  return (
    <div className="flex min-h-12 items-center gap-1 px-3 py-1">
      <button type="button" className="min-w-0 flex-1 rounded py-1 text-left hover:bg-muted/50" onClick={() => onOpenFile(branch.path)}>
        <span className="block truncate text-sm">{branch.name}</span>
        <span className="block truncate text-xs text-muted-foreground" title={source}>
          {branch.orphaned ? `${branch.chapterTitle} · ` : ""}{t("book.branch.words", { count: branch.words })} · {formatTime(branch.modifiedAt)} · {source}
        </span>
      </button>
      {onMerge ? <Button size="sm" variant="ghost" onClick={() => onMerge(branch)}>{t("book.branch.merge")}</Button> : null}
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button size="icon" variant="ghost" className="size-7" disabled={change.isPending} aria-label={t("book.more")}>
            <MoreVertical className="size-4" />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end">
          {branch.orphaned ? (
            <DropdownMenuItem onSelect={() => change.mutate("promote")}>{t("book.branch.promote")}</DropdownMenuItem>
          ) : (
            <>
              <DropdownMenuItem onSelect={() => onMerge?.(branch)}>{t("book.branch.merge_title")}</DropdownMenuItem>
              <DropdownMenuItem onSelect={() => setAction("replace")}>{t("book.branch.replace_main")}</DropdownMenuItem>
              <DropdownMenuItem onSelect={() => onHistory?.(branch.path)}>{t("book.history_title")}</DropdownMenuItem>
              <DropdownMenuItem onSelect={() => { rename.reset(); setAction("rename"); }}>{t("book.branch.rename")}</DropdownMenuItem>
            </>
          )}
          <DropdownMenuItem variant="destructive" onSelect={() => setAction("delete")}>{t("book.branch.delete")}</DropdownMenuItem>
        </DropdownMenuContent>
      </DropdownMenu>
      {action === "rename" ? (
        <CreateNameDialog
          open
          onOpenChange={open => { if (!open && !rename.isPending) setAction(null); }}
          title={t("book.branch.rename")}
          placeholder={t("book.branch.name")}
          initialName={branch.name}
          submitLabel={t("files.confirm")}
          onSubmit={name => { if (!rename.isPending) rename.mutate(name); }}
          loading={rename.isPending}
          extra={rename.isError ? <p role="alert" className="text-xs text-destructive">{t(branchApiErrorKey(rename.error))}</p> : null}
        />
      ) : null}
      {action === "delete" ? (
        <ConfirmDeleteDialog
          open
          onOpenChange={open => { if (!open && !change.isPending) setAction(null); }}
          title={t("book.branch.delete")}
          description={t("book.branch.delete_confirm", { name: branch.name })}
          onConfirm={() => { if (!change.isPending) change.mutate("delete"); }}
          loading={change.isPending}
        />
      ) : null}
      {action === "replace" ? (
        <BranchReplaceDialog workspaceId={workspaceId} branchId={branch.id} branchName={branch.name}
          onClose={() => setAction(null)} onReplaced={onReplaced}
        />
      ) : null}
    </div>
  );
}

function BranchReplaceDialog({
  workspaceId, branchId, branchName, onClose, onReplaced,
}: {
  workspaceId: string;
  branchId: string;
  branchName: string;
  onClose: () => void;
  onReplaced?: () => void;
}) {
  const { t } = useTranslation("workspace");
  const done = useBranchWriteToast(workspaceId, branchId);
  const query = useQuery({
    queryKey: [...bookBranchesQueryKey(workspaceId), branchId, "replace-preview"],
    queryFn: () => bookApi.branchReplacePreview(workspaceId, branchId),
    retry: false,
  });
  const preview = query.data;
  const write = useMutation({
    mutationFn: (revisions: { chapterRevision: string; branchRevision: string }) =>
      bookApi.replaceMainWithBranch(workspaceId, branchId, revisions),
    onSuccess: (result) => {
      if (result.outcome === "ok" && preview) {
        done(result, preview.chapterPath, "book.branch.replaced");
        onClose();
        onReplaced?.();
      } else if (result.outcome !== "ok") {
        toast.error(t(`book.branch.${result.outcome}`));
        if (result.outcome === "conflict" || result.outcome === "locked") void query.refetch();
      }
    },
    onError: (error) => {
      const key = branchApiErrorKey(error);
      toast.error(t(key));
      if (key === "book.branch.conflict") void query.refetch();
    },
  });
  return (
    <Dialog open onOpenChange={open => { if (!open && !write.isPending) onClose(); }}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{t("book.branch.replace_main")}</DialogTitle>
          <DialogDescription>{t("book.branch.replace_confirm", { name: branchName })}</DialogDescription>
        </DialogHeader>
        {query.isError ? (
          <p role="alert" className="text-sm text-destructive">{t(branchApiErrorKey(query.error))}</p>
        ) : preview ? (
          <div className="space-y-2 text-sm">
            {preview.chapterLocked ? <BranchLockNote text={t("book.branch.locked")} /> : null}
            <p>{preview.chapterChangesSinceFork == null
              ? t("book.branch.replace_unknown_changes")
              : t("book.branch.chapter_changes", { count: preview.chapterChangesSinceFork })}</p>
            {preview.passageLockCount > 0 ? <BranchLockNote text={t("book.branch.replace_passage_locks", { count: preview.passageLockCount })} /> : null}
          </div>
        ) : <p className="text-sm text-muted-foreground">{t("list.loading")}</p>}
        <DialogFooter>
          <Button variant="outline" disabled={write.isPending} onClick={onClose}>{t("book.cancel")}</Button>
          <Button disabled={!preview || preview.chapterLocked || query.isFetching || query.isError || write.isPending} onClick={() => {
            if (preview) write.mutate({ chapterRevision: preview.chapterRevision, branchRevision: preview.branchRevision });
          }}>{t("book.branch.replace_main")}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function BranchPendingReplaceDialog({
  step, onClose, onApply,
}: {
  step: BranchPendingReplace;
  onClose: () => void;
  onApply: (starts: number[]) => void;
}) {
  const { t } = useTranslation("workspace");
  const [selected, setSelected] = React.useState(() => new Set(step.hits.map(hit => hit.start)));
  return (
    <Dialog open onOpenChange={open => { if (!open) onClose(); }}>
      <DialogContent className="flex max-h-[85svh] flex-col gap-3 sm:max-w-xl">
        <DialogHeader>
          <DialogTitle>{t("book.branch.preview_replace")}</DialogTitle>
          <DialogDescription>{step.summary}</DialogDescription>
        </DialogHeader>
        {step.partial ? <p className="text-sm">{t("book.branch.partial_replace")}</p> : null}
        <div className="min-h-0 divide-y overflow-auto rounded-lg border">
          {step.hits.map(hit => (
            <label key={hit.start} className="flex cursor-pointer items-baseline gap-2 px-2 py-1.5 text-sm hover:bg-muted/50">
              <input type="checkbox" checked={selected.has(hit.start)} onChange={event => {
                const next = new Set(selected);
                if (event.target.checked) next.add(hit.start);
                else next.delete(hit.start);
                setSelected(next);
              }} />
              <span className="shrink-0 tabular-nums text-xs text-muted-foreground">{hit.line}</span>
              <span className="min-w-0 break-words">{hit.before}<mark className="rounded bg-primary/20 text-foreground">{hit.match}</mark>{hit.after}</span>
            </label>
          ))}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{t("book.cancel")}</Button>
          <Button onClick={() => onApply([...selected])}>{t("book.branch.apply_replace", { count: selected.size })}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function WorkspaceBookBranchMergeDialog({
  workspaceId, branchId, onClose,
}: {
  workspaceId: string;
  branchId: string;
  onClose: () => void;
}) {
  const { t } = useTranslation("workspace");
  const queryClient = useQueryClient();
  const done = useBranchWriteToast(workspaceId, branchId);
  const [merge, setMerge] = React.useState<BranchMerge | null>(null);
  const [choices, setChoices] = React.useState<BranchChoices>({});
  const [busy, setBusy] = React.useState(true);
  const [errorKey, setErrorKey] = React.useState<string | null>(null);
  const [pending, setPending] = React.useState<BranchPendingReplace | null>(null);
  const [confirm, setConfirm] = React.useState<"discard" | "remove-locked" | "replace" | null>(null);
  const blocksRef = React.useRef(new Map<number, HTMLElement>());
  const lastJump = React.useRef(-1);
  const read = React.useCallback(() => bookApi.branchMerge(workspaceId, branchId), [workspaceId, branchId]);

  React.useEffect(() => {
    let active = true;
    read().then(
      result => { if (active) setMerge(result); },
      error => { if (active) setErrorKey(branchApiErrorKey(error)); },
    ).finally(() => { if (active) setBusy(false); });
    return () => { active = false; };
  }, [read]);

  const update = (result: BranchMerge) => {
    setMerge(result);
    setErrorKey(null);
    const same = merge &&
      merge.chapterRevision === result.chapterRevision && merge.branchRevision === result.branchRevision &&
      merge.baseSha === result.baseSha && replaceEqualDeep(merge.blocks, result.blocks) === merge.blocks;
    if (!same) {
      setChoices({});
      lastJump.current = -1;
    }
  };
  const reload = async () => {
    try {
      update(await read());
    } catch (error) {
      setErrorKey(branchApiErrorKey(error));
    }
  };
  const run = async (action: () => Promise<void>) => {
    if (busy) return;
    setBusy(true);
    try {
      await action();
    } catch (error) {
      const key = branchApiErrorKey(error);
      if (key === "book.branch.conflict") {
        toast.error(t(key));
        setChoices({});
        await reload();
      } else if (!merge || key === "book.branch.broken" || key === "book.branch.missing") {
        setErrorKey(key);
      } else {
        toast.error(t(key));
      }
    } finally {
      setBusy(false);
    }
  };
  const submit = (current: BranchMerge) => run(async () => {
    setConfirm(null);
    const result = await bookApi.mergeBranch(workspaceId, branchId, {
      chapterRevision: current.chapterRevision,
      branchRevision: current.branchRevision,
      baseSha: current.baseSha,
      choices,
    });
    if (result.outcome === "ok") {
      done(result, current.chapterPath, result.applied ? "book.branch.merged" : "book.branch.merge_unchanged");
      onClose();
    } else {
      toast.error(t(`book.branch.${result.outcome}`));
      if (result.outcome === "conflict" || result.outcome === "locked") {
        setChoices({});
        await reload();
      }
    }
  });
  const close = () => {
    if (busy) return;
    if (merge?.blocks.some(block => branchBlockChoice(block, choices) !== (block.defaultChoice ?? null))) setConfirm("discard");
    else onClose();
  };
  const unresolved = merge ? unresolvedBranchConflicts(merge.blocks, choices) : [];
  const conflicts = merge?.blocks.filter(block => block.kind === "conflict").length ?? 0;
  const degradation = !merge ? null : merge.baseMissing ? "base_missing" : merge.noChange ? "no_change"
    : merge.alreadySame ? (merge.layoutDiff ? "already_same_layout" : "already_same") : merge.layoutOnly ? "layout_only"
      : merge.wholeOnly ? "whole_only" : null;

  return (
    <Dialog open onOpenChange={open => { if (!open) close(); }}>
      <DialogContent className="flex max-h-[90svh] flex-col gap-3 sm:max-w-4xl">
        <DialogHeader>
          <DialogTitle>{t("book.branch.merge_title")}</DialogTitle>
          {merge ? <DialogDescription>{merge.chapterTitle} ← {merge.branchName}</DialogDescription> : null}
        </DialogHeader>
        <div className="min-h-0 flex-1 space-y-2 overflow-auto">
          {errorKey ? (
            errorKey === "book.branch.broken" ? (
              <BranchTableRetry workspaceId={workspaceId} onReload={() => void run(reload)} />
            ) : (
              <div className="flex items-center justify-between gap-2 text-sm">
                <p role="alert" className="text-destructive">{t(errorKey)}</p>
                <Button size="sm" variant="ghost" disabled={busy} onClick={() => void run(reload)}>{t("book.retry")}</Button>
              </div>
            )
          ) : !merge ? <p className="text-sm text-muted-foreground">{t("list.loading")}</p> : (
            <>
              {merge.chapterLocked ? <BranchLockNote text={t("book.branch.locked")} /> : null}
              {merge.pendingReplaces.length > 0 ? (
                <div className="space-y-1 rounded-lg border bg-muted/30 p-2 text-sm">
                  <p className="font-medium">{t("book.branch.pending_replaces", { count: merge.pendingReplaces.length })}</p>
                  <ul className="max-h-24 overflow-auto text-xs text-muted-foreground">
                    {merge.pendingReplaces.map(step => <li key={step.id}>{step.summary}{step.pairsMissing ? ` · ${t("book.branch.pairs_missing")}` : ""}</li>)}
                  </ul>
                  <div className="flex flex-wrap gap-1">
                    {merge.pendingReplaces.some(step => !step.pairsMissing) ? (
                      <Button size="sm" variant="ghost" disabled={busy} onClick={() => void run(async () => {
                        const current = await read();
                        update(current);
                        setPending(current.pendingReplaces.find(step => !step.pairsMissing) ?? null);
                      })}>{t("book.branch.preview_replace")}</Button>
                    ) : null}
                    {merge.canApplyAllReplaces ? (
                      <Button size="sm" variant="ghost" disabled={busy} onClick={() => void run(async () => {
                        update(await bookApi.applyBranchReplace(workspaceId, branchId, { all: true, branchRevision: merge.branchRevision }));
                        refreshBook(queryClient, workspaceId, merge.branchPath);
                      })}>{t("book.branch.apply_all")}</Button>
                    ) : null}
                    <Button size="sm" variant="ghost" disabled={busy} onClick={() => void run(async () => {
                      update(await bookApi.dismissBranchReplaces(workspaceId, branchId, merge.pendingReplaces.map(step => step.id)));
                    })}>{t("book.branch.ignore_replaces")}</Button>
                  </div>
                </div>
              ) : null}
              {merge.replaceHistoryTruncated ? <p className="text-xs text-muted-foreground">{t("book.branch.replace_truncated")}</p> : null}
              {degradation ? <p className="rounded-lg border bg-muted/30 p-2 text-sm">{t(`book.branch.${degradation}`)}</p> : null}
              {merge.blocks.length ? (
                <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-muted-foreground">
                  <span>{t("book.branch.summary", { changes: merge.blocks.length - conflicts, conflicts })}</span>
                  {unresolved.length ? (
                    <Button size="sm" variant="ghost" className="text-primary" onClick={() => {
                      const next = unresolved.find(block => block.index > lastJump.current) ?? unresolved[0];
                      lastJump.current = next.index;
                      const target = blocksRef.current.get(next.index);
                      target?.focus({ preventScroll: true });
                      target?.scrollIntoView({ block: "start" });
                    }}>{t("book.branch.next_conflict", { count: unresolved.length })}</Button>
                  ) : null}
                </div>
              ) : null}
              {merge.blocks.map(block => (
                <section key={block.index} tabIndex={-1} ref={node => {
                  if (node) blocksRef.current.set(block.index, node);
                  else blocksRef.current.delete(block.index);
                }} className="rounded-lg border bg-muted/20 p-2">
                  <MergeBlockView block={block} choice={branchBlockChoice(block, choices)} disabled={busy || merge.chapterLocked}
                    onChoice={choice => setChoices(previous => applyLinkedBranchChoice(merge.blocks, previous, block, choice))}
                  />
                </section>
              ))}
            </>
          )}
        </div>
        <DialogFooter className="gap-2">
          <Button variant="outline" disabled={busy} onClick={close}>{t("book.cancel")}</Button>
          {merge && !errorKey ? (
            <>
              <Button variant="outline" disabled={busy || merge.chapterLocked} onClick={() => setConfirm("replace")}>{t("book.branch.replace_main")}</Button>
              <Button disabled={busy || !canSubmitBranchMerge(merge, choices)} onClick={() => {
                if (branchRemovesLockedPassage(merge.blocks, choices)) setConfirm("remove-locked");
                else void submit(merge);
              }}>{t("book.branch.merge")}</Button>
            </>
          ) : null}
        </DialogFooter>
      </DialogContent>
      {pending && merge ? (
        <BranchPendingReplaceDialog step={pending} onClose={() => setPending(null)} onApply={starts => {
          setPending(null);
          void run(async () => {
            update(await bookApi.applyBranchReplace(workspaceId, branchId, {
              replaceId: pending.id, starts, branchRevision: merge.branchRevision,
            }));
            refreshBook(queryClient, workspaceId, merge.branchPath);
          });
        }} />
      ) : null}
      {confirm === "replace" && merge ? (
        <BranchReplaceDialog workspaceId={workspaceId} branchId={branchId} branchName={merge.branchName}
          onClose={() => setConfirm(null)} onReplaced={onClose}
        />
      ) : confirm ? (
        <Dialog open onOpenChange={open => { if (!open) setConfirm(null); }}>
          <DialogContent>
            <DialogHeader>
              <DialogTitle>{t(confirm === "discard" ? "book.branch.discard_title" : "book.branch.merge")}</DialogTitle>
              <DialogDescription className={confirm === "remove-locked" ? "text-destructive" : undefined}>
                {t(confirm === "discard" ? "book.branch.discard_choices" : "book.branch.remove_locked")}
              </DialogDescription>
            </DialogHeader>
            <DialogFooter>
              <Button variant="outline" onClick={() => setConfirm(null)}>{t("book.cancel")}</Button>
              <Button variant="destructive" onClick={() => {
                if (confirm === "discard") onClose();
                else if (merge) void submit(merge);
              }}>{t(confirm === "discard" ? "book.branch.discard" : "book.branch.merge")}</Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
      ) : null}
    </Dialog>
  );
}

function BranchLockNote({ text }: { text: string }) {
  return <p className="flex items-start gap-1.5 rounded-md border border-destructive/40 px-2 py-1 text-xs text-destructive">
    <Lock aria-hidden className="mt-0.5 size-3 shrink-0" />{text}
  </p>;
}

function MergeBlockView({ block, choice, disabled, onChoice }: {
  block: BranchMergeBlock;
  choice: BranchMergeChoice | null;
  disabled: boolean;
  onChoice: (choice: BranchMergeChoice) => void;
}) {
  const { t } = useTranslation("workspace");
  const ours = t("book.branch.main_text");
  const theirs = t("book.branch.draft_text");
  const base = t("book.branch.base_text");
  const conflict = block.kind === "conflict";
  const options: BranchMergeChoice[] = ["ours", "theirs"];
  if (conflict && block.allowMoveMerged) options.push("move_merged");
  if (conflict && block.allowNeither) options.push("both_ours_first", "both_theirs_first", "neither");
  return (
    <div className="min-w-0 space-y-2 break-words text-sm">
      {conflict || block.moveGroupId != null || block.nearOursEdit ? (
        <p className="flex flex-wrap gap-x-2 text-xs text-muted-foreground">
          {conflict ? <span className="font-medium text-foreground">{t("book.branch.conflict_block")}</span> : null}
          {block.moveGroupId != null ? <span>{t(block.sameTextLink ? "book.branch.same_text_link" : "book.branch.move_link")}</span> : null}
          {block.nearOursEdit ? <span>{t("book.branch.near_ours")}</span> : null}
        </p>
      ) : null}
      {block.nearOursEdit && block.nearOursPreview ? <p className="truncate text-xs text-muted-foreground" title={block.nearOursPreview}>{block.nearOursPreview}</p> : null}
      {block.locked ? <BranchLockNote text={t("book.branch.passage_locked")} /> : null}
      <DiffLinesView old={block.ours} new={block.theirs} spans={block.spans} labels={[ours, theirs]} />
      <details>
        <summary className="cursor-pointer text-xs text-muted-foreground">{t("book.branch.show_base")}</summary>
        <div className="mt-2 space-y-2">
          <DiffLinesView old={block.base} new={block.ours} spans={block.oursSpans} labels={[base, ours]} />
          <DiffLinesView old={block.base} new={block.theirs} spans={block.theirsSpans} labels={[base, theirs]} />
        </div>
      </details>
      <div className="flex flex-wrap gap-1">
        {options.map(option => (
          <Button key={option} size="sm" variant={choice === option ? "secondary" : "outline"} aria-pressed={choice === option}
            disabled={disabled} onClick={() => onChoice(option)} className="h-auto min-h-7 whitespace-normal px-2 py-1 text-xs">
            {t(`book.branch.choice_${option}`)}
          </Button>
        ))}
      </div>
      {block.locked && choice === "neither" ? <BranchLockNote text={t("book.branch.remove_locked")} /> : null}
    </div>
  );
}
