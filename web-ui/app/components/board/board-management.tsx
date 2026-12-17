import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { BookmarkPlus, Check, Download, Eye, LoaderCircle, Unlink } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import {
  BoardLibrary,
  type LibraryDraft,
  type LibraryItem,
} from "~/components/board/board-library";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import type { BoardController } from "~/hooks/use-board";
import { sanitizeDownloadFilename } from "~/lib/board-bridge";
import { boardStamp, boardUrl, type BoardStamp } from "~/lib/board-source";
import api, { ApiError } from "~/services/api";

interface Config {
  name: string;
  locked: boolean;
  persistent: boolean;
  inherited: boolean;
  writerModelId: string | null;
  stewardModelId: string | null;
  mainAware: boolean;
  backgroundMode: "HIDDEN" | "AMBIENT";
  backgroundOpacity: number;
  dockEnabled: boolean;
  dockMaxLines: number;
  dockMaxHeightDp: number;
  dockCollapseWithIme: boolean;
  revealHidden: boolean;
  reportInteractions: boolean;
  allowSend: boolean;
  instructions: string | null;
  templateId: string | null;
  ambientEnabled: boolean;
  imageGenProviderId: string | null;
  imageGenModelId: string | null;
}

interface Management {
  source: BoardStamp;
  config: Config | null;
  items: LibraryItem[];
  models: { id: string; name: string; tools: boolean }[];
  imageModels: { providerId: string; modelId: string; name: string }[];
}

type Section = "library" | "settings" | "share";
type ExportFormat = "panel" | "html" | "png" | "json" | "resources";
type SettingsDraft = { source: BoardStamp; original: Config; patch: Partial<Config> };

export interface BoardManagementDraft {
  scope: string;
  settings?: SettingsDraft;
  library?: LibraryDraft;
  template?: string;
  include?: { theme: boolean; state: boolean; guide: boolean };
  scroll: Partial<Record<Section, number>>;
}

export interface ManagementTools {
  data: Management;
  url: string;
  draft: BoardManagementDraft;
  update: (patch: Partial<BoardManagementDraft>) => void;
  run: (label: string, work: (signal: AbortSignal) => Promise<void>) => void;
  manage: (action: string, args?: object, source?: BoardStamp) => void;
  preview: (args: object, signal: AbortSignal) => Promise<Blob>;
  download: (format: ExportFormat, args?: object) => void;
  refresh: () => Promise<void>;
}

export function BoardManagement({
  controller,
  section,
}: {
  controller: BoardController;
  section: Section;
}) {
  const { board, conversationId } = controller;
  if (!conversationId && !controller.home) return null;
  const scope = JSON.stringify([conversationId ?? controller.home?.key, board?.id, board?.settings.revealHidden]);
  return (
    <ManagementContent
      key={scope}
      scope={scope}
      controller={controller}
      section={section}
      conversationId={conversationId}
    />
  );
}

