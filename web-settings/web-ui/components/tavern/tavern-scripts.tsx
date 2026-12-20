import * as React from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import api from "~/services/api";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { extractErrorMessage } from "~/lib/error";
import { createId } from "../../lib/id";
import { SwitchField } from "./tavern-ui";

export type ScriptChangesSummary = {
  added: number;
  removed: number;
  edited: number;
  history: { floor: number; before: number; after?: number | null }[];
};

export function ScriptChanges({ changes }: { changes: ScriptChangesSummary }) {
  const { t } = useTranslation("tavern");
  return (
    <details className="max-h-44 overflow-auto text-sm">
      <summary className="cursor-pointer">
        {t("scripts.changes")} · {t("scripts.delta", { ...changes })}
      </summary>
      {changes.history.map((edit) => (
        <div key={edit.floor}>
          {t(edit.after == null ? "scripts.omittedRow" : "scripts.changedRow", { ...edit })}
        </div>
      ))}
    </details>
  );
}

type Entry = {
  id?: string;
  type?: string;
  name?: string;
  enabled?: boolean;
  content?: string;
  button?: { enabled?: boolean; buttons?: { name: string; visible?: boolean }[] };
  scripts?: Entry[];
};
type ListState = {
  source: string;
  rows: Entry[];
  added?: string[];
  failed?: number[];
  enabled: boolean;
  identities: Record<string, string>;
  origins: Record<string, string>;
};
type QuickState = { preset: Entry[]; global: Entry[]; enabled: boolean };
type Row = { entry: Entry; path: string; enabled: boolean };
type Quick = {
  button_id: string;
  button_name: string;
  script_name: string;
  source: string;
  script_key?: string;
  duplicate?: boolean;
  content?: string;
  version?: string;
  identity?: string;
};

function list(tree: Entry[], parent = "", enabled = true): Row[] {
  return tree.flatMap((entry, i) => {
    if (!entry || typeof entry !== "object") return [];
    const path = parent ? parent + "." + i : String(i);
    const active = enabled && entry.enabled === true;
    const row = { entry, path, enabled: active };
    return entry.type === "folder" && Array.isArray(entry.scripts)
      ? [row, ...list(entry.scripts, path, active)]
      : [row];
  });
}
function runnable({ enabled, entry }: Row) {
  return enabled && entry.type === "script" && typeof entry.content === "string";
}
export function scriptCounts(tree: unknown, enabled: boolean) {
  const rows = list(Array.isArray(tree) ? tree : []).filter(({ entry }) => entry.type !== "folder");
  return {
    count: rows.length,
    active: enabled ? rows.filter(runnable).length : 0,
    enabled,
  };
}
function quickButtons(data: QuickState): Quick[] {
  const result: Quick[] = [];
  for (const source of ["global", "preset"] as const) {
    if (source === "preset" && !data.enabled) continue;
    const keys = new Set<string>();
    const rows = list(data[source]);
    const counts = new Map<string | undefined, number>();
    for (const { entry } of rows) {
      if (entry.type === "script") counts.set(entry.id, (counts.get(entry.id) ?? 0) + 1);
    }
    for (const { entry } of rows.filter(runnable)) {
      let key = source + "/" + (entry.id || source + "-" + keys.size);
      while (keys.has(key)) key += "/";
      keys.add(key);
      if (entry.button?.enabled === false) continue;
      for (const button of entry.button?.buttons ?? [])
        if (button?.name && button.visible !== false)
          result.push({
            button_name: button.name,
            script_name: entry.name ?? "",
            source,
            button_id: key + "/" + button.name,
            script_key: key,
            duplicate: (counts.get(entry.id) ?? 0) > 1,
            content: entry.content,
          });
    }
  }
  return result;
}
function patch(tree: Entry[], rows: Row[], change: Partial<Entry>) {
  const updated = structuredClone(tree);
  for (const row of rows) {
    const path = row.path.split(".").map(Number);
    let items = updated;
    for (const i of path.slice(0, -1)) items = items[i].scripts!;
    const index = path.at(-1)!;
    items[index] = { ...items[index], ...change };
  }
  return updated;
}
type Draft = { key: string; row?: Row; before: Entry[]; code: string; operation: string };
const editorDrafts = new Map<string, Draft>();
type ImportFile = { file: File; operation: string; folders?: { id: string; name: string }[] };

