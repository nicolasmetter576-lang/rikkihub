import * as React from "react";
import {
  BookOpen,
  ChevronDown,
  ChevronRight,
  Download,
  Image,
  Plus,
  Search,
  Trash2,
  Upload,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ManagementTools } from "~/components/board/board-management";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import api from "~/services/api";

const kinds = ["board", "template", "blueprint", "preset", "skin", "icon-pack"] as const;
type Kind = (typeof kinds)[number];

export interface LibraryItem {
  kind: Kind;
  id: string;
  name: string;
  version: string;
  description: string;
  user: boolean;
  script: boolean;
  params: Record<string, unknown>;
  uses: number;
}

interface Inspection {
  name: string;
  token: string;
  presetCount: number;
  blueprintCount: number;
  skinCount: number;
  iconPackCount: number;
  assetCount: number;
  items: { kind: Kind; id: string }[];
  conflicts: { kind: Kind; id: string; existingOrigin: "BUILTIN" | "USER" }[];
  scripts: { title: string; source: string }[];
}

interface Imported {
  importedPresets: number;
  importedSkins: number;
  importedIconPacks: number;
  importedBlueprints: number;
  skippedCount: number;
  renamedIds: Record<string, string>;
}

export interface LibraryDraft {
  name?: string;
  query?: string;
  filter?: string;
  expanded?: string;
  params?: Record<string, string>;
  review?: { file: File; info: Inspection; strategy: string };
  report?: { result: Imported; keys: string[] };
  selection?: string[];
}

function itemKey({ kind, id }: Pick<LibraryItem, "kind" | "id">) {
  return `${kind}:${id}`;
}

function itemRef({ kind, id, version }: LibraryItem) {
  return { kind, id, version };
}

