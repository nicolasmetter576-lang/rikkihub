import * as React from "react";
import { useQuery } from "@tanstack/react-query";

import { Archive, CopyPlus, FolderInput, Loader2, Trash2, X } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { cn } from "~/lib/utils";
import {
  isWorkspaceSelectionAll,
  workspaceApi,
  sortWorkspaceEntries,
  pruneWorkspaceSelection,
  nextSelectionForScope,
  setWorkspaceSelectionAll,
  toggleWorkspaceSelection,
  validateWorkspaceBatchPaths,
  WORKSPACE_BATCH_MAX_PATHS,
  WORKSPACE_MAX_PATH_CHARS,
  isSelectableWorkspaceEntry,
} from "@overlay/lib/workspace";
import type { WorkspaceFileEntry, WorkspaceStorageArea } from "@overlay/types/workspace";

export function useWorkspaceDirectory(
  workspaceId: string,
  area: WorkspaceStorageArea,
  path: string,
  { enabled = true, topology, view, noWake = true }: { enabled?: boolean; topology?: string; view?: string; noWake?: boolean } = {},
) {
  const queryKey = ["workspace-directory", workspaceId, area, path, topology, noWake ? "noWake" : "wake"];
  const query = useQuery({
    queryKey,
    queryFn: () => workspaceApi.listFiles(workspaceId, area, path, noWake ? { noWake: true } : undefined),
    enabled,
    retry: false,
    refetchOnWindowFocus: false,
    refetchOnMount: "always",
  });
  // Re-entering a cached directory needs a current listing before it can be acted on.
  // An ordinary refresh of this same open directory keeps its existing rows.
  const listing = enabled && query.isFetchedAfterMount && !query.error ? query.data : undefined;
  const entries = React.useMemo(() => sortWorkspaceEntries(listing?.entries ?? []), [listing]);
  const selection = useWorkspaceFileSelection(JSON.stringify([...queryKey, view]));
  const { setSelected } = selection;
  React.useEffect(() => {
    if (listing) setSelected((prev) => pruneWorkspaceSelection(prev, entries));
  }, [listing, entries, setSelected]);
  const { refetch } = query;
  const reload = React.useCallback(async () => { if (enabled) await refetch(); }, [enabled, refetch]);
  return { directoryKey: JSON.stringify(queryKey), entries, selection, reload, loading: !listing && !query.error, error: query.error };
}

export function useWorkspaceFileSelection(scopeKey: string) {
  // {scopeKey, selected} 合一存储：scope 变化经 nextSelectionForScope 清空
  const [state, setState] = React.useState<{ scopeKey: string; selected: ReadonlySet<string> }>(
    () => ({ scopeKey, selected: new Set() }),
  );
  if (state.scopeKey !== scopeKey) {
    setState(nextSelectionForScope(state, scopeKey));
  }
  const selected = state.selected;
  const setSelected = React.useCallback(
    (updater: ReadonlySet<string> | ((prev: ReadonlySet<string>) => ReadonlySet<string>)) => {
      setState((prev) => prev.scopeKey !== scopeKey ? prev : ({
        scopeKey,
        selected: typeof updater === "function" ? updater(prev.selected) : updater,
      }));
    },
    [scopeKey],
  );

  const toggle = React.useCallback((path: string) => {
    setSelected((prev) => toggleWorkspaceSelection(prev, path));
  }, [setSelected]);

  const setAll = React.useCallback(
    (entries: ReadonlyArray<WorkspaceFileEntry>, all: boolean) => {
      setSelected(setWorkspaceSelectionAll(entries, all));
    },
    [setSelected],
  );

  const clear = React.useCallback(() => {
    setSelected(new Set());
  }, [setSelected]);

  /** 批操作结束后用给定路径集替换选择（如保留失败项）。 */
  const replace = React.useCallback((paths: Iterable<string>) => {
    setSelected(new Set(paths));
  }, [setSelected]);

  return { selected, toggle, setAll, clear, replace, setSelected };
}

