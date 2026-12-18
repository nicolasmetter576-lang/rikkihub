import { useChatInputStore } from "~/stores";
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

/** Radix Checkbox 的 checked/onCheckedChange 值类型。 */
type CheckedState = boolean | "indeterminate";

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
import { SettingsPageHeader, reportSettingsError } from "@overlay/components/settings/settings-ui";
import {
  isPreviewable,
  storageApi,
  storageDownloadUrl,
  storagePreviewUrl,
  type StorageCleanupResponse,
  type StorageDeleteResult,
  type StorageFileDto,
} from "@overlay/lib/storage";
import {
  formatBytes,
  formatEpochMillis,
  isProtectedFile,
  summarizeCleanupItems,
} from "@overlay/lib/storage-utils";

const PAGE_SIZE = 50;
/** 与后端 STORAGE_CLEANUP_ALLOWED_DAYS 一致 */
const CLEANUP_DAYS = [7, 14, 30] as const;
const DEFAULT_FILTERS = { query: "", ageFilter: "all" };
type CleanupResults = Pick<StorageCleanupResponse, "items" | "truncated">;

export default function StoragePage() {
  const chatPath = useChatInputStore(state => state.chatPath);
  const { t } = useTranslation("storage");

  // ---- 列表状态 ----
  const [files, setFiles] = React.useState<StorageFileDto[]>([]);
  const [total, setTotal] = React.useState(0);
  const [totalSizeBytes, setTotalSizeBytes] = React.useState(0);
  const [overallTotal, setOverallTotal] = React.useState(0);
  const [overallSizeBytes, setOverallSizeBytes] = React.useState(0);
  const [filters, setFilters] = React.useState(DEFAULT_FILTERS);
  const [pendingFilters, setPendingFilters] = React.useState<typeof DEFAULT_FILTERS | null>(DEFAULT_FILTERS);
  const loading = pendingFilters !== null;
  const { query, ageFilter } = pendingFilters ?? filters;
  const [loadingMore, setLoadingMore] = React.useState(false);
  const [listError, setListError] = React.useState<Error | null>(null);
  const [queryInput, setQueryInput] = React.useState("");
  const listAbortRef = React.useRef<AbortController | null>(null);

  // ---- 选择/操作状态 ----
  const [selected, setSelected] = React.useState<Set<number>>(new Set());
  const [confirmDelete, setConfirmDelete] = React.useState<StorageFileDto[] | null>(null);
  const [deleting, setDeleting] = React.useState(false);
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

  const load = React.useCallback(
    async (nextFilters: typeof DEFAULT_FILTERS, offset = 0) => {
      listAbortRef.current?.abort();
      const abort = new AbortController();
      listAbortRef.current = abort;
      const append = offset > 0;
      setLoadingMore(append);
      if (!append) {
        setPendingFilters(nextFilters);
        setSelected(new Set());
      }
      try {
        const res = await storageApi.list(
          {
            offset,
            limit: PAGE_SIZE,
            query: nextFilters.query || undefined,
            olderThanDays: nextFilters.ageFilter === "all" ? undefined : Number(nextFilters.ageFilter),
          },
          { signal: abort.signal },
        );
        if (abort.signal.aborted) return;
        setListError(null);
        setFilters(nextFilters);
        setFiles((prev) => (append ? [...prev, ...res.files] : res.files));
        setTotal(res.total);
        setTotalSizeBytes(res.totalSizeBytes);
        setOverallTotal(res.overallTotal);
        setOverallSizeBytes(res.overallSizeBytes);
      } catch (error) {
        if (abort.signal.aborted) return;
        // 401 已由全局 web-auth-gate 弹登录框；这里展示一般错误
        setListError(error instanceof Error ? error : new Error());
        setFilters(nextFilters);
        if (!append) setFiles([]);
      } finally {
        if (!abort.signal.aborted) {
          setPendingFilters(null);
          setLoadingMore(false);
        }
      }
    },
    [],
  );

  React.useEffect(() => {
    void load(DEFAULT_FILTERS);
    return () => listAbortRef.current?.abort();
  }, [load]);

  const hasMore = files.length < total;

  // ---- 选择（只允许未保护项）----
  const selectable = files.filter((f) => !isProtectedFile(f));
  const allSelectableChecked =
    selectable.length > 0 && selectable.every((f) => selected.has(f.id));
  const someChecked = files.some((f) => selected.has(f.id));

  const toggleFile = (file: StorageFileDto, checked: CheckedState) => {
    if (isProtectedFile(file)) return;
    setSelected((prev) => {
      const next = new Set(prev);
      if (checked === true) {
        next.add(file.id);
      } else {
        next.delete(file.id);
      }
      return next;
    });
  };

  const toggleAll = (checked: CheckedState) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (checked === true) {
        selectable.forEach((f) => next.add(f.id));
      } else {
        files.forEach((f) => next.delete(f.id));
      }
      return next;
    });
  };

  // ---- 删除 ----
  const finishCleanup = (result: CleanupResults | null) => {
    setCleanupResults(result);
    // A cancelled refresh must never expose the pre-deletion list again.
    setFiles([]);
    setTotal(0);
    setOverallTotal(0);
    void load(filters);
  };

  const runDelete = async (targets: StorageFileDto[]) => {
    setDeleting(true);
    const results: StorageDeleteResult[] = [];
    for (const target of targets) {
      try {
        results.push(await storageApi.delete(target.id, { retry: 0 }));
      } catch (error) {
        // 409 受保护（竞态变化）/ 404 已消失 / 500 盘删失败
        if (error instanceof ApiError && error.code === 409) {
          const reasons = error.details?.reasons;
          results.push({
            status: "skipped",
            id: target.id,
            reasons: Array.isArray(reasons) && reasons.length && reasons.every(reason => typeof reason === "string")
              ? reasons : ["protected"],
          });
        } else if (error instanceof ApiError && error.code === 404) {
          results.push({ status: "skipped", id: target.id, reasons: ["gone"], error: "not_found" });
        } else {
          results.push({
            status: "failed",
            id: target.id,
            error: error instanceof Error ? error.message : "unknown",
          });
        }
      }
    }
    setDeleting(false);
    setConfirmDelete(null);
    finishCleanup({ items: results });
  };

  const runCleanup = async (days: number) => {
    setCleaning(true);
    try {
      finishCleanup(await storageApi.cleanup({ olderThanDays: days }, { retry: 0 }));
    } catch (error) {
      // A lost response can mean a partially completed cleanup.
      finishCleanup(null);
      reportSettingsError(error, t("cleanup.failed"));
    } finally {
      setCleaning(false);
      setConfirmCleanup(null);
    }
  };

  const reasonLabel = (reason: string) => t(`reason.${reason}`, { defaultValue: reason });
  const resultItems = cleanupResults?.items ?? [];
  const summary = summarizeCleanupItems(resultItems);
  const resultDetails = resultItems.filter(item => item.status !== "deleted" || item.error || item.alreadyMissing);

  // ---- 渲染 ----
  return (
    <div className="rk-management flex min-h-svh flex-col">
      <header className="rk-tool-bar sticky top-0 z-20">
        <div className="mx-auto flex w-full max-w-[1440px] items-center gap-3 px-4 py-2">
          <Button variant="ghost" size="sm" asChild>
            <Link to={chatPath}>
              <ArrowLeft className="size-4" />
              {t("nav.back_to_chat")}
            </Link>
          </Button>
          <h1 className="text-sm font-semibold">{t("nav.title")}</h1>
        </div>
      </header>

      <main className="mx-auto w-full max-w-[1440px] flex-1 px-4 py-4">
        <div className="space-y-4">
          <SettingsPageHeader
            title={t("page.title")}
            description={t("page.description")}
            actions={
              <div className="flex items-center gap-2">
                {overallTotal > 0 && !listError && (
                  <Button variant="outline" size="sm" disabled={loading || cleaning}
                    onClick={() => setConfirmCleanup(ageFilter === "all" ? 7 : Number(ageFilter))}>
                    <BrushCleaning className="size-4" />
                    {t("cleanup.title")}
                  </Button>
                )}
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={loading}
                  onClick={() => void load(filters)}
                >
                  {loading ? (
                    <Loader2 className="size-4 animate-spin" />
                  ) : (
                    <RefreshCw className="size-4" />
                  )}
                  {t("list.refresh")}
                </Button>
              </div>
            }
          />

          {overallTotal > 0 && (<>
          {/* 保护语义说明 + 24h 离线草稿限制（如实告知，不承诺永存） */}
          <div className="max-w-prose text-xs leading-5 text-muted-foreground sm:max-w-none">
            <p>{t("page.notice_protected")}</p>
            <p>{t("page.notice_draft_window")}</p>
          </div>

          {/* 总量条 */}
          <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-sm text-muted-foreground">
            <span>
              {t("list.total", {
                count: overallTotal,
                size: formatBytes(overallSizeBytes),
              })}
            </span>
            {!loading && !listError && (query || ageFilter !== "all") && (
              <span>
                {t("list.filtered", {
                  count: total,
                  size: formatBytes(totalSizeBytes),
                })}
              </span>
            )}
          </div>

          {/* 过滤条 */}
          <div className="flex flex-col gap-2 sm:flex-row sm:items-center">
            <div className="relative flex-1">
              <Search className="absolute top-1/2 left-3 size-4 -translate-y-1/2 text-muted-foreground" />
              <Input
                value={queryInput}
                onChange={(e) => setQueryInput(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Enter" && !e.nativeEvent.isComposing) void load({ query: queryInput, ageFilter });
                }}
                placeholder={t("list.search_placeholder")}
                className="pl-9"
              />
            </div>
            <div className="flex items-center gap-2">
              <Select value={ageFilter} onValueChange={next => void load({ query, ageFilter: next })}>
                <SelectTrigger className="w-[150px]">
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  <SelectItem value="all">{t("filter.age_all")}</SelectItem>
                  {CLEANUP_DAYS.map((d) => (
                    <SelectItem key={d} value={String(d)}>
                      {t("filter.age_days", { days: d })}
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
              <Button
                type="button"
                variant="secondary"
                disabled={loading}
                onClick={() => void load({ query: queryInput, ageFilter })}
              >
                {t("list.apply")}
              </Button>
              {(loading || loadingMore) && (
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  onClick={() => {
                    listAbortRef.current?.abort();
                    if (pendingFilters && queryInput === pendingFilters.query) setQueryInput(filters.query);
                    setPendingFilters(null);
                    setLoadingMore(false);
                  }}
                >
                  <X className="size-4" />
                  {t("list.cancel")}
                </Button>
              )}
            </div>
          </div>

          </>)}

          {/* 批量条 */}
          {!listError && selected.size > 0 && (
            <div className="flex items-center justify-between rounded-lg border bg-accent/40 px-3 py-2">
              <span className="text-sm">{t("list.selected", { count: selected.size })}</span>
              <div className="flex items-center gap-2">
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  onClick={() => setSelected(new Set())}
                >
                  {t("list.clear_selection")}
                </Button>
                <Button
                  type="button"
                  variant="destructive"
                  size="sm"
                  disabled={deleting}
                  onClick={() => setConfirmDelete(selectable.filter((f) => selected.has(f.id)))}
                >
                  <Trash2 className="size-4" />
                  {t("list.delete_selected")}
                </Button>
              </div>
            </div>
          )}

          {/* 列表 */}
          {loading ? (
            <div className="flex items-center justify-center py-16">
              <Spinner className="size-6" />
            </div>
          ) : listError ? (
            <div className="rounded-xl border border-destructive/40 bg-destructive/5 px-4 py-10 text-center">
              <p className="text-sm text-destructive">{listError.message || t("list.load_failed")}</p>
              <Button
                type="button"
                variant="outline"
                size="sm"
                className="mt-3"
                onClick={() => void load(filters)}
              >
                {t("list.retry")}
              </Button>
            </div>
          ) : files.length === 0 ? (
            <div className="rounded-xl border border-dashed px-4 py-16 text-center">
              <FileIcon className="mx-auto mb-3 size-8 text-muted-foreground" />
              <p className="text-sm text-muted-foreground">{t(overallTotal > 0 ? "list.no_matches" : "list.empty")}</p>
            </div>
          ) : (
            <div className="rk-group overflow-hidden">
              {/* 表头（sm+） */}
              <div className="hidden items-center gap-3 border-b bg-muted/40 px-3 py-2 text-xs text-muted-foreground sm:flex">
                <Checkbox
                  checked={
                    allSelectableChecked ? true : someChecked ? "indeterminate" : false
                  }
                  onCheckedChange={toggleAll}
                  disabled={selectable.length === 0}
                  aria-label={t("list.select_all")}
                />
                <span className="w-10" />
                <span className="flex-1">{t("col.name")}</span>
                <span className="w-28">{t("col.type")}</span>
                <span className="w-20 text-right">{t("col.size")}</span>
                <span className="w-28">{t("col.time")}</span>
                <span className="w-44">{t("col.protection")}</span>
                <span className="w-20" />
              </div>

              <div className="divide-y">
                {files.map((file) => (
                  <FileRow
                    key={file.id}
                    file={file}
                    checked={selected.has(file.id)}
                    disabled={isProtectedFile(file)}
                    reasonLabel={reasonLabel}
                    onToggle={(checked) => toggleFile(file, checked)}
                    onPreview={isPreviewable(file.mimeType) ? () => setPreviewTarget(file) : null}
                    downloadHref={storageDownloadUrl(file.id)}
                    previewSrc={storagePreviewUrl(file.id)}
                    downloadLabel={t("action.download")}
                    previewLabel={t("action.preview")}
                  />
                ))}
              </div>
            </div>
          )}

          {/* 分页 */}
          {hasMore && !loading && !listError && (
            <div className="flex items-center justify-center gap-3">
              <Button
                type="button"
                variant="outline"
                disabled={loadingMore}
                onClick={() => void load(filters, files.length)}
              >
                {loadingMore && <Loader2 className="size-4 animate-spin" />}
                {t("list.load_more", { loaded: files.length, total })}
              </Button>
            </div>
          )}

        </div>
      </main>

      {/* 删除确认 */}
      <Dialog open={confirmDelete != null} onOpenChange={(o) => !o && !deleting && setConfirmDelete(null)}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("delete.title")}</DialogTitle>
            <DialogDescription>
              {t("delete.description", { count: confirmDelete?.length ?? 0 })}
            </DialogDescription>
          </DialogHeader>
          <p className="text-xs text-muted-foreground">{t("delete.warning")}</p>
          <DialogFooter>
            <Button variant="outline" onClick={() => setConfirmDelete(null)} disabled={deleting}>
              {t("common.cancel")}
            </Button>
            <Button
              variant="destructive"
              disabled={deleting}
              onClick={() => confirmDelete && void runDelete(confirmDelete)}
            >
              {deleting ? <Loader2 className="size-4 animate-spin" /> : null}
              {t("common.confirm_delete")}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* 清理确认 */}
      <Dialog open={confirmCleanup != null} onOpenChange={open => { if (!open && !cleaning) setConfirmCleanup(null); }}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{t("cleanup.title")}</DialogTitle>
            <DialogDescription>{t("cleanup.description")}</DialogDescription>
          </DialogHeader>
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
        <DialogContent className="max-h-[80vh] overflow-hidden">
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
          {cleanupResults?.truncated && (
            <p role="status" className="text-sm">{t("cleanup.truncated", { count: cleanupResults.items.length })}</p>
          )}
          {resultDetails.length > 0 ? (
            <div className="max-h-72 overflow-y-auto rounded-lg border">
              {resultDetails.map((r, i) => (
                <div
                  key={r.id ?? i}
                  className="flex items-start gap-2 border-b px-3 py-2 text-xs last:border-b-0"
                >
                  <Badge variant={r.status === "failed" || r.error ? "destructive" : "secondary"}>
                    {t(`result.status.${r.status}`, { defaultValue: r.status })}
                  </Badge>
                  <div className="min-w-0 flex-1">
                    <p className="font-mono">#{r.id ?? "?"}</p>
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
            <DialogTitle className="truncate">{previewTarget?.displayName}</DialogTitle>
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

function FileRow({
  file,
  checked,
  disabled,
  reasonLabel,
  onToggle,
  onPreview,
  downloadHref,
  previewSrc,
  downloadLabel,
  previewLabel,
}: {
  file: StorageFileDto;
  checked: boolean;
  disabled: boolean;
  reasonLabel: (r: string) => string;
  onToggle: (checked: CheckedState) => void;
  onPreview: (() => void) | null;
  downloadHref: string;
  previewSrc: string;
  downloadLabel: string;
  previewLabel: string;
}) {
  return (
    <div className="flex items-center gap-3 px-3 py-2.5">
      <Checkbox
        checked={checked}
        onCheckedChange={onToggle}
        disabled={disabled}
        aria-label={file.displayName}
      />

      {/* 缩略/图标 */}
      <div className="flex size-10 shrink-0 items-center justify-center overflow-hidden rounded-lg bg-muted">
        {file.mimeType.startsWith("image/") && file.existsOnDisk ? (
          <img src={previewSrc} alt="" className="size-full object-cover" loading="lazy" />
        ) : file.mimeType.startsWith("image/") ? (
          <ImageIcon className="size-4 text-muted-foreground" />
        ) : (
          <FileIcon className="size-4 text-muted-foreground" />
        )}
      </div>

      {/* 名称 + 移动端信息（含保护原因，小屏不丢） */}
      <div className="min-w-0 flex-1">
        <p className="truncate text-sm font-medium">{file.displayName}</p>
        <div className="mt-0.5 flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-muted-foreground sm:hidden">
          <span>{file.mimeType}</span>
          <span>{formatBytes(file.sizeBytes)}</span>
          <span>{formatEpochMillis(file.createdAt)}</span>
        </div>
        {file.protectionReasons.length > 0 && (
          <div className="mt-0.5 flex flex-wrap gap-1 sm:hidden">
            {file.protectionReasons.map((r) => (
              <Badge key={r} variant={r === "check_failed" ? "destructive" : "secondary"} className="gap-0.5">
                <Lock className="size-3" />
                {reasonLabel(r)}
              </Badge>
            ))}
          </div>
        )}
      </div>

      {/* 桌面列 */}
      <span className="hidden w-28 truncate text-xs text-muted-foreground sm:block">
        {file.mimeType}
      </span>
      <span className="hidden w-20 text-right text-xs sm:block">
        {formatBytes(file.sizeBytes)}
      </span>
      <span className="hidden w-28 text-xs text-muted-foreground sm:block">
        {formatEpochMillis(file.createdAt)}
      </span>

      {/* 保护原因 */}
      <div className="hidden w-44 flex-wrap gap-1 sm:flex">
        {file.protectionReasons.length > 0 ? (
          file.protectionReasons.map((r) => (
            <Badge
              key={r}
              variant={r === "check_failed" ? "destructive" : "secondary"}
              className="gap-0.5"
            >
              <Lock className="size-3" />
              {reasonLabel(r)}
            </Badge>
          ))
        ) : !file.existsOnDisk ? (
          <Badge variant="outline">{reasonLabel("orphaned_row")}</Badge>
        ) : (
          <span className="text-xs text-muted-foreground">{reasonLabel("none")}</span>
        )}
      </div>

      {/* 操作 */}
      <div className="flex w-20 shrink-0 items-center justify-end gap-0.5">
        {onPreview && (
          <Button type="button" variant="ghost" size="icon" className="size-7" onClick={onPreview}>
            <Eye className="size-4" />
            <span className="sr-only">{previewLabel}</span>
          </Button>
        )}
        <Button type="button" variant="ghost" size="icon" className="size-7" asChild>
          <a href={downloadHref} download={file.displayName} aria-label={downloadLabel}>
            <Download className="size-4" />
          </a>
        </Button>
      </div>
    </div>
  );
}
