import * as React from "react";
import { useQueryClient } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import type { Options } from "ky";
import i18n from "~/i18n";
import { extractErrorMessage } from "~/lib/error";
import api, { ApiError, WEB_SESSION_CHANGED_EVENT } from "~/services/api";
import { useSettingsStore } from "~/stores";
import { createDistillOperationId } from "@overlay/lib/distill";
import { DEFAULT_OUTPUT_FORMAT } from "@overlay/components/distill/template-format";
import {
  clearDistillLocalDraft,
  readDistillLocalDraft,
  useBeforeUnloadGuard,
  writeDistillLocalDraft,
} from "./distill-state";
import type {
  DistillBlockFormatOverride,
  DistillJobUsage,
  DistillModelSelection,
  DistillOutputFormat,
  DistillReceiptStatus,
  DistillSelectionItem,
  DistillStyleDetail,
  DistillStyleSummary,
} from "@overlay/lib/distill-types";
import zhCN from "@overlay/locales/zh-CN/distill-furnace.json";
import enUS from "@overlay/locales/en-US/distill-furnace.json";

if (!i18n.hasResourceBundle("zh-CN", "distillFurnace")) {
  i18n.addResourceBundle("zh-CN", "distillFurnace", zhCN, true, true);
}
if (!i18n.hasResourceBundle("en-US", "distillFurnace")) {
  i18n.addResourceBundle("en-US", "distillFurnace", enUS, true, true);
}

const NO_RETRY: Options = { retry: 0 };
const NO_RETRY_NO_TIMEOUT: Options = { retry: 0, timeout: false };

// ---- Types aligned verbatim with D/DistillFurnaceModels.kt ----

export type FurnaceItemKind = "style" | "block" | "excerpt" | "text";
export type FurnaceWeightMode = "per_block" | "overall";
export type FurnaceMethod = "together" | "separate";
export type FurnaceNoticeKind =
  | "updated"
  | "source_deleted"
  | "not_finalized"
  | "block_missing"
  | "lock_lost"
  | "locks_inactive";
export type FurnaceAction = "generate" | "locked" | "reuse" | "conflict" | "empty";
export type FurnaceRole = "active" | "reference" | "unused";
export type FurnaceGroupStatus =
  | "queued"
  | "running"
  | "done"
  | "partial"
  | "failed"
  | "stopped"
  | "unconfirmed"
  | "conflict";
export type FurnaceRunStatus =
  | "queued"
  | "running"
  | "stopping"
  | "completed"
  | "partial"
  | "failed"
  | "stopped"
  | "needs_verification";
export type FurnaceLockProblem = "missing" | "repeated" | "unknown" | "moved";

export interface FurnaceLock {
  id: string;
  start: number;
  end: number;
  text: string;
}

export interface FurnacePart {
  id: string;
  sourceBlockId: string | null;
  key: string | null;
  title: string;
  text: string;
  targetId: string | null;
  lockWhole: boolean;
  locks: FurnaceLock[];
}

export interface FurnaceOrigin {
  styleId: string;
  styleName: string;
  blockId: string | null;
  versionId: string | null;
  start: number | null;
  end: number | null;
}

export interface FurnaceItem {
  id: string;
  kind: FurnaceItemKind;
  title: string;
  parts: FurnacePart[];
  origin: FurnaceOrigin | null;
  follow: boolean;
  requirement: string;
  overallWeight: number;
  blockWeights: Record<string, number>;
}

export interface FurnaceTarget {
  id: string;
  key: string | null;
  title: string;
  enabled: boolean | null;
  formatOverride: DistillBlockFormatOverride | null;
  keepLockId: string | null;
  keepAllLocks: boolean;
}

export interface FurnaceOutputLock {
  id: string;
  targetId: string;
  runId: string | null;
  text: string;
}

export interface FurnaceRecipe {
  items: FurnaceItem[];
  targets: FurnaceTarget[];
  weightMode: FurnaceWeightMode;
  method: FurnaceMethod;
  requirement: string;
  templateId: string | null;
  outputFormat: DistillOutputFormat;
  model: DistillModelSelection | null;
  outputLocks: FurnaceOutputLock[];
}

export interface FurnaceShare {
  itemId: string;
  percent: number | null;
  role: FurnaceRole;
}

export interface FurnaceTargetPreview {
  targetId: string;
  title: string;
  action: FurnaceAction;
  shares: FurnaceShare[];
  conflictLockIds: string[];
}

export interface FurnaceNotice {
  itemId: string;
  kind: FurnaceNoticeKind;
  lockId: string | null;
}

export interface FurnacePreview {
  furnaceId: string;
  revision: number;
  requestCount: number;
  targets: FurnaceTargetPreview[];
  unassigned: FurnaceShare[];
  notices: FurnaceNotice[];
  model: DistillModelSelection | null;
  modelErrorCode: string | null;
  blockingCode: string | null;
}

export interface FurnaceLockIssue {
  marker: string;
  problem: FurnaceLockProblem;
  text: string;
}

export interface FurnaceOutput {
  targetId: string;
  blockId: string;
  title: string;
  text: string;
  source: FurnaceAction;
  applied: boolean;
  issues: FurnaceLockIssue[];
}

export interface FurnaceGroup {
  id: string;
  targetIds: string[];
  status: FurnaceGroupStatus;
  attempt: number;
  outputs: FurnaceOutput[];
  unassignedText: string;
  usage: DistillJobUsage;
  receipt: DistillReceiptStatus;
  errorCode: string | null;
  errorHttpStatus: number | null;
  canRetryNonStream: boolean;
}

export interface FurnaceRunSummary {
  runId: string;
  furnaceId: string;
  styleId: string;
  ordinal: number;
  status: FurnaceRunStatus;
  seq: number;
  filed: boolean;
  styleDeleted: boolean;
  name: string;
  groupsDone: number;
  groupsTotal: number;
  errorCode: string | null;
  createdAt: number;
  updatedAt: number;
}

export interface FurnaceRun {
  summary: FurnaceRunSummary;
  recipe: FurnaceRecipe;
  preview: FurnaceTargetPreview[];
  groups: FurnaceGroup[];
  streaming: Record<string, string>;
}

export interface Furnace {
  id: string;
  revision: number;
  recipeId: string | null;
  name: string;
  recipe: FurnaceRecipe;
  runs: FurnaceRunSummary[];
  updatedAt: number;
}

export interface RecipeSummary {
  id: string;
  revision: number;
  name: string;
  itemTitles: string[];
  followCount: number;
  updatedAt: number;
}

