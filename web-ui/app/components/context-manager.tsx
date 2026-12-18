import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { ArrowUpRight, BarChart3, ChevronDown, RefreshCw, Send, Shrink } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { ContextJournal } from "~/components/context-journal";
import api, { ApiError } from "~/services/api";
import type { MessageNodeDto, UIMessagePart } from "~/types";

interface ContextPolicy {
  prompt: string | null;
  variables: Record<string, unknown>;
  disabledTools: string[];
  excluded: string[];
  corrections: Record<string, string>;
  invalidated: string[];
  compressionHint: number | null;
}

interface ContextSection {
  kind: string;
  title: string;
  text: string;
  source: string;
  messageId: string | null;
  tokens: number | null;
  omitted: string | null;
  delivery: string | null;
  origin: string | null;
}

interface FreehandMemorySummary {
  active: boolean;
  canUndo: boolean;
  omittedTurnCount: number;
  customBlockCount: number;
  attachedImageCount: number;
  messages: { role: string; text: string }[];
}

interface ContextPreview {
  freehand?: FreehandMemorySummary | null;
  role: string;
  policy: ContextPolicy;
  meter: {
    used: number | null;
    window: number | null;
    threshold: number | null;
    basis: string;
    estimated: boolean;
    model: string;
  };
  sections: ContextSection[];
  tools: string[];
  token: string | null;
  cli: boolean;
  rebuild: boolean;
}

type Tab = "preview" | "records" | "adjust";

export interface ContextTarget {
  tab: Tab;
  anchor?: string;
  role?: string;
}

interface ManagerProps {
  conversationId: string;
  target: ContextTarget;
  draft: UIMessagePart[];
  nodes?: MessageNodeDto[];
  busy: boolean;
  close: () => void;
  onSend?: (token: string) => Promise<void>;
  onJump?: (messageId: string) => void;
  onCheckpoints?: () => void;
  onUsage?: () => void;
  onCompress?: () => void;
  freehandAgy?: boolean;
  compactSupported?: boolean;
  onAppSummary?: () => Promise<void>;
}

function Meter({ meter }: { meter: ContextPreview["meter"] }) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const { used, window: size, threshold } = meter;
  const ratio = size && used != null ? (used / size) * 100 : null;
  const mark = size && threshold != null ? (threshold / size) * 100 : null;
  return (
    <div className="space-y-2 rounded-xl border bg-muted/25 px-3 py-2 text-xs tabular-nums">
      <div className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-1">
        <span className="text-sm font-semibold">
          {meter.estimated && used != null ? "≈ " : ""}{used?.toLocaleString() ?? "—"} / {size?.toLocaleString() ?? "—"} tokens
          {ratio != null && <span className="ml-2 text-primary">{ratio.toFixed(1)}%</span>}
        </span>
        <span className="max-w-full truncate text-muted-foreground">{meter.model}</span>
      </div>
      <div className="relative h-2 rounded-full bg-muted">
        {ratio != null && <div className="h-full rounded-full bg-primary" style={{ width: `${Math.min(ratio, 100)}%` }} />}
        {mark != null && mark <= 100 && <div className="absolute -top-1 h-4 w-0.5 bg-amber-600 dark:bg-amber-400"
          style={{ left: `${mark}%` }} />}
      </div>
      <div className="flex flex-wrap justify-between gap-1 text-muted-foreground">
        <span>{t("usedWindow")}</span>
        <span className="flex items-center gap-1">
          {mark != null && mark <= 100 && <span className="h-3 w-0.5 bg-amber-600 dark:bg-amber-400" />}
          {t(`basis.${meter.basis}`, { defaultValue: t("basis.unknown") })}
          {threshold != null && ` · ${threshold.toLocaleString()}`}
        </span>
      </div>
    </div>
  );
}

