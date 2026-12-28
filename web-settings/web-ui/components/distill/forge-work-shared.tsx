import * as React from "react";
import {
  AlertTriangle,
  Check,
  Copy,
  FileSearch,
  History,
} from "lucide-react";

import i18n from "~/i18n";
import { Button } from "~/components/ui/button";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import type { DistillBlock, DistillStyleSummary } from "@overlay/lib/distill-types";
import type { DistillTrialTask } from "@overlay/lib/distill-trial";
import type {
  ForgeChoice,
  ForgeCommand,
  ForgeDictionary,
  ForgeDraft,
  ForgeErrorText,
  ForgeEvidence,
  ForgeFreshness,
  ForgeSource,
  ForgeSpan,
  ForgeStep,
  ForgeStyle,
  ForgeWorkBindings,
} from "@overlay/lib/distill-session";
import { assessForgeStep } from "@overlay/lib/distill-session";
import zhCNWork from "@overlay/locales/zh-CN/distill-forge-work.json";
import enUSWork from "@overlay/locales/en-US/distill-forge-work.json";

export const FORGE_WORK_NS = "distillForgeWork";

if (!i18n.hasResourceBundle("zh-CN", FORGE_WORK_NS)) {
  i18n.addResourceBundle("zh-CN", FORGE_WORK_NS, zhCNWork, true, true);
}
if (!i18n.hasResourceBundle("en-US", FORGE_WORK_NS)) {
  i18n.addResourceBundle("en-US", FORGE_WORK_NS, enUSWork, true, true);
}

export function tWork(
  zh: boolean,
  key: string,
  options?: Record<string, unknown>,
): string {
  const fixed = i18n.getFixedT(zh ? "zh-CN" : "en-US", FORGE_WORK_NS);
  return String(fixed(key, options as never));
}

export function tx(zh: boolean, zhText: string, enText: string): string {
  return zh ? zhText : enText;
}

export type ForgeMethodId =
  | "extract"
  | "blend"
  | "condense"
  | "generalize"
  | "heart"
  | "branch"
  | "feedback"
  | "compare"
  | "temper";

export interface ForgeMethodMeta {
  id: ForgeMethodId;
  nameZh: string;
  nameEn: string;
  taglineZh: string;
  taglineEn: string;
  subtitleZh: string;
  subtitleEn: string;
}

export const FORGE_METHOD_META: Record<ForgeMethodId, ForgeMethodMeta> = {
  extract: {
    id: "extract",
    nameZh: "提炼",
    nameEn: "Extract",
    taglineZh: "读书取写法",
    taglineEn: "Learn from books",
    subtitleZh: "从小说里提炼一份文风",
    subtitleEn: "Distill a writing style from prose",
  },
  blend: {
    id: "blend",
    nameZh: "合炼",
    nameEn: "Blend",
    taglineZh: "融入新写法",
    taglineEn: "Mix in new craft",
    subtitleZh: "把别的写法融进一份文风",
    subtitleEn: "Weave other craft into a primary style",
  },
  condense: {
    id: "condense",
    nameZh: "精炼",
    nameEn: "Condense",
    taglineZh: "删繁去重",
    taglineEn: "Trim redundancy",
    subtitleZh: "删掉重复的话，留住意思",
    subtitleEn: "Cut repetition while keeping meaning",
  },
  generalize: {
    id: "generalize",
    nameZh: "化炼",
    nameEn: "Generalize",
    taglineZh: "去掉背景",
    taglineEn: "Lift the setting",
    subtitleZh: "去掉时代和题材，只留笔法",
    subtitleEn: "Remove era and setting, keep the craft",
  },
  heart: {
    id: "heart",
    nameZh: "心炼",
    nameEn: "Heart",
    taglineZh: "凭感觉写",
    taglineEn: "Write by feel",
    subtitleZh: "从一句感觉写出文风",
    subtitleEn: "Grow a style from a feeling or image",
  },
  branch: {
    id: "branch",
    nameZh: "衍炼",
    nameEn: "Branch",
    taglineZh: "生出分支",
    taglineEn: "Grow a branch",
    subtitleZh: "原稿不动，往新方向长一份",
    subtitleEn: "Keep the parent intact, grow a new direction",
  },
  feedback: {
    id: "feedback",
    nameZh: "逆炼",
    nameEn: "Feedback",
    taglineZh: "按意见改",
    taglineEn: "Revise by notes",
    subtitleZh: "在正文上批注，让文风照着改",
    subtitleEn: "Annotate prose to calibrate the style",
  },
  compare: {
    id: "compare",
    nameZh: "对炼",
    nameEn: "Compare",
    taglineZh: "两份对比",
    taglineEn: "Side-by-side",
    subtitleZh: "比一比几份文风差在哪",
    subtitleEn: "See where styles agree and diverge",
  },
  temper: {
    id: "temper",
    nameZh: "淬炼",
    nameEn: "Temper",
    taglineZh: "出题考它",
    taglineEn: "Stress-test it",
    subtitleZh: "多写几题，看文风哪里不灵",
    subtitleEn: "Test across prompts to spot weak rules",
  },
};

export function getMethodMeta(method: string): ForgeMethodMeta {
  if (method in FORGE_METHOD_META) {
    return FORGE_METHOD_META[method as ForgeMethodId];
  }
  return {
    id: "heart",
    nameZh: method,
    nameEn: method,
    taglineZh: "",
    taglineEn: "",
    subtitleZh: "",
    subtitleEn: "",
  };
}

// ---- Dictionary-backed labels, whitelist, warnings, errors, block & trait names ----

const BUILTIN_BLOCK_KEYS = new Set([
  "positioning",
  "narration",
  "prose",
  "description",
  "dialogue",
  "examples",
  "format",
]);

const SYNTHETIC_TRAIT_KEYS = new Set([
  "unstructured",
  "preamble",
  "unknown_heading",
]);

const ENUM_VALUE_DETAIL_KEYS = new Set([
  "cause",
  "status",
  "violation",
  "escalated",
  "locked",
  "hasLockedTarget",
]);

export function translateBlockTitle(
  block: { title?: string | null; key?: string | null } | null | undefined,
  zh: boolean,
): string {
  const title = block?.title?.trim();
  if (title) return title;
  const key = block?.key?.trim().toLowerCase();
  if (key && BUILTIN_BLOCK_KEYS.has(key)) {
    return tWork(zh, `common.blocks.${key}`);
  }
  return tWork(zh, "common.untitledBlock");
}

