import { ScriptChanges, type ScriptChangesSummary } from "@overlay/components/tavern/tavern-scripts";
import * as React from "react";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import { useQuery } from "@tanstack/react-query";
import { ArrowUpRight, BarChart3, ChevronDown, Copy, RefreshCw, Send, Shrink, SlidersHorizontal } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { ContextJournal, omissionLabel } from "~/components/context-journal";
import { HistorySelection } from "~/components/history-choice";
import type { ContextDisplayToggleValue } from "~/components/message/parts/tool-part";
import { WorkspaceDestination } from "~/components/workspace-send";
import { afterBinding, type useWorkspaceBinding } from "~/lib/workspace-binding";
import { copyTextToClipboard } from "~/lib/clipboard";
import api, { ApiError } from "~/services/api";
import type { AttachedSendDto, ConversationDto, HistoryChoice, HistoryPreview, MessageNodeDto, QueuedMessageDto, UIMessagePart, WorkspaceTarget } from "~/types";

interface TemporaryContext {
  replacement?: string | null;
  [key: string]: unknown;
}

interface ContextPolicy {
  prompt: string | null;
  variables: Record<string, unknown>;
  disabledTools: string[];
  excluded: string[];
  corrections: Record<string, string>;
  invalidated: string[];
  compressionHint: number | null;
  temporary?: Record<string, TemporaryContext>;
}

export interface ContextSegment {
  kind: string;
  label?: string;
  text: string;
  source?: string;
  origin?: string | null;
}

export interface ContextSection {
  kind: string;
  title: string;
  text: string;
  source: string;
  messageId: string | null;
  tokens: number | null;
  omitted: string | null;
  delivery: string | null;
  origin: string | null;
  temporaryKey?: string | null;
  segments?: ContextSegment[];
}

export interface FreehandMemorySummary {
  active: boolean;
  pending?: boolean;
  canUndo: boolean;
  retainedDisplay?: boolean;
  omittedTurnCount: number;
  customBlockCount: number;
  attachedImageCount: number;
  messages: { role: string; text: string }[];
}

interface ContextMeter {
  used?: number | null;
  window?: number | null;
  threshold?: number | null;
  basis?: string;
  estimated?: boolean;
  model?: string;
}

export interface ContextPreview {
  historyPreview?: HistoryPreview | null;
  scriptChanges?: ScriptChangesSummary;
  freehand?: FreehandMemorySummary | null;
  role: string;
  policy?: Partial<ContextPolicy> | null;
  meter: ContextMeter;
  sections: ContextSection[];
  tools: string[];
  token?: string | null;
  cli: boolean;
  rebuild?: boolean;
}

interface ContextUiError {
  title: string;
  detail: string;
}

interface AdjustDraft {
  policy: ContextPolicy;
  variables: string;
  hint: string;
  alsoApplyTo: string[];
  dirty: boolean;
}

interface StoredContextAdjustDraft {
  baseline: ContextPolicy;
  draft: AdjustDraft;
  focusMessageId?: string | null;
  focusToolQuery?: string | null;
}

type Tab = "preview" | "records" | "adjust";

export interface ContextTarget {
  tab: Tab;
  anchor?: string;
  role?: string;
  reconnect?: true | QueuedMessageDto | AttachedSendDto;
}

interface ManagerProps {
  conversationId: string;
  branch?: string;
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
  expectedWorkspace?: WorkspaceTarget;
  binding?: ReturnType<typeof useWorkspaceBinding>;
  historyStatus?: ConversationDto["historyStatus"];
  historyChoice?: HistoryChoice;
  onHistoryChoice?: (choice: HistoryChoice, target: WorkspaceTarget) => Promise<void>;
  onReviewPending?: () => void;
  onCancelSend?: () => Promise<void>;
  historyItemChanged?: boolean;
  reviewingQuestion?: boolean;
  contextDisplayToggle?: ContextDisplayToggleValue;
}

export function contextAdjustDraftKey(conversationId: string, role: string, branch = ""): string {
  return JSON.stringify(["context-adjust", conversationId, role, branch]);
}

function resolveBranchScope(nodes?: MessageNodeDto[], branch?: string): string {
  if (branch !== undefined) return branch;
  if (!nodes) return "";
  return nodes
    .map((node) => (node.selectIndex > 0 ? `${node.id}/${node.messages[node.selectIndex]?.id ?? ""};` : ""))
    .join("");
}

const EMPTY_POLICY: ContextPolicy = {
  prompt: null,
  variables: {},
  disabledTools: [],
  excluded: [],
  corrections: {},
  invalidated: [],
  compressionHint: null,
};

const SOURCE_GROUP_ORDER = [
  "systemPrompt",
  "templates",
  "worldInfo",
  "tools",
  "toolGroup",
  "history",
  "draft",
  "checkpoint",
  "dice",
] as const;

const ROLE_TOKENS: Record<string, "system" | "user" | "assistant" | "tool"> = {
  SYSTEM: "system",
  USER: "user",
  ASSISTANT: "assistant",
  TOOL: "tool",
  system: "system",
  user: "user",
  assistant: "assistant",
  tool: "tool",
};

function normalizePolicy(policy?: Partial<ContextPolicy> | null): ContextPolicy {
  if (!policy) return EMPTY_POLICY;
  return {
    prompt: policy.prompt ?? null,
    variables: policy.variables ?? {},
    disabledTools: policy.disabledTools ?? [],
    excluded: policy.excluded ?? [],
    corrections: policy.corrections ?? {},
    invalidated: policy.invalidated ?? [],
    compressionHint: policy.compressionHint ?? null,
    ...(policy.temporary !== undefined ? { temporary: policy.temporary } : {}),
  };
}

function createAdjustDraft(policy: ContextPolicy): AdjustDraft {
  return {
    policy,
    variables: JSON.stringify(policy.variables, null, 2),
    hint: policy.compressionHint?.toString() ?? "",
    alsoApplyTo: [],
    dirty: false,
  };
}

function parseJsonObject(raw: string): { ok: true; value: Record<string, unknown> } | { ok: false } {
  try {
    const parsed: unknown = JSON.parse(raw.trim() || "{}");
    if (typeof parsed === "object" && parsed !== null && !Array.isArray(parsed)) {
      return { ok: true, value: parsed as Record<string, unknown> };
    }
    return { ok: false };
  } catch {
    return { ok: false };
  }
}

function parsePositiveIntHint(raw: string): { ok: true; value: number | null } | { ok: false } {
  const trimmed = raw.trim();
  if (!trimmed) return { ok: true, value: null };
  if (!/^\d+$/.test(trimmed)) return { ok: false };
  const num = Number(trimmed);
  if (!Number.isSafeInteger(num) || num < 1 || num > 2147483647) return { ok: false };
  return { ok: true, value: num };
}

function sameStringSet(a: string[], b: string[]): boolean {
  if (a.length !== b.length) return false;
  const setB = new Set(b);
  return a.every(item => setB.has(item));
}