function sourceUrl(origin: string | null) {
  if (!origin) return;
  const [area, value] = origin.split("/");
  const id = encodeURIComponent(value ?? "");
  switch (area) {
    case "assistant":
    case "memory": return `/settings/assistants/${id}`;
    case "book": return `/settings/lorebooks/${id}`;
    case "character": return `/settings/characters/${id}`;
    case "skills": return "/settings/skills";
    case "tools": return "/settings/tool-execution";
    case "library":
    case "dice": return "/settings/extensions";
  }
}

function FreehandMemoryCard({ memory, busy, onChange }: {
  memory: FreehandMemorySummary;
  busy: boolean;
  onChange: (action: "undo" | "restore-original") => void;
}) {
  const { t } = useTranslation("page", { keyPrefix: "context.freehand" });
  return (
    <section className="space-y-1.5 rounded-lg border p-2.5" data-testid="freehand-memory">
      <h3 className="text-sm font-semibold">{t("memory")} · {t(memory.active ? "active" : "original")}</h3>
      <p>{t("counts", {
        omitted: memory.omittedTurnCount, blocks: memory.customBlockCount, images: memory.attachedImageCount,
      })}</p>
      <p className="text-muted-foreground">{t("scope")}</p>
      <div className="flex flex-wrap gap-1.5">
        <Button type="button" size="sm" variant="outline" disabled={busy || !memory.canUndo}
          onClick={() => onChange("undo")}>{t("undo")}</Button>
        <Button type="button" size="sm" variant="outline" disabled={busy || !memory.active}
          onClick={() => onChange("restore-original")}>{t("restore")}</Button>
      </div>
      {memory.active && !memory.canUndo && <p className="text-muted-foreground">{t("no_undo")}</p>}
      <details>
        <summary className="cursor-pointer py-1.5 font-medium">{t("outgoing", { count: memory.messages.length })}</summary>
        <ol className="divide-y">
          {memory.messages.map(({ role, text }, index) => (
            <li key={index} className="space-y-1 py-2">
              <strong>{t(`roles.${role}`, { defaultValue: role })}</strong>
              <p className="select-text whitespace-pre-wrap leading-relaxed">{text}</p>
            </li>
          ))}
        </ol>
      </details>
    </section>
  );
}

