import type { Options } from "ky";
import i18n from "~/i18n";
import api, { ApiError } from "~/services/api";
import { triggerBlobDownload } from "@overlay/lib/distill";
import type {
  FurnaceItemKind,
  FurnaceMethod,
  FurnaceNotice,
  FurnaceWeightMode,
  RecipeDetail,
} from "@overlay/lib/distill-furnace";
import type {
  DistillBlockFormatOverride,
  DistillJobUsage,
  DistillModelSelection,
  DistillOutputFormat,
  DistillTemplate,
  DistillTextRange,
} from "@overlay/lib/distill-types";
import zhCN from "@overlay/locales/zh-CN/distill-split.json";
import enUS from "@overlay/locales/en-US/distill-split.json";

export const DISTILL_SPLIT_NS = "distillSplit";

if (!i18n.hasResourceBundle("zh-CN", DISTILL_SPLIT_NS)) {
  i18n.addResourceBundle("zh-CN", DISTILL_SPLIT_NS, zhCN, true, true);
}
if (!i18n.hasResourceBundle("en-US", DISTILL_SPLIT_NS)) {
  i18n.addResourceBundle("en-US", DISTILL_SPLIT_NS, enUS, true, true);
}

export const MAX_RECIPE_FILE_BYTES = 20 * 1024 * 1024;
export const RECIPE_FILE_FORMAT = "rikkihub.recipe";
export const RECIPE_FILE_VERSION = 1;

// ---- AI Text Split types (aligned verbatim with D/DistillTextSplit.kt) ----

export type SplitMode = "classify" | "rewrite";
export type SplitStatus = "running" | "completed" | "failed" | "stopped" | "unconfirmed";

export interface SplitTarget {
  key: string | null;
  title: string;
}

export interface SplitRequest {
  operationId: string;
  mode: SplitMode;
  text: string;
  targets: SplitTarget[];
  model: DistillModelSelection | null;
}

export interface SplitSegment {
  start: number;
  end: number;
  target: number | null;
  conflicted: boolean;
}

export interface SplitBlock {
  target: number | null;
  text: string;
}

export interface SplitState {
  operationId: string;
  mode: SplitMode;
  status: SplitStatus;
  segments: SplitSegment[];
  blocks: SplitBlock[];
  rawText: string;
  usage: DistillJobUsage;
  errorCode: string | null;
}

// ---- Recipe File types (aligned verbatim with D/DistillRecipeFiles.kt) ----

export interface RecipeFileTarget {
  id: string;
  title: string;
  key: string | null;
  enabled: boolean | null;
  formatOverride: DistillBlockFormatOverride | null;
}

export interface RecipeFilePart {
  text: string;
  title: string;
  key: string | null;
  target: string | null;
  lockWhole: boolean;
  locks: DistillTextRange[];
}

export interface RecipeFileItem {
  kind: FurnaceItemKind;
  title: string;
  parts: RecipeFilePart[];
  requirement: string;
  overallWeight: number;
  blockWeights: Record<string, number>;
}

export interface RecipeFileOutputLock {
  target: string;
  text: string;
}

export interface RecipeFileDocument {
  format: string;
  version: number;
  name: string;
  items: RecipeFileItem[];
  targets: RecipeFileTarget[];
  weightMode: FurnaceWeightMode;
  method: FurnaceMethod;
  requirement: string;
  outputFormat: DistillOutputFormat;
  outputLocks: RecipeFileOutputLock[];
}

export interface RecipeFileExport {
  fileName: string;
  document: RecipeFileDocument;
  notices: FurnaceNotice[];
}

// ---- Pure lossless segmentation & assembly (bit-for-bit aligned with D/DistillTextSplit.kt) ----

interface SplitLine {
  start: number;
  contentEnd: number;
  end: number;
}

interface SplitFence {
  char: string;
  length: number;
}