export function ScriptManager({
  assistantId,
  onClose,
  onChange,
  onShow,
  onPreventFollowups,
}: {
  assistantId?: string;
  onClose: () => void;
  onChange?: (state: ListState) => void;
  onShow?: () => void;
  onPreventFollowups?: () => void;
}) {
  const { t } = useTranslation("tavern");
  const url = assistantId ? "assistants/" + assistantId + "/scripts" : "tavern/scripts";
  const initialSource = assistantId ? "preset" : "global";
  const [state, setState] = React.useState<ListState>();
  const [requested, setRequested] = React.useState(initialSource);
  const source = state?.source ?? initialSource;
  const [query, setQuery] = React.useState("");
  const [onlyEnabled, setOnlyEnabled] = React.useState(false);
  const [selection, setSelection] = React.useState<string[]>([]);
  const [picking, setPicking] = React.useState(false);
  const [selectedOnly, setSelectedOnly] = React.useState(false);
  const [error, setError] = React.useState("");
  const [draft, setDraft] = React.useState<Draft>();
  const [failedFiles, setFailedFiles] = React.useState<ImportFile[]>([]);
  const file = React.useRef<HTMLInputElement>(null);
  const folder = React.useRef<HTMLInputElement>(null);
  const [undo, setUndo] = React.useState<
    { before: Entry[]; after: Entry[] } | { added: string[] }
  >();
  const [loading, setLoading] = React.useState(false);
  const [attempt, setAttempt] = React.useState(0);
  const pendingWrites = React.useRef(Promise.resolve());
  const revision = React.useRef(new Map<string, number>());
  const shown = React.useRef(source);
  shown.current = source;
  const [uploading, setUploading] = React.useState(false);
  const [retryChange, setRetryChange] = React.useState<() => void>();
  const savingDraft = React.useRef<string | undefined>(undefined);
  React.useEffect(() => {
    let live = true;
    setLoading(true);
    const seq = revision.current.get(requested);
    api
      .get<ListState>(url, { searchParams: { source: requested } })
      .then((v) => {
        if (live && seq === revision.current.get(requested)) {
          if (shown.current !== requested) {
            setPicking(false);
            setSelectedOnly(false);
            setSelection([]);
            setUndo(undefined);
            setFailedFiles([]);
            setRetryChange(undefined);
          }
          setState(v);
          setError("");
        }
      })
      .catch((e) => {
        if (live) setError(extractErrorMessage(e, t("scripts.failed")));
      })
      .finally(() => {
        if (live) setLoading(false);
      });
    return () => {
      live = false;
    };
  }, [url, requested, t, attempt]);
  const rows = list(state?.rows ?? []);
  const selected = rows.filter((r) => selection.includes(state!.identities[r.path]));
  function commit(data: ListState) {
    setState((old) => (old?.source === data.source ? data : old));
    onChange?.(data);
  }
  async function save(
    previous: Entry[],
    next: Entry[],
    operation = createId(),
    remember = true,
    undoAdditions?: string[],
  ) {
    const seq = (revision.current.get(source) ?? 0) + 1;
    revision.current.set(source, seq);
    if (!undoAdditions && previous.length === next.length)
      setState((old) => (old?.source === source ? { ...old, rows: next } : old));
    const work = pendingWrites.current.then(async () => {
      try {
        const latest = await api.put<ListState>(
          url,
          undoAdditions
            ? { source, operation, undoAdditions }
            : { source, previous, next, operation },
          { timeout: false },
        );
        if (revision.current.get(source) === seq) {
          commit(latest);
          if (shown.current === source) {
            setUndo(remember ? { before: previous, after: next } : undefined);
          }
        }
        return true;
      } catch (e) {
        if (shown.current === source) {
          setError(extractErrorMessage(e, t("scripts.failed")));
          setRetryChange(() => () => {
            setError("");
            setRetryChange(undefined);
            void save(previous, next, operation, remember, undoAdditions);
          });
          if (revision.current.get(source) === seq) {
            const latest = await api
              .get<ListState>(url, { searchParams: { source } })
              .catch(() => null);
            if (latest && revision.current.get(source) === seq) commit(latest);
          }
        } else toast.error(extractErrorMessage(e, t("scripts.failed")));
        return false;
      }
    });
    pendingWrites.current = work.then(() => {});
    return work;
  }
  async function upload(files: ImportFile[]) {
    if (!files.length) return;
    setUploading(true);
    await pendingWrites.current;
    const operation = files[0].operation;
    const batch = files.length > 1 || files.some((item) => item.folders?.length);
    try {
      let last: ListState;
      if (batch) {
        const body = new FormData();
        for (const { file, folders } of files) {
          body.append("entry", JSON.stringify({ name: file.name, folders }));
          body.append("file", file);
        }
        last = await api.postMultipart<ListState>(url + "/batch", body, {
          searchParams: { source, operation, count: files.length },
          timeout: false,
          retry: 0,
        });
      } else {
        const file = files[0].file;
        last = await api.postBinary<ListState>(url + "/import", file, {
          searchParams: { source, operation, name: file.name },
          timeout: false,
        });
      }
      commit(last);
      if (last.added?.length && shown.current === source) setUndo({ added: last.added });
      const failed = (last.failed ?? []).map((index) => ({
        ...files[index],
        operation: createId(),
      }));
      setError(
        failed
          .map(({ file }) => (file.webkitRelativePath || file.name) + " · " + t("scripts.failed"))
          .join("\n"),
      );
      setFailedFiles(failed);
      if (batch && last.added?.length) {
        void api
          .post(url + "/batch/received", { source, operation }, { retry: 0, keepalive: true })
          .catch(() => {});
      }
    } catch (e) {
      setFailedFiles(files);
      setError(extractErrorMessage(e, t("scripts.failed")));
    } finally {
      setUploading(false);
    }
  }
  async function exportRows() {
    try {
      if (picking && !selection.length) return;
      const { content } = await api.post<{ content: string }>(url + "/export", {
        source,
        all: !picking,
        selection,
      });
      const link = document.createElement("a");
      link.href = URL.createObjectURL(new Blob([content], { type: "application/json" }));
      link.download = "scripts.json";
      link.click();
      setTimeout(() => URL.revokeObjectURL(link.href), 1000);
    } catch (e) {
      setError(extractErrorMessage(e, t("scripts.failed")));
    }
  }
  function openEditor(row?: Row) {
    if (!state) return;
    const key =
      (source === "global" ? "global" : assistantId + "/" + source) +
      "/" +
      (row ? state.identities[row.path] : "new");
    setDraft(
      editorDrafts.get(key) ?? {
        key,
        row,
        before: state.rows,
        code: row?.entry.content ?? "",
        operation: createId(),
      },
    );
  }
  function switchSource(value: string) {
    setRequested(value);
    setAttempt((a) => a + 1);
    setError("");
  }
  const repairing = !!draft?.row && draft.row.entry.type !== "script";
  const visible = rows.filter(
    ({ entry, enabled }) =>
      (!onlyEnabled || enabled) &&
      String(entry.name ?? "")
        .toLocaleLowerCase()
        .includes(query.trim().toLocaleLowerCase()),
  );
  const selectedRoots = selected.filter(
    (row) => !selected.some((other) => row.path.startsWith(other.path + ".")),
  );
  const outside = selected.filter((row) => !visible.includes(row)).length;
  const longPress = React.useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  function cancelPress() {
    clearTimeout(longPress.current);
  }
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          if (draft) setDraft(undefined);
          else onClose();
        }
      }}
    >
      <DialogContent className="max-h-[90dvh] overflow-y-auto sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>{t(assistantId ? "scripts.title" : "scripts.globalTitle")}</DialogTitle>
        </DialogHeader>
        {onPreventFollowups && !draft && !picking && (
          <Button type="button" variant="outline" onClick={onPreventFollowups}>
            {t("scripts.preventFollowups")}
          </Button>
        )}
        {onShow && !draft && !picking && (
          <Button type="button" variant="outline" onClick={onShow}>
            {t("scripts.showSurface")}
          </Button>
        )}
        {error && (
          <div role="alert" className="whitespace-pre-wrap text-sm text-destructive select-text">
            {error}
            {!draft && (
              <Button
                size="sm"
                variant="ghost"
                disabled={loading}
                onClick={() => {
                  if (failedFiles.length) void upload(failedFiles);
                  else if (retryChange) retryChange();
                  else setAttempt((a) => a + 1);
                }}
              >
                {t("scripts.retry")}
              </Button>
            )}
          </div>
        )}
        {state &&
          (draft ? (
            <div className="space-y-2">
              <div>{draft.row?.entry.name || t("scripts.paste")}</div>
              <textarea
                autoFocus
                className="max-h-[46dvh] w-full rounded-md border p-2 font-mono text-sm"
                rows={15}
                value={draft.code}
                onChange={(e) => {
                  const edited = { ...draft, code: e.target.value, operation: createId() };
                  editorDrafts.set(draft.key, edited);
                  setDraft(edited);
                }}
              />
              <div className="flex justify-end gap-2">
                <Button variant="ghost" onClick={() => setDraft(undefined)}>
                  {t("scripts.back")}
                </Button>
                <Button
                  onClick={async () => {
                    if (savingDraft.current === draft.operation) return;
                    savingDraft.current = draft.operation;
                    const next = draft.row
                      ? patch(draft.before, [draft.row], {
                          content: draft.code,
                          ...(repairing ? { type: "script", enabled: false } : {}),
                        })
                      : [
                          ...draft.before,
                          {
                            type: "script",
                            id: draft.operation,
                            name: t("scripts.new"),
                            content: draft.code,
                            enabled: false,
                          },
                        ];
                    const ok = await save(draft.before, next, draft.operation);
                    savingDraft.current = undefined;
                    if (ok) {
                      setError("");
                      setRetryChange(undefined);
                      if (editorDrafts.get(draft.key)?.operation === draft.operation)
                        editorDrafts.delete(draft.key);
                      setDraft((current) => (current === draft ? undefined : current));
                    }
                  }}
                >
                  {t(repairing ? "scripts.repair" : "scripts.save")}
                </Button>
              </div>
            </div>
          ) : (
            <>
              <div className={picking ? "hidden" : "flex flex-wrap gap-1"}>
                {assistantId && (
                  <select
                    aria-label={t("scripts.source")}
                    className="max-w-full rounded border bg-background px-2 text-sm"
                    disabled={uploading}
                    value={source}
                    onChange={(e) => switchSource(e.target.value)}
                  >
                    <option value="preset">{t("scripts.preset")}</option>
                    <option value="global">{t("scripts.global")}</option>
                    {Object.entries(state.origins).map(([id, name]) => (
                      <option key={id} value={id}>
                        {t(id.startsWith("character:") ? "scripts.character" : "scripts.worldbook")}{" "}
                        · {name}
                      </option>
                    ))}
                  </select>
                )}
                <input
                  type="file"
                  multiple
                  hidden
                  ref={file}
                  accept=".json,.js,.mjs"
                  onChange={(e) => {
                    const files = Array.from(e.target.files ?? []);
                    e.target.value = "";
                    void upload(files.map((file) => ({ file, operation: createId() })));
                  }}
                />
                <Button
                  size="sm"
                  disabled={uploading}
                  variant="outline"
                  onClick={() => file.current?.click()}
                >
                  {t("scripts.import")}
                </Button>
                <input
                  type="file"
                  multiple
                  hidden
                  ref={(element) => {
                    folder.current = element;
                    element?.setAttribute("webkitdirectory", "");
                  }}
                  onChange={(event) => {
                    const folders = new Map<string, string>();
                    const files = Array.from(event.currentTarget.files ?? []).map((file) => {
                      const path = file.webkitRelativePath.split("/").slice(0, -1);
                      return {
                        file,
                        operation: createId(),
                        folders: path.map((name, i) => {
                          const key = path.slice(0, i + 1).join("/");
                          const id = folders.get(key) ?? createId();
                          folders.set(key, id);
                          return { id, name };
                        }),
                      };
                    });
                    event.currentTarget.value = "";
                    void upload(files);
                  }}
                />
                {typeof HTMLInputElement !== "undefined" &&
                  "webkitdirectory" in HTMLInputElement.prototype && (
                    <Button
                      type="button"
                      size="sm"
                      disabled={uploading}
                      variant="outline"
                      onClick={() => folder.current?.click()}
                    >
                      {t("scripts.folderImport")}
                    </Button>
                  )}
                <Button
                  size="sm"
                  disabled={uploading}
                  variant="outline"
                  onClick={() => openEditor()}
                >
                  {t("scripts.paste")}
                </Button>
              </div>
              {source === state.source && (
                <>
                  {!picking && source !== "global" && (
                    <SwitchField
                      title={t(source === "preset" ? "scripts.enable" : "scripts.enableSource")}
                      description={t("scripts.note")}
                      checked={state.enabled}
                      onCheckedChange={(enabled) => {
                        setState((old) => (old?.source === source ? { ...old, enabled } : old));
                        const seq = (revision.current.get(source) ?? 0) + 1;
                        revision.current.set(source, seq);
                        pendingWrites.current = pendingWrites.current.then(async () => {
                          try {
                            const latest = await api.put<ListState>(url, { source, enabled });
                            if (revision.current.get(source) === seq) commit(latest);
                          } catch (e) {
                            if (shown.current === source && revision.current.get(source) === seq)
                              setState(state);
                            setError(extractErrorMessage(e, t("scripts.failed")));
                          }
                        });
                      }}
                    />
                  )}
                  {picking && (
                    <div className="space-y-1">
                      <p className="break-words text-sm" role="status">
                        {t("scripts.selection", {
                          source:
                            source === "preset"
                              ? t("scripts.preset")
                              : source === "global"
                                ? t("scripts.global")
                                : state.origins[source],
                          selected: selected.length,
                          hidden: outside,
                        })}
                      </p>
                      <div className="flex flex-wrap gap-1">
                        <Button
                          variant="ghost"
                          size="sm"
                          disabled={!selectedOnly && !selected.length}
                          onClick={() => setSelectedOnly(!selectedOnly)}
                        >
                          {t(selectedOnly ? "scripts.backResults" : "scripts.showSelected")}
                        </Button>
                        <Button
                          disabled={selectedOnly || !visible.length}
                          size="sm"
                          variant="ghost"
                          onClick={() => {
                            setSelection([
                              ...new Set([
                                ...selection,
                                ...visible.map((row) => state.identities[row.path]),
                              ]),
                            ]);
                          }}
                        >
                          {t("scripts.selectVisible", { amount: visible.length })}
                        </Button>
                        <Button
                          size="sm"
                          variant="ghost"
                          disabled={!selected.length}
                          onClick={() => {
                            setSelectedOnly(false);
                            setSelection([]);
                          }}
                        >
                          {t("scripts.unselect")}
                        </Button>
                      </div>
                    </div>
                  )}
                  <div className="flex flex-wrap gap-1">
                    <Button
                      size="sm"
                      variant="ghost"
                      onClick={() => {
                        setSelectedOnly(false);
                        setPicking(!picking);
                        setSelection([]);
                      }}
                    >
                      {t(picking ? "scripts.exitSelection" : "scripts.select")}
                    </Button>
                    <Button
                      size="sm"
                      variant={onlyEnabled ? "default" : "ghost"}
                      onClick={() => {
                        setOnlyEnabled(!onlyEnabled);
                        setSelectedOnly(false);
                      }}
                    >
                      {t("scripts.onlyEnabled")}
                    </Button>
                    {selected.length > 0 && (
                      <Button
                        size="sm"
                        variant="ghost"
                        onClick={async () => {
                          const operation = createId();
                          const duplicate = async () => {
                            await pendingWrites.current;
                            try {
                              const result = await api.post<ListState>(url + "/duplicate", {
                                source,
                                operation,
                                selection,
                              });
                              commit(result);
                              if (shown.current === source) {
                                setUndo(result.added?.length ? { added: result.added } : undefined);
                                setError("");
                                setRetryChange(undefined);
                              }
                            } catch (e) {
                              if (shown.current === source) {
                                setError(extractErrorMessage(e, t("scripts.failed")));
                                setRetryChange(() => duplicate);
                              }
                            }
                          };
                          await duplicate();
                        }}
                      >
                        {t("scripts.copy")}
                      </Button>
                    )}
                    {selected.length > 0 &&
                      [true, false].map((value) => (
                        <Button
                          size="sm"
                          key={String(value)}
                          variant="ghost"
                          onClick={() =>
                            void save(
                              state.rows,
                              patch(state.rows, selectedRoots, { enabled: value }),
                            )
                          }
                        >
                          {t(value ? "scripts.on" : "scripts.off")}
                        </Button>
                      ))}
                    <Button
                      size="sm"
                      variant="ghost"
                      disabled={picking && !selected.length}
                      onClick={() => void exportRows()}
                    >
                      {t("scripts.export")}
                    </Button>
                    {undo && (
                      <Button
                        size="sm"
                        variant="ghost"
                        onClick={() => {
                          if ("added" in undo)
                            void save(state.rows, state.rows, createId(), false, undo.added);
                          else void save(undo.after, undo.before, createId(), false);
                        }}
                      >
                        {t("scripts.undo")}
                      </Button>
                    )}
                  </div>
                  {!!rows.length && (
                    <input
                      type="search"
                      className="rounded-md border p-2 text-sm"
                      placeholder={t("scripts.search")}
                      value={query}
                      onChange={(e) => {
                        setQuery(e.target.value);
                        setSelectedOnly(false);
                      }}
                    />
                  )}
                  <div className="divide-y">
                    {(selectedOnly ? selected : visible).map((row) => {
                      const { entry, path } = row;
                      const identity = state.identities[path];
                      const known =
                        entry.type === "script" ||
                        (entry.type === "folder" && Array.isArray(entry.scripts));
                      return (
                        <div
                          className="flex min-h-11 items-center gap-2 py-1"
                          style={{ paddingInlineStart: 10 * (path.split(".").length - 1) }}
                          key={identity}
                        >
                          {picking && (
                            <label className="flex min-h-11 min-w-0 flex-1 cursor-pointer items-center gap-2">
                              <input
                                type="checkbox"
                                checked={selection.includes(identity)}
                                aria-label={entry.name || t("scripts.select")}
                                onChange={(e) =>
                                  setSelection(
                                    e.target.checked
                                      ? [...selection, identity]
                                      : selection.filter((v) => v !== identity),
                                  )
                                }
                              />
                              <span className="min-w-0 flex-1 break-words text-sm">
                                {entry.name || t("scripts.new")}
                              </span>
                            </label>
                          )}
                          {!picking && (
                            <span
                              className="min-w-0 flex-1 break-words text-sm select-text [@media(pointer:coarse)]:select-none"
                              onPointerDown={(e) => {
                                if (e.button === 0 && !picking)
                                  longPress.current = setTimeout(() => {
                                    setPicking(true);
                                    setSelection([identity]);
                                  }, 500);
                              }}
                              onPointerMove={cancelPress}
                              onPointerUp={cancelPress}
                              onPointerCancel={cancelPress}
                              onPointerLeave={cancelPress}
                            >
                              {entry.name || t("scripts.new")}
                            </span>
                          )}
                          {!picking && (!known || entry.type !== "folder") && (
                            <Button size="sm" variant="ghost" onClick={() => openEditor(row)}>
                              {t("scripts.edit")}
                            </Button>
                          )}
                          {!picking &&
                            (known ? (
                              <input
                                type="checkbox"
                                checked={entry.enabled === true}
                                aria-label={entry.name || t("scripts.enable")}
                                onChange={(e) =>
                                  void save(
                                    state.rows,
                                    patch(state.rows, [row], { enabled: e.target.checked }),
                                  )
                                }
                              />
                            ) : (
                              <span>{t("scripts.unknown")}</span>
                            ))}
                        </div>
                      );
                    })}
                  </div>
                </>
              )}
            </>
          ))}
      </DialogContent>
    </Dialog>
  );
}

