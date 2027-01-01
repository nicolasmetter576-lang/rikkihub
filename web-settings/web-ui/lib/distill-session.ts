import type { TFunction } from "i18next";
import type { Options } from "ky";
import i18n from "~/i18n";
import { getPanelDraft, panelSession, setPanelDraft } from "~/hooks/use-panel-draft";
import { extractErrorMessage } from "~/lib/error";
import api, {
  ApiError,
  onWebAuthRequired,
  WEB_LOGOUT_EVENT,
  WEB_SESSION_CHANGED_EVENT,
} from "~/services/api";
import { createDistillOperationId } from "@overlay/lib/distill";
import { createId } from "@overlay/lib/id";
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
  suggestedName?: string | null;
}

export interface ForgeAssessment {
  readableBlockIds: string[];
  missingBlockIds: string[];
  unchangedItemIds: string[];
  usableItemIds: string[];
  canSave: boolean;
  canUseStyle: boolean;
  canUseAnalysis: boolean;
  canConcludeEmpty: boolean;
  incomplete: boolean;
  reason?: string | null;
}

export interface ForgeMethodStatus {
  runningMethods: string[];
  attentionMethods: string[];
  sessionStatus: Record<string, string>;
}

export interface ForgeLiveTail {
  runId: string;
  stepId: string;
  attempt: number;
  total: number;
  text: string;
}

export interface ForgeProjectionRequest {
  command: ForgeCommand;
  selectedIds?: string[] | null;
  editSeq?: number;
  expectedDigest?: string | null;
}

export interface ForgeProjection {
  style: ForgeStyle;
  digest: string;
  editSeq: number;
}

export interface ForgeFreshness {
  fresh: boolean;
  reason?: string | null;
  blockId?: string | null;
  taskId?: string | null;
}

export interface ForgeClientContext {
  storageScopeId: string;
  restoreGeneration: string;
  capabilities: string[];
}

export interface ForgeErrorText {
  title: string;
  reason: string;
  actionLabel: string;
  action: string;
}

export interface ForgeDictionary {
  version: number;
  allowed: Record<string, string[]>;
  labels: Record<string, string>;
  values: Record<string, string>;
  warnings: Record<string, string>;
  errors: Record<string, ForgeErrorText>;
}

export interface ForgeAnchor {
  sectionId: string;
  blockId?: string | null;
  offset: number;
}

export interface ForgeWorkCopy {
  editsByBlock: Record<string, string>;
  editBases: Record<string, string>;
  saveName?: string | null;
  selectedIds: string[] | null;
  originalFormat: boolean;
  approvedIds: string[];
  retestTaskIds: string[] | null;
  transferIds: string[];
  pendingComment: string;
  selectedStepId?: string | null;
  activeTab: number;
  anchor: ForgeAnchor;
  emptySourceIndexes: number[];
  editSeq: number;
  savedStyleId?: string | null;
  savedDigest?: string | null;
  conflictBlockIds: string[];
}

export interface ForgeWorkBindings {
  inspectStep: (stepId: string) => void;
  work: ForgeWorkCopy;
  workFor: (stepId: string | null) => ForgeWorkCopy;
  updateWork: (stepId: string | null, change: (work: ForgeWorkCopy) => ForgeWorkCopy) => void;
  projection: ForgeProjection | null;
  projecting: boolean;
  requestProjection: (stepId: string) => void;
  missingTarget: { sectionId: string; itemId?: string | null } | null;
  consumeTarget: () => void;
  onAnchor: (anchor: ForgeAnchor) => void;
  freshness: ForgeFreshness | null;
  dictionary: ForgeDictionary | null;
}

export interface ForgeWorkUiProps {
  ui: ForgeWorkBindings;
}

