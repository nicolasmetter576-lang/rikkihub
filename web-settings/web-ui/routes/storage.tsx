import * as React from "react";
import { Link } from "react-router";
import { useQuery } from "@tanstack/react-query";
import {
  ArrowLeft,
  BrushCleaning,
  Download,
  Eye,
  File as FileIcon,
  Image as ImageIcon,
  Loader2,
  Lock,
  RefreshCw,
  Search,
  Trash2,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";

import { useChatInputStore } from "~/stores";
import { I18nRouteGate } from "~/components/lazy-boundary";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "~/components/ui/select";
import { Spinner } from "~/components/ui/spinner";
import { ApiError } from "~/services/api";
import { reportSettingsError } from "@overlay/components/settings/settings-ui";
import {
  isPreviewable,
  storageApi,
  storageDownloadUrl,
  storagePreviewUrl,
  type StorageDeleteResult,
  type StorageFileDto,
  type StorageFileListResponse,
} from "@overlay/lib/storage";
import {
  formatBytes,
  formatEpochMillis,
  isProtectedFile,
  summarizeCleanupItems,
} from "@overlay/lib/storage-utils";

const PAGE_SIZE = 50;
const CLEANUP_DAYS = [7, 14, 30] as const;
const DEFAULT_FILTERS = { query: "", ageFilter: "all" };
type Filters = typeof DEFAULT_FILTERS;
type ListRequest = { filters: Filters; offset: number; through: number; recheckId?: number };
type AttachmentList = {
  filters: Filters;
  page?: StorageFileListResponse;
  files: StorageFileDto[];
  selected: Set<number>;
  pending?: ListRequest;
  failed?: { request: ListRequest; message: string };
};
type CleanupResults = {
  items: (StorageDeleteResult & { file?: StorageFileDto })[];
  truncated?: boolean;
};

function nextOffset(page?: StorageFileListResponse) {
  return page ? page.offset + page.files.length : 0;
}

function deletionError(error: unknown): StorageDeleteResult {
  if (error instanceof ApiError) {
    if (error.code === 409) {
      const reasons = error.details?.reasons;
      return {
        status: "skipped",
        reasons: Array.isArray(reasons) && reasons.length && reasons.every(reason => typeof reason === "string")
          ? reasons : ["protected"],
      };
    }
    if (error.code === 404) return { status: "skipped", reasons: ["gone"] };
    if (error.details?.status === "failed" || (error.code >= 400 && error.code < 500 && error.code !== 408)) {
      return { status: "failed", error: error.message };
    }
  }
  // A lost response doesn't say whether the server finished the deletion.
  return { status: "unconfirmed", error: error instanceof Error ? error.message : null };
}

const STORAGE_I18N_NAMESPACES = ["storage", "settings"] as const;

export default function StoragePage() {
  return (
    <I18nRouteGate namespaces={STORAGE_I18N_NAMESPACES}>
      <StoragePageContent />
    </I18nRouteGate>
  );
}

function StoragePageContent() {
  const chatPath = useChatInputStore(state => state.chatPath);
  const { t } = useTranslation("storage");
  const [list, setList] = React.useState<AttachmentList>({
    filters: DEFAULT_FILTERS,
    files: [],
    selected: new Set(),
    pending: { filters: DEFAULT_FILTERS, offset: 0, through: PAGE_SIZE },
  });
  const { filters, files, page, selected, pending, failed } = list;
  const [queryInput, setQueryInput] = React.useState("");
  const request = pending ?? failed?.request;
  const ageFilter = request?.filters.ageFilter ?? filters.ageFilter;
  const query = queryInput.trim();
  const filtered = filters.query !== "" || filters.ageFilter !== "all";
  const differentFilters = query !== filters.query || ageFilter !== filters.ageFilter;
  const [confirmDelete, setConfirmDelete] = React.useState<{ files: StorageFileDto[]; scope?: string } | null>(null);
  const [deleting, setDeleting] = React.useState<{
    index: number; total: number; file: StorageFileDto; stopping: boolean;
  } | null>(null);
  const stopDelete = React.useRef(false);
  const [confirmCleanup, setConfirmCleanup] = React.useState<number | null>(null);
  const [cleaning, setCleaning] = React.useState(false);
  const estimates = useQuery({
    queryKey: ["storage", "cleanup-estimates", confirmCleanup !== null],
    queryFn: ({ signal }) => storageApi.estimates({ signal }),
    enabled: confirmCleanup !== null,
    retry: false,
    gcTime: 0,
  });
  const estimate = estimates.data?.find(option => option.days === confirmCleanup);
  const [cleanupResults, setCleanupResults] = React.useState<CleanupResults | null>(null);
  const [previewTarget, setPreviewTarget] = React.useState<StorageFileDto | null>(null);

  React.useEffect(() => () => { stopDelete.current = true; }, []);

  React.useEffect(() => {
    if (!pending) return;
    const controller = new AbortController();
    const { offset, through, filters: next } = pending;
    const fetchPages = async () => {
      const incoming: StorageFileDto[] = [];
      let cursor = offset;
      try {
        let result: StorageFileListResponse;
        do {
          result = await storageApi.list({
            offset: cursor,
            limit: PAGE_SIZE,
            query: next.query || undefined,
            olderThanDays: next.ageFilter === "all" ? undefined : Number(next.ageFilter),
          }, { signal: controller.signal });
          if (controller.signal.aborted) return;
          incoming.push(...result.files);
          cursor = nextOffset(result);
        } while (result.hasMore && result.files.length && cursor < through);

        setList(current => {
          if (current.pending !== pending) return current;
          const rows = new Map<number, StorageFileDto>();
          if (offset) current.files.forEach(file => rows.set(file.id, file));
          incoming.forEach(file => rows.set(file.id, file));
          const files = Array.from(rows.values());
          const selected = new Set<number>();
          if (next.query === current.filters.query && next.ageFilter === current.filters.ageFilter) {
            for (const file of files) {
              if (current.selected.has(file.id) && !isProtectedFile(file)) selected.add(file.id);
            }
          }
          return { filters: next, files, selected, page: result };
        });
      } catch (error) {
        if (controller.signal.aborted) return;
        const message = error instanceof Error ? error.message : "";
        setList(current => current.pending === pending
          ? { ...current, pending: undefined, failed: { request: pending, message } }
          : current);
      }
    };
    void fetchPages();
    return () => controller.abort();
  }, [pending]);

  function load(request: ListRequest) {
    setList(current => ({ ...current, pending: request, failed: undefined }));
  }

  function apply(next: Filters, recheckId?: number) {
    const same = next.query === filters.query && next.ageFilter === filters.ageFilter;
    load({ filters: next, offset: 0, through: same ? Math.max(nextOffset(page), files.length) : PAGE_SIZE, recheckId });
  }

  function cancelLoad() {
    if (pending?.filters.query === query) setQueryInput(filters.query);
    setList(current => ({ ...current, pending: undefined }));
  }

  const selectable = files.filter(file => !isProtectedFile(file));
  const checked = selectable.filter(file => selected.has(file.id));
  const allChecked = selectable.length > 0 && checked.length === selectable.length;

  function select(ids: number[], checked: boolean) {
    setList(current => {
      const selected = new Set(current.selected);
      for (const id of ids) {
        if (checked) selected.add(id);
        else selected.delete(id);
      }
      return { ...current, selected };
    });
  }

  // Keep the latest search and loaded depth even if they changed while the batch was running.
  function finishCleanup(result: CleanupResults | null) {
    setCleanupResults(result);
    setList(current => {
      const pending = {
        filters: current.pending?.filters ?? current.filters,
        offset: 0,
        through: Math.max(nextOffset(current.page), current.pending?.through ?? 0),
      };
      if (!result) return { filters: current.filters, files: [], selected: current.selected, pending };
      const outcomes = new Map(result.items.map(item => [item.id, item]));
      const selected = new Set(current.selected);
      const files = current.files.flatMap(file => {
        const item = outcomes.get(file.id);
        if (!item || (item.status !== "deleted" && item.status !== "skipped")) return [file];
        selected.delete(file.id);
        if (item.status === "deleted" || item.reasons?.includes("gone")) return [];
        return [{ ...file, protected: true, protectionReasons: item.reasons ?? [] }];
      });
      return { filters: current.filters, files, selected, pending };
    });
  }

  async function runDelete(targets: StorageFileDto[]) {
    setConfirmDelete(null);
    stopDelete.current = false;
    const items: CleanupResults["items"] = [];
    for (const file of targets) {
      if (stopDelete.current) break;
      setDeleting({ index: items.length + 1, total: targets.length, file, stopping: false });
      let outcome: StorageDeleteResult;
      try {
        outcome = await storageApi.delete(file.id, { retry: 0 });
      } catch (error) {
        outcome = deletionError(error);
      }
      items.push({ ...outcome, id: file.id, file });
    }
    for (const file of targets.slice(items.length)) {
      items.push({ id: file.id, file, status: "pending" });
    }
    setDeleting(null);
    finishCleanup({ items });
  }

  async function runCleanup(days: number) {
    setCleaning(true);
    try {
      const result = await storageApi.cleanup({ olderThanDays: days }, { retry: 0 });
      const byId = new Map(files.map(file => [file.id, file]));
      finishCleanup({ ...result, items: result.items.map(item => ({
        ...item, file: item.id == null ? undefined : byId.get(item.id),
      })) });
    } catch (error) {
      finishCleanup(null);
      reportSettingsError(error, t("cleanup.failed"));
    } finally {
      setCleaning(false);
      setConfirmCleanup(null);
    }
  }

  const reasonLabel = (reason: string) => t(`reason.${reason}`, { defaultValue: reason });
  const resultItems = cleanupResults?.items ?? [];
  const pendingCount = resultItems.filter(item => item.status === "pending").length;
  const unconfirmed = resultItems.filter(item => item.status === "unconfirmed").length;
  const summary = summarizeCleanupItems(resultItems.filter(item =>
    item.status !== "pending" && item.status !== "unconfirmed"));
  const resultDetails = resultItems.filter(item =>
    item.file || item.status !== "deleted" || item.error || item.alreadyMissing);
  const scope = [
    filters.query || t("filter.all_names"),
    filters.ageFilter === "all" ? t("filter.age_all") : t("filter.age_days", { days: filters.ageFilter }),
  ].join(" · ");

  const loadStatus = pending ? (
    <div role="status" className="flex items-center justify-center gap-2 text-sm text-muted-foreground">
      <Spinner className="size-4" />
      {t("list.loading")}
      <Button variant="ghost" size="sm" onClick={cancelLoad}>
        <X className="size-4" />
        {t("list.cancel")}
      </Button>
    </div>
  ) : failed ? (
    <div role="alert" className="flex flex-wrap items-center justify-center gap-2 text-sm">
      <span className="text-destructive wrap-anywhere">{failed.message || t("list.load_failed")}</span>
      <Button variant="outline" size="sm" onClick={() => load(failed.request)}>
        {t("list.retry")}
      </Button>
    </div>
  ) : null;

  return (
    <div className="rk-management flex min-h-svh flex-col">
      <header className="rk-tool-bar sticky top-0 z-20">
        <div className="mx-auto flex h-12 w-full max-w-[1440px] items-center gap-3 px-4">
          <Button variant="ghost" size="sm" asChild>
            <Link to={chatPath}>
              <ArrowLeft className="size-4" />
              {t("nav.back_to_chat")}
            </Link>
          </Button>
          <h1 className="min-w-0 flex-1 text-sm font-semibold">{t("nav.title")}</h1>
          <Button variant="ghost" size="icon-sm" title={t("list.refresh")} aria-label={t("list.refresh")}
            onClick={() => apply({ query, ageFilter })}>
            <RefreshCw className={pending ? "size-4 animate-spin" : "size-4"} />
          </Button>
        </div>
      </header>

      <main className="mx-auto w-full max-w-[1440px] flex-1 space-y-3 px-3 py-3 sm:px-4">
        {page && (
          <div className="flex flex-wrap items-center justify-between gap-x-3 gap-y-1">
            <div className="flex flex-wrap gap-x-4 gap-y-1 text-sm text-muted-foreground tabular-nums">
              <span>{t("list.total", { count: page.overallTotal, size: formatBytes(page.overallSizeBytes) })}</span>
              {filtered && <span>{t("list.filtered", { count: page.total, size: formatBytes(page.totalSizeBytes) })}</span>}
            </div>
            {page.overallTotal > 0 && (
              <Button variant="outline" size="sm" disabled={cleaning || !!deleting}
                onClick={() => setConfirmCleanup(ageFilter === "all" ? 7 : Number(ageFilter))}>
                <BrushCleaning className="size-4" />
                {t(filtered || differentFilters ? "cleanup.all" : "cleanup.title")}
              </Button>
            )}
          </div>
        )}
        <div className="flex flex-wrap items-center gap-2">
          <div className="relative min-w-0 flex-[1_1_18rem]">
            <Search className="absolute top-1/2 left-3 size-4 -translate-y-1/2 text-muted-foreground" />
            <Input
              value={queryInput}
              onChange={e => setQueryInput(e.target.value)}
              onKeyDown={e => {
                if (e.key === "Enter" && !e.nativeEvent.isComposing) apply({ query, ageFilter });
              }}
              placeholder={t("list.search_placeholder")}
              aria-label={t("list.search_placeholder")}
              className="px-9"
            />
            {(queryInput || filtered || ageFilter !== "all") && (
              <Button variant="ghost" size="icon-sm" className="absolute top-1/2 right-0.5 -translate-y-1/2"
                aria-label={t("list.reset")} title={t("list.reset")} onClick={() => {
                  setQueryInput("");
                  apply(DEFAULT_FILTERS);
                }}>
                <X />
              </Button>
            )}
          </div>
          <div className="flex flex-[1_0_auto] items-center gap-2 sm:grow-0">
            <Select value={ageFilter} onValueChange={next => apply({ query, ageFilter: next })}>
              <SelectTrigger className="min-w-0 flex-1 sm:w-auto" aria-label={t("filter.label")}>
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value="all">{t("filter.age_all")}</SelectItem>
                {CLEANUP_DAYS.map(days => (
                  <SelectItem key={days} value={String(days)}>{t("filter.age_days", { days })}</SelectItem>
                ))}
              </SelectContent>
            </Select>
            <Button variant="secondary" onClick={() => apply({ query, ageFilter })}>{t("list.apply")}</Button>
          </div>
        </div>
        {differentFilters && (page || files.length > 0) && (
          <p className="text-sm text-muted-foreground wrap-anywhere" role="status">{t("list.showing", { scope })}</p>
        )}
        {!request?.offset && loadStatus}
        {!page && !pending && !failed && (
          <Button variant="outline" size="sm" onClick={() => apply({ query, ageFilter })}>
            <RefreshCw />{t("list.refresh")}
          </Button>
        )}

        {(files.length > 0 || deleting) && (
          <div className="sticky top-12 z-10 flex flex-wrap items-center gap-x-3 gap-y-1 border-b bg-background px-2 py-1.5 text-sm">
            {files.length > 0 && (
              <label className="flex min-h-8 cursor-pointer items-center gap-2">
                <Checkbox
                  checked={allChecked ? true : checked.length > 0 ? "indeterminate" : false}
                  onCheckedChange={value => select(selectable.map(file => file.id), value === true)}
                  disabled={!selectable.length}
                  aria-label={t("list.select_all")}
                />
                {t("list.select_all")}
              </label>
            )}
            {deleting ? (
              <div className="ml-auto flex min-w-0 flex-1 basis-64 items-center gap-2" role="status">
                <span className="shrink-0 tabular-nums">{t("delete.progress", { index: deleting.index, total: deleting.total })}</span>
                <span className="min-w-0 flex-1 truncate">{deleting.file.displayName}</span>
                <Button variant="outline" size="sm" onClick={() => {
                  stopDelete.current = true;
                  setDeleting({ ...deleting, stopping: true });
                }}>
                  {t(deleting.stopping ? "delete.stopping" : "delete.stop")}
                </Button>
              </div>
            ) : checked.length > 0 && (
              <div className="ml-auto flex flex-wrap items-center gap-2">
                <span className="tabular-nums">{t("list.selected", { count: checked.length })}</span>
                <Button variant="ghost" size="sm" onClick={() => select(Array.from(selected), false)}>
                  {t("list.clear_selection")}
                </Button>
                <Button variant="destructive" size="sm" onClick={() =>
                  setConfirmDelete({ files: checked, scope: filtered || differentFilters ? scope : undefined })}>
                  <Trash2 className="size-4" />
                  {t("list.delete_selected")}
                </Button>
              </div>
            )}
          </div>
        )}

        {files.length > 0 ? (
          <div className="rk-group @container">
            <div className={`hidden text-xs text-muted-foreground @min-[62rem]:grid ${ROW_LAYOUT}`}>
              <span className="col-start-3">{t("col.name")}</span>
              <span>{t("col.type")}</span>
              <span className="text-right">{t("col.size")}</span>
              <span>{t("col.time")}</span>
              <span>{t("col.protection")}</span>
            </div>
            {files.map(file => (
              <FileRow key={file.id} file={file} checked={selected.has(file.id)}
                onToggle={value => select([file.id], value)}
                onPreview={() => setPreviewTarget(file)}
                rechecking={pending?.recheckId === file.id}
                recheckError={failed?.request.recheckId === file.id ? failed.message || t("list.load_failed") : undefined}
                onRecheck={() => pending?.recheckId === file.id ? cancelLoad() : apply(filters, file.id)}
              />
            ))}
          </div>
        ) : page && !pending && !failed && (
          <div className="px-4 py-12 text-center">
            <FileIcon className="mx-auto mb-3 size-8 text-muted-foreground" />
            <p className="text-sm text-muted-foreground">{t(page.overallTotal > 0 ? "list.no_matches" : "list.empty")}</p>
          </div>
        )}
        {!!request?.offset && loadStatus}
        {page?.hasMore && !pending && !failed?.request.offset && (
          <div className="flex items-center justify-center">
            <Button variant="outline" onClick={() => {
              const offset = nextOffset(page);
              load({ filters, offset, through: offset + PAGE_SIZE });
            }}>
              {t("list.load_more", { loaded: files.length, total: page.total })}
            </Button>
          </div>
        )}
      </main>

      <Dialog open={confirmDelete != null} onOpenChange={open => { if (!open) setConfirmDelete(null); }}>
        <DialogContent className="max-h-[90dvh] overflow-y-auto">
          <DialogHeader>
            <DialogTitle>{t("delete.title")}</DialogTitle>
            <DialogDescription>
              {t("delete.description", {
                count: confirmDelete?.files.length ?? 0,
                size: formatBytes(confirmDelete?.files.reduce((size, file) => size + (file.existsOnDisk ? file.sizeBytes : 0), 0) ?? 0),
              })}
            </DialogDescription>
          </DialogHeader>
          {confirmDelete?.scope && (
            <p className="text-xs text-muted-foreground wrap-anywhere">{t("delete.selected_from", { scope: confirmDelete.scope })}</p>
          )}
          <ul className="max-h-[35dvh] min-w-0 divide-y overflow-y-auto text-sm">
            {confirmDelete?.files.map(file => (
              <li key={file.id} className="flex items-baseline justify-between gap-3 py-1">
                <span className="wrap-anywhere">{file.displayName}</span>
                <span className="shrink-0 text-xs text-muted-foreground tabular-nums">
                  {file.existsOnDisk ? formatBytes(file.sizeBytes) : t("reason.orphaned_row")}
                </span>
              </li>
            ))}
          </ul>
          <div className="space-y-1 text-xs text-muted-foreground">
            <p>{t("delete.warning")}</p>
            <p>{t("page.notice_draft_window")}</p>
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setConfirmDelete(null)}>{t("common.cancel")}</Button>
            <Button variant="destructive" onClick={() => confirmDelete && void runDelete(confirmDelete.files)}>
              {t("common.confirm_delete")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* 清理确认 */}
      <Dialog open={confirmCleanup != null} onOpenChange={open => { if (!open && !cleaning) setConfirmCleanup(null); }}>
        <DialogContent className="max-h-[90dvh] overflow-y-auto">
          <DialogHeader>
            <DialogTitle>{t("cleanup.title")}</DialogTitle>
            <DialogDescription>{t("cleanup.description")}</DialogDescription>
          </DialogHeader>
          <div className="space-y-1 text-xs text-muted-foreground">
            <p>{t("page.notice_protected")}</p>
            <p>{t("page.notice_draft_window")}</p>
          </div>
          {estimates.isFetching ? <Spinner className="mx-auto size-5" /> : estimates.isError ? (
            <div className="flex items-center justify-between gap-2 text-sm text-destructive">
              {t("cleanup.estimate_failed")}
              <Button size="sm" variant="outline" onClick={() => void estimates.refetch()}>{t("list.retry")}</Button>
            </div>
          ) : (
            <fieldset className="rk-estimates grid">
              {estimates.data?.map(option => (
                <label key={option.days} className="flex cursor-pointer items-center gap-2 py-2.5 text-sm">
                  <input type="radio" name="cleanup-age" checked={option.days === confirmCleanup}
                    disabled={cleaning} onChange={() => setConfirmCleanup(option.days)} />
                  {t("cleanup.older_than", { days: option.days })}
                  <span className="ml-auto text-right tabular-nums text-muted-foreground">
                    {t("cleanup.estimate", { count: option.deletable, size: formatBytes(option.bytes) })}
                  </span>
                </label>
              ))}
            </fieldset>
          )}
          {estimate && !estimates.isFetching && !estimates.isError && (
            <div className="space-y-1 text-xs text-muted-foreground" aria-live="polite">
              <p>{t("cleanup.confirm_description", { days: estimate.days })}</p>
              {estimate.skipped > 0 && <p>{t("cleanup.protected", { count: estimate.skipped })}</p>}
              {estimate.failed > 0 && <p>{t("cleanup.invalid", { count: estimate.failed })}</p>}
              {estimate.truncated && <p>{t("cleanup.limit")}</p>}
            </div>
          )}
          <DialogFooter>
            <Button variant="outline" onClick={() => setConfirmCleanup(null)} disabled={cleaning}>
              {t("common.cancel")}
            </Button>
            <Button variant="destructive"
              disabled={cleaning || estimates.isFetching || estimates.isError || !estimate?.deletable}
              onClick={() => estimate && void runCleanup(estimate.days)}>
              {cleaning && <Loader2 className="size-4 animate-spin" />}
              {estimates.isFetching || estimates.isError ? t("cleanup.title") : estimate?.deletable ? t("cleanup.confirm_action", {
                count: estimate.deletable, size: formatBytes(estimate.bytes),
              }) : t("cleanup.none")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* 逐项结果反馈 */}
      <Dialog open={cleanupResults != null} onOpenChange={(o) => !o && setCleanupResults(null)}>
        <DialogContent className="max-h-[90dvh] overflow-y-auto">
          <DialogHeader>
            <DialogTitle>{t("result.title")}</DialogTitle>
            <DialogDescription>
              {t("result.summary", {
                deleted: summary.deleted,
                skipped: summary.skipped,
                failed: summary.failed,
                size: formatBytes(summary.deletedBytes),
              })}
            </DialogDescription>
          </DialogHeader>
          {unconfirmed > 0 && (
            <p role="status" className="text-sm">{t("result.unconfirmed", { count: unconfirmed })}</p>
          )}
          {pendingCount > 0 && (
            <p role="status" className="text-sm">{t("result.pending", { count: pendingCount })}</p>
          )}
          {cleanupResults?.truncated && (
            <p role="status" className="text-sm">{t("cleanup.truncated", { count: cleanupResults.items.length })}</p>
          )}
          {resultDetails.length > 0 ? (
            <div className="max-h-[48dvh] min-w-0 overflow-y-auto">
              {resultDetails.map((r, i) => (
                <div
                  key={r.id ?? i}
                  className="flex flex-wrap items-start gap-2 border-b py-2 text-sm last:border-b-0"
                >
                  <Badge variant={r.status === "failed" || r.error ? "destructive" : "secondary"}>
                    {t(`result.status.${r.status}`, { defaultValue: r.status })}
                  </Badge>
                  <div className="min-w-0 flex-[1_1_9rem] wrap-anywhere">
                    <p>{r.file ? <>{r.file.displayName} <span className="text-xs text-muted-foreground tabular-nums">{formatBytes(r.file.sizeBytes)}</span></> : `#${r.id ?? "?"}`}</p>
                    {(r.reasons ?? []).length > 0 && (
                      <p className="text-muted-foreground">
                        {(r.reasons ?? []).map(reasonLabel).join(" · ")}
                      </p>
                    )}
                    {r.alreadyMissing && <p className="text-muted-foreground">{t("reason.orphaned_row")}</p>}
                    {r.error && <p className="text-muted-foreground">{t(`result.error.${r.error}`, { defaultValue: r.error })}</p>}
                  </div>
                </div>
              ))}
            </div>
          ) : resultItems.length > 0 && !cleanupResults?.truncated && (
            <p className="text-center text-sm text-muted-foreground">{t("result.all_deleted")}</p>
          )}
          <DialogFooter>
            <Button variant="outline" onClick={() => setCleanupResults(null)}>
              {t("common.close")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* 图片预览 */}
      <Dialog open={previewTarget != null} onOpenChange={(o) => !o && setPreviewTarget(null)}>
        <DialogContent className="max-w-3xl">
          <DialogHeader>
            <DialogTitle className="pr-5 wrap-anywhere">{previewTarget?.displayName}</DialogTitle>
            <DialogDescription>
              {previewTarget &&
                `${previewTarget.mimeType} · ${formatBytes(previewTarget.sizeBytes)}`}
            </DialogDescription>
          </DialogHeader>
          {previewTarget && (
            previewTarget.mimeType.startsWith("image/") ? (
              <img
                src={storagePreviewUrl(previewTarget.id)}
                alt={previewTarget.displayName}
                className="max-h-[60vh] w-full rounded-lg object-contain"
              />
            ) : previewTarget.mimeType.startsWith("video/") ? (
              <video controls src={storagePreviewUrl(previewTarget.id)} className="max-h-[60vh] w-full" />
            ) : previewTarget.mimeType.startsWith("audio/") ? (
              <audio controls src={storagePreviewUrl(previewTarget.id)} className="w-full" />
            ) : (
              <iframe sandbox="" src={storagePreviewUrl(previewTarget.id)}
                title={previewTarget.displayName} className="h-[60vh] w-full rounded-lg bg-white" />
            )
          )}
        </DialogContent>
      </Dialog>
    </div>
  );
}