export function resolveBlockNameById(
  blockId: string | null | undefined,
  blocks: readonly DistillBlock[] | null | undefined,
  zh: boolean,
): string {
  if (!blockId) return tWork(zh, "common.untitledBlock");
  const normalized = blockId.trim().toLowerCase();
  const matched = blocks?.find(
    (b) => b.id === blockId || (b.key && b.key.toLowerCase() === normalized),
  );
  if (matched) return translateBlockTitle(matched, zh);
  if (BUILTIN_BLOCK_KEYS.has(normalized)) {
    return tWork(zh, `common.blocks.${normalized}`);
  }
  return tWork(zh, "common.untitledBlock");
}

export function translatePieceTrait(trait: string | null | undefined, zh: boolean): string {
  const trimmed = trait?.trim() ?? "";
  if (!trimmed) return "";
  const lower = trimmed.toLowerCase();
  if (SYNTHETIC_TRAIT_KEYS.has(lower)) {
    return tWork(zh, `common.traits.${lower}`);
  }
  return trimmed;
}

export function translateItemKind(kind: string | null | undefined, zh: boolean): string {
  const key = (kind ?? "").trim().toLowerCase();
  if (
    key === "major" ||
    key === "minor" ||
    key === "compatible" ||
    key === "unassigned" ||
    key === "group" ||
    key === "dependency" ||
    key === "dimension" ||
    key === "finding" ||
    key === "change" ||
    key === "evidence"
  ) {
    return tWork(zh, `common.itemKind.${key}`);
  }
  return tWork(zh, "common.itemKind.change");
}

export function translateStepKind(kind: string | null | undefined, zh: boolean): string {
  const key = (kind ?? "").trim().toLowerCase();
  const known = [
    "explore",
    "compose",
    "find_evidence",
    "analyze_blend",
    "extract_prose",
    "revise",
    "derive_task",
    "compare",
    "write",
    "write_original",
    "rewrite",
    "diagnose",
    "revise_and_retest",
    "generate_tasks",
    "edit",
    "apply",
    "materials",
  ];
  if (known.includes(key)) {
    return tWork(zh, `common.stepKind.${key}`);
  }
  return tWork(zh, "common.stepKind.revise");
}

export function translateStepStatus(status: string | null | undefined, zh: boolean): string {
  const key = (status ?? "").trim().toLowerCase();
  if (
    key === "queued" ||
    key === "running" ||
    key === "done" ||
    key === "partial" ||
    key === "failed" ||
    key === "stopped" ||
    key === "unconfirmed"
  ) {
    return tWork(zh, `common.status.${key}`);
  }
  return "";
}

export function resolveAllowedDetailKeys(
  dictionary: ForgeDictionary | null | undefined,
  method: string,
  stepKind: string,
  itemKind: string,
): string[] {
  if (!dictionary?.allowed) return [];
  const exact = dictionary.allowed[`${method}/${stepKind}/${itemKind}`];
  if (Array.isArray(exact)) return exact;
  const wildcard = dictionary.allowed[`${method}/${stepKind}/*`];
  if (Array.isArray(wildcard)) return wildcard;
  return [];
}

function parseNonNegativeInt(raw: string | undefined): number | null {
  if (!raw || !/^\d+$/.test(raw.trim())) return null;
  const n = Number.parseInt(raw.trim(), 10);
  return Number.isSafeInteger(n) && n >= 0 ? n : null;
}

export interface FormattedDetailEntry {
  key: string;
  label: string;
  value: string;
}

export function formatAllowedDetails(
  details: Record<string, string> | null | undefined,
  dictionary: ForgeDictionary | null | undefined,
  method: string,
  stepKind: string,
  itemKind: string,
  zh: boolean,
): FormattedDetailEntry[] {
  if (!details || !dictionary) return [];
  const allowed = resolveAllowedDetailKeys(dictionary, method, stepKind, itemKind);
  if (allowed.length === 0) return [];

  const out: FormattedDetailEntry[] = [];
  const isTemperFinding =
    method === "temper" && stepKind === "diagnose" && itemKind === "finding";
  let emittedTaskCount = false;

  for (const key of allowed) {
    if (isTemperFinding && (key === "matchedTasks" || key === "completedTasks")) {
      if (emittedTaskCount) continue;
      emittedTaskCount = true;
      const matched = parseNonNegativeInt(details.matchedTasks);
      const completed = parseNonNegativeInt(details.completedTasks);
      if (matched !== null && completed !== null && completed > 0) {
        const countText =
          matched === 1
            ? tWork(zh, "common.taskCountsOne")
            : tWork(zh, "common.taskCountsMany", { matched, completed });
        const label =
          dictionary.labels.matchedTasks ??
          dictionary.labels.completedTasks ??
          "";
        out.push({ key: "taskCounts", label, value: countText });
      }
      continue;
    }

    const rawVal = details[key]?.trim();
    if (!rawVal) continue;

    if (key === "hasLockedTarget") {
      if (rawVal.toLowerCase() !== "true") continue;
      const translated =
        dictionary.values["hasLockedTarget:true"] ??
        tWork(zh, "common.hasLockedTarget");
      const label = dictionary.labels[key] ?? "";
      out.push({ key, label, value: translated });
      continue;
    }

    if (ENUM_VALUE_DETAIL_KEYS.has(key)) {
      const translated =
        dictionary.values[`${key}:${rawVal}`] ??
        dictionary.values[`${key}:${rawVal.toLowerCase()}`];
      if (!translated) continue;
      const label = dictionary.labels[key] ?? "";
      out.push({ key, label, value: translated });
      continue;
    }

    const label = dictionary.labels[key];
    if (!label) continue;
    out.push({ key, label, value: rawVal });
  }

  return out;
}

export function translateWarningFromDictionary(
  warning: string,
  dictionary: ForgeDictionary | null | undefined,
  zh: boolean,
): string {
  const trimmed = warning.trim();
  const colonIdx = trimmed.indexOf(":");
  const baseCode = (colonIdx >= 0 ? trimmed.slice(0, colonIdx) : trimmed).toLowerCase();
  if (dictionary?.warnings) {
    const exact = dictionary.warnings[baseCode];
    if (exact) return exact;
    if (dictionary.warnings.unknown) return dictionary.warnings.unknown;
  }
  return tWork(zh, "common.stepWarningGeneric");
}

