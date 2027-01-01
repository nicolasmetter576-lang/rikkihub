import * as React from "react";

import { useQuery, useQueryClient, type UseQueryResult } from "@tanstack/react-query";
import {
  ArrowUpLeft,
  Archive,
  Check,
  ChevronDown,
  Copy,
  Download,
  File as FileIcon,
  FileUp,
  Folder,
  FolderPlus,
  HardDrive,
  Library,
  MoreHorizontal,
  Move,
  Paperclip,
  Pencil,
  RefreshCw,
  Trash2,
  X,
} from "lucide-react";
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
import {
  DropdownMenu,
  DropdownMenuCheckboxItem,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Input } from "~/components/ui/input";
import { Popover, PopoverContent, PopoverTrigger } from "~/components/ui/popover";
import { Spinner } from "~/components/ui/spinner";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import type { UploadedFileDto } from "~/types/dto";
import { useEditorDialogViewport, useWorkspaceEditorSession, WorkspaceEditorDialogFooter } from "@overlay/components/workspace/use-workspace-editor-session";
import { WorkspaceCreateFileDialog } from "@overlay/components/workspace/workspace-create-file-dialog";
import { WorkspaceExtractDialog } from "@overlay/components/workspace/workspace-extract-dialog";
import { LazyBoundary, LazyLoadingFallback } from "~/components/lazy-boundary";

const WorkspaceTextEditor = React.lazy(() =>
  import("@overlay/components/workspace/workspace-text-editor").then((m) => ({
    default: m.WorkspaceTextEditor,
  })),
);
import {
  deviceRoot,
  downloadFileManagerZip,
  fileManagerApi,
  fileManagerErrorKey,
  fileManagerFileUrl,
  isRestrictedDevicePath,
  LIBRARY_ROOT,
  pathCrumbs,
  visibleEntries,
  type FileManagerRoot,
  type FileManagerRoots,
  type FileManagerSort,
} from "@overlay/lib/file-manager";
import {
  detectWorkspaceFileKind,
  formatWorkspaceBytes,
  isWorkspaceArchiveName,
  joinWorkspacePath,
  parentWorkspacePath,
  saveBlobAs,
} from "@overlay/lib/workspace";
import type { WorkspaceFileEntry } from "@overlay/types/workspace";
import { formatEpochMillis } from "@overlay/lib/storage-utils";
import { useFileManagerBatch, type Directory, type FileSelection } from "./file-manager-batch";

type Side = Directory["side"];
const sides = ["left", "right"] as const;
const other = (side: Side): Side => (side === "left" ? "right" : "left");

interface PaneState {
  root: FileManagerRoot;
  path: string;
  selected: ReadonlyMap<string, symbol>;
}

export interface DeviceRootsState {
  data: FileManagerRoots | undefined;
  isError: boolean;
  isPaused: boolean;
  error: unknown;
}

export interface DevicePaneIssue {
  /** Blocking issue preventing directory listing (or current refresh error overriding stale empty/permission state). */
  issue?: string;
  /** Present when a retry/refresh of roots failed while a previous roots response was already cached. */
  refreshError?: string;
  /** Concrete failure reason (HTTP status / server error / localized error code) when available. */
  errorDetail?: string;
  /** Previous known status (e.g. no_storage or device_permission_required) retained alongside refreshError. */
  lastKnownIssue?: string;
}

function formatRootsErrorDetail(error: unknown, t: (key: string) => string): string | undefined {
  if (!error) return undefined;
  const key = fileManagerErrorKey(error);
  if (key) return t(key);
  const code = typeof error === "object" && error !== null && "code" in error && typeof error.code === "number"
    ? error.code
    : undefined;
  const rawMessage = extractErrorMessage(error, "").trim();
  if (code && (!rawMessage || /^Request failed with status code \d+/i.test(rawMessage))) {
    return `HTTP ${code}`;
  }
  if (code && !rawMessage.includes(String(code))) {
    return `${rawMessage} (HTTP ${code})`;
  }
  return rawMessage || (code ? `HTTP ${code}` : undefined);
}

export function resolveDevicePaneIssue({
  isDevice,
  root,
  path,
  roots,
  t,
}: {
  isDevice: boolean;
  root: FileManagerRoot;
  path: string;
  roots: DeviceRootsState;
  t: (key: string) => string;
}): DevicePaneIssue {
  if (!isDevice) return {};
  const volume = roots.data?.volumes.find((item) => deviceRoot(item.id) === root);
  const restricted = isRestrictedDevicePath(root, path);
  const errorDetail = roots.isError ? formatRootsErrorDetail(roots.error, t) : undefined;

  if (!roots.data) {
    if (roots.isError) return { issue: t("roots_failed"), errorDetail };
    if (roots.isPaused) return { issue: t("offline") };
    return {};
  }

  let knownIssue: string | undefined;
  if (roots.data.deviceAccess === "PERMISSION_REQUIRED") knownIssue = t("device_permission_required");
  else if (!volume && (root || !roots.data.volumes.length)) knownIssue = t("no_storage");
  else if (restricted) knownIssue = t("restricted");

  if (roots.isError) {
    const refreshError = t("roots_refresh_failed");
    return knownIssue
      ? { issue: refreshError, refreshError, errorDetail, lastKnownIssue: knownIssue }
      : { refreshError, errorDetail };
  }
  if (roots.isPaused && knownIssue) {
    const refreshError = t("offline");
    return { issue: refreshError, refreshError, lastKnownIssue: knownIssue };
  }
  return knownIssue ? { issue: knownIssue } : {};
}

