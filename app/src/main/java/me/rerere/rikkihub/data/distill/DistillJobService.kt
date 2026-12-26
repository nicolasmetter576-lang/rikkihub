package me.rerere.rikkihub.data.distill

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.service.DistillForegroundService
import me.rerere.rikkihub.service.compressionInputBudget
import me.rerere.rikkihub.service.knownContextWindow
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tavern.token.TokenCounter

private const val TAG = "DistillJobService"

/** Request parameters for launching a single-document full/selection/partial distillation job. */
@Serializable
data class DistillStartJobParams(
    val operationId: String = Uuid.random().toString(),
    val styleId: String,
    /** Optional scope override; null uses the style's persisted extractScopeMode. */
    val scopeMode: DistillExtractScopeMode? = null,
    /** Optional explicit selection override for SELECTION scope. */
    val selectionOverride: DistillTextSelection? = null,
    /** Optional target mode override; null uses the style's persisted extractTargetMode. */
    val targetMode: DistillExtractTargetMode? = null,
    /** Optional explicit block IDs (or unique built-in keys) to extract. */
    val selectedBlockIds: List<String>? = null,
    /** Optional template ID override; null uses style's templateId or default config. */
    val templateIdOverride: String? = null,
    /** Optional in-memory template override (e.g. temporary prompt edits for this run). */
    val templateOverride: DistillTemplate? = null,
    /** Optional output format override for this run. */
    val outputFormatOverride: DistillOutputFormat? = null,
    /** Optional per-block temporary overrides for this run only. */
    val blockOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
    /** Optional custom supplement instruction override; null uses style's saved supplementText. */
    val supplementOverride: String? = null,
    /** Optional temporary model/effort/stream override for this run only. */
    val modelOverride: DistillModelSelection? = null,
    /** Optional pre-loaded distill config to avoid an extra lookup. */
    val defaultConfig: DistillConfig? = null,
    /** Prior job ID when started via explicit manual retry (increments attempt counter). */
    val retryOfJobId: String? = null,
    /** Optional style revision last seen by caller; rejected on mismatch instead of silently running on a changed draft. */
    val baseRevision: Long? = null,
    /** Optional source ID last seen by caller; rejected on mismatch. */
    val sourceId: String? = null,
    /** Optional source version last seen by caller; rejected on mismatch. */
    val sourceVersion: Long? = null,
    /** Optional exact full source text last seen by caller; rejected if it differs from persisted source text. */
    val sourceText: String? = null,
    /** How to divide an imported book that may not fit into one request. */
    val batchOptions: DistillBatchOptions = DistillBatchOptions(),
)

/** Explicit user-triggered retry parameters (never triggered automatically). */
@Serializable
data class DistillRetryJobParams(
    val operationId: String = Uuid.random().toString(),
    val jobId: String,
    /** Set to `false` for manual non-streaming retry on stream-incompatible gateways. */
    val streamOverride: Boolean? = null,
    /** Optional replacement model/effort selection when retrying in-place. */
    val modelOverride: DistillModelSelection? = null,
    /** Optional replacement selection when narrowing input after budget/truncation error. */
    val selectionOverride: DistillTextSelection? = null,
    /** Optional replacement target block IDs when narrowing output blocks. */
    val selectedBlockIds: List<String>? = null,
    /** Optional replacement supplement instruction. */
    val supplementOverride: String? = null,
    /** The user accepts that batches with an unknown result may be charged twice. */
    val resendUnconfirmed: Boolean = false,
    /** Skip unfinished batches and write the style from the finished ones. */
    val useFinishedBatches: Boolean = false,
)

/**
 * Job snapshot enriched with transient execution metadata.
 *
 * Keeps AGY compaction/budget notices ([notices]) separate from [DistillJob.inputReceiptStatus]
 * and [DistillJob.errorCode] so none can mask another in mobile UI or Web API projections.
 */
@Serializable
data class DistillJobSnapshot(
    val job: DistillJob,
    val notices: DistillAgyNotices = DistillAgyNotices(),
    val transport: DistillTransportMode? = null,
    val deliveryAttempted: Boolean = false,
    val canRetryNonStream: Boolean = false,
    val inCurrentProcess: Boolean = false,
)

sealed interface DistillJobStartResult {
    data class Accepted(
        val job: DistillJob,
        val snapshot: DistillJobSnapshot,
        val reusedExisting: Boolean = false,
    ) : DistillJobStartResult

    data class Rejected(
        val errorCode: String,
        val selectionSnapshot: DistillModelSelection? = null,
        val activeJob: DistillJobBrief? = null,
        val currentStyleRevision: Long? = null,
        val currentSourceId: String? = null,
        val currentSourceVersion: Long? = null,
    ) : DistillJobStartResult
}

sealed interface DistillJobControlResult {
    data class Updated(
        val job: DistillJob,
        val snapshot: DistillJobSnapshot,
    ) : DistillJobControlResult

    data class NotFound(val jobId: String) : DistillJobControlResult
}

/**
 * Application-scoped manager for Distillation Phase 1 extraction jobs.
 *
 * Shared by mobile Compose (G2) and embedded Ktor Web API (F):
 * - Owns job execution on [appScope] so closing pages/browsers never cancels running jobs,
 * - Atomically validates caller-seen revision/source/selection and freezes source ID+version,
 *   exact selection, target block base contents, effective template/supplement/format, model,
 *   and restore generation in ONE Room transaction before dispatching,
 * - Replays only exact same-request operations in the same restore generation without treating
 *   a different active job or different scope as accepted,
 * - Explicit [retry] strictly reuses the prior job's frozen snapshot overlaid only with explicit
 *   user overrides (never expanding selection or switching model/source from live style edits),
 * - Enforces single-wrap `UsageRecorder.wrapOrSelf` (`UsageSource.DISTILL`) and `sensitiveContent=true`,
 * - Immediately clears temporary preview/finish state on `StreamChunk.Reset` while keeping usage,
 * - Implements honest Stop (withdraw/cancel + retain partial output) and single-batch Pause
 *   (mark pause intent without claiming remote pause; retain returned output in candidate),
 * - Reconciles orphaned active jobs AND BackupManager-frozen `NEEDS_VERIFICATION` jobs with
 *   preview text into visible incomplete candidates using frozen baselines without auto-retrying,
 * - Guards first-extract auto-apply against concurrent style edits, deletions, stale
 *   `activeJobId`/`activeJobAttempt`, and backup restore generation changes.
 */
