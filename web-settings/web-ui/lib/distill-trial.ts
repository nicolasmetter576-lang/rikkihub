import * as React from "react";
import { useQueryClient } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import type { Options } from "ky";
import i18n from "~/i18n";
import { getPanelDraft } from "~/hooks/use-panel-draft";
import { getModelDisplayName } from "~/lib/display";
import { extractErrorMessage } from "~/lib/error";
import api, { ApiError, WEB_SESSION_CHANGED_EVENT } from "~/services/api";
import { useSettingsStore } from "~/stores";
import { createDistillOperationId } from "@overlay/lib/distill";
import { readDistillLocalDraft } from "@overlay/lib/distill-state";
import type {
  DistillBlock,
  DistillCandidate,
  DistillJobUsage,
  DistillModelSelection,
  DistillReceiptStatus,
} from "@overlay/lib/distill-types";
import type {
  ModelChoice,
  ProviderModel,
  Settings as AppSettings,
} from "@overlay/types/settings";
import zhCN from "@overlay/locales/zh-CN/distill-trial.json";
import enUS from "@overlay/locales/en-US/distill-trial.json";

if (!i18n.hasResourceBundle("zh-CN", "distillTrial")) {
  i18n.addResourceBundle("zh-CN", "distillTrial", zhCN, true, true);
}
if (!i18n.hasResourceBundle("en-US", "distillTrial")) {
  i18n.addResourceBundle("en-US", "distillTrial", enUS, true, true);
}

const NO_RETRY: Options = { retry: 0 };

export const DEFAULT_TRIAL_IDENTITY =
  "你是我的小说写作搭档。创作时沿用我给定的人物与事实，按我指定的视角和篇幅完成正文。我请你讨论写法时，先回答我的问题，把是否改写留给我决定。";

export type DistillTrialTaskMode = "free" | "rewrite" | "continue";

export type DistillTrialGroupStatus =
  | "running"
  | "ready"
  | "review"
  | "failed"
  | "stopped"
  | "unconfirmed";

export type DistillTrialPieceStatus =
  | "queued"
  | "running"
  | "completed"
  | "failed"
  | "stopped"
  | "unconfirmed";

export interface DistillInputReceipt {
  status: DistillReceiptStatus;
  totalBytes?: number | null;
  retainedBytes?: number | null;
  attempted?: boolean;
}

export interface DistillTrialTask {
  id: string;
  styleId?: string | null;
  title: string;
  mode: string;
  prompt: string;
  material: string;
  focus: string;
  revision: number;
  deleted: boolean;
  builtIn: boolean;
}

export interface DistillReadingSample {
  id: string;
  styleId: string;
  title: string;
  text: string;
  orderIndex: number;
  isDefault: boolean;
  deleted: boolean;
  revision: number;
}

export interface DistillReadingSampleSwap {
  styleId: string;
  firstId: string;
  firstRevision: number;
  secondId: string;
  secondRevision: number;
}

export interface DistillTrialSummary {
  id: string;
  styleId: string;
  title: string;
  revision: number;
  status: DistillTrialGroupStatus | string;
  updatedAt: number;
  errorCode?: string | null;
}

export interface DistillTrialLibrary {
  tasks: DistillTrialTask[];
  groups: DistillTrialSummary[];
  samples: DistillReadingSample[];
}

export interface DistillTrialStart {
  styleId: string;
  operationId: string;
  styleRevision: number;
  questions: DistillTrialTask[];
  candidateId?: string | null;
  versionId?: string | null;
  identity?: string;
  assistantId?: string | null;
  model?: DistillModelSelection | null;
  previewHash?: string | null;
}

export interface DistillTrialMessage {
  role: string;
  text: string;
}

export interface DistillTrialInput {
  questionId: string;
  system: string;
  user: string;
  messages?: DistillTrialMessage[];
}

export interface DistillTrialPreview {
  temporarilyEnabled?: string[];
  model: DistillModelSelection;
  inputs: DistillTrialInput[];
  previewHash: string;
}

export interface DistillTrialFeedback {
  pieceId: string;
  reviewRevision: number;
}

