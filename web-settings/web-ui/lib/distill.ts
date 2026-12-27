import type { Options } from "ky";
import api, { ApiError } from "~/services/api";
import { createId } from "@overlay/lib/id";
import type {
  DistillAdoptCandidateRequest,
  DistillAdoptResult,
  DistillAgyNotices,
  DistillBatch,
  DistillCandidate,
  DistillCapacity,
  DistillCombineBlockSelection,
  DistillConfig,
  DistillConfigConflictInfo,
  DistillConfigUpdateRequest,
  DistillConfigUpdateResult,
  DistillCreateStyleRequest,
  DistillDeleteResult,
  DistillFieldConflict,
  DistillFinalizeResult,
  DistillHabitConfigActionResponse,
  DistillHabitConfigUpdateRequest,
  DistillHabitGenerateRequest,
  DistillHabitGenerateResponse,
  DistillHabitSnapshot,
  DistillJob,
  DistillJobBrief,
  DistillJobRejectedResponse,
  DistillJobSnapshot,
  DistillJobStatus,
  DistillMarkdownScope,
  DistillMaterial,
  DistillMaterialEdit,
  DistillMaterialMatches,
  DistillMaterialPage,
  DistillMaterialRef,
  DistillMergeApplyRequest,
  DistillMergeApplyResult,
  DistillMergePreview,
  DistillMergePreviewRequest,
  DistillMergePreviewResult,
  DistillMergeUndoRequest,
  DistillMergeUndoResult,
  DistillModelSelection,
  DistillPasteMaterialRequest,
  DistillPdfAttachOriginalResponse,
  DistillPdfControlParams,
  DistillPdfErrorInfo,
  DistillPdfOcrModelStatus,
  DistillPdfPageDetail,
  DistillPdfPageImageOptions,
  DistillPdfProofreadParams,
  DistillPdfProofreadResponse,
  DistillPdfRebuildParams,
  DistillPdfRebuildResponse,
  DistillPdfRunStatus,
  DistillPdfStartOcrParams,
  DistillPdfStartOcrResponse,
  DistillPdfState,
  DistillPreviewRequest,
  DistillPreviewResponse,
  DistillRefineActionResponse,
  DistillRefineBulkActionParams,
  DistillRefineConflictInfo,
  DistillRefineControlParams,
  DistillRefineEstimate,
  DistillRefineEstimateParams,
  DistillRefineItemActionParams,
  DistillRefineRestoreParams,
  DistillRefineResumeParams,
  DistillRefineStartParams,
  DistillRefineStatus,
  DistillRefineWork,
  DistillRestoreResult,
  DistillRetryJobRequest,
  DistillSampling,
  DistillSelectionActionResponse,
  DistillSelectionConflictInfo,
  DistillSelectionControlParams,
  DistillSelectionPreview,
  DistillSelectionProceedRequest,
  DistillSelectionResumeRequest,
  DistillSelectionReuseReport,
  DistillSelectionReuseRequest,
  DistillSelectionReviewAction,
  DistillSelectionStartRequest,
  DistillSelectionState,
  DistillSelectionStatus,
  DistillSelectionTextSlice,
  DistillSelectionUpdateQueryRequest,
  DistillSeparateJobsResponse,
  DistillStartJobRequest,
  DistillStartSeparateJobsRequest,
  DistillStyleDetail,
  DistillStyleSummary,
  DistillStyleUpdateRequest,
  DistillStyleUpdateResult,
  DistillStylesResponse,
  DistillTemplate,
  DistillTemplateSaveRequest,
  DistillTemplateSaveResult,
  DistillVersionDetail,
  DistillVersionSummary,
} from "./distill-types";

const NO_RETRY: Options = { retry: 0 };

export const DEFAULT_DISTILL_SAMPLING: DistillSampling = {
  mode: "full",
  count: 12,
  length: 2000,
  seed: 0,
  ranges: [],
};

export function triggerBlobDownload(blob: Blob, fileName: string): void {
  const url = URL.createObjectURL(blob);
  try {
    const anchor = document.createElement("a");
    anchor.href = url;
    anchor.download = fileName;
    anchor.rel = "noopener";
    document.body.appendChild(anchor);
    anchor.click();
    anchor.remove();
  } finally {
    setTimeout(() => URL.revokeObjectURL(url), 10_000);
  }
}

export function createDistillOperationId(): string {
  return createId();
}

export function distillCoverUrl(coverId: string): string {
  return `/api/distill/covers/${encodeURIComponent(coverId)}`;
}

export function distillMaterialMarkdownUrl(
  materialId: string,
  scope: DistillMarkdownScope = "all",
): string {
  return `/api/distill/materials/${encodeURIComponent(materialId)}/markdown?scope=${encodeURIComponent(scope)}`;
}

export function distillPdfPageImageUrl(
  materialId: string,
  pageNumber: number,
  options?: DistillPdfPageImageOptions,
): string {
  const params = new URLSearchParams();
  if (options?.maxWidth !== undefined) params.set("maxWidth", String(options.maxWidth));
  if (options?.maxHeight !== undefined) params.set("maxHeight", String(options.maxHeight));
  if (options?.format !== undefined) params.set("format", options.format);
  if (options?.quality !== undefined) params.set("quality", String(options.quality));
  const query = params.toString();
  return `/api/distill/materials/${encodeURIComponent(materialId)}/pdf/pages/${pageNumber}/image${query ? `?${query}` : ""}`;
}

/** Matches A's `DistillJobStatus.isActive`: only active states keep GET polling alive. */
export function isDistillJobActive(status: DistillJobStatus | null | undefined): boolean {
  return status === "queued" || status === "running" || status === "pausing" || status === "stopping";
}

/** Matches A's `DistillJobStatus.needsAttention`: active, paused, or needs_verification. */
export function isDistillJobAttention(status: DistillJobStatus | null | undefined): boolean {
  return isDistillJobActive(status) || status === "paused" || status === "needs_verification";
}

export function isDistillRefineActive(status: DistillRefineStatus | null | undefined): boolean {
  return status === "queued" || status === "running" || status === "pausing" || status === "stopping";
}

export function isDistillSelectionActive(
  status: DistillSelectionStatus | null | undefined,
): boolean {
  return (
    status === "running" ||
    status === "pausing" ||
    status === "stopping" ||
    status === "handing_off"
  );
}

export function isDistillPdfRunActive(status: DistillPdfRunStatus | null | undefined): boolean {
  return status === "running" || status === "pausing" || status === "stopping";
}

export function jobToBrief(job: DistillJob): DistillJobBrief {
  return {
    jobId: job.id,
    styleId: job.styleId,
    attempt: job.attempt,
    seq: job.seq,
    status: job.status,
    pauseRequested: job.pauseRequested,
    stopRequested: job.stopRequested,
    inputReceiptStatus: job.inputReceiptStatus,
    outputConfirmed: job.outputConfirmed,
    errorCode: job.errorCode,
    updatedAt: job.updatedAt,
  };
}

export function hasDistillAgyNotices(notices: DistillAgyNotices | null | undefined): boolean {
  if (!notices) return false;
  return Boolean(
    notices.compacted ||
      notices.currentSummary ||
      notices.historySummary ||
      notices.budgetError ||
      notices.noAnswerRequest,
  );
}