function stableJson(value: unknown): string {
  if (value === null || typeof value !== "object") return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(stableJson).join(",")}]`;
  const entries = Object.entries(value as Record<string, unknown>).sort(([a], [b]) => a.localeCompare(b));
  return `{${entries.map(([k, v]) => `${JSON.stringify(k)}:${stableJson(v)}`).join(",")}}`;
}

function hasNonHintPolicyChange(draft: AdjustDraft, baseline: ContextPolicy): boolean {
  if (draft.policy.prompt !== baseline.prompt) return true;
  if (!sameStringSet(draft.policy.disabledTools, baseline.disabledTools)) return true;
  if (!sameStringSet(draft.policy.excluded, baseline.excluded)) return true;
  if (stableJson(draft.policy.corrections) !== stableJson(baseline.corrections)) return true;
  const parsedVars = parseJsonObject(draft.variables);
  if (!parsedVars.ok) return true;
  return stableJson(parsedVars.value) !== stableJson(baseline.variables);
}

function isDraftDirty(draft: AdjustDraft, baseline: ContextPolicy): boolean {
  if (hasNonHintPolicyChange(draft, baseline)) return true;
  if (draft.alsoApplyTo.length > 0) return true;
  const parsedHint = parsePositiveIntHint(draft.hint);
  if (!parsedHint.ok) return true;
  return parsedHint.value !== baseline.compressionHint;
}

function isDraftAtDefaults(draft: AdjustDraft): boolean {
  const parsedVars = parseJsonObject(draft.variables);
  return (
    draft.policy.prompt === null &&
    draft.policy.disabledTools.length === 0 &&
    draft.policy.excluded.length === 0 &&
    Object.keys(draft.policy.corrections).length === 0 &&
    draft.hint.trim() === "" &&
    draft.alsoApplyTo.length === 0 &&
    parsedVars.ok &&
    Object.keys(parsedVars.value).length === 0
  );
}

export function resolveContextOriginUrl(origin: string | null | undefined): string | undefined {
  if (!origin) return undefined;
  const slash = origin.indexOf("/");
  const area = slash >= 0 ? origin.slice(0, slash) : origin;
  const value = slash >= 0 ? origin.slice(slash + 1) : "";
  const id = encodeURIComponent(value);
  switch (area) {
    case "assistant":
    case "memory":
    case "generic_subagent":
      return value ? `/settings/assistants/${id}` : undefined;
    case "workspace":
      return value ? `/workspaces/${id}` : undefined;
    case "book":
      return value ? `/settings/lorebooks/${id}` : undefined;
    case "character":
      return value ? `/settings/characters/${id}` : undefined;
    case "subagent":
      return "/settings/subagent-presets";
    case "skills":
      return "/settings/skills";
    case "tools":
      return "/settings/tool-execution";
    case "library":
    case "dice":
      return "/settings/extensions";
    default:
      return undefined;
  }
}

export function defaultMainPromptForPreview(preview: ContextPreview): string {
  for (const section of preview.sections) {
    if (section.omitted) continue;
    const seg = section.segments?.find(item => item.kind === "assistant_prompt" || item.kind === "role_prompt");
    if (seg?.text) return seg.text;
  }
  const mainSection = preview.sections.find(section => !section.omitted && section.source === "main" && section.text);
  if (mainSection) return mainSection.text;
  const promptSection = preview.sections.find(
    section => !section.omitted && (section.kind === "prompt" || section.kind === "system") && section.text,
  );
  return promptSection?.text ?? "";
}

function formatRoleOrTitle(
  title: string,
  freehandAgy: boolean | undefined,
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  const roleKey = ROLE_TOKENS[title];
  if (roleKey) return t(`roles.${roleKey}`);
  if (freehandAgy) {
    return t(`freehand.sections.${title.replaceAll(".", "_")}`, { defaultValue: title });
  }
  return title;
}

function formatSegmentLabel(
  segment: ContextSegment,
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  const base = t(`segments.${segment.kind}`, { defaultValue: segment.kind });
  const raw = (segment.label ?? "").trim();
  if (!raw) return base;
  if (raw.toLowerCase() === base.toLowerCase()) return base;
  if (segment.kind === "workspace_instructions") {
    return raw === "AGENTS.md" ? base : raw;
  }
  if (segment.kind === "freehand_guide" && raw.toLowerCase().includes("freehand")) {
    return raw;
  }
  if (segment.kind === "assistant_prompt" && (raw === "main" || raw === "Main Prompt" || raw === "主提示词")) {
    return base;
  }
  return `${base} · ${raw}`;
}

function buildSegmentPathSummary(
  segments: ContextSegment[],
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  const parts: string[] = [];
  for (const seg of segments) {
    const label = formatSegmentLabel(seg, t);
    if (parts[parts.length - 1] !== label) parts.push(label);
  }
  return parts.join(" · ");
}

function sourceGroupInfo(
  section: ContextSection,
  t: (key: string, options?: Record<string, unknown>) => string,
): { order: number; label: string } {
  const map: Record<string, (typeof SOURCE_GROUP_ORDER)[number]> = {
    prompt: "systemPrompt",
    system: "systemPrompt",
    template: "templates",
    variables: "templates",
    world_info: "worldInfo",
    tools: "tools",
    tool: "tools",
    tool_group: "toolGroup",
    history: "history",
    message: "history",
    draft: "draft",
    checkpoint: "checkpoint",
    dice: "dice",
  };
  const key = map[section.kind];
  if (key) {
    return { order: SOURCE_GROUP_ORDER.indexOf(key), label: t(`groups.${key}`) };
  }
  return { order: SOURCE_GROUP_ORDER.length, label: t(`kinds.${section.kind}`, { defaultValue: section.kind }) };
}

function sectionStableKey(section: ContextSection, counts: Map<string, number>): string {
  const base = section.messageId
    ? `msg:${section.kind}:${section.messageId}:${section.omitted ?? ""}`
    : `${section.kind}:${section.delivery ?? ""}:${section.title}:${section.source}:${section.origin ?? ""}:${section.omitted ?? ""}`;
  const seen = counts.get(base) ?? 0;
  counts.set(base, seen + 1);
  return seen === 0 ? base : `${base}#${seen}`;
}

function ErrorBanner({ error }: { error: ContextUiError }) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const [open, setOpen] = React.useState(false);
  return (
    <div
      role="alert"
      className="rounded-lg border border-destructive/30 bg-destructive/10 px-2.5 py-1.5 text-xs text-destructive"
      data-testid="context-error-banner"
    >
      <button
        type="button"
        aria-expanded={open}
        className="flex w-full items-center justify-between gap-2 text-left font-medium"
        onClick={() => setOpen(v => !v)}
      >
        <span className="truncate">{error.title} · {t("errors.tapDetail")}</span>
        <ChevronDown className={`size-3.5 shrink-0 transition-transform ${open ? "rotate-180" : ""}`} />
      </button>
      {open && (
        <p className="mt-1.5 select-text whitespace-pre-wrap border-t border-destructive/20 pt-1.5 leading-relaxed text-foreground">
          {error.detail}
        </p>
      )}
    </div>
  );
}

function Meter({ meter }: { meter: ContextMeter }) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const used = meter.used ?? null;
  const size = meter.window ?? null;
  const threshold = meter.threshold ?? null;
  const basis = meter.basis ?? "unknown";
  const estimated = Boolean(meter.estimated);
  const model = meter.model ?? "";
  const ratio = size && used != null ? (used / size) * 100 : null;
  const mark = size && threshold != null ? (threshold / size) * 100 : null;
  return (
    <div className="space-y-1.5 rounded-xl border bg-muted/25 px-3 py-2 text-xs tabular-nums" data-testid="context-meter">
      <div className="flex items-baseline justify-between gap-2">
        <span className="truncate text-sm font-semibold">
          {used == null ? (
            <>
              {t("pendingUsage")}
              {size != null ? ` / ${size.toLocaleString()} tokens` : ""}
            </>
          ) : (
            <>
              {estimated ? "≈ " : ""}
              {used.toLocaleString()}
              {size != null ? ` / ${size.toLocaleString()}` : ""} tokens
            </>
          )}
        </span>
        {ratio != null && <span className="shrink-0 font-medium text-primary">{ratio.toFixed(1)}%</span>}
      </div>
      <div className="relative h-1.5 rounded-full bg-muted">
        {ratio != null && <div className="h-full rounded-full bg-primary" style={{ width: `${Math.min(ratio, 100)}%` }} />}
        {mark != null && mark <= 100 && (
          <div className="absolute -top-1 h-3.5 w-0.5 bg-amber-600 dark:bg-amber-400" style={{ left: `${mark}%` }} />
        )}
      </div>
      <div className="flex items-center justify-between gap-2 text-muted-foreground">
        <span className="flex min-w-0 items-center gap-1">
          {used != null && (
            <span className="shrink-0" data-testid="context-meter-basis">
              {t(estimated ? "meterEstimated" : "meterMeasured")}
            </span>
          )}
          {model && (
            <>
              {used != null && <span aria-hidden="true">·</span>}
              <span className="truncate">{model}</span>
            </>
          )}
          {used == null && !model && <span>{t("usedWindow")}</span>}
        </span>
        <span className="flex shrink-0 items-center gap-1">
          {mark != null && mark <= 100 && <span className="h-3 w-0.5 bg-amber-600 dark:bg-amber-400" />}
          {t(`basis.${basis}`, { defaultValue: t("basis.unknown") })}
          {threshold != null && ` · ${threshold.toLocaleString()}`}
        </span>
      </div>
    </div>
  );
}

