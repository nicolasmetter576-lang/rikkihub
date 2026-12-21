import * as React from "react";
import { useInfiniteQuery, useQuery } from "@tanstack/react-query";
import { ArrowLeftRight, ChevronDown, ChevronUp, Copy, GitCompare, History, Lock, LockOpen, RefreshCw, Search, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { copyTextToClipboard } from "~/lib/clipboard";
import { generateUnifiedDiff } from "~/lib/cli";
import api, { ApiError } from "~/services/api";
import { formatBytes } from "@overlay/lib/storage-utils";

interface Preferences {
  enabled: boolean;
  archive?: boolean;
  optedOut: boolean;
  capacityMiB: number;
  usedBytes: number;
  failure: string | null;
}

interface Entry {
  sequence: number;
  kind: string;
  title: string;
  source: string;
  bytes: number;
  digest: string;
  failed: boolean;
}

interface TurnRecord {
  id: string;
  group: string;
  role: string;
  source: string;
  anchor: string;
  createdAt: number;
  locked: boolean;
  failed: boolean;
  finished: boolean;
  entries: Entry[];
}

export interface JournalPage {
  preferences: Preferences;
  records: TurnRecord[];
  more: boolean;
}

interface SelectedEntry {
  entry: Entry;
  caption: string;
  title: string;
}

export function omissionLabel(kind: string, reason: string, t: (key: string, options?: Record<string, unknown>) => string) {
  if (kind === "tool_group" && reason === "excluded") return t("toolGroupExcluded");
  if (kind !== "world_info" && reason === "budget") return t("reasons.context_budget");
  return t(`reasons.${reason}`, { defaultValue: reason });
}

function JournalPreferences({ prefs, busy, save, clear }: {
  prefs: Preferences;
  busy: boolean;
  clear: () => void;
  save: (values: Pick<Preferences, "enabled" | "archive" | "optedOut" | "capacityMiB">) => void;
}) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const [enabled, setEnabled] = React.useState(prefs.enabled);
  const [archive, setArchive] = React.useState(prefs.archive ?? false);
  const [optedOut, setOptedOut] = React.useState(prefs.optedOut);
  const [capacity, setCapacity] = React.useState(String(prefs.capacityMiB));
  const dirty = prefs.enabled !== enabled || (prefs.archive ?? false) !== (enabled && archive)
    || prefs.optedOut !== optedOut || prefs.capacityMiB !== Number(capacity);
  return (
    <details className="rounded-lg border bg-muted/25 p-2 text-xs">
      <summary className="cursor-pointer font-medium">
        {t(prefs.enabled ? (prefs.optedOut ? "paused" : "recording") : "disabled")}
        <span className="ml-2 text-muted-foreground">{formatBytes(prefs.usedBytes)} / {prefs.capacityMiB} MiB · {t("settings")}</span>
      </summary>
      <form className="mt-3 space-y-2" onSubmit={(event) => {
        event.preventDefault();
        if (enabled && archive && (!prefs.archive || !prefs.enabled) &&
            !window.confirm(`${t("privacy")}\n\n${t("archive.enable")}\n${t("archive.privacy")}`)) return;
        save({ enabled, archive: enabled && archive, optedOut, capacityMiB: Number(capacity) });
      }}>
        <p className="leading-relaxed text-muted-foreground">{t("privacy")}</p>
        <p className="leading-relaxed text-muted-foreground">{t("retention")}</p>
        <div className="flex flex-wrap gap-x-5 gap-y-2">
          <label className="flex items-center gap-2">
            <input type="checkbox" checked={enabled} onChange={e => setEnabled(e.target.checked)} />{t("global")}
          </label>
          <label className="flex items-center gap-2">
            <input type="checkbox" checked={enabled && archive} disabled={!enabled || busy}
              onChange={e => setArchive(e.target.checked)} />{t("archive.enable")}
          </label>
          <label className="flex items-center gap-2">
            <input type="checkbox" checked={optedOut} onChange={e => setOptedOut(e.target.checked)} />{t("optOut")}
          </label>
        </div>
        {enabled && <p className="leading-relaxed text-muted-foreground">{t("archive.privacy")}</p>}
        <div className="flex flex-wrap items-center gap-2">
          <label className="flex items-center gap-2">
            {t("capacity")}
            <Input type="number" min={1} max={32768} required className="h-8 w-24" value={capacity}
              onChange={e => setCapacity(e.target.value)} /> MiB
          </label>
          <Button type="submit" size="sm" disabled={busy || !dirty}>{t("save")}</Button>
          <Button type="button" variant="ghost" className="text-destructive" size="sm" disabled={busy}
            onClick={() => { if (window.confirm(t("clearConfirm"))) clear(); }}>{t("clear")}</Button>
        </div>
      </form>
    </details>
  );
}

