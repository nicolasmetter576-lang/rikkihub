import api, { ApiError } from "~/services/api";
import type {
  DistillAgyNotices,
  DistillCandidate,
  DistillCandidateScopeMode,
  DistillCandidateSourceMode,
  DistillCandidateTextSpanEdit,
  DistillJobUsage,
  DistillModelSelection,
  DistillReceiptStatus,
  DistillStyleDetail,
  DistillTextRange,
} from "./distill-types";

export type DistillAdjustmentWorkStatus =
  | "queued"
  | "running"
  | "stopping"
  | "stopped"
  | "completed"
  | "failed"
  | "needs_verification";

export type DistillAdjustmentSourceStatus =
  | "ready"
  | "ranges_need_review"
  | "text_unavailable"
  | "deleted"
  | "no_reliable_scope";

export interface DistillAdjustmentSegmentInput {
  itemId?: string;
  blockId: string;
  baseBlockRevision?: number;
  startOffset: number;
  endOffset: number;
  quote?: string;
  prefixContext?: string;
  suffixContext?: string;
}

export interface DistillAdjustmentPartTarget {
  part: number;
  itemId: string;
  blockId: string;
  blockKey?: string | null;
  blockTitle: string;
  baseBlockRevision: number;
  startOffset?: number | null;
  endOffset?: number | null;
  editableText: string;
  prefixContext?: string;
  suffixContext?: string;
}

export interface DistillAdjustmentSourceRef {
  materialId?: string | null;
  materialRevision: number;
  title: string;
  status: DistillAdjustmentSourceStatus;
  rangeSummary: string;
  charCount: number;
  ranges: DistillTextRange[];
}

export interface DistillAdjustmentBlockAnchor {
  blockId: string;
  offset: number;
  boundaryDirection?: "left" | "right" | null;
}

export interface DistillAdjustmentBlockSelection {
  anchor: DistillAdjustmentBlockAnchor;
  focus: DistillAdjustmentBlockAnchor;
}

export interface DistillAdjustmentStartRequest {
  operationId: string;
  styleId: string;
  baseStyleRevision: number;
  scopeMode: DistillCandidateScopeMode;
  targetBlockIds?: string[];
  selection?: DistillAdjustmentBlockSelection | null;
  segments?: DistillAdjustmentSegmentInput[];
  lockedBlockIds?: string[];
  instruction: string;
  sourceMode: DistillCandidateSourceMode;
  sourceMaterialIds?: string[];
  sourceCandidateId?: string | null;
  expectedSourceCandidateRevision?: number | null;
  modelSelection?: DistillModelSelection | null;
  expectedBlockRevisions?: Record<string, number>;
}

export interface DistillAdjustmentPreview {
  styleId: string;
  styleRevision: number;
  scopeMode: DistillCandidateScopeMode;
  requestedSourceMode: DistillCandidateSourceMode;
  effectiveSourceMode: DistillCandidateSourceMode;
  targets: DistillAdjustmentPartTarget[];
  lockedBlockIds: string[];
  modelSelection?: DistillModelSelection | null;
  modelErrorCode?: string | null;
  sources: DistillAdjustmentSourceRef[];
  sourceNotice?: string | null;
  blockingErrorCode?: string | null;
  canFallbackPromptOnly: boolean;
}

export interface DistillAdjustmentWork {
  workId: string;
  styleId: string;
  operationId: string;
  seq: number;
  status: DistillAdjustmentWorkStatus;
  scopeMode: DistillCandidateScopeMode;
  requestedSourceMode: DistillCandidateSourceMode;
  effectiveSourceMode: DistillCandidateSourceMode;
  instruction: string;
  lockedBlockIds: string[];
  targetBlockIds: string[];
  targetCount: number;
  modelSelection?: DistillModelSelection | null;
  sources: DistillAdjustmentSourceRef[];
  sourceNotice?: string | null;
  streamingPreviewText?: string | null;
  candidateId?: string | null;
  usage: DistillJobUsage;
  inputReceiptStatus: DistillReceiptStatus;
  agyNotices: DistillAgyNotices;
  errorCode?: string | null;
  errorHttpStatus?: number | null;
  canRetryNonStream?: boolean;
  createdAt: number;
  updatedAt: number;
  finishedAt?: number | null;
}

export interface DistillAdjustmentAcceptedResponse {
  work: DistillAdjustmentWork;
  reusedExisting?: boolean;
}

export interface DistillCandidateEditRequest {
  itemId: string;
  targetBlockId?: string | null;
  updateTargetBlockId?: boolean;
  content?: string | null;
  discarded?: boolean | null;
  expectedCandidateRevision?: number | null;
  spanEdits?: DistillCandidateTextSpanEdit[] | null;
  expandToWholeBlock?: boolean;
}

export interface DistillCandidateSaveAsRequest {
  operationId: string;
  itemIds?: string[] | null;
  newName?: string | null;
  expectedCandidateRevision?: number | null;
  overrideContents?: Record<string, string>;
  includeBaseBlocks?: boolean;
}