export interface WorkspaceSelectionBarProps {
  entries: ReadonlyArray<WorkspaceFileEntry>;
  selected: ReadonlySet<string>;
  busy: boolean;
  /** 批量操作进行中（禁用全部交互） */
  pending?: boolean;
  onToggleAll: (all: boolean) => void;
  onSelectPaths?: (paths: string[]) => void;
  onClear: () => void;
  onArchive: () => void;
  onDelete: () => void;
  /** 多选移动（只在 FILES 区提供；不传则不显示） */
  onMove?: () => void;
  /** 多选复制（只在 FILES 区提供；不传则不显示） */
  onCopy?: () => void;
  /** 紧凑模式（聊天侧面板）：只留图标与计数 */
  compact?: boolean;
  className?: string;
}

/**
 * 文件列表的选择工具条：当前页全选 checkbox + 选中计数 + 下载 ZIP / 批删。
 * 详情页文件浏览器与聊天侧文件面板共用，交互保持一致。
 */
export function WorkspaceSelectionBar({
  entries,
  selected,
  busy,
  pending = false,
  onToggleAll,
  onSelectPaths,
  onClear,
  onArchive,
  onDelete,
  onMove,
  onCopy,
  compact = false,
  className,
}: WorkspaceSelectionBarProps) {
  const { t } = useTranslation("workspace");
  const disabled = busy || pending;
  const allSelected = isWorkspaceSelectionAll(selected, entries);
  const someSelected = selected.size > 0;
  const paths = React.useMemo(() => [...selected], [selected]);
  const invalidReason = validateWorkspaceBatchPaths(paths);
  const overLimit = invalidReason === "too_many";
  const tooLong = paths.filter((path) => path.length > WORKSPACE_MAX_PATH_CHARS);
  const selectable = React.useMemo(() => entries
    .filter((entry) => isSelectableWorkspaceEntry(entry) && entry.path.length <= WORKSPACE_MAX_PATH_CHARS)
    .map((entry) => entry.path), [entries]);

  return (
    <div
      className={cn(
        "@container flex min-h-11 flex-wrap items-center gap-1 border-y bg-background px-1 py-1",
        !compact && "sticky top-12 z-10",
        className,
      )}
      data-testid="workspace-selection-bar"
    >
      <label
        className={cn(
          "flex items-center gap-2 text-xs text-muted-foreground",
          disabled && "opacity-60",
        )}
      >
        <Checkbox
          checked={allSelected ? true : someSelected ? "indeterminate" : false}
          disabled={disabled}
          onCheckedChange={(checked) => onToggleAll(checked === true)}
          aria-label={t("selection.select_all")}
        />
        {(!compact || !someSelected) && <span className={someSelected ? "hidden @min-[34rem]:inline" : undefined}>{t("selection.select_all")}</span>}
      </label>
      {someSelected && <span className="text-xs text-muted-foreground" data-testid="selection-count">
        <span className="hidden @min-[34rem]:inline">{t("selection.selected", { count: selected.size })}</span>
        <span className="@min-[34rem]:hidden">{selected.size}</span>
      </span>}
      {onSelectPaths && selectable.length > WORKSPACE_BATCH_MAX_PATHS && (
        <select
          className="h-7 max-w-32 rounded bg-muted px-1 text-xs"
          aria-label={t("selection.batch")}
          disabled={disabled}
          value=""
          onChange={(event) => {
            const start = Number(event.target.value);
            onSelectPaths(selectable.slice(start, start + WORKSPACE_BATCH_MAX_PATHS));
          }}
        >
          <option value="" disabled>{t("selection.batch")}</option>
          {Array.from({ length: Math.ceil(selectable.length / WORKSPACE_BATCH_MAX_PATHS) }, (_, index) => {
            const start = index * WORKSPACE_BATCH_MAX_PATHS;
            return <option key={start} value={start}>{start + 1}–{Math.min(selectable.length, start + WORKSPACE_BATCH_MAX_PATHS)}</option>;
          })}
        </select>
      )}
      {overLimit && <span className="text-xs text-destructive">
        {t("selection.too_many", { max: WORKSPACE_BATCH_MAX_PATHS })}
      </span>}
      {tooLong.length > 0 && <details className="w-full break-all text-xs text-destructive">
        <summary className="cursor-pointer">{t("selection.path_long", { count: tooLong.length })}</summary>
        {tooLong.map((path) => <p key={path}>{path}</p>)}
        <Button size="sm" variant="outline" disabled={disabled} onClick={() =>
          onSelectPaths?.(paths.filter((path) => path.length <= WORKSPACE_MAX_PATH_CHARS))
        }>{t("selection.exclude_long")}</Button>
      </details>}
      {someSelected && <div className="ml-auto flex flex-wrap items-center gap-0.5">
          <Button
            type="button"
            size="icon-sm"
            variant="ghost"
            disabled={disabled}
            onClick={onClear}
            title={t("selection.clear")}
          >
            <X className="size-4" />
          </Button>
        {onMove ? (
          <Button
            type="button"
            size="icon-sm"
            variant="outline"
            className={compact ? "" : "@min-[34rem]:w-auto @min-[34rem]:px-2"}
            disabled={disabled || invalidReason != null}
            onClick={onMove}
            title={t("selection.move")}
            data-testid="selection-move"
          >
            <FolderInput className="size-4" />
            {!compact && <span className="hidden @min-[34rem]:inline">{t("selection.move")}</span>}
          </Button>
        ) : null}
        {onCopy ? (
          <Button
            type="button"
            size="icon-sm"
            variant="outline"
            className={compact ? "" : "@min-[34rem]:w-auto @min-[34rem]:px-2"}
            disabled={disabled || invalidReason != null}
            onClick={onCopy}
            title={t("selection.copy")}
            data-testid="selection-copy"
          >
            <CopyPlus className="size-4" />
            {!compact && <span className="hidden @min-[34rem]:inline">{t("selection.copy")}</span>}
          </Button>
        ) : null}
        <Button
          type="button"
          size="icon-sm"
          variant="outline"
          className={compact ? "" : "@min-[34rem]:w-auto @min-[34rem]:px-2"}
          disabled={disabled || invalidReason != null}
          onClick={onArchive}
          title={t("selection.download_zip")}
        >
          {pending ? <Loader2 className="size-4 animate-spin" /> : <Archive className="size-4" />}
          {!compact && <span className="hidden @min-[34rem]:inline">{t("selection.download_zip")}</span>}
        </Button>
        <Button
          type="button"
          size="icon-sm"
          variant="outline"
          className="text-destructive hover:bg-destructive/10 hover:text-destructive @min-[34rem]:w-auto @min-[34rem]:px-2"
          disabled={disabled || invalidReason != null}
          onClick={onDelete}
          title={t("selection.delete")}
        >
          <Trash2 className="size-4" />
          {!compact && <span className="hidden @min-[34rem]:inline">{t("selection.delete")}</span>}
        </Button>
      </div>}
    </div>
  );
}

/** 行内 checkbox（共享样式）。 */
export function WorkspaceEntryCheckbox({
  path,
  name,
  selected,
  disabled,
  onToggle,
}: {
  path: string;
  name: string;
  selected: boolean;
  disabled: boolean;
  onToggle: (path: string) => void;
}) {
  const { t } = useTranslation("workspace");
  if (name === "..") return <span className="size-4 shrink-0" aria-hidden />;
  return (
    <Checkbox
      className="shrink-0"
      checked={selected}
      disabled={disabled}
      aria-label={t("selection.select_entry", { name })}
      onCheckedChange={() => onToggle(path)}
      onClick={(event) => event.stopPropagation()}
    />
  );
}