type TavernButtonProps = {
  assistantId: string;
  chat?: string | null;
  preset?: unknown;
  enabled: boolean;
  globalScripts?: unknown;
  onInsert: (text: string) => void;
  manage: boolean;
  scriptSources?: string[];
  characterId?: string | null;
  history?: readonly unknown[];
  generation?: number;
  books?: readonly { id: string; name: string }[];
  isGenerating: boolean;
  onManage: (open: boolean) => void;
  reserveScriptChat?: () => string;
} & { tavernMode: boolean };

type LocalEdits = {
  heldEdits: Record<string, string>;
  hold: (id: string, value?: string) => void;
};

function HeldScriptEdits({
  heldEdits,
  hold,
  unsaved,
  retry,
}: LocalEdits & { unsaved?: string; retry?: () => void }) {
  const { t } = useTranslation("tavern");
  if (Object.keys(heldEdits).length === 0) return null;
  return (
    <details className="max-h-44 overflow-y-auto" open={unsaved ? true : undefined}>
      <summary className="cursor-pointer text-sm">
        {t("scripts.held")} · {Object.keys(heldEdits).length}
      </summary>
      {Object.entries(heldEdits).map(([id, text]) => (
        <div key={id} className="flex items-start gap-2">
          <p className="min-w-0 flex-1 whitespace-pre-wrap break-words select-text">{text}</p>
          {id === unsaved && retry && (
            <Button type="button" size="sm" variant="outline" onClick={retry}>
              {t("scripts.retry")}
            </Button>
          )}
          <Button type="button" size="sm" variant="ghost" onClick={() => hold(id)}>
            {t("scripts.remove")}
          </Button>
        </div>
      ))}
    </details>
  );
}