function splitLinesWithSpans(text: string): SplitLine[] {
  if (text.length === 0) return [];
  const lines: SplitLine[] = [];
  let i = 0;
  const len = text.length;
  while (i < len) {
    const start = i;
    while (i < len && text.charCodeAt(i) !== 10 && text.charCodeAt(i) !== 13) {
      i++;
    }
    const contentEnd = i;
    if (i < len) {
      if (text.charCodeAt(i) === 13) {
        i++;
        if (i < len && text.charCodeAt(i) === 10) i++;
      } else {
        i++;
      }
    }
    lines.push({ start, contentEnd, end: i });
  }
  return lines;
}

function isSplitBlankCharCode(code: number): boolean {
  return (
    code === 0x20 ||
    code === 0x09 ||
    code === 0x0b ||
    code === 0x0c ||
    code === 0x3000
  );
}

function isBlankLineRange(text: string, start: number, end: number): boolean {
  for (let i = start; i < end; i++) {
    if (!isSplitBlankCharCode(text.charCodeAt(i))) return false;
  }
  return true;
}

function parseOpeningFence(text: string, start: number, end: number): SplitFence | null {
  let i = start;
  while (i < end && (text.charCodeAt(i) === 0x20 || text.charCodeAt(i) === 0x09)) i++;
  if (i >= end) return null;
  const ch = text[i];
  if (ch !== "`" && ch !== "~") return null;
  let count = 0;
  while (i + count < end && text[i + count] === ch) count++;
  if (count < 3) return null;
  if (ch === "`") {
    for (let j = i + count; j < end; j++) {
      if (text[j] === "`") return null;
    }
  }
  return { char: ch, length: count };
}

function isClosingFence(text: string, start: number, end: number, fence: SplitFence): boolean {
  let i = start;
  while (i < end && (text.charCodeAt(i) === 0x20 || text.charCodeAt(i) === 0x09)) i++;
  let count = 0;
  while (i + count < end && text[i + count] === fence.char) count++;
  if (count < fence.length) return false;
  for (let j = i + count; j < end; j++) {
    const code = text.charCodeAt(j);
    if (code !== 0x20 && code !== 0x09) return false;
  }
  return true;
}

/**
 * Pure lossless segmentation matching Kotlin `segments(text)` in `D/DistillTextSplit.kt`.
 * Concatenating `text.slice(r.start, r.end)` over the result always equals `text` verbatim.
 */
export function segments(text: string): DistillTextRange[] {
  if (text.length === 0) return [];
  const lines = splitLinesWithSpans(text);
  const ranges: DistillTextRange[] = [];
  let i = 0;
  const count = lines.length;
  while (i < count) {
    const line = lines[i];
    if (isBlankLineRange(text, line.start, line.contentEnd)) {
      i++;
      continue;
    }
    const unitStart = ranges.length === 0 ? 0 : line.start;
    const fence = parseOpeningFence(text, line.start, line.contentEnd);
    let lastContentIndex: number;
    if (fence !== null) {
      let j = i + 1;
      while (j < count && !isClosingFence(text, lines[j].start, lines[j].contentEnd, fence)) {
        j++;
      }
      lastContentIndex = j < count ? j : count - 1;
    } else {
      lastContentIndex = i;
    }
    let nextIndex = lastContentIndex + 1;
    while (nextIndex < count && isBlankLineRange(text, lines[nextIndex].start, lines[nextIndex].contentEnd)) {
      nextIndex++;
    }
    ranges.push({ start: unitStart, end: lines[nextIndex - 1].end });
    i = nextIndex;
  }
  if (ranges.length === 0) {
    return [{ start: 0, end: text.length }];
  }
  return ranges;
}

function trimTrailingBlankLines(value: string): string {
  if (value.length === 0) return value;
  const lines = splitLinesWithSpans(value);
  let lastNonBlank = lines.length - 1;
  while (lastNonBlank >= 0 && isBlankLineRange(value, lines[lastNonBlank].start, lines[lastNonBlank].contentEnd)) {
    lastNonBlank--;
  }
  if (lastNonBlank < 0) return value;
  return value.slice(0, lines[lastNonBlank].contentEnd);
}

/**
 * Pure lossless block assembly matching Kotlin `assemble(text, segments)` in `D/DistillTextSplit.kt`.
 */