export interface DistillTrialNext {
  groupId: string;
  operationId: string;
  baseRoundId: string;
  expectedGroupRevision: number;
  rewriteQuestionIds: string[];
  lockedBlockIds?: string[];
  feedback?: DistillTrialFeedback[];
  instruction?: string;
  adjust?: boolean;
  reviewBeforeRewrite?: boolean;
  candidateId?: string | null;
  model?: DistillModelSelection | null;
  confirmResend?: boolean;
}

export interface DistillTrialNote {
  id: string;
  start: number;
  end: number;
  quote: string;
  comment: string;
  keep?: boolean;
}

export interface DistillTrialNotes {
  pieceId: string;
  reviewRevision: number;
  notes: DistillTrialNote[];
  overall: string;
}

export interface DistillTrialPiece {
  id: string;
  questionId: string;
  roundId: string;
  status: DistillTrialPieceStatus | string;
  errorCode?: string | null;
  reviewRevision: number;
  usage: DistillJobUsage;
  receipt: DistillInputReceipt;
}

export interface DistillTrialResult {
  piece: DistillTrialPiece;
  text: string;
  review: DistillTrialNotes;
}

export interface DistillTrialRound {
  id: string;
  ordinal: number;
  parentRoundId?: string | null;
  blocks: DistillBlock[];
  lockedBlockIds: string[];
  pieces: DistillTrialPiece[];
  candidateId?: string | null;
}

export interface DistillTrialReviewPlan {
  baseRoundId: string;
  rewriteQuestionIds: string[];
  lockedBlockIds: string[];
}

export interface DistillTrialGroup {
  summary: DistillTrialSummary;
  model: DistillModelSelection;
  questions: DistillTrialTask[];
  rounds: DistillTrialRound[];
  pendingCandidateId?: string | null;
  unconfirmedAdjustment?: boolean;
  pendingReview?: DistillTrialReviewPlan | null;
  adjustmentText?: string;
}

export interface TrialOverallDraftRecord {
  text: string;
  baseOverall: string;
}

export function trialOverallDraftKey(pieceId: string): string {
  return `distill:trial:overall:${pieceId}`;
}

export function readPersistedOverallDraftText(
  raw: TrialOverallDraftRecord | string | undefined,
): string | undefined {
  if (typeof raw === "string") return raw;
  if (raw && typeof raw === "object" && typeof raw.text === "string") return raw.text;
  return undefined;
}

export function hasPersistedOverallDraft(pieceId: string): boolean {
  const key = trialOverallDraftKey(pieceId);
  const raw =
    getPanelDraft<TrialOverallDraftRecord | string>(key, { persist: true }) ??
    readDistillLocalDraft<TrialOverallDraftRecord | string>(key);
  if (typeof raw === "string") return raw.length > 0;
  if (raw && typeof raw === "object" && typeof raw.text === "string") {
    return raw.text !== raw.baseOverall;
  }
  return false;
}

export type TrialErrorContext = "generic" | "adopt" | "adjust";

const KNOWN_TRIAL_ERROR_CODES = new Set([
  "trial_no_changes",
  "trial_not_found",
  "trial_revision_conflict",
  "trial_invalid_question",
  "trial_builtin_global",
  "trial_empty_sample",
  "trial_sample_order_invalid",
  "trial_busy",
  "trial_note_mismatch",
  "trial_candidate_missing",
  "trial_candidate_mismatch",
  "trial_invalid_candidate",
  "trial_block_missing",
  "trial_version_missing",
  "trial_assistant_missing",
  "trial_preview_expired",
  "trial_piece_mismatch",
  "trial_round_missing",
  "trial_empty_feedback",
  "trial_invalid_questions",
  "unconfirmed_result",
  "stopped_by_user",
  "process_interrupted",
  "no_target_blocks",
  "siwc_phone_chat_only",
  "style_not_found",
  "operation_conflict",
  "restore_generation_changed",
]);

export function extractTrialErrorCode(error: unknown): string | null {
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
  const rawMsg = extractErrorMessage(error, "").trim().toLowerCase();
  if (rawMsg && KNOWN_TRIAL_ERROR_CODES.has(rawMsg)) {
    return rawMsg;
  }
  return null;
}