export interface ForgeApiAdditions {
  clientContext(options?: Options): Promise<ForgeClientContext>;
  methodStatus(options?: Options): Promise<ForgeMethodStatus>;
  presentation(lang: string, options?: Options): Promise<ForgeDictionary>;
  steps(id: string, afterSeq?: number, options?: Options, includeRunning?: boolean): Promise<ForgeStep[]>;
  liveTail(
    id: string,
    runId: string,
    stepId: string,
    generation: string,
    options?: Options,
  ): Promise<ForgeLiveTail>;
  projectResult(id: string, request: ForgeProjectionRequest, options?: Options): Promise<ForgeProjection>;
  saveVisible(id: string, request: ForgeProjectionRequest, options?: Options): Promise<ForgeReceipt>;
  analysisFreshness(id: string, cmd: ForgeCommand, options?: Options): Promise<ForgeFreshness>;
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
  proseStepIds?: string[];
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
  assessment?: ForgeAssessment | null;
  errorHttpStatus?: number | null;
  canRetryNonStream?: boolean;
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

export function createEmptyForgeAnchor(overrides?: Partial<ForgeAnchor>): ForgeAnchor {
  return {
    sectionId: overrides?.sectionId ?? "input",
    blockId: overrides?.blockId ?? null,
    offset: typeof overrides?.offset === "number" ? overrides.offset : 0,
  };
}

export function createEmptyForgeWorkCopy(overrides?: Partial<ForgeWorkCopy>): ForgeWorkCopy {
  return {
    editsByBlock: overrides?.editsByBlock ? { ...overrides.editsByBlock } : {},
    editBases: overrides?.editBases ? { ...overrides.editBases } : {},
    saveName: overrides?.saveName ?? null,
    selectedIds:
      overrides?.selectedIds === undefined
        ? null
        : overrides.selectedIds === null
          ? null
          : [...overrides.selectedIds],
    originalFormat: Boolean(overrides?.originalFormat),
    approvedIds: overrides?.approvedIds ? [...overrides.approvedIds] : [],
    retestTaskIds:
      overrides?.retestTaskIds === undefined
        ? null
        : overrides.retestTaskIds === null
          ? null
          : [...overrides.retestTaskIds],
    transferIds: overrides?.transferIds ? [...overrides.transferIds] : [],
    pendingComment: overrides?.pendingComment ?? "",
    selectedStepId: overrides?.selectedStepId ?? null,
    activeTab: typeof overrides?.activeTab === "number" ? overrides.activeTab : 0,
    anchor: createEmptyForgeAnchor(overrides?.anchor),
    emptySourceIndexes: overrides?.emptySourceIndexes ? [...overrides.emptySourceIndexes] : [],
    editSeq: typeof overrides?.editSeq === "number" ? overrides.editSeq : 0,
    savedStyleId: overrides?.savedStyleId ?? null,
    savedDigest: overrides?.savedDigest ?? null,
    conflictBlockIds: overrides?.conflictBlockIds ? [...overrides.conflictBlockIds] : [],
  };
}

export function normalizeForgeWorkCopy(
  raw: Partial<ForgeWorkCopy> | null | undefined,
): ForgeWorkCopy {
  if (!raw || typeof raw !== "object") return createEmptyForgeWorkCopy();
  const strRecord = (v: unknown): Record<string, string> => {
    if (!v || typeof v !== "object") return {};
    const out: Record<string, string> = {};
    for (const [k, val] of Object.entries(v as Record<string, unknown>)) {
      if (typeof val === "string") out[k] = val;
    }
    return out;
  };
  const strArray = (v: unknown): string[] =>
    Array.isArray(v) ? v.filter((x): x is string => typeof x === "string") : [];
  const numArray = (v: unknown): number[] =>
    Array.isArray(v) ? v.filter((x): x is number => typeof x === "number" && Number.isFinite(x)) : [];

  return {
    editsByBlock: strRecord(raw.editsByBlock),
    editBases: strRecord(raw.editBases),
    saveName: typeof raw.saveName === "string" ? raw.saveName : null,
    selectedIds: raw.selectedIds === null ? null : Array.isArray(raw.selectedIds) ? strArray(raw.selectedIds) : null,
    originalFormat: Boolean(raw.originalFormat),
    approvedIds: strArray(raw.approvedIds),
    retestTaskIds:
      raw.retestTaskIds === null
        ? null
        : Array.isArray(raw.retestTaskIds)
          ? strArray(raw.retestTaskIds)
          : null,
    transferIds: strArray(raw.transferIds),
    pendingComment: typeof raw.pendingComment === "string" ? raw.pendingComment : "",
    selectedStepId: typeof raw.selectedStepId === "string" ? raw.selectedStepId : null,
    activeTab: typeof raw.activeTab === "number" && Number.isFinite(raw.activeTab) ? raw.activeTab : 0,
    anchor: createEmptyForgeAnchor(raw.anchor),
    emptySourceIndexes: numArray(raw.emptySourceIndexes),
    editSeq: typeof raw.editSeq === "number" && Number.isFinite(raw.editSeq) ? raw.editSeq : 0,
    savedStyleId: typeof raw.savedStyleId === "string" ? raw.savedStyleId : null,
    savedDigest: typeof raw.savedDigest === "string" ? raw.savedDigest : null,
    conflictBlockIds: strArray(raw.conflictBlockIds),
  };
}

export function normalizeForgeAssessment(
  raw: Partial<ForgeAssessment> | null | undefined,
): ForgeAssessment | null {
  if (!raw || typeof raw !== "object") return null;
  const strList = (v: unknown): string[] =>
    Array.isArray(v) ? v.filter((x): x is string => typeof x === "string") : [];
  return {
    readableBlockIds: strList(raw.readableBlockIds),
    missingBlockIds: strList(raw.missingBlockIds),
    unchangedItemIds: strList(raw.unchangedItemIds),
    usableItemIds: strList(raw.usableItemIds),
    canSave: Boolean(raw.canSave),
    canUseStyle: Boolean(raw.canUseStyle),
    canUseAnalysis: Boolean(raw.canUseAnalysis),
    canConcludeEmpty: Boolean(raw.canConcludeEmpty),
    incomplete: Boolean(raw.incomplete),
    reason: typeof raw.reason === "string" ? raw.reason : null,
  };
}

export function normalizeForgeMethodStatus(
  raw: Partial<ForgeMethodStatus> | null | undefined,
): ForgeMethodStatus {
  const strList = (v: unknown): string[] =>
    Array.isArray(v) ? v.filter((x): x is string => typeof x === "string") : [];
  const sessionStatus: Record<string, string> = {};
  if (raw?.sessionStatus && typeof raw.sessionStatus === "object") {
    for (const [k, v] of Object.entries(raw.sessionStatus)) {
      if (typeof v === "string") sessionStatus[k] = v;
    }
  }
  return {
    runningMethods: strList(raw?.runningMethods),
    attentionMethods: strList(raw?.attentionMethods),
    sessionStatus,
  };
}

export function normalizeForgeLiveTail(
  raw: Partial<ForgeLiveTail> | null | undefined,
): ForgeLiveTail {
  return {
    runId: typeof raw?.runId === "string" ? raw.runId : "",
    stepId: typeof raw?.stepId === "string" ? raw.stepId : "",
    attempt: typeof raw?.attempt === "number" ? raw.attempt : 1,
    total: typeof raw?.total === "number" ? raw.total : 0,
    text: typeof raw?.text === "string" ? raw.text : "",
  };
}

export function normalizeForgeProjection(
  raw: Partial<ForgeProjection> | null | undefined,
): ForgeProjection {
  const style = normalizeForgeStyle(raw?.style) ?? {
    name: "",
    blocks: [],
    template: null,
    format: DEFAULT_OUTPUT_FORMAT,
    styleId: null,
    versionId: null,
    revision: 0,
    rendered: "",
  };
  return {
    style,
    digest: typeof raw?.digest === "string" ? raw.digest : "",
    editSeq: typeof raw?.editSeq === "number" ? raw.editSeq : 0,
  };
}

export function normalizeForgeFreshness(
  raw: Partial<ForgeFreshness> | null | undefined,
): ForgeFreshness {
  return {
    fresh: raw?.fresh !== false,
    reason: typeof raw?.reason === "string" ? raw.reason : null,
    blockId: typeof raw?.blockId === "string" ? raw.blockId : null,
    taskId: typeof raw?.taskId === "string" ? raw.taskId : null,
  };
}

export function normalizeForgeClientContext(
  raw: Partial<ForgeClientContext> | null | undefined,
): ForgeClientContext {
  return {
    storageScopeId: typeof raw?.storageScopeId === "string" ? raw.storageScopeId : "",
    restoreGeneration: typeof raw?.restoreGeneration === "string" ? raw.restoreGeneration : "",
    capabilities: Array.isArray(raw?.capabilities)
      ? raw.capabilities.filter((x): x is string => typeof x === "string")
      : [],
  };
}

export function normalizeForgeDictionary(
  raw: Partial<ForgeDictionary> | null | undefined,
): ForgeDictionary {
  const allowed: Record<string, string[]> = {};
  if (raw?.allowed && typeof raw.allowed === "object") {
    for (const [k, v] of Object.entries(raw.allowed)) {
      if (Array.isArray(v)) {
        allowed[k] = v.filter((x): x is string => typeof x === "string");
      }
    }
  }
  const strMap = (v: unknown): Record<string, string> => {
    const out: Record<string, string> = {};
    if (v && typeof v === "object") {
      for (const [k, val] of Object.entries(v as Record<string, unknown>)) {
        if (typeof val === "string") out[k] = val;
      }
    }
    return out;
  };
  const errors: Record<string, ForgeErrorText> = {};
  if (raw?.errors && typeof raw.errors === "object") {
    for (const [k, val] of Object.entries(raw.errors)) {
      if (val && typeof val === "object") {
        errors[k] = {
          title: typeof val.title === "string" ? val.title : "",
          reason: typeof val.reason === "string" ? val.reason : "",
          actionLabel: typeof val.actionLabel === "string" ? val.actionLabel : "",
          action: typeof val.action === "string" ? val.action : "",
        };
      }
    }
  }
  return {
    version: typeof raw?.version === "number" ? raw.version : 1,
    allowed,
    labels: strMap(raw?.labels),
    values: strMap(raw?.values),
    warnings: strMap(raw?.warnings),
    errors,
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
    suggestedName: typeof raw.suggestedName === "string" ? raw.suggestedName : null,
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
    proseStepIds: raw?.proseStepIds ?? [],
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
    assessment: normalizeForgeAssessment(raw?.assessment),
    errorHttpStatus: typeof raw?.errorHttpStatus === "number" ? raw.errorHttpStatus : null,
    canRetryNonStream: Boolean(raw?.canRetryNonStream),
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

export function hasFeedback(draft: ForgeDraft): boolean {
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

const BROKEN_OUTPUT_ERROR_CODES = new Set([
  "output_truncated",
  "output_incomplete",
  "input_partial",
  "input_zero",
  "content_filtered",
  "context_budget_exceeded",
  "forge_parse_failed",
  "parse_failed",
]);

const BENIGN_WARNING_CODES = new Set([
  "input_receipt_unverified",
  "cli_compacted",
  "no_changes",
  "missing_explanation",
]);

/**
 * Shared step output assessment (mirrors Kotlin `assessOutput`).
 * Always prefers server-computed `step.assessment` when available; never infers
 * an empty conclusion when step detail has not yet been loaded.
 */
export function assessForgeStep(
  step: ForgeStep | null | undefined,
  expectedTargets: readonly string[] = [],
): ForgeAssessment {
  if (!step) {
    return {
      readableBlockIds: [],
      missingBlockIds: [],
      unchangedItemIds: [],
      usableItemIds: [],
      canSave: false,
      canUseStyle: false,
      canUseAnalysis: false,
      canConcludeEmpty: false,
      incomplete: false,
      reason: "not_ready",
    };
  }
  if (step.assessment) {
    return step.assessment;
  }
  const out = step.output;
  if ((step.status !== "done" && step.status !== "partial") || !out) {
    return {
      readableBlockIds: [],
      missingBlockIds: [],
      unchangedItemIds: [],
      usableItemIds: [],
      canSave: false,
      canUseStyle: false,
      canUseAnalysis: false,
      canConcludeEmpty: false,
      incomplete: false,
      reason: "not_ready",
    };
  }
  const blocks = out.style?.blocks ?? [];
  const unparsed = out.warnings.some((warning) => {
    const code = warning.split(":")[0];
    return (code.startsWith("missing_") && (code.endsWith("_array") || code.endsWith("_payload"))) ||
      (code.startsWith("unparseable_") && code !== "unparseable_links");
  });
  const original = step.original?.blocks;
  const echoed = unparsed && original?.length === blocks.length &&
    blocks.every((block, index) => block.id === original[index].id && block.content === original[index].content);
  const readable = echoed ? [] : blocks.filter((b) => b.content.trim().length > 0).map((b) => b.id);
  const readableSet = new Set(readable);
  const missingSet = new Set(expectedTargets.filter((id) => !readableSet.has(id)));
  const codes = out.warnings.map((w) => w.split(":")[0].trim().toLowerCase());
  for (const warning of out.warnings) {
    if (warning.startsWith("missing_blocks:")) {
      const keys = new Set(
        warning
          .slice("missing_blocks:".length)
          .split(",")
          .map((s) => s.trim())
          .filter(Boolean),
      );
      for (const b of blocks) {
        if (keys.has(b.id) || (b.key != null && keys.has(b.key)) || keys.has(b.title)) {
          missingSet.add(b.id);
        }
      }
    }
  }
  const errCode = (step.errorCode ?? "").split(":")[0].trim().toLowerCase();
  const broken =
    codes.some(
      (c) =>
        c === "missing_blocks" ||
        c === "no_matched_blocks" ||
        c === "truncated_json_recovered" ||
        (c.startsWith("missing_") && (c.endsWith("_array") || c.endsWith("_payload"))) ||
        (c.startsWith("unparseable_") && c !== "unparseable_links"),
    ) || BROKEN_OUTPUT_ERROR_CODES.has(errCode);
  const incomplete = broken || missingSet.size > 0;
  const unchanged = out.items
    .filter(
      (it) =>
        it.details.violation != null ||
        it.details.status === "rejected" ||
        it.details.status === "omitted" ||
        it.details.status === "locked" ||
        it.details.status === "skipped",
    )
    .map((it) => it.id);
  const unchangedSet = new Set(unchanged);
  const idCounts = new Map<string, number>();
  for (const it of out.items) {
    idCounts.set(it.id, (idCounts.get(it.id) ?? 0) + 1);
  }
  const usable = out.items
    .filter((item) => {
      if (!item.id.trim() || idCounts.get(item.id) !== 1 || unchangedSet.has(item.id)) return false;
      if (item.targets.some((t) => missingSet.has(t))) return false;
      if (step.kind === "diagnose") return item.kind === "finding" && item.evidence.length > 0;
      if (step.kind === "compare") return item.kind === "dimension";
      if (step.kind === "analyze_blend") {
        return (
          item.kind === "major" ||
          item.kind === "minor" ||
          item.kind === "compatible" ||
          item.kind === "unassigned"
        );
      }
      return true;
    })
    .map((it) => it.id);
  const isAnalysis =
    step.kind === "analyze_blend" || step.kind === "compare" || step.kind === "diagnose";
  const conclusive =
    !incomplete &&
    out.items.length === 0 &&
    (step.status === "done" ||
      (codes.length > 0 && codes.every((c) => BENIGN_WARNING_CODES.has(c))));
  const canSave = readable.length > 0;
  const missing = Array.from(missingSet);
  return {
    readableBlockIds: readable,
    missingBlockIds: missing,
    unchangedItemIds: unchanged,
    usableItemIds: usable,
    canSave,
    canUseStyle: canSave && blocks.some((b) => b.enabled && b.content.trim().length > 0),
    canUseAnalysis: isAnalysis && (conclusive || usable.length > 0 || (step.kind === "diagnose" && !incomplete && out.items.length > 0)),
    canConcludeEmpty: conclusive && (isAnalysis || step.kind === "revise"),
    incomplete,
    reason:
      missing.length > 0
        ? "missing_blocks"
        : incomplete
          ? "incomplete"
          : unchanged.length > 0
            ? "unchanged"
            : null,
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
  clientContext: () => ["distill", "forge", "client-context"] as const,
  methodStatus: () => ["distill", "forge", "method-status"] as const,
  presentation: (lang: string) => ["distill", "forge", "presentation", lang] as const,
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
      const keepAssessment = next.assessment ?? prev.assessment ?? null;
      const keepHttpStatus = next.errorHttpStatus ?? prev.errorHttpStatus ?? null;
      const keepRetryNonStream = Boolean(next.canRetryNonStream || prev.canRetryNonStream);
      const keepEnd = next.output != null ? next.end : prev.end;
      const keepStart = next.output != null ? next.start : prev.start;
      // Preserve live running total advances even when lightweight summaries omit `output`.
      const keepTotal =
        next.output != null
          ? next.total
          : isForgeStepActive(next.status)
            ? Math.max(prev.total, next.total)
            : Math.max(prev.total, next.total);
      byId.set(next.id, {
        ...prev,
        ...next,
        output: keepOutput,
        original: keepOriginal,
        assessment: keepAssessment,
        errorHttpStatus: keepHttpStatus,
        canRetryNonStream: keepRetryNonStream,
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
  if (incoming.summary.seq <= current.summary.seq && incoming.summary.revision < current.summary.revision) {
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
  "batch_unconfirmed",
  "cli_choice_unconfirmed",
  "forge_unconfirmed_required",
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
  "forge_instance_changed",
  "forge_projection_changed",
  "forge_live_ended",
  "forge_invalid_projection",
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
  if (raw) {
    const base = raw.split(":")[0].trim();
    if (KNOWN_FORGE_ERROR_CODES.has(base)) {
      return raw;
    }
  }
  return null;
}

export function extractForgeErrorBaseCode(codeOrError: unknown): string | null {
  const code =
    typeof codeOrError === "string"
      ? codeOrError.trim().toLowerCase()
      : extractForgeErrorCode(codeOrError);
  if (!code) return null;
  const colonIdx = code.indexOf(":");
  return (colonIdx >= 0 ? code.slice(0, colonIdx) : code).trim() || null;
}

export function isForgeInstanceChangedError(error: unknown): boolean {
  return extractForgeErrorBaseCode(error) === "forge_instance_changed";
}

export function isForgeProjectionChangedError(error: unknown): boolean {
  return extractForgeErrorBaseCode(error) === "forge_projection_changed";
}

export function isForgeLiveEndedError(error: unknown): boolean {
  return extractForgeErrorBaseCode(error) === "forge_live_ended";
}

export function isForgeInvalidProjectionError(error: unknown): boolean {
  return extractForgeErrorBaseCode(error) === "forge_invalid_projection";
}

/**
 * Returns true ONLY when the phone host explicitly lacks a new capability route
 * (HTTP 404/405/501 without a business error code, OR a legacy `/{id}` route
 * returning `forge_session_not_found` for a top-level capability path like
 * `/client-context`, `/method-status`, or `/presentation`).
 * Network failures and auth errors (401/403) are NEVER treated as unsupported.
 */
export function isForgeCapabilityUnsupportedError(
  error: unknown,
  isTopLevelSessionRoute = false,
): boolean {
  if (isForgeUnsupportedError(error)) return true;
  if (
    isTopLevelSessionRoute &&
    error instanceof ApiError &&
    error.code === 404 &&
    isForgeSessionNotFoundError(error)
  ) {
    return true;
  }
  return false;
}

export function isForgeRevisionConflictError(error: unknown): boolean {
  const code = extractForgeErrorBaseCode(error);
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
  return extractForgeErrorBaseCode(error) === "restore_generation_changed";
}

export function isForgeUnconfirmedError(error: unknown): boolean {
  const code = extractForgeErrorBaseCode(error);
  return (
    code === "unconfirmed_result" ||
    code === "unconfirmed_steps" ||
    code === "batch_unconfirmed" ||
    code === "cli_choice_unconfirmed" ||
    code === "forge_unconfirmed_required"
  );
}

export function isForgeSessionNotFoundError(error: unknown): boolean {
  const code = extractForgeErrorBaseCode(error);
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
  dictionary?: ForgeDictionary | null,
): string | null {
  const normalized = (code ?? "").trim().toLowerCase();
  if (!normalized) return null;
  const base = normalized.split(":")[0].trim();
  if (dictionary?.errors[base]?.title) {
    return dictionary.errors[base].title;
  }
  if (KNOWN_FORGE_ERROR_CODES.has(base)) {
    const translated = t(`errors.${base}`, { defaultValue: "" });
    if (translated) return translated;
  }
  // Never echo raw English error codes or exception strings to the UI.
  return t("errors.generic");
}

export function resolveForgeErrorPresentation(
  errorOrCode: unknown,
  t: TFunction<"distillForge">,
  options?: {
    dictionary?: ForgeDictionary | null;
    httpStatus?: number | null;
    canRetryNonStream?: boolean;
  },
): ForgeErrorText {
  const dictionary = options?.dictionary ?? null;
  const httpStatus =
    options?.httpStatus ?? (errorOrCode instanceof ApiError ? errorOrCode.code : null);
  const canRetryNonStream = Boolean(options?.canRetryNonStream);
  const baseCode = extractForgeErrorBaseCode(errorOrCode);

  const pickDict = (key: string | null): ForgeErrorText | null => {
    if (!key || !dictionary) return null;
    const entry = dictionary.errors[key];
    return entry && entry.title ? entry : null;
  };

  // Unconfirmed send always takes priority over generic retry suggestions.
  if (
    baseCode === "unconfirmed_result" ||
    baseCode === "batch_unconfirmed" ||
    baseCode === "cli_choice_unconfirmed" ||
    baseCode === "forge_unconfirmed_required" ||
    baseCode === "unconfirmed_steps"
  ) {
    const fromDict = pickDict(baseCode) ?? pickDict("unconfirmed_result");
    if (fromDict) return fromDict;
    return {
      title: t("errorCards.unconfirmed.title"),
      reason: t("errorCards.unconfirmed.reason"),
      actionLabel: t("errorCards.unconfirmed.action"),
      action: "confirm",
    };
  }

  if (baseCode === "forge_instance_changed") {
    return (
      pickDict(baseCode) ?? {
        title: t("errorCards.instanceChanged.title"),
        reason: t("errorCards.instanceChanged.reason"),
        actionLabel: t("errorCards.instanceChanged.action"),
        action: "reload",
      }
    );
  }

  if (baseCode === "restore_generation_changed") {
    return (
      pickDict(baseCode) ?? {
        title: t("errorCards.restoreGen.title"),
        reason: t("errorCards.restoreGen.reason"),
        actionLabel: t("errorCards.restoreGen.action"),
        action: "reload",
      }
    );
  }

  if (baseCode === "forge_projection_changed") {
    return (
      pickDict(baseCode) ?? {
        title: t("errorCards.projectionChanged.title"),
        reason: t("errorCards.projectionChanged.reason"),
        actionLabel: t("errorCards.projectionChanged.action"),
        action: "reload",
      }
    );
  }

  if (
    baseCode === "revision_conflict" ||
    baseCode === "session_revision_conflict" ||
    baseCode === "forge_revision_conflict" ||
    baseCode === "target_revision_conflict"
  ) {
    return (
      pickDict(baseCode) ?? {
        title: t("errorCards.conflict.title"),
        reason: t("errorCards.conflict.reason"),
        actionLabel: t("errorCards.conflict.action"),
        action: "conflict",
      }
    );
  }

  if (baseCode === "analysis_stale" || baseCode === "forge_analysis_stale") {
    return (
      pickDict(baseCode) ?? {
        title: t("errorCards.analysisStale.title"),
        reason: t("errorCards.analysisStale.reason"),
        actionLabel: t("errorCards.analysisStale.action"),
        action: "analyze",
      }
    );
  }

  // Match ForgePresentation.kt priority: HTTP 401/403/429 take priority over canRetryNonStream.
  if (httpStatus === 401 || baseCode === "auth_error" || baseCode === "cli_auth_required") {
    return (
      pickDict("http_401") ??
      pickDict(baseCode) ?? {
        title: t("errorCards.modelUnavailable.title"),
        reason: t("errorCards.auth.reason"),
        actionLabel: t("errorCards.modelUnavailable.action"),
        action: "model",
      }
    );
  }
  if (httpStatus === 403 || baseCode === "siwc_phone_chat_only") {
    return (
      pickDict("http_403") ??
      pickDict(baseCode) ?? {
        title: t("errorCards.modelUnavailable.title"),
        reason: t("errorCards.forbidden.reason"),
        actionLabel: t("errorCards.modelUnavailable.action"),
        action: "model",
      }
    );
  }
  if (httpStatus === 429 || baseCode === "spend_limit_reached") {
    return (
      pickDict("http_429") ??
      pickDict(baseCode) ?? {
        title: t("errorCards.rateLimit.title"),
        reason: t("errorCards.rateLimit.reason"),
        actionLabel: t("errorCards.modelUnavailable.action"),
        action: "model",
      }
    );
  }

  if (canRetryNonStream) {
    const nonStreamDict = pickDict("retry_non_stream");
    if (nonStreamDict) return nonStreamDict;
    return {
      title: t("errorCards.retryNonStream.title"),
      reason: t("errorCards.retryNonStream.reason"),
      actionLabel: t("errorCards.retryNonStream.action"),
      action: "retryNonStream",
    };
  }
  if (httpStatus != null && httpStatus >= 500) {
    return (
      pickDict("http_5xx") ?? {
        title: t("errorCards.serverError.title"),
        reason: t("errorCards.serverError.reason"),
        actionLabel: t("errorCards.retry.action"),
        action: "retry",
      }
    );
  }

  const exactDict = pickDict(baseCode);
  if (exactDict) return exactDict;

  if (isNetworkTransportError(errorOrCode)) {
    return (
      pickDict("network") ?? {
        title: t("errorCards.network.title"),
        reason: t("errorCards.network.reason"),
        actionLabel: t("errorCards.retry.action"),
        action: "retry",
      }
    );
  }

  if (baseCode === "no_model" || baseCode === "model_unavailable" || baseCode === "cli_env_unbound") {
    return {
      title: t("errorCards.modelUnavailable.title"),
      reason: t(`errors.${baseCode}`, { defaultValue: t("errorCards.modelUnavailable.reason") }),
      actionLabel: t("errorCards.modelUnavailable.action"),
      action: "model",
    };
  }

  if (
    baseCode === "invalid_range" ||
    baseCode === "forge_invalid_range" ||
    baseCode === "forge_range_mismatch" ||
    baseCode === "forge_range_unauthorized" ||
    baseCode === "forge_span_mismatch" ||
    baseCode === "ranges_need_review" ||
    baseCode === "lock_out_of_sync"
  ) {
    return {
      title: t("errorCards.rangeChanged.title"),
      reason: t(`errors.${baseCode}`, { defaultValue: t("errorCards.rangeChanged.reason") }),
      actionLabel: t("errorCards.rangeChanged.action"),
      action: "range",
    };
  }

  if (baseCode === "parse_failed" || baseCode === "forge_parse_failed") {
    return {
      title: t("errorCards.incomplete.title"),
      reason: t("errors.parse_failed"),
      actionLabel: t("errorCards.incomplete.action"),
      action: "review",
    };
  }

  if (baseCode === "stopped_by_user") {
    return {
      title: t("history.status.stopped"),
      reason: t("errors.stopped_by_user"),
      actionLabel: t("errorCards.retry.action"),
      action: "retry",
    };
  }

  const knownMessage = baseCode && KNOWN_FORGE_ERROR_CODES.has(baseCode)
    ? t(`errors.${baseCode}`, { defaultValue: "" })
    : "";
  if (knownMessage) {
    return {
      title: knownMessage,
      reason: knownMessage,
      actionLabel: t("errorCards.retry.action"),
      action: "retry",
    };
  }

  return (
    pickDict("unknown") ?? {
      title: t("errorCards.unknown.title"),
      reason: t("errors.generic"),
      actionLabel: t("errorCards.retry.action"),
      action: "retry",
    }
  );
}

export function lookupForgeAllowedKeys(
  dictionary: ForgeDictionary | null | undefined,
  method: string,
  stepKind: string,
  itemKind: string,
): string[] {
  if (!dictionary) return [];
  const exact = dictionary.allowed[`${method}/${stepKind}/${itemKind}`];
  if (Array.isArray(exact)) return exact;
  const wildcard = dictionary.allowed[`${method}/${stepKind}/*`];
  if (Array.isArray(wildcard)) return wildcard;
  return [];
}

export function lookupForgeDetailLabel(
  dictionary: ForgeDictionary | null | undefined,
  key: string,
): string | null {
  if (!dictionary) return null;
  const label = dictionary.labels[key];
  return typeof label === "string" && label.trim() ? label : null;
}

export function lookupForgeDetailValue(
  dictionary: ForgeDictionary | null | undefined,
  key: string,
  value: string,
): string | null {
  if (!dictionary) return null;
  const mapped = dictionary.values[`${key}:${value}`];
  return typeof mapped === "string" && mapped.trim() ? mapped : null;
}

export function lookupForgeWarning(
  dictionary: ForgeDictionary | null | undefined,
  warning: string,
): string | null {
  if (!dictionary) return null;
  const base = warning.split(":")[0].trim();
  const mapped = dictionary.warnings[base] ?? dictionary.warnings.unknown;
  return typeof mapped === "string" && mapped.trim() ? mapped : null;
}

export function formatForgeError(
  error: unknown,
  t: TFunction<"distillForge">,
  fallback?: string,
  dictionary?: ForgeDictionary | null,
): string {
  const presentation = resolveForgeErrorPresentation(error, t, { dictionary });
  if (presentation.title) return presentation.title;
  return fallback ?? t("errors.generic");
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
  /** Per-step work copies (stepId -> ForgeWorkCopy; "" is input area). */
  byStep?: Record<string, ForgeWorkCopy>;
  activeStepId?: string | null;
  anchor?: ForgeAnchor;
  segment?: string;
  editSeq?: number;
  draftUuid?: string;
  storageScopeId?: string | null;
  windowId?: string;
  dirty?: boolean;
  strippedSourceIndexes?: number[];
}

export interface PersistedForgeLostOp {
  sessionId: string | null;
  method: ForgeMethod;
  verb: string;
  cmd: ForgeCommand;
  runId: string | null;
  createdAt: number;
  /** True when recovered from localStorage minimal index after tab close (check receipt only; never replay). */
  indexOnly?: boolean;
  storageScopeId?: string | null;
}

export interface ForgeLocalCopyEntry {
  storageKey: string;
  windowId: string;
  storageScopeId: string;
  restoreGeneration: string;
  method: ForgeMethod;
  sessionId: string | null;
  updatedAt: number;
  baseRevision: number;
  title: string;
  dirty: boolean;
  isCurrentWindow: boolean;
  isCurrentInstance: boolean;
  isCurrentGeneration: boolean;
  isIsolated: boolean;
  record: PersistedForgeDraft;
}

export type ForgeStorageStatus = "ok" | "session_only" | "memory_only" | "quota_exceeded";

export interface ForgeExtractRecovery {
  draftId?: string | null;
  styleId?: string | null;
  jobId?: string | null;
  segment?: "source" | "evidence";
  updatedAt: number;
}

export interface ForgeReturnPoint {
  route: string;
  draftId?: string | null;
  tab?: string | null;
  blockId?: string | null;
  start?: number | null;
  end?: number | null;
  anchor?: ForgeAnchor;
}

const FORGE_LS_PREFIX = "rikkihub:forge:v1:";
const FORGE_LOGIN_SCOPE_KEY = `${FORGE_LS_PREFIX}login-scope`;
const FORGE_NOTICE_ACK_KEY = `${FORGE_LS_PREFIX}storage-notice-ack`;
const FORGE_RETURN_POINT_KEY = `${FORGE_LS_PREFIX}return-point`;
const MAX_LOCAL_SOURCE_TEXT_CHARS = 65_536;

// Unique per page initialization (never placed in sessionStorage so duplicated tabs stay distinct).
export const FORGE_WINDOW_ID = createId();

let boundForgeInstanceId: string | null = null;
let boundForgeRestoreGen: string | null = null;
let forgeWriteEpoch = 0;
let forgeStorageStatus: ForgeStorageStatus = "ok";
let observedForgeLoginScope = readOrCreateForgeLoginScope();

const inMemoryDrafts = new Map<string, PersistedForgeDraft>();
const inMemoryLostOps = new Map<string, PersistedForgeLostOp>();
const authResetListeners = new Set<() => void>();
const storageStatusListeners = new Set<(status: ForgeStorageStatus) => void>();
const peerCopyListeners = new Set<(info: { storageKey: string }) => void>();

function readOrCreateForgeLoginScope(): string {
  if (typeof window === "undefined") return "ssr";
  try {
    const existing = window.localStorage.getItem(FORGE_LOGIN_SCOPE_KEY);
    if (existing && existing.trim()) return existing;
    const created = createId();
    window.localStorage.setItem(FORGE_LOGIN_SCOPE_KEY, created);
    return window.localStorage.getItem(FORGE_LOGIN_SCOPE_KEY) ?? created;
  } catch {
    return "ephemeral";
  }
}

function rotateForgeLoginScope(): string {
  if (typeof window === "undefined") return "ssr";
  const next = createId();
  try {
    window.localStorage.setItem(FORGE_LOGIN_SCOPE_KEY, next);
    return window.localStorage.getItem(FORGE_LOGIN_SCOPE_KEY) ?? next;
  } catch {
    return next;
  }
}

function setForgeStorageStatus(next: ForgeStorageStatus): void {
  if (forgeStorageStatus === next) return;
  forgeStorageStatus = next;
  for (const listener of storageStatusListeners) {
    try {
      listener(next);
    } catch {
      // Listener errors must not break storage transitions.
    }
  }
}

export function getForgeStorageStatus(): ForgeStorageStatus {
  return forgeStorageStatus;
}

export function onForgeStorageStatusChange(
  listener: (status: ForgeStorageStatus) => void,
): () => void {
  storageStatusListeners.add(listener);
  return () => {
    storageStatusListeners.delete(listener);
  };
}

export function getForgeWriteEpoch(): number {
  return forgeWriteEpoch;
}

export function onForgeAuthReset(listener: () => void): () => void {
  authResetListeners.add(listener);
  return () => {
    authResetListeners.delete(listener);
  };
}

export function onForgePeerCopyChange(
  listener: (info: { storageKey: string }) => void,
): () => void {
  peerCopyListeners.add(listener);
  return () => {
    peerCopyListeners.delete(listener);
  };
}

export function getBoundForgeInstanceId(): string | null {
  return boundForgeInstanceId;
}

export function getBoundForgeRestoreGeneration(): string | null {
  return boundForgeRestoreGen;
}

export function setBoundForgeInstanceId(instanceId: string | null): void {
  boundForgeInstanceId = instanceId && instanceId.trim() ? instanceId.trim() : null;
}

export function bindForgeClientScope(
  storageScopeId: string | null,
  restoreGeneration: string | null,
): void {
  boundForgeInstanceId = storageScopeId && storageScopeId.trim() ? storageScopeId.trim() : null;
  boundForgeRestoreGen = typeof restoreGeneration === "string" ? restoreGeneration : null;
}

function clearForgeKeysForLoginScope(loginScope: string): void {
  if (typeof window === "undefined") return;
  const enc = encodeURIComponent(loginScope);
  const prefixes = [
    `${FORGE_LS_PREFIX}rec:${enc}:`,
    `${FORGE_LS_PREFIX}lost:${enc}:`,
    `${FORGE_LS_PREFIX}extract:${enc}:`,
  ];
  try {
    const ls = window.localStorage;
    for (let i = ls.length - 1; i >= 0; i -= 1) {
      const k = ls.key(i);
      if (k && prefixes.some((p) => k.startsWith(p))) {
        ls.removeItem(k);
      }
    }
  } catch {
    // Storage unavailable.
  }
  try {
    const ss = window.sessionStorage;
    for (let i = ss.length - 1; i >= 0; i -= 1) {
      const k = ss.key(i);
      if (k && (k.startsWith(FORGE_LS_PREFIX) || k.includes(":distill:forge:"))) {
        ss.removeItem(k);
      }
    }
  } catch {
    // Storage unavailable.
  }
}

export const FORGE_EMPTY_POLL_HEARTBEAT_EVERY = 9;
export const FORGE_METHOD_STATUS_ACTIVE_POLL_MS = 10_000;
export const FORGE_METHOD_STATUS_IDLE_POLL_MS = 60_000;
export const FORGE_LOCAL_DRAFT_DEBOUNCE_MS = 350;

export function shouldRefreshForgeSessionOnEmptyDelta(
  emptyPollCount: number,
  reconnected: boolean,
): boolean {
  return reconnected || emptyPollCount >= FORGE_EMPTY_POLL_HEARTBEAT_EVERY;
}

export function resolveForgeMethodStatusPollInterval(options: {
  visible: boolean;
  online: boolean;
  disabled: boolean;
  hasActiveRun: boolean;
}): number | false {
  if (!options.visible || !options.online || options.disabled) return false;
  return options.hasActiveRun
    ? FORGE_METHOD_STATUS_ACTIVE_POLL_MS
    : FORGE_METHOD_STATUS_IDLE_POLL_MS;
}

interface PendingLocalForgeDraft {
  method: string;
  sessionId: string | null;
  record: PersistedForgeDraft;
  epoch: number;
  timer: ReturnType<typeof setTimeout> | null;
}

const pendingLocalForgeDrafts = new Map<string, PendingLocalForgeDraft>();

function clearPendingLocalForgeDraft(memKey: string): void {
  const existing = pendingLocalForgeDrafts.get(memKey);
  if (!existing) return;
  if (existing.timer !== null) clearTimeout(existing.timer);
  pendingLocalForgeDrafts.delete(memKey);
}

export function cancelPendingLocalForgeDrafts(): void {
  for (const entry of pendingLocalForgeDrafts.values()) {
    if (entry.timer !== null) clearTimeout(entry.timer);
  }
  pendingLocalForgeDrafts.clear();
}

function handleForgeAuthReset(rotateScope: boolean): void {
  // invalidate write token first, clear in-memory caches, erase current login's forge keys,
  // then notify listeners and peer tabs.
  forgeWriteEpoch += 1;
  cancelPendingLocalForgeDrafts();
  const oldScope = observedForgeLoginScope;
  inMemoryDrafts.clear();
  inMemoryLostOps.clear();
  boundForgeInstanceId = null;
  boundForgeRestoreGen = null;
  clearForgeKeysForLoginScope(oldScope);
  observedForgeLoginScope = rotateScope ? rotateForgeLoginScope() : readOrCreateForgeLoginScope();
  for (const listener of authResetListeners) {
    try {
      listener();
    } catch {
      // Keep notifying remaining listeners.
    }
  }
}

if (typeof window !== "undefined") {
  onWebAuthRequired(() => handleForgeAuthReset(true));
  window.addEventListener(WEB_LOGOUT_EVENT, () => handleForgeAuthReset(true));
  window.addEventListener(WEB_SESSION_CHANGED_EVENT, () => handleForgeAuthReset(true));
  window.addEventListener("pagehide", () => flushLocalForgeDraft());
  window.addEventListener("beforeunload", () => flushLocalForgeDraft());
  if (typeof document !== "undefined") {
    document.addEventListener("visibilitychange", () => {
      if (document.visibilityState === "hidden") flushLocalForgeDraft();
    });
  }
  window.addEventListener("storage", (event) => {
    if (event.key === FORGE_LOGIN_SCOPE_KEY) {
      const current = readOrCreateForgeLoginScope();
      if (current !== observedForgeLoginScope) {
        handleForgeAuthReset(false);
      }
      return;
    }
    if (event.key && event.key.startsWith(`${FORGE_LS_PREFIX}rec:`)) {
      for (const listener of peerCopyListeners) {
        try {
          listener({ storageKey: event.key });
        } catch {
          // Non-fatal.
        }
      }
    }
  });
}

function forgeDraftStorageKey(method: string, sessionId: string | null): string {
  return sessionId ? `distill:forge:draft:s:${sessionId}` : `distill:forge:draft:m:${method}`;
}

function forgeLostOpStorageKey(method: string, sessionId: string | null): string {
  return sessionId ? `distill:forge:lost-op:s:${sessionId}` : `distill:forge:lost-op:m:${method}`;
}

function forgeRecordSlot(method: string, sessionId: string | null): string {
  return sessionId ? `s:${sessionId}` : `m:${method}`;
}

function buildLocalDraftKey(
  loginScope: string,
  instanceId: string,
  restoreGeneration: string,
  method: string,
  sessionId: string | null,
  windowId: string,
): string {
  return [
    `${FORGE_LS_PREFIX}rec`,
    encodeURIComponent(loginScope),
    encodeURIComponent(instanceId),
    encodeURIComponent(restoreGeneration),
    encodeURIComponent(method),
    encodeURIComponent(forgeRecordSlot(method, sessionId)),
    encodeURIComponent(windowId),
  ].join(":");
}

function buildLocalLostOpKey(
  loginScope: string,
  instanceId: string,
  restoreGeneration: string,
  method: string,
  sessionId: string | null,
): string {
  return [
    `${FORGE_LS_PREFIX}lost`,
    encodeURIComponent(loginScope),
    encodeURIComponent(instanceId),
    encodeURIComponent(restoreGeneration),
    encodeURIComponent(method),
    encodeURIComponent(forgeRecordSlot(method, sessionId)),
  ].join(":");
}

function sanitizeDraftForLocalStorage(draft: ForgeDraft): {
  draft: ForgeDraft;
  strippedSourceIndexes: number[];
} {
  const strippedSourceIndexes: number[] = [];
  const sanitizedSources = draft.sources.map((src, idx) => {
    const isStoredRef =
      src.kind === "style" ||
      Boolean(src.styleId) ||
      Boolean(src.materialId) ||
      Boolean(src.jobId) ||
      Boolean(src.stepId);
    if (isStoredRef) {
      return { ...src, text: "" };
    }
    if ((src.text ?? "").length > MAX_LOCAL_SOURCE_TEXT_CHARS) {
      strippedSourceIndexes.push(idx);
      return { ...src, text: "" };
    }
    return src;
  });
  return {
    draft: { ...draft, sources: sanitizedSources },
    strippedSourceIndexes,
  };
}

function normalizePersistedDraftRecord(raw: unknown): PersistedForgeDraft | null {
  if (!raw || typeof raw !== "object") return null;
  const obj = raw as Partial<PersistedForgeDraft>;
  if (!obj.draft) return null;
  const rawPending = obj.pendingOp;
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

  const byStep: Record<string, ForgeWorkCopy> = {};
  if (obj.byStep && typeof obj.byStep === "object") {
    for (const [stepKey, wc] of Object.entries(obj.byStep)) {
      byStep[stepKey] = normalizeForgeWorkCopy(wc);
    }
  }

  return {
    draft: normalizeForgeDraft(obj.draft),
    baseRevision: typeof obj.baseRevision === "number" ? obj.baseRevision : 0,
    updatedAt: typeof obj.updatedAt === "number" ? obj.updatedAt : Date.now(),
    restoreGeneration: typeof obj.restoreGeneration === "string" ? obj.restoreGeneration : null,
    pendingOp,
    byStep,
    activeStepId: typeof obj.activeStepId === "string" ? obj.activeStepId : null,
    anchor: obj.anchor ? createEmptyForgeAnchor(obj.anchor) : undefined,
    segment: typeof obj.segment === "string" ? obj.segment : undefined,
    editSeq: typeof obj.editSeq === "number" ? obj.editSeq : 0,
    draftUuid: typeof obj.draftUuid === "string" ? obj.draftUuid : undefined,
    storageScopeId: typeof obj.storageScopeId === "string" ? obj.storageScopeId : null,
    windowId: typeof obj.windowId === "string" ? obj.windowId : undefined,
    dirty: typeof obj.dirty === "boolean" ? obj.dirty : undefined,
    strippedSourceIndexes: Array.isArray(obj.strippedSourceIndexes)
      ? obj.strippedSourceIndexes.filter((x): x is number => typeof x === "number")
      : undefined,
  };
}

interface LocalStorageDraftEnvelope {
  v: 1;
  method: ForgeMethod;
  sessionId: string | null;
  storageScopeId: string;
  restoreGeneration: string;
  windowId: string;
  record: PersistedForgeDraft;
}

interface LocalStorageLostOpEnvelope {
  v: 1;
  operationId: string;
  verb: string;
  method: ForgeMethod;
  sessionId: string | null;
  runId: string | null;
  restoreGeneration: string;
  createdAt: number;
  storageScopeId: string;
}

export function listForgeLocalCopies(options?: {
  method?: string;
  sessionId?: string | null;
  includeIsolated?: boolean;
}): ForgeLocalCopyEntry[] {
  if (typeof window === "undefined") return [];
  const results: ForgeLocalCopyEntry[] = [];
  const loginPrefix = `${FORGE_LS_PREFIX}rec:${encodeURIComponent(observedForgeLoginScope)}:`;
  try {
    const ls = window.localStorage;
    for (let i = 0; i < ls.length; i += 1) {
      const storageKey = ls.key(i);
      if (!storageKey || !storageKey.startsWith(loginPrefix)) continue;
      const rawText = ls.getItem(storageKey);
      if (!rawText) continue;
      try {
        const env = JSON.parse(rawText) as Partial<LocalStorageDraftEnvelope>;
        if (!env || env.v !== 1 || !isForgeMethod(env.method) || !env.record) continue;
        const normalized = normalizePersistedDraftRecord(env.record);
        if (!normalized) continue;
        const entrySessionId =
          typeof env.sessionId === "string" && env.sessionId ? env.sessionId : null;
        if (options?.method !== undefined && env.method !== options.method) continue;
        if (options?.sessionId !== undefined && entrySessionId !== options.sessionId) continue;

        const scopeId = typeof env.storageScopeId === "string" ? env.storageScopeId : "";
        if (typeof env.restoreGeneration !== "string" || !scopeId) continue;
        const gen = env.restoreGeneration;
        const winId = typeof env.windowId === "string" ? env.windowId : "";
        if (storageKey !== buildLocalDraftKey(observedForgeLoginScope, scopeId, gen, env.method, entrySessionId, winId)) continue;
        const isCurrentInstance = boundForgeInstanceId !== null && scopeId === boundForgeInstanceId;
        const isCurrentGeneration = boundForgeRestoreGen !== null && gen === boundForgeRestoreGen;
        const isIsolated = !isCurrentInstance || !isCurrentGeneration;
        if (!options?.includeIsolated && isIsolated) continue;

        const title =
          normalized.draft.title.trim() ||
          normalized.draft.intent.trim().slice(0, 32) ||
          normalized.draft.direction.trim().slice(0, 32) ||
          normalized.draft.sources[0]?.name?.trim() ||
          "";

        results.push({
          storageKey,
          windowId: winId,
          storageScopeId: scopeId,
          restoreGeneration: gen,
          method: env.method,
          sessionId: entrySessionId,
          updatedAt: normalized.updatedAt,
          baseRevision: normalized.baseRevision,
          title,
          dirty: normalized.dirty !== false,
          isCurrentWindow: winId === FORGE_WINDOW_ID,
          isCurrentInstance,
          isCurrentGeneration,
          isIsolated,
          record: {
            ...normalized,
            storageScopeId: scopeId,
            restoreGeneration: gen,
            windowId: winId,
          },
        });
      } catch {
        // Ignore malformed entries without erasing unrelated data.
      }
    }
  } catch {
    // Storage unavailable.
  }
  results.sort((a, b) => b.updatedAt - a.updatedAt);
  return results;
}

export function deleteForgeLocalCopy(storageKey: string): void {
  if (typeof window === "undefined" || !storageKey.startsWith(FORGE_LS_PREFIX)) return;
  try {
    window.localStorage.removeItem(storageKey);
  } catch {
    // Ignore storage removal errors.
  }
}

export function clearAllForgeLocalCopies(): void {
  cancelPendingLocalForgeDrafts();
  inMemoryDrafts.clear();
  inMemoryLostOps.clear();
  clearForgeKeysForLoginScope(observedForgeLoginScope);
  setForgeStorageStatus("ok");
}

export function hasAcknowledgedForgeLocalStorageNotice(): boolean {
  if (typeof window === "undefined") return true;
  try {
    return window.localStorage.getItem(FORGE_NOTICE_ACK_KEY) === "1";
  } catch {
    return false;
  }
}

export function acknowledgeForgeLocalStorageNotice(): void {
  if (typeof window === "undefined") return;
  try {
    window.localStorage.setItem(FORGE_NOTICE_ACK_KEY, "1");
  } catch {
    // Non-fatal.
  }
}

/**
 * Migrates a legacy tab `sessionStorage` draft into `localStorage` ONLY when
 * both `storageScopeId` and `restoreGeneration` are verified. Writes the new key first
 * and only deletes the legacy key after confirming the new write succeeded.
 */
export function migrateLegacyForgeDraft(
  method: string,
  sessionId: string | null,
  storageScopeId: string,
  restoreGeneration: string,
): boolean {
  if (typeof window === "undefined" || !storageScopeId || !isForgeMethod(method)) return false;
  const legacyKey = forgeDraftStorageKey(method, sessionId);
  const raw = getPanelDraft<PersistedForgeDraft>(legacyKey, { persist: true });
  const normalized = normalizePersistedDraftRecord(raw);
  if (!normalized) return false;
  if (normalized.storageScopeId !== storageScopeId || normalized.restoreGeneration !== restoreGeneration) return false;
  if (normalized.strippedSourceIndexes?.length || inMemoryDrafts.has(legacyKey)) return false;

  const { draft: sanitizedDraft, strippedSourceIndexes } = sanitizeDraftForLocalStorage(
    normalized.draft,
  );
  if (strippedSourceIndexes.length) return false;
  const nextRecord: PersistedForgeDraft = {
    ...normalized,
    draft: sanitizedDraft,
    storageScopeId,
    restoreGeneration,
    windowId: FORGE_WINDOW_ID,
    strippedSourceIndexes,
  };
  const lsKey = buildLocalDraftKey(
    observedForgeLoginScope,
    storageScopeId,
    restoreGeneration,
    method,
    sessionId,
    FORGE_WINDOW_ID,
  );
  const envelope: LocalStorageDraftEnvelope = {
    v: 1,
    method,
    sessionId,
    storageScopeId,
    restoreGeneration,
    windowId: FORGE_WINDOW_ID,
    record: nextRecord,
  };
  try {
    window.localStorage.setItem(lsKey, JSON.stringify(envelope));
    inMemoryDrafts.set(legacyKey, { ...normalized, storageScopeId, restoreGeneration });
    setPanelDraft<PersistedForgeDraft | undefined>(legacyKey, undefined, {
      persist: true,
      expectedSession: panelSession(),
    });
    return true;
  } catch {
    return false;
  }
}

export function readLocalForgeDraft(
  method: string,
  sessionId: string | null,
): PersistedForgeDraft | null {
  const memKey = forgeDraftStorageKey(method, sessionId);
  const matches = (r: PersistedForgeDraft) =>
    (r.storageScopeId ?? null) === boundForgeInstanceId &&
    (boundForgeRestoreGen === null || r.restoreGeneration === boundForgeRestoreGen) &&
    !r.strippedSourceIndexes?.length;
  const fromMem = inMemoryDrafts.get(memKey);
  if (fromMem && matches(fromMem)) return fromMem;
  const tab = normalizePersistedDraftRecord(getPanelDraft(memKey, { persist: true }));
  if (tab && matches(tab)) return tab;
  if (!boundForgeInstanceId || boundForgeRestoreGen === null) return null;
  const copies = listForgeLocalCopies({ method, sessionId });
  const own = copies.find((entry) => entry.isCurrentWindow);
  // Multiple independent copies need an explicit choice. A peer keeps ownership of its key.
  const entry = own ?? (copies.length === 1 ? copies[0] : undefined);
  return entry && matches(entry.record) ? entry.record : null;
}

export function writeLocalForgeDraft(
  method: string,
  sessionId: string | null,
  record: PersistedForgeDraft | undefined,
): void {
  const memKey = forgeDraftStorageKey(method, sessionId);
  clearPendingLocalForgeDraft(memKey);

  if (record === undefined) {
    inMemoryDrafts.delete(memKey);
    if (
      typeof window !== "undefined" &&
      boundForgeInstanceId !== null &&
      boundForgeRestoreGen !== null
    ) {
      const ownKey = buildLocalDraftKey(
        observedForgeLoginScope,
        boundForgeInstanceId,
        boundForgeRestoreGen,
        method,
        sessionId,
        FORGE_WINDOW_ID,
      );
      try {
        window.localStorage.removeItem(ownKey);
      } catch {
        // Ignore removal error.
      }
    }
    setPanelDraft<PersistedForgeDraft | undefined>(memKey, undefined, {
      persist: true,
      expectedSession: panelSession(),
    });
    return;
  }

  if ((record.storageScopeId ?? boundForgeInstanceId) !== boundForgeInstanceId ||
      (boundForgeRestoreGen !== null && record.restoreGeneration != null && record.restoreGeneration !== boundForgeRestoreGen)) return;
  record = { ...record, storageScopeId: boundForgeInstanceId, restoreGeneration: record.restoreGeneration ?? boundForgeRestoreGen };
  inMemoryDrafts.set(memKey, record);

  const scopeId = record.storageScopeId ?? boundForgeInstanceId;
  const gen =
    typeof record.restoreGeneration === "string"
      ? record.restoreGeneration
      : boundForgeRestoreGen;

  // Never auto-persist to cross-tab localStorage when instance is unbound.
  if (typeof window !== "undefined" && scopeId && gen !== null && isForgeMethod(method)) {
    const { draft: sanitizedDraft, strippedSourceIndexes } = sanitizeDraftForLocalStorage(
      record.draft,
    );
    const lsRecord: PersistedForgeDraft = {
      ...record,
      draft: sanitizedDraft,
      storageScopeId: scopeId,
      restoreGeneration: gen,
      windowId: FORGE_WINDOW_ID,
      strippedSourceIndexes:
        strippedSourceIndexes.length > 0 ? strippedSourceIndexes : undefined,
    };
    const ownKey = buildLocalDraftKey(
      observedForgeLoginScope,
      scopeId,
      gen,
      method,
      sessionId,
      FORGE_WINDOW_ID,
    );
    const envelope: LocalStorageDraftEnvelope = {
      v: 1,
      method,
      sessionId,
      storageScopeId: scopeId,
      restoreGeneration: gen,
      windowId: FORGE_WINDOW_ID,
      record: lsRecord,
    };

    if (!strippedSourceIndexes.length) {
      try {
        window.localStorage.setItem(ownKey, JSON.stringify(envelope));
        setForgeStorageStatus("ok");
        setPanelDraft<PersistedForgeDraft | undefined>(memKey, undefined, {
          persist: true,
          expectedSession: panelSession(),
        });
        return;
      } catch {
        // Keep the last durable copy until a complete replacement succeeds.
      }
    }
  }

  setPanelDraft(memKey, record, { expectedSession: panelSession() });
  try {
    // The shared panel helper swallows quota errors and removes the previous key first.
    const login = window.localStorage.getItem("rikkihub:panel-draft-login") ?? "";
    window.sessionStorage.setItem("rikkihub:panel-draft:" + memKey, JSON.stringify({ login, value: record }));
    setForgeStorageStatus("session_only");
  } catch {
    setForgeStorageStatus("memory_only");
  }
}

export function scheduleLocalForgeDraft(
  method: string,
  sessionId: string | null,
  record: PersistedForgeDraft | undefined,
  delayMs = FORGE_LOCAL_DRAFT_DEBOUNCE_MS,
): void {
  if (record === undefined) {
    writeLocalForgeDraft(method, sessionId, undefined);
    return;
  }
  if (
    (record.storageScopeId ?? boundForgeInstanceId) !== boundForgeInstanceId ||
    (boundForgeRestoreGen !== null &&
      record.restoreGeneration != null &&
      record.restoreGeneration !== boundForgeRestoreGen)
  ) {
    return;
  }
  const normalized: PersistedForgeDraft = {
    ...record,
    storageScopeId: boundForgeInstanceId,
    restoreGeneration: record.restoreGeneration ?? boundForgeRestoreGen,
  };
  const memKey = forgeDraftStorageKey(method, sessionId);
  inMemoryDrafts.set(memKey, normalized);
  clearPendingLocalForgeDraft(memKey);
  const epoch = forgeWriteEpoch;
  const timer = setTimeout(() => {
    flushLocalForgeDraft(method, sessionId);
  }, delayMs);
  pendingLocalForgeDrafts.set(memKey, {
    method,
    sessionId,
    record: normalized,
    epoch,
    timer,
  });
}

export function flushLocalForgeDraft(method?: string, sessionId?: string | null): void {
  if (method !== undefined) {
    const memKey = forgeDraftStorageKey(method, sessionId ?? null);
    const entry = pendingLocalForgeDrafts.get(memKey);
    if (!entry) return;
    clearPendingLocalForgeDraft(memKey);
    if (entry.epoch === forgeWriteEpoch) {
      writeLocalForgeDraft(entry.method, entry.sessionId, entry.record);
    }
    return;
  }
  if (pendingLocalForgeDrafts.size === 0) return;
  const entries = Array.from(pendingLocalForgeDrafts.values());
  cancelPendingLocalForgeDrafts();
  for (const entry of entries) {
    if (entry.epoch === forgeWriteEpoch) {
      writeLocalForgeDraft(entry.method, entry.sessionId, entry.record);
    }
  }
}

export function readLocalForgeLostOp(
  method: string,
  sessionId: string | null,
): PersistedForgeLostOp | null {
  const memKey = forgeLostOpStorageKey(method, sessionId);
  const fromMem = inMemoryLostOps.get(memKey);
  if (fromMem && (fromMem.storageScopeId ?? null) === boundForgeInstanceId &&
      fromMem.cmd.restoreGeneration === boundForgeRestoreGen) return fromMem;

  const raw = getPanelDraft<PersistedForgeLostOp>(memKey, {
    persist: true,
  });
  if (
    raw &&
    typeof raw === "object" &&
    isForgeMethod(raw.method) &&
    raw.method === method && raw.sessionId === sessionId &&
    (raw.storageScopeId ?? null) === boundForgeInstanceId &&
    raw.cmd?.restoreGeneration === boundForgeRestoreGen &&
    typeof raw.verb === "string" &&
    raw.verb &&
    raw.cmd &&
    typeof raw.cmd === "object" &&
    typeof raw.cmd.operationId === "string" &&
    raw.cmd.operationId &&
    typeof raw.cmd.restoreGeneration === "string"
  ) {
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
      indexOnly: Boolean(raw.indexOnly),
      storageScopeId: typeof raw.storageScopeId === "string" ? raw.storageScopeId : null,
    };
  }

  // Cross-tab / post-close localStorage holds ONLY the minimal receipt index.
  if (
    typeof window !== "undefined" &&
    boundForgeInstanceId !== null &&
    boundForgeRestoreGen !== null
  ) {
    const lsKey = buildLocalLostOpKey(
      observedForgeLoginScope,
      boundForgeInstanceId,
      boundForgeRestoreGen,
      method,
      sessionId,
    );
    try {
      for (let i = 0; i < window.localStorage.length; i += 1) {
        const key = window.localStorage.key(i);
        if (!key || (key !== lsKey && !key.startsWith(lsKey + ":"))) continue;
        const text = window.localStorage.getItem(key);
        if (!text) continue;
        const env = JSON.parse(text) as Partial<LocalStorageLostOpEnvelope>;
        if (
          env &&
          env.v === 1 &&
          isForgeMethod(env.method) &&
          env.method === method && env.sessionId === sessionId &&
          env.storageScopeId === boundForgeInstanceId && env.restoreGeneration === boundForgeRestoreGen &&
          typeof env.operationId === "string" &&
          env.operationId &&
          typeof env.verb === "string" &&
          env.verb &&
          typeof env.restoreGeneration === "string"
        ) {
          const recovered: PersistedForgeLostOp = {
            sessionId: typeof env.sessionId === "string" && env.sessionId ? env.sessionId : null,
            method: env.method,
            verb: env.verb,
            cmd: {
              operationId: env.operationId,
              restoreGeneration: env.restoreGeneration,
              method: env.method,
            },
            runId: typeof env.runId === "string" && env.runId ? env.runId : null,
            createdAt: typeof env.createdAt === "number" ? env.createdAt : Date.now(),
            indexOnly: true,
            storageScopeId: env.storageScopeId,
          };
          inMemoryLostOps.set(memKey, recovered);
          return recovered;
        }
      }
    } catch {
      // Ignore parse error.
    }
  }

  return null;
}

export function writeLocalForgeLostOp(
  method: string,
  sessionId: string | null,
  record: PersistedForgeLostOp | undefined,
): void {
  const memKey = forgeLostOpStorageKey(method, sessionId);
  if (record === undefined) {
    const previous = inMemoryLostOps.get(memKey) ?? getPanelDraft<PersistedForgeLostOp>(memKey, { persist: true });
    const operationId = previous?.cmd.operationId;
    inMemoryLostOps.delete(memKey);
    if (
      typeof window !== "undefined" &&
      boundForgeInstanceId !== null &&
      boundForgeRestoreGen !== null
    ) {
      const lsKey = buildLocalLostOpKey(
        observedForgeLoginScope,
        boundForgeInstanceId,
        boundForgeRestoreGen,
        method,
        sessionId,
      );
      try {
        if (operationId) {
          window.localStorage.removeItem(lsKey + ":" + encodeURIComponent(operationId));
          const legacy = window.localStorage.getItem(lsKey);
          if (legacy && JSON.parse(legacy)?.operationId === operationId) window.localStorage.removeItem(lsKey);
        }
      } catch {
        // Ignore removal error.
      }
    }
    setPanelDraft<PersistedForgeLostOp | undefined>(memKey, undefined, {
      persist: true,
      expectedSession: panelSession(),
    });
    return;
  }

  if (record.cmd.restoreGeneration !== boundForgeRestoreGen ||
      (record.storageScopeId ?? boundForgeInstanceId) !== boundForgeInstanceId) return;
  record = { ...record, storageScopeId: boundForgeInstanceId };
  inMemoryLostOps.set(memKey, record);
  setPanelDraft<PersistedForgeLostOp | undefined>(memKey, record, {
    persist: true,
    expectedSession: panelSession(),
  });

  // Persist ONLY the minimal receipt-lookup index to localStorage (no full command or draft text).
  const scopeId = record.storageScopeId ?? boundForgeInstanceId;
  if (typeof window !== "undefined" && scopeId && typeof record.cmd.restoreGeneration === "string") {
    const lsKey = buildLocalLostOpKey(
      observedForgeLoginScope,
      scopeId,
      record.cmd.restoreGeneration,
      method,
      sessionId,
    );
    const envelope: LocalStorageLostOpEnvelope = {
      v: 1,
      operationId: record.cmd.operationId,
      verb: record.verb,
      method: record.method,
      sessionId: record.sessionId,
      runId: record.runId,
      restoreGeneration: record.cmd.restoreGeneration,
      createdAt: record.createdAt,
      storageScopeId: scopeId,
    };
    try {
      window.localStorage.setItem(lsKey + ":" + encodeURIComponent(record.cmd.operationId), JSON.stringify(envelope));
    } catch {
      // Non-fatal: exact copy remains in memory & sessionStorage.
    }
  }
}

export function readForgeExtractRecovery(): ForgeExtractRecovery | null {
  if (typeof window === "undefined") return null;
  const scopeId = boundForgeInstanceId ?? "legacy";
  const gen = boundForgeRestoreGen ?? "";
  const key = `${FORGE_LS_PREFIX}extract:${encodeURIComponent(observedForgeLoginScope)}:${encodeURIComponent(scopeId)}:${encodeURIComponent(gen)}`;
  try {
    const raw =
      boundForgeInstanceId !== null
        ? window.localStorage.getItem(key)
        : window.sessionStorage.getItem(key);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<ForgeExtractRecovery>;
    if (!parsed || typeof parsed !== "object") return null;
    return {
      draftId: typeof parsed.draftId === "string" && parsed.draftId ? parsed.draftId : null,
      styleId: typeof parsed.styleId === "string" && parsed.styleId ? parsed.styleId : null,
      jobId: typeof parsed.jobId === "string" && parsed.jobId ? parsed.jobId : null,
      segment: parsed.segment === "evidence" ? "evidence" : "source",
      updatedAt: typeof parsed.updatedAt === "number" ? parsed.updatedAt : Date.now(),
    };
  } catch {
    return null;
  }
}

export function writeForgeExtractRecovery(recovery: ForgeExtractRecovery | null): void {
  if (typeof window === "undefined") return;
  const scopeId = boundForgeInstanceId ?? "legacy";
  const gen = boundForgeRestoreGen ?? "";
  const key = `${FORGE_LS_PREFIX}extract:${encodeURIComponent(observedForgeLoginScope)}:${encodeURIComponent(scopeId)}:${encodeURIComponent(gen)}`;
  try {
    const storage = boundForgeInstanceId !== null ? window.localStorage : window.sessionStorage;
    if (!recovery) storage.removeItem(key);
    else storage.setItem(key, JSON.stringify(recovery));
  } catch {
    // Non-fatal.
  }
}

export function rememberForgeReturnPoint(point: ForgeReturnPoint | null): void {
  if (typeof window === "undefined") return;
  try {
    if (!point) {
      window.sessionStorage.removeItem(FORGE_RETURN_POINT_KEY);
    } else {
      window.sessionStorage.setItem(
        FORGE_RETURN_POINT_KEY,
        JSON.stringify({ login: observedForgeLoginScope, point }),
      );
    }
  } catch {
    // Non-fatal.
  }
}

export function peekForgeReturnPoint(): ForgeReturnPoint | null {
  if (typeof window === "undefined") return null;
  try {
    const raw = window.sessionStorage.getItem(FORGE_RETURN_POINT_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as { login?: string; point?: ForgeReturnPoint };
    if (parsed.login !== observedForgeLoginScope || !parsed.point?.route) return null;
    return parsed.point;
  } catch {
    return null;
  }
}

export function consumeForgeReturnPoint(): ForgeReturnPoint | null {
  const point = peekForgeReturnPoint();
  rememberForgeReturnPoint(null);
  return point;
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

function mergeHeadersWithInstance(
  existing: Options["headers"] | undefined,
  instanceId: string | null,
): Record<string, string> | undefined {
  const out: Record<string, string> = {};
  if (existing) {
    if (existing instanceof Headers) {
      existing.forEach((val, key) => {
        out[key] = val;
      });
    } else if (Array.isArray(existing)) {
      for (const [key, val] of existing) {
        out[key] = val;
      }
    } else {
      for (const [key, val] of Object.entries(existing)) {
        if (typeof val === "string") out[key] = val;
      }
    }
  }
  if (instanceId && !out["X-Forge-Instance"] && !out["x-forge-instance"]) {
    out["X-Forge-Instance"] = instanceId;
  }
  return Object.keys(out).length > 0 ? out : undefined;
}

function withForgeInstanceHeader(options?: Options): Options {
  const headers = mergeHeadersWithInstance(options?.headers, boundForgeInstanceId);
  return headers ? { ...options, headers } : { ...options };
}

export const forgeApi: {
  library(
    params?: { method?: string | null; cursor?: string | null; deleted?: boolean },
    options?: Options,
  ): Promise<ForgeLibrary>;
  get(id: string, options?: Options): Promise<ForgeSession>;
  step(
    id: string,
    stepId: string,
    range?: { start?: number; end?: number },
    options?: Options,
  ): Promise<ForgeStep>;
  loadFullStep(id: string, stepId: string, options?: Options): Promise<ForgeStep>;
  operation(
    operationId: string,
    restoreGeneration?: string | null,
    options?: Options,
  ): Promise<ForgeReceipt | null>;
  preview(id: string, cmd: ForgeCommand, options?: Options): Promise<ForgePreview>;
  create(cmd: ForgeCommand, options?: Options): Promise<ForgeReceipt>;
  mutate(
    id: string | null,
    verb: string,
    cmd: ForgeCommand,
    runId?: string | null,
    options?: Options,
  ): Promise<ForgeReceipt>;
  publicTasks(options?: Options): Promise<DistillTrialTask[]>;
} & ForgeApiAdditions = {
  async clientContext(options?: Options): Promise<ForgeClientContext> {
    const raw = await api.get<ForgeClientContext>("distill/sessions/client-context", {
      cache: "no-store",
      ...NO_RETRY,
      ...options,
    });
    if (!raw?.storageScopeId?.trim() || typeof raw.restoreGeneration !== "string") {
      throw new ApiError("Invalid forge context", 502, "invalid_client_context");
    }
    return normalizeForgeClientContext(raw);
  },

  async methodStatus(options?: Options): Promise<ForgeMethodStatus> {
    const raw = await api.get<ForgeMethodStatus>(
      "distill/sessions/method-status",
      withForgeInstanceHeader({
        cache: "no-store",
        ...NO_RETRY,
        ...options,
      }),
    );
    return normalizeForgeMethodStatus(raw);
  },

  async presentation(lang: string, options?: Options): Promise<ForgeDictionary> {
    const normalizedLang = lang.toLowerCase().startsWith("zh") ? "zh-CN" : "en-US";
    const raw = await api.get<ForgeDictionary>(
      `distill/sessions/presentation?lang=${encodeURIComponent(normalizedLang)}`,
      withForgeInstanceHeader({
        cache: "no-store",
        ...NO_RETRY,
        ...options,
      }),
    );
    return normalizeForgeDictionary(raw);
  },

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
      withForgeInstanceHeader({ cache: "no-store", ...options }),
    );
    return normalizeForgeLibrary(raw);
  },

  async get(id: string, options?: Options): Promise<ForgeSession> {
    const raw = await api.get<ForgeSession>(
      `distill/sessions/${encodeURIComponent(id)}`,
      withForgeInstanceHeader({ cache: "no-store", ...options }),
    );
    return normalizeForgeSession(raw);
  },

  async steps(
    id: string,
    afterSeq = 0,
    options?: Options,
    includeRunning = false,
  ): Promise<ForgeStep[]> {
    const search = new URLSearchParams();
    if (afterSeq > 0) search.set("afterSeq", String(afterSeq));
    if (includeRunning) search.set("includeRunning", "true");
    const qs = search.toString();
    const raw = await api.get<ForgeStep[]>(
      `distill/sessions/${encodeURIComponent(id)}/steps${qs ? `?${qs}` : ""}`,
      withForgeInstanceHeader({ cache: "no-store", ...options }),
    );
    return Array.isArray(raw) ? raw.map(normalizeForgeStep) : [];
  },

  async liveTail(
    id: string,
    runId: string,
    stepId: string,
    generation: string,
    options?: Options,
  ): Promise<ForgeLiveTail> {
    const search = new URLSearchParams();
    search.set("runId", runId);
    search.set("restoreGeneration", generation ?? "");
    const raw = await api.get<ForgeLiveTail>(
      `distill/sessions/${encodeURIComponent(id)}/steps/${encodeURIComponent(stepId)}/live?${search.toString()}`,
      withForgeInstanceHeader({ cache: "no-store", ...NO_RETRY, ...options }),
    );
    return normalizeForgeLiveTail(raw);
  },

  async projectResult(
    id: string,
    request: ForgeProjectionRequest,
    options?: Options,
  ): Promise<ForgeProjection> {
    const body: ForgeProjectionRequest = {
      ...request,
      command: buildCommandBody(request.command),
    };
    const raw = await api.post<ForgeProjection>(
      `distill/sessions/${encodeURIComponent(id)}/project`,
      body,
      withForgeInstanceHeader({ cache: "no-store", ...NO_RETRY, ...options }),
    );
    return normalizeForgeProjection(raw);
  },

  async saveVisible(
    id: string,
    request: ForgeProjectionRequest,
    options?: Options,
  ): Promise<ForgeReceipt> {
    const body: ForgeProjectionRequest = {
      ...request,
      command: buildCommandBody(request.command),
    };
    const raw = await api.post<ForgeReceipt>(
      `distill/sessions/${encodeURIComponent(id)}/save-visible`,
      body,
      withForgeInstanceHeader({ cache: "no-store", ...NO_RETRY_NO_TIMEOUT, ...options }),
    );
    return normalizeForgeReceipt(raw);
  },

  async analysisFreshness(
    id: string,
    cmd: ForgeCommand,
    options?: Options,
  ): Promise<ForgeFreshness> {
    const raw = await api.post<ForgeFreshness>(
      `distill/sessions/${encodeURIComponent(id)}/analysis-freshness`,
      buildCommandBody(cmd),
      withForgeInstanceHeader({ cache: "no-store", ...NO_RETRY, ...options }),
    );
    return normalizeForgeFreshness(raw);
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
      withForgeInstanceHeader({ cache: "no-store", ...options }),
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
    // Continuation pages only append text; preserve first page's assessment and suggestedName.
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
        withForgeInstanceHeader({ cache: "no-store", ...NO_RETRY, ...options }),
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
      withForgeInstanceHeader({ cache: "no-store", ...NO_RETRY_NO_TIMEOUT, ...options }),
    );
    return normalizeForgePreview(raw);
  },

  async create(cmd: ForgeCommand, options?: Options): Promise<ForgeReceipt> {
    const raw = await api.post<ForgeReceipt>(
      "distill/sessions",
      buildCommandBody(cmd),
      withForgeInstanceHeader({ cache: "no-store", ...NO_RETRY, ...options }),
    );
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
    const baseOpts = LONG_MUTATION_VERBS.has(verb)
      ? { cache: "no-store" as const, ...NO_RETRY_NO_TIMEOUT, ...options }
      : { cache: "no-store" as const, ...NO_RETRY, ...options };
    const requestOpts = withForgeInstanceHeader(baseOpts);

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
    const raw = await api.get<DistillTrialTask[]>(
      "distill/sessions/tasks",
      withForgeInstanceHeader({
        cache: "no-store",
        ...options,
      }),
    );
    return Array.isArray(raw) ? raw : [];
  },
};

// ---- Shared Action & Bottom-Bar Resolution ----

export interface ForgeMissingTarget {
  sectionId: string;
  itemId?: string | null;
}

export interface ForgeAction {
  label: string;
  verb: string;
  command: Partial<ForgeCommand>;
  missingTarget?: ForgeMissingTarget | null;
  hint?: string | null;
}

export type ForgeBarState =
  | { kind: "ready"; count: number | null; reusable: number }
  | { kind: "missing"; target: ForgeMissingTarget; hint: string }
  | { kind: "running"; runId: string; total: number; stepId: string | null; stepKind: string };

export interface ForgeResolvedActions {
  primary: ForgeAction;
  secondary: ForgeAction[];
  status: ForgeBarState;
  previews: ForgeAction[];
  activeResultStep: ForgeStep | null;
  activeAnalysisStep: ForgeStep | null;
  savedStyleId: string | null;
}

export function resolveActiveResultStep(
  steps: readonly ForgeStep[],
  draft: ForgeDraft,
  explicitStepId?: string | null,
): ForgeStep | null {
  const isCandidate = (s: ForgeStep): boolean => {
    if (s.status !== "done" && s.status !== "partial") return false;
    const out = s.output;
    if (!out) return false;
    if (out.style && out.style.blocks.length > 0) return true;
    const isComposeKind =
      s.kind === "compose" ||
      s.kind === "revise" ||
      s.kind === "revise_and_retest" ||
      s.kind === "edit" ||
      s.kind === "apply";
    return isComposeKind && out.text.trim().length > 0;
  };

  if (explicitStepId) {
    const exact = steps.find((s) => s.id === explicitStepId && isCandidate(s));
    if (exact) return exact;
  }
  if (draft.resultId) {
    const byDraft = steps.find((s) => s.id === draft.resultId && isCandidate(s));
    if (byDraft) return byDraft;
  }
  for (let i = steps.length - 1; i >= 0; i -= 1) {
    if (isCandidate(steps[i])) return steps[i];
  }
  return null;
}

export function resolveActiveAnalysisStep(
  steps: readonly ForgeStep[],
  draft: ForgeDraft,
  kinds: readonly string[],
  explicitStepId?: string | null,
): ForgeStep | null {
  const kindSet = new Set(kinds);
  const isUsable = (s: ForgeStep): boolean => {
    if (!kindSet.has(s.kind)) return false;
    if (s.status !== "done" && s.status !== "partial") return false;
    if (!s.output) return false;
    const assessment = assessForgeStep(s);
    return assessment.canUseAnalysis || assessment.canConcludeEmpty || assessment.usableItemIds.length > 0;
  };
  if (explicitStepId) {
    const exact = steps.find((s) => s.id === explicitStepId && isUsable(s));
    if (exact) return exact;
  }
  if (draft.analysisId) {
    const byDraft = steps.find((s) => s.id === draft.analysisId && isUsable(s));
    if (byDraft) return byDraft;
  }
  for (let i = steps.length - 1; i >= 0; i -= 1) {
    if (isUsable(steps[i])) return steps[i];
  }
  return null;
}

function defaultRerunAction(method: ForgeMethod, activeResult: ForgeStep | null): Partial<ForgeCommand> {
  const kind = activeResult?.kind;
  if (kind === "compose" || kind === "revise" || kind === "revise_and_retest") {
    return { action: kind };
  }
  switch (method) {
    case "heart":
    case "blend":
      return { action: "compose" };
    case "condense":
    case "generalize":
    case "branch":
    case "feedback":
      return { action: "revise" };
    case "temper":
      return { action: "revise_and_retest" };
    case "compare":
      return { action: "compare" };
    case "extract":
      return { action: "find_evidence" };
  }
}

export function resolveForgeActions(params: {
  method: ForgeMethod;
  draft: ForgeDraft;
  steps: readonly ForgeStep[];
  activeRunId: string | null;
  work: ForgeWorkCopy;
  inputWork: ForgeWorkCopy;
  projection: ForgeProjection | null;
  freshness: ForgeFreshness | null;
  preview: ForgePreview | null;
  zh: boolean;
  editingInputOverride?: boolean;
}): ForgeResolvedActions {
  const {
    method,
    draft,
    steps,
    activeRunId,
    work,
    inputWork,
    projection,
    freshness,
    preview,
    zh,
    editingInputOverride = false,
  } = params;

  const preferredSelectedStepId = inputWork.selectedStepId ?? work.selectedStepId ?? null;
  const activeResultStep = resolveActiveResultStep(steps, draft, preferredSelectedStepId);
  const analysisKinds =
    method === "blend"
      ? ["analyze_blend"]
      : method === "compare"
        ? ["compare"]
        : method === "temper"
          ? ["diagnose"]
          : [];
  const activeAnalysisStep =
    analysisKinds.length > 0
      ? resolveActiveAnalysisStep(steps, draft, analysisKinds, preferredSelectedStepId)
      : null;

  // 1. Active running state always takes priority.
  const activeSteps = steps.filter((s) => isForgeStepActive(s.status));
  if (activeRunId || activeSteps.length > 0) {
    const currentStep = activeSteps[activeSteps.length - 1] ?? null;
    const total = activeSteps.reduce((acc, s) => acc + Math.max(0, s.total), 0);
    return {
      primary: {
        label: zh ? "停止" : "Stop",
        verb: "stop",
        command: {},
      },
      secondary: [],
      status: {
        kind: "running",
        runId: activeRunId ?? currentStep?.runId ?? "",
        total,
        stepId: currentStep?.id ?? null,
        stepKind: currentStep?.kind ?? "",
      },
      previews: [],
      activeResultStep,
      activeAnalysisStep,
      savedStyleId: null,
    };
  }

  const readyStatus = (estimatedCount: number | null): ForgeBarState => ({
    kind: "ready",
    count: preview ? preview.count : estimatedCount,
    reusable: preview ? preview.reusable : 0,
  });

  const makeMissing = (
    primary: Omit<ForgeAction, "missingTarget" | "hint">,
    target: ForgeMissingTarget,
    hint: string,
    secondary: ForgeAction[] = [],
  ): ForgeResolvedActions => ({
    primary: { ...primary, missingTarget: target, hint },
    secondary,
    status: { kind: "missing", target, hint },
    previews: secondary.filter((a) => a.verb === "runs" && !a.missingTarget),
    activeResultStep,
    activeAnalysisStep,
    savedStyleId: null,
  });

  const makeReady = (
    primary: ForgeAction,
    secondary: ForgeAction[],
    estimatedCount: number | null,
    savedStyleId: string | null = null,
  ): ForgeResolvedActions => {
    const previews = [primary, ...secondary].filter((a) => a.verb === "runs" && !a.missingTarget);
    return {
      primary,
      secondary,
      status: readyStatus(estimatedCount),
      previews,
      activeResultStep,
      activeAnalysisStep,
      savedStyleId,
    };
  };

  // Helper: detect empty block selection on any source
  const hasEmptySourceSelection = inputWork.emptySourceIndexes.length > 0;
  const hasValidStyleSource =
    !hasEmptySourceSelection &&
    draft.sources.some((s) => (s.kind ?? "style") === "style" && Boolean(s.styleId));

  // 2. Result view (when a result step exists and user is not editing input/running new analysis)
  const isPureResultMethod =
    method === "heart" ||
    method === "condense" ||
    method === "generalize" ||
    method === "branch" ||
    method === "feedback" ||
    method === "blend" ||
    method === "temper";

  const showResultBar =
    isPureResultMethod &&
    activeResultStep !== null &&
    !editingInputOverride &&
    // In blend/temper, if an analysis/diagnosis newer than the result exists, show analysis actions instead.
    !(
      (method === "blend" || method === "temper") &&
      activeAnalysisStep &&
      activeAnalysisStep.seq > activeResultStep.seq
    );

  if (showResultBar && activeResultStep) {
    // Trial tab inside Result section (activeTab === 2)
    if (work.activeTab === 2) {
      const allTaskIds = draft.tasks.map((t) => t.id);
      const chosenTasks =
        work.retestTaskIds !== null
          ? work.retestTaskIds.filter((id) => allTaskIds.includes(id))
          : allTaskIds;
      if (chosenTasks.length === 0) {
        return makeMissing(
          {
            label: zh ? "试写一段" : "Run trial",
            verb: "runs",
            command: { action: "write", stepId: activeResultStep.id, taskIds: [] },
          },
          { sectionId: "tasks" },
          zh ? "先选或加一道试写题目" : "Select or add a trial task first",
        );
      }
      const writeAct: ForgeAction = {
        label: zh ? "试写一段" : "Run trial",
        verb: "runs",
        command: { action: "write", stepId: activeResultStep.id, taskIds: chosenTasks },
      };
      const secondary: ForgeAction[] = activeResultStep.original
        ? [
            {
              label: zh ? "和原稿对着看" : "Compare original",
              verb: "runs",
              command: { action: "write_original", stepId: activeResultStep.id, taskIds: chosenTasks },
            },
          ]
        : [];
      return makeReady(writeAct, secondary, chosenTasks.length);
    }

    const assessment = assessForgeStep(activeResultStep);
    const rerunCmd = defaultRerunAction(method, activeResultStep);
    const rerunAction: ForgeAction = {
      label: zh ? "再炼一次" : "Run again",
      verb: "runs",
      command:
        method === "blend" && activeAnalysisStep
          ? { ...rerunCmd, stepId: activeAnalysisStep.id }
          : rerunCmd,
    };

    const hasPendingEdits = Object.keys(work.editsByBlock).length > 0;
    const isSavedAndUnchanged = Boolean(
      work.savedStyleId &&
        (projection
          ? work.savedDigest === projection.digest
          : !hasPendingEdits && work.selectedIds === null && !work.originalFormat),
    );

    if (isSavedAndUnchanged && work.savedStyleId) {
      return makeReady(
        {
          label: zh ? "给助手用" : "Use in assistant",
          verb: "assistant",
          command: { targetId: work.savedStyleId },
        },
        [rerunAction],
        null,
        work.savedStyleId,
      );
    }

    if (assessment.canSave) {
      const saveAct: ForgeAction = {
        label: zh ? "存入文风库" : "Save to library",
        verb: "save-visible",
        command: { stepId: activeResultStep.id },
      };
      if (work.conflictBlockIds.length > 0) {
        return makeMissing(
          saveAct,
          { sectionId: "result" },
          zh ? "先处理同块手改和取舍的冲突" : "Resolve conflicting block edits first",
          [rerunAction],
        );
      }
      return makeReady(saveAct, [rerunAction], null);
    }

    const hasRawText =
      (work.editsByBlock.unclassified ?? activeResultStep.output?.text ?? "").trim().length > 0;
    return makeReady(
      {
        label: hasRawText
          ? zh
            ? "另存为可编辑文风"
            : "Save text as style"
          : zh
            ? "新建空白文风"
            : "Create blank style",
        verb: "copy-draft",
        command: { stepId: activeResultStep.id },
      },
      [rerunAction],
      null,
    );
  }

  // 3. Per-method pre-result / analysis actions
  switch (method) {
    case "heart": {
      const likedKeys = new Set<string>();
      for (const c of draft.choices) {
        if (c.choice === "like") {
          likedKeys.add(`${c.stepId ?? ""}:${c.id}`);
        }
      }
      const likedCount = likedKeys.size;
      const hasExploredPieces = steps.some(
        (s) => s.kind === "explore" && (s.output?.pieces.length ?? 0) > 0,
      );
      const hasInput =
        draft.intent.trim().length > 0 || draft.direction.trim().length > 0 || likedCount > 0;

      // Commander Note #8:
      // No pieces yet -> primary "生成文风", secondary "先试几段"
      // Has pieces -> primary "用留住的 N 段生成" (or "生成文风" when 0 liked), secondary "再试一轮"
      if (!hasExploredPieces) {
        const composeAct: ForgeAction = {
          label: zh ? "生成文风" : "Generate style",
          verb: "runs",
          command: { action: "compose" },
        };
        const exploreAct: ForgeAction = {
          label: zh ? "先试几段" : "Try a few excerpts",
          verb: "runs",
          command: { action: "explore" },
        };
        if (!hasInput) {
          return makeMissing(
            composeAct,
            { sectionId: "intent" },
            zh ? "先写一句想要的感觉" : "Describe the feeling you want first",
            [{ ...exploreAct, missingTarget: { sectionId: "intent" }, hint: zh ? "先写一句想要的感觉" : "Describe the feeling you want first" }],
          );
        }
        return makeReady(composeAct, [exploreAct], 1);
      }

      const composeLabel =
        likedCount > 0
          ? zh
            ? `用留住的 ${likedCount} 段生成`
            : `Generate from ${likedCount} kept`
          : zh
            ? "生成文风"
            : "Generate style";
      const composeAct: ForgeAction = {
        label: composeLabel,
        verb: "runs",
        command: { action: "compose" },
      };
      const retryExploreAct: ForgeAction = {
        label: zh ? "再试一轮" : "Try another round",
        verb: "runs",
        command: { action: "explore" },
      };
      if (!hasInput) {
        return makeMissing(
          composeAct,
          { sectionId: "intent" },
          zh ? "先写一句想要的感觉" : "Describe the feeling you want first",
          [retryExploreAct],
        );
      }
      return makeReady(composeAct, [retryExploreAct], 1);
    }

    case "extract": {
      const hasStyle = draft.sources.some((s) => (s.kind ?? "style") === "style" && Boolean(s.styleId));
      const hasMaterial = draft.sources.some(
        (s) =>
          Boolean(s.jobId) ||
          Boolean(s.materialId) ||
          ((s.kind === "prose" || s.kind === "text") && (s.text ?? "").trim().length > 0),
      );
      const goSource: ForgeAction = {
        label: zh ? "去选材" : "Select book",
        verb: "source",
        command: {},
      };
      const findAct: ForgeAction = {
        label: zh ? "找原句" : "Find quotes",
        verb: "runs",
        command: { action: "find_evidence" },
      };
      if (!hasStyle || !hasMaterial || hasEmptySourceSelection) {
        return makeMissing(
          findAct,
          { sectionId: "sources" },
          !hasStyle
            ? zh
              ? "先选一份要查原句的文风"
              : "Pick a style first"
            : zh
              ? "先选对应的原稿或提炼记录"
              : "Pick a source text or extraction job",
          [goSource],
        );
      }
      return makeReady(findAct, [goSource], 1);
    }

    case "blend": {
      const firstIsStyle =
        draft.sources.length > 0 &&
        (draft.sources[0].kind ?? "style") === "style" &&
        Boolean(draft.sources[0].styleId);
      const hasEnough = firstIsStyle && draft.sources.length >= 2 && !hasEmptySourceSelection;
      const analyzeAct: ForgeAction = {
        label: zh ? "开始分析" : "Analyze blend",
        verb: "runs",
        command: { action: "analyze_blend" },
      };
      if (!hasEnough) {
        return makeMissing(
          analyzeAct,
          { sectionId: "sources" },
          !firstIsStyle
            ? zh
              ? "先把一份文风设为主稿"
              : "Set a style as the primary draft first"
            : hasEmptySourceSelection
              ? zh
                ? "有材料未选任何部分，请检查材料范围"
                : "A source has no blocks selected"
              : zh
                ? "再加至少一份要融入的材料"
                : "Add at least one more source to blend",
        );
      }

      if (!activeAnalysisStep) {
        return makeReady(analyzeAct, [], 1);
      }

      const reAnalyzeAct: ForgeAction = {
        label: zh ? "重新比较" : "Re-analyze",
        verb: "runs",
        command: { action: "analyze_blend" },
      };

      if (freshness && !freshness.fresh) {
        return makeReady(
          {
            label: zh ? "重新分析" : "Re-analyze",
            verb: "runs",
            command: { action: "analyze_blend" },
          },
          [],
          1,
        );
      }

      const usableBlendIds = new Set(assessForgeStep(activeAnalysisStep).usableItemIds);
      const items = (activeAnalysisStep.output?.items ?? []).filter((it) =>
        usableBlendIds.has(it.id),
      );
      const majorItems = items.filter((it) => it.kind === "major");
      const unresolved = majorItems.filter((item) => {
        const choice = draft.choices.find(
          (c) => c.stepId === activeAnalysisStep.id && c.id === item.id,
        );
        if (!choice || !choice.choice) return true;
        if (choice.choice === "custom" && !(choice.comment ?? "").trim()) return true;
        return false;
      });

      const composeAct: ForgeAction = {
        label: zh ? "生成新稿" : "Generate draft",
        verb: "runs",
        command: { action: "compose", stepId: activeAnalysisStep.id },
      };

      if (unresolved.length > 0) {
        return makeMissing(
          composeAct,
          { sectionId: "decision", itemId: unresolved[0].id },
          zh
            ? `还有 ${unresolved.length} 处没选，去看`
            : `${unresolved.length} conflict(s) left to decide`,
          [reAnalyzeAct],
        );
      }
      return makeReady(composeAct, [reAnalyzeAct], 1);
    }

    case "condense": {
      const act: ForgeAction = {
        label: zh ? "开始精炼" : "Condense",
        verb: "runs",
        command: { action: "revise" },
      };
      if (!hasValidStyleSource) {
        return makeMissing(
          act,
          { sectionId: "sources" },
          hasEmptySourceSelection
            ? zh
              ? "请至少勾选文风里的一个部分"
              : "Select at least one block in the source style"
            : zh
              ? "先选一份要精炼的文风"
              : "Choose a style to condense first",
        );
      }
      return makeReady(act, [], 1);
    }

    case "generalize": {
      const act: ForgeAction = {
        label: zh ? "开始化炼" : "Generalize",
        verb: "runs",
        command: { action: "revise" },
      };
      if (!hasValidStyleSource) {
        return makeMissing(
          act,
          { sectionId: "sources" },
          hasEmptySourceSelection
            ? zh
              ? "请至少勾选文风里的一个部分"
              : "Select at least one block in the source style"
            : zh
              ? "先选一份要化炼的文风"
              : "Choose a style to generalize first",
        );
      }
      return makeReady(act, [], 1);
    }

    case "branch": {
      const act: ForgeAction = {
        label: zh ? "生成分支" : "Create branch",
        verb: "runs",
        command: { action: "revise" },
      };
      if (!hasValidStyleSource) {
        return makeMissing(
          act,
          { sectionId: "sources" },
          zh ? "先选一份母稿文风" : "Choose a base style first",
        );
      }
      const effectiveDirection = draft.direction.trim() || draft.intent.trim();
      if (!effectiveDirection) {
        return makeMissing(
          act,
          { sectionId: "direction" },
          zh ? "先写想变的方向" : "Describe the direction for this branch",
        );
      }
      return makeReady(act, [], 1);
    }

    case "feedback": {
      const hasTarget = hasValidStyleSource || activeResultStep !== null;
      const hasProse =
        draft.sources.some(
          (s) => (s.kind === "prose" || s.kind === "text") && (s.text ?? "").trim().length > 0,
        ) || steps.some((s) => (s.kind === "write" || s.kind === "rewrite") && (s.output?.text ?? "").trim().length > 0);
      const deriveAct: ForgeAction = {
        label: zh ? "用这段正文出题" : "Derive task from prose",
        verb: "runs",
        command: { action: "derive_task" },
      };

      if (!hasTarget && hasProse) {
        return makeReady(deriveAct, [], 1);
      }
      if (!hasTarget) {
        return makeMissing(
          {
            label: zh ? "按意见改" : "Revise from feedback",
            verb: "runs",
            command: { action: "revise" },
          },
          { sectionId: "sources" },
          zh ? "先选一份要改的文风" : "Choose a style to revise first",
        );
      }

      const feedbackCount =
        draft.marks.filter(
          (m) =>
            m.kind === "comment" ||
            m.kind === "keep" ||
            m.kind === "delete" ||
            (m.comment ?? "").trim().length > 0,
        ).length + (draft.feedback.trim() ? 1 : 0);

      const reviseAct: ForgeAction = {
        label:
          feedbackCount > 0
            ? zh
              ? `按 ${feedbackCount} 条意见改`
              : `Revise (${feedbackCount} note${feedbackCount > 1 ? "s" : ""})`
            : zh
              ? "按意见改"
              : "Revise from feedback",
        verb: "runs",
        command: { action: "revise" },
      };

      if (!hasFeedback(draft)) {
        return makeMissing(
          reviseAct,
          { sectionId: "feedback" },
          zh ? "先点一句，说说喜欢或想改" : "Tap a sentence or write feedback first",
          hasProse ? [deriveAct] : [],
        );
      }
      return makeReady(reviseAct, hasProse ? [deriveAct] : [], 1);
    }

    case "compare": {
      const styleSourceCount = draft.sources.filter(
        (s) => (s.kind ?? "style") === "style" && Boolean(s.styleId),
      ).length;
      const compareAct: ForgeAction = {
        label: activeAnalysisStep
          ? zh
            ? "重新比较"
            : "Compare again"
          : zh
            ? "开始对比"
            : "Compare styles",
        verb: "runs",
        command: { action: "compare" },
      };
      if (styleSourceCount < 2 || hasEmptySourceSelection) {
        return makeMissing(
          compareAct,
          { sectionId: "sources" },
          zh ? "先选至少两份文风" : "Choose at least two styles to compare",
        );
      }

      const allTaskIds = draft.tasks.map((t) => t.id);
      const chosenTaskIds =
        work.retestTaskIds !== null
          ? work.retestTaskIds.filter((id) => allTaskIds.includes(id))
          : allTaskIds;
      const writeAct: ForgeAction = {
        label: zh ? "同题写一段" : "Write same prompt",
        verb: "runs",
        command: {
          action: "write",
          taskIds: chosenTaskIds,
        },
      };

      // Same-task trial tab active in CompareWorkspace (activeTab === 1)
      if (inputWork.activeTab === 1) {
        if (chosenTaskIds.length === 0) {
          return makeMissing(
            writeAct,
            { sectionId: "tasks" },
            zh ? "先选或加一道试写题目" : "Select or add a trial task first",
            [compareAct],
          );
        }
        return makeReady(writeAct, [compareAct], chosenTaskIds.length * styleSourceCount);
      }

      const usableCompareIds = new Set(
        activeAnalysisStep ? assessForgeStep(activeAnalysisStep).usableItemIds : [],
      );
      const validItemIds = new Set(
        (activeAnalysisStep?.output?.items ?? [])
          .filter((it) => usableCompareIds.has(it.id))
          .map((it) => it.id),
      );
      const validTransferIds = work.transferIds.filter((id) => validItemIds.has(id));
      const writeSec: ForgeAction[] = chosenTaskIds.length > 0 ? [writeAct] : [];

      if (activeAnalysisStep && validTransferIds.length > 0) {
        return makeReady(
          {
            label: zh
              ? `把 ${validTransferIds.length} 项送去合炼`
              : `Send ${validTransferIds.length} to Blend`,
            verb: "transfer",
            command: { stepId: activeAnalysisStep.id, itemIds: validTransferIds },
          },
          [...writeSec, compareAct],
          null,
        );
      }
      return makeReady(compareAct, writeSec, 1);
    }

    case "temper": {
      const hasTarget = hasValidStyleSource || activeResultStep !== null;
      if (!hasTarget) {
        return makeMissing(
          {
            label: zh ? "出几道考题" : "Generate tasks",
            verb: "runs",
            command: { action: "generate_tasks" },
          },
          { sectionId: "sources" },
          zh ? "先选一份要考验的文风" : "Choose a style to test first",
        );
      }

      if (draft.tasks.length === 0) {
        return makeReady(
          {
            label: zh ? "出几道考题" : "Generate tasks",
            verb: "runs",
            command: { action: "generate_tasks" },
          },
          [],
          1,
        );
      }

      const allTaskIds = draft.tasks.map((t) => t.id);
      if (activeAnalysisStep) {
        if (freshness && !freshness.fresh) {
          return makeReady(
            {
              label: zh ? "重新诊断" : "Re-diagnose",
              verb: "runs",
              command: { action: "diagnose", stepId: activeAnalysisStep.parentId },
            },
            [],
            1,
          );
        }
        const usableFindingIds = new Set(assessForgeStep(activeAnalysisStep).usableItemIds);
        const validFindingIds = new Set(
          (activeAnalysisStep.output?.items ?? [])
            .filter((it) => it.kind === "finding" && usableFindingIds.has(it.id))
            .map((it) => it.id),
        );
        const approved = work.approvedIds.filter((id) => validFindingIds.has(id));
        const retest =
          work.retestTaskIds !== null
            ? work.retestTaskIds.filter((id) => allTaskIds.includes(id))
            : allTaskIds;
        const reDiagAct: ForgeAction = {
          label: zh ? "重新诊断" : "Re-diagnose",
          verb: "runs",
          command: { action: "diagnose", stepId: activeAnalysisStep.parentId },
        };

        if (approved.length === 0 && retest.length === 0) {
          return makeMissing(
            {
              label: zh ? "改这些并重写" : "Revise & retest",
              verb: "runs",
              command: { action: "revise_and_retest", stepId: activeAnalysisStep.id },
            },
            { sectionId: validFindingIds.size > 0 ? "finding" : "tasks" },
            zh ? "先勾要改的地方，或选要复测的考题" : "Approve a finding or pick retest tasks",
            [reDiagAct],
          );
        }

        const label =
          approved.length > 0 && retest.length > 0
            ? zh
              ? `改这 ${approved.length} 处，再写一遍`
              : `Fix ${approved.length} & retest`
            : approved.length > 0
              ? zh
                ? `改这 ${approved.length} 处`
                : `Fix ${approved.length} issue(s)`
              : zh
                ? "不改，再考一次"
                : "Retest without changes";
        return makeReady(
          {
            label,
            verb: "runs",
            command: {
              action: "revise_and_retest",
              stepId: activeAnalysisStep.id,
              itemIds: approved,
              taskIds: retest,
            },
          },
          [reDiagAct],
          (approved.length > 0 ? 1 : 0) + retest.length,
        );
      }

      const completedWrites = steps.filter(
        (s) => (s.kind === "write" || s.kind === "rewrite") && s.status === "done" && Boolean(s.output?.text.trim()),
      );
      if (completedWrites.length > 0) {
        return makeReady(
          {
            label: zh ? "查出哪里不灵" : "Diagnose trials",
            verb: "runs",
            command: { action: "diagnose", stepId: completedWrites.at(-1)?.parentId },
          },
          [
            {
              label: zh ? "再写一轮" : "Run trials again",
              verb: "runs",
              command: { action: "write", taskIds: allTaskIds },
            },
          ],
          1,
        );
      }

      const rawInitialTasks =
        inputWork.retestTaskIds !== null
          ? inputWork.retestTaskIds
          : work.retestTaskIds !== null
            ? work.retestTaskIds
            : allTaskIds;
      const chosenTasks = rawInitialTasks.filter((id) => allTaskIds.includes(id));
      const writeAct: ForgeAction = {
        label: zh ? "开始考它" : "Run trial tasks",
        verb: "runs",
        command: { action: "write", taskIds: chosenTasks },
      };
      const moreTasksAct: ForgeAction = {
        label: zh ? "再出几道题" : "More tasks",
        verb: "runs",
        command: { action: "generate_tasks" },
      };
      if (chosenTasks.length === 0) {
        return makeMissing(
          writeAct,
          { sectionId: "tasks" },
          zh ? "先勾至少一道考题" : "Select at least one trial task",
          [moreTasksAct],
        );
      }
      return makeReady(writeAct, [moreTasksAct], chosenTasks.length);
    }
  }
}