interface Reconstruction {
  attempt?: number;
  stepIndex?: number | null;
  model?: string | null;
  systemInstruction?: { parts?: { text?: string }[] } | null;
  tools?: unknown[] | null;
  generationConfig?: Record<string, unknown> | null;
  contents?: { role?: string; parts?: { text?: string }[] }[];
  evidence?: string[];
  contentSteps?: number[];
  sessionId?: string | null;
  compressionThreshold?: number | null;
  inferredSignatures?: unknown[];
  gaps?: string[];
}

type Section = keyof Omit<Reconstruction, "stepIndex" | "model" | "attempt" | "sessionId" | "compressionThreshold" | "contentSteps"> | "json";
const MATCH_LIMIT = 10_000;
const PAGE_CHARS = 16_384;

function parseEntryJson(text: string) {
  return JSON.parse(text, (_key, value: unknown) => {
    // An imprecise tool argument could make two distinct entries compare equal.
    if (typeof value === "number" && (!Number.isFinite(value) || Number.isInteger(value) && !Number.isSafeInteger(value))) {
      throw new RangeError();
    }
    return value;
  });
}

function renderSection(data: Reconstruction, section: Section, stepLabel: (step: number) => string): string | null {
  if (section === "json") return JSON.stringify(data, null, 2);
  const value = data[section];
  if (value == null) return null;
  if (section === "systemInstruction") {
    const parts = data.systemInstruction?.parts;
    if (parts?.length === 1 && typeof parts[0]?.text === "string") return parts[0].text;
  }
  if (section === "inferredSignatures" && !data.inferredSignatures?.length) return null;
  if (section === "contents" && data.contents?.length) {
    return data.contents.map((item, i) => {
      const parts = item?.parts;
      if (!Array.isArray(parts) || !parts.length) return JSON.stringify(item, null, 2);
      return parts.map((part, j) => {
        const text = typeof part?.text === "string" && Object.keys(part).length === 1 ? part.text : JSON.stringify(part, null, 2);
        const number = parts.length === 1 ? i + 1 : `${i + 1}.${j + 1}`;
        const step = data.contentSteps?.[i];
        const origin = step == null ? "" : ` · ${stepLabel(step)}`;
        return `[${number}] ${item.role ?? ""}${origin}\n${text}`;
      }).join("\n\n");
    }).join("\n\n");
  }
  return JSON.stringify(value, null, 2);
}

