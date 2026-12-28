import type { TFunction } from "i18next";
import type { Options } from "ky";
import i18n from "~/i18n";
import { getPanelDraft, panelSession, setPanelDraft } from "~/hooks/use-panel-draft";
import { extractErrorMessage } from "~/lib/error";
import api, { ApiError } from "~/services/api";
import { createDistillOperationId } from "@overlay/lib/distill";
import { DEFAULT_OUTPUT_FORMAT, normalizeOutputFormat } from "@overlay/components/distill/template-format";
import {
  DEFAULT_TRIAL_IDENTITY,
  type DistillInputReceipt,
  type DistillTrialInput,
  type DistillTrialMessage,
  type DistillTrialTask,
} from "@overlay/lib/distill-trial";
import type {
  DistillBlock,
  DistillJobUsage,
  DistillModelSelection,
  DistillOutputFormat,
  DistillTemplate,
} from "@overlay/lib/distill-types";
import zhCN from "@overlay/locales/zh-CN/distill-forge.json";
import enUS from "@overlay/locales/en-US/distill-forge.json";

if (!i18n.hasResourceBundle("zh-CN", "distillForge")) {
  i18n.addResourceBundle("zh-CN", "distillForge", zhCN, true, true);
}
if (!i18n.hasResourceBundle("en-US", "distillForge")) {
  i18n.addResourceBundle("en-US", "distillForge", enUS, true, true);
}

export type {
  DistillInputReceipt,
  DistillTrialInput,
  DistillTrialMessage,
  DistillTrialTask,
};

const NO_RETRY: Options = { retry: 0 };
const NO_RETRY_NO_TIMEOUT: Options = { retry: 0, timeout: false };

export const FORGE_METHODS = [
  "extract",
  "blend",
  "condense",
  "generalize",
  "heart",
  "branch",
  "feedback",
  "compare",
  "temper",
] as const;

export type ForgeMethod = (typeof FORGE_METHODS)[number];

export function isForgeMethod(value: string | null | undefined): value is ForgeMethod {
  return typeof value === "string" && (FORGE_METHODS as readonly string[]).includes(value);
}

export const DEFAULT_FORGE_IDENTITY = DEFAULT_TRIAL_IDENTITY;

// ---- Types mirrored verbatim from Kotlin `data/distill/DistillSessionModels.kt` ----

export interface ForgeSource {
  styleId?: string;
  revision?: number;
  versionId?: string | null;
  candidateId?: string | null;
  blockIds?: string[] | null;
  kind?: string;
  name?: string;
  text?: string;
  materialId?: string | null;
  jobId?: string | null;
  ranges?: ForgeSpan[];
  stepId?: string | null;
}

export interface ForgeSpan {
  blockId: string;
  start: number;
  end: number;
  quote: string;
  kind?: string;
  comment?: string;
}

export interface ForgeChoice {
  id: string;
  choice: string;
  comment?: string;
  stepId?: string | null;
}

export interface ForgeDraft {
  schemaVersion?: number;
  title: string;
  intent: string;
  direction: string;
  keep: string;
  feedback: string;
  sources: ForgeSource[];
  choices: ForgeChoice[];
  marks: ForgeSpan[];
  tasks: DistillTrialTask[];
  model?: DistillModelSelection | null;
  writer?: DistillModelSelection | null;
  reviewer?: DistillModelSelection | null;
  identity: string;
  assistantId?: string | null;
  templateId?: string | null;
  resultId?: string | null;
  analysisId?: string | null;
}

export interface ForgeStyle {
  name: string;
  blocks: DistillBlock[];
  template?: DistillTemplate | null;
  format: DistillOutputFormat;
  styleId?: string | null;
  versionId?: string | null;
  revision: number;
  rendered: string;
}

export interface ForgePiece {
  id: string;
  text: string;
  trait: string;
}

export interface ForgeEvidence {
  source: number;
  blockId: string;
  quote: string;
  start: number;
  end: number;
  sample: string;
  finding: string;
  stepId?: string | null;
}

export interface ForgePatch {
  blockId: string;
  start: number;
  end: number;
  before: string;
  after: string;
}

export interface ForgeItem {
  id: string;
  kind: string;
  title: string;
  reason: string;
  proposal: string;
  targets: string[];
  evidence: ForgeEvidence[];
  patches: ForgePatch[];
  details: Record<string, string>;
}

export interface ForgeOutput {
  text: string;
  style?: ForgeStyle | null;
  pieces: ForgePiece[];
  items: ForgeItem[];
  tasks: DistillTrialTask[];
  partial: boolean;
  usage: DistillJobUsage;
  receipt: DistillInputReceipt;
  finishReason?: string | null;
  warnings: string[];
}

export interface ForgeCommand {
  operationId: string;
  restoreGeneration: string;
  baseRevision?: number;
  method?: string;
  draft?: ForgeDraft | null;
  action?: string;
  previewHash?: string | null;
  stepId?: string | null;
  stepIds?: string[];
  confirmedIds?: string[];
  taskIds?: string[];
  itemIds?: string[];
  edits?: Record<string, string>;
  name?: string;
  targetId?: string | null;
  targetRevision?: number | null;
  nonStream?: boolean;
  originalFormat?: boolean;
}