function Composition({ preview, onJump, onRecords, children, freehandAgy }: {
  children?: React.ReactNode;
  freehandAgy?: boolean;
  preview: ContextPreview;
  onJump?: (id: string) => void;
  onRecords: () => void;
}) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const [grouped, setGrouped] = React.useState(false);
  const [filter, setFilter] = React.useState("");
  const [expanded, setExpanded] = React.useState<number[]>([]);
  const rows = React.useMemo(() => {
    const result = new Map<string, { section: ContextSection; index: number }[]>();
    const term = filter.trim().toLowerCase();
    preview.sections.forEach((section, index) => {
      const kind = t(`kinds.${section.kind}`, { defaultValue: section.kind });
      const source = freehandAgy ? kind : section.source || kind;
      if (term && ![section.title, source, section.text].some(s => s.toLowerCase().includes(term))) return;
      const reference = ["template", "variables", "world_info"].includes(section.kind);
      const key = grouped ? source : reference ? t("sources") : section.omitted ? t("otherSections") : "";
      const items = result.get(key) ?? [];
      items.push({ section, index });
      result.set(key, items);
    });
    return [...result];
  }, [filter, freehandAgy, grouped, preview.sections, t]);
  return (
    <>
      <div className="flex flex-wrap items-center gap-2">
        <div className="flex gap-1 rounded-lg bg-muted p-0.5">
          {[false, true].map(bySource => <Button key={String(bySource)} size="sm" className="h-7 px-2 text-xs"
            variant={grouped === bySource ? "default" : "ghost"} aria-pressed={grouped === bySource}
            onClick={() => setGrouped(bySource)}>{t(bySource ? "bySource" : "byOrder")}</Button>)}
        </div>
        <Input type="search" className="h-8 min-w-36 flex-1" value={filter} onChange={e => setFilter(e.target.value)}
          placeholder={t("filter")} aria-label={t("filter")} />
      </div>
      <div className="min-h-0 flex-1 space-y-2 overflow-y-auto text-xs [overflow-wrap:anywhere]">
        {children}
        {freehandAgy ? <h3 className="font-medium">{t("freehand.delivered")}</h3>
          : <p className="leading-relaxed text-muted-foreground">{t(preview.cli ? "agyPreview" : "estimate")}</p>}
        {preview.cli && <Button variant="outline" size="xs" onClick={onRecords}>
          <ArrowUpRight />{t("reconstruction.open")}
        </Button>}
        {preview.rebuild && <p className="text-amber-700 dark:text-amber-300">{t("rebuild")}</p>}
        {!rows.length && <p>{t(filter ? "noMatches" : "empty")}</p>}
        {rows.map(([group, items]) => (
          <section key={group} className="divide-y rounded-lg border">
            {group && <h4 className="bg-muted/50 px-3 py-2 font-medium">{group} · {items.length}</h4>}
            {items.map(({ section, index }) => (
              <details key={index} className="group/item px-3 py-2" open={expanded.includes(index)}>
                <summary className="flex cursor-pointer list-none items-center gap-2" onClick={e => {
                  e.preventDefault();
                  setExpanded(current => current.includes(index) ? current.filter(n => n !== index) : [...current, index]);
                }}>
                  <span className="tabular-nums text-muted-foreground">{index + 1}</span>
                  <span className="min-w-0 flex-1">
                    <span className="block font-medium">{freehandAgy
                      ? t(`freehand.sections.${section.title.replaceAll(".", "_")}`, { defaultValue: section.title }) : section.title}</span>
                    <span className="block truncate text-muted-foreground">
                      {[t(`kinds.${section.kind}`, { defaultValue: section.kind }), !grouped && !freehandAgy && section.source].filter(Boolean).join(" · ")}
                    </span>
                    {!freehandAgy && section.delivery && <span className="block text-primary">
                      {t(`delivery.${section.delivery}`, { defaultValue: section.delivery })}
                    </span>}
                    {section.omitted && <span className="block text-amber-700 dark:text-amber-300">
                      {section.kind === "tool_group" && section.omitted === "excluded" ? t("toolGroupExcluded")
                        : t(`reasons.${section.omitted}`, { defaultValue: section.omitted })}
                    </span>}
                  </span>
                  {section.tokens != null && <span className="text-muted-foreground">≈ {section.tokens.toLocaleString()}</span>}
                  <ChevronDown className="size-4 shrink-0 group-open/item:rotate-180" />
                </summary>
                {expanded.includes(index) && <>
                  {!freehandAgy && section.source && <p className="mt-2 text-muted-foreground">{section.source}</p>}
                  <pre className="mt-2 whitespace-pre-wrap rounded-md bg-muted/40 p-2 leading-relaxed">{section.text}</pre>
                  {sourceUrl(section.origin) && <a href={sourceUrl(section.origin)} target="_blank" rel="noreferrer"
                    className="mt-1 inline-flex items-center gap-1 text-primary"><ArrowUpRight className="size-3" />{t("openSource")}</a>}
                  {section.messageId && onJump && <Button variant="ghost" size="xs" className="mt-1"
                    onClick={() => onJump(section.messageId!.split("/tool/")[0])}><ArrowUpRight />{t("jump")}</Button>}
                </>}
              </details>
            ))}
          </section>
        ))}
      </div>
    </>
  );
}

const toggled = (items: string[], id: string) => items.includes(id) ? items.filter(item => item !== id) : [...items, id];