export function assemble(text: string, segs: readonly SplitSegment[]): SplitBlock[] {
  if (segs.length === 0) return [];
  const ordered = segs
    .map((value, index) => ({ value, index }))
    .sort((a, b) => {
      if (a.value.start !== b.value.start) return a.value.start - b.value.start;
      if (a.value.end !== b.value.end) return a.value.end - b.value.end;
      return a.index - b.index;
    })
    .map((entry) => entry.value);

  const grouped = new Map<number | null, SplitSegment[]>();
  for (const seg of ordered) {
    const key = seg.target ?? null;
    const list = grouped.get(key);
    if (list) list.push(seg);
    else grouped.set(key, [seg]);
  }

  const targetKeys = Array.from(grouped.keys())
    .filter((k): k is number => k !== null)
    .sort((a, b) => a - b);
  const keysInOrder: (number | null)[] = [...targetKeys];
  if (grouped.has(null)) keysInOrder.push(null);

  const result: SplitBlock[] = [];
  for (const target of keysInOrder) {
    const group = grouped.get(target) ?? [];
    let acc = "";
    let prevEnd = -1;
    for (const seg of group) {
      const s = Math.max(0, Math.min(text.length, seg.start));
      const e = Math.max(s, Math.min(text.length, seg.end));
      if (e <= s) continue;
      const piece = text.slice(s, e);
      if (acc.length > 0 && prevEnd !== s) {
        const lastCode = acc.charCodeAt(acc.length - 1);
        const firstCode = piece.charCodeAt(0);
        if (lastCode !== 10 && lastCode !== 13 && firstCode !== 10 && firstCode !== 13) {
          acc += "\n";
        }
      }
      acc += piece;
      prevEnd = e;
    }
    if (acc.length === 0) continue;
    result.push({ target, text: trimTrailingBlankLines(acc) });
  }
  return result;
}

const COMBINING_MARK_RE = /^\p{M}/u;

function isCombiningOrExtendCodePoint(cp: number): boolean {
  if (cp === 0x200d) return true;
  if ((cp >= 0xfe00 && cp <= 0xfe0f) || (cp >= 0xe0100 && cp <= 0xe01ef)) return true;
  if (cp >= 0x1f3fb && cp <= 0x1f3ff) return true;
  return COMBINING_MARK_RE.test(String.fromCodePoint(cp));
}

function isHighSurrogateCode(code: number): boolean {
  return code >= 0xd800 && code <= 0xdbff;
}

function isLowSurrogateCode(code: number): boolean {
  return code >= 0xdc00 && code <= 0xdfff;
}

function isSafeSplitBoundary(text: string, pos: number, start: number, end: number): boolean {
  if (pos <= start || pos >= end) return false;
  const prev = text.charCodeAt(pos - 1);
  const next = text.charCodeAt(pos);
  if (prev === 13 && next === 10) return false;
  if (isHighSurrogateCode(prev) && isLowSurrogateCode(next)) return false;
  if (prev === 0x200d) return false;
  const nextCp = text.codePointAt(pos);
  if (nextCp !== undefined && isCombiningOrExtendCodePoint(nextCp)) return false;
  return true;
}

export function snapSplitOffset(
  text: string,
  start: number,
  end: number,
  rawOffset: number,
): number {
  const clampedStart = Math.max(0, Math.min(text.length, start));
  const clampedEnd = Math.max(clampedStart, Math.min(text.length, end));
  if (clampedEnd - clampedStart < 2) return -1;
  const candidate = Math.max(clampedStart + 1, Math.min(clampedEnd - 1, Math.trunc(rawOffset)));
  if (isSafeSplitBoundary(text, candidate, clampedStart, clampedEnd)) return candidate;
  for (let forward = candidate + 1; forward < clampedEnd; forward++) {
    if (isSafeSplitBoundary(text, forward, clampedStart, clampedEnd)) return forward;
  }
  for (let backward = candidate - 1; backward > clampedStart; backward--) {
    if (isSafeSplitBoundary(text, backward, clampedStart, clampedEnd)) return backward;
  }
  return -1;
}