export interface ForgeReceipt {
  sessionId: string;
  revision: number;
  seq: number;
  runId?: string | null;
  stepId?: string | null;
  styleId?: string | null;
  replayed: boolean;
}

export interface ForgeSummary {
  id: string;
  method: string;
  title: string;
  revision: number;
  seq: number;
  updatedAt: number;
  activeRunId?: string | null;
  deletedAt?: number | null;
}

export interface ForgeLibrary {
  restoreGeneration: string;
  sessions: ForgeSummary[];
  nextCursor?: string | null;
}

export interface ForgeStep {
  id: string;
  runId: string;
  unitKey: string;
  attempt: number;
  kind: string;
  status: string;
  baseRevision: number;
  seq: number;
  errorCode?: string | null;
  taskId?: string | null;
  source?: number | null;
  parentId?: string | null;
  model?: DistillModelSelection | null;
  output?: ForgeOutput | null;
  original?: ForgeStyle | null;
  start: number;
  end: number;
  total: number;
}

export interface ForgeSession {
  summary: ForgeSummary;
  restoreGeneration: string;
  draft: ForgeDraft;
  steps: ForgeStep[];
}

export interface ForgePreview {
  previewHash: string;
  count: number;
  reusable: number;
  requests: DistillTrialInput[];
  models: DistillModelSelection[];
  pending: string[];
}

// ---- Default constructors & wire normalizers (handles kotlinx.serialization omitted defaults) ----

export function createEmptyForgeDraft(overrides?: Partial<ForgeDraft>): ForgeDraft {
  return {
    schemaVersion: overrides?.schemaVersion ?? 1,
    title: overrides?.title ?? "",
    intent: overrides?.intent ?? "",
    direction: overrides?.direction ?? "",
    keep: overrides?.keep ?? "",
    feedback: overrides?.feedback ?? "",
    sources: overrides?.sources ? [...overrides.sources] : [],
    choices: overrides?.choices ? [...overrides.choices] : [],
    marks: overrides?.marks ? [...overrides.marks] : [],
    tasks: overrides?.tasks ? [...overrides.tasks] : [],
    model: overrides?.model ?? null,
    writer: overrides?.writer ?? null,
    reviewer: overrides?.reviewer ?? null,
    identity: overrides?.identity ?? DEFAULT_FORGE_IDENTITY,
    assistantId: overrides?.assistantId ?? null,
    templateId: overrides?.templateId ?? null,
    resultId: overrides?.resultId ?? null,
    analysisId: overrides?.analysisId ?? null,
  };
}

export function normalizeForgeSpan(raw: Partial<ForgeSpan> | null | undefined): ForgeSpan {
  return {
    blockId: raw?.blockId ?? "",
    start: typeof raw?.start === "number" ? raw.start : 0,
    end: typeof raw?.end === "number" ? raw.end : 0,
    quote: raw?.quote ?? "",
    kind: raw?.kind ?? "lock",
    comment: raw?.comment ?? "",
  };
}

export function normalizeForgeSource(raw: Partial<ForgeSource> | null | undefined): ForgeSource {
  return {
    styleId: raw?.styleId ?? "",
    revision: typeof raw?.revision === "number" ? raw.revision : 0,
    versionId: raw?.versionId ?? null,
    candidateId: raw?.candidateId ?? null,
    blockIds: Array.isArray(raw?.blockIds) ? raw.blockIds : null,
    kind: raw?.kind ?? "style",
    name: raw?.name ?? "",
    text: raw?.text ?? "",
    materialId: raw?.materialId ?? null,
    jobId: raw?.jobId ?? null,
    ranges: Array.isArray(raw?.ranges) ? raw.ranges.map(normalizeForgeSpan) : [],
    stepId: raw?.stepId ?? null,
  };
}

export function normalizeForgeChoice(raw: Partial<ForgeChoice> | null | undefined): ForgeChoice {
  return {
    id: raw?.id ?? "",
    choice: raw?.choice ?? "",
    comment: raw?.comment ?? "",
    stepId: raw?.stepId ?? null,
  };
}

export function normalizeForgeDraft(raw: Partial<ForgeDraft> | null | undefined): ForgeDraft {
  return {
    schemaVersion: typeof raw?.schemaVersion === "number" ? raw.schemaVersion : 1,
    title: raw?.title ?? "",
    intent: raw?.intent ?? "",
    direction: raw?.direction ?? "",
    keep: raw?.keep ?? "",
    feedback: raw?.feedback ?? "",
    sources: Array.isArray(raw?.sources) ? raw.sources.map(normalizeForgeSource) : [],
    choices: Array.isArray(raw?.choices) ? raw.choices.map(normalizeForgeChoice) : [],
    marks: Array.isArray(raw?.marks) ? raw.marks.map(normalizeForgeSpan) : [],
    tasks: Array.isArray(raw?.tasks) ? raw.tasks : [],
    model: raw?.model ?? null,
    writer: raw?.writer ?? null,
    reviewer: raw?.reviewer ?? null,
    identity: raw?.identity ?? DEFAULT_FORGE_IDENTITY,
    assistantId: raw?.assistantId ?? null,
    templateId: raw?.templateId ?? null,
    resultId: raw?.resultId ?? null,
    analysisId: raw?.analysisId ?? null,
  };
}