function EntryReader({ path, selection, query, close }: {
  path: string;
  selection: SelectedEntry[];
  query: string;
  close: () => void;
}) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const { t: pageLabel } = useTranslation("message", { keyPrefix: "chart" });
  const [reverse, setReverse] = React.useState(false);
  const pair = selection.length === 2;
  const reconstruction = selection.some(({ entry }) => entry.kind === "reconstruction");
  const archive = selection.some(({ entry }) => entry.kind === "archive");
  const allReconstructed = selection.every(({ entry }) => entry.kind === "reconstruction");
  const [chosen, setSection] = React.useState<Section>();
  const [search, setSearch] = React.useState(query);
  const [index, setIndex] = React.useState(0);
  const [manualPage, setManualPage] = React.useState<number>();
  const mark = React.useRef<HTMLElement>(null);
  const viewer = React.useRef<HTMLPreElement>(null);
  const contents = useQuery({
    queryKey: ["context-entries", path, ...selection.map(({ entry }) => entry.sequence)],
    queryFn: ({ signal }) => Promise.all(selection.map(async ({ entry }) => {
      const result = await api.get<{ text: string }>(`${path}/entries/${entry.sequence}`, { signal, cache: "no-store", retry: 0 });
      return result.text;
    })),
    gcTime: 0, staleTime: Infinity, retry: false,
  });
  const snapshots = React.useMemo(() => {
    if (!allReconstructed || !contents.data) return;
    try {
      return contents.data.map(text => {
        const value: Reconstruction = parseEntryJson(text);
        if (!Array.isArray(value.contents) || !Array.isArray(value.gaps) || !value.gaps.every(g => typeof g === "string") ||
            (value.evidence != null && (!Array.isArray(value.evidence) || !value.evidence.every(code => typeof code === "string")))) {
          throw new Error();
        }
        return value;
      });
    } catch {
      return;
    }
  }, [allReconstructed, contents.data]);
  const snapshot = snapshots?.[0];
  const section = chosen ?? (pair || query ? "json" : snapshot?.stepIndex === null ? "gaps"
    : snapshot?.systemInstruction ? "systemInstruction" : snapshot?.gaps?.length ? "gaps" : "contents");
  const tabs: [Section, string][] = [
    ["systemInstruction", t("kinds.system")],
    ["tools", t("reconstruction.tools")],
    ["contents", t("reconstruction.contents")],
    ["evidence", t("archive.evidence")],
    ["gaps", t("reconstruction.gaps")],
  ];
  if (snapshots?.some(data => data.generationConfig != null)) tabs.push(["generationConfig", t("reconstruction.parameters")]);
  if (snapshots?.some(data => data.inferredSignatures?.length)) tabs.push(["inferredSignatures", t("archive.predictions")]);
  tabs.push(["json", "JSON"]);
  const hasEvidence = snapshots?.some(data => data.evidence?.length || data.sessionId || data.compressionThreshold != null);
  const disclosure = archive ? "archive.notice" : section === "inferredSignatures" ? "archive.predictionNotice"
    : hasEvidence ? "archive.rebuilt" : "reconstruction.notice";
  const ordered = reverse ? [...selection].reverse() : selection;
  const body = React.useMemo(() => {
    if (!contents.data) return null;
    const values = snapshots ? snapshots.map((data, i) => {
      if (!pair && section === "json") return contents.data[i];
      if (section === "gaps" || section === "evidence") {
        const codes = data[section] ?? [];
        const details: string[] = [];
        if (section === "evidence") {
          if (data.sessionId) details.push(`${t("archive.session")}\n${data.sessionId}`);
          if (data.compressionThreshold != null) details.push(`${t("archive.threshold")}\n${data.compressionThreshold} tokens`);
        }
        for (const code of codes) {
          const text = t(section === "gaps" ? `reconstruction.gap.${code}` : `archive.sources.${code}`, { defaultValue: "" });
          details.push(text ? `${text}\n${code}` : code);
        }
        if (details.length) return details.join("\n\n");
        return t(section === "evidence" ? "archive.none" : data.sessionId ? "archive.unverified" : "reconstruction.unverified");
      }
      return renderSection(data, section, step => t("archive.originStep", { step }));
    }) : contents.data;
    if (!pair) return values[0];
    if (values.every(value => value == null)) return null;
    const [first, second] = values.map(text => {
      if (text == null) return t("reconstruction.unavailable");
      if (snapshots || allReconstructed) return text;
      if (text.startsWith("{") || text.startsWith("[")) {
        try { return JSON.stringify(parseEntryJson(text), null, 2); } catch { /* Keep the exact stored text. */ }
      }
      return text;
    });
    const [left, right] = first !== second ? [first, second] : !snapshots || section === "json"
      ? contents.data : snapshots.map(data => JSON.stringify(data[section] ?? null, null, 2));
    const [before, after] = reverse ? [right, left] : [left, right];
    if (before === after) return t("identical");
    if (before.length + after.length < 100_000) {
      const diff = generateUnifiedDiff(before, after, "context");
      if (diff) return diff;
    }
    // Keep the exact changed span when a line diff is too large or normalizes line endings.
    let firstChange = 0;
    let suffix = 0;
    const shorter = Math.min(before.length, after.length);
    while (firstChange < shorter && before[firstChange] === after[firstChange]) firstChange++;
    if (firstChange > 0 && /[\uD800-\uDBFF]/.test(before[firstChange - 1])) firstChange--;
    while (suffix < shorter - firstChange && before.at(-1 - suffix) === after.at(-1 - suffix)) suffix++;
    if (suffix && /[\uDC00-\uDFFF]/.test(before[before.length - suffix])) suffix--;
    const removed = before.slice(firstChange, before.length - suffix);
    const added = after.slice(firstChange, after.length - suffix);
    return `@@ -${firstChange + 1},${removed.length} +${firstChange + 1},${added.length} @@\n− ${removed}\n+ ${added}`;
  }, [contents.data, snapshots, allReconstructed, section, pair, reverse, t]);
  const matches = React.useMemo(() => {
    if (!body || !search) return [];
    const needle = search.toLowerCase();
    const text = body.toLowerCase();
    const folded = needle.length === search.length && text.length === body.length;
    const source = folded ? text : body;
    const term = folded ? needle : search;
    const found: number[] = [];
    let at = source.indexOf(term);
    while (at >= 0 && found.length < MATCH_LIMIT) {
      found.push(at);
      at = source.indexOf(term, at + term.length);
    }
    return found;
  }, [body, search]);
  const hit = matches[index];
  const pages = Math.ceil((body?.length ?? 0) / PAGE_CHARS);
  function boundary(number: number) {
    const offset = number * PAGE_CHARS;
    return body && offset && /[\uDC00-\uDFFF]/.test(body[offset]) ? offset - 1 : offset;
  }
  const hitPage = Math.floor((hit ?? 0) / PAGE_CHARS);
  const page = manualPage ?? (hit >= boundary(hitPage + 1) ? hitPage + 1 : hitPage);
  const offset = boundary(page);
  const visible = body?.slice(offset, boundary(page + 1)) ?? "";
  const start = hit == null || hit < offset || hit >= offset + visible.length ? null : hit - offset;
  React.useEffect(() => {
    if (mark.current) mark.current.scrollIntoView({ block: "center" });
    else viewer.current?.scrollTo({ top: 0 });
  }, [body, start, page]);

  function selectMatch(next: number) {
    setIndex(next);
    setManualPage(undefined);
  }

  function copy(text: string) {
    void copyTextToClipboard(text).then(() => toast.success(t("copied")), () => toast.error(t("copyFailed")));
  }

  return (
    <Dialog open onOpenChange={open => { if (!open) close(); }}>
      <DialogContent className="flex max-h-[92dvh] flex-col gap-2 overflow-y-auto p-3 sm:max-w-4xl sm:p-4">
        <DialogHeader className="min-w-0 pr-8 text-left">
          <DialogTitle className="text-base">{t(pair ? "compare" : reconstruction ? "kinds.reconstruction" : archive ? "kinds.archive" : "original")}</DialogTitle>
          <DialogDescription className="whitespace-pre-line text-xs [overflow-wrap:anywhere]">
            {ordered.map(({ entry, caption, title }, i) => {
              const data = snapshots?.[reverse ? 1 - i : i];
              return [
                caption, (pair || entry.kind === "acp" || entry.kind === "request_part" || entry.kind === "request_delta") &&
                  t(`kinds.${entry.kind}`, { defaultValue: entry.kind }), title,
                data?.attempt && t("reconstruction.attempt", { attempt: data.attempt }),
                entry.source, data?.model, `#${entry.sequence}`,
              ].filter(Boolean).join(" · ");
            }).join("\n→ ")}
          </DialogDescription>
        </DialogHeader>
        {(reconstruction || archive) && <div className="rounded-md bg-muted/50 px-2 py-1.5 text-xs leading-relaxed">
          <p className="text-amber-700 dark:text-amber-300">{t("agyMissing")}</p>
          <p>{t(disclosure)}</p>
        </div>}
        {contents.error ? <p role="alert">{t("readFailed")}</p> : contents.isLoading ? <p>{t("loading")}</p> : (
          <>
            {allReconstructed && !snapshots && <p role="alert" className="text-xs text-destructive">{t("reconstruction.invalid")}</p>}
            {snapshots && <div className="flex flex-wrap gap-1">
              {tabs.map(([id, label]) => <Button key={id} size="xs" variant={section === id ? "default" : "secondary"}
                aria-pressed={section === id} onClick={() => { setSection(id); selectMatch(0); }}>
                {label}{id === "gaps" && !pair && !!snapshots[0].gaps?.length && ` · ${snapshots[0].gaps.length}`}
                {id !== "json" && id !== "evidence" && snapshots.every(data => data[id] == null) && " · —"}
              </Button>)}
            </div>}
            <div className="flex flex-wrap items-center gap-1">
              <Input type="search" className="h-8 min-w-28 flex-1 text-xs" value={search} placeholder={t("reconstruction.find")}
                aria-label={t("reconstruction.find")} onChange={e => { setSearch(e.target.value); selectMatch(0); }} />
              {search && <>
                <span className="text-xs text-muted-foreground">
                  {matches.length ? index + 1 : 0}/{matches.length}{matches.length === MATCH_LIMIT && "+"}
                </span>
                {[-1, 1].map(offset => <Button key={offset} size="icon-xs" variant="ghost" disabled={!matches.length}
                  aria-label={t(offset < 0 ? "reconstruction.previous" : "reconstruction.next")}
                  onClick={() => selectMatch((index + offset + matches.length) % matches.length)}>
                  {offset < 0 ? <ChevronUp /> : <ChevronDown />}
                </Button>)}
              </>}
              {body != null && <Button size="xs" variant="outline" onClick={() => copy(body)}>
                <Copy />{t(pages > 1 ? "reconstruction.copyAll" : "copy")}
              </Button>}
              {pair && <Button size="xs" variant="outline" onClick={() => { setReverse(!reverse); selectMatch(0); }}><ArrowLeftRight />{t("swap")}</Button>}
            </div>
            {body == null ? <p className="text-xs text-muted-foreground">{t("reconstruction.unavailable")}</p> :
              <pre ref={viewer} className="min-h-20 overflow-y-auto rounded-md bg-muted/40 p-3 font-mono text-xs leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]">
                {start == null ? visible : <>{visible.slice(0, start)}<mark ref={mark}>{visible.slice(start, start + search.length)}</mark>{visible.slice(start + search.length)}</>}
              </pre>}
            {pages > 1 && <div className="flex flex-wrap items-center justify-between gap-1 text-xs text-muted-foreground">
              <Button size="xs" variant="ghost" disabled={page === 0} onClick={() => setManualPage(page - 1)}>{pageLabel("previous_page")}</Button>
              <span>{pageLabel("page", { page: page + 1, count: pages })}</span>
              <Button size="xs" variant="ghost" disabled={page + 1 >= pages} onClick={() => setManualPage(page + 1)}>{pageLabel("next_page")}</Button>
              <Button size="xs" variant="outline" onClick={() => copy(visible)}>{t("reconstruction.copyPage")}</Button>
            </div>}
          </>
        )}
      </DialogContent>
    </Dialog>
  );
}