function FreehandMemoryCard({ memory, busy, onChange, contextDisplayToggle }: {
  memory: FreehandMemorySummary;
  busy: boolean;
  onChange: (action: "undo" | "restore-original") => void;
  contextDisplayToggle?: ContextDisplayToggleValue;
}) {
  const { t } = useTranslation("page", { keyPrefix: "context.freehand" });
  const pending = Boolean(memory.pending);
  const retainedDisplay = Boolean(memory.retainedDisplay);
  const visible = memory.active || pending || memory.canUndo || retainedDisplay;
  if (!visible) return null;

  const badgeKey = pending ? "pending" : memory.active ? "active" : retainedDisplay ? "retained" : "original";
  const canRestore = memory.active || pending || retainedDisplay;
  const undoUnavailable = busy || !memory.canUndo;
  const restoreUnavailable = busy || !canRestore;
  const showDisplayToggle = Boolean(contextDisplayToggle?.hasChanges);

  return (
    <section className="space-y-1.5 rounded-lg border bg-muted/20 p-2.5" data-testid="freehand-memory">
      <div className="flex items-center justify-between gap-2">
        <h3 className="text-sm font-semibold">{t("memory")}</h3>
        <span className="shrink-0 rounded bg-primary/10 px-1.5 py-0.5 text-[11px] font-medium text-primary">
          {t(badgeKey)}
        </span>
      </div>
      {(memory.active || pending) && (
        <p className="tabular-nums">
          {t("counts", {
            omitted: memory.omittedTurnCount,
            blocks: memory.customBlockCount,
            images: memory.attachedImageCount,
          })}
        </p>
      )}
      <p className="leading-snug text-muted-foreground">
        {t(
          !memory.active && !pending && retainedDisplay
            ? "retained_scope"
            : contextDisplayToggle?.following
              ? "scope_following"
              : "scope",
        )}
      </p>
      <div className="flex flex-wrap gap-1.5 pt-0.5">
        {showDisplayToggle && contextDisplayToggle && (
          <Button
            type="button"
            size="xs"
            variant="outline"
            data-testid="freehand-toggle-original"
            onClick={contextDisplayToggle.toggleShowOriginal}
          >
            {t(contextDisplayToggle.showOriginal ? "show_organized" : "show_original")}
          </Button>
        )}
        <Button
          type="button"
          size="xs"
          variant="outline"
          aria-disabled={undoUnavailable ? "true" : undefined}
          className={undoUnavailable ? "opacity-50" : undefined}
          onClick={() => {
            if (busy) {
              toast.info(t("busy"));
              return;
            }
            if (!memory.canUndo) {
              toast.info(t("no_undo"));
              return;
            }
            onChange("undo");
          }}
        >
          {t("undo")}
        </Button>
        <Button
          type="button"
          size="xs"
          variant="outline"
          aria-disabled={restoreUnavailable ? "true" : undefined}
          className={restoreUnavailable ? "opacity-50" : undefined}
          onClick={() => {
            if (busy) {
              toast.info(t("busy"));
              return;
            }
            if (!canRestore) {
              toast.info(t("original"));
              return;
            }
            onChange("restore-original");
          }}
        >
          {t("restore")}
        </Button>
      </div>
    </section>
  );
}

export function ContextSectionBody({ section }: { section: ContextSection }) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const segments = section.segments ?? [];

  if (segments.length >= 2) {
    return (
      <div
        className="mt-2 select-text rounded-md border bg-muted/20 px-3 py-2"
        data-testid="context-merged-segments"
      >
        {segments.map((segment, segIndex) => {
          const label = formatSegmentLabel(segment, t);
          const url = resolveContextOriginUrl(segment.origin);
          const labelNode = url ? (
            <a
              href={url}
              target="_blank"
              rel="noreferrer"
              className="inline-flex max-w-[75%] items-center gap-0.5 truncate text-primary hover:underline"
              data-testid="context-segment-link"
            >
              <span className="truncate">{label}</span>
              <ArrowUpRight className="size-3 shrink-0" />
            </a>
          ) : (
            <span className="max-w-[75%] truncate text-muted-foreground" data-testid="context-segment-label">
              {label}
            </span>
          );
          return (
            <React.Fragment key={`${segIndex}:${segment.kind}:${segment.label ?? ""}`}>
              {segIndex === 0 ? (
                <div
                  className="mb-1 flex items-center justify-end gap-2 text-[11px] select-none"
                  data-testid="context-segment-header"
                >
                  {labelNode}
                </div>
              ) : (
                <div
                  className="my-1.5 flex items-center gap-2 text-[11px] select-none"
                  data-testid="context-segment-divider"
                >
                  <span aria-hidden="true" className="min-w-6 flex-1 border-t border-dashed border-border" />
                  {labelNode}
                </div>
              )}
              <pre className="whitespace-pre-wrap font-mono text-xs leading-relaxed [overflow-wrap:anywhere]">
                {segment.text}
              </pre>
            </React.Fragment>
          );
        })}
      </div>
    );
  }

  const single = segments.length === 1 ? segments[0] : null;
  const singleLabel = single ? formatSegmentLabel(single, t) : null;
  const singleUrl = single ? resolveContextOriginUrl(single.origin) : undefined;
  return (
    <div className="mt-2 select-text rounded-md border bg-muted/20 px-3 py-2">
      {singleLabel && (
        <div className="mb-1 flex items-center justify-end gap-2 text-[11px] select-none">
          {singleUrl ? (
            <a
              href={singleUrl}
              target="_blank"
              rel="noreferrer"
              className="inline-flex max-w-[75%] items-center gap-0.5 truncate text-primary hover:underline"
              data-testid="context-segment-link"
            >
              <span className="truncate">{singleLabel}</span>
              <ArrowUpRight className="size-3 shrink-0" />
            </a>
          ) : (
            <span className="max-w-[75%] truncate text-muted-foreground" data-testid="context-segment-label">
              {singleLabel}
            </span>
          )}
        </div>
      )}
      <pre className="whitespace-pre-wrap font-mono text-xs leading-relaxed [overflow-wrap:anywhere]">
        {single ? single.text : section.text}
      </pre>
    </div>
  );
}