export interface RecipeDetail {
  id: string;
  revision: number;
  name: string;
  recipe: FurnaceRecipe;
  updatedAt: number;
}

export interface FurnaceInputPart {
  title: string;
  key: string | null;
  text: string;
}

export type DistillFurnaceInputPart = FurnaceInputPart;

export interface FurnaceInput {
  kind: FurnaceItemKind;
  styleId?: string | null;
  blockId?: string | null;
  start?: number | null;
  end?: number | null;
  quote?: string | null;
  title?: string;
  parts?: FurnaceInputPart[];
}

export interface FurnaceAdd {
  operationId: string;
  furnaceId: string | null;
  inputs: FurnaceInput[];
  /** Start a separate furnace instead of adding to the current one. */
  newFurnace?: boolean;
}

export interface FurnaceAdded {
  furnace: Furnace;
  itemIds: string[];
}

export interface FurnaceStart {
  operationId: string;
  furnaceId: string;
  baseRevision: number;
  fromRunId?: string | null;
  outputLocks?: FurnaceOutputLock[];
}

export interface FurnaceRetry {
  groupIds?: string[] | null;
  confirmResend?: boolean;
  streamOverride?: boolean | null;
}

export interface RecipeSave {
  operationId: string;
  furnaceId: string;
  name: string;
  recipeId?: string | null;
  baseRevision?: number | null;
}

export interface FurnaceLoaded {
  furnace: Furnace;
  notices: FurnaceNotice[];
}

export interface CurrentFurnaceResponse {
  furnace: Furnace | null;
}

export interface ChangedResponse {
  changed: boolean;
}

export const EMPTY_FURNACE_RECIPE: FurnaceRecipe = {
  items: [],
  targets: [],
  weightMode: "per_block",
  method: "together",
  requirement: "",
  templateId: null,
  outputFormat: DEFAULT_OUTPUT_FORMAT,
  model: null,
  outputLocks: [],
};

// ---- Query keys ----

export const DISTILL_FURNACE_QUERY_KEYS = {
  all: ["distill", "furnace"] as const,
  list: () => ["distill", "furnace", "list"] as const,
  current: () => ["distill", "furnace", "current"] as const,
  detail: (id: string) => ["distill", "furnace", "detail", id] as const,
  preview: (id: string) => ["distill", "furnace", "preview", id] as const,
  run: (runId: string) => ["distill", "furnace", "run", runId] as const,
  recipes: () => ["distill", "recipes", "list"] as const,
  recipe: (id: string) => ["distill", "recipes", "detail", id] as const,
};

// ---- Error codes & formatting ----

const KNOWN_FURNACE_ERROR_CODES = new Set([
  "furnace_not_found",
  "run_not_found",
  "recipe_not_found",
  "split_not_found",
  "style_not_found",
  "furnace_revision_conflict",
  "recipe_revision_conflict",
  "style_revision_conflict",
  "furnace_busy",
  "operation_conflict",
  "restore_generation_changed",
  "unconfirmed_result",
  "excerpt_changed",
  "run_not_retryable",
  "furnace_empty",
  "unassigned_materials",
  "no_target_blocks",
  "not_finalized",
  "lock_choice_invalid",
  "run_has_no_output",
  "recipe_file_invalid",
  "recipe_file_newer",
  "no_model",
  "auth_error",
  "spend_limit_reached",
  "cli_auth_required",
  "cli_env_unbound",
  "siwc_phone_chat_only",
  "process_interrupted",
  "stopped_by_user",
]);

export function extractFurnaceErrorCode(error: unknown): string | null {
  if (error instanceof ApiError && error.errorCode?.trim()) {
    return error.errorCode.trim().toLowerCase();
  }
  if (
    error &&
    typeof error === "object" &&
    "errorCode" in error &&
    typeof (error as { errorCode?: unknown }).errorCode === "string"
  ) {
    const code = (error as { errorCode: string }).errorCode.trim().toLowerCase();
    if (code) return code;
  }
  const raw = extractErrorMessage(error, "").trim().toLowerCase();
  if (raw && KNOWN_FURNACE_ERROR_CODES.has(raw)) {
    return raw;
  }
  return null;
}

export function formatFurnaceErrorCode(
  code: string | null | undefined,
  t: TFunction<"distillFurnace">,
): string | null {
  const normalized = (code ?? "").trim().toLowerCase();
  if (!normalized) return null;
  if (KNOWN_FURNACE_ERROR_CODES.has(normalized)) {
    const localized = t(`errors.${normalized}`, { defaultValue: "" });
    if (localized) return localized;
  }
  return t("errors.generic");
}

export function formatFurnaceError(
  error: unknown,
  t: TFunction<"distillFurnace">,
  fallback?: string,
): string {
  const code = extractFurnaceErrorCode(error);
  if (code) {
    const localized = formatFurnaceErrorCode(code, t);
    if (localized) return localized;
  }
  return extractErrorMessage(error, fallback ?? t("errors.generic"));
}

// ---- Status & monotonic snapshot helpers ----

export function isFurnaceRunActive(status: FurnaceRunStatus | string | null | undefined): boolean {
  return status === "queued" || status === "running" || status === "stopping";
}

export function isFurnaceGroupRetryable(status: FurnaceGroupStatus): boolean {
  return (
    status === "failed" ||
    status === "stopped" ||
    status === "partial" ||
    status === "unconfirmed"
  );
}

/**
 * Strictly monotonic run merge by `seq`:
 * - Rejects older `seq` snapshots.
 * - On equal `seq`, never regresses from terminal to active or to an older `updatedAt`.
 */
export function acceptMonotonicFurnaceRun(
  current: FurnaceRun | null | undefined,
  incoming: FurnaceRun,
): FurnaceRun {
  if (!current || current.summary.runId !== incoming.summary.runId) {
    return incoming;
  }
  if (incoming.summary.seq < current.summary.seq) {
    return current;
  }
  if (incoming.summary.seq === current.summary.seq) {
    if (!isFurnaceRunActive(current.summary.status) && isFurnaceRunActive(incoming.summary.status)) {
      return current;
    }
    if (incoming.summary.updatedAt < current.summary.updatedAt) {
      return current;
    }
    if (JSON.stringify(current) === JSON.stringify(incoming)) {
      return current;
    }
  }
  return incoming;
}

export function acceptMonotonicFurnace(
  current: Furnace | null | undefined,
  incoming: Furnace,
): Furnace {
  if (!current || current.id !== incoming.id) return incoming;
  if (incoming.revision < current.revision) return current;
  if (incoming.revision === current.revision && incoming.updatedAt < current.updatedAt) {
    return current;
  }
  return incoming;
}