export interface DistillCandidateConflictInfo {
  errorCode: string;
  currentCandidate: DistillCandidate | null;
  expectedRevision: number | null;
  currentRevision: number | null;
}

export function isAdjustmentWorkActive(status: DistillAdjustmentWorkStatus): boolean {
  return status === "queued" || status === "running" || status === "stopping";
}

export function acceptMonotonicAdjustmentWork(
  current: DistillAdjustmentWork | null,
  incoming: DistillAdjustmentWork,
): DistillAdjustmentWork {
  if (!current || current.workId !== incoming.workId) return incoming;
  if (incoming.seq < current.seq) return current;
  return incoming;
}

export function applySpanEditsDescending(
  baseContent: string,
  spanEdits: readonly DistillCandidateTextSpanEdit[],
): string | null {
  if (spanEdits.length === 0) return baseContent;
  const ordered = spanEdits.slice().sort((a, b) => a.startOffset - b.startOffset);
  let prevEnd = 0;
  for (const edit of ordered) {
    if (
      edit.startOffset < 0 ||
      edit.endOffset < edit.startOffset ||
      edit.endOffset > baseContent.length ||
      edit.startOffset < prevEnd
    ) {
      return null;
    }
    prevEnd = edit.endOffset;
  }
  let result = baseContent;
  for (let i = ordered.length - 1; i >= 0; i -= 1) {
    const edit = ordered[i];
    result = result.slice(0, edit.startOffset) + edit.replacementText + result.slice(edit.endOffset);
  }
  return result;
}

export function extractCandidateConflict(error: unknown): DistillCandidateConflictInfo | null {
  if (!(error instanceof ApiError) || error.code !== 409) return null;
  const details = error.details;
  const code = error.errorCode ?? (typeof details?.errorCode === "string" ? details.errorCode : null);
  if (!code) return null;
  if (
    code !== "candidate_revision_conflict" &&
    code !== "selection_expand_required" &&
    code !== "operation_conflict"
  ) {
    return null;
  }
  const cand =
    details?.currentCandidate && typeof details.currentCandidate === "object"
      ? (details.currentCandidate as DistillCandidate)
      : null;
  return {
    errorCode: code,
    currentCandidate: cand,
    expectedRevision:
      typeof details?.expectedRevision === "number" ? details.expectedRevision : null,
    currentRevision: typeof details?.currentRevision === "number" ? details.currentRevision : null,
  };
}

export const distillAdjustApi = {
  previewAdjustment(
    styleId: string,
    request: DistillAdjustmentStartRequest,
  ): Promise<DistillAdjustmentPreview> {
    return api.post<DistillAdjustmentPreview>(
      `distill/styles/${encodeURIComponent(styleId)}/adjustments/preview`,
      request,
      { retry: 0 },
    );
  },

  startAdjustment(
    styleId: string,
    request: DistillAdjustmentStartRequest,
  ): Promise<DistillAdjustmentAcceptedResponse> {
    return api.post<DistillAdjustmentAcceptedResponse>(
      `distill/styles/${encodeURIComponent(styleId)}/adjustments`,
      request,
      { retry: 0 },
    );
  },

  listAdjustments(styleId: string): Promise<DistillAdjustmentWork[]> {
    return api.get<DistillAdjustmentWork[]>(
      `distill/styles/${encodeURIComponent(styleId)}/adjustments`,
    );
  },

  getWork(workId: string): Promise<DistillAdjustmentWork> {
    return api.get<DistillAdjustmentWork>(
      `distill/adjustments/${encodeURIComponent(workId)}`,
    );
  },

  stopWork(workId: string): Promise<DistillAdjustmentWork> {
    return api.post<DistillAdjustmentWork>(
      `distill/adjustments/${encodeURIComponent(workId)}/stop`,
      {},
      { retry: 0 },
    );
  },

  retryWork(workId: string, streamOverride?: boolean | null): Promise<DistillAdjustmentWork> {
    return api.post<DistillAdjustmentWork>(
      `distill/adjustments/${encodeURIComponent(workId)}/retry`,
      streamOverride !== undefined ? { streamOverride } : {},
      { retry: 0 },
    );
  },

  editCandidateItem(
    styleId: string,
    candidateId: string,
    request: DistillCandidateEditRequest,
  ): Promise<DistillCandidate> {
    return api.post<DistillCandidate>(
      `distill/styles/${encodeURIComponent(styleId)}/candidates/${encodeURIComponent(candidateId)}/edit`,
      request,
      { retry: 0 },
    );
  },

  saveCandidateAsNewStyle(
    styleId: string,
    candidateId: string,
    request: DistillCandidateSaveAsRequest,
  ): Promise<DistillStyleDetail> {
    return api.post<DistillStyleDetail>(
      `distill/styles/${encodeURIComponent(styleId)}/candidates/${encodeURIComponent(candidateId)}/save-as`,
      request,
      { retry: 0 },
    );
  },
};
