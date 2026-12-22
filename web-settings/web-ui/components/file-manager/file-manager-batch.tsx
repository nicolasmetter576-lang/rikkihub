import * as React from "react";

import { ChevronDown, Copy, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Popover, PopoverContent, PopoverTrigger } from "~/components/ui/popover";
import { copyTextToClipboard } from "~/lib/clipboard";
import { extractErrorMessage } from "~/lib/error";
import { ApiError } from "~/services/api";
import type { UploadedFileDto } from "~/types/dto";
import {
  FILE_MANAGER_ATTACH_BATCH,
  fileManagerApi,
  fileManagerErrorKey,
  type FileManagerRoot,
} from "@overlay/lib/file-manager";
import { workspaceTransferErrorKey } from "@overlay/lib/workspace";
import type { WorkspaceFileEntry } from "@overlay/types/workspace";

export type Directory = {
  side: "left" | "right";
  root: FileManagerRoot;
  path: string;
  label: string;
};

export type FileSelection = Directory & {
  selected: ReadonlyMap<string, symbol>;
  entries: WorkspaceFileEntry[];
};

type Batch =
  | { action: "copy" | "move"; source: FileSelection; target: Directory }
  | { action: "delete"; source: FileSelection }
  | { action: "attach"; sources: FileSelection[] };

type ItemResult = {
  entry: WorkspaceFileEntry;
  status: "done" | "skipped" | "failed" | "unknown";
  detail?: string;
};

type Receipt = {
  id: number;
  batch: Batch;
  groups: { source: FileSelection; items: ItemResult[] }[];
};

