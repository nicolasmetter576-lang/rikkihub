import { ApiError } from "~/services/api";
import { workspaceEditorErrorKey } from "@overlay/lib/workspace-editor-errors";
import { useEditorDialogViewport, useWorkspaceEditorSession, WorkspaceEditorDialogFooter } from "@overlay/components/workspace/use-workspace-editor-session";
import * as React from "react";

import {
  ArrowUp,
  Copy,
  Download,
  FilePlus,
  FileText,
  Folder,
  FolderInput,
  FolderPlus,
  Image as ImageIcon,
  MoreHorizontal,
  PackageOpen,
  Pencil,
  RefreshCw,
  Trash2,
  Upload,
  CopyPlus,
} from "lucide-react";
import { toast } from "sonner";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import {
  CreateNameDialog,
  SettingsSegmented,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { cn } from "~/lib/utils";
import { copyTextToClipboard } from "~/lib/clipboard";
import { useWorkspaceDragUpload } from "@overlay/components/workspace/use-workspace-drag-upload";
import { useWorkspaceFileDialogs } from "@overlay/components/workspace/workspace-file-dialogs";
import {
  useWorkspaceDirectory,
  WorkspaceEntryCheckbox,
  WorkspaceSelectionBar,
} from "@overlay/components/workspace/workspace-file-selection";
import {
  detectWorkspaceFileKind,
  downloadWorkspaceArchive,
  formatWorkspaceBytes,
  isWorkspaceAbortError,
  isWorkspaceArchiveName,
  workspaceGuestPath,
  joinWorkspacePath,
  parentWorkspacePath,
  saveBlobAs,
  workspaceApi,
  workspaceFileUrl,
} from "@overlay/lib/workspace";
import { LazyBoundary, LazyLoadingFallback } from "~/components/lazy-boundary";

const WorkspaceTextEditor = React.lazy(() =>
  import("@overlay/components/workspace/workspace-text-editor").then((m) => ({
    default: m.WorkspaceTextEditor,
  })),
);
import type {
  WorkspaceFileContent,
  WorkspaceFileEntry,
  WorkspaceStorageArea,
} from "@overlay/types/workspace";

export function splitWorkspaceDisplayPath(path: string): { prefix: string; leaf: string } {
  const normalized = path.replace(/^\/+|\/+$/g, "");
  if (!normalized) return { prefix: "/", leaf: "" };
  const slash = normalized.lastIndexOf("/");
  if (slash < 0) return { prefix: "/", leaf: normalized };
  return {
    prefix: `/${normalized.slice(0, slash + 1)}`,
    leaf: normalized.slice(slash + 1),
  };
}

export function WorkspaceFileBrowser({
  workspaceId,
  remoteEnabled = false,
  isSandbox = false,
  sandboxWakeAllowed = false,
  onRequestSandboxWake,
  onOpenSandboxSettings,
  topologyKey,
  linuxTopologyKey,
  shellReady = true,
  isSharedRuntime = false,
  initialFile = null,
  onInitialFileClosed,
  scrollContainerRef,
}: {
  workspaceId: string;
  /** 远程直连模式下不显示本机 Linux rootfs 区域 */
  remoteEnabled?: boolean;
  /** 是否为云沙箱工作区（默认不自动唤醒暂停态实例） */
  isSandbox?: boolean;
  /** 用户是否已显式确认唤醒暂停态云沙箱 */
  sandboxWakeAllowed?: boolean;
  /** 遇 409 SANDBOX_PAUSED 时用户点击「唤醒并浏览文件」回调 */
  onRequestSandboxWake?: () => void;
  /** 遇 SANDBOX_LOST / SANDBOX_CONFIG_MISSING 时跳转设置页回调 */
  onOpenSandboxSettings?: () => void;
  /** FILES 区域拓扑指纹；变化时自动重置目录并重拉列表，同时保护未保存草稿 */
  topologyKey?: string;
  /** 仅 LINUX 区域的运行环境拓扑指纹；切换共享/独立或装卸 Linux 时只重置 LINUX 区，绝不打断 FILES 编辑 */
  linuxTopologyKey?: string;
  /** Linux rootfs 是否已就绪；未就绪时在 LINUX 区显示空状态并禁用写操作 */
  shellReady?: boolean;
  /** 当前工作区是否使用全局共享 Linux 环境 */
  isSharedRuntime?: boolean;
  /** FILES 里要直接打开的文本文件 */
  initialFile?: string | null;
  /** 关掉 initialFile 的编辑器之后 */
  onInitialFileClosed?: () => void;
  /** 所属页签的独立滚动容器（切目录时按真实路径隔离并恢复滚动位置） */
  scrollContainerRef?: React.RefObject<HTMLDivElement | null>;
}) {
  const { t } = useTranslation("workspace");
  const [area, setArea] = React.useState<WorkspaceStorageArea>("FILES");
  React.useEffect(() => {
    if (remoteEnabled && area !== "FILES") {
      setArea("FILES");
      setPath("");
    }
  }, [area, remoteEnabled]);
  const lastDirectory = React.useRef({ FILES: "", LINUX: "" });
  const [path, setPath] = React.useState(() => (initialFile ? parentWorkspacePath(initialFile) : ""));
  const dirScrollOffsets = React.useRef(new Map<string, number>());
  const pendingDirScroll = React.useRef<string | null>(null);
  const dirScopeKey = `${topologyKey ?? ""}|${linuxTopologyKey ?? ""}|${area}|${path}`;
  const navigateDirectory = (nextArea: WorkspaceStorageArea, nextPath: string) => {
    const container = scrollContainerRef?.current;
    if (container && container.clientHeight > 0) {
      dirScrollOffsets.current.set(dirScopeKey, container.scrollTop);
    }
    pendingDirScroll.current = `${topologyKey ?? ""}|${linuxTopologyKey ?? ""}|${nextArea}|${nextPath}`;
    if (nextArea !== area) {
      lastDirectory.current[area] = path;
      setArea(nextArea);
    }
    setPath(nextPath);
  };
  const [mkdirOpen, setMkdirOpen] = React.useState(false);
  const [creating, setCreating] = React.useState(false);
  const [editor, setEditor] = React.useState<WorkspaceFileContent | null>(null);
  const [staleEditorTopology, setStaleEditorTopology] = React.useState(false);
  const staleEditorTopologyRef = React.useRef(false);
  staleEditorTopologyRef.current = staleEditorTopology;
  const viewport = useEditorDialogViewport(editor !== null);
  const { session, requestLeave, guard } = useWorkspaceEditorSession((filePath, source, revision) => {
    if (staleEditorTopologyRef.current) {
      return Promise.reject(new Error(t("files.topology_changed_readonly")));
    }
    return workspaceApi.writeFile(workspaceId, filePath, source, revision, editor?.area, editor?.runtimeKey);
  });
  const editorDraft = session.source;
  const setEditorDraft = (value: string) => session.change(value);
  const initialOpened = React.useRef(false);
  const openSeq = React.useRef(0);
  React.useLayoutEffect(() => () => { ++openSeq.current; }, [workspaceId, area, path, topologyKey, linuxTopologyKey]);
  const prevTopologyKeyRef = React.useRef(topologyKey);
  const prevLinuxTopologyKeyRef = React.useRef(linuxTopologyKey);
  const [saving, setSaving] = React.useState(false);
  const [previewUrl, setPreviewUrl] = React.useState<string | null>(null);
  const [batchBusy, setBatchBusy] = React.useState(false);

  const [localWakeAllowed, setLocalWakeAllowed] = React.useState(false);
  React.useEffect(() => {
    setLocalWakeAllowed(false);
  }, [workspaceId, topologyKey]);
  const effectiveWakeAllowed = sandboxWakeAllowed || localWakeAllowed;
  const isLinuxNotReady = area === "LINUX" && !shellReady;

  const { directoryKey, entries: sortedEntries, selection, reload: load, loading, error: directoryError } =
    useWorkspaceDirectory(workspaceId, area, path, {
      enabled: !isLinuxNotReady,
      topology: area === "LINUX" ? linuxTopologyKey : topologyKey,
      noWake: isSandbox ? !effectiveWakeAllowed : true,
    });
  const directoryErrorCode = directoryError instanceof ApiError ? directoryError.errorCode : undefined;

  React.useEffect(() => {
    if (linuxTopologyKey === undefined || linuxTopologyKey === prevLinuxTopologyKeyRef.current) return;
    prevLinuxTopologyKeyRef.current = linuxTopologyKey;
    lastDirectory.current.LINUX = "";
    if (editor?.area === "LINUX") {
      if (session.dirty || session.status === "saving") setStaleEditorTopology(true);
      else {
        session.discard();
        setEditor(null);
      }
    }
    if (area === "LINUX") {
      setPath("");
      selection.clear();
    }
    // selection.clear 稳定
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [area, editor, linuxTopologyKey, session]);

  React.useEffect(() => {
    if (topologyKey === undefined || topologyKey === prevTopologyKeyRef.current) return;
    prevTopologyKeyRef.current = topologyKey;
    lastDirectory.current.FILES = "";
    if (remoteEnabled) setArea("FILES");
    setPath("");
    selection.clear();
    setEditor((currentEditor) => {
      if (!currentEditor) {
        setStaleEditorTopology(false);
        return null;
      }
      if (session.dirty || session.status === "saving") {
        setStaleEditorTopology(true);
        return currentEditor;
      }
      session.discard();
      setStaleEditorTopology(false);
      return null;
    });
    // selection.clear 与 session 稳定
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [remoteEnabled, topologyKey]);

  const saveBeforeOpen = () => {
    if (staleEditorTopologyRef.current) return Promise.resolve(false);
    return session.dirty || session.status === "saving" ? session.save() : Promise.resolve(true);
  };
  const openEditorFile = async (targetPath: string) => {
    if (session.path === targetPath && !staleEditorTopologyRef.current) return;
    if ((session.dirty || session.status === "saving") && !await saveBeforeOpen()) {
      requestLeave(() => {
        setStaleEditorTopology(false);
        void openEditorFile(targetPath);
      });
      return;
    }
    try {
      const seq = ++openSeq.current;
      const content = await workspaceApi.readFile(workspaceId, "FILES", targetPath);
      if (seq === openSeq.current && session.load(content)) {
        setStaleEditorTopology(false);
        setEditor(content);
      }
    } catch (error) {
      toast.error(t(workspaceEditorErrorKey(error, "files.load_failed")));
    }
  };

  const openEntry = async (entry: WorkspaceFileEntry) => {
    const seq = ++openSeq.current;
    if (entry.isDirectory) {
      navigateDirectory(area, entry.path);
      return;
    }
    const kind = detectWorkspaceFileKind(entry.name);
    if (kind === "text") {
      try {
        const content = await workspaceApi.readFile(workspaceId, area, entry.path);
        if (seq === openSeq.current && session.load(content)) {
          setStaleEditorTopology(false);
          setEditor(content);
        }
      } catch (error) {
        toast.error(t(workspaceEditorErrorKey(error, "files.load_failed")));
      }
      return;
    }
    if (kind === "image") {
      setPreviewUrl(workspaceFileUrl(workspaceId, area, entry.path));
      return;
    }
    window.open(workspaceFileUrl(workspaceId, area, entry.path), "_blank", "noopener,noreferrer");
  };

  React.useEffect(() => {
    if (!initialFile) return;
    const seq = ++openSeq.current;
    void (async () => {
      try {
        const content = await workspaceApi.readFile(workspaceId, "FILES", initialFile);
        if (seq === openSeq.current && session.load(content)) {
          initialOpened.current = true;
          setEditor(content);
        }
      } catch (error) {
        toast.error(t(workspaceEditorErrorKey(error, "files.load_failed")));
      }
    })();
    // 只在换文件时打开一次
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [initialFile, workspaceId]);

  React.useEffect(() => {
    if (editor != null || !initialOpened.current) return;
    initialOpened.current = false;
    onInitialFileClosed?.();
  }, [editor, onInitialFileClosed]);

  const closeEditor = () => requestLeave(() => {
    ++openSeq.current;
    session.discard();
    setStaleEditorTopology(false);
    setEditor(null);
  });

  // 上传对两个区都开放，但未安装 Linux 环境时禁用 LINUX 区拖拽上传
  const { dragActive, uploadRef, dragHandlers, handleFileInputChange } = useWorkspaceDragUpload({
    workspaceId,
    area,
    path,
    enabled: !isLinuxNotReady,
    onUploaded: load,
  });

  const {
    dialogs: fileDialogs,
    openCreateFile,
    openCreateDirectory,
    openRename,
    openMove,
    openCopy,
    openDelete,
    openBatchDelete,
    batchDeleting,
    openBatchMove,
    openBatchCopy,
    batchMoving,
    openExtract,
  } = useWorkspaceFileDialogs({
    workspaceId,
    area,
    path,
    directoryKey,
    entries: sortedEntries,
    reload: load,
    onCreated: (content) => {
      if (session.load(content)) setEditor(content);
    },
  });

  const busy = batchBusy || batchDeleting || batchMoving;
  const selectedEntries = React.useMemo(
    () => sortedEntries.filter((entry) => selection.selected.has(entry.path)),
    [selection.selected, sortedEntries],
  );

  const handleArchive = React.useCallback(async () => {
    const paths = selectedEntries.map((entry) => entry.path);
    if (paths.length === 0 || busy) return;
    setBatchBusy(true);
    try {
      const { blob, fileName } = await downloadWorkspaceArchive(workspaceId, area, paths);
      saveBlobAs(blob, fileName);
      toast.success(t("files.archive_done", { count: paths.length }));
    } catch (error) {
      if (isWorkspaceAbortError(error)) return;
      reportSettingsError(error, t("files.archive_failed"));
    } finally {
      setBatchBusy(false);
    }
  }, [area, busy, selectedEntries, t, workspaceId]);

  const handleBatchDelete = React.useCallback(() => {
    if (busy || selectedEntries.length === 0) return;
    openBatchDelete(selectedEntries, (failedPaths) => {
      // 成功项移出选择，失败项保留以便重试
      selection.replace(failedPaths);
    });
  }, [busy, openBatchDelete, selectedEntries, selection]);

  const handleBatchMove = React.useCallback(() => {
    if (busy || selectedEntries.length === 0) return;
    openBatchMove(selectedEntries, (failedPaths) => selection.replace(failedPaths));
  }, [busy, openBatchMove, selectedEntries, selection]);

  const handleBatchCopy = React.useCallback(() => {
    if (busy || selectedEntries.length === 0) return;
    openBatchCopy(selectedEntries, (failedPaths) => selection.replace(failedPaths));
  }, [busy, openBatchCopy, selectedEntries, selection]);

  const copyPath = async (entry: WorkspaceFileEntry) => {
    try {
      await copyTextToClipboard(workspaceGuestPath(area, entry.path));
      toast.success(t("files.path_copied"));
    } catch {
      toast.error(t("files.copy_failed"));
    }
  };

  const displayPath = React.useMemo(() => splitWorkspaceDisplayPath(path), [path]);
  const showSelectionBar = !loading && !directoryError && sortedEntries.length > 0;

  React.useLayoutEffect(() => {
    if (pendingDirScroll.current !== dirScopeKey || loading) return;
    const container = scrollContainerRef?.current;
    if (!container || container.clientHeight === 0) return;
    pendingDirScroll.current = null;
    container.scrollTop = dirScrollOffsets.current.get(dirScopeKey) ?? 0;
  }, [dirScopeKey, loading, sortedEntries.length, scrollContainerRef]);

  return (
    <div
      className={cn(
        "@container relative space-y-2",
        dragActive && "rounded-xl border-primary/40 bg-primary/5 ring-2 ring-primary/30",
      )}
      {...dragHandlers}
    >
      {dragActive ? (
        <div className="pointer-events-none absolute inset-0 z-20 flex items-center justify-center rounded-xl border-2 border-dashed border-primary/50 bg-background/80 px-4 text-center text-sm font-medium text-primary">
          {t("files.drop_to_upload")}
        </div>
      ) : null}
      <div className="flex flex-wrap items-center gap-2">
        {remoteEnabled ? null : (
          <SettingsSegmented
            value={area}
            onChange={(next) => {
              navigateDirectory(next, lastDirectory.current[next]);
            }}
            options={[
              { value: "FILES", label: t("files.area_files") },
              { value: "LINUX", label: t("files.area_linux") },
            ]}
          />
        )}
        <div className="ml-auto flex flex-wrap items-center gap-1 max-sm:[&_button]:size-8 max-sm:[&_button]:p-0">
          <Button aria-label={t("detail.refresh")} title={t("detail.refresh")} type="button" size="sm" variant="outline" onClick={() => void load()}>
            <RefreshCw className="size-4" />
            <span className="hidden sm:inline">{t("detail.refresh")}</span>
          </Button>
          <Button aria-label={t("files.new_folder")} title={t("files.new_folder")}
            type="button"
            size="sm"
            variant="outline"
            disabled={isLinuxNotReady}
            onClick={() => {
              // Preserve the pre-existing LINUX mkdir UI; no new creation capability there.
              if (area === "FILES") openCreateDirectory();
              else setMkdirOpen(true);
            }}
          >
            <FolderPlus className="size-4" />
            <span className="hidden sm:inline">{t("files.new_folder")}</span>
          </Button>
          {area === "FILES" ? (
            <Button aria-label={t("files.new_file")} title={t("files.new_file")} type="button" size="sm" variant="outline" onClick={openCreateFile}>
              <FilePlus className="size-4" />
              <span className="hidden sm:inline">{t("files.new_file")}</span>
            </Button>
          ) : null}
          <Button aria-label={t("files.upload")} title={t("files.upload")}
            type="button"
            size="sm"
            disabled={isLinuxNotReady}
            onClick={() => uploadRef.current?.click()}
          >
            <Upload className="size-4" />
            <span className="hidden sm:inline">{t("files.upload")}</span>
          </Button>
          <input
            ref={uploadRef}
            type="file"
            multiple
            className="hidden"
            onChange={handleFileInputChange}
          />
        </div>
      </div>

      <div
        className="sticky top-0 z-10 border-y bg-background"
        data-testid="workspace-file-sticky-bar"
      >
        <div className="flex min-h-9 items-center gap-1.5 px-1 py-1 text-xs text-muted-foreground sm:text-sm">
          <Button
            type="button"
            size="sm"
            variant="ghost"
            className="h-7 shrink-0 px-2"
            disabled={!path}
            onClick={() => navigateDirectory(area, parentWorkspacePath(path))}
          >
            <ArrowUp className="size-3.5" />
            {t("files.up")}
          </Button>
          {!remoteEnabled && area === "LINUX" ? (
            <span className="max-w-24 shrink-0 truncate rounded bg-muted px-1.5 py-0.5 text-[11px] font-medium text-foreground/80">
              {t("files.area_linux")}
            </span>
          ) : null}
          <span
            className="flex min-w-0 flex-1 items-baseline font-mono"
            title={`/${path}`}
            data-testid="workspace-current-path"
          >
            <span
              className={
                displayPath.leaf
                  ? displayPath.prefix.length > 1
                    ? "min-w-0 truncate"
                    : "shrink-0"
                  : "font-medium text-foreground"
              }
            >
              {displayPath.prefix}
            </span>
            {displayPath.leaf ? (
              <span
                className={cn(
                  "truncate font-medium text-foreground",
                  displayPath.prefix.length > 1 ? "max-w-[65%] shrink-0" : "min-w-0 flex-1",
                )}
              >
                {displayPath.leaf}
              </span>
            ) : null}
          </span>
        </div>

        {showSelectionBar ? (
          <WorkspaceSelectionBar
            className="static top-auto z-auto border-b-0"
            entries={sortedEntries}
            selected={selection.selected}
            busy={loading}
            pending={busy}
            onToggleAll={(all) => selection.setAll(sortedEntries, all)}
            onSelectPaths={selection.replace}
            onClear={selection.clear}
            onArchive={() => void handleArchive()}
            onDelete={handleBatchDelete}
            onMove={area === "FILES" ? handleBatchMove : undefined}
            onCopy={area === "FILES" ? handleBatchCopy : undefined}
          />
        ) : null}
      </div>

      {area === "LINUX" && shellReady && isSharedRuntime ? (
        <div
          className="rounded-lg border bg-muted/40 px-3 py-2 text-xs text-muted-foreground"
          data-testid="linux-shared-warning"
        >
          {t("files.linux_shared_warning")}
        </div>
      ) : null}

      <div className="overflow-hidden rounded-xl border">
        {isLinuxNotReady ? (
          <p className="px-4 py-10 text-center text-sm text-muted-foreground" data-testid="linux-not-installed-hint">
            {t("files.linux_not_installed_hint")}
          </p>
        ) : loading ? (
          <p className="px-4 py-10 text-center text-sm text-muted-foreground">{t("list.loading")}</p>
        ) : directoryError ? (
          <div className="space-y-2 p-4 text-center text-sm" role="alert">
            <p>{t(workspaceEditorErrorKey(directoryError, "files.load_failed"))}</p>
            {directoryErrorCode === "SANDBOX_PAUSED" ? (
              <Button
                type="button"
                size="sm"
                onClick={() => {
                  setLocalWakeAllowed(true);
                  onRequestSandboxWake?.();
                }}
              >
                {t("sandbox.paused_wake_action")}
              </Button>
            ) : (directoryErrorCode === "SANDBOX_LOST" || directoryErrorCode === "SANDBOX_CONFIG_MISSING") && onOpenSandboxSettings ? (
              <Button type="button" variant="outline" size="sm" onClick={onOpenSandboxSettings}>
                {t("detail.settings")}
              </Button>
            ) : (
              <Button variant="outline" size="sm" onClick={() => void load()}>{t("chat_panel.retry")}</Button>
            )}
          </div>
        ) : sortedEntries.length === 0 ? (
          <p className="px-4 py-10 text-center text-sm text-muted-foreground">{t("files.empty")}</p>
        ) : (
          <ul>
            {sortedEntries.map((entry) => {
              const kind = detectWorkspaceFileKind(entry.name);
              const Icon = entry.isDirectory ? Folder : kind === "image" ? ImageIcon : FileText;
              return (
                <li
                  key={`${entry.path}:${entry.isDirectory ? "dir" : "file"}`}
                  data-entry-path={entry.path}
                  className="border-b last:border-b-0"
                >
                  <div className="flex items-center gap-3 px-3 py-2">
                    <WorkspaceEntryCheckbox
                      path={entry.path}
                      name={entry.name}
                      selected={selection.selected.has(entry.path)}
                      disabled={busy}
                      onToggle={selection.toggle}
                    />
                    <button
                      type="button"
                      className="flex min-w-0 flex-1 items-center gap-3 text-left"
                      onClick={() => void openEntry(entry)}
                    >
                      <Icon className={cn("size-4 shrink-0", entry.isDirectory ? "text-primary" : "text-muted-foreground")} />
                      <span className="min-w-0 flex-1 break-all text-sm">{entry.name}</span>
                      <span className="hidden text-xs text-muted-foreground sm:inline">
                        {entry.isDirectory ? "" : formatWorkspaceBytes(entry.sizeBytes)}
                      </span>
                    </button>
                    <DropdownMenu>
                      <DropdownMenuTrigger asChild>
                        <Button type="button" size="icon-sm" variant="ghost" aria-label={t("files.more_for", { name: entry.name })}>
                          <MoreHorizontal className="size-4" />
                        </Button>
                      </DropdownMenuTrigger>
                      <DropdownMenuContent align="end">
                        {entry.isDirectory || kind !== "other" ? (
                          <DropdownMenuItem onClick={() => void openEntry(entry)}>
                            {entry.isDirectory ? t("files.open") : kind === "text" ? t("files.edit") : t("files.preview")}
                          </DropdownMenuItem>
                        ) : null}
                        {area === "FILES" ? (
                          <>
                            <DropdownMenuItem onClick={() => openRename(entry)}>
                              <Pencil className="size-4" />
                              {t("files.rename")}
                            </DropdownMenuItem>
                            <DropdownMenuItem onClick={() => openMove(entry)}>
                              <FolderInput className="size-4" />
                              {t("files.move")}
                            </DropdownMenuItem>
                            <DropdownMenuItem onClick={() => openCopy(entry)} data-testid="workspace-copy-to">
                              <CopyPlus className="size-4" />
                              {t("files.copy_to")}
                            </DropdownMenuItem>
                          </>
                        ) : null}
                        <DropdownMenuItem onClick={() => void copyPath(entry)}>
                          <Copy className="size-4" />
                          {t("files.copy_path")}
                        </DropdownMenuItem>
                        {area === "FILES" && !entry.isDirectory && isWorkspaceArchiveName(entry.name) ? (
                          <DropdownMenuItem onClick={() => openExtract(entry)}>
                            <PackageOpen className="size-4" />
                            {t("extract.menu")}
                          </DropdownMenuItem>
                        ) : null}
                        {!entry.isDirectory ? (
                          <DropdownMenuItem
                            onClick={() => {
                              window.open(
                                workspaceFileUrl(workspaceId, area, entry.path),
                                "_blank",
                                "noopener,noreferrer",
                              );
                            }}
                          >
                            <Download className="size-4" />
                            {t("files.download")}
                          </DropdownMenuItem>
                        ) : null}
                        <DropdownMenuItem variant="destructive" onClick={() => openDelete(entry)}>
                          <Trash2 className="size-4" />
                          {t("files.delete")}
                        </DropdownMenuItem>
                      </DropdownMenuContent>
                    </DropdownMenu>
                  </div>
                </li>
              );
            })}
          </ul>
        )}
      </div>

      <CreateNameDialog
        open={mkdirOpen}
        onOpenChange={setMkdirOpen}
        title={t("files.new_folder")}
        placeholder={t("files.folder_placeholder")}
        loading={creating}
        onSubmit={async (name) => {
          const folderName = name.trim();
          if (!folderName) return;
          setCreating(true);
          try {
            await workspaceApi.mkdir(workspaceId, area, joinWorkspacePath(path, folderName));
            toast.success(t("files.folder_created"));
            setMkdirOpen(false);
            await load();
          } catch (error) {
            reportSettingsError(error, t("files.mkdir_failed"));
          } finally {
            setCreating(false);
          }
        }}
      />

      {fileDialogs}

      {guard}
      <Dialog
        open={editor != null}
        onOpenChange={(open) => {
          if (!open) closeEditor();
        }}
      >
        <DialogContent style={viewport} className="flex h-[90dvh] max-h-[90dvh] min-w-0 flex-col gap-2 overflow-hidden p-3 sm:max-w-3xl">
          <DialogHeader className="shrink-0 pr-7">
            <details className="max-h-[15dvh] overflow-y-auto">
              <summary className="cursor-pointer truncate">
                <DialogTitle asChild><span className="text-sm">{editor?.path.split("/").pop()}</span></DialogTitle>
              </summary>
              <span className="break-all font-mono text-xs">{editor?.path}</span>
            </details>
          </DialogHeader>
          <div className="flex min-h-0 flex-1 flex-col overflow-y-auto">
            {editor != null ? (
              <LazyBoundary
                resetKey={`${workspaceId}:${editor.area}:${editor.path}`}
                fallback={<LazyLoadingFallback />}
              >
                <WorkspaceTextEditor
                  workspaceSession={session}
                  readingKey={JSON.stringify([workspaceId, editor?.area === "LINUX" ? linuxTopologyKey : topologyKey, editor?.area, editor?.path])}
                  readingScene={session.editable && !staleEditorTopology ? "edit" : "preview"}
                  key={`${workspaceId}:${editor?.area}:${editor?.path}`}
                  value={editorDraft}
                  onChange={setEditorDraft}
                  readOnly={!session.editable || !session.revision || staleEditorTopology}
                  fileName={editor?.path}
                  tuiqiaoKey={`${workspaceId}:${editor?.area}:${editor?.path}`}
                  onOpenFile={file => void openEditorFile(file)}
                  className="min-h-56 flex-1 has-[[data-testid=find-panel]]:min-h-80"
                  previewContext={
                    editor
                      ? {
                          workspaceId,
                          area: editor.area,
                          baseDir: parentWorkspacePath(editor.path),
                        }
                      : null
                  }
                />
              </LazyBoundary>
            ) : null}
          </div>
          <WorkspaceEditorDialogFooter
            session={session}
            recoveryKey={editor ? `${editor.area}:${editor.path}` : undefined}
            read={editor && !staleEditorTopology ? () => workspaceApi.readFile(workspaceId, editor.area, editor.path) : undefined}
            extraNotice={
              staleEditorTopology ? (
                <p role="status" className="min-w-0 text-xs leading-snug text-destructive">{t("files.topology_changed_readonly")}</p>
              ) : editor && !editor.editable ? (
                <p className="min-w-0 text-xs leading-snug text-muted-foreground">{t("files.linux_readonly")}</p>
              ) : null
            }
            onSaved={() => void load()}
          >
            <Button variant="outline" onClick={closeEditor}>{t("files.cancel")}</Button>
            {editor?.editable ? (
              <Button
                type="button"
                disabled={saving || staleEditorTopology || !session.canSave || !session.dirty}
                onClick={async () => {
                  if (!editor || staleEditorTopology) return;
                  setSaving(true);
                  try {
                    if (!await session.save()) return;
                    toast.success(t("files.saved"));
                    closeEditor();
                    await load();
                  } catch (error) {
                    reportSettingsError(error, t("files.save_failed"));
                  } finally {
                    setSaving(false);
                  }
                }}
              >
                {saving ? t("files.saving") : t("files.save_close")}
              </Button>
            ) : null}
          </WorkspaceEditorDialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog
        open={previewUrl != null}
        onOpenChange={(open) => {
          if (!open) setPreviewUrl(null);
        }}
      >
        <DialogContent className="sm:max-w-3xl">
          <DialogHeader>
            <DialogTitle>{t("files.preview")}</DialogTitle>
          </DialogHeader>
          {previewUrl ? (
            <img src={previewUrl} alt="" className="max-h-[70svh] w-full rounded-md object-contain" />
          ) : null}
        </DialogContent>
      </Dialog>
    </div>
  );
}
