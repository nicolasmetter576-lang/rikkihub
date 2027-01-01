import * as React from "react";
import { Link } from "react-router";
import { useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ArrowRight,
  CheckCircle2,
  Copy,
  FilePenLine,
  Loader2,
  Play,
  RefreshCw,
  RotateCcw,
  Save,
  Scissors,
  Settings,
  Sparkles,
  X,
  XCircle,
} from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { CliParameters } from "~/components/input/cli-catalog";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "~/components/ui/select";
import { Textarea } from "~/components/ui/textarea";
import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import { copyTextToClipboard } from "~/lib/clipboard";
import { chatChoice, choiceDetails, isCliModel } from "~/lib/cli-models";
import { getModelDisplayName } from "~/lib/display";
import { cn } from "~/lib/utils";
import { ModelField } from "@overlay/components/settings/model-field";
import { SettingsField } from "@overlay/components/settings/settings-ui";
import { ApiError } from "~/services/api";
import { createId } from "@overlay/lib/id";
import {
  createDistillOperationId,
  distillApi,
  extractDistillErrorInfo,
} from "@overlay/lib/distill";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import {
  DISTILL_QUERY_KEYS,
  flushDistillLocalDraft,
  readDistillLocalDraft,
  scheduleDistillLocalDraft,
  useBeforeUnloadGuard,
  writeDistillLocalDraft,
} from "@overlay/lib/distill-state";
import {
  BlockedActionButton,
  DistillSegmented,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import {
  DISTILL_BUILTIN_BRIEF_ID,
  type DistillBatchOptions,
  type DistillBlock,
  type DistillBlockFormatOverride,
  type DistillExtractScopeMode,
  type DistillExtractTargetMode,
  type DistillFieldConflict,
  type DistillJob,
  type DistillJobRejectedResponse,
  type DistillJobRetryActionOptions,
  type DistillJobRetryOutcome,
  type DistillMaterial,
  type DistillMaterialRef,
  type DistillMetadataPatch,
  type DistillModelSelection,
  type DistillOutputFormat,
  type DistillRetryJobRequest,
  type DistillSourceConflict,
  type DistillSourcePaneProps,
  type DistillSourcePatch,
  type DistillStartJobRequest,
  type DistillStyleDetail,
  type DistillStyleUpdateRequest,
  type DistillTemplate,
  type DistillTemplateBlock,
  type DistillTextSelection,
  type DistillWorkspaceTab,
} from "@overlay/lib/distill-types";
import type {
  ModelChoice,
  ProviderModel,
  ReasoningLevel,
  Settings as AppSettings,
} from "@overlay/types/settings";
import {
  DistillAiSelectionDialog,
  DistillAiSelectionStatusBanner,
} from "./ai-selection-dialog";
import {
  DistillJobBanner,
  formatDistillApiError,
  isJobActiveLike,
  resolveDistillErrorMessage,
} from "./job-banner";
import { BookSourceSection, useDistillMaterials } from "./book-source";
import type {
  DistillAiSelectionStartContext,
  DistillMultiMaterialMode,
} from "./distill-extension-contracts";
import {
  estimateMultiMaterialManualBatchCount,
  estimateTokensForRanges,
  computeAllowedRanges,
  computeEffectiveMaterialRangesForRun,
  computeParticipatingMaterialsForRun,
  isTaskSamplingActive,
  sumRangeChars,
} from "./distill-ranges";
import {
  DistillDualPreviewPanel,
  normalizeOutputFormat,
} from "./template-format";

interface SourceFieldValues {
  name: string;
  sourceTitle: string;
  sourceText: string;
  sourceId: string;
  sourceVersion: number;
  extractScopeMode: DistillExtractScopeMode;
  selection: DistillTextSelection | null;
  extractTargetMode: DistillExtractTargetMode;
  /** `null` means inherit enabled blocks of the active bound template; `[]` means user unchecked all. */
  selectedBlockIds: string[] | null;
  templateId: string;
  templateSnapshot: DistillTemplate | null;
  modelConfig: DistillModelSelection | null;
  supplementText: string;
  outputFormat: DistillOutputFormat | null;
}

interface SourceCreatePlan {
  templateId: string;
  templateRevision: number;
  sourceTemplateBlockIds: string[];
  createdBlocks: DistillBlock[];
  templateToStyleIdMap: Record<string, string>;
  remappedTemplateSnapshot: DistillTemplate;
}

interface PersistedSourceDraft {
  draftVersion: 2;
  draftId: string;
  persistedStyleId: string | null;
  syncedRevision: number;
  /** Frozen edit-start baseline per field; never promoted to remote values on conflict or leave. */
  base: SourceFieldValues;
  current: SourceFieldValues;
  explicitTemplateChanged: boolean;
  /** 1-to-1 mapping from template block IDs to this style's real persisted `DistillBlock.id`s. */
  templateBlockIdMap: Record<string, string>;
  conflictedFields: string[];
  unresolvedFieldConflicts: DistillFieldConflict[];
  unresolvedSourceConflicts: DistillSourceConflict[];
  pendingCreatePlan: SourceCreatePlan | null;
  pendingCreateOperationId: string | null;
  pendingUpdateOperationId: string | null;
  dirty: boolean;
  editSeq: number;
}

type SourceRetryEditField = "model" | "stream" | "selection" | "targetBlocks" | "supplement";

interface TextChangeStep {
  start: number;
  end: number;
  insertedLength: number;
}

interface PreparedSourceUpdate {
  request: DistillStyleUpdateRequest;
  submitted: SourceFieldValues;
  submittedEditSeq: number;
  forcedFields: Set<string>;
}

const REASONING_LEVELS: readonly ReasoningLevel[] = [
  "off",
  "auto",
  "low",
  "medium",
  "high",
  "xhigh",
  "max",
];

function l(t: TFunction<"distill">, key: string, zh: string, en: string, isZh: boolean): string {
  return t(key, { defaultValue: isZh ? zh : en });
}

/** Snap a UTF-16 offset so it never splits a surrogate pair (e.g. emoji). */
function snapSurrogateOffset(text: string, offset: number, biasForward: boolean): number {
  const clamped = Math.max(0, Math.min(text.length, offset));
  if (clamped > 0 && clamped < text.length) {
    const prev = text.charCodeAt(clamped - 1);
    const curr = text.charCodeAt(clamped);
    if (prev >= 0xd800 && prev <= 0xdbff && curr >= 0xdc00 && curr <= 0xdfff) {
      return biasForward ? clamped + 1 : clamped - 1;
    }
  }
  return clamped;
}

/**
 * ProseMirror / DistillEditing StepMap position mapper for UTF-16 offsets.
 * `assoc < 0` sticks left; `assoc >= 0` sticks right.
 */
function mapUtf16Offset(offset: number, change: TextChangeStep, assoc: number): number {
  const oldEnd = change.end;
  const newEnd = change.start + change.insertedLength;
  const delta = change.insertedLength - (change.end - change.start);
  if (offset < change.start) return offset;
  if (offset > oldEnd) return offset + delta;
  if (offset === change.start && offset === oldEnd) {
    return assoc < 0 ? change.start : newEnd;
  }
  if (offset === change.start) return change.start;
  if (offset === oldEnd) return newEnd;
  return assoc < 0 ? change.start : newEnd;
}

/**
 * Map a half-open UTF-16 selection `[startOffset, endOffset)` across a real text edit without
 * literal search. Handles repeated text, newlines, surrogate pairs, and IME commits accurately.
 */
function mapSelectionRange(
  selection: DistillTextSelection,
  change: TextChangeStep,
  newText: string,
): DistillTextSelection | null {
  const normStart = Math.min(selection.startOffset, selection.endOffset);
  const normEnd = Math.max(selection.startOffset, selection.endOffset);
  if (normStart >= normEnd) return null;

  const mappedStart = mapUtf16Offset(normStart, change, 1);
  const mappedEnd = mapUtf16Offset(normEnd, change, -1);
  const rawStart = Math.max(0, Math.min(mappedStart, mappedEnd));
  const rawEnd = Math.max(rawStart, Math.max(mappedStart, mappedEnd));
  const snappedStart = snapSurrogateOffset(newText, rawStart, false);
  const snappedEnd = Math.max(snappedStart, snapSurrogateOffset(newText, rawEnd, true));

  if (snappedStart >= snappedEnd) return null;
  return {
    ...selection,
    startOffset: snappedStart,
    endOffset: snappedEnd,
  };
}

/**
 * Infer the exact UTF-16 replacement interval `[start, end) -> insertedLength` anchored by the
 * textarea's pre/post caret & selection and IME composing start (mirrors `DistillEditing.inferBufferEditDiff`).
 */
function inferTextChangeStep(
  oldText: string,
  oldSel: { start: number; end: number },
  newText: string,
  newSel: { start: number; end: number },
  composingStart: number | null,
): TextChangeStep | null {
  if (oldText === newText) return null;

  const oldMin = Math.max(0, Math.min(oldText.length, Math.min(oldSel.start, oldSel.end)));
  const oldMax = Math.max(oldMin, Math.min(oldText.length, Math.max(oldSel.start, oldSel.end)));
  const newMin = Math.max(0, Math.min(newText.length, Math.min(newSel.start, newSel.end)));
  const newMax = Math.max(newMin, Math.min(newText.length, Math.max(newSel.start, newSel.end)));

  const oldCollapsed = oldMin === oldMax;
  const newCollapsed = newMin === newMax;

  if (oldCollapsed && newCollapsed) {
    const p = oldMin;
    const q = newMin;
    if (
      q < p &&
      oldText.length - newText.length === p - q &&
      oldText.slice(0, q) === newText.slice(0, q) &&
      oldText.slice(p) === newText.slice(q)
    ) {
      return { start: q, end: p, insertedLength: 0 };
    }
    if (q === p && newText.length < oldText.length) {
      const deleted = oldText.length - newText.length;
      if (
        oldText.slice(0, p) === newText.slice(0, p) &&
        oldText.slice(p + deleted) === newText.slice(p)
      ) {
        return { start: p, end: p + deleted, insertedLength: 0 };
      }
    }
    if (
      q > p &&
      newText.length - oldText.length === q - p &&
      oldText.slice(0, p) === newText.slice(0, p) &&
      oldText.slice(p) === newText.slice(q)
    ) {
      return { start: p, end: p, insertedLength: q - p };
    }
  } else if (!oldCollapsed && newCollapsed && newMin >= oldMin) {
    const suffixLen = oldText.length - oldMax;
    if (
      newText.length - newMin === suffixLen &&
      oldText.slice(0, oldMin) === newText.slice(0, oldMin) &&
      oldText.slice(oldMax) === newText.slice(newMin)
    ) {
      return { start: oldMin, end: oldMax, insertedLength: newMin - oldMin };
    }
  }

  const compBound = composingStart !== null ? Math.max(0, composingStart) : oldMin;
  const prefixBound = Math.min(oldText.length, newText.length, oldMin, newMin, compBound);
  let prefix = 0;
  while (prefix < prefixBound && oldText.charCodeAt(prefix) === newText.charCodeAt(prefix)) {
    prefix += 1;
  }

  const maxSuffix = Math.min(oldText.length - prefix, newText.length - prefix);
  const suffixBound = Math.min(
    maxSuffix,
    Math.max(0, oldText.length - oldMax),
    Math.max(0, newText.length - newMax),
  );
  let suffix = 0;
  while (
    suffix < suffixBound &&
    oldText.charCodeAt(oldText.length - 1 - suffix) ===
      newText.charCodeAt(newText.length - 1 - suffix)
  ) {
    suffix += 1;
  }

  const replaceStart = prefix;
  const replaceEnd = oldText.length - suffix;
  const insertedLength = Math.max(0, newText.length - suffix - prefix);
  return { start: replaceStart, end: replaceEnd, insertedLength };
}

function clampSelectionToText(
  selection: DistillTextSelection | null | undefined,
  text: string,
): DistillTextSelection | null {
  if (!selection) return null;
  const startOffset = snapSurrogateOffset(
    text,
    Math.min(selection.startOffset, selection.endOffset),
    false,
  );
  const endOffset = snapSurrogateOffset(
    text,
    Math.max(selection.startOffset, selection.endOffset),
    true,
  );
  if (startOffset >= endOffset) return null;
  return { ...selection, startOffset, endOffset };
}

function isPersistedSourceDraft(value: unknown): value is PersistedSourceDraft {
  if (!value || typeof value !== "object") return false;
  const candidate = value as Partial<PersistedSourceDraft>;
  return (
    candidate.draftVersion === 2 &&
    typeof candidate.draftId === "string" &&
    candidate.base != null &&
    typeof candidate.base === "object" &&
    candidate.current != null &&
    typeof candidate.current === "object" &&
    Array.isArray(candidate.conflictedFields)
  );
}

function normalizeConflictField(field: string): string {
  switch (field) {
    case "source.selection":
      return "selection";
    case "content":
      return "source.content";
    case "title":
      return "source.title";
    default:
      return field;
  }
}

function toWireForceOverwriteFields(fields: Iterable<string>): string[] {
  const out = new Set<string>();
  for (const raw of fields) {
    const norm = normalizeConflictField(raw);
    out.add(norm);
    if (norm === "selection") {
      out.add("source.selection");
    }
  }
  return Array.from(out);
}

function mergeBlockFormatOverrides(
  base?: DistillBlockFormatOverride | null,
  overlay?: DistillBlockFormatOverride | null,
): DistillBlockFormatOverride | null {
  if (!base && !overlay) return null;
  if (!base) return overlay ? { ...overlay } : null;
  if (!overlay) return { ...base };
  return {
    writingStyle: overlay.writingStyle ?? base.writingStyle ?? null,
    headingStyle: overlay.headingStyle ?? base.headingStyle ?? null,
    customHeadingTemplate: overlay.customHeadingTemplate ?? base.customHeadingTemplate ?? null,
    showHeadingNumber: overlay.showHeadingNumber ?? base.showHeadingNumber ?? null,
    headingBodySpacing: overlay.headingBodySpacing ?? base.headingBodySpacing ?? null,
    paragraphSpacing: overlay.paragraphSpacing ?? base.paragraphSpacing ?? null,
    listStyle: overlay.listStyle ?? base.listStyle ?? null,
    includeInOutput: overlay.includeInOutput ?? base.includeInOutput ?? null,
  };
}

/**
 * Instantiate real style blocks with fresh immutable UUIDs and bind a 1-to-1 template snapshot
 * once so create, save, preview, and distill share the exact same block IDs (including custom blocks).
 */
function instantiateTemplateForCreate(
  template: DistillTemplate,
  now = Date.now(),
): SourceCreatePlan {
  const createdBlocks: DistillBlock[] = [];
  const templateToStyleIdMap: Record<string, string> = {};
  const remappedBlocks: DistillTemplateBlock[] = [];

  for (let index = 0; index < template.blocks.length; index += 1) {
    const tb = template.blocks[index];
    const styleBlockId = createId();
    templateToStyleIdMap[tb.id] = styleBlockId;
    createdBlocks.push({
      id: styleBlockId,
      key: tb.key ?? null,
      title: tb.title,
      content: "",
      enabled: tb.enabled,
      orderIndex: index,
      formatOverride: tb.formatOverride ? { ...tb.formatOverride } : null,
      origin: { templateBlockId: tb.id, sourceStyleName: "" },
      revision: 1,
      updatedAt: now,
    });
    remappedBlocks.push({
      ...tb,
      id: styleBlockId,
      tierPrompts: tb.tierPrompts ? { ...tb.tierPrompts } : undefined,
      formatOverride: tb.formatOverride ? { ...tb.formatOverride } : null,
    });
  }

  return {
    templateId: template.id,
    templateRevision: template.revision,
    sourceTemplateBlockIds: template.blocks.map((b) => b.id),
    createdBlocks,
    templateToStyleIdMap,
    remappedTemplateSnapshot: {
      ...template,
      blocks: remappedBlocks,
    },
  };
}

function matchesCreatePlan(
  plan: SourceCreatePlan | null | undefined,
  template: DistillTemplate,
): plan is SourceCreatePlan {
  if (!plan) return false;
  if (plan.templateId !== template.id || plan.templateRevision !== template.revision) return false;
  if (plan.sourceTemplateBlockIds.length !== template.blocks.length) return false;
  for (let i = 0; i < template.blocks.length; i += 1) {
    if (plan.sourceTemplateBlockIds[i] !== template.blocks[i].id) return false;
  }
  return true;
}

/** Match template block IDs onto existing style blocks by exact ID first, then unique semantic key (never title). */
function buildTemplateToExistingStyleBlockMap(
  template: DistillTemplate,
  styleBlocks: readonly DistillBlock[],
): Record<string, string> {
  const styleById = new Map(styleBlocks.map((b) => [b.id, b]));
  const keyCounts = new Map<string, number>();
  for (const sb of styleBlocks) {
    if (sb.key) keyCounts.set(sb.key, (keyCounts.get(sb.key) ?? 0) + 1);
  }
  const styleByUniqueKey = new Map<string, DistillBlock>();
  for (const sb of styleBlocks) {
    if (sb.key && keyCounts.get(sb.key) === 1) {
      styleByUniqueKey.set(sb.key, sb);
    }
  }
  const idMap: Record<string, string> = {};
  for (const tb of template.blocks) {
    const matched = styleById.get(tb.id) ?? (tb.key ? styleByUniqueKey.get(tb.key) : undefined);
    if (matched) {
      idMap[tb.id] = matched.id;
    }
  }
  return idMap;
}

// Keep template order and unmatched slots in sync with DistillPrompt.bindTemplateToStyle.
function bindTemplateToStyleBlocks(
  template: DistillTemplate,
  styleBlocks: readonly DistillBlock[] | null | undefined,
  templateBlockIdMap?: Record<string, string>,
): DistillTemplate {
  if (!styleBlocks || styleBlocks.length === 0) return template;

  const validStyleIds = new Set(styleBlocks.map((b) => b.id));
  const alignedBlocks =
    templateBlockIdMap && Object.keys(templateBlockIdMap).length > 0
      ? template.blocks.map((tb) => {
          const mappedId = templateBlockIdMap[tb.id];
          return mappedId && validStyleIds.has(mappedId) ? { ...tb, id: mappedId } : tb;
        })
      : template.blocks;

  const reserved = new Set(alignedBlocks.map((slot) => slot.id));
  const used = new Set<string>();
  const boundBlocks = alignedBlocks.map((slot) => {
    const exact = styleBlocks.find((block) => block.id === slot.id);
    const fromTemplate = styleBlocks.filter((block) => block.origin?.templateBlockId === slot.id);
    const byKey = slot.key?.trim() && alignedBlocks.filter((b) => b.key === slot.key).length === 1
      ? styleBlocks.filter((block) => block.key === slot.key)
      : [];
    const original = fromTemplate.length === 1 ? fromTemplate[0] : undefined;
    const keyed = byKey.length === 1 ? byKey[0] : undefined;
    const matched = exact ?? (original && !reserved.has(original.id) ? original :
      keyed && !reserved.has(keyed.id) ? keyed : undefined);
    if (!matched || used.has(matched.id)) return slot;
    used.add(matched.id);
    return {
      ...slot,
      id: matched.id,
      formatOverride: mergeBlockFormatOverrides(slot.formatOverride, matched.formatOverride),
    };
  });

  return {
    ...template,
    blocks: boundBlocks,
  };
}

/**
 * Resolve partial block selection IDs strictly against a bound template's real block IDs,
 * preserving template block order and never guessing custom blocks from titles.
 */
function resolveSelectedBlockIdsForTemplate(
  rawSelected: readonly string[] | null,
  boundTemplate: DistillTemplate | null,
  templateBlockIdMap?: Record<string, string>,
): string[] {
  if (!boundTemplate) return [];
  if (rawSelected === null) {
    return boundTemplate.blocks.filter((b) => b.enabled).map((b) => b.id);
  }

  const validIds = new Set(boundTemplate.blocks.map((b) => b.id));
  const keyCounts = new Map<string, number>();
  for (const b of boundTemplate.blocks) {
    if (b.key) keyCounts.set(b.key, (keyCounts.get(b.key) ?? 0) + 1);
  }
  const byUniqueKey = new Map<string, string>();
  for (const b of boundTemplate.blocks) {
    if (b.key && keyCounts.get(b.key) === 1) {
      byUniqueKey.set(b.key, b.id);
    }
  }

  const mappedSet = new Set<string>();
  for (const rawId of rawSelected) {
    if (validIds.has(rawId)) {
      mappedSet.add(rawId);
      continue;
    }
    const viaMap = templateBlockIdMap?.[rawId];
    if (viaMap && validIds.has(viaMap)) {
      mappedSet.add(viaMap);
      continue;
    }
    const viaKey = byUniqueKey.get(rawId);
    if (viaKey) {
      mappedSet.add(viaKey);
    }
  }

  return boundTemplate.blocks.filter((b) => mappedSet.has(b.id)).map((b) => b.id);
}

function remapSelectedIdsViaMap(
  selected: readonly string[] | null,
  idMap: Record<string, string>,
  validBlocks: readonly DistillBlock[],
): string[] | null {
  if (selected === null) return null;
  const validIds = new Set(validBlocks.map((b) => b.id));
  const mappedSet = new Set<string>();
  for (const id of selected) {
    const mapped = idMap[id];
    if (mapped && validIds.has(mapped)) {
      mappedSet.add(mapped);
    } else if (validIds.has(id)) {
      mappedSet.add(id);
    }
  }
  return validBlocks.filter((b) => mappedSet.has(b.id)).map((b) => b.id);
}

function resolveRawTemplate(
  templateId: string,
  explicitTemplateChanged: boolean,
  style: DistillStyleDetail | null,
  templates: readonly DistillTemplate[],
  defaultTemplateId?: string | null,
): DistillTemplate | null {
  const snapshot = style?.templateSnapshot ?? null;
  if (!explicitTemplateChanged && snapshot && snapshot.id === templateId) {
    return snapshot;
  }
  if (templateId) {
    const matched = templates.find((tpl) => tpl.id === templateId);
    if (matched) return matched;
    if (snapshot && snapshot.id === templateId) return snapshot;
  }
  if (snapshot) return snapshot;
  if (defaultTemplateId) {
    const matched = templates.find((tpl) => tpl.id === defaultTemplateId);
    if (matched) return matched;
  }
  return templates.find((tpl) => tpl.id === DISTILL_BUILTIN_BRIEF_ID) ?? templates[0] ?? null;
}

function buildBaselineValues(
  style: DistillStyleDetail | null,
  templates: readonly DistillTemplate[],
  defaultTemplateId?: string | null,
): SourceFieldValues {
  const initialTemplate = resolveRawTemplate(
    style?.templateId ?? defaultTemplateId ?? DISTILL_BUILTIN_BRIEF_ID,
    false,
    style,
    templates,
    defaultTemplateId,
  );
  const sourceText = style?.source?.content ?? "";
  const sourceTitle = style?.source?.title ?? "";
  const sourceId = style?.source?.id ?? "";
  const sourceVersion = style?.source?.version ?? 1;
  const selection = clampSelectionToText(style?.selection ?? null, sourceText);

  return {
    name: style?.name ?? "",
    sourceTitle,
    sourceText,
    sourceId,
    sourceVersion,
    extractScopeMode: style?.extractScopeMode ?? (selection ? "selection" : "full"),
    selection,
    extractTargetMode: style?.extractTargetMode ?? "full",
    selectedBlockIds:
      style?.selectedBlockIds && style.selectedBlockIds.length > 0
        ? [...style.selectedBlockIds]
        : null,
    templateId:
      style?.templateId || initialTemplate?.id || defaultTemplateId || DISTILL_BUILTIN_BRIEF_ID,
    templateSnapshot: style?.templateSnapshot ?? null,
    modelConfig: style?.modelConfig ? { ...style.modelConfig } : null,
    supplementText: style?.supplementText ?? "",
    outputFormat: style?.outputFormat
      ? normalizeOutputFormat(style.outputFormat)
      : style?.templateSnapshot?.outputFormat
        ? normalizeOutputFormat(style.templateSnapshot.outputFormat)
        : null,
  };
}

function computeEffectiveSelectionForStyle(
  values: SourceFieldValues,
  serverStyle: DistillStyleDetail,
): DistillTextSelection | null {
  if (values.extractScopeMode !== "selection") return null;
  const clamped = clampSelectionToText(values.selection, values.sourceText);
  if (!clamped) return null;
  const serverSourceContent = serverStyle.source?.content ?? "";
  const targetSourceVersion =
    values.sourceText !== serverSourceContent
      ? (serverStyle.source?.version ?? 0) + 1
      : (serverStyle.source?.version ?? 1);
  return {
    ...clamped,
    sourceId: serverStyle.source?.id ?? clamped.sourceId,
    sourceVersion: targetSourceVersion,
  };
}

function buildSourceUpdatePayload(params: {
  draft: PersistedSourceDraft;
  serverStyle: DistillStyleDetail;
  alignedBoundTemplate: DistillTemplate | null;
  forceOverwriteFields?: readonly string[];
  includeConflicted?: boolean;
}): PreparedSourceUpdate | null {
  const { draft, serverStyle, alignedBoundTemplate } = params;
  const base = draft.base;
  const current = draft.current;
  const conflictedSet = new Set(draft.conflictedFields.map(normalizeConflictField));
  const normalizedForced = new Set((params.forceOverwriteFields ?? []).map(normalizeConflictField));
  const includeConflicted = params.includeConflicted === true;

  const allowField = (field: string): boolean =>
    includeConflicted || !conflictedSet.has(field) || normalizedForced.has(field);

  const trimmedName = current.name.trim();
  const desiredSelectedIds =
    current.extractTargetMode === "partial"
      ? resolveSelectedBlockIdsForTemplate(
          current.selectedBlockIds,
          alignedBoundTemplate,
          draft.templateBlockIdMap,
        )
      : null;
  const effectiveSelection = computeEffectiveSelectionForStyle(current, serverStyle);
  const nextTemplateId = alignedBoundTemplate?.id ?? current.templateId;
  const shouldSyncSnapshot =
    alignedBoundTemplate != null &&
    (draft.explicitTemplateChanged ||
      base.templateSnapshot == null ||
      nextTemplateId !== base.templateId);

  const metadataPatch: DistillMetadataPatch = {};
  let hasMetaPatch = false;

  if (allowField("name") && trimmedName !== base.name.trim()) {
    metadataPatch.name = { base: base.name, next: trimmedName };
    hasMetaPatch = true;
  }
  if (allowField("templateId") && nextTemplateId !== base.templateId) {
    metadataPatch.templateId = { base: base.templateId, next: nextTemplateId };
    hasMetaPatch = true;
  }
  if (
    allowField("templateSnapshot") &&
    shouldSyncSnapshot &&
    !sameJson(alignedBoundTemplate, base.templateSnapshot)
  ) {
    metadataPatch.templateSnapshot = {
      base: base.templateSnapshot,
      next: alignedBoundTemplate,
    };
    hasMetaPatch = true;
  }
  if (allowField("outputFormat") && !sameJson(current.outputFormat, base.outputFormat)) {
    metadataPatch.outputFormat = { base: base.outputFormat, next: current.outputFormat };
    hasMetaPatch = true;
  }
  if (allowField("supplementText") && current.supplementText !== base.supplementText) {
    metadataPatch.supplementText = { base: base.supplementText, next: current.supplementText };
    hasMetaPatch = true;
  }
  if (allowField("modelConfig") && !sameJson(current.modelConfig, base.modelConfig)) {
    metadataPatch.modelConfig = { base: base.modelConfig, next: current.modelConfig };
    hasMetaPatch = true;
  }
  if (allowField("extractScopeMode") && current.extractScopeMode !== base.extractScopeMode) {
    metadataPatch.extractScopeMode = {
      base: base.extractScopeMode,
      next: current.extractScopeMode,
    };
    hasMetaPatch = true;
  }
  if (allowField("extractTargetMode") && current.extractTargetMode !== base.extractTargetMode) {
    metadataPatch.extractTargetMode = {
      base: base.extractTargetMode,
      next: current.extractTargetMode,
    };
    hasMetaPatch = true;
  }
  if (allowField("selectedBlockIds") && !sameJson(desiredSelectedIds, base.selectedBlockIds)) {
    metadataPatch.selectedBlockIds = {
      base: base.selectedBlockIds,
      next: desiredSelectedIds,
    };
    hasMetaPatch = true;
  }

  const nameChanged = trimmedName !== base.name.trim();
  const sourceTextChanged = current.sourceText !== base.sourceText;
  const sourceTitleChanged =
    allowField("source.title") &&
    trimmedName !== base.sourceTitle &&
    (nameChanged || sourceTextChanged);
  const contentChanged = allowField("source.content") && sourceTextChanged;
  const selectionChanged =
    allowField("selection") && !sameJson(effectiveSelection, base.selection);

  const hasSourcePatch = sourceTitleChanged || contentChanged || selectionChanged;
  if (!hasMetaPatch && !hasSourcePatch) {
    return null;
  }

  const sourcePatch: DistillSourcePatch | undefined = hasSourcePatch
    ? {
        sourceId: serverStyle.source?.id ?? null,
        title: sourceTitleChanged ? { base: base.sourceTitle, next: trimmedName } : undefined,
        content: contentChanged ? { base: base.sourceText, next: current.sourceText } : undefined,
        selection: selectionChanged ? { base: base.selection, next: effectiveSelection } : undefined,
      }
    : undefined;

  const wireForce = toWireForceOverwriteFields(normalizedForced);
  const operationId =
    wireForce.length > 0
      ? createDistillOperationId()
      : (draft.pendingUpdateOperationId ?? createDistillOperationId());

  const request: DistillStyleUpdateRequest = {
    operationId,
    styleId: serverStyle.id,
    baseRevision: serverStyle.revision,
    metadataPatch: hasMetaPatch ? metadataPatch : undefined,
    sourcePatch,
    forceOverwriteFields: wireForce.length > 0 ? wireForce : undefined,
  };

  const submitted: SourceFieldValues = {
    ...current,
    name: trimmedName,
    sourceTitle: sourceTitleChanged ? trimmedName : current.sourceTitle,
    selection: effectiveSelection,
    selectedBlockIds: desiredSelectedIds,
    templateId: nextTemplateId,
    templateSnapshot: shouldSyncSnapshot ? alignedBoundTemplate : current.templateSnapshot,
  };

  return {
    request,
    submitted,
    submittedEditSeq: draft.editSeq,
    forcedFields: normalizedForced,
  };
}

function absorbUntouchedRemoteValues(
  draft: PersistedSourceDraft,
  remoteStyle: DistillStyleDetail,
  templates: readonly DistillTemplate[],
  defaultTemplateId?: string | null,
): PersistedSourceDraft {
  const remote = buildBaselineValues(remoteStyle, templates, defaultTemplateId);
  const conflicted = new Set(draft.conflictedFields.map(normalizeConflictField));
  const prevBase = draft.base;
  const nextBase: SourceFieldValues = { ...prevBase };
  const nextCurrent: SourceFieldValues = { ...draft.current };
  let explicitTemplateChanged = draft.explicitTemplateChanged;

  if (
    !conflicted.has("name") &&
    draft.current.name.trim() === prevBase.name.trim() &&
    remote.name !== prevBase.name
  ) {
    nextBase.name = remote.name;
    nextCurrent.name = remote.name;
  }
  if (
    !conflicted.has("source.title") &&
    draft.current.name.trim() === prevBase.name.trim() &&
    remote.sourceTitle !== prevBase.sourceTitle
  ) {
    nextBase.sourceTitle = remote.sourceTitle;
    nextCurrent.sourceTitle = remote.sourceTitle;
  }
  if (
    !conflicted.has("source.content") &&
    draft.current.sourceText === prevBase.sourceText &&
    remote.sourceText !== prevBase.sourceText
  ) {
    nextBase.sourceText = remote.sourceText;
    nextBase.sourceId = remote.sourceId;
    nextBase.sourceVersion = remote.sourceVersion;
    nextCurrent.sourceText = remote.sourceText;
    nextCurrent.sourceId = remote.sourceId;
    nextCurrent.sourceVersion = remote.sourceVersion;
  }
  const localSelection = computeEffectiveSelectionForStyle(draft.current, remoteStyle);
  if (
    !conflicted.has("selection") &&
    sameJson(localSelection, prevBase.selection) &&
    !sameJson(remote.selection, prevBase.selection)
  ) {
    nextBase.selection = remote.selection;
    nextCurrent.selection = remote.selection;
  }
  if (
    !conflicted.has("extractScopeMode") &&
    draft.current.extractScopeMode === prevBase.extractScopeMode &&
    remote.extractScopeMode !== prevBase.extractScopeMode
  ) {
    nextBase.extractScopeMode = remote.extractScopeMode;
    nextCurrent.extractScopeMode = remote.extractScopeMode;
  }
  if (
    !conflicted.has("extractTargetMode") &&
    draft.current.extractTargetMode === prevBase.extractTargetMode &&
    remote.extractTargetMode !== prevBase.extractTargetMode
  ) {
    nextBase.extractTargetMode = remote.extractTargetMode;
    nextCurrent.extractTargetMode = remote.extractTargetMode;
  }
  if (
    !conflicted.has("selectedBlockIds") &&
    sameJson(draft.current.selectedBlockIds, prevBase.selectedBlockIds) &&
    !sameJson(remote.selectedBlockIds, prevBase.selectedBlockIds)
  ) {
    nextBase.selectedBlockIds = remote.selectedBlockIds;
    nextCurrent.selectedBlockIds = remote.selectedBlockIds;
  }
  if (
    !conflicted.has("templateId") &&
    !conflicted.has("templateSnapshot") &&
    draft.current.templateId === prevBase.templateId &&
    !draft.explicitTemplateChanged &&
    (remote.templateId !== prevBase.templateId ||
      !sameJson(remote.templateSnapshot, prevBase.templateSnapshot))
  ) {
    nextBase.templateId = remote.templateId;
    nextBase.templateSnapshot = remote.templateSnapshot;
    nextCurrent.templateId = remote.templateId;
    nextCurrent.templateSnapshot = remote.templateSnapshot;
    explicitTemplateChanged = false;
  }
  if (
    !conflicted.has("outputFormat") &&
    sameJson(draft.current.outputFormat, prevBase.outputFormat) &&
    !sameJson(remote.outputFormat, prevBase.outputFormat)
  ) {
    nextBase.outputFormat = remote.outputFormat;
    nextCurrent.outputFormat = remote.outputFormat;
  }
  if (
    !conflicted.has("supplementText") &&
    draft.current.supplementText === prevBase.supplementText &&
    remote.supplementText !== prevBase.supplementText
  ) {
    nextBase.supplementText = remote.supplementText;
    nextCurrent.supplementText = remote.supplementText;
  }
  if (
    !conflicted.has("modelConfig") &&
    sameJson(draft.current.modelConfig, prevBase.modelConfig) &&
    !sameJson(remote.modelConfig, prevBase.modelConfig)
  ) {
    nextBase.modelConfig = remote.modelConfig;
    nextCurrent.modelConfig = remote.modelConfig;
  }

  return {
    ...draft,
    persistedStyleId: remoteStyle.id,
    syncedRevision: remoteStyle.revision,
    base: nextBase,
    current: nextCurrent,
    explicitTemplateChanged,
  };
}

function collectSubmittedFields(request: DistillStyleUpdateRequest): string[] {
  const fields: string[] = [];
  const meta = request.metadataPatch;
  if (meta) {
    if (meta.name) fields.push("name");
    if (meta.summary) fields.push("summary");
    if (meta.sourceMeta) fields.push("sourceMeta");
    if (meta.tags) fields.push("tags");
    if (meta.favorite) fields.push("favorite");
    if (meta.manualOrder) fields.push("manualOrder");
    if (meta.coverId) fields.push("coverId");
    if (meta.templateId) fields.push("templateId");
    if (meta.templateSnapshot) fields.push("templateSnapshot");
    if (meta.outputFormat) fields.push("outputFormat");
    if (meta.supplementText) fields.push("supplementText");
    if (meta.modelConfig) fields.push("modelConfig");
    if (meta.selectedBlockIds) fields.push("selectedBlockIds");
    if (meta.extractScopeMode) fields.push("extractScopeMode");
    if (meta.extractTargetMode) fields.push("extractTargetMode");
  }
  const src = request.sourcePatch;
  if (src) {
    if (src.title) fields.push("source.title");
    if (src.content) fields.push("source.content");
    if (src.selection) fields.push("selection");
  }
  return fields;
}

function advanceConfirmedBase(params: {
  draft: PersistedSourceDraft;
  remoteStyle: DistillStyleDetail;
  appliedFields: ReadonlySet<string>;
  remainingConflicts: ReadonlySet<string>;
  templates: readonly DistillTemplate[];
  defaultTemplateId?: string | null;
}): PersistedSourceDraft {
  const { draft, remoteStyle, appliedFields, remainingConflicts, templates, defaultTemplateId } =
    params;
  const remote = buildBaselineValues(remoteStyle, templates, defaultTemplateId);
  const prevBase = draft.base;
  const prevCurrent = draft.current;

  function resolveField<T>(
    field: string,
    oldBase: T,
    remoteVal: T,
    localVal: T,
    isSame: (a: T, b: T) => boolean = (a, b) => a === b,
  ): { base: T; current: T } {
    if (remainingConflicts.has(field)) {
      return { base: oldBase, current: localVal };
    }
    if (appliedFields.has(field)) {
      return { base: remoteVal, current: localVal };
    }
    if (isSame(localVal, oldBase)) {
      return { base: remoteVal, current: remoteVal };
    }
    return { base: oldBase, current: localVal };
  }

  const nameRes = resolveField(
    "name",
    prevBase.name,
    remote.name,
    prevCurrent.name,
    (a, b) => a.trim() === b.trim(),
  );
  const sourceTitleRes = resolveField(
    "source.title",
    prevBase.sourceTitle,
    remote.sourceTitle,
    prevCurrent.sourceTitle,
  );
  const sourceTextRes = resolveField(
    "source.content",
    prevBase.sourceText,
    remote.sourceText,
    prevCurrent.sourceText,
  );
  const localSelection = computeEffectiveSelectionForStyle(prevCurrent, remoteStyle);
  const selectionRes = resolveField(
    "selection",
    prevBase.selection,
    remote.selection,
    localSelection,
    sameJson,
  );
  const scopeRes = resolveField(
    "extractScopeMode",
    prevBase.extractScopeMode,
    remote.extractScopeMode,
    prevCurrent.extractScopeMode,
  );
  const targetRes = resolveField(
    "extractTargetMode",
    prevBase.extractTargetMode,
    remote.extractTargetMode,
    prevCurrent.extractTargetMode,
  );
  const selectedBlocksRes = resolveField(
    "selectedBlockIds",
    prevBase.selectedBlockIds,
    remote.selectedBlockIds,
    prevCurrent.selectedBlockIds,
    sameJson,
  );
  const templateIdRes = resolveField(
    "templateId",
    prevBase.templateId,
    remote.templateId,
    prevCurrent.templateId,
  );
  const templateSnapBase = remainingConflicts.has("templateSnapshot")
    ? prevBase.templateSnapshot
    : appliedFields.has("templateSnapshot")
      ? remote.templateSnapshot
      : prevCurrent.templateId === prevBase.templateId && !draft.explicitTemplateChanged
        ? remote.templateSnapshot
        : prevBase.templateSnapshot;
  const outputFormatRes = resolveField(
    "outputFormat",
    prevBase.outputFormat,
    remote.outputFormat,
    prevCurrent.outputFormat,
    sameJson,
  );
  const supplementRes = resolveField(
    "supplementText",
    prevBase.supplementText,
    remote.supplementText,
    prevCurrent.supplementText,
  );
  const modelRes = resolveField(
    "modelConfig",
    prevBase.modelConfig,
    remote.modelConfig,
    prevCurrent.modelConfig,
    sameJson,
  );

  // Anchor pinned selection's (sourceId, sourceVersion) once the matching source text is confirmed.
  let syncedCurrentSelection = prevCurrent.selection;
  if (
    !remainingConflicts.has("selection") &&
    !remainingConflicts.has("source.content") &&
    remoteStyle.source &&
    sourceTextRes.current === remoteStyle.source.content
  ) {
    if (prevCurrent.extractScopeMode === "selection" && prevCurrent.selection) {
      syncedCurrentSelection = {
        ...prevCurrent.selection,
        sourceId: remoteStyle.source.id,
        sourceVersion: remoteStyle.source.version,
      };
    } else if (selectionRes.current !== localSelection) {
      syncedCurrentSelection = selectionRes.current;
    }
  }

  return {
    ...draft,
    persistedStyleId: remoteStyle.id,
    syncedRevision: remoteStyle.revision,
    explicitTemplateChanged:
      appliedFields.has("templateId") || appliedFields.has("templateSnapshot")
        ? false
        : draft.explicitTemplateChanged,
    base: {
      name: nameRes.base,
      sourceTitle: sourceTitleRes.base,
      sourceText: sourceTextRes.base,
      sourceId: remoteStyle.source?.id ?? prevBase.sourceId,
      sourceVersion: remoteStyle.source?.version ?? prevBase.sourceVersion,
      extractScopeMode: scopeRes.base,
      selection: selectionRes.base,
      extractTargetMode: targetRes.base,
      selectedBlockIds: selectedBlocksRes.base,
      templateId: templateIdRes.base,
      templateSnapshot: templateSnapBase,
      modelConfig: modelRes.base,
      supplementText: supplementRes.base,
      outputFormat: outputFormatRes.base,
    },
    current: {
      name: nameRes.current,
      sourceTitle: sourceTitleRes.current,
      sourceText: sourceTextRes.current,
      sourceId: remoteStyle.source?.id ?? prevCurrent.sourceId,
      sourceVersion: remoteStyle.source?.version ?? prevCurrent.sourceVersion,
      extractScopeMode: scopeRes.current,
      selection: syncedCurrentSelection,
      extractTargetMode: targetRes.current,
      selectedBlockIds: selectedBlocksRes.current,
      templateId: templateIdRes.current,
      templateSnapshot:
        appliedFields.has("templateSnapshot") ? remote.templateSnapshot : prevCurrent.templateSnapshot,
      modelConfig: modelRes.current,
      supplementText: supplementRes.current,
      outputFormat: outputFormatRes.current,
    },
  };
}

function findProviderAndModel(settings: AppSettings | null, modelId: string | null | undefined) {
  if (!settings || !modelId) return { provider: undefined, model: undefined };
  const provider = settings.providers.find((p) => p.models.some((m) => m.id === modelId));
  const model = provider?.models.find((m) => m.id === modelId);
  return { provider, model };
}

function isSiwcModel(settings: AppSettings | null, model: ProviderModel): boolean {
  if (!settings) return false;
  const overwriteType = (model.providerOverwrite as { type?: unknown } | null | undefined)?.type;
  if (overwriteType === "siwc") return true;
  const provider = settings.providers.find((p) => p.models.some((m) => m.id === model.id));
  return provider?.type === "siwc";
}

function hasUsableNonSiwcChatModel(settings: AppSettings | null): boolean {
  if (!settings) return false;
  return settings.providers.some(
    (p) => p.enabled && p.type !== "siwc" && p.models.some((m) => m.type === "CHAT"),
  );
}

function buildModelSelection(
  settings: AppSettings | null,
  choice: ModelChoice,
  streamOverride?: boolean | null,
): DistillModelSelection | null {
  if (!choice.modelId && streamOverride == null) return null;
  const { provider, model } = findProviderAndModel(settings, choice.modelId);
  const effectiveType =
    (model?.providerOverwrite as { type?: string } | null | undefined)?.type ??
    provider?.type ??
    null;
  return {
    providerId: provider?.id ?? null,
    providerType: effectiveType,
    providerName: provider?.name ?? null,
    modelId: choice.modelId ?? null,
    modelName: model ? getModelDisplayName(model.displayName, model.modelId) : null,
    thinkingEffort: choice.cliEffort ?? null,
    streamOverride: effectiveType === "antigravity_cli" ? null : (streamOverride ?? null),
  };
}

function sameJson(a: unknown, b: unknown): boolean {
  // Kotlin emits optional nulls that a newly edited draft may omit (e.g. selection.blockId).
  if (a === b || (a == null && b == null)) return true;
  if (a == null || b == null || typeof a !== "object" || typeof b !== "object") return false;
  if (Array.isArray(a) || Array.isArray(b)) {
    return Array.isArray(a) && Array.isArray(b) && a.length === b.length &&
      a.every((item, index) => sameJson(item, b[index]));
  }
  const left = a as Record<string, unknown>;
  const right = b as Record<string, unknown>;
  for (const key of new Set([...Object.keys(left), ...Object.keys(right)])) {
    if (!sameJson(left[key], right[key])) return false;
  }
  return true;
}

/**
 * Remap selected block IDs when switching templates: exact ID first, then unique built-in key
 * (never guessed from title), falling back to enabled blocks of the target template.
 */
function remapSelectedBlocksForTemplate(
  previousIds: readonly string[],
  previousTemplate: DistillTemplate | null,
  nextTemplate: DistillTemplate,
): string[] {
  const prevById = new Map((previousTemplate?.blocks ?? []).map((b) => [b.id, b]));
  const nextById = new Map(nextTemplate.blocks.map((b) => [b.id, b]));
  const nextByUniqueKey = new Map<string, string>();
  const keyCounts = new Map<string, number>();
  for (const b of nextTemplate.blocks) {
    if (b.key) keyCounts.set(b.key, (keyCounts.get(b.key) ?? 0) + 1);
  }
  for (const b of nextTemplate.blocks) {
    if (b.key && keyCounts.get(b.key) === 1) {
      nextByUniqueKey.set(b.key, b.id);
    }
  }

  const mapped: string[] = [];
  const seen = new Set<string>();
  for (const id of previousIds) {
    if (nextById.has(id) && !seen.has(id)) {
      seen.add(id);
      mapped.push(id);
      continue;
    }
    const prevBlock = prevById.get(id);
    const matchedByKey = prevBlock?.key ? nextByUniqueKey.get(prevBlock.key) : undefined;
    if (matchedByKey && !seen.has(matchedByKey)) {
      seen.add(matchedByKey);
      mapped.push(matchedByKey);
    }
  }

  if (mapped.length > 0) return mapped;
  return nextTemplate.blocks.filter((b) => b.enabled).map((b) => b.id);
}

export interface DistillSourcePanelProps extends DistillSourcePaneProps {
  onOpenStyle?: (styleId: string, tab?: DistillWorkspaceTab) => void;
}

interface SeparateRunResultItem {
  materialId: string | null;
  title: string;
  accepted: boolean;
  reusedExisting: boolean;
  job?: DistillJob | null;
  rejection?: DistillJobRejectedResponse | null;
}

interface SeparateRunResultState {
  operationId: string;
  items: SeparateRunResultItem[];
}

export function DistillSourcePanel({
  style,
  draftId,
  templates,
  config,
  activeJob,
  activeJobBrief,
  isPolling,
  reconnecting,
  onStyleCreated,
  onStyleUpdated,
  onJobStarted,
  onJobChanged,
  onOpenStyleTab,
  onOpenSettings,
  onRefreshStyle,
  onOpenStyle,
}: DistillSourcePanelProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");
  const queryClient = useQueryClient();
  const { settings, currentAssistant } = useCurrentAssistant();

  const effectiveDraftId = style?.id ?? draftId ?? null;
  const draftKey = effectiveDraftId ? `distill:source:${effectiveDraftId}` : "distill:source:new";

  const [rawSessionDraft, setRawSessionDraft] = usePanelDraft<PersistedSourceDraft>(draftKey);
  const rawSavedDraft = React.useMemo(
    () => rawSessionDraft ?? readDistillLocalDraft<PersistedSourceDraft>(draftKey),
    [draftKey, rawSessionDraft],
  );
  const draftKeyRef = React.useRef(draftKey);
  draftKeyRef.current = draftKey;
  const clearLegacyPanelDraftStorage = React.useCallback((key: string) => {
    if (typeof window === "undefined" || !key) return;
    try {
      window.sessionStorage.removeItem("rikkihub:panel-draft:" + key);
    } catch {
      /* Storage unavailable. */
    }
  }, []);
  const setRawSavedDraft = React.useCallback(
    (
      next: PersistedSourceDraft | undefined,
      destination?: string,
      options?: { immediate?: boolean },
    ) => {
      const sourceKey = draftKeyRef.current;
      const targetKey = destination ?? sourceKey;
      setRawSessionDraft(next, destination);
      if (destination && destination !== sourceKey) {
        writeDistillLocalDraft(sourceKey, undefined);
        clearLegacyPanelDraftStorage(sourceKey);
      }
      if (next === undefined || options?.immediate) {
        writeDistillLocalDraft(targetKey, next);
        clearLegacyPanelDraftStorage(targetKey);
      } else {
        scheduleDistillLocalDraft(targetKey, next);
      }
    },
    [clearLegacyPanelDraftStorage, setRawSessionDraft],
  );
  React.useEffect(() => {
    const flushCurrent = () => {
      if (flushDistillLocalDraft(draftKey)) {
        clearLegacyPanelDraftStorage(draftKey);
      }
    };
    const onVisibilityChange = () => {
      if (typeof document !== "undefined" && document.visibilityState === "hidden") {
        flushCurrent();
      }
    };
    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", onVisibilityChange);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("pagehide", flushCurrent);
      window.addEventListener("beforeunload", flushCurrent);
    }
    return () => {
      flushCurrent();
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", onVisibilityChange);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("pagehide", flushCurrent);
        window.removeEventListener("beforeunload", flushCurrent);
      }
    };
  }, [clearLegacyPanelDraftStorage, draftKey]);
  const savedDraft = isPersistedSourceDraft(rawSavedDraft) ? rawSavedDraft : undefined;

  const baselineValues = React.useMemo(
    () => buildBaselineValues(style, templates, config?.defaultTemplateId),
    [config?.defaultTemplateId, style, templates],
  );

  const state: SourceFieldValues =
    savedDraft && (savedDraft.dirty || savedDraft.conflictedFields.length > 0)
      ? savedDraft.current
      : baselineValues;
  const isDirty = Boolean(savedDraft?.dirty);
  const conflictedFields = savedDraft?.conflictedFields ?? [];
  const hasUnresolvedConflict = conflictedFields.length > 0;
  const explicitTemplateChanged = Boolean(savedDraft?.explicitTemplateChanged);
  useBeforeUnloadGuard(isDirty || hasUnresolvedConflict);

  const textareaRef = React.useRef<HTMLTextAreaElement>(null);
  const lastSelRef = React.useRef<{ start: number; end: number }>({ start: 0, end: 0 });
  const isComposingRef = React.useRef(false);
  const composingStartRef = React.useRef<number | null>(null);
  const mountedRef = React.useRef(true);
  React.useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const [liveHighlight, setLiveHighlight] = React.useState<{ start: number; end: number } | null>(
    null,
  );
  const [savingDraft, setSavingDraft] = React.useState(false);
  const [saveError, setSaveError] = React.useState<string | null>(null);
  const [submittingJob, setSubmittingJob] = React.useState(false);
  const [saveTemplateOpen, setSaveTemplateOpen] = React.useState(false);
  const [saveTemplateName, setSaveTemplateName] = React.useState("");
  const [savingTemplateCopy, setSavingTemplateCopy] = React.useState(false);

  // Persisted 1-to-1 template->style block map for the current style even after clean draft clears.
  const styleBlockMapRef = React.useRef<{
    styleId: string | null;
    map: Record<string, string>;
  }>({ styleId: effectiveDraftId, map: {} });
  if (styleBlockMapRef.current.styleId !== effectiveDraftId) {
    styleBlockMapRef.current = {
      styleId: effectiveDraftId,
      map: savedDraft?.templateBlockIdMap ? { ...savedDraft.templateBlockIdMap } : {},
    };
  } else if (
    savedDraft?.templateBlockIdMap &&
    Object.keys(savedDraft.templateBlockIdMap).length > 0
  ) {
    styleBlockMapRef.current.map = {
      ...styleBlockMapRef.current.map,
      ...savedDraft.templateBlockIdMap,
    };
  }

  const templateBlockIdMap =
    savedDraft?.templateBlockIdMap && Object.keys(savedDraft.templateBlockIdMap).length > 0
      ? savedDraft.templateBlockIdMap
      : styleBlockMapRef.current.map;

  const saveQueueRef = React.useRef<Promise<void>>(Promise.resolve());
  const submittingJobRef = React.useRef(false);
  const pendingStartOpRef = React.useRef<string | null>(null);
  const pendingRetryOpRef = React.useRef<{ sig: string; opId: string } | null>(null);
  const retryEditedFieldsRef = React.useRef<Set<SourceRetryEditField>>(new Set());
  const retryBaseJobKeyRef = React.useRef<string | null>(null);

  const latestDraftRef = React.useRef<PersistedSourceDraft | undefined>(savedDraft);
  latestDraftRef.current = savedDraft;
  const latestStateRef = React.useRef<SourceFieldValues>(state);
  latestStateRef.current = state;
  const latestBaselineRef = React.useRef<SourceFieldValues>(baselineValues);
  latestBaselineRef.current = baselineValues;
  const latestStyleRef = React.useRef<DistillStyleDetail | null>(style);
  latestStyleRef.current = style;
  const latestTemplatesRef = React.useRef(templates);
  latestTemplatesRef.current = templates;
  const latestConfigRef = React.useRef(config);
  latestConfigRef.current = config;
  const latestDraftIdRef = React.useRef<string | null>(effectiveDraftId);
  latestDraftIdRef.current = effectiveDraftId;
  const latestDraftKeyRef = React.useRef(draftKey);
  latestDraftKeyRef.current = draftKey;

  const commitDraft = React.useCallback(
    (
      next:
        | PersistedSourceDraft
        | undefined
        | ((prev: PersistedSourceDraft | undefined) => PersistedSourceDraft | undefined),
      destination?: string,
      options?: { immediate?: boolean },
    ) => {
      const resolved = typeof next === "function" ? next(latestDraftRef.current) : next;
      latestDraftRef.current = resolved;
      if (resolved) {
        latestStateRef.current = resolved.current;
      } else {
        latestStateRef.current = latestBaselineRef.current;
      }
      setRawSavedDraft(resolved, destination, options);
    },
    [setRawSavedDraft],
  );

  // Sync retry-edited field tracking to the current job + attempt so retry only forwards active changes.
  const retryBaseJobKey = activeJob
    ? `${activeJob.id}:${activeJob.attempt}`
    : activeJobBrief
      ? `${activeJobBrief.jobId}:${activeJobBrief.attempt}`
      : null;
  React.useEffect(() => {
    if (retryBaseJobKeyRef.current !== retryBaseJobKey) {
      retryBaseJobKeyRef.current = retryBaseJobKey;
      retryEditedFieldsRef.current = new Set();
      pendingRetryOpRef.current = null;
    }
  }, [retryBaseJobKey]);

  const markRetryEdited = React.useCallback((field: SourceRetryEditField) => {
    retryEditedFieldsRef.current.add(field);
    pendingRetryOpRef.current = null;
  }, []);

  const selectedRawTemplate: DistillTemplate | null = React.useMemo(
    () =>
      resolveRawTemplate(
        state.templateId,
        explicitTemplateChanged,
        style,
        templates,
        config?.defaultTemplateId,
      ),
    [config?.defaultTemplateId, explicitTemplateChanged, state.templateId, style, templates],
  );

  // Single canonical bound template shared by partial block picker, save, preview, and distill.
  const boundTemplate: DistillTemplate | null = React.useMemo(() => {
    if (!selectedRawTemplate) return null;
    return bindTemplateToStyleBlocks(selectedRawTemplate, style?.blocks, templateBlockIdMap);
  }, [selectedRawTemplate, style?.blocks, templateBlockIdMap]);

  const effectiveSelectedBlockIds = React.useMemo(
    () =>
      resolveSelectedBlockIdsForTemplate(
        state.selectedBlockIds,
        boundTemplate,
        templateBlockIdMap,
      ),
    [boundTemplate, state.selectedBlockIds, templateBlockIdMap],
  );

  // Reconcile incoming remote style updates onto an active dirty/conflicted draft without
  // overwriting locally edited fields or promoting remote values into frozen baselines.
  React.useEffect(() => {
    if (!style) return;
    const currentDraft = latestDraftRef.current;
    if (!currentDraft) return;
    if (effectiveDraftId && style.id !== effectiveDraftId) return;

    if (currentDraft.persistedStyleId === null) {
      // Sibling Style tab created this shared draftId first: anchor base onto remote style,
      // remap partial selections onto real style block IDs, and keep Source inputs dirty.
      const rawTpl = resolveRawTemplate(
        currentDraft.current.templateId,
        currentDraft.explicitTemplateChanged,
        style,
        latestTemplatesRef.current,
        latestConfigRef.current?.defaultTemplateId,
      );
      const idMap = rawTpl ? buildTemplateToExistingStyleBlockMap(rawTpl, style.blocks) : {};
      if (Object.keys(idMap).length > 0) {
        styleBlockMapRef.current = { styleId: style.id, map: idMap };
      }
      const remappedSelected = remapSelectedIdsViaMap(
        currentDraft.current.selectedBlockIds,
        idMap,
        style.blocks,
      );
      commitDraft({
        ...currentDraft,
        persistedStyleId: style.id,
        syncedRevision: style.revision,
        base: buildBaselineValues(
          style,
          latestTemplatesRef.current,
          latestConfigRef.current?.defaultTemplateId,
        ),
        current: {
          ...currentDraft.current,
          selectedBlockIds: remappedSelected,
        },
        templateBlockIdMap: { ...currentDraft.templateBlockIdMap, ...idMap },
        pendingCreatePlan: null,
        pendingCreateOperationId: null,
        pendingUpdateOperationId: null,
        dirty: true,
      });
      return;
    }

    if (currentDraft.persistedStyleId === style.id && style.revision > currentDraft.syncedRevision) {
      const reconciled = absorbUntouchedRemoteValues(
        currentDraft,
        style,
        latestTemplatesRef.current,
        latestConfigRef.current?.defaultTemplateId,
      );
      if (!reconciled.dirty && reconciled.conflictedFields.length === 0) {
        commitDraft(undefined);
      } else {
        commitDraft(reconciled);
      }
    }
  }, [commitDraft, effectiveDraftId, style]);

  const updateState = React.useCallback(
    (
      updater: (prev: SourceFieldValues) => SourceFieldValues,
      options?: {
        explicitTemplateChanged?: boolean;
        invalidateCreatePlan?: boolean;
        retryField?: SourceRetryEditField;
      },
    ) => {
      pendingStartOpRef.current = null;
      if (options?.retryField) {
        markRetryEdited(options.retryField);
      }
      setSaveError(null);
      commitDraft((prev) => {
        const liveStyle = latestStyleRef.current;
        const activeBase = prev
          ? prev.base
          : buildBaselineValues(
              liveStyle,
              latestTemplatesRef.current,
              latestConfigRef.current?.defaultTemplateId,
            );
        const activeCurrent = prev ? prev.current : activeBase;
        const nextCurrent = updater(activeCurrent);
        return {
          draftVersion: 2,
          draftId: prev?.draftId ?? latestDraftIdRef.current ?? "new",
          persistedStyleId: prev?.persistedStyleId ?? liveStyle?.id ?? null,
          syncedRevision: prev?.syncedRevision ?? liveStyle?.revision ?? 0,
          base: activeBase,
          current: nextCurrent,
          explicitTemplateChanged:
            options?.explicitTemplateChanged !== undefined
              ? options.explicitTemplateChanged
              : (prev?.explicitTemplateChanged ?? false),
          templateBlockIdMap: prev?.templateBlockIdMap ?? { ...styleBlockMapRef.current.map },
          conflictedFields: prev?.conflictedFields ?? [],
          unresolvedFieldConflicts: prev?.unresolvedFieldConflicts ?? [],
          unresolvedSourceConflicts: prev?.unresolvedSourceConflicts ?? [],
          pendingCreatePlan: options?.invalidateCreatePlan ? null : (prev?.pendingCreatePlan ?? null),
          pendingCreateOperationId: options?.invalidateCreatePlan
            ? null
            : (prev?.pendingCreateOperationId ?? null),
          pendingUpdateOperationId: null,
          dirty: true,
          editSeq: (prev?.editSeq ?? 0) + 1,
        };
      });
    },
    [commitDraft, markRetryEdited],
  );

  const hasSubstantiveInput =
    state.name.trim().length > 0 ||
    state.sourceText.trim().length > 0 ||
    state.supplementText.trim().length > 0;

  const runSerialized = React.useCallback(<T,>(task: () => Promise<T>): Promise<T> => {
    const prev = saveQueueRef.current;
    const next = prev.then(task, task);
    saveQueueRef.current = next.then(
      () => undefined,
      () => undefined,
    );
    return next;
  }, []);

  /**
   * Serialized compare-and-update draft persistence:
   * - Never creates an empty style when user enters nothing.
   * - First create sends `styleId: draftId`, freshly instantiated `blocks`, 1-to-1 rebound
   *   `templateSnapshot`, and mapped `selectedBlockIds`, reusing `pendingCreatePlan` & `operationId`
   *   across retries.
   * - Updates compare strictly against frozen edit-start `draft.base` (never latest server values),
   *   skipping unresolved conflicts unless explicitly forced by the user.
   * - Loops cleanly if the user kept typing during an in-flight create/update.
   */
  const persistDraftNow = React.useCallback(
    (options?: {
      silent?: boolean;
      forceOverwriteFields?: string[];
    }): Promise<DistillStyleDetail | null> => {
      flushDistillLocalDraft(latestDraftKeyRef.current);
      return runSerialized(async (): Promise<DistillStyleDetail | null> => {
        const templatesNow = latestTemplatesRef.current;
        const defaultTemplateIdNow = latestConfigRef.current?.defaultTemplateId;
        const forcedList = options?.forceOverwriteFields ?? [];
        const hasForced = forcedList.length > 0;

        let activeDraft = latestDraftRef.current;
        let serverStyle = latestStyleRef.current;

        if (!activeDraft) {
          return serverStyle;
        }

        const substantive =
          activeDraft.current.name.trim().length > 0 ||
          activeDraft.current.sourceText.trim().length > 0 ||
          activeDraft.current.supplementText.trim().length > 0;
        if (!serverStyle && activeDraft.persistedStyleId === null && !substantive) {
          return null;
        }

        // Never auto-overwrite unresolved conflicts on passive/leave flush.
        if (activeDraft.conflictedFields.length > 0 && !hasForced) {
          if (options?.silent) {
            return null;
          }
          if (!serverStyle) return null;
        }

        if (mountedRef.current) {
          setSavingDraft(true);
          setSaveError(null);
        }

        try {
          // Phase 1: First-time creation with shared draftId and 1-to-1 block UUID mapping.
          if (!serverStyle && activeDraft.persistedStyleId === null) {
            const rawTpl = resolveRawTemplate(
              activeDraft.current.templateId,
              activeDraft.explicitTemplateChanged,
              null,
              templatesNow,
              defaultTemplateIdNow,
            );
            const plan = rawTpl
              ? matchesCreatePlan(activeDraft.pendingCreatePlan, rawTpl)
                ? activeDraft.pendingCreatePlan
                : instantiateTemplateForCreate(rawTpl)
              : null;
            const createOpId = activeDraft.pendingCreateOperationId ?? createDistillOperationId();
            const capturedEditSeq = activeDraft.editSeq;

            const withPlan: PersistedSourceDraft = {
              ...activeDraft,
              pendingCreatePlan: plan,
              pendingCreateOperationId: createOpId,
            };
            commitDraft(withPlan, undefined, { immediate: true });
            activeDraft = withPlan;

            const trimmedName = activeDraft.current.name.trim();
            const clampedSelection =
              activeDraft.current.extractScopeMode === "selection"
                ? clampSelectionToText(
                    activeDraft.current.selection,
                    activeDraft.current.sourceText,
                  )
                : null;
            const effectiveSelection = clampedSelection
              ? { ...clampedSelection, sourceVersion: 1 }
              : null;
            const mappedSelectedIds =
              activeDraft.current.extractTargetMode === "partial" && plan
                ? resolveSelectedBlockIdsForTemplate(
                    activeDraft.current.selectedBlockIds,
                    plan.remappedTemplateSnapshot,
                    plan.templateToStyleIdMap,
                  )
                : null;

            const createStyleId = latestDraftIdRef.current ?? undefined;
            let created: DistillStyleDetail | null = null;
            let siblingCreatedExisting = false;

            try {
              created = await distillApi.createStyle({
                operationId: createOpId,
                styleId: createStyleId,
                name: trimmedName,
                blocks: plan?.createdBlocks,
                sourceTitle: trimmedName,
                sourceText: activeDraft.current.sourceText,
                selection: effectiveSelection,
                extractScopeMode: activeDraft.current.extractScopeMode,
                extractTargetMode: activeDraft.current.extractTargetMode,
                selectedBlockIds: mappedSelectedIds,
                templateId: plan?.remappedTemplateSnapshot.id ?? activeDraft.current.templateId,
                templateSnapshot: plan?.remappedTemplateSnapshot ?? null,
                outputFormat:
                  activeDraft.current.outputFormat ??
                  plan?.remappedTemplateSnapshot.outputFormat ??
                  null,
                supplementText: activeDraft.current.supplementText,
                modelConfig: activeDraft.current.modelConfig,
              });
            } catch (err) {
              // If the sibling Style tab created the shared draftId first, adopt it and merge our Source delta.
              if (err instanceof ApiError && err.code === 409 && createStyleId) {
                if (err.details?.deleted === true) {
                  throw err;
                }
                const fromError =
                  err.details?.currentStyle &&
                  typeof err.details.currentStyle === "object" &&
                  (err.details.currentStyle as DistillStyleDetail).id === createStyleId
                    ? (err.details.currentStyle as DistillStyleDetail)
                    : null;
                const existing =
                  fromError ?? (await distillApi.getStyle(createStyleId).catch(() => null));
                if (existing && !existing.deletedAt) {
                  created = existing;
                  siblingCreatedExisting = true;
                } else {
                  throw err;
                }
              } else {
                throw err;
              }
            }

            if (!created) return null;

            const expectedBlockIds = plan?.createdBlocks.map((b) => b.id) ?? [];
            const actualBlockIds = created.blocks.map((b) => b.id);
            const matchesOurCreate =
              !siblingCreatedExisting &&
              (expectedBlockIds.length === 0 ||
                (expectedBlockIds.length === actualBlockIds.length &&
                  expectedBlockIds.every((id, idx) => id === actualBlockIds[idx])));

            const idMap = matchesOurCreate && plan
              ? plan.templateToStyleIdMap
              : rawTpl
                ? buildTemplateToExistingStyleBlockMap(rawTpl, created.blocks)
                : {};
            styleBlockMapRef.current = { styleId: created.id, map: idMap };
            latestStyleRef.current = created;
            latestBaselineRef.current = buildBaselineValues(
              created,
              latestTemplatesRef.current,
              latestConfigRef.current?.defaultTemplateId,
            );
            serverStyle = created;

            const freshDraft = latestDraftRef.current ?? activeDraft;
            const remappedSelected = remapSelectedIdsViaMap(
              freshDraft.current.selectedBlockIds,
              idMap,
              created.blocks,
            );
            const destinationKey =
              latestDraftKeyRef.current !== `distill:source:${created.id}`
                ? `distill:source:${created.id}`
                : undefined;

            if (matchesOurCreate) {
              const confirmedBase = buildBaselineValues(
                created,
                latestTemplatesRef.current,
                latestConfigRef.current?.defaultTemplateId,
              );
              const anchoredSelection =
                freshDraft.current.extractScopeMode === "selection" &&
                freshDraft.current.selection &&
                created.source &&
                created.source.content === freshDraft.current.sourceText
                  ? {
                      ...freshDraft.current.selection,
                      sourceId: created.source.id,
                      sourceVersion: created.source.version,
                    }
                  : freshDraft.current.selection;

              const postCreateDraft: PersistedSourceDraft = {
                ...freshDraft,
                draftId: created.id,
                persistedStyleId: created.id,
                syncedRevision: created.revision,
                base: confirmedBase,
                current: {
                  ...freshDraft.current,
                  sourceId: created.source?.id ?? freshDraft.current.sourceId,
                  sourceVersion: created.source?.version ?? freshDraft.current.sourceVersion,
                  selection: anchoredSelection,
                  selectedBlockIds: remappedSelected,
                  templateSnapshot: created.templateSnapshot ?? freshDraft.current.templateSnapshot,
                },
                explicitTemplateChanged: false,
                templateBlockIdMap: idMap,
                conflictedFields: [],
                unresolvedFieldConflicts: [],
                unresolvedSourceConflicts: [],
                pendingCreatePlan: null,
                pendingCreateOperationId: null,
                pendingUpdateOperationId: null,
                dirty: freshDraft.editSeq !== capturedEditSeq,
              };

              onStyleCreated(created);

              if (freshDraft.editSeq === capturedEditSeq) {
                commitDraft(undefined, destinationKey);
                if (!options?.silent) toast.success(t("source.draftSaved"));
                return created;
              }
              commitDraft(postCreateDraft, destinationKey, { immediate: true });
              activeDraft = postCreateDraft;
              // Fall through to Phase 2 to flush edits typed while creation was in flight.
            } else {
              // Sibling Style tab created this style first: keep our Source inputs dirty and merge via updateStyle.
              const adoptedDraft: PersistedSourceDraft = {
                ...freshDraft,
                draftId: created.id,
                persistedStyleId: created.id,
                syncedRevision: created.revision,
                base: buildBaselineValues(
                  created,
                  latestTemplatesRef.current,
                  latestConfigRef.current?.defaultTemplateId,
                ),
                current: {
                  ...freshDraft.current,
                  selectedBlockIds: remappedSelected,
                },
                templateBlockIdMap: idMap,
                pendingCreatePlan: null,
                pendingCreateOperationId: null,
                pendingUpdateOperationId: null,
                dirty: true,
              };
              onStyleCreated(created);
              commitDraft(adoptedDraft, destinationKey, { immediate: true });
              activeDraft = adoptedDraft;
            }
          }

          // Phase 2: Serialized field-level compare-and-update loop against frozen edit-start `base`.
          let remainingForce = forcedList;
          let lastAttemptedSeq = -1;
          let appliedAtLeastOnce = false;

          while (true) {
            activeDraft = latestDraftRef.current;
            serverStyle = latestStyleRef.current;
            if (!activeDraft || !serverStyle) break;

            if (activeDraft.editSeq === lastAttemptedSeq && remainingForce.length === 0) {
              break;
            }

            const rawTpl = resolveRawTemplate(
              activeDraft.current.templateId,
              activeDraft.explicitTemplateChanged,
              serverStyle,
              latestTemplatesRef.current,
              latestConfigRef.current?.defaultTemplateId,
            );
            const alignedBound = rawTpl
              ? bindTemplateToStyleBlocks(
                  rawTpl,
                  serverStyle.blocks,
                  activeDraft.templateBlockIdMap,
                )
              : null;

            const prepared = buildSourceUpdatePayload({
              draft: activeDraft,
              serverStyle,
              alignedBoundTemplate: alignedBound,
              forceOverwriteFields: remainingForce,
              includeConflicted: false,
            });

            if (!prepared) {
              if (activeDraft.conflictedFields.length === 0) {
                commitDraft(undefined);
                if (appliedAtLeastOnce && !options?.silent) {
                  toast.success(t("source.draftSaved"));
                }
                return serverStyle;
              }
              return null;
            }

            lastAttemptedSeq = activeDraft.editSeq;
            remainingForce = [];

            if (
              prepared.forcedFields.size === 0 &&
              activeDraft.pendingUpdateOperationId !== prepared.request.operationId
            ) {
              commitDraft({
                ...activeDraft,
                pendingUpdateOperationId: prepared.request.operationId,
              });
            }

            const result = await distillApi.updateStyle(serverStyle.id, prepared.request);

            if (result.type === "applied") {
              appliedAtLeastOnce = true;
              latestStyleRef.current = result.style;
              latestBaselineRef.current = buildBaselineValues(
                result.style,
                latestTemplatesRef.current,
                latestConfigRef.current?.defaultTemplateId,
              );
              serverStyle = result.style;
              onStyleUpdated(result.style);

              const latestNow = latestDraftRef.current;
              if (!latestNow) {
                if (!options?.silent) toast.success(t("source.draftSaved"));
                return result.style;
              }

              const reportedApplied =
                result.appliedFields.length > 0
                  ? result.appliedFields
                  : collectSubmittedFields(prepared.request);
              const appliedNormalized = new Set<string>([
                ...reportedApplied.map(normalizeConflictField),
                ...prepared.forcedFields,
              ]);
              const remainingConflictSet = new Set(
                latestNow.conflictedFields
                  .map(normalizeConflictField)
                  .filter((f) => !appliedNormalized.has(f)),
              );

              const advanced = advanceConfirmedBase({
                draft: {
                  ...latestNow,
                  conflictedFields: Array.from(remainingConflictSet),
                  unresolvedFieldConflicts: latestNow.unresolvedFieldConflicts.filter(
                    (item) => !appliedNormalized.has(normalizeConflictField(item.field)),
                  ),
                  unresolvedSourceConflicts: latestNow.unresolvedSourceConflicts.filter(
                    (item) => !appliedNormalized.has(normalizeConflictField(item.field)),
                  ),
                  pendingUpdateOperationId: null,
                },
                remoteStyle: result.style,
                appliedFields: appliedNormalized,
                remainingConflicts: remainingConflictSet,
                templates: latestTemplatesRef.current,
                defaultTemplateId: latestConfigRef.current?.defaultTemplateId,
              });

              const nextRawTpl = resolveRawTemplate(
                advanced.current.templateId,
                advanced.explicitTemplateChanged,
                result.style,
                latestTemplatesRef.current,
                latestConfigRef.current?.defaultTemplateId,
              );
              const nextAlignedBound = nextRawTpl
                ? bindTemplateToStyleBlocks(
                    nextRawTpl,
                    result.style.blocks,
                    advanced.templateBlockIdMap,
                  )
                : null;
              const stillHasDiff =
                buildSourceUpdatePayload({
                  draft: advanced,
                  serverStyle: result.style,
                  alignedBoundTemplate: nextAlignedBound,
                  includeConflicted: true,
                }) !== null;

              if (
                latestNow.editSeq === prepared.submittedEditSeq &&
                !stillHasDiff &&
                remainingConflictSet.size === 0
              ) {
                commitDraft(undefined);
                if (!options?.silent) toast.success(t("source.draftSaved"));
                return result.style;
              }

              commitDraft({
                ...advanced,
                dirty: stillHasDiff || remainingConflictSet.size > 0,
              });

              if (latestNow.editSeq === prepared.submittedEditSeq) {
                if (remainingConflictSet.size === 0 && !stillHasDiff) {
                  if (!options?.silent) toast.success(t("source.draftSaved"));
                  return result.style;
                }
                return null;
              }
              // User kept editing while update was in flight: continue loop to flush newest edits.
              continue;
            }

            if (result.type === "partial_conflict") {
              latestStyleRef.current = result.style;
              latestBaselineRef.current = buildBaselineValues(
                result.style,
                latestTemplatesRef.current,
                latestConfigRef.current?.defaultTemplateId,
              );
              onStyleUpdated(result.style);

              const latestNow = latestDraftRef.current ?? activeDraft;
              const appliedNormalized = new Set(result.appliedFields.map(normalizeConflictField));

              const mergedFieldMap = new Map<string, DistillFieldConflict>();
              for (const item of latestNow.unresolvedFieldConflicts) {
                const key = normalizeConflictField(item.field);
                if (!appliedNormalized.has(key)) mergedFieldMap.set(key, item);
              }
              for (const item of result.fieldConflicts) {
                mergedFieldMap.set(normalizeConflictField(item.field), item);
              }

              const mergedSourceMap = new Map<string, DistillSourceConflict>();
              for (const item of latestNow.unresolvedSourceConflicts) {
                const key = normalizeConflictField(item.field);
                if (!appliedNormalized.has(key)) mergedSourceMap.set(key, item);
              }
              for (const item of result.sourceConflicts) {
                mergedSourceMap.set(normalizeConflictField(item.field), item);
              }

              const nextConflictedSet = new Set<string>([
                ...latestNow.conflictedFields
                  .map(normalizeConflictField)
                  .filter((f) => !appliedNormalized.has(f)),
                ...mergedFieldMap.keys(),
                ...mergedSourceMap.keys(),
              ]);

              // Advance base ONLY for applied/untouched fields; keep conflicted baselines frozen.
              const advanced = advanceConfirmedBase({
                draft: {
                  ...latestNow,
                  conflictedFields: Array.from(nextConflictedSet),
                  unresolvedFieldConflicts: Array.from(mergedFieldMap.values()),
                  unresolvedSourceConflicts: Array.from(mergedSourceMap.values()),
                  pendingUpdateOperationId: null,
                  dirty: true,
                },
                remoteStyle: result.style,
                appliedFields: appliedNormalized,
                remainingConflicts: nextConflictedSet,
                templates: latestTemplatesRef.current,
                defaultTemplateId: latestConfigRef.current?.defaultTemplateId,
              });

              commitDraft({ ...advanced, dirty: true });
              return null;
            }

            if (mountedRef.current) {
              setSaveError(t("source.draftSaveFailed"));
            }
            if (!options?.silent) toast.error(t("source.draftSaveFailed"));
            return null;
          }

          const finalDraft = latestDraftRef.current;
          const finalStyle = latestStyleRef.current;
          if (finalDraft && (finalDraft.dirty || finalDraft.conflictedFields.length > 0)) {
            return null;
          }
          return finalStyle;
        } catch (error) {
          const msg = formatDistillApiError(t, error, "source.draftSaveFailed", isZh);
          if (mountedRef.current) {
            setSaveError(msg);
          }
          if (!options?.silent) toast.error(msg);
          return null;
        } finally {
          if (mountedRef.current) {
            setSavingDraft(false);
          }
        }
      });
    },
    [commitDraft, isZh, onStyleCreated, onStyleUpdated, runSerialized, t],
  );

  /**
   * Strict precondition flush for model distillation:
   * returns a confirmed `DistillStyleDetail` ONLY when there are zero unresolved conflicts,
   * zero unconfirmed diffs, and exact source text / selection parity with the server snapshot
   * (unless using an imported book material, which replaces the pasted source text).
   */
  const flushForAction = React.useCallback(
    async (options?: { usingMaterial?: boolean }): Promise<DistillStyleDetail | null> => {
      flushDistillLocalDraft(latestDraftKeyRef.current);
      const confirmed = await persistDraftNow({ silent: true });
      if (!confirmed) return null;

      const targetDraftId = latestDraftIdRef.current;
      if (targetDraftId && confirmed.id !== targetDraftId) return null;

      const latestDraft = latestDraftRef.current;
      if (latestDraft) {
        if (latestDraft.conflictedFields.length > 0) return null;
        const rawTpl = resolveRawTemplate(
          latestDraft.current.templateId,
          latestDraft.explicitTemplateChanged,
          confirmed,
          latestTemplatesRef.current,
          latestConfigRef.current?.defaultTemplateId,
        );
        const alignedBound = rawTpl
          ? bindTemplateToStyleBlocks(rawTpl, confirmed.blocks, latestDraft.templateBlockIdMap)
          : null;
        if (
          buildSourceUpdatePayload({
            draft: latestDraft,
            serverStyle: confirmed,
            alignedBoundTemplate: alignedBound,
            includeConflicted: true,
          }) !== null
        ) {
          return null;
        }
      }

      if (options?.usingMaterial) {
        return confirmed;
      }

      const latestValues = latestStateRef.current;
      if (!confirmed.source || confirmed.source.content !== latestValues.sourceText) {
        return null;
      }
      if (latestValues.extractScopeMode === "selection") {
        const localSel = clampSelectionToText(latestValues.selection, latestValues.sourceText);
        const serverSel = confirmed.selection;
        if (
          !localSel ||
          !serverSel ||
          serverSel.sourceId !== confirmed.source.id ||
          serverSel.sourceVersion !== confirmed.source.version ||
          serverSel.startOffset !== localSel.startOffset ||
          serverSel.endOffset !== localSel.endOffset
        ) {
          return null;
        }
      }
      return confirmed;
    },
    [persistDraftNow],
  );

  // Debounced auto-save whenever user edits non-empty content (pauses during IME composition & conflicts).
  React.useEffect(() => {
    if (!isDirty || hasUnresolvedConflict) return;
    if (!style && !hasSubstantiveInput) return;
    const timer = setTimeout(() => {
      const currentDraft = latestDraftRef.current;
      if (isComposingRef.current || !currentDraft || currentDraft.conflictedFields.length > 0) {
        return;
      }
      void persistDraftNow({ silent: true });
    }, 1200);
    return () => clearTimeout(timer);
  }, [hasSubstantiveInput, hasUnresolvedConflict, isDirty, persistDraftNow, savedDraft?.editSeq, style]);

  // Flush non-conflicted dirty draft on leave without ever auto-overwriting conflicts;
  // on failure or conflict, PersistedSourceDraft stays preserved in sessionStorage.
  const persistRef = React.useRef(persistDraftNow);
  persistRef.current = persistDraftNow;
  React.useEffect(() => {
    return () => {
      const currentDraft = latestDraftRef.current;
      if (!currentDraft || !currentDraft.dirty || currentDraft.conflictedFields.length > 0) {
        return;
      }
      const substantive =
        currentDraft.current.name.trim().length > 0 ||
        currentDraft.current.sourceText.trim().length > 0 ||
        currentDraft.current.supplementText.trim().length > 0;
      if (latestStyleRef.current || currentDraft.persistedStyleId !== null || substantive) {
        void persistRef.current({ silent: true });
      }
    };
  }, []);

  // Resolve effective model choice: explicit style/run selection -> default config -> current chat model.
  const inheritedChatChoice = chatChoice(settings, currentAssistant ?? undefined);
  const inheritedDefaultChoice: ModelChoice = config?.defaultModel?.modelId
    ? {
        modelId: config.defaultModel.modelId,
        cliEffort: config.defaultModel.thinkingEffort ?? null,
      }
    : inheritedChatChoice;
  const effectiveChoice: ModelChoice = state.modelConfig?.modelId
    ? {
        modelId: state.modelConfig.modelId,
        cliEffort: state.modelConfig.thinkingEffort ?? null,
      }
    : inheritedDefaultChoice;

  const { provider: effectiveProvider, model: effectiveModel } = findProviderAndModel(
    settings,
    effectiveChoice.modelId,
  );
  const effectiveCliDetails = choiceDetails(
    settings,
    effectiveChoice,
    (key) => t(`cli:${key}`, { defaultValue: key }),
  );
  const effectiveIsCli = isCliModel(settings, effectiveChoice.modelId);
  const effectiveIsSiwc =
    effectiveProvider?.type === "siwc" ||
    Boolean(effectiveModel && isSiwcModel(settings, effectiveModel));
  const effectiveSupportsReasoning =
    !effectiveIsCli && Boolean(effectiveModel?.abilities?.includes("REASONING"));
  const effectiveMissing =
    Boolean(effectiveChoice.modelId) &&
    (!effectiveProvider ||
      !effectiveModel ||
      (!effectiveProvider.enabled && effectiveProvider.type !== "antigravity_cli"));
  const effectiveCliIssue = Boolean(effectiveCliDetails.issue);
  const hasAnyModel = hasUsableNonSiwcChatModel(settings);

  const bookAutoNameRef = React.useRef<string | null>(null);
  const ensureStyleForBookImport = React.useCallback(
    async (
      autoNameIfEmpty: string,
    ): Promise<{ style: DistillStyleDetail; autoNamed: boolean } | null> => {
      // A name taken from an earlier file that failed to import is still ours to replace.
      const currentName = latestStateRef.current.name.trim();
      const isNameEmpty = currentName.length === 0 || currentName === bookAutoNameRef.current;
      if (isNameEmpty) {
        bookAutoNameRef.current = autoNameIfEmpty.trim();
        updateState((prev) => ({ ...prev, name: autoNameIfEmpty }));
      }
      if (latestStyleRef.current) {
        return { style: latestStyleRef.current, autoNamed: isNameEmpty };
      }
      const created = await persistDraftNow({ silent: true });
      if (!created) return null;
      return { style: created, autoNamed: isNameEmpty };
    },
    [persistDraftNow, updateState],
  );

  const handleAutoNameImportedBook = React.useCallback(
    (autoNameBaseline: string, bookTitle: string) => {
      const trimmedBook = bookTitle.trim();
      bookAutoNameRef.current = null;
      if (!trimmedBook || trimmedBook === autoNameBaseline.trim()) return;
      if (latestStateRef.current.name.trim() !== autoNameBaseline.trim()) return;
      updateState((prev) => ({ ...prev, name: trimmedBook }));
      void persistDraftNow({ silent: true });
    },
    [persistDraftNow, updateState],
  );

  const materialsCtrl = useDistillMaterials({
    styleId: style?.id ?? null,
    styleRevision: style?.revision ?? null,
    modelId: effectiveChoice.modelId ?? null,
    ensureStyleForImport: ensureStyleForBookImport,
    onAutoNameImportedBook: handleAutoNameImportedBook,
  });

  const activeMaterials = materialsCtrl.activeMaterials;
  const activeMaterial = materialsCtrl.activeMaterial;
  const hasActiveMaterials = activeMaterials.length > 0;

  const [sourceInputMode, setSourceInputMode] = React.useState<"paste" | "book">("paste");
  const [materialMode, setMaterialMode] = React.useState<DistillMultiMaterialMode>("combined");
  const [consolidate, setConsolidate] = React.useState(true);
  const [batchOptions, setBatchOptions] = React.useState<DistillBatchOptions>({
    mode: "auto",
    tokensPerBatch: null,
    chaptersPerBatch: null,
  });
  const [separateResult, setSeparateResult] = React.useState<SeparateRunResultState | null>(null);
  const [adoptedLegacyPasteText, setAdoptedLegacyPasteText] = React.useState<string | null>(null);
  const [aiSelectionDialog, setAiSelectionDialog] = React.useState<{
    open: boolean;
    workId: string | null;
  }>({ open: false, workId: null });

  const lastActiveMaterialIdsRef = React.useRef<string[]>([]);
  const prevActiveKeyRef = React.useRef<string>("");
  const prevInputStyleIdRef = React.useRef<string | null>(effectiveDraftId);

  React.useEffect(() => {
    if (prevInputStyleIdRef.current !== effectiveDraftId) {
      prevInputStyleIdRef.current = effectiveDraftId;
      lastActiveMaterialIdsRef.current = [];
      prevActiveKeyRef.current = "";
      setSourceInputMode("paste");
      setMaterialMode("combined");
      setBatchOptions({ mode: "auto", tokensPerBatch: null, chaptersPerBatch: null });
      setSeparateResult(null);
      setAdoptedLegacyPasteText(null);
      setAiSelectionDialog({ open: false, workId: null });
    }
  }, [effectiveDraftId]);

  const activeMaterialsKey = activeMaterials.map((m) => m.id).join(",");
  React.useEffect(() => {
    if (activeMaterialsKey.length > 0) {
      lastActiveMaterialIdsRef.current = activeMaterials.map((m) => m.id);
      if (prevActiveKeyRef.current.length === 0) {
        setSourceInputMode("book");
      }
    }
    prevActiveKeyRef.current = activeMaterialsKey;
  }, [activeMaterials, activeMaterialsKey]);

  const handleSourceInputModeChange = (nextMode: "paste" | "book") => {
    setSourceInputMode(nextMode);
    if (nextMode === "paste") {
      if (activeMaterials.length > 0) {
        void materialsCtrl.activateMaterial(null);
      }
      return;
    }
    if (activeMaterials.length === 0 && materialsCtrl.materials.length > 0) {
      const preferredIds = lastActiveMaterialIdsRef.current.filter((id) =>
        materialsCtrl.materials.some((m) => m.id === id),
      );
      if (preferredIds.length > 0) {
        void (async () => {
          for (const id of preferredIds) {
            await materialsCtrl.setMaterialActive(id, true);
          }
        })();
      } else {
        void materialsCtrl.setMaterialActive(materialsCtrl.materials[0].id, true);
      }
    }
  };

  const handleAdoptLegacyPaste = React.useCallback(async () => {
    const rawText = latestStateRef.current.sourceText;
    if (rawText.trim().length === 0) return;
    const defaultTitle =
      latestStateRef.current.name.trim() || t("book.legacyPasteDefaultTitle");
    const created = await materialsCtrl.pasteNamedMaterial(defaultTitle, rawText);
    if (created) {
      setAdoptedLegacyPasteText(rawText);
    }
  }, [materialsCtrl, t]);

  const effectiveTargetBlocks: DistillTemplateBlock[] = React.useMemo(() => {
    if (!boundTemplate) return [];
    if (state.extractTargetMode === "partial") {
      const chosen = new Set(effectiveSelectedBlockIds);
      return boundTemplate.blocks.filter((b) => chosen.has(b.id));
    }
    return boundTemplate.blocks.filter((b) => b.enabled);
  }, [boundTemplate, effectiveSelectedBlockIds, state.extractTargetMode]);

  const effectiveMultiMode: DistillMultiMaterialMode =
    activeMaterials.length >= 2 ? materialMode : "combined";
  const taskSamplingActive = React.useMemo(
    () => isTaskSamplingActive(activeMaterials),
    [activeMaterials],
  );
  const effectiveTargetBlockIds = React.useMemo(
    () => effectiveTargetBlocks.map((block) => block.id),
    [effectiveTargetBlocks],
  );

  const requestEstimate = React.useMemo(() => {
    if (boundTemplate?.tier !== "professional") return null;
    const available = materialsCtrl.capacity?.availableTokens;
    const runs = effectiveMultiMode === "separate" ? activeMaterials.map((m) => [m]) : [activeMaterials];
    return runs.reduce((total, run) => {
      let covered = 0;
      for (const block of effectiveTargetBlocks) {
        const sources = effectiveMultiMode === "assigned"
          ? run.filter((m) => m.blockIds?.includes(block.id))
          : run;
        if (effectiveMultiMode === "assigned" && !sources.length) continue;
        covered++;
        let batches = 0;
        if (batchOptions.mode === "manual") {
          batches = estimateMultiMaterialManualBatchCount(
            sources, batchOptions.tokensPerBatch, batchOptions.chaptersPerBatch, taskSamplingActive,
          ) ?? 0;
        } else if (batchOptions.mode === "auto" && available && available > 0) {
          const tokens = sources.reduce((sum, m) => sum + estimateTokensForRanges(
            m.sections, computeEffectiveMaterialRangesForRun(m, taskSamplingActive),
          ), 0);
          batches = Math.ceil(tokens / available);
        }
        total += 1 + (batches > 1 ? batches : 0);
      }
      return total + (covered > 1 && consolidate ? 1 : 0);
    }, 0);
  }, [activeMaterials, batchOptions, boundTemplate?.tier, consolidate, effectiveMultiMode,
    effectiveTargetBlocks, materialsCtrl.capacity, taskSamplingActive]);

  // In `assigned` mode, empty `blockIds` means unassigned (does NOT participate).
  const assignedAllBlocksUncovered = React.useMemo(() => {
    if (activeMaterials.length < 2 || effectiveMultiMode !== "assigned") return false;
    if (effectiveTargetBlocks.length === 0) return true;
    const covered = new Set<string>();
    for (const m of activeMaterials) {
      const assigned = m.blockIds ?? [];
      if (assigned.length === 0) continue;
      if (sumRangeChars(computeEffectiveMaterialRangesForRun(m, taskSamplingActive)) === 0) {
        continue;
      }
      for (const id of assigned) covered.add(id);
    }
    return !effectiveTargetBlocks.some((b) => covered.has(b.id));
  }, [activeMaterials, effectiveMultiMode, effectiveTargetBlocks, taskSamplingActive]);

  const selectedTextSlice = React.useMemo(() => {
    if (state.extractScopeMode !== "selection" || !state.selection) return "";
    const clamped = clampSelectionToText(state.selection, state.sourceText);
    if (!clamped) return "";
    return state.sourceText.slice(clamped.startOffset, clamped.endOffset);
  }, [state.extractScopeMode, state.selection, state.sourceText]);

  const effectiveSourceForRun =
    state.extractScopeMode === "selection" ? selectedTextSlice : state.sourceText;

  const currentJobStatus = activeJob?.status ?? activeJobBrief?.status ?? null;
  const jobIsActive = Boolean(currentJobStatus && isJobActiveLike(currentJobStatus));
  const partialMissingBlocks =
    state.extractTargetMode === "partial" && effectiveSelectedBlockIds.length === 0;

  const manualBatchInvalid =
    hasActiveMaterials &&
    batchOptions.mode === "manual" &&
    !(batchOptions.tokensPerBatch && batchOptions.tokensPerBatch > 0) &&
    !(batchOptions.chaptersPerBatch && batchOptions.chaptersPerBatch > 0);

  const startDisabledReason: string | null = React.useMemo(() => {
    if (jobIsActive && effectiveMultiMode !== "separate") return t("job.running");
    if (hasUnresolvedConflict) return t("editor.conflictTitle");
    if (materialsCtrl.conflictedMaterials.length > 0) {
      return t("book.crossDeviceConflictTitle");
    }
    if (hasActiveMaterials) {
      const isSeparate = effectiveMultiMode === "separate";
      if (isSeparate) {
        if (activeMaterials.every((m) => !m.textAvailable)) return t("book.textUnavailable");
        if (activeMaterials.every((m) => Boolean(m.rangesNeedReview))) {
          return t("job.errorRangesNeedReview");
        }
      } else {
        const missingTextMat = activeMaterials.find((m) => !m.textAvailable);
        if (missingTextMat) return t("book.textUnavailable");
        const needsReviewMat = activeMaterials.find((m) => Boolean(m.rangesNeedReview));
        if (needsReviewMat) return t("job.errorRangesNeedReview");
      }

      const participating = computeParticipatingMaterialsForRun(
        activeMaterials,
        effectiveMultiMode,
        effectiveTargetBlockIds,
      );
      const totalEffectiveChars = participating.reduce(
        (sum, m) => sum + sumRangeChars(computeEffectiveMaterialRangesForRun(m, taskSamplingActive)),
        0,
      );
      // An empty-sample book does NOT block sibling books; only block when the entire run has 0 chars.
      if (effectiveMultiMode === "assigned" && assignedAllBlocksUncovered) {
        return t("book.assignedAllBlocksUncovered");
      }
      if (totalEffectiveChars === 0) {
        return taskSamplingActive ? t("sampling.emptySamplesWarning") : t("book.emptySelectionHint");
      }
      if (manualBatchInvalid) return t("book.batchManualRequired");
    } else if (sourceInputMode === "book") {
      if (materialsCtrl.isImporting) {
        return t("book.importing", {
          name: materialsCtrl.importEntries[0]?.fileName ?? "",
        });
      }
      if (materialsCtrl.materials.length > 0) {
        return t("book.noActiveMaterialsHint");
      }
      return t("book.supportedFormats");
    } else {
      if (state.extractScopeMode === "selection" && selectedTextSlice.trim().length === 0) {
        return t("source.selectionEmpty");
      }
      if (effectiveSourceForRun.trim().length === 0) return t("source.emptyInputHint");
    }
    if (effectiveIsSiwc) return t("source.modelSiwcBlocked");
    if (effectiveMissing) return t("source.modelMissing");
    if (!effectiveChoice.modelId || !hasAnyModel) return t("source.modelUnavailable");
    if (effectiveCliIssue) return effectiveCliDetails.label;
    if (partialMissingBlocks) {
      return l(
        t,
        "source.selectBlocksEmpty",
        "局部提炼请至少勾选一个类块。",
        "Select at least one block for partial distillation.",
        isZh,
      );
    }
    return null;
  }, [
    activeMaterials,
    assignedAllBlocksUncovered,
    effectiveChoice.modelId,
    effectiveCliDetails.label,
    effectiveCliIssue,
    effectiveIsSiwc,
    effectiveMissing,
    effectiveMultiMode,
    effectiveSourceForRun,
    effectiveTargetBlockIds,
    hasActiveMaterials,
    hasAnyModel,
    hasUnresolvedConflict,
    isZh,
    jobIsActive,
    manualBatchInvalid,
    materialsCtrl.conflictedMaterials.length,
    materialsCtrl.importEntries,
    materialsCtrl.isImporting,
    materialsCtrl.materials.length,
    partialMissingBlocks,
    selectedTextSlice,
    sourceInputMode,
    state.extractScopeMode,
    t,
    taskSamplingActive,
  ]);

  const handleTextareaSelect = () => {
    const el = textareaRef.current;
    if (!el) return;
    const start = el.selectionStart ?? 0;
    const end = el.selectionEnd ?? 0;
    lastSelRef.current = { start, end };
    if (end > start) {
      const snappedStart = snapSurrogateOffset(state.sourceText, start, false);
      const snappedEnd = snapSurrogateOffset(state.sourceText, end, true);
      if (snappedEnd > snappedStart) {
        setLiveHighlight({ start: snappedStart, end: snappedEnd });
        return;
      }
    }
    setLiveHighlight(null);
  };

  const handleSourceTextChange = (event: React.ChangeEvent<HTMLTextAreaElement>) => {
    const newText = event.target.value;
    const newSel = {
      start: event.target.selectionStart ?? newText.length,
      end: event.target.selectionEnd ?? newText.length,
    };
    const oldSel = lastSelRef.current;
    const compStart = isComposingRef.current ? composingStartRef.current : null;
    lastSelRef.current = newSel;
    setLiveHighlight(null);

    updateState((prev) => {
      const diff = inferTextChangeStep(prev.sourceText, oldSel, newText, newSel, compStart);
      const nextSelection =
        prev.selection && diff
          ? mapSelectionRange(prev.selection, diff, newText)
          : clampSelectionToText(prev.selection, newText);
      return {
        ...prev,
        sourceText: newText,
        selection: nextSelection,
      };
    });
  };

  const buildRangeFromHighlight = (hl: { start: number; end: number }): DistillTextSelection => ({
    sourceId: style?.source?.id ?? state.sourceId,
    sourceVersion: style?.source?.version ?? state.sourceVersion,
    startOffset: hl.start,
    endOffset: hl.end,
  });

  const handleApplyHighlightSelection = () => {
    if (!liveHighlight || liveHighlight.end <= liveHighlight.start) return;
    const range = buildRangeFromHighlight(liveHighlight);
    updateState(
      (prev) => ({
        ...prev,
        extractScopeMode: "selection",
        selection: range,
      }),
      { retryField: "selection" },
    );
  };

  const handleScopeChange = (nextScope: DistillExtractScopeMode) => {
    if (nextScope === "full") {
      updateState((prev) => ({ ...prev, extractScopeMode: "full" }), { retryField: "selection" });
      return;
    }
    if (liveHighlight && liveHighlight.end > liveHighlight.start) {
      const range = buildRangeFromHighlight(liveHighlight);
      updateState(
        (prev) => ({
          ...prev,
          extractScopeMode: "selection",
          selection: range,
        }),
        { retryField: "selection" },
      );
    } else {
      updateState((prev) => ({ ...prev, extractScopeMode: "selection" }), {
        retryField: "selection",
      });
    }
  };

  const handleClearSelection = () => {
    updateState(
      (prev) => ({
        ...prev,
        extractScopeMode: "full",
        selection: null,
      }),
      { retryField: "selection" },
    );
  };

  const handleTemplateChange = (nextTemplateId: string) => {
    const nextTpl = templates.find((tpl) => tpl.id === nextTemplateId);
    if (!nextTpl) return;
    const hasPersistedBlocks = Boolean(style && style.blocks.length > 0);
    updateState(
      (prev) => ({
        ...prev,
        templateId: nextTpl.id,
        selectedBlockIds:
          hasPersistedBlocks || prev.selectedBlockIds === null
            ? prev.selectedBlockIds
            : remapSelectedBlocksForTemplate(prev.selectedBlockIds, selectedRawTemplate, nextTpl),
      }),
      {
        explicitTemplateChanged: true,
        invalidateCreatePlan: !style,
      },
    );
  };

  const handleTogglePartialBlock = (blockId: string, checked: boolean) => {
    updateState(
      (prev) => {
        const currentIds = resolveSelectedBlockIdsForTemplate(
          prev.selectedBlockIds,
          boundTemplate,
          templateBlockIdMap,
        );
        const exists = currentIds.includes(blockId);
        if (checked && !exists) {
          const nextSet = new Set([...currentIds, blockId]);
          const ordered = boundTemplate
            ? boundTemplate.blocks.filter((b) => nextSet.has(b.id)).map((b) => b.id)
            : [...currentIds, blockId];
          return { ...prev, selectedBlockIds: ordered };
        }
        if (!checked && exists) {
          return {
            ...prev,
            selectedBlockIds: currentIds.filter((id) => id !== blockId),
          };
        }
        return prev;
      },
      { retryField: "targetBlocks" },
    );
  };

  const handleSaveExtraAsTemplate = async (name: string) => {
    if (!selectedRawTemplate) return;
    const trimmedName =
      name.trim() || t("template.duplicateName", { name: selectedRawTemplate.name });
    const extra = state.supplementText.trim();
    const nextGeneral = extra
      ? selectedRawTemplate.generalPrompt
        ? `${selectedRawTemplate.generalPrompt}\n\n${extra}`
        : extra
      : selectedRawTemplate.generalPrompt;
    const now = Date.now();
    const newTemplate: DistillTemplate = {
      ...selectedRawTemplate,
      id: createId(),
      name: trimmedName,
      builtIn: false,
      baseBuiltInId: selectedRawTemplate.builtIn
        ? selectedRawTemplate.id
        : (selectedRawTemplate.baseBuiltInId ?? null),
      generalPrompt: nextGeneral,
      outputFormat: normalizeOutputFormat(selectedRawTemplate.outputFormat),
      revision: 1,
      createdAt: now,
      updatedAt: now,
    };

    try {
      const result = await distillApi.saveTemplate({
        operationId: createDistillOperationId(),
        template: newTemplate,
        baseRevision: null,
      });
      if (result.type === "saved") {
        setSaveTemplateOpen(false);
        await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.templates() });
        updateState(
          (prev) => ({
            ...prev,
            templateId: result.template.id,
          }),
          { explicitTemplateChanged: true, invalidateCreatePlan: !style },
        );
        toast.success(t("template.saved"));
      } else {
        toast.error(t("template.saveFailed"));
      }
    } catch (err) {
      toast.error(formatDistillApiError(t, err, "template.saveFailed", isZh));
    }
  };

  /**
   * Build the canonical `DistillStartJobRequest` for the confirmed style and active materials.
   * Used both by direct extraction start and by AI selection's frozen start context.
   */
  const buildConfirmedStartRequest = React.useCallback(
    (params: {
      operationId: string;
      confirmedStyle: DistillStyleDetail;
      confirmedMaterials: DistillMaterial[];
      forceNonStream?: boolean;
      selectionWorkId?: string | null;
      overrideMaterialMode?: "combined" | "assigned";
    }): {
      request: DistillStartJobRequest;
      targetBlocks: DistillTemplateBlock[];
    } | null => {
      const {
        operationId,
        confirmedStyle,
        confirmedMaterials,
        forceNonStream = false,
        selectionWorkId = null,
        overrideMaterialMode,
      } = params;

      const confirmedRawTpl = resolveRawTemplate(
        confirmedStyle.templateId,
        false,
        confirmedStyle,
        latestTemplatesRef.current,
        latestConfigRef.current?.defaultTemplateId,
      );
      const confirmedBoundTemplate = confirmedRawTpl
        ? bindTemplateToStyleBlocks(
            confirmedRawTpl,
            confirmedStyle.blocks,
            styleBlockMapRef.current.map,
          )
        : null;
      const confirmedSelectedBlockIds =
        confirmedStyle.extractTargetMode === "partial"
          ? resolveSelectedBlockIdsForTemplate(
              confirmedStyle.selectedBlockIds ?? null,
              confirmedBoundTemplate,
              styleBlockMapRef.current.map,
            )
          : null;

      if (
        confirmedStyle.extractTargetMode === "partial" &&
        (!confirmedSelectedBlockIds || confirmedSelectedBlockIds.length === 0)
      ) {
        toast.error(
          l(
            t,
            "source.selectBlocksEmpty",
            "局部提炼请至少勾选一个类块。",
            "Select at least one block for partial distillation.",
            isZh,
          ),
        );
        return null;
      }

      const targetBlocks = confirmedBoundTemplate
        ? confirmedStyle.extractTargetMode === "partial" && confirmedSelectedBlockIds
          ? confirmedBoundTemplate.blocks.filter((b) => confirmedSelectedBlockIds.includes(b.id))
          : confirmedBoundTemplate.blocks.filter((b) => b.enabled)
        : [];

      const effectiveModelConfig = buildModelSelection(
        settings,
        effectiveChoice,
        forceNonStream ? false : (confirmedStyle.modelConfig?.streamOverride ?? null),
      );

      if (confirmedMaterials.length > 0) {
        const effectiveBatchOptions: DistillBatchOptions =
          batchOptions.mode === "manual"
            ? {
                mode: "manual",
                tokensPerBatch: batchOptions.tokensPerBatch ?? null,
                chaptersPerBatch: batchOptions.chaptersPerBatch ?? null,
              }
            : { mode: batchOptions.mode };
        const refs: DistillMaterialRef[] = confirmedMaterials.map((m) => ({
          id: m.id,
          revision: m.revision,
        }));
        const wireMaterialMode: "combined" | "assigned" =
          overrideMaterialMode ??
          (confirmedMaterials.length >= 2 && materialMode === "assigned" ? "assigned" : "combined");

        return {
          targetBlocks,
          request: {
            operationId,
            styleId: confirmedStyle.id,
            baseRevision: confirmedStyle.revision,
            sourceId: confirmedMaterials[0].id,
            sourceVersion: confirmedMaterials[0].revision,
            extractScopeMode: "full",
            extractTargetMode: confirmedStyle.extractTargetMode,
            selectedBlockIds: confirmedSelectedBlockIds,
            templateId: confirmedBoundTemplate?.id ?? confirmedStyle.templateId,
            templateSnapshot: confirmedBoundTemplate,
            outputFormatOverride:
              confirmedStyle.outputFormat ?? confirmedBoundTemplate?.outputFormat ?? null,
            supplementText: confirmedStyle.supplementText,
            modelConfig: effectiveModelConfig,
            retryOfJobId: null,
            batchOptions: { ...effectiveBatchOptions, consolidate },
            materials: refs,
            materialMode: wireMaterialMode,
            selectionWorkId,
          },
        };
      }

      if (!confirmedStyle.source) return null;
      const confirmedSelection =
        confirmedStyle.extractScopeMode === "selection" ? (confirmedStyle.selection ?? null) : null;
      if (confirmedStyle.extractScopeMode === "selection" && !confirmedSelection) {
        toast.error(t("source.selectionEmpty"));
        return null;
      }

      return {
        targetBlocks,
        request: {
          operationId,
          styleId: confirmedStyle.id,
          baseRevision: confirmedStyle.revision,
          sourceId: confirmedStyle.source.id,
          sourceVersion: confirmedStyle.source.version,
          sourceText: confirmedStyle.source.content,
          selection: confirmedSelection
            ? {
                ...confirmedSelection,
                sourceId: confirmedStyle.source.id,
                sourceVersion: confirmedStyle.source.version,
              }
            : null,
          extractScopeMode: confirmedStyle.extractScopeMode,
          extractTargetMode: confirmedStyle.extractTargetMode,
          selectedBlockIds: confirmedSelectedBlockIds,
          templateId: confirmedBoundTemplate?.id ?? confirmedStyle.templateId,
          templateSnapshot: confirmedBoundTemplate,
          outputFormatOverride:
            confirmedStyle.outputFormat ?? confirmedBoundTemplate?.outputFormat ?? null,
          supplementText: confirmedStyle.supplementText,
          batchOptions: { mode: "auto", consolidate },
          modelConfig: effectiveModelConfig,
          retryOfJobId: null,
        },
      };
    },
    [batchOptions, consolidate, effectiveChoice, isZh, materialMode, settings, t],
  );

  /**
   * Start a new distillation job (or separate multi-material jobs) ONLY after `flushForAction()`
   * confirms the current Source draft and all pending material edits are cleanly persisted.
   */
  const handleStartJob = React.useCallback(
    async (
      forceNonStream = false,
      options?: {
        selectionWorkId?: string | null;
        onlyMaterialIds?: string[];
      },
    ) => {
      const isSeparateRun =
        activeMaterials.length >= 2 &&
        (materialMode === "separate" || Boolean(options?.onlyMaterialIds?.length));

      if (submittingJobRef.current || (jobIsActive && !isSeparateRun)) return;
      if (latestDraftRef.current && latestDraftRef.current.conflictedFields.length > 0) {
        toast.error(t("editor.conflictTitle"));
        return;
      }
      if (materialsCtrl.conflictedMaterials.length > 0) {
        toast.error(t("book.crossDeviceConflictTitle"));
        return;
      }

      const usingMaterial = hasActiveMaterials;
      if (usingMaterial) {
        if (isSeparateRun) {
          if (activeMaterials.every((m) => !m.textAvailable)) {
            toast.error(t("book.textUnavailable"));
            return;
          }
          if (!options?.selectionWorkId && activeMaterials.every((m) => Boolean(m.rangesNeedReview))) {
            toast.error(t("job.errorRangesNeedReview"));
            return;
          }
        } else {
          if (activeMaterials.some((m) => !m.textAvailable)) {
            toast.error(t("book.textUnavailable"));
            return;
          }
          if (!options?.selectionWorkId && activeMaterials.some((m) => Boolean(m.rangesNeedReview))) {
            toast.error(t("job.errorRangesNeedReview"));
            return;
          }
        }
        if (!options?.selectionWorkId) {
          if (assignedAllBlocksUncovered) {
            toast.error(t("book.assignedAllBlocksUncovered"));
            return;
          }
          const participating = computeParticipatingMaterialsForRun(
            activeMaterials,
            effectiveMultiMode,
            effectiveTargetBlockIds,
          );
          const totalEffectiveChars = participating.reduce(
            (sum, m) =>
              sum + sumRangeChars(computeEffectiveMaterialRangesForRun(m, taskSamplingActive)),
            0,
          );
          if (totalEffectiveChars === 0) {
            toast.error(
              taskSamplingActive ? t("sampling.emptySamplesWarning") : t("book.emptySelectionHint"),
            );
            return;
          }
        }
        if (manualBatchInvalid) {
          toast.error(t("book.batchManualRequired"));
          return;
        }
      } else {
        if (state.extractScopeMode === "selection" && selectedTextSlice.trim().length === 0) {
          toast.error(t("source.selectionEmpty"));
          return;
        }
        if (effectiveSourceForRun.trim().length === 0) {
          toast.error(t("source.emptyInputHint"));
          return;
        }
      }
      if (effectiveIsSiwc) {
        toast.error(t("source.modelSiwcBlocked"));
        return;
      }
      if (effectiveMissing || !effectiveChoice.modelId) {
        toast.error(t("source.modelMissing"));
        return;
      }
      if (partialMissingBlocks) {
        toast.error(
          l(
            t,
            "source.selectBlocksEmpty",
            "局部提炼请至少勾选一个类块。",
            "Select at least one block for partial distillation.",
            isZh,
          ),
        );
        return;
      }

      const startOpId =
        options?.onlyMaterialIds && options.onlyMaterialIds.length > 0
          ? createDistillOperationId()
          : (pendingStartOpRef.current ?? createDistillOperationId());
      if (!options?.onlyMaterialIds?.length) {
        pendingStartOpRef.current = startOpId;
      }
      submittingJobRef.current = true;
      setSubmittingJob(true);
      try {
        let confirmedMaterials: DistillMaterial[] = [];
        if (usingMaterial) {
          const flushed = await materialsCtrl.flushPendingEdits();
          if (flushed.conflicted) {
            pendingStartOpRef.current = null;
            return;
          }
          confirmedMaterials = options?.onlyMaterialIds?.length
            ? flushed.activeMaterials.filter((m) => options.onlyMaterialIds!.includes(m.id))
            : flushed.activeMaterials;
          if (confirmedMaterials.length === 0) {
            toast.error(t("book.noActiveMaterialsHint"));
            return;
          }
          if (isSeparateRun) {
            if (confirmedMaterials.every((m) => !m.textAvailable)) {
              toast.error(t("book.textUnavailable"));
              return;
            }
          } else if (confirmedMaterials.some((m) => !m.textAvailable)) {
            toast.error(t("book.textUnavailable"));
            return;
          }
          if (!options?.selectionWorkId) {
            const flushedSamplingActive = isTaskSamplingActive(confirmedMaterials);
            if (
              !isSeparateRun &&
              confirmedMaterials.some((m) => Boolean(m.rangesNeedReview))
            ) {
              toast.error(t("job.errorRangesNeedReview"));
              return;
            }
            const flushedMode: DistillMultiMaterialMode = isSeparateRun
              ? "separate"
              : confirmedMaterials.length >= 2 && materialMode === "assigned"
                ? "assigned"
                : "combined";
            const flushedParticipating = computeParticipatingMaterialsForRun(
              confirmedMaterials,
              flushedMode,
              effectiveTargetBlockIds,
            );
            const totalFlushedChars = flushedParticipating.reduce(
              (sum, m) =>
                sum +
                sumRangeChars(computeEffectiveMaterialRangesForRun(m, flushedSamplingActive)),
              0,
            );
            if (totalFlushedChars === 0) {
              toast.error(
                flushedMode === "assigned"
                  ? t("book.assignedAllBlocksUncovered")
                  : flushedSamplingActive
                    ? t("sampling.emptySamplesWarning")
                    : t("book.emptySelectionHint"),
              );
              return;
            }
          }
        }

        const confirmedStyle = await flushForAction({ usingMaterial });
        if (!confirmedStyle || (!usingMaterial && !confirmedStyle.source)) {
          const msg =
            latestDraftRef.current && latestDraftRef.current.conflictedFields.length > 0
              ? t("editor.conflictTitle")
              : t("source.draftSaveFailed");
          toast.error(msg);
          return;
        }

        const built = buildConfirmedStartRequest({
          operationId: startOpId,
          confirmedStyle,
          confirmedMaterials,
          forceNonStream,
          selectionWorkId: options?.selectionWorkId ?? null,
          overrideMaterialMode: isSeparateRun ? "combined" : undefined,
        });
        if (!built) return;

        if (isSeparateRun && built.request.materials && built.request.materials.length > 0) {
          const { retryOfJobId: _omitRetry, materials: refs, ...separateBase } = built.request;
          const resp = await distillApi.startSeparateJobs({
            ...separateBase,
            materials: refs,
          });
          pendingStartOpRef.current = null;

          const titleById = new Map(
            confirmedMaterials.map((m) => [m.id, m.title || m.fileName]),
          );
          const nextItems: SeparateRunResultItem[] = resp.items.map((item, idx) => {
            const matId = item.materialId ?? confirmedMaterials[idx]?.id ?? null;
            const title =
              (matId && titleById.get(matId)) ||
              confirmedMaterials[idx]?.title ||
              confirmedMaterials[idx]?.fileName ||
              t("book.untitledPart", { index: idx + 1 });
            return {
              materialId: matId,
              title,
              accepted: item.accepted,
              reusedExisting: item.reusedExisting,
              job: item.job ?? null,
              rejection: item.rejection ?? null,
            };
          });

          if (options?.onlyMaterialIds?.length) {
            // Merge retried subset back into the previous separate results list.
            setSeparateResult((prev) => {
              if (!prev) return { operationId: resp.operationId, items: nextItems };
              const updatedByMat = new Map(
                nextItems
                  .filter((it) => it.materialId)
                  .map((it) => [it.materialId as string, it]),
              );
              return {
                operationId: resp.operationId,
                items: prev.items.map((old) =>
                  old.materialId && updatedByMat.has(old.materialId)
                    ? updatedByMat.get(old.materialId)!
                    : old,
                ),
              };
            });
          } else {
            setSeparateResult({
              operationId: resp.operationId,
              items: nextItems,
            });
          }

          void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.styles() });
          const okCount = nextItems.filter((it) => it.accepted).length;
          const failCount = nextItems.length - okCount;
          if (failCount === 0) {
            toast.success(t("book.separateAllStartedToast", { count: okCount }));
          } else {
            toast.warning(
              t("book.separatePartialToast", { succeeded: okCount, failed: failCount }),
            );
          }
          return;
        }

        const startedJob = await distillApi.startJob(built.request);
        pendingStartOpRef.current = null;
        onJobStarted(startedJob);
      } catch (error) {
        pendingStartOpRef.current = null;
        const info = extractDistillErrorInfo(error);
        toast.error(formatDistillApiError(t, error, "job.errorGeneric", isZh));
        if (
          info.activeJob ||
          info.currentStyleRevision != null ||
          info.currentSourceVersion != null ||
          info.errorCode === "source_unavailable" ||
          info.errorCode === "material_conflict"
        ) {
          void onRefreshStyle();
        }
      } finally {
        submittingJobRef.current = false;
        if (mountedRef.current) {
          setSubmittingJob(false);
        }
      }
    },
    [
      activeMaterials,
      assignedAllBlocksUncovered,
      buildConfirmedStartRequest,
      effectiveChoice.modelId,
      effectiveIsSiwc,
      effectiveMissing,
      effectiveMultiMode,
      effectiveSourceForRun,
      effectiveTargetBlockIds,
      flushForAction,
      hasActiveMaterials,
      isZh,
      jobIsActive,
      manualBatchInvalid,
      materialMode,
      materialsCtrl,
      onJobStarted,
      onRefreshStyle,
      partialMissingBlocks,
      queryClient,
      selectedTextSlice,
      state.extractScopeMode,
      t,
      taskSamplingActive,
    ],
  );

  // ---- Host callbacks for Independent Component 3: AI Selection ----

  const handleOpenAiSelectionNew = React.useCallback(async () => {
    if (!latestStyleRef.current) {
      const ensured = await persistDraftNow({ silent: true });
      if (!ensured) {
        toast.error(t("source.draftSaveFailed"));
        return;
      }
    }
    const flushed = await materialsCtrl.flushPendingEdits();
    if (flushed.conflicted) return;
    setAiSelectionDialog({ open: true, workId: null });
  }, [materialsCtrl, persistDraftNow, t]);

  const handleFlushBeforeAiSelection =
    React.useCallback(async (): Promise<DistillAiSelectionStartContext | null> => {
      if (latestDraftRef.current && latestDraftRef.current.conflictedFields.length > 0) {
        toast.error(t("editor.conflictTitle"));
        return null;
      }
      if (materialsCtrl.conflictedMaterials.length > 0) {
        toast.error(t("book.crossDeviceConflictTitle"));
        return null;
      }
      const flushed = await materialsCtrl.flushPendingEdits();
      if (flushed.conflicted) return null;
      if (flushed.activeMaterials.length === 0) {
        toast.error(t("book.noActiveMaterialsHint"));
        return null;
      }
      if (flushed.activeMaterials.some((m) => !m.textAvailable)) {
        toast.error(t("book.textUnavailable"));
        return null;
      }
      if (flushed.activeMaterials.every((m) => sumRangeChars(computeAllowedRanges(m)) === 0)) {
        toast.error(t("book.emptySelectionHint"));
        return null;
      }
      const confirmedStyle = await flushForAction({ usingMaterial: true });
      if (!confirmedStyle) {
        toast.error(t("source.draftSaveFailed"));
        return null;
      }
      const built = buildConfirmedStartRequest({
        operationId: createDistillOperationId(),
        confirmedStyle,
        confirmedMaterials: flushed.activeMaterials,
        overrideMaterialMode:
          flushed.activeMaterials.length >= 2 && materialMode === "assigned"
            ? "assigned"
            : "combined",
      });
      if (!built) return null;
      return {
        styleId: confirmedStyle.id,
        styleRevision: confirmedStyle.revision,
        materials: flushed.activeMaterials,
        materialRefs: flushed.activeMaterials.map((m) => ({ id: m.id, revision: m.revision })),
        materialMode: flushed.activeMaterials.length >= 2 ? materialMode : "combined",
        targetBlocks: built.targetBlocks,
        startJobRequest: built.request,
      };
    }, [buildConfirmedStartRequest, flushForAction, materialMode, materialsCtrl, t]);

  const handleStartExtractionWithWork = React.useCallback(
    (selectionWorkId: string) => {
      setAiSelectionDialog({ open: false, workId: null });
      void handleStartJob(false, { selectionWorkId });
    },
    [handleStartJob],
  );

  const handleDownstreamJobStarted = React.useCallback(
    (jobId: string, targetStyleId: string) => {
      setAiSelectionDialog({ open: false, workId: null });
      void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.styles() });
      if (targetStyleId && latestStyleRef.current?.id && targetStyleId !== latestStyleRef.current.id) {
        onOpenStyle?.(targetStyleId, "style");
        return;
      }
      void distillApi
        .getJob(jobId)
        .then((job) => {
          onJobStarted(job);
        })
        .catch(() => {
          void onRefreshStyle();
        });
    },
    [onJobStarted, onOpenStyle, onRefreshStyle, queryClient],
  );

  const handleRetryFailedSeparate = React.useCallback(async () => {
    if (!separateResult) return;
    const failedIds = separateResult.items
      .filter((item) => !item.accepted && item.materialId)
      .map((item) => item.materialId as string);
    if (failedIds.length === 0) return;
    await materialsCtrl.refreshMaterials().catch(() => undefined);
    await handleStartJob(false, { onlyMaterialIds: failedIds });
  }, [handleStartJob, materialsCtrl, separateResult]);

  const currentJobId = activeJob?.id ?? activeJobBrief?.jobId ?? null;
  const currentJobAttempt = activeJob?.attempt ?? activeJobBrief?.attempt ?? 1;

  /**
   * Dedicated original-snapshot retry via `POST /api/distill/jobs/{id}/retry`:
   * forwards ONLY fields actively edited by the user after the prior job (plus `streamOverride: false`
   * for non-stream retry), preserving the prior job's frozen source, selection, blocks, template,
   * supplement, and model for everything untouched.
   */
  const handleRetryJob = React.useCallback(
    async (
      forceNonStream: boolean,
      options?: DistillJobRetryActionOptions,
    ): Promise<DistillJobRetryOutcome> => {
      if (!currentJobId || submittingJobRef.current || jobIsActive) return "skipped";

      const isFrozenMaterialJob = Boolean(
        (activeJob?.sources && activeJob.sources.length > 0) ||
          activeJob?.batches?.some((batch) => batch.level === 0) ||
          (activeJob?.sourceId &&
            materialsCtrl.materials.some((m) => m.id === activeJob.sourceId)),
      );

      // Retry MUST strictly follow the prior job's frozen ranges/sources; NEVER hijack a material
      // job into `startJob` to pull in live edits or sibling books.
      if (!options?.useFinishedBatches && !isFrozenMaterialJob && !hasActiveMaterials) {
        const edited = retryEditedFieldsRef.current;
        const currentValues = latestStateRef.current;
        if (edited.has("selection") && currentValues.extractScopeMode === "full") {
          await handleStartJob(forceNonStream);
          return "started";
        }
      }

      const edited = retryEditedFieldsRef.current;
      const currentValues = latestStateRef.current;

      if (edited.has("model")) {
        if (effectiveIsSiwc) {
          toast.error(t("source.modelSiwcBlocked"));
          return "failed";
        }
        if (effectiveMissing || !effectiveChoice.modelId) {
          toast.error(t("source.modelMissing"));
          return "failed";
        }
      }

      const writesFromFinished = Boolean(options?.useFinishedBatches);
      if (
        !writesFromFinished &&
        edited.has("targetBlocks") &&
        currentValues.extractTargetMode === "partial" &&
        effectiveSelectedBlockIds.length === 0
      ) {
        toast.error(
          l(
            t,
            "source.selectBlocksEmpty",
            "局部提炼请至少勾选一个类块。",
            "Select at least one block for partial distillation.",
            isZh,
          ),
        );
        return "failed";
      }

      const retrySig = `${currentJobId}:${currentJobAttempt}:${forceNonStream}:${Boolean(options?.resendUnconfirmed)}:${Boolean(options?.useFinishedBatches)}:${latestDraftRef.current?.editSeq ?? 0}`;
      const operationId =
        pendingRetryOpRef.current?.sig === retrySig
          ? pendingRetryOpRef.current.opId
          : createDistillOperationId();
      pendingRetryOpRef.current = { sig: retrySig, opId: operationId };

      const payload: DistillRetryJobRequest = {
        operationId,
        jobId: currentJobId,
        ...(options?.resendUnconfirmed ? { resendUnconfirmed: true } : {}),
        ...(options?.useFinishedBatches ? { useFinishedBatches: true } : {}),
      };

      if (forceNonStream) {
        payload.streamOverride = false;
      } else if (edited.has("stream") && currentValues.modelConfig?.streamOverride != null) {
        payload.streamOverride = currentValues.modelConfig.streamOverride;
      }

      if (edited.has("model")) {
        const modelSel = buildModelSelection(
          settings,
          effectiveChoice,
          edited.has("stream") ? (currentValues.modelConfig?.streamOverride ?? null) : null,
        );
        if (modelSel) {
          payload.modelOverride = modelSel;
        }
      }

      if (!writesFromFinished && edited.has("selection") && currentValues.extractScopeMode === "selection") {
        const clamped = clampSelectionToText(currentValues.selection, currentValues.sourceText);
        if (clamped) {
          const syncedSource = latestStyleRef.current?.source;
          if (
            syncedSource &&
            activeJob?.sourceId &&
            syncedSource.id === activeJob.sourceId &&
            syncedSource.version === activeJob.sourceVersion &&
            syncedSource.content === currentValues.sourceText
          ) {
            payload.selectionOverride = {
              ...clamped,
              sourceId: syncedSource.id,
              sourceVersion: syncedSource.version,
            };
          } else {
            payload.selectionOverride = clamped;
          }
        }
      }

      if (!writesFromFinished && edited.has("targetBlocks") && currentValues.extractTargetMode === "partial") {
        payload.selectedBlockIds = effectiveSelectedBlockIds;
      }

      if (!writesFromFinished && edited.has("supplement")) {
        payload.supplementOverride = currentValues.supplementText;
      }

      submittingJobRef.current = true;
      setSubmittingJob(true);
      try {
        const retried = await distillApi.retryJob(payload);
        pendingRetryOpRef.current = null;
        onJobStarted(retried);
        return "started";
      } catch (error) {
        pendingRetryOpRef.current = null;
        const info = extractDistillErrorInfo(error);
        if (info.errorCode === "batch_unconfirmed") {
          const latest = await distillApi.getJob(currentJobId).catch(() => null);
          if (latest) onJobChanged(latest);
          return "batch_unconfirmed";
        }
        toast.error(formatDistillApiError(t, error, "job.errorGeneric", isZh));
        if (
          info.activeJob ||
          info.currentStyleRevision != null ||
          info.currentSourceVersion != null
        ) {
          void onRefreshStyle();
        }
        return "failed";
      } finally {
        submittingJobRef.current = false;
        if (mountedRef.current) {
          setSubmittingJob(false);
        }
      }
    },
    [
      handleStartJob,
      activeJob,
      currentJobAttempt,
      currentJobId,
      effectiveChoice,
      effectiveIsSiwc,
      effectiveMissing,
      effectiveSelectedBlockIds,
      hasActiveMaterials,
      isZh,
      jobIsActive,
      materialsCtrl.materials,
      onJobChanged,
      onJobStarted,
      onRefreshStyle,
      settings,
      t,
    ],
  );

  const handleRetryNonStream = React.useCallback(
    (options?: DistillJobRetryActionOptions) => handleRetryJob(true, options),
    [handleRetryJob],
  );

  const handleRetryManual = React.useCallback(
    (options?: DistillJobRetryActionOptions) => handleRetryJob(false, options),
    [handleRetryJob],
  );

  const handleUseFinishedBatches = React.useCallback(
    () => handleRetryJob(false, { useFinishedBatches: true }),
    [handleRetryJob],
  );

  const handleConflictKeepMine = async () => {
    const currentDraft = latestDraftRef.current;
    if (!currentDraft || currentDraft.conflictedFields.length === 0) return;
    await persistDraftNow({
      forceOverwriteFields: currentDraft.conflictedFields,
    });
  };

  const handleConflictUseLatest = () => {
    const currentDraft = latestDraftRef.current;
    const latestServer = latestStyleRef.current;
    if (!currentDraft || !latestServer) {
      commitDraft(undefined);
      void onRefreshStyle();
      return;
    }
    const adopted = advanceConfirmedBase({
      draft: {
        ...currentDraft,
        conflictedFields: [],
        unresolvedFieldConflicts: [],
        unresolvedSourceConflicts: [],
        pendingUpdateOperationId: null,
      },
      remoteStyle: latestServer,
      appliedFields: new Set(),
      remainingConflicts: new Set(),
      templates: latestTemplatesRef.current,
      defaultTemplateId: latestConfigRef.current?.defaultTemplateId,
    });
    // Explicitly replace the previously conflicted fields with server latest.
    const remote = buildBaselineValues(
      latestServer,
      latestTemplatesRef.current,
      latestConfigRef.current?.defaultTemplateId,
    );
    const conflictSet = new Set(currentDraft.conflictedFields.map(normalizeConflictField));
    const nextBase: SourceFieldValues = { ...adopted.base };
    const nextCurrent: SourceFieldValues = { ...adopted.current };
    let nextExplicitTemplate = adopted.explicitTemplateChanged;

    if (conflictSet.has("name") || conflictSet.has("source.title")) {
      nextBase.name = remote.name;
      nextBase.sourceTitle = remote.sourceTitle;
      nextCurrent.name = remote.name;
      nextCurrent.sourceTitle = remote.sourceTitle;
    }
    if (conflictSet.has("source.content")) {
      nextBase.sourceText = remote.sourceText;
      nextBase.sourceId = remote.sourceId;
      nextBase.sourceVersion = remote.sourceVersion;
      nextCurrent.sourceText = remote.sourceText;
      nextCurrent.sourceId = remote.sourceId;
      nextCurrent.sourceVersion = remote.sourceVersion;
    }
    if (conflictSet.has("selection")) {
      nextBase.selection = remote.selection;
      nextCurrent.selection = remote.selection;
    }
    if (conflictSet.has("extractScopeMode")) {
      nextBase.extractScopeMode = remote.extractScopeMode;
      nextCurrent.extractScopeMode = remote.extractScopeMode;
    }
    if (conflictSet.has("extractTargetMode")) {
      nextBase.extractTargetMode = remote.extractTargetMode;
      nextCurrent.extractTargetMode = remote.extractTargetMode;
    }
    if (conflictSet.has("selectedBlockIds")) {
      nextBase.selectedBlockIds = remote.selectedBlockIds;
      nextCurrent.selectedBlockIds = remote.selectedBlockIds;
    }
    if (conflictSet.has("templateId") || conflictSet.has("templateSnapshot")) {
      nextBase.templateId = remote.templateId;
      nextBase.templateSnapshot = remote.templateSnapshot;
      nextCurrent.templateId = remote.templateId;
      nextCurrent.templateSnapshot = remote.templateSnapshot;
      nextExplicitTemplate = false;
    }
    if (conflictSet.has("outputFormat")) {
      nextBase.outputFormat = remote.outputFormat;
      nextCurrent.outputFormat = remote.outputFormat;
    }
    if (conflictSet.has("supplementText")) {
      nextBase.supplementText = remote.supplementText;
      nextCurrent.supplementText = remote.supplementText;
    }
    if (conflictSet.has("modelConfig")) {
      nextBase.modelConfig = remote.modelConfig;
      nextCurrent.modelConfig = remote.modelConfig;
    }

    const nextDraft: PersistedSourceDraft = {
      ...adopted,
      base: nextBase,
      current: nextCurrent,
      explicitTemplateChanged: nextExplicitTemplate,
      conflictedFields: [],
      unresolvedFieldConflicts: [],
      unresolvedSourceConflicts: [],
    };
    const rawTpl = resolveRawTemplate(
      nextDraft.current.templateId,
      nextDraft.explicitTemplateChanged,
      latestServer,
      latestTemplatesRef.current,
      latestConfigRef.current?.defaultTemplateId,
    );
    const aligned = rawTpl
      ? bindTemplateToStyleBlocks(rawTpl, latestServer.blocks, nextDraft.templateBlockIdMap)
      : null;
    const stillDiff =
      buildSourceUpdatePayload({
        draft: nextDraft,
        serverStyle: latestServer,
        alignedBoundTemplate: aligned,
        includeConflicted: true,
      }) !== null;

    commitDraft(stillDiff ? { ...nextDraft, dirty: true } : undefined);
    void onRefreshStyle();
  };

  const handleConflictSaveCopy = async () => {
    try {
      const copyBaseTemplate = selectedRawTemplate ?? boundTemplate;
      const copyPlan = copyBaseTemplate ? instantiateTemplateForCreate(copyBaseTemplate) : null;
      const copyName = state.name.trim()
        ? `${state.name.trim()} (${t("editor.conflictKeepMine")})`
        : "";
      const clampedSelection =
        state.extractScopeMode === "selection"
          ? clampSelectionToText(state.selection, state.sourceText)
          : null;
      const mappedSelectedIds =
        state.extractTargetMode === "partial" && copyPlan
          ? resolveSelectedBlockIdsForTemplate(
              effectiveSelectedBlockIds,
              copyPlan.remappedTemplateSnapshot,
              copyPlan.templateToStyleIdMap,
            )
          : null;

      const created = await distillApi.createStyle({
        operationId: createDistillOperationId(),
        styleId: createId(),
        name: copyName,
        blocks: copyPlan?.createdBlocks,
        sourceTitle: copyName,
        sourceText: state.sourceText,
        selection: clampedSelection ? { ...clampedSelection, sourceVersion: 1 } : null,
        extractScopeMode: state.extractScopeMode,
        extractTargetMode: state.extractTargetMode,
        selectedBlockIds: mappedSelectedIds,
        templateId: copyPlan?.remappedTemplateSnapshot.id ?? state.templateId,
        templateSnapshot: copyPlan?.remappedTemplateSnapshot ?? null,
        outputFormat: state.outputFormat ?? copyPlan?.remappedTemplateSnapshot.outputFormat ?? null,
        supplementText: state.supplementText,
        modelConfig: state.modelConfig,
      });
      commitDraft(undefined);
      onStyleCreated(created);
      toast.success(t("source.draftSaved"));
    } catch (err) {
      toast.error(formatDistillApiError(t, err, "source.draftSaveFailed", isZh));
    }
  };

  const handleCopyExcerpt = async () => {
    if (!selectedTextSlice) return;
    try {
      await copyTextToClipboard(selectedTextSlice);
      toast.success(t("common.copied"));
    } catch {
      toast.error(t("library.copyFailed"));
    }
  };

  const hasExistingStyleContent = Boolean(
    style?.blocks.some((b) => b.content.trim().length > 0),
  );
  const currentStreamOverride = state.modelConfig?.streamOverride ?? null;
  const streamSegValue: "follow" | "on" | "off" =
    currentStreamOverride === true ? "on" : currentStreamOverride === false ? "off" : "follow";

  const assistantDefaultStreamLabel =
    currentAssistant?.streamOutput === false ? t("source.streamOff") : t("source.streamOn");

  const conflictRows = React.useMemo(() => {
    if (!savedDraft || savedDraft.conflictedFields.length === 0) return [];
    const rows: Array<{
      key: string;
      base: string;
      current: string;
      incoming: string;
    }> = [];
    for (const item of savedDraft.unresolvedFieldConflicts) {
      rows.push({
        key: `field:${item.field}`,
        base: item.baseJson,
        current: item.currentJson,
        incoming: item.proposedJson,
      });
    }
    for (const item of savedDraft.unresolvedSourceConflicts) {
      rows.push({
        key: `source:${item.field}`,
        base: item.baseValue ?? "—",
        current: item.currentValue ?? "—",
        incoming: item.proposedValue ?? "—",
      });
    }
    return rows;
  }, [savedDraft]);

  const activeBookChanged = Boolean(
    activeJob &&
      ((activeMaterial &&
        (activeMaterial.id !== activeJob.sourceId ||
          activeMaterial.revision !== activeJob.sourceVersion ||
          materialsCtrl.hasPendingEdits)) ||
        (!activeMaterial &&
          activeJob.sourceId &&
          materialsCtrl.materials.some((m) => m.id === activeJob.sourceId))),
  );
  const bookChaptersChanged = Boolean(
    activeJob &&
      activeMaterial &&
      activeMaterials.length === 1 &&
      activeMaterial.id === activeJob.sourceId &&
      (activeMaterial.revision !== activeJob.sourceVersion || materialsCtrl.hasPendingEdits),
  );

  const effectiveExtractionModel = React.useMemo(
    () => buildModelSelection(settings, effectiveChoice, state.modelConfig?.streamOverride ?? null),
    [effectiveChoice, settings, state.modelConfig?.streamOverride],
  );

  const separateFailedCount = separateResult
    ? separateResult.items.filter((item) => !item.accepted).length
    : 0;

  return (
    <div className="mx-auto max-w-3xl space-y-4 pb-8">
      {(activeJob || activeJobBrief) && (
        <DistillJobBanner
          job={activeJob}
          jobBrief={activeJobBrief}
          isPolling={isPolling}
          reconnecting={reconnecting}
          bookChaptersChanged={bookChaptersChanged}
          sourceChanged={activeBookChanged}
          styleBlocks={style?.blocks ?? null}
          onJobChanged={onJobChanged}
          onOpenCandidate={onOpenStyleTab}
          onRetryNonStream={handleRetryNonStream}
          onRetryManual={handleRetryManual}
          onUseFinishedBatches={handleUseFinishedBatches}
          onRefreshStyle={onRefreshStyle}
        />
      )}

      {/* Independent Component 3 (Banner): AI Selection status & trace banner */}
      {style?.id && (
        <DistillAiSelectionStatusBanner
          styleId={style.id}
          onOpenSelection={(workId: string) => setAiSelectionDialog({ open: true, workId })}
          onStartExtractionWithWork={handleStartExtractionWithWork}
          onDownstreamJobStarted={handleDownstreamJobStarted}
        />
      )}

      {/* Separate extraction results panel with direct child style navigation & retry-failed */}
      {separateResult && (
        <section
          aria-live="polite"
          className="space-y-2 rounded-xl border bg-card/60 p-3 text-xs"
        >
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h2 className="text-sm font-semibold text-foreground">
              {t("book.separateResultsTitle")}
            </h2>
            <div className="flex flex-wrap items-center gap-1.5">
              {separateFailedCount > 0 && (
                <Button
                  type="button"
                  variant="outline"
                  size="xs"
                  disabled={submittingJob}
                  onClick={() => void handleRetryFailedSeparate()}
                >
                  <RotateCcw className="size-3" />
                  <span>{t("book.separateRetryFailed", { count: separateFailedCount })}</span>
                </Button>
              )}
              <Button
                type="button"
                variant="ghost"
                size="xs"
                onClick={() => setSeparateResult(null)}
              >
                {t("common.close")}
              </Button>
            </div>
          </div>

          <ul className="divide-y rounded-lg border bg-background/70">
            {separateResult.items.map((item, idx) => {
              const targetStyleId = item.job?.styleId ?? null;
              const errorText = item.rejection
                ? resolveDistillErrorMessage(
                    t,
                    item.rejection.errorCode,
                    item.rejection.code,
                    "job.errorGeneric",
                    isZh,
                  )
                : null;
              return (
                <li
                  key={`${item.materialId ?? idx}-${idx}`}
                  className="flex flex-wrap items-center justify-between gap-2 px-3 py-2"
                >
                  <div className="flex min-w-0 flex-1 items-start gap-2">
                    {item.accepted ? (
                      <CheckCircle2 className="mt-0.5 size-3.5 shrink-0 text-emerald-600 dark:text-emerald-400" />
                    ) : (
                      <XCircle className="mt-0.5 size-3.5 shrink-0 text-destructive" />
                    )}
                    <div className="min-w-0 flex-1 space-y-0.5">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <span className="truncate font-medium text-foreground">{item.title}</span>
                        <Badge variant="outline" className="px-1.5 py-0 text-[10px]">
                          {item.accepted
                            ? item.reusedExisting
                              ? t("book.separateReusedBadge")
                              : t("book.separateStartedBadge")
                            : t("book.separateFailedBadge")}
                        </Badge>
                      </div>
                      {errorText && <p className="text-destructive">{errorText}</p>}
                    </div>
                  </div>

                  {item.accepted && targetStyleId && onOpenStyle && (
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => onOpenStyle(targetStyleId, "style")}
                    >
                      <span>{t("book.separateOpenStyle")}</span>
                      <ArrowRight className="size-3" />
                    </Button>
                  )}
                </li>
              );
            })}
          </ul>
        </section>
      )}

      {/* Concurrent conflict resolution panel */}
      {hasUnresolvedConflict && (
        <section
          role="alert"
          className="space-y-2.5 rounded-xl border border-amber-500/50 bg-amber-500/5 p-3 text-xs"
        >
          <div className="space-y-0.5">
            <h2 className="text-sm font-semibold text-foreground">{t("editor.conflictTitle")}</h2>
            <p className="text-muted-foreground">{t("editor.conflictDesc")}</p>
          </div>
          <div className="space-y-2">
            {conflictRows.map((row) => (
              <div
                key={row.key}
                className="grid gap-2 rounded-lg border bg-background/80 p-2 sm:grid-cols-3"
              >
                <div>
                  <div className="font-medium text-muted-foreground">{t("editor.conflictBase")}</div>
                  <pre className="mt-0.5 max-h-24 overflow-auto whitespace-pre-wrap break-words font-sans">
                    {row.base}
                  </pre>
                </div>
                <div>
                  <div className="font-medium text-muted-foreground">
                    {t("editor.conflictCurrent")}
                  </div>
                  <pre className="mt-0.5 max-h-24 overflow-auto whitespace-pre-wrap break-words font-sans">
                    {row.current}
                  </pre>
                </div>
                <div>
                  <div className="font-medium text-primary">{t("editor.conflictIncoming")}</div>
                  <pre className="mt-0.5 max-h-24 overflow-auto whitespace-pre-wrap break-words font-sans">
                    {row.incoming}
                  </pre>
                </div>
              </div>
            ))}
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <Button type="button" size="xs" onClick={() => void handleConflictKeepMine()}>
              {t("editor.conflictKeepMine")}
            </Button>
            <Button
              type="button"
              size="xs"
              variant="outline"
              onClick={handleConflictUseLatest}
            >
              {t("editor.conflictKeepLatest")}
            </Button>
            <Button
              type="button"
              size="xs"
              variant="outline"
              onClick={() => void handleConflictSaveCopy()}
            >
              {t("editor.conflictSaveCopy")}
            </Button>
          </div>
        </section>
      )}

      {/* Draft name + Source text input */}
      <section className="space-y-3 rounded-xl border p-3.5">
        <SettingsField label={t("source.nameLabel")}>
          <Input
            value={state.name}
            onChange={(event) =>
              updateState((prev) => ({ ...prev, name: event.target.value }))
            }
            placeholder={t("source.namePlaceholder")}
          />
        </SettingsField>

        <div className="space-y-2.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <label
              htmlFor={sourceInputMode === "paste" ? "distill-source-textarea" : undefined}
              className="text-sm font-medium"
            >
              {t("source.textLabel")}
            </label>
            <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
              {sourceInputMode === "paste" && (
                <span>{t("common.chars", { count: state.sourceText.length })}</span>
              )}
              {savingDraft && (
                <span className="flex items-center gap-1">
                  <Loader2 className="size-3 motion-safe:animate-spin" />
                  <span>{t("source.savingDraft")}</span>
                </span>
              )}
              {!savingDraft && isDirty && hasSubstantiveInput && (
                <span>{t("editor.dirtyUnsaved")}</span>
              )}
            </div>
          </div>

          <DistillSegmented<"paste" | "book">
            value={sourceInputMode}
            onChange={handleSourceInputModeChange}
            options={[
              { value: "paste", label: t("book.modePaste") },
              { value: "book", label: t("book.modeBook") },
            ]}
          />

          {sourceInputMode === "book" ? (
            <BookSourceSection
              styleId={style?.id ?? null}
              controller={materialsCtrl}
              defaultModel={effectiveExtractionModel}
              batchOptions={batchOptions}
              onBatchOptionsChange={setBatchOptions}
              materialMode={materialMode}
              onMaterialModeChange={setMaterialMode}
              targetBlocks={effectiveTargetBlocks}
              legacyPasteText={
                adoptedLegacyPasteText === state.sourceText ? "" : state.sourceText
              }
              onAdoptLegacyPaste={handleAdoptLegacyPaste}
              onOpenAiSelection={() => void handleOpenAiSelectionNew()}
              fallbackModelName={
                effectiveModel
                  ? getModelDisplayName(effectiveModel.displayName, effectiveModel.modelId)
                  : null
              }
            />
          ) : (
            <>
              <Textarea
                id="distill-source-textarea"
                ref={textareaRef}
                rows={10}
                value={state.sourceText}
                onChange={handleSourceTextChange}
                onSelect={handleTextareaSelect}
                onKeyUp={handleTextareaSelect}
                onMouseUp={handleTextareaSelect}
                onFocus={handleTextareaSelect}
                onCompositionStart={() => {
                  isComposingRef.current = true;
                  composingStartRef.current = textareaRef.current?.selectionStart ?? 0;
                }}
                onCompositionEnd={() => {
                  isComposingRef.current = false;
                  composingStartRef.current = null;
                }}
                placeholder={t("source.textPlaceholder")}
                className="font-normal leading-relaxed"
              />

              {/* Reading scope: full text vs continuous UTF-16 excerpt selection */}
              <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="text-xs font-medium text-muted-foreground">
                    {t("source.scopeLabel")}
                  </span>
                  <DistillSegmented<DistillExtractScopeMode>
                    value={state.extractScopeMode}
                    onChange={handleScopeChange}
                    options={[
                      { value: "full", label: t("source.scopeFull") },
                      { value: "selection", label: t("source.scopeSelection") },
                    ]}
                  />
                </div>

                <div className="flex flex-wrap items-center gap-1.5">
                  {liveHighlight && (
                    <Button
                      type="button"
                      variant="secondary"
                      size="xs"
                      onClick={handleApplyHighlightSelection}
                    >
                      <Scissors className="size-3" />
                      <span>
                        {t("source.selectionUseCurrent")} (
                        {t("common.chars", { count: liveHighlight.end - liveHighlight.start })})
                      </span>
                    </Button>
                  )}
                  {state.selection && (
                    <Button
                      type="button"
                      variant="ghost"
                      size="xs"
                      onClick={handleClearSelection}
                    >
                      <X className="size-3" />
                      <span>{t("source.selectionClear")}</span>
                    </Button>
                  )}
                </div>
              </div>

              {state.extractScopeMode === "selection" && (
                <div className="space-y-1.5 rounded-lg border bg-muted/30 p-2.5 text-xs">
                  {state.selection && selectedTextSlice.length > 0 ? (
                    <>
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <span className="font-medium text-foreground">
                          {t("source.selectionRange", {
                            start: state.selection.startOffset + 1,
                            end: state.selection.endOffset,
                            count: state.selection.endOffset - state.selection.startOffset,
                          })}
                        </span>
                        <Button
                          type="button"
                          variant="ghost"
                          size="xs"
                          onClick={() => void handleCopyExcerpt()}
                        >
                          <Copy className="size-3" />
                          <span>{t("common.copy")}</span>
                        </Button>
                      </div>
                      <pre className="max-h-28 overflow-auto whitespace-pre-wrap break-words rounded border bg-background/70 p-2 font-sans text-xs leading-relaxed text-muted-foreground">
                        {selectedTextSlice}
                      </pre>
                    </>
                  ) : (
                    <div className="space-y-0.5 text-muted-foreground">
                      <p className="font-medium text-foreground">{t("source.selectionEmpty")}</p>
                      <p>{t("source.selectionHint")}</p>
                    </div>
                  )}
                </div>
              )}
            </>
          )}

          {saveError && (
            <div role="alert" className="flex flex-wrap items-center gap-2 text-xs text-destructive">
              <span>{saveError}</span>
              <Button
                type="button"
                variant="outline"
                size="xs"
                disabled={savingDraft}
                onClick={() => void persistDraftNow()}
              >
                <RefreshCw className="size-3" />
                <span>{t("editor.retrySave")}</span>
              </Button>
            </div>
          )}
        </div>
      </section>

      {/* Output scope (full vs partial blocks), template, and per-run extra instruction */}
      <section className="space-y-3.5 rounded-xl border p-3.5">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex flex-wrap items-center gap-2">
            <span className="text-sm font-medium">{t("source.extractModeLabel")}</span>
            <DistillSegmented<DistillExtractTargetMode>
              value={state.extractTargetMode}
              onChange={(extractTargetMode) =>
                updateState((prev) => ({ ...prev, extractTargetMode }), {
                  retryField: "targetBlocks",
                })
              }
              options={[
                { value: "full", label: t("source.extractFull") },
                { value: "partial", label: t("source.extractPartial") },
              ]}
            />
          </div>

          <Button type="button" variant="ghost" size="xs" onClick={onOpenSettings}>
            <Settings className="size-3.5" />
            <span>{t("source.templateManage")}</span>
          </Button>
        </div>

        {/* Template selector */}
        <SettingsField label={t("source.templateLabel")}>
          <Select value={selectedRawTemplate?.id ?? ""} onValueChange={handleTemplateChange}>
            <SelectTrigger className="w-full" aria-label={t("source.templateLabel")}>
              <SelectValue placeholder={t("template.brief")} />
            </SelectTrigger>
            <SelectContent>
              {templates.map((tpl) => (
                <SelectItem key={tpl.id} value={tpl.id}>
                  <span>{tpl.name}</span>
                  <span className="ml-1.5 text-xs text-muted-foreground">
                    ({tpl.builtIn ? t("template.builtinBadge") : t("template.customBadge")} ·{" "}
                    {tpl.tier === "professional" ? (isZh ? "专业版" : "Professional") : t(`template.${tpl.tier}`)})
                  </span>
                </SelectItem>
              ))}
            </SelectContent>
          </Select>
        </SettingsField>

        {requestEstimate !== null && (
          <div className="flex flex-wrap items-center gap-2 text-sm">
            {effectiveTargetBlocks.length > 1 && (
              <label className="flex items-center gap-1.5">
                <input type="checkbox" checked={consolidate} onChange={(event) => setConsolidate(event.target.checked)} />
                {isZh ? "统稿" : "Consolidate sections"}
              </label>
            )}
            <span className="text-xs text-muted-foreground">
              {isZh ? `预计 ${requestEstimate} 次请求，额外分批或合并观察会增加次数`
                : `About ${requestEstimate} requests. Extra splits or merges may add more.`}
            </span>
          </div>
        )}

        {/* Partial block picker (keyed strictly by immutable bound block.id) */}
        {state.extractTargetMode === "partial" && boundTemplate && (
          <div className="space-y-2 rounded-lg border bg-muted/20 p-2.5">
            <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
              <span className="font-medium">{t("source.selectBlocksLabel")}</span>
              <span className="text-muted-foreground">
                {t("multiselect.countBlocks", { count: effectiveSelectedBlockIds.length })}
              </span>
            </div>
            <div className="grid gap-1.5 sm:grid-cols-2">
              {boundTemplate.blocks.map((block) => {
                const checked = effectiveSelectedBlockIds.includes(block.id);
                const label = resolveBlockDisplayTitle(block, t);
                return (
                  <label
                    key={block.id}
                    className={cn(
                      "flex cursor-pointer items-center gap-2 rounded-md border px-2.5 py-1.5 text-sm transition-colors",
                      checked ? "border-primary/50 bg-primary/5" : "bg-background/60",
                      !block.enabled && "opacity-75",
                    )}
                  >
                    <Checkbox
                      checked={checked}
                      onCheckedChange={(value) =>
                        handleTogglePartialBlock(block.id, value === true)
                      }
                    />
                    <span className="min-w-0 flex-1 truncate">{label}</span>
                    {!block.enabled && (
                      <Badge variant="outline" className="text-[10px]">
                        {t("blocks.disabledBadge")}
                      </Badge>
                    )}
                  </label>
                );
              })}
            </div>
          </div>
        )}

        {/* Per-run extra instruction (no length limit, no prefix blacklist) + Save as template */}
        <div className="space-y-1.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <label htmlFor="distill-extra-instruction" className="text-sm font-medium">
              {t("source.extraLabel")}
            </label>
            {selectedRawTemplate && (
              <Button
                type="button"
                variant="outline"
                size="xs"
                onClick={() => setSaveTemplateOpen(true)}
              >
                <Sparkles className="size-3" />
                <span>{t("source.saveExtraAsTemplate")}</span>
              </Button>
            )}
          </div>
          <Textarea
            id="distill-extra-instruction"
            rows={2}
            value={state.supplementText}
            onChange={(event) =>
              updateState((prev) => ({ ...prev, supplementText: event.target.value }), {
                retryField: "supplement",
              })
            }
            placeholder={t("source.extraPlaceholder")}
          />
        </div>
      </section>

      {/* Model selection (temporary override for this style/run) + stream override */}
      <section className="space-y-3 rounded-xl border p-3.5">
        <ModelField
          label={t("source.modelLabel")}
          choice={{
            modelId: state.modelConfig?.modelId ?? null,
            cliEffort: state.modelConfig?.thinkingEffort ?? null,
          }}
          inherited={inheritedDefaultChoice}
          follow={t("source.modelFollowAssistant")}
          allow={(model) => !isSiwcModel(settings, model)}
          onChange={(choice) => {
            updateState(
              (prev) => ({
                ...prev,
                modelConfig: buildModelSelection(
                  settings,
                  choice,
                  prev.modelConfig?.streamOverride,
                ),
              }),
              { retryField: "model" },
            );
          }}
        />

        {effectiveIsCli && (
          <CliParameters
            choice={effectiveChoice}
            onChange={(choice) => {
              updateState(
                (prev) => ({
                  ...prev,
                  modelConfig: buildModelSelection(settings, choice, null),
                }),
                { retryField: "model" },
              );
            }}
          />
        )}

        {effectiveSupportsReasoning && !effectiveIsSiwc && !effectiveMissing && (
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <span className="font-medium text-muted-foreground">{t("source.effortLabel")}</span>
            <Select
              value={effectiveChoice.cliEffort ?? "__follow__"}
              onValueChange={(next) =>
                updateState(
                  (prev) => ({
                    ...prev,
                    modelConfig: buildModelSelection(
                      settings,
                      {
                        modelId: effectiveChoice.modelId,
                        cliEffort: next === "__follow__" ? null : next,
                      },
                      prev.modelConfig?.streamOverride,
                    ),
                  }),
                  { retryField: "model" },
                )
              }
            >
              <SelectTrigger className="h-8 w-40" size="sm" aria-label={t("source.effortLabel")}>
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value="__follow__">{t("source.streamFollowAssistant")}</SelectItem>
                {REASONING_LEVELS.map((level) => (
                  <SelectItem key={level} value={level}>
                    {level}
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
          </div>
        )}

        {/* Honest effective Provider / Model / Reasoning Effort readout */}
        {effectiveProvider && effectiveModel && !effectiveIsSiwc && !effectiveMissing && (
          <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground">
            <span>
              {t("source.providerLabel")}:{" "}
              <strong className="font-medium text-foreground">{effectiveProvider.name}</strong>
            </span>
            <span>
              {t("source.modelLabel")}:{" "}
              <strong className="font-medium text-foreground">
                {getModelDisplayName(effectiveModel.displayName, effectiveModel.modelId)}
              </strong>
            </span>
            {effectiveCliDetails.suffix ? (
              <span>
                {t("source.effortLabel")}:{" "}
                <strong className="font-medium text-foreground">
                  {effectiveCliDetails.suffix}
                </strong>
              </span>
            ) : effectiveSupportsReasoning && (
              <span>
                {t("source.effortLabel")}:{" "}
                <strong className="font-medium text-foreground">
                  {effectiveChoice.cliEffort || "auto"}
                </strong>
              </span>
            )}
          </div>
        )}

        {/* SIWC phone_chat_only in-place warning (never auto-switches or drops draft) */}
        {effectiveIsSiwc && (
          <div
            role="alert"
            className="flex items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
          >
            <AlertTriangle className="mt-0.5 size-4 shrink-0" />
            <div className="space-y-0.5">
              <p className="font-medium">{t("source.modelSiwcBlocked")}</p>
              <p>{t("source.modelSiwcHint")}</p>
            </div>
          </div>
        )}

        {/* Missing / disabled model warning (in-place switch) */}
        {effectiveMissing && (
          <p role="alert" className="text-xs text-destructive">
            {t("source.modelMissing")}
          </p>
        )}

        {/* No usable model available: offer manual writing and providers link */}
        {!hasAnyModel && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-muted/40 px-3 py-2 text-xs text-muted-foreground">
            <span>{t("source.modelUnavailable")}</span>
            <div className="flex items-center gap-2">
              <Button type="button" variant="outline" size="xs" onClick={onOpenStyleTab}>
                <FilePenLine className="size-3" />
                <span>{t("source.switchToManual")}</span>
              </Button>
              <Button asChild variant="ghost" size="xs">
                <Link to="/settings/providers">{t("nav.settings")}</Link>
              </Button>
            </div>
          </div>
        )}

        {/* Temporary stream override (API / custom gateways follow assistant streamOutput by default) */}
        {!effectiveIsCli && (
          <div className="flex flex-wrap items-center justify-between gap-2 border-t pt-2.5">
            <div className="space-y-0.5">
              <span className="text-xs font-medium">{t("source.streamLabel")}</span>
              {streamSegValue === "follow" && (
                <p className="text-[11px] text-muted-foreground">
                  {t("source.streamFollowAssistant")} · {assistantDefaultStreamLabel}
                </p>
              )}
            </div>
            <DistillSegmented<"follow" | "on" | "off">
              value={streamSegValue}
              onChange={(next) => {
                const nextStream = next === "on" ? true : next === "off" ? false : null;
                updateState(
                  (prev) => ({
                    ...prev,
                    modelConfig: buildModelSelection(
                      settings,
                      {
                        modelId: prev.modelConfig?.modelId ?? null,
                        cliEffort: prev.modelConfig?.thinkingEffort ?? null,
                      },
                      nextStream,
                    ),
                  }),
                  { retryField: "stream" },
                );
              }}
              options={[
                { value: "follow", label: t("source.streamFollowAssistant") },
                { value: "on", label: t("source.streamOn") },
                { value: "off", label: t("source.streamOff") },
              ]}
            />
          </div>
        )}
      </section>

      {/* Dual preview: "发给提炼模型" / "交给写作助手" */}
      <DistillDualPreviewPanel
        styleId={style?.id ?? null}
        sourceText={state.sourceText}
        sourceTitle={state.name.trim() || null}
        selection={state.extractScopeMode === "selection" ? state.selection : null}
        extractScopeMode={state.extractScopeMode}
        extractTargetMode={state.extractTargetMode}
        selectedBlockIds={
          state.extractTargetMode === "partial" ? effectiveSelectedBlockIds : null
        }
        template={boundTemplate}
        outputFormatOverride={state.outputFormat ?? boundTemplate?.outputFormat ?? null}
        supplementText={state.supplementText}
        styleBlocks={style?.blocks ?? null}
        activeMaterial={activeMaterial}
        activeMaterials={activeMaterials}
        materialMode={effectiveMultiMode}
        targetBlockIds={effectiveTargetBlockIds}
      />

      {/* Inline save-extra-as-template bar (zero centered modal) */}
      {saveTemplateOpen && (
        <form
          onSubmit={(event) => {
            event.preventDefault();
            if (savingTemplateCopy) return;
            setSavingTemplateCopy(true);
            void Promise.resolve(
              handleSaveExtraAsTemplate(
                saveTemplateName ||
                  (selectedRawTemplate
                    ? t("template.duplicateName", { name: selectedRawTemplate.name })
                    : ""),
              ),
            ).finally(() => setSavingTemplateCopy(false));
          }}
          className="flex flex-wrap items-center gap-2 rounded-lg border border-primary/35 bg-primary/5 p-3"
        >
          <span className="text-xs font-semibold text-foreground">
            {t("source.saveExtraAsTemplate")}
          </span>
          <Input
            value={saveTemplateName}
            disabled={savingTemplateCopy}
            onChange={(event) => setSaveTemplateName(event.target.value)}
            placeholder={
              selectedRawTemplate
                ? t("template.duplicateName", { name: selectedRawTemplate.name })
                : t("common.unnamed")
            }
            className="h-9 min-w-[180px] flex-1 bg-background text-sm"
            autoFocus
          />
          <Button
            type="button"
            variant="outline"
            size="sm"
            className={TOUCH_BTN_CLASS}
            disabled={savingTemplateCopy}
            onClick={() => setSaveTemplateOpen(false)}
          >
            {t("common.cancel")}
          </Button>
          <Button
            type="submit"
            size="sm"
            className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
            disabled={savingTemplateCopy}
          >
            {savingTemplateCopy && <Loader2 className="size-4 motion-safe:animate-spin" />}
            <span>{t("common.save")}</span>
          </Button>
        </form>
      )}

      {/* Primary actions sticky footer */}
      <div className="sticky bottom-0 z-10 space-y-1.5 border-t bg-background/95 py-2.5 backdrop-blur">
        <div className="flex flex-wrap items-center gap-2">
          <BlockedActionButton
            type="button"
            busy={submittingJob}
            blockedReason={startDisabledReason}
            onClick={() => void handleStartJob()}
          >
            {submittingJob ? (
              <Loader2 className="size-4 motion-safe:animate-spin" />
            ) : (
              <Play className="size-4" />
            )}
            <span>
              {submittingJob
                ? t("source.starting")
                : activeMaterials.length >= 2 && materialMode === "separate"
                  ? t("book.startSeparateAction", { count: activeMaterials.length })
                  : hasExistingStyleContent
                    ? t("source.restart")
                    : t("source.start")}
            </span>
          </BlockedActionButton>

          <BlockedActionButton
            type="button"
            variant="outline"
            busy={savingDraft}
            blockedReason={!hasSubstantiveInput ? t("source.emptyInputHint") : null}
            onClick={() => void persistDraftNow()}
          >
            {savingDraft ? (
              <Loader2 className="size-4 motion-safe:animate-spin" />
            ) : (
              <Save className="size-4" />
            )}
            <span>{savingDraft ? t("source.savingDraft") : t("source.saveDraft")}</span>
          </BlockedActionButton>

          <Button
            type="button"
            variant="outline"
            className={TOUCH_BTN_CLASS}
            onClick={onOpenStyleTab}
          >
            <FilePenLine className="size-4" />
            <span>{t("source.goToStyle")}</span>
          </Button>
        </div>

        {startDisabledReason && !jobIsActive && (
          <p className="text-xs text-muted-foreground">{startDisabledReason}</p>
        )}
      </div>

      {/* Independent Component 3 (Dialog): AI Selection & Autonomous Reading */}
      <DistillAiSelectionDialog
        open={aiSelectionDialog.open}
        styleId={style?.id ?? null}
        materials={activeMaterials}
        materialMode={effectiveMultiMode}
        targetBlocks={effectiveTargetBlocks}
        extractionModel={effectiveExtractionModel}
        initialWorkId={aiSelectionDialog.workId}
        onOpenChange={(nextOpen: boolean) => {
          if (!nextOpen) {
            setAiSelectionDialog({ open: false, workId: null });
          }
        }}
        onFlushBeforeStart={handleFlushBeforeAiSelection}
        onStartExtractionWithWork={handleStartExtractionWithWork}
        onDownstreamJobStarted={handleDownstreamJobStarted}
      />
    </div>
  );
}

export default DistillSourcePanel;