export function useFileManagerBatch({
  selections,
  onCompleted,
  reload,
  onPicked,
  onDone,
}: {
  selections: Record<Directory["side"], FileSelection>;
  onCompleted: (source: FileSelection, paths: string[]) => void;
  reload: () => void;
  onPicked?: (files: UploadedFileDto[]) => void;
  onDone?: () => void;
}) {
  const { t } = useTranslation("fileManager");
  const { t: tw } = useTranslation("workspace");
  const [pending, setPending] = React.useState(new Set<Batch["action"]>());
  const [deleting, setDeleting] = React.useState<{ source: FileSelection; retry?: Receipt } | null>(null);
  const [receipts, setReceipts] = React.useState<Receipt[]>([]);
  const [finishPicking, setFinishPicking] = React.useState(false);
  const nextReceipt = React.useRef(0);

  React.useEffect(() => {
    if (!finishPicking) return;
    setFinishPicking(false);
    if (!deleting && !selections.left.selected.size && !selections.right.selected.size) onDone?.();
  }, [finishPicking, selections, onDone, deleting]);

  const problem = (error: unknown, entries: WorkspaceFileEntry[]): ItemResult[] => {
    const key = fileManagerErrorKey(error);
    const detail = key ? t(key) : extractErrorMessage(error, t("failed"));
    const refused = error instanceof ApiError && error.code >= 400 && error.code < 500;
    return entries.map((entry) => ({ entry, status: refused ? "failed" : "unknown", detail }));
  };

  const attach = async (source: FileSelection) => {
    const items: ItemResult[] = [];
    const files = source.entries.filter((entry) => !entry.isDirectory);
    for (const entry of source.entries) {
      if (entry.isDirectory) items.push({ entry, status: "skipped", detail: t("folder_skipped") });
    }
    for (let i = 0; i < files.length; i += FILE_MANAGER_ATTACH_BATCH) {
      const entries = files.slice(i, i + FILE_MANAGER_ATTACH_BATCH);
      let result;
      try {
        result = await fileManagerApi.attach(source.root, entries.map((entry) => entry.path));
      } catch (error) {
        items.push(...problem(error, entries));
        continue;
      }
      if (result.files.length) onPicked?.(result.files);
      const added = new Set(result.files.map((file) => file.fileName));
      const done: string[] = [];
      for (const entry of entries) {
        if (result.unsupported.includes(entry.name)) {
          items.push({ entry, status: "skipped", detail: t("unsupported") });
        } else if (result.failed.includes(entry.name)) {
          items.push({ entry, status: "failed", detail: t("attach_failed") });
        } else if (added.has(entry.name)) {
          items.push({ entry, status: "done" });
          done.push(entry.path);
        } else items.push({ entry, status: "unknown" });
      }
      onCompleted(source, done);
    }
    return items;
  };

  const mutate = async (batch: Exclude<Batch, { action: "attach" }>): Promise<ItemResult[]> => {
    const { source } = batch;
    const paths = source.entries.map((entry) => entry.path);
    try {
      if (batch.action === "delete") {
        const result = await fileManagerApi.delete(source.root, paths);
        const deleted = new Set(result.deletedPaths);
        return source.entries.map((entry) => {
          if (deleted.has(entry.path)) return { entry, status: "done" };
          const failure = result.failures.find((item) => item.path === entry.path || entry.path.endsWith(`/${item.path}`));
          if (!failure) return { entry, status: "unknown" };
          const key = fileManagerErrorKey(failure);
          return { entry, status: "failed", detail: key ? t(key) : failure.error ?? t("failed") };
        });
      }

      const { target } = batch;
      const result = await fileManagerApi.transfer(source.root, paths, target.root, target.path, batch.action);
      // Virtual folders return their display name, files inside return a path relative to that folder.
      const remaining = [...result.items];
      return source.entries.map((entry) => {
        const index = remaining.findIndex((item) =>
          item.source === entry.path || entry.path.endsWith(`/${item.source}`) || item.source === entry.name,
        );
        if (index < 0) return { entry, status: "unknown" };
        const [item] = remaining.splice(index, 1);
        if (item.ok ?? (item.target != null)) {
          return { entry, status: "done", detail: item.renamed ? item.target?.split("/").pop() : undefined };
        }
        const key = fileManagerErrorKey(item);
        const reason = workspaceTransferErrorKey(item.errorCode);
        const detail = key ? t(key) : reason === "files.transfer_error.failed" && item.error ? item.error : tw(reason);
        return { entry, status: "failed", detail };
      });
    } catch (error) {
      return problem(error, source.entries);
    }
  };

  const run = async (batch: Batch, retry?: Receipt) => {
    const { action } = batch;
    setPending((current) => new Set(current).add(action));
    try {
      const groups: Receipt["groups"] = [];
      if (batch.action === "attach") {
        for (const source of batch.sources) {
          groups.push({ source, items: await attach(source) });
        }
      } else {
        const items = await mutate(batch);
        groups.push({ source: batch.source, items });
        onCompleted(batch.source, items.filter((item) => item.status === "done").map((item) => item.entry.path));
        reload();
      }
      const receipt: Receipt = { id: retry?.id ?? ++nextReceipt.current, batch, groups };
      if (retry) {
        receipt.groups = retry.groups.map(({ source, items }) => {
          const updated = groups.find((group) => group.source.side === source.side);
          const byPath = new Map(updated?.items.map((item) => [item.entry.path, item]));
          return { source, items: items.map((item) => byPath.get(item.entry.path) ?? item) };
        });
      }
      const complete = receipt.groups.every(({ items }) => items.every((item) => item.status === "done"));
      setReceipts((current) => [
        ...current.filter((old) => old.id !== receipt.id && old.groups.some(({ items }) => items.some((item) => item.status !== "done"))),
        receipt,
      ]);
      if (action === "attach" && complete) setFinishPicking(true);
    } finally {
      setPending((current) => {
        const next = new Set(current);
        next.delete(action);
        return next;
      });
    }
  };

  const feedback = receipts.map((receipt) => {
    const { batch, groups } = receipt;
    const items = groups.flatMap((group) => group.items);
    const count = (status: ItemResult["status"]) => items.filter((item) => item.status === status).length;
    const summary = [
      t(`result.${batch.action}`, { count: count("done") }),
      ...(["skipped", "failed", "unknown"] as const).filter(count).map((status) => t(`result.${status}`, { count: count(status) })),
    ].join(" · ");
    const lines = groups.map(({ source, items }) => ({
      side: source.side,
      title: "target" in batch ? `${source.label} → ${batch.target.label}` : source.label,
      rows: items.map(({ entry, status, detail }) => ({
        path: entry.path,
        error: status === "failed" || status === "unknown",
        text: [t(`status.${status}`), entry.name, detail].filter(Boolean).join(" · "),
      })),
    }));
    const retrySources = groups.flatMap(({ source, items }) => {
      const current = selections[source.side];
      if (current.root !== source.root || current.path !== source.path) return [];
      const failures = new Set(items.filter((item) => item.status === "failed" || item.status === "unknown").map((item) => item.entry.path));
      const entries = current.entries.filter((entry) =>
        failures.has(entry.path) && source.selected.get(entry.path) === current.selected.get(entry.path),
      );
      return entries.length ? [{ ...current, entries }] : [];
    });
    const retryCount = retrySources.reduce((sum, source) => sum + source.entries.length, 0);
    const dismiss = () => setReceipts((current) => current.filter((entry) => entry !== receipt));
    return (
      <div key={receipt.id} className="flex min-w-0 items-center gap-1">
        <Popover>
          <PopoverTrigger asChild>
            <Button size="sm" variant="secondary" className="min-w-0 shrink px-2 text-xs">
              <span role="status" className="truncate">{summary}</span><ChevronDown />
            </Button>
          </PopoverTrigger>
          <PopoverContent align="start" className="max-h-[min(75dvh,var(--radix-popover-content-available-height))] w-[min(28rem,92vw)] overflow-y-auto p-3 text-sm">
            <p className="font-medium">{summary}</p>
            <div className="my-2 flex flex-wrap gap-1">
              <Button size="sm" variant="outline" onClick={async () => {
                try {
                  await copyTextToClipboard([summary, ...lines.flatMap(({ title, rows }) => [title, ...rows.map((row) => row.text)])].join("\n"));
                  toast.success(t("result_copied"));
                } catch {
                  toast.error(t("copy_failed"));
                }
              }}><Copy />{t("copy_result")}</Button>
              {retryCount > 0 ? (
                <Button size="sm" variant="outline" disabled={pending.has(batch.action)} onClick={() => {
                  if (batch.action === "delete") setDeleting({ source: retrySources[0], retry: receipt });
                  else if (batch.action === "attach") void run({ ...batch, sources: retrySources }, receipt);
                  else void run({ ...batch, source: retrySources[0] }, receipt);
                }}>{t("retry_selected", { count: retryCount })}</Button>
              ) : null}
            </div>
            {lines.map(({ side, title, rows }) => (
              <section key={side} className="mt-2 select-text [overflow-wrap:anywhere]">
                <h3 className="font-medium">{title}</h3>
                <ul className="space-y-1">{rows.map((row) => (
                  <li key={row.path} className={row.error ? "text-destructive" : ""}>{row.text}</li>
                ))}</ul>
              </section>
            ))}
          </PopoverContent>
        </Popover>
        <Button variant="ghost" size="icon-sm" aria-label={t("dismiss_result")} onClick={dismiss}><X /></Button>
      </div>
    );
  });

  const deleteDialog = (
    <Dialog open={deleting !== null} onOpenChange={(open) => { if (!open) setDeleting(null); }}>
      <DialogContent className="flex max-h-[92dvh] flex-col gap-3">
        <DialogHeader className="pr-5">
          <DialogTitle>{t("delete_title", { count: deleting?.source.entries.length })}</DialogTitle>
          <DialogDescription>
            {t("delete_desc")}
            {deleting && selections[deleting.source.side === "left" ? "right" : "left"].selected.size > 0 ? ` ${t("other_kept")}` : null}
          </DialogDescription>
        </DialogHeader>
        <div className="min-h-0 overflow-y-auto text-sm [overflow-wrap:anywhere]">
          <p className="font-medium">{deleting?.source.label}</p>
          <ul>{deleting?.source.entries.map((entry) => <li key={entry.path}>{entry.name}{entry.isDirectory ? "/" : ""}</li>)}</ul>
        </div>
        <DialogFooter className="flex-row justify-end">
          <Button variant="outline" onClick={() => setDeleting(null)}>{t("cancel")}</Button>
          <Button variant="destructive" onClick={() => {
            if (deleting) void run({ action: "delete", source: deleting.source }, deleting.retry);
            setDeleting(null);
          }}>{t("delete")}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );

  return { pending, run, setDeleting, feedback, deleteDialog };
}