function Adjustments({ preview, labels, nodes, busy, save, markDirty }: {
  preview: ContextPreview;
  labels: Record<string, string>;
  nodes?: MessageNodeDto[];
  busy: boolean;
  save: (policy: ContextPolicy, alsoApplyTo: string[]) => void;
  markDirty: () => void;
}) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const [policy, setPolicy] = React.useState(preview.policy);
  const [variables, setVariables] = React.useState(() => JSON.stringify(preview.policy.variables, null, 2));
  const [hint, setHint] = React.useState(preview.policy.compressionHint?.toString() ?? "");
  const [alsoApplyTo, setAlsoApplyTo] = React.useState<string[]>([]);
  const [search, setSearch] = React.useState("");
  const [limit, setLimit] = React.useState(30);
  const tools = [...new Set([...preview.tools, ...preview.policy.disabledTools])];
  const history = React.useMemo(() => {
    const messages = new Map<string, string>();
    if (preview.role === "main" && nodes) {
      for (const node of nodes) {
        const message = node.messages[node.selectIndex] ?? node.messages[0];
        if (!message || message.isContextCheckpoint) continue;
        const text = message.parts.map(p => p.type === "text" ? p.text : `[${p.type}]`).join(" ");
        messages.set(message.id, `${message.role} · ${text}`);
      }
    } else {
      for (const section of preview.sections) {
        if (section.messageId && section.kind !== "tool_group") messages.set(section.messageId, `${section.title} · ${section.text}`);
      }
    }
    const groups = new Map<string, ContextSection[]>();
    for (const section of preview.sections) {
      if (section.kind !== "tool_group" || !section.messageId) continue;
      const parent = section.messageId.split("/tool/")[0];
      const children = groups.get(parent) ?? [];
      children.push(section);
      groups.set(parent, children);
    }
    const rows = new Map<string, string>();
    for (const [id, text] of [...messages].reverse()) {
      rows.set(id, text);
      for (const group of groups.get(id) ?? []) rows.set(group.messageId!, `${group.title} · ${group.text}`);
    }
    const extra = [...preview.policy.excluded, ...Object.keys(preview.policy.corrections)];
    for (const id of extra) if (!rows.has(id)) rows.set(id, t("otherVersion"));
    const term = search.trim().toLowerCase();
    return [...rows].filter(([id, text]) => !term || id.includes(term) || text.toLowerCase().includes(term));
  }, [nodes, preview, search, t]);

  function change(patch: Partial<ContextPolicy>) {
    setPolicy(current => ({ ...current, ...patch }));
    markDirty();
  }

  function submit(event: React.FormEvent) {
    event.preventDefault();
    let parsed: unknown;
    try {
      parsed = JSON.parse(variables || "{}");
    } catch {
      toast.error(t("badVariables"));
      return;
    }
    if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
      toast.error(t("badVariables"));
      return;
    }
    save({ ...policy, compressionHint: hint ? Number(hint) : null, variables: parsed as Record<string, unknown> }, alsoApplyTo);
  }

  const otherRoles = Object.entries(labels).filter(([id]) => id !== preview.role);
  return (
    <form onSubmit={submit} className="flex min-h-0 flex-1 flex-col gap-2 text-sm">
      <fieldset disabled={busy} className="min-h-0 min-w-0 flex-1 space-y-3 overflow-y-auto p-1 text-xs [overflow-wrap:anywhere]">
        <p className="leading-relaxed text-muted-foreground">{t("scope", { role: labels[preview.role] })}</p>
        {!preview.role.startsWith("expert:") && <label className="block space-y-1">
          <span className="font-medium">{t("hint")}</span>
          <Input type="number" min={1} max={2147483647} placeholder={t("automatic")} className="h-8" value={hint}
            onChange={e => { setHint(e.target.value); markDirty(); }} />
          <span className="block text-muted-foreground">{t("hintHelp")}</span>
        </label>}
        <div className="space-y-2">
          <label className="flex items-center gap-2 font-medium">
            <input type="checkbox" checked={policy.prompt != null} onChange={e => change({ prompt: e.target.checked ? "" : null })} />
            {t("prompt")}
          </label>
          {policy.prompt != null && <Textarea aria-label={t("prompt")} rows={4} value={policy.prompt}
            onChange={e => change({ prompt: e.target.value })} />}
        </div>
        <label className="block space-y-1">
          <span className="font-medium">{t("variables")}</span>
          <Textarea rows={3} value={variables} className="font-mono text-xs" spellCheck={false}
            onChange={e => { setVariables(e.target.value); markDirty(); }} />
        </label>
        {tools.length > 0 && <details className="space-y-2 rounded-lg border p-2">
          <summary className="cursor-pointer font-medium">{t("tools")} · {policy.disabledTools.length}/{tools.length}</summary>
          <p className="text-muted-foreground">{t("toolsHelp")}</p>
          <div className="grid gap-2 sm:grid-cols-2">
            {tools.map(name => <label className="flex items-start gap-2" key={name}>
              <input type="checkbox" checked={policy.disabledTools.includes(name)}
                onChange={() => change({ disabledTools: toggled(policy.disabledTools, name) })} />
              {name}
            </label>)}
          </div>
        </details>}
        {!!history.length || !!search ? (
          <details className="space-y-2 rounded-lg border p-2" open>
            <summary className="cursor-pointer font-medium">
              {t("history")} · {t("changes", { excluded: policy.excluded.length, corrected: Object.keys(policy.corrections).length })}
            </summary>
            <p className="text-muted-foreground">{t("historyHelp")}</p>
            <Input type="search" className="h-8" placeholder={t("filter")} aria-label={t("filter")} value={search}
              onChange={e => { setSearch(e.target.value); setLimit(30); }} />
            {history.slice(0, limit).map(([id, text]) => {
              const excluded = policy.excluded.includes(id);
              const parent = id.split("/tool/")[0];
              const group = parent !== id;
              const parentExcluded = group && policy.excluded.includes(parent);
              return (
                <div className={`space-y-1 border-t pt-2 ${group ? "ml-3 border-l pl-2" : ""}`} key={id}>
                  <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
                    <label className="flex items-center gap-1">
                      <input type="checkbox" checked={excluded || parentExcluded} disabled={parentExcluded}
                        onChange={() => change({ excluded: toggled(policy.excluded, id) })} />
                      {t(parentExcluded ? "reasons.excluded" : group ? "excludeToolGroup" : "exclude")}
                    </label>
                    <span className="text-muted-foreground">{id.slice(0, 8)}</span>
                    {!group && <Button type="button" size="xs" variant="secondary" disabled={excluded}
                      onClick={() => {
                        const corrections = { ...policy.corrections };
                        if (id in corrections) delete corrections[id];
                        else corrections[id] = "";
                        change({ corrections });
                      }}>{t(id in policy.corrections ? "undoCorrection" : "correct")}</Button>}
                  </div>
                  <details>
                    <summary className="cursor-pointer truncate">{text.slice(0, 180)}</summary>
                    <p className="whitespace-pre-wrap p-1">{text}</p>
                  </details>
                  {!group && id in policy.corrections && <Textarea aria-label={t("correct")} value={policy.corrections[id]} required
                    disabled={excluded} onChange={e => change({ corrections: { ...policy.corrections, [id]: e.target.value } })} />}
                </div>
              );
            })}
            {history.length > limit && <Button type="button" size="xs" variant="outline" onClick={() => setLimit(limit + 30)}>{t("more")}</Button>}
          </details>
        ) : null}
        {otherRoles.length > 0 && <details className="space-y-2 rounded-lg border p-2">
          <summary className="cursor-pointer font-medium">{t("alsoApply")} · {alsoApplyTo.length}</summary>
          <p className="text-muted-foreground">{t("alsoHelp")}</p>
          <div className="grid gap-2 sm:grid-cols-2">
            {otherRoles.map(([id, name]) => <label className="flex items-center gap-2" key={id}>
              <input type="checkbox" checked={alsoApplyTo.includes(id)}
                onChange={() => setAlsoApplyTo(toggled(alsoApplyTo, id))} />{name}
            </label>)}
          </div>
        </details>}
      </fieldset>
      <div className="flex flex-wrap justify-end gap-2">
        <Button type="button" variant="outline" size="sm" disabled={busy} onClick={() => {
          if (!window.confirm(t("resetConfirm"))) return;
          change({ prompt: null, disabledTools: [], excluded: [], corrections: {} });
          setHint("");
          setVariables("{}");
          setAlsoApplyTo([]);
        }}>{t("reset")}</Button>
        <Button type="submit" size="sm" disabled={busy}>{t("apply")}</Button>
      </div>
    </form>
  );
}

