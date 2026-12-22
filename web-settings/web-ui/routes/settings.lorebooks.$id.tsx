import * as React from "react";

import { ArrowLeft, ChevronDown, ChevronUp, Download, Plus, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link, useNavigate, useParams } from "react-router";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuTrigger } from "~/components/ui/dropdown-menu";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";
import { ConfirmDeleteDialog, reportSettingsError, SettingsReadStatus } from "@overlay/components/settings/settings-ui";
import { CommitInput } from "@overlay/components/settings/commit-fields";
import { WorldInfoEntryEditor } from "@overlay/components/tavern/world-info-entry-editor";
import { exportBook } from "@overlay/components/tavern/lorebooks-panel";
import { queueSetting, useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import { useSettingsRead } from "@overlay/hooks/use-settings-read";
import { diffObjects, entryMatchesQuery, entryTitle, formatKeyList } from "@overlay/lib/tavern";
import type { EntryResult, Lorebook, LorebookSummary, WorldInfoEntry } from "@overlay/types/tavern";

const PAGE_SIZE = 100;

type Edit = { uid: number | "book"; field: string; value: unknown; failed?: boolean };

function patchesByTarget(edits: Edit[]) {
  const patches = new Map<Edit["uid"], Record<string, unknown>>();
  for (const { uid, field, value } of edits) {
    const patch = patches.get(uid) ?? {};
    patch[field] = value;
    patches.set(uid, patch);
  }
  return patches;
}

export default function SettingsLorebookPage() {
  const { id = "" } = useParams();
  return <LorebookPage key={id} id={id} />;
}

function LorebookPage({ id }: { id: string }) {
  const { t } = useTranslation("tavern");
  const navigate = useNavigate();
  const path = `lorebooks/${id}`;
  const { config, setConfig, error, retry } = useSettingsRead(path, () => api.get<Lorebook>(path));
  const remoteRev = useSettingsStore((state) => state.settings?.lorebooks?.find((book) => book.id === id)?.rev);
  const [edits, setEdits] = useSettingsDraft<Edit[]>(`${path}:edits`, []);
  const [query, setQuery] = useSettingsDraft(`${path}:query`, "");
  const [limit, setLimit] = useSettingsDraft(`${path}:limit`, PAGE_SIZE);
  const [open, setOpen] = React.useState<ReadonlySet<number>>(new Set());
  const [added, setAdded] = React.useState<number | null>(null);
  const addButton = React.useRef<HTMLButtonElement>(null);
  const [deleteBook, setDeleteBook] = React.useState(false);
  const [deletingEntry, setDeletingEntry] = React.useState<WorldInfoEntry | null>(null);
  const [busy, setBusy] = React.useState(false);
  const [adding, setAdding] = React.useState(false);
  const addingRef = React.useRef(false);

  // The settings event carries a fingerprint, not the entries. Only a new event can prompt a refresh.
  const previousRev = React.useRef(remoteRev);
  React.useEffect(() => {
    if (previousRev.current === remoteRev) return;
    previousRev.current = remoteRev;
    if (remoteRev !== undefined && config && config.rev !== remoteRev) void retry();
  }, [remoteRev, config, retry]);

  const book = React.useMemo(() => {
    if (!config || !edits.length) return config;
    const patches = patchesByTarget(edits);
    return {
      ...config,
      ...patches.get("book"),
      entries: config.entries.map((entry) => {
        const patch = patches.get(entry.uid);
        return patch ? { ...entry, ...patch } : entry;
      }),
    };
  }, [config, edits]);
  const shown = React.useMemo(() => book?.entries.filter((entry) => entryMatchesQuery(entry, query)) ?? [], [book, query]);

  const back = (
    <Button variant="ghost" size="sm" asChild>
      <Link to="/settings/extensions?tab=lorebook">
        <ArrowLeft className="size-4" />
        {t("worldinfo.backToBooks")}
      </Link>
    </Button>
  );
  const readStatus = error instanceof ApiError && error.code === 404 ? (
    <div role="alert" className="flex items-center gap-2 text-sm text-muted-foreground">
      {t("worldinfo.bookNotFound")}
      <Button variant="outline" size="sm" onClick={() => void retry()}>{t("common.retry")}</Button>
    </div>
  ) : <SettingsReadStatus error={error} retry={retry} stale={!!config} />;
  if (!book) return <div className="space-y-3">{back}{readStatus}</div>;

  const { entries } = book;
  const failed = patchesByTarget(edits.filter((edit) => edit.failed));
  const toggleOpen = (uid: number) => {
    if (added === uid) {
      setAdded(null);
      addButton.current?.focus();
      return;
    }
    setOpen((current) => {
      const next = new Set(current);
      if (!next.delete(uid)) next.add(uid);
      return next;
    });
  };

  // Keep pending fields separate from the last read so refreshes and earlier replies cannot erase a draft.
  const save = (uid: Edit["uid"], patch: Record<string, unknown>) => {
    const changes: Edit[] = Object.entries(patch).map(([field, value]) => ({ uid, field, value }));
    setEdits((current) => [
      ...current.filter((item) => item.uid !== uid || !(item.field in patch)),
      ...changes,
    ]);
    void queueSetting(path, async () => {
      if (uid === "book") {
        const summary = await api.put<LorebookSummary>(path, patch);
        setConfig((current) => current && { ...current, ...summary });
      } else {
        const { entry, rev } = await api.put<EntryResult>(`${path}/entries/${uid}`, patch);
        setConfig((current) => current && {
          ...current, rev, entries: current.entries.map((item) => item.uid === uid ? entry : item),
        });
      }
      setEdits((current) => current.filter((item) => !changes.includes(item)));
    }).catch((reason: unknown) => {
      setEdits((current) => current.map((item) => changes.includes(item) ? { ...item, failed: true } : item));
      reportSettingsError(reason, t("common.saveFailed"));
    });
  };

  const updateEntry = (entry: WorldInfoEntry, transform: (entry: WorldInfoEntry) => WorldInfoEntry) => {
    const patch = diffObjects(entry, transform(entry));
    if (Object.keys(patch).length) save(entry.uid, patch);
  };

  const addEntry = async () => {
    if (addingRef.current) return;
    addingRef.current = true;
    setAdding(true);
    try {
      const { entry, rev } = await queueSetting(path, () => api.post<EntryResult>(`${path}/entries`, {}));
      setConfig((current) => {
        if (!current || current.entries.some((item) => item.uid === entry.uid)) return current;
        return { ...current, rev, entryCount: current.entryCount + 1, entries: [...current.entries, entry] };
      });
      setAdded(entry.uid);
    } catch (reason) {
      reportSettingsError(reason, t("common.createFailed"));
    } finally {
      addingRef.current = false;
      setAdding(false);
    }
  };

  const removeEntry = async ({ uid }: WorldInfoEntry) => {
    try {
      const { rev } = await queueSetting(path, () => api.delete<{ rev: string }>(`${path}/entries/${uid}`));
      setConfig((current) => {
        if (!current) return current;
        const remaining = current.entries.filter((item) => item.uid !== uid);
        return { ...current, rev, entryCount: remaining.length, entries: remaining };
      });
      setEdits((current) => current.filter((item) => item.uid !== uid));
      if (added === uid) setAdded(null);
      setOpen((current) => {
        const next = new Set(current);
        next.delete(uid);
        return next;
      });
      setDeletingEntry(null);
    } catch (reason) {
      reportSettingsError(reason, t("common.deleteFailed"));
    }
  };

  const filtered = query.trim() !== "";
  const setAllEnabled = async (enabled: boolean) => {
    const matching = filtered ? new Set(shown.map((entry) => entry.uid)) : null;
    try {
      const { rev } = await queueSetting(path, () => api.put<{ rev: string }>(
        `${path}/entries`, matching ? { enabled, uids: [...matching] } : { enabled },
      ));
      setConfig((current) => current && {
        ...current, rev,
        entries: current.entries.map((entry) =>
          matching === null || matching.has(entry.uid) ? { ...entry, disable: !enabled } : entry),
      });
      setEdits((current) => current.filter((item) =>
        !item.failed || item.field !== "disable" || item.uid === "book" || (matching && !matching.has(item.uid)),
      ));
    } catch (reason) {
      reportSettingsError(reason, t("common.saveFailed"));
    }
  };

  const pinned = added === null ? undefined : entries.find((entry) => entry.uid === added);
  const results = pinned ? shown.filter((entry) => entry.uid !== pinned.uid) : shown;
  const visible = results.slice(0, limit);
  const remaining = results.length - visible.length;
  const rows = pinned ? [pinned, ...visible] : visible;
  return (
    <div className="space-y-3">
      <h1 className="sr-only">{book.name || t("worldinfo.unnamedBook")}</h1>
      <div className="flex flex-wrap items-center justify-between gap-1">
        {back}
        <DropdownMenu>
          <DropdownMenuTrigger asChild>
            <Button type="button" variant="ghost" size="sm">
              <Download />{t("worldinfo.exportFormat")}<ChevronDown />
            </Button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            <DropdownMenuItem onSelect={() => void exportBook(book, "st", t)}>{t("worldinfo.exportTavern")}</DropdownMenuItem>
            <DropdownMenuItem onSelect={() => void exportBook(book, "native", t)}>{t("worldinfo.exportNative")}</DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      </div>
      {readStatus}
      {failed.size > 0 && (
        <div role="alert" className="flex flex-wrap items-center gap-2 text-sm">
          {t("common.unsaved")}
          <Button type="button" variant="outline" size="sm" onClick={() => failed.forEach((patch, uid) => save(uid, patch))}>
            {t("common.retry")}
          </Button>
        </div>
      )}
      <div className="flex items-center gap-3">
        <CommitInput aria-label={t("worldinfo.bookName")} placeholder={t("worldinfo.bookName")}
          className="min-w-0 flex-1 font-medium" value={book.name} onCommit={(name) => save("book", { name })} />
        <label className="flex shrink-0 cursor-pointer items-center gap-2 text-sm">
          {t("common.enabled")}
          <Switch checked={book.enabled} aria-label={`${t("common.enabled")} ${book.name || t("worldinfo.unnamedBook")}`}
            onCheckedChange={(enabled) => save("book", { enabled })} />
        </label>
      </div>
      <details className="text-sm">
        <summary className="cursor-pointer truncate text-muted-foreground">
          {t("worldinfo.bookDescription")}{book.description && ` · ${book.description}`}
        </summary>
        <CommitInput className="mt-2" aria-label={t("worldinfo.bookDescription")} value={book.description}
          onCommit={(description) => save("book", { description })} />
      </details>
      <div className="flex items-center gap-2">
        <Input
          type="search"
          className="min-w-0 flex-1"
          placeholder={t("worldinfo.search")}
          aria-label={t("worldinfo.search")}
          value={query}
          onChange={(event) => {
            setQuery(event.target.value);
            setLimit(PAGE_SIZE);
            setAdded(null);
          }}
        />
        <Button ref={addButton} type="button" size="sm" disabled={adding} onClick={() => void addEntry()}>
          <Plus />{t("worldinfo.addEntry")}
        </Button>
      </div>
      <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
        <span role="status" className="mr-auto text-sm text-muted-foreground tabular-nums">
          {filtered ? t("worldinfo.matches", { matched: shown.length, total: entries.length })
            : t("worldinfo.entriesCount", { p1: entries.length })}
        </span>
        {shown.length > 0 && (
          <div className="flex max-w-full flex-wrap gap-1">
            <Button type="button" size="sm" variant="outline" onClick={() => void setAllEnabled(true)}>
              {filtered ? t("worldinfo.enableMatches", { count: shown.length }) : t("worldinfo.enableAll")}
            </Button>
            <Button type="button" size="sm" variant="outline" onClick={() => void setAllEnabled(false)}>
              {filtered ? t("worldinfo.disableMatches", { count: shown.length }) : t("worldinfo.disableAll")}
            </Button>
          </div>
        )}
      </div>
      {rows.length > 0 ? (
        <ul className="space-y-2">
          {rows.map((entry) => (
            <EntryRow
              key={entry.uid}
              entry={entry}
              added={added === entry.uid}
              expanded={added === entry.uid || open.has(entry.uid)}
              onToggle={() => toggleOpen(entry.uid)}
              onChange={(transform) => updateEntry(entry, transform)}
              onDelete={() => setDeletingEntry(entry)}
            />
          ))}
        </ul>
      ) : (
        <p className="py-6 text-center text-sm text-muted-foreground">
          {entries.length === 0 ? t("worldinfo.emptyEntries") : t("worldinfo.noMatch")}
        </p>
      )}
      {remaining > 0 && (
        <Button type="button" variant="outline" onClick={() => setLimit((current) => current + PAGE_SIZE)}>
          {t("worldinfo.showMore", { p1: Math.min(PAGE_SIZE, remaining), p2: remaining })}
        </Button>
      )}
      <div className="pt-3">
        <Button type="button" size="sm" variant="ghost" className="text-destructive hover:text-destructive"
          onClick={() => setDeleteBook(true)}>
          <Trash2 />{t("worldinfo.deleteBook")}
        </Button>
      </div>

      <ConfirmDeleteDialog
        open={deleteBook}
        onOpenChange={setDeleteBook}
        title={t("worldinfo.deleteBookTitle")}
        description={t("worldinfo.deleteBookMessage", { p1: book.name || t("worldinfo.unnamedBook") })}
        loading={busy}
        onConfirm={async () => {
          setBusy(true);
          try {
            await queueSetting(path, () => api.delete(path));
            setEdits([]);
            toast.success(t("common.deleted"));
            void navigate("/settings/extensions?tab=lorebook");
          } catch (reason) {
            reportSettingsError(reason, t("common.deleteFailed"));
          } finally {
            setBusy(false);
          }
        }}
      />
      <ConfirmDeleteDialog
        open={deletingEntry !== null}
        onOpenChange={(next) => {
          if (!next) setDeletingEntry(null);
        }}
        title={t("worldinfo.deleteEntryTitle")}
        description={t("worldinfo.deleteEntryMessage", { p1: deletingEntry ? entryTitle(deletingEntry) || `#${deletingEntry.uid}` : "" })}
        loading={busy}
        onConfirm={async () => {
          if (!deletingEntry) return;
          setBusy(true);
          try {
            await removeEntry(deletingEntry);
          } finally {
            setBusy(false);
          }
        }}
      />
    </div>
  );
}

function EntryRow({
  entry,
  added,
  expanded,
  onToggle,
  onChange,
  onDelete,
}: {
  entry: WorldInfoEntry;
  added: boolean;
  expanded: boolean;
  onToggle: () => void;
  onChange: (transform: (entry: WorldInfoEntry) => WorldInfoEntry) => void;
  onDelete: () => void;
}) {
  const { t } = useTranslation("tavern");
  const title = entryTitle(entry) || t("worldinfo.unnamedEntry");
  const keywords = formatKeyList(entry.key);
  const titleInput = React.useRef<HTMLInputElement>(null);
  React.useLayoutEffect(() => {
    if (!added) return;
    titleInput.current?.focus({ preventScroll: true });
    titleInput.current?.scrollIntoView({ block: "center" });
  }, [added]);
  return (
    <li className="rounded-lg border" data-entry-uid={entry.uid}>
      <div className="flex items-center gap-2 px-3 py-2">
        <button type="button" className="min-w-0 flex-1 text-left" aria-expanded={expanded} onClick={onToggle}>
          <div className="flex flex-wrap items-center gap-2">
            <p className="truncate text-sm font-medium">{title}</p>
            {added && <Badge variant="secondary">{t("worldinfo.newEntry")}</Badge>}
            {entry.constant ? <Badge variant="outline">{t("worldinfo.constantBadge")}</Badge> : null}
          </div>
          {keywords.trim() !== title.trim() && (
            <p className="truncate text-xs text-muted-foreground">{keywords || t("worldinfo.noKeywords")}</p>
          )}
        </button>
        <Switch checked={!entry.disable} aria-label={`${t("common.enabled")} ${title}`}
          onCheckedChange={(on) => onChange((current) => ({ ...current, disable: !on }))} />
        <Button type="button" size="icon-sm" variant="ghost" aria-expanded={expanded}
          aria-label={`${t(expanded ? "layout.collapse" : "layout.expand")} ${title}`} onClick={onToggle}>
          {expanded ? <ChevronUp className="size-4" /> : <ChevronDown className="size-4" />}
        </Button>
      </div>
      {expanded ? (
        <div role="group" aria-label={title} className="px-3 pb-3">
          <WorldInfoEntryEditor entry={entry} onChange={onChange} titleRef={titleInput} />
          <div className="flex flex-wrap justify-between gap-2">
            {added && <Button type="button" size="sm" onClick={onToggle}>{t("worldinfo.backToResults")}</Button>}
            <Button type="button" size="sm" variant="ghost" className="ml-auto text-destructive hover:text-destructive"
              aria-label={`${t("layout.delete")} ${title}`} onClick={onDelete}>
              <Trash2 />{t("layout.delete")}
            </Button>
          </div>
        </div>
      ) : null}
    </li>
  );
}