function ManagementContent({
  controller,
  section,
  conversationId,
  scope,
}: {
  controller: BoardController;
  section: Section;
  conversationId: string | undefined;
  scope: string;
}) {
  const { t, i18n } = useTranslation("boardManagement");
  const { board, managementDraft } = controller;
  const queries = useQueryClient();
  const lang = i18n.language;
  const url = conversationId ? boardUrl(conversationId) : "board/library";
  const catalog = useQuery({
    queryKey: ["board-management", scope, lang],
    queryFn: ({ signal }) =>
      api.get<Management>(`${url}/management`, { searchParams: { lang }, signal }),
    gcTime: 0,
    retry: 1,
  });
  const [draft, setDraft] = React.useState<BoardManagementDraft>(() =>
    managementDraft.current?.scope === scope ? managementDraft.current : { scope, scroll: {} },
  );
  const update = (patch: Partial<BoardManagementDraft>) =>
    setDraft((prev) => ({ ...prev, ...patch }));
  const [pending, setPending] = React.useState("");
  const [error, setError] = React.useState("");
  const [notice, setNotice] = React.useState("");
  const active = React.useRef<AbortController | null>(null);
  const body = React.useRef<HTMLDivElement>(null);
  const data = catalog.data;
  const loaded = Boolean(data);

  React.useLayoutEffect(() => {
    managementDraft.current = draft;
  }, [draft, managementDraft]);

  React.useLayoutEffect(() => {
    const parent = body.current?.parentElement;
    if (!parent || !loaded) return;
    parent.scrollTop = draft.scroll[section] ?? 0;
    return () => {
      draft.scroll[section] = parent.scrollTop;
    };
  }, [draft.scroll, section, loaded]);

  React.useEffect(() => () => active.current?.abort(), []);
  const { refetch } = catalog;
  React.useEffect(() => {
    setError("");
    setNotice("");
  }, [section]);
  React.useEffect(() => {
    void refetch();
  }, [section, board?.revisionId, board?.pathFingerprint, board?.updatedAt, refetch]);

  async function refresh() {
    await Promise.all([
      refetch(),
      conversationId && controller.refetch(),
      conversationId && queries.invalidateQueries({ queryKey: ["companion", conversationId] }),
    ]);
  }

  async function run(label: string, work: (signal: AbortSignal) => Promise<void>) {
    if (active.current) return;
    const request = new AbortController();
    active.current = request;
    setPending(label);
    setError("");
    setNotice("");
    try {
      await work(request.signal);
    } catch (cause) {
      if (request.signal.aborted) return;
      if (cause instanceof ApiError && cause.code === 409) {
        setError(cause.errorCode === "BOARD_SOURCE_CHANGED" ? t("changed") : cause.message);
        await refresh();
      } else {
        setError(cause instanceof Error ? cause.message : t("failed"));
        if (cause instanceof ApiError && cause.code === 401) void refetch();
      }
    } finally {
      active.current = null;
      setPending("");
    }
  }

  if (!data) {
    return (
      <div className="flex items-center gap-2 p-4 text-sm" role="status">
        {catalog.isError ? (
          <>
            <span className="break-words">{catalog.error.message}</span>
            <Button size="sm" variant="outline" onClick={() => void refresh()}>
              {t("retry")}
            </Button>
          </>
        ) : (
          <>
            <LoaderCircle className="size-4 animate-spin" />
            {t("loading")}
          </>
        )}
      </div>
    );
  }
  const { source, config } = data;
  const current = board && boardStamp(board);
  const stale =
    source.boardId !== (current?.boardId ?? null) ||
    (current &&
      (source.revisionId !== current.revisionId ||
        source.pathFingerprint !== current.pathFingerprint ||
        source.revealHidden !== current.revealHidden));

  function manage(action: string, args: object = {}, base = source) {
    const opening = action === "switch" || action === "apply";
    const leaving = action === "switch" || action === "detach";
    const changingView =
      action === "configure" &&
      "patch" in args &&
      Object.hasOwn(args.patch as object, "revealHidden");
    const losesDraft =
      (leaving && draft.settings) || ((leaving || changingView) && controller.editorDraft.current);
    if (action === "detach") {
      const warning = losesDraft ? t("switchDraft") + "\n" : "";
      if (!window.confirm(warning + t("settings.detachConfirm", { name: config!.name }))) return;
    } else if (losesDraft && !window.confirm(t("switchDraft"))) return;
    void run(t("saving"), async (signal) => {
      const request = { source: base, action, lang, ...args };
      if (action === "switch" && controller.home) return controller.home.start(request, signal);
      const result = await api.post<{ boardId: string | null; missing: number }>(
        `${url}/manage`,
        request,
        { retry: 0, signal },
      );
      if (action === "configure") update({ settings: undefined });
      if (action === "saveTemplate") update({ template: "" });
      if (result.missing) toast.warning(t("missing", { count: result.missing }));
      else toast.success(t(`done.${action}`));
      await refresh();
      if (opening || action === "detach") {
        controller.setTool(null);
        controller.setPaneOpen(opening);
      }
    });
  }

  async function file(path: string, args: object, signal: AbortSignal) {
    const res = await fetch(`/api/${url}/${path}`, {
      method: "POST",
      credentials: "same-origin",
      headers: { "Content-Type": "application/json" },
      signal,
      body: JSON.stringify({
        source,
        lang,
        dark: controller.hostTheme.isDark,
        vars: controller.resolvedTheme.vars,
        labels: controller.labels,
        ...args,
      }),
    });
    if (!res.ok) {
      const body = await res.json().catch(() => ({}));
      throw new ApiError(body.error || `HTTP ${res.status}`, res.status, body.errorCode);
    }
    return res;
  }

  function download(format: ExportFormat, args: object = {}) {
    void run(t("preparing"), async (signal) => {
      const res = await file("export", { format, ...args }, signal);
      const blob = await res.blob();
      const anchor = document.createElement("a");
      const name = format === "resources" ? t("resources") : config!.name;
      const extension = format === "png" || format === "html" ? format : "json";
      anchor.download = sanitizeDownloadFilename(name, extension).replace(
        /\.json$/,
        ".rkboard.json",
      );
      anchor.href = URL.createObjectURL(
        format === "html" ? blob.slice(0, blob.size, "application/octet-stream") : blob,
      );
      document.body.appendChild(anchor);
      anchor.click();
      anchor.remove();
      setTimeout(() => URL.revokeObjectURL(anchor.href), 30_000);
      const missing = Number(res.headers.get("X-Board-Missing"));
      const omitted = Number(res.headers.get("X-Board-Omitted"));
      const warnings = [
        missing && t("missing", { count: missing }),
        omitted && t("omitted", { count: omitted }),
        res.headers.get("X-Board-Truncated") === "true" && t("truncated"),
      ]
        .filter(Boolean)
        .join(" ");
      if (warnings) setNotice(warnings);
      else toast.success(t("downloaded"));
    });
  }

  const tools: ManagementTools = {
    data,
    url,
    draft,
    update,
    run,
    manage,
    refresh,
    download,
    preview: async (args, signal) => (await file("preview", args, signal)).blob(),
  };
  const message =
    error || (stale && !catalog.isFetching ? t("changed") : "") || catalog.error?.message;
  return (
    <div ref={body} className="min-w-0 px-3 pb-3 text-sm [overflow-wrap:anywhere]">
      {(pending || message || notice) && (
        <div
          className="sticky top-0 z-10 flex items-center gap-2 border-b bg-background py-2"
          role={message ? "alert" : "status"}
        >
          {pending ? (
            <>
              <LoaderCircle className="size-4 animate-spin" />
              {pending}
            </>
          ) : (
            <>
              <span className={message ? "text-destructive" : "text-muted-foreground"}>
                {message || notice}
              </span>
              {message && (
                <Button
                  size="sm"
                  variant="outline"
                  onClick={() => {
                    setError("");
                    void refresh();
                  }}
                >
                  {t("refresh")}
                </Button>
              )}
            </>
          )}
        </div>
      )}
      <fieldset disabled={Boolean(pending || stale)} className="min-w-0">
        {section === "library" ? (
          <BoardLibrary {...tools} />
        ) : config && !stale ? (
          section === "settings" ? (
            <BoardSettings {...tools} />
          ) : (
            <BoardShare {...tools} panels={controller.panels} />
          )
        ) : null}
      </fieldset>
    </div>
  );
}