export function splitSegmentAt(
  text: string,
  segs: readonly SplitSegment[],
  index: number,
  rawOffset: number,
): SplitSegment[] {
  if (index < 0 || index >= segs.length) return segs.slice();
  const seg = segs[index];
  const splitPos = snapSplitOffset(text, seg.start, seg.end, rawOffset);
  if (splitPos < 0) return segs.slice();
  const next: SplitSegment[] = [];
  for (let i = 0; i < segs.length; i++) {
    if (i === index) {
      next.push({ start: seg.start, end: splitPos, target: seg.target, conflicted: false });
      next.push({ start: splitPos, end: seg.end, target: seg.target, conflicted: false });
    } else {
      next.push(segs[i]);
    }
  }
  return next;
}

export function mergeAdjacentSegments(
  segs: readonly SplitSegment[],
  firstIndex: number,
): SplitSegment[] {
  if (firstIndex < 0 || firstIndex + 1 >= segs.length) return segs.slice();
  const a = segs[firstIndex];
  const b = segs[firstIndex + 1];
  if (a.end !== b.start) return segs.slice();
  const next: SplitSegment[] = [];
  for (let i = 0; i < segs.length; i++) {
    if (i === firstIndex) {
      next.push({ start: a.start, end: b.end, target: a.target, conflicted: false });
    } else if (i !== firstIndex + 1) {
      next.push(segs[i]);
    }
  }
  return next;
}

export const BUILTIN_SPLIT_TARGETS: readonly SplitTarget[] = [
  { key: "positioning", title: "定位" },
  { key: "examples", title: "范例" },
  { key: "narration", title: "叙述" },
  { key: "prose", title: "行文" },
  { key: "description", title: "描写" },
  { key: "dialogue", title: "对白" },
  { key: "format", title: "格式" },
];

export function buildDefaultSplitTargets(
  templates?: readonly DistillTemplate[],
  defaultTemplateId?: string | null,
): SplitTarget[] {
  if (templates && templates.length > 0) {
    const chosen =
      (defaultTemplateId ? templates.find((item) => item.id === defaultTemplateId) : undefined) ??
      templates[0];
    const enabled = chosen.blocks
      .filter((block) => block.enabled && block.title.trim().length > 0)
      .map((block) => ({ key: block.key ?? null, title: block.title.trim() }));
    if (enabled.length > 0) return enabled;
  }
  return BUILTIN_SPLIT_TARGETS.map((item) => ({ ...item }));
}

export function sanitizeRecipeDocumentForExport(document: RecipeFileDocument): RecipeFileDocument {
  return {
    ...document,
    format: RECIPE_FILE_FORMAT,
    version: RECIPE_FILE_VERSION,
    items: document.items.map((item) => ({
      ...item,
      overallWeight: Math.max(1, Math.min(100, Math.round(item.overallWeight || 1))),
      parts: item.parts.map((part) => {
        const validLocks = part.locks.filter(
          (lock) =>
            Number.isInteger(lock.start) &&
            Number.isInteger(lock.end) &&
            lock.start >= 0 &&
            lock.end > lock.start &&
            lock.end <= part.text.length,
        );
        return { ...part, locks: validLocks };
      }),
    })),
  };
}

export class RecipeFileReadInvalidError extends Error {
  constructor(message = "Invalid recipe file") {
    super(message);
    this.name = "RecipeFileReadInvalidError";
  }
}

export async function readUtf8RecipeFile(file: File): Promise<string> {
  if (file.size > MAX_RECIPE_FILE_BYTES) {
    throw new RecipeFileReadInvalidError("File exceeds 20 MB limit");
  }
  const bytes = await file.arrayBuffer();
  try {
    return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  } catch {
    throw new RecipeFileReadInvalidError("File is not valid UTF-8");
  }
}

interface SaveFilePickerHandle {
  createWritable: () => Promise<{
    write: (data: Blob | string) => Promise<void>;
    close: () => Promise<void>;
  }>;
}

type WindowWithSavePicker = Window & {
  showSaveFilePicker?: (options?: {
    suggestedName?: string;
    types?: Array<{ description?: string; accept: Record<string, string[]> }>;
  }) => Promise<SaveFilePickerHandle>;
};

export type SaveRecipeFileOutcome = "saved" | "cancelled";