export function normalizeForgeStyle(raw: Partial<ForgeStyle> | null | undefined): ForgeStyle | null {
  if (!raw) return null;
  return {
    name: raw.name ?? "",
    blocks: Array.isArray(raw.blocks) ? raw.blocks : [],
    template: raw.template ?? null,
    format: raw.format ? normalizeOutputFormat(raw.format) : DEFAULT_OUTPUT_FORMAT,
    styleId: raw.styleId ?? null,
    versionId: raw.versionId ?? null,
    revision: typeof raw.revision === "number" ? raw.revision : 0,
    rendered: raw.rendered ?? "",
  };
}

export function normalizeForgeEvidence(raw: Partial<ForgeEvidence> | null | undefined): ForgeEvidence {
  return {
    source: typeof raw?.source === "number" ? raw.source : 1,
    blockId: raw?.blockId ?? "",
    quote: raw?.quote ?? "",
    start: typeof raw?.start === "number" ? raw.start : -1,
    end: typeof raw?.end === "number" ? raw.end : -1,
    sample: raw?.sample ?? "",
    finding: raw?.finding ?? "",
    stepId: raw?.stepId ?? null,
  };
}

export function normalizeForgeItem(raw: Partial<ForgeItem> | null | undefined): ForgeItem {
  return {
    id: raw?.id ?? "",
    kind: raw?.kind ?? "",
    title: raw?.title ?? "",
    reason: raw?.reason ?? "",
    proposal: raw?.proposal ?? "",
    targets: Array.isArray(raw?.targets) ? raw.targets : [],
    evidence: Array.isArray(raw?.evidence) ? raw.evidence.map(normalizeForgeEvidence) : [],
    patches: Array.isArray(raw?.patches) ? raw.patches : [],
    details: raw?.details && typeof raw.details === "object" ? raw.details : {},
  };
}

export function normalizeForgeOutput(raw: Partial<ForgeOutput> | null | undefined): ForgeOutput | null {
  if (!raw) return null;
  return {
    text: raw.text ?? "",
    style: normalizeForgeStyle(raw.style),
    pieces: Array.isArray(raw.pieces)
      ? raw.pieces.map((p) => ({ id: p.id ?? "", text: p.text ?? "", trait: p.trait ?? "" }))
      : [],
    items: Array.isArray(raw.items) ? raw.items.map(normalizeForgeItem) : [],
    tasks: Array.isArray(raw.tasks) ? raw.tasks : [],
    partial: Boolean(raw.partial),
    usage: raw.usage ?? { state: "unknown" },
    receipt: raw.receipt ?? { status: "not_applicable" },
    finishReason: raw.finishReason ?? null,
    warnings: Array.isArray(raw.warnings) ? raw.warnings : [],
  };
}

export function normalizeForgeSummary(raw: Partial<ForgeSummary> | null | undefined): ForgeSummary {
  return {
    id: raw?.id ?? "",
    method: raw?.method ?? "heart",
    title: raw?.title ?? "",
    revision: typeof raw?.revision === "number" ? raw.revision : 0,
    seq: typeof raw?.seq === "number" ? raw.seq : 0,
    updatedAt: typeof raw?.updatedAt === "number" ? raw.updatedAt : 0,
    activeRunId: raw?.activeRunId ?? null,
    deletedAt: raw?.deletedAt ?? null,
  };
}

export function normalizeForgeLibrary(raw: Partial<ForgeLibrary> | null | undefined): ForgeLibrary {
  return {
    restoreGeneration: typeof raw?.restoreGeneration === "string" ? raw.restoreGeneration : "",
    sessions: Array.isArray(raw?.sessions) ? raw.sessions.map(normalizeForgeSummary) : [],
    nextCursor: raw?.nextCursor ?? null,
  };
}

export function normalizeForgeStep(raw: Partial<ForgeStep> | null | undefined): ForgeStep {
  return {
    id: raw?.id ?? "",
    runId: raw?.runId ?? "",
    unitKey: raw?.unitKey ?? "",
    attempt: typeof raw?.attempt === "number" ? raw.attempt : 1,
    kind: raw?.kind ?? "",
    status: raw?.status ?? "queued",
    baseRevision: typeof raw?.baseRevision === "number" ? raw.baseRevision : 0,
    seq: typeof raw?.seq === "number" ? raw.seq : 0,
    errorCode: raw?.errorCode ?? null,
    taskId: raw?.taskId ?? null,
    source: typeof raw?.source === "number" ? raw.source : null,
    parentId: raw?.parentId ?? null,
    model: raw?.model ?? null,
    output: normalizeForgeOutput(raw?.output),
    original: normalizeForgeStyle(raw?.original),
    start: typeof raw?.start === "number" ? raw.start : 0,
    end: typeof raw?.end === "number" ? raw.end : 0,
    total: typeof raw?.total === "number" ? raw.total : 0,
  };
}