const selectClass =
  "h-9 w-full min-w-0 truncate rounded-md border border-input bg-background px-2 text-sm";

function BoardSettings({ data, draft, update, manage }: ManagementTools) {
  const { t } = useTranslation("boardManagement");
  const saved = data.config!;
  const original = draft.settings?.original ?? saved;
  const config = { ...saved, ...draft.settings?.patch };
  const source = draft.settings?.source ?? data.source;
  const modified = (Object.keys(draft.settings?.patch ?? {}) as (keyof Config)[]).filter(
    (key) => original[key] !== saved[key],
  );
  const stale =
    source.pathFingerprint !== data.source.pathFingerprint ||
    source.revisionId !== data.source.revisionId ||
    modified.length > 0;
  const change = (values: Partial<Config>) => {
    const patch = { ...draft.settings?.patch, ...values };
    for (const key of Object.keys(values) as (keyof Config)[]) {
      if (patch[key] === original[key]) delete patch[key];
    }
    if ("imageGenModelId" in patch || "imageGenProviderId" in patch) {
      const next = { ...config, ...values };
      patch.imageGenProviderId = next.imageGenProviderId;
      patch.imageGenModelId = next.imageGenModelId;
    }
    update({ settings: Object.keys(patch).length ? { original, patch, source } : undefined });
  };
  function toggle(
    field:
      | "locked"
      | "mainAware"
      | "allowSend"
      | "dockEnabled"
      | "dockCollapseWithIme"
      | "revealHidden"
      | "ambientEnabled"
      | "persistent",
  ) {
    return (
      <label className="flex min-h-9 items-center justify-between gap-3">
        {t(`settings.${field}`)}
        <Switch checked={config[field]} onCheckedChange={(value) => change({ [field]: value })} />
      </label>
    );
  }
  function models(field: "stewardModelId" | "writerModelId") {
    const options = field === "stewardModelId" ? data.models.filter((m) => m.tools) : data.models;
    const id = config[field];
    return (
      <label className="grid min-w-0 gap-1">
        {t(`settings.${field}`)}
        <select
          className={selectClass}
          value={id ?? ""}
          onChange={(e) => change({ [field]: e.target.value || null })}
        >
          <option value="">{t("settings.follow")}</option>
          {id && !options.some((m) => m.id === id) && (
            <option disabled value={id}>
              {t("settings.unavailable", { id })}
            </option>
          )}
          {options.map((m) => (
            <option value={m.id} key={m.id}>
              {m.name}
            </option>
          ))}
        </select>
        {options.some((m) => m.id === id && !m.tools) && (
          <span className="text-muted-foreground">{t("settings.noTools")}</span>
        )}
      </label>
    );
  }
  const imageIndex = data.imageModels.findIndex(
    (m) => m.providerId === config.imageGenProviderId && m.modelId === config.imageGenModelId,
  );
  const imageMissing = imageIndex < 0 && (config.imageGenModelId || config.imageGenProviderId);
  return (
    <div className="divide-y">
      <div className="space-y-2 py-3">
        <label className="grid gap-1">
          {t("settings.name")}
          <Input value={config.name} onChange={(e) => change({ name: e.target.value })} />
        </label>
        <p className="text-muted-foreground">
          {t(
            config.inherited
              ? "settings.inherited"
              : saved.persistent
                ? "settings.shared"
                : "settings.single",
          )}
        </p>
        {!saved.persistent && toggle("persistent")}
        {toggle("locked")}
        {toggle("revealHidden")}
        <p className="text-muted-foreground">{t("settings.revealNote")}</p>
      </div>
      <div className="py-3">
        <h3 className="mb-1 font-medium">{t("settings.behavior")}</h3>
        {toggle("mainAware")}
        {toggle("allowSend")}
      </div>
      <div className="grid gap-2 py-3">
        <h3 className="font-medium">{t("settings.models")}</h3>
        {models("writerModelId")}
        {models("stewardModelId")}
        <label className="grid min-w-0 gap-1">
          {t("settings.imageModel")}
          <select
            className={selectClass}
            value={imageMissing ? -2 : imageIndex}
            onChange={(e) => {
              const m = data.imageModels[Number(e.target.value)];
              change({
                imageGenModelId: m?.modelId ?? null,
                imageGenProviderId: m?.providerId ?? null,
              });
            }}
          >
            <option value={-1}>{t("settings.auto")}</option>
            {imageMissing && (
              <option disabled value={-2}>
                {t("settings.unavailable", { id: imageMissing })}
              </option>
            )}
            {data.imageModels.map((m, i) => (
              <option value={i} key={i}>
                {m.name}
              </option>
            ))}
          </select>
        </label>
        {saved.instructions !== null ? (
          <label className="grid gap-1">
            {t("settings.instructions")}
            <Textarea
              className="max-h-52"
              value={config.instructions ?? ""}
              onChange={(e) => change({ instructions: e.target.value })}
            />
          </label>
        ) : (
          <p className="text-muted-foreground">{t("settings.private")}</p>
        )}
      </div>
      <div className="py-3">
        <h3 className="mb-1 font-medium">{t("settings.display")}</h3>
        {toggle("dockEnabled")}
        {config.dockEnabled && (
          <>
            {toggle("dockCollapseWithIme")}
            <label className="flex min-h-10 items-center justify-between gap-3">
              {t("settings.dockLines")}
              <select
                className={selectClass + " w-auto"}
                value={config.dockMaxLines}
                onChange={(e) => change({ dockMaxLines: Number(e.target.value) })}
              >
                <option value={0}>{t("settings.auto")}</option>
                {[1, 2, 3].map((n) => (
                  <option key={n}>{n}</option>
                ))}
              </select>
            </label>
            <label className="flex min-h-10 flex-wrap items-center justify-between gap-2">
              {t("settings.height", { value: config.dockMaxHeightDp })}
              <input
                type="range"
                min={26}
                max={220}
                value={config.dockMaxHeightDp}
                className="min-w-0 accent-primary"
                onChange={(e) => change({ dockMaxHeightDp: Number(e.target.value) })}
              />
            </label>
          </>
        )}
        {toggle("ambientEnabled")}
        <label className="flex min-h-9 items-center justify-between gap-3">
          {t("settings.background")}
          <Switch
            checked={config.backgroundMode === "AMBIENT"}
            onCheckedChange={(on) => change({ backgroundMode: on ? "AMBIENT" : "HIDDEN" })}
          />
        </label>
        {config.backgroundMode === "AMBIENT" && (
          <label className="flex min-h-10 flex-wrap items-center justify-between gap-2">
            {t("settings.opacity", { value: Math.round(config.backgroundOpacity * 100) })}
            <input
              type="range"
              min={5}
              max={100}
              value={Math.round(config.backgroundOpacity * 100)}
              className="min-w-0 accent-primary"
              onChange={(e) => change({ backgroundOpacity: Number(e.target.value) / 100 })}
            />
          </label>
        )}
      </div>
      {!saved.inherited && (
        <div className="py-2">
          <Button variant="ghost" size="sm" onClick={() => manage("detach")}>
            <Unlink />
            {t("settings.detach")}
          </Button>
        </div>
      )}
      {draft.settings && (
        <div className="sticky bottom-0 space-y-2 bg-background py-2">
          {stale && (
            <div className="flex flex-wrap items-center justify-between gap-1">
              <p className="text-destructive">{t("changed")}</p>
              <Button
                size="sm"
                variant="outline"
                onClick={() => {
                  if (modified.length && !window.confirm(t("settings.rebaseConfirm"))) return;
                  update({
                    settings: {
                      source: data.source,
                      original: saved,
                      patch: draft.settings!.patch,
                    },
                  });
                }}
              >
                {t("settings.keepDraft")}
              </Button>
            </div>
          )}
          {!config.name.trim() && <p className="text-destructive">{t("settings.required")}</p>}
          <div className="flex items-center justify-end gap-2">
            <Button variant="ghost" size="sm" onClick={() => update({ settings: undefined })}>
              {t("settings.reset")}
            </Button>
            <Button
              size="sm"
              disabled={stale || !config.name.trim()}
              onClick={() => manage("configure", draft.settings, source)}
            >
              <Check />
              {t("settings.save")}
            </Button>
          </div>
        </div>
      )}
    </div>
  );
}