// ---- UTF-16 lock range helpers & local share calculation ----

export function clampFurnaceWeight(raw: number): number {
  if (!Number.isFinite(raw)) return 1;
  return Math.max(1, Math.min(100, Math.round(raw)));
}

export function snapUtf16Boundary(text: string, offset: number, preferRight: boolean): number {
  const clamped = Math.max(0, Math.min(text.length, Math.trunc(offset)));
  if (clamped <= 0 || clamped >= text.length) return clamped;
  const prev = text.charCodeAt(clamped - 1);
  const curr = text.charCodeAt(clamped);
  // UTF-16 surrogate pair boundary: keep high+low surrogate intact.
  if (prev >= 0xd800 && prev <= 0xdbff && curr >= 0xdc00 && curr <= 0xdfff) {
    return preferRight ? Math.min(text.length, clamped + 1) : Math.max(0, clamped - 1);
  }
  return clamped;
}

export function normalizePartLocks(text: string, locks: readonly FurnaceLock[]): FurnaceLock[] {
  const normalized: FurnaceLock[] = [];
  for (const lock of locks) {
    const s = snapUtf16Boundary(text, Math.min(lock.start, lock.end), false);
    const e = snapUtf16Boundary(text, Math.max(lock.start, lock.end), true);
    if (e <= s) continue;
    normalized.push({ id: lock.id, start: s, end: e, text: text.slice(s, e) });
  }
  normalized.sort((a, b) => a.start - b.start || a.end - b.end);
  const merged: FurnaceLock[] = [];
  for (const item of normalized) {
    const prev = merged[merged.length - 1];
    if (prev && item.start <= prev.end) {
      const nextEnd = Math.max(prev.end, item.end);
      merged[merged.length - 1] = {
        ...prev,
        end: nextEnd,
        text: text.slice(prev.start, nextEnd),
      };
    } else {
      merged.push(item);
    }
  }
  return merged;
}

/**
 * Largest-remainder integer percentage rounding totaling 100 (same rule as the engine).
 * Ties break by input order.
 */
export function distributePercents(weights: readonly number[]): number[] {
  if (weights.length === 0) return [];
  const positive = weights.map((w) => clampFurnaceWeight(w));
  const total = positive.reduce((sum, w) => sum + w, 0);
  if (total <= 0) return positive.map(() => 0);

  const exact = positive.map((w, index) => {
    const raw = (w * 100) / total;
    const floored = Math.floor(raw);
    return { index, floored, remainder: raw - floored };
  });
  let remaining = 100 - exact.reduce((sum, item) => sum + item.floored, 0);
  const order = [...exact].sort((a, b) => b.remainder - a.remainder || a.index - b.index);
  const out = exact.map((item) => item.floored);
  for (let i = 0; i < remaining && i < order.length; i += 1) {
    out[order[i].index] += 1;
  }
  return out;
}

export interface LocalTargetComputation {
  targetId: string;
  title: string;
  action: FurnaceAction;
  shares: FurnaceShare[];
  conflictLockIds: string[];
}

export interface LocalPreviewComputation {
  requestCount: number;
  targets: LocalTargetComputation[];
  unassigned: FurnaceShare[];
  blockingCode: string | null;
}

/**
 * Pure client mirror of the engine's grouping/share/action calculation so weight drags,
 * mode switches, and lock changes reflect immediately before server preview returns.
 */
export function computeLocalFurnacePreview(recipe: FurnaceRecipe): LocalPreviewComputation {
  const items = recipe.items;
  if (items.length === 0) {
    return {
      requestCount: 0,
      targets: [],
      unassigned: [],
      blockingCode: "furnace_empty",
    };
  }

  const unassignedItems = items.filter((item) => item.parts.some((p) => p.targetId === null));
  const hasAnyAssigned = items.some((item) => item.parts.some((p) => p.targetId !== null));
  const onlyUnassigned = !hasAnyAssigned && unassignedItems.length > 0;

  const overallPercents = distributePercents(items.map((item) => item.overallWeight));
  const overallPercentById = new Map<string, number>();
  items.forEach((item, idx) => overallPercentById.set(item.id, overallPercents[idx] ?? 0));

  const activeTargets = recipe.targets.filter((target) => {
    if (target.enabled === false) return false;
    if (target.enabled === true) return true;
    if (onlyUnassigned) return true;
    const hasPart = items.some((item) => item.parts.some((p) => p.targetId === target.id));
    const hasOutputLock = recipe.outputLocks.some((lock) => lock.targetId === target.id);
    return hasPart || hasOutputLock;
  });

  const targetPreviews: LocalTargetComputation[] = activeTargets.map((target) => {
    const members = items.filter((item) => item.parts.some((p) => p.targetId === target.id));
    const lockedPartIds: string[] = [];
    for (const item of members) {
      for (const part of item.parts) {
        if (part.targetId === target.id && part.lockWhole && item.kind !== "excerpt") {
          lockedPartIds.push(part.id);
        }
      }
    }
    const outputLockIds = recipe.outputLocks
      .filter((lock) => lock.targetId === target.id)
      .map((lock) => lock.id);
    const allWholeLockIds = [...lockedPartIds, ...outputLockIds];

    let action: FurnaceAction;
    let conflictLockIds: string[] = [];
    const hasValidChoice =
      target.keepAllLocks ||
      (target.keepLockId !== null && allWholeLockIds.includes(target.keepLockId));

    if (allWholeLockIds.length > 1 && !hasValidChoice) {
      action = "conflict";
      conflictLockIds = allWholeLockIds;
    } else if (allWholeLockIds.length >= 1) {
      action = "locked";
    } else if (recipe.method === "separate" && members.length === 0) {
      action = "empty";
    } else if (
      recipe.method === "separate" &&
      members.length === 1 &&
      members[0].kind !== "excerpt" &&
      members[0].requirement.trim().length === 0 &&
      recipe.requirement.trim().length === 0
    ) {
      action = "reuse";
    } else {
      action = "generate";
    }

    const memberWeights = members.map((item) =>
      recipe.weightMode === "per_block"
        ? clampFurnaceWeight(item.blockWeights[target.id] ?? 1)
        : clampFurnaceWeight(item.overallWeight),
    );
    const memberPercents = distributePercents(memberWeights);

    const shares: FurnaceShare[] = members.map((item, idx) => {
      let role: FurnaceRole = "active";
      if (action === "locked") {
        const ownsKeptLock = item.parts.some(
          (p) =>
            p.targetId === target.id &&
            p.lockWhole &&
            (allWholeLockIds.length === 1 || target.keepAllLocks || target.keepLockId === p.id),
        );
        if (!ownsKeptLock) {
          role = recipe.method === "together" ? "reference" : "unused";
        }
      } else if (action === "empty") {
        role = "unused";
      }

      const percent =
        recipe.weightMode === "overall" && recipe.method === "together"
          ? (overallPercentById.get(item.id) ?? 0)
          : (memberPercents[idx] ?? 0);

      return { itemId: item.id, percent: role === "unused" ? null : percent, role };
    });

    return {
      targetId: target.id,
      title: target.title,
      action,
      shares,
      conflictLockIds,
    };
  });

  const unassignedWeights = unassignedItems.map((item) =>
    recipe.weightMode === "per_block"
      ? clampFurnaceWeight(item.blockWeights[""] ?? 1)
      : clampFurnaceWeight(item.overallWeight),
  );
  const unassignedPercents = distributePercents(unassignedWeights);
  const unassigned: FurnaceShare[] = unassignedItems.map((item, idx) => ({
    itemId: item.id,
    percent:
      recipe.method === "separate"
        ? null
        : recipe.weightMode === "overall" && recipe.method === "together"
          ? (overallPercentById.get(item.id) ?? 0)
          : (unassignedPercents[idx] ?? 0),
    role: recipe.method === "separate" ? "unused" : "active",
  }));

  let blockingCode: string | null = null;
  if (recipe.method === "separate" && unassignedItems.length > 0) {
    blockingCode = "unassigned_materials";
  } else if (targetPreviews.length === 0) {
    blockingCode = "no_target_blocks";
  }

  const generateCount = targetPreviews.filter((tp) => tp.action === "generate").length;
  const requestCount =
    recipe.method === "together" ? (generateCount > 0 ? 1 : 0) : generateCount;

  return {
    requestCount,
    targets: targetPreviews,
    unassigned,
    blockingCode,
  };
}