export function normalizeForgeSession(raw: Partial<ForgeSession> | null | undefined): ForgeSession {
  return {
    summary: normalizeForgeSummary(raw?.summary),
    restoreGeneration: typeof raw?.restoreGeneration === "string" ? raw.restoreGeneration : "",
    draft: normalizeForgeDraft(raw?.draft),
    steps: Array.isArray(raw?.steps) ? raw.steps.map(normalizeForgeStep) : [],
  };
}

export function normalizeForgeReceipt(raw: Partial<ForgeReceipt> | null | undefined): ForgeReceipt {
  return {
    sessionId: raw?.sessionId ?? "",
    revision: typeof raw?.revision === "number" ? raw.revision : 0,
    seq: typeof raw?.seq === "number" ? raw.seq : 0,
    runId: raw?.runId ?? null,
    stepId: raw?.stepId ?? null,
    styleId: raw?.styleId ?? null,
    replayed: Boolean(raw?.replayed),
  };
}

export function normalizeForgePreview(raw: Partial<ForgePreview> | null | undefined): ForgePreview {
  return {
    previewHash: raw?.previewHash ?? "",
    count: typeof raw?.count === "number" ? raw.count : 0,
    reusable: typeof raw?.reusable === "number" ? raw.reusable : 0,
    requests: Array.isArray(raw?.requests) ? raw.requests : [],
    models: Array.isArray(raw?.models) ? raw.models : [],
    pending: Array.isArray(raw?.pending) ? raw.pending : [],
  };
}

export function hasMeaningfulForgeDraft(draft: ForgeDraft): boolean {
  if (draft.title.trim().length > 0) return true;
  if (draft.intent.trim().length > 0) return true;
  if (draft.direction.trim().length > 0) return true;
  if (draft.keep.trim().length > 0) return true;
  if (draft.feedback.trim().length > 0) return true;
  if (draft.sources.length > 0) return true;
  if (draft.choices.length > 0) return true;
  if (draft.marks.length > 0) return true;
  if (draft.tasks.length > 0) return true;
  return false;
}

// ---- Query keys ----

export const FORGE_QUERY_KEYS = {
  all: ["distill", "forge"] as const,
  library: (method?: string | null, deleted = false) =>
    ["distill", "forge", "library", method ?? "", deleted ? "trash" : "live"] as const,
  session: (id: string) => ["distill", "forge", "session", id] as const,
  steps: (id: string) => ["distill", "forge", "steps", id] as const,
  step: (id: string, stepId: string) => ["distill", "forge", "step", id, stepId] as const,
  publicTasks: () => ["distill", "forge", "public-tasks"] as const,
};

// ---- Status, monotonic merge & conflict helpers ----

export function isForgeStepActive(status: string | null | undefined): boolean {
  const normalized = (status ?? "").toLowerCase();
  return normalized === "queued" || normalized === "running";
}

export function isForgeStepRetryable(status: string | null | undefined): boolean {
  const normalized = (status ?? "").toLowerCase();
  return (
    normalized === "failed" ||
    normalized === "stopped" ||
    normalized === "partial" ||
    normalized === "unconfirmed"
  );
}

export function isForgeSessionRunning(
  session: ForgeSession | null | undefined,
  steps?: readonly ForgeStep[],
): boolean {
  if (!session) return false;
  if (session.summary.activeRunId) return true;
  const list = steps ?? session.steps;
  return list.some((s) => isForgeStepActive(s.status));
}

export function isStepContentLoaded(step: ForgeStep | null | undefined): boolean {
  if (!step) return false;
  if (step.output != null || step.original != null) {
    if (step.total > 0 && step.end < step.total) return false;
    return true;
  }
  return false;
}

/**
 * Merges incoming step summaries or full steps into an existing ordered list:
 * - Preserves creation order for existing IDs, appends new steps in incoming order.
 * - Rejects stale lower-`seq` updates for the same step ID.
 * - Keeps previously hydrated `output`/`original` if incoming is a lightweight index entry with the same `seq`.
 */
export function mergeForgeStepsMonotonic(
  existing: readonly ForgeStep[],
  incoming: readonly ForgeStep[],
): ForgeStep[] {
  if (incoming.length === 0) return existing.slice();
  const byId = new Map<string, ForgeStep>();
  const order: string[] = [];

  for (const step of existing) {
    byId.set(step.id, step);
    order.push(step.id);
  }

  for (const next of incoming) {
    const prev = byId.get(next.id);
    if (!prev) {
      byId.set(next.id, next);
      order.push(next.id);
      continue;
    }
    if (next.seq < prev.seq) {
      continue;
    }
    if (next.seq === prev.seq) {
      const keepOutput = next.output ?? prev.output ?? null;
      const keepOriginal = next.original ?? prev.original ?? null;
      const keepEnd = next.output != null ? next.end : prev.end;
      const keepTotal = next.output != null ? next.total : prev.total;
      const keepStart = next.output != null ? next.start : prev.start;
      byId.set(next.id, {
        ...prev,
        ...next,
        output: keepOutput,
        original: keepOriginal,
        start: keepStart,
        end: keepEnd,
        total: keepTotal,
      });
      continue;
    }
    // Newer seq supersedes previous index; keep output only if the incoming payload includes it
    // (otherwise caller will re-hydrate changed steps).
    byId.set(next.id, next);
  }

  return order.map((id) => byId.get(id)!);
}