export function formatTrialErrorCode(
  errorCode: string | null | undefined,
  t: TFunction<"distillTrial">,
  context: TrialErrorContext = "generic",
): string | null {
  const code = (errorCode ?? "").trim().toLowerCase();
  if (!code) return null;
  if (code === "trial_no_changes") {
    if (context === "adopt") return t("errors.trial_no_changes_adopt");
    if (context === "adjust") return t("errors.trial_no_changes_adjust");
    return t("errors.trial_no_changes");
  }
  if (KNOWN_TRIAL_ERROR_CODES.has(code)) {
    const translated = t(`errors.${code}`, { defaultValue: "" });
    if (translated) return translated;
  }
  return t("common.actionFailed");
}

export function formatTrialError(
  error: unknown,
  t: TFunction<"distillTrial">,
  fallback: string,
  context: TrialErrorContext = "generic",
): string {
  const code = extractTrialErrorCode(error);
  if (code) {
    const localized = formatTrialErrorCode(code, t, context);
    if (localized) return localized;
  }
  return extractErrorMessage(error, fallback);
}

export interface DistillTrialGenerate {
  styleId: string;
  operationId: string;
  instruction: string;
  mode?: string;
  count?: number;
  model?: DistillModelSelection | null;
}

export const DISTILL_TRIAL_QUERY_KEYS = {
  library: (styleId: string) => ["distill", "trials", "library", styleId] as const,
  group: (groupId: string) => ["distill", "trials", "group", groupId] as const,
  piece: (pieceId: string) => ["distill", "trials", "piece", pieceId] as const,
};

export function isTrialGroupActive(status: string | null | undefined): boolean {
  return (status ?? "").toLowerCase() === "running";
}

export function isTrialPieceActive(status: string | null | undefined): boolean {
  const normalized = (status ?? "").toLowerCase();
  return normalized === "queued" || normalized === "running";
}

export function isTrialGroupRunning(group: DistillTrialGroup | null | undefined): boolean {
  if (!group) return false;
  if (isTrialGroupActive(group.summary.status)) return true;
  const latestRound = group.rounds[group.rounds.length - 1];
  return Boolean(latestRound?.pieces.some((piece) => isTrialPieceActive(piece.status)));
}

export function findPieceInRound(
  round: DistillTrialRound | null | undefined,
  questionId: string,
): DistillTrialPiece | null {
  if (!round) return null;
  return round.pieces.find((piece) => piece.questionId === questionId) ?? null;
}

export function resolvePieceSourceRound(
  group: DistillTrialGroup | null | undefined,
  piece: DistillTrialPiece | null | undefined,
): DistillTrialRound | null {
  if (!group || !piece) return null;
  return group.rounds.find((round) => round.id === piece.roundId) ?? null;
}

function trialPieceStatusRank(status: string | null | undefined): number {
  const normalized = (status ?? "").toLowerCase();
  if (normalized === "queued") return 0;
  if (normalized === "running") return 1;
  return 2;
}

export function acceptMonotonicTrialGroup(
  current: DistillTrialGroup | null | undefined,
  incoming: DistillTrialGroup,
): DistillTrialGroup {
  if (!current || current.summary.id !== incoming.summary.id) return incoming;
  if (incoming.summary.revision < current.summary.revision) return current;
  if (
    incoming.summary.revision === current.summary.revision &&
    incoming.summary.updatedAt < current.summary.updatedAt
  ) {
    return current;
  }
  if (
    incoming.summary.revision === current.summary.revision &&
    incoming.summary.updatedAt === current.summary.updatedAt &&
    incoming.rounds.length < current.rounds.length
  ) {
    return current;
  }
  if (
    incoming.summary.revision === current.summary.revision &&
    incoming.summary.updatedAt === current.summary.updatedAt &&
    incoming.rounds.length === current.rounds.length
  ) {
    const currentPieces = new Map<string, DistillTrialPiece>();
    for (const round of current.rounds) {
      for (const piece of round.pieces) {
        currentPieces.set(piece.id, piece);
      }
    }
    for (const round of incoming.rounds) {
      for (const piece of round.pieces) {
        const prevPiece = currentPieces.get(piece.id);
        if (!prevPiece) continue;
        if (piece.reviewRevision < prevPiece.reviewRevision) return current;
        if (trialPieceStatusRank(piece.status) < trialPieceStatusRank(prevPiece.status)) {
          return current;
        }
      }
    }
    if (JSON.stringify(current) === JSON.stringify(incoming)) {
      return current;
    }
  }
  return incoming;
}