function summarizeBatchProgress(batches: readonly DistillBatch[] | undefined) {
  if (!batches || batches.length === 0) {
    return { count: 0, level0Done: 0, allDone: 0, maxLevel: -1 };
  }
  let level0Done = 0;
  let allDone = 0;
  let maxLevel = 0;
  for (const batch of batches) {
    if (batch.level > maxLevel) maxLevel = batch.level;
    if (batch.status === "done") {
      allDone += 1;
      if (batch.level === 0) level0Done += 1;
    }
  }
  return { count: batches.length, level0Done, allDone, maxLevel };
}

function hasBatchProgressRegressed(
  currentBatches: readonly DistillBatch[] | undefined,
  incomingBatches: readonly DistillBatch[] | undefined,
): boolean {
  const curr = summarizeBatchProgress(currentBatches);
  if (curr.count === 0) return false;
  const next = summarizeBatchProgress(incomingBatches);
  if (next.count === 0) return true;
  if (next.level0Done < curr.level0Done) return true;
  if (next.allDone < curr.allDone) return true;
  if (next.maxLevel < curr.maxLevel) return true;
  return false;
}

/**
 * Monotonic snapshot merge for polling and reconnect recovery:
 * rejects stale responses with a lower `attempt`, a lower `seq` within the same `attempt`,
 * or regressed batch/lifecycle progress.
 */
export function acceptMonotonicJobSnapshot(
  current: DistillJob | null | undefined,
  incoming: DistillJob,
): DistillJob {
  if (!current || current.id !== incoming.id) return incoming;
  if (incoming.attempt < current.attempt) return current;
  if (incoming.attempt === current.attempt) {
    if (incoming.seq < current.seq) return current;
    if (!isDistillJobActive(current.status) && isDistillJobActive(incoming.status)) {
      return current;
    }
  }

  const batchesRegressed =
    incoming.attempt === current.attempt &&
    hasBatchProgressRegressed(current.batches, incoming.batches);

  if (incoming.attempt === current.attempt && incoming.seq === current.seq) {
    if (batchesRegressed || incoming.updatedAt < current.updatedAt) {
      return current;
    }
  }

  let normalized =
    incoming.attempt === current.attempt &&
    incoming.notices === undefined &&
    current.notices !== undefined
      ? { ...incoming, notices: current.notices }
      : incoming;

  if (batchesRegressed && current.batches) {
    normalized = { ...normalized, batches: current.batches };
  }

  if (incoming.attempt === current.attempt && isDistillJobActive(normalized.status)) {
    if (current.stopRequested && !normalized.stopRequested) {
      normalized = { ...normalized, stopRequested: true, status: "stopping" };
    } else if (current.pauseRequested && !normalized.pauseRequested) {
      normalized = {
        ...normalized,
        pauseRequested: true,
        status: normalized.status === "running" ? "pausing" : normalized.status,
      };
    }
  }

  if (
    normalized.attempt === current.attempt &&
    normalized.seq === current.seq &&
    JSON.stringify(current) === JSON.stringify(normalized)
  ) {
    return current;
  }
  return normalized;
}

/**
 * Monotonic brief comparison for the same job ID: keeps the higher `(attempt, seq)` snapshot.
 */
export function acceptMonotonicJobBrief(
  current: DistillJobBrief | null | undefined,
  incoming: DistillJobBrief,
): DistillJobBrief {
  if (!current || current.jobId !== incoming.jobId) return incoming;
  if (incoming.attempt < current.attempt) return current;
  if (incoming.attempt === current.attempt && incoming.seq < current.seq) {
    return current;
  }
  return incoming;
}

/**
 * Monotonic mutation-result cache update for a style detail:
 * rejects out-of-order lower-revision mutation responses while preserving the newest job brief.
 */
export function acceptMonotonicStyleDetail(
  current: DistillStyleDetail | null | undefined,
  incoming: DistillStyleDetail,
): DistillStyleDetail {
  if (!current || current.id !== incoming.id) return incoming;
  if (incoming.revision < current.revision) return current;
  if (
    incoming.revision === current.revision &&
    current.activeJob &&
    incoming.activeJob &&
    current.activeJob.jobId === incoming.activeJob.jobId
  ) {
    const newestJob = acceptMonotonicJobBrief(current.activeJob, incoming.activeJob);
    if (newestJob !== incoming.activeJob) {
      return { ...incoming, activeJob: newestJob };
    }
  }
  return incoming;
}

type RawDistillJobRecord = DistillJob & { agyNotices?: DistillAgyNotices | null };
type RawDistillJobSnapshotRecord = DistillJobSnapshot & { agyNotices?: DistillAgyNotices | null };
type RawDistillJobPayload = RawDistillJobRecord | RawDistillJobSnapshotRecord;

interface RawDistillSeparateJobItem {
  materialId?: string | null;
  accepted: boolean;
  reusedExisting?: boolean;
  snapshot?: RawDistillJobPayload | null;
  rejection?: DistillJobRejectedResponse | null;
}

interface RawDistillSeparateJobsResponse {
  operationId: string;
  items?: RawDistillSeparateJobItem[];
}

function isDistillJobSnapshot(raw: RawDistillJobPayload): raw is RawDistillJobSnapshotRecord {
  return "job" in raw && raw.job != null && typeof raw.job === "object";
}

function normalizeJobResponse(raw: RawDistillJobPayload): DistillJob {
  if (isDistillJobSnapshot(raw)) {
    const inner = raw.job as RawDistillJobRecord;
    const notices = raw.notices ?? raw.agyNotices ?? inner.notices ?? inner.agyNotices ?? null;
    return {
      ...inner,
      notices,
      transport: raw.transport ?? inner.transport ?? null,
      deliveryAttempted: raw.deliveryAttempted ?? inner.deliveryAttempted,
      canRetryNonStream: raw.canRetryNonStream ?? inner.canRetryNonStream,
      inCurrentProcess: raw.inCurrentProcess ?? inner.inCurrentProcess,
    };
  }
  const notices = raw.notices ?? raw.agyNotices ?? null;
  if (notices !== raw.notices) {
    return { ...raw, notices };
  }
  return raw;
}

export interface DistillErrorInfo {
  errorCode: string | null;
  httpStatus: number | null;
  selectionSnapshot?: DistillModelSelection | null;
  currentStyleRevision?: number | null;
  currentSourceId?: string | null;
  currentSourceVersion?: number | null;
  activeJob?: DistillJobBrief | null;
}

function parseActiveJobBrief(raw: unknown): DistillJobBrief | null {
  if (!raw || typeof raw !== "object") return null;
  const candidate = raw as Record<string, unknown>;
  if (typeof candidate.jobId !== "string" || typeof candidate.status !== "string") {
    return null;
  }
  return candidate as unknown as DistillJobBrief;
}

function parseModelSelection(raw: unknown): DistillModelSelection | null {
  if (!raw || typeof raw !== "object") return null;
  return raw as DistillModelSelection;
}

function parseDistillConfig(raw: unknown): DistillConfig | null {
  if (!raw || typeof raw !== "object") return null;
  const candidate = raw as Record<string, unknown>;
  if (typeof candidate.defaultTemplateId !== "string" && typeof candidate.revision !== "number") {
    return null;
  }
  return candidate as unknown as DistillConfig;
}

function parseDistillFieldConflicts(raw: unknown): DistillFieldConflict[] {
  if (!Array.isArray(raw)) return [];
  return raw.filter((item): item is DistillFieldConflict => {
    if (!item || typeof item !== "object") return false;
    const rec = item as Record<string, unknown>;
    return (
      typeof rec.field === "string" &&
      typeof rec.baseJson === "string" &&
      typeof rec.currentJson === "string" &&
      typeof rec.proposedJson === "string"
    );
  });
}