function usePane(
  side: Side,
  pane: PaneState,
  roots: UseQueryResult<FileManagerRoots>,
  sort: FileManagerSort,
  showHidden: boolean,
) {
  const { t } = useTranslation("fileManager");
  const { root, path, selected } = pane;
  const isDevice = root !== LIBRARY_ROOT;
  const volume = roots.data?.volumes.find((item) => deviceRoot(item.id) === root);
  const rootLabel = isDevice ? volume?.label ?? t("device") : t("library");
  const { issue, refreshError, errorDetail, lastKnownIssue } = resolveDevicePaneIssue({
    isDevice, root, path, roots, t,
  });
  const available = Boolean(root) && !issue;
  const list = useQuery({
    queryKey: ["file-manager", "list", root, path],
    queryFn: () => fileManagerApi.list(root, path),
    enabled: available,
  });
  const shown = React.useMemo(() => available && list.data ? visibleEntries(list.data, sort, showHidden) : [],
    [available, list.data, sort, showHidden]);
  const entries = React.useMemo(() => shown.filter((entry) => selected.has(entry.path)), [shown, selected]);
  const excluded = React.useMemo(() => {
    if (selected.size === entries.length) return [];
    const visible = new Set(entries.map((entry) => entry.path));
    const names = new Map(list.data?.map((entry) => [entry.path, entry.name]));
    return [...selected.keys()].filter((key) => !visible.has(key)).map((key) => ({
      path: key, name: names.get(key) ?? key.split("/").pop(),
    }));
  }, [entries, selected, list.data]);
  const label = `${t(side)} · ${rootLabel}/${path}`;
  const directory: Directory = { side, root, path, label };
  const selection: FileSelection = { ...directory, entries, selected };
  return {
    directory, selection, excluded, issue, refreshError, errorDetail, lastKnownIssue, isDevice, rootLabel, shown, list,
    shortLabel: path ? `${rootLabel}/${path.split("/").pop()}` : rootLabel,
    allSelected: shown.length > 0 && shown.every((entry) => selected.has(entry.path)),
  };
}