export function findTrialProviderAndModel(
  settings: AppSettings | null,
  modelId: string | null | undefined,
) {
  if (!settings || !modelId) return { provider: null, model: null };
  for (const provider of settings.providers) {
    const model = provider.models.find((m) => m.id === modelId);
    if (model) return { provider, model };
  }
  return { provider: null, model: null };
}

export function isTrialSiwcModel(
  settings: AppSettings | null,
  model: ProviderModel | null | undefined,
): boolean {
  if (!settings || !model) return false;
  const overwriteType = (model.providerOverwrite as { type?: unknown } | null | undefined)?.type;
  if (overwriteType === "siwc") return true;
  const provider = settings.providers.find((p) => p.models.some((m) => m.id === model.id));
  return provider?.type === "siwc";
}

export function isTrialSelectionSiwc(
  settings: AppSettings | null,
  selection: DistillModelSelection | null | undefined,
): boolean {
  if (!selection) return false;
  if (selection.providerType === "siwc") return true;
  const { model } = findTrialProviderAndModel(settings, selection.modelId);
  return isTrialSiwcModel(settings, model);
}

export function buildTrialModelSelection(
  settings: AppSettings | null,
  choice: ModelChoice,
  streamOverride?: boolean | null,
): DistillModelSelection | null {
  if (!choice.modelId && streamOverride == null) return null;
  const { provider, model } = findTrialProviderAndModel(settings, choice.modelId);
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

export function trialModelSelectionToChoice(
  selection: DistillModelSelection | null | undefined,
): ModelChoice {
  return {
    modelId: selection?.modelId ?? null,
    cliEffort: selection?.thinkingEffort ?? null,
  };
}

export function describeTrialModel(
  selection: DistillModelSelection | null | undefined,
  settings: AppSettings | null,
  fallback: string,
): string {
  if (!selection) return fallback;
  const fromSettings = findTrialProviderAndModel(settings, selection.modelId);
  const modelLabel =
    selection.modelName?.trim() ||
    (fromSettings.model
      ? getModelDisplayName(fromSettings.model.displayName, fromSettings.model.modelId)
      : "") ||
    selection.modelId?.trim() ||
    "";
  const providerLabel =
    selection.providerName?.trim() || fromSettings.provider?.name?.trim() || "";
  if (providerLabel && modelLabel) return `${providerLabel} / ${modelLabel}`;
  if (modelLabel) return modelLabel;
  return fallback;
}

export interface TrialDiffLine {
  kind: "same" | "removed" | "added";
  text: string;
}

const MAX_LCS_CELLS = 160_000;

export function computeTrialLineDiff(original: string, target: string): TrialDiffLine[] {
  if (original === target) {
    if (!original) return [];
    return original.split("\n").map((text) => ({ kind: "same", text }));
  }

  const a = original ? original.split("\n") : [];
  const b = target ? target.split("\n") : [];

  let prefix = 0;
  while (prefix < a.length && prefix < b.length && a[prefix] === b[prefix]) {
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

  const midA = a.slice(prefix, a.length - suffix);
  const midB = b.slice(prefix, b.length - suffix);

  const lines: TrialDiffLine[] = [];
  for (let i = 0; i < prefix; i += 1) {
    lines.push({ kind: "same", text: a[i] });
  }

  if (midA.length * midB.length > MAX_LCS_CELLS) {
    for (const line of midA) lines.push({ kind: "removed", text: line });
    for (const line of midB) lines.push({ kind: "added", text: line });
  } else {
    const m = midA.length;
    const n = midB.length;
    const dp = new Int32Array((m + 1) * (n + 1));
    const cols = n + 1;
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
        lines.push({ kind: "same", text: midA[i] });
        i += 1;
        j += 1;
      } else if (dp[(i + 1) * cols + j] >= dp[i * cols + (j + 1)]) {
        lines.push({ kind: "removed", text: midA[i] });
        i += 1;
      } else {
        lines.push({ kind: "added", text: midB[j] });
        j += 1;
      }
    }
    while (i < m) {
      lines.push({ kind: "removed", text: midA[i] });
      i += 1;
    }
    while (j < n) {
      lines.push({ kind: "added", text: midB[j] });
      j += 1;
    }
  }

  for (let i = a.length - suffix; i < a.length; i += 1) {
    lines.push({ kind: "same", text: a[i] });
  }
  return lines;
}