export function ContextManager({
  conversationId, target, draft, nodes, busy, close, onSend, onJump, onCheckpoints, onUsage, onCompress,
  freehandAgy, compactSupported, onAppSummary,
}: ManagerProps) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const [tab, setTab] = React.useState<Tab>(target.tab);
  const initialRole = target.role ?? "main";
  const [role, setRole] = React.useState(initialRole);
  const [pending, setPending] = React.useState(false);
  const [dirty, setDirty] = React.useState(false);
  const path = `conversations/${conversationId}/context`;
  const roles = useQuery({
    queryKey: ["context-roles", path],
    queryFn: ({ signal }) => api.get<Record<string, string>>(`${path}/roles`, { signal, cache: "no-store", retry: 0 }),
    gcTime: 0, staleTime: Infinity, retry: false,
  });
  const labels: Record<string, string> = { main: t("main") };
  if (initialRole === "companion") labels.companion = t("companion");
  for (const [key, name] of Object.entries(roles.data ?? {})) {
    if (key === "main") continue;
    labels[key] = key === "companion" ? [t("companion"), name].filter(Boolean).join(" · ")
      : key === "expert:00000000-0000-0000-0000-000000000000" ? t("generic") : t("expert", { name });
  }

  const managed = !!freehandAgy && role === "main";
  const parts = role === initialRole ? draft : [];
  const preview = useQuery({
    queryKey: ["context-preview", path, role, managed],
    queryFn: ({ signal }) => api.post<ContextPreview>(`${path}/preview`, { role, parts }, { signal, cache: "no-store", retry: 0 }),
    enabled: tab !== "records",
    gcTime: 0, staleTime: Infinity, retry: false,
  });
  const data = preview.data;
  const current = initialRole === role;
  const sendingAllowed = current && !!onSend && !!parts.length && !!data?.token && !busy && !pending && !preview.isFetching && !preview.error;
  function leave() {
    if (pending || (dirty && !window.confirm(t("discard")))) return false;
    setDirty(false);
    return true;
  }
  async function run(action: () => Promise<void>) {
    setPending(true);
    try {
      await action();
    } catch (error) {
      const changed = error instanceof ApiError && error.code === 409;
      toast.error(changed ? t("stale") : error instanceof Error && !(error instanceof ApiError)
        ? error.message : t("writeFailed"));
    } finally {
      setPending(false);
    }
  }
  return (
    <Dialog open onOpenChange={open => { if (!open && leave()) close(); }}>
      <DialogContent className="flex h-[min(90dvh,50rem)] min-w-0 flex-col gap-3 p-3 sm:max-w-2xl sm:p-4" data-testid="context-manager">
        <DialogHeader className="items-start gap-1 pr-7">
          <DialogTitle className="flex w-full flex-wrap items-center justify-between gap-2 text-base">
            <span>{t("title")}</span>
            {tab !== "records" && <select aria-label={t("role")} className="max-w-[65%] rounded-md border bg-background px-2 py-1 text-xs font-normal"
              value={role} onChange={e => { if (leave()) setRole(e.target.value); }}>
              {Object.entries(labels).map(([id, name]) => <option key={id} value={id}>{name}</option>)}
            </select>}
          </DialogTitle>
          <DialogDescription className="sr-only">{t("scope", { role: labels[role] })}</DialogDescription>
        </DialogHeader>
        <div className="flex flex-wrap gap-1 border-b pb-2">
          {(["preview", "records", "adjust"] as const).map(key => (
            <Button variant={tab === key ? "default" : "ghost"} size="sm" key={key} aria-pressed={tab === key}
              onClick={() => { if (key !== tab && leave()) setTab(key); }}>{t(key)}</Button>
          ))}
          {tab !== "records" && <Button aria-label={t("refresh")} size="icon-sm" variant="ghost" className="ml-auto"
            disabled={preview.isFetching || pending} onClick={() => { if (leave()) void preview.refetch(); }}>
            <RefreshCw className={preview.isFetching ? "animate-spin" : ""} />
          </Button>}
        </div>
        {tab === "records" ? (
          <ContextJournal path={path} initialAnchor={target.anchor} labels={{ ...labels, compression: t("compress") }}
            onCheckpoints={onCheckpoints} onJump={onJump} />
        ) : (
          <>
            {preview.error ? <p role="alert" className="text-sm">{t("readFailed")}</p>
              : preview.isFetching || !data ? <p role="status">{t("loading")}</p> : <>
                <Meter meter={data.meter} />
                {tab === "preview" ? <Composition preview={data} freehandAgy={managed}
                  onJump={role === "main" ? onJump : undefined}
                  onRecords={() => { if (leave()) setTab("records"); }}>
                  {busy && (managed || data.freehand) && <p role="status">{t("freehand.busy")}</p>}
                  {managed ? (
                    <section className="space-y-1.5 rounded-lg border p-2.5" data-testid="freehand-antigravity">
                      <h3 className="text-sm font-semibold">{t("freehand.managed")}</h3>
                      <p>{t("freehand.auto")}</p>
                      <p>{t("freehand.request")}</p>
                      {!compactSupported && <p className="text-muted-foreground">{t("freehand.no_compact")}</p>}
                      <p className="text-muted-foreground">{t("freehand.summary_hint")}</p>
                      <div className="flex flex-wrap gap-1.5">
                        <Button size="sm" variant="outline" disabled={!compactSupported || !onCompress || busy || pending}
                          onClick={onCompress}>{t("freehand.compact")}</Button>
                        <Button size="sm" variant="outline" disabled={!onAppSummary || busy || pending}
                          onClick={() => { if (onAppSummary) void run(onAppSummary); }}>{t("freehand.summary")}</Button>
                      </div>
                      {!onAppSummary && <p className="text-muted-foreground">{t("freehand.summary_unavailable")}</p>}
                    </section>
                  ) : data.freehand && (
                    <FreehandMemoryCard memory={data.freehand} busy={busy || pending}
                      onChange={action => void run(async () => {
                        await api.post<FreehandMemorySummary>(`conversations/${conversationId}/freehand/memory/${action}`,
                          undefined, { retry: 0 });
                        toast.success(t(action === "undo" ? "freehand.undone" : "freehand.restored"));
                        await preview.refetch();
                      })} />
                  )}
                </Composition>
                  : <Adjustments key={role} preview={data} labels={labels} nodes={nodes} busy={busy || pending}
                    markDirty={() => setDirty(true)} save={(policy, alsoApplyTo) => void run(async () => {
                      await api.put(`${path}/policy`, { role, previous: data.policy, policy, alsoApplyTo }, { retry: 0 });
                      toast.success(t("saved"));
                      setDirty(false);
                      setTab("preview");
                      await preview.refetch();
                    })} />}
              </>}
            {tab === "preview" && (
              <div className="flex flex-wrap items-center gap-1">
                {current && onSend && !!parts.length && data && !data.token &&
                  <span className="w-full text-xs text-muted-foreground">{t("unavailable")}</span>}
                {current && onUsage && <Button variant="ghost" size="sm" onClick={onUsage}><BarChart3 />{t("usage")}</Button>}
                {current && !managed && onCompress && <Button size="sm" variant="outline" disabled={busy || pending}
                  onClick={onCompress}><Shrink />{t("compress")}</Button>}
                {current && onSend && <Button size="sm" className="ml-auto" disabled={!sendingAllowed}
                  onClick={() => void run(async () => { await onSend(data!.token!); close(); })}><Send />{t("send")}</Button>}
              </div>
            )}
          </>
        )}
      </DialogContent>
    </Dialog>
  );
}