export function resolveErrorPresentation(
  step: Pick<ForgeStep, "status" | "errorCode" | "errorHttpStatus" | "canRetryNonStream">,
  dictionary: ForgeDictionary | null | undefined,
  zh: boolean,
): ForgeErrorText {
  const errors = dictionary?.errors;
  const rawCode = (step.errorCode ?? "").trim();
  const colonIdx = rawCode.indexOf(":");
  const baseCode = (colonIdx >= 0 ? rawCode.slice(0, colonIdx) : rawCode).toLowerCase();

  if (step.status === "unconfirmed") {
    if (errors?.unconfirmed_result) return errors.unconfirmed_result;
    if (errors?.unconfirmed_steps) return errors.unconfirmed_steps;
    return {
      title: tWork(zh, "common.errors.unconfirmedTitle"),
      reason: tWork(zh, "common.errors.unconfirmedReason"),
      actionLabel: tWork(zh, "common.errors.unconfirmedAction"),
      action: "confirm",
    };
  }

  if (step.status === "stopped") {
    if (errors?.stopped_by_user) return errors.stopped_by_user;
    return {
      title: tWork(zh, "common.errors.stoppedTitle"),
      reason: tWork(zh, "common.errors.stoppedReason"),
      actionLabel: tWork(zh, "common.errors.stoppedAction"),
      action: "retry",
    };
  }

  if (errors) {
    if (step.canRetryNonStream && errors.retry_non_stream) {
      return errors.retry_non_stream;
    }
    if (baseCode && errors[baseCode]) {
      return errors[baseCode];
    }
    const status = step.errorHttpStatus ?? null;
    if (status === 401 && errors.http_401) return errors.http_401;
    if (status === 403 && errors.http_403) return errors.http_403;
    if (status === 429 && errors.http_429) return errors.http_429;
    if (status !== null && status >= 500 && status <= 599 && errors.http_5xx) {
      return errors.http_5xx;
    }
    if (errors.unknown) return errors.unknown;
  }

  return {
    title: tWork(zh, "common.errors.unknownTitle"),
    reason: tWork(zh, "common.errors.unknownReason"),
    actionLabel: tWork(zh, "common.errors.unknownAction"),
    action: "retry",
  };
}

// ---- Suggested short name ----

export function resolveSuggestedSaveName(
  step: ForgeStep,
  draft: ForgeDraft,
  styles: readonly DistillStyleSummary[],
  method: string,
  zh: boolean,
): string {
  const meta = getMethodMeta(method);
  const methodLabel = zh ? meta.nameZh : meta.nameEn;
  const primarySource = draft.sources[0];
  const sourceName = primarySource
    ? sourceDisplayName(primarySource, styles, 0, zh).trim()
    : "";
  const originalStyleName = step.original?.name?.trim() || "";

  const rawSuggested = step.output?.suggestedName?.trim() ?? "";
  if (rawSuggested) {
    const singleLine = rawSuggested.replace(/[\r\n]+/g, " ").trim();
    const chars = Array.from(singleLine);
    const trimmed = chars.length > 12 ? chars.slice(0, 12).join("").trim() : singleLine;
    if (
      trimmed &&
      trimmed !== sourceName &&
      trimmed !== originalStyleName
    ) {
      return trimmed;
    }
  }

  if (sourceName) {
    return `${sourceName} · ${methodLabel}`;
  }
  return `${tWork(zh, "common.newStylePrefix")} · ${methodLabel}`;
}

// ---- Shared feedback readiness predicate (matches Kotlin ForgeDraft.hasFeedback) ----

export function hasDraftFeedback(draft: ForgeDraft): boolean {
  if (draft.feedback.trim().length > 0) return true;
  if (draft.direction.trim().length > 0) return true;
  if (draft.intent.trim().length > 0) return true;
  if (draft.choices.length > 0) return true;
  return draft.marks.some(
    (m) =>
      m.kind === "comment" ||
      m.kind === "keep" ||
      m.kind === "delete" ||
      (m.comment ?? "").trim().length > 0,
  );
}

// ---- Assessment & Step Selection ----

const ANALYSIS_STEP_KINDS = new Set(["analyze_blend", "compare", "diagnose"]);
const RESULT_PRODUCING_KINDS = new Set([
  "compose",
  "revise",
  "revise_and_retest",
  "edit",
  "apply",
]);

export function getLatestAttemptsByUnit(
  steps: readonly ForgeStep[],
  kinds?: readonly string[],
): ForgeStep[] {
  const byUnit = new Map<string, ForgeStep>();
  const order: string[] = [];

  for (const step of steps) {
    if (kinds && !kinds.includes(step.kind)) continue;
    const unitKey = step.runId && step.unitKey ? `${step.runId}::${step.unitKey}` : step.id;
    const prev = byUnit.get(unitKey);
    if (!prev) {
      byUnit.set(unitKey, step);
      order.push(unitKey);
    } else if (
      step.attempt > prev.attempt ||
      (step.attempt === prev.attempt && step.seq >= prev.seq)
    ) {
      byUnit.set(unitKey, step);
    }
  }

  return order.map((k) => byUnit.get(k)!).sort((a, b) => a.seq - b.seq);
}

export function findLatestAttemptStep(
  steps: readonly ForgeStep[],
  kinds: readonly string[],
  selectedStepId?: string | null,
): ForgeStep | null {
  if (selectedStepId) {
    const exact = steps.find((s) => s.id === selectedStepId && kinds.includes(s.kind));
    if (exact) return exact;
  }
  const latestUnits = getLatestAttemptsByUnit(steps, kinds);
  return latestUnits.length > 0 ? latestUnits[latestUnits.length - 1] : null;
}

export function isUsableAnalysisStep(step: ForgeStep): boolean {
  if (step.status !== "done" && step.status !== "partial") return false;
  if (!step.output) return false;
  const assessment = assessForgeStep(step);
  if (ANALYSIS_STEP_KINDS.has(step.kind)) {
    return assessment.canUseAnalysis;
  }
  if (step.kind === "revise") {
    return (
      assessment.usableItemIds.length > 0 ||
      assessment.canConcludeEmpty ||
      assessment.canSave
    );
  }
  return true;
}

export function findActiveAnalysisStep(
  steps: readonly ForgeStep[],
  draft: ForgeDraft,
  kinds: readonly string[],
  selectedStepId?: string | null,
): ForgeStep | null {
  const candidates = getLatestAttemptsByUnit(steps, kinds).filter(isUsableAnalysisStep);
  if (selectedStepId) {
    const picked = candidates.find((s) => s.id === selectedStepId);
    if (picked) return picked;
  }
  if (draft.analysisId) {
    const byDraft = candidates.find((s) => s.id === draft.analysisId);
    if (byDraft) return byDraft;
  }
  return candidates.length > 0 ? candidates[candidates.length - 1] : null;
}