export function FileManagerPanes({
  onPicked,
  onDone,
  className,
}: {
  onPicked?: (files: UploadedFileDto[]) => void;
  onDone?: () => void;
  className?: string;
}) {
  const { t } = useTranslation("fileManager");
  const queryClient = useQueryClient();
  const roots = useQuery({ queryKey: ["file-manager", "roots"], queryFn: fileManagerApi.roots, retry: false });
  const primary = roots.data?.volumes.find((volume) => volume.primary) ?? roots.data?.volumes[0];
  const [panes, setPanes] = React.useState<Record<Side, PaneState>>({
    left: { root: LIBRARY_ROOT, path: "", selected: new Map() },
    right: { root: "", path: "", selected: new Map() },
  });
  React.useEffect(() => {
    if (!primary) return;
    setPanes((current) => current.right.root ? current : {
      ...current, right: { ...current.right, root: deviceRoot(primary.id) },
    });
  }, [primary]);
  const [active, setActive] = React.useState<Side>("left");
  const [sort, setSort] = React.useState<FileManagerSort>("name");
  const [showHidden, setShowHidden] = React.useState(false);
  const views = {
    left: usePane("left", panes.left, roots, sort, showHidden),
    right: usePane("right", panes.right, roots, sort, showHidden),
  };
  const selections = { left: views.left.selection, right: views.right.selection };
  const opSide = selections[active].entries.length ? active : other(active);
  const source = selections[opSide];
  const target = views[other(opSide)];
  const single = source.entries.length === 1 ? source.entries[0] : null;
  const chosen = sides.map((side) => selections[side]).filter((selection) => selection.entries.length);
  const selectedCount = selections.left.entries.length + selections.right.entries.length;
  const folderCount = chosen.reduce((sum, selection) => sum + selection.entries.filter((entry) => entry.isDirectory).length, 0);
  const attachCount = selectedCount - folderCount;
  const excludedCount = views.left.excluded.length + views.right.excluded.length;
  const reload = () => void queryClient.invalidateQueries({ queryKey: ["file-manager"] });

  const select = (side: Side, paths: string[], checked: boolean) => {
    if (reading) cancelOpen();
    const token = Symbol();
    setPanes((current) => {
      const selected = new Map(current[side].selected);
      for (const path of paths) {
        if (!checked) selected.delete(path);
        else if (!selected.has(path)) selected.set(path, token);
      }
      return { ...current, [side]: { ...current[side], selected } };
    });
  };
  const toggleAll = (side: Side) => {
    const view = views[side];
    select(side, view.shown.map((entry) => entry.path), !view.allSelected);
  };
  const removeCompleted = (submitted: FileSelection, paths: string[]) => {
    if (!paths.length) return;
    const { side } = submitted;
    setPanes((current) => {
      const pane = current[side];
      if (pane.root !== submitted.root || pane.path !== submitted.path) return current;
      const selected = new Map(pane.selected);
      for (const path of paths) {
        // A re-selection of the same path while the request was in flight belongs to the next action.
        if (selected.get(path) === submitted.selected.get(path)) selected.delete(path);
      }
      return { ...current, [side]: { ...pane, selected } };
    });
  };
  const errorMessage = (error: unknown, fallback = t("failed")) => {
    const key = fileManagerErrorKey(error);
    return key ? t(key) : extractErrorMessage(error, fallback);
  };

  const [nameTarget, setNameTarget] = React.useState<{ action: "rename" | "zip"; source: FileSelection } | null>(null);
  const [extractTarget, setExtractTarget] = React.useState<{ source: FileSelection; entry: WorkspaceFileEntry } | null>(null);
  const [createTarget, setCreateTarget] = React.useState<Directory | null>(null);
  const [previewImage, setPreviewImage] = React.useState<string | null>(null);
  const uploadInput = React.useRef<HTMLInputElement>(null);
  const uploadTarget = React.useRef<Directory>(views.left.directory);
  const [editorTarget, setEditorTarget] = React.useState<{ root: FileManagerRoot; path: string; label: string } | null>(null);
  const [reading, setReading] = React.useState<{ side: Side; path: string } | null>(null);
  const batch = useFileManagerBatch({
    selections, onCompleted: removeCompleted, reload, onPicked,
    onDone: editorTarget || reading || previewImage || createTarget || nameTarget || extractTarget ? undefined : onDone,
  });
  const openSequence = React.useRef(0);
  const latest = React.useRef(panes);
  latest.current = panes;
  React.useEffect(() => () => { ++openSequence.current; }, []);
  const { session, requestLeave, guard } = useWorkspaceEditorSession((path, content, revision) =>
    fileManagerApi.writeText(editorTarget!.root, path, content, revision),
  );
  const cancelOpen = () => {
    ++openSequence.current;
    setReading(null);
  };
  const navigate = (side: Side, root: FileManagerRoot, path: string) => {
    cancelOpen();
    setActive(side);
    setPanes((current) => current[side].root === root && current[side].path === path ? current : {
      ...current, [side]: { root, path, selected: new Map() },
    });
  };
  const openEditor = async (directory: Directory, path: string) => {
    const { side, root } = directory;
    const seq = ++openSequence.current;
    const current = () => seq === openSequence.current &&
      latest.current[side].root === root && latest.current[side].path === directory.path;
    setReading({ side, path });
    try {
      const text = await fileManagerApi.readText(root, path);
      if (!current()) return;
      requestLeave(() => {
        if (current() && session.load({ path, content: text.content, revision: text.revision, editable: true })) {
          setEditorTarget({ root, path, label: `${directory.label}${directory.path ? "/" : ""}${path.split("/").pop()}` });
        }
      });
    } catch (error) {
      if (current()) toast.error(errorMessage(error, t("open_failed")));
    } finally {
      if (current()) setReading(null);
    }
  };
  const closeEditor = () => {
    cancelOpen();
    requestLeave(() => setEditorTarget(null));
  };
  const openEntry = (side: Side, entry: WorkspaceFileEntry) => {
    cancelOpen();
    const { root } = panes[side];
    if (entry.isDirectory) {
      navigate(side, root, entry.path);
    } else if (isWorkspaceArchiveName(entry.name)) {
      setExtractTarget({ source: selections[side], entry });
    } else {
      switch (detectWorkspaceFileKind(entry.name)) {
        case "text":
          void openEditor(views[side].directory, entry.path);
          break;
        case "image":
          setPreviewImage(fileManagerFileUrl(root, entry.path));
          break;
        default:
          window.open(fileManagerFileUrl(root, entry.path), "_blank", "noopener");
      }
    }
  };

  const upload = async (files: File[], directory: Directory) => {
    if (!files.length) return;
    if (!directory.root) {
      toast.error(views[directory.side].issue ?? t("no_storage"));
      return;
    }
    try {
      const result = await fileManagerApi.upload(directory.root, directory.path, files);
      toast.success(t("uploaded", { count: result.entries.length, directory: directory.label }));
    } catch (error) {
      toast.error(errorMessage(error));
    } finally {
      reload();
    }
  };
  const download = async () => {
    if (single && !single.isDirectory) {
      window.location.href = fileManagerFileUrl(source.root, single.path, true);
      return;
    }
    try {
      const { blob, fileName } = await downloadFileManagerZip(source.root, source.entries.map((entry) => entry.path), `${t("title")}.zip`);
      saveBlobAs(blob, fileName);
    } catch (error) {
      toast.error(errorMessage(error));
    }
  };

  const viewport = useEditorDialogViewport(editorTarget !== null);

  return (
    <div
      className={cn("@container flex min-h-0 min-w-0 flex-col", className)}
      onDragOver={(event) => event.preventDefault()}
      onDrop={(event) => {
        event.preventDefault();
        void upload(Array.from(event.dataTransfer.files), views[active].directory);
      }}
    >
      {guard}
      <div className="max-h-[45%] shrink-0 overflow-y-auto border-b px-2 py-1">
        <div className="flex flex-wrap items-center gap-x-1 gap-y-0.5">
          {source.entries.length ? (
            <>
              <Popover>
                <PopoverTrigger asChild>
                  <Button variant="ghost" size="sm" className="min-w-0 max-w-full justify-start px-1 text-xs @max-2xl:w-full">
                    <span className="shrink-0">{t("direction", { side: t(opSide), count: source.entries.length })}</span>
                    <span className="truncate">{target.shortLabel}</span>
                    <ChevronDown />
                  </Button>
                </PopoverTrigger>
                <PopoverContent align="start" className="max-h-[65dvh] w-[min(26rem,90vw)] overflow-y-auto p-3 text-sm [overflow-wrap:anywhere]">
                  <p>{t("from", { directory: source.label })}</p>
                  <p>{t("to", { directory: target.directory.label })}</p>
                  {target.issue ? <p className="text-destructive">{target.issue}</p> : null}
                  {chosen.map((selection) => (
                    <section key={selection.side} className="mt-2">
                      <p className="font-medium">{selection.label} · {t("selected", { count: selection.entries.length })}</p>
                      <ul>{selection.entries.map((entry) => <li key={entry.path}>{entry.name}{entry.isDirectory ? "/" : ""}</li>)}</ul>
                    </section>
                  ))}
                </PopoverContent>
              </Popover>
              {(["copy", "move"] as const).map((action) => {
                const label = t(`${action}_to`, { count: source.entries.length, directory: target.directory.label });
                return (
                  <Button key={action} size="sm" variant="ghost" className="px-1.5" title={label} aria-label={label}
                    disabled={!target.directory.root || batch.pending.has(action)}
                    onClick={() => void batch.run({ action, source, target: target.directory })}>
                    {batch.pending.has(action) ? <Spinner /> : action === "copy" ? <Copy /> : <Move />}{t(action)}
                  </Button>
                );
              })}
              <Button size="sm" variant="ghost" className="px-1.5" disabled={batch.pending.has("delete")}
                onClick={() => { cancelOpen(); batch.setDeleting({ source }); }}>
                {batch.pending.has("delete") ? <Spinner /> : <Trash2 />}{t("delete")}
              </Button>
              <Button size="sm" variant="ghost" className="px-1.5" onClick={download}><Download />{t("download")}</Button>
              <DropdownMenu>
                <DropdownMenuTrigger asChild>
                  <Button size="sm" variant="ghost" className="px-1.5"><MoreHorizontal />{t("more")}</Button>
                </DropdownMenuTrigger>
                <DropdownMenuContent>
                  <DropdownMenuItem onSelect={() => toggleAll(opSide)}>
                    {t(views[opSide].allSelected ? "deselect_all" : "select_all")}
                  </DropdownMenuItem>
                  {single ? <DropdownMenuItem onSelect={() => {
                    cancelOpen();
                    setNameTarget({ action: "rename", source });
                  }}><Pencil />{t("rename")}</DropdownMenuItem> : null}
                  <DropdownMenuItem onSelect={() => {
                    cancelOpen();
                    setNameTarget({ action: "zip", source });
                  }}><Archive />{t("zip")}</DropdownMenuItem>
                  {single && !single.isDirectory && isWorkspaceArchiveName(single.name) ? (
                    <DropdownMenuItem onSelect={() => {
                      cancelOpen();
                      setExtractTarget({ source, entry: single });
                    }}><Archive />{t("extract")}</DropdownMenuItem>
                  ) : null}
                </DropdownMenuContent>
              </DropdownMenu>
            </>
          ) : (
            <>
              <Button size="sm" variant="ghost" disabled={!views[active].directory.root}
                title={views[active].directory.label}
                onClick={() => { cancelOpen(); setCreateTarget(views[active].directory); }}>
                <FolderPlus />{t("new")}
              </Button>
              <Button size="sm" variant="ghost" disabled={!views[active].directory.root}
                title={views[active].directory.label}
                onClick={() => {
                  cancelOpen();
                  uploadTarget.current = views[active].directory;
                  uploadInput.current?.click();
                }}>
                <FileUp />{t("upload")}
              </Button>
              <span className="hidden max-w-xs truncate text-xs text-muted-foreground @2xl:inline" title={views[active].directory.label}>
                {views[active].directory.label}
              </span>
            </>
          )}
          <div className="ml-auto flex items-center gap-1">
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button size="sm" variant="ghost" className="px-2">{t("view")}</Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end">
                <DropdownMenuRadioGroup value={sort} onValueChange={(value) => setSort(value as FileManagerSort)}>
                  <DropdownMenuRadioItem value="name">{t("sort_name")}</DropdownMenuRadioItem>
                  <DropdownMenuRadioItem value="time">{t("sort_time")}</DropdownMenuRadioItem>
                  <DropdownMenuRadioItem value="size">{t("sort_size")}</DropdownMenuRadioItem>
                </DropdownMenuRadioGroup>
                <DropdownMenuSeparator />
                <DropdownMenuCheckboxItem checked={showHidden} onCheckedChange={(value) => setShowHidden(Boolean(value))}>
                  {t("show_hidden")}
                </DropdownMenuCheckboxItem>
              </DropdownMenuContent>
            </DropdownMenu>
            <Button size="icon-sm" variant="ghost" onClick={reload} aria-label={t("refresh")}><RefreshCw /></Button>
          </div>
          {onPicked ? (
            <Button size="sm" disabled={batch.pending.has("attach") || !attachCount}
              onClick={() => void batch.run({ action: "attach", sources: chosen })}>
              {batch.pending.has("attach") ? <Spinner /> : <Paperclip />}{t("add_to_draft", { count: attachCount })}
            </Button>
          ) : null}
          {onPicked && folderCount > 0 ? <span className="text-xs text-muted-foreground">{t("compress_first", { count: folderCount })}</span> : null}
          <input
            ref={uploadInput}
            type="file"
            multiple
            hidden
            onChange={(event) => {
              void upload(Array.from(event.target.files ?? []), uploadTarget.current);
              event.target.value = "";
            }}
          />
        </div>
        {excludedCount > 0 ? (
          <div className="flex flex-wrap items-center gap-1">
            <Popover>
              <PopoverTrigger asChild>
                <Button size="sm" variant="ghost" className="px-1 text-xs font-medium">
                  {t("excluded", { count: excludedCount })}<ChevronDown />
                </Button>
              </PopoverTrigger>
              <PopoverContent align="start" className="max-h-[65dvh] w-[min(26rem,90vw)] overflow-y-auto p-3 text-sm [overflow-wrap:anywhere]">
                {sides.map((side) => views[side].excluded.length ? (
                  <section key={side}>
                    <p className="font-medium">{views[side].directory.label}</p>
                    <ul>{views[side].excluded.map(({ name, path }) => (
                      <li key={path} className="flex items-center gap-1">
                        <span className="min-w-0 flex-1">{name}</span>
                        <Button size="icon-sm" variant="ghost" aria-label={t("deselect", { name })}
                          onClick={() => select(side, [path], false)}><X /></Button>
                      </li>
                    ))}</ul>
                  </section>
                ) : null)}
                {!showHidden ? <Button variant="outline" size="sm" onClick={() => setShowHidden(true)}>{t("show_hidden")}</Button> : null}
              </PopoverContent>
            </Popover>
            <Button size="sm" variant="ghost" className="px-1 text-xs" onClick={() => {
              for (const side of sides) select(side, views[side].excluded.map((entry) => entry.path), false);
            }}>{t("clear_excluded")}</Button>
          </div>
        ) : null}
        {batch.feedback.length ? <div className="flex flex-wrap gap-1">{batch.feedback}</div> : null}
      </div>

      <div className="grid shrink-0 grid-cols-2 gap-1 border-b p-1 @2xl:hidden">
        {sides.map((side) => (
          <Button key={side} size="sm" variant={side === active ? "secondary" : "ghost"}
            aria-pressed={side === active} className="min-w-0 px-2" title={views[side].directory.label}
            aria-label={`${views[side].directory.label} · ${t("selected", { count: selections[side].entries.length })}`}
            onClick={() => { if (active !== side) cancelOpen(); setActive(side); }}>
            {views[side].isDevice ? <HardDrive /> : <Library />}
            <span className="truncate">{views[side].shortLabel}</span>
            {selections[side].entries.length ? <span className="text-xs">{selections[side].entries.length}</span> : null}
          </Button>
        ))}
      </div>
      <div className="grid min-h-0 flex-1 grid-cols-1 @2xl:grid-cols-2 @2xl:divide-x">
        {sides.map((side) => (
          <FilePane
            key={side}
            view={views[side]}
            roots={roots}
            active={active === side}
            reading={reading?.side === side ? reading.path : null}
            onActivate={() => setActive(side)}
            onNavigate={(root, path) => navigate(side, root, path)}
            onToggle={(path) => select(side, [path], !panes[side].selected.has(path))}
            onToggleAll={() => toggleAll(side)}
            onOpen={(entry) => openEntry(side, entry)}
            onDropFiles={(files) => {
              setActive(side);
              void upload(files, views[side].directory);
            }}
          />
        ))}
      </div>

      {batch.deleteDialog}
      {nameTarget ? (
        <NameDialog
          action={nameTarget.action}
          source={nameTarget.source}
          onClose={() => setNameTarget(null)}
          onSubmit={async (name) => {
            const { source: submitted, action } = nameTarget;
            const paths = submitted.entries.map((entry) => entry.path);
            try {
              const entry = action === "rename"
                ? await fileManagerApi.rename(submitted.root, paths[0], name)
                : await fileManagerApi.zip(submitted.root, submitted.path, paths, name);
              removeCompleted(submitted, paths);
              if (action === "zip") toast.success(t("zip_done", { name: entry.name }));
              setNameTarget((current) => current === nameTarget ? null : current);
              reload();
            } catch (error) {
              return errorMessage(error);
            }
          }}
        />
      ) : null}

      <WorkspaceExtractDialog
        entry={extractTarget?.entry ?? null}
        extract={(path, password, nameEncoding) => fileManagerApi.extract(extractTarget!.source.root, path, password, nameEncoding)}
        onOpenChange={(open) => { if (!open) setExtractTarget(null); }}
        onExtracted={() => {
          if (extractTarget) removeCompleted(extractTarget.source, [extractTarget.entry.path]);
          reload();
        }}
      />

      <WorkspaceCreateFileDialog
        open={createTarget !== null}
        onOpenChange={(open) => { if (!open) { cancelOpen(); setCreateTarget(null); } }}
        parentPath={createTarget?.path ?? ""}
        loading={false}
        onSubmit={async (name, extension) => {
          if (!createTarget) return;
          const seq = ++openSequence.current;
          const path = joinWorkspacePath(createTarget.path, extension ? `${name}.${extension}` : name);
          try {
            if (extension) await fileManagerApi.createFile(createTarget.root, path);
            else await fileManagerApi.mkdir(createTarget.root, path);
            reload();
            if (seq !== openSequence.current) return;
            setCreateTarget(null);
            if (extension) void openEditor(createTarget, path);
          } catch (error) {
            toast.error(errorMessage(error));
          }
        }}
      />

      <Dialog open={editorTarget !== null} onOpenChange={(open) => { if (!open) closeEditor(); }}>
        <DialogContent style={viewport} className="flex h-[92dvh] max-h-[92dvh] min-w-0 max-w-[calc(100%-0.75rem)] flex-col gap-2 overflow-hidden p-3 sm:max-w-4xl">
          <DialogHeader className="min-w-0 shrink-0 pr-7 text-left">
            <details className="max-h-[15dvh] overflow-y-auto">
              <summary className="cursor-pointer truncate" title={editorTarget?.label}>
                <DialogTitle asChild><span className="text-base leading-6">{editorTarget?.path.split("/").pop()}</span></DialogTitle>
              </summary>
              <DialogDescription className="select-text [overflow-wrap:anywhere]">{editorTarget?.label}</DialogDescription>
            </details>
          </DialogHeader>
          <div className="flex min-h-0 flex-1 flex-col overflow-y-auto">
            {editorTarget !== null ? (
              <LazyBoundary
                resetKey={`${editorTarget.root}:${editorTarget.path}`}
                fallback={<LazyLoadingFallback />}
              >
                <WorkspaceTextEditor
                  workspaceSession={session}
                  readingScene={session.editable ? "edit" : "preview"}
                  key={`${editorTarget?.root}:${editorTarget?.path}`}
                  value={session.source}
                  onChange={(value) => session.change(value)}
                  readOnly={!session.editable || !session.revision}
                  readOnlyNotice={null}
                  fileName={editorTarget?.path}
                  tuiqiaoKey={`file-manager:${editorTarget?.root}:${editorTarget?.path}`}
                  documentLimit="device"
                  className="min-h-56 flex-1 has-[[data-testid=find-panel]]:min-h-80"
                />
              </LazyBoundary>
            ) : null}
          </div>
          <WorkspaceEditorDialogFooter
            session={session}
            recoveryKey={editorTarget ? `${editorTarget.root}:${editorTarget.path}` : undefined}
            read={editorTarget ? async () => {
              const { root, path } = editorTarget;
              const text = await fileManagerApi.readText(root, path);
              return { path, content: text.content, revision: text.revision, editable: true };
            } : undefined}
            onSaved={reload}
          >
            <Button size="sm" variant="outline" onClick={closeEditor}>{t("cancel")}</Button>
            <Button
              size="sm"
              disabled={!session.canSave || !session.dirty || session.status === "saving"}
              onClick={async () => {
                if (await session.save()) {
                  cancelOpen();
                  toast.success(t("saved"));
                  setEditorTarget(null);
                  reload();
                }
              }}
            >{t("save_close")}</Button>
          </WorkspaceEditorDialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog open={previewImage !== null} onOpenChange={(open) => { if (!open) setPreviewImage(null); }}>
        <DialogContent className="sm:max-w-4xl">
          <DialogHeader><DialogTitle className="sr-only">{t("preview")}</DialogTitle></DialogHeader>
          {previewImage ? <img src={previewImage} alt="" className="max-h-[75dvh] w-full object-contain" /> : null}
        </DialogContent>
      </Dialog>
    </div>
  );
}

