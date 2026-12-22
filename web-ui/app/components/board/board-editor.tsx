import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import {
  ArrowDown,
  ArrowLeft,
  ArrowUp,
  ChevronRight,
  Copy,
  Plus,
  RotateCcw,
  Trash2,
  Upload,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import type { BoardController } from "~/hooks/use-board";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import type { BoardPanelDto } from "~/lib/board-bridge";
import { boardStamp, boardUrl, type BoardStamp } from "~/lib/board-source";
import { copyTextToClipboard } from "~/lib/clipboard";
import api, { ApiError } from "~/services/api";

interface Field {
  id: string;
  label: string;
  text: string;
  kind: "boolean" | "number" | "text";
  max: string | null;
}

interface EditorData {
  fields: Field[];
  panels: string[];
  state: string | null;
  theme: string | null;
  images: string[];
}

type PanelForm = Pick<
  BoardPanelDto,
  "title" | "type" | "content" | "userLocked" | "dockOnly" | "tray" | "background" | "bare"
> & { dock: string };

interface EditTarget {
  action: "field" | "panel" | "state" | "theme" | "operations";
  id: string;
}

interface BoardEditorDraft {
  source: BoardStamp;
  text: string;
  panel?: PanelForm;
}

function panelForm(item?: BoardPanelDto): PanelForm {
  return {
    title: item?.title ?? "",
    type: item?.type ?? "COMPONENT",
    content: item?.content ?? '{"type":"text","text":""}',
    dock: item?.dock ?? "",
    background: !!item?.background,
    bare: !!item?.bare,
    dockOnly: !!item?.dockOnly,
    tray: !!item?.tray,
    userLocked: !!item?.userLocked,
  };
}

interface HistoryData {
  history: { id: string; time: number; source: string; elsewhere: boolean; note: string | null }[];
  runs: {
    time: number;
    duration: number;
    outcome: string;
    ops: number;
    request: string | null;
    report: string | null;
    output: string | null;
    error: string | null;
  }[];
}

function useBoardDetail<T>(controller: BoardController, section: "history" | "editor") {
  const { t } = useTranslation("board");
  const source = boardStamp(controller.board!);
  const url = boardUrl(controller.conversationId!);
  const [busy, setBusy] = React.useState(false);
  const [failure, setFailure] = React.useState("");
  const query = useQuery({
    queryKey: ["board-detail", controller.conversationId, section, source],
    queryFn: ({ signal }) => api.post<T>(url + "/" + section, source, { retry: 0, signal }),
    gcTime: 0,
    retry: false,
  });
  async function save(changes: object, done: () => void) {
    setBusy(true);
    setFailure("");
    try {
      const result = await api.post<{ name?: string }>(
        url + "/edit",
        { source, ...changes },
        { retry: 0 },
      );
      done();
      if (result.name) {
        void query.refetch();
        toast.success(t("edit.uploaded"));
      } else {
        toast.success(t("edit.saved"));
        await controller.refetch();
      }
    } catch (error) {
      if (error instanceof ApiError && error.code === 409) {
        setFailure(t("toast.sourceChanged"));
        void controller.refetch();
      } else {
        setFailure(error instanceof ApiError ? error.message : t("toast.actionFailed"));
      }
    } finally {
      setBusy(false);
    }
  }
  const notice =
    failure || query.isError ? (
      <div className="flex items-center gap-2 text-sm text-destructive" role="alert">
        <span className="min-w-0 flex-1 break-words">{failure || t("toast.actionFailed")}</span>
        <Button
          variant="outline"
          size="sm"
          onClick={() => {
            setFailure("");
            void controller.refetch();
            void query.refetch();
          }}
        >
          {t("banner.retry")}
        </Button>
      </div>
    ) : query.isPending ? (
      <div role="status">{t("edit.loading")}</div>
    ) : null;
  const changed = query.error instanceof ApiError && query.error.code === 409;
  return { data: changed ? undefined : query.data, busy, notice, source, url, save };
}

async function boardImage(file: File) {
  const image = await createImageBitmap(file);
  try {
    const canvas = document.createElement("canvas");
    const ratio = Math.min(1, 1600 / Math.max(image.width, image.height));
    canvas.width = Math.max(1, Math.round(image.width * ratio));
    canvas.height = Math.max(1, Math.round(image.height * ratio));
    canvas.getContext("2d")!.drawImage(image, 0, 0, canvas.width, canvas.height);
    for (const quality of [0.9, 0.75, 0.5, 0.32]) {
      const encoded = canvas.toDataURL("image/webp", quality);
      if (encoded.startsWith("data:image/webp;base64,") && encoded.length < 349525)
        return encoded.split(",")[1];
    }
    throw new Error();
  } finally {
    image.close();
  }
}

export function BoardEditor({ controller }: { controller: BoardController }) {
  const { t } = useTranslation("board");
  const { board, draftScope, fieldLabel } = controller;
  const { data, busy, notice, source, save, url } = useBoardDetail<EditorData>(
    controller,
    "editor",
  );
  const [edits, setEdits] = usePanelDraft<{
    target?: EditTarget;
    drafts: Map<string, BoardEditorDraft>;
  }>(`board-edits/${draftScope}`);
  const { target, drafts } = edits ?? {};
  const select = React.useCallback(
    (next?: EditTarget) => {
      setEdits((prev) =>
        next || prev?.drafts.size ? { target: next, drafts: prev?.drafts ?? new Map() } : undefined,
      );
    },
    [setEdits],
  );
  const [filter, setFilter] = React.useState("");
  const [removing, setRemoving] = React.useState<string | null>(null);
  const [uploading, setUploading] = React.useState(false);
  const fileInput = React.useRef<HTMLInputElement>(null);
  const [direct, setDirect] = React.useState(fieldLabel);

  React.useEffect(() => {
    if (!data || !direct) return;
    setDirect(null);
    const matches = data.fields.filter((field) => field.label === direct);
    if (matches.length === 1) {
      select({ action: "field", id: matches[0].id });
    } else {
      select();
      setFilter(direct);
    }
  }, [data, direct, select]);

  async function upload(file: File) {
    setUploading(true);
    try {
      await save({ action: "upload", text: await boardImage(file) }, () => {});
    } catch {
      toast.error(t("edit.badImage"));
    } finally {
      setUploading(false);
    }
  }

  function mark(key: string) {
    return drafts?.has(key) ? <span className="text-xs text-primary">{t("edit.unsaved")}</span> : null;
  }

  // Re-check the projected objects before showing any saved text, including after a role change.
  const field =
    target?.action === "field" ? data?.fields.find((item) => item.id === target.id) : undefined;
  const currentPanel =
    target?.action === "panel" && data?.panels.includes(target.id)
      ? board!.payload.panels.find((item) => item.id === target.id)
      : undefined;
  const full = source.revealHidden && data?.state != null;
  const visible = target?.action === "field"
    ? field
    : full && (target?.action !== "panel" || !target.id || currentPanel);
  if (target && data && !direct && visible) {
    const { action, id } = target;
    const key = `${action}/${id}`;
    const original: BoardEditorDraft = {
      source,
      text: action === "state" || action === "theme"
        ? data[action]!
        : action === "operations" ? "[]" : field?.text ?? "",
      panel: action === "panel" ? panelForm(currentPanel) : undefined,
    };
    const saved = drafts?.get(key);
    const draft = saved ?? original;
    const { panel } = draft;
    const conflict =
      source.pathFingerprint !== draft.source.pathFingerprint ||
      source.revisionId !== draft.source.revisionId;
    function change(next: BoardEditorDraft) {
      setEdits((prev) => ({ target, drafts: new Map(prev?.drafts).set(key, next) }));
    }
    function discard() {
      setEdits((prev) => {
        if (!prev || prev.drafts.get(key) !== saved) return prev;
        const selected = prev.target === target ? undefined : prev.target;
        const next = new Map(prev.drafts);
        next.delete(key);
        return next.size || selected ? { target: selected, drafts: next } : undefined;
      });
    }
    function updatePanel(update: Partial<PanelForm>) {
      change({ ...draft, panel: { ...panel!, ...update } });
    }
    const copy = panel ? JSON.stringify(panel, null, 2) : draft.text;
    return (
      <div className="space-y-3 px-3 pb-4 text-sm">
        <div className="sticky top-0 z-10 flex items-center gap-1 border-b bg-background py-2">
          <Button
            size="icon-sm"
            variant="ghost"
            aria-label={t("edit.back")}
            title={t("edit.back")}
            onClick={() => select()}
          >
            <ArrowLeft />
          </Button>
          <strong className="min-w-0 flex-1 truncate">{field?.label || t(`edit.${action}`)}</strong>
          <Button
            size="icon-sm"
            variant="ghost"
            aria-label={t("edit.copy")}
            onClick={() =>
              void copyTextToClipboard(copy).then(
                () => toast.success(t("toast.copied")),
                () => toast.error(t("toast.copyFailed")),
              )
            }
          >
            <Copy />
          </Button>
          <Button size="sm" variant="ghost" disabled={busy} onClick={discard}>
            {t("edit.discard")}
          </Button>
          {!conflict && (
            <Button
              size="sm"
              disabled={busy}
              onClick={() => void save({ action, id, ...draft }, discard)}
            >
              {busy ? t("labels.saving") : t("edit.save")}
            </Button>
          )}
        </div>
        {notice}
        {conflict && (
          <div className="space-y-2">
            <p role="status">{t("edit.conflict")}</p>
            <details open>
              <summary className="cursor-pointer text-xs font-medium">{t("edit.latest")}</summary>
              <pre className="max-h-48 overflow-y-auto rounded-md bg-muted p-2 text-xs break-words whitespace-pre-wrap select-text">
                {original.panel ? JSON.stringify(original.panel, null, 2) :
                  action === "operations" ? data.state : original.text || t("edit.emptyValue")}
              </pre>
            </details>
            <Button
              size="sm"
              variant="outline"
              className="h-auto max-w-full py-1.5 whitespace-normal"
              onClick={() => change({ ...draft, source })}
            >
              {t("edit.rebase")}
            </Button>
          </div>
        )}
        {panel ? (
          <>
            <div className="flex gap-2">
              <Input
                className="min-w-0 flex-1"
                value={panel.title}
                placeholder={t("edit.name")}
                aria-label={t("edit.name")}
                onChange={(e) => updatePanel({ title: e.target.value })}
              />
              <select
                className="rounded-md border bg-background px-2"
                value={panel.type}
                aria-label={t("edit.type")}
                onChange={(e) => updatePanel({ type: e.target.value })}
              >
                <option value="COMPONENT">{t("labels.component")} · JSON</option>
                <option value="FREE">{t("labels.free")} · HTML</option>
              </select>
            </div>
            <Textarea
              spellCheck={false}
              className="min-h-52 font-mono text-sm"
              value={panel.content}
              aria-label={t("edit.content")}
              onChange={(e) => updatePanel({ content: e.target.value })}
            />
            <label className="block">
              {t("edit.dock")}
              <Textarea
                spellCheck={false}
                className="mt-1 font-mono text-sm"
                value={panel.dock}
                onChange={(e) => updatePanel({ dock: e.target.value })}
              />
            </label>
            <div className="flex flex-wrap gap-x-4 gap-y-2">
              {(["userLocked", "dockOnly", "tray", "background", "bare"] as const).map((key) => (
                <label className="flex items-center gap-1.5" key={key}>
                  <input
                    type="checkbox"
                    checked={panel[key]}
                    onChange={(e) => updatePanel({ [key]: e.target.checked })}
                  />
                  {t(`edit.${key}`)}
                </label>
              ))}
            </div>
          </>
        ) : field?.kind === "boolean" && (draft.text === "true" || draft.text === "false") ? (
          <label className="flex items-center gap-2">
            <input
              type="checkbox"
              checked={draft.text === "true"}
              onChange={(e) => change({ ...draft, text: String(e.target.checked) })}
            />
            {field.label}
          </label>
        ) : field?.kind === "number" ? (
          <Input
            autoFocus
            inputMode="decimal"
            aria-label={field.label}
            value={draft.text}
            onChange={(e) => change({ ...draft, text: e.target.value })}
          />
        ) : (
          <Textarea
            autoFocus
            spellCheck={false}
            aria-label={field?.label || t(`edit.${action}`)}
            className={field ? "min-h-28" : "min-h-[54dvh] font-mono text-sm"}
            value={draft.text}
            onChange={(e) => change({ ...draft, text: e.target.value })}
          />
        )}
        <p className="text-xs text-muted-foreground">{t("edit.draft")}</p>
      </div>
    );
  }
  return (
    <div className="space-y-2 p-3 text-sm">
      {notice}
      {data && (
        <>
          {full ? (
            <div className="flex flex-wrap gap-1">
              {(["state", "theme", "operations"] as const).map((action) => (
                <Button
                  key={action}
                  size="sm"
                  variant="outline"
                  onClick={() => select({ action, id: "" })}
                >
                  {t(`edit.${action}`)}
                  {mark(`${action}/`)}
                </Button>
              ))}
            </div>
          ) : (
            <Button
              size="sm"
              variant="outline"
              className="h-auto w-full justify-start whitespace-normal text-left"
              disabled={controller.settingsBusy}
              onClick={() => void controller.setRevealHidden(true)}
            >
              {t("edit.gm")}
            </Button>
          )}
          {(filter || data.fields.length > 6) && (
            <Input
              type="search"
              value={filter}
              placeholder={t("edit.search")}
              onChange={(e) => setFilter(e.target.value)}
            />
          )}
          <div className="divide-y">
            {data.fields
              .filter((f) => f.label.toLowerCase().includes(filter.toLowerCase()))
              .map((field) => (
                <button
                  key={field.id}
                  className="flex w-full items-center gap-2 py-2 text-left hover:bg-muted"
                  onClick={() => select({ action: "field", id: field.id })}
                >
                  <span className="min-w-0 flex-1 truncate">{field.label}</span>
                  {mark(`field/${field.id}`)}
                  <span className="max-w-[50%] truncate text-muted-foreground">
                    {field.text}
                    {field.max ? " / " + field.max : ""}
                  </span>
                  <ChevronRight className="size-4" />
                </button>
              ))}
          </div>
          {full && (
            <>
              <div className="flex items-center justify-between border-t pt-2">
                <strong>{t("edit.panels")}</strong>
                <Button size="sm" variant="outline" onClick={() => select({ action: "panel", id: "" })}>
                  <Plus />
                  {t("edit.addPanel")}
                  {mark("panel/")}
                </Button>
              </div>
              {data.panels.map((id, index) => {
                const panel = board!.payload.panels.find((item) => item.id === id)!;
                return (
                  <div key={id} className="flex items-center gap-1">
                    <Button
                      className="min-w-0 flex-1 justify-start px-1"
                      variant="ghost"
                      onClick={() => select({ action: "panel", id })}
                    >
                      <span className="truncate">{panel.title || id}</span>
                      {mark(`panel/${id}`)}
                    </Button>
                    {(
                      [
                        [-1, ArrowUp, "up"],
                        [1, ArrowDown, "down"],
                      ] as const
                    ).map(([offset, Icon, key]) => (
                      <Button
                        key={String(key)}
                        size="icon-sm"
                        variant="ghost"
                        aria-label={t(`edit.${key}`)}
                        disabled={
                          busy || index + offset < 0 || index + offset >= data.panels.length
                        }
                        onClick={() =>
                          void save({ action: "move", id, index: index + offset }, () => {})
                        }
                      >
                        <Icon />
                      </Button>
                    ))}
                    <Button
                      size="icon-sm"
                      variant="ghost"
                      aria-label={t("edit.remove")}
                      disabled={busy}
                      onClick={() => setRemoving(removing === id ? null : id)}
                    >
                      <Trash2 />
                    </Button>
                    {removing === id && (
                      <Button
                        size="sm"
                        disabled={busy}
                        variant="destructive"
                        onClick={() => void save({ action: "remove", id }, () => setRemoving(null))}
                      >
                        {t("edit.remove")}
                      </Button>
                    )}
                  </div>
                );
              })}
              <div className="flex items-center justify-between border-t pt-2">
                <strong>{t("edit.images")}</strong>
                <input
                  ref={fileInput}
                  type="file"
                  hidden
                  accept="image/png,image/jpeg,image/webp,image/gif"
                  onChange={(e) => {
                    const file = e.target.files?.[0];
                    e.target.value = "";
                    if (file) void upload(file);
                  }}
                />
                <Button
                  size="sm"
                  variant="outline"
                  disabled={busy || uploading}
                  onClick={() => fileInput.current?.click()}
                >
                  <Upload />
                  {t("edit.upload")}
                </Button>
              </div>
              {data.images.map((name) => (
                <Button
                  variant="ghost"
                  className="w-full justify-start"
                  key={name}
                  onClick={() =>
                    void copyTextToClipboard("asset:" + name).then(
                      () => toast.success(t("toast.copied")),
                      () => toast.error(t("toast.copyFailed")),
                    )
                  }
                >
                  <img
                    className="size-8 object-contain"
                    alt=""
                    src={`/api/${url}/assets/${encodeURIComponent(name)}?boardId=${board!.id}`}
                  />
                  <span className="min-w-0 flex-1 truncate text-left">asset:{name}</span>
                  <Copy />
                </Button>
              ))}
            </>
          )}
        </>
      )}
    </div>
  );
}

export function BoardHistory({ controller }: { controller: BoardController }) {
  const { t, i18n } = useTranslation("board");
  const { data, busy, notice, source, save, url } = useBoardDetail<HistoryData>(
    controller,
    "history",
  );
  const [selected, setSelected] = React.useState<string | null>(null);
  const [runs, setRuns] = React.useState(false);
  const preview = useQuery({
    queryKey: ["board-revision", url, source, selected, controller.hostTheme.isDark],
    queryFn: ({ signal }) =>
      api.post<{ image: string | null; fields: string[]; truncated: boolean }>(
        url + "/revision",
        { source, action: "preview", id: selected, dark: controller.hostTheme.isDark },
        { retry: 0, signal },
      ),
    enabled: Boolean(selected),
    retry: false,
    gcTime: 0,
  });
  const date = new Intl.DateTimeFormat(i18n.language, { dateStyle: "medium", timeStyle: "medium" });
  return (
    <div className="space-y-2 p-3 text-sm">
      <div className="flex gap-1">
        <Button variant={!runs ? "secondary" : "ghost"} size="sm" onClick={() => setRuns(false)}>
          {t("edit.revisions")}
        </Button>
        <Button variant={runs ? "secondary" : "ghost"} size="sm" onClick={() => setRuns(true)}>
          {t("edit.runs")}
        </Button>
      </div>
      {notice}
      {data &&
        (runs ? (
          <>
            {!data.runs.length && <p>{t("edit.noRuns")}</p>}
            {data.runs.map((run, index) => (
              <details key={index} className="border-b py-2">
                <summary className="cursor-pointer">
                  {date.format(run.time)} · {t(`edit.${run.outcome}`, { count: run.ops })} ·{" "}
                  {run.duration} ms
                </summary>
                {source.revealHidden ? (
                  (["request", "report", "error", "output"] as const).map(
                    (key) =>
                      run[key] && (
                        <div key={key} className="pt-2">
                          <strong>{t(`edit.${key}`)}</strong>
                          <pre className="text-xs break-words whitespace-pre-wrap">{run[key]}</pre>
                        </div>
                      ),
                  )
                ) : (
                  <Button
                    size="sm"
                    variant="outline"
                    onClick={() => void controller.setRevealHidden(true)}
                  >
                    {t("edit.showRuns")}
                  </Button>
                )}
              </details>
            ))}
          </>
        ) : (
          <>
            {!data.history.length && <p>{t("edit.noHistory")}</p>}
            {data.history.map((entry) => (
              <div key={entry.id} className="border-b">
                <button
                  type="button"
                  className="flex w-full flex-wrap items-center gap-2 py-2 text-left hover:bg-muted"
                  aria-expanded={selected === entry.id}
                  onClick={() => setSelected(selected === entry.id ? null : entry.id)}
                >
                  <span className="grow">{date.format(entry.time)}</span>
                  {entry.elsewhere && (
                    <span className="text-xs text-muted-foreground">{t("edit.elsewhere")}</span>
                  )}
                  <span className="text-xs">
                    {t(`edit.${entry.source}`, { defaultValue: entry.source })}
                  </span>
                  {source.revisionId === entry.id && (
                    <span className="text-xs text-primary">{t("edit.current")}</span>
                  )}
                  <ChevronRight className="size-4" />
                </button>
                {entry.id === selected && (
                  <div className="space-y-2 pb-2">
                    {entry.note && <p className="whitespace-pre-wrap">{entry.note}</p>}
                    {preview.data ? (
                      <div className="max-h-[48dvh] overflow-y-auto rounded-md border">
                        {preview.data.image && (
                          <img
                            className="w-full"
                            alt={t("edit.revisions")}
                            src={"data:image/jpeg;base64," + preview.data.image}
                          />
                        )}
                        {preview.data.truncated && <p className="p-2">{t("edit.shortPreview")}</p>}
                        {!preview.data.image && !preview.data.fields.length && (
                          <p className="p-2">{t("empty")}</p>
                        )}
                        {preview.data.fields.length > 0 && (
                          <details open={!preview.data.image} className="p-2">
                            <summary className="cursor-pointer">{t("edit.field")}</summary>
                            <div className="break-words whitespace-pre-wrap">
                              {preview.data.fields.join("\n")}
                            </div>
                          </details>
                        )}
                      </div>
                    ) : preview.isError ? (
                      <Button size="sm" variant="outline" onClick={() => void preview.refetch()}>
                        {t("banner.retry")}
                      </Button>
                    ) : (
                      <span>{t("edit.loading")}</span>
                    )}
                    {entry.id !== source.revisionId && (
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-xs text-muted-foreground">
                          {t("edit.restoreHint")}
                        </span>
                        <Button
                          size="sm"
                          disabled={!preview.data || busy}
                          onClick={() =>
                            void save({ action: "restore", id: entry.id }, () => setSelected(null))
                          }
                        >
                          <RotateCcw />
                          {t("edit.restore")}
                        </Button>
                      </div>
                    )}
                  </div>
                )}
              </div>
            ))}
          </>
        ))}
    </div>
  );
}