export function BoardLibrary({
  data,
  draft,
  update,
  manage,
  run,
  preview,
  download,
  url,
  refresh,
}: ManagementTools) {
  const { t } = useTranslation("boardManagement");
  const library = draft.library ?? {};
  const {
    name = "",
    query = "",
    filter = "",
    expanded,
    params,
    review,
    report,
    selection,
  } = library;
  const change = (patch: Partial<LibraryDraft>) => update({ library: { ...library, ...patch } });
  const fileInput = React.useRef<HTMLInputElement>(null);
  const [previewImage, setPreviewImage] = React.useState<{ key: string; url: string }>();
  React.useEffect(
    () => () => {
      if (previewImage) URL.revokeObjectURL(previewImage.url);
    },
    [previewImage],
  );
  const { items, config } = data;
  const needle = query.trim().toLowerCase();
  const selected = items.filter((item) => selection?.includes(itemKey(item)));
  const recent = report?.keys ?? [];
  const visible = items.filter(
    (item) =>
      (!filter || (filter === "mine" ? item.user : filter === item.kind)) &&
      (!needle ||
        [item.name, item.description, item.id].some((s) => s.toLowerCase().includes(needle))) &&
      (!selection ||
        (item.kind !== "template" && item.kind !== "board" && item.id !== "core-map-v1")),
  );
  const groups = [
    { kind: "imported", list: visible.filter((item) => recent.includes(itemKey(item))) },
    ...kinds.map((kind) => ({
      kind,
      list: visible.filter((item) => item.kind === kind && !recent.includes(itemKey(item))),
    })),
  ];

  function inspect(file: File) {
    run(t("import.checking"), async (signal) => {
      if (!file.size || file.size > 4 * 1024 * 1024) throw new Error(t("import.size"));
      if (!file.name.toLowerCase().endsWith(".json")) throw new Error(t("import.fileType"));
      const info = await api.postBinary<Inspection>(`${url}/inspect`, file, {
        headers: { "Content-Type": "application/json" },
        retry: 0,
        signal,
      });
      change({
        review: { file, info, strategy: "KEEP_COPY" },
        report: undefined,
        selection: undefined,
      });
    });
  }

  function importFile() {
    if (!review) return;
    const { strategy, file, info } = review;
    if (strategy === "OVERWRITE" && !window.confirm(t("import.confirmOverwrite"))) return;
    run(t("import.importing"), async (signal) => {
      const result = await api.postBinary<Imported>(`${url}/import`, file, {
        headers: { "Content-Type": "application/json" },
        searchParams: { token: info.token, strategy },
        retry: 0,
        signal,
      });
      const keys = info.items
        .filter(
          (item) =>
            strategy !== "SKIP" ||
            !info.conflicts.some((other) => itemKey(other) === itemKey(item)),
        )
        .map(({ kind, id }) => itemKey({ kind, id: result.renamedIds[id] ?? id }));
      change({
        review: undefined,
        report: { result, keys },
        query: "",
        filter: "",
        expanded: undefined,
      });
      await refresh();
    });
  }

  function row(item: LibraryItem) {
    const key = itemKey(item);
    const open = expanded === key;
    const current = item.kind === "board" && item.id === data.source.boardId;
    const canApply =
      config && (item.kind === "preset" || item.kind === "blueprint" || item.kind === "skin");
    const canSwitch = !current && item.kind !== "icon-pack";
    const versionKey = key + ":" + item.version;
    const value = params?.[versionKey];
    let values = item.params;
    let invalid = false;
    if (value !== undefined) {
      try {
        values = JSON.parse(value);
        invalid = !values || typeof values !== "object" || Array.isArray(values);
      } catch {
        invalid = true;
      }
    }
    const activate = (action: "switch" | "apply") => {
      change({ expanded: key });
      manage(action, {
        ...itemRef(item),
        params: values,
        name: action === "switch" ? name.trim() || item.name : undefined,
      });
    };
    const active = selection?.includes(key);
    const title = (
      <span className="min-w-0 flex-1">
        <span className="flex flex-wrap items-center gap-x-2 font-medium">
          {item.name}
          {current && <span className="text-xs text-primary">{t("library.current")}</span>}
          {item.script && <span className="text-xs text-destructive">{t("library.script")}</span>}
          {item.user && item.kind !== "board" && (
            <span className="text-xs text-muted-foreground">{t("library.mine")}</span>
          )}
        </span>
        {item.description && (
          <span
            className={open ? "block text-muted-foreground" : "line-clamp-2 text-muted-foreground"}
          >
            {item.description}
          </span>
        )}
        {item.uses > 0 && (
          <span className="block text-xs text-muted-foreground">
            {t("library.uses", { count: item.uses })}
          </span>
        )}
      </span>
    );
    if (selection) {
      return (
        <label key={key} className="flex cursor-pointer items-center gap-3 py-2">
          <input
            type="checkbox"
            className="size-4 accent-primary"
            checked={active}
            onChange={() =>
              change({
                selection: active ? selection.filter((id) => id !== key) : [...selection, key],
              })
            }
          />
          {title}
        </label>
      );
    }
    return (
      <div key={key} className="py-1.5" data-board-kind={item.kind} data-board-item={item.id}>
        <div className="flex items-center gap-2">
          <button
            type="button"
            className="flex min-h-9 min-w-0 flex-1 items-center gap-1.5 text-start"
            aria-expanded={open}
            onClick={() => change({ expanded: open ? undefined : key })}
          >
            {open ? (
              <ChevronDown className="size-4 shrink-0" />
            ) : (
              <ChevronRight className="size-4 shrink-0" />
            )}
            {title}
          </button>
          {canApply ? (
            <Button
              size="sm"
              variant="secondary"
              disabled={invalid}
              onClick={() => activate("apply")}
            >
              {t(item.kind === "skin" ? "library.useSkin" : "library.add")}
            </Button>
          ) : canSwitch ? (
            <Button
              size="sm"
              variant="secondary"
              disabled={invalid}
              onClick={() => activate("switch")}
            >
              {t(item.kind === "board" ? "library.attach" : "library.create")}
            </Button>
          ) : null}
        </div>
        {open && (
          <div className="space-y-2 py-1 ps-5">
            <p className="select-text text-xs text-muted-foreground">{item.id}</p>
            {item.kind === "preset" && (
              <div className="grid gap-1">
                <span className="flex items-center justify-between">
                  {t("library.params")}
                  {value !== undefined && (
                    <Button
                      size="xs"
                      variant="ghost"
                      onClick={() => {
                        const next = { ...params };
                        delete next[versionKey];
                        change({ params: next });
                      }}
                    >
                      {t("library.reset")}
                    </Button>
                  )}
                </span>
                <Textarea
                  aria-label={t("library.params")}
                  spellCheck={false}
                  aria-invalid={invalid}
                  className="max-h-56 resize-y font-mono text-sm"
                  value={value ?? JSON.stringify(item.params, null, 2)}
                  onChange={(e) => change({ params: { ...params, [versionKey]: e.target.value } })}
                />
                {invalid && (
                  <span role="alert" className="text-destructive">
                    {t("library.invalid")}
                  </span>
                )}
              </div>
            )}
            <div className="flex flex-wrap items-center gap-2">
              <Button
                size="sm"
                variant="outline"
                onClick={() => {
                  if (previewImage?.key === versionKey) {
                    setPreviewImage(undefined);
                    return;
                  }
                  run(t("library.previewing"), async (signal) => {
                    const blob = await preview({ ...itemRef(item), params: item.params }, signal);
                    if (!signal.aborted)
                      setPreviewImage({ key: versionKey, url: URL.createObjectURL(blob) });
                  });
                }}
              >
                <Image />
                {t(
                  previewImage?.key === versionKey
                    ? "library.hide"
                    : item.kind === "preset"
                      ? "library.sample"
                      : "library.preview",
                )}
              </Button>
              {canApply && (
                <Button
                  size="sm"
                  variant="secondary"
                  disabled={invalid}
                  onClick={() => activate("switch")}
                >
                  {t("library.asNew")}
                </Button>
              )}
              {item.user && item.uses === 0 && !current && (
                <Button
                  size="sm"
                  variant="ghost"
                  className="ms-auto text-destructive"
                  onClick={() => {
                    if (window.confirm(t("library.deleteConfirm", { name: item.name })))
                      manage("delete", itemRef(item));
                  }}
                >
                  <Trash2 />
                  {t("library.delete")}
                </Button>
              )}
            </div>
            {previewImage?.key === versionKey && (
              <img
                className="mx-auto max-h-[45dvh] max-w-full rounded-md object-contain"
                alt={t("library.previewOf", { name: item.name })}
                src={previewImage.url}
              />
            )}
          </div>
        )}
      </div>
    );
  }

  return (
    <div className="space-y-2 pt-3">
      {!selection && !review && (
        <div className="flex flex-wrap items-center gap-2">
          <Input
            className="min-w-32 flex-1"
            aria-label={t("library.name")}
            placeholder={t("library.name")}
            value={name}
            onChange={(e) => change({ name: e.target.value })}
          />
          <Button size="sm" onClick={() => manage("switch", { kind: "blank", name: name.trim() })}>
            <Plus />
            {t("library.blank")}
          </Button>
          <Button size="sm" variant="outline" onClick={() => fileInput.current?.click()}>
            <Upload />
            {t("import.choose")}
          </Button>
          <input
            type="file"
            hidden
            accept=".json,application/json"
            ref={fileInput}
            onChange={(e) => {
              const file = e.target.files?.[0];
              e.target.value = "";
              if (file) inspect(file);
            }}
          />
        </div>
      )}
      {review ? (
        <div className="space-y-2">
          <h3 className="font-medium">{review.info.name}</h3>
          <p className="text-muted-foreground">{t("import.summary", { ...review.info })}</p>
          <p>{t("import.destination")}</p>
          {review.info.scripts.length > 0 && (
            <div className="space-y-1">
              <p className="text-destructive">
                {t("import.scripts", { count: review.info.scripts.length })}
              </p>
              {review.info.scripts.map((script, i) => (
                <details key={i}>
                  <summary className="cursor-pointer">{script.title}</summary>
                  <pre className="max-h-48 overflow-auto rounded-md bg-muted p-2 text-xs whitespace-pre-wrap">
                    {script.source}
                  </pre>
                </details>
              ))}
            </div>
          )}
          {review.info.conflicts.length > 0 && (
            <label className="grid gap-1">
              {t("import.conflicts", { count: review.info.conflicts.length })}
              <span className="max-h-32 overflow-auto text-muted-foreground">
                {review.info.conflicts.map((it) => (
                  <span className="block" key={itemKey(it)}>
                    {t(`kind.${it.kind}`)} · {it.id}{" "}
                    {it.existingOrigin === "BUILTIN" && t("import.builtin")}
                  </span>
                ))}
              </span>
              <select
                className="h-9 rounded-md border bg-background px-2"
                value={review.strategy}
                onChange={(e) => change({ review: { ...review, strategy: e.target.value } })}
              >
                <option value="KEEP_COPY">{t("import.copy")}</option>
                <option value="SKIP">{t("import.skip")}</option>
                {review.info.conflicts.every((c) => c.existingOrigin === "USER") && (
                  <option value="OVERWRITE">{t("import.overwrite")}</option>
                )}
              </select>
            </label>
          )}
          <div className="sticky bottom-0 flex flex-wrap justify-end gap-2 bg-background py-2">
            <Button
              variant="ghost"
              size="sm"
              className="me-auto"
              onClick={() => inspect(review.file)}
            >
              {t("import.recheck")}
            </Button>
            <Button variant="ghost" size="sm" onClick={() => change({ review: undefined })}>
              {t("cancel")}
            </Button>
            <Button size="sm" onClick={importFile}>
              <BookOpen />
              {t("import.confirm")}
            </Button>
          </div>
        </div>
      ) : (
        <>
          {report && (
            <div className="flex items-start gap-2 border-b pb-2" role="status">
              <div className="flex-1">
                <p>{t("import.complete", { ...report.result })}</p>
                {Object.entries(report.result.renamedIds).map(([oldId, newId]) => (
                  <p key={oldId} className="text-muted-foreground">
                    {oldId} → {newId}
                  </p>
                ))}
              </div>
              <Button
                size="icon-sm"
                variant="ghost"
                aria-label={t("dismiss")}
                onClick={() => change({ report: undefined })}
              >
                <X />
              </Button>
            </div>
          )}
          <p className="text-muted-foreground">
            {t(selection ? "library.selectHint" : config ? "library.switchHint" : "library.start")}
          </p>
          <div className="flex flex-wrap items-center gap-2">
            <label className="relative min-w-32 flex-1">
              <Search className="pointer-events-none absolute start-2 top-2.5 size-4 text-muted-foreground" />
              <Input
                type="search"
                className="ps-8"
                placeholder={t("library.search")}
                aria-label={t("library.search")}
                value={query}
                onChange={(e) => change({ query: e.target.value })}
              />
            </label>
            <select
              aria-label={t("library.filter")}
              value={filter}
              onChange={(e) => change({ filter: e.target.value })}
              className="h-9 max-w-full truncate rounded-md border bg-background px-2 text-sm"
            >
              <option value="">{t("library.all")}</option>
              <option value="mine">{t("library.mine")}</option>
              {kinds
                .filter((kind) => !selection || (kind !== "board" && kind !== "template"))
                .map((kind) => (
                  <option key={kind} value={kind}>
                    {t(`kind.${kind}`)}
                  </option>
                ))}
            </select>
            {!selection && (
              <Button
                size="sm"
                variant="ghost"
                onClick={() => change({ selection: [], filter: "" })}
              >
                <Download />
                {t("library.bundle")}
              </Button>
            )}
          </div>
          {groups.map(
            ({ kind, list }) =>
              list.length > 0 && (
                <section key={kind}>
                  <h3 className="pt-1 text-sm font-medium text-primary">
                    {t(`kind.${kind}`)} · {list.length}
                  </h3>
                  <div className="divide-y">{list.map(row)}</div>
                </section>
              ),
          )}
          {!visible.length && (
            <p role="status" className="py-3 text-muted-foreground">
              {t("library.empty")}
            </p>
          )}
          {selection && (
            <div className="sticky bottom-0 flex flex-wrap justify-end gap-2 border-t bg-background py-2">
              <Button size="sm" variant="ghost" onClick={() => change({ selection: undefined })}>
                {t("cancel")}
              </Button>
              <Button
                size="sm"
                disabled={!selected.length}
                onClick={() => download("resources", { items: selected.map(itemRef) })}
              >
                <Download />
                {t("library.export", { count: selected.length })}
              </Button>
            </div>
          )}
        </>
      )}
    </div>
  );
}