function FilePane({
  view,
  roots,
  active,
  reading,
  onActivate,
  onNavigate,
  onToggle,
  onToggleAll,
  onOpen,
  onDropFiles,
}: {
  view: ReturnType<typeof usePane>;
  roots: UseQueryResult<FileManagerRoots>;
  active: boolean;
  reading: string | null;
  onActivate: () => void;
  onNavigate: (root: FileManagerRoot, path: string) => void;
  onToggle: (path: string) => void;
  onToggleAll: () => void;
  onOpen: (entry: WorkspaceFileEntry) => void;
  onDropFiles: (files: File[]) => void;
}) {
  const { t, i18n } = useTranslation("fileManager");
  const { isDevice, list, shown, selection, rootLabel, issue, directory } = view;
  const { root, path } = directory;
  const selecting = selection.entries.length > 0;
  const listKey = fileManagerErrorKey(list.error);

  return (
    <section
      aria-label={directory.label}
      className={cn("min-h-0 min-w-0 flex-col @2xl:flex", active ? "flex" : "hidden")}
      onPointerDown={onActivate}
      onFocusCapture={onActivate}
      onDragOver={(event) => event.preventDefault()}
      onDrop={(event) => {
        event.preventDefault();
        event.stopPropagation();
        onDropFiles(Array.from(event.dataTransfer.files));
      }}
    >
      <header className={cn("border-b px-2 py-1", active ? "bg-secondary" : "bg-muted/40")}>
        <div className="flex items-center gap-1">
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button size="sm" variant="ghost" className="min-w-0 shrink justify-start px-1.5 font-semibold">
                {isDevice ? <HardDrive /> : <Library />}
                <span className="truncate">{rootLabel}</span>
                <ChevronDown />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent>
              <DropdownMenuItem onSelect={() => onNavigate(LIBRARY_ROOT, "")}>
                <Library />{t("library")}
              </DropdownMenuItem>
              {roots.data?.volumes.map((volume) => (
                <DropdownMenuItem key={volume.id} onSelect={() => onNavigate(deviceRoot(volume.id), "")}>
                  <HardDrive />{volume.label}
                </DropdownMenuItem>
              ))}
            </DropdownMenuContent>
          </DropdownMenu>
          {selecting ? <span className="shrink-0 text-xs text-muted-foreground">{t("selected", { count: selection.entries.length })}</span> : null}
          <div className="ml-auto flex shrink-0 items-center">
            {shown.length ? (
              <Button size="sm" variant="ghost" className="px-1 text-xs" onClick={onToggleAll}>
                {t(view.allSelected ? "deselect_all" : "select_all")}
              </Button>
            ) : null}
            <Button size="icon-sm" variant="ghost" disabled={!path} onClick={() => onNavigate(root, parentWorkspacePath(path))} aria-label={t("up")}>
              <ArrowUpLeft />
            </Button>
          </div>
        </div>
        <nav className="flex items-center gap-0.5 overflow-x-auto whitespace-nowrap text-xs text-muted-foreground">
          <button type="button" className="rounded px-1 py-0.5 hover:bg-accent" onClick={() => onNavigate(root, "")}>/</button>
          {pathCrumbs(path).map((crumb, index, all) => (
            <React.Fragment key={crumb.path}>
              <button type="button" className="rounded px-1 py-0.5 hover:bg-accent" onClick={() => onNavigate(root, crumb.path)}>{crumb.label}</button>
              {index < all.length - 1 ? <span>/</span> : null}
            </React.Fragment>
          ))}
        </nav>
      </header>
      <div key={JSON.stringify([root, path])} className="min-h-0 flex-1 overflow-y-auto p-1.5">
        {issue ? (
          <div className="space-y-2 p-3 text-sm">
            {view.refreshError ? (
              <div role="alert" className="space-y-1 text-destructive [overflow-wrap:anywhere]">
                <p className="font-medium">{view.refreshError}</p>
                {view.errorDetail && view.errorDetail !== view.refreshError ? (
                  <p className="text-xs text-destructive/90">{view.errorDetail}</p>
                ) : null}
              </div>
            ) : (
              <div className="space-y-1 [overflow-wrap:anywhere]">
                <p
                  role={roots.isError && !roots.data ? "alert" : "status"}
                  className={roots.isError && !roots.data ? "font-medium text-destructive" : undefined}
                >
                  {issue}
                </p>
                {view.errorDetail && view.errorDetail !== issue ? (
                  <p className="text-xs text-muted-foreground">{view.errorDetail}</p>
                ) : null}
              </div>
            )}
            {view.lastKnownIssue ? (
              <p role="status" className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                {t("last_known_status", { status: view.lastKnownIssue })}
              </p>
            ) : null}
            <div className="flex flex-wrap gap-1">
              {isRestrictedDevicePath(root, path) ? (
                <Button size="sm" variant="outline" onClick={() => onNavigate(root, parentWorkspacePath(path))}>{t("up")}</Button>
              ) : null}
              {!isRestrictedDevicePath(root, path) || view.refreshError ? (
                <Button size="sm" variant="outline" disabled={roots.isFetching} onClick={() => void roots.refetch()}>
                  {roots.isFetching ? <Spinner /> : null}
                  {t("retry")}
                </Button>
              ) : null}
              <Button size="sm" variant="ghost" onClick={() => onNavigate(LIBRARY_ROOT, "")}>{t("switch_library")}</Button>
            </div>
          </div>
        ) : list.isPaused && !list.data ? (
          <div role="status" className="space-y-2 p-3 text-sm">
            <p>{t("offline")}</p>
            <Button size="sm" variant="outline" onClick={() => void list.refetch()}>{t("retry")}</Button>
          </div>
        ) : list.isPending ? (
          <div className="flex justify-center p-6"><Spinner /></div>
        ) : (
          <>
            {list.isError || (isDevice && roots.isError) ? (
              <div role="status" className="flex flex-wrap items-center gap-2 p-2 text-sm text-destructive [overflow-wrap:anywhere]">
                <span>
                  {list.isError
                    ? (listKey ? t(listKey) : list.error.message)
                    : (view.errorDetail ? `${t("roots_refresh_failed")} (${view.errorDetail})` : t("roots_failed"))}
                </span>
                <Button size="sm" variant="outline" onClick={() => list.isError ? void list.refetch() : void roots.refetch()}>{t("retry")}</Button>
              </div>
            ) : null}
            {!shown.length && !list.isError ? <p className="p-3 text-sm text-muted-foreground">{t("empty")}</p> : null}
            <ul className="space-y-0.5">
              {shown.map((entry) => {
                const selected = selection.selected.has(entry.path);
                const image = !entry.isDirectory && detectWorkspaceFileKind(entry.name) === "image";
                const chars = Array.from(entry.name);
                return (
                  <li key={entry.path}
                    className={cn("flex items-center rounded-lg hover:bg-accent", selected && "bg-primary/10 hover:bg-primary/15")}
                    onContextMenu={(event) => { event.preventDefault(); onToggle(entry.path); }}>
                    <button
                      type="button"
                      role="checkbox"
                      aria-checked={selected}
                      aria-label={t("select", { name: entry.name })}
                      className="relative flex size-11 shrink-0 items-center justify-center rounded-md focus-visible:ring-2 focus-visible:ring-ring"
                      onClick={() => onToggle(entry.path)}
                    >
                      <span className="flex size-8 items-center justify-center overflow-hidden rounded-md bg-muted">
                        {reading === entry.path ? <Spinner /> : image ? (
                          <img src={fileManagerFileUrl(root, entry.path)} alt="" className="size-full object-cover" loading="lazy" />
                        ) : entry.isDirectory ? (
                          <Folder className="size-4 text-primary" />
                        ) : (
                          <FileIcon className="size-4 text-muted-foreground" />
                        )}
                      </span>
                      <span className={cn("absolute right-0.5 bottom-1 grid size-4 place-items-center rounded border bg-background",
                        selected ? "border-primary bg-primary text-primary-foreground" : "border-muted-foreground/60")}>
                        {selected ? <Check className="size-3" /> : null}
                      </span>
                    </button>
                    <button
                      type="button"
                      className="min-w-0 flex-1 rounded-md px-1.5 py-1.5 text-left focus-visible:ring-2 focus-visible:ring-ring"
                      title={entry.name}
                      aria-label={entry.name}
                      onClick={(event) => {
                        if (selecting || event.ctrlKey || event.metaKey) onToggle(entry.path);
                        else onOpen(entry);
                      }}
                    >
                      <span className="flex min-w-0 text-sm">
                        {chars.length > 16 ? (
                          <>
                            <span className="min-w-0 truncate">{chars.slice(0, -10).join("")}</span>
                            <span className="shrink-0">{chars.slice(-10).join("")}</span>
                          </>
                        ) : <span className="break-all">{entry.name}</span>}
                      </span>
                      <span className="flex flex-wrap gap-x-1 text-xs text-muted-foreground">
                        {!entry.isDirectory && <span>{formatWorkspaceBytes(entry.sizeBytes)} ·</span>}
                        <span className="tabular-nums">{formatEpochMillis(entry.updatedAt, i18n.language)}</span>
                      </span>
                    </button>
                  </li>
                );
              })}
            </ul>
          </>
        )}
      </div>
    </section>
  );
}