/** Extract structured 409 config conflict metadata when `POST /api/distill/config` rejects a stale base. */
export function extractDistillConfigConflict(error: unknown): DistillConfigConflictInfo | null {
  if (!(error instanceof ApiError) || error.code !== 409) return null;
  const details = error.details;
  const config = parseDistillConfig(details?.config ?? details?.currentConfig);
  const appliedFields = Array.isArray(details?.appliedFields)
    ? details.appliedFields.filter((item): item is string => typeof item === "string")
    : [];
  const conflicts = parseDistillFieldConflicts(details?.conflicts);
  return {
    config,
    appliedFields,
    conflicts,
    errorCode: error.errorCode ?? null,
  };
}

export function extractDistillMaterialConflict(error: unknown): DistillMaterial | null {
  if (!(error instanceof ApiError) || error.code !== 409) return null;
  if (error.errorCode !== "material_conflict") return null;
  const current = error.details?.current;
  if (!current || typeof current !== "object") return null;
  const candidate = current as Record<string, unknown>;
  if (typeof candidate.id !== "string" || typeof candidate.revision !== "number") return null;
  return candidate as unknown as DistillMaterial;
}

function parseDistillRefineWork(raw: unknown): DistillRefineWork | null {
  if (!raw || typeof raw !== "object") return null;
  const candidate = raw as Record<string, unknown>;
  if (typeof candidate.id !== "string" || typeof candidate.seq !== "number") return null;
  return candidate as unknown as DistillRefineWork;
}

function parseDistillMaterial(raw: unknown): DistillMaterial | null {
  if (!raw || typeof raw !== "object") return null;
  const candidate = raw as Record<string, unknown>;
  if (typeof candidate.id !== "string" || typeof candidate.revision !== "number") return null;
  return candidate as unknown as DistillMaterial;
}

export function extractDistillRefineConflict(error: unknown): DistillRefineConflictInfo | null {
  if (!(error instanceof ApiError)) return null;
  const details = error.details;
  if (!details) return null;
  return {
    errorCode: error.errorCode ?? null,
    httpStatus: error.code > 0 ? error.code : null,
    work: parseDistillRefineWork(details.work),
    activeWork: parseDistillRefineWork(details.activeWork),
    currentMaterial: parseDistillMaterial(details.currentMaterial),
    currentMaterialRevision:
      typeof details.currentMaterialRevision === "number" ? details.currentMaterialRevision : null,
    selectionSnapshot: parseModelSelection(details.selectionSnapshot),
    hasSubsequentEdits: details.hasSubsequentEdits === true,
  };
}

function parseDistillSelectionState(raw: unknown): DistillSelectionState | null {
  if (!raw || typeof raw !== "object") return null;
  const candidate = raw as Record<string, unknown>;
  if (typeof candidate.workId !== "string" || typeof candidate.seq !== "number") return null;
  return candidate as unknown as DistillSelectionState;
}

function parseMaterialRefs(raw: unknown): DistillMaterialRef[] {
  if (!Array.isArray(raw)) return [];
  return raw.filter((item): item is DistillMaterialRef => {
    if (!item || typeof item !== "object") return false;
    const rec = item as Record<string, unknown>;
    return typeof rec.id === "string" && typeof rec.revision === "number";
  });
}

export function extractDistillSelectionConflict(
  error: unknown,
): DistillSelectionConflictInfo | null {
  if (!(error instanceof ApiError)) return null;
  const details = error.details;
  if (!details) return null;
  return {
    errorCode: error.errorCode ?? null,
    httpStatus: error.code > 0 ? error.code : null,
    current: parseDistillSelectionState(details.current),
    activeWorkId: typeof details.activeWorkId === "string" ? details.activeWorkId : null,
    currentStyleRevision:
      typeof details.currentStyleRevision === "number" ? details.currentStyleRevision : null,
    currentMaterials: parseMaterialRefs(details.currentMaterials),
    selectorModel: parseModelSelection(details.selectorModel),
    distillModel: parseModelSelection(details.distillModel),
  };
}

function parseDistillPdfState(raw: unknown): DistillPdfState | null {
  if (!raw || typeof raw !== "object") return null;
  const candidate = raw as Record<string, unknown>;
  if (typeof candidate.materialId !== "string" || typeof candidate.scanPageCount !== "number") {
    return null;
  }
  return candidate as unknown as DistillPdfState;
}

function parseDistillPdfModel(raw: unknown): DistillPdfOcrModelStatus | null {
  if (!raw || typeof raw !== "object") return null;
  const candidate = raw as Record<string, unknown>;
  if (typeof candidate.state !== "string") return null;
  return candidate as unknown as DistillPdfOcrModelStatus;
}

function parseDistillMaterialPage(raw: unknown): DistillMaterialPage | null {
  if (!raw || typeof raw !== "object") return null;
  const candidate = raw as Record<string, unknown>;
  if (typeof candidate.materialId !== "string" || typeof candidate.pageNumber !== "number") {
    return null;
  }
  return candidate as unknown as DistillMaterialPage;
}

export function extractDistillPdfError(error: unknown): DistillPdfErrorInfo | null {
  if (!(error instanceof ApiError)) return null;
  const details = error.details;
  if (!details) return null;
  return {
    errorCode: error.errorCode ?? null,
    httpStatus: error.code > 0 ? error.code : null,
    state: parseDistillPdfState(details.state),
    model: parseDistillPdfModel(details.model),
    currentMaterial: parseDistillMaterial(details.currentMaterial),
    currentPage: parseDistillMaterialPage(details.currentPage),
  };
}

/** Extract only localized errorCode + optional HTTP status and version/active-job metadata; never surface raw upstream payloads. */
export function extractDistillErrorInfo(error: unknown): DistillErrorInfo {
  if (error instanceof ApiError) {
    const details = error.details;
    return {
      errorCode: error.errorCode ?? null,
      httpStatus: error.code > 0 ? error.code : null,
      selectionSnapshot: parseModelSelection(details?.selectionSnapshot),
      currentStyleRevision:
        typeof details?.currentStyleRevision === "number" ? details.currentStyleRevision : null,
      currentSourceId:
        typeof details?.currentSourceId === "string" ? details.currentSourceId : null,
      currentSourceVersion:
        typeof details?.currentSourceVersion === "number" ? details.currentSourceVersion : null,
      activeJob: parseActiveJobBrief(details?.activeJob),
    };
  }
  return { errorCode: null, httpStatus: null };
}

function normalizeStylesResponse(
  raw: DistillStylesResponse | DistillStyleSummary[],
): DistillStylesResponse {
  if (Array.isArray(raw)) {
    return { styles: raw, activeJobs: [] };
  }
  return {
    styles: Array.isArray(raw?.styles) ? raw.styles : [],
    activeJobs: Array.isArray(raw?.activeJobs) ? raw.activeJobs : [],
  };
}

function normalizeTemplatesResponse(
  raw: DistillTemplate[] | { templates?: DistillTemplate[] },
): DistillTemplate[] {
  if (Array.isArray(raw)) return raw;
  return Array.isArray(raw?.templates) ? raw.templates : [];
}