export function ContextJournal({ path, initialAnchor, labels, onCheckpoints, onJump }: {
  path: string;
  initialAnchor?: string;
  labels: Record<string, string>;
  onCheckpoints?: () => void;
  onJump?: (messageId: string) => void;
}) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const [search, setSearch] = React.useState("");
  const [query, setQuery] = React.useState("");
  const [anchor, setAnchor] = React.useState(initialAnchor);
  const [base, setBase] = React.useState<SelectedEntry>();
  const [selection, setSelection] = React.useState<SelectedEntry[]>();
  const [saving, setSaving] = React.useState(false);
  const list = useInfiniteQuery({
    queryKey: ["context-records", path, query, anchor],
    initialPageParam: 0,
    queryFn: ({ pageParam, signal }) => api.post<JournalPage>(`${path}/records`, {
      query, anchor, offset: pageParam,
    }, { signal, retry: 0, cache: "no-store" }),
    getNextPageParam: (page, _, offset) => page.more ? offset + new Set(page.records.map(r => r.group)).size : undefined,
    retry: false, gcTime: 0, refetchOnWindowFocus: false,
  });
  const groups = React.useMemo(() => {
    const grouped = new Map<string, TurnRecord[]>();
    const ids = new Set<string>();
    for (const page of list.data?.pages ?? []) {
      for (const record of page.records) {
        if (ids.has(record.id)) continue;
        ids.add(record.id);
        const records = grouped.get(record.group) ?? [];
        records.push(record);
        grouped.set(record.group, records);
      }
    }
    return [...grouped];
  }, [list.data]);
  const prefs = list.data?.pages[0].preferences;
  const busy = saving || list.isFetching;
  const entryTitle = (entry: Entry) => {
    const omitted = !entry.bytes && /^未带入 · ([a-z_]+) · ([\s\S]*)$/.exec(entry.title);
    if (!omitted) return entry.title;
    return [t("otherSections"), omissionLabel(entry.kind, omitted[1], t), omitted[2]].join(" · ");
  };
  async function update(action: "lock" | "remove" | "preferences" | "clear-unlocked", values: object) {
    setSaving(true);
    try {
      if (action === "remove" || action === "clear-unlocked") await api.post(`${path}/${action}`, values, { retry: 0 });
      else await api.put(`${path}/${action}`, values, { retry: 0 });
      if (action !== "lock") setBase(undefined);
      if (action === "preferences") toast.success(t("saved"));
      await list.refetch();
    } catch (error) {
      if (error instanceof ApiError && error.errorCode === "CONTEXT_PREFERENCES_CHANGED") {
        toast.error(t("settingsChanged"));
        await list.refetch();
      } else {
        const locked = error instanceof ApiError && error.errorCode === "CONTEXT_LOCKED";
        toast.error(t(locked ? "locked" : "writeFailed"));
      }
    } finally {
      setSaving(false);
    }
  }

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-2">
      <div className="flex flex-wrap items-center gap-2">
        <form className="flex min-w-40 flex-1 gap-1" onSubmit={e => { e.preventDefault(); setQuery(search.trim()); }}>
          <Input className="h-8 min-w-0 flex-1" type="search" value={search} placeholder={t("search")} aria-label={t("search")}
            onChange={e => { setSearch(e.target.value); if (!e.target.value) setQuery(""); }} />
          <Button size="icon-sm" variant="outline" aria-label={t("search")} type="submit"><Search /></Button>
        </form>
        <Button variant="ghost" size="icon-sm" aria-label={t("refresh")} disabled={busy} onClick={() => void list.refetch()}>
          <RefreshCw />
        </Button>
        {onCheckpoints && <Button size="sm" variant="outline" onClick={onCheckpoints}><History />{t("checkpoints")}</Button>}
      </div>
      {anchor && <div className="flex flex-wrap items-center gap-2 text-xs">
        <span>{t("anchored")} · {anchor.slice(0, 8)}</span>
        <Button variant="secondary" size="xs" onClick={() => setAnchor(undefined)}>{t("showAll")}</Button>
      </div>}
      {base && <div className="flex flex-wrap items-center gap-2 rounded-md bg-primary/10 p-2 text-xs">
        <div className="min-w-0 flex-1">
          <p className="truncate">{t("comparing")} · #{base.entry.sequence} {base.title}</p>
          <p className="text-muted-foreground [overflow-wrap:anywhere]">{base.caption}</p>
        </div>
        <Button variant="outline" size="xs" onClick={() => setBase(undefined)}>{t("cancel")}</Button>
      </div>}
      <div className="min-h-0 space-y-2 overflow-y-auto text-sm [overflow-wrap:anywhere]">
        {list.error && <p role="alert">{t("readFailed")}</p>}
        {prefs && <>
          <JournalPreferences key={`${prefs.capacityMiB}:${prefs.enabled}:${prefs.optedOut}:${prefs.archive}`} prefs={prefs}
            busy={busy} save={values => void update("preferences", {
              ...values, previous: { enabled: prefs.enabled, archive: prefs.archive ?? false, optedOut: prefs.optedOut, capacityMiB: prefs.capacityMiB },
            })} clear={() => void update("clear-unlocked", {})} />
          {prefs.failure && <p role="alert" className="text-xs text-destructive">{t(`failures.${prefs.failure}`, { defaultValue: t("writeFailed") })}</p>}
        </>}
        {list.isLoading && <p>{t("loading")}</p>}
        {prefs && groups.length === 0 && <p className="py-6 text-center text-muted-foreground">
          {t(anchor ? "noAnchor" : query ? "noMatches" : prefs.enabled && !prefs.optedOut ? "noRecords" : "startRecording")}
        </p>}
        {groups.map(([group, records], index) => {
          const primary = records.find(r => r.role === "main") ?? records[0];
          const locked = records.some(r => r.locked);
          const complete = records.every(r => r.finished);
          const failed = records.some(r => r.failed && r.source !== "agy");
          const agy = records.some(r => r.source === "agy");
          const date = new Date(primary.createdAt).toLocaleString();
          const firstMessage = primary.entries.find(e => e.kind === "message");
          const headline = firstMessage && entryTitle(firstMessage);
          return (
            <details key={group} className="group/record rounded-lg border px-3 py-2" open={index === 0 || records.some(r => r.anchor === anchor)}>
              <summary className="cursor-pointer text-sm font-medium">
                {date} · {labels[primary.role] || primary.role} · {t("items", { count: records.reduce((n, r) => n + r.entries.length, 0) })}
                {headline && <span className="block truncate text-xs text-muted-foreground">{headline}</span>}
                {locked && <Lock className="ml-2 inline size-3" aria-label={t("locked")} />}
                {(!complete || failed) && <span className="ml-2 text-xs text-destructive">{t(complete ? "failed" : "running")}</span>}
                {agy && <span className="ml-2 text-xs text-amber-700 group-open/record:hidden dark:text-amber-300">{t("reconstruction.short")}</span>}
              </summary>
              <div className="mt-2 flex flex-wrap gap-1">
                {onJump && primary.anchor && <Button size="xs" variant="ghost" onClick={() => onJump(primary.anchor)}>{t("jump")}</Button>}
                <Button variant="outline" size="xs" disabled={busy} onClick={() => void update("lock", { group, locked: !locked })}>
                  {locked ? <LockOpen /> : <Lock />}{t(locked ? "unlock" : "lock")}
                </Button>
                <Button variant="ghost" className="text-destructive" size="xs" disabled={busy || locked || !complete}
                  onClick={() => { if (window.confirm(t("removeConfirm", { date }))) void update("remove", { group }); }}>
                  <Trash2 />{t("remove")}
                </Button>
              </div>
              {records.map(record => {
                const caption = `${new Date(record.createdAt).toLocaleString()} · ${labels[record.role] || record.role} · ${record.source.toUpperCase()}`;
                const reconstructions = record.entries.filter(e => e.kind === "reconstruction");
                const archives = record.entries.filter(e => e.kind === "archive");
                const observed = record.entries.filter(e => e.kind !== "reconstruction" && e.kind !== "archive");
                return (
                  <section className="mt-2 space-y-1 border-t pt-2 text-xs" key={record.id}>
                    <h4 className="font-medium">{labels[record.role] || record.role} · {record.source.toUpperCase()}</h4>
                    {record.source === "agy" && <p className="text-amber-700 dark:text-amber-300">{t("agyMissing")}</p>}
                    {!!reconstructions.length && <div className="space-y-1 rounded-md bg-muted/50 px-2 py-1.5">
                      <p className="font-medium text-primary">{t("kinds.reconstruction")} · {reconstructions.length}</p>
                      <p className="text-muted-foreground">{t(archives.length ? "archive.rebuilt" : "reconstruction.notice")}</p>
                    </div>}
                    {record.source === "agy" && !reconstructions.length && record.finished &&
                      <p className="text-muted-foreground">{t("reconstruction.absent")}</p>}
                    {[...reconstructions, ...archives, ...observed].map((entry, i) => {
                      const step = entry.kind === "reconstruction" && /^#(\d+) · (\w+)$/.exec(entry.title);
                      let title = entryTitle(entry);
                      if (step) {
                        switch (step[2]) {
                          case "PLANNER_RESPONSE": title = t("reconstruction.modelStep", { step: step[1] }); break;
                          case "API_ERROR": title = t("reconstruction.errorStep", { step: step[1] }); break;
                          case "CHECKPOINT": title = t("reconstruction.checkpointStep", { step: step[1] }); break;
                          case "UNKNOWN": title = t("reconstruction.unknownStep"); break;
                        }
                      }
                      const choice = { entry, caption, title };
                      const selected = base?.entry.sequence === entry.sequence;
                      return (
                        <React.Fragment key={entry.sequence}>
                          {!!archives.length && i === reconstructions.length && <div className="space-y-1 pt-2">
                            <h5 className="font-medium">{t("kinds.archive")} · {archives.length}</h5>
                            <p className="text-muted-foreground">{t("archive.notice")}</p>
                          </div>}
                          {record.source === "agy" && i === reconstructions.length + archives.length &&
                            <h5 className="pt-2 font-medium">{t("reconstruction.observed")}</h5>}
                          <div className="flex items-center gap-1">
                            <button type="button" className="min-w-0 flex-1 rounded-md px-2 py-1.5 text-left hover:bg-muted"
                              onClick={() => setSelection([choice])}>
                              <span className={entry.failed ? "text-destructive" : "font-medium"}>{title} · #{entry.sequence}</span>
                              <span className="block text-muted-foreground">
                                {[t(`kinds.${entry.kind}`, { defaultValue: entry.kind }), entry.source, formatBytes(entry.bytes), entry.digest.slice(0, 10)].filter(Boolean).join(" · ")}
                              </span>
                            </button>
                            {entry.kind !== "request_part" && entry.kind !== "request_delta" && <Button variant={selected ? "secondary" : "outline"} size="xs" aria-pressed={selected}
                              onClick={() => selected ? setBase(undefined) : base ? setSelection([base, choice]) : setBase(choice)}>
                              <GitCompare />{t(selected ? "cancel" : base ? "compare" : "selectBase")}
                            </Button>}
                          </div>
                        </React.Fragment>
                      );
                    })}
                  </section>
                );
              })}
            </details>
          );
        })}
        {list.hasNextPage && <Button className="w-full" variant="outline" size="sm" disabled={busy}
          onClick={() => void list.fetchNextPage()}>{t("more")}</Button>}
      </div>
      {selection && <EntryReader path={path} selection={selection} query={query} close={() => setSelection(undefined)} />}
    </div>
  );
}