function Composition({
  preview,
  grouped,
  setGrouped,
  filter,
  setFilter,
  expandedKeys,
  onToggleExpand,
  onJump,
  onEditSection,
  onRecords,
  children,
  freehandAgy,
}: {
  children?: React.ReactNode;
  freehandAgy?: boolean;
  preview: ContextPreview;
  grouped: boolean;
  setGrouped: (value: boolean) => void;
  filter: string;
  setFilter: (value: string) => void;
  expandedKeys: Set<string>;
  onToggleExpand: (key: string) => void;
  onJump?: (id: string) => void;
  onEditSection: (section: ContextSection) => void;
  onRecords: () => void;
}) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const rows = React.useMemo(() => {
    const counts = new Map<string, number>();
    const keyed = preview.sections.map((section, index) => ({
      section,
      index,
      key: sectionStableKey(section, counts),
    }));
    const term = filter.trim().toLowerCase();
    const matched = keyed.filter(({ section }) => {
      if (!term) return true;
      const displayTitle = formatRoleOrTitle(section.title, freehandAgy, t);
      const kindLabel = t(`kinds.${section.kind}`, { defaultValue: section.kind });
      const segTexts = (section.segments ?? []).flatMap(seg => [
        formatSegmentLabel(seg, t),
        seg.label ?? "",
        seg.source ?? "",
        seg.text,
      ]);
      return [section.title, displayTitle, kindLabel, section.source, section.text, ...segTexts].some(s =>
        s.toLowerCase().includes(term),
      );
    });

    if (grouped) {
      const buckets = new Map<string, { order: number; items: typeof matched }>();
      for (const entry of matched) {
        const info = entry.section.omitted
          ? { order: SOURCE_GROUP_ORDER.length + 10, label: t("otherSections") }
          : sourceGroupInfo(entry.section, t);
        const bucket = buckets.get(info.label) ?? { order: info.order, items: [] };
        bucket.items.push(entry);
        buckets.set(info.label, bucket);
      }
      return [...buckets.entries()]
        .sort(([, a], [, b]) => a.order - b.order)
        .map(([label, { items }]) => [label, items] as const);
    }

    const result = new Map<string, typeof matched>();
    for (const entry of matched) {
      const reference = ["template", "variables", "world_info"].includes(entry.section.kind);
      const groupKey = entry.section.omitted ? t("otherSections") : reference ? t("sources") : "";
      const items = result.get(groupKey) ?? [];
      items.push(entry);
      result.set(groupKey, items);
    }
    return [...result.entries()];
  }, [filter, freehandAgy, grouped, preview.sections, t]);

  function handleCopyFull(text: string) {
    void copyTextToClipboard(text).then(
      () => toast.success(t("copied")),
      () => toast.error(t("copyFailed")),
    );
  }

  return (
    <>
      <div className="flex flex-wrap items-center gap-2">
        <div className="flex gap-1 rounded-lg bg-muted p-0.5">
          {[false, true].map(bySource => (
            <Button
              key={String(bySource)}
              size="sm"
              className="h-7 px-2 text-xs"
              variant={grouped === bySource ? "default" : "ghost"}
              aria-pressed={grouped === bySource}
              onClick={() => setGrouped(bySource)}
            >
              {t(bySource ? "bySource" : "byOrder")}
            </Button>
          ))}
        </div>
        <Input
          type="search"
          className="h-7 min-w-36 flex-1 text-xs"
          value={filter}
          onChange={e => setFilter(e.target.value)}
          placeholder={t("filter")}
          aria-label={t("filter")}
        />
      </div>
      <div className="min-h-0 flex-1 space-y-2 overflow-y-auto text-xs [overflow-wrap:anywhere]">
        {children}
        {freehandAgy ? (
          <h3 className="font-medium">{t("freehand.delivered")}</h3>
        ) : (
          <p className="leading-relaxed text-muted-foreground">{t(preview.cli ? "agyPreview" : "estimate")}</p>
        )}
        {preview.cli && (
          <Button variant="outline" size="xs" onClick={onRecords}>
            <ArrowUpRight />
            {t("reconstruction.open")}
          </Button>
        )}
        {preview.rebuild && <p className="text-amber-700 dark:text-amber-300">{t("rebuild")}</p>}
        {!rows.length && <p>{t(filter ? "noMatches" : "empty")}</p>}
        {rows.map(([group, items]) => (
          <section key={group} className="divide-y rounded-lg border">
            {group && (
              <h4 className="bg-muted/50 px-3 py-1.5 font-medium">
                {group} · {items.length}
              </h4>
            )}
            {items.map(({ section, index, key }) => {
              const isOpen = expandedKeys.has(key);
              const displayTitle = formatRoleOrTitle(section.title, freehandAgy, t);
              const segments = section.segments ?? [];
              const segmentSummary = segments.length >= 2 ? buildSegmentPathSummary(segments, t) : null;
              const cardOriginUrl = resolveContextOriginUrl(
                section.origin ?? (segments.length === 1 ? segments[0].origin : null),
              );
              const metaLine = [
                t(`kinds.${section.kind}`, { defaultValue: section.kind }),
                !grouped && !freehandAgy && section.source && section.source !== section.title && section.source,
              ]
                .filter(Boolean)
                .join(" · ");
              return (
                <div key={key} className="px-3 py-2" data-testid="context-section-item">
                  <button
                    type="button"
                    aria-expanded={isOpen}
                    className="flex w-full cursor-pointer items-start gap-2 text-left"
                    onClick={() => onToggleExpand(key)}
                  >
                    <span className="mt-0.5 tabular-nums text-muted-foreground">{index + 1}</span>
                    <span className="min-w-0 flex-1 space-y-0.5">
                      <span className="block font-medium">{displayTitle}</span>
                      {metaLine && <span className="block truncate text-muted-foreground">{metaLine}</span>}
                      {segmentSummary && !isOpen && (
                        <span
                          className="block truncate text-[11px] text-primary/90"
                          data-testid="context-section-segment-summary"
                        >
                          {segmentSummary}
                        </span>
                      )}
                      {!freehandAgy && section.delivery && (
                        <span className="block text-primary">
                          {t(`delivery.${section.delivery}`, { defaultValue: section.delivery })}
                        </span>
                      )}
                      {section.omitted && (
                        <span className="block text-amber-700 dark:text-amber-300">
                          {omissionLabel(section.kind, section.omitted, t)}
                        </span>
                      )}
                      {!isOpen && section.text.trim() && (
                        <span className="line-clamp-2 block text-muted-foreground">{section.text.slice(0, 240)}</span>
                      )}
                    </span>
                    {section.tokens != null && (
                      <span className="shrink-0 tabular-nums text-muted-foreground">
                        ≈ {section.tokens.toLocaleString()}
                      </span>
                    )}
                    <ChevronDown className={`mt-0.5 size-4 shrink-0 transition-transform ${isOpen ? "rotate-180" : ""}`} />
                  </button>
                  {isOpen && (
                    <div>
                      <ContextSectionBody section={section} />
                      <div className="mt-1.5 flex flex-wrap items-center gap-1">
                        <Button
                          type="button"
                          variant="ghost"
                          size="xs"
                          onClick={() => handleCopyFull(section.text)}
                        >
                          <Copy />
                          {t("copyFull")}
                        </Button>
                        {cardOriginUrl && (
                          <a
                            href={cardOriginUrl}
                            target="_blank"
                            rel="noreferrer"
                            className="inline-flex h-6 items-center gap-1 rounded-md px-2 text-xs text-primary hover:bg-accent"
                          >
                            <ArrowUpRight className="size-3" />
                            {t("openSource")}
                          </a>
                        )}
                        {section.messageId && onJump && (
                          <Button
                            type="button"
                            variant="ghost"
                            size="xs"
                            onClick={() => onJump(section.messageId!.split("/tool/")[0])}
                          >
                            <ArrowUpRight />
                            {t("jump")}
                          </Button>
                        )}
                        {section.kind !== "draft" && (
                          <Button
                            type="button"
                            variant="ghost"
                            size="xs"
                            onClick={() => onEditSection(section)}
                          >
                            <SlidersHorizontal />
                            {t("adjust")}
                          </Button>
                        )}
                      </div>
                    </div>
                  )}
                </div>
              );
            })}
          </section>
        ))}
      </div>
    </>
  );
}

const toggled = (items: string[], id: string) =>
  items.includes(id) ? items.filter(item => item !== id) : [...items, id];