function NameDialog({
  action,
  source,
  onClose,
  onSubmit,
}: {
  action: "rename" | "zip";
  source: FileSelection;
  onClose: () => void;
  onSubmit: (name: string) => Promise<string | undefined>;
}) {
  const { t } = useTranslation("fileManager");
  const single = source.entries.length === 1 ? source.entries[0] : null;
  const initial = action === "rename" ? single!.name
    : single?.name.replace(/\.[^.]+$/, "") || single?.name || source.path.split("/").pop() || "archive";
  const [name, setName] = React.useState(initial);
  const [pending, setPending] = React.useState(false);
  const [error, setError] = React.useState<string>();
  const valid = name.trim() === name && name.length > 0 && !/[/\\]/.test(name) && name !== "." && name !== "..";
  const ready = valid && !pending && (action === "zip" || name !== initial);
  const title = t(action === "rename" ? "rename" : "zip_name");
  return (
    <Dialog open onOpenChange={(open) => { if (!open) onClose(); }}>
      <DialogContent className="max-h-[92dvh] gap-3 overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{title}</DialogTitle>
          <DialogDescription className="max-h-[20dvh] overflow-auto [overflow-wrap:anywhere]">
            {source.label} · {t("selected", { count: source.entries.length })}
          </DialogDescription>
        </DialogHeader>
        <form onSubmit={async (event) => {
          event.preventDefault();
          event.stopPropagation();
          if (!ready) return;
          setPending(true);
          setError(await onSubmit(name));
          setPending(false);
        }}>
          <Input autoFocus aria-label={title} value={name} readOnly={pending} onChange={(event) => {
            setName(event.target.value);
            setError(undefined);
          }} />
          {!valid || error ? <p role="alert" className="mt-2 text-sm text-destructive [overflow-wrap:anywhere]">{error ?? t("invalid_name")}</p> : null}
          <DialogFooter className="mt-3 flex-row justify-end">
            <Button type="button" variant="outline" onClick={onClose}>{t("cancel")}</Button>
            <Button type="submit" disabled={!ready}>{pending ? <Spinner /> : null}{t("confirm")}</Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