/**
 * Convert Library multi-select items into `FurnaceInput[]`:
 * If all available blocks of a style are selected and count > 1, submit one `style` input;
 * otherwise submit each block as `block`.
 */
export function buildFurnaceInputsFromSelection(
  selected: readonly DistillSelectionItem[],
  stylesById: ReadonlyMap<string, DistillStyleSummary>,
): FurnaceInput[] {
  const inputs: FurnaceInput[] = [];
  const wholeStyleIds = new Set<string>();
  const blocksByStyle = new Map<string, string[]>();
  const styleOrder: string[] = [];

  const noteStyle = (styleId: string) => {
    if (!styleOrder.includes(styleId)) styleOrder.push(styleId);
  };

  for (const item of selected) {
    noteStyle(item.styleId);
    if (item.scope === "style") {
      wholeStyleIds.add(item.styleId);
    } else if (item.blockId) {
      const list = blocksByStyle.get(item.styleId) ?? [];
      if (!list.includes(item.blockId)) list.push(item.blockId);
      blocksByStyle.set(item.styleId, list);
    }
  }

  for (const styleId of styleOrder) {
    if (wholeStyleIds.has(styleId)) {
      inputs.push({ kind: "style", styleId });
      continue;
    }
    const pickedBlockIds = blocksByStyle.get(styleId) ?? [];
    if (pickedBlockIds.length === 0) continue;

    const summary = stylesById.get(styleId);
    const availableIds = summary
      ? summary.blocks
          .filter((b) => b.enabled && (b.hasContent || b.preview.trim().length > 0))
          .map((b) => b.id)
      : [];

    if (
      availableIds.length > 1 &&
      availableIds.every((id) => pickedBlockIds.includes(id))
    ) {
      inputs.push({ kind: "style", styleId });
    } else {
      for (const blockId of pickedBlockIds) {
        inputs.push({ kind: "block", styleId, blockId });
      }
    }
  }

  return inputs;
}

// ---- API Client (all writes retry: 0, all dynamic IDs encodeURIComponent) ----