/**
 * Monotonic merge of `ForgeSession` snapshots by `(summary.seq, summary.revision)`.
 * Preserves already-hydrated step payloads for unchanged step `seq`s.
 */
export function acceptMonotonicForgeSession(
  current: ForgeSession | null | undefined,
  incoming: ForgeSession,
): ForgeSession {
  if (!current || current.summary.id !== incoming.summary.id) {
    return incoming;
  }
  if (current.restoreGeneration !== incoming.restoreGeneration) {
    // Database restore generation changed (including "" -> uuid): accept the server's fresh snapshot unconditionally.
    return incoming;
  }
  if (incoming.summary.seq < current.summary.seq && incoming.summary.revision < current.summary.revision) {
    return current;
  }
  const mergedSteps = mergeForgeStepsMonotonic(current.steps, incoming.steps);
  if (incoming.summary.seq < current.summary.seq) {
    return { ...current, steps: mergedSteps };
  }
  return {
    ...incoming,
    steps: mergedSteps,
  };
}

// ---- Error codes & localization ----

const KNOWN_FORGE_ERROR_CODES = new Set([
  "session_not_found",
  "forge_session_not_found",
  "step_not_found",
  "forge_step_not_found",
  "run_not_found",
  "forge_run_not_found",
  "forge_run_not_retryable",
  "operation_not_found",
  "revision_conflict",
  "session_revision_conflict",
  "forge_revision_conflict",
  "target_revision_conflict",
  "style_revision_conflict",
  "candidate_revision_conflict",
  "restore_generation_changed",
  "operation_conflict",
  "session_busy",
  "forge_session_busy",
  "run_active",
  "preview_expired",
  "forge_preview_expired",
  "forge_pending_decisions",
  "analysis_stale",
  "forge_analysis_stale",
  "forge_analysis_required",
  "forge_analysis_not_ready",
  "analysis_not_found",
  "analysis_missing",
  "diagnose_missing",
  "unresolved_conflicts",
  "unresolved_major_issues",
  "unconfirmed_result",
  "unconfirmed_steps",
  "empty_draft",
  "forge_empty_draft",
  "empty_input",
  "empty_source",
  "empty_selection",
  "empty_direction",
  "empty_transfer_selection",
  "forge_empty_input",
  "forge_empty_intent",
  "forge_empty_feedback",
  "forge_empty_request",
  "forge_empty_selection",
  "forge_empty_edits",
  "forge_empty_name",
  "forge_empty_style",
  "forge_empty_tasks",
  "forge_empty_transfer",
  "invalid_method",
  "forge_invalid_method",
  "unsupported_method",
  "forge_unsupported_method",
  "invalid_action",
  "forge_invalid_action",
  "unsupported_action",
  "invalid_action_for_method",
  "forge_unsupported_action",
  "invalid_source",
  "forge_invalid_source",
  "forge_invalid_source_kind",
  "forge_insufficient_sources",
  "source_mismatch",
  "invalid_range",
  "forge_invalid_range",
  "forge_range_mismatch",
  "forge_range_unauthorized",
  "forge_span_mismatch",
  "ranges_need_review",
  "invalid_choice",
  "forge_invalid_choice",
  "forge_choice_not_found",
  "forge_duplicate_choice",
  "invalid_selection",
  "invalid_target",
  "forge_missing_target",
  "forge_missing_draft",
  "forge_missing_step",
  "forge_missing_run_id",
  "forge_nothing_to_run",
  "forge_no_writes_to_diagnose",
  "forge_invalid_block",
  "forge_invalid_item_id",
  "forge_invalid_tasks",
  "forge_invalid_task_id",
  "forge_invalid_step_ids",
  "forge_invalid_target_method",
  "forge_invalid_verb",
  "forge_invalid_cursor",
  "style_not_found",
  "forge_version_not_found",
  "forge_block_not_found",
  "forge_block_not_authorized",
  "forge_candidate_missing",
  "forge_candidate_not_found",
  "candidate_not_found",
  "forge_material_not_found",
  "forge_material_style_mismatch",
  "forge_job_source_not_found",
  "forge_job_style_mismatch",
  "job_not_found",
  "source_missing",
  "source_unavailable",
  "primary_style_required",
  "forge_style_required",
  "blend_needs_materials",
  "compare_needs_two_sources",
  "forge_compare_need_two",
  "no_prose_source",
  "forge_missing_prose",
  "forge_prose_required",
  "no_completed_writes",
  "forge_no_completed_writes",
  "forge_incomplete_writes",
  "no_model",
  "model_unavailable",
  "auth_error",
  "spend_limit_reached",
  "cli_auth_required",
  "cli_env_unbound",
  "siwc_phone_chat_only",
  "process_interrupted",
  "stopped_by_user",
  "parse_failed",
  "lock_conflict",
  "lock_delete_conflict",
  "lock_out_of_sync",
  "lock_range_boundary_conflict",
  "mutually_exclusive_locks",
  "forge_invalid_lock",
  "forge_invalid_mark",
  "all_locked",
  "forge_all_blocks_locked",
  "approved_targets_locked",
  "empty_approval",
  "no_approved_items",
  "forge_invalid_approval",
  "no_tasks",
  "no_target_blocks",
  "step_not_retryable",
  "forge_step_not_retryable",
  "forge_step_not_ready",
  "forge_step_superseded",
  "forge_step_has_no_original",
  "forge_step_has_no_style",
  "run_not_active",
  "invalid_patch_range",
  "overlapping_patches",
  "patch_baseline_mismatch",
  "invalid_transfer_step",
  "forge_invalid_transfer_step",
  "transfer_no_source_content",
  "trial_assistant_missing",
  "trial_empty_feedback",
  "trial_invalid_question",
  "trial_model_changed",
  "forge_invalid_message_role",
  "forge_error",
]);