export const distillTrialApi = {
  getLibrary(styleId: string, options?: Options): Promise<DistillTrialLibrary> {
    return api.get<DistillTrialLibrary>(
      `distill/trials/library/${encodeURIComponent(styleId)}`,
      { cache: "no-store", ...options },
    );
  },

  getGroup(groupId: string, options?: Options): Promise<DistillTrialGroup> {
    return api.get<DistillTrialGroup>(
      `distill/trials/${encodeURIComponent(groupId)}`,
      { cache: "no-store", ...options },
    );
  },

  getPieceResult(pieceId: string, options?: Options): Promise<DistillTrialResult> {
    return api.get<DistillTrialResult>(
      `distill/trial-pieces/${encodeURIComponent(pieceId)}`,
      { cache: "no-store", ...options },
    );
  },

  saveTask(task: DistillTrialTask, options?: Options): Promise<DistillTrialTask> {
    return api.post<DistillTrialTask>("distill/trial-tasks", task, {
      ...NO_RETRY,
      ...options,
    });
  },

  resetTask(
    taskId: string,
    revision: number,
    options?: Options,
  ): Promise<DistillTrialTask> {
    return api.post<DistillTrialTask>(
      `distill/trial-tasks/${encodeURIComponent(taskId)}/reset?revision=${encodeURIComponent(String(revision))}`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  saveSample(
    sample: DistillReadingSample,
    options?: Options,
  ): Promise<DistillReadingSample> {
    return api.post<DistillReadingSample>("distill/trials/samples", sample, {
      ...NO_RETRY,
      ...options,
    });
  },

  swapSamples(
    request: DistillReadingSampleSwap,
    options?: Options,
  ): Promise<DistillReadingSample[]> {
    return api.post<DistillReadingSample[]>("distill/trials/samples/swap", request, {
      ...NO_RETRY,
      ...options,
    });
  },

  previewStart(
    request: Omit<DistillTrialStart, "operationId"> & { operationId?: string },
    options?: Options,
  ): Promise<DistillTrialPreview> {
    return api.post<DistillTrialPreview>(
      "distill/trials/preview",
      {
        ...request,
        operationId: request.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  startTrial(
    request: Omit<DistillTrialStart, "operationId"> & { operationId?: string },
    options?: Options,
  ): Promise<DistillTrialSummary> {
    return api.post<DistillTrialSummary>(
      "distill/trials",
      {
        ...request,
        operationId: request.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  nextRound(
    request: Omit<DistillTrialNext, "operationId"> & { operationId?: string },
    options?: Options,
  ): Promise<DistillTrialSummary> {
    return api.post<DistillTrialSummary>(
      "distill/trials/rounds",
      {
        ...request,
        operationId: request.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  stopTrial(groupId: string, options?: Options): Promise<DistillTrialSummary> {
    return api.post<DistillTrialSummary>(
      `distill/trials/${encodeURIComponent(groupId)}/stop`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  snapshotCandidate(
    groupId: string,
    roundId: string,
    options?: Options,
  ): Promise<DistillCandidate> {
    return api.post<DistillCandidate>(
      `distill/trials/${encodeURIComponent(groupId)}/rounds/${encodeURIComponent(roundId)}/candidate`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  saveNotes(notes: DistillTrialNotes, options?: Options): Promise<DistillTrialNotes> {
    return api.post<DistillTrialNotes>("distill/trial-pieces/notes", notes, {
      ...NO_RETRY,
      ...options,
    });
  },

  generateQuestions(
    request: Omit<DistillTrialGenerate, "operationId"> & { operationId?: string },
    options?: Options,
  ): Promise<DistillTrialTask[]> {
    return api.post<DistillTrialTask[]>(
      "distill/trials/questions",
      {
        ...request,
        operationId: request.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },
};

const POLL_BASE_MS = 1_500;
const POLL_MAX_BACKOFF_MS = 8_000;

function isDocumentVisible(): boolean {
  return typeof document === "undefined" || document.visibilityState === "visible";
}

function isBrowserOnline(): boolean {
  return typeof navigator === "undefined" || navigator.onLine !== false;
}

export interface UseDistillTrialPollingOptions {
  enabled: boolean;
  groupId: string | null | undefined;
  initialSummaryStatus?: string | null;
  onGroupSnapshot?: (group: DistillTrialGroup) => void;
  onTerminal?: (group: DistillTrialGroup) => void;
  onReconnect?: () => void;
}

export interface UseDistillTrialPollingResult {
  group: DistillTrialGroup | null;
  loading: boolean;
  isPolling: boolean;
  reconnecting: boolean;
  error: unknown;
  applyGroupSnapshot: (incoming: DistillTrialGroup) => DistillTrialGroup;
  refreshNow: () => Promise<DistillTrialGroup | null>;
}

export function useDistillTrialPolling({
  enabled,
  groupId,
  initialSummaryStatus = null,
  onGroupSnapshot,
  onTerminal,
  onReconnect,
}: UseDistillTrialPollingOptions): UseDistillTrialPollingResult {
  const settingsStatus = useSettingsStore((state) => state.settingsStatus);
  const queryClient = useQueryClient();

  const [group, setGroup] = React.useState<DistillTrialGroup | null>(() =>
    groupId
      ? (queryClient.getQueryData<DistillTrialGroup>(DISTILL_TRIAL_QUERY_KEYS.group(groupId)) ??
        null)
      : null,
  );
  const [isPolling, setIsPolling] = React.useState(false);
  const [reconnecting, setReconnecting] = React.useState(false);
  const [errorState, setErrorState] = React.useState<{
    groupId: string;
    error: unknown;
  } | null>(null);

  const activeGroupIdRef = React.useRef<string | null>(groupId ?? null);
  activeGroupIdRef.current = groupId ?? null;
  const initialSummaryStatusRef = React.useRef<string | null>(initialSummaryStatus);
  initialSummaryStatusRef.current = initialSummaryStatus;
  const groupRef = React.useRef<DistillTrialGroup | null>(group);
  if (!groupId) {
    groupRef.current = null;
  } else if (group && group.summary.id === groupId) {
    groupRef.current = group;
  } else if (groupRef.current?.summary.id !== groupId) {
    groupRef.current =
      queryClient.getQueryData<DistillTrialGroup>(DISTILL_TRIAL_QUERY_KEYS.group(groupId)) ?? null;
  }

  const fetchGroupRef = React.useRef<
    ((forceRefresh: boolean) => Promise<DistillTrialGroup | null>) | null
  >(null);
  const ensurePollingRef = React.useRef<(() => void) | null>(null);
  const onGroupSnapshotRef = React.useRef(onGroupSnapshot);
  onGroupSnapshotRef.current = onGroupSnapshot;
  const onTerminalRef = React.useRef(onTerminal);
  onTerminalRef.current = onTerminal;
  const onReconnectRef = React.useRef(onReconnect);
  onReconnectRef.current = onReconnect;

  const applyGroupSnapshot = React.useCallback(
    (incoming: DistillTrialGroup): DistillTrialGroup => {
      const key = DISTILL_TRIAL_QUERY_KEYS.group(incoming.summary.id);
      const cached = queryClient.getQueryData<DistillTrialGroup>(key);
      const cacheMerged = acceptMonotonicTrialGroup(cached, incoming);
      if (cacheMerged !== cached) {
        queryClient.setQueryData(key, cacheMerged);
      }

      if (activeGroupIdRef.current !== incoming.summary.id) {
        return cacheMerged;
      }

      const prev =
        groupRef.current && groupRef.current.summary.id === incoming.summary.id
          ? groupRef.current
          : null;
      const merged = acceptMonotonicTrialGroup(prev, cacheMerged);
      if (merged !== prev) {
        const wasRunning = prev
          ? isTrialGroupRunning(prev)
          : isTrialGroupActive(initialSummaryStatusRef.current);
        const nowRunning = isTrialGroupRunning(merged);
        groupRef.current = merged;
        setGroup(merged);
        onGroupSnapshotRef.current?.(merged);
        if (wasRunning && !nowRunning) {
          onTerminalRef.current?.(merged);
        } else if (!wasRunning && nowRunning) {
          ensurePollingRef.current?.();
        }
      }
      return merged;
    },
    [queryClient],
  );

  const refreshNow = React.useCallback(async (): Promise<DistillTrialGroup | null> => {
    const targetId = activeGroupIdRef.current;
    if (!enabled || !targetId) return null;
    if (fetchGroupRef.current) {
      return fetchGroupRef.current(true);
    }
    return null;
  }, [enabled]);

  React.useEffect(() => {
    if (!groupId) {
      groupRef.current = null;
      fetchGroupRef.current = null;
      ensurePollingRef.current = null;
      setGroup(null);
      setIsPolling(false);
      setReconnecting(false);
      setErrorState(null);
      return;
    }

    const cached =
      queryClient.getQueryData<DistillTrialGroup>(DISTILL_TRIAL_QUERY_KEYS.group(groupId)) ?? null;
    groupRef.current = cached;
    setGroup(cached);
    setErrorState(null);
    setReconnecting(false);

    if (!enabled) {
      fetchGroupRef.current = null;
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
        void fetchGroup(forceOnFire);
      }, delayMs);
    };

    const fetchGroup = async (forceRefresh: boolean): Promise<DistillTrialGroup | null> => {
      if (cancelled || activeGroupIdRef.current !== groupId) return null;
      if (!isDocumentVisible() || !isBrowserOnline()) {
        clearTimer();
        setIsPolling(false);
        setReconnecting(false);
        return null;
      }

      const current = groupRef.current;
      if (
        !forceRefresh &&
        current &&
        current.summary.id === groupId &&
        !isTrialGroupRunning(current)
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
        const fetched = await distillTrialApi.getGroup(groupId, {
          signal: nextController.signal,
        });
        if (cancelled || nextController.signal.aborted || activeGroupIdRef.current !== groupId) {
          return null;
        }
        consecutiveFailures = 0;
        setErrorState(null);
        setReconnecting(false);
        const latest = applyGroupSnapshot(fetched);
        if (isTrialGroupRunning(latest)) {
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
          activeGroupIdRef.current !== groupId ||
          (err instanceof Error && err.name === "AbortError")
        ) {
          return null;
        }
        consecutiveFailures += 1;
        setErrorState({ groupId, error: err });
        setReconnecting(false);
        const knownRunning =
          (groupRef.current?.summary.id === groupId && isTrialGroupRunning(groupRef.current)) ||
          isTrialGroupActive(initialSummaryStatusRef.current);
        if (knownRunning) {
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

    fetchGroupRef.current = fetchGroup;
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
      void fetchGroup(true);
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

    const handleOnline = () => {
      triggerReconnect();
    };

    const handleOffline = () => {
      clearTimer();
      controller?.abort();
      setIsPolling(false);
      setReconnecting(false);
    };

    // Always GET fresh group state on entry or groupId switch; cached snapshots must never block updates.
    if (isDocumentVisible() && isBrowserOnline()) {
      void fetchGroup(true);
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
      if (fetchGroupRef.current === fetchGroup) {
        fetchGroupRef.current = null;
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
  }, [applyGroupSnapshot, enabled, groupId, queryClient]);

  const prevSettingsStatusRef = React.useRef(settingsStatus);
  React.useEffect(() => {
    const prev = prevSettingsStatusRef.current;
    prevSettingsStatusRef.current = settingsStatus;
    if (enabled && prev === "interrupted" && settingsStatus === "ready") {
      if (!isDocumentVisible() || !isBrowserOnline()) return;
      setReconnecting(true);
      onReconnectRef.current?.();
      if (activeGroupIdRef.current && fetchGroupRef.current) {
        void fetchGroupRef.current(true);
      } else {
        setReconnecting(false);
      }
    }
  }, [enabled, settingsStatus]);

  const cachedForId = groupId
    ? (queryClient.getQueryData<DistillTrialGroup>(DISTILL_TRIAL_QUERY_KEYS.group(groupId)) ?? null)
    : null;
  const scopedGroup =
    groupId && group && group.summary.id === groupId ? group : cachedForId;
  const scopedError = errorState && errorState.groupId === groupId ? errorState.error : null;

  return {
    group: scopedGroup,
    loading: Boolean(enabled && groupId && !scopedGroup && !scopedError),
    isPolling,
    reconnecting,
    error: scopedError,
    applyGroupSnapshot,
    refreshNow,
  };
}