function normalizeVersionsResponse(
  raw: DistillVersionSummary[] | { versions?: DistillVersionSummary[] },
): DistillVersionSummary[] {
  if (Array.isArray(raw)) return raw;
  return Array.isArray(raw?.versions) ? raw.versions : [];
}

function normalizeUpdateResult(
  raw: DistillStyleUpdateResult | DistillStyleDetail,
): DistillStyleUpdateResult {
  if ("type" in raw && (raw.type === "applied" || raw.type === "partial_conflict" || raw.type === "not_found")) {
    return raw;
  }
  return {
    type: "applied",
    style: raw as DistillStyleDetail,
    appliedFields: [],
    appliedBlockIds: [],
  };
}

function normalizeMergePreviewResult(
  raw: DistillMergePreviewResult | DistillMergePreview,
): DistillMergePreviewResult {
  if ("type" in raw) return raw;
  return { type: "ready", preview: raw };
}

export const distillApi = {
  async listStyles(options?: Options, query = ""): Promise<DistillStylesResponse> {
    const raw = await api.get<DistillStylesResponse | DistillStyleSummary[]>(query ? "distill/styles?q=" + encodeURIComponent(query) : "distill/styles", {
      cache: "no-store",
      ...options,
    });
    return normalizeStylesResponse(raw);
  },

  getStyle(id: string, options?: Options): Promise<DistillStyleDetail> {
    return api.get<DistillStyleDetail>(`distill/styles/${encodeURIComponent(id)}`, {
      cache: "no-store",
      ...options,
    });
  },

  createStyle(request: DistillCreateStyleRequest, options?: Options): Promise<DistillStyleDetail> {
    return api.post<DistillStyleDetail>("distill/styles", request, { ...NO_RETRY, ...options });
  },

  async updateStyle(
    id: string,
    request: DistillStyleUpdateRequest,
    options?: Options,
  ): Promise<DistillStyleUpdateResult> {
    const raw = await api.post<DistillStyleUpdateResult | DistillStyleDetail>(
      `distill/styles/${encodeURIComponent(id)}`,
      request,
      { ...NO_RETRY, ...options },
    );
    return normalizeUpdateResult(raw);
  },

  combineStyles(
    body: {
      operationId?: string;
      name: string;
      selections: DistillCombineBlockSelection[];
    },
    options?: Options,
  ): Promise<DistillStyleDetail> {
    return api.post<DistillStyleDetail>(
      "distill/styles/combine",
      {
        operationId: body.operationId ?? createDistillOperationId(),
        name: body.name,
        selections: body.selections,
      },
      { ...NO_RETRY, ...options },
    );
  },

  duplicateStyle(
    id: string,
    body?: { operationId?: string; name?: string },
    options?: Options,
  ): Promise<DistillStyleDetail> {
    return api.post<DistillStyleDetail>(
      `distill/styles/${encodeURIComponent(id)}/duplicate`,
      { operationId: body?.operationId ?? createDistillOperationId(), name: body?.name },
      { ...NO_RETRY, ...options },
    );
  },

  deleteStyle(
    id: string,
    body?: {
      operationId?: string;
      baseRevision?: number;
      impactFingerprint?: string;
      resolutions?: Record<string, string>;
    },
    options?: Options,
  ): Promise<DistillDeleteResult> {
    return api.post<DistillDeleteResult>(
      `distill/styles/${encodeURIComponent(id)}/delete`,
      {
        operationId: body?.operationId ?? createDistillOperationId(),
        baseRevision: body?.baseRevision,
        impactFingerprint: body?.impactFingerprint,
        resolutions: body?.resolutions,
      },
      { ...NO_RETRY, ...options },
    );
  },

  restoreStyle(
    id: string,
    body?: { operationId?: string; undoOperationId?: string | null },
    options?: Options,
  ): Promise<DistillStyleDetail> {
    return api.post<DistillStyleDetail>(
      `distill/styles/${encodeURIComponent(id)}/restore`,
      {
        operationId: body?.operationId ?? createDistillOperationId(),
        undoOperationId: body?.undoOperationId,
      },
      { ...NO_RETRY, ...options },
    );
  },

  reorderStyles(
    orderedIds: string[],
    operationId = createDistillOperationId(),
    options?: Options,
  ): Promise<DistillStylesResponse> {
    return api
      .post<DistillStylesResponse | DistillStyleSummary[]>(
        "distill/styles/order",
        { operationId, orderedIds },
        { ...NO_RETRY, ...options },
      )
      .then(normalizeStylesResponse);
  },

  uploadCover(
    id: string,
    file: Blob,
    options?: Options,
    meta?: { operationId?: string; baseRevision?: number },
  ): Promise<DistillStyleDetail> {
    const formData = new FormData();
    formData.append("operationId", meta?.operationId ?? createDistillOperationId());
    if (meta?.baseRevision !== undefined) {
      formData.append("baseRevision", String(meta.baseRevision));
    }
    formData.append("file", file);
    return api.postMultipart<DistillStyleDetail>(
      `distill/styles/${encodeURIComponent(id)}/cover`,
      formData,
      { ...NO_RETRY, ...options },
    );
  },

  removeCover(
    id: string,
    operationId = createDistillOperationId(),
    options?: Options,
    baseRevision?: number,
  ): Promise<DistillStyleDetail> {
    return api.post<DistillStyleDetail>(
      `distill/styles/${encodeURIComponent(id)}/cover/remove`,
      { operationId, baseRevision },
      { ...NO_RETRY, ...options },
    );
  },

  async listVersions(styleId: string, options?: Options): Promise<DistillVersionSummary[]> {
    const raw = await api.get<DistillVersionSummary[] | { versions?: DistillVersionSummary[] }>(
      `distill/styles/${encodeURIComponent(styleId)}/versions`,
      { cache: "no-store", ...options },
    );
    return normalizeVersionsResponse(raw);
  },

  getVersion(styleId: string, versionId: string, options?: Options): Promise<DistillVersionDetail> {
    return api.get<DistillVersionDetail>(
      `distill/styles/${encodeURIComponent(styleId)}/versions/${encodeURIComponent(versionId)}`,
      { cache: "no-store", ...options },
    );
  },

  createVersion(
    styleId: string,
    body: { operationId?: string; baseRevision: number; name?: string },
    options?: Options,
  ): Promise<DistillVersionDetail> {
    return api.post<DistillVersionDetail>(
      `distill/styles/${encodeURIComponent(styleId)}/versions`,
      { ...body, operationId: body.operationId ?? createDistillOperationId() },
      { ...NO_RETRY, ...options },
    );
  },

  restoreVersion(
    styleId: string,
    versionId: string,
    body: {
      operationId?: string;
      baseRevision: number;
      blockIds?: string[];
      baseBlockRevisions?: Record<string, number>;
    },
    options?: Options,
  ): Promise<DistillRestoreResult> {
    return api.post<DistillRestoreResult>(
      `distill/styles/${encodeURIComponent(styleId)}/versions/${encodeURIComponent(versionId)}/restore`,
      { ...body, operationId: body.operationId ?? createDistillOperationId() },
      { ...NO_RETRY, ...options },
    );
  },

  duplicateFromVersion(
    styleId: string,
    versionId: string,
    body?: { operationId?: string; name?: string },
    options?: Options,
  ): Promise<DistillStyleDetail> {
    return api.post<DistillStyleDetail>(
      `distill/styles/${encodeURIComponent(styleId)}/versions/${encodeURIComponent(versionId)}/duplicate`,
      { operationId: body?.operationId ?? createDistillOperationId(), name: body?.name },
      { ...NO_RETRY, ...options },
    );
  },

  finalizeStyle(
    styleId: string,
    body: {
      operationId?: string;
      impactFingerprint?: string;
      resolutions?: Record<string, string>;
      baseRevision?: number;
      blockIds?: string[];
      baseBlockRevisions?: Record<string, number>;
      name?: string;
    },
    options?: Options,
  ): Promise<DistillFinalizeResult> {
    return api.post<DistillFinalizeResult>(
      `distill/styles/${encodeURIComponent(styleId)}/finalize`,
      { ...body, operationId: body.operationId ?? createDistillOperationId() },
      { ...NO_RETRY, ...options },
    );
  },

  undoFinalizeStyle(
    styleId: string,
    body: {
      operationId?: string;
      impactFingerprint?: string;
      resolutions?: Record<string, string>;
      baseRevision: number;
      clearFinalization?: boolean;
      previousFinalizedVersionId?: string | null;
      previousFinalizedBlockVersions?: Record<string, string> | null;
    },
    options?: Options,
  ): Promise<DistillStyleDetail> {
    return api.post<DistillStyleDetail>(
      `distill/styles/${encodeURIComponent(styleId)}/finalize/undo`,
      { ...body, operationId: body.operationId ?? createDistillOperationId() },
      { ...NO_RETRY, ...options },
    );
  },

  listPublicationConflicts(
    styleId: string,
    options?: Options,
  ): Promise<
    {
      operationId: string;
      styleId: string;
      domain: string;
      createdAt: number;
      items: {
        assistantId: string;
        assistantName: string;
        entryId: string;
        entryName: string;
        currentContent?: string | null;
        currentFollowing: boolean;
        plannedBefore: string;
        plannedAfter?: string | null;
        resolution?: string | null;
      }[];
    }[]
  > {
    return api.get(`distill/styles/${encodeURIComponent(styleId)}/publication-conflicts`, {
      cache: "no-store",
      ...options,
    });
  },

  dismissPublicationConflict(
    styleId: string,
    operationId: string,
    options?: Options,
  ): Promise<{ discarded: boolean }> {
    return api.post<{ discarded: boolean }>(
      `distill/styles/${encodeURIComponent(styleId)}/publication-conflicts/${encodeURIComponent(operationId)}/dismiss`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  listCandidates(styleId: string, options?: Options): Promise<DistillCandidate[]> {
    return api.get<DistillCandidate[]>(
      `distill/styles/${encodeURIComponent(styleId)}/candidates`,
      { cache: "no-store", ...options },
    );
  },

  adoptCandidate(
    styleId: string,
    request: DistillAdoptCandidateRequest,
    options?: Options,
  ): Promise<DistillAdoptResult> {
    return api.post<DistillAdoptResult>(
      `distill/styles/${encodeURIComponent(styleId)}/candidates/${encodeURIComponent(request.candidateId)}/adopt`,
      request,
      { ...NO_RETRY, ...options },
    );
  },

  discardCandidate(
    styleId: string,
    candidateId: string,
    operationId = createDistillOperationId(),
    options?: Options,
  ): Promise<{ discarded: boolean }> {
    return api.post<{ discarded: boolean }>(
      `distill/styles/${encodeURIComponent(styleId)}/candidates/${encodeURIComponent(candidateId)}/discard`,
      { operationId },
      { ...NO_RETRY, ...options },
    );
  },

  async listTemplates(options?: Options): Promise<DistillTemplate[]> {
    const raw = await api.get<DistillTemplate[] | { templates?: DistillTemplate[] }>(
      "distill/templates",
      { cache: "no-store", ...options },
    );
    return normalizeTemplatesResponse(raw);
  },

  saveTemplate(
    request: DistillTemplateSaveRequest,
    options?: Options,
  ): Promise<DistillTemplateSaveResult> {
    return api.post<DistillTemplateSaveResult>("distill/templates", request, {
      ...NO_RETRY,
      ...options,
    });
  },

  deleteTemplate(
    id: string,
    operationId = createDistillOperationId(),
    options?: Options,
  ): Promise<{ deleted: boolean }> {
    return api.post<{ deleted: boolean }>(
      `distill/templates/${encodeURIComponent(id)}/delete`,
      { operationId },
      { ...NO_RETRY, ...options },
    );
  },

  restoreTemplate(
    id: string,
    body?: { operationId?: string; baselineTemplateId?: string },
    options?: Options,
  ): Promise<DistillTemplate> {
    return api.post<DistillTemplate>(
      `distill/templates/${encodeURIComponent(id)}/restore`,
      {
        operationId: body?.operationId ?? createDistillOperationId(),
        baselineTemplateId: body?.baselineTemplateId,
      },
      { ...NO_RETRY, ...options },
    );
  },

  getConfig(options?: Options): Promise<DistillConfig> {
    return api.get<DistillConfig>("distill/config", { cache: "no-store", ...options });
  },

  async updateConfig(
    request: DistillConfigUpdateRequest,
    options?: Options,
  ): Promise<DistillConfig> {
    const payload: Record<string, unknown> = {
      ...request,
      operationId: request.operationId ?? createDistillOperationId(),
    };
    if (request.base === undefined) {
      delete payload.base;
    }
    if (request.forceOverwriteFields === undefined) {
      delete payload.forceOverwriteFields;
    }
    const raw = await api.post<DistillConfig | DistillConfigUpdateResult>(
      "distill/config",
      payload,
      { ...NO_RETRY, ...options },
    );
    if (raw && typeof raw === "object" && "type" in raw) {
      if (raw.type === "partial_conflict") {
        throw new ApiError(
          "Distill config conflict",
          409,
          "config_conflict",
          raw as unknown as Record<string, unknown>,
        );
      }
      if (raw.type === "applied" && raw.config) {
        return raw.config;
      }
    }
    if (raw && typeof raw === "object" && "config" in raw) {
      const wrapped = parseDistillConfig((raw as { config?: unknown }).config);
      if (wrapped) return wrapped;
    }
    return raw as DistillConfig;
  },

  preview(request: DistillPreviewRequest, options?: Options): Promise<DistillPreviewResponse> {
    return api.post<DistillPreviewResponse>("distill/preview", request, { ...NO_RETRY, ...options });
  },

  async startJob(request: DistillStartJobRequest, options?: Options): Promise<DistillJob> {
    const payload: DistillStartJobRequest =
      request.sourceId == null && request.selection?.sourceId
        ? { ...request, sourceId: request.selection.sourceId }
        : request;
    const raw = await api.post<RawDistillJobPayload>("distill/jobs", payload, {
      ...NO_RETRY,
      ...options,
    });
    return normalizeJobResponse(raw);
  },

  async startSeparateJobs(
    request: DistillStartSeparateJobsRequest,
    options?: Options,
  ): Promise<DistillSeparateJobsResponse> {
    const raw = await api.post<RawDistillSeparateJobsResponse>("distill/jobs/separate", request, {
      ...NO_RETRY,
      ...options,
    });
    return {
      operationId: raw.operationId,
      items: Array.isArray(raw.items)
        ? raw.items.map((item) => ({
            materialId: item.materialId ?? null,
            accepted: Boolean(item.accepted),
            reusedExisting: Boolean(item.reusedExisting),
            job: item.snapshot ? normalizeJobResponse(item.snapshot) : null,
            rejection: item.rejection ?? null,
          }))
        : [],
    };
  },

  async retryJob(request: DistillRetryJobRequest, options?: Options): Promise<DistillJob> {
    const payload: Record<string, unknown> = {
      operationId: request.operationId ?? createDistillOperationId(),
      jobId: request.jobId,
    };
    if (request.streamOverride !== undefined) {
      payload.streamOverride = request.streamOverride;
    }
    if (request.modelOverride !== undefined) {
      payload.modelOverride = request.modelOverride;
    }
    if (request.selectionOverride !== undefined) {
      payload.selectionOverride = request.selectionOverride;
    }
    if (request.selectedBlockIds !== undefined) {
      payload.selectedBlockIds = request.selectedBlockIds;
    }
    if (request.supplementOverride !== undefined) {
      payload.supplementOverride = request.supplementOverride;
    }
    if (request.resendUnconfirmed !== undefined) {
      payload.resendUnconfirmed = request.resendUnconfirmed;
    }
    if (request.useFinishedBatches !== undefined) {
      payload.useFinishedBatches = request.useFinishedBatches;
    }
    const raw = await api.post<RawDistillJobPayload>(
      `distill/jobs/${encodeURIComponent(request.jobId)}/retry`,
      payload,
      { ...NO_RETRY, ...options },
    );
    return normalizeJobResponse(raw);
  },

  async getJob(jobId: string, options?: Options): Promise<DistillJob> {
    const raw = await api.get<RawDistillJobPayload>(
      `distill/jobs/${encodeURIComponent(jobId)}`,
      {
        cache: "no-store",
        retry: 0,
        ...options,
      },
    );
    return normalizeJobResponse(raw);
  },

  async stopJob(
    jobId: string,
    operationId = createDistillOperationId(),
    options?: Options,
  ): Promise<DistillJob> {
    const raw = await api.post<RawDistillJobPayload>(
      `distill/jobs/${encodeURIComponent(jobId)}/stop`,
      { operationId },
      { ...NO_RETRY, ...options },
    );
    return normalizeJobResponse(raw);
  },

  async pauseJob(
    jobId: string,
    operationId = createDistillOperationId(),
    options?: Options,
  ): Promise<DistillJob> {
    const raw = await api.post<RawDistillJobPayload>(
      `distill/jobs/${encodeURIComponent(jobId)}/pause`,
      { operationId },
      { ...NO_RETRY, ...options },
    );
    return normalizeJobResponse(raw);
  },

  async previewMerge(
    request: DistillMergePreviewRequest,
    options?: Options,
  ): Promise<DistillMergePreviewResult> {
    const raw = await api.post<DistillMergePreviewResult | DistillMergePreview>(
      "distill/merge/preview",
      request,
      { ...NO_RETRY, ...options },
    );
    return normalizeMergePreviewResult(raw);
  },

  commitMerge(
    request: DistillMergeApplyRequest,
    options?: Options,
  ): Promise<DistillMergeApplyResult> {
    return api.post<DistillMergeApplyResult>("distill/merge", request, { ...NO_RETRY, ...options });
  },

  undoMerge(
    request: DistillMergeUndoRequest,
    options?: Options,
  ): Promise<DistillMergeUndoResult> {
    return api.post<DistillMergeUndoResult>("distill/merge/undo", request, {
      ...NO_RETRY,
      ...options,
    });
  },

  async listMaterials(styleId: string, options?: Options): Promise<DistillMaterial[]> {
    const raw = await api.get<{ materials?: DistillMaterial[] }>(
      `distill/styles/${encodeURIComponent(styleId)}/materials`,
      { cache: "no-store", ...options },
    );
    return Array.isArray(raw?.materials) ? raw.materials : [];
  },

  importMaterial(
    styleId: string,
    materialId: string,
    file: File,
    options?: Options & { append?: boolean },
  ): Promise<DistillMaterial> {
    const { append, ...kyOptions } = options ?? {};
    const formData = new FormData();
    formData.append("file", file, file.name);
    const params = new URLSearchParams({ materialId });
    if (append) {
      params.set("append", "true");
    }
    return api.postMultipart<DistillMaterial>(
      `distill/styles/${encodeURIComponent(styleId)}/materials?${params.toString()}`,
      formData,
      { ...NO_RETRY, timeout: false, ...kyOptions },
    );
  },

  pasteMaterial(
    styleId: string,
    request: DistillPasteMaterialRequest,
    options?: Options,
  ): Promise<DistillMaterial> {
    return api.post<DistillMaterial>(
      `distill/styles/${encodeURIComponent(styleId)}/materials/paste`,
      {
        materialId: request.materialId,
        title: request.title ?? "",
        text: request.text,
        ...(request.append !== undefined ? { append: request.append } : {}),
      },
      { ...NO_RETRY, timeout: false, ...options },
    );
  },

  downloadMaterialMarkdown(
    materialId: string,
    scope: DistillMarkdownScope = "all",
    options?: Options,
  ): Promise<Blob> {
    return api.getBlob(
      `distill/materials/${encodeURIComponent(materialId)}/markdown?scope=${encodeURIComponent(scope)}`,
      { cache: "no-store", retry: 0, timeout: false, ...options },
    );
  },

  async activateMaterial(
    styleId: string,
    materialId: string | null,
    options?: Options,
  ): Promise<DistillMaterial[]> {
    const raw = await api.post<{ materials?: DistillMaterial[] }>(
      `distill/styles/${encodeURIComponent(styleId)}/materials/activate`,
      { materialId },
      { ...NO_RETRY, ...options },
    );
    return Array.isArray(raw?.materials) ? raw.materials : [];
  },

  getCapacity(
    styleId: string,
    modelId?: string | null,
    options?: Options & { providerId?: string | null },
  ): Promise<DistillCapacity> {
    const { providerId, ...kyOptions } = options ?? {};
    const params = new URLSearchParams();
    if (modelId) params.set("modelId", modelId);
    if (providerId) params.set("providerId", providerId);
    const query = params.toString();
    return api.get<DistillCapacity>(
      `distill/styles/${encodeURIComponent(styleId)}/capacity${query ? `?${query}` : ""}`,
      { cache: "no-store", ...kyOptions },
    );
  },

  editMaterial(
    materialId: string,
    baseRevision: number,
    edit: DistillMaterialEdit,
    options?: Options,
  ): Promise<DistillMaterial> {
    return api.post<DistillMaterial>(
      `distill/materials/${encodeURIComponent(materialId)}/edit`,
      { baseRevision, edit },
      { ...NO_RETRY, ...options },
    );
  },

  changeMaterialCharset(
    materialId: string,
    baseRevision: number,
    charset: string,
    options?: Options,
  ): Promise<DistillMaterial> {
    return api.post<DistillMaterial>(
      `distill/materials/${encodeURIComponent(materialId)}/charset`,
      { baseRevision, charset },
      { ...NO_RETRY, timeout: false, ...options },
    );
  },

  async readMaterialText(
    materialId: string,
    start: number,
    end: number,
    options?: Options,
  ): Promise<string> {
    const raw = await api.get<{ text?: string }>(
      `distill/materials/${encodeURIComponent(materialId)}/text?start=${start}&end=${end}`,
      { cache: "no-store", ...options },
    );
    return typeof raw?.text === "string" ? raw.text : "";
  },

  searchMaterial(
    materialId: string,
    query: string,
    options?: Options,
  ): Promise<DistillMaterialMatches> {
    return api.get<DistillMaterialMatches>(
      `distill/materials/${encodeURIComponent(materialId)}/search?q=${encodeURIComponent(query)}`,
      { cache: "no-store", ...options },
    );
  },

  deleteMaterial(
    materialId: string,
    options?: Options,
  ): Promise<{ deleted: boolean }> {
    return api.post<{ deleted: boolean }>(
      `distill/materials/${encodeURIComponent(materialId)}/delete`,
      {},
      { ...NO_RETRY, ...options },
    );
  },

  restoreMaterial(
    materialId: string,
    options?: Options & { keepOtherActive?: boolean },
  ): Promise<DistillMaterial> {
    const { keepOtherActive = true, ...kyOptions } = options ?? {};
    return api.post<DistillMaterial>(
      `distill/materials/${encodeURIComponent(materialId)}/restore`,
      { keepOtherActive },
      { ...NO_RETRY, ...kyOptions },
    );
  },

  // ---- PDF Local OCR & Proofreading ----

  getOcrModelStatus(options?: Options): Promise<DistillPdfOcrModelStatus> {
    return api.get<DistillPdfOcrModelStatus>("distill/ocr/model", {
      cache: "no-store",
      ...options,
    });
  },

  startOcrModelDownload(options?: Options): Promise<DistillPdfOcrModelStatus> {
    return api.post<DistillPdfOcrModelStatus>("distill/ocr/model/download", {}, {
      ...NO_RETRY,
      ...options,
    });
  },

  cancelOcrModelDownload(options?: Options): Promise<DistillPdfOcrModelStatus> {
    return api.post<DistillPdfOcrModelStatus>("distill/ocr/model/cancel", {}, {
      ...NO_RETRY,
      ...options,
    });
  },

  getPdfState(materialId: string, options?: Options): Promise<DistillPdfState> {
    return api.get<DistillPdfState>(
      `distill/materials/${encodeURIComponent(materialId)}/pdf`,
      { cache: "no-store", retry: 0, ...options },
    );
  },

  getPdfPage(
    materialId: string,
    pageNumber: number,
    options?: Options,
  ): Promise<DistillPdfPageDetail> {
    return api.get<DistillPdfPageDetail>(
      `distill/materials/${encodeURIComponent(materialId)}/pdf/pages/${pageNumber}`,
      { cache: "no-store", ...options },
    );
  },

  startPdfOcr(
    materialId: string,
    params?: DistillPdfStartOcrParams,
    options?: Options,
  ): Promise<DistillPdfStartOcrResponse> {
    return api.post<DistillPdfStartOcrResponse>(
      `distill/materials/${encodeURIComponent(materialId)}/pdf/ocr/start`,
      {
        ...params,
        operationId: params?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  pausePdfOcr(
    materialId: string,
    params?: DistillPdfControlParams,
    options?: Options,
  ): Promise<DistillPdfState> {
    return api.post<DistillPdfState>(
      `distill/materials/${encodeURIComponent(materialId)}/pdf/ocr/pause`,
      {
        ...params,
        operationId: params?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  stopPdfOcr(
    materialId: string,
    params?: DistillPdfControlParams,
    options?: Options,
  ): Promise<DistillPdfState> {
    return api.post<DistillPdfState>(
      `distill/materials/${encodeURIComponent(materialId)}/pdf/ocr/stop`,
      {
        ...params,
        operationId: params?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  savePdfPageProofread(
    materialId: string,
    pageNumber: number,
    params: DistillPdfProofreadParams,
    options?: Options,
  ): Promise<DistillPdfProofreadResponse> {
    return api.post<DistillPdfProofreadResponse>(
      `distill/materials/${encodeURIComponent(materialId)}/pdf/pages/${pageNumber}/proofread`,
      {
        ...params,
        operationId: params.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  rebuildPdfMaterialText(
    materialId: string,
    params?: DistillPdfRebuildParams,
    options?: Options,
  ): Promise<DistillPdfRebuildResponse> {
    return api.post<DistillPdfRebuildResponse>(
      `distill/materials/${encodeURIComponent(materialId)}/pdf/rebuild`,
      {
        ...params,
        operationId: params?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, timeout: false, ...options },
    );
  },

  attachPdfOriginal(
    materialId: string,
    baseRevision: number,
    file: File,
    options?: Options,
  ): Promise<DistillPdfAttachOriginalResponse> {
    const formData = new FormData();
    formData.append("baseRevision", String(baseRevision));
    formData.append("file", file, file.name);
    return api.postMultipart<DistillPdfAttachOriginalResponse>(
      `distill/materials/${encodeURIComponent(materialId)}/pdf/original?baseRevision=${encodeURIComponent(String(baseRevision))}`,
      formData,
      { ...NO_RETRY, timeout: false, ...options },
    );
  },

  // ---- AI Selection ----

  async listSelectionWorks(
    styleId: string,
    options?: Options,
  ): Promise<DistillSelectionState[]> {
    const raw = await api.get<{ works?: DistillSelectionState[] }>(
      `distill/styles/${encodeURIComponent(styleId)}/selection`,
      { cache: "no-store", ...options },
    );
    return Array.isArray(raw?.works) ? raw.works : [];
  },

  previewSelection(
    request: DistillSelectionStartRequest,
    options?: Options,
  ): Promise<DistillSelectionPreview> {
    return api.post<DistillSelectionPreview>(
      `distill/styles/${encodeURIComponent(request.styleId)}/selection/preview`,
      request,
      { ...NO_RETRY, ...options },
    );
  },

  startSelection(
    request: DistillSelectionStartRequest,
    options?: Options,
  ): Promise<DistillSelectionState> {
    return api.post<DistillSelectionState>(
      `distill/styles/${encodeURIComponent(request.styleId)}/selection`,
      {
        ...request,
        operationId: request.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  getSelectionWork(
    workId: string,
    options?: Options,
  ): Promise<DistillSelectionState> {
    return api.get<DistillSelectionState>(`distill/selection/${encodeURIComponent(workId)}`, {
      cache: "no-store",
      retry: 0,
      ...options,
    });
  },

  reviewSelection(
    workId: string,
    action: DistillSelectionReviewAction,
    options?: Options,
  ): Promise<DistillSelectionActionResponse> {
    return api.post<DistillSelectionActionResponse>(
      `distill/selection/${encodeURIComponent(workId)}/review`,
      {
        ...action,
        operationId: action.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  pauseSelection(
    workId: string,
    params?: DistillSelectionControlParams,
    options?: Options,
  ): Promise<DistillSelectionActionResponse> {
    return api.post<DistillSelectionActionResponse>(
      `distill/selection/${encodeURIComponent(workId)}/pause`,
      {
        ...params,
        operationId: params?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  stopSelection(
    workId: string,
    params?: DistillSelectionControlParams,
    options?: Options,
  ): Promise<DistillSelectionActionResponse> {
    return api.post<DistillSelectionActionResponse>(
      `distill/selection/${encodeURIComponent(workId)}/stop`,
      {
        ...params,
        operationId: params?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  resumeSelection(
    workId: string,
    request?: DistillSelectionResumeRequest,
    options?: Options,
  ): Promise<DistillSelectionActionResponse> {
    return api.post<DistillSelectionActionResponse>(
      `distill/selection/${encodeURIComponent(workId)}/resume`,
      {
        ...request,
        operationId: request?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  updateSelectionQuery(
    workId: string,
    request: DistillSelectionUpdateQueryRequest,
    options?: Options,
  ): Promise<DistillSelectionActionResponse> {
    return api.post<DistillSelectionActionResponse>(
      `distill/selection/${encodeURIComponent(workId)}/search`,
      {
        ...request,
        operationId: request.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  proceedSelection(
    workId: string,
    request?: DistillSelectionProceedRequest,
    options?: Options,
  ): Promise<DistillSelectionActionResponse> {
    return api.post<DistillSelectionActionResponse>(
      `distill/selection/${encodeURIComponent(workId)}/proceed`,
      {
        ...request,
        operationId: request?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  inspectSelectionReuse(
    workId: string,
    options?: Options,
  ): Promise<DistillSelectionReuseReport> {
    return api.get<DistillSelectionReuseReport>(
      `distill/selection/${encodeURIComponent(workId)}/reuse`,
      { cache: "no-store", ...options },
    );
  },

  reuseSelection(
    workId: string,
    request: DistillSelectionReuseRequest,
    options?: Options,
  ): Promise<DistillSelectionState> {
    return api.post<DistillSelectionState>(
      `distill/selection/${encodeURIComponent(workId)}/reuse`,
      {
        ...request,
        sourceWorkId: request.sourceWorkId ?? workId,
        operationId: request.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  readSelectionCandidateText(
    workId: string,
    candidateId: string,
    contextChars = 0,
    options?: Options,
  ): Promise<DistillSelectionTextSlice> {
    const query = contextChars > 0 ? `?contextChars=${encodeURIComponent(String(contextChars))}` : "";
    return api.get<DistillSelectionTextSlice>(
      `distill/selection/${encodeURIComponent(workId)}/candidates/${encodeURIComponent(candidateId)}/text${query}`,
      { cache: "no-store", ...options },
    );
  },

  readSelectionAllowedText(
    workId: string,
    materialId: string,
    start: number,
    end: number,
    options?: Options,
  ): Promise<DistillSelectionTextSlice> {
    return api.get<DistillSelectionTextSlice>(
      `distill/selection/${encodeURIComponent(workId)}/materials/${encodeURIComponent(materialId)}/text?start=${start}&end=${end}`,
      { cache: "no-store", ...options },
    );
  },

  // ---- AI Refine ----

  estimateRefine(
    params: DistillRefineEstimateParams,
    options?: Options,
  ): Promise<DistillRefineEstimate> {
    return api.post<DistillRefineEstimate>("distill/refine/estimate", params, {
      ...NO_RETRY,
      ...options,
    });
  },

  startRefine(
    params: DistillRefineStartParams,
    options?: Options,
  ): Promise<DistillRefineWork> {
    return api.post<DistillRefineWork>(
      "distill/refine",
      {
        ...params,
        operationId: params.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  async listRefineWorks(
    styleId: string,
    options?: Options & { materialId?: string | null; includeItems?: boolean },
  ): Promise<DistillRefineWork[]> {
    const { materialId, includeItems, ...kyOptions } = options ?? {};
    const params = new URLSearchParams({ styleId });
    if (materialId) params.set("materialId", materialId);
    if (includeItems !== undefined) params.set("includeItems", includeItems ? "true" : "false");
    const raw = await api.get<{ works?: DistillRefineWork[] }>(
      `distill/refine?${params.toString()}`,
      { cache: "no-store", ...kyOptions },
    );
    return Array.isArray(raw?.works) ? raw.works : [];
  },

  getRefineWork(
    workId: string,
    options?: Options & { includeItems?: boolean },
  ): Promise<DistillRefineWork> {
    const { includeItems, ...kyOptions } = options ?? {};
    const query =
      includeItems === undefined ? "" : `?includeItems=${includeItems ? "true" : "false"}`;
    return api.get<DistillRefineWork>(`distill/refine/${encodeURIComponent(workId)}${query}`, {
      cache: "no-store",
      retry: 0,
      ...kyOptions,
    });
  },

  pauseRefine(
    workId: string,
    params?: DistillRefineControlParams,
    options?: Options,
  ): Promise<DistillRefineActionResponse> {
    return api.post<DistillRefineActionResponse>(
      `distill/refine/${encodeURIComponent(workId)}/pause`,
      {
        ...params,
        operationId: params?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  stopRefine(
    workId: string,
    params?: DistillRefineControlParams,
    options?: Options,
  ): Promise<DistillRefineActionResponse> {
    return api.post<DistillRefineActionResponse>(
      `distill/refine/${encodeURIComponent(workId)}/stop`,
      {
        ...params,
        operationId: params?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  resumeRefine(
    workId: string,
    params?: DistillRefineResumeParams,
    options?: Options,
  ): Promise<DistillRefineActionResponse> {
    return api.post<DistillRefineActionResponse>(
      `distill/refine/${encodeURIComponent(workId)}/resume`,
      {
        ...params,
        operationId: params?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  applyRefineItem(
    workId: string,
    params: DistillRefineItemActionParams,
    options?: Options,
  ): Promise<DistillRefineActionResponse> {
    return api.post<DistillRefineActionResponse>(
      `distill/refine/${encodeURIComponent(workId)}/item`,
      {
        ...params,
        operationId: params.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  applyRefineBulk(
    workId: string,
    params: DistillRefineBulkActionParams,
    options?: Options,
  ): Promise<DistillRefineActionResponse> {
    return api.post<DistillRefineActionResponse>(
      `distill/refine/${encodeURIComponent(workId)}/bulk`,
      {
        ...params,
        operationId: params.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  restoreRefineOriginal(
    workId: string,
    params?: DistillRefineRestoreParams,
    options?: Options,
  ): Promise<DistillRefineActionResponse> {
    return api.post<DistillRefineActionResponse>(
      `distill/refine/${encodeURIComponent(workId)}/restore`,
      {
        ...params,
        operationId: params?.operationId ?? createDistillOperationId(),
      },
      { ...NO_RETRY, ...options },
    );
  },

  getHabitReference(options?: Options): Promise<DistillHabitSnapshot> {
    return api.get<DistillHabitSnapshot>("distill/habit-reference", { ...NO_RETRY, ...options });
  },

  updateHabitReferenceConfig(
    request: DistillHabitConfigUpdateRequest,
    options?: Options,
  ): Promise<DistillHabitConfigActionResponse> {
    return api.post<DistillHabitConfigActionResponse>("distill/habit-reference/config", request, {
      ...NO_RETRY,
      ...options,
    });
  },

  generateHabitReference(
    request: DistillHabitGenerateRequest,
    options?: Options,
  ): Promise<DistillHabitGenerateResponse> {
    return api.post<DistillHabitGenerateResponse>("distill/habit-reference/generate", request, {
      ...NO_RETRY,
      ...options,
    });
  },

  stopHabitReference(options?: Options): Promise<DistillHabitSnapshot> {
    return api.post<DistillHabitSnapshot>("distill/habit-reference/stop", {}, {
      ...NO_RETRY,
      ...options,
    });
  },

  deleteHabitReferenceProfile(
    profileKey: string,
    options?: Options,
  ): Promise<DistillHabitConfigActionResponse> {
    return api.post<DistillHabitConfigActionResponse>(
      "distill/habit-reference/profiles/delete",
      { profileKey },
      { ...NO_RETRY, ...options },
    );
  },
};