export function extractForgeErrorCode(error: unknown): string | null {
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
  if (raw && KNOWN_FORGE_ERROR_CODES.has(raw)) {
    return raw;
  }
  return null;
}

export function isForgeRevisionConflictError(error: unknown): boolean {
  const code = extractForgeErrorCode(error);
  if (
    code === "revision_conflict" ||
    code === "session_revision_conflict" ||
    code === "forge_revision_conflict"
  ) {
    return true;
  }
  if (error instanceof ApiError && error.code === 409 && !code) return true;
  return false;
}

export function isForgeRestoreGenerationError(error: unknown): boolean {
  return extractForgeErrorCode(error) === "restore_generation_changed";
}

export function isForgeUnconfirmedError(error: unknown): boolean {
  const code = extractForgeErrorCode(error);
  return code === "unconfirmed_result" || code === "unconfirmed_steps";
}

export function isForgeSessionNotFoundError(error: unknown): boolean {
  const code = extractForgeErrorCode(error);
  return code === "session_not_found" || code === "forge_session_not_found";
}

export function isForgeUnsupportedError(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    (error.code === 404 || error.code === 405 || error.code === 501) &&
    !extractForgeErrorCode(error)
  );
}

export function isNetworkTransportError(error: unknown): boolean {
  if (error instanceof ApiError) return false;
  if (error instanceof Error && error.name === "AbortError") return false;
  return error != null;
}

export function formatForgeErrorCode(
  code: string | null | undefined,
  t: TFunction<"distillForge">,
): string | null {
  const normalized = (code ?? "").trim().toLowerCase();
  if (!normalized) return null;
  if (KNOWN_FORGE_ERROR_CODES.has(normalized)) {
    const translated = t(`errors.${normalized}`, { defaultValue: "" });
    if (translated) return translated;
  }
  return code ?? null;
}

export function formatForgeError(
  error: unknown,
  t: TFunction<"distillForge">,
  fallback?: string,
): string {
  const code = extractForgeErrorCode(error);
  if (code) {
    const translated = formatForgeErrorCode(code, t);
    if (translated) return translated;
  }
  return extractErrorMessage(error, fallback ?? t("errors.generic"));
}

// ---- Local surface memory & uncommitted draft anti-loss storage ----

const LAST_SURFACE_KEY = "rikkihub:distill:last-surface";
const GRID_COLLAPSED_KEY = "rikkihub:distill:grid-collapsed";

export type RememberedDistillSurface =
  | { view: "forge"; method: ForgeMethod; sessionId?: string | null }
  | { view: "library" };