export const distillFurnaceApi = {
  listFurnaces(options?: Options): Promise<RecipeSummary[]> {
    return api.get<RecipeSummary[]>("distill/furnaces", { cache: "no-store", ...options });
  },

  getCurrentFurnace(options?: Options): Promise<CurrentFurnaceResponse> {
    return api.get<CurrentFurnaceResponse>("distill/furnaces/current", {
      cache: "no-store",
      ...options,
    });
  },

  getFurnace(id: string, options?: Options): Promise<Furnace> {
    return api.get<Furnace>(`distill/furnaces/${encodeURIComponent(id)}`, {
      cache: "no-store",
      ...options,
    });
  },

  addItems(
    request: Omit<FurnaceAdd, "operationId"> & { operationId?: string },
    options?: Options,
  ): Promise<FurnaceAdded> {
    return api.post<FurnaceAdded>(
      "distill/furnaces/items",
      {
        ...request,
        operationId: request.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY_NO_TIMEOUT, ...options },
    );
  },

  removeItems(id: string, itemIds: string[], options?: Options): Promise<Furnace> {
    return api.post<Furnace>(
      `distill/furnaces/${encodeURIComponent(id)}/items/remove`,
      { itemIds },
      { ...NO_RETRY, ...options },
    );
  },

  saveFurnace(
    id: string,
    body: { baseRevision: number; recipe: FurnaceRecipe },
    options?: Options,
  ): Promise<Furnace> {
    return api.post<Furnace>(`distill/furnaces/${encodeURIComponent(id)}`, body, {
      ...NO_RETRY,
      ...options,
    });
  },

  setFollow(
    id: string,
    body: { baseRevision: number; itemId: string; follow: boolean },
    options?: Options,
  ): Promise<Furnace> {
    return api.post<Furnace>(`distill/furnaces/${encodeURIComponent(id)}/follow`, body, {
      ...NO_RETRY,
      ...options,
    });
  },

  setTemplate(
    id: string,
    body: { baseRevision: number; templateId: string },
    options?: Options,
  ): Promise<Furnace> {
    return api.post<Furnace>(`distill/furnaces/${encodeURIComponent(id)}/template`, body, {
      ...NO_RETRY,
      ...options,
    });
  },

  discardFurnace(id: string, options?: Options): Promise<ChangedResponse> {
    return api.post<ChangedResponse>(
      `distill/furnaces/${encodeURIComponent(id)}/discard`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  restoreFurnace(id: string, options?: Options): Promise<Furnace> {
    return api.post<Furnace>(
      `distill/furnaces/${encodeURIComponent(id)}/restore`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  previewFurnace(id: string, options?: Options): Promise<FurnacePreview> {
    return api.get<FurnacePreview>(`distill/furnaces/${encodeURIComponent(id)}/preview`, {
      cache: "no-store",
      ...options,
    });
  },

  lockOutput(
    id: string,
    body: { baseRevision: number; runId: string; targetId: string },
    options?: Options,
  ): Promise<Furnace> {
    return api.post<Furnace>(`distill/furnaces/${encodeURIComponent(id)}/lock-output`, body, {
      ...NO_RETRY,
      ...options,
    });
  },

  loadRun(
    id: string,
    body: { baseRevision: number; runId: string },
    options?: Options,
  ): Promise<Furnace> {
    return api.post<Furnace>(`distill/furnaces/${encodeURIComponent(id)}/load-run`, body, {
      ...NO_RETRY,
      ...options,
    });
  },

  startRun(request: FurnaceStart, options?: Options): Promise<FurnaceRun> {
    return api.post<FurnaceRun>("distill/furnace-runs", request, {
      ...NO_RETRY_NO_TIMEOUT,
      ...options,
    });
  },

  getRun(runId: string, options?: Options): Promise<FurnaceRun> {
    return api.get<FurnaceRun>(`distill/furnace-runs/${encodeURIComponent(runId)}`, {
      cache: "no-store",
      ...options,
    });
  },

  stopRun(runId: string, options?: Options): Promise<FurnaceRun> {
    return api.post<FurnaceRun>(
      `distill/furnace-runs/${encodeURIComponent(runId)}/stop`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  retryRun(runId: string, body: FurnaceRetry, options?: Options): Promise<FurnaceRun> {
    return api.post<FurnaceRun>(
      `distill/furnace-runs/${encodeURIComponent(runId)}/retry`,
      body,
      { ...NO_RETRY_NO_TIMEOUT, ...options },
    );
  },

  resolveConflict(
    runId: string,
    body: { targetId: string; keepLockId?: string | null; keepAll?: boolean },
    options?: Options,
  ): Promise<FurnaceRun> {
    return api.post<FurnaceRun>(
      `distill/furnace-runs/${encodeURIComponent(runId)}/conflict`,
      body,
      { ...NO_RETRY, ...options },
    );
  },

  applyOutput(
    runId: string,
    body: { targetId: string; text: string; expectedCurrent: string },
    options?: Options,
  ): Promise<FurnaceRun> {
    return api.post<FurnaceRun>(
      `distill/furnace-runs/${encodeURIComponent(runId)}/apply`,
      body,
      { ...NO_RETRY, ...options },
    );
  },

  fileRun(runId: string, body: { name: string }, options?: Options): Promise<DistillStyleDetail> {
    return api.post<DistillStyleDetail>(
      `distill/furnace-runs/${encodeURIComponent(runId)}/file`,
      body,
      { ...NO_RETRY_NO_TIMEOUT, ...options },
    );
  },

  discardRun(runId: string, options?: Options): Promise<ChangedResponse> {
    return api.post<ChangedResponse>(
      `distill/furnace-runs/${encodeURIComponent(runId)}/discard`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  restoreRun(runId: string, options?: Options): Promise<FurnaceRun> {
    return api.post<FurnaceRun>(
      `distill/furnace-runs/${encodeURIComponent(runId)}/restore`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  listRecipes(options?: Options): Promise<RecipeSummary[]> {
    return api.get<RecipeSummary[]>("distill/recipes", { cache: "no-store", ...options });
  },

  getRecipe(id: string, options?: Options): Promise<RecipeDetail> {
    return api.get<RecipeDetail>(`distill/recipes/${encodeURIComponent(id)}`, {
      cache: "no-store",
      ...options,
    });
  },

  saveRecipe(request: RecipeSave, options?: Options): Promise<RecipeDetail> {
    return api.post<RecipeDetail>("distill/recipes", request, {
      ...NO_RETRY_NO_TIMEOUT,
      ...options,
    });
  },

  renameRecipe(
    id: string,
    body: { baseRevision: number; name: string },
    options?: Options,
  ): Promise<RecipeDetail> {
    return api.post<RecipeDetail>(`distill/recipes/${encodeURIComponent(id)}/rename`, body, {
      ...NO_RETRY,
      ...options,
    });
  },

  duplicateRecipe(
    id: string,
    body: { name: string; operationId: string },
    options?: Options,
  ): Promise<RecipeDetail> {
    return api.post<RecipeDetail>(`distill/recipes/${encodeURIComponent(id)}/duplicate`, body, {
      ...NO_RETRY,
      ...options,
    });
  },

  deleteRecipe(id: string, options?: Options): Promise<ChangedResponse> {
    return api.post<ChangedResponse>(
      `distill/recipes/${encodeURIComponent(id)}/delete`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  restoreRecipe(id: string, options?: Options): Promise<RecipeDetail> {
    return api.post<RecipeDetail>(
      `distill/recipes/${encodeURIComponent(id)}/restore`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  loadRecipe(id: string, options?: Options): Promise<FurnaceLoaded> {
    return api.post<FurnaceLoaded>(
      `distill/recipes/${encodeURIComponent(id)}/load`,
      {},
      { ...NO_RETRY_NO_TIMEOUT, ...options },
    );
  },
};

// ---- 1-second monotonic polling hook for active runs ----

const POLL_BASE_MS = 1_000;
const POLL_MAX_BACKOFF_MS = 8_000;

function isDocumentVisible(): boolean {
  return typeof document === "undefined" || document.visibilityState === "visible";
}

function isBrowserOnline(): boolean {
  return typeof navigator === "undefined" || navigator.onLine !== false;
}

export interface UseFurnaceRunPollingOptions {
  enabled: boolean;
  runId: string | null | undefined;
  initialStatus?: FurnaceRunStatus | null;
  onRunSnapshot?: (run: FurnaceRun) => void;
  onTerminal?: (run: FurnaceRun) => void;
  onReconnect?: () => void;
}

export interface UseFurnaceRunPollingResult {
  run: FurnaceRun | null;
  loading: boolean;
  isPolling: boolean;
  reconnecting: boolean;
  error: unknown;
  applyRunSnapshot: (incoming: FurnaceRun) => FurnaceRun;
  refreshNow: () => Promise<FurnaceRun | null>;
}

export function useFurnaceRunPolling({
  enabled,
  runId,
  initialStatus = null,
  onRunSnapshot,
  onTerminal,
  onReconnect,
}: UseFurnaceRunPollingOptions): UseFurnaceRunPollingResult {
  const settingsStatus = useSettingsStore((state) => state.settingsStatus);
  const queryClient = useQueryClient();

  const [run, setRun] = React.useState<FurnaceRun | null>(() =>
    runId
      ? (queryClient.getQueryData<FurnaceRun>(DISTILL_FURNACE_QUERY_KEYS.run(runId)) ?? null)
      : null,
  );
  const [isPolling, setIsPolling] = React.useState(false);
  const [reconnecting, setReconnecting] = React.useState(false);
  const [errorState, setErrorState] = React.useState<{ runId: string; error: unknown } | null>(
    null,
  );

  const activeRunIdRef = React.useRef<string | null>(runId ?? null);
  activeRunIdRef.current = runId ?? null;
  const initialStatusRef = React.useRef<FurnaceRunStatus | null>(initialStatus);
  initialStatusRef.current = initialStatus;

  const runRef = React.useRef<FurnaceRun | null>(run);
  if (!runId) {
    runRef.current = null;
  } else if (run && run.summary.runId === runId) {
    runRef.current = run;
  } else if (runRef.current?.summary.runId !== runId) {
    runRef.current =
      queryClient.getQueryData<FurnaceRun>(DISTILL_FURNACE_QUERY_KEYS.run(runId)) ?? null;
  }

  const fetchRunRef = React.useRef<((forceRefresh: boolean) => Promise<FurnaceRun | null>) | null>(
    null,
  );
  const ensurePollingRef = React.useRef<(() => void) | null>(null);
  const onRunSnapshotRef = React.useRef(onRunSnapshot);
  onRunSnapshotRef.current = onRunSnapshot;
  const onTerminalRef = React.useRef(onTerminal);
  onTerminalRef.current = onTerminal;
  const onReconnectRef = React.useRef(onReconnect);
  onReconnectRef.current = onReconnect;

  const applyRunSnapshot = React.useCallback(
    (incoming: FurnaceRun): FurnaceRun => {
      const key = DISTILL_FURNACE_QUERY_KEYS.run(incoming.summary.runId);
      const cached = queryClient.getQueryData<FurnaceRun>(key);
      const cacheMerged = acceptMonotonicFurnaceRun(cached, incoming);
      if (cacheMerged !== cached) {
        queryClient.setQueryData(key, cacheMerged);
      }

      if (activeRunIdRef.current !== incoming.summary.runId) {
        return cacheMerged;
      }

      const prev =
        runRef.current && runRef.current.summary.runId === incoming.summary.runId
          ? runRef.current
          : null;
      const merged = acceptMonotonicFurnaceRun(prev, cacheMerged);
      if (merged !== prev) {
        const wasActive = prev
          ? isFurnaceRunActive(prev.summary.status)
          : isFurnaceRunActive(initialStatusRef.current);
        const nowActive = isFurnaceRunActive(merged.summary.status);
        runRef.current = merged;
        setRun(merged);
        onRunSnapshotRef.current?.(merged);
        if (wasActive && !nowActive) {
          onTerminalRef.current?.(merged);
        } else if (!wasActive && nowActive) {
          ensurePollingRef.current?.();
        }
      }
      return merged;
    },
    [queryClient],
  );

  const refreshNow = React.useCallback(async (): Promise<FurnaceRun | null> => {
    const targetId = activeRunIdRef.current;
    if (!enabled || !targetId) return null;
    if (fetchRunRef.current) {
      return fetchRunRef.current(true);
    }
    return null;
  }, [enabled]);

  React.useEffect(() => {
    if (!runId) {
      runRef.current = null;
      fetchRunRef.current = null;
      ensurePollingRef.current = null;
      setRun(null);
      setIsPolling(false);
      setReconnecting(false);
      setErrorState(null);
      return;
    }

    const cached =
      queryClient.getQueryData<FurnaceRun>(DISTILL_FURNACE_QUERY_KEYS.run(runId)) ?? null;
    runRef.current = cached;
    setRun(cached);
    setErrorState(null);
    setReconnecting(false);

    if (!enabled) {
      fetchRunRef.current = null;
      ensurePollingRef.current = null;
      setIsPolling(false);
      return;
    }

    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | null = null;
    let controller: AbortController | null = null;
    let consecutiveFailures = 0;
    let wasHidden = !isDocumentVisible();

    const clearTimer = () => {
      if (timer !== null) {
        clearTimeout(timer);
        timer = null;
      }
    };

    const scheduleNext = (delayMs: number, forceOnFire = false) => {
      clearTimer();
      if (cancelled || !isDocumentVisible() || !isBrowserOnline()) {
        setIsPolling(false);
        return;
      }
      timer = setTimeout(() => {
        timer = null;
        void fetchRun(forceOnFire);
      }, delayMs);
    };

    const fetchRun = async (forceRefresh: boolean): Promise<FurnaceRun | null> => {
      if (cancelled || activeRunIdRef.current !== runId) return null;
      if (!isDocumentVisible() || !isBrowserOnline()) {
        clearTimer();
        setIsPolling(false);
        setReconnecting(false);
        return null;
      }

      const current = runRef.current;
      if (
        !forceRefresh &&
        current &&
        current.summary.runId === runId &&
        !isFurnaceRunActive(current.summary.status)
      ) {
        clearTimer();
        setIsPolling(false);
        return current;
      }

      clearTimer();
      controller?.abort();
      const nextController = new AbortController();
      controller = nextController;
      setIsPolling(true);

      try {
        const fetched = await distillFurnaceApi.getRun(runId, {
          signal: nextController.signal,
        });
        if (cancelled || nextController.signal.aborted || activeRunIdRef.current !== runId) {
          return null;
        }
        consecutiveFailures = 0;
        setErrorState(null);
        setReconnecting(false);
        const latest = applyRunSnapshot(fetched);
        if (isFurnaceRunActive(latest.summary.status)) {
          setIsPolling(true);
          scheduleNext(POLL_BASE_MS, false);
        } else {
          clearTimer();
          setIsPolling(false);
        }
        return latest;
      } catch (err) {
        if (
          cancelled ||
          nextController.signal.aborted ||
          activeRunIdRef.current !== runId ||
          (err instanceof Error && err.name === "AbortError")
        ) {
          return null;
        }
        consecutiveFailures += 1;
        setErrorState({ runId, error: err });
        setReconnecting(false);
        const knownActive =
          (runRef.current?.summary.runId === runId &&
            isFurnaceRunActive(runRef.current.summary.status)) ||
          isFurnaceRunActive(initialStatusRef.current);
        if (knownActive) {
          setIsPolling(true);
          const delay = Math.min(
            POLL_MAX_BACKOFF_MS,
            POLL_BASE_MS * 2 ** Math.min(consecutiveFailures, 3),
          );
          scheduleNext(delay, true);
        } else {
          clearTimer();
          setIsPolling(false);
        }
        return null;
      } finally {
        if (controller === nextController) {
          controller = null;
        }
      }
    };

    fetchRunRef.current = fetchRun;
    ensurePollingRef.current = () => {
      if (cancelled || timer !== null || controller !== null) return;
      if (isDocumentVisible() && isBrowserOnline()) {
        setIsPolling(true);
        scheduleNext(POLL_BASE_MS, false);
      }
    };

    const triggerReconnect = () => {
      if (cancelled || !isDocumentVisible() || !isBrowserOnline()) return;
      setReconnecting(true);
      onReconnectRef.current?.();
      void fetchRun(true);
    };

    const handleVisibilityChange = () => {
      const visible = isDocumentVisible();
      if (!visible) {
        wasHidden = true;
        clearTimer();
        controller?.abort();
        setIsPolling(false);
        return;
      }
      if (wasHidden) {
        wasHidden = false;
        triggerReconnect();
      }
    };

    const handleOnline = () => triggerReconnect();
    const handleOffline = () => {
      clearTimer();
      controller?.abort();
      setIsPolling(false);
      setReconnecting(false);
    };

    // Always hydrate once on entry/switch; polling continues only if active.
    if (isDocumentVisible() && isBrowserOnline()) {
      void fetchRun(true);
    }

    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", handleVisibilityChange);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", handleOnline);
      window.addEventListener("offline", handleOffline);
      window.addEventListener(WEB_SESSION_CHANGED_EVENT, handleOnline);
    }

    return () => {
      cancelled = true;
      clearTimer();
      controller?.abort();
      controller = null;
      if (fetchRunRef.current === fetchRun) {
        fetchRunRef.current = null;
      }
      ensurePollingRef.current = null;
      setIsPolling(false);
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", handleVisibilityChange);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", handleOnline);
        window.removeEventListener("offline", handleOffline);
        window.removeEventListener(WEB_SESSION_CHANGED_EVENT, handleOnline);
      }
    };
  }, [applyRunSnapshot, enabled, queryClient, runId]);

  const prevSettingsStatusRef = React.useRef(settingsStatus);
  React.useEffect(() => {
    const prev = prevSettingsStatusRef.current;
    prevSettingsStatusRef.current = settingsStatus;
    if (enabled && prev === "interrupted" && settingsStatus === "ready") {
      if (!isDocumentVisible() || !isBrowserOnline()) return;
      setReconnecting(true);
      onReconnectRef.current?.();
      if (activeRunIdRef.current && fetchRunRef.current) {
        void fetchRunRef.current(true);
      } else {
        setReconnecting(false);
      }
    }
  }, [enabled, settingsStatus]);

  const cachedForId = runId
    ? (queryClient.getQueryData<FurnaceRun>(DISTILL_FURNACE_QUERY_KEYS.run(runId)) ?? null)
    : null;
  const scopedRun = runId && run && run.summary.runId === runId ? run : cachedForId;
  const scopedError = errorState && errorState.runId === runId ? errorState.error : null;

  return {
    run: scopedRun,
    loading: Boolean(enabled && runId && !scopedRun && !scopedError),
    isPolling,
    reconnecting,
    error: scopedError,
    applyRunSnapshot,
    refreshNow,
  };
}

// ---- Optimistic debounced recipe saver with furnace_revision_conflict replay ----

export type RecipeTransform = (recipe: FurnaceRecipe) => FurnaceRecipe;

interface PendingEdit {
  seq: number;
  restoredRevision?: number;
  transform: RecipeTransform;
}

export type FurnaceSaveState = "idle" | "dirty" | "saving" | "replaying" | "error";

export interface UseFurnaceRecipeSyncResult {
  recipe: FurnaceRecipe;
  saveState: FurnaceSaveState;
  saveError: unknown;
  enqueueEdit: (transform: RecipeTransform, immediate?: boolean) => void;
  flushNow: () => Promise<Furnace | null>;
  syncFromServer: (next: Furnace) => void;
  hasPendingEdits: boolean;
  recoveryConflict: boolean;
  resolveRecovery: (keepLocal: boolean) => void;
}

const SAVE_DEBOUNCE_MS = 320;
const MAX_CONFLICT_REPLAYS = 3;

interface PersistedFurnaceRecipeDraft {
  baseRevision: number;
  recipe: FurnaceRecipe;
}

function furnaceDraftKey(furnaceId: string): string {
  return `furnace:recipe:${furnaceId}`;
}

export function useFurnaceRecipeSync(
  serverFurnace: Furnace | null,
  onFurnaceSaved: (updated: Furnace) => void,
): UseFurnaceRecipeSyncResult {
  const [confirmed, setConfirmed] = React.useState<Furnace | null>(null);
  const [pendingEdits, setPendingEdits] = React.useState<PendingEdit[]>([]);
  const [saveState, setSaveState] = React.useState<FurnaceSaveState>("idle");
  const [saveError, setSaveError] = React.useState<unknown>(null);

  const confirmedRef = React.useRef<Furnace | null>(confirmed);
  confirmedRef.current = confirmed;
  const pendingRef = React.useRef<PendingEdit[]>(pendingEdits);
  pendingRef.current = pendingEdits;
  const nextSeqRef = React.useRef(1);
  const timerRef = React.useRef<ReturnType<typeof setTimeout> | null>(null);
  const inFlightRef = React.useRef<Promise<Furnace | null> | null>(null);
  const onSavedRef = React.useRef(onFurnaceSaved);
  onSavedRef.current = onFurnaceSaved;

  const clearTimer = React.useCallback(() => {
    if (timerRef.current !== null) {
      clearTimeout(timerRef.current);
      timerRef.current = null;
    }
  }, []);

  React.useEffect(() => {
    if (!serverFurnace) {
      clearTimer();
      confirmedRef.current = null;
      pendingRef.current = [];
      setConfirmed(null);
      setPendingEdits([]);
      setSaveState("idle");
      setSaveError(null);
      return;
    }
    const prev = confirmedRef.current;
    if (!prev || prev.id !== serverFurnace.id) {
      clearTimer();
      confirmedRef.current = serverFurnace;
      setConfirmed(serverFurnace);
      setSaveError(null);
      const stored = readDistillLocalDraft<PersistedFurnaceRecipeDraft>(
        furnaceDraftKey(serverFurnace.id),
      );
      if (
        stored &&
        JSON.stringify(stored.recipe) !== JSON.stringify(serverFurnace.recipe)
      ) {
        const restoredEdit: PendingEdit = {
          seq: nextSeqRef.current++,
          restoredRevision: stored.baseRevision,
          transform: () => stored.recipe,
        };
        pendingRef.current = [restoredEdit];
        setPendingEdits([restoredEdit]);
        setSaveState("dirty");
      } else {
        if (stored) clearDistillLocalDraft(furnaceDraftKey(serverFurnace.id));
        pendingRef.current = [];
        setPendingEdits([]);
        setSaveState("idle");
      }
      return;
    }
    if (
      serverFurnace.revision > prev.revision ||
      (serverFurnace.revision === prev.revision && serverFurnace.updatedAt > prev.updatedAt)
    ) {
      confirmedRef.current = serverFurnace;
      setConfirmed(serverFurnace);
    }
  }, [clearTimer, serverFurnace]);

  const syncFromServer = React.useCallback(
    (next: Furnace) => {
      confirmedRef.current = next;
      setConfirmed(next);
      onSavedRef.current(next);
    },
    [],
  );

  const flushNow = React.useCallback(async (): Promise<Furnace | null> => {
    clearTimer();
    const targetFurnaceId = confirmedRef.current?.id ?? null;
    if (!targetFurnaceId) return null;

    while (inFlightRef.current) {
      await inFlightRef.current;
      if (confirmedRef.current?.id !== targetFurnaceId) return null;
    }

    if (pendingRef.current.length === 0) {
      return confirmedRef.current;
    }

    const runFlush = async (): Promise<Furnace | null> => {
      let replays = 0;
      while (pendingRef.current.length > 0) {
        const currentConfirmed = confirmedRef.current;
        if (!currentConfirmed || currentConfirmed.id !== targetFurnaceId) {
          return null;
        }
        const restoredRevision = pendingRef.current[0]?.restoredRevision;
        if (restoredRevision !== undefined && restoredRevision !== currentConfirmed.revision) {
          setSaveState("dirty");
          return null;
        }
        const batch = pendingRef.current.slice();
        const maxSeq = batch[batch.length - 1].seq;
        let nextRecipe = currentConfirmed.recipe;
        for (const edit of batch) {
          nextRecipe = edit.transform(nextRecipe);
        }

        setSaveState(replays > 0 ? "replaying" : "saving");
        setSaveError(null);

        try {
          const saved = await distillFurnaceApi.saveFurnace(currentConfirmed.id, {
            baseRevision: currentConfirmed.revision,
            recipe: nextRecipe,
          });
          if (confirmedRef.current?.id !== targetFurnaceId) return saved;
          confirmedRef.current = saved;
          setConfirmed(saved);
          const remaining = pendingRef.current.filter((e) => e.seq > maxSeq);
          pendingRef.current = remaining;
          setPendingEdits(remaining);
          onSavedRef.current(saved);
          replays = 0;
          if (remaining.length === 0) {
            clearDistillLocalDraft(furnaceDraftKey(targetFurnaceId));
            setSaveState("idle");
            return saved;
          }
        } catch (err) {
          const code = extractFurnaceErrorCode(err);
          if (code === "furnace_revision_conflict" && replays < MAX_CONFLICT_REPLAYS) {
            replays += 1;
            setSaveState("replaying");
            try {
              const fresh = await distillFurnaceApi.getFurnace(targetFurnaceId);
              if (confirmedRef.current?.id !== targetFurnaceId) return null;
              confirmedRef.current = fresh;
              setConfirmed(fresh);
              onSavedRef.current(fresh);
              continue;
            } catch (fetchErr) {
              setSaveError(fetchErr);
              setSaveState("error");
              return null;
            }
          }
          setSaveError(err);
          setSaveState("error");
          return null;
        }
      }
      setSaveState("idle");
      return confirmedRef.current;
    };

    const promise = runFlush().finally(() => {
      if (inFlightRef.current === promise) {
        inFlightRef.current = null;
      }
    });
    inFlightRef.current = promise;
    return promise;
  }, [clearTimer]);

  const enqueueEdit = React.useCallback(
    (transform: RecipeTransform, immediate = false) => {
      if (!confirmedRef.current) return;
      const edit: PendingEdit = { seq: nextSeqRef.current++, transform };
      const nextQueue = [...pendingRef.current, edit];
      pendingRef.current = nextQueue;
      setPendingEdits(nextQueue);
      setSaveError(null);
      setSaveState((prev) => (prev === "saving" || prev === "replaying" ? prev : "dirty"));
      clearTimer();
      if (immediate) {
        void flushNow();
      } else {
        timerRef.current = setTimeout(() => {
          timerRef.current = null;
          void flushNow();
        }, SAVE_DEBOUNCE_MS);
      }
    },
    [clearTimer, flushNow],
  );

  React.useEffect(() => {
    return () => {
      clearTimer();
      if (pendingRef.current.length > 0 && confirmedRef.current) {
        void flushNow();
      }
    };
  }, [clearTimer, flushNow]);

  const displayRecipe = React.useMemo(() => {
    const base = confirmed?.recipe ?? EMPTY_FURNACE_RECIPE;
    if (pendingEdits.length === 0) return base;
    return pendingEdits.reduce((acc, edit) => edit.transform(acc), base);
  }, [confirmed, pendingEdits]);

  React.useEffect(() => {
    if (!confirmed) return;
    if (pendingEdits.length === 0) {
      clearDistillLocalDraft(furnaceDraftKey(confirmed.id));
      return;
    }
    writeDistillLocalDraft<PersistedFurnaceRecipeDraft>(furnaceDraftKey(confirmed.id), {
      baseRevision: pendingEdits[0]?.restoredRevision ?? confirmed.revision,
      recipe: displayRecipe,
    });
  }, [confirmed, displayRecipe, pendingEdits]);

  useBeforeUnloadGuard(pendingEdits.length > 0 || saveState === "error");

  return {
    recipe: displayRecipe,
    saveState,
    saveError,
    enqueueEdit,
    flushNow,
    syncFromServer,
    hasPendingEdits: pendingEdits.length > 0,
    recoveryConflict: pendingEdits[0]?.restoredRevision !== undefined &&
      pendingEdits[0].restoredRevision !== confirmed?.revision,
    resolveRecovery: (keepLocal) => {
      const latest = confirmedRef.current;
      if (!latest) return;
      const next: PendingEdit[] = keepLocal ? [{
        seq: nextSeqRef.current++,
        restoredRevision: latest.revision,
        transform: () => displayRecipe,
      }] : [];
      pendingRef.current = next;
      setPendingEdits(next);
      if (keepLocal) void flushNow();
      else setSaveState("idle");
    },
  };
}