export function isReadableResultStep(step: ForgeStep): boolean {
  if (step.status !== "done" && step.status !== "partial") return false;
  if (step.output?.style) return true;
  if (RESULT_PRODUCING_KINDS.has(step.kind) && Boolean(step.output?.text?.trim())) {
    return true;
  }
  return false;
}

export function findResultSteps(steps: readonly ForgeStep[]): ForgeStep[] {
  return steps.filter(isReadableResultStep);
}

export function findActiveResultStep(
  steps: readonly ForgeStep[],
  draft: ForgeDraft,
  selectedStepId?: string | null,
): ForgeStep | null {
  const readable = findResultSteps(steps);
  if (selectedStepId) {
    const picked = readable.find((s) => s.id === selectedStepId);
    if (picked) return picked;
  }
  if (draft.resultId) {
    const byDraft = readable.find((s) => s.id === draft.resultId);
    if (byDraft) return byDraft;
  }
  for (let i = readable.length - 1; i >= 0; i -= 1) {
    if (readable[i].output?.style) return readable[i];
  }
  return readable.length > 0 ? readable[readable.length - 1] : null;
}

// ---- Safe data constructors & utilities ----

export function makeForgeSource(input: {
  kind: "style" | "prose" | "prompt" | "text";
  styleId?: string;
  revision?: number;
  versionId?: string | null;
  candidateId?: string | null;
  blockIds?: string[] | null;
  name?: string;
  text?: string;
  materialId?: string | null;
  jobId?: string | null;
  ranges?: ForgeSpan[];
  stepId?: string | null;
}): ForgeSource {
  const source: ForgeSource = {
    styleId: input.styleId ?? "",
    revision: input.revision ?? 0,
    kind: input.kind,
    name: input.name ?? "",
    text: input.text ?? "",
    ranges: input.ranges ?? [],
  };
  if (input.versionId) source.versionId = input.versionId;
  if (input.candidateId) source.candidateId = input.candidateId;
  if (input.blockIds !== undefined && input.blockIds !== null) {
    source.blockIds = input.blockIds;
  }
  if (input.materialId) source.materialId = input.materialId;
  if (input.jobId) source.jobId = input.jobId;
  if (input.stepId) source.stepId = input.stepId;
  return source;
}

export function makeForgeSpan(input: {
  blockId: string;
  start: number;
  end: number;
  quote: string;
  kind: "lock" | "delete" | "keep" | "comment";
  comment?: string;
}): ForgeSpan {
  return {
    blockId: input.blockId,
    start: input.start,
    end: input.end,
    quote: input.quote,
    kind: input.kind,
    comment: input.comment ?? "",
  };
}

export function makeForgeChoice(input: {
  id: string;
  choice: string;
  comment?: string;
  stepId?: string | null;
}): ForgeChoice {
  const out: ForgeChoice = {
    id: input.id,
    choice: input.choice,
    comment: input.comment ?? "",
  };
  if (input.stepId) out.stepId = input.stepId;
  return out;
}

export function sourceDisplayName(
  source: ForgeSource,
  styles: readonly DistillStyleSummary[],
  index: number,
  zh: boolean,
): string {
  const explicit = source.name?.trim();
  if (explicit) return explicit;
  const styleId = source.styleId?.trim();
  if (styleId) {
    const matched = styles.find((item) => item.id === styleId);
    if (matched?.name?.trim()) return matched.name.trim();
  }
  const kind = source.kind ?? "style";
  if (kind === "prose") return tx(zh, `正文 ${index + 1}`, `Prose ${index + 1}`);
  if (kind === "prompt") return tx(zh, `提示词 ${index + 1}`, `Prompt ${index + 1}`);
  if (kind === "text") return tx(zh, `文本 ${index + 1}`, `Text ${index + 1}`);
  return tx(zh, `文风 ${index + 1}`, `Style ${index + 1}`);
}

export function styleBlocksToText(
  style: ForgeStyle | null | undefined,
  editsByBlock?: Record<string, string> | null,
): string {
  if (!style) return "";
  const hasEdits = Boolean(editsByBlock && Object.keys(editsByBlock).length > 0);
  if (!hasEdits && style.rendered?.trim()) return style.rendered;
  const blocks = style.blocks ?? [];
  return blocks
    .filter((block) => block.enabled !== false)
    .map((block) => {
      const content = (editsByBlock?.[block.id] ?? block.content).trim();
      if (!content) return "";
      const title = block.title?.trim();
      return title ? `## ${title}\n${content}` : content;
    })
    .filter(Boolean)
    .join("\n\n");
}

export function styleBlocksToRawMarkdown(
  blocks: readonly DistillBlock[],
  editsByBlock?: Record<string, string> | null,
): string {
  return blocks
    .filter((block) => block.enabled !== false)
    .map((block) => {
      const content = editsByBlock?.[block.id] ?? block.content;
      const title = block.title?.trim();
      return title ? `## ${title}\n\n${content}` : content;
    })
    .join("\n\n");
}

export function snapUtf16Offset(text: string, offset: number, expandForward: boolean): number {
  const clamped = Math.max(0, Math.min(text.length, offset));
  if (clamped <= 0 || clamped >= text.length) return clamped;
  const code = text.charCodeAt(clamped);
  const prev = text.charCodeAt(clamped - 1);
  if (prev >= 0xd800 && prev <= 0xdbff && code >= 0xdc00 && code <= 0xdfff) {
    return expandForward ? clamped + 1 : clamped - 1;
  }
  return clamped;
}

export function countVisibleChars(text: string): number {
  if (!text) return 0;
  const stripped = text
    .replace(/```[^\n]*/g, "")
    .replace(/!?\[([^\]]*)\]\([^)]*\)/g, "$1")
    .replace(/^[ \t]*(?:#{1,6}[ \t]+|>[ \t]?|[-*+][ \t]+|\d+\.[ \t]+)/gm, "")
    .replace(/^[ \t]*(?:[-*_][ \t]*){3,}$/gm, "")
    .replace(/\*\*|__|~~|`/g, "")
    .replace(/(^|[\s(])[*_](?=\S)|(?<=\S)[*_](?=[\s).,!?;:]|$)/g, "$1")
    .replace(/\s+/g, "");
  return Array.from(stripped).length;
}