const ROW_LAYOUT = "items-center gap-x-3 px-2 py-2 @min-[62rem]:grid-cols-[1rem_2.5rem_minmax(0,1fr)_8rem_5rem_10rem_11rem_5.5rem]";

function FileRow({
  file, checked, onToggle, onPreview, onRecheck, rechecking, recheckError,
}: {
  file: StorageFileDto;
  checked: boolean;
  onToggle: (checked: boolean) => void;
  onPreview: () => void;
  onRecheck: () => void;
  rechecking: boolean;
  recheckError?: string;
}) {
  const { t, i18n } = useTranslation("storage");
  const protectedFile = isProtectedFile(file);
  const reasons = file.protectionReasons.length ? file.protectionReasons : protectedFile ? ["protected"] : [];
  return (
    <div className={`grid grid-cols-[1rem_minmax(0,1fr)_auto] gap-y-1 @min-[28rem]:grid-cols-[1rem_2.5rem_minmax(0,1fr)_auto] ${ROW_LAYOUT}`}>
      <Checkbox
        checked={checked}
        onCheckedChange={value => onToggle(value === true)}
        disabled={protectedFile}
        aria-label={file.displayName}
      />
      <div className="hidden size-10 items-center justify-center overflow-hidden rounded-md bg-muted @min-[28rem]:flex">
        {file.mimeType.startsWith("image/") && file.existsOnDisk ? (
          <img src={storagePreviewUrl(file.id)} alt="" className="size-full object-cover" loading="lazy" />
        ) : file.mimeType.startsWith("image/") ? (
          <ImageIcon className="size-4 text-muted-foreground" />
        ) : (
          <FileIcon className="size-4 text-muted-foreground" />
        )}
      </div>
      <p className="min-w-0 text-sm font-medium wrap-anywhere">{file.displayName}</p>

      <div className="col-span-2 col-start-2 row-start-2 flex flex-wrap items-center gap-x-3 gap-y-0.5 text-xs text-muted-foreground @min-[28rem]:col-start-3 @min-[62rem]:contents">
        <span className="wrap-anywhere">{file.mimeType}</span>
        <span className="text-right tabular-nums">{formatBytes(file.sizeBytes)}</span>
        <span className="tabular-nums">{formatEpochMillis(file.createdAt, i18n.language)}</span>
      </div>

      <div className="col-span-2 col-start-2 flex min-w-0 flex-wrap items-center gap-1 text-xs @min-[28rem]:col-start-3 @min-[62rem]:col-auto">
        {!file.existsOnDisk && <span className="text-muted-foreground">{t("reason.orphaned_row")}</span>}
        {recheckError && <span className="text-destructive wrap-anywhere">{recheckError}</span>}
        {reasons.map(reason => {
          const badge = (
            <Badge variant={reason === "check_failed" ? "destructive" : "secondary"}
              className="max-w-full gap-1 rounded-sm whitespace-normal wrap-anywhere">
              <Lock className="size-3 shrink-0" />
              {t(`reason.${reason}`, { defaultValue: reason })}
            </Badge>
          );
          return reason === "leased" ? (
            <details key={reason}>
              <summary className="cursor-pointer">{badge}</summary>
              <p className="mt-1 text-muted-foreground">{t("page.notice_draft_window")}</p>
            </details>
          ) : <React.Fragment key={reason}>{badge}</React.Fragment>;
        })}
        {!protectedFile && file.existsOnDisk && (
          <span className="hidden text-muted-foreground @min-[62rem]:inline">{t("reason.none")}</span>
        )}
      </div>
      <div className="col-start-3 row-start-1 flex items-center justify-end @min-[28rem]:col-start-4 @min-[62rem]:col-start-8">
        {file.existsOnDisk ? (
          <>
            {isPreviewable(file.mimeType) && (
              <Button variant="ghost" size="icon-sm" aria-label={t("action.preview")} title={t("action.preview")} onClick={onPreview}>
                <Eye className="size-4" />
              </Button>
            )}
            <Button variant="ghost" size="icon-sm" asChild>
              <a href={storageDownloadUrl(file.id)} download={file.displayName}
                aria-label={t("action.download")} title={t("action.download")}>
                <Download className="size-4" />
              </a>
            </Button>
          </>
        ) : (
          <Button variant="ghost" size="sm" className="px-1" onClick={onRecheck}>
            {rechecking ? <Spinner className="size-4" /> : <RefreshCw className="size-4" />}
            {t(rechecking ? "list.cancel" : "action.recheck")}
          </Button>
        )}
      </div>
    </div>
  );
}