export function TavernButtons(props: TavernButtonProps) {
  const { assistantId, chat, generation, tavernMode } = props;
  const { t } = useTranslation("tavern");
  const latest = React.useRef(new Map<string, IDBTransaction>());
  const [heldEdits, setHeldEdits] = React.useState<Record<string, string>>({});
  const owner = JSON.stringify([assistantId, chat, generation ?? 0]);
  const storage = React.useRef<IDBDatabase | undefined>(undefined);
  React.useEffect(() => {
    setHeldEdits({});
    latest.current.clear();
    if (!chat) return;
    let active = true;
    // A passive lookup may be denied in ordinary chat. Report persistence
    // errors only when the user actually has an edit to recover.
    let open: IDBOpenDBRequest;
    try {
      if (typeof indexedDB === "undefined") return;
      open = indexedDB.open("rikkihub-tavern-edits", 1);
    } catch {
      return;
    }
    open.onupgradeneeded = () => open.result.createObjectStore("edits");
    open.onsuccess = () => {
      const db = open.result;
      if (!active) {
        db.close();
        return;
      }
      storage.current = db;
      let cursor: IDBRequest<IDBCursorWithValue | null>;
      try {
        const range = IDBKeyRange.bound([owner, ""], [owner, "\uffff"]);
        cursor = db.transaction("edits").objectStore("edits").openCursor(range);
      } catch {
        return;
      }
      const restored: Record<string, string> = {};
      cursor.onsuccess = () => {
        if (!active) return;
        if (cursor.result) {
          const [, key] = cursor.result.key as string[];
          restored[key] = cursor.result.value;
          cursor.result.continue();
        } else setHeldEdits((now) => ({ ...restored, ...now }));
      };
    };
    return () => {
      active = false;
      storage.current?.close();
      storage.current = undefined;
    };
  }, [owner, chat]);

  const hold = React.useCallback(
    (id: string, value?: string) => {
      // Show an incoming edit immediately. Keep it visible through a failed
      // delete and never let an older transaction erase a newer version.
      if (value !== undefined) setHeldEdits((current) => ({ ...current, [id]: value }));
      const db = storage.current;
      if (!db) {
        toast.error(t("scripts.storageFailed"));
        return;
      }
      latest.current.delete(id);
      try {
        const tx = db.transaction("edits", "readwrite");
        latest.current.set(id, tx);
        tx.onabort = () => {
          if (latest.current.get(id) === tx) {
            latest.current.delete(id);
            toast.error(t("scripts.storageFailed"));
          }
        };
        tx.oncomplete = () => {
          if (latest.current.get(id) !== tx) return;
          latest.current.delete(id);
          if (value === undefined)
            setHeldEdits((current) => {
              const next = { ...current };
              delete next[id];
              return next;
            });
        };
        const store = tx.objectStore("edits");
        if (value === undefined) store.delete([owner, id]);
        else store.put(value, [owner, id]);
      } catch {
        latest.current.delete(id);
        toast.error(t("scripts.storageFailed"));
      }
    },
    [owner, t],
  );
  if (!tavernMode) return <HeldScriptEdits heldEdits={heldEdits} hold={hold} />;
  return <TavernControls {...props} heldEdits={heldEdits} hold={hold} />;
}