export function countStyleVisibleChars(
  blocks: readonly DistillBlock[],
  editsByBlock?: Record<string, string> | null,
): number {
  return blocks
    .filter((block) => block.enabled !== false)
    .reduce((sum, block) => sum + countVisibleChars(editsByBlock?.[block.id] ?? block.content), 0);
}

// ---- Simple line diff ----

export interface DiffLine {
  kind: "same" | "removed" | "added";
  text: string;
}

export function computeSimpleLineDiff(beforeText: string, afterText: string): DiffLine[] {
  const a = beforeText.split("\n");
  const b = afterText.split("\n");
  if (beforeText === afterText) {
    return a.map((text) => ({ kind: "same", text }));
  }

  let prefix = 0;
  const minLen = Math.min(a.length, b.length);
  while (prefix < minLen && a[prefix] === b[prefix]) {
    prefix += 1;
  }

  let suffix = 0;
  while (
    suffix < a.length - prefix &&
    suffix < b.length - prefix &&
    a[a.length - 1 - suffix] === b[b.length - 1 - suffix]
  ) {
    suffix += 1;
  }

  const out: DiffLine[] = [];
  for (let i = 0; i < prefix; i += 1) {
    out.push({ kind: "same", text: a[i] });
  }

  const midA = a.slice(prefix, a.length - suffix);
  const midB = b.slice(prefix, b.length - suffix);

  if (midA.length * midB.length > 40_000) {
    for (const text of midA) out.push({ kind: "removed", text });
    for (const text of midB) out.push({ kind: "added", text });
  } else {
    const m = midA.length;
    const n = midB.length;
    const cols = n + 1;
    const dp = new Int32Array((m + 1) * cols);
    for (let i = m - 1; i >= 0; i -= 1) {
      for (let j = n - 1; j >= 0; j -= 1) {
        dp[i * cols + j] =
          midA[i] === midB[j]
            ? dp[(i + 1) * cols + (j + 1)] + 1
            : Math.max(dp[(i + 1) * cols + j], dp[i * cols + (j + 1)]);
      }
    }
    let i = 0;
    let j = 0;
    while (i < m && j < n) {
      if (midA[i] === midB[j]) {
        out.push({ kind: "same", text: midA[i] });
        i += 1;
        j += 1;
      } else if (dp[(i + 1) * cols + j] >= dp[i * cols + (j + 1)]) {
        out.push({ kind: "removed", text: midA[i] });
        i += 1;
      } else {
        out.push({ kind: "added", text: midB[j] });
        j += 1;
      }
    }
    while (i < m) {
      out.push({ kind: "removed", text: midA[i] });
      i += 1;
    }
    while (j < n) {
      out.push({ kind: "added", text: midB[j] });
      j += 1;
    }
  }

  for (let i = a.length - suffix; i < a.length; i += 1) {
    out.push({ kind: "same", text: a[i] });
  }
  return out;
}

export function getEffectiveTasks(
  draft: ForgeDraft,
  selectedIds?: ReadonlySet<string> | null,
): DistillTrialTask[] {
  const list = draft.tasks ?? [];
  if (!selectedIds || selectedIds.size === 0) return list;
  return list.filter((task) => selectedIds.has(task.id));
}

export function selectResultStepInWork(
  ui: ForgeWorkBindings,
  draftResultId: string | null | undefined,
  nextStepId: string,
): void {
  ui.updateWork(null, (w) => ({ ...w, selectedStepId: nextStepId }));
  if (draftResultId && draftResultId !== nextStepId) {
    ui.updateWork(draftResultId, (w) => ({ ...w, selectedStepId: nextStepId }));
  }
  ui.updateWork(nextStepId, (w) => ({ ...w, selectedStepId: nextStepId }));
}

// ---- Missing-target focus hook ----

export function useMissingTarget(
  ui: ForgeWorkBindings,
  sectionId: string,
  ref: React.RefObject<HTMLElement | null>,
  onMatch?: (itemId: string | null | undefined) => void,
): boolean {
  const [highlighted, setHighlighted] = React.useState(false);
  const onMatchRef = React.useRef(onMatch);
  onMatchRef.current = onMatch;

  React.useEffect(() => {
    if (ui.missingTarget?.sectionId !== sectionId) return;
    const itemId = ui.missingTarget.itemId;
    onMatchRef.current?.(itemId);
    const node = ref.current;
    if (node) {
      node.scrollIntoView({ behavior: "smooth", block: "center" });
      if (
        node instanceof HTMLTextAreaElement ||
        node instanceof HTMLInputElement ||
        node instanceof HTMLSelectElement
      ) {
        node.focus({ preventScroll: true });
      }
    }
    setHighlighted(true);
    ui.consumeTarget();
    const timer = window.setTimeout(() => setHighlighted(false), 2000);
    return () => window.clearTimeout(timer);
  }, [ref, sectionId, ui]);

  return highlighted;
}

// ---- Shared theme-tokenized UI building blocks ----

export function SectionHeader({
  title,
  hint,
  action,
  className,
}: {
  title: React.ReactNode;
  hint?: React.ReactNode;
  action?: React.ReactNode;
  className?: string;
}) {
  return (
    <div
      className={cn(
        "flex flex-wrap items-baseline justify-between gap-2 pt-1",
        className,
      )}
    >
      <div className="flex flex-wrap items-baseline gap-2">
        <h3 className="text-[14.5px] leading-[19px] font-semibold text-foreground">
          {title}
        </h3>
        {hint ? (
          <span className="text-xs font-normal text-muted-foreground">{hint}</span>
        ) : null}
      </div>
      {action ? <div className="shrink-0">{action}</div> : null}
    </div>
  );
}

export function SegmentSwitch<T extends string>({
  options,
  value,
  onChange,
  className,
}: {
  options: ReadonlyArray<{ value: T; label: string }>;
  value: T;
  onChange: (next: T) => void;
  className?: string;
}) {
  return (
    <div
      role="tablist"
      className={cn(
        "flex h-8 w-full items-stretch rounded-lg bg-muted p-0.5 text-[13px]",
        className,
      )}
    >
      {options.map((opt) => {
        const active = opt.value === value;
        return (
          <button
            key={opt.value}
            type="button"
            role="tab"
            aria-selected={active}
            onClick={() => onChange(opt.value)}
            className={cn(
              "flex-1 truncate rounded-md px-2 font-medium transition-colors",
              active
                ? "bg-background text-foreground shadow-2xs"
                : "text-muted-foreground hover:text-foreground",
            )}
          >
            {opt.label}
          </button>
        );
      })}
    </div>
  );
}