class DistillJobService(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val materials: DistillMaterialService,
    private val materialStore: DistillMaterialStore,
    private val templateLoader: DistillTemplateLoader = DistillTemplateLoader(context),
    private val restoreGenerationProvider: () -> String = { distillStorageRestoreGeneration(context) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val foregroundKeepAlive: (jobId: String, acquire: Boolean) -> Unit = { jobId, acquire ->
        if (acquire) DistillForegroundService.acquire(context, jobId)
        else DistillForegroundService.release(context, jobId)
    },
) {
    private val dao: DistillDao get() = database.distillDao()
    val processToken: String = Uuid.random().toString()

    // Lock ordering: reconcileMutex -> runsMutex (never reversed).
    private val runsMutex = Mutex()
    private val batchExecutor = DistillBatchExecutor(database, materialStore, providerManager, usageRecorder, clock)
    private val reconcileMutex = Mutex()
    @Volatile
    private var reconciledGeneration: String? = null

    private val activeRuns = LinkedHashMap<String, ActiveRun>()
    private val activeRunIds = ConcurrentHashMap.newKeySet<String>()
    private val liveSnapshots = MutableStateFlow<Map<String, DistillJobSnapshot>>(emptyMap())
    private val runtimeMetaByJob = ConcurrentHashMap<String, JobRuntimeMeta>()

    private class ActiveRun(
        val jobId: String,
        val styleId: String,
        val attempt: Int,
        val restoreGeneration: String,
        val seq: AtomicLong,
        val stopRequested: AtomicBoolean = AtomicBoolean(false),
        val pauseRequested: AtomicBoolean = AtomicBoolean(false),
        val capture: DistillAttemptCapture = DistillAttemptCapture(),
        @Volatile var coroutineJob: Job? = null,
    )

    private data class JobRuntimeMeta(
        val attempt: Int,
        val notices: DistillAgyNotices = DistillAgyNotices(),
        val transport: DistillTransportMode? = null,
        val deliveryAttempted: Boolean = false,
        val canRetryNonStream: Boolean = false,
        val updatedAt: Long = 0L,
    )

    private data class PreparedExecution(
        val targetStyleRevision: Long,
        val isFirstExtract: Boolean,
        val boundTemplate: DistillTemplate,
        val effectiveOutputFormat: DistillOutputFormat,
        val targetBlockBaseContents: Map<String, String>,
        val assembled: DistillAssembledPrompt,
        val target: DistillResolvedTarget,
        val batching: PreparedBatching? = null,
    )

    /** What a job needs to read a book in parts, or to start doing so when one request turns out too long. */
    private data class PreparedBatching(
        val request: DistillPromptRequest,
        val builtIns: DistillBuiltInTemplates,
        val slots: List<DistillPromptSlot>,
        val promptKey: String,
        /** The whole selection as one batch; null when the job may not be divided any further than it is. */
        val whole: DistillBatchPlan? = null,
        val textFile: String? = null,
        val noteTokens: Int? = null,
        val useFinishedOnly: Boolean = false,
    ) {
        val generalPrompt: String get() = request.generalPromptOverride ?: request.template.generalPrompt
    }

    /** Batches to store with a new job; empty when it starts as a single request. */
    private data class AcceptedBatches(
        val batching: PreparedBatching,
        val rows: List<DistillBatchEntity>,
    )

    private sealed interface TxStartOutcome {
        data class Created(
            val job: DistillJob,
            val execution: PreparedExecution,
        ) : TxStartOutcome

        data class Replayed(
            val job: DistillJob,
        ) : TxStartOutcome

        data class Rejected(
            val rejection: DistillJobStartResult.Rejected,
        ) : TxStartOutcome
    }

    private sealed interface CurrentSourceLoad {
        data class Present(
            val source: DistillSource,
            val contentBlobId: String,
        ) : CurrentSourceLoad

        data object Missing : CurrentSourceLoad
        data object Inconsistent : CurrentSourceLoad
        data object Unavailable : CurrentSourceLoad
    }

    private sealed interface SelectionCheck {
        data class Valid(
            val normalized: DistillTextSelection,
            val slicedText: String,
        ) : SelectionCheck

        data class Invalid(val errorCode: String) : SelectionCheck
    }

    @Serializable
    private data class DistillJobFrozenBasis(
        val jobId: String,
        val operationId: String,
        val styleId: String,
        val restoreGeneration: String,
        val targetStyleRevision: Long,
        val isFirstExtract: Boolean,
        val sourceId: String? = null,
        val sourceVersion: Long = 0L,
        val sourceTitle: String = "",
        val sourceSha256: String = "",
        val isExcerpt: Boolean = false,
        val scopeMode: DistillExtractScopeMode = DistillExtractScopeMode.FULL,
        val selection: DistillTextSelection? = null,
        val targetMode: DistillExtractTargetMode = DistillExtractTargetMode.FULL,
        val selectedBlockIds: List<String>? = null,
        val expectedBlocks: List<DistillExpectedBlock> = emptyList(),
        val targetBlockBaseContents: Map<String, String> = emptyMap(),
        val templateId: String,
        val boundTemplate: DistillTemplate,
        val outputFormat: DistillOutputFormat = DistillOutputFormat(),
        val blockOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
        val supplementText: String = "",
        val modelSelection: DistillModelSelection = DistillModelSelection(),
        val retryOfJobId: String? = null,
        val requestFingerprint: String = "",
    )

    @Serializable
    private data class FingerprintBlockOverride(
        val key: String,
        val value: DistillBlockRunOverride,
    )

    @Serializable
    private data class StartRequestFingerprintPayload(
        val kind: String = "start",
        val styleId: String,
        val baseRevision: Long? = null,
        val sourceId: String? = null,
        val sourceVersion: Long? = null,
        val sourceTextDigest: String? = null,
        val scopeMode: DistillExtractScopeMode? = null,
        val selectionOverride: DistillTextSelection? = null,
        val targetMode: DistillExtractTargetMode? = null,
        val selectedBlockIds: List<String>? = null,
        val templateIdOverride: String? = null,
        val templateOverride: DistillTemplate? = null,
        val outputFormatOverride: DistillOutputFormat? = null,
        val blockOverrides: List<FingerprintBlockOverride> = emptyList(),
        val supplementOverride: String? = null,
        val modelOverride: DistillModelSelection? = null,
        val retryOfJobId: String? = null,
        val batchOptions: DistillBatchOptions = DistillBatchOptions(),
    )

    @Serializable
    private data class RetryRequestFingerprintPayload(
        val kind: String = "retry",
        val jobId: String,
        val streamOverride: Boolean? = null,
        val modelOverride: DistillModelSelection? = null,
        val selectionOverride: DistillTextSelection? = null,
        val selectedBlockIds: List<String>? = null,
        val supplementOverride: String? = null,
        val resendUnconfirmed: Boolean = false,
        val useFinishedBatches: Boolean = false,
    )

    /**
     * Resolve effective model/provider/effort/transport without launching a job.
     * Useful for UI validation (SIWC warning, missing/disabled model in-place replacement).
     */
    fun resolveModelPreview(
        requestSelection: DistillModelSelection? = null,
        styleSelection: DistillModelSelection? = null,
        configDefaultSelection: DistillModelSelection? = null,
    ): DistillModelResolution = DistillGeneration.resolveTarget(
        settings = settingsStore.settingsFlow.value,
        requestSelection = requestSelection,
        styleSelection = styleSelection,
        configDefaultSelection = configDefaultSelection,
    )

    /** How much source text fits next to the saved template and supplement; null when the style is gone. */
    suspend fun capacity(styleId: String, modelOverride: DistillModelSelection?): DistillCapacity? =
        withContext(Dispatchers.IO) {
            val builtIns = templateLoader.loadBuiltIns()
            database.withTransaction {
                val styleRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null } ?: return@withTransaction null
                val resolution = resolveModelPreview(
                    requestSelection = modelOverride,
                    styleSelection = DistillEntityCodec.decodeModelSelection(styleRow.modelConfigJson),
                    configDefaultSelection = loadDefaultConfigInTx()?.defaultModel,
                )
                val target = (resolution as? DistillModelResolution.Ready)?.target
                    ?: return@withTransaction DistillCapacity()
                val template = decodeTemplateBlobInTx(styleRow.templateSnapshotBlobId)
                    ?: templateLoader.resolveTemplate(styleRow.templateId, loadUserTemplatesInTx())
                val prompt = DistillPrompt.assemble(
                    request = DistillPromptRequest(
                        template = DistillPrompt.bindTemplateToStyle(template, loadStyleBlocksInTx(styleId)),
                        sourceText = "",
                        outputFormatOverride = DistillEntityCodec.decodeOutputFormat(styleRow.outputFormatJson),
                        customInstruction = DistillChunkCodec.readBlob(dao, styleRow.supplementBlobId),
                    ),
                    builtIns = builtIns,
                )
                DistillCapacity(
                    modelName = target.model.displayName.ifBlank { target.model.modelId },
                    contextWindow = target.model.knownContextWindow(),
                    availableTokens = compressionInputBudget(target.model, target.params.maxTokens)
                        ?.let { maxOf(0, it - TokenCounter.count(prompt.systemPrompt)) },
                )
            }
        }

    /**
     * Reconcile any in-flight jobs left by a dead process or brought in by a backup restore,
     * including `NEEDS_VERIFICATION` jobs already frozen by `BackupManager` that still hold
     * streaming preview/output without a materialized candidate.
     *
     * Never auto-resends or auto-retries. Uses only frozen target-block baselines (never live
     * style text) when constructing visible incomplete candidates.
     */
    suspend fun reconcileOrphanedJobs(): List<DistillJob> = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            val currentGen = requireRestoreGeneration()
            val now = clock()

            val updatedJobs = runsMutex.withLock {
                val heldJobIds = activeRuns.keys.toSet()
                val reconciledList = database.withTransaction {
                    val candidates = buildList {
                        addAll(dao.listOrphanedInFlightJobs(processToken, currentGen))
                        for (attention in dao.listAttentionJobs()) {
                            if (none { it.id == attention.id }) {
                                add(attention)
                            }
                        }
                    }
                    if (candidates.isEmpty()) {
                        return@withTransaction emptyList<DistillJob>()
                    }

                    val results = ArrayList<DistillJob>()
                    for (stale in candidates) {
                        val fresh = dao.getJob(stale.id) ?: continue
                        val status = DistillEntityCodec.parseJobStatus(fresh.status)
                        val ownedHere = status.isActive &&
                            fresh.id in heldJobIds &&
                            fresh.processToken == processToken &&
                            fresh.restoreGeneration == currentGen
                        if (ownedHere) continue

                        val isOrphanedActive = status.isActive
                        val isFrozenNeedsCandidate = status == DistillJobStatus.NEEDS_VERIFICATION && (
                            !fresh.streamingPreviewBlobId.isNullOrBlank() ||
                                (fresh.candidateId == null && !fresh.outputBlobId.isNullOrBlank()) ||
                                (fresh.finishedAt == null && fresh.processToken.isEmpty())
                            )
                        if (!isOrphanedActive && !isFrozenNeedsCandidate) continue

                        val styleRow = dao.getStyle(fresh.styleId)
                        val styleAlive = styleRow != null && styleRow.deletedAt == null

                        val existingOutputText = DistillChunkCodec.readBlob(dao, fresh.outputBlobId)
                            .takeIf { it.isNotBlank() }
                        val previewText = DistillChunkCodec.readBlob(dao, fresh.streamingPreviewBlobId)
                            .takeIf { it.isNotBlank() }
                        val retainedText = existingOutputText ?: previewText

                        var candidateId = fresh.candidateId
                        var outputBlobId = fresh.outputBlobId
                        if (retainedText != null) {
                            if (outputBlobId.isNullOrBlank()) {
                                outputBlobId = if (existingOutputText == null && !fresh.streamingPreviewBlobId.isNullOrBlank()) {
                                    fresh.streamingPreviewBlobId
                                } else {
                                    DistillChunkCodec.writeBlob(dao, retainedText)
                                }
                            }
                            if (candidateId == null && styleAlive) {
                                val frozenBasis = loadFrozenBasisInTx(fresh.id)
                                val expectedBlocks = frozenBasis?.expectedBlocks?.takeIf { it.isNotEmpty() }
                                    ?: DistillEntityCodec.decodeExpectedBlocks(fresh.expectedBlocksJson)
                                val templateSnap = frozenBasis?.boundTemplate
                                    ?: decodeTemplateBlobInTx(fresh.templateSnapshotBlobId)
                                val parseResult = DistillPrompt.parseResultForExpectedBlocks(
                                    rawOutput = retainedText,
                                    expectedBlocks = expectedBlocks,
                                    tier = templateSnap?.tier ?: DistillTier.BRIEF,
                                )
                                val frozenBaseByBlock = frozenBasis?.targetBlockBaseContents ?: emptyMap()
                                candidateId = persistCandidateInTx(
                                    styleId = fresh.styleId,
                                    jobId = fresh.id,
                                    attempt = fresh.attempt,
                                    baseStyleRevision = fresh.targetStyleRevision,
                                    isCompleteOutput = false,
                                    status = DistillCandidateStatus.INCOMPLETE,
                                    rawText = retainedText,
                                    payload = parseResult.toCandidatePayload(frozenBaseByBlock, templateSnap),
                                    now = now,
                                )
                            }
                        }

                        val oldPreviewBlob = fresh.streamingPreviewBlobId
                        val changed = isOrphanedActive ||
                            !oldPreviewBlob.isNullOrBlank() ||
                            candidateId != fresh.candidateId ||
                            outputBlobId != fresh.outputBlobId ||
                            fresh.finishedAt == null ||
                            fresh.processToken.isNotEmpty()
                        if (!changed) continue

                        val reconciled = fresh.copy(
                            status = DistillJobStatus.NEEDS_VERIFICATION.name,
                            processToken = "",
                            outputConfirmed = false,
                            streamingPreviewBlobId = null,
                            outputBlobId = outputBlobId,
                            candidateId = candidateId,
                            finishedAt = fresh.finishedAt ?: now,
                            updatedAt = now,
                            seq = fresh.seq + 1L,
                        )
                        dao.updateJob(reconciled)
                        if (!oldPreviewBlob.isNullOrBlank() && oldPreviewBlob != outputBlobId) {
                            DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldPreviewBlob)
                        }
                        results.add(hydrateJobInTx(reconciled))
                    }
                    results
                }
                reconciledGeneration = currentGen
                reconciledList
            }

            for (job in updatedJobs) {
                publishSnapshot(buildSnapshot(job, inCurrentProcess = false))
            }
            updatedJobs
        }
    }

    /**
     * Accept and start a distillation job.
     *
     * Atomically checks idempotent same-request replay, verifies caller-seen `baseRevision`,
     * `sourceId`, `sourceVersion`, `sourceText`, and exact `selection`, and freezes source,
     * selection, target block base contents, effective template/supplement/format, model, and
     * restore generation inside ONE Room transaction before launching execution.
     */
    suspend fun start(params: DistillStartJobParams): DistillJobStartResult = withContext(Dispatchers.IO) {
        if (params.operationId.isBlank()) {
            return@withContext DistillJobStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT)
        }
        val builtIns = templateLoader.loadBuiltIns()
        val settingsSnapshot = settingsStore.settingsFlow.value
        val callerFingerprint = computeStartRequestFingerprint(params)
        // Read outside the transaction: the selected chapters can be millions of characters.
        val material = materials.activeSource(params.styleId)

        acceptJobWhenReconciled { currentGen, now ->
            acceptStartInTx(
                params = params,
                material = material,
                callerFingerprint = callerFingerprint,
                builtIns = builtIns,
                settingsSnapshot = settingsSnapshot,
                currentGen = currentGen,
                now = now,
            )
        }
    }

    /**
     * Explicit user-initiated retry of an existing job.
     *
     * Never triggered automatically. Reconstructs the retry strictly from the prior job's frozen
     * snapshot overlaid only with explicit retry overrides (`streamOverride`, `modelOverride`,
     * `selectionOverride`, `selectedBlockIds`, `supplementOverride`), never reading live style
     * edits to expand selection or switch model/template/source.
     */
    suspend fun retry(params: DistillRetryJobParams): DistillJobStartResult = withContext(Dispatchers.IO) {
        if (params.operationId.isBlank()) {
            return@withContext DistillJobStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT)
        }
        val builtIns = templateLoader.loadBuiltIns()
        val settingsSnapshot = settingsStore.settingsFlow.value
        val callerFingerprint = computeRetryRequestFingerprint(params)

        acceptJobWhenReconciled { currentGen, now ->
            acceptRetryInTx(
                params = params,
                callerFingerprint = callerFingerprint,
                builtIns = builtIns,
                settingsSnapshot = settingsSnapshot,
                currentGen = currentGen,
                now = now,
            )
        }
    }

    private suspend fun acceptJobWhenReconciled(
        acceptInTx: suspend (currentGen: String, now: Long) -> TxStartOutcome,
    ): DistillJobStartResult {
        while (true) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            val result: DistillJobStartResult? = runsMutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) {
                    return@withLock null
                }

                val now = clock()
                val txOutcome = database.withTransaction {
                    acceptInTx(currentGen, now)
                }

                finalizeStartOutcomeLocked(txOutcome, currentGen, now)
            }
            if (result != null) return result
        }
    }

    private fun finalizeStartOutcomeLocked(
        txOutcome: TxStartOutcome,
        currentGen: String,
        now: Long,
    ): DistillJobStartResult = when (txOutcome) {
        is TxStartOutcome.Rejected -> txOutcome.rejection
        is TxStartOutcome.Replayed -> {
            val replayedJob = txOutcome.job
            val live = liveSnapshots.value[replayedJob.id]
            val snapshot = if (live != null && live.job.attempt == replayedJob.attempt && live.job.seq >= replayedJob.seq) {
                live
            } else {
                buildSnapshot(replayedJob)
            }
            publishSnapshot(snapshot)
            DistillJobStartResult.Accepted(snapshot.job, snapshot, reusedExisting = true)
        }
        is TxStartOutcome.Created -> {
            val hydrated = txOutcome.job
            val execution = txOutcome.execution
            recordRuntimeMeta(
                jobId = hydrated.id,
                meta = JobRuntimeMeta(
                    attempt = hydrated.attempt,
                    notices = DistillAgyNotices(),
                    transport = execution.target.transport,
                    canRetryNonStream = false,
                    updatedAt = now,
                ),
            )

            val run = ActiveRun(
                jobId = hydrated.id,
                styleId = hydrated.styleId,
                attempt = hydrated.attempt,
                restoreGeneration = currentGen,
                seq = AtomicLong(hydrated.seq),
            )
            activeRuns[hydrated.id] = run
            activeRunIds.add(hydrated.id)

            val initialSnapshot = DistillJobSnapshot(
                job = hydrated,
                notices = DistillAgyNotices(),
                transport = execution.target.transport,
                canRetryNonStream = false,
                inCurrentProcess = true,
            )
            publishSnapshot(initialSnapshot)

            run.coroutineJob = appScope.launch(Dispatchers.IO) {
                executeActiveRun(run, hydrated, execution)
            }

            DistillJobStartResult.Accepted(hydrated, initialSnapshot, reusedExisting = false)
        }
    }

    /**
     * Stop a job: withdraw queued request before dispatch or cancel in-flight request while
     * preserving any visible output already received into an incomplete candidate.
     */
    suspend fun stop(jobId: String): DistillJobControlResult = withContext(Dispatchers.IO) {
        ensureReconciledForObservation()
        val now = clock()
        var toCancel: Job? = null
        var updated: DistillJobSnapshot? = null

        runsMutex.withLock {
            val run = activeRuns[jobId]
            if (run != null) {
                run.stopRequested.set(true)
                val nextSeq = run.seq.incrementAndGet()
                val updatedJob = database.withTransaction {
                    val entity = dao.getJob(jobId) ?: return@withTransaction null
                    val status = DistillEntityCodec.parseJobStatus(entity.status)
                    if (!status.isActive) return@withTransaction hydrateJobInTx(entity)
                    val nextEntity = entity.copy(
                        status = DistillJobStatus.STOPPING.name,
                        stopRequested = true,
                        updatedAt = now,
                        seq = maxOf(entity.seq + 1L, nextSeq),
                    )
                    dao.updateJob(nextEntity)
                    hydrateJobInTx(nextEntity)
                }
                if (updatedJob != null) {
                    val snap = buildSnapshot(updatedJob, inCurrentProcess = true)
                    publishSnapshot(snap)
                    updated = snap
                }
                toCancel = run.coroutineJob
            }
        }

        if (toCancel != null) {
            toCancel?.cancel(CancellationException("distill_job_stopped"))
            updated?.let { return@withContext DistillJobControlResult.Updated(it.job, it) }
        }

        // Not active in this process: reconcile DB state directly if still active or return current terminal job.
        val current = database.withTransaction {
            val entity = dao.getJob(jobId) ?: return@withTransaction null
            val status = DistillEntityCodec.parseJobStatus(entity.status)
            if (!status.isActive) return@withTransaction hydrateJobInTx(entity)

            val styleRow = dao.getStyle(entity.styleId)
            val styleAlive = styleRow != null && styleRow.deletedAt == null

            val existingOutputText = DistillChunkCodec.readBlob(dao, entity.outputBlobId)
                .takeIf { it.isNotBlank() }
            val previewText = DistillChunkCodec.readBlob(dao, entity.streamingPreviewBlobId)
                .takeIf { it.isNotBlank() }
            val retainedText = existingOutputText ?: previewText
            var candidateId = entity.candidateId
            var outputBlobId = entity.outputBlobId
            if (retainedText != null) {
                if (outputBlobId.isNullOrBlank()) {
                    outputBlobId = if (existingOutputText == null && !entity.streamingPreviewBlobId.isNullOrBlank()) {
                        entity.streamingPreviewBlobId
                    } else {
                        DistillChunkCodec.writeBlob(dao, retainedText)
                    }
                }
                if (candidateId == null && styleAlive) {
                    val frozenBasis = loadFrozenBasisInTx(entity.id)
                    val expectedBlocks = frozenBasis?.expectedBlocks?.takeIf { it.isNotEmpty() }
                        ?: DistillEntityCodec.decodeExpectedBlocks(entity.expectedBlocksJson)
                    val templateSnap = frozenBasis?.boundTemplate
                        ?: decodeTemplateBlobInTx(entity.templateSnapshotBlobId)
                    val parseResult = DistillPrompt.parseResultForExpectedBlocks(
                        rawOutput = retainedText,
                        expectedBlocks = expectedBlocks,
                        tier = templateSnap?.tier ?: DistillTier.BRIEF,
                    )
                    val frozenBaseByBlock = frozenBasis?.targetBlockBaseContents ?: emptyMap()
                    candidateId = persistCandidateInTx(
                        styleId = entity.styleId,
                        jobId = entity.id,
                        attempt = entity.attempt,
                        baseStyleRevision = entity.targetStyleRevision,
                        isCompleteOutput = false,
                        status = DistillCandidateStatus.INCOMPLETE,
                        rawText = retainedText,
                        payload = parseResult.toCandidatePayload(frozenBaseByBlock, templateSnap),
                        now = now,
                    )
                }
            }
            val oldPreview = entity.streamingPreviewBlobId
            val nextEntity = entity.copy(
                status = DistillJobStatus.STOPPED.name,
                processToken = "",
                stopRequested = true,
                outputConfirmed = false,
                streamingPreviewBlobId = null,
                outputBlobId = outputBlobId,
                candidateId = candidateId,
                errorCode = null,
                finishedAt = entity.finishedAt ?: now,
                updatedAt = now,
                seq = entity.seq + 1L,
            )
            dao.updateJob(nextEntity)
            clearStyleActiveJobIfMatchingInTx(entity.styleId, entity.id, entity.attempt)
            if (!oldPreview.isNullOrBlank() && oldPreview != outputBlobId) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldPreview)
            }
            hydrateJobInTx(nextEntity)
        } ?: return@withContext DistillJobControlResult.NotFound(jobId)

        val snap = buildSnapshot(current, inCurrentProcess = false)
        publishSnapshot(snap)
        DistillJobControlResult.Updated(current, snap)
    }

    /**
     * Mark pause intent for a single-batch job.
     *
     * Does NOT claim to pause remote inference:
     * - If still queued before dispatch, prevents dispatch and transitions directly to `PAUSED`.
     * - If already running, marks `pauseRequested = true` (`PAUSING`), allows the single in-flight
     *   response to finish, and retains any returned output in a candidate without auto-applying.
     */
    suspend fun pause(jobId: String): DistillJobControlResult = withContext(Dispatchers.IO) {
        ensureReconciledForObservation()
        val now = clock()

        val result = runsMutex.withLock {
            val run = activeRuns[jobId]
            if (run != null) {
                run.pauseRequested.set(true)
                val nextSeq = run.seq.incrementAndGet()
                val updatedJob = database.withTransaction {
                    val entity = dao.getJob(jobId) ?: return@withTransaction null
                    val status = DistillEntityCodec.parseJobStatus(entity.status)
                    if (!status.isActive || status == DistillJobStatus.STOPPING) {
                        return@withTransaction hydrateJobInTx(entity)
                    }
                    val nextEntity = entity.copy(
                        status = DistillJobStatus.PAUSING.name,
                        pauseRequested = true,
                        updatedAt = now,
                        seq = maxOf(entity.seq + 1L, nextSeq),
                    )
                    dao.updateJob(nextEntity)
                    hydrateJobInTx(nextEntity)
                }
                if (updatedJob != null) {
                    val snap = buildSnapshot(updatedJob, inCurrentProcess = true)
                    publishSnapshot(snap)
                    return@withLock DistillJobControlResult.Updated(updatedJob, snap)
                }
            }
            null
        }
        if (result != null) return@withContext result

        val hydrated = database.withTransaction {
            dao.getJob(jobId)?.let { hydrateJobInTx(it) }
        } ?: return@withContext DistillJobControlResult.NotFound(jobId)
        val snap = buildSnapshot(hydrated, inCurrentProcess = false)
        DistillJobControlResult.Updated(hydrated, snap)
    }

    /** Observe a single job with live streaming preview and monotonic `seq` protection. */
    fun observeJob(jobId: String): Flow<DistillJob?> =
        observeJobSnapshot(jobId).map { it?.job }.distinctUntilChanged()

    /** Observe a job together with its separate AGY compaction/budget notices and transport info. */
    fun observeJobSnapshot(jobId: String): Flow<DistillJobSnapshot?> {
        val dbFlow = dao.observeJob(jobId)
            .onStart { ensureReconciledForObservation() }
            .map { entity ->
                if (entity == null) {
                    null
                } else {
                    withContext(Dispatchers.IO) {
                        database.withTransaction {
                            dao.getJob(entity.id)?.let { hydrateJobInTx(it) }
                        }
                    }
                }
            }
        val liveFlow = liveSnapshots.map { it[jobId] }
        return combine(dbFlow, liveFlow) { dbJob, liveSnap ->
            when {
                dbJob == null && liveSnap == null -> null
                dbJob == null -> liveSnap
                liveSnap == null -> buildSnapshot(dbJob)
                liveSnap.job.attempt > dbJob.attempt -> liveSnap
                dbJob.attempt > liveSnap.job.attempt -> buildSnapshot(dbJob)
                liveSnap.job.seq >= dbJob.seq -> liveSnap
                else -> buildSnapshot(dbJob)
            }
        }.distinctUntilChanged()
    }

    /** Observe jobs needing user attention (active, paused, needs_verification) for library banner. */
    fun observeAttentionJobs(): Flow<List<DistillJobBrief>> =
        dao.observeAttentionJobs()
            .onStart { ensureReconciledForObservation() }
            .map { list ->
                list.map { entity ->
                    val live = liveSnapshots.value[entity.id]?.job
                    if (live != null && live.attempt == entity.attempt && live.seq >= entity.seq) {
                        live.toBrief()
                    } else {
                        DistillEntityCodec.entityToJobBrief(entity)
                    }
                }
            }.distinctUntilChanged()

    /** Observe all jobs for a given style, newest first. */
    fun observeJobsForStyle(styleId: String): Flow<List<DistillJob>> =
        dao.observeJobsForStyle(styleId)
            .onStart { ensureReconciledForObservation() }
            .map {
                withContext(Dispatchers.IO) {
                    val hydrated = database.withTransaction {
                        dao.listJobsForStyle(styleId).map { hydrateJobInTx(it) }
                    }
                    hydrated.map { dbJob ->
                        val live = liveSnapshots.value[dbJob.id]?.job
                        if (live != null && live.attempt == dbJob.attempt && live.seq >= dbJob.seq) {
                            live
                        } else {
                            dbJob
                        }
                    }
                }
            }.distinctUntilChanged()

    suspend fun getJob(jobId: String): DistillJob? = getJobSnapshot(jobId)?.job

    suspend fun getJobSnapshot(jobId: String): DistillJobSnapshot? = withContext(Dispatchers.IO) {
        ensureReconciled()
        val dbJob = database.withTransaction {
            dao.getJob(jobId)?.let { hydrateJobInTx(it) }
        } ?: return@withContext null
        val live = liveSnapshots.value[jobId]
        when {
            live == null -> buildSnapshot(dbJob)
            live.job.attempt == dbJob.attempt && live.job.seq >= dbJob.seq -> live
            else -> buildSnapshot(dbJob)
        }
    }

    suspend fun listAttentionJobs(): List<DistillJobBrief> = withContext(Dispatchers.IO) {
        ensureReconciled()
        dao.listAttentionJobs().map { entity ->
            val live = liveSnapshots.value[entity.id]?.job
            if (live != null && live.attempt == entity.attempt && live.seq >= entity.seq) {
                live.toBrief()
            } else {
                DistillEntityCodec.entityToJobBrief(entity)
            }
        }
    }

    suspend fun latestJobBrief(styleId: String): DistillJobBrief? = withContext(Dispatchers.IO) {
        ensureReconciled()
        dao.latestJobForStyle(styleId)?.let { DistillEntityCodec.entityToJobBrief(it) }
    }

    suspend fun listJobsForStyle(styleId: String): List<DistillJob> = withContext(Dispatchers.IO) {
        ensureReconciled()
        val dbJobs = database.withTransaction {
            dao.listJobsForStyle(styleId).map { hydrateJobInTx(it) }
        }
        dbJobs.map { dbJob ->
            val live = liveSnapshots.value[dbJob.id]?.job
            if (live != null && live.attempt == dbJob.attempt && live.seq >= dbJob.seq) {
                live
            } else {
                dbJob
            }
        }
    }

    /** Retrieve transient AGY notices (compaction / budget_error) captured for a job. */
    fun getNotices(jobId: String, attempt: Int? = null): DistillAgyNotices {
        val meta = runtimeMetaByJob[jobId] ?: return DistillAgyNotices()
        if (attempt != null && meta.attempt != attempt) return DistillAgyNotices()
        return meta.notices
    }

    // ---------- Single-Transaction Acceptance & Freezing ----------

    private suspend fun acceptStartInTx(
        params: DistillStartJobParams,
        material: DistillMaterialSource?,
        callerFingerprint: String,
        builtIns: DistillBuiltInTemplates,
        settingsSnapshot: Settings,
        currentGen: String,
        now: Long,
    ): TxStartOutcome {
        // 1. Strict idempotent replay: only exact same request in the same restore generation.
        dao.getJobByOperationId(params.operationId)?.let { existing ->
            if (existing.restoreGeneration != currentGen) {
                return rejectedWithStyleContextInTx(DistillErrorCodes.RESTORE_GENERATION_CHANGED, params.styleId)
            }
            if (existing.styleId != params.styleId) {
                return rejectedWithStyleContextInTx(DistillErrorCodes.OPERATION_CONFLICT, params.styleId)
            }
            val existingBasis = loadFrozenBasisInTx(existing.id)
            val sameRequest = if (existingBasis != null) {
                existingBasis.requestFingerprint == callerFingerprint
            } else {
                matchesLegacyStartReplayInTx(existing, params)
            }
            if (!sameRequest) {
                return rejectedWithStyleContextInTx(DistillErrorCodes.OPERATION_CONFLICT, params.styleId)
            }
            return TxStartOutcome.Replayed(hydrateJobInTx(existing))
        }

        // 2. Load style atomically.
        val styleRow = dao.getStyle(params.styleId)
        if (styleRow == null || styleRow.deletedAt != null) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(DistillErrorCodes.STYLE_NOT_FOUND),
            )
        }

        // 3. Reject if another active job exists for this style (never silently reuse another request/scope).
        val activeInDb = dao.listJobsForStyle(styleRow.id)
            .firstOrNull { DistillEntityCodec.parseJobStatus(it.status).isActive }
        if (activeInDb != null) {
            val code = when {
                activeInDb.restoreGeneration != currentGen -> DistillErrorCodes.RESTORE_GENERATION_CHANGED
                activeInDb.processToken != processToken -> DistillErrorCodes.PROCESS_INTERRUPTED
                else -> DistillErrorCodes.JOB_ALREADY_ACTIVE
            }
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = code,
                    activeJob = DistillEntityCodec.entityToJobBrief(activeInDb),
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = styleRow.currentSourceId,
                    currentSourceVersion = styleRow.currentSourceVersion,
                ),
            )
        }
        activeRuns.values.firstOrNull {
            it.styleId == styleRow.id && it.restoreGeneration == currentGen
        }?.let { running ->
            val runningEntity = dao.getJob(running.jobId)
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.JOB_ALREADY_ACTIVE,
                    activeJob = runningEntity?.let(DistillEntityCodec::entityToJobBrief),
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = styleRow.currentSourceId,
                    currentSourceVersion = styleRow.currentSourceVersion,
                ),
            )
        }

        // 4. Load the active material, or the pasted source strictly via currentSourceId (never older source rows).
        val sourceLoad = loadCurrentSourceInTx(styleRow, material)
        val loadedSource = (sourceLoad as? CurrentSourceLoad.Present)?.source
        val reportedSourceId = loadedSource?.id ?: styleRow.currentSourceId
        val reportedSourceVersion = loadedSource?.version ?: styleRow.currentSourceVersion

        // 5. Verify caller-seen baseRevision before proceeding.
        if (params.baseRevision != null && styleRow.revision != params.baseRevision) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.STYLE_REVISION_CONFLICT,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = reportedSourceId,
                    currentSourceVersion = reportedSourceVersion,
                ),
            )
        }

        val (source, sourceContentBlobId) = when (sourceLoad) {
            is CurrentSourceLoad.Present -> sourceLoad.source to sourceLoad.contentBlobId
            CurrentSourceLoad.Inconsistent -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = reportedSourceId,
                        currentSourceVersion = reportedSourceVersion,
                    ),
                )
            }
            CurrentSourceLoad.Unavailable -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = material?.materialId,
                        currentSourceVersion = material?.revision,
                    ),
                )
            }
            CurrentSourceLoad.Missing -> {
                val callerExpectedSource = params.sourceId != null ||
                    params.sourceVersion != null ||
                    !params.sourceText.isNullOrEmpty()
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = if (callerExpectedSource) DistillErrorCodes.SOURCE_MISMATCH else DistillErrorCodes.EMPTY_SOURCE,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = null,
                        currentSourceVersion = 0L,
                    ),
                )
            }
        }

        // 6. Verify caller-seen sourceId / sourceVersion / exact sourceText (never silently send a changed source).
        if ((params.sourceId != null && params.sourceId != source.id) ||
            (params.sourceVersion != null && params.sourceVersion != source.version) ||
            (params.sourceText != null && params.sourceText != source.content)
        ) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = source.id,
                    currentSourceVersion = source.version,
                ),
            )
        }
        if (source.content.isBlank()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.EMPTY_SOURCE,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = source.id,
                    currentSourceVersion = source.version,
                ),
            )
        }

        // 7. Validate scope & exact selection without ever rewriting sourceId/sourceVersion or clamping offsets.
        // The saved scope belongs to the pasted text; a material is already narrowed to its chosen sections.
        val scopeMode = if (material != null) {
            DistillExtractScopeMode.FULL
        } else {
            params.scopeMode ?: DistillEntityCodec.parseScopeMode(styleRow.extractScopeMode)
        }
        val effectiveSelection: DistillTextSelection?
        val effectiveSourceText: String
        if (scopeMode == DistillExtractScopeMode.SELECTION) {
            val rawSel = params.selectionOverride ?: DistillEntityCodec.decodeSelection(styleRow.selectionJson)
            when (val check = validateAndSliceSelection(source.content, source.id, source.version, rawSel)) {
                is SelectionCheck.Invalid -> {
                    return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = check.errorCode,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = source.id,
                            currentSourceVersion = source.version,
                        ),
                    )
                }
                is SelectionCheck.Valid -> {
                    effectiveSelection = check.normalized
                    effectiveSourceText = check.slicedText
                }
            }
        } else {
            effectiveSelection = null
            effectiveSourceText = source.content
        }

        // 8. Validate optional retryOfJobId if supplied on start().
        val attempt = if (!params.retryOfJobId.isNullOrBlank()) {
            val prior = dao.getJob(params.retryOfJobId)
            if (prior == null || prior.styleId != styleRow.id) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.JOB_NOT_FOUND,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = source.id,
                        currentSourceVersion = source.version,
                    ),
                )
            }
            maxOf(prior.attempt, styleRow.activeJobAttempt) + 1
        } else {
            1
        }

        // 9. Load blocks, single-key "default" config, user templates, and style options in the SAME transaction.
        val blocks = loadStyleBlocksInTx(styleRow.id)
        val config = params.defaultConfig ?: loadDefaultConfigInTx()
        val userTemplates = loadUserTemplatesInTx()
        val styleTemplateSnapshot = decodeTemplateBlobInTx(styleRow.templateSnapshotBlobId)
        val styleOutputFormat = DistillEntityCodec.decodeOutputFormat(styleRow.outputFormatJson)
        val styleSupplementText = DistillChunkCodec.readBlob(dao, styleRow.supplementBlobId)
        val styleModelConfig = DistillEntityCodec.decodeModelSelection(styleRow.modelConfigJson)
        val styleSelectedBlockIds = DistillEntityCodec.decodeNullableStringList(styleRow.selectedBlockIdsJson)

        val resolvedTemplate = params.templateOverride
            ?: params.templateIdOverride?.let { reqId ->
                builtIns.findById(reqId)
                    ?: userTemplates.firstOrNull { it.id == reqId }
                    ?: styleTemplateSnapshot?.takeIf { it.id == reqId }
                    ?: templateLoader.resolveTemplate(reqId, userTemplates)
            }
            ?: styleTemplateSnapshot?.takeIf { it.id == styleRow.templateId }
            ?: templateLoader.resolveTemplate(
                templateId = styleRow.templateId.ifBlank { config?.defaultTemplateId },
                userTemplates = userTemplates,
            )

        val boundTemplate = DistillPrompt.bindTemplateToStyle(resolvedTemplate, blocks)
        val effectiveOutputFormat = params.outputFormatOverride ?: styleOutputFormat ?: boundTemplate.outputFormat
        val effectiveSupplement = params.supplementOverride ?: styleSupplementText
        val frozenTemplate = boundTemplate.copy(outputFormat = effectiveOutputFormat)

        val effectiveTargetMode = when {
            params.targetMode != null -> params.targetMode
            params.selectedBlockIds != null -> DistillExtractTargetMode.PARTIAL
            else -> DistillEntityCodec.parseTargetMode(styleRow.extractTargetMode)
        }
        val mappedSelectedIds: List<String>? = when {
            effectiveTargetMode == DistillExtractTargetMode.FULL -> null
            params.selectedBlockIds != null -> {
                val mapped = mapSelectedBlockIdsStrict(params.selectedBlockIds, frozenTemplate)
                    ?: return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = source.id,
                            currentSourceVersion = source.version,
                        ),
                    )
                if (mapped.isEmpty()) {
                    return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = source.id,
                            currentSourceVersion = source.version,
                        ),
                    )
                }
                mapped
            }
            else -> {
                val savedIds = styleSelectedBlockIds
                    ?.let { mapSelectedBlockIds(it, frozenTemplate) }
                    ?.takeIf { it.isNotEmpty() }
                    ?: return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = source.id,
                            currentSourceVersion = source.version,
                        ),
                    )
                savedIds
            }
        }

        val promptRequest = DistillPromptRequest(
            template = frozenTemplate,
            sourceText = effectiveSourceText,
            sourceTitle = source.title.takeIf { it.isNotBlank() },
            isSelectionScope = scopeMode == DistillExtractScopeMode.SELECTION || material?.isExcerpt == true,
            selectedBlockIds = mappedSelectedIds,
            outputFormatOverride = effectiveOutputFormat,
            blockOverrides = params.blockOverrides,
            customInstruction = effectiveSupplement,
            allowSampleSource = false,
        )
        val assembled = DistillPrompt.assemble(request = promptRequest, builtIns = builtIns)
        if (assembled.slots.isEmpty()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = source.id,
                    currentSourceVersion = source.version,
                ),
            )
        }

        // 10. Resolve model target without silent fallback for explicit/SIWC selections.
        val resolution = DistillGeneration.resolveTarget(
            settings = settingsSnapshot,
            requestSelection = params.modelOverride,
            styleSelection = styleModelConfig,
            configDefaultSelection = config?.defaultModel,
        )
        val target = when (resolution) {
            is DistillModelResolution.Unavailable -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = resolution.errorCode,
                        selectionSnapshot = resolution.selectionSnapshot,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = source.id,
                        currentSourceVersion = source.version,
                    ),
                )
            }
            is DistillModelResolution.Ready -> resolution.target
        }

        // 11. Freeze target block original texts, job row, frozen basis, and activeJobId/attempt in ONE tx.
        val isFirstExtract = blocks.none { it.content.isNotBlank() }
        val targetBlockBaseContents = freezeTargetBlockBaseContents(blocks, assembled.slots)
        val batches = material?.let {
            planBatchesInTx(styleRow.id, it, params.batchOptions, promptRequest, assembled, builtIns, target, now)
        }
        // A job that reads in batches takes its text from the material file instead of keeping a copy.
        val sourceBlobId = if (!batches?.rows.isNullOrEmpty()) {
            null
        } else {
            sourceContentBlobId.takeIf { it.isNotBlank() } ?: DistillChunkCodec.writeBlob(dao, source.content)
        }
        val sourceSha256 = source.sha256.ifBlank { DistillEntityCodec.sha256Hex(source.content) }

        return persistAcceptedJobInTx(
            styleRow = styleRow,
            operationId = params.operationId,
            callerFingerprint = callerFingerprint,
            attempt = attempt,
            currentGen = currentGen,
            isFirstExtract = isFirstExtract,
            sourceId = source.id,
            sourceVersion = source.version,
            sourceTitle = source.title,
            sourceSha256 = sourceSha256,
            sourceBlobId = sourceBlobId,
            isExcerpt = material?.isExcerpt == true,
            scopeMode = scopeMode,
            selection = effectiveSelection,
            targetMode = effectiveTargetMode,
            selectedBlockIds = mappedSelectedIds,
            frozenTemplate = frozenTemplate,
            reusableTemplateBlobId = null,
            effectiveOutputFormat = effectiveOutputFormat,
            blockOverrides = params.blockOverrides,
            effectiveSupplement = effectiveSupplement,
            targetBlockBaseContents = targetBlockBaseContents,
            assembled = assembled,
            target = target,
            retryOfJobId = params.retryOfJobId,
            batches = batches,
            now = now,
        )
    }

    private suspend fun acceptRetryInTx(
        params: DistillRetryJobParams,
        callerFingerprint: String,
        builtIns: DistillBuiltInTemplates,
        settingsSnapshot: Settings,
        currentGen: String,
        now: Long,
    ): TxStartOutcome {
        // 1. Strict idempotent replay for retry operationId.
        dao.getJobByOperationId(params.operationId)?.let { existing ->
            if (existing.restoreGeneration != currentGen) {
                return rejectedWithStyleContextInTx(DistillErrorCodes.RESTORE_GENERATION_CHANGED, existing.styleId)
            }
            val existingBasis = loadFrozenBasisInTx(existing.id)
            if (existingBasis == null || existingBasis.requestFingerprint != callerFingerprint) {
                return rejectedWithStyleContextInTx(DistillErrorCodes.OPERATION_CONFLICT, existing.styleId)
            }
            return TxStartOutcome.Replayed(hydrateJobInTx(existing))
        }

        // 2. Load prior job and its frozen snapshot.
        val priorEntity = dao.getJob(params.jobId)
            ?: return TxStartOutcome.Rejected(DistillJobStartResult.Rejected(DistillErrorCodes.JOB_NOT_FOUND))
        val priorBasis = loadFrozenBasisInTx(priorEntity.id)

        // 3. Verify style exists and has no active in-flight job.
        val styleRow = dao.getStyle(priorEntity.styleId)
        if (styleRow == null || styleRow.deletedAt != null) {
            return TxStartOutcome.Rejected(DistillJobStartResult.Rejected(DistillErrorCodes.STYLE_NOT_FOUND))
        }

        val activeInDb = dao.listJobsForStyle(styleRow.id)
            .firstOrNull { DistillEntityCodec.parseJobStatus(it.status).isActive }
        if (activeInDb != null) {
            val code = when {
                activeInDb.restoreGeneration != currentGen -> DistillErrorCodes.RESTORE_GENERATION_CHANGED
                activeInDb.processToken != processToken -> DistillErrorCodes.PROCESS_INTERRUPTED
                else -> DistillErrorCodes.JOB_ALREADY_ACTIVE
            }
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = code,
                    activeJob = DistillEntityCodec.entityToJobBrief(activeInDb),
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorBasis?.sourceId ?: priorEntity.sourceId,
                    currentSourceVersion = priorBasis?.sourceVersion ?: priorEntity.sourceVersion,
                ),
            )
        }
        activeRuns.values.firstOrNull {
            it.styleId == styleRow.id && it.restoreGeneration == currentGen
        }?.let { running ->
            val runningEntity = dao.getJob(running.jobId)
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.JOB_ALREADY_ACTIVE,
                    activeJob = runningEntity?.let(DistillEntityCodec::entityToJobBrief),
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorBasis?.sourceId ?: priorEntity.sourceId,
                    currentSourceVersion = priorBasis?.sourceVersion ?: priorEntity.sourceVersion,
                ),
            )
        }

        // 4. Take source STRICTLY from prior job's frozen snapshot (never from current live style).
        val priorSourceId = priorBasis?.sourceId ?: priorEntity.sourceId
        val priorSourceVersion = priorBasis?.sourceVersion ?: priorEntity.sourceVersion
        val priorSourceTitle = priorBasis?.sourceTitle.orEmpty()
        val priorBatches = dao.listBatches(priorEntity.id)
        if (!params.resendUnconfirmed && !params.useFinishedBatches && priorBatches.any { it.batchStatus in UNCERTAIN_BATCHES }) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.BATCH_UNCONFIRMED,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }
        val priorFullSourceText = if (priorBatches.isEmpty()) DistillChunkCodec.readBlob(dao, priorEntity.sourceBlobId) else ""
        if (priorBatches.isEmpty() && priorFullSourceText.isBlank()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.EMPTY_SOURCE,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }
        if (priorBatches.isEmpty() &&
            priorBasis != null &&
            priorBasis.sourceSha256.isNotBlank() &&
            DistillEntityCodec.sha256Hex(priorFullSourceText) != priorBasis.sourceSha256
        ) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }

        // 5. Take scope & selection STRICTLY from prior snapshot overlaid only with explicit selectionOverride.
        val priorSelection = priorBasis?.selection ?: DistillEntityCodec.decodeSelection(priorEntity.selectionJson)
        if (priorBasis == null &&
            !priorEntity.selectionJson.isNullOrBlank() &&
            priorSelection == null &&
            params.selectionOverride == null
        ) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }
        val priorScopeMode = priorBasis?.scopeMode ?: if (priorSelection != null) {
            DistillExtractScopeMode.SELECTION
        } else {
            DistillExtractScopeMode.FULL
        }
        val effectiveScopeMode = if (params.selectionOverride != null) {
            DistillExtractScopeMode.SELECTION
        } else {
            priorScopeMode
        }
        val effectiveSelection: DistillTextSelection?
        val effectiveSourceText: String
        if (effectiveScopeMode == DistillExtractScopeMode.SELECTION) {
            val rawSel = params.selectionOverride ?: priorSelection
            val check = if (!priorSourceId.isNullOrBlank()) {
                validateAndSliceSelection(priorFullSourceText, priorSourceId, priorSourceVersion, rawSel)
            } else {
                validateAndSliceSelectionLegacy(priorFullSourceText, priorSourceVersion, rawSel)
            }
            when (check) {
                is SelectionCheck.Invalid -> {
                    return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = check.errorCode,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = priorSourceId,
                            currentSourceVersion = priorSourceVersion,
                        ),
                    )
                }
                is SelectionCheck.Valid -> {
                    effectiveSelection = check.normalized
                    effectiveSourceText = check.slicedText
                }
            }
        } else {
            effectiveSelection = null
            effectiveSourceText = priorFullSourceText
        }

        // 6. Take template, outputFormat, blockOverrides, supplement strictly from prior snapshot + explicit override.
        val priorBoundTemplate = priorBasis?.boundTemplate
            ?: decodeTemplateBlobInTx(priorEntity.templateSnapshotBlobId)
            ?: priorEntity.templateId?.takeIf { it.isNotBlank() }?.let { tid ->
                builtIns.findById(tid) ?: loadUserTemplatesInTx().firstOrNull { it.id == tid }
            }
            ?: return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        val effectiveOutputFormat = priorBasis?.outputFormat ?: priorBoundTemplate.outputFormat
        val effectiveBlockOverrides = priorBasis?.blockOverrides.orEmpty()
        val effectiveSupplement = params.supplementOverride ?: priorBasis?.supplementText.orEmpty()
        val frozenTemplate = priorBoundTemplate.copy(outputFormat = effectiveOutputFormat)
        val reusableTemplateBlobId = priorEntity.templateSnapshotBlobId?.takeIf {
            it.isNotBlank() && frozenTemplate == priorBoundTemplate
        }

        // 7. Take expected target blocks strictly from prior snapshot overlaid only with explicit selectedBlockIds.
        val priorExpectedIds = (priorBasis?.expectedBlocks?.takeIf { it.isNotEmpty() }
            ?: DistillEntityCodec.decodeExpectedBlocks(priorEntity.expectedBlocksJson))
            .map { it.blockId }
        val mappedSelectedIds: List<String> = if (params.selectedBlockIds != null) {
            val mapped = mapSelectedBlockIdsStrict(params.selectedBlockIds, frozenTemplate)
                ?: return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = priorSourceId,
                        currentSourceVersion = priorSourceVersion,
                    ),
                )
            if (mapped.isEmpty()) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = priorSourceId,
                        currentSourceVersion = priorSourceVersion,
                    ),
                )
            }
            mapped
        } else {
            val mapped = mapSelectedBlockIds(priorExpectedIds, frozenTemplate)
            if (mapped.isEmpty()) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = priorSourceId,
                        currentSourceVersion = priorSourceVersion,
                    ),
                )
            }
            mapped
        }
        val effectiveTargetMode = when {
            params.selectedBlockIds != null -> DistillExtractTargetMode.PARTIAL
            priorBasis != null -> priorBasis.targetMode
            else -> DistillExtractTargetMode.PARTIAL
        }

        val promptRequest = DistillPromptRequest(
            template = frozenTemplate,
            sourceText = effectiveSourceText,
            sourceTitle = priorSourceTitle.takeIf { it.isNotBlank() },
            isSelectionScope = effectiveScopeMode == DistillExtractScopeMode.SELECTION || priorBasis?.isExcerpt == true,
            selectedBlockIds = mappedSelectedIds,
            outputFormatOverride = effectiveOutputFormat,
            blockOverrides = effectiveBlockOverrides,
            customInstruction = effectiveSupplement,
            allowSampleSource = false,
        )
        val assembled = DistillPrompt.assemble(request = promptRequest, builtIns = builtIns)
        if (assembled.slots.isEmpty()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }

        // 8. Take model config strictly from prior snapshot + explicit overrides; NEVER fall back to live style/chat model.
        val priorModel = priorBasis?.modelSelection
            ?: DistillEntityCodec.decodeModelSelection(priorEntity.modelConfigJson)
            ?: DistillModelSelection()
        val effectiveModelSelection = mergeModelOverride(
            base = priorModel,
            override = params.modelOverride,
            streamOverride = params.streamOverride,
        )
        if (effectiveModelSelection.modelId.isNullOrBlank()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.MODEL_UNAVAILABLE,
                    selectionSnapshot = effectiveModelSelection,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }
        val resolution = DistillGeneration.resolveTarget(
            settings = settingsSnapshot,
            requestSelection = effectiveModelSelection,
            styleSelection = null,
            configDefaultSelection = null,
        )
        val target = when (resolution) {
            is DistillModelResolution.Unavailable -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = resolution.errorCode,
                        selectionSnapshot = resolution.selectionSnapshot,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = priorSourceId,
                        currentSourceVersion = priorSourceVersion,
                    ),
                )
            }
            is DistillModelResolution.Ready -> resolution.target
        }

        // 9. Snapshot current target block base contents at this retry's acceptance revision.
        val liveBlocks = loadStyleBlocksInTx(styleRow.id)
        val isFirstExtract = liveBlocks.none { it.content.isNotBlank() }
        val targetBlockBaseContents = freezeTargetBlockBaseContents(liveBlocks, assembled.slots)
        val attempt = maxOf(priorEntity.attempt, styleRow.activeJobAttempt) + 1
        val batches = if (priorBatches.isEmpty()) {
            null
        } else {
            continueBatches(priorBatches, promptRequest, assembled, builtIns, target, params.useFinishedBatches, now)
        }
        val sourceBlobId = priorEntity.sourceBlobId?.takeIf { it.isNotBlank() }
            ?: priorFullSourceText.takeIf { it.isNotEmpty() }?.let { DistillChunkCodec.writeBlob(dao, it) }
        val sourceSha256 = priorBasis?.sourceSha256?.takeIf { it.isNotBlank() }
            ?: DistillEntityCodec.sha256Hex(priorFullSourceText)

        return persistAcceptedJobInTx(
            styleRow = styleRow,
            operationId = params.operationId,
            callerFingerprint = callerFingerprint,
            attempt = attempt,
            currentGen = currentGen,
            isFirstExtract = isFirstExtract,
            sourceId = priorSourceId,
            sourceVersion = priorSourceVersion,
            sourceTitle = priorSourceTitle,
            sourceSha256 = sourceSha256,
            sourceBlobId = sourceBlobId,
            isExcerpt = priorBasis?.isExcerpt == true,
            scopeMode = effectiveScopeMode,
            selection = effectiveSelection,
            targetMode = effectiveTargetMode,
            selectedBlockIds = mappedSelectedIds,
            frozenTemplate = frozenTemplate,
            reusableTemplateBlobId = reusableTemplateBlobId,
            effectiveOutputFormat = effectiveOutputFormat,
            blockOverrides = effectiveBlockOverrides,
            effectiveSupplement = effectiveSupplement,
            targetBlockBaseContents = targetBlockBaseContents,
            assembled = assembled,
            target = target,
            retryOfJobId = priorEntity.id,
            batches = batches,
            now = now,
        )
    }

    private suspend fun persistAcceptedJobInTx(
        styleRow: DistillStyleEntity,
        operationId: String,
        callerFingerprint: String,
        attempt: Int,
        currentGen: String,
        isFirstExtract: Boolean,
        sourceId: String?,
        sourceVersion: Long,
        sourceTitle: String,
        sourceSha256: String,
        sourceBlobId: String?,
        isExcerpt: Boolean,
        scopeMode: DistillExtractScopeMode,
        selection: DistillTextSelection?,
        targetMode: DistillExtractTargetMode,
        selectedBlockIds: List<String>?,
        frozenTemplate: DistillTemplate,
        reusableTemplateBlobId: String?,
        effectiveOutputFormat: DistillOutputFormat,
        blockOverrides: Map<String, DistillBlockRunOverride>,
        effectiveSupplement: String,
        targetBlockBaseContents: Map<String, String>,
        assembled: DistillAssembledPrompt,
        target: DistillResolvedTarget,
        retryOfJobId: String?,
        batches: AcceptedBatches?,
        now: Long,
    ): TxStartOutcome.Created {
        val newJobId = Uuid.random().toString()
        val expectedBlocks = assembled.slots.map { it.toExpectedBlock() }
        val templateBlobId = reusableTemplateBlobId
            ?: DistillChunkCodec.writeBlob(dao, DistillEntityCodec.encodeTemplateJson(frozenTemplate))

        val basis = DistillJobFrozenBasis(
            jobId = newJobId,
            operationId = operationId,
            styleId = styleRow.id,
            restoreGeneration = currentGen,
            targetStyleRevision = styleRow.revision,
            isFirstExtract = isFirstExtract,
            sourceId = sourceId,
            sourceVersion = sourceVersion,
            sourceTitle = sourceTitle,
            sourceSha256 = sourceSha256,
            isExcerpt = isExcerpt,
            scopeMode = scopeMode,
            selection = selection,
            targetMode = targetMode,
            selectedBlockIds = selectedBlockIds,
            expectedBlocks = expectedBlocks,
            targetBlockBaseContents = targetBlockBaseContents,
            templateId = frozenTemplate.id,
            boundTemplate = frozenTemplate,
            outputFormat = effectiveOutputFormat,
            blockOverrides = blockOverrides,
            supplementText = effectiveSupplement,
            modelSelection = target.selectionSnapshot,
            retryOfJobId = retryOfJobId,
            requestFingerprint = callerFingerprint,
        )
        val basisBlobId = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(basis))

        val entity = DistillJobEntity(
            id = newJobId,
            styleId = styleRow.id,
            operationId = operationId,
            attempt = attempt,
            seq = 1L,
            processToken = processToken,
            restoreGeneration = currentGen,
            status = DistillJobStatus.QUEUED.name,
            pauseRequested = false,
            stopRequested = false,
            targetStyleRevision = styleRow.revision,
            isFirstExtract = isFirstExtract,
            sourceId = sourceId,
            sourceVersion = sourceVersion,
            sourceBlobId = sourceBlobId,
            selectionJson = selection?.let { JsonInstant.encodeToString(it) },
            templateId = frozenTemplate.id,
            templateSnapshotBlobId = templateBlobId,
            expectedBlocksJson = JsonInstant.encodeToString(expectedBlocks),
            modelConfigJson = JsonInstant.encodeToString(target.selectionSnapshot),
            streamingPreviewBlobId = null,
            outputBlobId = null,
            candidateId = null,
            inputReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE.name,
            inputTotalBytes = null,
            inputRetainedBytes = null,
            finishReasonRaw = null,
            stopReason = null,
            outputConfirmed = false,
            usageJson = JsonInstant.encodeToString(DistillJobUsage()),
            errorCode = null,
            errorHttpStatus = null,
            appliedToStyle = false,
            createdAt = now,
            updatedAt = now,
            finishedAt = null,
        )
        dao.insertJob(entity)
        batches?.rows?.takeIf { it.isNotEmpty() }?.let { rows -> dao.insertBatches(rows.map { it.copy(jobId = newJobId) }) }
        dao.upsertOperation(
            DistillOperationEntity(
                operationId = jobBasisOperationId(newJobId),
                domain = OPERATION_DOMAIN_JOB,
                targetId = styleRow.id,
                restoreGeneration = currentGen,
                settingsRestoreGeneration = "",
                fingerprint = callerFingerprint,
                status = DistillOperationStatus.APPLIED.name,
                payloadBlobId = basisBlobId,
                createdAt = now,
                updatedAt = now,
            ),
        )
        dao.updateStyle(
            styleRow.copy(
                activeJobId = entity.id,
                activeJobAttempt = entity.attempt,
            ),
        )

        val hydrated = hydrateJobInTx(entity)
        val execution = PreparedExecution(
            targetStyleRevision = styleRow.revision,
            isFirstExtract = isFirstExtract,
            boundTemplate = frozenTemplate,
            effectiveOutputFormat = effectiveOutputFormat,
            targetBlockBaseContents = targetBlockBaseContents,
            assembled = assembled,
            target = target,
            batching = batches?.batching,
        )
        return TxStartOutcome.Created(hydrated, execution)
    }

    // ---------- Reading a Book in Batches ----------

    private suspend fun planBatchesInTx(
        styleId: String,
        material: DistillMaterialSource,
        options: DistillBatchOptions,
        request: DistillPromptRequest,
        assembled: DistillAssembledPrompt,
        builtIns: DistillBuiltInTemplates,
        target: DistillResolvedTarget,
        now: Long,
    ): AcceptedBatches? {
        if (options.mode == DistillBatchMode.SINGLE) return null
        val batching = prepareBatching(request, assembled, builtIns, target)
        val chosen = material.sections.filter { it.selected && it.start < it.end }
        if (chosen.isEmpty()) return null
        val tokens = chosen.sumOf { it.tokens }
        val whole = DistillBatchPlan(
            ranges = DistillMaterialService.selectedRanges(chosen),
            firstTitle = DistillBatching.label(chosen.first()),
            lastTitle = DistillBatching.label(chosen.last()),
            tokens = tokens,
        )
        val single = AcceptedBatches(batching.copy(whole = whole, textFile = material.textFile), emptyList())
        val budget = compressionInputBudget(target.model, target.params.maxTokens)
        val maxTokens = when (options.mode) {
            DistillBatchMode.MANUAL -> options.tokensPerBatch
            else -> {
                if (budget == null || tokens <= budget - TokenCounter.count(assembled.systemPrompt)) return single
                val instructions = DistillBatching.observationPrompt(assembled.slots, batching.generalPrompt, request.customInstruction)
                maxOf(MIN_BATCH_TOKENS, budget - TokenCounter.count(instructions))
            }
        }
        val readText: (DistillTextRange) -> String = { materialStore.readText(material.textFile, listOf(it))?.single().orEmpty() }
        val maxChapters = options.chaptersPerBatch.takeIf { options.mode == DistillBatchMode.MANUAL }
        fun plan(sections: List<DistillMaterialSection>) = DistillBatching.plan(sections, maxTokens, maxChapters, readText)

        val fresh = plan(chosen)
        if (fresh.size <= 1) return single
        // Finished readings of text that is still chosen are kept; only the rest is read.
        val kept = ArrayList<DistillBatchEntity>()
        for (row in dao.listReusableBatches(styleId, material.textFile, batching.promptKey)) {
            val ranges = row.toPlan().ranges
            val overlaps = kept.any { other ->
                other.toPlan().ranges.any { a -> ranges.any { b -> a.start < b.end && b.start < a.end } }
            }
            if (!overlaps && DistillBatching.covers(whole.ranges, ranges)) kept.add(row)
        }
        val missing = plan(DistillBatching.remaining(chosen, kept.flatMap { it.toPlan().ranges }))
        val rows = missing.map { it.toEntity("", 0, material.textFile, batching.promptKey, now) } + kept.map(::carryOver)
        val ordered = rows.sortedBy { it.toPlan().ranges.first().start }.mapIndexed { index, row -> row.copy(orderIndex = index) }
        return AcceptedBatches(batching, ordered)
    }

    /** Finished batches move to the new attempt with their notes; all others are read again. */
    private fun continueBatches(
        prior: List<DistillBatchEntity>,
        request: DistillPromptRequest,
        assembled: DistillAssembledPrompt,
        builtIns: DistillBuiltInTemplates,
        target: DistillResolvedTarget,
        useFinishedOnly: Boolean,
        now: Long,
    ): AcceptedBatches {
        val batching = prepareBatching(request, assembled, builtIns, target).copy(useFinishedOnly = useFinishedOnly)
        // Asking for a result from what is finished keeps those notes even when the instructions changed.
        val notesFit = useFinishedOnly ||
            prior.first().promptKey.substringBefore(':') == batching.promptKey.substringBefore(':')
        val newIds = HashMap<String, String>()
        val rows = ArrayList<DistillBatchEntity>()
        for (row in prior) {
            val keep = notesFit && row.batchStatus == DistillBatchStatus.DONE
            if (row.level > 0) {
                val inputs = JsonInstant.decodeFromString<List<String>>(row.inputIdsJson).map { newIds[it] }
                if (!keep || inputs.any { it == null }) continue
                rows.add(carryOver(row).copy(inputIdsJson = JsonInstant.encodeToString(inputs.filterNotNull())))
            } else if (keep) {
                rows.add(carryOver(row))
            } else {
                rows.add(
                    row.copy(
                        id = Uuid.random().toString(),
                        promptKey = batching.promptKey,
                        status = DistillBatchStatus.PENDING.name,
                        outputBlobId = null,
                        outputTokens = 0,
                        usageJson = "{}",
                        errorCode = null,
                        errorHttpStatus = null,
                        updatedAt = now,
                    ),
                )
            }
            newIds[row.id] = rows.last().id
        }
        return AcceptedBatches(batching, rows)
    }

    /** The usage stays with the attempt that paid for it. */
    private fun carryOver(row: DistillBatchEntity): DistillBatchEntity =
        row.copy(id = Uuid.random().toString(), usageJson = "{}")

    private fun prepareBatching(
        request: DistillPromptRequest,
        assembled: DistillAssembledPrompt,
        builtIns: DistillBuiltInTemplates,
        target: DistillResolvedTarget,
    ): PreparedBatching {
        val batching = PreparedBatching(request, builtIns, assembled.slots, promptKey = "")
        val instructions = DistillBatching.observationPrompt(assembled.slots, batching.generalPrompt, request.customInstruction)
        return batching.copy(
            promptKey = "${DistillEntityCodec.sha256Hex(instructions)}:${target.model.id}",
            noteTokens = compressionInputBudget(target.model, target.params.maxTokens)
                ?.let { maxOf(MIN_BATCH_TOKENS, it - TokenCounter.count(assembled.systemPrompt)) },
        )
    }

    /** Divides a job that started as one request after the service refused its length. */
    private suspend fun divideRefusedRequest(jobId: String, batching: PreparedBatching): Boolean {
        val whole = batching.whole ?: return false
        val textFile = batching.textFile ?: return false
        val sections = dao.listSectionsOfText(textFile).map { it.section }
        val halves = DistillBatching.split(whole, sections) { materialStore.readText(textFile, listOf(it))?.single().orEmpty() } ?: return false
        dao.insertBatches(halves.mapIndexed { index, half -> half.toEntity(jobId, index, textFile, batching.promptKey, clock()) })
        return true
    }

    // ---------- Core Execution Pipeline ----------

    private suspend fun executeActiveRun(
        run: ActiveRun,
        acceptedJob: DistillJob,
        prepared: PreparedExecution,
    ) {
        var persistedTerminal = false
        var latestJob = acceptedJob
        var latestNotices = DistillAgyNotices()
        var latestCanRetryNonStream = false

        foregroundKeepAlive(run.jobId, true)
        try {
            // Withdraw before sending if user stopped/paused while queued or restore rotated.
            if (readRestoreGenerationOrNull() != run.restoreGeneration) {
                persistedTerminal = true
                return
            }
            if (run.stopRequested.get()) {
                val stopped = persistTerminalState(
                    run = run,
                    status = DistillJobStatus.STOPPED,
                    visibleText = "",
                    finishReasonRaw = null,
                    stopReason = null,
                    outputConfirmed = false,
                    usage = DistillJobUsage(),
                    receipt = DistillInputReceipt(status = DistillReceiptStatus.NOT_APPLICABLE),
                    notices = DistillAgyNotices(),
                    errorCode = null,
                    errorHttpStatus = null,
                    canRetryNonStream = false,
                    canAutoApplyFirstExtract = false,
                    prepared = prepared,
                    pauseRequested = run.pauseRequested.get(),
                    stopRequested = true,
                )
                if (stopped != null) latestJob = stopped.job
                persistedTerminal = true
                return
            }
            if (run.pauseRequested.get()) {
                val paused = persistTerminalState(
                    run = run,
                    status = DistillJobStatus.PAUSED,
                    visibleText = "",
                    finishReasonRaw = null,
                    stopReason = null,
                    outputConfirmed = false,
                    usage = DistillJobUsage(),
                    receipt = DistillInputReceipt(status = DistillReceiptStatus.NOT_APPLICABLE),
                    notices = DistillAgyNotices(),
                    errorCode = null,
                    errorHttpStatus = null,
                    canRetryNonStream = false,
                    canAutoApplyFirstExtract = false,
                    prepared = prepared,
                    pauseRequested = true,
                    stopRequested = false,
                )
                if (paused != null) latestJob = paused.job
                persistedTerminal = true
                return
            }

            // Transition QUEUED -> RUNNING before opening provider call.
            latestJob = transitionToRunning(run) ?: run {
                persistedTerminal = true
                return
            }

            val lastPreviewPersistMs = AtomicLong(0L)
            val callbacks = object : DistillStreamCallbacks {
                override suspend fun onTextDelta(fullText: String, usage: DistillJobUsage) {
                    val now = clock()
                    val seq = run.seq.incrementAndGet()
                    val activeStatus = when {
                        run.stopRequested.get() -> DistillJobStatus.STOPPING
                        run.pauseRequested.get() -> DistillJobStatus.PAUSING
                        else -> DistillJobStatus.RUNNING
                    }
                    latestJob = latestJob.copy(
                        seq = seq,
                        status = activeStatus,
                        pauseRequested = run.pauseRequested.get(),
                        stopRequested = run.stopRequested.get(),
                        hasStreamingPreview = fullText.isNotEmpty(),
                        streamingPreviewText = fullText,
                        usage = usage,
                        updatedAt = now,
                    )
                    publishSnapshot(
                        DistillJobSnapshot(
                            job = latestJob,
                            notices = latestNotices,
                            transport = prepared.target.transport,
                            canRetryNonStream = false,
                            inCurrentProcess = true,
                        ),
                    )
                    val prev = lastPreviewPersistMs.get()
                    if (now - prev >= PREVIEW_PERSIST_INTERVAL_MS && lastPreviewPersistMs.compareAndSet(prev, now)) {
                        persistStreamingPreview(run, fullText, usage, seq, now)
                    }
                }

                override suspend fun onUsage(usage: DistillJobUsage) {
                    val now = clock()
                    val seq = run.seq.incrementAndGet()
                    latestJob = latestJob.copy(
                        seq = seq,
                        usage = usage,
                        updatedAt = now,
                    )
                    publishSnapshot(
                        DistillJobSnapshot(
                            job = latestJob,
                            notices = latestNotices,
                            transport = prepared.target.transport,
                            canRetryNonStream = false,
                            inCurrentProcess = true,
                        ),
                    )
                }

                override suspend fun onReset(usage: DistillJobUsage) {
                    // Immediately clear temporary text, finish status, and persisted preview;
                    // preserve accumulated usage across the reset and notify observers at once.
                    val now = clock()
                    val seq = run.seq.incrementAndGet()
                    lastPreviewPersistMs.set(now)
                    clearPersistedStreamingPreview(run, usage, seq, now)
                    latestJob = latestJob.copy(
                        seq = seq,
                        hasStreamingPreview = false,
                        streamingPreviewText = null,
                        finishReasonRaw = null,
                        stopReason = null,
                        outputConfirmed = false,
                        usage = usage,
                        updatedAt = now,
                    )
                    publishSnapshot(
                        DistillJobSnapshot(
                            job = latestJob,
                            notices = latestNotices,
                            transport = prepared.target.transport,
                            canRetryNonStream = false,
                            inCurrentProcess = true,
                        ),
                    )
                }
            }

            suspend fun attempt(assembled: DistillAssembledPrompt) = DistillGeneration.executeSingleAttempt(
                target = prepared.target,
                assembled = assembled,
                providerManager = providerManager,
                usageRecorder = usageRecorder,
                capture = run.capture,
                callbacks = callbacks,
            )

            val batching = prepared.batching
            var complete = true
            val single = if (batching != null && dao.listBatches(run.jobId).isNotEmpty()) {
                null
            } else {
                val whole = runCatching { attempt(prepared.assembled) }
                val error = whole.exceptionOrNull()
                if (error is CancellationException) throw error
                val refused = if (error != null) {
                    DistillGeneration.classifyError(
                        error = error,
                        transport = prepared.target.transport,
                        notices = run.capture.notices,
                        hasPartialText = run.capture.visibleText.isNotBlank(),
                    ).errorCode in DistillBatchExecutor.TOO_LARGE
                } else {
                    val result = whole.getOrThrow()
                    result.errorCode in DistillBatchExecutor.TOO_LARGE || result.receipt.status == DistillReceiptStatus.PARTIAL
                }
                val divided = refused && batching != null && !run.stopRequested.get() &&
                    readRestoreGenerationOrNull() == run.restoreGeneration && divideRefusedRequest(run.jobId, batching)
                if (divided) null else whole.getOrThrow()
            }
            val outcome = single ?: run {
                checkNotNull(batching)
                val result = batchExecutor.run(
                    jobId = run.jobId,
                    target = prepared.target,
                    slots = batching.slots,
                    generalPrompt = batching.generalPrompt,
                    supplement = batching.request.customInstruction,
                    noteTokens = batching.noteTokens,
                    useFinishedOnly = batching.useFinishedOnly,
                    mayContinue = { !run.pauseRequested.get() && !run.stopRequested.get() },
                    isCurrent = { readRestoreGenerationOrNull() == run.restoreGeneration },
                    onProgress = {
                        val entity = dao.getJob(run.jobId)
                        if (entity != null) {
                            latestJob = latestJob.copy(
                                seq = run.seq.incrementAndGet(),
                                status = when {
                                    run.stopRequested.get() -> DistillJobStatus.STOPPING
                                    run.pauseRequested.get() -> DistillJobStatus.PAUSING
                                    else -> DistillJobStatus.RUNNING
                                },
                                pauseRequested = run.pauseRequested.get(),
                                stopRequested = run.stopRequested.get(),
                                batches = DistillEntityCodec.loadBatches(dao, entity),
                                updatedAt = clock(),
                            )
                            publishSnapshot(
                                DistillJobSnapshot(
                                    job = latestJob,
                                    notices = latestNotices,
                                    transport = prepared.target.transport,
                                    inCurrentProcess = true,
                                ),
                            )
                        }
                    },
                )
                if (result is DistillBatchResult.Ready && !run.pauseRequested.get()) {
                    complete = result.complete
                    val request = batching.request.copy(sourceText = result.notes, sourceIsNotes = true)
                    attempt(DistillPrompt.assemble(request, batching.builtIns))
                } else {
                    val failure = result as? DistillBatchResult.Failed
                    persistTerminalState(
                        run = run,
                        status = when {
                            run.stopRequested.get() -> DistillJobStatus.STOPPED
                            failure != null -> failure.status
                            else -> DistillJobStatus.PAUSED
                        },
                        visibleText = "",
                        finishReasonRaw = null,
                        stopReason = null,
                        outputConfirmed = false,
                        usage = DistillJobUsage(),
                        receipt = DistillInputReceipt(),
                        notices = latestNotices,
                        errorCode = failure?.errorCode,
                        errorHttpStatus = failure?.errorHttpStatus,
                        canRetryNonStream = false,
                        canAutoApplyFirstExtract = false,
                        prepared = prepared,
                        pauseRequested = run.pauseRequested.get(),
                        stopRequested = run.stopRequested.get(),
                    )
                    persistedTerminal = true
                    return
                }
            }

            latestNotices = outcome.notices
            latestCanRetryNonStream = outcome.canRetryNonStream

            if (readRestoreGenerationOrNull() != run.restoreGeneration) {
                persistedTerminal = true
                return
            }

            val stopRequested = run.stopRequested.get()
            val pauseRequested = run.pauseRequested.get()

            val finalStatus: DistillJobStatus
            val finalErrorCode: String?
            val allowAutoApply: Boolean
            when {
                stopRequested -> {
                    finalStatus = DistillJobStatus.STOPPED
                    finalErrorCode = null
                    allowAutoApply = false
                }
                pauseRequested -> {
                    finalStatus = if (outcome.status == DistillJobStatus.COMPLETED) {
                        DistillJobStatus.PAUSED
                    } else {
                        outcome.status
                    }
                    finalErrorCode = if (finalStatus == DistillJobStatus.PAUSED) null else outcome.errorCode
                    allowAutoApply = false
                }
                else -> {
                    finalStatus = if (complete || outcome.status != DistillJobStatus.COMPLETED) outcome.status else DistillJobStatus.PARTIAL
                    finalErrorCode = outcome.errorCode
                    allowAutoApply = complete && outcome.canAutoApplyFirstExtract && prepared.isFirstExtract
                }
            }

            persistTerminalState(
                run = run,
                status = finalStatus,
                visibleText = outcome.visibleText,
                finishReasonRaw = outcome.finishReasonRaw,
                stopReason = outcome.stopReason?.name?.lowercase(),
                outputConfirmed = if (stopRequested) false else outcome.outputConfirmed,
                usage = outcome.usage,
                receipt = outcome.receipt,
                notices = outcome.notices,
                errorCode = finalErrorCode,
                errorHttpStatus = outcome.errorHttpStatus,
                canRetryNonStream = outcome.canRetryNonStream,
                canAutoApplyFirstExtract = allowAutoApply,
                prepared = prepared,
                pauseRequested = pauseRequested,
                stopRequested = stopRequested,
            )
            persistedTerminal = true
        } catch (cancel: CancellationException) {
            // Persist minimal terminal state in finally, then let cancellation keep propagating.
            throw cancel
        } catch (error: Throwable) {
            Log.w(TAG, "Job ${run.jobId} attempt ${run.attempt} failed (${error.javaClass.simpleName})")
            val classified = DistillGeneration.classifyError(
                error = error,
                transport = prepared.target.transport,
                notices = run.capture.notices,
                hasPartialText = run.capture.visibleText.isNotBlank(),
            )
            val status = when {
                classified.isTruncation -> DistillJobStatus.TRUNCATED
                classified.isUnconfirmed -> DistillJobStatus.NEEDS_VERIFICATION
                else -> DistillJobStatus.FAILED
            }
            withContext(NonCancellable) {
                runCatching {
                    persistTerminalState(
                        run = run,
                        status = status,
                        visibleText = run.capture.visibleText,
                        finishReasonRaw = run.capture.finishReasonRaw,
                        stopReason = if (classified.isTruncation) "max_tokens" else null,
                        outputConfirmed = false,
                        usage = run.capture.usage,
                        receipt = run.capture.receipt,
                        notices = run.capture.notices,
                        errorCode = classified.errorCode,
                        errorHttpStatus = classified.httpStatus,
                        canRetryNonStream = classified.canRetryNonStream,
                        canAutoApplyFirstExtract = false,
                        prepared = prepared,
                        pauseRequested = run.pauseRequested.get(),
                        stopRequested = run.stopRequested.get(),
                    )
                }.onFailure { persistErr ->
                    Log.w(TAG, "Job ${run.jobId} failed to persist error state (${persistErr.javaClass.simpleName})")
                }
            }
            persistedTerminal = true
        } finally {
            withContext(NonCancellable) {
                runsMutex.withLock {
                    val current = activeRuns[run.jobId]
                    if (current === run) {
                        activeRuns.remove(run.jobId)
                        activeRunIds.remove(run.jobId)
                    }
                }
                foregroundKeepAlive(run.jobId, false)
                if (!persistedTerminal && readRestoreGenerationOrNull() == run.restoreGeneration) {
                    val stoppedByUser = run.stopRequested.get()
                    val terminalStatus = if (stoppedByUser) {
                        DistillJobStatus.STOPPED
                    } else {
                        DistillJobStatus.NEEDS_VERIFICATION
                    }
                    runCatching {
                        persistTerminalState(
                            run = run,
                            status = terminalStatus,
                            visibleText = run.capture.visibleText,
                            finishReasonRaw = run.capture.finishReasonRaw,
                            stopReason = null,
                            outputConfirmed = false,
                            usage = run.capture.usage,
                            receipt = run.capture.receipt,
                            notices = run.capture.notices,
                            errorCode = null,
                            errorHttpStatus = null,
                            canRetryNonStream = latestCanRetryNonStream,
                            canAutoApplyFirstExtract = false,
                            prepared = prepared,
                            pauseRequested = run.pauseRequested.get(),
                            stopRequested = stoppedByUser,
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Job ${run.jobId} cleanup persist failed (${err.javaClass.simpleName})")
                    }
                }
            }
        }
    }

    private suspend fun transitionToRunning(run: ActiveRun): DistillJob? {
        if (readRestoreGenerationOrNull() != run.restoreGeneration) return null
        val now = clock()
        val seq = run.seq.incrementAndGet()
        val updated = database.withTransaction {
            val entity = dao.getJob(run.jobId) ?: return@withTransaction null
            if (!isMatchingInFlight(entity, run)) return@withTransaction null
            val status = if (run.pauseRequested.get()) DistillJobStatus.PAUSING else DistillJobStatus.RUNNING
            val next = entity.copy(
                status = status.name,
                pauseRequested = entity.pauseRequested || run.pauseRequested.get(),
                updatedAt = now,
                seq = maxOf(entity.seq + 1L, seq),
            )
            dao.updateJob(next)
            hydrateJobInTx(next)
        } ?: return null

        val snap = buildSnapshot(updated, inCurrentProcess = true)
        publishSnapshot(snap)
        return updated
    }

    private suspend fun persistStreamingPreview(
        run: ActiveRun,
        fullText: String,
        usage: DistillJobUsage,
        seq: Long,
        now: Long,
    ) {
        if (readRestoreGenerationOrNull() != run.restoreGeneration) return
        runCatching {
            database.withTransaction {
                val entity = dao.getJob(run.jobId) ?: return@withTransaction
                if (!isMatchingInFlight(entity, run)) return@withTransaction
                val oldPreview = entity.streamingPreviewBlobId
                val newPreview = if (fullText.isNotEmpty()) DistillChunkCodec.writeBlob(dao, fullText) else null
                val next = entity.copy(
                    streamingPreviewBlobId = newPreview,
                    usageJson = JsonInstant.encodeToString(usage),
                    updatedAt = now,
                    seq = maxOf(entity.seq + 1L, seq),
                )
                dao.updateJob(next)
                if (!oldPreview.isNullOrBlank() && oldPreview != newPreview) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldPreview)
                }
            }
        }
    }

    private suspend fun clearPersistedStreamingPreview(
        run: ActiveRun,
        usage: DistillJobUsage,
        seq: Long,
        now: Long,
    ) {
        if (readRestoreGenerationOrNull() != run.restoreGeneration) return
        runCatching {
            database.withTransaction {
                val entity = dao.getJob(run.jobId) ?: return@withTransaction
                if (!isMatchingInFlight(entity, run)) return@withTransaction
                val oldPreview = entity.streamingPreviewBlobId
                val next = entity.copy(
                    streamingPreviewBlobId = null,
                    finishReasonRaw = null,
                    stopReason = null,
                    outputConfirmed = false,
                    usageJson = JsonInstant.encodeToString(usage),
                    updatedAt = now,
                    seq = maxOf(entity.seq + 1L, seq),
                )
                dao.updateJob(next)
                if (!oldPreview.isNullOrBlank()) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldPreview)
                }
            }
        }
    }

    private suspend fun persistTerminalState(
        run: ActiveRun,
        status: DistillJobStatus,
        visibleText: String,
        finishReasonRaw: String?,
        stopReason: String?,
        outputConfirmed: Boolean,
        usage: DistillJobUsage,
        receipt: DistillInputReceipt,
        notices: DistillAgyNotices,
        errorCode: String?,
        errorHttpStatus: Int?,
        canRetryNonStream: Boolean,
        canAutoApplyFirstExtract: Boolean,
        prepared: PreparedExecution,
        pauseRequested: Boolean,
        stopRequested: Boolean,
    ): DistillJobSnapshot? {
        if (readRestoreGenerationOrNull() != run.restoreGeneration) return null
        val now = clock()
        val seq = run.seq.incrementAndGet()

        val parseResult = if (visibleText.isNotBlank()) {
            DistillPrompt.parseResult(visibleText, prepared.assembled.slots)
        } else {
            null
        }

        val persistedJob = database.withTransaction {
            val entity = dao.getJob(run.jobId) ?: return@withTransaction null
            if (entity.attempt != run.attempt ||
                entity.processToken != processToken ||
                entity.restoreGeneration != run.restoreGeneration
            ) {
                return@withTransaction null
            }
            val currentDbStatus = DistillEntityCodec.parseJobStatus(entity.status)
            if (currentDbStatus.isTerminal) {
                return@withTransaction hydrateJobInTx(entity)
            }

            val totalUsage = dao.listBatches(run.jobId).filter { it.usageJson != "{}" }
                .fold(usage) { sum, batch -> sum + DistillEntityCodec.decodeJobUsage(batch.usageJson) }
            val styleRow = dao.getStyle(entity.styleId)
            val styleAlive = styleRow != null && styleRow.deletedAt == null

            var appliedToStyle = false
            var candidateId: String? = entity.candidateId
            val outputBlobId = if (visibleText.isNotBlank()) {
                DistillChunkCodec.writeBlob(dao, visibleText)
            } else {
                entity.outputBlobId
            }

            if (styleAlive && parseResult != null) {
                val liveBlocks = loadStyleBlocksInTx(entity.styleId)
                val styleStillEmpty = liveBlocks.none { it.content.isNotBlank() }
                val matchesRevision = styleRow.revision == prepared.targetStyleRevision
                val matchesActiveJob = styleRow.activeJobId == entity.id &&
                    styleRow.activeJobAttempt == entity.attempt
                val matchedById = parseResult.matchedByBlockId()
                val hasApplicableLiveMatch = prepared.boundTemplate.blocks.any { block ->
                    matchedById[block.id]?.content?.isNotBlank() == true
                }

                if (canAutoApplyFirstExtract &&
                    prepared.isFirstExtract &&
                    matchesActiveJob &&
                    matchesRevision &&
                    styleStillEmpty &&
                    hasApplicableLiveMatch
                ) {
                    applyInitialExtractInTx(
                        styleRow = styleRow,
                        liveBlocks = liveBlocks,
                        partial = prepared.assembled.isPartialExtraction,
                        parseResult = parseResult,
                        boundTemplate = prepared.boundTemplate,
                        effectiveOutputFormat = prepared.effectiveOutputFormat,
                        jobId = entity.id,
                        sourceId = entity.sourceId,
                        sourceVersion = entity.sourceVersion,
                        now = now,
                    )
                    appliedToStyle = true

                    // Preserve any missing/duplicate/unknown/extra segments in a candidate so
                    // no part of the model output is lost and extra notes never enter blocks.
                    if (parseResult.hasIssues) {
                        val rawPayload = parseResult.toCandidatePayload(
                            baseContentsByBlockId = prepared.targetBlockBaseContents,
                            templateSnapshot = prepared.boundTemplate,
                        )
                        val markedPayload = rawPayload.copy(
                            items = rawPayload.items.map { item ->
                                if (item.matchKind == DistillCandidateMatchKind.MATCHED ||
                                    item.matchKind == DistillCandidateMatchKind.BARE_TEXT
                                ) {
                                    item.copy(adopted = true)
                                } else {
                                    item
                                }
                            },
                        )
                        candidateId = persistCandidateInTx(
                            styleId = entity.styleId,
                            jobId = entity.id,
                            attempt = entity.attempt,
                            baseStyleRevision = prepared.targetStyleRevision,
                            isCompleteOutput = true,
                            status = DistillCandidateStatus.PARTIALLY_ADOPTED,
                            rawText = visibleText,
                            payload = markedPayload,
                            now = now,
                        )
                    }
                } else {
                    val completeCandidate = status == DistillJobStatus.COMPLETED ||
                        (status == DistillJobStatus.PAUSED && outputConfirmed && stopReason == null && !receipt.isVerifiedIncomplete)
                    val candidateStatus = if (completeCandidate) {
                        DistillCandidateStatus.PENDING
                    } else {
                        DistillCandidateStatus.INCOMPLETE
                    }
                    candidateId = persistCandidateInTx(
                        styleId = entity.styleId,
                        jobId = entity.id,
                        attempt = entity.attempt,
                        baseStyleRevision = prepared.targetStyleRevision,
                        isCompleteOutput = completeCandidate,
                        status = candidateStatus,
                        rawText = visibleText,
                        payload = parseResult.toCandidatePayload(
                            baseContentsByBlockId = prepared.targetBlockBaseContents,
                            templateSnapshot = prepared.boundTemplate,
                        ),
                        now = now,
                    )
                }
            }

            val oldPreviewBlob = entity.streamingPreviewBlobId
            val nextEntity = entity.copy(
                status = status.name,
                processToken = "",
                pauseRequested = pauseRequested,
                stopRequested = stopRequested,
                streamingPreviewBlobId = null,
                outputBlobId = outputBlobId,
                candidateId = candidateId,
                inputReceiptStatus = receipt.status.name,
                inputTotalBytes = receipt.totalBytes,
                inputRetainedBytes = receipt.retainedBytes,
                finishReasonRaw = finishReasonRaw,
                stopReason = stopReason,
                outputConfirmed = outputConfirmed,
                usageJson = JsonInstant.encodeToString(totalUsage),
                errorCode = errorCode,
                errorHttpStatus = errorHttpStatus,
                appliedToStyle = appliedToStyle,
                updatedAt = now,
                finishedAt = now,
                seq = maxOf(entity.seq + 1L, seq),
            )
            dao.updateJob(nextEntity)
            if (!status.needsAttention) {
                clearStyleActiveJobIfMatchingInTx(entity.styleId, entity.id, entity.attempt)
            }
            if (!oldPreviewBlob.isNullOrBlank() && oldPreviewBlob != outputBlobId) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldPreviewBlob)
            }
            hydrateJobInTx(nextEntity)
        } ?: return null

        val existingMeta = runtimeMetaByJob[run.jobId]
        recordRuntimeMeta(
            jobId = run.jobId,
            meta = JobRuntimeMeta(
                attempt = run.attempt,
                notices = notices,
                transport = existingMeta?.transport,
                deliveryAttempted = receipt.attempted,
                canRetryNonStream = canRetryNonStream,
                updatedAt = now,
            ),
        )
        val snapshot = DistillJobSnapshot(
            job = persistedJob,
            notices = notices,
            transport = existingMeta?.transport,
            deliveryAttempted = receipt.attempted,
            canRetryNonStream = canRetryNonStream,
            inCurrentProcess = false,
        )
        publishSnapshot(snapshot)
        return snapshot
    }

    private suspend fun applyInitialExtractInTx(
        styleRow: DistillStyleEntity,
        liveBlocks: List<DistillBlock>,
        partial: Boolean,
        parseResult: DistillParseResult,
        boundTemplate: DistillTemplate,
        effectiveOutputFormat: DistillOutputFormat,
        jobId: String,
        sourceId: String?,
        sourceVersion: Long,
        now: Long,
    ) {
        val matchedById = parseResult.matchedByBlockId()
        val updatedBlocks = ArrayList<DistillBlock>(liveBlocks.size)
        val updatedEntities = ArrayList<DistillBlockEntity>(liveBlocks.size)
        val oldBlobsToClean = ArrayList<String>()

        val liveById = liveBlocks.associateBy { it.id }
        val slots = boundTemplate.blocks.associateBy { it.id }
        val order = if (partial) liveById.keys + matchedById.keys else slots.keys
        val assignedIds = mutableMapOf<String, String>()
        if (!partial) {
            for (obsolete in liveById.keys - slots.keys) {
                dao.getBlock(obsolete)?.contentBlobId?.let(oldBlobsToClean::add)
                dao.deleteBlock(obsolete)
            }
        }
        for ((idx, slotId) in order.withIndex()) {
            val slot = slots[slotId]
            val existing = liveById[slotId]
            val block = when {
                existing != null && slot != null && !partial -> existing.copy(
                    title = slot.title, enabled = slot.enabled, formatOverride = slot.formatOverride,
                )
                existing != null -> existing
                slot != null -> DistillBlock(
                    key = slot.key, title = slot.title, enabled = slot.enabled,
                    formatOverride = slot.formatOverride, origin = DistillBlockOrigin(templateBlockId = slotId),
                )
                else -> continue
            }
            assignedIds[slotId] = block.id
            val matched = matchedById[slotId]
            val existingEntity = dao.getBlock(block.id)
            if (matched != null || !partial) {
                val oldBlob = existingEntity?.contentBlobId
                val newBlob = DistillChunkCodec.writeBlob(dao, matched?.content ?: block.content)
                val nextBlock = block.copy(
                    content = matched?.content ?: block.content,
                    orderIndex = idx,
                    revision = block.revision + 1L,
                    updatedAt = now,
                )
                updatedBlocks.add(nextBlock)
                updatedEntities.add(
                    DistillBlockEntity(
                        id = nextBlock.id,
                        styleId = styleRow.id,
                        blockKey = nextBlock.key,
                        title = nextBlock.title,
                        enabled = nextBlock.enabled,
                        orderIndex = idx,
                        contentBlobId = newBlob,
                        contentLength = nextBlock.content.length,
                        contentPreview = DistillEntityCodec.makeBlockPreview(nextBlock.content),
                        formatOverrideJson = nextBlock.formatOverride?.let { JsonInstant.encodeToString(it) },
                        originJson = nextBlock.origin?.let { JsonInstant.encodeToString(it) },
                        revision = nextBlock.revision,
                        updatedAt = now,
                    ),
                )
                if (!oldBlob.isNullOrBlank() && oldBlob != newBlob) {
                    oldBlobsToClean.add(oldBlob)
                }
            } else {
                updatedBlocks.add(block)
            }
        }

        // Swap block blob references FIRST, then delete now-unreferenced old chunks.
        if (updatedEntities.isNotEmpty()) {
            dao.upsertBlocks(updatedEntities)
        }
        for (oldBlob in oldBlobsToClean) {
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldBlob)
        }

        val summaries = updatedBlocks.mapIndexed { idx, block ->
            DistillEntityCodec.toBlockSummary(block.copy(orderIndex = idx))
        }
        val effectiveSummary = DistillEntityCodec.computeEffectiveSummary(styleRow.summary, summaries)
        val renderedPreview = DistillFormatRenderer.renderAssistantPreview(
            blocks = updatedBlocks.map { it.toFormatInput() },
            outputFormat = effectiveOutputFormat,
            isSample = false,
            includeDisabled = true,
            includeEmpty = false,
        )
        val renderedMap = renderedPreview.entries.associate { it.blockId to it.renderedContent }
        val appliedTemplate = DistillEntityCodec.rebindTemplateBlockIds(boundTemplate, assignedIds)
        val snapshot = DistillVersionSnapshot(
            name = styleRow.name,
            summary = styleRow.summary,
            sourceMeta = DistillEntityCodec.decodeSourceMeta(styleRow.sourceMetaJson),
            tags = DistillEntityCodec.decodeStringList(styleRow.tagsJson),
            coverId = styleRow.coverId,
            blocks = updatedBlocks,
            renderedBlockTexts = renderedMap,
            templateId = boundTemplate.id,
            templateSnapshot = appliedTemplate,
            outputFormat = effectiveOutputFormat,
            sourceId = sourceId,
            sourceVersion = sourceVersion,
        )
        val versionNumber = (dao.maxVersionNumber(styleRow.id) ?: 0) + 1
        val versionPayloadBlobId = DistillChunkCodec.writeBlob(
            dao,
            DistillEntityCodec.encodeVersionSnapshotJson(snapshot),
        )
        dao.insertVersion(
            DistillVersionEntity(
                id = Uuid.random().toString(),
                styleId = styleRow.id,
                versionNumber = versionNumber,
                name = "",
                kind = DistillVersionKind.INITIAL_EXTRACT.name,
                isFinalized = false,
                finalizedBlockIdsJson = null,
                coverId = styleRow.coverId,
                sourceJobId = jobId,
                payloadBlobId = versionPayloadBlobId,
                createdAt = now,
            ),
        )

        val hasStyleContent = updatedBlocks.any { it.content.isNotBlank() }
        val refreshedStyle = dao.getStyle(styleRow.id) ?: styleRow
        val templateBlob = DistillChunkCodec.writeBlob(dao, DistillEntityCodec.encodeTemplateJson(appliedTemplate))
        val selected = DistillEntityCodec.decodeNullableStringList(refreshedStyle.selectedBlockIdsJson)
            ?.map { assignedIds[it] ?: it }
        dao.updateStyle(
            refreshedStyle.copy(
                templateId = appliedTemplate.id,
                templateSnapshotBlobId = templateBlob,
                selectedBlockIdsJson = selected?.let { JsonInstant.encodeToString(it) },
                revision = refreshedStyle.revision + 1L,
                effectiveSummary = effectiveSummary,
                blockSummariesJson = DistillEntityCodec.encodeBlockSummaries(summaries),
                hasStyleContent = hasStyleContent,
                hasUnfinalizedChanges = hasStyleContent,
                updatedAt = now,
            ),
        )
        refreshedStyle.templateSnapshotBlobId?.let { DistillChunkCodec.deleteBlobIfUnreferenced(dao, it) }
    }

    // ---------- Validation, Fingerprinting & Selection Helpers ----------

    private fun validateAndSliceSelection(
        fullSourceText: String,
        expectedSourceId: String,
        expectedSourceVersion: Long,
        rawSelection: DistillTextSelection?,
    ): SelectionCheck {
        if (rawSelection == null || rawSelection.isEmpty) {
            return SelectionCheck.Invalid(DistillErrorCodes.EMPTY_SELECTION)
        }
        if (rawSelection.sourceId.isBlank() ||
            rawSelection.sourceId != expectedSourceId ||
            rawSelection.sourceVersion != expectedSourceVersion
        ) {
            return SelectionCheck.Invalid(DistillErrorCodes.SOURCE_MISMATCH)
        }
        return validateAndSliceBounds(fullSourceText, rawSelection.normalized())
    }

    private fun validateAndSliceSelectionLegacy(
        fullSourceText: String,
        expectedSourceVersion: Long,
        rawSelection: DistillTextSelection?,
    ): SelectionCheck {
        if (rawSelection == null || rawSelection.isEmpty) {
            return SelectionCheck.Invalid(DistillErrorCodes.EMPTY_SELECTION)
        }
        if (expectedSourceVersion != 0L && rawSelection.sourceVersion != expectedSourceVersion) {
            return SelectionCheck.Invalid(DistillErrorCodes.SOURCE_MISMATCH)
        }
        return validateAndSliceBounds(fullSourceText, rawSelection.normalized())
    }

    private fun validateAndSliceBounds(
        fullSourceText: String,
        normalized: DistillTextSelection,
    ): SelectionCheck {
        if (normalized.startOffset < 0 ||
            normalized.endOffset > fullSourceText.length ||
            normalized.startOffset >= normalized.endOffset ||
            splitsSurrogatePair(fullSourceText, normalized.startOffset) ||
            splitsSurrogatePair(fullSourceText, normalized.endOffset)
        ) {
            return SelectionCheck.Invalid(DistillErrorCodes.SOURCE_MISMATCH)
        }
        val sliced = fullSourceText.substring(normalized.startOffset, normalized.endOffset)
        if (sliced.isBlank()) {
            return SelectionCheck.Invalid(DistillErrorCodes.EMPTY_SELECTION)
        }
        return SelectionCheck.Valid(normalized = normalized, slicedText = sliced)
    }

    private fun splitsSurrogatePair(text: String, offset: Int): Boolean =
        offset > 0 && offset < text.length &&
            text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()

    private fun computeStartRequestFingerprint(params: DistillStartJobParams): String {
        val payload = StartRequestFingerprintPayload(
            styleId = params.styleId,
            baseRevision = params.baseRevision,
            sourceId = params.sourceId,
            sourceVersion = params.sourceVersion,
            sourceTextDigest = params.sourceText?.let { "${it.length}:${DistillEntityCodec.sha256Hex(it)}" },
            scopeMode = params.scopeMode,
            selectionOverride = params.selectionOverride?.normalized(),
            targetMode = params.targetMode,
            selectedBlockIds = params.selectedBlockIds,
            templateIdOverride = params.templateIdOverride,
            templateOverride = params.templateOverride,
            outputFormatOverride = params.outputFormatOverride,
            blockOverrides = params.blockOverrides.entries
                .sortedBy { it.key }
                .map { FingerprintBlockOverride(key = it.key, value = it.value) },
            supplementOverride = params.supplementOverride,
            modelOverride = params.modelOverride,
            retryOfJobId = params.retryOfJobId,
            batchOptions = params.batchOptions,
        )
        return DistillEntityCodec.sha256Hex(JsonInstant.encodeToString(payload))
    }

    private fun computeRetryRequestFingerprint(params: DistillRetryJobParams): String {
        val payload = RetryRequestFingerprintPayload(
            jobId = params.jobId,
            streamOverride = params.streamOverride,
            modelOverride = params.modelOverride,
            selectionOverride = params.selectionOverride?.normalized(),
            selectedBlockIds = params.selectedBlockIds,
            supplementOverride = params.supplementOverride,
            resendUnconfirmed = params.resendUnconfirmed,
            useFinishedBatches = params.useFinishedBatches,
        )
        return DistillEntityCodec.sha256Hex(JsonInstant.encodeToString(payload))
    }

    private suspend fun matchesLegacyStartReplayInTx(
        existing: DistillJobEntity,
        params: DistillStartJobParams,
    ): Boolean {
        if (existing.styleId != params.styleId) return false
        if (existing.attempt != 1) return false
        if (params.baseRevision != null && existing.targetStyleRevision != params.baseRevision) return false
        if (params.sourceId != null && existing.sourceId != params.sourceId) return false
        if (params.sourceVersion != null && existing.sourceVersion != params.sourceVersion) return false
        if (params.sourceText != null && (
                existing.sourceBlobId.isNullOrBlank() ||
                    DistillChunkCodec.readBlob(dao, existing.sourceBlobId) != params.sourceText
                )
        ) {
            return false
        }
        val existingSelection = DistillEntityCodec.decodeSelection(existing.selectionJson)?.normalized()
        if (params.scopeMode != null) {
            val existingIsSelection = existingSelection != null
            if ((params.scopeMode == DistillExtractScopeMode.SELECTION) != existingIsSelection) return false
        }
        if (params.selectionOverride != null && existingSelection != params.selectionOverride.normalized()) return false
        if (params.scopeMode == DistillExtractScopeMode.SELECTION && params.selectionOverride == null) {
            val styleSel = dao.getStyle(existing.styleId)?.let {
                DistillEntityCodec.decodeSelection(it.selectionJson)?.normalized()
            }
            if (styleSel != existingSelection) return false
        }
        if (params.selectedBlockIds != null) {
            val existingBlockIds = DistillEntityCodec.decodeExpectedBlocks(existing.expectedBlocksJson).map { it.blockId }
            if (existingBlockIds != params.selectedBlockIds) return false
        }
        if (params.templateIdOverride != null && existing.templateId != params.templateIdOverride) return false
        if (params.templateOverride != null ||
            params.outputFormatOverride != null ||
            params.blockOverrides.isNotEmpty() ||
            params.supplementOverride != null ||
            params.targetMode != null ||
            params.retryOfJobId != null
        ) {
            return false
        }
        if (params.modelOverride != null) {
            val existingModel = DistillEntityCodec.decodeModelSelection(existing.modelConfigJson) ?: return false
            val req = params.modelOverride
            if (!req.providerId.isNullOrBlank() && req.providerId != existingModel.providerId) return false
            if (!req.modelId.isNullOrBlank() && req.modelId != existingModel.modelId) return false
            if (req.thinkingEffort != null && req.thinkingEffort != existingModel.thinkingEffort) return false
            if (req.streamOverride != null && req.streamOverride != existingModel.streamOverride) return false
        }
        return true
    }

    private fun freezeTargetBlockBaseContents(
        blocks: List<DistillBlock>,
        slots: List<DistillPromptSlot>,
    ): Map<String, String> {
        val targetBlockIds = slots.mapTo(LinkedHashSet(slots.size)) { it.blockId }
        val frozen = LinkedHashMap<String, String>(targetBlockIds.size)
        for (block in blocks) {
            if (block.id in targetBlockIds) {
                frozen[block.id] = block.content
            }
        }
        return frozen
    }

    private fun mapSelectedBlockIds(
        requested: List<String>,
        boundTemplate: DistillTemplate,
    ): List<String> {
        val byId = boundTemplate.blocks.associateBy { it.id }
        val byUniqueKey = boundTemplate.blocks
            .filter { !it.key.isNullOrBlank() }
            .groupBy { it.key!! }
            .filterValues { it.size == 1 }
            .mapValues { it.value.first().id }
        val resolved = ArrayList<String>(requested.size)
        val seen = HashSet<String>(requested.size)
        for (raw in requested) {
            val id = when {
                raw in byId -> raw
                raw in byUniqueKey -> byUniqueKey.getValue(raw)
                else -> null
            }
            if (id != null && seen.add(id)) {
                resolved.add(id)
            }
        }
        return resolved
    }

    private fun mapSelectedBlockIdsStrict(
        requested: List<String>,
        boundTemplate: DistillTemplate,
    ): List<String>? {
        val byId = boundTemplate.blocks.associateBy { it.id }
        val byUniqueKey = boundTemplate.blocks
            .filter { !it.key.isNullOrBlank() }
            .groupBy { it.key!! }
            .filterValues { it.size == 1 }
            .mapValues { it.value.first().id }
        val resolved = ArrayList<String>(requested.size)
        val seen = HashSet<String>(requested.size)
        for (raw in requested) {
            val id = when {
                raw in byId -> raw
                raw in byUniqueKey -> byUniqueKey.getValue(raw)
                else -> return null
            }
            if (seen.add(id)) {
                resolved.add(id)
            }
        }
        return resolved
    }

    private fun mergeModelOverride(
        base: DistillModelSelection,
        override: DistillModelSelection?,
        streamOverride: Boolean?,
    ): DistillModelSelection {
        val switchingModel = override != null &&
            !override.modelId.isNullOrBlank() &&
            (override.modelId != base.modelId ||
                (!override.providerId.isNullOrBlank() && override.providerId != base.providerId))
        val merged = if (override != null && switchingModel) {
            override
        } else {
            DistillModelSelection(
                providerId = override?.providerId ?: base.providerId,
                providerType = override?.providerType ?: base.providerType,
                providerName = override?.providerName ?: base.providerName,
                modelId = override?.modelId ?: base.modelId,
                modelName = override?.modelName ?: base.modelName,
                thinkingEffort = override?.thinkingEffort ?: base.thinkingEffort,
                streamOverride = override?.streamOverride ?: base.streamOverride,
            )
        }
        return if (streamOverride != null) {
            merged.copy(streamOverride = streamOverride)
        } else {
            merged
        }
    }

    // ---------- In-Transaction Room Persistence Helpers ----------

    private suspend fun ensureReconciled() {
        val currentGen = withContext(Dispatchers.IO) { requireRestoreGeneration() }
        if (reconciledGeneration == currentGen) return
        reconcileOrphanedJobs()
    }

    private suspend fun ensureReconciledForObservation() {
        try {
            ensureReconciled()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            Log.w(TAG, "Distill job reconciliation deferred (${error.javaClass.simpleName})")
        }
    }

    private fun requireRestoreGeneration(): String = restoreGenerationProvider()

    /**
     * Reads current storage restore generation without ever mapping read errors to `""`
     * (the valid initial generation). Returns `null` on failure so any generation equality
     * check fails closed.
     */
    private fun readRestoreGenerationOrNull(): String? =
        runCatching { restoreGenerationProvider() }.getOrNull()

    private suspend fun rejectedWithStyleContextInTx(
        errorCode: String,
        styleId: String?,
    ): TxStartOutcome.Rejected {
        val styleRow = styleId?.takeIf { it.isNotBlank() }
            ?.let { dao.getStyle(it) }
            ?.takeIf { it.deletedAt == null }
        return TxStartOutcome.Rejected(
            DistillJobStartResult.Rejected(
                errorCode = errorCode,
                currentStyleRevision = styleRow?.revision,
                currentSourceId = styleRow?.currentSourceId,
                currentSourceVersion = styleRow?.currentSourceVersion,
            ),
        )
    }

    private fun isMatchingInFlight(entity: DistillJobEntity, run: ActiveRun): Boolean =
        entity.attempt == run.attempt &&
            entity.processToken == processToken &&
            entity.restoreGeneration == run.restoreGeneration &&
            DistillEntityCodec.parseJobStatus(entity.status).isActive

    private suspend fun loadCurrentSourceInTx(
        styleRow: DistillStyleEntity,
        material: DistillMaterialSource?,
    ): CurrentSourceLoad {
        val active = dao.getActiveMaterial(styleRow.id)
        if (active?.id != material?.materialId || active?.revision != material?.revision) {
            return CurrentSourceLoad.Inconsistent
        }
        if (material != null) {
            val text = material.text ?: return CurrentSourceLoad.Unavailable
            return CurrentSourceLoad.Present(
                source = DistillSource(
                    id = material.materialId,
                    styleId = styleRow.id,
                    version = material.revision,
                    title = material.title,
                    content = text,
                    charLength = text.length,
                ),
                contentBlobId = "",
            )
        }
        val currentSourceId = styleRow.currentSourceId?.takeIf { it.isNotBlank() }
        if (currentSourceId == null) {
            return if (styleRow.hasSourceText) CurrentSourceLoad.Inconsistent else CurrentSourceLoad.Missing
        }
        val entity = dao.getSource(currentSourceId) ?: return CurrentSourceLoad.Inconsistent
        if (entity.styleId != styleRow.id) return CurrentSourceLoad.Inconsistent
        if (styleRow.currentSourceVersion > 0L && entity.version != styleRow.currentSourceVersion) {
            return CurrentSourceLoad.Inconsistent
        }
        val content = DistillChunkCodec.readBlob(dao, entity.contentBlobId)
        return CurrentSourceLoad.Present(
            source = DistillSource(
                id = entity.id,
                styleId = entity.styleId,
                version = entity.version,
                title = entity.title,
                content = content,
                charLength = entity.charLength,
                sha256 = entity.sha256,
                createdAt = entity.createdAt,
                updatedAt = entity.updatedAt,
            ),
            contentBlobId = entity.contentBlobId,
        )
    }

    private suspend fun loadStyleBlocksInTx(styleId: String): List<DistillBlock> =
        dao.listBlocks(styleId).map { entity ->
            DistillBlock(
                id = entity.id,
                key = entity.blockKey,
                title = entity.title,
                content = DistillChunkCodec.readBlob(dao, entity.contentBlobId),
                enabled = entity.enabled,
                orderIndex = entity.orderIndex,
                formatOverride = DistillEntityCodec.decodeBlockFormatOverride(entity.formatOverrideJson),
                origin = DistillEntityCodec.decodeBlockOrigin(entity.originJson),
                revision = entity.revision,
                updatedAt = entity.updatedAt,
            )
        }

    private suspend fun loadUserTemplatesInTx(): List<DistillTemplate> =
        dao.listUserTemplates().mapNotNull { row ->
            DistillEntityCodec.decodeTemplateJson(DistillChunkCodec.readBlob(dao, row.payloadBlobId))?.copy(
                id = row.id,
                name = row.name,
                builtIn = false,
                baseBuiltInId = row.baseBuiltInId,
                revision = row.revision,
                createdAt = row.createdAt,
                updatedAt = row.updatedAt,
            )
        }

    private suspend fun loadDefaultConfigInTx(): DistillConfig? {
        val entity = dao.getConfig(DISTILL_DEFAULT_CONFIG_KEY) ?: return null
        val decoded = DistillEntityCodec.decodeConfig(entity.payloadJson)
        val revision = maxOf(entity.revision, decoded.revision)
        return if (revision == decoded.revision) decoded else decoded.copy(revision = revision)
    }

    private suspend fun loadFrozenBasisInTx(jobId: String): DistillJobFrozenBasis? {
        val op = dao.getOperation(jobBasisOperationId(jobId)) ?: return null
        if (op.domain != OPERATION_DOMAIN_JOB) return null
        val raw = DistillChunkCodec.readBlob(dao, op.payloadBlobId).takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            JsonInstant.decodeFromString<DistillJobFrozenBasis>(raw)
        }.getOrNull()
    }

    private suspend fun persistCandidateInTx(
        styleId: String,
        jobId: String,
        attempt: Int,
        baseStyleRevision: Long,
        isCompleteOutput: Boolean,
        status: DistillCandidateStatus,
        rawText: String,
        payload: DistillCandidatePayload,
        now: Long,
    ): String {
        val id = Uuid.random().toString()
        val rawBlobId = DistillChunkCodec.writeBlob(dao, rawText)
        val payloadBlobId = DistillChunkCodec.writeBlob(
            dao,
            DistillEntityCodec.encodeCandidatePayloadJson(payload),
        )
        dao.upsertCandidate(
            DistillCandidateEntity(
                id = id,
                styleId = styleId,
                jobId = jobId,
                attempt = attempt,
                baseStyleRevision = baseStyleRevision,
                status = status.name,
                isCompleteOutput = isCompleteOutput,
                rawTextBlobId = rawBlobId,
                payloadBlobId = payloadBlobId,
                createdAt = now,
                updatedAt = now,
            ),
        )
        return id
    }

    private suspend fun clearStyleActiveJobIfMatchingInTx(styleId: String, jobId: String, attempt: Int) {
        val style = dao.getStyle(styleId) ?: return
        if (style.activeJobId == jobId && style.activeJobAttempt == attempt) {
            dao.updateStyle(style.copy(activeJobId = null, activeJobAttempt = 0))
        }
    }

    private suspend fun hydrateJobInTx(entity: DistillJobEntity): DistillJob {
        val streamingPreview = entity.streamingPreviewBlobId?.takeIf { it.isNotBlank() }?.let {
            DistillChunkCodec.readBlob(dao, it)
        }
        val outputText = entity.outputBlobId?.takeIf { it.isNotBlank() }?.let {
            DistillChunkCodec.readBlob(dao, it)
        }
        return DistillJob(
            id = entity.id,
            styleId = entity.styleId,
            operationId = entity.operationId,
            attempt = entity.attempt,
            seq = entity.seq,
            processToken = entity.processToken,
            restoreGeneration = entity.restoreGeneration,
            status = DistillEntityCodec.parseJobStatus(entity.status),
            pauseRequested = entity.pauseRequested,
            stopRequested = entity.stopRequested,
            targetStyleRevision = entity.targetStyleRevision,
            isFirstExtract = entity.isFirstExtract,
            sourceId = entity.sourceId,
            sourceVersion = entity.sourceVersion,
            sourceBlobId = entity.sourceBlobId,
            selection = DistillEntityCodec.decodeSelection(entity.selectionJson),
            templateId = entity.templateId,
            templateSnapshot = decodeTemplateBlobInTx(entity.templateSnapshotBlobId),
            expectedBlocks = DistillEntityCodec.decodeExpectedBlocks(entity.expectedBlocksJson),
            modelConfig = DistillEntityCodec.decodeModelSelection(entity.modelConfigJson)
                ?: DistillModelSelection(),
            hasStreamingPreview = !entity.streamingPreviewBlobId.isNullOrBlank(),
            hasOutputText = !entity.outputBlobId.isNullOrBlank(),
            streamingPreviewText = streamingPreview,
            outputText = outputText,
            candidateId = entity.candidateId,
            inputReceiptStatus = DistillEntityCodec.parseReceiptStatus(entity.inputReceiptStatus),
            inputTotalBytes = entity.inputTotalBytes,
            inputRetainedBytes = entity.inputRetainedBytes,
            finishReasonRaw = entity.finishReasonRaw,
            stopReason = entity.stopReason,
            outputConfirmed = entity.outputConfirmed,
            usage = DistillEntityCodec.decodeJobUsage(entity.usageJson),
            errorCode = entity.errorCode,
            errorHttpStatus = entity.errorHttpStatus,
            appliedToStyle = entity.appliedToStyle,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
            finishedAt = entity.finishedAt,
            batches = DistillEntityCodec.loadBatches(dao, entity),
        )
    }

    private suspend fun decodeTemplateBlobInTx(blobId: String?): DistillTemplate? {
        if (blobId.isNullOrBlank()) return null
        return DistillEntityCodec.decodeTemplateJson(DistillChunkCodec.readBlob(dao, blobId))
    }

    private fun buildSnapshot(
        job: DistillJob,
        inCurrentProcess: Boolean? = null,
    ): DistillJobSnapshot {
        val meta = runtimeMetaByJob[job.id]?.takeIf { it.attempt == job.attempt }
        val owned = inCurrentProcess ?: (
            job.status.isActive &&
                job.id in activeRunIds &&
                job.processToken == processToken &&
                job.restoreGeneration == readRestoreGenerationOrNull()
            )
        return DistillJobSnapshot(
            job = job,
            notices = meta?.notices ?: DistillAgyNotices(),
            transport = meta?.transport,
            deliveryAttempted = meta?.deliveryAttempted ?: false,
            canRetryNonStream = meta?.canRetryNonStream
                ?: (job.errorCode == DistillErrorCodes.STREAM_INCOMPATIBLE),
            inCurrentProcess = owned,
        )
    }

    private fun publishSnapshot(snapshot: DistillJobSnapshot) {
        liveSnapshots.update { current ->
            val existing = current[snapshot.job.id]
            if (existing != null && (
                    existing.job.attempt > snapshot.job.attempt ||
                        (existing.job.attempt == snapshot.job.attempt && existing.job.seq > snapshot.job.seq)
                    )
            ) {
                return@update current
            }
            val next = LinkedHashMap<String, DistillJobSnapshot>(current.size + 1)
            next.putAll(current)
            next[snapshot.job.id] = snapshot
            if (next.size > MAX_LIVE_CACHE_SIZE) {
                val evictKey = next.entries.firstOrNull { !it.value.job.status.isActive }?.key
                if (evictKey != null && evictKey != snapshot.job.id) {
                    next.remove(evictKey)
                }
            }
            next
        }
    }

    private fun recordRuntimeMeta(jobId: String, meta: JobRuntimeMeta) {
        runtimeMetaByJob[jobId] = meta
        if (runtimeMetaByJob.size > MAX_LIVE_CACHE_SIZE) {
            val oldest = runtimeMetaByJob.entries.minByOrNull { it.value.updatedAt }?.key
            if (oldest != null && oldest != jobId) {
                runtimeMetaByJob.remove(oldest)
            }
        }
    }

    private fun jobBasisOperationId(jobId: String): String = "$OPERATION_ID_PREFIX_JOB$jobId"

    private companion object {
        private const val MIN_BATCH_TOKENS = 2_000
        private val UNCERTAIN_BATCHES = setOf(DistillBatchStatus.UNCONFIRMED, DistillBatchStatus.RUNNING)
        const val PREVIEW_PERSIST_INTERVAL_MS = 350L
        const val MAX_LIVE_CACHE_SIZE = 128
        const val OPERATION_DOMAIN_JOB = "distill_job"
        const val OPERATION_ID_PREFIX_JOB = "distill_job:"
    }
}