function BoardShare({
  data,
  draft,
  update,
  manage,
  download,
  panels,
}: ManagementTools & { panels: BoardController["panels"] }) {
  const { t } = useTranslation("boardManagement");
  const config = data.config!;
  const include = draft.include ?? { theme: true, state: true, guide: true };
  const [panelId, setPanelId] = React.useState("");
  const template = draft.template ?? config.name;
  const selected = panels.find((item) => item.id === panelId);
  return (
    <div className="divide-y">
      <div className="space-y-2 py-3">
        <h3 className="font-medium">{t("share.view")}</h3>
        {draft.settings && <p>{t("share.savedOnly")}</p>}
        <p className={config.revealHidden ? "text-destructive" : "text-muted-foreground"}>
          {t(config.revealHidden ? "share.all" : "share.player")}
        </p>
        <div className="flex flex-wrap gap-2">
          {panels.length ? (
            <>
              <Button variant="secondary" size="sm" onClick={() => download("png")}>
                <Download />
                {t("share.png")}
              </Button>
              <Button variant="secondary" size="sm" onClick={() => download("html")}>
                <Download />
                {t("share.html")}
              </Button>
            </>
          ) : (
            <p>{t("share.empty")}</p>
          )}
        </div>
        <p className="text-muted-foreground">{t("share.viewHint")}</p>
      </div>
      {config.revealHidden ? (
        <>
          <div className="space-y-2 py-3">
            <h3 className="font-medium">{t("share.editable")}</h3>
            <p className="text-muted-foreground">{t("share.editableHint")}</p>
            <select
              className={selectClass}
              aria-label={t("share.target")}
              value={panelId}
              onChange={(e) => setPanelId(e.target.value)}
            >
              <option value="">{t("share.whole")}</option>
              {panels.map((panel) => (
                <option key={panel.id} value={panel.id}>
                  {panel.title || panel.id}
                </option>
              ))}
            </select>
            {!panelId ? (
              <div className="flex flex-wrap items-center gap-x-4">
                {(["theme", "state", "guide"] as const).map((key) => (
                  <label className="flex min-h-9 items-center gap-2" key={key}>
                    <input
                      type="checkbox"
                      className="size-4 accent-primary"
                      checked={include[key]}
                      onChange={(e) => update({ include: { ...include, [key]: e.target.checked } })}
                    />
                    {t(`share.${key}`)}
                  </label>
                ))}
              </div>
            ) : (
              <p className="text-muted-foreground">{t("share.panelHint")}</p>
            )}
            <Button
              size="sm"
              disabled={Boolean(panelId && !selected)}
              onClick={() =>
                selected ? download("panel", { panelId: selected.id }) : download("json", include)
              }
            >
              <Download />
              {t("share.json")}
            </Button>
          </div>
          <div className="space-y-2 py-3">
            <h3 className="font-medium">{t("share.template")}</h3>
            <p className="text-muted-foreground">{t("share.templateHint")}</p>
            <div className="flex flex-wrap items-center gap-2">
              <Input
                className="min-w-32 flex-1"
                aria-label={t("share.templateName")}
                value={template}
                onChange={(e) => update({ template: e.target.value })}
              />
              <Button
                size="sm"
                variant="secondary"
                disabled={!template.trim()}
                onClick={() => manage("saveTemplate", { name: template.trim() })}
              >
                <BookmarkPlus />
                {t("share.saveTemplate")}
              </Button>
            </div>
          </div>
        </>
      ) : (
        <div className="space-y-2 py-3">
          <h3 className="font-medium">{t("share.editable")}</h3>
          <p className="text-muted-foreground">{t("share.gmRequired")}</p>
          {draft.settings ? (
            <p>{t("share.saveFirst")}</p>
          ) : (
            <Button
              size="sm"
              variant="outline"
              onClick={() =>
                manage("configure", { original: config, patch: { revealHidden: true } })
              }
            >
              <Eye />
              {t("share.gm")}
            </Button>
          )}
        </div>
      )}
    </div>
  );
}