export function InlineErrorCard({
  error,
  zh,
  defaultExpanded = false,
  className,
}: {
  error: ForgeErrorText;
  zh: boolean;
  defaultExpanded?: boolean;
  className?: string;
}) {
  const [expanded, setExpanded] = React.useState(defaultExpanded);

  return (
    <div
      role="alert"
      className={cn(
        "rounded-lg bg-muted/60 px-3 py-2.5 text-[13.5px] leading-[21px] text-foreground",
        className,
      )}
    >
      <button
        type="button"
        aria-expanded={expanded}
        onClick={() => setExpanded((v) => !v)}
        className="flex w-full items-center gap-2 text-left font-semibold"
      >
        <span className="size-2 shrink-0 rounded-full bg-destructive" aria-hidden="true" />
        <span className="min-w-0 flex-1 break-words">{error.title}</span>
        <span className="shrink-0 text-xs font-medium text-primary">
          {expanded ? tWork(zh, "common.hideFix") : tWork(zh, "common.howToFix")}
        </span>
      </button>
      {expanded ? (
        <div className="mt-1.5 space-y-1 pl-4 text-xs leading-relaxed text-muted-foreground">
          <p className="whitespace-pre-wrap break-words select-text">{error.reason}</p>
          {error.actionLabel ? (
            <p className="font-medium text-foreground">{error.actionLabel}</p>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}

export function FreshnessBanner({
  freshness,
  blocks,
  tasks,
  zh,
}: {
  freshness: ForgeFreshness | null | undefined;
  blocks?: readonly DistillBlock[] | null;
  tasks?: readonly DistillTrialTask[] | null;
  zh: boolean;
}) {
  if (!freshness || freshness.fresh) return null;

  let detail = "";
  const reason = freshness.reason ?? "";
  if (reason === "content" && freshness.blockId) {
    const blockName = resolveBlockNameById(freshness.blockId, blocks, zh);
    detail = tWork(zh, "common.freshness.contentBlock", { block: blockName });
  } else if (reason === "task" && freshness.taskId) {
    const taskTitle =
      tasks?.find((t) => t.id === freshness.taskId)?.title?.trim() ||
      tWork(zh, "tasks.title");
    detail = tWork(zh, "common.freshness.taskNamed", { task: taskTitle });
  } else if (
    reason === "source" ||
    reason === "content" ||
    reason === "range" ||
    reason === "lock" ||
    reason === "template" ||
    reason === "direction" ||
    reason === "task" ||
    reason === "identity" ||
    reason === "analysis"
  ) {
    detail = tWork(zh, `common.freshness.${reason}`);
  }

  return (
    <div
      role="status"
      className="flex items-start gap-2 rounded-lg border-l-[3px] border-l-primary bg-primary/[0.08] px-3 py-2 text-xs leading-relaxed text-foreground"
    >
      <AlertTriangle className="mt-0.5 size-3.5 shrink-0 text-primary" />
      <div className="min-w-0 flex-1 space-y-0.5">
        <p className="font-medium">{detail || tWork(zh, "common.freshness.title")}</p>
        {detail ? (
          <p className="text-muted-foreground">{tWork(zh, "common.freshness.title")}</p>
        ) : null}
      </div>
    </div>
  );
}

export function StepRoundBar({
  zh,
  label,
  steps,
  activeStepId,
  onSelect,
}: {
  zh: boolean;
  label?: string;
  steps: readonly ForgeStep[];
  activeStepId: string | null;
  onSelect: (stepId: string) => void;
}) {
  if (steps.length <= 1) return null;
  return (
    <div className="flex flex-wrap items-center gap-1.5 py-1">
      {label ? (
        <span className="mr-0.5 inline-flex items-center gap-1 text-xs text-muted-foreground">
          <History className="size-3.5" />
          {label}
        </span>
      ) : null}
      {steps.map((step, index) => {
        const selected = step.id === activeStepId;
        const statusText =
          step.status && step.status !== "done"
            ? translateStepStatus(step.status, zh)
            : "";
        return (
          <button
            key={step.id}
            type="button"
            aria-pressed={selected}
            onClick={() => onSelect(step.id)}
            className={cn(
              "inline-flex h-[30px] items-center rounded-lg px-2.5 text-[13px] font-medium transition-colors",
              selected
                ? "bg-primary/15 text-primary"
                : "bg-muted text-muted-foreground hover:text-foreground",
            )}
          >
            <span>{tWork(zh, "common.roundLabel", { n: index + 1 })}</span>
            {statusText ? <span className="ml-1 text-[11px] opacity-80">· {statusText}</span> : null}
          </button>
        );
      })}
    </div>
  );
}

export function StepPayloadNotice({
  step,
  dictionary,
  blocks,
  zh,
}: {
  step: ForgeStep | null;
  dictionary: ForgeDictionary | null | undefined;
  blocks?: readonly DistillBlock[] | null;
  zh: boolean;
}) {
  if (!step) return null;

  // Finding B: never treat streaming/queued live capture as terminal warning.
  if (step.status === "queued" || step.status === "running") {
    return null;
  }

  if (
    step.status === "failed" ||
    step.status === "unconfirmed" ||
    step.status === "stopped"
  ) {
    const error = resolveErrorPresentation(step, dictionary, zh);
    return <InlineErrorCard error={error} zh={zh} />;
  }

  const assessment = assessForgeStep(step);
  const warnings = step.output?.warnings ?? [];
  const hasMissing = assessment.missingBlockIds.length > 0;
  const hasUnchanged = assessment.unchangedItemIds.length > 0;
  const showPartialBanner = step.status === "partial" && assessment.incomplete && !hasMissing;

  if (!hasMissing && !hasUnchanged && !showPartialBanner && warnings.length === 0) {
    return null;
  }

  const missingNames = hasMissing
    ? assessment.missingBlockIds
        .map((id) => resolveBlockNameById(id, blocks ?? step.output?.style?.blocks, zh))
        .join("、")
    : "";

  const translatedWarnings = Array.from(
    new Set(warnings.map((w) => translateWarningFromDictionary(w, dictionary, zh))),
  );

  return (
    <div className="space-y-1.5 rounded-lg bg-muted/50 px-3 py-2 text-xs leading-relaxed text-muted-foreground">
      {hasMissing ? (
        <p className="font-medium text-foreground">
          {tWork(zh, "common.missingBlocksNotice", { blocks: missingNames })}
        </p>
      ) : null}
      {showPartialBanner ? (
        <p className="font-medium text-foreground">{tWork(zh, "common.partialKeptNotice")}</p>
      ) : null}
      {hasUnchanged ? (
        <p>{tWork(zh, "common.unchangedItemsNotice", { count: assessment.unchangedItemIds.length })}</p>
      ) : null}
      {translatedWarnings.map((text, index) => (
        <p key={`${index}-${text}`} className="select-text break-words">
          {text}
        </p>
      ))}
    </div>
  );
}

export function DetailMapView({
  details,
  dictionary,
  method,
  stepKind,
  itemKind,
  zh,
}: {
  details: Record<string, string> | null | undefined;
  dictionary: ForgeDictionary | null | undefined;
  method: string;
  stepKind: string;
  itemKind: string;
  zh: boolean;
}) {
  const entries = React.useMemo(
    () => formatAllowedDetails(details, dictionary, method, stepKind, itemKind, zh),
    [details, dictionary, itemKind, method, stepKind, zh],
  );

  if (entries.length === 0) return null;

  return (
    <dl className="space-y-1.5 pt-1 text-xs leading-relaxed">
      {entries.map((entry) => (
        <div key={entry.key} className="flex flex-wrap gap-x-1.5 gap-y-0.5">
          {entry.label ? (
            <dt className="font-medium text-muted-foreground">{entry.label}：</dt>
          ) : null}
          <dd className="min-w-0 flex-1 whitespace-pre-wrap break-words select-text text-foreground">
            {entry.value}
          </dd>
        </div>
      ))}
    </dl>
  );
}

export function EvidenceListView({
  evidence,
  sources,
  styles,
  zh,
  showSampleTag = false,
  onPickQuote,
}: {
  evidence: readonly ForgeEvidence[];
  sources: readonly ForgeSource[];
  styles: readonly DistillStyleSummary[];
  zh: boolean;
  showSampleTag?: boolean;
  onPickQuote?: (ev: ForgeEvidence) => void;
}) {
  const [copiedKey, setCopiedKey] = React.useState<string | null>(null);

  if (evidence.length === 0) return null;

  return (
    <div className="space-y-2">
      {evidence.map((ev, index) => {
        const srcIdx = (ev.source ?? 1) - 1;
        const srcObj = srcIdx >= 0 && srcIdx < sources.length ? sources[srcIdx] : null;
        const srcName = srcObj
          ? sourceDisplayName(srcObj, styles, srcIdx, zh)
          : ev.source && ev.source > 0
            ? tWork(zh, "common.sourceFallback", { n: ev.source })
            : tWork(zh, "common.currentDraft");
        const unverified = (ev.start ?? -1) < 0;
        const key = `${ev.source}-${ev.blockId}-${ev.start}-${index}`;

        return (
          <div
            key={key}
            className={cn(
              "space-y-1.5 border-l-2 py-1 pl-3 text-xs leading-relaxed",
              unverified ? "border-l-border" : "border-l-primary/50",
            )}
          >
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-2 text-muted-foreground">
                <span className="font-medium text-foreground">{srcName}</span>
                {unverified ? (
                  <span>{tWork(zh, "common.unverifiedQuote")}</span>
                ) : (
                  <span className="text-primary">{tWork(zh, "common.verifiedQuote")}</span>
                )}
              </div>
              <div className="flex items-center gap-1">
                {ev.quote ? (
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    className="h-6 px-2 text-[11px] text-muted-foreground hover:text-foreground"
                    onClick={async () => {
                      await copyTextToClipboard(ev.quote);
                      setCopiedKey(key);
                      window.setTimeout(() => setCopiedKey(null), 1500);
                    }}
                  >
                    {copiedKey === key ? (
                      <Check className="size-3 text-primary" />
                    ) : (
                      <Copy className="size-3" />
                    )}
                    {copiedKey === key
                      ? tWork(zh, "common.copied")
                      : tWork(zh, "common.copyQuote")}
                  </Button>
                ) : null}
                {onPickQuote ? (
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    className="h-6 px-2 text-[11px] text-muted-foreground hover:text-foreground"
                    onClick={() => onPickQuote(ev)}
                  >
                    <FileSearch className="size-3" />
                    {tWork(zh, "extract.anchorDetailTitle")}
                  </Button>
                ) : null}
              </div>
            </div>

            {ev.quote ? (
              <blockquote className="font-serif text-[15px] leading-[25px] whitespace-pre-wrap break-words select-text text-foreground">
                {ev.quote}
              </blockquote>
            ) : null}

            {ev.sample ? (
              <div className="rounded-lg bg-muted/40 px-3 py-2">
                <div className="mb-1 flex flex-wrap items-center gap-1.5 text-[11px] text-muted-foreground">
                  <span className="font-medium text-foreground">
                    {tWork(zh, "common.exampleTag")}
                  </span>
                  {showSampleTag ? (
                    <span>· {tWork(zh, "common.exampleNonTrialNote")}</span>
                  ) : null}
                </div>
                <p className="font-serif text-[15px] leading-[25px] whitespace-pre-wrap break-words select-text text-foreground">
                  {ev.sample}
                </p>
              </div>
            ) : null}

            {ev.finding ? (
              <p className="whitespace-pre-wrap break-words select-text text-xs text-muted-foreground">
                {ev.finding}
              </p>
            ) : null}
          </div>
        );
      })}
    </div>
  );
}

// ---- Safe, lightweight Markdown renderer (no raw HTML, theme tokens, select-text) ----

function renderInlineMarkdown(line: string): React.ReactNode {
  const parts: React.ReactNode[] = [];
  const regex = /(\*\*[^*]+\*\*|__[^_]+__|`[^`]+`|~~[^~]+~~|\*[^*\s][^*]*\*)/g;
  let lastIndex = 0;
  let match: RegExpExecArray | null = regex.exec(line);
  let key = 0;
  while (match) {
    if (match.index > lastIndex) {
      parts.push(line.slice(lastIndex, match.index));
    }
    const token = match[0];
    if (
      (token.startsWith("**") && token.endsWith("**")) ||
      (token.startsWith("__") && token.endsWith("__"))
    ) {
      parts.push(
        <strong key={key++} className="font-semibold text-foreground">
          {token.slice(2, -2)}
        </strong>,
      );
    } else if (token.startsWith("`") && token.endsWith("`")) {
      parts.push(
        <code key={key++} className="rounded bg-muted px-1 py-0.5 font-mono text-[0.88em]">
          {token.slice(1, -1)}
        </code>,
      );
    } else if (token.startsWith("~~") && token.endsWith("~~")) {
      parts.push(
        <del key={key++} className="text-muted-foreground opacity-80 line-through">
          {token.slice(2, -2)}
        </del>,
      );
    } else if (token.startsWith("*") && token.endsWith("*")) {
      parts.push(
        <em key={key++} className="italic">
          {token.slice(1, -1)}
        </em>,
      );
    }
    lastIndex = match.index + token.length;
    match = regex.exec(line);
  }
  if (lastIndex < line.length) {
    parts.push(line.slice(lastIndex));
  }
  return parts;
}

type MarkdownChunk =
  | { type: "code"; text: string }
  | { type: "hr" }
  | { type: "heading"; level: number; text: string }
  | { type: "quote"; text: string }
  | { type: "ul"; text: string }
  | { type: "ol"; marker: string; text: string }
  | { type: "blank" }
  | { type: "para"; text: string };

function parseSimpleMarkdown(text: string): MarkdownChunk[] {
  const lines = text.split("\n");
  const chunks: MarkdownChunk[] = [];
  let inCode = false;
  let codeLines: string[] = [];

  for (const rawLine of lines) {
    const trimmed = rawLine.trim();
    if (trimmed.startsWith("```")) {
      if (inCode) {
        chunks.push({ type: "code", text: codeLines.join("\n") });
        codeLines = [];
        inCode = false;
      } else {
        inCode = true;
      }
      continue;
    }
    if (inCode) {
      codeLines.push(rawLine);
      continue;
    }
    if (!trimmed) {
      chunks.push({ type: "blank" });
      continue;
    }
    if (/^(?:[-*_]\s*){3,}$/.test(trimmed)) {
      chunks.push({ type: "hr" });
      continue;
    }
    const hMatch = /^(#{1,6})\s+(.+)$/.exec(trimmed);
    if (hMatch) {
      chunks.push({ type: "heading", level: hMatch[1].length, text: hMatch[2] });
      continue;
    }
    if (trimmed.startsWith(">")) {
      chunks.push({ type: "quote", text: trimmed.replace(/^>\s?/, "") });
      continue;
    }
    const ulMatch = /^[-*+]\s+(.+)$/.exec(trimmed);
    if (ulMatch) {
      chunks.push({ type: "ul", text: ulMatch[1] });
      continue;
    }
    const olMatch = /^(\d+)\.\s+(.+)$/.exec(trimmed);
    if (olMatch) {
      chunks.push({ type: "ol", marker: olMatch[1], text: olMatch[2] });
      continue;
    }
    chunks.push({ type: "para", text: rawLine });
  }

  if (inCode && codeLines.length > 0) {
    chunks.push({ type: "code", text: codeLines.join("\n") });
  }

  return chunks;
}

export function SimpleMarkdownView({
  text,
  className,
}: {
  text: string;
  className?: string;
}) {
  const chunks = React.useMemo(() => parseSimpleMarkdown(text), [text]);
  return (
    <div
      className={cn(
        "space-y-1.5 text-[14.5px] leading-[23px] select-text break-words text-foreground",
        className,
      )}
    >
      {chunks.map((chunk, index) => {
        switch (chunk.type) {
          case "blank":
            return <div key={index} className="h-1.5" />;
          case "hr":
            return <hr key={index} className="my-2 border-border" />;
          case "code":
            return (
              <pre
                key={index}
                className="overflow-x-auto rounded-lg bg-muted/60 px-3 py-2 font-mono text-xs leading-relaxed whitespace-pre-wrap break-words"
              >
                {chunk.text}
              </pre>
            );
          case "heading":
            return (
              <h4
                key={index}
                className="pt-1 text-[15px] leading-[21px] font-semibold text-foreground"
              >
                {renderInlineMarkdown(chunk.text)}
              </h4>
            );
          case "quote":
            return (
              <blockquote
                key={index}
                className="border-l-2 border-primary/50 pl-3 font-serif text-muted-foreground"
              >
                {renderInlineMarkdown(chunk.text)}
              </blockquote>
            );
          case "ul":
            return (
              <div key={index} className="flex gap-2 pl-1">
                <span className="select-none text-muted-foreground">•</span>
                <span className="min-w-0 flex-1">{renderInlineMarkdown(chunk.text)}</span>
              </div>
            );
          case "ol":
            return (
              <div key={index} className="flex gap-2 pl-1">
                <span className="select-none font-medium text-muted-foreground">
                  {chunk.marker}.
                </span>
                <span className="min-w-0 flex-1">{renderInlineMarkdown(chunk.text)}</span>
              </div>
            );
          case "para":
            return <p key={index}>{renderInlineMarkdown(chunk.text)}</p>;
        }
      })}
    </div>
  );
}

export function LocalDiffView({
  beforeText,
  afterText,
  zh,
}: {
  beforeText: string;
  afterText: string;
  zh: boolean;
}) {
  const lines = React.useMemo(
    () => computeSimpleLineDiff(beforeText, afterText),
    [beforeText, afterText],
  );
  const changed = lines.some((l) => l.kind !== "same");

  if (!changed) {
    return (
      <p className="py-1.5 text-xs text-muted-foreground">
        {tWork(zh, "result.noTextDiff")}
      </p>
    );
  }

  return (
    <div className="max-h-80 overflow-y-auto rounded-lg bg-muted/30 py-1.5 text-[13.5px] leading-[22px] select-text">
      {lines.map((line, index) => (
        <div
          key={index}
          className={cn(
            "whitespace-pre-wrap break-words px-3 py-0.5",
            line.kind === "removed" && "text-muted-foreground opacity-80 line-through",
            line.kind === "added" && "bg-primary/[0.08] text-primary",
            line.kind === "same" && "text-foreground/85",
          )}
        >
          <span className="mr-2 inline-block w-3 select-none opacity-60">
            {line.kind === "removed" ? "−" : line.kind === "added" ? "+" : " "}
          </span>
          {line.text || " "}
        </div>
      ))}
    </div>
  );
}

export type OnForgeCommand = (verb: string, cmd: Partial<ForgeCommand>) => void;