function Adjustments({
  preview,
  baseline,
  draft,
  serverChanged,
  updateDraft,
  onDiscardDraft,
  focusMessageId,
  focusTools,
  onClearFocus,
  labels,
  nodes,
  busy,
  save,
}: {
  preview: ContextPreview;
  baseline: ContextPolicy;
  draft: AdjustDraft;
  serverChanged: boolean;
  updateDraft: (next: Omit<AdjustDraft, "dirty">) => void;
  onDiscardDraft: () => void;
  focusMessageId: string | null;
  focusTools: { query: string; nonce: number } | null;
  onClearFocus: () => void;
  labels: Record<string, string>;
  nodes?: MessageNodeDto[];
  busy: boolean;
  save: (policy: ContextPolicy, alsoApplyTo: string[]) => void;
}) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const { policy, variables, hint, alsoApplyTo } = draft;
  const [search, setSearch] = React.useState("");
  const [limit, setLimit] = React.useState(30);
  const [toolsOpen, setToolsOpen] = React.useState(focusTools !== null);
  const [toolFilter, setToolFilter] = React.useState(focusTools?.query ?? "");

  React.useEffect(() => {
    if (focusTools !== null) {
      setToolsOpen(true);
      setToolFilter(focusTools.query);
    }
  }, [focusTools]);

  const tools = React.useMemo(
    () => [...new Set([...preview.tools, ...baseline.disabledTools, ...policy.disabledTools])],
    [preview.tools, baseline.disabledTools, policy.disabledTools],
  );
  const enabledToolCount = tools.filter(name => !policy.disabledTools.includes(name)).length;
  const visibleTools = React.useMemo(() => {
    const term = toolFilter.trim().toLowerCase();
    return term ? tools.filter(name => name.toLowerCase().includes(term)) : tools;
  }, [toolFilter, tools]);

  const history = React.useMemo(() => {
    const messages = new Map<string, string>();
    if (preview.role === "main" && nodes) {
      for (const node of nodes) {
        const message = node.messages[node.selectIndex] ?? node.messages[0];
        if (!message || message.isContextCheckpoint) continue;
        const text = message.parts.map(p => (p.type === "text" ? p.text : `[${p.type}]`)).join(" ");
        const roleLabel = formatRoleOrTitle(message.role, false, t);
        messages.set(message.id, `${roleLabel} · ${text}`);
      }
    } else {
      for (const section of preview.sections) {
        if (section.messageId && section.kind !== "tool_group") {
          const title = formatRoleOrTitle(section.title, false, t);
          messages.set(section.messageId, `${title} · ${section.text}`);
        }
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
    const extra = [...policy.excluded, ...Object.keys(policy.corrections)];
    for (const id of extra) if (!rows.has(id)) rows.set(id, t("otherVersion"));
    const term = search.trim().toLowerCase();
    const filtered = [...rows].filter(
      ([id, text]) => !term || id.toLowerCase().includes(term) || text.toLowerCase().includes(term),
    );
    if (!focusMessageId) return filtered;
    const focusParent = focusMessageId.split("/tool/")[0];
    return filtered.sort(([idA], [idB]) => {
      const rank = (id: string) => (id === focusMessageId ? 0 : id.split("/tool/")[0] === focusParent ? 1 : 2);
      return rank(idA) - rank(idB);
    });
  }, [focusMessageId, nodes, policy.corrections, policy.excluded, preview.role, preview.sections, search, t]);

  function change(patch: Partial<ContextPolicy>) {
    updateDraft({ policy: { ...policy, ...patch }, variables, hint, alsoApplyTo });
  }

  const varsCheck = parseJsonObject(variables);
  const hintCheck = parsePositiveIntHint(hint);
  const alreadyDefault = isDraftAtDefaults(draft);
  const hasChanges = draft.dirty;
  const saveUnavailable = busy || !hasChanges || !varsCheck.ok || !hintCheck.ok;
  const resetUnavailable = busy || alreadyDefault;
  const clearsFreehand =
    preview.role === "main" &&
    Boolean(preview.freehand?.active || preview.freehand?.pending) &&
    (!hasChanges || hasNonHintPolicyChange(draft, baseline));
  const hasTemporaryRules = Object.keys(baseline.temporary ?? {}).length > 0;

  function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    if (busy) {
      toast.info(t("freehand.busy"));
      return;
    }
    if (!varsCheck.ok) {
      toast.error(t("badVariables"));
      return;
    }
    if (!hintCheck.ok) {
      toast.error(t("badHint"));
      return;
    }
    if (!hasChanges) {
      toast.info(t("noUnsavedChanges"));
      return;
    }
    save({ ...policy, compressionHint: hintCheck.value, variables: varsCheck.value }, alsoApplyTo);
  }

  function handleReset() {
    if (busy) {
      toast.info(t("freehand.busy"));
      return;
    }
    if (alreadyDefault) {
      toast.info(t("alreadyDefault"));
      return;
    }
    updateDraft({
      policy: {
        ...policy,
        prompt: null,
        disabledTools: [],
        excluded: [],
        corrections: {},
        compressionHint: null,
        variables: {},
      },
      variables: "{}",
      hint: "",
      alsoApplyTo: [],
    });
  }

  const otherRoles = Object.entries(labels).filter(([id]) => id !== preview.role);
  return (
    <form onSubmit={handleSubmit} className="flex min-h-0 flex-1 flex-col gap-2 text-sm" data-testid="context-adjustments">
      <fieldset
        disabled={busy}
        className="min-h-0 min-w-0 flex-1 space-y-3 overflow-y-auto p-1 text-xs [overflow-wrap:anywhere]"
      >
        {serverChanged && (
          <div
            role="status"
            className="rounded-lg border border-amber-500/35 bg-amber-500/10 px-2.5 py-1.5 text-xs text-amber-800 dark:text-amber-200"
            data-testid="context-draft-server-changed"
          >
            {t("draftServerChanged")}
          </div>
        )}
        {focusMessageId && (
          <div
            className="flex items-center justify-between gap-2 rounded-lg border bg-primary/5 px-2.5 py-1.5"
            data-testid="context-focus-banner"
          >
            <span className="font-medium text-primary">{t("focusBanner")}</span>
            <Button type="button" size="xs" variant="outline" onClick={onClearFocus}>
              {t("showAllAdjustments")}
            </Button>
          </div>
        )}
        <p className="leading-relaxed text-muted-foreground">{t("scope", { role: labels[preview.role] ?? preview.role })}</p>
        {!focusMessageId && (
          <>
            {!preview.role.startsWith("expert:") && (
              <label className="block space-y-1">
                <span className="font-medium">{t("hint")}</span>
                <Input
                  type="number"
                  min={1}
                  max={2147483647}
                  placeholder={t("automatic")}
                  className="h-8"
                  value={hint}
                  aria-invalid={!hintCheck.ok || undefined}
                  onChange={e => updateDraft({ policy, variables, hint: e.target.value, alsoApplyTo })}
                />
                <span className="block text-muted-foreground">{t("hintHelp")}</span>
              </label>
            )}
            <div className="space-y-2">
              <label className="flex items-center gap-2 font-medium">
                <input
                  type="checkbox"
                  checked={policy.prompt != null}
                  onChange={e => change({ prompt: e.target.checked ? defaultMainPromptForPreview(preview) : null })}
                />
                {t("prompt")}
              </label>
              {policy.prompt != null && (
                <Textarea
                  aria-label={t("prompt")}
                  rows={4}
                  value={policy.prompt}
                  onChange={e => change({ prompt: e.target.value })}
                />
              )}
            </div>
            <label className="block space-y-1">
              <span className="font-medium">{t("variables")}</span>
              <Textarea
                rows={3}
                value={variables}
                className="font-mono text-xs"
                spellCheck={false}
                aria-invalid={!varsCheck.ok || undefined}
                onChange={e => updateDraft({ policy, variables: e.target.value, hint, alsoApplyTo })}
              />
            </label>
            {tools.length > 0 && (
              <details
                className="space-y-2 rounded-lg border p-2"
                open={toolsOpen}
                onToggle={e => setToolsOpen(e.currentTarget.open)}
                data-testid="context-adjust-tools"
              >
                <summary className="cursor-pointer font-medium">
                  {t("toolsSummary", { enabled: enabledToolCount, total: tools.length })}
                </summary>
                <p className="text-muted-foreground">{t("toolsHint")}</p>
                {(tools.length > 4 || toolFilter.length > 0) && (
                  <Input
                    type="search"
                    className="h-7 text-xs"
                    placeholder={t("toolsFilter")}
                    aria-label={t("toolsFilter")}
                    value={toolFilter}
                    onChange={e => setToolFilter(e.target.value)}
                  />
                )}
                <div className="grid gap-2 sm:grid-cols-2">
                  {visibleTools.map(name => {
                    const enabled = !policy.disabledTools.includes(name);
                    return (
                      <label className="flex items-start gap-2" key={name}>
                        <input
                          type="checkbox"
                          checked={enabled}
                          onChange={() =>
                            change({
                              disabledTools: enabled
                                ? [...policy.disabledTools, name]
                                : policy.disabledTools.filter(item => item !== name),
                            })
                          }
                        />
                        {name}
                      </label>
                    );
                  })}
                </div>
              </details>
            )}
          </>
        )}
        {!!history.length || !!search ? (
          <details className="space-y-2 rounded-lg border p-2" open>
            <summary className="cursor-pointer font-medium">
              {t("history")} · {t("changes", { excluded: policy.excluded.length, corrected: Object.keys(policy.corrections).length })}
            </summary>
            <p className="text-muted-foreground">{t("historyHelp")}</p>
            <Input
              type="search"
              className="h-7 text-xs"
              placeholder={t("filter")}
              aria-label={t("filter")}
              value={search}
              onChange={e => {
                setSearch(e.target.value);
                setLimit(30);
              }}
            />
            {history.slice(0, limit).map(([id, text]) => {
              const excluded = policy.excluded.includes(id);
              const parent = id.split("/tool/")[0];
              const group = parent !== id;
              const parentExcluded = group && policy.excluded.includes(parent);
              const focused = focusMessageId === id;
              return (
                <div
                  className={`space-y-1 border-t pt-2 ${group ? "ml-3 border-l pl-2" : ""} ${focused ? "rounded bg-primary/5 p-1.5" : ""}`}
                  key={id}
                >
                  <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
                    <label className="flex items-center gap-1">
                      <input
                        type="checkbox"
                        checked={excluded || parentExcluded}
                        disabled={parentExcluded}
                        onChange={() => change({ excluded: toggled(policy.excluded, id) })}
                      />
                      {t(parentExcluded ? "reasons.excluded" : group ? "excludeToolGroup" : "exclude")}
                    </label>
                    <span className="text-muted-foreground">{id.slice(0, 8)}</span>
                    {!group && (
                      <Button
                        type="button"
                        size="xs"
                        variant="secondary"
                        disabled={excluded}
                        onClick={() => {
                          const corrections = { ...policy.corrections };
                          if (id in corrections) delete corrections[id];
                          else corrections[id] = "";
                          change({ corrections });
                        }}
                      >
                        {t(id in policy.corrections ? "undoCorrection" : "correct")}
                      </Button>
                    )}
                  </div>
                  <details open={focused}>
                    <summary className="cursor-pointer truncate">{text.slice(0, 180)}</summary>
                    <p className="select-text whitespace-pre-wrap p-1">{text}</p>
                  </details>
                  {!group && id in policy.corrections && (
                    <Textarea
                      aria-label={t("correct")}
                      value={policy.corrections[id]}
                      required
                      disabled={excluded}
                      onChange={e => change({ corrections: { ...policy.corrections, [id]: e.target.value } })}
                    />
                  )}
                </div>
              );
            })}
            {history.length > limit && (
              <Button type="button" size="xs" variant="outline" onClick={() => setLimit(limit + 30)}>
                {t("more")}
              </Button>
            )}
          </details>
        ) : null}
        {!focusMessageId && otherRoles.length > 0 && (
          <details className="space-y-2 rounded-lg border p-2">
            <summary className="cursor-pointer font-medium">
              {t("alsoApply")} · {alsoApplyTo.length}
            </summary>
            <p className="text-muted-foreground">{t("alsoHelp")}</p>
            <div className="grid gap-2 sm:grid-cols-2">
              {otherRoles.map(([id, name]) => (
                <label className="flex items-center gap-2" key={id}>
                  <input
                    type="checkbox"
                    checked={alsoApplyTo.includes(id)}
                    onChange={() => updateDraft({ policy, variables, hint, alsoApplyTo: toggled(alsoApplyTo, id) })}
                  />
                  {name}
                </label>
              ))}
            </div>
          </details>
        )}
      </fieldset>
      {clearsFreehand && (
        <p className="text-xs text-amber-700 dark:text-amber-300" data-testid="context-edit-clears-freehand">
          {t("editClearsFreehand")}
        </p>
      )}
      {hasTemporaryRules && (
        <p className="text-xs text-muted-foreground" data-testid="context-reset-keeps-rules">
          {t("resetKeepsRules")}
        </p>
      )}
      <div className="flex flex-wrap justify-end gap-2">
        {hasChanges && (
          <Button
            type="button"
            variant="ghost"
            size="sm"
            disabled={busy}
            data-testid="context-discard-draft"
            onClick={onDiscardDraft}
          >
            {t("discardDraft")}
          </Button>
        )}
        <Button
          type="button"
          variant="outline"
          size="sm"
          aria-disabled={resetUnavailable ? "true" : undefined}
          className={resetUnavailable ? "opacity-50" : undefined}
          onClick={handleReset}
        >
          {t("reset")}
        </Button>
        <Button
          type="submit"
          size="sm"
          aria-disabled={saveUnavailable ? "true" : undefined}
          className={saveUnavailable ? "opacity-50" : undefined}
        >
          {t("apply")}
        </Button>
      </div>
    </form>
  );
}