export function readLastDistillSurface(): RememberedDistillSurface | null {
  if (typeof window === "undefined") return null;
  try {
    const raw = window.localStorage.getItem(LAST_SURFACE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<RememberedDistillSurface>;
    if (parsed.view === "library") return { view: "library" };
    if (parsed.view === "forge" && isForgeMethod(parsed.method)) {
      return {
        view: "forge",
        method: parsed.method,
        sessionId: typeof parsed.sessionId === "string" && parsed.sessionId ? parsed.sessionId : null,
      };
    }
    return null;
  } catch {
    return null;
  }
}

export function writeLastDistillSurface(surface: RememberedDistillSurface): void {
  if (typeof window === "undefined") return;
  try {
    window.localStorage.setItem(LAST_SURFACE_KEY, JSON.stringify(surface));
  } catch {
    // Storage unavailable; keep operating in memory.
  }
}

export function readGridCollapsed(): boolean {
  if (typeof window === "undefined") return false;
  try {
    return window.localStorage.getItem(GRID_COLLAPSED_KEY) === "1";
  } catch {
    return false;
  }
}

export function writeGridCollapsed(collapsed: boolean): void {
  if (typeof window === "undefined") return;
  try {
    window.localStorage.setItem(GRID_COLLAPSED_KEY, collapsed ? "1" : "0");
  } catch {
    // Storage unavailable.
  }
}

export interface PersistedForgeDraftOp {
  operationId: string;
  restoreGeneration: string;
  baseRevision: number;
  draftUpdatedAt: number;
}

export interface PersistedForgeDraft {
  draft: ForgeDraft;
  baseRevision: number;
  updatedAt: number;
  /** Bound server restoreGeneration ("" is valid initial generation; null means unknown). */
  restoreGeneration?: string | null;
  pendingOp?: PersistedForgeDraftOp | null;
}

export interface PersistedForgeLostOp {
  sessionId: string | null;
  method: ForgeMethod;
  verb: string;
  cmd: ForgeCommand;
  runId: string | null;
  createdAt: number;
}

function forgeDraftStorageKey(method: string, sessionId: string | null): string {
  return sessionId ? `distill:forge:draft:s:${sessionId}` : `distill:forge:draft:m:${method}`;
}

function forgeLostOpStorageKey(method: string, sessionId: string | null): string {
  return sessionId ? `distill:forge:lost-op:s:${sessionId}` : `distill:forge:lost-op:m:${method}`;
}

export function readLocalForgeDraft(
  method: string,
  sessionId: string | null,
): PersistedForgeDraft | null {
  const raw = getPanelDraft<PersistedForgeDraft>(forgeDraftStorageKey(method, sessionId), {
    persist: true,
  });
  if (!raw || typeof raw !== "object" || !raw.draft) return null;
  const rawPending = raw.pendingOp;
  const pendingOp: PersistedForgeDraftOp | null =
    rawPending &&
    typeof rawPending === "object" &&
    typeof rawPending.operationId === "string" &&
    rawPending.operationId.length > 0 &&
    typeof rawPending.restoreGeneration === "string" &&
    typeof rawPending.baseRevision === "number" &&
    typeof rawPending.draftUpdatedAt === "number"
      ? {
          operationId: rawPending.operationId,
          restoreGeneration: rawPending.restoreGeneration,
          baseRevision: rawPending.baseRevision,
          draftUpdatedAt: rawPending.draftUpdatedAt,
        }
      : null;
  return {
    draft: normalizeForgeDraft(raw.draft),
    baseRevision: typeof raw.baseRevision === "number" ? raw.baseRevision : 0,
    updatedAt: typeof raw.updatedAt === "number" ? raw.updatedAt : Date.now(),
    restoreGeneration: typeof raw.restoreGeneration === "string" ? raw.restoreGeneration : null,
    pendingOp,
  };
}

export function writeLocalForgeDraft(
  method: string,
  sessionId: string | null,
  record: PersistedForgeDraft | undefined,
): void {
  setPanelDraft<PersistedForgeDraft | undefined>(forgeDraftStorageKey(method, sessionId), record, {
    persist: true,
    expectedSession: panelSession(),
  });
}

export function readLocalForgeLostOp(
  method: string,
  sessionId: string | null,
): PersistedForgeLostOp | null {
  const raw = getPanelDraft<PersistedForgeLostOp>(forgeLostOpStorageKey(method, sessionId), {
    persist: true,
  });
  if (
    !raw ||
    typeof raw !== "object" ||
    !isForgeMethod(raw.method) ||
    typeof raw.verb !== "string" ||
    !raw.verb ||
    !raw.cmd ||
    typeof raw.cmd !== "object" ||
    typeof raw.cmd.operationId !== "string" ||
    !raw.cmd.operationId ||
    typeof raw.cmd.restoreGeneration !== "string"
  ) {
    return null;
  }
  return {
    sessionId: typeof raw.sessionId === "string" && raw.sessionId ? raw.sessionId : null,
    method: raw.method,
    verb: raw.verb,
    cmd: {
      ...raw.cmd,
      draft: raw.cmd.draft ? normalizeForgeDraft(raw.cmd.draft) : raw.cmd.draft,
    },
    runId: typeof raw.runId === "string" && raw.runId ? raw.runId : null,
    createdAt: typeof raw.createdAt === "number" ? raw.createdAt : Date.now(),
  };
}

export function writeLocalForgeLostOp(
  method: string,
  sessionId: string | null,
  record: PersistedForgeLostOp | undefined,
): void {
  setPanelDraft<PersistedForgeLostOp | undefined>(forgeLostOpStorageKey(method, sessionId), record, {
    persist: true,
    expectedSession: panelSession(),
  });
}

// ---- API Client (all writes retry: 0, dynamic IDs encodeURIComponent) ----

const STEP_CHUNK_SIZE = 65_536;
const MAX_STEP_CHUNKS = 64;

const LONG_MUTATION_VERBS = new Set([
  "runs",
  "retry",
  "materials",
  "save-style",
  "transfer",
]);

function buildCommandBody(cmd: ForgeCommand): ForgeCommand {
  return {
    ...cmd,
    operationId: cmd.operationId || createDistillOperationId(),
    restoreGeneration: cmd.restoreGeneration ?? "",
  };
}

export const forgeApi = {
  async library(
    params?: { method?: string | null; cursor?: string | null; deleted?: boolean },
    options?: Options,
  ): Promise<ForgeLibrary> {
    const search = new URLSearchParams();
    if (params?.method) search.set("method", params.method);
    if (params?.cursor) search.set("cursor", params.cursor);
    if (params?.deleted) search.set("deleted", "true");
    const qs = search.toString();
    const raw = await api.get<ForgeLibrary>(
      qs ? `distill/sessions?${qs}` : "distill/sessions",
      { cache: "no-store", ...options },
    );
    return normalizeForgeLibrary(raw);
  },

  async get(id: string, options?: Options): Promise<ForgeSession> {
    const raw = await api.get<ForgeSession>(`distill/sessions/${encodeURIComponent(id)}`, {
      cache: "no-store",
      ...options,
    });
    return normalizeForgeSession(raw);
  },

  async steps(id: string, afterSeq = 0, options?: Options): Promise<ForgeStep[]> {
    const search = new URLSearchParams();
    if (afterSeq > 0) search.set("afterSeq", String(afterSeq));
    const qs = search.toString();
    const raw = await api.get<ForgeStep[]>(
      `distill/sessions/${encodeURIComponent(id)}/steps${qs ? `?${qs}` : ""}`,
      { cache: "no-store", ...options },
    );
    return Array.isArray(raw) ? raw.map(normalizeForgeStep) : [];
  },

  async step(
    id: string,
    stepId: string,
    range?: { start?: number; end?: number },
    options?: Options,
  ): Promise<ForgeStep> {
    const start = range?.start ?? 0;
    const end = range?.end ?? STEP_CHUNK_SIZE;
    const search = new URLSearchParams({
      start: String(start),
      end: String(end),
    });
    const raw = await api.get<ForgeStep>(
      `distill/sessions/${encodeURIComponent(id)}/steps/${encodeURIComponent(stepId)}?${search.toString()}`,
      { cache: "no-store", ...options },
    );
    return normalizeForgeStep(raw);
  },

  async loadFullStep(id: string, stepId: string, options?: Options): Promise<ForgeStep> {
    const first = await forgeApi.step(id, stepId, { start: 0, end: STEP_CHUNK_SIZE }, options);
    if (!first.output || first.total <= 0 || first.end >= first.total) {
      return first;
    }
    let fullText = first.output.text;
    let cursor = first.end;
    let chunks = 1;
    let latest = first;
    while (cursor < latest.total && chunks < MAX_STEP_CHUNKS) {
      const nextEnd = Math.min(latest.total, cursor + STEP_CHUNK_SIZE);
      const page = await forgeApi.step(id, stepId, { start: cursor, end: nextEnd }, options);
      const chunkText = page.output?.text ?? "";
      fullText += chunkText;
      latest = page;
      if (page.end <= cursor) break;
      cursor = page.end;
      chunks += 1;
    }
    return {
      ...first,
      output: {
        ...first.output,
        text: fullText,
      },
      start: 0,
      end: cursor,
      total: latest.total,
    };
  },

  async operation(
    operationId: string,
    restoreGeneration?: string | null,
    options?: Options,
  ): Promise<ForgeReceipt | null> {
    const qs =
      typeof restoreGeneration === "string"
        ? `?restoreGeneration=${encodeURIComponent(restoreGeneration)}`
        : "";
    try {
      const raw = await api.get<ForgeReceipt | null>(
        `distill/sessions/operations/${encodeURIComponent(operationId)}${qs}`,
        { cache: "no-store", ...options },
      );
      if (!raw || typeof raw !== "object" || !raw.sessionId) return null;
      return normalizeForgeReceipt(raw);
    } catch (err) {
      if (err instanceof ApiError && err.code === 404) {
        return null;
      }
      throw err;
    }
  },

  async preview(id: string, cmd: ForgeCommand, options?: Options): Promise<ForgePreview> {
    const raw = await api.post<ForgePreview>(
      `distill/sessions/${encodeURIComponent(id)}/preview`,
      buildCommandBody(cmd),
      { ...NO_RETRY_NO_TIMEOUT, ...options },
    );
    return normalizeForgePreview(raw);
  },

  async create(cmd: ForgeCommand, options?: Options): Promise<ForgeReceipt> {
    const raw = await api.post<ForgeReceipt>("distill/sessions", buildCommandBody(cmd), {
      ...NO_RETRY,
      ...options,
    });
    return normalizeForgeReceipt(raw);
  },

  async mutate(
    id: string | null,
    verb: string,
    cmd: ForgeCommand,
    runId?: string | null,
    options?: Options,
  ): Promise<ForgeReceipt> {
    const body = buildCommandBody(cmd);
    const requestOpts = LONG_MUTATION_VERBS.has(verb)
      ? { ...NO_RETRY_NO_TIMEOUT, ...options }
      : { ...NO_RETRY, ...options };

    if (verb === "create") {
      const raw = await api.post<ForgeReceipt>("distill/sessions", body, requestOpts);
      return normalizeForgeReceipt(raw);
    }

    if (!id) {
      throw new ApiError("Missing session id", 400, "session_not_found");
    }

    if (verb === "stop" || verb === "retry") {
      if (!runId) {
        throw new ApiError("Missing run id", 400, "run_not_found");
      }
      const raw = await api.post<ForgeReceipt>(
        `distill/sessions/${encodeURIComponent(id)}/runs/${encodeURIComponent(runId)}/${verb}`,
        body,
        requestOpts,
      );
      return normalizeForgeReceipt(raw);
    }

    const raw = await api.post<ForgeReceipt>(
      `distill/sessions/${encodeURIComponent(id)}/${encodeURIComponent(verb)}`,
      body,
      requestOpts,
    );
    return normalizeForgeReceipt(raw);
  },

  async publicTasks(options?: Options): Promise<DistillTrialTask[]> {
    const raw = await api.get<DistillTrialTask[]>("distill/sessions/tasks", {
      cache: "no-store",
      ...options,
    });
    return Array.isArray(raw) ? raw : [];
  },
};