/**
 * Writes the exact previewed JSON document. Uses File System Access API when supported so
 * cancellation never reports failure and success is only reported after the file is closed;
 * falls back to browser download otherwise.
 */
export async function saveRecipeDocumentFile(
  fileName: string,
  document: RecipeFileDocument,
): Promise<SaveRecipeFileOutcome> {
  const sanitized = sanitizeRecipeDocumentForExport(document);
  const payload = JSON.stringify(sanitized);
  const win = typeof window !== "undefined" ? (window as WindowWithSavePicker) : null;
  if (win?.showSaveFilePicker) {
    let handle: SaveFilePickerHandle;
    try {
      handle = await win.showSaveFilePicker({
        suggestedName: fileName,
        types: [
          {
            description: "RikkiHub Recipe",
            accept: { "application/json": [".rikkirecipe.json", ".json"] },
          },
        ],
      });
    } catch (error) {
      if (error instanceof DOMException && error.name === "AbortError") {
        return "cancelled";
      }
      throw error;
    }
    const writable = await handle.createWritable();
    await writable.write(new Blob([payload], { type: "application/json;charset=utf-8" }));
    await writable.close();
    return "saved";
  }

  const blob = new Blob([payload], { type: "application/json;charset=utf-8" });
  triggerBlobDownload(blob, fileName);
  return "saved";
}

export function splitErrorMessageKey(errorCode: string | null | undefined): string {
  switch ((errorCode ?? "").trim().toLowerCase()) {
    case "no_model":
      return "distill_split_err_no_model";
    case "model_unavailable":
      return "distill_split_err_model_unavailable";
    case "provider_unavailable":
      return "distill_split_err_provider_unavailable";
    case "siwc_phone_chat_only":
      return "distill_split_err_siwc";
    case "cli_env_unbound":
      return "distill_split_err_cli_env_unbound";
    case "output_incomplete":
      return "distill_split_err_output_incomplete";
    case "empty_output":
      return "distill_split_err_empty_output";
    case "network_error":
    case "timeout":
      return "distill_split_err_network";
    case "auth_error":
      return "distill_split_err_auth";
    case "rate_limited":
      return "distill_split_err_rate_limited";
    case "context_budget_exceeded":
    case "input_too_large":
      return "distill_split_err_context_budget";
    default:
      return "distill_split_err_generic";
  }
}

export function extractApiErrorCode(error: unknown): string | null {
  if (error instanceof ApiError && error.errorCode?.trim()) {
    return error.errorCode.trim().toLowerCase();
  }
  return null;
}

const NO_RETRY_FILE: Options = { retry: 0, timeout: false };

export const distillSplitApi = {
  start(request: SplitRequest, options?: Options): Promise<SplitState> {
    return api.post<SplitState>("distill/splits", request, { ...NO_RETRY_FILE, ...options });
  },

  get(operationId: string, options?: Options): Promise<SplitState> {
    return api.get<SplitState>(`distill/splits/${encodeURIComponent(operationId)}`, {
      cache: "no-store",
      ...options,
    });
  },

  stop(operationId: string, options?: Options): Promise<SplitState> {
    return api.post<SplitState>(
      `distill/splits/${encodeURIComponent(operationId)}/stop`,
      {},
      { ...NO_RETRY_FILE, ...options },
    );
  },
};

export const distillRecipeFileApi = {
  exportRecipe(recipeId: string, options?: Options): Promise<RecipeFileExport> {
    return api.get<RecipeFileExport>(
      `distill/recipes/${encodeURIComponent(recipeId)}/file`,
      { ...NO_RETRY_FILE, cache: "no-store", ...options },
    );
  },

  preview(text: string, options?: Options): Promise<RecipeFileDocument> {
    return api.post<RecipeFileDocument>(
      "distill/recipe-files/preview",
      { text },
      { ...NO_RETRY_FILE, ...options },
    );
  },

  importFile(
    operationId: string,
    document: RecipeFileDocument,
    options?: Options,
  ): Promise<RecipeDetail> {
    return api.post<RecipeDetail>(
      "distill/recipe-files/import",
      { operationId, document },
      { ...NO_RETRY_FILE, ...options },
    );
  },
};