function TavernControls({
  assistantId,
  chat,
  preset,
  enabled,
  globalScripts,
  onInsert,
  reserveScriptChat,
  manage,
  onManage,
  scriptSources,
  characterId,
  history,
  books,
  isGenerating,
  heldEdits,
  hold,
}: TavernButtonProps & LocalEdits) {
  const { t } = useTranslation("tavern");
  const frame = React.useRef<HTMLIFrameElement>(null);
  const [config, setConfig] = React.useState<QuickState>();
  const [open, setOpen] = React.useState(false);
  const [dynamic, setDynamic] = React.useState<Quick[]>();
  const [allButtons, setAllButtons] = React.useState(false);
  const [collapsed, setCollapsed] = React.useState(false);
  function buttonOrigin(action: Quick) {
    const source = action.source ?? action.button_id.split("/")[0];
    const name = source.startsWith("worldbook:")
      ? (books?.find((entry) => "worldbook:" + entry.id === source)?.name ?? t("scripts.worldbook"))
      : t(
          source === "global"
            ? "scripts.global"
            : source === "character"
              ? "scripts.character"
              : "scripts.preset",
        );
    return name + " · " + action.script_name;
  }
  const [bound, setBound] = React.useState<Quick[]>();
  const [changes, setChanges] = React.useState(0);
  const sources = (scriptSources ?? []).join(",");
  React.useEffect(() => {
    if (!chat || (!sources && !changes)) {
      setBound(undefined);
      return;
    }
    const controller = new AbortController();
    api
      .get<Quick[]>("assistants/" + assistantId + "/scripts/buttons", {
        searchParams: { chat },
        signal: controller.signal,
      })
      .then((items) => {
        if (!controller.signal.aborted) setBound(items);
      })
      .catch(() => {
        if (!controller.signal.aborted) setBound(undefined);
      });
    return () => controller.abort();
  }, [assistantId, chat, characterId, sources, changes, preset, enabled, globalScripts]);
  const [busy, setBusy] = React.useState(false);
  const [failure, setFailure] = React.useState<string>();
  const [html, setHtml] = React.useState("");
  const target = React.useRef<string | Quick | undefined>(undefined);
  const pressed = React.useRef<Quick | undefined>(undefined);
  type MessageView = {
    chat: string;
    id: string;
    html: string;
    slot: string;
    ticket: string;
    onError: (error: string) => void;
  };
  const message = React.useRef<MessageView | undefined>(undefined);
  const source = React.useMemo(() => (Array.isArray(preset) ? (preset as Entry[]) : []), [preset]);
  const actions = React.useMemo(
    () =>
      dynamic ??
      bound ??
      quickButtons(
        config ?? {
          preset: source,
          enabled,
          global: Array.isArray(globalScripts) ? globalScripts : [],
        },
      ),
    [dynamic, bound, config, source, enabled, globalScripts],
  );
  const url = "assistants/" + assistantId + "/scripts/call";
  type Panel = { id: string; conversation: string; controller: AbortController; opened: boolean };
  const panel = React.useRef<Panel | undefined>(undefined);
  const insert = React.useRef(onInsert);
  insert.current = onInsert;
  const [pending, setPending] = React.useState<
    { key: string; label: string; generation: string }[]
  >([]);
  type GenerationResult = {
    data?: string;
    cancelled?: boolean;
    missing?: boolean;
    failed?: boolean;
  };
  const [outputs, setOutputs] = React.useState<Record<string, GenerationResult>>({});
  const partials = React.useRef(new Map<string, string>());
  type PresetReceipt = {
    id: string;
    saved: boolean;
    conflict: boolean;
    before?: string;
    after?: string;
    now?: string;
  };
  const [receiptVersion, refreshReceipt] = React.useReducer((n) => n + 1, 0);
  type Running = {
    presetEdit?: PresetReceipt;
    followups?: string;
    completion?: { serial: string };
    review?: {
      id: string;
      script: string;
      model: string;
      original?: string;
      destination?: string;
      paused?: boolean;
      items: { index: number; text: string; editId: string }[];
    };
    jobs: Record<string, string>;
    generations?: Record<string, { done: boolean; label: string; text?: string }>;
  };
  const [running, setRunning] = React.useState<Running>();
  const lastEdit = React.useRef<string | undefined>(undefined);
  const [responding, setResponding] = React.useState<string>();
  const presetAttempt = React.useRef<{ id: string; panel?: Panel } | undefined>(undefined);
  if (running?.presetEdit) lastEdit.current = running.presetEdit.id;
  const [choosing, setChoosing] = React.useState(false);
  const [surface, setSurface] = React.useState(false);
  const [unsaved, setUnsaved] = React.useState<string>();
  const [viewText, setViewText] = React.useState(false);
  const [adjustments, setAdjustments] = React.useState<Record<string, string>>({});
  React.useEffect(() => {
    setViewText(false);
    setAdjustments({});
  }, [running?.review?.id]);
  const activeSource =
    !!sources ||
    ((config?.enabled ?? enabled) && list(config?.preset ?? source).some(runnable)) ||
    list(config?.global ?? (Array.isArray(globalScripts) ? globalScripts : [])).some(runnable);
  const taskUrl = "assistants/" + assistantId + "/scripts/running";
  React.useEffect(() => {
    const target = chat ?? panel.current?.conversation;
    if (!target || !activeSource) {
      setRunning(undefined);
      return;
    }
    const controller = new AbortController();
    let timeout: ReturnType<typeof setTimeout>;
    async function refresh() {
      try {
        const live = await api.get<Running>(taskUrl, {
          searchParams: { chat: target! },
          signal: controller.signal,
          retry: 0,
        });
        if (!controller.signal.aborted) {
          if (live.presetEdit) lastEdit.current = live.presetEdit.id;
          setRunning((old) =>
            presetAttempt.current &&
            !live.presetEdit &&
            old?.presetEdit?.id === presetAttempt.current.id
              ? { ...live, presetEdit: old.presetEdit }
              : live,
          );
        }
      } catch {
        // A dropped status reply must not discard the selected job or review.
      } finally {
        if (!controller.signal.aborted)
          timeout = setTimeout(
            refresh,
            pending.length || choosing ? 420 : isGenerating ? 800 : 4500,
          );
      }
    }
    void refresh();
    return () => {
      controller.abort();
      clearTimeout(timeout);
    };
  }, [
    chat,
    taskUrl,
    isGenerating,
    activeSource,
    history?.length,
    pending.length,
    choosing,
    receiptVersion,
  ]);
  async function respond(id: string, choice: string) {
    const target = chat ?? panel.current?.conversation;
    if (!target) return;
    const attempt = choice.endsWith("-preset") ? { id, panel: panel.current } : undefined;
    if (attempt) {
      if (presetAttempt.current?.id === id) return;
      presetAttempt.current = attempt;
      lastEdit.current = id;
      setResponding(id);
    }
    try {
      const result = await api.post<{ presetEdit?: PresetReceipt; presetViews?: unknown }>(
        taskUrl,
        { id, choice, chat: target, edits: choice === "continue" ? adjustments : undefined },
        { retry: 0, ...(attempt && { timeout: false }) },
      );
      if (attempt) {
        if (
          attempt !== presetAttempt.current ||
          lastEdit.current !== id ||
          attempt.panel !== panel.current
        )
          return;
        setRunning((old) =>
          old?.presetEdit?.id === id ? { ...old, presetEdit: result.presetEdit } : old,
        );
        if (result.presetViews && target === panel.current?.conversation)
          send("presetChanged", result.presetViews);
        refreshReceipt();
        return;
      }
      if (choice === "no-followups") {
        setRunning((old) => (old?.followups === id ? { ...old, followups: undefined } : old));
        return;
      }
      if (choice === "pause" || choice === "restore") {
        setRunning((old) =>
          old?.review?.id === id
            ? { ...old, review: { ...old.review, paused: choice === "pause" } }
            : old,
        );
        return;
      }
      if (choice !== "stop") {
        setViewText(false);
        setRunning((old) => (old?.review?.id === id ? { ...old, review: undefined } : old));
      }
    } catch (e) {
      if (!attempt || attempt === presetAttempt.current)
        setFailure(extractErrorMessage(e, t("scripts.failed")));
    } finally {
      if (attempt && attempt === presetAttempt.current) {
        presetAttempt.current = undefined;
        setResponding(undefined);
      }
    }
  }
  const resultOf = React.useCallback(
    (target: string, requestId: string, signal?: AbortSignal) =>
      api.get<GenerationResult>("assistants/" + assistantId + "/scripts/result", {
        searchParams: { chat: target, requestId },
        signal,
        timeout: false,
        retry: 0,
      }),
    [assistantId],
  );
  const review = running?.review;
  const followup = running?.followups;
  const preventFollowups = followup ? () => void respond(followup, "no-followups") : undefined;
  const remoteJobs = Object.entries(running?.jobs ?? {}).filter(
    ([key]) => !pending.some((job) => job.key === key),
  );
  const invoke = React.useCallback(
    (p: Panel, action: string, data: unknown = {}) =>
      api.post<{ data: unknown; cancelled?: boolean }>(
        url,
        { chat: p.conversation, draft: !chat, panel: p.id, action, data },
        {
          timeout: false,
          retry: 0,
          ...(action === "close" ? { keepalive: true } : { signal: p.controller.signal }),
        },
      ),
    [url, chat],
  );
  const send = React.useCallback(
    (name: string, args: unknown) =>
      frame.current?.contentWindow?.postMessage({ kind: "command", method: name, args }, "*"),
    [],
  );
  React.useEffect(() => {
    if (panel.current?.opened && !isGenerating) send("history", null);
  }, [history, isGenerating, send]);
  React.useEffect(() => {
    for (const task of pending) {
      const text = running?.generations?.[task.key]?.text;
      if (!text || partials.current.get(task.key) === text) continue;
      partials.current.set(task.key, text);
      send("generationProgress", { id: task.generation, requestId: task.key, text });
    }
  }, [pending, running?.generations, send]);
  const dispatch = React.useCallback(
    (id: string | Quick) => {
      if (id === "@message" && message.current) {
        const { id: messageId, html, slot, ticket } = message.current;
        send("displayMessage", { id: messageId, html, slot, ticket });
      } else if (typeof id === "string") send("surface", id);
      else send("button", id.script_key ? id : id.button_id);
    },
    [send],
  );
  const lastSerial = React.useRef<string | undefined>(undefined);
  React.useEffect(() => {
    const usage = running?.completion;
    if (!usage || lastSerial.current === usage.serial) return;
    lastSerial.current = usage.serial;
    if (panel.current?.opened) send("response", usage);
  }, [running?.completion, send]);
  const dispose = React.useCallback(() => {
    const p = panel.current;
    panel.current = undefined;
    setUnsaved(undefined);
    message.current = undefined;
    target.current = undefined;
    if (!p) return;
    p.controller.abort();
    if (p.opened) void invoke(p, "close").catch(() => {});
  }, [invoke]);
  function stop() {
    dispose();
    setHtml("");
    setBusy(false);
    setOpen(false);
    setPending([]);
    setDynamic(undefined);
    setSurface(false);
  }
  React.useEffect(() => {
    const timer = setInterval(() => {
      const p = panel.current;
      if (p?.opened) void invoke(p, "heartbeat").catch(() => {});
    }, 25000);
    return () => {
      clearInterval(timer);
      dispose();
    };
  }, [dispose, invoke]);
  React.useEffect(() => {
    function receive(e: MessageEvent) {
      const p = panel.current;
      const source = frame.current?.contentWindow;
      if (!p || !source || e.source !== source || !e.data?.tavern) return;
      const { kind, data } = e.data.tavern;
      if (kind === "messageClosed" && data === message.current?.ticket) {
        message.current = undefined;
        setOpen(false);
        return;
      }
      if (kind === "buttons") {
        setDynamic(data);
        return;
      }
      if (kind === "surface") {
        setSurface(!!data);
        return;
      }
      if (kind === "problem") {
        setFailure([data.name, data.error].filter(Boolean).join(" · "));
        return;
      }
      if (kind === "received") {
        void api
          .post(
            taskUrl,
            { chat: p.conversation, id: data, choice: "received" },
            { retry: 0, keepalive: true },
          )
          .catch(() => {});
        return;
      }
      if (kind === "heldEdit") {
        if (typeof data === "string") hold(createId(), data);
        else {
          setUnsaved(data.id);
          hold(data.id, data.text);
        }
        return;
      }
      if (kind === "savedEdit") {
        hold(String(data));
        setUnsaved(undefined);
        setFailure(undefined);
        return;
      }
      if (kind === "notice") {
        toast(String(data.message));
        return;
      }
      if (kind === "result") {
        if (data.id === "displayMessage") {
          target.current = undefined;
          setBusy(false);
          if (data.error) {
            message.current?.onError(data.error);
            message.current = undefined;
          } else if (data.data && message.current) setOpen(true);
          return;
        }
        if (data.error) {
          target.current = undefined;
          setFailure(data.error);
          setBusy(false);
          return;
        }
        if (data.id === "open" && target.current) dispatch(target.current);
        if (data.id === "surface") {
          target.current = undefined;
          setBusy(false);
          if (data.data?.visible) setOpen(true);
          else toast(t("scripts.background"));
        }
        if (data.id === "button") {
          if (data.data?.changed) toast(t("scripts.buttonChanged"));
          target.current = undefined;
          setBusy(false);
          if (data.data?.visible) setOpen(true);
        }
        return;
      }
      if (kind !== "request" || !data) return;
      const reply = (response: unknown) => {
        if (panel.current === p && frame.current?.contentWindow === source)
          source.postMessage({ kind: "reply", response }, "*");
      };
      if (data.action === "input") {
        insert.current(String(data.data));
        reply({ id: data.id, data: true });
        return;
      }
      if (["close", "snapshot", "heartbeat", "refresh"].includes(data.action)) return;
      if (data.action === "preset" && presetAttempt.current?.panel === p) {
        presetAttempt.current = undefined;
        setResponding(undefined);
      }
      const generation = data.action === "generate" ? data.data.requestId : null;
      if (data.action === "review") setChoosing(true);
      if (generation)
        setPending((current) => [
          ...current,
          {
            key: generation,
            label: data.data?.script || t("scripts.title"),
            generation: data.data.options.generation_id,
          },
        ]);
      invoke(p, data.action, data.data)
        .catch(async (failure) => {
          if (!generation || p.controller.signal.aborted) throw failure;
          const result = await resultOf(p.conversation, generation, p.controller.signal);
          if (result.missing) throw new Error(t("scripts.checkGeneration"));
          if (result.failed) throw failure;
          return result;
        })
        .then((response) => {
          reply({
            id: data.id,
            data: response.data,
            cancelled: response.cancelled,
            receipt: generation && !response.cancelled ? generation : undefined,
          });
        })
        .catch((err) =>
          reply({ id: data.id, error: extractErrorMessage(err, t("scripts.failed")) }),
        )
        .finally(() => {
          if (data.action === "review") setChoosing(false);
          if (data.action === "preset") refreshReceipt();
          if (generation) partials.current.delete(generation);
          if (generation && panel.current === p)
            setPending((current) => current.filter((item) => item.key !== generation));
        });
    }
    window.addEventListener("message", receive);
    return () => window.removeEventListener("message", receive);
  }, [invoke, dispatch, hold, t, taskUrl, resultOf, send]);
  function pressHandlers(action: Quick, fromList = false) {
    return {
      onPointerDown: () => {
        pressed.current = action;
      },
      onPointerCancel: () => {
        pressed.current = undefined;
      },
      onClick: (event: React.MouseEvent) => {
        const previous = event.detail ? pressed.current : undefined;
        pressed.current = undefined;
        if (fromList) setAllButtons(false);
        if (
          previous &&
          (previous.button_id !== action.button_id ||
            ((previous.duplicate || action.duplicate) &&
              previous.script_name !== action.script_name) ||
            previous.content !== action.content ||
            previous.version !== action.version ||
            previous.identity !== action.identity)
        ) {
          toast(t("scripts.buttonChanged"));
          return;
        }
        void runButton(previous ?? action);
      },
    };
  }
  async function runButton(id: string | Quick) {
    if (target.current) return;
    target.current = id;
    setBusy(true);
    setFailure(undefined);
    if (html && panel.current) {
      dispatch(id);
      return;
    }
    try {
      const conversation = chat ?? reserveScriptChat?.();
      if (!conversation) throw new Error(t("scripts.failed"));
      const p = { id: createId(), conversation, controller: new AbortController(), opened: false };
      panel.current = p;
      const response = await api.get<{ source: string }>("tavern/script-runtime", {
        signal: p.controller.signal,
      });
      if (panel.current !== p) return;
      const bridge =
        'window.addEventListener("message",e=>{if(e.source!==parent)return;const m=e.data;if(m.kind==="command")RikkiTavern.call(m.method,m.method,m.args);else if(m.kind==="reply")RikkiTavern.reply(m.response)});';
      setHtml(
        '<!DOCTYPE html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><style>html{color-scheme:light dark}body{margin:0}#chat,#extensionsMenu{display:none}</style><body><div id="chat"></div><div id="extensionsMenu"></div><textarea hidden id="send_textarea"></textarea><script>' +
          response.source +
          bridge +
          "</script></body>",
      );
    } catch (e) {
      if (target.current === id) {
        stop();
        setFailure(extractErrorMessage(e, t("scripts.failed")));
      }
    }
  }
  async function launch() {
    const p = panel.current;
    if (!p || p.opened) return;
    p.opened = true;
    try {
      const result = await invoke(p, "snapshot", { messageView: !!message.current });
      if (panel.current === p) send("open", result.data);
    } catch (e) {
      if (panel.current === p) {
        stop();
        setFailure(extractErrorMessage(e, t("scripts.failed")));
      }
    }
  }
  React.useEffect(() => {
    function show(e: Event) {
      const request = (e as CustomEvent<MessageView>).detail;
      if (request.chat !== chat) return;
      if (target.current) {
        request.onError(t("scripts.retryView"));
        return;
      }
      message.current = { ...request, ticket: createId() };
      void runButton("@message");
    }
    window.addEventListener("tavern-message", show);
    return () => window.removeEventListener("tavern-message", show);
  });
  function closeView() {
    if (message.current) send("dismissMessage", message.current.ticket);
    message.current = undefined;
    setOpen(false);
  }
  const results = Object.entries(running?.generations ?? {}).map(([id, item]) => {
    if (!item.done)
      return item.text ? (
        <p key={id} className="max-h-20 overflow-auto text-sm whitespace-pre-wrap select-text">
          {item.label} · {item.text}
        </p>
      ) : null;
    if (pending.some((task) => task.key === id)) return null;
    return (
      <div key={id} className="flex flex-wrap items-center text-sm">
        {item.label}
        {id in outputs ? (
          <>
            <p className="w-full text-muted-foreground">
              {t(
                outputs[id].missing
                  ? "scripts.checkGeneration"
                  : outputs[id].cancelled
                    ? outputs[id].data
                      ? "scripts.stoppedPartial"
                      : "scripts.stopped"
                    : outputs[id].failed
                      ? outputs[id].data
                        ? "scripts.failedPartial"
                        : "scripts.failed"
                      : outputs[id].data
                        ? "scripts.completed"
                        : "scripts.completedEmpty",
              )}
            </p>
            {outputs[id].data && (
              <p className="w-full max-h-32 overflow-auto whitespace-pre-wrap break-words select-text">
                {outputs[id].data}
              </p>
            )}
            <Button
              size="sm"
              type="button"
              variant="ghost"
              onClick={() => void respond(id, "received")}
            >
              {t("scripts.remove")}
            </Button>
          </>
        ) : (
          <Button
            type="button"
            size="sm"
            variant="outline"
            onClick={async () => {
              const target = chat ?? panel.current?.conversation;
              if (!target) return;
              try {
                const result = await resultOf(target, id);
                setOutputs((current) => ({ ...current, [id]: result }));
              } catch (e) {
                setFailure(extractErrorMessage(e, t("scripts.failed")));
              }
            }}
          >
            {t("scripts.retrieveGeneration")}
          </Button>
        )}
      </div>
    );
  });
  const edit = running?.presetEdit;
  const presetReceipt = edit && (
    <div className="flex flex-wrap items-center gap-1 px-2 text-sm" role="status">
      <span className="min-w-32 flex-1">
        {t(
          edit.conflict
            ? "scripts.presetConflict"
            : edit.saved
              ? "scripts.presetSaved"
              : "scripts.currentOnly",
        )}
        {edit.conflict && edit.now
          ? " · " + edit.now + " → " + edit.before
          : !edit.conflict && edit.before
            ? " · " + edit.before + " → " + edit.after
            : ""}
      </span>
      <Button
        type="button"
        size="sm"
        variant="outline"
        disabled={responding === edit.id}
        onClick={() => void respond(edit.id, edit.conflict ? "restore-preset" : "undo-preset")}
      >
        {t(
          responding === edit.id
            ? "scripts.updatingPreset"
            : edit.conflict
              ? "scripts.restorePrevious"
              : "scripts.undo",
        )}
      </Button>
      <Button
        type="button"
        size="sm"
        variant="ghost"
        disabled={responding === edit.id}
        onClick={() => void respond(edit.id, "keep-preset")}
      >
        {edit.conflict ? t("scripts.keepCurrent") : "×"}
      </Button>
    </div>
  );
  const chooseTarget = review?.destination && (
    <div role="status" className="px-2 py-1 text-sm">
      <p className="break-words">
        {t("scripts.destination", { from: review.original, to: review.destination })}
      </p>
      <div className="flex flex-wrap gap-1">
        <Button
          type="button"
          size="sm"
          variant="ghost"
          onClick={() => void respond(review.id, "cancel")}
        >
          {t("scripts.cancel")}
        </Button>
        <Button type="button" size="sm" onClick={() => void respond(review.id, "original")}>
          {t("scripts.originalTarget")}
        </Button>
        <Button
          type="button"
          size="sm"
          variant="outline"
          onClick={() => void respond(review.id, "continue")}
        >
          {t("scripts.newTarget")}
        </Button>
      </div>
    </div>
  );
  const stops = (
    <>
      {remoteJobs.map(([key, label]) => (
        <Button
          key={key}
          type="button"
          size="sm"
          variant="ghost"
          onClick={() => void respond(key, "stop")}
        >
          {t("scripts.stop")} {label || t("scripts.title")}
        </Button>
      ))}
      {busy && !pending.length && (
        <Button size="sm" type="button" variant="ghost" onClick={stop}>
          {t("scripts.stop")}
        </Button>
      )}
      {pending.map(({ key, label }, index) => (
        <Button
          size="sm"
          key={key}
          type="button"
          variant="ghost"
          onClick={() => {
            const p = panel.current;
            if (p)
              void invoke(p, "stop", { id: key, requestId: key }).catch((e) => {
                if (panel.current === p) setFailure(extractErrorMessage(e, t("scripts.failed")));
              });
          }}
        >
          {t("scripts.stop")} {label}
          {pending.length > 1 ? " · " + (index + 1) : ""}
        </Button>
      ))}
    </>
  );
  return (
    <>
      {!open && presetReceipt}
      {!open && chooseTarget}
      {review && !review.destination && (
        <div className="space-y-1 rounded-md border p-2 text-sm" role="status">
          <p>{t("scripts.extraText", { script: review.script })}</p>
          <p className="text-xs text-muted-foreground">
            {t("scripts.recipient", { model: review.model, segments: review.items.length })}
          </p>
          {viewText && (
            <div className="max-h-36 overflow-auto whitespace-pre-wrap select-text">
              {review.items.map((row) => (
                <label key={row.editId} className="block">
                  {t("scripts.message", { index: row.index + 1 })}
                  <textarea
                    className="w-full rounded border p-2"
                    value={adjustments[row.editId] ?? row.text}
                    onChange={(e) => {
                      const value = e.target.value;
                      setAdjustments((old) => ({ ...old, [row.editId]: value }));
                    }}
                  />
                </label>
              ))}
            </div>
          )}
          <div className="flex flex-wrap gap-1">
            <Button type="button" size="sm" variant="ghost" onClick={() => setViewText(!viewText)}>
              {t(viewText ? "scripts.collapse" : "scripts.viewText")}
            </Button>
            <Button type="button" size="sm" onClick={() => void respond(review.id, "continue")}>
              {t("scripts.proceed")}
            </Button>
            {!review.paused && (
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => void respond(review.id, "retry")}
              >
                {t("scripts.retry")}
              </Button>
            )}
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={() => void respond(review.id, "cancel")}
            >
              {t("scripts.cancel")}
            </Button>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={() => void respond(review.id, review.paused ? "restore" : "pause")}
            >
              {t(review.paused ? "scripts.restore" : "scripts.pause")}
            </Button>
          </div>
        </div>
      )}
      {preventFollowups && (
        <Button
          type="button"
          size="sm"
          variant="outline"
          className="self-start"
          onClick={preventFollowups}
        >
          {t("scripts.preventFollowups")}
        </Button>
      )}
      {(actions.length > 0 || surface) && (
        <div className="flex min-w-0 items-center gap-1">
          <div className="flex min-w-0 flex-1 gap-1 overflow-x-auto">
            {surface && !actions.length && (
              <Button
                size="sm"
                type="button"
                variant="ghost"
                onClick={() => void runButton("@display")}
              >
                {t("scripts.showSurface")}
              </Button>
            )}
            {!collapsed &&
              actions.map((action) => (
                <Button
                  key={action.button_id}
                  size="sm"
                  variant="ghost"
                  type="button"
                  className="max-w-[70vw] shrink-0"
                  title={buttonOrigin(action)}
                  {...pressHandlers(action)}
                >
                  <span className="truncate">{action.button_name}</span>
                </Button>
              ))}
          </div>
          {!!actions.length && (
            <Button
              type="button"
              size="sm"
              variant="ghost"
              className="shrink-0"
              onClick={() => setAllButtons(true)}
            >
              {t(collapsed ? "scripts.title" : "scripts.all")}
            </Button>
          )}
        </div>
      )}
      {!open && results}
      {(busy || pending.length > 0 || remoteJobs.length > 0) && (
        <div className="flex flex-wrap items-center gap-1">{stops}</div>
      )}
      {allButtons && (
        <Dialog open onOpenChange={setAllButtons}>
          <DialogContent className="max-h-[90dvh] overflow-y-auto sm:max-w-md">
            <DialogHeader>
              <DialogTitle>{t("scripts.title")}</DialogTitle>
            </DialogHeader>
            {preventFollowups && (
              <Button type="button" variant="outline" onClick={preventFollowups}>
                {t("scripts.preventFollowups")}
              </Button>
            )}
            {actions.map((action) => (
              <Button
                key={action.button_id}
                type="button"
                variant="ghost"
                className="h-auto flex-col items-start whitespace-normal break-words text-left"
                {...pressHandlers(action, true)}
              >
                <span>{action.button_name}</span>
                <span className="text-xs text-muted-foreground">{buttonOrigin(action)}</span>
              </Button>
            ))}
            {surface && (
              <Button
                type="button"
                variant="outline"
                onClick={() => {
                  setAllButtons(false);
                  void runButton("@display");
                }}
              >
                {t("scripts.showSurface")}
              </Button>
            )}
            <Button
              type="button"
              variant="outline"
              onClick={() => {
                setAllButtons(false);
                setCollapsed(!collapsed);
              }}
            >
              {t(collapsed ? "scripts.expand" : "scripts.collapse")}
            </Button>
          </DialogContent>
        </Dialog>
      )}
      <HeldScriptEdits
        heldEdits={heldEdits}
        hold={hold}
        unsaved={unsaved}
        retry={() => send("flush", null)}
      />
      {failure && (
        <div
          role="alert"
          className="flex items-center justify-between gap-2 text-xs text-destructive select-text"
        >
          {failure}
          <Button
            variant="ghost"
            type="button"
            size="sm"
            onClick={() => {
              setFailure(undefined);
              stop();
            }}
          >
            {t("scripts.back")}
          </Button>
        </div>
      )}
      {manage && (
        <ScriptManager
          assistantId={assistantId}
          onClose={() => onManage(false)}
          onPreventFollowups={preventFollowups}
          onShow={
            activeSource
              ? () => {
                  onManage(false);
                  void runButton("@display");
                }
              : undefined
          }
          onChange={(s) => {
            setChanges((value) => value + 1);
            setConfig((old) => {
              const base = old ?? {
                preset: source,
                enabled,
                global: Array.isArray(globalScripts) ? globalScripts : [],
              };
              if (s.source === "preset") return { ...base, preset: s.rows, enabled: s.enabled };
              if (s.source === "global") return { ...base, global: s.rows };
              return base;
            });
            const p = panel.current;
            if (p?.opened)
              void invoke(p, "refresh")
                .then(({ data }) => {
                  if (p !== panel.current) return;
                  if (data && typeof data === "object" && "trees" in data) send("reload", data);
                  else stop();
                })
                .catch((e) => {
                  if (p === panel.current) setFailure(extractErrorMessage(e, t("scripts.failed")));
                });
          }}
        />
      )}
      {html && (
        <div
          className={
            open
              ? "fixed inset-x-0 bottom-0 z-50 mx-auto flex h-[87dvh] max-w-4xl flex-col border-t bg-background shadow-lg"
              : "fixed -left-[200vw] top-0 -z-10 h-[87dvh] w-full pointer-events-none"
          }
          aria-hidden={!open}
        >
          <div className="flex justify-end">
            {stops}
            <Button type="button" size="sm" variant="ghost" onClick={closeView}>
              {t("scripts.back")}
            </Button>
          </div>
          {open && presetReceipt}
          {open && chooseTarget}
          {open && results}
          <iframe
            ref={frame}
            sandbox="allow-scripts allow-modals allow-downloads allow-forms"
            title={t("scripts.title")}
            className="min-h-0 w-full flex-1 border-none"
            srcDoc={html}
            onLoad={() => void launch()}
          />
        </div>
      )}
    </>
  );
}