export function ContextManager({
  conversationId,
  branch,
  target,
  draft,
  nodes,
  busy,
  close,
  onSend,
  onJump,
  onCheckpoints,
  onUsage,
  onCompress,
  freehandAgy,
  compactSupported,
  onAppSummary,
  expectedWorkspace,
  binding,
  historyStatus,
  historyChoice,
  onHistoryChoice,
  onReviewPending,
  onCancelSend,
  historyItemChanged,
  reviewingQuestion,
  contextDisplayToggle,
}: ManagerProps) {
  const { t } = useTranslation("page", { keyPrefix: "context" });
  const { t: workspaceText } = useTranslation("input", { keyPrefix: "workspace" });
  const [selecting, setSelecting] = React.useState(false);
  const reconnect = onHistoryChoice && (target.reconnect || selecting);
  const held = typeof reconnect === "object" ? reconnect : undefined;
  const [opening] = React.useState(() => binding && expectedWorkspace ? { binding, expectedWorkspace } : null);
  const linked = useQuery({
    queryKey: ["context-binding", conversationId, opening?.binding.operation],
    queryFn: () => afterBinding(opening!.expectedWorkspace, opening!.binding),
    enabled: !!opening,
    retry: false,
    gcTime: 0,
    staleTime: Infinity,
  });
  const waiting = !!binding || (!!opening && !linked.isSuccess);
  const destination = opening ? linked.data : expectedWorkspace;
  const [tab, setTab] = React.useState<Tab>(target.tab);
  const initialRole = target.role ?? "main";
  const [role, setRole] = React.useState(initialRole);
  const [pending, setPending] = React.useState(false);
  const [uiError, setUiError] = React.useState<ContextUiError | null>(null);
  const mountedRef = React.useRef(true);
  React.useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  // Composition view state lifted to ContextManager so tab switches preserve anchor/expanded/filter,
  // while role switches reset cleanly.
  const [grouped, setGrouped] = React.useState(false);
  const [filter, setFilter] = React.useState("");
  const [expandedKeys, setExpandedKeys] = React.useState<Set<string>>(() => new Set());
  const [focusState, setFocusState] = React.useState<{
    key: string;
    messageId: string | null;
    tools: { query: string; nonce: number } | null;
  } | null>(null);

  const path = `conversations/${conversationId}/context`;
  const roles = useQuery({
    queryKey: ["context-roles", path],
    queryFn: ({ signal }) => api.get<Record<string, string>>(`${path}/roles`, { signal, cache: "no-store", retry: 0 }),
    gcTime: 0,
    staleTime: Infinity,
    retry: false,
  });
  const labels: Record<string, string> = { main: t("main") };
  if (initialRole === "companion") labels.companion = t("companion");
  for (const [key, name] of Object.entries(roles.data ?? {})) {
    if (key === "main") continue;
    labels[key] =
      key === "companion"
        ? [t("companion"), name].filter(Boolean).join(" · ")
        : key === "expert:00000000-0000-0000-0000-000000000000"
          ? t("generic")
          : t("expert", { name });
  }

  const managed = !!freehandAgy && role === "main";
  const parts = role === initialRole ? draft : [];
  const ticketChoice = role === "main" && destination ? historyChoice : undefined;
  const preview = useQuery({
    queryKey: ["context-preview", path, role, managed, destination, ticketChoice],
    queryFn: ({ signal }) =>
      api.post<ContextPreview>(`${path}/preview`, {
        role, parts, expectedWorkspace: destination,
        ...(ticketChoice && { historyChoice: ticketChoice }),
        ...(ticketChoice?.mode === "SELECTED" && { historySelection: ticketChoice.selected }),
      }, { signal, cache: "no-store", retry: 0 }),
    enabled: tab !== "records" && !waiting && !reconnect,
    gcTime: 0,
    staleTime: Infinity,
    retry: false,
  });
  const data = preview.data;

  const branchScope = React.useMemo(() => resolveBranchScope(nodes, branch), [branch, nodes]);
  const adjustDraftKey = React.useMemo(
    () => contextAdjustDraftKey(conversationId, role, branchScope),
    [branchScope, conversationId, role],
  );
  const currentPolicy = React.useMemo(() => normalizePolicy(data?.policy), [data?.policy]);
  const [local, setDraftState, isCurrentDraft] = usePanelDraft<StoredContextAdjustDraft>(
    adjustDraftKey,
    { persist: true },
  );
  // Keep the original policy for the server's conflict check even after visiting another view or reload.
  const serverPolicy = local?.baseline ?? currentPolicy;
  const baseDraft = React.useMemo(() => createAdjustDraft(serverPolicy), [serverPolicy]);
  const activeDraft = local?.draft ?? baseDraft;
  const dirty = activeDraft.dirty;
  const serverChanged = Boolean(
    dirty && data && stableJson(currentPolicy) !== stableJson(serverPolicy),
  );
  const focusMessageId =
    focusState?.key === adjustDraftKey ? focusState.messageId : (local?.focusMessageId ?? null);
  const focusTools =
    focusState?.key === adjustDraftKey
      ? focusState.tools
      : local?.focusToolQuery != null
        ? { query: local.focusToolQuery, nonce: 0 }
        : null;

  function updateAdjustDraft(next: Omit<AdjustDraft, "dirty">) {
    const candidate: AdjustDraft = { ...next, dirty: false };
    setDraftState(
      isDraftDirty(candidate, serverPolicy)
        ? {
            baseline: serverPolicy,
            draft: { ...candidate, dirty: true },
            focusMessageId,
            focusToolQuery: focusTools ? focusTools.query : null,
          }
        : undefined,
    );
  }

  function discardAdjustDraft() {
    if (pending) return;
    setDraftState(undefined);
    setFocusState({ key: adjustDraftKey, messageId: null, tools: null });
    setUiError(null);
  }

  function classifyError(kind: "load" | "save" | "send" | "memory", error: unknown): ContextUiError {
    const titleKey =
      kind === "load"
        ? "errors.loadTitle"
        : kind === "save"
          ? "errors.saveTitle"
          : kind === "send"
            ? "errors.sendTitle"
            : "errors.memoryTitle";
    const title = t(titleKey);
    if (error instanceof ApiError) {
      if (error.code === 409) {
        return { title, detail: t("errors.staleDetail") };
      }
      const fallback = kind === "load" ? t("errors.genericDetail") : busy ? t("errors.busyDetail") : t("writeFailed");
      const extra = [error.code, error.errorCode, error.message].filter(Boolean).join(" · ");
      return { title, detail: extra ? `${fallback}\n${extra}` : fallback };
    }
    if (busy) {
      return { title, detail: t("errors.busyDetail") };
    }
    const baseDetail = kind === "load" ? t("errors.genericDetail") : t("writeFailed");
    const detail = error instanceof Error && error.message ? `${error.message}\n${baseDetail}` : baseDetail;
    return { title, detail };
  }

  const current = initialRole === role;
  const selectionChanged = ticketChoice?.mode === "SELECTED" && data &&
    data.historyPreview?.selectionStamp !== ticketChoice.selectionStamp;
  const sendingAllowed =
    current && !!onSend && !!parts.length && !!data?.token && !selectionChanged &&
    !waiting && !busy && !pending && !preview.isFetching && !preview.error;

  function switchRole(nextRole: string) {
    if (nextRole === role || pending) return;
    setRole(nextRole);
    setGrouped(false);
    setFilter("");
    setExpandedKeys(new Set());
    setUiError(null);
  }

  function switchTab(nextTab: Tab) {
    if (nextTab === tab) return;
    setUiError(null);
    setTab(nextTab);
  }

  function handleEditSection(section: ContextSection) {
    setUiError(null);
    let nextMessageId: string | null = null;
    let nextTools: { query: string; nonce: number } | null = null;
    if (section.messageId) {
      nextMessageId = section.messageId;
    } else if (section.kind === "tools" || section.kind === "tool") {
      const allTools = [...new Set([...(data?.tools ?? []), ...serverPolicy.disabledTools, ...activeDraft.policy.disabledTools])];
      const title = section.title.trim();
      const matched = title !== "" && allTools.some(name => name.toLowerCase().includes(title.toLowerCase()));
      nextTools = { query: matched ? title : "", nonce: Date.now() };
    }
    setFocusState({ key: adjustDraftKey, messageId: nextMessageId, tools: nextTools });
    if (local) {
      setDraftState({
        ...local,
        focusMessageId: nextMessageId,
        focusToolQuery: nextTools ? nextTools.query : null,
      });
    }
    setTab("adjust");
  }

  function toggleExpand(key: string) {
    setExpandedKeys(currentKeys => {
      const next = new Set(currentKeys);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  }

  async function run(kind: "save" | "send" | "memory", action: () => Promise<void>) {
    setPending(true);
    setUiError(null);
    try {
      await action();
    } catch (error) {
      const classified = classifyError(kind, error);
      if (mountedRef.current) setUiError(classified);
      toast.error(classified.title);
    } finally {
      if (mountedRef.current) setPending(false);
    }
  }

  function savePolicy(policy: ContextPolicy, alsoApplyTo: string[]) {
    void run("save", async () => {
      await api.put(`${path}/policy`, { role, previous: serverPolicy, policy, alsoApplyTo }, { retry: 0 });
      toast.success(t("saved"));
      if (isCurrentDraft()) setDraftState(undefined);
      if (!mountedRef.current) return;
      setFocusState({ key: adjustDraftKey, messageId: null, tools: null });
      setTab("preview");
      await preview.refetch();
    });
  }

  const loadError = preview.error ? classifyError("load", preview.error) : null;
  const activeError = uiError ?? loadError;
  const showMeter = tab === "preview" && !role.startsWith("expert:");
  const showFreehandCard =
    !managed &&
    data?.freehand != null &&
    (data.freehand.active ||
      Boolean(data.freehand.pending) ||
      data.freehand.canUndo ||
      Boolean(data.freehand.retainedDisplay));

  if (reconnect && nodes && destination && onHistoryChoice) {
    const attached = held && "messageId" in held ? held.messageId : undefined;
    return (
      <Dialog open onOpenChange={open => { if (!open) close(); }}>
        <DialogContent className="flex h-[min(90dvh,50rem)] min-w-0 flex-col gap-2 p-3 sm:max-w-2xl sm:p-4">
          <HistorySelection
            key={held?.runId ?? (attached || "draft")}
            path={path}
            nodes={nodes}
            target={destination}
            parts={held ? "parts" in held ? held.parts : [] : draft}
            question={attached}
            choice={held ? undefined : historyChoice}
            pending={waiting}
            nextQuestion={!held && !reviewingQuestion}
            changedItem={historyItemChanged}
            previous={held && (held.workspace ?? null)}
            onSubmit={onHistoryChoice}
            onCancelSend={held ? onCancelSend : undefined}
            cancel={() => target.reconnect ? close() : setSelecting(false)}
          />
        </DialogContent>
      </Dialog>
    );
  }

  return (
    <Dialog open onOpenChange={open => { if (!open) close(); }}>
      <DialogContent
        className="flex h-[min(90dvh,50rem)] min-w-0 flex-col gap-2.5 p-3 sm:max-w-2xl sm:p-4"
        data-testid="context-manager"
      >
        <DialogHeader className="items-start gap-1 pr-7">
          <DialogTitle className="flex w-full flex-wrap items-center justify-between gap-2 text-base">
            <span>{t("title")}</span>
            {tab !== "records" && (
              <select
                aria-label={t("role")}
                className="max-w-[65%] rounded-md border bg-background px-2 py-1 text-xs font-normal"
                value={role}
                onChange={e => switchRole(e.target.value)}
              >
                {Object.entries(labels).map(([id, name]) => (
                  <option key={id} value={id}>
                    {name}
                  </option>
                ))}
              </select>
            )}
          </DialogTitle>
          <DialogDescription className="sr-only">{t("scope", { role: labels[role] })}</DialogDescription>
        </DialogHeader>
        <div className="flex flex-wrap items-center gap-1 border-b pb-1.5">
          {(["preview", "records", "adjust"] as const).map(key => (
            <Button
              variant={tab === key ? "default" : "ghost"}
              size="sm"
              key={key}
              aria-pressed={tab === key}
              onClick={() => switchTab(key)}
            >
              {t(key)}
              {key === "adjust" && dirty && (
                <span
                  className="ml-1 inline-block size-1.5 rounded-full bg-current"
                  aria-label={t("unsavedMark")}
                  data-testid="context-adjust-dirty-dot"
                />
              )}
            </Button>
          ))}
          {role === "main" && onHistoryChoice && (
            <Button variant="ghost" size="sm" disabled={waiting || pending}
              onClick={onReviewPending ?? (() => setSelecting(true))}>
              {workspaceText("reconnect")}
            </Button>
          )}
          {tab !== "records" && (
            <Button
              aria-label={t("refresh")}
              size="icon-sm"
              variant="ghost"
              className="ml-auto"
              disabled={preview.isFetching || pending || waiting}
              onClick={() => {
                setUiError(null);
                void preview.refetch();
              }}
            >
              <RefreshCw className={preview.isFetching ? "animate-spin" : ""} />
            </Button>
          )}
        </div>
        {waiting && tab !== "records" ? (
          <div role="status" className="text-sm">
            {workspaceText(linked.isError ? "preview_failed" : "wait_preview")}
          </div>
        ) : tab === "records" ? (
          <ContextJournal
            path={path}
            initialAnchor={target.anchor}
            labels={{ ...labels, compression: t("compress") }}
            onCheckpoints={onCheckpoints}
            onJump={onJump}
          />
        ) : (
          <>
            {activeError && <ErrorBanner error={activeError} />}
            {ticketChoice && (
              <p role="status" className="text-xs">
                {workspaceText(selectionChanged ? "review" : ticketChoice.mode === "SELECTED" ? "next_selected" : "next_current")}
              </p>
            )}
            {role === "main" && historyStatus && destination && (
              <div className="space-y-1 text-xs">
                <p>{workspaceText(`history.${historyStatus}`)}</p>
                <WorkspaceDestination target={destination} />
              </div>
            )}
            {preview.error ? null : preview.isFetching || !data ? (
              <p role="status" className="text-xs text-muted-foreground">
                {t("loading")}
              </p>
            ) : (
              <>
                {showMeter && <Meter meter={data.meter} />}
                {tab === "preview" && data.scriptChanges && <ScriptChanges changes={data.scriptChanges} />}
                {tab === "preview" ? (
                  <Composition
                    preview={data}
                    freehandAgy={managed}
                    grouped={grouped}
                    setGrouped={setGrouped}
                    filter={filter}
                    setFilter={setFilter}
                    expandedKeys={expandedKeys}
                    onToggleExpand={toggleExpand}
                    onJump={role === "main" ? onJump : undefined}
                    onEditSection={handleEditSection}
                    onRecords={() => switchTab("records")}
                  >
                    {busy && (managed || showFreehandCard) && <p role="status">{t("freehand.busy")}</p>}
                    {managed ? (
                      <section className="space-y-1.5 rounded-lg border p-2.5" data-testid="freehand-antigravity">
                        <h3 className="text-sm font-semibold">{t("freehand.managed")}</h3>
                        <p>{t("freehand.auto")}</p>
                        <p>{t("freehand.request")}</p>
                        {!compactSupported && <p className="text-muted-foreground">{t("freehand.no_compact")}</p>}
                        <p className="text-muted-foreground">{t("freehand.summary_hint")}</p>
                        <div className="flex flex-wrap gap-1.5">
                          <Button
                            size="sm"
                            variant="outline"
                            disabled={!compactSupported || !onCompress || busy || pending}
                            onClick={onCompress}
                          >
                            {t("freehand.compact")}
                          </Button>
                          <Button
                            size="sm"
                            variant="outline"
                            disabled={!onAppSummary || busy || pending}
                            onClick={() => {
                              if (onAppSummary) void run("memory", onAppSummary);
                            }}
                          >
                            {t("freehand.summary")}
                          </Button>
                        </div>
                        {!onAppSummary && <p className="text-muted-foreground">{t("freehand.summary_unavailable")}</p>}
                      </section>
                    ) : (
                      showFreehandCard &&
                      data.freehand && (
                        <FreehandMemoryCard
                          memory={data.freehand}
                          busy={busy || pending}
                          contextDisplayToggle={contextDisplayToggle}
                          onChange={action =>
                            void run("memory", async () => {
                              await api.post<FreehandMemorySummary>(
                                `conversations/${conversationId}/freehand/memory/${action}`,
                                undefined,
                                { retry: 0 },
                              );
                              toast.success(t(action === "undo" ? "freehand.undone" : "freehand.restored"));
                              await preview.refetch();
                            })
                          }
                        />
                      )
                    )}
                  </Composition>
                ) : (
                  <Adjustments
                    key={adjustDraftKey}
                    preview={data}
                    baseline={serverPolicy}
                    draft={activeDraft}
                    serverChanged={serverChanged}
                    updateDraft={updateAdjustDraft}
                    onDiscardDraft={discardAdjustDraft}
                    focusMessageId={focusMessageId}
                    focusTools={focusTools}
                    onClearFocus={() => {
                      setFocusState({ key: adjustDraftKey, messageId: null, tools: null });
                      if (local) {
                        setDraftState({
                          ...local,
                          focusMessageId: null,
                          focusToolQuery: null,
                        });
                      }
                    }}
                    labels={labels}
                    nodes={nodes}
                    busy={busy || pending}
                    save={savePolicy}
                  />
                )}
              </>
            )}
            {tab === "preview" && (
              <div className="flex flex-wrap items-center gap-1">
                {dirty && current && onSend && !!parts.length && <div className="flex w-full flex-wrap items-center gap-2 text-xs">
                  <span className="flex-1">{t("sendSaved")}</span>
                  <Button size="sm" variant="outline" disabled={busy || pending || !data} onClick={() => {
                    const variables = parseJsonObject(activeDraft.variables);
                    const hint = parsePositiveIntHint(activeDraft.hint);
                    if (!variables.ok || !hint.ok) {
                      switchTab("adjust");
                      toast.error(t(!variables.ok ? "badVariables" : "badHint"));
                      return;
                    }
                    savePolicy({ ...activeDraft.policy, compressionHint: hint.value, variables: variables.value }, activeDraft.alsoApplyTo);
                  }}>{t("savePreview")}</Button>
                </div>}
                {current && onSend && !!parts.length && data && !data.token && (
                  <span className="w-full text-xs text-muted-foreground">{t("unavailable")}</span>
                )}
                {current && onUsage && (
                  <Button variant="ghost" size="sm" onClick={onUsage}>
                    <BarChart3 />
                    {t("usage")}
                  </Button>
                )}
                {current && !managed && onCompress && (
                  <Button size="sm" variant="outline" disabled={busy || pending} onClick={onCompress}>
                    <Shrink />
                    {t("compress")}
                  </Button>
                )}
                {current && !managed && data?.cli && onAppSummary && (
                  <Button
                    size="sm"
                    variant="outline"
                    disabled={busy || pending}
                    onClick={() => void run("memory", onAppSummary)}
                  >
                    <Shrink />
                    {t("freehand.summary")}
                  </Button>
                )}
                {current && onSend && (
                  <Button
                    size="sm"
                    className="ml-auto"
                    disabled={!sendingAllowed}
                    onClick={() =>
                      void run("send", async () => {
                        await onSend(data!.token!);
                        close();
                      })
                    }
                  >
                    <Send />
                    {t(dirty ? "sendCurrentPreview" : "send")}
                  </Button>
                )}
              </div>
            )}
          </>
        )}
      </DialogContent>
    </Dialog>
  );
}
